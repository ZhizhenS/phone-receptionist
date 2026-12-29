package local.jiexian.phone;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.*;
import android.telecom.*;
import java.util.UUID;

public final class PhoneService extends InCallService {
    static volatile PhoneService current;
    static long testUntil;
    static String lastStatus="";
    static final int NOTICE=701, ERROR_NOTICE=702;
    static final String CHANNEL="line-status";
    Config config;
    private boolean channelCreated;
    private volatile Call target;
    private PowerManager.WakeLock callWake;
    private void releaseWake(){
        if(callWake!=null && callWake.isHeld())callWake.release();
        callWake=null;
    }
    private String id="",text="",lastCaller="",phase="";
    private boolean saved,answerSent,audioStarted,test,endRequested,disconnecting,ringerSilenced;
    static final class EndSweepGate {
        private boolean terminalObserved;
        private boolean consumedForEpoch;
        private boolean frozenAtUnbind;

        void onNewCallAdded() {
            terminalObserved = false;
            consumedForEpoch = false;
            frozenAtUnbind = false;
        }

        void onRealTerminalObserved() {
            if (!frozenAtUnbind && !consumedForEpoch) {
                terminalObserved = true;
            }
        }

        boolean tryConsume(boolean allCallsEnded) {
            if (!terminalObserved || consumedForEpoch || !allCallsEnded) {
                return false;
            }
            consumedForEpoch = true;
            terminalObserved = false;
            return true;
        }

        boolean onPreUnbind(boolean knownCallAlreadyTerminal, boolean allCallsEnded) {
            if (!allCallsEnded) {
                terminalObserved = false;
                consumedForEpoch = true;
                frozenAtUnbind = true;
                return false;
            }
            if (!frozenAtUnbind && !consumedForEpoch && knownCallAlreadyTerminal) {
                terminalObserved = true;
            }
            frozenAtUnbind = true;
            return tryConsume(true);
        }

        boolean onDestroy(boolean preUnbindKnownCallTerminal, boolean allCallsEnded) {
            if (!allCallsEnded) {
                terminalObserved = false;
                consumedForEpoch = true;
                frozenAtUnbind = true;
                return false;
            }
            if (!frozenAtUnbind && !consumedForEpoch && preUnbindKnownCallTerminal) {
                terminalObserved = true;
            }
            frozenAtUnbind = true;
            return tryConsume(true);
        }
    }
    private final EndSweepGate endSweepGate=new EndSweepGate();
    private final java.util.Set<Call> observedCalls=java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    private final Call.Callback callEndObserver=new Call.Callback(){
        @Override public void onStateChanged(Call call,int state){
            if(state==Call.STATE_DISCONNECTING || state==Call.STATE_DISCONNECTED){
                endSweepGate.onRealTerminalObserved();
            }
        }
        @Override public void onCallDestroyed(Call call){
            if(observedCalls.remove(call))call.unregisterCallback(this);
        }
    };
    private SilenceMonitor silence;
    private DisconnectRetry backup;
    private boolean handback;
    private final Runnable endWatchdog=()->{
        if(target!=null && (endRequested || disconnecting || alreadyDisconnecting(this.outcome.sent,target.getDetails().getState()))){
            endSweepGate.onRealTerminalObserved();
            release(endRequested?"已拒接来电":endReason(target),false);
        }
    };
    private final MicState mic=new MicState();
    static final class MicState {
        boolean owned,original,muted,actual,requested,awaitingAck;

        void acquire(boolean before){
            original=actual=before;
            owned=true;
            request(true);
        }
        private boolean request(boolean value){
            muted=requested=value;
            awaitingAck=actual!=requested;
            return requested;
        }
        boolean toggle(){return request(!muted);}
        // True only for an external transition, never for a repeat or our own acknowledgement.
        boolean onExternalMute(boolean systemMuted){
            if(systemMuted==actual)return false;
            actual=systemMuted;
            if(awaitingAck && systemMuted==requested){
                awaitingAck=false;
                return false;
            }
            muted=requested=systemMuted;
            return true;
        }
        boolean canToggle(boolean coaching,boolean handback,int state){
            return coaching || (handback && state==Call.STATE_ACTIVE);
        }
        boolean release(){owned=false;return request(original);}
    }
    static final int MAX_TALK_MS=180_000;
    static final String LIMIT_REASON="已达单通时长上限（3 分钟），自动挂断";
    private TalkLimit talkLimit;
    static final class TalkLimit implements Runnable {
        private Runnable stop;
        TalkLimit(Runnable stop){this.stop=stop;}
        void cancel(){stop=null;}
        @Override public void run(){
            Runnable action=stop;
            cancel();
            if(action!=null)action.run();
        }
    }
    private long drainUntil,ringDue;
    static final class StreamLoss {
        static final int GRACE_MS=600;
        private String reason;
        private long due;
        boolean pending(){return reason!=null;}
        void play(CallLine line,byte[] pcm,Runnable closed){
            if(line==null || pending())return;
            try{line.play(pcm);}catch(RemoteException | RuntimeException e){closed.run();}
        }
        int interrupt(CallLine line,Runnable closed){
            if(line==null || pending())return 0;
            try{return line.interrupt();}catch(RemoteException | RuntimeException e){closed.run();return 0;}
        }
        void start(String why,long now){reason=why;due=now+GRACE_MS;}
        void cancel(){reason=null;}
        String confirm(long now,int state,boolean sent){
            if(!pending() || now<due)return null;
            String lost=reason;
            cancel();
            return !sent && state==Call.STATE_ACTIVE?lost:null;
        }
    }
    private final CallOutcome outcome=new CallOutcome();
    private final StreamLoss streamLoss=new StreamLoss();
    private final Runnable outputLost=()->streamClosed("电话音频中断");
    private final Runnable confirmLoss=()->{
        if(target==null)return;
        String why=streamLoss.confirm(SystemClock.uptimeMillis(),target.getDetails().getState(),outcome.sent);
        if(why==null)return;
        if(outcome.pending!=null)disconnect("代接已挂断");
        else failure(why);
    };
    private static boolean immediateFinish(String category){return "骚扰".equals(category) || "催收".equals(category);}
    static final class CallOutcome {
        CallNotes notes=new CallNotes();
        String pending;
        String guideDraft="",submittedDraft;
        boolean sent;
        String requestedReason;
        boolean ownerIntervened;
        boolean toggleMic(MicState mic){
            ownerIntervened=true;
            return mic.toggle();
        }
        void observeMute(MicState mic,boolean muted,boolean handback){
            if(mic.onExternalMute(muted) && (handback || (mic.owned && !muted)))ownerIntervened=true;
        }
        String endReason(int cause){
            if(cause==DisconnectCause.REMOTE)return "对方已挂断";
            boolean lateLocal=!ownerIntervened && (cause==DisconnectCause.LOCAL || cause==DisconnectCause.UNKNOWN);
            if(requestedReason!=null && (sent || lateLocal))return requestedReason;
            return cause==DisconnectCause.LOCAL?"本机已结束通话":"对方或系统已结束通话";
        }
        boolean recordTool(String id,String group,String message,Boolean callback,boolean finish,int state,StreamLoss loss,Runnable save){
            notes.record(id,group,message,callback);
            save.run();
            if(!finish || sent || state!=Call.STATE_ACTIVE)return false;
            pending=id;
            // A non-urgent finish during EOF waits for Telecom, and stays cancellable until disconnect().
            return !loss.pending() || immediateFinish(group);
        }
        boolean cancel(String id){
            if(sent || !id.equals(pending))return false;
            pending=null;return true;
        }
        boolean resumeAfterGuide(){return pending!=null && cancel(pending);}
        void acceptGuide(String words){
            if(guideDraft.equals(submittedDraft) && guideDraft.trim().equals(words))guideDraft="";
            submittedDraft=null;
            resumeAfterGuide();
        }
        String hangupFailed(){
            sent=false;
            return "自动挂断失败，请手动挂断或接手";
        }
        void reset(){notes=new CallNotes();pending=null;sent=false;requestedReason=null;ownerIntervened=false;guideDraft="";submittedDraft=null;}
    }
    private ILineAudio expectedLine;
    private final java.util.concurrent.ExecutorService audioWorker=java.util.concurrent.Executors.newSingleThreadExecutor();
    private volatile CallLine opening;
    private ContactsHelper.Lookup lookup;
    private VoiceEngine model;
    private CallStartup startup;
    private VoiceEngine.CallSettings currentVoiceSettings(ContactsHelper.Identity caller){
        String provider=config.engine();
        return new VoiceEngine.CallSettings(new VoiceEngine.Selection(provider,config.model(provider),config.voice(provider)),
                config.prefs.getString(Config.field(provider,"key"),""),config.rules(),config.greeting(),
                caller.callerContext(lookup==null?ContactsHelper.Match.UNAVAILABLE:lookup.result),
                config.baseUrl(provider),config.appId(provider),config.resourceId(provider),
                config.speechEagerness(),config.includeInputAudio());
    }
    /** 0.8.0 live one-tap chips for the current AI call; null while no engine is open. */
    private QuickChips chips;
    private boolean automaticAttempt;
    private CallLine line;
    private CallerAudio callerAudio;
    private volatile String mediaCallId;
    private final Handler main=LineAccess.main;
    private final Runnable silenceCheck=new Runnable(){
        @Override public void run(){
            if(silence==null || outcome.sent)return;
            SilenceMonitor monitor=silence;
            VoiceEngine session=model;
            if(coachingAvailable() && outcome.pending==null && monitor.shouldHangUp(
                    SystemClock.elapsedRealtime(),session.silencePausedForGuide(),n->session.promptSilence(n)?session.silenceCommand():null)
                    && silence==monitor && coachingAvailable()){
                disconnect(SilenceMonitor.END_REASON);return;
            }
            if(silence==monitor && model==session && !outcome.sent)main.postDelayed(this,250);
        }
    };
    private final Runnable saveText=()->save(false,"通话中");
    private final Runnable autoAnswer=()->{
        if(!endRequested && !ringerSilenced && ringing() && !running() && lookup!=null && lookup.claimAutomatic(
                SystemClock.uptimeMillis()>=ringDue,config.auto() || armed(),onlyCompetingCall(target),mayAutoAnswer())){
            automaticAttempt=true;
            begin(armed());
        }
    };
    private final Runnable lineTimeout=()->{if(test && answerSent && target!=null)disconnect("线路测试结束");};
    private final Runnable acceptTimeout=()->{if(answerSent && line==null && target!=null)failure("系统未能建立通话");};
    private final Runnable drain=new Runnable(){
        @Override public void run(){
            if(outcome.pending==null || outcome.sent || target==null)return;
            try{
                if(model!=null && model.finishingSpeech()){
                    if(line!=null)drainUntil=SystemClock.elapsedRealtime()+line.pending()+1200;
                    main.postDelayed(this,80);return;
                }
                if(line!=null && line.pending()>0 && SystemClock.elapsedRealtime()<drainUntil){main.postDelayed(this,80);return;}
                disconnect("代接已挂断");
            }catch(RemoteException | RuntimeException e){outputLost.run();}
        }
    };
    private final Call.Callback callback=new Call.Callback(){
        @Override public void onDetailsChanged(Call call,Call.Details details){
            if(call==target && !answerSent && ringing())identify(call,identity(details));
        }
        @Override public void onStateChanged(Call call,int state){if(call==target)stateChanged(state);}
    };
    private final LineAccess.Listener accessUpdate=()->{
        if(!handback && (answerSent || model!=null) && !hasLine())failure("电话音频服务已断开");
        else if(!endRequested && !disconnecting && !ringerSilenced && ringing() && !running() && lookup!=null && lookup.resolved
                && SystemClock.uptimeMillis()>=ringDue)autoAnswer.run();
    };
    /** Every state, caption or draft refresh also redraws the in-call overlay (watched after accessUpdate). */
    private final LineAccess.Listener overlayUpdate=this::refreshOverlay;
    private void refreshOverlay(){CallOverlay.refresh(this);}
    static boolean sameLiveLine(Object expected,Object current,boolean alive){
        return expected!=null && expected==current && alive;
    }
    private boolean hasLine(){return sameLiveLine(expectedLine,LineAccess.line,LineAccess.alive());}
    private static ContactsHelper.Identity identity(Call.Details details){
        Uri handle=details.getHandle();
        return new ContactsHelper.Identity(handle==null?null:handle.getSchemeSpecificPart(),details.getHandlePresentation(),
                handle==null?null:handle.getScheme(),details.getAccountHandle());
    }
    private boolean mayAutoAnswer(){
        return lookup!=null && lookup.permits(identity(target.getDetails()),ContactsHelper.allowed(this),LineAccess.alive());
    }
    static boolean armed(){return SystemClock.elapsedRealtime()<testUntil;}
    static void arm(boolean enable){testUntil=enable?SystemClock.elapsedRealtime()+120000:0;LineAccess.refresh();}
    static boolean matchesCall(String expected,String active){return !active.isEmpty() && active.equals(expected);}
    boolean matches(String value){return matchesCall(value,activeRecordId());}
    static boolean hasActiveCall(){
        PhoneService s=current;
        return s!=null && (s.target!=null || s.hasAnyLiveCall());
    }
    boolean hasLiveCall(){return target!=null;}
    boolean endRequested(){return endRequested;}
    static boolean canAnswerRinging(boolean endRequested,int state,DisconnectCause cause){
        return canAnswerRinging(endRequested,state,cause==null?DisconnectCause.UNKNOWN:cause.getCode());
    }
    static boolean canAnswerRinging(boolean endRequested,int state,int disconnectCode){
        return !endRequested && state==Call.STATE_RINGING && disconnectCode==DisconnectCause.UNKNOWN;
    }
    boolean ringing(){
        if(target==null || endRequested || disconnecting)return false;
        Call.Details d=target.getDetails();
        return canAnswerRinging(false,d.getState(),d.getDisconnectCause());
    }
    boolean running(){return !endRequested && !disconnecting && (answerSent || model!=null || (lookup!=null && lookup.manualPending));}
    String activeRecordId(){return target==null?"":id;}
    boolean coachingAvailable(){
        return mediaCallId!=null && audioStarted && !test && model!=null && !outcome.sent && !streamLoss.pending()
                && target!=null && target.getDetails().getState()==Call.STATE_ACTIVE;
    }
    boolean micVisible(){return audioStarted && !test;}
    boolean micToggleAvailable(){
        return target!=null && mic.canToggle(coachingAvailable(),handback,target.getDetails().getState());
    }
    boolean isMicMuted(){return mic.muted;}
    void toggleMicMute(){
        if(micToggleAvailable()){setMuted(outcome.toggleMic(mic));LineAccess.refresh();}
    }
    @Override public void onMuteStateChanged(boolean muted){
        boolean before=mic.muted;
        boolean inHandback=handback && target!=null && target.getDetails().getState()!=Call.STATE_DISCONNECTED;
        outcome.observeMute(mic,muted,inHandback);
        if(before!=mic.muted)LineAccess.refresh();
    }
    String guideFailure(){
        return coachingAvailable()?model.guideFailure():"暂时无法发送，接线员恢复对话后可再试";
    }
    String guideDraft(){return outcome.guideDraft;}
    void editGuide(String draft){
        if(silence!=null && !draft.isBlank() && !draft.equals(outcome.guideDraft))silence.editing(SystemClock.elapsedRealtime());
        outcome.guideDraft=draft;
    }
    boolean guidePending(){return model!=null && model.awaitingGuideAck();}
    /** Sends the typed guide box; once the engine confirms it, the matching draft is cleared. */
    boolean guide(String instruction){return sendGuide(instruction,instruction);}
    /**
     * One-tap chip: same pause, confirmation and rejection flow as {@link #guide}, but it never
     * touches the typed draft ({@code guideDraft}) in any way.
     */
    boolean quickGuide(String instruction){return sendGuide(instruction,null);}
    static boolean immediateHangup(String instruction){
        String command=instruction.replaceAll("[\\p{P}\\p{Z}\\s]","");
        return switch(command){
            case "不需要直接挂","直接挂","直接挂断","直接挂掉","立刻挂","立刻挂断","马上挂","马上挂断",
                    "挂断","挂掉","挂了吧","把电话挂了" -> true;
            default -> false;
        };
    }
    private boolean sendGuide(String instruction,String draft){
        String text=instruction==null?"":instruction.trim();
        if(text.isEmpty() || !coachingAvailable())return false;
        if(immediateHangup(text)){
            if(draft!=null && draft.equals(outcome.guideDraft))outcome.guideDraft="";
            this.text+=(this.text.isEmpty()?"":"\n")+"机主指导　"+text;
            disconnect("机主指示挂断");return true;
        }
        String callId=id;
        VoiceEngine session=model;
        SilenceMonitor monitor=silence;
        if(guidePending() || monitor==null || !session.guide(text))return false;
        if(!matches(callId) || !sameGuideSession(session,model,monitor,silence) || !coachingAvailable())return false;
        outcome.ownerIntervened=true;
        silence.generating(SystemClock.elapsedRealtime());
        outcome.submittedDraft=draft;
        main.removeCallbacks(drain);
        if(guidePending())LineAccess.refresh();
        else acceptGuide(text);
        return true;
    }
    static boolean sameGuideSession(VoiceEngine sent,VoiceEngine current,SilenceMonitor before,SilenceMonitor now){
        return current!=null && current==sent && now!=null && now==before;
    }
    /** The three live one-tap chips: the defaults until an AI call produces captions. */
    java.util.List<QuickChips.Chip> quickChips(){return chips==null?QuickChips.DEFAULTS:chips.chips();}
    private void closeChips(){
        if(chips!=null){chips.close();chips=null;}
    }
    /** Closes a not-yet-answered or live engine together with its chip worker. */
    private void closeModel(){
        stopCallerAudio();
        CallStartup previous=startup;
        startup=null;model=null;mediaCallId=null;
        if(previous!=null)previous.close();
        closeChips();
    }
    private void showSystemCallScreen(){
        if(checkSelfPermission(Manifest.permission.READ_PHONE_STATE)==PackageManager.PERMISSION_GRANTED){
            try{
                TelecomManager telecom=getSystemService(TelecomManager.class);
                if(telecom!=null){telecom.showInCallScreen(false);return;}
            }catch(RuntimeException unavailable){ /* The call can still be reached from the system call bar. */ }
        }
        android.widget.Toast.makeText(this,"已切回本人通话，可点顶部通话条进入电话界面",android.widget.Toast.LENGTH_SHORT).show();
    }
    private void acceptGuide(String words){
        if(silence!=null){
            long now=SystemClock.elapsedRealtime();
            silence.abandon(now);silence.generating(now);
        }
        outcome.acceptGuide(words);
        if(talkLimit!=null){main.removeCallbacks(talkLimit);main.postDelayed(talkLimit,MAX_TALK_MS);}
        if(callWake!=null)callWake.acquire(240_000L);
        save(false,"通话中");LineAccess.refresh();
    }
    String phase(){return phase;}
    String captions(){return text;}
    /** Number shown on the call overlay: the readable caller number, or 未知号码 when hidden or restricted. */
    String callerNumber(){
        if(target==null)return "未知号码";
        ContactsHelper.Identity caller=identity(target.getDetails());
        return caller.hidden()?"未知号码":caller.number().trim();
    }
    private final Runnable deferredInit=()->{
        if(current!=this)return;
        LineAccess.connect();
        NotificationManager nm=getSystemService(NotificationManager.class);
        ensureChannel(nm);
        if(nm!=null && target==null)nm.cancel(NOTICE);
        recoverOrphanedMute();
    };
    static String muteRecoveryKey(Call.Details d){
        if(d==null)return "";
        long connected=d.getConnectTimeMillis();
        Uri h=d.getHandle();
        String raw=(h==null?"":h.toString())+"|"+connected+"|"+d.getCallDirection();
        try{
            byte[] digest=java.security.MessageDigest.getInstance("SHA-256")
                    .digest(raw.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return android.util.Base64.encodeToString(digest,android.util.Base64.NO_WRAP);
        }catch(java.security.NoSuchAlgorithmException impossible){throw new AssertionError(impossible);}
    }
    private void recoverOrphanedMute(){
        if(config==null || !config.micMutedByApp() || target!=null)return;
        long age=System.currentTimeMillis()-config.micMutedAtMs();
        String expectedKey=config.micCallKey();
        if(expectedKey.isEmpty() || age<0 || age>3_600_000L){
            config.clearMicMutedByApp();
            return;
        }
        java.util.List<Call> calls;
        try{calls=getCalls();}catch(RuntimeException unavailable){return;}
        if(calls==null || calls.isEmpty())return; // Wait for onCallAdded or confirm on next call event.
        Call matchedActive=null;
        for(Call c:calls){
            Call.Details d=c.getDetails();
            if(d.getState()==Call.STATE_ACTIVE && expectedKey.equals(muteRecoveryKey(d))){
                matchedActive=c;
                break;
            }
        }
        if(matchedActive!=null && onlyCompetingCall(matchedActive)){
            try{setMuted(config.micOriginalMuted());}catch(RuntimeException ignored){}
        }
        // Telecom already populated current calls; clear flag whether restored or superseded by multi-call/ended state.
        config.clearMicMutedByApp();
    }
    private void ensureChannel(NotificationManager nm){
        if(channelCreated)return;
        nm.createNotificationChannel(new NotificationChannel(CHANNEL,"来电代接",NotificationManager.IMPORTANCE_DEFAULT));
        channelCreated=true;
    }
    @Override public void onCreate(){
        super.onCreate();current=this;config=new Config(this);
        LineAccess.init(this);LineAccess.watch(accessUpdate);LineAccess.watch(overlayUpdate);
        if(CallOverlay.showing())refreshOverlay();
        main.post(deferredInit);
    }
    static boolean competingCall(int state,int properties){
        return state!=Call.STATE_DISCONNECTED && state!=Call.STATE_DISCONNECTING
                && (properties & Call.Details.PROPERTY_IS_EXTERNAL_CALL)==0;
    }
    enum AdditionalCall { IGNORE, FINISH_PREVIOUS, HAND_BACK }
    static <T> AdditionalCall additionalCall(T previous,T incoming,java.util.List<T> calls,java.util.function.Predicate<T> competes){
        if(previous==incoming)return AdditionalCall.IGNORE;
        if(!competes.test(previous) || calls.stream().noneMatch(call->call==previous))return AdditionalCall.FINISH_PREVIOUS;
        return competes.test(incoming)?AdditionalCall.HAND_BACK:AdditionalCall.IGNORE;
    }
    private static boolean competingCall(Call call){
        Call.Details details=call.getDetails();
        return competingCall(details.getState(),details.getCallProperties());
    }
    static <T> boolean onlyCompetingCall(T expected,java.util.List<T> calls,java.util.function.Predicate<T> competes){
        boolean present=false;
        for(T call:calls){
            if(!competes.test(call))continue;
            if(call!=expected)return false;
            present=true;
        }
        return present;
    }
    private boolean onlyCompetingCall(Call expected){
        return onlyCompetingCall(expected,getCalls(),PhoneService::competingCall);
    }
    static boolean eligibleIncoming(int state,int direction,boolean single,String carrierPackage,int properties){
        boolean cellular="com.android.phone".equals(carrierPackage)
                || "com.android.server.telecom".equals(carrierPackage)
                || "com.samsung.android.incallui".equals(carrierPackage);
        return state==Call.STATE_RINGING && direction==Call.Details.DIRECTION_INCOMING && single
                && cellular
                && (properties & (Call.Details.PROPERTY_SELF_MANAGED|Call.Details.PROPERTY_IS_EXTERNAL_CALL))==0;
    }
    @Override public void onCallAdded(Call call){
        super.onCallAdded(call);
        endSweepGate.onNewCallAdded();
        LineAccess.requestDialerBannerSweep(false);
        if(call!=null && observedCalls.add(call)){
            call.registerCallback(callEndObserver,main);
            Call.Details cd=call.getDetails();
            if(cd!=null && (cd.getState()==Call.STATE_DISCONNECTING || cd.getState()==Call.STATE_DISCONNECTED)){
                endSweepGate.onRealTerminalObserved();
            }
        }
        if(target==null && config!=null && config.micMutedByApp()){
            Call.Details incomingDetails=call.getDetails();
            int st=incomingDetails.getState();
            String expectedKey=config.micCallKey();
            long age=System.currentTimeMillis()-config.micMutedAtMs();
            if(!expectedKey.isEmpty() && age>=0 && age<=3_600_000L
                    && st==Call.STATE_ACTIVE && onlyCompetingCall(call)
                    && expectedKey.equals(muteRecoveryKey(incomingDetails))){
                try{setMuted(config.micOriginalMuted());}catch(RuntimeException ignored){}
                config.clearMicMutedByApp();
            }else if(st!=Call.STATE_CONNECTING || age>3_600_000L || expectedKey.isEmpty()){
                config.clearMicMutedByApp();
            }
        }
        if(target!=null){
            switch(additionalCall(target,call,getCalls(),PhoneService::competingCall)){
                case IGNORE -> {return;}
                case HAND_BACK -> {release("另一通电话进入，已交回本人",true);return;}
                case FINISH_PREVIOUS -> release(endReason(target),false);
            }
        }
        Call.Details d=call.getDetails();
        PhoneAccountHandle account=d.getAccountHandle();
        if(!eligibleIncoming(d.getState(),d.getCallDirection(),onlyCompetingCall(call),
                account==null?null:account.getComponentName().getPackageName(),d.getCallProperties()))return;

        prepareLookup(new ContactsHelper.Lookup(identity(d)));
        target=call;id=UUID.randomUUID().toString();lastStatus="";endRequested=false;disconnecting=false;ringerSilenced=false;
        ringDue=SystemClock.uptimeMillis()+config.ringDelaySec()*1000L;
        call.registerCallback(callback,main);
        CallOverlay.newCall(this);

        releaseWake();
        callWake=getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"来电代接:call");
        callWake.setReferenceCounted(false);callWake.acquire(240_000L);
        getSystemService(NotificationManager.class).cancel(ERROR_NOTICE);
        showNotice(false);
        startLookup(call,lookup);
        prewarmOnRing();
        if(!CallOverlay.showing())LineAccess.refresh();
    }
    private void prewarmOnRing(){
        if(target==null || endRequested || armed() || startup!=null || config==null || !config.hasCredentials(config.engine()))return;
        if(!onlyCompetingCall(target))return;
        ContactsHelper.Identity caller=lookup!=null?lookup.identity:identity(target.getDetails());
        startup=prepareSession(currentVoiceSettings(caller));
        startup.open();
    }
    @Override public void onSilenceRinger(){
        super.onSilenceRinger();
        ringerSilenced=true;
        main.removeCallbacks(autoAnswer);
        if(automaticAttempt && !answerSent){
            automaticAttempt=false;
            closeModel();
            if(ringing())phase="已静音铃声，自动代接已暂停";
            showNotice(false);
            LineAccess.refresh();
        }
    }
    private void prepareLookup(ContactsHelper.Lookup request){
        main.removeCallbacks(autoAnswer);
        closeModel();
        automaticAttempt=false;lookup=request;
        phase="正在核对通讯录，手机继续响铃";
    }
    private void identify(Call call,ContactsHelper.Identity identity){
        if(lookup!=null && lookup.identity.equals(identity))return;
        prepareLookup(lookup==null?new ContactsHelper.Lookup(identity):lookup.replacement(identity,model!=null && !automaticAttempt));
        showNotice(false);
        startLookup(call,lookup);
        LineAccess.refresh();
    }
    private void startLookup(Call call,ContactsHelper.Lookup request){
        ContactsHelper.Identity identity=request.identity;
        new Thread(()->{
            ContactsHelper.Match found=ContactsHelper.lookup(this,identity);
            main.post(()->{
                if(target!=call || !ringing() || !request.current(lookup,identity(call.getDetails())))return;
                request.result=found;request.resolved=true;
                if(request.manualPending){
                    request.manualPending=false;
                    if(onlyCompetingCall(target)){begin(false);return;}
                }
                if(running())return;
                phase=switch(found){
                    case CONTACT -> "通讯录联系人，等待本人接听";
                    case STRANGER -> "陌生来电，手机响铃中";
                    case UNAVAILABLE -> ContactsHelper.allowed(this)?"无法确定来电是否为通讯录联系人，可手动代接":"请授予通讯录权限，可手动代接";
                };
                if(!armed() && !endRequested && onlyCompetingCall(target) && config.hasCredentials(config.engine())){
                    startup=prepareSession(currentVoiceSettings(identity));
                    startup.open();
                }
                if(!endRequested && !ringerSilenced && found==ContactsHelper.Match.STRANGER)main.postAtTime(autoAnswer,ringDue);
                showNotice(false);LineAccess.refresh();
            });
        },"caller-lookup").start();
    }
    static boolean isTerminalCallSnapshot(boolean endRequested, boolean disconnecting,
                                          boolean outcomeSent, int callState) {
        return endRequested || disconnecting || alreadyDisconnecting(outcomeSent, callState);
    }
    private boolean hasKnownRealTerminalCall(){
        if(target!=null){
            Call.Details td=target.getDetails();
            int st=td==null?Call.STATE_NEW:td.getState();
            if(isTerminalCallSnapshot(endRequested,disconnecting,outcome.sent,st)){
                return true;
            }
        }
        for(Call c:observedCalls){
            Call.Details d=c.getDetails();
            if(d!=null && (d.getState()==Call.STATE_DISCONNECTING || d.getState()==Call.STATE_DISCONNECTED)){
                return true;
            }
        }
        return false;
    }
    private boolean hasAnyLiveCall(){
        java.util.List<Call> calls;
        try{calls=getCalls();}
        catch(RuntimeException unavailable){return true;}
        if(calls==null)return false;
        for(Call c:calls){
            Call.Details d=c.getDetails();
            if(d!=null && d.getState()!=Call.STATE_DISCONNECTED)return true;
        }
        return false;
    }
    private boolean hasAnyCompetingCall(){
        java.util.List<Call> calls;
        try{calls=getCalls();}
        catch(RuntimeException unavailable){return true;}
        if(calls==null)return false;
        for(Call c:calls){
            Call.Details d=c.getDetails();
            if(d!=null && competingCall(d.getState(),d.getCallProperties()))return true;
        }
        return false;
    }
    private void clearObservedCalls(){
        for(Call c:new java.util.ArrayList<>(observedCalls)){
            try{c.unregisterCallback(callEndObserver);}catch(RuntimeException ignored){}
        }
        observedCalls.clear();
    }
    static boolean shouldConsumePendingEndSweep(boolean hadPendingSweep, boolean hasTarget, boolean hasLiveCalls) {
        return hadPendingSweep && !hasTarget && !hasLiveCalls;
    }
    @Override public void onCallRemoved(Call call){
        if(call!=null && observedCalls.remove(call)){
            try{call.unregisterCallback(callEndObserver);}catch(RuntimeException ignored){}
        }
        endSweepGate.onRealTerminalObserved();
        if(call==target)release(endReason(call),false);
        super.onCallRemoved(call);
        if(endSweepGate.tryConsume(target==null && !hasAnyLiveCall())){
            LineAccess.requestDialerBannerSweep(true);
        }
    }
    @Override public boolean onUnbind(Intent intent){
        // Snapshot real call states and detach observers BEFORE super.onUnbind(intent), because AOSP
        // InCallService.onUnbind() calls mPhone.internalBringDown() which synthetically marks live calls DISCONNECTED.
        boolean realTerminalBeforeUnbind=hasKnownRealTerminalCall();
        boolean competing=hasAnyCompetingCall();
        clearObservedCalls();
        if(target!=null && !competing && realTerminalBeforeUnbind){
            endSweepGate.onRealTerminalObserved();
            release(endReason(target),false);
        }
        if(endSweepGate.onPreUnbind(realTerminalBeforeUnbind,target==null && !competing)){
            LineAccess.requestDialerBannerSweep(true);
        }
        return super.onUnbind(intent);
    }
    private String endReason(Call call){
        DisconnectCause cause=call.getDetails().getDisconnectCause();
        return outcome.endReason(cause==null?DisconnectCause.UNKNOWN:cause.getCode());
    }
    static boolean actionAllowed(String command,int state,boolean disconnectRequested){
        if(state==Call.STATE_DISCONNECTED)return false;
        if("take".equals(command))return true;
        return !disconnectRequested && state!=Call.STATE_DISCONNECTING;
    }
    void action(String command,String expectedCallId){
        if(!matches(expectedCallId))return;
        int state=target.getDetails().getState();
        if(state==Call.STATE_DISCONNECTED){release(endReason(target),false);return;}
        if("reject".equals(command)){rejectCurrentCall();return;}
        if(endRequested || !actionAllowed(command,state,outcome.sent))return;
        if("answer".equals(command) && ringing() && !running()){
            if(lookup!=null && !lookup.resolved){
                lookup.manualPending=true;showNotice(false);LineAccess.refresh();
            }else begin(false);
        }
        if("take".equals(command)){
            outcome.ownerIntervened=true;
            getSystemService(NotificationManager.class).cancel(ERROR_NOTICE);
            if(target!=null){
                // Still ringing while the engine connects: pick up for the owner before handing over.
                if(!answerSent && ringing() && onlyCompetingCall(target))target.answer(VideoProfile.STATE_AUDIO_ONLY);
                showSystemCallScreen();
                release("已交回本人",true);
            }
        }
        if("self".equals(command))answerMyself();
    }
    private void rejectCurrentCall(){
        if(target==null || endRequested)return;
        endRequested=true;
        endSweepGate.onRealTerminalObserved();
        outcome.ownerIntervened=true;
        automaticAttempt=false;
        main.removeCallbacks(autoAnswer);
        if(lookup!=null)lookup.manualPending=false;
        closeModel();
        NotificationManager nm=getSystemService(NotificationManager.class);
        if(nm!=null)ResultNotice.clearServiceNotices(nm::cancel);
        Call call=target;
        Call.Details d=call.getDetails();
        int state=d.getState();
        try{
            if(canAnswerRinging(false,state,d.getDisconnectCause())){
                call.reject(Call.REJECT_REASON_DECLINED);
            }else if(state!=Call.STATE_DISCONNECTING && state!=Call.STATE_DISCONNECTED){
                call.disconnect();
            }
        }catch(RuntimeException unavailable){
            android.util.Log.w("ReceptionistVoice","系统暂未接受拒接请求",unavailable);
        }
        phase="已拒接来电";
        main.removeCallbacks(endWatchdog);
        main.postDelayed(endWatchdog,5000);
        LineAccess.refresh();
        refreshOverlay();
    }
    /**
     * 「我自己接听」: stops automatic answering and any unanswered engine, picks the ringing call up,
     * brings the system in-call screen forward and silently drops tracking (no record, no error,
     * microphone untouched), which also removes the overlay.
     */
    private void answerMyself(){
        if(target==null || endRequested)return;
        if(answerSent){action("take",id);return;} // The receptionist already answered: a plain hand-over.
        getSystemService(NotificationManager.class).cancel(ERROR_NOTICE);
        main.removeCallbacks(autoAnswer);
        closeModel();
        if(lookup!=null)lookup.manualPending=false;
        automaticAttempt=false;
        if(ringing() && onlyCompetingCall(target))target.answer(VideoProfile.STATE_AUDIO_ONLY);
        showSystemCallScreen();
        release("",false);
    }
    void reevaluateAutoAnswer(){if(!endRequested){ringerSilenced=false;autoAnswer.run();}}
    private void begin(boolean echo){
        if(endRequested || !ringing() || running() || !onlyCompetingCall(target))return;
        ContactsHelper.Identity caller=identity(target.getDetails());
        if(lookup!=null && !lookup.identity.equals(caller)){
            lookup.manualPending=!automaticAttempt;
            identify(target,caller);return;
        }
        expectedLine=LineAccess.line;
        if(!hasLine()){failure("电话音频未就绪，请检查 Shizuku");return;}
        if(!echo && !config.hasCredentials(config.engine())){failure("请先在设置中填写所选引擎的凭证");return;}
        test=echo;
        if(test){closeModel();arm(false);answer();return;}
        final String callId=id;
        VoiceEngine.CallSettings voiceSettings=currentVoiceSettings(caller);
        startup=prepareSession(voiceSettings);
        CallStartup session=startup;
        model=session.engine;
        startSilence();
        phase="正在连接实时语音";
        chips=new QuickChips(config,voiceSettings,()->{if(matches(callId))LineAccess.refresh();},(category,reason)->{
            if(startup==session && matches(callId) && coachingAvailable() && allowsVerdict(
                    lookup==null?null:lookup.result,outcome.ownerIntervened,guidePending())){
                String fallback="催收".equals(category)?"识别为催收来电，自动挂断":"识别为推销或 AI 外呼，自动挂断";
                outcome.notes.record("chips-verdict",category,reason.isBlank()?fallback:reason,false);
                disconnect("代接已挂断");
            }
        });
        session.promote(!automaticAttempt,()->{
            answer();
            return startup==session && answerSent && !outcome.sent;
        },()->{
            long now=SystemClock.elapsedRealtime();
            silence.generating(now);
            model.greet();
            if(startup!=session)return;
            if(!audioStarted)model.awaitCallAudio(true);
            enableMedia(session);
        });
        if(startup==session){showNotice(false);LineAccess.refresh();}
    }
    private void playAudio(byte[] pcm,String command){
        streamLoss.play(line,pcm,outputLost);
        if(silence!=null && !streamLoss.pending())silence.agentAudio(SystemClock.elapsedRealtime(),pcm,this::pendingAudio,command);
    }
    private void enableMedia(CallStartup session){
        if(session==null || !audioStarted || !session.greeted() || mediaCallId!=null || callerAudio==null || streamLoss.pending() || outcome.sent)return;
        session.engine.awaitCallAudio(false);
        session.flush(this::playAudio);
        if(startup!=session || streamLoss.pending())return;
        mediaCallId=id;
        callerAudio.connect();
        phase="接线员通话中";
        main.postDelayed(silenceCheck,250);
        showNotice(false);LineAccess.refresh();
    }
    private CallStartup prepareSession(VoiceEngine.CallSettings settings){
        final String callId=id;
        return CallStartup.prepare(startup,settings,session->VoiceEngine.create(config,new VoiceEngine.Events(){
            private boolean active(){return matches(callId) && startup==session && model==session.engine;}
            public void ready(){
                if(startup==session && !alreadyDisconnecting(outcome.sent,target.getDetails().getState()))session.ready();
            }
            public void failed(String message){
                if(startup!=session)return;
                if(model==null)startup=null;
                session.failed(()->failure(message));
            }
            public void silenceReceipt(String command,boolean accepted){
                if(active() && silence!=null)silence.receipt(command,accepted,SystemClock.elapsedRealtime());
            }
            public void guideAccepted(String words){if(active() && coachingAvailable())acceptGuide(words);}
            public void guideRejected(String why,String words){
                if(!active())return;
                outcome.submittedDraft=null;
                if(silence!=null)silence.generating(SystemClock.elapsedRealtime());
                if(!guidePending() && outcome.pending!=null && coachingAvailable())main.post(drain);
                commandRejected(why);LineAccess.refresh();
            }
            public void commandRejected(String why){
                if(active())android.widget.Toast.makeText(PhoneService.this,why,android.widget.Toast.LENGTH_LONG).show();
            }
            public void play(byte[] pcm){play(pcm,null);}
            public void play(byte[] pcm,String command){
                if(!active() || !session.greeted() || outcome.sent)return;
                session.output(pcm,command,line==null?null:PhoneService.this::playAudio);
            }
            public void transcriptActivity(boolean caller){transcriptActivity(caller,null);}
            public void transcriptActivity(boolean caller,String command){
                if(!active() || silence==null || outcome.sent)return;
                long now=SystemClock.elapsedRealtime();
                if(caller)silence.callerSpoke(now);else silence.agentWords(now,pendingAudio(),command);
            }
            public void newOutputStream(){if(active())session.newOutputStream();}
            public int pendingAudioMs(){
                if(!active() || line==null || streamLoss.pending())return Integer.MAX_VALUE;
                try{return line.pending();}
                catch(RemoteException | RuntimeException unavailable){return Integer.MAX_VALUE;}
            }
            public int interrupt(){
                if(!active())return 0;
                return session.clearAudio()+streamLoss.interrupt(line,outputLost);
            }
            public void captions(String value,String caller){
                if(!active() || outcome.sent)return;
                text=value;lastCaller=caller;
                // Layer one switches the chips in 0 ms; layer two queues a zero-reasoning cloud refresh.
                if(chips!=null)chips.update(value);
                if(saved && !main.hasCallbacks(saveText))main.postDelayed(saveText,400);
                LineAccess.refresh();
            }
            public boolean tool(String toolId,String group,String message,boolean finish,Boolean callback){
                if(!active() || !audioStarted || outcome.sent)return false;
                if(!outcome.recordTool(toolId,group,message,callback,finish,target.getDetails().getState(),streamLoss,PhoneService.this::saveNotes))return true;
                if(immediateFinish(group) || line==null){disconnect("代接已挂断");return true;}
                try{
                    drainUntil=SystemClock.elapsedRealtime()+Math.max(3000,line.pending()+1200);
                    main.postDelayed(drain,120);
                }catch(RemoteException | RuntimeException e){outputLost.run();}
                return true;
            }
            public boolean cancelTool(String toolId){
                if(!active() || outcome.sent || !outcome.notes.cancel(toolId))return false;
                if(outcome.cancel(toolId))main.removeCallbacks(drain);
                saveNotes();return true;
            }
        },settings));
    }
    static boolean allowsVerdict(ContactsHelper.Match contact,boolean intervened,boolean pending){
        return contact==ContactsHelper.Match.STRANGER && !intervened && !pending;
    }
    private int pendingAudio(){
        try{return line==null?0:line.pending();}
        catch(RemoteException | RuntimeException e){outputLost.run();return 0;}
    }
    private void answer() {
        if(endRequested || !ringing() || !onlyCompetingCall(target)){release("用户或系统已接手",false);return;}
        ContactsHelper.Identity caller=identity(target.getDetails());
        if(lookup!=null && !lookup.identity.equals(caller)){
            identify(target,caller);return;
        }
        if(automaticAttempt && (ringerSilenced || !mayAutoAnswer() || (!config.auto() && !test))){
            failure("已停止自动代接");return;
        }
        if(!hasLine()){failure("电话音频已断开");return;}
        answerSent=true;phase="正在接通";lastStatus="";
        target.answer(VideoProfile.STATE_AUDIO_ONLY);
        Records.get(this).start(id,caller.hidden() || !caller.phoneNumber()?"":caller.number(),test);saved=true;
        main.postDelayed(acceptTimeout,8000);showNotice(false);LineAccess.refresh();
    }
    private void stateChanged(int state){
        if(state==Call.STATE_ACTIVE){
            if(endRequested){
                requestDisconnect(target);
                main.removeCallbacks(endWatchdog);
                main.postDelayed(endWatchdog,3000);
                refreshOverlay();
                return;
            }
            if(!answerSent){release("已由本人或其他应用接听",false);return;}
            if(!handback && !outcome.sent && line==null && opening==null)startAudio();
        }else if(state==Call.STATE_DISCONNECTING){
            disconnecting=true;
            cancelBackup();
            cancelStreamLoss();
            main.removeCallbacks(silenceCheck);main.removeCallbacks(drain);main.removeCallbacks(autoAnswer);
            closeModel();
            closeLine();
            if(mic.owned){setMuted(mic.release());if(config!=null)config.clearMicMutedByApp();}
            releaseWake();
            NotificationManager nm=getSystemService(NotificationManager.class);
            if(nm!=null)nm.cancel(NOTICE);
            main.removeCallbacks(endWatchdog);
            main.postDelayed(endWatchdog,5000);
            LineAccess.refresh();
        }else if(state==Call.STATE_DISCONNECTED || state==Call.STATE_HOLDING){
            release(state==Call.STATE_HOLDING?"通话已保留":endReason(target),false);
        }
        refreshOverlay();
    }
    // Preserve the synchronous mute snapshot before requesting mute and starting the audio worker.
    @SuppressWarnings("deprecation")
    private Boolean microphoneMuted(){
        try{
            CallAudioState audio=getCallAudioState();
            return audio==null?null:audio.isMuted();
        }catch(SecurityException e){return null;}
    }
    private void startSilence(){
        if(silence==null){
            silence=new SilenceMonitor();
            silence.start(SystemClock.elapsedRealtime());
        }
    }
    private void stopCallerAudio(){
        if(callerAudio!=null){callerAudio.stop();callerAudio=null;}
    }
    private void startAudio(){
        final String callId=id;
        Boolean muted=microphoneMuted();
        if(muted==null){failure("无法确认话筒静音状态");return;}
        mic.acquire(muted);
        if(config!=null && target!=null)config.markMicMutedByApp(muted,muteRecoveryKey(target.getDetails()),System.currentTimeMillis());
        setMuted(true);
        if(!hasLine()){failure("电话音频服务已断开");return;}
        boolean record=!test && config.recording();
        if(!test)startSilence();
        final CallerAudio capture=test?null:new CallerAudio(silence,model);
        callerAudio=capture;
        CallLine candidate=new CallLine(expectedLine,id,new CallLine.Input(){
            public void audio(byte[] b,int n){
                if(capture!=null)capture.capture(SystemClock.elapsedRealtime(),b,n);
            }
            public void lost(String reason){main.post(()->{if(matches(callId))streamClosed(reason);});}
        },test);
        opening=candidate;
        audioWorker.execute(()->{
            if(opening!=candidate)return;
            try{candidate.start(this,record);}
            catch(Exception e){main.post(()->{if(matches(callId) && opening==candidate)
                failure("未能开启电话音频 · "+(e.getMessage()==null?e.getClass().getSimpleName():e.getMessage()));});return;}
            main.post(()->{
                if(!matches(callId) || opening!=candidate)return; // release queued its close on the same worker.
                if(target.getDetails().getState()!=Call.STATE_ACTIVE || !hasLine()){failure("通话状态或电话音频已改变");return;}
                if(streamLoss.pending())return;
                main.removeCallbacks(acceptTimeout);
                opening=null;line=candidate;audioStarted=true;
                if(test){phase="线路测试中，说一句话并停顿，等待回放";main.postDelayed(lineTimeout,45000);}
                else{
                    talkLimit=new TalkLimit(()->{
                        if(matches(callId))disconnect(LIMIT_REASON);
                    });
                    main.postDelayed(talkLimit,MAX_TALK_MS);
                    enableMedia(startup);
                }
                showNotice(false);LineAccess.refresh();
            });
        });
    }
    private void disconnect(String reason){
        if(target==null || !answerSent || target.getDetails().getState()!=Call.STATE_ACTIVE)return;
        if(outcome.sent || handback)return;
        outcome.sent=true;outcome.requestedReason=reason;outcome.pending=null;
        mediaCallId=null;main.removeCallbacks(silenceCheck);main.removeCallbacks(drain);main.removeCallbacks(saveText);
        closeModel();
        Call call=target;
        backup=new DisconnectRetry(()->target==call?call.getDetails().getState():Call.STATE_DISCONNECTED,
                ()->requestDisconnect(call),this::handBackAfterFailedDisconnect);
        main.postDelayed(backup.retry,800);
        main.postDelayed(backup.verify,2300);
        phase="正在挂断";save(false,phase);
        requestDisconnect(call);
        LineAccess.refresh();
    }
    private static void requestDisconnect(Call call){
        try{call.disconnect();}
        catch(RuntimeException unavailable){android.util.Log.w("ReceptionistVoice","系统暂未接受本通挂断请求");}
    }
    static final class DisconnectRetry {
        final Runnable retry,verify;
        boolean cancelled;
        DisconnectRetry(java.util.function.IntSupplier originalState,Runnable disconnect,Runnable failed){
            retry=()->{if(!cancelled && originalState.getAsInt()==Call.STATE_ACTIVE)disconnect.run();};
            verify=()->{if(!cancelled && originalState.getAsInt()!=Call.STATE_DISCONNECTED)failed.run();};
        }
    }
    private void cancelBackup(){
        if(backup==null)return;
        backup.cancelled=true;main.removeCallbacks(backup.retry);main.removeCallbacks(backup.verify);backup=null;
    }
    private void handBackAfterFailedDisconnect(){
        cancelBackup();cancelStreamLoss();
        handback=true;phase=outcome.hangupFailed();
        if(talkLimit!=null){main.removeCallbacks(talkLimit);talkLimit.cancel();}
        closeLine();
        if(mic.owned){setMuted(mic.release());if(config!=null)config.clearMicMutedByApp();}
        lastStatus=phase;
        save(false,phase);showNotice(false);showNotice(true);LineAccess.refresh();
    }
    static boolean alreadyDisconnecting(boolean sent,int state){
        return sent || state==Call.STATE_DISCONNECTING || state==Call.STATE_DISCONNECTED;
    }
    private void streamClosed(String why){
        if(target==null || handback)return;
        stopCallerAudio();
        mediaCallId=null;
        int state=target.getDetails().getState();
        if(alreadyDisconnecting(outcome.sent,state))return;
        if(state!=Call.STATE_ACTIVE){failure(why);return;}
        if(streamLoss.pending())return;
        main.removeCallbacks(drain);
        streamLoss.start(why,SystemClock.uptimeMillis());
        main.postAtTime(confirmLoss,streamLoss.due);
    }
    private void cancelStreamLoss(){
        main.removeCallbacks(confirmLoss);
        streamLoss.cancel();
    }
    private void failure(String why){
        if(target==null || handback || outcome.sent)return;
        if(alreadyDisconnecting(false,target.getDetails().getState())){
            release(endReason(target),false);return;
        }
        if(!answerSent && ringing()){
            main.removeCallbacks(autoAnswer);
            closeModel();
            automaticAttempt=false;phase=why+"，手机继续响铃，可手动接听";
            lastStatus=phase;showNotice(false);LineAccess.refresh();return;
        }
        release(why+"，请接手当前通话",true);
        showNotice(true);
    }
    private void saveNotes(){
        save(false,outcome.sent?outcome.requestedReason:"通话中");
        Records.get(this).changed();main.post(LineAccess::refresh);
    }
    private void save(boolean ended,String state){
        if(!saved)return;
        CallNotes notes=outcome.notes;
        String summary=notes.note;
        if(ended && summary.isEmpty() && !lastCaller.isBlank())summary="来电者最后说：「"+lastCaller+"」";
        Records.get(this).update(id,notes.category,summary,text,state,notes.needsCallback,ended);
    }
    private void closeLine(){
        CallLine close=line!=null?line:opening;
        line=null;opening=null;
        if(close!=null)audioWorker.execute(()->{close.close();main.post(LineAccess::refresh);});
    }
    private void release(String state,boolean showReason){
        if(hasKnownRealTerminalCall())endSweepGate.onRealTerminalObserved();
        cancelBackup();main.removeCallbacks(silenceCheck);main.removeCallbacks(endWatchdog);
        main.removeCallbacks(autoAnswer);main.removeCallbacks(lineTimeout);main.removeCallbacks(acceptTimeout);
        main.removeCallbacks(drain);main.removeCallbacks(saveText);
        releaseWake();
        NotificationManager nm=getSystemService(NotificationManager.class);
        if(nm!=null)ResultNotice.clearServiceNotices(nm::cancel);
        if(target==null){endRequested=false;disconnecting=false;ringerSilenced=false;return;}
        cancelStreamLoss();
        if(talkLimit!=null){main.removeCallbacks(talkLimit);talkLimit.cancel();talkLimit=null;}
        closeModel();
        mediaCallId=null;
        closeLine();
        if(mic.owned){setMuted(mic.release());if(config!=null)config.clearMicMutedByApp();}
        else if(config!=null)config.clearMicMutedByApp();
        target.unregisterCallback(callback);
        CallNotes notes=outcome.notes;
        if(SilenceMonitor.END_REASON.equals(state) && notes.note.isBlank())notes.note="连续询问无人应答，自动挂断";
        save(true,state);
        boolean heardCaller=!lastCaller.isBlank() || (silence!=null && silence.heardCaller());
        if(saved && ResultNotice.eligible(audioStarted,test,notes.category,state,heardCaller))ResultNotice.publish(this,id,false);
        silence=null;handback=false;
        if(saved && audioStarted && !test)DeepSeekSummary.afterCall(config,id,notes.category,notes.note,text);
        automaticAttempt=false;endRequested=false;disconnecting=false;ringerSilenced=false;
        target=null;answerSent=false;audioStarted=false;test=false;saved=false;outcome.reset();expectedLine=null;lookup=null;phase="";text="";lastCaller="";
        if(showReason || !state.equals("已由本人或其他应用接听"))lastStatus=state;
        LineAccess.refresh();
        refreshOverlay();
    }
    private void showNotice(boolean error){
        if(checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED)return;
        NotificationManager nm=getSystemService(NotificationManager.class);
        if(!error && (endRequested || disconnecting || (ringing() && !running() && CallOverlay.showing()))){
            if(nm!=null)nm.cancel(NOTICE);
            return;
        }
        PendingIntent open=PendingIntent.getActivity(this,0,new Intent(this,MainActivity.class),PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b=new Notification.Builder(this,CHANNEL).setSmallIcon(R.drawable.ic_phone).setContentIntent(open)
                .setOnlyAlertOnce(true).setCategory(Notification.CATEGORY_SERVICE)
                .setTimeoutAfter(error?120_000L:(running()?MAX_TALK_MS+60_000L:90_000L))
                .setVisibility(Notification.VISIBILITY_PRIVATE).setShowWhen(false)
                .setContentTitle(error?"来电代接需要处理":"来电代接").setContentText(error?lastStatus:phase).setOngoing(!error).setAutoCancel(error);
        if(!error){
            String action=running()?"take":"answer";
            Intent command=new Intent(this,PhoneAction.class).setAction(action).putExtra("id",id);
            PendingIntent pi=PendingIntent.getBroadcast(this,id.hashCode(),command,PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT);
            b.addAction(new Notification.Action.Builder(null,running()?"本人接手":"让接线员接",pi).build());
            if(!running()){
                Intent rej=new Intent(this,PhoneAction.class).setAction("reject").putExtra("id",id);
                PendingIntent rpi=PendingIntent.getBroadcast(this,id.hashCode()^0x5A5A5A5A,rej,PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT);
                b.addAction(new Notification.Action.Builder(null,"拒接",rpi).build());
            }
        }
        ensureChannel(nm);
        nm.notify(error?ERROR_NOTICE:NOTICE,b.build());
    }
    @Override public void onDestroy(){
        main.removeCallbacks(deferredInit);
        boolean realTerminal=hasKnownRealTerminalCall();
        boolean competing=hasAnyCompetingCall();
        clearObservedCalls();
        boolean targetStoppedNormally=true;
        if(target!=null){
            Call.Details td=target.getDetails();
            int st=td==null?Call.STATE_NEW:td.getState();
            targetStoppedNormally=isTerminalCallSnapshot(endRequested,disconnecting,outcome.sent,st);
            release("电话服务已结束",false);
        }
        if(endSweepGate.onDestroy(realTerminal && targetStoppedNormally,targetStoppedNormally && !competing)){
            LineAccess.requestDialerBannerSweep(true);
        }
        releaseWake();LineAccess.unwatch(accessUpdate);LineAccess.unwatch(overlayUpdate);
        if(current==this){current=null;CallOverlay.serviceGone(this);}
        audioWorker.shutdown();super.onDestroy();
    }
}

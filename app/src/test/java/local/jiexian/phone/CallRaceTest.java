package local.jiexian.phone;

import android.os.IBinder;
import java.lang.reflect.Proxy;
import org.junit.Test;
import static org.junit.Assert.*;

public class CallRaceTest {
    @Test public void retryAndFinalCheckIgnoreRemovedOrReplacedCall(){
        int[] state={android.telecom.Call.STATE_ACTIVE},requests={0},alerts={0};
        var attempt=new PhoneService.DisconnectRetry(()->state[0],()->requests[0]++,()->alerts[0]++);
        attempt.retry.run();assertEquals(1,requests[0]);
        state[0]=android.telecom.Call.STATE_DISCONNECTED;
        attempt.retry.run();attempt.verify.run();
        assertEquals(1,requests[0]);assertEquals(0,alerts[0]);
    }
    @Test public void finalDeadlineRestoresMicEvenWhenDisconnectingSkipsTheRetry(){
        for(int state:new int[]{android.telecom.Call.STATE_ACTIVE,android.telecom.Call.STATE_DISCONNECTING}){
            var outcome=new PhoneService.CallOutcome();outcome.sent=true;outcome.requestedReason="代接已挂断";
            var mic=new PhoneService.MicState();mic.acquire(false);
            int[] requests={0};
            var attempt=new PhoneService.DisconnectRetry(()->state,()->requests[0]++,()->{
                assertEquals("自动挂断失败，请手动挂断或接手",outcome.hangupFailed());
                assertFalse(mic.release());
            });
            attempt.retry.run();assertTrue(outcome.sent);assertTrue(mic.owned);
            assertEquals(state==android.telecom.Call.STATE_ACTIVE?1:0,requests[0]);
            attempt.verify.run();assertFalse(outcome.sent);assertEquals("代接已挂断",outcome.requestedReason);assertFalse(mic.owned);
            assertTrue(PhoneService.actionAllowed("take",state,outcome.sent));
        }
    }
    @Test public void handbackShowsRestoredMicAndOwnerCanMuteAgainWhileActive(){
        for(boolean original:new boolean[]{false,true}){
            var mic=new PhoneService.MicState();mic.acquire(original);
            assertTrue(mic.muted);mic.release();
            assertEquals(original,mic.muted);assertFalse(mic.owned);
            assertTrue(mic.canToggle(false,true,android.telecom.Call.STATE_ACTIVE));
            assertEquals(!original,mic.toggle());assertEquals(!original,mic.muted);
            assertFalse(mic.canToggle(false,true,android.telecom.Call.STATE_DISCONNECTING));
        }
    }
    @Test public void lateLocalEndAfterHandbackClearsAlertAndKeepsEmptySilenceResultQuiet(){
        var outcome=new PhoneService.CallOutcome();outcome.sent=true;outcome.requestedReason=SilenceMonitor.END_REASON;
        outcome.hangupFailed();
        String state=outcome.endReason(android.telecom.DisconnectCause.LOCAL);
        assertEquals(SilenceMonitor.END_REASON,state);
        assertFalse(ResultNotice.eligible(true,false,"",state,false));
        assertTrue(ResultNotice.eligible(true,false,"",state,true));
        var cleared=new java.util.ArrayList<Integer>();
        ResultNotice.clearServiceNotices(cleared::add);
        assertEquals(java.util.List.of(701,702),cleared);
        outcome.reset();assertEquals("本机已结束通话",outcome.endReason(android.telecom.DisconnectCause.LOCAL));
    }
    @Test public void handbackInterventionOrRemoteDisconnectOverridesOriginalSilenceReason(){
        for(boolean toggle:new boolean[]{false,true}){
            var outcome=new PhoneService.CallOutcome();
            var mic=new PhoneService.MicState();mic.acquire(false);
            outcome.sent=true;outcome.requestedReason=SilenceMonitor.END_REASON;
            outcome.hangupFailed();mic.release();
            if(toggle)assertTrue(outcome.toggleMic(mic)); // muting an already restored, open microphone
            String remote=outcome.endReason(android.telecom.DisconnectCause.REMOTE);
            assertEquals("对方已挂断",remote);assertTrue(ResultNotice.eligible(true,false,"",remote,false));
            String local=outcome.endReason(android.telecom.DisconnectCause.LOCAL);
            assertEquals(toggle?"本机已结束通话":SilenceMonitor.END_REASON,local);
            assertEquals(toggle,ResultNotice.eligible(true,false,"",local,false));
            outcome.reset();assertFalse(outcome.ownerIntervened);
        }
    }
    @Test public void ownerCanTakeDuringDisconnectingBeforeDeadline(){
        int state=android.telecom.Call.STATE_DISCONNECTING;
        assertTrue(PhoneService.actionAllowed("take",state,true));
        assertTrue(PhoneService.actionAllowed("take",state,false));
        assertFalse(PhoneService.actionAllowed("answer",state,false));
        assertFalse(PhoneService.actionAllowed("take",android.telecom.Call.STATE_DISCONNECTED,true));
    }
    @Test public void synchronousGuideCaptionCanReleaseItsSessionBeforeGuideReturns(){
        var monitor=new SilenceMonitor();var current=new SilenceMonitor[]{monitor};
        var selection=new VoiceEngine.Selection(Config.GEMINI,"test","Kore");
        var engine=new GeminiLiveEngine(null,new VoiceEngine.Events(){
            public void ready(){} public void failed(String why){fail(why);}
            public void captions(String words,String lastCaller){current[0]=null;}
        },"陌生",selection){@Override boolean send(org.json.JSONObject event){return true;}};
        assertTrue(engine.guide("问下什么时候到"));
        assertFalse(PhoneService.sameGuideSession(engine,null,monitor,current[0]));
        assertFalse(PhoneService.sameGuideSession(engine,engine,monitor,current[0]));
    }
    @Test public void localHangupRequiresAnUnqualifiedOwnerCommand(){
        for(String command:new String[]{"不需要直接挂"," 直接，挂断！","马上挂","把电话挂了"})assertTrue(PhoneService.immediateHangup(command));
        for(String guide:new String[]{"说不需要然后挂掉","问他哪家机构","让他发微信说","别挂断","告诉对方直接挂"})assertFalse(PhoneService.immediateHangup(guide));
        assertTrue(SocketVoiceEngine.guidePrompt("说不需要然后挂掉").contains("传话后立即调用 finish_call"));
    }
    @Test public void sideVerdictCannotOverruleContactOrOwner(){
        assertTrue(PhoneService.allowsVerdict(ContactsHelper.Match.STRANGER,false,false));
        assertFalse(PhoneService.allowsVerdict(ContactsHelper.Match.CONTACT,false,false));
        assertFalse(PhoneService.allowsVerdict(null,false,false));
        assertFalse(PhoneService.allowsVerdict(ContactsHelper.Match.UNAVAILABLE,false,false));
        var mic=new PhoneService.MicState();mic.acquire(false);
        var outcome=new PhoneService.CallOutcome();outcome.toggleMic(mic);outcome.toggleMic(mic);
        assertFalse(PhoneService.allowsVerdict(ContactsHelper.Match.STRANGER,outcome.ownerIntervened,false));
        assertFalse(PhoneService.allowsVerdict(ContactsHelper.Match.STRANGER,false,true));
    }
    @Test public void staleOpenMicSnapshotBeforeMuteAckKeepsSideVerdictEnabled(){
        var mic=new PhoneService.MicState();
        var outcome=new PhoneService.CallOutcome();
        mic.acquire(false);
        outcome.observeMute(mic,false,false);
        assertTrue(mic.awaitingAck);
        assertTrue(mic.muted);
        assertFalse(mic.actual);
        assertFalse(outcome.ownerIntervened);
        outcome.observeMute(mic,true,false);
        assertTrue(mic.actual);
        assertFalse(mic.awaitingAck);
        assertTrue(PhoneService.allowsVerdict(ContactsHelper.Match.STRANGER,outcome.ownerIntervened,false));
    }
    @Test public void nativeUnmuteDuringReceptionBlocksAutomaticVerdicts(){
        var mic=new PhoneService.MicState();
        var outcome=new PhoneService.CallOutcome();
        mic.acquire(false);
        outcome.observeMute(mic,true,false);
        assertTrue(PhoneService.allowsVerdict(ContactsHelper.Match.STRANGER,outcome.ownerIntervened,false));
        outcome.observeMute(mic,false,false);
        assertFalse(mic.muted);
        assertFalse(mic.requested);
        assertFalse(PhoneService.allowsVerdict(ContactsHelper.Match.STRANGER,outcome.ownerIntervened,false));
        outcome.observeMute(mic,true,false);
        assertTrue(mic.requested);
        assertTrue(outcome.ownerIntervened);
    }
    @Test public void handbackRestoreEchoAndNativeMuteHaveDifferentLocalEndReasons(){
        var mic=new PhoneService.MicState();
        var outcome=new PhoneService.CallOutcome();
        mic.acquire(false);
        outcome.observeMute(mic,true,false);
        outcome.sent=true;
        outcome.requestedReason=SilenceMonitor.END_REASON;
        outcome.hangupFailed();
        assertFalse(mic.release());
        outcome.observeMute(mic,true,true);
        assertTrue(mic.awaitingAck);
        assertFalse(mic.muted);
        assertFalse(outcome.ownerIntervened);
        outcome.observeMute(mic,false,true);
        assertFalse(mic.awaitingAck);
        assertFalse(outcome.ownerIntervened);
        int local=android.telecom.DisconnectCause.LOCAL;
        assertEquals(SilenceMonitor.END_REASON,outcome.endReason(local));
        assertFalse(ResultNotice.eligible(true,false,"",outcome.endReason(local),false));

        outcome.observeMute(mic,true,true);
        assertTrue(mic.muted);
        assertTrue(outcome.ownerIntervened);
        assertEquals("本机已结束通话",outcome.endReason(local));
        assertTrue(ResultNotice.eligible(true,false,"",outcome.endReason(local),false));
    }
    @Test public void micStartsMutedCanToggleAndRestoresOriginalOnTakeover(){
        for(boolean original:new boolean[]{false,true}){
            var mic=new PhoneService.MicState();
            mic.acquire(original);assertTrue(mic.owned);assertTrue(mic.muted);
            assertFalse(mic.toggle());assertTrue(mic.toggle());assertFalse(mic.toggle());
            assertEquals(original,mic.release());assertFalse(mic.owned);
        }
    }
    @Test public void guideCancelsOnlyUnsentFinishAndKeepsItsRecordedInformation(){
        var outcome=new PhoneService.CallOutcome();
        outcome.recordTool("end","配送","放门口",false,true,android.telecom.Call.STATE_ACTIVE,new PhoneService.StreamLoss(),()->{});
        assertTrue(outcome.resumeAfterGuide());assertNull(outcome.pending);
        assertEquals("放门口",outcome.notes.note);
        outcome.pending="next";outcome.sent=true;
        assertFalse(outcome.resumeAfterGuide());assertEquals("next",outcome.pending);
    }
    private static CallLine brokenOutput(Exception failure,int[] attempts)throws Exception{
        var binder=(ILineAudio)Proxy.newProxyInstance(CallRaceTest.class.getClassLoader(),new Class[]{ILineAudio.class},
                (proxy,method,args)->{attempts[0]++;throw failure;});
        var line=new CallLine(binder,"call",null,false);
        // Exercise the live CallLine binder methods without opening Android audio devices.
        var open=CallLine.class.getDeclaredField("open");
        open.setAccessible(true);open.setBoolean(line,true);
        return line;
    }
    @Test public void playFailureFollowedByRemoteHangupAt100msDoesNotAlert()throws Exception{
        var loss=new PhoneService.StreamLoss();
        int[] attempts={0};
        var line=brokenOutput(new IllegalStateException("enqueue stopped"),attempts);
        Runnable closed=()->loss.start("电话音频中断",0);
        loss.play(line,new byte[2],closed);
        assertTrue(loss.pending());
        loss.play(line,new byte[2],()->fail("duplicate play failure"));
        assertEquals(0,loss.interrupt(line,()->fail("duplicate interrupt failure")));
        assertEquals(1,attempts[0]);
        assertNull(loss.confirm(100,android.telecom.Call.STATE_DISCONNECTED,false));
        loss.cancel();
        assertNull(loss.confirm(600,android.telecom.Call.STATE_ACTIVE,false));
    }
    @Test public void binderFailureFromPlayOrInterruptAlertsOnlyAfter600msActive()throws Exception{
        for(boolean interrupt:new boolean[]{false,true}){
            var loss=new PhoneService.StreamLoss();
            int[] attempts={0};
            var line=brokenOutput(new android.os.RemoteException("line closed"),attempts);
            Runnable closed=()->loss.start("电话音频中断",25);
            if(interrupt)assertEquals(0,loss.interrupt(line,closed));
            else loss.play(line,new byte[2],closed);
            assertEquals(1,attempts[0]);
            assertNull(loss.confirm(624,android.telecom.Call.STATE_ACTIVE,false));
            assertEquals("电话音频中断",loss.confirm(625,android.telecom.Call.STATE_ACTIVE,false));
        }
    }
    @Test public void finishDuringEofGracePreservesDeliveryForResultNotification(){
        var loss=new PhoneService.StreamLoss();
        var outcome=new PhoneService.CallOutcome();
        loss.start("EOF",0);
        assertNull(loss.confirm(100,android.telecom.Call.STATE_ACTIVE,false));
        var saved=new java.util.ArrayList<Records.Recent>();
        Runnable persist=()->saved.add(new Records.Recent("call",0,outcome.notes.category,outcome.notes.note,
                "通话中","",outcome.notes.needsCallback));
        assertFalse(outcome.recordTool("finish","配送","外卖放门口",false,true,android.telecom.Call.STATE_ACTIVE,loss,persist));
        assertEquals("finish",outcome.pending);
        assertTrue(loss.pending());assertFalse(outcome.sent);
        loss.cancel(); // Telecom delivered DISCONNECTED before the grace timer.
        assertNull(loss.confirm(600,android.telecom.Call.STATE_DISCONNECTED,outcome.sent));
        assertEquals(1,saved.size());
        Records.Recent row=saved.get(0);
        assertTrue(ResultNotice.eligible(true,false,outcome.notes.category));
        assertEquals("配送",row.label());assertEquals("外卖放门口",row.summary());
        assertEquals(row.summary(),outcome.notes.note);
    }
    @Test public void disconnectingFinishUpdatesNotesWithoutRequestingAnotherHangup(){
        var outcome=new PhoneService.CallOutcome();
        var saved=new java.util.ArrayList<String>();
        assertFalse(outcome.recordTool("late","熟人","请回电",true,true,android.telecom.Call.STATE_DISCONNECTING,new PhoneService.StreamLoss(),
                ()->saved.add(outcome.notes.note)));
        assertNull(outcome.pending);assertTrue(outcome.notes.needsCallback);
        assertEquals(java.util.List.of("请回电"),saved);
    }
    @Test public void remoteDisconnectWithin100msOfEofDoesNotRaiseAnAudioFault(){
        var loss=new PhoneService.StreamLoss();
        loss.start("EOF",0);
        assertNull(loss.confirm(100,android.telecom.Call.STATE_DISCONNECTED,false));
        loss.cancel();
        assertFalse(loss.pending());
        assertNull(loss.confirm(610,android.telecom.Call.STATE_ACTIVE,false));
    }
    @Test public void persistentActiveStreamLossReportsOnceAfterGracePeriod(){
        var loss=new PhoneService.StreamLoss();
        loss.start("电话音频中断",10);
        assertNull(loss.confirm(609,android.telecom.Call.STATE_ACTIVE,false));
        assertEquals("电话音频中断",loss.confirm(611,android.telecom.Call.STATE_ACTIVE,false));
        assertNull(loss.confirm(612,android.telecom.Call.STATE_ACTIVE,false));
    }
    @Test public void lateNumberPresentationAndRepeatedNumbersInvalidateOldDecisions(){
        var hidden=new ContactsHelper.Identity(null,2);
        var visible=new ContactsHelper.Identity("13800138000",1);
        var old=new ContactsHelper.Lookup(hidden);old.result=ContactsHelper.Match.STRANGER;
        assertTrue(old.permits(hidden,true,true));
        assertFalse(old.permits(visible,true,true));
        assertFalse(old.permits(new ContactsHelper.Identity(null,1),true,true));
        var again=new ContactsHelper.Lookup(hidden);
        assertFalse(old.current(again,hidden));
        assertFalse(again.permits(hidden,true,true)); // New lookup is still unresolved.
    }
    @Test public void modelHandshakeCannotUseDeadRemovedOrReplacementAudioService(){
        Object original=new Object();
        assertTrue(PhoneService.sameLiveLine(original,original,true));
        assertFalse(PhoneService.sameLiveLine(original,original,false));
        assertFalse(PhoneService.sameLiveLine(original,null,false));
        assertFalse(PhoneService.sameLiveLine(original,new Object(),true));
        var decision=new ContactsHelper.Lookup(new ContactsHelper.Identity(null,2));
        decision.result=ContactsHelper.Match.STRANGER;
        assertFalse(decision.permits(decision.identity,true,false));
    }
    @Test public void changedIdentityRetainsOnlyAnExplicitManualRequest(){
        var initial=new ContactsHelper.Lookup(new ContactsHelper.Identity(null,2));
        var first=initial.replacement(new ContactsHelper.Identity("23456789",1),true);
        var latest=first.replacement(new ContactsHelper.Identity("23456789",1,"sip"),false);
        assertTrue(latest.manualPending);assertFalse(latest.resolved);
        assertFalse(first.current(latest,latest.identity));
        assertFalse(initial.replacement(first.identity,false).manualPending);
    }
    @Test public void audioLossIsNormalOnlyAfterDisconnectStarts(){
        assertTrue(PhoneService.alreadyDisconnecting(true,android.telecom.Call.STATE_ACTIVE));
        assertTrue(PhoneService.alreadyDisconnecting(false,android.telecom.Call.STATE_DISCONNECTING));
        assertTrue(PhoneService.alreadyDisconnecting(false,android.telecom.Call.STATE_DISCONNECTED));
        assertFalse(PhoneService.alreadyDisconnecting(false,android.telecom.Call.STATE_ACTIVE));
    }
    private IBinder binder(){
        return (IBinder)Proxy.newProxyInstance(getClass().getClassLoader(),new Class[]{IBinder.class},
                (proxy,method,args)->method.getName().equals("isBinderAlive")?true:null);
    }
    @Test public void staleProbeCannotPublishSuccessOrFailureOverNewBinding(){
        var state=new LineAccess.BindingState();IBinder first=binder(),second=binder();
        long old=state.advance(first);
        state.advance(null);assertFalse(state.current(old,first));
        long now=state.advance(second);
        assertFalse(state.current(old,first));assertFalse(state.current(now,first));assertTrue(state.current(now,second));
        state.advance(first);assertFalse(state.current(old,first));
    }
    @Test public void sentDisconnectCannotBeCancelled(){
        var end=new PhoneService.CallOutcome();end.pending="one";
        assertFalse(end.cancel("two"));assertFalse(end.sent);assertTrue(end.cancel("one"));
        end.pending="two";end.sent=true;assertFalse(end.cancel("two"));
        end.reset();assertFalse(end.sent);assertNull(end.pending);
    }
}

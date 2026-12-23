package local.jiexian.phone;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.*;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;

public final class MainActivity extends Screen {
    private TextView engineBadge,audioPill,contactsPill,keyPill,overlayPill,lineStatus,autoSubtitle,armNote;
    private TextView callBadge,callText,captionsEmpty;
    private Button contacts,lineRegion,grant,keyButton,overlayGrant,arm,manual,rejectBtn,answerSelf,take,mic,sendGuide;
    private LinearLayout permissionBox,callCard,ringRow,actionRow,coaching,captionBox,history;
    private String renderedCallId="",setupNotice="";
    private CaptionScroll captionScroll;
    private EditText guideText;
    private String draftCall="";
    private Switch auto;
    private Config config;
    private boolean drawing;
    private String historyKey="",callState="",captionsShown="";
    private Boolean micOpen,armShown;
    private final LineAccess.Listener updates=this::render;
    private final Runnable expiry=this::render;
    private final Runnable chipRetry=this::render;
    private final ChipRow chips=new ChipRow(chipRetry);

    @Override public void onCreate(Bundle b){
        super.onCreate(b);config=new Config(this);LineAccess.init(this);
        buildHeader();
        buildCallCard();
        buildOverview();
        buildHistory();
        if(checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED
                && !config.prefs.getBoolean("askedNotifications",false)){
            config.prefs.edit().putBoolean("askedNotifications",true).apply();
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS},41);
        }
    }

    private void buildHeader(){
        top.setVisibility(View.VISIBLE);top.setPadding(dp(20),dp(14),dp(16),dp(6));
        LinearLayout r=row(top);
        LinearLayout titles=column();
        titles.addView(text("来电代接",27,INK,true),wide());
        LinearLayout sub=row(titles);sub.setPadding(0,dp(8),0,0);
        engineBadge=badge(sub,"",TEAL,TEAL_SOFT);
        r.addView(titles,weight(1));
        Button settings=small(r,"设置与音色",Tone.OUTLINE,()->startActivity(new Intent(this,SettingsActivity.class)));
        settings.setMinHeight(dp(42));settings.setMinimumHeight(dp(42));
    }

    private void buildCallCard(){
        callCard=card(body);callCard.setVisibility(View.GONE);
        LinearLayout head=row(callCard);
        callBadge=badge(head,"",AMBER,AMBER_SOFT);
        spacer(head);
        callText=text("",17,INK,true);callText.setPadding(0,dp(12),0,dp(2));callCard.addView(callText,wide());

        captionScroll=new CaptionScroll(this,dp(300));captionScroll.setVerticalScrollBarEnabled(false);
        captionScroll.setNestedScrollingEnabled(true);
        captionBox=column();captionBox.setPadding(0,0,0,dp(4));
        captionScroll.addView(captionBox,new FrameLayout.LayoutParams(-1,-2));
        LinearLayout.LayoutParams lp=wide();lp.topMargin=dp(6);callCard.addView(captionScroll,lp);
        captionsEmpty=note(callCard,"实时字幕会显示在这里");captionsEmpty.setVisibility(View.GONE);

        coaching=column();coaching.setVisibility(View.GONE);
        LinearLayout.LayoutParams clp=wide();clp.topMargin=dp(14);callCard.addView(coaching,clp);
        coaching.setBackground(round(FIELD,16,LINE));coaching.setPadding(dp(12),dp(10),dp(12),dp(12));
        TextView title=text("实时文字指导",13.5f,BODY,true);title.setPadding(0,dp(2),0,0);coaching.addView(title,wide());
        Flow quick=flow(coaching,8,8);
        for(int i=0;i<3;i++){
            TextView chip=chip(quick,"",()->{});
            chips.bind(chip,choice->{
                PhoneService service=PhoneService.current;
                if(service!=null && service.matches(choice.callId()) && !service.quickGuide(choice.chip().prompt()))
                    message(service.guideFailure());
            });
        }
        LinearLayout send=row(coaching);((LinearLayout.LayoutParams)send.getLayoutParams()).topMargin=dp(10);
        guideText=input(null,"打字让接线员替你问…","",InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        guideText.setMaxLines(4);
        guideText.addTextChangedListener(new android.text.TextWatcher(){
            public void beforeTextChanged(CharSequence s,int start,int count,int after){}
            public void onTextChanged(CharSequence s,int start,int before,int count){
                PhoneService service=PhoneService.current;
                if(!drawing && service!=null && draftCall.equals(service.activeRecordId()))service.editGuide(s.toString());
            }
            public void afterTextChanged(android.text.Editable s){}
        });
        send.addView(guideText,weight(1));gap(send,8);
        sendGuide=button(null,"发送",Tone.PRIMARY,this::sendGuide);
        send.addView(sendGuide,new LinearLayout.LayoutParams(-2,-2));

        // Ringing fallback (overlay not permitted): hero AI button on top, left-reject / right-answer below.
        ringRow=column();
        LinearLayout.LayoutParams rlp=wide();rlp.topMargin=dp(12);callCard.addView(ringRow,rlp);
        manual=button(null,"立即 AI 接管",Tone.PRIMARY,()->{});
        bindAction(manual,"answer");
        manual.setMinHeight(dp(54));manual.setTextSize(16.5f);manual.setSingleLine(true);
        ringRow.addView(manual,wide());
        LinearLayout bottomRing=row(null);
        LinearLayout.LayoutParams brlp=wide();brlp.topMargin=dp(10);ringRow.addView(bottomRing,brlp);
        rejectBtn=button(null,"拒接",Tone.DANGER_SOLID,()->{});
        bindAction(rejectBtn,"reject");
        rejectBtn.setMinHeight(dp(50));rejectBtn.setTextSize(15.5f);rejectBtn.setSingleLine(true);
        bottomRing.addView(rejectBtn,new LinearLayout.LayoutParams(0,-2,1));gap(bottomRing,10);
        answerSelf=button(null,"我自己接听",Tone.GO,()->{});
        bindAction(answerSelf,"self");
        answerSelf.setMinHeight(dp(50));answerSelf.setTextSize(15.5f);answerSelf.setSingleLine(true);
        bottomRing.addView(answerSelf,new LinearLayout.LayoutParams(0,-2,1));
        actionRow=row(callCard);((LinearLayout.LayoutParams)actionRow.getLayoutParams()).topMargin=dp(12);
        actionRow.setGravity(Gravity.CENTER_VERTICAL);
        mic=button(null,"",Tone.NEUTRAL,()->{if(PhoneService.current!=null)PhoneService.current.toggleMicMute();});
        mic.setTextSize(13.5f);mic.setMaxLines(2);
        actionRow.addView(mic,new LinearLayout.LayoutParams(0,-2,1.45f));gap(actionRow,10);
        take=button(null,"本人接手",Tone.PRIMARY,()->{});
        bindAction(take,"take");
        take.setMinHeight(dp(54));take.setTextSize(16);
        actionRow.addView(take,new LinearLayout.LayoutParams(0,-2,1));
    }

    private void bindAction(Button button,String command){
        new TapBinding<>(()->renderedCallId,(String expected)->{
            PhoneService service=PhoneService.current;
            if(service!=null)service.action(command,expected);
        }).bind(button);
    }
    private void sendGuide(){
        PhoneService service=PhoneService.current;
        String words=guideText.getText().toString();
        if(words.isBlank()){guideText.requestFocus();return;}
        if(service==null || !service.guide(words))message(service==null?"暂时无法发送，接线员恢复对话后可再试":service.guideFailure());
    }

    private void buildOverview(){
        LinearLayout box=section("值守状态");
        Flow pills=flow(box,8,8);
        audioPill=badge(null,"",GREEN,GREEN_SOFT);pills.addView(audioPill);
        contactsPill=badge(null,"",GREEN,GREEN_SOFT);pills.addView(contactsPill);
        keyPill=badge(null,"",GREEN,GREEN_SOFT);pills.addView(keyPill);
        overlayPill=badge(null,"",GREEN,GREEN_SOFT);pills.addView(overlayPill);
        lineStatus=note(box,"");lineStatus.setPadding(0,dp(10),0,0);
        permissionBox=column();box.addView(permissionBox,wide());
        grant=button(permissionBox,"授权电话音频",Tone.WARN,LineAccess::request);
        contacts=button(permissionBox,"授权读取通讯录",Tone.WARN,()->requestPermissions(new String[]{Manifest.permission.READ_CONTACTS},42));
        lineRegion=button(permissionBox,"授权识别来电 SIM 地区",Tone.WARN,()->requestPermissions(new String[]{Manifest.permission.READ_PHONE_STATE},43));
        keyButton=button(permissionBox,"填写引擎密钥",Tone.WARN,()->startActivity(new Intent(this,SettingsActivity.class)));
        overlayGrant=button(permissionBox,"开启通话悬浮窗",Tone.WARN,this::openOverlaySettings);
        LinearLayout quickTools=row(box);((LinearLayout.LayoutParams)quickTools.getLayoutParams()).topMargin=dp(10);
        Button oneTap=small(null,"⚡ 一键配齐防杀与悬浮窗",Tone.TONAL,()->{
            setupNotice="正在通过 Shizuku / Root 自动配置系统权限…";
            lineStatus.setText(setupNotice);
            LineAccess.oneTapSetup(this,msg->{setupNotice=msg;render();});
        });
        quickTools.addView(oneTap,weight(1));gap(quickTools,8);
        Button diag=small(null,"机型线路自检",Tone.OUTLINE,()->LineAccess.runDiagnostics(info->{
            if(!isDestroyed())new android.app.AlertDialog.Builder(this).setTitle("外版机型与线路自检").setMessage(info).setPositiveButton("确定",null).show();
        }));
        quickTools.addView(diag,new LinearLayout.LayoutParams(-2,-2));
        divider(box);
        TextView[] sub=new TextView[1];
        auto=switchRow(box,"陌生来电自动代接","",sub);autoSubtitle=sub[0];
        auto.setOnCheckedChangeListener((v,yes)->{
            if(drawing)return;
            if(yes && (!ContactsHelper.allowed(this) || !config.hasCredentials(config.engine()) || LineAccess.line==null)){
                message("请先授予通讯录和电话音频权限，并填写所选引擎的凭证");render();return;
            }
            config.auto(yes);
            if(yes && PhoneService.current!=null)PhoneService.current.reevaluateAutoAnswer();
            render();
        });
        divider(box);
        LinearLayout armRow=row(box);
        LinearLayout armText=column();
        armText.addView(text("线路回放测试",14.5f,INK,true),wide());
        TextView armSub=text("下一通陌生来电接起后回放你的声音",12.5f,MUTED,false);armSub.setPadding(0,dp(4),0,0);armText.addView(armSub,wide());
        armRow.addView(armText,weight(1));gap(armRow,10);
        arm=small(armRow,"测试回放",Tone.OUTLINE,()->{
            boolean enable=!PhoneService.armed();PhoneService.arm(enable);
            LineAccess.main.removeCallbacks(expiry);
            if(enable)LineAccess.main.postDelayed(expiry,120050);
            render();
        });
        armNote=text("接下来两分钟内的第一通陌生来电可自动接起。听到提示音后说一句话，停顿后会听到回放。",13,AMBER,false);
        armNote.setBackground(round(AMBER_SOFT,12,0));armNote.setPadding(dp(12),dp(10),dp(12),dp(10));
        LinearLayout.LayoutParams alp=wide();alp.topMargin=dp(10);box.addView(armNote,alp);armNote.setVisibility(View.GONE);
    }

    private void openOverlaySettings(){
        Uri pkg=Uri.parse("package:"+getPackageName());
        try{startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,pkg));}
        catch(RuntimeException e){
            try{startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,pkg));}
            catch(RuntimeException again){message("请在系统设置的应用管理中为「来电代接」开启悬浮窗权限");}
        }
    }

    private void buildHistory(){
        LinearLayout head=row(body);head.setPadding(dp(4),dp(22),dp(4),dp(2));
        head.addView(text("接听记录",17,INK,true));
        history=column();body.addView(history,wide());
    }

    @Override public void onRequestPermissionsResult(int request,String[] names,int[] results){
        super.onRequestPermissionsResult(request,names,results);
        if(request==42 || request==43)render();
    }
    // The call overlay is the single in-call surface whenever it is showing; the home card only fills in without it.
    @Override protected void onResume(){super.onResume();render();}
    @Override protected void onStart(){super.onStart();LineAccess.watch(updates);LineAccess.connect();historyKey="";render();}
    @Override protected void onStop(){LineAccess.unwatch(updates);LineAccess.main.removeCallbacks(chipRetry);super.onStop();}
    @Override protected void onDestroy(){LineAccess.main.removeCallbacks(expiry);LineAccess.main.removeCallbacks(chipRetry);super.onDestroy();}

    private void render(){
        drawing=true;
        boolean permitted=ContactsHelper.allowed(this);
        boolean simRegion=checkSelfPermission(Manifest.permission.READ_PHONE_STATE)==PackageManager.PERMISSION_GRANTED;
        boolean lineReady=LineAccess.line!=null;
        String engine=config.engine();
        boolean keyed=config.hasCredentials(engine);
        String name=Config.providerDisplayName(engine);
        engineBadge.setText(name+" · "+config.model(engine));
        restyle(audioPill,lineReady?"● 电话音频 · 就绪":"● 电话音频 · 未就绪",lineReady?GREEN:AMBER,lineReady?GREEN_SOFT:AMBER_SOFT);
        restyle(contactsPill,permitted?"● 通讯录 · 已授权":"● 通讯录 · 未授权",permitted?GREEN:AMBER,permitted?GREEN_SOFT:AMBER_SOFT);
        restyle(keyPill,"● "+name+" · "+(keyed?"已保存":"待填写"),keyed?GREEN:AMBER,keyed?GREEN_SOFT:AMBER_SOFT);
        String baseStatus=setupNotice.isEmpty()?LineAccess.status:(LineAccess.status+" · "+setupNotice);
        lineStatus.setText(baseStatus+(permitted?"":" · 未授通讯录时仅可手动代接"));
        lineStatus.setTextColor(lineReady?MUTED:AMBER);
        grant.setVisibility(lineReady?View.GONE:View.VISIBLE);
        contacts.setVisibility(permitted?View.GONE:View.VISIBLE);
        lineRegion.setVisibility(simRegion?View.GONE:View.VISIBLE);
        keyButton.setVisibility(keyed?View.GONE:View.VISIBLE);
        boolean overlay=CallOverlay.allowed(this);
        restyle(overlayPill,overlay?"● 通话悬浮窗 · 已开启":"● 通话悬浮窗 · 未开启",overlay?GREEN:AMBER,overlay?GREEN_SOFT:AMBER_SOFT);
        overlayGrant.setVisibility(overlay?View.GONE:View.VISIBLE);
        permissionBox.setVisibility(lineReady && permitted && simRegion && keyed && overlay?View.GONE:View.VISIBLE);
        autoSubtitle.setText("响 "+config.ringDelaySec()+" 秒后自动接起 · 通讯录熟人不抢接");
        auto.setChecked(permitted && config.auto());

        boolean armed=PhoneService.armed();
        arm.setEnabled(permitted && lineReady);
        if(armShown==null || armShown!=armed){
            armShown=armed;arm.setText(armed?"取消回放测试":"测试回放");paint(arm,armed?Tone.WARN_SOLID:Tone.OUTLINE);
        }
        armNote.setVisibility(armed?View.VISIBLE:View.GONE);

        PhoneService service=PhoneService.current;
        boolean ringing=service!=null && service.ringing(),running=service!=null && service.running();
        String phase=service==null?"":service.phase();
        boolean live=!phase.isEmpty();
        if(phase.isEmpty())phase=PhoneService.lastStatus;
        String callId=service==null?"":service.activeRecordId();
        renderedCallId=callId;
        if(!draftCall.isEmpty() && !draftCall.equals(callId)){
            // The call this draft belonged to has ended: only now may the draft and keyboard go.
            if(guideText.hasFocus()){hideKeyboard(guideText);guideText.clearFocus();}
            guideText.setText("");draftCall="";
        }
        boolean available=service!=null && service.coachingAvailable();
        if(available)draftCall=callId;
        if(!draftCall.isEmpty() && !TextUtils.equals(guideText.getText(),service.guideDraft())){
            guideText.setText(service.guideDraft());caretToEnd(guideText);
        }
        String words=service==null?"":service.captions();

        // One in-call surface at a time: while the overlay is up, the home card steps aside.
        boolean showCall=!CallOverlay.showing() && (ringing || running || !phase.isEmpty() || !draftCall.isEmpty() || !words.isEmpty());
        callCard.setVisibility(showCall?View.VISIBLE:View.GONE);
        if(showCall){
            String state=ringing && !running?"ring":running?(available?"talk":"connect"):live?"live":"ended";
            if(!state.equals(callState)){
                callState=state;
                switch(state){
                    case "ring" -> {restyle(callBadge,"● 来电响铃中",AMBER,AMBER_SOFT);callCard.setBackground(round(CARD,20,0xFFFCD34D));}
                    case "talk" -> {restyle(callBadge,"● 接线员通话中",GREEN,GREEN_SOFT);callCard.setBackground(round(CARD,20,0xFF86EFAC));}
                    case "connect","live" -> {restyle(callBadge,"● 正在处理来电",TEAL,TEAL_SOFT);callCard.setBackground(round(CARD,20,0xFF5EEAD4));}
                    default -> {restyle(callBadge,"上一通代接",SLATE,SLATE_SOFT);callCard.setBackground(round(CARD,20,LINE));}
                }
            }
            callText.setText(phase.isEmpty()?"通话处理中":phase);
            callText.setTextColor("ended".equals(state)?BODY:INK);
        }
        ringRow.setVisibility(ringing && !running?View.VISIBLE:View.GONE);
        boolean coachingVisible=!draftCall.isEmpty();
        coaching.setVisibility(coachingVisible?View.VISIBLE:View.GONE);
        boolean micEnabled=service!=null && service.micToggleAvailable();
        boolean micVisible=service!=null && service.micVisible();
        mic.setVisibility(micVisible?View.VISIBLE:View.GONE);
        take.setVisibility(running?View.VISIBLE:View.GONE);
        actionRow.setVisibility(coachingVisible || running?View.VISIBLE:View.GONE);
        boolean waiting=service!=null && service.guidePending();
        mic.setEnabled(micEnabled);sendGuide.setEnabled(available && !waiting);
        sendGuide.setText(waiting?"发送中":"发送");
        chips.render(callId,service==null?QuickChips.DEFAULTS:service.quickChips(),available && !waiting);
        if(micVisible){
            boolean open=!service.isMicMuted();
            if(micOpen==null || micOpen!=open){
                micOpen=open;
                mic.setText(open?"🎙 已开麦插话":"🔇 物理麦：已静音");
                paint(mic,open?Tone.WARN_SOLID:Tone.NEUTRAL);
            }
        }else micOpen=null;
        showCaptions(words,running);

        String currentHistory=phase+"|"+PhoneService.lastStatus+"|"+Records.get(this).summaryRevision;
        if(!currentHistory.equals(historyKey)){historyKey=currentHistory;listHistory();}
        drawing=false;
    }

    private void showCaptions(String words,boolean running){
        if(words.equals(captionsShown))return;
        captionsShown=words;
        boolean follow=captionScroll.atBottom(dp(32));
        showTurns(captionBox,turns(words));
        captionScroll.setVisibility(words.isEmpty()?View.GONE:View.VISIBLE);
        captionsEmpty.setVisibility(words.isEmpty() && running?View.VISIBLE:View.GONE);
        if(follow)captionScroll.toBottom();
    }

    private void listHistory(){
        history.removeAllViews();
        var entries=Records.get(this).recent();
        if(entries.isEmpty()){
            LinearLayout empty=card(history);empty.setGravity(Gravity.CENTER_HORIZONTAL);empty.setPadding(dp(20),dp(30),dp(20),dp(30));
            TextView icon=text("☎",30,TEAL,false);icon.setGravity(Gravity.CENTER);
            icon.setBackground(round(TEAL_WASH,999,0));
            empty.addView(icon,new LinearLayout.LayoutParams(dp(60),dp(60)));
            TextView t=text("暂无代接记录",16,INK,true);t.setGravity(Gravity.CENTER);t.setPadding(0,dp(14),0,0);empty.addView(t,wide());
            TextView s=text("陌生来电代接后会在此留存摘要与字幕",13.5f,MUTED,false);s.setGravity(Gravity.CENTER);s.setPadding(0,dp(6),0,0);
            empty.addView(s,wide());
            return;
        }
        for(Records.Recent e:entries){
            LinearLayout item=column();
            item.setBackground(pressable(round(CARD,18,LINE),18,0x220F766E));
            item.setPadding(dp(16),dp(14),dp(16),dp(15));
            LinearLayout.LayoutParams lp=wide();lp.topMargin=dp(10);history.addView(item,lp);
            LinearLayout first=row(item);
            String category=e.category().isBlank()?"来电代接":e.category();
            int[] colors=categoryColors(category);
            badge(first,category,colors[0],colors[1]);
            if(e.callback()){gap(first,6);badge(first,"需回电",Color.WHITE,AMBER);}
            gap(first,10);
            TextView number=text(e.displayNumber(),16,INK,true);number.setSingleLine(true);number.setEllipsize(TextUtils.TruncateAt.END);
            first.addView(number,weight(1));gap(first,8);
            first.addView(text(stamp(e.started()),12.5f,MUTED,false));
            TextView summary=text(e.summary(),14.5f,BODY,false);summary.setMaxLines(2);summary.setEllipsize(TextUtils.TruncateAt.END);
            summary.setPadding(0,dp(10),0,0);item.addView(summary,wide());
            item.setOnClickListener(v->startActivity(new Intent(this,RecordActivity.class).putExtra("id",e.id())));
        }
    }

    static String stamp(long time){
        Calendar now=Calendar.getInstance(),then=Calendar.getInstance();then.setTimeInMillis(time);
        Date date=new Date(time);
        if(now.get(Calendar.YEAR)==then.get(Calendar.YEAR)){
            int days=now.get(Calendar.DAY_OF_YEAR)-then.get(Calendar.DAY_OF_YEAR);
            if(days==0)return new SimpleDateFormat("HH:mm",Locale.getDefault()).format(date);
            if(days==1)return "昨天 "+new SimpleDateFormat("HH:mm",Locale.getDefault()).format(date);
            return new SimpleDateFormat("M月d日 HH:mm",Locale.getDefault()).format(date);
        }
        return new SimpleDateFormat("yyyy/M/d",Locale.getDefault()).format(date);
    }
}

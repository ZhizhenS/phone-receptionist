package local.jiexian.phone;

import android.app.NotificationManager;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.res.Resources;
import android.telecom.Call;
import android.util.DisplayMetrics;
import android.view.ContextThemeWrapper;
import android.view.WindowManager;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;
import static org.junit.Assert.*;

public class IncomingStartupTest {
    private static final int RING=Call.STATE_RINGING, IN=Call.Details.DIRECTION_INCOMING;
    private static final String SIM="com.android.phone";

    @Test public void onlySingleIncomingSimRingQualifiesForNewWindow(){
        assertTrue(PhoneService.eligibleIncoming(RING,IN,true,SIM,0));
        assertFalse(PhoneService.eligibleIncoming(Call.STATE_ACTIVE,IN,true,SIM,0));
        assertFalse(PhoneService.eligibleIncoming(RING,Call.Details.DIRECTION_OUTGOING,true,SIM,0));
        assertFalse(PhoneService.eligibleIncoming(RING,IN,false,SIM,0));
        assertFalse(PhoneService.eligibleIncoming(RING,IN,true,null,0));
        assertFalse(PhoneService.eligibleIncoming(RING,IN,true,"voip",0));
        assertFalse(PhoneService.eligibleIncoming(RING,IN,true,SIM,Call.Details.PROPERTY_SELF_MANAGED));
        assertFalse(PhoneService.eligibleIncoming(RING,IN,true,SIM,Call.Details.PROPERTY_IS_EXTERNAL_CALL));
    }

    private record TelecomEntry(int state,int properties){
        boolean competes(){return PhoneService.competingCall(state,properties);}
    }
    private void replayAdditionalCall(TelecomEntry b,boolean expectHandback)throws Exception{
        TelecomEntry a=new TelecomEntry(RING,0);
        WindowFixture f=new WindowFixture();
        try{
            f.overlay.render(f.service,true);f.overlay.attach();
            var action=PhoneService.additionalCall(a,b,List.of(a,b),TelecomEntry::competes);
            assertEquals(expectHandback?PhoneService.AdditionalCall.HAND_BACK:PhoneService.AdditionalCall.IGNORE,action);
            if(action==PhoneService.AdditionalCall.HAND_BACK)CallOverlay.serviceGone(f.window);
            assertEquals(!expectHandback,CallOverlay.showing());
            assertEquals(expectHandback?List.of("addView","removeView"):List.of("addView"),f.events);

            for(List<TelecomEntry> retained:List.of(List.of(a,b),List.of(b,a))){
                boolean single=PhoneService.onlyCompetingCall(a,retained,TelecomEntry::competes);
                assertEquals(!expectHandback,single);
                assertEquals(!expectHandback,PhoneService.eligibleIncoming(RING,IN,single,SIM,0));
                var lookup=new ContactsHelper.Lookup(new ContactsHelper.Identity("13800138000",1));
                lookup.result=ContactsHelper.Match.STRANGER;
                assertEquals(!expectHandback,lookup.claimAutomatic(true,true,single,lookup.permits(lookup.identity,true,true)));
            }
        }finally{CallOverlay.serviceGone(f.window);}
    }
    @Test public void retainedEndedAndExternalCallsKeepTheWindowAndAnswerEligible()throws Exception{
        replayAdditionalCall(new TelecomEntry(Call.STATE_DISCONNECTED,0),false);
        replayAdditionalCall(new TelecomEntry(Call.STATE_DISCONNECTING,0),false);
        replayAdditionalCall(new TelecomEntry(Call.STATE_ACTIVE,Call.Details.PROPERTY_IS_EXTERNAL_CALL),false);
    }
    @Test public void liveSecondSimAndSelfManagedCallsHandBackAndBlockAnswer()throws Exception{
        replayAdditionalCall(new TelecomEntry(RING,0),true);
        replayAdditionalCall(new TelecomEntry(Call.STATE_ACTIVE,0),true);
        replayAdditionalCall(new TelecomEntry(Call.STATE_ACTIVE,Call.Details.PROPERTY_SELF_MANAGED),true);
    }
    @Test public void soleNewSimCanRingAndAutoAnswerBeforePreviousRemoval()throws Exception{
        var b=new TelecomEntry(RING,0);
        for(var a:List.of(new TelecomEntry(Call.STATE_DISCONNECTING,0),new TelecomEntry(Call.STATE_DISCONNECTED,0),
                new TelecomEntry(RING,0))){
            // The third replay retains an old ringing object only in the service, no longer in Telecom.
            var listed=a.state()==RING?List.of(b):List.of(a,b);
            assertEquals(PhoneService.AdditionalCall.IGNORE,PhoneService.additionalCall(a,a,listed,TelecomEntry::competes));
            assertEquals(PhoneService.AdditionalCall.FINISH_PREVIOUS,PhoneService.additionalCall(a,b,listed,TelecomEntry::competes));
            boolean single=PhoneService.onlyCompetingCall(b,listed,TelecomEntry::competes);
            assertTrue(PhoneService.eligibleIncoming(b.state(),IN,single,SIM,b.properties()));
            WindowFixture f=new WindowFixture();
            try{
                f.overlay.render(f.service,true);f.overlay.attach();
                assertEquals(List.of("addView"),f.events);
                var lookup=new ContactsHelper.Lookup(new ContactsHelper.Identity("13800138000",1));
                lookup.result=ContactsHelper.Match.STRANGER;
                assertTrue(lookup.claimAutomatic(true,true,single,lookup.permits(lookup.identity,true,true)));
            }finally{CallOverlay.serviceGone(f.window);}
        }
    }
    @Test public void singleSurvivingOtherCallCannotStandInForTarget(){
        var a=new TelecomEntry(RING,0);
        var b=new TelecomEntry(RING,0);
        assertFalse(PhoneService.onlyCompetingCall(a,List.of(b),TelecomEntry::competes));
        var ending=new TelecomEntry(Call.STATE_DISCONNECTING,0);
        assertFalse(PhoneService.onlyCompetingCall(ending,List.of(ending,b),TelecomEntry::competes));
    }

    // These order constraints concern Android IPC. Verify the production callback bodies on the JVM.
    private static String body(String name,String signature)throws Exception{
        String code=new String(Files.readAllBytes(Path.of("src/main/java/local/jiexian/phone",name+".java")),java.nio.charset.StandardCharsets.UTF_8);
        int start=code.indexOf(signature);
        assertTrue(signature,start>=0);
        return code.substring(start,code.indexOf("\n    }",start));
    }
    private static void ordered(String code,String... steps){
        int end=0;
        for(String step:steps){
            int pos=code.indexOf(step,end);
            assertTrue("Missing or out of order: "+step,pos>=0);
            end=pos+step.length();
        }
    }
    @Test public void firstWindowPrecedesWakeNoticeAndLookup()throws Exception{
        String added=body("PhoneService","void onCallAdded(Call call)");
        ordered(added,"if(target!=null)", "switch(additionalCall(target,call,getCalls(),PhoneService::competingCall))",
                "case IGNORE -> {return;}", "release(\"另一通电话进入，已交回本人\",true);return;",
                "case FINISH_PREVIOUS -> release(endReason(target),false);",
                "if(!eligibleIncoming", "onlyCompetingCall(call)", "return;", "prepareLookup(",
                "target=call","id=UUID","ringDue=","registerCallback","CallOverlay.newCall",
                "newWakeLock","acquire(","cancel(ERROR_NOTICE)","showNotice(false)","startLookup(");
        assertFalse(added.substring(added.indexOf("case FINISH_PREVIOUS"),added.indexOf("if(!eligibleIncoming")).contains("return"));
        assertEquals(added.indexOf("showNotice("),added.lastIndexOf("showNotice("));
        assertFalse(added.contains("main.post"));
        String prep=body("PhoneService","void prepareLookup(");
        ordered(prep,"removeCallbacks(autoAnswer)","closeModel()","lookup=request","正在核对通讯录，手机继续响铃");
        assertFalse(prep.contains("showNotice"));
        ordered(body("PhoneService","void startLookup("),"main.post","if(target!=call","request.current","showNotice(false)");
        ordered(body("PhoneService","void release(String"),"removeCallbacks(autoAnswer)","clearServiceNotices","target=null");
    }
    @Test public void bindDefersConnectionAndEveryNoticeHasAChannel()throws Exception{
        String create=body("PhoneService","void onCreate()");
        ordered(create,"current=this","LineAccess.init","watch(accessUpdate)","watch(overlayUpdate)","main.post(deferredInit)");
        assertFalse(create.contains("LineAccess.connect"));assertFalse(create.contains("createNotificationChannel"));
        ordered(body("PhoneService","Runnable deferredInit="),"if(current!=this)return","LineAccess.connect","ensureChannel");
        ordered(body("PhoneService","void showNotice(boolean"),"ensureChannel(nm)","nm.notify");
        ordered(body("PhoneService","void onDestroy()"),"removeCallbacks(deferredInit)","release(","current=null");

        PhoneService service=new PhoneService();
        var ctor=NotificationManager.class.getDeclaredConstructor();ctor.setAccessible(true);
        var ensure=PhoneService.class.getDeclaredMethod("ensureChannel",NotificationManager.class);
        ensure.setAccessible(true);ensure.invoke(service,ctor.newInstance());
        ensure.invoke(service,(Object)null); // A second invocation must not call the notification manager.
        PhoneService.current=service;
        Runnable late=(Runnable)field(service,"deferredInit");
        service.onDestroy();late.run();
        assertNull(PhoneService.current);
    }

    private static Object field(Object instance,String name)throws Exception{
        Field f=instance.getClass().getDeclaredField(name);f.setAccessible(true);return f.get(instance);
    }
    private static final class WindowFixture {
        final List<String> events=new ArrayList<>();
        final WindowManager manager=(WindowManager)Proxy.newProxyInstance(getClass().getClassLoader(),new Class[]{WindowManager.class},
                (proxy,method,args)->{events.add(method.getName());return null;});
        final Context window=new ContextWrapper(null){
            @Override public Context getApplicationContext(){return this;}
            @Override public Object getSystemService(String name){return manager;}
        };
        @SuppressWarnings("deprecation") // JVM stand-in for window resources.
        final Resources resources=new Resources(null,null,null){
            @Override public DisplayMetrics getDisplayMetrics(){DisplayMetrics metrics=new DisplayMetrics();metrics.density=1;return metrics;}
        };
        final ContextThemeWrapper theme=new ContextThemeWrapper(window,0){
            @Override public Context getBaseContext(){return window;}
            @Override public Resources getResources(){return resources;}
        };
        final CallOverlay overlay=new CallOverlay(theme,"call",new Config(window));
        final PhoneService service=new PhoneService();
    }
    @Test public void immediateRemovalCancelsUnbuiltConsole()throws Exception{
        WindowFixture f=new WindowFixture();
        f.overlay.render(f.service,true);f.overlay.attach();
        Runnable warm=(Runnable)field(f.overlay,"warmTalk");
        assertNull(field(f.overlay,"guideText"));
        CallOverlay.serviceGone(f.window);warm.run();
        assertNull(field(f.overlay,"talk"));
        assertEquals(List.of("addView","removeView"),f.events);
    }
    @Test public void warmAndImmediateTakeoverBuildTheSameConsoleOnce()throws Exception{
        for(boolean warmFirst:List.of(true,false)){
            WindowFixture f=new WindowFixture();
            try{
                f.service.editGuide("问几点到");
                f.overlay.render(f.service,true);f.overlay.attach();
                Runnable warm=(Runnable)field(f.overlay,"warmTalk");
                if(warmFirst)warm.run();else f.overlay.render(f.service,false);
                Object editor=field(f.overlay,"guideText");assertNotNull(editor);
                warm.run();f.overlay.render(f.service,false);
                assertSame(editor,field(f.overlay,"guideText"));
                assertNotNull(field(f.overlay,"coaching"));assertNotNull(field(f.overlay,"captionScroll"));
                assertEquals("问几点到",f.service.guideDraft());
            }finally{CallOverlay.serviceGone(f.window);}
        }
        ordered(body("CallOverlay","void sync(Context"),"prepareWindow()","render(service,ring)","measurePosition()","attach()");
        ordered(body("CallOverlay","void resize()"),"shape()","render()","measurePosition()","update()");
    }
}

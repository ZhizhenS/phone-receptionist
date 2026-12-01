package local.jiexian.phone;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;
import org.junit.Test;
import static org.junit.Assert.*;

public class CallOverlayTest {
    @Test public void overlayExistsOnlyForARealCallWithPermission(){
        assertTrue(CallOverlay.shouldShow(true,true));
        assertFalse(CallOverlay.shouldShow(true,false));  // No call: never started, no demo mode any more.
        assertFalse(CallOverlay.shouldShow(false,true));
        assertFalse(CallOverlay.shouldShow(false,false));
    }

    @Test public void detachedReplacedOrUnboundCallActionsAreRejected(){
        assertTrue(CallOverlay.acceptsCallAction(true,true,"a","a"));
        assertFalse(CallOverlay.acceptsCallAction(false,true,"a","a"));
        assertFalse(CallOverlay.acceptsCallAction(true,false,"a","a"));
        assertFalse(CallOverlay.acceptsCallAction(true,true,"a","b"));
        assertFalse(CallOverlay.acceptsCallAction(true,true,"",""));
    }

    @Test public void splitButtonsOnlyWhileRingingUntilTheReceptionistHandlesTheCall(){
        assertTrue(CallOverlay.splitStage(true,false));
        assertFalse(CallOverlay.splitStage(true,true));   // 立即 AI 接管 or auto-answer: full console.
        assertFalse(CallOverlay.splitStage(false,true));
        assertFalse(CallOverlay.splitStage(false,false));
    }

    @Test public void defaultPositionSitsMidScreenBelowTheIncomingBanner(){
        assertEquals(816,CallOverlay.defaultOverlayY(2400,605));  // 34% of a tall phone.
        assertEquals(605,CallOverlay.defaultOverlayY(1200,605));  // Never above the 220dp floor.
        int y=CallOverlay.clampY(CallOverlay.defaultOverlayY(2400,605),2400,1400,99,429);
        assertEquals(571,y); // A tall stage-two card is lifted so the hang-up area stays clear.
    }

    @Test public void chipLabelsHoldWhilePressedAndForTheSettlePeriod(){
        assertTrue(CallOverlay.chipSwapAllowed(false,5000,5000-CallOverlay.CHIP_HOLD_MS));
        assertFalse(CallOverlay.chipSwapAllowed(false,5000,5000-CallOverlay.CHIP_HOLD_MS+1));
        assertFalse(CallOverlay.chipSwapAllowed(true,5000,0));
        assertTrue(CallOverlay.chipSwapAllowed(false,0,-CallOverlay.CHIP_HOLD_MS));
    }

    @Test public void deferredChipClickUsesDownSnapshotAfterLabelSwap(){
        var label=new java.util.concurrent.atomic.AtomicReference<>("放门口");
        var sent=new java.util.ArrayList<String>();
        var tap=new TapBinding<>(label::get,sent::add);
        tap.down();
        assertFalse(CallOverlay.chipSwapAllowed(tap.touching(),5000,0));
        tap.up();label.set("放驿站");
        tap.click();
        assertEquals(java.util.List.of("放门口"),sent);
        tap.down();tap.cancel();assertFalse(tap.touching());
        label.set("问来意");tap.click(); // Accessibility activation.
        assertEquals("问来意",sent.get(1));
    }

    @Test public void homeActionCannotCrossCallsEvenWhenRenderPrecedesPostedClick(){
        var active=new java.util.concurrent.atomic.AtomicReference<>("call-a");
        var executed=new java.util.ArrayList<String>();
        var tap=new TapBinding<>(active::get,(String expected)->{
            if(PhoneService.matchesCall(expected,active.get()))executed.add(expected);
        });
        tap.down();tap.up();active.set("call-b");tap.click();
        assertTrue(executed.isEmpty());
        tap.down();tap.up();tap.click();
        assertEquals(java.util.List.of("call-b"),executed);
        assertFalse(PhoneService.matchesCall("",""));
        assertTrue(PhoneService.alreadyDisconnecting(false,android.telecom.Call.STATE_DISCONNECTING));
        assertTrue(PhoneService.alreadyDisconnecting(false,android.telecom.Call.STATE_DISCONNECTED));
    }

    @Test public void reusedCaptionBubblesFollowTheWidthCapOfTheirRole(){
        assertTrue(Screen.Ui.hasMaxWidth("来电"));
        assertTrue(Screen.Ui.hasMaxWidth("代接"));
        assertFalse(Screen.Ui.hasMaxWidth("机主指导"));
        assertFalse(Screen.Ui.hasMaxWidth(""));
    }

    @Test public void measuredCardGrowthAndRotationRespectBottomClearance(){
        assertEquals(36,CallOverlay.clampY(-8,800,220,36,156));
        assertEquals(400,CallOverlay.clampY(400,800,220,36,156));
        assertEquals(244,CallOverlay.clampY(400,800,400,36,156));
        assertEquals(400,CallOverlay.clampY(400,800,54,36,96));
        assertEquals(36,CallOverlay.clampY(400,400,208,36,156));
        assertEquals(0,CallOverlay.clampY(400,160,80,36,96));
    }

    @Test public void overlayPositionUsesMidScreenKeyUntilSavedAndSurvivesNewConfig(){
        Map<String,Integer> stored=new HashMap<>(),staged=new HashMap<>();
        ClassLoader loader=getClass().getClassLoader();
        var editor=(SharedPreferences.Editor)Proxy.newProxyInstance(loader,new Class[]{SharedPreferences.Editor.class},
                (proxy,method,args)->switch(method.getName()){
                    case "putInt" -> {staged.put((String)args[0],(Integer)args[1]);yield proxy;}
                    case "apply" -> {stored.putAll(staged);staged.clear();yield null;}
                    default -> throw new AssertionError(method);
                });
        var prefs=(SharedPreferences)Proxy.newProxyInstance(loader,new Class[]{SharedPreferences.class},
                (proxy,method,args)->switch(method.getName()){
                    case "getInt" -> stored.getOrDefault((String)args[0],(Integer)args[1]);
                    case "getBoolean" -> true; // Config's model migration already ran.
                    case "getString" -> args[1];
                    case "edit" -> editor;
                    default -> throw new AssertionError(method);
                });
        Context app=new ContextWrapper(null){
            @Override public Context getApplicationContext(){return this;}
            @Override public SharedPreferences getSharedPreferences(String name,int mode){return prefs;}
        };
        stored.put("overlayY",68); // A 0.7.0 top-of-screen position is ignored after the upgrade.
        Config first=new Config(app);
        assertEquals(816,first.overlayY(816));
        first.saveOverlayY(246);
        assertEquals(Integer.valueOf(246),stored.get("overlayYMid"));
        assertEquals(246,new Config(app).overlayY(100));
    }
}

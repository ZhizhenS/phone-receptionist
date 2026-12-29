package local.jiexian.phone;

import static org.junit.Assert.*;

import android.content.pm.PackageManager;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.Test;

public class BannerSweepAndLineAccessTest {

    private static AudioUserService.CmdResult ok(String out) {
        return new AudioUserService.CmdResult(false, 0, 0L, false, false, false, false, out);
    }

    private static AudioUserService.CmdResult truncated(String out) {
        return new AudioUserService.CmdResult(false, 0, 0L, false, false, true, false, out);
    }

    private static AudioUserService.CmdResult incompleteEof(String out) {
        return new AudioUserService.CmdResult(false, 0, 0L, false, false, false, true, out);
    }

    private static AudioUserService.CmdResult fail(int code, String out) {
        return new AudioUserService.CmdResult(false, code, 0L, false, false, false, false, out);
    }

    private static AudioUserService.CmdResult timedOut(String out) {
        return new AudioUserService.CmdResult(true, -1, 0L, false, false, false, true, out);
    }

    private static final String IDLE_TEL_REG =
            "Phone Id=0\n  mCallState=0\n  mRingingCallState=0\nPhone Id=1\n  mCallState=0\n";

    private static final String IDLE_TELECOM =
            "Init Path: On legacy\n"
            + "TelecomUI package: com.android.server.telecomui\n"
            + "CallsManager: \n"
            + "  mCalls: \n"
            + "  mCallAudioManager:\n"
            + "    All calls:\n"
            + "    Active dialing, or connecting calls:\n"
            + "    Ringing calls:\n"
            + "    Holding calls:\n"
            + "    Foreground call:\n"
            + "    null\n";

    private static final String BASE_CLEAN_WINDOWS =
            "  Window #0 Window{4ad6c32 u0 li.songe.gkd}:\n"
            + "    mOwnerUid=10411 showForAllUsers=false package=li.songe.gkd appop=NONE\n"
            + "    mAttrs={(0,0)(1x1) pkg = li.songe.gkd adpkg = null ty=ACCESSIBILITY_OVERLAY fmt=TRANSLUCENT}\n"
            + "    mViewVisibility=0x0 mHaveFrame=true mObscured=false\n"
            + "    mHasSurface=true\n"
            + "    isOnScreen=true\n"
            + "    isVisible=true\n"
            + "  Window #6 Window{627ff50 u0 NavigationBar0}:\n"
            + "    mOwnerUid=10284 showForAllUsers=true package=com.android.systemui appop=NONE\n"
            + "    mAttrs={(0,0)(fillx144) pkg = com.android.systemui adpkg = null ty=NAVIGATION_BAR fmt=TRANSLUCENT\n"
            + "      paramsForRotation:\n"
            + "        ROTATION_0={(0,0)(fillx144) pkg = null adpkg = null ty=NAVIGATION_BAR fmt=TRANSLUCENT}}\n"
            + "    mViewVisibility=0x0 mHaveFrame=true\n"
            + "    mHasSurface=true\n"
            + "    isOnScreen=true\n"
            + "    isVisible=true\n"
            + "  Window #7 Window{673723d u0 DynamicIslandWindow}:\n"
            + "    mOwnerUid=10284 showForAllUsers=true package=com.android.systemui appop=NONE\n"
            + "    mAttrs={(0,0)(fillx0) pkg = miui.systemui.plugin adpkg = null ty=KEYGUARD_DIALOG fmt=TRANSLUCENT}\n"
            + "    mViewVisibility=0x4 mHaveFrame=true\n"
            + "    mHasSurface=false\n"
            + "    isOnScreen=false\n"
            + "    isVisible=false\n"
            + "  Window #13 Window{db89362 u0 com.tencent.mm/com.tencent.mm.ui.LauncherUI}:\n"
            + "    mOwnerUid=10376 showForAllUsers=false package=com.tencent.mm appop=NONE\n"
            + "    mAttrs={(0,0)(fillxfill) pkg = com.tencent.mm adpkg = null ty=BASE_APPLICATION}\n"
            + "    mActivityRecord=ActivityRecord{104070681 u0 com.tencent.mm/.ui.LauncherUI t3207}\n"
            + "    mViewVisibility=0x0\n"
            + "    mHasSurface=true\n"
            + "    isOnScreen=true\n"
            + "    isVisible=true\n"
            + "  Window #20 Window{5bc13ed u0 com.google.android.dialer/com.google.android.dialer.extensions.GoogleDialtactsActivity}:\n"
            + "    mOwnerUid=10194 showForAllUsers=false package=com.google.android.dialer appop=NONE\n"
            + "    mAttrs={(0,0)(fillxfill) pkg = com.google.android.dialer adpkg = null ty=BASE_APPLICATION}\n"
            + "    mActivityRecord=ActivityRecord{191130897 u0 com.google.android.dialer/.extensions.GoogleDialtactsActivity t3225}\n"
            + "    mViewVisibility=0x8 mHaveFrame=true\n"
            + "    mHasSurface=false\n"
            + "    isOnScreen=false\n"
            + "    isVisible=false\n"
            + "\n"
            + "  mGlobalConfiguration={1.0 460mcc}\n"
            + " SnapshotCache Task\n"
            + "   Entry token=3225\n"
            + "     topApp=ActivityRecord{191130897 u0 com.google.android.dialer/.extensions.GoogleDialtactsActivity t3225}\n"
            + "  mResumeActivity:ActivityRecord{104070681 u0 com.tencent.mm/.ui.LauncherUI t3207}\n";

    @Test
    public void lineAccessGrantedCatchesNotAttachedClientWithoutCrashing() {
        AtomicBoolean retried = new AtomicBoolean(false);
        boolean res = LineAccess.evaluateGranted(
                () -> true,
                () -> { throw new IllegalStateException("Not an attached client"); },
                () -> retried.set(true));
        assertFalse(res);
        assertTrue(retried.get());
    }

    @Test
    public void lineAccessRetryBookkeepingDeduplicatesExhaustsAndResetsOnManualRequest() {
        LineAccess.RetryBookkeeping rb = new LineAccess.RetryBookkeeping();
        // Multiple concurrent transient failures while one timer is scheduled must NOT burn multiple retries
        assertTrue(rb.onTransientAttachError(false, 5));
        assertTrue(rb.attachPending);
        assertTrue(rb.retryScheduled);
        assertFalse(rb.onTransientAttachError(false, 5));
        assertEquals(0, rb.retries);

        // Simulate 5 timer executions: retries 1..4 schedule the next timer, retry 5 exhausts immediately on failure
        for (int i = 1; i <= 5; i++) {
            assertEquals(LineAccess.RetryBookkeeping.TimerAction.RETRY_CONNECT,
                    rb.onTimerFired(false, true, 5));
            if (i < 5) {
                assertTrue(rb.onTransientAttachError(false, 5));
                assertTrue(rb.attachPending);
            } else {
                assertFalse(rb.onTransientAttachError(false, 5));
            }
        }
        assertTrue(rb.exhausted);
        assertFalse(rb.attachPending);
        assertFalse(rb.onTransientAttachError(false, 5));

        // User manually tapping authorize (onManualRequest) must restore a fresh 5-retry budget!
        rb.onManualRequest();
        assertFalse(rb.exhausted);
        assertTrue(rb.pendingPermissionRequest);
        assertTrue(rb.onTransientAttachError(false, 5));
        assertEquals(LineAccess.RetryBookkeeping.TimerAction.RESUME_PERMISSION_REQUEST,
                rb.onTimerFired(false, true, 5));
    }

    @Test
    public void lineAccessGrantedHandlesPingExceptionAndNormalStates() {
        AtomicBoolean retried = new AtomicBoolean(false);
        assertFalse(LineAccess.evaluateGranted(
                () -> { throw new SecurityException("binder dead"); },
                () -> PackageManager.PERMISSION_GRANTED,
                () -> retried.set(true)));
        assertFalse(retried.get());

        assertFalse(LineAccess.evaluateGranted(
                () -> false,
                () -> { throw new AssertionError("must not query permission when ping is false"); },
                () -> retried.set(true)));

        assertFalse(LineAccess.evaluateGranted(
                () -> true,
                () -> PackageManager.PERMISSION_DENIED,
                () -> retried.set(true)));
        assertFalse(retried.get());

        assertTrue(LineAccess.evaluateGranted(
                () -> true,
                () -> PackageManager.PERMISSION_GRANTED,
                () -> retried.set(true)));
        assertFalse(retried.get());
    }

    @Test
    public void phoneServiceEndSweepGateFiresExactlyOnceAcrossAllUnbindAndDestroyOrderings() {
        // Order 1: onStateChanged(DISCONNECTED) -> onCallRemoved -> onUnbind -> onDestroy => 1 sweep total
        PhoneService.EndSweepGate g1 = new PhoneService.EndSweepGate();
        g1.onNewCallAdded();
        g1.onRealTerminalObserved();
        assertTrue(g1.tryConsume(true));
        assertFalse("onUnbind must not double-fire after onCallRemoved consumed", g1.onPreUnbind(true, true));
        assertFalse("onDestroy must not double-fire after onCallRemoved consumed", g1.onDestroy(true, true));

        // Order 2: onUnbind runs before queued onStateChanged -> consumes once; onDestroy must NOT fire a 2nd time!
        PhoneService.EndSweepGate g2 = new PhoneService.EndSweepGate();
        g2.onNewCallAdded();
        assertTrue(g2.onPreUnbind(true, true));
        g2.onRealTerminalObserved(); // even if late callback arrives between onUnbind and onDestroy
        assertFalse("onDestroy must not fire 2nd sweep after onPreUnbind consumed", g2.onDestroy(true, true));

        // Order 3: callback delayed past onDestroy, Call.Details already DISCONNECTED at onUnbind => 1 sweep total
        PhoneService.EndSweepGate g3 = new PhoneService.EndSweepGate();
        g3.onNewCallAdded();
        assertTrue(g3.onPreUnbind(true, true));
        assertFalse(g3.onDestroy(true, true));

        // Order 4: abnormal unbind while call is still ACTIVE/RINGING (non-terminal), then AOSP super.onUnbind
        // synthetically marks Call DISCONNECTED before onDestroy => MUST fire 0 sweeps!
        PhoneService.EndSweepGate g4 = new PhoneService.EndSweepGate();
        g4.onNewCallAdded();
        assertFalse(g4.onPreUnbind(false, false));
        g4.onRealTerminalObserved(); // synthetic post-unbind callback ignored once frozenAtUnbind
        assertFalse("Synthetic post-unbind DISCONNECTED must not trigger sweep on onDestroy", g4.onDestroy(true, true));

        // Order 5: dual-call A & B handed back; A disconnects/removes (allCallsEnded=false), then abnormal
        // onUnbind occurs while B is STILL active (allCallsEnded=false), followed by super.onUnbind clearing mPhone
        // before onDestroy => epoch must be sealed at onPreUnbind so onDestroy fires 0 sweeps!
        PhoneService.EndSweepGate g5 = new PhoneService.EndSweepGate();
        g5.onNewCallAdded(); // Call A
        g5.onNewCallAdded(); // Call B
        g5.onRealTerminalObserved(); // Call A removed while Call B still live
        assertFalse(g5.tryConsume(false)); // B still live
        assertFalse(g5.onPreUnbind(true, false)); // Abnormal unbind while B still live -> seals epoch!
        assertFalse("onDestroy must not consume A's leftover terminalObserved after mid-call unbind",
                g5.onDestroy(true, true));

        // Order 6: new incoming call resets epoch so the next call's end can fire 1 sweep cleanly
        g2.onNewCallAdded();
        g2.onRealTerminalObserved();
        assertTrue(g2.tryConsume(true));
    }

    @Test
    public void cleanIdleWindowsWithoutZombieReturnsCleanNoZombie() {
        AudioUserService.SweepEvaluation eval = AudioUserService.evaluateDialerBannerSweep(
                ok("com.google.android.dialer\n"),
                ok(IDLE_TEL_REG),
                ok(IDLE_TELECOM),
                ok(BASE_CLEAN_WINDOWS));
        assertEquals(AudioUserService.SweepDecision.CLEAN_NO_ZOMBIE, eval.decision());
        assertEquals("com.google.android.dialer", eval.dialerPackage());
    }

    @Test
    public void stuckSuperIslandVriDialerWindowWithMultilineAttrsOrOwnerLineTriggersSweep() {
        // Case 1: pkg & ty appear on continuation line of mAttrs={...}
        String multilineAttrsStuck =
                "  Window #8 Window{339141c u0 com.google.android.dialer}:\n"
                + "    mAttrs={(0,0)(fillx320) gr=TOP sim={adjust=pan}\n"
                + "      layoutInDisplayCutoutMode=always pkg = miui.systemui.plugin adpkg = null ty=KEYGUARD_DIALOG fmt=TRANSLUCENT\n"
                + "      paramsForRotation:\n"
                + "        ROTATION_0={(0,0)(fillx320) pkg = null adpkg = null ty=KEYGUARD_DIALOG}}\n"
                + "    mViewVisibility=0x0 mHaveFrame=true\n"
                + "    mHasSurface=true\n"
                + "    isOnScreen=true\n"
                + "    isVisible=true\n"
                + BASE_CLEAN_WINDOWS;
        assertEquals(AudioUserService.SweepDecision.SWEEP_ZOMBIE_BANNER,
                AudioUserService.evaluateDialerBannerSweep(
                        ok("com.google.android.dialer"), ok(IDLE_TEL_REG), ok(IDLE_TELECOM), ok(multilineAttrsStuck)).decision());

        // Case 2: SystemUI package appears on mOwnerUid line while mAttrs.pkg is com.google.android.dialer
        String ownerUidLineStuck =
                "  Window #8 Window{339141c u0 dialer}:\n"
                + "    mOwnerUid=10284 showForAllUsers=true package=com.android.systemui appop=NONE\n"
                + "    mAttrs={(0,0)(fillx320) gr=TOP\n"
                + "      ty=STATUS_BAR_SUB_PANEL fmt=TRANSLUCENT}\n"
                + "    mViewVisibility=0x0 mHaveFrame=true\n"
                + "    mHasSurface=true\n"
                + "    isOnScreen=false\n"
                + "    isVisible=false\n"
                + BASE_CLEAN_WINDOWS;
        assertEquals(AudioUserService.SweepDecision.SWEEP_ZOMBIE_BANNER,
                AudioUserService.evaluateDialerBannerSweep(
                        ok("com.google.android.dialer"), ok(IDLE_TEL_REG), ok(IDLE_TELECOM), ok(ownerUidLineStuck)).decision());
    }

    @Test
    public void p104TightenedPredicateRejectsDialerOverlayThirdPartyAndSurfacelessStubs() {
        // 1. Google Dialer's own APPLICATION_OVERLAY window (not SystemUI!) -> must NOT sweep
        String dialerOwnOverlay =
                "  Window #8 Window{339141c u0 com.google.android.dialer}:\n"
                + "    mOwnerUid=10194 showForAllUsers=false package=com.google.android.dialer appop=SYSTEM_ALERT_WINDOW\n"
                + "    mAttrs={(0,0)(200x200) pkg = com.google.android.dialer ty=APPLICATION_OVERLAY}\n"
                + "    mViewVisibility=0x0\n"
                + "    mHasSurface=true\n"
                + "    isOnScreen=true\n"
                + "    isVisible=true\n"
                + BASE_CLEAN_WINDOWS;
        assertEquals(AudioUserService.SweepDecision.CLEAN_NO_ZOMBIE,
                AudioUserService.evaluateDialerBannerSweep(
                        ok("com.google.android.dialer"), ok(IDLE_TEL_REG), ok(IDLE_TELECOM), ok(dialerOwnOverlay)).decision());

        // 2. SystemUI hosting com.thirdparty.fake.dialer -> must NOT sweep
        String sysUiThirdPartyDialer =
                "  Window #8 Window{999111a u0 com.thirdparty.fake.dialer}:\n"
                + "    mOwnerUid=10284 showForAllUsers=true package=com.android.systemui appop=NONE\n"
                + "    mAttrs={(0,0)(fillx320) pkg = miui.systemui.plugin ty=KEYGUARD_DIALOG}\n"
                + "    mViewVisibility=0x0\n"
                + "    mHasSurface=true\n"
                + "    isOnScreen=true\n"
                + "    isVisible=true\n"
                + BASE_CLEAN_WINDOWS;
        assertEquals(AudioUserService.SweepDecision.CLEAN_NO_ZOMBIE,
                AudioUserService.evaluateDialerBannerSweep(
                        ok("com.google.android.dialer"), ok(IDLE_TEL_REG), ok(IDLE_TELECOM), ok(sysUiThirdPartyDialer)).decision());

        // 3. SystemUI OtherDialerPanel -> must NOT sweep (no fuzzy contains("dialer"))
        String otherDialerPanel =
                "  Window #8 Window{999111b u0 OtherDialerPanel}:\n"
                + "    mOwnerUid=10284 showForAllUsers=true package=com.android.systemui appop=NONE\n"
                + "    mAttrs={(0,0)(fillx320) pkg = com.android.systemui ty=KEYGUARD_DIALOG}\n"
                + "    mViewVisibility=0x0\n"
                + "    mHasSurface=true\n"
                + "    isOnScreen=true\n"
                + "    isVisible=true\n"
                + BASE_CLEAN_WINDOWS;
        assertEquals(AudioUserService.SweepDecision.CLEAN_NO_ZOMBIE,
                AudioUserService.evaluateDialerBannerSweep(
                        ok("com.google.android.dialer"), ok(IDLE_TEL_REG), ok(IDLE_TELECOM), ok(otherDialerPanel)).decision());

        // 4. Dead surfaceless stub (mHasSurface=false, isVisible=false, isOnScreen=false, only mViewVisibility=0x0) -> must NOT sweep
        String surfacelessStub =
                "  Window #8 Window{339141c u0 dialer}:\n"
                + "    mOwnerUid=10284 showForAllUsers=true package=com.android.systemui appop=NONE\n"
                + "    mAttrs={(0,0)(fillx320) pkg = miui.systemui.plugin ty=KEYGUARD_DIALOG}\n"
                + "    mViewVisibility=0x0\n"
                + "    mHasSurface=false\n"
                + "    isOnScreen=false\n"
                + "    isVisible=false\n"
                + BASE_CLEAN_WINDOWS;
        assertEquals(AudioUserService.SweepDecision.CLEAN_NO_ZOMBIE,
                AudioUserService.evaluateDialerBannerSweep(
                        ok("com.google.android.dialer"), ok(IDLE_TEL_REG), ok(IDLE_TELECOM), ok(surfacelessStub)).decision());
    }

    @Test
    public void foregroundPostCallSplashAndTaskSnapshotStartingWindowsDeferSweep() {
        String zombieHeader =
                "  Window #8 Window{339141c u0 dialer}:\n"
                + "    mOwnerUid=10284 showForAllUsers=true package=com.android.systemui appop=NONE\n"
                + "    mAttrs={(0,0)(fillx320) pkg = miui.systemui.plugin ty=KEYGUARD_DIALOG}\n"
                + "    mViewVisibility=0x0\n"
                + "    mHasSurface=true\n"
                + "    isOnScreen=true\n"
                + "    isVisible=true\n";

        // 1. Post-call InCallActivity visible -> DEFER
        String postCallInCallVisible = zombieHeader
                + "  Window #12 Window{c131e39 u0 com.google.android.dialer/com.android.dialer.incall.activity.ui.InCallActivity}:\n"
                + "    mAttrs={(0,0)(fillxfill) pkg = com.google.android.dialer ty=BASE_APPLICATION}\n"
                + "    mActivityRecord=ActivityRecord{203510133 u0 com.google.android.dialer/com.android.dialer.incall.activity.ui.InCallActivity t3219}\n"
                + "    mViewVisibility=0x0\n"
                + "    mHasSurface=true\n"
                + "    isOnScreen=true\n"
                + "    isVisible=true\n"
                + BASE_CLEAN_WINDOWS;
        assertEquals(AudioUserService.SweepDecision.DEFER_DIALER_FOREGROUND,
                AudioUserService.evaluateDialerBannerSweep(
                        ok("com.google.android.dialer"), ok(IDLE_TEL_REG), ok(IDLE_TELECOM), ok(postCallInCallVisible)).decision());

        // 2. TaskSnapshotWindow ("SnapshotStartingWindow for taskId=3225") with ActivityRecord for Google Dialer -> DEFER (P1-03)
        String snapshotStartingWithRecord = zombieHeader
                + "  Window #11 Window{a1b2c3d u0 SnapshotStartingWindow for taskId=3225}:\n"
                + "    mOwnerUid=10284 showForAllUsers=true package=com.android.systemui appop=NONE\n"
                + "    mAttrs={(0,0)(fillxfill) pkg = com.android.systemui ty=STARTING}\n"
                + "    mActivityRecord=ActivityRecord{191130897 u0 com.google.android.dialer/.extensions.GoogleDialtactsActivity t3225}\n"
                + "    mViewVisibility=0x0\n"
                + "    mHasSurface=true\n"
                + "    isOnScreen=true\n"
                + BASE_CLEAN_WINDOWS;
        assertEquals(AudioUserService.SweepDecision.DEFER_DIALER_FOREGROUND,
                AudioUserService.evaluateDialerBannerSweep(
                        ok("com.google.android.dialer"), ok(IDLE_TEL_REG), ok(IDLE_TELECOM), ok(snapshotStartingWithRecord)).decision());

        // 3. Ambiguous SnapshotStartingWindow without ActivityRecord -> conservatively DEFER (P1-03)
        String snapshotStartingAmbiguous = zombieHeader
                + "  Window #11 Window{a1b2c3d u0 SnapshotStartingWindow for taskId=3225}:\n"
                + "    mOwnerUid=10284 showForAllUsers=true package=com.android.systemui appop=NONE\n"
                + "    mAttrs={(0,0)(fillxfill) pkg = com.android.systemui ty=STARTING}\n"
                + "    mViewVisibility=0x0\n"
                + "    mHasSurface=true\n"
                + "    isOnScreen=true\n"
                + BASE_CLEAN_WINDOWS;
        assertEquals(AudioUserService.SweepDecision.DEFER_DIALER_FOREGROUND,
                AudioUserService.evaluateDialerBannerSweep(
                        ok("com.google.android.dialer"), ok(IDLE_TEL_REG), ok(IDLE_TELECOM), ok(snapshotStartingAmbiguous)).decision());

        // 4. SnapshotStartingWindow explicitly linked to WeChat ActivityRecord -> does NOT block zombie sweep!
        String snapshotStartingWeChat = zombieHeader
                + "  Window #11 Window{a1b2c3d u0 SnapshotStartingWindow for taskId=3207}:\n"
                + "    mOwnerUid=10284 showForAllUsers=true package=com.android.systemui appop=NONE\n"
                + "    mAttrs={(0,0)(fillxfill) pkg = com.android.systemui ty=STARTING}\n"
                + "    mActivityRecord=ActivityRecord{104070681 u0 com.tencent.mm/.ui.LauncherUI t3207}\n"
                + "    mViewVisibility=0x0\n"
                + "    mHasSurface=true\n"
                + "    isOnScreen=true\n"
                + BASE_CLEAN_WINDOWS;
        assertEquals(AudioUserService.SweepDecision.SWEEP_ZOMBIE_BANNER,
                AudioUserService.evaluateDialerBannerSweep(
                        ok("com.google.android.dialer"), ok(IDLE_TEL_REG), ok(IDLE_TELECOM), ok(snapshotStartingWeChat)).decision());
    }

    @Test
    public void failsClosedOnActiveCallNonGoogleDialerTruncatedOrIncompleteEofDumps() {
        String stuckWindows =
                "  Window #8 Window{339141c u0 dialer}:\n"
                + "    mOwnerUid=10284 showForAllUsers=true package=com.android.systemui appop=NONE\n"
                + "    mAttrs={(0,0)(fillx320) pkg = miui.systemui.plugin ty=KEYGUARD_DIALOG}\n"
                + "    mViewVisibility=0x0\n"
                + "    mHasSurface=true\n"
                + "    isOnScreen=true\n"
                + BASE_CLEAN_WINDOWS;

        // 1. MIUI stock dialer -> ABORT_NON_SWEEPABLE_DIALER
        assertEquals(AudioUserService.SweepDecision.ABORT_NON_SWEEPABLE_DIALER,
                AudioUserService.evaluateDialerBannerSweep(
                        ok("com.android.contacts"), ok(IDLE_TEL_REG), ok(IDLE_TELECOM), ok(stuckWindows)).decision());

        // 2. SIM 2 ringing -> ABORT_CALL_ACTIVE_OR_UNSAFE
        String sim2Ringing = "Phone Id=0\n  mCallState=0\nPhone Id=1\n  mCallState=1\n";
        assertEquals(AudioUserService.SweepDecision.ABORT_CALL_ACTIVE_OR_UNSAFE,
                AudioUserService.evaluateDialerBannerSweep(
                        ok("com.google.android.dialer"), ok(sim2Ringing), ok(IDLE_TELECOM), ok(stuckWindows)).decision());

        // 3. Telecom mCalls non-empty -> ABORT_CALL_ACTIVE_OR_UNSAFE
        String activeTelecom = IDLE_TELECOM.replace("  mCalls: \n",
                "  mCalls: \n    [Call id=TC@49, state=RINGING]\n");
        assertEquals(AudioUserService.SweepDecision.ABORT_CALL_ACTIVE_OR_UNSAFE,
                AudioUserService.evaluateDialerBannerSweep(
                        ok("com.google.android.dialer"), ok(IDLE_TEL_REG), ok(activeTelecom), ok(stuckWindows)).decision());

        // 4. Truncated OR incomplete-EOF dumps -> ABORT_CALL_ACTIVE_OR_UNSAFE (P1-05 closure)
        assertEquals(AudioUserService.SweepDecision.ABORT_CALL_ACTIVE_OR_UNSAFE,
                AudioUserService.evaluateDialerBannerSweep(
                        ok("com.google.android.dialer"), truncated(IDLE_TEL_REG), ok(IDLE_TELECOM), ok(stuckWindows)).decision());
        assertEquals(AudioUserService.SweepDecision.ABORT_CALL_ACTIVE_OR_UNSAFE,
                AudioUserService.evaluateDialerBannerSweep(
                        ok("com.google.android.dialer"), ok(IDLE_TEL_REG), ok(IDLE_TELECOM), incompleteEof(stuckWindows)).decision());
    }

    @Test
    public void pidofParserFailsClosedOnTimeoutTruncationAndErrorOutput() {
        // P1-02 closure: only healthy exit=0 pure positive integers return non-empty PIDs
        assertEquals(List.of(27273L), AudioUserService.parsePositivePidList(ok("27273")));
        assertEquals(List.of(27273L, 28100L), AudioUserService.parsePositivePidList(ok("27273 28100\n")));

        assertTrue(AudioUserService.parsePositivePidList(timedOut("27273")).isEmpty());
        assertTrue(AudioUserService.parsePositivePidList(truncated("27273")).isEmpty());
        assertTrue(AudioUserService.parsePositivePidList(incompleteEof("27273")).isEmpty());
        assertTrue(AudioUserService.parsePositivePidList(fail(1, "pidof: error 2")).isEmpty());
        assertTrue(AudioUserService.parsePositivePidList(fail(1, "")).isEmpty());
        assertTrue(AudioUserService.parsePositivePidList(ok("0")).isEmpty());
        assertTrue(AudioUserService.parsePositivePidList(ok("pid=27273")).isEmpty());

        // Confirmed exited requires clean exit!=0 with empty output (not error text or timeout)
        assertTrue(AudioUserService.isConfirmedProcessExited(fail(1, "")));
        assertFalse(AudioUserService.isConfirmedProcessExited(fail(2, "pidof: error 2")));
        assertFalse(AudioUserService.isConfirmedProcessExited(timedOut("")));
        assertFalse(AudioUserService.isConfirmedProcessExited(incompleteEof("")));

        // P1-01 & P2-03: final window recheck freshness cap (measured up to stop-app spawn) + post-stop-app PID exit
        long baseNs = 1_000_000_000L;
        assertTrue(AudioUserService.isFinalRecheckFreshEnough(baseNs, baseNs + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(85L)));
        assertTrue(AudioUserService.isFinalRecheckFreshEnough(baseNs, baseNs + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(600L)));
        assertFalse(AudioUserService.isFinalRecheckFreshEnough(baseNs, baseNs + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(601L)));
        assertFalse(AudioUserService.isFinalRecheckFreshEnough(0L, baseNs));
        assertFalse(AudioUserService.isFinalRecheckFreshEnough(baseNs, baseNs - 1L));

        assertTrue(AudioUserService.didTargetPidsExit(fail(1, ""), List.of(27273L)));
        assertTrue(AudioUserService.didTargetPidsExit(ok("31900"), List.of(27273L)));
        assertFalse(AudioUserService.didTargetPidsExit(ok("27273"), List.of(27273L)));
        assertFalse(AudioUserService.didTargetPidsExit(ok("27273 31900"), List.of(27273L)));
        assertFalse(AudioUserService.didTargetPidsExit(timedOut(""), List.of(27273L)));
    }

    @Test
    public void runBoundedProcessMarksStdoutTruncatedAndIncompleteWhenPipeHeldByGrandchild() throws Exception {
        String javaBin = java.nio.file.Paths.get(System.getProperty("java.home"), "bin",
                System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win") ? "java.exe" : "java").toString();
        AudioUserService.CmdResult fits = AudioUserService.runBoundedProcess(
                java.util.List.of(javaBin, "-version"), null, 0L, 5_000L, 64 * 1024);
        assertFalse(fits.timedOut());
        assertEquals(0, fits.exitCode());
        assertFalse(fits.stdoutTruncated());
        assertFalse(fits.stdoutIncomplete());

        AudioUserService.CmdResult clipped = AudioUserService.runBoundedProcess(
                java.util.List.of(javaBin, "-XshowSettings:properties", "-version"), null, 0L, 5_000L, 256);
        assertFalse(clipped.timedOut());
        assertEquals(0, clipped.exitCode());
        assertTrue(clipped.stdoutTruncated());

        // Real grandchild holding stdout open after parent exits 0: must mark stdoutIncomplete=true!
        boolean isWin = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win");
        List<String> holderCmd = isWin
                ? List.of("cmd.exe", "/c", "echo partial-head & start /b ping -n 5 127.0.0.1")
                : List.of("sh", "-c", "printf 'partial-head\\n'; sleep 4 & exit 0");
        AudioUserService.CmdResult held = AudioUserService.runBoundedProcess(holderCmd, null, 0L, 450L, 64 * 1024);
        assertFalse("Parent cmd/sh should exit promptly", held.timedOut());
        assertTrue("Pipe still held open after parent exit must set stdoutIncomplete", held.stdoutIncomplete());
    }
}

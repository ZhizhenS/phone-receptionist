package local.jiexian.phone;

import android.content.AttributionSource;
import android.content.Context;
import android.content.ContextWrapper;
import android.media.*;
import android.os.Binder;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.util.Log;
import java.io.*;
import java.util.ArrayDeque;
import java.util.concurrent.TimeUnit;

public final class AudioUserService extends ILineAudio.Stub {
    static final int RATE = 24000;
    private static final long MIN_UPDATE_APK_BYTES = 100_000L, MAX_UPDATE_APK_BYTES = 80L * 1024L * 1024L;
    static final int DEFAULT_STDOUT_CAP_BYTES = 4096;
    static final int DUMPSYS_STDOUT_CAP_BYTES = 512 * 1024;
    static final long MAX_FINAL_WINDOW_SNAPSHOT_AGE_MS = 600L;
    private static final long[] BANNER_SWEEP_DELAYS_MS = {1500L, 2800L, 4800L};
    private static final java.util.Set<String> SWEEPABLE_DEFAULT_DIALERS =
            java.util.Set.of("com.google.android.dialer", "com.android.dialer");
    private static final java.util.Set<String> EXCLUDED_WINDOW_TYPES = java.util.Set.of(
            "BASE_APPLICATION", "1",
            "APPLICATION", "2",
            "STARTING", "3",
            "STATUS_BAR", "2000",
            "INPUT_METHOD", "2011",
            "WALLPAPER", "2013",
            "DRAG", "2016",
            "NAVIGATION_BAR", "2019",
            "NAVIGATION_BAR_PANEL", "2024",
            "ACCESSIBILITY_OVERLAY", "2032",
            "APPLICATION_OVERLAY", "2038");
    private static final java.util.regex.Pattern DUMP_ERROR_REGEX = java.util.regex.Pattern.compile(
            "DUMP TIMEOUT|Permission Denial|Can.t find service|Failure dumping|Failed to read while dumping service|Error in poll while dumping service|Error dumping service",
            java.util.regex.Pattern.CASE_INSENSITIVE);
    private static final java.util.regex.Pattern CALL_STATE_TOKEN_REGEX =
            java.util.regex.Pattern.compile("(?:^|[^A-Za-z0-9_])mCallState=(-?[0-9]+)");
    private static final java.util.regex.Pattern WINDOW_HEADER_REGEX =
            java.util.regex.Pattern.compile("^(\\s*)Window #\\d+\\s+Window\\{[0-9a-fA-F]+\\s+(u\\d+)\\s+([^}]+)\\}:?\\s*$");
    private static final java.util.regex.Pattern OWNER_PACKAGE_REGEX =
            java.util.regex.Pattern.compile("mOwnerUid=\\d+.*?(?:\\s|^)package=([^\\s,}]+)");
    private static final java.util.regex.Pattern ACTIVITY_RECORD_PKG_REGEX =
            java.util.regex.Pattern.compile("(?:mActivityRecord|mToken)=ActivityRecord\\{[^}]*?\\su\\d+\\s+([^/\\s}]+)/");
    private static final java.util.regex.Pattern MATTRS_PKG_REGEX =
            java.util.regex.Pattern.compile("(?:^|\\s|\\{)pkg\\s*=\\s*([^\\s,}]+)");
    private static final java.util.regex.Pattern MATTRS_TYPE_REGEX =
            java.util.regex.Pattern.compile("(?:^|\\s|\\{)ty\\s*=\\s*([^\\s,}]+)");
    private static final java.util.regex.Pattern POSITIVE_PIDS_REGEX =
            java.util.regex.Pattern.compile("^[1-9][0-9]*(?:\\s+[1-9][0-9]*)*$");
    private static long installLockSeq;
    private static long installLockOwner;
    private static long installLockUntilNs;
    private final java.util.concurrent.atomic.AtomicLong sweepGeneration = new java.util.concurrent.atomic.AtomicLong();
    private java.util.concurrent.ScheduledThreadPoolExecutor sweepExecutor;
    private final Context shell;
    private final AudioManager audio;
    private Session current;

    public AudioUserService(Context context) throws Exception {
        int uid=android.os.Process.myUid();
        Context pkg=context.createPackageContext("com.android.shell",0);
        if(uid!=android.os.Process.SHELL_UID || pkg.getApplicationInfo().uid!=uid)
            throw new IllegalStateException("需要 shell 模式的 Shizuku");
        AttributionSource identity=new AttributionSource.Builder(uid).setPackageName(pkg.getPackageName()).build();
        shell=new ContextWrapper(pkg){
            @Override public AttributionSource getAttributionSource(){return identity;}
            @Override public String getOpPackageName(){return identity.getPackageName();}
        };
        Log.i("ReceptionistAudio","process attribution="+AttributionSource.myAttributionSource().getPackageName()
                +", package context="+pkg.getAttributionSource().getPackageName()+", builders="+uid+"/"+identity.getPackageName());
        audio = shell.getSystemService(AudioManager.class);
    }

    @Override public String grantCallAccess() {
        try {
            Process command = new ProcessBuilder("/system/bin/cmd", "appops", "set", "--uid",
                    "local.jiexian.phone", "MANAGE_ONGOING_CALLS", "allow").redirectErrorStream(true).start();
            if (!command.waitFor(4, TimeUnit.SECONDS)) { command.destroy(); return "系统接听授权超时"; }
            return command.exitValue() == 0 ? "" : "系统拒绝接听授权";
        } catch (IOException | InterruptedException e) { return "无法完成系统接听授权"; }
    }

    static boolean runCmd(String... args) {
        try {
            Process p = new ProcessBuilder(args).redirectErrorStream(true).start();
            if (!p.waitFor(4, TimeUnit.SECONDS)) { p.destroy(); return false; }
            return p.exitValue() == 0;
        } catch (IOException | InterruptedException e) { return false; }
    }

    static boolean isXiaomiFamily() {
        String brand = android.os.Build.BRAND == null ? "" : android.os.Build.BRAND.toLowerCase(java.util.Locale.ROOT);
        String mfg = android.os.Build.MANUFACTURER == null ? "" : android.os.Build.MANUFACTURER.toLowerCase(java.util.Locale.ROOT);
        return brand.contains("xiaomi") || brand.contains("redmi") || brand.contains("poco") || mfg.contains("xiaomi");
    }

    @Override public String setupSystemPermissions() {
        boolean callOk = runCmd("/system/bin/cmd", "appops", "set", "--uid", "local.jiexian.phone", "MANAGE_ONGOING_CALLS", "allow");
        boolean overlayUid = runCmd("/system/bin/cmd", "appops", "set", "--uid", "local.jiexian.phone", "SYSTEM_ALERT_WINDOW", "allow");
        boolean overlayPkg = runCmd("/system/bin/cmd", "appops", "set", "local.jiexian.phone", "SYSTEM_ALERT_WINDOW", "allow");
        boolean bg = runCmd("/system/bin/cmd", "appops", "set", "local.jiexian.phone", "RUN_IN_BACKGROUND", "allow");
        boolean anyBg = runCmd("/system/bin/cmd", "appops", "set", "local.jiexian.phone", "RUN_ANY_IN_BACKGROUND", "allow");
        boolean dozeApp = runCmd("/system/bin/dumpsys", "deviceidle", "whitelist", "+local.jiexian.phone");
        runCmd("/system/bin/dumpsys", "deviceidle", "whitelist", "+moe.shizuku.privileged.api");
        boolean active = runCmd("/system/bin/am", "set-standby-bucket", "local.jiexian.phone", "active");
        boolean miuiOk = true;
        if (isXiaomiFamily()) {
            for (String op : new String[]{"10008", "10017", "10020", "10021", "10033"}) {
                miuiOk &= runCmd("/system/bin/cmd", "appops", "set", "local.jiexian.phone", "MIUIOP(" + op + ")", "allow");
            }
        }
        StringBuilder sb = new StringBuilder();
        sb.append("接听控制=").append(callOk ? "✓" : "✗")
          .append(" 悬浮窗=").append((overlayUid || overlayPkg) ? "✓" : "✗")
          .append(" 防杀白名单=").append((dozeApp && bg && anyBg && active) ? "✓" : "部分完成");
        if (isXiaomiFamily()) sb.append(" 澎湃自启/锁屏=").append(miuiOk ? "✓" : "部分完成");
        return sb.toString();
    }

    @Override public String deviceDiagnostics() {
        String soc = android.os.Build.VERSION.SDK_INT >= 31 && android.os.Build.SOC_MODEL != null
                ? android.os.Build.SOC_MODEL : android.os.Build.HARDWARE;
        AudioDeviceInfo telephony = phoneOutput();
        String route = telephony == null ? "未检测到 TYPE_TELEPHONY" : "TYPE_TELEPHONY 就绪";
        int mode = audio.getMode();
        boolean inCallOrRing = hasActiveSession() || mode == AudioManager.MODE_RINGTONE
                || mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION;
        String cap = inCallOrRing ? "响铃或通话中，已跳过硬件流开闭探测" : capability();
        return "机型：" + android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL
                + "\n系统：Android " + android.os.Build.VERSION.RELEASE + " (SDK " + android.os.Build.VERSION.SDK_INT + ")"
                + "\n芯片平台：" + soc
                + "\n上行设备：" + route
                + "\n通道探测：" + cap;
    }

    static String parseInstallSessionId(String output) {
        if (output == null) return null;
        int open = output.indexOf('['), close = open >= 0 ? output.indexOf(']', open + 1) : -1;
        if (open < 0 || close <= open + 1 || close - open - 1 > 12) return null;
        String candidate = output.substring(open + 1, close).trim();
        if (candidate.isEmpty()) return null;
        for (int i = 0; i < candidate.length(); i++) {
            char c = candidate.charAt(i);
            if (c < '0' || c > '9') return null;
        }
        return candidate;
    }

    private synchronized boolean hasActiveSession() {
        return current != null;
    }

    static boolean isBusyAudioMode(int mode) {
        return mode != AudioManager.MODE_NORMAL;
    }

    private boolean isCallAudioBusy() {
        return hasActiveSession() || isBusyAudioMode(audio.getMode());
    }

    record CmdResult(boolean timedOut, int exitCode, long stdinCopied,
                     boolean stdinOverflow, boolean stdinFailed, boolean stdoutTruncated,
                     boolean stdoutIncomplete, String output) {
        CmdResult(boolean timedOut, int exitCode, long stdinCopied,
                  boolean stdinOverflow, boolean stdinFailed, boolean stdoutTruncated, String output) {
            this(timedOut, exitCode, stdinCopied, stdinOverflow, stdinFailed, stdoutTruncated, false, output);
        }
        CmdResult(boolean timedOut, int exitCode, long stdinCopied,
                  boolean stdinOverflow, boolean stdinFailed, String output) {
            this(timedOut, exitCode, stdinCopied, stdinOverflow, stdinFailed, false, false, output);
        }
    }

    static CmdResult runBoundedProcess(java.util.List<String> command, InputStream stdinData,
                                       long maxStdinBytes, long timeoutMs) throws IOException, InterruptedException {
        return runBoundedProcess(command, stdinData, maxStdinBytes, timeoutMs, DEFAULT_STDOUT_CAP_BYTES);
    }

    static CmdResult runBoundedProcess(java.util.List<String> command, InputStream stdinData,
                                       long maxStdinBytes, long timeoutMs, int maxStdoutBytes) throws IOException, InterruptedException {
        long boundedTimeoutMs = Math.max(50L, timeoutMs);
        int capBytes = Math.max(256, maxStdoutBytes);
        long deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(boundedTimeoutMs);
        Process proc = new ProcessBuilder(command).redirectErrorStream(true).start();
        ByteArrayOutputStream kept = new ByteArrayOutputStream(Math.min(capBytes, 8192));
        final java.util.concurrent.atomic.AtomicBoolean truncatedFlag = new java.util.concurrent.atomic.AtomicBoolean();
        final java.util.concurrent.atomic.AtomicBoolean eofReachedFlag = new java.util.concurrent.atomic.AtomicBoolean();
        final java.util.concurrent.atomic.AtomicBoolean readFailedFlag = new java.util.concurrent.atomic.AtomicBoolean();
        Thread drainer = new Thread(() -> {
            byte[] buf = new byte[4096];
            int n;
            try (InputStream out = proc.getInputStream()) {
                while ((n = out.read(buf)) != -1) {
                    synchronized (kept) {
                        int room = capBytes - kept.size();
                        if (room > 0) {
                            int toWrite = Math.min(n, room);
                            kept.write(buf, 0, toWrite);
                            if (toWrite < n) truncatedFlag.set(true);
                        } else if (n > 0) {
                            truncatedFlag.set(true);
                        }
                    }
                }
                eofReachedFlag.set(true);
            } catch (IOException ioe) {
                readFailedFlag.set(true);
            }
        }, "ota-proc-drain");
        drainer.setDaemon(true);
        drainer.start();

        final java.util.concurrent.atomic.AtomicLong copiedBytes = new java.util.concurrent.atomic.AtomicLong();
        final java.util.concurrent.atomic.AtomicBoolean overflowFlag = new java.util.concurrent.atomic.AtomicBoolean();
        final java.util.concurrent.atomic.AtomicBoolean writeFailedFlag = new java.util.concurrent.atomic.AtomicBoolean();
        final Thread feeder;
        if (stdinData != null) {
            feeder = new Thread(() -> {
                byte[] buf = new byte[16384];
                long copied = 0;
                int n;
                try (OutputStream stdin = proc.getOutputStream()) {
                    while ((n = stdinData.read(buf)) != -1) {
                        if (copied + n > maxStdinBytes) {
                            overflowFlag.set(true);
                            int allowed = (int) Math.max(0L, maxStdinBytes - copied);
                            if (allowed > 0) {
                                stdin.write(buf, 0, allowed);
                                copied += allowed;
                                copiedBytes.set(copied);
                            }
                            break;
                        }
                        stdin.write(buf, 0, n);
                        copied += n;
                        copiedBytes.set(copied);
                    }
                    stdin.flush();
                } catch (IOException ioe) {
                    writeFailedFlag.set(true);
                } finally {
                    copiedBytes.set(copied);
                }
            }, "ota-proc-feed");
            feeder.setDaemon(true);
            feeder.start();
        } else {
            feeder = null;
            reapProcessStreamsAsync(null, proc.getOutputStream(), null, null, null);
        }

        boolean exited = false;
        try {
            exited = proc.waitFor(boundedTimeoutMs, TimeUnit.MILLISECONDS);
            if (!exited) {
                // Hand process destruction & potentially monitor-locked stream closes to an async daemon reaper
                // so the timed caller thread never blocks on BufferedOutputStream locks or grandchild pipe holders.
                reapProcessStreamsAsync(proc, proc.getOutputStream(), proc.getInputStream(), feeder, drainer);
            } else {
                long remMs = Math.max(20L, TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime()));
                if (feeder != null) {
                    feeder.join(Math.min(150L, remMs));
                }
                long remMs2 = Math.max(200L, TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime()));
                drainer.join(remMs2);
                if ((feeder != null && feeder.isAlive()) || drainer.isAlive()) {
                    reapProcessStreamsAsync(null,
                            feeder != null && feeder.isAlive() ? proc.getOutputStream() : null,
                            drainer.isAlive() ? proc.getInputStream() : null,
                            feeder, drainer);
                }
            }
        } catch (InterruptedException ie) {
            reapProcessStreamsAsync(proc, proc.getOutputStream(), proc.getInputStream(), feeder, drainer);
            throw ie;
        }

        boolean stdoutIncomplete = !exited || drainer.isAlive() || !eofReachedFlag.get() || readFailedFlag.get();
        String text;
        synchronized (kept) {
            text = kept.toString(java.nio.charset.StandardCharsets.UTF_8).trim();
        }
        int code = exited ? proc.exitValue() : -1;
        return new CmdResult(!exited, code, copiedBytes.get(), overflowFlag.get(),
                writeFailedFlag.get(), truncatedFlag.get(), stdoutIncomplete, text);
    }

    private static void reapProcessStreamsAsync(Process proc, OutputStream stdin, InputStream stdout,
                                                Thread feeder, Thread drainer) {
        Thread reaper = new Thread(() -> {
            if (proc != null) {
                try { proc.destroyForcibly(); } catch (Throwable ignored) {}
            }
            if (feeder != null) feeder.interrupt();
            if (drainer != null) drainer.interrupt();
            if (stdin != null) {
                try { stdin.close(); } catch (Throwable ignored) {}
            }
            if (stdout != null) {
                try { stdout.close(); } catch (Throwable ignored) {}
            }
        }, "ota-proc-reaper");
        reaper.setDaemon(true);
        reaper.start();
    }

    /**
     * POSIX shell body executed by detached commit process with $1 = numeric sessionId.
     * Deliberately contains ZERO single-quote characters to eliminate nested shell quoting hazards,
     * checks both telephony.registry and Android 14-16 AudioService Requested/Actual mode lines,
     * and fails closed (install-abandon) if dumpsys output cannot be read.
     */
    static String buildCommitInnerScript() {
        String modeLine = "^[[:space:]]*(-[[:space:]]+)?((Requested mode|Actual mode|mMode)[[:space:]]*=|Mode:)[[:space:]]*MODE_[A-Z0-9_]+";
        String normalLine = "^[[:space:]]*(-[[:space:]]+)?((Requested mode|Actual mode|mMode)[[:space:]]*=|Mode:)[[:space:]]*MODE_NORMAL([[:space:]]|$)";
        String dumpErrors = "DUMP TIMEOUT|Permission Denial|Can.t find service|Failure dumping|Failed to read while dumping service|Error in poll while dumping service|Error dumping service";
        return "SID=\"$1\"; "
                + "sleep 0.08; "
                + "TEL=\"$(/system/bin/dumpsys -t 2 telephony.registry 2>&1)\"; TEL_RC=$?; "
                + "AUD=\"$(/system/bin/dumpsys -t 2 audio 2>&1)\"; AUD_RC=$?; "
                + "if [ \"$TEL_RC\" -ne 0 ] || [ \"$AUD_RC\" -ne 0 ]; then "
                + "/system/bin/cmd package install-abandon \"$SID\" >/dev/null 2>&1; exit 21; fi; "
                + "if printf \"%s\\n%s\\n\" \"$TEL\" \"$AUD\" | grep -Eiq \"" + dumpErrors + "\"; then "
                + "/system/bin/cmd package install-abandon \"$SID\" >/dev/null 2>&1; exit 21; fi; "
                + "STATES=\"$(printf \"%s\\n\" \"$TEL\" | grep -Eo \"(^|[^A-Za-z0-9_])mCallState=-?[0-9]+\" | grep -Eo \"mCallState=-?[0-9]+\")\"; "
                + "MODES=\"$(printf \"%s\\n\" \"$AUD\" | grep -E \"" + modeLine + "\")\"; "
                + "if [ -z \"$STATES\" ] || [ -z \"$MODES\" ]; then "
                + "/system/bin/cmd package install-abandon \"$SID\" >/dev/null 2>&1; exit 21; fi; "
                + "if printf \"%s\\n\" \"$MODES\" | grep -Eq \"MODE_INVALID\"; then "
                + "/system/bin/cmd package install-abandon \"$SID\" >/dev/null 2>&1; exit 21; fi; "
                + "if printf \"%s\\n\" \"$STATES\" | grep -Evq \"^mCallState=0$\" "
                + "|| printf \"%s\\n\" \"$MODES\" | grep -Evq \"" + normalLine + "\"; then "
                + "/system/bin/cmd package install-abandon \"$SID\" >/dev/null 2>&1; exit 20; fi; "
                + "if /system/bin/cmd package install-commit \"$SID\" >/dev/null 2>&1; then "
                + "sleep 1; /system/bin/am start -a android.intent.action.MAIN -n local.jiexian.phone/.MainActivity >/dev/null 2>&1; fi";
    }

    static java.util.List<String> buildShizukuDetachedCommitCommand(String sessionId) {
        if (sessionId == null || !sessionId.matches("^[0-9]{1,12}$")) {
            throw new IllegalArgumentException("Invalid install session id");
        }
        String launcher = "if command -v setsid >/dev/null 2>&1; then "
                + "setsid /system/bin/sh -c \"$1\" sh \"$2\" </dev/null >/dev/null 2>&1 & "
                + "else "
                + "( /system/bin/sh -c \"$1\" sh \"$2\" ) </dev/null >/dev/null 2>&1 & "
                + "fi";
        return java.util.List.of("/system/bin/sh", "-c", launcher, "sh", buildCommitInnerScript(), sessionId);
    }

    static java.util.List<String> buildRootDetachedCommitCommand(String sessionId) {
        if (sessionId == null || !sessionId.matches("^[0-9]{1,12}$")) {
            throw new IllegalArgumentException("Invalid install session id");
        }
        String inner = buildCommitInnerScript();
        if (inner.indexOf('\'') >= 0) {
            throw new IllegalStateException("Inner script must not contain single quotes");
        }
        String suPayload = "if command -v setsid >/dev/null 2>&1; then "
                + "setsid /system/bin/sh -c '" + inner + "' sh " + sessionId + " </dev/null >/dev/null 2>&1 & "
                + "else "
                + "( /system/bin/sh -c '" + inner + "' sh " + sessionId + " ) </dev/null >/dev/null 2>&1 & "
                + "fi";
        return java.util.List.of("su", "-c", suPayload);
    }

    private static void abandonInstallSession(String sessionId) {
        if (sessionId == null || sessionId.isEmpty()) return;
        try {
            runBoundedProcess(java.util.List.of("/system/bin/cmd", "package", "install-abandon", sessionId),
                    null, 0L, 4_000L);
        } catch (Exception ignored) {}
    }

    @Override public String installSelfUpdate(ParcelFileDescriptor apkFd, long apkSize) {
        if (apkFd == null) return "安装包文件句柄为空";
        try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(apkFd)) {
            if (apkSize < MIN_UPDATE_APK_BYTES || apkSize > MAX_UPDATE_APK_BYTES) return "安装包体积异常";
            if (isCallAudioBusy()) return "通话或响铃进行中，已暂停覆盖安装";
            final long myLockToken;
            synchronized (AudioUserService.class) {
                long now = System.nanoTime();
                if (now < installLockUntilNs) return "正在执行安装，请稍候";
                myLockToken = ++installLockSeq;
                installLockOwner = myLockToken;
                installLockUntilNs = now + TimeUnit.SECONDS.toNanos(45);
            }
            String sessionId = null;
            boolean committed = false;
            try {
                CmdResult createRes = runBoundedProcess(
                        java.util.List.of("/system/bin/cmd", "package", "install-create",
                                "-r", "--user", "0", "-S", Long.toString(apkSize)),
                        null, 0L, 10_000L);
                if (createRes.timedOut()) return "创建系统安装会话超时";
                sessionId = parseInstallSessionId(createRes.output());
                if (createRes.exitCode() != 0 || sessionId == null) {
                    return "创建系统安装会话失败";
                }

                CmdResult writeRes = runBoundedProcess(
                        java.util.List.of("/system/bin/cmd", "package", "install-write",
                                "-S", Long.toString(apkSize), sessionId, "base.apk", "-"),
                        in, apkSize, 30_000L);
                if (writeRes.timedOut()) {
                    abandonInstallSession(sessionId);
                    return "写入系统安装会话超时";
                }
                if (writeRes.stdinOverflow() || writeRes.stdinCopied() != apkSize || writeRes.exitCode() != 0) {
                    abandonInstallSession(sessionId);
                    return "写入安装包数据失败";
                }
                if (isCallAudioBusy()) {
                    abandonInstallSession(sessionId);
                    return "来电切入，已自动中止安装保住通话";
                }

                new ProcessBuilder(buildShizukuDetachedCommitCommand(sessionId)).start();
                committed = true;
                return "";
            } catch (IOException | InterruptedException e) {
                if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                abandonInstallSession(sessionId);
                return "调用系统安装服务失败";
            } finally {
                synchronized (AudioUserService.class) {
                    if (installLockOwner == myLockToken) {
                        if (committed) {
                            installLockUntilNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
                        } else {
                            installLockOwner = 0L;
                            installLockUntilNs = 0L;
                        }
                    }
                }
            }
        } catch (IOException e) {
            return "关闭安装包句柄失败";
        }
    }

    private AudioDeviceInfo phoneOutput() {
        for (AudioDeviceInfo device : audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS))
            if (device.getType() == AudioDeviceInfo.TYPE_TELEPHONY) return device;
        return null;
    }
    @Override public synchronized String capability() {
        long identity = Binder.clearCallingIdentity();
        try {
            int mode = audio.getMode();
            boolean busyAudio = current != null || mode == AudioManager.MODE_RINGTONE
                    || mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION;
            if(busyAudio){
                if(current==null && phoneOutput()==null)return "未能初始化电话音频 · 系统未提供电话上行通道";
                return "已找到电话音频通道";
            }
            if(current==null){
                Pair pair=streams();
                try{
                    if(pair.input.getState()!=AudioRecord.STATE_INITIALIZED || pair.output.getState()!=AudioTrack.STATE_INITIALIZED)
                        throw new IllegalStateException("电话音频对象未初始化");
                    Log.i("ReceptionistAudio","probe initialized recordSession="+pair.input.getAudioSessionId()
                            +" trackSession="+pair.output.getAudioSessionId()+" output=TYPE_TELEPHONY");
                }finally{pair.input.release();pair.output.release();}
            }
            return "已找到电话音频通道";
        } catch(RuntimeException e){
            Log.w("ReceptionistAudio","probe",e);
            return "未能初始化电话音频 · "+diagnosis(e);
        } finally { Binder.restoreCallingIdentity(identity); }
    }
    static AudioFormat format(int mask) {
        return new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(RATE).setChannelMask(mask).build();
    }
    private record Pair(AudioRecord input, AudioTrack output) {}
    private static String diagnosis(Throwable e){
        return e.getClass().getSimpleName()+(e.getMessage()==null?"":" · "+e.getMessage());
    }
    private Pair streams() {
        AudioFormat in = format(AudioFormat.CHANNEL_IN_MONO), out = format(AudioFormat.CHANNEL_OUT_MONO);
        AudioDeviceInfo device = phoneOutput();
        if (device == null) throw new IllegalStateException("系统未提供电话上行通道");
        int inputSize = AudioRecord.getMinBufferSize(RATE,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT);
        AudioRecord input = new AudioRecord.Builder().setContext(shell).setAudioSource(MediaRecorder.AudioSource.VOICE_DOWNLINK)
                .setAudioFormat(in).setBufferSizeInBytes(Math.max(3840,inputSize*2)).build();
        AudioTrack track = null;
        try {
            int outputSize = AudioTrack.getMinBufferSize(RATE,AudioFormat.CHANNEL_OUT_MONO,AudioFormat.ENCODING_PCM_16BIT);
            track = new AudioTrack.Builder().setContext(shell).setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    .setAudioFormat(out).setBufferSizeInBytes(Math.max(3840,outputSize)).build();
            if (!track.setPreferredDevice(device)) throw new IllegalStateException("系统拒绝选择电话上行通道");
            return new Pair(input,track);
        } catch (RuntimeException e) { input.release(); if(track!=null) track.release(); throw e; }
    }

    @Override public synchronized ParcelFileDescriptor start(String id, ParcelFileDescriptor recording) {
        sweepGeneration.incrementAndGet();
        long identity = Binder.clearCallingIdentity();
        try {
            if (current != null) throw new IllegalStateException("已有通话使用音频");
            ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
            Pair pair = null;
            try {
                pair = streams();
                current = new Session(id,pair,pipe[1],recording);
                recording=null; // The session now owns the recording descriptor.
                current.begin();
                return pipe[0];
            } catch (IOException | RuntimeException e) {
                if (current != null) { current.close(); current=null; }
                else { if(pair!=null){pair.input.release();pair.output.release();} pipe[1].close(); }
                pipe[0].close();
                Log.w("ReceptionistAudio","start",e);
                throw new IllegalStateException("电话音频启动失败 · "+diagnosis(e));
            }
        } catch(IOException e) {throw new IllegalStateException("通话管道打开失败");}
        finally {
            try{if(recording!=null)recording.close();}
            catch(IOException e){Log.w("ReceptionistAudio","close recording descriptor",e);}
            finally{Binder.restoreCallingIdentity(identity);}
        }
    }
    @Override public synchronized void play(String id,byte[] pcm) {
        if(current!=null && current.id.equals(id)) current.enqueue(pcm);
    }
    @Override public synchronized int pendingMs(String id) {
        return current!=null && current.id.equals(id) ? current.pending() : 0;
    }
    @Override public synchronized void clear(String id) {
        if(current!=null && current.id.equals(id)) current.clear();
    }
    // Reserved AIDL slot 7. A global endCall cannot identify the intended call.
    @Override public boolean endCall(){return false;}
    @Override public void stop(String id) {
        Session old=null;
        synchronized(this){
            if(current!=null && current.id.equals(id)){old=current;current=null;}
        }
        if(old!=null)old.close();
    }
    @Override public void setDialerBannerSweep(boolean arm) {
        long gen = sweepGeneration.incrementAndGet();
        if (!arm || !isXiaomiFamily()) return;
        java.util.concurrent.ScheduledThreadPoolExecutor exec;
        synchronized (this) {
            if (sweepExecutor == null) {
                sweepExecutor = new java.util.concurrent.ScheduledThreadPoolExecutor(1, r -> {
                    Thread t = new Thread(r, "dialer-banner-sweep");
                    t.setDaemon(true);
                    return t;
                });
                sweepExecutor.setRemoveOnCancelPolicy(true);
            }
            exec = sweepExecutor;
        }
        final java.util.concurrent.atomic.AtomicBoolean settled = new java.util.concurrent.atomic.AtomicBoolean(false);
        for (long delayMs : BANNER_SWEEP_DELAYS_MS) {
            exec.schedule(() -> runBannerSweepCheck(gen, settled), delayMs, TimeUnit.MILLISECONDS);
        }
    }

    enum SweepDecision {
        CLEAN_NO_ZOMBIE,
        ABORT_NON_SWEEPABLE_DIALER,
        ABORT_CALL_ACTIVE_OR_UNSAFE,
        DEFER_DIALER_FOREGROUND,
        SWEEP_ZOMBIE_BANNER
    }

    record SweepEvaluation(SweepDecision decision, String dialerPackage) {}

    private static boolean healthyDump(CmdResult res) {
        return res != null
                && !res.timedOut()
                && !res.stdoutTruncated()
                && !res.stdoutIncomplete()
                && res.exitCode() == 0
                && res.output() != null
                && !res.output().isEmpty()
                && !DUMP_ERROR_REGEX.matcher(res.output()).find();
    }

    private static String extractRawDefaultDialer(CmdResult res) {
        if (!healthyDump(res)) return null;
        String candidate = res.output().trim();
        int nl = candidate.indexOf('\n');
        if (nl >= 0) candidate = candidate.substring(0, nl).trim();
        return candidate.isEmpty() ? null : candidate;
    }

    static String parseSweepableDefaultDialer(CmdResult res) {
        String candidate = extractRawDefaultDialer(res);
        return candidate != null && SWEEPABLE_DEFAULT_DIALERS.contains(candidate) ? candidate : null;
    }

    static boolean isTelephonyRegistryAllIdle(CmdResult telReg) {
        if (!healthyDump(telReg)) return false;
        java.util.regex.Matcher m = CALL_STATE_TOKEN_REGEX.matcher(telReg.output());
        int count = 0;
        while (m.find()) {
            count++;
            if (!"0".equals(m.group(1))) return false;
        }
        return count > 0;
    }

    static boolean isTelecomCallsEmpty(CmdResult telecom) {
        if (!healthyDump(telecom)) return false;
        String[] lines = telecom.output().split("\\r?\\n");
        boolean inMCalls = false;
        boolean closedByAudioMgr = false;
        boolean inCallAudioMgr = false;
        boolean awaitingForegroundValue = false;
        boolean sawForegroundCall = false;
        for (String raw : lines) {
            String trimmed = raw.trim();
            if (!inMCalls && !closedByAudioMgr) {
                if ("mCalls:".equals(trimmed)) {
                    inMCalls = true;
                }
                continue;
            }
            if (inMCalls) {
                if ("mCallAudioManager:".equals(trimmed)) {
                    inMCalls = false;
                    closedByAudioMgr = true;
                    inCallAudioMgr = true;
                    continue;
                }
                if (!trimmed.isEmpty()) {
                    return false;
                }
                continue;
            }
            if (inCallAudioMgr) {
                if (awaitingForegroundValue) {
                    if (trimmed.isEmpty()) continue;
                    if (!"null".equals(trimmed)) return false;
                    sawForegroundCall = true;
                    awaitingForegroundValue = false;
                    break;
                }
                if ("Foreground call:".equals(trimmed)) {
                    awaitingForegroundValue = true;
                } else if (trimmed.startsWith("Foreground call:")) {
                    String rest = trimmed.substring("Foreground call:".length()).trim();
                    if (!"null".equals(rest)) return false;
                    sawForegroundCall = true;
                    break;
                }
            }
        }
        return closedByAudioMgr && (!awaitingForegroundValue) && sawForegroundCall;
    }

    private static int leadingWhitespaceCount(String line) {
        int i = 0;
        while (i < line.length()) {
            char c = line.charAt(i);
            if (c != ' ' && c != '\t') break;
            i++;
        }
        return i;
    }

    static String vriTag(String windowTitle) {
        if (windowTitle == null) return "";
        String t = windowTitle.trim();
        int dot = t.lastIndexOf('.');
        return dot >= 0 ? t.substring(dot + 1).trim() : t;
    }

    private static final class ParsedWindow {
        final String user;
        final String title;
        String ownerPkg;
        String attrsPkg;
        String activityRecordPkg;
        String winType;
        boolean inMainAttrs;
        int attrsBraceDepth;
        boolean hasActivityRecord;
        boolean viewVisible;
        boolean hasSurface;
        boolean isOnScreen;
        boolean isVisible;
        boolean exiting;
        ParsedWindow(String user, String title) {
            this.user = user;
            this.title = title;
        }
    }

    private static int braceDelta(String s) {
        int delta = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '{') delta++;
            else if (c == '}') delta--;
        }
        return delta;
    }

    private static boolean isSysUiPackage(String pkg) {
        return "com.android.systemui".equals(pkg) || "miui.systemui.plugin".equals(pkg);
    }

    private static boolean isExactSuperIslandDialerTitle(String rawTitle, String dialerPkg) {
        if (rawTitle == null) return false;
        String t = rawTitle.trim();
        return "dialer".equalsIgnoreCase(t)
                || dialerPkg.equalsIgnoreCase(t)
                || "miui.systemui.plugin.dialer".equalsIgnoreCase(t)
                || "com.android.systemui.dialer".equalsIgnoreCase(t);
    }

    private static boolean hasStandaloneToken(String line, String token) {
        int idx = line.indexOf(token);
        while (idx >= 0) {
            boolean leftOk = idx == 0 || Character.isWhitespace(line.charAt(idx - 1));
            int end = idx + token.length();
            boolean rightOk = end == line.length() || Character.isWhitespace(line.charAt(end));
            if (leftOk && rightOk) return true;
            idx = line.indexOf(token, idx + 1);
        }
        return false;
    }

    private static boolean isVisibleDialerOrAmbiguousStartingUi(ParsedWindow w, String dialerPkg) {
        boolean activelyShown = !w.exiting && (w.isVisible || w.isOnScreen || w.viewVisible || w.hasSurface);
        if (!activelyShown) return false;

        boolean startingWindow = "STARTING".equals(w.winType) || "3".equals(w.winType)
                || w.title.startsWith("Splash Screen ") || w.title.startsWith("SnapshotStartingWindow");
        if (startingWindow) {
            if (w.activityRecordPkg != null) {
                return dialerPkg.equals(w.activityRecordPkg);
            }
            if (dialerPkg.equals(w.attrsPkg) || dialerPkg.equals(w.ownerPkg) || w.title.contains(dialerPkg)) {
                return true;
            }
            if (w.title.startsWith("Splash Screen ")) {
                String targetPkg = w.title.substring("Splash Screen ".length()).trim();
                if (!targetPkg.isEmpty() && !targetPkg.contains(" ")) {
                    return targetPkg.equals(dialerPkg) || targetPkg.startsWith(dialerPkg + "/");
                }
            }
            // TaskSnapshotWindow ("SnapshotStartingWindow for taskId=...") without ActivityRecord
            // does not expose the target package in title or ownerPkg; defer conservatively.
            return true;
        }

        return w.title.startsWith(dialerPkg + "/")
                || dialerPkg.equals(w.activityRecordPkg)
                || ((dialerPkg.equals(w.attrsPkg) || dialerPkg.equals(w.ownerPkg))
                && (w.hasActivityRecord
                || "BASE_APPLICATION".equals(w.winType) || "1".equals(w.winType)
                || "APPLICATION".equals(w.winType) || "2".equals(w.winType)));
    }

    private static boolean isStuckSuperIslandDialerWindow(ParsedWindow w, String dialerPkg) {
        if (!"u0".equals(w.user) || w.exiting || w.hasActivityRecord || w.activityRecordPkg != null) return false;
        if (w.title.contains("/") || w.title.startsWith("Splash Screen ") || w.title.startsWith("SnapshotStartingWindow")) {
            return false;
        }
        if (w.winType == null || EXCLUDED_WINDOW_TYPES.contains(w.winType)) {
            return false;
        }
        // Must be hosted by SystemUI / HyperOS Super Island plugin, never Dialer's own overlay or a 3rd-party app.
        boolean hasSysUiIdentity = isSysUiPackage(w.ownerPkg) || isSysUiPackage(w.attrsPkg);
        if (!hasSysUiIdentity) return false;
        if (w.ownerPkg != null && !isSysUiPackage(w.ownerPkg)) return false;
        if (w.attrsPkg != null && !isSysUiPackage(w.attrsPkg) && !dialerPkg.equals(w.attrsPkg)) return false;
        if (!isExactSuperIslandDialerTitle(w.title, dialerPkg)) return false;
        return w.isVisible || w.isOnScreen || (w.viewVisible && w.hasSurface);
    }

    static SweepEvaluation evaluateDialerBannerSweep(CmdResult defaultDialerRes,
                                                     CmdResult telRegRes,
                                                     CmdResult telecomRes,
                                                     CmdResult windowsRes) {
        String rawDialer = extractRawDefaultDialer(defaultDialerRes);
        if (rawDialer == null) {
            return new SweepEvaluation(SweepDecision.ABORT_CALL_ACTIVE_OR_UNSAFE, null);
        }
        if (!SWEEPABLE_DEFAULT_DIALERS.contains(rawDialer)) {
            return new SweepEvaluation(SweepDecision.ABORT_NON_SWEEPABLE_DIALER, null);
        }
        String dialerPkg = rawDialer;
        if (!isTelephonyRegistryAllIdle(telRegRes) || !isTelecomCallsEmpty(telecomRes) || !healthyDump(windowsRes)) {
            return new SweepEvaluation(SweepDecision.ABORT_CALL_ACTIVE_OR_UNSAFE, dialerPkg);
        }
        String[] lines = windowsRes.output().split("\\r?\\n");
        java.util.ArrayList<ParsedWindow> parsedWindows = new java.util.ArrayList<>();
        ParsedWindow currentWin = null;
        int currentIndent = -1;
        boolean focusHasDialerActivity = false;
        String activityPrefix = dialerPkg + "/";

        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;

            if (trimmed.startsWith("mResumeActivity:") || trimmed.startsWith("mResumeActivity=")
                    || trimmed.startsWith("mCurrentFocus=") || trimmed.startsWith("mFocusedApp=")
                    || trimmed.startsWith("mTopFocusedApp=")) {
                if (trimmed.contains(activityPrefix)) {
                    focusHasDialerActivity = true;
                }
            }

            java.util.regex.Matcher header = WINDOW_HEADER_REGEX.matcher(line);
            if (header.matches()) {
                currentIndent = header.group(1).length();
                currentWin = new ParsedWindow(header.group(2), header.group(3).trim());
                parsedWindows.add(currentWin);
                continue;
            }

            if (currentWin != null) {
                if (leadingWhitespaceCount(line) <= currentIndent) {
                    currentWin = null;
                    currentIndent = -1;
                    continue;
                }
                if (currentWin.ownerPkg == null && trimmed.startsWith("mOwnerUid=")) {
                    java.util.regex.Matcher om = OWNER_PACKAGE_REGEX.matcher(trimmed);
                    if (om.find() && !"null".equals(om.group(1))) {
                        currentWin.ownerPkg = om.group(1);
                    }
                }
                if (trimmed.startsWith("mAttrs={")) {
                    currentWin.inMainAttrs = true;
                    currentWin.attrsBraceDepth = 0;
                } else if (currentWin.inMainAttrs
                        && (trimmed.startsWith("paramsForRotation:") || trimmed.startsWith("ROTATION_")
                        || trimmed.startsWith("Requested ") || trimmed.startsWith("mBaseLayer=")
                        || trimmed.startsWith("mViewVisibility=") || trimmed.startsWith("mHasSurface="))) {
                    currentWin.inMainAttrs = false;
                }
                if (currentWin.inMainAttrs) {
                    if (currentWin.attrsPkg == null) {
                        java.util.regex.Matcher pm = MATTRS_PKG_REGEX.matcher(trimmed);
                        if (pm.find() && !"null".equals(pm.group(1))) {
                            currentWin.attrsPkg = pm.group(1);
                        }
                    }
                    if (currentWin.winType == null) {
                        java.util.regex.Matcher tm = MATTRS_TYPE_REGEX.matcher(trimmed);
                        if (tm.find() && !"null".equals(tm.group(1))) {
                            currentWin.winType = tm.group(1);
                        }
                    }
                    currentWin.attrsBraceDepth += braceDelta(trimmed);
                    if (currentWin.attrsBraceDepth <= 0) {
                        currentWin.inMainAttrs = false;
                    }
                }
                if (trimmed.contains("mActivityRecord=ActivityRecord{") || trimmed.contains("mToken=ActivityRecord{")) {
                    currentWin.hasActivityRecord = true;
                    if (currentWin.activityRecordPkg == null) {
                        java.util.regex.Matcher am = ACTIVITY_RECORD_PKG_REGEX.matcher(trimmed);
                        if (am.find() && !"null".equals(am.group(1))) {
                            currentWin.activityRecordPkg = am.group(1);
                        }
                    }
                }
                if (hasStandaloneToken(trimmed, "mViewVisibility=0x0")) currentWin.viewVisible = true;
                if (hasStandaloneToken(trimmed, "mHasSurface=true")) currentWin.hasSurface = true;
                if (hasStandaloneToken(trimmed, "isOnScreen=true")) currentWin.isOnScreen = true;
                if (hasStandaloneToken(trimmed, "isVisible=true")) currentWin.isVisible = true;
                if (hasStandaloneToken(trimmed, "mDestroying=true") || hasStandaloneToken(trimmed, "mAnimatingExit=true")) {
                    currentWin.exiting = true;
                }
            }
        }

        if (parsedWindows.isEmpty()) {
            return new SweepEvaluation(SweepDecision.ABORT_CALL_ACTIVE_OR_UNSAFE, dialerPkg);
        }
        if (focusHasDialerActivity) {
            return new SweepEvaluation(SweepDecision.DEFER_DIALER_FOREGROUND, dialerPkg);
        }
        boolean zombieFound = false;
        for (ParsedWindow w : parsedWindows) {
            if (isVisibleDialerOrAmbiguousStartingUi(w, dialerPkg)) {
                return new SweepEvaluation(SweepDecision.DEFER_DIALER_FOREGROUND, dialerPkg);
            }
            if (isStuckSuperIslandDialerWindow(w, dialerPkg)) {
                zombieFound = true;
            }
        }
        return new SweepEvaluation(zombieFound ? SweepDecision.SWEEP_ZOMBIE_BANNER : SweepDecision.CLEAN_NO_ZOMBIE, dialerPkg);
    }

    static java.util.List<Long> parsePositivePidList(CmdResult pidofRes) {
        if (pidofRes == null || pidofRes.timedOut() || pidofRes.stdoutTruncated()
                || pidofRes.stdoutIncomplete() || pidofRes.exitCode() != 0 || pidofRes.output() == null) {
            return java.util.Collections.emptyList();
        }
        String out = pidofRes.output().trim();
        if (out.isEmpty() || !POSITIVE_PIDS_REGEX.matcher(out).matches()) {
            return java.util.Collections.emptyList();
        }
        String[] parts = out.split("\\s+");
        java.util.ArrayList<Long> pids = new java.util.ArrayList<>(parts.length);
        for (String p : parts) {
            try {
                long v = Long.parseLong(p);
                if (v <= 0L) return java.util.Collections.emptyList();
                pids.add(v);
            } catch (NumberFormatException nfe) {
                return java.util.Collections.emptyList();
            }
        }
        return java.util.Collections.unmodifiableList(pids);
    }

    static boolean isConfirmedProcessExited(CmdResult pidofRes) {
        return pidofRes != null
                && !pidofRes.timedOut()
                && !pidofRes.stdoutTruncated()
                && !pidofRes.stdoutIncomplete()
                && pidofRes.exitCode() != 0
                && (pidofRes.output() == null || pidofRes.output().trim().isEmpty());
    }

    record TimedSweepEvaluation(SweepEvaluation evaluation, long windowSnapshotStartNs) {}

    static boolean isFinalRecheckFreshEnough(long windowSnapshotStartNs, long nowNs) {
        if (windowSnapshotStartNs <= 0L || nowNs < windowSnapshotStartNs) return false;
        long ageMs = TimeUnit.NANOSECONDS.toMillis(nowNs - windowSnapshotStartNs);
        return ageMs <= MAX_FINAL_WINDOW_SNAPSHOT_AGE_MS;
    }

    static boolean didTargetPidsExit(CmdResult postStopPidofRes, java.util.List<Long> targetPids) {
        if (isConfirmedProcessExited(postStopPidofRes)) return true;
        java.util.List<Long> remaining = parsePositivePidList(postStopPidofRes);
        if (remaining.isEmpty()) return false;
        for (Long pid : remaining) {
            if (targetPids.contains(pid)) return false;
        }
        return true;
    }

    private TimedSweepEvaluation collectLiveSweepEvaluation(long gen) throws IOException, InterruptedException {
        if (sweepGeneration.get() != gen || isCallAudioBusy()) return null;
        CmdResult dialerRes = runBoundedProcess(
                java.util.List.of("/system/bin/cmd", "telecom", "get-default-dialer"),
                null, 0L, 2_000L, DEFAULT_STDOUT_CAP_BYTES);
        if (sweepGeneration.get() != gen || isCallAudioBusy()) return null;

        CmdResult telRegRes = runBoundedProcess(
                java.util.List.of("/system/bin/dumpsys", "-t", "2", "telephony.registry"),
                null, 0L, 2_500L, DUMPSYS_STDOUT_CAP_BYTES);
        if (sweepGeneration.get() != gen || isCallAudioBusy()) return null;

        CmdResult telecomRes = runBoundedProcess(
                java.util.List.of("/system/bin/dumpsys", "-t", "2", "telecom"),
                null, 0L, 2_500L, DUMPSYS_STDOUT_CAP_BYTES);
        if (sweepGeneration.get() != gen || isCallAudioBusy()) return null;

        long winStartNs = System.nanoTime();
        CmdResult windowsRes = runBoundedProcess(
                java.util.List.of("/system/bin/dumpsys", "-t", "2", "window", "windows"),
                null, 0L, 2_500L, DUMPSYS_STDOUT_CAP_BYTES);
        if (sweepGeneration.get() != gen || isCallAudioBusy()) return null;

        return new TimedSweepEvaluation(evaluateDialerBannerSweep(dialerRes, telRegRes, telecomRes, windowsRes), winStartNs);
    }

    private void runBannerSweepCheck(long gen, java.util.concurrent.atomic.AtomicBoolean settled) {
        if (settled.get() || sweepGeneration.get() != gen) return;
        if (hasActiveSession()) {
            settled.set(true);
            return;
        }
        if (isCallAudioBusy()) {
            // Audio mode may still be transitioning to MODE_NORMAL; allow later retry unless generation changes.
            return;
        }
        try {
            TimedSweepEvaluation timedEval = collectLiveSweepEvaluation(gen);
            if (timedEval == null) return;
            SweepEvaluation eval = timedEval.evaluation();
            switch (eval.decision()) {
                case CLEAN_NO_ZOMBIE, ABORT_NON_SWEEPABLE_DIALER -> settled.set(true);
                case ABORT_CALL_ACTIVE_OR_UNSAFE, DEFER_DIALER_FOREGROUND -> {
                    // Leave settled=false so remaining scheduled checks (2.8s / 4.8s) can re-evaluate cleanly.
                }
                case SWEEP_ZOMBIE_BANNER -> {
                    String pkg = eval.dialerPackage();
                    if (pkg == null || sweepGeneration.get() != gen || isCallAudioBusy()) return;

                    CmdResult prePidRes = runBoundedProcess(
                            java.util.List.of("/system/bin/pidof", pkg),
                            null, 0L, 1_500L, DEFAULT_STDOUT_CAP_BYTES);
                    if (isConfirmedProcessExited(prePidRes)) {
                        settled.set(true);
                        return;
                    }
                    java.util.List<Long> pidsBeforeKill = parsePositivePidList(prePidRes);
                    if (pidsBeforeKill.isEmpty() || sweepGeneration.get() != gen || isCallAudioBusy()) return;

                    // Pure benign Option B step 1: try cached background kill first (never force-stop).
                    runBoundedProcess(
                            java.util.List.of("/system/bin/am", "kill", "--user", "0", pkg),
                            null, 0L, 2_000L, DEFAULT_STDOUT_CAP_BYTES);
                    if (sweepGeneration.get() != gen || isCallAudioBusy()) return;

                    // P1-01 closure: check PID continuity FIRST, then execute the 4-gate + foreground window dump
                    // as the VERY LAST check immediately before am stop-app, bounded by MAX_FINAL_WINDOW_SNAPSHOT_AGE_MS.
                    CmdResult midPidRes = runBoundedProcess(
                            java.util.List.of("/system/bin/pidof", pkg),
                            null, 0L, 1_500L, DEFAULT_STDOUT_CAP_BYTES);
                    if (isConfirmedProcessExited(midPidRes)) {
                        settled.set(true);
                        Log.i("ReceptionistAudio", "benign am kill cleared Super Island zombie banner for " + pkg);
                        return;
                    }
                    java.util.List<Long> pidsAfterKill = parsePositivePidList(midPidRes);
                    if (pidsAfterKill.isEmpty() || !pidsBeforeKill.containsAll(pidsAfterKill)) {
                        // Fail closed if pidof failed or if PID changed (a fresh Dialer instance started).
                        return;
                    }

                    TimedSweepEvaluation timedRecheck = collectLiveSweepEvaluation(gen);
                    if (timedRecheck == null) return;
                    SweepEvaluation recheck = timedRecheck.evaluation();
                    if (recheck.decision() == SweepDecision.CLEAN_NO_ZOMBIE
                            || recheck.decision() == SweepDecision.ABORT_NON_SWEEPABLE_DIALER) {
                        settled.set(true);
                        return;
                    }
                    if (recheck.decision() != SweepDecision.SWEEP_ZOMBIE_BANNER
                            || !pkg.equals(recheck.dialerPackage())) {
                        return;
                    }
                    // Query audio state FIRST, then verify total snapshot age and re-verify generation LAST
                    // immediately prior to spawning am stop-app so any cancellation arriving during audio IPC wins.
                    if (isCallAudioBusy()) return;
                    if (!isFinalRecheckFreshEnough(timedRecheck.windowSnapshotStartNs(), System.nanoTime())) {
                        return;
                    }
                    if (hasActiveSession() || sweepGeneration.get() != gen) return;

                    CmdResult stopRes = runBoundedProcess(
                            java.util.List.of("/system/bin/am", "stop-app", "--user", "0", pkg),
                            null, 0L, 2_500L, DEFAULT_STDOUT_CAP_BYTES);
                    if (!stopRes.timedOut() && stopRes.exitCode() == 0) {
                        // P2-03 closure: confirm the stuck PID actually exited before marking settled=true,
                        // in case ActivityManagerService skipped stopping a temporarily protected process.
                        SystemClock.sleep(100L);
                        CmdResult verifyPidRes = runBoundedProcess(
                                java.util.List.of("/system/bin/pidof", pkg),
                                null, 0L, 1_200L, DEFAULT_STDOUT_CAP_BYTES);
                        if (didTargetPidsExit(verifyPidRes, pidsAfterKill)) {
                            settled.set(true);
                            Log.i("ReceptionistAudio", "benign am stop-app confirmed PID exit for " + pkg);
                        }
                    }
                }
            }
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
        }
    }

    @Override public void destroy() {
        sweepGeneration.incrementAndGet();
        Session old;
        synchronized(this){old=current;current=null;}
        if(old!=null)old.close();
        System.exit(0);
    }

    static final class UplinkRoute {
        static final int UNROUTED=-1;
        private long deadline=-1;
        private boolean confirmed;
        boolean canWrite(int type,long now){
            if(type==UNROUTED && !confirmed && deadline<0)deadline=now+400;
            if(deadline>=0 && now>=deadline)throw new IllegalStateException("电话上行路由确认超时");
            if(type==AudioDeviceInfo.TYPE_TELEPHONY){confirmed=true;deadline=-1;return true;}
            if(type==UNROUTED && !confirmed)return false;
            throw new IllegalStateException("上行实际路由不是电话");
        }
    }
    private static final class Session {
        final String id;
        final Pair streams;
        final ParcelFileDescriptor.AutoCloseOutputStream pipe;
        final StereoWave wave;
        final ArrayDeque<byte[]> queue = new ArrayDeque<>();
        final Pcm16Framer outputFrames=new Pcm16Framer();
        volatile boolean running = true;
        int offset;
        long totalFrames;
        Thread reader, writer;
        private UplinkRoute route=new UplinkRoute();
        private final AudioRouting.OnRoutingChangedListener routeChanged=router->checkRouteChange();
        Session(String id,Pair pair,ParcelFileDescriptor end,ParcelFileDescriptor file) throws IOException {
            this.id=id; streams=pair; pipe=new ParcelFileDescriptor.AutoCloseOutputStream(end);
            wave=file==null?null:new StereoWave(file,RATE);
        }
        void begin() {
            streams.output.addOnRoutingChangedListener(routeChanged,new android.os.Handler(android.os.Looper.getMainLooper()));
            streams.input.startRecording(); streams.output.play();
            if(streams.input.getRecordingState()!=AudioRecord.RECORDSTATE_RECORDING)throw new IllegalStateException("下行录音未启动");
            Log.i("ReceptionistAudio","call streams started recordSession="+streams.input.getAudioSessionId()
                    +" trackSession="+streams.output.getAudioSessionId());
            reader = new Thread(this::capture,"call-downlink");
            writer = new Thread(this::playback,"call-uplink");
            reader.start(); writer.start();
        }
        void capture() {
            byte[] data=new byte[1920];
            try {
                while(running) {
                    int n=streams.input.read(data,0,data.length);
                    if(n<=0) break;
                    if(wave!=null)wave.captured(data,n);
                    pipe.write(data,0,n);
                }
            } catch(IOException | IllegalStateException e) { /* Pipe closure ends this call's capture. */ }
            finally { stopWorkers(); }
        }
        synchronized void enqueue(byte[] pcm) {
            if(!running)throw new IllegalStateException("通话音频中断");
            byte[] samples=outputFrames.complete(pcm);
            if(samples.length==0)return;
            queue.add(samples);totalFrames+=samples.length/2;notifyAll();
        }
        synchronized int pending() {
            return (int)Math.max(0,(totalFrames-Integer.toUnsignedLong(streams.output.getPlaybackHeadPosition()))*1000/RATE);
        }
        synchronized void clear() {
            outputFrames.discardQueuedSample();queue.clear();offset=0;
            if(running){streams.output.pause();streams.output.flush();route=new UplinkRoute();streams.output.play();}
            totalFrames=Integer.toUnsignedLong(streams.output.getPlaybackHeadPosition());
            if(wave!=null)wave.clearVoice();
        }
        private int routeType(){
            AudioDeviceInfo device=streams.output.getRoutedDevice();
            return device==null?UplinkRoute.UNROUTED:device.getType();
        }
        private synchronized void checkRouteChange(){
            if(!running || !route.confirmed)return;
            try{route.canWrite(routeType(),SystemClock.elapsedRealtime());}
            catch(IllegalStateException failure){abortOutput(failure);}
        }
        private synchronized void abortOutput(IllegalStateException failure){
            if(!running)return;
            Log.w("ReceptionistAudio","call uplink stopped",failure);
            try{streams.output.pause();streams.output.flush();}
            finally{stopWorkers();}
        }
        void playback() {
            boolean reported=false;
            byte[] silence=new byte[RATE/100*2];
            try {
                while(running) {
                    int n;
                    synchronized(this) {
                        while(running && queue.isEmpty())wait();
                        if(!running)return;
                        int type=routeType();
                        if(!route.canWrite(type,SystemClock.elapsedRealtime())){
                            int padded=streams.output.write(silence,0,silence.length,AudioTrack.WRITE_NON_BLOCKING);
                            if(padded<0)throw new IllegalStateException("电话上行静音探测失败（"+padded+"）");
                            totalFrames+=padded/2;
                            wait(10);
                            continue;
                        }
                        byte[] packet=queue.element();
                        n=streams.output.write(packet,offset,Math.min(1920,packet.length-offset),AudioTrack.WRITE_NON_BLOCKING);
                        if(n<0)break;
                        if(!reported && n>0){
                            Log.i("ReceptionistAudio","call uplink accepted PCM route="+type);
                            reported=true;
                        }
                        if(wave!=null)wave.played(packet,offset,n);
                        offset+=n;
                        if(offset==packet.length){queue.remove();offset=0;}
                    }
                    if(n==0)SystemClock.sleep(8);
                }
            } catch(IllegalStateException failure){abortOutput(failure);}
            catch(InterruptedException e){Thread.currentThread().interrupt();}
            finally { stopWorkers(); }
        }
        void stopWorkers() {
            synchronized(this){running=false;notifyAll();}
            try{pipe.close();}catch(IOException ignored){}
        }
        void close() {
            stopWorkers();
            streams.output.removeOnRoutingChangedListener(routeChanged);
            try{streams.input.stop();}catch(IllegalStateException ignored){}
            if(writer!=null)writer.interrupt();
            try{
                if(reader!=null)reader.join(400);
                if(writer!=null)writer.join(400);
            }catch(InterruptedException e){Thread.currentThread().interrupt();}
            streams.input.release();streams.output.release();
            if(wave!=null)try{wave.close();}catch(IOException ignored){}
        }
    }
}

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
    private static long installLockSeq;
    private static long installLockOwner;
    private static long installLockUntilNs;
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
                     boolean stdinOverflow, boolean stdinFailed, String output) {}

    static CmdResult runBoundedProcess(java.util.List<String> command, InputStream stdinData,
                                       long maxStdinBytes, long timeoutMs) throws IOException, InterruptedException {
        long boundedTimeoutMs = Math.max(50L, timeoutMs);
        long deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(boundedTimeoutMs);
        Process proc = new ProcessBuilder(command).redirectErrorStream(true).start();
        ByteArrayOutputStream kept = new ByteArrayOutputStream();
        Thread drainer = new Thread(() -> {
            byte[] buf = new byte[1024];
            int n;
            try (InputStream out = proc.getInputStream()) {
                while ((n = out.read(buf)) != -1) {
                    synchronized (kept) {
                        int room = 4096 - kept.size();
                        if (room > 0) kept.write(buf, 0, Math.min(n, room));
                    }
                }
            } catch (IOException ignored) {}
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
                long remMs2 = Math.max(20L, TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime()));
                drainer.join(Math.min(150L, remMs2));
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

        String text;
        synchronized (kept) {
            text = kept.toString(java.nio.charset.StandardCharsets.UTF_8).trim();
        }
        int code = exited ? proc.exitValue() : -1;
        return new CmdResult(!exited, code, copiedBytes.get(), overflowFlag.get(), writeFailedFlag.get(), text);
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
    @Override public void destroy() {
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

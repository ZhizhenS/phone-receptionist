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
        boolean inCallOrRing = current != null || mode == AudioManager.MODE_RINGTONE
                || mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION;
        String cap = inCallOrRing ? "响铃或通话中，已跳过硬件流开闭探测" : capability();
        return "机型：" + android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL
                + "\n系统：Android " + android.os.Build.VERSION.RELEASE + " (SDK " + android.os.Build.VERSION.SDK_INT + ")"
                + "\n芯片平台：" + soc
                + "\n上行设备：" + route
                + "\n通道探测：" + cap;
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

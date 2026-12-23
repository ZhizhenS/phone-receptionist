package local.jiexian.phone;

import android.content.Context;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.os.SystemClock;
import java.io.*;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

final class CallLine implements AutoCloseable {
    interface Input {void audio(byte[] frame,int n);void lost(String reason);}
    private final ILineAudio helper;
    private final String id;
    private final Input input;
    private final boolean echo;
    private volatile boolean open;
    private ParcelFileDescriptor.AutoCloseInputStream stream;
    private static final long MAX_QUEUED_PCM_BYTES=24000L*2*30; // 30s hard cap
    private ExecutorService playbackWorker;
    private final AtomicInteger generation=new AtomicInteger();
    private final AtomicLong queuedPcmBytes=new AtomicLong();
    private volatile boolean verifiedZeroSinceWrite=true;
    private volatile boolean verifyProbeInFlight=false;
    private long deliveredSamples;
    private long remoteAnchorMs;
    LongSupplier clock=SystemClock::elapsedRealtime;

    CallLine(ILineAudio helper,String id,Input input,boolean echo){this.helper=helper;this.id=id;this.input=input;this.echo=echo;}
    void start(Context context,boolean record)throws IOException,RemoteException {
        File target=Records.audio(context,id);
        try(ParcelFileDescriptor fd=record?ParcelFileDescriptor.open(target,ParcelFileDescriptor.MODE_CREATE|
                ParcelFileDescriptor.MODE_TRUNCATE|ParcelFileDescriptor.MODE_READ_WRITE):null) {
            ParcelFileDescriptor capture=helper.start(id,fd);
            stream=new ParcelFileDescriptor.AutoCloseInputStream(capture);
            playbackWorker=new ThreadPoolExecutor(1,1,0L,TimeUnit.MILLISECONDS,
                    new LinkedBlockingQueue<>(512),r->new Thread(r,"call-play-ipc"));
            open=true;
        }catch(IOException | RemoteException | RuntimeException e){if(record)target.delete();throw e;}
        new Thread(this::read,"caller-pcm").start();
    }
    private void read() {
        byte[] buffer=new byte[1920];
        ByteArrayOutputStream spoken=echo?new ByteArrayOutputStream():null;
        int quietSamples=0, skipSamples=0;
        try {
            if(echo){
                byte[] cue=new byte[9600];
                for(int i=0;i<cue.length/2;i++){
                    short value=(short)(4400*Math.sin(2*Math.PI*660*i/24000));
                    cue[i*2]=(byte)value;cue[i*2+1]=(byte)(value>>8);
                }
                play(cue);skipSamples=7200;
            }
            while(open){
                int n=stream.read(buffer);
                if(n<=0)break;
                if(!echo){input.audio(buffer,n);continue;}
                if(skipSamples>0){skipSamples-=n/2;continue;}
                long absolute=0;
                for(int i=0;i+1<n;i+=2)absolute+=Math.abs((short)((buffer[i]&255)|(buffer[i+1]<<8)));
                boolean voiced=absolute/Math.max(1,n/2)>135;
                if(voiced || spoken.size()>0)spoken.write(buffer,0,n);
                quietSamples=voiced?0:quietSamples+n/2;
                if(spoken.size()>0 && (quietSamples>7000 || spoken.size()>=144000)){
                    byte[] phrase=spoken.toByteArray();play(phrase);skipSamples=phrase.length/2+3600;
                    quietSamples=0;spoken.reset();
                }
            }
            if(open)input.lost("电话音频通道已关闭");
        }catch(IOException | RemoteException | RuntimeException e){if(open)input.lost("电话音频中断 · "+e.getClass().getSimpleName());}
    }
    private void sendPcm(byte[] pcm)throws RemoteException {
        if(!open)return;
        if(pcm.length<=32000){helper.play(id,pcm);return;}
        for(int from=0;from<pcm.length && open;from+=32000)
            helper.play(id,Arrays.copyOfRange(pcm,from,Math.min(from+32000,pcm.length)));
    }
    private synchronized void recordDelivered(int bytes,int remotePendingMs){
        long now=clock.getAsLong();
        if(remotePendingMs>=0){
            remoteAnchorMs=now+remotePendingMs;
            deliveredSamples=0;
            verifiedZeroSinceWrite=(remotePendingMs==0 && queuedPcmBytes.get()==0);
        }else{
            if(remoteAnchorMs<=now){remoteAnchorMs=now;deliveredSamples=0;}
            deliveredSamples+=bytes/2L;
            verifiedZeroSinceWrite=false;
        }
    }
    synchronized int localPendingMs(){
        long now=clock.getAsLong();
        long queuedMs=(queuedPcmBytes.get()*1000L)/48000L;
        long remoteBase=Math.max(0L,remoteAnchorMs-now);
        long sampleExtra=(deliveredSamples*1000L)/24000L;
        long total=queuedMs+remoteBase+sampleExtra;
        return total>0?(int)Math.min(Integer.MAX_VALUE,total):0;
    }
    private synchronized int resetDurationMs(){
        int rem=localPendingMs();
        queuedPcmBytes.set(0);
        remoteAnchorMs=0;
        deliveredSamples=0;
        verifiedZeroSinceWrite=true;
        verifyProbeInFlight=false;
        return rem;
    }
    void play(byte[] pcm)throws RemoteException {
        if(!open || pcm.length==0)return;
        ExecutorService worker=playbackWorker;
        if(worker==null){
            sendPcm(pcm);
            return;
        }
        if(queuedPcmBytes.get()+pcm.length>MAX_QUEUED_PCM_BYTES){
            if(open && input!=null)input.lost("电话音频缓冲溢出");
            return;
        }
        final int gen=generation.get();
        final byte[] copy=pcm.clone();
        verifiedZeroSinceWrite=false;
        queuedPcmBytes.addAndGet(copy.length);
        try{
            worker.execute(()->{
                try{
                    if(!open || gen!=generation.get())return;
                    sendPcm(copy);
                    int remoteMs=-1;
                    try{remoteMs=helper.pendingMs(id);}catch(Exception ignored){}
                    if(open && gen==generation.get())recordDelivered(copy.length,remoteMs);
                }catch(RemoteException | RuntimeException e){
                    if(open && input!=null)input.lost("电话音频中断");
                }finally{
                    if(gen==generation.get())queuedPcmBytes.addAndGet(-copy.length);
                }
            });
        }catch(RuntimeException rejected){
            queuedPcmBytes.addAndGet(-copy.length);
            if(open && input!=null)input.lost("电话音频中断");
        }
    }
    int pending()throws RemoteException{
        if(!open)return 0;
        ExecutorService worker=playbackWorker;
        if(worker==null)return helper.pendingMs(id);
        int est=localPendingMs();
        if(est>0 || verifiedZeroSinceWrite)return est;
        scheduleRemoteZeroVerify(worker,generation.get());
        return 80; // Hold drain until worker confirms remote AudioTrack queue is truly drained to 0ms.
    }
    private void scheduleRemoteZeroVerify(ExecutorService worker,int gen){
        if(verifyProbeInFlight)return;
        verifyProbeInFlight=true;
        try{
            worker.execute(()->{
                try{
                    if(!open || gen!=generation.get())return;
                    if(queuedPcmBytes.get()>0)return;
                    int rem=0;
                    try{rem=Math.max(0,helper.pendingMs(id));}
                    catch(RemoteException | RuntimeException e){
                        verifiedZeroSinceWrite=true;
                        if(open && input!=null)input.lost("电话音频中断");
                        return;
                    }
                    if(open && gen==generation.get())recordDelivered(0,rem);
                }finally{
                    verifyProbeInFlight=false;
                }
            });
        }catch(RuntimeException rejected){
            verifyProbeInFlight=false;
            verifiedZeroSinceWrite=true;
        }
    }
    int interrupt()throws RemoteException {
        if(!open)return 0;
        generation.incrementAndGet();
        ExecutorService worker=playbackWorker;
        if(worker==null){
            int n=pending();helper.clear(id);return n;
        }
        int n=resetDurationMs();
        try{
            worker.execute(()->{
                if(!open)return;
                try{helper.clear(id);}
                catch(RemoteException | RuntimeException e){
                    if(open && input!=null)input.lost("电话音频中断");
                }
            });
        }catch(RuntimeException ignored){}
        return n;
    }
    @Override public void close(){
        if(!open)return;open=false;
        generation.incrementAndGet();
        resetDurationMs();
        ExecutorService worker=playbackWorker;
        playbackWorker=null;
        if(worker!=null)worker.shutdownNow();
        if(stream!=null)try{stream.close();}catch(IOException ignored){}
        try{helper.stop(id);}catch(RemoteException | RuntimeException ignored){}
    }
}

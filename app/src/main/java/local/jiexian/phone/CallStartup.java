package local.jiexian.phone;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/** One ringing call and caller identity. All transitions run on the Telecom main thread. */
final class CallStartup {
    final VoiceEngine engine;
    private VoiceEngine.CallSettings settings;
    private boolean opened, ready, manual, answered, greeted, closed;
    private BooleanSupplier answer;
    private Runnable greet;
    private record Frame(byte[] pcm,String command){}
    private final ArrayDeque<Frame> earlyAudio=new ArrayDeque<>();
    private static final int MAX_OUTPUT_BYTES=240_000;
    private final byte[] onset=new byte[960]; // 20 ms of PCM16 at 24 kHz
    private final Pcm16Framer outputFrames=new Pcm16Framer();
    private int onsetBytes,bufferedBytes;
    private String onsetCommand;
    private boolean heardOutput;

    private CallStartup(VoiceEngine.CallSettings settings,Function<CallStartup,VoiceEngine> create){
        this.settings=settings;
        engine=create.apply(this);
    }
    static CallStartup prepare(CallStartup warming,VoiceEngine.CallSettings settings,Function<CallStartup,VoiceEngine> create){
        if(warming!=null){
            if(!warming.closed && (warming.settings.equals(settings) || warming.refinePendingCaller(settings)))return warming;
            warming.close();
        }
        return new CallStartup(settings,create);
    }
    private boolean refinePendingCaller(VoiceEngine.CallSettings next){
        if(next==null || !"尚未确定".equals(settings.callerContext()))return false;
        boolean sameConfig=Objects.equals(settings.selection(),next.selection())
                && Objects.equals(settings.encryptedKey(),next.encryptedKey())
                && Objects.equals(settings.rules(),next.rules())
                && Objects.equals(settings.greeting(),next.greeting())
                && Objects.equals(settings.baseUrl(),next.baseUrl())
                && Objects.equals(settings.appId(),next.appId())
                && Objects.equals(settings.resourceId(),next.resourceId())
                && Objects.equals(settings.speechEagerness(),next.speechEagerness())
                && settings.includeInputAudio()==next.includeInputAudio();
        if(!sameConfig)return false;
        this.settings=next;
        engine.updateCallerContext(next.callerContext());
        if(engine instanceof SocketVoiceEngine sock)sock.callSettings=next;
        return true;
    }
    void open(){
        if(!opened && !closed){
            opened=true;
            engine.open(4000);
        }
    }
    void ready(){ready=true;advance();}
    void promote(boolean manual,BooleanSupplier answer,Runnable greet){
        this.manual=manual;
        this.answer=answer;
        this.greet=greet;
        open();
        advance();
    }
    private void advance(){
        if(closed || answer==null || (!ready && !manual))return;
        if(!answered)answered=answer.getAsBoolean();
        if(!closed && answered && ready && !greeted){
            greeted=true;
            greet.run();
        }
    }
    boolean greeted(){return greeted && !closed;}
    void output(byte[] packet,String command,BiConsumer<byte[],String> livePlayback){
        byte[] pcm=outputFrames.complete(packet);
        if(pcm.length==0)return;
        if(livePlayback!=null){
            livePlayback.accept(pcm,command);
            return;
        }
        if(onsetBytes>0 && !Objects.equals(onsetCommand,command))checkOnset();
        int offset=0;
        while(!heardOutput && offset<pcm.length){
            onsetCommand=command;
            int n=Math.min(onset.length-onsetBytes,pcm.length-offset);
            System.arraycopy(pcm,offset,onset,onsetBytes,n);
            onsetBytes+=n;
            offset+=n;
            if(onsetBytes==onset.length)checkOnset();
        }
        append(pcm,offset,pcm.length-offset,command);
    }
    private void checkOnset(){
        int samples=onsetBytes/2,energy=0;
        for(int i=0;i<samples*2;i+=2)energy+=Math.abs((short)((onset[i]&255)|(onset[i+1]<<8)));
        if(energy>135*samples){
            heardOutput=true;
            append(onset,0,onsetBytes,onsetCommand);
        }
        onsetBytes=0;
    }
    private void append(byte[] pcm,int offset,int length,String command){
        int keep=Math.min(length,MAX_OUTPUT_BYTES-bufferedBytes);
        if(keep==0)return;
        byte[] kept=pcm!=onset && offset==0 && keep==pcm.length?pcm:Arrays.copyOfRange(pcm,offset,offset+keep);
        earlyAudio.addLast(new Frame(kept,command));
        bufferedBytes+=keep;
    }
    void flush(BiConsumer<byte[],String> play){
        if(onsetBytes>0)checkOnset();
        while(!earlyAudio.isEmpty()){
            Frame frame=earlyAudio.removeFirst();
            bufferedBytes-=frame.pcm.length;
            play.accept(frame.pcm,frame.command);
        }
    }
    void newOutputStream(){
        outputFrames.newStream();
        if(onsetBytes>0)checkOnset();
    }
    int clearAudio(){
        int pendingMs=bufferedBytes/48;
        outputFrames.discardQueuedSample();
        earlyAudio.clear();
        bufferedBytes=onsetBytes=0;
        heardOutput=false;
        return pendingMs;
    }
    void failed(Runnable report){
        if(closed)return;
        close();
        if(answer!=null)report.run();
    }
    void close(){
        if(closed)return;
        closed=true;
        clearAudio();
        engine.close();
    }
}

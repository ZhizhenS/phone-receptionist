package local.jiexian.phone;

/** Serializes capture, handshake replay and shutdown for one call. */
final class CallerAudio {
    private static final int CAPACITY=144_000;
    private final SilenceMonitor silence;
    private final VoiceEngine engine;
    private byte[] ring;
    private int write,size;
    private boolean oddEnd,live,stopped;

    CallerAudio(SilenceMonitor silence,VoiceEngine engine){
        this.silence=silence;
        this.engine=engine;
    }
    synchronized void capture(long now,byte[] pcm,int count){
        if(stopped)return;
        silence.callerAudio(now,pcm,count);
        if(live){
            engine.input(pcm,count,true);
            return;
        }
        if(ring==null)ring=new byte[CAPACITY];
        int keep=Math.min(CAPACITY,count);
        int first=Math.min(keep,CAPACITY-write);
        System.arraycopy(pcm,count-keep,ring,write,first);
        System.arraycopy(pcm,count-keep+first,ring,0,keep-first);
        write=(write+keep)%CAPACITY;
        size=Math.min(CAPACITY,size+keep);
        oddEnd^=(count&1)!=0;
    }
    synchronized void connect(){
        if(stopped || live)return;
        int start=(write-size+CAPACITY)%CAPACITY;
        // If eviction split a PCM16 sample, begin replay on the next sample.
        if(size==CAPACITY && oddEnd){start=(start+1)%CAPACITY;size--;}
        byte[] packet=new byte[Math.min(size,1920)];
        while(size>0){
            int count=Math.min(size,packet.length);
            int first=Math.min(count,CAPACITY-start);
            System.arraycopy(ring,start,packet,0,first);
            System.arraycopy(ring,0,packet,first,count-first);
            engine.input(packet,count,false);
            start=(start+count)%CAPACITY;
            size-=count;
        }
        ring=null;
        live=true;
    }
    synchronized void stop(){
        stopped=true;
        ring=null;
        size=0;
    }
}

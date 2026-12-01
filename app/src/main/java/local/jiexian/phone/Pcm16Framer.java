package local.jiexian.phone;

/** Retains PCM16LE sample phase across packet boundaries and playback interrupts. */
final class Pcm16Framer {
    private int lowByte=-1;
    private boolean dropNextHighByte;

    byte[] complete(byte[] packet){
        if(packet.length==0)return packet;
        int offset=dropNextHighByte?1:0;
        dropNextHighByte=false;
        if(offset==0 && lowByte<0 && (packet.length&1)==0)return packet;
        int prefix=lowByte<0?0:1;
        int available=prefix+packet.length-offset;
        byte[] samples=new byte[available & ~1];
        if(prefix!=0)samples[0]=(byte)lowByte;
        System.arraycopy(packet,offset,samples,prefix,samples.length-prefix);
        lowByte=(available&1)==0?-1:packet[packet.length-1]&255;
        return samples;
    }
    void discardQueuedSample(){
        if(lowByte>=0)dropNextHighByte=true;
        lowByte=-1;
    }
    void newStream(){
        lowByte=-1;
        dropNextHighByte=false;
    }
}

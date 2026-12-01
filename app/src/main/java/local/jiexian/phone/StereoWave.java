package local.jiexian.phone;

import android.os.ParcelFileDescriptor;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.util.ArrayDeque;

/** The left channel follows the caller's capture clock. The right channel contains audio accepted for playback. */
final class StereoWave implements AutoCloseable {
    private final ParcelFileDescriptor.AutoCloseOutputStream out;
    private final FileChannel file;
    private final ArrayDeque<byte[]> spoken = new ArrayDeque<>();
    private int position;
    private long bytes;
    private final int rate;
    private boolean closed;
    StereoWave(ParcelFileDescriptor fd, int rate) throws IOException {
        this.rate=rate; out=new ParcelFileDescriptor.AutoCloseOutputStream(fd); file=out.getChannel();
        header(0);
    }
    synchronized void played(byte[] b,int offset,int n) {
        if (!closed && n>0) spoken.add(java.util.Arrays.copyOfRange(b,offset,offset+n));
    }
    synchronized void clearVoice(){ spoken.clear();position=0; }
    synchronized void captured(byte[] in,int n) throws IOException {
        if(closed)return;
        byte[] mix=new byte[n*2];
        for(int i=0,j=0;i+1<n;i+=2,j+=4){
            mix[j]=in[i];mix[j+1]=in[i+1];
            byte[] voice=spoken.peek();
            if(voice!=null){mix[j+2]=voice[position++];mix[j+3]=voice[position++];if(position==voice.length){spoken.remove();position=0;}}
        }
        out.write(mix); bytes+=mix.length;
    }
    private void header(int length) throws IOException {
        ByteBuffer h=ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
        h.putInt(0x46464952).putInt(36+length).putInt(0x45564157).putInt(0x20746d66).putInt(16)
         .putShort((short)1).putShort((short)2).putInt(rate).putInt(rate*4).putShort((short)4).putShort((short)16)
         .putInt(0x61746164).putInt(length).flip();
        file.position(0); while(h.hasRemaining()) file.write(h);
    }
    @Override public synchronized void close() throws IOException {
        if(closed)return;closed=true;
        try{header((int)bytes);}finally{out.close();spoken.clear();}
    }
}

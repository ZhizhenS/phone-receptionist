package local.jiexian.phone;

import java.io.ByteArrayOutputStream;
import java.nio.*;
import org.junit.Test;
import static org.junit.Assert.*;

public class PcmResamplerTest {
    private static byte[] pcm(int... samples){
        ByteBuffer b=ByteBuffer.allocate(samples.length*2).order(ByteOrder.LITTLE_ENDIAN);
        for(int s:samples)b.putShort((short)s);return b.array();
    }
    @Test public void oneSecondOfSilenceGives16000Samples(){
        assertArrayEquals(new byte[32000],new PcmResampler(24000,16000).convert(new byte[48000],48000));
    }
    @Test public void downsamplingInterpolatesBothSlopes(){
        byte[] input=pcm(-1200,0,1200,2400,1200,0);
        assertArrayEquals(pcm(-1200,600,2400,600),new PcmResampler(24000,16000).convert(input,input.length));
    }
    @Test public void splitBytesAndEmptyChunksKeepClockAndSampleOrder(){
        byte[] input=pcm(-32768,250,32767,0,-1200,20,400,800);
        PcmResampler streaming=new PcmResampler(16000,24000);
        ByteArrayOutputStream out=new ByteArrayOutputStream();
        assertEquals(0,streaming.convert(input,0).length);
        for(byte b:input)out.writeBytes(streaming.convert(new byte[]{b},1));
        assertArrayEquals(new PcmResampler(16000,24000).convert(input,input.length),out.toByteArray());
    }
    @Test public void unreadBufferTailIsIgnored(){
        assertArrayEquals(pcm(1200),new PcmResampler(24000,16000).convert(pcm(1200,3000),2));
    }
}

package local.jiexian.phone;

import java.util.Arrays;

/** Streaming linear interpolation. Sample positions use integer ticks to avoid clock drift. */
final class PcmResampler {
    private final int inputRate,outputRate;
    private long nextTick,sampleTick;
    private int previous,lowByte=-1;
    PcmResampler(int inputRate,int outputRate){
        if(inputRate<=0 || outputRate<=0)throw new IllegalArgumentException("Invalid sample rate");
        this.inputRate=inputRate;this.outputRate=outputRate;
    }
    byte[] convert(byte[] pcm,int count){
        if(count<0 || count>pcm.length)throw new IllegalArgumentException("Invalid PCM length");
        int capacity=(int)(((count/2L+2)*outputRate+inputRate-1)/inputRate);
        byte[] output=new byte[2*capacity];int written=0;
        for(int i=0;i<count;i++){
            if(lowByte<0){lowByte=pcm[i]&255;continue;}
            int sample=(short)(lowByte|(pcm[i]<<8));lowByte=-1;
            while(nextTick<=sampleTick){
                long distance=sampleTick-nextTick;
                int value=(int)(((outputRate-distance)*sample+distance*previous)/outputRate);
                output[written++]=(byte)value;output[written++]=(byte)(value>>8);
                nextTick+=inputRate;
            }
            previous=sample;sampleTick+=outputRate;
        }
        return Arrays.copyOf(output,written);
    }
}

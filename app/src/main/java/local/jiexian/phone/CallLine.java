package local.jiexian.phone;

import android.content.Context;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import java.io.*;
import java.util.Arrays;

final class CallLine implements AutoCloseable {
    interface Input {void audio(byte[] frame,int n);void lost(String reason);}
    private final ILineAudio helper;
    private final String id;
    private final Input input;
    private final boolean echo;
    private volatile boolean open;
    private ParcelFileDescriptor.AutoCloseInputStream stream;
    CallLine(ILineAudio helper,String id,Input input,boolean echo){this.helper=helper;this.id=id;this.input=input;this.echo=echo;}
    void start(Context context,boolean record)throws IOException,RemoteException {
        File target=Records.audio(context,id);
        try(ParcelFileDescriptor fd=record?ParcelFileDescriptor.open(target,ParcelFileDescriptor.MODE_CREATE|
                ParcelFileDescriptor.MODE_TRUNCATE|ParcelFileDescriptor.MODE_READ_WRITE):null) {
            ParcelFileDescriptor capture=helper.start(id,fd);
            stream=new ParcelFileDescriptor.AutoCloseInputStream(capture);open=true;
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
    void play(byte[] pcm)throws RemoteException {
        if(!open)return;
        if(pcm.length<=32000){helper.play(id,pcm);return;}
        for(int from=0;from<pcm.length && open;from+=32000)
            helper.play(id,Arrays.copyOfRange(pcm,from,Math.min(from+32000,pcm.length)));
    }
    int pending()throws RemoteException{return open?helper.pendingMs(id):0;}
    int interrupt()throws RemoteException {if(!open)return 0;int n=pending();helper.clear(id);return n;}
    @Override public void close(){
        if(!open)return;open=false;
        if(stream!=null)try{stream.close();}catch(IOException ignored){}
        try{helper.stop(id);}catch(RemoteException | RuntimeException ignored){}
    }
}

package local.jiexian.phone;

import java.util.function.IntFunction;
import java.util.function.IntSupplier;

/** One instance per answered AI call. Times are monotonic milliseconds. */
final class SilenceMonitor {
    static final String END_REASON="无人应答，已自动挂断";
    private static final int PROMPT_SILENCE_MS=4200,HANGUP_SILENCE_MS=2500;
    private final CallerVoice caller=new CallerVoice();
    private final VoiceFrames agent=VoiceFrames.output();
    private long callerActiveAt,agentActiveUntil,generationUntil,typingUntil;
    private int unansweredPrompts,delivered,queued;
    private String pendingId,agentSource,lastCountedId;
    private long deadline,retryAfter;
    private boolean accepted;
    private boolean answeredWhilePending,lastCountedUnanswered;
    private boolean heardCaller;

    static final class VoiceFrames {
        static VoiceFrames output(){return new VoiceFrames(480,135,1);}
        final int samples,threshold,required;
        int low=-1,count,energy,consecutive;
        long lowByte,windowFirstActiveByte;
        VoiceFrames(int samples,int threshold,int required){
            this.samples=samples;this.threshold=threshold;this.required=required;
        }
        boolean feed(byte[] pcm,int length){
            return firstVoicedByte(pcm,length,0)>=0;
        }
        // The low byte and even the first active sample can belong to the preceding packet.
        long firstVoicedByte(byte[] pcm,int length,long startByte){
            long first=-1;
            for(int i=0;i<length;i++){
                if(low<0){low=pcm[i]&255;lowByte=startByte+i;continue;}
                int amplitude=Math.abs((short)(low|(pcm[i]<<8)));low=-1;
                if(count==0)windowFirstActiveByte=-1;
                if(amplitude>threshold && windowFirstActiveByte<0)windowFirstActiveByte=lowByte;
                energy+=amplitude;
                if(++count==samples){
                    consecutive=energy>threshold*samples?Math.min(required,consecutive+1):0;
                    if(first<0 && consecutive==required)first=windowFirstActiveByte;
                    count=energy=0;
                }
            }
            return first;
        }
    }
    void start(long now){agentActiveUntil=now;}
    static final class CallerVoice {
        private final VoiceFrames frames=new VoiceFrames(960,165,3);
        private long lastPacket;
        void reset(){frames.low=-1;frames.consecutive=frames.count=frames.energy=0;}
        boolean feed(long now,byte[] pcm,int length){
            if(now-lastPacket>120)reset();
            lastPacket=now;
            return frames.feed(pcm,length);
        }
    }
    synchronized void callerAudio(long now,byte[] pcm,int length){
        if(caller.feed(now,pcm,length))callerSpoke(now);
    }
    synchronized void callerSpoke(long now){
        callerActiveAt=now;unansweredPrompts=0;lastCountedUnanswered=false;heardCaller=true;answeredWhilePending=pendingId!=null;
    }
    synchronized boolean heardCaller(){return heardCaller;}
    void agentAudio(long now,byte[] pcm,IntSupplier pending,String source){
        if(!java.util.Objects.equals(source,agentSource)){
            agentSource=source;resetAgentFrame();
        }
        if(agent.feed(pcm,pcm.length)){
            generationUntil=0;
            agentActiveUntil=Math.max(agentActiveUntil,now+pending.getAsInt()+150);
            heardPrompt(now,source);
        }
    }
    void agentWords(long now,int pending,String source){
        agentActiveUntil=Math.max(agentActiveUntil,now+pending+300);
    }
    private void resetAgentFrame(){agent.low=-1;agent.count=agent.energy=agent.consecutive=0;}
    private synchronized void heardPrompt(long now,String source){
        expire(now);
        if(pendingId==null || !accepted || (source!=null && !source.equals(pendingId)))return;
        lastCountedId=pendingId;
        delivered++;
        lastCountedUnanswered=!answeredWhilePending;
        if(lastCountedUnanswered)unansweredPrompts++;
        pendingId=null;
    }
    void generating(long now){generationUntil=now+2600;}
    void editing(long now){typingUntil=now+6000;}

    synchronized void receipt(String id,boolean accepted,long now){
        expire(now);
        // Realtime can learn at interruption that the entire queued prompt was discarded.
        if(!accepted && id.equals(lastCountedId) && !id.isEmpty()){
            lastCountedId=null;
            delivered--;
            if(lastCountedUnanswered)unansweredPrompts--;
            lastCountedUnanswered=false;
            retryAfter=now+1500;
            return;
        }
        if(!id.equals(pendingId))return;
        if(!accepted){abandon(now);return;}
        if(!this.accepted){
            this.accepted=true;deadline=now+6500;
            resetAgentFrame();
            generating(now);
        }
    }
    synchronized void abandon(long now){
        if(pendingId!=null){pendingId=null;retryAfter=now+1500;}
    }
    private void expire(long now){
        if(pendingId!=null && now>=deadline)abandon(now);
    }
    // null = not queued, empty = delivered synchronously, otherwise await the matching receipt.
    synchronized boolean shouldHangUp(long now,boolean guidePending,IntFunction<String> prompt){
        expire(now);
        if(pendingId!=null)return false;
        long quietSince=Math.max(Math.max(agentActiveUntil,callerActiveAt),Math.max(generationUntil,typingUntil));
        if(guidePending || now<quietSince)return false;
        if(unansweredPrompts>=2 || (delivered>=3 && unansweredPrompts>0))return now-quietSince>=HANGUP_SILENCE_MS;
        if(queued<3 && now>=retryAfter && now-quietSince>=PROMPT_SILENCE_MS){
            String command=prompt.apply(unansweredPrompts+1);
            if(command!=null){
                queued++;deadline=now+6500;accepted=false;answeredWhilePending=false;
                pendingId=command;
                if(command.isEmpty())receipt(command,true,now);
            }
        }
        return false;
    }
}

package local.jiexian.phone;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntFunction;
import org.junit.Test;
import static org.junit.Assert.*;

public class SilenceMonitorTest {
    private final SilenceMonitor monitor=new SilenceMonitor();
    private final List<Integer> asked=new ArrayList<>();
    private final IntFunction<String> send=n->{asked.add(n);return "";};
    private static byte[] pcm(int samples,int amplitude){
        byte[] data=new byte[samples*2];
        for(int i=0;i<data.length;i+=2){data[i]=(byte)amplitude;data[i+1]=(byte)(amplitude>>8);}
        return data;
    }
    @Test public void playbackTailAndSilentPacketsLeadToTwoChecksThenDisconnect(){
        monitor.start(100);monitor.generating(100);
        monitor.agentWords(2200,1300,null); // 2200 + 1300 queued + 300 tail = 3800
        monitor.agentAudio(3900,pcm(480,500),()->1750,null); // active through 5800
        for(int now=3940;now<10000;now+=40){
            monitor.agentAudio(now,pcm(960,0),()->{throw new AssertionError("silent frame");},null);
            assertFalse(monitor.shouldHangUp(now,false,send));
        }
        assertFalse(monitor.shouldHangUp(9999,false,send));assertTrue(asked.isEmpty());
        assertFalse(monitor.shouldHangUp(10000,false,send));assertEquals(List.of(1),asked);
        monitor.agentAudio(10500,pcm(480,800),()->1650,null); // active through 12300
        assertFalse(monitor.shouldHangUp(16499,false,send));assertEquals(1,asked.size());
        assertFalse(monitor.shouldHangUp(16500,false,send));assertEquals(List.of(1,2),asked);
        monitor.agentAudio(17000,pcm(480,800),()->650,null); // active through 17800
        assertFalse(monitor.shouldHangUp(20299,false,send));
        assertTrue(monitor.shouldHangUp(20300,false,send));
    }
    @Test public void clicksDoNotAnswerButSustainedSpeechAndWordsResetTheSequence(){
        byte[] voice=pcm(960,1000);
        monitor.shouldHangUp(6500,false,send);monitor.agentAudio(6600,pcm(480,800),()->0,null);
        monitor.callerAudio(7000,voice,voice.length);monitor.callerAudio(7040,voice,voice.length);
        assertFalse(monitor.heardCaller());
        monitor.shouldHangUp(15600,false,send);assertEquals(List.of(1,2),asked);monitor.agentAudio(15700,pcm(480,800),()->0,null);
        for(int now=16000;now<=16080;now+=40)monitor.callerAudio(now,voice,voice.length);
        assertTrue(monitor.heardCaller());
        assertFalse(monitor.shouldHangUp(20279,false,send));assertEquals(2,asked.size());
        assertFalse(monitor.shouldHangUp(20280,false,send));assertEquals(List.of(1,2,1),asked);
        monitor.agentAudio(20500,pcm(480,800),()->0,null);monitor.callerSpoke(28000);
        assertFalse(monitor.shouldHangUp(33000,false,send));assertEquals(3,asked.size());
    }
    @Test public void pendingOrEditedGuideDefersPromptAndAnUnsentPromptDoesNotCount(){
        monitor.shouldHangUp(6500,false,n->null);
        monitor.shouldHangUp(6600,false,send);monitor.agentAudio(6700,pcm(480,800),()->0,null);
        monitor.callerSpoke(7000);
        monitor.editing(10000);
        assertFalse(monitor.shouldHangUp(20199,false,send));
        assertFalse(monitor.shouldHangUp(20200,true,send));
        assertFalse(monitor.shouldHangUp(20201,false,send));assertEquals(List.of(1,1),asked);
        monitor.agentAudio(22700,pcm(480,800),()->0,null);
        monitor.shouldHangUp(31601,false,send);monitor.agentAudio(32000,pcm(480,800),()->0,null);
        assertFalse(monitor.shouldHangUp(40000,true,send));
        monitor.editing(40000);assertFalse(monitor.shouldHangUp(48499,false,send));
        assertTrue(monitor.shouldHangUp(48500,false,send));
    }
    @Test public void callerReplyBeforeReceiptDoesNotCountAsUnanswered(){
        monitor.shouldHangUp(6500,false,n->"silence-1");
        monitor.callerSpoke(6800);
        monitor.receipt("silence-1",true,7000);monitor.agentAudio(7200,pcm(480,800),()->0,"silence-1");
        monitor.shouldHangUp(16100,false,send);
        assertEquals(List.of(1),asked);
    }
    @Test public void acknowledgementAndSilentFramesWithoutSpeechTimeOutWithoutConsumingAnAnswer(){
        var attempts=new ArrayList<Integer>();
        for(int i=1;i<=3;i++){
            long now=i*20000L;
            String id="silence-"+i;
            assertFalse(monitor.shouldHangUp(now,false,n->{attempts.add(n);return id;}));
            monitor.receipt(id,true,now+20);
            monitor.agentAudio(now+100,pcm(960,0),()->0,id);
            monitor.agentWords(now+200,0,"ordinary-response");
            assertFalse(monitor.shouldHangUp(now+7000,false,send));
        }
        assertEquals(List.of(1,1,1),attempts);
        assertFalse(monitor.shouldHangUp(100000,false,send));assertTrue(asked.isEmpty());
    }
    @Test public void emptySilenceHangupIsRecordedWithoutNotification(){
        assertFalse(ResultNotice.eligible(true,false,"",SilenceMonitor.END_REASON,false));
        assertTrue(ResultNotice.eligible(true,false,"",SilenceMonitor.END_REASON,true));
        assertTrue(ResultNotice.eligible(true,false,"配送",SilenceMonitor.END_REASON,false));
        assertTrue(ResultNotice.eligible(true,false,"","对方已挂断",false));
    }
}

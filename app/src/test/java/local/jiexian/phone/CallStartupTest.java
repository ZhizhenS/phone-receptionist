package local.jiexian.phone;

import java.util.ArrayList;
import java.util.List;
import org.junit.Test;
import static org.junit.Assert.*;

public class CallStartupTest {
    final List<String> events=new ArrayList<>();
    final VoiceEngine.Selection selection=new VoiceEngine.Selection(Config.OPENAI,"live","marin");
    final VoiceEngine.CallSettings settings=new VoiceEngine.CallSettings(selection,"cipher","规则一","你好","陌生");
    java.io.ByteArrayOutputStream received=new java.io.ByteArrayOutputStream();
    CallStartup session(){return prepare(null,settings);}
    CallStartup prepare(CallStartup old,VoiceEngine.CallSettings next){
        return CallStartup.prepare(old,next,session->new VoiceEngine(){
            public void open(int ms,String key){events.add("open "+ms);}
            public void greet(){events.add("greet");}
            public void close(){events.add("close");}
            public void speak(String text){fail();}
            public boolean guide(String text){throw new AssertionError();}
            public void input(byte[] pcm,int n){received.write(pcm,0,n);}
        });
    }
    void promote(CallStartup s,boolean manual){
        s.promote(manual,()->{events.add("answer");return true;},s.engine::greet);
    }
    @Test public void readyWarmSessionAnswersAndGreetsInlineOnlyOnTakeover(){
        var s=session();s.open();s.ready();
        assertEquals(List.of("open 4000"),events);
        promote(s,true);s.ready();
        assertEquals(List.of("open 4000","answer","greet"),events);
    }
    @Test public void onlyManualPickupCanAnswerBeforeHandshake(){
        for(boolean manual:new boolean[]{true,false}){
            events.clear();
            var s=session();s.open();promote(s,manual);
            assertEquals(manual?List.of("open 4000","answer"):List.of("open 4000"),events);
            s.ready();
            assertEquals(List.of("open 4000","answer","greet"),events);
        }
    }
    @Test public void ownerPickupOrRemoteHangupDisposesUnusedWarmSession(){
        var s=session();s.open();s.close();
        s.ready();s.failed(()->fail("late warning"));
        assertEquals(List.of("open 4000","close"),events);
    }
    @Test public void warmFailureIsSilentAndManualRequestOpensFreshSession(){
        var old=session();old.open();old.failed(()->fail("ringing warning"));
        var replacement=session();promote(replacement,true);
        old.ready();replacement.ready();
        assertEquals(List.of("open 4000","close","open 4000","answer","greet"),events);
    }
    @Test public void warmReuseRequiresMatchingRulesGreetingCallerAndEngineConfiguration(){
        var old=session();old.open();old.ready();
        assertSame(old,prepare(old,settings));
        var newRules=new VoiceEngine.CallSettings(selection,"cipher","规则二","你好","陌生");
        var next=prepare(old,newRules);
        assertNotSame(old,next);
        promote(next,false);next.ready();
        assertEquals(List.of("open 4000","close","open 4000","answer","greet"),events);
        for(var changed:List.of(new VoiceEngine.CallSettings(selection,"cipher","规则二","请讲","陌生"),
                new VoiceEngine.CallSettings(selection,"cipher","规则二","你好","熟人"),
                new VoiceEngine.CallSettings(selection,"new cipher","规则二","你好","陌生"),
                new VoiceEngine.CallSettings(new VoiceEngine.Selection(Config.GEMINI,"live","Kore"),"cipher","规则二","你好","陌生"))){
            assertNotSame(next,prepare(next,changed));
            next=prepare(null,newRules);
        }
    }
    @Test public void silenceBeforeOpeningAndFullOutputBufferDoNotEndTheCall(){
        var s=session();s.open();promote(s,false);s.ready();
        byte[] quiet=new byte[1920];
        for(int i=0;i<126;i++)s.output(quiet,null,null);
        byte[] voice=new byte[960];
        java.util.Arrays.fill(voice,(byte)8);
        s.output(java.util.Arrays.copyOf(voice,301),"greet",null);
        s.output(java.util.Arrays.copyOfRange(voice,301,960),"greet",null);
        for(int i=0;i<126;i++)s.output(quiet,"pause",null);
        var played=new java.io.ByteArrayOutputStream();
        s.flush((pcm,cmd)->{
            assertEquals(played.size()==0?"greet":"pause",cmd);
            played.write(pcm,0,pcm.length);
        });
        assertArrayEquals(java.util.Arrays.copyOf(voice,240000),played.toByteArray());
        assertTrue(s.greeted());
        s.flush((pcm,cmd)->fail("replayed twice"));
        s.output(voice,null,null);s.close();
        s.flush((pcm,cmd)->fail("released audio"));
    }
    @Test public void oddOpeningPacketsKeepEverySampleAcrossLineHandoff(){
        byte[] original=new byte[1920];
        new java.util.Random(29).nextBytes(original);
        for(int[] split:new int[][]{{961,959},{1,1,1918}}){
            for(int handoff=0;handoff<=split.length;handoff++){
                var startup=session();
                var played=new java.io.ByteArrayOutputStream();
                java.util.function.BiConsumer<byte[],String> sink=(pcm,cmd)->{
                    assertEquals("opening",cmd);
                    assertTrue(pcm.length>0);
                    assertEquals(0,pcm.length%2);
                    played.write(pcm,0,pcm.length);
                };
                int offset=0;
                for(int i=0;i<split.length;i++){
                    if(i==handoff)startup.flush(sink);
                    byte[] packet=java.util.Arrays.copyOfRange(original,offset,offset+split[i]);
                    startup.output(packet,"opening",i>=handoff?sink:null);
                    offset+=split[i];
                }
                if(handoff==split.length)startup.flush(sink);
                assertArrayEquals(original,played.toByteArray());
            }
        }
    }
    @Test public void interruptMidSampleDropsOnlyItsHighByteAndNewItemsStartAligned(){
        byte[] stream=new byte[2048];new java.util.Random(30).nextBytes(stream);
        for(boolean alreadyLive:new boolean[]{false,true}){
            var startup=session();
            var played=new java.io.ByteArrayOutputStream();
            java.util.function.BiConsumer<byte[],String> sink=(pcm,cmd)->{
                assertTrue(pcm.length>0 && pcm.length%2==0);
                played.write(pcm,0,pcm.length);
            };
            startup.output(java.util.Arrays.copyOf(stream,961),null,alreadyLive?sink:null);
            startup.clearAudio();startup.clearAudio(); // repeated interrupts still discard just one byte
            played.reset();
            startup.output(new byte[0],null,sink);
            startup.output(java.util.Arrays.copyOfRange(stream,961,1920),null,sink);
            startup.output(java.util.Arrays.copyOfRange(stream,1920,stream.length),null,sink);
            assertArrayEquals(java.util.Arrays.copyOfRange(stream,962,stream.length),played.toByteArray());

            startup.output(new byte[]{7},null,sink);startup.clearAudio();
            startup.newOutputStream();played.reset();
            startup.output(new byte[]{42,43},null,sink);
            assertArrayEquals(new byte[]{42,43},played.toByteArray());
        }
    }
    @Test public void callerSpeakingDuringHandshakeIsHeardAndReplayedBeforeLiveInput(){
        var s=session();promote(s,true);
        var silence=new SilenceMonitor();silence.start(0);
        var input=new CallerAudio(silence,s.engine);
        byte[] packet=new byte[1920];
        var expected=new java.io.ByteArrayOutputStream();
        for(int i=1;i<=25;i++){
            java.util.Arrays.fill(packet,(byte)i); // CallLine reuses its capture array.
            input.capture(i*40,packet,packet.length);
            expected.write(packet,0,packet.length);
        }
        assertTrue(silence.heardCaller());
        assertEquals(0,received.size());
        s.ready();input.connect();input.connect();
        input.capture(1040,new byte[]{42,43},2);expected.write(42);expected.write(43);
        assertArrayEquals(expected.toByteArray(),received.toByteArray());
    }
    @Test public void callerReplayKeepsOnlyLatestThreeSecondsAndStopsOnRelease(){
        var engine=session().engine;
        var input=new CallerAudio(new SilenceMonitor(),engine);
        var expected=new java.io.ByteArrayOutputStream();
        byte[] packet=new byte[1920];
        for(int i=0;i<80;i++){
            java.util.Arrays.fill(packet,(byte)i);
            input.capture(i*40,packet,packet.length);
            if(i>=5)expected.write(packet,0,packet.length);
        }
        input.connect();
        assertArrayEquals(expected.toByteArray(),received.toByteArray());
        received.reset();
        var abandoned=new CallerAudio(new SilenceMonitor(),engine);
        abandoned.capture(0,packet,packet.length);abandoned.stop();
        abandoned.connect();abandoned.capture(40,packet,packet.length);
        assertEquals(0,received.size());
    }
}

package local.jiexian.phone;

import java.util.*;
import org.json.*;
import org.junit.Test;
import static org.junit.Assert.*;
import static local.jiexian.phone.SocketVoiceEngine.obj;

public class OpenAiLiveEngineTest {
    private final List<JSONObject> sent=new ArrayList<>();
    private final List<String> actions=new ArrayList<>();
    private String captions="",lastCaller="",failure="",commandFailure="";
    private static final String SAMPLE=VoicePreview.sample(Config.DEFAULT_GREETING);
    private final PhoneService.CallOutcome outcome=new PhoneService.CallOutcome();
    private Boolean graceful;
    private long now;
    private final SilenceMonitor monitor=new SilenceMonitor();
    private int ready,done,played,interrupts;
    private boolean preview;
    private final VoiceEngine.Selection live=new VoiceEngine.Selection(Config.OPENAI,"gpt-live-1.1","stone");
    private final OpenAiLiveEngine engine=newEngine();
    private OpenAiLiveEngine newEngine(){
        return new OpenAiLiveEngine(null,new VoiceEngine.Events(){
            public void ready(){ready++;}
            public boolean preview(){return preview;}
            public String previewTarget(){return SAMPLE;}
            public void play(byte[] pcm){played+=pcm.length;}
            public int interrupt(){interrupts++;return 0;}
            public void captions(String both,String last){captions=both;lastCaller=last;}
            public void silenceReceipt(String id,boolean accepted){monitor.receipt(id,accepted,now);}
            public void guideAccepted(String text){outcome.acceptGuide(text);}
            public void commandRejected(String reason){commandFailure=reason;}
            public void failed(String why){failure=why;}
            public void audioDone(){done++;}
            public boolean tool(String id,String category,String note,boolean end,Boolean callback){actions.add(category+"/"+end);return true;}
        },"陌生",live){
            @Override boolean send(JSONObject e){sent.add(e);return true;}
            @Override void onMain(Runnable action){action.run();}
            @Override void finishSocket(boolean normal){graceful=normal;super.finishSocket(normal);}
            @Override String openingRequest(){return "只说你好";}
        };
    }

    @Test public void silenceAppendIsScopedAndNeverBecomesOwnerGuidance()throws Exception{
        engine.handle(obj("type","session.started"));
        assertTrue(engine.promptSilence(1));
        var request=sent.get(0);
        assertEquals("session.instructions.append",request.getString("type"));
        assertTrue(request.getString("content").contains("喂，您好，您还在吗？"));
        assertEquals("silence-1",request.getString("event_id"));
        engine.handle(obj("type","error","error",obj("client_event_id","silence-1","code","rejected")));
        assertFalse(engine.closed);assertEquals("",failure);assertEquals("",commandFailure);
        assertTrue(engine.promptSilence(2));
        assertTrue(sent.get(1).getString("content").contains("喂？听得到吗？没人说话我先挂了哈。"));
        engine.handle(obj("type","session.instructions.appended","client_event_id","silence-2","end_ms",20));
        assertFalse(engine.awaitingGuideAck());assertEquals("",captions);
        var delegate=engine.start("").getJSONObject("session").getJSONObject("delegation").getJSONObject("responses");
        assertFalse(delegate.getString("instructions").contains("只执行已确认的操作"));
        assertTrue(delegate.getString("instructions").contains("直接调用 finish_call"));
    }
    @Test public void rejectedAndUnacknowledgedChecksNeverProduceNoAnswerHangup()throws Exception{
        engine.handle(obj("type","session.started"));
        java.util.function.IntFunction<String> ask=n->engine.promptSilence(n)?engine.silenceCommand():null;
        for(int i=1;i<=2;i++){
            now+=10000;assertFalse(monitor.shouldHangUp(now,false,ask));
            engine.handle(obj("type","error","error",obj("client_event_id","silence-"+i,"code","rejected")));
            engine.handle(obj("type","session.instructions.appended","client_event_id","silence-"+i));
        }
        now+=10000;assertFalse(monitor.shouldHangUp(now,false,ask));
        assertFalse(monitor.shouldHangUp(now+7000,false,ask)); // third request times out
        engine.handle(obj("type","session.instructions.appended","client_event_id","silence-3"));
        assertFalse(monitor.shouldHangUp(now+60000,false,ask));assertEquals(3,sent.size());
        for(JSONObject request:sent)assertEquals(SocketVoiceEngine.silencePrompt(1),request.getString("content"));
        assertFalse(engine.closed);
    }
    @Test public void routeAndConfigurePrimarySocket()throws Exception{
        assertTrue(VoiceEngine.create(null,null,"",live) instanceof OpenAiLiveEngine);
        assertTrue(VoiceEngine.create(null,null,"",new VoiceEngine.Selection(Config.OPENAI,Config.MINI_MODEL,"marin")) instanceof OpenAiRealtimeEngine);
        var request=engine.request("sample");
        assertEquals("/v1/live/sessions",request.url().encodedPath());assertNull(request.url().query());
        assertEquals("Bearer sample",request.header("Authorization"));
        var start=engine.start("配送放门口");
        assertEquals("session.start",start.getString("type"));
        var session=start.getJSONObject("session");
        assertEquals(24000,session.getJSONObject("audio").getJSONObject("format").getInt("rate"));
        assertEquals("stone",session.getJSONObject("audio").getJSONObject("output").getString("voice"));
        assertTrue(session.getString("instructions").contains("配送放门口"));
        assertEquals(2,session.getJSONObject("delegation").getJSONObject("responses").getJSONArray("tools").length());
        assertEquals(0,ready);engine.handle(obj("type","session.started"));assertEquals(1,ready);
        assertFalse(Arrays.asList(Config.VOICES).contains("spruce"));
    }
    @Test public void mediaAndGuidanceUseLiveCommands()throws Exception{
        engine.handle(obj("type","session.started"));
        engine.greet();assertEquals("session.instructions.append",sent.get(0).getString("type"));
        assertEquals("只说你好",sent.get(0).getString("content"));
        engine.input(new byte[]{0,0,1,0,2,0},4);
        assertEquals("AAABAA==",sent.get(1).getString("audio"));
        engine.handle(obj("type","session.output_audio.delta","delta","AQI="));assertEquals(2,played);
        engine.handle(obj("type","session.input_transcript.delta","delta","您的快递"));
        engine.handle(obj("type","session.input_transcript.delta","delta","到了"));
        engine.handle(obj("type","session.output_transcript.delta","delta","放门口就好"));
        assertTrue(engine.guide("问放哪里"));
        assertFalse(captions.contains("机主指导"));
        engine.handle(obj("type","session.instructions.appended","client_event_id","guide-1","end_ms",200));
        assertEquals("来电　您的快递到了\n代接　放门口就好\n机主指导　问放哪里",captions);
        assertTrue(sent.get(2).isNull("delegation_id"));
    }
    @Test public void replayAfterGreetingPreservesPlaybackUntilNewLiveSpeech()throws Exception{
        var caller=new CallerAudio(monitor,engine);
        byte[] speech=new byte[1920],quiet=new byte[1920];
        Arrays.fill(speech,(byte)12);
        caller.capture(0,speech,speech.length);
        for(int i=1;i<=6;i++)caller.capture(i*40L,quiet,quiet.length);

        engine.handle(obj("type","session.started"));engine.greet();
        byte[] greeting=new byte[19200]; // 400 ms of queued output
        Arrays.fill(greeting,(byte)8);
        engine.handle(obj("type","session.output_audio.delta","delta",Base64.getEncoder().encodeToString(greeting)));
        assertEquals(greeting.length,played);
        int first=sent.size();
        caller.connect();
        assertEquals(0,interrupts);
        assertEquals(first+7,sent.size());
        for(int i=0;i<7;i++){
            var packet=sent.get(first+i);
            assertEquals("session.input_audio.append",packet.getString("type"));
            assertArrayEquals(i==0?speech:quiet,Base64.getDecoder().decode(packet.getString("audio")));
        }
        caller.capture(280,speech,speech.length);
        assertEquals(1,interrupts);
        caller.capture(320,speech,speech.length);
        assertEquals(1,interrupts);
    }
    @Test public void localBargeInFlushesOncePerSpeechOnset()throws Exception{
        engine.handle(obj("type","session.started"));engine.greet();
        byte[] speech={0,12,0,-12};
        engine.input(speech,4);engine.input(speech,4);
        assertEquals(1,interrupts);
        engine.input(new byte[9600],9600);engine.input(speech,4);
        assertEquals(2,interrupts);
    }
    private void delegation(String id,int offset)throws Exception{
        engine.handle(obj("type","session.delegation.created","offset_ms",offset,"delegation",obj("id",id,"target","responses")));
    }
    private void tool(String delegation,String name,String call)throws Exception{
        var item=obj("type","function_call","status","completed","call_id",call,"name",name,
                "arguments",obj("category","配送","note","放门口").toString());
        engine.handle(obj("type","response.event","delegation_id",delegation,"event",obj("type","response.output_item.done","item",item)));
        engine.handle(obj("type","response.event","delegation_id",delegation,"event",obj("type","response.completed")));
    }
    @Test public void staleDelegationsCannotHangUpAfterGuidance()throws Exception{
        delegation("prior",10);tool("prior","record_intent","note");
        engine.guide("再问一句");tool("prior","finish_call","old");
        engine.handle(obj("type","session.instructions.appended","client_event_id","guide-1","end_ms",100));
        delegation("late",98);tool("late","finish_call","late-call");
        delegation("new",105);tool("new","finish_call","current");tool("new","finish_call","current");
        assertEquals(List.of("配送/false","配送/true"),actions);
        assertEquals("response.create",sent.get(sent.size()-1).getString("type"));
    }
    @Test public void previewWaitsForRealSpeechTailAndCleanClose()throws Exception{
        preview=true;assertFalse(engine.start("").getJSONObject("session").has("delegation"));
        engine.handle(obj("type","session.started"));engine.speak("只说你好");
        String sample=SAMPLE.replace('您','你');
        engine.handle(obj("type","session.output_transcript.delta","delta",sample.substring(0,6)));
        speech(12000);
        engine.handle(obj("type","session.output_transcript.delta","delta",sample.substring(6)));
        engine.closePreview();
        assertFalse(sent.stream().anyMatch(e->"session.close".equals(e.optString("type"))));
        speech(24000);
        engine.closePreview(); // End of the local quiet interval; the socket need not send any silent frames.
        engine.handle(obj("type","session.output_audio.delta","delta",Base64.getEncoder().encodeToString(new byte[72000])));
        assertEquals(0,done);assertEquals("session.close",sent.get(sent.size()-1).getString("type"));
        engine.handle(obj("type","session.closed","reason","close_requested"));assertEquals(1,done);
        assertEquals(Boolean.TRUE,graceful);
    }
    @Test public void unexpectedCloseNeverCompletesPreview()throws Exception{
        preview=true;
        engine.handle(obj("type","session.closed","reason","connection_lost"));assertEquals(0,done);assertFalse(failure.isEmpty());
    }
    @Test public void knownDelegationWithEqualTimestampAlwaysExpires()throws Exception{
        delegation("known",200);
        outcome.pending="draining";outcome.guideDraft=outcome.submittedDraft="再问一句";
        engine.ending=true;
        engine.guide("再问一句");tool("known","record_intent","note");
        assertTrue(engine.ending);assertTrue(engine.awaitingGuideAck());assertEquals("draining",outcome.pending);
        assertEquals("再问一句",outcome.guideDraft);
        engine.handle(obj("type","session.instructions.appended","client_event_id","guide-1","end_ms",200));
        tool("known","finish_call","stale");assertTrue(actions.isEmpty());assertFalse(engine.ending);
        assertNull(outcome.pending);assertEquals("",outcome.guideDraft);
        assertFalse(engine.awaitingGuideAck());assertEquals("机主指导　再问一句",captions);
    }
    @Test public void completedBatchesWaitForLatestAckAndCompareOriginalOffsets()throws Exception{
        engine.guide("先核实");engine.guide("再确认");
        delegation("before",290);tool("before","finish_call","a");
        delegation("after",310);tool("after","record_intent","b");
        tool("after","finish_call","c");
        engine.handle(obj("type","session.instructions.appended","client_event_id","guide-1","end_ms",250));
        assertTrue(actions.isEmpty());
        engine.handle(obj("type","session.instructions.appended","client_event_id","guide-2","end_ms",300));
        assertEquals(List.of("配送/false","配送/true"),actions);
    }
    @Test public void incompleteSingleDelegationDropsOnlyItsOwnPendingWork()throws Exception{
        engine.guide("问几点");delegation("unfinished",310);tool("unfinished","finish_call","a");
        delegation("healthy",311);tool("healthy","record_intent","b");
        engine.handle(obj("type","response.event","delegation_id","unfinished","event",obj("type","response.incomplete")));
        engine.handle(obj("type","session.instructions.appended","client_event_id","guide-1","end_ms",300));
        assertFalse(engine.closed);assertEquals("",failure);assertEquals(List.of("配送/false"),actions);
    }
    @Test public void longGuideStaysLocalAndRejectedAppendLeavesAudioUsable()throws Exception{
        engine.handle(obj("type","session.started"));engine.greet();
        assertFalse(engine.guide("字".repeat(201)));assertTrue(engine.guideFailure().contains("200"));
        assertEquals(1,sent.size());assertEquals("",captions);
        String draft="字".repeat(200);
        outcome.guideDraft=outcome.submittedDraft=draft;outcome.pending="original-finish";
        delegation("valid",310);assertTrue(engine.guide(draft));
        tool("valid","record_intent","call");assertTrue(actions.isEmpty());
        engine.handle(obj("type","error","error",obj("client_event_id","guide-1","code","content_too_long")));
        tool("valid","record_intent","call");
        assertTrue(commandFailure.contains("未送达"));assertFalse(engine.closed);
        assertEquals(draft,outcome.guideDraft);assertEquals("",captions);
        assertEquals("original-finish",outcome.pending);assertFalse(engine.awaitingGuideAck());
        assertEquals(List.of("配送/false"),actions);
        engine.handle(obj("type","session.output_audio.delta","delta","AQI="));assertEquals(2,played);
    }
    private byte[] speechWithSilence(int speechSamples,int silenceSamples){
        byte[] pcm=new byte[2*(speechSamples+silenceSamples)];
        for(int i=0;i<speechSamples;i++){
            short sample=(short)(i%2==0?-32768:12000);
            pcm[2*i]=(byte)sample;
            pcm[2*i+1]=(byte)(sample>>8);
        }
        return pcm;
    }
    private void replayPreview(byte[] pcm,int chunkBytes,long expectedSamples,boolean complete)throws Exception{
        preview=true;
        OpenAiLiveEngine session=newEngine();
        int previousDone=done,previousPlayed=played;
        session.handle(obj("type","session.started"));session.speak("试听");
        session.handle(obj("type","session.output_transcript.delta","delta",SAMPLE));
        for(int offset=0;offset<pcm.length;offset+=chunkBytes){
            byte[] chunk=Arrays.copyOfRange(pcm,offset,Math.min(offset+chunkBytes,pcm.length));
            session.handle(obj("type","session.output_audio.delta","delta",Base64.getEncoder().encodeToString(chunk)));
        }
        assertEquals(expectedSamples,session.voicedSamples);
        session.closePreview();
        session.handle(obj("type","session.closed","reason","close_requested"));
        assertEquals(complete?1:0,done-previousDone);
        if(complete)assertEquals(pcm.length,played-previousPlayed);
        else assertEquals("试听未完整播完",failure);
    }
    @Test public void seventyMillisecondsOfSpeechInOneLongPacketCannotCompletePreview()throws Exception{
        byte[] pcm=speechWithSilence(1680,33600);
        replayPreview(pcm,pcm.length,1920,false);
    }
    @Test public void completePreviewIsIndependentOfPcmPacketBoundaries()throws Exception{
        byte[] pcm=speechWithSilence(36000,723);
        for(int chunkBytes:new int[]{pcm.length,1920,479})replayPreview(pcm,chunkBytes,36000,true);
    }
    private void speech(int samples)throws Exception{
        byte[] pcm=new byte[2*samples];
        for(int i=1;i<pcm.length;i+=2)pcm[i]=12;
        engine.handle(obj("type","session.output_audio.delta","delta",Base64.getEncoder().encodeToString(pcm)));
    }
    @Test public void reorderedReceiptsDoNotDiscardUnconfirmedGuideOrNewEdits()throws Exception{
        engine.handle(obj("type","session.started"));
        engine.guide("先问日期");delegation("between",50);
        outcome.submittedDraft="再问时间";outcome.guideDraft="我改主意了";
        engine.guide("再问时间");tool("between","finish_call","end");
        engine.handle(obj("type","session.instructions.appended","client_event_id","guide-2","end_ms",60));
        assertTrue(engine.awaitingGuideAck());assertEquals("我改主意了",outcome.guideDraft);
        engine.handle(obj("type","error","error",obj("client_event_id","guide-1","code","rejected")));
        assertFalse(engine.awaitingGuideAck());assertTrue(actions.isEmpty());
        assertEquals("机主指导　再问时间",captions);
    }
    @Test public void longAudioWithOnlyTailOrScrambledWordsDoesNotPassCoverage()throws Exception{
        preview=true;engine.handle(obj("type","session.started"));engine.speak("试听");
        speech(36000);
        String words=SAMPLE.replaceAll("[^\\p{L}]","");
        engine.handle(obj("type","session.output_transcript.delta","delta",
                new StringBuilder(words.substring(0,words.length()-14)).reverse()+words.substring(words.length()-14)));
        engine.closePreview();
        engine.handle(obj("type","session.closed","reason","close_requested"));
        assertEquals(0,done);assertTrue(failure.contains("未完整"));
    }
    @Test public void partialTranscriptAndLongSilenceDoNotCompletePreview()throws Exception{
        preview=true;engine.handle(obj("type","session.started"));engine.speak("试听");
        engine.handle(obj("type","session.output_audio.delta","delta","/38="));
        String words=SAMPLE.replaceAll("[^\\p{L}]","");
        engine.handle(obj("type","session.output_transcript.delta","delta",words.substring(words.length()-14)));
        engine.handle(obj("type","session.output_audio.delta","delta",Base64.getEncoder().encodeToString(new byte[96000])));
        engine.closePreview();assertFalse(sent.stream().anyMatch(e->"session.close".equals(e.optString("type"))));
        engine.handle(obj("type","session.closed","reason","close_requested"));
        assertEquals(0,done);assertTrue(failure.contains("未完整"));
    }
    @Test public void elapsedOnlyCallerDeltasSplitAfterSilence()throws Exception{
        engine.handle(obj("type","session.input_transcript.delta","elapsed_ms",400,"delta","明天"));
        engine.handle(obj("type","session.input_transcript.delta","elapsed_ms",1600,"delta","四点"));
        assertEquals("明天四点",lastCaller);
        engine.handle(obj("type","session.input_transcript.delta","elapsed_ms",2801,"delta","不用回电"));
        assertEquals("不用回电",lastCaller);
        assertEquals("来电　明天四点\n来电　不用回电",captions);
    }
    @Test public void overlappingSpeakersKeepWholeCallerUtterance()throws Exception{
        engine.handle(obj("type","session.input_transcript.delta","start_ms",0,"end_ms",900,"delta","tomorrow at "));
        engine.guide("问清时间");
        engine.handle(obj("type","session.instructions.appended","client_event_id","guide-1","end_ms",900));
        engine.handle(obj("type","session.output_transcript.delta","delta","嗯"));
        engine.handle(obj("type","session.input_transcript.delta","start_ms",950,"end_ms",1150,"delta","four"));
        assertEquals("tomorrow at four",lastCaller);
        engine.handle(obj("type","session.input_transcript.delta","start_ms",3600,"end_ms",4000,"delta","goodbye"));
        assertEquals("goodbye",lastCaller);
    }
    @Test public void closeDeadlineAbortsOnlyWhenConfirmationIsMissing()throws Exception{
        engine.handle(obj("type","session.started"));engine.close();
        assertNull(graceful);assertFalse(engine.closed);
        engine.closeTimedOut();assertTrue(engine.closed);assertEquals(Boolean.FALSE,graceful);
        engine.handle(obj("type","session.closed","reason","close_requested"));assertEquals(Boolean.FALSE,graceful);
    }
}

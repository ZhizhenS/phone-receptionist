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

    @Test public void gptLive12ConfiguresMandarinVoicesEagernessAndAudioDelegationWhile11StaysClean()throws Exception{
        assertEquals("gpt-live-1.2",Config.DEFAULT_MODEL);
        assertTrue(Config.supportsLive12Features("gpt-live-1.2"));
        assertTrue(Config.supportsLive12Features("  GPT-Live-1.2  "));
        assertTrue(Config.supportsLive12Features("gpt-live-1.2-2026-12-18"));
        assertTrue(Config.supportsLive12Features("gpt-live-1.3"));
        assertTrue(Config.supportsLive12Features("gpt-live-1.10"));
        assertTrue(Config.supportsLive12Features("gpt-live-2.0"));
        assertFalse(Config.supportsLive12Features("gpt-live-1"));
        assertFalse(Config.supportsLive12Features("gpt-live-1.0"));
        assertFalse(Config.supportsLive12Features("gpt-live-1.1"));
        assertFalse(Config.supportsLive12Features("gpt-live-1.1-preview"));
        assertFalse(Config.supportsLive12Features("gpt-realtime-2.1"));
        assertFalse(Config.supportsLive12Features("gpt-live-."));
        assertFalse(Config.supportsLive12Features("gpt-live-.."));
        assertFalse(Config.supportsLive12Features("gpt-live-1."));
        assertFalse(Config.supportsLive12Features("gpt-live-.2"));
        assertFalse(Config.supportsLive12Features("gpt-live-+1.+2"));
        assertFalse(Config.supportsLive12Features("gpt-live-"));

        // Case-insensitive routing & canonicalization for official IDs while preserving custom relay tenant suffixes verbatim
        assertTrue(VoiceEngine.create(null,null,"",new VoiceEngine.Selection(Config.OPENAI,"GPT-Live-1.2","bailin")) instanceof OpenAiLiveEngine);
        assertTrue(VoiceEngine.create(null,null,"",new VoiceEngine.Selection(Config.OPENAI,"GPT-Realtime-2.1","bailin")) instanceof OpenAiRealtimeEngine);
        assertEquals("gpt-live-1.2",Config.canonicalOpenAiModel("GPT-Live-1.2"));
        assertEquals("gpt-live-1.2-2026-12-18",Config.canonicalOpenAiModel("Gpt-Live-1.2-2026-12-18"));
        assertEquals("gpt-live-1.1-TenantA",Config.canonicalOpenAiModel("gpt-live-1.1-TenantA"));
        assertEquals("gpt-live-1.1-Preview",Config.canonicalOpenAiModel("gpt-live-1.1-Preview"));
        assertEquals("GPT-Live-1.2-TenantA",Config.canonicalOpenAiModel("GPT-Live-1.2-TenantA"));
        assertEquals("gpt-live-1.1-TenantA",Config.migratedModel(Config.OPENAI,"gpt-live-1.1-TenantA"));
        assertEquals("gpt-live-1.1-Preview",Config.migratedModel(Config.OPENAI,"gpt-live-1.1-Preview"));
        assertTrue(Config.supportsLive12Features("GPT-Live-1.2-TenantA"));
        assertFalse(Config.supportsLive12Features("gpt-live-1.1-TenantA"));

        // 3-tier voice sets & automatic fallback when downgrading model
        assertEquals(31,Config.allowedOpenAiVoices("gpt-live-1.2").length);
        assertEquals(21,Config.allowedOpenAiVoices("gpt-live-1.1").length);
        assertEquals(10,Config.allowedOpenAiVoices("gpt-realtime-2.1").length);
        assertEquals("bailin",Config.compatibleVoice(Config.OPENAI,"gpt-live-1.2","bailin"));
        assertEquals("tanyang",Config.compatibleVoice(Config.OPENAI,"gpt-live-1.2","tanyang"));
        assertEquals("marin",Config.compatibleVoice(Config.OPENAI,"gpt-live-1.1","bailin"));
        assertEquals("marin",Config.compatibleVoice(Config.OPENAI,"gpt-realtime-2.1","stone"));
        assertEquals("bailin",Config.defaultVoiceFor(Config.OPENAI,"gpt-live-1.2"));
        assertEquals("marin",Config.defaultVoiceFor(Config.OPENAI,"gpt-live-1.1"));

        // 1.1 session.start must NOT leak 1.2-only fields, must coerce 1.2-only voices to marin, and must keep custom relay suffix case
        var live11With12Voice=new OpenAiLiveEngine(null,new VoiceEngine.Events(){
            public void ready(){} public void failed(String m){}
        },"陌生",new VoiceEngine.Selection(Config.OPENAI,"gpt-live-1.1-TenantA","bailin"));
        JSONObject s11=live11With12Voice.start("规则").getJSONObject("session");
        assertEquals("gpt-live-1.1-TenantA",s11.getString("model"));
        assertEquals("marin",s11.getJSONObject("audio").getJSONObject("output").getString("voice"));
        assertFalse(s11.has("speech_eagerness"));
        assertEquals("gpt-6-luna",s11.getJSONObject("delegation").getJSONObject("responses").getString("model"));
        assertFalse(s11.getJSONObject("delegation").getJSONObject("responses").has("include_input_audio"));

        // 1.2 session.start with include_input_audio=true selects audio-capable gpt-6.3-astra delegation model
        var sel12=new VoiceEngine.Selection(Config.OPENAI,"GPT-Live-1.2","bailin");
        var sentEvents=new ArrayList<JSONObject>();
        var fails=new ArrayList<String>();
        int[] readyCount={0};
        var live12=new OpenAiLiveEngine(null,new VoiceEngine.Events(){
            public void ready(){readyCount[0]++;} public void failed(String m){fails.add(m);}
        },"陌生",sel12){
            @Override boolean send(JSONObject e){sentEvents.add(e);return true;}
            @Override boolean reopenSession(){
                try{return send(start("规则"));}catch(JSONException e){return false;}
            }
        };
        live12.callSettings=new VoiceEngine.CallSettings(sel12,"cipher","规则","你好","陌生","","","",
                "low",true);
        JSONObject s12=live12.start("规则").getJSONObject("session");
        assertEquals("gpt-live-1.2",s12.getString("model"));
        assertEquals("bailin",s12.getJSONObject("audio").getJSONObject("output").getString("voice"));
        assertEquals("low",s12.getString("speech_eagerness"));
        JSONObject r12=s12.getJSONObject("delegation").getJSONObject("responses");
        assertEquals("gpt-6.3-astra",r12.getString("model"));
        assertTrue(r12.getBoolean("include_input_audio"));

        // Asynchronous responses_validation_failed rebuilds a brand-new session.start (NOT session.update),
        // drops stale waiting finish_call before rolling back guidance, buffers caller audio during reconnect, and replays in order!
        var liveTools=new ArrayList<String>();
        var rejectedGuides=new ArrayList<String>();
        var live12Full=new OpenAiLiveEngine(null,new VoiceEngine.Events(){
            public void ready(){readyCount[0]++;}
            public void failed(String m){fails.add(m);}
            public void guideRejected(String reason,String text){rejectedGuides.add(text);}
            public boolean tool(String id,String cat,String note,boolean end,Boolean cb){liveTools.add(id+"/"+end);return true;}
        },"陌生",sel12){
            @Override boolean send(JSONObject e){sentEvents.add(e);return true;}
            @Override boolean reopenSession(){
                try{return send(start("规则"));}catch(JSONException e){return false;}
            }
        };
        live12Full.callSettings=new VoiceEngine.CallSettings(sel12,"cipher","规则","你好","陌生","","","",
                "low",true);
        live12Full.start("规则");
        live12Full.handle(obj("type","session.started"));
        assertEquals(1,readyCount[0]);
        live12Full.speak("只说你好");

        // Enqueue a waiting delegation finish_call while a guide is unacknowledged on old session
        live12Full.handle(obj("type","session.delegation.created","offset_ms",50,"delegation",obj("id","del-old","target","responses")));
        assertTrue(live12Full.guide("别挂，问清取件码"));
        var oldFinish=obj("type","function_call","status","completed","call_id","old-fin","name","finish_call",
                "arguments",obj("category","配送","note","旧挂断").toString());
        live12Full.handle(obj("type","response.event","delegation_id","del-old","event",obj("type","response.output_item.done","item",oldFinish)));
        live12Full.handle(obj("type","response.event","delegation_id","del-old","event",obj("type","response.completed")));
        assertTrue(liveTools.isEmpty());

        sentEvents.clear();
        live12Full.handle(obj("type","error","error",obj("code","responses_validation_failed")));
        assertTrue("Stale waiting finish_call must NOT execute on reconnect rollback",liveTools.isEmpty());
        assertFalse(live12Full.ending);
        assertEquals(List.of("别挂，问清取件码"),rejectedGuides);
        assertTrue(fails.isEmpty());
        assertFalse(live12Full.closed);
        assertEquals(1,sentEvents.size());
        assertEquals("session.start",sentEvents.get(0).getString("type"));
        JSONObject fallbackResp=sentEvents.get(0).getJSONObject("session").getJSONObject("delegation").getJSONObject("responses");
        assertEquals("gpt-6-luna",fallbackResp.getString("model"));
        assertFalse(fallbackResp.has("include_input_audio"));

        // Feed caller audio chunks while reconnecting (before new session.started) -> must be buffered and replayed in FIFO order
        live12Full.input(new byte[]{1,2},2,true);
        live12Full.input(new byte[]{3,4},2,true);
        assertEquals("Audio must stay buffered until rebuilt session starts",1,sentEvents.size());

        // Once the rebuilt session emits session.started, opening speech AND buffered caller audio are replayed in order
        live12Full.handle(obj("type","session.started"));
        assertEquals(1,readyCount[0]);
        assertEquals(4,sentEvents.size());
        assertEquals("session.instructions.append",sentEvents.get(1).getString("type"));
        assertEquals("只说你好",sentEvents.get(1).getString("content"));
        assertEquals("session.input_audio.append",sentEvents.get(2).getString("type"));
        assertArrayEquals(new byte[]{1,2},Base64.getDecoder().decode(sentEvents.get(2).getString("audio")));
        assertEquals("session.input_audio.append",sentEvents.get(3).getString("type"));
        assertArrayEquals(new byte[]{3,4},Base64.getDecoder().decode(sentEvents.get(3).getString("audio")));

        // If responses_validation_failed still occurs on the rebuilt pure-text session, it fails cleanly
        live12Full.handle(obj("type","error","error",obj("code","responses_validation_failed")));
        assertEquals(1,fails.size());

        // When include_input_audio=false, keeps lightweight gpt-6-luna without include_input_audio
        var live12TextOnly=new OpenAiLiveEngine(null,new VoiceEngine.Events(){
            public void ready(){} public void failed(String m){}
        },"陌生",sel12);
        live12TextOnly.callSettings=new VoiceEngine.CallSettings(sel12,"cipher","规则","你好","陌生","","","",
                " INVALID ",false);
        JSONObject s12Off=live12TextOnly.start("规则").getJSONObject("session");
        assertEquals("medium",s12Off.getString("speech_eagerness"));
        JSONObject r12Off=s12Off.getJSONObject("delegation").getJSONObject("responses");
        assertEquals("gpt-6-luna",r12Off.getString("model"));
        assertFalse(r12Off.has("include_input_audio"));

        var preview12=new OpenAiLiveEngine(null,new VoiceEngine.Events(){
            public void ready(){} public void failed(String m){}
            public boolean preview(){return true;}
        },"试听",sel12);
        JSONObject s12Preview=preview12.start("").getJSONObject("session");
        assertEquals("bailin",s12Preview.getJSONObject("audio").getJSONObject("output").getString("voice"));
        assertFalse(s12Preview.has("speech_eagerness"));
        assertFalse(s12Preview.has("delegation"));
    }

    @Test public void failedSendOnDetachedSocketDoesNotCloseRebuiltSession()throws Exception{
        var fails=new ArrayList<String>();
        var sel=new VoiceEngine.Selection(Config.OPENAI,"gpt-live-1.2","bailin");
        var engineRef=new OpenAiLiveEngine(null,new VoiceEngine.Events(){
            public void ready(){} public void failed(String m){fails.add(m);}
        },"陌生",sel);
        var sockField=SocketVoiceEngine.class.getDeclaredField("socket");
        sockField.setAccessible(true);
        var managedField=SocketVoiceEngine.class.getDeclaredField("socketManaged");
        managedField.setAccessible(true);
        managedField.setBoolean(engineRef,true);

        var newWs=(okhttp3.WebSocket)java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class[]{okhttp3.WebSocket.class},(p,m,a)->"send".equals(m.getName())?true:null);
        var oldWs=(okhttp3.WebSocket)java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class[]{okhttp3.WebSocket.class},(p,m,a)->{
                    if("send".equals(m.getName())){
                        sockField.set(engineRef,newWs);
                        return false;
                    }
                    return null;
                });
        sockField.set(engineRef,oldWs);
        assertFalse(engineRef.send(obj("type","session.input_audio.append","audio","AAAA")));
        assertFalse("Stale socket send failure must not close replaced active socket",engineRef.closed);
        assertTrue(fails.isEmpty());
        assertTrue(engineRef.send(obj("type","session.input_audio.append","audio","AAAA")));
    }

    @Test public void concurrentAudioInputDuringReconnectNeverPrecedesSessionStartOnNewSocket()throws Exception{
        var sel=new VoiceEngine.Selection(Config.OPENAI,"gpt-live-1.2","bailin");
        var sockField=SocketVoiceEngine.class.getDeclaredField("socket");
        sockField.setAccessible(true);
        var managedField=SocketVoiceEngine.class.getDeclaredField("socketManaged");
        managedField.setAccessible(true);

        var ws2Messages=new java.util.concurrent.CopyOnWriteArrayList<String>();
        var ws2=(okhttp3.WebSocket)java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class[]{okhttp3.WebSocket.class},(p,m,a)->{
                    if("send".equals(m.getName())){
                        ws2Messages.add(new JSONObject((String)a[0]).getString("type"));
                        return true;
                    }
                    return null;
                });
        var ws1=(okhttp3.WebSocket)java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class[]{okhttp3.WebSocket.class},(p,m,a)->"send".equals(m.getName())?true:null);

        var engineRef=new OpenAiLiveEngine(null,new VoiceEngine.Events(){
            public void ready(){} public void failed(String m){fail("unexpected fail: "+m);}
        },"陌生",sel){
            @Override void onMain(Runnable action){action.run();}
            @Override boolean reopenSession(){
                try{sockField.set(this,ws2);return true;}catch(Exception e){return false;}
            }
        };
        engineRef.callSettings=new VoiceEngine.CallSettings(sel,"cipher","规则","你好","陌生","","","","medium",true);
        managedField.setBoolean(engineRef,true);
        sockField.set(engineRef,ws1);
        engineRef.onOpen(ws1,null);
        engineRef.handle(obj("type","session.started"));
        engineRef.speak("只说你好");

        // Hammer input() concurrently on a capture thread while main thread triggers responses_validation_failed -> socket swap -> onOpen -> session.started
        var running=new java.util.concurrent.atomic.AtomicBoolean(true);
        Thread feeder=new Thread(()->{
            byte[] frame=new byte[]{5,0,6,0};
            while(running.get()){
                engineRef.input(frame,frame.length,true);
            }
        });
        feeder.start();
        try{
            Thread.sleep(15);
            engineRef.handle(obj("type","error","error",obj("code","responses_validation_failed")));
            Thread.sleep(15);
            // Before onOpen runs on ws2, ZERO messages may have been sent to ws2!
            assertTrue("No input_audio may hit new WebSocket before session.start",ws2Messages.isEmpty());
            engineRef.onOpen(ws2,null);
            assertEquals(List.of("session.start"),ws2Messages);
            engineRef.handle(obj("type","session.started"));
            Thread.sleep(15);
        }finally{
            running.set(false);
            feeder.join(2000);
        }
        assertTrue(ws2Messages.size()>=3);
        assertEquals("First message on new WebSocket MUST be session.start","session.start",ws2Messages.get(0));
        assertEquals("Second message on new WebSocket MUST be opening instructions","session.instructions.append",ws2Messages.get(1));
        assertEquals("session.input_audio.append",ws2Messages.get(2));
    }

    @Test public void smartMigrationUpgradesOfficialLive11To12WhilePreservingCustomRelayModel(){
        var store=new java.util.HashMap<String,Object>();
        store.put("migratedGptLive11",true);
        store.put("model","gpt-live-1.1");
        store.put("baseUrl","");
        android.content.SharedPreferences prefs=inMemoryPrefs(store);
        android.content.Context ctx=new android.content.ContextWrapper(null){
            @Override public android.content.Context getApplicationContext(){return this;}
            @Override public android.content.SharedPreferences getSharedPreferences(String name,int mode){return prefs;}
        };
        Config official=new Config(ctx);
        assertEquals("gpt-live-1.2",official.model(Config.OPENAI));
        assertTrue((Boolean)store.get("migratedGptLive12"));

        // Relay user with non-empty custom baseUrl must keep gpt-live-1.1 untouched
        var relayStore=new java.util.HashMap<String,Object>();
        relayStore.put("migratedGptLive11",true);
        relayStore.put("model","gpt-live-1.1");
        relayStore.put("baseUrl","wss://relay.example.com/v1/live/sessions");
        android.content.SharedPreferences relayPrefs=inMemoryPrefs(relayStore);
        android.content.Context relayCtx=new android.content.ContextWrapper(null){
            @Override public android.content.Context getApplicationContext(){return this;}
            @Override public android.content.SharedPreferences getSharedPreferences(String name,int mode){return relayPrefs;}
        };
        Config relay=new Config(relayCtx);
        assertEquals("gpt-live-1.1",relay.model(Config.OPENAI));
        assertEquals("marin",relay.voice(Config.OPENAI));
    }

    private static android.content.SharedPreferences inMemoryPrefs(java.util.Map<String,Object> map){
        return (android.content.SharedPreferences)java.lang.reflect.Proxy.newProxyInstance(
                OpenAiLiveEngineTest.class.getClassLoader(),
                new Class[]{android.content.SharedPreferences.class},
                (proxy,method,args)->{
                    String name=method.getName();
                    if("getString".equals(name))return map.containsKey(args[0])?(String)map.get(args[0]):args[1];
                    if("getBoolean".equals(name))return map.containsKey(args[0])?(Boolean)map.get(args[0]):args[1];
                    if("getAll".equals(name))return new java.util.HashMap<>(map);
                    if("contains".equals(name))return map.containsKey(args[0]);
                    if("edit".equals(name)){
                        return java.lang.reflect.Proxy.newProxyInstance(
                                OpenAiLiveEngineTest.class.getClassLoader(),
                                new Class[]{android.content.SharedPreferences.Editor.class},
                                (ep,em,ea)->{
                                    String en=em.getName();
                                    if("putString".equals(en) || "putBoolean".equals(en) || "putInt".equals(en) || "putLong".equals(en)){
                                        map.put((String)ea[0],ea[1]);return ep;
                                    }
                                    if("remove".equals(en)){map.remove(ea[0]);return ep;}
                                    if("commit".equals(en))return true;
                                    return null;
                                });
                    }
                    return null;
                });
    }
}

package local.jiexian.phone;

import org.json.*;
import org.junit.Test;
import java.util.*;
import static org.junit.Assert.*;
import static local.jiexian.phone.SocketVoiceEngine.obj;

public class GeminiLiveEngineTest {
    private final PhoneService.CallOutcome end=new PhoneService.CallOutcome();
    private final PhoneService.StreamLoss loss=new PhoneService.StreamLoss();
    private int ready,interrupt;
    private boolean audioStarted=true;
    private long clock;
    private byte[] audio;
    private String captions,lastCaller;
    private final CallNotes notes=end.notes;
    private final List<String> actions=new ArrayList<>();
    private final List<JSONObject> sent=new ArrayList<>();
    private final GeminiLiveEngine engine=new GeminiLiveEngine(null,new VoiceEngine.Events(){
        public void ready(){ready++;}
        public void failed(String why){fail(why);}
        public void play(byte[] pcm){audio=pcm;}
        public int interrupt(){interrupt++;return 0;}
        public boolean cancelTool(String id){
            if(end.sent || !notes.cancel(id))return false;
            end.cancel(id);return true;
        }
        public void captions(String both,String last){captions=both;lastCaller=last;}
        public boolean tool(String id,String category,String note,boolean finish,Boolean callback){
            if(!audioStarted)return false;
            end.recordTool(id,category,note,callback,finish,android.telecom.Call.STATE_ACTIVE,loss,()->actions.add(category+":"+finish));
            return true;
        }
    },"陌生",new VoiceEngine.Selection(Config.GEMINI,"test","Kore")){
        @Override long now(){return clock;}
        @Override boolean send(JSONObject e){sent.add(e);return true;}
    };
    @Test public void earlyFinishGetsNegativeReceiptAndCanBeRequestedAfterAudioStarts()throws Exception{
        audioStarted=false;
        engine.handle(obj("setupComplete",obj()));
        JSONObject call=obj("name","finish_call","id","early","args",obj("category","配送","note","门口"));
        JSONObject request=obj("toolCall",obj("functionCalls",new JSONArray().put(call)));
        engine.handle(request);
        var reply=sent.get(0).getJSONObject("toolResponse").getJSONArray("functionResponses").getJSONObject(0);
        assertEquals(SocketVoiceEngine.TOOL_NOT_APPLIED,reply.getJSONObject("response").getString("result"));
        assertFalse(engine.ending);assertTrue(actions.isEmpty());
        audioStarted=true;
        call.put("id","after-answer");
        engine.handle(request);
        assertTrue(engine.ending);assertEquals(List.of("配送:true"),actions);
        var accepted=sent.get(1).getJSONObject("toolResponse").getJSONArray("functionResponses").getJSONObject(0);
        assertEquals("已执行",accepted.getJSONObject("response").getString("result"));
    }
    @Test public void silencePromptOnlyOpensAnIdleTurnAndDoesNotPublishGuideCaptions()throws Exception{
        assertFalse(engine.promptSilence(1));engine.handle(obj("setupComplete",obj()));
        engine.handle(obj("serverContent",obj("inputTranscription",obj("text","你好"))));
        assertFalse(engine.promptSilence(1));
        engine.handle(obj("serverContent",obj("turnComplete",true)));
        assertTrue(engine.promptSilence(2));assertFalse(engine.promptSilence(2));
        var turn=sent.get(0).getJSONObject("clientContent");
        assertTrue(turn.getBoolean("turnComplete"));
        assertEquals(SocketVoiceEngine.silencePrompt(2),turn.getJSONArray("turns").getJSONObject(0).getJSONArray("parts").getJSONObject(0).getString("text"));
        assertEquals("来电　你好",captions);
    }
    @Test public void isolatedFortyMillisecondClicksForThirtySecondsNeverBlockSilenceQueries()throws Exception{
        engine.handle(obj("setupComplete",obj()));
        engine.handle(obj("serverContent",obj("turnComplete",true)));
        byte[] click=pcmFrame(1800),quiet=pcmFrame(0);
        for(clock=0;clock<30000;clock+=40){
            boolean pulse=clock%1000==0;
            engine.input(pulse?click:quiet,quiet.length);
            if(pulse){
                assertTrue("pulse at "+clock,engine.promptSilence(1));
                engine.handle(obj("serverContent",obj("turnComplete",true)));
            }
        }
    }
    @Test public void ownerGuideResumesPendingFinishAndPersistsBetweenSpeakerCaptions()throws Exception{
        engine.handle(obj("serverContent",obj("inputTranscription",obj("text","快递","finished",true))));
        engine.dispatch("end","finish_call",obj("category","配送","note","待确认"));
        assertTrue(engine.ending);
        assertTrue(engine.guide("问放哪里"));assertFalse(engine.ending);
        var content=sent.get(0).getJSONObject("clientContent");assertTrue(content.getBoolean("turnComplete"));
        var turn=content.getJSONArray("turns").getJSONObject(0);
        assertEquals("user",turn.getString("role"));
        assertEquals(SocketVoiceEngine.guidePrompt("问放哪里"),turn.getJSONArray("parts").getJSONObject(0).getString("text"));
        engine.handle(obj("serverContent",obj("outputTranscription",obj("text","请问放在哪里？"))));
        assertEquals("来电　快递\n机主指导　问放哪里\n代接　请问放在哪里？",captions);
    }
    @Test public void lateFinishAfterGuidanceCannotHangUpUntilOldTurnEnds()throws Exception{
        engine.handle(obj("serverContent",obj("outputTranscription",obj("text","好的"))));
        assertTrue(engine.guide("问几点到"));
        JSONObject finish=obj("id","old","name","finish_call","args",obj("category","配送","note","已放好"));
        JSONObject tool=obj("functionCalls",new JSONArray().put(finish));
        engine.handle(obj("toolCall",tool,"serverContent",obj("interrupted",true)));
        assertFalse(engine.ending);assertTrue(actions.isEmpty());assertEquals("",notes.category);
        assertEquals("old",sent.get(1).getJSONObject("toolResponse").getJSONArray("functionResponses").getJSONObject(0).getString("id"));
        engine.handle(obj("serverContent",obj("outputTranscription",obj("text","几点到？"))));
        finish.put("id","new");engine.handle(obj("toolCall",tool));
        assertTrue(engine.ending);assertEquals(List.of("配送:true"),actions);
    }
    @Test public void bothEnginesUseFixedInstructionsWithoutReadingUserSettings(){
        String prompt=engine.instructions();
        assertEquals(prompt,new OpenAiRealtimeEngine(null,null,"陌生",new VoiceEngine.Selection(Config.OPENAI,"test","marin")).instructions());
        assertTrue(prompt.contains(SocketVoiceEngine.IDENTITY_RULE));
        assertTrue(prompt.contains("绝不冒充机主本人"));assertTrue(prompt.contains("绝不透露"));
    }
    @Test public void sentAudioProtectsGuideBeforeFirstServerTranscript()throws Exception{
        engine.handle(obj("serverContent",obj("turnComplete",true)));
        byte[] speech=pcmFrame(1800);
        for(int i=0;i<3;i++){engine.input(speech,speech.length);clock+=40;}
        assertTrue(sent.get(0).has("realtimeInput"));
        assertTrue(engine.guide("帮我问几点到"));
        JSONObject finish=obj("id","old","name","finish_call","args",obj("category","配送","note","已送达"));
        JSONObject tool=obj("toolCall",obj("functionCalls",new JSONArray().put(finish)));
        engine.handle(tool);
        assertTrue(actions.isEmpty());assertFalse(engine.ending);
        engine.handle(obj("serverContent",obj("interrupted",true)));
        engine.handle(obj("serverContent",obj("turnComplete",true)));
        finish.put("id","new");engine.handle(tool);
        assertEquals(List.of("配送:true"),actions);
    }
    private static byte[] pcmFrame(int amplitude){
        var pcm=java.nio.ByteBuffer.allocate(1920).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        for(int i=0;i<960;i++)pcm.putShort((short)(amplitude*Math.sin(i*Math.PI/48)));
        return pcm.array();
    }
    @Test public void continuousSilenceAndFloorNoisePermitGuidedHangup()throws Exception{
        engine.handle(obj("serverContent",obj("turnComplete",true)));
        for(int amplitude:new int[]{0,20,35,0}){
            byte[] quiet=pcmFrame(amplitude);engine.input(quiet,quiet.length);
        }
        assertEquals(4,sent.stream().filter(e->e.has("realtimeInput")).count());
        assertTrue(engine.guide("可以挂断了"));
        JSONObject finish=obj("id","new","name","finish_call","args",obj("category","其他","note","机主已收悉"));
        engine.handle(obj("toolCall",obj("functionCalls",new JSONArray().put(finish))));
        assertEquals(List.of("其他:true"),actions);assertTrue(engine.ending);
    }
    @Test public void setupCarriesVoiceTranscriptionsToolsAndHeaderCredential()throws Exception{
        var request=engine.request("local-test");
        assertEquals("local-test",request.header("x-goog-api-key"));assertNull(request.url().query());
        JSONObject s=GeminiLiveEngine.setup("models/example","Kore","rules").getJSONObject("setup");
        assertEquals("models/example",s.getString("model"));
        JSONObject gen=s.getJSONObject("generationConfig");
        assertEquals("AUDIO",gen.getJSONArray("responseModalities").getString(0));
        assertEquals("Kore",gen.getJSONObject("speechConfig").getJSONObject("voiceConfig").getJSONObject("prebuiltVoiceConfig").getString("voiceName"));
        assertTrue(s.has("inputAudioTranscription") && s.has("outputAudioTranscription"));
        assertEquals(2,s.getJSONArray("tools").getJSONObject(0).getJSONArray("functionDeclarations").length());
        engine.handle(obj("setupComplete",obj()));engine.handle(obj("setupComplete",obj()));assertEquals(1,ready);
    }
    private JSONObject content(String mime,byte[] pcm)throws Exception{
        return obj("serverContent",obj("modelTurn",obj("parts",new JSONArray().put(obj("inlineData",obj("mimeType",mime,
            "data",Base64.getEncoder().encodeToString(pcm)))))));
    }
    @Test public void nativeAndAlternativeRatesReachPlayback()throws Exception{
        byte[] data={1,0,2,0,3,0};
        engine.handle(content("audio/pcm;rate=24000",data));assertArrayEquals(data,audio);
        engine.handle(content("audio/pcm;rate=16000",data));assertEquals(8,audio.length);
    }
    @Test public void interruptionFlushesAndCaptionsSpanTurns()throws Exception{
        engine.handle(obj("serverContent",obj("inputTranscription",obj("text","外卖到了","finished",true))));
        engine.handle(obj("serverContent",obj("outputTranscription",obj("text","放门口"),"interrupted",true)));
        engine.handle(obj("serverContent",obj("inputTranscription",obj("text","好的"),"turnComplete",true)));
        assertEquals(1,interrupt);assertEquals("来电　外卖到了\n代接　放门口\n来电　好的",captions);
    }
    @Test public void cancelMatchingDeferredFinishResumesPlaybackAndTools()throws Exception{
        JSONObject call=obj("id","a","name","finish_call","args",obj("category","配送","note","已放门口"));
        engine.toolResponse(new JSONArray().put(call));
        engine.handle(obj("toolCallCancellation",obj("ids",new JSONArray().put("wrong"))));
        engine.handle(content("audio/pcm",new byte[]{1,0}));assertNull(audio);
        engine.handle(obj("toolCallCancellation",obj("ids",new JSONArray().put("a"))));
        engine.handle(content("audio/pcm",new byte[]{1,0}));assertArrayEquals(new byte[]{1,0},audio);
        engine.toolResponse(new JSONArray().put(call.put("id","new")));assertEquals(2,actions.size());
        end.sent=true;engine.handle(obj("toolCallCancellation",obj("ids",new JSONArray().put("new"))));
        assertTrue(engine.ending);
    }
    @Test public void lateInputSuffixSurvivesModelTurnCompletion()throws Exception{
        engine.handle(obj("serverContent",obj("inputTranscription",obj("text","请帮"))));
        engine.handle(obj("serverContent",obj("outputTranscription",obj("text","嗯"),"turnComplete",true)));
        engine.handle(obj("serverContent",obj("inputTranscription",obj("text","我转达","finished",true))));
        assertEquals("来电　请帮我转达\n代接　嗯",captions);
    }
    @Test public void unmarkedCallerFragmentsStayInTheirOwnTurn()throws Exception{
        engine.handle(obj("serverContent",obj("inputTranscription",obj("text","来"))));
        engine.handle(obj("serverContent",obj("inputTranscription",obj("text","电A"))));
        engine.handle(obj("serverContent",obj("outputTranscription",obj("text","回复B"))));
        engine.handle(obj("serverContent",obj("turnComplete",true)));
        engine.handle(obj("serverContent",obj("inputTranscription",obj("text","来电C"))));
        assertEquals("来电　来电A\n代接　回复B\n来电　来电C",captions);assertEquals("来电C",lastCaller);
        engine.handle(content("audio/pcm",new byte[]{1,0}));
        engine.handle(obj("serverContent",obj("inputTranscription",obj("text","下一句"))));
        assertEquals("下一句",lastCaller);
    }
    @Test public void oldTurnEndingDuringBargeInPreservesNegativeCallbackRequest()throws Exception{
        engine.handle(obj("serverContent",obj("outputTranscription",obj("text","Should they call you?"))));
        engine.handle(obj("serverContent",obj("inputTranscription",obj("text","please do not "))));
        engine.handle(obj("serverContent",obj("interrupted",true)));
        engine.handle(obj("serverContent",obj("turnComplete",true)));
        engine.handle(obj("serverContent",obj("inputTranscription",obj("text","call back"))));
        assertEquals("please do not call back",lastCaller);
        assertEquals("代接　Should they call you?\n来电　please do not call back",captions);
    }
    @Test public void cancelledNotesAndFinishLeaveOnlySurvivingCallInformation()throws Exception{
        loss.start("EOF",0);
        engine.dispatch("callback","record_intent",obj("category","熟人","note","请回电","callback",true));
        engine.dispatch("message","record_intent",obj("category","其他","note","只转达"));
        engine.dispatch("end","finish_call",obj("category","配送","note","已放门口"));
        engine.handle(obj("toolCallCancellation",obj("ids",new JSONArray().put("callback"))));
        assertTrue(engine.ending);assertFalse(notes.needsCallback);assertEquals("配送",notes.category);
        engine.handle(obj("toolCallCancellation",obj("ids",new JSONArray().put("end"))));
        assertFalse(engine.ending);assertEquals("其他",notes.category);assertEquals("只转达",notes.note);
        engine.handle(obj("toolCallCancellation",obj("ids",new JSONArray().put("message"))));
        assertEquals("",notes.category);assertEquals("",notes.note);assertFalse(notes.needsCallback);
    }
    @Test public void toolsValidateArgumentsReturnIdsAndHangUpOnce()throws Exception{
        JSONObject call=obj("id","1","name","record_intent","args",obj("category","熟人","note","请回电"));
        var reply=engine.toolResponse(new JSONArray().put(call)).getJSONObject("toolResponse").getJSONArray("functionResponses").getJSONObject(0);
        assertEquals("1",reply.getString("id"));assertEquals("record_intent",reply.getString("name"));
        call.put("name","finish_call").put("args",obj("category","营销","note","旧类别"));
        engine.handle(obj("toolCall",obj("functionCalls",new JSONArray().put(call))));
        call.put("args",obj("category","催收","note","对方盘问身份"));
        engine.handle(obj("toolCall",obj("functionCalls",new JSONArray().put(call).put(call))));
        assertEquals(List.of("熟人:false","催收:true"),actions);
    }
}

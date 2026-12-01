package local.jiexian.phone;

import java.util.ArrayList;
import java.util.List;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public final class RealtimeEventsTest {
    private final List<String> actions=new ArrayList<>();
    private String captions,accepted,rejected,commandError;
    private Boolean callbackRequest;
    private int toolSequence,commandRejections;
    private final PhoneService.CallOutcome outcome=new PhoneService.CallOutcome();
    private final SilenceMonitor silence=new SilenceMonitor();
    private long now;
    private final List<String> receipts=new ArrayList<>();
    private final List<JSONObject> sent=new ArrayList<>();
    private final List<Integer> clearsAtCreate=new ArrayList<>();
    private int played,cleared,backlog=40;
    private final OpenAiRealtimeEngine session=new OpenAiRealtimeEngine(null,new VoiceEngine.Events(){
        public void ready(){}
        public void guideAccepted(String words){accepted=words;outcome.acceptGuide(words);}
        public void guideRejected(String reason,String words){rejected=words;outcome.submittedDraft=null;}
        public void commandRejected(String why){commandError=why;commandRejections++;}
        public void silenceReceipt(String id,boolean ok){receipts.add(id+"/"+ok);silence.receipt(id,ok,now);}
        public void play(byte[] pcm){played+=pcm.length;}
        public void play(byte[] pcm,String source){play(pcm);silence.agentAudio(now,pcm,()->0,source);}
        public void transcriptActivity(boolean caller,String source){if(!caller)silence.agentWords(now,0,source);}
        public int pendingAudioMs(){return backlog;}
        public int interrupt(){cleared++;return backlog;}
        public void failed(String why){fail(why);}
        public void captions(String words,String lastCaller){captions=words;}
        public boolean tool(String id,String category,String note,boolean finish,Boolean callback){callbackRequest=callback;actions.add(category+"/"+finish+"/"+note);return true;}
    },"陌生",new VoiceEngine.Selection(Config.OPENAI,"test","marin")){@Override boolean send(JSONObject event){
            if("response.create".equals(event.optString("type")))clearsAtCreate.add(cleared);
            sent.add(event);return true;
        }
        @Override void postLiveContinuation(Runnable action){action.run();}
    };
    @org.junit.Before public void connected()throws Exception{deliver(SocketVoiceEngine.obj("type","session.updated"));}
    private JSONObject lastRequest()throws Exception{
        for(int i=sent.size()-1;i>=0;i--)if(sent.get(i).getString("type").equals("response.create"))return sent.get(i);
        throw new AssertionError("no explicit create");
    }
    private void begin(String id)throws Exception{
        session.speak("您好");created(id);
        sent.clear(); // Subsequent wire assertions start after the greeting handshake.
    }
    private void untagged(String id)throws Exception{
        deliver(SocketVoiceEngine.obj("type","response.created","response",SocketVoiceEngine.obj("id",id)));
    }
    private void deliver(JSONObject event)throws Exception {
        session.handle(event);
    }
    private void acknowledge(String type,int sentIndex)throws Exception{
        String id=sent.get(sentIndex).getJSONObject("item").getString("id");
        deliver(SocketVoiceEngine.obj("type",type,"item",SocketVoiceEngine.obj("id",id)));
    }
    private void greetingAudio()throws Exception{
        backlog=400;
        deliver(SocketVoiceEngine.obj("type","response.output_audio.delta","response_id","r","item_id","hello","delta",
                java.util.Base64.getEncoder().encodeToString(new byte[19200])));
        assertEquals(19200,played);
    }
    @Test public void historicalVadDoesNotCutGreetingButLiveVadTruncatesIt()throws Exception{
        begin("r");greetingAudio();
        var caller=new CallerAudio(silence,session);
        byte[] voice=new byte[1920],quiet=new byte[1920];
        java.util.Arrays.fill(voice,(byte)12);
        for(int i=0;i<31;i++)caller.capture(40L*i,i<25?voice:quiet,1920);
        caller.connect();
        int before=sent.size();
        // The historical VAD callback can also arrive after live capture has started.
        caller.capture(1240,quiet,quiet.length);
        deliver(SocketVoiceEngine.obj("type","input_audio_buffer.speech_started","audio_start_ms",0));
        assertEquals(0,cleared);assertEquals(before+1,sent.size());
        deliver(SocketVoiceEngine.obj("type","input_audio_buffer.speech_stopped"));
        for(int i=0;i<6;i++)caller.capture(1280+40L*i,quiet,1920);
        caller.capture(1520,voice,1920);
        deliver(SocketVoiceEngine.obj("type","input_audio_buffer.speech_started","audio_start_ms",1500));
        assertEquals(1,cleared);
        JSONObject cut=sent.get(sent.size()-1);
        assertEquals("conversation.item.truncate",cut.getString("type"));assertEquals("hello",cut.getString("item_id"));
    }
    private long sentCount(String type){
        return sent.stream().filter(e->type.equals(e.optString("type"))).count();
    }
    private void replaySpeech(int voiceMs,int quietMs){
        byte[] pcm=new byte[voiceMs*48];java.util.Arrays.fill(pcm,(byte)12);
        session.input(pcm,pcm.length,false);
        if(quietMs>0)session.input(new byte[quietMs*48],quietMs*48,false);
    }
    private void liveSpeech(int ms){
        byte[] pcm=new byte[ms*48];java.util.Arrays.fill(pcm,(byte)12);
        session.input(pcm,pcm.length,true);
    }
    @Test public void replayOnlyVadLeavesGeneratingGreetingIntact()throws Exception{
        begin("r");greetingAudio();replaySpeech(1000,240);
        deliver(SocketVoiceEngine.obj("type","input_audio_buffer.speech_started","audio_start_ms",0));
        assertEquals(0,cleared);assertEquals(0,sentCount("response.cancel"));assertEquals(0,sentCount("conversation.item.truncate"));
        deliver(SocketVoiceEngine.obj("type","response.output_audio.delta","response_id","r","item_id","hello","delta","AQI="));
        assertEquals(19202,played);
    }
    @Test public void paddedVadStartInReplayStillCancelsOnceForNewLiveVoice()throws Exception{
        begin("r");greetingAudio();replaySpeech(1120,120);
        session.input(new byte[1920],1920,true); // 160 ms quiet before the new live voice
        liveSpeech(40);
        deliver(SocketVoiceEngine.obj("type","input_audio_buffer.speech_started","audio_start_ms",980));
        liveSpeech(40);
        deliver(SocketVoiceEngine.obj("type","response.output_audio.delta","response_id","r","item_id","hello","delta","AQI="));
        assertEquals(19200,played);assertEquals(1,cleared);
        assertEquals(1,sentCount("response.cancel"));assertEquals(1,sentCount("conversation.item.truncate"));
    }
    @Test public void earlyVadAndLiveContinuationSuppressUnplayedGreetingEvenAfterStop()throws Exception{
        session.speak("您好");replaySpeech(200,0);
        deliver(SocketVoiceEngine.obj("type","input_audio_buffer.speech_started","audio_start_ms",0));
        liveSpeech(480);
        created("r");
        assertEquals(1,sentCount("response.cancel"));
        deliver(SocketVoiceEngine.obj("type","input_audio_buffer.speech_stopped"));
        deliver(SocketVoiceEngine.obj("type","response.output_audio.delta","response_id","r","item_id","hello","delta",
                java.util.Base64.getEncoder().encodeToString(new byte[19200])));
        assertEquals(0,played);assertEquals(0,cleared);assertEquals(0,sentCount("conversation.item.truncate"));
        assertEquals(1,sentCount("response.cancel"));
    }
    @Test public void earlyHistoricalVadFindsGreetingThatStartedBeforeLiveContinuation()throws Exception{
        session.speak("您好");replaySpeech(200,0);
        deliver(SocketVoiceEngine.obj("type","input_audio_buffer.speech_started","audio_start_ms",0));
        created("r");greetingAudio();liveSpeech(480);
        assertEquals(1,cleared);assertEquals(1,sentCount("response.cancel"));
        assertEquals(1,sentCount("conversation.item.truncate"));
    }
    @Test public void historicalSpeechStillInProgressWaitsForActualLiveSpeech()throws Exception{
        begin("r");greetingAudio();
        byte[] voice=new byte[1920];java.util.Arrays.fill(voice,(byte)12);
        session.input(voice,voice.length,false);
        deliver(SocketVoiceEngine.obj("type","input_audio_buffer.speech_started","audio_start_ms",0));
        assertEquals(0,cleared);
        session.input(voice,voice.length,true);
        assertEquals(0,cleared);
        session.input(voice,voice.length,true);
        assertEquals(1,cleared);
        assertEquals("conversation.item.truncate",sent.get(sent.size()-1).getString("type"));
    }
    @Test public void historicalStartIgnoresClickAndLaterVoiceButQuietNewStartInterrupts()throws Exception{
        begin("r");greetingAudio();replaySpeech(1000,240);
        liveSpeech(2);
        session.input(new byte[38*48],38*48,true);
        deliver(SocketVoiceEngine.obj("type","input_audio_buffer.speech_started","audio_start_ms",0));
        liveSpeech(80);
        assertEquals(0,cleared);assertEquals(0,sentCount("response.cancel"));
        deliver(SocketVoiceEngine.obj("type","input_audio_buffer.speech_stopped"));
        byte[] soft=new byte[1920];
        for(int i=0;i<soft.length;i+=2)soft[i]=8;
        session.input(soft,soft.length,true);
        deliver(SocketVoiceEngine.obj("type","input_audio_buffer.speech_started","audio_start_ms",1240));
        assertEquals(1,cleared);assertEquals(1,sentCount("conversation.item.truncate"));
    }
    private void created(String id)throws Exception{
        createdFromLastRequest(id);
    }
    private void agentCaption(String id,String value,boolean delta)throws Exception{
        deliver(SocketVoiceEngine.obj("type","response.output_audio_transcript."+(delta?"delta":"done"),
                "response_id",id,"item_id","item-"+id,delta?"delta":"transcript",value));
    }
    @Test public void cancelledUnplayedReplyDropsCaptionsAndRejectsLateCompletedTool()throws Exception{
        begin("r");
        agentCaption("r","好的",true);
        deliver(SocketVoiceEngine.obj("type","input_audio_buffer.speech_started"));
        assertEquals(1,sentCount("response.cancel"));
        agentCaption("r","我会回电",true);
        JSONObject late=call("finish_call","配送","completed");
        late.getJSONObject("response").put("id","r");deliver(late);
        agentCaption("r","好的我会回电",false);
        assertTrue(captions==null || captions.isEmpty());assertEquals(0,played);
        assertTrue(actions.isEmpty());assertFalse(session.ending);
        JSONObject result=sent.get(sent.size()-1).getJSONObject("item");
        assertEquals("sample-1",result.getString("call_id"));
        assertEquals("回复已被来电人实时插话取消",result.getString("output"));
    }
    @Test public void partiallyPlayedGuideKeepsOnlyPreInterruptionTranscriptAndDoesNotRetry()throws Exception{
        session.guide("问几点到");acknowledge("conversation.item.created",0);created("r");
        backlog=20; // 40 ms queued, 20 ms already heard.
        queue40ms("r");
        agentCaption("r","请问",true);
        deliver(SocketVoiceEngine.obj("type","input_audio_buffer.speech_started"));
        agentCaption("r","几点",true);agentCaption("r","请问几点到",false);
        deliver(SocketVoiceEngine.obj("type","response.done","response",SocketVoiceEngine.obj("id","r","status","cancelled")));
        deliver(SocketVoiceEngine.obj("type","input_audio_buffer.speech_stopped"));
        assertEquals("机主指导　问几点到\n代接　请问",captions);assertEquals("false",lastRequest().getJSONObject("response").getJSONObject("metadata").getString("guide_reply"));
    }
    @Test public void unplayedInterruptedGuideGetsExactlyOneFallbackAfterCallerStops()throws Exception{
        session.guide("问几点到");acknowledge("conversation.item.created",0);created("first");
        deliver(SocketVoiceEngine.obj("type","input_audio_buffer.speech_started"));
        deliver(SocketVoiceEngine.obj("type","response.done","response",SocketVoiceEngine.obj("id","first","status","completed")));
        assertEquals(1,sentCount("response.create"));
        deliver(SocketVoiceEngine.obj("type","input_audio_buffer.speech_stopped"));
        assertEquals(2,sentCount("response.create"));
    }
    @Test public void serverCancelledUnplayedGuideIsRetriedWithoutAnotherGuideMessage()throws Exception{
        session.guide("问几点到");acknowledge("conversation.item.created",0);created("first");
        deliver(SocketVoiceEngine.obj("type","response.done","response",SocketVoiceEngine.obj("id","first","status","cancelled")));
        assertEquals(2,sentCount("response.create"));assertEquals(1,sentCount("conversation.item.create"));
    }
    @Test public void lateRetryUsesItsOwnGuideGeneration()throws Exception{
        session.guide("说完就挂");acknowledge("conversation.item.created",0);
        JSONObject first=sent.get(1).getJSONObject("response").getJSONObject("metadata");
        assertEquals("1",first.get("guide_generation"));
        deliver(SocketVoiceEngine.obj("type","response.created","response",SocketVoiceEngine.obj("id","first","metadata",first)));
        deliver(SocketVoiceEngine.obj("type","input_audio_buffer.speech_started"));
        deliver(SocketVoiceEngine.obj("type","response.done","response",SocketVoiceEngine.obj("id","first","status","cancelled")));
        deliver(SocketVoiceEngine.obj("type","input_audio_buffer.speech_stopped"));
        JSONObject retry=sent.get(sent.size()-1).getJSONObject("response").getJSONObject("metadata");
        session.guide("先别挂");acknowledge("conversation.item.created",sent.size()-1);
        deliver(SocketVoiceEngine.obj("type","response.created","response",SocketVoiceEngine.obj("id","old-retry","metadata",retry)));
        assertTrue(session.silencePausedForGuide());
        JSONObject late=call("finish_call","配送","completed");
        late.getJSONObject("response").put("id","old-retry");deliver(late);
        assertTrue(actions.isEmpty());assertFalse(session.ending);
        JSONObject latest=sent.get(sent.size()-1).getJSONObject("response").getJSONObject("metadata");
        assertEquals("2",latest.get("guide_generation"));
        deliver(SocketVoiceEngine.obj("type","response.created","response",SocketVoiceEngine.obj("id","new","metadata",latest)));
        assertTrue(session.silencePausedForGuide());backlog=0;queue40ms("new");assertFalse(session.silencePausedForGuide());
    }
    @Test public void subMillisecondGuideIsRetractedAndAnsweredAgainAfterVad()throws Exception{
        session.guide("问几点到");acknowledge("conversation.item.created",0);created("buffered");
        deliver(SocketVoiceEngine.obj("type","response.output_audio.delta","response_id","buffered","item_id","item-buffered",
                "delta",java.util.Base64.getEncoder().encodeToString(new byte[4096])));
        agentCaption("buffered","请问",true);
        backlog=85;
        deliver(SocketVoiceEngine.obj("type","input_audio_buffer.speech_started"));
        assertEquals(0,sent.get(sent.size()-1).getInt("audio_end_ms"));
        agentCaption("buffered","请问几点到",false);
        assertEquals("机主指导　问几点到",captions);
        deliver(SocketVoiceEngine.obj("type","response.done","response",SocketVoiceEngine.obj("id","buffered","status","cancelled")));
        deliver(SocketVoiceEngine.obj("type","input_audio_buffer.speech_stopped"));
        assertEquals(2,sentCount("response.create"));
    }
    @Test public void subMillisecondSilenceCheckIsNotAnUnansweredPrompt()throws Exception{
        deliver(SocketVoiceEngine.obj("type","session.updated"));now=10000;
        silence.shouldHangUp(now,false,n->{assertTrue(session.promptSilence(n));return session.silenceCommand();});
        JSONObject metadata=sent.get(1).getJSONObject("response").getJSONObject("metadata");
        deliver(SocketVoiceEngine.obj("type","response.created","response",SocketVoiceEngine.obj("id","check","metadata",metadata)));
        byte[] voice=new byte[4096];java.util.Arrays.fill(voice,(byte)12);
        deliver(SocketVoiceEngine.obj("type","response.output_audio.delta","response_id","check","item_id","question",
                "delta",java.util.Base64.getEncoder().encodeToString(voice)));
        backlog=85;deliver(SocketVoiceEngine.obj("type","input_audio_buffer.speech_started"));
        deliver(SocketVoiceEngine.obj("type","response.done","response",SocketVoiceEngine.obj("id","check","status","cancelled")));
        assertEquals(List.of("silence-response-1/true","silence-response-1/false"),receipts);
        List<Integer> next=new ArrayList<>();
        assertFalse(silence.shouldHangUp(now+10000,false,n->{next.add(n);return null;}));
        assertEquals(List.of(1),next);
    }
    @Test public void historicalStartCannotJumpAQuietBreakToAnotherUtterance()throws Exception{
        begin("r");greetingAudio();
        replaySpeech(360,180);replaySpeech(700,0);
        session.input(new byte[40*48],40*48,true);liveSpeech(60);
        deliver(SocketVoiceEngine.obj("type","input_audio_buffer.speech_started","audio_start_ms",0));
        assertEquals(0,cleared);assertEquals(0,sentCount("response.cancel"));
        deliver(SocketVoiceEngine.obj("type","input_audio_buffer.speech_stopped"));
        deliver(SocketVoiceEngine.obj("type","input_audio_buffer.speech_started","audio_start_ms",540));
        assertEquals(1,cleared);
    }
    @Test public void nineQuietFramesAlsoBreakAPaddedStartNearTheBoundary()throws Exception{
        begin("r");greetingAudio();replaySpeech(1000,240);
        session.input(new byte[1920],1920,true);liveSpeech(80);
        deliver(SocketVoiceEngine.obj("type","input_audio_buffer.speech_started","audio_start_ms",980));
        assertEquals(0,cleared);assertEquals(0,sentCount("response.cancel"));
    }
    private void queue40ms(String response)throws Exception{
        byte[] voice=new byte[1920];java.util.Arrays.fill(voice,(byte)12);
        deliver(SocketVoiceEngine.obj("type","response.output_audio.delta","response_id",response,"item_id","item-"+response,
                "delta",java.util.Base64.getEncoder().encodeToString(voice)));
    }
    private void complete(String response)throws Exception{
        deliver(SocketVoiceEngine.obj("type","response.done","response",SocketVoiceEngine.obj("id",response,"status","completed")));
    }
    @Test public void rejectedGuideCannotReleaseAnInterruptedDeferredFinish()throws Exception{
        begin("old");session.guide("先问一下");
        JSONObject done=call("finish_call","配送","completed");done.getJSONObject("response").put("id","old");deliver(done);
        deliver(SocketVoiceEngine.obj("type","input_audio_buffer.speech_started"));
        deliver(SocketVoiceEngine.obj("type","error","error",SocketVoiceEngine.obj("event_id","guide-1","code","invalid_value")));
        assertTrue(actions.isEmpty());assertFalse(session.ending);
        assertEquals("回复已被来电人实时插话取消",sent.get(sent.size()-1).getJSONObject("item").getString("output"));
    }
    @Test public void obsoleteGuideAndItsLateRetryCannotSpeakCaptionOrRecord()throws Exception{
        session.guide("问取件码");acknowledge("conversation.item.created",0);
        JSONObject metadata=sent.get(1).getJSONObject("response").getJSONObject("metadata");
        created("old");queue40ms("old");agentCaption("old","取件码",true);
        session.guide("先别问");acknowledge("conversation.item.created",sent.size()-1);
        assertEquals(1,cleared);assertEquals(1,sentCount("response.cancel"));
        for(String id:List.of("old","retry")){
            if(id.equals("retry"))deliver(SocketVoiceEngine.obj("type","response.created","response",SocketVoiceEngine.obj("id",id,"metadata",metadata)));
            queue40ms(id);agentCaption(id,"过期字幕",false);
            JSONObject late=call("record_intent","配送","completed");
            late.getJSONObject("response").put("id",id);deliver(late);
        }
        assertEquals(1920,played);assertTrue(actions.isEmpty());
        assertEquals("机主指导　问取件码\n机主指导　先别问",captions);
        assertEquals(2,sentCount("response.cancel"));
    }
    @Test public void singleInterruptRetractsBothQueuedResponsesAndRestoresEarlierGuide()throws Exception{
        session.guide("问几点到");acknowledge("conversation.item.created",0);
        for(String id:List.of("guide","next")){
            if(id.equals("next"))session.speak("继续");
            created(id);queue40ms(id);agentCaption(id,"等一下",true);complete(id);
        }
        backlog=80;deliver(SocketVoiceEngine.obj("type","input_audio_buffer.speech_started"));
        assertEquals(1,cleared);assertEquals(2,sentCount("conversation.item.truncate"));
        for(JSONObject event:sent)if(event.optString("type").equals("conversation.item.truncate"))assertEquals(0,event.getInt("audio_end_ms"));
        agentCaption("guide","迟到字幕",false);agentCaption("next","晚到",true);
        assertEquals("机主指导　问几点到",captions);
        deliver(SocketVoiceEngine.obj("type","input_audio_buffer.speech_stopped"));
        assertEquals(3,sentCount("response.create"));
    }
    @Test public void globalWatermarkCutsEachItemAtItsOwnPlaybackPosition()throws Exception{
        for(String id:List.of("one","two","three")){
            session.speak("继续");created(id);queue40ms(id);agentCaption(id,id,true);complete(id);
        }
        backlog=60;deliver(SocketVoiceEngine.obj("type","input_audio_buffer.speech_started"));
        assertEquals("代接　one\n代接　two",captions);
        List<String> cuts=new ArrayList<>();
        for(JSONObject event:sent)if(event.optString("type").equals("conversation.item.truncate"))
            cuts.add(event.getString("item_id")+"/"+event.getInt("audio_end_ms"));
        assertEquals(List.of("item-two/20","item-three/0"),cuts);
    }
    @Test public void paddedSilenceCanLeadIntoTheFirstRealLiveRun()throws Exception{
        begin("r");greetingAudio();replaySpeech(0,1240);
        session.input(new byte[40*48],40*48,true);
        deliver(SocketVoiceEngine.obj("type","input_audio_buffer.speech_started","audio_start_ms",980));
        liveSpeech(40);assertEquals(0,cleared);
        liveSpeech(200);assertEquals(1,cleared);
    }
    @Test public void threeIsolatedClicksNeverFormLiveSpeech()throws Exception{
        begin("r");greetingAudio();replaySpeech(1000,0);
        deliver(SocketVoiceEngine.obj("type","input_audio_buffer.speech_started","audio_start_ms",980));
        for(int i=0;i<3;i++){liveSpeech(2);session.input(new byte[38*48],38*48,true);}
        assertEquals(0,cleared);assertEquals(0,sentCount("response.cancel"));
    }
    @Test public void toolContinuationKeepsItsGenerationWhenANewerGuideIsAccepted()throws Exception{
        session.guide("问取件码");acknowledge("conversation.item.created",0);created("first");
        JSONObject note=call("record_intent","配送","completed");
        note.getJSONObject("response").put("id","first");deliver(note);
        JSONObject continuation=sent.get(sent.size()-1).getJSONObject("response").getJSONObject("metadata");
        assertEquals("1",continuation.get("guide_generation"));
        session.guide("先不问了");acknowledge("conversation.item.created",sent.size()-1);
        deliver(SocketVoiceEngine.obj("type","response.created","response",SocketVoiceEngine.obj("id","old-continuation","metadata",continuation)));
        queue40ms("old-continuation");agentCaption("old-continuation","旧问题",true);
        JSONObject finish=call("finish_call","配送","completed");finish.getJSONObject("response").put("id","old-continuation");deliver(finish);
        assertEquals(0,played);assertFalse(captions.contains("旧问题"));assertFalse(session.ending);
        assertEquals(List.of("配送/false/对方自述的来意"),actions);
        assertEquals("2",sent.get(sent.size()-1).getJSONObject("response").getJSONObject("metadata").getString("guide_generation"));
    }
    private void foreignResponseDuringGuide(boolean foreignFirst)throws Exception{
        session.guide("问几点到");acknowledge("conversation.item.created",0);
        JSONObject tag=lastRequest().getJSONObject("response").getJSONObject("metadata");
        if(foreignFirst)untagged("foreign");
        deliver(SocketVoiceEngine.obj("type","response.created","response",SocketVoiceEngine.obj("id","guided","metadata",tag)));
        if(!foreignFirst)untagged("foreign");
        queue40ms("foreign");agentCaption("foreign","重复",true);
        JSONObject finish=call("finish_call","配送","completed");finish.getJSONObject("response").put("id","foreign");deliver(finish);
        assertFalse(session.ending);assertTrue(actions.isEmpty());
        backlog=0;queue40ms("guided");agentCaption("guided","几点到",true);complete("guided");
        assertEquals(1920,played);assertEquals("机主指导　问几点到\n代接　几点到",captions);
        assertEquals(1,sentCount("response.create"));assertEquals(1,sentCount("response.cancel"));
    }
    @Test public void untaggedBeforeTaggedCannotConsumeGuide()throws Exception{foreignResponseDuringGuide(true);}
    @Test public void untaggedAfterTaggedCannotRepeatGuide()throws Exception{foreignResponseDuringGuide(false);}
    private void createdFromLastRequest(String id)throws Exception{
        JSONObject metadata=lastRequest().getJSONObject("response").getJSONObject("metadata");
        deliver(SocketVoiceEngine.obj("type","response.created","response",SocketVoiceEngine.obj("id",id,"metadata",metadata)));
    }
    private void lateVadAfterNewGuide(String boundary)throws Exception{
        session.guide("先记录");acknowledge("conversation.item.created",0);
        JSONObject first=lastRequest().getJSONObject("response").getJSONObject("metadata");
        deliver(SocketVoiceEngine.obj("type","input_audio_buffer.speech_started","item_id","A"));
        deliver(SocketVoiceEngine.obj("type",boundary,"item_id","A"));
        session.guide("再问几点到");acknowledge("conversation.item.created",sent.size()-1);
        deliver(SocketVoiceEngine.obj("type","input_audio_buffer.speech_started","item_id","B"));
        deliver(SocketVoiceEngine.obj("type","response.created","response",SocketVoiceEngine.obj("id","old","metadata",first)));
        queue40ms("old");agentCaption("old","过时答复",true);
        JSONObject finish=call("finish_call","配送","completed");finish.getJSONObject("response").put("id","old");deliver(finish);
        assertTrue(session.silencePausedForGuide());assertTrue(actions.isEmpty());assertEquals(1,sentCount("response.create"));
        deliver(SocketVoiceEngine.obj("type","input_audio_buffer.committed","item_id","B"));
        assertEquals("2",lastRequest().getJSONObject("response").getJSONObject("metadata").getString("guide_generation"));
        created("second");queue40ms("second");agentCaption("second","几点到",true);
        assertEquals(2,sentCount("response.create"));assertEquals(1920,played);assertFalse(captions.contains("过时答复"));
    }
    @Test public void twoCommitsCannotRetagPendingCreate()throws Exception{
        lateVadAfterNewGuide("input_audio_buffer.committed");
    }
    @Test public void stoppedTurnCannotRetagPendingCreate()throws Exception{
        lateVadAfterNewGuide("input_audio_buffer.speech_stopped");
    }
    @Test public void unheardToolContinuationRestoresItsGuidesSpokenReply()throws Exception{
        session.guide("先记录再问几点到");acknowledge("conversation.item.created",0);createdFromLastRequest("tool-only");
        JSONObject note=call("record_intent","配送","completed");
        note.getJSONObject("response").put("id","tool-only");deliver(note);
        createdFromLastRequest("follow-up");queue40ms("follow-up");agentCaption("follow-up","几点到",true);
        backlog=40;deliver(SocketVoiceEngine.obj("type","input_audio_buffer.speech_started"));
        assertEquals(0,sent.get(sent.size()-1).getInt("audio_end_ms"));
        assertFalse(captions.contains("代接　"));complete("follow-up");
        deliver(SocketVoiceEngine.obj("type","input_audio_buffer.committed","item_id","caller"));
        assertEquals(3,sentCount("response.create"));
        createdFromLastRequest("retry");agentCaption("retry","几点能到",true);queue40ms("retry");
        assertEquals(3840,played);assertTrue(captions.endsWith("代接　几点能到"));
        assertEquals(List.of("配送/false/对方自述的来意"),actions);
    }
    @Test public void audibleGuideSurvivesTailCutAndStillRejectsLateFallback()throws Exception{
        deliver(SocketVoiceEngine.obj("type","input_audio_buffer.speech_started"));
        session.guide("问几点到");acknowledge("conversation.item.created",0);
        deliver(SocketVoiceEngine.obj("type","input_audio_buffer.committed","item_id","first-turn"));
        
        JSONObject fallback=sent.get(sent.size()-1).getJSONObject("response").getJSONObject("metadata");
        created("vad");for(int i=0;i<10;i++)queue40ms("vad");
        agentCaption("vad","几点能到",true);
        backlog=40;deliver(SocketVoiceEngine.obj("type","input_audio_buffer.speech_started"));
        assertEquals(360,sent.get(sent.size()-1).getInt("audio_end_ms"));complete("vad");
        deliver(SocketVoiceEngine.obj("type","input_audio_buffer.committed","item_id","next-turn"));
        deliver(SocketVoiceEngine.obj("type","response.created","response",SocketVoiceEngine.obj("id","late-fallback","metadata",fallback)));
        assertEquals("late-fallback",sent.get(sent.size()-1).getString("response_id"));
        queue40ms("late-fallback");agentCaption("late-fallback","重复",true);complete("late-fallback");
        assertEquals(19200,played);assertFalse(session.silencePausedForGuide());assertFalse(captions.contains("重复"));
        created("next-answer");queue40ms("next-answer");assertEquals(21120,played);
    }
    @Test public void turnArrivingWhileCreateIsInFlightGetsOneSubsequentReply()throws Exception{
        deliver(SocketVoiceEngine.obj("type","input_audio_buffer.committed","item_id","A"));
        JSONObject first=lastRequest();created("a");
        deliver(SocketVoiceEngine.obj("type","input_audio_buffer.committed","item_id","B"));
        complete("a");JSONObject second=lastRequest();
        deliver(SocketVoiceEngine.obj("type","input_audio_buffer.committed","item_id","C"));
        created("b");complete("b");JSONObject third=lastRequest();
        for(JSONObject request:List.of(first,second,third)){
            JSONObject metadata=request.getJSONObject("response").getJSONObject("metadata");
            assertEquals(request.getString("event_id"),metadata.getString("reply_id"));
            assertEquals("0",metadata.getString("guide_generation"));assertEquals("false",metadata.getString("guide_reply"));
        }
        assertNotEquals(first.getString("event_id"),second.getString("event_id"));
        assertNotEquals(second.getString("event_id"),third.getString("event_id"));
        created("c");complete("c");
        deliver(SocketVoiceEngine.obj("type","input_audio_buffer.committed","item_id","C"));
        assertEquals(3,sentCount("response.create"));
    }
    @Test public void incorrectEchoedGenerationCannotPlayOrExecuteTools()throws Exception{
        session.guide("确认时间");acknowledge("conversation.item.created",0);
        JSONObject bad=new JSONObject(lastRequest().getJSONObject("response").getJSONObject("metadata").toString());
        bad.put("guide_generation","0");
        deliver(SocketVoiceEngine.obj("type","response.created","response",SocketVoiceEngine.obj("id","wrong","metadata",bad)));
        queue40ms("wrong");agentCaption("wrong","错误回执",true);
        JSONObject finish=call("finish_call","熟人","completed");finish.getJSONObject("response").put("id","wrong");deliver(finish);
        assertEquals(0,played);assertTrue(actions.isEmpty());assertFalse(captions.contains("错误回执"));
        created("correct");backlog=0;queue40ms("correct");complete("correct");
        assertEquals(2,sentCount("response.create"));assertFalse(session.silencePausedForGuide());
    }
    @Test public void completedHistoricalUtteranceDoesNotQueueAnotherGreeting()throws Exception{
        begin("hello");replaySpeech(1000,240);
        deliver(SocketVoiceEngine.obj("type","input_audio_buffer.speech_started","item_id","history","audio_start_ms",0));
        deliver(SocketVoiceEngine.obj("type","input_audio_buffer.speech_stopped","item_id","history"));
        deliver(SocketVoiceEngine.obj("type","input_audio_buffer.committed","item_id","history"));
        complete("hello");assertEquals(0,sentCount("response.create"));assertEquals(0,sentCount("response.cancel"));
    }
    private void quietLiveQuestion(boolean withEndPosition)throws Exception{
        begin("r");greetingAudio();replaySpeech(0,1240);
        byte[] quietVoice=new byte[600*48];
        for(int i=0;i<quietVoice.length;i+=2)quietVoice[i]=8;
        session.input(quietVoice,quietVoice.length,true);
        deliver(SocketVoiceEngine.obj("type","input_audio_buffer.speech_started","item_id","caller","audio_start_ms",980));
        JSONObject stop=SocketVoiceEngine.obj("type","input_audio_buffer.speech_stopped","item_id","caller");
        if(withEndPosition)stop.put("audio_end_ms",1840);
        deliver(stop);complete("r");
        assertEquals(withEndPosition?1:0,sentCount("response.create"));
        deliver(SocketVoiceEngine.obj("type","input_audio_buffer.committed","item_id","caller"));
        deliver(SocketVoiceEngine.obj("type","conversation.item.input_audio_transcription.delta","item_id","caller","delta"," "));
        assertEquals(withEndPosition?1:0,sentCount("response.create"));
        deliver(SocketVoiceEngine.obj("type","conversation.item.input_audio_transcription.delta","item_id","caller","delta","请问几点到？"));
        assertEquals(1,sentCount("response.create"));
        created("answer");complete("answer");
        deliver(SocketVoiceEngine.obj("type","conversation.item.input_audio_transcription.completed","item_id","caller","transcript","请问几点到？"));
        assertTrue(captions.contains("请问几点到？"));
        assertEquals(1,sentCount("response.create"));assertEquals(0,cleared);
    }
    @Test public void paddedQuietTurnRepliesFromEndPositionWithoutCuttingGreeting()throws Exception{
        quietLiveQuestion(true);
    }
    @Test public void committedQuietTurnWithMissingEndRepliesOnceFromTranscript()throws Exception{
        quietLiveQuestion(false);
    }
    private void confirmGuide()throws Exception{
        assertTrue(session.guide("问几点到"));acknowledge("conversation.item.created",sent.size()-1);
    }
    private void assertSilenceResumes(String reason)throws Exception{
        assertTrue(commandError.contains(reason));
        assertFalse(session.awaitingGuideAck());assertFalse(session.silencePausedForGuide());
        assertEquals(1,sentCount("response.create"));
        now=60_000;
        assertFalse(silence.shouldHangUp(now,session.silencePausedForGuide(),attempt->{
            assertEquals(1,attempt);assertTrue(session.promptSilence(attempt));return session.silenceCommand();
        }));
        assertEquals(2,sentCount("response.create"));
    }
    @Test public void terminalGuideCreateRejectionReleasesSilence()throws Exception{
        confirmGuide();
        deliver(SocketVoiceEngine.obj("type","error","error",SocketVoiceEngine.obj("event_id",lastRequest().getString("event_id"),"code","invalid_value")));
        assertSilenceResumes("invalid_value");
    }
    @Test public void failedGuideResponseReleasesSilence()throws Exception{
        confirmGuide();created("guide");
        deliver(SocketVoiceEngine.obj("type","response.done","response",SocketVoiceEngine.obj("id","guide","status","failed",
                "status_details",SocketVoiceEngine.obj("error",SocketVoiceEngine.obj("code","server_error")))));
        assertSilenceResumes("server_error");
    }
    @Test public void restrictedGuideStopsRetryingAndPreservesNewerCallerTurn()throws Exception{
        for(String reason:List.of("content_filter","max_output_tokens","incomplete")){
            confirmGuide();created(reason);
            boolean newer=reason.equals("max_output_tokens");
            if(newer)deliver(SocketVoiceEngine.obj("type","input_audio_buffer.committed","item_id","newer"));
            long count=sentCount("response.create");
            JSONObject terminal=SocketVoiceEngine.obj("id",reason,"status","incomplete");
            if(!reason.equals("incomplete"))terminal.put("status_details",SocketVoiceEngine.obj("reason",reason));
            deliver(SocketVoiceEngine.obj("type","response.done","response",terminal));
            assertEquals("指导回复受限未完成 · "+reason,commandError);
            assertFalse(session.silencePausedForGuide());
            assertEquals(count+(newer?1:0),sentCount("response.create"));
            if(newer){
                assertEquals("false",lastRequest().getJSONObject("response").getJSONObject("metadata").getString("guide_reply"));
                created("new-answer");complete("new-answer");
            }
        }
    }
    private void interruptPromptAfterIntro(int introBytes,int queuedMs,int expectedNextAttempt)throws Exception{
        now=10000;
        silence.shouldHangUp(now,false,n->{assertTrue(session.promptSilence(n));return session.silenceCommand();});
        String command=session.silenceCommand();created("prompt");
        byte[] pcm=new byte[140*48];
        java.util.Arrays.fill(pcm,introBytes,pcm.length,(byte)12);
        int split=introBytes+1; // Split the first active PCM16 sample across packets.
        for(byte[] part:List.of(java.util.Arrays.copyOf(pcm,split),java.util.Arrays.copyOfRange(pcm,split,pcm.length))){
            deliver(SocketVoiceEngine.obj("type","response.output_audio.delta","response_id","prompt","item_id","question","delta",
                    java.util.Base64.getEncoder().encodeToString(part)));
        }
        complete("prompt");backlog=queuedMs;confirmGuide();
        assertEquals(expectedNextAttempt==1?List.of(command+"/true",command+"/false"):List.of(command+"/true"),receipts);
        silence.abandon(now); // PhoneService.acceptGuide
        List<Integer> attempts=new ArrayList<>();
        assertFalse(silence.shouldHangUp(now+10000,false,n->{attempts.add(n);return null;}));
        assertEquals(List.of(expectedNextAttempt),attempts);
    }
    @Test public void guideClearsAllVoicedPromptBytesAfterAudibleSilentIntro()throws Exception{
        interruptPromptAfterIntro(100*48,40,1);
    }
    @Test public void guideKeepsPromptCountAfterOneAudibleVoicedMillisecond()throws Exception{
        interruptPromptAfterIntro(100*48,39,2);
    }
    @Test public void cutoffAtFirstActiveSampleInsideVoicedFrameRevokesPrompt()throws Exception{
        interruptPromptAfterIntro(112*48,28,1);
    }
    @Test public void oneExtraSilentSampleLeavesLessThanOneAudibleMillisecond()throws Exception{
        interruptPromptAfterIntro(112*48+2,27,1);
    }
    @Test public void historicalEndRemainsBoundToItemWhenTranscriptArrivesAfterOpeningLine()throws Exception{
        begin("hello");replaySpeech(800,440);
        deliver(SocketVoiceEngine.obj("type","input_audio_buffer.speech_started","item_id","past","audio_start_ms",0));
        deliver(SocketVoiceEngine.obj("type","input_audio_buffer.speech_stopped","item_id","past","audio_end_ms",800));
        deliver(SocketVoiceEngine.obj("type","input_audio_buffer.committed","item_id","past"));
        complete("hello");
        session.input(new byte[40*48],40*48,true);
        deliver(SocketVoiceEngine.obj("type","conversation.item.input_audio_transcription.delta","item_id","past","delta","您好"));
        deliver(SocketVoiceEngine.obj("type","conversation.item.input_audio_transcription.completed","item_id","past","transcript","您好"));
        assertTrue(captions.contains("来电　您好"));assertEquals(0,sentCount("response.create"));
    }
    private void silentGuideFailure(int polls)throws Exception{
        confirmGuide();created("silent");backlog=0;
        deliver(SocketVoiceEngine.obj("type","response.output_audio.delta","response_id","silent","item_id","silent-item",
                "delta",java.util.Base64.getEncoder().encodeToString(new byte[320*48])));
        for(int i=0;i<polls;i++){
            assertFalse(session.awaitingGuideAck());
            assertTrue(session.silencePausedForGuide());
        }
        JSONObject terminal=SocketVoiceEngine.obj("type","response.done","response",SocketVoiceEngine.obj("id","silent","status","failed",
                "status_details",SocketVoiceEngine.obj("error",SocketVoiceEngine.obj("code","server_error"))));
        deliver(terminal);deliver(terminal);
        assertEquals(1,commandRejections);assertEquals("本次指导回复生成失败 · server_error",commandError);
        assertSilenceResumes("server_error");
    }
    @Test public void silentGuideFailureReportsOnceWithoutPolling()throws Exception{silentGuideFailure(0);}
    @Test public void silentGuideFailureReportsOnceAfterRepeatedPolling()throws Exception{silentGuideFailure(1000);}
    private void guidePcm(String response,byte[] pcm)throws Exception{
        deliver(SocketVoiceEngine.obj("type","response.output_audio.delta","response_id",response,"item_id","item-"+response,
                "delta",java.util.Base64.getEncoder().encodeToString(pcm)));
    }
    private void completedQuietGuide(boolean shortPulse)throws Exception{
        confirmGuide();created("quiet");
        byte[] pcm=new byte[320*48];
        if(shortPulse)java.util.Arrays.fill(pcm,pcm.length-24,pcm.length,(byte)100);
        guidePcm("quiet",pcm);complete("quiet");
        assertFalse(session.silencePausedForGuide());
        backlog=0;now=60_000;
        assertFalse(silence.shouldHangUp(now,session.silencePausedForGuide(),attempt->{
            assertEquals(1,attempt);assertTrue(session.promptSilence(attempt));return session.silenceCommand();
        }));
        assertEquals(2,sentCount("response.create"));
        assertTrue(lastRequest().getJSONObject("response").getJSONObject("metadata").has("silence_command"));
    }
    @Test public void completedAllZeroGuideSettlesAndAllowsNextSilenceCheck()throws Exception{completedQuietGuide(false);}
    @Test public void completedHalfMillisecondGuideSettlesAfterQueueDrains()throws Exception{completedQuietGuide(true);}
    @Test public void bargeInAfterOnlySilentIntroRetractsCaptionBeforeGuideRetry()throws Exception{
        confirmGuide();created("first");
        byte[] pcm=new byte[140*48];java.util.Arrays.fill(pcm,112*48,pcm.length,(byte)12);
        guidePcm("first",pcm);agentCaption("first","您几点到？",true);
        backlog=28;
        deliver(SocketVoiceEngine.obj("type","input_audio_buffer.speech_started"));
        assertEquals(112,sent.get(sent.size()-1).getInt("audio_end_ms"));
        assertFalse(captions.contains("您几点到？"));
        complete("first");deliver(SocketVoiceEngine.obj("type","input_audio_buffer.committed","item_id","caller"));
        assertEquals(2,sentCount("response.create"));
        assertEquals("true",lastRequest().getJSONObject("response").getJSONObject("metadata").getString("guide_reply"));
        created("retry");queue40ms("retry");agentCaption("retry","您几点到？",true);complete("retry");
        assertEquals("机主指导　问几点到\n代接　您几点到？",captions);
    }
    private void serverCancelsQueuedGuide(int pendingMs)throws Exception{
        confirmGuide();created("server-cut");
        byte[] pcm=new byte[100*48];java.util.Arrays.fill(pcm,(byte)12);
        guidePcm("server-cut",pcm);agentCaption("server-cut","几点到",true);backlog=pendingMs;
        JSONObject cancelled=SocketVoiceEngine.obj("type","response.done","response",SocketVoiceEngine.obj("id","server-cut","status","cancelled"));
        deliver(cancelled);deliver(cancelled);
        assertEquals(1,cleared);assertEquals(0,sentCount("response.cancel"));
        assertEquals(1,sentCount("conversation.item.truncate"));
        assertEquals(pendingMs<100,captions.contains("代接　几点到"));
        assertEquals(pendingMs==100?List.of(0,1):List.of(0),clearsAtCreate);
        assertEquals(pendingMs==100,session.silencePausedForGuide());
    }
    @Test public void serverCancellationDropsQueuedVoiceBeforeOneRetry()throws Exception{serverCancelsQueuedGuide(100);}
    @Test public void serverCancellationKeepsAudibleGuideWithoutRetry()throws Exception{serverCancelsQueuedGuide(80);}
    @Test public void silencePromptWaitsForIdleVadAndCreatesOneUncaptionedReply()throws Exception{
        session.ready=false;assertFalse(session.promptSilence(1));
        deliver(SocketVoiceEngine.obj("type","session.updated"));
        deliver(SocketVoiceEngine.obj("type","input_audio_buffer.speech_started"));
        assertFalse(session.promptSilence(1));assertTrue(sent.isEmpty());
        deliver(SocketVoiceEngine.obj("type","input_audio_buffer.speech_stopped"));
        assertFalse(session.promptSilence(1));created("turn");complete("turn");sent.clear();
        assertTrue(session.promptSilence(1));
        assertEquals("conversation.item.create",sent.get(0).getString("type"));
        assertEquals(SocketVoiceEngine.silencePrompt(1),sent.get(0).getJSONObject("item").getJSONArray("content").getJSONObject(0).getString("text"));
        assertEquals("response.create",sent.get(1).getString("type"));
        assertFalse(session.promptSilence(2));assertNull(captions);
    }
    @Test public void twoSilenceChecksCannotHangUpWhileRealtimeGuideAwaitsResponse()throws Exception{
        var monitor=new SilenceMonitor();
        monitor.shouldHangUp(6500,false,n->"");
        byte[] voice=new byte[960];java.util.Arrays.fill(voice,(byte)4);
        monitor.agentAudio(6700,voice,()->0,null);
        monitor.shouldHangUp(15600,false,n->"");monitor.agentAudio(15800,voice,()->0,null);
        deliver(SocketVoiceEngine.obj("type","session.updated"));
        assertTrue(session.guide("等一下"));assertTrue(session.awaitingGuideAck());
        assertFalse(monitor.shouldHangUp(90000,session.awaitingGuideAck(),n->""));
        acknowledge("conversation.item.added",0);assertFalse(session.awaitingGuideAck());
        assertFalse(monitor.shouldHangUp(95000,session.silencePausedForGuide(),n->""));
        created("guided");
        assertFalse(session.awaitingGuideAck());assertEquals("等一下",accepted);
        assertTrue(session.guide("问一下"));
        String event=sent.get(sent.size()-1).getString("event_id");
        deliver(SocketVoiceEngine.obj("type","error","error",SocketVoiceEngine.obj("event_id",event,"code","invalid_value")));
        assertFalse(session.awaitingGuideAck());assertEquals("问一下",rejected);assertFalse(session.closed);
    }
    @Test public void rejectedGuideKeepsDraftAndReplaysDeferredFinishExactlyOnce()throws Exception{
        deliver(SocketVoiceEngine.obj("type","session.updated"));
        begin("previous");
        String draft="先问下是哪家机构";outcome.guideDraft=outcome.submittedDraft=draft;
        assertTrue(session.guide(draft));
        JSONObject old=call("finish_call","催收","completed");
        old.getJSONObject("response").put("id","previous");deliver(old);
        assertTrue(actions.isEmpty());assertNull(captions);assertEquals(1,sent.size());
        JSONObject refusal=SocketVoiceEngine.obj("type","error","error",
                SocketVoiceEngine.obj("event_id","guide-1","code","invalid_value"));
        deliver(refusal);deliver(refusal);deliver(old);
        assertEquals(List.of("催收/true/对方自述的来意"),actions);
        assertEquals(draft,rejected);assertEquals(draft,outcome.guideDraft);
        assertNull(accepted);assertNull(captions);assertFalse(session.awaitingGuideAck());assertFalse(session.closed);
    }
    @Test public void confirmedGuideSupersedesPreviouslyDeferredFinishAtItemAck()throws Exception{
        begin("old");
        String draft="再问一句";outcome.guideDraft=outcome.submittedDraft=draft;
        assertTrue(session.guide(draft));
        JSONObject old=call("finish_call","配送","completed");
        old.getJSONObject("response").put("id","old");deliver(old);
        assertNull(captions);assertEquals(1,sent.size());assertTrue(actions.isEmpty());
        acknowledge("conversation.item.created",0);acknowledge("conversation.item.added",0);
        assertTrue(actions.isEmpty());assertEquals("",outcome.guideDraft);assertEquals(draft,accepted);
        assertEquals("机主指导　"+draft,captions);
        assertEquals("机主已发送更新的指导，旧回复操作已作废",sent.get(1).getJSONObject("item").getString("output"));
        assertEquals(3,sent.size());
    }
    @Test public void silenceCreateConflictsDoNotCountEvenWhenVadCreatedAnotherResponse()throws Exception{
        deliver(SocketVoiceEngine.obj("type","session.updated"));
        java.util.function.IntFunction<String> ask=n->session.promptSilence(n)?session.silenceCommand():null;
        for(int i=1;i<=2;i++){
            now=i*10000;
            assertFalse(silence.shouldHangUp(now,false,ask));
            String command=sent.get(sent.size()-1).getString("event_id");
            assertEquals("reply-"+i,command);
            deliver(SocketVoiceEngine.obj("type","response.created","response",SocketVoiceEngine.obj("id","vad-"+i)));
            assertEquals(i-1,receipts.size());
            deliver(SocketVoiceEngine.obj("type","error","error",SocketVoiceEngine.obj("code",
                    "conversation_already_has_active_response","event_id",command)));
            deliver(SocketVoiceEngine.obj("type","response.done","response",SocketVoiceEngine.obj("id","vad-"+i,"status","completed")));
        }
        assertEquals(List.of("silence-response-1/false","silence-response-2/false"),receipts);
        now+=30000;assertFalse(silence.shouldHangUp(now,false,ask));assertEquals(0,played);
        JSONObject request=sent.get(sent.size()-1), metadata=request.getJSONObject("response").getJSONObject("metadata");
        deliver(SocketVoiceEngine.obj("type","response.created","response",SocketVoiceEngine.obj("id","actual","metadata",metadata)));
        assertEquals("silence-response-3/true",receipts.get(2));assertFalse(session.closed);
    }
    @Test public void transcriptOnlyPromptsCancelledOrFailedNeverCountAsSpoken()throws Exception{
        deliver(SocketVoiceEngine.obj("type","session.updated"));
        List<Integer> attempts=new ArrayList<>();
        for(String status:List.of("cancelled","cancelled","failed")){
            now+=12000;
            assertFalse(silence.shouldHangUp(now,false,n->{
                attempts.add(n);assertTrue(session.promptSilence(n));return session.silenceCommand();
            }));
            String id="r-"+now;
            JSONObject metadata=sent.get(sent.size()-1).getJSONObject("response").getJSONObject("metadata");
            deliver(SocketVoiceEngine.obj("type","response.created","response",SocketVoiceEngine.obj("id",id,"metadata",metadata)));
            deliver(SocketVoiceEngine.obj("type","response.output_audio_transcript.delta","response_id",id,"item_id","item-"+id,"delta","喂"));
            assertTrue(captions.contains("代接　喂"));
            deliver(SocketVoiceEngine.obj("type","response.done","response",SocketVoiceEngine.obj("id",id,"status",status,
                    "status_details",SocketVoiceEngine.obj("error",SocketVoiceEngine.obj("code","server_error")))));
            assertFalse(session.closed);
        }
        assertEquals(List.of(1,1,1),attempts);assertEquals(0,played);
        assertFalse(silence.shouldHangUp(now+20000,false,n->{throw new AssertionError("attempt limit");}));
        assertEquals(6,receipts.size());assertTrue(session.canCreate());
    }
    @Test public void incompleteResponseRollsBackOnlyWhenItNeverPlayedAVoicedFrame()throws Exception{
        deliver(SocketVoiceEngine.obj("type","session.updated"));
        for(boolean voiced:new boolean[]{false,true}){
            now+=15000;
            assertFalse(silence.shouldHangUp(now,false,n->{
                assertEquals(1,n);assertTrue(session.promptSilence(n));return session.silenceCommand();
            }));
            String id="response-"+now;
            JSONObject metadata=sent.get(sent.size()-1).getJSONObject("response").getJSONObject("metadata");
            deliver(SocketVoiceEngine.obj("type","response.created","response",SocketVoiceEngine.obj("id",id,"metadata",metadata)));
            byte[] frame=new byte[960];if(voiced)java.util.Arrays.fill(frame,(byte)4);
            for(byte[] chunk:List.of(java.util.Arrays.copyOf(frame,479),java.util.Arrays.copyOfRange(frame,479,960)))
                deliver(SocketVoiceEngine.obj("type","response.output_audio.delta","response_id",id,"item_id","audio-"+id,
                        "delta",java.util.Base64.getEncoder().encodeToString(chunk)));
            deliver(SocketVoiceEngine.obj("type","response.done","response",SocketVoiceEngine.obj("id",id,"status","incomplete")));
        }
        assertEquals(List.of("silence-response-1/true","silence-response-1/false","silence-response-2/true"),receipts);
        List<Integer> attempts=new ArrayList<>();
        assertFalse(silence.shouldHangUp(now+15000,false,n->{attempts.add(n);return null;}));
        assertEquals(List.of(2),attempts);
    }
    @Test public void failureOfGuidedReplyOnlyReportsCommandAndAllowsNextGuide()throws Exception{
        deliver(SocketVoiceEngine.obj("type","session.updated"));
        assertTrue(session.guide("问下几点到"));acknowledge("conversation.item.added",0);
        var metadata=sent.get(1).getJSONObject("response").getJSONObject("metadata");
        deliver(SocketVoiceEngine.obj("type","response.created","response",SocketVoiceEngine.obj("id","guided","metadata",metadata)));
        deliver(SocketVoiceEngine.obj("type","response.done","response",SocketVoiceEngine.obj("id","guided","status","failed",
                "status_details",SocketVoiceEngine.obj("error",SocketVoiceEngine.obj("code","server_error")))));
        assertTrue(commandError.contains("server_error"));assertFalse(session.closed);assertTrue(session.guide("再问一句"));
    }
    @Test public void semanticVadDefaultsAndLimitedLegacyFallback()throws Exception{
        var normal=OpenAiRealtimeEngine.turnDetection(false);
        assertEquals("semantic_vad",normal.getString("type"));assertEquals("auto",normal.getString("eagerness"));
        assertFalse(normal.getBoolean("create_response"));assertFalse(normal.getBoolean("interrupt_response"));
        var legacy=OpenAiRealtimeEngine.turnDetection(true);
        assertEquals("server_vad",legacy.getString("type"));assertFalse(legacy.has("eagerness"));
        assertFalse(legacy.getBoolean("create_response"));assertFalse(legacy.getBoolean("interrupt_response"));
        assertTrue(OpenAiRealtimeEngine.unsupportedSemanticVad(new JSONObject().put("param","session.audio.input.turn_detection.type")
                .put("code","invalid_value")));
        assertFalse(OpenAiRealtimeEngine.unsupportedSemanticVad(new JSONObject().put("code","invalid_api_key")));
    }
    @Test public void busyGuideSurvivesPreviousFinishAndRequestsExactlyOneNewResponse()throws Exception{
        begin("busy");
        String guide="请问\"几点到\"";
        assertTrue(session.guide(guide));
        var item=sent.get(0).getJSONObject("item");
        assertEquals("user",item.getString("role"));
        assertEquals(SocketVoiceEngine.guidePrompt(guide),item.getJSONArray("content").getJSONObject(0).getString("text"));
        assertNull(captions);assertNull(accepted);assertEquals(1,sent.size());
        acknowledge("conversation.item.created",0);
        assertEquals("机主指导　"+guide,captions);assertEquals(guide,accepted);
        JSONObject done=call("finish_call","配送","completed");
        done.getJSONObject("response").put("id","busy");
        deliver(done);
        assertTrue(actions.isEmpty());assertFalse(session.ending);
        assertEquals("response.create",sent.get(sent.size()-1).getString("type"));
        long creates=sent.stream().filter(j->j.optString("type").equals("response.create")).count();
        assertEquals(1,creates);
    }
    @Test public void guideDuringVadOrPendingHangupResumesConversation()throws Exception{
        begin("old");
        session.ending=true;
        deliver(new JSONObject().put("type","input_audio_buffer.speech_started"));
        assertTrue(session.guide("请确认放置地点"));assertTrue(session.ending);
        acknowledge("conversation.item.added",0);assertFalse(session.ending);
        assertEquals(1,sentCount("response.cancel"));assertEquals(0,sentCount("response.create"));
        deliver(SocketVoiceEngine.obj("type","response.done","response",SocketVoiceEngine.obj("id","old","status","cancelled")));
        
        assertEquals(1,sentCount("response.cancel"));assertEquals(0,sentCount("response.create"));
        deliver(SocketVoiceEngine.obj("type","input_audio_buffer.committed","item_id","caller"));
        created("automatic");backlog=0;queue40ms("automatic");
        deliver(SocketVoiceEngine.obj("type","response.done","response",SocketVoiceEngine.obj("id","automatic","status","completed")));
        
        assertEquals(1,sentCount("response.cancel"));assertEquals(1,sentCount("response.create"));assertTrue(session.canCreate());
    }
    @Test public void endedUtteranceWithoutVadResponseGetsOneGuideResponse()throws Exception{
        deliver(SocketVoiceEngine.obj("type","input_audio_buffer.speech_started"));
        assertTrue(session.guide("再问一句"));
        acknowledge("conversation.item.added",0);
        deliver(SocketVoiceEngine.obj("type","input_audio_buffer.speech_stopped"));
        deliver(SocketVoiceEngine.obj("type","input_audio_buffer.committed","item_id","caller"));
        assertEquals(2,sent.size());assertEquals("response.create",sent.get(1).getString("type"));
    }
    private JSONObject call(String name,String category,String status)throws Exception{
        JSONObject args=new JSONObject().put("category",category).put("note","对方自述的来意");
        JSONObject tool=new JSONObject().put("type","function_call").put("name",name)
                .put("call_id","sample-"+(++toolSequence)).put("arguments",args.toString());
        return new JSONObject().put("type","response.done").put("response",
                new JSONObject().put("status",status).append("output",tool));
    }
    @Test public void toolOnlyGuideSurvivesCreateConflictUntilForeignResponseEnds()throws Exception{
        session.guide("先记录再问几点到");acknowledge("conversation.item.created",0);created("tool");
        JSONObject note=call("record_intent","配送","completed");note.getJSONObject("response").put("id","tool");deliver(note);
        JSONObject request=lastRequest();
        untagged("busy");
        deliver(SocketVoiceEngine.obj("type","error","error",SocketVoiceEngine.obj("event_id",request.getString("event_id"),
                "code","conversation_already_has_active_response")));
        assertTrue(session.silencePausedForGuide());assertFalse(session.promptSilence(1));assertEquals(2,sentCount("response.create"));
        complete("busy");assertEquals(3,sentCount("response.create"));
        assertNotEquals(request.getString("event_id"),lastRequest().getString("event_id"));
        created("oral");backlog=0;queue40ms("oral");complete("oral");
        assertFalse(session.silencePausedForGuide());assertEquals(3,sentCount("response.create"));assertEquals(1,actions.size());
    }
    @Test public void noteCanContinueAndConfirmedMarketingEndsOnce()throws Exception{
        begin("note");JSONObject note=call("record_intent","其他","completed");note.getJSONObject("response").put("id","note");deliver(note);
        created("finish");JSONObject finish=call("finish_call","骚扰","completed");finish.getJSONObject("response").put("id","finish");deliver(finish);deliver(finish);
        assertEquals(List.of("其他/false/对方自述的来意","骚扰/true/对方自述的来意"),actions);
    }
    @Test public void delayedOldCreatedCannotConsumeGuideOrFinishAfterAcknowledgement()throws Exception{
        deliver(SocketVoiceEngine.obj("type","input_audio_buffer.speech_started"));
        deliver(SocketVoiceEngine.obj("type","input_audio_buffer.committed","item_id","caller"));
        assertTrue(session.guide("再问一下几点到"));
        created("old");
        acknowledge("conversation.item.added",1);
        assertEquals(1,sentCount("response.cancel"));assertEquals(1,sentCount("response.create"));
        JSONObject old=call("finish_call","配送","completed");
        old.getJSONObject("response").put("id","old");deliver(old);
        assertTrue(actions.isEmpty());
        assertEquals("response.create",sent.get(sent.size()-1).getString("type"));
        createdFromLastRequest("new");
        JSONObject next=call("finish_call","其他","completed");
        next.getJSONObject("response").put("id","new");deliver(next);
        assertEquals(List.of("其他/true/对方自述的来意"),actions);
        assertEquals(2,sent.stream().filter(e->"response.create".equals(e.optString("type"))).count());
    }
    @Test public void onlyLatestGuideAcknowledgementCanReleaseQueuedReply()throws Exception{
        assertTrue(session.guide("问到达时间"));assertTrue(session.guide("再问放在哪里"));
        assertNotEquals(sent.get(0).getJSONObject("item").getString("id"),sent.get(1).getJSONObject("item").getString("id"));
        acknowledge("conversation.item.created",0);
        deliver(SocketVoiceEngine.obj("type","response.created","response",SocketVoiceEngine.obj("id","old")));
        JSONObject old=call("finish_call","配送","completed");
        old.getJSONObject("response").put("id","old");deliver(old);
        assertTrue(actions.isEmpty());assertEquals(0,sentCount("response.create"));
        acknowledge("conversation.item.added",1);acknowledge("conversation.item.created",1);
        assertEquals(1,sentCount("response.create"));assertEquals("2",lastRequest().getJSONObject("response").getJSONObject("metadata").getString("guide_generation"));
    }
    @Test public void incompleteOrInvalidToolCannotHangUp()throws Exception{
        begin("cancelled");JSONObject cancelled=call("finish_call","催收","cancelled");cancelled.getJSONObject("response").put("id","cancelled");deliver(cancelled);
        begin("bad");JSONObject bad=call("finish_call","银行","completed");bad.getJSONObject("response").put("id","bad");deliver(bad);
        assertTrue(actions.isEmpty());
    }
    @Test public void interruptDropsOldAudioButAllowsNextUtterance()throws Exception{
        begin("r");JSONObject audio=new JSONObject().put("type","response.output_audio.delta").put("response_id","r").put("item_id","first").put("delta","AQI=");
        deliver(audio);deliver(new JSONObject().put("type","input_audio_buffer.speech_started"));deliver(audio);
        assertEquals(1,cleared);assertEquals(2,played);
        deliver(new JSONObject().put("type","input_audio_buffer.speech_stopped"));
        complete("r");created("next");deliver(audio.put("response_id","next").put("item_id","next"));assertEquals(4,played);
    }
    @Test public void emptyPlaybackQueueStillDiscardsLateAudio()throws Exception{
        begin("r");backlog=0;
        JSONObject audio=new JSONObject().put("type","response.output_audio.delta").put("response_id","r").put("item_id","live").put("delta",java.util.Base64.getEncoder().encodeToString(new byte[4800]));
        deliver(audio);deliver(new JSONObject().put("type","input_audio_buffer.speech_started"));deliver(audio);
        assertEquals(4800,played);assertEquals(1,cleared);
        assertEquals("response.cancel",sent.get(0).getString("type"));
        assertEquals("conversation.item.truncate",sent.get(1).getString("type"));assertEquals(100,sent.get(1).getInt("audio_end_ms"));
    }
    @Test public void overlappingVadResponseSuppressesToolContinuation()throws Exception{
        deliver(new JSONObject().put("type","response.created").put("response",new JSONObject().put("id","vad")));
        JSONObject unknown=call("record_intent","其他","completed");unknown.getJSONObject("response").put("id","unknown");deliver(unknown);assertTrue(actions.isEmpty());
        assertFalse(session.canCreate());
        deliver(new JSONObject().put("type","response.done").put("response",new JSONObject().put("id","vad").put("status","completed")));
        assertTrue(session.canCreate());
    }
    @Test public void recoverableConflictAfterSetupLeavesAudioLive()throws Exception{
        deliver(new JSONObject().put("type","session.updated"));
        deliver(new JSONObject().put("type","error").put("error",new JSONObject().put("code","conversation_already_has_active_response")));
        assertFalse(session.closed);
        begin("r");deliver(new JSONObject().put("type","response.output_audio.delta").put("response_id","r").put("item_id","ok").put("delta","AQI="));
        assertEquals(2,played);
    }
    @Test public void recoverableFailureOfOneResponseKeepsSessionAlive()throws Exception{
        deliver(new JSONObject().put("type","session.updated"));
        begin("one");JSONObject detail=new JSONObject().put("error",new JSONObject().put("code","response_cancel_not_active"));
        deliver(new JSONObject().put("type","response.done").put("response",new JSONObject().put("id","one").put("status","failed").put("status_details",detail)));
        assertFalse(session.closed);
    }
    @Test public void sameErrorBeforeHandshakeIsFatal()throws Exception{
        var errors=new ArrayList<String>();
        var engine=new OpenAiRealtimeEngine(null,new VoiceEngine.Events(){
            public void ready(){fail();}
            public void failed(String message){errors.add(message);}
        },"陌生",new VoiceEngine.Selection(Config.OPENAI,"test","marin"));
        engine.handle(new JSONObject().put("type","error").put("error",new JSONObject().put("code","conversation_already_has_active_response")));
        assertTrue(engine.closed);assertEquals(1,errors.size());
    }
    @Test public void toolCanMarkCallbackWithoutPostCallSummary()throws Exception{
        assertTrue(session.dispatch("one","record_intent",new JSONObject().put("category","熟人").put("note","明天回电").put("callback",true)));
        assertEquals(Boolean.TRUE,callbackRequest);
        assertFalse(session.dispatch("bad","finish_call",new JSONObject().put("category","其他").put("note","x").put("callback","maybe")));
    }
    @Test public void explicitNullCallbackAcceptsToolsButStringsAndNumbersDoNot()throws Exception{
        var args=new JSONObject("{\"category\":\"配送\",\"note\":\"放门口\",\"callback\":null}");
        for(Object bad:List.of("false",0)){
            assertFalse(session.dispatch("bad","finish_call",new JSONObject(args.toString()).put("callback",bad)));
        }
        assertTrue(session.dispatch("record","record_intent",args));assertNull(callbackRequest);
        assertTrue(session.dispatch("finish","finish_call",args));assertNull(callbackRequest);
    }
    @Test public void finalCaptionReplacesDeltasAndKeepsCallerOrder()throws Exception{
        deliver(new JSONObject().put("type","input_audio_buffer.committed").put("item_id","caller"));
        created("r");deliver(new JSONObject().put("type","response.output_audio_transcript.done").put("response_id","r")
                .put("item_id","agent").put("transcript","放门口就好，谢谢。"));
        deliver(new JSONObject().put("type","conversation.item.input_audio_transcription.delta")
                .put("item_id","caller").put("delta","您的"));
        deliver(new JSONObject().put("type","conversation.item.input_audio_transcription.completed")
                .put("item_id","caller").put("transcript","您的外卖到了。"));
        assertEquals("来电　您的外卖到了。\n代接　放门口就好，谢谢。",captions);
    }
}

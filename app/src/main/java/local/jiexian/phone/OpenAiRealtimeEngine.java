package local.jiexian.phone;

import okhttp3.*;
import org.json.*;
import java.util.*;

class OpenAiRealtimeEngine extends SocketVoiceEngine {
    private record Speaker(String label,String words) {}
    private final LinkedHashMap<String,Speaker> transcript=new LinkedHashMap<>();
    private String lastCaller="";
    private record Part(String item,int index){}
    private static final class ResponseState {
        final String id,silenceCommand;
        final int generation;
        final boolean guided;
        final SilenceMonitor.VoiceFrames voiceFrames=SilenceMonitor.VoiceFrames.output();
        final Set<String> items=new LinkedHashSet<>();
        final Map<Part,Long> audio=new LinkedHashMap<>();
        long startBytes=-1,endBytes,firstVoicedByte=-1;
        boolean active,cancelled,silenceRejected,voiceHeardAtCut;
        boolean voicedAudible(long limit){return firstVoicedByte>=0 && Math.min(limit,endBytes)-firstVoicedByte>=48;}
        long audibleMs(Part part){return audio.get(part)/48L;}
        ResponseState(String id,int generation,String command,boolean guided){
            this.id=id;this.generation=generation;this.guided=guided;silenceCommand=command;
        }
    }
    // A span is contiguous on the shared local playback queue, even if responses alternate.
    private static final class Span {
        final ResponseState owner;
        final Part part;
        final long start;
        long end;
        Span(ResponseState owner,Part part,long start){
            this.owner=owner;this.part=part;this.start=start;
        }
    }
    private final Map<String,ResponseState> responses=new LinkedHashMap<>();
    private final List<Span> playback=new ArrayList<>();
    private long totalEnqueuedBytes;
    private record RequestState(String id,int generation,int turn,boolean guided,String silence){}
    private RequestState pending;
    private ResponseState completedGuide;
    private int replySequence,turnSequence,settledGuideGeneration,lastRejectedGuide;
    private boolean callerSpeaking,needsTurnReply,interruptPending,waitForConflictEnd,endedWhilePending;
    private static final class CallerTurn {
        boolean committed,queued;
        long endMs=-1;
        boolean endedInReplay(long samples){return samples>0 && endMs>=0 && endMs*24<=samples;}
    }
    private final Map<String,CallerTurn> callerTurns=new HashMap<>();
    private CallerTurn speechTurn;
    private String speechItem="";

    private ResponseState outputResponse(JSONObject event,String item){
        ResponseState state=responses.get(event.optString("response_id"));
        if(state!=null && !state.cancelled){state.items.add(item);}
        return state;
    }
    private record Guide(int sequence,String text){}
    private record Tools(String responseId,int generation,JSONArray items){}
    private final java.util.Map<String,Guide> pendingGuides=new LinkedHashMap<>();
    private final java.util.ArrayList<Tools> deferred=new java.util.ArrayList<>();
    private final java.util.Set<String> handledCalls=new java.util.HashSet<>();
    private int guideSequence,confirmedGuide,silenceSequence;
    private String silenceRequest="";
    @Override public boolean awaitingGuideAck(){return !pendingGuides.isEmpty();}
    @Override public boolean silencePausedForGuide(){return awaitingGuideAck() || needsGuideReply();}
    @Override public String silenceCommand(){return silenceRequest;}
    private boolean legacyVad;
    OpenAiRealtimeEngine(Config config,Events events,String context,Selection selected){super(config,events,selected,context);}
    @Override Request request(String key){
        String base=resolvedBaseUrl("wss://api.openai.com/v1/realtime");
        String modelId=Config.canonicalOpenAiModel(selected.model());
        String encoded=java.net.URLEncoder.encode(modelId,java.nio.charset.StandardCharsets.UTF_8);
        String target=base.contains("model=")?base:base+(base.contains("?")?"&":"?")+"model="+encoded;
        return new Request.Builder().url(target).header("Authorization","Bearer "+key).build();
    }
    private void configure()throws JSONException {
        JSONObject pcm=obj("type","audio/pcm","rate",24000);
        String instructions=instructions();
        JSONObject input=obj("format",pcm,"turn_detection",JSONObject.NULL);
        if(!events.preview()){
            input.put("transcription",obj("model","gpt-4o-mini-transcribe","language","zh"));
            input.put("turn_detection",turnDetection(legacyVad));
        }
        String safeVoice=Config.compatibleVoice(Config.OPENAI,selected.model(),selected.voice());
        send(obj("type","session.update","session",obj("type","realtime","output_modalities",new JSONArray().put("audio"),
                "instructions",instructions,"audio",obj("input",input,"output",obj("format",pcm,"voice",safeVoice)),
                "tools",events.preview()?new JSONArray():tools(false),"tool_choice",events.preview()?"none":"auto")));
    }
    static JSONObject turnDetection(boolean legacy)throws JSONException{
        JSONObject vad=obj("type",legacy?"server_vad":"semantic_vad","create_response",false,"interrupt_response",false);
        if(!legacy)vad.put("eagerness","auto");
        return vad;
    }
    static boolean unsupportedSemanticVad(JSONObject error){
        if(error==null)return false;
        String detail=(error.optString("param")+" "+error.optString("message")+" "+error.optString("code")).toLowerCase(java.util.Locale.ROOT);
        return (detail.contains("turn_detection") || detail.contains("semantic_vad") || detail.contains("eagerness"))
                && (detail.contains("not support") || detail.contains("unsupported") || detail.contains("invalid") || detail.contains("unknown parameter"));
    }
    public void speak(String instruction) {
        try{
            if(send(message(instruction))){requestTurn();flushReply();}
        }catch(JSONException e){fail("无法建立开场消息");}
    }
    private static JSONObject message(String text)throws JSONException{
        return obj("type","conversation.item.create","item",obj("type","message","role","user",
                "content",new JSONArray().put(obj("type","input_text","text",text))));
    }
    @Override public boolean promptSilence(int attempt){
        if(!canCreate() || needsGuideReply() || needsTurnReply)return false;
        try{
            if(!send(message(silencePrompt(attempt))))return false;
            String command="silence-response-"+(++silenceSequence);
            if(!createReply(command,false))return false;
            silenceRequest=command;
            return true;
        }catch(JSONException e){return false;}
    }
    public boolean guide(String text){
        try{
            JSONObject request=message(guidePrompt(text));
            String itemId="guide-"+(guideSequence+1);
            request.put("event_id",itemId);
            request.getJSONObject("item").put("id",itemId);
            if(!send(request))return false;
            pendingGuides.put(itemId,new Guide(++guideSequence,text));
            return true;
        }catch(JSONException e){return false;}
    }
    private void requestTurn(){needsTurnReply=true;turnSequence++;}
    private boolean guideInPlayback(){
        return playback.stream().anyMatch(s->s.owner.guided && s.owner.generation==confirmedGuide
                && !s.owner.cancelled && s.owner.firstVoicedByte>=0);
    }
    private long audibleLimit(){return totalEnqueuedBytes-48L*events.pendingAudioMs();}
    private boolean needsGuideReply(){
        if(confirmedGuide<=settledGuideGeneration)return false;
        if(completedGuide!=null && completedGuide.generation==confirmedGuide && !completedGuide.cancelled)return false;
        if(!guideInPlayback())return true;
        long limit=audibleLimit();
        return playback.stream().noneMatch(s->s.owner.guided && !s.owner.cancelled
                && s.owner.generation==confirmedGuide && s.owner.voicedAudible(limit));
    }
    private void flushReply()throws JSONException{
        if(!canCreate())return;
        boolean guide=needsGuideReply();
        if(needsTurnReply || (guide && !guideInPlayback()))createReply("",guide);
    }
    private boolean createReply(String silence,boolean guide)throws JSONException{
        String id="reply-"+(++replySequence);
        JSONObject metadata=obj("reply_id",id,"guide_generation",Integer.toString(confirmedGuide),
                "guide_reply",Boolean.toString(guide));
        if(!silence.isEmpty())metadata.put("silence_command",silence);
        if(!send(obj("type","response.create","event_id",id,"response",obj("metadata",metadata))))return false;
        pending=new RequestState(id,confirmedGuide,turnSequence,guide,silence);
        interruptPending=false;endedWhilePending=false;
        return true;
    }
    private final Pcm16Framer inputFrames=new Pcm16Framer();
    private record SpeechRun(int start,int end){}
    private final List<SpeechRun> speechRuns=new ArrayList<>();
    // Each set bit finishes three consecutive voiced frames. It also proves live-side continuity.
    private final BitSet voicedTriples=new BitSet();
    private int frameCount,frameSamples,frameEnergy,replayEndFrame,consecutiveVoice;
    private long vadStartMs=-1,replayedSamples;

    private void inputFrame(boolean voiced){
        int frame=frameCount++;
        if(!voiced){consecutiveVoice=0;return;}
        consecutiveVoice=Math.min(3,consecutiveVoice+1);
        if(consecutiveVoice==3)voicedTriples.set(frame);
        int last=speechRuns.size()-1;
        if(last>=0 && frame-speechRuns.get(last).end()<9){
            speechRuns.set(last,new SpeechRun(speechRuns.get(last).start(),frame+1));
        }else if(consecutiveVoice==3)speechRuns.add(new SpeechRun(frame-2,frame+1));
    }

    public void input(byte[] frame,int count){input(frame,count,true);}
    @Override public synchronized void input(byte[] frame,int count,boolean live){
        if(closed)return;
        byte[] pcm=inputFrames.complete(count==frame.length?frame:java.util.Arrays.copyOf(frame,count));
        if(pcm.length==0)return;
        try{
            if(!send(obj("type","input_audio_buffer.append","audio",java.util.Base64.getEncoder().encodeToString(pcm))))return;
        }catch(JSONException e){main.post(()->fail("发送音频失败"));return;}
        boolean wasLive=liveBargeIn();
        for(int i=0;i<pcm.length;i+=2){
            frameEnergy+=Math.abs((short)((pcm[i]&255)|(pcm[i+1]<<8)));
            if(++frameSamples==480){
                inputFrame(frameEnergy>165*480);
                frameSamples=frameEnergy=0;
            }
        }
        if(!live){replayEndFrame=frameCount;replayedSamples=(long)frameCount*480+frameSamples;}
        else if(!wasLive && liveBargeIn())postLiveContinuation(()->{
            try{applyBargeIn();}catch(Exception e){fail("电话播放中断失败");}
        });
    }
    void postLiveContinuation(Runnable action){main.post(action);}
    private synchronized boolean liveBargeIn(){
        if(closed || ending || !callerSpeaking)return false;
        int start=(int)Math.max(0,vadStartMs/20);
        if(replayEndFrame==0 || start>=replayEndFrame)return true;
        for(SpeechRun run:speechRuns){
            if(run.end()<=start)continue;
            if(run.start()>start+18)return false;
            if(run.start()>=replayEndFrame)return true;
            int liveTriple=voicedTriples.nextSetBit(replayEndFrame+2);
            return liveTriple>=0 && liveTriple<run.end();
        }
        return false;
    }
    private void applyBargeIn()throws Exception{
        if(liveBargeIn()){
            if(pending!=null)interruptPending=true;
            stopResponses(false);
        }
    }
    private void stopResponses(boolean outdatedOnly)throws Exception{
        Set<ResponseState> stop=new LinkedHashSet<>();
        for(ResponseState state:responses.values()){
            if(outdatedOnly?state.generation<confirmedGuide:state.active)stop.add(state);
        }
        if(!outdatedOnly)for(Tools batch:deferred){
            ResponseState state=responses.get(batch.responseId());
            if(state!=null)stop.add(state);
        }
        interruptResponses(stop,!outdatedOnly);
    }
    private void interruptResponses(Set<ResponseState> stop,boolean clearAll)throws Exception{
        Map<Part,ResponseState> cuts=new LinkedHashMap<>();
        if(!playback.isEmpty() && (clearAll || playback.stream().anyMatch(span->stop.contains(span.owner)))){
            long limit=Math.max(playback.get(0).start,totalEnqueuedBytes-48L*events.interrupt());
            for(Span span:playback){
                ResponseState state=span.owner;
                long discarded=span.end-Math.max(span.start,Math.min(limit,span.end));
                if(discarded>0 || state.active || state.id.isEmpty()){
                    stop.add(state);
                    state.audio.merge(span.part,-discarded,Long::sum);
                    cuts.put(span.part,state);
                    state.endBytes=Math.max(state.startBytes,Math.min(state.endBytes,limit));
                }
            }
            for(Span span:playback){
                ResponseState owner=span.owner;
                owner.voiceHeardAtCut=owner.voicedAudible(limit);
                if(!owner.voiceHeardAtCut)rejectUnheardSilence(owner);
                if(owner.guided && owner.generation==confirmedGuide && owner.voiceHeardAtCut)
                    settledGuideGeneration=confirmedGuide;
            }
            totalEnqueuedBytes=limit;playback.clear();
        }
        for(ResponseState state:stop)cancel(state,true);
        for(var entry:cuts.entrySet()){
            Part part=entry.getKey();
            long audibleMs=entry.getValue().audibleMs(part);
            send(obj("type","conversation.item.truncate","item_id",part.item(),"content_index",part.index(),"audio_end_ms",audibleMs));
        }
    }
    private void cancel(ResponseState state,boolean request)throws JSONException{
        if(!state.cancelled && request){
            if(state.active)send(obj("type","response.cancel","response_id",state.id));
            else if(state.id.isEmpty() && state.startBytes>=0)send(obj("type","response.cancel"));
        }
        state.cancelled=true;
        Set<String> unheard=new HashSet<>(state.items);
        if(state.voiceHeardAtCut){
            for(Part part:state.audio.keySet())if(state.audibleMs(part)>0)unheard.remove(part.item());
        }
        if(transcript.keySet().removeAll(unheard))publishTranscript();
        if(!state.voiceHeardAtCut)rejectUnheardSilence(state);
    }
    private void rejectUnheardSilence(ResponseState reply){
        if(reply.silenceCommand.isEmpty() || reply.silenceRejected)return;
        reply.silenceRejected=true;
        events.silenceReceipt(reply.silenceCommand,false);
    }
    private void line(String id,String role,String words,boolean append){
        line(id,role,words,append,"");
    }
    private void line(String id,String role,String words,boolean append,String command){
        if(id.isEmpty())return;
        Speaker before=transcript.get(id);
        String text=append && before!=null?before.words+words:words;
        if(!words.isBlank() && !role.equals("机主指导") && (before==null || !text.equals(before.words)))
            events.transcriptActivity(role.equals("来电"),command);
        transcript.put(id,new Speaker(role,text));
        publishTranscript();
    }
    private void publishTranscript(){
        StringBuilder all=new StringBuilder();lastCaller="";
        for(Speaker s:transcript.values()){
            if(s.words.isBlank())continue;
            if(s.label.equals("来电"))lastCaller=s.words;
            if(all.length()>0)all.append('\n');
            all.append(s.label).append("　").append(s.words);
        }
        events.captions(all.toString(),lastCaller);
    }
    @Override void handle(JSONObject e)throws Exception {
        String type=e.optString("type"), id=e.optString("item_id");
        switch(type){
            case "session.created" -> configure();
            case "session.updated" -> {
                JSONObject session=e.optJSONObject("session");
                if(session!=null){
                    JSONObject audio=session.optJSONObject("audio"),input=audio==null?null:audio.optJSONObject("input");
                    JSONObject vad=input==null?null:input.optJSONObject("turn_detection");
                    String model=session.optString("model","");
                    if(model.startsWith(Config.REALTIME_MODEL) && model.matches("[a-z0-9.-]{1,70}"))
                        android.util.Log.i("ReceptionistVoice","accepted model="+model+" vad="+(vad==null?"none":vad.optString("type")));
                }
                connected();flushReply();
            }
            case "conversation.item.added","conversation.item.created" -> {
                String item=e.getJSONObject("item").optString("id");
                Guide guide=pendingGuides.remove(item);
                if(guide!=null){
                    confirmedGuide=Math.max(confirmedGuide,guide.sequence());
                    resumeConversation();
                    line(item,"机主指导",guide.text(),false);
                    if(closed)return;
                    stopResponses(true);
                    events.guideAccepted(guide.text());
                    releaseDeferred();
                    flushReply();
                }
            }
            case "response.created" -> {
                JSONObject response=e.getJSONObject("response"), metadata=response.optJSONObject("metadata");
                String responseId=response.getString("id");
                if(responses.containsKey(responseId))break;
                String tag=metadata==null?"":metadata.optString("reply_id");
                RequestState request=pending;
                boolean matched=request!=null && request.id().equals(tag);
                ResponseState reply=new ResponseState(responseId,matched?request.generation():-1,
                        matched?request.silence():"",matched && request.guided());
                reply.active=true;responses.put(responseId,reply);
                if(!matched){cancel(reply,true);break;}
                pending=null;
                boolean validTag=Integer.toString(request.generation()).equals(metadata.optString("guide_generation"))
                        && Boolean.toString(request.guided()).equals(metadata.optString("guide_reply"))
                        && request.silence().equals(metadata.optString("silence_command"));
                if(!validTag || interruptPending || reply.generation!=confirmedGuide){
                    cancel(reply,true);break;
                }
                if(request.turn()==turnSequence)needsTurnReply=false;
                if(!reply.silenceCommand.isEmpty())events.silenceReceipt(reply.silenceCommand,true);
                applyBargeIn();
            }
            case "error" -> {
                JSONObject error=e.optJSONObject("error");
                if(!ready && !legacyVad && !events.preview() && unsupportedSemanticVad(error)
                        && !Config.REALTIME_MODEL.equals(selected.model())){
                    legacyVad=true;configure();
                }else handleError(error);
            }
            case "input_audio_buffer.speech_stopped","input_audio_buffer.committed" -> {
                if(type.endsWith("committed") && !transcript.containsKey(id))line(id,"来电","",false);
                speechEnded(id,e.optLong("audio_end_ms",-1),type.endsWith("committed"));
                flushReply();
            }
            case "conversation.item.input_audio_transcription.delta","conversation.item.input_audio_transcription.completed" -> {
                boolean delta=type.endsWith(".delta");
                String words=e.optString(delta?"delta":"transcript");
                line(id,"来电",words,delta);
                if(!words.isBlank() && queueTranscriptTurn(callerTurns.get(id)))flushReply();
            }
            case "response.output_audio_transcript.delta","response.output_audio_transcript.done" -> {
                ResponseState state=outputResponse(e,id);
                if(state==null || state.cancelled)break;
                boolean delta=type.endsWith(".delta");
                line(id,"代接",delta?e.optString("delta"):e.optString("transcript"),delta,state.silenceCommand);
            }
            case "response.output_audio.delta" -> {
                ResponseState state=outputResponse(e,id);
                if(ending || state==null || !state.active || state.cancelled)break;
                if(liveBargeIn()){applyBargeIn();cancel(state,true);break;}
                byte[] data=java.util.Base64.getDecoder().decode(e.getString("delta"));
                if(data.length==0)break;
                Part part=new Part(id,e.optInt("content_index"));
                Span span=playback.isEmpty()?null:playback.get(playback.size()-1);
                if(span==null || state!=span.owner || !part.equals(span.part)){
                    events.newOutputStream();
                    span=new Span(state,part,totalEnqueuedBytes);playback.add(span);
                }
                events.play(data,state.silenceCommand);
                if(state.startBytes<0)state.startBytes=totalEnqueuedBytes;
                totalEnqueuedBytes+=data.length;
                span.end=state.endBytes=totalEnqueuedBytes;
                state.audio.merge(part,(long)data.length,Long::sum);
                if(state.firstVoicedByte<0)
                    state.firstVoicedByte=state.voiceFrames.firstVoicedByte(data,data.length,totalEnqueuedBytes-data.length);
            }
            case "input_audio_buffer.speech_started" -> {
                speechItem=id;
                speechTurn=id.isEmpty()?new CallerTurn():callerTurns.computeIfAbsent(id,k->new CallerTurn());
                synchronized(this){vadStartMs=e.optLong("audio_start_ms",-1);callerSpeaking=true;}
                applyBargeIn();
            }
            case "response.done" -> {
                JSONObject response=e.getJSONObject("response");
                ResponseState state=responses.get(response.optString("id"));
                if(state!=null && !state.active)break;
                if(pending!=null)endedWhilePending=true;
                waitForConflictEnd=false;
                if(state!=null)done(response,state);
                flushReply();
            }
        }
    }
    private synchronized boolean queueTranscriptTurn(CallerTurn turn){
        if(turn==null || !turn.committed || turn.queued || turn.endedInReplay(replayedSamples)
                || (long)frameCount*480+frameSamples<=replayedSamples)return false;
        turn.queued=true;requestTurn();return true;
    }
    private synchronized void speechEnded(String item,long endMs,boolean committed){
        boolean current=item.isEmpty() || speechItem.isEmpty() || item.equals(speechItem);
        CallerTurn turn=item.isEmpty()?null:callerTurns.get(item);
        if(turn==null){
            turn=current && speechTurn!=null?speechTurn:new CallerTurn();
            if(!item.isEmpty())callerTurns.put(item,turn);
        }
        current=current && (speechTurn==null || speechTurn==turn);
        if(endMs>=0)turn.endMs=endMs;
        boolean live=!turn.endedInReplay(replayedSamples) && (replayedSamples==0 || turn.endMs>=0 || (current && liveBargeIn()));
        if(committed)turn.committed=true;
        if(!turn.queued && live){turn.queued=true;requestTurn();}
        else{
            Speaker words=transcript.get(item);
            if(words!=null && !words.words().isBlank())queueTranscriptTurn(turn);
        }
        if(current || !callerSpeaking){
            callerSpeaking=false;speechTurn=turn;
            if(!item.isEmpty())speechItem=item;
        }
    }
    boolean canCreate(){return ready && !closed && !ending && !callerSpeaking && !awaitingGuideAck()
            && pending==null && !waitForConflictEnd && responses.values().stream().noneMatch(r->r.active);}
    static boolean recoverable(String code){
        return switch(code){
            case "conversation_already_has_active_response","response_cancel_not_active",
                 "conversation_item_truncate_invalid_audio_end_ms","item_not_found","response_already_done" -> true;
            default -> false;
        };
    }
    private void handleError(JSONObject error)throws JSONException{
        String reason=code(error);
        String event=error==null?"":error.optString("event_id");
        if(pending!=null && pending.id().equals(event)){
            RequestState rejected=pending;pending=null;
            if(!rejected.silence().isEmpty())events.silenceReceipt(rejected.silence(),false);
            if(reason.equals("conversation_already_has_active_response")){
                waitForConflictEnd=!endedWhilePending;
                flushReply();
            }else if(rejected.guided()){
                if(rejected.turn()==turnSequence && rejected.generation()==confirmedGuide)needsTurnReply=false;
                rejectGuide(rejected.generation(),"指导已送达，但未能生成回复 · "+reason);
                flushReply();
            }else if(rejected.generation()!=confirmedGuide || rejected.turn()!=turnSequence){
                flushReply();
            }else if(rejected.silence().isEmpty())fail("OpenAI · "+reason);
            return;
        }
        Guide rejected=pendingGuides.remove(event);
        if(rejected!=null){
            events.guideRejected("机主指导未送达 · "+reason,rejected.text());
            releaseDeferred();flushReply();return;
        }
        if(event.startsWith("reply-") || event.startsWith("guide-") || (ready && recoverable(reason)))return;
        fail("OpenAI · "+reason);
    }
    private void rejectGuide(int generation,String message){
        if(generation!=confirmedGuide || generation==lastRejectedGuide)return;
        lastRejectedGuide=settledGuideGeneration=generation;
        events.commandRejected(message);
    }
    private static String code(JSONObject error){
        if(error==null)return "unknown_error";
        String value=error.optString("code",error.optString("type","unknown_error"));
        return value.matches("[a-zA-Z0-9_.-]{1,90}")?value:"api_error";
    }
    private void done(JSONObject response,ResponseState reply)throws Exception{
        reply.active=false;
        String status=response.optString("status");
        if(status.equals("cancelled") && !reply.cancelled)
            interruptResponses(new LinkedHashSet<>(List.of(reply)),false);
        JSONArray items=response.optJSONArray("output");
        Tools batch=new Tools(reply.id,reply.generation,items==null?new JSONArray():items);
        if(reply.cancelled){
            if(items!=null)applyTools(batch);
            if(reply.firstVoicedByte<0)rejectUnheardSilence(reply);
            if(events.preview() && reply.generation>=0)fail("试听生成未完成（"+status+"）");
            return;
        }
        if(events.preview()){
            if(status.equals("completed"))events.audioDone();else fail("试听生成未完成（"+status+"）");
            return;
        }
        if(!reply.silenceCommand.isEmpty()){
            // After audible output the monitor has already committed this command.
            if(reply.firstVoicedByte<0)rejectUnheardSilence(reply);
            if(status.equals("failed"))android.util.Log.w("ReceptionistVoice","静音追问生成失败");
            return;
        }
        if(status.equals("incomplete")){
            // Creation consumed this turn. A queued turn here belongs to newer input.
            JSONObject details=response.optJSONObject("status_details");
            String reason=details==null?"incomplete":details.optString("reason","incomplete");
            if(reply.guided)rejectGuide(reply.generation,"指导回复受限未完成 · "+reason);
            return;
        }
        if(status.equals("failed")){
            JSONObject detail=response.optJSONObject("status_details"),error=detail==null?null:detail.optJSONObject("error");
            if(reply.guided)rejectGuide(reply.generation,"本次指导回复生成失败 · "+code(error));
            else handleError(error);
            return;
        }
        if(!status.equals("completed") || ending)return;
        if(awaitingGuideAck() && batch.items().length()>0)deferred.add(batch);else applyTools(batch);
    }
    private void releaseDeferred()throws JSONException{
        if(awaitingGuideAck())return;
        for(Tools batch:deferred){
            if(closed || ending)break;
            applyTools(batch);
        }
        deferred.clear();
    }
    private void applyTools(Tools batch)throws JSONException{
        ResponseState state=responses.get(batch.responseId());
        boolean cancelled=state.cancelled,continuation=false;
        JSONArray items=batch.items();
        boolean stale=state.generation>=0 && batch.generation()<confirmedGuide;
        for(int i=0;i<items.length() && !ending && !closed;i++){
            JSONObject item=items.getJSONObject(i);
            if(!item.optString("type").equals("function_call"))continue;
            if(item.optString("call_id").isBlank() || !item.optString("status","completed").equals("completed"))continue;
            if(!handledCalls.add(item.getString("call_id")))continue;
            String name=item.optString("name"), result="请用有效类别和一两句实际来意调用工具。";
            if(stale)result="机主已发送更新的指导，旧回复操作已作废";
            else if(cancelled)result="回复已被来电人实时插话取消";
            else try {
                JSONObject args=new JSONObject(item.getString("arguments"));
                boolean applied=dispatch(item.getString("call_id"),name,args);
                result=applied?"已执行":TOOL_NOT_APPLIED;
                if(applied && ending && state.guided)settledGuideGeneration=state.generation;
                if(!ending){requestTurn();continuation=true;}
            }catch(JSONException ignored){}
            send(obj("type","conversation.item.create","item",obj("type","function_call_output","call_id",item.getString("call_id"),"output",result)));
        }
        // A later queue cut may still discard this completed reply before its first audible word.
        if(state.guided && !cancelled && !stale && !continuation)completedGuide=state;
    }
}

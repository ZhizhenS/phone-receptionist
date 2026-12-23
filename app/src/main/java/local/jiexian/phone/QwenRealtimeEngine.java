package local.jiexian.phone;

import java.util.*;
import okhttp3.*;
import org.json.*;

/**
 * Alibaba Cloud DashScope Qwen-Omni-Realtime WebSocket engine.
 * Sends 16 kHz PCM16LE via input_audio_buffer.append and receives 24 kHz PCM16LE deltas.
 */
class QwenRealtimeEngine extends SocketVoiceEngine {
    static final String DEFAULT_URL="wss://dashscope.aliyuncs.com/api-ws/v1/realtime";
    private final PcmResampler inputConverter=new PcmResampler(24000,16000);
    private final LinkedHashMap<String,Speaker> transcript=new LinkedHashMap<>();
    private record Speaker(String role,String words){}
    private final Set<String> handledCalls=new HashSet<>();
    private final Set<String> cancelledResponseIds=new HashSet<>();
    private final Set<String> pendingGuideItems=new HashSet<>();
    private final ArrayDeque<Integer> requestedGenerations=new ArrayDeque<>();
    private String lastCaller="",silenceRequest="",activeResponseId="";
    private boolean responseActive,callerSpeaking,pendingTurn,silenceInFlight,previewAudioHeard;
    private int silenceSeq,turnSeq,guideGeneration,confirmedGuideGeneration,activeResponseGeneration,vadTurnGeneration,inFlightCreates;

    QwenRealtimeEngine(Config config,Events events,String context,Selection selected){
        super(config,events,selected,context);
    }

    @Override Request request(String key){
        String base=resolvedBaseUrl(DEFAULT_URL);
        String encoded=java.net.URLEncoder.encode(selected.model(),java.nio.charset.StandardCharsets.UTF_8);
        String url=base.contains("model=")?base:base+(base.contains("?")?"&":"?")+"model="+encoded;
        return new Request.Builder().url(url).header("Authorization","Bearer "+key).build();
    }

    static JSONObject buildSessionUpdate(String voice,String instructions,JSONArray tools,boolean preview)throws JSONException{
        JSONObject inputFormat=obj("type","pcm","sample_rate",16000);
        JSONObject session=obj(
                "modalities",new JSONArray().put("text").put("audio"),
                "voice",voice,
                "instructions",instructions,
                "input_audio_format","pcm16",
                "output_audio_format","pcm24",
                "audio",obj("input",obj("format",inputFormat))
        );
        if(preview){
            session.put("turn_detection",JSONObject.NULL);
        }else{
            session.put("turn_detection",obj("type","server_vad","threshold",0.5,"prefix_padding_ms",300,"silence_duration_ms",600));
            session.put("input_audio_transcription",obj("model","qwen3-asr-flash-realtime"));
            session.put("tools",tools);
            session.put("tool_choice","auto");
        }
        return obj("type","session.update","session",session);
    }

    private void configure()throws JSONException{
        String policy=instructions()+(events.preview()?"":"\n机主偏好："+rules());
        send(buildSessionUpdate(selected.voice(),policy,events.preview()?new JSONArray():tools(false),events.preview()));
    }

    @Override public void speak(String instruction){
        try{
            if(send(userMessage(instruction))){
                pendingTurn=true;
                flushReply();
            }
        }catch(JSONException e){fail("无法发送百炼开场请求");}
    }

    private static JSONObject userMessage(String text)throws JSONException{
        return obj("type","conversation.item.create","item",obj(
                "type","message","role","user",
                "content",new JSONArray().put(obj("type","input_text","text",text))
        ));
    }

    @Override public boolean promptSilence(int attempt){
        if(!ready || closed || ending || responseActive || inFlightCreates>0 || callerSpeaking || !pendingGuideItems.isEmpty())return false;
        try{
            if(!send(userMessage(silencePrompt(attempt))))return false;
            String cmd="qwen-silence-"+(++silenceSeq);
            silenceRequest=cmd;
            silenceInFlight=true;
            requestedGenerations.addLast(guideGeneration);
            inFlightCreates++;
            if(!send(obj("type","response.create","event_id",cmd))){
                inFlightCreates--;
                requestedGenerations.pollLast();
                silenceInFlight=false;silenceRequest="";return false;
            }
            return true;
        }catch(JSONException e){return false;}
    }

    @Override public String silenceCommand(){return silenceRequest;}

    @Override public synchronized boolean guide(String text){
        String trimmed=text==null?"":text.trim();
        if(trimmed.isEmpty() || !ready || closed)return false;
        try{
            int nextGen=guideGeneration+1;
            String guideItemId="qwen-guide-"+nextGen;
            JSONObject msg=userMessage(guidePrompt(trimmed));
            msg.put("event_id",guideItemId);
            msg.getJSONObject("item").put("id",guideItemId);
            if(!send(msg))return false;
            resumeConversation();
            guideGeneration=nextGen;
            pendingGuideItems.add(guideItemId);
            line("guide-"+(++turnSeq),"机主指导",trimmed,false);
            events.guideAccepted(trimmed);
            if(responseActive){
                if(!activeResponseId.isEmpty())cancelledResponseIds.add(activeResponseId);
                send(obj("type","response.cancel"));
            }
            pendingTurn=true;
            flushReply();
            return true;
        }catch(JSONException e){return false;}
    }

    @Override public synchronized void input(byte[] pcm24k,int count){
        if(closed || count<=0)return;
        byte[] pcm16k=inputConverter.convert(pcm24k,count);
        if(pcm16k.length==0)return;
        try{
            send(obj("type","input_audio_buffer.append","audio",Base64.getEncoder().encodeToString(pcm16k)));
        }catch(JSONException e){main.post(()->fail("发送电话音频失败"));}
    }

    private void flushReply()throws JSONException{
        if(!ready || closed || ending || responseActive || inFlightCreates>0 || callerSpeaking || !pendingTurn || !pendingGuideItems.isEmpty())return;
        pendingTurn=false;
        requestedGenerations.addLast(guideGeneration);
        inFlightCreates++;
        if(!send(obj("type","response.create"))){
            inFlightCreates--;
            requestedGenerations.pollLast();
        }
    }

    private boolean isCancelledEvent(JSONObject e){
        String rid=e.optString("response_id");
        if(!rid.isEmpty() && cancelledResponseIds.contains(rid))return true;
        if(rid.isEmpty() && activeResponseId.isEmpty() && !responseActive)return false;
        return !pendingGuideItems.isEmpty() || activeResponseGeneration!=guideGeneration;
    }

    static boolean isRecoverableQwenError(String code,String msg){
        String combined=((code==null?"":code)+" "+(msg==null?"":msg)).toLowerCase(Locale.ROOT);
        return combined.contains("cancel") || combined.contains("no active response")
                || combined.contains("already has an active response");
    }

    private void line(String id,String role,String words,boolean append){
        if(id==null || id.isEmpty())id="turn-"+role+"-"+turnSeq;
        Speaker before=transcript.get(id);
        String merged=append && before!=null?before.words()+words:words;
        if(!words.isBlank() && !"机主指导".equals(role) && (before==null || !merged.equals(before.words()))){
            events.transcriptActivity("来电".equals(role),silenceInFlight?silenceRequest:"");
        }
        transcript.put(id,new Speaker(role,merged));
        StringBuilder all=new StringBuilder();
        lastCaller="";
        for(Speaker s:transcript.values()){
            if(s.words().isBlank())continue;
            if("来电".equals(s.role()))lastCaller=s.words();
            if(all.length()>0)all.append('\n');
            all.append(s.role()).append("　").append(s.words());
        }
        events.captions(all.toString(),lastCaller);
    }

    @Override void handle(JSONObject e)throws Exception{
        if(closed)return;
        String type=e.optString("type");
        String itemId=e.optString("item_id");
        switch(type){
            case "session.created" -> configure();
            case "session.updated" -> {connected();flushReply();}
            case "conversation.item.created","conversation.item.added" -> {
                JSONObject item=e.optJSONObject("item");
                String createdId=item==null?itemId:item.optString("id",itemId);
                if(!createdId.isEmpty() && pendingGuideItems.remove(createdId)){
                    confirmedGuideGeneration=guideGeneration;
                    flushReply();
                }
            }
            case "response.created" -> {
                JSONObject resp=e.optJSONObject("response");
                activeResponseId=resp==null?"":resp.optString("id");
                Integer reqGen=requestedGenerations.pollFirst();
                if(reqGen!=null && inFlightCreates>0)inFlightCreates--;
                activeResponseGeneration=reqGen!=null?reqGen
                        :(!pendingGuideItems.isEmpty()?confirmedGuideGeneration:vadTurnGeneration);
                responseActive=true;
                if(activeResponseGeneration!=guideGeneration){
                    if(!activeResponseId.isEmpty())cancelledResponseIds.add(activeResponseId);
                    send(obj("type","response.cancel"));
                }else{
                    if(pendingGuideItems.isEmpty())pendingTurn=false;
                    if(silenceInFlight)events.silenceReceipt(silenceRequest,true);
                }
            }
            case "input_audio_buffer.speech_started" -> {
                callerSpeaking=true;
                if(!events.preview()){
                    events.interrupt();
                    if(responseActive){
                        if(!activeResponseId.isEmpty())cancelledResponseIds.add(activeResponseId);
                        send(obj("type","response.cancel"));
                    }
                }
            }
            case "input_audio_buffer.speech_stopped" -> {
                callerSpeaking=false;
                vadTurnGeneration=!pendingGuideItems.isEmpty()?confirmedGuideGeneration:guideGeneration;
                if(!events.preview()){
                    if(pendingGuideItems.isEmpty() && vadTurnGeneration==guideGeneration)pendingTurn=false;
                    requestedGenerations.addLast(vadTurnGeneration);
                    inFlightCreates++;
                }
            }
            case "conversation.item.input_audio_transcription.delta","conversation.item.input_audio_transcription.completed" -> {
                boolean delta=type.endsWith(".delta");
                String words=e.optString(delta?"delta":"transcript");
                if(!words.isEmpty())line(itemId.isEmpty()?"caller-"+(++turnSeq):itemId,"来电",words,delta);
            }
            case "response.audio.delta","response.output_audio.delta" -> {
                if(ending || isCancelledEvent(e))break;
                String b64=e.optString("delta");
                if(!b64.isEmpty()){
                    byte[] pcm=Base64.getDecoder().decode(b64);
                    if(pcm.length>0){
                        previewAudioHeard=true;
                        events.play(pcm,silenceInFlight?silenceRequest:"");
                    }
                }
            }
            case "response.audio_transcript.delta","response.output_audio_transcript.delta" -> {
                if(isCancelledEvent(e))break;
                String delta=e.optString("delta");
                if(!delta.isEmpty())line(itemId.isEmpty()?"agent-"+turnSeq:itemId,"代接",delta,true);
            }
            case "response.audio_transcript.done","response.output_audio_transcript.done" -> {
                if(isCancelledEvent(e))break;
                String full=e.optString("transcript");
                if(!full.isEmpty())line(itemId.isEmpty()?"agent-"+turnSeq:itemId,"代接",full,false);
            }
            case "response.done" -> {
                JSONObject resp=e.optJSONObject("response");
                String respId=resp==null?"":resp.optString("id");
                String status=resp==null?"":resp.optString("status");
                boolean cancelled="cancelled".equals(status)
                        || (!respId.isEmpty() && cancelledResponseIds.remove(respId))
                        || activeResponseGeneration!=guideGeneration;
                if(respId.equals(activeResponseId))activeResponseId="";
                responseActive=false;
                boolean wasSilence=silenceInFlight;
                silenceInFlight=false;
                if(events.preview()){
                    if(!cancelled && ("completed".equals(status) || status.isEmpty()) && previewAudioHeard)events.audioDone();
                    else fail("试听生成未完成"+(status.isEmpty()?"":"（"+status+"）"));
                    return;
                }
                if(!wasSilence && !cancelled && ("completed".equals(status) || status.isEmpty()))handleToolCalls(resp);
                flushReply();
            }
            case "error" -> {
                JSONObject err=e.optJSONObject("error");
                String code=err==null?e.optString("code",""):err.optString("code","");
                String msg=err==null?e.optString("message","unknown_error"):err.optString("message",code.isEmpty()?"unknown_error":code);
                if(inFlightCreates>0 && !responseActive){
                    inFlightCreates--;
                    requestedGenerations.pollFirst();
                }
                if(silenceInFlight){
                    silenceInFlight=false;
                    events.silenceReceipt(silenceRequest,false);
                }
                if(!ready || !isRecoverableQwenError(code,msg))fail("阿里云百炼 · "+msg);
                else{
                    android.util.Log.w("ReceptionistVoice","Qwen recoverable error: "+msg);
                    flushReply();
                }
            }
        }
    }

    private void handleToolCalls(JSONObject response)throws JSONException{
        if(response==null || ending || closed)return;
        JSONArray output=response.optJSONArray("output");
        if(output==null)return;
        boolean needReply=false;
        for(int i=0;i<output.length() && !ending && !closed;i++){
            JSONObject item=output.optJSONObject(i);
            if(item==null || !"function_call".equals(item.optString("type")))continue;
            if(!"completed".equals(item.optString("status","completed")))continue;
            String callId=item.optString("call_id");
            String name=item.optString("name");
            if(callId.isBlank() || !handledCalls.add(callId))continue;
            String result=TOOL_NOT_APPLIED;
            try{
                JSONObject args=new JSONObject(item.optString("arguments","{}"));
                if(dispatch(callId,name,args))result="已执行";
            }catch(JSONException ignored){}
            send(obj("type","conversation.item.create","item",obj(
                    "type","function_call_output","call_id",callId,"output",result
            )));
            if(!ending)needReply=true;
        }
        if(needReply){
            pendingTurn=true;
            flushReply();
        }
    }
}

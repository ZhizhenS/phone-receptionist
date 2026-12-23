package local.jiexian.phone;

import java.util.Base64;
import java.util.regex.*;
import okhttp3.*;
import org.json.*;

class GeminiLiveEngine extends SocketVoiceEngine {
    private static final String URL="wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent";
    private static final Pattern RATE=Pattern.compile("(?:^|;)\\s*rate=(\\d+)",Pattern.CASE_INSENSITIVE);
    private final PcmResampler inputConverter=new PcmResampler(24000,16000);
    private PcmResampler outputConverter;
    private int outputRate;
    private final java.util.ArrayList<Segment> segments=new java.util.ArrayList<>();
    private Segment caller,agent;
    private boolean replyStarted,callerBoundary;
    private volatile boolean turnOpen;
    private final SilenceMonitor.CallerVoice callerVoice=new SilenceMonitor.CallerVoice();
    private volatile long localVoiceUntil;
    long now(){return android.os.SystemClock.elapsedRealtime();}
    private boolean possibleTurn(){return turnOpen || now()<localVoiceUntil;}
    private boolean ignoreOldFinish,silenceTurn;
    private record Segment(String speaker,StringBuilder text){}
    private String lastCaller="";
    GeminiLiveEngine(Config config,Events events,String context,Selection selected){super(config,events,selected,context);}
    @Override Request request(String key){return new Request.Builder().url(resolvedBaseUrl(URL)).header("x-goog-api-key",key).build();}
    static JSONObject setup(String model,String voice,String instructions)throws JSONException{
        return obj("setup",obj("model",model.startsWith("models/")?model:"models/"+model,
                "generationConfig",obj("responseModalities",new JSONArray().put("AUDIO"),"speechConfig",
                        obj("voiceConfig",obj("prebuiltVoiceConfig",obj("voiceName",voice)))),
                "systemInstruction",obj("parts",new JSONArray().put(obj("text",instructions))),
                "inputAudioTranscription",obj(),"outputAudioTranscription",obj(),"tools",
                new JSONArray().put(obj("functionDeclarations",tools(true)))));
    }
    @Override public void onOpen(WebSocket ws,Response response){main.post(()->{
        if(closed)return;
        try{
            JSONObject request=setup(selected.model(),selected.voice(),instructions());
            if(events.preview()){
                JSONObject body=request.getJSONObject("setup");
                body.remove("tools");body.remove("inputAudioTranscription");body.remove("outputAudioTranscription");
            }
            send(request);
        }
        catch(JSONException e){fail("无法配置 Gemini Live");}
    });}
    public void speak(String instruction){
        try{turnOpen=send(clientTurn(instruction));}
        catch(JSONException e){fail("无法发送开场请求");}
    }
    private static JSONObject clientTurn(String instruction)throws JSONException{
        return obj("clientContent",obj("turns",new JSONArray().put(obj("role","user","parts",
                new JSONArray().put(obj("text",instruction)))),"turnComplete",true));
    }
    @Override public synchronized boolean promptSilence(int attempt){
        if(!ready || closed || ending || possibleTurn())return false;
        try{turnOpen=send(clientTurn(silencePrompt(attempt)));silenceTurn=turnOpen;return turnOpen;}
        catch(JSONException e){return false;}
    }
    public synchronized boolean guide(String text){
        try{if(!send(clientTurn(guidePrompt(text))))return false;}
        catch(JSONException e){return false;}
        ignoreOldFinish=possibleTurn();turnOpen=true;resumeConversation();
        segments.add(new Segment("机主指导",new StringBuilder(text)));publishCaptions();return true;
    }
    public synchronized void input(byte[] pcm,int count){
        if(closed)return;
        byte[] converted=inputConverter.convert(pcm,count);
        if(converted.length==0)return;
        try{
            boolean sent=send(obj("realtimeInput",obj("audio",obj("mimeType","audio/pcm;rate=16000",
                    "data",Base64.getEncoder().encodeToString(converted)))));
            long time=now();
            if(sent && callerVoice.feed(time,pcm,count))localVoiceUntil=time+1500;
        }
        catch(JSONException e){main.post(()->fail("无法发送通话音频"));}
    }
    private void play(JSONObject inline)throws Exception{
        String mime=inline.optString("mimeType");
        if(!mime.startsWith("audio/pcm"))return;
        Matcher match=RATE.matcher(mime);
        int rate=match.find()?Integer.parseInt(match.group(1)):24000;
        if(rate<8000 || rate>192000)throw new IllegalArgumentException("Unsupported PCM rate");
        if(rate!=outputRate){events.newOutputStream();outputRate=rate;outputConverter=rate==24000?null:new PcmResampler(rate,24000);}
        byte[] pcm=Base64.getDecoder().decode(inline.getString("data"));
        events.play(outputConverter==null?pcm:outputConverter.convert(pcm,pcm.length));
    }
    private void captions(JSONObject content,boolean audioReply,boolean end){
        JSONObject in=content.optJSONObject("inputTranscription"),out=content.optJSONObject("outputTranscription");
        if(in!=null){
            String part=in.optString("text");
            boolean finished=in.optBoolean("finished");
            // An explicit final fragment can arrive late. Unfinished text after a reply starts a new utterance.
            if(!part.isEmpty()){
                if(caller==null || (callerBoundary && !finished)){
                    caller=new Segment("来电",new StringBuilder());segments.add(caller);
                }
                if(!part.isBlank())events.transcriptActivity(true);
                caller.text.append(part);lastCaller=caller.text.toString();
                callerBoundary=false;
            }
            if(finished)caller=null;
        }
        boolean outputText=out!=null && !out.optString("text").isEmpty();
        if((audioReply || outputText) && !content.optBoolean("interrupted") && !replyStarted){
            replyStarted=true;callerBoundary=caller!=null;
        }
        if(outputText){
            if(!out.optString("text").isBlank())events.transcriptActivity(false);
            if(agent==null){agent=new Segment("代接",new StringBuilder());segments.add(agent);}
            agent.text.append(out.optString("text"));
        }
        if(out!=null && out.optBoolean("finished"))agent=null;
        if(end){
            agent=null;replyStarted=false;
        }
        if(in!=null || outputText)publishCaptions();
    }
    private void publishCaptions(){
        StringBuilder all=new StringBuilder();
        for(Segment s:segments)if(s.text.length()>0)all.append(s.speaker).append("　").append(s.text).append('\n');
        events.captions(all.toString().stripTrailing(),lastCaller);
    }
    JSONObject toolResponse(JSONArray calls)throws JSONException{
        JSONArray replies=new JSONArray();
        for(int i=0;i<calls.length();i++){
            JSONObject call=calls.getJSONObject(i);
            String name=call.getString("name"), id=call.getString("id");
            if(ignoreOldFinish && name.equals("finish_call")){
                replies.put(obj("name",name,"id",id,"response",obj("result","机主已补充指导，旧回合挂断已取消")));
                continue;
            }
            boolean valid=dispatch(id,name,call.optJSONObject("args"));
            replies.put(obj("name",name,"id",id,"response",obj("result",valid?"已执行":TOOL_NOT_APPLIED)));
        }
        return obj("toolResponse",obj("functionResponses",replies));
    }
    @Override void handle(JSONObject event)throws Exception{
        if(event.has("setupComplete"))connected();
        if(event.has("error")){fail("Gemini Live 拒绝了会话请求");return;}
        if(event.has("goAway")){fail("Gemini Live 会话即将结束");return;}
        JSONObject cancellation=event.optJSONObject("toolCallCancellation");
        if(cancellation!=null){
            JSONArray ids=cancellation.getJSONArray("ids");
            for(int i=0;i<ids.length();i++)cancelTool(ids.getString(i));
        }
        JSONObject content=event.optJSONObject("serverContent");
        boolean end=false;
        if(content!=null){
            if(content.has("modelTurn") || content.has("outputTranscription"))turnOpen=true;
            JSONObject inTrans=content.optJSONObject("inputTranscription");
            if(inTrans!=null && !inTrans.optBoolean("finished"))localVoiceUntil=Math.max(localVoiceUntil,now()+2500);
            boolean interrupted=content.optBoolean("interrupted");
            if(interrupted)events.interrupt();
            JSONObject turn=content.optJSONObject("modelTurn");
            JSONArray parts=turn==null?null:turn.optJSONArray("parts");
            boolean audioReply=false;
            if(parts!=null && !interrupted && !ending)for(int i=0;i<parts.length();i++){
                JSONObject inline=parts.getJSONObject(i).optJSONObject("inlineData");
                if(inline!=null && inline.optString("mimeType").startsWith("audio/pcm") && !inline.optString("data").isEmpty()){
                    play(inline);audioReply=true;
                }
            }
            end=interrupted || content.optBoolean("turnComplete");
            if(end)outputRate=0;
            captions(content,audioReply,end);
            if(content.optBoolean("turnComplete"))events.audioDone();
        }
        JSONObject toolCall=event.optJSONObject("toolCall");
        if(toolCall!=null){turnOpen=true;send(toolResponse(toolCall.getJSONArray("functionCalls")));}
        if(end){synchronized(this){
            if(silenceTurn){
                silenceTurn=false;
                if(content.optBoolean("interrupted"))events.silenceReceipt("",false);
            }
            turnOpen=false;localVoiceUntil=0;callerVoice.reset();ignoreOldFinish=false;}}
    }
}

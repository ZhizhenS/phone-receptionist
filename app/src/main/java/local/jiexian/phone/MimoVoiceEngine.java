package local.jiexian.phone;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import okhttp3.*;
import okio.BufferedSource;
import org.json.*;

/**
 * Xiaomi MiMo Open Platform voice engine (https://api.xiaomimimo.com/v1).
 * Combines streaming mimo-v2.5-tts (24kHz PCM16LE over SSE), adaptive local VAD + mimo-v2.5-asr,
 * and mimo-v2.6-flash conversational reasoning with record_intent / finish_call tools.
 */
class MimoVoiceEngine extends SocketVoiceEngine {
    static final String DEFAULT_BASE="https://api.xiaomimimo.com/v1";
    private static final MediaType JSON_MEDIA=MediaType.get("application/json");
    private final ExecutorService worker=Executors.newSingleThreadExecutor();
    private final PcmResampler asrResampler=new PcmResampler(24000,16000);
    private final ByteArrayOutputStream speechBuf=new ByteArrayOutputStream();
    private final List<JSONObject> history=new ArrayList<>();
    private final StringBuilder captions=new StringBuilder();
    private final AtomicInteger guideGen=new AtomicInteger();
    private volatile Call activeHttp,activeTts;
    private String apiKey="",silenceRequest="",lastCaller="";
    private boolean callerSpeaking;
    private int voicedFrames,quietFrames,silenceSeq;

    MimoVoiceEngine(Config config,Events events,String context,Selection selected){
        super(config,events,selected,context);
    }

    @Override Request request(String key){
        return new Request.Builder().url(resolvedBaseUrl(DEFAULT_BASE)+"/models").build();
    }

    @Override void handle(JSONObject event){}

    private Request.Builder authed(String path){
        String base=resolvedBaseUrl(DEFAULT_BASE);
        return new Request.Builder()
                .url(base+path)
                .header("Authorization","Bearer "+apiKey);
    }

    private static String httpFailureText(int code){
        return switch(code){
            case 401,403 -> "鉴权失败（HTTP "+code+"）";
            case 402 -> "账户额度不足（HTTP 402）";
            case 429 -> "请求过于频繁（HTTP 429）";
            default -> "HTTP "+code;
        };
    }

    private static boolean isFatalHttp(int code){
        return code==401 || code==402 || code==403 || code==429;
    }

    @Override public void open(int ms,String temporaryKey){
        try{
            apiKey=temporaryKey.isEmpty()?config.key(provider):temporaryKey;
        }catch(Exception e){fail("无法读取小米 MiMo API Key");return;}
        if(apiKey.isEmpty()){fail("请填写小米 MiMo API Key");return;}
        int probeMs=Math.max(1500,ms);
        OkHttpClient probeClient=client.newBuilder().callTimeout(probeMs,TimeUnit.MILLISECONDS).build();
        worker.execute(()->{
            Call call=null;
            try{
                Request req=authed("/models").get().build();
                call=probeClient.newCall(req);
                activeHttp=call;
                try(Response resp=call.execute()){
                    int code=resp.code();
                    if(!resp.isSuccessful()){main.post(()->fail("小米 MiMo · "+httpFailureText(code)));return;}
                    main.post(this::connected);
                }
            }catch(Exception e){
                if(!closed && (call==null || !call.isCanceled()))main.post(()->fail("小米 MiMo · 网络连接失败"));
            }
        });
    }

    @Override public void speak(String instruction){
        if(closed)return;
        if(events.preview()){
            String target=events.previewTarget().isEmpty()?greeting():events.previewTarget();
            streamTts(target,true,"");
            return;
        }
        String text=greeting();
        appendCaption("代接",text);
        try{
            history.add(obj("role","assistant","content",text));
        }catch(JSONException ignored){}
        streamTts(text,false,"");
    }

    @Override public boolean promptSilence(int attempt){
        if(!ready || closed || ending || callerSpeaking)return false;
        String words=attempt==1?"喂，您好，您还在吗？":"喂？听得到吗？没人说话我先挂了哈。";
        final String cmd="mimo-silence-"+(++silenceSeq);
        silenceRequest=cmd;
        main.post(()->{if(!closed)events.silenceReceipt(cmd,true);});
        appendCaption("代接",words);
        streamTts(words,false,cmd);
        return true;
    }

    @Override public String silenceCommand(){return silenceRequest;}

    @Override public synchronized boolean guide(String text){
        String trimmed=text==null?"":text.trim();
        if(trimmed.isEmpty() || !ready || closed)return false;
        cancelActiveTts();
        resumeConversation();
        appendCaption("机主指导",trimmed);
        events.guideAccepted(trimmed);
        int gen=guideGen.incrementAndGet();
        worker.execute(()->runChatTurn(gen,guidePrompt(trimmed)));
        return true;
    }

    @Override public synchronized void input(byte[] pcm24k,int count){
        if(!ready || closed || events.preview() || count<=0)return;
        boolean voiced=isVoiced(pcm24k,count);
        if(voiced){
            voicedFrames++;
            quietFrames=0;
            if(!callerSpeaking && voicedFrames>=3){
                callerSpeaking=true;
                cancelActiveTts();
                main.post(()->{
                    if(!closed)try{events.interrupt();}catch(Exception ignored){}
                });
            }
            byte[] pcm16=asrResampler.convert(pcm24k,count);
            if(pcm16.length>0){
                speechBuf.write(pcm16,0,pcm16.length);
                if(speechBuf.size()>=16000*2*10){
                    byte[] segment=speechBuf.toByteArray();
                    speechBuf.reset();
                    int gen=guideGen.get();
                    worker.execute(()->processCallerAudio(gen,segment));
                }
            }
        }else if(callerSpeaking){
            quietFrames++;
            byte[] pcm16=asrResampler.convert(pcm24k,count);
            if(pcm16.length>0)speechBuf.write(pcm16,0,pcm16.length);
            if(quietFrames>=16 || speechBuf.size()>=16000*2*10){
                byte[] segment=speechBuf.toByteArray();
                speechBuf.reset();
                callerSpeaking=false;
                voicedFrames=0;
                quietFrames=0;
                int gen=guideGen.get();
                worker.execute(()->processCallerAudio(gen,segment));
            }
        }else{
            voicedFrames=0;
        }
    }

    private static boolean isVoiced(byte[] pcm,int n){
        long energy=0;
        for(int i=0;i+1<n;i+=2)energy+=Math.abs((short)((pcm[i]&255)|(pcm[i+1]<<8)));
        return energy>170L*(n/2);
    }

    static byte[] wavWrap(byte[] pcm16k,int sampleRate){
        int dataLen=pcm16k.length;
        ByteBuffer hdr=ByteBuffer.allocate(44+dataLen).order(ByteOrder.LITTLE_ENDIAN);
        hdr.put("RIFF".getBytes(StandardCharsets.US_ASCII));
        hdr.putInt(36+dataLen);
        hdr.put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII));
        hdr.putInt(16);
        hdr.putShort((short)1);
        hdr.putShort((short)1);
        hdr.putInt(sampleRate);
        hdr.putInt(sampleRate*2);
        hdr.putShort((short)2);
        hdr.putShort((short)16);
        hdr.put("data".getBytes(StandardCharsets.US_ASCII));
        hdr.putInt(dataLen);
        hdr.put(pcm16k);
        return hdr.array();
    }

    static byte[] parseSseAudioDelta(String line){
        if(line==null || !line.startsWith("data:"))return null;
        String data=line.substring(5).trim();
        if(data.isEmpty() || "[DONE]".equals(data))return null;
        try{
            JSONObject obj=new JSONObject(data);
            JSONArray choices=obj.optJSONArray("choices");
            if(choices==null || choices.length()==0)return null;
            JSONObject delta=choices.getJSONObject(0).optJSONObject("delta");
            if(delta==null)return null;
            JSONObject audio=delta.optJSONObject("audio");
            if(audio==null)return null;
            String b64=audio.optString("data");
            return b64.isEmpty()?null:Base64.getDecoder().decode(b64);
        }catch(Exception ignored){return null;}
    }

    private void processCallerAudio(int gen,byte[] pcm16k){
        if(closed || gen!=guideGen.get() || pcm16k.length<3200)return;
        Call call=null;
        try{
            String b64=Base64.getEncoder().encodeToString(wavWrap(pcm16k,16000));
            JSONArray content=new JSONArray()
                    .put(obj("type","input_audio","input_audio",obj("data","data:audio/wav;base64,"+b64)))
                    .put(obj("type","text","text","请直接转写这段通话语音内容，不要多余解释。"));
            JSONObject payload=obj("model",Config.MIMO_ASR_MODEL,
                    "messages",new JSONArray().put(obj("role","user","content",content)),
                    "temperature",0.0);
            Request req=authed("/chat/completions").post(RequestBody.create(payload.toString(),JSON_MEDIA)).build();
            call=client.newCall(req);
            activeHttp=call;
            try(Response resp=call.execute()){
                int code=resp.code();
                if(isFatalHttp(code)){main.post(()->fail("小米 MiMo · "+httpFailureText(code)));return;}
                if(!resp.isSuccessful() || resp.body()==null)return;
                JSONObject json=new JSONObject(resp.body().string());
                String callerText=json.getJSONArray("choices").getJSONObject(0).getJSONObject("message").optString("content","").trim();
                if(callerText.isEmpty() || closed || gen!=guideGen.get())return;
                main.post(()->{
                    if(closed)return;
                    lastCaller=callerText;
                    events.transcriptActivity(true,"");
                    appendCaption("来电",callerText);
                });
                runChatTurn(gen,callerText);
            }
        }catch(IOException e){
            if(!closed && (call==null || !call.isCanceled()))main.post(()->fail("小米 MiMo · 网络连接中断"));
        }catch(Exception ignored){}
    }

    private void runChatTurn(int gen,String userText){
        if(closed || ending || gen!=guideGen.get())return;
        Call call=null;
        try{
            history.add(obj("role","user","content",userText));
            JSONArray msgs=new JSONArray().put(obj("role","system","content",instructions()+"\n机主偏好："+rules()));
            for(JSONObject m:history)msgs.put(m);
            JSONObject payload=obj("model",selected.model(),"messages",msgs,"tools",chatTools(),"tool_choice","auto","temperature",0.4);
            Request req=authed("/chat/completions").post(RequestBody.create(payload.toString(),JSON_MEDIA)).build();
            call=client.newCall(req);
            activeHttp=call;
            try(Response resp=call.execute()){
                int code=resp.code();
                if(isFatalHttp(code)){main.post(()->fail("小米 MiMo · "+httpFailureText(code)));return;}
                if(!resp.isSuccessful() || resp.body()==null)return;
                JSONObject message=new JSONObject(resp.body().string()).getJSONArray("choices").getJSONObject(0).getJSONObject("message");
                String reply=message.optString("content","").trim();
                JSONArray toolCalls=message.optJSONArray("tool_calls");
                if(toolCalls!=null && toolCalls.length()>0){
                    main.post(()->{
                        if(closed || ending || gen!=guideGen.get())return;
                        for(int i=0;i<toolCalls.length() && !ending && !closed && gen==guideGen.get();i++){
                            JSONObject tc=toolCalls.optJSONObject(i);
                            if(tc==null)continue;
                            String id=tc.optString("id","mimo-"+gen+"-"+i);
                            JSONObject fn=tc.optJSONObject("function");
                            if(fn==null)continue;
                            try{dispatch(id,fn.optString("name"),new JSONObject(fn.optString("arguments","{}")));}
                            catch(JSONException ignored){}
                        }
                    });
                }
                if(!reply.isEmpty() && !closed && gen==guideGen.get()){
                    history.add(obj("role","assistant","content",reply));
                    main.post(()->{
                        if(closed)return;
                        events.transcriptActivity(false,"");
                        appendCaption("代接",reply);
                    });
                    streamTtsBlocking(reply,false,"");
                }
            }
        }catch(IOException e){
            if(!closed && (call==null || !call.isCanceled()))main.post(()->fail("小米 MiMo · 网络连接中断"));
        }catch(Exception ignored){}
    }

    private void streamTts(String text,boolean preview,String silenceCmd){
        worker.execute(()->streamTtsBlocking(text,preview,silenceCmd));
    }

    private void streamTtsBlocking(String text,boolean preview,String silenceCmd){
        if(closed || text==null || text.isBlank())return;
        Call call=null;
        try{
            JSONArray msgs=new JSONArray()
                    .put(obj("role","user","content","自然放松的大陆日常口语，语速正常偏轻快，像替家人朋友顺手接电话。"))
                    .put(obj("role","assistant","content",text));
            JSONObject payload=obj("model",Config.MIMO_TTS_MODEL,"messages",msgs,
                    "audio",obj("format","pcm16","voice",selected.voice()),"stream",true);
            Request req=authed("/chat/completions").post(RequestBody.create(payload.toString(),JSON_MEDIA)).build();
            call=client.newCall(req);
            activeTts=call;
            try(Response resp=call.execute()){
                int code=resp.code();
                if(!resp.isSuccessful() || resp.body()==null){
                    if(preview || isFatalHttp(code)){
                        main.post(()->fail(preview?"小米 MiMo 试听失败（HTTP "+code+"）":"小米 MiMo · "+httpFailureText(code)));
                    }
                    return;
                }
                BufferedSource src=resp.body().source();
                while(!closed && !src.exhausted()){
                    String line=src.readUtf8Line();
                    if(line==null)break;
                    byte[] pcm=parseSseAudioDelta(line);
                    if(pcm!=null && pcm.length>0){
                        main.post(()->{
                            if(!closed && (!ending || preview))try{events.play(pcm,silenceCmd);}catch(Exception ignored){}
                        });
                    }
                }
                if(preview && !closed)main.post(events::audioDone);
            }
        }catch(Exception e){
            if(!closed && (call==null || !call.isCanceled())){
                main.post(()->fail(preview?"小米 MiMo 试听连接中断":"小米 MiMo · 语音合成连接中断"));
            }
        }
    }

    private void cancelActiveTts(){
        Call tts=activeTts;
        if(tts!=null)tts.cancel();
    }

    private void appendCaption(String role,String words){
        if(words==null || words.isBlank())return;
        if(captions.length()>0)captions.append('\n');
        captions.append(role).append("　").append(words);
        events.captions(captions.toString(),lastCaller);
    }

    @Override public void close(){
        if(closed)return;
        closed=true;
        cancelActiveTts();
        if(activeHttp!=null)activeHttp.cancel();
        worker.shutdownNow();
        super.close();
    }
}

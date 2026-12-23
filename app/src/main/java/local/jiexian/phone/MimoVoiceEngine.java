package local.jiexian.phone;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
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
    private static final OkHttpClient asrClient=client.newBuilder()
            .connectTimeout(4,TimeUnit.SECONDS).readTimeout(6,TimeUnit.SECONDS).callTimeout(7,TimeUnit.SECONDS).build();
    private static final OkHttpClient chatClient=client.newBuilder()
            .connectTimeout(4,TimeUnit.SECONDS).readTimeout(8,TimeUnit.SECONDS).callTimeout(9,TimeUnit.SECONDS).build();
    private static final OkHttpClient ttsClient=client.newBuilder()
            .connectTimeout(4,TimeUnit.SECONDS).readTimeout(8,TimeUnit.SECONDS).callTimeout(20,TimeUnit.SECONDS).build();
    private final ExecutorService worker=Executors.newSingleThreadExecutor();
    private final ExecutorService ttsWorker=Executors.newSingleThreadExecutor();
    private final PcmResampler asrResampler=new PcmResampler(24000,16000);
    private final ByteArrayOutputStream speechBuf=new ByteArrayOutputStream();
    private final List<JSONObject> history=new ArrayList<>();
    private final StringBuilder captions=new StringBuilder();
    private static final class TtsBatch {
        final int ttsGen;
        final AtomicInteger pendingOps=new AtomicInteger();
        TtsBatch(int ttsGen){this.ttsGen=ttsGen;}
    }

    private final AtomicInteger guideGen=new AtomicInteger();
    private final AtomicInteger turnGen=new AtomicInteger();
    private final AtomicInteger ttsGen=new AtomicInteger();
    private final AtomicInteger pendingWorkerTurns=new AtomicInteger();
    private volatile Call activeProbe,activeAsr,activeChat,activeTts;
    private volatile TtsBatch activeBatch;
    private String apiKey="",silenceRequest="",lastCaller="";
    private boolean callerSpeaking,liveBargeInTriggered,pendingReply;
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

    private void postToMain(Runnable action){
        postBatchMain(null,action);
    }

    boolean enqueueMain(Runnable action){
        if(main.post(action))return true;
        if(main.getLooper()==null){
            action.run();
            return true;
        }
        return false;
    }

    private void postBatchMain(TtsBatch batch,Runnable action){
        if(batch!=null)batch.pendingOps.incrementAndGet();
        Runnable wrapped=batch==null?action:()->{
            try{action.run();}
            finally{batch.pendingOps.decrementAndGet();}
        };
        if(!enqueueMain(wrapped) && batch!=null){
            batch.pendingOps.decrementAndGet();
        }
    }

    private void submitWorkerTurn(Runnable task){
        pendingWorkerTurns.incrementAndGet();
        try{
            worker.execute(()->{
                try{task.run();}
                finally{pendingWorkerTurns.decrementAndGet();}
            });
        }catch(RuntimeException rejected){
            pendingWorkerTurns.decrementAndGet();
        }
    }

    private boolean hasActivePlaybackBatch(){
        TtsBatch batch=activeBatch;
        return batch!=null && batch.ttsGen==ttsGen.get() && batch.pendingOps.get()>0;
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
                activeProbe=call;
                if(closed){call.cancel();return;}
                try(Response resp=call.execute()){
                    int code=resp.code();
                    if(!resp.isSuccessful()){postToMain(()->fail("小米 MiMo · "+httpFailureText(code)));return;}
                    postToMain(this::connected);
                }
            }catch(Exception e){
                if(!closed)postToMain(()->fail("小米 MiMo · 连接超时或网络失败"));
            }finally{
                if(activeProbe==call)activeProbe=null;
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
            synchronized(history){
                history.add(obj("role","assistant","content",text));
                pendingReply=false;
            }
        }catch(JSONException ignored){}
        streamTts(text,false,"");
    }

    @Override public synchronized boolean promptSilence(int attempt){
        if(!ready || closed || ending || callerSpeaking
                || pendingWorkerTurns.get()>0 || hasActivePlaybackBatch()
                || activeAsr!=null || activeChat!=null || activeTts!=null)return false;
        String words=attempt==1?"喂，您好，您还在吗？":"喂？听得到吗？没人说话我先挂了哈。";
        final String cmd="mimo-silence-"+(++silenceSeq);
        silenceRequest=cmd;
        postToMain(()->{if(!closed)events.silenceReceipt(cmd,true);});
        appendCaption("代接",words);
        streamTts(words,false,cmd);
        return true;
    }

    @Override public String silenceCommand(){return silenceRequest;}

    void appendUserHistory(String text){
        if(text==null || text.isBlank())return;
        try{
            synchronized(history){
                history.add(obj("role","user","content",text));
                pendingReply=true;
            }
        }catch(JSONException ignored){}
    }

    boolean hasPendingReply(){
        synchronized(history){
            return pendingReply;
        }
    }

    JSONArray buildChatMessages()throws JSONException{
        JSONArray msgs=new JSONArray().put(obj("role","system","content",instructions()+"\n机主偏好："+rules()));
        synchronized(history){
            for(JSONObject m:history){
                String role=m.optString("role");
                if("user".equals(role) && msgs.length()>0){
                    JSONObject prev=msgs.getJSONObject(msgs.length()-1);
                    if("user".equals(prev.optString("role"))){
                        String merged=prev.optString("content")+"\n"+m.optString("content");
                        msgs.put(msgs.length()-1,obj("role","user","content",merged));
                        continue;
                    }
                }
                msgs.put(m);
            }
        }
        return msgs;
    }

    private void cancelObsoleteChat(){
        Call chat=activeChat;
        if(chat!=null)chat.cancel();
    }

    @Override public synchronized boolean guide(String text){
        String trimmed=text==null?"":text.trim();
        if(trimmed.isEmpty() || !ready || closed)return false;
        cancelActiveTts();
        int gen=guideGen.incrementAndGet();
        int turn=turnGen.incrementAndGet();
        cancelObsoleteChat();
        resumeConversation();
        appendCaption("机主指导",trimmed);
        events.guideAccepted(trimmed);
        String prompt=guidePrompt(trimmed);
        submitWorkerTurn(()->{
            if(closed)return;
            appendUserHistory(prompt);
            runChatTurn(gen,turn,true);
        });
        return true;
    }

    @Override public void input(byte[] pcm24k,int count){input(pcm24k,count,true);}

    @Override public synchronized void input(byte[] pcm24k,int count,boolean live){
        if(!ready || closed || events.preview() || count<=0)return;
        boolean voiced=isVoiced(pcm24k,count);
        if(voiced){
            voicedFrames++;
            quietFrames=0;
            if(!callerSpeaking && voicedFrames>=3){
                callerSpeaking=true;
                turnGen.incrementAndGet();
                cancelObsoleteChat();
            }
            if(live && callerSpeaking && !liveBargeInTriggered){
                liveBargeInTriggered=true;
                turnGen.incrementAndGet();
                cancelObsoleteChat();
                cancelActiveTts();
                postToMain(()->{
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
                    int turn=turnGen.incrementAndGet();
                    cancelObsoleteChat();
                    submitWorkerTurn(()->processCallerAudio(gen,turn,segment));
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
                liveBargeInTriggered=false;
                voicedFrames=0;
                quietFrames=0;
                int gen=guideGen.get();
                int turn=turnGen.incrementAndGet();
                cancelObsoleteChat();
                submitWorkerTurn(()->processCallerAudio(gen,turn,segment));
            }
        }else{
            voicedFrames=0;
            liveBargeInTriggered=false;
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

    static boolean hasAudiblePcm(byte[] pcm){
        return pcm!=null && pcm.length>=2 && SilenceMonitor.VoiceFrames.output().feed(pcm,pcm.length);
    }

    String transcribeSegment(byte[] pcm16k){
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
            call=asrClient.newCall(req);
            activeAsr=call;
            if(closed){call.cancel();return null;}
            try(Response resp=call.execute()){
                int code=resp.code();
                if(isFatalHttp(code) || code==400 || code==404){
                    postToMain(()->fail("小米 MiMo · "+httpFailureText(code)));
                    return null;
                }
                if(!resp.isSuccessful() || resp.body()==null)return "";
                JSONObject json=new JSONObject(resp.body().string());
                return json.getJSONArray("choices").getJSONObject(0).getJSONObject("message").optString("content","").trim();
            }
        }catch(IOException e){
            if(!closed)postToMain(()->fail("小米 MiMo · 语音识别超时或连接中断"));
            return null;
        }catch(Exception e){
            if(!closed)android.util.Log.w("ReceptionistVoice","MiMo ASR parse error",e);
            return "";
        }finally{
            if(activeAsr==call)activeAsr=null;
        }
    }

    void processCallerAudioForTest(int gen,int turn,byte[] pcm16k){
        processCallerAudio(gen,turn,pcm16k);
    }

    private void processCallerAudio(int gen,int turn,byte[] pcm16k){
        if(closed)return;
        if(pcm16k.length>=3200){
            String callerText=transcribeSegment(pcm16k);
            if(callerText==null || closed)return;
            if(!callerText.isEmpty()){
                appendUserHistory(callerText);
                postToMain(()->{
                    if(closed)return;
                    lastCaller=callerText;
                    events.transcriptActivity(true,"");
                    appendCaption("来电",callerText);
                });
            }
        }
        if(closed || ending || gen!=guideGen.get() || turn!=turnGen.get() || !hasPendingReply())return;
        runChatTurn(gen,turn,true);
    }

    JSONObject requestChatCompletion(JSONArray msgs)throws Exception{
        JSONObject payload=obj("model",selected.model(),"messages",msgs,"tools",chatTools(),"tool_choice","auto","temperature",0.4);
        Request req=authed("/chat/completions").post(RequestBody.create(payload.toString(),JSON_MEDIA)).build();
        Call call=chatClient.newCall(req);
        activeChat=call;
        if(closed){call.cancel();return null;}
        try(Response resp=call.execute()){
            int code=resp.code();
            if(isFatalHttp(code) || code==400 || code==404){
                postToMain(()->fail("小米 MiMo · "+httpFailureText(code)));
                return null;
            }
            if(!resp.isSuccessful() || resp.body()==null)return null;
            return new JSONObject(resp.body().string()).getJSONArray("choices").getJSONObject(0).getJSONObject("message");
        }finally{
            if(activeChat==call)activeChat=null;
        }
    }

    private void runChatTurn(int gen,int turn,boolean allowToolFollowup){
        if(closed || ending || gen!=guideGen.get() || turn!=turnGen.get())return;
        try{
            JSONArray msgs=buildChatMessages();
            if(closed || ending || gen!=guideGen.get() || turn!=turnGen.get())return;
            JSONObject message=requestChatCompletion(msgs);
            if(message==null || closed || ending || gen!=guideGen.get() || turn!=turnGen.get())return;
            String reply=message.optString("content","").trim();
            JSONArray toolCalls=message.optJSONArray("tool_calls");
            boolean hasTools=toolCalls!=null && toolCalls.length()>0;
            boolean hasFinish=false,hasRecord=false;
            if(hasTools){
                for(int i=0;i<toolCalls.length();i++){
                    JSONObject tc=toolCalls.optJSONObject(i);
                    JSONObject fn=tc==null?null:tc.optJSONObject("function");
                    if(fn==null)continue;
                    if("finish_call".equals(fn.optString("name")))hasFinish=true;
                    else hasRecord=true;
                }
            }
            int myTtsGen;
            synchronized(this){
                if(closed || ending || gen!=guideGen.get() || turn!=turnGen.get())return;
                if(reply.isEmpty() && hasTools){
                    synchronized(history){
                        JSONObject assistantMsg=obj("role","assistant","content","");
                        assistantMsg.put("tool_calls",toolCalls);
                        history.add(assistantMsg);
                        for(int i=0;i<toolCalls.length();i++){
                            JSONObject tc=toolCalls.optJSONObject(i);
                            String id=tc==null?"mimo-"+gen+"-"+turn+"-"+i:tc.optString("id","mimo-"+gen+"-"+turn+"-"+i);
                            history.add(obj("role","tool","tool_call_id",id,"content","已记录"));
                        }
                        pendingReply=!hasFinish;
                    }
                }
                myTtsGen=!reply.isEmpty()?nextTtsStreamLocked():ttsGen.get();
            }
            Runnable applyRecordTools=!hasRecord?null:()->{
                if(closed || ending || gen!=guideGen.get())return;
                for(int i=0;i<toolCalls.length() && !ending && !closed && gen==guideGen.get();i++){
                    JSONObject tc=toolCalls.optJSONObject(i);
                    if(tc==null)continue;
                    String id=tc.optString("id","mimo-"+gen+"-"+turn+"-"+i);
                    JSONObject fn=tc.optJSONObject("function");
                    if(fn==null || "finish_call".equals(fn.optString("name")))continue;
                    try{dispatch(id,fn.optString("name"),new JSONObject(fn.optString("arguments","{}")));}
                    catch(JSONException ignored){}
                }
            };
            Runnable applyFinishTools=!hasFinish?null:()->{
                if(closed || ending || gen!=guideGen.get() || turn!=turnGen.get())return;
                for(int i=0;i<toolCalls.length() && !ending && !closed && gen==guideGen.get() && turn==turnGen.get();i++){
                    JSONObject tc=toolCalls.optJSONObject(i);
                    if(tc==null)continue;
                    String id=tc.optString("id","mimo-"+gen+"-"+turn+"-"+i);
                    JSONObject fn=tc.optJSONObject("function");
                    if(fn==null || !"finish_call".equals(fn.optString("name")))continue;
                    try{dispatch(id,fn.optString("name"),new JSONObject(fn.optString("arguments","{}")));}
                    catch(JSONException ignored){}
                }
            };
            if(!reply.isEmpty()){
                AtomicBoolean replyCommitted=new AtomicBoolean();
                Runnable commitOnFirstAudible=()->{
                    boolean doPost=false;
                    synchronized(MimoVoiceEngine.this){
                        if(closed || ending || gen!=guideGen.get() || turn!=turnGen.get())return;
                        if(!replyCommitted.compareAndSet(false,true))return;
                        synchronized(history){
                            try{
                                JSONObject assistantMsg=obj("role","assistant","content",reply);
                                if(hasTools)assistantMsg.put("tool_calls",toolCalls);
                                history.add(assistantMsg);
                                if(hasTools){
                                    for(int i=0;i<toolCalls.length();i++){
                                        JSONObject tc=toolCalls.optJSONObject(i);
                                        String id=tc==null?"mimo-"+gen+"-"+turn+"-"+i:tc.optString("id","mimo-"+gen+"-"+turn+"-"+i);
                                        history.add(obj("role","tool","tool_call_id",id,"content","已记录"));
                                    }
                                }
                                pendingReply=false;
                                doPost=true;
                            }catch(JSONException ignored){}
                        }
                    }
                    if(doPost && !closed && gen==guideGen.get()){
                        events.transcriptActivity(false,"");
                        appendCaption("代接",reply);
                        if(applyRecordTools!=null)applyRecordTools.run();
                    }
                };
                streamTtsWithGen(reply,false,"",gen,turn,myTtsGen,commitOnFirstAudible,applyFinishTools);
            }else if(hasTools){
                if(applyRecordTools!=null)postToMain(applyRecordTools);
                if(applyFinishTools!=null)postToMain(applyFinishTools);
                if(!hasFinish && allowToolFollowup && !closed && gen==guideGen.get() && turn==turnGen.get()){
                    runChatTurn(gen,turn,false);
                }
            }
        }catch(IOException e){
            if(!closed && gen==guideGen.get() && turn==turnGen.get()){
                postToMain(()->fail("小米 MiMo · 对话生成超时或连接中断"));
            }
        }catch(Exception e){
            if(!closed)android.util.Log.w("ReceptionistVoice","MiMo chat error",e);
        }
    }

    private synchronized int nextTtsStreamLocked(){
        Call prev=activeTts;
        int next=ttsGen.incrementAndGet();
        activeBatch=new TtsBatch(next);
        if(prev!=null)prev.cancel();
        return next;
    }

    private void streamTts(String text,boolean preview,String silenceCmd){
        int gen=guideGen.get();
        int myTtsGen=nextTtsStreamLocked();
        streamTtsWithGen(text,preview,silenceCmd,gen,-1,myTtsGen,null,null);
    }

    void streamTtsWithGen(String text,boolean preview,String silenceCmd,int expectedGen,int expectedTurn,int myTtsGen,Runnable onFirstAudible,Runnable onComplete){
        TtsBatch batch=activeBatch;
        final TtsBatch tracked=(batch!=null && batch.ttsGen==myTtsGen)?batch:null;
        if(tracked!=null)tracked.pendingOps.incrementAndGet();
        try{
            ttsWorker.execute(()->{
                try{
                    streamTtsBlocking(text,preview,silenceCmd,expectedGen,expectedTurn,myTtsGen,tracked,onFirstAudible,onComplete);
                }finally{
                    if(tracked!=null)tracked.pendingOps.decrementAndGet();
                }
            });
        }catch(RuntimeException rejected){
            if(tracked!=null)tracked.pendingOps.decrementAndGet();
        }
    }

    private boolean ttsStillValid(int expectedGen,int expectedTurn,int myTtsGen,boolean preview){
        if(closed || myTtsGen!=ttsGen.get())return false;
        if(!preview && expectedGen>=0 && expectedGen!=guideGen.get())return false;
        if(!preview && expectedTurn>=0 && expectedTurn!=turnGen.get())return false;
        return true;
    }

    BufferedSource openTtsSource(String text,boolean preview,int expectedGen,int expectedTurn,int myTtsGen)throws Exception{
        JSONArray msgs=new JSONArray()
                .put(obj("role","user","content","自然放松的大陆日常口语，语速正常偏轻快，像替家人朋友顺手接电话。"))
                .put(obj("role","assistant","content",text));
        JSONObject payload=obj("model",Config.MIMO_TTS_MODEL,"messages",msgs,
                "audio",obj("format","pcm16","voice",selected.voice()),"stream",true);
        Request req=authed("/chat/completions").post(RequestBody.create(payload.toString(),JSON_MEDIA)).build();
        Call call=ttsClient.newCall(req);
        activeTts=call;
        if(!ttsStillValid(expectedGen,expectedTurn,myTtsGen,preview)){call.cancel();return null;}
        Response resp=call.execute();
        int code=resp.code();
        if(!resp.isSuccessful() || resp.body()==null){
            resp.close();
            if(preview || isFatalHttp(code) || code==400 || code==404){
                postToMain(()->fail(preview?"小米 MiMo 试听失败（HTTP "+code+"）":"小米 MiMo · "+httpFailureText(code)));
            }
            return null;
        }
        return resp.body().source();
    }

    private void streamTtsBlocking(String text,boolean preview,String silenceCmd,int expectedGen,int expectedTurn,int myTtsGen,TtsBatch batch,Runnable onFirstAudible,Runnable onComplete){
        if(!ttsStillValid(expectedGen,expectedTurn,myTtsGen,preview) || text==null || text.isBlank())return;
        try(BufferedSource src=openTtsSource(text,preview,expectedGen,expectedTurn,myTtsGen)){
            if(src==null)return;
            boolean receivedAudio=false,sawDone=false;
            AtomicBoolean audiblePlayed=new AtomicBoolean();
            SilenceMonitor.VoiceFrames voiceFrames=SilenceMonitor.VoiceFrames.output();
            while(ttsStillValid(expectedGen,expectedTurn,myTtsGen,preview) && !src.exhausted()){
                String line=src.readUtf8Line();
                if(line==null)break;
                if(line.startsWith("data:") && "[DONE]".equals(line.substring(5).trim())){sawDone=true;break;}
                byte[] pcm=parseSseAudioDelta(line);
                if(pcm!=null && pcm.length>0 && ttsStillValid(expectedGen,expectedTurn,myTtsGen,preview)){
                    receivedAudio=true;
                    postBatchMain(batch,()->{
                        boolean commitNow=false;
                        synchronized(MimoVoiceEngine.this){
                            if(ttsStillValid(expectedGen,expectedTurn,myTtsGen,preview) && (!ending || preview)){
                                boolean played=false;
                                try{events.play(pcm,silenceCmd);played=true;}catch(Exception ignored){}
                                if(played && (audiblePlayed.get() || voiceFrames.feed(pcm,pcm.length))){
                                    if(!audiblePlayed.getAndSet(true)){
                                        commitNow=onFirstAudible!=null;
                                    }
                                }
                            }
                        }
                        if(commitNow)onFirstAudible.run();
                    });
                }
            }
            if(preview && !closed){
                if(receivedAudio && sawDone)postBatchMain(batch,events::audioDone);
                else if(myTtsGen==ttsGen.get())postBatchMain(batch,()->fail("小米 MiMo 试听未完整结束"));
            }else if(onComplete!=null && ttsStillValid(expectedGen,expectedTurn,myTtsGen,false) && receivedAudio && sawDone){
                postBatchMain(batch,()->{
                    if(audiblePlayed.get() && ttsStillValid(expectedGen,expectedTurn,myTtsGen,false))onComplete.run();
                });
            }
        }catch(Exception e){
            if(!closed && ttsStillValid(expectedGen,expectedTurn,myTtsGen,preview)){
                postBatchMain(batch,()->fail(preview?"小米 MiMo 试听连接中断":"小米 MiMo · 语音合成超时或连接中断"));
            }
        }finally{
            activeTts=null;
        }
    }

    private synchronized void cancelActiveTts(){
        ttsGen.incrementAndGet();
        activeBatch=null;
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
        if(activeProbe!=null)activeProbe.cancel();
        if(activeAsr!=null)activeAsr.cancel();
        if(activeChat!=null)activeChat.cancel();
        worker.shutdownNow();
        ttsWorker.shutdownNow();
        super.close();
    }
}

package local.jiexian.phone;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import okhttp3.*;
import okio.ByteString;
import org.json.*;

/**
 * Volcengine Doubao End-to-End Realtime Voice Dialogue engine (v3 binary frame protocol).
 * Endpoint: wss://openspeech.bytedance.com/api/v3/realtime/dialogue
 */
class DoubaoLiveEngine extends SocketVoiceEngine {
    static final String DEFAULT_URL="wss://openspeech.bytedance.com/api/v3/realtime/dialogue";

    static final int MSG_CLIENT_FULL=0x01, MSG_CLIENT_AUDIO=0x02, MSG_SERVER_FULL=0x09, MSG_SERVER_AUDIO=0x0B, MSG_SERVER_ERROR=0x0F;
    static final int FLAG_WITH_EVENT=0x04;
    static final int SER_RAW=0x00, SER_JSON=0x01;
    static final int COMP_NONE=0x00, COMP_GZIP=0x01;

    static final int EVT_START_CONNECTION=1, EVT_FINISH_CONNECTION=2;
    static final int EVT_CONNECTION_STARTED=50, EVT_CONNECTION_FAILED=51, EVT_CONNECTION_FINISHED=52;
    static final int EVT_START_SESSION=100, EVT_CANCEL_SESSION=101, EVT_FINISH_SESSION=102;
    static final int EVT_SESSION_STARTED=150, EVT_SESSION_FINISHED=152, EVT_SESSION_FAILED=153;
    static final int EVT_TASK_REQUEST=200;
    static final int EVT_SAY_HELLO=300;
    static final int EVT_TTS_SENTENCE_START=350, EVT_TTS_SENTENCE_END=351, EVT_TTS_RESPONSE=352, EVT_TTS_ENDED=359;
    static final int EVT_ASR_INFO=450, EVT_ASR_RESPONSE=451, EVT_ASR_ENDED=459;
    static final int EVT_CHAT_TTS_TEXT=500, EVT_CHAT_TEXT_QUERY=501;
    static final int EVT_CHAT_RESPONSE=550, EVT_CHAT_ENDED=559;

    record Frame(int msgType,int flags,int serialization,int compression,int eventId,String sessionId,int errorCode,byte[] payload){
        String payloadText(){return payload==null?"":new String(payload,StandardCharsets.UTF_8);}
    }

    private final PcmResampler inputConverter=new PcmResampler(24000,16000);
    private String sessionId="",silenceRequest="",lastCaller="",sessionCallerContext="",pendingSpeakInstruction=null,activeReplyId="",latestQuestionId="";
    private final StringBuilder captions=new StringBuilder(),currentAgent=new StringBuilder(),currentCaller=new StringBuilder();
    private final java.util.Set<String> invalidatedReplyIds=new java.util.HashSet<>();
    private volatile boolean sessionReady;
    private boolean silenceInFlight,previewCompleted,turnInterrupted,replyStreaming,hasUnansweredAsr;
    private int silenceSeq,finishSeq,turnGeneration,activeTurnGeneration,staleStreamsToDrain;
    private static final int MAX_GUNZIP_BYTES=2*1024*1024;
    private static final Pattern NEGATED_HANGUP=Pattern.compile("(?:别|不要|不用|先别|切勿|莫)[^，。！？,.!?]{0,4}(?:挂电话|挂断|挂了)|不需要(?:客气|谢|多礼|这么客气)");
    private static final Pattern EXPLICIT_CLOSING=Pattern.compile(
            "(?:(?:这边|那我|我就|我先)?(?:先挂了|先挂断了|挂了哈|挂了吧|先挂电话了)[。！!~～哈吧呀]*$"
            +"|(?:不需要|不用了)[，,、 ]*(?:谢谢|多谢)?[，,、 ]*(?:再见|拜拜|先挂了)[。！!~～]*$"
            +"|(?:好的|收到|明白|记下了)[^。！？!?]{0,12}(?:再见|拜拜|先挂了)[。！!~～]*$"
            +"|请?(?:不要|别)再打(?:过来|来了|电话)?[了。！!~～]*$)");
    private static final Pattern CAT_COLLECT=Pattern.compile("催收|逾期|欠款|还款|违约");
    private static final Pattern CAT_HARASS=Pattern.compile("贷款|额度|授信|理财|保险|办卡|优惠|回馈|课程|买房|商铺|推销|营销|推广");
    private static final Pattern CAT_DELIVERY=Pattern.compile("快递|顺丰|京东|菜鸟|驿站|丰巢|外卖|美团|饿了么|骑手|取件|派件|快件|闪送|放在");
    private static final Pattern CAT_ACQUAINT=Pattern.compile("微信|回电|开会|面试|合作|找你|告诉");

    DoubaoLiveEngine(Config config,Events events,String context,Selection selected){
        super(config,events,selected,context);
    }

    @Override Request request(String key){
        String appId=resolvedAppId();
        String resourceId=resolvedResourceId();
        String appKey=config==null?Config.DOUBAO_APP_KEY:config.appKey(provider);
        return new Request.Builder()
                .url(resolvedBaseUrl(DEFAULT_URL))
                .header("X-Api-App-ID",appId)
                .header("X-Api-App-Key",appKey)
                .header("X-Api-Access-Key",key)
                .header("X-Api-Resource-Id",resourceId)
                .header("X-Api-Connect-Id",UUID.randomUUID().toString())
                .build();
    }

    static byte[] encodeConnectionEvent(int eventId,String json){
        byte[] payload=json==null?new byte[0]:json.getBytes(StandardCharsets.UTF_8);
        ByteBuffer buf=ByteBuffer.allocate(12+payload.length).order(ByteOrder.BIG_ENDIAN);
        buf.put((byte)0x11);
        buf.put((byte)((MSG_CLIENT_FULL<<4)|FLAG_WITH_EVENT));
        buf.put((byte)((SER_JSON<<4)|COMP_NONE));
        buf.put((byte)0x00);
        buf.putInt(eventId);
        buf.putInt(payload.length);
        buf.put(payload);
        return buf.array();
    }

    static byte[] encodeSessionEvent(int msgType,int eventId,String sessionId,byte[] payload,boolean json){
        byte[] sidBytes=sessionId==null?new byte[0]:sessionId.getBytes(StandardCharsets.UTF_8);
        byte[] body=payload==null?new byte[0]:payload;
        ByteBuffer buf=ByteBuffer.allocate(16+sidBytes.length+body.length).order(ByteOrder.BIG_ENDIAN);
        buf.put((byte)0x11);
        buf.put((byte)((msgType<<4)|FLAG_WITH_EVENT));
        buf.put((byte)(((json?SER_JSON:SER_RAW)<<4)|COMP_NONE));
        buf.put((byte)0x00);
        buf.putInt(eventId);
        buf.putInt(sidBytes.length);
        buf.put(sidBytes);
        buf.putInt(body.length);
        buf.put(body);
        return buf.array();
    }

    static Frame decodeFrame(byte[] raw)throws IOException{
        if(raw==null || raw.length<4)throw new IOException("Doubao frame too short");
        ByteBuffer buf=ByteBuffer.wrap(raw).order(ByteOrder.BIG_ENDIAN);
        int b0=buf.get()&0xFF;
        int headerWords=b0&0x0F;
        int headerBytes=Math.max(4,headerWords*4);
        int b1=buf.get()&0xFF;
        int msgType=(b1>>4)&0x0F;
        int flags=b1&0x0F;
        int b2=buf.get()&0xFF;
        int serialization=(b2>>4)&0x0F;
        int compression=b2&0x0F;
        buf.get(); // reserved
        if(headerBytes>4 && buf.remaining()>=headerBytes-4)buf.position(headerBytes);

        if(msgType==MSG_SERVER_ERROR){
            int errCode=buf.remaining()>=4?buf.getInt():-1;
            int len=buf.remaining()>=4?buf.getInt():buf.remaining();
            len=Math.max(0,Math.min(len,buf.remaining()));
            byte[] payload=new byte[len];
            buf.get(payload);
            if(compression==COMP_GZIP)payload=gunzip(payload);
            return new Frame(msgType,flags,serialization,compression,0,"",errCode,payload);
        }

        int eventId=0;
        if((flags&0x03)!=0 && buf.remaining()>=4)buf.getInt(); // optional sequence number
        if((flags&FLAG_WITH_EVENT)!=0 && buf.remaining()>=4)eventId=buf.getInt();
        String id="";
        if(buf.remaining()>=4){
            int maybeIdLen=buf.getInt();
            // Connection-level events 50..52 and Session-level events >=100 carry an optional string id before payload length.
            boolean hasStringId=(eventId>=50) && maybeIdLen>=0 && maybeIdLen<=256 && buf.remaining()>=maybeIdLen+4;
            if(hasStringId){
                byte[] idBytes=new byte[maybeIdLen];
                buf.get(idBytes);
                id=new String(idBytes,StandardCharsets.UTF_8);
                int payloadLen=buf.getInt();
                payloadLen=Math.max(0,Math.min(payloadLen,buf.remaining()));
                byte[] payload=new byte[payloadLen];
                buf.get(payload);
                if(compression==COMP_GZIP)payload=gunzip(payload);
                return new Frame(msgType,flags,serialization,compression,eventId,id,0,payload);
            }else{
                int payloadLen=Math.max(0,Math.min(maybeIdLen,buf.remaining()));
                byte[] payload=new byte[payloadLen];
                buf.get(payload);
                if(compression==COMP_GZIP)payload=gunzip(payload);
                return new Frame(msgType,flags,serialization,compression,eventId,"",0,payload);
            }
        }
        return new Frame(msgType,flags,serialization,compression,eventId,"",0,new byte[0]);
    }

    private static byte[] gunzip(byte[] compressed)throws IOException{
        if(compressed.length==0)return compressed;
        try(GZIPInputStream in=new GZIPInputStream(new ByteArrayInputStream(compressed));
            ByteArrayOutputStream out=new ByteArrayOutputStream()){
            byte[] tmp=new byte[1024];
            int n,total=0;
            while((n=in.read(tmp))>=0){
                total+=n;
                if(total>MAX_GUNZIP_BYTES)throw new IOException("Doubao GZIP frame exceeds limit");
                out.write(tmp,0,n);
            }
            return out.toByteArray();
        }
    }

    private volatile WebSocket activeSocket;

    @Override public void open(int ms,String temporaryKey){
        if(resolvedAppId().isEmpty()){
            fail("请先填写字节豆包 App ID");
            return;
        }
        super.open(ms,temporaryKey);
    }

    @Override public void onOpen(WebSocket ws,Response response){
        activeSocket=ws;
        main.post(()->{
            if(closed)return;
            ws.send(ByteString.of(encodeConnectionEvent(EVT_START_CONNECTION,"{}")));
        });
    }

    @Override public void onMessage(WebSocket ws,ByteString bytes){
        byte[] raw=bytes.toByteArray();
        main.post(()->{
            if(closed)return;
            try{handleFrame(decodeFrame(raw));}
            catch(Exception e){fail("无法解析豆包语音数据包");}
        });
    }

    @Override void handle(JSONObject event){}

    private boolean sendBinary(byte[] data){
        if(closed || activeSocket==null)return false;
        if(activeSocket.send(ByteString.of(data)))return true;
        main.post(()->fail("豆包语音连接已断开"));
        return false;
    }

    private void startSession()throws JSONException{
        sessionId=UUID.randomUUID().toString();
        sessionCallerContext=currentCallerContext();
        String systemRole=instructions()+(events.preview()?"":"\n机主偏好："+rules()
                +"\n【结束通话约定】本通道无工具调用：当确认为推销骚扰、催收，或已记清配送/取件信息准备结束，或机主指示挂断时，请用简短自然的口吻说一句结束语（例如「不需要，谢谢，再见」「好的收到，这边先挂了」）来结束本通电话。");
        JSONObject payload=obj(
                "dialog",obj(
                        "bot_name","接线员",
                        "system_role",systemRole,
                        "extra",obj("model",selected.model())
                ),
                "tts",obj(
                        "speaker",selected.voice(),
                        "audio_config",obj("format","pcm_s16le","sample_rate",24000,"channel",1)
                )
        );
        sendBinary(encodeSessionEvent(MSG_CLIENT_FULL,EVT_START_SESSION,sessionId,payload.toString().getBytes(StandardCharsets.UTF_8),true));
    }

    @Override public void updateCallerContext(String context){
        super.updateCallerContext(context);
    }

    @Override public void speak(String instruction){
        if(closed)return;
        if(!sessionReady){
            pendingSpeakInstruction=instruction;
            return;
        }
        pendingSpeakInstruction=null;
        try{
            if(events.preview()){
                JSONObject hello=obj("content",events.previewTarget().isEmpty()?greeting():events.previewTarget());
                sendBinary(encodeSessionEvent(MSG_CLIENT_FULL,EVT_SAY_HELLO,sessionId,hello.toString().getBytes(StandardCharsets.UTF_8),true));
            }else if(instruction!=null && instruction.contains("开场白")){
                if("尚未确定".equals(sessionCallerContext) && !"尚未确定".equals(currentCallerContext())){
                    sessionCallerContext=currentCallerContext();
                    String syncPrompt="【来电身份更新：本通电话通讯录判断为「"+sessionCallerContext+"」，机主偏好："+JSONObject.quote(rules())
                            +"】现在请只原样说出这句开场白，不要多说任何其他内容："+JSONObject.quote(greeting());
                    JSONObject query=obj("content",syncPrompt);
                    sendBinary(encodeSessionEvent(MSG_CLIENT_FULL,EVT_CHAT_TEXT_QUERY,sessionId,query.toString().getBytes(StandardCharsets.UTF_8),true));
                }else{
                    JSONObject hello=obj("content",greeting());
                    sendBinary(encodeSessionEvent(MSG_CLIENT_FULL,EVT_SAY_HELLO,sessionId,hello.toString().getBytes(StandardCharsets.UTF_8),true));
                }
            }else{
                JSONObject query=obj("content",instruction);
                sendBinary(encodeSessionEvent(MSG_CLIENT_FULL,EVT_CHAT_TEXT_QUERY,sessionId,query.toString().getBytes(StandardCharsets.UTF_8),true));
            }
        }catch(JSONException e){fail("无法发送豆包开场请求");}
    }

    @Override public boolean promptSilence(int attempt){
        if(!sessionReady || closed || ending)return false;
        try{
            String words=attempt==1?"喂，您好，您还在吗？":"喂？听得到吗？没人说话我先挂了哈。";
            silenceRequest="doubao-silence-"+(++silenceSeq);
            silenceInFlight=true;
            JSONObject body=obj("start",true,"content",words,"end",true);
            if(!sendBinary(encodeSessionEvent(MSG_CLIENT_FULL,EVT_CHAT_TTS_TEXT,sessionId,body.toString().getBytes(StandardCharsets.UTF_8),true))){
                silenceInFlight=false;silenceRequest="";return false;
            }
            final String cmd=silenceRequest;
            main.post(()->{if(!closed)events.silenceReceipt(cmd,true);});
            return true;
        }catch(JSONException e){return false;}
    }

    @Override public String silenceCommand(){return silenceRequest;}

    @Override public synchronized boolean guide(String text){
        String trimmed=text==null?"":text.trim();
        if(trimmed.isEmpty() || !sessionReady || closed)return false;
        try{
            JSONObject body=obj("content",guidePrompt(trimmed));
            if(!sendBinary(encodeSessionEvent(MSG_CLIENT_FULL,EVT_CHAT_TEXT_QUERY,sessionId,body.toString().getBytes(StandardCharsets.UTF_8),true)))
                return false;
            resumeConversation();
            invalidateActiveReply(true);
            appendCaption("机主指导",trimmed,false);
            events.guideAccepted(trimmed);
            return true;
        }catch(JSONException e){return false;}
    }

    @Override public synchronized void input(byte[] pcm24k,int count){
        if(!sessionReady || closed || count<=0)return;
        byte[] pcm16k=inputConverter.convert(pcm24k,count);
        if(pcm16k.length==0)return;
        sendBinary(encodeSessionEvent(MSG_CLIENT_AUDIO,EVT_TASK_REQUEST,sessionId,pcm16k,false));
    }

    private void appendCaption(String role,String delta,boolean incremental){
        if(delta==null || delta.isEmpty())return;
        if("代接".equals(role)){
            if(incremental)currentAgent.append(delta);
            else{currentAgent.setLength(0);currentAgent.append(delta);}
        }else if("来电".equals(role)){
            if(!incremental){
                currentCaller.setLength(0);currentCaller.append(delta);
                lastCaller=delta;
            }else{
                currentCaller.append(delta);
                lastCaller=currentCaller.toString();
            }
        }
        if(!"机主指导".equals(role) && !delta.isBlank())events.transcriptActivity("来电".equals(role),silenceInFlight?silenceRequest:"");
        if(!incremental){
            if(captions.length()>0)captions.append('\n');
            captions.append(role).append("　").append(delta);
        }else{
            String prefix=role+"　";
            int lastNl=captions.lastIndexOf("\n");
            String tail=lastNl<0?captions.toString():captions.substring(lastNl+1);
            if(!tail.startsWith(prefix)){
                if(captions.length()>0)captions.append('\n');
                captions.append(prefix);
            }
            captions.append(delta);
        }
        events.captions(captions.toString(),lastCaller);
    }

    private void invalidateActiveReply(boolean fromGuide){
        turnGeneration++;
        turnInterrupted=true;
        currentAgent.setLength(0);
        if(!activeReplyId.isEmpty()){
            invalidatedReplyIds.add(activeReplyId);
            activeReplyId="";
        }
        if(!latestQuestionId.isEmpty()){
            invalidatedReplyIds.add(latestQuestionId);
            latestQuestionId="";
        }
        if(replyStreaming || hasUnansweredAsr){
            staleStreamsToDrain++;
            replyStreaming=false;
            hasUnansweredAsr=false;
        }
    }
    private void observeQuestionId(String qid){
        if(qid==null || qid.isEmpty())return;
        if(!latestQuestionId.isEmpty() && !latestQuestionId.equals(qid)){
            invalidatedReplyIds.add(latestQuestionId);
        }
        latestQuestionId=qid;
    }

    private boolean acceptAgentJson(JSONObject json){
        String qid=json.optString("question_id","");
        String rid=json.optString("reply_id",qid);
        if((!qid.isEmpty() && invalidatedReplyIds.contains(qid)) || (!rid.isEmpty() && invalidatedReplyIds.contains(rid))){
            return false;
        }
        hasUnansweredAsr=false;
        if(!rid.isEmpty()){
            if(!rid.equals(activeReplyId)){
                activeReplyId=rid;
                staleStreamsToDrain=0;
                activeTurnGeneration=turnGeneration;
                turnInterrupted=false;
            }
            replyStreaming=true;
            return !turnInterrupted && activeTurnGeneration==turnGeneration;
        }
        if(staleStreamsToDrain>0)return false;
        if(!replyStreaming){
            activeTurnGeneration=turnGeneration;
            turnInterrupted=false;
            replyStreaming=true;
        }
        return !turnInterrupted && activeTurnGeneration==turnGeneration;
    }

    void handleFrame(Frame frame)throws Exception{
        if(frame.msgType()==MSG_SERVER_ERROR){
            fail("字节豆包 · 错误("+frame.errorCode()+") "+frame.payloadText());
            return;
        }
        switch(frame.eventId()){
            case EVT_CONNECTION_STARTED -> startSession();
            case EVT_CONNECTION_FAILED -> fail("字节豆包 · 鉴权或建连失败："+frame.payloadText());
            case EVT_SESSION_STARTED -> {
                if(!frame.sessionId().isEmpty() && !frame.sessionId().equals(sessionId))break;
                sessionReady=true;
                connected();
                if(pendingSpeakInstruction!=null){
                    String pending=pendingSpeakInstruction;
                    pendingSpeakInstruction=null;
                    speak(pending);
                }
            }
            case EVT_SESSION_FINISHED -> {
                if(!frame.sessionId().isEmpty() && !frame.sessionId().equals(sessionId))break;
                if(!closed && !ending && sessionReady)fail("字节豆包 · 会话已结束");
            }
            case EVT_SESSION_FAILED,599 -> fail("字节豆包 · 会话异常："+frame.payloadText());
            case EVT_TTS_RESPONSE -> {
                if(!ending && staleStreamsToDrain==0 && frame.payload().length>0){
                    replyStreaming=true;
                    events.play(frame.payload(),silenceInFlight?silenceRequest:"");
                }
            }
            case EVT_TTS_SENTENCE_START -> {
                JSONObject json=new JSONObject(frame.payloadText());
                if(!acceptAgentJson(json))break;
                String txt=json.optString("text");
                if(!txt.isEmpty())appendCaption("代接",txt,false);
            }
            case EVT_CHAT_RESPONSE -> {
                JSONObject json=new JSONObject(frame.payloadText());
                if(!acceptAgentJson(json))break;
                String txt=json.optString("content");
                if(!txt.isEmpty())appendCaption("代接",txt,true);
            }
            case EVT_TTS_ENDED -> {
                String payloadTxt=frame.payloadText();
                if(!payloadTxt.isEmpty() && payloadTxt.trim().startsWith("{")){
                    JSONObject endJson=new JSONObject(payloadTxt);
                    String endRid=endJson.optString("reply_id",endJson.optString("question_id",""));
                    if(!endRid.isEmpty() && invalidatedReplyIds.contains(endRid)){
                        if(staleStreamsToDrain>0)staleStreamsToDrain--;
                        replyStreaming=false;
                        currentAgent.setLength(0);
                        break;
                    }
                }
                if(staleStreamsToDrain>0){
                    staleStreamsToDrain--;
                    replyStreaming=false;
                    currentAgent.setLength(0);
                    break;
                }
                replyStreaming=false;
                activeReplyId="";
                boolean wasSilence=silenceInFlight;
                silenceInFlight=false;
                if(events.preview() && !previewCompleted){
                    previewCompleted=true;
                    events.audioDone();
                    return;
                }
                if(!wasSilence && !ending && !closed && !turnInterrupted && activeTurnGeneration==turnGeneration){
                    maybeFinishFromTurn();
                }
                currentAgent.setLength(0);
            }
            case EVT_ASR_INFO -> {
                invalidateActiveReply(false);
                String payloadTxt=frame.payloadText();
                if(!payloadTxt.isEmpty() && payloadTxt.trim().startsWith("{")){
                    observeQuestionId(new JSONObject(payloadTxt).optString("question_id",""));
                }
                hasUnansweredAsr=true;
                if(!events.preview())events.interrupt();
            }
            case EVT_ASR_RESPONSE -> {
                JSONObject obj=new JSONObject(frame.payloadText());
                observeQuestionId(obj.optString("question_id",""));
                hasUnansweredAsr=true;
                JSONArray results=obj.optJSONArray("results");
                if(results!=null && results.length()>0){
                    String txt=results.getJSONObject(0).optString("text");
                    if(!txt.isEmpty())appendCaption("来电",txt,false);
                }
            }
            case EVT_ASR_ENDED -> {
                String payloadTxt=frame.payloadText();
                if(!payloadTxt.isEmpty() && payloadTxt.trim().startsWith("{")){
                    observeQuestionId(new JSONObject(payloadTxt).optString("question_id",""));
                }
                hasUnansweredAsr=true;
            }
        }
    }

    static boolean isExplicitClosingReply(String agentText,String callerContext){
        if(agentText==null || "通讯录熟人".equals(callerContext))return false;
        String agent=agentText.trim();
        if(agent.isEmpty() || agent.endsWith("?") || agent.endsWith("？") || agent.matches(".*[吗呢][。！! ]*$"))return false;
        if(NEGATED_HANGUP.matcher(agent).find())return false;
        return EXPLICIT_CLOSING.matcher(agent).find();
    }

    private void maybeFinishFromTurn(){
        String agent=currentAgent.toString().trim();
        String caller=lastCaller.trim();
        if(caller.isEmpty() || !isExplicitClosingReply(agent,currentCallerContext()))return;
        String combined=caller+" "+agent;
        String category=CAT_COLLECT.matcher(combined).find()?"催收"
                :CAT_HARASS.matcher(combined).find()?"骚扰"
                :CAT_DELIVERY.matcher(combined).find()?"配送"
                :CAT_ACQUAINT.matcher(combined).find()?"熟人":"其他";
        String note=caller.length()>40?caller.substring(0,40):caller;
        try{
            dispatch("doubao-finish-"+(++finishSeq),"finish_call",obj("category",category,"note",note));
        }catch(Exception ignored){}
    }

    @Override public void close(){
        if(closed)return;
        final WebSocket ws=activeSocket;
        sessionReady=false;
        pendingSpeakInstruction=null;
        if(ws==null){
            super.close();
            return;
        }
        try{
            if(!sessionId.isEmpty()){
                ws.send(ByteString.of(encodeSessionEvent(MSG_CLIENT_FULL,EVT_FINISH_SESSION,sessionId,"{}".getBytes(StandardCharsets.UTF_8),true)));
            }
            ws.send(ByteString.of(encodeConnectionEvent(EVT_FINISH_CONNECTION,"{}")));
        }catch(Exception ignored){}
        finishSocket(true);
        main.postDelayed(ws::cancel,1500);
    }
}

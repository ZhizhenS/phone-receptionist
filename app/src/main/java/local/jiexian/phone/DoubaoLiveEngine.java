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
    private String sessionId="",silenceRequest="",lastCaller="";
    private final StringBuilder captions=new StringBuilder(),currentAgent=new StringBuilder(),currentCaller=new StringBuilder();
    private boolean sessionReady,silenceInFlight,previewCompleted;
    private int silenceSeq,finishSeq;
    private static final Pattern CLOSING_REPLY=Pattern.compile("先挂了|先挂断|挂电话|挂了吧|再见|不需要.{0,6}谢谢|不要再打");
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
            int n;
            while((n=in.read(tmp))>=0)out.write(tmp,0,n);
            return out.toByteArray();
        }
    }

    private WebSocket activeSocket;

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

    @Override public void speak(String instruction){
        if(!sessionReady || closed)return;
        try{
            if(events.preview()){
                JSONObject hello=obj("content",events.previewTarget().isEmpty()?greeting():events.previewTarget());
                sendBinary(encodeSessionEvent(MSG_CLIENT_FULL,EVT_SAY_HELLO,sessionId,hello.toString().getBytes(StandardCharsets.UTF_8),true));
            }else if(instruction!=null && instruction.contains("开场白")){
                JSONObject hello=obj("content",greeting());
                sendBinary(encodeSessionEvent(MSG_CLIENT_FULL,EVT_SAY_HELLO,sessionId,hello.toString().getBytes(StandardCharsets.UTF_8),true));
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

    void handleFrame(Frame frame)throws Exception{
        if(frame.msgType()==MSG_SERVER_ERROR){
            fail("字节豆包 · 错误("+frame.errorCode()+") "+frame.payloadText());
            return;
        }
        switch(frame.eventId()){
            case EVT_CONNECTION_STARTED -> startSession();
            case EVT_CONNECTION_FAILED -> fail("字节豆包 · 鉴权或建连失败："+frame.payloadText());
            case EVT_SESSION_STARTED -> {sessionReady=true;connected();}
            case EVT_SESSION_FAILED -> fail("字节豆包 · 会话启动失败："+frame.payloadText());
            case EVT_TTS_RESPONSE -> {
                if(!ending && frame.payload().length>0){
                    events.play(frame.payload(),silenceInFlight?silenceRequest:"");
                }
            }
            case EVT_TTS_SENTENCE_START -> {
                String txt=new JSONObject(frame.payloadText()).optString("text");
                if(!txt.isEmpty())appendCaption("代接",txt,false);
            }
            case EVT_CHAT_RESPONSE -> {
                String txt=new JSONObject(frame.payloadText()).optString("content");
                if(!txt.isEmpty())appendCaption("代接",txt,true);
            }
            case EVT_TTS_ENDED -> {
                boolean wasSilence=silenceInFlight;
                silenceInFlight=false;
                if(events.preview() && !previewCompleted){
                    previewCompleted=true;
                    events.audioDone();
                    return;
                }
                if(!wasSilence && !ending && !closed)maybeFinishFromTurn();
                currentAgent.setLength(0);
            }
            case EVT_ASR_INFO -> {
                if(!events.preview())events.interrupt();
            }
            case EVT_ASR_RESPONSE -> {
                JSONObject obj=new JSONObject(frame.payloadText());
                JSONArray results=obj.optJSONArray("results");
                if(results!=null && results.length()>0){
                    String txt=results.getJSONObject(0).optString("text");
                    if(!txt.isEmpty())appendCaption("来电",txt,false);
                }
            }
        }
    }

    private void maybeFinishFromTurn(){
        String agent=currentAgent.toString().trim();
        String caller=lastCaller.trim();
        if(caller.isEmpty() || agent.isEmpty() || !CLOSING_REPLY.matcher(agent).find())return;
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
        if(activeSocket!=null){
            try{
                if(sessionReady && !sessionId.isEmpty()){
                    activeSocket.send(ByteString.of(encodeSessionEvent(MSG_CLIENT_FULL,EVT_FINISH_SESSION,sessionId,"{}".getBytes(StandardCharsets.UTF_8),true)));
                }
                activeSocket.send(ByteString.of(encodeConnectionEvent(EVT_FINISH_CONNECTION,"{}")));
            }catch(Exception ignored){}
        }
        sessionReady=false;
        super.close();
    }
}

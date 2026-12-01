package local.jiexian.phone;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.zip.GZIPOutputStream;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public class DomesticEnginesTest {
    @Test public void configCoversAllFiveLiveProvidersAndUrlValidation(){
        assertEquals("https://api.xiaomimimo.com/v1",Config.normalizedUrl("https://api.xiaomimimo.com/v1///","fallback"));
        assertEquals("wss://ws123.cn-beijing.maas.aliyuncs.com/api-ws/v1/realtime",
                Config.normalizedUrl("wss://ws123.cn-beijing.maas.aliyuncs.com/api-ws/v1/realtime/","fallback"));
        assertEquals("fallback",Config.normalizedUrl("http://insecure.example.com","fallback"));
        assertEquals("fallback",Config.normalizedUrl("https://bad host","fallback"));
        assertEquals("fallback",Config.normalizedUrl("wss://bad host/ws","fallback"));
        assertEquals("fallback",Config.normalizedUrl("https://","fallback"));
        assertEquals("fallback",Config.normalizedUrl("   ","fallback"));
        assertTrue(Config.isValidUrl("https://api.xiaomimimo.com/v1"));
        assertTrue(Config.isValidUrl("wss://dashscope.aliyuncs.com/api-ws/v1/realtime"));
        assertFalse(Config.isValidUrl("https://bad host"));
        assertEquals("阿里云百炼",Config.providerDisplayName(Config.QWEN));
        assertEquals("字节豆包",Config.providerDisplayName(Config.DOUBAO));
        assertEquals("小米 MiMo",Config.providerDisplayName(Config.MIMO));
        assertTrue(Config.voices(Config.QWEN).length>=4);
        assertTrue(Config.voices(Config.DOUBAO).length>=4);
        assertTrue(Config.voices(Config.MIMO).length>=4);
    }

    @Test public void qwenSessionUpdateConfiguresPcm16AndTools()throws Exception{
        JSONObject live=QwenRealtimeEngine.buildSessionUpdate("Cherry","规则",SocketVoiceEngine.tools(false),false);
        assertEquals("session.update",live.getString("type"));
        JSONObject session=live.getJSONObject("session");
        assertEquals("Cherry",session.getString("voice"));
        assertEquals("pcm16",session.getString("input_audio_format"));
        assertEquals("pcm24",session.getString("output_audio_format"));
        assertEquals(16000,session.getJSONObject("audio").getJSONObject("input").getJSONObject("format").getInt("sample_rate"));
        assertTrue(session.has("tools"));
        assertEquals("qwen3-asr-flash-realtime",session.getJSONObject("input_audio_transcription").getString("model"));
        assertEquals("server_vad",session.getJSONObject("turn_detection").getString("type"));

        JSONObject preview=QwenRealtimeEngine.buildSessionUpdate("Ethan","试听",new JSONArray(),true);
        JSONObject pSession=preview.getJSONObject("session");
        assertTrue(pSession.isNull("turn_detection"));
        assertFalse(pSession.has("tools"));
    }

    @Test public void doubaoBinaryFramesEncodeAndDecodeIncludingGzipAndErrors()throws Exception{
        byte[] startConn=DoubaoLiveEngine.encodeConnectionEvent(DoubaoLiveEngine.EVT_START_CONNECTION,"{}");
        DoubaoLiveEngine.Frame f1=DoubaoLiveEngine.decodeFrame(startConn);
        assertEquals(DoubaoLiveEngine.MSG_CLIENT_FULL,f1.msgType());
        assertEquals(DoubaoLiveEngine.EVT_START_CONNECTION,f1.eventId());
        assertEquals("{}",f1.payloadText());

        byte[] audio=new byte[]{1,2,3,4};
        byte[] taskReq=DoubaoLiveEngine.encodeSessionEvent(DoubaoLiveEngine.MSG_CLIENT_AUDIO,DoubaoLiveEngine.EVT_TASK_REQUEST,"sid-1",audio,false);
        DoubaoLiveEngine.Frame f2=DoubaoLiveEngine.decodeFrame(taskReq);
        assertEquals(DoubaoLiveEngine.MSG_CLIENT_AUDIO,f2.msgType());
        assertEquals(DoubaoLiveEngine.EVT_TASK_REQUEST,f2.eventId());
        assertEquals("sid-1",f2.sessionId());
        assertArrayEquals(audio,f2.payload());

        ByteArrayOutputStream gzOut=new ByteArrayOutputStream();
        try(GZIPOutputStream gz=new GZIPOutputStream(gzOut)){gz.write("{\"ok\":true}".getBytes(StandardCharsets.UTF_8));}
        byte[] gzBytes=gzOut.toByteArray();
        byte[] sid="sid-2".getBytes(StandardCharsets.UTF_8);
        ByteBuffer serverFrame=ByteBuffer.allocate(16+sid.length+gzBytes.length).order(ByteOrder.BIG_ENDIAN);
        serverFrame.put((byte)0x11).put((byte)((DoubaoLiveEngine.MSG_SERVER_FULL<<4)|DoubaoLiveEngine.FLAG_WITH_EVENT))
                .put((byte)((DoubaoLiveEngine.SER_JSON<<4)|DoubaoLiveEngine.COMP_GZIP)).put((byte)0)
                .putInt(DoubaoLiveEngine.EVT_SESSION_STARTED)
                .putInt(sid.length).put(sid)
                .putInt(gzBytes.length).put(gzBytes);
        DoubaoLiveEngine.Frame f3=DoubaoLiveEngine.decodeFrame(serverFrame.array());
        assertEquals(DoubaoLiveEngine.EVT_SESSION_STARTED,f3.eventId());
        assertEquals("sid-2",f3.sessionId());
        assertEquals("{\"ok\":true}",f3.payloadText());

        byte[] errMsg="bad_key".getBytes(StandardCharsets.UTF_8);
        ByteBuffer errFrame=ByteBuffer.allocate(12+errMsg.length).order(ByteOrder.BIG_ENDIAN);
        errFrame.put((byte)0x11).put((byte)(DoubaoLiveEngine.MSG_SERVER_ERROR<<4)).put((byte)0x10).put((byte)0)
                .putInt(401).putInt(errMsg.length).put(errMsg);
        DoubaoLiveEngine.Frame f4=DoubaoLiveEngine.decodeFrame(errFrame.array());
        assertEquals(DoubaoLiveEngine.MSG_SERVER_ERROR,f4.msgType());
        assertEquals(401,f4.errorCode());
        assertEquals("bad_key",f4.payloadText());
    }

    @Test public void mimoWavWrapAndSseAudioDeltaWorkCorrectly(){
        byte[] pcm=new byte[]{10,0,20,0};
        byte[] wav=MimoVoiceEngine.wavWrap(pcm,16000);
        assertEquals(48,wav.length);
        assertEquals("RIFF",new String(wav,0,4,StandardCharsets.US_ASCII));
        assertEquals("WAVEfmt ",new String(wav,8,8,StandardCharsets.US_ASCII));
        assertEquals(16000,ByteBuffer.wrap(wav,24,4).order(ByteOrder.LITTLE_ENDIAN).getInt());
        assertEquals(4,ByteBuffer.wrap(wav,40,4).order(ByteOrder.LITTLE_ENDIAN).getInt());

        String b64=Base64.getEncoder().encodeToString(pcm);
        String sse="data: {\"choices\":[{\"delta\":{\"audio\":{\"data\":\""+b64+"\"}}}]}";
        assertArrayEquals(pcm,MimoVoiceEngine.parseSseAudioDelta(sse));
        assertNull(MimoVoiceEngine.parseSseAudioDelta("data: [DONE]"));
        assertNull(MimoVoiceEngine.parseSseAudioDelta("not-sse"));
    }

    @Test public void quickChipsSupportsMainlandChatEndpointsAndPayloads()throws Exception{
        assertEquals("https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions",QuickChips.chatEndpoint(null,Config.QWEN));
        assertEquals("https://api.xiaomimimo.com/v1/chat/completions",QuickChips.chatEndpoint(null,Config.MIMO));
        JSONObject qwen=QuickChips.chatPayload(null,Config.QWEN,"来电　你好");
        assertEquals(Config.QWEN_CHAT_MODEL,qwen.getString("model"));
        assertFalse(qwen.getBoolean("enable_thinking"));
        JSONObject mimo=QuickChips.chatPayload(null,Config.MIMO,"来电　你好");
        assertEquals(Config.MIMO_MODEL,mimo.getString("model"));
    }

    @Test public void overseasRoamingCountryCodesNormalizeCleanly(){
        assertTrue(ContactsHelper.candidates("+85366123456","mo").contains("66123456"));
        assertTrue(ContactsHelper.candidates("+886912345678","tw").contains("0912345678"));
        assertTrue(ContactsHelper.candidates("+6581234567","sg").contains("81234567"));
        assertTrue(ContactsHelper.candidates("+14155551234","us").contains("4155551234"));
        assertEquals(List.of("13800138000","+8613800138000","008613800138000","8613800138000","1795113800138000","1259313800138000","1790913800138000"),
                ContactsHelper.candidates("13800138000"));
    }

    @Test public void overseasCellularPackagesAreEligibleWhileSelfManagedVoipIsRejected(){
        assertTrue(PhoneService.eligibleIncoming(android.telecom.Call.STATE_RINGING,
                android.telecom.Call.Details.DIRECTION_INCOMING,true,"com.samsung.android.incallui",0));
        assertTrue(PhoneService.eligibleIncoming(android.telecom.Call.STATE_RINGING,
                android.telecom.Call.Details.DIRECTION_INCOMING,true,"com.android.server.telecom",0));
        assertFalse(PhoneService.eligibleIncoming(android.telecom.Call.STATE_RINGING,
                android.telecom.Call.Details.DIRECTION_INCOMING,true,"com.tencent.mm",
                android.telecom.Call.Details.PROPERTY_SELF_MANAGED));
    }

    @Test public void mimoChatToolsWrapFunctionsForChatCompletions()throws Exception{
        JSONArray tools=SocketVoiceEngine.chatTools();
        assertEquals(2,tools.length());
        JSONObject first=tools.getJSONObject(0);
        assertEquals("function",first.getString("type"));
        assertEquals("record_intent",first.getJSONObject("function").getString("name"));
        assertTrue(first.getJSONObject("function").has("parameters"));
        JSONObject second=tools.getJSONObject(1);
        assertEquals("function",second.getString("type"));
        assertEquals("finish_call",second.getJSONObject("function").getString("name"));
    }

    @Test public void callSettingsSnapshotTracksEndpointAndDoubaoIdentity(){
        var sel=new VoiceEngine.Selection(Config.DOUBAO,Config.DOUBAO_MODEL,Config.DOUBAO_VOICES[0]);
        var a=new VoiceEngine.CallSettings(sel,"k","r","g","c","wss://a.example/ws","app1","res1");
        var b=new VoiceEngine.CallSettings(sel,"k","r","g","c","wss://b.example/ws","app1","res1");
        var c=new VoiceEngine.CallSettings(sel,"k","r","g","c","wss://a.example/ws","app2","res1");
        assertNotEquals(a,b);
        assertNotEquals(a,c);
        assertEquals(a,new VoiceEngine.CallSettings(sel,"k","r","g","c","wss://a.example/ws","app1","res1"));
    }

    @Test public void rootSetupScriptQuotesMiuiOpAndChainsCriticalCommands(){
        String script=LineAccess.buildRootSetupScript("local.jiexian.phone");
        assertTrue(script.contains("\"MIUIOP($op)\""));
        assertFalse(script.contains(" MIUIOP($op) "));
        assertTrue(script.contains("MANAGE_ONGOING_CALLS allow && "));
    }
}

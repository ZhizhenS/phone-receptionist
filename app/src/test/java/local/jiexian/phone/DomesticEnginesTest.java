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

    @Test public void rejectMutexAndTopBannerSafeFloorProtectRingingCalls(){
        assertTrue(PhoneService.canAnswerRinging(false,android.telecom.Call.STATE_RINGING,(android.telecom.DisconnectCause)null));
        assertTrue(PhoneService.canAnswerRinging(false,android.telecom.Call.STATE_RINGING,
                new android.telecom.DisconnectCause(android.telecom.DisconnectCause.UNKNOWN)));
        assertTrue(PhoneService.canAnswerRinging(false,android.telecom.Call.STATE_RINGING,android.telecom.DisconnectCause.UNKNOWN));
        assertFalse(PhoneService.canAnswerRinging(true,android.telecom.Call.STATE_RINGING,(android.telecom.DisconnectCause)null));
        assertFalse(PhoneService.canAnswerRinging(true,android.telecom.Call.STATE_RINGING,android.telecom.DisconnectCause.UNKNOWN));
        assertFalse(PhoneService.canAnswerRinging(false,android.telecom.Call.STATE_DISCONNECTING,android.telecom.DisconnectCause.UNKNOWN));
        assertFalse(PhoneService.canAnswerRinging(false,android.telecom.Call.STATE_RINGING,android.telecom.DisconnectCause.LOCAL));
        assertFalse(PhoneService.canAnswerRinging(false,android.telecom.Call.STATE_RINGING,android.telecom.DisconnectCause.REJECTED));
        assertEquals(215,CallOverlay.topFloor(true,215,36));
        assertEquals(36,CallOverlay.topFloor(false,215,36));
        assertEquals(215,CallOverlay.clampRingingY(240,400,180,215,156));
    }

    @Test public void instantPrewarmRefinesCallerContextWithoutReconnectingSocket(){
        var sel=new VoiceEngine.Selection(Config.OPENAI,Config.DEFAULT_MODEL,"marin");
        var pending=new VoiceEngine.CallSettings(sel,"cipher","规则","你好","尚未确定","https://relay.example/v1","","");
        var resolved=new VoiceEngine.CallSettings(sel,"cipher","规则","你好","陌生来电","https://relay.example/v1","","");
        var callsLog=new java.util.ArrayList<String>();
        var engineRef=new OpenAiLiveEngine[1];
        CallStartup first=CallStartup.prepare(null,pending,s->{
            OpenAiLiveEngine e=new OpenAiLiveEngine(null,new VoiceEngine.Events(){
                public void ready(){} public void failed(String m){}
            },"尚未确定",sel){
                @Override public void open(int ms,String k){callsLog.add("open");}
                @Override public void close(){callsLog.add("close");}
            };
            e.callSettings=pending;
            engineRef[0]=e;
            return e;
        });
        first.open();
        CallStartup second=CallStartup.prepare(first,resolved,s->{callsLog.add("recreate");return engineRef[0];});
        assertSame(first,second);
        assertEquals(List.of("open"),callsLog);
        assertEquals("陌生来电",engineRef[0].currentCallerContext());
        assertTrue(engineRef[0].openingRequest().contains("陌生来电"));
    }

    @Test public void clearedPreviewBaseUrlUsesOfficialEndpointInsteadOfSavedRelay(){
        var sel=new VoiceEngine.Selection(Config.QWEN,Config.QWEN_MODEL,"Cherry");
        QwenRealtimeEngine engine=new QwenRealtimeEngine(null,new VoiceEngine.Events(){
            public void ready(){} public void failed(String m){}
        },"音色试听",sel){
            @Override public void open(int ms,String key){}
        };
        engine.callSettings=new VoiceEngine.CallSettings(sel,"k","r","g","c","wss://old-relay.example/ws","","");
        assertTrue(engine.resolvedBaseUrl(QwenRealtimeEngine.DEFAULT_URL).startsWith("wss://old-relay.example/ws"));
        engine.open(5000,"temp-key","","","");
        assertEquals(QwenRealtimeEngine.DEFAULT_URL,engine.resolvedBaseUrl(QwenRealtimeEngine.DEFAULT_URL));
    }

    @Test public void doubaoClosingFilterRejectsNegationsQuestionsAndContacts(){
        assertFalse(DoubaoLiveEngine.isExplicitClosingReply("请您先别挂电话，手机号后两位是多少？","陌生来电"));
        assertFalse(DoubaoLiveEngine.isExplicitClosingReply("您不要挂断，我帮您记一下","陌生来电"));
        assertFalse(DoubaoLiveEngine.isExplicitClosingReply("不需要客气，谢谢您告诉我","陌生来电"));
        assertFalse(DoubaoLiveEngine.isExplicitClosingReply("那我先挂了吗？","陌生来电"));
        assertFalse(DoubaoLiveEngine.isExplicitClosingReply("好的收到，这边先挂了。","通讯录熟人"));
        assertTrue(DoubaoLiveEngine.isExplicitClosingReply("不需要，谢谢，再见。","陌生来电"));
        assertTrue(DoubaoLiveEngine.isExplicitClosingReply("好的记下了，这边先挂了哈！","陌生来电"));
        assertTrue(DoubaoLiveEngine.isExplicitClosingReply("请不要再打过来了。","陌生来电"));
    }

    @Test public void qwenDropsCancelledResponseAudioAndBlocksPreGuideStaleFinish()throws Exception{
        var played=new java.util.ArrayList<Integer>();
        var finishes=new java.util.ArrayList<String>();
        var sel=new VoiceEngine.Selection(Config.QWEN,Config.QWEN_MODEL,"Cherry");
        QwenRealtimeEngine engine=new QwenRealtimeEngine(null,new VoiceEngine.Events(){
            public void ready(){}
            public void failed(String m){}
            public void play(byte[] pcm,String cmd){played.add(pcm.length);}
            public boolean tool(String id,String cat,String note,boolean fin,Boolean cb){
                if(fin)finishes.add(id);
                return true;
            }
        },"陌生来电",sel){
            @Override boolean send(JSONObject event){return true;}
        };
        engine.handle(new JSONObject("{\"type\":\"session.updated\"}"));
        engine.handle(new JSONObject("{\"type\":\"response.created\",\"response\":{\"id\":\"resp-1\"}}"));
        engine.handle(new JSONObject("{\"type\":\"input_audio_buffer.speech_started\"}"));
        String b64=Base64.getEncoder().encodeToString(new byte[]{1,2,3,4});
        engine.handle(new JSONObject("{\"type\":\"response.audio.delta\",\"response_id\":\"resp-1\",\"delta\":\""+b64+"\"}"));
        assertTrue(played.isEmpty());

        engine.handle(new JSONObject("{\"type\":\"input_audio_buffer.speech_stopped\"}"));
        assertTrue(engine.guide("问他放到哪个丰巢柜"));
        engine.handle(new JSONObject("{\"type\":\"response.created\",\"response\":{\"id\":\"resp-stale\"}}"));
        engine.handle(new JSONObject("{\"type\":\"response.done\",\"response\":{\"id\":\"resp-stale\",\"status\":\"completed\","
                +"\"output\":[{\"type\":\"function_call\",\"status\":\"completed\",\"call_id\":\"c1\",\"name\":\"finish_call\","
                +"\"arguments\":\"{\\\"category\\\":\\\"骚扰\\\",\\\"note\\\":\\\"旧挂断\\\"}\"}]}}"));
        assertTrue(finishes.isEmpty());
    }

    @Test public void qwenVadResponseBeforeGuideAckCannotConsumeGuideGeneration()throws Exception{
        var finishes=new java.util.ArrayList<String>();
        var sel=new VoiceEngine.Selection(Config.QWEN,Config.QWEN_MODEL,"Cherry");
        QwenRealtimeEngine engine=new QwenRealtimeEngine(null,new VoiceEngine.Events(){
            public void ready(){} public void failed(String m){}
            public boolean tool(String id,String cat,String note,boolean fin,Boolean cb){
                if(fin)finishes.add(id);
                return true;
            }
        },"陌生来电",sel){
            @Override boolean send(JSONObject event){return true;}
        };
        engine.handle(new JSONObject("{\"type\":\"session.updated\"}"));
        engine.handle(new JSONObject("{\"type\":\"input_audio_buffer.speech_stopped\"}"));
        assertTrue(engine.guide("别挂，问他工号"));
        engine.handle(new JSONObject("{\"type\":\"conversation.item.created\",\"item\":{\"id\":\"qwen-guide-1\"}}"));
        engine.handle(new JSONObject("{\"type\":\"response.created\",\"response\":{\"id\":\"resp-vad-old\"}}"));
        engine.handle(new JSONObject("{\"type\":\"response.done\",\"response\":{\"id\":\"resp-vad-old\",\"status\":\"completed\","
                +"\"output\":[{\"type\":\"function_call\",\"status\":\"completed\",\"call_id\":\"c-vad\",\"name\":\"finish_call\","
                +"\"arguments\":\"{\\\"category\\\":\\\"骚扰\\\",\\\"note\\\":\\\"旧VAD\\\"}\"}]}}"));
        assertTrue(finishes.isEmpty());
    }

    @Test public void qwenBlocksPreGuideResponseCreateEvenWhenGuideAckArrivesFirst()throws Exception{
        var finishes=new java.util.ArrayList<String>();
        var sel=new VoiceEngine.Selection(Config.QWEN,Config.QWEN_MODEL,"Cherry");
        QwenRealtimeEngine engine=new QwenRealtimeEngine(null,new VoiceEngine.Events(){
            public void ready(){} public void failed(String m){}
            public boolean tool(String id,String cat,String note,boolean fin,Boolean cb){
                if(fin)finishes.add(id);
                return true;
            }
        },"陌生来电",sel){
            @Override boolean send(JSONObject event){return true;}
        };
        engine.handle(new JSONObject("{\"type\":\"session.updated\"}"));
        engine.speak("开场");
        assertTrue(engine.guide("别挂，问他取件码"));
        engine.handle(new JSONObject("{\"type\":\"conversation.item.created\",\"item\":{\"id\":\"qwen-guide-1\"}}"));
        engine.handle(new JSONObject("{\"type\":\"response.created\",\"response\":{\"id\":\"resp-old\"}}"));
        engine.handle(new JSONObject("{\"type\":\"response.done\",\"response\":{\"id\":\"resp-old\",\"status\":\"completed\","
                +"\"output\":[{\"type\":\"function_call\",\"status\":\"completed\",\"call_id\":\"c-old\",\"name\":\"finish_call\","
                +"\"arguments\":\"{\\\"category\\\":\\\"骚扰\\\",\\\"note\\\":\\\"误挂\\\"}\"}]}}"));
        assertTrue(finishes.isEmpty());
    }

    @Test public void doubaoIgnoresLateSentenceAndUnstartedAsrAfterOwnerGuide()throws Exception{
        var finishes=new java.util.ArrayList<String>();
        var sel=new VoiceEngine.Selection(Config.DOUBAO,Config.DOUBAO_MODEL,Config.DOUBAO_VOICES[0]);
        DoubaoLiveEngine engine=new DoubaoLiveEngine(null,new VoiceEngine.Events(){
            public void ready(){} public void failed(String m){}
            public boolean tool(String id,String cat,String note,boolean fin,Boolean cb){
                if(fin)finishes.add(id);
                return true;
            }
        },"陌生来电",sel);
        var wsField=DoubaoLiveEngine.class.getDeclaredField("activeSocket");
        wsField.setAccessible(true);
        wsField.set(engine,java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class[]{okhttp3.WebSocket.class},(p,m,a)->m.getName().equals("send")?true:null));
        engine.handleFrame(new DoubaoLiveEngine.Frame(DoubaoLiveEngine.MSG_SERVER_FULL,4,1,0,
                DoubaoLiveEngine.EVT_SESSION_STARTED,"",0,new byte[0]));
        // Case A: ASR finished, no 350 yet, owner guides -> delayed 350 + 359 must be drained!
        engine.handleFrame(new DoubaoLiveEngine.Frame(DoubaoLiveEngine.MSG_SERVER_FULL,4,1,0,
                DoubaoLiveEngine.EVT_ASR_RESPONSE,"",0,"{\"results\":[{\"text\":\"要办贷款吗\"}]}".getBytes(StandardCharsets.UTF_8)));
        assertTrue(engine.guide("别挂，问利率多少"));
        engine.handleFrame(new DoubaoLiveEngine.Frame(DoubaoLiveEngine.MSG_SERVER_FULL,4,1,0,
                DoubaoLiveEngine.EVT_TTS_SENTENCE_START,"",0,"{\"text\":\"不需要，谢谢，再见。\"}".getBytes(StandardCharsets.UTF_8)));
        engine.handleFrame(new DoubaoLiveEngine.Frame(DoubaoLiveEngine.MSG_SERVER_FULL,4,1,0,
                DoubaoLiveEngine.EVT_TTS_ENDED,"",0,new byte[0]));
        assertTrue(finishes.isEmpty());

        // Case B: mid-reply 350 started, owner guides -> late 350 + 359 must also be drained!
        engine.handleFrame(new DoubaoLiveEngine.Frame(DoubaoLiveEngine.MSG_SERVER_FULL,4,1,0,
                DoubaoLiveEngine.EVT_TTS_SENTENCE_START,"",0,"{\"text\":\"好的\"}".getBytes(StandardCharsets.UTF_8)));
        assertTrue(engine.guide("再问一下哪家支行"));
        engine.handleFrame(new DoubaoLiveEngine.Frame(DoubaoLiveEngine.MSG_SERVER_FULL,4,1,0,
                DoubaoLiveEngine.EVT_TTS_SENTENCE_START,"",0,"{\"text\":\"不需要，谢谢，再见。\"}".getBytes(StandardCharsets.UTF_8)));
        engine.handleFrame(new DoubaoLiveEngine.Frame(DoubaoLiveEngine.MSG_SERVER_FULL,4,1,0,
                DoubaoLiveEngine.EVT_TTS_ENDED,"",0,new byte[0]));
        assertTrue(finishes.isEmpty());
    }

    @Test public void mimoHistoricalReplayDoesNotInterruptOpeningGreeting()throws Exception{
        var interrupts=new int[]{0};
        var sel=new VoiceEngine.Selection(Config.MIMO,Config.MIMO_MODEL,"mimo_default");
        MimoVoiceEngine engine=new MimoVoiceEngine(null,new VoiceEngine.Events(){
            public void ready(){} public void failed(String m){}
            public int interrupt(){interrupts[0]++;return 0;}
        },"陌生来电",sel);
        engine.ready=true;
        byte[] loud=new byte[1920];
        for(int i=0;i<loud.length;i+=2){loud[i]=(byte)0xE8;loud[i+1]=0x03;}
        for(int i=0;i<5;i++)engine.input(loud,loud.length,false);
        assertEquals(0,interrupts[0]);
        engine.input(loud,loud.length,true);
        var field=MimoVoiceEngine.class.getDeclaredField("liveBargeInTriggered");
        field.setAccessible(true);
        assertTrue(field.getBoolean(engine));
    }

    @Test public void geminiLateInputTranscriptionDoesNotWedgeSilencePrompt()throws Exception{
        var sel=new VoiceEngine.Selection(Config.GEMINI,Config.GEMINI_MODEL,"Aoede");
        GeminiLiveEngine engine=new GeminiLiveEngine(null,new VoiceEngine.Events(){
            public void ready(){} public void failed(String m){}
        },"陌生来电",sel){
            @Override boolean send(JSONObject event){return true;}
        };
        engine.handle(new JSONObject("{\"setupComplete\":{}}"));
        engine.handle(new JSONObject("{\"serverContent\":{\"turnComplete\":true}}"));
        engine.handle(new JSONObject("{\"serverContent\":{\"inputTranscription\":{\"text\":\"喂你好\",\"finished\":true}}}"));
        assertTrue(engine.promptSilence(1));
    }

    @Test public void macauAndTaiwanContactsMatchEvenWithoutNormalizedNumber(){
        var twQuery=new ContactsHelper.NumberQuery("+886912345678","tw");
        assertEquals(ContactsHelper.Match.CONTACT,twQuery.row("0912-345-678",null));
        var moQuery=new ContactsHelper.NumberQuery("+85366123456","mo");
        assertEquals(ContactsHelper.Match.CONTACT,moQuery.row("6612 3456",null));
        var moLocal=new ContactsHelper.NumberQuery("66123456","mo");
        assertEquals(ContactsHelper.Match.CONTACT,moLocal.row("+853 6612 3456",null));
    }

    @Test public void customRelayEndpointsStaySameOriginAndNeverLeakToOfficialHost(){
        assertEquals("https://relay.example.com/v1/chat/completions",
                QuickChips.deriveChatEndpoint(Config.OPENAI,"wss://relay.example.com/v1/live/sessions"));
        assertEquals("https://relay.example.com/v1/chat/completions",
                QuickChips.deriveChatEndpoint(Config.OPENAI,"https://relay.example.com/v1/live/sessions"));
        assertEquals("https://relay.example.com/v1/chat/completions",
                QuickChips.deriveChatEndpoint(Config.OPENAI,"wss://relay.example.com/v1/realtime"));
        assertEquals("https://relay.example.com/sub/v1/chat/completions",
                QuickChips.deriveChatEndpoint(Config.OPENAI,"https://relay.example.com/sub/v1"));
        assertNull(QuickChips.deriveChatEndpoint(Config.QWEN,"wss://ws123.cn-beijing.maas.aliyuncs.com/api-ws/v1/realtime"));
        assertNull(QuickChips.deriveChatEndpoint(Config.OPENAI,"wss://relay.example.com/custom-socket-only"));
    }

    @Test public void pinnedEmptyBaseUrlIgnoresMidCallSettingsChange(){
        var sel=new VoiceEngine.Selection(Config.MIMO,Config.MIMO_MODEL,"mimo_default");
        MimoVoiceEngine engine=new MimoVoiceEngine(null,new VoiceEngine.Events(){
            public void ready(){} public void failed(String m){}
        },"陌生来电",sel);
        engine.callSettings=new VoiceEngine.CallSettings(sel,"cipher","规则","你好","陌生来电","","","");
        assertEquals(MimoVoiceEngine.DEFAULT_BASE,engine.resolvedBaseUrl(MimoVoiceEngine.DEFAULT_BASE));
    }

    @Test public void callLinePendingStaysNonZeroWhileIpcIsBlockedAndUntilRemoteDrains()throws Exception{
        var gate=new java.util.concurrent.CountDownLatch(1);
        var entered=new java.util.concurrent.CountDownLatch(1);
        long[] fakeNow={1000L};
        int[] remoteWaterline={190};
        var binder=(ILineAudio)java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),new Class[]{ILineAudio.class},
                (proxy,method,args)->{
                    if("play".equals(method.getName())){
                        entered.countDown();
                        gate.await();
                        return null;
                    }
                    if("pendingMs".equals(method.getName()))return remoteWaterline[0];
                    return null;
                });
        CallLine line=new CallLine(binder,"c1",null,false);
        line.clock=()->fakeNow[0];
        var openF=CallLine.class.getDeclaredField("open");openF.setAccessible(true);openF.setBoolean(line,true);
        var workerF=CallLine.class.getDeclaredField("playbackWorker");workerF.setAccessible(true);
        var exec=java.util.concurrent.Executors.newSingleThreadExecutor();
        workerF.set(line,exec);
        try{
            line.play(new byte[9600]); // 200ms
            assertTrue(entered.await(2,java.util.concurrent.TimeUnit.SECONDS));
            fakeNow[0]+=250L;
            assertEquals(200,line.pending());
            gate.countDown();
            exec.submit(()->{}).get(2,java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(190,line.pending());
            // Advance clock past 190ms while remote still holds 120ms (simulated uplink route delay): pending() must NOT hit 0!
            fakeNow[0]+=240L;
            remoteWaterline[0]=120;
            assertTrue(line.pending()>0);
            exec.submit(()->{}).get(2,java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(120,line.pending());
            // Now remote truly drains to 0ms:
            fakeNow[0]+=200L;
            remoteWaterline[0]=0;
            assertTrue(line.pending()>0); // schedules final zero probe
            exec.submit(()->{}).get(2,java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(0,line.pending());
        }finally{
            gate.countDown();
            line.close();
        }
    }

    @Test public void mimoPreservesEarlierAsrAcrossBackToBackSpeechCoughAndOwnerGuide()throws Exception{
        var sel=new VoiceEngine.Selection(Config.MIMO,Config.MIMO_MODEL,"mimo_default");
        var sentPayloads=new java.util.concurrent.CopyOnWriteArrayList<JSONArray>();
        var finishes=new java.util.concurrent.CopyOnWriteArrayList<String>();
        var asrQueue=new java.util.concurrent.ConcurrentLinkedQueue<String>();
        var chatGate=new java.util.concurrent.CountDownLatch(1);
        var inChat=new java.util.concurrent.CountDownLatch(1);
        boolean[] blockFirstChat={false};

        MimoVoiceEngine engine=new MimoVoiceEngine(null,new VoiceEngine.Events(){
            public void ready(){}
            public void failed(String m){fail("unexpected fail: "+m);}
            public boolean tool(String id,String cat,String note,boolean fin,Boolean cb){
                if(fin)finishes.add(note);
                return true;
            }
        },"陌生来电",sel){
            @Override String transcribeSegment(byte[] pcm16k){
                String next=asrQueue.poll();
                return next==null?"":next;
            }
            @Override JSONObject requestChatCompletion(JSONArray msgs)throws Exception{
                sentPayloads.add(msgs);
                if(blockFirstChat[0]){
                    blockFirstChat[0]=false;
                    inChat.countDown();
                    chatGate.await(2,java.util.concurrent.TimeUnit.SECONDS);
                    return new JSONObject("{\"content\":\"旧回复\",\"tool_calls\":[{\"id\":\"tc-stale\",\"type\":\"function\","
                            +"\"function\":{\"name\":\"finish_call\",\"arguments\":\"{\\\"category\\\":\\\"配送\\\",\\\"note\\\":\\\"旧挂断\\\"}\"}}]}");
                }
                return new JSONObject("{\"content\":\"好的记下了\"}");
            }
            @Override void streamTtsWithGen(String text,boolean preview,String silenceCmd,int expectedGen,int expectedTurn,int myTtsGen,Runnable onFirstAudible,Runnable onComplete){
                if(onFirstAudible!=null)onFirstAudible.run();
                if(onComplete!=null)onComplete.run();
            }
        };
        engine.callSettings=new VoiceEngine.CallSettings(sel,"cipher","规则","您好，请问哪位？","陌生来电","","","");
        engine.ready=true;
        engine.speak("开场");

        byte[] loud=new byte[1920];
        for(int i=0;i<loud.length;i+=2){loud[i]=(byte)0xE8;loud[i+1]=0x03;}
        byte[] quiet=new byte[1920];

        // 1. Back-to-back utterances: Sentence 2 starts before Sentence 1 runs Chat
        var turnGenField=MimoVoiceEngine.class.getDeclaredField("turnGen");
        turnGenField.setAccessible(true);
        var turnGen=(java.util.concurrent.atomic.AtomicInteger)turnGenField.get(engine);
        asrQueue.add("我是顺丰，取件码是1234");
        asrQueue.add("麻烦帮我转告他");
        byte[] dummyPcm16k=new byte[6400];
        // Simulate Sentence 1 flushed at turn=1 while turnGen already advanced to 2 due to Sentence 2 starting
        turnGen.set(2);
        engine.processCallerAudioForTest(0,1,dummyPcm16k);
        assertTrue("Sentence 1 must not trigger premature chat while Sentence 2 is active",sentPayloads.isEmpty());
        // Now Sentence 2 finishes at turn=2
        engine.processCallerAudioForTest(0,2,dummyPcm16k);
        assertEquals(1,sentPayloads.size());
        JSONArray firstChatMsgs=sentPayloads.get(0);
        String combinedUser=firstChatMsgs.getJSONObject(firstChatMsgs.length()-1).getString("content");
        assertTrue(combinedUser.contains("我是顺丰，取件码是1234"));
        assertTrue(combinedUser.contains("麻烦帮我转告他"));
        assertTrue(combinedUser.indexOf("我是顺丰，取件码是1234")<combinedUser.indexOf("麻烦帮我转告他"));

        // 2. Barge-in cough (empty ASR) while Chat is in flight: stale finish_call discarded, pending user speech still answered!
        sentPayloads.clear();
        blockFirstChat[0]=true;
        asrQueue.add("放在门口鞋架上了");
        turnGen.set(3);
        Thread t1=new Thread(()->engine.processCallerAudioForTest(0,3,dummyPcm16k));
        t1.start();
        assertTrue(inChat.await(2,java.util.concurrent.TimeUnit.SECONDS));
        // Caller coughs (advances turnGen to 4 while t1 is inside Chat)
        for(int i=0;i<4;i++)engine.input(loud,loud.length,true);
        for(int i=0;i<16;i++)engine.input(quiet,quiet.length,true); // flushes cough segment with empty ASR
        chatGate.countDown();
        t1.join(2000);
        var workerField=MimoVoiceEngine.class.getDeclaredField("worker");
        workerField.setAccessible(true);
        var worker=(java.util.concurrent.ExecutorService)workerField.get(engine);
        worker.submit(()->{}).get(2,java.util.concurrent.TimeUnit.SECONDS);
        assertTrue("Stale finish_call from barged-in chat must be discarded",finishes.isEmpty());
        assertEquals("Cough after barged-in chat must still answer pending speech",2,sentPayloads.size());
        String retriedUser=sentPayloads.get(1).getJSONObject(sentPayloads.get(1).length()-1).getString("content");
        assertEquals("放在门口鞋架上了",retriedUser);
        engine.close();
    }

    @Test public void mimoRetainsPendingReplyWhenTtsCancelledBeforeFirstAudiblePcm()throws Exception{
        var sel=new VoiceEngine.Selection(Config.MIMO,Config.MIMO_MODEL,"mimo_default");
        var sentPayloads=new java.util.concurrent.CopyOnWriteArrayList<JSONArray>();
        var playedChunks=new java.util.concurrent.CopyOnWriteArrayList<byte[]>();
        var asrQueue=new java.util.concurrent.ConcurrentLinkedQueue<String>();
        var ttsStarted=new java.util.concurrent.CountDownLatch(1);
        var ttsRelease=new java.util.concurrent.CountDownLatch(1);
        int[] ttsAttempt={0};

        MimoVoiceEngine engine=new MimoVoiceEngine(null,new VoiceEngine.Events(){
            public void ready(){}
            public void failed(String m){fail("unexpected fail: "+m);}
            public void play(byte[] pcm,String cmd){playedChunks.add(pcm);}
        },"陌生来电",sel){
            @Override String transcribeSegment(byte[] pcm16k){
                String next=asrQueue.poll();
                return next==null?"":next;
            }
            @Override JSONObject requestChatCompletion(JSONArray msgs)throws Exception{
                sentPayloads.add(msgs);
                if(sentPayloads.size()==1)return new JSONObject("{\"content\":\"未播出的回答\"}");
                return new JSONObject("{\"content\":\"补答成功\"}");
            }
            @Override okio.BufferedSource openTtsSource(String text,boolean preview,int expectedGen,int expectedTurn,int myTtsGen)throws Exception{
                if(expectedTurn<0){
                    // Opening greeting
                    String b64=Base64.getEncoder().encodeToString(new byte[]{20,0,30,0});
                    return new okio.Buffer().writeUtf8("data: {\"choices\":[{\"delta\":{\"audio\":{\"data\":\""+b64+"\"}}}]}\ndata: [DONE]\n");
                }
                int attempt=++ttsAttempt[0];
                if(attempt==1){
                    // First reply TTS: 960-byte silence frame with single sample=8 noise spike, then blocked before real voiced PCM
                    byte[] ditherSilence=new byte[960];
                    ditherSilence[0]=8;
                    ditherSilence[1]=0;
                    String silentB64=Base64.getEncoder().encodeToString(ditherSilence);
                    okio.Source slow=new okio.Source(){
                        boolean sentSilent=false;
                        @Override public long read(okio.Buffer sink,long byteCount){
                            if(!sentSilent){
                                sentSilent=true;
                                sink.writeUtf8("data: {\"choices\":[{\"delta\":{\"audio\":{\"data\":\""+silentB64+"\"}}}]}\n");
                                return sink.size();
                            }
                            ttsStarted.countDown();
                            try{ttsRelease.await(2,java.util.concurrent.TimeUnit.SECONDS);}catch(InterruptedException ignored){}
                            return -1;
                        }
                        @Override public okio.Timeout timeout(){return okio.Timeout.NONE;}
                        @Override public void close(){}
                    };
                    return okio.Okio.buffer(slow);
                }
                byte[] voiced20ms=new byte[960];
                for(int i=0;i<voiced20ms.length;i+=2){voiced20ms[i]=(byte)0xE8;voiced20ms[i+1]=0x03;}
                String audibleB64=Base64.getEncoder().encodeToString(voiced20ms);
                return new okio.Buffer().writeUtf8("data: {\"choices\":[{\"delta\":{\"audio\":{\"data\":\""+audibleB64+"\"}}}]}\ndata: [DONE]\n");
            }
        };
        engine.callSettings=new VoiceEngine.CallSettings(sel,"cipher","规则","您好","陌生来电","","","");
        engine.ready=true;
        engine.speak("开场");
        var ttsWorkerField=MimoVoiceEngine.class.getDeclaredField("ttsWorker");
        ttsWorkerField.setAccessible(true);
        var ttsWorker=(java.util.concurrent.ExecutorService)ttsWorkerField.get(engine);
        ttsWorker.submit(()->{}).get(2,java.util.concurrent.TimeUnit.SECONDS);
        playedChunks.clear();

        byte[] loud=new byte[1920];
        for(int i=0;i<loud.length;i+=2){loud[i]=(byte)0xE8;loud[i+1]=0x03;}
        byte[] quiet=new byte[1920];

        // Caller speaks real sentence -> Chat #1 returns "未播出的回答" -> TTS #1 starts but hasn't delivered audible PCM
        asrQueue.add("快递放前台了");
        for(int i=0;i<4;i++)engine.input(loud,loud.length,true);
        for(int i=0;i<16;i++)engine.input(quiet,quiet.length,true);
        assertTrue(ttsStarted.await(2,java.util.concurrent.TimeUnit.SECONDS));
        assertTrue("pendingReply must remain true before first audible PCM plays",engine.hasPendingReply());

        // Caller coughs (cancelling TTS #1 before audible PCM) and cough ASR returns ""
        for(int i=0;i<4;i++)engine.input(loud,loud.length,true);
        ttsRelease.countDown();
        for(int i=0;i<16;i++)engine.input(quiet,quiet.length,true);

        var workerField=MimoVoiceEngine.class.getDeclaredField("worker");
        workerField.setAccessible(true);
        var worker=(java.util.concurrent.ExecutorService)workerField.get(engine);
        worker.submit(()->{}).get(2,java.util.concurrent.TimeUnit.SECONDS);
        ttsWorker.submit(()->{}).get(2,java.util.concurrent.TimeUnit.SECONDS);

        assertEquals("Empty-ASR cough after cancelled pre-audible TTS must trigger retry Chat #2",2,sentPayloads.size());
        String retryMsgs=sentPayloads.get(1).toString();
        assertFalse("Unplayed reply must not pollute chat history",retryMsgs.contains("未播出的回答"));
        assertTrue(retryMsgs.contains("快递放前台了"));
        assertFalse("pendingReply must clear once audible PCM actually plays",engine.hasPendingReply());
        assertTrue(playedChunks.stream().anyMatch(MimoVoiceEngine::hasAudiblePcm));
        engine.close();
    }

    @Test public void mimoBlocksSilencePromptWhileTtsCallbacksAreStillQueuedOnMain()throws Exception{
        var sel=new VoiceEngine.Selection(Config.MIMO,Config.MIMO_MODEL,"mimo_default");
        var playedChunks=new java.util.concurrent.CopyOnWriteArrayList<byte[]>();
        var mainQueue=new java.util.concurrent.ConcurrentLinkedQueue<Runnable>();
        byte[] voiced20ms=new byte[960];
        for(int i=0;i<voiced20ms.length;i+=2){voiced20ms[i]=(byte)0xE8;voiced20ms[i+1]=0x03;}
        String audibleB64=Base64.getEncoder().encodeToString(voiced20ms);

        MimoVoiceEngine engine=new MimoVoiceEngine(null,new VoiceEngine.Events(){
            public void ready(){}
            public void failed(String m){fail("unexpected fail: "+m);}
            public void play(byte[] pcm,String cmd){
                if(cmd==null || cmd.isEmpty())playedChunks.add(pcm);
            }
        },"陌生来电",sel){
            @Override String transcribeSegment(byte[] pcm16k){return "请问有人吗";}
            @Override JSONObject requestChatCompletion(JSONArray msgs)throws Exception{
                return new JSONObject("{\"content\":\"我在听，您请说\"}");
            }
            @Override okio.BufferedSource openTtsSource(String text,boolean preview,int expectedGen,int expectedTurn,int myTtsGen){
                return new okio.Buffer().writeUtf8("data: {\"choices\":[{\"delta\":{\"audio\":{\"data\":\""+audibleB64+"\"}}}]}\ndata: [DONE]\n");
            }
            @Override boolean enqueueMain(Runnable action){
                mainQueue.add(action);
                return true;
            }
        };
        engine.callSettings=new VoiceEngine.CallSettings(sel,"cipher","规则","您好","陌生来电","","","");
        engine.ready=true;

        byte[] loud=new byte[1920];
        for(int i=0;i<loud.length;i+=2){loud[i]=(byte)0xE8;loud[i+1]=0x03;}
        byte[] quiet=new byte[1920];
        for(int i=0;i<4;i++)engine.input(loud,loud.length,true);
        for(int i=0;i<16;i++)engine.input(quiet,quiet.length,true);

        var workerField=MimoVoiceEngine.class.getDeclaredField("worker");
        workerField.setAccessible(true);
        var worker=(java.util.concurrent.ExecutorService)workerField.get(engine);
        var ttsWorkerField=MimoVoiceEngine.class.getDeclaredField("ttsWorker");
        ttsWorkerField.setAccessible(true);
        var ttsWorker=(java.util.concurrent.ExecutorService)ttsWorkerField.get(engine);
        // Wait until worker AND ttsWorker have completely finished [DONE] and cleared activeTts!
        worker.submit(()->{}).get(2,java.util.concurrent.TimeUnit.SECONDS);
        ttsWorker.submit(()->{}).get(2,java.util.concurrent.TimeUnit.SECONDS);

        // Main thread has NOT drained play callbacks yet -> promptSilence MUST be blocked!
        assertFalse("promptSilence must not preempt unconsumed main-thread TTS callbacks",engine.promptSilence(1));

        // Now drain main-thread callbacks -> normal reply must play and commit cleanly!
        Runnable r;
        while((r=mainQueue.poll())!=null)r.run();
        assertEquals(1,playedChunks.size());
        assertFalse(engine.hasPendingReply());

        // Once main-thread TTS batch has been fully consumed, promptSilence is allowed again!
        assertTrue(engine.promptSilence(1));
        while((r=mainQueue.poll())!=null)r.run();
        engine.close();
    }
}

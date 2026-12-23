package local.jiexian.phone;

interface VoiceEngine {
    record Selection(String provider,String model,String voice){}
    record CallSettings(Selection selection,String encryptedKey,String rules,String greeting,String callerContext,
                        String baseUrl,String appId,String resourceId,String speechEagerness,boolean includeInputAudio){
        CallSettings(Selection selection,String encryptedKey,String rules,String greeting,String callerContext,
                     String baseUrl,String appId,String resourceId){
            this(selection,encryptedKey,rules,greeting,callerContext,baseUrl,appId,resourceId,Config.DEFAULT_SPEECH_EAGERNESS,true);
        }
        CallSettings(Selection selection,String encryptedKey,String rules,String greeting,String callerContext){
            this(selection,encryptedKey,rules,greeting,callerContext,"","","",Config.DEFAULT_SPEECH_EAGERNESS,true);
        }
    }
    interface Events {
        void ready();
        void failed(String message);
        default void play(byte[] pcm)throws Exception {}
        default void play(byte[] pcm,String silenceCommand)throws Exception {play(pcm);}
        default boolean preview(){return false;}
        default String previewTarget(){return "";}
        default void commandRejected(String reason){}
        default void guideAccepted(String text){}
        default void guideRejected(String reason,String text){commandRejected(reason);}
        default void silenceReceipt(String id,boolean accepted){}
        default void audioDone(){}
        default void newOutputStream(){}
        default int pendingAudioMs(){return 0;}
        default int interrupt()throws Exception {return 0;}
        default void captions(String text,String lastCaller){}
        default void transcriptActivity(boolean caller){}
        default void transcriptActivity(boolean caller,String silenceCommand){transcriptActivity(caller);}
        default boolean tool(String id,String category,String note,boolean finish,Boolean callback){return true;}
        default boolean cancelTool(String id){return false;}
    }
    default void open(int connectTimeoutMs){open(connectTimeoutMs,"");}
    void open(int connectTimeoutMs,String temporaryKey);
    default void open(int connectTimeoutMs,String temporaryKey,String temporaryBaseUrl,String temporaryAppId,String temporaryResourceId){
        open(connectTimeoutMs,temporaryKey);
    }
    void greet();
    default void updateCallerContext(String context){}
    default void awaitCallAudio(boolean waiting){}
    void speak(String instruction);
    boolean guide(String text);
    default boolean promptSilence(int attempt){return false;}
    default String silenceCommand(){return "";}
    default boolean awaitingGuideAck(){return false;}
    default boolean silencePausedForGuide(){return awaitingGuideAck();}
    default String guideFailure(){return "暂时无法发送，接线员恢复对话后可再试";}
    void input(byte[] pcm24k,int count);
    default void input(byte[] pcm24k,int count,boolean live){input(pcm24k,count);}
    default boolean finishingSpeech(){return false;}
    void close();

    static VoiceEngine create(Config config,Events events,String callerContext){
        String provider=config.engine();
        return create(config,events,callerContext,new Selection(provider,config.model(provider),config.voice(provider)));
    }
    static VoiceEngine create(Config config,Events events,CallSettings settings){
        SocketVoiceEngine engine=create(config,events,settings.callerContext(),settings.selection());
        engine.callSettings=settings;
        return engine;
    }
    static SocketVoiceEngine create(Config config,Events events,String callerContext,Selection selected){
        return switch(selected.provider()){
            case Config.QWEN -> new QwenRealtimeEngine(config,events,callerContext,selected);
            case Config.DOUBAO -> new DoubaoLiveEngine(config,events,callerContext,selected);
            case Config.MIMO -> new MimoVoiceEngine(config,events,callerContext,selected);
            case Config.GEMINI -> new GeminiLiveEngine(config,events,callerContext,selected);
            default -> Config.OPENAI.equals(selected.provider()) && Config.isOpenAiLiveModel(selected.model())
                    ? new OpenAiLiveEngine(config,events,callerContext,selected)
                    : new OpenAiRealtimeEngine(config,events,callerContext,selected);
        };
    }
}

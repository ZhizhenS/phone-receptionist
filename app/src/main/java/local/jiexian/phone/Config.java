package local.jiexian.phone;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

final class Config {
    static final String DEFAULT_MODEL="gpt-live-1.2", LIVE_11_MODEL="gpt-live-1.1", REALTIME_MODEL="gpt-realtime-2.1", MINI_MODEL="gpt-realtime-2.1-mini";
    static final String LIVE_DELEGATION_TEXT_MODEL="gpt-6-luna", LIVE_DELEGATION_AUDIO_MODEL="gpt-6.3-astra";
    static final String DEFAULT_SPEECH_EAGERNESS="medium";
    static final String[] SPEECH_EAGERNESS_OPTIONS={"low","medium","high"};
    static final String GEMINI_MODEL="gemini-2.5-flash-native-audio-preview-12-2025";
    static final String QWEN_MODEL="qwen3.8-omni-flash-realtime", QWEN_CHAT_MODEL="qwen-turbo-latest";
    static final String DOUBAO_MODEL="1.2.1.1", DOUBAO_RESOURCE_ID="volc.speech.dialog", DOUBAO_APP_KEY="PlgvMymc7f3tQnJ6";
    static final String MIMO_MODEL="mimo-v2.6-flash", MIMO_ASR_MODEL="mimo-v2.5-asr", MIMO_TTS_MODEL="mimo-v2.5-tts";
    static final String[] REALTIME_VOICES={"marin","cedar","ash","ballad","coral","sage","verse","alloy","echo","shimmer"};
    static final String[] LIVE_11_VOICES={"marin","cedar","stone","pearl","willow","vesper","quartz","ripple","beacon","halo",
            "gleam","meridian","tempo","coral","sage","ash","ballad","verse","alloy","echo","shimmer"};
    static final String[] VOICES={"bailin","tanyang","marin","cedar","stone","pearl","willow","vesper","quartz","ripple","beacon","halo",
            "gleam","meridian","tempo","senda","lino","yaz","orkun","sandeul","aabha","yomna","nader",
            "coral","sage","ash","ballad","verse","alloy","echo","shimmer"};
    static final String OPENAI="openai", GEMINI="gemini", DEEPSEEK="deepseek", QWEN="qwen", DOUBAO="doubao", MIMO="mimo";
    static final String DEFAULT_GREETING="喂你好，请问有什么事？";
    static final String[] GEMINI_VOICES={"Aoede","Puck","Charon","Kore","Fenrir","Leda","Zephyr"};
    static final String[] QWEN_VOICES={"Cherry","Serena","Ethan","Chelsie","Tina"};
    static final String[] DOUBAO_VOICES={"zh_female_vv_jupiter_bigtts","zh_female_xiaohe_jupiter_bigtts",
            "zh_male_yunzhou_jupiter_bigtts","zh_male_xiaotian_jupiter_bigtts"};
    static final String[] MIMO_VOICES={"mimo_default","default_zh","Chloe","default_en"};
    static final String RULE_PRESET_DAILY="像替家人朋友顺手接个电话，语气自然放松。快递外卖直接说「放门口就行」或「放驿站吧」，记下位置或取件码后按「配送」挂断。推销、贷款、办卡、保险、AI自动外呼或只盘问「是不是本人」的陌生来电，听清性质立刻挂断（类别骚扰或催收），不要寒暄。熟人正事记下来意并问要不要回电。";
    static final String RULE_PRESET_STRICT="防骚扰优先。凡是推销、贷款授信、信用卡分期、保险理财、房产装修、教育培训、运营商营销、AI外呼或开场不报家门只核实姓名的，第一时间调用 finish_call 挂断，绝不核实任何个人身份或欠款。仅快递外卖确认放置点，熟人正事简短记录转告。";
    static final String RULE_PRESET_BUSINESS="语气温和礼貌、言简意赅。告诉对方机主当前正在开会或不便接听，请对方留下姓名、单位、来意及是否需要回电，记录清楚后礼貌道别并按「熟人」或「其他」挂断。明显营销广告或按键群呼仍直接礼貌拒绝并挂断。";
    final SharedPreferences prefs;
    final Context app;
    private boolean modelsChecked;
    Config(Context context) {
        app = context.getApplicationContext();
        prefs = app.getSharedPreferences("settings", Context.MODE_PRIVATE);
    }
    private synchronized void migrateModels(){
        if(modelsChecked)return;
        String customUrl=prefs.getString(field(OPENAI,"baseUrl"),"").trim();
        if(!prefs.getBoolean("migratedGptLive11",false)){
            var edit=prefs.edit();
            String key=field(OPENAI,"model"),old=canonicalOpenAiModel(prefs.getString(key,null));
            if(REALTIME_MODEL.equals(old)||MINI_MODEL.equals(old)){
                edit.putString(key,customUrl.isEmpty()?DEFAULT_MODEL:LIVE_11_MODEL);
            }
            edit.putBoolean("migratedGptLive11",true).apply();
        }
        if(!prefs.getBoolean("migratedGptLive12",false)){
            var edit=prefs.edit();
            String key=field(OPENAI,"model"),old=canonicalOpenAiModel(prefs.getString(key,null));
            if(customUrl.isEmpty() && LIVE_11_MODEL.equals(old)){
                edit.putString(key,DEFAULT_MODEL);
            }
            edit.putBoolean("migratedGptLive12",true).apply();
        }
        String field=field(DEEPSEEK,"model");
        String saved=prefs.getString(field,null);
        if("deepseek-chat".equals(saved))prefs.edit().putString(field,migratedModel(DEEPSEEK,saved)).apply();
        modelsChecked=true;
    }
    String defaultRules() {
        try (InputStream in = app.getAssets().open("rules.txt")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
        } catch (IOException e) { throw new IllegalStateException("无法读取接听规则", e); }
    }
    String rules() {
        return migratedRules(prefs.getString("rules",null),this::defaultRules);
    }
    static String migratedRules(String saved,java.util.function.Supplier<String> current){
        if(saved==null)return current.get();
        // The previous settings page also saved the unedited bundled prompt.
        try {
            byte[] hash=java.security.MessageDigest.getInstance("SHA-256").digest(saved.trim().replace("\r\n","\n").getBytes(StandardCharsets.UTF_8));
            String digest=String.format(java.util.Locale.ROOT,"%064x",new java.math.BigInteger(1,hash));
            if(digest.equals("aeaa89ce5b2222e2943ede9edd58d20964acb787ec6a1f53212207e0e28fc961") || digest.equals("9f5fe7c91b48c6dfa785140f41367d526224cbb6b7c0c114ba130c613dfedd34")
                    || digest.equals("4426197099f625afd806921481001278e3e8bdf86cca08e4b0a780f7893ea45c"))return current.get();
        }catch(java.security.NoSuchAlgorithmException impossible){throw new AssertionError(impossible);}
        return saved;
    }
    String engine(){return prefs.getString("engine",OPENAI);}
    static boolean validGreeting(String message){
        String compact=java.text.Normalizer.normalize(message,java.text.Normalizer.Form.NFKC)
                .toLowerCase(java.util.Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]","");
        return !compact.isEmpty() && !compact.matches(".*((?<![a-z])ai(?![a-z])|人工智能|合成的?[语語]音|[机機]器人|[自]动(语音|接听)|自動(語音|接聽)|[机機]主本人|我(就|正)?是(这部手机的?|這部手機的?)?([机機]主|本人)|[机機]主(就)?是我).*");
    }
    String greeting(){
        String saved=prefs.getString("greeting",DEFAULT_GREETING);
        return validGreeting(saved)?saved:DEFAULT_GREETING;
    }
    int ringDelaySec(){return Math.max(2,Math.min(15,prefs.getInt("ringDelay",5)));}
    static String field(String provider,String name){return OPENAI.equals(provider)?name:provider+"."+name;}
    String model(String provider){
        migrateModels();
        String fallback=switch(provider){
            case GEMINI -> GEMINI_MODEL;
            case QWEN -> QWEN_MODEL;
            case DOUBAO -> DOUBAO_MODEL;
            case MIMO -> MIMO_MODEL;
            case DEEPSEEK -> "deepseek-flash";
            default -> DEFAULT_MODEL;
        };
        String saved=prefs.getString(field(provider,"model"),fallback);
        return migratedModel(provider,saved);
    }
    private static final java.util.Set<String> OFFICIAL_OPENAI_MODELS=java.util.Set.of(
            "gpt-live-1.2","gpt-live-1.1","gpt-live-1","gpt-live-1.0",
            "gpt-realtime-2.1","gpt-realtime-2.1-mini","gpt-realtime","gpt-realtime-mini",
            "gpt-4o-realtime-preview","gpt-4o-mini-realtime-preview"
    );
    static String canonicalOpenAiModel(String model){
        if(model==null)return "";
        String trimmed=model.trim();
        String lower=trimmed.toLowerCase(java.util.Locale.ROOT);
        if(OFFICIAL_OPENAI_MODELS.contains(lower))return lower;
        if(lower.length()>11 && lower.substring(lower.length()-11).matches("-[0-9]{4}-[0-9]{2}-[0-9]{2}")){
            String base=lower.substring(0,lower.length()-11);
            if(OFFICIAL_OPENAI_MODELS.contains(base))return lower;
        }
        return trimmed;
    }
    static boolean isOpenAiLiveModel(String model){
        return model!=null && model.trim().toLowerCase(java.util.Locale.ROOT).startsWith("gpt-live");
    }
    static String migratedModel(String provider,String saved){
        if(DEEPSEEK.equals(provider) && "deepseek-chat".equals(saved))return "deepseek-flash";
        if(OPENAI.equals(provider) && saved!=null)return canonicalOpenAiModel(saved);
        return saved;
    }
    static boolean supportsLive12Features(String model){
        if(model==null)return false;
        String m=model.trim().toLowerCase(java.util.Locale.ROOT);
        if(!m.startsWith("gpt-live-"))return false;
        String rest=m.substring("gpt-live-".length());
        if(rest.isEmpty())return false;
        int dash=rest.indexOf('-');
        String ver=dash>=0?rest.substring(0,dash):rest;
        String[] parts=ver.split("\\.",-1);
        if(parts.length==0)return false;
        for(String part:parts){
            if(part.isEmpty())return false;
            for(int i=0;i<part.length();i++){
                char ch=part.charAt(i);
                if(ch<'0' || ch>'9')return false;
            }
        }
        try{
            int major=Integer.parseInt(parts[0]);
            if(major>1)return true;
            if(major<1 || parts.length<2)return false;
            return Integer.parseInt(parts[1])>=2;
        }catch(NumberFormatException e){
            return false;
        }
    }
    static String[] allowedOpenAiVoices(String model){
        if(supportsLive12Features(model))return VOICES;
        if(isOpenAiLiveModel(model))return LIVE_11_VOICES;
        return REALTIME_VOICES;
    }
    static String defaultVoiceFor(String provider,String model){
        if(OPENAI.equals(provider))return supportsLive12Features(model)?"bailin":"marin";
        return voices(provider)[0];
    }
    static String compatibleVoice(String provider,String model,String requestedVoice){
        if(!OPENAI.equals(provider)){
            return requestedVoice==null || requestedVoice.isBlank()?voices(provider)[0]:requestedVoice;
        }
        String[] allowed=allowedOpenAiVoices(model);
        if(requestedVoice!=null){
            for(String v:allowed)if(v.equals(requestedVoice))return requestedVoice;
        }
        return "marin";
    }
    static String normalizedSpeechEagerness(String value){
        if(value==null)return DEFAULT_SPEECH_EAGERNESS;
        String norm=value.trim().toLowerCase(java.util.Locale.ROOT);
        for(String opt:SPEECH_EAGERNESS_OPTIONS)if(opt.equals(norm))return opt;
        return DEFAULT_SPEECH_EAGERNESS;
    }
    String speechEagerness(){
        return normalizedSpeechEagerness(prefs.getString(field(OPENAI,"speechEagerness"),DEFAULT_SPEECH_EAGERNESS));
    }
    boolean includeInputAudio(){
        return prefs.getBoolean(field(OPENAI,"includeInputAudio"),true);
    }
    static String[] voices(String provider){
        return switch(provider){
            case GEMINI -> GEMINI_VOICES;
            case QWEN -> QWEN_VOICES;
            case DOUBAO -> DOUBAO_VOICES;
            case MIMO -> MIMO_VOICES;
            default -> VOICES;
        };
    }
    String voice(String provider){
        String m=model(provider);
        String saved=prefs.getString(field(provider,"voice"),defaultVoiceFor(provider,m));
        return compatibleVoice(provider,m,saved);
    }
    String baseUrl(String provider){return prefs.getString(field(provider,"baseUrl"),"").trim();}
    static boolean isValidUrl(String custom){
        if(custom==null)return false;
        String trimmed=custom.trim();
        while(trimmed.endsWith("/"))trimmed=trimmed.substring(0,trimmed.length()-1);
        if(trimmed.isEmpty())return false;
        String lower=trimmed.toLowerCase(java.util.Locale.ROOT);
        if(!lower.startsWith("https://") && !lower.startsWith("wss://"))return false;
        String httpEquiv=lower.startsWith("wss://")?"https://"+trimmed.substring(6):trimmed;
        okhttp3.HttpUrl parsed=okhttp3.HttpUrl.parse(httpEquiv);
        return parsed!=null && !parsed.host().isEmpty();
    }
    static String normalizedUrl(String custom,String fallback){
        if(!isValidUrl(custom))return fallback;
        String trimmed=custom.trim();
        while(trimmed.endsWith("/"))trimmed=trimmed.substring(0,trimmed.length()-1);
        return trimmed;
    }
    String appId(String provider){return prefs.getString(field(provider,"appId"),"").trim();}
    String resourceId(String provider){
        String saved=prefs.getString(field(provider,"resourceId"),"").trim();
        return saved.isEmpty()?DOUBAO_RESOURCE_ID:saved;
    }
    String appKey(String provider){
        String saved=prefs.getString(field(provider,"appKey"),"").trim();
        return saved.isEmpty()?DOUBAO_APP_KEY:saved;
    }
    static String providerDisplayName(String provider){
        return switch(provider){
            case QWEN -> "阿里云百炼";
            case DOUBAO -> "字节豆包";
            case MIMO -> "小米 MiMo";
            case GEMINI -> "Gemini Live";
            case DEEPSEEK -> "DeepSeek";
            default -> "OpenAI";
        };
    }
    boolean hasKey(String provider){return prefs.contains(field(provider,"key"));}
    boolean hasCredentials(String provider){
        if(DOUBAO.equals(provider))return hasKey(DOUBAO) && !appId(DOUBAO).isBlank();
        return hasKey(provider);
    }
    String summaryProvider(){
        if(hasKey(DEEPSEEK))return DEEPSEEK;
        String active=engine();
        if((QWEN.equals(active) || MIMO.equals(active) || OPENAI.equals(active)) && hasKey(active))return active;
        return null;
    }
    boolean summaryEnabled(){return prefs.getBoolean("summary",false) && summaryProvider()!=null;}
    boolean auto() { return prefs.getBoolean("auto", false); }
    boolean recording() { return prefs.getBoolean("recording", false); }
    void auto(boolean value) { prefs.edit().putBoolean("auto", value).apply(); }
    /**
     * Remembered vertical offset (px) of the in-call overlay, shared by the card and the side capsule.
     * 0.8.0 uses a new key so the old top-of-screen position is dropped for the mid-screen default.
     */
    int overlayY(int fallback){return prefs.getInt("overlayYMid",fallback);}
    void saveOverlayY(int y){prefs.edit().putInt("overlayYMid",y).apply();}
    void markMicMutedByApp(boolean originalMuted,String callKey,long timestampMs){
        if(callKey==null || callKey.isEmpty())return;
        prefs.edit().putBoolean("micMutedByApp",true).putBoolean("micOriginalMuted",originalMuted)
                .putString("micCallKey",callKey).putLong("micMutedAtMs",timestampMs).apply();
    }
    void clearMicMutedByApp(){
        if(prefs.getBoolean("micMutedByApp",false)){
            prefs.edit().remove("micMutedByApp").remove("micOriginalMuted")
                    .remove("micCallKey").remove("micMutedAtMs").apply();
        }
    }
    boolean micMutedByApp(){return prefs.getBoolean("micMutedByApp",false);}
    boolean micOriginalMuted(){return prefs.getBoolean("micOriginalMuted",false);}
    String micCallKey(){return prefs.getString("micCallKey","");}
    long micMutedAtMs(){return prefs.getLong("micMutedAtMs",0L);}

    private SecretKey secret(String provider, boolean create) throws GeneralSecurityException, IOException {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        SecretKey k = (SecretKey) ks.getKey("jiexian-"+provider, null);
        if (k != null) return k;
        if (!create) throw new GeneralSecurityException("请重新填写 API Key");
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder("jiexian-"+provider, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
        return generator.generateKey();
    }
    void stageKey(SharedPreferences.Editor edit,String provider,String key) throws GeneralSecurityException, IOException {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, secret(provider,true));
        byte[] encrypted = c.doFinal(key.getBytes(StandardCharsets.UTF_8));
        edit.putString(field(provider,"iv"), Base64.encodeToString(c.getIV(), Base64.NO_WRAP))
                .putString(field(provider,"key"), Base64.encodeToString(encrypted, Base64.NO_WRAP));
    }
    String key(String provider) throws GeneralSecurityException, IOException {
        var stored=prefs.getAll();
        String ciphertext=(String)stored.get(field(provider,"key"));
        return ciphertext==null?"":decryptKey(provider,(String)stored.get(field(provider,"iv")),ciphertext);
    }
    String decryptKey(String provider,String iv,String ciphertext) throws GeneralSecurityException, IOException {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, secret(provider,false), new GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)));
        return new String(c.doFinal(Base64.decode(ciphertext, Base64.NO_WRAP)), StandardCharsets.UTF_8);
    }
    void forgetKey(String provider){
        var edit=prefs.edit().remove(field(provider,"key")).remove(field(provider,"iv"));
        if(provider.equals(engine()))edit.putBoolean("auto",false);
        if(provider.equals(DEEPSEEK))edit.putBoolean("summary",false);
        edit.apply();
    }
}

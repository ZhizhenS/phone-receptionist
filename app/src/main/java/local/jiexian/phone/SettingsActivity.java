package local.jiexian.phone;

import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.*;
import android.widget.*;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public final class SettingsActivity extends Screen {
    private static final String[] LIVE_PROVIDERS={Config.OPENAI,Config.QWEN,Config.DOUBAO,Config.MIMO,Config.GEMINI};
    private Config config;
    private final List<TextView> engineTabs=new ArrayList<>();
    private final List<ProviderFields> liveFields=new ArrayList<>();
    private ProviderFields openAi,qwen,doubao,mimo,gemini,deepSeek;
    private int selectedIndex;
    private EditText greeting,rules;
    private int delaySec;
    private TextView delayValue;
    private SeekBar delayBar;
    private Switch recording,summary;
    private TextView realtimeStatus,summaryStatus;
    private VoiceEngine probe;
    private VoicePreview preview;
    private ProviderFields previewFields;
    private PrivateUpdater updater;
    private PrivateUpdater.UpdateManifest availableUpdate;
    private final PrivateUpdater.CommitListener commitListener=this::onCommitFallbackResult;
    private TextView updateStatus;
    private Button checkUpdateBtn,applyUpdateBtn,openDownloadsBtn;

    /** Display text for a voice chip. Only the label carries the note; the stored value stays the bare id. */
    static String voiceLabel(String provider,String id){
        if(Config.OPENAI.equals(provider)){
            if("bailin".equals(id))return "bailin · 中文女声";
            if("tanyang".equals(id))return "tanyang · 中文男声";
            if("marin".equals(id))return "marin · 推荐女声";
            if("cedar".equals(id))return "cedar · 推荐男声";
            if("stone".equals(id))return "stone · 沉稳男声";
            if("pearl".equals(id))return "pearl · 清亮柔和";
            if("willow".equals(id))return "willow · 温婉松弛";
            if("vesper".equals(id))return "vesper · 低沉磁性";
            if("senda".equals(id))return "senda · 西语女声";
            if("lino".equals(id))return "lino · 西语男声";
            if("aabha".equals(id))return "aabha · 印英女声";
            if("sandeul".equals(id))return "sandeul · 韩语";
            if("yaz".equals(id))return "yaz · 土语女声";
            if("orkun".equals(id))return "orkun · 土语男声";
            if("yomna".equals(id))return "yomna · 阿语女声";
            if("nader".equals(id))return "nader · 阿语男声";
        }else if(Config.QWEN.equals(provider)){
            if("Cherry".equals(id))return "Cherry · 温柔女声";
            if("Serena".equals(id))return "Serena · 亲切知性";
            if("Ethan".equals(id))return "Ethan · 自然男声";
            if("Chelsie".equals(id))return "Chelsie · 甜美轻快";
            if("Tina".equals(id))return "Tina · 利落女声";
        }else if(Config.DOUBAO.equals(provider)){
            if("zh_female_vv_jupiter_bigtts".equals(id))return "灵动女声 VV";
            if("zh_female_xiaohe_jupiter_bigtts".equals(id))return "亲切女声 小何";
            if("zh_male_yunzhou_jupiter_bigtts".equals(id))return "沉稳男声 云舟";
            if("zh_male_xiaotian_jupiter_bigtts".equals(id))return "清亮男声 小天";
        }else if(Config.MIMO.equals(provider)){
            if("mimo_default".equals(id))return "mimo_default · 小米默认";
            if("default_zh".equals(id))return "default_zh · 中文女声";
            if("Chloe".equals(id))return "Chloe · 活泼明亮";
            if("default_en".equals(id))return "default_en · 英文女声";
        }
        return id;
    }

    private final class ProviderFields {
        final String provider;
        final LinearLayout box;
        final EditText secret,model,baseUrl,appId,resourceId;
        final Button clear;
        final List<TextView> voiceChips=new ArrayList<>();
        final List<String[]> presets=new ArrayList<>();
        final List<TextView> presetChips=new ArrayList<>();
        final LinearLayout live12Box;
        final List<TextView> eagernessChips=new ArrayList<>();
        final Switch includeAudio;
        String voice,eagerness;
        Button listen;
        ProviderFields(LinearLayout parent,String provider,boolean live){
            this.provider=provider;
            box=column();parent.addView(box,wide());

            if(Config.DOUBAO.equals(provider)){
                fieldTitle(box,"App ID（火山控制台获取）");
                appId=input(box,"填写 App ID",config.appId(provider),InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
                fieldTitle(box,"Access Key / Token");
            }else{
                appId=null;
                fieldTitle(box,"API Key");
            }

            LinearLayout keyRow=row(box);
            secret=input(null,"","",InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_PASSWORD);
            secret.setTransformationMethod(android.text.method.PasswordTransformationMethod.getInstance());
            secret.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
            keyRow.addView(secret,weight(1));gap(keyRow,6);
            clear=small(keyRow,"清除密钥",Tone.GHOST,this::confirmForget);clear.setTextColor(RED);
            keyHint();

            if(Config.DOUBAO.equals(provider)){
                fieldTitle(box,"Resource ID（一般保持默认即可）");
                resourceId=input(box,Config.DOUBAO_RESOURCE_ID,config.resourceId(provider),InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            }else resourceId=null;

            fieldTitle(box,"模型");
            model=input(box,"模型名称",config.model(provider),InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            switch(provider){
                case Config.OPENAI -> {
                    presets.add(new String[]{"全双工旗舰 "+Config.DEFAULT_MODEL,Config.DEFAULT_MODEL});
                    presets.add(new String[]{"稳定版 "+Config.LIVE_11_MODEL,Config.LIVE_11_MODEL});
                    presets.add(new String[]{"旧版兼容 "+Config.REALTIME_MODEL,Config.REALTIME_MODEL});
                }
                case Config.QWEN -> {
                    presets.add(new String[]{"Qwen3.8 Omni Flash",Config.QWEN_MODEL});
                    presets.add(new String[]{"Qwen Omni Turbo","qwen-omni-turbo-realtime-latest"});
                }
                case Config.DOUBAO -> {
                    presets.add(new String[]{"豆包端到端 1.2.1.1",Config.DOUBAO_MODEL});
                }
                case Config.MIMO -> {
                    presets.add(new String[]{"MiMo-V2.6 Flash",Config.MIMO_MODEL});
                    presets.add(new String[]{"MiMo-V2.6 Pro","mimo-v2.6-pro"});
                }
                case Config.GEMINI -> presets.add(new String[]{"恢复默认模型",Config.GEMINI_MODEL});
            }
            if(!presets.isEmpty()){
                Flow chips=flow(box,8,8);
                for(String[] preset:presets)presetChips.add(chip(chips,preset[0],()->{
                    stopPreview();model.setText(preset[1]);caretToEnd(model);
                }));
                model.addTextChangedListener(new TextWatcher(){
                    public void beforeTextChanged(CharSequence s,int a,int b,int c){}
                    public void onTextChanged(CharSequence s,int a,int b,int c){}
                    public void afterTextChanged(Editable s){
                        if(previewFields==ProviderFields.this)stopPreview();
                        markPresets();markVoices();
                    }
                });
                markPresets();
            }

            if(live){
                String savedUrl=config.baseUrl(provider);
                LinearLayout urlWrap=column();
                TextView urlToggle=small(box,savedUrl.isEmpty()?"▸ 自定义接口地址 / 中转站（可选）":"▾ 自定义接口地址（已填写）",Tone.GHOST,null);
                ((LinearLayout.LayoutParams)urlToggle.getLayoutParams()).topMargin=dp(10);
                String urlHint=switch(provider){
                    case Config.QWEN -> "默认官方，可填 wss://<WorkspaceId>.cn-beijing.maas.aliyuncs.com/api-ws/v1/realtime";
                    case Config.DOUBAO -> "默认 wss://openspeech.bytedance.com/api/v3/realtime/dialogue";
                    case Config.MIMO -> "默认 https://api.xiaomimimo.com/v1";
                    case Config.GEMINI -> "默认官方 wss://generativelanguage.googleapis.com/...";
                    default -> "默认官方 wss://...，可填兼容中转站地址";
                };
                baseUrl=input(urlWrap,urlHint,savedUrl,InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_URI);
                urlWrap.setVisibility(savedUrl.isEmpty()?View.GONE:View.VISIBLE);
                urlToggle.setOnClickListener(v->{
                    boolean show=urlWrap.getVisibility()!=View.VISIBLE;
                    urlWrap.setVisibility(show?View.VISIBLE:View.GONE);
                    urlToggle.setText(show?"▾ 收起自定义接口地址":"▸ 自定义接口地址 / 中转站（可选）");
                });
                box.addView(urlWrap,wide());

                fieldTitle(box,"音色");
                if(Config.OPENAI.equals(provider))note(box,"1.2 原生中文推荐试听 bailin / tanyang，通用推荐 marin / cedar / stone。");
                String[] options=Config.voices(provider);
                String saved=config.voice(provider);
                voice=Arrays.asList(options).contains(saved)?saved:options[0];
                Flow chips=flow(box,8,8);
                for(String id:options){
                    TextView chip=chip(chips,voiceLabel(provider,id),()->{
                        if(previewFields==this)stopPreview();
                        voice=id;markVoices();
                    });
                    chip.setTag(id);voiceChips.add(chip);
                }
                if(Config.OPENAI.equals(provider)){
                    live12Box=column();
                    fieldTitle(live12Box,"接话积极度（gpt-live-1.2 专属）");
                    eagerness=config.speechEagerness();
                    Flow eagerFlow=flow(live12Box,8,8);
                    String[][] eagerOpts={
                            {"low","稳重防抢话 · low"},
                            {"medium","均衡自然 · medium"},
                            {"high","敏捷快接 · high"}
                    };
                    for(String[] opt:eagerOpts){
                        String val=opt[0];
                        TextView c=chip(eagerFlow,opt[1],()->{
                            eagerness=val;
                            markEagerness();
                        });
                        c.setTag(val);
                        eagernessChips.add(c);
                    }
                    markEagerness();
                    note(live12Box,"报取件码或长号码建议选稳重或均衡，避免对方停顿喘气时过早插话。");
                    includeAudio=switchRow(live12Box,"原声辅助后台判别（1.2 专属）",
                            "将来电原声同步传给后台委托模型，更准识别 AI 推销腔与催收语气",null);
                    includeAudio.setChecked(config.includeInputAudio());
                    box.addView(live12Box,wide());
                }else{
                    live12Box=null;
                    includeAudio=null;
                }
                markVoices();
                LinearLayout actions=row(box);((LinearLayout.LayoutParams)actions.getLayoutParams()).topMargin=dp(16);
                listen=button(null,"▶ 试听当前音色",Tone.TONAL,()->togglePreview(this));
                actions.addView(listen,weight(1));gap(actions,10);
                Button test=button(null,"保存并测试连接",Tone.PRIMARY,SettingsActivity.this::testVoice);
                actions.addView(test,weight(1));
            }else{
                baseUrl=null;
                voice=null;
                live12Box=null;
                includeAudio=null;
            }
        }
        void markEagerness(){
            for(TextView c:eagernessChips)chip(c,c.getTag().equals(eagerness));
        }
        void markPresets(){
            String raw=model.getText().toString().trim();
            String current=Config.OPENAI.equals(provider)?Config.canonicalOpenAiModel(raw):raw;
            for(int i=0;i<presets.size();i++)chip(presetChips.get(i),presets.get(i)[1].equals(current));
        }
        void markVoices(){
            if(Config.OPENAI.equals(provider)){
                String currentModel=model.getText().toString().trim();
                boolean live12=Config.supportsLive12Features(currentModel);
                if(live12Box!=null)live12Box.setVisibility(live12?View.VISIBLE:View.GONE);
                var allowed=Arrays.asList(Config.allowedOpenAiVoices(currentModel));
                voice=Config.compatibleVoice(provider,currentModel,voice);
                for(TextView chip:voiceChips){
                    chip.setVisibility(allowed.contains(chip.getTag())?View.VISIBLE:View.GONE);
                    chip(chip,chip.getTag().equals(voice));
                }
                return;
            }
            for(TextView chip:voiceChips){
                chip.setVisibility(View.VISIBLE);
                chip(chip,chip.getTag().equals(voice));
            }
        }
        void confirmForget(){
            new AlertDialog.Builder(SettingsActivity.this).setTitle("清除密钥")
                    .setMessage("清除本机已加密保存的 "+Config.providerDisplayName(provider)+" 密钥？清除后需重新填写才能使用。")
                    .setNegativeButton("取消",null)
                    .setPositiveButton("清除",(d,w)->{
                        config.forgetKey(provider);secret.setText("");keyHint();
                        if(provider.equals(Config.DEEPSEEK) && !config.summaryEnabled())summary.setChecked(false);
                    }).show();
        }
        void keyHint(){
            boolean saved=config.hasKey(provider);
            secret.setHint(saved?"已加密保存 · 输入新密钥可替换":"在此粘贴本机密钥");
            clear.setVisibility(saved?View.VISIBLE:View.GONE);
        }
        boolean valid(){
            if(Config.DOUBAO.equals(provider) && appId!=null && appId.getText().toString().isBlank()){
                appId.setError("请填写豆包 App ID");return false;
            }
            if(baseUrl!=null){
                String rawUrl=baseUrl.getText().toString().trim();
                if(!rawUrl.isEmpty() && !Config.isValidUrl(rawUrl)){
                    baseUrl.setError("请输入合法的 https:// 或 wss:// 地址");return false;
                }
            }
            if(!model.getText().toString().isBlank())return true;
            model.setError("请填写模型名");return false;
        }
        boolean hasKey(){return config.hasKey(provider) || !secret.getText().toString().isBlank();}
        boolean hasCredentials(){
            if(!hasKey())return false;
            return !Config.DOUBAO.equals(provider) || (appId!=null && !appId.getText().toString().isBlank());
        }
        boolean stage(SharedPreferences.Editor edit){
            String key=secret.getText().toString().trim();
            if(!key.isEmpty()){
                try{config.stageKey(edit,provider,key);}catch(Exception error){secret.setError("密钥保存失败");return false;}
            }
            edit.putString(Config.field(provider,"model"),Config.migratedModel(provider,model.getText().toString().trim()));
            if(voice!=null)edit.putString(Config.field(provider,"voice"),voice);
            if(baseUrl!=null)edit.putString(Config.field(provider,"baseUrl"),baseUrl.getText().toString().trim());
            if(appId!=null)edit.putString(Config.field(provider,"appId"),appId.getText().toString().trim());
            if(resourceId!=null){
                String rid=resourceId.getText().toString().trim();
                edit.putString(Config.field(provider,"resourceId"),rid.isEmpty()?Config.DOUBAO_RESOURCE_ID:rid);
            }
            if(Config.OPENAI.equals(provider) && eagerness!=null){
                edit.putString(Config.field(provider,"speechEagerness"),Config.normalizedSpeechEagerness(eagerness));
            }
            if(Config.OPENAI.equals(provider) && includeAudio!=null){
                edit.putBoolean(Config.field(provider,"includeInputAudio"),includeAudio.isChecked());
            }
            return true;
        }
    }

    @Override public void onCreate(Bundle state){
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);super.onCreate(state);
        config=new Config(this);body.setFocusableInTouchMode(true);
        header("模型与接听规则",true);

        if(PrivateUpdater.isConfigured()){
            LineAccess.init(this);
            updater=new PrivateUpdater(this);
            LinearLayout ota=section("私有版本更新");
            note(ota,"当前版本：v"+BuildConfig.VERSION_NAME+"（Build "+BuildConfig.VERSION_CODE+"）· 阿里云私有直连通道（纯手动检查，零后台轮询）");
            updateStatus=statusStrip(ota);
            LinearLayout otaActions=row(ota);((LinearLayout.LayoutParams)otaActions.getLayoutParams()).topMargin=dp(12);
            checkUpdateBtn=button(null,"检查更新",Tone.TONAL,this::checkPrivateUpdate);
            otaActions.addView(checkUpdateBtn,weight(1));
            applyUpdateBtn=button(null,"立即无损更新",Tone.PRIMARY,this::applyPrivateUpdate);
            applyUpdateBtn.setVisibility(View.GONE);
            LinearLayout.LayoutParams alp=weight(1);alp.leftMargin=dp(10);
            otaActions.addView(applyUpdateBtn,alp);
            openDownloadsBtn=button(ota,"打开系统下载目录",Tone.OUTLINE,this::openSystemDownloads);
            openDownloadsBtn.setVisibility(View.GONE);
            PrivateUpdater.UiSnapshot snap=PrivateUpdater.attachCommitListener(commitListener);
            if(snap.manifest()!=null && snap.manifest().versionCode()>BuildConfig.VERSION_CODE){
                availableUpdate=snap.manifest();
                applyUpdateBtn.setText("立即更新 v"+snap.manifest().versionName());
                paint(applyUpdateBtn,Tone.PRIMARY);
                applyUpdateBtn.setVisibility(View.VISIBLE);
                if(snap.awaitingCommit()){
                    checkUpdateBtn.setEnabled(false);
                    applyUpdateBtn.setEnabled(false);
                    if(snap.lastResult()!=null)strip(updateStatus,snap.lastResult().message());
                }else if(snap.lastResult()!=null){
                    strip(updateStatus,snap.lastResult().message());
                    applyUpdateBtn.setEnabled(true);
                    if(snap.lastResult().mode()==PrivateUpdater.InstallMode.SAVED_TO_DOWNLOADS){
                        openDownloadsBtn.setVisibility(View.VISIBLE);
                    }
                }
            }
        }

        LinearLayout live=section("实时语音引擎");
        note(live,"国内服务商（百炼、豆包、小米 MiMo）支持大陆网络直连免代理；所有密钥均通过 AndroidKeyStore 仅加密保存在本机。");
        Flow tabFlow=flow(live,8,8);
        String activeEngine=config.engine();
        for(int i=0;i<LIVE_PROVIDERS.length;i++){
            final int idx=i;
            String p=LIVE_PROVIDERS[i];
            if(p.equals(activeEngine))selectedIndex=i;
            engineTabs.add(chip(tabFlow,Config.providerDisplayName(p),()->{
                if(selectedIndex==idx)return;
                stopPreview();stopProbe();strip(realtimeStatus,"");
                showEngine(idx);
            }));
        }
        openAi=new ProviderFields(live,Config.OPENAI,true);
        qwen=new ProviderFields(live,Config.QWEN,true);
        doubao=new ProviderFields(live,Config.DOUBAO,true);
        mimo=new ProviderFields(live,Config.MIMO,true);
        gemini=new ProviderFields(live,Config.GEMINI,true);
        liveFields.addAll(List.of(openAi,qwen,doubao,mimo,gemini));
        realtimeStatus=statusStrip(live);
        showEngine(selectedIndex);

        LinearLayout policy=section("接听触发与话术");
        fieldTitle(policy,"陌生来电响铃秒数");
        delaySec=config.ringDelaySec();
        delayValue=text("",20,TEAL_DARK,true);policy.addView(delayValue,wide());
        LinearLayout stepper=row(policy);((LinearLayout.LayoutParams)stepper.getLayoutParams()).topMargin=dp(8);
        Button minus=small(stepper,"−",Tone.OUTLINE,()->delayBar.setProgress(delayBar.getProgress()-1));
        minus.setTextSize(20);minus.setLayoutParams(new LinearLayout.LayoutParams(dp(46),dp(46)));minus.setPadding(0,0,0,0);
        delayBar=new SeekBar(this);delayBar.setMax(13);delayBar.setProgress(delaySec-2);
        delayBar.setProgressTintList(ColorStateList.valueOf(TEAL));delayBar.setThumbTintList(ColorStateList.valueOf(TEAL));
        delayBar.setProgressBackgroundTintList(ColorStateList.valueOf(0xFFCBD5E1));
        delayBar.setContentDescription("陌生来电响铃秒数");
        stepper.addView(delayBar,weight(1));
        Button plus=small(stepper,"+",Tone.OUTLINE,()->delayBar.setProgress(delayBar.getProgress()+1));
        plus.setTextSize(20);plus.setLayoutParams(new LinearLayout.LayoutParams(dp(46),dp(46)));plus.setPadding(0,0,0,0);
        delayBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){
            public void onProgressChanged(SeekBar bar,int progress,boolean user){delaySec=progress+2;showDelay();}
            public void onStartTrackingTouch(SeekBar bar){}
            public void onStopTrackingTouch(SeekBar bar){}
        });
        showDelay();
        note(policy,"可调 2–15 秒；通讯录熟人永远不会被自动接起。");
        fieldTitle(policy,"开场白");
        greeting=input(policy,Config.DEFAULT_GREETING,config.greeting(),InputType.TYPE_CLASS_TEXT);
        LinearLayout rulesHead=row(policy);rulesHead.setPadding(0,dp(10),0,dp(4));
        rulesHead.addView(text("接听规则与场景预设",13.5f,BODY,true),weight(1));
        small(rulesHead,"恢复默认",Tone.GHOST,()->{greeting.setText(Config.DEFAULT_GREETING);rules.setText(config.defaultRules());});
        Flow presets=flow(policy,8,8);
        chip(presets,"日常快递社恐",()->rules.setText(Config.RULE_PRESET_DAILY));
        chip(presets,"严防推销催收",()->rules.setText(Config.RULE_PRESET_STRICT));
        chip(presets,"商务礼貌代接",()->rules.setText(Config.RULE_PRESET_BUSINESS));
        rules=input(policy,"",config.rules(),InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        rules.setMinLines(6);rules.setMaxLines(14);rules.setTextSize(15);rules.setLineSpacing(dp(6),1);
        ((LinearLayout.LayoutParams)rules.getLayoutParams()).topMargin=dp(8);

        LinearLayout post=section("");
        summary=switchRow(post,"通话后智能总结","可选 · 填 DeepSeek 密钥走 DeepSeek；留空时自动复用百炼/MiMo/OpenAI",null);
        summary.setChecked(config.summaryEnabled());
        deepSeek=new ProviderFields(post,Config.DEEPSEEK,false);
        summaryStatus=statusStrip(post);
        button(post,"保存并测试总结连接",Tone.TONAL,()->{
            if(!save(Scope.SUMMARY))return;
            strip(summaryStatus,"正在测试…");
            DeepSeekSummary.test(config,s->{if(!isDestroyed())strip(summaryStatus,s);});
        });

        LinearLayout audio=section("");
        recording=switchRow(audio,"本机双声道录音","双边通话音频与字幕仅保存在本机应用私有目录",null);
        recording.setChecked(config.recording());

        showFooter();
        Button saveAll=button(footer,"保存全部设置",Tone.PRIMARY,()->{if(save(Scope.ALL)){message("设置已保存");finish();}});
        ((LinearLayout.LayoutParams)saveAll.getLayoutParams()).topMargin=0;
        saveAll.setMinHeight(dp(52));saveAll.setTextSize(16.5f);
        body.requestFocus();
    }

    private void showEngine(int position){
        selectedIndex=position;
        for(int i=0;i<engineTabs.size();i++)chip(engineTabs.get(i),i==position);
        for(int i=0;i<liveFields.size();i++)liveFields.get(i).box.setVisibility(i==position?View.VISIBLE:View.GONE);
    }

    private void showDelay(){delayValue.setText("响 "+delaySec+" 秒后自动代接");delayValue.setError(null);}

    private enum Scope { ALL, LIVE, SUMMARY }
    private boolean save(Scope scope){
        ProviderFields selected=liveFields.get(selectedIndex);
        List<ProviderFields> fields=switch(scope){
            case ALL -> {
                var list=new ArrayList<>(liveFields);
                list.add(deepSeek);
                yield list;
            }
            case LIVE -> List.of(selected);
            case SUMMARY -> List.of(deepSeek);
        };
        for(ProviderFields field:fields){
            if(scope==Scope.ALL && field!=selected && !field.hasKey())continue;
            if(!field.valid()){
                if(scope==Scope.ALL){
                    int idx=liveFields.indexOf(field);
                    if(idx>=0)showEngine(idx);
                    field.model.requestFocus();message("请填写 "+Config.providerDisplayName(field.provider)+" 必填项");
                }
                return false;
            }
        }
        if(scope==Scope.LIVE && !selected.hasCredentials()){
            if(Config.DOUBAO.equals(selected.provider) && selected.appId!=null && selected.appId.getText().toString().isBlank()){
                selected.appId.setError("请填写豆包 App ID");
            }else selected.secret.setError("请填写实时语音密钥");
            return false;
        }
        SharedPreferences.Editor edit=config.prefs.edit();
        if(scope==Scope.ALL && !stagePolicy(edit))return false;
        for(ProviderFields field:fields)if(!field.stage(edit))return false;
        if(scope!=Scope.SUMMARY){
            edit.putString("engine",selected.provider);
            if(!selected.hasCredentials())edit.putBoolean("auto",false);
        }
        if(scope!=Scope.LIVE)edit.putBoolean("summary",summary.isChecked());
        edit.apply();
        for(ProviderFields field:fields){field.secret.setText("");field.keyHint();}
        return true;
    }

    private boolean stagePolicy(SharedPreferences.Editor edit){
        int seconds=delaySec;
        if(seconds<2 || seconds>15){delayValue.setError("请选择 2 到 15 秒");return false;}
        String hello=greeting.getText().toString().trim(),policy=rules.getText().toString().trim();
        if(!Config.validGreeting(hello)){greeting.setError("请使用简短问候，避免身份自称");return false;}
        if(policy.isEmpty()){rules.setError("请填写接听规则");return false;}
        edit.putString("greeting",hello).putString("rules",policy).putInt("ringDelay",seconds)
                .putBoolean("recording",recording.isChecked());return true;
    }

    private void stopProbe(){if(probe!=null){probe.close();probe=null;}}
    private void stopPreview(){
        if(preview==null)return;
        preview.close();preview=null;
        previewFields.listen.setText("▶ 试听当前音色");paint(previewFields.listen,Tone.TONAL);
        previewFields=null;strip(realtimeStatus,"");
    }

    /** Plays the voice from the unsaved form values only; nothing is written to SharedPreferences. */
    private void togglePreview(ProviderFields fields){
        if(preview!=null){stopPreview();return;}
        stopProbe();
        String text=VoicePreview.sample(greeting.getText().toString());
        if(text==null){greeting.setError("请使用简短问候，避免身份自称");return;}
        if(!fields.valid())return;
        if(!fields.hasCredentials()){fields.secret.setError("请填写实时语音凭证");return;}
        String voice=fields.voice;
        var selection=new VoiceEngine.Selection(fields.provider,fields.model.getText().toString().trim(),voice);
        previewFields=fields;fields.listen.setText("■ 停止试听");paint(fields.listen,Tone.WARN_SOLID);
        strip(realtimeStatus,"正在生成试听语音（"+voice+"）…");
        preview=new VoicePreview(config,text,selection,status->{stopPreview();strip(realtimeStatus,status);});
        preview.start(
                fields.secret.getText().toString().trim(),
                fields.baseUrl==null?null:fields.baseUrl.getText().toString().trim(),
                fields.appId==null?null:fields.appId.getText().toString().trim(),
                fields.resourceId==null?null:fields.resourceId.getText().toString().trim()
        );
    }

    private void testVoice(){
        stopPreview();stopProbe();
        if(!save(Scope.LIVE))return;
        strip(realtimeStatus,"正在建立实时语音会话…");
        probe=VoiceEngine.create(config,new VoiceEngine.Events(){
            public void ready(){strip(realtimeStatus,Config.providerDisplayName(config.engine())+" 模型已连通");stopProbe();}
            public void failed(String why){strip(realtimeStatus,why);probe=null;}
        },"设置页测试");probe.open(12000);
    }
    private void onCommitFallbackResult(PrivateUpdater.UpdateManifest manifest,PrivateUpdater.InstallResult fallback){
        if(isDestroyed())return;
        availableUpdate=manifest;
        checkUpdateBtn.setEnabled(true);
        strip(updateStatus,fallback.message());
        applyUpdateBtn.setText("立即更新 v"+manifest.versionName());
        paint(applyUpdateBtn,Tone.PRIMARY);
        applyUpdateBtn.setVisibility(View.VISIBLE);
        applyUpdateBtn.setEnabled(true);
        if(fallback.mode()==PrivateUpdater.InstallMode.SAVED_TO_DOWNLOADS){
            openDownloadsBtn.setVisibility(View.VISIBLE);
        }
    }

    private void checkPrivateUpdate(){
        if(updater==null)return;
        checkUpdateBtn.setEnabled(false);
        applyUpdateBtn.setVisibility(View.GONE);
        openDownloadsBtn.setVisibility(View.GONE);
        strip(updateStatus,"正在连接阿里云 HTTPS 私有源检查更新…");
        updater.checkUpdate(manifest->{
            if(isDestroyed())return;
            checkUpdateBtn.setEnabled(true);
            if(manifest.versionCode()<=BuildConfig.VERSION_CODE){
                availableUpdate=null;
                applyUpdateBtn.setVisibility(View.GONE);
                openDownloadsBtn.setVisibility(View.GONE);
                strip(updateStatus,"当前已是最新私有版本（v"+BuildConfig.VERSION_NAME+"）");
                return;
            }
            availableUpdate=manifest;
            String sizeMb=String.format(java.util.Locale.ROOT,"%.2f MB",manifest.apkSize()/(1024.0*1024.0));
            StringBuilder msg=new StringBuilder("发现新版本 v").append(manifest.versionName())
                    .append("（Build ").append(manifest.versionCode()).append(" · ").append(sizeMb).append("）");
            if(!manifest.publishedAt().isEmpty())msg.append(" · ").append(manifest.publishedAt());
            if(!manifest.notes().isEmpty())msg.append("\n").append(manifest.notes());
            strip(updateStatus,msg.toString());
            applyUpdateBtn.setText("立即更新 v"+manifest.versionName());
            paint(applyUpdateBtn,Tone.PRIMARY);
            applyUpdateBtn.setEnabled(true);
            applyUpdateBtn.setVisibility(View.VISIBLE);
        },err->{
            if(isDestroyed())return;
            checkUpdateBtn.setEnabled(true);
            strip(updateStatus,err);
        });
    }

    private void openSystemDownloads(){
        try{startActivity(PrivateUpdater.viewDownloadsIntent());}
        catch(Exception e){message("请打开系统「文件管理 → 下载」安装更新包");}
    }

    private void applyPrivateUpdate(){
        if(updater==null || availableUpdate==null)return;
        final PrivateUpdater.UpdateManifest target=availableUpdate;
        checkUpdateBtn.setEnabled(false);
        applyUpdateBtn.setEnabled(false);
        openDownloadsBtn.setVisibility(View.GONE);
        updater.downloadAndInstall(target,progress->{
            if(!isDestroyed())strip(updateStatus,progress);
        },result->{
            if(isDestroyed())return;
            strip(updateStatus,result.message());
            if(result.mode()==PrivateUpdater.InstallMode.SHIZUKU_COMMITTED
                    || result.mode()==PrivateUpdater.InstallMode.ROOT_COMMITTED){
                // Keep both buttons disabled while process-level 6.5s commit watchdog holds GLOBAL_BUSY.
                checkUpdateBtn.setEnabled(false);
                applyUpdateBtn.setEnabled(false);
            }else if(result.mode()==PrivateUpdater.InstallMode.SAVED_TO_DOWNLOADS){
                checkUpdateBtn.setEnabled(true);
                applyUpdateBtn.setEnabled(true);
                openDownloadsBtn.setVisibility(View.VISIBLE);
            }else{
                checkUpdateBtn.setEnabled(true);
                applyUpdateBtn.setEnabled(true);
            }
        });
    }

    @Override protected void onStop(){stopPreview();stopProbe();super.onStop();}
    @Override protected void onDestroy(){
        stopPreview();stopProbe();
        PrivateUpdater.detachCommitListener(commitListener);
        if(updater!=null){updater.cancel();updater=null;}
        super.onDestroy();
    }
}

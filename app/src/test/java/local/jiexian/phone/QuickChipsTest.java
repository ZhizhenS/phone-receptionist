package local.jiexian.phone;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.Test;
import static org.junit.Assert.*;

public class QuickChipsTest {
    private static List<String> labels(List<QuickChips.Chip> chips){
        return chips.stream().map(QuickChips.Chip::label).toList();
    }

    @Test public void defaultsAreTheThreeOriginalChipsInSpecOrder(){
        assertEquals(List.of("问下具体什么事","问下放哪了","让他稍后再打"),labels(QuickChips.DEFAULTS));
        assertSame(QuickChips.DEFAULTS,QuickChips.localChips(null));
        assertSame(QuickChips.DEFAULTS,QuickChips.localChips(""));
        assertSame(QuickChips.DEFAULTS,QuickChips.localChips("喂，你好，请问是哪位"));
    }

    @Test public void localLayerSwitchesOnTheCallersKeywords(){
        assertEquals(List.of("放门口就行","放驿站发码","问下哪家快递"),labels(QuickChips.localChips("你好，顺丰快递，有你的包裹")));
        assertEquals(List.of("放门口就行","放外卖柜吧","问下到了哪"),labels(QuickChips.localChips("美团外卖，您的餐到了")));
        assertEquals(List.of("不需要直接挂","问他哪家机构","别再打过来了"),labels(QuickChips.localChips("您有一笔贷款额度待领取")));
        assertEquals(List.of("让他发微信说","说稍后回过去","问下几点方便"),labels(QuickChips.localChips("明天下午开会的事想跟他说")));
    }

    @Test public void theRightmostKeywordWinsWhenTopicsMix(){
        assertEquals(0,QuickChips.topic("外卖小哥说他其实是送快递的"));
        assertEquals(1,QuickChips.topic("快递放好了，另外你点的外卖"));
        assertEquals(-1,QuickChips.topic("你好"));
    }

    @Test public void everyChipSetHasThreeDistinctValidChips(){
        for(String text:new String[]{"","快递","外卖","贷款","开会"}){
            List<QuickChips.Chip> chips=QuickChips.localChips(text);
            assertEquals(3,chips.size());
            Set<String> seen=new HashSet<>();
            for(QuickChips.Chip chip:chips){
                assertTrue(seen.add(chip.label()));
                assertNotNull(QuickChips.valid(chip.label()));
                assertEquals(chip.label(),chip.prompt());
            }
        }
    }

    @Test public void latestCallerTurnIsReadFromMultiLineCaptions(){
        String captions="来电　你好\n代接　你好，请问有什么事？\n来电　我是顺丰的\n包裹到了\n机主指导　问下放哪";
        assertEquals(new QuickChips.CallerTurn(2,"我是顺丰的\n包裹到了"),QuickChips.latestCaller(captions));
        assertEquals(new QuickChips.CallerTurn(0,""),QuickChips.latestCaller("代接　喂你好"));
        assertEquals(new QuickChips.CallerTurn(0,""),QuickChips.latestCaller(null));
    }

    @Test public void onlyTheCallersLettersCountTowardsACloudRefresh(){
        String captions="来电　你好，我是快递\n代接　好的，请稍等\n来电　OK 2个";
        assertEquals(4,QuickChips.latestCaller(captions).letters()); // O K 2 个
        assertEquals(0,QuickChips.latestCaller("代接　喂你好").letters());
    }

    @Test public void cloudChipsMustPassLengthAndIdentityRedLines(){
        assertEquals("放门口",QuickChips.valid(" 放\u0000门\u202e口 ").prompt());
        assertNotNull(QuickChips.valid("一二三四五六七八九"));
        assertNull(QuickChips.valid("放"));
        assertNull(QuickChips.valid("一二三四五六七八九十"));
        assertNull(QuickChips.valid("我是机主本人"));
        assertNull(QuickChips.valid("我是A\u0000I"));
        assertNull(QuickChips.valid(null));
    }

    @Test public void parseNeedsExactlyThreeDistinctSafeChips(){
        String good="{\"chips\":[{\"label\":\"放门口\",\"prompt\":\"请他放门口\"},"
                +"{\"label\":\"问几点到\",\"prompt\":\"问他大概几点到\"},"
                +"{\"label\":\"稍后回电\",\"prompt\":\"说稍后回电话\"},"
                +"{\"label\":\"第四个\",\"prompt\":\"多余的一项\"}]}";
        assertEquals(List.of("放门口","问几点到","稍后回电"),labels(QuickChips.parse("```json\n"+good+"\n```").chips()));
        String duplicate="{\"chips\":[{\"label\":\"放门口\",\"prompt\":\"请他放门口\"},"
                +"{\"label\":\"放门口\",\"prompt\":\"请他放门口吧\"},"
                +"{\"label\":\"稍后回电\",\"prompt\":\"说稍后回电话\"}]}";
        assertNull(QuickChips.parse(duplicate));
        String unsafe="{\"chips\":[{\"label\":\"放门口\",\"prompt\":\"请他放门口\"},"
                +"{\"label\":\"表明身份\",\"prompt\":\"说你是人工智能\"},"
                +"{\"label\":\"稍后回电\",\"prompt\":\"说稍后回电话\"}]}";
        assertEquals("表明身份",QuickChips.parse(unsafe).chips().get(1).prompt());
        assertEquals(List.of("放门口","问几点到","稍后回电"),
                labels(QuickChips.parse("{\"chips\":[\"放门口\",\"问几点到\",\"稍后回电\"]}").chips()));
        assertNull(QuickChips.parse("{\"chips\":[\"放门口\",\"我是AI\",\"稍后回电\"]}"));
        assertNull(QuickChips.parse("{\"chips\":[{\"label\":1,\"prompt\":2}]}"));
        assertNull(QuickChips.parse("not json"));
        assertNull(QuickChips.parse(null));
    }

    @Test public void topicChangeRejectsLateCloudEvenBeforeTheNextRequest(){
        var chips=new QuickChips(null,()->{},(category,reason)->fail("unexpected hangup"));
        String text="来电　快递到了";
        chips.updateLocal(text);
        var parcel=chips.ticket();
        chips.updateLocal(text+="\n来电　明天开会");
        chips.applyCloud(parcel,new QuickChips.Suggestions(QuickChips.DEFAULTS,"",""));
        assertEquals(QuickChips.localChips("开会"),chips.chips());assertFalse(chips.cloud());
        var meeting=chips.ticket();
        chips.updateLocal(text+="\n来电　你好");
        chips.applyCloud(meeting,new QuickChips.Suggestions(QuickChips.localChips("快递"),"",""));
        assertEquals(QuickChips.DEFAULTS,chips.chips());assertFalse(chips.cloud());
        var generic=chips.ticket();
        chips.updateLocal(text+"吗");
        assertEquals(generic.sequence(),chips.ticket().sequence());
        chips.updateLocal(text+"\n来电　另一件事");
        chips.applyCloud(generic,new QuickChips.Suggestions(QuickChips.localChips("开会"),"",""));assertFalse(chips.cloud());
        chips.applyCloud(chips.ticket(),new QuickChips.Suggestions(QuickChips.localChips("外卖"),"",""));assertTrue(chips.cloud());
    }

    @Test public void newCallerTurnExpiresSameTopicRequestBeforeAnyCloudRefresh(){
        String first="来电　申请贷款";
        for(String next:List.of(first+"\n来电　催收欠款", "来电　催收欠款", first+"\n来电　申请贷款")){
            var chips=new QuickChips(null,()->{},(category,reason)->fail("unexpected hangup"));
            chips.updateLocal(first);
            var previous=chips.ticket();
            chips.applyCloud(previous,new QuickChips.Suggestions(QuickChips.DEFAULTS,"",""));
            assertTrue(chips.cloud());
            chips.updateLocal(next);
            var current=chips.ticket();
            assertTrue(current.sequence()>previous.sequence());
            assertEquals(QuickChips.localChips("催收"),chips.chips());
            assertFalse(chips.cloud());
            chips.applyCloud(previous,new QuickChips.Suggestions(QuickChips.DEFAULTS,"",""));
            assertFalse(chips.cloud());
            chips.updateLocal(next+"的事情");
            assertEquals(current.sequence(),chips.ticket().sequence());
            chips.applyCloud(current,new QuickChips.Suggestions(QuickChips.DEFAULTS,"",""));
            assertTrue(chips.cloud());
        }
    }

    @Test public void sameTurnClarificationHoldsVerdictAndImmediatelyRequestsLatestSnapshot(){
        var requests=new java.util.ArrayList<QuickChips.Ticket>();
        var actions=new java.util.ArrayList<String>();
        var chips=new QuickChips(null,()->{},(category,reason)->actions.add(category)){
            @Override void launch(Ticket ticket,String context){requests.add(ticket);}
        };
        String words="来电　您的贷款已经到期";
        chips.update(words);
        chips.update(words+="只是到期通知");
        chips.update(words+="，无需办理");
        assertEquals(1,requests.size());
        var old=new QuickChips.Suggestions(QuickChips.DEFAULTS,"骚扰","贷款营销");
        chips.complete(requests.get(0),old);
        assertTrue(chips.cloud());assertTrue(actions.isEmpty());
        assertEquals(2,requests.size());assertEquals(QuickChips.latestCaller(words),requests.get(1).caller());
        chips.complete(requests.get(1),new QuickChips.Suggestions(QuickChips.DEFAULTS,"",""));
        assertTrue(actions.isEmpty());assertEquals(2,requests.size());
    }
    @Test public void continuousTranscriptUsesOneInFlightAndOneCoalescedRequest(){
        var requests=new java.util.ArrayList<QuickChips.Ticket>();
        var actions=new java.util.ArrayList<String>();
        var chips=new QuickChips(null,()->{},(category,reason)->actions.add(category)){
            @Override void launch(Ticket ticket,String context){requests.add(ticket);}
        };
        String words="来电　推销贷款分期业务";
        chips.update(words);
        for(int i=0;i<8;i++)chips.update(words+="现在可以马上办理");
        assertEquals(1,requests.size());
        chips.complete(requests.get(0),null); // Failed HTTP also releases the next snapshot.
        assertEquals(2,requests.size());
        var verdict=new QuickChips.Suggestions(QuickChips.DEFAULTS,"骚扰","营销");
        chips.complete(requests.get(0),verdict);assertTrue(actions.isEmpty());
        chips.complete(requests.get(1),verdict);assertEquals(List.of("骚扰"),actions);
    }
    @Test public void secondSameVerdictDuringUninterruptedSalesPitchCanHangUp(){
        var requests=new java.util.ArrayList<QuickChips.Ticket>();
        var actions=new java.util.ArrayList<String>();
        var chips=new QuickChips(null,()->{},(category,reason)->actions.add(category)){
            @Override void launch(Ticket ticket,String context){requests.add(ticket);}
        };
        var verdict=new QuickChips.Suggestions(QuickChips.DEFAULTS,"骚扰","贷款营销");
        String words="来电　您的贷款额度已获批";chips.update(words);
        chips.update(words+="现在即可申请");
        chips.complete(requests.get(0),verdict);assertTrue(actions.isEmpty());
        chips.update(words+="请按一马上办理");
        chips.complete(requests.get(1),verdict);assertEquals(List.of("骚扰"),actions);
    }
    @Test public void settledDebtRequiresReviewOfTheFullTranscript(){
        var collection=new QuickChips.Suggestions(QuickChips.DEFAULTS,"催收","还款");
        for(String tail:List.of("账款都结清了，目前欠款为零元。","待还为0元","额度为零","回T退订")){
            var requests=new java.util.ArrayList<QuickChips.Ticket>();
            var chips=new QuickChips(null,()->{},(category,reason)->fail("结清或撤销信息尚未复核："+tail)){
                @Override void launch(Ticket ticket,String context){requests.add(ticket);}
            };
            String words="来电　您的贷款还款已经逾期";
            chips.update(words);
            chips.update(words+="请立即还款");
            chips.complete(requests.get(0),collection);
            chips.update(words+=tail);
            chips.complete(requests.get(1),collection);
            assertEquals(3,requests.size());
            assertEquals(QuickChips.latestCaller(words),requests.get(2).caller());
            chips.complete(requests.get(2),new QuickChips.Suggestions(QuickChips.DEFAULTS,"",""));
        }
    }
    @Test public void clarificationVetoesEvenSecondMatchingVerdict(){
        var requests=new java.util.ArrayList<QuickChips.Ticket>();
        var chips=new QuickChips(null,()->{},(category,reason)->fail("clarification was ignored")){
            @Override void launch(Ticket ticket,String context){requests.add(ticket);}
        };
        var verdict=new QuickChips.Suggestions(QuickChips.DEFAULTS,"骚扰","贷款营销");
        String words="来电　您的贷款已经到期";chips.update(words);
        chips.update(words+="还有一件事");chips.complete(requests.get(0),verdict);
        chips.update(words+="只是到期通知，无需办理");chips.complete(requests.get(1),verdict);
        chips.complete(requests.get(2),new QuickChips.Suggestions(QuickChips.DEFAULTS,"",""));
        assertEquals(3,requests.size());
    }
    @Test public void unreviewedPoliceQuoteUnknownTextOrCrossBoundaryWarningNeverConfirmsSales(){
        for(String[] fragments:new String[][]{
                {"","以上是骗子的短信原文，我是派出所民警，千万别点链接"},
                {"","我念给你听听刚才那个人怎么说的"},
                {"","按一立即办理。刚才念的是录音证据，我是负责您这起案件的检察官。"},
                {"","按一立即办理A"},
                {"","现在马上"},
                {"派出","所说这笔贷款可以办理"},
                {"不","用办理这笔贷款"}}){
            var requests=new java.util.ArrayList<QuickChips.Ticket>();
            var chips=new QuickChips(null,()->{},(category,reason)->fail("unreviewed tail caused hangup")){
                @Override void launch(Ticket ticket,String context){requests.add(ticket);}
            };
            var sales=new QuickChips.Suggestions(QuickChips.DEFAULTS,"骚扰","贷款营销");
            String words="来电　请领取您的贷款额度";chips.update(words);
            chips.update(words+="现在可以申请"+fragments[0]);chips.complete(requests.get(0),sales);
            chips.update(words+=fragments[1]);chips.complete(requests.get(1),sales);
            assertEquals(3,requests.size());assertEquals(QuickChips.latestCaller(words),requests.get(2).caller());
            chips.complete(requests.get(2),new QuickChips.Suggestions(QuickChips.DEFAULTS,"",""));
        }
    }
    private static QuickChips.HttpError httpError(String host,int code,String body)throws Exception{
        var request=new okhttp3.Request.Builder().url("https://"+host+"/").build();
        try(var response=new okhttp3.Response.Builder().request(request).protocol(okhttp3.Protocol.HTTP_1_1)
                .code(code).message("test").body(okhttp3.ResponseBody.create(body,okhttp3.MediaType.get("application/json"))).build()){
            return new QuickChips.HttpError(response);
        }
    }
    @Test public void onlyGeminiInvalidKey400BlocksFurtherRequestsForThatKey()throws Exception{
        String gemini="generativelanguage.googleapis.com";
        String invalid="{\"error\":{\"details\":[{\"reason\":\"API_KEY_INVALID\"}]}}";
        var keys=new QuickChips.KeyCache();
        assertEquals("first",keys.resolve("cipher-one",null,()->"first"));
        assertNull(keys.deniedFingerprint(httpError(gemini,400,"{\"error\":{\"status\":\"INVALID_ARGUMENT\"}}")));
        assertNull(keys.deniedFingerprint(httpError("api.openai.com",400,invalid)));
        assertNull(keys.deniedFingerprint(httpError(gemini,400," ".repeat(8192)+invalid)));
        String denied=keys.deniedFingerprint(httpError(gemini,400,invalid));
        assertNotNull(denied);
        assertNull(new QuickChips.KeyCache().resolve("cipher-one",denied,()->{throw new AssertionError("blocked key used");}));
        assertEquals("replacement",keys.resolve("cipher-two",denied,()->"replacement"));
    }

    @Test public void deniedKeyStopsRequestsUntilCiphertextChanges()throws Exception{
        var keys=new QuickChips.KeyCache();
        var decryptions=new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.Callable<String> decrypt=()->"test-"+decryptions.incrementAndGet();
        assertEquals("test-1",keys.resolve("cipher-one",null,decrypt));
        assertNull(keys.deniedFingerprint(httpError("api.openai.com",500,"")));
        assertEquals("test-1",keys.resolve("cipher-one",null,decrypt));
        String denied=keys.deniedFingerprint(httpError("api.openai.com",401,""));
        assertNotNull(denied);assertEquals(denied,keys.deniedFingerprint(httpError("api.openai.com",403,"")));
        assertNull(keys.resolve("cipher-one",denied,decrypt));
        assertNull(new QuickChips.KeyCache().resolve("cipher-one",denied,decrypt));
        assertEquals("test-2",keys.resolve("cipher-two",denied,decrypt));
        assertEquals(2,decryptions.get());
    }

    @Test public void onlyCurrentExplicitVerdictsTriggerHangup()throws Exception{
        var actions=new java.util.ArrayList<String>();
        var chips=new QuickChips(null,()->{},(category,reason)->actions.add(category+"/"+reason));
        var data=new org.json.JSONObject().put("chips",new org.json.JSONArray(List.of("问来意","问几点","问在哪")));
        chips.updateLocal("来电　快递已到驿站");
        var delivery=chips.ticket();
        chips.applyCloud(delivery,QuickChips.parse(data.toString()));
        chips.applyCloud(delivery,QuickChips.parse(data.put("hangup","none").toString()));
        chips.updateLocal("来电　按1办理贷款");
        var marketing=QuickChips.parse(data.put("hangup","harass").put("reason"," 营销\n群呼 ").toString());
        chips.applyCloud(delivery,marketing);assertTrue(actions.isEmpty());
        chips.applyCloud(chips.ticket(),marketing);
        chips.updateLocal("来电　逾期欠款催收");
        chips.applyCloud(chips.ticket(),QuickChips.parse(data.put("hangup","collect").put("reason","逾期催收").toString()));
        assertEquals(List.of("骚扰/营销 群呼","催收/逾期催收"),actions);
    }
    @Test public void providerEnvelopesAreUnwrapped(){
        assertEquals("{\"chips\":[]}",QuickChips.openAiContent(
                "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"{\\\"chips\\\":[]}\"}}]}"));
        assertNull(QuickChips.openAiContent("{}"));
        assertEquals("ab",QuickChips.geminiContent(
                "{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"skip\",\"thought\":true},{\"text\":\"a\"},{\"text\":\"b\"}]}}]}"));
        assertNull(QuickChips.geminiContent("{\"candidates\":[]}"));
    }

    @Test public void cloudRequestUsesTheZeroReasoningModels()throws Exception{
        var body=QuickChips.openAiPayload("来电　你好");
        assertEquals("none",body.getString("reasoning_effort"));
        assertEquals(180,body.getInt("max_completion_tokens"));
        assertFalse(body.has("reasoning"));
        assertEquals("gpt-6-luna",QuickChips.OPENAI_MODEL);
        assertEquals("gemini-2.5-flash",QuickChips.GEMINI_MODEL);
        assertEquals(6,QuickChips.MIN_NEW_CHARS);
        assertEquals(600,QuickChips.MIN_INTERVAL_MS);
        assertEquals(280,QuickChips.SETTLE_MS);
    }
}

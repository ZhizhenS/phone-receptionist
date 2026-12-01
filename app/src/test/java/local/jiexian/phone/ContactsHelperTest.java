package local.jiexian.phone;

import org.junit.Test;
import java.util.List;
import static org.junit.Assert.*;

public class ContactsHelperTest {
    @Test public void mainlandLandlineWithUnqualifiedContactSubscriberStaysManual(){
        for(String incoming:List.of("+861023456789","01023456789")){
            var query=new ContactsHelper.NumberQuery(incoming,"cn");
            assertTrue(query.aliases.contains("23456789"));
            for(String normalized:java.util.Arrays.asList(null,"","23456789","+8623456789")){
                assertEquals(ContactsHelper.Match.UNAVAILABLE,query.row("2345-6789",normalized));
            }
            assertEquals(ContactsHelper.Match.CONTACT,query.row("23456789","+861023456789"));
            assertEquals(ContactsHelper.Match.STRANGER,query.row("23456789","+862123456789"));
            assertEquals(ContactsHelper.Match.STRANGER,query.row("23456789","+85223456789"));
            assertEquals(ContactsHelper.Match.STRANGER,query.row("3456789",null));
        }
        var seven=new ContactsHelper.NumberQuery("07552345678","cn");
        assertEquals(ContactsHelper.Match.UNAVAILABLE,seven.row("2345678",null));
        assertEquals(ContactsHelper.Match.STRANGER,seven.row("2345679",null));
    }
    @Test public void domesticAndInternationalMobileUseEquivalentCandidates(){
        var local=ContactsHelper.candidates("138 0013-8000");
        assertEquals(List.of("13800138000","+8613800138000","008613800138000","8613800138000","1795113800138000","1259313800138000","1790913800138000"),local);
        assertTrue(local.containsAll(ContactsHelper.candidates("+86 138-0013-8000")));
        assertEquals(ContactsHelper.candidates("+8613800138000"),ContactsHelper.candidates("0086 138 0013 8000"));
    }
    @Test public void hongKongAliasesMatchInBothDirectionsWithoutDuplicates(){
        var expected=java.util.Set.of("91234567","+85291234567","0085291234567","85291234567");
        for(String raw:expected){
            var result=ContactsHelper.candidates(raw,"HK");
            assertEquals(expected,java.util.Set.copyOf(result));assertEquals(expected.size(),result.size());
        }
        assertTrue(ContactsHelper.candidates("（＋８５２） 2345-6789").contains("23456789"));
        assertEquals(List.of("85212345678"),ContactsHelper.candidates("85212345678"));
        assertEquals(List.of("8612345678901"),ContactsHelper.candidates("8612345678901"));
    }
    @Test public void localLandlinesRespectRegionAndExplicitCountries(){
        for(String region:List.of("cn","")){
            assertEquals(List.of("23456789"),ContactsHelper.candidates("23456789",region));
            for(String explicit:List.of("+85223456789","0085223456789","85223456789"))
                assertTrue(ContactsHelper.candidates(explicit,region).contains("23456789"));
        }
        for(String foreign:List.of("006512345678","+6512345678"))
            assertEquals(List.of("+6512345678","006512345678"),ContactsHelper.candidates(foreign,"cn"));
        for(String number:List.of("861012345678","+861012345678","00861012345678","01012345678"))
            assertTrue(ContactsHelper.candidates(number).containsAll(List.of("01012345678","+861012345678","861012345678")));
    }
    @Test public void mainlandLocalMatchesAreaCodeButHongKongTailIsAmbiguous(){
        var query=new ContactsHelper.NumberQuery("23456789","cn");
        assertEquals(ContactsHelper.Match.CONTACT,query.row("010-23456789","+861023456789"));
        assertEquals(ContactsHelper.Match.CONTACT,query.row("0755-23456789",null));
        assertEquals(ContactsHelper.Match.CONTACT,query.row("2345-6789",null));
        assertEquals(ContactsHelper.Match.UNAVAILABLE,query.row("2345-6789","+85223456789"));
        assertEquals(ContactsHelper.Match.UNAVAILABLE,query.row("+85223456789",null));
        assertEquals(ContactsHelper.Match.STRANGER,query.row("010-93456789","+861093456789"));
    }
    @Test public void explicitCountryRequiresFullMatchRegardlessOfQueriedAlias(){
        for(String phone:List.of("+85223456789","0085223456789","85223456789")){
            var query=new ContactsHelper.NumberQuery(phone,"cn");
            assertEquals(ContactsHelper.Match.CONTACT,query.row("2345-6789",null));
            assertEquals(ContactsHelper.Match.CONTACT,query.row("0085223456789","+85223456789"));
            assertEquals(ContactsHelper.Match.STRANGER,query.row("010-23456789",null));
            assertEquals(ContactsHelper.Match.STRANGER,query.row("23456789","+861023456789"));
            assertEquals(ContactsHelper.Match.STRANGER,query.row("+85293456789",null));
        }
        assertEquals(ContactsHelper.Match.STRANGER,new ContactsHelper.NumberQuery("+6512345678","").
                row("+861012345678",null));
    }
    @Test public void unresolvedLocalSuffixCannotAuthorizeAutomaticPickup(){
        var hk=new ContactsHelper.NumberQuery("23456789","hk");
        var unknown=new ContactsHelper.NumberQuery("23456789","");
        assertEquals(ContactsHelper.Match.CONTACT,hk.row("+852 2345-6789",null));
        assertEquals(ContactsHelper.Match.CONTACT,hk.row("2345-6789",null));
        assertEquals(ContactsHelper.Match.CONTACT,unknown.row("2345-6789",null));
        assertEquals(ContactsHelper.Match.UNAVAILABLE,hk.row("010-23456789","+861023456789"));
        for(String stored:List.of("+85223456789","010-23456789","+6523456789")){
            var match=unknown.row(stored,null);
            assertEquals(ContactsHelper.Match.UNAVAILABLE,match);
            assertFalse(ContactsHelper.automatic(match,true));
        }
    }
    @Test public void sameCallerOnDifferentPhoneAccountsRequiresNewLookup(){
        var first=new android.telecom.PhoneAccountHandle(null,"mainland");
        var second=new android.telecom.PhoneAccountHandle(null,"hongkong");
        var lookup=new ContactsHelper.Lookup(new ContactsHelper.Identity("23456789",1,"tel",first));
        lookup.result=ContactsHelper.Match.STRANGER;
        assertTrue(lookup.permits(lookup.identity,true,true));
        var other=new ContactsHelper.Identity("23456789",1,"tel",second);
        assertFalse(lookup.current(lookup,other));assertFalse(lookup.permits(other,true,true));
    }
    @Test public void regionReadsOnlyTheIncomingSubscriptionIncludingSimFallback(){
        var cn=new android.telecom.PhoneAccountHandle(null,"cn");
        var hk=new android.telecom.PhoneAccountHandle(null,"hk");
        var mainlandLine=new android.telephony.TestPhoneLine(){
            public String getNetworkCountryIso(){return "CN";}
        };
        var hkLine=new android.telephony.TestPhoneLine(){
            public String getNetworkCountryIso(){return "ZZ";}
            public String getSimCountryIso(){return "HK";}
        };
        var service=new android.telephony.TestPhoneLine(){
            public android.telephony.TelephonyManager createForPhoneAccountHandle(android.telecom.PhoneAccountHandle account){
                return account==cn?mainlandLine:account==hk?hkLine:null;
            }
        };
        assertEquals("cn",ContactsHelper.lineRegion(service,cn));
        assertEquals("hk",ContactsHelper.lineRegion(service,hk));
        assertEquals("",ContactsHelper.lineRegion(service,new android.telecom.PhoneAccountHandle(null,"unmapped")));
        assertEquals("",ContactsHelper.lineRegion(service,null));
    }
    @Test public void sipIdentityCannotEnterPhoneLookupOrAutomaticPickup(){
        var sip=new ContactsHelper.Identity("23456789",1,"sip");
        assertEquals(ContactsHelper.Match.UNAVAILABLE,ContactsHelper.lookup(null,sip));
        var lookup=new ContactsHelper.Lookup(new ContactsHelper.Identity("23456789",1,"tel"));
        lookup.result=ContactsHelper.Match.STRANGER;
        assertFalse(lookup.permits(sip,true,true));
    }
    @Test public void ipPrefixesOnlyStripForCompleteMainlandNumbers(){
        for(String prefix:List.of("17951","12593","17909")){
            assertTrue(ContactsHelper.candidates(prefix+"13800138000").contains("+8613800138000"));
            assertTrue(ContactsHelper.candidates(prefix+"01012345678").contains("01012345678"));
            assertTrue(ContactsHelper.candidates("01012345678").contains(prefix+"01012345678"));
            assertEquals(List.of(prefix+"1"),ContactsHelper.candidates(prefix+"1"));
        }
    }
    @Test public void restrictedPresentationOrMissingNumberIsExplainedToEngine(){
        for(int hidden:List.of(2,3,4)){
            var id=new ContactsHelper.Identity("123",hidden);
            assertTrue(id.hidden());assertEquals("陌生来电（对方未显示号码）",id.callerContext(ContactsHelper.Match.STRANGER));
        }
        assertTrue(new ContactsHelper.Identity(" ",1).hidden());
        var id=new ContactsHelper.Identity("91234567",1);
        assertEquals("陌生来电",id.callerContext(ContactsHelper.Match.STRANGER));
        assertEquals("通讯录熟人",id.callerContext(ContactsHelper.Match.CONTACT));
    }
    @Test public void preservesForeignNumbersAndHandlesWithheldIds(){
        assertEquals(List.of("+85212345678"),ContactsHelper.candidates("+852 1234-5678"));
        assertTrue(ContactsHelper.candidates(null).isEmpty());
        assertTrue(ContactsHelper.candidates("  ").isEmpty());
    }
    @Test public void onlyStrangerWithPermissionCanBeAutoAnswered(){
        for(var result:ContactsHelper.Match.values()){
            assertFalse(ContactsHelper.automatic(result,false));
            assertEquals(result==ContactsHelper.Match.STRANGER,ContactsHelper.automatic(result,true));
        }
    }
    @Test public void greetingsAcceptNeutralSpeechAndRejectNamedIdentityClaims(){
        assertTrue(Config.validGreeting(Config.DEFAULT_GREETING));
        assertTrue(Config.validGreeting("您好，您也可以发 email。"));
        for(String text:List.of("  ","我是机主本人","AI","Ａ．Ｉ","我是AI","机主就是我","机主本人","我是机主","我是 AI 助理","机器人接听","这里是合成语音"))
            assertFalse(Config.validGreeting(text));
    }
    @Test public void toolCategoriesAreExactlyTheNewFive(){
        assertEquals(List.of("配送","骚扰","催收","熟人","其他"),SocketVoiceEngine.CATEGORIES);
    }
}

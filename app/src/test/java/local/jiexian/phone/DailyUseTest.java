package local.jiexian.phone;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import static org.junit.Assert.*;

public class DailyUseTest {
    @Test public void recordingBecomesPlayableOnlyAfterDataSizeIsPatched()throws Exception{
        var path=java.nio.file.Files.createTempFile("phone-recording",".wav");
        try(var file=new java.io.RandomAccessFile(path.toFile(),"rw")){
            file.setLength(48);
            assertFalse(RecordActivity.finalizedAudio(path.toFile()));
            file.seek(40);file.write(new byte[]{4,0,0,0});
            assertTrue(RecordActivity.finalizedAudio(path.toFile()));
        }finally{java.nio.file.Files.delete(path);}
    }
    private static String resource(String name)throws Exception{
        try(InputStream in=DailyUseTest.class.getResourceAsStream("/"+name)){
            assertNotNull(name,in);return new String(in.readAllBytes(),StandardCharsets.UTF_8);
        }
    }
    @Test public void originalReleaseRulesMigrateButOwnerEditsSurvive()throws Exception{
        String old=resource("rules-0.1.0.txt"),current=resource("rules.txt").trim();
        assertNotEquals(old.trim(),current);
        assertEquals(current,Config.migratedRules(old,()->current));
        assertEquals(current,Config.migratedRules(old.trim().replace("\r\n","\n").replace("\n","\r\n"),()->current));
        String custom=old+"\n请再问配送时间。";
        assertEquals(custom,Config.migratedRules(custom,()->current));
        String last=resource("rules-0.8.1.txt");
        assertNotEquals(last.trim(),current);
        assertEquals(current,Config.migratedRules(last,()->current));
        assertEquals(last+"自己接",Config.migratedRules(last+"自己接",()->current));
        String previous=resource("rules-0.3.3.txt");
        assertEquals(current,Config.migratedRules(previous,()->current));
        assertEquals(previous+"就放前台",Config.migratedRules(previous+"就放前台",()->current));
    }
    @Test public void lateAudioBindingClaimsEligibleCallExactlyOnce(){
        var lookup=new ContactsHelper.Lookup(new ContactsHelper.Identity("13800138000",1));
        assertFalse(lookup.claimAutomatic(false,true,true,true));
        assertFalse(lookup.claimAutomatic(true,false,true,true));
        assertFalse(lookup.claimAutomatic(true,true,false,true));
        lookup.result=ContactsHelper.Match.STRANGER;
        assertFalse(lookup.claimAutomatic(true,true,true,lookup.permits(lookup.identity,true,false)));
        assertFalse(lookup.claimAutomatic(true,true,true,lookup.permits(lookup.identity,false,true)));
        assertTrue(lookup.claimAutomatic(true,true,true,lookup.permits(lookup.identity,true,true)));
        assertFalse(lookup.claimAutomatic(true,true,true,true));
    }
    @Test public void formalInformativeCallsNotifyAndSpamTestsAndUnansweredCallsStayQuiet(){
        for(String silent:List.of("骚扰","催收"))assertFalse(ResultNotice.eligible(true,false,silent));
        for(String category:List.of("配送","熟人","其他","")){
            assertTrue(ResultNotice.eligible(true,false,category));
            assertFalse(ResultNotice.eligible(false,false,category));
            assertFalse(ResultNotice.eligible(true,true,category));
        }
        assertTrue(ResultNotice.notificationId("record")>PhoneService.ERROR_NOTICE);
    }
    @Test public void callbackIsStructuredAndShownOnceAlongsideNumber(){
        var row=new Records.Recent("id",1,"熟人","请明早联系","结束","91234567",true);
        assertEquals("需回电·熟人",row.label());assertEquals("91234567",row.displayNumber());
        assertEquals("请明早联系",Records.cleanNote("请明早联系\n需要机主回电：是\n需要机主回电：是"));
        var empty=new Records.Recent("id",1,"","","通话结束","",false);
        assertEquals("来电代接",empty.label());assertEquals("通话结束",empty.summary());assertEquals("未知号码",empty.displayNumber());
    }
    @Test public void expiredLimitFiresOnceAndReleasedLimitCannotAffectNextCall(){
        AtomicInteger stops=new AtomicInteger();
        var previous=new PhoneService.TalkLimit(stops::incrementAndGet);
        previous.cancel();previous.run();assertEquals(0,stops.get());
        var active=new PhoneService.TalkLimit(stops::incrementAndGet);
        assertEquals(180_000,PhoneService.MAX_TALK_MS);
        active.run();active.run();assertEquals(1,stops.get());
    }
}

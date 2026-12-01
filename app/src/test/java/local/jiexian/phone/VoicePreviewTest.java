package local.jiexian.phone;

import org.junit.Test;
import static org.junit.Assert.*;
import static local.jiexian.phone.SocketVoiceEngine.obj;

public class VoicePreviewTest {
    @Test public void sampleUsesEditedGreetingOrDefaultAndHonorsIdentityRule(){
        assertTrue(VoicePreview.sample(" ").startsWith(Config.DEFAULT_GREETING));
        assertEquals("您好。 他现在不方便接电话，有什么事您可以跟我说，我帮您转达。",VoicePreview.sample(" 您好。 "));
        assertNull(VoicePreview.sample("我是机主本人"));
    }
    private OpenAiRealtimeEngine preview(VoiceEngine.Events listener)throws Exception{
        var sent=new java.util.ArrayList<org.json.JSONObject>();
        var engine=new OpenAiRealtimeEngine(null,listener,"",new VoiceEngine.Selection(Config.OPENAI,"temporary","ash")){
            @Override boolean send(org.json.JSONObject event){sent.add(event);return true;}
        };
        engine.handle(obj("type","session.updated"));engine.speak("试听");
        var meta=sent.get(1).getJSONObject("response").getJSONObject("metadata");
        engine.handle(obj("type","response.created","response",obj("id","preview","metadata",meta)));
        return engine;
    }
    @Test public void previewEndsOnProviderAudioBoundaryAndCannotDispatchCallTools()throws Exception{
        int[] ends={0};
        VoiceEngine.Events listener=new VoiceEngine.Events(){
            public boolean preview(){return true;}
            public void ready(){}
            public void failed(String message){fail(message);}
            public void audioDone(){ends[0]++;}
            public boolean tool(String id,String group,String note,boolean finish,Boolean callback){throw new AssertionError("preview tool");}
        };
        var ai=preview(listener);
        ai.handle(obj("type","response.output_audio.done","item_id","x"));
        assertEquals(0,ends[0]);
        ai.handle(obj("type","response.done","response",obj("id","preview","status","completed")));
        var gemini=new GeminiLiveEngine(null,listener,"",new VoiceEngine.Selection(Config.GEMINI,"temporary","Kore"));
        gemini.handle(obj("serverContent",obj("turnComplete",true)));
        assertEquals(2,ends[0]);
        assertFalse(gemini.dispatch("x","finish_call",obj("category","其他","note","试听")));
    }
    @Test public void openAiUnsuccessfulTerminalStatusesDiscardPartialPreview()throws Exception{
        for(String status:new String[]{"cancelled","incomplete","failed"}){
            var errors=new java.util.ArrayList<String>();
            var engine=preview(new VoiceEngine.Events(){
                public boolean preview(){return true;}
                public void ready(){}
                public void failed(String why){errors.add(why);}
                public void audioDone(){fail("partial audio reported completed");}
            });
            engine.handle(obj("type","response.output_audio.done"));
            engine.handle(obj("type","response.done","response",obj("id","preview","status",status)));
            assertTrue(engine.closed);assertEquals(1,errors.size());assertTrue(errors.get(0).contains(status));
        }
    }
    @Test public void formSelectionBuildsPreviewWithoutPreferences(){
        var choice=new VoiceEngine.Selection(Config.OPENAI,"unsaved-model","cedar");
        var selected=(OpenAiRealtimeEngine)VoiceEngine.create(null,null,"试听",choice);
        assertEquals("unsaved-model",selected.request("test").url().queryParameter("model"));
        assertEquals("cedar",selected.selected.voice());
        assertTrue(VoiceEngine.create(null,null,"试听",new VoiceEngine.Selection(Config.GEMINI,"unsaved","Kore")) instanceof GeminiLiveEngine);
    }
    @Test public void bufferIncludesSubmittedButUnplayedPcm(){
        assertTrue(VoicePreview.fits(958080,1920));
        assertFalse(VoicePreview.fits(958082,1920));
        assertFalse(VoicePreview.fits(0,960002));
    }
}

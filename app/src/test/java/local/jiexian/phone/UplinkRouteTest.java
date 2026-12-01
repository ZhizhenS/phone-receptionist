package local.jiexian.phone;

import android.media.AudioDeviceInfo;
import org.junit.Test;
import static org.junit.Assert.*;

public class UplinkRouteTest {
    @Test public void allowOnlySilenceWhileWaitingForTelephony(){
        var route=new AudioUserService.UplinkRoute();
        assertFalse(route.canWrite(-1,1000));assertFalse(route.canWrite(-1,1399));
        assertTrue(route.canWrite(AudioDeviceInfo.TYPE_TELEPHONY,1399));
        assertThrows(IllegalStateException.class,()->route.canWrite(-1,1400));
    }
    @Test public void timeoutAndSpeakerDriftStopUplink(){
        var route=new AudioUserService.UplinkRoute();
        assertFalse(route.canWrite(-1,800));
        assertThrows(IllegalStateException.class,()->route.canWrite(-1,1200));
        var active=new AudioUserService.UplinkRoute();
        assertTrue(active.canWrite(AudioDeviceInfo.TYPE_TELEPHONY,0));
        assertThrows(IllegalStateException.class,()->active.canWrite(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,1));
    }
}

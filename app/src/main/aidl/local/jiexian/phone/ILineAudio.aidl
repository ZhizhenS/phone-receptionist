package local.jiexian.phone;
import android.os.ParcelFileDescriptor;
interface ILineAudio {
    String grantCallAccess() = 0;
    String capability() = 1;
    ParcelFileDescriptor start(String callId, in @nullable ParcelFileDescriptor recording) = 2;
    void play(String callId, in byte[] pcm) = 3;
    int pendingMs(String callId) = 4;
    void clear(String callId) = 5;
    void stop(String callId) = 6;
    boolean endCall() = 7;
    String setupSystemPermissions() = 8;
    String deviceDiagnostics() = 9;
    String installSelfUpdate(in ParcelFileDescriptor apkFd, long apkSize) = 10;
    void setDialerBannerSweep(boolean arm) = 11;
    void destroy() = 16777114;
}

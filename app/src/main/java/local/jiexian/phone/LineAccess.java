package local.jiexian.phone;

import android.app.AppOpsManager;
import android.content.*;
import android.content.pm.PackageManager;
import android.os.*;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import rikka.shizuku.Shizuku;

final class LineAccess {
    interface Listener { void changed(); }
    static final Handler main=new Handler(Looper.getMainLooper());
    private static final ArrayList<Listener> listeners=new ArrayList<>();
    static volatile ILineAudio line;
    static String status="正在检查 Shizuku";
    private static boolean initialized;
    private static ServiceConnection connection;
    private static IBinder server;
    private static Shizuku.UserServiceArgs args;
    private static IBinder.DeathRecipient death;
    private static final BindingState state=new BindingState();
    private static final int MAX_ATTACH_RETRIES=5;
    private static final long ATTACH_RETRY_DELAY_MS=250L;
    private static final long PENDING_SWEEP_TTL_MS=5000L;
    private static final Object RETRY_LOCK=new Object();
    static final RetryBookkeeping retryState=new RetryBookkeeping();
    private static boolean pendingBannerSweep;
    private static long pendingBannerSweepUntilMs;
    private static final java.util.concurrent.ExecutorService ipcWorker=
            java.util.concurrent.Executors.newSingleThreadExecutor(r->{
                Thread t=new Thread(r,"line-ipc");
                t.setDaemon(true);
                return t;
            });
    private static final Runnable attachRetryTask=()->{
        RetryBookkeeping.TimerAction action;
        synchronized(RETRY_LOCK){
            action=retryState.onTimerFired(connection!=null,safePingBinder(),MAX_ATTACH_RETRIES);
        }
        switch(action){
            case NOOP -> {}
            case TIMEOUT -> lost("Shizuku 握手超时，请重试");
            case RESUME_PERMISSION_REQUEST -> resumeOrRequestOnMain();
            case RETRY_CONNECT -> connect();
        }
    };
    static final class BindingState {
        long generation;
        private IBinder binder;
        long advance(IBinder current){binder=current;return ++generation;}
        boolean current(long ticket,IBinder expected){return generation==ticket && binder==expected;}
    }
    static boolean safePingBinder(){
        try{return Shizuku.pingBinder();}
        catch(RuntimeException e){return false;}
    }
    private static IBinder safeGetBinder(){
        try{return Shizuku.getBinder();}
        catch(RuntimeException e){return null;}
    }
    enum GrantStatus { GRANTED, DENIED, BINDER_DEAD, NOT_ATTACHED }

    static GrantStatus evaluateGrantStatus(java.util.function.BooleanSupplier ping,
                                           java.util.function.IntSupplier checkPermission){
        boolean alive;
        try{alive=ping.getAsBoolean();}
        catch(RuntimeException e){return GrantStatus.BINDER_DEAD;}
        if(!alive)return GrantStatus.BINDER_DEAD;
        try{
            return checkPermission.getAsInt()==PackageManager.PERMISSION_GRANTED
                    ?GrantStatus.GRANTED:GrantStatus.DENIED;
        }catch(RuntimeException e){
            return GrantStatus.NOT_ATTACHED;
        }
    }
    static boolean evaluateGranted(java.util.function.BooleanSupplier ping,
                                   java.util.function.IntSupplier checkPermission,
                                   Runnable onTransientError){
        GrantStatus st=evaluateGrantStatus(ping,checkPermission);
        if(st==GrantStatus.NOT_ATTACHED && onTransientError!=null)onTransientError.run();
        return st==GrantStatus.GRANTED;
    }
    static final class RetryBookkeeping {
        enum TimerAction { NOOP, TIMEOUT, RESUME_PERMISSION_REQUEST, RETRY_CONNECT }
        int retries;
        boolean attachPending;
        boolean retryScheduled;
        boolean pendingPermissionRequest;
        boolean exhausted;

        void onManualRequest() {
            retries = 0;
            exhausted = false;
            pendingPermissionRequest = true;
        }

        boolean onTransientAttachError(boolean alreadyConnected, int maxRetries) {
            if (alreadyConnected) {
                resetAll();
                return false;
            }
            if (exhausted || retries >= maxRetries) {
                exhausted = true;
                retries = 0;
                attachPending = false;
                retryScheduled = false;
                pendingPermissionRequest = false;
                return false;
            }
            attachPending = true;
            if (retryScheduled) return false;
            retryScheduled = true;
            return true;
        }

        TimerAction onTimerFired(boolean alreadyConnected, boolean binderAlive, int maxRetries) {
            retryScheduled = false;
            if (alreadyConnected || !binderAlive) {
                resetAll();
                return TimerAction.NOOP;
            }
            retries++;
            if (retries > maxRetries) {
                resetAll();
                exhausted = true;
                return TimerAction.TIMEOUT;
            }
            return pendingPermissionRequest ? TimerAction.RESUME_PERMISSION_REQUEST : TimerAction.RETRY_CONNECT;
        }

        boolean consumeBinderReceivedPermissionIntent() {
            boolean want = pendingPermissionRequest;
            retries = 0;
            exhausted = false;
            attachPending = false;
            retryScheduled = false;
            return want;
        }

        void onAttached(boolean clearPermissionIntent) {
            retries = 0;
            exhausted = false;
            attachPending = false;
            retryScheduled = false;
            if (clearPermissionIntent) pendingPermissionRequest = false;
        }

        void resetAll() {
            retries = 0;
            exhausted = false;
            attachPending = false;
            retryScheduled = false;
            pendingPermissionRequest = false;
        }
    }
    private static boolean scheduleAttachRetry(){
        boolean postTimer;
        boolean stillPending;
        synchronized(RETRY_LOCK){
            postTimer=retryState.onTransientAttachError(connection!=null,MAX_ATTACH_RETRIES);
            stillPending=retryState.attachPending;
        }
        if(postTimer){
            main.post(()->{
                main.removeCallbacks(attachRetryTask);
                main.postDelayed(attachRetryTask,ATTACH_RETRY_DELAY_MS);
            });
        }
        return stillPending;
    }
    private static void clearAttachRetryState(boolean clearPermissionIntent){
        synchronized(RETRY_LOCK){
            if(clearPermissionIntent)retryState.resetAll();
            else retryState.onAttached(false);
        }
        main.removeCallbacks(attachRetryTask);
    }
    static boolean alive(){
        return currentBinder()!=null;
    }
    static ILineAudio currentBinder(){
        ILineAudio snapshot=line;
        try{return snapshot!=null && snapshot.asBinder().isBinderAlive() && safePingBinder()?snapshot:null;}
        catch(RuntimeException e){return null;}
    }
    private static Context app;
    static void watch(Listener listener){listeners.add(listener);}
    static void unwatch(Listener listener){listeners.remove(listener);}
    static void refresh(){for(Listener l:new ArrayList<>(listeners))l.changed();}
    private static GrantStatus queryLiveGrantStatus(){
        GrantStatus st=evaluateGrantStatus(LineAccess::safePingBinder,Shizuku::checkSelfPermission);
        switch(st){
            case GRANTED -> {
                synchronized(RETRY_LOCK){retryState.resetAll();}
            }
            case DENIED -> {
                synchronized(RETRY_LOCK){retryState.onAttached(false);}
            }
            case BINDER_DEAD -> {
                synchronized(RETRY_LOCK){retryState.resetAll();}
            }
            case NOT_ATTACHED -> {
                android.util.Log.w("ReceptionistAudio","Shizuku client attachment still in progress");
                scheduleAttachRetry();
            }
        }
        return st;
    }
    static boolean granted() {
        return queryLiveGrantStatus()==GrantStatus.GRANTED;
    }
    @SuppressWarnings("deprecation") // The three-argument unsafeCheckOpNoThrow also supports Android 14. 
    static boolean telecomAllowed() {
        return app.getSystemService(AppOpsManager.class).unsafeCheckOpNoThrow("android:manage_ongoing_calls",
                android.os.Process.myUid(),app.getPackageName())==AppOpsManager.MODE_ALLOWED;
    }
    static void init(Context context) {
        if(initialized)return;
        initialized=true;app=context.getApplicationContext();
        Shizuku.addBinderReceivedListenerSticky(()->main.post(()->{
            boolean wantPerm;
            synchronized(RETRY_LOCK){
                wantPerm=retryState.consumeBinderReceivedPermissionIntent();
            }
            main.removeCallbacks(attachRetryTask);
            IBinder now=safeGetBinder();
            if(server!=null && now!=server)lost("Shizuku 已重新连接");
            server=now;
            if(wantPerm)resumeOrRequestOnMain();
            else connect();
        }));
        Shizuku.addBinderDeadListener(()->main.post(()->{
            clearAttachRetryState(true);
            if(!safePingBinder())lost("Shizuku 已停止，请重新启动");
        }));
        Shizuku.addRequestPermissionResultListener((request,grant)->main.post(()->{
            clearAttachRetryState(true);
            connect();
        }));
        if(safeGetBinder()==null)status="请先在 Shizuku 中启动无线调试服务";
    }
    private static void resumeOrRequestOnMain(){
        GrantStatus st=queryLiveGrantStatus();
        switch(st){
            case BINDER_DEAD -> {
                clearAttachRetryState(true);
                status="请先打开 Shizuku 并启动服务";
                refresh();
            }
            case GRANTED -> {
                clearAttachRetryState(true);
                connect();
            }
            case NOT_ATTACHED -> {
                boolean pending;
                synchronized(RETRY_LOCK){pending=retryState.attachPending;}
                status=pending?"正在等待 Shizuku 握手":"Shizuku 握手超时，请重试";
                refresh();
            }
            case DENIED -> {
                synchronized(RETRY_LOCK){retryState.pendingPermissionRequest=false;}
                try{Shizuku.requestPermission(61);}
                catch(RuntimeException e){
                    android.util.Log.w("ReceptionistAudio","requestPermission deferred until client attached",e);
                    boolean pending;
                    synchronized(RETRY_LOCK){
                        retryState.pendingPermissionRequest=true;
                        pending=retryState.onTransientAttachError(connection!=null,MAX_ATTACH_RETRIES) || retryState.attachPending;
                    }
                    if(pending){
                        main.removeCallbacks(attachRetryTask);
                        main.postDelayed(attachRetryTask,ATTACH_RETRY_DELAY_MS);
                    }
                    status=pending?"正在等待 Shizuku 握手":"Shizuku 握手超时，请重试";
                    refresh();
                }
            }
        }
    }
    static void request() {
        synchronized(RETRY_LOCK){retryState.onManualRequest();}
        resumeOrRequestOnMain();
    }
    private static void lost(String why){
        ServiceConnection old=connection;
        connection=null;line=null;
        unlinkDeath();state.advance(null);
        if(old!=null && server==safeGetBinder() && safePingBinder()){
            try{Shizuku.unbindUserService(args,old,false);}
            catch(RuntimeException e){android.util.Log.w("ReceptionistAudio","unbind failed",e);}
        }
        status=why;refresh();
    }
    private static void unlinkDeath(){
        if(death==null)return;
        try{state.binder.unlinkToDeath(death,0);}
        catch(java.util.NoSuchElementException ignored){}
        death=null;
    }
    static void connect() {
        if(connection!=null)return;
        GrantStatus st=queryLiveGrantStatus();
        if(st!=GrantStatus.GRANTED){
            boolean pending;
            synchronized(RETRY_LOCK){pending=retryState.attachPending;}
            String reason=st==GrantStatus.BINDER_DEAD?"请先启动 Shizuku"
                    :(st==GrantStatus.NOT_ATTACHED?(pending?"正在等待 Shizuku 握手":"Shizuku 握手超时，请重试"):"需要授权电话音频");
            lost(reason);
            return;
        }
        clearAttachRetryState(true);
        state.advance(null);
        connection=new ServiceConnection(){
            public void onServiceConnected(ComponentName name,IBinder binder){
                if(connection!=this)return;
                unlinkDeath();
                long ticket=state.advance(binder);
                line=null;
                if(binder==null || !binder.isBinderAlive()){lost("电话音频服务未启动");return;}
                refresh();
                ILineAudio helper=ILineAudio.Stub.asInterface(binder);
                death=()->main.post(()->{
                    if(state.current(ticket,binder))lost("电话音频服务已断开");
                });
                try{binder.linkToDeath(death,0);}catch(RemoteException dead){death=null;lost("电话音频服务已断开");return;}
                new Thread(()->{
                    String result;
                    boolean usable=false;
                    try{
                        String error=telecomAllowed()?"":helper.grantCallAccess();
                        boolean busyCall=PhoneService.hasActiveCall();
                        result=error.isEmpty()?(busyCall?"电话音频服务已就绪":helper.capability()):error;
                        usable=error.isEmpty() && telecomAllowed() && !result.startsWith("未");
                    }catch(RemoteException | RuntimeException e){result="电话音频服务连接失败";}
                    final String message=result;
                    final boolean allowed=usable;
                    main.post(()->{
                        if(!state.current(ticket,binder))return;
                        if(!allowed || !binder.isBinderAlive()){lost(message);return;}
                        line=helper;status=message;refresh();
                        flushPendingBannerSweepIfReady();
                    });
                },"line-permission").start();
            }
            public void onServiceDisconnected(ComponentName name){
                if(connection==this)lost("电话音频服务已断开");
            }
            public void onBindingDied(ComponentName name){if(connection==this)lost("电话音频绑定已失效");}
            public void onNullBinding(ComponentName name){if(connection==this)lost("电话音频服务未启动");}
        };
        status="正在连接电话音频";refresh();
        args=new Shizuku.UserServiceArgs(new ComponentName(app,AudioUserService.class))
                .daemon(false).processNameSuffix("line").version(9);
        try{Shizuku.bindUserService(args,connection);}
        catch(RuntimeException e){lost("未能启动电话音频服务");}
    }
    static void oneTapSetup(Context context,java.util.function.Consumer<String> done){
        new Thread(()->{
            String msg;
            ILineAudio snapshot=currentBinder();
            if(snapshot!=null){
                try{msg="Shizuku 自动配齐："+snapshot.setupSystemPermissions();}
                catch(RemoteException | RuntimeException e){msg="Shizuku 授权失败，请重试";}
            }else{
                msg=runRootSetup();
            }
            final String out=msg;
            main.post(()->{refresh();done.accept(out);});
        },"one-tap-setup").start();
    }
    static String buildRootSetupScript(String pkg){
        return "cmd appops set --uid "+pkg+" MANAGE_ONGOING_CALLS allow && "
                +"(cmd appops set --uid "+pkg+" SYSTEM_ALERT_WINDOW allow || cmd appops set "+pkg+" SYSTEM_ALERT_WINDOW allow) && "
                +"cmd appops set "+pkg+" RUN_IN_BACKGROUND allow && "
                +"cmd appops set "+pkg+" RUN_ANY_IN_BACKGROUND allow && "
                +"dumpsys deviceidle whitelist +"+pkg+" && "
                +"(am set-standby-bucket "+pkg+" active || true) && "
                +"for op in 10008 10017 10020 10021 10033; do cmd appops set "+pkg+" \"MIUIOP($op)\" allow 2>/dev/null || true; done";
    }
    private static String runRootSetup(){
        String script=buildRootSetupScript("local.jiexian.phone");
        try{
            java.lang.Process p=new ProcessBuilder("su","-c",script).redirectErrorStream(true).start();
            if(!p.waitFor(6,java.util.concurrent.TimeUnit.SECONDS)){p.destroy();return "Root 执行超时";}
            return p.exitValue()==0?"Root 自动配齐：权限与防杀白名单已写入":"请先打开 Shizuku 并启动无线调试服务，或授予 Root 权限";
        }catch(Exception e){
            return "请先打开 Shizuku 并启动无线调试服务，或授予 Root 权限";
        }
    }
    static void runDiagnostics(java.util.function.Consumer<String> done){
        new Thread(()->{
            String info;
            ILineAudio snapshot=currentBinder();
            if(snapshot!=null){
                try{info=snapshot.deviceDiagnostics();}
                catch(RemoteException | RuntimeException e){info="无法读取线路诊断信息";}
            }else{
                String soc=android.os.Build.VERSION.SDK_INT>=31 && android.os.Build.SOC_MODEL!=null
                        ?android.os.Build.SOC_MODEL:android.os.Build.HARDWARE;
                info="机型："+android.os.Build.MANUFACTURER+" "+android.os.Build.MODEL
                        +"\n系统：Android "+android.os.Build.VERSION.RELEASE+" (SDK "+android.os.Build.VERSION.SDK_INT+")"
                        +"\n芯片平台："+soc
                        +"\n提示：请先连接 Shizuku 以检测电话上行设备（TYPE_TELEPHONY）。";
            }
            final String out=info;
            main.post(()->done.accept(out));
        },"line-diagnostics").start();
    }
    static void requestDialerBannerSweep(boolean arm){
        main.post(()->{
            if(!arm){
                pendingBannerSweep=false;
                pendingBannerSweepUntilMs=0L;
                ILineAudio snapshot=currentBinder();
                if(snapshot!=null)dispatchSweepIpc(snapshot,false);
                return;
            }
            if(PhoneService.hasActiveCall())return;
            ILineAudio snapshot=currentBinder();
            if(snapshot!=null){
                pendingBannerSweep=false;
                pendingBannerSweepUntilMs=0L;
                dispatchSweepIpc(snapshot,true);
            }else{
                pendingBannerSweep=true;
                pendingBannerSweepUntilMs=SystemClock.elapsedRealtime()+PENDING_SWEEP_TTL_MS;
                connect();
            }
        });
    }
    private static void flushPendingBannerSweepIfReady(){
        if(!pendingBannerSweep)return;
        boolean valid=SystemClock.elapsedRealtime()<=pendingBannerSweepUntilMs && !PhoneService.hasActiveCall();
        pendingBannerSweep=false;
        pendingBannerSweepUntilMs=0L;
        if(!valid)return;
        ILineAudio snapshot=currentBinder();
        if(snapshot!=null)dispatchSweepIpc(snapshot,true);
    }
    private static void dispatchSweepIpc(ILineAudio helper,boolean arm){
        ipcWorker.execute(()->{
            try{helper.setDialerBannerSweep(arm);}
            catch(RemoteException | RuntimeException ignored){}
        });
    }
    private LineAccess(){}
}

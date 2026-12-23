package local.jiexian.phone;

import android.app.AppOpsManager;
import android.content.*;
import android.content.pm.PackageManager;
import android.os.*;
import java.util.ArrayList;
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
    static final class BindingState {
        long generation;
        private IBinder binder;
        long advance(IBinder current){binder=current;return ++generation;}
        boolean current(long ticket,IBinder expected){return generation==ticket && binder==expected;}
    }
    static boolean alive(){
        return currentBinder()!=null;
    }
    static ILineAudio currentBinder(){
        ILineAudio snapshot=line;
        try{return snapshot!=null && snapshot.asBinder().isBinderAlive() && Shizuku.pingBinder()?snapshot:null;}
        catch(RuntimeException e){return null;}
    }
    private static Context app;
    static void watch(Listener listener){listeners.add(listener);}
    static void unwatch(Listener listener){listeners.remove(listener);}
    static void refresh(){for(Listener l:new ArrayList<>(listeners))l.changed();}
    static boolean granted() {
        return Shizuku.pingBinder() && Shizuku.checkSelfPermission()==PackageManager.PERMISSION_GRANTED;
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
            IBinder now=Shizuku.getBinder();
            if(server!=null && now!=server)lost("Shizuku 已重新连接");
            server=now;connect();
        }));
        Shizuku.addBinderDeadListener(()->main.post(()->{if(!Shizuku.pingBinder())lost("Shizuku 已停止，请重新启动");}));
        Shizuku.addRequestPermissionResultListener((request,grant)->main.post(LineAccess::connect));
        if(Shizuku.getBinder()==null)status="请先在 Shizuku 中启动无线调试服务";
    }
    static void request() {
        if(!Shizuku.pingBinder()){status="请先打开 Shizuku 并启动服务";refresh();return;}
        if(!granted()){Shizuku.requestPermission(61);return;}
        connect();
    }
    private static void lost(String why){
        ServiceConnection old=connection;
        connection=null;line=null;
        unlinkDeath();state.advance(null);
        if(old!=null && server==Shizuku.getBinder() && Shizuku.pingBinder()){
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
        if(!granted()){lost(Shizuku.pingBinder()?"需要授权电话音频":"请先启动 Shizuku");return;}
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
                .daemon(false).processNameSuffix("line").version(8);
        try{Shizuku.bindUserService(args,connection);}
        catch(RuntimeException e){lost("未能启动电话音频服务");}
    }
    static void oneTapSetup(Context context,java.util.function.Consumer<String> done){
        new Thread(()->{
            String msg;
            ILineAudio snapshot=line;
            if(snapshot!=null && snapshot.asBinder().isBinderAlive() && Shizuku.pingBinder()){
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
            ILineAudio snapshot=line;
            if(snapshot!=null && snapshot.asBinder().isBinderAlive() && Shizuku.pingBinder()){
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
    private LineAccess(){}
}

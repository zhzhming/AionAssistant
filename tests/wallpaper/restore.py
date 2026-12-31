# Run from clean repository root. Host JVM only, simulated WallpaperManager.
from pathlib import Path
from tempfile import TemporaryDirectory
from subprocess import run
import re
base='app/src/main/java/com/aion/assistant/'
def read(p):return Path(base+p+'.java').read_text()
stubs={
'android.content.Context':'public Context getApplicationContext(){return this;} public String getPackageName(){return "com.aion.assistant";}',
'android.content.ComponentName':'''String p,c; public ComponentName(String a,String b){p=a;c=b;} public String getClassName(){return c;} public boolean equals(Object o){if(!(o instanceof ComponentName))return false;ComponentName n=(ComponentName)o;return p.equals(n.p)&&c.equals(n.c);} public int hashCode(){return java.util.Objects.hash(p,c);} public String flattenToString(){return p+"/"+c;} public static ComponentName unflattenFromString(String s){String[] a=s.split("/",-1); return a.length==2&&!a[0].isEmpty()&&!a[1].isEmpty()?new ComponentName(a[0],a[1]):null;}''',
'android.content.Intent':'public Intent(Context c,Class<?> k){}',
'android.os.Handler':'public Handler(Looper l){} public void post(Runnable r){}',
'android.os.Looper':'public static Looper getMainLooper(){return null;}',
'android.util.Log':'public static void i(String... a){} public static void d(Object... a){} public static void w(Object... a){} public static void e(Object... a){}',
'android.widget.Toast':'public static String last; public static final int LENGTH_SHORT=0; public static Toast makeText(Object o,String s,int t){last=s;return new Toast();} public void show(){}',
'android.app.WallpaperInfo':'public android.content.ComponentName getComponent(){return WallpaperManager.current;}',
'android.app.WallpaperManager':'''public static android.content.ComponentName current; public static String trace="";
public static WallpaperManager getInstance(Object c){return new WallpaperManager();}
public static boolean readFailed; public static int reads;
public WallpaperInfo getWallpaperInfo(){reads++;if(readFailed)throw new IllegalStateException("unready");return current==null?null:new WallpaperInfo();}
public static int mode,calls; public static boolean early;
public boolean setWallpaperComponent(android.content.ComponentName n){
    early |= com.aion.assistant.wallpaper.WallpaperPrefs.on;
    calls++;trace+=" -> "+n.getClassName();
    if(mode==4 || (mode==5 && calls==2))return false;
    if(mode>0 && (calls==1 || mode>=2))throw new SecurityException();
    current=n;return true;
}
public void clear(){trace+=" -> clear";if(mode==3)throw new SecurityException();current=null;}''',
}
stubs['android.content.Context'] += 'public android.content.pm.PackageManager getPackageManager(){return new android.content.pm.PackageManager();}'
stubs['android.content.BroadcastReceiver']='public void onReceive(Context c,Intent i){}'
stubs['android.content.SharedPreferences']='public interface OnSharedPreferenceChangeListener {void onSharedPreferenceChanged(SharedPreferences s,String k);}'
stubs['android.content.pm.PackageManager']='public static final int COMPONENT_ENABLED_STATE_DISABLED=2; public int getComponentEnabledSetting(Object c){return 1;} public Object getServiceInfo(Object c,int f){return new Object();}'
stubs['android.os.Handler'] += 'public static final java.util.List<Runnable> queue=new java.util.ArrayList<>(); public boolean postDelayed(Runnable r,long d){queue.add(r);return true;} public void removeCallbacks(Runnable r){queue.remove(r);}'
pkg='com.aion.assistant.wallpaper'
stubs[pkg+'.WallpaperPrefs']='''public static boolean on; public static int refreshes; public static String orig="vendor/Original"; public static final String FALLBACK_COMPONENT="vendor/Fallback";
public static boolean isEnabled(Object c){return on;} public static void setEnabled(Object c,boolean b){on=b;if(listener!=null)listener.onSharedPreferenceChanged(null,KEY_ENABLED);}
public static final String KEY_ENABLED="enabled";
public static android.content.SharedPreferences.OnSharedPreferenceChangeListener listener;
static void registerListener(Object c,android.content.SharedPreferences.OnSharedPreferenceChangeListener l){if(listener!=null)throw new AssertionError("duplicate listener");listener=l;}
static void unregisterListener(Object c,android.content.SharedPreferences.OnSharedPreferenceChangeListener l){if(listener!=l)throw new AssertionError("wrong listener");listener=null;}
static String getOriginalComponent(Object c){return orig;} static void setOriginalComponent(Object c,String s){orig=s;} static void bumpEngineRefreshToken(Object c){refreshes++;}'''
for cls in ['AionWallpaperService','AionWallpaperServiceAlt']: stubs[pkg+'.'+cls]=''
def main():
    s=read('ui/MainActivity')
    activity=read('ui/WallpaperActivity')
    dialog=activity.split('static void confirmTakeover(')[1].split('private void doEnable(')[0]
    assert '只能恢复系统默认，不能找回原图' in dialog
    assert '尝试恢复先前的动态壁纸' in dialog
    assert '.setPositiveButton("启用", (dialog, which) -> onConfirm.run())' in dialog
    assert '.setNegativeButton("取消", null)' in dialog
    assert 'confirmTakeover(WallpaperActivity.this, WallpaperActivity.this::doEnable)' in activity
    assert 'if (!ok) WallpaperPrefs.setEnabled(this, false);' in activity
    assert 'if (!ok) WallpaperPrefs.setEnabled(getApplicationContext(), false);' in s
    click=s.split('swMiniButton("退出接管并恢复", accent, () -> {')[1].split('}, true)')[0]
    row=s.split('动态壁纸尝试恢复；原静态壁纸回到系统默认')[1].split('() -> {')[1].split('}));')[0]
    inline=s.split('private View buildWallpaperInline')[1].split('boolean ours = ')[1].split('LinearLayout top')[0]
    assert 'buildSections();' in s.split('private void rebuildKeepScroll()')[1].split('if (rowsScrollView')[0]
    assert re.search(r'if \(on\) \{\s+card.addView\(swDivider\(24\)\);\s+card.addView\(buildWallpaperInline',s)
    ui='''package com.aion.assistant.ui;
import static android.app.WallpaperManager.*;import android.content.*;import android.widget.Toast;import android.app.WallpaperManager;import com.aion.assistant.wallpaper.*;
public class MainActivity extends Context {
Context appCtx(){return this;}
void click(){ Runnable handler=()->{'''+click+'''};handler.run();}
void row(){ Runnable handler=()->{'''+row+'''};handler.run();}
void rebuildKeepScroll(){if(!WallpaperPrefs.isEnabled(this))return;Context ctx=this;boolean ours = '''+inline+'''}
public static void main(String[] args){MainActivity a=new MainActivity();
if (args.length == 1) {
    switch(args[0]){
        case "static": staticBaseline(a); break;
        case "rebind": rebind(a); break;
        case "boot": boot(a); break;
        case "read-error": readError(a); break;
        default: throw new IllegalArgumentException(args[0]);
    }
    return;
}
for(boolean on:new boolean[]{true,false}){
for(mode=0;mode<6;mode++){
    WallpaperPrefs.on=on;current=WallpaperController.ourComponent(a); trace="";
    calls=0;early=false;Toast.last=null;
    if(on)a.click();else a.row();
    a.rebuildKeepScroll();WallpaperController.applyCurrent(a);
    boolean rejected=mode>=3;
    String expected=" -> Original"+(mode==0||mode==4?"":" -> Fallback")+(mode==2||mode==3?" -> clear":"");
    if(early || WallpaperPrefs.on || WallpaperController.isOurWallpaper(a)!=rejected ||
       !WallpaperPrefs.orig.equals("vendor/Original") || !expected.equals(trace) ||
       !Toast.last.contains(rejected?"失败":"提交"))throw new AssertionError(mode+trace+Toast.last);
    System.out.println("PASS initial enabled="+on+trace+" "+Toast.last);
}
}}
static void reset(ComponentName initial, String original){
    current=initial; WallpaperPrefs.orig=original; WallpaperPrefs.on=true;
    mode=0; calls=0; reads=0; readFailed=false; trace=""; WallpaperPrefs.refreshes=0;
}
static void check(boolean ok,String message){
    if(!ok)throw new AssertionError(message+" trace="+trace+", backup="+WallpaperPrefs.orig);
}
static void staticBaseline(MainActivity a){
    ComponentName dynamic=new ComponentName("vendor","DynamicA");
    reset(dynamic,"");
    check(WallpaperController.attachSelf(a),"first attach");
    check(WallpaperController.restoreOriginal(a)&&dynamic.equals(current),"first dynamic restore");
    WallpaperPrefs.on=true;
    current=null;
    check(WallpaperController.attachSelf(a),"static attach");
    trace="";
    check(WallpaperController.restoreOriginal(a)&&current==null&&trace.equals(" -> clear"),
        "static baseline must clear directly, without stale DynamicA or default vendor component");
    check(!WallpaperPrefs.on,"restore disables wallpaper takeover");
    System.out.println("PASS dynamic A then static baseline clears without stale dynamic restore");
    reset(null,"vendor/DynamicA");
    check(WallpaperController.attachSelf(a),"static attach before clear failure");
    mode=3; trace="";
    check(!WallpaperController.restoreOriginal(a)&&trace.equals(" -> clear")&&!WallpaperPrefs.on,
        "failed clear must not try other components or re-enable takeover");
    System.out.println("PASS failed static clear does not re-enable or request another component");
}
static void rebind(MainActivity a){
    ComponentName main=WallpaperController.ourComponent(a), alt=WallpaperController.ourAltComponent(a);
    reset(main,"vendor/Original");
    for(ComponentName target:new ComponentName[]{alt,main,alt,main}){
        int before=reads;
        WallpaperController.rebindIfNeeded(a);
        check(target.equals(current),"forced rebind must change to the other service");
        check(reads==before+1,"force path must use one current observation");
    }
    check(calls==4&&WallpaperPrefs.refreshes==4&&WallpaperPrefs.orig.equals("vendor/Original"),
        "four requests and refreshes without changing baseline");
    WallpaperController.applyCurrent(a);
    check(calls==4&&WallpaperPrefs.refreshes==5,"regular refresh must not rebind");
    WallpaperPrefs.on=false;
    WallpaperController.rebindIfNeeded(a);
    check(calls==4&&WallpaperPrefs.refreshes==5,"disabled rebind must not change wallpaper");
    ComponentName external=new ComponentName("different.package",main.getClassName());
    reset(external,"vendor/Original");
    WallpaperController.rebindIfNeeded(a);
    check(calls==0&&WallpaperPrefs.refreshes==0&&external.equals(current),"do not force-rebind an external component");
    check(WallpaperController.attachSelf(a)&&WallpaperPrefs.orig.equals(external.flattenToString()),
        "compare wallpaper package as well as class");
    System.out.println("PASS alternating rebinds, token-only refresh and non-owned safeguards");
}
static void boot(MainActivity a){
    java.util.List<Runnable> q=android.os.Handler.queue;
    WallpaperBootReceiver first=new WallpaperBootReceiver(), second=new WallpaperBootReceiver();
    reset(null,"vendor/Original");first.onReceive(a,null);
    check(q.size()==1&&reads==1,"one initial check");
    Runnable late=q.get(0); WallpaperPrefs.setEnabled(a,false); late.run();
    check(q.isEmpty()&&reads==1&&calls==0&&WallpaperPrefs.listener==null,"disable must stop all further reads");
    reset(new ComponentName("vendor","Original"),"vendor/Original");
    first.onReceive(a,null);second.onReceive(a,null);
    check(q.size()==1&&reads==1,"overlapping broadcast must merge");
    q.remove(0).run();
    check(q.isEmpty()&&calls==1&&WallpaperPrefs.listener==null,"routine attaches once");
    second.onReceive(a,null);q.remove(0).run();
    check(calls==1,"already bound auto restore must not force rebind");
    WallpaperController.rebindIfNeeded(a);check(calls==2,"manual force still alternates");
    reset(null,"vendor/Original");first.onReceive(a,null);
    while(!q.isEmpty())q.remove(0).run();
    check(reads==60&&calls==0&&WallpaperPrefs.listener==null,"bounded retries and cleanup");
    System.out.println("PASS boot: zero late queries, coalesced restore, no duplicate attach, bounded exhaustion");
}
static void readError(MainActivity a){
    reset(null,"vendor/Original");
    readFailed=true;
    check(!WallpaperController.attachSelf(a)&&calls==0&&WallpaperPrefs.refreshes==0&&reads==1
        &&WallpaperPrefs.orig.equals("vendor/Original"),"failed read must preserve baseline and skip attach");
    System.out.println("PASS current-wallpaper query failure preserves baseline and skips attach");
}
}'''
    with TemporaryDirectory() as tmp:
        d=Path(tmp)
        for k,b in stubs.items():
            p,n=k.rsplit('.',1);(d/(n+'.java')).write_text('package '+p+'; public class '+n+'{'+b+'}')
        (d/'MainActivity.java').write_text(ui)
        (d/'WallpaperController.java').write_text(read('wallpaper/WallpaperController'))
        (d/'WallpaperBootReceiver.java').write_text(read('wallpaper/WallpaperBootReceiver'))
        run(['javac','--release','8','-encoding','UTF-8','-d',tmp,*d.glob('*.java')],check=True)
        for args in ([], ['static'], ['rebind'], ['read-error'], ['boot']):
            run(['java','-cp',tmp,'com.aion.assistant.ui.MainActivity',*args],check=True)

if __name__ == '__main__':
    main()

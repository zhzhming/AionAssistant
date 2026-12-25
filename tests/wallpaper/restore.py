# Run from clean repository root. Host JVM only, simulated WallpaperManager.
from pathlib import Path
from tempfile import TemporaryDirectory
from subprocess import run
import re
base='app/src/main/java/com/aion/assistant/'
def read(p):return Path(base+p+'.java').read_text()
stubs={
'android.content.Context':'public Context getApplicationContext(){return this;} public String getPackageName(){return "com.aion.assistant";}',
'android.content.ComponentName':'''String p,c; public ComponentName(String a,String b){p=a;c=b;} public String getClassName(){return c;} public String flattenToString(){return p+"/"+c;} public static ComponentName unflattenFromString(String s){String[] a=s.split("/"); return new ComponentName(a[0],a[1]);}''',
'android.content.Intent':'public Intent(Context c,Class<?> k){}',
'android.os.Handler':'public Handler(Looper l){} public void post(Runnable r){}',
'android.os.Looper':'public static Looper getMainLooper(){return null;}',
'android.util.Log':'public static void i(String... a){} public static void w(Object... a){} public static void e(Object... a){}',
'android.widget.Toast':'public static String last; public static final int LENGTH_SHORT=0; public static Toast makeText(Object o,String s,int t){last=s;return new Toast();} public void show(){}',
'android.app.WallpaperInfo':'public android.content.ComponentName getComponent(){return WallpaperManager.current;}',
'android.app.WallpaperManager':'''public static android.content.ComponentName current; public static String trace="";
public static WallpaperManager getInstance(Object c){return new WallpaperManager();}
public WallpaperInfo getWallpaperInfo(){return new WallpaperInfo();}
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
pkg='com.aion.assistant.wallpaper'
stubs[pkg+'.WallpaperPrefs']='''public static boolean on; public static String orig="vendor/Original"; public static final String FALLBACK_COMPONENT="vendor/Fallback";
public static boolean isEnabled(Object c){return on;} public static void setEnabled(Object c,boolean b){on=b;}
static String getOriginalComponent(Object c){return orig;} static void setOriginalComponent(Object c,String s){orig=s;} static void bumpEngineRefreshToken(Object c){}'''
for cls in ['AionWallpaperService','AionWallpaperServiceAlt']: stubs[pkg+'.'+cls]=''
def main():
    s=read('ui/MainActivity')
    click=s.split('swMiniButton("恢复原厂壁纸", accent, () -> {')[1].split('}, true)')[0]
    row=s.split('随时恢复系统原厂壁纸')[1].split('() -> {')[1].split('}));')[0]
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
}}}'''
    with TemporaryDirectory() as tmp:
        d=Path(tmp)
        for k,b in stubs.items():
            p,n=k.rsplit('.',1);(d/(n+'.java')).write_text('package '+p+'; public class '+n+'{'+b+'}')
        (d/'MainActivity.java').write_text(ui)
        (d/'WallpaperController.java').write_text(read('wallpaper/WallpaperController'))
        run(['javac','--release','8','-encoding','UTF-8','-d',tmp,*d.glob('*.java')],check=True)
        run(['java','-cp',tmp,'com.aion.assistant.ui.MainActivity'],check=True)

if __name__ == '__main__':
    main()

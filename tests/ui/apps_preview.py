"""Run the app panel's real worker, UI callback and preview with fake data sources."""
from pathlib import Path
from tempfile import TemporaryDirectory
import subprocess as sp

root = Path(__file__).resolve().parents[2]
s = (root/'app/src/main/java/com/aion/assistant/ui/MainActivity.java').read_text()
page = s[s.index('    private void buildAppsPage'):s.index('    // ---------------- 媒体与壁纸页')]
worker = page[page.index('        final Context ctx'):]
preview = page[page.index('    /** 应用速览：'):page.index('    private void loadAppsPage')]
assert worker.count('\n    }\n') == 1
worker = worker + preview
overview = s[s.index('    private View buildStatsCard'):s.index('    private static class SwStatCell')]
block = overview[overview.index('            try {\n                int count'):overview.index('            try {\n                long upMs')]
for pkg in ['com.aion.assistant.store.', 'com.aion.assistant.taskmgr.', 'android.content.pm.',
            'android.content.', 'android.graphics.drawable.', 'android.app.']:
    worker, block = worker.replace(pkg,''), block.replace(pkg,'')

java = '''import java.util.*;
class Panel {
 static int mode, scans, queries;
 static class TaskManager {
  static class RunningApp {
   String packageName, label;
   RunningApp(String p){ packageName=p; }
  }
  static List<RunningApp> listRunningApps(Context c){
   scans++;
   if(mode==1) throw new RuntimeException();
   if(mode==2) return null;
   List<RunningApp> rows=new ArrayList<>();
   if(mode==3 || mode==6) return rows;
   for(String p:new String[]{"self","android.foo","systemui","a","a","b"}) rows.add(new RunningApp(p));
   if(mode==4) for(String p:new String[]{"c","d","e"}) rows.add(new RunningApp(p));
   return rows;
  }
  static List<RunningApp> listRunningApps(Context c, boolean d){ return listRunningApps(c); }
  static String resolveLabel(Context c, RunningApp a){ return a.label == null ? a.packageName : a.label; }
 }
 static class ActivityManager {
  static class RunningAppProcessInfo {}
  List<RunningAppProcessInfo> getRunningAppProcesses(){return mode==6?null:Collections.nCopies(7,null);}
 }
 static class Context {
  static String ACTIVITY_SERVICE="";
  Object getSystemService(String s){return new ActivityManager();}
  PackageManager getPackageManager(){if(mode==5)throw new RuntimeException();return new PackageManager();}
  String getPackageName(){return "self";}
 }
 static class AppInfo {}
 static class StoreRepository {
  static StoreRepository getInstance(Context c){return new StoreRepository();}
  List<AppInfo> loadApps(Context c){if(mode==1)throw new RuntimeException();return mode==2?null:Collections.nCopies(mode==3?0:3,null);}
 }
 static class Intent {
  static String ACTION_MAIN="", CATEGORY_LAUNCHER="";
  Intent(String s){} Intent addCategory(String s){return this;}
 }
 static class Drawable {}
 static class ResolveInfo {
  ResolveInfo activityInfo=this; String packageName;
  ResolveInfo(String p){packageName=p;}
  Drawable loadIcon(PackageManager p){return null;}
  String loadLabel(PackageManager p){
   if(packageName.equals("x")) return null;
   if(packageName.equals("z")) return "  ";
   throw new RuntimeException();
  }
 }
 static class PackageManager {
  long firstInstallTime;
  List<String> getInstalledApplications(int i){return Arrays.asList("a","b");}
  Drawable getApplicationIcon(String s){throw new RuntimeException();}
  PackageManager getPackageInfo(String s,int i){firstInstallTime=s.charAt(0);return this;}
  List<ResolveInfo> queryIntentActivities(Intent it,int i){
   queries++; if(mode==3)throw new RuntimeException();
   return Arrays.asList(null,new ResolveInfo("x"),new ResolveInfo("self"),new ResolveInfo("b"),new ResolveInfo("z"),new ResolveInfo("z"));
  }
 }
 static class LinearLayout {
  static class LayoutParams { LayoutParams(int... a){} LayoutParams(int a,int b,float c){} }
  String text; void addView(Object... args){} void removeAllViews(){}
 }
 static class R {static class drawable {static int ic_apps;}}
 int SW_BLUE,SW_GRAY;
 LinearLayout m1=new LinearLayout(),m2=new LinearLayout(),m3=new LinearLayout(),rowApp=new LinearLayout(),rowStore=new LinearLayout(),rowTask=new LinearLayout(),recentCard=new LinearLayout();
 List<String> rows=new ArrayList<>();
 Object swGroupRowBase(Object... args){rows.add((String)args[2]);return null;}
 LinearLayout swAppRow(Drawable d,String name,String pkg,String chip,int color){assert name.equals(pkg);rows.add(pkg+chip);return null;}
 Object swDivider(int n){return null;}
 void swSetRowValue(LinearLayout l,String v){l.text=v;}
 boolean isFinishing(){return false;} boolean isDestroyed(){return false;}
 Context appCtx(){return new Context();}
 static class Queue {void execute(Runnable r){r.run();} void post(Runnable r){r.run();}}
 Queue toggleExecutor=new Queue(), statsExecutor=new Queue(), mainHandler=new Queue();
 Object statsPage=new Object();
 void run(){
''' + worker + '''
 String overview(){
  Context ctx=appCtx();String[] texts=new String[4], units=new String[4];float[] fracs=new float[4];
''' + block + '''
  return texts[2]+units[2];
 }
 public static void main(String[] args){
  String[] counts={"列出 6 个应用","读取失败","读取失败","暂无条目","列出 9 个应用","列出 6 个应用","暂无条目"};
  String[] stats={"6个应用","-","7个进程","7个进程","9个应用","6个应用","-"};
  String desktop="[z桌面应用, x桌面应用, b桌面应用]";
  String[] expected={"[a任务列表, b任务列表, z桌面应用, x桌面应用]",desktop,desktop,"[暂无可展示的应用]","[a任务列表, b任务列表, c任务列表, d任务列表]","[a任务列表, b任务列表]",desktop};
  for(mode=0;mode<7;mode++){
   Panel p=new Panel();scans=queries=0;p.run();
   assert scans==1 && queries==((mode==4||mode==5)?0:1);
   assert p.m1.text.equals(p.rowApp.text) && p.m1.text.equals(mode==5?"读取失败":"已安装 2 个");
   assert p.m2.text.equals(p.rowStore.text) && p.m2.text.equals(mode==1||mode==2?"读取失败":mode==3?"暂无条目":"目录 3 项");
   assert p.m3.text.equals(p.rowTask.text) && p.m3.text.equals(counts[mode]);
   assert p.rows.toString().equals(expected[mode]):p.rows;
   assert p.overview().equals(stats[mode]);
  }
  System.out.println("PASS app snapshot: 7 cases, single scan, source, order, fallback, errors, units");
 }
}
'''
if __name__ == '__main__':
    with TemporaryDirectory() as d:
        (Path(d)/'Panel.java').write_text(java)
        sp.run(['javac','-encoding','UTF-8','Panel.java'], cwd=d, check=True)
        sp.run(['java','-ea','Panel'], cwd=d, check=True)

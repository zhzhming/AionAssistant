"""Real stats callbacks and shared executor, fake Android data, lifecycle and UI queue."""
import sys
sys.dont_write_bytecode = True
from apps_preview import s, java, overview, TemporaryDirectory, Path, sp

executor = s[s.index('    private static final java.util.concurrent.ExecutorService toggleExecutor'):s.index('    private static final android.os.Handler mainHandler')]
field = 'private volatile Object statsPage;'
assert field in s
build = s.split('private void buildSections() {')[1].split('        LinearLayout container')[0]
destroy = s.split('protected void onDestroy() {')[1].split('super.onDestroy();')[0]
assert 'statsPage' not in s.split('protected void onPause()')[1].split('protected void onResume()')[0]
loader = overview[overview.index('    private void loadStatsCard'):]
stats = loader[loader.index('        final Context ctx'):loader.rindex('    }\n')]
for pkg in ['com.aion.assistant.taskmgr.', 'android.app.', 'android.os.']:
    stats = stats.replace(pkg, '')
j = java[:java.index(' public static void main')]
j = j.replace(' Object statsPage=new Object();', field + " Runnable mediaPreviewRefresh; int mediaPreviewGeneration;").replace(' Queue toggleExecutor=new Queue(), statsExecutor=new Queue(), mainHandler=new Queue();',executor)
j = j.replace('void post(Runnable r){r.run();}', 'void post(Runnable r){pending.add(r);}')
j = j.replace('scans++;', 'scans++; if(blockScan) gate();')
j = j.replace('static class ActivityManager {','''static class ActivityManager {
  static class MemoryInfo {long availMem,totalMem;}
  void getMemoryInfo(MemoryInfo m){}
''')
j = 'import java.util.concurrent.*;\n' + j + '''
 static class Environment {static java.io.File getDataDirectory(){return new java.io.File(".");}}
 static class StatFs {StatFs(String s){} long getAvailableBytes(){return 1;} long getTotalBytes(){return 2;}}
 static class SystemClock {static long elapsedRealtime(){return 0;}}
 int rendered;
 void swStatApply(Object... args){rendered++;}
 void stats(){Object[] cells=new Object[4];
''' + stats + '''
 }
 void rebuild(){''' + build + '''}
 void destroy(){''' + destroy + '''}
 void clearPageCache(){}
 static Queue mainHandler=new Queue();
 static ConcurrentLinkedQueue<Runnable> pending=new ConcurrentLinkedQueue<>();
 static CountDownLatch entered, release;
 static boolean blockScan;
 static void gate(){
  entered.countDown();
  try {release.await();}catch(InterruptedException e){throw new RuntimeException(e);}
 }
 static void drain() throws Exception {
  statsExecutor.submit(()->{}).get(5,TimeUnit.SECONDS);
  toggleExecutor.submit(()->{}).get(5,TimeUnit.SECONDS);
  while(!pending.isEmpty())pending.remove().run();
 }
 void start(boolean apps){rebuild();if(apps)run();else stats();}
 int drawn(){return rendered+rows.size();}
 public static void main(String[] args) throws Exception {
  for(boolean apps:new boolean[]{true,false})for(int stage=0;stage<3;stage++)for(int end=0;end<3;end++){
   Panel a=new Panel(),b=new Panel();scans=0;
   entered=new CountDownLatch(1);release=new CountDownLatch(1);blockScan=stage==1;
   if(stage==0)statsExecutor.execute(Panel::gate);
   a.start(apps);
   if(stage!=2)assert entered.await(5,TimeUnit.SECONDS);
   else {statsExecutor.execute(Panel::gate);assert entered.await(5,TimeUnit.SECONDS);assert pending.size()==1;}
   if(end==0)a.destroy();
   if(end==1)a.rebuild(); // different page, no stats
   if(end==2)for(int i=0;i<11;i++)a.start(apps);
   b.start(!apps);
   release.countDown();drain();
   assert scans==1+(stage==0?0:1)+(end==2?1:0):scans;
   assert a.drawn()==(end==2?4:0) && b.drawn()==4;
  }
  statsExecutor.shutdown();
  toggleExecutor.shutdown();
  System.out.println("PASS stats: 2 panels x queued/in-flight/posted x destroy/switch/12 rebuilds; independent activity survives");
 }
}
'''
with TemporaryDirectory() as d:
    (Path(d)/'Panel.java').write_text(j)
    sp.run(['javac','-encoding','UTF-8','Panel.java'], cwd=d, check=True)
    sp.run(['java','-ea','Panel'], cwd=d, check=True, timeout=30)

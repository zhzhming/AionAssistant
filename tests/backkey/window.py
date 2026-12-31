"""Production service command, readiness, reporting and window methods with JVM stubs."""
from pathlib import Path
from subprocess import run
from tempfile import TemporaryDirectory
s=Path('app/src/main/java/com/aion/assistant/backkey/BackKeyService.java').read_text()
methods=s[s.index('    private boolean prepared;'):s.index('    /** 触发点击判定')]
methods+=s[s.index('    public static void startIfEnabled'):s.index('    private static boolean startServiceInternal')].replace('Context context','WindowCheck context')
methods+=s[s.index('    public int onStartCommand'):s.index('    @Override\n    public void onDestroy')]
methods+=s[s.index('    private void addFloatingButton()'):s.index('    private View buildButtonView()')]
# No Android permissions changed.
body='''public class WindowCheck {
 static final java.util.concurrent.locks.ReentrantLock REQUEST_LOCK=new java.util.concurrent.locks.ReentrantLock();
 static boolean startServiceInternal(WindowCheck c){return false;}
 static class BackKeyPrefs {
  static boolean enabled=true,hidden=false;
  static boolean isEnabled(WindowCheck c){return enabled;}
  static boolean isBallHidden(WindowCheck c){return hidden;}
  static int getPosX(WindowCheck c,int n){return n;}
  static int getPosY(WindowCheck c,int n){return n;}
  static int getBallSide(WindowCheck c){return 1;}
  static final int SIDE_LEFT=0;
 }
 static class Log{static void i(String t,String s){}static void e(String t,String s){}static void w(String t,String s){}}
 static class Toast{static int LENGTH_LONG=1;static Toast makeText(Object c,String s,int n){return new Toast();}void show(){}}
 static class Build{static class VERSION{static int SDK_INT=27;}static class VERSION_CODES{static int O=26;}}
 static class Point{int x=1920,y=1080;}
 static class PixelFormat{static int TRANSLUCENT=1;}
 static class Gravity{static int TOP=1,START=2;}
 static class View{void setOnTouchListener(Object o){}}
 static class WindowManager{
  boolean reject;int count;
  static class LayoutParams{
   int width,height,type,flags,format,gravity,x,y;
   static int TYPE_APPLICATION_OVERLAY=1,TYPE_PHONE=2,FLAG_NOT_FOCUSABLE=4,FLAG_NOT_TOUCH_MODAL=8;
  }
  void addView(View v,LayoutParams p){if(reject)throw new SecurityException();count++;}
  void removeView(View v){count--;}
 }
 WindowManager windowManager=new WindowManager();WindowManager.LayoutParams layoutParams;
 View floatingView;boolean destroyed,viewAdded,stopped;Object touchListener;static String TAG="";
 int EDGE_MARGIN_DP=8,NO_POSITION=-1;
 int currentBallSizePx(){return 96;}int currentBallSizeDp(){return 96;}int dp(int n){return n;}
 Point screenSize(){return new Point();}int defaultY(int y,int s){return 610;}
 void clampToScreen(WindowManager.LayoutParams p,Point s){}View buildButtonView(){return new View();}
 Object getApplicationContext(){return this;}
 static class Intent{}
 static int START_STICKY=1, START_NOT_STICKY=2;
 int accepted=1, stoppedId, settings;
 boolean stopSelfResult(int id){stoppedId=id;return stopped=(accepted==id);}
 boolean granted;boolean hasOverlayPermission(){return granted;}
 void openOverlaySettings(){settings++;}
 void startPulse(){}void stopPulse(){}void cancelSnap(){}
''' + methods + '''
 public static void main(String[] args){
  int[] updates={0}; Runnable listener=()->updates[0]++;
  observeDisplay(listener,true);
  WindowCheck c=new WindowCheck();c.prepared=true;c.windowManager.reject=true;
  c.showWhenReady();assert c.stoppedId==0 && !displayFailed();
  c.onStartCommand(null,0,1);
  assert c.stopped && displayFailed() && updates[0]==1;
  assert c.windowManager.count==0 && c.floatingView==null && c.layoutParams==null;
  assert BackKeyPrefs.enabled && !BackKeyPrefs.hidden;
  c.destroyed=true;c.showWhenReady();assert updates[0]==1;
  WindowCheck retry=new WindowCheck();retry.onStartCommand(null,0,1);
  assert displayFailed() && updates[0]==1 && retry.windowManager.count==0;
  retry.onStartCommand(null,0,2);assert displayFailed();
  retry.prepared=true;retry.showWhenReady();retry.showWhenReady();
  assert retry.windowManager.count==1 && !retry.stopped && !displayFailed() && updates[0]==2;
  startIfEnabled(retry);assert !displayFailed() && updates[0]==2 && attachedWindows==1;
  retry.removeFloatingButton();retry.removeFloatingButton();
  assert retry.windowManager.count==0 && !isWindowAttached() && updates[0]==3;
  observeDisplay(listener,false);
  WindowCheck late=new WindowCheck();late.accepted=2;late.onStartCommand(null,0,1);
  late.prepared=true;late.windowManager.reject=true;late.showWhenReady();
  assert !late.stopped && late.stoppedId==1 && !displayFailed();
  late.windowManager.reject=false;late.onStartCommand(null,0,2);
  assert late.windowManager.count==1 && !displayFailed();
  late.removeFloatingButton();
  startIfEnabled(late);assert displayFailed() && attachedWindows==0;
  late.onStartCommand(null,0,3);assert !displayFailed() && attachedWindows==1;
  late.removeFloatingButton();
  WindowCheck denied=new WindowCheck();denied.permissionDenied=true;
  denied.onStartCommand(null,0,1);assert denied.stopped && denied.settings==1 && displayFailed();
  BackKeyPrefs.hidden=true;WindowCheck hidden=new WindowCheck();hidden.permissionDenied=true;
  hidden.onStartCommand(null,0,1);assert hidden.windowManager.count==0 && hidden.settings==0 && !hidden.stopped;
  BackKeyPrefs.hidden=false;hidden.granted=true;hidden.onStartCommand(null,0,2);
  assert hidden.windowManager.count==1 && !displayFailed() && hidden.settings==0;
  hidden.removeFloatingButton();BackKeyPrefs.hidden=true;
  BackKeyPrefs.enabled=false;assert hidden.onStartCommand(null,0,1)==START_NOT_STICKY;
  assert hidden.stopped && BackKeyPrefs.hidden && updates[0]==3;
  System.out.println("PASS window rejection, retry, stale stop, ordering, denial, hidden, off, detach");
 }
}'''
with TemporaryDirectory() as d:
 f=Path(d,'WindowCheck.java');f.write_text(body)
 run(['javac','--release','8',str(f)],check=True)
 run(['java','-ea','-cp',d,'WindowCheck'],check=True)

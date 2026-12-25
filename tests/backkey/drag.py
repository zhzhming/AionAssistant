# Run at repository root. No device, no real system actions. Simulated 180ms final frame.
from pathlib import Path
from tempfile import TemporaryDirectory
import subprocess as sp
s=Path('app/src/main/java/com/aion/assistant/backkey/BackKeyService.java').read_text()
touch=s[s.index('    private final View.OnTouchListener touchListener'):s.index('    /** 长按 500ms 到点')]
snap=s[s.index('    private void applySizeChange()'):s.index('    /**\n     * 点击悬浮球时调用')]
code='''import java.util.function.Consumer;
class BackKeyService {
 static class View {interface OnTouchListener { boolean onTouch(View v,MotionEvent e); } int clicks;void performClick(){clicks++;}void invalidate(){}}
 static class OrbView extends View {void setPressedVisual(boolean b){} void setDraggingVisual(boolean b){}}
 static class MotionEvent {static final int ACTION_DOWN=0,ACTION_MOVE=2,ACTION_UP=1,ACTION_CANCEL=3; int a,x; MotionEvent(int a,int x){this.a=a;this.x=x;} int getActionMasked(){return a;} float getRawX(){return x;}float getRawY(){return 0;}}
 static class Point {int x=1000,y,width=60,height;}
 static class ValueAnimator {static ValueAnimator last; int end;Consumer<ValueAnimator> c; boolean canceled;static ValueAnimator ofInt(int x,int y){last=new ValueAnimator(); last.end=y;return last;}void setDuration(long ms){assert ms==180;} void addUpdateListener(Consumer<ValueAnimator> c){this.c=c;}static boolean failStart,failCancel;
 void start(){if(failStart)throw new IllegalStateException();}
 void cancel(){canceled=true;c.accept(this);if(failCancel)throw new IllegalStateException();}Object getAnimatedValue(){return end;}void finish(){if(!canceled)c.accept(this);}}
 static class BackKeyPrefs {static int SIDE_LEFT=0,SIDE_RIGHT=1,pos=-1,side=-1,writes;static int getBallSide(Object o){return side;} static void setBallSide(Object o,int x){side=x;}static void savePosition(Object o,int x,int y){pos=x;writes++;}}
 static class Log {static void i(String a,String b){}static void w(String a,String b){}}
 String TAG="";int EDGE_MARGIN_DP=8,LONG_PRESS_MS=500,touchSlop=10,startX,startY;float downRawX,downRawY;boolean dragging,longPressed,destroyed;
 BackKeyService mainHandler=this;Runnable longPressRunnable; void postDelayed(Runnable r,long t){}void removeCallbacks(Runnable r){}
 Point layoutParams=new Point();Point screenSize(){return new Point();}int dp(int n){return n;}void safeUpdateLayout(){}void clampToScreen(Point a,Point b){}
''' +touch+snap+'''
 int currentBallSizePx(){return 70;} OrbView view=new OrbView(),floatingView=view;void event(int a,int x){touchListener.onTouch(view,new MotionEvent(a,x));}
 public static void main(String[] args){BackKeyService b=new BackKeyService(); b.layoutParams.x=8;
 b.event(0,38);b.event(2,230);b.event(1,230);assert b.layoutParams.x==200;ValueAnimator old=ValueAnimator.last;
 b.event(0,230);b.event(2,730);int before=b.layoutParams.x;assert before==700;
 assert old.canceled && BackKeyPrefs.writes==0;
 old.c.accept(old);assert b.layoutParams.x==700 && BackKeyPrefs.pos==-1;
 b.event(1,730);ValueAnimator right=ValueAnimator.last;old.c.accept(old);right.finish();old.c.accept(old);
 assert b.layoutParams.x==932 && BackKeyPrefs.pos==932 && BackKeyPrefs.side==1 && BackKeyPrefs.writes==1;
 // Slight movement and tap do not interrupt the in-flight snap.
 b.event(0,962);b.event(2,270);b.event(1,270);ValueAnimator left=ValueAnimator.last;
 b.event(0,270);b.event(2,280);b.event(1,280);assert !left.canceled && b.view.clicks==1;
 left.finish();left.finish();assert BackKeyPrefs.writes==2 && BackKeyPrefs.side==0 && BackKeyPrefs.pos==8;
 // Even a broken cancel cannot let a stale callback affect a canceled drag or new layout.
 b.layoutParams.x=600;b.snapToNearestEdge();old=ValueAnimator.last;ValueAnimator.failCancel=true;
 b.event(0,630);b.event(2,530);b.event(3,530);old.c.accept(old);
 assert b.layoutParams.x==500 && BackKeyPrefs.writes==2 && b.view.clicks==1;
 b.snapToNearestEdge();old=ValueAnimator.last;b.cancelSnap();b.layoutParams=new Point();old.c.accept(old);
 assert b.layoutParams.x==1000 && BackKeyPrefs.writes==2;ValueAnimator.failCancel=false;
 b.layoutParams.x=600;ValueAnimator.failStart=true;b.snapToNearestEdge();ValueAnimator.last.c.accept(ValueAnimator.last);
 assert b.layoutParams.x==932 && BackKeyPrefs.writes==3;ValueAnimator.failStart=false;
 b.snapToNearestEdge();assert BackKeyPrefs.writes==4;
 b.layoutParams.x=600;b.snapToNearestEdge();old=ValueAnimator.last;b.applySizeChange();old.c.accept(old);ValueAnimator.last.finish();
 assert b.layoutParams.x==922 && BackKeyPrefs.writes==5;
 b.layoutParams.x=600;b.snapToNearestEdge();old=ValueAnimator.last;BackKeyPrefs.side=0;b.applySideChange();old.c.accept(old);
 assert b.layoutParams.x==8 && BackKeyPrefs.writes==6;
 b.layoutParams.x=600;b.snapToNearestEdge();b.destroyed=true;ValueAnimator.last.finish();assert BackKeyPrefs.writes==6;
 System.out.println("PASS drag takeover 700 -> 932; stale frames, tap, cancel, restart, failure, resize, side, destroy");}}
'''
with TemporaryDirectory() as d:
 p=Path(d)/'BackKeyService.java';p.write_text(code);sp.run(['javac','--release','8',str(p)],check=True);sp.run(['java','-ea','-cp',d,'BackKeyService'],check=True)

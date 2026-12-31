"""Host JVM only. Production pill, click and card forwarding; fake Views and deferred reads."""
from pathlib import Path
from tempfile import TemporaryDirectory
from subprocess import run

s=Path('app/src/main/java/com/aion/assistant/ui/MainActivity.java').read_text()
def section(start,end):
    i=s.index(start)
    return s[i:s.index(end,i)]

code='''import java.util.*;
public class MainActivity {
 enum ToggleState {UNKNOWN,ON,OFF}
 interface Callback {void done(ToggleState s,String msg);}
 interface SwPillWatcher {void onState(ToggleState s,boolean busy);}
 static class Feature {
    String title="模拟"; Feature toggle=this; List<Callback> reads=new ArrayList<>(); ToggleState immediate;
    void read(Callback c){reads.add(c);if(immediate!=null)c.done(immediate,null);}
    String busyText(){return "忙";}
    void reply(int i,ToggleState s){reads.get(i).done(s,"结果");}
 }
 static class MotionEvent {
    static final int ACTION_DOWN=0,ACTION_UP=1,ACTION_MOVE=2,ACTION_CANCEL=3,ACTION_POINTER_DOWN=5;
    int action; float x; MotionEvent(int a,int x){action=a;this.x=x;}
    int getActionMasked(){return action;} float getX(){return x;} float getY(){return 12;}
 }
 static class KeyEvent {
    static final int KEYCODE_DPAD_CENTER=23,KEYCODE_ENTER=66,KEYCODE_SPACE=62,KEYCODE_NUMPAD_ENTER=160,ACTION_DOWN=0,ACTION_UP=1;
    int a,k;int getKeyCode(){return k;}boolean cancel;KeyEvent(int a,boolean c){this.a=a;cancel=c;}
    boolean isCanceled(){return cancel;}int getAction(){return a;}int getRepeatCount(){return 0;}
 }
 static class ViewConfiguration {static ViewConfiguration get(Object c){return new ViewConfiguration();}int getScaledTouchSlop(){return 8;}}
 static class View {
    interface OnTouchListener {boolean onTouch(View v,MotionEvent e);}
    interface OnKeyListener {boolean onKey(View v,int k,KeyEvent e);}
    OnTouchListener touch;OnKeyListener key;boolean pressed,posted;
    void setOnTouchListener(OnTouchListener l){touch=l;} void setOnKeyListener(OnKeyListener l){key=l;}
    Object getContext(){return this;}
    // Simplified API 27: enabled listener first, in-bounds tap posts click, key up clicks inline.
    void event(int a,int x){
        if(!enabled)return;
        if(touch!=null&&touch.onTouch(this,new MotionEvent(a,x)))return;
        if(a==0)pressed=true;if(a==3||a==2&&x>108)pressed=false;
        if(a==1&&pressed){posted=true;pressed=false;}
    }
    void flush(){if(posted){posted=false;performClick();}}
    void confirm(int k,int a,boolean cancel){
        KeyEvent e=new KeyEvent(a,cancel);e.k=k;dispatchKeyEvent(e);
    }
    public boolean dispatchKeyEvent(KeyEvent e){
        if(!enabled)return true;
        if(key!=null&&key.onKey(this,e.k,e))return true;
        if(e.a==0)pressed=true;
        else if(pressed){pressed=false;if(!e.cancel)performClick();}
        return true;
    }
    Runnable load; boolean enabled=true,attached=true; String desc; java.util.function.Consumer<View> click;
    public boolean performClick(){if(click!=null)click.accept(this);return click!=null;}
    void setTag(Object r){load=(Runnable)r;}
    void setOnClickListener(java.util.function.Consumer<View> c){click=c;}
    boolean isEnabled(){return enabled;} boolean isAttachedToWindow(){return attached;}
    void setEnabled(boolean b){enabled=b;} void setContentDescription(String s){desc=s;}
 }
 static class SwSwitch extends View {
    '''+section('interface OnChange {','private final Paint paint')+'''
    SwSwitch(Object c,int i){} void invalidate(){} void setAlpha(float f){} void setChecked(boolean b){checked=b;}
    '''+section('void setOnChange(OnChange','/** 仅改变外观')+section('void setLabel(String text)','@Override protected void onDetached').replace('android.text.TextUtils.equals','java.util.Objects.equals')+section('@Override public boolean dispatchKeyEvent(', '@Override protected void onDraw')+'''
 }
 static class Toast {static int count,LENGTH_SHORT; static Toast makeText(Object a,String b,int c){return new Toast();}void show(){count++;}}
 boolean finishing,dead; boolean isFinishing(){return finishing;} boolean isDestroyed(){return dead;}
 int dp(int x){return x;} void addRipple(View v){}
 Feature wallpaperToggle=new Feature();
 static class WallpaperActivity {
   static Runnable confirm;
   static void confirmTakeover(MainActivity a,Runnable r){assert confirm==null;confirm=r;}
 }
 int writes; ToggleState target;
 void applyAndToggle(Feature f,ToggleState t,boolean[] busy,ToggleState[] current,Runnable refresh,Runnable after){
    writes++;target=t;current[0]=t;busy[0]=false;refresh.run();
 }
 '''+section('private View buildPill(', '/** 执行切换')+section('private void bindWholeCardToggle(', '/** 入口行')+'''
 static class Context {}
 Context getApplicationContext(){return new Context();}
 static class BackKeyPrefs {
    static boolean hidden;
    static boolean isEnabled(Object c){return true;} static boolean isBallHidden(Object c){return hidden;}
 }
 static class BackKeyService {
    static int starts; static boolean isWindowAttached(){return false;} static boolean displayFailed(){return !BackKeyPrefs.hidden;}
    static boolean start(Context c){starts++;return true;}
 }
 static class TextView {void setText(String s){}}
 java.util.concurrent.Executor toggleExecutor=Runnable::run;
 static class Handler {void post(Runnable r){r.run();}} Handler mainHandler=new Handler();
 Feature swFeature(List<Feature> sys,String title){return f;} int SW_ORANGE;
 void special(boolean hide){
    BackKeyPrefs.hidden=hide;BackKeyService.starts=0;
    View row=new View();String title="模拟";List<Feature> sys=null;TextView value=new TextView();Runnable sync=()->{};
    '''+section('final boolean[] hidden = {false};','LinearLayout row = swGroupRowBase')+'''
    hidden[0]=hide;
    '''+section('guardRetryInput(row, pill);', 'return row;')+'''
    f.reads.clear();((SwSwitch)pill).load.run();row.event(0,12);f.reply(0,ToggleState.ON);row.event(1,12);row.flush();
    System.out.println("BackKey hidden="+hide+" starts="+BackKeyService.starts+" writes="+writes);
    assert BackKeyService.starts==0&&writes==0;
    ((SwSwitch)pill).load.run();f.reply(1,ToggleState.UNKNOWN);f.reads.clear();
    chord(row,(SwSwitch)pill);assert BackKeyService.starts==0;
    row.performClick();row.performClick();assert f.reads.size()==1&&BackKeyService.starts==0&&writes==0;
    f.reply(0,ToggleState.UNKNOWN);row.performClick();assert f.reads.size()==2&&BackKeyService.starts==0&&writes==0;
    f.reply(1,ToggleState.ON);row.performClick();assert BackKeyService.starts==1&&writes==0;
    pill.performClick();assert writes==1&&target==ToggleState.OFF;
 }
 Feature f=new Feature(); View card=new View(); boolean[] pending={false};
 SwSwitch sw=(SwSwitch)buildPill(f,0,null,pending);
 MainActivity(){bindWholeCardToggle(card,sw,"测试");}
 void check(ToggleState state){
    assert sw.enabled&&!pending[0];assert sw.checked==(state==ToggleState.ON);
    assert state==ToggleState.UNKNOWN?"?".equals(sw.label)&&sw.desc.contains("点击重试"):sw.label==null;
 }
 void trial(int initial,boolean forward,ToggleState result){
    if(initial>0)sw.load.run();if(initial==1)f.reply(0,ToggleState.UNKNOWN);
    check(ToggleState.UNKNOWN); int base=f.reads.size(),toasts=Toast.count;
    (forward?card:sw).performClick();assert pending[0]&&!sw.enabled;
    for(int i=0;i<10;i++){card.performClick();sw.performClick();}
    assert f.reads.size()==base+1&&writes==0;
    if(initial==2)f.reply(0,ToggleState.ON);
    assert !sw.enabled;
    f.reply(base,result);if(initial==3)f.reply(0,ToggleState.OFF);
    assert writes==0;check(result);
    assert Toast.count-toasts==(result==ToggleState.UNKNOWN?1:0);
    if(result==ToggleState.UNKNOWN){sw.performClick();f.reply(base+1,ToggleState.ON);check(ToggleState.ON);assert writes==0;return;}
    sw.load.run();card.performClick();assert writes==1&&target!=result;
    f.reply(base+1,result);check(target);
 }
 void race(boolean forward,int mode,ToggleState resolved){
    View v=forward?card:sw;sw.load.run();
    if(mode<2){v.event(0,12);if(mode==1)v.event(1,12);f.reply(0,resolved);if(mode==0)v.event(1,12);v.flush();}
    else {v.confirm(mode,0,false);f.reply(0,resolved);v.confirm(mode,1,false);}
    System.out.println("card="+forward+" mode="+mode+" result="+resolved+" writes="+writes);
    if(mode==1){assert pending[0]&&f.reads.size()==2;f.reply(1,resolved);}
    assert writes==0;check(resolved);
    if(mode<2){v.event(0,12);v.event(1,12);v.flush();}else{v.confirm(mode,0,false);v.confirm(mode,1,false);}
    assert writes==1&&target!=resolved;
 }
 void cancel(boolean forward,int mode){
    View v=forward?card:sw;
    if(mode==4){v.confirm(66,0,false);v.confirm(66,1,true);}
    else {v.event(0,12);v.event(mode,120);if(mode!=3)v.event(1,12);v.flush();}
    assert f.reads.isEmpty()&&writes==0;
    if(mode==4){v.confirm(66,0,false);v.confirm(66,1,false);}
    else {v.event(0,12);v.event(1,12);v.flush();}
    assert f.reads.size()==1&&writes==0;
 }
 void chord(View v,SwSwitch pill){
    pill.load.run();v.confirm(66,0,false);f.reply(0,ToggleState.ON);
    v.confirm(62,0,false);v.confirm(66,1,false);v.confirm(62,1,true);
    assert writes==0&&f.reads.size()==1;
    pill.load.run();f.reply(1,ToggleState.UNKNOWN);f.reads.clear();
 }
 void confirmWallpaper(){
    SwSwitch pill=(SwSwitch)buildPill(wallpaperToggle,0,null,new boolean[]{false});
    pill.load.run();wallpaperToggle.reply(0,ToggleState.OFF);
    pill.performClick();assert writes==0 && !pill.checked && WallpaperActivity.confirm!=null;
    WallpaperActivity.confirm=null; // cancel: no controller callback
    pill.performClick();Runnable go=WallpaperActivity.confirm;WallpaperActivity.confirm=null;go.run();
    assert writes==1 && target==ToggleState.ON && pill.checked;
    pill.performClick();assert writes==2 && target==ToggleState.OFF && WallpaperActivity.confirm==null;
    pill.performClick();go=WallpaperActivity.confirm;WallpaperActivity.confirm=null;
    pill.attached=false;go.run();assert writes==2;
 }
 public static void main(String[] args){
    new MainActivity().confirmWallpaper();
    MainActivity c=new MainActivity();c.chord(c.sw,c.sw);c.chord(c.card,c.sw);
    for(boolean card:new boolean[]{true,false}){
        for(int mode:new int[]{0,1,23,66,62,160})for(ToggleState st:new ToggleState[]{ToggleState.ON,ToggleState.OFF})
            new MainActivity().race(card,mode,st);
        for(int mode:new int[]{2,3,4,5})new MainActivity().cancel(card,mode);
    }
    MainActivity d=new MainActivity();d.sw.performClick();d.sw.confirm(66,0,false);
    d.f.reply(0,ToggleState.ON);d.sw.confirm(62,0,false);d.sw.confirm(66,1,false);d.sw.confirm(62,1,true);
    assert d.writes==0&&d.f.reads.size()==1;
    MainActivity b=new MainActivity();b.sw.performClick();
    b.card.event(0,12);b.card.confirm(66,0,false);b.f.reply(0,ToggleState.OFF);
    b.card.event(1,12);b.card.flush();b.card.confirm(66,1,false);
    assert b.writes==0&&b.f.reads.size()==1;
    for(int i=0;i<4;i++)for(boolean card:new boolean[]{true,false})for(ToggleState st:ToggleState.values())
        new MainActivity().trial(i,card,st);
    MainActivity a=new MainActivity();a.sw.performClick();a.sw.load.run();a.f.reply(1,ToggleState.ON);
    a.f.reply(0,ToggleState.OFF);a.check(ToggleState.ON);assert a.writes==0;
    a=new MainActivity();a.f.immediate=ToggleState.OFF;a.sw.performClick();a.check(ToggleState.OFF);assert a.writes==0;
    for(boolean finish:new boolean[]{true,false}){
        a=new MainActivity();a.card.performClick();a.finishing=finish;a.dead=!finish;a.f.reply(0,ToggleState.ON);
        assert !a.sw.enabled&&a.writes==0;
    }
    a=new MainActivity();a.pending[0]=true;a.sw.load.run();a.card.performClick();assert a.f.reads.isEmpty()&&a.writes==0;
    new MainActivity().special(true);new MainActivity().special(false);
    System.out.println("PASS pill: BackKey hidden/failed, 24 cold/failed/delayed x direct/card x result; resume, inline, lifecycle and shared busy");
 }
}
'''
with TemporaryDirectory() as t:
    p=Path(t)/'MainActivity.java';p.write_text(code)
    run(['javac','--release','8','-encoding','UTF-8',str(p)],check=True)
    run(['java','-ea','-cp',t,'MainActivity'],check=True)

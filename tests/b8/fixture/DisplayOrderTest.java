import android.content.Context;import android.provider.Settings;import android.os.Handler;
import com.aion.assistant.display.DisplayController;
import java.nio.file.*;import java.util.*;import java.util.concurrent.*;import java.lang.reflect.*;
public class DisplayOrderTest {
 static final Context C=new Context();static int pass;static boolean adapted;static Path D=Settings.dir();
 static final String R="accelerometer_rotation",U="user_rotation",M="screen_brightness_mode",V="screen_brightness",T="screen_off_timeout";
 interface Op {void run(DisplayController.ResultCallback c);}
 static class Result implements DisplayController.ResultCallback {Boolean ok;int calls;String thread;public void onResult(boolean b){ok=b;calls++;thread=Thread.currentThread().getName();Settings.event("callback "+b);}}
 static void check(boolean b,String n){if(!b)throw new AssertionError(n+"\nEVENTS:\n"+events());java.lang.System.out.println("PASS "+(++pass)+" "+n);}
 static String events(){try{return Files.readString(D.resolve("events"));}catch(Exception e){return "";}}
 static void touch(String f)throws Exception{Files.writeString(D.resolve(f),"");}
 static void reset()throws Exception{idle();Handler.drain();Settings.System.reset();for(String f:new String[]{"gate-key","entered","release","shell-fail","late-mode","events"})Files.deleteIfExists(D.resolve(f));Settings.seed(R,"0");Settings.seed(U,"0");Settings.seed(M,"1");Settings.seed(V,"77");Settings.seed(T,"60000");}
 static ExecutorService executor()throws Exception{Field f=DisplayController.class.getDeclaredField("sShellExecutor");f.setAccessible(true);ExecutorService e=(ExecutorService)f.get(null);if(e==null){Method m=DisplayController.class.getDeclaredMethod("shellExecutor");m.setAccessible(true);e=(ExecutorService)m.invoke(null);}return e;}
 static void idle()throws Exception{executor().submit(()->{}).get(10,TimeUnit.SECONDS);}
 static void waitFile(String f)throws Exception{long end=java.lang.System.nanoTime()+TimeUnit.SECONDS.toNanos(7);while(!Files.exists(D.resolve(f))){if(java.lang.System.nanoTime()>end)throw new AssertionError("missing barrier "+f+"\n"+events());Thread.sleep(3);}}
 static int val(String k)throws Exception{return Integer.parseInt(Settings.read(k));}
 static void good(Result r,String n){check(Boolean.TRUE.equals(r.ok)&&r.calls==1&&"main".equals(r.thread),n+" exactly one true main callback");}
 static void no(Result r,String n){check(Boolean.FALSE.equals(r.ok)&&r.calls==1&&"main".equals(r.thread),n+" exactly one false main callback");}
 static Result call(Op op)throws Exception{Result r=new Result();op.run(r);idle();Handler.drain();return r;}
 static void normalTests()throws Exception{
  reset();Result r=new Result();DisplayController.setAutoRotateEnabled(C,true,r);idle();check(r.calls==0&&Handler.queue.size()==1,"worker verifies before queued main callback");check(val(R)==1&&events().contains("strict "+R+" @aion-display-shell"),"full original class strict readback occurs on worker");Handler.drain();good(r,"autoRotate direct");
  reset();good(call(c->DisplayController.setUserRotationLocked(C,-1,c)),"rotation direct normalized");check(val(R)==0&&val(U)==3,"rotation verifies both keys");
  reset();good(call(c->DisplayController.setAutoBrightnessEnabled(C,false,c)),"autoBrightness direct");check(val(M)==0,"manual mode direct persisted");
  reset();good(call(c->DisplayController.setManualBrightness(C,999,c)),"manualBrightness direct clamped");check(val(M)==0&&val(V)==255,"manual transaction sets mode and clamps value");
  reset();good(call(c->DisplayController.setScreenOffTimeout(C,30000,c)),"timeout direct");check(val(T)==30000,"timeout direct persisted");
  Op[] ops={c->DisplayController.setAutoRotateEnabled(C,true,c),c->DisplayController.setUserRotationLocked(C,2,c),c->DisplayController.setAutoBrightnessEnabled(C,false,c),c->DisplayController.setManualBrightness(C,90,c),c->DisplayController.setScreenOffTimeout(C,45000,c)};
  String[] keys={R,U,M,V,T};String[] names={"rotate","rotation second key","auto brightness","manual brightness second key","screen timeout"};
  for(int i=0;i<ops.length;i++){reset();Settings.System.strictFail.add(keys[i]);no(call(ops[i]),names[i]+" strict read failure");}
  reset();Settings.System.strictFail.add(R);no(call(c->DisplayController.setUserRotationLocked(C,2,c)),"rotation first key read failure");
  reset();Settings.System.strictFail.add(M);no(call(c->DisplayController.setManualBrightness(C,90,c)),"manual mode first key read failure");
  for(int i=0;i<ops.length;i++){reset();Settings.System.mismatch.add(keys[i]);no(call(ops[i]),names[i]+" apparent write success mismatching readback");}
  reset();no(call(c->DisplayController.setScreenOffTimeout(C,0,c)),"invalid timeout");
  Result n=new Result();DisplayController.setAutoRotateEnabled(null,true,n);no(n,"null context");
  reset();DisplayController.setAutoRotateEnabled(C,true,null);idle();Handler.drain();check(val(R)==1,"null external callback still applies and verifies without throwing");
 }
 static void race(String name,Op a,Op b,String gate,String[] fails,String[] finalKeys,int[] finalValues)throws Exception {
  reset();for(String f:fails)Settings.System.failOnce.add(f);Files.writeString(D.resolve("gate-key"),gate);Result ra=new Result(),rb=new Result();a.run(ra);waitFile("entered");String before=events();b.run(rb);check(ra.calls==0&&rb.calls==0&&events().equals(before),name+" B queued while A fallback blocked; no B direct write");touch("release");idle();check(ra.calls==0&&rb.calls==0,"callbacks kept on main queue: "+name);Handler.drain();good(ra,name+" A");good(rb,name+" B");for(int i=0;i<finalKeys.length;i++)check(val(finalKeys[i])==finalValues[i],name+" final "+finalKeys[i]+" is B");String e=events();int shell=e.lastIndexOf("shell-write ");int strict=e.indexOf("strict ",shell);int nextDirect=e.indexOf("direct ",strict);check(shell>=0&&strict>shell&&nextDirect>strict,name+" A fallback then A readback before B write");Files.writeString(D.resolve("case-"+name+".events"),e);
 }
 static void fallbackTests()throws Exception{
  race("autorotate",c->DisplayController.setAutoRotateEnabled(C,true,c),c->DisplayController.setAutoRotateEnabled(C,false,c),R,new String[]{R},new String[]{R},new int[]{0});
  race("rotation-two-keys",c->DisplayController.setUserRotationLocked(C,1,c),c->DisplayController.setUserRotationLocked(C,2,c),R,new String[]{R,U},new String[]{R,U},new int[]{0,2});
  race("manual-then-auto",c->DisplayController.setManualBrightness(C,100,c),c->DisplayController.setAutoBrightnessEnabled(C,true,c),M,new String[]{M,V},new String[]{M,V},new int[]{1,100});
  race("auto-then-manual",c->DisplayController.setAutoBrightnessEnabled(C,false,c),c->DisplayController.setManualBrightness(C,110,c),M,new String[]{M},new String[]{M,V},new int[]{0,110});
  race("timeout",c->DisplayController.setScreenOffTimeout(C,30000,c),c->DisplayController.setScreenOffTimeout(C,45000,c),T,new String[]{T},new String[]{T},new int[]{45000});
  reset();Settings.System.failOnce.add(T);Settings.System.strictFail.add(T);no(call(c->DisplayController.setScreenOffTimeout(C,30000,c)),"fallback exit0 but strict read fails");
  reset();Settings.System.failOnce.add(T);touch("shell-fail");no(call(c->DisplayController.setScreenOffTimeout(C,30000,c)),"fallback nonzero cannot succeed");
 }
 static void timeoutResidual()throws Exception {
  reset();Settings.System.failOnce.add(T);touch("late-mode");Files.writeString(D.resolve("gate-key"),T);Result a=new Result(),b=new Result();DisplayController.setScreenOffTimeout(C,30000,a);waitFile("entered");DisplayController.setScreenOffTimeout(C,45000,b);idle();Handler.drain();no(a,"timed out A");good(b,"B after timed out A");check(val(T)==45000,"B initially committed after timeout");touch("release");long end=java.lang.System.nanoTime()+TimeUnit.SECONDS.toNanos(4);while(val(T)!=30000&&java.lang.System.nanoTime()<end)Thread.sleep(5);boolean stale=val(T)==30000;Files.writeString(D.resolve("timeout-residual.events"),events());java.lang.System.out.println("TIMEOUT_RESIDUAL_STALE_WRITE="+stale+" FINAL="+val(T)+" A=false B="+b.ok);check(stale,"counterexample reproduced: unconfirmed timed-out fallback may overwrite B");
 }
 public static void main(String[] args)throws Exception{adapted=args.length>0;Files.createDirectories(D);normalTests();if(adapted){fallbackTests();timeoutResidual();}java.lang.System.out.println("TOTAL_PASS="+pass+" MODE="+(adapted?"full-class single-path adapter; real child shell; file-backed API stubs":"byte-identical full production class; API stubs"));}
}

import android.content.*;import android.provider.Settings;import android.os.Handler;
import com.aion.assistant.display.DisplayController;import com.aion.assistant.boottask.*;
import java.nio.file.*;import java.util.*;import java.lang.reflect.*;
public class B8Test extends DisplayOrderTest {
 static final String P="settings_shell_pending_v1";
 static Op[] ops={c->DisplayController.setAutoRotateEnabled(C,true,c),c->DisplayController.setUserRotationLocked(C,2,c),c->DisplayController.setAutoBrightnessEnabled(C,false,c),c->DisplayController.setManualBrightness(C,90,c),c->DisplayController.setScreenOffTimeout(C,45000,c)};
 static String[] keys={R,U,M,V,T};
 static void resetAll()throws Exception{reset();SharedPreferences.INSTANCE.reset();Settings.Global.reset();Settings.seed("global_policy_control","");Control.reset();Field f=DisplayController.class.getDeclaredField("sSettingsQuarantined");f.setAccessible(true);f.set(null,false);}
 static void evidence(String name)throws Exception{Files.writeString(D.resolve(name+".events"),events());}
 static void absentWrites(String before,int calls,int gw,String name){String now=events().substring(before.length());check(!now.contains("direct ")&&Control.calls()==calls&&Settings.Global.writes==gw,name+" no System/Global direct or fallback");}
 static void blockedAll(String name)throws Exception{String before=events();int calls=Control.calls(),gw=Settings.Global.writes;for(int i=0;i<ops.length;i++)no(call(ops[i]),name+" five gate "+i);no(call(c->DisplayController.exitAllImmersive(C,c)),name+" emergency gate");absentWrites(before,calls,gw,name);}
 static void raceNew(String name,Op a,Op b,String[] fail,String[] finalKeys,int[] values)throws Exception{
  resetAll();for(String k:fail)Settings.System.failOnce.add(k);Control.mode("block");Result ra=new Result(),rb=new Result();a.run(ra);Control.entered();String before=events();b.run(rb);Thread.sleep(35);check(events().equals(before),name+" B cannot direct-write while A fallback blocked");check(SharedPreferences.INSTANCE.durable(P),name+" pending durable before fallback");Control.release();idle();check(ra.calls==0&&rb.calls==0,name+" callbacks deferred to main");Handler.drain();good(ra,name+" A");good(rb,name+" B");for(int i=0;i<values.length;i++)check(val(finalKeys[i])==values[i],name+" final "+finalKeys[i]);String e=events();int sh=e.lastIndexOf("shell-write "),rd=e.indexOf("strict ",sh),dr=e.indexOf("direct ",rd);check(sh>=0&&rd>sh&&dr>rd,name+" fallback then strict read then B direct");check(!SharedPreferences.INSTANCE.durable(P),name+" safe cleanup clears pending");evidence(name);
 }
 static void suite()throws Exception{
  resetAll();normalTests();
  for(int i=0;i<ops.length;i++){resetAll();Settings.System.failOnce.add(keys[i]);good(call(ops[i]),"full-class fallback "+i);check(Control.calls()==1,"one fallback "+i);check(!SharedPreferences.INSTANCE.durable(P),"normal clear "+i);}
  raceNew("rotate",c->DisplayController.setAutoRotateEnabled(C,true,c),c->DisplayController.setAutoRotateEnabled(C,false,c),new String[]{R},new String[]{R},new int[]{0});
  raceNew("rotation",c->DisplayController.setUserRotationLocked(C,1,c),c->DisplayController.setUserRotationLocked(C,2,c),new String[]{R,U},new String[]{R,U},new int[]{0,2});
  raceNew("manual-auto",c->DisplayController.setManualBrightness(C,100,c),c->DisplayController.setAutoBrightnessEnabled(C,true,c),new String[]{M,V},new String[]{M,V},new int[]{1,100});
  raceNew("auto-manual",c->DisplayController.setAutoBrightnessEnabled(C,false,c),c->DisplayController.setManualBrightness(C,110,c),new String[]{M},new String[]{M,V},new int[]{0,110});
  raceNew("timeout-order",c->DisplayController.setScreenOffTimeout(C,30000,c),c->DisplayController.setScreenOffTimeout(C,45000,c),new String[]{T},new String[]{T},new int[]{45000});
  for(int i=0;i<ops.length;i++){resetAll();Settings.System.failOnce.add(keys[i]);Settings.System.strictFail.add(keys[i]);no(call(ops[i]),"fallback strict read failure "+i);}
  resetAll();Settings.System.failOnce.add(T);Control.mode("nonzero");no(call(c->DisplayController.setScreenOffTimeout(C,30000,c)),"nonzero fallback false");check(!SharedPreferences.INSTANCE.durable(P),"nonzero safe cleanup clears pending");
  resetAll();Settings.System.failOnce.add(T);Control.mode("timeout");no(call(c->DisplayController.setScreenOffTimeout(C,30000,c)),"cleaned timeout A false");check(!SharedPreferences.INSTANCE.durable(P),"cleaned timeout clears pending");Control.mode("normal");good(call(c->DisplayController.setScreenOffTimeout(C,45000,c)),"cleaned timeout permits B");check(val(T)==45000,"cleaned timeout final B");evidence("cleaned-timeout");
  for(int i=0;i<ops.length;i++){resetAll();Settings.System.failOnce.add(keys[i]);ops[i].run(null);idle();Handler.drain();check(Control.calls()==1&&events().contains("strict "+keys[i]),"null external callback fallback still verifies "+i);}
  globalTests();
 }
 static void globalTests()throws Exception{
  resetAll();Settings.seed("global_policy_control","immersive.full=*,-com.aion.assistant");good(call(c->DisplayController.exitAllImmersive(C,c)),"emergency direct");check(DisplayController.isAllImmersiveOff(C),"emergency strict postcondition");
  resetAll();Settings.Global.failWrite=true;good(call(c->DisplayController.enableGlobalImmersive(C,c)),"Global fallback enable");check(Control.calls()==1&&Settings.read("global_policy_control").contains("immersive.full="),"Global fallback writes target");
  resetAll();Settings.Global.failRead=true;no(call(c->DisplayController.exitAllImmersive(C,c)),"Global unknown thrown read cannot succeed");check(!DisplayController.isAllImmersiveOff(C),"Global emergency unknown strict check false");
  resetAll();Settings.seed("global_policy_control","immersive.full=*");Settings.Global.mismatch=true;no(call(c->DisplayController.exitAllImmersive(C,c)),"Global mismatch false");
  resetAll();Settings.Global.failWrite=true;Control.mode("block");Result a=new Result(),b=new Result();DisplayController.enableGlobalImmersive(C,a);Control.entered();String before=events();DisplayController.exitAllImmersive(C,b);Thread.sleep(35);check(Settings.Global.writes==1&&Control.calls()==1,"emergency waits behind Global A fallback");Settings.Global.failWrite=false;Control.release();idle();Handler.drain();good(a,"Global A normal");good(b,"Global emergency B after A");check(DisplayController.isAllImmersiveOff(C),"Global B final off");evidence("global-order");
  resetAll();Settings.System.failOnce.add(T);Control.mode("block");a=new Result();b=new Result();DisplayController.setScreenOffTimeout(C,30000,a);Control.entered();DisplayController.exitAllImmersive(C,b);Thread.sleep(35);check(Settings.Global.writes==0,"System fallback blocks Global direct");Control.release();idle();Handler.drain();good(a,"System cross-queue A");good(b,"Global cross-queue B");
  resetAll();Settings.Global.failWrite=true;Control.mode("unknown");no(call(c->DisplayController.enableGlobalImmersive(C,c)),"Global UNKNOWN A false");check(SharedPreferences.INSTANCE.durable(P),"Global UNKNOWN retains pending");blockedAll("Global UNKNOWN");evidence("global-unknown");
 }
 static void unknown(String mode)throws Exception{resetAll();Settings.System.failOnce.add(T);Control.mode(mode);no(call(c->DisplayController.setScreenOffTimeout(C,30000,c)),mode+" A false");check(SharedPreferences.INSTANCE.durable(P),mode+" retains durable pending");blockedAll(mode);check(val(T)==60000,mode+" B never changed state");evidence(mode);}
 static void commitFailure(int n)throws Exception{resetAll();SharedPreferences.failCommit=n;Settings.System.failOnce.add(T);no(call(c->DisplayController.setScreenOffTimeout(C,30000,c)),"commit failure "+n+" A false");check(Control.calls()==(n==1?0:1),"commit failure "+n+" fallback starts only after successful first commit");check(SharedPreferences.INSTANCE.durable(P)==(n==2),"commit failure "+n+" durable state conservative");blockedAll("commit failure "+n);evidence("commit-fail-"+n);}
 static void diagnostic()throws Exception{
  resetAll();String fallback="设置失败（权限不足？）";
  check(fallback.equals(DisplayController.settingsFailureMessage(C,fallback)),"normal failure keeps original message");
  Settings.System.failOnce.add(T);Control.mode("unknown");no(call(c->DisplayController.setScreenOffTimeout(C,30000,c)),"diagnostic setup enters quarantine");
  int commits=SharedPreferences.commits,calls=Control.calls(),writes=Settings.System.writes;
  String d=DisplayController.settingsQuarantineDiagnostic(C);check(d.contains("pending")&&d.contains("写入或清理尚未确认"),"diagnostic reports durable pending reason");
  String message=DisplayController.settingsFailureMessage(C,fallback);
  check(message.contains("pending")&&message.contains("写入或清理尚未确认")&&!message.contains("权限不足"),"failure shows quarantine instead of permission guess");
  check(SharedPreferences.commits==commits&&Control.calls()==calls&&Settings.System.writes==writes,"diagnostic performs no commit, shell or settings write");blockedAll("diagnostic leaves quarantine locked");evidence("diagnostic");
 }
 static void prefsUnknown()throws Exception{resetAll();SharedPreferences.failRead=true;blockedAll("unknown prefs read");evidence("prefs-unknown");}
 public static void main(String[] args)throws Exception{Files.createDirectories(D);switch(args[0]){case "suite":suite();break;case "unknown":unknown("unknown");break;case "throw":unknown("throw");break;case "commit-start":commitFailure(1);break;case "commit-clear":commitFailure(2);break;case "prefs-unknown":prefsUnknown();break;case "diagnostic":diagnostic();break;case "boot-quarantine":resetAll();Control.quarantine();blockedAll("Boot quarantine");break;case "rebuild-write":unknown("unknown");break;case "rebuild-read":check(SharedPreferences.INSTANCE.durable(P),"new JVM reads durable pending");check(!BootTaskExecutor.isShellQuarantined(),"new JVM OwnedShell in-memory latch reset");blockedAll("process rebuilt");evidence("rebuild-read");break;default:throw new IllegalArgumentException(args[0]);}java.lang.System.out.println("ASSERTIONS_PASS="+pass+" CASE="+args[0]);}
}

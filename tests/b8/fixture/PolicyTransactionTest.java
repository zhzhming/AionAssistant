import android.provider.Settings;import android.content.*;import android.os.Handler;import com.aion.assistant.display.DisplayController;import com.aion.assistant.boottask.Control;import java.nio.file.*;
/** Current full-class policy transactions, no extracted business model. */
public class PolicyTransactionTest extends B8Test {
 static Op[] policies={c->DisplayController.enableGlobalImmersive(C,c),c->DisplayController.disableGlobalImmersive(C,c),c->DisplayController.exitAllImmersive(C,c),c->DisplayController.restorePolicyControl(C,c)};
 public static void main(String[] args)throws Exception{
  Files.createDirectories(D);
  for(int i=0;i<policies.length;i++){
   resetAll();Settings.Global.failRead=true;String before=events();no(call(policies[i]),"policy unknown read "+i);check(Settings.Global.writes==0&&Control.calls()==0,"unknown read never writes policy "+i);
   resetAll();Settings.System.failOnce.add(T);Control.mode("unknown");no(call(c->DisplayController.setScreenOffTimeout(C,30000,c)),"quarantine trigger "+i);before=events();no(call(policies[i]),"policy quarantined "+i);absentWrites(before,Control.calls(),Settings.Global.writes,"quarantine policy "+i);
  }
  resetAll();Settings.seed("global_policy_control","custom.rule=keep");Settings.Global.failWrite=true;Control.mode("block");Result a=new Result(),b=new Result();DisplayController.enableGlobalImmersive(C,a);Control.entered();String before=events();DisplayController.disableGlobalImmersive(C,b);Thread.sleep(35);check(events().equals(before),"disable reads only after prior enable transaction");Settings.Global.failWrite=false;Control.release();idle();Handler.drain();good(a,"ordered enable");good(b,"ordered disable");check(Settings.read("global_policy_control").equals("custom.rule=keep"),"disable restores backup from latest ordered enable");
  resetAll();Settings.seed("global_policy_control","custom.rule=keep");Settings.System.failOnce.add(T);Control.mode("block");a=new Result();b=new Result();DisplayController.setScreenOffTimeout(C,30000,a);Control.entered();before=events();DisplayController.enableGlobalImmersive(C,b);Thread.sleep(35);check(events().equals(before),"enable defers policy read and backup behind older System");Control.release();idle();Handler.drain();good(a,"System first");good(b,"policy after System");check(DisplayController.readPolicyBackup(C).equals("custom.rule=keep"),"backup contains strict observed policy");
  java.lang.System.out.println("ASSERTIONS_PASS="+pass+" CASE=policies");
 }
}

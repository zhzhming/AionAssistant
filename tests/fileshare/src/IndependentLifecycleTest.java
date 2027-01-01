import com.aion.assistant.fileshare.*;
import com.aion.assistant.fileshare.FileShareServer.Plan;
import com.aion.assistant.fileshare.FileShareServer.Outcome;
import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.*;

public class IndependentLifecycleTest {
 static int checks;
 static void check(boolean b,String s) { if(!b) throw new AssertionError(s); checks++; System.out.println("PASS "+s); }
 static Object field(Object o,String n) throws Exception { Field f=FileShareService.class.getDeclaredField(n); f.setAccessible(true); return f.get(o); }
 static Thread worker(FileShareService s) throws Exception { return (Thread)field(s,"serverThread"); }
 static void join(FileShareService s) throws Exception { Thread t=worker(s); t.join(3000); check(!t.isAlive(),"worker terminated"); }
 static void entered(Plan p) throws Exception { check(p.entered.await(3,TimeUnit.SECONDS),"candidate start entered"); }
 static FileShareService create(Plan p) { FileShareServer.plans.add(p); FileShareService s=new FileShareService(); s.onCreate(); return s; }
 static FileShareService running() throws Exception { FileShareService s=create(new Plan(Outcome.SUCCESS,false)); join(s); check("RUNNING".equals(FileShareService.getRuntimeState()),"current RUNNING"); return s; }
 static void state(String s) { check(s.equals(FileShareService.getRuntimeState()),"state remains "+s); }
 static void identity(FileShareService b,FileShareServer bs,char[] pin) throws Exception {
  state("RUNNING"); check(Arrays.equals(pin,bs.pinProvider.getPinSnapshot().toCharArray()),"B server provider exposes current PIN snapshot");
  check(field(b,"server")==bs && bs.running,"B published server unchanged and running");
  check(bs.stopCalls.get()==0,"B server never stopped");
  check(b.stopSelfCalls.get()==0,"B stopSelf never called");
  check(field(null,"currentInstance")==b,"B still current instance");
  check(FileShareService.getCurrentPin()!=pin,"UI receives a defensive PIN snapshot copy");
 }
 static void stale(Outcome outcome,boolean destroyFirst,boolean ctorGate,boolean stopThrows) throws Exception {
  Plan p=new Plan(outcome,!ctorGate,ctorGate); p.stopThrows=stopThrows;
  FileShareService a=create(p);
  if(ctorGate) check(p.ctorEntered.await(3,TimeUnit.SECONDS),"A constructor paused after PIN capture"); else entered(p);
  String ap=(String)field(a,"pinSnapshot"); check(FileShareService.getCurrentPin()==null,"UI hides PIN before listening is confirmed"); check(Arrays.equals(ap.toCharArray(),p.instance.pinProvider.getPinSnapshot().toCharArray()),"A server provider retains its private startup PIN snapshot");
  if(destroyFirst) { a.onDestroy(); state("STOPPED"); check(FileShareService.getCurrentPin()==null,"A destruction clears own PIN"); }
  FileShareService b=running(); char[] bp=FileShareService.getCurrentPin(); char[] snapshot=bp.clone();
  FileShareServer bs=(FileShareServer)field(b,"server");
  char[] bpAgain=FileShareService.getCurrentPin();
  check(bp!=bpAgain && Arrays.equals(bp,bpAgain),"UI receives defensive PIN arrays with stable content");
  if(!destroyFirst) { a.onDestroy(); identity(b,bs,bp); check(a.foregroundStops.get()==1,"old foreground detach invoked once"); }
  int logs=FileSharePrefs.logs.size();
  p.release.countDown(); p.ctorRelease.countDown(); join(a);
  check(Arrays.equals(snapshot,bs.pinProvider.getPinSnapshot().toCharArray()),"late A does not mutate B PIN snapshot");
  check(a.stopSelfCalls.get()==0,"stale A stopSelf never called");
  check(field(a,"server")==null,"A did not publish stale candidate");
  check(!p.instance.running && p.instance.stopCalls.get()==1,"unpublished A candidate closed exactly once");
  check(FileSharePrefs.logs.size()==logs,"stale A publishes no service success/failure log");
  b.onDestroy(); state("STOPPED"); check(FileShareService.getCurrentPin()==null,"B destruction invalidates current PIN");
 }
 static void supersededNoDestroy(Outcome outcome) throws Exception {
  Plan p=new Plan(outcome,true); FileShareService a=create(p); entered(p);
  FileShareService b=running(); char[] bp=FileShareService.getCurrentPin(); FileShareServer bs=(FileShareServer)field(b,"server");
  p.release.countDown(); join(a); identity(b,bs,bp);
  check(a.stopSelfCalls.get()==0,"superseded live A cannot stop component");
  check(p.instance.stopCalls.get()==1,"superseded live A candidate closed");
  a.onDestroy(); identity(b,bs,bp); b.onDestroy();
 }
 static void alreadyRunningOldDestroy() throws Exception {
  FileShareService a=running(); FileShareServer as=(FileShareServer)field(a,"server"); char[] ap=FileShareService.getCurrentPin();
  FileShareService b=running(); FileShareServer bs=(FileShareServer)field(b,"server"); char[] bp=FileShareService.getCurrentPin();
  check(ap!=bp,"overlapping running instances have separate PIN arrays"); a.onDestroy();
  check(as.pinProvider.getPinSnapshot()==null,"superseded instance PIN invalidated on destroy");
  check(as.stopCalls.get()==1 && !as.running,"A destroys only own published server"); identity(b,bs,bp);
  b.onDestroy(); check(bs.stopCalls.get()==1,"B own server closed by B destroy");
 }
 static void supersededLiveNoDestroy() throws Exception {
  FileShareService a=running(); FileShareServer as=(FileShareServer)field(a,"server");
  Plan p=new Plan(Outcome.SUCCESS,true);
  FileShareService b=create(p); entered(p);
  check(as.stopCalls.get()==1 && !as.running,"superseded live server stopped before B binds 8088");
  check(as.pinProvider.getPinSnapshot()==null,"superseded live server PIN cleared");
  check(field(a,"server")==null,"superseded live instance server detached");
  p.release.countDown(); join(b);
  FileShareServer bs=(FileShareServer)field(b,"server"); char[] bp=FileShareService.getCurrentPin();
  identity(b,bs,bp);
  b.onDestroy(); state("STOPPED");
 }
 static void currentFailure(Outcome o,boolean stopThrows) throws Exception {
  Plan p=new Plan(o,true); p.stopThrows=stopThrows; FileShareService a=create(p); entered(p); p.release.countDown(); join(a);
  state("FAILED"); check(a.stopSelfCalls.get()==1,"current failure invokes stopSelf exactly once");
  check(field(a,"server")==null,"failed candidate not published");
  check(p.instance.stopCalls.get()==1 && !p.instance.running,"current failed candidate cleaned in finally");
  check(FileSharePrefs.logs.size()==1,"current failure logs once");
  a.onDestroy(); state("FAILED"); check(FileShareService.getCurrentPin()==null,"failed current destruction clears PIN");
 }
 static void disabled(boolean stop) throws Exception {
  Plan p=new Plan(Outcome.SUCCESS,true); FileShareService a=create(p); entered(p);
  if(stop) FileShareService.stop(a); else FileSharePrefs.enabled=false;
  p.release.countDown(); join(a);
  check(field(a,"server")==null,"disabled startup does not publish server");
  check(p.instance.stopCalls.get()==1 && !p.instance.running,"disabled startup cleans late success");
  check(a.stopSelfCalls.get()==0,"worker disabled guard does not call stopSelf");
  if(stop) check(FileShareService.getCurrentPin()==null,"explicit stop clears PIN");
  a.onDestroy(); state("STOPPED");
 }
 static void startFailure() throws Exception {
  android.content.Context denied=new android.content.Context(){
   public Object startForegroundService(android.content.Intent i){throw new SecurityException("denied");}
   public Object startService(android.content.Intent i){return null;}
  };
  FileShareService.start(denied); state("FAILED");
  check(FileShareService.getCurrentPin()==null,"denied start hides PIN");
  android.os.Build.VERSION.SDK_INT=24; FileShareService.stop(denied); state("STOPPED");
  FileShareService.start(denied); state("FAILED");
  FileShareService rejected=new FileShareService(){
   @Override public void startForeground(int id, android.app.Notification notification){throw new SecurityException("denied");}
  };
  rejected.onCreate(); state("FAILED");
  check(rejected.stopSelfCalls.get()==1 && worker(rejected)==null,"foreground denial stops before binding");
  rejected.onDestroy();state("FAILED");
  FileShareService a=running(); char[] pin=FileShareService.getCurrentPin();
  FileShareService.startIfEnabled(denied); state("RUNNING");
  check(Arrays.equals(pin,FileShareService.getCurrentPin()),"duplicate start rejection preserves live PIN");
  a.onDestroy();
 }
 static void restart(boolean live,boolean drained) throws Exception {
  Plan p=new Plan(Outcome.SUCCESS,!live); FileShareService a=create(p); entered(p);
  if(live){join(a);state("RUNNING");}
  FileShareService.stop(a); state("STOPPED");
  check(p.instance.pinProvider.getPinSnapshot()==null,"stop revokes prior provider immediately");
  if(drained){p.release.countDown();join(a);FileShareServer.plans.add(new Plan(Outcome.SUCCESS,false));}
  FileShareService.start(a); state("STARTING");
  check(FileShareService.getCurrentPin()==null,"dispatch alone does not restore PIN");
  a.onStartCommand(null,0,2);p.release.countDown();join(a);state("RUNNING");
  FileShareServer server=(FileShareServer)field(a,"server");
  check(server.running && server.pinProvider.getPinSnapshot().equals(new String(FileShareService.getCurrentPin())),"same instance restart: provider matches UI");
  check(FileShareServer.created.size()==(drained?2:1),"no duplicate binds on reuse");
  a.onDestroy();state("STOPPED");
 }
 static void pinRotate() throws Exception {
  FileShareService a=running(); char[] before=FileShareService.getCurrentPin(); FileShareServer as=(FileShareServer)field(a,"server");
  boolean rotated=FileShareService.rotatePin();
  check(rotated,"rotation succeeds only for confirmed listener");
  char[] after=FileShareService.getCurrentPin();
  check(!Arrays.equals(before,after),"rotate publishes a distinct PIN snapshot");
  check(as.pinProvider.getPinSnapshot().equals(new String(after)),"running server authenticates against rotated PIN snapshot");
  check(!as.pinProvider.getPinSnapshot().equals(new String(before)),"running server rejects pre-rotation PIN snapshot");
  check(before.length==6,"PIN length six"); for(char c:after) check(c>='0' && c<='9',"PIN character numeric");
  a.onDestroy(); check(!FileShareService.rotatePin(),"rotation while off is rejected"); check(FileShareService.getCurrentPin()==null,"rotate while off does not expose a PIN");
 }
 static void initialLock() throws Exception {
  FileShareService a=new FileShareService();
  FileSharePrefs.blockContext=a; FileSharePrefs.blockOnce=true; FileSharePrefs.readEntered=new CountDownLatch(1); FileSharePrefs.readRelease=new CountDownLatch(1);
  Plan p=new Plan(Outcome.SUCCESS,false); FileShareServer.plans.add(p); a.onCreate();
  check(FileSharePrefs.readEntered.await(3,TimeUnit.SECONDS),"A paused in initial enabled check under lifecycle lock");
  Plan q=new Plan(Outcome.SUCCESS,false); FileShareServer.plans.add(q); FileShareService b=new FileShareService();
  CountDownLatch done=new CountDownLatch(1); Thread createB=new Thread(()->{b.onCreate();done.countDown();}); createB.start();
  check(!done.await(100,TimeUnit.MILLISECONDS),"B onCreate cannot interleave PIN capture locked region");
  FileSharePrefs.readRelease.countDown(); check(done.await(3,TimeUnit.SECONDS),"B create resumes after capture unlock"); createB.join(); join(a); join(b);
  check(!Arrays.equals(p.instance.pinProvider.getPinSnapshot().toCharArray(),q.instance.pinProvider.getPinSnapshot().toCharArray()),"overlapping services retain independent PIN snapshots");
  char[] bp=FileShareService.getCurrentPin(); FileShareServer bs=(FileShareServer)field(b,"server"); identity(b,bs,bp);
  a.onDestroy(); identity(b,bs,bp); b.onDestroy();
 }
 static void ctorFailure() throws Exception {
  Plan p=new Plan(Outcome.SUCCESS,false); p.ctorThrows=true; FileShareService a=create(p); join(a);
  state("FAILED"); check(a.stopSelfCalls.get()==1,"constructor failure stops current service");
  check(field(a,"server")==null,"throwing constructor never publishes candidate");
  check(p.instance.stopCalls.get()==0,"constructor throwing before assignment cannot be stopped by caller"); a.onDestroy();
 }
 static void successLogFailure() throws Exception {
  Plan p=new Plan(Outcome.SUCCESS,true); FileShareService a=create(p); entered(p);
  String pinSnapshot=(String)field(a,"pinSnapshot"); check(FileShareService.getCurrentPin()==null,"successful startup PIN stays hidden until listening is confirmed");
  FileSharePrefs.logThrows=true; p.release.countDown(); join(a); state("RUNNING"); char[] pin=FileShareService.getCurrentPin(); char[] snapshot=pin.clone();
  check(a.stopSelfCalls.get()==0,"successful startup diagnostic failure does not call stopSelf");
  check(field(a,"server")==p.instance && p.instance.running,"successful startup remains published and running after diagnostic failure");
  check(p.instance.stopCalls.get()==0,"running published server is not prematurely stopped");
  check(Arrays.equals(pin,pinSnapshot.toCharArray()) && Arrays.equals(snapshot,pin)
          && p.instance.pinProvider.getPinSnapshot().equals(new String(pin)),"successful diagnostic failure preserves PIN snapshot and provider");
  check(field(null,"currentInstance")==a,"successful diagnostic failure preserves current owner");
  check(FileSharePrefs.logAttempts.get()==1 && FileSharePrefs.logs.isEmpty(),"success diagnostic was attempted once and failed without failure re-publication");
  a.onDestroy(); state("STOPPED");
  check(p.instance.stopCalls.get()==1 && !p.instance.running,"normal destroy cleans published server exactly once even while diagnostics fail");
  check(FileShareService.getCurrentPin()==null && field(null,"currentInstance")==null,"normal destroy clears PIN and owner");
 }
 static void logFailure() throws Exception {
  Plan p=new Plan(Outcome.IO,true); FileShareService a=create(p); entered(p);
  FileSharePrefs.logThrows=true; p.release.countDown(); join(a); state("FAILED");
  check(a.stopSelfCalls.get()==1,"current failed startup calls stopSelf exactly once despite diagnostic failure");
  check(field(a,"server")==null && !p.instance.running,"failed startup never publishes a running server");
  check(p.instance.stopCalls.get()==1,"candidate finally cleanup runs exactly once despite diagnostic failure");
  check(FileSharePrefs.logAttempts.get()==1 && FileSharePrefs.logs.isEmpty(),"failure diagnostic attempted once and isolated");
  a.onDestroy(); state("FAILED");
  check(FileShareService.getCurrentPin()==null && field(null,"currentInstance")==null,"destroy after stopSelf clears failed instance PIN and owner");
  check(p.instance.stopCalls.get()==1,"destroy does not stop unpublished failed candidate twice");
 }
 public static void main(String[] args) throws Exception {
  String mode=args[0];
  Thread.setDefaultUncaughtExceptionHandler((t,e)->{System.out.println("UNCAUGHT "+t.getName()+": "+e);});
  switch(mode) {
   case "destroy-io": stale(Outcome.IO,true,false,false); break;
   case "destroy-runtime": stale(Outcome.RUNTIME,true,false,false); break;
   case "destroy-error": stale(Outcome.ERROR,true,false,false); break;
   case "destroy-success": stale(Outcome.SUCCESS,true,false,false); break;
   case "overlap-io": stale(Outcome.IO,false,false,false); break;
   case "overlap-runtime": stale(Outcome.RUNTIME,false,false,false); break;
   case "overlap-success": stale(Outcome.SUCCESS,false,false,false); break;
   case "capture-ctor": stale(Outcome.SUCCESS,true,true,false); break;
   case "stale-stop-throws": stale(Outcome.SUCCESS,true,false,true); break;
   case "superseded-io": supersededNoDestroy(Outcome.IO); break;
   case "superseded-runtime": supersededNoDestroy(Outcome.RUNTIME); break;
   case "superseded-success": supersededNoDestroy(Outcome.SUCCESS); break;
   case "superseded-live-no-destroy": supersededLiveNoDestroy(); break;
   case "both-running": alreadyRunningOldDestroy(); break;
   case "current-io": currentFailure(Outcome.IO,false); break;
   case "current-runtime": currentFailure(Outcome.RUNTIME,false); break;
   case "current-error": currentFailure(Outcome.ERROR,false); break;
   case "current-stop-throws": currentFailure(Outcome.IO,true); break;
   case "disabled": disabled(false); break;
   case "explicit-stop": disabled(true); break;
   case "start-failure": startFailure(); break;
   case "restart-live": restart(true,false); break;
   case "restart-pending": restart(false,false); break;
   case "restart-drained": restart(false,true); break;
   case "rotate": pinRotate(); break;
   case "initial-lock": initialLock(); break;
   case "ctor-failure": ctorFailure(); break;
   case "success-log-failure": successLogFailure(); break;
   case "failure-log-failure": logFailure(); break;
   default: throw new AssertionError("unknown scenario "+mode);
  }
  System.out.println("RESULT PASS "+mode+" checks="+checks);
 }
}

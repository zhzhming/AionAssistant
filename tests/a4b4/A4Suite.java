package com.aion.assistant.apps;
import android.app.PendingIntent;
import android.content.*;
import android.content.pm.*;
import android.os.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Full unmodified AppManager compiled against controlled framework boundaries. */
public final class A4Suite {
 static final String PKG="org.example.safe";
 static final long WAIT_SECONDS=Long.getLong("a4.wait.seconds",60L);
 interface Checked {void run() throws Exception;}
 static int passed,failed;
 static void check(boolean b,String m){if(!b)throw new AssertionError(m);}
 static void test(String name,Checked c){
  try { Handler.reset();PendingIntent.seen.clear();PendingIntent.fail=false;Build.VERSION.SDK_INT=31;ProcessBuilder.calls=0;ProcessBuilder.exit=0;ProcessBuilder.output="Success";ProcessBuilder.fail=false;c.run();Handler.drain();check(Handler.pending()==0,"timeout leak");passed++;System.out.println("PASS "+name); }
  catch(Throwable t){failed++;System.out.println("FAIL "+name+" : "+t);t.printStackTrace(System.out);Handler.fireTimeouts();}
 }
 static void until(Callable<Boolean> done)throws Exception {long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(WAIT_SECONDS);while(System.nanoTime()<end){Handler.drain();if(done.call())return;Thread.sleep(1);}throw new AssertionError("wait timed out");}
 public static class PM extends PackageManager {
  final PackageInstaller installer=new PackageInstaller();
  volatile String state="present";volatile boolean guardDeny,peerDeny;volatile int uid=10234;
  final AtomicInteger reads=new AtomicInteger();volatile boolean readOnMain;volatile int lastFlags=-1;
  CountDownLatch entered,release;
  public PackageInstaller getPackageInstaller(){return installer;}
  public ApplicationInfo getApplicationInfo(String p,int f)throws NameNotFoundException {if(guardDeny)throw new SecurityException("guard denied");ApplicationInfo a=new ApplicationInfo();a.uid=uid;return a;}
  public String[] getPackagesForUid(int u){return peerDeny?new String[]{PKG,"com.android.systemui"}:new String[]{PKG};}
  public PackageInfo getPackageInfo(String p,int f)throws NameNotFoundException {
   reads.incrementAndGet();lastFlags=f;readOnMain|=Looper.myLooper()==Looper.getMainLooper();
   if(entered!=null){entered.countDown();try{release.await();}catch(InterruptedException e){throw new RuntimeException(e);}}
   if("absent".equals(state))throw new NameNotFoundException();
   if("security".equals(state))throw new SecurityException("final read denied");
   if("runtime".equals(state))throw new IllegalStateException("binder failure");
   return new PackageInfo();
  }
 }
 public static class Ctx extends Context {
  final PM pm=new PM();final Map<BroadcastReceiver,String> live=new LinkedHashMap<>();
  BroadcastReceiver last; int registered,unregistered,launched;boolean startFail,registerFail,unregisterFail;Intent confirmation;
  public PackageManager getPackageManager(){return pm;}
  public Intent registerReceiver(BroadcastReceiver r,IntentFilter f,String permission,Handler h){if(registerFail)throw new SecurityException("register denied");live.put(r,f.action);last=r;registered++;return null;}
  public void unregisterReceiver(BroadcastReceiver r){check(live.remove(r)!=null,"double unregister");unregistered++;if(unregisterFail)throw new IllegalArgumentException("simulated system unregister exception");}
  public void startActivity(Intent i){launched++;confirmation=i;if(startFail)throw new SecurityException("no handler");}
  void send(int status){sendAction(live.get(last),result(status));}
  void sendAction(String action,Intent intent){for(Map.Entry<BroadcastReceiver,String> e:new ArrayList<>(live.entrySet()))if(e.getValue().equals(action))e.getKey().onReceive(this,intent);}
  void clean(){check(live.isEmpty(),"receiver leaked");check(registered==unregistered,"registration imbalance");}
 }
 static class Capture implements AppManager.OpCallback {
  final List<AppManager.OpResult> values=new ArrayList<>();
  public void onResult(AppManager.OpResult r){check(Looper.myLooper()==Looper.getMainLooper(),"callback not main");values.add(r);}
  AppManager.OpResult one(){check(values.size()==1,"callback count="+values.size());return values.get(0);}
 }
 static Intent result(int status){return new Intent().putExtra(PackageInstaller.EXTRA_STATUS,status);}
 static Intent pending(){return result(-1).putExtra(Intent.EXTRA_INTENT,new Intent("android.intent.action.UNINSTALL_PACKAGE"));}
 static void start(Ctx c,Capture cb){AppManager.uninstall(c,PKG,cb);}
 static void settled(Ctx c,Capture cb,boolean ok)throws Exception {until(()->!cb.values.isEmpty());check(cb.one().ok==ok,"unexpected result: "+cb.one());c.clean();check(Handler.pending()==0,"timer not removed");}
 static void finalSuccess(String state,boolean ok)throws Exception {Ctx c=new Ctx();Capture cb=new Capture();c.pm.state=state;start(c,cb);c.send(0);settled(c,cb,ok);check(c.pm.reads.get()==1,"verify count");check(!c.pm.readOnMain,"package read on main");check(c.pm.lastFlags==0,"must read current user without MATCH_UNINSTALLED_PACKAGES");}
 static void fallback(int exit,String output,String state,boolean expected,int reads)throws Exception {Ctx c=new Ctx();Capture cb=new Capture();c.pm.installer.fail=true;c.pm.state=state;ProcessBuilder.exit=exit;ProcessBuilder.output=output;start(c,cb);settled(c,cb,expected);check(ProcessBuilder.calls==1,"fallback execution count");check(c.pm.reads.get()==reads,"fallback final reads");check(!c.pm.readOnMain,"fallback verification on main");check(ProcessBuilder.command.contains("pm uninstall '"+PKG+"'"),"shell quoting/command");}
 public static void main(String[] args)throws Exception {
  Looper.getMainLooper();
  test("ordinary_uid_pending_retains_receiver_until_absence",()->{Ctx c=new Ctx();Capture cb=new Capture();start(c,cb);check(c.pm.uid>=10000,"ordinary UID");c.sendAction(c.live.get(c.last),pending());check(c.launched==1,"confirmation not launched");check((c.confirmation.flags&Intent.FLAG_ACTIVITY_NEW_TASK)!=0,"NEW_TASK missing");check(cb.values.isEmpty(),"premature callback");check(c.live.size()==1&&Handler.pending()==1,"pending ended receiver/timer");check(c.pm.reads.get()==0,"pending prematurely verified");c.pm.state="absent";c.send(0);settled(c,cb,true);});
  test("pending_duplicate_launches_once_then_user_cancel",()->{Ctx c=new Ctx();Capture cb=new Capture();start(c,cb);c.sendAction(c.live.get(c.last),pending());c.sendAction(c.live.get(c.last),pending());check(c.launched==1,"duplicate confirmation launch");c.send(3);settled(c,cb,false);check(c.pm.reads.get()==0&&ProcessBuilder.calls==0,"cancel must not verify or shell");});
  test("success_but_package_still_installed_is_failure",()->finalSuccess("present",false));
  test("success_final_security_exception_is_unknown_failure",()->finalSuccess("security",false));
  test("success_final_runtime_exception_is_unknown_failure",()->finalSuccess("runtime",false));
  test("success_absence_is_verified_off_main",()->finalSuccess("absent",true));
  test("timeout_no_final_receiver_unregistered_and_late_ignored",()->{Ctx c=new Ctx();Capture cb=new Capture();start(c,cb);BroadcastReceiver old=c.last;Handler.fireTimeouts();settled(c,cb,false);c.pm.state="absent";old.onReceive(c,result(0));old.onReceive(c,result(3));check(cb.values.size()==1&&c.pm.reads.get()==0,"late receipt resurrected request");});
  test("pending_keeps_original_timeout",()->{Ctx c=new Ctx();Capture cb=new Capture();start(c,cb);c.sendAction(c.live.get(c.last),pending());check(Handler.pending()==1,"pending extended/replaced timer");Handler.fireTimeouts();settled(c,cb,false);});
  test("duplicate_success_while_verifying_reads_once",()->{Ctx c=new Ctx();Capture cb=new Capture();c.pm.state="absent";c.pm.entered=new CountDownLatch(1);c.pm.release=new CountDownLatch(1);start(c,cb);BroadcastReceiver r=c.last;c.send(0);check(c.pm.entered.await(WAIT_SECONDS,TimeUnit.SECONDS),"verifier not entered");r.onReceive(c,result(0));r.onReceive(c,result(0));c.pm.release.countDown();settled(c,cb,true);r.onReceive(c,result(0));check(c.pm.reads.get()==1&&cb.values.size()==1,"duplicate final");});
  test("timeout_wins_against_blocked_verification_once",()->{Ctx c=new Ctx();Capture cb=new Capture();c.pm.state="absent";c.pm.entered=new CountDownLatch(1);c.pm.release=new CountDownLatch(1);start(c,cb);c.send(0);check(c.pm.entered.await(WAIT_SECONDS,TimeUnit.SECONDS),"no verifier");Handler.fireTimeouts();settled(c,cb,false);c.pm.release.countDown();Thread.sleep(20);Handler.drain();check(cb.values.size()==1,"verification after timeout double callback");});
  test("confirmation_start_failure_finishes_without_shell",()->{Ctx c=new Ctx();Capture cb=new Capture();c.startFail=true;start(c,cb);c.sendAction(c.live.get(c.last),pending());settled(c,cb,false);check(ProcessBuilder.calls==0,"confirmation fail must not auto uninstall");});
  test("missing_confirmation_intent_fails_without_shell",()->{Ctx c=new Ctx();Capture cb=new Capture();start(c,cb);c.send(-1);settled(c,cb,false);check(c.launched==0&&ProcessBuilder.calls==0,"unsafe confirmation fallback");});
  test("unique_uuid_action_requestcode_and_isolated_same_package",()->{Ctx c=new Ctx();Capture a=new Capture(),b=new Capture();start(c,a);BroadcastReceiver ra=c.last;String aa=c.live.get(ra);start(c,b);BroadcastReceiver rb=c.last;String ab=c.live.get(rb);check(!aa.equals(ab),"same action");UUID.fromString(aa.substring(aa.length()-36));UUID.fromString(ab.substring(ab.length()-36));check(PendingIntent.seen.size()==2,"pending count");PendingIntent p=PendingIntent.seen.get(0),q=PendingIntent.seen.get(1);check(p.requestCode!=q.requestCode,"same requestCode");check((p.flags&PendingIntent.FLAG_MUTABLE)!=0,"API31 must permit framework result extras");check(c.getPackageName().equals(p.intent.pkg),"result not package scoped");c.sendAction(aa,result(3));check(a.one().ok==false&&b.values.isEmpty(),"cross-request callback");check(c.live.size()==1&&c.live.containsKey(rb),"wrong receiver unregistered");c.pm.state="absent";c.sendAction(ab,result(0));settled(c,b,true);check(a.values.size()==1,"first callback repeated");});
  test("pre31_pending_intent_without_mutable_flag",()->{Build.VERSION.SDK_INT=26;Ctx c=new Ctx();Capture cb=new Capture();start(c,cb);check((PendingIntent.seen.get(0).flags&PendingIntent.FLAG_MUTABLE)==0,"unsupported API flag");c.send(3);settled(c,cb,false);});
  test("null_final_intent_fails_closed",()->{Ctx c=new Ctx();Capture cb=new Capture();start(c,cb);c.last.onReceive(c,null);settled(c,cb,false);});
  test("missing_final_status_fails_closed",()->{Ctx c=new Ctx();Capture cb=new Capture();start(c,cb);c.last.onReceive(c,new Intent());settled(c,cb,false);});
  test("unregister_exception_does_not_drop_callback",()->{Ctx c=new Ctx();Capture cb=new Capture();c.unregisterFail=true;start(c,cb);c.send(3);settled(c,cb,false);});
  test("null_callback_still_unregisters_and_cancels_timer",()->{Ctx c=new Ctx();AppManager.uninstall(c,PKG,null);c.send(3);c.clean();});
  test("fallback_exit0_success_absent",()->fallback(0,"Success","absent",true,1));
  test("fallback_exit0_success_present",()->fallback(0,"Success","present",false,1));
  test("fallback_exit0_success_security_exception",()->fallback(0,"Success","security",false,1));
  test("fallback_nonzero_even_with_success_no_verify",()->fallback(1,"Success","absent",false,0));
  test("fallback_exit0_without_success_no_verify",()->fallback(0,"Failure [DELETE_FAILED]","absent",false,0));
  test("fallback_exit0_localized_success_verified",()->fallback(0,"成功","absent",true,1));
  test("fallback_spawn_failure_is_failure_no_verify",()->{Ctx c=new Ctx();Capture cb=new Capture();c.pm.installer.fail=true;ProcessBuilder.fail=true;start(c,cb);settled(c,cb,false);check(c.pm.reads.get()==0,"spawn failure still verified");});
  test("registration_failure_fallback_no_receiver_leak",()->{Ctx c=new Ctx();Capture cb=new Capture();c.registerFail=true;c.pm.state="absent";start(c,cb);settled(c,cb,true);check(ProcessBuilder.calls==1,"fallback missing");});
  test("pendingintent_failure_fallback_cleans_registered_receiver",()->{Ctx c=new Ctx();Capture cb=new Capture();PendingIntent.fail=true;c.pm.state="absent";start(c,cb);settled(c,cb,true);check(c.registered==1&&c.unregistered==1,"fallback registration leak");});
  test("protected_name_blocks_before_any_registration",()->{Ctx c=new Ctx();Capture cb=new Capture();AppManager.uninstall(c,"com.android.systemui",cb);settled(c,cb,false);check(c.registered==0&&ProcessBuilder.calls==0,"protected target touched");});
  test("execution_guard_security_failure_blocks",()->{Ctx c=new Ctx();Capture cb=new Capture();c.pm.guardDeny=true;start(c,cb);settled(c,cb,false);check(c.registered==0,"guard failure passed");});
  test("shared_uid_protected_peer_blocks",()->{Ctx c=new Ctx();Capture cb=new Capture();c.pm.peerDeny=true;start(c,cb);settled(c,cb,false);check(c.registered==0,"protected peer passed");});
  test("own_uid_blocks",()->{Ctx c=new Ctx();Capture cb=new Capture();c.pm.uid=android.os.Process.myUid();start(c,cb);settled(c,cb,false);check(c.registered==0,"own UID passed");});
  test("multiuser_system_appid_blocks",()->{Ctx c=new Ctx();Capture cb=new Capture();c.pm.uid=101000;start(c,cb);settled(c,cb,false);check(c.registered==0,"system appid passed");});
  System.out.println("A4_RESULT passed="+passed+" failed="+failed);if(failed>0)System.exit(1);
 }
}

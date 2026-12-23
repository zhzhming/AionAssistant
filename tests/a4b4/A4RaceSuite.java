package com.aion.assistant.apps;
import android.content.*;
import android.content.pm.*;
import android.os.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
/** Cross-path fault injection, with actual thread handshakes, not a short scheduling assumption. */
public final class A4RaceSuite {
 static boolean workersDone(){
  for(Thread t:Thread.getAllStackTraces().keySet())
   if(t.isAlive() && (t.getName().equals("apps-pm-uninstall") || t.getName().equals("apps-uninstall-verify")))return false;
  return true;
 }
 static void race(String terminal)throws Exception {
  final CountDownLatch entered=new CountDownLatch(1),release=new CountDownLatch(1);
  final PackageInstaller injectedInstaller=new PackageInstaller(){
   @Override public void uninstall(String pkg,IntentSender sender){
    entered.countDown();try{release.await();}catch(InterruptedException e){throw new RuntimeException(e);}
    throw new SecurityException("injected Binder failure after terminal result");
   }
  };
  final A4Suite.PM injectedPm=new A4Suite.PM(){@Override public PackageInstaller getPackageInstaller(){return injectedInstaller;}};
  injectedPm.state="absent";
  A4Suite.Ctx c=new A4Suite.Ctx(){@Override public PackageManager getPackageManager(){return injectedPm;}};
  A4Suite.check(c.getPackageManager()==injectedPm,"HARNESS_WIRING wrong package manager");
  A4Suite.check(c.getPackageManager().getPackageInstaller()==injectedInstaller,"HARNESS_WIRING wrong installer");
  A4Suite.check(!AppManager.isCriticalSystemPackage(A4Suite.PKG),"HARNESS_WIRING protected test name");
  A4Suite.check(!com.aion.assistant.core.SafetyPolicy.blocksDestructiveOperation(c,A4Suite.PKG),"HARNESS_WIRING UID/peer guard blocks test");
  A4Suite.check(Looper.myLooper()==Looper.getMainLooper(),"HARNESS_WIRING runner must own main queue");
  A4Suite.Capture cb=new A4Suite.Capture();AtomicReference<Throwable> error=new AtomicReference<>();
  Thread caller=new Thread(()->{try{AppManager.uninstall(c,A4Suite.PKG,cb);}catch(Throwable t){error.set(t);}},"uninstall-background-caller");
  caller.setDaemon(true);caller.start();
  try {
   A4Suite.check(entered.await(A4Suite.WAIT_SECONDS,TimeUnit.SECONDS),"HARNESS_UNREADY installer not entered within "+A4Suite.WAIT_SECONDS+"s");
   if(terminal.equals("timeout"))Handler.fireTimeouts();
   else if(terminal.equals("success"))c.send(0);
   else if(terminal.equals("confirmation_failure")){c.startFail=true;c.sendAction(c.live.get(c.last),A4Suite.pending());}
   else c.send(3);
   A4Suite.until(()->cb.values.size()==1);
   A4Suite.check(cb.one().ok==terminal.equals("success"),"wrong initial terminal result");
   release.countDown();caller.join(TimeUnit.SECONDS.toMillis(A4Suite.WAIT_SECONDS));
   A4Suite.check(!caller.isAlive(),"HARNESS_UNREADY background caller did not terminate");
   A4Suite.check(error.get()==null,"uncaught caller error: "+error.get());
   A4Suite.until(()->workersDone());Handler.drain();c.clean();
   System.out.println("RACE_EVIDENCE terminal="+terminal+" callbacks="+cb.values.size()+" shell_calls="+ProcessBuilder.calls+" package_reads="+injectedPm.reads.get());
   A4Suite.check(cb.values.size()==1,"one request produced "+cb.values.size()+" callbacks");
   A4Suite.check(ProcessBuilder.calls==0,"terminal operation retried via shell");
   A4Suite.check(injectedPm.reads.get()==(terminal.equals("success")?1:0),"unexpected post-terminal package read");
   c.last.onReceive(c,A4Suite.result(0));Handler.fireTimeouts();
   A4Suite.check(cb.values.size()==1,"late receipt after failed installer resurrected request");
  } finally {release.countDown();caller.join(TimeUnit.SECONDS.toMillis(A4Suite.WAIT_SECONDS));}
 }
 public static void main(String[] args)throws Exception {
  Looper.getMainLooper();
  for(String terminal:new String[]{"timeout","cancel","success","confirmation_failure"})
   A4Suite.test(terminal+"_then_installer_throw_no_fallback_once",()->race(terminal));
  System.out.println("A4_RACE_RESULT passed="+A4Suite.passed+" failed="+A4Suite.failed);
  if(A4Suite.failed>0)System.exit(1);
 }
}

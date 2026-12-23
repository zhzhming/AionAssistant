package com.aion.assistant.boottask;
import android.provider.Settings;import android.content.SharedPreferences;import java.util.concurrent.*;
final class OwnedShell {
 static volatile boolean unknown; static volatile String mode="normal";static int calls;static volatile String last;static CountDownLatch entered=new CountDownLatch(1),release=new CountDownLatch(1);
 static boolean isCleanupUnknown(){return unknown;}
 static BootTaskExecutor.Result execute(String cmd,long timeout){calls++;last=cmd;Settings.event("owned-enter "+cmd);if(!SharedPreferences.INSTANCE.durable("settings_shell_pending_v1"))throw new AssertionError("fallback began without durable pending");entered.countDown();
 try {if(mode.equals("block"))if(!release.await(8,TimeUnit.SECONDS))throw new AssertionError("barrier timeout");
 if(mode.equals("throw"))throw new IllegalStateException("injected result unknown");
 if(mode.equals("unknown")){unknown=true;return result(cmd,-1,true);}
 if(mode.equals("timeout"))return result(cmd,-1,true);
 if(mode.equals("nonzero"))return result(cmd,7,false);
 Process p=new ProcessBuilder("/bin/sh","-c",cmd).inheritIO().start();int code=p.waitFor();Settings.event("owned-clean safe");return result(cmd,code,false);
 }catch(RuntimeException e){throw e;}catch(Exception e){throw new RuntimeException(e);}}
 static BootTaskExecutor.Result result(String c,int x,boolean t){return new BootTaskExecutor.Result(c,"controlled OwnedShell API",x,t,1,3000);}
}

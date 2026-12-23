#!/usr/bin/env python3
"""Generate API doubles ONLY; unchanged production classes are supplied by run_ci.py."""
from pathlib import Path
import argparse
ROOT=Path(__file__).resolve().parent
p=argparse.ArgumentParser();p.add_argument('--output',type=Path,default=ROOT/'stubs');args=p.parse_args()
S=args.output.resolve()
def put(path,text):
 p=S/path; p.parent.mkdir(parents=True,exist_ok=True); p.write_text(text)
put('android/os/Looper.java', '''package android.os;
public class Looper { private static final Thread MAIN=Thread.currentThread(); private static final Looper L=new Looper(); public static Looper getMainLooper(){return L;} public static Looper myLooper(){return Thread.currentThread()==MAIN?L:null;} }
''')
put('android/os/Handler.java', '''package android.os;
import java.util.*;
public class Handler {
 static final List<Runnable> immediate=new ArrayList<>(), delayed=new ArrayList<>();
 public Handler(Looper l){} public boolean post(Runnable r){synchronized(immediate){immediate.add(r);}return true;}
 public boolean postDelayed(Runnable r,long ms){synchronized(delayed){delayed.add(r);}return true;}
 public void removeCallbacks(Runnable r){synchronized(delayed){delayed.removeIf(x->x==r);}synchronized(immediate){immediate.removeIf(x->x==r);}}
 public static void drain(){for(;;){Runnable r;synchronized(immediate){if(immediate.isEmpty())return;r=immediate.remove(0);}r.run();}}
 public static int pending(){synchronized(delayed){return delayed.size();}}
 public static void fireTimeouts(){List<Runnable> copy;synchronized(delayed){copy=new ArrayList<>(delayed);delayed.clear();}for(Runnable r:copy)r.run();drain();}
 public static void reset(){drain();if(pending()!=0)throw new AssertionError("leaked timeout");}
}
''')
put('android/os/Build.java','package android.os; public class Build { public static class VERSION { public static int SDK_INT=31; } public static class VERSION_CODES { public static final int P=28; } }')
put('android/os/Process.java','package android.os; public class Process { public static int myUid(){return 10123;} }')
put('android/util/Log.java','package android.util; public class Log { public static int i(String a,String b){return 0;} public static int w(String a,String b){return 0;} public static int w(String a,String b,Throwable t){return 0;} public static int e(String a,String b,Throwable t){return 0;} }')
put('android/content/Intent.java', '''package android.content;
import java.util.*;
public class Intent {
 public static final String EXTRA_INTENT="intent"; public static final int FLAG_ACTIVITY_NEW_TASK=0x10000000;
 public String action,pkg; public int flags; private Map<String,Object> extras=new HashMap<>();
 public Intent(){} public Intent(String a){action=a;} public Intent setPackage(String p){pkg=p;return this;} public String getAction(){return action;}
 public Intent addFlags(int f){flags|=f;return this;} public Intent putExtra(String k,Object v){extras.put(k,v);return this;}
 public int getIntExtra(String k,int d){Object v=extras.get(k);return v instanceof Integer?(Integer)v:d;}
 public String getStringExtra(String k){return (String)extras.get(k);}
 @SuppressWarnings("unchecked") public <T> T getParcelableExtra(String k){return (T)extras.get(k);}
}
''')
put('android/content/IntentFilter.java','package android.content; public class IntentFilter {public final String action;public IntentFilter(String a){action=a;}}')
put('android/content/IntentSender.java','package android.content; public class IntentSender {public final Intent intent;public IntentSender(Intent i){intent=i;}}')
put('android/content/BroadcastReceiver.java','package android.content; public abstract class BroadcastReceiver {public abstract void onReceive(Context c,Intent i);}')
put('android/content/Context.java', '''package android.content;
import android.content.pm.PackageManager; import android.os.Handler;
public abstract class Context {public static final String ACTIVITY_SERVICE="activity"; public Context getApplicationContext(){return this;} public abstract PackageManager getPackageManager();public String getPackageName(){return "com.aion.assistant";} public Object getSystemService(String n){return null;} public abstract Intent registerReceiver(BroadcastReceiver r,IntentFilter f,String permission,Handler h);public abstract void unregisterReceiver(BroadcastReceiver r);public abstract void startActivity(Intent i);}
''')
put('android/app/ActivityManager.java','package android.app; public class ActivityManager {public void forceStopPackage(String p){} }')
put('android/app/PendingIntent.java', '''package android.app;
import android.content.*; import java.util.*;
public class PendingIntent {
 public static final int FLAG_UPDATE_CURRENT=1,FLAG_MUTABLE=2;public static final List<PendingIntent> seen=new ArrayList<>();public static boolean fail;
 public final Intent intent;public final int requestCode,flags;
 PendingIntent(int r,Intent i,int f){requestCode=r;intent=i;flags=f;}
 public static PendingIntent getBroadcast(Context c,int r,Intent i,int f){if(fail)throw new SecurityException("pending denied");PendingIntent p=new PendingIntent(r,i,f);seen.add(p);return p;}
 public IntentSender getIntentSender(){return new IntentSender(intent);}
}
''')
put('android/content/pm/ApplicationInfo.java','package android.content.pm; public class ApplicationInfo {public static final int FLAG_SYSTEM=1,FLAG_UPDATED_SYSTEM_APP=128; public int flags,uid=10234;public String sourceDir;}')
put('android/content/pm/PackageInfo.java','package android.content.pm; public class PackageInfo {public String packageName,versionName;public int versionCode;public long firstInstallTime,lastUpdateTime;public String[] requestedPermissions;public ApplicationInfo applicationInfo; public long getLongVersionCode(){return versionCode;} }')
put('android/content/pm/PackageInstaller.java', '''package android.content.pm;
import android.content.*;
public class PackageInstaller {public static final int STATUS_PENDING_USER_ACTION=-1,STATUS_SUCCESS=0,STATUS_FAILURE=1,STATUS_FAILURE_ABORTED=3;public static final String EXTRA_STATUS="status",EXTRA_STATUS_MESSAGE="message";public boolean fail;public void uninstall(String p,IntentSender s){if(fail)throw new SecurityException("ordinary UID denied");}}
''')
put('android/content/pm/PackageManager.java', '''package android.content.pm;
import java.util.*;
public class PackageManager {
 public static final int GET_PERMISSIONS=4096,MATCH_DISABLED_COMPONENTS=512,COMPONENT_ENABLED_STATE_DEFAULT=0,COMPONENT_ENABLED_STATE_ENABLED=1,COMPONENT_ENABLED_STATE_DISABLED=2,COMPONENT_ENABLED_STATE_DISABLED_USER=3,COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED=4;
 public static class NameNotFoundException extends Exception {}
 public List<PackageInfo> getInstalledPackages(int f){return new ArrayList<>();} public CharSequence getApplicationLabel(ApplicationInfo a){return "app";} public int getApplicationEnabledSetting(String p){return 0;} public void setApplicationEnabledSetting(String p,int s,int f){}
 public ApplicationInfo getApplicationInfo(String p,int f)throws NameNotFoundException {return new ApplicationInfo();} public String[] getPackagesForUid(int uid){return new String[]{"org.example.safe"};} public PackageInfo getPackageInfo(String p,int f)throws NameNotFoundException {return new PackageInfo();} public PackageInstaller getPackageInstaller(){return new PackageInstaller();}
}
''')
# Java simple-name shadow prevents any subprocess / Android shell from ever executing.
put('com/aion/assistant/apps/ProcessBuilder.java', '''package com.aion.assistant.apps;
import java.io.*;
public class ProcessBuilder {
 public static volatile int exit=0,calls;public static volatile String output="Success",command=""; public static volatile boolean fail;
 public ProcessBuilder(String... args){command=String.join("|",args);}public ProcessBuilder redirectErrorStream(boolean b){return this;}
 public java.lang.Process start()throws IOException {calls++;if(fail)throw new IOException("fake spawn failure");final int e=exit;final String o=output;return new java.lang.Process(){public OutputStream getOutputStream(){return new ByteArrayOutputStream();}public InputStream getInputStream(){return new ByteArrayInputStream(o.getBytes());}public InputStream getErrorStream(){return new ByteArrayInputStream(new byte[0]);}public int waitFor(){return e;}public int exitValue(){return e;}public void destroy(){}};}
}
''')
print('API doubles generated:',len(list(S.rglob('*.java'))))

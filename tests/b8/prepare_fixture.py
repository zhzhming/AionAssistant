#!/usr/bin/env python3
from pathlib import Path
import shutil
R=Path(__file__).resolve().parent;F=R/'fixture'
def put(n,s):
 p=F/n;p.parent.mkdir(parents=True,exist_ok=True);p.write_text(s)
# Only stubs and tests belong in fixture; production is always provided by --source-root.
for n in ['com/aion/assistant/display/DisplayController.java','com/aion/assistant/boottask/BootTaskExecutor.java']:
 (F/n).unlink(missing_ok=True)
p=F/'android/provider/Settings.java';s=p.read_text();at=s.index('  public static boolean failWrite,failRead,nullRead,mismatch;')
s=s[:at]+'''  public static final String WINDOW_ANIMATION_SCALE="window_animation_scale",TRANSITION_ANIMATION_SCALE="transition_animation_scale",ANIMATOR_DURATION_SCALE="animator_duration_scale";
  public static final java.util.Set<String> floatFail=new java.util.HashSet<>(),floatMismatch=new java.util.HashSet<>(),floatReadFail=new java.util.HashSet<>();public static int floatWrites;
  public static boolean putFloat(ContentResolver c,String k,float v){floatWrites++;event("float-direct "+k+"="+v);if(floatFail.remove(k))return false;if(!floatMismatch.contains(k))seed("global_"+k,""+v);return true;}
  public static float getFloat(ContentResolver c,String k){event("float-strict "+k);if(floatReadFail.contains(k))throw new SecurityException("float unknown");try{return Float.parseFloat(read("global_"+k));}catch(Exception e){throw new IllegalStateException(e);}}
  public static float getFloat(ContentResolver c,String k,float d){event("float-default-read "+k);try{return getFloat(c,k);}catch(Exception e){return d;}}
'''+s[at:]
s=s.replace('public static void reset(){failWrite=false;','public static void reset(){floatFail.clear();floatMismatch.clear();floatReadFail.clear();floatWrites=0;failWrite=false;');p.write_text(s)
p=F/'android/content/Context.java';s=p.read_text().replace('public static int MODE_PRIVATE=0;','public static int MODE_PRIVATE=0;public static String ACTIVITY_SERVICE="activity",WINDOW_SERVICE="window";public Object getSystemService(String n){return null;}public android.content.pm.PackageManager getPackageManager(){return new android.content.pm.PackageManager();}public String getPackageName(){return "com.aion.assistant";}public android.content.res.Resources getResources(){return android.content.res.Resources.getSystem();}');p.write_text(s)
p=F/'android/content/res/Resources.java';p.write_text(p.read_text().replace('public static Resources getSystem()', 'public android.util.DisplayMetrics getDisplayMetrics(){return new android.util.DisplayMetrics();} public static Resources getSystem()'))
put('android/app/ActivityManager.java','''package android.app; import java.util.*; public class ActivityManager {public static class MemoryInfo {public long totalMem,availMem,threshold;public boolean lowMemory;}public static class RunningAppProcessInfo {public String processName;public int uid;public String[] pkgList;}public void getMemoryInfo(MemoryInfo i){}public List<RunningAppProcessInfo> getRunningAppProcesses(){return new ArrayList<>();}public void killBackgroundProcesses(String n){}}''')
put('android/content/pm/ApplicationInfo.java','package android.content.pm;public class ApplicationInfo {public static int FLAG_SYSTEM=1,FLAG_UPDATED_SYSTEM_APP=128;public int flags,uid;}')
put('android/content/pm/PackageManager.java','package android.content.pm;public class PackageManager {public static class NameNotFoundException extends Exception{}public ApplicationInfo getApplicationInfo(String n,int f)throws NameNotFoundException{return new ApplicationInfo();}}')
put('android/os/Process.java','package android.os;public class Process {public static int myUid(){return 1000;}}')
put('android/util/DisplayMetrics.java','package android.util;public class DisplayMetrics {public int widthPixels,heightPixels,densityDpi;public float density,scaledDensity;public void setTo(DisplayMetrics d){}}')
put('android/view/Display.java','package android.view;public class Display {public void getRealMetrics(android.util.DisplayMetrics d){}}')
put('android/view/WindowManager.java','package android.view;public class WindowManager {public Display getDefaultDisplay(){return new Display();}}')
put('android/os/Build.java','''package android.os;public class Build {public static String MANUFACTURER="",BRAND="",MODEL="",DEVICE="",PRODUCT="",BOARD="",HARDWARE="",FINGERPRINT="";public static String[] SUPPORTED_ABIS={"test"};public static class VERSION {public static int SDK_INT=27;public static String RELEASE="8.1";}public static class VERSION_CODES {public static int O=26;}}''')
print('FIXTURE_READY')

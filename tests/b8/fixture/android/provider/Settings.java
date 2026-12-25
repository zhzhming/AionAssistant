package android.provider;
import android.content.ContentResolver;
import java.nio.file.*;import java.nio.charset.StandardCharsets;import java.util.*;
public class Settings {
 public static Path dir(){return Paths.get(java.lang.System.getenv("AION_DISPLAY_STATE"));}
 public static synchronized void event(String s){try{Files.write(dir().resolve("events"),(s+" @"+Thread.currentThread().getName()+"\n").getBytes(StandardCharsets.UTF_8),StandardOpenOption.CREATE,StandardOpenOption.APPEND);}catch(Exception e){throw new RuntimeException(e);}}
 public static synchronized String read(String k)throws Exception{return new String(Files.readAllBytes(dir().resolve(k)),StandardCharsets.UTF_8);}
 public static synchronized void seed(String k,String v){try{Files.write(dir().resolve(k),v.getBytes(StandardCharsets.UTF_8));}catch(Exception e){throw new RuntimeException(e);}}
 public static class Global {
  public static final String WINDOW_ANIMATION_SCALE="window_animation_scale",TRANSITION_ANIMATION_SCALE="transition_animation_scale",ANIMATOR_DURATION_SCALE="animator_duration_scale";
  public static final java.util.Set<String> floatFail=new java.util.HashSet<>(),floatMismatch=new java.util.HashSet<>(),floatReadFail=new java.util.HashSet<>();public static int floatWrites;
  public static boolean putFloat(ContentResolver c,String k,float v){floatWrites++;event("float-direct "+k+"="+v);if(floatFail.remove(k))return false;if(!floatMismatch.contains(k))seed("global_"+k,""+v);return true;}
  public static float getFloat(ContentResolver c,String k){event("float-strict "+k);if(floatReadFail.contains(k))throw new SecurityException("float unknown");try{return Float.parseFloat(read("global_"+k));}catch(Exception e){throw new IllegalStateException(e);}}
  public static float getFloat(ContentResolver c,String k,float d){event("float-default-read "+k);try{return getFloat(c,k);}catch(Exception e){return d;}}
  public static boolean failWrite,failRead,nullRead,mismatch;public static int writes;
  public static String getString(ContentResolver c,String k){event("global-read "+k);if(failRead)throw new SecurityException("unknown global");if(nullRead)return null;try{return read("global_"+k);}catch(Exception e){return null;}}
  public static boolean putString(ContentResolver c,String k,String v){writes++;event("global-direct "+k+"="+v);if(failWrite)return false;if(!mismatch)seed("global_"+k,v);return true;}
  public static void reset(){floatFail.clear();floatMismatch.clear();floatReadFail.clear();floatWrites=0;failWrite=false;failRead=false;nullRead=false;mismatch=false;writes=0;}
 }
 public static class System {
  public static final String ACCELEROMETER_ROTATION="accelerometer_rotation",SCREEN_BRIGHTNESS_MODE="screen_brightness_mode",SCREEN_BRIGHTNESS="screen_brightness",SCREEN_OFF_TIMEOUT="screen_off_timeout";
  public static final Set<String> failOnce=new HashSet<>(),strictFail=new HashSet<>(),mismatch=new HashSet<>();public static boolean rejectAll;public static int writes;
  public static synchronized void reset(){failOnce.clear();strictFail.clear();mismatch.clear();rejectAll=false;writes=0;}
  public static synchronized boolean putInt(ContentResolver c,String k,int v){writes++;event("direct "+k+"="+v);if(rejectAll||failOnce.remove(k)){event("reject "+k);return false;}if(!mismatch.contains(k))seed(k,""+v);return true;}
  public static synchronized int getInt(ContentResolver c,String k)throws Exception {event("strict "+k);if(strictFail.contains(k))throw new SecurityException("injected read failure");return Integer.parseInt(read(k));}
  public static synchronized int getInt(ContentResolver c,String k,int d){try{return Integer.parseInt(read(k));}catch(Exception e){return d;}}
  public static Object getUriFor(String k){return k;}
 }
}

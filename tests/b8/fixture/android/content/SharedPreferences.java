package android.content;
import java.util.*;import java.nio.file.*;import android.provider.Settings;
public class SharedPreferences {
 public static final SharedPreferences INSTANCE=new SharedPreferences(); public static boolean failRead;public static int commits,failCommit;
 final Map<String,Object> memory=new HashMap<>();
 Path path(){return Settings.dir().resolve("prefs.properties");}
 synchronized Properties disk(){Properties p=new Properties();try{if(Files.exists(path()))try(java.io.InputStream i=Files.newInputStream(path())){p.load(i);}}catch(Exception e){throw new RuntimeException(e);}return p;}
 public synchronized boolean getBoolean(String k,boolean d){if(failRead)throw new SecurityException("unknown prefs");Object v=memory.get(k);return v==null?Boolean.parseBoolean(disk().getProperty(k,""+d)):(Boolean)v;}
 public synchronized String getString(String k,String d){return (String)memory.getOrDefault(k,disk().getProperty(k,d));}
 public synchronized boolean durable(String k){return Boolean.parseBoolean(disk().getProperty(k,"false"));}
 public synchronized void reset(){memory.clear();failRead=false;commits=0;failCommit=0;try{Files.deleteIfExists(path());}catch(Exception e){throw new RuntimeException(e);}}
 public Editor edit(){return new Editor();}
 public class Editor {Map<String,Object> changes=new HashMap<>(); public Editor putBoolean(String k,boolean v){changes.put(k,v);return this;}public Editor putString(String k,String v){changes.put(k,v);return this;}public Editor remove(String k){changes.put(k,null);return this;}public void apply(){commit();}
 public boolean commit(){synchronized(SharedPreferences.this){commits++;Properties p=disk();for(Map.Entry<String,Object> e:changes.entrySet()){if(e.getValue()==null){memory.remove(e.getKey());p.remove(e.getKey());}else{memory.put(e.getKey(),e.getValue());p.setProperty(e.getKey(),""+e.getValue());}}boolean fail=commits==failCommit;Settings.event("commit "+changes+" durable="+!fail);if(fail)return false;try(java.io.OutputStream o=Files.newOutputStream(path())){p.store(o,"");return true;}catch(Exception e){return false;}}}
 }
}
package android.os;
import java.util.concurrent.*;
public class Handler {
 public static final ConcurrentLinkedQueue<Runnable> Q=new ConcurrentLinkedQueue<>();
 public static volatile boolean accept=true;
 public Handler(Looper l){} public boolean post(Runnable r){if(!accept)return false;Q.add(r);return true;}
 public boolean postDelayed(Runnable r,long d){return post(r);}
 public void removeCallbacks(Runnable r){while(Q.remove(r)) {}}
 public static int size(){return Q.size();}
 public static void runAll(){Runnable r;while((r=Q.poll())!=null)r.run();}
}
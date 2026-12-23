package android.os;
import java.util.concurrent.*;
public class Handler {public static final ConcurrentLinkedQueue<Runnable> queue=new ConcurrentLinkedQueue<>();public Handler(Looper l){}public boolean post(Runnable r){queue.add(r);return true;}public static void drain(){if(Looper.myLooper()!=Looper.getMainLooper())throw new AssertionError("not main");Runnable r;while((r=queue.poll())!=null)r.run();}}

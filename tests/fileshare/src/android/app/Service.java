package android.app;
import java.util.concurrent.atomic.AtomicInteger;
public class Service extends android.content.Context {
 public static final int START_NOT_STICKY=2, START_STICKY=1;
 public volatile boolean selfStopped;
 public final AtomicInteger stopSelfCalls=new AtomicInteger(), foregroundStarts=new AtomicInteger(), foregroundStops=new AtomicInteger();
 public void onCreate() {}
 public void onDestroy() {}
 public int onStartCommand(android.content.Intent i,int f,int s) { return 0; }
 public android.os.IBinder onBind(android.content.Intent i) { return null; }
 public void startForeground(int i,Notification n) { foregroundStarts.incrementAndGet(); }
 public void stopForeground(boolean b) { foregroundStops.incrementAndGet(); }
 public void stopSelf() { selfStopped=true; stopSelfCalls.incrementAndGet(); }
}

package android.graphics;
import java.util.*;import java.util.concurrent.*;import java.util.concurrent.atomic.*;
public class BitmapFactory {
 public static class Options {public boolean inJustDecodeBounds;public int outWidth,outHeight,inSampleSize;public Bitmap.Config inPreferredConfig;}
 public static class Plan {
  public int w=4095,h=2048,oom,oversize; public boolean boundsThrow,pixelsThrow,returnNull;
  public final CountDownLatch entered=new CountDownLatch(1),go=new CountDownLatch(1);
  public boolean block;public final AtomicInteger bounds=new AtomicInteger(),pixels=new AtomicInteger();
  public final List<Integer> samples=Collections.synchronizedList(new ArrayList<>());
  public volatile Bitmap result;public volatile String thread;
 }
 public static final ConcurrentHashMap<String,Plan> plans=new ConcurrentHashMap<>();
 public static Bitmap decodeFile(String path,Options o){
  Plan p=plans.get(path);if(p==null)throw new AssertionError("unplanned decode "+path);
  p.thread=Thread.currentThread().getName();
  if(o.inJustDecodeBounds){p.bounds.incrementAndGet();p.entered.countDown();
   if(p.block)try{if(!p.go.await(4,TimeUnit.SECONDS))throw new AssertionError("gate timeout");}catch(InterruptedException e){throw new AssertionError(e);}
   if(p.boundsThrow)throw new IllegalArgumentException("bounds");o.outWidth=p.w;o.outHeight=p.h;return null;
  }
  int n=p.pixels.incrementAndGet();p.samples.add(o.inSampleSize);
  if(n<=p.oom)throw new OutOfMemoryError("pixels");
  if(p.pixelsThrow)throw new IllegalArgumentException("pixels");if(p.returnNull)return null;
  return p.result=new Bitmap(path,p.oversize>0?p.oversize:(p.w+o.inSampleSize-1)/o.inSampleSize,(p.h+o.inSampleSize-1)/o.inSampleSize);
 }
}
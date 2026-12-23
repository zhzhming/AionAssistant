import com.aion.assistant.wallpaper.LatestImageLoader;
import android.graphics.*;import android.os.Handler;
import java.util.*;import java.util.concurrent.*;import java.util.function.*;import java.lang.reflect.*;import java.lang.ref.*;
public class LoaderSuite {
 static int assertions,scenarios;
 static ThreadPoolExecutor work;
 static Field field(Class<?> c,String n)throws Exception{Field f=c.getDeclaredField(n);f.setAccessible(true);return f;}
 static void check(boolean x,String m){assertions++;if(!x)throw new AssertionError(m);}
 static void until(BooleanSupplier f)throws Exception{long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(4);while(!f.getAsBoolean()){if(System.nanoTime()>end)throw new AssertionError("wait timeout");Thread.yield();}}
 static void idle(LatestImageLoader l)throws Exception{Field f=field(LatestImageLoader.class,"running");until(()->{synchronized(l){try{return !(boolean)f.get(l);}catch(Exception e){throw new RuntimeException(e);}}});}
 static BitmapFactory.Plan plan(String path){BitmapFactory.Plan p=new BitmapFactory.Plan();BitmapFactory.plans.put(path,p);return p;}
 static class CB implements LatestImageLoader.Callback {final List<Bitmap> got=new ArrayList<>();public void onLoaded(Bitmap b){got.add(b);}}
 static void clean()throws Exception{until(()->work.getActiveCount()==0&&work.getQueue().isEmpty());Handler.runAll();check(Handler.size()==0,"main drained");Handler.accept=true;}
 static void done(String s){scenarios++;System.out.println("FULL_HELPER_CASE_PASS "+s);}
 static void await(CountDownLatch l)throws Exception{check(l.await(4,TimeUnit.SECONDS),"latch");}
 public static void main(String[] args)throws Exception {
  work=(ThreadPoolExecutor)field(LatestImageLoader.class,"WORK").get(null);
  check(work.getCorePoolSize()==2&&work.getQueue().remainingCapacity()==4,"global work bounded");
  LatestImageLoader l=new LatestImageLoader();CB cb=new CB();BitmapFactory.Plan a=plan("normal");
  l.load("normal",2048,cb);idle(l);check(cb.got.isEmpty(),"delivery asynchronous on main");Handler.runAll();
  check(cb.got.size()==1&&cb.got.get(0)==a.result,"normal delivered");check(a.samples.equals(Arrays.asList(2)),"power2 sample protects 4095 boundary");
  check(a.result.w<=2048&&a.result.h<=2048&&!a.result.isRecycled(),"budget and published bitmap alive");
  check(a.thread.equals("aion-image-decode"),"background thread");l.close();check(!a.result.isRecycled(),"close must not recycle published bitmap");done("normal-budget-thread-published-ownership");clean();

  l=new LatestImageLoader();cb=new CB();a=plan("running-A");a.block=true;
  l.load("running-A",512,cb);await(a.entered);BitmapFactory.Plan b=plan("pending-B"),c=plan("latest-C");
  l.load("pending-B",512,cb);l.load("latest-C",512,cb);a.go.countDown();idle(l);Handler.runAll();
  check(b.bounds.get()==0,"superseded pending never decoded");check(a.result!=null&&a.result.recycleCount==1,"running obsolete bitmap recycled once");
  check(cb.got.size()==1&&cb.got.get(0)==c.result,"only latest callback");l.close();done("running-and-latest-pending");clean();

  l=new LatestImageLoader();cb=new CB();a=plan("posted-old");l.load("posted-old",1024,cb);idle(l);check(Handler.size()==1,"old posted");
  b=plan("posted-new");l.load("posted-new",1024,cb);idle(l);Handler.runAll();
  check(a.result.recycleCount==1,"posted obsolete recycled");check(cb.got.size()==1&&cb.got.get(0)==b.result,"posted newest only");l.close();done("stale-after-main-post");clean();

  l=new LatestImageLoader();cb=new CB();a=plan("invalidate");l.load("invalidate",1024,cb);idle(l);l.invalidate();Handler.runAll();
  check(cb.got.isEmpty()&&a.result.recycleCount==1,"invalidated posted result reclaimed");l.close();done("invalidate-after-post");clean();

  for(boolean posted:new boolean[]{false,true}){
   l=new LatestImageLoader();cb=new CB();a=plan("close-"+posted);a.block=!posted;l.load("close-"+posted,1024,cb);
   if(posted)idle(l);else await(a.entered);l.close();if(!posted)a.go.countDown();idle(l);Handler.runAll();
   check(cb.got.isEmpty()&&a.result.recycleCount==1,"closed result reclaimed");b=plan("closed-noop-"+posted);l.load("closed-noop-"+posted,1024,cb);
   check(b.bounds.get()==0,"load closed no-op");done("owner-close-"+(posted?"posted":"running"));clean();
  }

  for(String kind:new String[]{"bounds-throw","pixels-throw","oom-once","oom-twice","bad-bounds","oversize","null-result"}){
   l=new LatestImageLoader();cb=new CB();a=plan(kind);
   if(kind.equals("bounds-throw"))a.boundsThrow=true;
   if(kind.equals("pixels-throw"))a.pixelsThrow=true;
   if(kind.equals("oom-once"))a.oom=1;if(kind.equals("oom-twice"))a.oom=2;
   if(kind.equals("bad-bounds"))a.w=0;if(kind.equals("oversize"))a.oversize=3000;
   if(kind.equals("null-result"))a.returnNull=true;
   l.load(kind,1024,cb);idle(l);Handler.runAll();check(cb.got.size()==1,"failure delivers exactly once "+kind);
   if(kind.equals("oom-once")){check(cb.got.get(0)==a.result&&a.pixels.get()==2,"OOM retry success");check(a.samples.equals(Arrays.asList(4,8)),"retry doubles sample");}
   else check(cb.got.get(0)==null,"failure null "+kind);
   if(kind.equals("oom-twice"))check(a.pixels.get()==2,"bounded OOM attempts");
   if(kind.equals("oversize"))check(a.result.recycleCount==1,"oversize reclaimed");
   b=plan("recover-"+kind);l.load("recover-"+kind,512,cb);idle(l);Handler.runAll();check(cb.got.size()==2&&cb.got.get(1)==b.result,"worker remains usable "+kind);
   l.close();done(kind);clean();
  }
  for(int dim:new int[]{0,-1,2049}){l=new LatestImageLoader();cb=new CB();a=plan("invalid-dim"+dim);l.load("invalid-dim"+dim,dim,cb);idle(l);Handler.runAll();check(a.bounds.get()==0&&cb.got.size()==1&&cb.got.get(0)==null,"invalid budget");l.close();}
  done("invalid-decode-budget");clean();

  Handler.accept=false;l=new LatestImageLoader();cb=new CB();a=plan("post-rejected");l.load("post-rejected",1024,cb);idle(l);
  check(a.result.recycleCount==1&&cb.got.isEmpty(),"main rejection reclaims bitmap");l.close();Handler.accept=true;done("main-post-rejection");clean();

  // Occupy all workers; fill the global queue without touching production executor policy.
  CountDownLatch gate=new CountDownLatch(1),started=new CountDownLatch(2);
  final CountDownLatch firstGate=gate,firstStarted=started;
  Runnable blocker=()->{firstStarted.countDown();try{if(!firstGate.await(4,TimeUnit.SECONDS))throw new AssertionError("gate");}catch(InterruptedException e){throw new AssertionError(e);}};
  work.execute(blocker);work.execute(blocker);await(started);
  for(int i=0;i<4;i++)work.execute(()->{});
  l=new LatestImageLoader();cb=new CB();a=plan("work-rejected");l.load("work-rejected",1024,cb);Handler.runAll();
  check(cb.got.size()==1&&cb.got.get(0)==null&&a.bounds.get()==0,"executor rejection null callback");
  gate.countDown();clean();b=plan("retry-after-rejection");l.load("retry-after-rejection",1024,cb);idle(l);Handler.runAll();check(cb.got.size()==2&&cb.got.get(1)==b.result,"rejection does not wedge loader");l.close();done("work-queue-rejection-and-recovery");clean();

  gate=new CountDownLatch(1);started=new CountDownLatch(2);final CountDownLatch g2=gate,s2=started;
  blocker=()->{s2.countDown();try{g2.await(4,TimeUnit.SECONDS);}catch(InterruptedException e){throw new AssertionError(e);}};
  work.execute(blocker);work.execute(blocker);await(started);
  l=new LatestImageLoader();cb=new CB();a=plan("weak-cleared");l.load("weak-cleared",1024,cb);
  Object request=field(LatestImageLoader.class,"pending").get(l);
  ((WeakReference<?>)field(request.getClass(),"callback").get(request)).clear(); // deterministic Reference-cleared state; no GC timing claim
  gate.countDown();idle(l);Handler.runAll();check(cb.got.isEmpty()&&a.result.recycleCount==1,"cleared weak callback discards unpublished bitmap");l.close();done("weak-reference-cleared-cleanup");clean();

  // Reflection confirms request does not own callback strongly. GC scheduling is not asserted.
  check(field(request.getClass(),"callback").getType()==WeakReference.class,"request callback weak type");
  l=new LatestImageLoader();cb=new CB();a=plan("close-running-with-pending");a.block=true;l.load("close-running-with-pending",512,cb);await(a.entered);
  b=plan("close-pending-never");l.load("close-pending-never",512,cb);l.close();a.go.countDown();idle(l);Handler.runAll();
  check(a.result.recycleCount==1&&b.bounds.get()==0&&cb.got.isEmpty(),"close clears pending and drops running");done("owner-close-with-pending");clean();
  l=new LatestImageLoader();cb=new CB();a=plan("same-path");l.load("same-path",512,cb);idle(l);Bitmap first=a.result;
  b=plan("same-path");l.load("same-path",512,cb);idle(l);Handler.runAll();check(first.recycleCount==1&&cb.got.size()==1&&cb.got.get(0)==b.result,"same path is new generation");l.close();done("same-path-forced-reload");clean();
  l=new LatestImageLoader();cb=new CB();a=plan("weak-posted");l.load("weak-posted",512,cb);idle(l);
  // Posted lambda captures Request; find that object without assuming compiler field names.
  Object queued=Handler.Q.peek(),rq=null;for(Field f:queued.getClass().getDeclaredFields()){f.setAccessible(true);Object value=f.get(queued);if(value!=null&&value.getClass().getSimpleName().equals("Request"))rq=value;}
  check(rq!=null,"locate posted request");((WeakReference<?>)field(rq.getClass(),"callback").get(rq)).clear();Handler.runAll();
  check(a.result.recycleCount==1&&cb.got.isEmpty(),"weak callback cleared after post reclaimed");l.close();done("weak-posted-cleanup");clean();
  work.shutdown();check(work.awaitTermination(4,TimeUnit.SECONDS),"worker terminated");
  System.out.println("FULL_PRODUCTION_HELPER_PASS scenarios="+scenarios+" assertions="+assertions);
 }
}

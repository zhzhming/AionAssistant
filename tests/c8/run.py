#!/usr/bin/env python3
"""Compile unmodified production LatestImageLoader with deterministic Android API stubs.
No Gradle/device access. Also generates an extracted-method suite, separately labelled.
Usage: python3 run.py [proposed-root]
"""
import pathlib,sys,hashlib,json,subprocess,tempfile
ROOT=pathlib.Path(__file__).resolve().parent
SRC=pathlib.Path(sys.argv[1]) if len(sys.argv)>1 else ROOT.parents[1]
BASE=SRC/'app/src/main/java/com/aion/assistant'
_WORK=tempfile.TemporaryDirectory(prefix='aion-c8-')
WORK=pathlib.Path(_WORK.name)
BUILD=WORK/'generated'; BUILD.mkdir(exist_ok=True)
def put(name,text):
 p=BUILD/name;p.parent.mkdir(parents=True,exist_ok=True);p.write_text(text)
manifest={}
for name in ['wallpaper/WallpaperRenderer.java','wallpaper/LatestImageLoader.java','wallpaper/WallpaperPrefs.java','wallpaper/AionWallpaperService.java','ui/WallpaperActivity.java']:
 data=(BASE/name).read_bytes();manifest[name]=hashlib.sha256(data).hexdigest()
(WORK/'source_hashes.json').write_text(json.dumps(manifest,indent=2)+'\n')
put('com/aion/assistant/wallpaper/LatestImageLoader.java',(BASE/'wallpaper/LatestImageLoader.java').read_text())
put('android/os/Looper.java','package android.os; public class Looper { public static Looper getMainLooper(){return new Looper();} }')
put('android/os/Handler.java',r'''package android.os;
import java.util.concurrent.*;
public class Handler {
 public static final ConcurrentLinkedQueue<Runnable> Q=new ConcurrentLinkedQueue<>();
 public static volatile boolean accept=true;
 public Handler(Looper l){} public boolean post(Runnable r){if(!accept)return false;Q.add(r);return true;}
 public boolean postDelayed(Runnable r,long d){return post(r);}
 public void removeCallbacks(Runnable r){while(Q.remove(r)) {}}
 public static int size(){return Q.size();}
 public static void runAll(){Runnable r;while((r=Q.poll())!=null)r.run();}
}''')
put('android/util/Log.java','package android.util; public class Log { public static int w(String t,String s){return 0;} public static int i(String t,String s){return 0;} }')
put('android/graphics/Bitmap.java',r'''package android.graphics;
import java.util.*;
public class Bitmap {
 public static class Config {public static final Config RGB_565=new Config();}
 public final int w,h;public final String path;public int recycleCount;
 public Bitmap(String p,int w,int h){path=p;this.w=w;this.h=h;}
 public int getWidth(){if(isRecycled())throw new AssertionError("recycled getWidth");return w;}
 public int getHeight(){if(isRecycled())throw new AssertionError("recycled getHeight");return h;}
 public boolean isRecycled(){return recycleCount>0;}
 public void recycle(){if(++recycleCount>1)throw new AssertionError("double recycle "+path);}
}''')
put('android/graphics/BitmapFactory.java',r'''package android.graphics;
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
}''')
# Suite sources are separate hand-authored test files, never production transformations.
put('LoaderSuite.java',(ROOT/'LoaderSuite.java').read_text())

def method(text,signature):
 start=text.index(signature);i=text.index('{',start);depth=1;j=i+1
 while depth:
  depth+=(text[j]=='{')-(text[j]=='}');j+=1
 return text[start:j]
a=(BASE/'ui/WallpaperActivity.java').read_text();s=(BASE/'wallpaper/AionWallpaperService.java').read_text()
template=(ROOT/'ExtractedSuite.template').read_text()
methods='\n'.join(method(a,x) for x in ['private SeekBar.OnSeekBarChangeListener simpleListener(', 'private void flushCrop(', 'protected void onPause(', 'private String currentPreviewPath(', 'private void applyPreviewMatrix('])
methods+='\n'+'\n'.join(method(s,x) for x in ['private boolean ensureRenderer(', 'private void closeRenderer(', 'private void renderFailed(', 'private void startVideo(', 'public void onPrepared(', 'public boolean onError(', 'private void releaseMedia(', 'private void clearSurfaceBlack('])
put('ExtractedSuite.java',template.replace('/*PRODUCTION_METHODS*/',methods))
classes=WORK/'classes';classes.mkdir(exist_ok=True)
subprocess.run(['javac','-d',str(classes)]+[str(p) for p in BUILD.rglob('*.java')],check=True)
for suite in ['LoaderSuite','ExtractedSuite']:
 subprocess.run(['java','-ea','-cp',str(classes),suite],check=True,timeout=35)
print('PRODUCTION_SOURCE_SHA256 '+json.dumps(manifest,sort_keys=True),flush=True)
print('SCOPE=LatestImageLoader full unmodified class with API stubs; Activity/Service selected original methods; NOT Android or EGL/GLES/codec runtime verification',flush=True)

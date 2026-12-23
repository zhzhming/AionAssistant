import android.graphics.Bitmap;
import android.os.*;
import java.io.IOException;
import com.aion.assistant.wallpaper.LatestImageLoader;
class PauseBase {protected void onPause(){}}
public class ExtractedSuite extends PauseBase {
 static int assertions,scenarios;
 static void check(boolean b,String m){assertions++;if(!b)throw new AssertionError(m);}
 static class SeekBar {
  interface OnSeekBarChangeListener {void onProgressChanged(SeekBar b,int p,boolean u);void onStartTrackingTouch(SeekBar b);void onStopTrackingTouch(SeekBar b);}
 }
 static class WallpaperPrefs {
  static int saves;static float x,y,z;static String day="day.png",night="night.png";
  static void setCrop(Object c,float a,float b,float d){saves++;x=a;y=b;z=d;}
  static String getDayPath(Object c){return day;}static String getNightPath(Object c){return night;}
 }
 static class Matrix {float scale,tx,ty;void setScale(float a,float b){scale=a;}void postTranslate(float a,float b){tx=a;ty=b;}}
 static class Image {int w,h;Matrix matrix;int matrices;int getWidth(){return w;}int getHeight(){return h;}void setImageMatrix(Matrix m){matrix=m;matrices++;}}
 static class Log {static void w(String t,String m){}static void w(String t,String m,Throwable e){}}
 static final String TAG="suite";
 boolean updatingUi,destroyed,cropDirty,trackingCrop,previewDay=true;
 float draftFx=.5f,draftFy=.5f,draftZoom=1;
 final Handler cropHandler=new Handler(Looper.getMainLooper());final Runnable saveCrop=this::flushCrop;
 Bitmap previewBitmap;Image ivPreview=new Image();
 static class MediaPlayer {
  static final int VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING=2;
  static boolean failConstructor,failData;
  boolean released;int starts;
  MediaPlayer(){if(failConstructor)throw new IllegalStateException("constructor");}
  void setDataSource(Object fd)throws IOException{if(failData)throw new IOException("data source");}
  void setSurface(Object s){}void setLooping(boolean b){}void setVideoScalingMode(int n){}void setVolume(float a,float b){}
  interface SizeListener {void size(MediaPlayer p,int w,int h);}
  SizeListener sizeListener;
  void setOnVideoSizeChangedListener(SizeListener l){sizeListener=l;}
  int getVideoWidth(){return 320;}int getVideoHeight(){return 180;}
  void setOnPreparedListener(Object o){}void setOnErrorListener(Object o){}void prepareAsync(){}void release(){released=true;}void start(){starts++;}
 }
 static class FileInputStream implements AutoCloseable {
  static int opened,closed;FileInputStream(String p)throws IOException{opened++;}Object getFD()throws IOException{return this;}public void close()throws IOException{closed++;}
 }
 // GL facade only: these tests exercise production Service calls, not GPU behavior.
 static class Surface {}
 static class SurfaceHolder {Surface surface=new Surface();Surface getSurface(){return surface;}}
 static class WallpaperRenderer {
  static boolean failInit;static int created;
  int width,height,clears,draws,closed,videoCloses,forgot,vw,vh;boolean failClear;
  Runnable frame,failed;
  WallpaperRenderer(Surface output,int w,int h){if(failInit)throw new IllegalStateException("init");created++;resize(w,h);}
  void resize(int w,int h){width=w;height=h;}
  void clear(){clears++;if(failClear)throw new IllegalStateException("clear");}
  void drawVideo(){draws++;}
  Surface openVideo(Handler h,Runnable f,Runnable bad){frame=f;failed=bad;return new Surface();}
  void closeVideo(){videoCloses++;}void forgetImage(){forgot++;}
  void videoSize(int w,int h){vw=w;vh=h;}
  void close(){closed++;}
 }
 WallpaperRenderer renderer;int surfaceWidth=800,surfaceHeight=480;
 final Handler handler=new Handler(Looper.getMainLooper());
 SurfaceHolder holder=new SurfaceHolder();SurfaceHolder getSurfaceHolder(){return holder;}
 boolean activeVideo,prepared,surfaceReady=true,visible;String activePath="";Bitmap bitmap;MediaPlayer mediaPlayer;
 final LatestImageLoader imageLoader=new LatestImageLoader();
 private SeekBar.OnSeekBarChangeListener simpleListener(final Runnable onProgress) {
        return new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                if (!fromUser || updatingUi) return;
                onProgress.run(); cropDirty = true;
                cropHandler.removeCallbacks(saveCrop);
                // Keyboard/accessibility changes do not necessarily have a touch-stop event.
                if (!trackingCrop) cropHandler.postDelayed(saveCrop, 150);
            }
            @Override public void onStartTrackingTouch(SeekBar bar) {
                trackingCrop = true; cropHandler.removeCallbacks(saveCrop);
            }
            @Override public void onStopTrackingTouch(SeekBar bar) {
                trackingCrop = false; flushCrop();
            }
        };
    }
private void flushCrop() {
        cropHandler.removeCallbacks(saveCrop);
        if (destroyed || !cropDirty) return;
        cropDirty = false;
        WallpaperPrefs.setCrop(this, draftFx, draftFy, draftZoom);
    }
protected void onPause() {
        trackingCrop = false;
        flushCrop();
        super.onPause();
    }
private String currentPreviewPath() {
        return previewDay ? WallpaperPrefs.getDayPath(this) : WallpaperPrefs.getNightPath(this);
    }
private void applyPreviewMatrix() {
        if (destroyed || previewBitmap == null || ivPreview.getWidth() <= 0 || ivPreview.getHeight() <= 0) {
            return;
        }
        int vw = ivPreview.getWidth();
        int vh = ivPreview.getHeight();
        int iw = previewBitmap.getWidth();
        int ih = previewBitmap.getHeight();
        float cover = Math.max((float) vw / iw, (float) vh / ih);
        float scale = cover * draftZoom;
        float fx = draftFx;
        float fy = draftFy;
        Matrix m = new Matrix();
        m.setScale(scale, scale);
        m.postTranslate(vw / 2f - iw * fx * scale, vh / 2f - ih * fy * scale);
        ivPreview.setImageMatrix(m);
    }
private boolean ensureRenderer() {
            if (destroyed || !surfaceReady || surfaceWidth <= 0 || surfaceHeight <= 0) return false;
            try {
                if (renderer == null) renderer = new WallpaperRenderer(
                        getSurfaceHolder().getSurface(), surfaceWidth, surfaceHeight);
                renderer.resize(surfaceWidth, surfaceHeight);
                return true;
            } catch (RuntimeException failure) {
                Log.w(TAG, "wallpaper EGL initialization failed", failure);
                closeRenderer();
                return false;
            }
        }
private void closeRenderer() {
            if (renderer != null) {
                try { renderer.close(); } catch (RuntimeException failure) { Log.w(TAG, "renderer close failed", failure); }
                renderer = null;
            }
        }
private void renderFailed(RuntimeException failure) {
            Log.w(TAG, "wallpaper render failed", failure);
            releaseMedia();
            closeRenderer(); // Never fall back to Canvas: that would reconnect the CPU producer.
        }
private void startVideo(String path) {
            if (!ensureRenderer()) return;
            if (path.equals(activePath) && activeVideo && mediaPlayer != null) {
                try { renderer.drawVideo(); } catch (RuntimeException failure) { renderFailed(failure); }
                return;
            }
            releaseMedia();
            activePath = path; activeVideo = true;
            MediaPlayer mp = null;
            try {
                renderer.clear();
                mp = new MediaPlayer();
                mediaPlayer = mp; // Identity is installed before any callback can run.
                try (FileInputStream input = new FileInputStream(path)) {
                    mp.setDataSource(input.getFD());
                }
                mp.setSurface(renderer.openVideo(handler, () -> {
                    if (!destroyed && surfaceReady && activeVideo && visible && renderer != null) {
                        try { renderer.drawVideo(); } catch (RuntimeException failure) { renderFailed(failure); }
                    }
                }, () -> {
                    releaseMedia();
                    clearSurfaceBlack();
                }));
                mp.setLooping(true);
                mp.setVolume(0f, 0f);
                mp.setOnVideoSizeChangedListener((player, width, height) -> {
                    if (player != mediaPlayer || destroyed || !surfaceReady || renderer == null) return;
                    renderer.videoSize(width, height);
                    if (visible) {
                        try { renderer.drawVideo(); } catch (RuntimeException failure) { renderFailed(failure); }
                    }
                });
                mp.setOnPreparedListener(this);
                mp.setOnErrorListener(this);
                mp.prepareAsync();
            } catch (Throwable failure) {
                Log.w(TAG, "startVideo failed: " + failure.getClass().getSimpleName());
                releaseMedia();
                clearSurfaceBlack();
            }
        }
public void onPrepared(MediaPlayer mp) {
            if (mp != mediaPlayer || destroyed || !surfaceReady) return;
            prepared = true;
            if (renderer != null) renderer.videoSize(mp.getVideoWidth(), mp.getVideoHeight());
            try {
                if (visible) mp.start();
            } catch (IllegalStateException failure) {
                Log.w(TAG, "video start failed: " + failure);
            }
        }
public boolean onError(MediaPlayer mp, int what, int extra) {
            if (mp != mediaPlayer || destroyed || !surfaceReady) return true;
            Log.w(TAG, "video error what=" + what + " extra=" + extra);
            releaseMedia();
            clearSurfaceBlack();
            return true;
        }
private void releaseMedia() {
            imageLoader.invalidate();
            MediaPlayer old = mediaPlayer;
            mediaPlayer = null; prepared = false;
            if (old != null) {
                try { old.setOnPreparedListener(null); old.setOnErrorListener(null); old.setOnVideoSizeChangedListener(null); }
                catch (Throwable ignored) { }
                try { old.release(); } catch (Throwable ignored) { }
            }
            if (renderer != null) { renderer.closeVideo(); renderer.forgetImage(); }
            // GL uploads are synchronous on main; the decoder worker never sees this bitmap.
            if (bitmap != null) { bitmap.recycle(); bitmap = null; }
            activePath = ""; activeVideo = false;
        }
private void clearSurfaceBlack() {
            if (!ensureRenderer()) return;
            try { renderer.clear(); } catch (RuntimeException failure) { renderFailed(failure); }
        }
 public static void main(String[] args){
  ExtractedSuite s=new ExtractedSuite();
  SeekBar.OnSeekBarChangeListener listener=s.simpleListener(()->s.draftFx+=.001f);
  listener.onStartTrackingTouch(null);for(int i=0;i<100;i++)listener.onProgressChanged(null,i,true);
  check(WallpaperPrefs.saves==0&&Handler.size()==0,"drag neither persists nor queues debounce");
  listener.onStopTrackingTouch(null);check(WallpaperPrefs.saves==1&&!s.cropDirty,"stop saves once");s.onPause();check(WallpaperPrefs.saves==1,"pause not duplicate save");scenarios++;
  listener.onStartTrackingTouch(null);listener.onProgressChanged(null,3,true);s.onPause();
  check(WallpaperPrefs.saves==2&&!s.cropDirty,"pause flushes interrupted drag");listener.onStopTrackingTouch(null);check(WallpaperPrefs.saves==2,"late stop not duplicate");scenarios++;
  listener.onProgressChanged(null,3,true);listener.onProgressChanged(null,4,true);check(Handler.size()==1,"keyboard changes debounce");Handler.runAll();
  check(WallpaperPrefs.saves==3&&!s.cropDirty,"keyboard debounce flushes");scenarios++;
  listener.onProgressChanged(null,3,false);check(Handler.size()==0&&!s.cropDirty,"programmatic progress ignored");s.updatingUi=true;listener.onProgressChanged(null,4,true);check(!s.cropDirty,"refresh updates ignored");s.updatingUi=false;scenarios++;
  check(s.currentPreviewPath().equals("day.png"),"day editor");s.previewDay=false;check(s.currentPreviewPath().equals("night.png"),"night editor not overwritten by day");scenarios++;
  s.previewBitmap=new Bitmap("preview",100,50);s.applyPreviewMatrix();check(s.ivPreview.matrices==0,"zero-size guarded");
  s.ivPreview.w=200;s.applyPreviewMatrix();check(s.ivPreview.matrices==0,"height-zero guarded");
  s.ivPreview.h=200;s.applyPreviewMatrix();check(s.ivPreview.matrices==1&&s.ivPreview.matrix.scale==4,"ready-size cover matrix");
  s.destroyed=true;s.applyPreviewMatrix();check(s.ivPreview.matrices==1,"destroyed matrix ignored");s.destroyed=false;scenarios++;
  MediaPlayer.failData=true;s.startVideo("bad.mp4");check(FileInputStream.opened==1&&FileInputStream.closed==1,"FD closed on datasource failure");check(s.mediaPlayer==null,"failure resets player");MediaPlayer.failData=false;scenarios++;
  MediaPlayer.failConstructor=true;s.startVideo("constructor.mp4");check(s.mediaPlayer==null,"constructor exception contained");MediaPlayer.failConstructor=false;scenarios++;
  s.startVideo("new.mp4");MediaPlayer fresh=s.mediaPlayer,old=new MediaPlayer();s.onPrepared(old);check(!s.prepared&&fresh.starts==0,"old prepared ignored");
  s.onError(old,1,1);check(s.mediaPlayer==fresh&&!fresh.released,"old error preserves current");
  s.onPrepared(fresh);check(s.prepared&&fresh.starts==0,"invisible prepared never starts");s.visible=true;s.onPrepared(fresh);check(fresh.starts==1,"visible prepared starts");scenarios++;
  s.surfaceReady=false;s.onError(fresh,1,1);check(s.mediaPlayer==fresh,"dead surface callback ignored");s.releaseMedia();check(fresh.released&&s.mediaPlayer==null&&!s.prepared,"release clears identity");scenarios++;
  s.surfaceReady=true;s.bitmap=new Bitmap("software-canvas",5,5);Bitmap b=s.bitmap;s.releaseMedia();check(b.recycleCount==1&&s.bitmap==null,"uploaded bitmap ownership released once");s.releaseMedia();check(b.recycleCount==1,"release idempotent");scenarios++;
  WallpaperRenderer before=s.renderer;before.failClear=true;s.clearSurfaceBlack();check(s.renderer==null&&before.closed==1,"GL error closes renderer without Canvas fallback");
  s.clearSurfaceBlack();check(s.renderer!=null&&s.renderer.clears==1,"GL renderer rebuilt after error");
  s.destroyed=true;int clears=s.renderer.clears;s.clearSurfaceBlack();check(clears==s.renderer.clears,"destroyed cannot submit black frame");s.destroyed=false;scenarios++;
  s.visible=true;s.startVideo("resize.mp4");MediaPlayer same=s.mediaPlayer;WallpaperRenderer rr=s.renderer;
  s.surfaceWidth=400;s.surfaceHeight=200;int draws=rr.draws;s.startVideo("resize.mp4");
  check(s.mediaPlayer==same&&!same.released,"resize preserves player identity");
  check(rr.width==400&&rr.height==200&&rr.draws==draws+1,"existing video resize updates viewport and submits redraw");scenarios++;
  same.sizeListener.size(same,640,360);check(rr.vw==640&&rr.vh==360,"video size callback updates renderer");
  MediaPlayer.SizeListener stale=same.sizeListener;s.releaseMedia();int vw=rr.vw;stale.size(same,111,222);check(rr.vw==vw,"stale size callback ignored");scenarios++;
  s.closeRenderer();WallpaperRenderer.failInit=true;s.startVideo("cannot.mp4");check(s.mediaPlayer==null&&s.renderer==null,"EGL init failure never starts media");WallpaperRenderer.failInit=false;scenarios++;
  // Report, not hide, interrupted-touch state retention. Android dispatch impact needs device evidence.
  ExtractedSuite interrupted=new ExtractedSuite();SeekBar.OnSeekBarChangeListener li=interrupted.simpleListener(()->{});
  li.onStartTrackingTouch(null);li.onProgressChanged(null,1,true);interrupted.onPause();
  li.onProgressChanged(null,2,true);
  if(interrupted.trackingCrop&&Handler.size()==0&&interrupted.cropDirty)
   System.out.println("EXTRACTED_METHOD_OBSERVATION trackingCrop remains true across onPause without onStopTrackingTouch");
  else System.out.println("EXTRACTED_METHOD_OBSERVATION interrupted-touch state cleared or debounce scheduled");
  System.out.println("EXTRACTED_ACTIVITY_SERVICE_PASS scenarios="+scenarios+" assertions="+assertions);
 }
}

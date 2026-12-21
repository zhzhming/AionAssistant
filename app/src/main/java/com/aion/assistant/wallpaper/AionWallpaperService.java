package com.aion.assistant.wallpaper;

import android.content.ContentResolver;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.ContentObserver;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.SurfaceTexture;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.service.wallpaper.WallpaperService;
import android.util.Log;
import android.view.Surface;
import android.view.SurfaceHolder;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;

/**
 * Aion 车机动态壁纸服务：静态图 / 本地视频按昼夜自动切换。
 *
 * <p>图源只来自本地文件系统（日间 / 夜间路径来自 {@link WallpaperPrefs}），
 * 不联网、不做在线商城、不扫描全盘。Engine 生命周期严格绑定 Surface：</p>
 * <ul>
 *   <li>onCreate：关闭触摸事件 + 注册 prefs 监听 + Settings.Secure.ui_night_mode 观察者</li>
 *   <li>onSurfaceCreated / Changed / RedrawNeeded：redraw()</li>
 *   <li>onVisibilityChanged：视频 pause / start</li>
 *   <li>onSurfaceDestroyed：释放 MediaPlayer / Bitmap</li>
 * </ul>
 */
public class AionWallpaperService extends WallpaperService {

    private static final String TAG = "AionWallpaper";

    @Override
    public Engine onCreateEngine() {
        return new AionEngine();
    }

    /** 真正的渲染引擎。 */
    private class AionEngine extends Engine implements
            SharedPreferences.OnSharedPreferenceChangeListener,
            MediaPlayer.OnPreparedListener,
            MediaPlayer.OnErrorListener {

        private final Handler handler = new Handler(Looper.getMainLooper());

        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);

        /** 当前已解码的静态图；视频模式下为 null。 */
        private Bitmap bitmap;

        /** 当前视频播放器；静态图模式下为 null。 */
        private MediaPlayer mediaPlayer;

        /** 当前正在使用的路径 / 是否视频（用于避免重复重建）。 */
        private String activePath = "";
        private boolean activeVideo;
        private boolean activeNight;

        private boolean visible;
        private boolean surfaceReady;
        private int surfaceWidth;
        private int surfaceHeight;

        private long lastToken = -1L;
        private boolean nightMode;

        private final ContentObserver nightObserver = new ContentObserver(handler) {
            @Override
            public void onChange(boolean selfChange) {
                onChange(selfChange, null);
            }

            @Override
            public void onChange(boolean selfChange, Uri uri) {
                boolean now = isNight(AionWallpaperService.this);
                if (now != nightMode) {
                    nightMode = now;
                    Log.i(TAG, "night mode changed -> " + now);
                    releaseMedia();
                    activePath = "";
                    redraw();
                }
            }
        };

        AionEngine() {
            nightMode = isNight(AionWallpaperService.this);
        }

        // -----------------------------------------------------------------
        // Engine 生命周期
        // -----------------------------------------------------------------

        @Override
        public void onCreate(SurfaceHolder surfaceHolder) {
            super.onCreate(surfaceHolder);
            // 壁纸不吃触摸事件，避免拦截桌面交互
            setTouchEventsEnabled(false);
            WallpaperPrefs.registerListener(AionWallpaperService.this, this);
            ContentResolver cr = getContentResolver();
            if (cr != null) {
                cr.registerContentObserver(
                        Settings.Secure.getUriFor("ui_night_mode"), false, nightObserver);
            }
            Log.i(TAG, "Engine onCreate, night=" + nightMode);
        }

        @Override
        public void onDestroy() {
            WallpaperPrefs.unregisterListener(AionWallpaperService.this, this);
            ContentResolver cr = getContentResolver();
            if (cr != null) {
                cr.unregisterContentObserver(nightObserver);
            }
            releaseMedia();
            super.onDestroy();
        }

        @Override
        public void onSurfaceCreated(SurfaceHolder holder) {
            super.onSurfaceCreated(holder);
            surfaceReady = true;
            measureSurface(holder);
            redraw();
        }

        @Override
        public void onSurfaceChanged(SurfaceHolder holder, int format, int width, int height) {
            super.onSurfaceChanged(holder, format, width, height);
            surfaceReady = true;
            surfaceWidth = width;
            surfaceHeight = height;
            redraw();
        }

        @Override
        public void onSurfaceRedrawNeeded(SurfaceHolder holder) {
            super.onSurfaceRedrawNeeded(holder);
            surfaceReady = true;
            measureSurface(holder);
            redraw();
        }

        @Override
        public void onVisibilityChanged(boolean visible) {
            super.onVisibilityChanged(visible);
            this.visible = visible;
            if (mediaPlayer != null) {
                try {
                    if (visible && !mediaPlayer.isPlaying()) {
                        mediaPlayer.start();
                    } else if (!visible && mediaPlayer.isPlaying()) {
                        mediaPlayer.pause();
                    }
                } catch (IllegalStateException e) {
                    Log.w(TAG, "visibility video toggle failed: " + e);
                }
            }
        }

        @Override
        public void onSurfaceDestroyed(SurfaceHolder holder) {
            surfaceReady = false;
            visible = false;
            // 必须释放：MediaPlayer 持有 Surface 引用，Bitmap 占内存
            releaseMedia();
            super.onSurfaceDestroyed(holder);
        }

        private void measureSurface(SurfaceHolder holder) {
            if (holder == null) {
                return;
            }
            Surface surface = holder.getSurface();
            if (surface != null && surface.isValid()) {
                android.graphics.Rect frame = holder.getSurfaceFrame();
                if (frame != null && frame.width() > 0 && frame.height() > 0) {
                    surfaceWidth = frame.width();
                    surfaceHeight = frame.height();
                }
            }
        }

        // -----------------------------------------------------------------
        // 配置变化 → 重绘
        // -----------------------------------------------------------------

        @Override
        public void onSharedPreferenceChanged(SharedPreferences prefs, String key) {
            if (key == null || WallpaperPrefs.KEY_ENGINE_REFRESH_TOKEN.equals(key)
                    || WallpaperPrefs.KEY_DAY_PATH.equals(key)
                    || WallpaperPrefs.KEY_NIGHT_PATH.equals(key)
                    || WallpaperPrefs.KEY_DAY_IS_VIDEO.equals(key)
                    || WallpaperPrefs.KEY_NIGHT_IS_VIDEO.equals(key)
                    || WallpaperPrefs.KEY_CROP_FX.equals(key)
                    || WallpaperPrefs.KEY_CROP_FY.equals(key)
                    || WallpaperPrefs.KEY_CROP_ZOOM.equals(key)) {
                // 路径 / 裁剪变化：强制重新解码；纯 zoom 变化下面的 redraw 也会更新矩阵
                if (key != null && !WallpaperPrefs.KEY_CROP_ZOOM.equals(key)) {
                    activePath = "";
                }
                redraw();
            }
        }

        /** 渲染入口：根据昼夜 + prefs 选择图源，静态走 Canvas，视频走 MediaPlayer。 */
        void redraw() {
            if (!surfaceReady || surfaceWidth <= 0 || surfaceHeight <= 0) {
                return;
            }
            final String path = nightMode
                    ? WallpaperPrefs.getNightPath(AionWallpaperService.this)
                    : WallpaperPrefs.getDayPath(AionWallpaperService.this);
            final boolean video = nightMode
                    ? WallpaperPrefs.isNightVideo(AionWallpaperService.this)
                    : WallpaperPrefs.isDayVideo(AionWallpaperService.this);
            activeNight = nightMode;

            if (path == null || path.length() == 0 || !new File(path).exists()) {
                // 没有图源：清成纯黑，不显示旧壁纸残影
                releaseMedia();
                clearSurfaceBlack();
                return;
            }
            if (video) {
                startVideo(path);
            } else {
                drawStatic(path);
            }
        }

        // -----------------------------------------------------------------
        // 静态图：cover 缩放 × zoom + 焦点
        // -----------------------------------------------------------------

        private void drawStatic(String path) {
            releaseMedia();
            if (!path.equals(activePath) || bitmap == null) {
                bitmap = decodeSampled(path, 2048);
                activePath = path;
            }
            if (bitmap == null) {
                clearSurfaceBlack();
                return;
            }

            SurfaceHolder holder = getSurfaceHolder();
            Canvas canvas = null;
            try {
                canvas = holder.lockCanvas();
                if (canvas == null) {
                    return;
                }
                canvas.drawColor(Color.BLACK);

                final int imgW = bitmap.getWidth();
                final int imgH = bitmap.getHeight();
                final float vw = surfaceWidth;
                final float vh = surfaceHeight;

                // cover：图片短边铺满屏幕
                float cover = Math.max(vw / imgW, vh / imgH);
                float zoom = WallpaperPrefs.clampZoom(
                        WallpaperPrefs.getZoom(AionWallpaperService.this));
                if (zoom < WallpaperPrefs.MIN_ZOOM) {
                    zoom = WallpaperPrefs.MIN_ZOOM;
                } else if (zoom > WallpaperPrefs.MAX_ZOOM) {
                    zoom = WallpaperPrefs.MAX_ZOOM;
                }
                float scale = cover * zoom;

                // 焦点 fx/fy（0~1）：0.5=图片中心对准屏幕中心
                float fx = WallpaperPrefs.clampFocus(
                        WallpaperPrefs.getFocusX(AionWallpaperService.this));
                float fy = WallpaperPrefs.clampFocus(
                        WallpaperPrefs.getFocusY(AionWallpaperService.this));
                float tx = vw / 2f - imgW * fx * scale;
                float ty = vh / 2f - imgH * fy * scale;

                Matrix matrix = new Matrix();
                matrix.setScale(scale, scale);
                matrix.postTranslate(tx, ty);
                canvas.drawBitmap(bitmap, matrix, paint);
            } catch (Throwable t) {
                Log.w(TAG, "drawStatic failed: " + t);
            } finally {
                if (canvas != null) {
                    try {
                        holder.unlockCanvasAndPost(canvas);
                    } catch (Throwable t) {
                        Log.w(TAG, "unlockCanvasAndPost failed: " + t);
                    }
                }
            }
        }

        /** inJustDecodeBounds 先量尺寸，再按 max(w,h)/2048 采样，避免 OOM。 */
        private Bitmap decodeSampled(String path, int maxDim) {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(path, bounds);
            int w = bounds.outWidth;
            int h = bounds.outHeight;
            if (w <= 0 || h <= 0) {
                return null;
            }
            int sample = Math.max(1, Math.max(w, h) / maxDim);
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            opts.inPreferredConfig = Bitmap.Config.RGB_565;
            try {
                return BitmapFactory.decodeFile(path, opts);
            } catch (OutOfMemoryError e) {
                Log.w(TAG, "decode OOM, retry with larger sample: " + e);
                opts.inSampleSize = sample * 2;
                return BitmapFactory.decodeFile(path, opts);
            }
        }

        private void clearSurfaceBlack() {
            SurfaceHolder holder = getSurfaceHolder();
            Canvas canvas = null;
            try {
                canvas = holder.lockCanvas();
                if (canvas != null) {
                    canvas.drawColor(Color.BLACK);
                }
            } catch (Throwable t) {
                Log.w(TAG, "clearSurfaceBlack failed: " + t);
            } finally {
                if (canvas != null) {
                    holder.unlockCanvasAndPost(canvas);
                }
            }
        }

        // -----------------------------------------------------------------
        // 视频：MediaPlayer + Surface，循环 + 裁剪填充 + 静音
        // -----------------------------------------------------------------

        private void startVideo(String path) {
            if (path.equals(activePath) && mediaPlayer != null) {
                // 同一个视频只调整可见性，不重建
                return;
            }
            releaseMedia();
            activePath = path;
            MediaPlayer mp = new MediaPlayer();
            try {
                FileInputStream fis = new FileInputStream(path);
                mp.setDataSource(fis.getFD());
                fis.close();
                mp.setSurface(getSurfaceHolder().getSurface());
                mp.setLooping(true);
                mp.setVideoScalingMode(MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING);
                mp.setVolume(0f, 0f);
                mp.setOnPreparedListener(this);
                mp.setOnErrorListener(this);
                mp.prepareAsync();
                mediaPlayer = mp;
                Log.i(TAG, "video prepareAsync: " + path);
            } catch (IOException | IllegalStateException | IllegalArgumentException e) {
                Log.w(TAG, "startVideo failed: " + e);
                try {
                    mp.release();
                } catch (Throwable ignored) {
                }
                mediaPlayer = null;
                clearSurfaceBlack();
            }
        }

        @Override
        public void onPrepared(MediaPlayer mp) {
            if (mp != mediaPlayer) {
                return;
            }
            try {
                mp.start();
                if (!visible) {
                    mp.pause();
                }
            } catch (IllegalStateException e) {
                Log.w(TAG, "video start failed: " + e);
            }
        }

        @Override
        public boolean onError(MediaPlayer mp, int what, int extra) {
            Log.w(TAG, "video error what=" + what + " extra=" + extra);
            releaseMedia();
            clearSurfaceBlack();
            return true;
        }

        /** 统一释放媒体与位图资源。 */
        private void releaseMedia() {
            if (mediaPlayer != null) {
                try {
                    mediaPlayer.setOnPreparedListener(null);
                    mediaPlayer.setOnErrorListener(null);
                    if (mediaPlayer.isPlaying()) {
                        mediaPlayer.stop();
                    }
                } catch (IllegalStateException ignored) {
                }
                try {
                    mediaPlayer.release();
                } catch (Throwable ignored) {
                }
                mediaPlayer = null;
            }
            if (bitmap != null) {
                // 只在切换图源 / 销毁时回收；同路径重绘复用
                bitmap.recycle();
                bitmap = null;
            }
            activePath = "";
        }
    }

    /** Settings.Secure.ui_night_mode == 2 视为夜间；其余（含 0 自动 / 读不到）按日间处理。 */
    static boolean isNight(Context context) {
        try {
            return Settings.Secure.getInt(context.getContentResolver(), "ui_night_mode", 1) == 2;
        } catch (Throwable t) {
            Log.w(TAG, "read ui_night_mode failed, assume day: " + t);
            return false;
        }
    }
}

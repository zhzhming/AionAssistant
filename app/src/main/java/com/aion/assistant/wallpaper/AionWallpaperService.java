package com.aion.assistant.wallpaper;

import android.content.ContentResolver;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.ContentObserver;
import android.graphics.Bitmap;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.service.wallpaper.WallpaperService;
import android.util.Log;
import android.view.Surface;
import android.view.SurfaceHolder;

import java.io.FileInputStream;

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
    private final java.util.Set<AionEngine> engines = new java.util.HashSet<>();

    @Override public void onConfigurationChanged(android.content.res.Configuration config) {
        super.onConfigurationChanged(config);
        for (AionEngine engine : new java.util.ArrayList<>(engines)) engine.nightObserver.onChange(false);
    }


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

        private WallpaperRenderer renderer;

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
        private boolean destroyed, prepared;
        private boolean nightObserverRegistered;
        private final LatestImageLoader imageLoader = new LatestImageLoader();
        private final LatestImageLoader.Callback imageCallback = loaded -> {
            if (destroyed || !surfaceReady || activeVideo) {
                if (loaded != null) loaded.recycle();
                return;
            }
            bitmap = loaded;
            if (loaded == null) clearSurfaceBlack();
            else drawStatic(activePath);
        };
        private boolean forceSourceRefresh;
        private final Runnable redrawTask = () -> {
            if (destroyed) return;
            if (forceSourceRefresh) { forceSourceRefresh = false; releaseMedia(); }
            redraw();
        };

        private final ContentObserver nightObserver = new ContentObserver(handler) {
            @Override
            public void onChange(boolean selfChange) {
                onChange(selfChange, null);
            }

            @Override
            public void onChange(boolean selfChange, Uri uri) {
                if (destroyed || !WallpaperPrefs.isEnabled(AionWallpaperService.this)) return;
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
            engines.add(this);
            // 壁纸不吃触摸事件，避免拦截桌面交互
            setTouchEventsEnabled(false);
            WallpaperPrefs.registerListener(AionWallpaperService.this, this);
            ContentResolver cr = getContentResolver();
            if (cr != null) {
                try {
                    cr.registerContentObserver(Settings.Secure.getUriFor("ui_night_mode"), false, nightObserver);
                    nightObserverRegistered = true;
                } catch (RuntimeException failure) {
                    Log.w(TAG, "wallpaper night observer unavailable", failure);
                }
            }
            Log.i(TAG, "Engine onCreate, night=" + nightMode);
        }

        @Override
        public void onDestroy() {
            destroyed = true;
            surfaceReady = false;
            handler.removeCallbacks(redrawTask);
            imageLoader.close();
            engines.remove(this);
            WallpaperPrefs.unregisterListener(AionWallpaperService.this, this);
            ContentResolver cr = getContentResolver();
            if (cr != null && nightObserverRegistered) {
                try { cr.unregisterContentObserver(nightObserver); }
                catch (RuntimeException failure) { Log.w(TAG, "wallpaper night observer cleanup failed", failure); }
                nightObserverRegistered = false;
            }
            releaseMedia();
            closeRenderer();
            super.onDestroy();
        }

        @Override
        public void onSurfaceCreated(SurfaceHolder holder) {
            super.onSurfaceCreated(holder);
            if (destroyed) return;
            surfaceReady = true;
            measureSurface(holder);
            redraw();
        }

        @Override
        public void onSurfaceChanged(SurfaceHolder holder, int format, int width, int height) {
            super.onSurfaceChanged(holder, format, width, height);
            if (destroyed) return;
            surfaceReady = true;
            surfaceWidth = width;
            surfaceHeight = height;
            redraw();
        }

        @Override
        public void onSurfaceRedrawNeeded(SurfaceHolder holder) {
            super.onSurfaceRedrawNeeded(holder);
            if (destroyed || !surfaceReady) return;
            measureSurface(holder);
            redraw();
        }

        @Override
        public void onVisibilityChanged(boolean visible) {
            super.onVisibilityChanged(visible);
            this.visible = visible;
            if (visible) nightObserver.onChange(false);
            if (mediaPlayer != null && prepared && surfaceReady && !destroyed) {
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
            surfaceWidth = surfaceHeight = 0;
            handler.removeCallbacks(redrawTask);
            // 必须释放：MediaPlayer 持有 Surface 引用，Bitmap 占内存
            releaseMedia();
            closeRenderer();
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
            if (destroyed) return;
            if ((key == null || WallpaperPrefs.KEY_ENABLED.equals(key))
                    && !WallpaperPrefs.isEnabled(AionWallpaperService.this)) {
                // 组件恢复被 ROM 拒绝时，旧 Engine 仍可能存活，不能继续持有解码/渲染资源。
                handler.removeCallbacks(redrawTask);
                forceSourceRefresh = false;
                releaseMedia();
                closeRenderer();
                return;
            }
            boolean source = key == null || WallpaperPrefs.KEY_ENGINE_REFRESH_TOKEN.equals(key)
                    || WallpaperPrefs.KEY_DAY_PATH.equals(key) || WallpaperPrefs.KEY_NIGHT_PATH.equals(key)
                    || WallpaperPrefs.KEY_DAY_IS_VIDEO.equals(key) || WallpaperPrefs.KEY_NIGHT_IS_VIDEO.equals(key);
            if (source || WallpaperPrefs.KEY_CROP_FX.equals(key)
                    || WallpaperPrefs.KEY_CROP_FY.equals(key) || WallpaperPrefs.KEY_CROP_ZOOM.equals(key)) {
                forceSourceRefresh |= source;
                handler.removeCallbacks(redrawTask);
                handler.post(redrawTask); // Merge the keys of one atomic preferences transaction.
            }
        }

        /** 渲染入口：根据昼夜 + prefs 选择图源，静态走 Canvas，视频走 MediaPlayer。 */
        void redraw() {
            if (destroyed || !surfaceReady || surfaceWidth <= 0 || surfaceHeight <= 0
                    || !WallpaperPrefs.isEnabled(AionWallpaperService.this)) {
                return;
            }
            final String path = nightMode
                    ? WallpaperPrefs.getNightPath(AionWallpaperService.this)
                    : WallpaperPrefs.getDayPath(AionWallpaperService.this);
            final boolean video = nightMode
                    ? WallpaperPrefs.isNightVideo(AionWallpaperService.this)
                    : WallpaperPrefs.isDayVideo(AionWallpaperService.this);
            activeNight = nightMode;

            if (path == null || path.length() == 0) {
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
            if (mediaPlayer != null || activeVideo || !path.equals(activePath)) {
                releaseMedia();
                activePath = path;
                activeVideo = false;
                imageLoader.load(path, 2048, imageCallback);
            }
            if (bitmap == null) {
                clearSurfaceBlack();
                return;
            }

            if (!ensureRenderer()) return;
            try {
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

                renderer.drawBitmap(bitmap, scale, tx, ty);
            } catch (RuntimeException failure) {
                renderFailed(failure);
            }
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

        private void clearSurfaceBlack() {
            if (!ensureRenderer()) return;
            try { renderer.clear(); } catch (RuntimeException failure) { renderFailed(failure); }
        }

        // -----------------------------------------------------------------
        // 视频：MediaPlayer + Surface，循环 + 裁剪填充 + 静音
        // -----------------------------------------------------------------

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

        @Override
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

        @Override
        public boolean onError(MediaPlayer mp, int what, int extra) {
            if (mp != mediaPlayer || destroyed || !surfaceReady) return true;
            Log.w(TAG, "video error what=" + what + " extra=" + extra);
            releaseMedia();
            clearSurfaceBlack();
            return true;
        }

        /** 统一释放媒体与位图资源。 */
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
    }

    /** Shared resolver: explicit 1/2 override; automatic/missing follows Configuration. */
    static boolean isNight(Context context) {
        return com.aion.assistant.daynight.DayNightController.isSystemNight(context);
    }
}

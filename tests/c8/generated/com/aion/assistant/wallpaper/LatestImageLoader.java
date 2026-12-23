package com.aion.assistant.wallpaper;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import java.lang.ref.WeakReference;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Bounded, latest-request-only image decoder. Workers never hold a UI/Engine owner. */
public final class LatestImageLoader {
    public interface Callback { void onLoaded(Bitmap bitmap); }
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ThreadPoolExecutor WORK = new ThreadPoolExecutor(2, 2, 30,
            TimeUnit.SECONDS, new ArrayBlockingQueue<Runnable>(4), r -> {
                Thread t = new Thread(r, "aion-image-decode"); t.setDaemon(true); return t;
            }, new ThreadPoolExecutor.AbortPolicy());
    private long generation;
    private boolean closed, running;
    private Request pending;
    private static final class Request {
        final long generation;
        final String path;
        final int maxDim;
        final WeakReference<Callback> callback;
        Request(long generation, String path, int maxDim, Callback callback) {
            this.generation = generation; this.path = path; this.maxDim = maxDim;
            this.callback = new WeakReference<>(callback);
        }
    }
    /** Must be called from the main thread, as must invalidate()/close(). */
    public synchronized void load(String path, int maxDim, Callback callback) {
        if (closed) return;
        Request request = new Request(++generation, path, maxDim, callback);
        pending = request;
        if (running) return;
        running = true;
        try { WORK.execute(this::drain); }
        catch (java.util.concurrent.RejectedExecutionException rejected) {
            running = false; pending = null; deliver(request, null);
        }
    }
    public synchronized void invalidate() { generation++; pending = null; }
    public synchronized void close() { closed = true; invalidate(); }
    private void drain() {
        for (;;) {
            Request request;
            synchronized (this) {
                request = pending; pending = null;
                if (request == null || closed) { running = false; return; }
            }
            Bitmap bitmap = decode(request.path, request.maxDim);
            synchronized (this) {
                if (closed || request.generation != generation) {
                    discard(bitmap); continue;
                }
            }
            deliver(request, bitmap);
        }
    }
    private void deliver(Request request, Bitmap bitmap) {
        // A stale posted result still owns its unpublished bitmap until this runs.
        if (!MAIN.post(() -> {
            Callback callback;
            synchronized (LatestImageLoader.this) {
                callback = !closed && request.generation == generation
                        ? request.callback.get() : null;
            }
            if (callback == null) discard(bitmap);
            else callback.onLoaded(bitmap);
        })) discard(bitmap);
    }
    private static void discard(Bitmap bitmap) {
        if (bitmap != null && !bitmap.isRecycled()) bitmap.recycle();
    }
    /** Bounds and both attempts are protected; power-of-two sampling obeys a hard pixel budget. */
    private static Bitmap decode(String path, int maxDim) {
        if (path == null || path.isEmpty() || maxDim < 1 || maxDim > 2048) return null;
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(path, bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
            int sample = 1;
            while (((long) bounds.outWidth + sample - 1) / sample > maxDim
                    || ((long) bounds.outHeight + sample - 1) / sample > maxDim) {
                if (sample >= (1 << 29)) return null;
                sample *= 2;
            }
            for (int attempt = 0; attempt < 2; attempt++, sample *= 2) {
                try {
                    BitmapFactory.Options options = new BitmapFactory.Options();
                    options.inSampleSize = sample;
                    options.inPreferredConfig = Bitmap.Config.RGB_565;
                    Bitmap bitmap = BitmapFactory.decodeFile(path, options);
                    if (bitmap != null && ((long) bitmap.getWidth() * bitmap.getHeight()
                            > (long) maxDim * maxDim || bitmap.getWidth() > maxDim
                            || bitmap.getHeight() > maxDim)) {
                        discard(bitmap); return null;
                    }
                    return bitmap;
                } catch (OutOfMemoryError exhausted) {
                    Log.w("AionWallpaper", "decode memory budget exhausted");
                }
            }
        } catch (Throwable failure) {
            Log.w("AionWallpaper", "image decode failed: " + failure.getClass().getSimpleName());
        }
        return null;
    }
}

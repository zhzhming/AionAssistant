package com.aion.assistant.ui;

import android.content.Context;
import android.graphics.Bitmap;
import android.os.Handler;
import android.os.Looper;
import android.graphics.Matrix;
import android.os.Bundle;
import android.os.Environment;
import android.util.Log;
import android.view.View;
import android.widget.CompoundButton;
import android.widget.ImageView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.widget.SwitchCompat;

import com.aion.assistant.R;
import com.aion.assistant.wallpaper.WallpaperController;
import com.aion.assistant.wallpaper.WallpaperPrefs;
import com.aion.assistant.wallpaper.LatestImageLoader;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * 车机壁纸设置页：总开关 + 预览裁剪 + 内置壁纸 / 本地图源选择。
 *
 * <p>图源只从应用内文件浏览器选（6 张代码生成的内置壁纸 + 递归扫描
 * /sdcard/Wallpapers、/sdcard/Pictures、/sdcard/Download），不依赖系统文件
 * 管理器 / 图库，不联网、不做付费/激活/在线商城/局域网 HTTP。
 * 业务逻辑在 wallpaper 包内，本页只负责 UI 读写 prefs 与触发切换。</p>
 */
public class WallpaperActivity extends ImmersiveBaseActivity {

    private static final String TAG = "AionWallpaper";

    private SwitchCompat swEnabled;
    private TextView tvState;
    private TextView tvDayPath;
    private TextView tvNightPath;
    private TextView tvCropValues;
    private TextView tvEmptyHint;
    private ImageView ivPreview;
    private SeekBar sbFocusX;
    private SeekBar sbFocusY;
    private SeekBar sbZoom;

    private boolean updatingUi = false;
    private Bitmap previewBitmap;
    private boolean previewDay = true, destroyed, cropDirty, trackingCrop;
    private float draftFx, draftFy, draftZoom;
    private String previewPath;
    private boolean previewVideo;
    private final Handler cropHandler = new Handler(Looper.getMainLooper());
    private final LatestImageLoader imageLoader = new LatestImageLoader();
    private final Runnable saveCrop = this::flushCrop;
    // Keep the callback alive only with its owner; the worker retains a weak reference.
    private final LatestImageLoader.Callback imageCallback = bitmap -> {
        previewBitmap = bitmap;
        ivPreview.setImageBitmap(bitmap);
        tvEmptyHint.setText(bitmap == null ? "图片不可读或解码失败" : "");
        tvEmptyHint.setVisibility(bitmap == null ? View.VISIBLE : View.GONE);
        applyPreviewMatrix();
    };
    private final View.OnLayoutChangeListener previewLayout =
            (v,l,t,r,b,ol,ot,or,ob) -> applyPreviewMatrix();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_wallpaper);

        swEnabled = findViewById(R.id.sw_wallpaper_enabled);
        tvState = findViewById(R.id.tv_wallpaper_state);
        tvDayPath = findViewById(R.id.tv_day_path);
        tvNightPath = findViewById(R.id.tv_night_path);
        tvCropValues = findViewById(R.id.tv_crop_values);
        tvEmptyHint = findViewById(R.id.tv_empty_hint);
        ivPreview = findViewById(R.id.iv_preview);
        sbFocusX = findViewById(R.id.sb_focus_x);
        sbFocusY = findViewById(R.id.sb_focus_y);
        sbZoom = findViewById(R.id.sb_zoom);

        previewDay = savedInstanceState != null ? savedInstanceState.getBoolean("preview_day", true)
                : !WallpaperPrefs.getDayPath(this).isEmpty() || WallpaperPrefs.getNightPath(this).isEmpty();
        draftFx = WallpaperPrefs.getFocusX(this);
        draftFy = WallpaperPrefs.getFocusY(this);
        draftZoom = WallpaperPrefs.getZoom(this);
        ivPreview.addOnLayoutChangeListener(previewLayout);
        bindListeners();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshAll();
    }

    @Override
    protected void onPause() {
        trackingCrop = false;
        flushCrop();
        super.onPause();
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        state.putBoolean("preview_day", previewDay);
        super.onSaveInstanceState(state);
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        imageLoader.close();
        cropHandler.removeCallbacks(saveCrop);
        ivPreview.removeOnLayoutChangeListener(previewLayout);
        // Displayed bitmaps may still be retained by RenderThread; detach and let GC own them.
        ivPreview.setImageBitmap(null);
        previewBitmap = null;
        super.onDestroy();
    }

    private void bindListeners() {
        findViewById(R.id.tv_back).setOnClickListener(v -> finish());

        swEnabled.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton button, boolean checked) {
                if (updatingUi) {
                    return;
                }
                if (checked) {
                    // 保持开关为已读回状态；取消、返回或点外部均不写入偏好。
                    updatingUi = true;
                    swEnabled.setChecked(WallpaperPrefs.isEnabled(WallpaperActivity.this));
                    updatingUi = false;
                    confirmTakeover(WallpaperActivity.this, WallpaperActivity.this::doEnable);
                } else {
                    doDisable();
                }
            }
        });

        tvDayPath.setOnClickListener(v -> showPicker(true));
        tvNightPath.setOnClickListener(v -> showPicker(false));

        findViewById(R.id.tv_refresh).setOnClickListener(v -> {
            WallpaperController.applyCurrent(this);
            toast("已应用 / 刷新壁纸");
            previewPath = null; // Explicit refresh also reloads same-path content.
            refreshAll();
        });

        sbFocusX.setOnSeekBarChangeListener(simpleListener(() -> {
            draftFx = WallpaperPrefs.clampFocus(sbFocusX.getProgress() / 100f);
            updateCropUi();
        }));
        sbFocusY.setOnSeekBarChangeListener(simpleListener(() -> {
            draftFy = WallpaperPrefs.clampFocus(sbFocusY.getProgress() / 100f);
            updateCropUi();
        }));
        sbZoom.setOnSeekBarChangeListener(simpleListener(() -> {
            draftZoom = WallpaperPrefs.clampZoom(sbZoom.getProgress() / 100f);
            updateCropUi();
        }));
    }

    /** SeekBar helper：拖动实时更新数值与预览，松手写进 prefs（apply 即触发引擎重绘）。 */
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

    static void confirmTakeover(android.app.Activity owner, Runnable onConfirm) {
        if (owner instanceof ImmersiveBaseActivity) {
            ((ImmersiveBaseActivity) owner).appCompatImmersiveBuilder()
                    .setTitle("启用车机壁纸")
                    .setMessage("仅在桌面「车模模式」显示。关闭接管后会尝试恢复先前的动态壁纸；"
                            + "若原来是静态壁纸，只能恢复系统默认，不能找回原图。不想替换当前壁纸，请取消。")
                    .setPositiveButton("启用", (dialog, which) -> onConfirm.run())
                    .setNegativeButton("取消", null)
                    .show();
            return;
        }
        new android.app.AlertDialog.Builder(owner)
                .setTitle("启用车机壁纸")
                .setMessage("仅在桌面「车模模式」显示。关闭接管后会尝试恢复先前的动态壁纸；"
                        + "若原来是静态壁纸，只能恢复系统默认，不能找回原图。不想替换当前壁纸，请取消。")
                .setPositiveButton("启用", (dialog, which) -> onConfirm.run())
                .setNegativeButton("取消", null)
                .show();
    }

    private void doEnable() {
        WallpaperPrefs.setEnabled(this, true);
        boolean ok = WallpaperController.attachSelf(this);
        if (!ok) WallpaperPrefs.setEnabled(this, false);
        toast(ok ? "已提交车机壁纸接管请求" : "接管失败，自动接管仍关闭");
        refreshAll();
    }

    private void doDisable() {
        boolean ok = WallpaperController.restoreOriginal(this);
        toast(ok ? "已关闭自动接管，已提交壁纸恢复请求" : "还原失败，请检查系统壁纸设置");
        refreshAll();
    }

    // -----------------------------------------------------------------
    // 图源选择：应用内文件浏览器（不依赖任何外部 App）
    // -----------------------------------------------------------------

    private void showPicker(final boolean day) {
        WallpaperPickerDialog.show(this, day, path -> {
            if (destroyed) return;
            previewDay = day;
            boolean video = path.toLowerCase(Locale.US).endsWith(".mp4");
            WallpaperPrefs.setSource(this, day, path, video);
            previewPath = null;
            WallpaperController.applyCurrent(this);
            refreshAll();
            toast("已选择" + (day ? "日间" : "夜间") + "壁纸：" + new File(path).getName());
        });
    }

    // -----------------------------------------------------------------
    // UI 刷新
    // -----------------------------------------------------------------

    private void refreshAll() {
        boolean enabled = WallpaperPrefs.isEnabled(this);
        if (enabled && !WallpaperController.isOurWallpaper(this)) {
            // 开关已开但系统还没绑定我们的壁纸服务（概览胶囊刚开 / 系统重启掉绑）：
            // 进页面时自动重新接管一次，不用再关一次再开一次
            WallpaperController.applyCurrent(this);
        }
        updatingUi = true;
        swEnabled.setChecked(enabled);
        updatingUi = false;

        tvState.setText("当前：" + (enabled
                ? (WallpaperController.isOurWallpaper(this) ? "已生效" : "已开启，等待系统应用壁纸")
                : "自动接管已关闭"));
        tvState.setTextColor(getResources().getColor(enabled
                ? R.color.ios_green : R.color.ios_subtext));

        tvDayPath.setText(describePath(WallpaperPrefs.getDayPath(this), WallpaperPrefs.isDayVideo(this)));
        tvNightPath.setText(describePath(WallpaperPrefs.getNightPath(this), WallpaperPrefs.isNightVideo(this)));
        updatingUi = true;
        sbFocusX.setProgress(Math.round(draftFx * 100));
        sbFocusY.setProgress(Math.round(draftFy * 100));
        sbZoom.setProgress(Math.round(draftZoom * 100));
        updatingUi = false;
        updateCropUi();
        loadPreview(currentPreviewPath());
    }

    private String describePath(String path, boolean video) {
        if (path == null || path.length() == 0) {
            return "未选择（点击选取）";
        }
        return path + (video ? "（视频）" : "（图片）");
    }

    private String currentPreviewPath() {
        return previewDay ? WallpaperPrefs.getDayPath(this) : WallpaperPrefs.getNightPath(this);
    }

    /** 焦点 + zoom 数值文本，并按 cover×zoom + 焦点把 Bitmap 画进 ImageView（与引擎同一套公式）。 */
    private void updateCropUi() {
        float fx = draftFx;
        float fy = draftFy;
        float zoom = draftZoom;
        tvCropValues.setText(String.format(Locale.US, "水平 %.2f　垂直 %.2f　缩放 %.2f×", fx, fy, zoom));
        applyPreviewMatrix();
    }

    private void loadPreview(String path) {
        boolean video = previewDay ? WallpaperPrefs.isDayVideo(this) : WallpaperPrefs.isNightVideo(this);
        if (path == null) path = "";
        if (path.equals(previewPath) && video == previewVideo) return;
        previewPath = path; previewVideo = video;
        imageLoader.invalidate();
        ivPreview.setImageBitmap(null); previewBitmap = null;
        tvEmptyHint.setVisibility(View.VISIBLE);
        if (path.isEmpty() || video) {
            tvEmptyHint.setText(video ? "视频壁纸（裁剪仅对图片生效）" : "未选择图源（点击日间或夜间选取）");
            return;
        }
        tvEmptyHint.setText("正在加载" + (previewDay ? "日间" : "夜间") + "预览…");
        imageLoader.load(path, 1024, imageCallback);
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

    /**
     * 本地图源枚举（内置壁纸由 WallpaperPickerDialog 单独置顶加入）。
     * 递归 /sdcard/Wallpapers、/sdcard/Pictures 与 /sdcard/Download。
     */
    static List<File> listLocalWallpapers() {
        return listLocalWallpapers(null);
    }

    /** 包含文件共享根目录，按最后修改时间倒序，新上传的壁纸排在最前面。 */
    static List<File> listLocalWallpapers(Context ctx) {
        List<File> result = new ArrayList<>();
        List<String> roots = new ArrayList<>();
        roots.add(new File(Environment.getExternalStorageDirectory(), "Wallpapers").getAbsolutePath());
        roots.add(new File(Environment.getExternalStorageDirectory(), "Pictures").getAbsolutePath());
        roots.add(new File(Environment.getExternalStorageDirectory(), "Download").getAbsolutePath());
        if (ctx != null) {
            try {
                String shared = com.aion.assistant.fileshare.FileSharePrefs.getRootPath(ctx);
                if (shared != null && !shared.trim().isEmpty()) roots.add(shared.trim());
            } catch (Throwable ignored) { }
        }
        List<String> exts = Arrays.asList(".jpg", ".jpeg", ".png", ".bmp", ".webp", ".mp4");
        for (String root : roots) {
            collect(new File(root), exts, result, 0);
        }
        Map<String, File> unique = new LinkedHashMap<>();
        for (File file : result) {
            String key;
            try { key = file.getCanonicalPath(); } catch (IOException e) { key = file.getAbsolutePath(); }
            if (!unique.containsKey(key)) unique.put(key, file);
        }
        List<File> ordered = new ArrayList<>(unique.values());
        Collections.sort(ordered, (a, b) -> {
            int cmp = Long.compare(b.lastModified(), a.lastModified());
            return cmp != 0 ? cmp : a.getAbsolutePath().compareTo(b.getAbsolutePath());
        });
        return ordered;
    }

    private static void collect(File dir, List<String> exts, List<File> out, int depth) {
        if (dir == null || !dir.isDirectory() || depth > 4) {
            return;
        }
        File[] files = dir.listFiles();
        if (files == null) {
            return;
        }
        for (File f : files) {
            if (f.isDirectory()) {
                collect(f, exts, out, depth + 1);
            } else {
                String name = f.getName().toLowerCase(Locale.US);
                for (String ext : exts) {
                    if (name.endsWith(ext)) {
                        out.add(f);
                        break;
                    }
                }
            }
        }
    }

    private void toast(String text) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show();
    }
}

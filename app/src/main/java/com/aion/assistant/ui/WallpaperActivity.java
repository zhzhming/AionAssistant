package com.aion.assistant.ui;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Matrix;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Log;
import android.widget.CompoundButton;
import android.widget.ImageView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.widget.SwitchCompat;

import com.aion.assistant.R;
import com.aion.assistant.wallpaper.WallpaperController;
import com.aion.assistant.wallpaper.WallpaperPrefs;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * 车机壁纸设置页：总开关 + 预览裁剪 + 本地图源选择。
 *
 * <p>只从本地文件选取（/sdcard/Wallpapers、/sdcard/Pictures 递归扫描），
 * 不联网、不做付费/激活/在线商城/局域网 HTTP。
 * 业务逻辑在 wallpaper 包内，本页只负责 UI 读写 prefs 与触发切换。</p>
 */
public class WallpaperActivity extends ImmersiveBaseActivity {

    private static final String TAG = "AionWallpaper";
    private static final int REQUEST_PICK_DAY = 1001;
    private static final int REQUEST_PICK_NIGHT = 1002;

    private SwitchCompat swEnabled;
    private TextView tvState;
    private TextView tvDayPath;
    private TextView tvNightPath;
    private TextView tvCropValues;
    private ImageView ivPreview;
    private SeekBar sbFocusX;
    private SeekBar sbFocusY;
    private SeekBar sbZoom;

    private boolean updatingUi = false;
    private Bitmap previewBitmap;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_wallpaper);

        swEnabled = findViewById(R.id.sw_wallpaper_enabled);
        tvState = findViewById(R.id.tv_wallpaper_state);
        tvDayPath = findViewById(R.id.tv_day_path);
        tvNightPath = findViewById(R.id.tv_night_path);
        tvCropValues = findViewById(R.id.tv_crop_values);
        ivPreview = findViewById(R.id.iv_preview);
        sbFocusX = findViewById(R.id.sb_focus_x);
        sbFocusY = findViewById(R.id.sb_focus_y);
        sbZoom = findViewById(R.id.sb_zoom);

        bindListeners();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshAll();
    }

    @Override
    protected void onDestroy() {
        if (previewBitmap != null && !previewBitmap.isRecycled()) {
            previewBitmap.recycle();
            previewBitmap = null;
        }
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
                    // 按需求：开启前提示可见范围
                    new android.app.AlertDialog.Builder(WallpaperActivity.this)
                            .setTitle("启用车机壁纸")
                            .setMessage("仅在桌面『车模模式』下可见；地图模式会被地图盖住。")
                            .setPositiveButton("继续", (d, w) -> doEnable())
                            .setNegativeButton("取消", (d, w) -> {
                                updatingUi = true;
                                swEnabled.setChecked(false);
                                updatingUi = false;
                            })
                            .show();
                } else {
                    doDisable();
                }
            }
        });

        tvDayPath.setOnClickListener(v ->
                startActivityForResult(buildPickerIntent(), REQUEST_PICK_DAY));
        tvNightPath.setOnClickListener(v ->
                startActivityForResult(buildPickerIntent(), REQUEST_PICK_NIGHT));

        findViewById(R.id.tv_refresh).setOnClickListener(v -> {
            WallpaperController.applyCurrent(this);
            toast("已应用 / 刷新壁纸");
            refreshAll();
        });

        sbFocusX.setOnSeekBarChangeListener(simpleListener(() -> {
            WallpaperPrefs.setFocusX(this, sbFocusX.getProgress() / 100f);
            updateCropUi();
        }));
        sbFocusY.setOnSeekBarChangeListener(simpleListener(() -> {
            WallpaperPrefs.setFocusY(this, sbFocusY.getProgress() / 100f);
            updateCropUi();
        }));
        sbZoom.setOnSeekBarChangeListener(simpleListener(() -> {
            WallpaperPrefs.setZoom(this, sbZoom.getProgress() / 100f);
            updateCropUi();
        }));
    }

    /** SeekBar helper：拖动实时更新数值与预览，松手写进 prefs（apply 即触发引擎重绘）。 */
    private SeekBar.OnSeekBarChangeListener simpleListener(final Runnable onProgress) {
        return new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (fromUser) {
                    onProgress.run();
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                onProgress.run();
            }
        };
    }

    private void doEnable() {
        WallpaperPrefs.setEnabled(this, true);
        boolean ok = WallpaperController.attachSelf(this);
        toast(ok ? "已接管壁纸（桌面车模模式可见）" : "接管失败：系统拒绝设置壁纸组件");
        refreshAll();
    }

    private void doDisable() {
        WallpaperPrefs.setEnabled(this, false);
        boolean ok = WallpaperController.restoreOriginal(this);
        toast(ok ? "已关闭，原壁纸已还原" : "还原失败，请检查系统壁纸设置");
        refreshAll();
    }

    // -----------------------------------------------------------------
    // 图源选择：系统文件选择器（限定本地，不联网）
    // -----------------------------------------------------------------

    private Intent buildPickerIntent() {
        Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
        intent.setType("*/*");
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        return Intent.createChooser(intent, "选择本地壁纸（Wallpapers / Pictures）");
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != Activity.RESULT_OK || data == null || data.getData() == null) {
            return;
        }
        Uri uri = data.getData();
        String path = resolvePath(uri);
        if (path == null || path.length() == 0) {
            toast("无法解析文件路径，请从 /sdcard/Wallpapers 或 /sdcard/Pictures 选择");
            return;
        }
        boolean video = path.toLowerCase(Locale.US).endsWith(".mp4");
        if (requestCode == REQUEST_PICK_DAY) {
            WallpaperPrefs.setDayPath(this, path);
            WallpaperPrefs.setDayVideo(this, video);
        } else if (requestCode == REQUEST_PICK_NIGHT) {
            WallpaperPrefs.setNightPath(this, path);
            WallpaperPrefs.setNightVideo(this, video);
        }
        loadPreview(path);
        WallpaperController.applyCurrent(this);
        refreshAll();
    }

    /** 把 content:// 或 file:// 转成真实路径；只接受本地文件路径。 */
    private String resolvePath(Uri uri) {
        if ("file".equals(uri.getScheme())) {
            return uri.getPath();
        }
        String[] projection = {MediaStore.Images.Media.DATA};
        ContentResolver cr = getContentResolver();
        try (Cursor cursor = cr.query(uri, projection, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int idx = cursor.getColumnIndex(MediaStore.Images.Media.DATA);
                if (idx >= 0) {
                    return cursor.getString(idx);
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "resolvePath failed: " + t);
        }
        return uri.getPath();
    }

    // -----------------------------------------------------------------
    // UI 刷新
    // -----------------------------------------------------------------

    private void refreshAll() {
        boolean enabled = WallpaperPrefs.isEnabled(this);
        updatingUi = true;
        swEnabled.setChecked(enabled);
        updatingUi = false;

        tvState.setText("当前：" + (enabled
                ? (WallpaperController.isOurWallpaper(this) ? "已接管（壁纸服务运行中）" : "已开启，等待系统 bind")
                : "未启用（原壁纸保留）"));
        tvState.setTextColor(getResources().getColor(enabled
                ? R.color.ios_green : R.color.ios_subtext));

        tvDayPath.setText(describePath(WallpaperPrefs.getDayPath(this), WallpaperPrefs.isDayVideo(this)));
        tvNightPath.setText(describePath(WallpaperPrefs.getNightPath(this), WallpaperPrefs.isNightVideo(this)));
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
        String path = WallpaperPrefs.getDayPath(this);
        if (path == null || path.length() == 0) {
            path = WallpaperPrefs.getNightPath(this);
        }
        return path;
    }

    /** 焦点 + zoom 数值文本，并按 cover×zoom + 焦点把 Bitmap 画进 ImageView（与引擎同一套公式）。 */
    private void updateCropUi() {
        float fx = WallpaperPrefs.getFocusX(this);
        float fy = WallpaperPrefs.getFocusY(this);
        float zoom = WallpaperPrefs.getZoom(this);
        tvCropValues.setText(String.format(Locale.US, "fx=%.2f fy=%.2f zoom=%.2f×", fx, fy, zoom));
        applyPreviewMatrix();
    }

    private void loadPreview(String path) {
        if (previewBitmap != null && !previewBitmap.isRecycled()) {
            previewBitmap.recycle();
        }
        previewBitmap = null;
        ivPreview.setImageBitmap(null);
        if (path == null || path.length() == 0 || !new File(path).exists()) {
            return;
        }
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(path, bounds);
            int sample = Math.max(1, Math.max(bounds.outWidth, bounds.outHeight) / 1024);
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            previewBitmap = BitmapFactory.decodeFile(path, opts);
            ivPreview.setImageBitmap(previewBitmap);
            applyPreviewMatrix();
        } catch (Throwable t) {
            Log.w(TAG, "loadPreview failed: " + t);
        }
    }

    private void applyPreviewMatrix() {
        if (previewBitmap == null || ivPreview.getWidth() <= 0) {
            return;
        }
        int vw = ivPreview.getWidth();
        int vh = ivPreview.getHeight();
        int iw = previewBitmap.getWidth();
        int ih = previewBitmap.getHeight();
        float cover = Math.max((float) vw / iw, (float) vh / ih);
        float scale = cover * WallpaperPrefs.getZoom(this);
        float fx = WallpaperPrefs.getFocusX(this);
        float fy = WallpaperPrefs.getFocusY(this);
        Matrix m = new Matrix();
        m.setScale(scale, scale);
        m.postTranslate(vw / 2f - iw * fx * scale, vh / 2f - ih * fy * scale);
        ivPreview.setImageMatrix(m);
    }

    /**
     * 本地图源枚举（供用户确认有哪些可选；选择走 ACTION_GET_CONTENT，
     * 这里的方法给未来「列表直选」复用，不触发全盘扫描）。
     * 只递归 /sdcard/Wallpapers 与 /sdcard/Pictures。
     */
    static List<File> listLocalWallpapers() {
        List<File> result = new ArrayList<>();
        String[] roots = {
                new File(Environment.getExternalStorageDirectory(), "Wallpapers").getAbsolutePath(),
                new File(Environment.getExternalStorageDirectory(), "Pictures").getAbsolutePath()
        };
        List<String> exts = Arrays.asList(".jpg", ".jpeg", ".png", ".bmp", ".webp", ".mp4");
        for (String root : roots) {
            collect(new File(root), exts, result, 0);
        }
        Collections.sort(result, (a, b) -> a.getAbsolutePath().compareTo(b.getAbsolutePath()));
        return result;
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

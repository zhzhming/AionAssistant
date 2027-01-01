package com.aion.assistant.ui;

import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.widget.ArrayAdapter;
import android.widget.Toast;

import com.aion.assistant.wallpaper.BuiltinWallpapers;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * 应用内壁纸文件浏览器：不依赖系统文件管理器 / 图库（ACTION_GET_CONTENT）。
 *
 * <p>列表分两段：顶部固定 6 张代码生成的内置壁纸，其后递归扫描
 * /sdcard/Wallpapers、/sdcard/Pictures、/sdcard/Download 的
 * jpg/jpeg/png/bmp/webp/mp4 文件。点击任一条目直接回调选中路径。</p>
 */
final class WallpaperPickerDialog {

    interface OnPickListener {
        void onPicked(String path);
    }

    private WallpaperPickerDialog() {
    }

    static void show(Context context, boolean day, final OnPickListener listener) {
        // 内置壁纸按需生成（已存在则复用，路径稳定）
        BuiltinWallpapers.ensureGenerated(context);

        final List<String> paths = new ArrayList<>();
        final List<String> labels = new ArrayList<>();

        File builtinDir = BuiltinWallpapers.directory(context);
        for (int i = 0; i < BuiltinWallpapers.FILE_NAMES.length; i++) {
            File f = new File(builtinDir, BuiltinWallpapers.FILE_NAMES[i]);
            if (f.exists()) {
                paths.add(f.getAbsolutePath());
                labels.add("★ " + BuiltinWallpapers.DISPLAY_NAMES[i]);
            }
        }

        List<File> local = WallpaperActivity.listLocalWallpapers(context);
        for (File f : local) {
            paths.add(f.getAbsolutePath());
            labels.add(f.getName() + "   ·   " + f.getParent());
        }

        if (paths.isEmpty()) {
            Toast.makeText(context, "暂无可选壁纸", Toast.LENGTH_SHORT).show();
            return;
        }

        ArrayAdapter<String> adapter = new ArrayAdapter<>(context,
                android.R.layout.simple_list_item_1, labels);
        final String title = day ? "选择日间壁纸" : "选择夜间壁纸";
        DialogInterface.OnClickListener pick = new DialogInterface.OnClickListener() {
            @Override
            public void onClick(DialogInterface dialog, int which) {
                if (which >= 0 && which < paths.size()) {
                    listener.onPicked(paths.get(which));
                }
            }
        };
        DialogInterface.OnClickListener upload = (d, which) ->
                WallpaperUploadDialog.show(context, () -> show(context, day, listener));
        if (context instanceof ImmersiveBaseActivity) {
            ((ImmersiveBaseActivity) context).appCompatImmersiveBuilder()
                    .setTitle(title)
                    .setAdapter(adapter, pick)
                    .setNeutralButton("手机传图", upload)
                    .setNegativeButton("取消", null)
                    .show();
            return;
        }
        new AlertDialog.Builder(context)
                .setTitle(title)
                .setAdapter(adapter, pick)
                .setNeutralButton("手机传图", upload)
                .setNegativeButton("取消", null)
                .show();
    }
}

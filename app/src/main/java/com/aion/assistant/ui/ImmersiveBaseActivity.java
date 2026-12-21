package com.aion.assistant.ui;

import android.os.Bundle;
import android.view.View;
import android.view.Window;

import androidx.appcompat.app.AppCompatActivity;

/**
 * 沉浸全屏基类：所有页面统一套用 SYSTEM_UI_FLAG 六件套（隐藏状态栏/导航栏 + sticky 沉浸）。
 *
 * 背景（2026-12-21 车机实测）：
 *  - v0.3.4 只在 MainActivity 里 setSystemUiVisibility；点开子页面（系统工具等）后
 *    flags 丢失 → 车机底部栏/状态栏会重新冒出来，显示不稳定。
 *  - 现在所有 Activity 都继承本类：onCreate 与 onWindowFocusChanged 各应用一次 flags，
 *    切来切去都是全屏。
 */
public class ImmersiveBaseActivity extends AppCompatActivity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        applyImmersiveFullscreen();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            applyImmersiveFullscreen();
        }
    }

    /** 全部页面统一用的沉浸全屏 flags。 */
    private static final int IMMERSIVE_FLAGS = View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
            | View.SYSTEM_UI_FLAG_FULLSCREEN
            | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY;

    protected void applyImmersiveFullscreen() {
        View decor = getWindow().getDecorView();
        decor.setSystemUiVisibility(IMMERSIVE_FLAGS);
    }

    /**
     * 给任意 Window（尤其是 Dialog 的独立窗口）也套上沉浸 flags。
     * AlertDialog 弹出的窗口是独立 Window，不会继承 Activity 的 flags →
     * 弹窗一出现系统状态栏/导航栏就会冒出来（v0.3.6 用户反馈「全屏不稳定」）。
     */
    protected static void applyImmersiveToWindow(Window window) {
        if (window == null) {
            return;
        }
        window.getDecorView().setSystemUiVisibility(IMMERSIVE_FLAGS);
    }

    /** 弹窗也全屏的 android.app.AlertDialog.Builder（create() 时先套 flags，避免弹窗瞬间闪出系统栏）。 */
    protected android.app.AlertDialog.Builder immersiveBuilder() {
        return new android.app.AlertDialog.Builder(this) {
            @Override
            public android.app.AlertDialog create() {
                android.app.AlertDialog dialog = super.create();
                applyImmersiveToWindow(dialog.getWindow());
                return dialog;
            }

            @Override
            public android.app.AlertDialog show() {
                android.app.AlertDialog dialog = super.show();
                applyImmersiveToWindow(dialog.getWindow());
                return dialog;
            }
        };
    }

    /** 弹窗也全屏的 androidx.appcompat.app.AlertDialog.Builder（create() 时先套 flags，避免弹窗瞬间闪出系统栏）。 */
    protected androidx.appcompat.app.AlertDialog.Builder appCompatImmersiveBuilder() {
        return new androidx.appcompat.app.AlertDialog.Builder(this) {
            @Override
            public androidx.appcompat.app.AlertDialog create() {
                androidx.appcompat.app.AlertDialog dialog = super.create();
                applyImmersiveToWindow(dialog.getWindow());
                return dialog;
            }

            @Override
            public androidx.appcompat.app.AlertDialog show() {
                androidx.appcompat.app.AlertDialog dialog = super.show();
                applyImmersiveToWindow(dialog.getWindow());
                return dialog;
            }
        };
    }
}

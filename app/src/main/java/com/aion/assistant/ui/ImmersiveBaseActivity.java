package com.aion.assistant.ui;

import android.os.Bundle;
import android.view.View;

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
    protected void applyImmersiveFullscreen() {
        View decor = getWindow().getDecorView();
        int flags = View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY;
        decor.setSystemUiVisibility(flags);
    }
}

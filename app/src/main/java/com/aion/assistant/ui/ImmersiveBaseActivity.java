package com.aion.assistant.ui;

import android.os.Bundle;
import android.os.Handler;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.AbsListView;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

import androidx.appcompat.app.AppCompatActivity;

import com.aion.assistant.display.DisplayController;

/**
 * 沉浸全屏基类：v0.5.1 起，沉浸改成「app 内粘性沉浸（immersive sticky）」。
 *
 * 背景（2026-12-21 车机实测）：
 *  - v0.3.4 只在 MainActivity 里 setSystemUiVisibility；点开子页面（系统工具等）后
 *    flags 丢失 → 车机底部栏/状态栏会重新冒出来，显示不稳定。
 *  - v0.5.0 的显示调优开关写全局 Settings.Global policy_control="immersive.full=*"，
 *    连 App 自己的开关按钮都被藏掉，用户退不出来（死锁）。
 *  - v0.5.1：不再碰全局 policy_control，改用 View 级 flags + SharedPreferences 标记，
 *    沉浸只在 App 内生效：从屏幕底部上滑临时显示系统栏，约 2 秒后自动隐藏；
 *    退出 App / 关掉开关，系统栏立刻恢复，绝不死锁。
 */
public class ImmersiveBaseActivity extends AppCompatActivity {

    /** 上滑显示系统栏后，隔多久重新套上 sticky flags（保证 2 秒自动隐藏） */
    private static final long REHIDE_DELAY_MS = 2000L;

    /** 粘性沉浸 flags：上滑临时显示上下系统栏，随后自动隐藏（Android 4.4+ 标准行为）。 */
    private static final int IMMERSIVE_FLAGS = View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
            | View.SYSTEM_UI_FLAG_FULLSCREEN
            | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY;

    /** 轻量的主线程 Handler：只用来做「2 秒后重新隐藏」这一次延时。 */
    private final Handler uiHandler = new Handler();

    /** 延时重隐任务：粘性沉浸默认 2-3 秒自动隐藏，这里精确收敛到 2 秒。 */
    private final Runnable rehideRunnable = new Runnable() {
        @Override
        public void run() {
            applyImmersiveFullscreen();
        }
    };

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

    /** 本页创建时生效的昼夜状态；跟随车机时昼夜变了就 recreate 换肤。 */
    private Boolean appliedNight;

    @Override
    protected void onResume() {
        super.onResume();
        applyImmersiveFullscreen();
        boolean night = ThemeManager.isNight(this);
        if (appliedNight == null) {
            appliedNight = night;
        } else if (appliedNight != night) {
            appliedNight = night;
            recreate();
            return;
        }
        // 其他页面只跟随配色换肤（背景/卡片/文字），布局不动
        getWindow().getDecorView().post(() -> {
            View content = findViewById(android.R.id.content);
            ThemeManager.recolor(this, content);
            hookListViews(content);
        });
    }

    /** 已挂滚动补换肤的列表，避免 onResume 重复挂。 */
    private final Set<AbsListView> hookedLists =
            Collections.newSetFromMap(new IdentityHashMap<>());

    /**
     * 列表滚动/数据变化后新绑定、回收的行不在 onResume 换肤范围内（深色下会露浅色文字），
     * 给页面内所有 AbsListView 挂滚动监听：AbsListView 每次 layoutChildren 后都会回调
     * onScroll，此时可见行已绑定完，逐行补套当前配色。一处覆盖全部列表页。
     * 现有列表页均未自设 OnScrollListener，不会覆盖其逻辑。
     */
    private void hookListViews(View v) {
        if (v instanceof AbsListView) {
            AbsListView list = (AbsListView) v;
            if (hookedLists.add(list)) {
                list.setOnScrollListener(new AbsListView.OnScrollListener() {
                    @Override
                    public void onScrollStateChanged(AbsListView view, int scrollState) {}

                    @Override
                    public void onScroll(AbsListView view, int firstVisibleItem,
                                         int visibleItemCount, int totalItemCount) {
                        for (int i = 0; i < view.getChildCount(); i++) {
                            ThemeManager.recolorRow(ImmersiveBaseActivity.this,
                                    view.getChildAt(i));
                        }
                    }
                });
            }
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                hookListViews(g.getChildAt(i));
            }
        }
    }

    @Override
    protected void onPause() {
        uiHandler.removeCallbacks(rehideRunnable);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        uiHandler.removeCallbacks(rehideRunnable);
        super.onDestroy();
    }

    /**
     * 按用户开关决定当前页面是否沉浸：
     * - 开启 → 套 sticky flags（App 内全屏，上滑临时显示系统栏，2 秒后自动隐）；
     * - 关闭 → SYSTEM_UI_FLAG_VISIBLE，状态栏 / 导航栏立刻回来。
     */
    protected void applyImmersiveFullscreen() {
        View decor = getWindow().getDecorView();
        if (DisplayController.isAppImmersiveEnabled(this)) {
            decor.setSystemUiVisibility(IMMERSIVE_FLAGS);
            // 系统 sticky 自动隐藏通常 2-3 秒；这里补一个 2 秒定时重新套 flags。
            uiHandler.removeCallbacks(rehideRunnable);
            uiHandler.postDelayed(rehideRunnable, REHIDE_DELAY_MS);
        } else {
            uiHandler.removeCallbacks(rehideRunnable);
            decor.setSystemUiVisibility(View.SYSTEM_UI_FLAG_VISIBLE);
        }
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

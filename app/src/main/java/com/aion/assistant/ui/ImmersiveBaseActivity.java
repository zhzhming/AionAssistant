package com.aion.assistant.ui;

import android.os.Bundle;
import android.os.Handler;
import android.os.SystemClock;
import android.view.MotionEvent;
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
 *    沉浸只在 App 内生效：原生边缘手势由 ROM 处理；本页面另提供底边上滑临时显示兜底；
 *    退出 App / 关掉开关，系统栏立刻恢复，绝不死锁。
 */
public class ImmersiveBaseActivity extends AppCompatActivity {

    /** 仅应用内底边手势兜底使用此时长；原生 transient 栏由系统计时。 */
    private static final long REHIDE_DELAY_MS = 2000L;

    /** 原生 sticky flags；底部是否触发取决于 ROM 是否有底部导航栏。 */
    private static final int IMMERSIVE_FLAGS = View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
            | View.SYSTEM_UI_FLAG_FULLSCREEN
            | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY;

    /** 临时显示时保留布局标志，避免内容因系统栏出现而跳动。 */
    private static final int REVEALED_FLAGS = View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN;
    private static final float BOTTOM_EDGE_DP = 24f;
    private static final float REVEAL_DISTANCE_DP = 48f;
    private static final long REVEAL_GESTURE_TIMEOUT_MS = 600L;
    private long revealUntilUptime;
    private boolean trackingBottomSwipe;
    private boolean consumingBottomSwipe;
    private float bottomDownX;
    private float bottomDownY;

    /** 主线程 Handler：只在明确临时呼出后安排一次重隐，不轮询重套 flags。 */
    private final Handler uiHandler = new Handler();

    /** 临时显示截止后重隐；未发生手势时不调度。 */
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
    private final android.database.ContentObserver nightObserver =
            new android.database.ContentObserver(uiHandler) {
        @Override public void onChange(boolean selfChange) {
            if (isFinishing() || isDestroyed()) return;
            boolean now = ThemeManager.isNight(ImmersiveBaseActivity.this);
            if (appliedNight != null && appliedNight.booleanValue() != now) {
                appliedNight = now;
                recreate();
            }
        }
    };
    private boolean observingNight;


    @Override
    protected void onResume() {
        super.onResume();
        if (!observingNight) {
            getContentResolver().registerContentObserver(
                    android.provider.Settings.Secure.getUriFor("ui_night_mode"), false, nightObserver);
            observingNight = true;
        }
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
        if (observingNight) {
            getContentResolver().unregisterContentObserver(nightObserver);
            observingNight = false;
        }
        uiHandler.removeCallbacks(rehideRunnable);
        revealUntilUptime = 0L;
        trackingBottomSwipe = false;
        consumingBottomSwipe = false;
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        uiHandler.removeCallbacks(rehideRunnable);
        super.onDestroy();
    }

    /**
     * 按用户开关决定当前页面是否沉浸：
     * - 开启 → 正常套 sticky flags；底边手势兜底呼出期间保留约 2 秒可见窗口；
     * - 关闭 → SYSTEM_UI_FLAG_VISIBLE，状态栏 / 导航栏立刻回来。
     */
    protected void applyImmersiveFullscreen() {
        View decor = getWindow().getDecorView();
        boolean immersive = DisplayController.isAppImmersiveEnabled(this);
        uiHandler.removeCallbacks(rehideRunnable);
        long remaining = revealUntilUptime - SystemClock.uptimeMillis();
        if (immersive && remaining > 0L) {
            // FLAG_FULLSCREEN 与 View.FULLSCREEN 都必须解除，否则顶部状态栏仍可能隐藏。
            getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_FULLSCREEN);
            decor.setSystemUiVisibility(REVEALED_FLAGS);
            uiHandler.postDelayed(rehideRunnable, remaining);
        } else if (immersive) {
            revealUntilUptime = 0L;
            getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_FULLSCREEN);
            decor.setSystemUiVisibility(IMMERSIVE_FLAGS);
        } else {
            revealUntilUptime = 0L;
            getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_FULLSCREEN);
            decor.setSystemUiVisibility(View.SYSTEM_UI_FLAG_VISIBLE);
        }
    }

    /**
     * 车机可能没有标准底部导航栏，AOSP 此时不会发起底部 transient 请求。
     * 只对送达本 Activity 的底边单指上滑提供兜底；不写 policy_control、不拦其他 App。
     * 系统/厂商若先截走整段触摸，本地回调无法补救，需实车核实。
     */
    @Override
    public boolean dispatchTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            consumingBottomSwipe = false;
            float height = getWindow().getDecorView().getHeight();
            float density = getResources().getDisplayMetrics().density;
            bottomDownX = event.getX();
            bottomDownY = event.getY();
            trackingBottomSwipe = DisplayController.isAppImmersiveEnabled(this)
                    && height > 0 && bottomDownY >= height - BOTTOM_EDGE_DP * density
                    && bottomDownY <= height;
        } else if (action == MotionEvent.ACTION_POINTER_DOWN) {
            trackingBottomSwipe = false;
        } else if (action == MotionEvent.ACTION_MOVE && trackingBottomSwipe
                && event.getPointerCount() == 1) {
            float rise = bottomDownY - event.getY();
            float drift = Math.abs(event.getX() - bottomDownX);
            float density = getResources().getDisplayMetrics().density;
            long elapsed = event.getEventTime() - event.getDownTime();
            if (elapsed > REVEAL_GESTURE_TIMEOUT_MS || drift > REVEAL_DISTANCE_DP * density) {
                trackingBottomSwipe = false;
            } else if (rise >= REVEAL_DISTANCE_DP * density && rise > drift
                    && DisplayController.isAppImmersiveEnabled(this)) {
                trackingBottomSwipe = false;
                consumingBottomSwipe = true;
                // 只在手势识别成功后取消子 View 触摸，防止底部按钮误触；普通滚动照常传递。
                MotionEvent cancel = MotionEvent.obtain(event);
                cancel.setAction(MotionEvent.ACTION_CANCEL);
                super.dispatchTouchEvent(cancel);
                cancel.recycle();
                revealUntilUptime = SystemClock.uptimeMillis() + REHIDE_DELAY_MS;
                applyImmersiveFullscreen();
            }
        }
        boolean consumed = consumingBottomSwipe;
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            trackingBottomSwipe = false;
            consumingBottomSwipe = false;
        }
        return consumed || super.dispatchTouchEvent(event);
    }

    /**
     * 给任意 Window（尤其是 Dialog 的独立窗口）也套上沉浸 flags。
     * AlertDialog 弹出的窗口是独立 Window，不会继承 Activity 的 flags →
     * 弹窗一出现系统状态栏/导航栏就会冒出来（v0.3.6 用户反馈「全屏不稳定」）。
     */
    protected void applyImmersiveToWindow(Window window) {
        if (window == null) {
            return;
        }
        boolean immersive = DisplayController.isAppImmersiveEnabled(this);
        if (immersive) window.addFlags(android.view.WindowManager.LayoutParams.FLAG_FULLSCREEN);
        else window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_FULLSCREEN);
        window.getDecorView().setSystemUiVisibility(immersive ? IMMERSIVE_FLAGS : View.SYSTEM_UI_FLAG_VISIBLE);
    }

    /**
     * 弹窗期间保持沉浸（T12① 修复）：show() 之前先给弹窗窗口加 FLAG_NOT_FOCUSABLE + FLAG_FULLSCREEN，
     * 避免弹窗抢焦点触发系统栏闪出；show() 后立刻套 flags，并等首帧 attached 把 IMMERSIVE_FLAGS
     * 同步给 WindowManagerService 之后再清掉 FLAG_NOT_FOCUSABLE，接回返回键与输入焦点。
     * 注意：show() 之前不要调 getDecorView()，以免干扰 AlertDialog.onCreate 里的 requestFeature。
     */
    protected void showDialogImmersive(android.app.Dialog dialog) {
        if (dialog == null) {
            return;
        }
        Window window = dialog.getWindow();
        boolean immersive = DisplayController.isAppImmersiveEnabled(this);
        if (immersive && window != null) {
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                    | android.view.WindowManager.LayoutParams.FLAG_FULLSCREEN);
        }
        dialog.show();
        applyImmersiveToWindow(window);
        if (immersive && window != null) {
            window.getDecorView().post(() -> {
                if (window.getDecorView().isAttachedToWindow()) {
                    window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE);
                    applyImmersiveToWindow(window);
                }
            });
        }
    }

    /** 弹窗也全屏的 android.app.AlertDialog.Builder（show() 统一走 showDialogImmersive，避免弹窗瞬间闪出系统栏）。 */
    protected android.app.AlertDialog.Builder immersiveBuilder() {
        return new android.app.AlertDialog.Builder(this) {
            @Override
            public android.app.AlertDialog create() {
                return super.create();
            }

            @Override
            public android.app.AlertDialog show() {
                android.app.AlertDialog dialog = create();
                showDialogImmersive(dialog);
                return dialog;
            }
        };
    }

    /** 弹窗也全屏的 androidx.appcompat.app.AlertDialog.Builder（show() 统一走 showDialogImmersive，避免弹窗瞬间闪出系统栏）。 */
    protected androidx.appcompat.app.AlertDialog.Builder appCompatImmersiveBuilder() {
        return new androidx.appcompat.app.AlertDialog.Builder(this) {
            @Override
            public androidx.appcompat.app.AlertDialog create() {
                return super.create();
            }

            @Override
            public androidx.appcompat.app.AlertDialog show() {
                androidx.appcompat.app.AlertDialog dialog = create();
                showDialogImmersive(dialog);
                return dialog;
            }
        };
    }
}

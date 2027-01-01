package com.aion.assistant.ui;

import android.animation.ValueAnimator;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.KeyEvent;
import android.view.ViewConfiguration;
import android.view.View;
import android.view.ViewGroup;
import android.view.View.MeasureSpec;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import com.aion.assistant.R;
import com.aion.assistant.backkey.BackKeyPrefs;
import com.aion.assistant.backkey.BackKeyService;
import com.aion.assistant.fileshare.FileShareService;
import com.aion.assistant.fileshare.FileSharePrefs;
import com.aion.assistant.fileshare.FileShareServer;
import com.aion.assistant.wallpaper.WallpaperController;
import com.aion.assistant.wallpaper.WallpaperPrefs;
import com.aion.assistant.core.AdbController;
import com.aion.assistant.daynight.DayNightController;
import com.aion.assistant.daynight.LampObserverService;
import com.aion.assistant.display.DisplayController;
import com.aion.assistant.tools.SystemTools;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * iOS / Apple 风格主界面 —— 横屏车机首页（分类排版）。
 *
 * v0.3.4 改动：
 *  - 全屏沉浸（占满屏）：theme windowFullscreen + 沉浸 flags（onCreate/onWindowFocusChanged）
 *  - 分类格子改用「按行 LinearLayout」拼（修 B-003：GridView 套 ScrollView 在真车上第 5 项被裁）
 *  - ADB 开关：写后读回，明确 Toast「✅ ADB 已开启 / 已关闭」（修 B-001）
 *  - 首次安装打开 App 自动打开 ADB + 「已打开 ADB」Toast（B-004）
 *  - 回到车机主页：系统控制里加「⌂ 回主页」入口；MainActivity 双击返回键退到车机主页
 */
public class MainActivity extends ImmersiveBaseActivity {

    private static final String PREFS_NAME = "aion_assistant_prefs";
    private static final String KEY_FIRST_ADB_DONE = "first_adb_auto_done";
    private static final long DOUBLE_BACK_INTERVAL_MS = 2000L;

    private TextView tvHeaderStatus;
    private long lastBackTime = 0L;
    /** 胶囊开关的同步控制器读写用这个线程池，绝不阻塞主线程（静态：SyncToggle 是静态类） */
    private static final java.util.concurrent.ExecutorService toggleExecutor =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "home-toggle");
                t.setDaemon(true);
                return t;
            });
    /** 页面统计与进程/应用扫描专用线程池，与开关队列隔离，防止相互排队卡顿（B-01） */
    private static final java.util.concurrent.ExecutorService statsExecutor =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "home-stats");
                t.setDaemon(true);
                return t;
            });
    private static final android.os.Handler mainHandler = new android.os.Handler(android.os.Looper.getMainLooper());

    /** 给静态开关实现用的 Application Context（不持有 Activity，避免泄漏） */
    private static Context appCtx() {
        return appContext;
    }

    private static Context appContext;

    @Override
    protected void attachBaseContext(Context newBase) {
        super.attachBaseContext(newBase);
        Context app = newBase.getApplicationContext();
        if (app != null) appContext = app;
    }

    /** 胶囊开关的三种状态：开 / 关 / 无法读取。 */
    private enum ToggleState { ON, OFF, UNKNOWN }

    /**
     * 一键开关能力：功能可以直接在首页切换（胶囊开关），不需要进子页面。
     * 所有读和写都是异步回调（主线程），不会阻塞主线程；
     * 同步控制器用一个轻量的后台线程包一层即可。
     * 实现里只调用各控制器已有的公开方法，不改控制器内部逻辑。
     */
    private interface Toggle {
        /** 读回当前真实状态；读不到时回调 UNKNOWN */
        void read(Callback callback);
        /** 切换到目标状态；完成后回调读回的真实状态（以读回值为准，不按点击意图） */
        void set(boolean on, Callback callback);
        /** 正在处理时显示的文字，例如“处理中” */
        String busyText();

        interface Callback {
            void onResult(ToggleState state, String message);
        }
    }

    /** 一个功能入口 */
    private static class Feature {
        final String symbol;
        final String title;
        final String desc;
        final int colorRes;
        final int iconRes;
        final Runnable action;
        /** 所属模块（0~6），决定图标强调色 */
        final int module;
        /** 可选：首页胶囊开关；为 null 表示保持原样（点卡片进页面） */
        final Toggle toggle;
        /** 可选：并排选项控件（有固定选项的功能）；为 null 表示不用 */
        final Options options;

        Feature(String symbol, String title, String desc, int colorRes, int iconRes, Runnable action) {
            this(symbol, title, desc, colorRes, iconRes, action, 1, null);
        }

        Feature(String symbol, String title, String desc, int colorRes, int iconRes, Runnable action,
                int module, Toggle toggle) {
            this(symbol, title, desc, colorRes, iconRes, action, module, toggle, null);
        }

        Feature(String symbol, String title, String desc, int colorRes, int iconRes, Runnable action,
                int module, Toggle toggle, Options options) {
            this.symbol = symbol;
            this.iconRes = iconRes;
            this.title = title;
            this.desc = desc;
            this.colorRes = colorRes;
            this.action = action;
            this.module = module;
            this.toggle = toggle;
            this.options = options;
        }
    }

    /** 功能所属模块号（与 ThemeManager.MODULE_ACCENTS 下标一致） */
    private static final int MOD_OVERVIEW = 0;
    private static final int MOD_SYSTEM = 1;
    private static final int MOD_APPS = 2;
    private static final int MOD_MEDIA = 3;
    private static final int MOD_QUICK = 4;
    private static final int MOD_TASKS = 5;
    private static final int MOD_SETTINGS = 6;

    private ThemeManager.Palette palette;
    private int sidebarFilter = 0; // 主题 C 左导航：0=概览 1=系统 2=应用 3=媒体 4=快捷 5=任务 6=设置
    private android.widget.ScrollView rowsScrollView; // 当前模块页的滚动容器（切换后恢复滚动位置）

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        appContext = getApplicationContext();
        initUiScale();
        setContentView(R.layout.activity_main_glass);
        if (savedInstanceState != null) sidebarFilter = Math.max(0, Math.min(6,
                savedInstanceState.getInt("sidebar_filter", 0)));

        // 全屏沉浸（占满屏）
        applyImmersiveFullscreen();

        // B-004：首次安装后第一次打开 App → 自动打开 ADB +「已打开 ADB」Toast（约 2 秒）
        autoEnableAdbOnFirstRun();

        // 昼夜自动跟随：后台隐藏服务，无 UI 入口；App 启动时自动拉起（默认开启）
        if (DayNightController.isAutoFollowEnabled(this)) {
            try { LampObserverService.start(this); }
            catch (RuntimeException failure) { android.util.Log.w("AionAssistant", "day/night startup rejected", failure); }
        }

        // 悬浮返回键：按上次开关状态恢复（默认关闭，首次需在「返回键」里手动开）
        BackKeyService.startIfEnabled(this);

        // 文件管理：按上次开关状态恢复（默认关闭；开机不自启，仅 App 启动时恢复）
        FileShareService.startIfEnabled(this);

        palette = ThemeManager.palette(this);
        View root = ((ViewGroup) findViewById(android.R.id.content)).getChildAt(0);
        ThemeManager.recolor(this, root);
        root.setBackground(new HomeGlassDrawable(palette.night));
        buildSections();
    }

    /**
     * 首次安装打开 App 时弹一次可选提示，由用户自主决定是否开启 ADB（不再静默开启）；
     * 无论确认还是取消，均记录标记，之后统一由「ADB 开关」手动控制。
     */
    private void autoEnableAdbOnFirstRun() {
        final SharedPreferences sp = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        if (sp.getBoolean(KEY_FIRST_ADB_DONE, false)) {
            return;
        }
        if (AdbController.readAdbEnabled(this) == 1) {
            sp.edit().putBoolean(KEY_FIRST_ADB_DONE, true).apply();
            return;
        }
        getWindow().getDecorView().post(() -> {
            if (isFinishing() || isDestroyed()) return;
            sp.edit().putBoolean(KEY_FIRST_ADB_DONE, true).apply();
            immersiveBuilder()
                    .setTitle("是否开启 ADB 调试？")
                    .setMessage("ADB 调试便于电脑连接车机安装软件或排查问题。\n\n日常用车可保持关闭；需要时随时可在「系统控制 → ADB 调试」中开关。")
                    .setNegativeButton("暂不开启", null)
                    .setPositiveButton("立即开启", (d, w) -> {
                        AdbController.enableAdb(MainActivity.this);
                        int now = AdbController.readAdbEnabled(MainActivity.this);
                        Toast.makeText(MainActivity.this,
                                now == 1 ? "已打开 ADB" : "打开 ADB 失败（开关状态=" + now + "）",
                                Toast.LENGTH_SHORT).show();
                        refreshAdbStatusLater();
                    })
                    .show();
        });
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        outState.putInt("sidebar_filter", sidebarFilter);
        super.onSaveInstanceState(outState);
    }

    private void refreshAdbStatusLater() {
        getWindow().getDecorView().post(this::refreshAdbStatus);
    }

    @Override
    public void onBackPressed() {
        // 双击返回键：2 秒内再按一次 → 回原车机主页（退出本 App）
        long now = SystemClock.elapsedRealtime();
        if (now - lastBackTime < DOUBLE_BACK_INTERVAL_MS) {
            lastBackTime = 0L;
            goHome();
        } else {
            lastBackTime = now;
            Toast.makeText(this, "再按一次返回车机主页", Toast.LENGTH_SHORT).show();
        }
    }

    /** 回到原车机主页（桌面 launcher）。 */
    private void goHome() {
        try {
            Intent home = new Intent(Intent.ACTION_MAIN);
            home.addCategory(Intent.CATEGORY_HOME);
            home.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(home);
        } catch (Exception e) {
            Toast.makeText(this, "无法回主页：" + e.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    /** 同步控制器的轻量包装：读写都在后台线程，结果回主线程。 */
    private abstract static class SyncToggle implements Toggle {
        @Override public String busyText() { return "处理中"; }

        protected abstract boolean readSync();

        /** 返回给用户看的提示；null 表示不提示 */
        protected abstract String setSync(boolean on);

        @Override public void read(final Callback callback) {
            toggleExecutor.execute(() -> {
                final boolean on;
                try {
                    on = readSync();
                } catch (Throwable t) {
                    mainHandler.post(() -> callback.onResult(ToggleState.UNKNOWN, null));
                    return;
                }
                mainHandler.post(() -> callback.onResult(on ? ToggleState.ON : ToggleState.OFF, null));
            });
        }

        @Override public void set(final boolean on, final Callback callback) {
            toggleExecutor.execute(() -> {
                final String message;
                final boolean actual;
                try {
                    message = setSync(on);
                    actual = readSync(); // 写后读回，以读回值为准
                } catch (Throwable t) {
                    mainHandler.post(() -> callback.onResult(ToggleState.UNKNOWN,
                            "操作失败：" + t.getClass().getSimpleName()));
                    return;
                }
                mainHandler.post(() -> {
                    if (message != null) {
                        Toast.makeText(appCtx(), message, Toast.LENGTH_SHORT).show();
                    }
                    callback.onResult(actual == on ? (on ? ToggleState.ON : ToggleState.OFF)
                            : (actual ? ToggleState.ON : ToggleState.OFF), null);
                });
            });
        }
    }

    /** ADB 开关：状态读 Settings.Global；切换沿用“写后读回”校验（B-001）。 */
    private final Toggle adbToggle = new SyncToggle() {
        @Override protected boolean readSync() {
            return AdbController.readAdbEnabled(getApplicationContext()) == 1;
        }

        @Override protected String setSync(boolean on) {
            boolean ok = on ? AdbController.enableAdb(getApplicationContext())
                    : AdbController.disableAdb(getApplicationContext());
            int now = AdbController.readAdbEnabled(getApplicationContext());
            if (now == (on ? 1 : 0)) {
                return on ? "✅ ADB 已开启" : "✅ ADB 已关闭";
            }
            return (now == 1 ? "未能关闭 ADB" : "未能开启 ADB");
        }
    };

    /** 悬浮返回键：走 BackKeyService 现有的 start / stop 静态入口（它们自己写偏好并启停服务）。 */
    private final Toggle backKeyToggle = new SyncToggle() {
        @Override protected boolean readSync() {
            return BackKeyPrefs.isEnabled(getApplicationContext());
        }

        @Override protected String setSync(boolean on) {
            if (on) {
                return BackKeyService.start(getApplicationContext())
                        ? "已请求启动返回键" : "返回键启动失败，请重试";
            } else {
                BackKeyService.stop(getApplicationContext());
            }
            return "已请求关闭返回键";
        }
    };

    /** 车机壁纸：与 WallpaperActivity 的 doEnable / doDisable 完全一致（写偏好 + 接管 / 还原壁纸组件）。 */
    private final Toggle wallpaperToggle = new SyncToggle() {
        @Override protected boolean readSync() {
            return com.aion.assistant.wallpaper.WallpaperPrefs.isEnabled(getApplicationContext());
        }

        @Override protected String setSync(boolean on) {
            if (on) {
                com.aion.assistant.wallpaper.WallpaperPrefs.setEnabled(getApplicationContext(), true);
                boolean ok = WallpaperController.attachSelf(getApplicationContext());
                if (!ok) WallpaperPrefs.setEnabled(getApplicationContext(), false);
                return ok ? "已提交车机壁纸接管请求" : "接管失败，自动接管仍关闭";
            }
            boolean ok = com.aion.assistant.wallpaper.WallpaperController.restoreOriginal(getApplicationContext());
            return ok ? "已关闭自动接管，已提交壁纸恢复请求" : "还原失败，请检查系统壁纸设置";
        }
    };

    /** 文件管理：与 BackKeyService 同模式，FileShareService.start / stop 自己写偏好并启停服务。 */
    private final Toggle fileShareToggle = new SyncToggle() {
        @Override protected boolean readSync() {
            return com.aion.assistant.fileshare.FileSharePrefs.isEnabled(getApplicationContext());
        }

        @Override protected String setSync(boolean on) {
            if (on) {
                com.aion.assistant.fileshare.FileShareService.start(getApplicationContext());
            } else {
                com.aion.assistant.fileshare.FileShareService.stop(getApplicationContext());
            }
            return on ? "已请求启动文件管理，请查看服务状态" : "已请求停止文件管理";
        }
    };

    /**
     * 日行灯：车机服务是异步的，状态有开 / 关 / 无法读取三种。
     * 未连接时胶囊显示“无法读取”；点击时先 bind 连接，只读回状态，确认状态后再次点击才切换。
     * 超时沿用 DrlController 自己的 BIND_TIMEOUT_MS（4 秒）和 RPC_TIMEOUT_MS（4 秒）。
     */
    private final Toggle drlToggle = new Toggle() {
        @Override public String busyText() { return "连接中"; }

        private void readAsync(final Callback callback) {
            if (!com.aion.assistant.drl.DrlController.isConnected()) {
                callback.onResult(ToggleState.UNKNOWN, null);
                return;
            }
            com.aion.assistant.drl.DrlController.readDrlState((ok, state, message) ->
                    callback.onResult(state == com.aion.assistant.drl.DrlController.STATE_ON ? ToggleState.ON
                            : state == com.aion.assistant.drl.DrlController.STATE_OFF ? ToggleState.OFF
                            : ToggleState.UNKNOWN, message));
        }

        @Override public void read(final Callback callback) {
            // 没连上车机服务时先 bind（DrlController 自己做 4 秒超时），连上后再读状态，
            // 这样概览页的日行灯胶囊不用先进二级页就能显示真实状态
            if (com.aion.assistant.drl.DrlController.isConnected()) {
                readAsync(callback);
                return;
            }
            com.aion.assistant.drl.DrlController.bind(getApplicationContext(), (ok, state, message) -> {
                if (!ok) {
                    callback.onResult(ToggleState.UNKNOWN, message);
                    return;
                }
                readAsync(callback);
            });
        }

        @Override public void set(final boolean on, final Callback callback) {
            final com.aion.assistant.drl.DrlController.Callback afterConnect = (ok, state, message) -> {
                if (!ok) {
                    callback.onResult(ToggleState.UNKNOWN, message);
                    return;
                }
                readAsync((readState, readMessage) -> {
                    if (readState == ToggleState.UNKNOWN) {
                        callback.onResult(ToggleState.UNKNOWN, readMessage);
                        return;
                    }
                    com.aion.assistant.drl.DrlController.setDrl(on, (ok2, state2, message2) ->
                            callback.onResult(state2 == com.aion.assistant.drl.DrlController.STATE_ON ? ToggleState.ON
                                    : state2 == com.aion.assistant.drl.DrlController.STATE_OFF ? ToggleState.OFF
                                    : ToggleState.UNKNOWN, message2));
                });
            };
            if (com.aion.assistant.drl.DrlController.isConnected()) {
                afterConnect.onResult(true, com.aion.assistant.drl.DrlController.STATE_UNKNOWN, null);
            } else {
                // 未连接：先 bind（DrlController 自己做 4 秒超时），连上后再切换
                com.aion.assistant.drl.DrlController.bind(getApplicationContext(), afterConnect);
            }
        }
    };

    /**
     * 本 App 沉浸模式：开启走 enableImmersive，关闭走 restorePolicyControl，
     * 与 DisplayActivity.onImmersiveToggleClicked（第 366 行起）完全一致。
     */
    private final Toggle immersiveToggle = new Toggle() {
        @Override public String busyText() { return "处理中"; }

        private void report(final Callback callback, String message) {
            boolean actual = com.aion.assistant.display.DisplayController.isAppImmersiveEnabled(getApplicationContext());
            callback.onResult(actual ? ToggleState.ON : ToggleState.OFF, message);
        }

        @Override public void read(final Callback callback) {
            toggleExecutor.execute(() -> {
                final boolean on;
                try {
                    on = com.aion.assistant.display.DisplayController.isAppImmersiveEnabled(getApplicationContext());
                } catch (Throwable t) {
                    mainHandler.post(() -> callback.onResult(ToggleState.UNKNOWN, null));
                    return;
                }
                mainHandler.post(() -> callback.onResult(on ? ToggleState.ON : ToggleState.OFF, null));
            });
        }

        @Override public void set(final boolean on, final Callback callback) {
            if (on) {
                com.aion.assistant.display.DisplayController.enableImmersive(getApplicationContext(), success -> {
                    if (success) applyImmersiveFullscreen();
                    report(callback, success ? null : DisplayController.settingsFailureMessage(appCtx(), "开启沉浸未生效（权限不足？）"));
                });
            } else {
                com.aion.assistant.display.DisplayController.restorePolicyControl(getApplicationContext(), success -> {
                    if (success) applyImmersiveFullscreen();
                    report(callback, success ? null : DisplayController.settingsFailureMessage(appCtx(), "关闭沉浸未生效（权限不足？）"));
                });
            }
        }
    };

    private List<Feature> sysFeatures() {
        List<Feature> sys = new ArrayList<>();
        sys.add(new Feature("⚙", "ADB 开关", "仅连接可信设备，用后请关闭", R.color.ios_blue, R.drawable.ic_adb, this::showAdbDialog,
                MOD_SYSTEM, adbToggle));
        sys.add(new Feature("⚒", "系统工具", "网络诊断与性能设置", R.color.ios_teal, R.drawable.ic_tools, this::openTools,
                MOD_SYSTEM, null));
        sys.add(new Feature("♪", "媒体监听", "正在播放的歌名与进度", R.color.ios_orange, R.drawable.ic_media, this::openMedia,
                MOD_MEDIA, null));
        sys.add(new Feature("←", "悬浮返回键", "屏幕边缘悬浮返回按钮", R.color.ios_red, R.drawable.ic_back, this::showBackKeyDialog,
                MOD_SYSTEM, backKeyToggle));
        // 显示相关开关 / 选项行：点控件直接切换
        sys.add(new Feature("▧", "沉浸模式", "全屏显示，隐藏系统状态栏和导航栏", R.color.ios_teal, R.drawable.ic_display, this::openDisplay,
                MOD_SYSTEM, immersiveToggle));
        sys.add(new Feature("⟲", "屏幕旋转方向", "点选项即切换", R.color.ios_teal, R.drawable.ic_display, this::openDisplay,
                MOD_SYSTEM, null, rotateOptions));
        sys.add(new Feature("◷", "熄屏时间", "点选项即切换", R.color.ios_teal, R.drawable.ic_display, this::openDisplay,
                MOD_SYSTEM, null, screenOffOptions));
        sys.add(new Feature("▧", "车机壁纸", "更换桌面壁纸与主题背景", R.color.ios_purple, R.drawable.ic_wallpaper, this::openWallpaper,
                MOD_MEDIA, wallpaperToggle));
        sys.add(new Feature("☼", "日行灯", "仅部分车型支持", R.color.ios_orange, R.drawable.ic_drl, this::openDrl,
                MOD_SYSTEM, drlToggle));
        sys.add(new Feature("▤", "文件管理", "局域网内网页浏览/传文件（PIN 保护）", R.color.ios_blue, R.drawable.ic_files, this::openFileManager,
                MOD_QUICK, fileShareToggle));
        return sys;
    }

    private List<Feature> appFeatures() {
        List<Feature> apps = new ArrayList<>();
        apps.add(new Feature("▤", "应用管理", "安装、卸载与管理车机应用", R.color.ios_indigo, R.drawable.ic_apps, this::openApps,
                MOD_APPS, null));
        apps.add(new Feature("▣", "本地商店", "浏览并下载安装应用", R.color.ios_green, R.drawable.ic_store, this::openStore,
                MOD_APPS, null));
        apps.add(new Feature("✔", "权限管理", "管理应用的系统权限", R.color.ios_indigo, R.drawable.ic_perms, this::openPermissions,
                MOD_SETTINGS, null));
        apps.add(new Feature("⟳", "自启管理", "设置应用开机自启动", R.color.ios_orange, R.drawable.ic_autostart, this::openAutoStart,
                MOD_SETTINGS, null));
        apps.add(new Feature("✕", "后台管理", "查看与清理后台进程", R.color.ios_teal, R.drawable.ic_taskmgr, this::openTaskMgr,
                MOD_APPS, null));
        return apps;
    }

    private List<Feature> taskFeatures() {
        List<Feature> tasks = new ArrayList<>();
        tasks.add(new Feature("↻", "开机任务", "开机自动执行命令", R.color.ios_orange, R.drawable.ic_boottask, this::openBootTask,
                MOD_TASKS, null));
        tasks.add(new Feature(">_", "Shell 终端", "执行系统命令", R.color.ios_gray, R.drawable.ic_shell, this::openShell,
                MOD_TASKS, null));
        return tasks;
    }

    /**
     * 概览页的只读信息卡：每张都从现有控制器实时读取，没有控制器的数据不上卡片。
     * 返回 [标题, 副标题, 模块号] 列表。
     */
    /** 概览页的只读信息卡：每张都从 Build 常量或现有控制器实时读取，没有控制器的数据不上卡片。 */
    private List<String[]> overviewInfo() {
        List<String[]> info = new ArrayList<>();
        info.add(new String[]{"设备型号", Build.MANUFACTURER + " " + Build.MODEL, String.valueOf(MOD_OVERVIEW)});
        info.add(new String[]{"Android 版本", "Android " + Build.VERSION.RELEASE + " · API " + Build.VERSION.SDK_INT,
                String.valueOf(MOD_OVERVIEW)});
        info.add(new String[]{"助手版本", "v" + com.aion.assistant.BuildConfig.VERSION_NAME,
                String.valueOf(MOD_SETTINGS)});
        return info;
    }

    /** ADB 状态大卡（主题 A/C）；主题 B 用顶部状态胶囊，不显示大卡。 */
    private void buildHero() {
        LinearLayout hero = findViewById(R.id.ll_hero);
        if (hero == null) return;
        hero.removeAllViews();
        if (ThemeManager.getStyle(this) == ThemeManager.STYLE_NIGHT) {
            hero.setVisibility(View.GONE);
            return;
        }
        hero.setVisibility(View.VISIBLE);
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable heroBg = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{androidx.core.graphics.ColorUtils.blendARGB(palette.accent, palette.card, 0.82f), palette.card});
        heroBg.setCornerRadius(dp(26));
        heroBg.setStroke(Math.max(1, dp(1)), (palette.accent & 0x00FFFFFF) | 0x40000000);
        card.setBackground(heroBg);
        card.setPadding(dp(28), dp(20), dp(24), dp(20));
        card.setElevation(dp(2));

        TextView dot = new TextView(this);
        dot.setText("●");
        dot.setTextSize(20f);
        dot.setTextColor(0xFF34C759);
        card.addView(dot);

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        tlp.leftMargin = dp(14);
        texts.setLayoutParams(tlp);
        TextView title = new TextView(this);
        title.setId(R.id.tv_hero_adb);
        title.setTextSize(22f);
        title.setTypeface(null, Typeface.BOLD);
        title.setTextColor(palette.text);
        texts.addView(title);
        TextView sub = new TextView(this);
        sub.setId(R.id.tv_hero_sub);
        sub.setTextSize(15f);
        sub.setTextColor(palette.sub);
        texts.addView(sub);
        card.addView(texts);

        TextView toggle = new TextView(this);
        toggle.setText("开关");
        toggle.setTextSize(18f);
        toggle.setTypeface(null, Typeface.BOLD);
        toggle.setTextColor(0xFFFFFFFF);
        toggle.setPadding(dp(28), dp(12), dp(28), dp(12));
        GradientDrawable pill = new GradientDrawable();
        pill.setColor(palette.accent);
        pill.setCornerRadius(dp(999));
        toggle.setBackground(pill);
        card.addView(toggle);

        card.setOnClickListener(v -> showAdbDialog());
        hero.addView(card);
    }

    private GradientDrawable cardBg() {
        int top = androidx.core.graphics.ColorUtils.blendARGB(palette.card, 0xFFFFFFFF,
                ThemeManager.isNight(this) ? 0.045f : 0.35f);
        GradientDrawable gd = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR, new int[]{top, palette.card});
        gd.setCornerRadius(dp(26));
        gd.setStroke(Math.max(1, dp(1)), palette.divider);
        return gd;
    }

    // 仅用于概览和应用的展示统计。主线程更换标记，工作线程不访问 View。
    private volatile Object statsPage;

    @Override protected void onDestroy() {
        statsPage = null;
        clearPageCache();
        super.onDestroy();
    }

    /** 单一主题（Gnoix 风格）：只构建左导航 + 右侧分组卡片页面。 */
    private void buildSections() {
        statsPage = new Object();
        mediaPreviewRefresh = null;
        mediaPreviewGeneration++;
        LinearLayout container = findViewById(R.id.ll_sections);
        clearPageCache();
        if (navItems == null) {
            buildSwiftUI(container);
        } else if (selectedNav != sidebarFilter) {
            replaceNavItem(selectedNav);
            replaceNavItem(sidebarFilter);
            selectedNav = sidebarFilter;
        }
        if (container.getChildCount() > 1) container.removeViewAt(1);
        buildPage(container);
    }

    // 侧栏切页缓存：同一 Activity 内保留已构建的模块页，切回时直接复用，只刷新胶囊与动态卡片。
    // 开关切换、昼夜/壁纸等布局变化仍走 buildSections() 整页重建并丢弃缓存。
    private final View[] pageCache = new View[SW_MODULE_NAMES.length];
    private final Runnable[] pageRefreshers = new Runnable[SW_MODULE_NAMES.length];
    private final android.widget.ScrollView[] pageScrolls = new android.widget.ScrollView[SW_MODULE_NAMES.length];
    private final TextView[] pageAdbTexts = new TextView[SW_MODULE_NAMES.length];
    private final View[] pageAdbDots = new View[SW_MODULE_NAMES.length];

    private void clearPageCache() {
        java.util.Arrays.fill(pageCache, null);
        java.util.Arrays.fill(pageRefreshers, null);
        java.util.Arrays.fill(pageScrolls, null);
        java.util.Arrays.fill(pageAdbTexts, null);
        java.util.Arrays.fill(pageAdbDots, null);
    }

    /** 侧栏切页：优先复用已构建页面，避免每次点击整页重建（statsPage 令牌语义与整页重建一致）。 */
    private void switchModule(int idx) {
        if (idx < 0 || idx >= SW_MODULE_NAMES.length) return;
        final boolean same = idx == sidebarFilter;
        sidebarFilter = idx;
        statsPage = new Object();
        mediaPreviewRefresh = null;
        mediaPreviewGeneration++;
        LinearLayout container = findViewById(R.id.ll_sections);
        if (navItems == null) {
            buildSections();
            refreshAdbStatus();
            return;
        }
        if (!same) {
            replaceNavItem(selectedNav);
            replaceNavItem(sidebarFilter);
            selectedNav = sidebarFilter;
        }
        if (container.getChildCount() > 1) container.removeViewAt(1);
        buildPage(container);
        refreshAdbStatus();
    }


    // =====================================================================================
    //  SwiftUI 风格首页（玻璃侧栏样式）—— 视觉基准 aion-ui-redesign/swiftui-20261224/index.html
    //  设计稿 1920×1080 @160dpi（1dp = 1px）；所有尺寸走 dp()/ts()，随 uiScale 等比缩放。
    //  页面用权重行铺满内容区（ScrollView fillViewport 兜底，小屏可滚动不裁切）。
    // =====================================================================================

    /** 屏幕自适应比例：min(长边/1920, 短边/1080)（按 dp 计），限制在 0.6~1.3。 */
    private float uiScale = 1f;
    private View adbPillDot;

    private void initUiScale() {
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        float density = dm.density <= 0 ? 1f : dm.density;
        int shortSide = Math.min(dm.widthPixels, dm.heightPixels);
        int longSide = Math.max(dm.widthPixels, dm.heightPixels);
        float s = Math.min(longSide / (1920f * density), shortSide / (1080f * density));
        uiScale = Math.max(0.6f, Math.min(1.3f, s));
    }

    /** 字号缩放：sp → px，同时乘 uiScale（setTextSize(sp) 不经过 dp）。 */
    private void ts(TextView tv, float sp) {
        tv.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX,
                sp * getResources().getDisplayMetrics().scaledDensity * uiScale);
    }

    /** 有固定选项的功能（并排选项控件）：例如屏幕旋转方向、熄屏时间、外观昼夜模式。 */
    private interface Options {
        /** 选项文字，下标即选项序号 */
        String[] labels();

        /** 读回当前选中的下标；-1 表示不在预设选项里（不高亮任何一项） */
        void read(IndexCallback callback);

        /** 选择某个下标；完成后回调读回的真实下标 */
        void select(int index, IndexCallback callback);

        interface IndexCallback {
            void onResult(int index, String message);
        }
    }

    /** 模块图标下标 → 图标资源：复用项目现有的线条矢量图，不新增资源文件。 */
    private static int navModuleGlyph(int moduleIndex) {
        switch (moduleIndex) {
            case MOD_OVERVIEW: return R.drawable.ic_info;
            case MOD_SYSTEM: return R.drawable.ic_tools;
            case MOD_APPS: return R.drawable.ic_apps;
            case MOD_MEDIA: return R.drawable.ic_wallpaper;
            case MOD_QUICK: return R.drawable.ic_files;
            case MOD_TASKS: return R.drawable.ic_shell;
            case MOD_SETTINGS:
            default: return R.drawable.ic_perms;
        }
    }

    // ---- 原型色板 ----
    private static final int SW_BLUE = 0xFF0A84FF;
    private static final int SW_GREEN = 0xFF30D158;
    private static final int SW_ORANGE = 0xFFFF9F0A;
    private static final int SW_YELLOW = 0xFFFFD60A;
    private static final int SW_PURPLE = 0xFFBF5AF2;
    private static final int SW_PINK = 0xFFFF375F;
    private static final int SW_TEAL = 0xFF40C8E0;
    private static final int SW_INDIGO = 0xFF5E5CE6;
    private static final int SW_GRAY = 0xFF8E8E93;
    private static final int SW_RED = 0xFFFF453A;

    private static final int[] SW_MODULE_COLORS = {SW_BLUE, SW_ORANGE, SW_GREEN, SW_PURPLE, SW_PINK, SW_TEAL, SW_YELLOW};
    private static final String[] SW_MODULE_NAMES = {"概览", "系统控制", "应用管理", "媒体与壁纸", "快捷操作", "任务与终端", "设置"};
    private static final String[] SW_MODULE_DESCS = {
            "设备与运行状态",
            "快捷开关与屏幕设置",
            "安装、卸载与后台清理",
            "播放信息与昼夜壁纸",
            "局域网文件共享",
            "开机任务与命令执行",
            "外观、权限与自启"};

    /** 各功能图标块的颜色（原型逐个指定），找不到时回退到模块色 */
    private static final java.util.Map<String, Integer> SW_FEATURE_COLORS = new java.util.HashMap<>();
    static {
        SW_FEATURE_COLORS.put("日行灯", SW_ORANGE);
        SW_FEATURE_COLORS.put("沉浸模式", SW_BLUE);
        SW_FEATURE_COLORS.put("车机壁纸", SW_PURPLE);
        SW_FEATURE_COLORS.put("文件管理", SW_PINK);
        SW_FEATURE_COLORS.put("ADB 开关", SW_BLUE);
        SW_FEATURE_COLORS.put("悬浮返回键", SW_ORANGE);
        SW_FEATURE_COLORS.put("权限与自启", SW_GRAY);
        SW_FEATURE_COLORS.put("系统信息", SW_TEAL);
        SW_FEATURE_COLORS.put("显示调优", SW_ORANGE);
        SW_FEATURE_COLORS.put("系统工具", SW_ORANGE);
        SW_FEATURE_COLORS.put("屏幕旋转方向", SW_TEAL);
        SW_FEATURE_COLORS.put("熄屏时间", SW_INDIGO);
        SW_FEATURE_COLORS.put("媒体监听", SW_TEAL);
        SW_FEATURE_COLORS.put("昼夜跟随", SW_GRAY);
        SW_FEATURE_COLORS.put("应用管理", SW_GREEN);
        SW_FEATURE_COLORS.put("本地商店", SW_ORANGE);
        SW_FEATURE_COLORS.put("后台管理", SW_PINK);
        SW_FEATURE_COLORS.put("开机任务", SW_ORANGE);
        SW_FEATURE_COLORS.put("Shell 终端", SW_TEAL);
        SW_FEATURE_COLORS.put("权限管理", SW_YELLOW);
        SW_FEATURE_COLORS.put("自启管理", SW_GREEN);
        SW_FEATURE_COLORS.put("外观", SW_PURPLE);
        SW_FEATURE_COLORS.put("昼夜模式", SW_PURPLE);
        SW_FEATURE_COLORS.put("Aion Assistant", SW_BLUE);
        SW_FEATURE_COLORS.put("开源与致谢", SW_GRAY);
        SW_FEATURE_COLORS.put("恢复系统栏", SW_TEAL);
        SW_FEATURE_COLORS.put("全局沉浸", SW_BLUE);
    }

    private int swColor(String title, int module) {
        Integer c = SW_FEATURE_COLORS.get(title);
        if (c != null) return c;
        return SW_MODULE_COLORS[Math.max(0, Math.min(6, module))];
    }

    // ---- 语义色（夜间沿用原型，白天用等价浅色）----
    private boolean swNight() { return palette != null && palette.night; }

    // ---- Gnoix 设计 token（浅色瓷白晨雾 #F5F6FA / 深色深墨曜石 #0C0C10）----
    private int gxCanvas() { return swNight() ? 0xFF0C0C10 : 0xFFF5F6FA; }
    private int gxCard() { return swNight() ? 0xFF181A20 : 0xFFFFFFFF; }
    private int gxSide() { return swNight() ? 0xFF15171C : 0xFFFFFFFF; }
    private int gxElevated() { return swNight() ? 0x13FFFFFF : 0x0E0F1729; }
    private int gxBorder() { return swNight() ? 0x16FFFFFF : 0x110F1729; }
    private int gxHairline() { return swNight() ? 0x14FFFFFF : 0x100F1729; }
    private int gxText() { return swNight() ? 0xFFFFFFFF : 0xFF0F1729; }
    private int gxSub() { return swNight() ? 0x99EBEBF5 : 0x940F1729; }
    private int gxTertiary() { return swNight() ? 0x5CEBEBF5 : 0x570F1729; }
    private int gxGreen() { return swNight() ? 0xFF30D158 : 0xFF34C759; }

    /** 把 SW_* 深色强调色换算成当前主题的 iOS 系统色（浅色用 light 变体）。 */
    private int gxColor(int c) {
        if (swNight()) return c;
        switch (c) {
            case SW_BLUE: return 0xFF007AFF;
            case SW_GREEN: return 0xFF34C759;
            case SW_ORANGE: return 0xFFFF9500;
            case SW_YELLOW: return 0xFFD99B00;
            case SW_PURPLE: return 0xFFAF52DE;
            case SW_PINK: return 0xFFFF2D55;
            case SW_TEAL: return 0xFF30B0C7;
            case SW_INDIGO: return 0xFF5856D6;
            case SW_RED: return 0xFFFF3B30;
            case SW_GRAY: return 0xFF8E8E93;
            default: return c;
        }
    }

    private static int gxAlpha(int color, float alpha) {
        int a = Math.max(0, Math.min(255, Math.round(alpha * 255f)));
        return (color & 0x00FFFFFF) | (a << 24);
    }

    private int swText() { return gxText(); }
    private int swSub() { return gxSub(); }
    private int swSubDim() { return gxTertiary(); }
    private int swLine() { return gxHairline(); }
    private int swStroke() { return gxBorder(); }

    /** 卡片材质：圆角 26dp、1px 白 8.5% 描边、顶部内高光（夜间 rgba(28,28,30,.62)）。 */
    /** Gnoix 卡片材质：纯色表面 + 发丝描边（浅色靠静态阴影，深色无阴影）。 */
    private GradientDrawable swCardBg() {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(gxCard());
        gd.setCornerRadius(dp(24));
        gd.setStroke(Math.max(1, dp(1)), gxBorder());
        return gd;
    }

    /** 内嵌小面板：圆角 18dp，夜间 rgba(118,118,128,.16)。 */
    private GradientDrawable swInsetBg() {
        GradientDrawable gd = new GradientDrawable();
        gd.setCornerRadius(dp(16));
        gd.setColor(gxElevated());
        gd.setStroke(Math.max(1, dp(1)), gxHairline());
        return gd;
    }

    private GradientDrawable swRound(int color, float radiusDp) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(color);
        gd.setCornerRadius(dp(radiusDp));
        return gd;
    }

    private TextView swText(String text, float sp, int color, boolean bold) {
        TextView tv = new TextView(this);
        tv.setText(text);
        ts(tv, sp);
        tv.setTextColor(color);
        if (bold) tv.setTypeface(null, Typeface.BOLD);
        return tv;
    }

    /** 卡片容器：材质背景 + 统一内边距（原型 .card）。 */
    private LinearLayout swCard(int padH, int padV) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(swCardBg());
        card.setPadding(dp(padH), dp(padV), dp(padH), dp(padV));
        card.setClipToOutline(true);
        return card;
    }

    /** Gnoix 图标徽标：44dp 圆角 13，颜色渐变（亮 18% → 暗 14%）+ 白色线性图标。 */
    private FrameLayout swTile(int iconRes, int color, int sizeDp, float radiusDp, boolean solid) {
        FrameLayout tile = new FrameLayout(this);
        int size = dp(sizeDp);
        int base = gxColor(color);
        GradientDrawable gd = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{androidx.core.graphics.ColorUtils.blendARGB(base, 0xFFFFFFFF, 0.18f),
                          androidx.core.graphics.ColorUtils.blendARGB(base, 0xFF000000, 0.14f)});
        gd.setCornerRadius(dp(radiusDp));
        tile.setBackground(gd);
        ImageView iv = new ImageView(this);
        int glyph = Math.round(size * 0.52f);
        iv.setLayoutParams(new FrameLayout.LayoutParams(glyph, glyph, Gravity.CENTER));
        iv.setImageResource(iconRes);
        iv.setColorFilter(0xFFFFFFFF);
        tile.addView(iv);
        return tile;
    }

    /** Gnoix soft tint 图标（状态卡 / 内嵌面板）：14% 色底 + 原色图标。 */
    private FrameLayout swTileSoft(int iconRes, int color, int sizeDp, float radiusDp) {
        FrameLayout tile = new FrameLayout(this);
        int size = dp(sizeDp);
        int base = gxColor(color);
        GradientDrawable gd = new GradientDrawable();
        gd.setCornerRadius(dp(radiusDp));
        gd.setColor(gxAlpha(base, 0.14f));
        tile.setBackground(gd);
        ImageView iv = new ImageView(this);
        int glyph = Math.round(size * 0.52f);
        iv.setLayoutParams(new FrameLayout.LayoutParams(glyph, glyph, Gravity.CENTER));
        iv.setImageResource(iconRes);
        iv.setColorFilter(base);
        tile.addView(iv);
        return tile;
    }

    /** 渐变图标块（品牌块 / 设备卡大图标）：蓝 → 靛渐变 + 白色线条车图标。 */
    private FrameLayout swCarTile(int sizeDp, float radiusDp, float glyphDp) {
        FrameLayout tile = new FrameLayout(this);
        GradientDrawable gd = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{0xFF56B0FF, 0xFF0A84FF, 0xFF5E5CE6});
        gd.setCornerRadius(dp(radiusDp));
        tile.setBackground(gd);
        SwGlyph glyph = new SwGlyph(this, SwGlyph.CAR, 0xFFFFFFFF, dp(1));
        tile.addView(glyph, new FrameLayout.LayoutParams(dp(glyphDp), dp(glyphDp), Gravity.CENTER));
        return tile;
    }

    private LinearLayout swRow(float weight, int gapBottomDp) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setBaselineAligned(false);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, 0, weight);
        lp.bottomMargin = dp(gapBottomDp);
        row.setLayoutParams(lp);
        return row;
    }

    private void swCell(LinearLayout row, View child, float weight, int gapRightDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -1, weight);
        lp.rightMargin = dp(gapRightDp);
        row.addView(child, lp);
    }

    /** 区块小标题（GnoixSectionHeader 风格：16 semibold secondary）。 */
    private TextView swSectionHead(String text) {
        TextView tv = swText(text, 16, gxSub(), true);
        tv.setPadding(dp(6), dp(2), dp(6), dp(10));
        return tv;
    }

    private View swDivider(int leftMarginDp) {
        View d = new View(this);
        d.setBackgroundColor(swLine());
        d.setTag("divider");
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, Math.max(1, dp(1)));
        lp.leftMargin = dp(leftMarginDp);
        d.setLayoutParams(lp);
        return d;
    }

    private TextView swChip(String text, boolean blue) {
        TextView chip = swText(text, 15, blue ? (swNight() ? 0xFF6CB6FF : SW_BLUE) : swSub(), false);
        chip.setGravity(Gravity.CENTER);
        chip.setSingleLine(true);
        chip.setPadding(dp(14), 0, dp(14), 0);
        chip.setBackground(swRound(blue ? (swNight() ? 0x3D0A84FF : 0x260A84FF) : (swNight() ? 0x3D767680 : 0x1F767680), 17));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, dp(34));
        lp.leftMargin = dp(8);
        chip.setLayoutParams(lp);
        return chip;
    }

    private TextView swMiniButton(String text, int accent, final Runnable onClick, boolean gray) {
        int base = gxColor(accent);
        TextView btn = swText(text, 16, gray ? gxText() : base, true);
        btn.setGravity(Gravity.CENTER);
        btn.setSingleLine(true);
        btn.setPadding(dp(15), 0, dp(15), 0);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(999));
        bg.setColor(gray ? gxElevated() : gxAlpha(base, 0.14f));
        bg.setStroke(Math.max(1, dp(1)), gray ? gxBorder() : gxAlpha(base, 0.24f));
        btn.setBackground(bg);
        btn.setLayoutParams(new LinearLayout.LayoutParams(-2, dp(38)));
        addRipple(btn);
        btn.setOnClickListener(v -> onClick.run());
        return btn;
    }

    // ---- 自绘线条图标：车 / 主页 / 调色板（项目没有对应矢量资源，避免新增资源文件）----
    private static class SwGlyph extends View {
        static final int CAR = 0, HOME = 1, PALETTE = 2;
        private final int kind;
        private final Path glyphPath = new Path();
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float unit;

        SwGlyph(Context c, int kind, int color, float unit) {
            super(c);
            this.kind = kind;
            this.unit = unit;
            paint.setColor(color);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
        }

        @Override protected void onDraw(Canvas canvas) {
            float w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            float s = Math.min(w, h) / 24f;
            canvas.save();
            canvas.translate((w - 24f * s) / 2f, (h - 24f * s) / 2f);
            canvas.scale(s, s);
            paint.setStrokeWidth(1.8f);
            Path p = glyphPath;
            p.rewind();
            if (kind == CAR) {
                p.moveTo(5f, 11f);
                p.lineTo(6.6f, 6.8f);
                p.quadTo(7.0f, 5.5f, 8.5f, 5.5f);
                p.lineTo(15.5f, 5.5f);
                p.quadTo(17.0f, 5.5f, 17.4f, 6.8f);
                p.lineTo(19f, 11f);
                canvas.drawPath(p, paint);
                canvas.drawRoundRect(3f, 11f, 21f, 17f, 2f, 2f, paint);
                canvas.drawCircle(7f, 17.5f, 1.6f, paint);
                canvas.drawCircle(17f, 17.5f, 1.6f, paint);
            } else if (kind == HOME) {
                p.moveTo(4f, 11f);
                p.lineTo(12f, 4f);
                p.lineTo(20f, 11f);
                canvas.drawPath(p, paint);
                p.reset();
                p.moveTo(6.5f, 10f);
                p.lineTo(6.5f, 19.5f);
                p.lineTo(17.5f, 19.5f);
                p.lineTo(17.5f, 10f);
                canvas.drawPath(p, paint);
                p.reset();
                p.moveTo(10f, 19.5f);
                p.lineTo(10f, 14.5f);
                p.lineTo(14f, 14.5f);
                p.lineTo(14f, 19.5f);
                canvas.drawPath(p, paint);
            } else {
                canvas.drawCircle(12f, 12f, 8.6f, paint);
                paint.setStyle(Paint.Style.FILL);
                canvas.drawCircle(8.6f, 10.4f, 1.15f, paint);
                canvas.drawCircle(12f, 8.4f, 1.15f, paint);
                canvas.drawCircle(15.4f, 10.4f, 1.15f, paint);
                canvas.drawCircle(12f, 15.2f, 1.15f, paint);
                paint.setStyle(Paint.Style.STROKE);
            }
            canvas.restore();
            if (unit <= 0) return;
        }
    }

    /** 自绘 iOS 开关：62×36dp，开 #30D158 / 关 半透明灰，白钮 30dp（原型 .sw）。 */
    private static class SwSwitch extends View {
        interface OnChange { void onChanged(boolean checked); }

        private boolean checked;
        private float pos;
        private String label;      // 非空时显示文字（处理中 / 无法读取），不画白钮
        private OnChange listener;
        private Runnable retryRead;
        private View.OnKeyListener retryKeysGuard;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF track = new RectF();
        private final Paint.FontMetrics metrics = new Paint.FontMetrics();
        private final float unit;
        private ValueAnimator animator;

        SwSwitch(Context c, float unit) {
            super(c);
            this.unit = unit;
            setClickable(true);
            setFocusable(true);
        }

        void setOnChange(OnChange l) { listener = l; }

        /** 仅改变外观，不触发回调 */
        void setChecked(boolean c) {
            if (checked == c && (pos == (c ? 1f : 0f)
                    || (animator != null && animator.isRunning()))) return;
            checked = c;
            if (animator != null) { animator.cancel(); animator = null; }
            float target = c ? 1f : 0f;
            if (isAttachedToWindow()) {
                animator = ValueAnimator.ofFloat(pos, target);
                animator.setDuration(180);
                animator.addUpdateListener(a -> { pos = (float) a.getAnimatedValue(); invalidate(); });
                animator.start();
            } else {
                pos = target;
                invalidate();
            }
        }

        boolean isChecked() { return checked; }

        void setLabel(String text) {
            if (android.text.TextUtils.equals(label, text)) return;
            label = text;
            invalidate();
        }

        @Override protected void onDetachedFromWindow() {
            if (animator != null) { animator.cancel(); animator = null; }
            pos = checked ? 1f : 0f;
            super.onDetachedFromWindow();
        }

        @Override protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            setMeasuredDimension(Math.round(62 * unit), Math.round(36 * unit));
        }

        // 禁用期间 View 跳过 OnKeyListener；也要记住此时送达的确认键按下。
        @Override public boolean dispatchKeyEvent(KeyEvent event) {
            if (retryKeysGuard != null && retryKeysGuard.onKey(this, event.getKeyCode(), event)) return true;
            return super.dispatchKeyEvent(event);
        }

        @Override public boolean performClick() {
            if (!isEnabled()) return false;
            boolean handled = super.performClick();
            if (label != null && retryRead != null) {
                retryRead.run();
                return true;
            }
            if (label == null) {
                setChecked(!checked);
                if (listener != null) listener.onChanged(checked);
            }
            return handled;
        }

        @Override protected void onDraw(Canvas canvas) {
            float w = getWidth(), h = getHeight();
            float trackW = Math.min(w, 62 * unit), trackH = Math.min(h, 36 * unit);
            float left = (w - trackW) / 2f, top = (h - trackH) / 2f;
            track.set(left, top, left + trackW, top + trackH);
            if (label != null) {
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(0x61787880);
                canvas.drawRoundRect(track, trackH / 2f, trackH / 2f, paint);
                paint.setColor(0xFFFFFFFF);
                paint.setTextSize(trackH * 0.34f);
                paint.setTextAlign(Paint.Align.CENTER);
                paint.getFontMetrics(metrics);
                float baseY = top + trackH / 2f - (metrics.ascent + metrics.descent) / 2f;
                canvas.drawText(label, left + trackW / 2f, baseY, paint);
                paint.setTextAlign(Paint.Align.LEFT);
                return;
            }
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(androidx.core.graphics.ColorUtils.blendARGB(0x61787880, 0xFF30D158, pos));
            canvas.drawRoundRect(track, trackH / 2f, trackH / 2f, paint);
            float r = 15 * unit;
            float cx = left + trackH / 2f + pos * (trackW - trackH);
            float cy = top + trackH / 2f;
            paint.setColor(0x33000000);
            canvas.drawCircle(cx, cy + unit, r, paint);
            paint.setColor(0xFFFFFFFF);
            canvas.drawCircle(cx, cy, r, paint);
        }
    }

    /** 自绘滑条：10dp 轨道 + 28dp 白色圆钮（原型 .slider），拖动回调进度，松手回调结束。 */
    private static class SwSlider extends View {
        interface Listener {
            void onProgress(int progress, boolean fromUser);
            void onStop(int progress);
        }

        private int max = 100;
        private int progress = 0;
        private Listener listener;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float unit;
        private final int accent;
        private final int trackColor;

        SwSlider(Context c, float unit, int accent, int trackColor) {
            super(c);
            this.unit = unit;
            this.accent = accent;
            this.trackColor = trackColor;
            setClickable(true);
            setFocusable(true);
        }

        void setMax(int m) { max = Math.max(1, m); }
        void setProgress(int p) { progress = Math.max(0, Math.min(max, p)); invalidate(); }
        int getProgress() { return progress; }
        void setListener(Listener l) { listener = l; }

        @Override protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int w = MeasureSpec.getSize(widthMeasureSpec);
            if (w <= 0) w = Math.round(300 * unit);
            setMeasuredDimension(w, Math.round(28 * unit));
        }

        @Override protected void onDraw(Canvas canvas) {
            float w = getWidth(), h = getHeight();
            float pad = 14 * unit;
            float trackH = 10 * unit;
            float cy = h / 2f;
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(trackColor);
            canvas.drawRoundRect(pad, cy - trackH / 2f, w - pad, cy + trackH / 2f,
                    trackH / 2f, trackH / 2f, paint);
            float frac = max <= 0 ? 0f : Math.max(0f, Math.min(1f, progress / (float) max));
            float x = pad + frac * Math.max(1f, w - 2 * pad);
            paint.setColor(accent);
            if (x > pad + trackH / 2f) {
                canvas.drawRoundRect(pad, cy - trackH / 2f, x, cy + trackH / 2f,
                        trackH / 2f, trackH / 2f, paint);
            }
            paint.setColor(0x33000000);
            canvas.drawCircle(x, cy + unit, pad, paint);
            paint.setColor(0xFFFFFFFF);
            canvas.drawCircle(x, cy, pad, paint);
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            int action = e.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_MOVE) {
                float pad = 14 * unit;
                float span = Math.max(1f, getWidth() - 2 * pad);
                float frac = Math.max(0f, Math.min(1f, (e.getX() - pad) / span));
                int p = Math.round(frac * max);
                if (action == MotionEvent.ACTION_DOWN && getParent() != null) {
                    getParent().requestDisallowInterceptTouchEvent(true);
                }
                if (p != progress) {
                    progress = p;
                    invalidate();
                    if (listener != null) listener.onProgress(p, true);
                }
                return true;
            }
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
                if (listener != null) listener.onStop(progress);
                return true;
            }
            return super.onTouchEvent(e);
        }
    }

    /** 首页（玻璃侧栏样式）：292dp 左栏 + 右侧标题/ADB 胶囊 + 权重铺满的页面。 */
    private void buildSwiftUI(LinearLayout container) {
        container.setOrientation(LinearLayout.HORIZONTAL);
        container.setBaselineAligned(false);
        container.setPadding(dp(26), dp(26), dp(26), dp(26));

        // ---------------- 左栏（Gnoix 分组列表语言；348dp，比旧版 300dp 更醒目） ----------------
        LinearLayout nav = new LinearLayout(this);
        nav.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable navBg = new GradientDrawable();
        navBg.setColor(gxSide());
        navBg.setCornerRadius(dp(28));
        navBg.setStroke(Math.max(1, dp(1)), gxBorder());
        nav.setBackground(navBg);
        nav.setClipToOutline(true);
        if (!swNight()) nav.setElevation(dp(2));
        nav.setPadding(dp(20), dp(22), dp(20), dp(18));
        LinearLayout.LayoutParams navLp = new LinearLayout.LayoutParams(dp(348), -1);
        navLp.rightMargin = dp(22);
        container.addView(nav, navLp);

        // 品牌块：渐变圆角车图标 + Aion Assistant + 版本胶囊
        LinearLayout brand = new LinearLayout(this);
        brand.setOrientation(LinearLayout.HORIZONTAL);
        brand.setGravity(Gravity.CENTER_VERTICAL);
        brand.setPadding(dp(4), 0, dp(4), dp(22));
        brand.addView(swCarTile(64, 18, 36), new LinearLayout.LayoutParams(dp(64), dp(64)));
        LinearLayout brandTexts = new LinearLayout(this);
        brandTexts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams btLp = new LinearLayout.LayoutParams(0, -2, 1f);
        btLp.leftMargin = dp(14);
        brandTexts.setLayoutParams(btLp);
        LinearLayout nameRow = new LinearLayout(this);
        nameRow.setOrientation(LinearLayout.HORIZONTAL);
        nameRow.setGravity(Gravity.CENTER_VERTICAL);
        nameRow.addView(swText("Aion Assistant", 23, gxText(), true));
        TextView verChip = swText("v" + com.aion.assistant.BuildConfig.VERSION_NAME, 12, gxSub(), true);
        verChip.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        verChip.setPadding(dp(7), dp(2), dp(7), dp(2));
        GradientDrawable vbg = new GradientDrawable();
        vbg.setCornerRadius(dp(999));
        vbg.setColor(gxElevated());
        vbg.setStroke(Math.max(1, dp(1)), gxBorder());
        verChip.setBackground(vbg);
        LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(-2, -2);
        vlp.leftMargin = dp(7);
        nameRow.addView(verChip, vlp);
        brandTexts.addView(nameRow);
        TextView brandSub = swText("车机控制中心", 15, gxSub(), false);
        brandSub.setPadding(0, dp(3), 0, 0);
        brandTexts.addView(brandSub);
        brand.addView(brandTexts);
        nav.addView(brand);

        TextView moduleLabel = swText("模块", 14, gxTertiary(), true);
        moduleLabel.setLetterSpacing(0.08f);
        moduleLabel.setPadding(dp(12), dp(2), dp(12), dp(10));
        nav.addView(moduleLabel);

        // 7 个模块项（小屏时这一段可单独滚动）
        ScrollView navScroll = new ScrollView(this);
        navScroll.setVerticalScrollBarEnabled(false);
        navScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        navItems = new LinearLayout(this);
        navItems.setOrientation(LinearLayout.VERTICAL);
        navScroll.addView(navItems, new ScrollView.LayoutParams(-1, -2));
        for (int i = 0; i < SW_MODULE_NAMES.length; i++) {
            navItems.addView(buildNavItem(i));
        }
        selectedNav = sidebarFilter;
        nav.addView(navScroll, new LinearLayout.LayoutParams(-1, 0, 1f));

        // 底部 3 个按钮：返回 / 车机主页 / 主题
        LinearLayout navBtns = new LinearLayout(this);
        navBtns.setOrientation(LinearLayout.HORIZONTAL);
        navBtns.setPadding(dp(2), dp(10), dp(2), dp(10));
        navBtns.addView(swNavButton("返回", R.drawable.ic_back, -1, this::onBackPressed, 1f));
        navBtns.addView(swNavButton("车机主页", 0, SwGlyph.HOME, this::goHome, 1.15f));
        LinearLayout themeBtn = swNavButton("昼夜", 0, SwGlyph.PALETTE, this::showNightDialog, 0.85f);
        themeBtn.setId(R.id.btn_theme);
        navBtns.addView(themeBtn);
        nav.addView(navBtns);

        int featureCount = sysFeatures().size() + appFeatures().size() + taskFeatures().size();
        TextView ver = swText("v" + com.aion.assistant.BuildConfig.VERSION_NAME + " · " + featureCount + " 项功能",
                14, gxTertiary(), false);
        ver.setGravity(Gravity.CENTER);
        ver.setPadding(0, dp(4), 0, 0);
        nav.addView(ver);

    }

    // 侧栏属于当前 Activity；换页只替换新旧选中项，保留滚动位置和底部按钮。
    private LinearLayout navItems;
    private int selectedNav;

    private void replaceNavItem(int index) {
        navItems.removeViewAt(index);
        navItems.addView(buildNavItem(index), index);
    }

    private View buildNavItem(int i) {
        final int idx = i;
        final boolean selected = idx == sidebarFilter;
        int accent = gxColor(SW_MODULE_COLORS[idx]);
        LinearLayout item = new LinearLayout(this);
        item.setOrientation(LinearLayout.HORIZONTAL);
        item.setGravity(Gravity.CENTER_VERTICAL);
        item.setPadding(dp(12), 0, dp(12), 0);
        if (selected) {
            GradientDrawable sel = new GradientDrawable();
            sel.setCornerRadius(dp(18));
            sel.setColor(gxElevated());
            sel.setStroke(Math.max(1, dp(1)), gxBorder());
            item.setBackground(sel);
        }
        FrameLayout tile = new FrameLayout(this);
        GradientDrawable tg = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{androidx.core.graphics.ColorUtils.blendARGB(accent, 0xFFFFFFFF, 0.18f),
                          androidx.core.graphics.ColorUtils.blendARGB(accent, 0xFF000000, 0.14f)});
        tg.setCornerRadius(dp(13));
        tile.setBackground(tg);
        ImageView iv = new ImageView(this);
        iv.setLayoutParams(new FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER));
        iv.setImageResource(navModuleGlyph(idx));
        iv.setColorFilter(0xFFFFFFFF);
        tile.addView(iv);
        item.addView(tile, new LinearLayout.LayoutParams(dp(44), dp(44)));
        TextView label = swText(SW_MODULE_NAMES[i], 22, gxText(), selected);
        label.setGravity(Gravity.CENTER_VERTICAL);
        label.setSingleLine(true);
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(0, -2, 1f);
        llp.leftMargin = dp(14);
        label.setLayoutParams(llp);
        item.addView(label);
        if (selected) {
            TextView chev = swText("›", 30, gxTertiary(), false);
            chev.setGravity(Gravity.CENTER);
            item.addView(chev);
        }
        item.setContentDescription(SW_MODULE_NAMES[i] + (selected ? "，当前页面" : ""));
        addRipple(item);
        item.setOnClickListener(v -> switchModule(idx));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, dp(70));
        lp.bottomMargin = dp(6);
        item.setLayoutParams(lp);
        return item;
    }

    private void buildPage(LinearLayout container) {
        final int module = sidebarFilter;
        final View cached = pageCache[module];
        if (cached != null) {
            // 复用已构建页面：不重建视图树，只恢复引用并按当前状态刷新胶囊/动态卡片。
            container.addView(cached, new LinearLayout.LayoutParams(0, -1, 1f));
            tvHeaderStatus = pageAdbTexts[module];
            adbPillDot = pageAdbDots[module];
            rowsScrollView = pageScrolls[module];
            mediaPreviewRefresh = module == MOD_MEDIA ? pageRefreshers[module] : null;
            final Runnable refresher = pageRefreshers[module];
            if (refresher != null && (module != MOD_MEDIA || resumed)) refresher.run();
            if (resumed) refreshAllPills(cached);
            return;
        }
        LinearLayout main = new LinearLayout(this);
        main.setOrientation(LinearLayout.VERTICAL);
        container.addView(main, new LinearLayout.LayoutParams(0, -1, 1f));

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.BOTTOM);
        head.setPadding(dp(6), dp(2), 0, 0);
        LinearLayout headTexts = new LinearLayout(this);
        headTexts.setOrientation(LinearLayout.VERTICAL);
        head.addView(headTexts, new LinearLayout.LayoutParams(0, -2, 1f));
        headTexts.addView(swText(SW_MODULE_NAMES[sidebarFilter], 36, gxText(), true));
        TextView pageDesc = swText(SW_MODULE_DESCS[sidebarFilter], 17, gxSub(), false);
        pageDesc.setPadding(0, dp(5), 0, 0);
        headTexts.addView(pageDesc);
        LinearLayout headChips = new LinearLayout(this);
        headChips.setOrientation(LinearLayout.HORIZONTAL);
        headChips.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams nightLp = new LinearLayout.LayoutParams(-2, -2);
        nightLp.rightMargin = dp(10);
        headChips.addView(buildInfoChip(R.drawable.ic_moon, swNightText()), nightLp);
        headChips.addView(buildAdbPill());
        head.addView(headChips);
        main.addView(head);

        ScrollView pageScroll = new ScrollView(this);
        pageScroll.setFillViewport(true);
        pageScroll.setVerticalScrollBarEnabled(false);
        pageScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        pageScroll.setClipToPadding(false);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(-1, 0, 1f);
        slp.topMargin = dp(18);
        main.addView(pageScroll, slp);
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        pageScroll.addView(page, new ScrollView.LayoutParams(-1, -2));
        rowsScrollView = pageScroll;

        switch (sidebarFilter) {
            case 1: buildSystemPage(page); break;
            case 2: buildAppsPage(page); break;
            case 3: buildMediaPage(page); break;
            case 4: buildQuickPage(page); break;
            case 5: buildTasksPage(page); break;
            case 6: buildSettingsPage(page); break;
            default: buildOverviewPage(page); break;
        }
        if (module == MOD_MEDIA) pageRefreshers[MOD_MEDIA] = mediaPreviewRefresh;
        pageCache[module] = main;
        pageScrolls[module] = pageScroll;
        pageAdbTexts[module] = tvHeaderStatus;
        pageAdbDots[module] = adbPillDot;
        // 首次在 onResume 统一回读，避免冷启动同时发起两轮请求。
        if (resumed) refreshAllPills(page);
    }

    /** 左栏底部按钮：图标在上、文字在下（Gnoix 胶囊按钮风格）。 */
    private LinearLayout swNavButton(String label, int iconRes, int glyphKind, final Runnable action, float weight) {
        LinearLayout btn = new LinearLayout(this);
        btn.setOrientation(LinearLayout.VERTICAL);
        btn.setGravity(Gravity.CENTER);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(16));
        bg.setColor(gxElevated());
        bg.setStroke(Math.max(1, dp(1)), gxBorder());
        btn.setBackground(bg);
        btn.setPadding(0, dp(6), 0, dp(6));
        if (glyphKind >= 0) {
            btn.addView(new SwGlyph(this, glyphKind, gxSub(), dp(1)), new LinearLayout.LayoutParams(dp(21), dp(21)));
        } else {
            ImageView iv = new ImageView(this);
            iv.setImageResource(iconRes);
            iv.setColorFilter(gxSub());
            btn.addView(iv, new LinearLayout.LayoutParams(dp(21), dp(21)));
        }
        TextView tv = swText(label, 17, gxText(), true);
        tv.setGravity(Gravity.CENTER);
        tv.setSingleLine(true);
        tv.setPadding(0, dp(3), 0, 0);
        btn.addView(tv);
        addRipple(btn);
        btn.setOnClickListener(v -> action.run());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(64), weight);
        lp.rightMargin = dp(8);
        btn.setLayoutParams(lp);
        return btn;
    }

    /** 右上角 ADB 状态胶囊（Gnoix 胶囊：纯色卡 + 发丝描边 + 绿点）。 */
    private LinearLayout buildAdbPill() {
        LinearLayout pill = new LinearLayout(this);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setPadding(dp(16), 0, dp(18), 0);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(999));
        bg.setColor(gxCard());
        bg.setStroke(Math.max(1, dp(1)), gxBorder());
        pill.setBackground(bg);
        if (!swNight()) pill.setElevation(dp(2));
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(-2, dp(44));
        plp.gravity = Gravity.BOTTOM;
        pill.setLayoutParams(plp);
        View dot = new View(this);
        GradientDrawable dg = new GradientDrawable();
        dg.setShape(GradientDrawable.OVAL);
        dg.setColor(gxGreen());
        dot.setBackground(dg);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(dp(9), dp(9));
        dlp.rightMargin = dp(8);
        pill.addView(dot, dlp);
        tvHeaderStatus = swText("ADB 读取中", 17, gxText(), true);
        tvHeaderStatus.setSingleLine(true);
        pill.addView(tvHeaderStatus);
        adbPillDot = dot;
        return pill;
    }

    /** 顶部信息胶囊（例如 夜间 · 跟随车机）：小图标 + 17sp 文字。 */
    private LinearLayout buildInfoChip(int iconRes, String text) {
        LinearLayout chip = new LinearLayout(this);
        chip.setOrientation(LinearLayout.HORIZONTAL);
        chip.setGravity(Gravity.CENTER_VERTICAL);
        chip.setPadding(dp(14), 0, dp(18), 0);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(999));
        bg.setColor(gxCard());
        bg.setStroke(Math.max(1, dp(1)), gxBorder());
        chip.setBackground(bg);
        if (!swNight()) chip.setElevation(dp(2));
        chip.setLayoutParams(new LinearLayout.LayoutParams(-2, dp(44)));
        if (iconRes != 0) {
            ImageView iv = new ImageView(this);
            iv.setImageResource(iconRes);
            iv.setColorFilter(gxSub());
            LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(19), dp(19));
            ilp.rightMargin = dp(7);
            chip.addView(iv, ilp);
        }
        TextView tv = swText(text, 17, gxText(), true);
        tv.setSingleLine(true);
        chip.addView(tv);
        return chip;
    }

    // ---------------- 胶囊开关（62×36，原型 .sw） ----------------

    /** 开关状态变化回调（卡片左侧的说明文字用） */
    private interface SwPillWatcher { void onState(ToggleState state, boolean busy); }

    private View buildPill(final Feature f, int accent) {
        return buildPill(f, accent, null);
    }

    /**
     * 首页开关：62×36 圆角轨道，开 = #30D158 + 白钮在右，关 = 半透明灰 + 白钮在左；
     * 无法读取 = 灰底「?」，处理中 = 灰底文字；写后读回，以读回值为准（逻辑与原胶囊一致）。
     */
    private View buildPill(final Feature f, int accent, final SwPillWatcher watcher) {
        return buildPill(f, accent, watcher, new boolean[1]);
    }

    private View buildPill(final Feature f, int accent, final SwPillWatcher watcher, final boolean[] busy) {
        final SwSwitch sw = new SwSwitch(this, dp(1));
        final Runnable[] refresh = new Runnable[1];
        final ToggleState[] current = {ToggleState.UNKNOWN};

        refresh[0] = () -> {
            ToggleState st = current[0];
            if (busy[0]) {
                sw.setLabel(f.toggle.busyText());
                sw.setChecked(false);
                sw.setAlpha(0.75f);
                sw.setEnabled(false);
                sw.setContentDescription(f.title + "：处理中");
            } else if (st == ToggleState.ON) {
                sw.setLabel(null);
                sw.setChecked(true);
                sw.setAlpha(1f);
                sw.setEnabled(true);
                sw.setContentDescription(f.title + "：已开启，点击关闭");
            } else if (st == ToggleState.OFF) {
                sw.setLabel(null);
                sw.setChecked(false);
                sw.setAlpha(1f);
                sw.setEnabled(true);
                sw.setContentDescription(f.title + "：已关闭，点击开启");
            } else {
                sw.setLabel("?");
                sw.setChecked(false);
                sw.setAlpha(1f);
                sw.setEnabled(true);
                sw.setContentDescription(f.title + "：无法读取状态，点击重试");
            }
            if (watcher != null) watcher.onState(st, busy[0]);
        };

        // 主线程串行处理。恢复前台时允许刷新接替失去回调的重读，但绝不接替写入。
        class Reader {
            int generation;
            boolean retrying;

            void read(boolean retry) {
                if (isFinishing() || isDestroyed()) return;
                if (busy[0] && (retry || !retrying)) return;
                if (retry && current[0] != ToggleState.UNKNOWN) return;
                final int ticket = ++generation;
                if (retry) {
                    retrying = true;
                    busy[0] = true;
                    refresh[0].run();
                }
                f.toggle.read((state, message) -> {
                    if (ticket != generation || isFinishing() || isDestroyed()) return;
                    if (busy[0] && !retrying) return;
                    generation++;
                    retrying = false;
                    busy[0] = false;
                    current[0] = state;
                    refresh[0].run();
                    if (retry && state == ToggleState.UNKNOWN && message != null && sw.isAttachedToWindow()) {
                        Toast.makeText(MainActivity.this, message, Toast.LENGTH_SHORT).show();
                    }
                });
            }
        }
        final Reader reader = new Reader();
        sw.retryRead = () -> reader.read(true);
        guardRetryInput(sw, sw);
        sw.setOnChange(checked -> {
            if (busy[0] || current[0] == ToggleState.UNKNOWN || isFinishing() || isDestroyed()) return;
            final ToggleState target = current[0] == ToggleState.ON ? ToggleState.OFF : ToggleState.ON;
            Runnable apply = () -> {
                if (busy[0] || isFinishing() || isDestroyed() || !sw.isAttachedToWindow()) return;
                reader.generation++; // 过期的自动读取不能覆盖写后读回
                busy[0] = true;
                refresh[0].run();
                applyAndToggle(f, target, busy, current, refresh[0], null);
            };
            if (f.toggle == wallpaperToggle && target == ToggleState.ON) {
                refresh[0].run(); // 取消前后始终显示读回的状态
                WallpaperActivity.confirmTakeover(this, apply);
            } else {
                apply.run();
            }
        });

        refresh[0].run();
        sw.setTag((Runnable) () -> reader.read(false));
        return sw;
    }

    /** 执行切换：写后读回真实状态再刷新开关；读回与期望不同时提示。 */
    private void applyAndToggle(final Feature f, final ToggleState target, final boolean[] busy,
                                final ToggleState[] current, final Runnable refresh, final Runnable after) {
        final boolean wantOn = target == ToggleState.ON;
        f.toggle.set(wantOn, (state, message) -> {
            if (isFinishing() || isDestroyed()) return;
            busy[0] = false;
            current[0] = state;
            refresh.run();
            if (message != null) Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
            else if (f.toggle != backKeyToggle && state != target && state != ToggleState.UNKNOWN) {
                Toast.makeText(this, f.title + "：当前" + (state == ToggleState.ON ? "已开启" : "已关闭"),
                        Toast.LENGTH_SHORT).show();
            }
            final int keepY = rowsScrollView == null ? 0 : rowsScrollView.getScrollY();
            buildSections();   // 重建布局：沉浸模式 / 壁纸 / 文件管理 切换后要展开或收起子面板
            if (rowsScrollView != null) {
                final android.widget.ScrollView sv = rowsScrollView;
                sv.post(() -> sv.scrollTo(0, keepY));
            }
            refreshAdbStatus();
            if (after != null) after.run();
        });
    }

    // ---------------- 分段控件（原型 .seg：40dp 高、圆角 13dp 容器） ----------------

    /**
     * 并排选项控件：几个文字选项排成一行，选中的一项带白色 20% 圆角底。
     * 点一下即切换，按读回的实际状态显示选中项；读回与期望不同时提示。
     */
    private View buildSegmented(final Feature f, int accent) {
        final LinearLayout seg = new LinearLayout(this);
        seg.setOrientation(LinearLayout.HORIZONTAL);
        seg.setGravity(Gravity.CENTER_VERTICAL);
        seg.setPadding(dp(4), dp(4), dp(4), dp(4));
        GradientDrawable segBg = new GradientDrawable();
        segBg.setCornerRadius(dp(999));
        segBg.setColor(gxElevated());
        segBg.setStroke(Math.max(1, dp(1)), gxBorder());
        seg.setBackground(segBg);
        seg.setLayoutParams(new LinearLayout.LayoutParams(-2, -2));
        final String[] labels = f.options.labels();
        final TextView unknown = f.options == rotateOptions ? swText("未知", 15, gxSub(), false) : null;
        if (unknown != null) seg.addView(unknown);
        final TextView[] views = new TextView[labels.length];
        final boolean[] busy = {false};
        final int[] current = {-1};
        final int accentColor = gxColor(accent);
        final Runnable[] refresh = new Runnable[1];

        refresh[0] = () -> {
            for (int i = 0; i < views.length; i++) {
                TextView tv = views[i];
                boolean selected = i == current[0];
                if (selected) {
                    GradientDrawable sel = new GradientDrawable();
                    sel.setCornerRadius(dp(999));
                    sel.setColor(swNight() ? 0x24FFFFFF : gxCard());
                    sel.setStroke(Math.max(1, dp(1)), swNight() ? 0x14FFFFFF : gxBorder());
                    tv.setBackground(sel);
                    tv.setTextColor(accentColor);
                    tv.setTypeface(null, Typeface.BOLD);
                } else {
                    tv.setBackground(null);
                    tv.setTextColor(gxSub());
                    tv.setTypeface(null, Typeface.NORMAL);
                }
                tv.setAlpha(busy[0] ? 0.45f : 1f);
            }
            if (unknown != null) unknown.setVisibility(current[0] < 0 ? View.VISIBLE : View.GONE);
            String sel = current[0] >= 0 && current[0] < labels.length ? labels[current[0]]
                    : unknown != null ? "状态未知" : "未选中";
            seg.setContentDescription(f.title + "：" + sel + (busy[0] ? "，处理中" : "，点选项即切换"));
        };

        for (int i = 0; i < labels.length; i++) {
            final int idx = i;
            TextView tv = swText(labels[i], 17, gxSub(), false);
            tv.setGravity(Gravity.CENTER);
            tv.setSingleLine(true);
            tv.setPadding(dp(16), 0, dp(16), 0);
            tv.setClickable(true);
            tv.setFocusable(true);
            tv.setMinWidth(dp(56));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, dp(40));
            if (i > 0) lp.leftMargin = dp(2);
            tv.setLayoutParams(lp);
            tv.setOnClickListener(v -> {
                if (busy[0]) return;
                if (current[0] == idx) return;
                busy[0] = true;
                refresh[0].run();
                f.options.select(idx, (actual, message) -> {
                    if (isFinishing() || isDestroyed()) return;
                    busy[0] = false;
                    current[0] = actual;
                    refresh[0].run();
                    if (message != null) {
                        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
                    } else if (actual != idx) {
                        String shown = actual >= 0 && actual < labels.length ? labels[actual]
                                : unknown != null ? "状态未知" : "未选中";
                        Toast.makeText(this, f.title + "：当前「" + shown + "」", Toast.LENGTH_SHORT).show();
                    }
                    refreshAdbStatus();
                });
            });
            views[i] = tv;
            seg.addView(tv);
        }
        refresh[0].run();

        seg.setTag(new Runnable() {
            @Override public void run() {
                if (busy[0]) return;
                f.options.read((index, message) -> {
                    if (isFinishing() || isDestroyed()) return;
                    current[0] = index;
                    refresh[0].run();
                });
            }
        });
        return seg;
    }

    // ---------------- 旧主题（浅色卡片 / 深色夜驾）沿用的玻璃工具 ----------------

    private GradientDrawable glassSurface(boolean subtle) {
        return HomeGlassDrawable.surface(getResources().getDisplayMetrics().density, palette.night, subtle);
    }

    private TextView glassText(String text, float size, boolean strong) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(size);
        view.setTextColor(strong ? palette.text : palette.sub);
        if (strong) view.setTypeface(null, Typeface.BOLD);
        return view;
    }

    private TextView glassButton(String text, Runnable action) {
        TextView view = glassText(text, 14, false);
        view.setTextColor(palette.accent);
        view.setGravity(Gravity.CENTER);
        view.setPadding(dp(10), 0, dp(10), 0);
        addRipple(view);
        view.setOnClickListener(v -> action.run());
        return view;
    }

    // ---------------- 页面公共构件 ----------------

    private Feature swFeature(List<Feature> list, String title) {
        if (list == null) return null;
        for (Feature f : list) if (f.title.equals(title)) return f;
        return null;
    }

    /** 卡片顶部：52dp 图标块 + 标题（21sp）+ 副标题（15sp） */
    private LinearLayout swCardTop(int iconRes, int color, String title, String desc) {
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.addView(swTile(iconRes, color, 52, 14, false));
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, -2, 1f);
        tlp.leftMargin = dp(15);
        texts.setLayoutParams(tlp);
        TextView tvTitle = swText(title, 21, swText(), true);
        tvTitle.setSingleLine(true);
        tvTitle.setEllipsize(android.text.TextUtils.TruncateAt.END);
        texts.addView(tvTitle);
        TextView tvDesc = swText(desc, 15, swSub(), false);
        tvDesc.setSingleLine(true);
        tvDesc.setEllipsize(android.text.TextUtils.TruncateAt.END);
        tvDesc.setPadding(0, dp(2), 0, 0);
        texts.addView(tvDesc);
        top.addView(texts);
        return top;
    }

    /** 开关值文字回调（底部左侧说明） */
    private interface SwValueText { String text(ToggleState state, boolean busy); }

    /** 开关小卡：顶部图标+标题+说明，底部当前状态 + 62×36 开关；整卡可点 = 切换 */
    private LinearLayout buildSwitchCard(final Feature f, String title, String desc, final SwValueText valueText) {
        final int accent = swColor(title, f != null ? f.module : 0);
        LinearLayout card = swCard(20, 18);
        card.addView(swCardTop(f != null ? f.iconRes : R.drawable.ic_info, accent, title, desc));
        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.HORIZONTAL);
        bottom.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(-1, -2);
        blp.topMargin = dp(14);
        bottom.setLayoutParams(blp);
        final TextView val = swText("读取中…", 16, swSub(), false);
        val.setSingleLine(true);
        val.setEllipsize(android.text.TextUtils.TruncateAt.END);
        bottom.addView(val, new LinearLayout.LayoutParams(0, -2, 1f));
        View pill = null;
        if (f != null && f.toggle != null) {
            pill = buildPill(f, accent, (state, busy) -> val.setText(valueText.text(state, busy)));
            bottom.addView(pill);
        }
        card.addView(bottom);
        bindWholeCardToggle(card, pill, title);   // 整卡点击 = 切换（转发到胶囊自己的 performClick）
        return card;
    }

    /**
     * 开关卡整卡点击 = 切换：把卡片点击转发到胶囊（SwSwitch）自己的 performClick()。
     * 胶囊是 clickable 的子 View，直接点它时由它消费事件、不会重复触发；busy 期间胶囊
     * 已禁用；问号仅重读状态，不触发写入，天然防连点。入口卡（buildEntryCard / buildEntryRow）
     * 不走这里，点了仍然进页面。
     */
    private void bindWholeCardToggle(final View card, final View pill, final String title) {
        if (card == null || pill == null) return;
        addRipple(card);
        card.setContentDescription(title + "，点卡片或开关切换");
        guardRetryInput(card, pill);
        card.setOnClickListener(v -> pill.performClick());
    }

    // Android 可在 UP 后排队 performClick。只接管问号/忙态起手，不给这次输入排普通切换。
    // 每个触点目标独立；已知态和无障碍直接点击保留原路径。
    private void guardRetryInput(View target, View pill) {
        if (!(pill instanceof SwSwitch)) return;
        SwSwitch sw = (SwSwitch) pill;
        final int slop = ViewConfiguration.get(target.getContext()).getScaledTouchSlop();
        class Guard implements View.OnTouchListener, View.OnKeyListener {
            float downX, downY;
            boolean captured, tap;
            int capturedKeys, retryKeys;

            boolean blocked() { return !sw.isEnabled() || sw.label != null; }

            boolean needsRetry() { return sw.isEnabled() && sw.label != null; }

            @Override public boolean onTouch(View v, MotionEvent e) {
                int action = e.getActionMasked();
                if (action == MotionEvent.ACTION_DOWN) {
                    downX = e.getX(); downY = e.getY();
                    captured = blocked();
                    tap = captured && sw.isEnabled();
                }
                if (!captured) return false;
                if (action == MotionEvent.ACTION_CANCEL) {
                    captured = false;
                } else if (action == MotionEvent.ACTION_POINTER_DOWN) {
                    tap = false;
                } else if (action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_UP) {
                    if (Math.abs(e.getX() - downX) > slop || Math.abs(e.getY() - downY) > slop) tap = false;
                    if (action == MotionEvent.ACTION_UP) {
                        captured = false;
                        if (tap && needsRetry()) pill.performClick();
                    }
                }
                return true;
            }

            @Override public boolean onKey(View v, int code, KeyEvent e) {
                // View 共享 pressed 状态；不同确认键交错时不能让后按的键释放先前的保护。
                int bit;
                switch (code) {
                    case KeyEvent.KEYCODE_ENTER: bit = 1; break;
                    case KeyEvent.KEYCODE_NUMPAD_ENTER: bit = 2; break;
                    case KeyEvent.KEYCODE_DPAD_CENTER: bit = 4; break;
                    case KeyEvent.KEYCODE_SPACE: bit = 8; break;
                    default: return false;
                }
                if (e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0) {
                    capturedKeys &= ~bit;
                    retryKeys &= ~bit;
                    if (blocked()) {
                        capturedKeys |= bit;
                        if (sw.isEnabled()) retryKeys |= bit;
                    }
                }
                if ((capturedKeys & bit) == 0) return false;
                if (e.getAction() == KeyEvent.ACTION_UP) {
                    boolean retry = (retryKeys & bit) != 0;
                    capturedKeys &= ~bit;
                    retryKeys &= ~bit;
                    if (retry && !e.isCanceled() && needsRetry()) pill.performClick();
                }
                return true;
            }
        }
        Guard guard = new Guard();
        target.setOnTouchListener(guard);
        if (target == sw) sw.retryKeysGuard = guard;
        else target.setOnKeyListener(guard);
    }

    /** 入口行：44dp 图标块 + 标题/说明 + 可选 chip + 右箭头 */
    private LinearLayout buildEntryRow(int iconRes, int color, String title, String desc, String chipText, final Runnable action) {
        return buildEntryRowDrawable(null, iconRes, color, title, desc, chipText, action);
    }

    private LinearLayout buildEntryRowDrawable(android.graphics.drawable.Drawable icon, int iconRes, int color,
                                               String title, String desc, String chipText, final Runnable action) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(20), dp(14), dp(20), dp(14));
        row.setMinimumHeight(dp(82));
        if (icon != null) {
            FrameLayout tile = new FrameLayout(this);
            GradientDrawable gd = new GradientDrawable();
            gd.setCornerRadius(dp(12));
            gd.setColor((color & 0x00FFFFFF) | 0x33000000);
            tile.setBackground(gd);
            ImageView iv = new ImageView(this);
            iv.setLayoutParams(new FrameLayout.LayoutParams(dp(30), dp(30), Gravity.CENTER));
            iv.setImageDrawable(icon);
            tile.addView(iv);
            row.addView(tile, new LinearLayout.LayoutParams(dp(44), dp(44)));
        } else {
            row.addView(swTile(iconRes, color, 44, 12, false));
        }
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, -2, 1f);
        tlp.leftMargin = dp(14);
        texts.setLayoutParams(tlp);
        TextView tvTitle = swText(title, 21, swText(), true);
        tvTitle.setSingleLine(true);
        tvTitle.setEllipsize(android.text.TextUtils.TruncateAt.END);
        texts.addView(tvTitle);
        TextView tvDesc = swText(desc, 15, swSub(), false);
        tvDesc.setSingleLine(true);
        tvDesc.setEllipsize(android.text.TextUtils.TruncateAt.END);
        tvDesc.setPadding(0, dp(2), 0, 0);
        texts.addView(tvDesc);
        row.addView(texts);
        if (chipText != null) {
            TextView chip = swText(chipText, 15, swSub(), false);
            chip.setGravity(Gravity.CENTER);
            chip.setSingleLine(true);
            chip.setPadding(dp(14), 0, dp(14), 0);
            chip.setBackground(swRound(swNight() ? 0x3D767680 : 0x1F767680, 17));
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(-2, dp(34));
            clp.leftMargin = dp(10);
            clp.rightMargin = dp(6);
            row.addView(chip, clp);
        }
        if (action != null) {
            TextView chev = swText("›", 30, swSubDim(), false);
            chev.setGravity(Gravity.CENTER);
            row.addView(chev, new LinearLayout.LayoutParams(dp(22), dp(44)));
            addRipple(row);
            row.setOnClickListener(v -> action.run());
        } else {
            row.setClickable(false);
        }
        return row;
    }

    private View swVLine() {
        View v = new View(this);
        v.setBackgroundColor(swLine());
        v.setLayoutParams(new LinearLayout.LayoutParams(Math.max(1, dp(1)), -1));
        return v;
    }

    private View swHLine() {
        View v = new View(this);
        v.setBackgroundColor(swLine());
        v.setLayoutParams(new LinearLayout.LayoutParams(-1, Math.max(1, dp(1))));
        return v;
    }

    private String adbPortText() {
        String port = AdbController.readTcpPort(this);
        return port == null || port.isEmpty() ? "未设置" : port;
    }

    private String swScreenText() {
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        return Math.max(dm.widthPixels, dm.heightPixels) + " × " + Math.min(dm.widthPixels, dm.heightPixels);
    }

    private String swNightText() {
        int mode = ThemeManager.getNightMode(this);
        String modeName = mode == ThemeManager.NIGHT_LIGHT ? "首选浅色"
                : mode == ThemeManager.NIGHT_DARK ? "首选深色" : "自动跟随车机";
        return (ThemeManager.isNight(this) ? "夜间" : "日间") + " · " + modeName;
    }

    // ---------------- 概览页 ----------------

    // ================= Gnoix 风格组件（分组卡 / 行 / 标签 / 迷你卡） =================

    /** Gnoix 分组卡容器：圆角 24 纯色卡 + 发丝描边（浅色静态阴影）。行自己带 24 内边距。 */
    private LinearLayout swGroupCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(swCardBg());
        card.setClipToOutline(true);
        if (!swNight()) card.setElevation(dp(2));
        return card;
    }

    /** 卡外分组小标题：主标题 16 semibold + 可选副标题 14 tertiary（GnoixSectionHeader）。 */
    private View swGroupHead(String title, String subtitle) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.BOTTOM);
        row.setBaselineAligned(false);
        row.setPadding(dp(6), 0, dp(6), dp(10));
        row.addView(swText(title, 16, gxSub(), true));
        if (subtitle != null && !subtitle.isEmpty()) {
            TextView s = swText(subtitle, 14, gxTertiary(), false);
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(-2, -2);
            slp.leftMargin = dp(8);
            row.addView(s, slp);
        }
        return row;
    }

    /** 把卡片里的行（非分隔线）拉成等高铺满（车机屏不滚动，卡片按权重铺满）。 */
    private void swFillRows(LinearLayout card) {
        for (int i = 0; i < card.getChildCount(); i++) {
            View c = card.getChildAt(i);
            if ("divider".equals(c.getTag())) continue;
            if (c.getLayoutParams() instanceof LinearLayout.LayoutParams) {
                LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) c.getLayoutParams();
                lp.width = -1;
                lp.height = 0;
                lp.weight = 1f;
                c.setLayoutParams(lp);
            }
        }
    }

    /** Gnoix 行式条目：44 渐变图标 + 标题 21 + 副标题 16 + 右侧值/控件 + 可选箭头。 */
    private LinearLayout swGroupRowBase(int iconRes, int color, String title, String desc,
                                        View valueView, View trailing, final Runnable action) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(24), dp(10), dp(24), dp(10));
        row.setMinimumHeight(dp(86));
        row.addView(swTile(iconRes, color, 44, 13, true));
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, -2, 1f);
        tlp.leftMargin = dp(16);
        texts.setLayoutParams(tlp);
        TextView tvTitle = swText(title, 21, gxText(), true);
        tvTitle.setSingleLine(true);
        tvTitle.setEllipsize(android.text.TextUtils.TruncateAt.END);
        texts.addView(tvTitle);
        if (desc != null && !desc.isEmpty()) {
            TextView tvDesc = swText(desc, 16, gxSub(), false);
            tvDesc.setSingleLine(true);
            tvDesc.setEllipsize(android.text.TextUtils.TruncateAt.END);
            tvDesc.setPadding(0, dp(2), 0, 0);
            tvDesc.setTag("desc");
            texts.addView(tvDesc);
        }
        row.addView(texts);
        if (valueView != null) {
            LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(-2, -2);
            if (trailing != null) vlp.rightMargin = dp(12);
            row.addView(valueView, vlp);
        }
        if (trailing != null) {
            row.addView(trailing, new LinearLayout.LayoutParams(-2, -2));
        }
        if (action != null) {
            TextView chev = swText("›", 30, gxTertiary(), false);
            chev.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(dp(22), dp(44));
            clp.leftMargin = dp(4);
            row.addView(chev, clp);
            addRipple(row);
            row.setContentDescription(title);
            row.setOnClickListener(v -> action.run());
        }
        return row;
    }

    private LinearLayout swEntryRow(int iconRes, int color, String title, String desc,
                                    String valueText, final Runnable action) {
        TextView val = null;
        if (valueText != null && !valueText.isEmpty()) {
            val = swText(valueText, 17, gxSub(), false);
            val.setSingleLine(true);
            val.setTag("value");
        }
        return swGroupRowBase(iconRes, color, title, desc, val, null, action);
    }

    /** 开关行：整行点击 = 切换（转发到胶囊），右侧说明文字随开关状态更新。 */
    private LinearLayout swSwitchRow(final Feature f, int iconRes, int color, String title, String desc,
                                     final SwValueText valueText) {
        final TextView val = swText("读取中…", 17, gxSub(), false);
        val.setSingleLine(true);
        val.setEllipsize(android.text.TextUtils.TruncateAt.END);
        val.setTag("value");
        View pill = null;
        if (f != null && f.toggle != null) {
            pill = buildPill(f, color, (state, busy) -> val.setText(valueText.text(state, busy)));
        }
        LinearLayout row = swGroupRowBase(iconRes, color, title, desc, val, pill, null);
        if (pill != null) {
            if ("日行灯".equals(title)) registerDrlPoll(pill);
            bindWholeCardToggle(row, pill, title);
        }
        return row;
    }

    /** 隐藏不等于关闭。整行恢复显示，右侧主开关仍可直接停用服务。 */
    private LinearLayout backKeyRow(List<Feature> sys) {
        final String title = "悬浮返回键";
        TextView value = swText("读取中…", 17, gxSub(), false);
        final boolean[] hidden = {false};
        final boolean[] pending = {false};
        final boolean[] retryLabel = {false};
        final boolean[] unknown = {true};
        View pill = buildPill(swFeature(sys, title), SW_ORANGE, (state, busy) -> {
                unknown[0] = state == ToggleState.UNKNOWN;
                retryLabel[0] = state == ToggleState.ON && (hidden[0] || BackKeyService.displayFailed());
                value.setText(busy ? "处理中…" : state == ToggleState.ON ?
                        (hidden[0] ? "已隐藏 · 点此恢复" :
                                BackKeyService.displayFailed() ? "显示失败 · 点此重试" :
                                        BackKeyService.isWindowAttached() ? "显示中" : "已开启 · 尚未确认显示") :
                        state == ToggleState.OFF ? "已关闭" : "无法读取");
        }, pending);
        LinearLayout row = swGroupRowBase(R.drawable.ic_back, SW_ORANGE, title,
                "屏幕边缘悬浮返回按钮", value, pill, null);
        addRipple(row);
        Runnable sync = () -> {
            hidden[0] = BackKeyPrefs.isEnabled(this) && BackKeyPrefs.isBallHidden(this);
            row.setContentDescription(hidden[0] ? title + "，已隐藏，点卡片恢复，点开关关闭"
                    : BackKeyPrefs.isEnabled(this) && BackKeyService.displayFailed()
                            ? title + "，显示失败，点卡片重试，点开关关闭"
                            : title + "，点卡片或开关切换");
            ((Runnable) pill.getTag()).run();
        };
        row.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            private final SharedPreferences.OnSharedPreferenceChangeListener listener = (prefs, key) -> {
                if (row.isAttachedToWindow() && BackKeyPrefs.isVisibilityKey(key)) sync.run();
            };
            @Override public void onViewAttachedToWindow(View view) {
                BackKeyPrefs.observe(view.getContext(), listener, true);
                BackKeyService.observeDisplay(sync, true);
                sync.run();
            }
            @Override public void onViewDetachedFromWindow(View view) {
                BackKeyPrefs.observe(view.getContext(), listener, false);
                BackKeyService.observeDisplay(sync, false);
            }
        });
        guardRetryInput(row, pill);
        row.setOnClickListener(v -> {
            if (!pill.isEnabled()) return;
            if (unknown[0]) {
                pill.performClick(); // 问号期间，整行也只重读，不恢复服务
                return;
            }
            if (retryLabel[0] || (BackKeyPrefs.isEnabled(this)
                    && (BackKeyPrefs.isBallHidden(this) || BackKeyService.displayFailed()))) {
                pending[0] = true;
                pill.setEnabled(false);
                retryLabel[0] = true;
                value.setText("恢复中…");
                toggleExecutor.execute(() -> {
                    String error = null;
                    try {
                        Context ctx = getApplicationContext();
                        if (BackKeyPrefs.isEnabled(ctx) && (BackKeyPrefs.isBallHidden(ctx) || BackKeyService.displayFailed())
                                && !BackKeyService.start(ctx)) error = "返回键恢复失败，点此重试";
                    } catch (RuntimeException e) {
                        error = "返回键恢复失败，点此重试";
                    }
                    final String message = error;
                    mainHandler.post(() -> {
                        pending[0] = false;
                        if (isFinishing() || isDestroyed()) return;
                        pill.setEnabled(true);
                        if (!row.isAttachedToWindow()) return;
                        sync.run();
                        if (message != null) Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
                    });
                });
            } else {
                pill.performClick();
            }
        });
        return row;
    }

    private LinearLayout swInsetRow(int iconRes, int color, String title, String desc, View trailing) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(16), 0, dp(16), 0);
        row.setMinimumHeight(dp(70));
        row.addView(swTileSoft(iconRes, color, 38, 11));
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, -2, 1f);
        tlp.leftMargin = dp(13);
        texts.setLayoutParams(tlp);
        TextView tvTitle = swText(title, 19, gxText(), true);
        tvTitle.setSingleLine(true);
        texts.addView(tvTitle);
        if (desc != null && !desc.isEmpty()) {
            TextView tvDesc = swText(desc, 15, gxSub(), false);
            tvDesc.setSingleLine(true);
            tvDesc.setEllipsize(android.text.TextUtils.TruncateAt.END);
            tvDesc.setPadding(0, dp(1), 0, 0);
            texts.addView(tvDesc);
        }
        row.addView(texts);
        if (trailing != null) {
            LinearLayout.LayoutParams trlp = new LinearLayout.LayoutParams(-2, -2);
            trlp.leftMargin = dp(10);
            row.addView(trailing, trlp);
        }
        return row;
    }

    /** 状态标签（Gnoix 13sp bold 胶囊，13% 色底 + 同色文字）。 */
    private TextView swTag(String text, int color, boolean mono) {
        int base = gxColor(color);
        TextView tv = swText(text, 13, base, true);
        if (mono) tv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        tv.setSingleLine(true);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(11), 0, dp(11), 0);
        GradientDrawable gd = new GradientDrawable();
        gd.setCornerRadius(dp(999));
        gd.setColor(gxAlpha(base, 0.13f));
        tv.setBackground(gd);
        tv.setLayoutParams(new LinearLayout.LayoutParams(-2, dp(28)));
        return tv;
    }

    /** 值胶囊（GnoixMenuValueChip 风格）：elevatedFill + 描边 + 16sp。 */
    private TextView swValueChip(String text, int color, boolean mono) {
        TextView tv = swText(text, 16, gxText(), false);
        if (mono) tv.setTypeface(Typeface.MONOSPACE, Typeface.NORMAL);
        tv.setSingleLine(true);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(14), 0, dp(14), 0);
        GradientDrawable gd = new GradientDrawable();
        gd.setCornerRadius(dp(999));
        gd.setColor(gxElevated());
        gd.setStroke(Math.max(1, dp(1)), gxBorder());
        tv.setBackground(gd);
        tv.setLayoutParams(new LinearLayout.LayoutParams(-2, dp(40)));
        return tv;
    }

    /** 胶囊按钮：ghost = 14% 色底 + 同色文字；否则实心 + 白字。 */
    private TextView swPillButton(String text, int color, boolean ghost, final Runnable action) {
        int base = gxColor(color);
        TextView tv = swText(text, 16, ghost ? base : 0xFFFFFFFF, true);
        tv.setGravity(Gravity.CENTER);
        tv.setSingleLine(true);
        tv.setPadding(dp(18), 0, dp(18), 0);
        GradientDrawable gd = new GradientDrawable();
        gd.setCornerRadius(dp(999));
        gd.setColor(ghost ? gxAlpha(base, 0.14f) : base);
        tv.setBackground(gd);
        tv.setLayoutParams(new LinearLayout.LayoutParams(-2, dp(40)));
        addRipple(tv);
        if (action != null) tv.setOnClickListener(v -> action.run());
        return tv;
    }

    /** 状态迷你卡背景：开启时状态色 10~13% 左上渐变 + 24% 状态色描边（Gnoix tintWash/accentBorder）。 */
    private GradientDrawable swMiniBg(int color, boolean on) {
        int base = gxColor(color);
        int top = on ? androidx.core.graphics.ColorUtils.blendARGB(gxCard(), base, swNight() ? 0.13f : 0.10f) : gxCard();
        GradientDrawable gd = new GradientDrawable(GradientDrawable.Orientation.TL_BR, new int[]{top, gxCard()});
        gd.setCornerRadius(dp(24));
        gd.setStroke(Math.max(1, dp(1)), on ? gxAlpha(base, 0.24f) : gxBorder());
        return gd;
    }

    private String swUptimeText() {
        try {
            long sec = android.os.SystemClock.elapsedRealtime() / 1000L;
            long h = sec / 3600, m = (sec % 3600) / 60;
            return h > 0 ? h + " 小时 " + m + " 分" : m + " 分钟";
        } catch (Throwable t) {
            return "-";
        }
    }

    // ---------------- 概览页 ----------------

    private void buildOverviewPage(LinearLayout page) {
        final List<Feature> sys = sysFeatures();
        LinearLayout row1 = swRow(2.6f, 18);
        swCell(row1, buildHeroCard(), 1.9f, 18);
        swCell(row1, buildStatsCard(), 1f, 0);
        page.addView(row1);

        page.addView(swGroupHead("车机状态", "点击卡片进入对应设置"));

        LinearLayout row2 = swRow(0.92f, 18);
        swCell(row2, buildStatusCard(sys, "日行灯", R.drawable.ic_drl), 1f, 18);
        swCell(row2, buildStatusCard(sys, "沉浸模式", R.drawable.ic_display), 1f, 18);
        swCell(row2, buildStatusCard(sys, "车机壁纸", R.drawable.ic_wallpaper), 1f, 18);
        swCell(row2, buildStatusCard(sys, "文件管理", R.drawable.ic_files), 1f, 0);
        page.addView(row2);

        page.addView(swGroupHead("快捷开关", "整行点击即可切换"));

        LinearLayout row3 = swRow(2.0f, 0);
        swCell(row3, buildQuickSwitchCard(sys), 1f, 0);
        page.addView(row3);
    }

    /** 快捷开关分组卡：ADB 开关 / 悬浮返回键 / 权限与自启。 */
    private LinearLayout buildQuickSwitchCard(List<Feature> sys) {
        LinearLayout card = swGroupCard();
        card.addView(swSwitchRow(swFeature(sys, "ADB 开关"), R.drawable.ic_adb, SW_BLUE, "ADB 开关",
                "仅连接可信设备，用后请关闭",
                (state, busy) -> busy ? "处理中…" : state == ToggleState.ON ? "已开启 · 端口 " + adbPortText()
                        : state == ToggleState.OFF ? "已关闭 · 端口 " + adbPortText() : "无法读取"));
        card.addView(swDivider(84));
        card.addView(backKeyRow(sys));
        card.addView(swDivider(84));
        card.addView(swEntryRow(R.drawable.ic_perms, SW_INDIGO, "权限与自启",
                "管理应用权限与开机自启动", "前往设置", () -> switchModule(MOD_SETTINGS)));
        swFillRows(card);
        return card;
    }

    /** 设备卡（Gnoix Hero）：76 渐变车图标 + 型号 30 + 3 标签 + 版本胶囊 + 3×2 信息网格。 */
    private View buildHeroCard() {
        LinearLayout card = swGroupCard();
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(dp(26), dp(24), dp(26), dp(20));
        top.addView(swCarTile(76, 20, 42), new LinearLayout.LayoutParams(dp(76), dp(76)));
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, -2, 1f);
        tlp.leftMargin = dp(18);
        texts.setLayoutParams(tlp);
        TextView h2 = swText(Build.MANUFACTURER + " " + Build.MODEL, 30, gxText(), true);
        h2.setSingleLine(true);
        h2.setEllipsize(android.text.TextUtils.TruncateAt.END);
        texts.addView(h2);
        LinearLayout chips = new LinearLayout(this);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        chips.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams cplp = new LinearLayout.LayoutParams(-2, -2);
        cplp.topMargin = dp(7);
        chips.setLayoutParams(cplp);
        chips.addView(swTag("Android " + Build.VERSION.RELEASE, SW_BLUE, false));
        TextView tag2 = swTag("API " + Build.VERSION.SDK_INT, SW_GRAY, false);
        LinearLayout.LayoutParams t2lp = new LinearLayout.LayoutParams(-2, dp(28));
        t2lp.leftMargin = dp(8);
        chips.addView(tag2, t2lp);
        TextView tag3 = swTag(swScreenText(), SW_TEAL, false);
        LinearLayout.LayoutParams t3lp = new LinearLayout.LayoutParams(-2, dp(28));
        t3lp.leftMargin = dp(8);
        chips.addView(tag3, t3lp);
        texts.addView(chips);
        TextView sub = swText("车机控制中心 · " + Build.DEVICE, 16, gxSub(), false);
        sub.setSingleLine(true);
        sub.setEllipsize(android.text.TextUtils.TruncateAt.END);
        sub.setPadding(0, dp(6), 0, 0);
        texts.addView(sub);
        top.addView(texts);
        TextView ver = swValueChip("v" + com.aion.assistant.BuildConfig.VERSION_NAME
                + " (" + com.aion.assistant.BuildConfig.VERSION_CODE + ")", SW_GRAY, true);
        LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(-2, dp(38));
        vlp.leftMargin = dp(10);
        top.addView(ver, vlp);
        card.addView(top);
        card.addView(swHLine());

        LinearLayout kv = new LinearLayout(this);
        kv.setOrientation(LinearLayout.VERTICAL);
        String[][] items = swInfoCells();
        for (int r = 0; r < 2; r++) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setBaselineAligned(false);
            for (int c = 0; c < 3; c++) {
                String[] item = items[r * 3 + c];
                LinearLayout cell = new LinearLayout(this);
                cell.setOrientation(LinearLayout.VERTICAL);
                cell.setGravity(Gravity.CENTER_VERTICAL);
                cell.setPadding(dp(26), dp(10), dp(18), dp(10));
                cell.addView(swText(item[0], 15, gxSub(), false));
                TextView v = swText(item[1], 21, gxText(), true);
                v.setSingleLine(true);
                v.setEllipsize(android.text.TextUtils.TruncateAt.END);
                v.setPadding(0, dp(4), 0, 0);
                cell.addView(v);
                final int idx = r * 3 + c;
                if (idx == 4) v.setTag((Runnable) () -> v.setText(swMemoryText()));
                else if (idx == 5) v.setTag((Runnable) () -> v.setText(swNightText()));
                row.addView(cell, new LinearLayout.LayoutParams(0, -1, 1f));
                if (c < 2) row.addView(swVLine());
            }
            kv.addView(row, new LinearLayout.LayoutParams(-1, 0, 1f));
            if (r == 0) kv.addView(swHLine());
        }
        card.addView(kv, new LinearLayout.LayoutParams(-1, 0, 1f));
        return card;
    }

    private String[][] swInfoCells() {
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        return new String[][]{
                {"设备型号", Build.MANUFACTURER + " " + Build.MODEL},
                {"系统版本", "Android " + Build.VERSION.RELEASE + " · API " + Build.VERSION.SDK_INT},
                {"助手版本", "v" + com.aion.assistant.BuildConfig.VERSION_NAME + " (" + com.aion.assistant.BuildConfig.VERSION_CODE + ")"},
                {"屏幕", swScreenText() + " · " + dm.densityDpi + " dpi"},
                {"可用内存", swMemoryText()},
                {"昼夜模式", swNightText()}};
    }

    private String swMemoryText() {
        try {
            android.app.ActivityManager am = (android.app.ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
            android.app.ActivityManager.MemoryInfo mi = new android.app.ActivityManager.MemoryInfo();
            am.getMemoryInfo(mi);
            return String.format(java.util.Locale.US, "%.1f GB / %.1f GB", mi.availMem / 1073741824.0, mi.totalMem / 1073741824.0);
        } catch (Throwable t) {
            return "-";
        }
    }

    /** 指标卡（Gnoix 2×2）：可用内存 / 存储空间 / 任务统计 / 运行时长。 */
    private View buildStatsCard() {
        LinearLayout card = swGroupCard();
        String[] labels = {"可用内存", "存储空间", "任务统计", "运行时长"};
        int[] colors = {SW_GREEN, SW_ORANGE, SW_BLUE, SW_PURPLE};
        final SwStatCell[] cells = new SwStatCell[4];
        for (int i = 0; i < 4; i++) cells[i] = swStatCell(labels[i], colors[i]);
        for (int r = 0; r < 2; r++) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setBaselineAligned(false);
            row.addView(cells[r * 2].root, new LinearLayout.LayoutParams(0, -1, 1f));
            row.addView(swVLine());
            row.addView(cells[r * 2 + 1].root, new LinearLayout.LayoutParams(0, -1, 1f));
            card.addView(row, new LinearLayout.LayoutParams(-1, 0, 1f));
            if (r == 0) card.addView(swHLine());
        }
        loadStatsCard(cells);
        pageRefreshers[MOD_OVERVIEW] = () -> loadStatsCard(cells);
        return card;
    }

    /** 指标卡后台读取（按 statsPage 令牌丢弃过期结果）；缓存页复用时重新发起。 */
    private void loadStatsCard(final SwStatCell[] cells) {
        final Context ctx = appCtx();
        final Object pageToken = statsPage;
        statsExecutor.execute(() -> {
            if (pageToken == null || pageToken != statsPage) return;
            final String[] texts = new String[4];
            final String[] units = new String[4];
            final float[] fracs = new float[4];
            try {
                android.app.ActivityManager am = (android.app.ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
                android.app.ActivityManager.MemoryInfo mi = new android.app.ActivityManager.MemoryInfo();
                am.getMemoryInfo(mi);
                texts[0] = String.format(java.util.Locale.US, "%.1f", mi.availMem / 1073741824.0);
                units[0] = String.format(java.util.Locale.US, "GB / %.1f GB", mi.totalMem / 1073741824.0);
                fracs[0] = mi.totalMem > 0 ? (float) mi.availMem / (float) mi.totalMem : 0f;
            } catch (Throwable t) {
                texts[0] = "-";
                units[0] = "";
            }
            try {
                android.os.StatFs sf = new android.os.StatFs(android.os.Environment.getDataDirectory().getPath());
                long avail = sf.getAvailableBytes(), total = sf.getTotalBytes();
                texts[1] = String.format(java.util.Locale.US, "%.1f", avail / 1073741824.0);
                units[1] = "GB 可用";
                fracs[1] = total > 0 ? (float) avail / (float) total : 0f;
            } catch (Throwable t) {
                texts[1] = "-";
                units[1] = "";
            }
            try {
                int count = 0;
                List<com.aion.assistant.taskmgr.TaskManager.RunningApp> running =
                        com.aion.assistant.taskmgr.TaskManager.listRunningApps(ctx, false);
                if (running != null) count = running.size();
                boolean processes = count == 0;
                if (processes) {
                    android.app.ActivityManager am = (android.app.ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
                    List<android.app.ActivityManager.RunningAppProcessInfo> ps = am.getRunningAppProcesses();
                    if (ps != null) count = ps.size();
                }
                texts[2] = count > 0 ? String.valueOf(count) : "-";
                units[2] = count == 0 ? "" : (processes ? "个进程" : "个应用");
                fracs[2] = Math.min(1f, count / 60f);
            } catch (Throwable t) {
                texts[2] = "-";
                units[2] = "";
            }
            try {
                long upMs = android.os.SystemClock.elapsedRealtime();
                long h = upMs / 3600000L;
                long m = (upMs % 3600000L) / 60000L;
                texts[3] = String.valueOf(h);
                units[3] = "小时 " + m + " 分";
                fracs[3] = (upMs % 86400000L) / 86400000f;
            } catch (Throwable t) {
                texts[3] = "-";
                units[3] = "";
            }
            if (pageToken != statsPage) return;
            mainHandler.post(() -> {
                if (pageToken != statsPage || isFinishing() || isDestroyed()) return;
                for (int i = 0; i < 4; i++) swStatApply(cells[i], texts[i] == null ? "-" : texts[i],
                        units[i] == null ? "" : units[i], fracs[i]);
            });
        });
    }

    private static class SwStatCell {
        LinearLayout root;
        TextView value;
        TextView unit;
        View fill;
        View rest;
    }

    private SwStatCell swStatCell(String label, int barColor) {
        SwStatCell c = new SwStatCell();
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER_VERTICAL);
        root.setPadding(dp(24), dp(16), dp(24), dp(16));
        root.addView(swText(label, 15, gxSub(), false));
        LinearLayout valRow = new LinearLayout(this);
        valRow.setOrientation(LinearLayout.HORIZONTAL);
        valRow.setGravity(Gravity.BOTTOM);
        valRow.setPadding(0, dp(6), 0, 0);
        TextView value = swText("—", 29, gxText(), true);
        valRow.addView(value);
        TextView unit = swText("", 15, gxSub(), false);
        LinearLayout.LayoutParams ulp = new LinearLayout.LayoutParams(-2, -2);
        ulp.leftMargin = dp(5);
        ulp.bottomMargin = dp(3);
        valRow.addView(unit, ulp);
        root.addView(valRow);
        LinearLayout track = new LinearLayout(this);
        track.setOrientation(LinearLayout.HORIZONTAL);
        track.setBackground(swRound(gxElevated(), 3));
        track.setClipToOutline(true);
        View fill = new View(this);
        fill.setBackground(swRound(gxColor(barColor), 3));
        View rest = new View(this);
        track.addView(fill, new LinearLayout.LayoutParams(0, -1, 0.01f));
        track.addView(rest, new LinearLayout.LayoutParams(0, -1, 0.99f));
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(-1, dp(6));
        tlp.topMargin = dp(10);
        root.addView(track, tlp);
        c.root = root;
        c.value = value;
        c.unit = unit;
        c.fill = fill;
        c.rest = rest;
        return c;
    }

    private void swStatApply(SwStatCell c, String value, String unit, float frac) {
        c.value.setText(value);
        c.unit.setText(unit);
        float f = Math.max(0.01f, Math.min(0.99f, frac));
        LinearLayout.LayoutParams flp = (LinearLayout.LayoutParams) c.fill.getLayoutParams();
        flp.weight = f;
        c.fill.setLayoutParams(flp);
        LinearLayout.LayoutParams rlp = (LinearLayout.LayoutParams) c.rest.getLayoutParams();
        rlp.weight = 1f - f;
        c.rest.setLayoutParams(rlp);
    }

    /** 概览状态迷你卡（Gnoix statusMiniCard）：soft 图标 + 标题 19 + 状态 16 + 箭头；开启时 tintWash + 状态色描边。 */
    private View buildStatusCard(List<Feature> sys, final String title, int iconRes) {
        final Feature f = swFeature(sys, title);
        final int color = swColor(title, f != null ? f.module : 0);
        final LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding(dp(20), dp(10), dp(16), dp(10));
        card.setBackground(swMiniBg(color, false));
        card.setClipToOutline(true);
        if (!swNight()) card.setElevation(dp(2));
        card.addView(swTileSoft(iconRes, color, 44, 13));
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, -2, 1f);
        tlp.leftMargin = dp(14);
        texts.setLayoutParams(tlp);
        texts.addView(swText(title, 19, gxText(), true));
        final TextView status = swText("读取中…", 16, gxSub(), false);
        status.setSingleLine(true);
        status.setEllipsize(android.text.TextUtils.TruncateAt.END);
        status.setPadding(0, dp(2), 0, 0);
        texts.addView(status);
        card.addView(texts);
        TextView chev = swText("›", 28, gxTertiary(), false);
        chev.setGravity(Gravity.CENTER);
        card.addView(chev, new LinearLayout.LayoutParams(dp(20), dp(40)));
        if (f != null && f.toggle != null) {
            Runnable refresh = () -> f.toggle.read((state, message) -> {
                if (isFinishing() || isDestroyed()) return;
                swApplyStatus(title, status, card, color, state);
            });
            card.setTag(refresh);
            if ("日行灯".equals(title)) registerDrlPoll(card);
            refresh.run();
        }
        if (f != null && f.action != null) {
            addRipple(card);
            card.setContentDescription(title);
            card.setOnClickListener(v -> f.action.run());
        }
        return card;
    }

    private void swApplyStatus(String title, TextView status, View card, int color, ToggleState state) {
        boolean on = state == ToggleState.ON;
        String text;
        if (state == ToggleState.UNKNOWN) {
            text = "无法读取";
        } else if ("车机壁纸".equals(title)) {
            text = on ? "已开启" : "未开启";
        } else if ("文件管理".equals(title)) {
            text = !on ? "开关已关闭"
                    : "FAILED".equals(FileShareService.getRuntimeState()) ? "启动失败" : "开关已打开";
        } else {
            text = on ? "已开启" : "已关闭";
        }
        status.setText(text);
        if ("启动失败".equals(text)) {
            status.setTextColor(gxSub());
            if (card != null) card.setBackground(swMiniBg(color, false));
        } else {
            status.setTextColor(on ? gxGreen() : gxSub());
            if (card != null) card.setBackground(swMiniBg(color, on));
        }
        if (on && "STARTING".equals(FileShareService.getRuntimeState())) {
            // 刚开启、服务还在 STARTING：1s / 3s 后按卡片上挂的刷新 Runnable 重读一次最终状态
            final Runnable retry = () -> {
                if (isFinishing() || isDestroyed()) return;
                if (card != null && card.getTag() instanceof Runnable) {
                    ((Runnable) card.getTag()).run();
                }
            };
            status.postDelayed(retry, 1000L);
            status.postDelayed(retry, 3000L);
        }
    }

    // ---------------- 系统控制页 ----------------

    private void swAddBlock(LinearLayout parent, View child, float weight, int bottomMarginDp) {
        LinearLayout.LayoutParams lp = weight > 0
                ? new LinearLayout.LayoutParams(-1, 0, weight)
                : new LinearLayout.LayoutParams(-1, -2);
        lp.bottomMargin = dp(bottomMarginDp);
        parent.addView(child, lp);
    }

    private LinearLayout swInfoRow(int iconRes, int color, String title, String desc, String value) {
        TextView val = swText(value, 17, gxSub(), false);
        val.setSingleLine(true);
        val.setEllipsize(android.text.TextUtils.TruncateAt.END);
        return swGroupRowBase(iconRes, color, title, desc, val, null, null);
    }

    /** 实时信息行：缓存页恢复显示时由 refreshAllPills 重新读取值。 */
    private LinearLayout swInfoRowLive(int iconRes, int color, String title, String desc,
            final java.util.function.Supplier<String> value) {
        final TextView val = swText(value.get(), 17, gxSub(), false);
        val.setSingleLine(true);
        val.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout row = swGroupRowBase(iconRes, color, title, desc, val, null, null);
        row.setTag((Runnable) () -> val.setText(value.get()));
        return row;
    }

    /** 分段选项行（上下结构）：图标 + 标题/说明，下方胶囊分段（GnoixCompactPillToggle）。 */
    private LinearLayout swStackSegRow(final Feature f, int iconRes, int color, String title, String desc) {
        LinearLayout block = new LinearLayout(this);
        block.setOrientation(LinearLayout.VERTICAL);
        block.setPadding(dp(24), dp(14), dp(24), dp(14));
        block.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.addView(swTile(iconRes, color, 44, 13, true));
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, -2, 1f);
        tlp.leftMargin = dp(16);
        texts.setLayoutParams(tlp);
        texts.addView(swText(title, 21, gxText(), true));
        TextView d = swText(desc, 16, gxSub(), false);
        d.setSingleLine(true);
        d.setEllipsize(android.text.TextUtils.TruncateAt.END);
        d.setPadding(0, dp(2), 0, 0);
        texts.addView(d);
        top.addView(texts);
        block.addView(top);
        if (f != null && f.options != null) {
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(-2, -2);
            slp.topMargin = dp(12);
            block.addView(buildSegmented(f, color), slp);
        }
        return block;
    }

    private void buildSystemPage(LinearLayout page) {
        final List<Feature> sys = sysFeatures();

        LinearLayout cols = new LinearLayout(this);
        cols.setOrientation(LinearLayout.HORIZONTAL);
        cols.setBaselineAligned(false);
        page.addView(cols, new LinearLayout.LayoutParams(-1, 0, 1f));

        // ---------------- 左列 ----------------
        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(0, -1, 1f);
        llp.rightMargin = dp(18);
        cols.addView(left, llp);

        swAddBlock(left, swGroupHead("开关", "整行点击即可切换"), 0, 0);
        LinearLayout swCard = swGroupCard();
        swCard.addView(swSwitchRow(swFeature(sys, "ADB 开关"), R.drawable.ic_adb, SW_BLUE, "ADB 开关",
                "仅连接可信设备，用后请关闭",
                (state, busy) -> busy ? "处理中…" : state == ToggleState.ON ? "已开启 · 端口 " + adbPortText()
                        : state == ToggleState.OFF ? "已关闭 · 端口 " + adbPortText() : "无法读取"));
        swCard.addView(swDivider(84));
        swCard.addView(backKeyRow(sys));
        swCard.addView(swDivider(84));
        swCard.addView(swSwitchRow(swFeature(sys, "日行灯"), R.drawable.ic_drl, SW_ORANGE, "日行灯",
                "仅部分车型支持",
                (state, busy) -> busy ? "连接中…" : state == ToggleState.ON ? "已开启"
                        : state == ToggleState.OFF ? "已关闭" : "无法读取（车机服务未连接）"));
        swFillRows(swCard);
        swAddBlock(left, swCard, 0.92f, 18);

        swAddBlock(left, swGroupHead("旋转与熄屏", "点选项立即生效"), 0, 0);
        LinearLayout rotCard = swGroupCard();
        rotCard.addView(swStackSegRow(swFeature(sys, "屏幕旋转方向"), R.drawable.ic_rotate, SW_TEAL,
                "屏幕旋转方向", "自动跟随重力传感器，或锁定指定角度"));
        rotCard.addView(swDivider(24));
        rotCard.addView(swStackSegRow(swFeature(sys, "熄屏时间"), R.drawable.ic_clock, SW_INDIGO,
                "熄屏时间", "无操作后自动关闭屏幕"));
        swFillRows(rotCard);
        swAddBlock(left, rotCard, 0.9f, 18);

        swAddBlock(left, swGroupHead("更多", null), 0, 0);
        LinearLayout moreCard = swGroupCard();
        moreCard.addView(swEntryRow(R.drawable.ic_tools, SW_ORANGE, "系统工具",
                "网络诊断、内存、动画与屏幕", null, this::openTools));
        moreCard.addView(swDivider(84));
        moreCard.addView(swEntryRow(R.drawable.ic_shell, SW_GRAY, "Shell 终端",
                "执行系统命令", "谨慎操作", this::openShell));
        swFillRows(moreCard);
        swAddBlock(left, moreCard, 0.72f, 0);

        // ---------------- 右列 ----------------
        LinearLayout right = new LinearLayout(this);
        right.setOrientation(LinearLayout.VERTICAL);
        cols.addView(right, new LinearLayout.LayoutParams(0, -1, 1f));

        swAddBlock(right, swGroupHead("显示与沉浸", "开启后可查看更多选项"), 0, 0);
        swAddBlock(right, buildImmersiveCard(swFeature(sys, "沉浸模式")), 0, 18);

        swAddBlock(right, swGroupHead("当前状态", "实时读取"), 0, 0);
        LinearLayout statusCard = swGroupCard();
        statusCard.addView(swInfoRowLive(R.drawable.ic_moon, SW_PURPLE, "昼夜模式", "车机当前模式",
                this::swNightText));
        statusCard.addView(swDivider(84));
        final android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        statusCard.addView(swInfoRowLive(R.drawable.ic_display, SW_BLUE, "屏幕", "当前显示分辨率",
                () -> swScreenText() + " · " + dm.densityDpi + " dpi"));
        statusCard.addView(swDivider(84));
        statusCard.addView(swInfoRowLive(R.drawable.ic_taskmgr, SW_GREEN, "可用内存", "系统内存占用", this::swMemoryText));
        statusCard.addView(swDivider(84));
        statusCard.addView(swInfoRowLive(R.drawable.ic_clock, SW_ORANGE, "运行时长", "本次开机以来", this::swUptimeText));
        swFillRows(statusCard);
        swAddBlock(right, statusCard, 1f, 0);
    }

    /** 沉浸模式卡（Gnoix 分组卡）：开关行（整行可点）+ 就地展开的内嵌面板（恢复系统栏 / 全局沉浸 / policy_control / 全部关闭并恢复） */
    private LinearLayout buildImmersiveCard(final Feature f) {
        final int accent = SW_BLUE;
        LinearLayout card = swGroupCard();
        final TextView val = swText("读取中…", 17, gxSub(), false);
        val.setSingleLine(true);
        val.setEllipsize(android.text.TextUtils.TruncateAt.END);
        View pill = null;
        if (f != null && f.toggle != null) {
            pill = buildPill(f, accent, (state, busy) -> {
                if (busy) {
                    val.setText("处理中…");
                } else if (state == ToggleState.ON) {
                    val.setText("已开启");
                } else if (state == ToggleState.OFF) {
                    val.setText("已关闭");
                } else {
                    val.setText("无法读取");
                }
            });
        }
        LinearLayout headRow = swGroupRowBase(R.drawable.ic_display, accent, "沉浸模式",
                "全屏显示，隐藏系统状态栏和导航栏", val, pill, null);
        card.addView(headRow);

        boolean on = false, global = false;
        try {
            on = DisplayController.isAppImmersiveEnabled(appCtx());
        } catch (Throwable t) { }
        try {
            global = DisplayController.isGlobalImmersiveEnabled(appCtx());
        } catch (Throwable t) { }
        if (on || global) {
            LinearLayout sub = new LinearLayout(this);
            sub.setOrientation(LinearLayout.VERTICAL);
            sub.setBackground(swInsetBg());
            sub.setClickable(true);   // 子面板自己消费点击：点它不会误触发整行切换
            sub.addView(swInsetRow(R.drawable.ic_display, SW_TEAL, "恢复系统栏",
                    "临时退出沉浸，显示状态栏和导航栏",
                    swPillButton("执行", SW_TEAL, true, this::swRestoreSystemBars)));
            sub.addView(swDivider(67));
            Feature synthetic = new Feature("", "全局沉浸", "", R.color.ios_teal, R.drawable.ic_display, null,
                    MOD_SYSTEM, globalImmersiveToggle);
            sub.addView(swInsetRow(R.drawable.ic_display, SW_BLUE, "全局沉浸",
                    "对其他 App 也隐藏系统栏（需二次确认）", buildPill(synthetic, accent)));
            sub.addView(swDivider(67));
            String policyNow = "";
            try {
                policyNow = DisplayController.readPolicyControl(appCtx());
            } catch (Throwable t) { }
            final String policyShown = DisplayController.describePolicyControl(policyNow);
            sub.addView(swInsetRow(R.drawable.ic_tools, SW_GRAY, "系统栏设置",
                    "当前设置：" + policyShown, null));
            sub.addView(swDivider(67));
            sub.addView(swInsetRow(R.drawable.ic_power, SW_RED, "全部关闭并恢复",
                    "关闭所有沉浸模式",
                    swPillButton("执行", SW_RED, true, this::confirmRestoreAllImmersive)));
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(-1, -2);
            slp.setMargins(dp(20), 0, dp(20), dp(18));
            card.addView(sub, slp);
        } else {
            LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(-1, -2);
            hlp.setMargins(dp(20), 0, dp(20), dp(18));
            card.addView(swHintBox("沉浸已关闭",
                    "开启后可恢复系统栏，或另行确认开启全局沉浸。"), hlp);
        }
        if (pill != null) bindWholeCardToggle(headRow, pill, "沉浸模式");
        return card;
    }

    /**
     * 「全部关闭并恢复」二次确认：和 DisplayActivity 的「全部关闭并恢复」同一个出口
     * （exitAllImmersive：关本 App 沉浸 + 清全局沉浸规则 + policy_control 恢复原值），
     * 确认后执行并提示。
     */
    private void confirmRestoreAllImmersive() {
        String policy = "";
        try {
            policy = DisplayController.readPolicyControl(appCtx());
        } catch (Throwable t) { }
        immersiveBuilder()
                .setTitle("全部关闭并恢复？")
                .setMessage("将关闭本 App 的沉浸模式与全局沉浸，并把系统栏设置恢复为原值。\n\n当前系统栏设置："
                        + DisplayController.describePolicyControl(policy)
                        + "\n恢复后状态栏与导航栏会重新显示。")
                .setPositiveButton("全部关闭并恢复", (dialog, which) -> swRestoreSystemBars())
                .setNegativeButton("取消", null)
                .show();
    }

    /** 恢复系统栏：全部关闭沉浸并恢复系统栏（含全局沉浸），走紧急逃生出口不因隔离被挡 */
    private void swRestoreSystemBars() {
        DisplayController.emergencyExitAllImmersive(appCtx(), success -> {
            if (isFinishing() || isDestroyed()) return;
            boolean appOn = DisplayController.isAppImmersiveEnabled(appCtx());
            String policy = DisplayController.readPolicyControl(appCtx());
            boolean anyImmersive = !DisplayController.stripImmersiveRules(policy).equals(policy);
            if (!success || appOn || anyImmersive) {
                Toast.makeText(this, DisplayController.settingsFailureMessage(appCtx(), "全部关闭未确认：" + DisplayController.describePolicyControl(policy)),
                        Toast.LENGTH_LONG).show();
            } else {
                Toast.makeText(this, "已全部关闭沉浸并恢复系统栏", Toast.LENGTH_SHORT).show();
            }
            applyImmersiveFullscreen();
            rebuildKeepScroll();
            refreshAdbStatus();
        });
    }

    /** 分段控件卡（半宽）：屏幕旋转方向 / 熄屏时间 */
    private LinearLayout buildSegmentedCard(final Feature f, String title, String desc) {
        final int accent = swColor(title, f != null ? f.module : 0);
        LinearLayout card = swCard(22, 20);
        card.addView(swCardTop(R.drawable.ic_display, accent, title, desc));
        if (f != null && f.options != null) {
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(-2, -2);
            slp.topMargin = dp(18);
            card.addView(buildSegmented(f, accent), slp);
        }
        return card;
    }

    // ---------------- 应用管理页 ----------------

    /** 入口卡：顶部图标+标题+说明，底部值文字 + 右箭头，整卡可点 */
    private LinearLayout buildEntryCard(final Feature f, String title, String desc, String valueText) {
        final int accent = swColor(title, f != null ? f.module : 0);
        LinearLayout card = swCard(20, 18);
        card.addView(swCardTop(f != null ? f.iconRes : R.drawable.ic_info, accent, title, desc));
        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.HORIZONTAL);
        bottom.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(-1, -2);
        blp.topMargin = dp(14);
        bottom.setLayoutParams(blp);
        TextView val = swText(valueText, 16, swSub(), false);
        val.setSingleLine(true);
        val.setEllipsize(android.text.TextUtils.TruncateAt.END);
        val.setTag("desc");
        bottom.addView(val, new LinearLayout.LayoutParams(0, -2, 1f));
        TextView chev = swText("›", 30, swSubDim(), false);
        chev.setGravity(Gravity.CENTER);
        bottom.addView(chev, new LinearLayout.LayoutParams(dp(22), dp(44)));
        card.addView(bottom);
        if (f != null && f.action != null) {
            addRipple(card);
            card.setContentDescription(title);
            card.setOnClickListener(v -> f.action.run());
        }
        return card;
    }

    private void swSetRowDesc(View row, String text) {
        View v = row.findViewWithTag("desc");
        if (v instanceof TextView) ((TextView) v).setText(text);
    }

    // ================= 其余页面公共构件（Gnoix 风格） =================

    /** 迷你统计卡（Gnoix statusMiniCard 风格）：soft 图标 + 标题 19 + 值 16 + 箭头；可点击。 */
    private LinearLayout swMiniStatCard(int iconRes, int color, String title, String valueText, final Runnable action) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding(dp(20), dp(10), dp(16), dp(10));
        card.setBackground(swMiniBg(color, false));
        card.setClipToOutline(true);
        if (!swNight()) card.setElevation(dp(2));
        card.addView(swTileSoft(iconRes, color, 44, 13));
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, -2, 1f);
        tlp.leftMargin = dp(14);
        texts.setLayoutParams(tlp);
        texts.addView(swText(title, 19, gxText(), true));
        TextView val = swText(valueText, 16, color == SW_GRAY ? gxSub() : gxColor(color), false);
        val.setSingleLine(true);
        val.setEllipsize(android.text.TextUtils.TruncateAt.END);
        val.setPadding(0, dp(2), 0, 0);
        val.setTag("value");
        texts.addView(val);
        card.addView(texts);
        TextView chev = swText("›", 28, gxTertiary(), false);
        chev.setGravity(Gravity.CENTER);
        card.addView(chev, new LinearLayout.LayoutParams(dp(20), dp(40)));
        if (action != null) {
            addRipple(card);
            card.setContentDescription(title);
            card.setOnClickListener(v -> action.run());
        }
        return card;
    }

    private void swSetRowValue(View row, String text) {
        View v = row.findViewWithTag("value");
        if (v instanceof TextView) ((TextView) v).setText(text);
    }

    /** Bento 入口卡（Gnoix quickBentoSection）：48 渐变图标 + 箭头 + 标题 22 + 说明 16 + meta 15。 */
    private LinearLayout swBentoCard(int iconRes, int color, String title, String desc,
                                     String meta, int metaColor, final Runnable action) {
        LinearLayout card = swGroupCard();
        card.setPadding(dp(24), dp(22), dp(24), dp(22));
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.addView(swTile(iconRes, color, 48, 14, true));
        top.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));
        TextView chev = swText("›", 28, gxTertiary(), false);
        chev.setGravity(Gravity.CENTER);
        top.addView(chev, new LinearLayout.LayoutParams(dp(20), dp(40)));
        card.addView(top);
        TextView t = swText(title, 22, gxText(), true);
        t.setPadding(0, dp(14), 0, 0);
        card.addView(t);
        TextView d = swText(desc, 16, gxSub(), false);
        d.setPadding(0, dp(3), 0, 0);
        d.setSingleLine(true);
        d.setEllipsize(android.text.TextUtils.TruncateAt.END);
        card.addView(d);
        if (meta != null && !meta.isEmpty()) {
            TextView m = swText(meta, 15, metaColor, true);
            m.setPadding(0, dp(10), 0, 0);
            m.setSingleLine(true);
            m.setTag("value");
            card.addView(m);
        }
        if (action != null) {
            addRipple(card);
            card.setContentDescription(title);
            card.setOnClickListener(v -> action.run());
        }
        return card;
    }

    /** 应用行（Gnoix AppRowCard）：62 应用图标 + 名称 21 + 状态标签 + 等宽包名 14 + 箭头。 */
    private LinearLayout swAppRow(android.graphics.drawable.Drawable icon, String name, String pkg,
                                  String tagText, int tagColor) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(24), dp(10), dp(24), dp(10));
        row.setMinimumHeight(dp(92));
        FrameLayout iconWrap = new FrameLayout(this);
        GradientDrawable ibg = new GradientDrawable();
        ibg.setCornerRadius(dp(15));
        ibg.setColor(gxElevated());
        iconWrap.setBackground(ibg);
        iconWrap.setClipToOutline(true);
        if (icon != null) {
            ImageView iv = new ImageView(this);
            iv.setImageDrawable(icon);
            iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
            iconWrap.addView(iv, new FrameLayout.LayoutParams(-1, -1));
        } else {
            ImageView iv = new ImageView(this);
            iv.setImageResource(R.drawable.ic_apps);
            iv.setColorFilter(gxSub());
            int g = dp(30);
            iconWrap.addView(iv, new FrameLayout.LayoutParams(g, g, Gravity.CENTER));
        }
        row.addView(iconWrap, new LinearLayout.LayoutParams(dp(62), dp(62)));
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, -2, 1f);
        tlp.leftMargin = dp(16);
        texts.setLayoutParams(tlp);
        LinearLayout nameRow = new LinearLayout(this);
        nameRow.setOrientation(LinearLayout.HORIZONTAL);
        nameRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView tvName = swText(name, 21, gxText(), true);
        tvName.setSingleLine(true);
        tvName.setEllipsize(android.text.TextUtils.TruncateAt.END);
        nameRow.addView(tvName);
        if (tagText != null && !tagText.isEmpty()) {
            TextView tag = swTag(tagText, tagColor, false);
            LinearLayout.LayoutParams tglp = new LinearLayout.LayoutParams(-2, dp(28));
            tglp.leftMargin = dp(9);
            nameRow.addView(tag, tglp);
        }
        texts.addView(nameRow);
        TextView tvPkg = swText(pkg == null ? "" : pkg, 14, gxSub(), false);
        tvPkg.setTypeface(Typeface.MONOSPACE, Typeface.NORMAL);
        tvPkg.setSingleLine(true);
        tvPkg.setEllipsize(android.text.TextUtils.TruncateAt.END);
        tvPkg.setPadding(0, dp(3), 0, 0);
        texts.addView(tvPkg);
        row.addView(texts);
        TextView chev = swText("›", 30, gxTertiary(), false);
        chev.setGravity(Gravity.CENTER);
        row.addView(chev, new LinearLayout.LayoutParams(dp(22), dp(44)));
        return row;
    }

    /** 常用命令行：Gnoix 行 + 等宽命令文本（16sp mono）。 */
    private LinearLayout swCmdRow(int iconRes, int color, String title, String cmd, final Runnable action) {
        LinearLayout row = swGroupRowBase(iconRes, color, title, cmd, null, null, action);
        View dv = row.findViewWithTag("desc");
        if (dv instanceof TextView) ((TextView) dv).setTypeface(Typeface.MONOSPACE, Typeface.NORMAL);
        return row;
    }

    // ---------------- 应用管理页 ----------------

    private void buildAppsPage(LinearLayout page) {
        final List<Feature> apps = appFeatures();
        LinearLayout r0 = swRow(0.8f, 18);
        final LinearLayout m1 = swMiniStatCard(R.drawable.ic_apps, SW_GREEN, "已安装应用", "读取中…", this::openApps);
        final LinearLayout m2 = swMiniStatCard(R.drawable.ic_store, SW_ORANGE, "商店目录", "读取中…", this::openStore);
        final LinearLayout m3 = swMiniStatCard(R.drawable.ic_taskmgr, SW_BLUE, "任务列表", "读取中…", this::openTaskMgr);
        swCell(r0, m1, 1f, 18);
        swCell(r0, m2, 1f, 18);
        swCell(r0, m3, 1f, 0);
        page.addView(r0);

        page.addView(swGroupHead("应用速览", "优先显示任务列表中的应用，不足时补充桌面应用"));

        LinearLayout r1 = swRow(1.95f, 18);
        final LinearLayout recentCard = swGroupCard();
        swCell(r1, recentCard, 1f, 0);
        page.addView(r1);

        page.addView(swGroupHead("管理", null));

        LinearLayout r2 = swRow(0.95f, 0);
        LinearLayout manageCard = swGroupCard();
        Feature appF = swFeature(apps, "应用管理");
        Feature storeF = swFeature(apps, "本地商店");
        Feature taskF = swFeature(apps, "后台管理");
        final LinearLayout rowApp = swEntryRow(R.drawable.ic_apps, SW_INDIGO, "应用管理",
                "安装、卸载与管理车机应用", "读取中…",
                appF != null && appF.action != null ? appF.action : this::openApps);
        final LinearLayout rowStore = swEntryRow(R.drawable.ic_store, SW_GREEN, "本地商店",
                "浏览并下载安装应用", "读取中…",
                storeF != null && storeF.action != null ? storeF.action : this::openStore);
        final LinearLayout rowTask = swEntryRow(R.drawable.ic_taskmgr, SW_TEAL, "后台管理",
                "查看任务与清理后台应用", "读取中…",
                taskF != null && taskF.action != null ? taskF.action : this::openTaskMgr);
        manageCard.addView(rowApp);
        manageCard.addView(swDivider(84));
        manageCard.addView(rowStore);
        manageCard.addView(swDivider(84));
        manageCard.addView(rowTask);
        swFillRows(manageCard);
        swCell(r2, manageCard, 1f, 0);
        page.addView(r2);

        loadAppsPage(m1, m2, m3, rowApp, rowStore, rowTask, recentCard);
        pageRefreshers[MOD_APPS] = () -> loadAppsPage(m1, m2, m3, rowApp, rowStore, rowTask, recentCard);
    }

    /** 应用速览：优先任务列表，不足 4 个用桌面应用补齐。返回 [icon, label, pkg, chip] */
    private List<Object[]> swAppPreview(Context ctx,
            List<com.aion.assistant.taskmgr.TaskManager.RunningApp> running) {
        List<Object[]> out = new ArrayList<>();
        android.content.pm.PackageManager resolved;
        try {
            resolved = ctx.getPackageManager();
        } catch (Throwable ignored) {
            resolved = null;
        }
        final android.content.pm.PackageManager pm = resolved;
        java.util.Set<String> seen = new java.util.HashSet<>();
        try {
            if (running != null) {
                for (com.aion.assistant.taskmgr.TaskManager.RunningApp app : running) {
                    if (out.size() >= 4) break;
                    if (app == null || app.packageName == null) continue;
                    if (app.packageName.equals(ctx.getPackageName()) || seen.contains(app.packageName)) continue;
                    if (app.packageName.startsWith("android") || app.packageName.contains("systemui")) continue;
                    android.graphics.drawable.Drawable icon = null;
                    try {
                        if (pm != null) icon = pm.getApplicationIcon(app.packageName);
                    } catch (Throwable ignored) { }
                    seen.add(app.packageName);
                    out.add(new Object[]{icon, com.aion.assistant.taskmgr.TaskManager.resolveLabel(ctx, app), app.packageName, "任务列表"});
                }
            }
        } catch (Throwable ignored) { }
        if (pm != null && out.size() < 4) {
            try {
                android.content.Intent launcher = new android.content.Intent(android.content.Intent.ACTION_MAIN)
                        .addCategory(android.content.Intent.CATEGORY_LAUNCHER);
                List<android.content.pm.ResolveInfo> acts = pm.queryIntentActivities(launcher, 0);
                if (acts != null) {
                    List<android.content.pm.ResolveInfo> sorted = new ArrayList<>(acts);
                    final java.util.Map<String, Long> installTimes = new java.util.HashMap<>();
                    for (android.content.pm.ResolveInfo ri : sorted) {
                        if (ri == null || ri.activityInfo == null || ri.activityInfo.packageName == null) continue;
                        String p = ri.activityInfo.packageName;
                        if (!installTimes.containsKey(p)) {
                            long t = 0L;
                            try {
                                t = pm.getPackageInfo(p, 0).firstInstallTime;
                            } catch (Throwable ignored) { }
                            installTimes.put(p, Long.valueOf(t));
                        }
                    }
                    java.util.Collections.sort(sorted, (a, b) -> {
                        long ta = 0L, tb = 0L;
                        if (a != null && a.activityInfo != null && a.activityInfo.packageName != null) {
                            Long va = installTimes.get(a.activityInfo.packageName);
                            if (va != null) ta = va.longValue();
                        }
                        if (b != null && b.activityInfo != null && b.activityInfo.packageName != null) {
                            Long vb = installTimes.get(b.activityInfo.packageName);
                            if (vb != null) tb = vb.longValue();
                        }
                        return Long.compare(tb, ta);
                    });
                    for (android.content.pm.ResolveInfo ri : sorted) {
                        if (out.size() >= 4) break;
                        if (ri == null || ri.activityInfo == null || ri.activityInfo.packageName == null) continue;
                        String pkg = ri.activityInfo.packageName;
                        if (seen.contains(pkg) || pkg.equals(ctx.getPackageName())) continue;
                        android.graphics.drawable.Drawable icon = null;
                        try {
                            icon = ri.loadIcon(pm);
                        } catch (Throwable ignored) { }
                        String label;
                        try {
                            CharSequence loaded = ri.loadLabel(pm);
                            label = loaded == null || loaded.toString().trim().isEmpty() ? pkg : loaded.toString();
                        } catch (Throwable t) {
                            label = pkg;
                        }
                        seen.add(pkg);
                        out.add(new Object[]{icon, label, pkg, "桌面应用"});
                    }
                }
            } catch (Throwable ignored) { }
        }
        return out;
    }

/** 应用页数据（已安装/商店/任务列表/最近应用）：后台读取，按 statsPage 令牌丢弃过期结果；缓存页复用时重新发起。 */
    private void loadAppsPage(final LinearLayout m1, final LinearLayout m2, final LinearLayout m3,
            final LinearLayout rowApp, final LinearLayout rowStore, final LinearLayout rowTask,
            final LinearLayout recentCard) {
        final Context ctx = appCtx();
        final Object pageToken = statsPage;
        statsExecutor.execute(() -> {
            if (pageToken == null || pageToken != statsPage) return;
            int installed = -1, local = -1;
            List<com.aion.assistant.taskmgr.TaskManager.RunningApp> running = null;
            try {
                installed = ctx.getPackageManager().getInstalledApplications(0).size();
            } catch (Throwable ignored) { }
            try {
                List<com.aion.assistant.store.AppInfo> localApps =
                        com.aion.assistant.store.StoreRepository.getInstance(ctx).loadApps(ctx);
                if (localApps != null) local = localApps.size();
            } catch (Throwable ignored) { }
            try {
                running = com.aion.assistant.taskmgr.TaskManager.listRunningApps(ctx, false);
            } catch (Throwable ignored) { }
            // 目录与任务源可能把读取错误折叠为空列表，只报告本次读到的条目。
            final String installedText = installed < 0 ? "读取失败" : "已安装 " + installed + " 个";
            final String storeText = local < 0 ? "读取失败" : (local == 0 ? "暂无条目" : "目录 " + local + " 项");
            final String taskText = running == null ? "读取失败" : (running.isEmpty() ? "暂无条目" : "列出 " + running.size() + " 个应用");
            final List<Object[]> recent = swAppPreview(ctx, running);
            if (pageToken != statsPage) return;
            mainHandler.post(() -> {
                if (pageToken != statsPage || isFinishing() || isDestroyed()) return;
                swSetRowValue(m1, installedText);
                swSetRowValue(m2, storeText);
                swSetRowValue(m3, taskText);
                swSetRowValue(rowApp, installedText);
                swSetRowValue(rowStore, storeText);
                swSetRowValue(rowTask, taskText);
                recentCard.removeAllViews();
                if (recent.isEmpty()) {
                    recentCard.addView(swGroupRowBase(R.drawable.ic_apps, SW_GRAY, "暂无可展示的应用",
                            "可从下方进入应用管理", null, null, null),
                            new LinearLayout.LayoutParams(-1, -1));
                } else {
                    for (int i = 0; i < recent.size(); i++) {
                        Object[] item = recent.get(i);
                        String chip = String.valueOf(item[3]);
                        int tagColor = "任务列表".equals(chip) ? SW_BLUE : SW_GRAY;
                        LinearLayout row = swAppRow((android.graphics.drawable.Drawable) item[0],
                                String.valueOf(item[1]), String.valueOf(item[2]), chip, tagColor);
                        recentCard.addView(row, new LinearLayout.LayoutParams(-1, 0, 1f));
                        if (i < recent.size() - 1) recentCard.addView(swDivider(102));
                    }
                }
            });
        });
    }

    // ---------------- 媒体与壁纸页 ----------------

    private void buildMediaPage(LinearLayout page) {
        final List<Feature> sys = sysFeatures();
        LinearLayout r1 = swRow(2.7f, 18);
        swCell(r1, buildWallpaperCard(swFeature(sys, "车机壁纸")), 1.9f, 18);
        swCell(r1, buildMediaCard(swFeature(sys, "媒体监听")), 1f, 0);
        page.addView(r1);

        page.addView(swGroupHead("外观", "昼夜模式：首选浅色 / 首选深色 / 自动跟随车机"));

        LinearLayout r2 = swRow(0.62f, 0);
        LinearLayout nightCard = swGroupCard();
        nightCard.addView(swEntryRow(R.drawable.ic_moon, SW_PURPLE, "昼夜模式",
                "自动跟随车机，或首选浅色 / 首选深色", swNightText(), this::showNightDialog));
        swFillRows(nightCard);
        swCell(r2, nightCard, 1f, 0);
        page.addView(r2);
    }

    /** 车机壁纸卡（Gnoix 分组卡）：标题行 + 开关 + 内联设置（预览 / 图源 / 裁剪 / 应用） */
    private LinearLayout buildWallpaperCard(final Feature f) {
        final int accent = SW_PURPLE;
        LinearLayout card = swGroupCard();
        final TextView val = swText("读取中…", 17, gxSub(), false);
        val.setSingleLine(true);
        val.setEllipsize(android.text.TextUtils.TruncateAt.END);
        View pill = null;
        if (f != null && f.toggle != null) {
            pill = buildPill(f, accent, (state, busy) -> {
                if (busy) val.setText("处理中…");
                else if (state == ToggleState.ON) val.setText("已开启");
                else if (state == ToggleState.OFF) val.setText("未开启");
                else val.setText("无法读取");
            });
        }
        LinearLayout head = swGroupRowBase(R.drawable.ic_wallpaper, accent, "车机壁纸",
                "更换桌面壁纸与主题背景", val, pill, null);
        card.addView(head);
        boolean on;
        try {
            on = WallpaperPrefs.isEnabled(appCtx());
        } catch (Throwable t) {
            on = false;
        }
        if (on) {
            card.addView(swDivider(24));
            card.addView(buildWallpaperInline(accent), new LinearLayout.LayoutParams(-1, 0, 1f));
        } else {
            LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(-1, -2);
            hlp.setMargins(dp(20), 0, dp(20), dp(14));
            card.addView(swHintBox("壁纸自动接管已关闭",
                    "开启后可选昼夜壁纸并调整裁剪，仅在桌面「车模模式」显示。"), hlp);
            card.addView(swGroupRowBase(R.drawable.ic_wallpaper, SW_PURPLE, "只在桌面「车模模式」显示",
                    "地图模式下会被高德地图覆盖", null, null, null));
            card.addView(swDivider(84));
            card.addView(swGroupRowBase(R.drawable.ic_display, SW_TEAL, "日间 / 夜间双图源",
                    "分别选择日间与夜间壁纸（含内置壁纸）", null, null, null));
            card.addView(swDivider(84));
            card.addView(swGroupRowBase(R.drawable.ic_tools, SW_ORANGE, "焦点与缩放裁剪",
                    "拖动滑条调整焦点与缩放，松手生效", null, null, null));
            card.addView(swDivider(84));
            card.addView(swGroupRowBase(R.drawable.ic_power, SW_GRAY, "尝试恢复壁纸",
                    "动态壁纸尝试恢复；原静态壁纸回到系统默认", null, null, () -> {
                        boolean ok = WallpaperController.restoreOriginal(appCtx());
                        Toast.makeText(MainActivity.this, ok ? "已关闭自动接管，已提交壁纸恢复请求" : "恢复失败，请检查系统壁纸设置", Toast.LENGTH_SHORT).show();
                        rebuildKeepScroll();
                    }));
        }
        if (pill != null) bindWholeCardToggle(head, pill, "车机壁纸");
        return card;
    }

    /** 媒体监听卡（Gnoix 分组卡）：标题行（点击进媒体页）+ 当前播放内嵌面板 */
    private LinearLayout buildMediaCard(final Feature f) {
        final int accent = SW_TEAL;
        LinearLayout card = swGroupCard();
        card.addView(swGroupRowBase(R.drawable.ic_media, accent, "媒体监听", "正在播放的歌名与进度",
                swText("点击进入", 17, gxSub(), false), null, this::openMedia));

        LinearLayout sub = new LinearLayout(this);
        sub.setOrientation(LinearLayout.VERTICAL);
        sub.setBackground(swInsetBg());
        sub.setPadding(dp(18), dp(16), dp(18), dp(16));
        sub.addView(swText("当前播放", 15, gxTertiary(), true));
        final TextView song = swText("—", 21, gxText(), true);
        song.setSingleLine(true);
        song.setEllipsize(android.text.TextUtils.TruncateAt.END);
        song.setPadding(0, dp(8), 0, 0);
        sub.addView(song);
        final TextView artist = swText("读取中…", 16, gxSub(), false);
        artist.setSingleLine(true);
        artist.setEllipsize(android.text.TextUtils.TruncateAt.END);
        sub.addView(artist);
        LinearLayout track = new LinearLayout(this);
        track.setOrientation(LinearLayout.HORIZONTAL);
        track.setBackground(swRound(gxElevated(), 3));
        track.setClipToOutline(true);
        final View fill = new View(this);
        fill.setBackground(swRound(gxColor(accent), 3));
        final View rest = new View(this);
        track.addView(fill, new LinearLayout.LayoutParams(0, -1, 0.01f));
        track.addView(rest, new LinearLayout.LayoutParams(0, -1, 0.99f));
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(-1, dp(6));
        tlp.topMargin = dp(14);
        sub.addView(track, tlp);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(-1, -2);
        slp.setMargins(dp(20), 0, dp(20), dp(20));
        card.addView(sub, slp);

        LinearLayout openWrap = new LinearLayout(this);
        openWrap.setOrientation(LinearLayout.HORIZONTAL);
        openWrap.setGravity(Gravity.CENTER);
        openWrap.setPadding(dp(20), 0, dp(20), dp(20));
        openWrap.addView(swPillButton("打开媒体页", SW_TEAL, true, this::openMedia));
        card.addView(openWrap, new LinearLayout.LayoutParams(-1, 0, 1f));

        final Context ctx = appCtx();
        mediaPreviewRefresh = () -> {
            final int request = ++mediaPreviewGeneration;
            try {
                android.os.AsyncTask.THREAD_POOL_EXECUTOR.execute(() -> {
                    String title = null, who = null;
                    boolean playing = false;
                    int state = com.aion.assistant.media.MediaMonitor.PlaybackResult.STATE_UNAVAILABLE;
                    try {
                        com.aion.assistant.media.MediaMonitor.PlaybackResult result =
                                com.aion.assistant.media.MediaMonitor.readNowPlaying(ctx);
                        state = result.getState();
                        com.aion.assistant.media.MediaInfo info = result.getInfo();
                        if (info != null && !info.isEmpty()) {
                            title = info.getTitle();
                            who = info.getArtist();
                            playing = info.isPlaying();
                        }
                    } catch (Throwable ignored) { }
                    final String t = title, a = who;
                    final boolean p = playing;
                    final int readState = state;
                    mainHandler.post(() -> {
                        if (request != mediaPreviewGeneration || !resumed || !card.isAttachedToWindow()
                                    || isFinishing() || isDestroyed()) return;
                        song.setText(t == null || t.trim().isEmpty() ? "—" : t);
                        String sub2 = a == null ? "" : a;
                        artist.setText(sub2.isEmpty() ? mediaOverviewStatus(readState, p) : sub2);
                        float f2 = p ? 0.99f : 0.01f;
                        LinearLayout.LayoutParams flp = (LinearLayout.LayoutParams) fill.getLayoutParams();
                        flp.weight = f2;
                        fill.setLayoutParams(flp);
                        LinearLayout.LayoutParams rlp = (LinearLayout.LayoutParams) rest.getLayoutParams();
                        rlp.weight = 1f - f2;
                        rest.setLayoutParams(rlp);
                    });
                });
            } catch (java.util.concurrent.RejectedExecutionException rejected) {
                artist.setText("无法读取媒体状态");
            }
        };
        if (resumed) mediaPreviewRefresh.run();
        return card;
    }

    private static String mediaOverviewStatus(int state, boolean playing) {
        switch (state) {
            case com.aion.assistant.media.MediaMonitor.PlaybackResult.STATE_OK: return playing ? "正在播放" : "未在播放";
            case com.aion.assistant.media.MediaMonitor.PlaybackResult.STATE_NO_SESSION: return "无媒体会话";
            case com.aion.assistant.media.MediaMonitor.PlaybackResult.STATE_NO_METADATA: return "媒体会话未提供详情";
            default: return "无法读取媒体状态";
        }
    }

    // ---------------- 快捷操作页（文件管理内联面板） ----------------

    private void buildQuickPage(LinearLayout page) {
        final List<Feature> sys = sysFeatures();
        final Feature f = swFeature(sys, "文件管理");
        final int accent = SW_PINK;
        LinearLayout row = swRow(1.95f, 18);
        LinearLayout card = swGroupCard();
        final TextView val = swText("读取中…", 17, gxSub(), false);
        val.setSingleLine(true);
        val.setEllipsize(android.text.TextUtils.TruncateAt.END);
        View pill = null;
        if (f != null && f.toggle != null) {
            pill = buildPill(f, accent, (state, busy) -> {
                if (busy) val.setText("处理中…");
                else if (state == ToggleState.ON) val.setText("FAILED".equals(FileShareService.getRuntimeState()) ? "启动失败" : "开关已打开");
                else if (state == ToggleState.OFF) val.setText("开关已关闭");
                else val.setText("无法读取");
            });
        }
        LinearLayout head = swGroupRowBase(R.drawable.ic_files, accent, "文件管理",
                "局域网内网页浏览 / 传文件（PIN 保护）", val, pill, null);
        card.addView(head);
        boolean on;
        try {
            on = FileSharePrefs.isEnabled(appCtx());
        } catch (Throwable t) {
            on = false;
        }
        if (on) {
            card.addView(swDivider(24));
            card.addView(buildFileInlinePanel(accent), new LinearLayout.LayoutParams(-1, 0, 1f));
        } else {
            LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(-1, -2);
            hlp.setMargins(dp(20), 0, dp(20), dp(14));
            card.addView(swHintBox("文件管理开关已关闭",
                    "仅在可信网络开启。请妥善保管 PIN，按需开放上传和删除权限。"), hlp);
            card.addView(swInfoRow(R.drawable.ic_files, SW_PINK, "访问地址", "同一热点 / 局域网内浏览器打开", "启动后显示"));
            card.addView(swDivider(84));
            card.addView(swInfoRow(R.drawable.ic_perms, SW_YELLOW, "访问 PIN", "每次启动生成，可随时更换", "启动后生成"));
            card.addView(swDivider(84));
            String rootPath = "";
            try { rootPath = FileSharePrefs.getRootPath(appCtx()); } catch (Throwable ignored) { }
            card.addView(swInfoRow(R.drawable.ic_shell, SW_ORANGE, "共享目录", "网页端可访问的根目录", rootPath == null ? "-" : rootPath));
        }
        if (pill != null) bindWholeCardToggle(head, pill, "文件管理");
        swCell(row, card, 1f, 0);
        page.addView(row);

        page.addView(swGroupHead("使用说明", "局域网内网页浏览 / 传文件"));
        LinearLayout r2 = swRow(0.95f, 0);
        LinearLayout helpCard = swGroupCard();
        helpCard.addView(swGroupRowBase(R.drawable.ic_files, SW_PINK, "同一热点 / 局域网访问",
                "浏览器打开地址后，弹窗账号填 aion、密码填 6 位 PIN", null, null, null));
        helpCard.addView(swDivider(84));
        helpCard.addView(swGroupRowBase(R.drawable.ic_perms, SW_YELLOW, "PIN 保护",
                "每次启动可查看或更换访问 PIN", null, null, null));
        helpCard.addView(swDivider(84));
        helpCard.addView(swGroupRowBase(R.drawable.ic_tools, SW_ORANGE, "网页端权限",
                "浏览 / 下载 / 上传 / 删除 / 重命名可分别开关", null, null, null));
        swFillRows(helpCard);
        swCell(r2, helpCard, 1f, 0);
        page.addView(r2);
    }

    // ---------------- 任务与终端页 ----------------

    private void buildTasksPage(LinearLayout page) {
        final List<Feature> tasks = taskFeatures();
        LinearLayout r1 = swRow(1.05f, 18);
        final LinearLayout bentoBoot = swBentoCard(R.drawable.ic_boottask, SW_ORANGE, "开机任务",
                "开机自动执行命令", "读取中…", gxGreen(), this::openBootTask);
        final LinearLayout bentoShell = swBentoCard(R.drawable.ic_shell, SW_TEAL, "Shell 终端",
                "执行系统命令", "谨慎操作", gxSub(), this::openShell);
        swCell(r1, bentoBoot, 1f, 18);
        swCell(r1, bentoShell, 1f, 0);
        page.addView(r1);

        page.addView(swGroupHead("常用命令", "点按打开终端，需手动输入"));

        LinearLayout r2 = swRow(1.85f, 12);
        LinearLayout cmdCard = swGroupCard();
        String[][] cmds = {
                {"查看车机网络状态", "ip addr · dumpsys connectivity"},
                {"查看高德进程", "ps -A | grep autonavi"},
                {"抓取主日志", "logcat -d -b main > /sdcard/main.log"}};
        int[] colors = {SW_TEAL, SW_BLUE, SW_ORANGE};
        for (int i = 0; i < cmds.length; i++) {
            cmdCard.addView(swCmdRow(R.drawable.ic_shell, colors[i % colors.length],
                    cmds[i][0], cmds[i][1], this::openShell));
            cmdCard.addView(swDivider(84));
        }
        cmdCard.addView(swCmdRow(R.drawable.ic_shell, SW_GRAY, "自定义命令", "打开终端并手动输入命令", this::openShell));
        swFillRows(cmdCard);
        swCell(r2, cmdCard, 1f, 0);
        page.addView(r2);

        TextView note = swText("请手动输入命令，确认无误后再执行。已启用的开机任务每次开机自动运行一次。",
                14, gxTertiary(), false);
        note.setPadding(dp(6), 0, dp(6), 0);
        page.addView(note);

        loadTasksPage(bentoBoot);
        pageRefreshers[MOD_TASKS] = () -> loadTasksPage(bentoBoot);
    }

/** 任务页开机任务数量：后台读取；缓存页复用时重新发起。 */
    private void loadTasksPage(final LinearLayout bentoBoot) {
        final Context ctx = appCtx();
        final Object token = statsPage;
        toggleExecutor.execute(() -> {
            int enabled = -1;
            try {
                enabled = com.aion.assistant.boottask.BootTaskStore.getInstance(ctx).getEnabledCount();
            } catch (Throwable ignored) { }
            final int n = enabled;
            mainHandler.post(() -> {
                if (isFinishing() || isDestroyed() || token != statsPage) return;
                if (n >= 0) swSetRowValue(bentoBoot, "已启用 " + n + " 项");
            });
        });
    }

    // ---------------- 设置页 ----------------

    private void buildSettingsPage(LinearLayout page) {
        final List<Feature> apps = appFeatures();

        page.addView(swGroupHead("外观", "选择助手的昼夜模式"));
        LinearLayout appearance = buildAppearanceCard();
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(-1, 0, 1.25f);
        alp.bottomMargin = dp(16);
        page.addView(appearance, alp);

        page.addView(swGroupHead("管理", null));
        LinearLayout manageCard = swGroupCard();
        Feature permF = swFeature(apps, "权限管理");
        Feature autoF = swFeature(apps, "自启管理");
        manageCard.addView(swEntryRow(R.drawable.ic_perms, SW_YELLOW, "权限管理", "管理应用的系统权限", null,
                permF != null && permF.action != null ? permF.action : this::openPermissions));
        manageCard.addView(swDivider(84));
        manageCard.addView(swEntryRow(R.drawable.ic_autostart, SW_GREEN, "自启管理", "设置应用开机自启动", null,
                autoF != null && autoF.action != null ? autoF.action : this::openAutoStart));
        swFillRows(manageCard);
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(-1, 0, 0.88f);
        mlp.bottomMargin = dp(16);
        page.addView(manageCard, mlp);

        page.addView(swGroupHead("关于", null));
        LinearLayout aboutCard = swGroupCard();
        aboutCard.addView(swEntryRow(R.drawable.ic_info, SW_BLUE, "Aion Assistant",
                "车机控制中心 · 版本 v" + com.aion.assistant.BuildConfig.VERSION_NAME
                        + " (" + com.aion.assistant.BuildConfig.VERSION_CODE + ")", "当前版本", null));
        aboutCard.addView(swDivider(84));
        aboutCard.addView(swEntryRow(R.drawable.ic_info, SW_GRAY, "开源与致谢",
                "开源组件 / 项目仓库 / 版本信息", null, this::showThanksDialog));
        swFillRows(aboutCard);
        page.addView(aboutCard, new LinearLayout.LayoutParams(-1, 0, 0.88f));
    }

    /** 外观卡（Gnoix 分组卡）：昼夜模式胶囊分段（自动跟随车机 / 首选浅色 / 首选深色）+ 当前外观 + 主题风格 */
    private LinearLayout buildAppearanceCard() {
        final int accent = SW_PURPLE;
        LinearLayout card = swGroupCard();
        Feature synthetic = new Feature("", "外观", "", R.color.ios_purple, R.drawable.ic_moon, null,
                MOD_SETTINGS, null, nightModeOptions);
        card.addView(swStackSegRow(synthetic, R.drawable.ic_moon, accent, "昼夜模式",
                "自动跟随车机 / 首选浅色 / 首选深色"));
        card.addView(swDivider(24));
        card.addView(swInfoRow(R.drawable.ic_display, SW_GRAY, "当前外观", "由上面的昼夜模式决定", swNightText()));
        card.addView(swDivider(84));
        card.addView(swInfoRow(R.drawable.ic_info, SW_BLUE, "主题风格", "日间 / 夜间", "浅色 / 深色"));
        return card;
    }

    /** 昼夜模式选项（昼夜模式卡的分段控件）：读 ThemeManager，写完 recreate 生效 */
    private final Options nightModeOptions = new Options() {
        private final String[] labels = {"自动跟随车机", "首选浅色", "首选深色"};

        @Override public String[] labels() { return labels; }

        @Override public void read(IndexCallback callback) {
            callback.onResult(ThemeManager.getNightMode(appCtx()), null);
        }

        @Override public void select(int index, IndexCallback callback) {
            ThemeManager.saveNight(MainActivity.this, index);
            callback.onResult(index, null);
            mainHandler.post(() -> recreate());
        }
    };

    // ---------------- 内联面板：文件管理（快捷操作页） ----------------

    /** 内嵌小面板（inset box） */
    private LinearLayout swInsetBox() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(swInsetBg());
        box.setPadding(dp(16), dp(14), dp(16), dp(14));
        return box;
    }

    /** 弹性空白：把后面的内容压到卡片底部（折叠状态用） */
    private View swSpacer() {
        View v = new View(this);
        v.setLayoutParams(new LinearLayout.LayoutParams(-1, 0, 1f));
        return v;
    }

    /** 折叠状态提示条（inset 小面板：小标题 + 说明） */
    private LinearLayout swHintBox(String title, String text) {
        LinearLayout box = swInsetBox();
        box.addView(swText(title, 14, swSubDim(), true));
        TextView tv = swText(text, 15, swSub(), false);
        tv.setPadding(0, dp(6), 0, 0);
        tv.setLineSpacing(0f, 1.15f);
        box.addView(tv);
        return box;
    }

    /** 文件管理内联面板：服务状态 / 访问地址 / 访问 PIN / 共享目录 / 最近日志 / 权限开关（不再进二级页） */
    private View buildFileInlinePanel(final int accent) {
        final Context ctx = appCtx();
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(22), dp(14), dp(22), dp(20));
        box.setTag("inlinePanel");

        final TextView tvState = swText("服务状态：读取中…", 16, swSub(), false);
        box.addView(tvState);

        // ---- 2×2 信息格 ----
        LinearLayout grid = new LinearLayout(this);
        grid.setOrientation(LinearLayout.HORIZONTAL);
        grid.setBaselineAligned(false);
        LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(-1, 0, 1f);
        glp.topMargin = dp(12);
        box.addView(grid, glp);

        LinearLayout leftCol = new LinearLayout(this);
        leftCol.setOrientation(LinearLayout.VERTICAL);
        LinearLayout rightCol = new LinearLayout(this);
        rightCol.setOrientation(LinearLayout.VERTICAL);

        // 访问地址
        LinearLayout addrBox = swInsetBox();
        addrBox.addView(swText("访问地址（明文 HTTP · 仅限手机热点或可信局域网使用）", 14, swSub(), false));
        String[] ips = FileShareServer.listCandidateIPs();
        int shown = 0;
        if (ips != null) {
            for (final String ip : ips) {
                if (ip == null || ip.trim().isEmpty()) continue;
                final String url = "http://" + ip.trim() + ":" + FileShareService.PORT;
                LinearLayout addrRow = new LinearLayout(this);
                addrRow.setOrientation(LinearLayout.HORIZONTAL);
                addrRow.setGravity(Gravity.CENTER_VERTICAL);
                LinearLayout.LayoutParams arlp = new LinearLayout.LayoutParams(-1, -2);
                arlp.topMargin = dp(6);
                addrRow.setLayoutParams(arlp);
                TextView tv = swText(url, shown == 0 ? 20 : 17, swNight() ? 0xFF6CB6FF : SW_BLUE, true);
                tv.setSingleLine(true);
                tv.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
                addrRow.addView(tv, new LinearLayout.LayoutParams(0, -2, 1f));
                addrRow.addView(swMiniButton("复制", accent, () -> {
                    ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("Aion 文件管理地址", url));
                    Toast.makeText(MainActivity.this, "已复制：" + url, Toast.LENGTH_SHORT).show();
                }, false));
                addRipple(addrRow);
                addrRow.setOnClickListener(v -> {
                    ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("Aion 文件管理地址", url));
                    Toast.makeText(MainActivity.this, "已复制：" + url, Toast.LENGTH_SHORT).show();
                });
                addrBox.addView(addrRow);
                shown++;
            }
        }
        if (shown == 0) {
            TextView none = swText("未检测到可用网络地址，请连接热点或局域网后重试", 16, swSub(), false);
            none.setPadding(0, dp(6), 0, 0);
            addrBox.addView(none);
        }
        leftCol.addView(addrBox, new LinearLayout.LayoutParams(-1, 0, 1f));

        // 共享目录
        LinearLayout dirBox = swInsetBox();
        LinearLayout.LayoutParams dirlp = new LinearLayout.LayoutParams(-1, 0, 1f);
        dirlp.topMargin = dp(14);
        dirBox.setLayoutParams(dirlp);
        dirBox.addView(swText("共享目录", 14, swSub(), false));
        String root = FileSharePrefs.getRootPath(ctx);
        TextView dirText = swText(root == null ? "" : root, 18, swText(), false);
        dirText.setPadding(0, dp(6), 0, 0);
        dirText.setSingleLine(true);
        dirText.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        dirBox.addView(dirText);
        leftCol.addView(dirBox);

        // 访问 PIN
        LinearLayout pinBox = swInsetBox();
        pinBox.addView(swText("网页登录：账号 aion · 密码（6 位 PIN）", 14, swSub(), false));
        LinearLayout pinRow = new LinearLayout(this);
        pinRow.setOrientation(LinearLayout.HORIZONTAL);
        pinRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams prlp = new LinearLayout.LayoutParams(-1, -2);
        prlp.topMargin = dp(4);
        pinRow.setLayoutParams(prlp);
        final TextView tvPin = swText("------", 30, accent, true);
        tvPin.setLetterSpacing(0.12f);
        pinRow.addView(tvPin, new LinearLayout.LayoutParams(0, -2, 1f));
        final TextView rotatePinButton = swMiniButton("更换 PIN", accent, () -> {
            boolean changed = FileShareService.rotatePin();
            char[] pin = FileShareService.getCurrentPin();
            tvPin.setText(pin != null ? new String(pin) : "不可用");
            Toast.makeText(MainActivity.this, changed ? "PIN 已更换" : "服务尚未启动，无法更换 PIN",
                    Toast.LENGTH_SHORT).show();
        }, true);
        rotatePinButton.setEnabled(false);
        rotatePinButton.setAlpha(0.5f);
        pinRow.addView(rotatePinButton);
        pinBox.addView(pinRow);
        rightCol.addView(pinBox, new LinearLayout.LayoutParams(-1, 0, 1f));

        // 最近访问日志
        LinearLayout logBox = swInsetBox();
        LinearLayout.LayoutParams loglp = new LinearLayout.LayoutParams(-1, 0, 1f);
        loglp.topMargin = dp(14);
        logBox.setLayoutParams(loglp);
        logBox.addView(swText("最近日志", 14, swSub(), false));
        final TextView tvLog = swText(formatFileLog(FileSharePrefs.getLog(ctx)), 15, swSub(), false);
        tvLog.setPadding(0, dp(6), 0, 0);
        tvLog.setMaxLines(3);
        tvLog.setEllipsize(android.text.TextUtils.TruncateAt.END);
        tvLog.setLayoutParams(new LinearLayout.LayoutParams(-1, 0, 1f));
        logBox.addView(tvLog);
        logBox.addView(swMiniButton("清空", accent, () -> {
            FileSharePrefs.clearLog(ctx);
            tvLog.setText("暂无日志");
            Toast.makeText(MainActivity.this, "日志已清空", Toast.LENGTH_SHORT).show();
        }, true));
        rightCol.addView(logBox);

        grid.addView(leftCol, new LinearLayout.LayoutParams(0, -1, 1f));
        LinearLayout.LayoutParams rclp = new LinearLayout.LayoutParams(0, -1, 1f);
        rclp.leftMargin = dp(14);
        grid.addView(rightCol, rclp);

        // ---- 权限开关 ----
        TextView permTitle = swText("权限开关", 14, swSubDim(), true);
        permTitle.setLetterSpacing(0.07f);
        permTitle.setPadding(0, dp(16), 0, dp(12));
        box.addView(permTitle);
        LinearLayout permRow = new LinearLayout(this);
        permRow.setOrientation(LinearLayout.HORIZONTAL);
        permRow.setBaselineAligned(false);
        addFilePermCard(permRow, "浏览目录", "列出共享目录文件", FileSharePrefs.isBrowse(ctx),
                label -> FileSharePrefs.setBrowse(ctx, label), 12);
        addFilePermCard(permRow, "下载文件", "支持断点续传", FileSharePrefs.isDownload(ctx),
                label -> FileSharePrefs.setDownload(ctx, label), 12);
        addFilePermCard(permRow, "上传文件", "写入共享目录", FileSharePrefs.isUpload(ctx),
                label -> FileSharePrefs.setUpload(ctx, label), 12);
        addFilePermCard(permRow, "删除文件", "删除共享目录文件", FileSharePrefs.isDelete(ctx),
                label -> FileSharePrefs.setDelete(ctx, label), 12);
        addFilePermCard(permRow, "重命名", "同目录内改名", FileSharePrefs.isRename(ctx),
                label -> FileSharePrefs.setRename(ctx, label), 0);
        box.addView(permRow);

        // 服务状态 / PIN 异步出来，每 1 秒刷新一次（页面销毁自动停）
        final Runnable tick = new Runnable() {
            @Override public void run() {
                if (!resumed || !box.isAttachedToWindow()) return;
                String state = FileShareService.getRuntimeState();
                boolean desired = FileSharePrefs.isEnabled(ctx);
                boolean listening = desired && "RUNNING".equals(state);
                String label = !desired ? "服务状态：未启用"
                        : listening ? "服务状态：已监听（端口 8088）"
                        : "FAILED".equals(state) ? "服务状态：启动失败，请关闭后重试"
                        : "服务状态：正在启动，尚未确认监听";
                if (!android.text.TextUtils.equals(tvState.getText(), label)) {
                    tvState.setText(label);
                    tvState.setTextColor(listening ? SW_GREEN : swSub());
                }
                char[] pin = listening ? FileShareService.getCurrentPin() : null;
                String pinText = pin != null ? new String(pin) : "不可用";
                if (!android.text.TextUtils.equals(tvPin.getText(), pinText)) tvPin.setText(pinText);
                rotatePinButton.setEnabled(pin != null);
                rotatePinButton.setAlpha(pin != null ? 1f : 0.5f);
                box.postDelayed(this, 1000L);
            }
        };
        box.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View v) {
                shareBox = box;
                shareTick = tick;
                box.removeCallbacks(tick);
                if (resumed) box.post(tick);
            }
            @Override public void onViewDetachedFromWindow(View v) {
                box.removeCallbacks(tick);
                if (shareBox == box) { shareBox = null; shareTick = null; }
            }
        });
        return box;
    }

    /** 文件管理权限卡：标题 + 说明 + 62×36 开关 */
    private void addFilePermCard(LinearLayout parent, String title, String desc, boolean checked,
                                 final java.util.function.Consumer<Boolean> onChange, int rightMarginDp) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(swInsetBg());
        card.setPadding(dp(14), dp(14), dp(14), dp(14));
        card.addView(swText(title, 18, swText(), true));
        TextView d = swText(desc, 13, swSub(), false);
        d.setSingleLine(true);
        d.setEllipsize(android.text.TextUtils.TruncateAt.END);
        card.addView(d);
        final SwSwitch sw = new SwSwitch(this, dp(1));
        sw.setChecked(checked);
        sw.setOnChange(isChecked -> {
            onChange.accept(isChecked);
            Toast.makeText(this, title + (isChecked ? "：已开启" : "：已关闭"), Toast.LENGTH_SHORT).show();
        });
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(dp(62), dp(36));
        slp.topMargin = dp(12);
        card.addView(sw, slp);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1f);
        lp.rightMargin = dp(rightMarginDp);
        parent.addView(card, lp);
    }

    /** 文件管理日志只显示最近 5 条 */
    private static String formatFileLog(org.json.JSONArray arr) {
        if (arr == null || arr.length() == 0) return "暂无日志";
        int start = Math.max(0, arr.length() - 5);
        StringBuilder sb = new StringBuilder();
        for (int i = start; i < arr.length(); i++) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(arr.optString(i));
        }
        return sb.toString();
    }

    // ---------------- 内联面板：车机壁纸（媒体与壁纸页） ----------------

    /** 车机壁纸内联面板：预览 / 图源 / 裁剪 / 应用（不再进二级页） */
    private View buildWallpaperInline(final int accent) {
        final Context ctx = appCtx();
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(22), dp(18), dp(22), dp(20));
        box.setTag("inlinePanel");

        boolean ours = WallpaperController.isOurWallpaper(ctx);
        if (!ours) {
            WallpaperController.applyCurrent(ctx); // 已开启但系统未绑定 → 自动重新接管一次
            ours = WallpaperController.isOurWallpaper(ctx);
        }

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setBaselineAligned(false);
        top.setLayoutParams(new LinearLayout.LayoutParams(-1, -2));

        // 左：预览（与引擎同一套 cover×zoom + 焦点公式），300×230 圆角 18
        final ImageView preview = new ImageView(this);
        preview.setScaleType(ImageView.ScaleType.MATRIX);
        GradientDrawable pbg = new GradientDrawable();
        pbg.setCornerRadius(dp(18));
        pbg.setColor(swNight() ? 0x22FFFFFF : 0x11000000);
        preview.setBackground(pbg);
        preview.setClipToOutline(true);
        preview.setContentDescription("壁纸预览");
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(dp(300), dp(230));
        plp.gravity = Gravity.TOP;
        top.addView(preview, plp);

        final float[] fx = {WallpaperPrefs.getFocusX(ctx)};
        final float[] fy = {WallpaperPrefs.getFocusY(ctx)};
        final float[] zoom = {WallpaperPrefs.getZoom(ctx)};
        final Bitmap[] bmp = {null};
        String dayPath = WallpaperPrefs.getDayPath(ctx);
        if (dayPath != null && dayPath.length() > 0 && !WallpaperPrefs.isDayVideo(ctx)) {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(dayPath, o);
            int sample = 1;
            int maxDim = Math.max(o.outWidth, o.outHeight);
            while (maxDim / sample > 1024) sample *= 2;
            o.inJustDecodeBounds = false;
            o.inSampleSize = sample;
            try {
                bmp[0] = BitmapFactory.decodeFile(dayPath, o);
            } catch (Throwable ignored) { }
        }
        final Runnable applyPreview = new Runnable() {
            @Override public void run() {
                Bitmap b = bmp[0];
                if (b == null || preview.getWidth() <= 0 || preview.getHeight() <= 0) return;
                int vw = preview.getWidth(), vh = preview.getHeight();
                int iw = b.getWidth(), ih = b.getHeight();
                float cover = Math.max((float) vw / iw, (float) vh / ih);
                float s = cover * zoom[0];
                Matrix m = new Matrix();
                m.setScale(s, s);
                m.postTranslate(vw / 2f - iw * fx[0] * s, vh / 2f - ih * fy[0] * s);
                preview.setImageBitmap(b);
                preview.setImageMatrix(m);
            }
        };
        preview.addOnLayoutChangeListener((v, l, t, r, bt, ol, ot, or, ob) -> applyPreview.run());
        if (bmp[0] != null) applyPreview.run();

        // 右：状态 / 图源 / 按钮
        LinearLayout right = new LinearLayout(this);
        right.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(0, -2, 1f);
        rlp.leftMargin = dp(20);
        right.setLayoutParams(rlp);
        top.addView(right);

        TextView status = swText("当前：" + (ours ? "已生效" : "已开启，等待系统应用壁纸"),
                16, ours ? SW_GREEN : swSub(), false);
        right.addView(status);
        TextView hint = swText("只在桌面「车模模式」显示，地图模式下会被高德覆盖。", 15, swSub(), false);
        hint.setPadding(0, dp(4), 0, 0);
        right.addView(hint);
        String np = WallpaperPrefs.getNightPath(ctx);
        if (dayPath != null && !dayPath.isEmpty() && WallpaperPrefs.isDayVideo(ctx)) {
            TextView v = swText("当前是视频壁纸（裁剪只对图片生效）", 15, swSub(), false);
            v.setPadding(0, dp(4), 0, 0);
            right.addView(v);
        } else if (dayPath == null || dayPath.isEmpty()) {
            TextView v = swText(np == null || np.isEmpty() ? "还没选壁纸：点下面『更换图片』选取（内置壁纸或本地图片）"
                    : "日间未选择，夜间已选：" + new File(np).getName(), 15, swSub(), false);
            v.setPadding(0, dp(4), 0, 0);
            right.addView(v);
        }

        TextView srcTitle = swText("图源", 19, swText(), true);
        srcTitle.setPadding(0, dp(12), 0, dp(10));
        right.addView(srcTitle);
        LinearLayout thumbs = new LinearLayout(this);
        thumbs.setOrientation(LinearLayout.HORIZONTAL);
        thumbs.addView(buildWallpaperThumb(true, accent, 0));
        thumbs.addView(buildWallpaperThumb(false, accent, 12));
        right.addView(thumbs);

        LinearLayout btns = new LinearLayout(this);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        btns.setPadding(0, dp(14), 0, 0);
        btns.addView(swMiniButton("更换图片", accent, () -> pickWallpaper(true), false));
        btns.addView(swMiniButton("手机传图", accent, () -> WallpaperUploadDialog.show(MainActivity.this, () -> pickWallpaper(true)), false));
        LinearLayout.LayoutParams blp2 = new LinearLayout.LayoutParams(-2, -2);
        blp2.leftMargin = dp(10);
        btns.addView(swMiniButton("退出接管并恢复", accent, () -> {
            boolean ok = WallpaperController.restoreOriginal(appCtx());
            Toast.makeText(MainActivity.this, ok ? "已关闭自动接管，已提交壁纸恢复请求" : "恢复失败，请检查系统壁纸设置", Toast.LENGTH_SHORT).show();
            rebuildKeepScroll();
        }, true), blp2);
        LinearLayout.LayoutParams blp3 = new LinearLayout.LayoutParams(-2, -2);
        blp3.leftMargin = dp(10);
        btns.addView(swMiniButton("应用", accent, () -> {
            WallpaperController.applyCurrent(appCtx());
            Toast.makeText(MainActivity.this, "已应用壁纸（桌面车模模式可见）", Toast.LENGTH_SHORT).show();
        }, true), blp3);
        right.addView(btns);

        box.addView(top, new LinearLayout.LayoutParams(-1, -2));
        box.addView(swSpacer());

        // 裁剪：3 个滑条并排
        View div = new View(this);
        div.setBackgroundColor(swLine());
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(-1, Math.max(1, dp(1)));
        dlp.topMargin = dp(16);
        box.addView(div, dlp);
        TextView cropTitle = swText("裁剪（焦点 / 缩放，松手生效）", 14, swSubDim(), true);
        cropTitle.setLetterSpacing(0.07f);
        cropTitle.setPadding(0, dp(16), 0, dp(12));
        box.addView(cropTitle);
        LinearLayout cropRow = new LinearLayout(this);
        cropRow.setOrientation(LinearLayout.HORIZONTAL);
        cropRow.setBaselineAligned(false);
        cropRow.addView(buildCropCell("水平位置", 0, 100, Math.round(fx[0] * 100), accent,
                v -> { fx[0] = WallpaperPrefs.clampFocus(v / 100f); applyPreview.run(); },
                () -> WallpaperPrefs.setCrop(ctx, fx[0], fy[0], zoom[0])), cropCellLp(dp(22)));
        cropRow.addView(buildCropCell("垂直位置", 0, 100, Math.round(fy[0] * 100), accent,
                v -> { fy[0] = WallpaperPrefs.clampFocus(v / 100f); applyPreview.run(); },
                () -> WallpaperPrefs.setCrop(ctx, fx[0], fy[0], zoom[0])), cropCellLp(dp(22)));
        cropRow.addView(buildCropCell("缩放", 5, 600, Math.round(zoom[0] * 100), accent,
                v -> { zoom[0] = WallpaperPrefs.clampZoom(v / 100f); applyPreview.run(); },
                () -> WallpaperPrefs.setCrop(ctx, fx[0], fy[0], zoom[0])), cropCellLp(0));
        box.addView(cropRow);
        return box;
    }

    private LinearLayout.LayoutParams cropCellLp(int rightMargin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1f);
        lp.rightMargin = rightMargin;
        return lp;
    }

    /** 裁剪滑条单元：标签 + 滑条 */
    private LinearLayout buildCropCell(String label, final int min, final int max, int progress, int accent,
                                       final java.util.function.IntConsumer onProgress, final Runnable onDone) {
        LinearLayout cell = new LinearLayout(this);
        cell.setOrientation(LinearLayout.VERTICAL);
        TextView tv = swText(label, 15, swSub(), false);
        tv.setPadding(0, 0, 0, dp(10));
        cell.addView(tv);
        final SwSlider slider = new SwSlider(this, dp(1), accent, swNight() ? 0x24FFFFFF : 0x1F000000);
        slider.setMax(max - min);
        slider.setProgress(Math.max(0, Math.min(max - min, progress - min)));
        slider.setLayoutParams(new LinearLayout.LayoutParams(-1, dp(28)));
        slider.setContentDescription(label + "滑条");
        slider.setListener(new SwSlider.Listener() {
            @Override public void onProgress(int p, boolean fromUser) {
                if (fromUser) onProgress.accept(min + p);
            }

            @Override public void onStop(int p) {
                onDone.run();
            }
        });
        cell.addView(slider);
        return cell;
    }

    /** 壁纸图源缩略图：有图时显示真实缩略图，选中态用强调色描边 */
    private FrameLayout buildWallpaperThumb(final boolean day, int accent, int leftMarginDp) {
        final Context ctx = appCtx();
        String path = day ? WallpaperPrefs.getDayPath(ctx) : WallpaperPrefs.getNightPath(ctx);
        boolean has = path != null && !path.isEmpty();
        FrameLayout thumb = new FrameLayout(this);
        GradientDrawable bg = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                day ? new int[]{0xFF7FB6FF, 0xFF2C5A9E, 0xFF1A2F55} : new int[]{0xFF1B2A4A, 0xFF0E1730, 0xFF16263C});
        bg.setCornerRadius(dp(13));
        bg.setStroke(Math.max(1, dp(has ? 2 : 1)), has ? accent : 0x33FFFFFF);
        thumb.setBackground(bg);
        thumb.setClipToOutline(true);
        if (has) {
            Bitmap b = swDecodeThumb(path);
            if (b != null) {
                ImageView iv = new ImageView(this);
                iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
                iv.setImageBitmap(b);
                thumb.addView(iv, new FrameLayout.LayoutParams(-1, -1));
            }
        }
        TextView label = swText(day ? "日间" : "夜间", 13, 0xFFFFFFFF, true);
        FrameLayout.LayoutParams llp = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.START);
        llp.leftMargin = dp(9);
        llp.bottomMargin = dp(7);
        thumb.addView(label, llp);
        addRipple(thumb);
        thumb.setContentDescription((day ? "日间" : "夜间") + "壁纸图源");
        thumb.setOnClickListener(v -> pickWallpaper(day));
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(dp(132), dp(82));
        tlp.leftMargin = dp(leftMarginDp);
        thumb.setLayoutParams(tlp);
        return thumb;
    }

    private Bitmap swDecodeThumb(String path) {
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(path, o);
            int sample = 1;
            int maxDim = Math.max(o.outWidth, o.outHeight);
            while (maxDim / sample > 320) sample *= 2;
            o.inJustDecodeBounds = false;
            o.inSampleSize = sample;
            return BitmapFactory.decodeFile(path, o);
        } catch (Throwable t) {
            return null;
        }
    }

    private void pickWallpaper(final boolean day) {
        final Context ctx = appCtx();
        String path = day ? WallpaperPrefs.getDayPath(ctx) : WallpaperPrefs.getNightPath(ctx);
        WallpaperPickerDialog.show(this, day, path1 -> {
            if (path1 == null) return;
            boolean vid = path1.toLowerCase(java.util.Locale.US).endsWith(".mp4");
            WallpaperPrefs.setSource(appCtx(), day, path1, vid);
            WallpaperController.applyCurrent(appCtx());
            Toast.makeText(this, "已选择" + (day ? "日间" : "夜间") + "壁纸：" + new File(path1).getName(),
                    Toast.LENGTH_SHORT).show();
            rebuildKeepScroll();
        });
    }

    /** 屏幕旋转方向：自动 / 0° / 90° / 180° / 270°（与显示调优页同一组系统设置） */
    private final Options rotateOptions = new Options() {
        private final String[] labels = {"自动", "0°", "90°", "180°", "270°"};

        @Override public String[] labels() { return labels; }

        @Override public void read(final IndexCallback callback) {
            toggleExecutor.execute(() -> {
                int idx;
                try {
                    Context ctx = appCtx();
                    Boolean auto = SystemTools.isAutoRotateEnabled(ctx);
                    if (auto == null) {
                        idx = -1;
                    } else if (auto) {
                        idx = 0;
                    } else {
                        // user_rotation 0/1/2/3 → 选项 1..4（0° / 90° / 180° / 270°）
                        int rot = SystemTools.readUserRotationForDisplay(ctx);
                        idx = rot < 0 ? -1 : rot + 1;
                    }
                } catch (Throwable t) {
                    idx = -1;
                }
                final int result = idx;
                mainHandler.post(() -> callback.onResult(result, null));
            });
        }

        @Override public void select(final int index, final IndexCallback callback) {
            com.aion.assistant.display.DisplayController.ResultCallback done = success -> read((actual, ignored) ->
                    callback.onResult(actual, success ? null : DisplayController.settingsFailureMessage(appCtx(), "旋转方向设置未生效（权限不足？）")));
            Context ctx = appCtx();
            if (index == 0) {
                // 自动：开启自动旋转
                com.aion.assistant.display.DisplayController.setAutoRotateEnabled(ctx, true, done);
            } else {
                // 0° / 90° / 180° / 270°：关闭自动旋转并锁定方向（setUserRotationLocked 内部同时写两个值）
                com.aion.assistant.display.DisplayController.setUserRotationLocked(ctx, index - 1, done);
            }
        }
    };

    /** 熄屏时间：档位与显示调优页一致（DisplayController.SCREEN_OFF_OPTIONS） */
    private final Options screenOffOptions = new Options() {
        private final String[] labels = {"30 秒", "1 分钟", "2 分钟", "5 分钟", "10 分钟", "永不"};

        @Override public String[] labels() { return labels; }

        @Override public void read(final IndexCallback callback) {
            toggleExecutor.execute(() -> {
                int idx;
                try {
                    int timeout = com.aion.assistant.display.DisplayController.readScreenOffTimeout(appCtx());
                    idx = com.aion.assistant.display.DisplayController.findScreenOffOptionIndex(timeout);
                } catch (Throwable t) {
                    idx = -1;
                }
                final int result = idx;
                mainHandler.post(() -> callback.onResult(result, null));
            });
        }

        @Override public void select(final int index, final IndexCallback callback) {
            if (index < 0 || index >= com.aion.assistant.display.DisplayController.SCREEN_OFF_OPTIONS.length) {
                callback.onResult(-1, "不支持的熄屏时间档位");
                return;
            }
            int millis = com.aion.assistant.display.DisplayController.SCREEN_OFF_OPTIONS[index];
            com.aion.assistant.display.DisplayController.setScreenOffTimeout(appCtx(), millis,
                    success -> read((actual, ignored) -> callback.onResult(actual,
                            success ? null : DisplayController.settingsFailureMessage(appCtx(), "熄屏时间设置未生效（权限不足？）"))));
        }
    };
    /** 遍历视图树，触发所有胶囊 / 选项按真实状态刷新（每次回到首页、切换模块时调用）。 */
    private void refreshAllPills(View root) {
        if (root == null) return;
        Object tag = root.getTag();
        if (tag instanceof Runnable) {
            ((Runnable) tag).run();
            return; // 控件内部没有子控件需要刷新
        }
        if (root instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) root;
            for (int i = 0; i < g.getChildCount(); i++) refreshAllPills(g.getChildAt(i));
        }
    }

    /** 全局沉浸开关（沉浸模式行的子选项）：开启前二次确认，与 DisplayActivity 一致 */
    private final Toggle globalImmersiveToggle = new Toggle() {
        @Override public String busyText() { return "处理中"; }

        private ToggleState readNow() {
            try {
                return com.aion.assistant.display.DisplayController.isGlobalImmersiveEnabled(appCtx())
                        ? ToggleState.ON : ToggleState.OFF;
            } catch (Throwable t) {
                return ToggleState.UNKNOWN;
            }
        }

        @Override public void read(final Callback callback) {
            toggleExecutor.execute(() -> {
                final ToggleState st = readNow();
                mainHandler.post(() -> callback.onResult(st, null));
            });
        }

        @Override public void set(final boolean on, final Callback callback) {
            if (on) {
                // 与 DisplayActivity.onGlobalImmersiveToggleClicked 相同的二次确认文案
                immersiveBuilder()
                        .setTitle("开启全局沉浸？")
                        .setMessage("所有 App 都将隐藏状态栏和导航栏（本助手除外）。\n\n"
                                + "⚠️ 风险：车机底栏（主页/空调）可能一并被隐藏，上滑未必呼得出。\n"
                                + "回不来时：长按悬浮球选「关闭全局沉浸」，或回本页点「全部关闭并恢复」。")
                        .setNegativeButton("取消", (d, w) -> callback.onResult(readNow(), null))
                        .setPositiveButton("开启", (d, w) ->
                                com.aion.assistant.display.DisplayController.enableGlobalImmersive(appCtx(), success -> {
                                    if (isFinishing() || isDestroyed()) return;
                                    callback.onResult(readNow(), success ? null : DisplayController.settingsFailureMessage(appCtx(), "全局沉浸写入失败（权限不足？）"));
                                }))
                        .show();
                return;
            }
            com.aion.assistant.display.DisplayController.disableGlobalImmersive(appCtx(), success -> {
                if (isFinishing() || isDestroyed()) return;
                callback.onResult(readNow(), success ? null : DisplayController.settingsFailureMessage(appCtx(), "关闭全局沉浸失败（权限不足？）"));
            });
        }
    };

    /**
     * 在行下方追加“展开行”：不用进二级页就能操作。
     *  - 沉浸模式胶囊开启 → 正下方展开子选项（恢复系统栏 / 全局沉浸开关）
     * 添加一个分类卡片（标题 + 图标行）。weight>0 时为并排卡片（主题 A），否则整行（主题 B）。
     * 按行 LinearLayout 拼（修 B-003：GridView 套 ScrollView 真车裁切）。
     */
    private void addSection(LinearLayout container, String title, List<Feature> features, int columns, float weight) {
        addSection(container, title, features, columns, weight, 0f);
    }

    private void addSection(LinearLayout container, String title, List<Feature> features,
                            int columns, float weight, float vWeight) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(cardBg());
        card.setPadding(dp(24), dp(18), dp(24), dp(16));
        if (weight > 0 && vWeight == 0) card.setMinimumHeight(dp(400));
        card.setElevation(dp(2));
        LinearLayout.LayoutParams clp;
        if (vWeight > 0) {
            clp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, vWeight);
            clp.bottomMargin = dp(12);
        } else if (weight > 0) {
            clp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, weight);
            clp.rightMargin = dp(12);
        } else {
            clp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
            clp.bottomMargin = dp(8);
        }
        card.setLayoutParams(clp);

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        View bar = new View(this);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(dp(4), dp(22));
        blp.rightMargin = dp(12);
        bar.setLayoutParams(blp);
        GradientDrawable barBg = new GradientDrawable();
        barBg.setColor(palette.accent);
        barBg.setCornerRadius(dp(999));
        bar.setBackground(barBg);
        head.addView(bar);
        TextView tv = new TextView(this);
        tv.setText(title);
        tv.setTextSize(20f);
        tv.setTextColor(palette.text);
        tv.setTypeface(null, Typeface.BOLD);
        tv.setLetterSpacing(0.04f);
        head.addView(tv);
        card.addView(head);

        for (int start = 0; start < features.size(); start += columns) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams rlp = weight > 0
                    ? new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
                    : new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT);
            rlp.topMargin = (start == 0) ? dp(10) : dp(6);
            row.setLayoutParams(rlp);

            for (int col = 0; col < columns; col++) {
                final int idx = start + col;
                if (idx < features.size()) {
                    final Feature f = features.get(idx);
                    View cell = buildCell(f);
                    cell.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
                    cell.setOnClickListener(v -> f.action.run());
                    row.addView(cell);
                } else {
                    View spacer = new View(this);
                    spacer.setLayoutParams(new LinearLayout.LayoutParams(0, 1, 1f));
                    row.addView(spacer);
                }
            }
            card.addView(row);
        }

        container.addView(card);
    }

    /** 玻璃染色图标块：低饱和底 + 细描边 + 统一白色线条矢量图标（UI 第二轮）。 */
    private View buildIcon(Feature f, int sizeDp, float textSp) {
        FrameLayout tile = new FrameLayout(this);
        int size = dp(sizeDp);
        LinearLayout.LayoutParams ip = new LinearLayout.LayoutParams(size, size);
        ip.gravity = Gravity.CENTER_HORIZONTAL;
        tile.setLayoutParams(ip);
        int base = ThemeManager.iconColor(this, f.colorRes);
        boolean night = ThemeManager.isNight(this);
        int tileBg = night
                ? androidx.core.graphics.ColorUtils.blendARGB(base, palette.card, 0.80f)
                : androidx.core.graphics.ColorUtils.blendARGB(base, 0xFFFFFFFF, 0.84f);
        int tileBg2 = night
                ? androidx.core.graphics.ColorUtils.blendARGB(base, palette.card, 0.88f)
                : androidx.core.graphics.ColorUtils.blendARGB(base, 0xFFFFFFFF, 0.92f);
        GradientDrawable gd = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR, new int[]{tileBg, tileBg2});
        gd.setCornerRadius(dp(24));
        gd.setStroke(Math.max(1, dp(1)), (base & 0x00FFFFFF) | (night ? 0x59000000 : 0x40000000));
        tile.setBackground(gd);
        ImageView iv = new ImageView(this);
        int glyph = Math.round(size * 0.52f);
        FrameLayout.LayoutParams glp = new FrameLayout.LayoutParams(glyph, glyph);
        glp.gravity = Gravity.CENTER;
        iv.setLayoutParams(glp);
        iv.setImageResource(f.iconRes);
        int glyphColor = night
                ? androidx.core.graphics.ColorUtils.blendARGB(base, 0xFFFFFFFF, 0.62f)
                : androidx.core.graphics.ColorUtils.blendARGB(base, 0xFF1C2733, 0.18f);
        iv.setColorFilter(glyphColor);
        tile.addView(iv);
        return tile;
    }

    /** 单个功能格子：彩色圆角图标块 + 下方标题。 */
    private View buildCell(Feature f) {
        LinearLayout cell = new LinearLayout(this);
        cell.setOrientation(LinearLayout.VERTICAL);
        cell.setGravity(Gravity.CENTER);
        cell.setPadding(dp(4), dp(8), dp(4), dp(8));
        cell.setMinimumHeight(dp(128));
        addRipple(cell);
        cell.addView(buildIcon(f, 92, 38f));

        TextView label = new TextView(this);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(8);
        lp.gravity = Gravity.CENTER_HORIZONTAL;
        label.setLayoutParams(lp);
        label.setTextColor(palette.text);
        label.setTextSize(16.5f);
        label.setTypeface(null, Typeface.BOLD);
        label.setGravity(Gravity.CENTER);
        label.setText(f.title);
        cell.addView(label);
        return cell;
    }

    /** 昼夜模式：自动跟随车机 / 首选浅色 / 首选深色（只保留 Gnoix 风格这一版主题）。 */
    private void showNightDialog() {
        final String[] modes = {"自动跟随车机", "首选浅色", "首选深色"};
        final int[] picked = {ThemeManager.getNightMode(this)};
        immersiveBuilder()
                .setTitle("昼夜模式")
                .setSingleChoiceItems(modes, picked[0], (d, which) -> picked[0] = which)
                .setPositiveButton("应用", (d, which) -> {
                    ThemeManager.saveNight(this, picked[0]);
                    recreate();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void openTools() {
        startActivity(new Intent(this, ToolsActivity.class));
    }

    private void openMedia() {
        startActivity(new Intent(this, MediaActivity.class));
    }

    private void openDisplay() {
        startActivity(new Intent(this, DisplayActivity.class));
    }

    private void openDrl() {
        startActivity(new Intent(this, DrlActivity.class));
    }

    private void openWallpaper() {
        startActivity(new Intent(this, WallpaperActivity.class));
    }

    private void openFileManager() {
        startActivity(new Intent(this, FileManagerActivity.class));
    }

    private void openTaskMgr() {
        startActivity(new Intent(this, TaskMgrActivity.class));
    }

    private void openPermissions() {
        startActivity(new Intent(this, PermissionsActivity.class));
    }

    private void openAutoStart() {
        startActivity(new Intent(this, AutoStartActivity.class));
    }


    private void openApps() {
        startActivity(new Intent(this, AppsActivity.class));
    }

    private void openBootTask() {
        startActivity(new Intent(this, BootTaskActivity.class));
    }

    private void openShell() {
        startActivity(new Intent(this, ShellActivity.class));
    }

    private void openStore() {
        startActivity(new Intent(this, StoreActivity.class));
    }

    /** 读回真实 ADB 状态并刷新顶部/底部摘要。 */
    private void refreshAdbStatus() {
        int enabled = AdbController.readAdbEnabled(this);
        String port = AdbController.readTcpPort(this);
        String portText = port == null || port.isEmpty() ? "未设置" : port;
        if (tvHeaderStatus != null) {
            // 右上角 ADB 状态胶囊（玻璃侧栏样式）：绿点 = 已开启，灰点 = 已关闭
            tvHeaderStatus.setText(enabled == 1 ? "ADB 已开启" : "ADB 已关闭");
            tvHeaderStatus.setContentDescription("ADB 调试：" + (enabled == 1 ? "已开启" : "已关闭")
                    + "，TCP 端口 " + portText);
        }
        if (adbPillDot != null && adbPillDot.getBackground() instanceof GradientDrawable) {
            ((GradientDrawable) adbPillDot.getBackground()).setColor(enabled == 1 ? gxGreen()
                    : (swNight() ? 0x59EBEBF5 : 0x598E8E93));
        }
        TextView heroTitle = findViewById(R.id.tv_hero_adb);
        if (heroTitle != null) {
            heroTitle.setText(enabled == 1 ? "ADB 已开启" : "ADB 已关闭");
        }
        TextView heroSub = findViewById(R.id.tv_hero_sub);
        if (heroSub != null) {
            heroSub.setText("TCP " + portText + (enabled == 1
                    ? (port == null || port.isEmpty() ? " · 网络连接未配置" : " · 网络可达性待验证")
                    : " · 点这里开启"));
        }
    }

    private boolean resumed;
    private Runnable mediaPreviewRefresh;
    private int mediaPreviewGeneration;
    private View shareBox;
    private Runnable shareTick;
    /** 日行灯 3 秒轻量轮询：仅页面可见且服务未忙时读真实状态，不触发额外 bind。 */
    private final java.util.List<View> drlPollViews = new java.util.ArrayList<>();
    private final Runnable drlPollTick = new Runnable() {
        @Override public void run() {
            if (resumed && com.aion.assistant.drl.DrlController.isConnected()
                    && !com.aion.assistant.drl.DrlController.isBusy()) {
                for (View v : drlPollViews) {
                    if (resumed && v.isAttachedToWindow()) {
                        Object tag = v.getTag();
                        if (tag instanceof Runnable) ((Runnable) tag).run();
                    }
                }
            }
            for (View v : drlPollViews) {
                if (v.isAttachedToWindow()) {
                    v.removeCallbacks(drlPollTick);
                    v.postDelayed(drlPollTick, 3000L);
                    break;
                }
            }
        }
    };

    private void registerDrlPoll(View v) {
        if (v == null) return;
        drlPollViews.add(v);
        v.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View view) {
                if (resumed) {
                    view.removeCallbacks(drlPollTick);
                    view.postDelayed(drlPollTick, 3000L);
                }
            }
            @Override public void onViewDetachedFromWindow(View view) {
                view.removeCallbacks(drlPollTick);
            }
        });
    }

    @Override protected void onPause() {
        resumed = false;
        mediaPreviewGeneration++;
        if (shareBox != null && shareTick != null) shareBox.removeCallbacks(shareTick);
        for (View v : drlPollViews) v.removeCallbacks(drlPollTick);
        super.onPause();
    }

    /** 每次回到首页时刷新全部胶囊开关和底部状态（沿用 refreshAdbStatus 的时机）。 */
    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        if (mediaPreviewRefresh != null) mediaPreviewRefresh.run();
        if (shareBox != null && shareTick != null) {
            shareBox.removeCallbacks(shareTick);
            shareBox.post(shareTick);
        }
        for (View v : drlPollViews) {
            if (v.isAttachedToWindow()) {
                v.removeCallbacks(drlPollTick);
                v.postDelayed(drlPollTick, 3000L);
                break;
            }
        }
        if (palette == null) return;
        refreshAdbStatus();
        // 胶囊状态以真实读回为准：从子页面返回后异步刷新，不重建列表、不丢滚动位置
        LinearLayout sections = findViewById(R.id.ll_sections);
        if (sections != null) refreshAllPills(sections);
    }

    /** ADB 对话框：显示真实状态并提供打开/关闭按钮；写后读回，明确提示成功/失败（B-001）。 */
    private void showAdbDialog() {
        final int enabled = AdbController.readAdbEnabled(this);
        String port = AdbController.readTcpPort(this);
        String portText = port == null || port.isEmpty() ? "未设置" : port;
        String message = (enabled == 1 ? "ADB 已开启" : "ADB 已关闭")
                + "\nTCP 端口：" + portText;

        AlertDialog adbDialog = immersiveBuilder()
                .setTitle("ADB 开关")
                .setMessage(message)
                .setNeutralButton("刷新状态", null)
                .setPositiveButton(enabled == 1 ? "关闭 ADB" : "打开 ADB", (dialog, which) -> {
                    final boolean wantEnable = (AdbController.readAdbEnabled(this) != 1);
                    if (wantEnable) {
                        AdbController.enableAdb(this);
                    } else {
                        AdbController.disableAdb(this);
                    }
                    final int now = AdbController.readAdbEnabled(this);
                    if (now == (wantEnable ? 1 : 0)) {
                        Toast.makeText(this,
                                wantEnable ? "✅ ADB 已开启" : "✅ ADB 已关闭",
                                Toast.LENGTH_SHORT).show();
                    } else {
                        Toast.makeText(this,
                                (now == 1 ? "未能关闭 ADB" : "未能开启 ADB"),
                                Toast.LENGTH_LONG).show();
                    }
                    refreshAdbStatus();
                })
                .setNegativeButton("取消", null)
                .create();
        adbDialog.setOnShowListener(ignored -> adbDialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> {
            int current = AdbController.readAdbEnabled(this);
            String currentPort = AdbController.readTcpPort(this);
            adbDialog.setMessage((current == 1 ? "ADB 已开启" : "ADB 已关闭")
                    + "\nTCP 端口：" + (currentPort == null || currentPort.isEmpty() ? "未设置" : currentPort));
            adbDialog.getButton(AlertDialog.BUTTON_POSITIVE).setText(current == 1 ? "关闭 ADB" : "打开 ADB");
            refreshAdbStatus();
        }));
        adbDialog.show();
    }

    /** 开源与致谢（设置页入口）：开源组件与项目仓库信息（不再误开系统信息弹窗）。 */
    private void showThanksDialog() {
        appCompatImmersiveBuilder()
                .setTitle("开源与致谢")
                .setMessage("Aion Assistant 车机控制中心 · 版本 v" + com.aion.assistant.BuildConfig.VERSION_NAME
                        + "（" + com.aion.assistant.BuildConfig.VERSION_CODE + "）\n\n"
                        + "开源组件：\n"
                        + "· AndroidX AppCompat / Material Components（Apache-2.0）\n"
                        + "· Android 开源项目 AOSP（Apache-2.0）\n\n"
                        + "项目仓库：github.com/zhzhming/AionAssistant")
                .setPositiveButton("好", null)
                .show();
    }

    /** 系统信息：只读，使用 Build 类。 */
    private void showSystemInfoDialog() {
        String abi = (Build.SUPPORTED_ABIS != null && Build.SUPPORTED_ABIS.length > 0)
                ? Build.SUPPORTED_ABIS[0] : "未知";
        String info = "设备：" + Build.DEVICE
                + "\n型号：" + Build.MODEL
                + "\n品牌：" + Build.BRAND
                + "\nAndroid 版本：" + Build.VERSION.RELEASE
                + "\nSDK 等级：" + Build.VERSION.SDK_INT
                + "\nCPU 架构：" + abi;
        immersiveBuilder()
                .setTitle("系统信息")
                .setMessage(info)
                .setPositiveButton("知道了", null)
                .show();
    }

    /** 悬浮返回键：屏幕边缘悬浮按钮开关（默认关闭）。 */
    private void showBackKeyDialog() {
        boolean on = BackKeyPrefs.isEnabled(this);
        String message = "屏幕边缘显示一个悬浮返回按钮，点一下返回上一级（可拖动）。\n\n当前："
                + (on ? "已开启" : "已关闭");
        immersiveBuilder()
                .setTitle("悬浮返回键")
                .setMessage(message)
                .setPositiveButton(on ? "关闭" : "开启", (dialog, which) -> {
                    backKeyToggle.set(!on, (state, error) -> {
                        if (error != null && !isFinishing() && !isDestroyed()) {
                            Toast.makeText(this, error, Toast.LENGTH_SHORT).show();
                        }
                    });
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // ================= 内联设置面板（文件管理 / 车机壁纸）：胶囊打开就在行下方展开 =================

    /** 内联面板里的小标题 */
    private void rebuildKeepScroll() {
        final int keepY = rowsScrollView == null ? 0 : rowsScrollView.getScrollY();
        buildSections();
        if (rowsScrollView != null) {
            final android.widget.ScrollView sv = rowsScrollView;
            sv.post(() -> sv.scrollTo(0, keepY));
        }
    }

    /** 按压水波纹反馈（车载触控确认感）。 */
    private void addRipple(View v) {
        android.util.TypedValue tv = new android.util.TypedValue();
        if (getTheme().resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, tv, true)) {
            v.setForeground(androidx.core.content.ContextCompat.getDrawable(this, tv.resourceId));
        }
        v.setClickable(true);
    }

    /** dp → px，同时乘全局 uiScale（屏幕自适应比例，见 initUiScale）。 */
    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density * uiScale);
    }
}

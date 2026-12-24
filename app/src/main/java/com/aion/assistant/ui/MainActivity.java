package com.aion.assistant.ui;

import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import com.aion.assistant.R;
import com.aion.assistant.backkey.BackKeyPrefs;
import com.aion.assistant.backkey.BackKeyService;
import com.aion.assistant.fileshare.FileShareService;
import com.aion.assistant.core.AdbController;
import com.aion.assistant.daynight.DayNightController;
import com.aion.assistant.daynight.LampObserverService;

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
        setContentView(ThemeManager.getStyle(this) == ThemeManager.STYLE_SIDEBAR
                ? R.layout.activity_main_glass : R.layout.activity_main);
        if (savedInstanceState != null) sidebarFilter = Math.max(0, Math.min(6,
                savedInstanceState.getInt("sidebar_filter", 0)));

        // 全屏沉浸（占满屏）
        applyImmersiveFullscreen();

        tvHeaderStatus = findViewById(R.id.tv_header_status);

        // 底部导航栏：返回键 / Home 键（像正常 App 的导航栏）
        View btnNavBack = findViewById(R.id.btn_nav_back);
        if (btnNavBack != null) {
            btnNavBack.setOnClickListener(v -> onBackPressed());
        }
        View btnNavHome = findViewById(R.id.btn_nav_home);
        if (btnNavHome != null) {
            btnNavHome.setOnClickListener(v -> goHome());
        }

        // B-004：首次安装后第一次打开 App → 自动打开 ADB +「已打开 ADB」Toast（约 2 秒）
        autoEnableAdbOnFirstRun();

        // 昼夜自动跟随：后台隐藏服务，无 UI 入口；App 启动时自动拉起（默认开启）
        if (DayNightController.isAutoFollowEnabled(this)) {
            LampObserverService.start(this);
        }

        // 悬浮返回键：按上次开关状态恢复（默认关闭，首次需在「返回键」里手动开）
        BackKeyService.startIfEnabled(this);

        // 文件管理：按上次开关状态恢复（默认关闭；开机不自启，仅 App 启动时恢复）
        FileShareService.startIfEnabled(this);

        palette = ThemeManager.palette(this);
        View root = ((ViewGroup) findViewById(android.R.id.content)).getChildAt(0);
        ThemeManager.recolor(this, root);
        if (ThemeManager.getStyle(this) == ThemeManager.STYLE_SIDEBAR) {
            root.setBackground(new HomeGlassDrawable(palette.night));
        }
        View btnTheme = findViewById(R.id.btn_theme);
        if (btnTheme != null) {
            btnTheme.setOnClickListener(v -> showThemeDialog());
        }
        buildHero();
        buildSections();
        refreshAdbStatus();
    }

    /**
     * B-004：首次安装后第一次打开 App 自动把 ADB 打开，Toast「已打开 ADB」（LENGTH_SHORT ≈ 2 秒）；
     * 只做一次（SharedPreferences 标记），之后由用户自己用「ADB 开关」控制。
     */
    private void autoEnableAdbOnFirstRun() {
        SharedPreferences sp = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        if (sp.getBoolean(KEY_FIRST_ADB_DONE, false)) {
            return;
        }
        AdbController.enableAdb(this);
        int now = AdbController.readAdbEnabled(this);
        if (now == 1) {
            Toast.makeText(this, "已打开 ADB", Toast.LENGTH_SHORT).show();
            sp.edit().putBoolean(KEY_FIRST_ADB_DONE, true).apply();
            refreshAdbStatusLater();
        } else {
            Toast.makeText(this, "自动打开 ADB 失败（adb_enabled=" + now + "）", Toast.LENGTH_SHORT).show();
        }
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
            return "❌ 写入未生效（当前 adb_enabled=" + now + "）";
        }
    };

    /** 悬浮返回键：走 BackKeyService 现有的 start / stop 静态入口（它们自己写偏好并启停服务）。 */
    private final Toggle backKeyToggle = new SyncToggle() {
        @Override protected boolean readSync() {
            return BackKeyPrefs.isEnabled(getApplicationContext());
        }

        @Override protected String setSync(boolean on) {
            if (on) {
                BackKeyService.start(getApplicationContext());
            } else {
                BackKeyService.stop(getApplicationContext());
            }
            return on ? "返回键已开启（屏幕边缘悬浮按钮）" : "返回键已关闭";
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
                boolean ok = com.aion.assistant.wallpaper.WallpaperController.attachSelf(getApplicationContext());
                return ok ? "已接管壁纸（桌面车模模式可见）" : "接管失败：系统拒绝设置壁纸组件";
            }
            com.aion.assistant.wallpaper.WallpaperPrefs.setEnabled(getApplicationContext(), false);
            boolean ok = com.aion.assistant.wallpaper.WallpaperController.restoreOriginal(getApplicationContext());
            return ok ? "已关闭，原壁纸已还原" : "还原失败，请检查系统壁纸设置";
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
            return on ? "文件管理已开启" : "文件管理已关闭";
        }
    };

    /**
     * 日行灯：车机服务是异步的，状态有开 / 关 / 无法读取三种。
     * 未连接时胶囊显示“无法读取”；点击时先 bind 连接，连上后再读回，读到才切换。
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
            readAsync(callback);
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

    /** 自动亮度：读 screen_brightness_mode；写走 DisplayController.setAutoBrightnessEnabled（自带写后读回）。 */
    private final Toggle autoBrightnessToggle = new Toggle() {
        @Override public String busyText() { return "处理中"; }

        @Override public void read(final Callback callback) {
            toggleExecutor.execute(() -> {
                final boolean on;
                try {
                    on = com.aion.assistant.display.DisplayController.isAutoBrightnessEnabled(getApplicationContext());
                } catch (Throwable t) {
                    mainHandler.post(() -> callback.onResult(ToggleState.UNKNOWN, null));
                    return;
                }
                mainHandler.post(() -> callback.onResult(on ? ToggleState.ON : ToggleState.OFF, null));
            });
        }

        @Override public void set(final boolean on, final Callback callback) {
            com.aion.assistant.display.DisplayController.setAutoBrightnessEnabled(getApplicationContext(), on,
                    success -> {
                        boolean actual = com.aion.assistant.display.DisplayController.isAutoBrightnessEnabled(getApplicationContext());
                        callback.onResult(actual ? ToggleState.ON : ToggleState.OFF,
                                success ? null : "自动亮度设置未生效（权限不足？）");
                    });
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
                    report(callback, success ? null : "开启沉浸未生效（权限不足？）");
                });
            } else {
                com.aion.assistant.display.DisplayController.restorePolicyControl(getApplicationContext(), success -> {
                    if (success) applyImmersiveFullscreen();
                    report(callback, success ? null : "关闭沉浸未生效（权限不足？）");
                });
            }
        }
    };

    private List<Feature> sysFeatures() {
        List<Feature> sys = new ArrayList<>();
        sys.add(new Feature("⚙", "ADB 开关", "开启或关闭 ADB 调试连接", R.color.ios_blue, R.drawable.ic_adb, this::showAdbDialog,
                MOD_SYSTEM, adbToggle));
        sys.add(new Feature("⚒", "系统工具", "内存、清后台、动画速度", R.color.ios_teal, R.drawable.ic_tools, this::openTools,
                MOD_SYSTEM, null));
        sys.add(new Feature("ⓘ", "系统信息", "设备与系统版本概览", R.color.ios_purple, R.drawable.ic_info, this::showSystemInfoDialog,
                MOD_SYSTEM, null));
        sys.add(new Feature("♪", "媒体监听", "正在播放的歌名与进度", R.color.ios_orange, R.drawable.ic_media, this::openMedia,
                MOD_MEDIA, null));
        sys.add(new Feature("←", "悬浮返回键", "屏幕边缘悬浮返回按钮", R.color.ios_red, R.drawable.ic_back, this::showBackKeyDialog,
                MOD_SYSTEM, backKeyToggle));
        sys.add(new Feature("☀", "显示调优", "亮度调节、更多显示设置", R.color.ios_teal, R.drawable.ic_display, this::openDisplay,
                MOD_SYSTEM, null));
        // 以下是从“显示调优”里拆出来的开关 / 选项行：点控件直接切换，点标题仍进显示调优页
        sys.add(new Feature("☀", "自动亮度", "跟随环境光自动调节屏幕亮度", R.color.ios_teal, R.drawable.ic_display, this::openDisplay,
                MOD_SYSTEM, autoBrightnessToggle));
        sys.add(new Feature("▧", "沉浸模式", "全屏显示，隐藏系统状态栏和导航栏", R.color.ios_teal, R.drawable.ic_display, this::openDisplay,
                MOD_SYSTEM, immersiveToggle));
        sys.add(new Feature("⟲", "屏幕旋转方向", "点选项即切换", R.color.ios_teal, R.drawable.ic_display, this::openDisplay,
                MOD_SYSTEM, null, rotateOptions));
        sys.add(new Feature("◷", "熄屏时间", "点选项即切换", R.color.ios_teal, R.drawable.ic_display, this::openDisplay,
                MOD_SYSTEM, null, screenOffOptions));
        sys.add(new Feature("▧", "车机壁纸", "更换桌面壁纸与主题背景", R.color.ios_purple, R.drawable.ic_wallpaper, this::openWallpaper,
                MOD_MEDIA, wallpaperToggle));
        sys.add(new Feature("☼", "日行灯", "通过车机服务开关日行灯", R.color.ios_orange, R.drawable.ic_drl, this::openDrl,
                MOD_SYSTEM, drlToggle));
        sys.add(new Feature("▤", "文件管理", "局域网内网页浏览/传文件（PIN 保护）", R.color.ios_blue, R.drawable.ic_files, this::openFileManager,
                MOD_QUICK, fileShareToggle));
        return sys;
    }

    private List<Feature> appFeatures() {
        List<Feature> apps = new ArrayList<>();
        apps.add(new Feature("▤", "应用管理", "安装、卸载与管理车机应用", R.color.ios_indigo, R.drawable.ic_apps, this::openApps,
                MOD_APPS, null));
        apps.add(new Feature("▣", "本地商店", "浏览本地应用包并安装", R.color.ios_green, R.drawable.ic_store, this::openStore,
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
        tasks.add(new Feature("↻", "开机任务", "自定义开机自动执行任务", R.color.ios_orange, R.drawable.ic_boottask, this::openBootTask,
                MOD_TASKS, null));
        tasks.add(new Feature(">_", "Shell 终端", "进入系统 Shell 命令终端", R.color.ios_gray, R.drawable.ic_shell, this::openShell,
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
        info.add(new String[]{"助手版本", "v" + com.aion.assistant.BuildConfig.VERSION_NAME
                + " · " + themeDisplayName(), String.valueOf(MOD_SETTINGS)});
        return info;
    }

    private String themeDisplayName() {
        int style = ThemeManager.getStyle(this);
        String styleName;
        if (style == ThemeManager.STYLE_CARD) styleName = "浅色卡片";
        else if (style == ThemeManager.STYLE_NIGHT) styleName = "深色夜驾";
        else styleName = "玻璃侧栏";
        int night = ThemeManager.getNightMode(this);
        String nightName = night == ThemeManager.NIGHT_LIGHT ? "锁定浅色"
                : night == ThemeManager.NIGHT_DARK ? "锁定深色" : "跟随车机";
        return styleName + " · " + nightName;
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

    /** 按主题构建首页：A 三组并排卡片 / B 纵向发光卡片 / C 左导航+列表。 */
    private void buildSections() {
        LinearLayout container = findViewById(R.id.ll_sections);
        container.removeAllViews();
        int style = ThemeManager.getStyle(this);
        if (style == ThemeManager.STYLE_SIDEBAR) {
            buildSidebar(container);
        } else if (style == ThemeManager.STYLE_CARD) {
            container.setOrientation(LinearLayout.HORIZONTAL);
            addSection(container, "系统控制", sysFeatures(), 4, 4.6f);
            LinearLayout right = new LinearLayout(this);
            right.setOrientation(LinearLayout.VERTICAL);
            right.setLayoutParams(new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.MATCH_PARENT, 4.4f));
            addSection(right, "应用", appFeatures(), 3, 1f, 2f);
            addSection(right, "任务与终端", taskFeatures(), 2, 1f, 1f);
            container.addView(right);
        } else {
            container.setOrientation(LinearLayout.VERTICAL);
            addSection(container, "系统控制", sysFeatures(), 8, 0f);
            addSection(container, "应用", appFeatures(), 5, 0f);
            addSection(container, "任务与终端", taskFeatures(), 2, 0f);
        }
    }

    /**
     * 首页（玻璃侧栏样式）：固定左栏 + 右侧内容区 + 固定在底部的状态行。
     * 只有左栏模块列表和右侧卡片列表各自内部可滚动，首页本身不滚动，
     * 所以状态行永远固定在右侧栏底部，任何字号下都不会被挤出屏幕。
     */
    private static final int NAV_WIDTH_DP = 340;      // 左栏宽度（车机 160dpi 下 = 292px）
    private static final int NAV_ITEM_DP = 72; // >=44pt HIG, enlarged for driving       // 左栏模块项高度
    private static final int NAV_BOTTOM_DP = 56;     // 左栏底部按钮高度（不小于 56）
    private static final int FOOTER_DP = 40;         // 底部状态行高度（不小于 36）
    private static final int PILL_ON_COLOR = 0xFF30D158; // 胶囊开启颜色：绿色
    private static final int PILL_W_DP = 76;         // 胶囊开关宽度（不小于 72）
    private static final int PILL_H_DP = 44;         // 胶囊开关高度（不小于 36）
    // 行式布局的尺寸见 ROW_MIN_DP / ROW_MAX_DP / ROW_ICON_DP / ROW_ICON_RADIUS_DP

    private void buildSidebar(LinearLayout container) {
        container.setOrientation(LinearLayout.HORIZONTAL);
        final boolean night = palette.night;

        // ---------------- 左栏 ----------------
        LinearLayout nav = new LinearLayout(this);
        nav.setOrientation(LinearLayout.VERTICAL);
        nav.setBackground(glassSurface(false));
        nav.setPadding(dp(16), dp(24), dp(16), dp(12));
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(dp(NAV_WIDTH_DP), -1);
        nlp.rightMargin = dp(16);
        container.addView(nav, nlp);

        TextView brand = glassText("Aion Assistant", 27, true); brand.setSingleLine(true);
        brand.setPadding(dp(10), 0, 0, dp(4));
        nav.addView(brand);
        TextView caption = glassText("车机控制中心", 15, false);
        caption.setPadding(dp(10), 0, 0, dp(18));
        nav.addView(caption);
        TextView moduleLabel = glassText("模块", 13, true); moduleLabel.setLetterSpacing(0.12f);
        moduleLabel.setPadding(dp(12), 0, 0, dp(8));
        nav.addView(moduleLabel);

        String[] navTitles = {"⌂  概览", "⚙  系统控制", "▤  应用管理", "♫  媒体与壁纸", "✦  快捷操作", ">_  任务与终端", "☷  设置"};
        String[] descriptions = {"设备与系统信息，一眼掌握。", "连接、显示与系统级控制。", "管理应用安装与后台运行。",
                "媒体状态与车机外观个性化。", "便捷访问本地文件与共享服务。", "开机自动化与高级诊断工具。", "权限、自启与助手外观偏好。"};
        // 左栏模块列表在小窗口下可以单独滚动，但首页整体不滚动。
        android.widget.ScrollView navScroll = new android.widget.ScrollView(this);
        navScroll.setVerticalScrollBarEnabled(false);
        LinearLayout navItems = new LinearLayout(this);
        navItems.setOrientation(LinearLayout.VERTICAL);
        navScroll.addView(navItems, new android.widget.ScrollView.LayoutParams(-1, -2));
        nav.addView(navScroll, new LinearLayout.LayoutParams(-1, 0, 1f));
        for (int i = 0; i < navTitles.length; i++) {
            final int idx = i;
            boolean selected = idx == sidebarFilter;
            // 每个模块一个水平行：彩色圆角图标块 + 模块名
            LinearLayout item = new LinearLayout(this);
            item.setOrientation(LinearLayout.HORIZONTAL);
            item.setGravity(Gravity.CENTER_VERTICAL);
            item.setPadding(dp(10), 0, dp(8), 0);
            int accent = ThemeManager.moduleAccent(this, idx);
            item.addView(buildNavIcon(accent, selected, idx));
            TextView label = glassText(navTitles[i].substring(navTitles[i].indexOf(' ') + 1).trim(), 20, selected);
            label.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(0, -2, 1f);
            llp.leftMargin = dp(14);
            label.setLayoutParams(llp);
            item.addView(label);
            if (selected) {
                GradientDrawable sel = new GradientDrawable();
                sel.setCornerRadius(dp(16));
                sel.setColor((accent & 0x00FFFFFF) | (night ? 0x3D000000 : 0x24000000));
                item.setBackground(sel);
            }
            item.setSelected(selected);
            item.setContentDescription(navTitles[i].substring(navTitles[i].indexOf(' ') + 1).trim());
            addRipple(item);
            item.setOnClickListener(v -> { sidebarFilter = idx; buildSections(); refreshAdbStatus(); });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, dp(NAV_ITEM_DP));
            lp.bottomMargin = dp(6);
            navItems.addView(item, lp);
        }
        View navLine = new View(this);
        navLine.setBackgroundColor(night ? 0x1FFFFFFF : 0x220F253C);
        nav.addView(navLine, new LinearLayout.LayoutParams(-1, dp(1)));

        // 左栏底部：返回 / 车机主页 / 主题（主题入口从底部状态行移到这里）
        LinearLayout navigation = new LinearLayout(this);
        navigation.setOrientation(LinearLayout.HORIZONTAL);
        navigation.setPadding(0, dp(10), 0, 0);
        TextView back = glassButton("返回", this::onBackPressed);
        TextView home = glassButton("车机主页", this::goHome);
        TextView theme = glassButton("主题", this::showThemeDialog);
        theme.setId(R.id.btn_theme);
        for (TextView b : new TextView[]{back, home, theme}) {
            b.setTextSize(15f); b.setSingleLine(true);
            b.setMinimumHeight(dp(NAV_BOTTOM_DP));
            b.setMinimumWidth(dp(NAV_BOTTOM_DP));
        }
        navigation.addView(back, new LinearLayout.LayoutParams(0, dp(NAV_BOTTOM_DP), 1f));
        navigation.addView(home, new LinearLayout.LayoutParams(0, dp(NAV_BOTTOM_DP), 1.15f));
        navigation.addView(theme, new LinearLayout.LayoutParams(0, dp(NAV_BOTTOM_DP), 0.85f));
        nav.addView(navigation);

        // ---------------- 右侧栏 ----------------
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(36), dp(32), dp(8), dp(12));
        container.addView(panel, new LinearLayout.LayoutParams(0, -1, 1));

        String moduleName = navTitles[sidebarFilter].substring(navTitles[sidebarFilter].indexOf(' ') + 1).trim();
        TextView crumb = glassText("AION ASSISTANT", 13, true); crumb.setLetterSpacing(0.14f); crumb.setTextColor(palette.accent);
        panel.addView(crumb);

        // 标题行：只保留大标题（主题按钮已移到左栏）
        TextView heading = glassText(moduleName, 46, true); // Large Title
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(-1, -2);
        hlp.topMargin = dp(4);
        panel.addView(heading, hlp);

        TextView lead = glassText(descriptions[sidebarFilter], 18, false);
        lead.setPadding(0, dp(6), 0, dp(18));
        panel.addView(lead);

        View divider = new View(this);
        divider.setBackgroundColor(night ? 0x1FFFFFFF : 0x220F253C);
        panel.addView(divider, new LinearLayout.LayoutParams(-1, dp(1)));

        // 内容区：一个圆角容器装该模块的所有行（行间细分隔线，行本身不上底色）；
        // 只有容器内部滚动，底部状态行在它外面，不会被内容挤走。
        LinearLayout rows = new LinearLayout(this);
        rows.setOrientation(LinearLayout.VERTICAL);
        rows.setClipToPadding(false);
        LinearLayout.LayoutParams rowsLp = new LinearLayout.LayoutParams(-1, 0, 1f);
        rowsLp.topMargin = dp(16);
        android.widget.ScrollView rowsScroll = new android.widget.ScrollView(this);
        rowsScroll.setFillViewport(true);
        rowsScroll.setClipToPadding(false);
        rowsScroll.setVerticalScrollBarEnabled(false);
        rowsScroll.addView(rows, new android.widget.ScrollView.LayoutParams(-1, -2));
        rowsScrollView = rowsScroll;
        panel.addView(rowsScroll, rowsLp);
        List<Feature> sys = sysFeatures(), apps = appFeatures(), tasks = taskFeatures();
        List<Feature> shown = new ArrayList<>();
        // 每个模块页的内容：开关类（胶囊 / 并排选项）在前，点击进入类在后
        if (sidebarFilter == 1) { addMatching(shown, sys, "ADB 开关", "悬浮返回键", "自动亮度", "沉浸模式", "日行灯",
                "屏幕旋转方向", "熄屏时间", "系统工具"); }
        if (sidebarFilter == 2) { addMatching(shown, apps, "应用管理", "本地商店", "后台管理"); }
        if (sidebarFilter == 3) { addMatching(shown, sys, "车机壁纸", "媒体监听"); }
        if (sidebarFilter == 4) { addMatching(shown, sys, "文件管理"); }
        if (sidebarFilter == 5) shown.addAll(tasks);
        if (sidebarFilter == 6) { addMatching(shown, apps, "权限管理", "自启管理"); }
        int featureCount = shown.size();
        if (sidebarFilter == MOD_OVERVIEW) {
            // 概览：设备信息（只读行）+ 快捷开关（带胶囊，可直接切换）+ 更多设置
            List<String[]> info = overviewInfo();
            rows.addView(groupHeader("设备"));
            LinearLayout infoCard = groupCard();
            rows.addView(infoCard);
            for (int i = 0; i < info.size(); i++) {
                String[] item = info.get(i);
                int m = MOD_OVERVIEW;
                try { m = Integer.parseInt(item[2]); } catch (RuntimeException ignored) { }
                infoCard.addView(buildInfoRow(item[0], item[1], ThemeManager.moduleAccent(this, m)));
                if (i < info.size() - 1) addRowDivider(infoCard);
                featureCount++;
            }
            List<Feature> quick = new ArrayList<>();
            addMatching(quick, sys, "ADB 开关", "悬浮返回键", "日行灯", "自动亮度", "沉浸模式", "车机壁纸");
            if (!quick.isEmpty()) {
                rows.addView(groupHeader("状态"));
                LinearLayout statusCard = groupCard();
                for (int i = 0; i < quick.size(); i++) {
                    Feature qf = quick.get(i);
                    LinearLayout sr = rowShell(qf.iconRes, ThemeManager.moduleAccent(this, qf.module), qf.title, qf.desc);
                    TextView dot = new TextView(this);
                    dot.setText("●");
                    dot.setTextSize(16f);
                    dot.setTextColor(0xFF30D158);
                    sr.addView(dot);
                    sr.setOnClickListener(v -> { sidebarFilter = 1; buildSections(); refreshAdbStatus(); });
                    statusCard.addView(sr);
                    if (i < quick.size() - 1) addRowDivider(statusCard);
                }
                rows.addView(statusCard);
                featureCount += quick.size();
            }
            List<Feature> more = new ArrayList<>();
            if (!more.isEmpty()) {
                rows.addView(groupHeader("更多设置"));
                addRowGroup(rows, more);
                featureCount += more.size();
            }
        } else {
            addListRows(rows, shown, sidebarFilter);
        }
        // 页面重建后异步读取所有胶囊 / 选项的真实状态（不阻塞主线程）
        refreshAllPills(rows);
        stretchRows(rows);

        // ---------------- 底部状态行 ----------------
        // 固定高度，只有左右两段纯文字，没有任何按钮，所以不会被挤到宽度 0。
        View footerLine = new View(this);
        footerLine.setBackgroundColor(night ? 0x1FFFFFFF : 0x220F253C);
        panel.addView(footerLine, new LinearLayout.LayoutParams(-1, dp(1)));
        LinearLayout footer = new LinearLayout(this);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setGravity(Gravity.CENTER_VERTICAL);
        footer.setMinimumHeight(dp(FOOTER_DP));
        TextView summary = glassText(featureCount + " 项功能 · " + com.aion.assistant.BuildConfig.VERSION_NAME, 17, false);
        // 文字超长时省略而不是把右边的文字挤没
        summary.setSingleLine(true);
        summary.setEllipsize(android.text.TextUtils.TruncateAt.END);
        footer.addView(summary, new LinearLayout.LayoutParams(0, -2, 1f));
        // 右侧 ADB 状态：纯文字（不是按钮），固定最小宽度，保证可见
        tvHeaderStatus = glassText("ADB · 读取中", 17, false);
        tvHeaderStatus.setSingleLine(true);
        tvHeaderStatus.setGravity(Gravity.CENTER_VERTICAL | Gravity.END);
        tvHeaderStatus.setPadding(dp(16), 0, 0, 0);
        tvHeaderStatus.setMinimumWidth(dp(140));
        tvHeaderStatus.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        footer.addView(tvHeaderStatus, new LinearLayout.LayoutParams(-2, dp(FOOTER_DP)));
        panel.addView(footer);
    }

    /** 左栏模块图标：选中时实心强调色底 + 深色图标；未选中时同色半透明底 + 强调色图标。 */
    private View buildNavIcon(int accent, boolean selected, int moduleIndex) {
        FrameLayout tile = new FrameLayout(this);
        int size = dp(38);
        tile.setLayoutParams(new LinearLayout.LayoutParams(size, size));
        if (accent == 0) accent = palette.accent; // 非侧栏样式兜底（理论上到不了这里）
        GradientDrawable gd = new GradientDrawable();
        gd.setCornerRadius(dp(11));
        if (selected) {
            gd.setColor(accent);
        } else {
            gd.setColor((accent & 0x00FFFFFF) | 0x3D000000); // 约 24% 不透明度
            gd.setStroke(Math.max(1, dp(1)), (accent & 0x00FFFFFF) | 0x80000000);
        }
        tile.setBackground(gd);
        ImageView iv = new ImageView(this);
        int glyph = Math.round(size * 0.56f);
        FrameLayout.LayoutParams glp = new FrameLayout.LayoutParams(glyph, glyph);
        glp.gravity = Gravity.CENTER;
        iv.setLayoutParams(glp);
        iv.setImageResource(navModuleGlyph(moduleIndex));
        iv.setColorFilter(selected ? ThemeManager.ACCENT_ON_COLOR : accent);
        tile.addView(iv);
        return tile;
    }

    /** 模块图标下标 → 图标资源：复用项目现有的线条矢量图，不新增资源文件。 */
    private static int navModuleGlyph(int moduleIndex) {
        switch (moduleIndex) {
            case MOD_OVERVIEW: return R.drawable.ic_info;
            case MOD_SYSTEM: return R.drawable.ic_tools;
            case MOD_APPS: return R.drawable.ic_apps;
            case MOD_MEDIA: return R.drawable.ic_media;
            case MOD_QUICK: return R.drawable.ic_files;
            case MOD_TASKS: return R.drawable.ic_shell;
            case MOD_SETTINGS:
            default: return R.drawable.ic_perms;
        }
    }

    private void addMatching(List<Feature> target, List<Feature> source, String... titles) {
        for (String title : titles) {
            for (Feature f : source) if (f.title.equals(title)) { target.add(f); break; }
        }
    }

    /** 有固定选项的功能（并排选项控件）：例如屏幕旋转方向、熄屏时间。 */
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

    // 行式布局尺寸（车机 160dpi，1dp = 1px）
    private static final int ROW_MIN_DP = 96;          // 行最小高度（96~120 区间）
    private static final int ROW_MAX_DP = 120;          // 行最大高度（行少时拉伸上限）
    private static final int ROW_ICON_DP = 52;          // 图标块边长（40~48）
    private static final int ROW_ICON_RADIUS_DP = 14;   // 图标块圆角
    private static final int ROW_TEXT_LEFT_DP = 18;     // 图标与文字间距

    /**
     * 模块页的行列表：开关类（胶囊 / 并排选项）排在前面，点击进入类排在后面。
     * 两组都用小标题分隔；只有一组时不显示标题。
     */
    private void addListRows(LinearLayout list, List<Feature> features, int module) {
        List<Feature> switches = new ArrayList<>(), links = new ArrayList<>();
        for (Feature f : features) ((f.toggle != null || f.options != null) ? switches : links).add(f);
        boolean twoGroups = !switches.isEmpty() && !links.isEmpty();
        if (!switches.isEmpty()) {
            if (twoGroups) list.addView(groupHeader("直接开关"));
            addRowGroup(list, switches);
        }
        if (!links.isEmpty()) {
            if (twoGroups) list.addView(groupHeader("更多设置"));
            addRowGroup(list, links);
        }
    }

    /** 分组小标题：做成容器内的一条浅色分隔带 */
    private TextView groupHeader(String text) {
        TextView tv = glassText(text, 13, true);
        tv.setTextColor(palette.sub);
        tv.setLetterSpacing(0.12f);
        tv.setPadding(dp(22), dp(26), dp(20), dp(10));
        tv.setLayoutParams(new LinearLayout.LayoutParams(-1, -2));
        return tv;
    }
    private LinearLayout groupCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(rowsContainerBg());
        card.setClipToOutline(true);
        card.setElevation(dp(1));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.bottomMargin = dp(6);
        card.setLayoutParams(lp);
        return card;
    }

    /** 一组行：行与行之间用细分隔线，最后一行后面不加；行后可能有“展开行” */
    private void addRowGroup(LinearLayout list, List<Feature> features) {
        LinearLayout card = groupCard();
        for (int i = 0; i < features.size(); i++) {
            card.addView(buildFeatureRow(features.get(i)));
            addExpandedRows(card, features.get(i));
            if (i < features.size() - 1) addRowDivider(card);
        }
        list.addView(card);
    }

    /** 细分隔线：从标题左侧对齐，浅色细线 */
    private void addRowDivider(LinearLayout list) {
        View d = new View(this);
        d.setBackgroundColor(palette.night ? 0x14FFFFFF : 0x12000000);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, Math.max(1, dp(1)));
        lp.leftMargin = dp(20 + ROW_ICON_DP + ROW_TEXT_LEFT_DP);
        list.addView(d, lp);
    }

    /** 行的公共外壳：彩色圆角图标块 + 标题/副标题 + 右侧控件 */
    private LinearLayout rowShell(int iconRes, int accent, String title, String desc) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(22), dp(14), dp(22), dp(14));
        row.setMinimumHeight(dp(ROW_MIN_DP));
        row.setTag("row");

        row.addView(buildRowIcon(iconRes, accent));

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        tlp.leftMargin = dp(ROW_TEXT_LEFT_DP);
        texts.setLayoutParams(tlp);
        TextView tvTitle = new TextView(this);
        tvTitle.setText(title);
        tvTitle.setTextSize(23f);
        tvTitle.setTypeface(null, Typeface.BOLD);
        tvTitle.setTextColor(palette.text);
        tvTitle.setSingleLine(true);
        tvTitle.setEllipsize(android.text.TextUtils.TruncateAt.END);
        texts.addView(tvTitle);
        TextView tvDesc = new TextView(this);
        tvDesc.setText(desc);
        tvDesc.setTextSize(16f);
        tvDesc.setTextColor(palette.sub);
        tvDesc.setSingleLine(true);
        tvDesc.setEllipsize(android.text.TextUtils.TruncateAt.END);
        texts.addView(tvDesc);
        row.addView(texts);
        return row;
    }

    /** 单行功能：左图标块、中标题+副标题、右侧胶囊 / 并排选项 / 箭头 */
    private View buildFeatureRow(final Feature f) {
        int accent = ThemeManager.moduleAccent(this, f.module);
        LinearLayout row = rowShell(f.iconRes, accent, f.title, f.desc);

        View pillView = null;
        if (f.toggle != null) {
            pillView = buildPill(f, accent);
            row.addView(pillView);
        } else if (f.options != null) {
            row.addView(buildSegmented(f, accent));
        } else {
            // 需要进入页面的：右侧箭头，固定宽度，不会被挤掉
            TextView arrow = new TextView(this);
            arrow.setText("›");
            arrow.setTextSize(30f);
            arrow.setTextColor(palette.sub);
            arrow.setGravity(Gravity.CENTER);
            arrow.setContentDescription("进入" + f.title);
            row.addView(arrow, new LinearLayout.LayoutParams(dp(44), dp(44)));
        }

        addRipple(row);
        // 一层完成：开关行点整行即切换，不弹对话框/不进二级页；链接行才进入列表页
        if (pillView != null) {
            final View pv = pillView;
            row.setOnClickListener(v -> pv.performClick());
        } else if (f.options != null) {
            row.setOnClickListener(v -> { });
        } else {
            row.setOnClickListener(v -> f.action.run());
        }
        return row;
    }

    /** 只读信息行（概览页的设备信息）：标题是值，副标题是名称，没有右侧控件 */
    private View buildInfoRow(String label, String value, int accent) {
        LinearLayout row = rowShell(R.drawable.ic_info, accent, value, label);
        row.setClickable(false);
        row.setFocusable(false);
        row.setContentDescription(label + "：" + value);
        return row;
    }

    /**
     * 首页胶囊开关：圆角药丸，宽 84dp、高 40dp。
     * 开 = 强调色实心、白色滑块在右；关 = 半透明描边、滑块在左；
     * 无法读取 = 灰色、右侧显示“无法读取”，点击时先连接/读取，成功后再切换；
     * 处理中 = 显示“处理中/连接中”，禁止重复点击。
     */
    private View buildPill(final Feature f, int accent) {
        final FrameLayout pill = new FrameLayout(this);
        int w = dp(PILL_W_DP), h = dp(PILL_H_DP);
        pill.setLayoutParams(new LinearLayout.LayoutParams(w, h));
        final GradientDrawable track = new GradientDrawable();
        track.setCornerRadius(h / 2f);
        pill.setBackground(track);

        final int thumbD = h - dp(10);
        final View thumb = new View(this);
        final GradientDrawable thumbBg = new GradientDrawable();
        thumbBg.setShape(GradientDrawable.OVAL);
        thumb.setBackground(thumbBg);

        final TextView stateText = new TextView(this);
        stateText.setTextSize(13f);
        stateText.setSingleLine(true);
        stateText.setGravity(Gravity.CENTER);
        FrameLayout.LayoutParams stlp = new FrameLayout.LayoutParams(-2, -2, Gravity.END | Gravity.CENTER_VERTICAL);
        stlp.rightMargin = dp(8);
        stateText.setLayoutParams(stlp);

        final Runnable[] refresh = new Runnable[1];
        final boolean[] busy = {false};
        final ToggleState[] current = {ToggleState.UNKNOWN};

        refresh[0] = () -> {
            ToggleState st = current[0];
            if (busy[0]) {
                track.setColor(palette.divider);
                track.setStroke(0, 0);
                thumbBg.setColor(0xFFFFFFFF);
                thumb.setLayoutParams(thumbParams(false, thumbD, h));
                thumb.setVisibility(View.VISIBLE);
                stateText.setText(f.toggle.busyText());
                stateText.setTextColor(palette.text);
                pill.setContentDescription(f.title + "：处理中");
                pill.setClickable(false);
                pill.setAlpha(0.7f);
            } else if (st == ToggleState.ON) {
                track.setColor(PILL_ON_COLOR); // 开：绿色（参考图的绿色开关，不用模块橙/蓝）
                track.setStroke(0, 0);
                thumbBg.setColor(0xFFFFFFFF);
                thumb.setLayoutParams(thumbParams(true, thumbD, h));
                thumb.setVisibility(View.VISIBLE);
                stateText.setText("");
                pill.setContentDescription(f.title + "：已开启，点击关闭");
                pill.setClickable(true);
                pill.setAlpha(1f);
            } else if (st == ToggleState.OFF) {
                // 关：中性灰轨道 + 白色滑块在左，和开状态一样一眼能认出是开关（原先暗色细描边不明显）
                track.setColor(palette.night ? 0x4DFFFFFF : 0x33000000);
                track.setStroke(Math.max(1, dp(1)), palette.night ? 0x80FFFFFF : 0x55000000);
                thumbBg.setColor(0xFFFFFFFF);
                thumb.setLayoutParams(thumbParams(false, thumbD, h));
                thumb.setVisibility(View.VISIBLE);
                stateText.setText("");
                pill.setContentDescription(f.title + "：已关闭，点击开启");
                pill.setClickable(true);
                pill.setAlpha(1f);
            } else {
                // 无法读取：灰色，右侧显示“无法读取”
                track.setColor((palette.divider & 0x00FFFFFF) | 0x66000000);
                track.setStroke(Math.max(1, dp(1)), (palette.sub & 0x00FFFFFF) | 0x99000000);
                thumb.setVisibility(View.GONE);
                stateText.setText("无法读取");
                stateText.setTextColor(palette.sub);
                pill.setContentDescription(f.title + "：无法读取状态，点击重试");
                pill.setClickable(true);
                pill.setAlpha(1f);
            }
        };

        pill.addView(thumb);
        pill.addView(stateText);
        refresh[0].run();

        pill.setFocusable(true);
        addRipple(pill);
        pill.setOnClickListener(v -> {
            if (busy[0]) return; // 处理中禁止重复点击
            busy[0] = true;
            refresh[0].run();
            if (current[0] == ToggleState.UNKNOWN) {
                // 无法读取：先尝试读取/连接，读到状态后再切换
                f.toggle.read((state, message) -> {
                    if (isFinishing() || isDestroyed()) return;
                    if (state == ToggleState.UNKNOWN) {
                        busy[0] = false;
                        current[0] = ToggleState.UNKNOWN;
                        refresh[0].run();
                        if (message != null) Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
                        return;
                    }
                    // 读到了：以读到的状态为准，切换到相反状态
                    current[0] = state;
                    applyAndToggle(f, state == ToggleState.ON ? ToggleState.OFF : ToggleState.ON,
                            busy, current, refresh[0], null);
                });
                return;
            }
            applyAndToggle(f, current[0] == ToggleState.ON ? ToggleState.OFF : ToggleState.ON,
                    busy, current, refresh[0], null);
        });
        // 记住读取方法，供页面刷新时调用
        pill.setTag(new Runnable() {
            @Override public void run() {
                if (busy[0]) return;
                f.toggle.read((state, message) -> {
                    if (isFinishing() || isDestroyed()) return;
                    current[0] = state;
                    refresh[0].run();
                });
            }
        });
        return pill;
    }

    /** 执行切换：写后读回真实状态再刷新胶囊；读回与期望不同时提示 */
    private void applyAndToggle(final Feature f, final ToggleState target, final boolean[] busy,
                                final ToggleState[] current, final Runnable refresh, final Runnable after) {
        final boolean wantOn = target == ToggleState.ON;
        f.toggle.set(wantOn, (state, message) -> {
            if (isFinishing() || isDestroyed()) return;
            busy[0] = false;
            current[0] = state; // 以读回值为准
            refresh.run();
            if (message != null) Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
            else if (state != target && state != ToggleState.UNKNOWN) {
                Toast.makeText(this, f.title + "：读回为" + (state == ToggleState.ON ? "已开启" : "已关闭"),
                        Toast.LENGTH_SHORT).show();
            }
            final int keepY = rowsScrollView == null ? 0 : rowsScrollView.getScrollY();
            buildSections();   // 重建布局：自动亮度/沉浸模式切换后要展开或收起子行
            if (rowsScrollView != null) {
                final android.widget.ScrollView sv = rowsScrollView;
                sv.post(() -> sv.scrollTo(0, keepY)); // 保持切换前的滚动位置
            }
            refreshAdbStatus();
            if (after != null) after.run();
        });
    }

    /**
     * 并排选项控件：几个文字选项排成一行，当前选中的带圆角描边框，点一下即切换。
     * 切换后按读回的实际状态显示选中项；读回与期望不同时提示，选中项回到实际值。
     */
    private View buildSegmented(final Feature f, int accent) {
        final LinearLayout seg = new LinearLayout(this);
        seg.setOrientation(LinearLayout.HORIZONTAL);
        seg.setGravity(Gravity.CENTER_VERTICAL);
        seg.setPadding(dp(4), dp(4), dp(4), dp(4));
        GradientDrawable segTrack = new GradientDrawable();
        segTrack.setCornerRadius(dp(12));
        segTrack.setColor(palette.night ? 0xFF2C2C2E : 0xFFE3E3E8);
        seg.setBackground(segTrack);
        final String[] labels = f.options.labels();
        final TextView[] views = new TextView[labels.length];
        final boolean[] busy = {false};
        final int[] current = {-1};
        final Runnable[] refresh = new Runnable[1];

        refresh[0] = () -> {
            for (int i = 0; i < views.length; i++) {
                TextView tv = views[i];
                boolean selected = i == current[0];
                GradientDrawable gd = new GradientDrawable();
                gd.setCornerRadius(dp(10));
                if (selected) {
                    gd.setColor(palette.night ? 0xFF636366 : 0xFFFFFFFF);
                    gd.setStroke(0, 0);
                    tv.setTextColor(palette.text);
                    tv.setTypeface(null, Typeface.BOLD);
                } else {
                    gd.setColor(0x00000000);
                    gd.setStroke(0, 0);
                    tv.setTextColor(palette.sub);
                    tv.setTypeface(null, Typeface.NORMAL);
                }
                tv.setBackground(gd);
                tv.setAlpha(busy[0] ? 0.45f : 1f);
            }
            String sel = current[0] >= 0 && current[0] < labels.length ? labels[current[0]] : "未选中";
            seg.setContentDescription(f.title + "：" + sel + (busy[0] ? "，处理中" : "，点选项即切换"));
        };

        for (int i = 0; i < labels.length; i++) {
            final int idx = i;
            TextView tv = new TextView(this);
            tv.setText(labels[i]);
            tv.setTextSize(16f);
            tv.setGravity(Gravity.CENTER);
            tv.setSingleLine(true);
            tv.setPadding(dp(14), dp(9), dp(14), dp(9));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
            if (i > 0) lp.leftMargin = dp(8);
            tv.setLayoutParams(lp);
            tv.setClickable(true);
            tv.setFocusable(true);
            tv.setOnClickListener(v -> {
                if (busy[0]) return;           // 处理中禁止重复点击
                if (current[0] == idx) return; // 已是当前选项
                busy[0] = true;
                refresh[0].run();
                f.options.select(idx, (actual, message) -> {
                    if (isFinishing() || isDestroyed()) return;
                    busy[0] = false;
                    current[0] = actual;        // 以读回值为准
                    refresh[0].run();
                    if (message != null) {
                        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
                    } else if (actual != idx) {
                        String shown = actual >= 0 && actual < labels.length ? labels[actual] : "未选中";
                        Toast.makeText(this, f.title + "：读回为「" + shown + "」", Toast.LENGTH_SHORT).show();
                    }
                    refreshAdbStatus();
                });
            });
            views[i] = tv;
            seg.addView(tv);
        }
        refresh[0].run();

        // 供 refreshAllPills 调用：按真实状态刷新选中项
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

    /** 屏幕旋转方向：自动 / 0° / 90°（与显示调优页同一组系统设置） */
    private final Options rotateOptions = new Options() {
        private final String[] labels = {"自动", "0°", "90°"};

        @Override public String[] labels() { return labels; }

        @Override public void read(final IndexCallback callback) {
            toggleExecutor.execute(() -> {
                int idx;
                try {
                    Context ctx = appCtx();
                    if (com.aion.assistant.display.DisplayController.isAutoRotateEnabled(ctx)) {
                        idx = 0;
                    } else {
                        int rot = com.aion.assistant.display.DisplayController.readUserRotation(ctx);
                        idx = rot == 0 ? 1 : rot == 1 ? 2 : -1; // 180°/270° 没有对应选项，不高亮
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
                    callback.onResult(actual, success ? null : "旋转方向设置未生效（权限不足？）"));
            Context ctx = appCtx();
            if (index == 0) {
                // 自动：开启自动旋转
                com.aion.assistant.display.DisplayController.setAutoRotateEnabled(ctx, true, done);
            } else {
                // 0° / 90°：关闭自动旋转并锁定方向（setUserRotationLocked 内部同时写两个值）
                com.aion.assistant.display.DisplayController.setUserRotationLocked(ctx, index == 1 ? 0 : 1, done);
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
                            success ? null : "熄屏时间设置未生效（权限不足？）")));
        }
    };

    /** 滑块位置参数：开在右，关在左 */
    private FrameLayout.LayoutParams thumbParams(boolean on, int thumbD, int pillH) {
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(thumbD, thumbD);
        lp.gravity = (on ? Gravity.END : Gravity.START) | Gravity.CENTER_VERTICAL;
        int inset = dp(5);
        lp.setMargins(on ? 0 : inset, 0, on ? inset : 0, 0);
        return lp;
    }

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
                        .setMessage("所有 App 都将隐藏状态栏和导航栏（本助手除外，开关够得着）。\n\n"
                                + "⚠️ 风险：车机底栏（主页/空调）可能一并被隐藏，上滑未必呼得出。\n"
                                + "回不来时：长按悬浮球选「关闭全局沉浸」，或回本页点「全部关闭并恢复」。")
                        .setNegativeButton("取消", (d, w) -> callback.onResult(readNow(), null))
                        .setPositiveButton("开启", (d, w) ->
                                com.aion.assistant.display.DisplayController.enableGlobalImmersive(appCtx(), success -> {
                                    if (isFinishing() || isDestroyed()) return;
                                    callback.onResult(readNow(), success ? null : "全局沉浸写入失败（权限不足？）");
                                }))
                        .show();
                return;
            }
            com.aion.assistant.display.DisplayController.disableGlobalImmersive(appCtx(), success -> {
                if (isFinishing() || isDestroyed()) return;
                callback.onResult(readNow(), success ? null : "关闭全局沉浸失败（权限不足？）");
            });
        }
    };

    /**
     * 在行下方追加“展开行”：不用进二级页就能操作。
     *  - 自动亮度胶囊关闭（手动模式）→ 正下方展开一行亮度滑条
     *  - 沉浸模式胶囊开启 → 正下方展开子选项（恢复系统栏 / 全局沉浸开关）
     */
    private void addExpandedRows(LinearLayout list, Feature f) {
        if ("文件管理".equals(f.title) || "车机壁纸".equals(f.title)) {
            addRowDivider(list);
            LinearLayout ex = rowShell(f.iconRes, ThemeManager.moduleAccent(this, f.module),
                    f.title + "设置", "内联展开：点右侧进入完整设置");
            TextView go = new TextView(this);
            go.setText("打开");
            go.setTextSize(17f);
            go.setTypeface(null, Typeface.BOLD);
            go.setTextColor(0xFFFFFFFF);
            go.setGravity(Gravity.CENTER);
            go.setPadding(dp(26), dp(11), dp(26), dp(11));
            GradientDrawable gd = new GradientDrawable();
            gd.setCornerRadius(dp(999));
            gd.setColor(palette.accent);
            go.setBackground(gd);
            ex.addView(go);
            ex.setOnClickListener(v -> f.action.run());
            list.addView(ex);
            return;
        }
        if (f.toggle == null) return;
        int accent = ThemeManager.moduleAccent(this, f.module);
        if ("自动亮度".equals(f.title)) {
            boolean auto;
            try {
                auto = com.aion.assistant.display.DisplayController.isAutoBrightnessEnabled(appCtx());
            } catch (Throwable t) {
                auto = true; // 读不到时按自动处理，不展开
            }
            if (!auto) {
                addRowDivider(list);
                list.addView(buildBrightnessRow(accent));
            }
        } else if ("沉浸模式".equals(f.title)) {
            boolean on, global;
            try {
                on = com.aion.assistant.display.DisplayController.isAppImmersiveEnabled(appCtx());
            } catch (Throwable t) {
                on = false;
            }
            try {
                global = com.aion.assistant.display.DisplayController.isGlobalImmersiveEnabled(appCtx());
            } catch (Throwable t) {
                global = false;
            }
            // 只要本 App 沉浸或全局沉浸任一开启就显示子选项，避免关掉沉浸模式后全局沉浸没法关
            if (on || global) {
                addRowDivider(list);
                list.addView(buildImmersiveRestoreRow(accent));
                addRowDivider(list);
                list.addView(buildGlobalImmersiveRow(accent));
            }
        }
    }

    /** 展开行：亮度调节滑条（拖动中只更新百分比文字，松手后写入并读回） */
    private View buildBrightnessRow(int accent) {
        LinearLayout row = rowShell(R.drawable.ic_display, accent, "亮度调节", "拖动调节，松手生效");
        final int max = Math.max(1, com.aion.assistant.display.DisplayController.getBrightnessMax(appCtx()));
        final int cur = Math.max(0, Math.min(max,
                com.aion.assistant.display.DisplayController.readBrightness(appCtx())));

        final android.widget.SeekBar bar = new android.widget.SeekBar(this);
        bar.setMax(max);
        bar.setProgress(cur);
        bar.setProgressTintList(android.content.res.ColorStateList.valueOf(accent));
        bar.setThumbTintList(android.content.res.ColorStateList.valueOf(0xFFFFFFFF));
        bar.setProgressBackgroundTintList(android.content.res.ColorStateList.valueOf(0x33FFFFFF));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(dp(360), dp(48));
        bar.setLayoutParams(blp);
        bar.setContentDescription("亮度滑条，当前 " + pctText(cur, max));

        final TextView pct = new TextView(this);
        pct.setText(pctText(cur, max));
        pct.setTextSize(18f);
        pct.setTextColor(palette.text);
        pct.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(dp(84), dp(48));
        pct.setLayoutParams(plp);

        bar.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(android.widget.SeekBar s, int progress, boolean fromUser) {
                if (fromUser) pct.setText(pctText(progress, max)); // 拖动中只改文字，不写系统
            }

            @Override public void onStartTrackingTouch(android.widget.SeekBar s) { }

            @Override public void onStopTrackingTouch(android.widget.SeekBar s) {
                final int target = s.getProgress();
                com.aion.assistant.display.DisplayController.setManualBrightness(appCtx(), target, success -> {
                    if (isFinishing() || isDestroyed()) return;
                    int actual = com.aion.assistant.display.DisplayController.readBrightness(appCtx());
                    s.setProgress(actual);              // 以读回值为准
                    pct.setText(pctText(actual, max));
                    bar.setContentDescription("亮度滑条，当前 " + pctText(actual, max));
                    if (!success || actual != target) {
                        Toast.makeText(MainActivity.this, "亮度设置未生效（读回 " + pctText(actual, max) + "）",
                                Toast.LENGTH_SHORT).show();
                    }
                    refreshAdbStatus();
                });
            }
        });

        row.addView(bar);
        row.addView(pct);
        row.setContentDescription("亮度调节，" + pctText(cur, max));
        return row;
    }

    private String pctText(int value, int max) {
        int p = max <= 0 ? 0 : Math.round(value * 100f / max);
        return Math.max(0, Math.min(100, p)) + "%";
    }

    /** 展开行：恢复系统栏（全部关闭沉浸并恢复系统栏，含全局沉浸） */
    private View buildImmersiveRestoreRow(int accent) {
        LinearLayout row = rowShell(R.drawable.ic_display, accent, "恢复系统栏", "全部关闭沉浸并恢复系统栏（含全局沉浸）");
        TextView go = new TextView(this);
        go.setText("恢复");
        go.setTextSize(16f);
        go.setGravity(Gravity.CENTER);
        go.setPadding(dp(18), dp(9), dp(18), dp(9));
        GradientDrawable gd = new GradientDrawable();
        gd.setCornerRadius(dp(10));
        gd.setColor((accent & 0x00FFFFFF) | 0x2E000000);
        gd.setStroke(Math.max(1, dp(2)), accent);
        go.setBackground(gd);
        go.setTextColor(palette.text);
        go.setContentDescription("恢复系统栏，全部关闭沉浸");
        row.addView(go);
        addRipple(row);
        row.setOnClickListener(v -> com.aion.assistant.display.DisplayController.exitAllImmersive(appCtx(), success -> {
            if (isFinishing() || isDestroyed()) return;
            // 与 DisplayActivity.onImmersiveRestoreClicked 相同的确认与提示
            boolean appOn = com.aion.assistant.display.DisplayController.isAppImmersiveEnabled(appCtx());
            String policy = com.aion.assistant.display.DisplayController.readPolicyControl(appCtx());
            boolean anyImmersive = !com.aion.assistant.display.DisplayController.stripImmersiveRules(policy).equals(policy);
            if (!success || appOn || anyImmersive) {
                Toast.makeText(this, "全部关闭未确认：" + com.aion.assistant.display.DisplayController.describePolicyControl(policy),
                        Toast.LENGTH_LONG).show();
            } else {
                Toast.makeText(this, "已全部关闭沉浸并恢复系统栏", Toast.LENGTH_SHORT).show();
            }
            applyImmersiveFullscreen();
            final int keepY = rowsScrollView == null ? 0 : rowsScrollView.getScrollY();
            buildSections();
            if (rowsScrollView != null) {
                final android.widget.ScrollView sv2 = rowsScrollView;
                sv2.post(() -> sv2.scrollTo(0, keepY));
            }
            refreshAdbStatus();
        }));
        return row;
    }

    /** 展开行：全局沉浸开关（二次确认逻辑在 globalImmersiveToggle 里） */
    private View buildGlobalImmersiveRow(int accent) {
        LinearLayout row = rowShell(R.drawable.ic_display, accent, "全局沉浸", "所有 App 隐藏系统栏（本助手除外）");
        Feature synthetic = new Feature("", "全局沉浸", "", R.color.ios_teal, R.drawable.ic_display, null,
                MOD_SYSTEM, globalImmersiveToggle);
        row.addView(buildPill(synthetic, accent));
        row.setContentDescription("全局沉浸");
        return row;
    }

    /** 行左侧图标块：实心强调色圆角方块 + 白色线条图标（参考图样式） */
    private View buildRowIcon(int iconRes, int accent) {
        FrameLayout tile = new FrameLayout(this);
        int size = dp(ROW_ICON_DP);
        tile.setLayoutParams(new LinearLayout.LayoutParams(size, size));
        if (accent == 0) accent = palette.accent;
        GradientDrawable gd = new GradientDrawable();
        gd.setCornerRadius(dp(ROW_ICON_RADIUS_DP));
        gd.setColor(accent);
        tile.setBackground(gd);
        ImageView iv = new ImageView(this);
        int glyph = Math.round(size * 0.54f);
        FrameLayout.LayoutParams glp = new FrameLayout.LayoutParams(glyph, glyph);
        glp.gravity = Gravity.CENTER;
        iv.setLayoutParams(glp);
        iv.setImageResource(iconRes);
        // 图标本身是白色线条矢量，这里再显式染白，保证放在彩色块上是纯白
        iv.setColorFilter(0xFFFFFFFF);
        tile.addView(iv);
        return tile;
    }

    /** 行少时把行高在 104~120dp 之间适当放大，尽量把容器撑满（首帧后再做，不阻塞） */
    private void stretchRows(final LinearLayout list) {
        list.post(() -> {
            int h = list.getHeight();
            if (h <= 0) return;
            int rows = 0, fixed = 0;
            for (int i = 0; i < list.getChildCount(); i++) {
                View c = list.getChildAt(i);
                if ("row".equals(c.getTag())) {
                    rows++;
                } else {
                    fixed += c.getMeasuredHeight();
                    if (c.getLayoutParams() instanceof LinearLayout.LayoutParams) {
                        fixed += ((LinearLayout.LayoutParams) c.getLayoutParams()).topMargin
                                + ((LinearLayout.LayoutParams) c.getLayoutParams()).bottomMargin;
                    }
                }
            }
            if (rows == 0) return;
            int per = (h - fixed) / rows;
            int target = Math.max(dp(ROW_MIN_DP), Math.min(per, dp(ROW_MAX_DP)));
            for (int i = 0; i < list.getChildCount(); i++) {
                View c = list.getChildAt(i);
                if ("row".equals(c.getTag())) c.setMinimumHeight(target);
            }
        });
    }

    /** 右侧内容容器：圆角 + 细描边 + 略亮于面板的半透明底（参考图里的圆角列表容器） */
    private GradientDrawable rowsContainerBg() {
        boolean night = palette.night;
        // insetGrouped: secondarySystemGroupedBackground, 10pt continuous radius, hairline
        GradientDrawable gd = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                night ? new int[]{0xFF1C1C1E, 0xFF1C1C1E} : new int[]{0xFFFFFFFF, 0xFFFFFFFF});
        gd.setCornerRadius(dp(26));
        gd.setStroke(Math.max(1, dp(1)), night ? 0xFF38383A : 0xFFC6C6C8);
        return gd;
    }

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

    /**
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

    /** 主题选择：先选款式，再选昼夜（跟随车机/锁定浅色/锁定深色），保存后 recreate 即时生效。 */
    private void showThemeDialog() {
        final String[] styles = {"浅色卡片", "深色夜驾", "玻璃侧栏"};
        final int[] picked = {ThemeManager.getStyle(this)};
        immersiveBuilder()
                .setTitle("选择主题")
                .setSingleChoiceItems(styles, picked[0], (d, which) -> picked[0] = which)
                .setPositiveButton("下一步", (d, which) -> showNightDialog(picked[0]))
                .setNegativeButton("取消", null)
                .show();
    }

    private void showNightDialog(final int style) {
        final String[] modes = {"跟随车机系统", "锁定浅色", "锁定深色"};
        final int[] picked = {ThemeManager.getNightMode(this)};
        immersiveBuilder()
                .setTitle("昼夜模式")
                .setSingleChoiceItems(modes, picked[0], (d, which) -> picked[0] = which)
                .setPositiveButton("应用", (d, which) -> {
                    ThemeManager.save(this, style, picked[0]);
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
        String state = enabled == 1 ? "开" : "关";
        String portText = port == null || port.isEmpty() ? "未设置" : port;
        if (tvHeaderStatus != null) {
            // 底部状态行右侧：纯文字，不是按钮；固定最小宽度保证可见
            tvHeaderStatus.setText("ADB · " + state);
            tvHeaderStatus.setContentDescription("ADB 调试：" + (enabled == 1 ? "已开启" : "已关闭")
                    + "，TCP 端口 " + portText);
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

    /** 每次回到首页时刷新全部胶囊开关和底部状态（沿用 refreshAdbStatus 的时机）。 */
    @Override
    protected void onResume() {
        super.onResume();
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
        String message = "adb_enabled = " + enabled + (enabled == 1 ? "（开启）" : "（关闭）")
                + "\nTCP 端口 = " + portText;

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
                                "❌ 写入未生效（当前 adb_enabled=" + now + "）",
                                Toast.LENGTH_LONG).show();
                    }
                    refreshAdbStatus();
                })
                .setNegativeButton("取消", null)
                .create();
        adbDialog.setOnShowListener(ignored -> adbDialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> {
            int current = AdbController.readAdbEnabled(this);
            String currentPort = AdbController.readTcpPort(this);
            adbDialog.setMessage("adb_enabled = " + current + (current == 1 ? "（开启）" : "（关闭）")
                    + "\nTCP 端口 = " + (currentPort == null || currentPort.isEmpty() ? "未设置" : currentPort));
            adbDialog.getButton(AlertDialog.BUTTON_POSITIVE).setText(current == 1 ? "关闭 ADB" : "打开 ADB");
            refreshAdbStatus();
        }));
        adbDialog.show();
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
                    if (on) {
                        BackKeyService.stop(this);
                        Toast.makeText(this, "返回键已关闭", Toast.LENGTH_SHORT).show();
                    } else {
                        BackKeyService.start(this);
                        Toast.makeText(this, "返回键已开启（屏幕右侧悬浮按钮）", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 按压水波纹反馈（车载触控确认感）。 */
    private void addRipple(View v) {
        android.util.TypedValue tv = new android.util.TypedValue();
        if (getTheme().resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, tv, true)) {
            v.setForeground(androidx.core.content.ContextCompat.getDrawable(this, tv.resourceId));
        }
        v.setClickable(true);
    }

    private float uiScale() {
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        float scale = Math.min(dm.widthPixels / (1920f * dm.density),
                dm.heightPixels / (1080f * dm.density));
        return Math.max(0.6f, Math.min(1.3f, scale));
    }
    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density * uiScale());
    }
}

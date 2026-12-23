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

    /** 一个功能入口 */
    private static class Feature {
        final String symbol;
        final String title;
        final String desc;
        final int colorRes;
        final int iconRes;
        final Runnable action;

        Feature(String symbol, String title, String desc, int colorRes, int iconRes, Runnable action) {
            this.symbol = symbol;
            this.iconRes = iconRes;
            this.title = title;
            this.desc = desc;
            this.colorRes = colorRes;
            this.action = action;
        }
    }

    private ThemeManager.Palette palette;
    private int sidebarFilter = 0; // 主题 C 左导航：0=概览 1=系统 2=应用 3=媒体 4=快捷 5=任务 6=设置

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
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

    private List<Feature> sysFeatures() {
        List<Feature> sys = new ArrayList<>();
        sys.add(new Feature("⚙", "ADB 开关", "开启或关闭 ADB 调试连接", R.color.ios_blue, R.drawable.ic_adb, this::showAdbDialog));
        sys.add(new Feature("⚒", "系统工具", "内存、清后台、动画速度", R.color.ios_teal, R.drawable.ic_tools, this::openTools));
        sys.add(new Feature("ⓘ", "系统信息", "设备与系统版本概览", R.color.ios_purple, R.drawable.ic_info, this::showSystemInfoDialog));
        sys.add(new Feature("♪", "媒体监听", "正在播放的歌名与进度", R.color.ios_orange, R.drawable.ic_media, this::openMedia));
        sys.add(new Feature("←", "悬浮返回键", "屏幕边缘悬浮返回按钮", R.color.ios_red, R.drawable.ic_back, this::showBackKeyDialog));
        sys.add(new Feature("☀", "显示调优", "沉浸、旋转、亮度、熄屏", R.color.ios_teal, R.drawable.ic_display, this::openDisplay));
        sys.add(new Feature("▧", "车机壁纸", "更换桌面壁纸与主题背景", R.color.ios_purple, R.drawable.ic_wallpaper, this::openWallpaper));
        sys.add(new Feature("☼", "日行灯", "通过车机服务开关日行灯", R.color.ios_orange, R.drawable.ic_drl, this::openDrl));
        sys.add(new Feature("▤", "文件管理", "局域网内网页浏览/传文件（PIN 保护）", R.color.ios_blue, R.drawable.ic_files, this::openFileManager));
        return sys;
    }

    private List<Feature> appFeatures() {
        List<Feature> apps = new ArrayList<>();
        apps.add(new Feature("▤", "应用管理", "安装、卸载与管理车机应用", R.color.ios_indigo, R.drawable.ic_apps, this::openApps));
        apps.add(new Feature("▣", "本地商店", "浏览本地应用包并安装", R.color.ios_green, R.drawable.ic_store, this::openStore));
        apps.add(new Feature("✔", "权限管理", "管理应用的系统权限", R.color.ios_indigo, R.drawable.ic_perms, this::openPermissions));
        apps.add(new Feature("⟳", "自启管理", "设置应用开机自启动", R.color.ios_orange, R.drawable.ic_autostart, this::openAutoStart));
        apps.add(new Feature("✕", "后台管理", "查看与清理后台进程", R.color.ios_teal, R.drawable.ic_taskmgr, this::openTaskMgr));
        return apps;
    }

    private List<Feature> taskFeatures() {
        List<Feature> tasks = new ArrayList<>();
        tasks.add(new Feature("↻", "开机任务", "自定义开机自动执行任务", R.color.ios_orange, R.drawable.ic_boottask, this::openBootTask));
        tasks.add(new Feature(">_", "Shell 终端", "进入系统 Shell 命令终端", R.color.ios_gray, R.drawable.ic_shell, this::openShell));
        return tasks;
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

    /** Fixed glass rail + independently scrollable feature area; no outer ScrollView. */
    private void buildSidebar(LinearLayout container) {
        container.setOrientation(LinearLayout.HORIZONTAL);
        final boolean night = palette.night;
        LinearLayout nav = new LinearLayout(this);
        nav.setOrientation(LinearLayout.VERTICAL);
        nav.setBackground(glassSurface(false));
        nav.setPadding(dp(12), dp(18), dp(12), dp(10));
        int widthDp = getResources().getConfiguration().screenWidthDp;
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(dp(widthDp < 1000 ? 218 : 258), -1);
        nlp.rightMargin = dp(16);
        container.addView(nav, nlp);

        TextView brand = glassText("Aion Assistant", 21, true);
        brand.setPadding(dp(10), 0, 0, dp(4));
        nav.addView(brand);
        TextView caption = glassText("车机控制中心", 13, false);
        caption.setPadding(dp(10), 0, 0, dp(18));
        nav.addView(caption);
        TextView moduleLabel = glassText("模块", 12, false);
        moduleLabel.setPadding(dp(12), 0, 0, dp(6));
        nav.addView(moduleLabel);

        String[] navTitles = {"⌂  概览", "⚙  系统控制", "▤  应用管理", "♫  媒体与壁纸", "✦  快捷操作", ">_  任务与终端", "☷  设置"};
        String[] descriptions = {"设备与系统信息，一眼掌握。", "连接、显示与系统级控制。", "管理应用安装与后台运行。",
                "媒体状态与车机外观个性化。", "便捷访问本地文件与共享服务。", "开机自动化与高级诊断工具。", "权限、自启与助手外观偏好。"};
        // Short landscape windows may scroll the module list, never the whole homepage.
        android.widget.ScrollView navScroll = new android.widget.ScrollView(this);
        navScroll.setVerticalScrollBarEnabled(false);
        LinearLayout navItems = new LinearLayout(this);
        navItems.setOrientation(LinearLayout.VERTICAL);
        navScroll.addView(navItems, new android.widget.ScrollView.LayoutParams(-1, -2));
        nav.addView(navScroll, new LinearLayout.LayoutParams(-1, 0, 1f));
        for (int i = 0; i < navTitles.length; i++) {
            final int idx = i;
            TextView item = glassText(navTitles[i], 16, idx == sidebarFilter);
            item.setGravity(Gravity.CENTER_VERTICAL);
            item.setPadding(dp(13), 0, dp(8), 0);
            if (idx == sidebarFilter) {
                item.setBackground(glassSurface(true));
                item.setTextColor(palette.text);
            }
            item.setSelected(idx == sidebarFilter);
            item.setContentDescription(navTitles[i].substring(navTitles[i].indexOf(' ') + 1).trim());
            addRipple(item);
            item.setOnClickListener(v -> { sidebarFilter = idx; buildSections(); refreshAdbStatus(); });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, dp(48));
            lp.bottomMargin = dp(4);
            navItems.addView(item, lp);
        }
        View navLine = new View(this);
        navLine.setBackgroundColor(night ? 0x1FFFFFFF : 0x220F253C);
        nav.addView(navLine, new LinearLayout.LayoutParams(-1, dp(1)));
        LinearLayout navigation = new LinearLayout(this);
        navigation.setOrientation(LinearLayout.HORIZONTAL);
        TextView back = glassButton("返回", this::onBackPressed);
        TextView home = glassButton("车机主页", this::goHome);
        navigation.addView(back, new LinearLayout.LayoutParams(0, dp(48), 1));
        navigation.addView(home, new LinearLayout.LayoutParams(0, dp(48), 1));
        nav.addView(navigation);

        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackground(glassSurface(false));
        panel.setPadding(dp(24), dp(20), dp(24), dp(12));
        container.addView(panel, new LinearLayout.LayoutParams(0, -1, 1));
        TextView crumb = glassText("控制中心  /  " + navTitles[sidebarFilter].substring(navTitles[sidebarFilter].indexOf(' ') + 1).trim(), 12, false);
        panel.addView(crumb);
        LinearLayout headingRow = new LinearLayout(this);
        headingRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView heading = glassText(navTitles[sidebarFilter].substring(navTitles[sidebarFilter].indexOf(' ') + 1).trim(), 28, true);
        headingRow.addView(heading, new LinearLayout.LayoutParams(0, -2, 1));
        TextView theme = glassButton("主题  ⌄", this::showThemeDialog);
        headingRow.addView(theme, new LinearLayout.LayoutParams(dp(86), dp(48)));
        panel.addView(headingRow);
        TextView lead = glassText(descriptions[sidebarFilter], 14, false);
        lead.setPadding(0, dp(4), 0, dp(16));
        panel.addView(lead);
        View divider = new View(this);
        divider.setBackgroundColor(night ? 0x1FFFFFFF : 0x220F253C);
        panel.addView(divider, new LinearLayout.LayoutParams(-1, dp(1)));
        LinearLayout rows = new LinearLayout(this);
        rows.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams rowsLp = new LinearLayout.LayoutParams(-1, 0, 1f);
        rowsLp.topMargin = dp(14);
        android.widget.ScrollView rowsScroll = new android.widget.ScrollView(this);
        rowsScroll.setFillViewport(false);
        rowsScroll.setClipToPadding(false);
        rowsScroll.setPadding(0, 0, 0, dp(8));
        rowsScroll.addView(rows, new android.widget.ScrollView.LayoutParams(-1, -2));
        panel.addView(rowsScroll, rowsLp);
        List<Feature> sys = sysFeatures(), apps = appFeatures(), tasks = taskFeatures();
        if (sidebarFilter == 0) addMatching(rows, sys, "系统信息");
        if (sidebarFilter == 1) { addMatching(rows, sys, "ADB 开关", "系统工具", "显示调优", "日行灯", "悬浮返回键"); }
        if (sidebarFilter == 2) addMatching(rows, apps, "应用管理", "本地商店", "后台管理");
        if (sidebarFilter == 3) addMatching(rows, sys, "媒体监听", "车机壁纸");
        if (sidebarFilter == 4) addMatching(rows, sys, "文件管理");
        if (sidebarFilter == 5) addListRows(rows, tasks);
        if (sidebarFilter == 6) addMatching(rows, apps, "权限管理", "自启管理");
        View footerLine = new View(this);
        footerLine.setBackgroundColor(night ? 0x1FFFFFFF : 0x220F253C);
        panel.addView(footerLine, new LinearLayout.LayoutParams(-1, dp(1)));
        LinearLayout footer = new LinearLayout(this);
        footer.setGravity(Gravity.CENTER_VERTICAL);
        TextView summary = glassText(rows.getChildCount() + " 项功能 · " + com.aion.assistant.BuildConfig.VERSION_NAME, 12, false);
        footer.addView(summary, new LinearLayout.LayoutParams(0, -2, 1));
        tvHeaderStatus = glassButton("ADB · 读取中", this::showAdbDialog);
        tvHeaderStatus.setId(R.id.tv_header_status);
        footer.addView(tvHeaderStatus, new LinearLayout.LayoutParams(-2, dp(48)));
        panel.addView(footer);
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

    private void addMatching(LinearLayout target, List<Feature> source, String... titles) {
        List<Feature> selected = new ArrayList<>();
        for (Feature feature : source) for (String title : titles) if (feature.title.equals(title)) selected.add(feature);
        addListRows(target, selected);
    }

    private void addListRows(LinearLayout list, List<Feature> features) {
        for (Feature f : features) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setBackground(glassSurface(true));
            row.setPadding(dp(18), dp(12), dp(18), dp(12));
            row.setMinimumHeight(dp(80));
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            rlp.bottomMargin = dp(8);
            row.setLayoutParams(rlp);

            View icon = buildIcon(f, 48, 22f);
            row.addView(icon);

            LinearLayout texts = new LinearLayout(this);
            texts.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            tlp.leftMargin = dp(16);
            texts.setLayoutParams(tlp);
            TextView title = new TextView(this);
            title.setText(f.title);
            title.setTextSize(19f);
            title.setTypeface(null, Typeface.BOLD);
            title.setTextColor(palette.text);
            texts.addView(title);
            TextView desc = new TextView(this);
            desc.setText(f.desc);
            desc.setTextSize(15f);
            desc.setTextColor(palette.sub);
            texts.addView(desc);
            row.addView(texts);

            TextView arrow = new TextView(this);
            arrow.setText("›");
            arrow.setTextSize(22f);
            arrow.setTextColor(palette.sub);
            row.addView(arrow);

            addRipple(row);
            row.setOnClickListener(v -> f.action.run());
            list.addView(row);
        }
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
            tvHeaderStatus.setText("ADB · " + state);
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

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}

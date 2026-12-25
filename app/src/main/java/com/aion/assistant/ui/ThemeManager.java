package com.aion.assistant.ui;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.core.content.ContextCompat;

import com.aion.assistant.R;
import com.aion.assistant.daynight.DayNightController;

/**
 * 三主题 × 昼夜配色。
 * 主题：0=浅色卡片(A) 1=深色夜驾(B) 2=侧栏列表(C)；昼夜：0=跟随车机 1=锁定浅色 2=锁定深色。
 * 主人拍板（2026-12-22）：默认深色夜驾柔和版，浅色保留雾蓝灰作可选（锁定浅色）。
 * 跟随车机复用 DayNightController.isSystemNight（uiMode/ui_night_mode）。
 */
public final class ThemeManager {

    public static final int STYLE_CARD = 0;
    public static final int STYLE_NIGHT = 1;
    public static final int STYLE_SIDEBAR = 2;

    public static final int NIGHT_AUTO = 0;
    public static final int NIGHT_LIGHT = 1;
    public static final int NIGHT_DARK = 2;

    private static final String PREFS = "theme_prefs";
    private static final String KEY_STYLE = "theme_style";
    private static final String KEY_NIGHT = "night_mode";
    private static final String KEY_DARK_DEFAULT_V1 = "dark_default_v1";

    /** 一套配色（ARGB int）。 */
    public static final class Palette {
        public final int bg, bg2, card, text, sub, divider, accent;
        public final boolean night;

        Palette(int bg, int card, int text, int sub, int divider, int accent, boolean night) {
            this(bg, bg, card, text, sub, divider, accent, night);
        }

        Palette(int bg, int bg2, int card, int text, int sub, int divider, int accent, boolean night) {
            this.bg = bg; this.bg2 = bg2; this.card = card; this.text = text; this.sub = sub;
            this.divider = divider; this.accent = accent; this.night = night;
        }
    }

    // 浅色配色已固定雾蓝灰（主人选深色为默认，浅色留雾蓝灰可选）：
    // 弃纯白大面积底、卡片与底低对比、语义色降饱和、文字用柔和深灰不用纯黑。
    public static final int VARIANT_WARM = 0;
    public static final int VARIANT_MIST = 1;
    public static final int VARIANT_CELADON = 2;
    private static final String KEY_VARIANT = "palette_variant";

    private static final Palette[] SOFT_DAY = {
            // 暖灰米白：米色底渐变 + 奶油卡 + 陶土灰文字
            new Palette(0xFFEDE7DC, 0xFFE2D9C9, 0xFFF6F1E7, 0xFF3D382F, 0xFF8C8272, 0xFFDCD2BF, 0xFF6E93B8, false),
            // 雾蓝灰：雾蓝底渐变 + 冰灰卡 + 石板灰文字
            new Palette(0xFFDCE6EF, 0xFFCBDCEA, 0xFFEDF3F8, 0xFF2E3A45, 0xFF7C8B99, 0xFFC4D4E2, 0xFF5E8FC4, false),
            // 青瓷绿灰：青瓷底渐变 + 浅瓷卡 + 墨绿灰文字
            new Palette(0xFFE1EAE0, 0xFFCFDFD2, 0xFFF0F5EE, 0xFF33413A, 0xFF7E8F85, 0xFFC7D8C9, 0xFF5F9A8A, false),
    };

    // 图标语义色（降饱和版），顺序与 ICON_KEYS 对应：蓝/青/紫/橙/红/绿/靛/灰
    private static final int[][] SOFT_ICONS = {
            {0xFF6E93B8, 0xFF6FA8A0, 0xFF9A86B8, 0xFFD29A5B, 0xFFC97A72, 0xFF7FA87C, 0xFF7C84B8, 0xFF9A958C},
            {0xFF5E8FC4, 0xFF5FA8B8, 0xFF8B8FC4, 0xFFD2A05E, 0xFFC97E7E, 0xFF6FA88E, 0xFF6E7FC0, 0xFF8B99A8},
            {0xFF5F96B0, 0xFF5FA294, 0xFF9488B0, 0xFFC99A5E, 0xFFC47E72, 0xFF6FA87E, 0xFF75849E, 0xFF8E9A90},
    };

    // 悬浮球渐变（与各方案色温统一，仍保持实心醒目）
    private static final int[][] SOFT_ORB = {
            {0xFF7FA3C4, 0xFF4E739E},
            {0xFF6FA3D8, 0xFF4678AC},
            {0xFF6AA894, 0xFF477A68},
    };

    // ---- 首页模块强调色（集中定义，只用于默认的「玻璃侧栏」样式）----
    // 顺序与首页 7 个模块一致：概览 / 系统控制 / 应用管理 / 媒体与壁纸 / 快捷操作 / 任务与终端 / 设置。
    // 全部在深色卡片底（#171A1F ~ #22262E）上对比度 ≥ 5.6:1，满足 WCAG AA。
    // 已保存的主题偏好 0/1/2 不受影响：只有样式为 STYLE_SIDEBAR 时才读取这张表。
    public static final int[] MODULE_ACCENTS = {
            0xFF22D3EE, // 概览：青
            0xFFFB923C, // 系统控制：橙
            0xFF4ADE80, // 应用管理：绿
            0xFFC084FC, // 媒体与壁纸：紫
            0xFFFB7185, // 快捷操作：粉
            0xFF2DD4BF, // 任务与终端：蓝绿
            0xFFFACC15, // 设置：金黄
    };
    /** 选中态图标在实心强调色上的颜色（深色，保证清晰） */
    public static final int ACCENT_ON_COLOR = 0xFF10141A;

    /** 首页模块强调色；非侧栏样式时返回 0 表示“沿用旧配色，不引入新色”。 */
    public static int moduleAccent(Context c, int moduleIndex) {
        if (moduleIndex < 0 || moduleIndex >= MODULE_ACCENTS.length) return 0;
        if (getStyle(c) != STYLE_SIDEBAR) return 0;
        return MODULE_ACCENTS[moduleIndex];
    }

    public static int getVariant(Context c) {
        return VARIANT_MIST;
    }

    /** 图标底色：浅色昼间用降饱和版，夜间保持原色（深底上需要亮度）。 */
    public static int iconColor(Context c, int colorRes) {
        if (isNight(c)) {
            // 夜间也降饱和（与灰蓝混合），避免深底上图标刺眼
            return androidx.core.graphics.ColorUtils.blendARGB(
                    ContextCompat.getColor(c, colorRes), 0xFF5A6B80, 0.42f);
        }
        int idx;
        if (colorRes == R.color.ios_blue) idx = 0;
        else if (colorRes == R.color.ios_teal) idx = 1;
        else if (colorRes == R.color.ios_purple) idx = 2;
        else if (colorRes == R.color.ios_orange) idx = 3;
        else if (colorRes == R.color.ios_red) idx = 4;
        else if (colorRes == R.color.ios_green) idx = 5;
        else if (colorRes == R.color.ios_indigo) idx = 6;
        else if (colorRes == R.color.ios_gray) idx = 7;
        else return ContextCompat.getColor(c, colorRes);
        return SOFT_ICONS[getVariant(c)][idx];
    }

    /** 悬浮球渐变色 {top, bottom}；夜间用更亮一档保证醒目。 */
    public static int[] orbColors(Context c) {
        int[] base = SOFT_ORB[getVariant(c)];
        if (!isNight(c)) return base;
        return new int[]{0xFF7FB2E0, 0xFF3E6FA8};
    }

    // Gnoix 单一主题：瓷白晨雾（浅）/ 深墨曜石（深）
    public static final Palette GNOIX_LIGHT = new Palette(0xFFF5F6FA, 0xFFFFFFFF, 0xFF0F1729, 0x940F1729, 0x110F1729, 0xFF007AFF, false);
    public static final Palette GNOIX_DARK = new Palette(0xFF0C0C10, 0xFF181A20, 0xFFFFFFFF, 0x99EBEBF5, 0x16FFFFFF, 0xFF0A84FF, true);

    // [style][0=昼,1=夜]（旧主题保留常量仅为兼容旧代码，已不再使用）
    private static final Palette[][] PALETTES = {
            { // A 浅色卡片
                    new Palette(0xFFF2F2F7, 0xFFFFFFFF, 0xFF1C1C1E, 0xFF8E8E93, 0xFFE5E5EA, 0xFF007AFF, false),
                    new Palette(0xFF0C1017, 0xFF121926, 0xFF171F2C, 0xFFEDF2F8, 0xFF93A3B8, 0xFF27334A, 0xFF6FB1E8, true)},
            { // B 深色夜驾（昼=亮蓝，夜=近黑发光）
                    new Palette(0xFF16233F, 0xFF1E2E52, 0xFFEAF2FF, 0xFF9FB6D8, 0xFF2E4A7A, 0xFF38BDF8, false),
                    new Palette(0xFF0A1220, 0xFF070D18, 0xFF12203A, 0xFFDCE8F5, 0xFF8FA8C8, 0xFF24406E, 0xFF5FB8D8, true)},
            { // C 侧栏列表
                    new Palette(0xFFF5F6F8, 0xFFFFFFFF, 0xFF1C1C1E, 0xFF8E8E93, 0xFFE8EAED, 0xFF007AFF, false),
                    new Palette(0xFF171A1F, 0xFF13161B, 0xFF22262E, 0xFFE8E6E1, 0xFF9AA4B2, 0xFF31363F, 0xFF6FA3D8, true)},
    };

    private ThemeManager() {}

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** 只保留 Gnoix 风格这一版主题（旧主题 0/1 已移除）。 */
    public static int getStyle(Context c) {
        return STYLE_SIDEBAR;
    }

    public static int getNightMode(Context c) {
        SharedPreferences sp = prefs(c);
        // 一次性迁移：主人拍板默认深色，老用户升级后也先切深色柔和版，
        // 之后可在主题设置里改回锁定浅色（雾蓝灰）/跟随车机，不再强制。
        if (!sp.getBoolean(KEY_DARK_DEFAULT_V1, false)) {
            sp.edit().putInt(KEY_NIGHT, NIGHT_DARK)
                    .putBoolean(KEY_DARK_DEFAULT_V1, true).apply();
            return NIGHT_DARK;
        }
        int m = sp.getInt(KEY_NIGHT, NIGHT_DARK);
        return (m >= 0 && m <= 2) ? m : NIGHT_DARK;
    }

    public static void save(Context c, int style, int nightMode) {
        saveNight(c, nightMode);
    }

    /** 保存昼夜模式：0=自动跟随车机 1=首选浅色 2=首选深色。 */
    public static void saveNight(Context c, int nightMode) {
        prefs(c).edit().putInt(KEY_STYLE, STYLE_SIDEBAR).putInt(KEY_NIGHT, nightMode).apply();
    }

    /** 当前是否夜间：锁定优先，否则跟车机系统。 */
    public static boolean isNight(Context c) {
        int m = getNightMode(c);
        if (m == NIGHT_LIGHT) return false;
        if (m == NIGHT_DARK) return true;
        return DayNightController.isSystemNight(c);
    }

    public static Palette palette(Context c) {
        return isNight(c) ? GNOIX_DARK : GNOIX_LIGHT;
    }

    /**
     * 其他页面换肤：递归把现有 ios_* 资源色换成当前配色，布局不动。
     * 文字：ios_text→text、ios_subtext→sub、ios_blue→accent；bg_card 类 GradientDrawable→card+divider 描边。
     */
    public static void recolor(Context c, View root) {
        if (root == null) return;
        Palette p = palette(c);
        root.setBackground(new GradientDrawable(
                GradientDrawable.Orientation.TL_BR, new int[]{p.bg, p.bg2}));
        recolorInner(c, root, p,
                ContextCompat.getColor(c, R.color.ios_text),
                ContextCompat.getColor(c, R.color.ios_subtext),
                ContextCompat.getColor(c, R.color.ios_blue));
    }

    /** 单行补换肤：列表滚动新绑定/回收的行用，不动行自身背景色设定之外的东西。 */
    public static void recolorRow(Context c, View row) {
        if (row == null) return;
        recolorInner(c, row, palette(c),
                ContextCompat.getColor(c, R.color.ios_text),
                ContextCompat.getColor(c, R.color.ios_subtext),
                ContextCompat.getColor(c, R.color.ios_blue));
    }

    private static void recolorInner(Context c, View v, Palette p, int cText, int cSub, int cBlue) {
        if (v instanceof TextView) {
            int cur = ((TextView) v).getCurrentTextColor();
            if (cur == cText) ((TextView) v).setTextColor(p.text);
            else if (cur == cSub) ((TextView) v).setTextColor(p.sub);
            else if (cur == cBlue) ((TextView) v).setTextColor(p.accent);
        }
        Drawable bg = v.getBackground();
        if (bg instanceof android.graphics.drawable.ColorDrawable) {
            int cur = ((android.graphics.drawable.ColorDrawable) bg).getColor();
            if (cur == ContextCompat.getColor(c, R.color.ios_bg)) v.setBackgroundColor(p.bg);
            else if (cur == ContextCompat.getColor(c, R.color.ios_card)) v.setBackgroundColor(p.card);
            else if (cur == ContextCompat.getColor(c, R.color.ios_divider)) v.setBackgroundColor(p.divider);
        } else if (bg instanceof GradientDrawable) {
            // 只换原本是 ios_card 的卡片底色，功能图标的彩色底不动
            android.content.res.ColorStateList colors = ((GradientDrawable) bg).getColor();
            int cur = colors == null ? 0 : colors.getDefaultColor();
            int stroke = Math.max(1, Math.round(c.getResources().getDisplayMetrics().density * 0.5f));
            if (cur == ContextCompat.getColor(c, R.color.ios_card)) {
                GradientDrawable gd = (GradientDrawable) bg.mutate();
                int top = androidx.core.graphics.ColorUtils.blendARGB(p.card, 0xFFFFFFFF,
                        p.night ? 0.045f : 0.35f);
                gd.setColors(new int[]{top, p.card});
                gd.setOrientation(GradientDrawable.Orientation.TL_BR);
                gd.setCornerRadius(c.getResources().getDisplayMetrics().density * 24);
                gd.setStroke(stroke, p.divider);
            } else if (cur == 0x1F007AFF) {
                // 底部导航胶囊（bg_nav_pill 写死浅蓝）：换当前配色 accent 半透明底+描边，色温统一
                GradientDrawable gd = (GradientDrawable) bg.mutate();
                gd.setColor((p.accent & 0x00FFFFFF) | 0x2E000000);
                gd.setStroke(stroke, (p.accent & 0x00FFFFFF) | 0x55000000);
            }
        }
        // 按钮/进度条等写死 ios_blue 的 tint 跟随 accent（深色下不再刺眼浅蓝）
        if (v.getBackgroundTintList() != null
                && v.getBackgroundTintList().getDefaultColor() == cBlue) {
            v.setBackgroundTintList(android.content.res.ColorStateList.valueOf(p.accent));
        }
        if (v instanceof android.widget.ProgressBar) {
            android.widget.ProgressBar pb = (android.widget.ProgressBar) v;
            if (pb.getProgressTintList() != null
                    && pb.getProgressTintList().getDefaultColor() == cBlue) {
                pb.setProgressTintList(android.content.res.ColorStateList.valueOf(p.accent));
            }
            if (pb.getProgressBackgroundTintList() == null) {
                pb.setProgressBackgroundTintList(
                        android.content.res.ColorStateList.valueOf(p.divider));
            }
        }
        if (v instanceof android.widget.SeekBar) {
            android.widget.SeekBar sb = (android.widget.SeekBar) v;
            if (sb.getThumbTintList() != null
                    && sb.getThumbTintList().getDefaultColor() == cBlue) {
                sb.setThumbTintList(android.content.res.ColorStateList.valueOf(p.accent));
            }
        }
        if (v instanceof androidx.appcompat.widget.SwitchCompat) {
            androidx.appcompat.widget.SwitchCompat sw =
                    (androidx.appcompat.widget.SwitchCompat) v;
            int[][] states = {{android.R.attr.state_checked}, {}};
            sw.setThumbTintList(new android.content.res.ColorStateList(states,
                    new int[]{0xFFFFFFFF, 0xFFFFFFFF}));
            sw.setTrackTintList(new android.content.res.ColorStateList(states,
                    new int[]{p.accent, (p.divider & 0x00FFFFFF) | 0xCC000000}));
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                recolorInner(c, g.getChildAt(i), p, cText, cSub, cBlue);
            }
        }
    }
}

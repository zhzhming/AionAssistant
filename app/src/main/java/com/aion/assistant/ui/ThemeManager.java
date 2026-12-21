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

    /** 一套配色（ARGB int）。 */
    public static final class Palette {
        public final int bg, card, text, sub, divider, accent;
        public final boolean night;

        Palette(int bg, int card, int text, int sub, int divider, int accent, boolean night) {
            this.bg = bg; this.card = card; this.text = text; this.sub = sub;
            this.divider = divider; this.accent = accent; this.night = night;
        }
    }

    // [style][0=昼,1=夜]
    private static final Palette[][] PALETTES = {
            { // A 浅色卡片
                    new Palette(0xFFF2F2F7, 0xFFFFFFFF, 0xFF1C1C1E, 0xFF8E8E93, 0xFFE5E5EA, 0xFF007AFF, false),
                    new Palette(0xFF101418, 0xFF1C2128, 0xFFF2F4F7, 0xFF9AA4B2, 0xFF2C333D, 0xFF0A84FF, true)},
            { // B 深色夜驾（昼=亮蓝，夜=近黑发光）
                    new Palette(0xFF16233F, 0xFF1E2E52, 0xFFEAF2FF, 0xFF9FB6D8, 0xFF2E4A7A, 0xFF38BDF8, false),
                    new Palette(0xFF050914, 0xFF0B1526, 0xFFEAF2FF, 0xFF8FA8C8, 0xFF1D3A66, 0xFF22D3EE, true)},
            { // C 侧栏列表
                    new Palette(0xFFF5F6F8, 0xFFFFFFFF, 0xFF1C1C1E, 0xFF8E8E93, 0xFFE8EAED, 0xFF007AFF, false),
                    new Palette(0xFF111318, 0xFF1B1E24, 0xFFF2F4F7, 0xFF9AA4B2, 0xFF2A2E36, 0xFF0A84FF, true)},
    };

    private ThemeManager() {}

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static int getStyle(Context c) {
        int s = prefs(c).getInt(KEY_STYLE, STYLE_CARD);
        return (s >= 0 && s <= 2) ? s : STYLE_CARD;
    }

    public static int getNightMode(Context c) {
        int m = prefs(c).getInt(KEY_NIGHT, NIGHT_AUTO);
        return (m >= 0 && m <= 2) ? m : NIGHT_AUTO;
    }

    public static void save(Context c, int style, int nightMode) {
        prefs(c).edit().putInt(KEY_STYLE, style).putInt(KEY_NIGHT, nightMode).apply();
    }

    /** 当前是否夜间：锁定优先，否则跟车机系统。 */
    public static boolean isNight(Context c) {
        int m = getNightMode(c);
        if (m == NIGHT_LIGHT) return false;
        if (m == NIGHT_DARK) return true;
        return DayNightController.isSystemNight(c);
    }

    public static Palette palette(Context c) {
        return PALETTES[getStyle(c)][isNight(c) ? 1 : 0];
    }

    /**
     * 其他页面换肤：递归把现有 ios_* 资源色换成当前配色，布局不动。
     * 文字：ios_text→text、ios_subtext→sub、ios_blue→accent；bg_card 类 GradientDrawable→card+divider 描边。
     */
    public static void recolor(Context c, View root) {
        if (root == null) return;
        Palette p = palette(c);
        root.setBackgroundColor(p.bg);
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
            if (cur == ContextCompat.getColor(c, R.color.ios_card)) {
                GradientDrawable gd = (GradientDrawable) bg.mutate();
                gd.setColor(p.card);
                int stroke = Math.max(1, Math.round(c.getResources().getDisplayMetrics().density * 0.5f));
                gd.setStroke(stroke, p.divider);
            }
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                recolorInner(c, g.getChildAt(i), p, cText, cSub, cBlue);
            }
        }
    }
}

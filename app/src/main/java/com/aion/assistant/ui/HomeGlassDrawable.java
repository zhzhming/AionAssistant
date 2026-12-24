package com.aion.assistant.ui;

import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;

/** Homepage only: pre-softened light pools, no blur, bitmap or animation on API 27. */
final class HomeGlassDrawable extends Drawable {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final boolean night;
    private Shader base;
    private final Shader[] pools = new Shader[4];
    private int opacity = 255;

    HomeGlassDrawable(boolean night) { this.night = night; }

    @Override protected void onBoundsChange(Rect b) {
        if (b.isEmpty()) return;
        // 夜间底色：深蓝 → 藏青（比旧版更蓝，贴近参考图）；日间配色保持原样
        base = new LinearGradient(b.left, b.top, b.right, b.bottom,
                night ? new int[]{0xFF000000, 0xFF0A0A0C, 0xFF101014}
                        : new int[]{0xFFF2F2F7, 0xFFF2F2F7, 0xFFECECF1},
                null, Shader.TileMode.CLAMP);
        float[][] positions = {{.12f, .24f, .60f, .80f}, {.88f, .30f, .62f, .88f},
                {.20f, .97f, .58f, .66f}, {.91f, .95f, .55f, .68f}};
        // 夜间：四组鲜明的青 / 靛紫 / 橙 / 蓝光斑，中心不透明度 0xCC / 0xB2 / 0x8C / 0x99，
        // 边缘渐隐到透明，所以有色彩变化但不影响文字阅读。日间配色保持原样。
        int[] colors = night ? new int[]{0x330A84FF, 0x2E5E5CE6, 0x24FF9F0A, 0x2630D158}
                : new int[]{0x1F007AFF, 0x1A5856D6, 0x14FF9500, 0x1434C759};
        for (int i = 0; i < pools.length; i++) {
            int rgb = colors[i] & 0x00FFFFFF;
            int middle = ((colors[i] >>> 24) / 3 << 24) | rgb;
            pools[i] = new RadialGradient(0, 0, 1,
                    new int[]{colors[i], middle, rgb}, new float[]{0, .48f, 1}, Shader.TileMode.CLAMP);
            Matrix m = new Matrix();
            m.setScale(b.width() * positions[i][2], b.height() * positions[i][3]);
            m.postTranslate(b.left + b.width() * positions[i][0], b.top + b.height() * positions[i][1]);
            pools[i].setLocalMatrix(m);
        }
    }

    @Override public void draw(Canvas canvas) {
        if (base == null) return;
        paint.setAlpha(opacity);
        paint.setShader(base);
        canvas.drawRect(getBounds(), paint);
        for (Shader pool : pools) {
            paint.setShader(pool);
            canvas.drawRect(getBounds(), paint);
        }
    }

    /** Alpha is deliberately retained: the multicolor backdrop remains visible through panels. */
    static GradientDrawable surface(float density, boolean night, boolean subtle) {
        // Apple material: regularMaterial approx — translucent grouped surface + hairline separator.
        int[] colors = night
                ? (subtle ? new int[]{0x3D3A3A3C, 0x2E2C2C2E} : new int[]{0xE61C1C1E, 0xD91C1C1E})
                : (subtle ? new int[]{0x99FFFFFF, 0x73FFFFFF} : new int[]{0xF2FFFFFF, 0xE6FFFFFF});
        GradientDrawable d = new GradientDrawable(GradientDrawable.Orientation.TL_BR, colors);
        d.setCornerRadius(density * (subtle ? 12 : 20)); // continuous-corner approx
        d.setStroke(Math.max(1, Math.round(density * .5f)), night ? 0xFF38383A : 0xFFC6C6C8);
        return d;
    }

    @Override public void setAlpha(int alpha) { opacity = alpha; invalidateSelf(); }
    @Override public void setColorFilter(ColorFilter filter) { paint.setColorFilter(filter); invalidateSelf(); }
    @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
}

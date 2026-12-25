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
        // Gnoix 画布：浅色瓷白晨雾 #F5F6FA / 深色深墨曜石 #0C0C10，只保留顶部一处蓝色环境光
        base = new LinearGradient(b.left, b.top, b.right, b.bottom,
                night ? new int[]{0xFF0C0C10, 0xFF0C0C10} : new int[]{0xFFF5F6FA, 0xFFF5F6FA},
                null, Shader.TileMode.CLAMP);
        int tint = night ? 0x290A84FF : 0x1A0A84FF;   // 16% / 10% 蓝
        int mid = night ? 0x0D0A84FF : 0x080A84FF;
        pools[0] = new RadialGradient(0, 0, 1,
                new int[]{tint, mid, 0x000A84FF}, new float[]{0f, .45f, 1f}, Shader.TileMode.CLAMP);
        Matrix m = new Matrix();
        m.setScale(b.width() * .47f, b.height() * .52f);
        m.postTranslate(b.left + b.width() * .28f, b.top - b.height() * .05f);
        pools[0].setLocalMatrix(m);
        for (int i = 1; i < pools.length; i++) pools[i] = null;
    }

    @Override public void draw(Canvas canvas) {
        if (base == null) return;
        paint.setAlpha(opacity);
        paint.setShader(base);
        canvas.drawRect(getBounds(), paint);
        if (pools[0] != null) {
            paint.setShader(pools[0]);
            canvas.drawRect(getBounds(), paint);
        }
    }

    /** Alpha is deliberately retained: the multicolor backdrop remains visible through panels. */
    static GradientDrawable surface(float density, boolean night, boolean subtle) {
        int[] colors = night
                ? (subtle ? new int[]{0x2845526A, 0x18303950} : new int[]{0xAD202A3B, 0x99141927})
                : (subtle ? new int[]{0x60FFFFFF, 0x30EFF4FA} : new int[]{0xB8F5F8FC, 0xA3EAF0F7});
        GradientDrawable d = new GradientDrawable(GradientDrawable.Orientation.TL_BR, colors);
        d.setCornerRadius(density * (subtle ? 17 : 28));
        d.setStroke(Math.max(1, Math.round(density * .75f)), night ? 0x25FFFFFF : 0x70FFFFFF);
        return d;
    }

    @Override public void setAlpha(int alpha) { opacity = alpha; invalidateSelf(); }
    @Override public void setColorFilter(ColorFilter filter) { paint.setColorFilter(filter); invalidateSelf(); }
    @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
}

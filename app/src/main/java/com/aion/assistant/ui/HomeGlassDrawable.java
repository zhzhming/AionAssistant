package com.aion.assistant.ui;

import android.graphics.Canvas;
import android.graphics.ColorFilter;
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
    private final Rect glowBounds = new Rect();
    private final Paint base = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glow = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final int baseColor;

    HomeGlassDrawable(boolean night) {
        baseColor = night ? 0xFF0C0C10 : 0xFFF5F6FA;
        int tint = night ? 0x290A84FF : 0x1A0A84FF;
        int mid = night ? 0x0D0A84FF : 0x080A84FF;
        glow.setShader(new RadialGradient(0, 0, 1,
                new int[]{tint, mid, 0x000A84FF}, new float[]{0f, .45f, 1f}, Shader.TileMode.CLAMP));
    }

    @Override protected void onBoundsChange(Rect b) {
        if (b.isEmpty()) return;
        // A flat Paint rounds differently at partial alpha on API 27.
        base.setShader(new android.graphics.LinearGradient(b.left, b.top, b.right, b.bottom,
                new int[]{baseColor, baseColor}, null, Shader.TileMode.CLAMP));
        float rx = b.width() * .47f, ry = b.height() * .52f;
        float cx = b.left + b.width() * .28f, cy = b.top - b.height() * .05f;
        Matrix m = new Matrix();
        m.setScale(rx, ry);
        m.postTranslate(cx, cy);
        glow.getShader().setLocalMatrix(m);
        // The ellipse extends past the top and left. Round out and keep a one-pixel guard.
        glowBounds.set(b.left, b.top, Math.min(b.right, (int) Math.ceil(cx + rx) + 1),
                Math.min(b.bottom, (int) Math.ceil(cy + ry) + 1));
    }

    @Override public void draw(Canvas canvas) {
        Rect b = getBounds();
        if (b.isEmpty()) return;
        canvas.drawRect(b, base);
        // A color filter can make transparent CLAMP pixels visible.
        canvas.drawRect(glow.getColorFilter() == null ? glowBounds : b, glow);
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

    @Override public void setAlpha(int alpha) {
        base.setAlpha(alpha);
        glow.setAlpha(alpha);
        invalidateSelf();
    }
    @Override public void setColorFilter(ColorFilter filter) {
        base.setColorFilter(filter);
        glow.setColorFilter(filter);
        invalidateSelf();
    }
    @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
}

package com.aion.assistant.ui;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import java.util.Arrays;

/** Compare real API 27 software draws, not frame time or GPU fragment counts. */
public final class GlassCheck {
    private static final class Recorder extends Canvas {
        int calls, glowArea;
        Recorder(Bitmap b) { super(b); }
        @Override public void drawRect(Rect r, android.graphics.Paint paint) {
            if (++calls == 2) glowArea = r.width() * r.height();
            super.drawRect(r, paint);
        }
    }

    private static int render(Drawable d, Rect bounds, int alpha, Bitmap bitmap, int[] out) {
        bitmap.eraseColor(alpha == 127 ? 0x00000000 : 0xff634725);
        Recorder canvas = new Recorder(bitmap);
        d.setBounds(bounds);
        d.setAlpha(alpha);
        d.draw(canvas);
        int w = bitmap.getWidth(), h = bitmap.getHeight();
        bitmap.getPixels(out, 0, w, 0, 0, w, h);
        if (canvas.calls != (bounds.isEmpty() && !(d instanceof ReferenceGlass) ? 0 : 2)) throw new AssertionError("calls=" + canvas.calls);
        return canvas.glowArea;
    }

    public static void main(String[] args) {
        int cases = 0;
        for (boolean night : new boolean[]{false, true}) {
            Drawable before = new ReferenceGlass(night), after = new HomeGlassDrawable(night);
            for (Rect r : new Rect[]{new Rect(0,0,1920,1080), new Rect(13,9,1293,729),
                    new Rect(3,5,704,1266), new Rect(1,2,1,3), new Rect(1,3,2,4),
                    new Rect(-9,-7,814,320), new Rect(0,0,1920,720)}) {
                Bitmap b = Bitmap.createBitmap(r.right+1, r.bottom+1, Bitmap.Config.ARGB_8888);
                int[] oldPixels = new int[b.getWidth()*b.getHeight()];
                int[] newPixels = new int[oldPixels.length];
                for (int alpha : new int[]{255,127,0,191}) {
                    // SRC makes even transparent shader pixels visible; the filter must fall back.
                    android.graphics.ColorFilter filter = alpha == 191 ? new android.graphics.PorterDuffColorFilter(
                            0x60123456, android.graphics.PorterDuff.Mode.SRC) : null;
                    before.setColorFilter(filter);
                    after.setColorFilter(filter);
                    int oldArea = render(before, r, alpha, b, oldPixels);
                    int newArea = render(after, r, alpha, b, newPixels);
                    if (!Arrays.equals(oldPixels, newPixels)) {
                        int diff = 0, first = -1;
                        for (int i=0; i<oldPixels.length; i++) if (oldPixels[i] != newPixels[i]) {
                            if (first == -1) first = i;
                            diff++;
                        }
                        throw new AssertionError(r+" night="+night+" alpha="+alpha+" diff="+diff+" first="+first+" "+Integer.toHexString(oldPixels[first])+" vs "+Integer.toHexString(newPixels[first]));
                    }
                    if (oldArea != r.width()*r.height() || newArea > oldArea ||
                            (filter != null && newArea != oldArea) ||
                            (filter == null && r.width() >= 700 && newArea > oldArea * .36)) throw new AssertionError("area");
                    if (alpha == 255 && !night) System.out.println(r+" glow old="+oldArea+" new="+newArea);
                    cases++;
                }
                b.recycle();
            }
        }
        System.out.println("PASS API27 software pixel comparison: "+cases+" cases");
    }
}

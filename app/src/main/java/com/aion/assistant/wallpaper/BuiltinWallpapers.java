package com.aion.assistant.wallpaper;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Shader;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.util.Random;

/**
 * 内置无版权壁纸生成器（纯代码绘制，零网络、零第三方素材）。
 *
 * <p>6 种风格全部用 {@link Canvas} / {@link android.graphics.drawable.GradientDrawable}
 * 的基本图形与渐变绘制到 1280×720 Bitmap，再压缩为 PNG 写入
 * {@code filesDir/builtin_wallpapers/}。引擎按普通本地文件读取，无需改动引擎逻辑。</p>
 */
public final class BuiltinWallpapers {

    private static final String TAG = "AionBuiltinWallpaper";
    private static final String DIR_NAME = "builtin_wallpapers";
    private static final int W = 1280;
    private static final int H = 720;

    /** 6 种风格：文件名 + 显示名。顺序即浏览器中的置顶顺序。 */
    public static final String[] FILE_NAMES = {
            "builtin_01_blue_purple.png",
            "builtin_02_starfield.png",
            "builtin_03_aion_blue.png",
            "builtin_04_warm_orange.png",
            "builtin_05_geometry.png",
            "builtin_06_minimal_gray.png"
    };

    public static final String[] DISPLAY_NAMES = {
            "内置·蓝紫渐变（iOS 风）",
            "内置·深色星空",
            "内置·埃安蓝",
            "内置·暖橙渐变",
            "内置·几何线条",
            "内置·极简灰"
    };

    private BuiltinWallpapers() {
    }

    /** 内置壁纸目录（应用私有 filesDir，不需要任何存储权限）。 */
    public static File directory(Context context) {
        File dir = new File(context.getApplicationContext().getFilesDir(), DIR_NAME);
        if (!dir.exists()) {
            dir.mkdirs();
        }
        return dir;
    }

    /** 按需生成全部缺失的壁纸；已存在的文件不重写（用户选过的路径始终有效）。 */
    public static void ensureGenerated(Context context) {
        File dir = directory(context);
        for (int i = 0; i < FILE_NAMES.length; i++) {
            File file = new File(dir, FILE_NAMES[i]);
            if (file.exists() && file.length() > 0) {
                continue;
            }
            Bitmap bitmap = Bitmap.createBitmap(W, H, Bitmap.Config.RGB_565);
            Canvas canvas = new Canvas(bitmap);
            try {
                drawStyle(canvas, i);
                FileOutputStream out = new FileOutputStream(file);
                try {
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
                    out.flush();
                } finally {
                    out.close();
                }
            } catch (Throwable t) {
                Log.w(TAG, "generate " + FILE_NAMES[i] + " failed: " + t);
            } finally {
                bitmap.recycle();
            }
        }
    }

    private static void drawStyle(Canvas canvas, int index) {
        switch (index) {
            case 0:
                drawGradient(canvas, new int[]{0xFF1E3C72, 0xFF5B4B9E, 0xFF8A6BD1, 0xFFC9A7EB});
                break;
            case 1:
                drawStarfield(canvas);
                break;
            case 2:
                drawGradient(canvas, new int[]{0xFF003A8C, 0xFF0064D2, 0xFF00A6E6, 0xFF7BD5F5});
                break;
            case 3:
                drawGradient(canvas, new int[]{0xFF7A2E00, 0xFFD35400, 0xFFF39C12, 0xFFFDEBD0});
                break;
            case 4:
                drawGeometry(canvas);
                break;
            default:
                drawMinimalGray(canvas);
                break;
        }
    }

    /** ① ③ ④：四段平滑渐变 + 一层半透明斜向光带。 */
    private static void drawGradient(Canvas canvas, int[] colors) {
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setShader(new LinearGradient(0, 0, W, H, colors, null, Shader.TileMode.CLAMP));
        canvas.drawRect(0, 0, W, H, paint);
        paint.setShader(null);
        paint.setColor(Color.argb(28, 255, 255, 255));
        canvas.drawRect(W * 0.15f, 0, W * 0.32f, H, paint);
        paint.setColor(Color.argb(20, 255, 255, 255));
        canvas.drawRect(W * 0.62f, 0, W * 0.72f, H, paint);
    }

    /** ② 深色星空：深蓝黑渐变 + 固定种子的星点/光晕，每次生成结果一致。 */
    private static void drawStarfield(Canvas canvas) {
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setShader(new LinearGradient(0, 0, 0, H,
                new int[]{0xFF050914, 0xFF0B1633, 0xFF142A4A}, null, Shader.TileMode.CLAMP));
        canvas.drawRect(0, 0, W, H, paint);
        paint.setShader(null);
        Random random = new Random(20261221L);
        for (int i = 0; i < 260; i++) {
            float x = random.nextFloat() * W;
            float y = random.nextFloat() * H;
            float r = 0.6f + random.nextFloat() * 2.2f;
            int alpha = 120 + random.nextInt(135);
            paint.setColor(Color.argb(alpha, 220, 235, 255));
            canvas.drawCircle(x, y, r, paint);
            if (r > 2.2f) {
                paint.setColor(Color.argb(26, 180, 210, 255));
                canvas.drawCircle(x, y, r * 4f, paint);
            }
        }
    }

    /** ⑤ 几何线条：深色底 + 规则斜线网格与圆环。 */
    private static void drawGeometry(Canvas canvas) {
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setShader(new LinearGradient(0, 0, W, H,
                new int[]{0xFF101820, 0xFF1C2E3A, 0xFF2B4657}, null, Shader.TileMode.CLAMP));
        canvas.drawRect(0, 0, W, H, paint);
        paint.setShader(null);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(2f);
        paint.setColor(Color.argb(90, 120, 200, 230));
        for (int x = -H; x < W; x += 80) {
            canvas.drawLine(x, H, x + H, 0, paint);
        }
        paint.setColor(Color.argb(70, 255, 255, 255));
        for (int r = 90; r <= 450; r += 90) {
            canvas.drawCircle(W * 0.72f, H * 0.5f, r, paint);
        }
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(Color.argb(60, 0, 170, 255));
        canvas.drawCircle(W * 0.72f, H * 0.5f, 46f, paint);
    }

    /** ⑥ 极简灰：浅灰渐变 + 底部两条深色细线。 */
    private static void drawMinimalGray(Canvas canvas) {
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setShader(new LinearGradient(0, 0, 0, H,
                new int[]{0xFFE8E8ED, 0xFFD2D2D8, 0xFFB8B8C0}, null, Shader.TileMode.CLAMP));
        canvas.drawRect(0, 0, W, H, paint);
        paint.setShader(null);
        paint.setColor(Color.argb(55, 60, 60, 70));
        canvas.drawRect(0, H - 46f, W, H - 42f, paint);
        paint.setColor(Color.argb(35, 60, 60, 70));
        canvas.drawRect(0, H - 30f, W, H - 28f, paint);
    }
}

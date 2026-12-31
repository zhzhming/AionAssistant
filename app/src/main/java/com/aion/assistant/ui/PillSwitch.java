package com.aion.assistant.ui;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.animation.DecelerateInterpolator;

import androidx.appcompat.widget.SwitchCompat;

/**
 * 自绘胶囊开关（UI 第二轮）：AppCompat SwitchCompat 轨道高度写死约 14dp，
 * 放大后像脱轨的球；这里自绘 84x44 胶囊轨道 + 36 白色滑块，车载大触控。
 * 继承 SwitchCompat，现有 setChecked/监听代码不变。
 */
public class PillSwitch extends SwitchCompat {

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF track = new RectF();
    private float pos; // 0=关 1=开
    private ValueAnimator animator;

    public PillSwitch(Context context) {
        super(context);
        init();
    }

    public PillSwitch(Context context, AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    public PillSwitch(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init();
    }

    private void init() {
        setShowText(false);
        pos = isChecked() ? 1f : 0f;
    }

    @Override
    public void setChecked(boolean checked) {
        boolean changed = isChecked() != checked;
        super.setChecked(checked);
        if (changed && isAttachedToWindow()) {
            if (animator != null) animator.cancel();
            animator = ValueAnimator.ofFloat(pos, checked ? 1f : 0f);
            animator.setDuration(180);
            animator.setInterpolator(new DecelerateInterpolator());
            animator.addUpdateListener(a -> {
                pos = (float) a.getAnimatedValue();
                invalidate();
            });
            animator.start();
        } else {
            pos = checked ? 1f : 0f;
            invalidate();
        }
    }

    @Override
    public void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        setMeasuredDimension(Math.round(dp(88)), Math.round(dp(56)));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        ThemeManager.Palette p = ThemeManager.palette(getContext());
        float trackW = dp(84), trackH = dp(44);
        float left = (getWidth() - trackW) / 2f;
        float top = (getHeight() - trackH) / 2f;
        track.set(left, top, left + trackW, top + trackH);
        int offColor = (p.divider & 0x00FFFFFF) | 0xCC000000;
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(androidx.core.graphics.ColorUtils.blendARGB(offColor, p.accent, pos));
        canvas.drawRoundRect(track, trackH / 2f, trackH / 2f, paint);
        float thumbR = dp(18);
        float cx = left + thumbR + dp(4) + pos * (trackW - 2 * thumbR - dp(8));
        float cy = getHeight() / 2f;
        paint.setColor(0x33000000);
        canvas.drawCircle(cx, cy + dp(1), thumbR, paint);
        paint.setColor(0xFFFFFFFF);
        canvas.drawCircle(cx, cy, thumbR, paint);
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }
}

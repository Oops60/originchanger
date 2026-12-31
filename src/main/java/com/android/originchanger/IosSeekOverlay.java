package com.android.originchanger;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.View;

import java.lang.reflect.Method;

/**
 * 进度条放大后的 iOS 样式覆盖层（视觉照搬 MeloX 的 SceneProgressControl）：
 * 胶囊轨道 白 20%、已填充 白 96%、无圆球 thumb、常态 6dp / 按住 8dp。
 * 原生 VProgressSeekbarCompat 只负责触摸与进度（其视觉被 alpha=0 隐藏）。
 */
final class IosSeekOverlay extends View {

    private static final float THICK = 6f;        // dp
    private static final float THICK_ACTIVE = 8f; // dp

    private final View target;
    private Method mProgress;
    private Method mMax;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private final float d;
    private float thickF = 0f;
    /** 由 ProgressBar.onTouchEvent 的 hook 置位：按住只放大，不改进度。 */
    private static volatile boolean sPressed = false;
    private static volatile IosSeekOverlay sInst = null;

    static void setPressedState(boolean p) {
        sPressed = p;
        IosSeekOverlay o = sInst;
        if (o != null) o.postInvalidateOnAnimation();
    }

    IosSeekOverlay(Context c, View target) {
        super(c);
        this.target = target;
        d = c.getResources().getDisplayMetrics().density;
        setClickable(false);
        setFocusable(false);
        sInst = this;
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        try {
            mProgress = target.getClass().getMethod("getProgress");
            mMax = target.getClass().getMethod("getMax");
        } catch (Throwable t) {
            CcMusicPanelHook.log("ios seek overlay reflect FAIL " + t);
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        int prog = 0;
        int max = 0;
        try {
            if (mProgress != null) prog = ((Number) mProgress.invoke(target)).intValue();
            if (mMax != null) max = ((Number) mMax.invoke(target)).intValue();
        } catch (Throwable ignored) {
        }
        float level = max > 0 ? prog / (float) max : 0f;
        if (level < 0f) level = 0f;
        if (level > 1f) level = 1f;

        // 按住变粗（6 → 8dp，约 120ms 补间）——状态由 ProgressBar.onTouchEvent 的 hook 置位
        float tf = sPressed ? 1f : 0f;
        if (Math.abs(thickF - tf) > 0.01f) {
            thickF += (tf - thickF) * 0.25f;
            postInvalidateOnAnimation();
        } else {
            thickF = tf;
        }
        float barH = (THICK + (THICK_ACTIVE - THICK) * thickF) * d;
        float r = barH / 2f;
        float cy = h / 2f;
        float top = cy - barH / 2f;
        float left = r;
        float totalW = w - 2f * r;

        // 轨道
        paint.setColor(0x33FFFFFF); // white 20%
        rect.set(left, top, left + totalW, top + barH);
        canvas.drawRoundRect(rect, r, r, paint);
        // 已填充
        float fillW = totalW * level;
        if (fillW > 0f) {
            paint.setColor(0xF5FFFFFF); // white 96%
            rect.set(left, top, left + Math.max(fillW, barH), top + barH);
            canvas.drawRoundRect(rect, r, r, paint);
        }
    }

    /** 触摸必须穿透给下面的原生 SeekBar。 */
    @Override
    public boolean onTouchEvent(MotionEvent e) {
        return false;
    }
}

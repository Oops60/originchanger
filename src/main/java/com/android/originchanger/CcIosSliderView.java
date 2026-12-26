package com.android.originchanger;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.view.MotionEvent;
import android.view.View;

/**
 * iOS 风格滑条（自绘 View）—— 亮度条/音量条共用，对应 HyperChanger 的玻璃 seekbar。
 *
 * 视觉（照搬蓝图）：
 *   · 圆角玻璃轨道（半透明底 + 细描边），高度填充式（不是细线，是整条圆角矩形）
 *   · 填充：从底部/左侧按 value 比例填充（亮色）
 *   · 图标居左/居中（Drawable，由外部灌入）
 *   · 支持横向（媒体音量）和纵向（亮度/音量竖条）两种方向
 * 数据 setValue/setMax 灌入，拖拽回调 onValueChanged。
 *
 * 纯 Canvas 自绘，不依赖 MIUI/vivo 私有 API，可移植。
 */
public class CcIosSliderView extends View {

    /** 方向：横向 / 纵向。 */
    public static final int ORIENTATION_HORIZONTAL = 0;
    public static final int ORIENTATION_VERTICAL = 1;

    private final float mDp;
    private final int mOrientation;

    private final Paint mTrackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF mTrackRect = new RectF();
    private final RectF mFillRect = new RectF();

    private Drawable mIcon = null;
    private float mValue = 0f;    // 0..1
    private boolean mDragging = false;

    // 配色（照搬 iOS 玻璃质感）
    private int mTrackColor = 0x30FFFFFF;
    private int mFillColor = 0xF2FFFFFF;
    private int mStrokeColor = 0x24FFFFFF;

    public interface ValueChangeListener {
        void onValueChanged(float value); // 0..1
    }
    private ValueChangeListener mListener;

    public CcIosSliderView(Context context, int orientation) {
        super(context);
        mDp = context.getResources().getDisplayMetrics().density;
        mOrientation = orientation;
        mTrackPaint.setStyle(Paint.Style.FILL);
        mFillPaint.setStyle(Paint.Style.FILL);
        mStrokePaint.setStyle(Paint.Style.STROKE);
        mStrokePaint.setStrokeWidth(Math.max(1f, mDp * 0.8f));
        setWillNotDraw(false);
        setClickable(true);
    }

    private float dp(float v) {
        return v * mDp;
    }

    public void setIcon(Drawable icon) {
        mIcon = icon;
        invalidate();
    }

    /** 设置值 0..1。 */
    public void setValue(float v) {
        mValue = Math.max(0f, Math.min(1f, v));
        invalidate();
    }

    public float getValue() {
        return mValue;
    }

    public void setColors(int track, int fill, int stroke) {
        mTrackColor = track;
        mFillColor = fill;
        mStrokeColor = stroke;
        invalidate();
    }

    public void setValueChangeListener(ValueChangeListener l) {
        mListener = l;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        float radius = dp(22f);
        float pad = dp(4f);

        if (mOrientation == ORIENTATION_VERTICAL) {
            // 纵向：整条圆角矩形，从底部按 value 填充
            mTrackRect.set(pad, pad, w - pad, h - pad);
            mTrackPaint.setColor(mTrackColor);
            canvas.drawRoundRect(mTrackRect, radius, radius, mTrackPaint);
            mStrokePaint.setColor(mStrokeColor);
            canvas.drawRoundRect(mTrackRect, radius, radius, mStrokePaint);

            float fillH = (h - 2 * pad) * mValue;
            mFillRect.set(pad, h - pad - fillH, w - pad, h - pad);
            mFillPaint.setColor(mFillColor);
            canvas.drawRoundRect(mFillRect, radius, radius, mFillPaint);

            // 图标居中（底部区域）
            if (mIcon != null) {
                int isz = (int) dp(24f);
                int ix = (w - isz) / 2;
                int iy = (int) (h - pad - dp(28f));
                mIcon.setBounds(ix, iy, ix + isz, iy + isz);
                mIcon.setTint(0xF2FFFFFF);
                mIcon.draw(canvas);
            }
        } else {
            // 横向：整条圆角矩形，从左按 value 填充
            float trackH = dp(44f);
            float trackTop = (h - trackH) / 2f;
            mTrackRect.set(pad, trackTop, w - pad, trackTop + trackH);
            mTrackPaint.setColor(mTrackColor);
            canvas.drawRoundRect(mTrackRect, radius, radius, mTrackPaint);
            mStrokePaint.setColor(mStrokeColor);
            canvas.drawRoundRect(mTrackRect, radius, radius, mStrokePaint);

            float fillW = (w - 2 * pad) * mValue;
            mFillRect.set(pad, trackTop, pad + fillW, trackTop + trackH);
            mFillPaint.setColor(mFillColor);
            canvas.drawRoundRect(mFillRect, radius, radius, mFillPaint);

            // 图标居左
            if (mIcon != null) {
                int isz = (int) dp(22f);
                int ix = (int) (pad + dp(11f));
                int iy = (int) (trackTop + (trackH - isz) / 2f);
                mIcon.setBounds(ix, iy, ix + isz, iy + isz);
                mIcon.setTint(0xF2FFFFFF);
                mIcon.draw(canvas);
            }
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        float frac;
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                mDragging = true;
                frac = fractionAt(event);
                updateValue(frac);
                return true;
            case MotionEvent.ACTION_MOVE:
                frac = fractionAt(event);
                updateValue(frac);
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                mDragging = false;
                frac = fractionAt(event);
                updateValue(frac);
                return true;
        }
        return super.onTouchEvent(event);
    }

    private float fractionAt(MotionEvent event) {
        float pad = dp(4f);
        if (mOrientation == ORIENTATION_VERTICAL) {
            float h = getHeight();
            float v = 1f - (event.getY() - pad) / (h - 2 * pad);
            return Math.max(0f, Math.min(1f, v));
        } else {
            float w = getWidth();
            float v = (event.getX() - pad) / (w - 2 * pad);
            return Math.max(0f, Math.min(1f, v));
        }
    }

    private void updateValue(float v) {
        mValue = Math.max(0f, Math.min(1f, v));
        invalidate();
        if (mListener != null) mListener.onValueChanged(mValue);
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        if (mOrientation == ORIENTATION_VERTICAL) {
            int w = resolveSize((int) dp(64f), widthSpec);
            int h = resolveSize((int) dp(160f), heightSpec);
            setMeasuredDimension(w, h);
        } else {
            int w = resolveSize((int) dp(200f), widthSpec);
            int h = resolveSize((int) dp(56f), heightSpec);
            setMeasuredDimension(w, h);
        }
    }

    // ══════════════════════════════════════════════════════════════════
    // 🔍 探针（只读，2026-12-26）：记录一级滑条的真实渲染尺寸与祖先缩放链
    //
    // 目的：二级动画的起始缩放 = mFrom 渲染尺寸 / mTo 尺寸，
    //       要让动画起点和一级滑条完全一致，必须知道一级滑条**实际渲染**多宽。
    //       （测量值 × 祖先所有 scaleX 的乘积 = 屏幕上的真实宽度）
    // ══════════════════════════════════════════════════════════════════
    private static int sLayoutProbeCount = 0;

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        super.onLayout(changed, l, t, r, b);
        try {
            int n = ++sLayoutProbeCount;
            if (n > 8) return;
            int[] loc = new int[2];
            getLocationOnScreen(loc);

            // 沿父链累乘 scale，算出真实渲染尺寸
            float accSx = 1f, accSy = 1f;
            StringBuilder chain = new StringBuilder();
            View p = this;
            while (p != null) {
                accSx *= p.getScaleX();
                accSy *= p.getScaleY();
                chain.append(p.getClass().getSimpleName())
                        .append('(').append(p.getWidth()).append('x').append(p.getHeight())
                        .append(",s=").append(p.getScaleX()).append(')');
                Object parent = p.getParent();
                p = (parent instanceof View) ? (View) parent : null;
                if (p != null) chain.append(" <- ");
            }

            CcAnimScaleFlat.markText("ccios.layout-" + n,
                    "orient=" + mOrientation
                            + " measured=" + getMeasuredWidth() + "x" + getMeasuredHeight()
                            + " laid=" + (r - l) + "x" + (b - t)
                            + " @screen=" + loc[0] + "," + loc[1]
                            + " accScale=" + accSx + "," + accSy
                            + " rendered=" + ((r - l) * accSx) + "x" + ((b - t) * accSy)
                            + " density=" + mDp
                            + "\n  chain: " + chain);
        } catch (Throwable ignore) {
        }
    }
}
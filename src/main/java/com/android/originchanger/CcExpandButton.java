package com.android.originchanger;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.View;

/**
 * 连接组「展开」按钮（纯代码绘制，不使用任何图片资源）。
 *
 * 视觉参照 HyperChanger 1.2.3：在 2x2 组合的右下格放一个与其它子磁贴
 * 同尺寸的圆形按钮，中心画一个「向外展开」的四角箭头。
 *
 * 尺寸与连接组内小磁贴一致（SIZE_1x1_CONNECT_GROUP_ITEM = 46dp），
 * 由调用方通过 LayoutParams 指定，本类只负责绘制。
 *
 * 配色沿用 vivo 控制中心磁贴的常见处理：
 *   - 底色：半透明白（未激活态），与同组磁贴一致
 *   - 箭头：前景色，跟随浅/深色模式
 */
final class CcExpandButton extends View {

    /** 箭头线宽（占宽度比例） */
    private static final float STROKE_RATIO = 0.075f;

    /** 箭头臂长（占宽度比例，从中心向外） */
    private static final float ARM_RATIO = 0.22f;

    /** 箭头折角长度（占宽度比例） */
    private static final float HEAD_RATIO = 0.09f;

    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path armPath = new Path();
    private final RectF circleBounds = new RectF();

    private boolean expanded;

    CcExpandButton(Context ctx) {
        super(ctx);
        // 底色：半透明白，与未激活小磁贴观感接近
        fillPaint.setStyle(Paint.Style.FILL);
        fillPaint.setColor(0x1FFFFFFF);

        strokePaint.setStyle(Paint.Style.STROKE);
        strokePaint.setStrokeCap(Paint.Cap.ROUND);
        strokePaint.setStrokeJoin(Paint.Join.ROUND);
        strokePaint.setColor(0xFFEDEDED);

        setClickable(true);
    }

    /** 切换图标方向：收起态画「向外」，展开态画「向内」。 */
    void setExpanded(boolean expanded) {
        if (this.expanded != expanded) {
            this.expanded = expanded;
            invalidate();
        }
    }

    boolean isExpanded() {
        return expanded;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        float size = Math.min(w, h);
        float cx = w / 2f;
        float cy = h / 2f;

        // 圆形底
        circleBounds.set(cx - size / 2f, cy - size / 2f, cx + size / 2f, cy + size / 2f);
        canvas.drawOval(circleBounds, fillPaint);

        // 四角箭头
        strokePaint.setStrokeWidth(size * STROKE_RATIO);
        float arm = size * ARM_RATIO;
        float head = size * HEAD_RATIO;
        // 向内展开时缩短臂长，形成「收拢」观感
        if (expanded) {
            arm *= 0.62f;
        }

        armPath.reset();
        // 四个象限各画一条斜向臂 + 两条折角
        for (int q = 0; q < 4; q++) {
            float sx = (q == 0 || q == 3) ? -1f : 1f;   // 左右
            float sy = (q < 2) ? -1f : 1f;               // 上下
            float ex = cx + sx * arm;
            float ey = cy + sy * arm;
            armPath.moveTo(cx + sx * arm * 0.18f, cy + sy * arm * 0.18f);
            armPath.lineTo(ex, ey);
            // 折角：水平段 + 垂直段
            armPath.moveTo(ex, ey);
            armPath.lineTo(ex - sx * head, ey);
            armPath.moveTo(ex, ey);
            armPath.lineTo(ex, ey - sy * head);
        }
        canvas.drawPath(armPath, strokePaint);
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int w = resolve(widthSpec);
        int h = resolve(heightSpec);
        setMeasuredDimension(w, h);
    }

    private static int resolve(int spec) {
        int mode = MeasureSpec.getMode(spec);
        int size = MeasureSpec.getSize(spec);
        if (mode == MeasureSpec.UNSPECIFIED) return 0;
        return size;
    }
}

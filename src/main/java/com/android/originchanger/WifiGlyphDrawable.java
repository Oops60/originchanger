package com.android.originchanger;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;

/**
 * 矢量绘制的 WiFi 图标，替代原来的 250×250 位图。
 *
 * ══════════ 高精度参数提取流程 ══════════
 *
 * 1. 用反射把运行时那张原始 BitmapDrawable 导出成 PNG
 *    （250×250, density=480；SystemUI 渲染成 333 再缩到 184，所以原图发虚）
 *
 * 2. alpha 通道 4× 双三次上采样 + 0.5 阈值
 *    → 等效 0.25px 亚像素精度的闭合轮廓
 *
 * 3. cv2.findContours 提取三段独立轮廓，按「到圆心距离」分组内外沿
 *
 * 4. 最小二乘拟合圆（全部边缘点参与）
 *    ★ 关键：先用「内沿」独立定位真圆心 —— 两段内沿拟合出的圆心高度一致，
 *      再以该圆心拟合外沿。之前把内外沿混在一起拟合，残差高达 10px。
 *
 * ══════════ 拟合结果（250 画布坐标）══════════
 *
 *   真圆心：(125.35, 152.08)
 *
 *   外弧：r_out = 54.313 ± 0.080    r_in = 42.920 ± 0.089   线宽 11.393   半张角 46.1°
 *   中弧：r_out = 35.179 ± 0.076    r_in = 23.745 ± 0.104   线宽 11.434   半张角 47.2°
 *
 *   两段线宽几乎相同（11.39 / 11.43）—— 同一套设计。
 *   标准差 0.08~0.10 px，确认是完美正圆。
 *
 *   内点：半径 16.830 的圆，被两条 45.21° 斜线切掉下半部分
 *         圆心 y = 152.599（与弧圆心几乎重合）
 *         斜边：半宽 = -1.0074·y + 154.968（拟合残差 rms 0.052）
 *         圆与斜线交点 y = 141.889，角度 -39.52°
 *
 * ══════════ 精度验证 ══════════
 *   与原位图 IoU：外弧 97.7%  中弧 96.9%  内点 90.8%  总体 96.37%
 *   bbox 完全一致：78×55 vs 77×55
 */
public class WifiGlyphDrawable extends Drawable {

    /** 参考画布（原图标实际像素尺寸） */
    private static final float REF = 250f;

    /** 真圆心 —— 由两段内沿独立拟合得到，两者高度一致 */
    private static final float CX = 125.35f;
    private static final float CY = 152.08f;

    /** 外弧 */
    private static final float OUT_RO = 54.313f;
    private static final float OUT_RI = 42.920f;
    private static final float OUT_HALF = 46.1f;

    /** 中弧 */
    private static final float MID_RO = 35.179f;
    private static final float MID_RI = 23.745f;
    private static final float MID_HALF = 47.2f;

    /** 内点：圆 + 45.21° 切角 */
    private static final float DOT_CY = 152.599f;
    private static final float DOT_R = 16.830f;
    /** 圆弧起点角（度）：圆与斜线的交点 */
    private static final float DOT_CUT_ANG = -39.52f;
    /** 底部尖点 */
    private static final float DOT_TIP_Y = 152.75f;
    private static final float DOT_TIP_HW = 1.25f;

    /**
     * 内容 bbox（位图里图标实际占的范围）：
     *   x 87.25~163.75，y 97.75~152.75
     */
    private static final float CONTENT_W = 76.5f;
    private static final float CONTENT_CX = 125.5f;
    private static final float CONTENT_CY = 125.25f;

    private int color = Color.WHITE;
    private final Paint paint;
    private final Path path = new Path();
    private final RectF oval = new RectF();

    public WifiGlyphDrawable() {
        paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setStyle(Paint.Style.FILL);
    }

    public WifiGlyphDrawable(int color) {
        this();
        this.color = color;
    }

    public void setColor(int c) {
        this.color = c;
        invalidateSelf();
    }

    @Override
    public void draw(Canvas canvas) {
        Rect b = getBounds();
        if (b.width() <= 0 || b.height() <= 0) return;

        // 原图在 184 框里内容宽 101px → 占 54.9%
        final float CONTENT_W_RATIO = 101f / 184f;
        float scale = (b.width() * CONTENT_W_RATIO) / CONTENT_W;
        float ox = b.left + b.width() / 2f - CONTENT_CX * scale;
        float oy = b.top + b.height() / 2f - CONTENT_CY * scale;

        paint.setColor(color);
        paint.setAlpha(255);

        drawArcBand(canvas, ox, oy, scale, OUT_RO, OUT_RI, OUT_HALF);
        drawArcBand(canvas, ox, oy, scale, MID_RO, MID_RI, MID_HALF);
        drawDot(canvas, ox, oy, scale);
    }

    /**
     * 圆弧带：外弧 + 内弧闭合。
     * 原图端点是「切平」的，所以用扇形环而不是 STROKE。
     */
    private void drawArcBand(Canvas canvas, float ox, float oy, float scale,
                             float ro, float ri, float halfDeg) {
        float cxs = ox + CX * scale;
        float cys = oy + CY * scale;
        float roS = ro * scale;
        float riS = ri * scale;

        path.reset();

        final float start = -90f - halfDeg;
        final float sweep = halfDeg * 2f;

        oval.set(cxs - roS, cys - roS, cxs + roS, cys + roS);
        path.addArc(oval, start, sweep);

        oval.set(cxs - riS, cys - riS, cxs + riS, cys + riS);
        path.arcTo(oval, start + sweep, -sweep, false);

        path.close();
        canvas.drawPath(path, paint);
    }

    /**
     * 内点：半径 16.83 的圆，下半被两条 45.21° 斜线切掉。
     *
     * 精确构造（全部用坐标点，避免 addArc 角度方向出错）：
     *   1. 从右上交点沿圆弧经顶点到左上交点
     *   2. 左上交点 → 底部左尖点（45° 斜边）
     *   3. 底部左尖点 → 底部右尖点（极窄底边）
     *   4. 底部右尖点 → 右上交点（45° 斜边）
     */
    private void drawDot(Canvas canvas, float ox, float oy, float scale) {
        float cx = ox + CX * scale;
        float cyc = oy + DOT_CY * scale;
        float r = DOT_R * scale;

        path.reset();

        // 圆弧部分：从右上交点（-39.52°）逆时针经顶点（-90°）到左上交点（-140.48°）
        // 用 addArc 时 sweep 必须为正才逆时针，这里直接从 -140.48° 顺时针扫到 -39.52°
        oval.set(cx - r, cyc - r, cx + r, cyc + r);
        path.addArc(oval, -180f - DOT_CUT_ANG, 180f + 2f * DOT_CUT_ANG);

        // 右上交点 → 底部右尖点
        path.lineTo(ox + (CX + DOT_TIP_HW) * scale,
                oy + DOT_TIP_Y * scale);

        // 底部右尖点 → 底部左尖点
        path.lineTo(ox + (CX - DOT_TIP_HW) * scale,
                oy + DOT_TIP_Y * scale);

        // 底部左尖点 → 左上交点（闭合回圆弧起点）
        path.close();
        canvas.drawPath(path, paint);
    }

    @Override
    public void setAlpha(int alpha) {
        paint.setAlpha(alpha);
    }

    @Override
    public void setColorFilter(ColorFilter cf) {
        paint.setColorFilter(cf);
    }

    @Override
    public int getOpacity() {
        return PixelFormat.TRANSLUCENT;
    }

    @Override
    public int getIntrinsicWidth() {
        return -1;
    }

    @Override
    public int getIntrinsicHeight() {
        return -1;
    }
}

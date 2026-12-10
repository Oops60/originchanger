package com.android.originchanger;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;

/**
 * 状态栏 Wi-Fi 图标 —— 用户给定的 iOS 风格参考图（161×152 截图，图标墨迹 96×72）的矢量复刻。
 *
 * 结构（本类只画这个扇形，左侧蜂窝信号条由 StackedBarsDrawable 负责）：
 *   ├─ 两条**同心粗弧**，圆心在底部，向上拱成彩虹 ∩，关于竖直轴对称；
 *   │   ⚠ 端帽是**圆头（ROUND）**，不是平切（BUTT）—— 参考图两端是胶囊圆头，
 *   │     旧版用 BUTT 导致"丑"，这是主因之一。
 *   └─ 底部一枚**上圆下尖**的水滴（圆穹顶朝上、尖端朝下），落在两弧共心点处。
 *      ⚠ 旧版图画反了（上尖下圆），已按参考图逐像素改正：
 *        y=87 最宽 28px，y=101 收成 2px 尖 → 上圆下尖。
 *
 * 实测几何（参考图裁到墨迹 96×72，最小二乘拟合 + 边缘法；共心点 (84.5,101)）：
 *   外弧带：中心半径 64.5、带宽 14.0、绕顶部扫掠 ≈78°（231°→309°，过 270° 顶）
 *   内弧带：中心半径 38.5、带宽 14.0、绕顶部扫掠 ≈70°（235°→305°，过 270° 顶）
 *   水滴点：水平中心 x=84.5，圆穹顶 y=81→87（半高≈6）、赤道半宽≈13.5、
 *           下方尖端 y≈101（上圆下尖）。
 *   （离线 IoU 对参考掩膜 0.885，两弧各 0.895；剩余差异是 JPEG 边缘 ~1px 阈值差。）
 *
 * 本文件设计盒仍是 76×58（与 StackedBarsDrawable 的布局算术绑定，不能随便改 W/H），
 * 所以上面所有几何都乘 76/96≈0.7917 换算到设计盒坐标（见各常量注释）。
 *
 * 复刻手法：每条弧用 drawArc + 粗 STROKE（带宽=弧带厚度）+ **ROUND 端帽**；
 *   水滴用「上半椭圆穹顶 + 两侧二次曲线收拢到下方尖端」的 Path 填充。
 *   所有元素共心，几何参数化 = 位置/大小一个常数调。
 *
 * ⚠ 为什么不用位图：能直接吃系统 tint（与信号条同色，不反色失败），
 *   且参数化几何 = 形状/大小一个常数调。
 */
final class WifiGlyph {

    /**
     * 设计坐标盒（墨迹恰好填满，含描边）。aspect ≈1.31 与实测扇形一致。
     * 改形状只动本文件；大小旋钮仍是 SCALE。
     */
    static final float INK_W = 76f;
    static final float INK_H = 58f;

    /**
     * 整体大小旋钮。1.00 = 与上面设计盒同尺寸（真机实测墨迹 75x56px @640dpi）。
     *
     * ⚠ 2026-11-05 修正：以前 drawWifiOnly 的 fit 用 W/H（= INK*SCALE）当分母，
     * 又额外乘 canvas.scale(SCALE)，两者精确抵消 —— 改 SCALE 渲染尺寸纹丝不动。
     * 现在 fit 用未缩放的 INK_W/INK_H，SCALE 只经 canvas.scale 作一次，确定性生效。
     */
    static final float SCALE = 0.87f;

    /** 对外墨迹盒（4x 设计坐标） */
    static final float W = INK_W * SCALE;   // 76
    static final float H = INK_H * SCALE;   // 58

    /** 两弧共心点 + 水滴中心 x，在设计盒内的坐标（参考图 (84.5,101) × 76/96） */
    private static final float CFX   = 37.6f;   // 水平居中
    private static final float CDOTY = 56.2f;   // 弧共心 y（水滴尖端也落在这里）

    /** 外弧（粗弧带，ROUND 端帽） */
    private static final float RO         = 51.1f;  // 中心半径（参考 64.5）
    private static final float TO         = 11.1f;  // 带宽（参考 14.0）
    private static final float AOUT_START = 231f;   // 270-39，过 270°(顶) 对称
    private static final float AOUT_SWEEP = 78f;    // 参考扫掠 ≈78°

    /** 内弧（粗弧带，ROUND 端帽，嵌套在外弧内、更靠近水滴） */
    private static final float RI         = 30.5f;  // 中心半径（参考 38.5）
    private static final float TI         = 11.1f;  // 带宽（参考 14.0）
    private static final float AIN_START  = 235f;   // 270-35，过 270°(顶) 对称
    private static final float AIN_SWEEP  = 70f;    // 参考扫掠 ≈70°

    /* ---- 水滴（圆穹顶朝上、尖端朝下，落在两弧共心点）---- */
    /** 赤道（最宽处）半宽（参考 13.5） */
    private static final float DOT_RX = 10.7f;
    /** 顶部圆穹顶半高（赤道到穹顶顶，参考 6.0） */
    private static final float DOT_RY = 4.75f;
    /** 赤道（最宽处）y，设计盒内（在弧共心点上方） */
    private static final float DOT_WIDEST_Y = 45.1f;
    /** 下方尖端 y，设计盒内（比赤道低 = 尖朝下） */
    private static final float DOT_TIP_Y = 56.2f;

    private final RectF oval = new RectF();
    private final Path dotPath = new Path();

    WifiGlyph() {
        buildTeardrop(dotPath, CFX, DOT_WIDEST_Y, DOT_RX, DOT_RY, DOT_TIP_Y);
    }

    /**
     * 构造一枚「上圆 + 下尖」的水滴 Path（设计盒坐标）。
     * 顶部用上半椭圆（theta 0→PI，y 向上为负）画圆穹顶；两侧用二次曲线从赤道
     * 平滑收拢到**下方**尖端，形成下指的泪滴（与参考图 y=87 最宽→y=101 收尖一致）。
     */
    private static void buildTeardrop(Path p, float cx, float eqY,
                                      float rx, float ry, float tipY) {
        p.reset();
        final int S = 48;
        // 上半椭圆圆顶：theta 0→PI，x=cx+rx*cos, y=eqY-ry*sin（sin>0 朝上）
        float firstX = cx + rx, firstY = eqY;     // 右赤道
        p.moveTo(firstX, firstY);
        for (int i = 1; i <= S; i++) {
            double a = Math.PI * i / S;
            float x = cx + rx * (float) Math.cos(a);
            float y = eqY - ry * (float) Math.sin(a);
            p.lineTo(x, y);
        }
        // 现在位于左赤道(cx-rx, eqY)；左侧二次曲线收拢到下方尖端（tipY > eqY）
        p.quadTo(cx - rx * 0.5f, eqY + (tipY - eqY) * 0.55f, cx, tipY);
        // 右侧二次曲线从尖端回到右赤道
        p.quadTo(cx + rx * 0.5f, eqY + (tipY - eqY) * 0.55f, firstX, firstY);
        p.close();
    }

    /**
     * @param canvas 已做过 bounds 变换的画布
     * @param paint  调用方提供（颜色与 alpha 已设好）；本方法只改 style/stroke
     * @param x      墨迹盒左缘（画布坐标）
     * @param y      墨迹盒上缘（画布坐标）
     */
    void draw(Canvas canvas, Paint paint, float x, float y) {
        draw(canvas, paint, x, y, 1f, 1f, 1f);
    }

    /**
     * iOS 弱信号分级绘制：外弧 / 内弧 / 水滴各给一个 alpha 乘子（0..1，1 = 实色）。
     *
     * Apple 官方描述：强信号「所有曲线呈黑色」，弱信号「有些曲线呈淡浅灰色」——
     * 弧线**全部保留**（形状恒定，不是少画弧），只是部分弧淡出为浅灰；圆点始终实色。
     * 乘子只作用于绘制时的 paint.alpha，末尾完整复原 paint，不污染 drawBars/drawLabel。
     */
    void draw(Canvas canvas, Paint paint, float x, float y,
              float outerMul, float innerMul, float dotMul) {
        final int col = paint.getColor();
        final int alpha = paint.getAlpha();

        canvas.save();
        canvas.translate(x, y);
        if (SCALE != 1f) canvas.scale(SCALE, SCALE);

        // 两条同心粗弧（ROUND 端帽 = 参考图的胶囊圆头，不能再用 BUTT）
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.ROUND);

        paint.setStrokeWidth(TO);
        paint.setAlpha(mulAlpha(alpha, outerMul));
        oval.set(CFX - RO, CDOTY - RO, CFX + RO, CDOTY + RO);
        canvas.drawArc(oval, AOUT_START, AOUT_SWEEP, false, paint);

        paint.setStrokeWidth(TI);
        paint.setAlpha(mulAlpha(alpha, innerMul));
        oval.set(CFX - RI, CDOTY - RI, CFX + RI, CDOTY + RI);
        canvas.drawArc(oval, AIN_START, AIN_SWEEP, false, paint);

        // 水滴（上圆下尖，填充 Path）—— iOS 里圆点不参与淡出
        paint.setStyle(Paint.Style.FILL);
        paint.setAlpha(mulAlpha(alpha, dotMul));
        canvas.drawPath(dotPath, paint);

        canvas.restore();

        // 复原 paint，避免影响同一 drawable 后续的 drawLabel / drawBars
        paint.setStyle(Paint.Style.FILL);
        paint.setStrokeWidth(0f);
        paint.setStrokeCap(Paint.Cap.BUTT);
        paint.setColor(col);
        paint.setAlpha(alpha);
    }

    private static int mulAlpha(int a, float m) {
        if (m >= 1f) return a;
        if (m <= 0f) return 0;
        return (int) (a * m + 0.5f);
    }
}

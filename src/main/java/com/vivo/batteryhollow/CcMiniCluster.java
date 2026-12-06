package com.vivo.batteryhollow;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.View;

/**
 * 连接组「右下格」的 4 小图标渲染器（参照 HyperChanger 的 miniCluster）。
 *
 * ══════════════════════════════════════════════════════════════
 * 为什么要用 Drawable 而不是 View
 * ══════════════════════════════════════════════════════════════
 *   br_container 是 FrameLayout，往里 addView 会改变测量基准、把原本
 *   定位好的子 View（飞行模式那格）挤错位 —— 这个事故已经发生过一次
 *   （见 AGENTS.md 第五条）。
 *
 *   改成 setBackground(Drawable) 就完全没有布局参与：
 *     · 不增加子 View，不改测量/布局算法
 *     · 只接管绘制，尺寸由宿主决定
 *   这是「在不改布局的前提下往格子里画东西」唯一安全的手段。
 *
 * ══════════════════════════════════════════════════════════════
 * 画什么
 * ══════════════════════════════════════════════════════════════
 *   2x2 共四个小圆（HC 原版是 cell / bt / hotspot / extra 四格）。
 *   每个圆里画对应的矢量图标，全部代码绘制，不使用图片资源。
 *   状态（开/关）由调用方通过 setState 更新，配色跟随：
 *     开 → 白色前景（与系统激活磁贴一致）
 *     关 → 半透明白（与系统未激活磁贴一致）
 *
 * ══════════════════════════════════════════════════════════════
 * 安全
 * ══════════════════════════════════════════════════════════════
 *   不 hook 任何方法、不碰触摸、不改配置。纯绘制。
 */
final class CcMiniCluster extends android.graphics.drawable.Drawable {

    /** 四格顺序：左上 / 右上 / 左下 / 右下。 */
    enum Slot { WIFI, BLUETOOTH, CELLULAR, HOTSPOT }

    private static final int SLOT_COUNT = 4;

    /** 圆与圆之间的间隙：HC 用 quad*0.12，见 layoutWidgetChildren。 */
    private static final float GAP_RATIO = 0.12f;

    /** 圆形占单元格的比例（留出边距，避免贴边）。 */
    private static final float CIRCLE_RATIO = 0.94f;

    /** 图标占圆直径的比例。 */
    private static final float GLYPH_RATIO = 0.52f;

    private static final int COLOR_ON = 0xFFFFFFFF;
    private static final int COLOR_OFF = 0xA6FFFFFF;

    /** 圆底：开态白、关态半透明白，与 vivo 小磁贴一致。 */
    private static final int BG_ON = 0xFFFFFFFF;
    private static final int BG_OFF = 0x29FFFFFF;

    private final Paint circlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glyphPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final RectF rect = new RectF();
    private final RectF bounds = new RectF();

    private final boolean[] on = new boolean[SLOT_COUNT];

    CcMiniCluster() {
        super();
        circlePaint.setStyle(Paint.Style.FILL);
        glyphPaint.setAntiAlias(true);
        glyphPaint.setStrokeCap(Paint.Cap.ROUND);
        glyphPaint.setStrokeJoin(Paint.Join.ROUND);
        // 默认全亮，等 setState 覆盖
        for (int i = 0; i < SLOT_COUNT; i++) on[i] = true;
    }

    /** 更新某个格子的开关态（只改绘制，不动布局）。 */
    void setState(Slot slot, boolean isOn) {
        if (slot == null) return;
        if (on[slot.ordinal()] != isOn) {
            on[slot.ordinal()] = isOn;
            invalidateSelf();
        }
    }

    boolean getState(Slot slot) {
        return on[slot.ordinal()];
    }

    @Override
    public void draw(Canvas canvas) {
        bounds.set(getBounds());
        float w = bounds.width();
        float h = bounds.height();
        if (w <= 0 || h <= 0) return;

        float gap = Math.min(w, h) * GAP_RATIO;
        float cellW = (w - gap) / 2f;
        float cellH = (h - gap) / 2f;
        float cell = Math.min(cellW, cellH);
        float r = cell / 2f * CIRCLE_RATIO;

        int sc = canvas.saveLayerAlpha(bounds, alpha);
        for (int i = 0; i < SLOT_COUNT; i++) {
            int col = i % 2;
            int row = i / 2;
            float cx = bounds.left + col * (cellW + gap) + cellW / 2f;
            float cy = bounds.top + row * (cellH + gap) + cellH / 2f;
            drawSlot(canvas, Slot.values()[i], cx, cy, r);
        }
        canvas.restoreToCount(sc);
    }

    private void drawSlot(Canvas canvas, Slot slot, float cx, float cy, float r) {
        boolean isOn = on[slot.ordinal()];
        circlePaint.setColor(isOn ? BG_ON : BG_OFF);
        canvas.drawCircle(cx, cy, r, circlePaint);

        // 图标颜色：圆是白底 → 深色图标；圆是半透明 → 白色图标
        glyphPaint.setColor(isOn ? 0xFF1A1A1A : COLOR_ON);
        if (!isOn) {
            // 关态下圆是半透明，图标改用亮白保证可读
            glyphPaint.setColor(COLOR_OFF);
        }
        drawGlyph(canvas, slot, cx, cy, r * GLYPH_RATIO);
    }

    /** 每个格子画什么。几何形状区分，不依赖图片资源。 */
    private void drawGlyph(Canvas canvas, Slot slot, float cx, float cy, float r) {
        switch (slot) {
            case WIFI: {
                // 三段弧 + 一个点
                glyphPaint.setStyle(Paint.Style.STROKE);
                glyphPaint.setStrokeWidth(Math.max(1.5f, r * 0.26f));
                for (int i = 0; i < 3; i++) {
                    float rr = r * (0.42f + i * 0.30f);
                    rect.set(cx - rr, cy - rr * 0.15f, cx + rr, cy + rr * 1.85f);
                    canvas.drawArc(rect, 205f, 130f, false, glyphPaint);
                }
                glyphPaint.setStyle(Paint.Style.FILL);
                canvas.drawCircle(cx, cy + r * 0.62f, Math.max(1.2f, r * 0.15f), glyphPaint);
                break;
            }
            case BLUETOOTH: {
                glyphPaint.setStyle(Paint.Style.STROKE);
                glyphPaint.setStrokeWidth(Math.max(1.5f, r * 0.24f));
                path.reset();
                float a = r * 0.85f;
                path.moveTo(cx - a * 0.45f, cy - a * 0.30f);
                path.lineTo(cx + a * 0.30f, cy - a * 0.78f);
                path.lineTo(cx - a * 0.45f, cy + a * 0.30f);
                path.moveTo(cx - a * 0.45f, cy - a * 0.30f);
                path.lineTo(cx + a * 0.30f, cy + a * 0.78f);
                path.lineTo(cx + a * 0.30f, cy + a * 0.10f);
                canvas.drawPath(path, glyphPaint);
                break;
            }
            case CELLULAR: {
                // 四根信号柱
                glyphPaint.setStyle(Paint.Style.FILL);
                int bars = 4;
                float bw = r * 0.20f;
                float spacing = r * 0.16f;
                float total = bars * bw + (bars - 1) * spacing;
                float x0 = cx - total / 2f;
                for (int i = 0; i < bars; i++) {
                    float bh = r * (0.34f + i * 0.22f);
                    float x = x0 + i * (bw + spacing);
                    float bottom = cy + r * 0.62f;
                    rect.set(x, bottom - bh, x + bw, bottom);
                    canvas.drawRoundRect(rect, bw / 2f, bw / 2f, glyphPaint);
                }
                break;
            }
            case HOTSPOT: {
                // 扇形热点 + 底座
                glyphPaint.setStyle(Paint.Style.STROKE);
                glyphPaint.setStrokeWidth(Math.max(1.5f, r * 0.24f));
                for (int i = 0; i < 2; i++) {
                    float rr = r * (0.36f + i * 0.34f);
                    rect.set(cx - rr, cy - rr, cx + rr, cy + rr);
                    canvas.drawArc(rect, 215f, 110f, false, glyphPaint);
                }
                glyphPaint.setStyle(Paint.Style.FILL);
                canvas.drawCircle(cx, cy - r * 0.05f, Math.max(1.2f, r * 0.17f), glyphPaint);
                rect.set(cx - r * 0.52f, cy + r * 0.34f, cx + r * 0.52f, cy + r * 0.52f);
                canvas.drawRoundRect(rect, r * 0.09f, r * 0.09f, glyphPaint);
                break;
            }
            default:
                break;
        }
    }

    @Override
    public void setAlpha(int alpha) {
        this.alpha = alpha;
    }

    @Override
    public int getAlpha() {
        return alpha;
    }

    private int alpha = 255;

    @Override
    public void setColorFilter(android.graphics.ColorFilter cf) {
        glyphPaint.setColorFilter(cf);
        circlePaint.setColorFilter(cf);
    }

    @Override
    public int getOpacity() {
        return android.graphics.PixelFormat.TRANSLUCENT;
    }
}

package com.vivo.batteryhollow;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;

/**
 * 连接组「右下格」的 4 小图标渲染器（参照 iOS 控制中心连接卡 + HyperChanger
 * 的 miniCluster）。
 *
 * ══════════════════════════════════════════════════════════════
 * 比例来源（2026-12-06 实测 iOS 控制中心参考图 build/ios_cc.jpg）
 * ══════════════════════════════════════════════════════════════
 *   iOS 连接卡：一格 = 卡片内一个"大圆"，大圆直径 ≈ 格子的 94%。
 *   右下格的小图标群总宽 = 一个大圆直径，内部：
 *       小圆直径 = 大圆直径 × 0.47
 *       小圆间隙 = 小圆直径 × 0.125
 *   换算到"整格"：
 *       小圆直径 ≈ 整格 × 0.442
 *       小圆间隙 ≈ 整格 × 0.055
 *       四周留白 ≈ 整格 × 0.03
 *
 * ══════════════════════════════════════════════════════════════
 * 为什么是 Drawable（宿主是 br_container 的背景）
 * ══════════════════════════════════════════════════════════════
 *   纯绘制，不参与任何测量/布局，不会重演 addView 挤错位的事故。
 *   挂到 br_container（连接组右下格）的背景上：位置、尺寸由宿主自己决定，
 *   几何上不可能偏。以前不敢这么做，是因为飞行格会画自己的不透明圆把背景
 *   盖住；现在飞行格内容已隐藏，没人盖它了。
 *
 * ══════════════════════════════════════════════════════════════
 * 配色
 * ══════════════════════════════════════════════════════════════
 *   与 iOS / OriginOS 磁贴一致：开启 = 实色（蜂窝绿、其余蓝），
 *   关闭 = 半透明白 + 白色图标。状态由调用方 setState 传入，
 *   读取不到状态时默认按"开启"显示并写诊断标记。
 */
final class CcMiniCluster extends android.graphics.drawable.Drawable {

    /**
     * 四格顺序（保持原有顺序，不按 iOS 重排）：
     *   左上 = 蓝牙    右上 = 蜂窝
     *   左下 = WLAN    右下 = 热点
     */
    enum Slot { BLUETOOTH, CELLULAR, WIFI, HOTSPOT }

    private static final int SLOT_COUNT = 4;

    /** 小圆直径 = 整格 × 0.442（见类头比例推导）。 */
    private static final float DIAMETER_RATIO = 0.442f;

    /** 小圆间隙 = 小圆直径 × 0.125。 */
    private static final float GAP_TO_DIAMETER = 0.125f;

    /** 图标占小圆直径的比例（iOS 大约 0.5）。 */
    private static final float GLYPH_RATIO = 0.50f;

    /** 开启态配色（iOS 系统色）。 */
    private static final int ON_BLUE = 0xFF0A84FF;
    private static final int ON_GREEN = 0xFF34C759;
    private static final int ON_ORANGE = 0xFFFF9F0A;

    /** 关闭态：iOS 是深灰半透明圆 + 白图标。 */
    private static final int OFF_BG = 0x40FFFFFF;

    private static final int GLYPH_ON = 0xFFFFFFFF;
    private static final int GLYPH_OFF = 0xFFFFFFFF;

    private final Paint circlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glyphPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final RectF rect = new RectF();
    private final RectF bounds = new RectF();

    private final boolean[] on = new boolean[SLOT_COUNT];
    private int alpha = 255;

    CcMiniCluster() {
        super();
        circlePaint.setStyle(Paint.Style.FILL);
        glyphPaint.setAntiAlias(true);
        glyphPaint.setStrokeCap(Paint.Cap.ROUND);
        glyphPaint.setStrokeJoin(Paint.Join.ROUND);
        // 默认全部按「关」显示：状态读不到时宁可显示灰色，
        // 也不要假装是开启（wifi 明明连着却显示蓝色比显示灰色更误导）。
        // 真实状态由 refreshLabel hook 送来。
        for (int i = 0; i < SLOT_COUNT; i++) on[i] = false;
    }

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

        float cell = Math.min(w, h);
        float d = cell * DIAMETER_RATIO;
        float gap = d * GAP_TO_DIAMETER;
        float r = d / 2f;

        // 小图标群整体在格子里居中
        float cluster = d * 2f + gap;
        float left = bounds.left + (w - cluster) / 2f;
        float top = bounds.top + (h - cluster) / 2f;

        int sc = canvas.saveLayerAlpha(bounds, alpha);
        Slot[] slots = Slot.values();
        for (int i = 0; i < SLOT_COUNT; i++) {
            int col = i % 2;
            int row = i / 2;
            float cx = left + col * (d + gap) + r;
            float cy = top + row * (d + gap) + r;
            drawSlot(canvas, slots[i], cx, cy, r);
        }
        canvas.restoreToCount(sc);
    }

    private void drawSlot(Canvas canvas, Slot slot, float cx, float cy, float r) {
        boolean isOn = on[slot.ordinal()];
        circlePaint.setColor(isOn ? onColor(slot) : OFF_BG);
        canvas.drawCircle(cx, cy, r, circlePaint);

        glyphPaint.setColor(isOn ? GLYPH_ON : GLYPH_OFF);
        glyphPaint.setStrokeWidth(Math.max(1.4f, r * 0.22f));
        drawGlyph(canvas, slot, cx, cy, r * GLYPH_RATIO);
    }

    private static int onColor(Slot slot) {
        switch (slot) {
            case CELLULAR:  return ON_GREEN;
            case HOTSPOT:   return ON_BLUE;
            case WIFI:
            default:        return ON_BLUE;
        }
    }

    /** 每个格子画什么。几何形状区分，不依赖图片资源。 */
    private void drawGlyph(Canvas canvas, Slot slot, float cx, float cy, float r) {
        switch (slot) {
            case WIFI: {
                // 三段同心弧（弧心在下方）+ 底部圆点
                glyphPaint.setStyle(Paint.Style.STROKE);
                glyphPaint.setStrokeWidth(Math.max(1.2f, r * 0.155f));
                float arcCy = cy + r * 0.52f;
                for (int i = 0; i < 3; i++) {
                    float rr = r * (0.46f + i * 0.30f);
                    rect.set(cx - rr, arcCy - rr, cx + rr, arcCy + rr);
                    canvas.drawArc(rect, 216f, 108f, false, glyphPaint);
                }
                glyphPaint.setStyle(Paint.Style.FILL);
                canvas.drawCircle(cx, cy + r * 0.50f, Math.max(1f, r * 0.115f), glyphPaint);
                break;
            }
            case CELLULAR: {
                // 四根信号柱，底部对齐
                glyphPaint.setStyle(Paint.Style.FILL);
                int bars = 4;
                float bw = r * 0.17f;
                float sp = r * 0.14f;
                float totalW = bars * bw + (bars - 1) * sp;
                float x0 = cx - totalW / 2f;
                float bottom = cy + r * 0.58f;
                for (int i = 0; i < bars; i++) {
                    float bh = r * (0.42f + i * 0.21f);
                    float x = x0 + i * (bw + sp);
                    rect.set(x, bottom - bh, x + bw, bottom);
                    canvas.drawRoundRect(rect, bw / 2f, bw / 2f, glyphPaint);
                }
                break;
            }
            case BLUETOOTH: {
                // 蓝牙符：竖脊 + 两条交叉斜线（标准符文）
                glyphPaint.setStyle(Paint.Style.STROKE);
                glyphPaint.setStrokeWidth(Math.max(1.2f, r * 0.15f));
                float a = r * 0.95f;
                float k = a * 0.58f;
                path.reset();
                // 竖脊
                path.moveTo(cx, cy - a);
                path.lineTo(cx, cy + a);
                // 上三角
                path.moveTo(cx, cy - a);
                path.lineTo(cx + k, cy - a * 0.46f);
                path.lineTo(cx - k, cy + a * 0.46f);
                // 下三角
                path.moveTo(cx, cy + a);
                path.lineTo(cx + k, cy + a * 0.46f);
                path.lineTo(cx - k, cy - a * 0.46f);
                canvas.drawPath(path, glyphPaint);
                break;
            }
            case HOTSPOT: {
                // 热点：两层弧 + 底部横条
                glyphPaint.setStyle(Paint.Style.STROKE);
                glyphPaint.setStrokeWidth(Math.max(1.2f, r * 0.15f));
                float arcCy = cy + r * 0.30f;
                for (int i = 0; i < 2; i++) {
                    float rr = r * (0.40f + i * 0.34f);
                    rect.set(cx - rr, arcCy - rr, cx + rr, arcCy + rr);
                    canvas.drawArc(rect, 214f, 112f, false, glyphPaint);
                }
                glyphPaint.setStyle(Paint.Style.FILL);
                canvas.drawCircle(cx, cy + r * 0.28f, Math.max(1f, r * 0.125f), glyphPaint);
                rect.set(cx - r * 0.46f, cy + r * 0.56f, cx + r * 0.46f, cy + r * 0.72f);
                canvas.drawRoundRect(rect, r * 0.08f, r * 0.08f, glyphPaint);
                break;
            }
            default:
                break;
        }
    }

    @Override
    public void setAlpha(int a) {
        this.alpha = a;
    }

    @Override
    public int getAlpha() {
        return alpha;
    }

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
package com.android.originchanger;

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
     * 四个小圆 —— 不写死内容，由 MiniHub 的后 4 个位置（3~6）决定。
     *
     * 用户要求（2026-12-07）：
     *   一级菜单连接中心的大圆 = MiniHub 位置 1~3
     *   这四个小圆              = MiniHub 位置 4~7
     *
     * Slot 保留四种图形类型用于绘制，具体是哪枚磁贴由
     * MiniHub.miniTileId(i) 决定。
     */
    enum Slot { BLUETOOTH, CELLULAR, WIFI, HOTSPOT, LOCATION, INTERCONNECT, AIRPLANE }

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
        for (int i = 0; i < SLOT_COUNT; i++) {
            int col = i % 2;
            int row = i / 2;
            float cx = left + col * (d + gap) + r;
            float cy = top + row * (d + gap) + r;
            // ⚠ 内容由 MiniHub 的后 4 个位置决定（用户要求），
            //   不再写死 Slot 顺序。
            int tileId = MiniHub.miniTileId(i);
            Slot slot = slotForTile(tileId);
            boolean isOn = MiniHub.miniEnabled(i);
            // ══════════════════════════════════════════════════════════
            // 2026-12-10 用户要求：**蓝牙回归系统图标，不要动它**
            // ══════════════════════════════════════════════════════════
            //  iconResId 返回 0 的含义从「没有资源」改为「这一格不归模块管」：
            //   · 不画圆底
            //   · 不画图标
            //   · 直接 continue，让下面真正的系统原生 View 显示出来
            //
            //  ⚠ 注意：环里的 CcGroupExpand.hideCellContent 会把 br_container
            //    的子 View 全部设成 INVISIBLE，所以「跳过绘制」还不够 ——
            //    蓝牙那一格必须由 hideCellContent 放行。见那边的白名单。
            // ══════════════════════════════════════════════════════════
            if (iconResId(tileId, isOn) == 0) {
                continue;
            }
            // 圆底照常画
            circlePaint.setColor(isOn ? onColor(slot) : OFF_BG);
            canvas.drawCircle(cx, cy, r, circlePaint);
            // 图标：**优先用二级菜单同一套矢量资源**，
            //      拿不到才回退到手绘几何（保证绝不出现两套不一致的画法）。
            glyphPaint.setColor(isOn ? GLYPH_ON : GLYPH_OFF);
            boolean okVector = drawVectorGlyph(canvas, tileId, isOn, cx, cy, r);
            if (!okVector) {
                // 诊断：记录是哪个 tileId 失败了，以及资源查表结果
                try {
                    int rid = iconResId(tileId, isOn);
                    appendDiag("/sdcard/mini_fail.txt",
                            "slot=" + slot + " tileId=" + tileId
                            + " on=" + isOn
                            + " resId=" + (rid == 0 ? "0(MISS)" : String.valueOf(rid))
                            + " ctx=" + (sCtxForRes == null ? "null" : "ok") + "\n");
                } catch (Throwable ignored) {
                }
                glyphPaint.setStrokeWidth(Math.max(1.4f, r * 0.22f));
                drawGlyph(canvas, slot, cx, cy, r * GLYPH_RATIO);
            }
        }
        canvas.restoreToCount(sc);
    }

    /** 磁贴 id → 用哪种图形画（没有对应图形就用通用圆点）。 */
    private static Slot slotForTile(int tileId) {
        // ══════════════════════════════════════════════════════════
        // 2026-12-08 修复：原来 default 一律返回 WIFI，
        //   导致 定位(5)/互传(14)/飞行(0) 在概览区全被画成 WiFi。
        // ══════════════════════════════════════════════════════════
        switch (tileId) {
            case 0:  return Slot.AIRPLANE;       // 飞行模式
            case 1:  return Slot.WIFI;           // wifi
            case 2:  return Slot.BLUETOOTH;      // 蓝牙
            case 3:  return Slot.CELLULAR;       // 移动数据
            case 4:  return Slot.HOTSPOT;        // 热点
            case 5:  return Slot.LOCATION;       // 定位服务
            case 14: return Slot.INTERCONNECT;   // vivo 互传
            default: return Slot.WIFI;
        }
    }

    /** 按外部传入的状态画（取代读内部 on[] 的旧路径）。 */
    private void drawSlotWithState(Canvas canvas, Slot slot, boolean isOn,
                                   float cx, float cy, float r) {
        circlePaint.setColor(isOn ? onColor(slot) : OFF_BG);
        canvas.drawCircle(cx, cy, r, circlePaint);
        glyphPaint.setColor(isOn ? GLYPH_ON : GLYPH_OFF);
        glyphPaint.setStrokeWidth(Math.max(1.4f, r * 0.22f));
        drawGlyph(canvas, slot, cx, cy, r * GLYPH_RATIO);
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
        // ══════════════════════════════════════════════════════════
        // 颜色规格（2026-12-08 用户明确要求）
        // ══════════════════════════════════════════════════════════
        //   定位服务  → 蓝底
        //   飞行模式  → 橙底
        //   个人热点  → 蓝底
        //   vivo互传  → 蓝底
        //   移动数据  → 绿底（沿用连接区大圆）
        //   WiFi/蓝牙 → 蓝底
        // ══════════════════════════════════════════════════════════
        switch (slot) {
            case CELLULAR:     return ON_GREEN;
            case AIRPLANE:     return ON_ORANGE;
            case HOTSPOT:      return ON_BLUE;
            case LOCATION:     return ON_BLUE;
            case BLUETOOTH:    return ON_BLUE;
            case INTERCONNECT: return ON_BLUE;
            case WIFI:
            default:           return ON_BLUE;
        }
    }

    /** 每个格子画什么。几何形状区分，不依赖图片资源。 */
    // ══════════════════════════════════════════════════════════════
    // 用二级菜单的矢量资源绘制（2026-12-08 用户反馈图标错乱）
    // ══════════════════════════════════════════════════════════════
    //  问题：drawGlyph 里手画的几何和二级菜单的 VectorDrawable
    //        是两套实现，热点画成「WiFi+横条」、飞行画成歪飞机，
    //        用户看到「错乱、颠倒、跟二级菜单不一致」。
    //
    //  修复：**直接复用 res/drawable/ic_*.xml**，
    //        与二级菜单 tileIconRes() 用同一套资源，物理上不可能不一致。
    // ══════════════════════════════════════════════════════════════
    private static void appendDiag(String path, String content) {
        try {
            java.io.FileOutputStream fo = new java.io.FileOutputStream(path, true);
            fo.write(content.getBytes("UTF-8"));
            fo.close();
        } catch (Throwable ignored) {
        }
    }

    private static android.content.res.Resources sRes;

    /**
     * 磁贴 id → drawable 资源 id。
     *
     * ══════════════════════════════════════════════════════════════
     * 2026-12-10 改为**直接引用 R.drawable**，不再 getIdentifier 查名字
     * ══════════════════════════════════════════════════════════════
     *  build.gradle.kts 开了 isShrinkResources = true，资源压缩器
     *  只保留「被 R.xxx 静态引用」的资源。原来这里是：
     *      res.getIdentifier("ic_airplane", "drawable", PKG)
     *  静态分析看不到，四个图标全被删，查表返回 0，于是回退手绘几何。
     *
     *  实测证据（/sdcard/mini_fail.txt）：
     *      resName=ic_airplane     resId=0(MISS)
     *      resName=ic_hotspot_off  resId=0(MISS)
     *      resName=ic_interconnect resId=0(MISS)
     *      resName=ic_location     resId=0(MISS)
     *
     *  改成 R.drawable.* 后编译器会登记引用，压缩器就不会删了。
     *  （res/raw/keep.xml 那条路在这个工程里没生效，故改用本方案。）
     * ══════════════════════════════════════════════════════════════
     */
    private static int iconResId(int tileId, boolean on) {
        switch (tileId) {
            case 0:  return R.drawable.ic_airplane;
            case 1:  return R.drawable.ic_wifi;
            // 2026-12-10 用户要求：**蓝牙回归系统图标，不要动它**。
            //   返回 0 → 调用方回退到系统原生绘制，模块不参与。
            case 2:  return 0;
            case 3:  return R.drawable.ic_signal;
            case 4:  return on ? R.drawable.ic_hotspot_on : R.drawable.ic_hotspot_off;
            case 5:  return R.drawable.ic_location;
            case 14: return R.drawable.ic_interconnect;
            default: return 0;
        }
    }

    /** 加载模块资源（只需一次）。 */
    private static android.content.res.Resources moduleRes(android.content.Context c) {
        if (sRes != null) return sRes;
        try {
            android.content.Context mc = c.createPackageContext(
                    "com.android.originchanger",
                    android.content.Context.CONTEXT_IGNORE_SECURITY
                            | android.content.Context.CONTEXT_INCLUDE_CODE);
            sRes = mc.getResources();
        } catch (Throwable ignored) {
        }
        return sRes;
    }

    /**
     * 用 VectorDrawable 画图标；返回 false 表示资源不可用，调用方回退手绘。
     */
    private boolean drawVectorGlyph(Canvas canvas, int tileId, boolean isOn,
                                    float cx, float cy, float r) {
        try {
            android.content.Context ctx = sCtxForRes;
            if (ctx == null) return false;
            android.content.res.Resources res = moduleRes(ctx);
            if (res == null) return false;
            int id = iconResId(tileId, isOn);
            if (id == 0) return false;
            android.graphics.drawable.Drawable d = res.getDrawable(id, null);
            if (d == null) return false;
            // 清 tint（深色主题会把白色染黑）
            try {
                if (d instanceof android.graphics.drawable.VectorDrawable) {
                    ((android.graphics.drawable.VectorDrawable) d).setTintList(null);
                }
            } catch (Throwable ignored) {
            }
            // ⚠ 2026-12-08 用户：「概览区图标太大了，不太协调」
            //   1.32 → 0.98（图标直径 ≈ 圆底直径 × 0.49，与 iOS 观感一致）
            int sz = Math.round(r * 0.98f);
            int l = Math.round(cx - sz / 2f);
            int t = Math.round(cy - sz / 2f);
            d.setBounds(l, t, l + sz, t + sz);
            d.draw(canvas);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 资源加载用的 Context（installMiniCluster 时注入）。 */
    static android.content.Context sCtxForRes;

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
            case LOCATION: {
                // 定位：纸飞机式指针（与 ic_location 矢量同形状）
                glyphPaint.setStyle(Paint.Style.FILL);
                path.reset();
                // 主体三角（右上尖）
                path.moveTo(cx + r * 0.92f, cy - r * 0.90f);
                path.lineTo(cx - r * 0.90f, cy - r * 0.06f);
                path.lineTo(cx - r * 0.02f, cy - r * 0.02f);
                path.close();
                canvas.drawPath(path, glyphPaint);
                // 尾部竖条
                path.reset();
                path.moveTo(cx + r * 0.92f, cy - r * 0.90f);
                path.lineTo(cx - r * 0.02f, cy - r * 0.02f);
                path.lineTo(cx + r * 0.06f, cy + r * 0.92f);
                path.close();
                canvas.drawPath(path, glyphPaint);
                break;
            }
            case INTERCONNECT: {
                // 互传：三层同心弧（缺口朝下）+ 中心点
                glyphPaint.setStyle(Paint.Style.STROKE);
                glyphPaint.setStrokeWidth(Math.max(1.2f, r * 0.145f));
                for (int i = 0; i < 3; i++) {
                    float rr = r * (0.30f + i * 0.26f);
                    rect.set(cx - rr, cy - rr, cx + rr, cy + rr);
                    canvas.drawArc(rect, 300f, 300f, false, glyphPaint);
                }
                glyphPaint.setStyle(Paint.Style.FILL);
                canvas.drawCircle(cx, cy, Math.max(1f, r * 0.115f), glyphPaint);
                break;
            }
            case AIRPLANE: {
                // 飞行：飞机俯视轮廓（机身 + 机翼 + 尾翼）
                glyphPaint.setStyle(Paint.Style.FILL);
                path.reset();
                // 机身（横向）
                rect.set(cx - r * 0.88f, cy - r * 0.11f, cx + r * 0.88f, cy + r * 0.11f);
                path.addRoundRect(rect, r * 0.11f, r * 0.11f, android.graphics.Path.Direction.CW);
                // 主翼（向上）
                path.moveTo(cx - r * 0.10f, cy);
                path.lineTo(cx + r * 0.34f, cy - r * 0.86f);
                path.lineTo(cx + r * 0.52f, cy - r * 0.86f);
                path.lineTo(cx + r * 0.26f, cy);
                path.close();
                // 主翼（向下）
                path.moveTo(cx - r * 0.10f, cy);
                path.lineTo(cx + r * 0.34f, cy + r * 0.86f);
                path.lineTo(cx + r * 0.52f, cy + r * 0.86f);
                path.lineTo(cx + r * 0.26f, cy);
                path.close();
                // 尾翼（左侧小三角）
                path.moveTo(cx - r * 0.88f, cy - r * 0.11f);
                path.lineTo(cx - r * 0.58f, cy - r * 0.52f);
                path.lineTo(cx - r * 0.42f, cy - r * 0.11f);
                path.close();
                path.moveTo(cx - r * 0.88f, cy + r * 0.11f);
                path.lineTo(cx - r * 0.58f, cy + r * 0.52f);
                path.lineTo(cx - r * 0.42f, cy + r * 0.11f);
                path.close();
                canvas.drawPath(path, glyphPaint);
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
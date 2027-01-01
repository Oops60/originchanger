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
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.IdentityHashMap;
import java.util.Map;

import io.github.libxposed.api.XposedInterface;

/**
 * 堆叠信号（双卡）自绘 —— 贴着系统规则接管，不做暴力替换。
 *
 * 背景：2026-12-28 系统更新后，状态栏多了一套原生堆叠信号视图
 *   com.vivo.systemui.statusbar.pipeline.mobile.ui.view.StackedStatusBarMobileView
 *   里面两个 VivoMobileSignal（vivo_stacked_mobile_row1 / row2）叠在同一个
 *   FrameLayout 里，靠 drawable 自己把「上排」画在 0..8.5dp、「下排」画在
 *   9.8..12dp —— 上排 8.5dp、下排只有 2.2dp，极度不对称，看着很丑。
 *
 * 本类只替换这两个 row 的 drawable（不改任何布局 / 宽度 / 槽位）：
 *   · 画布尺寸严格等于原生 15×12dp，ImageView 的 wrap_content 尺寸不变
 *     → 右侧 Wi-Fi 图标位置不动，不会出现老 StackedBarsDrawable 那种
 *       「预留 158px 给 5G/wifi，实际只用 75px」造成的大间隙。
 *   · 双卡：上排画在 0..5.4dp、下排画在 6.6..12dp（对称，中间 1.2dp 缝）。
 *   · 单卡 / 虚拟卡：整块 0..12dp 画满。
 *   · 条宽 2.2dp / 间距 4.0dp / 未点亮条 26% 透明度 —— 与原生同一套量纲。
 *
 * 入口：hook VivoMobileSignal.applyLevelInternal()（所有 stacked setter 都走它）
 *   和 refreshStackedForTheme()（换主题时系统会重设资源图）。
 */
final class StackedSignalStyler {

    private static final String TAG = "OriginChanger";
    private static final String CLS_SIGNAL = "com.vivo.systemui.statusbar.network.VivoMobileSignal";

    /** 总开关 */
    private static final boolean ENABLED = true;

    /* ---- 几何（dp）----
     * 与经典模式 hook 的 StackedBarsDrawable 逐像素一致（用户要求「堆叠样式要跟经典
     * hook 长得一模一样」）：经典设计 px@4x → dp（÷4）。
     *   条宽 13、pitch 20.7、条高 15.4/20.1/24.8/29.5、圆点 13、行距 7、块 75.1×49.5
     *   → 3.25 / 5.175 / 3.85,5.025,6.2,7.375 / 3.25 / 1.75 / 18.775×12.375
     * 不要再按主题包 vivo_stacked_*.png（49×36 @3x）取值：那套 2.8dp 细条被用户判为不好看。
     */
    private static final float VIEW_W_DP = 18.775f;   // PITCH*3 + BAR_W = 75.1px @4x
    private static final float VIEW_H_DP = 12.375f;   // BAR_H[3] + ROW_GAP + DOT = 49.5px @4x
    private static final float BAR_W_DP = 3.25f;
    private static final float PITCH_DP = 5.175f;
    private static final float X0_DP = 0f;
    private static final float INACTIVE_ALPHA = 84f / 255f;   // 旧设计 DIM_ALPHA=84
    /** 上排 4 根递增圆头竖条：15.4/20.1/24.8/29.5 px @4x → dp */
    private static final float[] BAR_H_DP = {3.85f, 5.025f, 6.2f, 7.375f};
    private static final float BAR_BASE_DP = 7.375f;
    /** 下排 4 个等大圆点：行距 7px → y 9.125..12.375dp */
    private static final float DOT_DP = 3.25f;
    private static final float DOT_TOP_DP = 9.125f;
    /** 单卡（无下排点）：同一组条垂直居中（topOffset = (12.375-7.375)/2 = 2.5dp） */
    private static final float[] SINGLE_H_DP = {3.85f, 5.025f, 6.2f, 7.375f};
    private static final float SINGLE_BASE_DP = 9.875f;
    /** 信号条与网络类型标签之间的缝（dp） */
    private static final float LABEL_GAP_DP = 1.5f;

    static final int MODE_SINGLE = 0;
    static final int MODE_TOP = 1;
    static final int MODE_BOTTOM = 2;

    private static final Map<View, BarsDrawable> OURS = new IdentityHashMap<>();
    private static final java.util.concurrent.atomic.AtomicInteger DBG = new java.util.concurrent.atomic.AtomicInteger();
    private static SignalStyler.LogSink SINK;
    private static final java.util.concurrent.atomic.AtomicInteger DRAWN = new java.util.concurrent.atomic.AtomicInteger();

    private static Field fIsStacked, fIsSingle, fIsVirtual, fDisplayLevel, fSlot;

    static void install(XposedInterface xposed, ClassLoader cl, SignalStyler.LogSink sink) {
        if (!ENABLED) return;
        SINK = sink;
        try {
            Class<?> cls = Class.forName(CLS_SIGNAL, false, cl);
            fIsStacked = field(cls, "mIsStacked");
            fIsSingle = field(cls, "mIsStackedSingle");
            fIsVirtual = field(cls, "mIsStackedVirtual");
            fDisplayLevel = field(cls, "mDisplayLevel");
            fSlot = field(cls, "mSlotIndex");

            Method apply = cls.getDeclaredMethod("applyLevelInternal");
            xposed.hook(apply).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object result = chain.proceed();
                    try {
                        onApplied(chain.getThisObject(), sink);
                    } catch (Throwable t) {
                        Safety.fail("stacked-signal", t);
                    }
                    return result;
                }
            });
            sink.log(Log.INFO, TAG, "hooked " + CLS_SIGNAL + ".applyLevelInternal (stacked)");

            try {
                Method theme = cls.getDeclaredMethod("refreshStackedForTheme");
                xposed.hook(theme).intercept(new XposedInterface.Hooker() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        Object result = chain.proceed();
                        try {
                            onApplied(chain.getThisObject(), sink);
                        } catch (Throwable t) {
                            Safety.fail("stacked-signal-theme", t);
                        }
                        return result;
                    }
                });
                sink.log(Log.INFO, TAG, "hooked " + CLS_SIGNAL + ".refreshStackedForTheme (stacked)");
            } catch (Throwable ignored) {
            }

            // 网络类型标签（5G / 4G / 5GA ...）：系统自己在堆叠模式下就会按需显示
            // vivo_simple_network_type 槽位（SimpleNetworkTypeViewModel 判定 visible），
            // 系统槽位的图标可被主题替换、颜色由系统 onIconTintChanged 下发，
            // 所以我们只画信号，不再自己画标签，避免重复/错位。
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "stacked signal hook skip: " + t);
        }
    }

    private static Field field(Class<?> cls, String name) {
        try {
            Field f = cls.getDeclaredField(name);
            f.setAccessible(true);
            return f;
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean bool(Field f, Object self) {
        try {
            return f != null && f.getBoolean(self);
        } catch (Throwable t) {
            return false;
        }
    }

    private static int integer(Field f, Object self) {
        try {
            return f == null ? 0 : f.getInt(self);
        } catch (Throwable t) {
            return 0;
        }
    }

    /** 该 row 在 vivo_stacked_mobile_rows 里的下标：0 = 上排，1 = 下排 */
    private static int rowIndex(View v) {
        try {
            Object p = v.getParent();
            if (p instanceof ViewGroup) {
                return ((ViewGroup) p).indexOfChild(v);
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }

    private static void onApplied(Object self, SignalStyler.LogSink sink) {
        if (!(self instanceof ImageView)) return;
        ImageView iv = (ImageView) self;

        boolean stacked = bool(fIsStacked, self);
        boolean single = bool(fIsSingle, self);
        boolean virt = bool(fIsVirtual, self);
        if (!stacked && !single && !virt) return;   // 普通信号走旧链路，不插手

        int level = integer(fDisplayLevel, self);
        int mode;
        if (single || virt) {
            mode = MODE_SINGLE;
        } else {
            mode = rowIndex(iv) == 0 ? MODE_TOP : MODE_BOTTOM;
        }

        float density = iv.getResources().getDisplayMetrics().density;
        BarsDrawable d = OURS.get(iv);
        if (d == null) {
            d = new BarsDrawable(mode, level, density);
            OURS.put(iv, d);
        } else {
            d.mode = mode;
            d.level = level;
            d.density = density;
        }

        int c = iv.getImageTintList() != null
                ? iv.getImageTintList().getDefaultColor() : StatusBarColor.resolve(iv);
        if (c == 0) c = sampleColor(iv.getDrawable());
        d.color = c;
        d.label = null;

        int n = DBG.getAndIncrement();
        if (n < 24) {
            sink.log(Log.INFO, TAG, "stacked draw mode=" + mode + " level=" + level
                    + " row=" + rowIndex(iv) + " slot=" + integer(fSlot, self)
                    + " w=" + d.getIntrinsicWidth() + " h=" + d.getIntrinsicHeight()
                    + " color=" + Integer.toHexString(c) + " stacked=" + stacked + " single=" + single);
        }

        iv.setImageDrawable(d);
        shiftLeft(iv);
    }

    /**
     * 信号↔右侧图标（Wi-Fi/5G）间距对齐：把 row 的 ImageView 整体左移 11px。
     *
     * ⚠ 不要在 drawable 里平移：ImageView 会把画布裁到自己的 bounds，最左那根条会被切掉
     *   （实测 2026-12-31：drawable 内 -11px 后第一条只剩 2px 宽）。
     *   平移 View 本身再解掉父链 clipChildren/clipToPadding，整块信号左移、条完整。
     */
    private static final float BARS_SHIFT_PX = -20.0f;   // 2026-12-31：信号右缘 1083 → 两侧空白都 30（wifi 1113–1181）

    private static void shiftLeft(ImageView iv) {
        try {
            if (iv.getTranslationX() != BARS_SHIFT_PX) iv.setTranslationX(BARS_SHIFT_PX);
            Object p = iv.getParent();
            for (int i = 0; i < 5 && p instanceof ViewGroup; i++) {
                ViewGroup g = (ViewGroup) p;
                if (g.getClipChildren()) g.setClipChildren(false);
                if (g.getClipToPadding()) g.setClipToPadding(false);
                p = g.getParent();
            }
        } catch (Throwable ignored) {
        }
    }

    /** 从系统刚设进来的 drawable 采一个真实颜色（主题深/浅色） */
    private static int sampleColor(Drawable src) {
        if (src == null) return Color.WHITE;
        try {
            android.graphics.Bitmap bmp = android.graphics.Bitmap.createBitmap(
                    16, 16, android.graphics.Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(bmp);
            Rect old = new Rect(src.getBounds());
            src.setBounds(0, 0, 16, 16);
            src.draw(c);
            src.setBounds(old);
            int best = 0, bestA = 0;
            for (int y = 0; y < 16; y++) {
                for (int x = 0; x < 16; x++) {
                    int p = bmp.getPixel(x, y);
                    int a = (p >>> 24) & 0xff;
                    if (a > bestA) {
                        bestA = a;
                        best = p;
                    }
                }
            }
            bmp.recycle();
            if (bestA > 0) return best | 0xff000000;
        } catch (Throwable ignored) {
        }
        return Color.WHITE;
    }

    /** 4 根圆头竖条 + 右侧网络类型标签，画布 = 原生 15×12dp 槽位（标签在右侧另占宽度） */
    private static final class BarsDrawable extends Drawable {
        int mode;
        int level;
        int color = Color.WHITE;
        float density;
        String label;
        /** 系统经 ImageView.applyImageTint → setTintList 灌进来的颜色（反色的唯一真值） */
        private android.content.res.ColorStateList tintList;
        private int tintColor = 0;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();

        BarsDrawable(int mode, int level, float density) {
            this.mode = mode;
            this.level = level;
            this.density = density;
        }

        int getColor() {
            return tintColor != 0 ? tintColor : color;
        }

        @Override
        public void setTintList(android.content.res.ColorStateList tint) {
            this.tintList = tint;
            applyTintState();
        }

        @Override
        public void setTint(int c) {
            if (Color.alpha(c) == 0) return;
            if (tintColor == c) return;
            tintColor = c;
            invalidateSelf();
        }

        @Override
        public boolean isStateful() {
            return (tintList != null && tintList.isStateful()) || super.isStateful();
        }

        @Override
        protected boolean onStateChange(int[] state) {
            applyTintState();
            return true;
        }

        private void applyTintState() {
            if (tintList == null) {
                if (tintColor != 0) {
                    tintColor = 0;
                    invalidateSelf();
                }
                return;
            }
            int c;
            try {
                c = tintList.getColorForState(getState(), 0);
            } catch (Throwable t) {
                return;
            }
            if (Color.alpha(c) == 0) c = 0;
            if (tintColor == c) return;
            tintColor = c;
            invalidateSelf();
        }

        float labelWidthDp() {
            if (label == null || mode == MODE_BOTTOM) return 0f;
            SignalLabelPaths.Glyph g = SignalLabelPaths.MAP.get(label);
            return g == null ? 0f : g.widthDp;
        }

        /** 有标签时左侧多出的宽度（标签宽 + 与信号条的间距） */
        float labelOffsetDp() {
            float lw = labelWidthDp();
            return lw > 0f ? lw + LABEL_GAP_DP : 0f;
        }

        @Override
        public int getIntrinsicWidth() {
            return Math.round((labelOffsetDp() + VIEW_W_DP) * density);
        }

        @Override
        public int getIntrinsicHeight() {
            return Math.round(VIEW_H_DP * density);
        }

        @Override
        public void draw(Canvas canvas) {
            Rect b = getBounds();
            if (b.width() <= 0 || b.height() <= 0) return;
            if (DRAWN.getAndIncrement() < 8 && SINK != null) {
                SINK.log(Log.INFO, TAG, "BarsDrawable.draw bounds=" + b.width() + "x" + b.height()
                        + " density=" + density + " mode=" + mode + " level=" + level);
            }
            float boxH = VIEW_H_DP * density;
            float totalW = (labelOffsetDp() + VIEW_W_DP) * density;
            float s = Math.min(b.width() / totalW, b.height() / boxH);
            float ox = b.left + (b.width() - totalW * s) / 2f;
            float oy = b.top + (b.height() - boxH * s) / 2f;

            float rad = BAR_W_DP / 2f;
            float k = s * density;   // dp → px
            // 网络类型标签（5G / 4G / 5GA ...）：矢量路径，画在信号条左侧（同系统槽位顺序）
            String lab = (mode == MODE_BOTTOM) ? null : label;
            if (lab != null) {
                SignalLabelPaths.Glyph g = SignalLabelPaths.MAP.get(lab);
                if (g != null) {
                    Path[] ps = pathsFor(lab);
                    paint.setColor(getColor());
                    paint.setAlpha(255);
                    canvas.save();
                    canvas.translate(ox, oy);
                    canvas.scale(k, k);
                    for (Path p : ps) canvas.drawPath(p, paint);
                    canvas.restore();
                }
            }
            // 信号条画在标签右侧：barsOx
            // 2026-12-31 间距对齐 iOS 参考：信号↔wifi/5G 间距要≈wifi/5G↔电池，
            // 右侧 wifi/5G 槽位由系统摆位（模块接管失败），只能把信号条整体左移。
            float barsOx = ox + labelOffsetDp() * k;

            // 旧设计「四个感叹号」：上排 4 根递增圆头竖条，双卡下排 4 个等大圆点（只表亮/暗）
            if (mode == MODE_BOTTOM) {
                for (int i = 0; i < 4; i++) {
                    float x = X0_DP + i * PITCH_DP;
                    paint.setColor(getColor());
                    paint.setAlpha(i < level ? 255 : Math.round(255 * INACTIVE_ALPHA));
                    rect.set(barsOx + x * k, oy + DOT_TOP_DP * k,
                            barsOx + (x + DOT_DP) * k, oy + (DOT_TOP_DP + DOT_DP) * k);
                    canvas.drawRoundRect(rect, DOT_DP / 2f * k, DOT_DP / 2f * k, paint);
                }
                return;
            }
            float baseY = (mode == MODE_SINGLE) ? SINGLE_BASE_DP : BAR_BASE_DP;
            for (int i = 0; i < 4; i++) {
                float h = (mode == MODE_SINGLE) ? SINGLE_H_DP[i] : BAR_H_DP[i];
                float x = X0_DP + i * PITCH_DP;
                paint.setColor(getColor());
                paint.setAlpha(i < level ? 255 : Math.round(255 * INACTIVE_ALPHA));
                rect.set(barsOx + x * k, oy + (baseY - h) * k,
                        barsOx + (x + BAR_W_DP) * k, oy + baseY * k);
                canvas.drawRoundRect(rect, rad * k, rad * k, paint);
            }
        }

        @Override
        public void setAlpha(int alpha) {
        }

        @Override
        public void setColorFilter(ColorFilter cf) {
        }

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }

    // ---------------------------------------------------------------- 标签

    private static final java.util.Map<String, Path[]> PATHS =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static Path[] pathsFor(String key) {
        Path[] ps = PATHS.get(key);
        if (ps != null) return ps;
        SignalLabelPaths.Glyph g = SignalLabelPaths.MAP.get(key);
        if (g == null) return new Path[0];
        ps = new Path[g.paths.length];
        for (int i = 0; i < g.paths.length; i++) {
            ps[i] = SvgPath.parse(g.paths[i]);
        }
        PATHS.put(key, ps);
        return ps;
    }

    private static int intField(Object o, String name) {
        try {
            Field f = o.getClass().getDeclaredField(name);
            f.setAccessible(true);
            return f.getInt(o);
        } catch (Throwable t) {
            return 0;
        }
    }

}

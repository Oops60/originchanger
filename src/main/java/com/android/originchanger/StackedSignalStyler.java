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

    /* ---- 几何（dp）---- 取自主题包 vivo_stacked_*.png（49×36px @3x）实测 */
    private static final float VIEW_W_DP = 16.33f;
    private static final float VIEW_H_DP = 12f;
    private static final float BAR_W_DP = 2.8f;
    private static final float PITCH_DP = 4.44f;
    private static final float X0_DP = 0f;
    private static final float INACTIVE_ALPHA = 70f / 255f;   // 主题包里未点亮条 alpha=70
    /** 上排 4 根递增圆头竖条：11/14/18/22 px @3x → dp，底边在 21px = 7.0dp */
    private static final float[] BAR_H_DP = {3.67f, 4.67f, 6.0f, 7.33f};
    private static final float BAR_BASE_DP = 7.0f;
    /** 下排 4 个等大圆点：y 26..35px @3x → 8.67..11.67dp */
    private static final float DOT_DP = 3.0f;
    private static final float DOT_TOP_DP = 8.67f;
    /** 单卡（无下排点）：条占满 0..12dp，18/23/29/36px @3x */
    private static final float[] SINGLE_H_DP = {6.0f, 7.67f, 9.67f, 12.0f};
    private static final float SINGLE_BASE_DP = 11.67f;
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
    /** 槽位 → 网络类型标签键（5G / 4G+ / 5GA ...），来自 StackedEntry.networkTypeDescRes */
    private static final String[] SLOT_LABEL = new String[2];
    private static volatile String TOP_LABEL;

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

            // 网络类型标签（5G / 4G / 5GA ...）：系统在堆叠模式下把独立的
            // vivo_simple_network_type 槽位整个隐藏了，所以从 applyState 的
            // StackedEntry.networkTypeDescRes 拿类型文案，自己画在图标右侧。
            try {
                Class<?> viewCls = Class.forName(
                        "com.vivo.systemui.statusbar.pipeline.mobile.ui.view.StackedStatusBarMobileView", false, cl);
                Class<?> stateCls = Class.forName(
                        "com.vivo.systemui.statusbar.pipeline.mobile.ui.viewmodel.StackedMobileIconState", false, cl);
                Method applyState = viewCls.getDeclaredMethod("applyState", stateCls);
                xposed.hook(applyState).intercept(new XposedInterface.Hooker() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        Object result = chain.proceed();
                        try {
                            Object[] args = chain.getArgs().toArray();
                            if (args.length > 0) onState(chain.getThisObject(), args[0], sink);
                        } catch (Throwable t) {
                            Safety.fail("stacked-state", t);
                        }
                        return result;
                    }
                });
                sink.log(Log.INFO, TAG, "hooked StackedStatusBarMobileView.applyState (stacked label)");
            } catch (Throwable t) {
                sink.log(Log.WARN, TAG, "stacked applyState hook skip: " + t);
            }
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

        int c = StatusBarColor.resolve(iv);
        if (c == 0) c = sampleColor(iv.getDrawable());
        d.color = c;
        d.label = (mode == MODE_BOTTOM) ? null : TOP_LABEL;

        int n = DBG.getAndIncrement();
        if (n < 24) {
            sink.log(Log.INFO, TAG, "stacked draw mode=" + mode + " level=" + level
                    + " row=" + rowIndex(iv) + " slot=" + integer(fSlot, self)
                    + " w=" + d.getIntrinsicWidth() + " h=" + d.getIntrinsicHeight()
                    + " color=" + Integer.toHexString(c) + " stacked=" + stacked + " single=" + single);
        }

        iv.setImageDrawable(d);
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
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();

        BarsDrawable(int mode, int level, float density) {
            this.mode = mode;
            this.level = level;
            this.density = density;
        }

        float labelWidthDp() {
            if (label == null || mode == MODE_BOTTOM) return 0f;
            SignalLabelPaths.Glyph g = SignalLabelPaths.MAP.get(label);
            return g == null ? 0f : g.widthDp;
        }

        @Override
        public int getIntrinsicWidth() {
            return Math.round((VIEW_W_DP + LABEL_GAP_DP + labelWidthDp()) * density);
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
            float boxW = VIEW_W_DP * density;
            float boxH = VIEW_H_DP * density;
            float totalW = (VIEW_W_DP + LABEL_GAP_DP + labelWidthDp()) * density;
            float s = Math.min(b.width() / totalW, b.height() / boxH);
            float ox = b.left + (b.width() - totalW * s) / 2f;
            float oy = b.top + (b.height() - boxH * s) / 2f;

            float rad = BAR_W_DP / 2f;
            float k = s * density;   // dp → px

            // 旧设计「四个感叹号」：上排 4 根递增圆头竖条，双卡下排 4 个等大圆点（只表亮/暗）
            if (mode == MODE_BOTTOM) {
                for (int i = 0; i < 4; i++) {
                    float x = X0_DP + i * PITCH_DP;
                    paint.setColor(color);
                    paint.setAlpha(i < level ? 255 : Math.round(255 * INACTIVE_ALPHA));
                    rect.set(ox + x * k, oy + DOT_TOP_DP * k,
                            ox + (x + DOT_DP) * k, oy + (DOT_TOP_DP + DOT_DP) * k);
                    canvas.drawRoundRect(rect, DOT_DP / 2f * k, DOT_DP / 2f * k, paint);
                }
                return;
            }
            float baseY = (mode == MODE_SINGLE) ? SINGLE_BASE_DP : BAR_BASE_DP;
            for (int i = 0; i < 4; i++) {
                float h = (mode == MODE_SINGLE) ? SINGLE_H_DP[i] : BAR_H_DP[i];
                float x = X0_DP + i * PITCH_DP;
                paint.setColor(color);
                paint.setAlpha(i < level ? 255 : Math.round(255 * INACTIVE_ALPHA));
                rect.set(ox + x * k, oy + (baseY - h) * k,
                        ox + (x + BAR_W_DP) * k, oy + baseY * k);
                canvas.drawRoundRect(rect, rad * k, rad * k, paint);
            }
            // 网络类型标签（5G / 4G / 5GA ...）：矢量路径，画在信号条右侧
            if (label != null && mode != MODE_BOTTOM) {
                SignalLabelPaths.Glyph g = SignalLabelPaths.MAP.get(label);
                if (g != null) {
                    Path[] ps = pathsFor(label);
                    paint.setColor(color);
                    paint.setAlpha(255);
                    canvas.save();
                    canvas.translate(ox + (VIEW_W_DP + LABEL_GAP_DP) * k, oy);
                    canvas.scale(k, k);
                    for (Path p : ps) canvas.drawPath(p, paint);
                    canvas.restore();
                }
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

    /** 把「5G / 4G LTE / 5G+ / H+ ...」归一成 SignalLabelPaths 的键 */
    private static String labelKey(String text) {
        if (text == null) return null;
        String s = text.trim().toUpperCase(java.util.Locale.ROOT).replace(" ", "");
        if (s.isEmpty()) return null;
        if (s.equals("5GA") || s.equals("5G+")) return s;
        if (s.equals("4G+")) return "4G+";
        if (s.equals("H+")) return "H+";
        if (s.equals("1X")) return "1X";
        if (s.startsWith("5G")) return "5G";
        if (s.startsWith("4G") || s.equals("LTE")) return "4G";
        if (s.equals("3G")) return "3G";
        if (s.equals("2G")) return "2G";
        if (s.equals("H")) return "H";
        if (s.equals("E") || s.equals("EDGE")) return "E";
        if (s.equals("G") || s.equals("GPRS")) return "G";
        return null;
    }

    /** applyState 里拿到每张卡的网络类型文案，存成标签键并刷新两行的 drawable */
    private static void onState(Object viewObj, Object state, SignalStyler.LogSink sink) {
        if (!(viewObj instanceof View) || state == null) return;
        View view = (View) viewObj;
        try {
            Object entries = state.getClass().getMethod("getEntries").invoke(state);
            if (!(entries instanceof java.util.List)) return;
            java.util.List<?> list = (java.util.List<?>) entries;
            java.util.Arrays.fill(SLOT_LABEL, null);
            String top = null;
            StringBuilder dbg = new StringBuilder();
            for (Object e : list) {
                if (e == null) continue;
                int slot = intField(e, "slotIndex");
                int desc = intField(e, "networkTypeDescRes");
                String txt = "";
                if (desc != 0) {
                    try {
                        txt = view.getContext().getString(desc);
                    } catch (Throwable ignored) {
                    }
                }
                String key = labelKey(txt);
                if (slot >= 0 && slot < 2) SLOT_LABEL[slot] = key;
                if (top == null) top = key;
                dbg.append(" slot=").append(slot).append(" desc=").append(txt).append(" key=").append(key);
            }
            TOP_LABEL = top;
            if (DBG.getAndIncrement() < 12) {
                sink.log(Log.INFO, TAG, "stacked state label top=" + top + dbg);
            }

            // 类型变了但等级没变时 applyLevelInternal 不会再走，这里主动刷新两行
            int id1 = view.getResources().getIdentifier(
                    "vivo_stacked_mobile_row1", "id", "com.android.systemui");
            int id2 = view.getResources().getIdentifier(
                    "vivo_stacked_mobile_row2", "id", "com.android.systemui");
            for (int id : new int[]{id1, id2}) {
                if (id == 0) continue;
                View r = view.findViewById(id);
                if (!(r instanceof ImageView)) continue;
                BarsDrawable d = OURS.get(r);
                if (d != null) {
                    d.label = (d.mode == MODE_BOTTOM) ? null : TOP_LABEL;
                    ((ImageView) r).setImageDrawable(d);
                }
            }
        } catch (Throwable t) {
            Safety.fail("stacked-state-parse", t);
        }
    }
}

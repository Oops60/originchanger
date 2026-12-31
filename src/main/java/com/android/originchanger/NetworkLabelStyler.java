package com.android.originchanger;

import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.ImageView;

import java.lang.ref.WeakReference;
import java.util.WeakHashMap;

import io.github.libxposed.api.XposedInterface;

/**
 * 网络类型标签（5G / 5GA / 4G ...）矢量化 + 居中定位。
 *
 * 背景：堆叠模式下系统自己在 SimpleNetworkTypeView 里显示标签，走的是主题包位图
 * （vivo_ic_5g_mobiledata_simple.png，56×35 @xxhdpi），放大后发糊；而且槽位里
 * 顶部对齐、紧贴信号条（实测：信号→标签 17px、标签→电池 25px）。
 *
 * 做法：
 *   · 拦 AnimatedImageView.setImageResource(int)：按资源名认出网络类型，
 *     用 SignalLabelPaths 的矢量路径（12dp 视口，与系统 icon 同源）替换位图，
 *     并记住这个 view 的标签键，系统之后若把位图塞回来就再换一次。
 *   · 1×1 占位资源（主题包把非 5G 的类型都做成了透明占位）不替换 —— 保持隐藏。
 *   · 位置：在父容器里取左右邻居（左=信号、右=电池），把标签水平摆到两者正中间
 *     （两侧间距相等），垂直方向对齐左邻居（信号块）的中心。
 */
final class NetworkLabelStyler {

    private static final String TAG = "OriginChanger/NetLabel";
    private static final String CLS_NET_VIEW =
            "com.vivo.systemui.statusbar.pipeline.mobile.ui.view.SimpleNetworkTypeView";
    private static final String CLS_ANIM_IV = "com.android.systemui.statusbar.AnimatedImageView";

    /** 视口高度（dp）—— SignalLabelPaths 的路径坐标就在这个坐标系里 */
    private static final float VIEWPORT_DP = 12f;

    private static final ThreadLocal<Boolean> IN_GUARD = ThreadLocal.withInitial(() -> Boolean.FALSE);
    /** view → 标签键（"5G" / "5GA" ...） */
    private static final WeakHashMap<View, String> KEYS = new WeakHashMap<>();
    private static final WeakHashMap<String, Path[]> PATHS = new WeakHashMap<>();

    private static volatile boolean enabled = true;

    private NetworkLabelStyler() {}

    static void install(XposedInterface xposed, ClassLoader cl, SignalStyler.LogSink sink) {
        try {
            Class<?> aiv = Class.forName(CLS_ANIM_IV_FALLBACK(cl), false, cl);
            java.lang.reflect.Method m = aiv.getMethod("setImageResource", int.class);
            xposed.hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    try {
                        Object self = chain.getThisObject();
                        Object a0 = chain.getArg(0);
                        if (enabled && !Safety.tripped() && !IN_GUARD.get()
                                && self instanceof ImageView && a0 instanceof Integer) {
                            ImageView iv = (ImageView) self;
                            if (isNetLabelView(iv)) {
                                String key = keyForRes(iv, (Integer) a0);
                                if (key != null && replace(iv, key)) {
                                    sink.log(Log.INFO, TAG, "net label vector: " + key);
                                    return null;
                                }
                            }
                        }
                    } catch (Throwable t) {
                        Safety.fail("netlabel-setres", t);
                    }
                    return chain.proceed();
                }
            });
            sink.log(Log.INFO, TAG, "hooked AnimatedImageView.setImageResource (net label vector)");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "net label hook skip: " + t);
        }

        // 系统重设位图（换卡 / 亮暗切换 / 视图重建）时再换回矢量
        try {
            java.lang.reflect.Method m2 = ImageView.class.getDeclaredMethod("setImageDrawable", Drawable.class);
            xposed.hook(m2).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    try {
                        Object self = chain.getThisObject();
                        Object a0 = chain.getArg(0);
                        if (enabled && !Safety.tripped() && !IN_GUARD.get()
                                && self instanceof ImageView && a0 instanceof Drawable
                                && !(a0 instanceof LabelDrawable)) {
                            ImageView iv = (ImageView) self;
                            if (isNetLabelView(iv)) {
                                String key = KEYS.get(iv);
                                if (key != null && replace(iv, key)) {
                                    sink.log(Log.INFO, TAG, "net label re-assert: " + key);
                                    return null;
                                }
                            }
                        }
                    } catch (Throwable t) {
                        Safety.fail("netlabel-setdrawable", t);
                    }
                    return chain.proceed();
                }
            });
            sink.log(Log.INFO, TAG, "hooked ImageView.setImageDrawable (net label re-assert)");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "net label guard skip: " + t);
        }
    }

    private static String CLS_ANIM_IV_FALLBACK(ClassLoader cl) {
        return CLS_ANIM_IV;
    }

    private static boolean isNetLabelView(View v) {
        if (v == null) return false;
        if (CLS_NET_VIEW.equals(v.getClass().getName())) return true;
        ViewParent p = v.getParent();
        return p != null && p.getClass() != null && CLS_NET_VIEW.equals(p.getClass().getName());
    }

    /** 资源名 → 标签键：vivo_ic_5g_mobiledata_simple → 5G；vivo_ic_4g_plus_mobiledata → 4G+ */
    private static String keyForRes(ImageView iv, int resId) {
        if (resId == 0) return null;
        try {
            String name = iv.getResources().getResourceEntryName(resId);
            if (name == null) return null;
            if (!name.startsWith("vivo_ic_") || !name.contains("mobiledata")) return null;
            // 1×1 透明占位（主题包把非 5G 类型都做成占位）→ 不替换，保持隐藏
            Drawable orig = iv.getResources().getDrawable(resId);
            if (orig != null) {
                int w = orig.getIntrinsicWidth();
                int h = orig.getIntrinsicHeight();
                if (w > 0 && h > 0 && w <= 4 && h <= 4) return null;
            }
            String s = name.substring("vivo_ic_".length(), name.indexOf("mobiledata"));
            s = s.replace("_plus", "+").replace("_", "").toUpperCase();
            if (s.endsWith("_")) s = s.substring(0, s.length() - 1);
            return SignalLabelPaths.MAP.containsKey(s) ? s : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 换成矢量 drawable 并重新居中 */
    private static boolean replace(ImageView iv, String key) {
        SignalLabelPaths.Glyph g = SignalLabelPaths.MAP.get(key);
        if (g == null) return false;
        KEYS.put(iv, key);
        int color = colorOf(iv);
        float density = iv.getResources().getDisplayMetrics().density;
        LabelDrawable d = new LabelDrawable(iv, g, color, density);
        IN_GUARD.set(Boolean.TRUE);
        try {
            iv.setImageDrawable(d);
        } finally {
            IN_GUARD.set(Boolean.FALSE);
        }
        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        recenter(iv);
        return true;
    }

    private static int colorOf(ImageView iv) {
        try {
            if (iv.getImageTintList() != null) {
                int c = iv.getImageTintList().getDefaultColor();
                if (c != 0) return c;
            }
        } catch (Throwable ignored) {}
        int c = StatusBarColor.resolve(iv);
        return c != 0 ? c : 0xFFFFFFFF;
    }

    /**
     * 把标签摆到「左邻居右缘」和「右邻居左缘」的正中间，垂直对齐左邻居（信号块）的中心。
     * 用 translation 而不是改 LayoutParams —— 不触发父容器重新排版，也不会被系统重排冲掉。
     */
    static void recenter(final View v) {
        v.post(new Runnable() {
            @Override
            public void run() {
                try {
                    apply(v);
                    // 布局变化（图标增减 / 系统重排）后再校一次
                    v.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
                        @Override
                        public void onLayoutChange(View view, int l, int t, int r, int b,
                                                   int ol, int ot, int or, int ob) {
                            apply(view);
                        }
                    });
                } catch (Throwable t) {
                    Safety.fail("netlabel-recenter", t);
                }
            }
        });
    }

    private static void apply(View v) {
        ViewParent p = v.getParent();
        if (!(p instanceof ViewGroup)) return;
        ViewGroup g = (ViewGroup) p;
        int idx = g.indexOfChild(v);
        if (idx < 0) return;
        View left = null, right = null;
        for (int i = idx - 1; i >= 0; i--) {
            View c = g.getChildAt(i);
            if (c.getVisibility() == View.VISIBLE && c.getWidth() > 0) { left = c; break; }
        }
        for (int i = idx + 1; i < g.getChildCount(); i++) {
            View c = g.getChildAt(i);
            if (c.getVisibility() == View.VISIBLE && c.getWidth() > 0) { right = c; break; }
        }
        if (left == null || right == null) return;
        float leftRight = left.getRight() + left.getTranslationX();
        float rightLeft = right.getLeft() + right.getTranslationX();
        float tx = (leftRight + rightLeft - v.getWidth()) / 2f - v.getLeft();
        float ty = (left.getTop() + left.getTranslationY() + left.getHeight() / 2f)
                - (v.getTop() + v.getHeight() / 2f);
        v.setTranslationX(tx);
        v.setTranslationY(ty);
    }

    /** 矢量网络类型标签 drawable */
    static final class LabelDrawable extends Drawable {
        private final WeakReference<ImageView> host;
        private final SignalLabelPaths.Glyph glyph;
        private final Path[] paths;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float density;
        private int color;

        LabelDrawable(ImageView host, SignalLabelPaths.Glyph glyph, int color, float density) {
            this.host = new WeakReference<>(host);
            this.glyph = glyph;
            this.paths = buildPaths(glyph);
            this.color = color;
            this.density = density;
            paint.setStyle(Paint.Style.FILL);
        }

        private static Path[] buildPaths(SignalLabelPaths.Glyph glyph) {
            Path[] out = new Path[glyph.paths.length];
            for (int i = 0; i < out.length; i++) {
                out[i] = SvgPath.parse(glyph.paths[i]);
            }
            return out;
        }

        @Override
        public void draw(Canvas canvas) {
            Rect b = getBounds();
            if (b.width() <= 0 || b.height() <= 0) return;
            // 颜色跟随宿主的 tint（系统切深色/浅色状态栏时会更新 tint）
            try {
                ImageView iv = host.get();
                if (iv != null && iv.getImageTintList() != null) {
                    int c = iv.getImageTintList().getDefaultColor();
                    if (c != 0) color = c;
                }
            } catch (Throwable ignored) {}
            paint.setColor(color);
            paint.setAlpha(255);
            float wDp = glyph.widthDp;
            float boxW = wDp * density;
            float boxH = VIEWPORT_DP * density;
            float s = Math.min(b.width() / boxW, b.height() / boxH);
            float ox = b.left + (b.width() - boxW * s) / 2f;
            float oy = b.top + (b.height() - boxH * s) / 2f;
            float k = s * density;
            canvas.save();
            canvas.translate(ox, oy);
            canvas.scale(k, k);
            for (Path p : paths) canvas.drawPath(p, paint);
            canvas.restore();
        }

        @Override
        public int getIntrinsicWidth() {
            return Math.round(glyph.widthDp * density);
        }

        @Override
        public int getIntrinsicHeight() {
            return Math.round(VIEWPORT_DP * density);
        }

        @Override
        public void setAlpha(int alpha) {}

        @Override
        public void setColorFilter(ColorFilter cf) {}

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }
}

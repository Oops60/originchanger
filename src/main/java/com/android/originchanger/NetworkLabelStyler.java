package com.android.originchanger;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.ViewTreeObserver;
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

    /** 视口高度（dp）—— SignalLabelPaths 的路径坐标就在这个坐标系里 */
    private static final float VIEWPORT_DP = 12f;

    /**
     * 标签额外水平位移（px）。
     * ⚠ 2027-01-01 之前这里填 -11.5，是在「右邻居错当成 ModernStatusBarWifiView」的
     * 前提下凑出来的补偿值；改成按电池视图居中后应为 0（实测居中本身已准）。
     *
     * 2027-01-01 二次实测：按「信号 view 右缘 ↔ 电池 view 左缘」居中后，墨迹间隙
     * 左 50.5 / 右 30.5（信号 view 的墨迹右缘比 view 右缘内缩 21px，电池墨迹几乎贴 view 左缘）。
     * 改成按墨迹等距居中 → 需要 -10px，实测左 42 / 右 42（fix3.png）。
     * 可用系统属性 debug.oc.label_dx 实时覆盖（root setprop，无需重启 SystemUI）。
     */
    private static final float LABEL_EXTRA_DX = -10f;

    /**
     * 标签额外垂直位移（px）。按左邻居 view 槽位中心对齐后，墨迹仍比信号四格的中心高 2.5px
     * （2027-01-01 实测 5G y 76..114 中心 95.0，信号 y 73..122 中心 97.5）→ 下移 2.5px。
     * 换成屏幕坐标居中后该补偿会自洽（a[1] 已含 translationY），故 2027-01-01 改为 +1（实测居中后
     * 墨迹中心 96.0 vs 信号 97.5，补 1px 到 97）。
     * 可用系统属性 debug.oc.label_dy 实时覆盖。
     */
    private static final float LABEL_EXTRA_DY = 1f;

    private static float labelExtraDx() {
        try {
            String v = (String) Class.forName("android.os.SystemProperties")
                    .getMethod("get", String.class, String.class)
                    .invoke(null, "debug.oc.label_dx", "");
            if (v != null && !v.isEmpty()) return Float.parseFloat(v.trim());
        } catch (Throwable ignored) {
        }
        return LABEL_EXTRA_DX;
    }

    private static float labelExtraDy() {
        try {
            String v = (String) Class.forName("android.os.SystemProperties")
                    .getMethod("get", String.class, String.class)
                    .invoke(null, "debug.oc.label_dy", "");
            if (v != null && !v.isEmpty()) return Float.parseFloat(v.trim());
        } catch (Throwable ignored) {
        }
        return LABEL_EXTRA_DY;
    }

    private static final ThreadLocal<Boolean> IN_GUARD = ThreadLocal.withInitial(() -> Boolean.FALSE);
    /** view → 标签键（"5G" / "5GA" ...） */
    private static final WeakHashMap<View, String> KEYS = new WeakHashMap<>();

    /**
     * 5G / 5GA 用**苹方（SF 风格）位图**，不再用 SignalLabelPaths 的矢量字形
     * （那套是 SystemUI vivo_ic_*_mobiledata_simple.xml 的 vivo 几何，用户明确不要）。
     * 位图取主题包同源的 57×35 素材（模块内嵌 res/drawable-nodpi/label_5g.png，
     * 480dpi 资产：19×11.67dp，墨迹 51×31 → 640dpi 屏上 68×41.3px，与主题包路线一致）。
     * 其余类型（4G / 3G / 2G / E / H...）主题包只有 1×1 占位，仍走矢量。
     */
    private static final float ASSET_DENSITY = 3.0f;
    private static final String MODULE_PKG = "com.android.originchanger";
    private static volatile Bitmap sLabel5g;
    private static volatile android.content.res.Resources sModRes;

    private static Bitmap glyphBitmap(ImageView iv, String key) {
        if (!"5G".equals(key) && !"5GA".equals(key)) return null;
        if (sLabel5g != null) return sLabel5g;
        try {
            android.content.res.Resources r = moduleRes(iv);
            if (r == null) return null;
            android.graphics.drawable.Drawable d = r.getDrawable(R.drawable.label_5g, null);
            if (d instanceof android.graphics.drawable.BitmapDrawable) {
                Bitmap b = ((android.graphics.drawable.BitmapDrawable) d).getBitmap();
                if (b != null) {
                    sLabel5g = b;
                    return b;
                }
            }
        } catch (Throwable t) {
            // 位图取不到就退回矢量，不影响功能
        }
        return null;
    }

    private static android.content.res.Resources moduleRes(ImageView iv) {
        if (sModRes != null) return sModRes;
        try {
            android.content.Context mc = iv.getContext().createPackageContext(MODULE_PKG,
                    android.content.Context.CONTEXT_IGNORE_SECURITY
                            | android.content.Context.CONTEXT_INCLUDE_CODE);
            sModRes = mc.getResources();
        } catch (Throwable ignored) {
        }
        return sModRes;
    }

    private static volatile boolean enabled = true;

    private NetworkLabelStyler() {}

    static void install(XposedInterface xposed, ClassLoader cl, SignalStyler.LogSink sink) {
        try {
            java.lang.reflect.Method m = ImageView.class.getDeclaredMethod("setImageResource", int.class);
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

        installNative(xposed, cl, sink);
    }

    private static final String CLS_ICON_CONTAINER =
            "com.android.systemui.statusbar.phone.StatusIconContainer";

    /**
     * 原生摆位入口：hook StatusIconContainer.calculateIconTranslations()。
     * 容器算完每个图标的 x 之后，我们把标签的 ViewState.mXTranslation 改成目标值，
     * 容器自己的 applyToView/animateTo 就会把标签摆过去（和它自己的图标走同一条路径）。
     */
    static void installNative(XposedInterface xposed, ClassLoader cl, SignalStyler.LogSink sink) {
        try {
            Class<?> c = Class.forName(CLS_ICON_CONTAINER, false, cl);
            java.lang.reflect.Method m = c.getDeclaredMethod("calculateIconTranslations");
            xposed.hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object r = chain.proceed();
                    try {
                        Object self = chain.getThisObject();
                        if (enabled && !Safety.tripped() && self instanceof ViewGroup) {
                            placeNative((ViewGroup) self);
                        }
                    } catch (Throwable t) {
                        Safety.fail("netlabel-native", t);
                    }
                    return r;
                }
            });
            sink.log(Log.INFO, TAG, "hooked StatusIconContainer.calculateIconTranslations");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "container hook skip: " + t);
        }
    }

    /** 容器的图标状态对象（ViewState）存在标签 view 的 status_bar_view_state_tag 上 */
    private static Object stateOf(View v) {
        try {
            int id = v.getResources().getIdentifier(
                    "status_bar_view_state_tag", "id", "com.android.systemui");
            if (id != 0) return v.getTag(id);
        } catch (Throwable t) {
        }
        return null;
    }

    /**
     * 把标签的 ViewState.mXTranslation 改成「信号右缘 ↔ 电池左缘 墨迹居中」的位置。
     * 以前是在 preDraw 里每帧写 translationX —— 容器自己用 StatusIconState.applyToView /
     * animateTo 写同一个属性，两边抢：切换时落点会抖（实测 1108 / 1111 / 1118 三种）。
     */
    private static void placeNative(ViewGroup g) {
        View v = null;
        for (int i = 0; i < g.getChildCount(); i++) {
            View c = g.getChildAt(i);
            if (CLS_NET_VIEW.equals(c.getClass().getName())) { v = c; break; }
        }
        if (v == null || v.getVisibility() != View.VISIBLE || v.getWidth() <= 0) return;
        int idx = g.indexOfChild(v);
        View left = null;
        for (int i = idx - 1; i >= 0; i--) {
            View c = g.getChildAt(i);
            String cn = c.getClass().getName();
            if (c.getVisibility() == View.VISIBLE && c.getWidth() > 0
                    && (cn.contains("Mobile") || cn.contains("Signal"))) {
                left = c;
                break;
            }
        }
        if (left == null) {
            for (int i = idx - 1; i >= 0; i--) {
                View c = g.getChildAt(i);
                if (c.getVisibility() == View.VISIBLE && c.getWidth() > 0 && !isWifiView(c)) {
                    left = c;
                    break;
                }
            }
        }
        if (left == null) return;
        ImageView iv = findLabelIv(v);
        if (iv == null) return;
        android.graphics.drawable.Drawable dd = iv.getDrawable();
        if (!(dd instanceof LabelDrawable)) return;
        float[] ink = ((LabelDrawable) dd).inkInBounds();
        View battery = findBatteryUp(g);
        if (battery == null) return;
        int[] a = new int[2], l2 = new int[2], b2 = new int[2], g2 = new int[2];
        iv.getLocationOnScreen(a);
        left.getLocationOnScreen(l2);
        battery.getLocationOnScreen(b2);
        g.getLocationOnScreen(g2);
        float inkL = a[0] + iv.getPaddingLeft() + ink[0];
        float inkR = a[0] + iv.getPaddingLeft() + ink[2];
        float dx = (l2[0] + left.getWidth() + b2[0] - (inkR - inkL)) / 2f - inkL + labelExtraDx();
        if (g.getWidth() > 0) {
            float minInk = g2[0] + 1, maxInk = g2[0] + g.getWidth() - 1;
            if (inkL + dx < minInk) dx = minInk - inkL;
            if (inkR + dx > maxInk) dx = maxInk - inkR;
        }
        float target = v.getTranslationX() + dx;
        Object st = stateOf(v);
        if (st != null) {
            try {
                java.lang.reflect.Field f = st.getClass().getField("mXTranslation");
                f.setFloat(st, target);
            } catch (Throwable t) {
            }
        }
        v.setTranslationX(target);
    }

    /** 从 g 往上找，返回第一个含「电池视图」的子树里的电池视图（vivo 的是 Vivo*BatteryIconView） */
    private static View findBatteryUp(ViewGroup g) {
        View p = g;
        for (int depth = 0; depth < 8 && p != null; depth++) {
            View b = findBattery(p);
            if (b != null) return b;
            p = (p.getParent() instanceof View) ? (View) p.getParent() : null;
        }
        return null;
    }

    private static View findBattery(View root) {
        if (root == null) return null;
        if (root.getClass().getName().contains("Battery")) return root;
        if (root instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) root;
            for (int i = 0; i < g.getChildCount(); i++) {
                View r = findBattery(g.getChildAt(i));
                if (r != null) return r;
            }
        }
        return null;
    }

    /** Wi-Fi 图标视图（关 Wi-Fi 时它仍占位/可见，不能当作标签的邻居） */
    private static boolean isWifiView(View v) {
        if (v == null) return false;
        String n = v.getClass().getName();
        return n.contains("Wifi") || n.contains("WiFi") || n.contains("WLAN");
    }

    private static boolean isNetLabelView(View v) {
        if (v == null) return false;
        if (CLS_NET_VIEW.equals(v.getClass().getName())) return true;
        ViewParent p = v.getParent();
        for (int depth = 0; p instanceof View && depth < 5; depth++) {
            if (CLS_NET_VIEW.equals(p.getClass().getName())) return true;
            p = p.getParent();
        }
        return false;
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

    /** 换成矢量/位图 drawable 并重新居中 */
    private static boolean replace(ImageView iv, String key) {
        SignalLabelPaths.Glyph g = SignalLabelPaths.MAP.get(key);
        if (g == null) return false;
        KEYS.put(iv, key);
        int color = colorOf(iv);
        float density = iv.getResources().getDisplayMetrics().density;
        Bitmap bmp = glyphBitmap(iv, key);
        LabelDrawable d = (bmp != null)
                ? new LabelDrawable(iv, bmp, color, density)
                : new LabelDrawable(iv, g, color, density);
        IN_GUARD.set(Boolean.TRUE);
        try {
            iv.setImageDrawable(d);
        } finally {
            IN_GUARD.set(Boolean.FALSE);
        }
        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        recenter(iv);
        if (labelDebug()) {
            markText("replace", "key=" + key + " bmp=" + (bmp != null)
                    + " intrinsic=" + d.getIntrinsicWidth() + "x" + d.getIntrinsicHeight()
                    + " view=" + iv.getWidth() + "x" + iv.getHeight()
                    + " ink=" + java.util.Arrays.toString(d.inkInBounds()));
        }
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

    /** 已经挂过布局监听的 view（避免每次 replace 都 add，监听器越堆越多）。 */
    private static final WeakHashMap<View, Boolean> sArmed = new WeakHashMap<>();
    /** 每个标签 view 当前的 preDraw 监听（换 VTO 时要先摘旧的）。 */
    private static final WeakHashMap<View, ViewTreeObserver.OnPreDrawListener> sPre =
            new WeakHashMap<>();

    /**
     * 把标签摆到「左邻居右缘」和「右邻居左缘」的正中间，垂直对齐左邻居（信号块）的中心。
     * 用 translation 而不是改 LayoutParams —— 不触发父容器重新排版，也不会被系统重排冲掉。
     *
     * ⚠ 时机（2027-01-01 两次修）：
     *   1) 以前在 post() 里挂监听 → 当前帧画完才执行，切换瞬间先按系统槽位画一帧。
     *   2) 改成「一次性 preDraw」后用户仍报「每次偏的位置都不一样」：Wi‑Fi↔数据切换时
     *      信号块会挪位，而标签自己的布局 bounds 往往不变（onLayoutChange 不触发），
     *      只在切换那一帧算一次就会落在中间位置。→ 现在 preDraw **常驻**，
     *      每帧绘制前重算（ViewTreeObserver 随窗口销毁，不泄漏）。
     */
    static void recenter(final View inner) {
        final View v = netView(inner);
        if (v == null) return;
        try {
            unclip(v);
            if (sArmed.put(v, Boolean.TRUE) == null) {
                v.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
                    @Override
                    public void onLayoutChange(View view, int l, int t, int r, int b,
                                               int ol, int ot, int or, int ob) {
                        apply(view);
                    }
                });
            }
            armPreDraw(v);
        } catch (Throwable t) {
            Safety.fail("netlabel-recenter", t);
        }
    }

    /**
     * 平移后的 iv 会画到父容器外面：若这条父链上有 clipChildren/clipToPadding，
     * 切换过渡期（容器 bounds 还没稳定）就会把标签左边裁掉一块 → 沿链把剪裁关掉。
     */
    private static void unclip(View v) {
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            if (vg.getClipChildren() || vg.getClipToPadding()) {
                vg.setClipChildren(false);
                vg.setClipToPadding(false);
            }
        }
        ViewParent p = v.getParent();
        for (int i = 0; i < 5; i++) {
            if (!(p instanceof ViewGroup)) break;
            ViewGroup vg = (ViewGroup) p;
            if (vg.getClipChildren() || vg.getClipToPadding()) {
                vg.setClipChildren(false);
                vg.setClipToPadding(false);
            }
            p = vg.getParent();
        }
    }

    /** 常驻 preDraw：绘制前每帧重算，保证切换过渡的每一帧都居中。 */
    private static void armPreDraw(final View v) {
        if (!v.isAttachedToWindow()) {
            v.post(new Runnable() {
                @Override
                public void run() {
                    armPreDraw(v);
                }
            });
            return;
        }
        final ViewTreeObserver vto = v.getViewTreeObserver();
        ViewTreeObserver.OnPreDrawListener old = sPre.remove(v);
        if (old != null) {
            try {
                if (vto.isAlive()) vto.removeOnPreDrawListener(old);
            } catch (Throwable ignored) {}
        }
        ViewTreeObserver.OnPreDrawListener l = new ViewTreeObserver.OnPreDrawListener() {
            @Override
            public boolean onPreDraw() {
                try {
                    apply(v);
                } catch (Throwable t) {
                    Safety.fail("netlabel-predraw", t);
                }
                return true;
            }
        };
        vto.addOnPreDrawListener(l);
        sPre.put(v, l);
    }

    /** 真正的槽位视图：SimpleNetworkTypeView（里面那个 ImageView 只是它的孩子，没有兄弟图标） */
    private static View netView(View v) {
        if (v == null) return null;
        if (CLS_NET_VIEW.equals(v.getClass().getName())) return v;
        ViewParent p = v.getParent();
        for (int depth = 0; p instanceof View && depth < 5; depth++) {
            if (CLS_NET_VIEW.equals(p.getClass().getName())) return (View) p;
            p = p.getParent();
        }
        return v;
    }

    private static void apply(View v) {
        // 每帧都会走到这里（preDraw 常驻）→ 不可见/没布局时立刻返回，别做无用功
        if (v == null || v.getVisibility() != View.VISIBLE || v.getWidth() <= 0) return;
        if (labelDebug()) markText("hier", hier(v));
        ViewParent p = v.getParent();
        if (!(p instanceof ViewGroup)) return;
        ViewGroup g = (ViewGroup) p;
        int idx = g.indexOfChild(v);
        if (idx < 0) return;
        View left = null, right = null;
        for (int i = idx - 1; i >= 0; i--) {
            View c = g.getChildAt(i);
            if (c.getVisibility() == View.VISIBLE && c.getWidth() > 0 && !isWifiView(c)) {
                left = c;
                break;
            }
        }
        // 优先用「信号块」当左基准：切换过渡期里别的兄弟（网速文本等）可能短暂可见，
        // 抓错基准会让每次切换落在不同的位置（用户 2027-01-01 报「每次偏的位置都不一样」）。
        for (int i = idx - 1; i >= 0; i--) {
            View c = g.getChildAt(i);
            String cn = c.getClass().getName();
            if (c.getVisibility() == View.VISIBLE && c.getWidth() > 0
                    && (cn.contains("Mobile") || cn.contains("Signal"))) {
                left = c;
                break;
            }
        }
        for (int i = idx + 1; i < g.getChildCount(); i++) {
            View c = g.getChildAt(i);
            // ⚠ 关 Wi-Fi 时 ModernStatusBarWifiView 仍然 VISIBLE/有宽度（只是画空），
            //   它紧跟在信号后面；把它当右邻居会把标签夹在「信号↔Wi-Fi 空位」之间，
            //   看起来就是 5G 贴着信号、离电池很远（2027-01-01 实测 dx 偏 41px）。
            if (c.getVisibility() == View.VISIBLE && c.getWidth() > 0 && !isWifiView(c)) {
                right = c;
                break;
            }
        }
        if (left == null) return;
        ImageView iv = findLabelIv(v);
        if (iv == null) return;
        android.graphics.drawable.Drawable dd = iv.getDrawable();
        if (!(dd instanceof LabelDrawable)) return;
        float[] ink = ((LabelDrawable) dd).inkInBounds();
        // 右边界用「电池视图」而不是兄弟节点：标签的兄弟只有 [信号][标签][Wi-Fi]，
        // 电池在更外层的容器里（见 netlabel.hier.mark）。
        View battery = findBatteryUp(g);
        if (battery == null) return;
        int[] a = new int[2], l2 = new int[2], b2 = new int[2];
        iv.getLocationOnScreen(a);
        left.getLocationOnScreen(l2);
        battery.getLocationOnScreen(b2);
        float inkL = a[0] + iv.getPaddingLeft() + ink[0];
        float inkR = a[0] + iv.getPaddingLeft() + ink[2];
        float inkT = a[1] + iv.getPaddingTop() + ink[1];
        float inkB = a[1] + iv.getPaddingTop() + ink[3];
        float leftRight = l2[0] + left.getWidth();
        float rightLeft = b2[0];
        float dx = (leftRight + rightLeft - (inkR - inkL)) / 2f - inkL + labelExtraDx();
        float dy = (l2[1] + left.getHeight() / 2f) - (inkT + inkB) / 2f + labelExtraDy();
        // 过渡期布局可能是中间态：算出来的 dx 若把墨迹推出父容器范围，先夹回去，
        // 否则会被父容器的剪裁切掉一角（用户 2027-01-01 报「切换时 wifi 和 5G 左边被裁切」）。
        int[] g2 = new int[2];
        g.getLocationOnScreen(g2);
        if (g.getWidth() > 0) {
            float minInk = g2[0] + 1;
            float maxInk = g2[0] + g.getWidth() - 1;
            if (inkL + dx < minInk) dx = minInk - inkL;
            if (inkR + dx > maxInk) dx = maxInk - inkR;
        }
        // X 方向交给容器原生摆位（installNative → placeNative），这里不再写 translationX：
        // StatusIconContainer 通过 StatusIconState.applyToView/animateTo 自己写这个属性，
        // 每帧在 preDraw 里抢会抖（实测切换时落点 1108 / 1111 / 1118 三种）。
        // Y 方向容器不碰（StatusIconContainer 里没有 mYTranslation），直接平移微调。
        v.setTranslationY(v.getTranslationY() + dy);
        if (labelDebug()) {
            markText("hier", hier(v));
            markText("geom", "v=" + v.getClass().getName()
                    + " screen=[" + a[0] + "," + a[1] + "]"
                    + " pad=" + iv.getPaddingLeft() + "," + iv.getPaddingTop()
                    + " bounds=" + dd.getBounds().toShortString()
                    + " intrinsic=" + dd.getIntrinsicWidth() + "x" + dd.getIntrinsicHeight()
                    + "\nink=" + java.util.Arrays.toString(ink)
                    + " inkL=" + inkL + " inkR=" + inkR
                    + "\nleft=" + left.getClass().getSimpleName()
                    + " screen=[" + l2[0] + "," + l2[1] + "] w=" + left.getWidth() + " h=" + left.getHeight()
                    + "\nbattery=" + battery.getClass().getSimpleName()
                    + " screen=[" + b2[0] + "," + b2[1] + "] w=" + battery.getWidth()
                    + "\ndx=" + dx + " dy=" + dy);
        }
    }

    /** 调试：把标签往上 3 层的祖先链 + 各层子节点（类名/坐标/translation/可见性）dump 出来 */
    private static String hier(View v) {
        StringBuilder sb = new StringBuilder();
        View p = (v.getParent() instanceof View) ? (View) v.getParent() : null;
        int level = 0;
        while (p != null && level < 3) {
            sb.append("L").append(level).append(" ").append(p.getClass().getName())
                    .append(" [").append(p.getLeft()).append(",").append(p.getTop()).append("][")
                    .append(p.getRight()).append(",").append(p.getBottom()).append("]")
                    .append(" tx=").append(p.getTranslationX())
                    .append(" w=").append(p.getWidth()).append(" h=").append(p.getHeight()).append("\n");
            if (p instanceof ViewGroup) {
                ViewGroup vg = (ViewGroup) p;
                for (int i = 0; i < vg.getChildCount(); i++) {
                    View c = vg.getChildAt(i);
                    sb.append("    c").append(i).append(" ").append(c.getClass().getSimpleName())
                            .append(" [").append(c.getLeft()).append("][").append(c.getRight()).append("]")
                            .append(" tx=").append(c.getTranslationX())
                            .append(" vis=").append(c.getVisibility())
                            .append(" w=").append(c.getWidth()).append(" h=").append(c.getHeight())
                            .append(c == v ? "  <== v" : "").append("\n");
                }
            }
            p = (p.getParent() instanceof View) ? (View) p.getParent() : null;
            level++;
        }
        return sb.toString();
    }

    private static boolean labelDebug() {
        try {
            return "1".equals(System.getProperty("debug.oc.label_debug"))
                    || "1".equals(System.getProperty("debug.oc.label_debug", "0"))
                    || "1".equals(getDebugProp());
        } catch (Throwable t) {
            return false;
        }
    }

    private static String getDebugProp() {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Object o = sp.getMethod("get", String.class, String.class)
                    .invoke(null, "debug.oc.label_debug", "0");
            return o == null ? "0" : o.toString();
        } catch (Throwable t) {
            return "0";
        }
    }

    private static void markText(String name, String text) {
        try {
            java.io.File dir = new java.io.File(
                    "/data/user_de/0/com.android.systemui/originchanger/");
            if (!dir.exists()) dir.mkdirs();
            java.io.File f = new java.io.File(dir, "netlabel." + name + ".mark");
            java.io.FileWriter w = new java.io.FileWriter(f);
            try {
                w.write(text == null ? "null" : text);
            } finally {
                w.close();
            }
        } catch (Throwable ignored) {
        }
    }

    /** 在槽位子树里找到装着矢量标签的那个 ImageView */
    private static ImageView findLabelIv(View v) {
        if (v instanceof ImageView) {
            android.graphics.drawable.Drawable d = ((ImageView) v).getDrawable();
            if (d instanceof LabelDrawable) return (ImageView) v;
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                ImageView r = findLabelIv(g.getChildAt(i));
                if (r != null) return r;
            }
        }
        return null;
    }

    /** 矢量网络类型标签 drawable */
    static final class LabelDrawable extends Drawable {
        private final WeakReference<ImageView> host;
        private final SignalLabelPaths.Glyph glyph;
        private final Path[] paths;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float density;
        private final android.graphics.RectF inkDp = new android.graphics.RectF();
        /** 非空 = 位图模式（5G/5GA 苹方），此时 glyph/paths 为 null */
        private final Bitmap bmp;
        private final RectF inkBmp = new RectF();
        private android.content.res.ColorStateList tintList;
        private int tintColor = 0;
        private int color;

        LabelDrawable(ImageView host, SignalLabelPaths.Glyph glyph, int color, float density) {
            this.host = new WeakReference<>(host);
            this.glyph = glyph;
            this.paths = buildPaths(glyph);
            this.bmp = null;
            this.color = color;
            this.density = density;
            paint.setStyle(Paint.Style.FILL);
            android.graphics.RectF tmp = new android.graphics.RectF();
            for (Path p : paths) {
                p.computeBounds(tmp, true);
                if (inkDp.isEmpty()) inkDp.set(tmp);
                else inkDp.union(tmp);
            }
        }

        /** 位图模式：墨迹矩形从 alpha 通道实测（素材自带留白，不能拿整张图当墨迹） */
        LabelDrawable(ImageView host, Bitmap bmp, int color, float density) {
            this.host = new WeakReference<>(host);
            this.glyph = null;
            this.paths = null;
            this.bmp = bmp;
            this.color = color;
            this.density = density;
            paint.setStyle(Paint.Style.FILL);
            try {
                int w = bmp.getWidth(), h = bmp.getHeight();
                int minX = w, minY = h, maxX = -1, maxY = -1;
                int[] row = new int[w];
                for (int y = 0; y < h; y++) {
                    bmp.getPixels(row, 0, w, 0, y, w, 1);
                    for (int x = 0; x < w; x++) {
                        if ((row[x] >>> 24) != 0) {
                            if (x < minX) minX = x;
                            if (x > maxX) maxX = x;
                            if (y < minY) minY = y;
                            if (y > maxY) maxY = y;
                        }
                    }
                }
                if (maxX >= minX) inkBmp.set(minX, minY, maxX + 1, maxY + 1);
                else inkBmp.set(0, 0, w, h);
            } catch (Throwable ignored) {
                inkBmp.set(0, 0, bmp.getWidth(), bmp.getHeight());
            }
        }

        /** 位图模式的固有尺寸（px）：素材按 480dpi 计 → 19×11.67dp */
        private float boxW() {
            return bmp.getWidth() * density / ASSET_DENSITY;
        }

        private float boxH() {
            return bmp.getHeight() * density / ASSET_DENSITY;
        }

        /** 矢量墨迹在 drawable bounds 里的实际矩形（相对 bounds.left/top，px） */
        float[] inkInBounds() {
            Rect b = getBounds();
            if (bmp != null) {
                float bw = boxW(), bh = boxH();
                float s = Math.min(b.width() / bw, b.height() / bh);
                float ox = (b.width() - bw * s) / 2f;
                float oy = (b.height() - bh * s) / 2f;
                float k = s * density / ASSET_DENSITY;
                return new float[]{
                        ox + inkBmp.left * k, oy + inkBmp.top * k,
                        ox + inkBmp.right * k, oy + inkBmp.bottom * k};
            }
            float boxW = glyph.widthDp * density;
            float boxH = VIEWPORT_DP * density;
            float s = Math.min(b.width() / boxW, b.height() / boxH);
            float ox = (b.width() - boxW * s) / 2f;
            float oy = (b.height() - boxH * s) / 2f;
            float k = s * density;
            return new float[]{
                    ox + inkDp.left * k, oy + inkDp.top * k,
                    ox + inkDp.right * k, oy + inkDp.bottom * k};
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
            // 颜色：优先用系统经 setTintList 灌进来的 tint（反色的唯一真值）
            try {
                if (tintColor == 0) {
                    ImageView iv = host.get();
                    if (iv != null && iv.getImageTintList() != null) {
                        int c = iv.getImageTintList().getDefaultColor();
                        if (c != 0) color = c;
                    }
                }
            } catch (Throwable ignored) {}
            paint.setColor(tintColor != 0 ? tintColor : color);
            paint.setAlpha(255);
            if (bmp != null) {
                float bw = boxW(), bh = boxH();
                float s = Math.min(b.width() / bw, b.height() / bh);
                float ox = b.left + (b.width() - bw * s) / 2f;
                float oy = b.top + (b.height() - bh * s) / 2f;
                paint.setColorFilter(new PorterDuffColorFilter(
                        tintColor != 0 ? tintColor : color, PorterDuff.Mode.SRC_IN));
                canvas.drawBitmap(bmp, null, new RectF(ox, oy, ox + bw * s, oy + bh * s), paint);
                paint.setColorFilter(null);
                return;
            }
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
            return bmp != null ? Math.round(boxW()) : Math.round(glyph.widthDp * density);
        }

        @Override
        public int getIntrinsicHeight() {
            return bmp != null ? Math.round(boxH()) : Math.round(VIEWPORT_DP * density);
        }

        @Override
        public void setAlpha(int alpha) {}

        @Override
        public void setColorFilter(ColorFilter cf) {}

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }

        @Override
        public void setTintList(android.content.res.ColorStateList tint) {
            this.tintList = tint;
            applyTintState();
        }

        @Override
        public void setTint(int c) {
            if (android.graphics.Color.alpha(c) == 0) return;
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
                if (tintColor != 0) { tintColor = 0; invalidateSelf(); }
                return;
            }
            int c;
            try {
                c = tintList.getColorForState(getState(), 0);
            } catch (Throwable t) {
                return;
            }
            if (android.graphics.Color.alpha(c) == 0) c = 0;
            if (tintColor == c) return;
            tintColor = c;
            invalidateSelf();
        }
    }
}

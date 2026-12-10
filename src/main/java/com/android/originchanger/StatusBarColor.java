package com.android.originchanger;

import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.ImageView;
import android.widget.TextView;

import java.lang.ref.WeakReference;
import java.util.ArrayDeque;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.regex.Pattern;

/**
 * 状态栏前景色（图标黑 / 白）判定。
 *
 * ══════════════════════════════════════════════════════════════════
 * 取证结论（iqoo15 OS7 反编译，2026-11-04）
 * ══════════════════════════════════════════════════════════════════
 *
 * 1) 信号图标的颜色**不是**由资源图决定，而是 ImageView 的 tint list：
 *
 *    MobileIconBinder$bind$2.onIconTintChanged(int tint, int inverseTint)
 *        $iconView.setImageTintList(ColorStateList.valueOf(tint));   // ← 只用了第 1 个
 *        $networkTypeView.setImageTintList(...);                      // 同值
 *        $activityIn / $activityOut / $roamingView ...                // 同值
 *
 * 2) 这个 tint 从哪来：ModernStatusBarView.onDarkChangedWithContrast(areas, iconTint, contrast)
 *        tint = DarkIconDispatcher.getTint(areas, this, iconTint)
 *        binding.onIconTintChanged(tint, getInverseTint(...))
 *
 *    ⇒ **同一个容器里，信号/箭头/漫游/制式图标拿到的是同一个值**。
 *      只要我们也用这个值，就不可能出现「只有信号反色」。
 *
 * 3) getTint 的实现（smali 实证）：
 *        isInAreas(areas, view) ? tint : -1        // 不在反色区域内 = 纯白
 *
 * 4) 电池视图（VivoBatteryIconBaseView.onDarkChanged）里有
 *        mTextColor = DarkIconDispatcher.getTint(areas, this, mIconTint)
 *    这是它自己算好的最终文字色，直接读，比自己按 mDarkIntensity 猜稳得多。
 *
 * ══════════════════════════════════════════════════════════════════
 * 为什么以前会「跟别的部件反过来」
 * ══════════════════════════════════════════════════════════════════
 * 旧实现有一条「时钟文字色优先」的链路，且 tint 解析会**丢掉纯白**：
 *   · 深色状态栏的正确颜色就是白，被当成「没有信息」丢弃；
 *   · 于是掉进 last / 时钟兜底，时钟又可能是锁屏那个（常驻白色、或被 GONE 的父容器
 *     藏着但自身仍报 VISIBLE），于是一整段时期读到的是反的；
 *   · 一旦 last 存成黑色，深色栏下就没有任何一条链路能把它改回白 —— 表现就是
 *     「老是反的」，而且只有我们自己接管过的图标会反。
 *
 * 现在：**tint 是唯一权威，纯白也是有效值**，其余全部降级为「tint 完全取不到时」的兜底。
 */
final class StatusBarColor {

    private static final String TAG = "BatteryHollow";

    /** 23:27 / 9:05 / 23:27:10 这类时间文本 */
    private static final Pattern TIME = Pattern.compile("^\\s*\\d{1,2}[:：]\\d{2}.*$");

    private static WeakReference<View> clockRef = new WeakReference<>(null);

    /**
     * 系统给每个 ModernStatusBarView 算好的 tint（onDarkChangedWithContrast 里 getTint 的结果）。
     * 按 view 存 —— 状态栏不同区域（状态栏 / 锁屏 / 控制中心）可以有不同的反色区域，
     * 用一个全局值会串味，这正是以前「时对时错」的来源之一。
     */
    private static final Map<View, Integer> VIEW_TINT = new WeakHashMap<>();

    /** 每个目标 view 上次确认的颜色（只用于该 view 自己，绝不跨 view 复用） */
    private static final Map<View, Integer> LAST = new WeakHashMap<>();

    /** 不知道属于哪个 view 时的全局兜底（电池等拿不到自己 tint 的场景） */
    private static volatile int globalLast = 0;

    /**
     * 系统广播给状态栏图标的真值色（0 = 还没收到）。
     * 来源：DarkIconDispatcherImpl.applyDark(DarkReceiver) → onDarkChanged(areas, darkIntensity, mIconTint)
     */
    private static volatile int sysTint = 0;
    private static volatile float sysIntensity = -1f;

    private StatusBarColor() {}

    static int systemTint() {
        return sysTint;
    }

    static float systemIntensity() {
        return sysIntensity;
    }

    /** 兼容旧调用：全局最近一次确认的颜色 */
    static int last() {
        return globalLast;
    }

    // ══════════════════════════════════════════════════════════════
    //  hook：缓存系统真值
    // ══════════════════════════════════════════════════════════════

    /**
     * 挂 ModernStatusBarView.onDarkChangedWithContrast + DarkIconDispatcherImpl.applyDark。
     *
     * 前者能拿到**每个 view 各自**的 tint（含 tintAreas 的区域差异），
     * 后者只作为全局兜底与 intensity 来源。
     */
    static void installSystemTintHook(io.github.libxposed.api.XposedInterface xposed,
                                      ClassLoader cl) {
        // A) 首选：ModernStatusBarView.onDarkChangedWithContrast(ArrayList, int, int)
        try {
            Class<?> viewCls = Class.forName(
                    "com.android.systemui.statusbar.pipeline.shared.ui.view.ModernStatusBarView",
                    false, cl);
            Class<?> dispatcher = Class.forName(
                    "com.android.systemui.plugins.DarkIconDispatcher", false, cl);
            final java.lang.reflect.Method getTint = dispatcher.getMethod(
                    "getTint", java.util.Collection.class, View.class, int.class);
            java.lang.reflect.Method target = viewCls.getDeclaredMethod(
                    "onDarkChangedWithContrast", java.util.ArrayList.class, int.class, int.class);

            xposed.hook(target).intercept(new io.github.libxposed.api.XposedInterface.Hooker() {
                @Override
                public Object intercept(io.github.libxposed.api.XposedInterface.Chain chain)
                        throws Throwable {
                    Object r = chain.proceed();
                    try {
                        Object self = chain.getThisObject();
                        Object areas = chain.getArg(0);
                        Object base = chain.getArg(1);
                        if (self instanceof View && base instanceof Integer) {
                            Object t = getTint.invoke(null, areas, self, base);
                            if (t instanceof Integer) {
                                int c = (Integer) t;
                                synchronized (VIEW_TINT) {
                                    if (Color.alpha(c) != 0) {
                                        VIEW_TINT.put((View) self, c);
                                    } else {
                                        VIEW_TINT.remove(self);
                                    }
                                }
                                if (Color.alpha(c) != 0) {
                                    sysTint = c;
                                    globalLast = c;
                                }
                            }
                        }
                    } catch (Throwable ignored) {}
                    return r;
                }
            });
        } catch (Throwable t) {
            android.util.Log.w(TAG, "hook onDarkChangedWithContrast skip: " + t);
        }

        // B) 兜底：DarkIconDispatcherImpl.applyDark 里的 mIconTint / mDarkIntensity
        try {
            Class<?> cls = Class.forName(
                    "com.android.systemui.statusbar.phone.DarkIconDispatcherImpl", false, cl);
            Class<?> receiver = Class.forName(
                    "com.android.systemui.plugins.DarkIconDispatcher$DarkReceiver", false, cl);
            java.lang.reflect.Method m = cls.getDeclaredMethod("applyDark", receiver);

            xposed.hook(m).intercept(new io.github.libxposed.api.XposedInterface.Hooker() {
                @Override
                public Object intercept(io.github.libxposed.api.XposedInterface.Chain chain)
                        throws Throwable {
                    Object r = chain.proceed();
                    try {
                        Object self = chain.getThisObject();
                        int tint = readIntField(self, "mIconTint", 0);
                        float di = readFloatField(self, "mDarkIntensity", -1f);
                        if (Color.alpha(tint) != 0) {
                            sysTint = tint;
                            if (globalLast == 0) globalLast = tint;
                        }
                        sysIntensity = di;
                    } catch (Throwable ignored) {}
                    return r;
                }
            });
        } catch (Throwable t) {
            android.util.Log.w(TAG, "hook DarkIconDispatcherImpl skip: " + t);
        }
    }

    private static int readIntField(Object o, String name, int def) {
        try {
            java.lang.reflect.Field f = field(o.getClass(), name);
            return f == null ? def : f.getInt(o);
        } catch (Throwable t) {
            return def;
        }
    }

    private static float readFloatField(Object o, String name, float def) {
        try {
            java.lang.reflect.Field f = field(o.getClass(), name);
            return f == null ? def : f.getFloat(o);
        } catch (Throwable t) {
            return def;
        }
    }

    /** 反射字段缓存：取色在每次换图/每帧都可能走，不能反复 getDeclaredField */
    private static final Map<String, java.lang.reflect.Field> FIELD_CACHE = new java.util.HashMap<>();
    private static final java.util.Set<String> FIELD_MISSING = new java.util.HashSet<>();

    private static java.lang.reflect.Field field(Class<?> cls, String name) {
        String key = cls.getName() + '#' + name;
        synchronized (FIELD_CACHE) {
            java.lang.reflect.Field cached = FIELD_CACHE.get(key);
            if (cached != null) return cached;
            if (FIELD_MISSING.contains(key)) return null;
        }
        Class<?> c = cls;
        while (c != null) {
            try {
                java.lang.reflect.Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                synchronized (FIELD_CACHE) {
                    FIELD_CACHE.put(key, f);
                }
                return f;
            } catch (NoSuchFieldException ignored) {
                c = c.getSuperclass();
            } catch (Throwable t) {
                break;
            }
        }
        synchronized (FIELD_CACHE) {
            FIELD_MISSING.add(key);
        }
        return null;
    }

    // ══════════════════════════════════════════════════════════════
    //  解析
    // ══════════════════════════════════════════════════════════════

    /**
     * 解析「这个 ImageView 此刻的图标色」。
     *
     * 顺序（越靠前越权威）：
     *   1) 本 view 的 imageTintList —— 系统亲手设进来的最终色，与同容器其他图标同源
     *   2) 同容器兄弟图标的 tint —— 万一我们这张的 tint 被清掉了（箭头/制式还在）
     *   3) hook 缓存的 per-view tint —— 区域不同也能对上
     *   4) DarkIconDispatcher 全局广播
     *   5) 采样系统原图（已被我们接管时为 0）
     *   6) 状态栏时钟文字色（**降级为兜底**，且排除锁屏/通知栏头部时钟）
     *   7) 本 view 上次确认值 / 全局上次值
     *   8) 纯白
     */
    static int resolve(ImageView iv) {
        int c = 0;
        String from = "none";
        try {
            if (iv != null) {
                c = viewTint(iv);
                if (c != 0) from = "tint";
                if (c == 0) {
                    c = siblingTint(iv);
                    if (c != 0) from = "sibling";
                }
                if (c == 0) {
                    c = inheritedTint(iv);
                    if (c != 0) from = "hook";
                }
            }
            if (c == 0 && sysTint != 0) {
                c = sysTint;
                from = "dispatch";
            }
            if (c == 0 && iv != null) {
                c = sample(iv);
                if (c != 0) from = "sample";
            }
            if (c == 0 && iv != null) {
                c = clock(iv);
                if (c != 0) from = "clock";
            }
            if (c == 0 && iv != null) {
                c = lastOf(iv);
                if (c != 0) from = "last";
            }
            if (c == 0) {
                c = globalLast;
                if (c != 0) from = "global";
            }
            if (c == 0) {
                c = Color.WHITE;
                from = "default";
            }
        } catch (Throwable t) {
            c = Color.WHITE;
        }
        remember(iv, c);
        int n = DBG.getAndIncrement();
        if (n < 60) {
            android.util.Log.i(TAG, "color#" + n + " via=" + from
                    + " -> #" + Integer.toHexString(c));
        }
        return c;
    }

    private static final java.util.concurrent.atomic.AtomicInteger DBG =
            new java.util.concurrent.atomic.AtomicInteger(0);

    /** 本 view 的 tint list 颜色；纯白也算有效值（深色栏的正确值就是白） */
    private static int viewTint(ImageView iv) {
        if (iv == null) return 0;
        try {
            ColorStateList t = iv.getImageTintList();
            if (t == null) return 0;
            int c = t.getColorForState(iv.getDrawableState(), 0);
            if (Color.alpha(c) == 0) return 0;
            return c;
        } catch (Throwable t) {
            return 0;
        }
    }

    /**
     * 同容器里**系统自己画**的图标（制式 / 上下行箭头 / 漫游）的 tint。
     * 自检用：这个值和我们的绘制色不一致，就说明反色了。
     */
    static int siblingTintFor(View v) {
        return siblingTint(v);
    }

    /** 同容器兄弟 ImageView 的 tint（箭头 / 制式 / 漫游图标都是同一个值） */
    private static int siblingTint(View v) {        View cur = v;
        for (int depth = 0; depth < 4 && cur != null; depth++) {
            ViewParent p = cur.getParent();
            if (!(p instanceof ViewGroup)) break;
            ViewGroup g = (ViewGroup) p;
            int n = Math.min(g.getChildCount(), 16);
            for (int i = 0; i < n; i++) {
                View c = g.getChildAt(i);
                if (c == v || !(c instanceof ImageView)) continue;
                int col = viewTint((ImageView) c);
                if (col != 0) return col;
            }
            cur = g;
        }
        return 0;
    }

    /** hook 缓存的 tint：沿父链找最近一个记录过的 ModernStatusBarView */
    private static int inheritedTint(View v) {
        View cur = v;
        for (int i = 0; i < 8 && cur != null; i++) {
            Integer c;
            synchronized (VIEW_TINT) {
                c = VIEW_TINT.get(cur);
            }
            if (c != null && Color.alpha(c) != 0) return c;
            ViewParent p = cur.getParent();
            cur = (p instanceof View) ? (View) p : null;
        }
        return 0;
    }

    private static int lastOf(View v) {
        if (v == null) return 0;
        synchronized (LAST) {
            Integer c = LAST.get(v);
            return c == null ? 0 : c;
        }
    }

    private static void remember(View v, int c) {
        if (c == 0 || Color.alpha(c) == 0) return;
        globalLast = c;
        if (v != null) {
            synchronized (LAST) {
                LAST.put(v, c);
            }
        }
    }

    /**
     * 非 ImageView 的部件（电池）用这个：读它自己算好的最终色。
     *
     * VivoBatteryIconBaseView.onDarkChanged 里
     *     mTextColor = DarkIconDispatcher.getTint(areas, this, mIconTint)
     * 就是它给数字/图标用的颜色，直接读，别按 mDarkIntensity 猜方向。
     *
     * @return 0 = 完全取不到
     */
    static int colorOf(Object view) {
        int c = fieldInt(view, "mTextColor");
        if (Color.alpha(c) == 0) c = 0;
        if (c == 0) c = fieldInt(view, "mIconTint");
        if (Color.alpha(c) == 0) c = 0;
        if (c == 0 && view instanceof View) c = inheritedTint((View) view);
        if (c == 0) c = sysTint;
        if (c == 0) c = globalLast;
        if (c != 0) remember(null, c);
        return c;
    }

    private static int fieldInt(Object o, String name) {
        if (o == null) return 0;
        try {
            java.lang.reflect.Field f = field(o.getClass(), name);
            return f == null ? 0 : f.getInt(o);
        } catch (Throwable ignored) {}
        return 0;
    }

    /** 颜色是深色（=> 浅色状态栏，图标用黑） */
    static boolean isDark(int c) {
        int r = (c >> 16) & 0xFF, g = (c >> 8) & 0xFF, b = c & 0xFF;
        return (r * 299 + g * 587 + b * 114) / 1000 <= 140;
    }

    /**
     * 诊断用：一次把各条链路的值都打出来，真机上一条日志就能定位是谁错了。
     */
    static String describe(ImageView iv) {
        StringBuilder sb = new StringBuilder();
        sb.append("tint=").append(hex(viewTint(iv)));
        sb.append(" sib=").append(hex(siblingTint(iv)));
        sb.append(" hook=").append(hex(inheritedTint(iv)));
        sb.append(" dispatch=").append(hex(sysTint));
        sb.append(" di=").append(sysIntensity);
        sb.append(" clock=").append(hex(iv == null ? 0 : clock(iv)));
        sb.append(" last=").append(hex(lastOf(iv)));
        sb.append(" global=").append(hex(globalLast));
        return sb.toString();
    }

    private static String hex(int c) {
        return c == 0 ? "-" : "#" + Integer.toHexString(c);
    }

    // ══════════════════════════════════════════════════════════════
    //  兜底：采样
    // ══════════════════════════════════════════════════════════════

    /**
     * 取一个信号图标的**屏幕真值**颜色（把整个 ImageView 画一遍）。
     * 已被我们接管时返回 0 —— 那时候 tint 链路必然可用，不需要它。
     */
    static int sample(ImageView iv) {
        if (iv == null) return 0;
        try {
            Drawable cur = iv.getDrawable();
            if (cur == null || cur instanceof StackedBarsDrawable) return 0;

            int c = renderView(iv);
            if (c == 0) c = sampleDrawable(iv, cur);
            return c;
        } catch (Throwable t) {
            return 0;
        }
    }

    private static int renderView(ImageView iv) {
        int w = iv.getWidth();
        int h = iv.getHeight();
        if (w <= 0 || h <= 0) return 0;
        if (w > 320 || h > 320) return 0;

        Bitmap bm = null;
        try {
            bm = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(bm);
            iv.draw(c);

            int[] px = new int[w * h];
            bm.getPixels(px, 0, w, 0, 0, w, h);

            int r = 0, g = 0, b = 0, n = 0;
            for (int p : px) {
                if ((p >>> 24) >= 200) {
                    r += (p >> 16) & 0xFF;
                    g += (p >> 8) & 0xFF;
                    b += p & 0xFF;
                    n++;
                }
            }
            if (n == 0) return 0;
            return 0xFF000000 | ((r / n) << 16) | ((g / n) << 8) | (b / n);
        } catch (Throwable t) {
            return 0;
        } finally {
            if (bm != null) bm.recycle();
        }
    }

    static int sampleDrawable(ImageView iv, Drawable d) {
        if (d == null) return 0;
        if (d instanceof StackedBarsDrawable) return 0;
        try {
            Drawable src = applyIconTint(iv, d);
            return averageColor(src);
        } catch (Throwable t) {
            return 0;
        }
    }

    private static Drawable applyIconTint(ImageView iv, Drawable d) {
        if (iv == null) return d;
        ColorStateList tint;
        try {
            tint = iv.getImageTintList();
        } catch (Throwable t) {
            return d;
        }
        if (tint == null) return d;
        int tc = tint.getColorForState(iv.getDrawableState(), 0);
        if (Color.alpha(tc) == 0) return d;

        Drawable copy = null;
        try {
            Drawable.ConstantState cs = d.getConstantState();
            if (cs != null) copy = cs.newDrawable();
        } catch (Throwable ignored) {}
        if (copy == null) return d;

        try {
            copy = copy.mutate();
            copy.setTintList(tint);
            if (iv.getImageTintMode() != null) copy.setTintMode(iv.getImageTintMode());
            return copy;
        } catch (Throwable t) {
            return d;
        }
    }

    private static int averageColor(Drawable d) {
        int w = d.getIntrinsicWidth();
        int h = d.getIntrinsicHeight();
        if (w <= 0 || h <= 0) { w = 48; h = 48; }
        if (w > 96 || h > 96) {
            float s = 96f / Math.max(w, h);
            w = Math.max(8, Math.round(w * s));
            h = Math.max(8, Math.round(h * s));
        }

        Rect old = d.copyBounds();
        Bitmap bm = null;
        try {
            bm = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(bm);
            d.setBounds(0, 0, w, h);
            d.draw(c);

            int[] px = new int[w * h];
            bm.getPixels(px, 0, w, 0, 0, w, h);

            int r = 0, g = 0, b = 0, n = 0;
            for (int p : px) {
                if ((p >>> 24) >= 200) {
                    r += (p >> 16) & 0xFF;
                    g += (p >> 8) & 0xFF;
                    b += p & 0xFF;
                    n++;
                }
            }
            if (n == 0) return 0;
            return 0xFF000000 | ((r / n) << 16) | ((g / n) << 8) | (b / n);
        } catch (Throwable t) {
            return 0;
        } finally {
            if (bm != null) bm.recycle();
            d.setBounds(old);
        }
    }

    // ══════════════════════════════════════════════════════════════
    //  最后兜底：状态栏时钟文字色（已加严，只认状态栏里的时钟）
    // ══════════════════════════════════════════════════════════════

    static int clock(View any) {
        try {
            View cached = clockRef.get();
            if (isUsable(cached) && looksLikeStatusBarClock(cached)) {
                int c = textColor(cached);
                if (c != 0) return c;
            }
            View root = any == null ? null : any.getRootView();
            if (!(root instanceof ViewGroup)) return 0;

            View found = walk(root);
            if (found == null) return 0;
            clockRef = new WeakReference<>(found);
            return textColor(found);
        } catch (Throwable t) {
            return 0;
        }
    }

    private static int textColor(View v) {
        if (!(v instanceof TextView)) return 0;
        int c = ((TextView) v).getCurrentTextColor();
        if (Color.alpha(c) < 200) return 0;
        return c | 0xFF000000;
    }

    private static boolean isUsable(View v) {
        return v != null && v.isAttachedToWindow() && v.isShown()
                && v.getVisibility() == View.VISIBLE && v.getWidth() > 0;
    }

    /**
     * 只认状态栏自己的时钟。
     *
     * 锁屏大时钟 / 通知栏头部时钟不跟状态栏图标同色（也不在同一个 tintArea 里），
     * 以前把它们当成取色源，正是「反色」的另一半原因。
     */
    private static boolean looksLikeStatusBarClock(View v) {
        View cur = v;
        for (int i = 0; i < 24 && cur != null; i++) {
            String n = cur.getClass().getName();
            if (n.contains("Keyguard") || n.contains("ShadeHeader")
                    || n.contains("NotificationShade") || n.contains("QSPanel")) {
                return false;
            }
            ViewParent p = cur.getParent();
            cur = (p instanceof View) ? (View) p : null;
        }
        return true;
    }

    private static View walk(View root) {
        ArrayDeque<View> q = new ArrayDeque<>();
        q.add(root);
        int guard = 0;
        while (!q.isEmpty() && guard++ < 400) {
            View v = q.poll();
            try {
                if (v instanceof TextView
                        && TIME.matcher(String.valueOf(((TextView) v).getText())).matches()
                        && isUsable(v) && looksLikeStatusBarClock(v)) {
                    return v;
                }
            } catch (Throwable ignored) {}
            if (v instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) v;
                int n = g.getChildCount();
                for (int i = 0; i < n && i < 80; i++) {
                    View c = g.getChildAt(i);
                    if (c != null) q.add(c);
                }
            }
        }
        return null;
    }
}

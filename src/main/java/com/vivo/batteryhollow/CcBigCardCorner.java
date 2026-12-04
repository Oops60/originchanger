package com.vivo.batteryhollow;

import android.util.Log;
import android.view.View;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * 只调「最上面两个大组件」的圆角（连接卡 + 媒体卡），其余磁贴不动。
 *
 * ── 背景 ──────────────────────────────────────────────
 * 控制中心所有圆角统一来自 VivoColorAndCornerPicker.getTileClipRadiusValue()，
 * 档位 0/1/2/3 → 6/18/25/31dp。CcTileRoundness 已把档位锁到 3（31dp），
 * 于是 4 格大卡与小磁贴同半径，大卡视觉上圆角偏大。
 *
 * iOS 控制中心的大卡片圆角约为 27~28pt，比 vivo 的 31dp 略小。
 * 用户要求：只把最上面两个 4 格大卡的圆角调小一点，其余保持不变。
 *
 * ── 做法 ──────────────────────────────────────────────
 * 用 vivo 自带的单视图材质圆角 API，就地改这两个卡的圆角：
 *   VivoMaterialBlurDelegator.setMaterialCornerRadius(View, CornerRadius)
 * 不改全局档位、不动其他磁贴、不叠层、不自绘背景。
 *
 * 目标卡：
 *   连接卡 VivoSuperQSConnectGroupTileViewImpl（4 个开关的大卡）
 *   媒体卡 VivoQs4x2MixWidgetController.set4x2MixWidget(View)
 *
 * 安全：全 chain.proceed()、反射 try/catch、Safety 断路器；失败仅打日志。
 */
final class CcBigCardCorner {

    private static final String TAG = "CcBigCorner";

    /** 目标圆角：28dp（iOS 大卡量级；vivo 原 31dp，小 3dp「一点」） */
    private static final float TARGET_RADIUS_DP = 28f;

    private static final String CLS_CONNECT_TILE =
            "com.vivo.systemuiplugin.systemui.qs.tileimpl.os7.VivoSuperQSConnectGroupTileViewImpl";
    private static final String CLS_MIX_CONTROLLER =
            "com.vivo.systemuiplugin.systemui.qs.VivoQs4x2MixWidgetController";
    private static final String CLS_DELEGATOR = "com.vivo.blur.VivoMaterialBlurDelegator";
    private static final String CLS_CORNER = "com.vivo.aospblur.model.CornerRadius";

    interface LogSink {
        void log(int priority, String tag, String msg);
    }

    private CcBigCardCorner() {}

    static void install(final XposedInterface xposed, final ClassLoader pluginCl,
                        final LogSink sink) {
        if (xposed == null || pluginCl == null) return;
        int ok = 0;
        ok += hookConnectTile(xposed, pluginCl, sink) ? 1 : 0;
        ok += hookMediaCard(xposed, pluginCl, sink) ? 1 : 0;
        sink.log(Log.INFO, TAG, "CcBigCardCorner installed, hooked=" + ok + "/2, radius="
                + TARGET_RADIUS_DP + "dp");
        mark(ok > 0 ? "installed-" + ok : "installed-0");
    }

    // ---------------------------------------------------------------- 连接卡

    private static boolean hookConnectTile(final XposedInterface xposed,
                                           final ClassLoader pluginCl, final LogSink sink) {
        try {
            final Class<?> cls = Class.forName(CLS_CONNECT_TILE, false, pluginCl);
            Method m = findMethod(cls, "onAttachedToWindow");
            if (m == null) {
                sink.log(Log.WARN, TAG, "connect tile: onAttachedToWindow not found");
                return false;
            }
            xposed.hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object r = chain.proceed();
                    try {
                        Object self = chain.getThisObject();
                        if (self instanceof View) {
                            applyRadius((View) self, "connect", sink, pluginCl);
                        }
                    } catch (Throwable t) {
                        Safety.fail("big-corner-connect", t);
                    }
                    return r;
                }
            });
            sink.log(Log.INFO, TAG, "hooked connect card onAttachedToWindow");
            return true;
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "hookConnectTile skip: " + t);
            return false;
        }
    }

    // ---------------------------------------------------------------- 媒体卡

    private static boolean hookMediaCard(final XposedInterface xposed,
                                         final ClassLoader pluginCl, final LogSink sink) {
        try {
            final Class<?> cls = Class.forName(CLS_MIX_CONTROLLER, false, pluginCl);
            Method target = null;
            for (Method m : cls.getDeclaredMethods()) {
                String n = m.getName();
                if (!n.contains("set4x2MixWidget")) continue;
                Class<?>[] p = m.getParameterTypes();
                // 取「参数里带 View」的那个重载
                for (Class<?> c : p) {
                    if (View.class.isAssignableFrom(c)) {
                        target = m;
                        break;
                    }
                }
                if (target != null) break;
            }
            if (target == null) {
                sink.log(Log.WARN, TAG, "media card: set4x2MixWidget not found");
                return false;
            }
            final int viewArgIndex = indexOfViewArg(target);
            xposed.hook(target).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object r = chain.proceed();
                    try {
                        Object v = chain.getArg(viewArgIndex);
                        if (v instanceof View) {
                            applyRadius((View) v, "media", sink, pluginCl);
                        }
                    } catch (Throwable t) {
                        Safety.fail("big-corner-media", t);
                    }
                    return r;
                }
            });
            sink.log(Log.INFO, TAG, "hooked media card " + target.getName()
                    + " (view arg #" + viewArgIndex + ")");
            return true;
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "hookMediaCard skip: " + t);
            return false;
        }
    }

    private static int indexOfViewArg(Method m) {
        Class<?>[] p = m.getParameterTypes();
        for (int i = 0; i < p.length; i++) {
            if (View.class.isAssignableFrom(p[i])) return i;
        }
        return 0;
    }

    // ---------------------------------------------------------------- 圆角

    /**
     * 覆盖该卡圆角。
     *
     * 实测结论（13:24 View 树 dump）：
     *   连接卡的结构是
     *     VivoSuperQSGroupTileViewImpl
     *       └ FrameLayout
     *           └ VivoEffectSimpleView   ← 玻璃层，background = null
     *   玻璃由 vivo 材质引擎渲染，没有 drawable 可改圆角；而
     *   VivoMaterialBlurDelegator.setMaterialCornerRadius 需要的
     *   com.vivo.aospblur.model.CornerRadius 运行期无可用构造器。
     *
     * 因此改用 View 层裁剪：对玻璃层 setClipToOutline(true) +
     * 自定义 OutlineProvider 指定更小圆角。材质渲染同样会被 clipToOutline 裁剪，
     * 圆角随之变小，且不触碰其他任何磁贴。
     */
    private static void applyRadius(View view, String kind, LogSink sink,
                                    ClassLoader pluginCl) {
        try {
            if (view.getWidth() > 0) {
                Integer last = LAST_W.get(view);
                int sig = view.getWidth() * 31 + view.getHeight();
                if (last != null && last == sig) return;
                LAST_W.put(view, sig);
            }
            final float r = TARGET_RADIUS_DP * view.getResources().getDisplayMetrics().density;
            StringBuilder dump = new StringBuilder();
            int hits = clipGlass(view, r, 0, dump);
            DUMP.put(kind, dump.toString());
            mark(kind + "-clip-" + hits);
            if (hits == 0) {
                sink.log(Log.WARN, TAG, kind + ": no glass view clipped, tree=" + dump);
            } else {
                sink.log(Log.INFO, TAG, kind + ": clipped " + hits
                        + " glass view(s) to " + TARGET_RADIUS_DP + "dp");
            }
        } catch (Throwable t) {
            Safety.fail("big-corner-apply", t);
        }
    }

    private static final java.util.Map<String, String> DUMP =
            new java.util.HashMap<String, String>();

    /** 找到该卡最外层的玻璃 View（VivoEffectSimpleView 或首个有实背景的子 View）并裁剪。 */
    private static int clipGlass(View v, final float r, int depth, StringBuilder dump) {
        try {
            if (depth > 5) return 0;
            String name = v.getClass().getSimpleName();
            if (dump.length() < 700) dump.append(depth).append(':').append(name).append(' ');

            // 命中玻璃层：最外层的 VivoEffectSimpleView（含子磁贴内部的则跳过）
            if (name.contains("EffectSimpleView")) {
                v.setOutlineProvider(new android.view.ViewOutlineProvider() {
                    @Override
                    public void getOutline(View view, android.graphics.Outline o) {
                        o.setRoundRect(0, 0, view.getWidth(), view.getHeight(), r);
                    }
                });
                v.setClipToOutline(true);
                v.invalidateOutline();
                return 1;
            }
            if (v instanceof android.view.ViewGroup) {
                android.view.ViewGroup g = (android.view.ViewGroup) v;
                for (int i = 0; i < Math.min(g.getChildCount(), 8); i++) {
                    View c = g.getChildAt(i);
                    if (c == null) continue;
                    int h = clipGlass(c, r, depth + 1, dump);
                    if (h > 0) return h;   // 只取最外层那一个，避免影响内部小磁贴
                }
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }

    private static final java.util.Map<View, Integer> LAST_W =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<View, Integer>());

    /**
     * 候选 ClassLoader。
     * ⚠ CornerRadius / VivoMaterialBlurDelegator 都在 SystemUI 主 dex（com.vivo.*），
     *   而卡片 View 来自插件 ClassLoader —— 用 view.getClass().getClassLoader()
     *   找不到它们（已实测 CornerRadius class unavailable）。
     *   模块自身由 LSPosed 注入到 systemui 进程，本类 ClassLoader 即可见 SystemUI 类。
     */
    private static ClassLoader[] loaders(ClassLoader pluginCl) {
        java.util.LinkedHashSet<ClassLoader> set = new java.util.LinkedHashSet<>();
        // pluginCl 优先：QsGlassStyler 已证明它能加载 SystemUI 侧的 com.vivo.* 类
        // （VivoDynamicBlurBg），其 parent 即 SystemUI ClassLoader。
        set.add(pluginCl);
        set.add(CcBigCardCorner.class.getClassLoader());
        set.add(ClassLoader.getSystemClassLoader());
        java.util.ArrayList<ClassLoader> out = new java.util.ArrayList<>();
        for (ClassLoader cl : set) {
            if (cl != null) out.add(cl);
        }
        return out.toArray(new ClassLoader[0]);
    }

    /** 诊断：把每个候选 loader 的加载结果拼成字符串。 */
    private static String probe(String clsName, ClassLoader pluginCl) {
        StringBuilder sb = new StringBuilder();
        int i = 0;
        for (ClassLoader cl : loaders(pluginCl)) {
            String tag = i == 0 ? "pluginCl" : i == 1 ? "moduleCl" : "sysCl";
            try {
                Class.forName(clsName, false, cl);
                sb.append(tag).append("=OK ");
            } catch (Throwable t) {
                sb.append(tag).append('=').append(t.getClass().getSimpleName()).append(' ');
            }
            i++;
        }
        return sb.toString().trim();
    }

    private static Class<?> findClass(String name, ClassLoader pluginCl) {
        for (ClassLoader cl : loaders(pluginCl)) {
            try {
                return Class.forName(name, true, cl);
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static Object newCorner(ClassLoader pluginCl, float r) {
        Class<?> c = findClass(CLS_CORNER, pluginCl);
        if (c == null) return null;
        for (Constructor<?> ctor : c.getDeclaredConstructors()) {
            Class<?>[] p = ctor.getParameterTypes();
            boolean allFloat = p.length > 0;
            for (Class<?> x : p) {
                if (x != float.class) { allFloat = false; break; }
            }
            if (!allFloat) continue;
            try {
                ctor.setAccessible(true);
                Object[] args = new Object[p.length];
                for (int i = 0; i < args.length; i++) args[i] = r;
                return ctor.newInstance(args);
            } catch (Throwable t) {
                LAST_ERR = "ctor(" + p.length + "f): " + t;
            }
        }
        return null;
    }

    /** 最近一次构造失败的描述，用于诊断日志。 */
    private static volatile String LAST_ERR;

    private static String ctorSig(ClassLoader pluginCl) {
        Class<?> c = findClass(CLS_CORNER, pluginCl);
        if (c == null) return "cls=null";
        StringBuilder sb = new StringBuilder();
        for (Constructor<?> ctor : c.getDeclaredConstructors()) {
            sb.append('(');
            for (Class<?> p : ctor.getParameterTypes()) sb.append(p.getSimpleName()).append(',');
            sb.append(") ");
        }
        return sb.toString().trim();
    }

    private static Method findSetMaterialCornerRadius(ClassLoader pluginCl) {
        Class<?> d = findClass(CLS_DELEGATOR, pluginCl);
        Class<?> cr = findClass(CLS_CORNER, pluginCl);
        if (d == null || cr == null) return null;
        try {
            return d.getDeclaredMethod("setMaterialCornerRadius", View.class, cr);
        } catch (Throwable t) {
            return null;
        }
    }

    private static Method findMethod(Class<?> c, String name) {
        while (c != null) {
            try {
                return c.getDeclaredMethod(name);
            } catch (Throwable ignored) {
            }
            c = c.getSuperclass();
        }
        return null;
    }

    private static void mark(String suffix) {
        try {
            java.io.File dir = new java.io.File(
                    "/data/user_de/0/com.android.systemui/batteryhollow/");
            if (!dir.exists()) dir.mkdirs();
            java.io.File f = new java.io.File(dir, "bigcorner." + safe(suffix) + ".mark");
            java.io.FileWriter w = new java.io.FileWriter(f);
            try {
                w.write(String.valueOf(System.currentTimeMillis()));
            } finally {
                w.close();
            }
        } catch (Throwable ignored) {
        }
    }

    private static String safe(String s) {
        if (s == null) return "x";
        StringBuilder sb = new StringBuilder();
        for (char c : s.toCharArray()) {
            sb.append(Character.isLetterOrDigit(c) || c == '-' ? c : '_');
        }
        return sb.toString();
    }
}

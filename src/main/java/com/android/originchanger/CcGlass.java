package com.android.originchanger;

import android.content.Context;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.WeakHashMap;

import io.github.libxposed.api.XposedInterface;

/**
 * 移植自原模块 QsToolbar.glassBg / glassDefaultBg / glassResetMaterial /
 * glassHandlerFor / glassAction：给自绘卡片挂上系统「液态玻璃」材质
 * （VivoEffectSimpleView + VivoThreeLayerMaterialParamsKt 的材质参数）。
 */
final class CcGlass {

    private static final String CLS_EFFECT = "com.vivo.systemuiplugin.systemui.qs.ui.VivoEffectSimpleView";
    private static final String CLS_PARAMS = "com.vivo.systemuiplugin.systemui.qs.ui.VivoThreeLayerMaterialParamsKt";
    private static final String CLS_HANDLER = "com.vivo.systemuiplugin.systemui.qs.ui.effect.EffectActionHandler";
    private static final String CLS_QSUTILS = "com.vivo.systemuiplugin.systemui.qs.utils.QsUtils";
    private static final String CLS_DELEGATOR = "com.vivo.blur.VivoMaterialBlurDelegator";
    private static final String CLS_APPLIER =
            "com.vivo.systemuiplugin.systemui.qs.utils.effect.BlurEffectApplier";

    private static Object sHandler;
    private static ClassLoader sHandlerCl;
    private static ClassLoader sHostCl;
    private static final WeakHashMap<View, Float> sRadius = new WeakHashMap<>();
    private static final WeakHashMap<Object, String> sMatState = new WeakHashMap<>();
    private static final WeakHashMap<Object, String> sBgState = new WeakHashMap<>();
    private static final WeakHashMap<Object, Boolean> sDayOnly = new WeakHashMap<>();

    /** 宿主的类加载器（vivo QS 插件），玻璃类只在这里能解析到。 */
    static void setHostClassLoader(ClassLoader cl) { sHostCl = cl; }

    /** 由其它 hook（BlurEffectApplier.applyBlurBg / setMaterialRegion 等）查询的目标圆角。 */
    static Float radiusFor(View v) { return v == null ? null : sRadius.get(v); }

    /**
     * 材质层圆角 hook：
     *  · BlurEffectApplier.applyBlurBg(View, ..., float radius)：对自绘玻璃 View 替换半径；
     *  · VivoMaterialBlurDelegator.setMaterialRegion(View, RectF, float)：同上。
     * 只命中 CcGlass 创建并登记过半径的 View，不影响系统其它组件。
     */
    static void installMaterialRadiusHooks(XposedInterface xposed, ClassLoader cl) {
        if (xposed == null || cl == null) return;
        try {
            Class<?> applier = Class.forName(CLS_APPLIER, false, cl);
            for (final Method m : applier.getDeclaredMethods()) {
                if (!"applyBlurBg".equals(m.getName())) continue;
                if (m.getParameterCount() != 6) continue;
                m.setAccessible(true);
                xposed.hook(m).intercept(new XposedInterface.Hooker() {
                    @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        try {
                            Object v = chain.getArg(0);
                            if (v instanceof View) {
                                Float want = sRadius.get((View) v);
                                if (want != null) {
                                    return chain.proceed(new Object[]{
                                            chain.getArg(0), chain.getArg(1), chain.getArg(2),
                                            chain.getArg(3), chain.getArg(4), want});
                                }
                            }
                        } catch (Throwable ignored) {}
                        return chain.proceed();
                    }
                });
                break;
            }
        } catch (Throwable ignored) {}
        try {
            Class<?> deleg = Class.forName(CLS_DELEGATOR, false, cl);
            for (final Method m : deleg.getDeclaredMethods()) {
                if (!"setMaterialRegion".equals(m.getName())) continue;
                Class<?>[] ps = m.getParameterTypes();
                if (ps.length != 3 || !View.class.isAssignableFrom(ps[0])) continue;
                m.setAccessible(true);
                xposed.hook(m).intercept(new XposedInterface.Hooker() {
                    @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        try {
                            Object v = chain.getArg(0);
                            if (v instanceof View) {
                                Float want = sRadius.get((View) v);
                                if (want != null) {
                                    return chain.proceed(new Object[]{
                                            chain.getArg(0), chain.getArg(1), want});
                                }
                            }
                        } catch (Throwable ignored) {}
                        return chain.proceed();
                    }
                });
                break;
            }
        } catch (Throwable ignored) {}
    }

    static boolean has(ClassLoader cl) {
        try { Class.forName(CLS_EFFECT, false, cl); return true; } catch (Throwable t) { return false; }
    }

    private CcGlass() {}

    static Object call(Object obj, String name, Class[] sig, Object[] args) throws Exception {
        Method m = obj.getClass().getMethod(name, sig);
        m.setAccessible(true);
        return m.invoke(obj, args);
    }

    /** 给 parent 底部垫一层系统玻璃，圆角 radius。成功返回 true（调用方应把自己那层半透明背景清掉）。 */
    static boolean apply(Context context, ViewGroup parent, float radius) {
        return apply(context, parent, radius, false);
    }

    /** dayOnly=true：永远用浅色（白天）材质，不随系统深色模式切换。 */
    static boolean apply(Context context, ViewGroup parent, float radius, boolean dayOnly) {
        ClassLoader cl = null;
        try {
            ClassLoader[] cands = new ClassLoader[]{
                    sHostCl,
                    parent.getClass().getClassLoader(),
                    context.getClass().getClassLoader(),
                    Thread.currentThread().getContextClassLoader(),
                    CcGlass.class.getClassLoader()
            };
            for (ClassLoader c : cands) {
                if (c == null) continue;
                try { Class.forName(CLS_EFFECT, false, c); cl = c; break; } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
        if (cl == null) {
            return false;
        }
        try {
            Object o = Class.forName(CLS_EFFECT, false, cl)
                    .getConstructor(Context.class).newInstance(context);
            if (!(o instanceof View)) return false;
            final View v = (View) o;
            call(o, "addViewEffectFlag", new Class[]{int.class}, new Object[]{14});
            try {
                call(o, "useTileRadius", new Class[]{boolean.class}, new Object[]{Boolean.FALSE});
                call(o, "setCustomRadius", new Class[]{float.class, float.class},
                        new Object[]{radius, radius});
            } catch (Throwable ignored) {}
            if (dayOnly) sDayOnly.put(o, Boolean.TRUE);
            resetMaterial(o, false);
            call(o, "setEffectActionHandler",
                    new Class[]{Class.forName(CLS_HANDLER, false, cl)},
                    new Object[]{handlerFor(cl)});
            v.setClickable(false);
            v.setFocusable(false);
            sRadius.put(v, radius);
            parent.addView(v, 0, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
            v.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
                @Override public void onLayoutChange(View vv, int l, int t, int r, int b,
                                                     int ol, int ot, int or, int ob) {
                    if (r - l > 0 && b - t > 0) applyMaterialRadius(vv);
                }
            });
            v.post(new Runnable() {
                @Override public void run() { applyMaterialRadius(v); }
            });
            v.post(new Runnable() {
                @Override public void run() {
                    try {
                        defaultBg(v, Boolean.TRUE.equals(
                                call(v, "supportBlur", new Class[0], new Object[0])));
                    } catch (Throwable ignored) {}
                }
            });
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 材质层圆角：VivoMaterialBlurDelegator.setMaterialCornerSingleRadius(view, px)
     * 内部反射调用 view.setMaterialCornerRadius(float)（落在 material SDK）。
     * 初始化时 setCustomRadius 只写了 helper 字段，材质层仍是默认圆角；这里补一次。
     */
    private static void applyMaterialRadius(View v) {
        Float want = sRadius.get(v);
        if (want == null) return;
        ClassLoader cl = sHandlerCl;
        if (cl == null) return;
        try {
            Class<?> deleg = Class.forName(CLS_DELEGATOR, false, cl);
            Method m = deleg.getMethod("setMaterialCornerSingleRadius",
                    View.class, int.class);
            m.invoke(null, v, Math.round(want));
        } catch (Throwable ignored) {
        }
    }

    private static void defaultBg(Object o, boolean blur) {
        try {
            Object gv = call(o, "getView", new Class[0], new Object[0]);
            if (!(gv instanceof View)) return;
            View v = (View) gv;
            if (blur) {
                if (!"bg0".equals(sBgState.get(o))) {
                    sBgState.put(o, "bg0");
                    v.setBackgroundColor(0);
                }
                return;
            }
            Object um = call(o, "getUiMode", new Class[0], new Object[0]);
            int mode = um instanceof Number ? ((Number) um).intValue() : -1;
            if (Boolean.TRUE.equals(sDayOnly.get(o))) mode = 0;
            Class<?> q = Class.forName(CLS_QSUTILS, false, sHandlerCl);
            Method gm = q.getMethod("getDisabledBgColorRes", int.class, int.class);
            gm.setAccessible(true);
            int color = v.getContext().getColor(
                    ((Number) gm.invoke(null, mode, 1996884298)).intValue());
            String key = "bg" + color;
            if (!key.equals(sBgState.get(o))) {
                sBgState.put(o, key);
                v.setBackgroundColor(color);
            }
        } catch (Throwable ignored) {}
    }

    private static String paramKey(Object o) {
        try {
            StringBuilder sb = new StringBuilder();
            for (Class<?> c = o.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
                Field[] fs = c.getDeclaredFields();
                for (Field f : fs) {
                    if (Modifier.isStatic(f.getModifiers())) continue;
                    f.setAccessible(true);
                    sb.append(f.get(o)).append(',');
                }
            }
            return sb.length() > 0 ? sb.toString() : o.getClass().getName();
        } catch (Throwable t) {
            return o.getClass().getName();
        }
    }

    private static void resetMaterial(Object o, boolean dark) {
        try {
            Class<?> kt = Class.forName(CLS_PARAMS, false, sHandlerCl);
            Object light = kt.getMethod("getQsInActiveMaterialParam").invoke(null);
            Object darkP = kt.getMethod("getQsInActiveMaterialParamDark").invoke(null);
            if (Boolean.TRUE.equals(sDayOnly.get(o))) {
                String dk = "matday" + paramKey(light);
                if (dk.equals(sMatState.get(o))) return;
                sMatState.put(o, dk);
                call(o, "setMaterialParam", new Class[]{light.getClass()},
                        new Object[]{light});
                return;
            }
            String key = "mat" + dark + paramKey(light) + "|" + paramKey(darkP);
            if (key.equals(sMatState.get(o))) return;
            sMatState.put(o, key);
            if (dark) {
                call(o, "setLightAndDarkMaterialParam",
                        new Class[]{light.getClass(), darkP.getClass(), boolean.class},
                        new Object[]{light, darkP, Boolean.FALSE});
            } else {
                call(o, "setLightAndDarkMaterialParam",
                        new Class[]{light.getClass(), darkP.getClass()},
                        new Object[]{light, darkP});
            }
        } catch (Throwable ignored) {}
    }

    private static Object handlerFor(ClassLoader cl) throws Exception {
        if (sHandler != null && sHandlerCl == cl) return sHandler;
        Object p = Proxy.newProxyInstance(cl, new Class[]{Class.forName(CLS_HANDLER, false, cl)},
                new InvocationHandler() {
                    @Override public Object invoke(Object proxy, Method method, Object[] args) {
                        try {
                            if (args != null && args.length == 1 && args[0] != null) action(args[0]);
                        } catch (Throwable ignored) {}
                        return null;
                    }
                });
        sHandler = p;
        sHandlerCl = cl;
        return p;
    }

    private static void action(Object o) {
        try {
            String name = o.getClass().getName();
            if (name.endsWith("$RealTimeBlurChanged")) {
                defaultBg(o.getClass().getField("view").get(o),
                        o.getClass().getField("realTimeBlurState").getBoolean(o));
            } else if (name.endsWith("$UiModeChanged")) {
                Object v = call(o, "getView", new Class[0], new Object[0]);
                boolean blur = Boolean.TRUE.equals(call(o, "getRealTimeBlurState", new Class[0], new Object[0]));
                resetMaterial(v, false);
                defaultBg(v, blur);
            } else if (name.endsWith("$LiquidGlassChanged")) {
                Object v = o.getClass().getField("view").get(o);
                resetMaterial(v, true);
                defaultBg(v, true);
            }
        } catch (Throwable ignored) {}
    }
}

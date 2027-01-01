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

    private static Object sHandler;
    private static ClassLoader sHandlerCl;
    private static ClassLoader sHostCl;
    private static final WeakHashMap<Object, String> sMatState = new WeakHashMap<>();
    private static final WeakHashMap<Object, String> sBgState = new WeakHashMap<>();

    /** 宿主的类加载器（vivo QS 插件），玻璃类只在这里能解析到。 */
    static void setHostClassLoader(ClassLoader cl) { sHostCl = cl; }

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
            CcFlowProbe.append("ccpages.mark", "glass no classloader\n");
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
            resetMaterial(o, false);
            call(o, "setEffectActionHandler",
                    new Class[]{Class.forName(CLS_HANDLER, false, cl)},
                    new Object[]{handlerFor(cl)});
            v.setClickable(false);
            v.setFocusable(false);
            parent.addView(v, 0, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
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
            CcFlowProbe.append("ccpages.mark", "glass fail " + t + "\n");
            return false;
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

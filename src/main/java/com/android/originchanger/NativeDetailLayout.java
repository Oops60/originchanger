package com.android.originchanger;

import android.content.Context;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import java.lang.reflect.Method;

/**
 * 原生详情布局（2026-12-08）—— 用 vivo 自己的 IFakeDetailLayout 做容器。
 *
 * ══════════════════════════════════════════════════════════════
 * 为什么之前会崩溃
 * ══════════════════════════════════════════════════════════════
 *  VivoQSDetail.closeQsDetail() 第 100 行无条件强转：
 *      VivoQsTransitionLayout vtl =
 *              (VivoQsTransitionLayout) mContent.getChildAt(0);
 *  我们塞的是普通 FrameLayout → ClassCastException → SystemUI 崩溃。
 *
 * ══════════════════════════════════════════════════════════════
 * 实测得到的正确做法（PluginExtendProbe 输出）
 * ══════════════════════════════════════════════════════════════
 *  模块 CL 看不到 VivoQsTransitionLayout（moduleCl sees=false），
 *  所以**无法直接继承**。但系统自带三个非抽象的 Fake 详情布局：
 *
 *      FakeWifiDetailLayout        extends BaseDetailLayout
 *      FakeBluetoothDetailLayout   extends BaseDetailLayout
 *      FakeCarsicknessDetailLayout extends BaseDetailLayout
 *      三者都 implements IFakeDetailLayout
 *
 *  且 closeQsDetail 第 111 行对 IFakeDetailLayout 有专门分支：
 *      if (vtl.isAnimating() || !(vtl instanceof IFakeDetailLayout)) { ... }
 *  → 用它们做容器，系统认可的动画/关闭流程全部走原生。
 *
 *  每个都有静态工厂：
 *      convertOrInflate(Context, View recycled, ViewGroup parent,
 *                       DismissCallback cb, boolean force)
 *  内部 LayoutInflater.inflate(系统布局, parent, false)，
 *  布局里带 mRealDetailView（VivoEffectLinearLayout）作为内容区。
 *
 *  我们只需要：拿到实例 → 找到内容容器 → 把系统磁贴 addView 进去。
 *  容器、玻璃、圆角、进出动画、关闭逻辑全部是 vivo 的。
 * ══════════════════════════════════════════════════════════════
 */
final class NativeDetailLayout {

    private static final String TAG = "NativeDetailLayout";

    /** 三个候选（按依赖从少到多）。 */
    private static final String[] FAKE_CLASSES = {
            "com.vivo.systemuiplugin.systemui.qs.carsickness.FakeCarsicknessDetailLayout",
            "com.vivo.systemuiplugin.systemui.qs.bluetooth.FakeBluetoothDetailLayout",
            "com.vivo.systemuiplugin.systemui.qs.wifi.FakeWifiDetailLayout",
    };

    /** BaseDetailLayout 里真正的「详情内容区」字段名。 */
    private static final String F_CONTENT = "mRealDetailView";

    private static final String CLS_DISMISS_CALLBACK =
            "com.vivo.systemuiplugin.systemui.qs.DismissCallback";

    private NativeDetailLayout() {
    }

    private static void mark(String n) {
        try {
            CcGroupExpand.debugMarkStatic(n);
        } catch (Throwable ignored) {
        }
    }

    private static Object getField(Object o, String n) {
        if (o == null) return null;
        Class<?> c = o.getClass();
        while (c != null) {
            try {
                java.lang.reflect.Field f = c.getDeclaredField(n);
                f.setAccessible(true);
                return f.get(o);
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            } catch (Throwable t) {
                return null;
            }
        }
        return null;
    }

    /**
     * 创建原生详情布局实例。
     *
     * @param pluginCl 插件 ClassLoader
     * @param parent   宿主容器（VivoQSDetail.mContent）
     * @return 实例；失败 null
     */
    static Object create(ClassLoader pluginCl, Context ctx, ViewGroup parent) {
        for (String name : FAKE_CLASSES) {
            try {
                Class<?> cls = Class.forName(name, false, pluginCl);
                if (isAbstract(cls)) continue;

                Method factory = findConvertOrInflate(cls, pluginCl);
                if (factory == null) {
                    mark("ndl-no-factory-" + simple(name));
                    continue;
                }
                Object inst = invokeFactory(factory, ctx, parent, pluginCl);
                if (inst != null) {
                    mark("ndl-made-" + simple(name));
                    return inst;
                }
                mark("ndl-factory-null-" + simple(name));
            } catch (Throwable t) {
                mark("ndl-err-" + simple(name) + "-" + t.getClass().getSimpleName());
            }
        }
        return null;
    }

    private static boolean isAbstract(Class<?> c) {
        return java.lang.reflect.Modifier.isAbstract(c.getModifiers());
    }

    private static String simple(String fq) {
        int i = fq.lastIndexOf('.');
        return i >= 0 ? fq.substring(i + 1) : fq;
    }

    /** 找 convertOrInflate(Context, View, ViewGroup, [...], DismissCallback, boolean)。 */
    private static Method findConvertOrInflate(Class<?> cls, ClassLoader pluginCl) {
        for (Method m : cls.getDeclaredMethods()) {
            if (!m.getName().equals("convertOrInflate")) continue;
            if (!java.lang.reflect.Modifier.isStatic(m.getModifiers())) continue;
            Class<?>[] ps = m.getParameterTypes();
            if (ps.length < 4) continue;
            if (ps[0] != Context.class) continue;
            if (!View.class.isAssignableFrom(ps[1])) continue;
            if (!ViewGroup.class.isAssignableFrom(ps[2])) continue;
            return m;
        }
        return null;
    }

    /**
     * 调用工厂方法。参数类型因类而异（蓝牙版多两个参数），
     * 所以按类型逐个填：Context / null View / parent / null controller /
     * null starter / null DismissCallback / false。
     */
    private static Object invokeFactory(Method m, Context ctx, ViewGroup parent,
                                        ClassLoader pluginCl) {
        try {
            m.setAccessible(true);
            Class<?>[] ps = m.getParameterTypes();
            Object[] args = new Object[ps.length];
            for (int i = 0; i < ps.length; i++) {
                Class<?> p = ps[i];
                if (p == Context.class) {
                    args[i] = ctx;
                } else if (ViewGroup.class.isAssignableFrom(p)) {
                    args[i] = parent;
                } else if (View.class.isAssignableFrom(p)) {
                    args[i] = null;                 // 不复用旧实例
                } else if (p == boolean.class || p == Boolean.class) {
                    args[i] = Boolean.FALSE;        // 不强制重建
                } else if (p.isInterface()
                        && p.getName().equals(CLS_DISMISS_CALLBACK)) {
                    args[i] = null;
                } else {
                    args[i] = null;                 // controller / starter 等可为空
                }
            }
            return m.invoke(null, args);
        } catch (Throwable t) {
            mark("ndl-invoke-err-" + t.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * 取出内容容器（BaseDetailLayout.mRealDetailView）。
     *
     * @return ViewGroup；找不到返回 null
     */
    static ViewGroup contentOf(Object detailLayout) {
        Object v = getField(detailLayout, F_CONTENT);
        if (v instanceof ViewGroup) {
            return (ViewGroup) v;
        }
        mark("ndl-no-content-view");
        return null;
    }

    /**
     * 把我们的磁贴内容塞进原生详情布局。
     *
     * @return true 成功
     */
    static boolean attach(Object detailLayout, View content) {
        try {
            ViewGroup host = contentOf(detailLayout);
            if (host == null) return false;
            host.removeAllViews();
            host.addView(content, new ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
            mark("ndl-attached");
            return true;
        } catch (Throwable t) {
            mark("ndl-attach-err-" + t.getClass().getSimpleName());
            return false;
        }
    }

    /** 让系统播入场动画。 */
    static void showWithAnim(Object detailLayout) {
        try {
            Method m = detailLayout.getClass().getMethod("showWithAnim");
            m.setAccessible(true);
            m.invoke(detailLayout);
            mark("ndl-showanim");
        } catch (Throwable t) {
            mark("ndl-showanim-err");
        }
    }
}

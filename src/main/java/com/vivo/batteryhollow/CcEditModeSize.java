package com.vivo.batteryhollow;

import android.util.Log;
import android.view.View;

import io.github.libxposed.api.XposedInterface;

/**
 * 二级菜单动画起点探测（只读）。
 *
 * ── 问题 ──────────────────────────────────────────────────
 *   长按滑条 → 二级菜单展开时，滑条从**主界面的旧尺寸**开始放大。
 *   主界面滑条已被改成 62.3dp 宽（249px），但动画起点仍按旧值算。
 *
 * ── 已定位的链路 ──────────────────────────────────────────
 *   BaseDetailLayout（smali L1434-1454）:
 *     mFromHeight = VivoQsTransitionLayout.getFromHeight()
 *                 = ((VivoSuperQSTileViewImpl) mFrom).getIconWithBackground().getMeasuredHeight()
 *     mFromWidth  = VivoQsTransitionLayout.getFromWidth()
 *                 = ((VivoQSTileView) mFrom).getViewWidth()
 *                 = View.getWidth()            ← 实时宽度，按理说应该是 249
 *
 * 本模块只打印这两个方法的实际返回值，以及 mFrom 的类型和尺寸，
 * 用来判断是取了旧值，还是别处覆盖。
 */
final class CcEditModeSize {

    private static final String TAG = "CcAnimProbe";

    private static final String CLS_TL =
            "com.vivo.systemuiplugin.systemui.qs.ui.VivoQsTransitionLayout";

    private static final boolean ENABLED = true;

    private static final int LOG_LIMIT = 20;
    private static int logCount;

    private CcEditModeSize() {}

    static void install(final XposedInterface xposed, final ClassLoader pluginCl,
                        final CcBigCardCorner.LogSink sink) {
        if (!ENABLED || xposed == null || pluginCl == null) return;
        try {
            Class<?> cls = Class.forName(CLS_TL, false, pluginCl);
            final java.lang.reflect.Field fFrom = field(cls, "mFrom");
            final java.lang.reflect.Field fPanel = field(cls, "mIsPanelTile");

            hookOne(xposed, cls, "getFromWidth", fFrom, fPanel, sink);
            hookOne(xposed, cls, "getFromHeight", fFrom, fPanel, sink);

            sink.log(Log.INFO, TAG, "probe installed on getFromWidth/getFromHeight");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "skip: " + t);
        }
    }

    private static void hookOne(final XposedInterface xposed, Class<?> cls,
                                final String name,
                                final java.lang.reflect.Field fFrom,
                                final java.lang.reflect.Field fPanel,
                                final CcBigCardCorner.LogSink sink) {
        try {
            java.lang.reflect.Method m = null;
            for (java.lang.reflect.Method cand : cls.getDeclaredMethods()) {
                if (name.equals(cand.getName()) && cand.getParameterCount() == 0) {
                    m = cand;
                    break;
                }
            }
            if (m == null) {
                sink.log(Log.WARN, TAG, name + " not found");
                return;
            }
            m.setAccessible(true);
            xposed.hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object r = chain.proceed();
                    try {
                        if (logCount++ >= LOG_LIMIT) return r;
                        Object self = chain.getThisObject();
                        String fromCls = "?";
                        String fromSz = "?";
                        boolean panel = false;
                        if (self != null && fFrom != null) {
                            Object from = fFrom.get(self);
                            if (from instanceof View) {
                                View v = (View) from;
                                fromCls = v.getClass().getSimpleName();
                                fromSz = v.getWidth() + "x" + v.getHeight()
                                        + "/measured " + v.getMeasuredWidth()
                                        + "x" + v.getMeasuredHeight();
                            }
                        }
                        if (self != null && fPanel != null) {
                            Object p = fPanel.get(self);
                            panel = (p instanceof Boolean) && (Boolean) p;
                        }
                        sink.log(Log.INFO, TAG, name + " -> " + r
                                + "  from=" + fromCls
                                + " [" + fromSz + "]"
                                + " isPanelTile=" + panel);
                    } catch (Throwable t) {
                        Safety.fail("anim-probe", t);
                    }
                    return r;
                }
            });
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "hook " + name + " skip: " + t);
        }
    }

    private static java.lang.reflect.Field field(Class<?> cls, String name) {
        for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
            try {
                java.lang.reflect.Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (Throwable ignored) {
            }
        }
        return null;
    }
}

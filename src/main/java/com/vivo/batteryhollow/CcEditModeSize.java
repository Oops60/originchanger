package com.vivo.batteryhollow;

import android.util.Log;
import android.view.View;
import android.view.ViewGroup;

import io.github.libxposed.api.XposedInterface;

/**
 * 二级菜单滑条诊断（只读）。
 *
 * ── 目标 ──────────────────────────────────────────────────
 *   让二级菜单（长按滑条弹出的详情面板）的滑条与一级菜单**同款**，只是更大。
 *
 * ── 静态分析得到的结构 ────────────────────────────────────
 *   一级：VivoQsSeekBar.loadRealRadius()
 *           mVertical=true  -> VivoColorAndCornerPicker.getTileClipRadiusValue()
 *                              -> QsUtils.getFixedDimensionPixelSize(0x77071da2/da1/da8/da7)
 *           mVertical=false -> 走 TileSizeEnum 那套（会被 CcGridTuner 拦）
 *
 *   二级：VivoQsBrightnessDetailSeekBar.loadRealRadius()
 *           mVertical=true  -> mDetailRadiusValue[getFilletLevel()]
 *                              -> QsUtils.getFixedDimension(r = 0x77071d9e/9d/a0/9f)
 *           mVertical=false -> super.loadRealRadius()  ← 与一级完全相同
 *
 *   布局 vivo_brightness_tile_detail_layout_merge.xml 里写的是
 *   app:vertical="false"，按静态推断二级滑条**本应**与一级同款圆角。
 *
 * 本模块打印二级滑条运行时的 mVertical、实际宽高、以及圆角方法的返回值，
 * 用来判断到底是哪一环和静态推断不符。
 */
final class CcEditModeSize {

    private static final String TAG = "CcDetailProbe";

    private static final String CLS_DETAIL =
            "com.vivo.systemuiplugin.systemui.qs.brightness.VivoQsBrightnessDetail";

    private static final String CLS_MAIN_SB =
            "com.vivo.systemuiplugin.systemui.qs.ui.VivoQsSeekBar";

    private static final boolean ENABLED = true;

    private static final int LOG_LIMIT = 12;
    private static int logCount;
    private static int mainLog;

    private CcEditModeSize() {}

    static void install(final XposedInterface xposed, final ClassLoader pluginCl,
                        final CcBigCardCorner.LogSink sink) {
        // 一级滑条圆角：hook VivoQsSeekBar.loadRealRadius 取真实值
        try {
            Class<?> mainSb = Class.forName(CLS_MAIN_SB, false, pluginCl);
            java.lang.reflect.Method lrr = mainSb.getDeclaredMethod("loadRealRadius");
            lrr.setAccessible(true);
            xposed.hook(lrr).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object r = chain.proceed();
                    try {
                        if (mainLog++ < 6) {
                            Object self = chain.getThisObject();
                            String cn = (self == null) ? "?" : self.getClass().getSimpleName();
                            boolean v = false;
                            Object fv = field(self == null ? Object.class : self.getClass(), "mVertical");
                            if (fv != null && self != null) {
                                Object o = ((java.lang.reflect.Field) fv).get(self);
                                v = (o instanceof Boolean) && (Boolean) o;
                            }
                            sink.log(Log.INFO, TAG, "MAIN " + cn + " radius=" + r + " mVertical=" + v);
                        }
                    } catch (Throwable t) {
                        Safety.fail("main-radius-probe", t);
                    }
                    return r;
                }
            });
            sink.log(Log.INFO, TAG, "hook main loadRealRadius installed");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "main radius hook skip: " + t);
        }
        if (!ENABLED || xposed == null || pluginCl == null) return;
        try {
            // 1) 二级详情面板 showWithAnim：面板已装配，读 mSeekBar
            Class<?> detail = Class.forName(CLS_DETAIL, false, pluginCl);
            java.lang.reflect.Method show = null;
            for (java.lang.reflect.Method m : detail.getDeclaredMethods()) {
                if ("showWithAnim".equals(m.getName()) && m.getParameterCount() == 0) {
                    show = m;
                    break;
                }
            }
            if (show != null) {
                final java.lang.reflect.Field fSb = field(detail, "mSeekBar");
                show.setAccessible(true);
                xposed.hook(show).intercept(new XposedInterface.Hooker() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        Object r = chain.proceed();
                        try {
                            Object self = chain.getThisObject();
                            Object sb = (fSb != null && self != null) ? fSb.get(self) : null;
                            if (sb instanceof View) {
                                View v = (View) sb;
                                dumpSeekBar(v, "showWithAnim", sink);
                            }
                        } catch (Throwable t) {
                            Safety.fail("detail-probe", t);
                        }
                        return r;
                    }
                });
                sink.log(Log.INFO, TAG, "hook showWithAnim installed");
            } else {
                sink.log(Log.WARN, TAG, "showWithAnim not found");
            }
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "skip: " + t);
        }
    }

    private static void dumpSeekBar(View v, String where, CcBigCardCorner.LogSink sink) {
        if (logCount++ >= LOG_LIMIT) return;
        try {
            StringBuilder sb = new StringBuilder();
            sb.append(where)
              .append(" cls=").append(v.getClass().getSimpleName())
              .append(" size=").append(v.getWidth()).append("x").append(v.getHeight());

            // mVertical
            Boolean vert = null;
            try {
                java.lang.reflect.Field f = field(v.getClass(), "mVertical");
                if (f != null) {
                    Object o = f.get(v);
                    vert = (o instanceof Boolean) ? (Boolean) o : null;
                }
            } catch (Throwable ignored) {
            }
            sb.append(" mVertical=").append(vert);

            // 圆角方法返回值
            sb.append(" loadRealRadius=").append(callInt(v, "loadRealRadius"));

            sink.log(Log.INFO, TAG, sb.toString());
        } catch (Throwable t) {
            Safety.fail("detail-probe-dump", t);
        }
    }

    private static Object callInt(Object o, String name) {
        try {
            java.lang.reflect.Method m = null;
            for (Class<?> c = o.getClass(); c != null; c = c.getSuperclass()) {
                try {
                    m = c.getDeclaredMethod(name);
                    break;
                } catch (NoSuchMethodException ignored) {
                }
            }
            if (m == null) return "no-method";
            m.setAccessible(true);
            return m.invoke(o);
        } catch (Throwable t) {
            return "err:" + t.getClass().getSimpleName();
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

package com.vivo.batteryhollow;

import android.util.Log;
import android.view.View;

import io.github.libxposed.api.XposedInterface;

/**
 * 诊断探针：二级面板展开动画的关键参数（只读，不改行为）。
 *
 * ══════════════════════════════════════════════════════════════
 * 静态分析结论
 * ══════════════════════════════════════════════════════════════
 *   VivoQsBarDetail.showWithAnim():
 *     v10 = mHost.getScaleX()                        // 一级宿主滑条 scaleX
 *     scaleX_target = (mFrom.width * v10) / mBar.width
 *
 *   动画回调 lambda:
 *     mTo.setScaleX(getByLine(1.0f, scaleX_target, t))  // 缩放整个二级面板容器
 *
 *   用户看到的"滑条收缩"其实是 mTo 容器在收缩。
 *
 * ══════════════════════════════════════════════════════════════
 * 要验证的假设
 * ══════════════════════════════════════════════════════════════
 *   假设 A: mHost.getScaleX() < 1  → scaleX_target 偏小 → 收缩
 *   假设 B: mHost.getScaleX() == 1 → scaleX_target=0.519 恒定,与触摸无关
 *
 *   本探针打印所有关键值,一次区分 A/B。
 *
 * ══════════════════════════════════════════════════════════════
 * 日志输出
 * ══════════════════════════════════════════════════════════════
 *   同时写 logcat 和 /sdcard/originchanger_anim.log
 *   （后者不依赖 root, adb pull 即可读取）
 *
 * 安全约束：只 hook 精确方法,不碰全局 View 方法,不碰触摸事件。
 */
final class CcEditModeSize {

    private static final String TAG = "CcAnimDiag";

    private static final String CLS_BAR_DETAIL =
            "com.vivo.systemuiplugin.systemui.qs.ui.VivoQsBarDetail";

    private static final String LOG_FILE = "/sdcard/originchanger_anim.log";

    private static final boolean ENABLED = true;

    private static final int LOG_LIMIT = 12;
    private static int logCount;

    private CcEditModeSize() {}

    static void install(final XposedInterface xposed, final ClassLoader pluginCl,
                        final CcBigCardCorner.LogSink sink) {
        if (!ENABLED || xposed == null || pluginCl == null) return;
        try {
            Class<?> cls = Class.forName(CLS_BAR_DETAIL, false, pluginCl);
            sink.log(Log.INFO, TAG, "loaded " + cls.getSimpleName());

            // 字段：mHost / mFrom / mTo / mBar（沿继承链找）
            final java.lang.reflect.Field fHost = field(cls, "mHost");
            final java.lang.reflect.Field fBar = field(cls, "mBar");
            final java.lang.reflect.Field fFrom = findFieldSuper(cls, "mFrom");
            final java.lang.reflect.Field fTo = findFieldSuper(cls, "mTo");

            // hook showWithAnim(): 方法执行后读取各值
            java.lang.reflect.Method sm = null;
            for (java.lang.reflect.Method cand : cls.getDeclaredMethods()) {
                if ("showWithAnim".equals(cand.getName()) && cand.getParameterCount() == 0) {
                    sm = cand;
                    break;
                }
            }
            if (sm == null) {
                sink.log(Log.WARN, TAG, "showWithAnim not found");
                return;
            }
            sm.setAccessible(true);
            xposed.hook(sm).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object r = chain.proceed();
                    try {
                        Object self = chain.getThisObject();
                        if (self instanceof View && logCount++ < LOG_LIMIT) {
                            StringBuilder sb = new StringBuilder();
                            View host = getView(self, fHost);
                            View bar = getView(self, fBar);
                            View from = getView(self, fFrom);
                            View to = getView(self, fTo);
                            sb.append("host.scaleX=").append(host == null ? "null" : host.getScaleX());
                            sb.append(" from.w=").append(from == null ? "null" : from.getWidth());
                            sb.append(" bar.w=").append(bar == null ? "null" : bar.getWidth());
                            sb.append(" to.w=").append(to == null ? "null" : to.getWidth());
                            sb.append(" to.scaleX=").append(to == null ? "null" : to.getScaleX());
                            if (host != null && from != null && bar != null) {
                                float target = (from.getWidth() * host.getScaleX())
                                        / (float) Math.max(1, bar.getWidth());
                                sb.append(String.format(" => target=%.3f", target));
                            }
                            write(self, TAG, "showWithAnim " + sb);
                            sink.log(Log.INFO, TAG, sb.toString());
                        }
                    } catch (Throwable t) {
                        Safety.fail("anim-diag", t);
                    }
                    return r;
                }
            });

            // hook initFakeIcon(FF): 参数就是 scaleX_target/scaleY_target
            java.lang.reflect.Method im = null;
            for (java.lang.reflect.Method cand : cls.getDeclaredMethods()) {
                if ("initFakeIcon".equals(cand.getName()) && cand.getParameterCount() == 2) {
                    im = cand;
                    break;
                }
            }
            if (im != null) {
                im.setAccessible(true);
                xposed.hook(im).intercept(new XposedInterface.Hooker() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        try {
                            Object a0 = chain.getArg(0);
                            Object a1 = chain.getArg(1);
                            float sx = (a0 instanceof Number) ? ((Number) a0).floatValue() : -1f;
                            float sy = (a1 instanceof Number) ? ((Number) a1).floatValue() : -1f;
                            write(chain.getThisObject(), TAG,
                                    String.format("initFakeIcon scaleX=%.3f scaleY=%.3f", sx, sy));
                        } catch (Throwable t) {
                            Safety.fail("anim-diag-icon", t);
                        }
                        return chain.proceed();
                    }
                });
            }

            sink.log(Log.INFO, TAG, "probe installed on showWithAnim/initFakeIcon");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "skip: " + t);
        }
    }

    private static View getView(Object o, java.lang.reflect.Field f) {
        try {
            if (f == null) return null;
            Object v = f.get(o);
            return (v instanceof View) ? (View) v : null;
        } catch (Throwable t) {
            return null;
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

    private static java.lang.reflect.Field findFieldSuper(Class<?> cls, String name) {
        return field(cls, name);
    }

    private static void write(Object self, String tag, String msg) {
        try {
            java.io.FileWriter fw = new java.io.FileWriter(LOG_FILE, true);
            fw.write(msg + "\n");
            fw.close();
        } catch (Throwable ignored) {
        }
    }
}

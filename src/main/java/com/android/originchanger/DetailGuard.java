package com.android.originchanger;

import android.util.Log;
import android.view.View;
import android.view.ViewGroup;

import io.github.libxposed.api.XposedInterface;

import java.lang.reflect.Method;

/**
 * 详情页守卫（2026-12-08）—— 修「长按后返回直接崩溃」。
 *
 * ══════════════════════════════════════════════════════════════
 * 崩溃实证（logcat -b crash）
 * ══════════════════════════════════════════════════════════════
 *   java.lang.ClassCastException: android.widget.FrameLayout cannot be
 *   cast to com.vivo.systemuiplugin.systemui.qs.ui.VivoQsTransitionLayout
 *       at VivoQSDetail.closeQsDetail(VivoQSDetail.java:100)
 *       at VivoQSCenterPluginImpl.closeQsDetail
 *       at BackActionInteractor.onBackRequestedInner
 *       at SysUIKeyEventHandler.dispatchKeyEvent
 *
 *  原因：closeQsDetail 里是无条件强转
 *      VivoQsTransitionLayout vtl =
 *              (VivoQsTransitionLayout) mContent.getChildAt(0);
 *  我们的内容是普通 FrameLayout，一按返回就 ClassCastException，
 *  SystemUI 进程崩溃 → 整机软重启 / 界面卡死。
 *
 * ══════════════════════════════════════════════════════════════
 * 修法
 * ══════════════════════════════════════════════════════════════
 *  hook VivoQSDetail.closeQsDetail：进方法前先检查 mContent 第一个
 *  子 View 的类型。如果不是 VivoQsTransitionLayout（= 我们的内容），
 *  就自己完成关闭流程（removeAllViews + setVisibility(GONE)），
 *  然后跳过原方法，避免它去强转。
 * ══════════════════════════════════════════════════════════════
 */
final class DetailGuard {

    private static final String TAG = "DetailGuard";

    private static final String CLS_DETAIL =
            "com.vivo.systemuiplugin.systemui.vivoqscenter.tileimpl.VivoQSDetail";
    private static final String CLS_TRANSITION =
            "com.vivo.systemuiplugin.systemui.qs.ui.VivoQsTransitionLayout";

    interface LogSink {
        void log(int priority, String tag, String msg);
    }

    private static LogSink sSink;
    private static volatile boolean sInstalled;

    private DetailGuard() {
    }

    static void setSink(LogSink sink) {
        sSink = sink;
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
     * 安装守卫。
     *
     * @param cl 插件 ClassLoader
     */
    static void install(final XposedInterface xposed, final ClassLoader cl) {
        if (sInstalled) return;
        try {
            final Class<?> detailCls = Class.forName(CLS_DETAIL, false, cl);
            final Class<?> transCls;
            try {
                transCls = Class.forName(CLS_TRANSITION, false, cl);
            } catch (Throwable t) {
                mark("detailguard-no-transition-cls");
                return;
            }

            Method target = null;
            for (Method m : detailCls.getDeclaredMethods()) {
                if (m.getName().equals("closeQsDetail")
                        && m.getParameterCount() == 1
                        && m.getParameterTypes()[0] == boolean.class) {
                    target = m;
                    break;
                }
            }
            if (target == null) {
                mark("detailguard-no-method");
                return;
            }
            final Method fTarget = target;
            xposed.hook(fTarget).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    try {
                        Object self = chain.getThisObject();
                        Object content = getField(self, "mContent");
                        if (content instanceof ViewGroup) {
                            ViewGroup vg = (ViewGroup) content;
                            View first = vg.getChildCount() > 0 ? vg.getChildAt(0) : null;
                            if (first != null && !transCls.isInstance(first)) {
                                // 是我们的内容 → 自己关，跳过原方法的强转
                                vg.removeAllViews();
                                Object d = getField(self, "mDetailAdapter");
                                if (d != null) {
                                    try {
                                        java.lang.reflect.Field f =
                                                self.getClass().getDeclaredField("mDetailAdapter");
                                        f.setAccessible(true);
                                        f.set(self, null);
                                    } catch (Throwable ignored) {
                                    }
                                }
                                if (self instanceof View) {
                                    ((View) self).setVisibility(View.GONE);
                                }
                                mark("detailguard-closed-safe");
                                return null;
                            }
                        }
                    } catch (Throwable t) {
                        mark("detailguard-pre-err");
                    }
                    return chain.proceed();
                }
            });
            sInstalled = true;
            mark("detailguard-installed");
        } catch (Throwable t) {
            mark("detailguard-fail-" + t.getClass().getSimpleName());
            if (sSink != null) {
                sSink.log(Log.WARN, TAG, "install: " + t);
            }
        }
    }
}

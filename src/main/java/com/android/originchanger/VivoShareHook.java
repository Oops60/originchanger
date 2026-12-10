package com.android.originchanger;

import android.util.Log;

import io.github.libxposed.api.XposedInterface;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;

/**
 * vivo 互传控制器捕获（2026-12-08）。
 *
 * ══════════════════════════════════════════════════════════════
 * 背景
 * ══════════════════════════════════════════════════════════════
 *  直接 bindService + Binder.transact() 调 IVivoShareBasicService
 *  全部失败：
 *    · asInterface（插件 CL）→ SecurityException: incorrect interface
 *    · 原始 Binder.transact() → SecurityException
 *  说明服务有额外的 SELinux / 权限校验，非系统签名 caller 调不通。
 *
 *  正确路径：**hook 系统自己的 VivoShareControllerImpl**，
 *  复用它已经绑定好的服务（它在系统签名进程里，权限齐全）。
 *
 * ══════════════════════════════════════════════════════════════
 * dexdump 实证
 * ══════════════════════════════════════════════════════════════
 *  VivoShareControllerImpl:
 *    <init>(Context, QuickSettingsBroadcastCenter)
 *    isVivoShareOn()  : Z
 *    toggleVivoShare(): V
 *
 *  VivoShareTile.handleClick(View):
 *    if (controller.isVivoShareOn()) ...
 *    controller.toggleVivoShare()
 * ══════════════════════════════════════════════════════════════
 */
final class VivoShareHook {

    private static final String TAG = "VivoShareHook";
    private static final String CLS_IMPL =
            "com.vivo.systemuiplugin.systemui.qs.controllers.impl.VivoShareControllerImpl";
    private static final String CLS_TILE =
            "com.vivo.systemuiplugin.systemui.qs.tiles.VivoShareTile";

    interface LogSink {
        void log(int priority, String tag, String msg);
    }

    /** 系统创建好的 controller 实例（复用它的服务连接）。 */
    private static Object sController;

    static void install(XposedInterface xposed, ClassLoader cl, LogSink sink) {
        try {
            CcGroupExpand.debugMarkStatic("vshook-cl-" + cl.getClass().getSimpleName());
            for (String n : new String[]{CLS_TILE, CLS_IMPL}) {
                try {
                    Class<?> probe = Class.forName(n, false, cl);
                    CcGroupExpand.debugMarkStatic("vshook-found-" + n.substring(n.lastIndexOf('.') + 1));
                } catch (Throwable e) {
                    CcGroupExpand.debugMarkStatic("vshook-miss-" + n.substring(n.lastIndexOf('.') + 1));
                }
            }
            // ⚠ 构造函数 hook 捕获不到「安装 hook 前已创建」的实例。
            //   改 hook handleClick：每次点击都能从 this 拿 controller。
            Class<?> tile = Class.forName(CLS_TILE, false, cl);
            for (final Method m : tile.getDeclaredMethods()) {
                if (!"handleClick".equals(m.getName())) continue;
                xposed.hook(m).intercept(new XposedInterface.Hooker() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        try {
                            Object self = chain.getThisObject();
                            if (self != null) {
                                java.lang.reflect.Field f = self.getClass()
                                        .getDeclaredField("mVivoShareController");
                                f.setAccessible(true);
                                Object c = f.get(self);
                                if (c != null) {
                                    sController = c;
                                    CcGroupExpand.debugMarkStatic("vshook-captured");
                                }
                            }
                        } catch (Throwable ignored) {
                        }
                        return chain.proceed();
                    }
                });
                sink.log(Log.INFO, TAG, "hooked VivoShareTile.handleClick");
                CcGroupExpand.debugMarkStatic("vshook-click-hooked");
                break;
            }
            // hook addCallback：controller 创建后会调它注册回调，
            //   这里能拿到实例且不改变任何状态（比 handleClick 更早更无副作用）
            try {
                Class<?> impl = Class.forName(CLS_IMPL, false, cl);
                for (final Method m : impl.getDeclaredMethods()) {
                    if (!"addCallback".equals(m.getName())) continue;
                    xposed.hook(m).intercept(new XposedInterface.Hooker() {
                        @Override
                        public Object intercept(XposedInterface.Chain chain) throws Throwable {
                            try {
                                Object self = chain.getThisObject();
                                if (self != null) {
                                    sController = self;
                                    CcGroupExpand.debugMarkStatic("vshook-callback-captured");
                                }
                            } catch (Throwable ignored) {
                            }
                            return chain.proceed();
                        }
                    });
                    CcGroupExpand.debugMarkStatic("vshook-callback-hooked");
                    break;
                }
            } catch (Throwable ignored) {
            }
            CcGroupExpand.debugMarkStatic("vshook-installed");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "install fail: " + t);
            CcGroupExpand.debugMarkStatic("vshook-fail-"
                    + t.getClass().getSimpleName());
        }
    }

    /** 读互传状态（走系统 controller，有权限）。 */
    static boolean isOn() {
        Object c = sController;
        if (c == null) return false;
        try {
            Method m = c.getClass().getMethod("isVivoShareOn");
            m.setAccessible(true);
            Object r = m.invoke(c);
            return r instanceof Boolean && (Boolean) r;
        } catch (Throwable t) {
            CcGroupExpand.debugMarkStatic("vshook-is-err-"
                    + t.getClass().getSimpleName());
            return false;
        }
    }

    /** 切换互传（走系统 controller，有权限）。 */
    static boolean toggle() {
        Object c = sController;
        if (c == null) {
            CcGroupExpand.debugMarkStatic("vshook-no-controller");
            return false;
        }
        try {
            Method m = c.getClass().getMethod("toggleVivoShare");
            m.setAccessible(true);
            m.invoke(c);
            CcGroupExpand.debugMarkStatic("vshook-toggle-ok");
            return true;
        } catch (Throwable t) {
            CcGroupExpand.debugMarkStatic("vshook-toggle-err-"
                    + t.getClass().getSimpleName());
            return false;
        }
    }
}

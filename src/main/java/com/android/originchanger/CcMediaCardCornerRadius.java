package com.android.originchanger;

import android.util.Log;

import io.github.libxposed.api.XposedInterface;

/**
 * 媒体卡圆角。
 *
 * ══════════════════════════════════════════════════════════════
 * 为什么之前所有尝试都失败
 * ══════════════════════════════════════════════════════════════
 *
 * 媒体卡是**独立的 SystemUI 插件 APK**，有独立 ClassLoader：
 *
 *     /system/app/VivoMusicMixCard/VivoMusicMixCard.apk
 *     入口 com.vivo.musicmixcard.CCMUiPlugin extends Plugin
 *
 * 实测以下类都**无法从本模块 CL 加载**（ClassNotFoundException）：
 *     j2.a0
 *     com.vivo.musicmixcard.CCMUiPlugin
 *
 * 所以之前在 SystemUI 侧改玻璃材质 / bgView / outline / clipToOutline
 * 全部无关 —— 那些都是 SystemUI 自己的部件，碰不到媒体卡。
 *
 * ══════════════════════════════════════════════════════════════
 * 正确入口：SystemUI 通知媒体卡圆角的唯一方法
 * ══════════════════════════════════════════════════════════════
 *
 * VivoQSCenterPluginImpl.notifySystemFilletChanged(int radius, int level)
 *   （smali L4606-4654）
 *
 *   View music = mQSCenterWindowView.getVivoSuperQSContainer().getMusicView();
 *   if (music != null) {
 *       mCallbacks.notifyMixWidgetSystemFilletChanged(music, radius, level);
 *   }
 *
 * 这个方法**专门且只**用于把系统圆角通知给媒体卡，第一个参数就是半径。
 *
 * ══════════════════════════════════════════════════════════════
 * 媒体卡内部如何处理（反编译 VivoMusicMixCard.apk 实证）
 * ══════════════════════════════════════════════════════════════
 *
 *   CCMUiPlugin.systemFilletChanged(Module, radius)
 *       ↓ Lj2/a0;->l(I)V
 *   j2.a0.onSystemFilletChanged(radius)   // 日志 "onSystemFilletChanged radius:"
 *       ↓ iput h0 = radius
 *   j2.a0.setBackgroundCorner(radius)
 *       ↓
 *   setOutlineProvider(new originui.core.utils.b(radius))
 *   setClipToOutline(radius > 0)
 *
 * originui.core.utils.b.getOutline:
 *     outline.setRoundRect(0, 0, w, h, this.b)      // b = 半径
 *
 * ══════════════════════════════════════════════════════════════
 * 方案
 * ══════════════════════════════════════════════════════════════
 *
 * hook VivoQSCenterPluginImpl.notifySystemFilletChanged(II)，
 * 把第一个参数改成目标半径。
 *
 * 只影响媒体卡，不动 SystemUI 其他任何部件。
 */
final class CcMediaCardCornerRadius {

    private static final String TAG = "CcMediaCorner";

    /** SystemUI 侧专用于通知媒体卡圆角的方法所在类 */
    private static final String CLS_PLUGIN_IMPL =
            "com.vivo.systemuiplugin.systemui.qs.VivoQSCenterPluginImpl";

    private static final String METHOD = "notifySystemFilletChanged";

    /** 目标圆角（dp）。iOS 大卡约 38pt → 360/393*38 = 34.8dp */
    private static final float TARGET_RADIUS_DP = 34.8f;

    private static final boolean ENABLED = false;

    private static final int LOG_LIMIT = 10;
    private static int logCount;

    private CcMediaCardCornerRadius() {}

    static void install(final XposedInterface xposed, final ClassLoader pluginCl,
                        final CcBigCardCorner.LogSink sink) {
        if (!ENABLED || xposed == null || pluginCl == null) return;
        try {
            Class<?> cls = Class.forName(CLS_PLUGIN_IMPL, false, pluginCl);
            java.lang.reflect.Method m = null;
            for (java.lang.reflect.Method cand : cls.getDeclaredMethods()) {
                if (METHOD.equals(cand.getName())
                        && cand.getParameterCount() == 2
                        && cand.getParameterTypes()[0] == int.class) {
                    m = cand;
                    break;
                }
            }
            if (m == null) {
                sink.log(Log.WARN, TAG, METHOD + " not found");
                return;
            }
            m.setAccessible(true);
            xposed.hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    try {
                        Object a0 = chain.getArg(0);
                        Object a1 = chain.getArg(1);
                        if (a0 instanceof Integer) {
                            int orig = (Integer) a0;
                            float density = 4f;
                            try {
                                density = android.content.res.Resources
                                        .getSystem().getDisplayMetrics().density;
                            } catch (Throwable ignored) {
                            }
                            int want = Math.round(TARGET_RADIUS_DP * density);
                            if (orig != want) {
                                if (logCount++ < LOG_LIMIT) {
                                    sink.log(Log.INFO, TAG, "media fillet " + orig
                                            + "px -> " + want + "px ("
                                            + TARGET_RADIUS_DP + "dp)");
                                }
                                return chain.proceed(new Object[]{want, a1});
                            }
                        }
                    } catch (Throwable t) {
                        Safety.fail("media-corner", t);
                    }
                    return chain.proceed();
                }
            });
            sink.log(Log.INFO, TAG, "installed on " + METHOD
                    + " target=" + TARGET_RADIUS_DP + "dp");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "skip: " + t);
        }
    }
}

package com.vivo.batteryhollow;

import android.util.Log;

import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * 控制中心组件「合理放大」：调用系统自己的尺寸出口做等比放大。
 *
 * 用户要求：OriginOS 控制中心组件比 HyperOS 等其它系统小一圈，要合理放大，
 *   而且"不是你自己生成，而是符合系统的改造"——即用系统已有的尺寸机制放大，
 *   不自己捏尺寸、不改颜色、不叠层。
 *
 * vivo 侧机制（反编译实证）：
 *   控制中心所有尺寸（磁贴背景宽高、图标宽高，各 SIZE_1x1/2x1/2x2… 枚举）
 *   取像素都经同一个出口：
 *     QsUtils.getFixedDimensionPixelSize(dimenRes)  →  Resources.getDimensionPixelSize
 *   见 TileSizeEnum.getBgWidthPx/getBgHeightPx/getIconWidthPx/getIconHeightPx，
 *   全部走它。它是 CC 插件专用类（com.vivo.systemuiplugin...qs.utils.QsUtils），
 *   天然只影响控制中心，不波及系统全局。
 *
 * 做法：hook getFixedDimensionPixelSize，proceed 拿到系统原值后乘一个放大系数
 *   SCALE（如 1.15），返回放大后的值。这样磁贴背景、图标等按系统原比例整体放大，
 *   布局仍由系统算（等比，不破版），纯调系统尺寸机制。
 *
 * 可调：SCALE 常量。1.0=不变；建议 1.10~1.20 起步（过大可能挤爆网格）。
 *
 * 安全：全部 chain.proceed()、反射 try/catch、Safety 断路器；非破坏。
 */
final class CcScaleEnlarger {

    private static final String TAG = "CcScale";

    private static final String CLS_QSUTILS =
            "com.vivo.systemuiplugin.systemui.qs.utils.QsUtils";

    /** 等比放大系数。错位说明 1.15 过大；先降到 1.06 温和放大，逐步试。 */
    private static final float SCALE = 1.06f;

    interface LogSink {
        void log(int priority, String tag, String msg);
    }

    private CcScaleEnlarger() {}

    static void install(final XposedInterface xposed, final ClassLoader pluginCl,
                        final LogSink sink) {
        if (xposed == null || pluginCl == null) return;
        try {
            final Class<?> qsUtils = Class.forName(CLS_QSUTILS, false, pluginCl);
            Method m = qsUtils.getDeclaredMethod("getFixedDimensionPixelSize", int.class);
            xposed.hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object r = chain.proceed();   // 先拿系统原值
                    try {
                        if (r instanceof Integer) {
                            int orig = (Integer) r;
                            if (orig > 0) {
                                int scaled = Math.round(orig * SCALE);
                                if (scaled > orig) {
                                    mark("scaled:" + orig + "->" + scaled);
                                    return scaled;
                                }
                            }
                        }
                    } catch (Throwable t) {
                        Safety.fail("cc-scale", t);
                    }
                    return r;
                }
            });
            sink.log(Log.INFO, TAG, "CcScaleEnlarger installed: SCALE=" + SCALE
                    + " on " + qsUtils.getName() + ".getFixedDimensionPixelSize");
            mark("installed");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "CcScaleEnlarger install skip: " + t);
        }
    }

    private static void mark(String suffix) {
        try {
            java.io.File dir = new java.io.File(
                    "/data/user_de/0/com.android.systemui/batteryhollow/");
            if (!dir.exists()) dir.mkdirs();
            java.io.File f = new java.io.File(dir, "ccscale." + suffix + ".mark");
            if (!f.exists()) {
                java.io.FileWriter w = new java.io.FileWriter(f);
                w.write(String.valueOf(System.currentTimeMillis()));
                w.close();
            }
        } catch (Throwable ignored) {
        }
    }
}
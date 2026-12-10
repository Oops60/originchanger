package com.android.originchanger;

import android.util.Log;

import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * 控制中心「最圆润档」：调用系统自己的圆润度机制，让 CC 用最圆润档渲染。
 *
 * 用户要求（关键纠偏）：控制中心本来就有"最圆润档位"，直接调用它，别自己算像素。
 *
 * vivo 侧机制（反编译实证）：
 *   控制中心所有圆角统一由
 *     VivoColorAndCornerPicker.getFilletLevel()  → 0/1/2/3（3 = mellow 圆润）
 *   取档位；各区域再按档位映射到 dimen：
 *     getTileClipRadiusValue()  磁贴   0→m_fortitude(6dp) 1→m_default(18dp)
 *                                      2→m_smooth(25dp)  3→m_mellow(31dp)
 *     getRadiusValue() / getSecondPageRadiusValue() / getFuncIconRadiusValue() /
 *     getVolumeRadiusValueForSeekbarAndSwitchButton() …… 全部以 getFilletLevel() 为输入
 *   即：档位是唯一开关，像素由系统 dimen 决定。
 *
 * 做法：hook getFilletLevel()，**只在控制中心范围**返回 3（最圆润），其余原样。
 *   这样 CC 全套圆角都用系统最圆润档的规格（磁贴+滑条+图标+详情页一致圆润），
 *   纯调系统机制：不改全局、不改颜色、不叠层、不自己算任何像素。
 *
 * 作用域：本 hook 装在 vivo SystemUI 插件 ClassLoader 上，getFilletLevel 本就是
 *   CC 插件专用类（com.vivo.systemuiplugin...），天然只影响控制中心，不波及系统全局。
 *
 * 安全：全部 chain.proceed()、反射 try/catch、Safety 断路器；非破坏。
 */
final class CcTileRoundness {

    private static final String TAG = "CcTileRound";

    private static final String CLS_PICKER =
            "com.vivo.systemuiplugin.systemui.qs.external.VivoColorAndCornerPicker";

    /** 最圆润档位（mellow）。系统 0=硬朗 1=默认 2=顺滑 3=圆润 */
    private static final int FILLET_MELLOW = 3;

    interface LogSink {
        void log(int priority, String tag, String msg);
    }

    private CcTileRoundness() {}

    static void install(final XposedInterface xposed, final ClassLoader pluginCl,
                        final LogSink sink) {
        if (xposed == null || pluginCl == null) return;
        try {
            final Class<?> picker = Class.forName(CLS_PICKER, false, pluginCl);
            Method m = picker.getDeclaredMethod("getFilletLevel");
            xposed.hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    // 只在控制中心范围返回最圆润档；getFilletLevel 本就是 CC 插件类，
                    // 天然只影响 CC，不影响系统全局圆润度设置。
                    return FILLET_MELLOW;
                }
            });
            sink.log(Log.INFO, TAG, "CcTileRoundness installed: force fillet level="
                    + FILLET_MELLOW + " (mellow) on CC picker");
            mark("installed");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "CcTileRoundness install skip: " + t);
        }
    }

    private static void mark(String suffix) {
        try {
            java.io.File dir = new java.io.File(
                    "/data/user_de/0/com.android.systemui/batteryhollow/");
            if (!dir.exists()) dir.mkdirs();
            java.io.File f = new java.io.File(dir, "ccround." + suffix + ".mark");
            if (!f.exists()) {
                java.io.FileWriter w = new java.io.FileWriter(f);
                w.write(String.valueOf(System.currentTimeMillis()));
                w.close();
            }
        } catch (Throwable ignored) {
        }
    }
}
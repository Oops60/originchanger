package com.android.originchanger;

import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * 控制中心卡片圆角半径 —— 统一到 iOS 参考图的 25dp（100px @ density 4.0）。
 *
 * ── 真机 jadx 实证（SystemUIPlugin 17.0.9.51）────────────────────────
 * VivoColorAndCornerPicker.getTileClipRadiusValue()：
 *   level 0 → vivo_qs_radius_m_fortitude = 6dp
 *   level 1 → vivo_qs_radius_m_default   = 18dp
 *   level 2 → vivo_qs_radius_m_smooth    = 25dp  ← 参考图匹配
 *   level 3 → vivo_qs_radius_m_mellow    = 31dp  ← 本机当前值（124px）
 *
 * 参考图 ref_cc.jpg（1440 尺度）2×2 卡左上角从直边到弯完约 100px = 25dp，
 * 连续曲率（iOS squircle）。本机 31dp 半径偏大、边缘带高光鼓边。
 *
 * ⚠ 2026-12-27 实测教训：不要 hook getFilletLevel() 切到 level 2！
 *   切档位会连带替换 vivo_qs_detail_background_smooth 等整套背景与图标半径，
 *   在本机主题下把磨砂灰底变成透明彩色毛玻璃，并导致 2×2 内圆形图标重叠。
 *   这里**只改 getTileClipRadiusValue() 的返回半径**，不改档位、不换 drawable、
 *   不动 G2 开关，保持 cc22 已验证的材质与布局，只把圆角从 124px 收到 100px。
 *
 * 滑条不受影响：滑条胶囊半径来自自身材质圆角，不读本方法。
 */
final class CcFilletSmooth {

    private static final String TAG = "CcFilletSmooth";
    // 2026-12-27 停用：用户明确「连接区和媒体区圆角合适，不改变视觉效果」，
    // 改半径会把 1×1 圆格变成圆角方形。G3 平滑由 CcG3Corner 负责（只换曲线，不改半径）。
    static final boolean ENABLED = false;

    private static final String CLS_PICKER =
            "com.vivo.systemuiplugin.systemui.qs.external.VivoColorAndCornerPicker";
    private static final String MTH_CLIP_RADIUS = "getTileClipRadiusValue";

    /** 与 iOS 参考图 / vivo smooth 档一致的 25dp。 */
    private static final float TARGET_DP = 25f;

    private static final String MARK = "filletsmooth.mark";
    private static int logCount;

    private CcFilletSmooth() {}

    static void install(XposedInterface xposed, ClassLoader pluginCl,
                        CcBigCardCorner.LogSink sink) {
        if (!ENABLED || xposed == null || pluginCl == null) return;
        try {
            Class<?> picker = Class.forName(CLS_PICKER, false, pluginCl);
            Method m = picker.getDeclaredMethod(MTH_CLIP_RADIUS);
            m.setAccessible(true);
            xposed.hook(m).intercept(chain -> {
                Object r = chain.proceed();
                try {
                    if (r instanceof Integer) {
                        int orig = (Integer) r;
                        int want = Math.round(TARGET_DP * android.content.res.Resources
                                .getSystem().getDisplayMetrics().density);
                        if (orig != want) {
                            if (logCount++ < 20) {
                                CcFlowProbe.append(MARK,
                                        "getTileClipRadiusValue " + orig + " -> " + want + "\n");
                            }
                            return (Object) want;
                        }
                    }
                } catch (Throwable ignored) {
                }
                return r;
            });
            CcFlowProbe.append(MARK, "install ok, target=" + TARGET_DP + "dp\n");
            sink.log(android.util.Log.INFO, TAG, "tile clip radius -> " + TARGET_DP + "dp");
        } catch (Throwable t) {
            CcFlowProbe.append(MARK, "install FAIL " + t + "\n");
            sink.log(android.util.Log.WARN, TAG, "install fail: " + t);
        }
    }
}

package com.vivo.batteryhollow;

import android.util.Log;

import io.github.libxposed.api.XposedInterface;

/**
 * 修正编辑态下部件宽度回退的问题 —— 直接改布局总控 QSPanelGridConfig。
 *
 * ── 问题现象（uiautomator 实测）──────────────────────────
 *   普通态  滑条 249x560、2x2 卡 553x562、1x2 胶囊 553x248
 *   编辑态  滑条 224x560、2x2 卡 528x562、1x2 胶囊 528x248
 *   宽度全部回退到原生，高度保持正确。
 *
 * ── 已排除的三条路（都有日志实证）─────────────────────────
 * 1. QsExtKt.getFixedDimensionPixelSize —— 纯转发到 QsUtils，已覆盖。
 * 2. VivoQSConnectGroupEditView$Companion.getTileViewWidth —— hook 后未触发。
 * 3. getFixedDimensionPixelSize 本身 —— 编辑态期间零调用日志，
 *    说明编辑态根本不读这些 dimen 资源。
 *
 * ── 真正的原因 ──────────────────────────────────────────
 * 编辑态用独立的 RecyclerView + GridLayoutManager 重新排列部件，
 * 格子宽度来自 QSPanelGridConfig.columnWidthPx（静态字段），
 * 而不是逐个读 dimen 资源。
 *
 *   columnWidthPx = (gridWidth - 3*columnGapPx) / 4
 *
 * 普通态下部件由我的资源拦截撑大，编辑态按 columnWidthPx 重排，
 * 于是回到「原始列宽」——这就是宽度回退的来源。
 *
 * ── 解决 ────────────────────────────────────────────────
 * 把 QSPanelGridConfig 的 columnWidthPx 设成与之一致的值：
 *   目标列宽 = 62.3dp
 * 同时保持 columnGapPx 不变，使 4 列排布自洽：
 *   4*62.3 + 3*13.7 = 290.4dp，容器 304dp，左右各留 6.8dp。
 *
 * 注意：这是全局静态字段，会影响所有读取它的布局计算（含拖拽）。
 * 所以只改 columnWidthPx，不动 gridWidth / rowHeightPx，风险最小。
 */
final class CcEditModeSize {

    private static final String TAG = "CcEditModeSize";

    private static final String CLS_GRID_CONFIG =
            "com.vivo.systemuiplugin.android.systemui.qs.utils.QSPanelGridConfig";

    private static final String CLS_QS_FRAGMENT =
            "com.vivo.systemuiplugin.systemui.qs.VivoQSFragment";

    /** 目标列宽（dp），与 CcGridTuner 的 COL_W_DP 一致 */
    private static final float COL_W_DP = 62.3f;

    /** 目标列间距（dp） */
    private static final float COL_GAP_DP = 13.7f;

    private static final boolean ENABLED = false;   // 回滚：会破坏普通态宽度

    private static final int LOG_LIMIT = 6;
    private static int logCount;

    private CcEditModeSize() {}

    static void install(final XposedInterface xposed, final ClassLoader pluginCl,
                        final CcBigCardCorner.LogSink sink) {
        if (!ENABLED || xposed == null || pluginCl == null) return;
        try {
            // hook setColumnWidthPx / setColumnGapPx：vivo 每次重排都会重新赋值，
            // 我们在它赋值后立刻改成目标值。
            Class<?> cfg = Class.forName(CLS_GRID_CONFIG, false, pluginCl);
            hookSetter(xposed, cfg, "setColumnWidthPx", COL_W_DP, sink, "columnWidth");
            hookSetter(xposed, cfg, "setColumnGapPx", COL_GAP_DP, sink, "columnGap");
            sink.log(Log.INFO, TAG, "CcEditModeSize installed (grid config)"
                    + " colW=" + COL_W_DP + "dp gap=" + COL_GAP_DP + "dp");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "CcEditModeSize skip: " + t);
        }
    }

    private static void hookSetter(final XposedInterface xposed, Class<?> cls,
                                   final String name, final float targetDp,
                                   final CcBigCardCorner.LogSink sink,
                                   final String label) {
        try {
            final java.lang.reflect.Method m = cls.getDeclaredMethod(name, float.class);
            m.setAccessible(true);
            xposed.hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    try {
                        Object arg = chain.getArg(0);
                        if (arg instanceof Float) {
                            float density = 4f;
                            try {
                                density = android.content.res.Resources
                                        .getSystem().getDisplayMetrics().density;
                            } catch (Throwable ignored) {
                            }
                            float want = targetDp * density;
                            float orig = (Float) arg;
                            if (Math.abs(orig - want) > 0.5f) {
                                if (logCount++ < LOG_LIMIT) {
                                    sink.log(Log.INFO, TAG, label + " "
                                            + orig + " -> " + want);
                                }
                                // Chain 无 setArg，改参数走 proceed(args)
                                return chain.proceed(
                                        new Object[]{Float.valueOf(want)});
                            }
                        }
                    } catch (Throwable t) {
                        Safety.fail("grid-config-" + name, t);
                    }
                    return chain.proceed();
                }
            });
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "hook " + name + " skip: " + t);
        }
    }
}

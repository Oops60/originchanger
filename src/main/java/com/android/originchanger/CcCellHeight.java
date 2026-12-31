package com.android.originchanger;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * 控制中心格子高度（= 组件上下间距）的唯一真源修正。
 *
 * ── 静态实证链（2026-12-26，全部来自 smali 原文，不是猜的）────────────────
 *
 * 1) VivoSuperQSContainer.onAttachedToWindow() 内（VivoSuperQSContainer.smali
 *    L2888-2942，同类构造在 L2954-2970 给 rvSecond 再建一份）：
 *
 *      v7 = QsUtils.getFixedDimensionPixelSize(flow_row_spacing)   // 20dp = 80px
 *      v8 = QsUtils.getFixedDimensionPixelSize(tile_size_1x2_height)// 56dp = 224px
 *      v8 = v8 + v7                                                 // = 304
 *      new FlowLayoutManager(v8, Lambda, true, 0x16)                // p1 -> cellHeight
 *
 * 2) FlowLayoutManager.smali L87：iput p1 -> cellHeight:I
 *    L1487/L1813/L2540/L2588：`cellHeight * rowSpan` 直接当子项高度用。
 *    ⇒ 格子像素高 == cellHeight，2 行卡 == cellHeight*2。
 *
 * 3) 实测：cellHeight = 328 = 248(tile 自身高) + 80(flow_row_spacing)；
 *    2 行卡 656 = 2*328，子部件 553（媒体卡自身高），余量 75。
 *    ⇒ 可见上下间距 == flow_row_spacing。
 *
 * ── 为什么不在 dimen 层改 ────────────────────────────────────────────
 * flow_row_spacing 在 onAttachedToWindow 里被读成 cellHeight 的加数，
 * 而 vivo 的动态资源 ID 会随系统更新整体位移（AGENTS.md 已记录过一次），
 * 在 dimen 层改它既可能改不到、也可能误伤别处。这里改成在
 * 「布局真正在用的那个 cellHeight 字段」上做一次性修正，
 * 与资源 ID / 名字表无关，确定且可验证（落盘 cellheight.mark）。
 *
 * ── 目标值 ──────────────────────────────────────────────────────────
 * 参考图（D:\rom\ref_cc.jpg，1440 宽尺度）实测相邻组件可见间距恒为 56px
 * = 14dp。原生 20dp → 需减 6dp = 24px。
 *   cellHeight 328 -> 304（1 行格 / 4x1 行卡）
 *   2 行卡     656 -> 608（子部件 553 + 55）
 */
final class CcCellHeight {

    private static final String TAG = "CcCellHeight";

    /** 结论已验证后改 false 即整体停用（保留代码，零风险）。 */
    static final boolean ENABLED = true;

    private static final String CLS_CTN =
            "com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.VivoSuperQSContainer";

    /** 参考图目标间距 14dp = 56px。 */
    private static final float TARGET_GAP_DP = 14f;
    /** vivo 原生 flow_row_spacing 20dp = 80px（= 原生可见间距）。 */
    private static final float NATIVE_GAP_DP = 20f;

    private static final String MARK = "cellheight.mark";

    private CcCellHeight() {}

    static void install(XposedInterface xposed, ClassLoader pluginCl,
                        CcBigCardCorner.LogSink sink) {
        if (!ENABLED || xposed == null || pluginCl == null) return;
        try {
            final Class<?> ctn = Class.forName(CLS_CTN, false, pluginCl);
            Method m = ctn.getDeclaredMethod("onAttachedToWindow");
            m.setAccessible(true);
            xposed.hook(m).intercept(chain -> {
                Object r = chain.proceed();
                try {
                    apply(ctn, chain.getThisObject());
                } catch (Throwable t) {
                    CcFlowProbe.append(MARK, "apply err " + t + "\n");
                }
                return r;
            });
            CcFlowProbe.append(MARK, "install ok\n");
            sink.log(android.util.Log.INFO, TAG, "onAttachedToWindow hooked");
        } catch (Throwable t) {
            CcFlowProbe.append(MARK, "install FAIL " + t + "\n");
            sink.log(android.util.Log.WARN, TAG, "install fail: " + t);
        }
    }

    private static void apply(Class<?> ctn, Object self) {
        float density = android.content.res.Resources.getSystem()
                .getDisplayMetrics().density;
        // 单行格子目标 = 部件高(62dp) + 参考图间距(14dp) = 248 + 56 = 304
        int target = Math.round(62f * density) + Math.round(TARGET_GAP_DP * density);
        if (target <= 0) target = 304;

        for (String rvName : new String[]{"rvFirst", "rvSecond"}) {
            Object rv = getField(ctn, self, rvName);
            if (rv == null) {
                CcFlowProbe.append(MARK, rvName + " = null\n");
                continue;
            }
            Object lm = invoke(rv, "getLayoutManager");
            if (lm == null) {
                CcFlowProbe.append(MARK, rvName + " layoutManager = null\n");
                continue;
            }
            Integer ch = getIntField(lm, "cellHeight");
            if (ch == null) {
                CcFlowProbe.append(MARK, rvName + " no cellHeight field ("
                        + lm.getClass().getName() + ")\n");
                continue;
            }
            // 幂等：dimen 通路（flow_row_spacing=14dp）已经给到 304 时这里不动，
            // 只有 dimen 通路没生效（仍是 328/656）才兜底扣到目标值，
            // 避免「dimen 一次 + 这里一次」被扣成 280。
            if (ch == target || ch == target * 2) {
                CcFlowProbe.append(MARK, rvName + " cellHeight=" + ch
                        + " 已是目标，跳过\n");
                continue;
            }
            int want = (ch > target * 2) ? target * 2 : target;
            if (!setIntField(lm, "cellHeight", want)) {
                CcFlowProbe.append(MARK, rvName + " set cellHeight failed\n");
                continue;
            }
            invoke(rv, "requestLayout");
            CcFlowProbe.append(MARK, rvName + " cellHeight " + ch + " -> " + want
                    + "  (target=" + target + " density=" + density + ")\n");
        }
    }

    private static Object getField(Class<?> c, Object o, String name) {
        try {
            Field f = c.getDeclaredField(name);
            f.setAccessible(true);
            return f.get(o);
        } catch (Throwable t) {
            CcFlowProbe.append(MARK, "getField " + name + " err " + t + "\n");
            return null;
        }
    }

    private static Integer getIntField(Object o, String name) {
        try {
            Field f = o.getClass().getField(name);
            f.setAccessible(true);
            return f.getInt(o);
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean setIntField(Object o, String name, int v) {
        try {
            Field f = o.getClass().getField(name);
            f.setAccessible(true);
            f.setInt(o, v);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static Object invoke(Object o, String name) {
        try {
            Method m = o.getClass().getMethod(name);
            m.setAccessible(true);
            return m.invoke(o);
        } catch (Throwable t) {
            return null;
        }
    }
}

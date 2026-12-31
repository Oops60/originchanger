package com.android.originchanger;

import android.util.Log;

import java.lang.reflect.Constructor;

import io.github.libxposed.api.XposedInterface;

/**
 * 控制中心「行间距」（纵向间距）—— 精确命中唯一真源。
 *
 * ── 2026-12-26 全链路实证（smali + aapt2 双证据）──────────────────
 *
 * 行间距不是 dimen 直接排版出来的，而是 RecyclerView 的 ItemDecoration 给的：
 *
 *   VivoQSContainerAdapter$GridViewHolder.<init>  L98-103:
 *       const v1, 0x77071f88
 *       invoke-static {v1}, QsUtils->getFixedDimensionPixelOffset(I)I
 *       -> 作为参数传给 GridSpacingItemDecoration(I)
 *
 *   VivoQSContainerAdapter$GridSpacingItemDecoration.getItemOffsets:
 *       row = position / 4
 *       if (row > 0)         outRect.top    = this.verticalSpacing   // 只在非首行加
 *       if (row == lastRow)  outRect.bottom = this.verticalSpacing
 *
 * aapt2 反查（SystemUIPlugin.apk）：
 *   0x77071f86  vivo_super_qs_grid_horizontal_spacing        20dp
 *   0x77071f88  vivo_super_qs_grid_vertical_spacing           6dp  <- 就是它
 *   0x77071f89  vivo_super_qs_grid_wrapper_inset_bottom      11dp
 *   0x77071f8a  vivo_super_qs_grid_wrapper_inset_h           -6dp
 *   0x77071f8b  vivo_super_qs_grid_wrapper_inset_top         22dp
 *
 * 注：CcGridTuner 里 RES_GRID_H_SPACING(0x77071f86) / RES_GRID_V_SPACING(0x77071f88)
 *     的数字 ID 是错的（实际是 land_center_margin / landscape_data_tile_height_os6），
 *     但 tunedPx 先按**资源名**映射，所以按名字仍然命中，未造成故障。
 *     本类不依赖那张表，直接按装饰器实例下手，不受影响。
 *
 * ── 完整行高公式（2026-12-26 用 ui3.xml 视图树逐值核实，density 4.0）──
 *
 *   格子高（GridItemContainer，wrap_content）= 2×paddingV + 部件高
 *        = 2×40 + 248 = 328px           ← 实测 [112,1108][720,1436] = 328 ✓
 *   行 pitch = 格子高 + verticalSpacing
 *   可见间距 = pitch - 部件高 = 2×paddingV + verticalSpacing
 *
 * 装饰器归零后（本类），ui3.xml 里相邻格子首尾相接 1436==1436，pitch=328 ✓，
 * 即 verticalSpacing 已确定变成 0（否则 pitch 会是 352）。
 *
 * 所以间距 = 2×paddingV + 0 = 80，要变 56 必须让 paddingV 从 40 降到 28。
 * 这一步由 CcCellPadding 负责，**两个 hook 必须同时开**。
 * 多行卡片自动跟随：卡片格子 656 = 2×328 → 608，间距 103 → 55 ✓
 *
 * 注：只改 padding 不改 deco（cc4 状态）时 pitch 恒为 304+24 = 328，
 *   gap = 328-248 = 80 不变 —— 这就是当初误判「padding 无效」的原因：
 *   少的 24px 被装饰器的 24px 补上了。
 *
 * 归零是安全的：装饰器只往 outRect.top/bottom 加值，0 等于不加。
 *
 * ── 为什么 hook 装饰器而不是改 dimen ────────────────────────────
 * 改 0x77071f88 这个 dimen 会同时影响标准 QS 面板网格（QSItemDecoration）。
 * 这里只改控制中心这一个装饰器的构造参数，影响面严格限定在控制中心。
 */
final class CcGridRowSpacing {

    private static final String TAG = "CcRowGap";

    private static final String CLS_DECO =
            "com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.view.VivoQSContainerAdapter$GridSpacingItemDecoration";

    private static final boolean ENABLED = true;

    /**
     * 目标装饰器间距（px，构造参数原值）。
     *
     * 0 -> 行距 = 格子高(304) - 部件高(248) = 56px，与参考图一致。
     * 以后要再调：目标行距 = 56 + 该值。
     */
    private static final int TARGET_PX = 0;

    private static final int LOG_LIMIT = 4;
    private static int logCount;

    private CcGridRowSpacing() {}

    static void install(final XposedInterface xposed, final ClassLoader pluginCl,
                        final CcBigCardCorner.LogSink sink) {
        if (!ENABLED || xposed == null || pluginCl == null) return;
        try {
            final Class<?> cls = Class.forName(CLS_DECO, false, pluginCl);

            int hooked = 0;
            for (final Constructor<?> ctor : cls.getDeclaredConstructors()) {
                // 只接 (I) 这一个：即 verticalSpacing
                final Class<?>[] ps = ctor.getParameterTypes();
                if (ps.length != 1 || ps[0] != int.class) continue;
                try {
                    xposed.hook(ctor).intercept(new XposedInterface.Hooker() {
                        @Override
                        public Object intercept(XposedInterface.Chain chain) throws Throwable {
                            int before;
                            try {
                                Object a0 = chain.getArg(0);
                                before = (a0 instanceof Number)
                                        ? ((Number) a0).intValue() : Integer.MIN_VALUE;
                            } catch (Throwable t) {
                                before = Integer.MIN_VALUE;
                            }
                            if (before != TARGET_PX) {
                                if (logCount++ < LOG_LIMIT) {
                                    sink.log(Log.INFO, TAG, "verticalSpacing "
                                            + before + " -> " + TARGET_PX);
                                }
                                CcAnimScaleFlat.markText("rowgap-set",
                                        "verticalSpacing " + before + " -> " + TARGET_PX);
                                // proceed(Object[]) = 用新参数继续原方法
                                // （proceedWith 系列是替换 this 对象，构造函数不适用）
                                return chain.proceed(
                                        new Object[] { Integer.valueOf(TARGET_PX) });
                            }
                            if (logCount++ < LOG_LIMIT) {
                                sink.log(Log.INFO, TAG, "verticalSpacing already " + before);
                            }
                            return chain.proceed();
                        }
                    });
                    hooked++;
                } catch (Throwable t) {
                    sink.log(Log.WARN, TAG, "ctor skip: " + t);
                }
            }
            sink.log(Log.INFO, TAG, "CcGridRowSpacing installed (hooks=" + hooked
                    + ", target=" + TARGET_PX + "px)");
            CcAnimScaleFlat.markText("rowgap-install", "ok hooks=" + hooked
                    + " target=" + TARGET_PX);
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "CcGridRowSpacing skip: " + t);
            CcAnimScaleFlat.markText("rowgap-install", "SKIP " + t);
        }
    }
}

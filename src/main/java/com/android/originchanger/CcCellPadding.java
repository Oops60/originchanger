package com.android.originchanger;

import android.util.Log;
import android.view.View;

import io.github.libxposed.api.XposedInterface;

/**
 * 控制部件「上下间距」：调整 GridItemContainer 的内边距，并自校准到目标间距。
 *
 * ── 静态实证链（勿再改方向）────────────────────────────────────────
 *
 * 1) GridItemContainer 继承 EditableContainer 继承 RelativeLayout（真实类名可见，
 *    uiautomator 里报 android.widget.RelativeLayout 的就是格子本体）。
 *    GridItemContainer.onMeasure（smali L2455-2662）只有：
 *      · contentView 是 ResizableContainerView 且 enableResize 时把宽 spec 变 EXACTLY
 *      · invoke-super onMeasure
 *      · 记录 dragPinnedHeight（仅拖拽）
 *    没有任何强制高度，也没有 decoration 参与 → 格子高就是 RelativeLayout 的
 *    wrap_content 结果 = 上下 padding + 子视图实际占用高。
 *
 * 2) padding 只由 VivoQSContainerAdapter.onCreateViewHolder 设定：
 *        v0 = getFixedDimensionPixelOffset(0x77071f4d) / 2
 *        container.setPadding(v0, v0, v0, v0)
 *    0x77071f4d = dimen/vivo_super_qs_flow_row_spacing = 20dp → 40px（density 4.0）
 *
 * 3) rv_first 没有有效的 ItemDecoration 偏移（VivoQSContainerAdapter$GridSpacingItemDecoration
 *    确实存在，但只在 row>0 加 top、最后一行加 bottom，且 getItemOffsets 的
 *    首尾相接证据显示它当前没有生效）。
 *
 * ── 实测矛盾（必须由运行时数据裁定）────────────────────────────────
 *   pad 已改成 28，格子内部子视图确实从 top+28 开始（ui9.xml 实证），
 *   但格子高仍是 328 而不是 304 → 还有 24px 无法用「padding + 可见子视图」解释。
 *   24px = 6dp = vivo_super_qs_grid_vertical_spacing，怀疑是某个隐藏/占位子视图
 *   （EditableContainer._placeHolder，tag="PlaceHolder"，LP 可被
 *    setPlaceholderFixedSize 固定成部件尺寸）在测量时仍占高度。
 *
 * ⇒ 因此本 hook 做两件事：
 *   A. 首次布局后 dump 格子完整构成（高度/padding/每个子视图的 tag/类名/可见性/
 *      测量高/布局高/LP 尺寸），落盘成 cellpad-d* 标记 —— 一次就能看清 24px 从哪来。
 *   B. 用「可见间距 = 格子高 − 内容高」反推需要的 padding，自校准到目标间距：
 *        内容高 C、格子高 H、当前 padding P、无法解释的额外量 E = H − 2P − C
 *        目标可见间距 G ⇒ 需要的 padding = (G − E) / 2
 *      E=0 时退化成 P = G/2（就是原本设想的 28px）；E=24 时会自动给出 16px。
 *      安全阀：算出的 padding < 4dp（16px）时拒绝写入，避免把格子顶成畸形。
 *
 * ── 目标（参考图 ref_cc.jpg 实测，1440 宽）──────────────────────────
 *   1×1 / 4×1：格子 328 → 304，部件 248 → 可见间距 56  ✓（参考 56）
 *   2 行卡片 ：格子 656 → 608，部件 553 → 可见间距 55  ✓（参考 55）
 *   横向间距保持现状 58px（已与参考 57~58 一致，不动左右 padding）
 */
final class CcCellPadding {

    private static final String TAG = "CcCellPad";

    private static final String CLS_CELL =
            "com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.view.GridItemContainer";

    private static final String CLS_ADAPTER =
            "com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.view.VivoQSContainerAdapter";

    private static final boolean ENABLED = true;

    /** 大格子原生纵向内边距（dp）= 10dp = 40px。用来识别"这是大格子"。 */
    private static final float NATIVE_PAD_V_DP = 10f;

    /** 创建时的初始纵向内边距（dp）。原生 10dp -> 7dp（28px）。 */
    private static final float CELL_PAD_V_DP = 7f;

    /** 目标「可见间距」（dp）：14dp = 56px，与参考图一致。 */
    private static final float TARGET_GAP_DP = 14f;

    /** 自校准允许的最小 padding（dp）＝ 4dp，低于它视为数据异常，不写。 */
    private static final float MIN_PAD_V_DP = 4f;

    /** 自校准总开关。 */
    private static final boolean CALIBRATE = true;

    private static final int LOG_LIMIT = 6;
    private static int logCount;
    private static int markCount;

    private CcCellPadding() {}

    /**
     * 只改纵向 padding，横向原样保留。
     *
     * 为什么必须「只改纵向 + 只改原生 40px 的容器」：
     *   GridItemContainer 有两种尺寸，padding 也不同 ——
     *     大格子（2x1 / 2x2 / 4x1）：四边 40（10dp）
     *     小圆格（底部 3 行 4 列）：四边 12
     *   cc4 实测：无脑对所有容器设 [40,28,40,28] 会把小圆格的横向 padding 从 12
     *   顶成 40，行 pitch 从 326 变 358。所以只在 pt==pb==原生 40px 时才动手。
     */
    private static boolean applyPadding(View v, CcBigCardCorner.LogSink sink, String stage) {
        try {
            float d = v.getResources().getDisplayMetrics().density;
            if (d < 0.5f || d > 8f) return false;
            int nativeV = Math.round(NATIVE_PAD_V_DP * d);
            int pv = Math.round(CELL_PAD_V_DP * d);

            int pl = v.getPaddingLeft();
            int pt = v.getPaddingTop();
            int pr = v.getPaddingRight();
            int pb = v.getPaddingBottom();

            if (pt == pv && pb == pv) return false;            // 已经改过
            if (pt != nativeV || pb != nativeV) return false;  // 小圆格（padding=12），跳过

            v.setPadding(pl, pv, pr, pv);
            int n = logCount++;
            if (n < LOG_LIMIT) {
                sink.log(Log.INFO, TAG, stage + " pad [" + pl + "," + pt + "," + pr + "," + pb
                        + "] -> [" + pl + "," + pv + "," + pr + "," + pv + "]"
                        + " (d=" + d + ", size " + v.getWidth() + "x" + v.getHeight() + ")");
            }
            return true;
        } catch (Throwable t) {
            Safety.fail("cell-pad-apply", t);
            return false;
        }
    }

    /** 反射取 RecyclerView.ViewHolder.itemView（public 字段），避免引 androidx 依赖。 */
    private static View itemViewOf(Object holder) {
        if (holder == null) return null;
        try {
            java.lang.reflect.Field f = holder.getClass().getField("itemView");
            Object v = f.get(holder);
            return v instanceof View ? (View) v : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static String shortName(String n) {
        if (n == null) return "?";
        int i = n.lastIndexOf('.');
        return i >= 0 ? n.substring(i + 1) : n;
    }

    /**
     * 首次布局后：dump 格子构成 + 自校准 padding。
     *
     * 落盘格式（cellpad-d<N>）：
     *   H=328 pad=28 gap=80 E=24 -> pad2=16 | c0:PlaceHolder#8(GONE) lp=-1x248 m=0x0 l=0x0 | c1:LinearLayout#0 lp=-1x-2 m=528x248 l=528x248
     */
    private static void diagnoseAndFix(View cell, CcBigCardCorner.LogSink sink) {
        try {
            if (!(cell instanceof android.view.ViewGroup)) return;
            android.view.ViewGroup vg = (android.view.ViewGroup) cell;
            float d = cell.getResources().getDisplayMetrics().density;
            if (d < 0.5f || d > 8f) return;

            int H = cell.getHeight();
            int pt = cell.getPaddingTop();
            int pl = cell.getPaddingLeft();
            int pr = cell.getPaddingRight();

            // 内容高 = 可见子视图里最高的那个（占位符若是 GONE 不计入）
            int contentH = 0;
            StringBuilder sb = new StringBuilder();
            int n = vg.getChildCount();
            for (int i = 0; i < n; i++) {
                View c = vg.getChildAt(i);
                Object tag = c.getTag();
                android.view.ViewGroup.LayoutParams lp = c.getLayoutParams();
                if (sb.length() > 0) sb.append(" | ");
                sb.append('c').append(i).append(':').append(shortNameOf(c))
                        .append('#').append(tag == null ? "-" : tag)
                        .append("(v=").append(c.getVisibility())
                        .append(",a=").append(c.getAlpha())
                        .append(") lp=").append(lp == null ? "?" : (lp.width + "x" + lp.height))
                        .append(" m=").append(c.getMeasuredWidth()).append('x').append(c.getMeasuredHeight())
                        .append(" l=").append(c.getWidth()).append('x').append(c.getHeight())
                        .append(" t=").append(c.getTop());
                if (c.getVisibility() == View.VISIBLE && c.getHeight() > contentH) {
                    contentH = c.getHeight();
                }
            }

            int gap = H - contentH;                       // 可见间距
            int E = gap - 2 * pt;                         // 无法解释的额外量
            int targetGap = Math.round(TARGET_GAP_DP * d);
            int want = Math.round((targetGap - E) / 2f);

            StringBuilder out = new StringBuilder();
            out.append("H=").append(H).append(" pad=").append(pt).append('/').append(cell.getPaddingBottom())
                    .append(" C=").append(contentH).append(" gap=").append(gap)
                    .append(" E=").append(E).append(" want=").append(want)
                    .append(" | ").append(sb);

            boolean applied = false;
            if (CALIBRATE && want != pt && want >= Math.round(MIN_PAD_V_DP * d)) {
                cell.setPadding(pl, want, pr, want);
                applied = true;
                out.append(" => pad2=").append(want);
            }

            int k = markCount++;
            if (k < 4) CcAnimScaleFlat.markText("cellpad-d" + k, out.toString());
            if (k < LOG_LIMIT) sink.log(Log.INFO, TAG, "diag " + out);

            if (applied) cell.requestLayout();
        } catch (Throwable t) {
            Safety.fail("cell-pad-diag", t);
        }
    }

    private static String shortNameOf(View v) {
        try {
            return shortName(v.getClass().getName());
        } catch (Throwable t) {
            return "?";
        }
    }

    static void install(final XposedInterface xposed, final ClassLoader pluginCl,
                        final CcBigCardCorner.LogSink sink) {
        install0(xposed, pluginCl, sink);
    }

    private static void install0(final XposedInterface xposed, final ClassLoader pluginCl,
                                 final CcBigCardCorner.LogSink sink) {
        if (!ENABLED || xposed == null || pluginCl == null) return;
        try {
            Class<?> ad = Class.forName(CLS_ADAPTER, false, pluginCl);
            java.lang.reflect.Method target = null;
            for (java.lang.reflect.Method m : ad.getDeclaredMethods()) {
                if ("onCreateViewHolder".equals(m.getName()) && m.getParameterCount() == 2) {
                    target = m;
                    break;
                }
            }
            if (target == null) throw new NoSuchMethodException("onCreateViewHolder");
            target.setAccessible(true);

            xposed.hook(target).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object r = chain.proceed();
                    try {
                        final View v = itemViewOf(r);
                        if (v != null) {
                            // 此时还没 attach、还没 measure，改 padding 才会影响格子高
                            applyPadding(v, sink, "create");
                            v.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
                                private boolean done;

                                @Override
                                public void onLayoutChange(View view, int l, int t, int rr, int b,
                                                           int ol, int ot, int or, int ob) {
                                    if (done || view.getWidth() == 0) return;
                                    done = true;
                                    diagnoseAndFix(view, sink);
                                }
                            });
                        }
                    } catch (Throwable t) {
                        Safety.fail("cell-pad-create", t);
                    }
                    return r;
                }
            });

            sink.log(Log.INFO, TAG, "CcCellPadding installed (padV=" + CELL_PAD_V_DP
                    + "dp, targetGap=" + TARGET_GAP_DP + "dp, calibrate=" + CALIBRATE + ")");
            CcAnimScaleFlat.markText("cellpad-install", "ok padV=" + CELL_PAD_V_DP
                    + " gap=" + TARGET_GAP_DP + " cal=" + CALIBRATE);
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "CcCellPadding skip: " + t);
            CcAnimScaleFlat.markText("cellpad-install", "SKIP " + t);
        }
    }
}

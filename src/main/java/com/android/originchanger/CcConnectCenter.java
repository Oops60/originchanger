package com.android.originchanger;

import android.util.Log;
import android.view.View;
import android.view.ViewGroup;

import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * 单独调整「连接中心」这一横条的位置。
 *
 * ── 为什么不能按类名找 ──────────────────────────────────
 * uiautomator 实测：连接中心是一个普通的 FrameLayout，没有 vivo 专属类名。
 *
 *   FrameLayout [152,1708][1288,1932]  = 284x56dp  y=427dp   text="连接中心"
 *     └ ImageView 36x36dp（图标）
 *     └ TextView  48x16dp（文字）
 *   其格子：RelativeLayout y=1668 h=304 = y417dp h76dp（横跨整行的宽格子）
 *
 * 所以定位靠两个稳定特征：含「连接中心」文字的那一横条，以及它上面的格子容器。
 *
 * ── 做法 ────────────────────────────────────────────────
 * 挂到 VivoSuperQSTileCustomViewImpl 的 layout 上（所有自定义磁贴的公共父类），
 * 遍历其子树找含目标文字的 View，再取它的格子容器加 top margin 下移。
 */
final class CcConnectCenter {

    private static final String TAG = "CcConnectCenter";

    /** 所有自定义磁贴的公共父类 */
    private static final String CLS_TILE_PARENT =
            "com.vivo.systemuiplugin.systemui.qs.tileimpl.os7.VivoSuperQSTileCustomViewImpl";

    /** 用于识别连接中心的文字 */
    private static final String[] KEY_TEXTS = {"连接中心", "扫描更多设备"};

    /** 下移量 */
    /** 补偿滑条放大后与滑条之间的挤压；实测可用余量约 20-25dp，再大就压到下方磁贴 */
    private static final float SHIFT_DOWN_DP = 10f;

    /** 是否在每次布局后保持位移（RecyclerView 重排会重置 translationY） */
    private static final boolean KEEP_ALIVE = false;

    private static final boolean ENABLED = false;

    private static final int LOG_LIMIT = 3;
    private static int logCount;

    private CcConnectCenter() {}

    static void install(final XposedInterface xposed, final ClassLoader pluginCl,
                        final CcBigCardCorner.LogSink sink) {
        if (!ENABLED || xposed == null || pluginCl == null) return;
        try {
            Class<?> cls = Class.forName(CLS_TILE_PARENT, false, pluginCl);
            int hooked = 0;
            for (final java.lang.reflect.Constructor<?> ctor : cls.getDeclaredConstructors()) {
                try {
                    xposed.hook(ctor).intercept(new XposedInterface.Hooker() {
                        @Override
                        public Object intercept(XposedInterface.Chain chain) throws Throwable {
                            Object r = chain.proceed();
                            try {
                                Object self = chain.getThisObject();
                                if (self instanceof View) {
                                    final View v = (View) self;
                                    v.addOnLayoutChangeListener(
                                            new View.OnLayoutChangeListener() {
                                                private boolean done;

                                                @Override
                                                public void onLayoutChange(
                                                        View view, int l, int t, int rr, int b,
                                                        int ol, int ot, int or, int ob) {
                                                    if (done) return;
                                                    if (view.getWidth() == 0) return;
                                                    done = true;
                                                    try {
                                                        View hit = findByText(view);
                                                        if (hit == null) return;
                                                        View cell = climbToCell(hit);
                                                        applyShift(cell, sink);
                                                    } catch (Throwable th) {
                                                        Safety.fail("ccenter", th);
                                                    }
                                                }
                                            });
                                }
                            } catch (Throwable t) {
                                Safety.fail("ccenter-ctor", t);
                            }
                            return r;
                        }
                    });
                    hooked++;
                } catch (Throwable t) {
                    sink.log(Log.WARN, TAG, "ctor skip: " + t);
                }
            }
            sink.log(Log.INFO, TAG, "CcConnectCenter installed hooked=" + hooked
                    + " shift=+" + SHIFT_DOWN_DP + "dp");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "CcConnectCenter skip: " + t);
        }
    }

    /**
     * 从横条（约占 56dp 高）向上爬到承载它的格子容器。
     * uiautomator 实测：横条 FrameLayout h=224px，其格子 RelativeLayout h=304px，
     * 只移动横条自己不会改变位置（父级布局忽略其 margin），必须移动格子。
     */
    private static View climbToCell(View bar) {
        // 目标：类名含 GridItemContainer 的那层（实测 304x76dp），
        // 它是 RecyclerView 的直接子项，移动它等于移动这一个格子。
        for (View cur = bar; cur != null; ) {
            String cn = cur.getClass().getSimpleName();
            if (cn.contains("GridItemContainer")) return cur;
            cur = (cur.getParent() instanceof View) ? (View) cur.getParent() : null;
        }
        return bar;
    }

    /** 深度优先找含有目标文字的 View。 */
    private static View findByText(View v) {
        if (v == null) return null;
        if (v instanceof android.widget.TextView) {
            CharSequence cs = ((android.widget.TextView) v).getText();
            String s = (cs == null) ? "" : cs.toString();
            for (String key : KEY_TEXTS) {
                if (s.contains(key)) {
                    // 返回它的父级（那一横条），而不是文字本身
                    return (v.getParent() instanceof View) ? (View) v.getParent() : v;
                }
            }
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                View f = findByText(g.getChildAt(i));
                if (f != null) return f;
            }
        }
        return null;
    }

    private static void applyShift(View bar, CcBigCardCorner.LogSink sink) {
        try {
            float d = bar.getResources().getDisplayMetrics().density;
            final int shift = Math.round(SHIFT_DOWN_DP * d);
            // 先打印祖先链，确认哪一层才是「整个横条」（宽约 284dp、高 56dp）
            if (logCount < 2) {
                View cur = bar;
                StringBuilder sb = new StringBuilder("chain:");
                for (int i = 0; i < 7 && cur != null; i++) {
                    sb.append(' ').append(cur.getClass().getSimpleName())
                      .append('(').append(Math.round(cur.getWidth() / d)).append('x')
                      .append(Math.round(cur.getHeight() / d)).append("dp)");
                    cur = (cur.getParent() instanceof View) ? (View) cur.getParent() : null;
                }
                sink.log(Log.INFO, TAG, sb.toString());
            }
            // 实测：给连接中心自身或其近邻加 margin 不会移动它（父级布局忽略）。
            // 真正能移动它的是它所在的格子容器，因此沿祖先链逐层尝试，
            // 用 translationY 兜底（translationY 不参与布局，父级无法覆盖）。
            // 结论：连接中心位于 QSRecycleView 内，位置由 LayoutManager 决定，
            // 任何 margin 都会被忽略（实测 topMargin 改了但 y 不变）。
            // 因此一律用 translationY —— 它只影响绘制位置，LayoutManager 无从覆盖。
            View cell = climbToCell(bar);
            // 目的：补偿滑条放大（132->150dp）后吃掉的上方间距，
            // 让连接中心上沿与滑条底部重新拉开。
            // 用 translationY 而非改高度/margin：不影响 RecyclerView 布局，
            // 位移量控制在不会碰到底部磁贴的范围内。
            cell.setTranslationY(shift);
            // 网格重排后 translationY 可能被重置，layout 时持续保持
            if (!KEEP_ALIVE) {
                if (logCount++ < LOG_LIMIT) {
                    sink.log(Log.INFO, TAG, "translationY +" + SHIFT_DOWN_DP + "dp on "
                            + cell.getClass().getSimpleName()
                            + " (prev y=" + cell.getTop() + ")");
                }
                return;
            }
            cell.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
                @Override
                public void onLayoutChange(View v, int l, int t, int rr, int b,
                                           int ol, int ot, int or, int ob) {
                    if (v.getTranslationY() != shift) {
                        v.setTranslationY(shift);
                    }
                }
            });
            if (logCount++ < LOG_LIMIT) {
                sink.log(Log.INFO, TAG, "translationY +" + SHIFT_DOWN_DP + "dp pinned on "
                        + cell.getClass().getSimpleName());
            }
        } catch (Throwable t) {
            Safety.fail("ccenter-shift", t);
        }
    }
}

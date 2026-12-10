package com.android.originchanger;

import android.util.Log;
import android.view.View;
import android.view.ViewGroup;

import io.github.libxposed.api.XposedInterface;

/**
 * 释放网格容器的左右 28dp 边距，让所有格子变宽。
 *
 * ── 实测来源（density 4.0）──────────────────────────────
 *   ConstraintLayout             w=1440 pad[0,0]
 *     FadingEdgeNestedScrollLayout w=1216 marg[112, 452, 112, 0]   <-- 就是这里
 *       QSRecycleView            w=1216 pad[0,0,0,192]
 *         GridItemContainer      w= 304  (每列)  = 76dp
 *
 * 1440 - 112*2 = 1216。左右各 112px（28dp）被 margin 吃掉，
 * 导致每列只有 76dp，而按屏幕宽/4 应该是 90dp。
 *
 * ── 改动 ────────────────────────────────────────────────
 * 把 FadingEdgeNestedScrollLayout 的 left/right margin 归零：
 *   容器 1216 -> 1440px，每列 304 -> 360px (76dp -> 90dp)，放大 1.18 倍
 *
 * topMargin（452px）保持不动，那是垂直位置，单独调整。
 *
 * 这是纯布局改动：LayoutManager 会按新的容器宽度重算所有格子，
 * 因此磁贴、连接卡、媒体卡、滑条会一起变宽，且动效与编辑态天然保留。
 */
final class CcGridWidth {

    private static final String TAG = "CcGridWidth";

    private static final String CLS_RECYCLE =
            "com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.view.QSRecycleView";

    /** 目标左右 margin（0 = 撑满） */
    private static final int TARGET_SIDE_MARGIN = 0;

    private static final boolean ENABLED = false;

    private static final int LOG_LIMIT = 4;
    private static int logCount;
    private static int retry;

    private CcGridWidth() {}

    static void install(final XposedInterface xposed, final ClassLoader pluginCl,
                        final CcBigCardCorner.LogSink sink) {
        if (!ENABLED || xposed == null || pluginCl == null) return;
        try {
            Class<?> cls = Class.forName(CLS_RECYCLE, false, pluginCl);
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
                                    v.post(new Runnable() {
                                        @Override
                                        public void run() {
                                            apply(v, sink);
                                        }
                                    });
                                }
                            } catch (Throwable t) {
                                Safety.fail("grid-width-ctor", t);
                            }
                            return r;
                        }
                    });
                    hooked++;
                } catch (Throwable t) {
                    sink.log(Log.WARN, TAG, "ctor skip: " + t);
                }
            }
            sink.log(Log.INFO, TAG, "CcGridWidth installed hooked=" + hooked);
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "CcGridWidth skip: " + t);
        }
    }

    private static void apply(final View recycleView, final CcBigCardCorner.LogSink sink) {
        try {
            View target = null;
            View cur = recycleView;
            for (int i = 0; i < 3 && cur != null; i++) {
                View p = (cur.getParent() instanceof View) ? (View) cur.getParent() : null;
                if (p == null) break;
                if (p.getClass().getSimpleName().contains("FadingEdge")) {
                    target = p;
                    break;
                }
                cur = p;
            }
            if (target == null) {
                if (retry++ < 12) {
                    recycleView.postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            apply(recycleView, sink);
                        }
                    }, 200);
                } else if (logCount++ < LOG_LIMIT) {
                    sink.log(Log.WARN, TAG, "FadingEdgeNestedScrollLayout not found"
                            + " after retries");
                }
                return;
            }
            ViewGroup.LayoutParams lp = target.getLayoutParams();
            if (!(lp instanceof ViewGroup.MarginLayoutParams)) {
                if (logCount++ < LOG_LIMIT) {
                    sink.log(Log.WARN, TAG, "no MarginLayoutParams on target");
                }
                return;
            }
            ViewGroup.MarginLayoutParams mp = (ViewGroup.MarginLayoutParams) lp;
            if (mp.leftMargin == TARGET_SIDE_MARGIN
                    && mp.rightMargin == TARGET_SIDE_MARGIN) {
                return;
            }
            int oldL = mp.leftMargin;
            int oldR = mp.rightMargin;
            int oldW = target.getWidth();
            mp.leftMargin = TARGET_SIDE_MARGIN;
            mp.rightMargin = TARGET_SIDE_MARGIN;
            target.setLayoutParams(mp);
            target.requestLayout();
            if (logCount++ < LOG_LIMIT) {
                float d = target.getResources().getDisplayMetrics().density;
                sink.log(Log.INFO, TAG, "grid margin L/R " + oldL + "/" + oldR
                        + " -> " + TARGET_SIDE_MARGIN + "/" + TARGET_SIDE_MARGIN
                        + ", width " + oldW + "px(" + (oldW / d) + "dp)"
                        + " -> expect " + (oldW + oldL + oldR) + "px("
                        + ((oldW + oldL + oldR) / d) + "dp)");
            }
            // 布局完成后再记录一次实际宽度
            final View probe = target;
            probe.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (logCount++ < LOG_LIMIT) {
                        float d = probe.getResources().getDisplayMetrics().density;
                        sink.log(Log.INFO, TAG, "actual width now " + probe.getWidth()
                                + "px = " + (probe.getWidth() / d) + "dp");
                    }
                }
            }, 500);
        } catch (Throwable t) {
            Safety.fail("grid-width-apply", t);
        }
    }
}

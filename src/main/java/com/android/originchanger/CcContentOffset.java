package com.android.originchanger;

import android.util.Log;
import android.view.View;
import android.view.ViewGroup;

import io.github.libxposed.api.XposedInterface;

/**
 * 把控制中心内容整体下移。
 *
 * ── 为什么不用 grid_inset_top ──────────────────────────
 * vivo_super_qs_grid_wrapper_inset_top（0x77071f59）实测改到 60dp 后，
 * 网格起点仍然停在 y=452px，纹丝不动。uiautomator 显示真正的起点由
 * vivo_super_qs_container 里的 rv_first_container（LinearLayout）决定：
 *
 *   vivo_super_qs_container      y=0     h=792dp
 *     rv_container               y=0     h=792dp
 *       rv_first_container       y=113dp h=679dp   ← 内容从这里开始
 *         RecyclerView           y=113dp
 *           RelativeLayout       y=113dp (连接卡格子)
 *
 * 452px = 113dp 即「屏幕顶到内容起点」的全部偏移。直接给 rv_first_container
 * 增加顶部偏移，就能整体下移，且不影响内部网格几何与编辑态。
 */
final class CcContentOffset {

    private static final String TAG = "CcContentOffset";

    /** vivo_super_qs_container 的类（RootView 上按 id 查找子 View） */
    private static final String CLS_QS_CONTAINER =
            "com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.VivoSuperQSContainer";

    /** 额外的顶部偏移 */
    private static final float EXTRA_TOP_DP = 30f;

    private static final boolean ENABLED = false;

    private static final int LOG_LIMIT = 3;
    private static int logCount;

    private CcContentOffset() {}

    static void install(final XposedInterface xposed, final ClassLoader pluginCl,
                        final CcBigCardCorner.LogSink sink) {
        if (!ENABLED || xposed == null || pluginCl == null) return;
        try {
            Class<?> cls = Class.forName(CLS_QS_CONTAINER, false, pluginCl);
            for (final java.lang.reflect.Constructor<?> ctor : cls.getDeclaredConstructors()) {
                try {
                    xposed.hook(ctor).intercept(new XposedInterface.Hooker() {
                        @Override
                        public Object intercept(XposedInterface.Chain chain) throws Throwable {
                            Object r = chain.proceed();
                            try {
                                Object self = chain.getThisObject();
                                if (self instanceof View) {
                                    final View root = (View) self;
                                    root.post(new Runnable() {
                                        @Override
                                        public void run() {
                                            applyOffset(root, sink);
                                        }
                                    });
                                }
                            } catch (Throwable t) {
                                Safety.fail("content-offset", t);
                            }
                            return r;
                        }
                    });
                } catch (Throwable t) {
                    sink.log(Log.WARN, TAG, "ctor skip: " + t);
                }
            }
            sink.log(Log.INFO, TAG, "CcContentOffset installed +" + EXTRA_TOP_DP + "dp");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "CcContentOffset skip: " + t);
        }
    }

    private static void applyOffset(View root, CcBigCardCorner.LogSink sink) {
        try {
            View target = findFirstContainer(root);
            if (target == null) {
                if (logCount++ < LOG_LIMIT) {
                    sink.log(Log.WARN, TAG, "rv_first_container not found");
                }
                return;
            }
            ViewGroup.LayoutParams lp = target.getLayoutParams();
            if (!(lp instanceof ViewGroup.MarginLayoutParams)) return;
            ViewGroup.MarginLayoutParams mp = (ViewGroup.MarginLayoutParams) lp;
            float d = target.getResources().getDisplayMetrics().density;
            int extra = Math.round(EXTRA_TOP_DP * d);
            if (mp.topMargin >= extra) return;
            int old = mp.topMargin;
            mp.topMargin = old + extra;
            target.setLayoutParams(mp);
            target.requestLayout();
            if (logCount++ < LOG_LIMIT) {
                sink.log(Log.INFO, TAG, "rv_first_container topMargin "
                        + old + " -> " + mp.topMargin + "px (+"
                        + EXTRA_TOP_DP + "dp)");
            }
        } catch (Throwable t) {
            Safety.fail("content-offset-apply", t);
        }
    }

    /** 深度优先找 id 名包含 rv_first_container 的 View。 */
    private static View findFirstContainer(View v) {
        if (v == null) return null;
        try {
            int id = v.getId();
            if (id != View.NO_ID) {
                String name = v.getResources().getResourceEntryName(id);
                if ("rv_first_container".equals(name)) return v;
            }
        } catch (Throwable ignored) {
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                View f = findFirstContainer(g.getChildAt(i));
                if (f != null) return f;
            }
        }
        return null;
    }
}

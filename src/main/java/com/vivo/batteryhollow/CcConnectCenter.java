package com.vivo.batteryhollow;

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
    private static final float SHIFT_DOWN_DP = 40f;

    private static final boolean ENABLED = true;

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
                                                        applyShift(hit, sink);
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
            // 往上找到承载它的格子（有 margin 可用的那层）
            float d = bar.getResources().getDisplayMetrics().density;
            int shift = Math.round(SHIFT_DOWN_DP * d);
            for (int i = 0; i < 4 && bar != null; i++) {
                ViewGroup.LayoutParams lp = bar.getLayoutParams();
                if (lp instanceof ViewGroup.MarginLayoutParams) {
                    ViewGroup.MarginLayoutParams mp = (ViewGroup.MarginLayoutParams) lp;
                    if (mp.topMargin >= shift) return;
                    int old = mp.topMargin;
                    mp.topMargin = old + shift;
                    bar.setLayoutParams(mp);
                    bar.requestLayout();
                    if (logCount++ < LOG_LIMIT) {
                        sink.log(Log.INFO, TAG, "connect center y="
                                + (bar.getTop()) + " topMargin " + old + " -> " + mp.topMargin
                                + "px (+" + SHIFT_DOWN_DP + "dp) on "
                                + bar.getClass().getSimpleName());
                    }
                    return;
                }
                bar = (bar.getParent() instanceof View) ? (View) bar.getParent() : null;
            }
            if (logCount++ < LOG_LIMIT) {
                sink.log(Log.WARN, TAG, "no margin-capable ancestor for connect center");
            }
        } catch (Throwable t) {
            Safety.fail("ccenter-shift", t);
        }
    }
}

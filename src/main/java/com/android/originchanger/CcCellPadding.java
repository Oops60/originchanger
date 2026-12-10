package com.android.originchanger;

import android.util.Log;
import android.view.View;

import io.github.libxposed.api.XposedInterface;

/**
 * 让部件填满格子：把 GridItemContainer 的内边距归零。
 *
 * 实测（密度 4.0）：
 *   GridItemContainer 608x608 = 152x152dp  padding[40,40,40,40] = 四边各 10dp
 *   部件本体          528x528 = 132x132dp
 *   608 - 40*2 = 528  -> 这就是所有部件「比格子小一圈」的根源
 *
 * 连接卡、媒体卡、滑条全都因此只有 132dp。去掉这 10dp 内边距，
 * 部件即可填满 152dp 的格子（+15.2%），而格子几何不变，
 * 因此不影响排版，也不会影响编辑态的拖拽与占位。
 */
final class CcCellPadding {

    private static final String TAG = "CcCellPad";

    private static final String CLS_CELL =
            "com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.view.GridItemContainer";

    private static final boolean ENABLED = false;

    private static final int LOG_LIMIT = 4;
    private static int logCount;

    private CcCellPadding() {}

    static void install(final XposedInterface xposed, final ClassLoader pluginCl,
                        final CcBigCardCorner.LogSink sink) {
        if (!ENABLED || xposed == null || pluginCl == null) return;
        try {
            Class<?> cls = Class.forName(CLS_CELL, false, pluginCl);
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
                                                    int pl = view.getPaddingLeft();
                                                    int pt = view.getPaddingTop();
                                                    int pr = view.getPaddingRight();
                                                    int pb = view.getPaddingBottom();
                                                    if (pl == 0 && pt == 0 && pr == 0 && pb == 0) {
                                                        return;
                                                    }
                                                    view.setPadding(0, 0, 0, 0);
                                                    view.requestLayout();
                                                    if (logCount++ < LOG_LIMIT) {
                                                        sink.log(Log.INFO, TAG,
                                                                "cell pad [" + pl + "," + pt
                                                                        + "," + pr + "," + pb
                                                                        + "] -> 0, size "
                                                                        + view.getWidth() + "x"
                                                                        + view.getHeight());
                                                    }
                                                }
                                            });
                                }
                            } catch (Throwable t) {
                                Safety.fail("cell-pad", t);
                            }
                            return r;
                        }
                    });
                } catch (Throwable t) {
                    sink.log(Log.WARN, TAG, "ctor skip: " + t);
                }
            }
            sink.log(Log.INFO, TAG, "CcCellPadding installed");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "CcCellPadding skip: " + t);
        }
    }
}

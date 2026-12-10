package com.android.originchanger;

import android.util.Log;
import android.view.View;
import android.view.ViewGroup;

import io.github.libxposed.api.XposedInterface;

/**
 * 找出「格子 152dp 但部件只有 132dp」那 20dp 的去处。
 *
 * 实测（密度 4.0）：
 *   连接卡格子  608x608 px = 152x152 dp
 *   连接卡本体  528x528 px = 132x132 dp
 *   滑条格子    304x608 px =  76x152 dp
 *   滑条本体    224x528 px =  56x132 dp
 * 所有部件都恰好小 20dp，说明是某处统一的 padding/margin。
 * 本探针只读，dump 格子内每一层的尺寸 + padding + margin，定位那 20dp。
 */
final class CcCellProbe {

    private static final String TAG = "CcCell";

    /** 连接卡容器：2x2 的格子入口 */
    private static final String CLS_CELL =
            "com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.view.GridItemContainer";

    private static final int MAX_DUMP = 1;
    private static int dumped;

    private CcCellProbe() {}

    static void install(final XposedInterface xposed, final ClassLoader pluginCl,
                        final CcBigCardCorner.LogSink sink) {
        if (xposed == null || pluginCl == null) return;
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
                                                @Override
                                                public void onLayoutChange(
                                                        View view, int l, int t, int rr, int b,
                                                        int ol, int ot, int or, int ob) {
                                                    if (dumped >= MAX_DUMP) return;
                                                    if (view.getWidth() < 500) return;
                                                    dumped++;
                                                    sink.log(Log.INFO, TAG,
                                                            "=== cell " + view.getWidth()
                                                                    + "x" + view.getHeight()
                                                                    + " ===");
                                                    walk(view, 0, sink);
                                                }
                                            });
                                }
                            } catch (Throwable t) {
                                Safety.fail("cell-probe", t);
                            }
                            return r;
                        }
                    });
                } catch (Throwable t) {
                    sink.log(Log.WARN, TAG, "ctor skip: " + t);
                }
            }
            sink.log(Log.INFO, TAG, "CcCellProbe installed");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "CcCellProbe skip: " + t);
        }
    }

    private static void walk(View v, int depth, CcBigCardCorner.LogSink sink) {
        if (v == null || depth > 7) return;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < depth; i++) sb.append(" . ");
        String cn = v.getClass().getSimpleName();
        if (cn.isEmpty()) cn = v.getClass().getName();
        if (cn.length() > 34) cn = cn.substring(cn.length() - 34);
        sb.append(cn)
                .append(' ').append(v.getWidth()).append('x').append(v.getHeight())
                .append(" = ").append(v.getWidth() / 4f).append('x')
                .append(v.getHeight() / 4f).append("dp")
                .append(" pad[").append(v.getPaddingLeft()).append(',')
                .append(v.getPaddingTop()).append(',')
                .append(v.getPaddingRight()).append(',')
                .append(v.getPaddingBottom()).append(']');
        ViewGroup.LayoutParams lp = v.getLayoutParams();
        if (lp instanceof ViewGroup.MarginLayoutParams) {
            ViewGroup.MarginLayoutParams mp = (ViewGroup.MarginLayoutParams) lp;
            sb.append(" marg[").append(mp.leftMargin).append(',')
                    .append(mp.topMargin).append(',')
                    .append(mp.rightMargin).append(',')
                    .append(mp.bottomMargin).append(']');
        }
        if (lp != null) {
            sb.append(" lp=").append(lp.width).append('x').append(lp.height);
        }
        sink.log(Log.INFO, TAG, sb.toString());
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < Math.min(g.getChildCount(), 6); i++) {
                walk(g.getChildAt(i), depth + 1, sink);
            }
        }
    }
}

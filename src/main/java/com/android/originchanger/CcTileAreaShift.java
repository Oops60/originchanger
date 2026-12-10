package com.android.originchanger;

import android.util.Log;
import android.view.View;
import android.view.ViewGroup;

import io.github.libxposed.api.XposedInterface;

/**
 * 整体下移「磁贴区」—— 即连接中心之后的所有格子。
 *
 * ── 为什么这样切 ────────────────────────────────────────
 * 控制中心是一个 QSRecycleView，每一格是一个 GridItemContainer 子项，
 * 位置由 SpringGridLayoutManager 计算，margin 无效（实测），
 * 所以只用 translationY（不影响布局计算，也就不会挤到别的格子）。
 *
 * 「磁贴区」的界定靠连接中心的文字：找到含「连接中心」的子项索引，
 * 该索引之后的全部子项统一加位移。
 *
 * 与 CcConnectCenter 的分工：
 *   CcConnectCenter 只动连接中心那一格（补偿它与滑条的间距）
 *   CcTileAreaShift 动它下面的所有格子
 */
final class CcTileAreaShift {

    private static final String TAG = "CcTileShift";

    /** RecyclerView 类（所有格子的宿主） */
    private static final String CLS_RECYCLE = "com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.view.QSRecycleView";

    /** 识别连接中心的文字 */
    private static final String KEY_TEXT = "连接中心";

    /** 磁贴区下移量 */
    private static final float SHIFT_DOWN_DP = 16f;

    private static final boolean ENABLED = false;

    private static final int LOG_LIMIT = 3;
    private static int logCount;

    private CcTileAreaShift() {}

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
                                if (self instanceof ViewGroup) {
                                    final ViewGroup rv = (ViewGroup) self;
                                    rv.addOnLayoutChangeListener(
                                            new View.OnLayoutChangeListener() {
                                                @Override
                                                public void onLayoutChange(
                                                        View view, int l, int t, int rr, int b,
                                                        int ol, int ot, int or, int ob) {
                                                    apply(rv, sink);
                                                }
                                            });
                                }
                            } catch (Throwable t) {
                                Safety.fail("tile-shift-ctor", t);
                            }
                            return r;
                        }
                    });
                    hooked++;
                } catch (Throwable t) {
                    sink.log(Log.WARN, TAG, "ctor skip: " + t);
                }
            }
            sink.log(Log.INFO, TAG, "CcTileAreaShift installed hooked=" + hooked
                    + " shift=+" + SHIFT_DOWN_DP + "dp");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "CcTileAreaShift skip: " + t);
        }
    }

    private static void apply(ViewGroup rv, CcBigCardCorner.LogSink sink) {
        try {
            if (rv.getChildCount() == 0) return;
            int idx = indexOfConnectCenter(rv);
            if (idx < 0) return;
            float d = rv.getResources().getDisplayMetrics().density;
            float shift = SHIFT_DOWN_DP * d;
            int moved = 0;
            for (int i = idx + 1; i < rv.getChildCount(); i++) {
                View child = rv.getChildAt(i);
                if (child == null) continue;
                if (child.getTranslationY() != shift) {
                    child.setTranslationY(shift);
                }
                moved++;
            }
            if (logCount++ < LOG_LIMIT) {
                sink.log(Log.INFO, TAG, "tile area shifted +" + SHIFT_DOWN_DP
                        + "dp after index " + idx + ", " + moved + " cell(s)");
            }
        } catch (Throwable t) {
            Safety.fail("tile-shift-apply", t);
        }
    }

    /** 找到含「连接中心」文字的那个子项下标。 */
    private static int indexOfConnectCenter(ViewGroup rv) {
        for (int i = 0; i < rv.getChildCount(); i++) {
            if (containsText(rv.getChildAt(i), KEY_TEXT, 0)) return i;
        }
        return -1;
    }

    private static boolean containsText(View v, String key, int depth) {
        if (v == null || depth > 8) return false;
        if (v instanceof android.widget.TextView) {
            CharSequence cs = ((android.widget.TextView) v).getText();
            if (cs != null && cs.toString().contains(key)) return true;
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                if (containsText(g.getChildAt(i), key, depth + 1)) return true;
            }
        }
        return false;
    }
}

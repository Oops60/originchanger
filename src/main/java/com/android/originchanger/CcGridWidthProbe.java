package com.android.originchanger;

import android.util.Log;
import android.view.View;
import android.view.ViewGroup;

import io.github.libxposed.api.XposedInterface;

/**
 * 定位「网格容器比屏幕窄 224px」的那 28dp 边距。
 *
 * 实测（density 4.0）：
 *   VivoSuperQSContainer       1440px = 360dp
 *   ConstraintLayout           1440px = 360dp
 *   FadingEdgeNestedScrollLayout 1216px = 304dp   <-- 这里少了 224px
 *   QSRecycleView              1216px = 304dp
 *   GridItemContainer           304px =  76dp  (每列)
 *
 * 1440 - 1216 = 224px，左右各 112px = 28dp。
 * 本探针只读：打印这条链上每一层的 尺寸/ padding / margin / 是否被 ConstraintLayout 约束，
 * 找出 28dp 的真正来源。
 */
final class CcGridWidthProbe {

    private static final String TAG = "CcGridWidth";

    private static final String CLS = "com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.view.QSRecycleView";

    private static final int LOG_LIMIT = 2;
    private static int done;

    private CcGridWidthProbe() {}

    static void install(final XposedInterface xposed, final ClassLoader pluginCl,
                        final CcBigCardCorner.LogSink sink) {
        if (xposed == null || pluginCl == null) return;
        try {
            Class<?> cls = Class.forName(CLS, false, pluginCl);
            for (final java.lang.reflect.Constructor<?> ctor : cls.getDeclaredConstructors()) {
                try {
                    xposed.hook(ctor).intercept(new XposedInterface.Hooker() {
                        @Override
                        public Object intercept(XposedInterface.Chain chain) throws Throwable {
                            Object r = chain.proceed();
                            try {
                                Object self = chain.getThisObject();
                                if (self instanceof View) {
                                    ((View) self).post(new Runnable() {
                                        @Override
                                        public void run() {
                                            if (done >= LOG_LIMIT) return;
                                            done++;
                                            dump((View) self, sink);
                                        }
                                    });
                                }
                            } catch (Throwable t) {
                                Safety.fail("grid-width", t);
                            }
                            return r;
                        }
                    });
                } catch (Throwable t) {
                    sink.log(Log.WARN, TAG, "ctor skip: " + t);
                }
            }
            sink.log(Log.INFO, TAG, "CcGridWidthProbe installed");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "CcGridWidthProbe skip: " + t);
        }
    }

    private static void dump(View start, CcBigCardCorner.LogSink sink) {
        try {
            View cur = start;
            int depth = 0;
            while (cur != null && depth < 8) {
                ViewGroup.LayoutParams lp = cur.getLayoutParams();
                StringBuilder sb = new StringBuilder();
                sb.append(cur.getClass().getSimpleName())
                  .append(" w=").append(cur.getWidth())
                  .append(" h=").append(cur.getHeight())
                  .append(" pad[").append(cur.getPaddingLeft()).append(',')
                  .append(cur.getPaddingTop()).append(',')
                  .append(cur.getPaddingRight()).append(',')
                  .append(cur.getPaddingBottom()).append(']');
                if (lp != null) {
                    sb.append(" lp=").append(lp.width).append('x').append(lp.height);
                    if (lp instanceof ViewGroup.MarginLayoutParams) {
                        ViewGroup.MarginLayoutParams mp = (ViewGroup.MarginLayoutParams) lp;
                        sb.append(" marg[").append(mp.leftMargin).append(',')
                          .append(mp.topMargin).append(',')
                          .append(mp.rightMargin).append(',')
                          .append(mp.bottomMargin).append(']');
                    }
                }
                // 父级 padding（不直接引用 androidx，避免编译期缺包）
                if (cur.getParent() instanceof View) {
                    View p = (View) cur.getParent();
                    sb.append(" parent=").append(p.getClass().getSimpleName())
                      .append(" w=").append(p.getWidth())
                      .append(" pad[").append(p.getPaddingLeft()).append(',')
                      .append(p.getPaddingRight()).append(']');
                }
                sink.log(Log.INFO, TAG, sb.toString());
                cur = (cur.getParent() instanceof View) ? (View) cur.getParent() : null;
                depth++;
            }
        } catch (Throwable t) {
            Safety.fail("grid-width-dump", t);
        }
    }
}

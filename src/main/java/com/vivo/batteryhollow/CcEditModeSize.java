package com.vivo.batteryhollow;

import android.util.Log;
import android.view.View;

import io.github.libxposed.api.XposedInterface;

/**
 * 精确探针：动画起点的实际宽度（只读，不改行为）。
 *
 * ══════════════════════════════════════════════════════════════
 * 静态研究得出的动画起点链路
 * ══════════════════════════════════════════════════════════════
 *
 *   VivoQSDetail.handleShowingDetail(QSTile, QSTileView)
 *     -> post(Lambda0)
 *     -> handleShowingDetail(DetailAdapter, View view, int,int,int,boolean, QSTileView)
 *     -> setFrom(view)                        // mFrom = 被点击的 tile View
 *     -> getFromWidth() = mFrom.getViewWidth() = View.getWidth()
 *     -> mFromWidth
 *     -> DetailAnimData.setCardWidthStart(mFromWidth)   // 动画起始宽度
 *
 * ══════════════════════════════════════════════════════════════
 * 要验证的问题
 * ══════════════════════════════════════════════════════════════
 *   用户观察：不改滑条宽度时动画正常；改成 62.3dp 后出现"先收缩再放大"。
 *   推测：动画起点拿到的是原生 56dp（224px）而不是改后的 62.3dp（249px）。
 *
 *   这个探针直接打印 setFrom 传入的 view 的实时宽度，
 *   确认动画起点到底是多少。
 *
 * ══════════════════════════════════════════════════════════════
 * 安全约束（事故后定下）
 * ══════════════════════════════════════════════════════════════
 *   - 只 hook 这一个精确方法（7 个参数）
 *   - 绝不 hook 全局 android.view.View 方法
 *   - 绝不 hook 触摸事件
 */
final class CcEditModeSize {

    private static final String TAG = "CcAnimStart";

    private static final String CLS_DETAIL =
            "com.vivo.systemuiplugin.systemui.vivoqscenter.tileimpl.VivoQSDetail";

    private static final boolean ENABLED = true;

    private static final int LOG_LIMIT = 15;
    private static int logCount;

    private CcEditModeSize() {}

    static void install(final XposedInterface xposed, final ClassLoader pluginCl,
                        final CcBigCardCorner.LogSink sink) {
        if (!ENABLED || xposed == null || pluginCl == null) return;
        try {
            Class<?> cls = Class.forName(CLS_DETAIL, false, pluginCl);
            sink.log(Log.INFO, TAG, "loaded " + cls.getSimpleName());

            java.lang.reflect.Method m = null;
            for (java.lang.reflect.Method cand : cls.getDeclaredMethods()) {
                Class<?>[] pt = cand.getParameterTypes();
                if ("handleShowingDetail".equals(cand.getName())
                        && pt.length == 7
                        && View.class.isAssignableFrom(pt[1])) {
                    m = cand;
                    break;
                }
            }
            if (m == null) {
                sink.log(Log.WARN, TAG, "handleShowingDetail(7 args) not found");
                return;
            }
            m.setAccessible(true);
            xposed.hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    try {
                        Object self = chain.getThisObject();
                        Object view = chain.getArg(1);   // p2 = View
                        Object tileView = chain.getArg(6); // p7 = QSTileView
                        if (view instanceof View && logCount++ < LOG_LIMIT) {
                            View v = (View) view;
                            StringBuilder sb = new StringBuilder();
                            sb.append("view=").append(v.getClass().getSimpleName())
                              .append(" width=").append(v.getWidth())
                              .append(" measured=").append(v.getMeasuredWidth())
                              .append(" height=").append(v.getHeight())
                              .append(" scale=").append(v.getScaleX())
                              .append(",").append(v.getScaleY());
                            if (tileView instanceof View) {
                                View tv = (View) tileView;
                                sb.append(" | tileView=").append(tv.getClass().getSimpleName())
                                  .append(" width=").append(tv.getWidth())
                                  .append(" measured=").append(tv.getMeasuredWidth());
                            }
                            sink.log(Log.INFO, TAG, sb.toString());
                        }
                    } catch (Throwable t) {
                        Safety.fail("anim-start", t);
                    }
                    return chain.proceed();
                }
            });
            sink.log(Log.INFO, TAG, "probe installed on handleShowingDetail");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "skip: " + t);
        }
    }
}

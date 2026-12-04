package com.vivo.batteryhollow;

import android.util.Log;
import android.view.View;
import android.view.ViewGroup;

import io.github.libxposed.api.XposedInterface;

/**
 * 让滑条撑满格子宽度（参与布局，非缩放）。
 *
 * ── 实测结构（uiautomator, density 4.0）────────────────
 *   格子        x=720..1024  304px = 76dp
 *   滑条        x=760.. 984  224px = 56dp
 *                ↑左40px      ↑右40px   差值 = 格子的 padding
 *
 * 即滑条只有格子宽度的 73.7%。它宽度被固定为 224px 而非 match_parent，
 * 所以之前把格子 padding 归零只改变了位置、没改变尺寸。
 *
 * ── 目标 ────────────────────────────────────────────────
 * 把滑条的 layout_width 设为 MATCH_PARENT，让它占满 304px。
 * 这是真正的布局改动（会参与 measure/layout），因此：
 *   - 不需要 setScale
 *   - 不会溢出格子、不会覆盖邻居
 *   - 滑条从 224px -> 304px，即放大 1.36 倍
 *
 * 与 iOS 对比（占屏宽）：iOS 17.30%，vivo 原生 10.76%
 * 撑满格子后约 304/1440 = 21.1%，会比 iOS 宽，届时可用格子的水平 padding 微调。
 */
final class CcSliderFill {

    private static final String TAG = "CcSliderFill";

    private static final String[] CLASSES = {
            "com.vivo.systemuiplugin.systemui.qs.volume.VivoQsVolumeSeekBar",
            "com.vivo.systemuiplugin.systemui.qs.ui.VivoQsBrightnessSeekBar",
    };

    /** true = 撑满父级宽度；false = 只观测 */
    private static final boolean ENABLED = true;

    private static final int LOG_LIMIT = 6;
    private static int logCount;

    private CcSliderFill() {}

    static void install(final XposedInterface xposed, final ClassLoader pluginCl,
                        final CcBigCardCorner.LogSink sink) {
        if (!ENABLED || xposed == null || pluginCl == null) return;
        for (final String name : CLASSES) {
            try {
                Class<?> cls = Class.forName(name, false, pluginCl);
                java.lang.reflect.Method m = cls.getMethod("onAttachedToWindow");
                xposed.hook(m).intercept(new XposedInterface.Hooker() {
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
                                        fill(v, name, sink);
                                    }
                                });
                            }
                        } catch (Throwable t) {
                            Safety.fail("slider-fill-attach", t);
                        }
                        return r;
                    }
                });
                sink.log(Log.INFO, TAG, "hooked attach on " + shortName(name));
            } catch (Throwable t) {
                sink.log(Log.WARN, TAG, "skip " + shortName(name) + ": " + t);
            }
        }
    }

    private static void fill(final View v, final String name,
                             final CcBigCardCorner.LogSink sink) {
        try {
            if (v.getWidth() <= 0) {
                v.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        fill(v, name, sink);
                    }
                }, 400);
                return;
            }
            ViewGroup.LayoutParams lp = v.getLayoutParams();
            View parent = (v.getParent() instanceof View) ? (View) v.getParent() : null;
            if (lp == null || parent == null) return;
            if (lp.width == ViewGroup.LayoutParams.MATCH_PARENT) {
                // 尺寸已被 match_parent 撑满，224px 的限制来自父级的水平 padding。
                // 向上找带 padding 的祖先并归零，让它真正占满格子。
                float dd = v.getResources().getDisplayMetrics().density;
                View cur = parent;
                int depth = 0;
                StringBuilder sb = new StringBuilder();
                while (cur != null && depth < 4) {
                    int pl = cur.getPaddingLeft();
                    int pr = cur.getPaddingRight();
                    sb.append(cur.getClass().getSimpleName())
                      .append("[pad ").append(pl).append(',').append(pr).append("] ");
                    if (pl > 0 || pr > 0) {
                        cur.setPadding(0, cur.getPaddingTop(), 0, cur.getPaddingBottom());
                        cur.requestLayout();
                    }
                    cur = (cur.getParent() instanceof View) ? (View) cur.getParent() : null;
                    depth++;
                }
                if (logCount++ < LOG_LIMIT) {
                    sink.log(Log.INFO, TAG, shortName(name) + " pad chain: " + sb
                            + " self=" + v.getWidth() + "px=" + (v.getWidth() / dd) + "dp");
                }
                return;
            }
            int oldW = v.getWidth();
            int oldLp = lp.width;
            lp.width = ViewGroup.LayoutParams.MATCH_PARENT;
            v.setLayoutParams(lp);
            v.requestLayout();
            if (logCount++ < LOG_LIMIT) {
                float d = v.getResources().getDisplayMetrics().density;
                sink.log(Log.INFO, TAG, shortName(name) + " width lp " + oldLp
                        + " -> MATCH_PARENT (was " + oldW + "px=" + (oldW / d) + "dp,"
                        + " parent=" + parent.getWidth() + "px="
                        + (parent.getWidth() / d) + "dp)");
            }
        } catch (Throwable t) {
            Safety.fail("slider-fill", t);
        }
    }

    private static String shortName(String fqcn) {
        return fqcn.substring(fqcn.lastIndexOf('.') + 1);
    }
}

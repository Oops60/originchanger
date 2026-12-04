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

    /**
     * 目标：让滑条宽度等于 iOS 的占屏比 17.30%。
     *   格子 304px，目标 1440*0.1730 = 249px
     *   -> 左右各留 (304-249)/2 = 27.5px ≈ 28px (7dp)
     * 归零 padding 会到 304px(21.1%) 太宽，撑满格子也不对，需要精确留边。
     */
    /** 实测线性关系（格子 304px）：宽度 = 304 - padding*2。
     *  padding 40 -> 224px(原生16.7%)   padding 0 -> 304px(21.1%)
     *  目标 244px(16.9%, iOS 17.3%) -> padding 30px */
    private static final int CELL_PAD_PX = 30;

    private static final boolean ENABLED = false;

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
            // 只调格子的水平 padding。不要再改 lp.width —— 实测会被父级覆盖，
            // 反而把宽度压到 184px，破坏「宽度 = 304 - padding*2」这个可靠关系。
            View cell = v;
            for (int i = 0; i < 5 && cell != null; i++) {
                if (cell.getClass().getSimpleName().contains("GridItemContainer")) {
                    break;
                }
                cell = (cell.getParent() instanceof View) ? (View) cell.getParent() : null;
            }
            if (cell == null || !cell.getClass().getSimpleName().contains("GridItemContainer")) {
                if (logCount++ < LOG_LIMIT) {
                    sink.log(Log.WARN, TAG, shortName(name) + " cell not found");
                }
                return;
            }
            if (cell.getPaddingLeft() == CELL_PAD_PX
                    && cell.getPaddingRight() == CELL_PAD_PX) {
                return;
            }
            int old = cell.getPaddingLeft();
            cell.setPadding(CELL_PAD_PX, cell.getPaddingTop(),
                    CELL_PAD_PX, cell.getPaddingBottom());
            cell.requestLayout();
            if (logCount++ < LOG_LIMIT) {
                float d = v.getResources().getDisplayMetrics().density;
                sink.log(Log.INFO, TAG, shortName(name) + " cell pad " + old
                        + " -> " + CELL_PAD_PX + "px, expect width "
                        + (cell.getWidth() - CELL_PAD_PX * 2) + "px");
            }
        } catch (Throwable t) {
            Safety.fail("slider-fill", t);
        }
    }

    private static String shortName(String fqcn) {
        return fqcn.substring(fqcn.lastIndexOf('.') + 1);
    }
}

package com.android.originchanger;

import android.util.Log;
import android.view.View;

import io.github.libxposed.api.XposedInterface;

/**
 * 收窄音量/亮度滑条的视觉宽度（纯绘制层，不改布局）。
 *
 * 为什么必须用 setScaleX：
 * 滑条尺寸由父级 LayoutManager 强制分配，改 LayoutParams / margin 全部无效。证据：
 *   CcSliderSize 日志 "VivoQsVolumeSeekBar size 224x528 -> 264x560px"
 *   uiautomator 实测 仍为 224x528px
 * 即"改成功"只是日志，实际被覆盖。setScaleX 只影响绘制，不参与 measure/layout。
 *
 * 尺寸依据（uiautomator, density 4.0）：
 *   格子         304x608px = 76x152dp
 *   视觉胶囊     304x600px = 76x150dp   <- 眼睛看到的那层
 *   内层 SeekBar 224x528px = 56x132dp
 * iOS 26 实测 67.0 x 150.7pt，占屏宽 17.05%；vivo 占 21.10%
 * 目标 360dp x 17.05% = 61.4dp -> scaleX = 61.4/76 ~= 0.808
 *
 * 挂载点用 onAttachedToWindow：hook 构造函数 + addOnLayoutChangeListener 从未触发过。
 */
final class CcSliderWidth {

    private static final String TAG = "CcSliderWidth";

    private static final String[] CLASSES = {
            "com.vivo.systemuiplugin.systemui.qs.volume.VivoQsVolumeSeekBar",
            "com.vivo.systemuiplugin.systemui.qs.ui.VivoQsBrightnessSeekBar",
    };

    /**
     * 关键修正：uiautomator 的 GridItemContainer 304px(76dp) 是「格子 bounds」，
     * 实际可见胶囊只有 155px(38.8dp)。按占屏宽比对：
     *   vivo 155/1440 = 10.76%   iOS 204/1179 = 17.30%
     * 所以是「放大」而不是缩小：scaleX = 17.30/10.76 = 1.61
     * 高度同理：vivo 约 11.8% 屏高，iOS 17.6% -> scaleY = 1.49
     */
    private static final float SCALE_X = 1.61f;
    private static final float SCALE_Y = 1.49f;

    private static final boolean ENABLED = false;

    private static final int LOG_LIMIT = 6;
    private static int logCount;

    private CcSliderWidth() {}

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
                                        applyScale(v, name, sink);
                                    }
                                });
                            }
                        } catch (Throwable t) {
                            Safety.fail("slider-scale-attach", t);
                        }
                        return r;
                    }
                });
                sink.log(Log.INFO, TAG, "hooked attach on " + shortName(name));
            } catch (Throwable t) {
                sink.log(Log.WARN, TAG, "skip " + shortName(name) + ": " + t);
            }
        }
        sink.log(Log.INFO, TAG, "CcSliderWidth ready scaleX=" + SCALE_X
                + " scaleY=" + SCALE_Y);
    }

    private static void applyScale(final View v, final String name,
                                   final CcBigCardCorner.LogSink sink) {
        try {
            View target = v;
            int w = v.getWidth();
            View p = (v.getParent() instanceof View) ? (View) v.getParent() : null;
            for (int i = 0; i < 3 && p != null; i++) {
                if (p.getWidth() > w + 20) {
                    target = p;
                    break;
                }
                p = (p.getParent() instanceof View) ? (View) p.getParent() : null;
            }
            if (target.getWidth() <= 0) {
                if (logCount++ < LOG_LIMIT) {
                    sink.log(Log.WARN, TAG, "width 0 on " + shortName(name) + ", retry");
                }
                v.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        applyScale(v, name, sink);
                    }
                }, 400);
                return;
            }
            if (Math.abs(target.getScaleX() - SCALE_X) < 0.001f
                    && Math.abs(target.getScaleY() - SCALE_Y) < 0.001f) {
                return;
            }
            target.setScaleX(SCALE_X);
            target.setScaleY(SCALE_Y);
            if (logCount++ < LOG_LIMIT) {
                float d = v.getResources().getDisplayMetrics().density;
                sink.log(Log.INFO, TAG, shortName(name) + " target="
                        + target.getClass().getSimpleName()
                        + " w=" + target.getWidth() + "px h=" + target.getHeight() + "px"
                        + " scale(" + SCALE_X + "," + SCALE_Y + ")");
            }
        } catch (Throwable t) {
            Safety.fail("slider-scale-apply", t);
        }
    }

    private static String shortName(String fqcn) {
        return fqcn.substring(fqcn.lastIndexOf('.') + 1);
    }
}

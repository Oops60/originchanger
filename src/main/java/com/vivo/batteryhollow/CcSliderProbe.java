package com.vivo.batteryhollow;

import android.util.Log;
import android.view.View;

import io.github.libxposed.api.XposedInterface;

/**
 * 测量音量/亮度滑条的尺寸约束来源。
 *
 * 实测现状（iQOO15，密度 4.0）：
 *   滑条格子  304x608 px = 76x152 dp
 *   滑条本体  224x528 px = 56x132 dp     ← 比格子矮 20dp
 *   目标（HC/iOS）：58 x 172 dp
 *
 * 本探针只读：记录 onMeasure 收到的 spec 与最终 setMeasuredDimension 的结果，
 * 判断是「父级格子把滑条卡住了」还是「滑条自己只要这么高」。
 * 结论决定放大方式：前者要改格子，后者直接改滑条。
 */
final class CcSliderProbe {

    private static final String TAG = "CcSliderProbe";

    private static final String[] CLASSES = {
            "com.vivo.systemuiplugin.systemui.qs.ui.VivoQsVolumeSeekBar",
            "com.vivo.systemuiplugin.systemui.qs.ui.VivoQsBrightnessSeekBar",
    };

    private static final int LOG_LIMIT = 6;
    private static int logCount;

    private CcSliderProbe() {}

    static void install(final XposedInterface xposed, final ClassLoader pluginCl,
                        final CcBigCardCorner.LogSink sink) {
        if (xposed == null || pluginCl == null) return;
        for (final String name : CLASSES) {
            try {
                Class<?> cls = Class.forName(name, false, pluginCl);
                java.lang.reflect.Method m = cls.getDeclaredMethod(
                        "onMeasure", int.class, int.class);
                m.setAccessible(true);
                xposed.hook(m).intercept(new XposedInterface.Hooker() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        Object r = chain.proceed();
                        try {
                            Object self = chain.getThisObject();
                            if (self instanceof View && logCount < LOG_LIMIT) {
                                View v = (View) self;
                                int ws = (Integer) chain.getArg(0);
                                int hs = (Integer) chain.getArg(1);
                                logCount++;
                                sink.log(Log.INFO, TAG,
                                        shortName(name)
                                                + " specW=" + View.MeasureSpec.getSize(ws)
                                                + "(" + mode(ws) + ")"
                                                + " specH=" + View.MeasureSpec.getSize(hs)
                                                + "(" + mode(hs) + ")"
                                                + " -> " + v.getMeasuredWidth()
                                                + "x" + v.getMeasuredHeight()
                                                + "px = "
                                                + (v.getMeasuredWidth() / 4f) + "x"
                                                + (v.getMeasuredHeight() / 4f) + "dp");
                            }
                        } catch (Throwable t) {
                            Safety.fail("slider-probe", t);
                        }
                        return r;
                    }
                });
                sink.log(Log.INFO, TAG, "probe installed on " + shortName(name));
            } catch (Throwable t) {
                sink.log(Log.WARN, TAG, "probe skip " + shortName(name) + ": " + t);
            }
        }
    }

    private static String shortName(String fqcn) {
        return fqcn.substring(fqcn.lastIndexOf('.') + 1);
    }

    private static String mode(int spec) {
        switch (View.MeasureSpec.getMode(spec)) {
            case View.MeasureSpec.EXACTLY: return "EXACT";
            case View.MeasureSpec.AT_MOST: return "ATMOST";
            default: return "UNSPEC";
        }
    }
}

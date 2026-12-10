package com.android.originchanger;

import android.util.Log;
import android.view.View;
import android.view.ViewGroup;

import io.github.libxposed.api.XposedInterface;

/**
 * 查清滑条胶囊宽度到底由谁决定。
 *
 * 困惑点：
 *   CcSliderFill 日志说 VivoQsBrightnessSlider lp.width 224 -> 249
 *   实测渲染宽度却是 196px（不是 224，也不是 249）
 * 说明真正决定绘制宽度的，既不是 lp.width，也不是原始 224。
 *
 * 本探针在 layout 完成后，把滑条子树的每一层都打出来：
 *   w/h、lp.width、padding、background 的 class 与固有宽高。
 * 背景 drawable 的 intrinsicWidth 是关键候选 —— 如果它是固定 px，
 * 那么 View 再宽，胶囊也只画那么大。
 */
final class CcSliderCapsuleProbe {

    private static final String TAG = "CcCapsule";

    private static final String[] CLASSES = {
            "com.vivo.systemuiplugin.systemui.qs.volume.VivoQsVolumeSeekBar",
            "com.vivo.systemuiplugin.systemui.qs.ui.VivoQsBrightnessSeekBar",
    };

    private static final int LOG_LIMIT = 1;
    private static int done;

    private CcSliderCapsuleProbe() {}

    static void install(final XposedInterface xposed, final ClassLoader pluginCl,
                        final CcBigCardCorner.LogSink sink) {
        if (xposed == null || pluginCl == null) return;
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
                                v.postDelayed(new Runnable() {
                                    @Override
                                    public void run() {
                                        if (done >= LOG_LIMIT) return;
                                        done++;
                                        dump(v, sink);
                                    }
                                }, 900);
                            }
                        } catch (Throwable t) {
                            Safety.fail("capsule-attach", t);
                        }
                        return r;
                    }
                });
            } catch (Throwable t) {
                sink.log(Log.WARN, TAG, "skip " + shortName(name) + ": " + t);
            }
        }
        sink.log(Log.INFO, TAG, "CcSliderCapsuleProbe installed");
    }

    private static void dump(View v, CcBigCardCorner.LogSink sink) {
        try {
            walk(v, 0, sink);
        } catch (Throwable t) {
            Safety.fail("capsule-dump", t);
        }
    }

    private static void walk(View v, int depth, CcBigCardCorner.LogSink sink) {
        if (v == null || depth > 4) return;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < depth; i++) sb.append("  ");
        sb.append(v.getClass().getSimpleName())
          .append(" [").append(v.getWidth()).append('x').append(v.getHeight()).append(']');
        ViewGroup.LayoutParams lp = v.getLayoutParams();
        if (lp != null) sb.append(" lp=").append(lp.width).append('x').append(lp.height);
        if (v.getPaddingLeft() != 0 || v.getPaddingRight() != 0) {
            sb.append(" pad=").append(v.getPaddingLeft()).append('/').append(v.getPaddingRight());
        }
        android.graphics.drawable.Drawable bg = v.getBackground();
        if (bg != null) {
            sb.append(" bg=").append(bg.getClass().getSimpleName())
              .append('(').append(bg.getIntrinsicWidth()).append('x')
              .append(bg.getIntrinsicHeight()).append(')');
        }
        sink.log(Log.INFO, TAG, sb.toString());
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                walk(g.getChildAt(i), depth + 1, sink);
            }
        }
    }

    private static String shortName(String fqcn) {
        return fqcn.substring(fqcn.lastIndexOf('.') + 1);
    }
}

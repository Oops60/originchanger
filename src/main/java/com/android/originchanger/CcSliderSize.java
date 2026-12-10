package com.android.originchanger;

import android.util.Log;
import android.view.View;
import android.view.ViewGroup;

import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * 把音量/亮度滑条放大到 iOS 的实际尺寸。
 *
 * 实测对比（iQOO15，密度 4.0）：
 *   vivo 原生  56 x 132 dp
 *   iOS 实际   66 x 150 dp（宽高比 1:2.3，vivo 1:2.36，比例本就接近，只是整体小约 15%）
 *   格子       76 x 152 dp -> 150dp 高度正好装得下，不溢出、不挤压邻接元素
 *
 * 关键：改尺寸的时机
 * 滑条三层都没有 onMeasure（VivoQsVolumeSlider / SeekBar / VivoQsSeekBar），尺寸由父级格子
 * 分配；内部图标位置依赖 onLayout 里的 getHeight() - mIcon.getHeight() - mIconMargin。
 * 若在 onLayoutChange 回调里直接改 LayoutParams，会与正在进行的布局冲突，导致太阳/音量
 * 图标掉到胶囊底部。因此推迟到下一帧 post 执行，让 vivo 走一次完整 measure + layout。
 */
final class CcSliderSize {

    private static final String TAG = "CcSliderSize";

    private static final String[] CLASSES = {
            // 中间容器：真正卡住尺寸的是这两层，只改 SeekBar 会被它们重置回去
            "com.vivo.systemuiplugin.systemui.qs.volume.VivoQsVolumeSlider",
            "com.vivo.systemuiplugin.systemui.qs.brightness.VivoQsBrightnessSlider",
            // 滑条本体
            "com.vivo.systemuiplugin.systemui.qs.volume.VivoQsVolumeSeekBar",
            "com.vivo.systemuiplugin.systemui.qs.ui.VivoQsBrightnessSeekBar",
    };

    /** iOS 实际宽度约 66dp（格子宽 76dp，有余量） */
    private static final float TARGET_W_DP = 66f;

    /** 高度 140dp：150dp 会把它与连接中心的余量吃光（实测重叠 11px），140 给两头各留一半 */
    private static final float TARGET_H_DP = 140f;

    /** 实测：LayoutParams 被父级 LayoutManager 覆盖，改后 uiautomator 仍显示原尺寸，已停用 */
    private static final boolean ENABLED = false;

    private static final int LOG_LIMIT = 6;
    private static int logCount;

    private CcSliderSize() {}

    static void install(final XposedInterface xposed, final ClassLoader pluginCl,
                        final CcBigCardCorner.LogSink sink) {
        if (!ENABLED || xposed == null || pluginCl == null) return;
        for (final String name : CLASSES) {
            try {
                Class<?> cls = Class.forName(name, false, pluginCl);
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
                                                    private boolean posted;

                                                    @Override
                                                    public void onLayoutChange(
                                                            View view, int l, int t, int rr, int b,
                                                            int ol, int ot, int or, int ob) {
                                                        if (posted) return;
                                                        if (view.getWidth() == 0) return;
                                                        posted = true;
                                                        view.post(new Runnable() {
                                                            @Override
                                                            public void run() {
                                                                applySize(view, name, sink);
                                                            }
                                                        });
                                                    }
                                                });
                                    }
                                } catch (Throwable t) {
                                    Safety.fail("slider-size-ctor", t);
                                }
                                return r;
                            }
                        });
                    } catch (Throwable t) {
                        sink.log(Log.WARN, TAG, "ctor skip: " + t);
                    }
                }
                sink.log(Log.INFO, TAG, "CcSliderSize installed on " + shortName(name)
                        + " -> " + TARGET_W_DP + "x" + TARGET_H_DP + "dp");
            } catch (Throwable t) {
                sink.log(Log.WARN, TAG, "CcSliderSize skip " + shortName(name) + ": " + t);
            }
        }
    }

    /** 改尺寸 + 重算胶囊圆角。必须在布局周期之外调用。 */
    private static void applySize(View view, String name, CcBigCardCorner.LogSink sink) {
        try {
            float d = view.getResources().getDisplayMetrics().density;
            ViewGroup.LayoutParams lp = view.getLayoutParams();
            if (lp == null) return;
            int wantW = Math.round(TARGET_W_DP * d);
            int wantH = Math.round(TARGET_H_DP * d);
            if (lp.width == wantW && lp.height == wantH) return;
            int oldW = view.getWidth();
            int oldH = view.getHeight();
            lp.width = wantW;
            lp.height = wantH;
            view.setLayoutParams(lp);
            // 胶囊圆角 = 宽度一半；尺寸变了必须重设，否则变直角
            float rad = wantW / 2f;
            try {
                Method setR = findMethod(view.getClass(),
                        "setCustomRadius", float.class, float.class);
                if (setR != null) setR.invoke(view, rad, rad);
            } catch (Throwable ignored) {
            }
            try {
                Method upd = findMethod(view.getClass(),
                        "updateRadius", float.class, float.class, boolean.class);
                if (upd != null) upd.invoke(view, rad, rad, true);
            } catch (Throwable ignored) {
            }
            // 关键：尺寸变了必须重建裁剪路径。
            // VivoEffectView.invalidatePath() 会按新尺寸重算胶囊路径；
            // 不调用的话路径还是旧的 132dp，底部图标正好落在裁剪区外被切掉。
            try {
                Method inv = findMethod(view.getClass(), "invalidatePath");
                if (inv != null) inv.invoke(view);
            } catch (Throwable ignored) {
            }
            try {
                Method rs = findMethod(view.getClass(),
                        "resizePath", float.class, float.class, float.class, float.class);
                if (rs != null) {
                    rs.invoke(view, 0f, 0f, (float) wantW, (float) wantH);
                }
            } catch (Throwable ignored) {
            }
            view.invalidate();
            view.requestLayout();
            if (logCount++ < LOG_LIMIT) {
                sink.log(Log.INFO, TAG, shortName(name) + " size " + oldW + "x" + oldH
                        + " -> " + wantW + "x" + wantH + "px ("
                        + TARGET_W_DP + "x" + TARGET_H_DP + "dp)");
            }
        } catch (Throwable t) {
            Safety.fail("slider-apply", t);
        }
    }

    /** 沿继承链找方法。 */
    private static Method findMethod(Class<?> c, String name, Class<?>... types) {
        for (Class<?> k = c; k != null && k != Object.class; k = k.getSuperclass()) {
            try {
                Method m = k.getDeclaredMethod(name, types);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {
            }
        }
        return null;
    }

    private static String shortName(String fqcn) {
        return fqcn.substring(fqcn.lastIndexOf('.') + 1);
    }
}

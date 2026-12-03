package com.vivo.batteryhollow;

import android.content.Context;
import android.graphics.drawable.Drawable;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * iOS 风格亮度/音量滑条 hook（阶段③）—— 把原生滑条换成自绘 CcIosSliderView。
 *
 * 注入点（子代理逆向确认）：EditableBridgeContainer.setupContainer()
 *   —— 流式组件（媒体/亮度/音量/IoT）通用，内部 getRealView() 后 addView 进格子壳。
 *   等价磁贴的 addContentView$default。
 *
 * 逻辑（复用磁贴 overlay 模式，保留原生模型+值链路）：
 *   · 原生 realView（VivoQsBrightnessSlider / VivoQsVolumeSlider）设 INVISIBLE（仍挂载收值）
 *   · 叠自绘 CcIosSliderView（纵向胶囊）填满容器
 *   · 自绘滑条拖动 → 反射写原生 mBar.setProgress（触发原生 onChanged → 系统亮度/音量）
 *   · 反向：原生进度变化 → 更新自绘滑条（可选，简化先不做双向，拖动即写）
 *
 * 硬规则：作用在原生控制中心内，隐藏非双渲染，不改色不叠可见层，保留原生值链路。
 * 全程 try/catch + Safety 断路器，失败自动停不影响原生。
 */
public final class CcIosSliderHook {

    private static final String TAG = "CcIosSlider";
    private static final String CLS_BRIDGE_CONTAINER =
            "com.vivo.systemuiplugin.systemui.qs.view.EditableBridgeContainer";
    private static final String CLS_BRIGHTNESS =
            "com.vivo.systemuiplugin.systemui.qs.brightness.VivoQsBrightnessSlider";
    private static final String CLS_VOLUME =
            "com.vivo.systemuiplugin.systemui.qs.volume.VivoQsVolumeSlider";

    /** realView → 自绘滑条 的映射（防重复 + 状态同步）。 */
    private static final java.util.WeakHashMap<View, CcIosSliderView> MIRROR =
            new java.util.WeakHashMap<>();
    /** 已 overlay 过的原生滑条（防重复，不用 setTag）。 */
    private static final java.util.WeakHashMap<View, Boolean> OVERLAID =
            new java.util.WeakHashMap<>();

    public interface LogSink {
        void log(int priority, String tag, String msg);
    }

    private CcIosSliderHook() {}

    static void install(final XposedInterface xposed, final ClassLoader pluginCl,
                        final LogSink sink) {
        if (xposed == null || pluginCl == null) return;
        try {
            Class<?> bridgeCls = Class.forName(CLS_BRIDGE_CONTAINER, false, pluginCl);
            Method setup = bridgeCls.getDeclaredMethod("setupContainer");
            xposed.hook(setup).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object r = chain.proceed();   // 原生先正常挂载
                    try {
                        Object self = chain.getThisObject();
                        if (self instanceof ViewGroup) {
                            View realView = getRealView(self);
                            if (realView != null) {
                                overlaySlider((ViewGroup) self, realView, pluginCl, sink);
                            }
                        }
                    } catch (Throwable t) {
                        Safety.fail("cc-slider-setup", t);
                    }
                    return r;
                }
            });
            sink.log(Log.INFO, TAG, "CcIosSliderHook installed (setupContainer)");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "CcIosSliderHook install skip: " + t);
        }
    }

    /** 反射取桥接容器的真实 View（getRealView()）。 */
    private static View getRealView(Object bridgeContainer) {
        try {
            Method m = bridgeContainer.getClass().getMethod("getRealView");
            Object v = m.invoke(bridgeContainer);
            if (v instanceof View) return (View) v;
        } catch (Throwable ignored) {
        }
        // 兜底：找 realView / mRealView 字段
        for (String fn : new String[]{"realView", "mRealView"}) {
            Object v = readField(bridgeContainer, fn);
            if (v instanceof View) return (View) v;
        }
        return null;
    }

    /** 判断 realView 类型并 overlay 对应自绘滑条。 */
    private static void overlaySlider(final ViewGroup container, final View realView,
                                      final ClassLoader pluginCl, final LogSink sink) {
        if (OVERLAID.containsKey(realView)) return;
        try {
            Class<?> brightnessCls = Class.forName(CLS_BRIGHTNESS, false, pluginCl);
            Class<?> volumeCls = Class.forName(CLS_VOLUME, false, pluginCl);

            final boolean isBrightness = brightnessCls.isInstance(realView);
            final boolean isVolume = volumeCls.isInstance(realView);
            if (!isBrightness && !isVolume) return;   // 不是亮度/音量（如 IoT/媒体），跳过

            Context ctx = realView.getContext();
            final CcIosSliderView slider = new CcIosSliderView(
                    ctx, CcIosSliderView.ORIENTATION_VERTICAL);
            // 图标（亮度/音量）—— 用系统资源，取不到则无图标
            slider.setIcon(loadIcon(ctx, isBrightness
                    ? android.R.drawable.ic_menu_manage
                    : android.R.drawable.ic_lock_silent_mode_off));

            // 初始值 + 拖动写回原生
            float init = readProgress01(realView);
            slider.setValue(init);
            slider.setValueChangeListener(new CcIosSliderView.ValueChangeListener() {
                @Override
                public void onValueChanged(float value) {
                    try {
                        writeProgress01(realView, value);
                    } catch (Throwable t) {
                        Safety.fail("cc-slider-write", t);
                    }
                }
            });

            // 原生滑条隐藏（仍挂载），自绘填满
            realView.setVisibility(View.INVISIBLE);
            OVERLAID.put(realView, Boolean.TRUE);

            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT);
            container.addView(slider, lp);
            MIRROR.put(realView, slider);
            sink.log(Log.INFO, TAG, "slider overlaid: "
                    + (isBrightness ? "brightness" : "volume"));
        } catch (Throwable t) {
            Safety.fail("cc-slider-overlay", t);
        }
    }

    /** 读原生滑条进度 → 0..1（getValue() 或 mBar.getProgress()/getMax()）。 */
    private static float readProgress01(View nativeSlider) {
        try {
            Method gv = nativeSlider.getClass().getMethod("getValue");
            Object v = gv.invoke(nativeSlider);
            if (v instanceof Integer) {
                int max = getMax(nativeSlider);
                return max > 0 ? ((Integer) v) / (float) max : 0f;
            }
        } catch (Throwable ignored) {
        }
        Object bar = getBar(nativeSlider);
        if (bar != null) {
            int prog = intOf(readField(bar, "mProgress"));
            int max = intOf(readField(bar, "mMax"));
            return max > 0 ? prog / (float) max : 0f;
        }
        return 0f;
    }

    /** 写原生滑条进度（mBar.setProgress，触发原生 onChanged → 系统）。 */
    private static void writeProgress01(View nativeSlider, float value01) {
        Object bar = getBar(nativeSlider);
        if (bar == null) return;
        int max = getMax(bar);
        if (max <= 0) max = 100;
        int prog = Math.round(value01 * max);
        try {
            Method sp = bar.getClass().getMethod("setProgress", int.class);
            sp.invoke(bar, prog);
            return;
        } catch (Throwable ignored) {
        }
        // 兜底：直接写 mProgress 字段 + 触发监听（较弱）
        try {
            Field pf = findField(bar.getClass(), "mProgress");
            if (pf != null) {
                pf.setInt(bar, prog);
            }
        } catch (Throwable ignored) {
        }
    }

    private static int getMax(Object bar) {
        try {
            Method gm = bar.getClass().getMethod("getMax");
            Object v = gm.invoke(bar);
            if (v instanceof Integer) return (Integer) v;
        } catch (Throwable ignored) {
        }
        Integer m = intOf(readField(bar, "mMax"));
        return m != null ? m : 0;
    }

    /** 取原生滑条内部真实 SeekBar（mBar）。 */
    private static Object getBar(View nativeSlider) {
        Object bar = readField(nativeSlider, "mBar");
        return bar;
    }

    /** 加载图标（系统资源），失败返回 null。 */
    private static Drawable loadIcon(Context ctx, int resId) {
        try {
            return ctx.getResources().getDrawable(resId, ctx.getTheme());
        } catch (Throwable t) {
            return null;
        }
    }

    private static Integer intOf(Object o) {
        return (o instanceof Integer) ? (Integer) o : null;
    }

    private static Object readField(Object o, String name) {
        if (o == null) return null;
        Class<?> c = o.getClass();
        while (c != null) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(o);
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            } catch (Throwable t) {
                return null;
            }
        }
        return null;
    }

    private static Field findField(Class<?> c, String name) {
        while (c != null) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            } catch (Throwable t) {
                return null;
            }
        }
        return null;
    }
}
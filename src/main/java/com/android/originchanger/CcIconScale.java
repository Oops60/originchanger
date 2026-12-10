package com.android.originchanger;

import android.util.Log;
import android.view.View;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * 把磁贴图标缩到 HyperChanger / iOS 的比例。
 *
 * ── 实测对比（iQOO15，密度 4.0）────────────────────────
 * vivo 原生：
 *   磁贴正圆  224px = 56dp
 *   图标区域  184px = 46dp   → 比例 0.82
 * HC / iOS（分析报告 §5.4）：
 *   磁贴正圆   56dp
 *   图标       28dp（直径 × 0.5）→ 比例 0.50
 *
 * 即 vivo 的图标比 iOS 大了约 64%，这是"看起来不像 iOS"的主要来源。
 * 本类不动形状、不动材质，只把图标容器按比例收窄。
 *
 * ── 为什么 hook VivoQSIconViewImpl ──────────────────────
 * 结构（实测）：VivoSuperQSTileViewImpl
 *                 └ FrameLayout
 *                     ├ VivoEffectSimpleView   ← 玻璃（材质，绝不动）
 *                     └ VivoQSIconViewImpl     ← 图标容器，在 onMeasure 里定尺寸
 *                         └ SlashImageView
 * 玻璃与图标是兄弟层，所以改图标尺寸完全不影响材质渲染。
 */
final class CcIconScale {

    private static final String TAG = "CcIconScale";

    private static final String CLS_ICON_VIEW =
            "com.vivo.systemuiplugin.android.systemui.qs.tileimpl.VivoQSIconViewImpl";

    /** 目标比例 0.50（HC/iOS）；vivo 原生 0.82 */
    private static final float TARGET_RATIO = 0.50f;

    /** 原生比例，用于换算缩放系数 */
    private static final float STOCK_RATIO = 0.82f;

    private static final float SCALE = TARGET_RATIO / STOCK_RATIO;   // ≈ 0.61

    private static final boolean ENABLED = false;

    private static final int LOG_LIMIT = 6;
    private static int logCount;

    private CcIconScale() {}

    static void install(final XposedInterface xposed, final ClassLoader pluginCl,
                        final CcBigCardCorner.LogSink sink) {
        if (!ENABLED || xposed == null || pluginCl == null) return;
        try {
            Class<?> cls = Class.forName(CLS_ICON_VIEW, false, pluginCl);
            final Method onMeasure = cls.getDeclaredMethod(
                    "onMeasure", int.class, int.class);
            onMeasure.setAccessible(true);
            xposed.hook(onMeasure).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object self = chain.getThisObject();
                    // 把父级给的可用尺寸按 SCALE 收窄后再交给原逻辑
                    if (self instanceof View && SCALE != 1f) {
                        int w = shrink((Integer) chain.getArg(0));
                        int h = shrink((Integer) chain.getArg(1));
                        if (logCount++ < LOG_LIMIT) {
                            sink.log(Log.INFO, TAG, "icon measure "
                                    + View.MeasureSpec.getSize((Integer) chain.getArg(0))
                                    + " -> " + View.MeasureSpec.getSize(w) + " px");
                        }
                        return chain.proceed(new Object[]{w, h});
                    }
                    return chain.proceed();
                }
            });
            sink.log(Log.INFO, TAG, "CcIconScale installed ratio "
                    + TARGET_RATIO + " scale=" + SCALE);
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "CcIconScale skip: " + t);
        }
    }

    private static int shrink(int spec) {
        int mode = View.MeasureSpec.getMode(spec);
        int size = View.MeasureSpec.getSize(spec);
        if (size <= 0) return spec;
        return View.MeasureSpec.makeMeasureSpec(Math.round(size * SCALE), mode);
    }
}

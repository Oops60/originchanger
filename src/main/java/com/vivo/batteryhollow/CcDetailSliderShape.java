package com.vivo.batteryhollow;

import android.util.Log;

import io.github.libxposed.api.XposedInterface;

/**
 * 让二级菜单（长按滑条弹出的详情面板）的滑条与一级菜单「同款」，只是更大。
 *
 * ══════════════════════════════════════════════════════════════
 * 真机实测数据（2026-12-05）
 * ══════════════════════════════════════════════════════════════
 *
 *   一级 VivoQsBrightnessSeekBar / VivoQsVolumeSeekBar
 *        249x560 px = 62.3 x 140.0 dp   圆角 124px = 31.0 dp
 *        -> 圆角/宽 = 0.498 ≈ 0.5，即**完整胶囊**
 *
 *   二级 VivoQsBrightnessDetailSeekBar（修改前）
 *        440x1200 px = 110 x 300 dp     圆角 188px = 47.0 dp
 *        -> 圆角/宽 = 0.427，**不是完整胶囊**，所以观感与一级不一致
 *
 * 两者圆角来自不同分支：
 *   一级 VivoQsSeekBar.loadRealRadius()
 *        -> VivoColorAndCornerPicker.getTileClipRadiusValue()
 *        -> QsUtils.getFixedDimensionPixelSize(vivo_qs_radius_m_*, 6/18/25/31dp)
 *   二级 VivoQsBrightnessDetailSeekBar.loadRealRadius()   [mVertical == true]
 *        -> VivoColorAndCornerPicker.getFilletLevel()
 *        -> mDetailRadiusValue[vivo_qs_radius_l_*, 8/24/34/47dp]
 *        -> QsUtils.getFixedDimension(...)
 *
 * 注意：布局写的是 app:vertical="false"，但运行时 mVertical=true（实测），
 * 所以二级滑条走 l 表而不是 super 的同款逻辑。
 *
 * ══════════════════════════════════════════════════════════════
 * 方案
 * ══════════════════════════════════════════════════════════════
 * hook VivoQsBrightnessDetailSeekBar.loadRealRadius()，返回「宽度的一半」。
 * 这样二级滑条就是标准胶囊，与一级造型完全一致，只是整体尺寸更大。
 *
 * 只影响详情面板滑条，不碰一级菜单。
 *
 * 修复后实测：圆角 220px = 55.0dp = 440/2，二级滑条成为标准胶囊。
 */
final class CcDetailSliderShape {

    private static final String TAG = "CcDetailShape";

    private static final String CLS_DETAIL_SB =
            "com.vivo.systemuiplugin.systemui.qs.ui.VivoQsBrightnessDetailSeekBar";

    private static final boolean ENABLED = true;

    /** 二级滑条宽度：保持一级宽高比 62.3/140，高度 300dp -> 133.5dp */
    private static final boolean ENABLE_WIDTH = true;
    private static final float DETAIL_W_DP = 133.5f;

    private static final int LOG_LIMIT = 8;
    private static int logCount;
    private static int wLog;

    private CcDetailSliderShape() {}

    static void install(final XposedInterface xposed, final ClassLoader pluginCl,
                        final CcBigCardCorner.LogSink sink) {
        if (!ENABLED || xposed == null || pluginCl == null) return;
        try {
            Class<?> cls = Class.forName(CLS_DETAIL_SB, false, pluginCl);
            java.lang.reflect.Method m = null;
            for (java.lang.reflect.Method cand : cls.getDeclaredMethods()) {
                if ("loadRealRadius".equals(cand.getName()) && cand.getParameterCount() == 0) {
                    m = cand;
                    break;
                }
            }
            if (m == null) {
                sink.log(Log.WARN, TAG, "loadRealRadius not found");
                return;
            }
            m.setAccessible(true);
            xposed.hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object r = chain.proceed();
                    try {
                        Object self = chain.getThisObject();
                        if (!(self instanceof android.view.View)) return r;
                        android.view.View v = (android.view.View) self;
                        int w = v.getWidth();
                        if (w <= 0) return r;
                        int capsule = w / 2;
                        int orig = (r instanceof Integer) ? (Integer) r : -1;
                        if (orig != capsule) {
                            if (logCount++ < LOG_LIMIT) {
                                sink.log(Log.INFO, TAG, "detail radius "
                                        + orig + " -> " + capsule
                                        + " (capsule, w=" + w + ")");
                            }
                            return capsule;
                        }
                    } catch (Throwable t) {
                        Safety.fail("detail-shape", t);
                    }
                    return r;
                }
            });
            sink.log(Log.INFO, TAG, "installed on VivoQsBrightnessDetailSeekBar.loadRealRadius");
            hookWidth(xposed, cls, sink);
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "skip: " + t);
        }
    }

    /**
     * 二级滑条宽度：保持一级菜单的宽高比。
     *
     *   一级 62.3 / 140 = 0.445
     *   二级原生 110 / 300 = 0.367   ← 偏窄
     *   目标 300 * 0.445 = 133.5dp
     *
     * 宽度来自布局里的 @dimen（不经 QsUtils），所以在 onAttachedToWindow
     * 里直接改 LayoutParams。圆角由本类已安装的 loadRealRadius hook 设为
     * 宽度一半，两者配合就是与一级同款、只是更大的胶囊。
     */
    private static void hookWidth(final XposedInterface xposed, Class<?> cls,
                                  final CcBigCardCorner.LogSink sink) {
        try {
            java.lang.reflect.Method m = null;
            // onAttachedToWindow 定义在父类链上，必须沿继承链找
            for (Class<?> c = cls; c != null && m == null; c = c.getSuperclass()) {
                for (java.lang.reflect.Method cand : c.getDeclaredMethods()) {
                    if ("onAttachedToWindow".equals(cand.getName())
                            && cand.getParameterCount() == 0) {
                        m = cand;
                        break;
                    }
                }
            }
            if (m == null) {
                sink.log(Log.WARN, TAG, "onAttachedToWindow not found");
                return;
            }
            m.setAccessible(true);
            xposed.hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object r = chain.proceed();
                    try {
                        Object self = chain.getThisObject();
                        if (!(self instanceof android.view.View)) return r;
                        final android.view.View v = (android.view.View) self;
                        // 布局阶段还没量好，post 一次再改
                        v.post(new Runnable() {
                            @Override
                            public void run() {
                                applyWidth(v, sink);
                            }
                        });
                    } catch (Throwable t) {
                        Safety.fail("detail-width", t);
                    }
                    return r;
                }
            });
            sink.log(Log.INFO, TAG, "width hook installed, target="
                    + DETAIL_W_DP + "dp");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "width hook skip: " + t);
        }
    }

    private static void applyWidth(final android.view.View v,
                                   final CcBigCardCorner.LogSink sink) {
        try {
            if (!ENABLE_WIDTH) return;
            android.view.ViewGroup.LayoutParams lp = v.getLayoutParams();
            if (lp == null) return;
            float d = v.getResources().getDisplayMetrics().density;
            int want = Math.round(DETAIL_W_DP * d);
            if (lp.width == want) return;
            int old = lp.width;
            lp.width = want;
            v.setLayoutParams(lp);
            if (wLog++ < LOG_LIMIT) {
                sink.log(Log.INFO, TAG, "detail width " + old + "px -> " + want
                        + "px (" + DETAIL_W_DP + "dp)");
            }
        } catch (Throwable t) {
            Safety.fail("detail-width-apply", t);
        }
    }
}

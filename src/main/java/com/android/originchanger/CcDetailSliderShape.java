package com.android.originchanger;

import android.util.Log;

import io.github.libxposed.api.XposedInterface;

/**
 * 让二级菜单（长按滑条弹出的详情面板）的滑条与一级菜单「同款」，只是更大。
 *
 * ══════════════════════════════════════════════════════════════
 * 涉及的两个二级面板
 * ══════════════════════════════════════════════════════════════
 *   亮度面板  com.vivo.systemuiplugin.systemui.qs.ui.VivoQsBrightnessDetailSeekBar
 *   音量面板  com.vivo.systemuiplugin.systemui.qs.volume.seekbar.VivoQsVolumeDetailSeekBar
 *
 * 两者都 extends VivoQsSeekBar，并且都重写了 loadRealRadius()。
 *
 * ══════════════════════════════════════════════════════════════
 * 真机实测（2026-12-05）
 * ══════════════════════════════════════════════════════════════
 *   一级  VivoQsBrightnessSeekBar / VivoQsVolumeSeekBar
 *         249x560 px = 62.3 x 140.0 dp  圆角 124px = 31.0dp
 *         -> 圆角/宽 = 0.498 ≈ 0.5，即完整胶囊
 *
 *   二级  VivoQsBrightnessDetailSeekBar
 *         440x1200 px = 110 x 300 dp    圆角 188px = 47.0dp
 *         -> 圆角/宽 = 0.427，不是完整胶囊
 *
 * ══════════════════════════════════════════════════════════════
 * 两处修改
 * ══════════════════════════════════════════════════════════════
 * 1. 圆角：hook 两个类的 loadRealRadius()，返回「宽度/2」，
 *    使二级滑条成为标准胶囊，与一级造型一致。
 *
 * 2. 尺寸：hook 父类 VivoQsSeekBar.onAttachedToWindow()，在回调里
 *    **精确判断 self.getClass() 是否为上述两个类之一**，只对它们设置
 *    LayoutParams。
 *
 * ★ 安全约束（已踩过的坑）：
 *   onAttachedToWindow 定义在父类 VivoQsSeekBar 上，
 *   VivoQsBrightnessSeekBar / VivoQsVolumeSeekBar（一级菜单两个滑条）
 *   同样继承它。若不做精确类名判断，会把一级菜单滑条一起改坏。
 *   之前就因此把一级菜单撑爆，所以这里必须用 equals 精确匹配。
 *
 * ★ 比例：一级 62.3 x 140 dp，宽高比 0.445。
 *   二级取 93.4 x 210 dp（约一级的 1.5 倍），比例同为 0.445，
 *   圆角 = 宽/2，即与一级完全同款、只是整体放大 1.5 倍。
 */
final class CcDetailSliderShape {

    private static final String TAG = "CcDetailShape";

    /** 亮度二级面板滑条 */
    private static final String CLS_BRIGHT_DETAIL =
            "com.vivo.systemuiplugin.systemui.qs.ui.VivoQsBrightnessDetailSeekBar";

    /** 音量二级面板滑条 */
    private static final String CLS_VOLUME_DETAIL =
            "com.vivo.systemuiplugin.systemui.qs.volume.seekbar.VivoQsVolumeDetailSeekBar";

    /** 父类：onAttachedToWindow 在此定义 */
    private static final String CLS_BASE_SB =
            "com.vivo.systemuiplugin.systemui.qs.ui.VivoQsSeekBar";

    // ⚠ 2026-12-07 关闭：用户反馈「亮度条上下滑动时右偏」。
    //   本类会改二级滑条尺寸/圆角，很可能是偏移来源。先关掉验证。
    private static final boolean ENABLED = false;

    /** 是否改尺寸（圆角始终跟随宽度/2） */
    private static final boolean ENABLE_SIZE = true;
    /**
目标尺寸：高度保持原版 300dp，宽度按一级比例 0.445 -> 133.5dp
     */
    private static final float DETAIL_W_DP = 120.0f;
    private static final float DETAIL_H_DP = 300.0f;   // 原版高度，不变

    private static final int LOG_LIMIT = 6;
    private static int radiusLog;
    private static int sizeLog;

    private CcDetailSliderShape() {}

    static void install(final XposedInterface xposed, final ClassLoader pluginCl,
                        final CcBigCardCorner.LogSink sink) {
        if (!ENABLED || xposed == null || pluginCl == null) return;
        hookRadius(xposed, pluginCl, CLS_BRIGHT_DETAIL, sink);
        hookRadius(xposed, pluginCl, CLS_VOLUME_DETAIL, sink);
        hookSize(xposed, pluginCl, sink);
    }

    /** 圆角 = 宽度/2，让滑条成为完整胶囊 */
    private static void hookRadius(final XposedInterface xposed, final ClassLoader cl,
                                   final String className,
                                   final CcBigCardCorner.LogSink sink) {
        try {
            Class<?> cls = Class.forName(className, false, cl);
            java.lang.reflect.Method m = null;
            for (java.lang.reflect.Method cand : cls.getDeclaredMethods()) {
                if ("loadRealRadius".equals(cand.getName()) && cand.getParameterCount() == 0) {
                    m = cand;
                    break;
                }
            }
            if (m == null) {
                sink.log(Log.WARN, TAG, "loadRealRadius not found in " + className);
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
                            if (radiusLog++ < LOG_LIMIT) {
                                sink.log(Log.INFO, TAG, v.getClass().getSimpleName()
                                        + " radius " + orig + " -> " + capsule
                                        + " (capsule, w=" + w + ")");
                            }
                            return capsule;
                        }
                    } catch (Throwable t) {
                        Safety.fail("detail-radius", t);
                    }
                    return r;
                }
            });
            sink.log(Log.INFO, TAG, "radius hook on " + className);
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "radius hook skip " + className + ": " + t);
        }
    }

    /** 尺寸：只精确匹配两个二级类，绝不碰一级 */
    private static void hookSize(final XposedInterface xposed, final ClassLoader cl,
                                 final CcBigCardCorner.LogSink sink) {
        if (!ENABLE_SIZE) return;
        try {
            Class<?> cls = Class.forName(CLS_BASE_SB, false, cl);
            java.lang.reflect.Method m = null;
            for (java.lang.reflect.Method cand : cls.getDeclaredMethods()) {
                if ("onAttachedToWindow".equals(cand.getName())
                        && cand.getParameterCount() == 0) {
                    m = cand;
                    break;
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
                        // ★ 精确类名判断：一级 VivoQsBrightnessSeekBar /
                        //   VivoQsVolumeSeekBar 也会命中这个父类方法，必须放行
                        String cn = v.getClass().getName();
                        if (!CLS_BRIGHT_DETAIL.equals(cn) && !CLS_VOLUME_DETAIL.equals(cn)) {
                            return r;
                        }
                        // ★ 必须同步改 LayoutParams，不能 post 到下一帧。
                        //   onAttachedToWindow 时还没 measure/layout，此时改尺寸
                        //   会直接参与这一次布局，用户看到的就是最终尺寸。
                        //   以前用 v.post() 推迟一帧 → 滑条先按系统原尺寸画一帧
                        //   （约 110x300dp 的偏方形状），下一帧才被改成 120x300dp
                        //   的完整胶囊，视觉上就是「下拉时滑条放大弹跳」。
                        applySize(v, sink);
                    } catch (Throwable t) {
                        Safety.fail("detail-size", t);
                    }
                    return r;
                }
            });
            sink.log(Log.INFO, TAG, "size hook installed, target="
                    + DETAIL_W_DP + "x" + DETAIL_H_DP + "dp");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "size hook skip: " + t);
        }
    }

    private static void applySize(final android.view.View v,
                                  final CcBigCardCorner.LogSink sink) {
        try {
            android.view.ViewGroup.LayoutParams lp = v.getLayoutParams();
            if (lp == null) return;
            float d = v.getResources().getDisplayMetrics().density;
            int wantW = Math.round(DETAIL_W_DP * d);
            int wantH = Math.round(DETAIL_H_DP * d);

            if (lp.width != wantW || lp.height != wantH) {
                int oldW = lp.width;
                int oldH = lp.height;
                lp.width = wantW;
                lp.height = wantH;
                v.setLayoutParams(lp);
                if (sizeLog++ < LOG_LIMIT) {
                    sink.log(Log.INFO, TAG, v.getClass().getSimpleName()
                            + " size " + oldW + "x" + oldH + " -> " + wantW + "x" + wantH
                            + " (" + DETAIL_W_DP + "x" + DETAIL_H_DP + "dp)");
                }
            }

            // 半径要等这一帧布局完成、mRealRadius 被系统写过之后再覆盖，
            // 否则我们的值会被系统赋值覆盖掉（attach 阶段字段通常还是 0）。
            // 这一步纯粹是圆角微调，晚一帧不会造成尺寸跳变。
            final int widthPx = wantW;
            v.post(new Runnable() {
                @Override
                public void run() {
                    forceRadius(v, widthPx, sink);
                }
            });
        } catch (Throwable t) {
            Safety.fail("detail-size-apply", t);
        }
    }

    /**
     * 直接写 mRealRadius = 宽度/2。
     *
     * 为什么不能只靠 loadRealRadius hook：
     *   VivoQsSeekBar 的圆角赋值点（smali L4012-4045）是
     *       mRealRadius = loadRealRadius();
     *       if (isExpandFilletRadius) mRealRadius *= 2.0f;
     *   亮度面板与音量面板的 isExpandFilletRadius 不同，
     *   导致同样返回 width/2 时最终圆角仍然不一致（亮度是完整胶囊，
     *   音量偏方）。
     *
     * mRealRadius 才是真正控制渲染的字段（getRadius() 直接返回它），
     * 在尺寸确定后直接覆盖，两个面板就得到完全一致的结果。
     */
    private static void forceRadius(final android.view.View v, final int widthPx,
                                    final CcBigCardCorner.LogSink sink) {
        try {
            int capsule = widthPx / 2;
            java.lang.reflect.Field f = null;
            for (Class<?> c = v.getClass(); c != null; c = c.getSuperclass()) {
                try {
                    f = c.getDeclaredField("mRealRadius");
                    break;
                } catch (NoSuchFieldException ignored) {
                }
            }
            if (f == null) return;
            f.setAccessible(true);
            Object cur = f.get(v);
            int old = (cur instanceof Integer) ? (Integer) cur : -1;
            if (old == capsule) return;
            f.setInt(v, capsule);
            if (radiusLog++ < LOG_LIMIT) {
                sink.log(Log.INFO, TAG, v.getClass().getSimpleName()
                        + " mRealRadius " + old + " -> " + capsule);
            }
            v.invalidate();
        } catch (Throwable t) {
            Safety.fail("detail-force-radius", t);
        }
    }
}

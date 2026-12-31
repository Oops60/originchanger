package com.android.originchanger;

import android.view.View;
import android.view.ViewGroup;

import io.github.libxposed.api.XposedInterface;

/**
 * 2026-12-12 用户要求：控制中心亮度/音量滑条底边，与「睡眠」胶囊底边齐平。
 *
 * ==================================================================
 * 为什么用 scaleY 而不是改 LayoutParams.height
 * ==================================================================
 *  改高度试过两轮，全部失败：
 *    - uiautomator 始终显示 SeekBar 仍是 [760,1148][984,1708]，
 *      vivo 的布局管理器每次布局都会把高度重置回去；
 *    - 视觉上看到的"变长"其实是外层容器被撑开后露出的背景，
 *      滑条本体没动，所以永远"还差一点"。
 *
 *  scaleY 是纯绘制变换，不参与 measure/layout，系统无从重置。
 *
 * ==================================================================
 * 像素标定（1440x3168，density 4 -> 4px/dp）
 * ==================================================================
 *  在系统原生截图（模块关闭状态）上直接读像素列，亮度骤降处 = 胶囊底边：
 *
 *    x=870（亮度中心） y=1690 为 237（胶囊白底）-> y=1691 起 111（背景）
 *    x=400（睡眠中心） y=1706 为 105（胶囊边缘）-> y=1707 起 110（背景）
 *
 *   -> 真实差距 = 1706 - 1690 = 16px = 4dp
 *
 *  与 uiautomator 的 View 边界差一致（睡眠 1724 vs 滑条 1708，同为 16px），
 *  两条独立证据互相印证，所以 16px 是可信的。
 *
 *  SeekBar 高 560（1148..1708），补 16px 后 576 -> scaleY = 576/560 = 1.0286。
 *  只拉伸 2.86%，胶囊圆角几乎无可见形变。
 *
 * ==================================================================
 * 锚点
 * ==================================================================
 *  pivotY = 0（顶边固定）-> 只向下延展，顶部太阳/音量图标位置不受影响。
 *  pivotX = 宽/2 -> 左右对称。
 *
 *  父容器只有 560 高，拉伸后会溢出 16px，因此逐级关闭 clipChildren。
 *  格子 GridItemContainer [720,1108][1024,1764] 有余量，16px 落在格子里，
 *  不会压到下方「连接中心」。
 */
final class CcSliderBottomAlign {

    private static final String TAG = "CcSliderBottomAlign";

    private static final String[] CLASSES = {
            "com.vivo.systemuiplugin.systemui.qs.brightness.VivoQsBrightnessSlider",
            "com.vivo.systemuiplugin.systemui.qs.brightness.VivoMergeQsBrightnessSlider",
            "com.vivo.systemuiplugin.systemui.qs.volume.VivoQsVolumeSlider",
    };

    /**
     * 2026-12-27 停用向下补偿：当年滑条高 528 时补 16px 才与睡眠齐平；
     * 现在滑条本体已是 553px（1088..1641，与参考图 1640 一致），
     * 再补 16px 会让可见白底画到 1655，比睡眠底边(1640)多出一截。
     * 改为 0 并显式恢复 scaleY=1。
     */
    private static final float DELTA_DP = 0f;

    private static final int TAG_APPLIED =
            "originchanger.slider.scaley".hashCode();

    private CcSliderBottomAlign() {}

    static void install(XposedInterface xposed, ClassLoader cl,
                        final CcBigCardCorner.LogSink sink) {
        if (xposed == null || cl == null) return;
        for (final String name : CLASSES) {
            try {
                Class<?> cls = Class.forName(name, false, cl);
                for (final java.lang.reflect.Constructor<?> ctor : cls.getDeclaredConstructors()) {
                    try {
                        xposed.hook(ctor).intercept(new XposedInterface.Hooker() {
                            @Override
                            public Object intercept(XposedInterface.Chain chain) throws Throwable {
                                Object r = chain.proceed();
                                try {
                                    Object self = chain.getThisObject();
                                    if (self instanceof View) {
                                        attach((View) self, name, sink);
                                    }
                                } catch (Throwable t) {
                                    Safety.fail("slider-align-ctor", t);
                                }
                                return r;
                            }
                        });
                    } catch (Throwable ignored) {
                    }
                }
                sink.log(android.util.Log.INFO, TAG, "hooked " + name);
            } catch (Throwable t) {
                sink.log(android.util.Log.WARN, TAG, "skip " + name + ": " + t);
            }
        }
    }

    private static void attach(final View v, final String name,
                               final CcBigCardCorner.LogSink sink) {
        v.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            private boolean posted;

            @Override
            public void onLayoutChange(View view, int l, int t, int r, int b,
                                       int ol, int ot, int or, int ob) {
                if (posted) return;
                if (view.getWidth() == 0 || view.getHeight() == 0) return;
                posted = true;
                view.post(new Runnable() {
                    @Override
                    public void run() {
                        posted = false;
                        apply(v, name, sink);
                    }
                });
            }
        });
    }

    /**
     * 以顶边为锚点做约 2.86% 的垂直拉伸，把底边补到与睡眠胶囊齐平。
     *
     * 幂等：tag 记住已应用的 scale，重复布局不累加。
     */
    private static void apply(View v, String name, CcBigCardCorner.LogSink sink) {
        try {
            int h = v.getHeight();
            if (h <= 0) return;

            float density = v.getResources().getDisplayMetrics().density;
            if (density <= 0) density = 4f;
            int delta = Math.round(DELTA_DP * density);
            if (delta <= 0) {
                v.setScaleY(1f);
                v.setTag(TAG_APPLIED, 1f);
                return;
            }

            final float scale = (h + delta) / (float) h;

            Object applied = v.getTag(TAG_APPLIED);
            if (applied instanceof Float && Math.abs((Float) applied - scale) < 0.0005f) {
                return;   // 已拉伸，且系统没有重置
            }

            v.setPivotX(v.getWidth() / 2f);
            v.setPivotY(0f);            // 顶边为锚 -> 只向下长
            v.setScaleY(scale);
            v.setTag(TAG_APPLIED, scale);

            // 拉伸后会溢出直接父容器（560 高），逐级放开裁剪。
            // 只改 clip 标志，不动任何尺寸，不影响兄弟节点布局。
            android.view.ViewParent p = v.getParent();
            int depth = 0;
            while (p instanceof ViewGroup && depth < 4) {
                ViewGroup g = (ViewGroup) p;
                if (g.getClipChildren()) g.setClipChildren(false);
                if (g.getClipToPadding()) g.setClipToPadding(false);
                p = g.getParent();
                depth++;
            }

            sink.log(android.util.Log.INFO, TAG,
                    name + " scaleY=" + scale + " (h=" + h + " delta=" + delta
                            + "px clipOff=" + depth + ")");
        } catch (Throwable t) {
            Safety.fail("slider-align-apply", t);
        }
    }
}

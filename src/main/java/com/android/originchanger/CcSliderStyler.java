package com.android.originchanger;

import android.content.Context;
import android.content.res.Configuration;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * HyperChanger「经典控制中心」亮度/音量滑条胶囊样式移植。
 *
 * 目标（HyperChanger ClassicControlCenterSettings 默认值）：
 *   · 亮度条：厚 42dp、填充 #0D84FF、轨道 亮#16000000/暗#33FFFFFF
 *   · 音量条：厚 38dp、同填充/轨道配色
 *   · 两者原生已是胶囊形（updateRadius 取 min(w,h)/2），这里只调厚度与配色
 *
 * vivo 侧载体（反编译实证）：
 *   胶囊条  com.vivo.systemuiplugin.systemui.qs.ui.VivoQsSeekBar（横向）
 *             · 渲染树：轨道（未填充）= seekbar 自身背景 mBackgroundColor
 *                       填充（进度）= 子视图 mProgressView : VivoEffectSimpleView
 *             · updateColor(int fill, int track) → mProgressColor/mBackgroundColor → updateBg()
 *               = 双色唯一入口（p1 填充、p2 轨道）
 *   亮度条  ...qs.brightness.VivoMergeQsBrightnessSlider（CC 实际 inflate）
 *             └─ mBar : VivoQsBrightnessSeekBar；默认高 32dp（vivo_qs_footer_impl.xml）
 *   音量条  ...qs.volume.VivoQsVolumeSlider
 *             └─ mBar : VivoQsVolumeSeekBar；默认高 32dp
 *
 * 关键设计——对抗系统覆盖（反编译实证）：
 *   onSystemColorChanged / 主题回调 / updateColor$2 会重跑 updateColor(系统默认色)，
 *   若只在 inflate 后设一次色会被冲掉。故直接 hook VivoQsSeekBar.updateColor(II)V，
 *   在系统每次调用时把 p1/p2 强制替换为 HyperChanger 色 → 天然持久、幂等。
 *
 * 安全（吸取 setTag IAE 教训）：
 *   · 不用 View.setTag；不缓存易失效状态
 *   · 每步独立 try/catch + Safety.fail；字段/方法缺失静默跳过
 *   · updateColor 重入安全：mirror/submirror 再调 updateColor 时仍命中同 hook，
 *     强制值幂等，不会无限递归
 */
final class CcSliderStyler {

    private static final String TAG = "CcSlider";

    private static final String CLS_SEEK =
            "com.vivo.systemuiplugin.systemui.qs.ui.VivoQsSeekBar";
    private static final String CLS_BRIGHT =
            "com.vivo.systemuiplugin.systemui.qs.brightness.VivoMergeQsBrightnessSlider";
    private static final String CLS_VOLUME =
            "com.vivo.systemuiplugin.systemui.qs.volume.VivoQsVolumeSlider";

    // ---- HyperChanger 默认值 ----
    private static final int BRIGHT_HEIGHT_DP = 42;
    private static final int VOLUME_HEIGHT_DP = 38;
    private static final int FILL        = 0xFF0D84FF;   // HyperChanger 默认填充蓝
    private static final int TRACK_LIGHT = 0x16000000;
    private static final int TRACK_DARK  = 0x33FFFFFF;

    /**
     * View tag key：记录滑条容器已经应用过的胶囊高度。
     *
     * 用 tag 而不是静态 Map，是因为 tag 挂在 View 自己身上：
     * 容器被回收/重建时随之消失，不会像静态 Map 那样留下失效引用。
     */
    private static final int TAG_HEIGHT_APPLIED =
            "originchanger.slider.height".hashCode();

    interface LogSink {
        void log(int priority, String tag, String msg);
    }

    private CcSliderStyler() {}

    static void install(final XposedInterface xposed, final ClassLoader cl,
                        final LogSink sink) {
        // 已停用：强制改滑条颜色（蓝填充）违背"不动颜色"要求，且属多余叠层。
        // 音量/亮度条回到系统原生配色，本类不再挂钩子。
        sink.log(Log.INFO, TAG, "CcSliderStyler DISABLED (颜色回归系统，去叠层)");
        return;
    }

    @SuppressWarnings("unused")
    private static void install_disabled(final XposedInterface xposed, final ClassLoader cl,
                        final LogSink sink) {
        if (xposed == null || cl == null) return;

        // 1) 强制胶囊双色：系统每次 updateColor(fill, track) 都被改写成 HyperChanger 色
        hookColorOverride(xposed, cl, sink);

        // 2) 改滑条厚度：inflate 完成后设 LayoutParams.height
        hookHeight(xposed, cl, CLS_BRIGHT, BRIGHT_HEIGHT_DP, sink, "bright");
        hookHeight(xposed, cl, CLS_VOLUME, VOLUME_HEIGHT_DP, sink, "volume");

        sink.log(Log.INFO, TAG, "CcSliderStyler installed");
        mark("installed");
    }

    /**
     * hook VivoQsSeekBar.updateColor(int fill, int track)：
     * 无论系统传什么色（默认/主题/深浅切换），都强制写成 HyperChanger 填充+轨道。
     * 这是让自定义色"持久不被覆盖"的关键。
     */
    private static void hookColorOverride(final XposedInterface xposed, final ClassLoader cl,
                                          final LogSink sink) {
        try {
            final Class<?> seek = Class.forName(CLS_SEEK, false, cl);
            final Method m = seek.getDeclaredMethod("updateColor", int.class, int.class);
            xposed.hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    // 不 proceed 原色；直接以 HyperChanger 色走原逻辑，保证幂等持久
                    try {
                        Object self = chain.getThisObject();
                        Context ctx = (self instanceof View) ? ((View) self).getContext() : null;
                        int track = (ctx != null && isDarkMode(ctx)) ? TRACK_DARK : TRACK_LIGHT;
                        Object r = chain.proceed(new Object[]{FILL, track});
                        // 顺带补厚度：updateColor 在 inflate + 每次 themes/系统回调都触发，
                        // 比 onFinishInflate（仅首次 inflate，亮度条会早于 hook 安装而漏）可靠。
                        //
                        // ⚠ 这里只应在「尺寸还没定下来」时动手。下拉展开动画期间
                        //   updateColor 会连续触发，如果每次都去碰 LayoutParams，
                        //   就会呈现「滑条放大弹跳」。applyCapsuleThickness 内部用
                        //   View tag 做了严格幂等，命中过一次之后直接 return，
                        //   不会在动画路径上产生任何布局请求。
                        if (self instanceof View) applyCapsuleThickness((View) self);
                        return r;
                    } catch (Throwable t) {
                        Safety.fail("cc-slider-color", t);
                        return chain.proceed();
                    }
                }
            });
            sink.log(Log.INFO, TAG, "hooked VivoQsSeekBar.updateColor (color override)");
            mark("hook-color");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "updateColor hook skip: " + t);
            mark("hookfail-color");
        }
    }

    /** hook 滑条 onFinishInflate：inflate 完成后把厚度改为胶囊高度 */
    private static void hookHeight(final XposedInterface xposed, final ClassLoader cl,
                                   final String clsName, final int heightDp,
                                   final LogSink sink, final String kind) {
        try {
            final Class<?> cls = Class.forName(clsName, false, cl);
            // 用 getMethod 而非 getDeclaredMethod：亮度条实际 inflate 的
            // VivoMergeQsBrightnessSlider 不 override onFinishInflate（继承自基类
            // VivoQsBrightnessSlider），getDeclaredMethod 会 NoSuchMethodException 漏设高度。
            final Method m = cls.getMethod("onFinishInflate");
            xposed.hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object r = chain.proceed();
                    try {
                        Object self = chain.getThisObject();
                        if (self instanceof View) setCapsuleHeight((View) self, heightDp, kind);
                    } catch (Throwable t) {
                        Safety.fail("cc-slider-h-" + kind, t);
                        mark("fail-h-" + kind + ":" + t.getClass().getSimpleName());
                    }
                    return r;
                }
            });
            sink.log(Log.INFO, TAG, "hooked " + kind + " onFinishInflate (height)");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, kind + " height hook skip: " + t);
            mark("hookfail-h-" + kind);
        }
    }

    /**
     * 把滑条厚度改为胶囊高度（严格幂等）。
     *
     * 与 [applyCapsuleThickness] 使用同一个 tag key 记录，避免两条路径
     * 各自认一套状态、互相把高度改来改去（那是下拉弹跳的另一个来源）。
     */
    private static void setCapsuleHeight(View slider, int heightDp, String kind) {
        try {
            Context ctx = slider.getContext();
            if (ctx == null) return;
            int h = dp(ctx, heightDp);
            Object done = slider.getTag(TAG_HEIGHT_APPLIED);
            if (done instanceof Integer && (Integer) done == h) return;

            ViewGroup.LayoutParams lp = slider.getLayoutParams();
            if (lp == null) return;
            if (lp.height != h) {
                lp.height = h;
                slider.setLayoutParams(lp);
                mark("height-" + kind);
            }
            slider.setTag(TAG_HEIGHT_APPLIED, h);
        } catch (Throwable t) {
            Safety.fail("cc-slider-height-" + kind, t);
            mark("fail-height-" + kind + ":" + t.getClass().getSimpleName());
        }
    }

    /**
     * 从 seekbar 上溯到滑条容器，按容器类名设对应厚度。
     * updateColor 每次主题/系统回调都触发，比 onFinishInflate 可靠（后者仅首次 inflate，
     * 亮度条 inflate 早于 hook 安装会漏）。幂等：高度已对就不动。
     */
    /**
     * 从 seekbar 上溯到滑条容器，按容器类名设对应厚度。
     *
     * updateColor 在 inflate 后、以及每次主题/系统色回调时都会重跑，
     * 所以这里**必须严格幂等且发布后不再改动**，否则下拉控制中心的
     * 展开动画期间会被反复调用 → 每帧都 setLayoutParams → 高度被来回撑开收缩，
     * 用户看到的就是「滑条放大弹跳」。
     *
     * 三重保护：
     *   1. tag 记忆：容器上记下已应用的高度，相同就直接返回
     *   2. 值比较：LayoutParams 高度已经对了也直接返回
     *   3. 只改高度：width 一律不碰（宽度归网格管，改了会破坏布局）
     */
    private static void applyCapsuleThickness(View seekbar) {
        try {
            Context ctx = seekbar.getContext();
            if (ctx == null) return;
            ViewGroup p = seekbar.getParent() instanceof ViewGroup
                    ? (ViewGroup) seekbar.getParent() : null;
            if (p == null) return;
            String cn = p.getClass().getName();
            int hdp;
            String kind;
            if (cn.contains("BrightnessSlider")) {
                hdp = BRIGHT_HEIGHT_DP; kind = "bright";
            } else if (cn.contains("VolumeSlider")) {
                hdp = VOLUME_HEIGHT_DP; kind = "volume";
            } else {
                return;
            }
            int h = dp(ctx, hdp);

            ViewGroup.LayoutParams lp = p.getLayoutParams();
            if (lp == null) return;

            // 保护 1：高度已经正确 → 记一下 tag 直接走。
            // 下拉动画期间 updateColor 会反复触发，这里是绝大多数情况的出口，
            // 不产生任何 setLayoutParams，也就不会有多余的布局请求。
            if (lp.height == h) {
                if (!(p.getTag(TAG_HEIGHT_APPLIED) instanceof Integer)) {
                    p.setTag(TAG_HEIGHT_APPLIED, h);
                }
                return;
            }

            // 保护 2：我们改过、但高度又被系统改回去了（容器重建 LayoutParams 时会发生）。
            // 这种情况下**必须**再改一次，否则滑条会一直停留在原生厚度。
            // 只在值真的不对时才动，动画每帧高度是对的就走上面的分支。
            lp.height = h;   // 只改高度，width 归网格管
            p.setLayoutParams(lp);
            p.setTag(TAG_HEIGHT_APPLIED, h);
            mark("height2-" + kind);
        } catch (Throwable t) {
            Safety.fail("cc-slider-thick", t);
        }
    }

    // ------------------------------------------------ 反射小工具

    private static boolean isDarkMode(Context ctx) {
        try {
            Configuration c = ctx.getResources().getConfiguration();
            return (c.uiMode & Configuration.UI_MODE_NIGHT_MASK)
                    == Configuration.UI_MODE_NIGHT_YES;
        } catch (Throwable t) {
            return false;
        }
    }

    private static int dp(Context ctx, int v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }

    // ------------------------------------------------ 验证标记（同 CcClassicStyler）

    private static final String[] MARK_DIRS = {
            "/data/user_de/0/com.android.systemui",
            "/data/data/com.android.systemui",
            "/data/user/0/com.android.systemui",
    };

    private static void mark(String what) {
        try {
            String name = "batteryhollow.ccslider." + safe(what) + ".mark";
            String body = "yes:" + what + ":" + android.os.Process.myPid()
                    + ":" + java.lang.System.currentTimeMillis();
            for (String dir : MARK_DIRS) {
                java.io.File d = new java.io.File(dir);
                if (!d.exists()) continue;
                java.io.FileOutputStream out = new java.io.FileOutputStream(
                        new java.io.File(d, name), false);
                try {
                    out.write(body.getBytes("US-ASCII"));
                } finally {
                    out.close();
                }
                break;
            }
        } catch (Throwable ignored) {
        }
    }

    private static String safe(String s) {
        if (s == null) return "x";
        StringBuilder sb = new StringBuilder();
        for (char c : s.toCharArray()) {
            sb.append((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '-' || c == '.' ? c : '_');
        }
        return sb.toString();
    }
}
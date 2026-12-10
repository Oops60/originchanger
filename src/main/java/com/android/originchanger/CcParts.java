package com.android.originchanger;

import android.util.Log;
import android.view.View;
import android.view.ViewGroup;

import java.util.ArrayList;
import java.util.List;

import io.github.libxposed.api.XposedInterface;

/**
 * 控制中心「部件级」独立尺寸调整。
 *
 * ── 为什么单独做这一层 ──────────────────────────────────
 * 前面几轮踩过的坑说明：vivo 的尺寸不是全局参数（改 grid_* dimen 会被别的逻辑
 * 抵消或反噬），而是每个部件各自决定。想让某个部件变大，必须精确落到那个类。
 *
 * 实测到的部件与尺寸（iQOO15，密度 4.0）：
 *   连接卡  VivoSuperQSConnectGroupTileViewImpl  wrap_content（由内部 46dp 磁贴撑开）
 *   媒体卡  VivoQsMixMusicContainer               528x528 = 132dp（玻璃在渲染层外）
 *   滑条    VivoQsVolumeSlider                    528 高 = 132dp
 *   磁贴    VivoSuperQSTileViewImpl               224x224 =  56dp（已与 HC 一致）
 *   格子    GridItemContainer                     608x608 = 152dp，四边 10dp padding
 *
 * ── 用法 ────────────────────────────────────────────────
 * PARTS 里一条 = 一个可独立调整的部件。把 ENABLED 打开后，
 * 只影响列出的类，其余部件完全不动。后续要调别的部件，加一条即可。
 *
 * 注意：vw/vh 写 0 表示该维度不调（保留原值），ox/oy 为额外位移（dp）。
 */
final class CcParts {

    private static final String TAG = "CcParts";

    /** 单个部件的调整配置 */
    private static final class Part {
        final String cls;      // 类名
        final float wDp;       // 目标宽（0 = 不改）
        final float hDp;       // 目标高（0 = 不改）
        final float oxDp;      // 额外水平位移
        final float oyDp;      // 额外垂直位移
        final String note;

        Part(String cls, float wDp, float hDp, float oxDp, float oyDp, String note) {
            this.cls = cls;
            this.wDp = wDp;
            this.hDp = hDp;
            this.oxDp = oxDp;
            this.oyDp = oyDp;
            this.note = note;
        }
    }

    /**
     * 部件表。每条的改动只作用在自己的类上。
     * 当前全部为 0 = 不调整（先只验证机制通路）。
     */
    private static final Part[] PARTS = {
            new Part("com.vivo.systemuiplugin.systemui.qs.tileimpl.os7.VivoSuperQSConnectGroupTileViewImpl",
                    0, 0, 0, 0, "连接卡"),
            new Part("com.vivo.systemuiplugin.systemui.vivoqscenter.view.VivoQsMixMusicContainer",
                    0, 0, 0, 0, "媒体卡"),
            new Part("com.vivo.systemuiplugin.systemui.qs.volume.VivoQsVolumeSlider",
                    0, 0, 0, 0, "音量滑条"),
            new Part("com.vivo.systemuiplugin.systemui.qs.brightness.VivoQsBrightnessSlider",
                    0, 0, 0, 0, "亮度滑条"),
    };

    /** 总开关 */
    private static final boolean ENABLED = false;

    /** 是否只观测（打印每个部件实测尺寸，不改） */
    private static final boolean OBSERVE_ONLY = true;

    private static final int LOG_LIMIT = 12;
    private static int logCount;

    private CcParts() {}

    static void install(final XposedInterface xposed, final ClassLoader pluginCl,
                        final CcBigCardCorner.LogSink sink) {
        if (!ENABLED || xposed == null || pluginCl == null) return;
        for (final Part part : PARTS) {
            try {
                Class<?> cls = Class.forName(part.cls, false, pluginCl);
                int hooked = 0;
                for (final java.lang.reflect.Constructor<?> ctor : cls.getDeclaredConstructors()) {
                    try {
                        xposed.hook(ctor).intercept(new XposedInterface.Hooker() {
                            @Override
                            public Object intercept(XposedInterface.Chain chain)
                                    throws Throwable {
                                Object r = chain.proceed();
                                try {
                                    Object self = chain.getThisObject();
                                    if (self instanceof View) {
                                        final View v = (View) self;
                                        v.addOnLayoutChangeListener(
                                                new View.OnLayoutChangeListener() {
                                                    private boolean done;

                                                    @Override
                                                    public void onLayoutChange(
                                                            View view, int l, int t, int rr, int b,
                                                            int ol, int ot, int or, int ob) {
                                                        if (done) return;
                                                        if (view.getWidth() == 0) return;
                                                        done = true;
                                                        handle(view, part, sink);
                                                    }
                                                });
                                    }
                                } catch (Throwable t) {
                                    Safety.fail("parts-ctor", t);
                                }
                                return r;
                            }
                        });
                        hooked++;
                    } catch (Throwable t) {
                        sink.log(Log.WARN, TAG, part.note + " ctor skip: " + t);
                    }
                }
                sink.log(Log.INFO, TAG, "part " + part.note + " hooked=" + hooked);
            } catch (Throwable t) {
                sink.log(Log.WARN, TAG, "part " + part.note + " skip: " + t);
            }
        }
    }

    private static void handle(View v, Part part, CcBigCardCorner.LogSink sink) {
        try {
            float d = v.getResources().getDisplayMetrics().density;
            ViewGroup.LayoutParams lp = v.getLayoutParams();
            String lpDesc = (lp == null) ? "null" : (lp.width + "x" + lp.height);
            if (logCount++ < LOG_LIMIT) {
                sink.log(Log.INFO, TAG, part.note + " " + v.getWidth() + "x" + v.getHeight()
                        + "px = " + (v.getWidth() / d) + "x" + (v.getHeight() / d) + "dp"
                        + " lp=" + lpDesc
                        + " parent=" + (v.getParent() == null ? "null"
                        : v.getParent().getClass().getSimpleName()));
            }
            if (OBSERVE_ONLY) return;
            if (lp == null) return;
            int wantW = part.wDp > 0 ? Math.round(part.wDp * d) : v.getWidth();
            int wantH = part.hDp > 0 ? Math.round(part.hDp * d) : v.getHeight();
            if (lp.width != wantW || lp.height != wantH) {
                lp.width = wantW;
                lp.height = wantH;
                v.setLayoutParams(lp);
                v.requestLayout();
            }
            if ((part.oxDp != 0 || part.oyDp != 0)
                    && lp instanceof ViewGroup.MarginLayoutParams) {
                ViewGroup.MarginLayoutParams mp = (ViewGroup.MarginLayoutParams) lp;
                mp.leftMargin += Math.round(part.oxDp * d);
                mp.topMargin += Math.round(part.oyDp * d);
                v.setLayoutParams(mp);
                v.requestLayout();
            }
        } catch (Throwable t) {
            Safety.fail("parts-handle", t);
        }
    }
}

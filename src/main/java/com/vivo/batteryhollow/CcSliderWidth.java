package com.vivo.batteryhollow;

import android.util.Log;
import android.view.View;
import android.view.ViewGroup;

import io.github.libxposed.api.XposedInterface;

/**
 * 收窄音量/亮度滑条的视觉宽度。
 *
 * ── 实机实测（iQOO15，density 4.0，uiautomator）────────
 *   y=1060  304x608px = 76x152dp   RelativeLayout（格子）
 *   y=1080  304x600px = 76x150dp   seek_bar_shadow_and_mirror  ← 视觉胶囊
 *   y=1100  224x528px = 56x132dp   SeekBar（内部）
 *
 * 用户眼睛看到的胶囊是 seek_bar_shadow_and_mirror 那一层，宽 76dp ——
 * 它撑满了格子宽度。之前只量内层 SeekBar(56dp) 得出「vivo 比 iOS 窄」的结论是错的。
 *
 * ── 与 iOS 26 对比 ──────────────────────────────────────
 *   iOS 26   67.0 x 150.7 pt   宽高比 0.444   占屏宽 17.05%
 *   vivo     76.0 x 150.0 dp   宽高比 0.507   占屏宽 21.10%
 * 高度几乎一致，差别全在宽度：vivo 胖了约 14%。
 *
 * 目标按「占屏宽比例」换算：360dp x 17.05% = 61.4dp
 * 即从 76dp 收到 61.4dp，左右各 7.3dp。
 */
final class CcSliderWidth {

    private static final String TAG = "CcSliderWidth";

    /** 视觉胶囊那一层的资源 id 名 */
    private static final String TARGET_ID = "seek_bar_shadow_and_mirror";

    /** 目标视觉宽度（dp）；<=0 表示不改宽度 */
    private static final float TARGET_W_DP = 61.4f;

    /** 是否改成加左右 margin（true）还是直接改 width（false） */
    private static final boolean USE_MARGIN = true;

    private static final boolean ENABLED = false;

    private static final int LOG_LIMIT = 6;
    private static int logCount;

    private CcSliderWidth() {}

    static void install(final XposedInterface xposed, final ClassLoader pluginCl,
                        final CcBigCardCorner.LogSink sink) {
        if (!ENABLED || xposed == null || pluginCl == null) return;
        try {
            Class<?> cls = Class.forName(
                    "com.vivo.systemuiplugin.systemui.qs.tileimpl.os7.VivoSuperQSTileCustomViewImpl",
                    false, pluginCl);
            int hooked = 0;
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
                                                @Override
                                                public void onLayoutChange(
                                                        View view, int l, int t, int rr, int b,
                                                        int ol, int ot, int or, int ob) {
                                                    if (view.getWidth() == 0) return;
                                                    View bar = findByResId(view, TARGET_ID);
                                                    if (bar != null) apply(bar, sink);
                                                }
                                            });
                                }
                            } catch (Throwable t) {
                                Safety.fail("slider-width-ctor", t);
                            }
                            return r;
                        }
                    });
                    hooked++;
                } catch (Throwable t) {
                    sink.log(Log.WARN, TAG, "ctor skip: " + t);
                }
            }
            sink.log(Log.INFO, TAG, "CcSliderWidth installed hooked=" + hooked
                    + " target=" + TARGET_W_DP + "dp");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "CcSliderWidth skip: " + t);
        }
    }

    private static View findByResId(View v, String idName) {
        if (v == null) return null;
        try {
            int id = v.getId();
            if (id != View.NO_ID
                    && idName.equals(v.getResources().getResourceEntryName(id))) {
                return v;
            }
        } catch (Throwable ignored) {
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                View f = findByResId(g.getChildAt(i), idName);
                if (f != null) return f;
            }
        }
        return null;
    }

    private static void apply(View bar, CcBigCardCorner.LogSink sink) {
        try {
            float d = bar.getResources().getDisplayMetrics().density;
            ViewGroup.LayoutParams lp = bar.getLayoutParams();
            if (lp == null) return;
            int curW = bar.getWidth();
            if (curW <= 0) return;
            int wantW = Math.round(TARGET_W_DP * d);

            if (USE_MARGIN && lp instanceof ViewGroup.MarginLayoutParams) {
                ViewGroup.MarginLayoutParams mp = (ViewGroup.MarginLayoutParams) lp;
                int pad = Math.max(0, (curW - wantW) / 2);
                if (mp.leftMargin == pad && mp.rightMargin == pad) return;
                int oldL = mp.leftMargin;
                int oldR = mp.rightMargin;
                mp.leftMargin = pad;
                mp.rightMargin = pad;
                bar.setLayoutParams(mp);
                bar.requestLayout();
                if (logCount++ < LOG_LIMIT) {
                    sink.log(Log.INFO, TAG, "slider bar " + curW + "px(" + (curW / d)
                            + "dp) margin " + oldL + "/" + oldR + " -> " + pad + "/" + pad
                            + "px, visual ~" + ((curW - pad * 2) / d) + "dp");
                }
            } else {
                if (lp.width == wantW) return;
                int oldW = lp.width;
                lp.width = wantW;
                bar.setLayoutParams(lp);
                bar.requestLayout();
                if (logCount++ < LOG_LIMIT) {
                    sink.log(Log.INFO, TAG, "slider bar width " + oldW + " -> " + wantW
                            + "px (" + TARGET_W_DP + "dp)");
                }
            }
        } catch (Throwable t) {
            Safety.fail("slider-width-apply", t);
        }
    }
}

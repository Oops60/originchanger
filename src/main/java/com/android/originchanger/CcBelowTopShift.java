package com.android.originchanger;

import android.view.View;
import android.view.ViewTreeObserver;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * 控制中心「状态栏以下的所有组件」整体下移 20.25dp（81px @ density 4）。
 *
 * ── 范围（用户 2026-12-27 明确）──────────────────────────────────────
 * 不动：顶部状态栏 / 页眉（super_qs_header，y 0..452，含信号/WiFi/电量图标与顶栏按钮）
 * 下移：rv_first 承载的整个磁贴网格（y=452 起，含左上连接区 2×2、右上媒体区 2×2、
 *       下面所有行、连接中心 4×1、底部圆格网格），连同它们之间的所有 56px 间距。
 *
 * ── 实现 ─────────────────────────────────────────────────────────────
 * hook VivoSuperQSContainer.onAttachedToWindow 拿 rvFirst，
 * 给整个 rvFirst 设绝对 translationY = 81px（幂等，在 OnPreDraw 里校对系统是否重置）。
 * 底部磁贴区（连接中心之后的行）再单独上移 TILE_AREA_UP_DP，对齐参考图。
 * 只改绘制偏移，不改 measure / cellHeight / flow_row_spacing / margin，
 * 因此内部行距、水平位置、部件宽高全部保持原样；scrollY 滚动与它正交，互不干扰。
 */
final class CcBelowTopShift {

    private static final String TAG = "CcBelowTopShift";
    static final boolean ENABLED = true;

    /** 下移量（dp）：20.25dp = 81px @ density 4（40px 旧值 + 41px 修正），对齐参考图。 */
    private static final float SHIFT_DP = 20.25f;

    private static final String CLS_CTN =
            "com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.VivoSuperQSContainer";
    private static final String MARK = "belowshift.mark";

    private CcBelowTopShift() {}

    static void install(XposedInterface xposed, ClassLoader pluginCl,
                        CcBigCardCorner.LogSink sink) {
        if (!ENABLED || xposed == null || pluginCl == null) return;
        try {
            final Class<?> ctn = Class.forName(CLS_CTN, false, pluginCl);
            final Method onAttach = ctn.getDeclaredMethod("onAttachedToWindow");
            onAttach.setAccessible(true);
            xposed.hook(onAttach).intercept(chain -> {
                Object r = chain.proceed();
                try {
                    Field f = ctn.getDeclaredField("rvFirst");
                    f.setAccessible(true);
                    Object rv = f.get(chain.getThisObject());
                    if (rv instanceof View) attach((View) rv);
                } catch (Throwable t) {
                    CcFlowProbe.append(MARK, "hook err " + t + "\n");
                }
                return r;
            });
            CcFlowProbe.append(MARK, "install ok, shift rvFirst=" + SHIFT_DP + "dp\n");
            sink.log(android.util.Log.INFO, TAG, "content below statusbar shift installed");
        } catch (Throwable t) {
            CcFlowProbe.append(MARK, "install FAIL " + t + "\n");
            sink.log(android.util.Log.WARN, TAG, "install fail: " + t);
        }
    }

    private static void attach(final View rv) {
        rv.getViewTreeObserver().addOnPreDrawListener(
                new ViewTreeObserver.OnPreDrawListener() {
                    @Override
                    public boolean onPreDraw() {
                        apply(rv);
                        applyTileArea(rv);
                        return true;
                    }
                });
        rv.post(new Runnable() {
            @Override
            public void run() {
                apply(rv);
                applyTileArea(rv);
            }
        });
    }

    /** 连接中心之后的磁贴区：整体下移 81px 后再回退 6dp=24px，对齐参考图 2081。 */
    private static final float TILE_AREA_UP_DP = 6f;

    private static void applyTileArea(View rv) {
        try {
            if (!(rv instanceof android.view.ViewGroup)) return;
            android.view.ViewGroup g = (android.view.ViewGroup) rv;
            int idx = -1;
            for (int i = 0; i < g.getChildCount(); i++) {
                if (containsText(g.getChildAt(i), "连接中心", 0)) { idx = i; break; }
            }
            if (idx < 0) return;
            float d = rv.getResources().getDisplayMetrics().density;
            boolean land = rv.getResources().getConfiguration().orientation
                    == android.content.res.Configuration.ORIENTATION_LANDSCAPE;
            // 竖屏：整体下移 81px 后，磁贴区再上移 6dp=24px（净 +57px，对齐参考图 2081）。
            // 横屏沿用既有 -58px 逻辑，磁贴区不额外动。
            float up = land ? 0f : Math.round(TILE_AREA_UP_DP * d);
            for (int i = idx + 1; i < g.getChildCount(); i++) {
                View ch = g.getChildAt(i);
                if (ch == null) continue;
                if (Math.abs(ch.getTranslationY() + up) > 0.5f) {
                    ch.setTranslationY(-up);
                }
            }
        } catch (Throwable ignored) {}
    }

    private static boolean containsText(View v, String key, int depth) {
        if (v == null || depth > 8) return false;
        if (v instanceof android.widget.TextView) {
            CharSequence cs = ((android.widget.TextView) v).getText();
            if (cs != null && cs.toString().contains(key)) return true;
        }
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                if (containsText(g.getChildAt(i), key, depth + 1)) return true;
            }
        }
        return false;
    }

    private static void apply(View rv) {
        // ═══ 2026-12-28 新需求：左列（连接区+媒体区）与连接中心平齐，下方部件随 rvFirst 整体跟随 ═══
        // 连接中心侧净 translationY = -58（容器顶 142、卡片上沿 170），左右 topMargin 基准同为 200，
        // 左列给同样 -58 即两侧卡片上沿齐平；滑条、睡眠卡均在 rvFirst 内，作为子项一起上移。
        boolean land = rv.getResources().getConfiguration().orientation
                == android.content.res.Configuration.ORIENTATION_LANDSCAPE;
        float density = rv.getResources().getDisplayMetrics().density;
        float wantTy = land ? -58f : Math.round(SHIFT_DP * density);
        // 向中心靠拢（iOS 中缝≈56px）：左列向右移 66px，竖屏归零；内部下方部件随 rvFirst 整体跟随
        float wantTx = land ? 66f : 0f;
        if (Math.abs(rv.getTranslationX() - wantTx) > 0.5f) {
            rv.setTranslationX(wantTx);
            CcFlowProbe.append(MARK, "rvFirst translationX -> " + wantTx + " (land=" + land + ")\n");
        }
        if (Math.abs(rv.getTranslationY() - wantTy) > 0.5f) {
            rv.setTranslationY(wantTy);
            CcFlowProbe.append(MARK, "rvFirst translationY -> " + wantTy
                    + " (land=" + land + ")\n");
        }
    }
}

package com.vivo.batteryhollow;

import android.util.Log;

import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * 控制中心网格尺寸调校。
 *
 * 为什么从 QsUtils 的尺寸入口下手：
 * vivo 的网格几何全部来自 dimen 资源，且统一经 QsUtils 取值。在出口处按 resId
 * 返回定制值，等于让 vivo 自己用新尺寸重算布局 —— 编辑态的占位/拖拽/交换也由
 * vivo 自己算，于是与普通态天然一致，不会跳变。
 *
 * 必须同时 hook 三个入口，否则一定跳变（smali 实证）：
 *   普通态 VivoQSContainerAdapter$GridViewHolder  -> getFixedDimensionPixelOffset(0x77071f56)
 *   编辑态 VivoQSConnectGroupEditView$GridAdapter -> getFixedDimensionPixelSize  (0x77071f56)
 * 只接 Offset 会让编辑态仍读原值，长按瞬间布局跳变。
 *
 * vivo 网格资源原生值（res/values/dimens.xml）：
 *   grid_h_spacing 20dp、grid_v_spacing 6dp
 *   grid_inset_h -6dp、inset_top 22dp、inset_bottom 11dp
 */
final class CcGridTuner {

    private static final String TAG = "CcGridTuner";

    private static final String CLS_QS_UTILS =
            "com.vivo.systemuiplugin.systemui.qs.utils.QsUtils";

    static final int RES_GRID_H_SPACING    = 0x77071f55;
    static final int RES_GRID_V_SPACING    = 0x77071f56;
    static final int RES_GRID_INSET_BOTTOM = 0x77071f57;
    static final int RES_GRID_INSET_H      = 0x77071f58;
    static final int RES_GRID_INSET_TOP    = 0x77071f59;
    /** 滑条图标距胶囊底部的 margin（原生 11.4dp） */
    static final int RES_SEEKBAR_ICON_MARGIN = 0x77071db3;

    // ── 部件尺寸（TileSizeEnum 的 dimen 资源）─────────────────────────
    //
    // TileSizeEnum 是 vivo 所有部件尺寸的唯一出口：
    //   widthDimenRes  -> getWidthPx()  -> QsUtils.getFixedDimensionPixelSize()
    //   heightDimenRes -> getHeightPx() -> 同上
    //   bg/icon 的资源为 null 时回落 width/height。
    // 尺寸在每次布局时实时取值，所以在这里拦截即可生效；
    // 之前改 LayoutParams 无效，正因为每次布局都会从资源重新取。
    //
    // 滑条 = SIZE_2x1（rowSpan 1, columnSpan 2）。

    /** SIZE_2x1 宽（原生 56dp = 224px）—— 音量/亮度滑条 */
    static final int RES_TILE_2X1_W = 0x77071fea;
    /** SIZE_2x1 高（原生 132dp = 528px） */
    static final int RES_TILE_2X1_H = 0x77071fe9;

    /**
     * 滑条目标宽度（dp）。原生 56dp。
     *
     * iOS 26 实测 204x452px @1179 宽 = 占屏 17.30% 宽 / 17.68% 高。
     * 换算到 vivo 1440px：1440 x 0.1730 = 249px = 62.3dp。
     * 星星容量：每格 76dp（容器 304dp / 4），62.3 装得下。
     */
    private static final float TILE_2X1_W_DP = 62.3f;

    /**
     * 滑条目标高度（dp）。原生 132dp。
     * 3168 x 0.1768 = 560px = 140.0dp。格高 152dp，装得下。
     */
    private static final float TILE_2X1_H_DP = 140.0f;

    /** 目标磁贴间隔（原生 6dp -> 10dp） */
    private static final float GRID_SPACING_DP = 6f;   // 原生 6dp（不调）

    /** 目标横向间距（原生 20dp -> 14dp） */
    private static final float GRID_H_SPACING_DP = 20f;  // 原生 20dp（不调）

    /** 目标左右内缩（原生 -6dp -> +4dp，让面板有 iOS 那样的留白） */
    private static final float GRID_INSET_H_DP = -6f;  // 原生 -6dp（不调）

    /** 目标网格顶部内缩（原生 22dp -> 14dp，收紧上半部分间距） */
    private static final float GRID_INSET_TOP_DP = 22f;  // 原生 22dp -> 40dp：整体下移

    /**
     * 滑条图标 margin（原生 11.4dp）。
     *
     * 实测 VivoQsSeekBar.onLayout：
     *   y = getHeight() - mIcon.getHeight() - mIconMargin
     * 图标位置是相对「底部」算的，所以滑条变高时图标会自动跟着下移，
     * 不需要为高度变化补偿这个 margin —— 保持原生 11.4dp 即可。
     *
     * （之前设成 18dp 是为了补偿「用 LayoutParams 改高度不生效」那版，
     *   现在尺寸走资源、高度真的会变，补偿反而会让图标偏离。）
     */
    private static final float SEEKBAR_ICON_MARGIN_DP = 11.4f;

    /** 目标网格底部内缩（原生 11dp -> 14dp，与顶部对称） */
    private static final float GRID_INSET_BOTTOM_DP = 11f;  // 原生 11dp（不调）

    /** true = 完全不改值，完全走 vivo 原生尺寸（用户 2026-12-04 决定：网格间距不重要，恢复原生） */
    private static final boolean PASSTHROUGH = false;

    private static final int LOG_LIMIT = 30;
    private static int logCount;

    private CcGridTuner() {}

    static void install(final XposedInterface xposed, final ClassLoader pluginCl,
                        final CcBigCardCorner.LogSink sink) {
        if (xposed == null || pluginCl == null) return;
        int hooked = 0;
        try {
            Class<?> cls = Class.forName(CLS_QS_UTILS, false, pluginCl);
            hooked += hookInt(xposed, cls, "getFixedDimensionPixelOffset", sink);
            hooked += hookInt(xposed, cls, "getFixedDimensionPixelSize", sink);
            hooked += hookFloat(xposed, cls, "getFixedDimension", sink);
            sink.log(Log.INFO, TAG, "CcGridTuner installed, hooked=" + hooked
                    + " spacing=" + GRID_SPACING_DP + "dp"
                    + (PASSTHROUGH ? " [passthrough]" : ""));
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "CcGridTuner install skip: " + t);
        }
    }

    private static int hookInt(final XposedInterface xposed, final Class<?> cls,
                               final String name, final CcBigCardCorner.LogSink sink) {
        try {
            final Method m = cls.getDeclaredMethod(name, int.class);
            m.setAccessible(true);
            xposed.hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object r = chain.proceed();
                    try {
                        if (!(r instanceof Integer)) return r;
                        Object a0 = chain.getArg(0);
                        if (!(a0 instanceof Integer)) return r;
                        int resId = (Integer) a0;
                        int orig = (Integer) r;
                        int out = PASSTHROUGH ? orig : tunedPx(resId, orig);
                        logOnce(sink, name, resId, orig, out);
                        return (out != orig) ? (Object) out : r;
                    } catch (Throwable t) {
                        Safety.fail("grid-tune-int", t);
                    }
                    return r;
                }
            });
            return 1;
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "hook " + name + " skip: " + t);
            return 0;
        }
    }

    private static int hookFloat(final XposedInterface xposed, final Class<?> cls,
                                 final String name, final CcBigCardCorner.LogSink sink) {
        try {
            final Method m = cls.getDeclaredMethod(name, int.class);
            m.setAccessible(true);
            xposed.hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object r = chain.proceed();
                    try {
                        if (!(r instanceof Float)) return r;
                        Object a0 = chain.getArg(0);
                        if (!(a0 instanceof Integer)) return r;
                        if (PASSTHROUGH) return r;
                        int resId = (Integer) a0;
                        float orig = (Float) r;
                        int origPx = Math.round(orig);
                        int outPx = tunedPx(resId, origPx);
                        if (outPx == origPx) return r;
                        logOnce(sink, name, resId, origPx, outPx);
                        return (Object) ((float) outPx);
                    } catch (Throwable t) {
                        Safety.fail("grid-tune-float", t);
                    }
                    return r;
                }
            });
            return 1;
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "hook " + name + " skip: " + t);
            return 0;
        }
    }

    private static void logOnce(CcBigCardCorner.LogSink sink, String method,
                                int resId, int orig, int out) {
        String name = nameOf(resId);
        if (name == null || logCount >= LOG_LIMIT) return;
        logCount++;
        sink.log(Log.INFO, TAG, method + " " + name + " " + orig + "px -> " + out + "px"
                + " caller=" + callerOf());
    }

    private static String callerOf() {
        for (StackTraceElement e : Thread.currentThread().getStackTrace()) {
            String c = e.getClassName();
            if (c.contains("CcGridTuner")) continue;
            if (c.startsWith("java.") || c.startsWith("io.github.libxposed")) continue;
            if (c.startsWith("de.robv")) continue;
            return c.substring(c.lastIndexOf('.') + 1) + "." + e.getMethodName();
        }
        return "?";
    }

    private static String nameOf(int resId) {
        switch (resId) {
            case RES_GRID_H_SPACING: return "grid_h_spacing";
            case RES_GRID_V_SPACING: return "grid_v_spacing";
            case RES_GRID_INSET_BOTTOM: return "grid_inset_bottom";
            case RES_GRID_INSET_H: return "grid_inset_h";
            case RES_GRID_INSET_TOP: return "grid_inset_top";
            case RES_SEEKBAR_ICON_MARGIN: return "seekbar_icon_margin";
            case RES_TILE_2X1_W: return "tile_2x1_width";
            case RES_TILE_2X1_H: return "tile_2x1_height";
            default: return null;
        }
    }

    private static int tunedPx(int resId, int origPx) {
        float density;
        // ── 滑条尺寸 ────────────────────────────────────────────────
        // 原生 56dp / 132dp。目标 62.3dp / 140dp（iOS 26 占屏比例）。
        // 密度由原生值反推，避免依赖某个固定的 density 常量。
        if (resId == RES_TILE_2X1_W) {
            density = origPx / 56f;
            if (density < 0.5f || density > 8f) return origPx;
            return Math.round(TILE_2X1_W_DP * density);
        }
        if (resId == RES_TILE_2X1_H) {
            density = origPx / 132f;
            if (density < 0.5f || density > 8f) return origPx;
            return Math.round(TILE_2X1_H_DP * density);
        }
        if (resId == RES_GRID_V_SPACING) {
            density = origPx / 6f;          // 原生 6dp
            if (density < 0.5f || density > 8f) return origPx;
            return Math.round(GRID_SPACING_DP * density);
        }
        if (resId == RES_GRID_H_SPACING) {
            density = origPx / 20f;         // 原生 20dp
            if (density < 0.5f || density > 8f) return origPx;
            return Math.round(GRID_H_SPACING_DP * density);
        }
        if (resId == RES_GRID_INSET_TOP) {
            density = origPx / 22f;         // 原生 22dp
            if (density < 0.5f || density > 8f) return origPx;
            return Math.round(GRID_INSET_TOP_DP * density);
        }
        if (resId == RES_GRID_INSET_BOTTOM) {
            density = origPx / 11f;         // 原生 11dp
            if (density < 0.5f || density > 8f) return origPx;
            return Math.round(GRID_INSET_BOTTOM_DP * density);
        }
        if (resId == RES_SEEKBAR_ICON_MARGIN) {
            // 滑条由 132dp 放大到 150dp，图标 margin 需同比放大，否则图标贴底
            density = origPx / 11.4f;   // 原生 11.4dp
            if (density < 0.5f || density > 8f) return origPx;
            return Math.round(SEEKBAR_ICON_MARGIN_DP * density);
        }
        if (resId == RES_GRID_INSET_H) {
            density = origPx / -6f;         // 原生 -6dp
            if (density < 0.5f || density > 8f) return origPx;
            return Math.round(GRID_INSET_H_DP * density);
        }
        return origPx;
    }
}

package com.android.originchanger;

import android.util.Log;

import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * 控制中心磁贴「合理放大」：只放大磁贴自身渲染尺寸，不动网格定位。
 *
 * 错位根因（前几次失败复盘 + 反编译实证）：
 *   OriginOS 控制中心网格 = FlowLayoutManager，cellHeight 只决定「网格单元高度/行距」
 *   （Placement.pixelTop = 行差 × cellHeight），**不决定磁贴渲染尺寸**。
 *   磁贴实际宽高（实测 ≈224×243px，非正方形）来自磁贴自身 measure，源头是
 *   TileSizeEnum.getBgWidthPx/getBgHeightPx/getIconWidthPx/getIconHeightPx
 *   （内部走 QsUtils.getFixedDimensionPixelSize）。
 *   · 前次 getFixedDimensionPixelSize 整体缩放 → 连 cellHeight 一起放大 → 行距变 → 错位
 *   · 前次只放大 cellHeight → 磁贴尺寸没变、行距被拉开 → 空隙/下移 → 错位
 *
 * 正确做法：**只放大磁贴自身的尺寸 getter，完全不动 cellHeight/列数/间距**。
 *   磁贴在原网格单元内等比变大，网格定位逻辑一行不改 → 不会错位。
 *
 * 载体：com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.model.TileSizeEnum
 *   公开方法 getBgWidthPx/getBgHeightPx/getIconWidthPx/getIconHeightPx（返回像素）。
 *   after-hook：proceed 拿到系统原值后乘 SCALE 返回。
 *   该类是 CC 插件专用，天然只影响控制中心磁贴，不波及系统全局。
 *
 * 安全：全部 chain.proceed()、反射 try/catch、Safety 断路器；非破坏。
 */
final class CcScaleEnlarger {

    private static final String TAG = "CcScale";

    private static final String CLS_TILE_SIZE_ENUM =
            "com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.model.TileSizeEnum";

    /** 磁贴自身尺寸放大系数。1.12 = 放大 12%。只动磁贴自身，不动网格 → 不错位。 */
    private static final float SCALE = 1.12f;

    /** 要放大的磁贴尺寸 getter（背景宽高 + 图标宽高） */
    private static final String[] SIZE_GETTERS = {
            "getBgWidthPx", "getBgHeightPx", "getIconWidthPx", "getIconHeightPx",
    };

    interface LogSink {
        void log(int priority, String tag, String msg);
    }

    private CcScaleEnlarger() {}

    static void install(final XposedInterface xposed, final ClassLoader pluginCl,
                        final LogSink sink) {
        // 已停用：旧缩放（TileSizeEnum tile-size*=1.12）导致磁贴错位，且与新的 iOS 自绘
        // 磁贴方案（CcIosTileHook）冲突。组件放大交由 iOS 自绘卡按需处理，不再整体缩放。
        sink.log(Log.INFO, TAG, "CcScaleEnlarger DISABLED (旧缩放错位，与 iOS 自绘卡冲突，已停用)");
        return;
    }

    @SuppressWarnings("unused")
    private static void install_disabled(final XposedInterface xposed, final ClassLoader pluginCl,
                        final LogSink sink) {
        if (xposed == null || pluginCl == null) return;
        try {
            final Class<?> enumCls = Class.forName(CLS_TILE_SIZE_ENUM, false, pluginCl);
            int hooked = 0;
            for (final String name : SIZE_GETTERS) {
                try {
                    Method m = enumCls.getDeclaredMethod(name);
                    xposed.hook(m).intercept(new XposedInterface.Hooker() {
                        @Override
                        public Object intercept(XposedInterface.Chain chain) throws Throwable {
                            Object r = chain.proceed();   // 系统原尺寸
                            try {
                                if (r instanceof Integer) {
                                    int orig = (Integer) r;
                                    if (orig > 0) {
                                        int scaled = Math.round(orig * SCALE);
                                        if (scaled > orig) {
                                            mark(name + ":" + orig + "->" + scaled);
                                            return scaled;
                                        }
                                    }
                                }
                            } catch (Throwable t) {
                                Safety.fail("cc-scale-" + name, t);
                            }
                            return r;
                        }
                    });
                    hooked++;
                } catch (Throwable t) {
                    sink.log(Log.WARN, TAG, "hook skip " + name + ": " + t);
                }
            }
            sink.log(Log.INFO, TAG, "CcScaleEnlarger installed: tile-size*=" + SCALE
                    + " on " + hooked + " getters of " + enumCls.getName());
            mark("installed-" + hooked);
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "CcScaleEnlarger install skip: " + t);
        }
    }

    private static void mark(String suffix) {
        try {
            java.io.File dir = new java.io.File(
                    "/data/user_de/0/com.android.systemui/batteryhollow/");
            if (!dir.exists()) dir.mkdirs();
            java.io.File f = new java.io.File(dir, "ccscale." + suffix + ".mark");
            if (!f.exists()) {
                java.io.FileWriter w = new java.io.FileWriter(f);
                w.write(String.valueOf(System.currentTimeMillis()));
                w.close();
            }
        } catch (Throwable ignored) {
        }
    }
}
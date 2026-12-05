package com.vivo.batteryhollow;

import android.util.Log;

import io.github.libxposed.api.XposedInterface;

/**
 * 占位：所有诊断探针已停用。
 *
 * 2026-12-05 事故记录：
 *   曾经 hook LiquidSpringHelper.onTouchEvent，导致桌面滑动失效。
 *   已紧急停用。此文件保留 ENABLED=false 的空实现。
 */
final class CcEditModeSize {

    private static final boolean ENABLED = false;

    private CcEditModeSize() {}

    static void install(final XposedInterface xposed, final ClassLoader pluginCl,
                        final CcBigCardCorner.LogSink sink) {
        if (!ENABLED || xposed == null || pluginCl == null) return;
        sink.log(Log.INFO, "CcEditModeSize", "disabled");
    }
}

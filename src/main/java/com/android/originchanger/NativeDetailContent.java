package com.android.originchanger;

import android.content.Context;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

/**
 * 原生详情页内容构建（2026-12-08）。
 *
 * 把 MiniHub 的 7 个磁贴组装成一个 View，
 * 交给 {@link NativeDetail} 塞进 vivo 自己的 VivoQSDetail 容器。
 *
 * ══════════════════════════════════════════════════════════════
 * 与旧 MiniHub.openFrom 的区别
 * ══════════════════════════════════════════════════════════════
 *  旧：自建全屏 FrameLayout + addView 到 NotificationShadeWindowView
 *      → 与系统脱节，割裂感、点击打架、玻璃对不上
 *  新：只产出一个内容 View
 *      → 容器 / 动画 / 退出 / 层级全部由系统 VivoQSDetail 管
 *
 * 布局（用户指定）：
 *   位置 1  4x1
 *   位置 2  2x2   位置 3  2x2
 *   位置 4  2x2   位置 5  2x2
 *   位置 6  4x1
 *   位置 7  4x1
 * ══════════════════════════════════════════════════════════════
 */
final class NativeDetailContent {

    private static final int GAP_DP = 11;

    private NativeDetailContent() {
    }

    /**
     * 构建二级菜单内容视图。
     *
     * 2026-12-08：改为**完全由系统磁贴渲染**（{@link NativeTiles}）——
     * 每个格子都是 vivo 的 VivoQSTile + VivoQSTileView，
     * 点击/状态/图标/配色/玻璃全部原生。
     *
     * 失败（拿不到 host 等）返回 null，由调用方决定是否回退。
     *
     * @param parent 宿主容器（VivoQSDetail.mContent）
     * @param cl     插件 ClassLoader
     */
    static View build(final Context ctx, ViewGroup parent, ClassLoader cl) {
        try {
            View nativeContent = NativeTiles.build(ctx, cl);
            if (nativeContent != null) {
                CcGroupExpand.debugMarkStatic("nativecontent-from-system-tiles");
                return nativeContent;
            }
            CcGroupExpand.debugMarkStatic("nativecontent-system-tiles-failed");
        } catch (Throwable t) {
            CcGroupExpand.debugMarkStatic("nativecontent-err-" + t.getClass().getSimpleName());
        }
        return null;
    }

    /** 留作旧接口兼容（不再使用自绘磁贴）。 */
    @Deprecated
    static View build(final Context ctx, ViewGroup parent) {
        return build(ctx, parent, null);
    }

    static int dp(Context ctx, int v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }
}

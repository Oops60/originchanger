package com.android.originchanger;

import android.content.Context;
import android.content.res.Resources;

/**
 * 系统尺寸资源探测（2026-12-08）。
 *
 * ══════════════════════════════════════════════════════════════
 * 为什么需要
 * ══════════════════════════════════════════════════════════════
 *  R8 把 vivo 插件的资源名内联成了数字 ID，源码里只留下
 *  `getDimensionPixelSize(1996954792)` 这种调用。
 *  我们不知道每个 ID 对应的名字，也就无法判断哪个是
 *  磁贴间距、哪个是圆角、哪个是标准高度。
 *
 *  所以这里做**只读探测**：把插件的 dimen ID 在一个屏幕范围里
 *  全部求值并落盘，一次就能反查出：
 *    · 磁贴间距（约 11dp = 44px）
 *    · 标准行高（约 150dp = 600px）
 *    · 左右内边距（约 24dp = 96px）
 *
 *  拿到真实值后，NativeTiles 就不再硬编码 magic number，
 *  而是读系统资源，这样任何分辨率/密度下都和原生一致。
 * ══════════════════════════════════════════════════════════════
 */
final class QsResProbe {

    /**
     * 从 dex 里收集到的插件 dimen ID（getDimensionPixelSize 的实参）。
     * 只探测这些，不遍历全部资源（避免卡顿）。
     */
    private static final int[] CANDIDATES = {
            1996947718, 1996947720, 1996947755, 1996948168,
            1996949007, 1996949008, 1996949009, 1996949010, 1996949011,
            1996949041, 1996949043, 1996949431,
            1996949500, 1996949501, 1996949502, 1996949503,
            1996950331, 1996950372,
            1996950945, 1996950950, 1996950951, 1996950958, 1996950959,
            1996951000, 1996951017, 1996951018, 1996951019, 1996951025,
            1996951075, 1996951076,
            // QQSPanelTileLayout.applyTileMargin 用的两个（磁贴间距）
            1996954792, 1996954793,
            // VivoQSTileBaseViewImpl 用的图标尺寸
            1996955176,
            // TileSizeEnum 里出现的高度/背景尺寸
            1996955612, 1996955613, 1996955615, 1996955618, 1996955619,
            1996955620, 1996955621, 1996955622, 1996955623, 1996955624,
            1996955625, 1996955626, 1996955627, 1996955628, 1996955629,
            1996955630, 1996955631, 1996955632,
    };

    private QsResProbe() {
    }

    /** 只读探测：把每个候选 dimen 的像素值写入文件。 */
    static void dump(Context ctx) {
        StringBuilder sb = new StringBuilder();
        try {
            Resources res = ctx.getResources();
            int density = (int) ctx.getResources().getDisplayMetrics().density;
            sb.append("density=").append(density).append('\n');
            sb.append("screenW=").append(ctx.getResources()
                    .getDisplayMetrics().widthPixels).append('\n');
            sb.append("screenH=").append(ctx.getResources()
                    .getDisplayMetrics().heightPixels).append('\n');
            sb.append("---- dimen px (dp in parens) ----\n");
            for (int id : CANDIDATES) {
                String px;
                try {
                    int v = res.getDimensionPixelSize(id);
                    // 同时给出 dp 值，便于人工比对
                    double dp = density > 0 ? (v / (double) density) : 0;
                    px = String.valueOf(v) + "  (" + String.format("%.1f", dp) + "dp)";
                } catch (Throwable t) {
                    px = "ERR " + t.getClass().getSimpleName();
                }
                sb.append(id).append(" = ").append(px).append('\n');
            }
            CcGroupExpand.writeFileStatic("/sdcard/qs_dimen.txt", sb.toString());
            CcGroupExpand.debugMarkStatic("qsres-probed-" + CANDIDATES.length);
        } catch (Throwable t) {
            CcGroupExpand.debugMarkStatic("qsres-probe-fail");
        }
    }
}

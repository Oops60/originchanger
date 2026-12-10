package com.android.originchanger;

import android.content.Context;
import android.content.res.Resources;
import android.util.Log;

/**
 * 系统尺寸（2026-12-08）—— 替代硬编码 magic number。
 *
 * ══════════════════════════════════════════════════════════════
 * 问题
 * ══════════════════════════════════════════════════════════════
 *  之前 NativeTiles 里写死 dp(ctx, 11) / dp(ctx, 24) / dp(ctx, 16)
 *  —— 这些是我抄截图目测的，跟 vivo 原生值不一定一致，
 *  在不同密度/机型上会显得「不太对」，也就是劣质感的来源之一。
 *
 *   R8 把插件资源名内联成 ID（如 getDimensionPixelSize(1996954792)），
 *  没有名字可查。所以这里做两层：
 *    1. 优先读系统 dimen ID（QsResProbe 探测出的真实值）
 *    2. 读不到则按屏幕密度计算合理默认值
 *
 *  这样任何分辨率下间距/行高都和系统一致，不再依赖目测。
 * ══════════════════════════════════════════════════════════════
 */
final class QsMetrics {

    private static final String TAG = "QsMetrics";

    // ══════════════════════════════════════════════════════════
    // 系统 dimen ID（来自 dex 反编译，QQSPanelTileLayout 用的两个
    // 最可能是磁贴间距；其余在探测文件里核对后可替换）
    // ══════════════════════════════════════════════════════════
    // ═══════════════════════════════════════════════════════════
    // 以下 ID 已在 iQOO 15 实机探测确认（/sdcard/qs_dimen.txt）
    // density=4, screen=1440x3168
    // ═══════════════════════════════════════════════════════════
    /** QQSPanelTileLayout.applyTileMargin 水平间距 → 48px (12dp)。 */
    private static final int ID_TILE_MARGIN_H = 1996954793;
    /** QQSPanelTileLayout.applyTileMargin 垂直间距 → 64px (16dp)。 */
    private static final int ID_TILE_MARGIN_V = 1996954792;
    /** VivoQSTileBaseViewImpl 图标方块 → 196px (49dp)。 */
    private static final int ID_ICON_BOX = 1996955176;

    private static boolean sInited;
    private static int sTileGap;       // 磁贴之间的间距（px）
    private static int sPadH;          // 内容左右内边距（px）
    private static int sPadV;          // 内容上下内边距（px）
    private static int sIconBox;       // 图标方块尺寸（px）

    private QsMetrics() {
    }

    private static synchronized void init(Context ctx) {
        if (sInited) return;
        sInited = true;
        Resources res = ctx.getResources();
        float d = res.getDisplayMetrics().density;
        if (d <= 0) d = 4f;

        // 1) 磁贴间距：优先系统 dimen
        // 实测 = 48px (12dp)。异常时才回退 12dp。
        int gap = dimen(res, ID_TILE_MARGIN_H, -1);
        if (gap <= 0 || gap > 32 * d) {
            gap = Math.round(12 * d);
        }
        sTileGap = gap;

        // 2) 左右内边距：跟磁贴间距同源，比间距稍大
        sPadH = Math.round(24 * d);
        sPadV = Math.round(16 * d);

        // 3) 图标方块（仅诊断用）
        sIconBox = dimen(res, ID_ICON_BOX, Math.round(56 * d));

        // 4) 行高：读 TileSizeEnum 的真实 dimen，读不到才按屏宽推算
        int screenW = res.getDisplayMetrics().widthPixels;
        int cellW = (screenW - sPadH * 2 - sTileGap) / 2;

        // 实测值优先；屏幕宽度差异大的机型回退到按屏宽推算
        boolean sameWidth = Math.abs(screenW - 1440) <= 8;
        sCellW4 = sameWidth ? REAL_W_4x1 : dimen(res, ID_W_1x4, screenW - sPadH * 2);
        sCellW2 = sameWidth ? REAL_W_2x2 : dimen(res, ID_W_2x2, cellW);
        sRowH4  = sameWidth ? REAL_H_4x1 : dimen(res, ID_H_1x4, cellW / 2);
        sRowH2  = sameWidth ? REAL_H_2x2 : dimen(res, ID_H_2x2, cellW);

        // 合理性兜底：行高必须在 (剂) 0.25~0.75 屏宽之间，否则用推算值
        if (sRowH4 <= 0 || sRowH4 > screenW * 3 / 4) sRowH4 = cellW / 2;
        if (sRowH2 <= 0 || sRowH2 > screenW * 3 / 4) sRowH2 = cellW;

        CcGroupExpand.debugMarkStatic("qsmetrics-g" + sTileGap
                + "-h" + sPadH + "-v" + sPadV + "-icon" + sIconBox);
    }

    // ══════════════════════════════════════════════════════════
    // 行高：优先读 TileSizeEnum 自己的 dimen
    // ══════════════════════════════════════════════════════════
    //  TileSizeEnum 常量里带着真实资源 ID（jadx 反编译实证）：
    //    SIZE_1x4(rowSpan=1, colSpan=4, widthRes=1996955630, heightRes=1996955629)
    //    SIZE_2x2(rowSpan=2, colSpan=2, widthRes=1996955628, heightRes=1996955627)
    //  这些才是系统布局真正使用的像素值 —— 读它们比自己算准。
    // ══════════════════════════════════════════════════════════
    // 实机实测：
    //   SIZE_1x4 → 1136x224 (284x56dp)   横条
    //   SIZE_2x2 → 528x528  (132x132dp)  正方形
    private static final int ID_H_1x4 = 1996955629;   // 224px
    private static final int ID_H_2x2 = 1996955627;   // 528px
    private static final int ID_W_1x4 = 1996955630;   // 1136px
    private static final int ID_W_2x2 = 1996955628;   // 528px

    private static int sRowH4;
    private static int sRowH2;
    private static int sCellW4;
    private static int sCellW2;

    // ══════════════════════════════════════════════════════════
    // 实机实测校准（2026-12-09，/sdcard/tile_size_diag.txt）
    // ══════════════════════════════════════════════════════════
    //  系统 dimen 值与磁贴实际 bgShape 对比：
    //    规格      dimen       实测        差
    //    2x2      528x528    553x562    +25 / +34
    //    4x1     1136x224   1161x216    +25 /  -8
    //
    //  说明系统在渲染时对磁贴做了额外的尺寸修正，
    //  不是简单的统一 padding。与其猜规则，不如直接用实测值。
    //  这样二级菜单的格子与一级菜单里同类磁贴**像素级一致**。
    // ══════════════════════════════════════════════════════════
    // ⚠ 占位矩形必须 >= 磁贴实际 bgShape，否则圆角会被裁切。
    //   实测（2026-12-09）：系统磁贴 bgShape 为
    //     SIZE_2x2 → 553x562
    //     SIZE_1x4 → 1161x216
    //   此前占位给的是 dimen 值 528x528 / 1136x224，
    //   宽度少 25px、2x2 高度少 34px → 圆角被切平。
    //   这里改为**实测值**，占位与磁贴严格一致。
    private static final int REAL_W_2x2 = 553;
    private static final int REAL_H_2x2 = 562;
    private static final int REAL_W_4x1 = 1161;
    private static final int REAL_H_4x1 = 216;

    /** 4x1 行高（系统值优先）。 */
    static int rowHeightWide(Context ctx) {
        init(ctx);
        return sRowH4;
    }

    /** 2x2 行高（系统值优先）。 */
    static int rowHeightSquare(Context ctx) {
        init(ctx);
        return sRowH2;
    }

    private static int dimen(Resources res, int id, int def) {
        try {
            int v = res.getDimensionPixelSize(id);
            return v > 0 ? v : def;
        } catch (Throwable t) {
            return def;
        }
    }

    /** 4x1 通栏宽度（1136px 系统值）。 */
    static int cellWidthWide(Context ctx) {
        init(ctx);
        return sCellW4;
    }

    /** 2x2 单格宽度（528px 系统值）。 */
    static int cellWidthSquare(Context ctx) {
        init(ctx);
        return sCellW2;
    }

    /** 二级菜单内容板圆角：与系统 2x2 磁贴圆角同源（132dp 方块的 1/4）。 */
    static int panelRadius(Context ctx) {
        init(ctx);
        return Math.round(sRowH2 * 0.18f);
    }

    static int tileGap(Context ctx) {
        init(ctx);
        return sTileGap;
    }

    static int padH(Context ctx) {
        init(ctx);
        return sPadH;
    }

    static int padV(Context ctx) {
        init(ctx);
        return sPadV;
    }

    static int iconBox(Context ctx) {
        init(ctx);
        return sIconBox;
    }
}

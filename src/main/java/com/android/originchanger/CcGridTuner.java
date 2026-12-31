package com.android.originchanger;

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
 *   普通态 VivoQSContainerAdapter$GridViewHolder  -> getFixedDimensionPixelOffset(0x77071f88)
 *   编辑态 VivoQSConnectGroupEditView$GridAdapter -> getFixedDimensionPixelSize  (0x77071f88)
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

    static final int RES_GRID_H_SPACING    = 0x77071f86;
    static final int RES_GRID_V_SPACING    = 0x77071f88;
    /**
     * 下半 4 列圆格（GridViewHolder / 嵌套 SpringGridLayoutManager）的额外行距。
     * 真机 jadx 实证：GridSpacingItemDecoration.outRect.top =
     *   vivo_super_qs_grid_no_label_row_extra_spacing(32) + vivo_super_qs_grid_vertical_spacing(24) = 56
     * 而格子自身高 = 部件 246 + grid_vertical_spacing 24 = 270
     * ⇒ 行 stride 326，可见间距 24 + 56 = 80（上半改 flow_row_spacing 对它无效）。
     * 目标可见间距 56 ⇒ 把本值 8dp(32px) 降到 2dp(8px)：
     *   outRect.top = 8 + 24 = 32，stride = 270 + 32 = 302，可见间距 = 24 + 32 = 56。
     */
    static final int RES_GRID_NO_LABEL_EXTRA = 0x77071f87;
    static final int RES_GRID_INSET_BOTTOM = 0x77071f89;
    static final int RES_GRID_INSET_H      = 0x77071f8a;
    static final int RES_GRID_INSET_TOP    = 0x77071f8b;
    /**
     * vivo_super_qs_flow_row_spacing（原生 20dp = 80px）—— ★ 行距真源 ★
     *
     * VivoSuperQSContainer.initView 实证（smali L2888-2937）：
     *     rowHeight = getFixedDimensionPixelSize(0x77072017 = 1x2_height)
     *               + getFixedDimensionPixelSize(0x77071f7e = 本值)
     *     new FlowLayoutManager(rowHeight, ...) → rvFirst / rvSecond 共用
     * 同时 VivoQSContainerAdapter.onCreateViewHolder 用它算格子 padding：
     *     setPadding(rowSpacing/2, rowSpacing/2, rowSpacing/2, rowSpacing/2)
     *
     * ⇒ 格子高 = 1x2 部件高 + 本值；可见行间距 = 本值。
     *   本值 20dp(80px) → 格子 248+80=328，可见间距 80。
     *   目标可见间距 56px(14dp) → 本值改 14dp ⇒ 格子 248+56=304，
     *   padding 自动变 28（无需另设），可见间距 56，与参考图一致。
     *   改 View 的 padding 无效（行高来自 LayoutManager，与 padding 无关，
     *   ui3 pad40 与 ui6/ui9 pad28 的格子高都是 328 已实证）。
     */
    /**
     * ★ 2026-12-26 真机实测改正：**0x77071f7e**，不是 0x77071f7e。
     *
     * 证据（gridtuner.dimens.mark + gridtuner.qsutils.mark 同一次开机）：
     *   dimens :  1996955511  com.vivo.systemuiplugin:dimen/
     *                         vivo_super_qs_flow_row_spacing = 80
     *   qsutils:  getFixedDimensionPixelSize 0x77071f7e orig=80 out=80
     *             getFixedDimensionPixelOffset 0x77071f7e orig=80 out=80
     *   flowlm :  first firstLayoutManager cellHeight=328 (=80+248) ← 改之前
     *             first firstLayoutManager cellHeight=304 (=80+248-24)
     * 1996955511 = 0x77071f7e ⇒ 行距真源就是这个 ID。
     * 旧值 0x77071f7e 是另一版插件 APK 的编号，读不到，所以前几轮
     * 「把行距改成 14dp」几何完全没变。
     *
     * 同时确认：vivo_super_qs_flow_child_spacing = 1996955510 = 0x77071f7d
     * （也是 80，属于部件内部留白，本文件不动它）。
     */
    static final int RES_FLOW_ROW_SPACING  = 0x77071f7e;
    /** 滑条图标距胶囊底部的 margin（原生 11.4dp） */
    static final int RES_SEEKBAR_ICON_MARGIN = 0x77071dde;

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
    static final int RES_TILE_2X1_W = 0x7707201c;
    /** SIZE_2x1 高（原生 132dp = 528px） */
    static final int RES_TILE_2X1_H = 0x7707201b;
    /** SIZE_1x1 宽（原生 56dp）—— 普通磁贴 */
    static final int RES_TILE_1X1_W = 0x77072016;
    /** SIZE_1x1 高（原生 74dp） */
    static final int RES_TILE_1X1_H = 0x77072011;
    /** SIZE_2x2 宽（原生 132dp）—— 大卡/媒体卡 */
    static final int RES_TILE_2X2_W = 0x7707201e;
    /** SIZE_2x2 高（原生 132dp） */
    static final int RES_TILE_2X2_H = 0x7707201d;
    /** SIZE_1x2 宽（原生 132dp） */
    static final int RES_TILE_1X2_W = 0x7707201a;
    /** SIZE_1x2 高（原生 56dp） */
    static final int RES_TILE_1X2_H = 0x77072017;

    // ── 二级菜单滑条（长按滑条弹出的详情面板）─────────────────────
    //
    // 实测：seekbar_container = 440x1200 px = 110x300 dp
    // 布局 vivo_brightness_tile_detail_layout_merge.xml:
    //   VivoQsBrightnessDetailSeekBar
    //     layout_width  = vivo_qs_brightness_detail_seekbar_width  = 110dp
    //     layout_height = vivo_qs_brightness_detail_seekbar_height = 300dp
    // 所以 XML 的 110x300 是生效值。
    //
    // 另有两个资源在代码里被用于覆盖（VivoQsBrightnessDetail L2162-2192）：
    //   0x77071cc3 vivo_qs_brightness_detail_width_combine  = 300dp
    //   0x77071cba vivo_qs_brightness_detail_height_combine = 100dp
    // 这两个可能是横屏/其他分支使用，一并登记便于排查。

    /** 二级菜单滑条宽（110dp） */
    static final int RES_DETAIL_SB_W = 0x77071ce8;
    /** 二级菜单滑条高（300dp） */
    static final int RES_DETAIL_SB_H = 0x77071ce7;
    /** 详情 combine 宽（300dp） */
    static final int RES_DETAIL_CW = 0x77071cee;
    /** 详情 combine 高（100dp） */
    static final int RES_DETAIL_CH = 0x77071ce5;

    /**
     * 二级菜单滑条尺寸（dp）。
     *
     * 原生：110dp 宽 × 300dp 高（竖向）
     * 目标：保持主界面滑条的宽度基准 62.3dp，
     *       高度按 iOS 竖向滑条比例 140dp（与主界面一致）
     *
     * 这样主界面和二级菜单的滑条宽度一致，视觉连贯。
     */
    // ⚠ 2026-12-07 改回原生 110dp：用户反馈「滑动亮度条后，控制中心消失、
    //   只剩亮度条，此时亮度条相对主面板那条偏右」。
    //
    //   根因：原来设成 133.5dp（+21% 宽），但滑条的定位是**左对齐**的，
    //   加宽的 23.5dp 全部向右侧溢出 → 看起来就是右偏。
    //   实测原生 110dp 时是居中的。
    //
    //   若要再改宽，必须同时修正居中（改完宽度后补偿 margin/translation）。
    private static final float DETAIL_SB_W_DP = 110.0f;   // 原生值
    private static final float DETAIL_SB_H_DP = 300.0f;   // 保持二级菜单原长度
    /** combine 分支同样处理 */
    private static final float DETAIL_C_H_DP = 300.0f;

    // ── 尺寸体系（静态分析实证，2026-12-05）────────────────────────────
    //
    // vivo 的磁贴宽度遵循统一公式：
    //     width(n) = n * 56 + (n-1) * 20        （n = 跨越的列数）
    // 验证：
    //     n=1:  56                                  -> 1x1 / 2x1 宽
    //     n=2:  56*2 + 20 = 132                     -> 2x2 / 1x2 宽
    //     n=4:  56*4 + 20*3 = 284                   -> 4x1 / 4x2 宽
    // 高度同理（行方向），1 行 = 56，2 行 = 132。
    //
    // 这里的 20 与 vivo_super_qs_grid_horizontal_spacing(20dp) 一致；
    // 注意它**不是** grid_vertical_spacing(6dp) —— 所以改垂直间距不会影响磁贴尺寸。
    //
    // iOS 26 同构公式（实测反推，误差 0.0px）：
    //     列宽 68pt，列间距 15pt
    //     4 列 + 3 间距 + 2 边距 38pt = 393pt  ✓
    //
    // 按占屏比例把 iOS 换算到 vivo 360dp：
    //     列宽 68/393 = 17.30%  ->  62.3dp
    //     间距 15/393 =  3.82%  ->  13.7dp
    // 于是 vivo 的新公式应为：
    //     width(n) = n * 62.3 + (n-1) * 13.7
    //     n=1:  62.3    n=2: 138.3    n=4: 290.4

    /** 列宽（dp）：iOS 68pt 占屏 17.30% -> 62.3dp */
    // 2026-12-26 改为参考图实测值：参考图 1380x3036 -> 1440x3168（x24/23）
    //   列宽 236px(1380) -> 246.3px(1440) = 61.6dp
    //   校验 4*61.6 + 3*14.6 + 2*35.0 = 246.4+43.8+70 = 360.2dp ✓
    private static final float COL_W_DP = 61.6f;

    /** 列间距（dp）：iOS 15pt 占屏 3.82% -> 13.7dp */
    // 参考图实测 56px(1380) -> 58.4px(1440) = 14.6dp（两个 2x2 之间的间距）
    private static final float COL_GAP_DP = 14.6f;

    /** 单列宽 n 列的部件宽度 */
    private static float spanWidthDp(int n) {
        return n * COL_W_DP + (n - 1) * COL_GAP_DP;
    }

    /**
     * 滑条宽度（dp）。= 1 列 = 62.3dp。
     * iOS 66.0... 实测 204px/1179 = 17.30%，vivo 1440*0.1730 = 249px = 62.3dp。
     */
    private static final float TILE_2X1_W_DP = spanWidthDp(1);

    /**
     * 滑条高度（dp）。原生 132dp。
     * iOS 452px/2556 = 17.68%，vivo 3168*0.1768 = 560px = 140.0dp。
     */
    // 参考图实测：滑条 y 1087..1638 = 552px(1440) = 138dp
    //   必须精确等于「2 行 + 1 个行间距」：2*62.1 + 14 = 138.2dp
    //   否则 2 行高部件与其占位格子不等高，会与下方行错位。
    private static final float TILE_2X1_H_DP = 138.2f;

    /** 磁贴宽（dp）= 1 列 */
    private static final float TILE_1X1_W_DP = spanWidthDp(1);

    /**
     * 磁贴高（dp）。原生 74dp。
     *
     * iOS 的 1x1 磁贴是正圆 68x68pt（宽高比 1.000），
     * vivo 原生是 56x74dp（宽高比 0.757，偏高）。
     * 要和 iOS 一致的形状，高度应与宽度相等 = 62.3dp。
     * 但 vivo 磁贴内含文字标签，压到 62.3 会挤。
     * 这里取 iOS 的占屏高比例：68/852 = 7.98% -> 792*0.0798 = 63.2dp。
     */
    // 参考图实测：圆格 248px(1440) = 62.1dp，与列宽 61.6dp 基本相等（近似正圆）
    private static final float TILE_1X1_H_DP = 62.1f;

    /**
     * 2x2 卡宽（dp）= 2 列 + 1 间距 = 138.3dp。
     *
     * 【重要】媒体卡（VivoQsMixMusicContainer）继承 ResizableContainerView，
     * 尺寸走 supportSizes -> FlowItemResizeSizeResolver.resolve() -> columnWidthPx 算式，
     * **不读这个资源**。资源值只在 columnWidthPx <= 0 的 else 分支才用到，运行时不会发生。
     * 所以改这个值对媒体卡无效，ENABLE_TILE_2X2 保持关闭。
     * 要改媒体卡需改 QSPanelGridConfig.columnWidthPx（需设备验证）。
     */
    private static final float TILE_2X2_W_DP = spanWidthDp(2);

    /** 2x2 卡高（dp）：iOS 453px/2556 = 17.72% -> 140.4dp。同上，媒体卡不读此项。 */
    // 参考图实测：2x2 卡 y 480..1031 = 552px(1440) = 138dp
    //   同 TILE_2X1_H_DP：= 2*62.1 + 14 = 138.2dp，与 2 行格子等高
    private static final float TILE_2X2_H_DP = 138.2f;

    /** 1x2 宽（dp）= 2 列 = 138.3dp */
    private static final float TILE_1X2_W_DP = spanWidthDp(2);

    /**
     * 1x2 高（dp）。原生 56dp -> 62.0dp。
     *
     * 【修正】此前写成 33.8dp，基于错误的 iOS 假设（把 109px 当胶囊高）。
     * 从放大 2 倍图实测 Focus 胶囊：上 1184、下 1384，高 200px = 66.7pt。
     * 占屏高 200/2556 = 7.82% -> 792 * 0.0782 = 62.0dp。
     */
    private static final float TILE_1X2_H_DP = 62.0f;
    // 参考图实测：专注模式胶囊 248px(1440) = 62.1dp，与圆格同高

    // ── 4x1 媒体卡 ─────────────────────────────────────────────────
    // 媒体卡（Not Playing 那条）在 vivo 是 SIZE_4x1？不——实测它走 SIZE_2x2。
    // 但 iOS 里媒体卡是横贯全宽的 4x1 条，vivo 是 2x2 方卡，形态不同。
    // 这里保留 SIZE_4x1 资源支持，供其他 4 列宽部件使用。

    /** SIZE_4x1 宽（原生 284dp） */
    static final int RES_TILE_4X1_W = 0x77072020;
    /** SIZE_4x1 高（原生 56dp） */
    static final int RES_TILE_4X1_H = 0x7707201f;

    /**
     * 4x1 宽（dp）= 4 列 + 3 间距 = 290.3dp。
     * iOS 媒体卡实测 954px = 80.92% 屏宽 -> 360*0.8092 = 291.3dp，差 1dp。
     */
    private static final float TILE_4X1_W_DP = spanWidthDp(4);

    /**
     * 4x1 高（dp）。原生 56dp。iOS 媒体卡实测 174px = 6.81% 屏高
     * -> 792*0.0681 = 53.9dp。
     */
    // 参考图实测：媒体条 y 1695..1943 = 248px(1440) = 62.1dp（占满 1 整行）
    private static final float TILE_4X1_H_DP = 62.1f;

    // ── 连接卡内 4 个小磁贴 ────────────────────────────────────────
    //
    // 连接卡（connect_group -> SIZE_2x2）内部是 2x2 排列的 4 个小磁贴。
    // 尺寸走路径 A（VivoSuperQSGroupItemTileViewImpl$$ExternalSyntheticLambda1
    //   -> QsUtils.getFixedDimensionPixelSize），可直接拦截。
    //
    // 比例依据：
    //   iOS 2x2 卡 453px，内部小圆直径 204px -> 小圆/大卡 = 0.450
    //   vivo 原生  132dp，内部磁贴 46dp     -> 小磁贴/大卡 = 0.348
    //   要让干扰接近 iOS：138.3 * 0.450 = 62.3dp（放大 1.354 倍）
    //
    //   校验：62.3dp 恰等于列宽，符合 iOS「小圆直径 = 列宽」的设计。
    //   布局：2*62.3 + 13.7 = 138.3dp = 卡宽，其中 13.7dp 正好是列间距。
    //
    // 编辑态（ConnectGroupEditViewModel / DragManager）用同一常量，
    // 所以普通态和编辑态会一起变，不会跳变。

    /** 连接卡内磁贴 宽（原生 46dp） */
    static final int RES_CG_ITEM_W = 0x7707200f;
    /** 连接卡内磁贴 高（原生 46dp） */
    static final int RES_CG_ITEM_H = 0x7707200e;
    /** 带描述时的图标宽（原生 26dp） */
    static final int RES_CG_DESC_ICON_W = 0x77072010;
    /** 描述图标上边距（原生 6dp） */
    static final int RES_CG_DESC_ICON_MT = 0x77071ff2;
    /** 描述文字上边距（原生 29dp） */
    static final int RES_CG_DESC_TEXT_MT = 0x77071ff3;
    /** 描述文字最大宽（原生 34dp） */
    static final int RES_CG_DESC_TEXT_MAXW = 0x77071ff4;

    /**
     * 连接卡内磁贴尺寸（dp）。原生 46dp -> 50.8dp（放大 1.103 倍）。
     *
     * 【修正记录】此前误用 204px 当作 iOS 卡内小圆直径 —— 那是底部独立 1x1
     * 磁贴的尺寸，不是卡内小圆。据此算出比例 0.450、目标 62.3dp，偏大 11.5dp。
     *
     * 从放大图实测 iOS 连接卡内的小圆：
     *   蓝色 Wi-Fi 圆 162.5px、灰色飞行圆 170px，平均 166.2px = 55.4pt
     *   比例 = 166.2 / 453 = 0.367
     * vivo 卡宽 138.3dp × 0.367 = 50.8dp
     */
    private static final float CG_SCALE = 50.8f / 46f;   // 1.103
    private static final float CG_ITEM_W_DP = 50.8f;
    private static final float CG_ITEM_H_DP = 50.8f;
    /** 内部件按同一比例放大 */
    private static final float CG_DESC_ICON_W_DP = 26f * CG_SCALE;
    private static final float CG_DESC_ICON_MT_DP = 6f * CG_SCALE;
    private static final float CG_DESC_TEXT_MT_DP = 29f * CG_SCALE;
    private static final float CG_DESC_TEXT_MAXW_DP = 34f * CG_SCALE;

    /**
     * 是否启用部件尺寸调整。
     * 分批验证：滑条已验证通过，其余待设备确认后再打开。
     *
     * 注意 ENABLE_TILE_2X2 即使打开也无效 —— 媒体卡走 QSPanelGridConfig 算式，
     * 不读 SIZE_2x2 的资源值（详见 docs/OriginChanger-布局总控体系.md 第九节）。
     */
    private static final boolean ENABLE_TILE_1X1 = true;
    private static final boolean ENABLE_TILE_2X2 = true;    // 对连接卡有效（路径A），媒体卡无效（路径B）
    private static final boolean ENABLE_TILE_1X2 = true;
    private static final boolean ENABLE_DETAIL_SLIDER = false;   // 全量 Resources hook 风险太大，已停用
    private static final boolean ENABLE_TILE_4X1 = true;
    private static final boolean ENABLE_TILE_2X1 = true;
    private static final boolean ENABLE_CG_ITEM = true;

    /** 目标磁贴间隔（原生 6dp -> 10dp） */
    private static final float GRID_SPACING_DP = 6f;   // 原生 6dp（不调）

    /** 目标横向间距（原生 20dp）—— 不调，改它会让 4 列排不下 */
    // 注意：它不是纵向行距来源（真正来源是 RES_FLOW_ROW_SPACING，见上）。
    // 改这个值前后列间距均为 58px，纵向纹丝不动 —— 保持原生 20dp。
    private static final float GRID_H_SPACING_DP = 20f;

    /**
     * flow_row_spacing 的目标值：14dp = 56px（参考图 ref_cc.jpg 的可见间距）。
     *
     * 原生 20dp = 80px，所以：
     *   1 行格 / 4×1 行卡 : 248 + 80 = 328  →  248 + 56 = 304
     *   2 行卡            : 2×328  = 656  →  2×304  = 608
     *   可见上下间距      : 80           →  56   ✓ 与参考图一致
     * FlowLayoutManager.cellHeight 与部件自身高都从这里派生，
     * 一个值同时修好格子高和可见间距。
     */
    private static final float FLOW_ROW_SPACING_DP = 14f;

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
            hookResourcesDimens(xposed, sink);
            sink.log(Log.INFO, TAG, "CcGridTuner installed, hooked=" + hooked
                    + " spacing=" + GRID_SPACING_DP + "dp"
                    + (PASSTHROUGH ? " [passthrough]" : ""));
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "CcGridTuner install skip: " + t);
        }
    }

    /**
     * 拦截 Resources 的 dimen 读取，用于布局 XML 里直接写 @dimen 的部件。
     *
     * QsUtils.getFixedDimensionPixelSize 只覆盖代码里主动调用的情况；
     * 二级菜单滑条在布局里直接写
     *   layout_width="@dimen/vivo_qs_brightness_detail_seekbar_width"
     * 由 LayoutInflater 解析，走的正是 Resources.getDimensionPixelSize，
     * 所以必须在这一层拦。
     *
     * 安全措施：只处理登记过的 id，其余原样放行；异常一律吞掉不影响系统。
     */
    private static void hookResourcesDimens(final XposedInterface xposed,
                                            final CcBigCardCorner.LogSink sink) {
        try {
            Class<?> res = android.content.res.Resources.class;
            final Method m = res.getDeclaredMethod("getDimensionPixelSize", int.class);
            m.setAccessible(true);
            xposed.hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object base = chain.proceed();
                    try {
                        Object arg = chain.getArg(0);
                        if (!(arg instanceof Integer)) return base;
                        int id = (Integer) arg;
                        int orig = (base instanceof Integer) ? (Integer) base : 0;
                        // 2026-12-31 重新适配：插件 APK 一升级，0x77xxxxxx 动态资源 ID 会整体漂移。
                        // 名字通路（leafOf→leafToResId）是唯一抗漂移的路径，但 sPluginRes 原来只在
                        // DIMEN_DUMP_ON 里登记 → 平时恒为 null，名字通路形同虚设。
                        // 现在无条件登记插件自己的 Resources（代价极小），让名字通路始终可用。
                        if (sPluginRes == null) {
                            Object self0 = chain.getThisObject();
                            if (self0 instanceof android.content.res.Resources) {
                                try {
                                    android.content.res.Resources rr0 =
                                            (android.content.res.Resources) self0;
                                    if ("com.vivo.systemuiplugin".equals(
                                            rr0.getResourcePackageName(id))) {
                                        sPluginRes = rr0;
                                    }
                                } catch (Throwable ignored) {
                                }
                            }
                        }
                        // 诊断：记录 dimen 的 ID / 名字 / 值。
                        // 2026-12-12 系统更新后 0x77xxxxxx 这些动态资源 ID 可能整体变了，
                        // 而 tunedPx() 全靠 ID 匹配 → 放大静默失效。先 dump 出真名再改。
                        if (DIMEN_DUMP_ON) {
                            Object self = chain.getThisObject();
                            if (self instanceof android.content.res.Resources) {
                                android.content.res.Resources rr =
                                        (android.content.res.Resources) self;
                                // 只登记插件自己的 Resources（系统/SystemUI 的实例
                                // 对插件 id 调 getResourceName 会抛异常）
                                try {
                                    if (sPluginRes == null
                                            && "com.vivo.systemuiplugin".equals(
                                                    rr.getResourcePackageName(id))) {
                                        sPluginRes = rr;
                                    }
                                } catch (Throwable ignored) {
                                }
                                dumpDimen(rr, id, orig);
                            }
                        }
                        if (!ENABLE_DETAIL_SLIDER) return base;
                        int want = tunedPx(id, orig);
                        if (want != orig) return want;
                    } catch (Throwable t) {
                        Safety.fail("resources-dimen", t);
                    }
                    return base;
                }
            });
            sink.log(Log.INFO, TAG, "Resources.getDimensionPixelSize hooked (detail slider)");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "Resources dimen hook skip: " + t);
        }
    }

    /** 打开 dimen dump（2026-12-12 排查放大失效用）。排查完成，已关闭。 */
    /** 已关闭：避免每次调 dimen 都写 gridtuner.*.mark（文件曾长到 584KB）。 */
    private static final boolean DIMEN_DUMP_ON = false;

    /**
     * 资源名反查（leafToResId）总开关。
     *
     * ⚠ 必须保持 true：
     *   真机上命中的正是这条名字通路。例如 tile_size_1x2_height 真机读到 224px，
     *   经 leafOf→leafToResId→RES_TILE_1X2_H 被调成 248px
     *   （flowspacing.mark 里的 "tile1x2H 224->248" 就是它），
     *   1×1 / 4×1 部件高 248、2 行媒体卡 553 都是这么来的。
     *
     *   本文件里的 RES_TILE_* / RES_GRID_* 数字常量确实与本地
     *   plugin_res.txt 错位（那份 dump 可能对应旧版插件 APK），
     *   所以数字 ID 只当兜底；名字表才是权威通路。
     */
    private static final boolean NAME_MAP_ON = true;

    private static final java.util.Set<Integer> DIMEN_SEEN =
            java.util.Collections.synchronizedSet(new java.util.LinkedHashSet<Integer>());

    /** 把「资源 ID → 资源名 → 像素值」写进落盘文件，每个 ID 只写一次，上限 500 条。 */
    private static void dumpDimen(android.content.res.Resources r, int id, int px) {
        if (DIMEN_SEEN.size() >= 500) return;
        if (!DIMEN_SEEN.add(id)) return;
        try {
            String nm = r.getResourceName(id);
            appendMark("dimens", id + "  " + nm + "  = " + px + "\n");
        } catch (Throwable t) {
            // 不是这个 Resources 的 id，忽略
        }
    }

    /** QsUtils 系方法的入参/出参落盘（每对 (方法,ID) 只写一次，上限 300）。 */
    private static final java.util.Set<String> QS_SEEN =
            java.util.Collections.synchronizedSet(
                    new java.util.LinkedHashSet<String>());

    private static void dumpQs(String name, int resId, int orig, int out) {
        if (QS_SEEN.size() >= 300) return;
        String k = name + ":" + resId;
        if (!QS_SEEN.add(k)) return;
        appendMark("qsutils", name + " 0x" + Integer.toHexString(resId)
                + "  orig=" + orig + " out=" + out + "\n");
    }

    private static void appendMark(String suffix, String text) {
        try {
            java.io.File dir = new java.io.File(
                    "/data/user_de/0/com.android.systemui/originchanger/");
            if (!dir.exists()) dir.mkdirs();
            java.io.FileOutputStream fo = new java.io.FileOutputStream(
                    new java.io.File(dir, "gridtuner." + suffix + ".mark"), true);
            try {
                fo.write(text.getBytes("UTF-8"));
            } finally {
                fo.close();
            }
        } catch (Throwable ignored) {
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
                        if (DIMEN_DUMP_ON) dumpQs(name, resId, orig, out);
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
            case RES_GRID_NO_LABEL_EXTRA: return "grid_no_label_row_extra_spacing";
            case RES_FLOW_ROW_SPACING: return "flow_row_spacing";
            case RES_GRID_INSET_BOTTOM: return "grid_inset_bottom";
            case RES_GRID_INSET_H: return "grid_inset_h";
            case RES_GRID_INSET_TOP: return "grid_inset_top";
            case RES_SEEKBAR_ICON_MARGIN: return "seekbar_icon_margin";
            case RES_TILE_2X1_W: return "tile_2x1_width";
            case RES_TILE_2X1_H: return "tile_2x1_height";
            case RES_TILE_1X1_W: return "tile_1x1_width";
            case RES_TILE_1X1_H: return "tile_1x1_height";
            case RES_TILE_2X2_W: return "tile_2x2_width";
            case RES_TILE_2X2_H: return "tile_2x2_height";
            case RES_TILE_1X2_W: return "tile_1x2_width";
            case RES_TILE_1X2_H: return "tile_1x2_height";
            case RES_DETAIL_SB_W: return "detail_sb_width";
            case RES_DETAIL_SB_H: return "detail_sb_height";
            case RES_DETAIL_CW: return "detail_combine_width";
            case RES_DETAIL_CH: return "detail_combine_height";
            case RES_TILE_4X1_W: return "tile_4x1_width";
            case RES_TILE_4X1_H: return "tile_4x1_height";
            case RES_CG_ITEM_W: return "connect_item_width";
            case RES_CG_ITEM_H: return "connect_item_height";
            case RES_CG_DESC_ICON_W: return "connect_desc_icon_w";
            case RES_CG_DESC_ICON_MT: return "connect_desc_icon_mt";
            case RES_CG_DESC_TEXT_MT: return "connect_desc_text_mt";
            case RES_CG_DESC_TEXT_MAXW: return "connect_desc_text_maxw";
            default: return null;
        }
    }

    /** 由原生像素值反推 density，再换算成目标 dp。 */
    private static int scaleTo(int origPx, float nativeDp, float targetDp) {
        float density = origPx / nativeDp;
        if (density < 0.5f || density > 8f) return origPx;
        return Math.round(targetDp * density);
    }

    /**
     * 动态资源 ID → 常量 的「按名字」桥接。
     *
     * ⚠ 2026-12-12 系统更新（CP2A.260605.016_V000L1）之后，
     *   vivo 的 0x77xxxxxx 动态资源 ID **整体位移**（例如
     *   vivo_super_qs_tile_size_2x1_width 由 0x77071fea 变成 0x7707201c），
     *   而 tunedPx 原来全靠数字 ID 匹配 → 一个都匹配不上 →
     *   底下磁贴和其他组件的放大**静默失效**（用户报告「放大效果全丢了」）。
     *
     * 资源名是稳定的，所以这里把名字映射回常量，主逻辑保持不变；
     * 数字 ID 已同步到新版，作为 nameOf() 不可用时的兜底。
     */
    private static int leafToResId(String leaf) {
        switch (leaf) {
            case "vivo_super_qs_grid_horizontal_spacing": return RES_GRID_H_SPACING;
            case "vivo_super_qs_grid_vertical_spacing": return RES_GRID_V_SPACING;
            case "vivo_super_qs_grid_no_label_row_extra_spacing": return RES_GRID_NO_LABEL_EXTRA;
            case "vivo_super_qs_flow_row_spacing": return RES_FLOW_ROW_SPACING;
            case "vivo_super_qs_grid_wrapper_inset_bottom": return RES_GRID_INSET_BOTTOM;
            case "vivo_super_qs_grid_wrapper_inset_h": return RES_GRID_INSET_H;
            case "vivo_super_qs_grid_wrapper_inset_top": return RES_GRID_INSET_TOP;
            case "vivo_qs_seekbar_icon_margin": return RES_SEEKBAR_ICON_MARGIN;
            case "vivo_super_qs_tile_size_2x1_width": return RES_TILE_2X1_W;
            case "vivo_super_qs_tile_size_2x1_height": return RES_TILE_2X1_H;
            case "vivo_super_qs_tile_size_1x1_width": return RES_TILE_1X1_W;
            case "vivo_super_qs_tile_size_1x1_height": return RES_TILE_1X1_H;
            case "vivo_super_qs_tile_size_2x2_width": return RES_TILE_2X2_W;
            case "vivo_super_qs_tile_size_2x2_height": return RES_TILE_2X2_H;
            case "vivo_super_qs_tile_size_1x2_width": return RES_TILE_1X2_W;
            case "vivo_super_qs_tile_size_1x2_height": return RES_TILE_1X2_H;
            case "vivo_qs_brightness_detail_seekbar_width": return RES_DETAIL_SB_W;
            case "vivo_qs_brightness_detail_seekbar_height": return RES_DETAIL_SB_H;
            case "vivo_qs_brightness_detail_width_combine": return RES_DETAIL_CW;
            case "vivo_qs_brightness_detail_height_combine": return RES_DETAIL_CH;
            case "vivo_super_qs_tile_size_4x1_width": return RES_TILE_4X1_W;
            case "vivo_super_qs_tile_size_4x1_height": return RES_TILE_4X1_H;
            case "vivo_super_qs_tile_size_1x1_connect_group_item_width": return RES_CG_ITEM_W;
            case "vivo_super_qs_tile_size_1x1_connect_group_item_height": return RES_CG_ITEM_H;
            case "vivo_super_qs_tile_size_1x1_connect_group_item_with_desc_icon_width": return RES_CG_DESC_ICON_W;
            case "vivo_super_qs_tile_desc_icon_margin_top": return RES_CG_DESC_ICON_MT;
            case "vivo_super_qs_tile_desc_text_margin_top": return RES_CG_DESC_TEXT_MT;
            case "vivo_super_qs_tile_desc_text_max_width": return RES_CG_DESC_TEXT_MAXW;
            default: return 0;
        }
    }

    /** 插件 Resources 实例（用于把 id 反查成名字），只认 com.vivo.systemuiplugin。 */
    private static volatile android.content.res.Resources sPluginRes;

    private static String leafOf(int resId) {
        android.content.res.Resources r = sPluginRes;
        if (r == null) return null;
        try {
            String n = r.getResourceName(resId);
            int slash = n.lastIndexOf('/');
            return slash >= 0 ? n.substring(slash + 1) : n;
        } catch (Throwable t) {
            return null;
        }
    }

    private static int tunedPx(int resId, int origPx) {
        if (NAME_MAP_ON) {
            String leaf = leafOf(resId);
            if (leaf != null) {
                int mapped = leafToResId(leaf);
                if (mapped != 0) return tunedById(mapped, origPx);
            }
        }
        return tunedById(resId, origPx);
    }

    private static int tunedById(int resId, int origPx) {
        float density;
        // ── 部件尺寸（TileSizeEnum 资源）──────────────────────────────
        // 原生值见 vivo 的尺寸公式 width(n) = n*56 + (n-1)*20：
        //   1x1/2x1 宽 56，2x1 高 132，1x2 宽 132 高 56，2x2 132x132
        if (resId == RES_TILE_2X1_W) {
            if (!ENABLE_TILE_2X1) return origPx;
            return scaleTo(origPx, 56f, TILE_2X1_W_DP);
        }
        if (resId == RES_TILE_2X1_H) {
            if (!ENABLE_TILE_2X1) return origPx;
            return scaleTo(origPx, 132f, TILE_2X1_H_DP);
        }
        if (resId == RES_TILE_1X1_W) {
            if (!ENABLE_TILE_1X1) return origPx;
            return scaleTo(origPx, 56f, TILE_1X1_W_DP);
        }
        if (resId == RES_TILE_1X1_H) {
            if (!ENABLE_TILE_1X1) return origPx;
            return scaleTo(origPx, 74f, TILE_1X1_H_DP);
        }
        if (resId == RES_TILE_2X2_W) {
            if (!ENABLE_TILE_2X2) return origPx;
            return scaleTo(origPx, 132f, TILE_2X2_W_DP);
        }
        if (resId == RES_TILE_2X2_H) {
            if (!ENABLE_TILE_2X2) return origPx;
            return scaleTo(origPx, 132f, TILE_2X2_H_DP);
        }
        if (resId == RES_TILE_1X2_W) {
            if (!ENABLE_TILE_1X2) return origPx;
            return scaleTo(origPx, 132f, TILE_1X2_W_DP);
        }
        if (resId == RES_TILE_1X2_H) {
            if (!ENABLE_TILE_1X2) return origPx;
            int out = scaleTo(origPx, 56f, TILE_1X2_H_DP);
            CcFlowProbe.append("flowspacing.mark", "tile1x2H " + origPx + "->" + out + "\n");
            return out;
        }
        // 二级菜单滑条（长按滑条弹出的详情面板）
        // 原生 110dp 宽 x 300dp 高（竖向大滑条）
        // 主界面滑条已是 62.3dp 宽，这里也用同一宽度基准
        if (resId == RES_DETAIL_SB_W) {
            if (!ENABLE_DETAIL_SLIDER) return origPx;
            return scaleTo(origPx, 110f, DETAIL_SB_W_DP);
        }
        if (resId == RES_DETAIL_SB_H) {
            if (!ENABLE_DETAIL_SLIDER) return origPx;
            return scaleTo(origPx, 300f, DETAIL_SB_H_DP);
        }
        if (resId == RES_DETAIL_CW) {
            if (!ENABLE_DETAIL_SLIDER) return origPx;
            return scaleTo(origPx, 300f, DETAIL_SB_W_DP);
        }
        if (resId == RES_DETAIL_CH) {
            if (!ENABLE_DETAIL_SLIDER) return origPx;
            return scaleTo(origPx, 100f, DETAIL_C_H_DP);
        }
        if (resId == RES_TILE_4X1_W) {
            if (!ENABLE_TILE_4X1) return origPx;
            return scaleTo(origPx, 284f, TILE_4X1_W_DP);
        }
        if (resId == RES_TILE_4X1_H) {
            if (!ENABLE_TILE_4X1) return origPx;
            return scaleTo(origPx, 56f, TILE_4X1_H_DP);
        }
        if (resId == RES_CG_ITEM_W) {
            if (!ENABLE_CG_ITEM) return origPx;
            return scaleTo(origPx, 46f, CG_ITEM_W_DP);
        }
        if (resId == RES_CG_ITEM_H) {
            if (!ENABLE_CG_ITEM) return origPx;
            return scaleTo(origPx, 46f, CG_ITEM_H_DP);
        }
        if (resId == RES_CG_DESC_ICON_W) {
            if (!ENABLE_CG_ITEM) return origPx;
            return scaleTo(origPx, 26f, CG_DESC_ICON_W_DP);
        }
        if (resId == RES_CG_DESC_ICON_MT) {
            if (!ENABLE_CG_ITEM) return origPx;
            return scaleTo(origPx, 6f, CG_DESC_ICON_MT_DP);
        }
        if (resId == RES_CG_DESC_TEXT_MT) {
            if (!ENABLE_CG_ITEM) return origPx;
            return scaleTo(origPx, 29f, CG_DESC_TEXT_MT_DP);
        }
        if (resId == RES_CG_DESC_TEXT_MAXW) {
            if (!ENABLE_CG_ITEM) return origPx;
            return scaleTo(origPx, 34f, CG_DESC_TEXT_MAXW_DP);
        }
        if (resId == RES_GRID_V_SPACING) {
            density = origPx / 6f;          // 原生 6dp
            if (density < 0.5f || density > 8f) return origPx;
            return Math.round(GRID_SPACING_DP * density);
        }
        if (resId == RES_GRID_NO_LABEL_EXTRA) {
            // 原生 8dp=32px → 目标 2dp=8px（下半圆格可见间距 80 → 56）
            density = origPx / 8f;
            if (density < 0.5f || density > 8f) return origPx;
            return Math.round(2f * density);
        }
        if (resId == RES_FLOW_ROW_SPACING) {
            // 原生 20dp = 80px → 目标 14dp = 56px（行高 -24，可见间距 80 → 56）
            density = origPx / 20f;
            if (density < 0.5f || density > 8f) return origPx;
            int out = Math.round(FLOW_ROW_SPACING_DP * density);
            return out;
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

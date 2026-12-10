package com.android.originchanger;

import android.content.Context;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import java.util.ArrayList;
import java.util.List;

/**
 * 二级菜单覆盖层（2026-12-08 v4）—— 绝对定位网格 + 系统磁贴。
 *
 * ══════════════════════════════════════════════════════════════
 * 布局（用户指定）
 * ══════════════════════════════════════════════════════════════
 *   行0  [ 4x1 : wifi        ]                    1136 x 224
 *   行1  [ 2x2 : bluetooth ][ 2x2 : cellular ]    528x528 各
 *   行2  [ 2x2 : hotspot   ][ 2x2 : location ]    528x528 各
 *   行3  [ 4x1 : vivo_share ]                     1136 x 224
 *   行4  [ 4x1 : offline    ]                     1136 x 224
 *
 *   总高 224+528+528+224+224 + 4*gap = 1728 + 192 = 1920px
 *   屏高 3168，放得下。
 *
 * ══════════════════════════════════════════════════════════════
 * 为什么用绝对定位而不是 LinearLayout
 * ══════════════════════════════════════════════════════════════
 *  系统 VivoQSTileView 自带 onMeasure，会按自己的 mTileSizeEnum
 *  算出尺寸，和父容器的 LayoutParams 打架 → 实测重叠。
 *  用 FrameLayout + 显式 margin（绝对坐标）绕开测量协商，
 *  每个磁贴占一块自己算好的矩形，互不干扰。
 * ══════════════════════════════════════════════════════════════
 */
final class HubOverlay {

    /** 每行的 spec 列表。 */
    private static final String[][] ROWS = {
            {"wifi"},
            {"bluetooth", "cellular"},
            {"hotspot", "location"},
            {"vivo_share"},
            {"offline"},
    };
    /** 每行是不是通栏（4x1）。false = 两个 2x2 并排。 */
    private static final boolean[] WIDE_ROWS = {true, false, false, true, true};

    /**
     * 是否用 connect_group 大卡复制样式。
     *
     * false = 用 FLEX 标准磁贴（每张独立实例，不碰一级菜单）—— 当前状态
     * true  = 用 connect_group 复制（会污染一级菜单，勿开）
     */
    static final boolean USE_CONNECT_CARD = false;

    /**
     * 是否隐藏卡片里多余的圆图标。
     * B 阶段先关：用来隔离「一级菜单被打乱」的根因。
     */
    static final boolean HIDE_EXTRA_ICONS = false;

    private static ViewGroup sParent;
    private static View sRoot;

    private HubOverlay() {
    }

    private static void mark(String n) {
        try {
            CcGroupExpand.debugMarkStatic(n);
        } catch (Throwable ignored) {
        }
    }

    static boolean isShowing() {
        return sRoot != null;
    }

    static boolean show(Context ctx, ClassLoader cl, View anchor) {
        if (sRoot != null) {
            mark("huboverlay-already");
            return true;
        }
        View anchorRoot = anchor != null ? anchor.getRootView() : null;
        if (!(anchorRoot instanceof ViewGroup)) {
            mark("huboverlay-no-root");
            return false;
        }
        final Object host = NativeTiles.host(cl);
        if (host == null) {
            mark("huboverlay-no-host");
            return false;
        }
        // ══════════════════════════════════════════════════════
        // 隐藏控制中心所有部件，只留状态栏（用户明确要求）
        // ══════════════════════════════════════════════════════
        boolean hidden = QsContentHider.hide(cl, ctx, anchor);
        mark(hidden ? "huboverlay-qs-hidden" : "huboverlay-qs-hide-fail");
        // ⚠ 必须清空上次的去重记录，否则第二次打开时
        //   createTileView 会把所有 spec 当成重复而返回 null。
        NativeTiles.resetOverlaySpecs();

        final int gap = QsMetrics.tileGap(ctx);
        final int padV = QsMetrics.padV(ctx);
        final int w4 = QsMetrics.cellWidthWide(ctx);
        final int h4 = QsMetrics.rowHeightWide(ctx);
        final int w2 = QsMetrics.cellWidthSquare(ctx);
        final int h2 = QsMetrics.rowHeightSquare(ctx);
        final int screenW = ctx.getResources().getDisplayMetrics().widthPixels;

        // 总高，用于垂直居中
        int contentH = 0;
        for (int r = 0; r < ROWS.length; r++) {
            if (r > 0) contentH += gap;
            contentH += WIDE_ROWS[r] ? h4 : h2;
        }

        // ── 遮罩（点它关闭） ──────────────────────────────────
        // 2026-12-09：0x99 → 0xE0 提高不透明度，避免底层内容透出太多。
        // 再叠一层系统级模糊（API 31+ RenderEffect），营造原生玻璃感。
        // ⚠ 2026-12-09 撤销 RenderEffect：
        //   RenderEffect 作用于整个 View 子树，不只是背景 ——
        //   实测把磁贴本身也糊掉了，整屏不可读。
        //   遮罩只用半透明纯色；真磨砂要等后续用系统 WindowBlur。
        // 2026-12-09：用户反馈「部件左右边还有一层遮罩」。
        //  根因是我给 root 加了 0x40000000 全屏底色，
        //  它在左右留白区形成一条可见的灰白竖条。
        //  一级菜单部件已由 QsContentHider 真正隐藏，此处必须**完全透明**。
        FrameLayout root = new FrameLayout(ctx);
        root.setBackgroundColor(0x00000000);
        // 标记：让 ConnectGroupCopier 能识别「这是我们的 overlay」，
        // 避免误改一级菜单共享的 connect_group 实例
        root.setTag("huboverlay-root");

        // ── 内容板：绝对定位 ──────────────────────────────────
        final FrameLayout board = new FrameLayout(ctx);
        board.setClickable(true);       // 吃掉点击，不穿透到遮罩
        // 2026-12-09：给内容板一层圆角玻璃底，和系统磁贴的圆角一致
        try {
            android.graphics.drawable.GradientDrawable gd =
                    new android.graphics.drawable.GradientDrawable();
            gd.setShape(android.graphics.drawable.GradientDrawable.RECTANGLE);
            gd.setCornerRadius(QsMetrics.panelRadius(ctx));
            gd.setColor(0x00000000);     // 透明：一级已隐藏，不再叠白
            board.setBackground(gd);
            // ⚠ 不能给 board 加 padding：board 高度已经按 contentH 精确算好，
            //   加 padding 会从内部扣掉，导致最后一行（飞行模式）被裁。
            //   玻璃底板的内边距通过 contentH 本身已包含，无需额外 padding。
            mark("huboverlay-boardh-" + contentH);
        } catch (Throwable ignored) {
        }
        // ⚠ 高度必须显式给 contentH 并钉死，否则 FrameLayout 会按
        //   WRAP_CONTENT 语义收缩，导致子 View 的 topMargin 失去参照、
        //   全部挤到顶部（实测重叠的根因之一）。
        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, contentH);
        blp.gravity = Gravity.CENTER_VERTICAL;
        root.addView(board, blp);
        board.setMinimumHeight(contentH);
        mark("huboverlay-boardh-" + contentH);

        // ── 按行算矩形，先放占位 View ─────────────────────────
        final List<View> placeholders = new ArrayList<>();
        final List<String> specs = new ArrayList<>();
        final List<Boolean> wides = new ArrayList<>();

        int y = 0;
        for (int r = 0; r < ROWS.length; r++) {
            boolean wide = WIDE_ROWS[r];
            String[] row = ROWS[r];
            int rowH = wide ? h4 : h2;
            if (r > 0) y += gap;

            for (int c = 0; c < row.length; c++) {
                int cw = wide ? w4 : w2;
                int x;
                if (wide) {
                    x = (screenW - cw) / 2;
                } else if (row.length == 2) {
                    int total = w2 * 2 + gap;
                    x = (screenW - total) / 2 + c * (w2 + gap);
                } else {
                    x = (screenW - cw) / 2;
                }

                FrameLayout ph = new FrameLayout(ctx);
                FrameLayout.LayoutParams lp =
                        new FrameLayout.LayoutParams(cw, rowH);
                lp.leftMargin = x;
                lp.topMargin = y;
                board.addView(ph, lp);

                placeholders.add(ph);
                specs.add(row[c]);
                wides.add(wide);
            }
            y += rowH;
        }

        // ── 挂到控制中心窗口树 ────────────────────────────────
        ViewGroup parent = (ViewGroup) anchorRoot;
        parent.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        sParent = parent;
        sRoot = root;

        board.setAlpha(0f);
        board.setTranslationY(padV);
        board.animate().alpha(1f).translationY(0f).setDuration(200L).start();

        // ── 逐个填磁贴 ────────────────────────────────────────
        final Context fCtx = ctx;
        final ClassLoader fCl = cl;
        final Object fHost = host;
        final int total = placeholders.size();
        final int[] index = {0};
        // 2x2 连接卡的槽位轮转（0=顶 1=左下 2=右下）
        final int[] s2 = {0};

        final Runnable[] step = new Runnable[1];
        step[0] = new Runnable() {
            @Override
            public void run() {
                try {
                    if (sRoot == null) return;
                    if (index[0] >= total) {
                        mark("huboverlay-filled-" + total);
                        // 诊断数据落盘（只读观察）
                        try { TileSizeDiag.flush(); } catch (Throwable ignored) {}
                        // 报告每个磁贴的最终实测矩形，定位重叠原因
                        for (int k = 0; k < placeholders.size(); k++) {
                            View phv = placeholders.get(k);
                            mark("huboverlay-rect-" + specs.get(k)
                                    + "-" + phv.getLeft() + "," + phv.getTop()
                                    + " " + phv.getWidth() + "x" + phv.getHeight());
                        }
                        return;
                    }
                    int i = index[0]++;
                    String spec = specs.get(i);
                    FrameLayout ph = (FrameLayout) placeholders.get(i);
                    // 2026-12-09：蓝牙默认要显示成「2x2 格子里的小圆」，
                    // 而不是展开成已配对设备列表。
                    // 2x2 尺寸会让 VivoSuperQSTileViewImpl 拉出设备列表，
                    // 这里对蓝牙单独用 SIZE_1x1_VOLUME_GROUP_ITEM 这类紧凑尺寸。
                    boolean wide = wides.get(i);
                    // 2026-12-10 回退：2x2 用 FLEX 标准磁贴。
                    //   connect_group 复制方案（ConnectGroupCopier /
                    //   StandaloneConnectCard）都无法同时满足
                    //   「卡片底渲染」+「不影响一级菜单」，先回到稳定版。
                    //   蓝牙用紧凑尺寸，否则 2x2 会展开成已配对设备列表。
                    String size;
                    if ("bluetooth".equals(spec)) {
                        size = "SIZE_1x1_NO_LABEL";
                    } else {
                        size = wide ? "SIZE_1x4" : "SIZE_2x2";
                    }
                    // 把占位矩形的真实像素传进去，用于修正系统磁贴
                    // 背板尺寸（系统默认会给 1x1 的 224x296）
                    android.view.ViewGroup.LayoutParams plp =
                            ph.getLayoutParams();
                    try {
                        View tv = null;
                        // ══════════════════════════════════════════
                        // 2026-12-09 停用 connect_group 复制方案
                        // ══════════════════════════════════════════
                        //  原因：createTile("connect_group") 返回系统
                        //  缓存实例，其 params / 子 View 与一级菜单共享，
                        //  任何改动都会污染一级菜单（边缘残留、描边错位），
                        //  且关闭二级菜单后无法可靠还原。
                        //
                        //  改用 FLEX 标准磁贴：每张卡是独立实例，
                        //  互不影响，不会碰一级菜单。
                        // ══════════════════════════════════════════
                        if (USE_CONNECT_CARD && !wide) {
                            // ══════════════════════════════════════
                            // B 阶段：回退到「能渲染玻璃卡片」的版本
                            // ══════════════════════════════════════
                            //  2026-12-10 实测对比：
                            //    ConnectGroupCopier（本段）→ **卡片底正常渲染**
                            //    StandaloneConnectCard     → 卡片底不渲染，只剩圆图标
                            //
                            //  代价：createTile("connect_group") 的 params 与
                            //  一级菜单共享，改尺寸会残留影响。为把影响降到
                            //  最小，这里**不调 fillCard 改尺寸**，只用原生
                            //  553x562（系统自己算的），只控制容器可见性。
                            //
                            //  A 阶段会继续攻克「独立实例 + 主动初始化材质」。
                            // ══════════════════════════════════════
                            int slot = s2[0] % 3;
                            Object[] card = NativeTiles.createConnectCard(
                                    fCtx, fCl, fHost);
                            if (card != null) {
                                View cardView = (View) card[0];
                                Object rec = NativeTiles.createTileRecordOnly(
                                        fCl, fHost, spec);
                                if (rec != null) {
                                    ConnectGroupCopier.injectTile(cardView, rec, slot);
                                }
                                // ⚠ B 阶段：**暂不隐藏图标**，先隔离问题。
                                //   现象：长按后一级菜单被打乱。
                                //   嫌疑 1：keepOnly 改的容器与一级菜单共享。
                                //   嫌疑 2：createTile 返回共享 tileView。
                                //   先关掉 keepOnly 验证是哪一个。
                                if (HIDE_EXTRA_ICONS) {
                                    ConnectGroupCopier.keepOnly(cardView, slot, null);
                                    ConnectGroupCopier.keepOnlyDelayed(cardView, slot, null, 150L);
                                    ConnectGroupCopier.keepOnlyDelayed(cardView, slot, null, 500L);
                                    ConnectGroupCopier.keepOnlyDelayed(cardView, slot, null, 1200L);
                                }
                                tv = cardView;
                                s2[0]++;
                            }
                        }
                        if (tv == null) {
                            tv = NativeTiles.createTileView(
                                    fCtx, fCl, fHost, spec, size,
                                    plp.width, plp.height);
                        }
                        if (tv != null) {
                            // ⚠ 系统 VivoQSTileView 的 onMeasure 会按
                            //   mTileSizeEnum 自己算尺寸，忽略父容器的
                            //   MATCH_PARENT → 实测全部挤在左上重叠。
                            //   对策：用**固定像素** LayoutParams + 关闭它的
                            //   自身测量干扰，让它老老实实填满占位矩形。
                            FrameLayout.LayoutParams tlp =
                                    new FrameLayout.LayoutParams(-1, -1);
                            tv.setLayoutParams(tlp);
                            // 不清 minimumWidth/Height：
                            // 系统磁贴的 minimumHeight 参与自身排版，
                            // 清零会导致文字行被压缩、底部内容被裁。
                            try {
                                // 系统磁贴若有 requestLayout 抑制标记，清掉
                                java.lang.reflect.Method m = tv.getClass()
                                        .getMethod("setDontCompress", boolean.class);
                                m.invoke(tv, false);
                            } catch (Throwable ignored) {
                            }
                            // 只对 wifi 做一次结构 dump（诊断用）
                            if ("wifi".equals(spec)) {
                                NativeTiles.dumpTileTree(tv, spec);
                            }
                            ph.addView(tv);
                            // 诊断：确认磁贴真正的 parent 和实测尺寸
                            android.view.ViewParent vp = tv.getParent();
                            mark("huboverlay-tile-" + spec
                                    + "-ph" + (vp == ph ? "Y" : "N")
                                    + "-" + ph.getLayoutParams().width
                                    + "x" + ph.getLayoutParams().height);
                        } else {
                            mark("huboverlay-null-" + spec);
                        }
                    } catch (Throwable t) {
                        mark("huboverlay-tileerr-" + spec);
                    }
                    if (sRoot != null) sRoot.postDelayed(step[0], 50L);
                } catch (Throwable t) {
                    mark("huboverlay-steperr");
                }
            }
        };

        root.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                hide();
            }
        });

        sRoot.post(step[0]);
        mark("huboverlay-shown-" + total);
        return true;
    }

    static void hide() {
        try {
            if (sParent != null && sRoot != null) {
                sParent.removeView(sRoot);
                mark("huboverlay-hidden");
            try { TileSizeDiag.flush(); } catch (Throwable ignored) {}
            }
        } catch (Throwable t) {
            mark("huboverlay-hideerr");
        }
        sParent = null;
        sRoot = null;
        try {
            // 恢复一级菜单部件
            QsContentHider.restore();
        } catch (Throwable ignored) {
        }
        try {
            // 恢复被我们改过的连接卡状态（共享实例！）
            ConnectGroupCopier.restoreAll();
        } catch (Throwable ignored) {
        }
        try {
            TileBgSizeFix.clear();
        } catch (Throwable ignored) {
        }
        try {
            NativeTiles.destroyAll();
        } catch (Throwable ignored) {
        }
    }
}

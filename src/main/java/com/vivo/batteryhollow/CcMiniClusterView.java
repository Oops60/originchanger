package com.vivo.batteryhollow;

import android.content.Context;
import android.graphics.drawable.Drawable;
import android.view.View;
import android.view.ViewGroup;

/**
 * 把「4 小图标」作为 br_container 的**兄弟 View** 叠到右下格上。
 *
 * ══════════════════════════════════════════════════════════════
 * 为什么不 addView 进 br_container
 * ══════════════════════════════════════════════════════════════
 *   br_container 是 FrameLayout，它的子 View（offline 那格）在测量阶段
 *   才被加进去。往它里面 addView 会改变测量基准，把离线那格挤错位
 *   —— 这个事故已经发生过（见 AGENTS.md 第五条）。
 *
 *   setBackground 又不行：离线那格自己 **不透明地** 画了一层白圆底，
 *   会把底下背景整个盖住（2026-12-06 实证：4 个圆被飞行图标压住）。
 *
 *   所以改成项目里已经验证过的做法（Grid4 / QsNetworkCardStyler 同款）：
 *   在**父容器 bottom_layout 里加一个兄弟 View**，对齐到 br_container
 *   的位置，插在离线的上层。父容器是 Java 写的 FrameLayout，addView
 *   不会改变它已有的测量结果，因此不会挤动任何现有子 View。
 *
 * ══════════════════════════════════════════════════════════════
 * 尺寸跟随
 * ══════════════════════════════════════════════════════════════
 *   展开动画、旋转、字体缩放都会让 br_container 的位置/大小变化，
 *   所以用 OnLayoutChangeListener 跟着走，而不是只对一次坐标。
 */
final class CcMiniClusterView extends View {

    private static final String TAG = "CcMiniClusterView";

    /** 同一时刻只允许一个实例。 */
    private static CcMiniClusterView sActive;
    private static String sActiveKey;

    private final CcMiniCluster cluster = new CcMiniCluster();
    private View sBr;

    private CcMiniClusterView(Context ctx) {
        super(ctx);
        setBackground(cluster);
        setClickable(false);
        setFocusable(false);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        setContentDescription("连接组合展开入口");
    }

    /**
     * 把 4 小图标叠到 br 上面。
     *
     * @param br   连接组右下格（offline 那格）
     * @param key  用于去重（同一格不重复添加）
     */
    static void attach(final ViewGroup br, String key) {
        if (br == null) return;
        ViewGroup parent = (ViewGroup) br.getParent();
        if (parent == null) {
            CcGroupExpand.debugMarkStatic("mini-no-parent");
            return;
        }
        if (sActive != null && sActiveKey != null && sActiveKey.equals(key)) {
            return;   // 已经挂过
        }
        detach();

        final CcMiniClusterView v = new CcMiniClusterView(br.getContext());
        v.sBr = br;
        parent.addView(v, new ViewGroup.LayoutParams(br.getWidth(), br.getHeight()));

        br.addOnLayoutChangeListener(new OnLayoutChangeListener() {
            @Override
            public void onLayoutChange(View b, int l, int t, int r, int rr,
                                       int ol, int ot, int or, int orr) {
                syncTo(v, (View) b);
            }
        });
        syncTo(v, br);
        sActive = v;
        sActiveKey = key;
        CcGroupExpand.debugMarkStatic("mini-attached");
    }

    /** 把 overlay 对齐到 br 的位置（坐标均为父容器坐标系）。 */
    private static void syncTo(View overlay, View br) {
        try {
            ViewGroup.LayoutParams lp = overlay.getLayoutParams();
            if (lp == null) return;
            int w = br.getWidth();
            int h = br.getHeight();
            boolean changed = lp.width != w || lp.height != h
                    || overlay.getLeft() != br.getLeft() || overlay.getTop() != br.getTop();
            if (lp.width != w) lp.width = w;
            if (lp.height != h) lp.height = h;
            if (overlay.getLeft() != br.getLeft() || overlay.getTop() != br.getTop()) {
                overlay.setX(br.getX());
                overlay.setY(br.getY());
            }
            if (w > 0 && h > 0) overlay.setVisibility(VISIBLE);
            if (changed) {
                overlay.setLayoutParams(lp);
                overlay.invalidate();
            }
        } catch (Throwable t) {
            CcGroupExpand.debugMarkStatic("mini-sync-fail");
        }
    }

    static void detach() {
        CcMiniClusterView v = sActive;
        sActive = null;
        sActiveKey = null;
        if (v == null) return;
        try {
            if (v.sBr != null) v.sBr.removeOnLayoutChangeListener(null);
            ViewGroup p = (ViewGroup) v.getParent();
            if (p != null) p.removeView(v);
        } catch (Throwable ignored) {
        }
    }

    static boolean isAttached() {
        return sActive != null;
    }

    /** 刷新某格开关态。 */
    static void setState(CcMiniCluster.Slot slot, boolean on) {
        CcMiniClusterView v = sActive;
        if (v != null) v.cluster.setState(slot, on);
    }

    Drawable getCluster() {
        return cluster;
    }
}

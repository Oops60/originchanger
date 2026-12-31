package com.android.originchanger;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import android.view.View;
import android.view.ViewGroup;

import io.github.libxposed.api.XposedInterface;

/**
 * 横屏状态栏整体上移（topMargin 布局偏移，不碰 translationY，不挂 OnPreDraw 每帧守护）。
 *
 * 设计约束（基于前几版实测教训）：
 * - 不改 translationY/topMargin 每帧强改 → 不与 vivo 动画器争抢，保留原生动画手感。
 * - 移动外层完整容器 vivo_qs_status_icons（高 ~1380），裁剪框随容器一起移动，避免固定线裁切。
 * - 用 OnLayoutChangeListener 兜底：仅当 topMargin 被 vivo 重排改回时才重设一次（值正确时零操作）。
 */
final class CcStatusBarDownShift {
    static final String MARK = "sbdownshift.mark";
    /** 上移像素：topMargin 偏移 -11（仍略上移，使状态栏图标中心落在 [0, 连接中心上沿170] 的中点 ≈85）。 */
    private static final float UP_PX = 11f;
    private static final String CLS_BASE = "com.vivo.systemui.qs.BaseQsStatusContainer";
    private static final int TAG_BASE_TOP = 0x7F0A0C05;
    private static final int TAG_LISTENER = 0x7F0A0C06;

    private CcStatusBarDownShift() {}

    static void install(XposedInterface xposed, ClassLoader sysuiCl,
                        CcBigCardCorner.LogSink sink) {
        if (xposed == null || sysuiCl == null) return;
        try {
            final Class<?> base = Class.forName(CLS_BASE, false, sysuiCl);
            Method m = base.getMethod("updateLayoutForOrientationChanged", boolean.class, boolean.class);
            m.setAccessible(true);
            xposed.hook(m).intercept(chain -> {
                Object r = chain.proceed();
                try {
                    Object container = chain.getThisObject();
                    View rightSys = getField(container, "mRightSystemIcons");
                    if (rightSys == null) return r;
                    android.view.ViewParent p = rightSys.getParent();
                    if (!(p instanceof View)) return r;
                    View line = (View) p;
                    final View target = findOuterStatusContainer(line);
                    if (target == null) return r;
                    applyTopMargin(target);
                    applyIconShift(target);
                    if (target.getTag(TAG_LISTENER) == null) {
                        target.setTag(TAG_LISTENER, Boolean.TRUE);
                        target.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
                            @Override
                            public void onLayoutChange(View v, int left, int top, int right, int bottom,
                                                       int oldLeft, int oldTop, int oldRight, int oldBottom) {
                                applyTopMargin(v);
                                applyIconShift(v);
                            }
                        });
                        // 轻量幂等校对图标 translationX（值正确时零操作，不写文件）
                        target.getViewTreeObserver().addOnPreDrawListener(
                                new android.view.ViewTreeObserver.OnPreDrawListener() {
                                    @Override
                                    public boolean onPreDraw() {
                                        applyIconShift(target);
                                        return true;
                                    }
                                });
                        appendThrottled("install ok (topMargin up), UP_PX=" + UP_PX);
                    }
                } catch (Throwable t) {
                    appendThrottled("hook err " + t);
                }
                return r;
            });
            sink.log(android.util.Log.INFO, "CcStatusBarDownShift", "status bar up shift installed");
        } catch (Throwable t) {
            CcFlowProbe.append(MARK, "install FAIL " + t + "\n");
            sink.log(android.util.Log.WARN, "CcStatusBarDownShift", "install fail: " + t);
        }
    }

    private static long sLastLog = 0L;

    private static void appendThrottled(String msg) {
        long now = android.os.SystemClock.uptimeMillis();
        if (now - sLastLog > 1000L) {
            sLastLog = now;
            CcFlowProbe.append(MARK, msg + "\n");
        }
    }

    /** 需求：双卡信号组移到左边与连接区左边缘(x=398)对齐；g1 原屏幕左=1702 → tx = 398-1702 = -1304。 */
    private static final float SIG_GROUP_TX_LAND = -1304f;
    /** 需求：右侧剩余部分（网速/WiFi 图标 + 电池）左移 45px，容器右缘 2816→2771 对齐连接中心右边缘(2771)。 */
    private static final float STATUS_REST_TX_LAND = -45f;

    private static View findByEntry(View root, String entry, int depth) {
        if (root == null || depth > 30) return null;
        try {
            int id = root.getId();
            if (id != View.NO_ID && entry.equals(root.getResources().getResourceEntryName(id))) {
                return root;
            }
        } catch (Throwable ignored) {}
        if (root instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) root;
            for (int i = 0; i < g.getChildCount(); i++) {
                View r = findByEntry(g.getChildAt(i), entry, depth + 1);
                if (r != null) return r;
            }
        }
        return null;
    }

    private static void setTx(View v, float tx) {
        if (v != null && Math.abs(v.getTranslationX() - tx) > 0.5f) {
            v.setTranslationX(tx);
        }
    }

    private static void applyIconShift(View root) {
        try {
            boolean land = root.getResources().getConfiguration().orientation
                    == android.content.res.Configuration.ORIENTATION_LANDSCAPE;
            View g1 = findByEntry(root, "mobile_group_1", 0);
            View g2 = findByEntry(root, "mobile_group_2", 0);
            if (land) {
                setTx(g1, SIG_GROUP_TX_LAND);
                setTx(g2, SIG_GROUP_TX_LAND);
                setTx(findByEntry(root, "vivo_split_qs_status_icons_right", 0), STATUS_REST_TX_LAND);
                setTx(findByEntry(root, "vivo_split_qs_realbar_battery", 0), STATUS_REST_TX_LAND);
                // 关闭父链裁剪，避免左移的信号组超出父容器左边界被切掉（横屏信号消失根因）
                disableClipUp(g1, 5);
            } else {
                setTx(g1, 0f);
                setTx(g2, 0f);
                setTx(findByEntry(root, "vivo_split_qs_status_icons_right", 0), 0f);
                setTx(findByEntry(root, "vivo_split_qs_realbar_battery", 0), 0f);
            }
        } catch (Throwable ignored) {}
    }

    private static void disableClipUp(View v, int levels) {
        android.view.ViewParent p = (v != null) ? v.getParent() : null;
        for (int i = 0; i < levels && p instanceof ViewGroup; i++) {
            ViewGroup g = (ViewGroup) p;
            try {
                if (g.getClipChildren()) g.setClipChildren(false);
                if (g.getClipToPadding()) g.setClipToPadding(false);
            } catch (Throwable ignored) {}
            p = g.getParent();
        }
    }

    private static void applyTopMargin(View target) {
        try {
            boolean land = target.getResources().getConfiguration().orientation
                    == android.content.res.Configuration.ORIENTATION_LANDSCAPE;
            ViewGroup.LayoutParams lpObj = target.getLayoutParams();
            if (!(lpObj instanceof ViewGroup.MarginLayoutParams)) return;
            ViewGroup.MarginLayoutParams lp = (ViewGroup.MarginLayoutParams) lpObj;
            Integer baseObj = (Integer) target.getTag(TAG_BASE_TOP);
            int base;
            if (baseObj == null) {
                base = lp.topMargin;
                target.setTag(TAG_BASE_TOP, base);
            } else {
                base = baseObj;
            }
            int want = land ? (base - (int) UP_PX) : base;
            if (lp.topMargin != want) {
                lp.topMargin = want;
                target.setLayoutParams(lp);
                appendThrottled("topMargin -> " + want + " (land=" + land + ", base=" + base + ")");
            }
        } catch (Throwable t) {
            appendThrottled("applyTopMargin err " + t);
        }
    }

    private static View findOuterStatusContainer(View line) {
        try {
            android.view.ViewParent p = line.getParent();
            for (int i = 0; i < 6 && p instanceof View; i++) {
                View v = (View) p;
                int id = v.getId();
                if (id != View.NO_ID) {
                    String entry = v.getResources().getResourceEntryName(id);
                    if ("vivo_qs_status_icons".equals(entry)) return v;
                }
                p = v.getParent();
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static View getField(Object o, String name) {
        try {
            Class<?> c = o.getClass();
            Field f = null;
            while (c != null && f == null) {
                try {
                    f = c.getDeclaredField(name);
                } catch (NoSuchFieldException e) {
                    c = c.getSuperclass();
                }
            }
            if (f == null) return null;
            f.setAccessible(true);
            return (View) f.get(o);
        } catch (Throwable t) {
            return null;
        }
    }
}

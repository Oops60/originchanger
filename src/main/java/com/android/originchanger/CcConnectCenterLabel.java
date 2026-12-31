package com.android.originchanger;

import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * 「连接中心」横条（图标 +「连接中心 / 扫描更多设备」两行文字）垂直居中。
 *
 * ⚠ 与「连接区」区分：
 *   连接区 = 2×2 组合磁贴，由 VivoSuperQSConnectGroupTileViewImpl /
 *            vivo_super_qs_tile_connect_layout.xml 渲染 —— 本类不动它。
 *   连接中心 = 横跨整行的 4×1 胶囊，uiautomator 结构（ui25.xml）：
 *     RelativeLayout  (112,1668,1328,1972) h=304  ← rv_first 的 item 格子
 *       LinearLayout  (140,1696,1300,1944) h=248  ← 部件（目标居中容器）
 *         mix_iot_container FrameLayout (140,1696,1300,1944)
 *           FrameLayout / FrameLayout
 *             ViewGroup (140,1696,1276,1920) h=224 ← 横条（top-aligned）
 *               TextView (396,1747,588,1810) "连接中心"
 *               TextView (396,1822,612,1869) "扫描更多设备"
 *
 * 横条高 224、部件高 248，横条贴顶、底留 24px（grid_vertical_spacing），
 * 所以图标+文字整体偏上 12px。
 *
 * 2026-12-27 两次教训：
 *   1) 挂 VivoSuperQSTileCustomViewImpl 构造器 + onLayoutChange：找不到文字。
 *   2) 挂 TextView.setText(CharSequence)：vivo 走别的重载，未命中。
 * 本版改为 hook 已验证可靠的 VivoSuperQSContainer.onAttachedToWindow，
 * 取 rvFirst 并挂 OnLayoutChangeListener，每次布局后遍历 rvFirst 子树找
 * 含「连接中心」的 TextView，按绝对坐标算偏差设 bar.translationY（幂等）。
 */
final class CcConnectCenterLabel {

    private static final String TAG = "CcConnectCenterLabel";
    static final boolean ENABLED = true;

    private static final String CLS_CTN =
            "com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.VivoSuperQSContainer";
    private static final String[] KEY_TEXTS = {"连接中心", "扫描更多设备"};
    private static final String MARK = "connectlabel.mark";
    private static int logCount;

    private CcConnectCenterLabel() {}

    static void install(XposedInterface xposed, ClassLoader pluginCl,
                        CcBigCardCorner.LogSink sink) {
        if (!ENABLED || xposed == null || pluginCl == null) return;
        try {
            final Class<?> ctn = Class.forName(CLS_CTN, false, pluginCl);
            final Method onAttach = ctn.getDeclaredMethod("onAttachedToWindow");
            onAttach.setAccessible(true);
            xposed.hook(onAttach).intercept(chain -> {
                Object r = chain.proceed();
                try {
                    Field f = ctn.getDeclaredField("rvFirst");
                    f.setAccessible(true);
                    Object rv = f.get(chain.getThisObject());
                    if (rv instanceof View) {
                        ((View) rv).addOnLayoutChangeListener((v, l, t, right, b,
                                                               ol, ot, or, ob) -> {
                            try {
                                apply(v);
                            } catch (Throwable ignored) {
                            }
                        });
                        ((View) rv).post(() -> apply((View) rv));
                    }
                } catch (Throwable t) {
                    CcFlowProbe.append(MARK, "hook err " + t + "\n");
                }
                return r;
            });
            CcFlowProbe.append(MARK, "install ok (rvFirst onLayout)\n");
            sink.log(android.util.Log.INFO, TAG, "connect-center label center installed");
        } catch (Throwable t) {
            CcFlowProbe.append(MARK, "install FAIL " + t + "\n");
            sink.log(android.util.Log.WARN, TAG, "install fail: " + t);
        }
    }

    private static void apply(View root) {
        if (!(root instanceof ViewGroup)) return;
        ViewGroup rv = (ViewGroup) root;
        View bar = null, part = null;
        for (int i = 0; i < rv.getChildCount(); i++) {
            View cell = rv.getChildAt(i);
            int cw = cell.getWidth(), ch = cell.getHeight();
            if (cw < 1000 || ch < 280 || ch > 330) continue;
            bar = findBySize(cell, 224, 1000, 1300);
            part = findBySize(cell, 248, 1000, 1300);
            if (bar != null && part != null) break;
        }
        if (logCount++ < 6) {
            CcFlowProbe.append(MARK, "apply children=" + rv.getChildCount()
                    + " bar=" + (bar != null ? bar.getHeight() : "null")
                    + " part=" + (part != null ? part.getHeight() : "null") + "\n");
        }
        if (bar == null || part == null) return;

        int[] bl = new int[2], pl = new int[2];
        bar.getLocationInWindow(bl);
        part.getLocationInWindow(pl);
        float barCenter = bl[1] + bar.getHeight() / 2f;
        float partCenter = pl[1] + part.getHeight() / 2f;
        float delta = partCenter - barCenter;
        if (logCount < 20) {
            CcFlowProbe.append(MARK, "delta=" + delta
                    + " barY=" + bl[1] + " partY=" + pl[1] + "\n");
        }
        if (Math.abs(delta) < 0.5f) return;

        bar.setTranslationY(bar.getTranslationY() + delta);
        if (logCount < 20) {
            CcFlowProbe.append(MARK, "centered: ty=" + bar.getTranslationY() + "\n");
        }
    }

    /** 按高度和宽度在子树里定位横条/部件（不依赖文字，避免 setText 重载差异）。 */
    private static View findBySize(View v, int targetH, int minW, int maxW) {
        int w = v.getWidth(), h = v.getHeight();
        if (Math.abs(h - targetH) <= 4 && w >= minW && w <= maxW) return v;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                View hit = findBySize(g.getChildAt(i), targetH, minW, maxW);
                if (hit != null) return hit;
            }
        }
        return null;
    }
}

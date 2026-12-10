package com.android.originchanger;

import android.view.View;

/**
 * 面板展开进度信号源诊断（只读）。
 *
 * ══════════════════════════════════════════════════════════════
 * 为什么需要这个
 * ══════════════════════════════════════════════════════════════
 *   状态栏下移要「跟着展开进度走」，否则一拉就跳到目标值（用户两次反馈）。
 *   第一版用 `vivo_super_qs_container.getTranslationY() / -120f` 当进度，
 *   结果显示还是跳变 —— 说明这个信号在刚下拉时就已经是终值，
 *   不代表真实展开程度。
 *
 *   所以这里逐帧采样多个候选信号，落盘后一眼就能看出哪个是真正的
 *   0→1 进度：
 *     - vivo_super_qs_container 的 translationY / y / height
 *     - superCenter_expanded 的 translationY / y / visibility / alpha
 *     - notification_panel 的 y / height / translationY
 *     - rv_container 的 y / translationY
 *     - panel_holder 的 y
 *
 * 输出 /sdcard/panel_progress.txt（逐帧一行，只在变化时记）
 */
final class PanelProgressProbe {

    private static final String OUT = "/sdcard/panel_progress.txt";
    private static boolean sRunning;
    private static StringBuilder sBuf = new StringBuilder();
    private static String sLast;
    private static int sFrames;
    private static final int MAX_FRAMES = 400;

    private PanelProgressProbe() {}

    /** 开始逐帧采样（下拉/收起过程中调用）。 */
    static void start(final View root) {
        if (sRunning || root == null) return;
        sRunning = true;
        sFrames = 0;
        sBuf = new StringBuilder("frame,superQsTy,superQsY,superQsH,centerTy,centerY,centerVis,"
                + "centerAlpha,panelY,panelH,panelTy,rvY,rvTy,holderY\n");
        sLast = null;
        CcGroupExpand.debugMarkStatic("progress-probe-start");
        android.view.Choreographer.getInstance().postFrameCallback(
                new android.view.Choreographer.FrameCallback() {
                    public void doFrame(long t) {
                        if (!sRunning || sFrames++ > MAX_FRAMES) {
                            stop();
                            return;
                        }
                        sample(root);
                        android.view.Choreographer.getInstance().postFrameCallback(this);
                    }
                });
    }

    static void stop() {
        if (!sRunning) return;
        sRunning = false;
        try {
            CcGroupExpand.writeFileStatic(OUT, sBuf.toString());
            CcGroupExpand.debugMarkStatic("progress-probe-done-" + sFrames);
        } catch (Throwable ignored) {
        }
    }

    private static void sample(View root) {
        try {
            View superQs = QsTopBarStyler.findByIdName(root, "vivo_super_qs_container", 0);
            View center = QsTopBarStyler.findByIdName(root, "superCenter_expanded", 0);
            View panel = QsTopBarStyler.findByIdName(root, "notification_panel", 0);
            View rv = QsTopBarStyler.findByIdName(root, "rv_container", 0);
            View holder = QsTopBarStyler.findByIdName(root, "panel_holder", 0);

            StringBuilder sb = new StringBuilder();
            sb.append(sFrames);
            sb.append(',').append(f(superQs == null ? Float.NaN : superQs.getTranslationY()));
            sb.append(',').append(f(superQs == null ? Float.NaN : superQs.getY()));
            sb.append(',').append(superQs == null ? -1 : superQs.getHeight());
            sb.append(',').append(f(center == null ? Float.NaN : center.getTranslationY()));
            sb.append(',').append(f(center == null ? Float.NaN : center.getY()));
            sb.append(',').append(center == null ? -1 : center.getVisibility());
            sb.append(',').append(f(center == null ? Float.NaN : center.getAlpha()));
            sb.append(',').append(f(panel == null ? Float.NaN : panel.getY()));
            sb.append(',').append(panel == null ? -1 : panel.getHeight());
            sb.append(',').append(f(panel == null ? Float.NaN : panel.getTranslationY()));
            sb.append(',').append(f(rv == null ? Float.NaN : rv.getY()));
            sb.append(',').append(f(rv == null ? Float.NaN : rv.getTranslationY()));
            sb.append(',').append(f(holder == null ? Float.NaN : holder.getY()));
            String line = sb.toString();
            if (!line.equals(sLast)) {
                sBuf.append(line).append('\n');
                sLast = line;
            }
        } catch (Throwable ignored) {
        }
    }

    private static String f(float v) {
        return Float.isNaN(v) ? "NaN" : String.valueOf(Math.round(v * 10f) / 10f);
    }
}

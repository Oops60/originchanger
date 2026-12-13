package com.android.originchanger;

import android.graphics.Outline;
import android.graphics.Rect;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;

/**
 * 媒体卡圆角 —— 仪器化探针。
 *
 * ══════════════════════════════════════════════════════════════
 * 已被证伪的两条路（不要再走）
 * ══════════════════════════════════════════════════════════════
 * ① VivoQsMixMusicContainer.setCustomRadius / updateFilletClipPath /
 *    useTileRadius / setUseG2Corner —— smali 实证方法体全是 return-void。
 *    调用"成功"但永远不改变像素（mediadump.mark 里的 applied via inst-1f
 *    就是这么来的，误导了整整几轮）。
 *
 * ② VivoEffectHelper.getRadius() —— 2026-12-13 实测 NO_HIT。
 *    全插件扫描后确认：引用 VivoEffectHelper 的类里**根本没有**
 *    VivoQsMixMusicContainer。媒体卡不经过那套材质引擎。
 *
 * ══════════════════════════════════════════════════════════════
 * 本类只做一件事：把「谁在裁圆角」量出来
 * ══════════════════════════════════════════════════════════════
 *
 * 对媒体卡容器子树里每个 View：
 *   - 读 clipToOutline / OutlineProvider
 *   - 反射调用 getOutline() 拿到**真实圆角半径**
 *   - 连同类的 outRect/outRadius 一起落盘
 *
 * 这样一次就能定位圆角承载者，不再靠猜。
 */
final class CcMediaRadiusProbe {

    private static final String TAG = "CcMediaRadius";

    private static final String N_MIX = "mix_music_container";

    /** 只探这么多次，避免刷屏 */
    private static final int MAX_PROBES = 3;
    private static int probes;

    private CcMediaRadiusProbe() {}

    /**
     * 从任意媒体卡子树里的 View 出发，向上找到 mix_music_container 再往下量。
     */
    static void probeFrom(View any, CcBigCardCorner.LogSink sink) {
        if (any == null) return;
        if (probes >= MAX_PROBES) return;
        View root = findAncestor(any, N_MIX, 6);
        if (root == null) return;
        probes++;
        try {
            StringBuilder sb = new StringBuilder();
            sb.append("root=").append(root.getClass().getSimpleName())
              .append(' ').append(root.getWidth()).append('x').append(root.getHeight())
              .append(" clip=").append(root.getClipToOutline())
              .append("\n");
            walk(root, 0, sb);
            markText("radar-" + probes, sb.toString());
            sink.log(Log.INFO, TAG, "radius radar:\n" + sb);
        } catch (Throwable t) {
            markText("radar-fail-" + probes, String.valueOf(t));
        }
    }

    private static void walk(View v, int depth, StringBuilder sb) {
        if (depth > 5) return;
        for (int i = 0; i < depth; i++) sb.append("  ");
        sb.append(v.getClass().getSimpleName());
        sb.append(' ').append(v.getWidth()).append('x').append(v.getHeight());
        sb.append(" clip=").append(v.getClipToOutline());

        ViewOutlineProvider op = v.getOutlineProvider();
        sb.append(" op=").append(op == null ? "null" : op.getClass().getSimpleName());

        if (v.getClipToOutline()) {
            // 关键：把真实 outline 量出来（含圆角半径）
            try {
                Outline o = new Outline();
                op.getOutline(v, o);
                Rect r = new Rect();
                o.getRect(r);
                float radius = -1f;
                try {
                    radius = o.getRadius();
                } catch (Throwable ignored) {
                }
                sb.append(" rect=[").append(r.left).append(',').append(r.top)
                  .append(',').append(r.right).append(',').append(r.bottom).append(']');
                sb.append(" R=").append(radius);
                sb.append(" alpha=").append(o.getAlpha());
            } catch (Throwable t) {
                sb.append(" outline_err=").append(t);
            }
        }
        sb.append('\n');

        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < Math.min(g.getChildCount(), 12); i++) {
                View ch = g.getChildAt(i);
                if (ch != null) walk(ch, depth + 1, sb);
            }
        }
    }

    private static View findAncestor(View v, String name, int maxUp) {
        int guard = 0;
        View cur = v;
        while (cur != null && guard++ < maxUp) {
            if (name.equals(cur.getResources() != null
                    ? nameOf(cur) : null)) {
                return cur;
            }
            android.view.ViewParent p = cur.getParent();
            cur = (p instanceof View) ? (View) p : null;
        }
        return null;
    }

    private static String nameOf(View v) {
        try {
            return v.getResources().getResourceEntryName(
                    v.getId() == View.NO_ID ? 0 : v.getId());
        } catch (Throwable t) {
            return "";
        }
    }

    private static void markText(String name, String text) {
        try {
            java.io.File dir = new java.io.File(
                    "/data/user_de/0/com.android.systemui/batteryhollow/");
            if (!dir.exists()) dir.mkdirs();
            java.io.File f = new java.io.File(dir, "bigcorner." + name + ".mark");
            java.io.FileWriter w = new java.io.FileWriter(f);
            try {
                w.write(text == null ? "null" : text);
            } finally {
                w.close();
            }
        } catch (Throwable ignored) {
        }
    }
}

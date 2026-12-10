package com.android.originchanger;

import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.widget.TextView;

/**
 * 隐私提示「真身」定位器（只读，不改任何东西）。
 *
 * ══════════════════════════════════════════════════════════════
 * 为什么需要它
 * ══════════════════════════════════════════════════════════════
 *   改了几轮都没挪动屏幕上的「某项服务正在运行」，原因是**抓不准那个 View**：
 *     · privacy_chip 实测 alpha 只有 0.04~0.06、宽度常为 0 → 不可能清晰可见
 *     · split_front_service alpha 0.63、400x80 → 是内层，推它会把内层压成竖条
 *     · 每次 SystemUI 重启后相机状态要重建，事后抓 dump 常撞在动画中间态
 *
 *   所以改成**实时监听**：等它真正「显示出来」的那一刻
 *   （alpha 接近 1、宽高正常、isShown）立刻记录完整现场。
 *   一次就能确定屏幕上那一条到底是谁。
 *
 * ══════════════════════════════════════════════════════════════
 * 判定条件
 * ══════════════════════════════════════════════════════════════
 *   候选 View 同时满足才算「真正显示」：
 *     isShown && alpha > 0.9 && width > 100 && height > 40
 *   （宽度门槛用来排除 0 宽与图标那种 73x73 的小件）
 *
 * ══════════════════════════════════════════════════════════════
 * 输出
 * ══════════════════════════════════════════════════════════════
 *   /sdcard/privacy_live.txt       命中的完整现场（父链 + 兄弟 + 子 View）
 *   groupexpand.privacylive-hit.mark
 */
final class PrivacyLiveProbe {

    private static final String OUT = "/sdcard/privacy_live.txt";

    /** 已记录过就不再覆盖（要的是第一手现场）。 */
    private static boolean sHit;
    private static boolean sWatching;
    private static long sStartAt;
    private static final long MAX_WATCH_MS = 120_000L;

    private PrivacyLiveProbe() {}

    /** 开始监听（幂等）。 */
    static void start(final View root) {
        if (sWatching || sHit || root == null) return;
        sWatching = true;
        sStartAt = android.os.SystemClock.uptimeMillis();
        CcGroupExpand.debugMarkStatic("privacylive-start");

        final Handler h = new Handler(Looper.getMainLooper());
        final Runnable poll = new Runnable() {
            public void run() {
                if (sHit) return;
                if (android.os.SystemClock.uptimeMillis() - sStartAt > MAX_WATCH_MS) {
                    sWatching = false;
                    CcGroupExpand.debugMarkStatic("privacylive-timeout");
                    return;
                }
                try {
                    if (captureIfVisible(root)) return;
                } catch (Throwable ignored) {
                }
                h.postDelayed(this, 150L);
            }
        };
        h.post(poll);
    }

    /** 找到至少一个「真正显示」的候选就落盘并停止。 */
    private static boolean captureIfVisible(View root) {
        String[] ids = {
                "privacy_chip", "split_front_service",
                "privacy_container", "front_service_content"
        };
        View hit = null;
        String hitId = null;
        for (String id : ids) {
            View v = QsTopBarStyler.findByIdName(root, id, 0);
            if (v == null) continue;
            if (v.isShown() && v.getAlpha() > 0.9f
                    && v.getWidth() > 100 && v.getHeight() > 40) {
                hit = v;
                hitId = id;
                break;
            }
        }
        if (hit == null) return false;

        sHit = true;
        sWatching = false;
        writeScene(root, hit, hitId);
        CcGroupExpand.debugMarkStatic("privacylive-hit-" + hitId);
        return true;
    }

    private static void writeScene(View root, View hit, String hitId) {
        try {
            StringBuilder sb = new StringBuilder();
            sb.append("=== 命中：").append(hitId).append(" ===\n");

            // 1) 所有候选的当前状态（排除法证据）
            sb.append("\n--- 全部候选当前状态 ---\n");
            String[] ids = {
                    "privacy_chip", "split_front_service",
                    "privacy_container", "front_service_content",
                    "first_line_qs_status_icon", "vivo_split_qs_status_icons_container"
            };
            for (String id : ids) {
                View v = QsTopBarStyler.findByIdName(root, id, 0);
                if (v == null) {
                    sb.append("  ").append(id).append(" = (无)\n");
                    continue;
                }
                int[] loc = new int[2];
                v.getLocationOnScreen(loc);
                sb.append("  ").append(id)
                  .append(" cls=").append(v.getClass().getSimpleName())
                  .append(" wh=").append(v.getWidth()).append('x').append(v.getHeight())
                  .append(" screen=").append(loc[0]).append(',').append(loc[1])
                  .append(" alpha=").append(v.getAlpha())
                  .append(" shown=").append(v.isShown())
                  .append(" trans=").append(v.getTranslationX()).append(',')
                  .append(v.getTranslationY())
                  .append('\n');
                if (v instanceof TextView) {
                    sb.append("      text=\"").append(((TextView) v).getText()).append("\"\n");
                }
            }

            // 2) 命中的那个 View 的完整父链 + 每层兄弟
            sb.append("\n--- 命中 View 的父链 ---\n");
            View v = hit;
            for (int i = 0; i < 8 && v != null; i++) {
                int[] loc = new int[2];
                v.getLocationOnScreen(loc);
                sb.append('[').append(i).append("] ")
                  .append(v.getClass().getName())
                  .append(" id=").append(QsTopBarStyler.idNameOf(v))
                  .append(" wh=").append(v.getWidth()).append('x').append(v.getHeight())
                  .append(" screen=").append(loc[0]).append(',').append(loc[1])
                  .append(" alpha=").append(v.getAlpha())
                  .append(" trans=").append(v.getTranslationX()).append(',')
                  .append(v.getTranslationY())
                  .append(" lp=").append(QsTopBarStyler.lpDescOf(v.getLayoutParams()))
                  .append('\n');
                Object par = v.getParent();
                if (par instanceof ViewGroup) {
                    ViewGroup pg = (ViewGroup) par;
                    sb.append("    siblings(").append(pg.getChildCount()).append("):");
                    for (int k = 0; k < pg.getChildCount() && k < 12; k++) {
                        View c = pg.getChildAt(k);
                        sb.append(' ').append(k).append('=')
                          .append(c.getClass().getSimpleName())
                          .append('/').append(QsTopBarStyler.idNameOf(c))
                          .append('(').append(c.getWidth()).append('x')
                          .append(c.getHeight()).append(",a=")
                          .append(c.getAlpha()).append(')');
                    }
                    sb.append('\n');
                }
                v = (par instanceof View) ? (View) par : null;
            }

            // 3) 命中 View 的子树（找出文字和图标）
            sb.append("\n--- 命中 View 子树 ---\n");
            dumpSub(hit, sb, 0, 4);

            CcGroupExpand.writeFileStatic(OUT, sb.toString());
        } catch (Throwable t) {
            CcGroupExpand.debugMarkStatic("privacylive-writefail");
        }
    }

    private static void dumpSub(View v, StringBuilder sb, int depth, int maxDepth) {
        StringBuilder pad = new StringBuilder();
        for (int i = 0; i < depth; i++) pad.append("  ");
        int[] loc = new int[2];
        v.getLocationOnScreen(loc);
        sb.append(pad).append(v.getClass().getSimpleName())
          .append(" id=").append(QsTopBarStyler.idNameOf(v))
          .append(" wh=").append(v.getWidth()).append('x').append(v.getHeight())
          .append(" screen=").append(loc[0]).append(',').append(loc[1])
          .append(" alpha=").append(v.getAlpha());
        if (v instanceof TextView) {
            sb.append(" text=\"").append(((TextView) v).getText()).append('"');
        }
        sb.append('\n');
        if (depth >= maxDepth || !(v instanceof ViewGroup)) return;
        ViewGroup g = (ViewGroup) v;
        for (int i = 0; i < g.getChildCount(); i++) {
            dumpSub(g.getChildAt(i), sb, depth + 1, maxDepth);
        }
    }
}

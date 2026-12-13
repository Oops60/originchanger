package com.android.originchanger;

import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;

/**
 * 枚举媒体卡的"玻璃层" —— 找到真正画卡面圆角的 VivoEffectSimpleView。
 *
 * ══════════════════════════════════════════════════════════════
 * 为什么必须这样做（2026-12-13 实证链）
 * ══════════════════════════════════════════════════════════════
 * · 音乐卡的 VivoQsMixMusicContainer 把 VivoEffectView 的 **29 个方法
 *   全部实现为空**（setCustomRadius/updateFilletClipPath/resizePath/
 *   getViewEffect/invalidatePath... 全是 return-void / return null）。
 *   → 它不是渲染者，只是一个数据壳。
 *
 * · 它整棵子树的 View **全部没有背景**（trace-2.mark 实证：
 *   bg 不是 "-" 就是透明的 ColorDrawable），也没有一个 clip 生效
 *   （media_parent 的 clip=false）。
 *   → 卡面圆角不是这棵树画出来的。
 *
 * · 改 media_parent 的 OutlineProvider 半径 124→16px，日志确认改了，
 *   但用户看界面毫无变化 → 那层 outline 与可见圆角无关。
 *
 * 结论：可见的卡面一定由别处的 VivoEffectSimpleView（vivo 材质玻璃）
 * 绘制。本类把 SystemUI 里所有 VivoEffectSimpleView 找出来，
 * 按几何位置匹配到媒体卡所在区域，并落盘它们的类名/位置/是否被改。
 *
 * 连接卡（VivoSuperQSConnectGroupTileViewImpl）就是靠这条玻璃层
 * + setMaterialCornerRadius 改成功的，所以只要找到音乐卡对应的那块，
 * 用同样的调用即可。
 */
final class CcMediaGlassFinder {

    private static final String TAG = "CcMediaGlass";
    private static final String CLS_GLASS =
            "com.vivo.systemuiplugin.systemui.qs.ui.VivoEffectSimpleView";
    private static final String N_MIX = "mix_music_container";

    private static final int MAX_REPORTS = 3;
    private static int reports;

    private CcMediaGlassFinder() {}

    /**
     * 从媒体卡根 View 出发：
     *   1) 找到它的屏幕坐标矩形
     *   2) 从根 View 遍历整棵树，收集所有 VivoEffectSimpleView
     *   3) 找出与媒体卡矩形重叠的那个（就是卡面的玻璃）
     */
    static void find(View any, CcBigCardCorner.LogSink sink) {
        if (any == null || reports >= MAX_REPORTS) return;
        View mix = ancestor(any, N_MIX, 6);
        if (mix == null) return;
        reports++;
        try {
            int[] loc = new int[2];
            mix.getLocationOnScreen(loc);
            final int mx = loc[0], my = loc[1];
            final int mw = mix.getWidth(), mh = mix.getHeight();

            List<View> glasses = new ArrayList<>();
            View root = mix.getRootView();
            collect(root, glasses, 0);

            StringBuilder sb = new StringBuilder();
            sb.append("media rect = [").append(mx).append(',').append(my)
              .append("] ").append(mw).append('x').append(mh)
              .append("\nmedia root = ").append(mix.getClass().getSimpleName())
              .append("\nfound ").append(glasses.size())
              .append(" VivoEffectSimpleView in tree\n");

            View best = null;
            int bestOverlap = 0;
            for (View g : glasses) {
                int[] gl = new int[2];
                g.getLocationOnScreen(gl);
                int gw = g.getWidth(), gh = g.getHeight();
                int ow = overlap(gl[0], gw, mx, mw);
                int oh = overlap(gl[1], gh, my, mh);
                int area = ow * oh;
                sb.append("  glass ").append(g.getClass().getSimpleName())
                  .append(" [").append(gl[0]).append(',').append(gl[1]).append("] ")
                  .append(gw).append('x').append(gh)
                  .append(" overlap=").append(area)
                  .append(" parent=").append(parentName(g))
                  .append('\n');
                if (area > bestOverlap) {
                    bestOverlap = area;
                    best = g;
                }
            }

            if (best != null) {
                sb.append("\nBEST glass = ").append(best.getClass().getName())
                  .append("\nchain = ");
                ViewParent p = best.getParent();
                int guard = 0;
                while (p instanceof View && guard++ < 10) {
                    View pv = (View) p;
                    sb.append(pv.getClass().getSimpleName()).append(" <- ");
                    p = pv.getParent();
                }
                HOLDER = new WeakReference<>(best);
            }
            // 📐 尺寸匹配优先：实测媒体卡玻璃 = 553x562 的 VivoEffectSimpleView
            //   （与 mix_music_container 同尺寸同高度，parent=FrameLayout）。
            //   按「尺寸与卡片一致」挑，比按坐标重叠更可靠。
            View sized = null;
            for (View g : glasses) {
                if (Math.abs(g.getWidth() - mw) <= 2
                        && Math.abs(g.getHeight() - mh) <= 2) {
                    sized = g;
                    sb.append("\nSIZED glass = ").append(g.getClass().getName())
                      .append(" parent=").append(parentName(g)).append('\n');
                    break;
                }
            }
            if (sized != null) best = sized;

            if (best != null) {
                HOLDER = new WeakReference<>(best);
                // 立刻改成目标圆角（与连接卡同一条路）
                boolean ok = CcBigCardCorner.applyRadiusToGlass(best, sink);
                sb.append("\nAPPLY -> ").append(ok ? "ok" : "fail")
                  .append(" target=").append(CcBigCardCorner.TARGET_RADIUS_DP)
                  .append("dp\n");
            }
            mark("glassfind-" + reports, sb.toString());
            sink.log(Log.INFO, TAG, "glass find:\n" + sb);
        } catch (Throwable t) {
            mark("glassfind-fail-" + reports, String.valueOf(t));
        }
    }

    /** 最近一次找到的媒体卡玻璃层。 */
    private static WeakReference<View> HOLDER;

    static View currentGlass() {
        return HOLDER == null ? null : HOLDER.get();
    }

    private static void collect(View v, List<View> out, int depth) {
        if (v == null || depth > 25) return;
        if (CLS_GLASS.equals(v.getClass().getName())) out.add(v);
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                collect(g.getChildAt(i), out, depth + 1);
            }
        }
    }

    private static int overlap(int aStart, int aLen, int bStart, int bLen) {
        int lo = Math.max(aStart, bStart);
        int hi = Math.min(aStart + aLen, bStart + bLen);
        return Math.max(0, hi - lo);
    }

    private static String parentName(View v) {
        ViewParent p = v.getParent();
        return p instanceof View ? ((View) p).getClass().getSimpleName() : "?";
    }

    private static View ancestor(View v, String name, int maxUp) {
        View cur = v;
        int guard = 0;
        while (cur != null && guard++ < maxUp) {
            try {
                if (cur.getId() != View.NO_ID && name.equals(
                        cur.getResources().getResourceEntryName(cur.getId()))) {
                    return cur;
                }
            } catch (Throwable ignored) {
            }
            ViewParent p = cur.getParent();
            cur = (p instanceof View) ? (View) p : null;
        }
        return null;
    }

    private static void mark(String name, String text) {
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

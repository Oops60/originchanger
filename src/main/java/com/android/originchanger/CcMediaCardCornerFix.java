package com.android.originchanger;

import android.graphics.Outline;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.ViewParent;

import java.lang.reflect.Field;

/**
 * 媒体卡圆角 —— 改 OutlineProvider 的半径（真正生效的路径）。
 *
 * ══════════════════════════════════════════════════════════════
 * 决定性实测（2026-12-13，iQOO15 / OriginOS 7，density 4.0）
 * ══════════════════════════════════════════════════════════════
 *
 * 探针把媒体卡整棵子树的 outline 全量 dump 出来，得到：
 *
 *   RelativeLayout 553x562 clip=true op=c rect=[0,0,553,562] R=124.0
 *     ↑ media_parent（media_parent_panel 的兄弟，内容层）
 *
 * 124px / 4.0 = 31dp —— 正好是 vivo 原生默认圆角。
 * 这就是唯一的圆角承载者：它 clipToOutline=true，用 vivo 混淆类
 * `com.originui.core.utils.c` 的 outline 把卡面裁成圆角。
 *
 * ══════════════════════════════════════════════════════════════
 * 已证伪的三条路（别再试）
 * ══════════════════════════════════════════════════════════════
 * ① VivoQsMixMusicContainer.setCustomRadius / updateFilletClipPath /
 *    useTileRadius / setUseG2Corner —— smali 实证方法体全是 return-void。
 * ② VivoEffectHelper.getRadius() —— 实测 NO_HIT，媒体卡从不使用它。
 * ③ 容器自身的 background / fabric 圆角 —— 容器 bg=透明，画不到。
 *
 * ══════════════════════════════════════════════════════════════
 * 本类做法
 * ══════════════════════════════════════════════════════════════
 * 找到媒体卡里 clipToOutline=true 且 outline 半径 > 0 的那层，
 * 换成一个只改半径、其余（bounds/alpha）原样复用的 OutlineProvider。
 *
 * 目标半径 = 28dp（与连接卡一致），来自用户明确要求。
 */
final class CcMediaCardCornerFix {

    private static final String TAG = "CcMediaCorner";

    /** 媒体卡根容器资源名 */
    private static final String N_MIX = "mix_music_container";

    /**
     * 目标圆角：28dp —— 与连接卡完全一致（用户要求「媒体区改成 iOS，也就是连接区用的」）。
     *
     * 机制已验证（2026-12-13）：
     *   极端小值 4dp → 卡片左上角呈锐角转折；
     *   极端大值 50dp → 左上角 60×60 完全露出壁纸。
     *   两张截图的媒体卡区域差分 66020 像素，圆弧形状随半径单调变化，
     *   证明 outline 半径是唯一根因，改这里就够。
     */
    private static final float TARGET_RADIUS_DP = 28f;

    /** 已经处理过的 View，避免每次 layout 重新包装 */
    private static final java.util.Set<View> DONE =
            java.util.Collections.newSetFromMap(
                    new java.util.WeakHashMap<View, Boolean>());

    /** 记录 vivo 原生半径，用于判断是否需要再次覆盖（例如系统改了圆角档位） */
    private static final java.util.Map<View, Float> APPLIED =
            java.util.Collections.synchronizedMap(
                    new java.util.WeakHashMap<View, Float>());

    /**
     * 已经认准的卡片圆角承载者。
     *
     * ⚠ 必须记住它，否则会出现「专辑封面被误改」的问题（2026-12-13 实测）：
     *   第一次 layout 时卡片尺寸还是 0（内容未就绪），只有 media_parent
     *   满足条件；但后续 layout 里封面 ImageView(188x188, R=44.8) 面积
     *   在「0x0 的卡片」面前反而更大，导致 findCornerOwner 误选封面 →
     *   把封面圆角改成了 28dp（原本 44.8px），封面被切坏。
     */
    private static final java.util.Map<View, View> OWNER =
            java.util.Collections.synchronizedMap(
                    new java.util.WeakHashMap<View, View>());

    private static int appliedLog;

    private CcMediaCardCornerFix() {}

    /**
     * 从媒体卡子树里任意 View 出发，找到圆角承载层并改成目标半径。
     *
     * @return true 表示本次确实改动了半径
     */
    static boolean apply(View any, CcBigCardCorner.LogSink sink) {
        if (any == null) return false;
        View root = findAncestorByName(any, N_MIX, 6);
        if (root == null) return false;
        try {
            View target = findCornerOwner(root);
            if (target == null) return false;

            float density = target.getResources().getDisplayMetrics().density;
            final float want = TARGET_RADIUS_DP * density;

            // 已经包过：只在新尺寸/系统刷新后校准一次
            Float last = APPLIED.get(target);
            if (last != null && Math.abs(last - want) < 0.5f) {
                // 仍然确认一次真实半径，防止 vivo 在 layout 后重置 provider
                float cur = readRadius(target);
                if (Math.abs(cur - want) < 0.5f) return false;
            }

            final ViewOutlineProvider original = target.getOutlineProvider();
            final float origRadius = readRadius(target);

            target.setOutlineProvider(new ViewOutlineProvider() {
                @Override
                public void getOutline(View view, Outline outline) {
                    try {
                        if (original != null) {
                            original.getOutline(view, outline);
                        } else {
                            outline.setRoundRect(0, 0, view.getWidth(),
                                    view.getHeight(), want);
                            return;
                        }
                    } catch (Throwable t) {
                        outline.setRoundRect(0, 0, view.getWidth(),
                                view.getHeight(), want);
                        return;
                    }
                    // 只把圆角换成目标值，bounds / alpha 保留 vivo 原样
                    try {
                        float cur = outline.getRadius();
                        if (Math.abs(cur - want) >= 0.5f) {
                            android.graphics.Rect r = new android.graphics.Rect();
                            outline.getRect(r);
                            float alpha = outline.getAlpha();
                            outline.setRoundRect(r, want);
                            if (alpha < 1f) outline.setAlpha(alpha);
                        }
                    } catch (Throwable t) {
                        // 不是圆角矩形（例如 oval）：整体替换
                        outline.setRoundRect(0, 0, view.getWidth(),
                                view.getHeight(), want);
                    }
                }
            });
            if (!target.getClipToOutline()) target.setClipToOutline(true);
            target.invalidateOutline();
            target.invalidate();
            APPLIED.put(target, want);

            if (appliedLog++ < 5) {
                markText("fix-" + appliedLog,
                        "target=" + target.getClass().getSimpleName()
                                + " size=" + target.getWidth() + "x" + target.getHeight()
                                + " origR=" + origRadius
                                + " -> " + want + "px (" + TARGET_RADIUS_DP + "dp)"
                                + " density=" + density
                                + " op=" + (original == null ? "null"
                                        : original.getClass().getName()));
                sink.log(Log.INFO, TAG, "media card corner: " + origRadius
                        + "px -> " + want + "px");
            }
            return true;
        } catch (Throwable t) {
            Safety.fail("media-corner-fix", t);
            return false;
        }
    }

    /**
     * 找圆角承载层。
     *
     * 判据（实测 media_parent：553x562, clip, R=124）：
     *   ① 之前已经认准过 → 直接复用（防止被封面顶掉）
     *   ② clipToOutline=true 且 outline 半径 > 0
     *   ③ **尺寸必须等于卡片根尺寸**（允许 2px 误差）
     *      —— 这一条把专辑封面 ImageView(176/188) 排除掉
     */
    private static View findCornerOwner(View root) {
        // ① 已认准
        View known = OWNER.get(root);
        if (known != null && isValidOwner(known, root)) return known;

        final int rw = root.getWidth(), rh = root.getHeight();
        if (rw <= 0 || rh <= 0) return null;

        View best = null;
        long bestArea = 0;
        java.util.ArrayDeque<View> q = new java.util.ArrayDeque<>();
        q.add(root);
        int guard = 0;
        while (!q.isEmpty() && guard++ < 80) {
            View v = q.poll();
            if (v != null && v.getClipToOutline()) {
                float r = readRadius(v);
                // ③ 尺寸必须与卡片一致
                boolean sizeOk = Math.abs(v.getWidth() - rw) <= 2
                        && Math.abs(v.getHeight() - rh) <= 2;
                if (r > 0.5f && sizeOk) {
                    long area = (long) v.getWidth() * v.getHeight();
                    if (area > bestArea) {
                        bestArea = area;
                        best = v;
                    }
                }
            }
            if (v instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) v;
                for (int i = 0; i < g.getChildCount(); i++) {
                    View ch = g.getChildAt(i);
                    if (ch != null) q.add(ch);
                }
            }
        }
        if (best != null) OWNER.put(root, best);
        return best;
    }

    /** 已认准的承载者是否仍然有效（尺寸没被系统改掉、仍在裁剪）。 */
    private static boolean isValidOwner(View owner, View root) {
        return owner.getWidth() > 0 && owner.getHeight() > 0
                && owner.getClipToOutline();
    }

    /** 读一个 View 当前 outline 的真实圆角半径，失败返回 -1。 */
    private static float readRadius(View v) {
        try {
            ViewOutlineProvider op = v.getOutlineProvider();
            if (op == null) return -1f;
            Outline o = new Outline();
            op.getOutline(v, o);
            return o.getRadius();
        } catch (Throwable t) {
            return -1f;
        }
    }

    private static View findAncestorByName(View v, String name, int maxUp) {
        int guard = 0;
        View cur = v;
        while (cur != null && guard++ < maxUp) {
            try {
                if (cur.getId() != View.NO_ID) {
                    String n = cur.getResources().getResourceEntryName(cur.getId());
                    if (name.equals(n)) return cur;
                }
            } catch (Throwable ignored) {
            }
            ViewParent p = cur.getParent();
            cur = (p instanceof View) ? (View) p : null;
        }
        return null;
    }

    private static void markText(String name, String text) {
        try {
            java.io.File dir = new java.io.File(
                    "/data/user_de/0/com.android.systemui/batteryhollow/");
            if (!dir.exists()) dir.mkdirs();
            java.io.File f = new java.io.File(dir, "bigcorner.mcfix-" + name + ".mark");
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

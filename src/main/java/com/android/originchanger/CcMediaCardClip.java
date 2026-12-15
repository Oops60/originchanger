package com.android.originchanger;

import android.graphics.Canvas;
import android.graphics.Path;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;

import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * 控制中心媒体卡圆角 —— 只改媒体卡，不影响其它组件。
 *
 * ══════════════════════════════════════════════════════════════
 * 定位修正（2026-12-15，UI dump 实测）
 * ══════════════════════════════════════════════════════════════
 * 之前所有方案都在找「553x562 的 RelativeLayout」，但 UI dump 显示：
 *
 *   com.vivo.systemuiplugin:id/mix_music_container   528x562  FrameLayout
 *   com.vivo.musicmixcard:id/media_parent            528x562
 *   com.vivo.musicmixcard:id/media_parent_panel      528x562  RelativeLayout
 *
 * ⚠ 真实宽度是 528，不是 553。553 是带 padding 的外层容器，
 *   按 553 判断会命中错误的层（或压根命中不了）—— 这是之前失败的根因之一。
 *
 * ══════════════════════════════════════════════════════════════
 * 本方案：hook ViewGroup.draw(Canvas) + canvas.clipPath 做裁剪
 * ══════════════════════════════════════════════════════════════
 * 不再依赖 OutlineProvider（HWUI 会缓存 RenderNode，改 outline 刷不掉），
 * 而是在**绘制期直接裁剪 Canvas**：
 *
 *   canvas.save()
 *   canvas.clipPath(超椭圆 Path)
 *   super.draw(canvas)        ← 原逻辑照常绘制
 *   canvas.restore()
 *
 * 这是最底层的裁剪，不受任何缓存影响。
 *
 * ══════════════════════════════════════════════════════════════
 * 为什么隔离干净
 * ══════════════════════════════════════════════════════════════
 * 用**资源 id 精确定位**，不靠尺寸/类名猜：
 *   · com.vivo.musicmixcard:id/media_parent        ← 媒体卡专属资源
 *   · com.vivo.systemuiplugin:id/mix_music_container ← 媒体卡专属资源
 * 这两个 id 只属于媒体卡，其它磁贴/连接区/通知永远不会有。
 */
final class CcMediaCardClip {

    private static final String TAG = "CcMediaCardClip";

    /** 目标圆角（dp）。28dp 与连接区一致。 */
    private static final float TARGET_DP = 28f;

    /** ⚠ 极端值验证：true 时用 1dp（几乎直角），一眼能看出生效没有。 */
    private static final boolean EXTREME_TEST = true;
    private static final float EXTREME_DP = 1f;

    /** 媒体卡专属资源名（两个 APK 各一个，任一命中即可）。 */
    private static final String[] TARGET_IDS = {
            "com.vivo.musicmixcard:id/media_parent",
            "com.vivo.musicmixcard:id/media_parent_panel",
            "com.vivo.systemuiplugin:id/mix_music_container",
    };

    /** 超椭圆指数（iOS squircle）。 */
    private static final float G2_N = 2.6f;

    private static int hitCount;

    /** 已解析到的资源 id 集合。 */
    private static int[] sTargetIds;
    private static String[] sTargetNames;

    private CcMediaCardClip() {}

    static void install(final XposedInterface xposed, final ClassLoader cl,
                        final CcBigCardCorner.LogSink sink) {
        if (xposed == null) return;
        try {
            // ⚠ ViewGroup 不重写 draw(Canvas)，方法在 View 上
            //   （实测 2026-12-15：NoSuchMethodException: android.view.ViewGroup.draw）
            Class<?> viewCls = Class.forName("android.view.View", false, cl);
            Method draw = viewCls.getDeclaredMethod("draw", Canvas.class);
            draw.setAccessible(true);

            xposed.hook(draw).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    try {
                        Object self = chain.getThisObject();
                        Object a0 = chain.getArg(0);
                        if (self instanceof View && a0 instanceof Canvas) {
                            View v = (View) self;
                            if (isMediaCard(v)) {
                                return drawClipped(chain, v, (Canvas) a0);
                            }
                        }
                    } catch (Throwable t) {
                        Safety.fail("media-clip", t);
                    }
                    return chain.proceed();
                }
            });

            sink.log(Log.INFO, TAG, "installed, media card -> "
                    + (EXTREME_TEST ? EXTREME_DP : TARGET_DP) + "dp"
                    + (EXTREME_TEST ? " [EXTREME]" : ""));
            markText("installed", "ok dp=" + (EXTREME_TEST ? EXTREME_DP : TARGET_DP)
                    + " extreme=" + EXTREME_TEST);
        } catch (Throwable t) {
            markText("installfail", String.valueOf(t));
            sink.log(Log.WARN, TAG, "skip: " + t);
        }
    }

    /** 用资源 id 判断是不是媒体卡（精确，不靠尺寸猜）。 */
    private static boolean isMediaCard(View v) {
        int id = v.getId();
        if (id == View.NO_ID) return false;

        // ── 路线 A：按 id 反查资源名（最可靠，不依赖跨包 getIdentifier）──
        try {
            String name = v.getResources().getResourceName(id);
            if (name != null) {
                for (String t : TARGET_IDS) {
                    if (t.equals(name)) {
                        if (hitNameLog++ < 5) markText("match-" + hitNameLog,
                                "id=" + id + " name=" + name
                                        + " size=" + v.getWidth() + "x" + v.getHeight());
                        return true;
                    }
                }
                // 名字里带 media_parent / mix_music_container 也算
                if (name.endsWith(":id/media_parent")
                        || name.endsWith(":id/media_parent_panel")
                        || name.endsWith(":id/mix_music_container")) {
                    if (hitNameLog++ < 5) markText("match-" + hitNameLog,
                            "id=" + id + " name=" + name + " (suffix)");
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }

        // ── 路线 B：预先解析好的 id 集合 ──
        if (sTargetIds == null) resolveIds(v);
        if (sTargetIds != null && sTargetIds.length > 0) {
            for (int t : sTargetIds) {
                if (t == id) return true;
            }
        }
        return false;
    }

    private static int hitNameLog;

    /** 用当前进程的 Resources 解析资源 id（可能拿不到，靠路线 A 兜底）。 */
    private static synchronized void resolveIds(View v) {
        if (sTargetIds != null) return;
        try {
            android.content.res.Resources res = v.getResources();
            int[] ids = new int[TARGET_IDS.length];
            String[] names = new String[TARGET_IDS.length];
            int n = 0;
            for (String full : TARGET_IDS) {
                int colon = full.indexOf(":id/");
                if (colon < 0) continue;
                String resPkg = full.substring(0, colon);
                String name = full.substring(colon + 4);
                // 先试 resPkg，再试 com.android.systemui（同进程共享）
                int id = res.getIdentifier(name, "id", resPkg);
                if (id == 0) id = res.getIdentifier(name, "id", "com.android.systemui");
                if (id != 0) {
                    ids[n] = id;
                    names[n] = full;
                    n++;
                }
            }
            int[] out = new int[n];
            String[] outN = new String[n];
            System.arraycopy(ids, 0, out, 0, n);
            System.arraycopy(names, 0, outN, 0, n);
            sTargetIds = out;
            sTargetNames = outN;
            markText("resolved", "ids=" + n + " " + java.util.Arrays.toString(outN)
                    + " (fallback to getResourceName)");
        } catch (Throwable t) {
            markText("resolvefail", String.valueOf(t));
            sTargetIds = new int[0];
        }
    }

    /** 裁剪 Canvas 后绘制。 */
    private static Object drawClipped(XposedInterface.Chain chain, View vg,
                                      Canvas canvas) throws Throwable {
        float density = vg.getResources().getDisplayMetrics().density;
        float useDp = EXTREME_TEST ? EXTREME_DP : TARGET_DP;
        float radius = useDp * density;

        Path path = buildSquirclePath(vg.getWidth(), vg.getHeight(), radius);

        if (hitCount++ < 30) {
            markText("hit-" + hitCount,
                    "id=" + idName(vg.getId())
                            + " size=" + vg.getWidth() + "x" + vg.getHeight()
                            + " radius=" + radius + "px (" + useDp + "dp)"
                            + " extreme=" + EXTREME_TEST
                            + "\n  chain=" + chainOf(vg));
        }

        canvas.save();
        try {
            canvas.clipPath(path);
        } catch (Throwable ignored) {
        }
        try {
            return chain.proceed();
        } finally {
            canvas.restore();
        }
    }

    /**
     * 构建超椭圆（iOS squircle）Path。
     *
     *   x = sign(cosθ) · |cosθ|^(2/n)
     *   y = sign(sinθ) · |sinθ|^(2/n)
     *
     * 采样 91 点覆盖 0-90°，n=2.6 是 iOS 默认。
     */
    private static Path buildSquirclePath(int w, int h, float radius) {
        Path path = new Path();
        float maxR = Math.min(w, h) / 2f;
        float r = Math.min(radius, maxR);
        if (r <= 0.5f) {
            path.addRect(0, 0, w, h, Path.Direction.CW);
            return path;
        }
        float cx, cy;
        float exp = 2f / G2_N;

        // 右上角
        cx = w - r; cy = r;
        appendCorner(path, cx, cy, r, exp, 0);
        // 右下角
        cx = w - r; cy = h - r;
        appendCorner(path, cx, cy, r, exp, 1);
        // 左下角
        cx = r; cy = h - r;
        appendCorner(path, cx, cy, r, exp, 2);
        // 左上角
        cx = r; cy = r;
        appendCorner(path, cx, cy, r, exp, 3);
        path.close();
        return path;
    }

    /**
     * 追加一个角的超椭圆曲线。
     * quadrant: 0=右上 1=右下 2=左下 3=左上
     */
    private static void appendCorner(Path path, float cx, float cy, float r,
                                     float exp, int quadrant) {
        final int STEPS = 24;
        float base;
        switch (quadrant) {
            case 0: base = -90f; break;   // 右上：-90 → 0
            case 1: base = 0f;   break;   // 右下：0 → 90
            case 2: base = 90f;  break;   // 左下：90 → 180
            default: base = 180f; break;  // 左上：180 → 270
        }
        for (int i = 0; i <= STEPS; i++) {
            double deg = base + (i * 90.0 / STEPS);
            double rad = Math.toRadians(deg);
            double c = Math.cos(rad);
            double s = Math.sin(rad);
            float x = cx + r * (float) (Math.signum(c) * Math.pow(Math.abs(c), exp));
            float y = cy + r * (float) (Math.signum(s) * Math.pow(Math.abs(s), exp));
            if (i == 0 && quadrant == 0) {
                path.moveTo(x, y);
            } else {
                path.lineTo(x, y);
            }
        }
    }

    private static String idName(int id) {
        if (sTargetIds == null || sTargetNames == null) return String.valueOf(id);
        for (int i = 0; i < sTargetIds.length; i++) {
            if (sTargetIds[i] == id) return sTargetNames[i];
        }
        return "0x" + Integer.toHexString(id);
    }

    private static String chainOf(View v) {
        StringBuilder sb = new StringBuilder();
        View cur = v;
        int guard = 0;
        while (cur != null && guard++ < 8) {
            String n = cur.getClass().getName();
            int i = n.lastIndexOf('.');
            sb.append(i >= 0 ? n.substring(i + 1) : n);
            sb.append("(").append(cur.getWidth()).append('x').append(cur.getHeight()).append(")");
            android.view.ViewParent p = cur.getParent();
            cur = (p instanceof View) ? (View) p : null;
            if (cur != null) sb.append(" <- ");
        }
        return sb.toString();
    }

    private static void markText(String name, String text) {
        try {
            java.io.File dir = new java.io.File(
                    "/data/user_de/0/com.android.systemui/batteryhollow/");
            if (!dir.exists()) dir.mkdirs();
            java.io.FileWriter w = new java.io.FileWriter(
                    new java.io.File(dir, "bigcorner.mediaclip-" + name + ".mark"));
            try {
                w.write(text == null ? "null" : text);
            } finally {
                w.close();
            }
        } catch (Throwable ignored) {
        }
    }
}

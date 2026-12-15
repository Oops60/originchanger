package com.android.originchanger;

import android.graphics.Canvas;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Region;
import android.util.Log;
import android.view.View;

import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * 媒体卡圆角 —— 第 6 版：在 draw 之后用 clipPath + 重绘覆盖（基于上色验证）。
 *
 * ══════════════════════════════════════════════════════════════
 * 关键实证（2026-12-15 上色探针，截图取证）
 * ══════════════════════════════════════════════════════════════
 * hook View.draw(Canvas)，命中媒体卡后 chain.proceed() 再 drawColor(RED)：
 *   → **媒体卡变红，且只有它变红**（截图确认）
 *   → 说明：① 这一层就是屏幕上的层 ② draw 里的 Canvas 操作真的生效
 *
 * 而同一层的 OutlineProvider 改了 radius 却完全没效果
 * （日志 orig=124.0 -> 4.0 确实执行，屏幕不变）。
 *
 * 结论：Outline 是 RenderNode 属性，HWUI 认为几何没变就不重建；
 *      而 draw() 里的 Canvas 操作是即时的，每帧都生效。
 *
 * ══════════════════════════════════════════════════════════════
 * 本方案
 * ══════════════════════════════════════════════════════════════
 * 在 draw() 里：proceed() 正常画完内容 → 用「外圆角、内直角」的挖孔 Path
 * 以 DIFFERENCE 模式裁掉四角区域 → 用卡片背景色重填四角，把原来的
 * 大圆角区域盖成新的小圆角。
 *
 * 为什么要重填而不是只裁剪：
 *   裁剪只影响之后的绘制，已经画上去的内容裁不掉。
 *   必须用背景色把四角区域盖住，才能让圆角看起来变小。
 *
 * ══════════════════════════════════════════════════════════════
 * 判定条件（与上色探针完全一致，已实证命中正确层）
 * ══════════════════════════════════════════════════════════════
 *   553x562 + clipToOutline=true + outlineProvider 是 originui 的 c
 */
final class CcMediaClipRedraw {

    private static final String TAG = "CcMediaClipRedraw";

    /** 目标圆角（dp）。28dp 与连接区一致。 */
    private static final float TARGET_DP = 28f;

    /** ⚠ 极端值验证：true 时用 1dp（几乎直角）。 */
    private static final boolean EXTREME_TEST = true;
    private static final float EXTREME_DP = 1f;

    /** 媒体卡尺寸。 */
    private static final int CARD_W = 553;
    private static final int CARD_H = 562;

    /** 卡片背景色（深色主题）。从截图采样得到，约为 #2B2B2B 系。 */
    private static final int CARD_BG = 0xFF2A2A2A;

    /** 🔴 验证模式：true 时用纯红填四角，一眼看出有没有生效。 */
    private static final boolean RED_TEST = false;

    private static int hitCount;
    private static final Path PATH = new Path();
    private static final Path CUT = new Path();
    private static final RectF RECT = new RectF();
    private static final android.graphics.Paint PAINT = new android.graphics.Paint(
            android.graphics.Paint.ANTI_ALIAS_FLAG);

    private CcMediaClipRedraw() {}

    static void install(final XposedInterface xposed, final ClassLoader cl,
                        final CcBigCardCorner.LogSink sink) {
        if (xposed == null) return;
        try {
            Class<?> viewCls = Class.forName("android.view.View", false, cl);
            Method draw = viewCls.getDeclaredMethod("draw", Canvas.class);
            draw.setAccessible(true);

            xposed.hook(draw).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object r = null;
                    View v = null;
                    Canvas cv = null;
                    try {
                        Object self = chain.getThisObject();
                        Object a0 = chain.getArg(0);
                        if (self instanceof View && a0 instanceof Canvas) {
                            v = (View) self;
                            cv = (Canvas) a0;
                        }
                    } catch (Throwable ignored) {
                    }

                    boolean isCard = v != null && cv != null && isMediaCard(v);

                    // 正常绘制
                    r = chain.proceed();

                    // 再挖圆角
                    if (isCard) {
                        try {
                            cutCorners(v, cv);
                        } catch (Throwable t) {
                            Safety.fail("media-clip-redraw", t);
                        }
                    }
                    return r;
                }
            });

            sink.log(Log.INFO, TAG, "installed, target="
                    + (EXTREME_TEST ? EXTREME_DP : TARGET_DP) + "dp"
                    + (EXTREME_TEST ? " [EXTREME]" : ""));
            markText("installed", "ok dp=" + (EXTREME_TEST ? EXTREME_DP : TARGET_DP)
                    + " extreme=" + EXTREME_TEST);
        } catch (Throwable t) {
            markText("installfail", String.valueOf(t));
            sink.log(Log.WARN, TAG, "skip: " + t);
        }
    }

    /**
     * 挖掉四角。
     *
     * ⚠ 关键认知（2026-12-15）：
     *   之前用 CARD_BG(深灰) 填四角 → 深色壁纸下看不出变化，以为没生效。
     *   实际上 drawPath 是好的，是填充色选错了。
     *
     *   正确做法：用 CLEAR 把「新圆角之外」挖成透明，让壁纸透出来。
     *   卡片内容原本就被 clipToOutline 限制在旧的大圆角内，
     *   清掉旧圆角和新圆角之间的月牙区域后，视觉上圆角就变小了。
     */
    private static void cutCorners(View v, Canvas cv) {
        int w = v.getWidth();
        int h = v.getHeight();
        float density = v.getResources().getDisplayMetrics().density;
        float useDp = EXTREME_TEST ? EXTREME_DP : TARGET_DP;
        float radius = useDp * (density > 0 ? density : 4f);

        if (w <= 0 || h <= 0 || radius <= 0.5f) return;

        if (RED_TEST) {
            // 验证模式：红色方块，确认位置/时机（已验证通过）
            PAINT.setColor(0xFFFF0000);
            PAINT.setStyle(android.graphics.Paint.Style.FILL);
            PAINT.setXfermode(null);
            float r = 112f;
            cv.drawRect(0, 0, r, r, PAINT);
            cv.drawRect(w - r, 0, w, r, PAINT);
            cv.drawRect(0, h - r, r, h, PAINT);
            cv.drawRect(w - r, h - r, w, h, PAINT);
        } else {
            // 正式模式：清除「新圆角之外」的所有区域 → 透明 → 壁纸透出
            PATH.reset();
            RECT.set(0, 0, w, h);
            PATH.addRect(RECT, Path.Direction.CW);

            CUT.reset();
            CUT.addRoundRect(RECT, radius, radius, Path.Direction.CW);

            PATH.op(CUT, Path.Op.DIFFERENCE);   // 矩形减去新圆角矩形

            PAINT.setColor(0x00000000);
            PAINT.setStyle(android.graphics.Paint.Style.FILL);
            PAINT.setXfermode(new android.graphics.PorterDuffXfermode(
                    android.graphics.PorterDuff.Mode.CLEAR));
            cv.drawPath(PATH, PAINT);
            PAINT.setXfermode(null);
        }

        if (hitCount++ < 20) {
            markText("cut-" + hitCount,
                    "size=" + w + "x" + h
                            + " radius=" + radius + "px (" + useDp + "dp)"
                            + " density=" + density
                            + " mode=" + (RED_TEST ? "RED" : "CLEAR")
                            + " extreme=" + EXTREME_TEST);
        }
    }

    /** 与上色探针完全一致的判定（已实证命中正确层）。 */
    private static boolean isMediaCard(View v) {
        if (v.getWidth() != CARD_W || v.getHeight() != CARD_H) return false;
        if (!v.getClipToOutline()) return false;
        android.view.ViewOutlineProvider p = v.getOutlineProvider();
        if (p == null) return false;
        return p.getClass().getName().contains("originui.core.utils");
    }

    private static void markText(String name, String text) {
        try {
            java.io.File dir = new java.io.File(
                    "/data/user_de/0/com.android.systemui/batteryhollow/");
            if (!dir.exists()) dir.mkdirs();
            java.io.FileWriter w = new java.io.FileWriter(
                    new java.io.File(dir, "bigcorner.mediaclipredraw-" + name + ".mark"));
            try {
                w.write(text == null ? "null" : text);
            } finally {
                w.close();
            }
        } catch (Throwable ignored) {
        }
    }
}

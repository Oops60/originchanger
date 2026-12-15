package com.android.originchanger;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.util.Log;
import android.view.View;

import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * 媒体卡上色探针 —— 验证我改的到底是不是屏幕上那一层。
 *
 * ══════════════════════════════════════════════════════════════
 * 为什么要做这个
 * ══════════════════════════════════════════════════════════════
 * 前五版都出现同一个现象：日志证明改了（124.0 -> 4.0 确实执行），
 * 但屏幕完全没变化。这有两种可能：
 *   A) 改的层不是屏幕上显示的那层（改了影子）
 *   B) 改的层是对的，但 Outline/Canvas 被硬件层缓存吃掉
 *
 * 用「上色」能一刀切开：
 *   · 如果媒体卡变红 → 层是对的，问题在 outline 缓存
 *   · 如果媒体卡不变 → 层就是错的，一直在改影子
 *
 * ══════════════════════════════════════════════════════════════
 * 实现
 * ══════════════════════════════════════════════════════════════
 * hook View.draw(Canvas)：命中媒体卡后，先 chain.proceed() 正常绘制，
 * 再用 drawColor 盖一层半透明红。半透明是为了还能看到卡片内容。
 *
 * 只认 553x562 + clipToOutline=true + provider 是 originui 的 c —— 三重条件，
 * 与 CcMediaOutlineHook 完全一致的判定，确保测的是同一层。
 */
final class CcMediaTintProbe {

    private static final String TAG = "CcMediaTint";

    /** 上色模式：true = 纯色覆盖，false = 半透明叠加。 */
    private static final boolean SOLID = false;

    /** 上色颜色。 */
    private static final int TINT = 0xFFFF0000;     // 红

    /** 媒体卡尺寸。 */
    private static final int CARD_W = 553;
    private static final int CARD_H = 562;

    private static int hitCount;
    private static final Paint PAINT = new Paint();

    private CcMediaTintProbe() {}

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
                    boolean tint = false;
                    View v = null;
                    Canvas cv = null;
                    try {
                        Object self = chain.getThisObject();
                        Object a0 = chain.getArg(0);
                        if (self instanceof View && a0 instanceof Canvas) {
                            v = (View) self;
                            cv = (Canvas) a0;
                            tint = isMediaCard(v);
                        }
                    } catch (Throwable ignored) {
                    }

                    // 先正常绘制
                    r = chain.proceed();

                    // 再盖颜色
                    if (tint && v != null && cv != null) {
                        try {
                            PAINT.setColor(TINT);
                            PAINT.setAlpha(SOLID ? 255 : 120);
                            cv.drawRect(0, 0, v.getWidth(), v.getHeight(), PAINT);
                            if (hitCount++ < 20) {
                                markText("tinted-" + hitCount,
                                        "size=" + v.getWidth() + "x" + v.getHeight()
                                                + " clip=" + v.getClipToOutline()
                                                + " solid=" + SOLID
                                                + "\n  chain=" + chainOf(v));
                            }
                        } catch (Throwable t) {
                            Safety.fail("media-tint", t);
                        }
                    }
                    return r;
                }
            });

            sink.log(Log.INFO, TAG, "installed, tint media card with 0x"
                    + Integer.toHexString(TINT) + " solid=" + SOLID);
            markText("installed", "ok solid=" + SOLID);
        } catch (Throwable t) {
            markText("installfail", String.valueOf(t));
            sink.log(Log.WARN, TAG, "skip: " + t);
        }
    }

    /** 与 CcMediaOutlineHook 完全一致的判定。 */
    private static boolean isMediaCard(View v) {
        if (v.getWidth() != CARD_W || v.getHeight() != CARD_H) return false;
        if (!v.getClipToOutline()) return false;
        android.view.ViewOutlineProvider p = v.getOutlineProvider();
        if (p == null) return false;
        return p.getClass().getName().contains("originui.core.utils");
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
                    new java.io.File(dir, "bigcorner.mediatint-" + name + ".mark"));
            try {
                w.write(text == null ? "null" : text);
            } finally {
                w.close();
            }
        } catch (Throwable ignored) {
        }
    }
}

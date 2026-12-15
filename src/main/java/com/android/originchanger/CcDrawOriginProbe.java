package com.android.originchanger;

import android.graphics.Canvas;
import android.graphics.Rect;
import android.util.Log;
import android.view.View;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * 圆角源头探针：找出「媒体卡的可见圆角究竟是谁画的」。
 *
 * ══════════════════════════════════════════════════════════════
 * 已确认的事实（避免重复走弯路）
 * ══════════════════════════════════════════════════════════════
 * 1. 所有组件圆角原本都是 124px = 31dp（实测 canvasClipPath 探针）。
 * 2. VivoEffectHelper.resizePath(FFFFFF) 的 p5/p6 已被改成 112，
 *    日志确认命中 553x562（媒体卡），**但屏幕上看不出变化**。
 * 3. VivoEffectHelper.tileRadius 也被改成 112，clip-553 日志读到 112，
 *    **屏幕依然不变**。
 * 4. 媒体卡的祖先链里没有任何圆角代码
 *    （VivoQsMixMusicContainer / VivoSuperQSTileCustomViewImpl /
 *     VivoBaseQSTileViewImpl 全都没有）。
 *
 * 结论：圆角不是 VivoEffectHelper 画的，也不是祖先 View 的代码画的。
 * 必须找出真正绘制它的那一层。
 *
 * ══════════════════════════════════════════════════════════════
 * 本探针做什么（只观察，不修改）
 * ══════════════════════════════════════════════════════════════
 * hook View.draw(Canvas)，仅针对 553x562 这一层：
 *   · draw 前记录 canvas 的 clipBounds（如果已被裁成圆角，会有表现）
 *   · draw 后记录一次
 *   · 记录该 View 是否有 background、outlineProvider、clipToOutline
 * 用来判断圆角是在这一层的绘制里产生，还是由父级 canvas 裁剪造成。
 */
final class CcDrawOriginProbe {

    private static final String TAG = "CcDrawOrigin";

    private static final String CLS_VIEW = "android.view.View";

    private static int traced;

    private CcDrawOriginProbe() {}

    static void install(final XposedInterface xposed, final ClassLoader cl,
                        final CcBigCardCorner.LogSink sink) {
        if (xposed == null) return;
        try {
            Class<?> viewCls = Class.forName(CLS_VIEW, false, cl);
            Method draw = viewCls.getDeclaredMethod("draw", Canvas.class);
            draw.setAccessible(true);
            xposed.hook(draw).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object self = chain.getThisObject();
                    if (!(self instanceof View) || traced >= 40) {
                        return chain.proceed();
                    }
                    View v = (View) self;
                    int w = v.getWidth();
                    int h = v.getHeight();
                    // 观察媒体卡整条父链：553x562 与 608x656（GridItemContainer）
                    boolean interesting = (w == 553 && h == 562)
                            || (w == 608 && h == 656)
                            || (w == 528 && h == 562);
                    if (!interesting) {
                        return chain.proceed();
                    }
                    Object a0 = chain.getArg(0);
                    if (!(a0 instanceof Canvas)) {
                        return chain.proceed();
                    }
                    Canvas c = (Canvas) a0;
                    int n = ++traced;

                    String before = describe(c);
                    Object r = chain.proceed();
                    String after = describe(c);

                    markText("draw-" + n,
                            "cls=" + v.getClass().getName()
                            + "\n  bg=" + (v.getBackground() == null
                                    ? "null" : v.getBackground().getClass().getSimpleName())
                            + " clipToOutline=" + v.getClipToOutline()
                            + " outlineProvider=" + (v.getOutlineProvider() == null
                                    ? "null"
                                    : v.getOutlineProvider().getClass().getName())
                            + "\n  outline=" + describeOutline(v)
                            + "\n  canvas BEFORE " + before
                            + "\n  canvas AFTER  " + after);
                    return r;
                }
            });
            sink.log(Log.INFO, TAG, "draw probe installed");
            markText("installed", "ok");
        } catch (Throwable t) {
            markText("installfail", String.valueOf(t));
            sink.log(Log.WARN, TAG, "skip: " + t);
        }
    }

    private static String describe(Canvas c) {
        try {
            Rect b = c.getClipBounds();
            return "clip=" + (b == null ? "null"
                    : "[" + b.left + "," + b.top + "," + b.right + "," + b.bottom + "]")
                    + " w=" + (b == null ? -1 : b.width())
                    + " h=" + (b == null ? -1 : b.height());
        } catch (Throwable t) {
            return "err";
        }
    }

    private static String describeOutline(View v) {
        try {
            android.view.ViewOutlineProvider p = v.getOutlineProvider();
            if (p == null) return "no provider";
            android.graphics.Outline o = new android.graphics.Outline();
            p.getOutline(v, o);
            StringBuilder sb = new StringBuilder();
            sb.append("radius=").append(o.getRadius());
            android.graphics.Rect r = new android.graphics.Rect();
            if (o.getRect(r)) {
                sb.append(" rect=[").append(r.left).append(',').append(r.top)
                  .append(',').append(r.right).append(',').append(r.bottom).append(']');
            }
            sb.append(" alpha=").append(o.getAlpha());
            return sb.toString();
        } catch (Throwable t) {
            return "err " + t;
        }
    }

    private static Field field(Class<?> c, String name) {
        Class<?> cur = c;
        while (cur != null) {
            try {
                Field f = cur.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (Throwable ignored) {
                cur = cur.getSuperclass();
            }
        }
        return null;
    }

    private static void markText(String name, String text) {
        try {
            java.io.File dir = new java.io.File(
                    "/data/user_de/0/com.android.systemui/batteryhollow/");
            if (!dir.exists()) dir.mkdirs();
            java.io.FileWriter w = new java.io.FileWriter(
                    new java.io.File(dir, "bigcorner.drawprobe-" + name + ".mark"));
            try {
                w.write(text == null ? "null" : text);
            } finally {
                w.close();
            }
        } catch (Throwable ignored) {
        }
    }
}

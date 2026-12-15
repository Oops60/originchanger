package com.android.originchanger;

import android.graphics.Canvas;
import android.graphics.Outline;
import android.util.Log;
import android.view.View;
import android.view.ViewOutlineProvider;

import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * 连接区圆角探针 —— 查清 VivoSuperQSConnectGroupTileViewImpl 的可见圆角由谁决定。
 *
 * 背景（2026-12-15 实测）：
 *   媒体卡通过 getTileClipRadiusValue() 在创建期给值 → 生效。
 *   但把连接区也纳入同一条判定后（CONNECT orig=124 -> 4px 确实返回了），
 *   屏幕上连接区**完全没变**。
 *   ⇒ 连接区的可见圆角不走 tileRadius 这条路。
 *
 * 本探针 hook View.draw(Canvas)，命中「祖先里有 VivoSuperQSConnectGroupTileViewImpl」
 * 的每一层，打印：
 *   size / clipToOutline / outlineProvider 类名 / outline radius / 是否 G2
 * 由此确定：是 outline 驱动，还是 canvas clipPath 驱动。
 */
final class CcConnectProbe {

    private static final String TAG = "CcConnectProbe";

    private static int hitCount;

    private CcConnectProbe() {}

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
                    try {
                        Object self = chain.getThisObject();
                        Object a0 = chain.getArg(0);
                        if (self instanceof View && a0 instanceof Canvas) {
                            View v = (View) self;
                            if (inConnectGroup(v) && hitCount < 40) {
                                dump(v, hitCount++);
                            }
                        }
                    } catch (Throwable t) {
                        Safety.fail("connect-probe", t);
                    }
                    return chain.proceed();
                }
            });

            sink.log(Log.INFO, TAG, "installed");
            markText("installed", "ok");
        } catch (Throwable t) {
            markText("installfail", String.valueOf(t));
            sink.log(Log.WARN, TAG, "skip: " + t);
        }
    }

    /** 祖先链里有没有连接组。 */
    private static boolean inConnectGroup(View v) {
        View cur = v;
        int guard = 0;
        while (cur != null && guard++ < 10) {
            String n = cur.getClass().getName();
            if (n.contains("ConnectGroup") || n.contains("ConnectTile")) return true;
            android.view.ViewParent p = cur.getParent();
            cur = (p instanceof View) ? (View) p : null;
        }
        return false;
    }

    private static void dump(View v, int idx) {
        StringBuilder sb = new StringBuilder();
        sb.append("cls=").append(simple(v.getClass().getName()))
                .append(" size=").append(v.getWidth()).append('x').append(v.getHeight())
                .append(" clip=").append(v.getClipToOutline());

        ViewOutlineProvider p = null;
        try {
            p = v.getOutlineProvider();
        } catch (Throwable ignored) {
        }
        sb.append(" provider=").append(p == null ? "null" : simple(p.getClass().getName()));

        if (v.getClipToOutline()) {
            try {
                Outline o = new Outline();
                p.getOutline(v, o);
                sb.append(" outlineRadius=").append(o.getRadius());
                sb.append(" alpha=").append(o.getAlpha());
                android.graphics.Rect r = new android.graphics.Rect();
                if (o.getRect(r)) {
                    sb.append(" rect=").append(r.toShortString());
                }
            } catch (Throwable t) {
                sb.append(" outlineErr=").append(t);
            }
        }

        sb.append("\n  id=").append(resName(v));
        sb.append("\n  chain=").append(chainOf(v));
        markText("layer-" + idx, sb.toString());
    }

    private static String resName(View v) {
        try {
            return v.getResources().getResourceName(v.getId());
        } catch (Throwable ignored) {
            return "0x" + Integer.toHexString(v.getId());
        }
    }

    private static String simple(String n) {
        int i = n.lastIndexOf('.');
        return i >= 0 ? n.substring(i + 1) : n;
    }

    private static String chainOf(View v) {
        StringBuilder sb = new StringBuilder();
        View cur = v;
        int guard = 0;
        while (cur != null && guard++ < 9) {
            sb.append(simple(cur.getClass().getName()))
                    .append('(').append(cur.getWidth()).append('x')
                    .append(cur.getHeight()).append(')');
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
                    new java.io.File(dir, "bigcorner.connectprobe-" + name + ".mark"));
            try {
                w.write(text == null ? "null" : text);
            } finally {
                w.close();
            }
        } catch (Throwable ignored) {
        }
    }
}

package com.android.originchanger;

import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * 媒体卡圆角溯源 —— 找"可见圆角"到底由谁画出来。
 *
 * 背景：改 media_parent 的 OutlineProvider 半径（124→16px），
 * 日志确认改了，但用户看界面**毫无变化**。说明那层 outline 不是
 * 可见圆角的来源。可见圆角只可能来自：
 *   ① 某个 View 的 background drawable（GradientDrawable 的 cornerRadius）
 *   ② 某个 View 自己 onDraw / 用硬件层画的
 *   ③ vivo 材质引擎（VivoEffectView）在别处画的
 *
 * 本类把媒体卡整棵子树里**每个有背景的 View** 的背景类型、类型、圆角、
 * 尺寸、padding、前景全部落盘，一次看清。
 */
final class CcMediaRadiusTrace {

    private static final String TAG = "CcMediaRadius";
    private static final String N_MIX = "mix_music_container";
    private static final int MAX_PROBES = 2;
    private static int probes;

    private CcMediaRadiusTrace() {}

    static void traceFrom(View any, CcBigCardCorner.LogSink sink) {
        if (any == null || probes >= MAX_PROBES) return;
        View root = ancestor(any, N_MIX, 6);
        if (root == null) return;
        probes++;
        try {
            StringBuilder sb = new StringBuilder();
            sb.append("root=").append(root.getClass().getSimpleName())
              .append(' ').append(w(root)).append('x').append(h(root))
              .append("\n");
            walk(root, 0, sb);
            mark("trace-" + probes, sb.toString());
            sink.log(Log.INFO, TAG, "media trace:\n" + sb);
        } catch (Throwable t) {
            mark("trace-fail", String.valueOf(t));
        }
    }

    private static void walk(View v, int depth, StringBuilder sb) {
        if (depth > 5) return;
        indent(sb, depth);
        sb.append(v.getClass().getSimpleName()).append(' ')
          .append(w(v)).append('x').append(h(v));
        String id = idName(v);
        if (!id.isEmpty()) sb.append(" id=").append(id);

        Drawable bg = v.getBackground();
        sb.append(" bg=").append(bg == null ? "-" : bg.getClass().getSimpleName());
        if (bg instanceof GradientDrawable) {
            sb.append("(grad) r=").append(gradRadius((GradientDrawable) bg));
        }
        Drawable fg = v.getForeground();
        if (fg != null) sb.append(" fg=").append(fg.getClass().getSimpleName());

        sb.append(" clip=").append(v.getClipToOutline());
        sb.append(" op=").append(v.getOutlineProvider() == null ? "-"
                : v.getOutlineProvider().getClass().getSimpleName());
        sb.append(" elev=").append(v.getElevation());
        sb.append(" pad=").append(v.getPaddingLeft()).append('/')
          .append(v.getPaddingTop());

        // 反射：有没有 vivo 自己的圆角字段
        String cf = cornerFields(v);
        if (!cf.isEmpty()) sb.append(" [").append(cf).append(']');
        sb.append('\n');

        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < Math.min(g.getChildCount(), 12); i++) {
                View ch = g.getChildAt(i);
                if (ch != null) walk(ch, depth + 1, sb);
            }
        }
    }

    /** 读 GradientDrawable 的圆角（任意角）。 */
    private static float gradRadius(GradientDrawable d) {
        try {
            Field f = GradientDrawable.class.getDeclaredField("mGradientState");
            f.setAccessible(true);
            Object st = f.get(d);
            if (st == null) return -1;
            Field r = st.getClass().getDeclaredField("mRadius");
            r.setAccessible(true);
            Object v = r.get(st);
            return v instanceof Float ? (Float) v : -1;
        } catch (Throwable t) {
            return -1;
        }
    }

    /** 反射找 object 上名字含 corner/radius/fillet 的字段值。 */
    private static String cornerFields(View v) {
        StringBuilder sb = new StringBuilder();
        try {
            for (Class<?> c = v.getClass(); c != null && c != Object.class;
                 c = c.getSuperclass()) {
                for (Field f : c.getDeclaredFields()) {
                    String n = f.getName().toLowerCase();
                    if (!n.contains("corner") && !n.contains("radius")
                            && !n.contains("fillet")) continue;
                    try {
                        f.setAccessible(true);
                        Object val = f.get(v);
                        if (sb.length() > 0) sb.append(", ");
                        sb.append(f.getName()).append('=').append(val);
                    } catch (Throwable ignored) {
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return sb.toString();
    }

    private static int w(View v) { return v.getWidth(); }
    private static int h(View v) { return v.getHeight(); }

    private static String idName(View v) {
        try {
            if (v.getId() == View.NO_ID) return "";
            return v.getResources().getResourceEntryName(v.getId());
        } catch (Throwable t) {
            return "";
        }
    }

    private static void indent(StringBuilder sb, int n) {
        for (int i = 0; i < n; i++) sb.append("  ");
    }

    private static View ancestor(View v, String name, int maxUp) {
        int guard = 0;
        View cur = v;
        while (cur != null && guard++ < maxUp) {
            if (name.equals(idName(cur))) return cur;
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
            java.io.FileWriter wr = new java.io.FileWriter(f);
            try {
                wr.write(text == null ? "null" : text);
            } finally {
                wr.close();
            }
        } catch (Throwable ignored) {
        }
    }
}

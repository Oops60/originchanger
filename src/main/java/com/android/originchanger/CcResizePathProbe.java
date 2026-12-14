package com.android.originchanger;

import android.util.Log;
import android.view.View;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * 圆角研究探针：**只观察，不改任何值**。
 *
 * ══════════════════════════════════════════════════════════════
 * 为什么是 resizePath(FFFFFF)
 * ══════════════════════════════════════════════════════════════
 * smali 实证的完整链路（VivoEffectHelper）：
 *
 *   resizePath(FFFF)                       ← 4 参版
 *     → getRadius()                          取 rx / ry
 *       （只有 isCircle 分支特殊，其它读全局资源）
 *     → resizePath(FFFFFF)                 ← 6 参版【真正生成圆角的点】
 *       → path.addRoundRect(l, t, r, b, p5, p6, CW)
 *         → canvasClipPath()
 *           → G2CornerUtil.canvasClipG2Path()
 *
 * 所以 p5/p6 就是这个 View 最终的圆角半径，**每个 View 各一份**。
 * 这是唯一能按 View 区分（两张卡 vs 其它组件）的地方。
 *
 * ══════════════════════════════════════════════════════════════
 * 本类做什么
 * ══════════════════════════════════════════════════════════════
 * 什么都不改。只把每个 View 的类名 / 尺寸 / 坐标 / rx / ry
 * 追加写入 bigcorner.resizeprobe.log，
 * 用来确认「媒体卡」和「其它组件」在这个入口上到底能不能区分。
 */
final class CcResizePathProbe {

    private static final String TAG = "CcResizePathProbe";

    private static final String CLS_HELPER =
            "com.vivo.systemuiplugin.systemui.qs.utils.VivoEffectHelper";

    /** 最多记多少条，防止日志爆炸 */
    private static final int MAX_LINES = 400;

    private static int count;

    private CcResizePathProbe() {}

    static void install(final XposedInterface xposed, final ClassLoader pluginCl,
                        final CcBigCardCorner.LogSink sink) {
        if (xposed == null || pluginCl == null) return;
        try {
            Class<?> helper = Class.forName(CLS_HELPER, false, pluginCl);
            Method m = helper.getDeclaredMethod("resizePath",
                    float.class, float.class, float.class, float.class,
                    float.class, float.class);
            m.setAccessible(true);
            xposed.hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    try {
                        if (count < MAX_LINES) {
                            count++;
                            Object self = chain.getThisObject();
                            View v = readView(self);
                            String cls = (v == null) ? "?" : v.getClass().getName();
                            String loc = "";
                            String size = "";
                            String bounds = "";
                            if (v != null) {
                                size = v.getWidth() + "x" + v.getHeight();
                                int[] p = new int[2];
                                v.getLocationOnScreen(p);
                                loc = "[" + p[0] + "," + p[1] + "]";
                                // 记录这条 path 的实际矩形，用来判断这张"卡片"是谁
                                bounds = String.format("[%.0f,%.0f,%.0f,%.0f]",
                                        asF(chain.getArg(0)), asF(chain.getArg(1)),
                                        asF(chain.getArg(2)), asF(chain.getArg(3)));
                            }
                            float rx = asF(chain.getArg(4));
                            float ry = asF(chain.getArg(5));
                            appendLine("#" + count
                                    + " cls=" + shortName(cls)
                                    + " view=" + size + "@" + loc
                                    + " rect=" + bounds
                                    + " rx=" + rx + " ry=" + ry);
                        }
                    } catch (Throwable t) {
                        Safety.fail("resizeprobe", t);
                    }
                    return chain.proceed();
                }
            });
            sink.log(Log.INFO, TAG, "probe installed on resizePath(FFFFFF)");
            markText("installed", "ok probe on resizePath");
        } catch (Throwable t) {
            markText("installfail", String.valueOf(t));
            sink.log(Log.WARN, TAG, "install skip: " + t);
        }
    }

    private static float asF(Object o) {
        return (o instanceof Float) ? (Float) o : Float.NaN;
    }

    private static String shortName(String n) {
        int i = n.lastIndexOf('.');
        return (i >= 0) ? n.substring(i + 1) : n;
    }

    private static View readView(Object self) {
        try {
            Field f = self.getClass().getField("mView");
            f.setAccessible(true);
            Object v = f.get(self);
            return (v instanceof View) ? (View) v : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static void appendLine(String line) {
        try {
            java.io.File dir = new java.io.File(
                    "/data/user_de/0/com.android.systemui/batteryhollow/");
            if (!dir.exists()) dir.mkdirs();
            java.io.FileWriter w = new java.io.FileWriter(
                    new java.io.File(dir, "bigcorner.resizeprobe.log"), true);
            try {
                w.write(line + "\n");
            } finally {
                w.close();
            }
        } catch (Throwable ignored) {
        }
    }

    private static void markText(String name, String text) {
        try {
            java.io.File dir = new java.io.File(
                    "/data/user_de/0/com.android.systemui/batteryhollow/");
            if (!dir.exists()) dir.mkdirs();
            java.io.FileWriter w = new java.io.FileWriter(
                    new java.io.File(dir, "bigcorner.resizeprobe-" + name + ".mark"));
            try {
                w.write(text == null ? "null" : text);
            } finally {
                w.close();
            }
        } catch (Throwable ignored) {
        }
    }
}

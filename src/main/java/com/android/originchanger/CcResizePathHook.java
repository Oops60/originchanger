package com.android.originchanger;

import android.util.Log;
import android.view.View;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * 控制中心圆角：统一改成 28dp（与用户确认的目标一致）。
 *
 * ══════════════════════════════════════════════════════════════
 * 实测数据（2026-12-14，resizePath 探针采集）
 * ══════════════════════════════════════════════════════════════
 * 媒体卡      VivoEffectSimpleView / RelativeLayout  553x562  rx=124
 * 连接区                                           535x540  rx=124
 * 工作区(通知)                                    553x248  rx=124
 * 小磁贴                                          249x249  rx=124
 * 亮度/音量条                                     249x560  rx=124
 *
 * → **所有组件的圆角本来就完全相同（124px = 31dp）**。
 *   所谓"媒体卡和连接区圆角不一样"是尺寸差异造成的视觉错觉：
 *   553 宽的卡和 535 宽的卡，同样 31dp 的圆角观感不同。
 *
 * ══════════════════════════════════════════════════════════════
 * 为什么改这里（而不是改全局资源）
 * ══════════════════════════════════════════════════════════════
 * 曾试过 hook QsUtils.getFixedDimensionPixelSize(0x77071dcf)：
 *   · 能改，但是**全局资源**，所有磁贴一起变，无法单独控制
 *   · 而且 4dp 实验证明系统接受任意值，不是固定档位
 *
 * 真正 per-View 的入口是 VivoEffectHelper.resizePath(FFFFFF)：
 *
 *   resizePath(FFFFFF).p5 / p6  →  Path.addRoundRect(..., rx, ry, CW)
 *                                →  canvasClipPath()
 *                                →  G2CornerUtil.canvasClipG2Path()
 *
 * 系统还会把半径限制到 min(w,h)/2（见 4710-4727 行），
 * 所以对 249x249 的小磁贴设 112px 时会被 cap 到 124.5 → 仍是 112，无副作用。
 *
 * 本类只改 p5/p6，不碰 View 结构、背景、裁剪开关，
 * 因此不影响触控与布局。
 */
final class CcResizePathHook {

    private static final String TAG = "CcResizePath";

    private static final String CLS_HELPER =
            "com.vivo.systemuiplugin.systemui.qs.utils.VivoEffectHelper";

    /**
     * 目标圆角（dp）。
     *
     * ⛔ 2026-12-14 停用：实测 resizePath 只覆盖「路径已生成」的组件，
     *   滑条（custom=124, useTile=false）和路径为空的组件绕过了它，
     *   导致**改得不统一**（用户反馈"其它组件还不是最大的"）。
     *
     * 正确入口见 CcTileRadiusHook：所有组件的半径实际都来自
     * VivoEffectHelper.tileRadius（实测全部 = 124），
     * 且 useTile=true 时优先使用它。
     */
    private static final float TARGET_DP = 28f;

    /** 本 hook 是否生效。false = 完全不介入。 */
    private static final boolean ENABLED = false;

    /** 是否只在两张"大卡"上生效（553x562 媒体卡 / 535x540 连接区）。 */
    private static final boolean ONLY_BIG_CARDS = false;

    private static int logCount;
    private static int clipLogCount;

    private static float readFloat(Object o, String field) {
        try {
            Field f = o.getClass().getDeclaredField(field);
            f.setAccessible(true);
            return f.getFloat(o);
        } catch (Throwable t) {
            return Float.NaN;
        }
    }

    private static boolean readBool(Object o, String field) {
        try {
            Field f = o.getClass().getDeclaredField(field);
            f.setAccessible(true);
            return f.getBoolean(o);
        } catch (Throwable t) {
            return false;
        }
    }

    private static int readInt(Object o, String field) {
        try {
            Field f = o.getClass().getDeclaredField(field);
            f.setAccessible(true);
            return f.getInt(o);
        } catch (Throwable t) {
            return -1;
        }
    }

    private static void appendLine(String line) {
        try {
            java.io.File dir = new java.io.File(
                    "/data/user_de/0/com.android.systemui/batteryhollow/");
            if (!dir.exists()) dir.mkdirs();
            java.io.FileWriter w = new java.io.FileWriter(
                    new java.io.File(dir, "bigcorner.clipprobe.log"), true);
            try {
                w.write(line + "\n");
            } finally {
                w.close();
            }
        } catch (Throwable ignored) {
        }
    }

    private CcResizePathHook() {}

    static void install(final XposedInterface xposed, final ClassLoader pluginCl,
                        final CcBigCardCorner.LogSink sink) {
        if (!ENABLED) return;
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
                        View v = readView(chain.getThisObject());
                        if (v == null) return chain.proceed();

                        int w = v.getWidth();
                        int h = v.getHeight();
                        if (w <= 0 || h <= 0) return chain.proceed();
                        if (ONLY_BIG_CARDS && !isBigCard(w, h)) return chain.proceed();

                        float density = v.getResources().getDisplayMetrics().density;
                        float want = TARGET_DP * density;

                        Object[] args = chain.getArgs().toArray();
                        float orig = asF(args[4]);
                        if (Math.abs(orig - want) < 0.5f && Math.abs(asF(args[5]) - want) < 0.5f) {
                            return chain.proceed();   // 已经是目标值，放行
                        }
                        args[4] = Float.valueOf(want);
                        args[5] = Float.valueOf(want);

                        if (logCount++ < 8) {
                            markText("apply-" + logCount,
                                    shortName(v.getClass().getName())
                                            + " " + w + "x" + h
                                            + " rx " + orig + " -> " + want);
                        }
                        return chain.proceed(args);
                    } catch (Throwable t) {
                        Safety.fail("resizepath-hook", t);
                    }
                    return chain.proceed();
                }
            });
            sink.log(Log.INFO, TAG, "installed, target=" + TARGET_DP + "dp");
            markText("installed", "ok target=" + TARGET_DP + "dp");

            // 🔬 同时观察 canvasClipPath：连接区不走 resizePath，
            //   它的圆角在 canvasClipPath 里由 customRadiusX/Y 决定。
            //   先只记录，不修改，用来确认连接区到底用哪个值。
            try {
                Method clip = helper.getDeclaredMethod("canvasClipPath",
                        android.graphics.Canvas.class);
                clip.setAccessible(true);
                xposed.hook(clip).intercept(new XposedInterface.Hooker() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        try {
                            if (clipLogCount < 40) {
                                Object self = chain.getThisObject();
                                View v = readView(self);
                                if (v != null && v.getWidth() > 0 && v.getHeight() > 0) {
                                    clipLogCount++;
                                    appendLine("clip# " + shortName(v.getClass().getName())
                                            + " " + v.getWidth() + "x" + v.getHeight()
                                            + " custom=" + readFloat(self, "customRadiusX")
                                            + "/" + readFloat(self, "customRadiusY")
                                            + " useTile=" + readBool(self, "useTileRadius")
                                            + " tileR=" + readInt(self, "tileRadius"));
                                }
                            }
                        } catch (Throwable t) {
                            Safety.fail("clip-probe", t);
                        }
                        return chain.proceed();
                    }
                });
                markText("clipinstalled", "ok");
            } catch (Throwable t) {
                markText("clipfail", String.valueOf(t));
            }
        } catch (Throwable t) {
            markText("installfail", String.valueOf(t));
            sink.log(Log.WARN, TAG, "install skip: " + t);
        }
    }

    private static boolean isBigCard(int w, int h) {
        // 媒体卡 553x562；连接区 535x540（允许 ±20 的浮动）
        return (Math.abs(w - 553) <= 20 && Math.abs(h - 562) <= 20)
                || (Math.abs(w - 535) <= 20 && Math.abs(h - 540) <= 20);
    }

    private static float asF(Object o) {
        return (o instanceof Float) ? (Float) o : 0f;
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

    private static void markText(String name, String text) {
        try {
            java.io.File dir = new java.io.File(
                    "/data/user_de/0/com.android.systemui/batteryhollow/");
            if (!dir.exists()) dir.mkdirs();
            java.io.FileWriter w = new java.io.FileWriter(
                    new java.io.File(dir, "bigcorner.resizepath-" + name + ".mark"));
            try {
                w.write(text == null ? "null" : text);
            } finally {
                w.close();
            }
        } catch (Throwable ignored) {
        }
    }
}

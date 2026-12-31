package com.android.originchanger;

import android.util.Log;

import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * 媒体卡圆角 —— 直接改系统圆角档位的取值。
 *
 * ══════════════════════════════════════════════════════════════
 * 为什么之前所有「改 View」的方案全部失败
 * ══════════════════════════════════════════════════════════════
 *
 * 媒体卡可见的那个圆角根本不是某个 View 自己画的，而是**系统统一的圆角档位**
 * 在所有磁贴上生效的结果。链路（smali 实证）：
 *
 *   VivoColorAndCornerPicker.getTileClipRadiusValue()
 *     int level = getFilletLevel();
 *     int resId = (level == 0) ? 0x77071da2
 *               : (level == 2) ? 0x77071da8
 *               : (level == 3) ? 0x77071da7
 *               :                0x77071da1;
 *     return QsUtils.getFixedDimensionPixelSize(resId);   ← 最终半径
 *
 * 所以：
 *   · 改 View 的 background / outline / clip 都没用（系统会用档位值重画）
 *   · 改 VivoQsMixMusicContainer 的方法更没用（方法体全是 return-void）
 *
 * ══════════════════════════════════════════════════════════════
 * 本类做法
 * ══════════════════════════════════════════════════════════════
 *
 * hook QsUtils.getFixedDimensionPixelSize(int resId)：
 *   当 resId 是上面那 4 个圆角资源之一时，返回目标半径；
 *   其余一律原样放行（不影响任何布局尺寸）。
 *
 * 这是「只改值、不动结构」的最小干预，不会影响触控/布局。
 */
final class CcCornerLevelHook {

    private static final String TAG = "CcCornerLevel";

    /** 插件内尺寸工具类 */
    private static final String CLS_QS_UTILS =
            "com.vivo.systemuiplugin.systemui.qs.utils.QsUtils";

    /** 4 个圆角档位对应的资源 ID（smali 实证） */
    private static final int[] CORNER_RES = {
            0x77071da1, 0x77071da2, 0x77071da7, 0x77071da8,
            // 🔴 2026-12-14 实测补充：本机版本真正返回圆角的是这个 ID。
            //   resprobe 日志：0x77071dcf -> 124（= 31dp，正是"系统默认最圆润档"
            //   的媒体卡圆角，与 Outline.getRadius() 读到的 124px 完全吻合）。
            //   smali 里那 4 个 ID 是旧版本的映射，本文版本已经变了。
            0x77071dcf,
            // 2026-12-30 补充：亮度滑条（VivoQsSeekBar.loadRealRadius）
            //   0x77070cc8 = vivo_brightness_radius_normal (24dp)
            //   0x77070cc9 = vivo_brightness_radius_sharp  (6dp)
            //   滑条档位>=1 都取 normal，level 0 取 sharp —— 之前没覆盖，滑条比磁贴小一圈
            0x77070cc8, 0x77070cc9
    };

    /**
     * 目标圆角（dp）。
     *
     * ✅ 2026-12-14 启用：用户确认「连接区不跟全局值」，所以方案是——
     *   把全局圆角 31dp(124px) → 28dp(112px)：
     *     · 媒体卡     ← 读全局值，变成 28dp（与连接区一致）✅
     *     · 滑条/睡眠/小磁贴 ← 也读全局值，变 28dp（31→28 只差 3dp，观感几乎不变）
     *     · 连接区     ← 不读全局值，由 CcBigCardCorner 单独设 28dp，不受影响 ✅
     *   这正是用户要的「媒体卡=连接区，其他保持大圆角」。
     */
    /**
     * 目标圆角（dp）。
     *
     * ✅ 2026-12-14 定稿：全局统一 28dp。
     *
     * 实测结论（40dp 对比测出来的）：
     *   · 连接区 **也读这个全局值** —— 之前以为它不跟，是因为 10dp 时
     *     系统原生 31dp 与目标值只差 21dp、加上卡片尺寸差异不明显；
     *     拉到 40dp 后两边像素测量（垂直 54 行 / 水平 112px）几乎完全相同，
     *     证明了它们共用同一个圆角源。
     *   · 所以「连接区 28dp、媒体卡单独一个值」在不改全局的情况下做不到。
     *     用户最终要求：两边都 28dp → 直接把全局设成 28dp 即可。
     *
     * 系统允许任意数值（已实测 4 / 10 / 28 / 40dp 均生效），
     * 不是只能取 4 个固定档位。
     */
    private static final float TARGET_DP = 31f;

    /** 是否启用全局圆角 hook。 */
    private static final boolean ENABLED = true;    // 2026-12-30 用户要求全局最大圆角(31dp)重新启用

    /**
     * 调用栈探针：只观察不改值，记录谁在请求圆角资源。
     *
     * 目的：找出「媒体卡」与「其它磁贴」在调用链上的差别，
     * 从而把修改限制在媒体卡。
     */
    private static final boolean STACK_PROBE = false;

    private static int stackProbeCount;

    private static int logCount;
    private static int probeCount;

    private static void probeLog(String line) {
        try {
            java.io.File dir = new java.io.File(
                    "/data/user_de/0/com.android.systemui/originchanger/");
            if (!dir.exists()) dir.mkdirs();
            java.io.FileWriter w = new java.io.FileWriter(
                    new java.io.File(dir, "bigcorner.resprobe.log"), true);
            try {
                w.write(line + "\n");
            } finally {
                w.close();
            }
        } catch (Throwable ignored) {
        }
    }

    private CcCornerLevelHook() {}

    /** 记录一次圆角资源请求的调用栈（只观察）。 */
    private static void stackProbeLog(int resId, int seq) {
        try {
            StringBuilder sb = new StringBuilder();
            sb.append("#").append(seq)
              .append(" res=0x").append(Integer.toHexString(resId)).append('\n');
            StackTraceElement[] st = Thread.currentThread().getStackTrace();
            int shown = 0;
            for (StackTraceElement e : st) {
                String cn = e.getClassName();
                // 跳过反射/Xposed 自身的帧
                if (cn.startsWith("java.lang.Thread")
                        || cn.startsWith("java.lang.reflect")
                        || cn.startsWith("io.github.libxposed")) continue;
                sb.append("  at ").append(cn).append('.').append(e.getMethodName())
                  .append(':').append(e.getLineNumber()).append('\n');
                if (++shown >= 12) break;
            }
            java.io.File dir = new java.io.File(
                    "/data/user_de/0/com.android.systemui/originchanger/");
            if (!dir.exists()) dir.mkdirs();
            java.io.FileWriter w = new java.io.FileWriter(
                    new java.io.File(dir, "bigcorner.cornerstack.log"), true);
            try {
                w.write(sb.toString());
            } finally {
                w.close();
            }
        } catch (Throwable ignored) {
        }
    }


    static void install(final XposedInterface xposed, final ClassLoader pluginCl,
                        final CcBigCardCorner.LogSink sink) {
        if (!ENABLED && !STACK_PROBE) return;
        if (xposed == null || pluginCl == null) return;
        try {
            Class<?> cls = Class.forName(CLS_QS_UTILS, false, pluginCl);
            Method m = cls.getDeclaredMethod("getFixedDimensionPixelSize", int.class);
            m.setAccessible(true);
            xposed.hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object r = chain.proceed();
                    try {
                        Object a0 = chain.getArg(0);
                        if (!(a0 instanceof Integer)) return r;
                        int resId = (Integer) a0;

                        // 🔍 探针：把每一次调用的 resId / 返回值都记下来，
                        //   用来确认真实圆角资源 ID（可能和 smali 里那 4 个不同，
                        //   因为插件资源 ID 在不同系统版本会变）。
                        if (probeCount++ < 150) {
                            probeLog("0x" + Integer.toHexString(resId) + " -> " + r);
                        }

                        // 🔍 调用栈探针：只记录、不改值。
                        //   找出媒体卡与其它磁贴在调用链上的差别。
                        if (STACK_PROBE && isCornerRes(resId)
                                && stackProbeCount++ < 30) {
                            stackProbeLog(resId, stackProbeCount);
                        }

                        if (!ENABLED) return r;
                        if (!isCornerRes(resId)) return r;

                        float density = 3.0f;
                        try {
                            density = android.content.res.Resources
                                    .getSystem().getDisplayMetrics().density;
                        } catch (Throwable ignored) {
                        }
                        // 2026-12-30 用户要求：圆角全部由模块写死，不跟系统档位。
                        //   0x77071dcf = 媒体卡槽位 -> 28dp（与连接区统一）
                        //   其余（磁贴/滑条/2x1）-> 31dp（iOS 大圆角 = 最大档）
                        float dp = (resId == 0x77071dcf) ? 28f : TARGET_DP;
                        int want = Math.round(dp * density);
                        if (logCount++ < 10) {
                            markText("hit-" + logCount,
                                    "res=0x" + Integer.toHexString(resId)
                                            + " orig=" + r + " -> " + want
                                            + " (" + dp + "dp, density=" + density + ")");
                        }
                        return want;
                    } catch (Throwable t) {
                        Safety.fail("corner-level", t);
                        return r;
                    }
                }
            });
            sink.log(Log.INFO, TAG, "installed on QsUtils.getFixedDimensionPixelSize, target="
                    + TARGET_DP + "dp");
            markText("installed", "ok target=" + TARGET_DP + "dp");
        } catch (Throwable t) {
            markText("installfail", String.valueOf(t));
            sink.log(Log.WARN, TAG, "install skip: " + t);
        }
    }

    private static boolean isCornerRes(int id) {
        for (int c : CORNER_RES) {
            if (c == id) return true;
        }
        return false;
    }

    private static void markText(String name, String text) {
        try {
            java.io.File dir = new java.io.File(
                    "/data/user_de/0/com.android.systemui/originchanger/");
            if (!dir.exists()) dir.mkdirs();
            java.io.File f = new java.io.File(dir, "bigcorner.cornerlevel-" + name + ".mark");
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

package com.android.originchanger;

import android.util.Log;

import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * 媒体卡圆角 —— 第 8 版：在 getTileClipRadiusValue() 里按调用栈区分媒体卡。
 *
 * ══════════════════════════════════════════════════════════════
 * 为什么换这条路
 * ══════════════════════════════════════════════════════════════
 * 前 7 版全部失败，实测规律：
 *   · 事后改 Outline（换 provider / toggle clip / 切图层）→ 屏幕不变
 *   · View.draw 里 clipPath → 无效
 *   · View.draw 里填色 → **有效**（红色方块出现在四角）
 *   · View.draw 里 CLEAR → 挖出黑洞（卡片不在这个 canvas 图层）
 *
 * 结论：事后修改这条路是死的。必须在**创建时**就把半径给对。
 *
 * ══════════════════════════════════════════════════════════════
 * 数据链路（已确证）
 * ══════════════════════════════════════════════════════════════
 *   VivoQuickSettingsControllerEx:966
 *     int r = qs.getTileClipRadiusValue();          ← ★ 拦截点（插件包，可加载）
 *   VivoQuickSettingsControllerEx:974/979
 *     notifySystemFilletChanged(QS_MERGE_EXPAND, r);
 *     notifySystemFilletChanged(QS_MERGE_COLLAPSE, r);
 *       → CCMUiPlugin.systemFilletChanged(Module, r)   (mmc APK)
 *         → j2.B.p(r) → setOutlineProvider(new c(0, r))
 *
 * 因为发生在**创建/布局期**，RenderNode 会用这个新值初始化，
 * 不存在"事后改了不重建"的问题。
 *
 * ══════════════════════════════════════════════════════════════
 * 怎么只影响媒体卡
 * ══════════════════════════════════════════════════════════════
 * getTileClipRadiusValue() 也被磁贴路径调用（VivoEffectHelper.init 写 tileRadius），
 * 直接改全局会波及所有磁贴。
 *
 * 用**调用栈判定**：只有当栈里出现 VivoQuickSettingsControllerEx /
 * notifySystemFilletChanged / createMixWidget / VivoMixMusic 这些
 * 只在媒体卡路径出现的帧时，才返回目标值。
 */
final class CcMediaFilletValue {

    private static final String TAG = "CcMediaFilletValue";

    /** 媒体卡目标圆角（dp）：保持原值，不改变视觉效果。 */
    private static final float MEDIA_DP = 28f;

    /** 连接区目标圆角（dp）。先给 1dp 验证这条杠杆是否真的作用到连接区。 */
    private static final float CONNECT_DP = 1f;

    /** ⚠ 极端值验证：true 时用 1dp（几乎直角）。 */
    private static final boolean EXTREME_TEST = false;
    private static final float EXTREME_DP = 1f;

    /** 插件包里的圆角取值类。 */
    private static final String CLS_PICKER =
            "com.vivo.systemuiplugin.systemui.qs.external.VivoColorAndCornerPicker";
    private static final String MTH_VALUE = "getTileClipRadiusValue";

    /** 只在媒体卡路径出现的栈帧关键字。 */
    private static final String[] MEDIA_FRAMES = {
            "VivoQuickSettingsControllerEx",
            "notifySystemFilletChanged",
            "createMixWidget",
            "VivoMixMusic",
            "MixWidget",
            "setMixWidgetReady",
    };

    /** 连接组路径的栈帧关键字。 */
    private static final String[] CONNECT_FRAMES = {
            "VivoSuperQSConnectGroupTileViewImpl",
            "VivoSuperQSGroupTileViewImpl",
            "ConnectGroupEdit",
            "VivoQSConnectGroupEditView",
    };

    private static int hitCount;
    private static int passCount;

    private CcMediaFilletValue() {}

    static void install(final XposedInterface xposed, final ClassLoader cl,
                        final CcBigCardCorner.LogSink sink) {
        if (xposed == null) return;
        try {
            Class<?> picker = loadClassAny(CLS_PICKER, cl);
            if (picker == null) {
                markText("installfail", CLS_PICKER + " not found");
                sink.log(Log.WARN, TAG, "skip: picker not found");
                return;
            }
            Method value = null;
            for (Method m : picker.getDeclaredMethods()) {
                if (!MTH_VALUE.equals(m.getName())) continue;
                if (m.getParameterTypes().length != 0) continue;
                if (m.getReturnType() != int.class) continue;
                value = m;
                break;
            }
            if (value == null) {
                markText("installfail", MTH_VALUE + "()I not found");
                sink.log(Log.WARN, TAG, "skip: method not found");
                return;
            }
            value.setAccessible(true);

            xposed.hook(value).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object orig = chain.proceed();
                    try {
                        String kind = pathKind();
                        if (kind != null) {
                            float dp = "MEDIA".equals(kind) ? MEDIA_DP : CONNECT_DP;
                            float density = densityOf(chain.getThisObject());
                            int want = Math.round(dp * (density > 0 ? density : 4f));
                            if (hitCount++ < 30) {
                                markText("hit-" + hitCount,
                                        kind + " orig=" + orig + " -> " + want + "px ("
                                                + dp + "dp) density=" + density);
                            }
                            return want;
                        } else if (passCount++ < 8) {
                            markText("pass-" + passCount,
                                    "orig=" + orig + "\n  stack=" + stackOf());
                        }
                    } catch (Throwable t) {
                        Safety.fail("media-fillet-value", t);
                    }
                    return orig;
                }
            });

            sink.log(Log.INFO, TAG, "installed, media=" + MEDIA_DP
                    + "dp connect=" + CONNECT_DP + "dp");
            markText("installed", "ok media=" + MEDIA_DP + "dp connect=" + CONNECT_DP + "dp");
        } catch (Throwable t) {
            markText("installfail", String.valueOf(t));
            sink.log(Log.WARN, TAG, "skip: " + t);
        }
    }

    /**
     * 判定当前调用属于哪条路径；null = 不改。
     *
     * ⚠ 只认 MEDIA。连接区虽然也能匹配到，但实测把值改成 4px 后
     *   连接区屏幕完全没变（它不走 tileRadius 这条路），
     *   连接区改用 CcConnectRadius（hook VivoEffectHelper.resizePath）。
     */
    private static String pathKind() {
        try {
            StackTraceElement[] st = Thread.currentThread().getStackTrace();
            for (StackTraceElement e : st) {
                String cn = e.getClassName();
                if (cn == null) continue;
                for (String k : MEDIA_FRAMES) {
                    if (cn.contains(k)) return "MEDIA";
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** 打印调用栈（用于确认连接组路径长什么样）。 */
    private static String stackOf() {
        StringBuilder sb = new StringBuilder();
        try {
            StackTraceElement[] st = Thread.currentThread().getStackTrace();
            int n = 0;
            for (StackTraceElement e : st) {
                String cn = e.getClassName();
                if (cn == null) continue;
                if (cn.contains("CcMediaFilletValue")) continue;
                if (cn.contains("reflect")) continue;
                int i = cn.lastIndexOf('.');
                sb.append(i >= 0 ? cn.substring(i + 1) : cn)
                        .append('.').append(e.getMethodName()).append('\n');
                if (++n >= 12) break;
            }
        } catch (Throwable ignored) {
        }
        return sb.toString();
    }

    private static float densityOf(Object picker) {
        try {
            java.lang.reflect.Field f = picker.getClass().getDeclaredField("mContext");
            f.setAccessible(true);
            Object ctx = f.get(picker);
            if (ctx instanceof android.content.Context) {
                return ((android.content.Context) ctx)
                        .getResources().getDisplayMetrics().density;
            }
        } catch (Throwable ignored) {
        }
        return 4f;
    }

    private static Class<?> loadClassAny(String name, ClassLoader cl) {
        for (ClassLoader c = cl; c != null; c = c.getParent()) {
            try {
                return Class.forName(name, false, c);
            } catch (Throwable ignored) {
            }
        }
        try {
            return Class.forName(name, false,
                    CcMediaFilletValue.class.getClassLoader());
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static void markText(String name, String text) {
        try {
            java.io.File dir = new java.io.File(
                    "/data/user_de/0/com.android.systemui/originchanger/");
            if (!dir.exists()) dir.mkdirs();
            java.io.FileWriter w = new java.io.FileWriter(
                    new java.io.File(dir, "bigcorner.mediafilletvalue-" + name + ".mark"));
            try {
                w.write(text == null ? "null" : text);
            } finally {
                w.close();
            }
        } catch (Throwable ignored) {
        }
    }
}

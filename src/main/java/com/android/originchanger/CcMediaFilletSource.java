package com.android.originchanger;

import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * 控制中心媒体卡圆角 —— 只改媒体卡，不影响其它任何组件。
 *
 * ══════════════════════════════════════════════════════════════
 * 为什么之前所有方案都失败
 * ══════════════════════════════════════════════════════════════
 * 前一个方案（CcMediaOutlineHook）包装了 media_parent 的 OutlineProvider，
 * 日志确认执行了 124.0 -> 112.0，但屏幕不变 —— HWUI 缓存了 RenderNode。
 *
 * 根本问题不在拦截点，在于**改的时机太晚**：OutlineProvider 是绘制期
 * 才被调用的，此时 RenderNode 的几何已经定好，invalidateOutline 也刷不掉。
 *
 * ══════════════════════════════════════════════════════════════
 * 本方案：在数据源头改
 * ══════════════════════════════════════════════════════════════
 * 媒体卡的圆角不是自己算的，是 SystemUI 通过插件回调传进去的：
 *
 *   VivoQuickSettingsControllerEx:966
 *     int radius = qs.getTileClipRadiusValue();        ← 与磁贴共用同一个值
 *   VivoQuickSettingsControllerEx:974 / 979
 *     notifySystemFilletChanged(QS_MERGE_EXPAND,  radius);
 *     notifySystemFilletChanged(QS_MERGE_COLLAPSE, radius);
 *          ↓
 *   VivoMixMusicPluginManager.notifySystemFilletChanged(Module, int)   ★ 拦截点
 *          ↓
 *   VivoMixWidgetPlugin.systemFilletChanged(Module, int)      ← 插件接口
 *          ↓
 *   CCMUiPlugin.systemFilletChanged(Module, int)              ← mmc APK 内
 *          ↓
 *   j2.B.p(int radius)  (ControlCenterMusicMix2X2View)
 *          ↓
 *   RelativeLayout.setOutlineProvider(new com.originui.core.utils.c(0, radius))
 *
 * ══════════════════════════════════════════════════════════════
 * 为什么这里改是安全的
 * ══════════════════════════════════════════════════════════════
 * notifySystemFilletChanged 的全部调用点（全量 grep 确认，共 6 处）：
 *
 *   VivoQuickSettingsControllerEx:974        QS_MERGE_EXPAND     ← 控制中心
 *   VivoQuickSettingsControllerEx:979        QS_MERGE_COLLAPSE   ← 控制中心
 *   VivoQuickSettingsControllerEx$1:72       控制中心
 *   VivoQuickSettingsControllerEx$1:85       控制中心
 *   VivoQSCenter$1:404                       控制中心
 *   VivoNotiMixMusicController:912           NOTIFICATION        ← 通知栏
 *   VivoNotiMixMusicController$...$1:137     NOTIFICATION        ← 通知栏
 *
 * 它**只发给媒体卡**，不经过 VivoEffectHelper，不经过 QsUtils，
 * 不碰任何资源 ID。磁贴圆角走的是 VivoColorAndCornerPicker.getTileClipRadiusValue()
 * → VivoEffectHelper.tileRadius 那条路，与本 hook 完全无关。
 *
 * 再加上 Module 白名单（只认 QS_MERGE_EXPAND / QS_MERGE_COLLAPSE），
 * 通知栏媒体卡(NOTIFICATION)、锁屏(KEYGUARD)、合并面板其它形态全部保持原值。
 *
 * ══════════════════════════════════════════════════════════════
 * 为什么这次能生效（对比 OutlineProvider 方案）
 * ══════════════════════════════════════════════════════════════
 * radius 在 **createMixWidget / setMixWidgetReady 之后的初始化阶段**就被
 * 写进 OutlineProvider 的构造参数（com.originui.core.utils.c 的字段 b 是 final），
 * 此时 View 还没上屏、RenderNode 还没建立几何。
 * 我们改的是"未来所有渲染都用这个半径"，而不是"已经渲染出来的那一帧"。
 */
final class CcMediaFilletSource {

    private static final String TAG = "CcMediaFillet";

    /** 目标圆角（dp）。28dp 与连接区一致。 */
    private static final float TARGET_DP = 28f;

    /** ⚠ 极端值验证开关：改 true 时用 1dp（几乎直角），一眼能看出生效没有。 */
    private static final boolean EXTREME_TEST = true;
    private static final float EXTREME_DP = 1f;

    /** 目标类：VivoMixMusicPluginManager（SystemUI 内，纯 Java）。 */
    private static final String CLS_MGR =
            "com.vivo.systemui.plugin.VivoMixMusicPluginManager";

    /** 方法：notifySystemFilletChanged(Module, int)。 */
    private static final String MTH_NOTIFY = "notifySystemFilletChanged";

    /** Module 枚举全名。 */
    private static final String CLS_MODULE =
            "com.android.systemui.plugins.VivoMixWidgetPlugin$Module";

    private static int hitCount;
    private static int passCount;

    /** 是否已成功挂上（防止重复 hook）。 */
    private static volatile boolean sHooked;
    /** 重试计数。 */
    private static volatile int sRetry;

    /** 最多重试次数（每次间隔 500ms → 最长等 30 秒）。 */
    private static final int MAX_RETRY = 60;
    private static final long RETRY_DELAY_MS = 500L;

    private CcMediaFilletSource() {}

    /**
     * 安装入口。
     *
     * ⚠ 关键（2026-12-15 实测）：PluginLoaderProbe.install 在 onPackageReady
     *   阶段就被调用，此时 SystemUI 的 ClassLoader 体系**还没就绪**，
     *   Class.forName 对 VivoMixMusicPluginManager 全部失败 →
     *   installfail = ClassNotFound(any loader)。
     *
     *   解法：不在入口直接挂，而是 post 到主线程 + 定时重试，
     *   直到能加载到目标类为止。这样不依赖任何调用时机。
     */
    static void install(final XposedInterface xposed, final ClassLoader cl,
                        final CcBigCardCorner.LogSink sink) {
        if (xposed == null) return;

        // 立即尝试一次；失败则进主线程重试队列
        if (!tryInstall(xposed, cl, sink)) {
            scheduleRetry(xposed, cl, sink);
        }
    }

    /** 主线程延迟重试（不阻塞 SystemUI 启动）。 */
    private static void scheduleRetry(final XposedInterface xposed,
                                      final ClassLoader cl,
                                      final CcBigCardCorner.LogSink sink) {
        if (sRetry >= MAX_RETRY) {
            markText("giveup", "retried " + sRetry + " times, still not found");
            sink.log(Log.WARN, TAG, "give up after " + sRetry + " retries");
            return;
        }
        try {
            android.os.Handler h = new android.os.Handler(
                    android.os.Looper.getMainLooper());
            h.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (sHooked) return;
                    sRetry++;
                    markText("retry-" + sRetry, "attempt " + sRetry);
                    if (!tryInstall(xposed, cl, sink)) {
                        scheduleRetry(xposed, cl, sink);
                    }
                }
            }, RETRY_DELAY_MS);
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "scheduleRetry failed: " + t);
        }
    }

    /** 真正挂 hook。返回是否成功。 */
    private static boolean tryInstall(final XposedInterface xposed,
                                      final ClassLoader cl,
                                      final CcBigCardCorner.LogSink sink) {
        if (sHooked) return true;

        // ── 1. 解析 Module 白名单（枚举常量，失败则退化为按名字匹配） ──
        Object modExpand = null;
        Object modCollapse = null;
        try {
            Class<?> moduleCls = loadClassAny(CLS_MODULE, cl);
            if (moduleCls != null) {
                for (Field f : moduleCls.getDeclaredFields()) {
                    if (!java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
                    if (!moduleCls.isAssignableFrom(f.getType())) continue;
                    f.setAccessible(true);
                    if ("QS_MERGE_EXPAND".equals(f.getName())) modExpand = f.get(null);
                    else if ("QS_MERGE_COLLAPSE".equals(f.getName())) modCollapse = f.get(null);
                }
            }
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "module enum lookup failed: " + t);
        }

        final Object fExpand = modExpand;
        final Object fCollapse = modCollapse;

        // ── 2. 挂 hook ──
        try {
            // ⚠ VivoMixMusicPluginManager 在 SystemUI 的 dex 里，不在插件 dex 里。
            //   传进来的 cl 可能是插件 ClassLoader，加载不到 → 必须沿父链找。
            Class<?> mgr = loadClassAny(CLS_MGR, cl);
            if (mgr == null) {
                // 不写 installfail（这是重试期间的正常状态）
                return false;
            }
            Method notify = null;
            for (Method m : mgr.getDeclaredMethods()) {
                if (!MTH_NOTIFY.equals(m.getName())) continue;
                if (m.getParameterTypes().length != 2) continue;
                if (m.getParameterTypes()[1] != int.class) continue;
                notify = m;
                break;
            }
            if (notify == null) {
                markText("installfail", "method not found");
                sink.log(Log.WARN, TAG, "skip: " + MTH_NOTIFY + "(?,int) not found");
                return false;
            }
            notify.setAccessible(true);

            final float useDp = EXTREME_TEST ? EXTREME_DP : TARGET_DP;

            xposed.hook(notify).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    try {
                        Object module = chain.getArg(0);
                        Object rawRadius = chain.getArg(1);

                        boolean isControlCenter = isControlCenterModule(
                                module, fExpand, fCollapse);

                        if (!isControlCenter) {
                            // 通知栏 / 锁屏 / 其它形态 —— 原样放行
                            if (passCount++ < 20) {
                                markText("pass-" + passCount,
                                        "module=" + nameOf(module)
                                                + " radius=" + rawRadius
                                                + " (not control center)");
                            }
                            return chain.proceed();
                        }

                        // ── 只改控制中心媒体卡 ──
                        int origPx = rawRadius instanceof Integer ? (Integer) rawRadius : -1;
                        float density = densityOf(chain.getThisObject());
                        int wantPx = Math.round(useDp * (density > 0 ? density : 4f));

                        if (hitCount++ < 30) {
                            markText("hit-" + hitCount,
                                    "module=" + nameOf(module)
                                            + " origPx=" + origPx
                                            + " -> " + wantPx + "px (" + useDp + "dp)"
                                            + " density=" + density
                                            + " extreme=" + EXTREME_TEST);
                        }
                        return chain.proceed(new Object[]{module, wantPx});
                    } catch (Throwable t) {
                        Safety.fail("media-fillet-source", t);
                    }
                    return chain.proceed();
                }
            });

            sHooked = true;
            sink.log(Log.INFO, TAG, "installed (retry=" + sRetry + "), control-center media -> "
                    + useDp + "dp" + (EXTREME_TEST ? " [EXTREME]" : ""));
            markText("installed",
                    "ok target=" + useDp + "dp extreme=" + EXTREME_TEST
                            + " expand=" + (fExpand != null)
                            + " collapse=" + (fCollapse != null)
                            + " retry=" + sRetry);
            return true;
        } catch (Throwable t) {
            markText("installfail", String.valueOf(t));
            sink.log(Log.WARN, TAG, "skip: " + t);
            return false;
        }
    }

    /**
     * 在给定 loader 及其整条父链里找类。
     *
     * ⚠ 关键：SystemUI 与插件同进程但各有 ClassLoader。
     *   VivoMixMusicPluginManager 属于 SystemUI 的 dex，
     *   传进来的 loader 若是插件的，直接 Class.forName 会 ClassNotFoundException。
     *   实测 2026-12-15：installfail = ClassNotFoundException。
     */
    private static Class<?> loadClassAny(String name, ClassLoader cl) {
        // 1. 先试传入的 loader
        for (ClassLoader c = cl; c != null; c = c.getParent()) {
            try {
                return Class.forName(name, false, c);
            } catch (Throwable ignored) {
            }
        }
        // 2. 再试本模块自己的 loader（同进程共享，能看见 SystemUI 的类）
        try {
            return Class.forName(name, false,
                    CcMediaFilletSource.class.getClassLoader());
        } catch (Throwable ignored) {
        }
        // 3. 最后试线程上下文 loader
        try {
            ClassLoader tc = Thread.currentThread().getContextClassLoader();
            if (tc != null) return Class.forName(name, false, tc);
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** 只认 QS_MERGE_EXPAND / QS_MERGE_COLLAPSE（控制中心媒体卡的两个形态）。 */
    private static boolean isControlCenterModule(Object module, Object expand,
                                                 Object collapse) {
        if (module == null) return false;
        if (expand != null && module == expand) return true;
        if (collapse != null && module == collapse) return true;
        // 兜底：枚举常量解析失败时按名字判断
        if (expand == null && collapse == null) {
            String n = nameOf(module);
            return "QS_MERGE_EXPAND".equals(n) || "QS_MERGE_COLLAPSE".equals(n);
        }
        return false;
    }

    /**
     * 取密度：从 VivoMixMusicPluginManager.context 的 Resources 拿真实 density。
     * 拿不到才退化为 4.0（本机 640dpi = 4.0）。
     */
    private static float densityOf(Object mgr) {
        try {
            Field cf = mgr.getClass().getDeclaredField("context");
            cf.setAccessible(true);
            Object ctx = cf.get(mgr);
            if (ctx instanceof android.content.Context) {
                return ((android.content.Context) ctx)
                        .getResources().getDisplayMetrics().density;
            }
        } catch (Throwable ignored) {
        }
        return 4f;
    }

    private static String nameOf(Object o) {
        if (o == null) return "null";
        try {
            Method n = o.getClass().getMethod("name");
            Object r = n.invoke(o);
            return String.valueOf(r);
        } catch (Throwable ignored) {
            return String.valueOf(o);
        }
    }

    private static void markText(String name, String text) {
        try {
            java.io.File dir = new java.io.File(
                    "/data/user_de/0/com.android.systemui/batteryhollow/");
            if (!dir.exists()) dir.mkdirs();
            java.io.FileWriter w = new java.io.FileWriter(
                    new java.io.File(dir, "bigcorner.mediafillet-" + name + ".mark"));
            try {
                w.write(text == null ? "null" : text);
            } finally {
                w.close();
            }
        } catch (Throwable ignored) {
        }
    }
}

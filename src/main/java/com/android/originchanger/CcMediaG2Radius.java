package com.android.originchanger;

import android.util.Log;
import android.view.View;
import android.view.ViewOutlineProvider;

import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * 控制中心媒体卡圆角 —— 运行期从实例拿到 mmc ClassLoader 后再 hook d.e。
 *
 * ══════════════════════════════════════════════════════════════
 * 为什么前四版都失败（完整试错记录，全部有实测证据）
 * ══════════════════════════════════════════════════════════════
 * 1) 替换 media_parent 的 OutlineProvider
 *    日志确认执行 124.0 -> 112.0，屏幕不变。
 *    → HWUI 缓存 RenderNode，invalidateOutline 刷不掉。
 *
 * 2) hook VivoMixMusicPluginManager.notifySystemFilletChanged（数据源头）
 *    SystemUI 的 ClassLoader 在模块加载期不可见，重试 48 次仍 ClassNotFoundException。
 *
 * 3) hook View.draw(Canvas) + canvas.clipPath（绘制期裁剪）
 *    资源 id 精确命中 mix_music_container，hit-1..hit-13 全部执行，
 *    radius=4.0px 确实传进去了，屏幕仍然不变。
 *    → 媒体卡走硬件层，绘制进 GPU 纹理后才合成，Canvas 裁剪无效。
 *
 * 4) hook com.originui.core.utils.d.e()（G2 轮廓计算入口）
 *    思路对，但 install 期直接 Class.forName 失败：
 *    "com.originui.core.utils.d not found"
 *    → mmc 是独立 APK，ClassLoader 不在模块可见的链上。
 *
 * ══════════════════════════════════════════════════════════════
 * 本方案：两步走
 * ══════════════════════════════════════════════════════════════
 * Step 1: hook View.setOutlineProvider（这个总是能装上）
 *         拿到 provider 实例后，用 provider.getClass().getClassLoader()
 *         得到 **mmc 的真实 ClassLoader**。
 *
 * Step 2: 用这个 loader 加载 com.originui.core.utils.d，
 *         hook d.e(Outline,int,int,float,View) —— originui 计算 G2
 *         超椭圆轮廓的唯一入口，在入口把 radius 参数换掉。
 *
 * 为什么这样能生效：
 *   d.e 是**形状计算本身**，每次 getOutline() 都会重新调用，
 *   不受 RenderNode 缓存影响。前三版改的都是"事后结果"，这一版改"计算输入"。
 *
 * 为什么隔离干净：
 *   用资源名精确匹配，只认 media_parent / media_parent_panel /
 *   mix_music_container —— 这三个 id 只属于媒体卡。
 */
final class CcMediaG2Radius {

    private static final String TAG = "CcMediaG2";

    /** 目标圆角（dp）。28dp 与连接区一致。 */
    private static final float TARGET_DP = 28f;

    /** ⚠ 极端值验证：true 时用 1dp（几乎直角），一眼能看出生效没有。 */
    private static final boolean EXTREME_TEST = true;
    private static final float EXTREME_DP = 1f;

    /** 媒体卡专属资源名。 */
    private static final String[] TARGET_NAMES = {
            "com.vivo.musicmixcard:id/media_parent",
            "com.vivo.musicmixcard:id/media_parent_panel",
            "com.vivo.systemuiplugin:id/mix_music_container",
    };

    private static int hitCount;
    private static int passCount;
    private static volatile boolean sDEHooked;
    private static volatile XposedInterface sXposed;
    private static volatile CcBigCardCorner.LogSink sSink;

    private CcMediaG2Radius() {}

    static void install(final XposedInterface xposed, final ClassLoader cl,
                        final CcBigCardCorner.LogSink sink) {
        if (xposed == null) return;
        sXposed = xposed;
        sSink = sink;
        try {
            // ── Step 1: hook setOutlineProvider，用来捕获 mmc 的 ClassLoader ──
            Class<?> viewCls = Class.forName("android.view.View", false, cl);
            Method set = viewCls.getDeclaredMethod("setOutlineProvider",
                    ViewOutlineProvider.class);
            set.setAccessible(true);

            xposed.hook(set).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    try {
                        Object a0 = chain.getArg(0);
                        if (a0 instanceof ViewOutlineProvider) {
                            ClassLoader ldr = a0.getClass().getClassLoader();
                            String cls = a0.getClass().getName();
                            if (ldr != null && !sDEHooked
                                    && cls.contains("originui.core.utils")) {
                                markText("caught-loader",
                                        "provider=" + cls + " loader=" + ldr);
                                tryHookDE(ldr);
                            }
                        }
                    } catch (Throwable t) {
                        Safety.fail("media-g2-step1", t);
                    }
                    return chain.proceed();
                }
            });

            markText("step1", "setOutlineProvider hooked, waiting for mmc loader");
            sink.log(Log.INFO, TAG, "step1 installed, waiting for mmc ClassLoader");
        } catch (Throwable t) {
            markText("installfail", "step1: " + t);
            sink.log(Log.WARN, TAG, "step1 skip: " + t);
        }
    }

    /** Step 2: 用捕获到的 loader hook d.e。只执行一次。 */
    private static synchronized void tryHookDE(ClassLoader mmcLoader) {
        if (sDEHooked) return;
        try {
            Class<?> dCls = Class.forName("com.originui.core.utils.d", false, mmcLoader);
            Method e = null;
            for (Method m : dCls.getDeclaredMethods()) {
                if (!"e".equals(m.getName())) continue;
                Class<?>[] p = m.getParameterTypes();
                if (p.length != 5) continue;
                if (!"android.graphics.Outline".equals(p[0].getName())) continue;
                if (p[1] != int.class || p[2] != int.class) continue;
                if (p[3] != float.class) continue;
                if (!"android.view.View".equals(p[4].getName())) continue;
                e = m;
                break;
            }
            if (e == null) {
                markText("installfail", "d.e signature not found");
                return;
            }
            e.setAccessible(true);

            final float useDp = EXTREME_TEST ? EXTREME_DP : TARGET_DP;

            sXposed.hook(e).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    try {
                        Object viewObj = chain.getArg(4);
                        Object radiusObj = chain.getArg(3);
                        if (viewObj instanceof View && radiusObj instanceof Float) {
                            View v = (View) viewObj;
                            if (isMediaCard(v)) {
                                float density = v.getResources()
                                        .getDisplayMetrics().density;
                                float want = useDp * (density > 0 ? density : 4f);
                                float orig = (Float) radiusObj;

                                if (hitCount++ < 30) {
                                    markText("hit-" + hitCount,
                                            "name=" + nameOf(v)
                                                    + " size=" + v.getWidth() + "x" + v.getHeight()
                                                    + " orig=" + orig
                                                    + " -> " + want + "px (" + useDp + "dp)"
                                                    + " density=" + density
                                                    + " extreme=" + EXTREME_TEST);
                                }
                                return chain.proceed(new Object[]{
                                        chain.getArg(0), chain.getArg(1),
                                        chain.getArg(2), want, chain.getArg(4)});
                            } else if (passCount++ < 5) {
                                markText("pass-" + passCount, "name=" + nameOf(v));
                            }
                        }
                    } catch (Throwable t) {
                        Safety.fail("media-g2-step2", t);
                    }
                    return chain.proceed();
                }
            });

            sDEHooked = true;
            markText("step2",
                    "d.e hooked via mmc loader, target=" + useDp + "dp"
                            + " extreme=" + EXTREME_TEST);
            if (sSink != null) {
                sSink.log(Log.INFO, TAG, "step2 installed, media G2 radius -> "
                        + useDp + "dp" + (EXTREME_TEST ? " [EXTREME]" : ""));
            }
        } catch (Throwable t) {
            markText("installfail", "step2: " + t);
            if (sSink != null) sSink.log(Log.WARN, TAG, "step2 skip: " + t);
        }
    }

    /** 按资源名精确判断是不是媒体卡。 */
    private static boolean isMediaCard(View v) {
        try {
            int id = v.getId();
            if (id == View.NO_ID) return false;
            String name = v.getResources().getResourceName(id);
            if (name == null) return false;
            for (String t : TARGET_NAMES) {
                if (t.equals(name)) return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static String nameOf(View v) {
        try {
            return v.getResources().getResourceName(v.getId());
        } catch (Throwable ignored) {
            return "0x" + Integer.toHexString(v.getId());
        }
    }

    private static void markText(String name, String text) {
        try {
            java.io.File dir = new java.io.File(
                    "/data/user_de/0/com.android.systemui/batteryhollow/");
            if (!dir.exists()) dir.mkdirs();
            java.io.FileWriter w = new java.io.FileWriter(
                    new java.io.File(dir, "bigcorner.mediag2-" + name + ".mark"));
            try {
                w.write(text == null ? "null" : text);
            } finally {
                w.close();
            }
        } catch (Throwable ignored) {
        }
    }
}

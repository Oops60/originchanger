package com.android.originchanger;

import android.util.Log;
import android.view.View;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * 控制中心圆角：统一 28dp（改 tileRadius 源头）。
 *
 * ══════════════════════════════════════════════════════════════
 * 实测数据（2026-12-14，canvasClipPath 探针采集）
 * ══════════════════════════════════════════════════════════════
 *   VivoEffectSimpleView 553x562  custom=0/0      useTile=true  tileR=124  ← 媒体卡
 *   VivoEffectSimpleView 553x562  custom=0/0      useTile=true  tileR=124  ← 连接区
 *   VivoEffectSimpleView 249x249  custom=0/0      useTile=true  tileR=124  ← 小磁贴
 *   VivoEffectSimpleView 553x248  custom=0/0      useTile=true  tileR=124  ← 工作区
 *   VivoQsBrightnessSeekBar 249x560 custom=124/124 useTile=false tileR=124  ← 滑条
 *   VivoQsVolumeSeekBar    249x560 custom=124/124 useTile=false tileR=124  ← 滑条
 *
 * 结论：
 *   ① **所有组件的圆角本来就是同一个值 124px = 31dp**，
 *      两张大卡"看着不一样"纯粹是卡片宽度差异（553 vs 535）造成的视觉错觉。
 *   ② 绝大多数组件走 useTile=true → tileRadius；
 *      滑条走 useTile=false → customRadius（值同样是 124）。
 *
 * ══════════════════════════════════════════════════════════════
 * 为什么改 tileRadius 而不是别的
 * ══════════════════════════════════════════════════════════════
 * 曾经试过、都不行或不够好：
 *   · 改全局资源 0x77071dcf      → 所有磁贴一起变，无法精细控制
 *   · 改 resizePath(FFFFFF)      → 只覆盖"路径已生成"的组件，
 *                                  滑条和路径为空的会绕过 → 改得不统一
 *   · 改 VivoQsMixMusicContainer → 方法体全空，无效
 *
 * tileRadius 是 VivoEffectHelper 的**单个 int 字段**，
 * useTile=true 的组件全部读它。改这一个字段，
 * 媒体卡 / 连接区 / 小磁贴 / 工作区会**同时、同值**变化，
 * 天然保证"两张卡一致"，且不会像全局资源那样影响无关的磁贴背景。
 *
 * 滑条（useTile=false）不读它，保持 customRadius=124 不变 —— 符合
 * 用户"其它组件保持大圆角"的要求。
 *
 * ══════════════════════════════════════════════════════════════
 * 实现方式
 * ══════════════════════════════════════════════════════════════
 * hook VivoEffectHelper.canvasClipPath(Canvas)：
 *   在原生绘制前，如果 useTile=true，先把 tileRadius 设成目标值。
 *   只改一个 int 字段，不碰 View 结构/背景/裁剪开关，不影响触控与布局。
 */
final class CcTileRadiusHook {

    private static final String TAG = "CcTileRadius";

    private static final String CLS_HELPER =
            "com.vivo.systemuiplugin.systemui.qs.utils.VivoEffectHelper";

    /** 目标圆角（dp）。28dp = 用户确认的目标。系统原始为 31dp。 */
    private static final float TARGET_DP = 28f;

    /**
     * ⛔ 2026-12-15 关闭：源码已改得足够多轮，但**屏幕始终不变**。
     *   日志证明 tileRadius 与 resizePath 的 p5/p6 都改成 112 了，
     *   clip-553 也读到 112，可用户看到的仍是系统最大圆角。
     *   说明可见圆角不是 VivoEffectHelper 画的 → 改为定位源头
     *   （见 CcDrawOriginProbe），在找到之前不要再开这个 hook。
     */
    private static final boolean ENABLED = false;


    private static Field sTileRadius;
    private static Field sUseTile;
    private static Field sView;
    private static int logCount;
    private static int clipTrace;

    private CcTileRadiusHook() {}

    static void install(final XposedInterface xposed, final ClassLoader pluginCl,
                        final CcBigCardCorner.LogSink sink) {
        if (!ENABLED) return;
        if (xposed == null || pluginCl == null) return;
        try {
            final Class<?> helper = Class.forName(CLS_HELPER, false, pluginCl);
            sTileRadius = field(helper, "tileRadius");
            sUseTile = field(helper, "useTileRadius");
            sView = field(helper, "mView");

            Method clip = helper.getDeclaredMethod("canvasClipPath",
                    android.graphics.Canvas.class);
            clip.setAccessible(true);
            xposed.hook(clip).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    try {
                        Object self = chain.getThisObject();
                        View v0 = (sView != null && sView.get(self) instanceof View)
                                ? (View) sView.get(self) : null;
                        // 🔍 关键取证：553x562（媒体卡/连接区）到底有没有走 canvasClipPath。
                        //   有 → 说明这条路是活的，问题在别处；
                        //   没有 → 说明可见圆角根本不是这里画的，必须换方向。
                        if (v0 != null && v0.getWidth() == 553 && v0.getHeight() == 562
                                && clipTrace++ < 10) {
                            markText("clip-553-" + clipTrace,
                                    shortName(v0.getClass().getName())
                                            + " " + v0.getWidth() + "x" + v0.getHeight()
                                            + " useTile=" + (sUseTile != null
                                                    && sUseTile.getBoolean(self))
                                            + " tileR=" + (sTileRadius != null
                                                    ? sTileRadius.getInt(self) : -1));
                        }
                        if (sUseTile != null && sUseTile.getBoolean(self)) {
                            View v = (sView != null && sView.get(self) instanceof View)
                                    ? (View) sView.get(self) : null;
                            if (v != null && v.getWidth() > 0) {
                                float density =
                                        v.getResources().getDisplayMetrics().density;
                                int want = Math.round(TARGET_DP * density);
                                int orig = (sTileRadius != null)
                                        ? sTileRadius.getInt(self) : -1;
                                if (orig != want && sTileRadius != null) {
                                    sTileRadius.setInt(self, want);
                                    if (logCount++ < 8) {
                                        markText("apply-" + logCount,
                                                shortName(v.getClass().getName())
                                                        + " " + v.getWidth() + "x"
                                                        + v.getHeight()
                                                        + " tileRadius " + orig
                                                        + " -> " + want);
                                    }
                                }
                            }
                        }
                    } catch (Throwable t) {
                        Safety.fail("tile-radius", t);
                    }
                    return chain.proceed();
                }
            });
            sink.log(Log.INFO, TAG, "installed, tileRadius -> " + TARGET_DP + "dp");
            markText("installed", "ok target=" + TARGET_DP + "dp");

            // ⚠ 只改 tileRadius 不够！
            //   canvasClipPath 的逻辑是：path 非空 → 用 path；path 为空 → 才用 tileRadius。
            //   媒体卡（553x562）的 path 已被 resizePath 生成，因此必须同时覆盖 resizePath，
            //   否则媒体卡保持原样（实测：只改 tileRadius 时媒体卡仍是 124）。
            try {
                Method rp = helper.getDeclaredMethod("resizePath",
                        float.class, float.class, float.class, float.class,
                        float.class, float.class);
                rp.setAccessible(true);
                final Field useTile = sUseTile;
                final Field view = sView;
                xposed.hook(rp).intercept(new XposedInterface.Hooker() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        try {
                            Object self = chain.getThisObject();
                            View v = (view != null && view.get(self) instanceof View)
                                    ? (View) view.get(self) : null;
                            if (v != null && v.getWidth() > 0) {
                                float density =
                                        v.getResources().getDisplayMetrics().density;
                                float want = TARGET_DP * density;
                                Object[] args = chain.getArgs().toArray();
                                args[4] = Float.valueOf(want);
                                args[5] = Float.valueOf(want);
                                if (logCount++ < 12) {
                                    markText("rp-" + logCount,
                                            shortName(v.getClass().getName())
                                                    + " " + v.getWidth() + "x"
                                                    + v.getHeight() + " rx -> " + want);
                                }
                                return chain.proceed(args);
                            }
                        } catch (Throwable t) {
                            Safety.fail("tile-radius-rp", t);
                        }
                        return chain.proceed();
                    }
                });
                markText("rpinstalled", "ok");
            } catch (Throwable t) {
                markText("rpfail", String.valueOf(t));
            }
        } catch (Throwable t) {
            markText("installfail", String.valueOf(t));
            sink.log(Log.WARN, TAG, "install skip: " + t);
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

    private static String shortName(String n) {
        int i = n.lastIndexOf('.');
        return (i >= 0) ? n.substring(i + 1) : n;
    }

    private static void markText(String name, String text) {
        try {
            java.io.File dir = new java.io.File(
                    "/data/user_de/0/com.android.systemui/batteryhollow/");
            if (!dir.exists()) dir.mkdirs();
            java.io.FileWriter w = new java.io.FileWriter(
                    new java.io.File(dir, "bigcorner.tileradius-" + name + ".mark"));
            try {
                w.write(text == null ? "null" : text);
            } finally {
                w.close();
            }
        } catch (Throwable ignored) {
        }
    }
}

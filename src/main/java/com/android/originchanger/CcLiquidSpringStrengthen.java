package com.android.originchanger;

import android.util.Log;

import java.lang.reflect.Method;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;

import io.github.libxposed.api.XposedInterface;

/**
 * 下拉控制中心「整体拉伸回弹」灵敏度/幅度加强。
 *
 * ══════════════════════════════════════════════════════════════
 * 真正机制（已确证）
 * ══════════════════════════════════════════════════════════════
 *   QSCenterWindowView.onTouchEvent（控制中心窗口）→
 *     VerticalSoftEffectSpringChainSystem.getLiquidAnimationHelper() → LiquidSpringHelper
 *     LiquidSpringHelper.onTouchEvent(ev) → onTransformUpdateViewSize(...) 应用拉伸。
 *
 *   LiquidSpringHelper 构造器默认值：
 *     dragScaleY          = 0.22f   ← 拉伸幅度关键参数
 *     maxDragDistanceY    = 100.0f  ← 只影响位移(translation)，不影响缩放
 *     stretchRadio        = 0.15f
 *     stretchRadio2       = 0.30f
 *     dampingInterpolator = PathInterpolator(0.25, 0.1, 0.25, 1.0) ← 阻尼曲线
 *
 *   数学（onTouchEvent 内）：
 *     progress = dampingInterpolator.getInterpolation(|dragY| / touchableHeightPx)
 *     moveDistanceY = ±progress × maxDragDistanceY        （位移）
 *     垂直缩放 scaleY = 1 + dragScaleY × progress           （拉伸幅度）
 *     水平缩放 scaleX = 1 / (1 + dragScaleY × progress)    （收缩）
 *
 *   ⇒ 拉伸幅度由 dragScaleY 决定，与 maxDragDistanceY 无关。
 *
 * ══════════════════════════════════════════════════════════════
 * 时序注意（踩坑两次后修正）
 * ══════════════════════════════════════════════════════════════
 *   hook LiquidSpringHelper.<init> → 控制中心的 VerticalSoftEffectSpringChainSystem
 *   及其 LiquidSpringHelper 在启动早期创建，hook 装晚了改不到实际实例（用户看到没变化）。
 *   ★ 修正：hook VerticalSoftEffectSpringChainSystem.getLiquidAnimationHelper() ——
 *     每次控制中心触摸都调用，拿到实例后设 dragScaleY=0.6（幂等），时序无关。
 *
 *   注：本 libxposed 版本无 AfterHooker，用 intercept 风格（proceed 拿返回值再改）。
 *
 * ══════════════════════════════════════════════════════════════
 * 本次：dragScaleY 0.22 → STRETCH_DRAG_SCALE_Y（0.6，极端值验证）。阻尼暂不动。
 */
final class CcLiquidSpringStrengthen {

    private static final String TAG = "CcLiquidSpring";

    /** VerticalSoftEffectSpringChainSystem（hook 它的 getLiquidAnimationHelper getter）。 */
    private static final String CLS_CHAIN =
            "com.vivo.systemuiplugin.systemui.vivoqscenter.animation.VerticalSoftEffectSpringChainSystem";

    /** 拉伸幅度 dragScaleY：0.22 → 0.6（极端值，先验证机制）。可调。 */
    private static final float STRETCH_DRAG_SCALE_Y = 0.6f;

    private static int hitCount;

    private CcLiquidSpringStrengthen() {}

    static void install(final XposedInterface xposed, final ClassLoader cl,
                        final CcBigCardCorner.LogSink sink) {
        if (xposed == null) return;
        try {
            Class<?> chain = loadClassAny(CLS_CHAIN, cl);
            if (chain == null) {
                markText("installfail", CLS_CHAIN + " not found");
                sink.log(Log.WARN, TAG, "skip: chain class not found");
                return;
            }
            Method m = null;
            for (Method cand : chain.getDeclaredMethods()) {
                if ("getLiquidAnimationHelper".equals(cand.getName())) {
                    m = cand;
                    break;
                }
            }
            if (m == null) {
                markText("installfail", "getLiquidAnimationHelper not found");
                sink.log(Log.WARN, TAG, "skip: getter not found");
                return;
            }
            m.setAccessible(true);

            xposed.hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object r = chain.proceed();
                    try {
                        // r = getLiquidAnimationHelper() 返回的 LiquidSpringHelper 实例
                        if (r != null) {
                            float drag = floatOf(getField(r, "dragScaleY"));
                            if (Math.abs(drag - STRETCH_DRAG_SCALE_Y) > 0.001f) {
                                setField(r, "dragScaleY", STRETCH_DRAG_SCALE_Y);
                                if (hitCount++ < 20) {
                                    markText("hit-" + hitCount,
                                            "dragScaleY=" + drag + " -> " + STRETCH_DRAG_SCALE_Y
                                            + " (damping untouched)");
                                }
                            }
                        }
                    } catch (Throwable t) {
                        Safety.fail("liquidspring-getter", t);
                    }
                    return r;
                }
            });

            sink.log(Log.INFO, TAG, "installed, dragScaleY=" + STRETCH_DRAG_SCALE_Y);
            markText("installed", "ok dragScaleY=" + STRETCH_DRAG_SCALE_Y);
        } catch (Throwable t) {
            markText("installfail", String.valueOf(t));
            sink.log(Log.WARN, TAG, "skip: " + t);
        }
    }

    private static Object getField(Object o, String name) {
        Class<?> c = o.getClass();
        while (c != null) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(o);
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            } catch (Throwable t) {
                return null;
            }
        }
        return null;
    }

    private static void setField(Object o, String name, float v) {
        Class<?> c = o.getClass();
        while (c != null) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                try {
                    Field mods = Field.class.getDeclaredField("modifiers");
                    mods.setAccessible(true);
                    mods.setInt(f, f.getModifiers() & ~Modifier.FINAL);
                } catch (Throwable ignored) {
                }
                f.setFloat(o, v);
                return;
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            } catch (Throwable t) {
                return;
            }
        }
    }

    private static float floatOf(Object o) {
        return (o instanceof Float) ? (Float) o : 0f;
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
                    CcLiquidSpringStrengthen.class.getClassLoader());
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static void markText(String name, String text) {
        try {
            java.io.File dir = new java.io.File(
                    "/data/user_de/0/com.android.systemui/batteryhollow/");
            if (!dir.exists()) dir.mkdirs();
            java.io.FileWriter w = new java.io.FileWriter(
                    new java.io.File(dir, "bigcorner.liquidspring-" + name + ".mark"));
            try {
                w.write(text == null ? "null" : text);
            } finally {
                w.close();
            }
        } catch (Throwable ignored) {
        }
    }
}

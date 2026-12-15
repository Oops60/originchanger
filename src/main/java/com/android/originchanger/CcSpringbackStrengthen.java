package com.android.originchanger;

import android.util.Log;

import java.lang.reflect.Method;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;

import io.github.libxposed.api.XposedInterface;

/**
 * 下拉控制中心「整体拉伸回弹」灵敏度/幅度加强 —— 轻轻下拉即明显拉伸。
 *
 * ══════════════════════════════════════════════════════════════
 * 已确证（静态反编译 SpringBackLayout / SpringBackConfig）
 * ══════════════════════════════════════════════════════════════
 *   handleTouchStretch(distance, dir)：
 *     if distance > moveMaxDistance: distance = moveMaxDistance   // 封顶
 *     spring 目标位置 = 1.0 ± distance/moveMaxDistance
 *   spring 更新监听器 → updateSpringBackViewParams(view, dir, progress)，
 *     progress = |spring值 - 1.0| = distance / moveMaxDistance
 *   updateSpringBackViewParams：
 *     setScaleX(1 - widthScaleMaxValue × progress)    // 横向缩放（表现，不动）
 *     setScaleY(1 + heightScaleMaxValue × progress)   // 纵向拉长（表现，不动）
 *     setTranslationY(± layoutMoveMaxValue × progress) // 纵向位移
 *
 *   SpringBackConfigKt.springBackConfig_vertical_ui（控制中心下拉）：
 *     SpringBackConfig(moveMaxDistance, widthScaleMaxValue,
 *                      heightScaleMaxValue, layoutMoveMaxValue)
 *     = (280.0f, 0.131, 0.044, 12.0f)
 *
 * ══════════════════════════════════════════════════════════════
 * 修复：降低 moveMaxDistance → 同样拖拽距离产生更大 progress → 更明显拉伸
 * ══════════════════════════════════════════════════════════════
 * 用户要求：轻轻往下拉就明显拉伸、比原来好拖动。
 * progress = distance / moveMaxDistance，所以**降低 moveMaxDistance** 会提高灵敏度：
 *   · moveMaxDistance: 280 → SENSITIVITY_MOVE_DISTANCE（默认 120）
 * 保留：
 *   · layoutMoveMaxValue（12）—— 它乘以 progress，progress 变大后位移自动放大
 *   · widthScaleMaxValue / heightScaleMaxValue（拉长变形比例 = 表现，不动）
 *
 * ══════════════════════════════════════════════════════════════
 * 时序注意（已踩坑两次修正）
 * ══════════════════════════════════════════════════════════════
 * 1) hook SpringBackConfig.<init> → 单例在 SpringBackConfigKt.<clinit> 早期构造，
 *    hook 装晚了抓不到。
 * 2) hook SpringBackLayout.<init> → 但 SpringBackLayout 由 VivoQsSeekBar 实例化，
 *    滑条可能在 hook 生效前就创建了（时序）。
 * 3) ★ 现在 hook handleTouchStretch(FZ) —— 每次实际下拉拉伸都会调用，时序无关。
 *    调用时从 this.springBackConfig 取单例，改 moveMaxDistance=120（幂等）。
 */
final class CcSpringbackStrengthen {

    private static final String TAG = "CcSpringback";

    /** 新的 moveMaxDistance（灵敏度）。越小越灵敏（轻轻下拉就满幅）。可调。 */
    private static final float SENSITIVITY_MOVE_DISTANCE = 120.0f;

    /** 插件包里的配置类。 */
    private static final String CLS_CONFIG =
            "com.vivo.systemuiplugin.systemui.qs.ui.springback.SpringBackConfig";

    /** 插件包里的布局类（hook 它的 handleTouchStretch）。 */
    private static final String CLS_LAYOUT =
            "com.vivo.systemuiplugin.systemui.qs.ui.springback.SpringBackLayout";

    private static int hitCount;

    private CcSpringbackStrengthen() {}

    static void install(final XposedInterface xposed, final ClassLoader cl,
                        final CcBigCardCorner.LogSink sink) {
        if (xposed == null) return;
        try {
            Class<?> layout = loadClassAny(CLS_LAYOUT, cl);
            if (layout == null) {
                markText("installfail", CLS_LAYOUT + " not found");
                sink.log(Log.WARN, TAG, "skip: layout not found");
                return;
            }
            Method m = null;
            for (Method cand : layout.getDeclaredMethods()) {
                if ("handleTouchStretch".equals(cand.getName())
                        && cand.getParameterCount() == 2) {
                    m = cand;
                    break;
                }
            }
            if (m == null) {
                markText("installfail", "handleTouchStretch not found");
                sink.log(Log.WARN, TAG, "skip: handleTouchStretch not found");
                return;
            }
            m.setAccessible(true);

            xposed.hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    try {
                        Object self = chain.getThisObject();
                        // this.springBackConfig 是单例 springBackConfig_vertical_ui
                        Object config = getField(self, "springBackConfig");
                        if (config != null) {
                            float move = floatOf(getField(config, "moveMaxDistance"));
                            if (Math.abs(move - SENSITIVITY_MOVE_DISTANCE) > 0.001f) {
                                setField(config, "moveMaxDistance", SENSITIVITY_MOVE_DISTANCE);
                                if (hitCount++ < 20) {
                                    markText("hit-" + hitCount,
                                            "moveMaxDistance=" + move + " -> "
                                            + SENSITIVITY_MOVE_DISTANCE
                                            + " (layoutMoveMaxValue/widthScale/heightScale untouched)");
                                }
                            }
                        }
                    } catch (Throwable t) {
                        Safety.fail("springback-touch", t);
                    }
                    return chain.proceed();
                }
            });

            sink.log(Log.INFO, TAG, "installed, sensitivity moveMaxDistance="
                    + SENSITIVITY_MOVE_DISTANCE);
            markText("installed", "ok moveMaxDistance=" + SENSITIVITY_MOVE_DISTANCE);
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
                // 去除 final 修饰以允许反射改写（非 static final，安全）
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
                    CcSpringbackStrengthen.class.getClassLoader());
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
                    new java.io.File(dir, "bigcorner.springback-" + name + ".mark"));
            try {
                w.write(text == null ? "null" : text);
            } finally {
                w.close();
            }
        } catch (Throwable ignored) {
        }
    }
}

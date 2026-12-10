package com.android.originchanger;

import java.io.FileOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedInterface.Hooker;

/**
 * 桌面常驻栏（Dock）圆角调节（2026-12-10）
 *
 * ══════════════════════════════════════════════════════════════
 * 目标
 * ══════════════════════════════════════════════════════════════
 *  把桌面底部常驻栏的圆角改大（实测原 ~12.5dp，目标 28dp）。
 *
 * ══════════════════════════════════════════════════════════════
 * 实现依据（jadx 反编译 com.bbk.launcher2）
 * ══════════════════════════════════════════════════════════════
 *  常驻栏背景 = com.bbk.launcher2.ui.hotseat.NinePatchInsideBlurView
 *
 *  onDraw:
 *      super.onDraw(canvas);
 *      m16180o();                                   // 取半径写进 f15528f
 *      if (m16179n() || this.f15529g) {
 *          canvas.drawRoundRect(rectF, f15528f, f15528f, paint);   // 路径 A
 *      } else {
 *          C13346d builder = getBuilder();
 *          if (builder != null) builder.m54880i(this.f15528f);     // 路径 B
 *      }
 *
 *  m16180o:
 *      int old = f15528f;
 *      int r = getHotSeatBGCornerRadius();          // ← 半径来源
 *      f15528f = r;
 *      if (old != r || ...) { AbstractC2416l.m4602J(this, f15528f); }
 *
 *  ⇒ 半径只有一个来源：getHotSeatBGCornerRadius()。
 *    hook 它返回目标值，两条绘制路径都会读到目标值。
 *
 * ══════════════════════════════════════════════════════════════
 * 为什么还要 hook onDraw（第一版只改 getter 没生效）
 * ══════════════════════════════════════════════════════════════
 *  m16180o 里 `old != r` 从第二次绘制起为 false，材质圆角
 *  （AbstractC2416l.m4602J）不再被调用，材质停在旧值。
 *  所以在 onDraw 里补一刀：把半径字段写成目标值，并调
 *  builder 的 setter 重设材质。
 *
 * ══════════════════════════════════════════════════════════════
 * 混淆字段名的坑（踩过）
 * ══════════════════════════════════════════════════════════════
 *  jadx 里的 f15528f 是它**编出来的**名字，真机 dex 是别的
 *  混淆名，按名字反射读会得到 -1。所以这里按「int 类型 +
 *  值在合理半径区间」来定位，不依赖名字。
 * ══════════════════════════════════════════════════════════════
 */
final class DockCornerRadius {

    private static final String CLS =
            "com.bbk.launcher2.ui.hotseat.NinePatchInsideBlurView";

    /** 目标圆角：28dp。density 640 → 4px/dp → 112px。 */
    private static final int TARGET_DP = 28;

    /** 半径字段的合理区间（5dp..120dp @640dpi = 20..480 px）。 */
    private static final int R_MIN = 20;
    private static final int R_MAX = 480;

    /** 诊断只写一次。 */
    private static final java.util.concurrent.atomic.AtomicBoolean DIAG =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    /** 材质设置成功只记一次。 */
    private static final java.util.concurrent.atomic.AtomicBoolean SETTED =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    /** 定位到的半径字段（找到一次就缓存，避免每帧反射遍历）。 */
    private static volatile Field sRadiusField;
    private static volatile boolean sRadiusFieldSearched;

    private DockCornerRadius() {
    }

    /**
     * 写标记到 /sdcard。
     *
     * 桌面进程没有 SystemUI 的标记目录（CcGroupExpand.debugMarkStatic 必失败），
     * 而且文件名里不能有空格 / 等号 / 斜杠 —— 之前因为没过滤，
     * 带内容的 mark 全部静默失败，导致我误判「代码没执行」。
     */
    private static void mark(String n) {
        try {
            String safe = n.replaceAll("[^A-Za-z0-9_.-]", "_");
            if (safe.length() > 80) safe = safe.substring(0, 80);
            FileOutputStream fo = new FileOutputStream(
                    "/sdcard/dockcorner_" + safe + ".txt");
            fo.write((System.currentTimeMillis() + " " + n).getBytes());
            fo.close();
        } catch (Throwable ignored) {
        }
        try {
            CcGroupExpand.debugMarkStatic(n.replaceAll("[^A-Za-z0-9_.-]", "_"));
        } catch (Throwable ignored) {
        }
    }

    /** 目标圆角像素值：按当前 density 换算 28dp。 */
    private static int targetPx(Object self) {
        try {
            if (self instanceof android.view.View) {
                float d = ((android.view.View) self).getResources()
                        .getDisplayMetrics().density;
                return Math.round(TARGET_DP * d);
            }
        } catch (Throwable ignored) {
        }
        return TARGET_DP * 4;
    }

    /** 沿父类链找「值落在半径区间内的 int 字段」。 */
    private static Field resolveRadiusField(Object o) {
        if (sRadiusField != null) return sRadiusField;
        if (sRadiusFieldSearched && sRadiusField == null) {
            // 已搜过没找到；每帧再搜一次代价可接受，但不重复写诊断
        }
        Field best = null;
        int bestVal = -1;
        Class<?> c = o.getClass();
        while (c != null && c != Object.class) {
            for (Field f : c.getDeclaredFields()) {
                if (f.getType() != int.class) continue;
                if (Modifier.isStatic(f.getModifiers())) continue;
                try {
                    f.setAccessible(true);
                    int v = f.getInt(o);
                    if (v >= R_MIN && v <= R_MAX) {
                        // 取最小值那段（半径通常不大），优先第一个命中
                        if (best == null) {
                            best = f;
                            bestVal = v;
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
            c = c.getSuperclass();
        }
        sRadiusFieldSearched = true;
        if (best != null) {
            sRadiusField = best;
            if (DIAG.compareAndSet(false, true)) {
                mark("radiusfield-" + best.getName() + "-" + bestVal);
                dumpAllFields(o);
            }
        }
        return best;
    }

    /** 一次性把所有数值字段写到文件，供人工比对。 */
    private static void dumpAllFields(Object o) {
        StringBuilder sb = new StringBuilder();
        sb.append("class=").append(o.getClass().getName()).append("\n");
        Class<?> c = o.getClass();
        while (c != null && c != Object.class) {
            sb.append("-- ").append(c.getName()).append("\n");
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                Class<?> t = f.getType();
                if (t != int.class && t != float.class && t != boolean.class) continue;
                try {
                    f.setAccessible(true);
                    sb.append("   ").append(f.getName())
                      .append(" : ").append(t.getSimpleName())
                      .append(" = ").append(f.get(o)).append("\n");
                } catch (Throwable ignored) {
                }
            }
            c = c.getSuperclass();
        }
        writeRaw("/sdcard/dockcorner_diag_fields.txt", sb.toString());
    }

    private static void writeRaw(String path, String content) {
        try {
            FileOutputStream fo = new FileOutputStream(path);
            fo.write(content.getBytes("UTF-8"));
            fo.close();
        } catch (Throwable ignored) {
        }
    }

    /** 在 builder 实例上找「单 float 参数、返回自身」的 setter。 */
    private static Method findSetterOn(Object builder) {
        if (builder == null) return null;
        for (Method m : builder.getClass().getDeclaredMethods()) {
            if (m.getParameterCount() != 1) continue;
            if (m.getParameterTypes()[0] != float.class) continue;
            if (Modifier.isStatic(m.getModifiers())) continue;
            Class<?> rt = m.getReturnType();
            if (rt != builder.getClass() && !rt.isAssignableFrom(builder.getClass())) {
                continue;
            }
            m.setAccessible(true);
            return m;
        }
        return null;
    }

    private static Method findGetBuilder(Class<?> cls) {
        for (Method m : cls.getDeclaredMethods()) {
            if (!m.getName().equals("getBuilder")) continue;
            if (m.getParameterCount() != 0) continue;
            m.setAccessible(true);
            return m;
        }
        return null;
    }

    static void install(final XposedInterface xposed, ClassLoader cl) {
        mark("enter");
        try {
            Class<?> cls = Class.forName(CLS, false, cl);

            // ── 1) 半径来源 ──────────────────────────────────
            Method getter = null;
            for (Method m : cls.getDeclaredMethods()) {
                if (m.getName().equals("getHotSeatBGCornerRadius")
                        && m.getParameterCount() == 0) {
                    getter = m;
                    break;
                }
            }
            if (getter != null) {
                xposed.hook(getter).intercept(new Hooker() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        try {
                            return targetPx(chain.getThisObject());
                        } catch (Throwable t) {
                            return chain.proceed();
                        }
                    }
                });
                mark("getter-hooked");
            } else {
                mark("getter-missing");
            }

            // ── 2) onDraw 补刀 ───────────────────────────────
            final Method getBuilder = findGetBuilder(cls);
            Method onDraw = null;
            for (Method m : cls.getDeclaredMethods()) {
                if (m.getName().equals("onDraw") && m.getParameterCount() == 1) {
                    onDraw = m;
                    break;
                }
            }
            if (onDraw == null) {
                mark("ondraw-missing");
                return;
            }
            xposed.hook(onDraw).intercept(new Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object r = chain.proceed();
                    try {
                        Object self = chain.getThisObject();
                        int px = targetPx(self);

                        // (a) 直接把半径字段写成目标值
                        Field rf = resolveRadiusField(self);
                        if (rf != null) {
                            rf.setInt(self, px);
                        }

                        // (b) 重设模糊材质圆角（路径 B 必须）
                        if (getBuilder != null) {
                            Object builder = getBuilder.invoke(self);
                            if (builder != null) {
                                Method setter = findSetterOn(builder);
                                if (setter != null) {
                                    setter.invoke(builder, (float) px);
                                    if (SETTED.compareAndSet(false, true)) {
                                        mark("material-set-" + px + "-"
                                                + builder.getClass().getName()
                                                + "-" + setter.getName());
                                    }
                                } else if (SETTED.compareAndSet(false, true)) {
                                    StringBuilder sb = new StringBuilder();
                                    for (Method m : builder.getClass().getDeclaredMethods()) {
                                        sb.append(m.getName()).append("/")
                                          .append(m.getParameterCount()).append(" ");
                                    }
                                    mark("nosetter-" + builder.getClass().getName() + "-" + sb);
                                }
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                    return r;
                }
            });
            mark("installed");
        } catch (Throwable t) {
            mark("install-err-" + t.getClass().getSimpleName());
        }
    }
}

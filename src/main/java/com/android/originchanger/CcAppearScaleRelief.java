package com.android.originchanger;

import android.view.View;

import java.io.FileWriter;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.WeakHashMap;

import io.github.libxposed.api.XposedInterface;

/**
 * 控制中心入场「从小放大」减弱（用户确认方向：向右上角媒体区看齐，减弱其它组件的放大过程）。
 * 机制：ItemScaleComposer.appearScale（原生 0.75→1.0）在 apply() 中与按压回弹 softScaleX/Y 相乘写 View scale。
 * 实现：apply() 执行前临时写入收敛后的 appearScale，执行完立即恢复原字段值 ——
 *   外部弹簧状态机与属性读取完全感知不到字段变化（无二次收敛、无状态跳变），
 *   只影响这一次 apply 输出的缩放值，softScale 按压回弹保持原生。
 * 媒体卡（target id/类名含 media）跳过。无任何每帧日志或磁盘写入。
 */
final class CcAppearScaleRelief {
    private static final String OUT = "/data/user_de/0/com.android.systemui/originchanger/appear_relief.txt";
    private static final float KEEP_RATIO = 0.12f;
    private static Field fAppear, fTarget;
    private static final WeakHashMap<Object, Boolean> skipCache = new WeakHashMap<>();

    static void install(XposedInterface xposed, ClassLoader cl) {
        try {
            Class<?> cls = Class.forName("com.vivo.systemuiplugin.systemui.qs.anim.ItemScaleComposer", false, cl);
            fAppear = cls.getDeclaredField("appearScale");
            fAppear.setAccessible(true);
            fTarget = cls.getDeclaredField("target");
            fTarget.setAccessible(true);
            Method apply = cls.getDeclaredMethod("apply");
            apply.setAccessible(true);
            xposed.hook(apply).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object self = chain.getThisObject();
                    float orig = 0f;
                    boolean modified = false;
                    try {
                        if (self != null) {
                            float a = fAppear.getFloat(self);
                            if (a > 0.3f && a < 0.999f) {
                                Object target = fTarget.get(self);
                                Boolean skip;
                                synchronized (skipCache) { skip = skipCache.get(self); }
                                if (skip == null) {
                                    skip = isMedia(target);
                                    synchronized (skipCache) { skipCache.put(self, skip); }
                                }
                                if (!skip) {
                                    orig = a;
                                    fAppear.setFloat(self, 1f - (1f - a) * KEEP_RATIO);
                                    modified = true;
                                }
                            }
                        }
                    } catch (Throwable ignored) {}
                    try {
                        return chain.proceed();
                    } finally {
                        if (modified) {
                            try { fAppear.setFloat(self, orig); } catch (Throwable ignored) {}
                        }
                    }
                }
            });
            try (FileWriter fw = new FileWriter(OUT, false)) {
                fw.write("CcAppearScaleRelief v2 installed KEEP_RATIO=" + KEEP_RATIO + "\n");
            }
        } catch (Throwable t) {
            try (FileWriter fw = new FileWriter(OUT, true)) {
                fw.write("CcAppearScaleRelief v2 install err " + t + "\n");
            } catch (Throwable ignored) {}
        }
    }

    private static boolean isMedia(Object target) {
        if (!(target instanceof View)) return false;
        View v = (View) target;
        try {
            String cls = v.getClass().getName().toLowerCase();
            if (cls.contains("media")) return true;
            int id = v.getId();
            if (id != View.NO_ID) {
                String rn = v.getResources().getResourceEntryName(id).toLowerCase();
                if (rn.contains("media")) return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }
}

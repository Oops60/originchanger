package com.android.originchanger;

import java.lang.reflect.Method;

/**
 * 插件类继承方案验证（2026-12-08）—— 纯本地/只读，不改系统行为。
 *
 * ══════════════════════════════════════════════════════════════
 * 要解决的问题
 * ══════════════════════════════════════════════════════════════
 *  VivoQSDetail.closeQsDetail() 第 100 行：
 *      VivoQsTransitionLayout vtl =
 *              (VivoQsTransitionLayout) mContent.getChildAt(0);
 *  我们的内容是普通 FrameLayout → ClassCastException → SystemUI 崩溃。
 *
 *  所以要提供一个 `extends VivoQsTransitionLayout` 的子类。
 *
 * ══════════════════════════════════════════════════════════════
 * 难点：ClassLoader 隔离
 * ══════════════════════════════════════════════════════════════
 *  · 我们的类由 Xposed 模块 ClassLoader 加载
 *  · VivoQsTransitionLayout 由插件 ClassLoader（PluginInstance.mPlugin）加载
 *  · 模块 CL 的父链里没有插件 CL → 直接 extends 会在类解析时
 *    NoClassDefFoundError
 *
 *  而且：模块类如果被插件 CL 加载，父类可以从插件 CL 找到，
 *  但它引用的我们自己的类（如 CcGroupExpand）又会找不到 —— 镜像问题。
 *
 * ══════════════════════════════════════════════════════════════
 * 本类做什么
 * ══════════════════════════════════════════════════════════════
 *  只做**只读探测**，把关键事实写盘，供决定最终方案：
 *    1. 插件 CL 是不是能加载我们的类（决定能否做双加载）
 *    2. VivoQsTransitionLayout 的构造函数签名
 *    3. 它的父类链能否完整解析（决定继承时要不要重写更多方法）
 *    4. 是否已有现成的「通用详情布局」类可直接实例化（最优解）
 *
 *  不创建任何 View、不 hook 任何方法，可安全随时调用。
 * ══════════════════════════════════════════════════════════════
 */
final class PluginExtendProbe {

    private static final String CLS_TRANSITION =
            "com.vivo.systemuiplugin.systemui.qs.ui.VivoQsTransitionLayout";
    private static final String CLS_EFFECT_LL =
            "com.vivo.systemuiplugin.systemui.qs.ui.VivoEffectLinearLayout";

    private PluginExtendProbe() {
    }

    /**
     * 探测并写 /sdcard/plugin_extend.txt。
     *
     * @param pluginCl 插件 ClassLoader
     * @param moduleCl 模块 ClassLoader（我们自己的）
     */
    static void probe(ClassLoader pluginCl, ClassLoader moduleCl) {
        StringBuilder sb = new StringBuilder();
        sb.append("=== plugin extend probe ===\n");
        try {
            sb.append("pluginCl=").append(pluginCl).append('\n');
            sb.append("moduleCl=").append(moduleCl).append('\n');
            sb.append("same=").append(pluginCl == moduleCl).append('\n');

            // ── 1. 插件 CL 与模块 CL 的可见性 ─────────────────────
            sb.append("\n--- visibility ---\n");
            sb.append("pluginCl sees VivoQsTransitionLayout=")
              .append(canLoad(pluginCl, CLS_TRANSITION)).append('\n');
            sb.append("moduleCl sees VivoQsTransitionLayout=")
              .append(canLoad(moduleCl, CLS_TRANSITION)).append('\n');
            sb.append("pluginCl sees our CcGroupExpand=")
              .append(canLoad(pluginCl, "com.android.originchanger.CcGroupExpand")).append('\n');
            sb.append("moduleCl sees our CcGroupExpand=")
              .append(canLoad(moduleCl, "com.android.originchanger.CcGroupExpand")).append('\n');

            // ── 2. 目标类的构造器与抽象方法 ───────────────────────
            Class<?> trans;
            try {
                trans = Class.forName(CLS_TRANSITION, false, pluginCl);
            } catch (Throwable t) {
                sb.append("\nFAIL load transition: ").append(t).append('\n');
                write(sb);
                return;
            }
            sb.append("\n--- ").append(CLS_TRANSITION).append(" ---\n");
            sb.append("abstract=").append(java.lang.reflect.Modifier.isAbstract(
                    trans.getModifiers())).append('\n');
            sb.append("superclass=").append(trans.getSuperclass()).append('\n');
            for (java.lang.reflect.Constructor<?> c : trans.getDeclaredConstructors()) {
                sb.append("  ctor ").append(c.toGenericString()).append('\n');
            }

            // ── 3. 抽象方法（决定子类要实现什么）──────────────────
            sb.append("\n--- abstract methods (own) ---\n");
            for (Method m : trans.getDeclaredMethods()) {
                if (java.lang.reflect.Modifier.isAbstract(m.getModifiers())) {
                    sb.append("  ").append(m.toGenericString()).append('\n');
                }
            }
            sb.append("\n--- abstract methods (all, inherited) ---\n");
            for (Method m : trans.getMethods()) {
                if (java.lang.reflect.Modifier.isAbstract(m.getModifiers())) {
                    sb.append("  ").append(m.toGenericString()).append('\n');
                }
            }

            // ── 4. 父类链能否解析 ─────────────────────────────────
            sb.append("\n--- super chain resolvable ---\n");
            Class<?> c = trans;
            int depth = 0;
            while (c != null && depth < 10) {
                sb.append("  ").append(c.getName()).append('\n');
                try {
                    c = c.getSuperclass();
                } catch (Throwable t) {
                    sb.append("    BREAK: ").append(t).append('\n');
                    break;
                }
                depth++;
            }

            // ── 5. 有没有现成可直接用的具象子类（最优解）──────────
            sb.append("\n--- concrete subclasses candidates ---\n");
            String[] cands = {
                    "com.vivo.systemuiplugin.systemui.qs.ui.BaseDetailLayout",
                    "com.vivo.systemuiplugin.systemui.qs.ui.FlashlightDetailLayout",
                    "com.vivo.systemuiplugin.systemui.qs.ui.VivoFocusModeDetailLayout",
                    "com.vivo.systemuiplugin.systemui.qs.ui.VivoQsBarDetail",
                    "com.vivo.systemuiplugin.systemui.vivoqscenter.tileimpl"
                            + ".VivoSuperQSConnectGroupTileViewImpl",
            };
            for (String n : cands) {
                try {
                    Class<?> k = Class.forName(n, false, pluginCl);
                    sb.append("  ").append(n)
                      .append(" abstract=").append(java.lang.reflect.Modifier.isAbstract(
                              k.getModifiers()))
                      .append(" assignableFromTransition=").append(
                              trans.isAssignableFrom(k))
                      .append('\n');
                } catch (Throwable t) {
                    sb.append("  ").append(n).append(" MISSING\n");
                }
            }

            CcGroupExpand.debugMarkStatic("pluginprobe-done");
        } catch (Throwable t) {
            sb.append("\nPROBE ERROR: ").append(t).append('\n');
        }
        write(sb);
    }

    private static void write(StringBuilder sb) {
        try {
            CcGroupExpand.writeFileStatic("/sdcard/plugin_extend.txt", sb.toString());
        } catch (Throwable ignored) {
        }
    }

    private static boolean canLoad(ClassLoader cl, String name) {
        if (cl == null) return false;
        try {
            Class.forName(name, false, cl);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }
}

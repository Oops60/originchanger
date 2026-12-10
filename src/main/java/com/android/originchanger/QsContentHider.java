package com.android.originchanger;

import android.content.Context;
import android.view.View;

import java.lang.reflect.Method;

/**
 * 一级菜单隐藏器（2026-12-09）—— 二级菜单打开时让控制中心部件全部消失，
 * 只保留状态栏。
 *
 * ══════════════════════════════════════════════════════════════
 * 需求
 * ══════════════════════════════════════════════════════════════
 *  用户要求：「隐藏控制中心所有部件，只剩状态栏，然后再显示二级菜单」
 *  当前做法（在控制中心上叠一层半透明遮罩）不符合预期：
 *  底下的一级部件仍然隐约可见，看起来像「多糊了一层」。
 *
 * ══════════════════════════════════════════════════════════════
 * 实现依据（反编译实证）
 * ══════════════════════════════════════════════════════════════
 *  VivoQSDetail.animateMergedPanel(boolean z)  第 71-86 行：
 *      float f = z ? 1.0f : 0.0f;
 *      View view = this.mQsContainer;
 *      if (view != null) {
 *          view.animate().cancel();
 *          this.mQsContainer.animate().setDuration(250L).alpha(f).start();
 *      }
 *      ((CommonPlguinUseInterface) PluginDependency.get(...))
 *              .setStatusContainerAlpha(f);          // ← 第 83 行
 *
 *  ⇒ mQsContainer 是「控制中心所有部件」的容器；
 *    状态栏由 setStatusContainerAlpha 单独控制，**两者不同**。
 *    所以把 mQsContainer 的 alpha 设为 0，
 *    状态栏依然显示 —— 正好是需求要的效果。
 *
 *  mQsContainer 由 VivoQSDetail.setQsContainer(View) 注入（第 374-376 行），
 *  通过 LocalDependency 拿到 VivoQSDetail 实例即可读取。
 * ══════════════════════════════════════════════════════════════
 */
final class QsContentHider {

    private static final String CLS_CENTER =
            "com.vivo.systemuiplugin.systemui.vivoqscenter.VivoQSCenter";
    private static final String CLS_DETAIL =
            "com.vivo.systemuiplugin.systemui.vivoqscenter.tileimpl.VivoQSDetail";
    private static final String CLS_DEPENDENCY =
            "com.vivo.systemuiplugin.LocalDependency";

    /** 被隐藏的容器及其原始 alpha（支持多个）。 */
    private static final java.util.List<View> sTargets =
            new java.util.ArrayList<>();
    private static final java.util.List<Float> sSavedAlpha =
            new java.util.ArrayList<>();

    private QsContentHider() {
    }

    private static void mark(String n) {
        try {
            CcGroupExpand.debugMarkStatic(n);
        } catch (Throwable ignored) {
        }
    }

    private static Object getField(Object o, String n) {
        if (o == null) return null;
        Class<?> c = o.getClass();
        while (c != null) {
            try {
                java.lang.reflect.Field f = c.getDeclaredField(n);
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

    /** 拿到 VivoQSDetail 实例（照抄 NativeDetail 的可用实现）。 */
    private static Object obtainDetail(ClassLoader cl, Context ctx) {
        Class<?> centerCls;
        Object center = null;
        try {
            centerCls = Class.forName(CLS_CENTER, false, cl);
        } catch (Throwable t) {
            mark("qscontent-no-class");
            return null;
        }
        Object dep = null;
        try {
            Class<?> depCls = Class.forName(CLS_DEPENDENCY, false, cl);
            dep = depCls.getField("sDependency").get(null);
        } catch (Throwable t) {
            mark("qscontent-no-dep");
        }
        // ⚠ 参数类型是 Object（不是 Class）—— 这里曾写错导致 NoSuchMethodException
        if (dep != null) {
            try {
                Method get = dep.getClass().getMethod("getDependencyInner", Object.class);
                get.setAccessible(true);
                center = get.invoke(dep, centerCls);
            } catch (Throwable t) {
                mark("qscontent-dep-err-" + t.getClass().getSimpleName());
            }
        }
        // 回退路径：mVivoQSCenter Lazy.get()
        if (center == null && dep != null) {
            try {
                Object lazy = getField(dep, "mVivoQSCenter");
                if (lazy != null) {
                    Method g = lazy.getClass().getMethod("get");
                    g.setAccessible(true);
                    center = g.invoke(lazy);
                }
            } catch (Throwable ignored) {
            }
        }
        if (center == null) return null;
        // VivoQSCenter 第 60 行：public VivoQSDetail mVivoQSDetail;
        Object d = getField(center, "mVivoQSDetail");
        if (d != null) {
            mark("qscontent-detail-via-field");
            return d;
        }
        // 回退：getVivoQSDetail()
        try {
            Method g = center.getClass().getMethod("getVivoQSDetail");
            g.setAccessible(true);
            return g.invoke(center);
        } catch (Throwable t) {
            mark("qscontent-detailgetter-err");
        }
        return null;
    }

    /**
     * 回退：从 VivoQSFragment 实例取 mContainer。
     *
     * VivoQSFragment.java 第 160 行  private VivoQSContainerImpl mContainer;
     * 第 1260 行 this.mContainer = this.mQSContainerImplController.getView();
     * 它就是「控制中心所有部件」的根容器。
     */
    private static Object containerFromFragment(ClassLoader cl) {
        try {
            // 从 VivoQSCenter 反向找 VivoQSFragment 实例
            Class<?> centerCls = Class.forName(CLS_CENTER, false, cl);
            Class<?> depCls = Class.forName(CLS_DEPENDENCY, false, cl);
            Object dep = depCls.getField("sDependency").get(null);
            if (dep == null) return null;
            Method get = dep.getClass().getMethod("getDependencyInner", Object.class);
            get.setAccessible(true);
            Object center = get.invoke(dep, centerCls);
            if (center == null) return null;

            // 在 center 的字段里找 VivoQSFragment
            Object frag = deepFindFragment(center, 0);
            if (frag == null) {
                mark("qscontent-no-fragment");
                return null;
            }
            Object c = getField(frag, "mContainer");
            if (c instanceof View) {
                mark("qscontent-via-fragment");
                return c;
            }
        } catch (Throwable t) {
            mark("qscontent-frag-err");
        }
        return null;
    }

    /** 递归在对象字段里找名字含 VivoQSFragment 的实例（限深防爆）。 */
    private static Object deepFindFragment(Object o, int depth) {
        if (o == null || depth > 3) return null;
        Class<?> c = o.getClass();
        while (c != null && c != Object.class) {
            for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                Class<?> t = f.getType();
                String tn = t.getName();
                if (tn.endsWith("VivoQSFragment")) {
                    try {
                        f.setAccessible(true);
                        Object v = f.get(o);
                        if (v != null) return v;
                    } catch (Throwable ignored) {
                    }
                }
            }
            c = c.getSuperclass();
        }
        return null;
    }

    /**
     * 隐藏控制中心所有部件（保留状态栏）。
     *
     * ══════════════════════════════════════════════════════════════
     * 实现方式：直接按资源 id 在 view 树里找容器
     * ══════════════════════════════════════════════════════════════
     *  之前几条路（VivoQSDetail.mQsContainer、VivoQSFragment.mContainer）
     *  都因为字段未注入或取不到实例而失败。
     *
     *  实测 uiautomator dump（2026-12-09）暴露了真实 id：
     *    com.vivo.systemuiplugin:id/content_container     [0,0][1440,3168]
     *    com.vivo.systemuiplugin:id/superCenter_expanded  [0,0][1440,3168]
     *  这两个就是控制中心的部件容器。
     *
     *  用插件 Resources 把 id 名字解析成整数，再从 anchor 的 rootView
     *  向上/向下找，比反射私有字段可靠得多。
     * ══════════════════════════════════════════════════════════════
     */
    static boolean hide(ClassLoader cl, Context ctx, View anchor) {
        try {
            if (!sTargets.isEmpty()) return true;
            View root = anchor != null ? anchor.getRootView() : null;
            if (root == null) {
                mark("qscontent-no-root");
                return false;
            }
            // ⚠ 2026-12-09 修正：**只隐藏 content_container**。
            //   之前把 superCenter_expanded 也隐藏了，结果连状态栏
            //   一起消失了（用户反馈「控制中心状态栏没有出现」）。
            //
            //   依据：VivoQSDetail.animateMergedPanel(boolean) 第 71-86 行
            //      mQsContainer.animate().alpha(f);                      // 部件
            //      PluginDependency.get(CommonPlguinUseInterface.class)
            //          .setStatusContainerAlpha(f);                      // 状态栏
            //   两者是**分开控制**的容器 —— 状态栏不在 content_container 内。
            String[] names = {"content_container"};
            int n = 0;
            for (String name : names) {
                View v = findByResName(ctx, cl, root, name);
                if (v == null) continue;
                sTargets.add(v);
                sSavedAlpha.add(v.getAlpha());
                v.animate().cancel();
                v.animate().alpha(0f).setDuration(150L).start();
                n++;
            }
            if (n == 0) {
                mark("qscontent-no-container");
                return false;
            }
            // 动画结束后彻底不可见
            root.postDelayed(new Runnable() {
                @Override
                public void run() {
                    for (View v : sTargets) {
                        v.setVisibility(View.INVISIBLE);
                    }
                }
            }, 200L);
            mark("qscontent-hidden-" + n);
            return true;
        } catch (Throwable t) {
            mark("qscontent-hide-err-" + t.getClass().getSimpleName());
            return false;
        }
    }

    /** 最近一次成功解析的 id，仅用于打标记。 */
    private static String anchoredId = "";

    /** 按资源名解析 id 并在 view 树里深度优先查找。 */
    private static View findByResName(Context ctx, ClassLoader cl,
                                      View root, String name) {
        int id = resId(ctx, cl, name);
        if (id == 0) {
            mark("qscontent-badid-" + name);
            return null;
        }
        View v = root.findViewById(id);
        if (v != null) {
            anchoredId = name;
            return v;
        }
        return null;
    }

    /** 插件资源里按 "id/xxx" 解析整数 id。 */
    private static int resId(Context ctx, ClassLoader cl, String name) {
        try {
            // 插件资源的包名
            Class<?> rCls = Class.forName("com.vivo.systemuiplugin.R$id", false, cl);
            java.lang.reflect.Field f = rCls.getDeclaredField(name);
            f.setAccessible(true);
            return f.getInt(null);
        } catch (Throwable ignored) {
        }
        // 回退：createPackageContext + getIdentifier
        try {
            Context pc = ctx.createPackageContext(
                    "com.vivo.systemuiplugin", 0);
            return pc.getResources().getIdentifier(
                    name, "id", "com.vivo.systemuiplugin");
        } catch (Throwable ignored) {
        }
        return 0;
    }

    private static String resName(String s) {
        return s == null ? "unknown" : s;
    }

    /** 恢复控制中心部件。 */
    static void restore() {
        try {
            for (int i = 0; i < sTargets.size(); i++) {
                View v = sTargets.get(i);
                float a = i < sSavedAlpha.size() ? sSavedAlpha.get(i) : 1f;
                v.animate().cancel();
                v.setVisibility(View.VISIBLE);
                v.animate().alpha(a <= 0f ? 1f : a).setDuration(160L).start();
            }
            if (!sTargets.isEmpty()) mark("qscontent-restored");
        } catch (Throwable t) {
            mark("qscontent-restore-err");
        }
        sTargets.clear();
        sSavedAlpha.clear();
    }
}

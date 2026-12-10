package com.android.originchanger;

import android.content.Context;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import io.github.libxposed.api.XposedInterface;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

/**
 * 原生详情容器（NativeDetail）—— 「原生级」二级菜单的真正实现。
 *
 * ══════════════════════════════════════════════════════════════
 * 设计（2026-12-08，jadx 源码实证）
 * ══════════════════════════════════════════════════════════════
 *  不用自建全屏 FrameLayout 覆盖，而是复用 vivo SuperQS 自己的详情容器
 *  `VivoQSDetail`（extends FrameLayout）：
 *
 *      VivoQSDetail.handleShowingDetail(
 *              DetailAdapter adapter, View from,
 *              int tileColor, int inactiveColor, int iconBgColor,
 *              boolean isActive, QSTileView tileView)
 *
 *  内部会：
 *    · detailView = adapter.createDetailView(ctx, cached, mContent, this)
 *    · mContent.addView(detailView)
 *    · animateMergedPanel(false)              ← 系统原生面板动画
 *    · ((VivoQsTransitionLayout) detailView).animateIn()   ← 系统原生入场
 *
 *  所以只要提供一个 DetailAdapter，容器/动画/退出/层级全是系统的。
 *
 *  DetailAdapter 是 com.android.systemui.plugins.qs.DetailAdapter，
 *  抽象方法只有 6 个（其余有 default）：
 *    createDetailView / getMetricsCategory / getSettingsIntent /
 *    getTitle / getToggleState / setToggleState
 *  用 java.lang.reflect.Proxy 实现即可，不需要编译期依赖。
 * ══════════════════════════════════════════════════════════════
 */
final class NativeDetail {

    private static final String TAG = "NativeDetail";

    static final String CLS_CENTER = "com.vivo.systemuiplugin.systemui.vivoqscenter.VivoQSCenter";
    static final String CLS_DETAIL = "com.vivo.systemuiplugin.systemui.vivoqscenter.tileimpl.VivoQSDetail";
    static final String CLS_DETAIL_ADAPTER = "com.android.systemui.plugins.qs.DetailAdapter";
    /**
     * ⚠ 必须用 vivo 的子接口做代理：
     *   VivoQSDetail.handleShowingDetail 内部会把 adapter 强转成 VivoDetailAdapter
     *   （`((VivoDetailAdapter) detailAdapter).createDetailView(...)`），
     *   只代理基接口 DetailAdapter 会抛 ClassCastException。
     */
    static final String CLS_VIVO_DETAIL_ADAPTER =
            "com.vivo.systemuiplugin.systemui.qs.VivoDetailAdapter";

    interface LogSink {
        void log(int priority, String tag, String msg);
    }

    private static LogSink sSink;

    /** 当前是否已由我们接管详情页。 */
    private static volatile boolean sShowing;

    private NativeDetail() {
    }

    static void setSink(LogSink sink) {
        sSink = sink;
    }

    private static void mark(String name) {
        try {
            CcGroupExpand.debugMarkStatic(name);
        } catch (Throwable ignored) {
        }
    }

    private static Object getStaticField(Class<?> cls, String name) {
        try {
            java.lang.reflect.Field f = cls.getDeclaredField(name);
            f.setAccessible(true);
            return f.get(null);
        } catch (Throwable t) {
            return null;
        }
    }

    private static Object getField(Object o, String name) {
        if (o == null) return null;
        Class<?> c = o.getClass();
        while (c != null) {
            try {
                java.lang.reflect.Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(o);
            } catch (NoSuchFieldException ignored) {
                c = c.getSuperclass();
            } catch (Throwable t) {
                return null;
            }
        }
        return null;
    }

    /**
     * 取 VivoQSCenter 单例 → VivoQSDetail 实例。
     *
     * jadx 实证（LocalDependency.java）：
     *   public static LocalDependency sDependency;
     *   public Lazy mVivoQSCenter;                       // androidx Lazy
     *   public Object getDependencyInner(Object key);     // 按 key 查 provider
     *
     *  VivoQSCenter 没有 getInstance()，必须从 Dependency 容器拿。
     *  三条路依次试，每条都落标记，方便定位卡在哪一步。
     */
    private static Object obtainDetail(ClassLoader cl, Context ctx) {
        Class<?> centerCls;
        Object center = null;
        try {
            centerCls = Class.forName(CLS_CENTER, false, cl);
        } catch (Throwable t) {
            mark("nativedetail-no-class");
            return null;
        }

        Object dep = null;
        try {
            Class<?> depCls = Class.forName("com.vivo.systemuiplugin.LocalDependency", false, cl);
            dep = depCls.getField("sDependency").get(null);
        } catch (Throwable t) {
            mark("nativedetail-no-dep");
        }

        // ── 路径 1：getDependencyInner(VivoQSCenter.class) ────────
        if (dep != null) {
            try {
                Method get = dep.getClass().getMethod("getDependencyInner", Object.class);
                get.setAccessible(true);
                center = get.invoke(dep, centerCls);
                if (center != null) mark("nativedetail-center-via-dep");
            } catch (Throwable t) {
                mark("nativedetail-dep-err-" + t.getClass().getSimpleName());
            }
        }

        // ── 路径 2：mVivoQSCenter Lazy.get() ─────────────────────
        if (center == null && dep != null) {
            try {
                Object lazy = getField(dep, "mVivoQSCenter");
                if (lazy != null) {
                    Method g = lazy.getClass().getMethod("get");
                    g.setAccessible(true);
                    center = g.invoke(lazy);
                    if (center != null) mark("nativedetail-center-via-lazy");
                } else {
                    mark("nativedetail-lazy-null");
                }
            } catch (Throwable t) {
                mark("nativedetail-lazy-err-" + t.getClass().getSimpleName());
            }
        }

        if (center == null) {
            mark("nativedetail-no-center");
            return null;
        }

        // ── 取 VivoQSDetail ──────────────────────────────────────
        try {
            Method gd = centerCls.getMethod("getVivoQSDetail");
            gd.setAccessible(true);
            Object detail = gd.invoke(center);
            if (detail == null) {
                mark("nativedetail-detail-null");
            } else {
                mark("nativedetail-detail-" + detail.getClass().getSimpleName());
            }
            return detail;
        } catch (Throwable t) {
            mark("nativedetail-get-err-" + t.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * 打开原生详情页。
     *
     * @param contentView 我们要显示的内容（由调用方构建）
     * @param from        出处 View（用来做过渡起点）
     * @return true 表示已交给系统容器
     */
    static boolean show(final ClassLoader cl, final Context ctx,
                        final View contentView, final View from,
                        final int tileColor, final int inactiveColor,
                        final int iconBgColor, final boolean isActive,
                        final Object tileView) {
        try {
            Object detail = obtainDetail(cl, ctx);
            if (detail == null) {
                mark("nativedetail-no-detail");
                return false;
            }
            mark("nativedetail-got-detail");

            Class<?> adapterCls = Class.forName(CLS_DETAIL_ADAPTER, false, cl);
            if (!adapterCls.isInterface()) {
                mark("nativedetail-not-interface");
                return false;
            }
            // 优先用 vivo 子接口（系统会强转成它）
            Class<?> proxyIf = adapterCls;
            try {
                Class<?> vivoAdapter = Class.forName(CLS_VIVO_DETAIL_ADAPTER, false, cl);
                if (vivoAdapter.isInterface() && adapterCls.isAssignableFrom(vivoAdapter)) {
                    proxyIf = vivoAdapter;
                    mark("nativedetail-use-vivo-adapter");
                }
            } catch (Throwable t) {
                mark("nativedetail-no-vivo-adapter");
            }
            final Class<?> fProxyIf = proxyIf;

            // ── 用动态代理实现 VivoDetailAdapter / DetailAdapter ──
            Object adapter = Proxy.newProxyInstance(
                    fProxyIf.getClassLoader(),
                    new Class<?>[]{fProxyIf},
                    new InvocationHandler() {
                        @Override
                        public Object invoke(Object proxy, Method method, Object[] args) {
                            String n = method.getName();
                            Class<?> rt = method.getReturnType();
                            try {
                                switch (n) {
                                    case "createDetailView":
                                        mark("nativedetail-create-view");
                                        return contentView;
                                    case "getTitle":
                                        return "连接控制";
                                    case "getMetricsCategory":
                                        return 0;   // 用 0 作为我们自己的分类
                                    case "getToggleState":
                                        return Boolean.valueOf(isActive);
                                    case "setToggleState":
                                        return null;
                                    case "getSettingsIntent":
                                        return null;
                                    case "hasHeader":
                                    case "shouldAnimate":
                                    case "getToggleEnabled":
                                    case "onDoneButtonClicked":
                                        return defaultValue(rt);
                                    default:
                                        return defaultValue(rt);
                                }
                            } catch (Throwable t) {
                                return defaultValue(rt);
                            }
                        }
                    });

            // ── 调系统入口 ───────────────────────────────────────
            Class<?> detailCls = detail.getClass();
            Method target = null;
            for (Method m : detailCls.getMethods()) {
                if (!m.getName().equals("handleShowingDetail")) continue;
                Class<?>[] p = m.getParameterTypes();
                // 7 参版本：(DetailAdapter, View, int, int, int, boolean, QSTileView)
                if (p.length == 7 && p[0].isAssignableFrom(adapterCls)) {
                    target = m;
                    break;
                }
            }
            if (target == null) {
                mark("nativedetail-no-method");
                return false;
            }
            target.setAccessible(true);
            target.invoke(detail, adapter, from, tileColor, inactiveColor,
                    iconBgColor, isActive, tileView);
            sShowing = true;
            mark("nativedetail-shown");
            // ── 入场动画 ─────────────────────────────────────────
            //  ⚠ 系统的 animateIn() 只在内容 View 是 VivoQsTransitionLayout
            //    （抽象类，有 4 个抽象方法）时才播放。我们的内容不是，
            //    所以这里自己补一个与系统节奏一致的淡入+上浮。
            playEnterAnimation(contentView);
            // ── 把一级内容压到不可见 ─────────────────────────────
            //  系统 animateMergedPanel(false) 只把 mQsContainer 的 alpha
            //  降到 FP_UNLOCK_AREA_MIN（约 0.1），一级磁贴仍隐约可见，
            //  与「不要让我看见一级页面」的要求冲突。
            //  这里再补一刀，直接归零（带同样的 250ms 动画）。
            hideQsContainer(detail);
            return true;
        } catch (Throwable t) {
            mark("nativedetail-fail-" + t.getClass().getSimpleName());
            // ⚠ InvocationTargetException 的内层才是真因，必须展开
            try {
                StringBuilder sb = new StringBuilder();
                Throwable cur = t;
                int depth = 0;
                while (cur != null && depth < 8) {
                    sb.append("[level ").append(depth).append("] ")
                      .append(cur.getClass().getName()).append(": ")
                      .append(cur.getMessage()).append('\n');
                    StackTraceElement[] st = cur.getStackTrace();
                    for (int i = 0; i < Math.min(12, st.length); i++) {
                        sb.append("    at ").append(st[i]).append('\n');
                    }
                    cur = cur.getCause();
                    depth++;
                }
                CcGroupExpand.writeFileStatic("/sdcard/nativedetail_err.txt", sb.toString());
            } catch (Throwable ignored) {
            }
            if (sSink != null) {
                sSink.log(Log.WARN, TAG, "show failed: " + t);
            }
            return false;
        }
    }

    static boolean isShowing() {
        return sShowing;
    }

    /**
     * 入场动画：淡入 + 轻微上浮。
     *
     * 参数对齐 vivo 的 animateMergedPanel（250ms），插值用
     * Decelerate 让起步快、收尾稳，观感接近系统详情页。
     */
    private static void playEnterAnimation(final View content) {
        try {
            if (content == null) return;
            content.setAlpha(0f);
            content.setTranslationY(dp(content.getContext(), 12));
            content.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setDuration(250L)
                    .setInterpolator(new android.view.animation.DecelerateInterpolator())
                    .start();
            mark("nativedetail-anim-in");
        } catch (Throwable t) {
            try {
                if (content != null) content.setAlpha(1f);
            } catch (Throwable ignored) {
            }
        }
    }

    private static int dp(Context ctx, int v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }

    /**
     * 把一级内容（mQsContainer）压到不可见。
     *
     * 系统 animateMergedPanel(false) 只把 alpha 降到 FP_UNLOCK_AREA_MIN
     * （约 0.1），一级磁贴仍隐约可见。这里再补一刀归零。
     *
     * ⚠ 字段声明在 VivoQSDetail 类本身（第 58 行 public View mQsContainer），
     *   但 detail.getClass() 可能是子类/代理，所以沿父类链找。
     */
    private static void hideQsContainer(Object detail) {
        try {
            View v = null;
            Class<?> c = detail.getClass();
            while (c != null && v == null) {
                try {
                    java.lang.reflect.Field f = c.getDeclaredField("mQsContainer");
                    f.setAccessible(true);
                    Object o = f.get(detail);
                    if (o instanceof View) v = (View) o;
                } catch (NoSuchFieldException ignored) {
                    c = c.getSuperclass();
                }
            }
            if (v == null) {
                mark("nativedetail-no-container");
                return;
            }
            v.animate().cancel();
            v.animate().setDuration(250L).alpha(0f).start();
            mark("nativedetail-qs-container-hidden");
        } catch (Throwable t) {
            mark("nativedetail-hide-err");
        }
    }

    static void clearShowing() {
        sShowing = false;
    }

    /** 关掉系统详情页（走系统自己的 dismiss）。 */
    static void dismiss(ClassLoader cl, Context ctx) {
        try {
            Object detail = obtainDetail(cl, ctx);
            if (detail == null) return;
            Method m = detail.getClass().getMethod("dismissDetail");
            m.setAccessible(true);
            m.invoke(detail);
            mark("nativedetail-dismissed");
        } catch (Throwable t) {
            mark("nativedetail-dismiss-fail");
        }
        // 清掉我们创建的 TileRecord，避免 tile 回调残留
        try {
            NativeTiles.destroyAll();
        } catch (Throwable ignored) {
        }
        sShowing = false;
    }

    private static Object defaultValue(Class<?> rt) {
        if (rt == boolean.class) return Boolean.FALSE;
        if (rt == int.class) return Integer.valueOf(0);
        if (rt == long.class) return Long.valueOf(0L);
        if (rt == float.class) return Float.valueOf(0f);
        if (rt == double.class) return Double.valueOf(0);
        if (rt == short.class) return Short.valueOf((short) 0);
        if (rt == byte.class) return Byte.valueOf((byte) 0);
        if (rt == char.class) return Character.valueOf('\0');
        return null;
    }
}

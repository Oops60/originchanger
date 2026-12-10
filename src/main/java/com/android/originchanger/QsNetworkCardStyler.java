package com.android.originchanger;

import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * 控制中心「网络连接」卡片的定制。
 *
 * 目标类：
 *   com.vivo.systemuiplugin.systemui.qs.tileimpl.os7.VivoSuperQSConnectGroupTileViewImpl
 *   父类：VivoSuperQSGroupTileViewImpl
 *
 * 原始结构（OS7，三控件）：
 *   RelativeLayout root
 *   ├── RelativeLayout top_group_content   ← 第一行：topContainer(图标) + topLabel(文字)
 *   ├── View divider                        ← 横线
 *   └── FrameLayout bottom_layout
 *       ├── FrameLayout bl_container        ← 左下
 *       └── FrameLayout br_container        ← 右下
 *
 * index 映射（getTileContainerByIndex）：
 *   0 → topContainer   第一行
 *   1 → blContainer    左下
 *   2 → brContainer    右下
 *
 * 本模块要做两件事：
 *   1. 隐藏 divider 横线
 *   2. 支持第 4 个控件：index 3 → 新建容器放到第一行右侧
 */
final class QsNetworkCardStyler {

    private static final String TAG = "BatteryHollow";

    private static final String CLS_CONNECT_GROUP =
            "com.vivo.systemuiplugin.systemui.qs.tileimpl.os7.VivoSuperQSConnectGroupTileViewImpl";
    private static final String CLS_GROUP_BASE =
            "com.vivo.systemuiplugin.systemui.qs.tileimpl.os7.VivoSuperQSGroupTileViewImpl";

    /** 第一行右侧新增的容器（延迟创建） */
    private static final String FIELD_EXTRA_CONTAINER = "mExtraTopContainer";

    private QsNetworkCardStyler() {}

    /** 保存 XposedInterface，供延迟安装时使用 */
    private static XposedInterface sXposed;

    static void install(XposedInterface xposed, ClassLoader cl, LogSink sink) {
        if (xposed != null) sXposed = xposed;
        XposedInterface api = sXposed;
        if (api == null) {
            sink.log(Log.WARN, TAG, "no XposedInterface yet, skip QS card hooks");
            return;
        }
        hookHideDivider(api, cl, sink);
        hookContainerByIndex(api, cl, sink);
        hookCheckLabel(api, cl, sink);
    }

    // ---------------------------------------------------------------- 1. 隐藏横线

    /**
     * hook updateDividerLineBg()，在设置背景色之前把 divider 隐藏。
     * 原方法体：
     *   if (dividerView != null) dividerView.setBackgroundTintList(...);
     *
     * ⚠ 2026-11-18 实证：只 hook 这个方法不够 —— 控件在插件加载时已创建，
     * updateDividerLineBg 只在初始化/主题变化时调用一次，hook 装好后不再触发，
     * 横线仍可见。因此必须三路齐下：
     *   1. hook setDividerView(View) —— 绑定必经过（最可靠）
     *   2. hook onAttachedToWindow() —— attach 时兜底隐藏已有实例
     *   3. hook updateDividerLineBg() —— 防主题变化/重建恢复
     */
    private static void hookHideDivider(XposedInterface xposed, ClassLoader cl, LogSink sink) {
        // 1) setDividerView：赋值点直接隐藏（必触发）
        try {
            Class<?> cls = Class.forName(CLS_GROUP_BASE, false, cl);
            Method m = cls.getDeclaredMethod("setDividerView", View.class);
            xposed.hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object arg0 = chain.getArg(0);
                    Object result = chain.proceed();
                    try {
                        if (arg0 instanceof View) {
                            hideDivider((View) arg0, sink);
                        }
                    } catch (Throwable t) {
                        sink.log(Log.ERROR, TAG, "setDividerView hide failed: " + t);
                    }
                    return result;
                }
            });
            sink.log(Log.INFO, TAG, "hooked setDividerView (hide divider @bind)");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "hook setDividerView skip: " + t);
        }

        // 2) onAttachedToWindow：兜底隐藏已有 dividerView 字段
        try {
            Class<?> cls = Class.forName(CLS_GROUP_BASE, false, cl);
            Method m = cls.getDeclaredMethod("onAttachedToWindow");
            xposed.hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object result = chain.proceed();
                    try {
                        Object self = chain.getThisObject();
                        Object divider = getField(self, "dividerView");
                        if (divider instanceof View) {
                            hideDivider((View) divider, sink);
                        }
                    } catch (Throwable t) {
                        sink.log(Log.ERROR, TAG, "attach hide failed: " + t);
                    }
                    return result;
                }
            });
            sink.log(Log.INFO, TAG, "hooked onAttachedToWindow (hide divider @attach)");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "hook attach skip: " + t);
        }

        // 3) updateDividerLineBg：防主题变化恢复
        try {
            Class<?> cls = Class.forName(CLS_GROUP_BASE, false, cl);
            Method m = cls.getDeclaredMethod("updateDividerLineBg");
            xposed.hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object result = chain.proceed();
                    try {
                        Object divider = getField(chain.getThisObject(), "dividerView");
                        if (divider instanceof View) {
                            hideDivider((View) divider, sink);
                        }
                    } catch (Throwable t) {
                        sink.log(Log.ERROR, TAG, "updateDividerLineBg hide failed: " + t);
                    }
                    return result;
                }
            });
            sink.log(Log.INFO, TAG, "hooked updateDividerLineBg (hide divider @theme)");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "hook updateDividerLineBg skip: " + t);
        }
    }

    /** 隐藏横线：GONE + 高度 0（双保险，防 layout 残留） */
    private static void hideDivider(View divider, LogSink sink) {
        try {
            divider.setVisibility(View.GONE);
            ViewGroup.LayoutParams lp = divider.getLayoutParams();
            if (lp != null) {
                lp.height = 0;
                divider.setLayoutParams(lp);
            }
        } catch (Throwable t) {
            sink.log(Log.ERROR, TAG, "hideDivider failed: " + t);
        }
    }

    // ---------------------------------------------------------------- 2. 支持第 4 个容器

    /**
     * hook getTileContainerByIndex(int)：
     *   原实现 0→top, 1→bl, 2→br，其它返回 null
     *   这里让 3 → 新建的右上容器
     */
    private static void hookContainerByIndex(XposedInterface xposed, ClassLoader cl, LogSink sink) {
        try {
            Class<?> cls = Class.forName(CLS_CONNECT_GROUP, false, cl);
            Method m = cls.getDeclaredMethod("getTileContainerByIndex", int.class);

            xposed.hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object result = chain.proceed();
                    Object indexObj = chain.getArg(0);
                    if (!(indexObj instanceof Integer)) return result;

                    int index = (Integer) indexObj;
                    if (index < 3) return result;      // 0/1/2 走原逻辑

                    Object self = chain.getThisObject();
                    FrameLayout extra = ensureExtraContainer(self, index, sink);
                    return extra != null ? extra : result;
                }
            });
            sink.log(Log.INFO, TAG, "hooked getTileContainerByIndex (4th container)");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "hook containerByIndex skip: " + t);
        }
    }

    /** 创建（或复用）第一行右侧的容器，并挂到 topGroupContent 里 */
    private static FrameLayout ensureExtraContainer(Object tileView, int index, LogSink sink) {
        try {
            if (!(tileView instanceof View)) return null;
            View root = (View) tileView;

            // 已创建过就直接返回
            Object cached = getField(tileView, FIELD_EXTRA_CONTAINER);
            if (cached instanceof FrameLayout) {
                return (FrameLayout) cached;
            }

            // 找到 topGroupContent（第一行容器）
            View topGroup = (View) getField(tileView, "topGroupContent");
            if (!(topGroup instanceof ViewGroup)) {
                sink.log(Log.WARN, TAG, "topGroupContent not a ViewGroup");
                return null;
            }
            ViewGroup topGroupVg = (ViewGroup) topGroup;

            // 找 topContainer（第一行已有图标容器），以它的父级为参照
            View topContainer = (View) getField(tileView, "topContainer");

            FrameLayout extra = new FrameLayout(root.getContext());
            extra.setClipChildren(false);
            extra.setClipToPadding(false);

            // 布局参数：与 topContainer 同尺寸，靠右
            int w = topContainer != null ? topContainer.getWidth() : ViewGroup.LayoutParams.WRAP_CONTENT;
            int h = topContainer != null ? topContainer.getHeight() : ViewGroup.LayoutParams.MATCH_PARENT;
            if (w <= 0) w = ViewGroup.LayoutParams.WRAP_CONTENT;
            if (h <= 0) h = ViewGroup.LayoutParams.MATCH_PARENT;

            ViewGroup.LayoutParams lp = topContainer != null
                    ? topContainer.getLayoutParams()
                    : new ViewGroup.LayoutParams(w, h);

            if (lp instanceof android.widget.RelativeLayout.LayoutParams) {
                android.widget.RelativeLayout.LayoutParams rlp =
                        new android.widget.RelativeLayout.LayoutParams(lp);
                // 靠右、与 topContainer 顶部对齐
                rlp.addRule(android.widget.RelativeLayout.ALIGN_PARENT_END);
                rlp.addRule(android.widget.RelativeLayout.ALIGN_TOP,
                        topContainer != null ? topContainer.getId() : View.NO_ID);
                extra.setLayoutParams(rlp);
            } else {
                extra.setLayoutParams(new ViewGroup.LayoutParams(w, h));
            }

            topGroupVg.addView(extra);

            // 缓存到字段，避免重复创建
            setField(tileView, FIELD_EXTRA_CONTAINER, extra);

            sink.log(Log.INFO, TAG, "created extra container for index " + index);
            return extra;
        } catch (Throwable t) {
            sink.log(Log.ERROR, TAG, "ensureExtraContainer failed: " + t);
            return null;
        }
    }

    // ---------------------------------------------------------------- 3. 第4个控件不显示外置文字

    /**
     * hook checkLabelView(int, View)：
     *   原逻辑 index==0 时给控件挂 topLabel（外置文字），否则用内部描述。
     *   新需求：第一行右侧（index 3）也不显示外置文字，且显示内部描述（默认蓝牙）。
     */
    private static void hookCheckLabel(XposedInterface xposed, ClassLoader cl, LogSink sink) {
        try {
            Class<?> cls = Class.forName(CLS_CONNECT_GROUP, false, cl);
            Method m = cls.getDeclaredMethod("checkLabelView", int.class, View.class);

            xposed.hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object idxObj = chain.getArg(0);
                    if (idxObj instanceof Integer && ((Integer) idxObj) == 3) {
                        // 让 index 3 走"非首个"分支：不挂外置标签、显示内部描述
                        Object[] args = new Object[]{0, chain.getArg(1)};
                        chain.proceed(args);
                        return null;
                    }
                    return chain.proceed();
                }
            });
            sink.log(Log.INFO, TAG, "hooked checkLabelView (4th tile label)");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "hook checkLabel skip: " + t);
        }
    }

    // ---------------------------------------------------------------- 反射工具

    private static Object getField(Object o, String name) {
        if (o == null) return null;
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

    private static void setField(Object o, String name, Object value) {
        if (o == null) return;
        Class<?> c = o.getClass();
        while (c != null) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                f.set(o, value);
                return;
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            } catch (Throwable t) {
                return;
            }
        }
    }

    interface LogSink {
        void log(int priority, String tag, String msg);
    }
}

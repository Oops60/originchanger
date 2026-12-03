package com.vivo.batteryhollow;

import android.content.Context;
import android.graphics.drawable.Drawable;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * 阶段①：把 OriginOS 主磁贴网格的每个磁贴，渲染成 iOS 风格自绘卡片。
 *
 * 原理（照搬 HyperChanger「保留原生模型+交互，只换渲染外壳」）：
 *   - 注入点 GridItemContainer.addContentView$default：原生 VivoQSTileView 被塞进格子壳的瞬间。
 *   - 原生磁贴【保持挂载】但设 INVISIBLE（继续自动收 handleStateChanged 状态、是真实 toggle 源），
 *     再叠上自绘 CcIosTileCardView 渲染 iOS 外观。原生隐藏+自绘可见=视觉替换，非双渲染叠层。
 *   - 自绘卡点击 → 转发 nativeTile.performClick()（触发绑在原生 view 上的 QSTile.click 真实开关）。
 *   - hook VivoQSTileView.handleStateChanged：状态变化时同步到自绘卡。
 *
 * 关键类（反编译实证，见 memory ios-style-cc-blueprint-hyperchanger 与子代理报告）：
 *   GridItemContainer (格子壳, extends RelativeLayout)
 *   VivoQSTileView (原生磁贴, extends QSTileView→LinearLayout)，字段 mQSTileState:QSTile$State
 *   QSTile$State public 字段 label/secondaryLabel/icon/state（state==2 激活）
 *   QSTile$Icon.getDrawable(Context) → Drawable
 *
 * 安全：全 chain.proceed()、反射 try/catch、Safety 断路器；非破坏、不删原生 view。
 */
final class CcIosTileHook {

    private static final String TAG = "CcIosTileHook";

    private static final String CLS_GRID_ITEM_CONTAINER =
            "com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.view.GridItemContainer";
    private static final String CLS_VIVO_QS_TILE_VIEW =
            "com.vivo.systemuiplugin.systemui.qs.VivoQSTileView";

    /** nativeTile(原生磁贴) → 自绘卡片 的映射，用于 handleStateChanged 同步。 */
    private static final java.util.WeakHashMap<View, CcIosTileCardView> MIRROR =
            new java.util.WeakHashMap<>();

    interface LogSink {
        void log(int priority, String tag, String msg);
    }

    private CcIosTileHook() {}

    static void install(final XposedInterface xposed, final ClassLoader pluginCl,
                        final LogSink sink) {
        if (xposed == null || pluginCl == null) return;
        int ok = 0;

        // 1) hook GridItemContainer.addContentView$default（静态合成版，实际调用点用的它）
        ok += hookAddContentView(xposed, pluginCl, sink, true) ? 1 : 0;
        // 1b) 同时 hook 实例重载 addContentView(View,II[I)，两条路都覆盖
        ok += hookAddContentView(xposed, pluginCl, sink, false) ? 1 : 0;

        // 2) hook VivoQSTileView.handleStateChanged(QSTile$State)：状态变化同步到自绘卡
        ok += hookHandleStateChanged(xposed, pluginCl, sink) ? 1 : 0;

        sink.log(Log.INFO, TAG, "CcIosTileHook installed, hooked=" + ok + "/3");
        mark("installed-" + ok);
    }

    private static boolean hookAddContentView(final XposedInterface xposed,
                                              final ClassLoader pluginCl,
                                              final LogSink sink, boolean synthetic) {
        try {
            Class<?> container = Class.forName(CLS_GRID_ITEM_CONTAINER, false, pluginCl);
            Method m;
            if (synthetic) {
                m = container.getDeclaredMethod("addContentView$default",
                        container, View.class, int.class, int.class, int[].class,
                        int.class, Object.class);
            } else {
                m = container.getDeclaredMethod("addContentView",
                        View.class, int.class, int.class, int[].class);
            }
            xposed.hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object r = chain.proceed();   // 原生磁贴先正常挂进格子壳
                    try {
                        Object self = chain.getThisObject(); // GridItemContainer
                        View nativeTile = findNativeTileArg(chain, synthetic);
                        if (self instanceof ViewGroup && nativeTile != null) {
                            overlayIosCard((ViewGroup) self, nativeTile, sink);
                        }
                    } catch (Throwable t) {
                        Safety.fail("cc-ios-addcontent", t);
                    }
                    return r;
                }
            });
            return true;
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "hookAddContentView(" + synthetic + ") skip: " + t);
            return false;
        }
    }

    /** 从 chain 参数里取出原生磁贴 View：synthetic 版是 arg1，实例版是 arg0。 */
    private static View findNativeTileArg(XposedInterface.Chain chain, boolean synthetic) {
        try {
            int idx = synthetic ? 1 : 0;
            Object arg = chain.getArg(idx);
            if (arg instanceof View) {
                return (View) arg;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static boolean hookHandleStateChanged(final XposedInterface xposed,
                                                  final ClassLoader pluginCl,
                                                  final LogSink sink) {
        try {
            Class<?> tileViewCls = Class.forName(CLS_VIVO_QS_TILE_VIEW, false, pluginCl);
            Class<?> stateCls = Class.forName(
                    "com.android.systemui.plugins.qs.QSTile$State", false, pluginCl);
            Method m = tileViewCls.getDeclaredMethod("handleStateChanged", stateCls);
            xposed.hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object r = chain.proceed();
                    try {
                        Object self = chain.getThisObject();
                        if (self instanceof View) {
                            CcIosTileCardView card = MIRROR.get((View) self);
                            if (card != null) {
                                Object stateArg = chain.getArg(0);
                                if (stateArg != null) {
                                    applyState(card, stateArg, (Context) card.getContext());
                                }
                            }
                        }
                    } catch (Throwable t) {
                        Safety.fail("cc-ios-state", t);
                    }
                    return r;
                }
            });
            return true;
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "hookHandleStateChanged skip: " + t);
            return false;
        }
    }

    /**
     * 在格子壳(ViewGroup)里：把原生磁贴设 INVISIBLE，叠上自绘 iOS 卡（填满格子），
     * 点击转发给原生磁贴，登记 MIRROR 供状态同步。
     */
    private static void overlayIosCard(final ViewGroup container, final View nativeTile,
                                       final LogSink sink) {
        if (nativeTile.getTag() != null) return; // 已处理过（防重复叠）
        try {
            Context ctx = nativeTile.getContext();
            final CcIosTileCardView card = new CcIosTileCardView(ctx);

            // 用原生磁贴当前状态初始化自绘卡
            Object state = readField(nativeTile, "mQSTileState");
            if (state != null) {
                applyState(card, state, ctx);
            }

            // 点击转发：自绘卡 → 原生磁贴 performClick（触发真实 QSTile.toggle）
            card.setListener(new CcIosTileCardView.TileListener() {
                @Override
                public void onTileClick(View v) {
                    try {
                        nativeTile.performClick();
                    } catch (Throwable t) {
                        Safety.fail("cc-ios-click", t);
                    }
                }

                @Override
                public void onTileLongClick(View v) {
                    try {
                        nativeTile.performLongClick();
                    } catch (Throwable t) {
                        Safety.fail("cc-ios-longclick", t);
                    }
                }
            });

            // 原生磁贴隐藏（仍挂载收状态、仍是 toggle 源），自绘卡填满格子
            nativeTile.setVisibility(View.INVISIBLE);
            nativeTile.setTag(card); // 标记已处理 + 防重复

            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT);
            container.addView(card, lp);
            MIRROR.put(nativeTile, card);
            mark("overlay");
        } catch (Throwable t) {
            Safety.fail("cc-ios-overlay", t);
        }
    }

    /** 从 QSTile$State 提取 label/secondaryLabel/icon/state 灌进自绘卡。 */
    private static void applyState(CcIosTileCardView card, Object state, Context ctx) {
        try {
            CharSequence label = (CharSequence) readField(state, "label");
            CharSequence secondary = (CharSequence) readField(state, "secondaryLabel");
            Object iconObj = readField(state, "icon");
            Object stateVal = readField(state, "state");
            boolean active = (stateVal instanceof Integer) && ((Integer) stateVal) >= 2;

            Drawable icon = null;
            if (iconObj != null) {
                try {
                    Method gd = iconObj.getClass().getMethod("getDrawable", Context.class);
                    icon = (Drawable) gd.invoke(iconObj, ctx);
                } catch (Throwable ignored) {
                }
            }
            card.setTile(label, secondary, icon, active);
        } catch (Throwable t) {
            Safety.fail("cc-ios-applystate", t);
        }
    }

    private static Object readField(Object obj, String name) {
        Class<?> c = obj.getClass();
        while (c != null) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(obj);
            } catch (Throwable ignored) {
            }
            c = c.getSuperclass();
        }
        return null;
    }

    private static void mark(String suffix) {
        try {
            java.io.File dir = new java.io.File(
                    "/data/user_de/0/com.android.systemui/batteryhollow/");
            if (!dir.exists()) dir.mkdirs();
            java.io.File f = new java.io.File(dir, "cciostile." + suffix + ".mark");
            if (!f.exists()) {
                java.io.FileWriter w = new java.io.FileWriter(f);
                w.write(String.valueOf(System.currentTimeMillis()));
                w.close();
            }
        } catch (Throwable ignored) {
        }
    }
}
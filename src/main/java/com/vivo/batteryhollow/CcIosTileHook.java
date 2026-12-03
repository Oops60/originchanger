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

    /** nativeTile(原生磁贴) → 自绘卡片 的映射，用于 handleStateChanged 同步 + 防重复。 */
    private static final java.util.WeakHashMap<View, CcIosTileCardView> MIRROR =
            new java.util.WeakHashMap<>();

    /** 已 overlay 过的原生磁贴（防重复，替代 getTag——原生 view 自己用 setTag 存数据会冲突）。 */
    private static final java.util.WeakHashMap<View, Boolean> OVERLAID =
            new java.util.WeakHashMap<>();

    /** 已挂 handleStateChanged 钩子的类（每类只钩一次，覆盖子类重写）。 */
    private static final java.util.Set<Class<?>> STATE_HOOKED =
            java.util.Collections.synchronizedSet(new java.util.HashSet<>());

    /** 保存 xposed 引用，供 overlay 时按运行时类懒注册状态钩子。 */
    private static volatile XposedInterface sXposed;

    interface LogSink {
        void log(int priority, String tag, String msg);
    }

    private CcIosTileHook() {}

    static void install(final XposedInterface xposed, final ClassLoader pluginCl,
                        final LogSink sink) {
        if (xposed == null || pluginCl == null) return;
        sXposed = xposed;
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
                    mark("addcontent-fired");
                    Object r = chain.proceed();   // 原生磁贴先正常挂进格子壳
                    try {
                        Object self = chain.getThisObject(); // GridItemContainer
                        View nativeTile = findNativeTileArg(chain, synthetic);
                        sink.log(Log.INFO, TAG, "addContentView fired, synthetic=" + synthetic
                                + ", self=" + (self != null ? self.getClass().getName() : "null")
                                + ", nativeTile=" + (nativeTile != null
                                    ? nativeTile.getClass().getName() : "null"));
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
        diag("overlayIosCard enter: container=" + container.getClass().getName()
                + " nativeTile=" + nativeTile.getClass().getName());
        if (OVERLAID.containsKey(nativeTile)) {
            diag("skip: already overlaid");
            return;
        }
        try {
            Context ctx = nativeTile.getContext();
            final CcIosTileCardView card = new CcIosTileCardView(ctx);
            diag("step1: card created");

            // 用原生磁贴当前状态初始化自绘卡（多路取：mQSTileState → tile.getState()）
            Object state = readField(nativeTile, "mQSTileState");
            if (state == null) {
                state = readStateViaTile(nativeTile);
            }
            diag("step2: state=" + (state != null ? "found" : "NULL"));

            // ⚠ 特殊 widget / 无内容磁贴跳过：
            // 1) state==null：磁贴状态还没加载，此时 overlay 只会得到一张空白卡（之后状态
            //    handleStateChanged 也不一定能补上）→ 空白 bug 根源。跳过，走原生。
            // 2) state 无 icon：连接组卡/媒体/亮度/音量/第三方app磁贴 不是标准开关磁贴，
            //    有各自渲染 → 跳过，走原生（符合系统、不出 bug）。
            if (state == null) {
                diag("skip: state null (not loaded), render native");
                return;
            }
            Object iconObj = readField(state, "icon");
            if (iconObj == null) {
                diag("skip: special widget (no icon in state), render native");
                return;
            }

            // 尺寸诊断：看容器 vs 原生磁贴实际宽高，定位 MATCH_PARENT 错位根因
            diag("dims: container=" + container.getWidth() + "x" + container.getHeight()
                    + " nativeTile=" + nativeTile.getWidth() + "x" + nativeTile.getHeight()
                    + " containerPad=" + container.getPaddingLeft() + ","
                    + container.getPaddingTop() + "," + container.getPaddingRight()
                    + "," + container.getPaddingBottom());

            applyState(card, state, ctx);
            diag("step2b: applyState done");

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
            diag("step3: listener set");

            // 原生磁贴隐藏（仍挂载收状态、仍是 toggle 源），自绘卡填满格子
            nativeTile.setVisibility(View.INVISIBLE);
            OVERLAID.put(nativeTile, Boolean.TRUE); // 标记已处理（不用 setTag，避开陷阱）
            diag("step4: native hidden");

            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT);
            container.addView(card, lp);
            diag("step5: card added to container");

            MIRROR.put(nativeTile, card);
            // 按运行时具体类懒注册 handleStateChanged 钩子（覆盖子类重写，确保状态同步）
            ensureStateHook(nativeTile.getClass());
            sink.log(Log.INFO, TAG, "overlay applied on " + nativeTile.getClass().getName());
            mark("overlay");
            diag("step6: overlay COMPLETE");
        } catch (Throwable t) {
            diag("EXCEPTION in overlayIosCard: " + t);
            Safety.fail("cc-ios-overlay", t);
        }
    }

    /** 文件诊断：写 /data/user_de/0/.../batteryhollow/cciostile.diag.log（不依赖 logcat，不丢）。 */
    private static void diag(String msg) {
        java.io.FileWriter w = null;
        try {
            java.io.File dir = new java.io.File(
                    "/data/user_de/0/com.android.systemui/batteryhollow/");
            if (!dir.exists()) dir.mkdirs();
            w = new java.io.FileWriter(new java.io.File(dir, "cciostile.diag.log"), true);
            w.write(System.currentTimeMillis() + " " + msg + "\n");
        } catch (Throwable ignored) {
        } finally {
            if (w != null) try { w.close(); } catch (Throwable ignored) {}
        }
    }

    /** 按运行时具体类懒注册 handleStateChanged 钩子（每类一次，覆盖子类重写，确保状态同步）。 */
    private static void ensureStateHook(final Class<?> runtimeCls) {
        if (runtimeCls == null || STATE_HOOKED.contains(runtimeCls)) return;
        final XposedInterface api = sXposed;
        if (api == null) return;
        STATE_HOOKED.add(runtimeCls);
        try {
            Class<?> stateCls = Class.forName(
                    "com.android.systemui.plugins.qs.QSTile$State", false,
                    runtimeCls.getClassLoader());
            Method m = findMethod(runtimeCls, "handleStateChanged");
            if (m == null || m.getParameterCount() != 1) return;
            api.hook(m).intercept(new XposedInterface.Hooker() {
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
                                    applyState(card, stateArg, card.getContext());
                                }
                            }
                        }
                    } catch (Throwable t) {
                        Safety.fail("cc-ios-state", t);
                    }
                    return r;
                }
            });
        } catch (Throwable ignored) {
        }
    }

    /** 回退：从 nativeTile 关联的 tile 取状态（tileView 无 mQSTileState 时用）。 */
    private static Object readStateViaTile(View nativeTile) {
        // VivoQSTileView 可能有 getTile()/getQSTile()，tile 再 getState()
        for (String mn : new String[]{"getQSTile", "getTile"}) {
            try {
                Method m = findMethod(nativeTile.getClass(), mn);
                if (m == null) continue;
                Object tile = m.invoke(nativeTile);
                if (tile == null) continue;
                Method gs = findMethod(tile.getClass(), "getState");
                if (gs != null) {
                    Object st = gs.invoke(tile);
                    if (st != null) return st;
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static Method findMethod(Class<?> c, String name) {
        while (c != null) {
            try {
                return c.getDeclaredMethod(name);
            } catch (Throwable ignored) {
            }
            c = c.getSuperclass();
        }
        return null;
    }

    /** 从 QSTile$State 提取 label/secondaryLabel/icon/state 灌进自绘卡。图标多路取。 */
    private static void applyState(CcIosTileCardView card, Object state, Context ctx) {
        try {
            CharSequence label = (CharSequence) readField(state, "label");
            CharSequence secondary = (CharSequence) readField(state, "secondaryLabel");
            Object iconObj = readField(state, "icon");
            Object stateVal = readField(state, "state");
            boolean active = (stateVal instanceof Integer) && ((Integer) stateVal) >= 2;

            Drawable icon = extractIcon(iconObj, ctx);
            diag("applyState: state=" + stateVal
                    + " label=" + (label != null ? label.toString() : "null")
                    + " iconObj=" + (iconObj != null ? iconObj.getClass().getSimpleName() : "null")
                    + " drawable=" + (icon != null ? icon.getClass().getSimpleName() : "NULL"));
            card.setTile(label, secondary, icon, active);
        } catch (Throwable t) {
            Safety.fail("cc-ios-applystate", t);
        }
    }

    /** 图标多路取：getDrawable(Context) → getDrawable() → 无参 drawable getter。 */
    private static Drawable extractIcon(Object iconObj, Context ctx) {
        if (iconObj == null) return null;
        // 路1: getDrawable(Context)
        try {
            Method m = iconObj.getClass().getMethod("getDrawable", Context.class);
            Object d = m.invoke(iconObj, ctx);
            if (d instanceof Drawable) return (Drawable) d;
        } catch (Throwable ignored) {
        }
        // 路2: getDrawable() 无参
        try {
            Method m = findMethod(iconObj.getClass(), "getDrawable");
            if (m != null) {
                Object d = m.invoke(iconObj);
                if (d instanceof Drawable) return (Drawable) d;
            }
        } catch (Throwable ignored) {
        }
        // 路3: 任意返回 Drawable 的无参 getter（getDrawable* / icon）
        for (Method m : iconObj.getClass().getMethods()) {
            if (m.getParameterCount() == 0
                    && Drawable.class.isAssignableFrom(m.getReturnType())) {
                try {
                    Object d = m.invoke(iconObj);
                    if (d instanceof Drawable) return (Drawable) d;
                } catch (Throwable ignored) {
                }
            }
        }
        return null;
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
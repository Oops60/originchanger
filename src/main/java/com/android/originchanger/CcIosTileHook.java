package com.android.originchanger;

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

    /** 自绘卡 → 原生磁贴（reveal 时用来隐藏原生）。 */
    private static final java.util.WeakHashMap<CcIosTileCardView, View> CARD_TO_NATIVE =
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

        // 「排版移植」独立于 overlay：始终按开关安装
        if (TILE_SPAN_2) {
            hookTileSpan2(xposed, pluginCl, sink);
        }
        if (GRID_2_COLUMNS) {
            hookGridColumns(xposed, pluginCl, sink);
        }

        // 「自绘 overlay」受开关控制（会替换原生内容，暂停中）
        if (!OVERLAY_ENABLED) {
            sink.log(Log.INFO, TAG, "CcIosTileHook: overlay disabled, layout hooks only");
            return;
        }

        // 1) hook GridItemContainer.addContentView$default（静态合成版，实际调用点用的它）
        ok += hookAddContentView(xposed, pluginCl, sink, true) ? 1 : 0;
        // 1b) 同时 hook 实例重载 addContentView(View,II[I)，两条路都覆盖
        ok += hookAddContentView(xposed, pluginCl, sink, false) ? 1 : 0;

        // 2) hook VivoQSTileView.handleStateChanged(QSTile$State)：状态变化同步到自绘卡
        ok += hookHandleStateChanged(xposed, pluginCl, sink) ? 1 : 0;

        sink.log(Log.INFO, TAG, "CcIosTileHook installed, hooked=" + ok + "/3");
        mark("installed-" + ok);
    }

    /** 自绘 overlay 总开关（替换原生磁贴内容）。2026-12-04 暂停：会破坏原生彩色图标。 */
    private static final boolean OVERLAY_ENABLED = false;

    /** 排版移植开关：磁贴项 spanSize=2 → 4 列变 2 列大卡（HyperChanger 排版）。
     *  ⚠ 2026-12-04 实测无效：vivo 用 TileSlot(row,column) 绝对定位，忽略 spanSize。已关。 */
    private static final boolean TILE_SPAN_2 = false;

    /**
     * 给每个磁贴项设 spanSize=2（不改 GridLayoutManager 的 spanCount，避免破坏 TileSlot 定位）。
     * 反射调用 LayoutParams.setSpanSize(int)，兼容 GridLayoutManager.LayoutParams。
     */
    private static void hookTileSpan2(final XposedInterface xposed,
                                      final ClassLoader pluginCl, final LogSink sink) {
        try {
            Class<?> container = Class.forName(CLS_GRID_ITEM_CONTAINER, false, pluginCl);
            Method m = container.getDeclaredMethod("addContentView$default",
                    container, View.class, int.class, int.class, int[].class,
                    int.class, Object.class);
            xposed.hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object r = chain.proceed();
                    try {
                        Object self = chain.getThisObject();
                        // synthetic 版 this 为 null，用 arg0
                        Object target = self != null ? self : chain.getArg(0);
                        if (target instanceof View) {
                            applySpan2((View) target, sink);
                        }
                    } catch (Throwable t) {
                        Safety.fail("cc-ios-span", t);
                    }
                    return r;
                }
            });
            sink.log(Log.INFO, TAG, "hookTileSpan2 installed");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "hookTileSpan2 skip: " + t);
        }
    }

    /** 反射把 GridLayoutManager.LayoutParams.spanSize 设为 2。 */
    private static void applySpan2(View itemView, LogSink sink) {
        try {
            ViewGroup.LayoutParams lp = itemView.getLayoutParams();
            if (lp == null) return;
            // 优先调用 setSpanSize(int)
            Method m = findMethod2(lp.getClass(), "setSpanSize", int.class);
            if (m != null) {
                m.invoke(lp, 2);
                itemView.setLayoutParams(lp);
                return;
            }
            // 退化为直接改字段
            Field f = findField2(lp.getClass(), "spanSize");
            if (f == null) f = findField2(lp.getClass(), "mSpanSize");
            if (f != null) {
                f.setAccessible(true);
                f.setInt(lp, 2);
                itemView.setLayoutParams(lp);
            }
        } catch (Throwable t) {
            Safety.fail("cc-ios-span-apply", t);
        }
    }

    private static Field findField2(Class<?> c, String name) {
        while (c != null) {
            try {
                return c.getDeclaredField(name);
            } catch (Throwable ignored) {
            }
            c = c.getSuperclass();
        }
        return null;
    }

    /** 是否把网格改成 2 列大卡（实验开关，可快速回退）。
     *  2026-12-04 关闭：用户明确"不是放大问题"，且硬改列数会破坏 TileSlot 绝对定位。 */
    private static final boolean GRID_2_COLUMNS = false;

    /** hook SpringGridLayoutManager 构造（内部 const/4 p1,0x4 硬编码 4 列）→ 改 2 列。 */
    private static void hookGridColumns(final XposedInterface xposed,
                                        final ClassLoader pluginCl, final LogSink sink) {
        try {
            Class<?> cls = Class.forName(
                    "com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.view.SpringGridLayoutManager",
                    false, pluginCl);
            java.lang.reflect.Constructor<?>[] ctors = cls.getDeclaredConstructors();
            for (final java.lang.reflect.Constructor<?> ctor : ctors) {
                try {
                    xposed.hook(ctor).intercept(new XposedInterface.Hooker() {
                        @Override
                        public Object intercept(XposedInterface.Chain chain) throws Throwable {
                            Object r = chain.proceed();
                            try {
                                Object self = chain.getThisObject();
                                if (self != null) {
                                    Method sp = findMethod2(self.getClass(), "setSpanCount", int.class);
                                    if (sp != null) {
                                        sp.invoke(self, 2);
                                        sink.log(Log.INFO, TAG, "grid spanCount set to 2 (large cards)");
                                        mark("grid-2col");
                                    }
                                }
                            } catch (Throwable t) {
                                Safety.fail("cc-ios-grid", t);
                            }
                            return r;
                        }
                    });
                    sink.log(Log.INFO, TAG, "hookGridColumns ok on " + ctor);
                } catch (Throwable t) {
                    sink.log(Log.WARN, TAG, "hookGridColumns ctor skip: " + t);
                }
            }
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "hookGridColumns skip: " + t);
        }
    }

    /** 在类层次里找带参数的方法。 */
    private static Method findMethod2(Class<?> c, String name, Class<?>... params) {
        while (c != null) {
            try {
                return c.getDeclaredMethod(name, params);
            } catch (Throwable ignored) {
            }
            c = c.getSuperclass();
        }
        return null;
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
                                    reveal(card);   // 状态到位 → 显示自绘卡、隐藏原生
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

            // 特殊 widget 跳过（有各自渲染，磁贴卡无法正确呈现）→ 走原生：
            //   1) state 无 icon（连接组卡/第三方app磁贴）
            //   2) label 属于特殊 widget（亮度/音量/媒体播放器/连接中心——它们是滑条/媒体卡/入口，
            //      不是开关磁贴，套磁贴卡只会得到空白卡）
            if (state != null) {
                Object iconObj = readField(state, "icon");
                if (iconObj == null) {
                    diag("skip: special widget (no icon in state), render native");
                    return;
                }
                CharSequence lbl = (CharSequence) readField(state, "label");
                String label = lbl != null ? lbl.toString() : "";
                if (isSpecialWidgetLabel(label)) {
                    diag("skip: special widget label=" + label + ", render native");
                    return;
                }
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
            diag("step3: listener set");

            // 卡默认隐藏、原生保持可见 → 无空白窗口。状态就绪后再 reveal 换掉原生。
            card.setVisibility(View.INVISIBLE);
            OVERLAID.put(nativeTile, Boolean.TRUE);

            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT);
            container.addView(card, lp);
            diag("step5: card added to container");

            MIRROR.put(nativeTile, card);
            CARD_TO_NATIVE.put(card, nativeTile);
            // 按运行时具体类懒注册 handleStateChanged 钩子（覆盖子类重写，确保状态同步）
            ensureStateHook(nativeTile.getClass());

            // 状态已就绪 → 立即填充并 reveal
            if (state != null) {
                applyState(card, state, ctx);
                reveal(card);
                diag("step6: overlay COMPLETE (state ready)");
            } else {
                diag("step6: overlay PENDING (state null, waiting handleStateChanged)");
            }
            sink.log(Log.INFO, TAG, "overlay applied on " + nativeTile.getClass().getName()
                    + ", stateReady=" + (state != null));
            mark("overlay");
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
                                    reveal(card);   // 状态到位 → 显示自绘卡、隐藏原生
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

    /** 特殊 widget 的 label（亮度/音量/媒体/连接中心等），它们不该套磁贴卡。 */
    private static boolean isSpecialWidgetLabel(String label) {
        if (label == null || label.isEmpty()) return false;
        return label.equals("亮度") || label.equals("音量")
                || label.equals("媒体播放器") || label.equals("连接中心")
                || label.equals("设备中心") || label.equals("播放器");
    }

    /** 状态就绪后 reveal：显示自绘卡、隐藏原生磁贴（无空白窗口的关键）。 */
    private static void reveal(CcIosTileCardView card) {
        if (card == null) return;
        View nativeTile = CARD_TO_NATIVE.get(card);
        if (nativeTile != null) {
            nativeTile.setVisibility(View.INVISIBLE);   // 原生仍挂载收状态/响应点击，仅不可见
        }
        if (card.getVisibility() != View.VISIBLE) {
            card.setVisibility(View.VISIBLE);
        }
        diag("reveal: card visible, native hidden");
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
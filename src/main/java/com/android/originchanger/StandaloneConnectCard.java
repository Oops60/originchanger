package com.android.originchanger;

import android.content.Context;
import android.view.View;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * 独立连接卡工厂（2026-12-10）
 *
 * ══════════════════════════════════════════════════════════════
 * 目的
 * ══════════════════════════════════════════════════════════════
 *  二级菜单要「每个 2x2 都是一张 connect_group 样式的玻璃卡，
 *  卡内只有一个指定图标」。
 *
 *  之前的做法是 host.createTile("connect_group") —— 但那返回的是
 *  **系统缓存单例**，它的 params 和子 View 与一级菜单共享，
 *  改任何东西都会污染一级菜单。
 *
 *  本类的做法：直接用公开构造函数 **new 一个全新的实例**，
 *  每个卡片互相独立，也完全不碰一级菜单。
 *
 * ══════════════════════════════════════════════════════════════
 * 可行性依据（jadx 实证）
 * ══════════════════════════════════════════════════════════════
 *  A. VivoQSTileBaseViewImpl$BaseQSTileViewParams
 *     （第 60 行）public final class BaseQSTileViewParams
 *                 extends AbstractQSTileViewParams
 *     无参构造，字段全 public。
 *
 *  B. 系统自己就会补全 params（VivoQSTileBaseViewImpl 第 114-118 行）：
 *         if (params.mQSTileBgShapeParams == null)
 *             params.mQSTileBgShapeParams = new QSTileBgShapeParams();
 *         if (params.mQSTileBgColorParams == null)
 *             params.mQSTileBgColorParams = new QSTileBgColorParams();
 *     ⇒ 我们只填必要字段即可，颜色/形状留 null 让系统补。
 *
 *  C. 构造函数（VivoSuperQSConnectGroupTileViewImpl 第 192 行）：
 *         public VivoSuperQSConnectGroupTileViewImpl(
 *                 Context context, AbstractQSTileViewParams params) {
 *             super(context, params);
 *             this.viewModel = new ConnectGroupViewModel(...);   // 仅建对象
 *         }
 *     ⚠ 它**没有**调用 viewModel.init()（那在 initChildTiles() 里），
 *       所以独立实例不会自己去拉设备列表 / 注册监听。
 *
 *  D. addChildTileView（第 202 行）是 public：
 *         public final void addChildTileView(TileRecord rec, int i)
 *     它会先清空目标容器里的旧 VivoQSTileView，再 addView 新的。
 *     ⇒ 可以直接把任意 TileRecord 塞进任意槽位。
 *
 *  E. getTileContainerByIndex（第 280 行）是 public：
 *         0 → topContainer / 1 → blContainer / 2 → brContainer / else null
 *
 * ══════════════════════════════════════════════════════════════
 * 用法
 * ══════════════════════════════════════════════════════════════
 *     View card = StandaloneConnectCard.create(ctx, cl, width, height);
 *     StandaloneConnectCard.fill(card, host, cl, spec, slot);
 *     StandaloneConnectCard.keepOnly(card, slot);
 * ══════════════════════════════════════════════════════════════
 */
final class StandaloneConnectCard {

    private static final String CLS_VIEW =
            "com.vivo.systemuiplugin.systemui.qs.tileimpl.os7.VivoSuperQSConnectGroupTileViewImpl";
    private static final String CLS_PARAMS =
            "com.vivo.systemuiplugin.systemui.qs.tileimpl.VivoQSTileBaseViewImpl$BaseQSTileViewParams";
    private static final String CLS_SIZE =
            "com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.model.TileSizeEnum";

    private StandaloneConnectCard() {
    }

    private static void mark(String n) {
        try {
            String safe = n.replaceAll("[^A-Za-z0-9_.-]", "_");
            java.io.FileOutputStream fo = new java.io.FileOutputStream(
                    "/sdcard/scard_" + safe + ".txt");
            fo.write((System.currentTimeMillis() + " " + n).getBytes());
            fo.close();
        } catch (Throwable ignored) {
        }
    }

    private static Field fieldOf(Class<?> c, String name) {
        while (c != null) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            } catch (Throwable t) {
                return null;
            }
        }
        return null;
    }

    private static Object getField(Object o, String name) {
        if (o == null) return null;
        Field f = fieldOf(o.getClass(), name);
        if (f == null) return null;
        try {
            return f.get(o);
        } catch (Throwable t) {
            return null;
        }
    }

    private static void setField(Object o, String name, Object v) {
        if (o == null) return;
        Field f = fieldOf(o.getClass(), name);
        if (f == null) return;
        try {
            f.set(o, v);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 创建一个完全独立的连接卡实例（不经过 host.createTile，不命中缓存）。
     *
     * @param w 期望宽度（px），传 0 则先不设
     * @param h 期望高度（px），传 0 则先不设
     * @return 卡片 View，失败返回 null
     */
    static View create(Context ctx, ClassLoader cl, int w, int h, Object host) {
        try {
            // ══════════════════════════════════════════════════════════
            // 方案：用 host.createTileRecord("connect_group") 造一个磁贴记录
            // ══════════════════════════════════════════════════════════
            //  之前担心「共享单例」，实测 VivoSuperQSTileHost.createTile
            //  并没有缓存 —— 它每次都遍历 mQsFactories 调 createTile，
            //  直接返回新对象：
            //      public VivoQSTile createTile(String str, boolean z) {
            //          for (factory : mQsFactories) {
            //              t = factory.createTile(str, true, z);
            //              if (t != null) { ...; return t; }   // ← 新对象
            //          }
            //      }
            //
            //  所以每条 record 都是独立的 tileView。
            //  真正导致「污染一级菜单」的是：我改了共享的
            //  mQSTileBgShapeParams（那个 params 确实被系统复用于
            //  updateBgSize），而不是 share 了 tileView 本身。
            //
            //  现在只做「造 record + 管可见性」，不动 params 尺寸，
            //  避免再次污染。
            // ══════════════════════════════════════════════════════════
            java.lang.reflect.Method createTile = null;
            java.lang.reflect.Method createRecord = null;
            for (java.lang.reflect.Method m : host.getClass().getMethods()) {
                if (m.getName().equals("createTile") && m.getParameterCount() == 2
                        && m.getParameterTypes()[0] == String.class) {
                    createTile = m;
                } else if (m.getName().equals("createTileRecord")
                        && m.getParameterCount() == 1) {
                    createRecord = m;
                }
            }
            if (createTile == null || createRecord == null) {
                mark("no-host-methods");
                return null;
            }
            createTile.setAccessible(true);
            createRecord.setAccessible(true);
            Object tile = createTile.invoke(host, "connect_group", false);
            if (tile == null) {
                mark("tile-null");
                return null;
            }
            Object rec = createRecord.invoke(host, tile);
            if (rec == null) {
                mark("record-null");
                return null;
            }
            Object tv = null;
            try {
                java.lang.reflect.Field f = rec.getClass().getDeclaredField("tileView");
                f.setAccessible(true);
                tv = f.get(rec);
            } catch (Throwable t) {
                mark("no-tileview-field");
            }
            if (!(tv instanceof View)) {
                mark("tileview-not-view-" + (tv == null ? "null" : tv.getClass().getName()));
                return null;
            }
            View v = (View) tv;

            if (w > 0 && h > 0) {
                v.setMinimumWidth(w);
                v.setMinimumHeight(h);
                android.view.ViewGroup.LayoutParams lp = v.getLayoutParams();
                if (lp != null) {
                    lp.width = w;
                    lp.height = h;
                    v.setLayoutParams(lp);
                }
                // ══════════════════════════════════════════════════
                // 设置 bgShape 尺寸，否则卡片底不渲染（只有圆图标）
                // ══════════════════════════════════════════════════
                //  这条 record 是刚才 createTileRecord 新建的，
                //  它的 params / bgShape 属于这个独立 tileView，
                //  不是共享单例，改它不会影响一级菜单。
                try {
                    Object params = getField(v, "mParams");
                    if (params == null) params = getField(v, "params");
                    Object shape = getField(params, "mQSTileBgShapeParams");
                    if (shape != null) {
                        setField(shape, "mBgWidth", w);
                        setField(shape, "mBgHeight", h);
                        // 28dp 圆角 = 112px
                        setField(shape, "mBgClipRadius", Math.min(w, h) / 8);
                        mark("shape-set-" + w + "x" + h);
                    } else {
                        mark("no-shape");
                    }
                    // iconFrame 撑满
                    Object iconFrame = getField(v, "iconFrame");
                    if (iconFrame instanceof View) {
                        View f = (View) iconFrame;
                        android.view.ViewGroup.LayoutParams flp = f.getLayoutParams();
                        if (flp != null) {
                            flp.width = w;
                            flp.height = h;
                            f.setLayoutParams(flp);
                        }
                    }
                } catch (Throwable t) {
                    mark("shape-err-" + t.getClass().getSimpleName());
                }
            }
            mark("created-" + w + "x" + h);
            return v;
        } catch (Throwable t) {
            mark("create-err-" + t.getClass().getSimpleName() + "-" + t.getMessage());
            return null;
        }
    }

    /**
     * 造一个全新的 params 实例。
     *
     * BaseQSTileViewParams 是非静态内部类，直接 newInstance 会
     * NoSuchMethodException。它的构造签名实际是：
     *     BaseQSTileViewParams(VivoQSTileBaseViewImpl outer)
     * 所以需要先拿一个 VivoQSTileBaseViewImpl 实例。
     *
     * 路径：
     *   1) 从 host 已创建的磁贴里找任意一个 VivoQSTileBaseViewImpl
     *   2) 用它的 Class.getConstructor(外层类) 建 params
     */
    private static Object newParamsFromHost(ClassLoader cl, Object host) {
        try {
            // ⚠ 注意两个极易混淆的类名：
            //   VivoQSTileBaseViewImpl   ← 有 BaseQSTileViewParams 内部类
            //   VivoBaseQSTileViewImpl   ← VivoSuperQSTileViewImpl 的真正父类
            //   两者都继承 VivoQSTileView，是**兄弟**关系，不是父子。
            //   我们要的外层实例是后者（实际磁贴视图的类型）。
            Class<?> baseCls = Class.forName(
                    "com.vivo.systemuiplugin.systemui.qs.tileimpl.os7.VivoBaseQSTileViewImpl",
                    false, cl);
            Class<?> paramsCls = Class.forName(CLS_PARAMS, false, cl);

            // ══════════════════════════════════════════════════════════
            // 路径 1：让 host 造一个真磁贴，读它的 mParams 当模板
            // ══════════════════════════════════════════════════════════
            //  VivoQSTileBaseViewImpl 第 218-220 行：
            //      public AbstractQSTileViewParams getViewParams() {
            //          return this.mParams;
            //      }
            //  mParams 就是 BaseQSTileViewParams 实例，它的
            //  **getClass().getDeclaringClass() 就是外层类**，
            //  拿这个外层类 + 一个实例就能 new 出新的 params。
            // ══════════════════════════════════════════════════════════
            Object outer = findTileViewInstance(host, baseCls);
            if (outer == null) {
                outer = makeTempTileView(host, cl, baseCls);
            }
            if (outer == null) {
                mark("no-outer-instance");
                return null;
            }

            // 诊断：打印 params 类的所有构造签名
            StringBuilder sigs = new StringBuilder();
            for (Constructor<?> c : paramsCls.getDeclaredConstructors()) {
                sigs.append("(");
                for (Class<?> t : c.getParameterTypes()) {
                    sigs.append(t.getSimpleName()).append(",");
                }
                sigs.append(") ");
            }
            mark("ctor-sigs-" + sigs);

            // 用外层实例造 params（非静态内部类构造签名带 outer）
            for (Constructor<?> c : paramsCls.getDeclaredConstructors()) {
                Class<?>[] pt = c.getParameterTypes();
                if (pt.length >= 1 && (pt[0].isInstance(outer)
                        || isSubclassByName(outer, pt[0].getSimpleName()))) {
                    c.setAccessible(true);
                    Object[] args = new Object[pt.length];
                    args[0] = outer;
                    try {
                        Object r = c.newInstance(args);
                        mark("params-built-" + pt.length);
                        return r;
                    } catch (Throwable t) {
                        mark("params-ctor-fail-" + pt.length + "-"
                                + t.getClass().getSimpleName());
                    }
                }
            }
            mark("no-matching-ctor");
        } catch (Throwable t) {
            mark("params-err-" + t.getClass().getSimpleName());
        }
        return null;
    }

    /**
     * 用 host 造一个磁贴，拿到它的 tileView 当外层实例。
     *
     * 依据（VivoSuperQSTileHost 实证）：
     *     public TileRecord createTileRecord(VivoQSTile t) {
     *         TileRecord r = new TileRecord();
     *         r.tile = t;
     *         r.tileView = createTileViewV2(t, false, true, false);   // ← View
     *         ...
     *     }
     * 所以要先 createTile 拿 VivoQSTile，再 createTileRecord 拿 TileRecord，
     * 最后读 record.tileView —— 它才是 VivoQSTileBaseViewImpl。
     */
    private static Object makeTempTileView(Object host, ClassLoader cl, Class<?> baseCls) {
        try {
            java.lang.reflect.Method createTile = null;
            java.lang.reflect.Method createRecord = null;
            for (java.lang.reflect.Method m : host.getClass().getMethods()) {
                if (m.getName().equals("createTile") && m.getParameterCount() == 2
                        && m.getParameterTypes()[0] == String.class) {
                    createTile = m;
                } else if (m.getName().equals("createTileRecord")
                        && m.getParameterCount() == 1) {
                    createRecord = m;
                }
            }
            if (createTile == null || createRecord == null) {
                mark("no-host-methods");
                return null;
            }
            createTile.setAccessible(true);
            createRecord.setAccessible(true);
            Object tile = createTile.invoke(host, "wifi", false);
            if (tile == null) {
                mark("temp-tile-null");
                return null;
            }
            Object rec = createRecord.invoke(host, tile);
            if (rec == null) {
                mark("temp-record-null");
                return null;
            }
            // TileRecord.tileView
            // ⚠ 不能用 isInstance 判断：不同 ClassLoader 加载的同名类
            //   不是同一个 Class 对象（实测 VivoSuperQSTileViewImpl
            //   明明是 VivoQSTileBaseViewImpl 的子类却 isInstance=false）。
            //   改为按「类名层级里出现过目标类名」判断。
            for (java.lang.reflect.Field f : rec.getClass().getDeclaredFields()) {
                try {
                    f.setAccessible(true);
                    Object v = f.get(rec);
                    if (isSubclassByName(v, "VivoBaseQSTileViewImpl")) {
                        mark("temp-tileview-ok");
                        return v;
                    }
                } catch (Throwable ignored) {
                }
            }
            // 兜底：tileView 字段名已知
            try {
                java.lang.reflect.Field f = rec.getClass().getDeclaredField("tileView");
                f.setAccessible(true);
                Object v = f.get(rec);
                if (isSubclassByName(v, "VivoBaseQSTileViewImpl")) {
                    mark("temp-tileview-field");
                    return v;
                }
                mark("tileview-not-base-" + (v == null ? "null" : v.getClass().getName()));
            } catch (Throwable t) {
                mark("no-tileview-field");
            }
        } catch (Throwable t) {
            mark("temp-tile-err-" + t.getClass().getSimpleName());
        }
        return null;
    }

    /**
     * 跨 ClassLoader 的「是不是这个类（或子类）」判断。
     * 反射拿到的 Class 可能来自不同加载器，isInstance 会误判为 false，
     * 所以沿父类链比类名。
     */
    private static boolean isSubclassByName(Object o, String simpleName) {
        if (o == null) return false;
        Class<?> c = o.getClass();
        while (c != null && c != Object.class) {
            if (c.getSimpleName().equals(simpleName)) return true;
            if (c.getName().endsWith("." + simpleName)) return true;
            c = c.getSuperclass();
        }
        return false;
    }

    /** 在 host 里找任意一个 VivoQSTileBaseViewImpl 实例。 */
    private static Object findTileViewInstance(Object host, Class<?> baseCls) {
        try {
            for (java.lang.reflect.Field f : host.getClass().getDeclaredFields()) {
                f.setAccessible(true);
                Object v = f.get(host);
                if (v == null) continue;
                if (isSubclassByName(v, "VivoBaseQSTileViewImpl")) return v;
                if (v instanceof java.util.Map) {
                    for (Object o : ((java.util.Map<?, ?>) v).values()) {
                        if (isSubclassByName(o, "VivoBaseQSTileViewImpl")) return o;
                        // TileRecord 里也可能包着 tileView
                        if (o != null) {
                            for (java.lang.reflect.Field ff : o.getClass().getDeclaredFields()) {
                                try {
                                    ff.setAccessible(true);
                                    Object iv = ff.get(o);
                                    if (isSubclassByName(iv, "VivoBaseQSTileViewImpl")) return iv;
                                } catch (Throwable ignored) {
                                }
                            }
                        }
                    }
                }
                if (v instanceof java.util.Collection) {
                    for (Object o : ((java.util.Collection<?>) v)) {
                        if (isSubclassByName(o, "VivoBaseQSTileViewImpl")) return o;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /**
     * 把目标磁贴塞进指定槽位。完全独立于一级菜单。
     *
     * @param slot 0=顶部 / 1=左下 / 2=右下
     */
    static boolean fill(View card, Object host, ClassLoader cl, String spec, int slot) {
        try {
            // 用 host 造一个 TileRecord（磁贴本体是系统磁贴，独立实例）
            Method createTile = null;
            Method createRecord = null;
            Class<?> tileCls = Class.forName(
                    "com.vivo.systemuiplugin.android.systemui.qs.VivoQSTile", false, cl);
            for (Method m : host.getClass().getMethods()) {
                if (m.getName().equals("createTile") && m.getParameterCount() == 2
                        && m.getParameterTypes()[0] == String.class) {
                    createTile = m;
                } else if (m.getName().equals("createTileRecord")
                        && m.getParameterCount() == 1
                        && m.getParameterTypes()[0].isAssignableFrom(tileCls)) {
                    createRecord = m;
                }
            }
            if (createTile == null || createRecord == null) {
                mark("no-host-methods");
                return false;
            }
            createTile.setAccessible(true);
            createRecord.setAccessible(true);

            Object tile = createTile.invoke(host, spec, false);
            if (tile == null) {
                mark("tile-null-" + spec);
                return false;
            }
            Object rec = createRecord.invoke(host, tile);
            if (rec == null) {
                mark("record-null-" + spec);
                return false;
            }

            // addChildTileView(TileRecord, int) —— public
            for (Method m : card.getClass().getMethods()) {
                if (!m.getName().equals("addChildTileView")) continue;
                if (m.getParameterCount() != 2) continue;
                if (m.getParameterTypes()[1] != int.class) continue;
                m.setAccessible(true);
                m.invoke(card, rec, slot);
                mark("filled-" + spec + "-slot" + slot);
                return true;
            }
            mark("no-addchild");
            return false;
        } catch (Throwable t) {
            mark("fill-err-" + spec + "-" + t.getClass().getSimpleName());
            return false;
        }
    }

    /**
     * 只保留一个图标，隐藏其余全部。
     *
     * ══════════════════════════════════════════════════════════════
     * 结构（dump 实测）
     * ══════════════════════════════════════════════════════════════
     *  iconFrame
     *    0 VivoEffectSimpleView                  背板
     *    1 VivoEffectRelativeLayout              卡片布局
     *        0 RelativeLayout 0x770b08ed         top_group_content
     *            0 FrameLayout 0x770b08ec        ← topContainer（槽位 0）
     *            1 VivoQSLabelTextView
     *            2 FrameLayout 0xffffffff        ← 幽灵格
     *            3 FrameLayout 0xffffffff        ← 幽灵格
     *        1 View 0x770b0245                   分隔线
     *        2 FrameLayout 0x770b0119            bottom_layout
     *            0 FrameLayout 0x770b00fc        ← blContainer（槽位 1）
     *            1 FrameLayout 0x770b0129        ← brContainer（槽位 2）
     *
     * ⚠ 关键：top_group_content 里那 2 个「无 id」的 FrameLayout
     *   也会渲染图标。getTileContainerByIndex(0) 只返回第一个，
     *   另外两个不受它控制 —— 这就是之前「保留了容器但图标还是
     *   显示 WiFi」的原因。
     *
     * 所以这里不再依赖槽位号，而是：
     *   收集所有「装着 VivoQSTileView 的容器」→ 只留第 keepIndex 个
     * ══════════════════════════════════════════════════════════════
     */
    static void keepOnly(View card, int keepIndex) {
        try {
            java.util.List<View> holders = new java.util.ArrayList<>();
            collectIconHolders(card, holders);
            int n = holders.size();
            for (int i = 0; i < n; i++) {
                holders.get(i).setVisibility(i == keepIndex ? View.VISIBLE : View.INVISIBLE);
            }
            mark("keeponly-" + keepIndex + "-of-" + n);
        } catch (Throwable t) {
            mark("keeponly-err-" + t.getClass().getSimpleName());
        }
    }

    /**
     * 收集所有「实际承载图标」的容器，按视觉顺序排列：
     * 先 top_group_content 里的 3 格，再 bottom_layout 里的 2 格。
     */
    private static void collectIconHolders(View card, java.util.List<View> out) {
        Object iconFrame = getField(card, "iconFrame");
        if (!(iconFrame instanceof android.view.ViewGroup)) return;
        android.view.ViewGroup frame = (android.view.ViewGroup) iconFrame;

        // 找到卡片布局层（VivoEffectRelativeLayout，含 top_group_content 和 bottom_layout）
        android.view.ViewGroup cardLayout = null;
        for (int i = 0; i < frame.getChildCount(); i++) {
            View c = frame.getChildAt(i);
            if (c instanceof android.view.ViewGroup && c.getId() == 0x770b06f7) {
                cardLayout = (android.view.ViewGroup) c;
                break;
            }
        }
        if (cardLayout == null) {
            for (int i = 0; i < frame.getChildCount(); i++) {
                View c = frame.getChildAt(i);
                if (c instanceof android.view.ViewGroup) {
                    cardLayout = (android.view.ViewGroup) c;
                }
            }
        }
        if (cardLayout == null) return;

        // 先 top_group_content（横向），再 bottom_layout（纵向）
        android.view.ViewGroup topGroup = null;
        android.view.ViewGroup bottom = null;
        for (int i = 0; i < cardLayout.getChildCount(); i++) {
            View c = cardLayout.getChildAt(i);
            if (!(c instanceof android.view.ViewGroup)) continue;
            android.view.ViewGroup g = (android.view.ViewGroup) c;
            if (c.getId() == 0x770b08ed || looksLikeTopGroup(g)) {
                topGroup = g;
            } else if (c.getId() == 0x770b0119 || g.getChildCount() == 2) {
                bottom = g;
            }
        }

        if (topGroup != null) {
            for (int k = 0; k < topGroup.getChildCount(); k++) {
                View sub = topGroup.getChildAt(k);
                if (sub instanceof android.widget.FrameLayout
                        && !(sub instanceof android.widget.TextView)) {
                    out.add(sub);
                }
            }
        }
        if (bottom != null) {
            for (int k = 0; k < bottom.getChildCount(); k++) {
                View sub = bottom.getChildAt(k);
                if (sub instanceof android.widget.FrameLayout) {
                    out.add(sub);
                }
            }
        }
    }

    /** 结构判据：子元素里既有 FrameLayout 又有 TextView，就是 top_group_content。 */
    private static boolean looksLikeTopGroup(android.view.ViewGroup g) {
        boolean hasFrame = false;
        boolean hasText = false;
        for (int i = 0; i < g.getChildCount(); i++) {
            View c = g.getChildAt(i);
            if (c instanceof android.widget.TextView) hasText = true;
            else if (c instanceof android.widget.FrameLayout) hasFrame = true;
        }
        return hasFrame && hasText;
    }

    /** 让卡片内容铺满整个卡片尺寸。 */
    static void stretch(View card, int w, int h) {
        try {
            Field shapeField = fieldOf(card.getClass(), "params");
            if (shapeField != null) {
                Object params = shapeField.get(card);
                Object shape = getField(params, "mQSTileBgShapeParams");
                if (shape != null) {
                    setField(shape, "mBgWidth", w);
                    setField(shape, "mBgHeight", h);
                }
            }
            mark("stretched-" + w + "x" + h);
        } catch (Throwable t) {
            mark("stretch-err");
        }
    }
}

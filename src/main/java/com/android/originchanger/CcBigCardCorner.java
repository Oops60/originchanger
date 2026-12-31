package com.android.originchanger;

import android.util.Log;
import android.view.View;
import android.view.ViewParent;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

import io.github.libxposed.api.XposedInterface;

/**
 * 只调「最上面两个大组件」的圆角（连接卡 + 媒体卡），其余组件一律不动。
 *
 * ── 为什么这么绕（全部是实测踩出来的）──────────────���─────────
 * 1) 卡片玻璃层结构：
 *      VivoSuperQSConnectGroupTileViewImpl      （连接卡）
 *        └ FrameLayout
 *            └ VivoEffectSimpleView   ← background = null
 *    玻璃由 vivo 材质引擎渲染，**没有 drawable 圆角可改**。
 *
 * 2) clipToOutline + OutlineProvider 无效：
 *    把半径设成 6dp 与 31dp 截图逐像素无差异，玻璃走独立渲染层，
 *    不受 View canvas 裁剪影响。
 *
 * 3) 唯一有效：VivoMaterialBlurDelegator.setMaterialCornerRadius(View, CornerRadius)
 *    但运行期 com.vivo.aospblur.model.CornerRadius 的
 *    getDeclaredConstructors() 返回**空数组**，无法 new。
 *    → 用 Unsafe.allocateInstance 绕过构造器，直接填 4 个 public float 字段。
 *    （已实测：调用后界面圆角确实变小）
 *
 * 4) 注入点：
 *    原先分别 hook 连接卡 onAttachedToWindow / set4x2MixWidget，
 *    前者会误抓音量组（继承方法，所有 GroupTile 都触发），
 *    后者媒体卡根本不触发。
 *    → 统一 hook 玻璃层 VivoEffectSimpleView.onAttachedToWindow，
 *      向上看父链判断属于哪个卡，且只处理该卡里最外层的玻璃
 *      （连接卡内部每个子磁贴也有自己的 VivoEffectSimpleView，必须排除）。
 *
 * 目标圆角 28dp：vivo 原生 31dp，小 3dp，接近 iOS 大卡观感。
 *
 * 安全：全 chain.proceed()、反射 try/catch、Safety 断路器；失败仅打日志。
 */
final class CcBigCardCorner {

    private static final String TAG = "CcBigCorner";

    /** 目标圆角：28dp（vivo 原生 31dp，按 iOS 大卡量级小一点） */
    /** 2026-12-27：保持原值不变，G3 平滑由 CcG3Corner 仅替换曲线实现。 */
    static final float TARGET_RADIUS_DP = 28f;

    /** 媒体卡 outline 测试半径（明显偏小，用于验证裁剪是否真的起作用） */
    private static final float MEDIA_TEST_RADIUS_DP = 6f;

    private static final String CLS_GLASS =
            "com.vivo.systemuiplugin.systemui.qs.ui.VivoEffectSimpleView";
    private static final String CLS_DELEGATOR = "com.vivo.blur.VivoMaterialBlurDelegator";
    private static final String CLS_CORNER = "com.vivo.aospblur.model.CornerRadius";

    /** 目标卡的容器类名特征（父链匹配） */
    private static final String[] TARGET_PARENTS = {
            "VivoSuperQSConnectGroupTileViewImpl",   // 连接卡（4 个开关）
            "Vivo4x2MixWidgetContainer",             // 媒体卡

            // ── 二级（长按展开）面板 ────────────────────────────────
            // 🔴 2026-12-26 新增。用户反馈：
            //   「动画期间还是按系统原生的所有尺寸和圆角，
            //     导致跟一级界面交接可以很明显的发现跳变」
            //
            //   设备实测（animprobe.dump-*.mark）：
            //     二级面板 VivoQsBrightnessDetailSeekBar 440x1200
            //       customRadiusX=188.0 customRadiusY=188.0   ← 原生
            //     二级根   VivoQsBrightnessDetail       1440x3168
            //       customRadiusX=243.0 customRadiusY=265.0   ← 原生
            //     一级滑条 VivoSuperQSTileCustomViewImpl  224x560
            //
            //   ⇒ 一级走本类的 provider 拿到 28dp，
            //     二级不在名单里 → 拿系统原生 188/243px → 交接处跳变。
            //
            //   ⚠ 名字必须带 "Detail"：一级滑条叫 VivoQsBrightnessSeekBar
            //     和 VivoQsVolumeSeekBar（无 Detail），不会误伤一级。
            "VivoQsBrightnessDetail",                // 亮度二级根 + 面板
            "VivoQsVolumeDetail",                    // 音量二级根 + 面板
    };

    interface LogSink {
        void log(int priority, String tag, String msg);
    }

    /** vivo 官方圆角回调接口（插件 dex） */
    private static final String CLS_FILLET_PROVIDER =
            "com.vivo.systemuiplugin.systemui.qs.utils.CustomFilletProvider";

    /** 圆角档位提供者 */
    private static final String CLS_PICKER =
            "com.vivo.systemuiplugin.systemui.qs.external.VivoColorAndCornerPicker";

    /** 插件内依赖注入容器（取 picker 单例用） */
    private static final String CLS_LOCAL_DEP =
            "com.vivo.systemuiplugin.LocalDependency";

    /** 探针开关：只观察 vivo 何时回调 getRadius，不改变半径 */
    private static final boolean PROBE_FILLET_PROVIDER = false;

    /** 每个玻璃层最多记多少条探针日志 */
    private static final int PROBE_LOG_LIMIT = 0;

    /** 媒体卡相关的 View 类（插件 vivoqscenter.view 包） */
    private static final String[] MEDIA_CLASSES = {
            "com.vivo.systemuiplugin.systemui.vivoqscenter.view.VivoQsMixMusicContainer",
            "com.vivo.systemuiplugin.systemui.vivoqscenter.view.Vivo4x2MixWidgetContainer",
    };

    private static volatile int mediaProbed;

    /** 媒体卡探针最多抓几次 */
    private static final int MEDIA_PROBE_LIMIT = 0;

    /** 是否对媒体卡本体启用 outline 裁剪（实验开关） */
    private static final boolean MEDIA_OUTLINE_CLIP = false;

    /** 测试：对媒体卡用材质 API 设圆角 */
    private static final boolean MEDIA_MATERIAL_CORNER = false;

    /** 测试：给媒体卡画红色背景 */
    private static final boolean MEDIA_PAINT_TEST = false;

    /**
     * 媒体卡圆角（新路径，2026-12-05）。
     *
     * ── 之前为什么全都失败 ────────────────────────────────
     * 之前一直对 VivoMaterialBlurDelegator.setMaterialCornerRadius 寄予厚望，
     * 但 smali 证实：该方法内部是
     *   CachedReflectUtils.invokeMethod(view, "setMaterialCornerRadius", ...)
     * ——**反射调用 view 自身的同名方法**，找不到就静默返回，不抛异常。
     *
     * 而整个插件里实现 setMaterialCornerRadius 的只有两个类：
     *   VivoVolumeSeekbarBackground.setMaterialCornerRadius()   （无参）
     *   Builder.setMaterialCornerRadius(F)
     * 媒体卡路径上的任何 View 都没有这个方法 → 反射必然失败 → 改不动。
     *
     * ── 正确路径 ────────────────────────────────────────
     * VivoBaseQSTileViewImpl.initBgView()（smali L3269-3336）：
     *   v0 = new VivoEffectSimpleView(context, null, 0, 0xe);
     *   this.bgView = v0;
     *
     * 而 VivoEffectSimpleView 有**真实实现**的圆角方法：
     *   setCustomRadius(F, F)
     *   setCustomFilletProvider(CustomFilletProvider)
     *   updateFilletClipPath()
     *
     * 媒体卡的 customView 通过 setHwlayParentView(this) 挂在
     * VivoSuperQSTileCustomViewImpl 上（smali L2948），
     * 所以它的玻璃就是这个父级 tile view 的 bgView。
     *
     * → hook initBgView，若该 tile 的子树里有媒体卡，就对 bgView
     *   调 setCustomRadius。
     */
    /**
     * 2026-12-13 关闭。
     *
     * 媒体卡的圆角改由 {@link CcMediaRadiusHelper} 接管（hook VivoEffectHelper.getRadius）。
     * 原因：VivoQsMixMusicContainer 的 setCustomRadius / updateFilletClipPath /
     * useTileRadius / setUseG2Corner **方法体全是 return-void**，
     * 这条路径即使“调用成功”也永远不改变像素，留着只会产生误导性的
     * 「applied via inst-1f」日志。
     */
    private static final boolean MEDIA_BGVIEW_CUSTOM_RADIUS = false;

    /**
     * 2026-12-13 关闭。
     *
     * 同样是空方法调用（VivoQsMixMusicContainer 自己那套材质接口全被置空），
     * 每帧 layout 都跑一遍纯属浪费，且会写误导性 mark。
     */
    private static final boolean MEDIA_APPLY_VIA_CONTAINER = false;

    /**
     * 媒体卡目标圆角（dp）。
     *
     * 2026-12-12 改为与连接卡共用 {@link #TARGET_RADIUS_DP}（28dp）。
     *
     * 之前是 34.8dp（按 iOS 大卡 38pt × 360/393 换算），结果媒体卡比连接区更圆，
     * 两张卡并排时圆角明显不齐 —— 用户要求「媒体卡的圆角跟连接区对齐」。
     *
     * ⚠ 媒体卡的圆角有两条路径都会写，而且会打架：
     *   ① 玻璃层 hook（TARGET_PARENTS 含 Vivo4x2MixWidgetContainer）→ 28dp
     *   ② 本类的 setCustomRadius（applyMediaCustomRadius）→ 原来是 34.8dp
     *   ② 是后写的，覆盖 ①，所以媒体卡实际是 34.8dp。
     * 统一到同一个常量后两边不再冲突。
     */
    private static final float MEDIA_RADIUS_DP = TARGET_RADIUS_DP;

    /** 媒体卡圆角承载者的 OutlineProvider 类名（OriginOS 混淆名） */
    private static final String MEDIA_PROBE_TAG = "com.originui.core.utils.c";

    /** tile view 基类（initBgView 所在） */
    private static final String CLS_TILE_BASE =
            "com.vivo.systemuiplugin.systemui.qs.tileimpl.os7.VivoBaseQSTileViewImpl";

    private static final java.util.Set<View> mediaTileHooked =
            java.util.Collections.newSetFromMap(
                    new java.util.WeakHashMap<View, Boolean>());

    private static int bgHookLog;
    private static int probeCount;
    private static int probeFailCount;

    private CcBigCardCorner() {}

    /**
     * 读取 vivo 当前圆角档位对应的像素半径（系统默认值）。
     *
     * 链路（smali 实证）：
     *   LocalDependency.sDependency.getDependencyInner(VivoColorAndCornerPicker.class)
     *     → getTileClipRadiusValue()  → 6/18/25/31dp 之一
     */
    private static int systemClipRadiusPx(ClassLoader pluginCl) {
        try {
            Class<?> pickerCls = Class.forName(CLS_PICKER, false, pluginCl);
            Class<?> ldCls = Class.forName(CLS_LOCAL_DEP, false, pluginCl);
            Object ld = ldCls.getField("sDependency").get(null);
            Object picker = ldCls.getMethod("getDependencyInner", Object.class)
                    .invoke(ld, pickerCls);
            Object r = pickerCls.getMethod("getTileClipRadiusValue").invoke(picker);
            return (r instanceof Integer) ? (Integer) r : -1;
        } catch (Throwable t) {
            return -1;
        }
    }

    /**
     * 探针：给每块玻璃装一个 CustomFilletProvider，观察 vivo 何时、以什么参数回调。
     *
     * vivo 的官方圆角回调接口（smali 实证）：
     *   interface CustomFilletProvider { int getRadius(int filletLevel, View view); }
     * 消费点：VivoEffectHelper 内 2 处，传入的是 getFilletLevel() 的档位值。
     *
     * ⚠ 本阶段只观察、不改变行为：返回值恒等于系统默认半径。
     */
    private static void installFilletProbe(final View glass, final ClassLoader pluginCl,
                                           final LogSink sink) {
        installFilletProbe(glass, pluginCl, sink, null);
    }

    /** forcedTarget != null 时，该玻璃一律按此目标改圆角（用于媒体卡）。 */
    private static void installFilletProbe(final View glass, final ClassLoader pluginCl,
                                           final LogSink sink, final String forcedTarget) {
        if (PROBE_FILLET_PROVIDER == false) return;
        try {
            final int defPx = systemClipRadiusPx(pluginCl);
            if (defPx < 0) {
                sink.log(Log.WARN, TAG, "fillet probe: 取不到系统圆角，跳过");
                return;
            }
            final float density = glass.getResources().getDisplayMetrics().density;
            final int targetPx = Math.round(TARGET_RADIUS_DP * density);
            final int[] applied = {0};
            Class<?> providerCls = Class.forName(CLS_FILLET_PROVIDER, false, pluginCl);
            Object provider = Proxy.newProxyInstance(pluginCl, new Class<?>[]{providerCls},
                    new InvocationHandler() {
                        private int hits;

                        @Override
                        public Object invoke(Object proxy, Method method, Object[] args) {
                            if ("getRadius".equals(method.getName())) {
                                int level = (args != null && args.length > 0
                                        && args[0] instanceof Integer) ? (Integer) args[0] : -999;
                                View target = (args != null && args.length > 1
                                        && args[1] instanceof View) ? (View) args[1] : null;
                                if (hits++ < PROBE_LOG_LIMIT) {
                                    sink.log(Log.INFO, TAG, "fillet probe: level=" + level
                                            + " def=" + defPx
                                            + " chain=" + chainOf(target)
                                            + " target=" + (target == null ? null
                                                    : matchTarget(target))
                                            + " outer=" + (target != null
                                                    && isOuterMostGlass(target)));
                                }
                                // 只改「目标卡的最外层玻璃」，其余一律回系统默认值
                                boolean forced = forcedTarget != null
                                        && forcedTarget.startsWith("MEDIA?")
                                        && isMediaTileGlass(target);
                                boolean isTarget = forced
                                        || (forcedTarget != null && !forcedTarget.startsWith("MEDIA?"))
                                        || (target != null
                                            && matchTarget(target) != null
                                            && isOuterMostGlass(target));
                                if (!isTarget) return defPx;
                                if (applied[0]++ == 0) {
                                    sink.log(Log.INFO, TAG, "corner applied: "
                                            + matchTarget(target) + " -> "
                                            + TARGET_RADIUS_DP + "dp (was " + defPx + "px)");
                                }
                                return targetPx;
                            }
                            if ("hashCode".equals(method.getName())) return System.identityHashCode(proxy);
                            if ("equals".equals(method.getName())) return proxy == args[0];
                            if ("toString".equals(method.getName())) return "OriginChangerFilletProbe";
                            return null;
                        }
                    });
            glass.getClass().getMethod("setCustomFilletProvider", providerCls)
                    .invoke(glass, provider);
            if (probeCount++ == 0) {
                sink.log(Log.INFO, TAG, "fillet probe installed on "
                        + glass.getClass().getSimpleName() + ", def=" + defPx + "px");
            }
        } catch (Throwable t) {
            if (probeFailCount++ < 3) {
                sink.log(Log.WARN, TAG, "fillet probe skip: " + t);
            }
        }
    }

    static void install(final XposedInterface xposed, final ClassLoader pluginCl,
                        final LogSink sink) {
        if (xposed == null || pluginCl == null) return;
        int hooked = 0;
        try {
            Class<?> glass = Class.forName(CLS_GLASS, false, pluginCl);
            // ⚠ VivoEffectSimpleView 没有覆写 onAttachedToWindow（实测 NoSuchMethod），
            //   改为 hook 它的构造器 + addOnAttachStateChangeListener，
            //   在 attach 后 post 一帧再判父链（此时父链已构建完整）。
            for (final java.lang.reflect.Constructor<?> ctor : glass.getDeclaredConstructors()) {
                try {
                    xposed.hook(ctor).intercept(new XposedInterface.Hooker() {
                        @Override
                        public Object intercept(XposedInterface.Chain chain) throws Throwable {
                            Object r = chain.proceed();
                            try {
                                Object self = chain.getThisObject();
                                if (self instanceof View) {
                                    final View v = (View) self;
                                    // 装 vivo 官方圆角回调探针（先观察，不改行为）
                                    installFilletProbe(v, pluginCl, sink);
                                    v.addOnAttachStateChangeListener(
                                            new View.OnAttachStateChangeListener() {
                                                @Override
                                                public void onViewAttachedToWindow(View view) {
                                                    // post 到下一帧：父链此时才完整
                                                    view.post(new Runnable() {
                                                        @Override
                                                        public void run() {
                                                            handleGlass(v, sink, pluginCl);
                                                        }
                                                    });
                                                }

                                                @Override
                                                public void onViewDetachedFromWindow(View view) {
                                                }
                                            });
                                }
                            } catch (Throwable t) {
                                Safety.fail("big-corner-ctor", t);
                            }
                            return r;
                        }
                    });
                    hooked++;
                } catch (Throwable t) {
                    sink.log(Log.WARN, TAG, "hook ctor skip: " + t);
                }
            }
            sink.log(Log.INFO, TAG, "CcBigCardCorner installed, ctors=" + hooked
                    + ", radius=" + TARGET_RADIUS_DP + "dp");
            // 媒体卡的玻璃层不是 VivoEffectSimpleView（实测：CC 全展开时 8 个
            // EffectSimpleView 分别是连接卡/音量组/亮度/音量/专注/普通磁贴，无媒体卡）。
            // 单独 dump 媒体卡容器子树，找出它真正的材质视图。
            hookMediaContainer(xposed, pluginCl, sink);
            hookTileBgView(xposed, pluginCl, sink);
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "CcBigCardCorner install skip: " + t);
        }
        mark(hooked > 0 ? "installed-" + hooked : "install-fail");
    }

    /**
     * 媒体卡（2×4 音乐卡）圆角。
     *
     * ── 结构实证（smali）──
     *   VivoQsMixMusicContainer  extends ResizableContainerView extends FrameLayout
     *     implements VivoEffectView            ← 是接口，不是 VivoEffectSimpleView 子类
     *   所以 VivoEffectSimpleView 的构造 hook 抓不到它。
     *
     *   VivoEffectView 接口里**没有** setCustomFilletProvider；
     *   该类虽有一个同名方法，但方法体是空的（只做非空检查后 return）。
     *   → 媒体卡的圆角不是走材质引擎，而是普通 View 的 background/clip。
     */
    /**
     * 媒体卡圆角（正确路径）。
     *
     * 层级判定实测：给 root 上红、子层上绿，得到**直角**黄色矩形且完全盖住玻璃
     * → 媒体卡的玻璃在 VivoQsMixMusicContainer **之下**，由父级
     *   VivoSuperQSTileCustomViewImpl 的 bgView 绘制。该 bgView 由
     *   VivoBaseQSTileViewImpl.initBgView() 创建并存进 bgView 字段。
     *
     * 故：hook initBgView，若 this 是 VivoSuperQSTileCustomViewImpl 且子树里有
     * VivoQsMixMusicContainer，就对 bgView 装圆角 provider（强制目标 = 媒体卡）。
     */
    private static void hookTileBgView(final XposedInterface xposed,
                                       final ClassLoader pluginCl, final LogSink sink) {
        try {
            markText("tile-hook", "enter cls=" + CLS_TILE_BASE);
            Class<?> base = Class.forName(CLS_TILE_BASE, false, pluginCl);
            markText("tile-hook", "class ok=" + base.getName()
                    + " cl=" + base.getClassLoader());
            Method initBg = base.getDeclaredMethod("initBgView");
            initBg.setAccessible(true);
            markText("tile-hook", "method ok: " + initBg);
            xposed.hook(initBg).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object r = chain.proceed();
                    try {
                        Object self = chain.getThisObject();
                        if (!(self instanceof View)) return r;
                        final View tile = (View) self;
                        markText("tile-intercept", "tile=" + tile.getClass().getName()
                                + " isCustom=" + tile.getClass().getName()
                                        .contains("VivoSuperQSTileCustomViewImpl"));
                        if (bgHookLog++ < 6) {
                            sink.log(Log.INFO, TAG, "initBgView called on "
                                    + tile.getClass().getName());
                        }
                        if (!tile.getClass().getName().contains("VivoSuperQSTileCustomViewImpl")) {
                            return r;
                        }
                        Field f = null;
                        for (Class<?> c = tile.getClass(); c != null && f == null;
                             c = c.getSuperclass()) {
                            try {
                                f = c.getDeclaredField("bgView");
                            } catch (NoSuchFieldException ignored) {
                            }
                        }
                        if (f == null) return r;
                        f.setAccessible(true);
                        Object bg = f.get(tile);
                        if (!(bg instanceof View)) return r;
                        final View bgView = (View) bg;
                        bgView.addOnLayoutChangeListener(
                                new View.OnLayoutChangeListener() {
                                    @Override
                                    public void onLayoutChange(View view, int l, int t, int r2,
                                                               int b, int ol, int ot, int or, int ob) {
                                        if (mediaTileHooked.contains(bgView)) return;
                                        mediaTileHooked.add(bgView);
                                        // 判定推迟到 provider 回调时（那时子树一定完整）
                                        installFilletProbe(bgView, pluginCl, sink,
                                                "MEDIA?" + System.identityHashCode(tile));
                                        final boolean isMedia = isMediaTileGlass(bgView);
                                        markText("bgview", "isMediaGlass=" + isMedia
                                                + "\ncls=" + bgView.getClass().getName()
                                                + "\nbounds=" + bgView.getLeft() + ","
                                                + bgView.getTop() + " "
                                                + bgView.getWidth() + "x"
                                                + bgView.getHeight());
                                        if (MEDIA_BGVIEW_CUSTOM_RADIUS && isMedia) {
                                            applyMediaCustomRadius(bgView, sink);
                                        }
                                    }
                                });
                    } catch (Throwable t) {
                        Safety.fail("tile-bgview", t);
                    }
                    return r;
                }
            });
            sink.log(Log.INFO, TAG, "initBgView hook installed");
            markText("tile-hook", "hook installed OK");
        } catch (Throwable t) {
            markText("tile-hook", "FAIL: " + t);
            sink.log(Log.WARN, TAG, "initBgView hook skip: " + t);
        }
    }

    private static void hookMediaContainer(final XposedInterface xposed,
                                           final ClassLoader pluginCl, final LogSink sink) {
        for (final String cls : MEDIA_CLASSES) {
            try {
                Class<?> c = Class.forName(cls, false, pluginCl);
                for (final java.lang.reflect.Constructor<?> ctor : c.getDeclaredConstructors()) {
                    try {
                        xposed.hook(ctor).intercept(new XposedInterface.Hooker() {
                            @Override
                            public Object intercept(XposedInterface.Chain chain) throws Throwable {
                                Object r = chain.proceed();
                                try {
                                    Object self = chain.getThisObject();
                                    if (self instanceof View) {
                                        final View v = (View) self;
                                        // ⚠ post 一帧仍太早：媒体卡的子 View 还没 add 进来。
                                        //   改在 layout 完成后探（此时子树已成型）。
                                        v.addOnLayoutChangeListener(
                                                new View.OnLayoutChangeListener() {
                                                    @Override
                                                    public void onLayoutChange(View view, int l, int t,
                                                                               int r, int b,
                                                                               int ol, int ot,
                                                                               int or, int ob) {
                                                        probeMediaCard(v, pluginCl, sink);
                                                        // 媒体卡的玻璃由 VivoQsMixMusicContainer 自己
                                                        // 作为 VivoEffectView 渲染，没有 bgView，
                                                        // setCustomFilletProvider 也是空方法。
                                                        //
                                                        // ⚠ 2026-12-13：这里的 applyMaterialCornerTo()
                                                        // 调用的是容器上**空实现**的方法，永远无效。
                                                        // 真正生效的路径在 CcMediaRadiusHelper。
                                                        if (MEDIA_APPLY_VIA_CONTAINER) {
                                                            applyMaterialCornerTo(v, pluginCl, sink);
                                                        }
                                                    }
                                                });
                                    }
                                } catch (Throwable t) {
                                    Safety.fail("media-corner-ctor", t);
                                }
                                return r;
                            }
                        });
                    } catch (Throwable t) {
                        sink.log(Log.WARN, TAG, "media hook ctor skip: " + t);
                    }
                }
                sink.log(Log.INFO, TAG, "media corner hook installed on "
                        + cls.substring(cls.lastIndexOf('.') + 1));
            } catch (Throwable t) {
                sink.log(Log.WARN, TAG, "media hook skip " + cls + ": " + t);
            }
        }
    }

    /**
     * 媒体卡圆角（dp）。
     *
     * 支持运行时覆盖：往 /data/local/tmp/cc_radius.txt 写一个数字即可，
     * 折叠再展开控制中心就会按新值重设——这样试数值不用每次重启 SystemUI。
     * 文件不存在时用编译期常量。
     */
    private static float mediaRadiusDp() {
        try {
            java.io.File f = new java.io.File("/data/local/tmp/cc_radius.txt");
            if (f.exists()) {
                java.io.BufferedReader r = new java.io.BufferedReader(
                        new java.io.FileReader(f));
                try {
                    String s = r.readLine();
                    if (s != null) {
                        float v = Float.parseFloat(s.trim());
                        if (v > 0) return v;
                    }
                } finally {
                    r.close();
                }
            }
        } catch (Throwable ignored) {
        }
        return MEDIA_RADIUS_DP;
    }

    /**
     * 对媒体卡容器本体调用 {@code setMaterialCornerRadius}。
     *
     * 为什么是这条通路：媒体卡（VivoQsMixMusicContainer）自己 implements
     * VivoEffectView 并作为 VivoEffectView 渲染玻璃，**没有 bgView**
     * （VivoSuperQSTileCustomViewImpl.initView() 里只是 addView，不建 bgView），
     * 所以 initBgView hook 和 setCustomFilletProvider 都走不到它。
     * 而连接卡的 28dp 是通过 setMaterialCornerRadius(View, CornerRadius) 生效的，
     * 该方法是静态的、接收任意 View，因此直接对容器调用。
     */
    private static void applyMaterialCornerTo(View v, ClassLoader pluginCl, LogSink sink) {
        try {
            // ── 反射 dump：找出这个容器真正的圆角承载者 ──
            // setMaterialCornerRadius 对它无效（10dp 与 28dp 渲染完全一样），
            // 所以必须找到真正控制它的字段/方法。
            if (diagDumped.add(v)) {
                StringBuilder sb = new StringBuilder();
                sb.append("cls=").append(v.getClass().getName())
                  .append(" size=").append(v.getWidth()).append('x').append(v.getHeight())
                  .append("\n--- interfaces ---\n");
                for (Class<?> i : v.getClass().getInterfaces()) sb.append(i.getName()).append('\n');
                sb.append("--- fields (corner/radius/fillet/helper/effect) ---\n");
                for (Class<?> c = v.getClass(); c != null && c != Object.class;
                     c = c.getSuperclass()) {
                    for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                        String n = f.getName().toLowerCase();
                        if (n.contains("corner") || n.contains("radius") || n.contains("fillet")
                                || n.contains("helper") || n.contains("effect")
                                || n.contains("hwlay")) {
                            sb.append(c.getSimpleName()).append('.').append(f.getName())
                              .append(" : ").append(f.getType().getSimpleName()).append('\n');
                        }
                    }
                }
                sb.append("--- methods (corner/radius/fillet) ---\n");
                for (Class<?> c = v.getClass(); c != null && c != Object.class;
                     c = c.getSuperclass()) {
                    for (Method m : c.getDeclaredMethods()) {
                        String n = m.getName().toLowerCase();
                        if (n.contains("corner") || n.contains("radius") || n.contains("fillet")) {
                            sb.append(c.getSimpleName()).append('.').append(m.getName())
                              .append('(');
                            Class<?>[] ps = m.getParameterTypes();
                            for (int i = 0; i < ps.length; i++) {
                                if (i > 0) sb.append(',');
                                sb.append(ps[i].getSimpleName());
                            }
                            sb.append(")\n");
                        }
                    }
                }
                markText("mediadump", sb.toString());
            }
            // ── 真正的通路（2026-12-12 反射 dump 确认）──
            // VivoQsMixMusicContainer 自己暴露了：
            //   setCustomRadius(float, float)
            //   updateFilletClipPath()
            //   useTileRadius(boolean) / setUseG2Corner(boolean)
            // 之前 applyMediaCustomRadius() 里就写着 setCustomRadius 的调用，
            // 但方法开头有个 class 白名单只放行 VivoEffectSimpleView，
            // 媒体卡是 VivoQsMixMusicContainer → 每次都被 return 掉，
            // 所以圆角永远停在 vivo 原生的 31dp。
            // setMaterialCornerRadius 对它是无效的（10dp 与 28dp 渲染完全一样，已实测）。
            float dp = mediaRadiusDp();
            float rPx = dp * v.getResources()
                    .getDisplayMetrics().density;
            boolean applied = false;
            Throwable firstErr = null;
            // ① 先退出「跟随磁贴圆角」模式。
            //    useTileRadius(true) 时容器会按磁贴尺寸自己算圆角，
            //    setCustomRadius 写进去也会被忽略——这是本次没生效的头号嫌疑。
            boolean tileModeOff = false;
            try {
                Method u = v.getClass().getMethod("useTileRadius", boolean.class);
                u.setAccessible(true);
                u.invoke(v, false);
                tileModeOff = true;
            } catch (Throwable ignored) {
            }
            // ② 关掉 G2 超椭圆（2026-12-27 实测：切换圆角档位/G2 会连带换掉
            //    背景 drawable 导致透明彩色毛玻璃与图标重叠，保持 cc22 稳定材质）。
            boolean g2Off = false;
            try {
                Method u = v.getClass().getMethod("setUseG2Corner", boolean.class);
                u.setAccessible(true);
                u.invoke(v, false);
                g2Off = true;
            } catch (Throwable ignored) {
            }
            // ③ 实例方法 View.setMaterialCornerRadius(float)
            //    这是写在平台 View 上的 vivo 扩展，与之前用的静态委托器
            //    VivoMaterialBlurDelegator.setMaterialCornerRadius(View, CornerRadius)
            //    不是同一条路（后者对媒体卡实测无效）。
            String how = null;
            try {
                Method m = v.getClass().getMethod("setMaterialCornerRadius", float.class);
                m.setAccessible(true);
                m.invoke(v, rPx);
                applied = true;
                how = "inst-1f";
            } catch (Throwable t) {
                firstErr = t;
            }
            // ④ 四角版本
            if (!applied) {
                try {
                    Method m = v.getClass().getMethod("setMaterialCornerRadius",
                            float.class, float.class, float.class, float.class);
                    m.setAccessible(true);
                    m.invoke(v, rPx, rPx, rPx, rPx);
                    applied = true;
                    how = "inst-4f";
                } catch (Throwable t) {
                    firstErr = t;
                }
            }
            // ⑤ 容器自己的 setCustomRadius（已实测 100dp 与 28dp 渲染一致 = 空操作，留作兜底）
            if (!applied) {
                try {
                    Method m = v.getClass().getMethod("setCustomRadius",
                            float.class, float.class);
                    m.setAccessible(true);
                    m.invoke(v, rPx, rPx);
                    applied = true;
                    how = "setCustomRadius";
                } catch (Throwable t) {
                    firstErr = t;
                }
            }
            if (applied) {
                // 触发 fillet 几何重算，否则只改字段不重绘
                try {
                    Method u = v.getClass().getMethod("updateFilletClipPath");
                    u.setAccessible(true);
                    u.invoke(v);
                } catch (Throwable ignored) {
                }
                v.invalidate();
                markText("mediaradius", "applied via " + how
                        + " cls=" + v.getClass().getSimpleName()
                        + " dp=" + dp + " px=" + rPx
                        + " tileModeOff=" + tileModeOff + " g2Off=" + g2Off
                        + " size=" + v.getWidth() + "x" + v.getHeight());
                return;
            }
            markText("mediaradius", "setCustomRadius failed: " + firstErr);
            Object corner = newCornerViaUnsafe(pluginCl, rPx);
            if (corner == null) {
                return;
            }
            Method set = findSetMaterialCornerRadius(pluginCl);
            if (set == null) {
                return;
            }
            set.invoke(null, v, corner);
            markText("mediaradius", "fallback material cls=" + v.getClass().getSimpleName()
                    + " px=" + rPx);
        } catch (Throwable t) {
            markText("mediaradius", "fail: " + t);
        }
    }

    private static final java.util.Set<View> diagDumped =
            java.util.Collections.newSetFromMap(
                    new java.util.WeakHashMap<View, Boolean>());

    /** 探明媒体卡的圆角承载方式；并对本体尝试 outline 裁剪。 */
    private static void probeMediaCard(final View v, final ClassLoader pluginCl2,
                                       LogSink sink) {
        // 折叠态(2x2) 与展开态(2x4) 尺寸不同，允许抓多次，但设上限避免刷屏
        if (mediaProbed >= MEDIA_PROBE_LIMIT) return;
        mediaProbed++;
        try {
            StringBuilder sb = new StringBuilder();
            sb.append("media card = ").append(v.getClass().getSimpleName());
            sb.append(" size=").append(v.getWidth()).append('x').append(v.getHeight());
            sb.append(" clipToOutline=").append(v.getClipToOutline());
            android.graphics.drawable.Drawable bg = v.getBackground();
            sb.append(" bg=").append(bg == null ? "null" : bg.getClass().getName());
            if (bg instanceof android.graphics.drawable.GradientDrawable) {
                // 只能读到存在的角；用 shape 反推不现实，这里记录类型即可
                sb.append("(GradientDrawable)");
            }
            android.view.ViewOutlineProvider op = v.getOutlineProvider();
            sb.append(" outlineProvider=")
              .append(op == null ? "null" : op.getClass().getSimpleName());
            sink.log(Log.INFO, TAG, sb.toString());
            // 打印实际颜色：若 alpha 很低且背后是模糊壁纸，说明「玻璃」只是半透明纯色
            announceBgColor(v, "media root", sink);
            // 递归 dump 子树，找出真正承载玻璃的 View
            sink.log(Log.INFO, TAG, mediaTree(v, 0, new StringBuilder()).toString());
            // 祖先链：每层的类/背景/裁剪/阴影，找圆角到底由谁承载
            StringBuilder anc = new StringBuilder("media ancestors:");
            android.view.ViewParent p = v.getParent();
            anc.append(" parent=").append(p == null ? "null" : p.getClass().getName());
            anc.append(" attached=").append(v.isAttachedToWindow());
            int guard = 0;
            while (p instanceof View && guard++ < 10) {
                View pv = (View) p;
                anc.append('\n').append("  ").append(pv.getClass().getName())
                   .append(' ').append(pv.getWidth()).append('x').append(pv.getHeight());
                android.graphics.drawable.Drawable pbg = pv.getBackground();
                anc.append(" bg=").append(pbg == null ? "null"
                        : pbg.getClass().getSimpleName());
                if (pv.getClipToOutline()) anc.append(" clip");
                anc.append(" elev=").append(pv.getElevation());
                p = pv.getParent();
            }
            sink.log(Log.INFO, TAG, anc.toString());
            // 圆角真正承载者是子树里带 clipToOutline 的那层（outline=com.originui.core.utils.c）。
            // 不依赖类名，直接找「clip + 圆角 outline」的 View 并替换 provider。
            if (MEDIA_OUTLINE_CLIP) {
                applyCornerToClippedDescendant(v, sink);
            }
            if (MEDIA_MATERIAL_CORNER) {
                // 用材质 API 直接对媒体卡设圆角（唯一还没试过的外部接口）
                try {
                    float rPx = 8f * v.getResources().getDisplayMetrics().density;
                    Object corner = newCornerViaUnsafe(pluginCl2, rPx);
                    Method set = findSetMaterialCornerRadius(pluginCl2);
                    if (corner != null && set != null) {
                        set.invoke(null, v, corner);
                        sink.log(Log.INFO, TAG, "media material corner -> " + rPx + "px on "
                                + v.getClass().getSimpleName());
                    } else {
                        sink.log(Log.WARN, TAG, "media material corner: api missing");
                    }
                } catch (Throwable t) {
                    sink.log(Log.WARN, TAG, "media material corner fail: " + t);
                }
            }
            if (MEDIA_PAINT_TEST) {
                // 层级判定：root 红、子层绿，看谁盖住玻璃
                v.setBackgroundColor(0x66FF0000);
                if (v instanceof android.view.ViewGroup) {
                    android.view.ViewGroup g = (android.view.ViewGroup) v;
                    for (int i = 0; i < g.getChildCount(); i++) {
                        View ch = g.getChildAt(i);
                        if (ch != null) ch.setBackgroundColor(0x6600FF00);
                    }
                }
                sink.log(Log.INFO, TAG, "media paint test: red root + green kids");
            }
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "media probe fail: " + t);
        }
    }

    /**
     * 在媒体卡子树里找圆角承载者并改半径。
     *
     * 实测结构（iQOO15 / OriginOS 7）：
     *   VivoQsMixMusicContainer 528x528  bg=ColorDrawable
     *     B 528x528
     *       RelativeLayout 528x528
     *         RelativeLayout 528x528 bg=ColorDrawable clip[outline=com.originui.core.utils.c]  ← 这个
     *           LinearLayout 528x96 / ImageButton x3
     */
    /**
     * 对媒体卡的玻璃层（VivoEffectSimpleView）直接调 setCustomRadius(F, F)。
     *
     * VivoEffectSimpleView 的 setCustomRadius 是**真实实现**（不是空方法），
     * 内部会更新 fillet 几何并触发重绘。
     */
    private static void applyMediaCustomRadius(View bgView, LogSink sink) {
        try {
            // 只处理玻璃层
            if (!"com.vivo.systemuiplugin.systemui.qs.ui.VivoEffectSimpleView"
                    .equals(bgView.getClass().getName())) {
                markText("mediaradius", "skip not-glass: " + bgView.getClass().getName());
                return;
            }
            float rPx = MEDIA_RADIUS_DP * bgView.getResources()
                    .getDisplayMetrics().density;
            Method m = bgView.getClass().getMethod(
                    "setCustomRadius", float.class, float.class);
            m.setAccessible(true);
            m.invoke(bgView, rPx, rPx);
            markText("mediaradius", "ok dp=" + MEDIA_RADIUS_DP + " px=" + rPx
                    + " bounds=" + bgView.getLeft() + "," + bgView.getTop() + " "
                    + bgView.getWidth() + "x" + bgView.getHeight());
            // 触发几何更新
            try {
                Method upd = bgView.getClass()
                        .getMethod("updateFilletClipPath");
                upd.setAccessible(true);
                upd.invoke(bgView);
            } catch (Throwable ignored) {
            }
            bgView.invalidate();
            sink.log(Log.INFO, TAG, "media customRadius -> " + MEDIA_RADIUS_DP
                    + "dp (" + rPx + "px) on bgView");
        } catch (Throwable t) {
            markText("mediaradius", "fail: " + t);
            sink.log(Log.WARN, TAG, "media customRadius fail: " + t);
            Safety.fail("media-custom-radius", t);
        }
    }

    private static void applyCornerToClippedDescendant(View root, LogSink sink) {
        final float r = MEDIA_TEST_RADIUS_DP * root.getResources().getDisplayMetrics().density;
        int changed = 0;
        int logged = 0;
        java.util.ArrayDeque<View> q = new java.util.ArrayDeque<>();
        q.add(root);
        int guard = 0;
        while (!q.isEmpty() && guard++ < 60) {
            View cur = q.poll();
            if (cur != root && cur.getClipToOutline()) {
                android.view.ViewOutlineProvider op = cur.getOutlineProvider();
                String opName = op == null ? "null" : op.getClass().getName();
                if (MEDIA_PROBE_TAG.equals(opName)) {
                    final View target = cur;
                    target.setOutlineProvider(new android.view.ViewOutlineProvider() {
                        @Override
                        public void getOutline(View view, android.graphics.Outline outline) {
                            outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), r);
                        }
                    });
                    target.invalidateOutline();
                    target.invalidate();
                    changed++;
                } else if (logged < 6) {
                    logged++;
                    sink.log(Log.INFO, TAG, "media clip view: outline=" + opName
                            + " " + cur.getWidth() + "x" + cur.getHeight());
                }
            }
            if (cur instanceof android.view.ViewGroup) {
                android.view.ViewGroup g = (android.view.ViewGroup) cur;
                for (int i = 0; i < g.getChildCount(); i++) {
                    View ch = g.getChildAt(i);
                    if (ch != null) q.add(ch);
                }
            }
        }
        if (changed > 0) {
            sink.log(Log.INFO, TAG, "media corner applied on " + changed
                    + " clipped view(s), r=" + r + "px");
        }
    }

    /** 读出 ColorDrawable 的真实 ARGB 并打日志（隐藏字段 mColorState/mColor）。 */
    private static void announceBgColor(View v, String who, LogSink sink) {
        try {
            android.graphics.drawable.Drawable bg = v.getBackground();
            if (!(bg instanceof android.graphics.drawable.ColorDrawable)) return;
            int argb = ((android.graphics.drawable.ColorDrawable) bg).getColor();
            sink.log(Log.INFO, TAG, String.format(
                    "%s bg=#%08X a=%d r=%d g=%d b=%d", who, argb,
                    (argb >>> 24) & 0xFF, (argb >> 16) & 0xFF,
                    (argb >> 8) & 0xFF, argb & 0xFF));
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, who + " bg color read fail: " + t);
        }
    }

    /** 取 ColorDrawable 的 ARGB 文本（失败返回空串）。 */
    private static String colorOf(android.graphics.drawable.Drawable bg) {
        try {
            if (!(bg instanceof android.graphics.drawable.ColorDrawable)) return "";
            int argb = ((android.graphics.drawable.ColorDrawable) bg).getColor();
            return String.format("(#%08X a=%d)", argb, (argb >>> 24) & 0xFF);
        } catch (Throwable t) {
            return "";
        }
    }

    /** 递归描述媒体卡子树：真实类名/尺寸/背景/裁剪/outline。 */
    private static StringBuilder mediaTree(View v, int depth, StringBuilder sb) {
        if (depth > 5 || v == null) return sb;
        for (int i = 0; i < depth; i++) sb.append(' ');
        sb.append("[").append(v.getClass().getName()).append("]");
        sb.append(' ').append(v.getWidth()).append('x').append(v.getHeight());
        android.graphics.drawable.Drawable bg = v.getBackground();
        if (bg != null) { sb.append(" bg=").append(bg.getClass().getSimpleName()); sb.append(colorOf(bg)); }
        if (v.getClipToOutline()) {            sb.append(" clip");
            android.view.ViewOutlineProvider op = v.getOutlineProvider();
            sb.append("[outline=").append(op == null ? "null"
                    : op.getClass().getName()).append(']');
        }
        sb.append('\n');
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < Math.min(g.getChildCount(), 10); i++) {
                mediaTree(g.getChildAt(i), depth + 1, sb);
            }
        }
        return sb;
    }

    private static boolean dumpTreeUsed;

    private static final java.util.concurrent.atomic.AtomicInteger MEDIA_DIAG =
            new java.util.concurrent.atomic.AtomicInteger();

    private static void dumpTree(View v, int depth, StringBuilder sb, LogSink sink) {
        try {
            if (depth > 6) return;
            sb.append(depth).append(':').append(simple(v));
            android.graphics.drawable.Drawable bg = v.getBackground();
            sb.append('/').append(bg == null ? "null" : bg.getClass().getSimpleName());
            if (v instanceof android.view.ViewGroup) {
                android.view.ViewGroup g = (android.view.ViewGroup) v;
                for (int i = 0; i < Math.min(g.getChildCount(), 12); i++) {
                    View ch = g.getChildAt(i);
                    if (ch != null) {
                        sb.append(' ');
                        dumpTree(ch, depth + 1, sb, sink);
                    }
                }
            }
            if (depth == 0 && MEDIA_DIAG.getAndIncrement() < 3) {
                sink.log(Log.INFO, TAG, "media tree: " + sb);
            }
        } catch (Throwable ignored) {
        }
    }

    private static void handleGlass(View v, LogSink sink, ClassLoader pluginCl) {
        try {
            String hit = matchTarget(v);
            // 诊断：把前若干次玻璃层的父链全打出来，用于确认媒体卡的真实容器
            final int di = DIAG_COUNT.getAndIncrement();
            if (di < 14) {
                sink.log(Log.INFO, TAG, "glass chain: " + chainOf(v) + " | hit=" + hit);
            }
            // 落盘版诊断：logcat 抓不到本模块日志，只能写文件
            if (di < 40) {
                markText("chain" + di, "hit=" + hit
                        + "\nouter=" + isOuterMostGlass(v)
                        + "\n" + chainOf(v)
                        + "\nbounds=" + v.getLeft() + "," + v.getTop() + " "
                        + v.getWidth() + "x" + v.getHeight());
            }
            if (hit == null) return;
            if (!isOuterMostGlass(v)) return;
            applyRadius(v, shortName(hit), sink, pluginCl);
        } catch (Throwable t) {
            Safety.fail("big-corner-handle", t);
        }
    }

    private static final java.util.concurrent.atomic.AtomicInteger DIAG_COUNT =
            new java.util.concurrent.atomic.AtomicInteger();

    /** 玻璃层向上 8 层的类名简写，用于诊断。 */
    private static String chainOf(View v) {
        StringBuilder sb = new StringBuilder("self=").append(simple(v));
        ViewParent p = v.getParent();
        int n = 0;
        while (p != null && n++ < 8) {
            if (p instanceof View) {
                sb.append(" <- ").append(simple((View) p));
            }
            p = p.getParent();
        }
        return sb.toString();
    }

    private static String simple(View v) {
        String n = v.getClass().getSimpleName();
        return n.isEmpty() ? v.getClass().getName() : n;
    }

    private static String shortName(String cls) {
        if (cls.startsWith("VivoSuperQSConnectGroup")) return "connect";
        if (cls.startsWith("Vivo4x2MixWidget")) return "media";
        return "target";
    }

    /** 向上遍历父链，判断这块玻璃属于哪个目标卡。 */
    private static String matchTarget(View v) {
        ViewParent p = v.getParent();
        int guard = 0;
        while (p != null && guard++ < 14) {
            if (p instanceof View) {
                String n = p.getClass().getName();
                for (String t : TARGET_PARENTS) {
                    if (n.contains(t)) return t;
                }
                // 媒体卡的玻璃来自 VivoBaseQSTileViewImpl.initBgView() 生成的 bgView，
                // 父级是 VivoSuperQSTileCustomViewImpl（与亮度/音量滑条同属 custom tile）。
                // 区分：同级子树里出现 VivoQsMixMusicContainer 的才是媒体卡。
                if (n.contains("VivoSuperQSTileCustomViewImpl")
                        && containsDescendantOf((View) p, "VivoQsMixMusicContainer", 3)) {
                    return "VivoQsMixMusicContainer";
                }
            }
            p = p.getParent();
        }
        return null;
    }

    /** 这块玻璃是否属于媒体卡（父链上有 custom tile 且其子树含 VivoQsMixMusicContainer）。 */
    private static boolean isMediaTileGlass(View glass) {
        if (glass == null) return false;
        ViewParent p = glass.getParent();
        int guard = 0;
        while (p instanceof View && guard++ < 6) {
            View pv = (View) p;
            if (pv.getClass().getName().contains("VivoSuperQSTileCustomViewImpl")) {
                return containsDescendantOf(pv, "VivoQsMixMusicContainer", 4);
            }
            p = pv.getParent();
        }
        return false;
    }

    /** 判断 root 的子树里（限定深度）是否有某类名的 View。 */
    private static boolean containsDescendantOf(View root, String cls, int maxDepth) {
        if (maxDepth < 0) return false;
        if (!(root instanceof android.view.ViewGroup)) return false;
        android.view.ViewGroup g = (android.view.ViewGroup) root;
        for (int i = 0; i < g.getChildCount(); i++) {
            View ch = g.getChildAt(i);
            if (ch == null) continue;
            if (ch.getClass().getName().contains(cls)) return true;
            if (containsDescendantOf(ch, cls, maxDepth - 1)) return true;
        }
        return false;
    }

    /**
     * 是否是目标卡里最外层的玻璃。
     *
     * 结构实证（连接卡）：
     *   VivoSuperQSConnectGroupTileViewImpl
     *     └ FrameLayout
     *         └ VivoEffectSimpleView            ← 外层玻璃（要改）
     *         └ VivoSuperQSGroupItemTileViewImpl
     *              └ FrameLayout
     *                  └ VivoEffectSimpleView    ← 子磁贴玻璃（不能改，否则 4 个内圆角也变）
     *
     * 判据：玻璃层的父链上若出现 GroupItem，说明它是某个子磁贴自己的玻璃，跳过。
     * （不能靠「父链上是否还有 EffectSimpleView」，内外层彼此并不是父子包含关系。）
     */
    private static boolean isOuterMostGlass(View v) {
        ViewParent p = v.getParent();
        int guard = 0;
        while (p != null && guard++ < 14) {
            if (p instanceof View) {
                String n = p.getClass().getName();
                if (n.contains("GroupItem")) return false;   // 子磁贴内部玻璃
                for (String t : TARGET_PARENTS) {
                    if (n.contains(t)) return true;
                }
                // 媒体卡：见 matchTarget 的说明
                if (n.contains("VivoSuperQSTileCustomViewImpl")
                        && containsDescendantOf((View) p, "VivoQsMixMusicContainer", 3)) {
                    return true;
                }
            }
            p = p.getParent();
        }
        return false;
    }

    // ---------------------------------------------------------------- 圆角

    /**
     * 对一块玻璃层（VivoEffectSimpleView）应用目标半径 28dp。
     *
     * 供 CcMediaGlassFinder 调用：媒体卡的卡面玻璃与连接卡是同一个类，
     * 所以走完全相同的 setMaterialCornerRadius 通路即可。
     *
     * @return true 表示调用成功（不代表像素已验证）
     */
    static boolean applyRadiusToGlass(View glass, LogSink sink) {
        if (glass == null) return false;
        try {
            ClassLoader cl = glass.getClass().getClassLoader();
            applyRadius(glass, "media-glass", sink, cl);
            return true;
        } catch (Throwable t) {
            Safety.fail("media-glass-radius", t);
            return false;
        }
    }

    private static final java.util.Map<View, Integer> LAST_W =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<View, Integer>());

    private static void applyRadius(View view, String kind, LogSink sink,
                                    ClassLoader pluginCl) {        try {
            int sig = view.getWidth() * 31 + view.getHeight();
            Integer last = LAST_W.get(view);
            if (last != null && last == sig) return;
            LAST_W.put(view, sig);

            float rPx = TARGET_RADIUS_DP * view.getResources().getDisplayMetrics().density;
            Object corner = newCornerViaUnsafe(pluginCl, rPx);
            if (corner == null) {
                sink.log(Log.WARN, TAG, kind + ": CornerRadius alloc failed");
                return;
            }
            Method set = findSetMaterialCornerRadius(pluginCl);
            if (set == null) {
                sink.log(Log.WARN, TAG, kind + ": setMaterialCornerRadius not found");
                return;
            }
            set.invoke(null, view, corner);
            mark(kind + "-set");
            sink.log(Log.INFO, TAG, kind + ": material corner -> " + TARGET_RADIUS_DP + "dp");
        } catch (Throwable t) {
            Safety.fail("big-corner-apply", t);
        }
    }

    /**
     * 用 Unsafe.allocateInstance 绕过构造器创建 CornerRadius 并填 4 个角。
     * 运行期该类的 getDeclaredConstructors() 为空，常规 new 不可用。
     */
    private static Object newCornerViaUnsafe(ClassLoader pluginCl, float r) {
        Class<?> cls = findClass(CLS_CORNER, pluginCl);
        if (cls == null) return null;
        try {
            Class<?> unsafeCls = Class.forName("sun.misc.Unsafe");
            Field uf = unsafeCls.getDeclaredField("theUnsafe");
            uf.setAccessible(true);
            Object unsafe = uf.get(null);
            Method alloc = unsafeCls.getMethod("allocateInstance", Class.class);
            Object inst = alloc.invoke(unsafe, cls);
            String[] names = {"mTopLeft", "mTopRight", "mBottomLeft", "mBottomRight"};
            int n = 0;
            for (String name : names) {
                try {
                    Field f = cls.getDeclaredField(name);
                    f.setAccessible(true);
                    f.setFloat(inst, r);
                    n++;
                } catch (Throwable ignored) {
                }
            }
            return n > 0 ? inst : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static Class<?> findClass(String name, ClassLoader pluginCl) {
        ClassLoader[] tries = {pluginCl, CcBigCardCorner.class.getClassLoader(),
                ClassLoader.getSystemClassLoader()};
        for (ClassLoader cl : tries) {
            if (cl == null) continue;
            try {
                return Class.forName(name, true, cl);
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static Method findSetMaterialCornerRadius(ClassLoader pluginCl) {
        Class<?> d = findClass(CLS_DELEGATOR, pluginCl);
        Class<?> cr = findClass(CLS_CORNER, pluginCl);
        if (d == null || cr == null) return null;
        try {
            return d.getDeclaredMethod("setMaterialCornerRadius", View.class, cr);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 落盘文本（调试用，覆盖写） */
    private static void markText(String name, String text) {
        try {
            java.io.File dir = new java.io.File(
                    "/data/user_de/0/com.android.systemui/originchanger/");
            if (!dir.exists()) dir.mkdirs();
            java.io.File f = new java.io.File(dir, "bigcorner." + safe(name) + ".mark");
            java.io.FileWriter w = new java.io.FileWriter(f);
            try {
                w.write(text == null ? "null" : text);
            } finally {
                w.close();
            }
        } catch (Throwable ignored) {
        }
    }

    private static void mark(String suffix) {
        try {
            java.io.File dir = new java.io.File(
                    "/data/user_de/0/com.android.systemui/originchanger/");
            if (!dir.exists()) dir.mkdirs();
            java.io.File f = new java.io.File(dir, "bigcorner." + safe(suffix) + ".mark");
            java.io.FileWriter w = new java.io.FileWriter(f);
            try {
                w.write(String.valueOf(System.currentTimeMillis()));
            } finally {
                w.close();
            }
        } catch (Throwable ignored) {
        }
    }

    private static String safe(String s) {
        if (s == null) return "x";
        StringBuilder sb = new StringBuilder();
        for (char c : s.toCharArray()) {
            sb.append(Character.isLetterOrDigit(c) || c == '-' ? c : '_');
        }
        return sb.toString();
    }
}

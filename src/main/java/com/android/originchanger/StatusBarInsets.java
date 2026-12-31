package com.android.originchanger;

import android.animation.TimeInterpolator;
import android.content.Context;
import android.content.res.Resources;
import android.graphics.Insets;
import android.graphics.Point;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.animation.DecelerateInterpolator;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * 状态栏两侧内容整体向内收（iOS 风格留白）+ 原子岛出现时横向展开归位。
 *
 * 取证（iqoo15/decoded）：状态栏内容的左右 inset 全部出自
 *   StatusBarContentInsetsProviderImpl#getStatusBarContentInsetsForRotation(...)
 * 的返回值（内部有 insetsCache LruCache，返回共享实例，绝不能原地改）。
 * 消费方：
 *   - PhoneStatusBarView.updateSafeInsets -> fetchInsets() -> setPadding（桌面状态栏）
 *   - VivoKeyguardStatusBarView.updateWindowInsets（锁屏状态栏）
 *   - ShadeHeaderController.updateConstraintsForInsets（下拉头部：时钟、电池）
 *   - 隐私 chip 用 getStatusBarContentAreaForRotation
 * 在 provider 返回值上叠加左右额外 inset，一处生效、处处一致 ——
 * 状态栏和下拉头部平移量相同，下拉过程中时间/电池不会错位。
 *
 * ⚠ 2026-11-04 修正「岛出现不往外扩」：
 *   旧版 islandActive 置位后只调 provider.notifyInsetsChanged()。smali 取证
 *   该方法的 listeners 只有 PrivacyDot / SystemEventChip / ViewModel /
 *   StatusBarWindowController / VivoPrivacyIcon，**没有 PhoneStatusBarView**；
 *   updateSafeInsets() 不在回调链里，所以状态栏 padding 根本没重算 ——
 *   表现为「不归位」；偶尔被旋转/配置变更顺带重算又是一次 8dp 跳变（闪现）。
 *
 *   现改为：岛状态切换时启动 200ms（smali: StatusIslandPolicy 里
 *   hide/show 的 ValueAnimator 都是 const-wide/16 0xc8）的 ValueAnimator，
 *   用 policy 自带的 mBatteryInterpolator 作插值，逐帧把额外 inset 从
 *   8dp 线性减到 0（反向则加回 8dp），每帧主动调
 *   PhoneStatusBarView.updateSafeInsets() + notifyInsetsChanged() +
 *   ShadeHeaderController.updateConstraintsForInsets()。
 *   左右内容因此是**对称横移**展开/收回，不是一次性跳变；下拉头部同帧
 *   跟着动，不会错位。布局仍走系统 inset 管线，不引入自定义 View 动画。
 *
 * 灵岛适配：打孔/挖槽的横向 boundingRect 超过屏宽 ISLAND_RATIO 时视为
 * 「岛」形态，直接恢复系统原始位置（不再额外内收）。
 */
public final class StatusBarInsets {

    private static final String TAG = "OC-Insets";
    private static final String CLS_PROVIDER =
            "com.android.systemui.statusbar.layout.StatusBarContentInsetsProviderImpl";
    private static final String CLS_SB_VIEW =
            "com.android.systemui.statusbar.phone.PhoneStatusBarView";
    private static final String CLS_SHADE_HEADER =
            "com.android.systemui.shade.ShadeHeaderController";
    /** 锁屏状态栏：独立类，布局为 vivo_keyguard_status_bar.xml */
    private static final String CLS_KEYGUARD_SB =
            "com.vivo.systemui.statusbar.phone.VivoKeyguardStatusBarView";
    /** 控制中心顶部那条状态栏（vivo_qs_status_container.xml），与桌面/锁屏是不同 View */
    private static final String CLS_QS_STATUS =
            "com.vivo.systemui.vivoqscenter.VivoQsStatusContainer";
    private static final String CLS_ISLAND_POLICY =
            "com.vivo.systemui.statusbar.island.StatusIslandPolicy";

    /** 两侧额外内收量（dp）。16dp 实机观感太空（iQOO15 圆角比 iPhone 小），收到 8。 */
    static final int EXTRA_DP = 8;

    /** 打孔区域宽度超过屏宽该比例即视为「岛」 */
    private static final float ISLAND_RATIO = 0.25f;

    /**
     * ⚠ 2026-11-10 v13m 止血开关：禁用岛让位干预。
     *
     * v13 引入岛干预（事件 hook + ISLAND_CALIB 轮询 + resetStrayTranslations）
     * 后，实机 parent-chain 诊断显示 ModernStatusBarMobileView 的 translationX
     * 持续负增（-7729 → -7981，每 0.8s -84px），右簇被无限左推、信号消失。
     * 时间线证据：v12b（无岛干预）信号正常 → v13（加干预）信号消失。
     * 根因：我们的 pushInsetsThroughSystem 每次打断 vivo 的岛动画状态机，
     * vivo 反复重试让位 → 无限左移拉锯。
     *
     * 设为 true 时：不做任何让位动画/轮询干预，完全交由 vivo 自己管理岛布局
     *（回到 v12b 行为）；v13j 的风暴止血（CAPTURING 防重入 / 50ms 节流 /
     *         日志限频）保留，因为那是 wx 级别的硬伤，与岛无关。
     * 信号离屏自愈（REASSERT offscreen → 清父链 tx）仍保留 —— 它是「兜底
     * 拉回」，只在 vivo 自己搞出离屏时才出手，不主动干预。
     */
    static final boolean ISLAND_INTERVENTION_DISABLED = true;

    /** 与系统岛动画同步：StatusIslandPolicy 里 hide/show ValueAnimator 时长 = 0xc8 = 200ms */
    private static final long ISLAND_ANIM_MS = 200L;

    /**
     * 0 = 无岛（额外内收 EXTRA_DP）；1 = 岛完全激活（额外 inset = 0，内容归位）。
     * 只由主线程 sMainH 驱动的 tween（sTween）写，applyInsetsFrame 读。
     */
    private static volatile float sIslandProgress = 0f;

    /** 岛目标态（日志/诊断用） */
    static volatile boolean islandActive = false;

    private static volatile TimeInterpolator sIslandInterpolator;
    /** 主线程 handler，驱动岛横移 tween（替代 ValueAnimator） */
    private static final Handler sMainH = new Handler(Looper.getMainLooper());
    /** 当前进行中的 tween runnable（用于在新切换来时取消旧的） */
    private static volatile Runnable sTween;

    /** provider 实例（post-hook 里持续刷新，必然有） */
    private static volatile WeakReference<Object> sProviderRef;

    /** 状态栏本体 + 它的 updateSafeInsets()，逐帧重算 padding 用 */
    private static volatile WeakReference<Object> sSbViewRef;
    private static volatile Method sUpdateSafeInsets;
    /** 状态栏 View 的确切类（用于实例判断，覆盖 vivo 子类） */
    private static Class<?> sSbViewClass;
    /** 锁屏状态栏类（VivoKeyguardStatusBarView，独立于 PhoneStatusBarView） */
    private static Class<?> sKgViewClass;
    /** 控制中心顶部状态栏容器（VivoQsStatusContainer），用 padding 内收 */
    private static Class<?> sQsViewClass;
    /** vivo_qs_status_icons 的 id（按 id 认，类名在真机上不可靠） */
    private static volatile int sQsStatusId = 0;
    private static volatile boolean sQsIdResolved = false;

    /** 下拉头部 + updateConstraintsForInsets(MotionLayout, WindowInsets) 的最近一次实参 */
    private static volatile WeakReference<Object> sShadeHeaderRef;
    private static volatile WeakReference<Object> sShadeMotionLayoutRef;
    private static volatile WeakReference<Object> sShadeWindowInsetsRef;
    private static volatile Method sUpdateConstraints;

    /** 节流：额外 inset 只有整数 px 变化才触发一次重排（8dp ~ 20px，最多 20 帧） */
    private static volatile int sLastAppliedExtra = -1;

    /**
     * ⚠ 2026-11-10 岛状态校准（v13 重构：不再依赖事件驱动）：
     * 旧实现 islandActive 只由 animateHideStatusBar / animateShowStatusBar
     * 事件驱动，且 ISLAND_CALIB 只在「首个事件到来时」才启动 —— 事件
     * 一旦从不触发（vivo 版本差异 / hook 未生效 / 时序错过），让位动画
     * 一次都不会跑，校准也永不启动，形成死锁。用户实证：让位从未生效。
     *
     * 现在：**hook StatusIslandPolicy 构造器**，policy 实例一诞生就登记并
     * 启动常驻校准轮询；ISLAND_CALIB 无条件每 500ms 续期，读 public 字段
     * mStatusBarHideForIsland（smali 取证：全 ROM 仅 3 个写入点，构造器
     * =false / animateHideStatusBar=true / animateShowStatusBar=false，
     * 字段值就是岛真值）与 islandActive 比对：
     *   · 真值 != islandActive → 事件漏了，立即补 startIslandTransition
     *   · 真值一致但 progress 没到位（动画被打断）→ 补拉到位
     * 事件 hook 保留作快路径（200ms 即时响应），轮询作兜底。
     */
    private static final long ISLAND_CALIB_MS = 500L;
    private static volatile WeakReference<Object> sIslandPolicyRef;
    private static java.lang.reflect.Field F_HIDE_FOR_ISLAND;
    private static volatile SignalStyler.LogSink sSink;
    private static final Runnable ISLAND_CALIB = new Runnable() {
        @Override
        public void run() {
            boolean hasPolicy = false;
            try {
                Object policy = sIslandPolicyRef == null ? null : sIslandPolicyRef.get();
                if (policy != null) {
                    hasPolicy = true;
                    // ⚠ 2026-11-10 v13h：F_HIDE_FOR_ISLAND 兜底初始化。
                    // 之前只在构造器钩子里初始化字段，而本 ROM 构造器签名
                    // 不匹配（NoSuchMethodException）→ 字段永远 null →
                    // 轮询里 `F_HIDE_FOR_ISLAND != null` 恒 false，整个校准
                    //（含 v13g 的 resetStrayTranslations 复位）从未执行，
                    // 信号宿主 tx 残留永远清不掉。policy 构造完成后字段
                    // 必然存在，这里现场解析一次兜底。
                    if (F_HIDE_FOR_ISLAND == null) {
                        try {
                            F_HIDE_FOR_ISLAND = policy.getClass().getDeclaredField(
                                    "mStatusBarHideForIsland");
                            F_HIDE_FOR_ISLAND.setAccessible(true);
                            Log.i(TAG, "island F_HIDE_FOR_ISLAND init via calib");
                        } catch (Throwable ignored) {}
                    }
                    if (F_HIDE_FOR_ISLAND == null) return;   // 拿不到真值字段就不校准
                    // ⚠ v13c：轮询阶段才读 interpolator —— policy 构造已完成，
                    // mBatteryInterpolator 必有值（vivo 原版 PathInterpolator 曲线）。
                    if (sIslandInterpolator == null) {
                        try {
                            sIslandInterpolator = islandInterpolator(policy);
                        } catch (Throwable ignored) {}
                    }
                    boolean hide = F_HIDE_FOR_ISLAND.getBoolean(policy);
                    if (hide != islandActive) {
                        // 状态真值与当前态不一致：事件漏了，必须立即纠正方向
                        //（即使动画在跑也要切 —— 方向错了继续跑只会更错）
                        Log.w(TAG, "island calib: state missed, fix "
                                + islandActive + " -> " + hide);
                        startIslandTransition(hide, sSink);
                    } else if (sTween == null && islandActive && sIslandProgress < 0.999f) {
                        // 目标一致但动画已结束仍未到位（被打断残留）→ 续拉到 1
                        // ⚠ 2026-11-10 v13b：必须 sTween==null 才补拉 ——
                        // 动画进行中轮询不得打断，否则 200ms 动画被反复重启、
                        // 让位断续甚至永远到不了位。
                        startIslandTransition(true, sSink);
                    } else if (sTween == null && !islandActive && sIslandProgress > 0.001f) {
                        // 同理：回拉 0
                        startIslandTransition(false, sSink);
                    } else if (sTween == null && !islandActive) {
                        // ⚠ 2026-11-10 v13g：岛已消失且动画已结束 ——
                        // 复位 vivo 让位动画残留的 translationX。
                        // 实机 trace 取证：岛消失后右簇卡在 x=-820、
                        // wifi 槽 tx=-574 永久残留（vivo 的复位动画未执行
                        // 或被我们的 pushInsets 打断），信号和 wifi 整个
                        // 移出屏幕消失。这里只复位我们确认识别的簇，
                        // 且严格限定 islandActive=false（岛激活期间不碰，
                        // 那是 vivo 正在用 tx 让位的时刻）。
                        resetStrayTranslations(policy);
                    }
                }
            } catch (Throwable ignored) {
            }
            // ⚠ 常驻续期：不依赖任何事件。policy 还没捕获到时低频空转
            //（2s），捕获后切回 500ms 高频校准。
            sMainH.postDelayed(this, hasPolicy ? ISLAND_CALIB_MS : (ISLAND_CALIB_MS * 4));
        }
    };

    private StatusBarInsets() {}

    static void install(XposedInterface xposed, ClassLoader cl,
                        final SignalStyler.LogSink sink) {
        // ⚠⚠ 2026-11-10 v19：恢复内收（8dp 左右内收）。
        //
        // v17 曾把本类全部禁用做二分，当时结论误判为「insets 干预破坏布局」。
        // v18.1 真正定位：布局元凶是 IconSpacing（BH-Gap）的间距累加，
        // 与 insets 无关。禁用 IconSpacing 后布局恢复。
        //
        // v19 恢复：
        //   · insets provider hook（widen/shrink，8dp 内收的核心）
        //   · 状态栏生命周期 refresher（updateSafeInsets 管线）
        //   · 下拉头部 refresher（同一 inset 源）
        // 保持禁用：
        //   · 岛干预（installIslandWatcher 直接 return）
        //   · 岛校准轮询（ISLAND_CALIB 不启动）
        //   · 离屏自愈（ISLAND_SELFHEAL_ENABLED=false 在 SignalStyler）
        Class<?> cls;
        try {
            cls = Class.forName(CLS_PROVIDER, false, cl);
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "provider not found: " + t);
            return;
        }

        for (final Method m : cls.getDeclaredMethods()) {
            final boolean isInsetsMethod =
                    "getStatusBarContentInsetsForRotation".equals(m.getName());
            final boolean isAreaMethod =
                    "getStatusBarContentAreaForRotation".equals(m.getName());
            if (!isInsetsMethod && !isAreaMethod) continue;

            final boolean hasCutoutParam = m.getParameterTypes().length >= 3;

            try {
                xposed.hook(m).intercept(new XposedInterface.Hooker() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        Object result = chain.proceed();
                        try {
                            sProviderRef = new WeakReference<>(chain.getThisObject());
                            if (isInsetsMethod && result instanceof Insets) {
                                return widen((Insets) result, chain, hasCutoutParam, sink);
                            }
                            if (isAreaMethod && result instanceof Rect) {
                                return shrink((Rect) result, chain, sink);
                            }
                        } catch (Throwable t) {
                            slowLog(sink, "adjust failed: " + t);
                        }
                        return result;
                    }
                });
                sink.log(Log.INFO, TAG, "hooked " + m.getName()
                        + "/" + m.getParameterTypes().length);
            } catch (Throwable t) {
                sink.log(Log.WARN, TAG, "hook skip " + m.getName() + ": " + t);
            }
        }

        installStatusBarRefresher(xposed, cl, sink);
        installShadeRefresher(xposed, cl, sink);
        // v19：岛干预彻底禁用（installIslandWatcher 内部直接 return）
        installIslandWatcher(xposed, cl, sink);
    }

    /** 当前内收量缓存（px），供 setTranslationX 拦截器无锁读取 */
    private static volatile int sPxCache = -1;

    /** 左右簇的扁平快照 [l1,r1,l2,r2,...]，供高频拦截器无锁遍历 */
    private static volatile View[] sPairSnapshot = new View[0];

    private static void refreshSnapshot() {
        synchronized (sClusters) {
            java.util.List<View> arr = new java.util.ArrayList<>();
            for (View[] p : sClusters.values()) {
                if (p != null && p.length >= 2 && p[0] != null && p[1] != null) {
                    arr.add(p[0]);
                    arr.add(p[1]);
                }
            }
            sPairSnapshot = arr.toArray(new View[0]);
        }
    }

    /**
     * 该 View 若是我们登记的簇，返回它应保持的 translationX；否则 NaN。
     * 无锁遍历快照（每帧会被调用很多次）。
     */
    private static float clusterWant(View v) {
        final View[] arr = sPairSnapshot;
        final int px = sPxCache;
        if (px <= 0) return Float.NaN;
        for (int i = 0; i + 1 < arr.length; i += 2) {
            if (arr[i] == v) return px;
            if (arr[i + 1] == v) return -px;
        }
        return Float.NaN;
    }

    /**
     * 硬防线：拦截 View.setTranslationX，任何想改写左右内容簇的调用（shade 展开/
     * 收回动画、vivo 的布局重置、我们自己的写入）一律被改写成内收目标值。
     *
     * 为什么需要它：onLayout 只在布局时触发、preDraw 只在绘制前触发，而 vivo 的
     * shade 动画走属性动画，可能在两者之间（尤其是动画最后一帧、状态栏还没开始
     * 绘制时）把簇的 translationX 归零 → 那一帧露出未内收的位置，实机就是
     * 「电池栏往左跳 8dp」。从属性的写入源头拦掉，时序上就没有空档。
     *
     * 岛激活期间整体放行（StatusIslandPolicy 要用这两个簇做 ±200px 让位）。
     */
    private static void installTranslationGuard(XposedInterface xposed, ClassLoader cl,
                                                final SignalStyler.LogSink sink) {
        try {
            Method m = findMethod(View.class, "setTranslationX", float.class);
            if (m == null) {
                sink.log(Log.WARN, TAG, "setTranslationX not found");
                return;
            }
            hookOnce(xposed, m, new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    try {
                        if (!islandActive) {
                            Object self = chain.getThisObject();
                            if (self instanceof View) {
                                float want = clusterWant((View) self);
                                if (!Float.isNaN(want)) {
                                    Object cur = chain.getArg(0);
                                    if (!(cur instanceof Float) || (Float) cur != want) {
                                        // Chain 没有 setArg，改参数只能走 proceed(args)
                                        return chain.proceed(
                                                new Object[]{Float.valueOf(want)});
                                    }
                                }
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                    return chain.proceed();
                }
            }, "View.setTranslationX", sink);
            sink.log(Log.INFO, TAG, "hooked View.setTranslationX guard");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "translation guard skip: " + t);
        }
    }

    /** 捕获 PhoneStatusBarView 实例，供动画逐帧调 updateSafeInsets()
     *
     * ⚠ 2026-11-04 修复「岛出现完全没有横移」：旧版只 hook updateSafeInsets，
     * 但这个方法在系统启动/旋转时才调一次，onPackageReady 装 hook 往往已经
     * 错过 → sSbViewRef 永远是 null → applyInsetsFrame 每帧什么都没做，
     * 岛状态切换退化成「什么都不发生」。
     * 现在补 onAttachedToWindow / onLayout 两个必然会被调用的高频入口，
     * 捕获后立刻重置节流值并应用一帧，保证动画第一帧就有正确 padding。
     */
    private static void installStatusBarRefresher(XposedInterface xposed, ClassLoader cl,
                                                  final SignalStyler.LogSink sink) {
        // 桌面状态栏（PhoneStatusBarView，簇 id 用 _content）
        try {
            Class<?> c = Class.forName(CLS_SB_VIEW, false, cl);
            sSbViewClass = c;
            hookStatusBarLifecycle(xposed, c, true, sink);
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "statusbar refresher skip: " + t);
        }
        // 锁屏状态栏：独立的 VivoKeyguardStatusBarView（不是 PhoneStatusBarView 子类），
        // 布局里簇 id 是 _container 而非 _content。不单独 hook 的话锁屏永远不内收。
        try {
            Class<?> kg = Class.forName(CLS_KEYGUARD_SB, false, cl);
            sKgViewClass = kg;
            hookStatusBarLifecycle(xposed, kg, false, sink);
        } catch (Throwable t) {
            sink.log(Log.INFO, TAG, "keyguard statusbar not found: " + t);
        }
        // 控制中心顶部那条是**第三套** View（VivoQsStatusContainer），用 padding 内收，
        // 让它与状态栏/锁屏对齐 —— 否则收回动画结束的瞬间会跳 8dp。
        installQsStatusPadding(xposed, cl, sink);
    }

    /** 是否是我们管的状态栏 View（桌面或锁屏） */
    private static boolean isTargetStatusBar(View v) {
        Class<?> a = sSbViewClass, b = sKgViewClass;
        if (a == null && b == null) return true;      // 都没找到类时不过滤（兼容旧行为）
        return (a != null && a.isInstance(v)) || (b != null && b.isInstance(v));
    }

    /** 已 hook 的方法（onLayout/onAttachedToWindow 声明在基类，多个子类会命中同一个 Method） */
    private static final java.util.Set<String> HOOKED_METHODS = new java.util.HashSet<>();

    /** 幂等 hook：同一个 Method 只装一次，避免重复拦截（Vector 会报错/叠加） */
    private static void hookOnce(XposedInterface xposed, Method m,
                                 XposedInterface.Hooker h, String tag,
                                 SignalStyler.LogSink sink) {
        if (m == null) return;
        String key = m.getDeclaringClass().getName() + "#" + m.getName()
                + "/" + m.getParameterCount();
        synchronized (HOOKED_METHODS) {
            if (!HOOKED_METHODS.add(key)) return;
        }
        try {
            m.setAccessible(true);
            xposed.hook(m).intercept(h);
        } catch (Throwable t) {
            synchronized (HOOKED_METHODS) {
                HOOKED_METHODS.remove(key);
            }
            sink.log(Log.WARN, TAG, "hook skip " + tag + ": " + t);
        }
    }

    private static void hookStatusBarLifecycle(XposedInterface xposed, Class<?> c,
                                               boolean withUpdate,
                                               final SignalStyler.LogSink sink) {
        final Method upd = withUpdate ? findMethod(c, "updateSafeInsets") : null;
        if (upd != null) upd.setAccessible(true);

        XposedInterface.Hooker capture = new XposedInterface.Hooker() {
            @Override
            public Object intercept(XposedInterface.Chain chain) throws Throwable {
                // ⚠⚠ 顺序关键（2026-11-05 修复「从控制中心收回时电池栏往左跳一下」）：
                // 必须在 chain.proceed() **之后**才设 translationX / 应用内收。
                // onLayout 期间系统（及 vivo 子类）会重新布局子 View，并把内容簇的
                // translationX 重置；在 proceed 之前设，会被随后执行的 layout 立刻抹掉，
                // 于是这一帧绘制出来的是「未内收」的位置 —— 收回动画结束时正好能看到
                // 右侧内容先跳回屏幕边缘、下一帧再被推回内收位，观感就是抖动。
                Object ret = chain.proceed();
                try {
                    captureAndApply(chain, upd);
                } catch (Throwable ignored) {
                }
                return ret;
            }
        };
        hookOnce(xposed, upd, capture, "updateSafeInsets", sink);
        // onLayout / onAttachedToWindow 声明在 ViewGroup/View，必须沿继承链找；
        // 直接 getDeclaredMethod 会 NoSuchMethod → 钩子装不上 → 内收永不触发。
        hookOnce(xposed, findMethod(c, "onAttachedToWindow"), capture, "onAttachedToWindow", sink);
        hookOnce(xposed, findMethod(c, "onLayout", boolean.class,
                int.class, int.class, int.class, int.class), capture, "onLayout", sink);
        sink.log(Log.INFO, TAG, "hooked " + c.getSimpleName() + " lifecycle");
    }

    /**
     * 控制中心顶部那条状态栏（VivoQsStatusContainer）：与桌面/锁屏是**不同的 View**，
     * translationX 那套够不到它。这里用左右 padding 做同样的 8dp 内收，
     * 保证「展开态内容位置」与「收起后状态栏位置」一致 —— 这是收回瞬间跳变的根源：
     * 收起动画最后一帧停在未内收的位置（实机 1330.7px），切换回状态栏后是
     * 内收位置（1298.7px），差正好 32px = 8dp。
     *
     * 用 padding 而不是 translationX：这条是完整遮罩层，内部是 ConstraintLayout，
     * padding 会约束它的内容区，且不会和 shade 的进入/退出动画抢属性。
     */
    private static void installQsStatusPadding(XposedInterface xposed, ClassLoader cl,
                                               final SignalStyler.LogSink sink) {
        try {
            Class<?> c = Class.forName(CLS_QS_STATUS, false, cl);
            sQsViewClass = c;
            // ⚠ 不能在这里单独 hookOnce(onLayout/onAttachedToWindow)：
            // 这两个方法声明在 ViewGroup/View 基类，**已经被状态栏的钩子占用**，
            // hookOnce 的去重会判定「已 hook」直接跳过，padding 永远不生效
            // （实测 trace 里一条 qs pad 都没有）。改为在 captureAndApply 里
            // 按实例类型分派 —— 同一个基类钩子本来就会收到它的回调。
            sink.log(Log.INFO, TAG, "registered " + c.getSimpleName() + " for padding inset");
            traceLine("qs registered " + c.getName());
        } catch (Throwable t) {
            sink.log(Log.INFO, TAG, "qs status container not found (ok): " + t);
            traceLine("qs not found: " + t);
        }
    }

    /** 各 View 的原始左右 padding（内收是叠加量，不能覆盖掉原有 padding） */
    private static final java.util.Map<View, int[]> sOrigPad =
            java.util.Collections.synchronizedMap(
                    new java.util.WeakHashMap<View, int[]>());

    /** 给 QS 状态栏容器设左右 padding（幂等：值相同不设，避免 requestLayout 自激） */
    private static void applySidePadding(View v) {
        final int px = currentExtraPx();
        int[] orig = sOrigPad.get(v);
        if (orig == null) {
            orig = new int[]{v.getPaddingLeft(), v.getPaddingRight()};
            sOrigPad.put(v, orig);
        }
        final int wantL = orig[0] + px;
        final int wantR = orig[1] + px;
        if (v.getPaddingLeft() == wantL && v.getPaddingRight() == wantR) return;
        try {
            v.setPadding(wantL, v.getPaddingTop(), wantR, v.getPaddingBottom());
            traceLine("qs pad=" + px + " on=" + v.getClass().getSimpleName()
                    + " id=" + System.identityHashCode(v));
        } catch (Throwable ignored) {
        }
    }

    private static volatile WeakReference<View> sQsRef;
    private static volatile long sQsLastScan = 0L;

    /**
     * 主动给控制中心顶部那条状态栏加 padding。
     *
     * ⚠ 为什么不能靠钩子：它的实际类是 FrameLayout，而 FrameLayout.onLayout
     * 重写了 ViewGroup.onLayout 且不调 super —— 我们钩在 ViewGroup.onLayout 上的
     * 钩子（虚分派）永远收不到它的回调（实测 trace 只有 qs registered，一条 pad 都没有）。
     * 它又在 SystemUI 启动早期就 attach 完，onAttachedToWindow 也来不及。
     * 只能主动去 WindowManagerGlobal 的根视图里按 id 找。
     */
    private static void ensureQsPadding() {
        final int id = sQsStatusId;
        if (id == 0) return;
        View outer = sQsRef == null ? null : sQsRef.get();
        if (outer == null || !outer.isAttachedToWindow()) {
            // 找不到时限频重扫（遍历所有窗口不便宜）
            long now = android.os.SystemClock.uptimeMillis();
            if (now - sQsLastScan < 800L) return;
            sQsLastScan = now;
            outer = findViewInAllWindows(id);
            if (outer == null) return;
            sQsRef = new WeakReference<>(outer);
            traceLine("qs found in window tree");
        }
        // ⚠ 2026-11-05 三次定案：这里**什么都不做**。
        // QS 顶部那条状态栏读的是同一个 StatusBarContentInsetsProvider，
        // widen() 加宽后由 provider.notifyInsetsChanged() 自动带上它。
        // 之前在这里单独加 padding / translationX 都是错的：
        //   - padding 对这层无效（vivo 按坐标布局，trace 有 PAD 但 bounds 不动）
        //   - translationX 会和 vivo 自己的动画抢同一个属性，动画期间被顶掉
        // 而且每帧清零 translationX 还会把 vivo 的过渡动画冻住。
    }

    /**
     * 控制中心顶部那条「过渡状态栏」的内收：对 4 个簇做 translationX。
     *
     * ⚠ 2026-11-05 二次定案：先前把内收写成给两行 LinearLayout 加 padding，
     * 桌面/锁屏靠 padding 修好了，但 **QS 这两行不吃 padding** ——
     * vivo 的 QS 状态栏按坐标布局，setPadding 调用成功（trace 有 PAD 记录）
     * 但子 View 位置纹丝不动。结果：桌面状态栏内收 32px，QS 那条仍在原处，
     * 下拉/收起时两条状态栏错位 → 视觉上就是「横移」。
     * 只有簇级 translationX 实测有效（电池 1052..1238 → 1020..1206）。
     * 行 padding 这里复位成原始值，避免和 translation 叠加成 16dp。
     */
    private static void applyQsTranslation(int px) {
        // ⚠ 2026-11-05 三次定案：这里**不做任何事**，连清零都不做。
        // QS 顶部那条状态栏和桌面/锁屏读同一个 provider insets，widen() 负责内收；
        // 一旦在这里写 translationX，就会：
        //   ① 和 vivo 自己的过渡动画抢同一个属性（动画期间被顶掉，结束再补 = 跳）；
        //   ② 每帧清零等于把 vivo 的过渡动画冻住。
    }

    private static int sQsTraceCount = 0;

    private static final java.util.Map<View, Boolean> sQsPreDrawDone =
            java.util.Collections.synchronizedMap(
                    new java.util.WeakHashMap<View, Boolean>());
    private static ViewTreeObserver.OnPreDrawListener sQsPreDraw;

    /**
     * 给控制中心状态栏挂 preDraw，每帧维持横移。
     *
     * ⚠ 关键：QS 那条状态栏在每次展开时会被重新绑定/重建，只在状态栏 layout 时
     * 设一次横移，动画期间就没人维持了（新实例 translation=0）。而 A/B 实测证明
     * 收起跳变的 8dp 正是「QS 那条无内收 → 状态栏有内收」的差（EXTRA=0 时
     * 跳变完全消失）。它所在窗口在动画期间每帧都在绘制，preDraw 能覆盖到。
     */
    private static void attachQsPreDraw(final View outer) {
        try {
            if (sQsPreDrawDone.containsKey(outer)) return;
            ViewTreeObserver vto = outer.getViewTreeObserver();
            if (vto == null || !vto.isAlive()) return;
            if (sQsPreDraw == null) {
                sQsPreDraw = new ViewTreeObserver.OnPreDrawListener() {
                    @Override
                    public boolean onPreDraw() {
                        applyQsTranslation(currentExtraPxQs());
                        return true;
                    }
                };
            }
            vto.addOnPreDrawListener(sQsPreDraw);
            sQsPreDrawDone.put(outer, Boolean.TRUE);
            traceForce("QS preDraw attached");
        } catch (Throwable ignored) {
        }
    }

    /** 控制中心顶部状态栏里需要内收的 4 个 View（左右各两个，两行） */
    private static volatile View[] sQsTargets;
    private static volatile int sQsInnerId = 0;
    private static volatile boolean sQsInnerResolved = false;

    private static View qsFind(View root, String idName) {
        try {
            int id = root.getResources().getIdentifier(idName, "id", "com.android.systemui");
            return id == 0 ? null : root.findViewById(id);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 遍历 WindowManagerGlobal 的所有根视图，找指定 id 的 View */
    private static View findViewInAllWindows(int id) {
        try {
            Class<?> c = Class.forName("android.view.WindowManagerGlobal");
            Object inst = c.getMethod("getInstance").invoke(null);
            for (String name : new String[]{"mViews", "mRoots"}) {
                try {
                    Field f = c.getDeclaredField(name);
                    f.setAccessible(true);
                    Object o = f.get(inst);
                    if (!(o instanceof java.util.List)) continue;
                    for (Object e : new java.util.ArrayList<>((java.util.List<?>) o)) {
                        View root = null;
                        if (e instanceof View) {
                            root = (View) e;
                        } else if (e != null) {
                            try {
                                root = (View) e.getClass().getMethod("getView").invoke(e);
                            } catch (Throwable ignored) {
                            }
                        }
                        if (root != null) {
                            View v = root.findViewById(id);
                            if (v != null) return v;
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** ⚠ 2026-11-10 v13j 止血：captureAndApply 防重入。
     *  pushInsetsThroughSystem 用 Method.invoke(updateSafeInsets) 直调 vivo
     *  方法 → 会再次经过我们 hook 的 updateSafeInsets 钩子 → chain.proceed()
     *  后又走 captureAndApply … 形成递归重入。重入时直接返回，只处理最外层。 */
    private static final ThreadLocal<Boolean> CAPTURING = new ThreadLocal<Boolean>() {
        @Override protected Boolean initialValue() { return Boolean.FALSE; }
    };

    /**
     * 捕获状态栏 View + 左右内容簇，并在 layout 完成后应用内收。
     * 只在 chain.proceed() 之后调用（见 capture 钩子里的顺序说明）。
     */
    private static void captureAndApply(XposedInterface.Chain chain, Method upd) {
        if (Boolean.TRUE.equals(CAPTURING.get())) return;   // 防重入
        CAPTURING.set(Boolean.TRUE);
        try {
            captureAndApplyInner(chain, upd);
        } finally {
            CAPTURING.set(Boolean.FALSE);
        }
    }

    private static void captureAndApplyInner(XposedInterface.Chain chain, Method upd) {
        Object self = chain.getThisObject();
        // onLayout/onAttachedToWindow 钩在 ViewGroup/View 基类上，会对所有 View 触发，
        // 这里只认状态栏 View（含 vivo 子类）。
        if (!(self instanceof View)) return;
        View selfV = (View) self;
        // 控制中心顶部那条状态栏：结构与左右簇不同，是整条铺满的容器，
        // 用左右 padding 做同样的 8dp 内收，让「展开态内容位置」与「收起后
        // 状态栏位置」一致 —— 否则收起动画最后一帧会跳 8dp。
        // ⚠ 必须按 **id** 认，不能按类名：真机 uiautomator dump 显示这个 View 的
        // 实际类是 android.widget.FrameLayout（布局 XML 里写的 VivoQsStatusContainer
        // 根本没被用上），按类名匹配永远命中不到。
        if (!sQsIdResolved) {
            sQsStatusId = selfV.getResources().getIdentifier(
                    "vivo_qs_status_icons", "id", "com.android.systemui");
            sQsIdResolved = true;
            traceLine("qs id=" + sQsStatusId);
        }
        if (sQsStatusId != 0 && selfV.getId() == sQsStatusId) {
            sQsRef = new WeakReference<>(selfV);
            applyQsTranslation(currentExtraPxQs());
            return;
        }
        if (!isTargetStatusBar(selfV)) return;
        boolean newView = sSbViewRef == null || sSbViewRef.get() != selfV;
        sSbViewRef = new WeakReference<>(selfV);
        if (upd != null) {
            sUpdateSafeInsets = upd;
            // 桌面 + 锁屏两套 View 都登记，pushInsetsThroughSystem 逐个推
            sBarUpdaters.put(selfV, upd);
        }
        // 簇缺失/脱窗（旋转、重建、状态栏刷新）→ 重新兜底抓，
        // 并清掉节流值强制下一帧重设（防旧 translation 残留/系统重置）。
        // ⚠ 必须按**当前这个状态栏 View** 查自己的簇：桌面和锁屏同时存在，
        // 用全局引用判断会让后 layout 的一方永远拿不到自己的簇。
        View[] pair = sClusters.get(selfV);
        if (pair == null || pair.length < 2 || pair[0] == null || pair[1] == null
                || !pair[0].isAttachedToWindow() || !pair[1].isAttachedToWindow()) {
            captureClustersFromStatusBar(selfV);
            // ⚠ 2026-11-10 v13j 止血：只在「重新抓到有效簇」时才清节流。
            // 旧代码无条件 `sLastAppliedExtra = -1` —— 若簇一直判定失败
            //（桌面/锁屏两套只抓到一套），每次 onLayout 都清零节流 →
            // applyInsetsFrame 每次必然 push → updateSafeInsets → setPadding
            // → 新 onLayout → …每秒 250+ 次重排风暴（logcat ratelimit 丢弃
            // 73 行/秒），把 SystemUIIslandService 拖崩、让位复位永不完成。
            View[] pair2 = sClusters.get(selfV);
            boolean nowOk = pair2 != null && pair2.length >= 2
                    && pair2[0] != null && pair2[1] != null;
            if (nowOk) sLastAppliedExtra = -1;
        }
        if (newView) {
            sLastAppliedExtra = -1;
            traceLine("cap sb=" + selfV.getClass().getSimpleName()
                    + " id=" + System.identityHashCode(selfV)
                    + " l=" + (sStartSideRef == null ? 0 : sStartSideRef.get() != null ? 1 : 0)
                    + " r=" + (sEndSideRef == null ? 0 : sEndSideRef.get() != null ? 1 : 0));
            Log.i(TAG, "captured PhoneStatusBarView via lifecycle");
        }
        // 每帧无条件重设内收（见 applyInsetsFrame 注释），保证常驻内收不丢
        registerRow(selfV);
        applyInsetsFrame();
        // ⚠⚠ 必须有这一条：系统的下拉/收回动画是**属性动画**，走
        // Choreographer 的 ANIMATION 回调，**不会触发 layout**。所以收回过程
        // 中 onLayout 钩子一次都不会响，我们设的 translationX 无人维持，
        // 动画结束时内收才被补上 → 内容「咚」地跳 8dp（实机取证：录屏第
        // 30→31 帧电池右缘 998→974，正好 32px = 8dp）。preDraw 在
        // ANIMATION 之后、绘制之前跑，是唯一能覆盖系统动画面值的时机。
        ensurePreDraw(selfV);
    }

    /** preDraw 钩子宿主（避免同一 View 重复挂监听） */
    private static WeakReference<View> sPreDrawOwner;
    private static ViewTreeObserver.OnPreDrawListener sPreDraw;

    /**
     * 已挂过 preDraw 的 View 集合。
     *
     * ⚠ 必须按 View 记录：以前只有一个 sPreDrawOwner 字段，而 captureAndApply 会被
     * 桌面/锁屏两个状态栏**交替**调用，owner 每帧来回切换 → 每次都重新 add 一个
     * listener，越积越多（真机 trace 实测 preDraw 每秒被调 745 次 = 十几个 listener
     * 叠加）。这既拖慢绘制，也让内收值在帧内被反复写。
     */
    private static final java.util.Map<View, Boolean> sPreDrawDone =
            java.util.Collections.synchronizedMap(
                    new java.util.WeakHashMap<View, Boolean>());

    /**
     * 在状态栏 View 上挂 OnPreDrawListener：每帧绘制前一刻把左右簇的
     * translationX 写回目标值，压住系统属性动画（shade 展开/收回、岛动画）
     * 对这些 View 的改写。
     *
     * 幂等：同一 View 只挂一次；View 重建后由 captureAndApply 重新触发。
     * 循环风险：setTranslationX 值未变时 Android 内部直接返回（不 invalidate），
     * 所以不会自己触发下一帧 preDraw，不存在动画自激。
     */
    private static void ensurePreDraw(final View sb) {
        // ⚠ 2026-11-05 三次定案：不再挂 preDraw。
        // 它存在的唯一目的是「每帧把 translationX 写回去压住系统动画」，而现在
        // 内收走系统 inset 管线，没有任何需要维持的绘制属性。反而在 preDraw 里
        // 调 updateSafeInsets/notifyInsetsChanged 会在绘制前一瞬触发重排。
        if (true) return;
        try {
            if (sPreDrawDone.containsKey(sb)) return;
            ViewTreeObserver vto = sb.getViewTreeObserver();
            if (vto == null || !vto.isAlive()) return;
            if (sPreDraw == null) {
                sPreDraw = new ViewTreeObserver.OnPreDrawListener() {
                    @Override
                    public boolean onPreDraw() {
                        applyTranslationOnly();
                        return true; // 不取消本次绘制
                    }
                };
            }
            vto.addOnPreDrawListener(sPreDraw);
            sPreDrawDone.put(sb, Boolean.TRUE);
            sPreDrawOwner = new WeakReference<>(sb);
            traceLine("preDraw attached " + sb.getClass().getSimpleName()
                    + " id=" + System.identityHashCode(sb)
                    + " total=" + sPreDrawDone.size());
            Log.i(TAG, "preDraw hook attached");
        } catch (Throwable ignored) {
        }
    }

    /**
     * preDraw 热路径：只维持**布局层**内收（给左右簇的父容器加 padding）。
     *
     * ⚠ 2026-11-05 第三次改版，也是唯一不再和系统动画抢属性的版本：
     * 内收量放在 padding（布局属性），系统 shade 展开/收回动画动的是
     * translationX（绘制属性）。两者作用在**不同属性**上，动画怎么动父容器，
     * 内容相对它的内收永远在 —— 不存在「动画期间看不见、动画结束才显形」的
     * 时序空档，也就没有那一下硬跳。
     *
     * 这里刻意**不写任何 translationX、也不冻结父容器**：旧版每帧把父容器
     * translationX 压 0，等于掐住系统的动画，动画收尾时系统写回最终值 → 跳。
     */
    private static void applyTranslationOnly() {
        // ⚠ 2026-11-05 三次定案：内收走系统 inset 管线（pushInsetsThroughSystem），
        // 这里不再做任何事。preDraw 里写布局/inset 会在绘制前一瞬触发重排，
        // 反而不稳。保留方法仅为兼容既有调用点。
    }

    /** 沿继承链向上查找声明的方法（getDeclaredMethod 只查本类，拿不到父类继承的方法） */
    private static Method findMethod(Class<?> c, String name, Class<?>... params) {
        Class<?> cur = c;
        while (cur != null) {
            try {
                Method m = cur.getDeclaredMethod(name, params);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {
                cur = cur.getSuperclass();
            }
        }
        return null;
    }

    /** 捕获下拉头部的 inset 重排方法，动画期间同帧刷新，避免时钟/电池错位 */
    private static void installShadeRefresher(XposedInterface xposed, ClassLoader cl,
                                              final SignalStyler.LogSink sink) {
        try {
            Class<?> c = Class.forName(CLS_SHADE_HEADER, false, cl);
            for (final Method m : c.getDeclaredMethods()) {
                if (!"updateConstraintsForInsets".equals(m.getName())) continue;
                if (m.getParameterTypes().length < 2) continue;
                xposed.hook(m).intercept(new XposedInterface.Hooker() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        try {
                            sShadeHeaderRef = new WeakReference<>(chain.getThisObject());
                            Object ml = chain.getArg(0);
                            Object wi = chain.getArg(1);
                            if (ml != null) sShadeMotionLayoutRef = new WeakReference<>(ml);
                            if (wi != null) sShadeWindowInsetsRef = new WeakReference<>(wi);
                            sUpdateConstraints = m;
                        } catch (Throwable ignored) {}
                        return chain.proceed();
                    }
                });
                sink.log(Log.INFO, TAG, "hooked ShadeHeaderController.updateConstraintsForInsets");
            }
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "shade refresher skip: " + t);
        }
    }

    /**
     * 原子岛显隐监听 / 实例登记。
     *
     * ⚠ 2026-11-10 v13 重构：**不再依赖事件驱动**。
     * 老版本只在 animateHideStatusBar / animateShowStatusBar 事件里登记
     * policy 实例 + 启动校准循环 —— 但如果 vivo 的岛显示不走这两个方法
     * （smali 取证：真正推岛显示的是 VivoStatusBarIsLandInjector /
     * IStatusBarIsLand$onAtomIsLandListener），事件一次都不触发：
     *   · sIslandPolicyRef 永远 null → 让位状态从未建立
     *   · ISLAND_CALIB 永不启动 → 死锁
     * 用户实证「让位从来没有正常运行过」就是这条死链。
     *
     * 现在改为三重捕获 + 常驻轮询：
     *   1) hook <init>(Context, Handler)：policy 一诞生就登记 + 启动常驻校准
     *   2) hook animateHideStatusBar / animateShowStatusBar：快路径（200ms 动画）
     *   3) hook findIslandView（实例兜底）
     * ISLAND_CALIB 无条件每 500ms 续期，读 mStatusBarHideForIsland 真值，
     * 与 islandActive 不一致立即补让位动画 —— 事件不来也能工作。
     */
    private static void installIslandWatcher(XposedInterface xposed, ClassLoader cl,
                                             final SignalStyler.LogSink sink) {
        // ⚠⚠ 2026-11-10 v19：岛干预**彻底禁用**（回到 v13m 止血语义）。
        // v15 曾改成「不驱动动画但仍注册 policy + 启动轮询」，是为了给
        // 离屏自愈提供 policy 引用。但 v18.1 已确认布局元凶是 IconSpacing、
        // v18.6 自愈也已关闭 —— policy 引用没人用了，轮询纯属多余开销，
        // 且轮询里 resetStrayTranslations 仍可能碰 tx。直接 return：
        //   不 hook 岛事件、不注册 policy、不启动轮询、不碰任何 tx。
        // 内收（insets provider hook + refresher）在 install() 里独立恢复。
        if (ISLAND_INTERVENTION_DISABLED) {
            sink.log(Log.INFO, TAG, "island intervention DISABLED (v19: insets only)");
            return;
        }
        Class<?> policy;
        try {
            policy = Class.forName(CLS_ISLAND_POLICY, false, cl);
        } catch (Throwable t) {
            sink.log(Log.INFO, TAG, "island policy not found (ok on non-vivo): " + t);
            return;
        }

        // 登记 policy 实例 + 初始化字段反射（事件/构造器共用）
        final XposedInterface.Hooker register = new XposedInterface.Hooker() {
            @Override
            public Object intercept(XposedInterface.Chain chain) throws Throwable {
                try {
                    Object self = chain.getThisObject();
                    if (self == null) return chain.proceed();
                    sIslandPolicyRef = new WeakReference<>(self);
                    if (F_HIDE_FOR_ISLAND == null) {
                        try {
                            F_HIDE_FOR_ISLAND = policy.getDeclaredField(
                                    "mStatusBarHideForIsland");
                            F_HIDE_FOR_ISLAND.setAccessible(true);
                        } catch (Throwable ignored) {}
                    }
                    if (sSink == null && sink != null) sSink = sink;
                    // ⚠ 2026-11-10 v13c：**不在构造器阶段读 interpolator**。
                    // 构造器 before 钩子执行时 mBatteryInterpolator 字段还没初始化
                    //（PathInterpolator 是构造器内部赋值的），此时读必然 null →
                    // 永久缓存 DecelerateInterpolator 兜底，vivo 原版曲线永远用不上。
                    // 移到 ISLAND_CALIB 轮询（policy 构造完成后字段必有值）再读。
                    // policy 一捕获就启动常驻校准轮询（无条件续期，事件不来也跑）
                    sMainH.removeCallbacks(ISLAND_CALIB);
                    sMainH.postDelayed(ISLAND_CALIB, ISLAND_CALIB_MS);
                    Log.i(TAG, "island policy registered (calib loop started)");
                } catch (Throwable ignored) {
                }
                return chain.proceed();
            }
        };

        // 1) 构造器：实例一诞生就登记（不再依赖事件）
        boolean ctorHooked = false;
        try {
            Method init = policy.getDeclaredMethod("<init>",
                    android.content.Context.class, android.os.Handler.class);
            xposed.hook(init).intercept(register);
            ctorHooked = true;
            sink.log(Log.INFO, TAG, "hooked StatusIslandPolicy.<init>");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "island ctor hook skip: " + t);
        }

        // 2) 显隐事件：快路径（200ms 动画即时响应）
        for (final Method m : policy.getDeclaredMethods()) {
            final boolean hide = "animateHideStatusBar".equals(m.getName());
            final boolean show = "animateShowStatusBar".equals(m.getName());
            if (!hide && !show) continue;
            try {
                xposed.hook(m).intercept(new XposedInterface.Hooker() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        try {
                            Object self = chain.getThisObject();
                            if (self != null) sIslandPolicyRef = new WeakReference<>(self);
                            // ⚠ 关键接线修复：之前被 `if (sSbViewRef==null)` 门控，而
                            // refresher 在开机 layout 时就已把 sSbViewRef 设好，导致岛
                            // 出现时 captureStatusBarView（读 policy 精确簇）永远跳过，
                            // 只能靠兜底簇。现改为：簇缺失或已 detach（旋转/重建）时，
                            // 从 policy 重新取精确左右簇（岛动画本身就移动这两个簇）。
                            View l = sStartSideRef == null ? null : sStartSideRef.get();
                            View r = sEndSideRef == null ? null : sEndSideRef.get();
                            if (l == null || !l.isAttachedToWindow()
                                    || r == null || !r.isAttachedToWindow()) {
                                captureStatusBarView(self);
                            }
                            startIslandTransition(hide, sink);
                            // ⚠ 2026-11-10 v13d：事件 hook 也确保轮询在跑。
                            // 若构造器 hook 因签名不匹配失败、宽度监听兜底也失败，
                            // 事件是唯一的 policy 登记点 —— 不启动轮询则校准仍瘫痪。
                            sMainH.removeCallbacks(ISLAND_CALIB);
                            sMainH.postDelayed(ISLAND_CALIB, ISLAND_CALIB_MS);
                        } catch (Throwable t) {
                            slowLog(sink, "island hook: " + t);
                        }
                        return chain.proceed();
                    }
                });
                sink.log(Log.INFO, TAG, "hooked island " + m.getName());
            } catch (Throwable t) {
                sink.log(Log.WARN, TAG, "island hook skip: " + t);
            }
        }

        // 3) onIslandWidthChangedListener 兜底：policy 每次接收岛宽度变化都
        //    触发此回调，作为构造器 hook 之外的第二个实例登记点。
        //    ⚠ smali 取证（2026-11-10）：本 ROM 无 findIslandView 方法，
        //    旧代码那个兜底永远是空转 —— 换成真实存在的 onIslandWidthChangedListener。
        if (!ctorHooked) {
            try {
                for (final Method m : policy.getDeclaredMethods()) {
                    if (!"onIslandWidthChangedListener".equals(m.getName())) continue;
                    xposed.hook(m).intercept(new XposedInterface.Hooker() {
                        @Override
                        public Object intercept(XposedInterface.Chain chain) throws Throwable {
                            try {
                                Object self = chain.getThisObject();
                                if (self != null && sIslandPolicyRef == null) {
                                    sIslandPolicyRef = new WeakReference<>(self);
                                    sMainH.removeCallbacks(ISLAND_CALIB);
                                    sMainH.postDelayed(ISLAND_CALIB, ISLAND_CALIB_MS);
                                    Log.i(TAG, "island policy registered via width listener");
                                }
                            } catch (Throwable ignored) {
                            }
                            return chain.proceed();
                        }
                    });
                    sink.log(Log.INFO, TAG, "hooked StatusIslandPolicy.onIslandWidthChangedListener");
                    break;
                }
            } catch (Throwable t) {
                sink.log(Log.WARN, TAG, "width listener hook skip: " + t);
            }
        }

        // 4) getSystemIconTransXForBattery 兜底：smali 确认方法存在且
        //    public final getSystemIconTransXForBattery()F（岛动画计算电池
        //    横移时必调，3171/3290 两处 invoke）—— 比构造器更可靠的
        //    「岛动画必经路径」登记点。
        if (!ctorHooked) {
            try {
                for (final Method m : policy.getDeclaredMethods()) {
                    if (!"getSystemIconTransXForBattery".equals(m.getName())) continue;
                    xposed.hook(m).intercept(new XposedInterface.Hooker() {
                        @Override
                        public Object intercept(XposedInterface.Chain chain) throws Throwable {
                            try {
                                Object self = chain.getThisObject();
                                if (self != null && sIslandPolicyRef == null) {
                                    sIslandPolicyRef = new WeakReference<>(self);
                                    sMainH.removeCallbacks(ISLAND_CALIB);
                                    sMainH.postDelayed(ISLAND_CALIB, ISLAND_CALIB_MS);
                                    Log.i(TAG, "island policy registered via transX calc");
                                }
                            } catch (Throwable ignored) {
                            }
                            return chain.proceed();
                        }
                    });
                    sink.log(Log.INFO, TAG, "hooked StatusIslandPolicy.getSystemIconTransXForBattery");
                    break;
                }
            } catch (Throwable t) {
                sink.log(Log.WARN, TAG, "transX calc hook skip: " + t);
            }
        }
    }

    /** 岛状态切换：主线程自驱动 tween，逐帧把左右簇横移（绕开 ValueAnimator 在某些回调线程不跑帧的坑） */
    private static void startIslandTransition(final boolean active,
                                              final SignalStyler.LogSink sink) {
        islandActive = active;
        traceLine("island " + (active ? "SHOW" : "HIDE")
                + " fromProg=" + sIslandProgress);
        final float target = active ? 1f : 0f;
        if (Math.abs(sIslandProgress - target) < 0.001f) {
            applyInsetsFrame(); // 已到位也强制对齐一次，防旧状态残留
            return;
        }
        final float from = sIslandProgress;
        sMainH.removeCallbacks(sTween);
        sTween = new Runnable() {
            long t0 = -1;
            @Override
            public void run() {
                if (t0 < 0) t0 = android.os.SystemClock.uptimeMillis();
                long elapsed = android.os.SystemClock.uptimeMillis() - t0;
                float raw = Math.min(1f, (float) elapsed / (float) ISLAND_ANIM_MS);
                // ⚠ 2026-11-10 v13c：激活 interpolator —— 以前赋值了没人读，
                // tween 一直走线性插值；vivo 岛动画是 PathInterpolator 曲线，
                // 我们的让位用线性会与系统动画节奏不一致（观感突兀）。
                // 拿到 vivo 原版曲线就用它，拿不到回退线性。
                TimeInterpolator ip = sIslandInterpolator;
                float t = ip == null ? raw : ip.getInterpolation(raw);
                // ⚠ v13d：clamp 防护 —— 异常插值器可能返回 <0 或 >1，
                // 会让 progress 越界、内收量反向扩大（目测就是「乱跳」）。
                if (t < 0f) t = 0f;
                else if (t > 1f) t = 1f;
                sIslandProgress = from + (target - from) * t;
                applyInsetsFrame();
                if (t < 1f) {
                    sMainH.postDelayed(this, 16L);
                } else {
                    sIslandProgress = target;
                    applyInsetsFrame();
                    sTween = null;
                }
            }
        };
        Log.i(TAG, "island " + (active ? "show" : "hide")
                + " target=" + target + " from=" + from + " 200ms");
        sMainH.post(sTween);
    }

    /**
     * 逐帧应用内收：只做一件事 —— 把左右内容簇横移 px。
     *
     * ⚠ 2026-11-05 精简：删掉了原来每帧调用的
     *   PhoneStatusBarView.updateSafeInsets() + notifyInsetsChanged() +
     *   ShadeHeaderController.updateConstraintsForInsets()。
     * 这三个是「通过系统 inset 管线内收」旧方案的残留，而 widen()/shrink()
     * 早已降级 no-op（inset 从未真正改变），所以它们什么也没改，只会
     * requestLayout + 重算下拉头部约束。在控制中心收回动画期间每帧这么干，
     * 等于不停地打断系统自己的布局节奏 —— 与「电池栏抖动」直接相关。
     * 现在内收纯靠 translationX，零布局副作用。
     */
    private static void applyInsetsFrame() {
        final int px = currentExtraPx();
        if (px == sLastAppliedExtra) return; // 值没变：不重复触发系统重排
        sLastAppliedExtra = px;

        // ⚠ 2026-11-05 二次改版：内收只走系统 inset 管线。
        // 不再对任何 View 写 translationX / padding —— 那是「下拉、收回横移」的
        // 根源：状态栏内收了、下拉头部/Q S 顶部没内收，动画交接瞬间就差 8dp。
        pushInsetsThroughSystem();

        if (px != sLastLoggedExtra) {
            sLastLoggedExtra = px;
            traceForce("PUSH px=" + px + " bars=" + sBarUpdaters.size()
                    + " provider=" + (sProviderRef != null && sProviderRef.get() != null));
            Log.i(TAG, "frame extra=" + px + "px progress=" + sIslandProgress);
        }
    }

    /**
     * ⚠ 2026-11-10 v13g：复位 vivo 岛让位动画残留的 translationX。
     *
     * 实机 trace 取证（岛消失后）：
     *   STACK host=… w=75x50 vis=0 a=1.0 x=-820 tx=0.0   ← 信号宿主被父容器
     *                                                      移到屏幕外
     *   SLOT n=1 … [vis=0 … x=203 tx=-574.0]            ← wifi 槽 translationX
     *                                                     残留 -574
     * 岛激活时 vivo 用 translationX 让位（右簇整体左移给岛腾地方），岛消失后
     * 应该由 vivo 自己复位。但真机显示复位动画没有执行（或被打断），右簇
     * 永久卡在让位位置 → 「信号和 wifi 都看不见」。
     *
     * 这里只复位我们确认识别的左右簇 + 状态栏根+ wifi 槽位所在的关键视图，
     * 且严格限定 islandActive=false（岛激活期间绝不动，那是 vivo 在让位）。
     * 只写 translationX，不碰 visibility/alpha/布局 —— 最小干预。
     */
    private static void resetStrayTranslations(Object policy) {
        try {
            // ⚠ 2026-11-10 v13i：优先从 policy 真字段直接取簇（smali 取证
            // mStartSideContent / mEndSideContent 都真实存在且被 vivo 使用），
            // 不依赖 sStartSideRef/sEndSideRef —— 那些只靠事件捕获，重启后
            // 没事件就是 null，复位永远执行不到（v13h 实测 fixed 日志为 0）。
            View l = null, r = null;
            if (policy != null) {
                try {
                    l = asView(readField(policy, "mStartSideContent"));
                } catch (Throwable ignored) {}
                try {
                    r = asView(readField(policy, "mEndSideContent"));
                } catch (Throwable ignored) {}
            }
            if (l == null) l = sStartSideRef == null ? null : sStartSideRef.get();
            if (r == null) r = sEndSideRef == null ? null : sEndSideRef.get();
            if (l == null && r == null) return;   // 没抓到簇，无从复位
            int fixed = 0;
            // 复位：把簇自身 + 祖先链上所有残留的 translationX 一并归零
            //（vivo 岛动画可能作用在父容器上，只清子视图没用 —— 实机 trace
            //  信号宿主 tx=0 但 x=-820，说明残留在上层）。
            if (l != null) fixed += resetTxChain(l);
            if (r != null) fixed += resetTxChain(r);
            if (fixed > 0) {
                Log.i(TAG, "island calib: reset stray translationX fixed=" + fixed);
            }
        } catch (Throwable t) {
            slowLog(sSink, "resetStrayTranslations: " + t);
        }
    }

    /** 从视图自身向父链遍历，把所有非零 translationX 归零；返回复位个数 */
    private static int resetTxChain(View v) {
        int fixed = 0;
        if (v == null) return 0;
        try {
            // 自身 + 祖先链：vivo 岛让位可能作用在任何一层
            View cur = v;
            int depth = 0;
            while (cur != null && depth++ < 12) {
                if (cur.getTranslationX() != 0f) {
                    cur.setTranslationX(0f);
                    fixed++;
                }
                if (cur.getScaleX() != 1f) cur.setScaleX(1f);
                if (cur.getScaleY() != 1f) cur.setScaleY(1f);
                android.view.ViewParent p = cur.getParent();
                cur = (p instanceof View) ? (View) p : null;
            }
        } catch (Throwable ignored) {
        }
        return fixed;
    }

    /** 上次 pushInsetsThroughSystem 的时间（节流用） */
    private static volatile long sLastPushAt;

    /** vivo 复位工具: StatusIslandPolicy.resetViewTranslationXAndScale(View,boolean)，反射缓存 */
    private static java.lang.reflect.Method RESET_VIEW_TX;

    /**
     * ⚠ 2026-11-10 v16：强制复位 vivo 岛状态机（治本）。
     *
     * v13~v15 全部「手动清 tx / 清父链」都是治标：实机证据 tx 恒为 0，
     * 但 wifi 停在 x=777、信号在屏幕外 —— 是 vivo 的 mStatusBarHideForIsland
     * 卡在 true（SmartIsland 窗口 NO_SURFACE 不可见），状态机每轮按
     * 「岛激活」把右簇排到让位位置。手动清 tx 只是对抗，vivo 下一轮又排。
     *
     * 正确做法：调用 vivo 自己的 animateShowStatusBar(ZII)V —— smali 取证
     * 第一行就是 iput-boolean false mStatusBarHideForIsland，随后走完整的
     * 右簇复位动画（cancel + alpha + visibility + 刷新控制器），从状态机
     * 层面结束让位，vivo 自己把右簇动画回原位。
     *
     * @return 是否真正发起了复位
     */
    static boolean forceIslandReset() {
        try {
            Object policy = sIslandPolicyRef == null ? null : sIslandPolicyRef.get();
            if (policy == null) return false;
            if (F_HIDE_FOR_ISLAND != null && !F_HIDE_FOR_ISLAND.getBoolean(policy)) {
                return false;   // 状态机本来就没卡，不重复发
            }
            if (ANIM_SHOW == null) {
                Class<?> cls = policy.getClass();
                for (java.lang.reflect.Method m : cls.getDeclaredMethods()) {
                    if ("animateShowStatusBar".equals(m.getName())
                            && m.getParameterTypes().length == 3) {
                        m.setAccessible(true);
                        ANIM_SHOW = m;
                        break;
                    }
                }
                if (ANIM_SHOW == null) return false;
            }
            final Object p = policy;
            // 必须在主线程调（动画 + view 操作）
            if (Looper.myLooper() == Looper.getMainLooper()) {
                ANIM_SHOW.invoke(p, Boolean.FALSE, Integer.valueOf(0), Integer.valueOf(0));
            } else {
                sMainH.post(new Runnable() {
                    @Override public void run() {
                        try {
                            ANIM_SHOW.invoke(p, Boolean.FALSE, Integer.valueOf(0), Integer.valueOf(0));
                        } catch (Throwable ignored) {}
                    }
                });
            }
            Log.i(TAG, "island force reset via animateShowStatusBar(false,0,0)");
            return true;
        } catch (Throwable t) {
            slowLog(sSink, "forceIslandReset: " + t);
            return false;
        }
    }

    private static java.lang.reflect.Method ANIM_SHOW;

    /**
     * ⚠ 2026-11-10 v15：纯父链 tx 清零（不用 vivo 工具）。
     *
     * v14.1 实测：resetStrayViaVivo（vivo 工具）能瞬时复位（host 回 777），
     * 但工具内部的 StatusBarRefreshController 通知会让 vivo 认为"要重新
     * 布局"，让位动画随即重跑（800ms 后又被推到 -3600+，持续负增）。
     * v13q 对照：完全不自愈时坐标停在 -17488 不再动 —— vivo 动画本身
     * 会停，只是停在错误位置。
     *
     * 所以这里只做**无副作用**的父链 tx/scale 清零：不调 vivo 工具、
     * 不 requestLayout、不 refresh。vivo 动画已结束时（坐标稳定）清零
     * 不会被重推；若仍被推（动画未停），由冷却期后的下一轮再清。
     */
    static int resetTxChainPure(View host) {
        int fixed = 0;
        if (host == null) return 0;
        try {
            View cur = host;
            int depth = 0;
            while (cur != null && depth++ < 8) {
                if (cur.getTranslationX() != 0f) {
                    cur.setTranslationX(0f);
                    fixed++;
                }
                if (cur.getScaleX() != 1f) cur.setScaleX(1f);
                if (cur.getScaleY() != 1f) cur.setScaleY(1f);
                android.view.ViewParent p = cur.getParent();
                cur = (p instanceof View) ? (View) p : null;
            }
        } catch (Throwable ignored) {
        }
        return fixed;
    }

    /**
     * 把新的 inset 沿系统自己的重排路径推下去，保证**三套状态栏同一帧同值**。
     *
     * 1) 桌面 / 锁屏：调它们各自的 updateSafeInsets()，内部会重新问 provider 拿
     *    insets（已被 widen() 加宽）再 setPadding —— 走的是系统原生路径；
     * 2) provider.notifyInsetsChanged()：锁屏、下拉头部、QS 顶部那条、隐私 chip
     *    的共同分发口；
     * 3) ShadeHeaderController.updateConstraintsForInsets()：下拉头部时钟/电池的
     *    约束更新，不在 notify 回调链里，必须显式调。
     *
     * ⚠ 2026-11-10 v13j 止血：最小间隔节流（50ms）。
     * invoke(updateSafeInsets) → setPadding → 新 onLayout → captureAndApply
     * → applyInsetsFrame → push … 是自激循环，风暴期每秒 250+ 次重排，
     * 把 SystemUIIslandService 拖崩（5 次崩溃实证）、让位复位永不完成。
     * 内收值 px 不变时本来就不需要重复 push（值没变 setPadding 是 no-op，
     * 但仍会走一遍完整方法链）。50ms 足够覆盖 60fps 的帧间隔需求，
     * 同时把风暴压到 20 次/秒以内。
     */
    private static void pushInsetsThroughSystem() {
        long now = android.os.SystemClock.uptimeMillis();
        if (now - sLastPushAt < 50L) return;   // 节流：50ms 内不重复 push
        sLastPushAt = now;
        if (sBarUpdaters.isEmpty()) {
            traceForce("PUSH skip: no bar view yet");
        }
        for (java.util.Map.Entry<View, Method> e : sBarUpdaters.entrySet()) {
            View v = e.getKey();
            if (v == null || !v.isAttachedToWindow()) continue;
            try {
                e.getValue().invoke(v);
            } catch (Throwable ignored) {
            }
        }

        Object provider = sProviderRef == null ? null : sProviderRef.get();
        if (provider != null) {
            try {
                provider.getClass().getMethod("notifyInsetsChanged").invoke(provider);
            } catch (Throwable ignored) {
            }
        }

        Object header = sShadeHeaderRef == null ? null : sShadeHeaderRef.get();
        Object ml = sShadeMotionLayoutRef == null ? null : sShadeMotionLayoutRef.get();
        Object wi = sShadeWindowInsetsRef == null ? null : sShadeWindowInsetsRef.get();
        Method uc = sUpdateConstraints;
        if (header != null && ml != null && wi != null && uc != null) {
            try {
                uc.invoke(header, ml, wi);
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * 已捕获的状态栏 View → 它的 updateSafeInsets()。
     *
     * 桌面和锁屏是两套独立 View，各自都要被推一次；只存一个引用时后 layout 的
     * 那个会把前一个顶掉，表现为「锁屏正常、桌面不内收」或反之。
     */
    private static final java.util.Map<View, Method> sBarUpdaters =
            java.util.Collections.synchronizedMap(
                    new java.util.WeakHashMap<View, Method>());

    /** 不限频的取证（只用于异常事件，正常路径不要调） */
    private static volatile long sGateAt;
    private static volatile boolean sGateOn;

    /** /data/local/tmp/bh_trace 存在才落盘；每 5s 复查一次 */
    private static boolean traceGate() {
        long now = android.os.SystemClock.uptimeMillis();
        if (now - sGateAt > 5000L) {
            sGateAt = now;
            sGateOn = new java.io.File("/data/local/tmp/bh_trace").exists();
        }
        return sGateOn;
    }
    private static void traceForce(String msg) {
        if (!traceGate()) return;
        try {
            java.io.File f = new java.io.File(TRACE_FILE + ".f");
            if (f.length() > 512 * 1024) f.delete();
            java.io.FileWriter w = new java.io.FileWriter(f, true);
            try {
                w.write(android.os.SystemClock.uptimeMillis() + " " + msg + "\n");
            } finally {
                w.close();
            }
        } catch (Throwable ignored) {
        }
    }

    private static volatile int sLastLoggedExtra = -1;

    /* ---------- 抖动取证（临时诊断，验证通过后可删） ---------- */

    private static volatile long sLastTrace = 0L;
    private static volatile int sPreDrawCount = 0;
    private static final String TRACE_FILE =
            "/data/user_de/0/com.android.systemui/originchanger_insets_trace.txt";

    /**
     * 落文件取证。Vector 的模块日志不进系统 logcat（实测 35s 两个 tag 全 0 行），
     * 只能靠文件。SystemUI 对 /data/user_de/0/com.android.systemui/ 有写权限
     * （Guard 计数文件就在这）。限频 12ms，避免 layout/preDraw 热路径 IO 拖帧。
     */
    private static void traceLine(String msg) {
        if (!traceGate()) return;
        long now = android.os.SystemClock.uptimeMillis();
        if (now - sLastTrace < 12L) return;
        sLastTrace = now;
        try {
            java.io.File f = new java.io.File(TRACE_FILE);
            if (f.length() > 256 * 1024) f.delete();
            java.io.FileWriter w = new java.io.FileWriter(f, true);
            try {
                w.write(now + " " + msg + "\n");
            } finally {
                w.close();
            }
        } catch (Throwable ignored) {
        }
    }

    /** 当前帧的额外 inset（px）：随岛过渡进度衰减，岛完全激活时归零（内容外收归位） */
    private static int currentExtraPx() {
        Object p = sProviderRef == null ? null : sProviderRef.get();
        float d = p == null ? Resources.getSystem().getDisplayMetrics().density : densityOf(p);
        return Math.round(d * extraDp() * (1f - sIslandProgress));
    }

    /**
     * 控制中心顶部那条状态栏的内收量（px），独立旋钮。
     *
     * 为什么要单独一个：收起动画的跳变发生在「QS 那条 → 桌面状态栏」交接的
     * 瞬间，只有把两侧拆成两个可独立置零的旋钮，才能用一次实验判定到底是
     * 哪一侧在交接时没内收。默认跟随 extraDp()。
     */
    private static int currentExtraPxQs() {
        Object p = sProviderRef == null ? null : sProviderRef.get();
        float d = p == null ? Resources.getSystem().getDisplayMetrics().density : densityOf(p);
        return Math.round(d * extraDpQs());
    }

    private static volatile long sExtraQsReadAt = 0L;
    private static volatile int sExtraQsDp = -1;

    private static int extraDpQs() {
        long now = android.os.SystemClock.uptimeMillis();
        if (now - sExtraQsReadAt > 2000L) {
            sExtraQsReadAt = now;
            int v = -1;
            try {
                java.io.File f = new java.io.File("/data/local/tmp/bh_extra_qs");
                if (f.exists() && f.length() > 0) {
                    byte[] b = new byte[(int) Math.min(16L, f.length())];
                    java.io.FileInputStream in = new java.io.FileInputStream(f);
                    try {
                        in.read(b);
                    } finally {
                        in.close();
                    }
                    v = Integer.parseInt(new String(b).trim());
                }
            } catch (Throwable ignored) {
            }
            sExtraQsDp = v;
        }
        return sExtraQsDp < 0 ? extraDp() : sExtraQsDp;
    }

    /**
     * 运行时内收量（dp），每 2 秒可从 /data/local/tmp/bh_extra 覆盖，
     * 否则用 EXTRA_DP。用于现场做 A/B（比如设 0 验证"抖动是否由内收引起"），
     * 不必为每个对照值重新编译部署。
     */
    private static volatile long sExtraReadAt = 0L;
    private static volatile int sExtraDpCache = -1;

    private static int extraDp() {
        long now = android.os.SystemClock.uptimeMillis();
        if (now - sExtraReadAt > 2000L) {
            sExtraReadAt = now;
            try {
                java.io.File f = new java.io.File("/data/local/tmp/bh_extra");
                if (f.exists() && f.length() > 0) {
                    byte[] b = new byte[(int) Math.min(16L, f.length())];
                    java.io.FileInputStream in = new java.io.FileInputStream(f);
                    try {
                        in.read(b);
                    } finally {
                        in.close();
                    }
                    sExtraDpCache = Integer.parseInt(new String(b).trim());
                } else {
                    sExtraDpCache = EXTRA_DP;
                }
            } catch (Throwable ignored) {
                sExtraDpCache = EXTRA_DP;
            }
        }
        return sExtraDpCache < 0 ? EXTRA_DP : sExtraDpCache;
    }

    /**
     * 加宽的 Insets 拷贝（内收的**唯一来源**）。
     *
     * ⚠ 2026-11-05 二次改版（重要）：这里曾被降级成 no-op，内收改成对各个
     * View 做 translationX / padding —— 那是「下拉、收回都会横移」的总根源。
     *
     * 系统里状态栏内容左右留白全部出自
     * `StatusBarContentInsetsProviderImpl#getStatusBarContentInsetsForRotation`，
     * 消费方是**三套**（桌面 PhoneStatusBarView、锁屏 VivoKeyguardStatusBarView、
     * 下拉头部 ShadeHeaderController + QS 顶部那条）。只要在 provider 返回值上
     * 叠加同一个 extra，三套拿到的一定是同一个数，动画交接瞬间不存在两套坐标系。
     *
     * 反过来，只要改成对某一个 View 单独横移/加 padding，就必然出现「这套内收了、
     * 那套没内收」，收回动画最后一帧硬跳 8dp —— 这是反复踩了 6 次的坑。
     * **内收只准走这条管线，不许再对单个 View 动手。**
     */
    private static Insets widen(Insets in, XposedInterface.Chain chain,
                                boolean hasCutoutParam, SignalStyler.LogSink sink) {
        int extra = extraPx(chain.getThisObject(),
                hasCutoutParam ? cutoutOf(chain.getArg(2)) : null, sink);
        if (extra <= 0) return in;
        return Insets.of(in.left + extra, in.top, in.right + extra, in.bottom);
    }

    /** 收窄的内容区域拷贝（隐私 chip / 系统 chip 用），保持与内容对齐 */
    private static Rect shrink(Rect r, XposedInterface.Chain chain,
                               SignalStyler.LogSink sink) {
        Rect out = new Rect(r);
        int extra = extraPx(chain.getThisObject(), null, sink);
        out.left += extra;
        out.right -= extra;
        if (out.width() < 0) { // 极端情况下别把区域夹成负
            int c = (out.left + out.right) / 2;
            out.left = c;
            out.right = c;
        }
        return out;
    }

    // ---- 岛检测 / 视图捕获所需的最小封装 ----

    /** cutout 的 boundingRectTop 的 left/right */
    private static int[] cutoutOf(Object cutout) {
        if (cutout instanceof android.view.DisplayCutout) {
            Rect b = ((android.view.DisplayCutout) cutout).getBoundingRectTop();
            if (b != null) return new int[]{b.left, b.right};
        }
        return null;
    }

    private static int extraPx(Object provider, int[] cutoutLR,
                               SignalStyler.LogSink sink) {
        try {
            // 岛过渡进度：1 = 已完全归位（额外 inset 归零）
            if (sIslandProgress >= 0.999f) return 0;

            int extra = Math.round(densityOf(provider) * EXTRA_DP
                    * (1f - sIslandProgress));
            if (extra <= 0) return 0;

            int screenW = screenWidthOf(provider);
            if (screenW <= 0) return extra; // 拿不到屏宽就保守放行

            // 调用方没带 cutout 时从 provider 字段取
            if (cutoutLR == null) {
                Object dc = readField(provider, "mPhoneSbViewDisplayCutout");
                cutoutLR = cutoutOf(dc);
            }
            if (cutoutLR != null
                    && (cutoutLR[1] - cutoutLR[0]) > screenW * ISLAND_RATIO) {
                return 0; // 岛形态挖孔：恢复系统原始位置
            }
            return extra;
        } catch (Throwable t) {
            slowLog(sink, "extraPx: " + t);
            return 0;
        }
    }

    /** 从 policy 直接拿左右内容簇 + 兜底找状态栏根 View（绕开 vivo inset 管线用） */
    private static void captureStatusBarView(Object policy) {
        try {
            View start = asView(readField(policy, "mStartSideContent"));
            View end = asView(readField(policy, "mEndSideContent"));
            // ⚠ 真机 dex 确认：本 ROM 只有 mStartSideContent（左簇），没有
            // mEndSideContent（右簇）——右簇只能推导。推导链：
            //   1) mEndSideContent（其它 ROM 可能有）
            //   2) mStartSideContent 的兄弟里右缘最大的（findRightCluster）
            //   3) 状态栏根最右大子 View（captureClustersFromStatusBar 兜底）
            if (start != null) sStartSideRef = new WeakReference<>(start);
            if (end != null) {
                sEndSideRef = new WeakReference<>(end);
            } else if (start != null) {
                end = findRightCluster(start);
                if (end != null) {
                    sEndSideRef = new WeakReference<>(end);
                } else {
                    // 右簇推导失败：从状态栏根兜底抓左右簇（兜底左簇=contents
                    // 最左大子 View，通常与 policy 左簇等价，覆盖也无妨）
                    View root = findStatusBarRoot(start);
                    if (root == null && policy instanceof View) root = findStatusBarRoot((View) policy);
                    if (root != null) captureClustersFromStatusBar(root);
                    end = (sEndSideRef == null ? null : sEndSideRef.get());
                }
            }

            // 兜底找状态栏根：用于 best-effort updateSafeInsets（清零系统残差 padding）
            View root = null;
            if (start != null) root = findStatusBarRoot(start);
            if (root == null && policy instanceof View) root = findStatusBarRoot((View) policy);
            if (root != null && (sSbViewRef == null || sSbViewRef.get() == null)) {
                sSbViewRef = new WeakReference<>(root);
                try {
                    sUpdateSafeInsets = root.getClass().getDeclaredMethod("updateSafeInsets");
                    sUpdateSafeInsets.setAccessible(true);
                } catch (Throwable ignored) {}
            }
            sLastAppliedExtra = -1;
            Log.i(TAG, "captured clusters: left=" + (sStartSideRef != null && sStartSideRef.get() != null)
                    + " right=" + (sEndSideRef != null && sEndSideRef.get() != null)
                    + " sbRoot=" + (sSbViewRef != null && sSbViewRef.get() != null));
            applyInsetsFrame();
        } catch (Throwable t) {
            Log.w(TAG, "captureStatusBarView failed", t);
        }
    }

    private static View asView(Object o) {
        return o instanceof View ? (View) o : null;
    }

    /**
     * 从左侧内容簇推导右侧内容簇：取父容器里「右缘最大、且不是左簇本身」的那个子 View。
     * 标准状态栏布局里右侧簇（电池/信号图标区）就在左簇右边，右缘最大。
     */
    private static View findRightCluster(View left) {
        try {
            android.view.ViewParent p = left.getParent();
            if (!(p instanceof ViewGroup)) return null;
            ViewGroup vg = (ViewGroup) p;
            int leftRight = left.getRight();
            View best = null;
            int bestRight = Integer.MIN_VALUE;
            for (int i = 0; i < vg.getChildCount(); i++) {
                View c = vg.getChildAt(i);
                if (c == null || c == left || c.getWidth() <= 0) continue;
                int r = c.getRight();
                if (r > bestRight && r > leftRight) {
                    bestRight = r;
                    best = c;
                }
            }
            return best;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 依次尝试多个资源 id 名，返回第一个存在的（0 = 都不存在） */
    private static int idOf(View v, String pkg, String... names) {
        try {
            Resources r = v.getResources();
            for (String n : names) {
                int id = r.getIdentifier(n, "id", pkg);
                if (id != 0) return id;
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }

    /** 向上找状态栏根 View（类名含 StatusBarView / StatusBar 即可，兼容 vivo 子类） */
    private static View findStatusBarRoot(View v) {
        View cur = v;
        for (int i = 0; i < 40 && cur != null; i++) {
            String n = cur.getClass().getName();
            if (n.contains("StatusBarView") || n.contains("StatusBar")) {
                return cur;
            }
            android.view.ViewParent p = cur.getParent();
            cur = (p instanceof View) ? (View) p : null;
        }
        return null;
    }

    /**
     * 捕获左右内容簇：优先按布局 id（AOSP/vivo 通用）
     *   status_bar_start_side_content（左簇）、status_bar_end_side_content（右簇）。
     * id 找不到时退化为「内容行里最左/最右大子 View」。
     */
    private static void captureClustersFromStatusBar(View sb) {
        try {
            View start = null, end = null;
            Context ctx = sb.getContext();
            String pkg = ctx.getPackageName();
            // 桌面状态栏用 _content，锁屏（vivo_keyguard_status_bar.xml）用 _container
            // —— 两套布局 id 不同，必须都试，否则锁屏永远抓不到簇、内收不生效。
            int idStart = idOf(sb, pkg, "status_bar_start_side_content",
                    "status_bar_start_side_container");
            int idEnd = idOf(sb, pkg, "status_bar_end_side_content",
                    "status_bar_end_side_container");
            if (idStart != 0) start = sb.findViewById(idStart);
            if (idEnd != 0) end = sb.findViewById(idEnd);

            // 兜底：id 缺失时逐层下钻到 content 行，按类名含 "contents" 命中
            if (start == null || end == null) {
                View row = sb;
                for (int d = 0; d < 8 && row instanceof ViewGroup; d++) {
                    ViewGroup vg = (ViewGroup) row;
                    View hit = null;
                    for (int i = 0; i < vg.getChildCount(); i++) {
                        View ch = vg.getChildAt(i);
                        if (ch == null) continue;
                        String n = ch.getClass().getName().toLowerCase();
                        if (n.contains("contents") || n.contains("statusbarcontents")) {
                            hit = ch;
                            break;
                        }
                    }
                    if (hit != null) { row = hit; break; }
                    if (vg.getChildCount() <= 4) break;
                    View nxt = null;
                    for (int i = 0; i < vg.getChildCount(); i++) {
                        if (vg.getChildAt(i) instanceof ViewGroup) { nxt = vg.getChildAt(i); break; }
                    }
                    if (nxt == null) break;
                    row = nxt;
                }
                if (row instanceof ViewGroup) {
                    ViewGroup vg = (ViewGroup) row;
                    View left = null, right = null;
                    int leftX = Integer.MAX_VALUE, rightX = Integer.MIN_VALUE;
                    for (int i = 0; i < vg.getChildCount(); i++) {
                        View ch = vg.getChildAt(i);
                        if (ch == null || ch.getWidth() <= 0) continue;
                        int cx = ch.getLeft();
                        if (cx < leftX) { leftX = cx; left = ch; }
                        if (cx > rightX) { rightX = cx; right = ch; }
                    }
                    if (start == null) start = left;
                    if (end == null) end = right;
                }
            }

            if (start != null) sStartSideRef = new WeakReference<>(start);
            if (end != null) sEndSideRef = new WeakReference<>(end);
            if (start != null && end != null) {
                sClusters.put(sb, new View[]{start, end});
                refreshSnapshot();
            }
            // ⚠ 2026-11-10 v13j：日志限频 —— 风暴期每秒 160+ 次调用，
            // 每条都打 logcat（ratelimit 丢弃 73 行/秒）+ 落 trace 文件（IO），
            // 放大了风暴伤害。只在值变化时打。
            long capNow = android.os.SystemClock.uptimeMillis();
            if (capNow - sLastClusterLog > 5000L) {
                sLastClusterLog = capNow;
                traceLine("clusters " + sb.getClass().getSimpleName()
                        + " l=" + (start != null) + " r=" + (end != null)
                        + " n=" + sClusters.size());
                Log.i(TAG, "captured clusters: left=" + (sStartSideRef != null && sStartSideRef.get() != null)
                        + " right=" + (sEndSideRef != null && sEndSideRef.get() != null)
                        + " sbRoot=" + (sSbViewRef != null && sSbViewRef.get() != null));
            }
        } catch (Throwable ignored) {}
    }

    /** captureClustersFromStatusBar 日志限频（v13j） */
    private static volatile long sLastClusterLog;

    /** 系统岛动画操作的两侧内容 View（仅用于取证：确认系统是否在做 200px 横移） */
    private static volatile WeakReference<View> sStartSideRef;
    private static volatile WeakReference<View> sEndSideRef;

    /**
     * 每个状态栏 View → [左簇, 右簇]。
     *
     * ⚠ 必须按状态栏 View 分开存：桌面 PhoneStatusBarView 和锁屏
     * VivoKeyguardStatusBarView 是**两个同时存在的 View**，各有自己的 layout；
     * 只存一对引用时后 layout 的那个会把前一个覆盖掉，表现为「锁屏解完锁桌面内收没了」
     * 或反之。WeakHashMap 保证 View 被回收时自动清理。
     */
    private static final java.util.Map<View, View[]> sClusters =
            java.util.Collections.synchronizedMap(
                    new java.util.WeakHashMap<View, View[]>());

    /** 内收已改走系统 inset 管线；此入口只负责把历史残留清零（幂等） */
    private static void applyAllTranslation(int px) {
        applyLayoutInset(0);
    }

    /**
     * 三套状态栏的「承载行」容器登记表。
     *
     * 这是内收的唯一实现方式：**给承载左右两侧的那条横排容器加水平 padding**。
     *
     * 为什么必须是这三个容器（都是 XML 里实际存在的 LinearLayout，查证过布局）：
     *   桌面 status_bar.xml        → id/status_bar_contents（本来就用
     *                                paddingStart/End=@dimen/vivo_status_bar_padding_*
     *                                做系统留白，加 padding 必然生效）
     *   锁屏 vivo_keyguard_status_bar.xml → 同名 id/status_bar_contents
     *   控制中心 vivo_qs_status_container.xml → id/first_line_qs_status_icon
     *                                和 id/second_line_qs_status_icon（两条 match_parent 的
     *                                LinearLayout，电池在 system_icon_area 里，加水平
     *                                padding 后整行左右同时内缩）
     *
     * 为什么不用 translationX（前几版的做法，全部失败）：
     *   shade 展开/收回是 vivo 用**属性动画**在动这些 View 的 translation，动画走
     *   Choreographer 的 ANIMATION 回调、**不触发 layout**。我们写 translationX
     *   等于和系统抢同一个属性：动画期间我们的值被顶掉（画面不动），动画结束系统
     *   写最终值，我们的内收才「补」上去 → 实机就是电池栏向左硬跳 8dp。
     *   padding 是布局属性，动画怎么移动容器，内容相对它的内收永远在。
     */
    private static final java.util.List<WeakReference<View>> sRows =
            new java.util.concurrent.CopyOnWriteArrayList<>();

    /** 解析并登记状态栏的承载行（桌面/锁屏都叫 status_bar_contents） */
    private static void registerRow(View sb) {
        if (sb == null) return;
        try {
            int id = sb.getResources().getIdentifier(
                    "status_bar_contents", "id", "com.android.systemui");
            if (id == 0) return;
            View row = sb.findViewById(id);
            if (row == null) return;
            for (WeakReference<View> r : sRows) {
                if (r.get() == row) return;
            }
            sRows.add(new WeakReference<>(row));
            traceForce("ROW " + row.getClass().getSimpleName()
                    + " padL=" + row.getPaddingLeft() + " padR=" + row.getPaddingRight());
        } catch (Throwable ignored) {
        }
    }

    /** 控制中心那两行（0=第一行 1=第二行），带缓存 */
    private static final java.lang.ref.WeakReference[] sQsRowRef =
            new java.lang.ref.WeakReference[2];

    private static View qsLine(int i) {
        View qs = sQsRef == null ? null : sQsRef.get();
        if (qs == null) return null;
        View cached = sQsRowRef[i] == null ? null : (View) sQsRowRef[i].get();
        if (cached != null && cached.isAttachedToWindow()) return cached;
        View v = qsFind(qs, i == 0 ? "first_line_qs_status_icon"
                : "second_line_qs_status_icon");
        sQsRowRef[i] = v == null ? null : new java.lang.ref.WeakReference<>(v);
        if (v != null) traceForce("QSROW" + i + " " + v.getClass().getSimpleName());
        return v;
    }

    /**
     * 清零历史残留：把承载行的 padding 复位到原始值、把内容簇的 translationX 归零。
     *
     * ⚠ 2026-11-05 三次定案：内收真正生效的地方是 `widen()` —— provider 的
     * insets 被加宽后，由系统自己 setPadding / relayout。本方法**不再施加任何
     * 内收量**，只做「把之前几版写进去的残留擦掉」，防止 padding 与 inset 双重
     * 叠加成 16dp。
     *
     * 之前两版（padding 版 / translationX 版）都失败，原因同一个：
     * 只给某一套状态栏加偏移，另一套（下拉头部、QS 顶部）没加，
     * 动画交接瞬间两套坐标系差 8dp。**内收只能整条管线统一，不许单点动手。**
     */
    private static void applyLayoutInset(int px) {
        for (WeakReference<View> r : sRows) {
            View c = r.get();
            if (c == null) {
                sRows.remove(r);
                continue;
            }
            padH(c, 0);   // 复位 padding（幂等，值没变时直接 return）
        }
        padH(qsLine(0), 0);
        padH(qsLine(1), 0);
        // ⚠ 不碰 translationX：那是 vivo 自己动画用的属性，清零会冻住过渡动画。
        // 上一版留下的 translation 在 SystemUI 重启后随 View 重建自然消失。
    }

    /** 给某个承载行加水平内收（叠加原始 padding，幂等） */
    private static void padH(View c, int px) {
        if (c == null || !c.isAttachedToWindow()) return;
        int[] orig = sOrigPad.get(c);
        if (orig == null) {
            orig = new int[]{c.getPaddingLeft(), c.getPaddingRight()};
            sOrigPad.put(c, orig);
        }
        final int wl = orig[0] + px;
        final int wr = orig[1] + px;
        // 值相同必须提前返回：View.setPadding 无条件 requestLayout，
        // preDraw 里每帧调一次会把整棵状态栏拖进无限重排。
        if (c.getPaddingLeft() == wl && c.getPaddingRight() == wr) return;
        try {
            c.setPadding(wl, c.getPaddingTop(), wr, c.getPaddingBottom());
            traceForce("PAD px=" + px + " l=" + wl + " r=" + wr
                    + " on=" + c.getClass().getSimpleName() + " id=" + c.getId());
        } catch (Throwable ignored) {
        }
    }

    private static View findByClass(View v, String cls) {
        if (v == null) return null;
        if (v.getClass().getName().equals(cls)) return v;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                View r = findByClass(g.getChildAt(i), cls);
                if (r != null) return r;
            }
        }
        return null;
    }

    /** 复用系统自己的插值器（policy.mBatteryInterpolator : PathInterpolator） */
    private static TimeInterpolator islandInterpolator(Object policy) {
        try {
            Object o = readField(policy, "mBatteryInterpolator");
            if (o instanceof TimeInterpolator) return (TimeInterpolator) o;
        } catch (Throwable ignored) {}
        return new DecelerateInterpolator(1.4f);
    }

    private static int screenWidthOf(Object provider) {
        try {
            Object c = readField(provider, "context");
            if (c instanceof android.content.Context) {
                Point p = new Point();
                ((android.content.Context) c).getDisplay().getRealSize(p);
                return p.x;
            }
        } catch (Throwable ignore) { }
        return 0;
    }

    private static float densityOf(Object provider) {
        try {
            Object c = readField(provider, "context");
            if (c instanceof android.content.Context) {
                return ((android.content.Context) c).getResources()
                        .getDisplayMetrics().density;
            }
        } catch (Throwable ignore) { }
        return Resources.getSystem().getDisplayMetrics().density;
    }

    /** readField 的反射字段缓存（类名#字段名 → Field）。
     *  ⚠ 2026-11-10：densityOf/extraPx 在岛动画期间被 applyInsetsFrame 以
     *  16ms/帧调用，每次 getDeclaredField 遍历继承链是纯浪费。与
     *  BatteryRenderer.FIELDS / SignalStyler 同款缓存模式：命中即返回，
     *  MISSING 集防止反复遍历失败。 */
    private static final java.util.concurrent.ConcurrentHashMap<String, java.lang.reflect.Field> REFLECT_FIELDS =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.Set<String> REFLECT_MISSING =
            java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<String, Boolean>());

    private static Object readField(Object o, String name) throws Exception {
        Class<?> c = o.getClass();
        String key = c.getName() + '#' + name;
        java.lang.reflect.Field f = REFLECT_FIELDS.get(key);
        if (f != null) return f.get(o);
        if (REFLECT_MISSING.contains(key)) return null;
        while (c != null) {
            try {
                f = c.getDeclaredField(name);
                f.setAccessible(true);
                REFLECT_FIELDS.put(key, f);
                return f.get(o);
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            }
        }
        REFLECT_MISSING.add(key);
        return null;
    }

    /** 异常日志限频，别在布局热路径刷屏 */
    private static volatile long sLastLog = 0;
    private static void slowLog(SignalStyler.LogSink sink, String msg) {
        if (sink == null) return;
        long now = android.os.SystemClock.uptimeMillis();
        if (now - sLastLog > 5000) {
            sLastLog = now;
            sink.log(Log.WARN, TAG, msg);
        }
    }
}

package com.android.originchanger;

import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.util.Log;
import android.view.View;
import android.view.ViewParent;
import android.view.ViewGroup;
import android.widget.ImageView;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

import io.github.libxposed.api.XposedInterface;

/**
 * 信号图标定制（集成自「有5G无箭头」模块）。
 *
 * 原模块基于 OS6，hook 的是 setLevel(int, boolean)。
 * OS7 上签名变为 setLevel(int, boolean, boolean)，这里做了适配：
 * 先尝试三参数，失败再退回两参数。
 *
 * 逻辑：
 *   1. hook VivoMobileSignal.setLevel，拿到 ImageView 实例与信号等级
 *   2. 记录到 LEVELS（IdentityHashMap）
 *   3. 找到 ModernStatusBarMobileView 祖先，确认在状态栏/锁屏上
 *   4. 用 StackedBarsDrawable 替换 Drawable（双卡时合成上下两排）
 *   5. 把上下箭头类子 View 收起（alpha=0、宽高=0）
 *
 * 颜色（黑/白）由 StatusBarColor 在「系统把主题图设进 ImageView 的那一刻」
 * 采样，见 installIconGuard()。draw() 里不再做任何探测。
 */
final class SignalStyler {

    private static final String TAG = "OriginChanger";

    private static final String CLS_SIGNAL = "com.vivo.systemui.statusbar.network.VivoMobileSignal";
    private static final String CLS_ANIM_IV = "com.android.systemui.statusbar.AnimatedImageView";

    /**
     * ⚠ 2026-11-10 v13q/v14/v18.2：离屏自愈总开关 —— v18.2 保持关闭。
     * v14 实测：离屏自愈（resetStrayViaVivo）每 5s 清一次 tx，但 vivo 的
     * 让位状态机认为岛还在，每次 reset 后 800ms 又重推（拉锯）。
     * v18 分确定位：布局破坏元凶是 IconSpacing 的间距累加，与自愈无关；
     * v18.2 恢复 SignalStyler 样式接管时**不恢复自愈** —— 样式组件
     * 只画 drawable，不写 translationX / 不碰布局，不与 vivo 竞争。
     * 若后续确认 vivo 让位只推不回，再单独设计「只读真值 + 状态机复位」
     * 方案，不复用打地鼠式的 tx 清零。
     */
    private static final boolean ISLAND_SELFHEAL_ENABLED = false;

    /** 离屏自愈冷却：距上次 reset 至少 5s（v14，防 400ms 打地鼠） */
    private static volatile long sLastSelfHealAt;
    /** ⚠ 2026-11-16 CPU 优化：REASSERT 稳态遥测 30s 限频 */
    private static volatile long sLastReassertLogAt;

    /**
     * ⚠ 2026-11-10 v18.3/v18.4：wifi 接管总开关 —— v18.4 恢复启用（强制模块扇形）。
     * v18.3 曾整体关闭（实测 wifi 由 vivo 原生绘制稳定），但用户要求
     * **不准使用原生 wifi，必须模块扇形**。v18.4 恢复接管，并把
     * installWifiDrawableGuard 从「先放行原生再换扇形」改成
     * 「参数劫持」：vivo 的 setImageDrawable(原生) 直接在 hook 里被
     * 替换成扇形，原生 drawable 一帧都不会落进 ImageView ——
     * 这才是根治乱飞（guard 与 vivo 高频重设交替）的正确姿势。
     */
    private static final boolean WIFI_TAKEOVER_ENABLED = true;

    /**
     * 2026-11-04 内存审计：以下容器**一律用弱键**。
     * SystemUI 在锁屏/桌面切换、旋转、主题切换、下拉面板重建时会反复新建
     * 整棵状态栏 View 树；IdentityHashMap 的强键会把旧树连同 Context /
     * Drawable / 父链钉在堆上，长时间运行单调增长。
     * ⚠ WeakHashMap 的 value 绝不能反向强引用 key（会形成 value→parent→key
     * 的强链，弱键失效）—— 原 WIFI_ICONS 的 value 是 ImageView，已整个删除。
     */
    private static final Map<View, Integer> LEVELS = new java.util.WeakHashMap<>();
    /** 记录被收起前的原始 LayoutParams，便于恢复 */
    private static final Map<View, int[]> ORIG_LP = new java.util.WeakHashMap<>();
    /** 被整块收起的容器（双卡时第二张卡）：容器 -> 原始宽高 */
    private static final Map<View, int[]> SUPPRESSED = new java.util.WeakHashMap<>();
    /** 我们接管过的 ImageView -> 我们创建的 drawable，系统换图后据此立刻换回 */
    private static final Map<ImageView, StackedBarsDrawable> OWNED = new java.util.WeakHashMap<>();

    /** 防止 setImageDrawable 守卫 hook 递归 */
    private static final ThreadLocal<Boolean> IN_GUARD = new ThreadLocal<>();

    private static LogSink sinkRef;

    private SignalStyler() {}

    static void install(XposedInterface xposed, ClassLoader cl, LogSink sink) {
        // ⚠⚠ 2026-11-10 v18.2：SignalStyler 恢复启用（样式组件）。
        //
        // v17/v18 二分结论：布局破坏（信号/wifi 出屏）的元凶是
        // IconSpacing（BH-Gap）—— 它 hook StatusIconContainer.onMeasure
        // 每帧改 mIconSpacing/paddingEnd，资源 fallback 路径每帧累加
        // 导致间距无限膨胀，vivo 从右往左排图标把信号/wifi 挤出屏幕。
        // v18.1 禁 IconSpacing 后布局恢复。
        //
        // 本类（SignalStyler）只接管信号条 drawable + wifi 扇形 + 颜色，
        // 不碰 mIconSpacing / paddingEnd 布局属性。v18.2 恢复启用，
        // 但离屏自愈（ISLAND_SELFHEAL_ENABLED）保持 false —— 自愈会
        // 写 translationX，与 vivo 布局竞争（v13~v16 教训）。
        sinkRef = sink;

        // 1) 等级来源
        boolean ok = tryHook(xposed, cl, sink, true);
        if (!ok) {
            // OS6 回退: setLevel(int, boolean)
            ok = tryHook(xposed, cl, sink, false);
        }
        if (!ok) sink.log(Log.WARN, TAG, "signal hook failed on both signatures");

        // 2) 颜色守卫：系统每次换图标资源都在这里被截住
        installIconGuard(xposed, cl, sink);

        // 3) 网络类型图标（mobile_type）：记录 5G/4G/5GA 真值，并把 vivo 那张收起来
        installTypeIconHook(xposed, cl, sink);

        // 4) 网络状态变化时重画（Wi-Fi 开关 / 制式切换）
        NetState.addListener(new NetState.Listener() {
            @Override
            public void onNetStateChanged() {
                if (sinkRef == null) return;   // 防 Listener 早于 install 完成触发
                try {
                    refresh(sinkRef);
                } catch (Throwable t) {
                    sinkRef.log(Log.WARN, TAG, "net refresh failed: " + t);
                }
            }
        });

        // 5) 系统真值色：DarkIconDispatcherImpl.applyDark 广播的 mIconTint
        StatusBarColor.installSystemTintHook(xposed, cl);

        // 6) 锁屏兜底：注册所有 ModernStatusBarMobileView 实例并在 attach 时触发
        //    刷新，保证锁屏状态栏的双卡压制不依赖 setLevel 是否到达锁屏副本
        installMobileRegistry(xposed, cl, sink);

        // 7) wifi 槽位守卫与 drawable 守卫、重申链
        //    ⚠ 2026-11-10 v18.3：WIFI_TAKEOVER_ENABLED=false 时整体跳过 ——
        //    wifi 接管与 vivo 原生绘制拉锯（连拍实锤 1.6s 交替乱飞）。
        //    关掉后 wifi 由 vivo 原生稳定绘制，信号样式不受影响。
        if (WIFI_TAKEOVER_ENABLED) {
            // 7) wifi 槽位守卫：Wi-Fi 图标改由我们画进信号宿主后，vivo 的 wifi 视图
            //    两态都必须让出布局。关 Wi-Fi 时 vivo 反复设 INVISIBLE + alpha=0，
            //    开 Wi-Fi 时又设回 VISIBLE 占 71px —— 统一从源头拦成 GONE。
            // 8) wifi drawable 守卫：vivo 在 Wi-Fi 关→开、锁屏/桌面切换、视图重建时
            //    会把 wifi_signal 的 drawable 换回主题包原生位图（真机：52x39 矢量
            //    闪回 64x45 发虚位图，且一旦闪回就不再恢复 —— REASSERT 轮询在 host
            //    detach 后可能停掉）。从 setImageDrawable 源头即时纠正，覆盖所有副本。
            installWifiDrawableGuard(xposed, sink);
            installWifiResourceGuard(xposed, sink);

            // 9) 独立的 wifi 重申链：不依赖 groups / host attach，开机起就常驻。
            //    锁屏副本首次装配时 vivo 可能根本不经过 setImageDrawable 的守卫
            //    （v6_kg_on 实测），这条链负责把「新出现但没被 hook 拦到」的
            //    wifi_signal 实例补齐。
            ensureWifiSweep();
        }
    }

    /**
     * ⚠⚠ 2026-11-16 恢复 WIFI_SWEEP 链（v28 停用是错的，道歉级 bug）。
     * v28 优化时误以为 WIFI_TAKEOVER_ENABLED=false（被旧注释误导），把本链整个停掉。
     * 实际第 69 行：WIFI_TAKEOVER_ENABLED = **true**。
     * 本链是 wifi 扇形接管的**兜底**：guard 只在 vivo 调 setImageDrawable 时劫持，
     * 若 SystemUI 启动早期 vivo 在 guard 装好之前就设了原生图，就永远没人替换
     * → 槽位显示 vivo 原生扇形（位置不受 WIFI_DX 控制、knob 无效、
     *   偶发「wifi 和信号贴一起」—— v28 停机后用户实测复现）。
     * reassertWifiGlyphs 就是干这个的：每 800ms 扫一次，把原生图补成我们的。
     * 开销：仅 wifi 态 + 窗口树扫描，属必要工作而非空转。
     */
    private static final Runnable WIFI_SWEEP = new Runnable() {
        @Override
        public void run() {
            if (Safety.tripped()) {
                synchronized (SWEEP_LOCK) { sweepScheduled = false; }
                return;
            }
            View r = rootRef();
            if (r == null || !r.isAttachedToWindow()) {
                synchronized (SWEEP_LOCK) { sweepScheduled = false; }
                return;
            }
            try {
                if (!Safety.tripped()) {
                    // ⚠ 2026-11-16 v37b：扫全部 root（桌面+锁屏各一棵），
                    // 只扫一个会漏掉锁屏副本（原生扇形不被替换）。
                    for (View rr : allRoots()) {
                        reassertWifiGlyphs(rr);
                    }
                }
            } catch (Throwable ignored) {
            }
            MAIN.postDelayed(this, 800);
        }
    };
    private static final Object SWEEP_LOCK = new Object();
    private static volatile boolean sweepScheduled = false;

    private static void ensureWifiSweep() {
        synchronized (SWEEP_LOCK) {
            if (sweepScheduled) return;
            sweepScheduled = true;
        }
        MAIN.removeCallbacks(WIFI_SWEEP);
        MAIN.postDelayed(WIFI_SWEEP, 400);
    }

    /**
     * 从窗口树现场找出所有状态栏 wifi_signal 图标，把被 vivo 换回原生的补成
     * 我们的矢量扇形。锁屏副本、重建后的新实例都在这里被覆盖到。
     */
    private static void reassertWifiGlyphs(View root) {
        // ⚠ 2026-11-10 岛激活期间跳过：与 manageWifiSlot 同一策略。
        // 岛动画会移动/隐藏 wifi 槽位并重建视图，此时装图会被覆盖/竞争，
        // 岛结束后下一轮（800ms）自然补上。
        // ⚠ 2026-11-10 v18.3：WIFI_TAKEOVER_ENABLED=false 时跳过，
        // wifi 由 vivo 原生稳定绘制（接管与原生拉锯=乱飞，连拍实锤）。
        if (!WIFI_TAKEOVER_ENABLED) return;
        if (root == null || !NetState.wifiOn() || StatusBarInsets.islandActive) return;
        List<View> combos = new ArrayList<>();
        collectDescendants(root, "ModernStatusBarWifiView", 0, combos);
        for (View combo : combos) {
            for (ImageView iv : wifiIcons(combo)) {
                if (!isWifiSignalIcon(iv)) continue;
                // ⚠ 2026-11-16 v38b：放宽父链裁剪。扇形左移（WIFI_DX=-8）
                // 后墨迹出界，父容器 clipChildren=true 会切掉左边。
                unclipWifiIcon(iv);
                Drawable cur = iv.getDrawable();
                if (cur instanceof StackedBarsDrawable
                        && ((StackedBarsDrawable) cur).isWifiOnly()) continue;
                IN_GUARD.set(Boolean.TRUE);
                try {
                    StackedBarsDrawable d = StackedBarsDrawable.wifiOnly();
                    // 继承系统刚设好的强度等级：系统换图时是先 setImageDrawable(新图)
                    // 再 setImageLevel(level)，我们在 800ms 轮询里把图换掉，若不继承
                    // 等级就会被重置成默认 4（永远满格）。
                    if (cur != null) d.setWifiLevel(cur.getLevel());
                    d.setColor(StatusBarColor.resolve(iv));
                    iv.setImageDrawable(d);
                    WIFI_OWNED.put(iv, "WIFI");
                    if (WIFI_TREE_DBG.getAndIncrement() < 2) {
                        try {
                            StringBuilder sb = new StringBuilder("wifi glyph tree:");
                            View node = iv;
                            for (int lvl = 0; lvl < 7 && node != null; lvl++) {
                                sb.append(" | ").append(lvl).append("=").append(node.getClass().getName())
                                        .append("[l=").append(node.getLeft()).append(" t=").append(node.getTop())
                                        .append(" w=").append(node.getWidth()).append(" h=").append(node.getHeight())
                                        .append("]");
                                android.view.ViewParent vp = node.getParent();
                                if (!(vp instanceof View)) break;
                                View par = (View) vp;
                                if (par instanceof android.view.ViewGroup) {
                                    android.view.ViewGroup vg = (android.view.ViewGroup) par;
                                    sb.append(" {siblings:");
                                    for (int i = 0; i < vg.getChildCount() && i < 10; i++) {
                                        View ch = vg.getChildAt(i);
                                        sb.append(" ").append(ch.getClass().getSimpleName())
                                                .append("[").append(ch.getLeft()).append(",").append(ch.getTop())
                                                .append(",").append(ch.getWidth()).append("x").append(ch.getHeight())
                                                .append(ch.getVisibility() == View.VISIBLE ? "" : ",GONE").append("]");
                                    }
                                    sb.append("}");
                                }
                                node = par;
                            }
                            if (sinkRef != null) sinkRef.log(Log.INFO, TAG, sb.toString());
                        } catch (Throwable ignored) {}
                    }
                } catch (Throwable ignored) {
                } finally {
                    IN_GUARD.set(Boolean.FALSE);
                }
            }
        }
    }

    /**
     * ⚠ 2026-11-16 v38b：放宽 wifi 图标父链的裁剪，让左移后的扇形完整显示。
     * 死代码 installWifiGlyph 里加过但没生效（那条路 v18.6 起无人调用），
     * 两个活路径（reassertWifiGlyphs / drawable guard）反而都没放宽。
     * 与 applyStack 里信号宿主的放宽同款：只关裁剪、不碰布局。
     */
    private static void unclipWifiIcon(ImageView icon) {
        try {
            ViewParent p = icon.getParent();
            // ⚠ 2026-11-21：深度 4→8 层 + clipToOutline。QS 副本/锁屏副本
            // 层级更深，4 层不够（录屏实锤：控制中心稳态 wifi 块 57px vs
            // 桌面 65px，差 8px = WIFI_DX 左移被深层容器裁掉）。
            for (int i = 0; i < 8 && p instanceof ViewGroup; i++) {
                ViewGroup vg = (ViewGroup) p;
                if (vg.getClipChildren()) vg.setClipChildren(false);
                if (vg.getClipToPadding()) vg.setClipToPadding(false);
                if (vg.getClipToOutline()) vg.setClipToOutline(false);
                p = vg.getParent();
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * 网络制式真值来源。
     *
     * MobileIconBinder 更新移动信号视图时会执行
     *     networkTypeView.setImageResource(state.dataTypeId)
     *     networkTypeView.setVisibility(state.dataTypeViewVisibility)
     * 这里的 networkTypeView 就是 @id/mobile_type（5G/4G/5GA 图标）。
     *
     * 我们按 id 认出它，把资源 id 换成文字（NetState），然后把这张**原生图收起来**——
     * 因为 vivo 把它放在条形左边，而 iOS 的 5G 在条形右边（Wi-Fi 图标的位置）。
     * 显示时机（何时该显示）仍以 vivo 的 visibility 为准。
     */
    private static void installTypeIconHook(XposedInterface xposed, ClassLoader cl, LogSink sink) {
        try {
            Method m = ImageView.class.getDeclaredMethod("setImageResource", int.class);
            xposed.hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object self = chain.getThisObject();
                    Object arg = chain.getArg(0);

                    Object result = chain.proceed();

                    if (self instanceof ImageView && arg instanceof Integer) {
                        ImageView iv = (ImageView) self;
                        if (NetState.isMobileTypeId(iv.getId())) {
                            try {
                                NetState.onTypeIcon(iv, (Integer) arg);
                            } catch (Throwable t) {
                                Safety.fail("type-icon", t);
                            }
                        }
                    }
                    return result;
                }
            });
            sink.log(Log.INFO, TAG, "hooked ImageView.setImageResource (network type)");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "type icon hook skip: " + t);
        }
    }

    private static boolean tryHook(XposedInterface xposed, ClassLoader cl,
                                   LogSink sink, boolean threeArgs) {
        try {
            Class<?> cls = Class.forName(CLS_SIGNAL, false, cl);
            Method m = threeArgs
                    ? cls.getDeclaredMethod("setLevel", int.class, boolean.class, boolean.class)
                    : cls.getDeclaredMethod("setLevel", int.class, boolean.class);

            xposed.hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object result = chain.proceed();
                    try {
                        Object self = chain.getThisObject();
                        Object lv = chain.getArg(0);
                        if (self instanceof ImageView && lv instanceof Integer) {
                            onLevel((ImageView) self, (Integer) lv, sink);
                        }
                    } catch (Throwable t) {
                        Safety.fail("signal-level", t);
                    }
                    return result;
                }
            });
            sink.log(Log.INFO, TAG, "hooked " + CLS_SIGNAL + ".setLevel("
                    + (threeArgs ? "int,boolean,boolean" : "int,boolean") + ")");
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 颜色守卫。
     *
     * 取证结论：VivoMobileSignal 的黑/白不是 tint，而是 setLevel() →
     * setImageResourceForTheme()/setImageResource() 换一张**按当前主题解析的资源图**。
     * 我们替换掉 drawable 后，系统下一次换图会把我们的图标顶掉，而且那一刻
     * 正是「当前主题色」唯一的真值。
     *
     * 所以在 AnimatedImageView.setImageDrawable 上挂一道守卫：
     *   · 系统要设进来的是普通图标 → 采它的真实绘制色
     *   · 该 view 由我们接管 → 立刻把我们的 drawable 换回去，并使用新颜色
     * 于是无论系统走 setImageResource 还是 setImageResourceForTheme，
     * 图标都不会掉回系统样式，颜色也始终跟手。
     */
    private static void installIconGuard(XposedInterface xposed, ClassLoader cl, LogSink sink) {
        try {
            Class<?> cls = Class.forName(CLS_ANIM_IV, false, cl);
            Method m = cls.getDeclaredMethod("setImageDrawable", Drawable.class);

            xposed.hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object self = chain.getThisObject();
                    Object arg = chain.getArg(0);

                    if (!(self instanceof ImageView) || Safety.tripped()
                            || Boolean.TRUE.equals(IN_GUARD.get())) {
                        return chain.proceed();
                    }

                    ImageView iv = (ImageView) self;
                    Drawable incoming = (arg instanceof Drawable) ? (Drawable) arg : null;

                    // 系统图 → 先让它落地，再采真实颜色（此时 ImageView 的 tint 已就位）
                    Object result = chain.proceed();

                    if (incoming == null || incoming instanceof StackedBarsDrawable) {
                        return result;
                    }

                    int c = StatusBarColor.resolve(iv);

                    StackedBarsDrawable ours = OWNED.get(iv);
                    if (ours != null) {
                        if (c != 0) ours.setColor(c);
                        IN_GUARD.set(Boolean.TRUE);
                        try {
                            iv.setImageDrawable(ours);
                        } catch (Throwable ignored) {
                        } finally {
                            IN_GUARD.set(Boolean.FALSE);
                        }
                    }
                    return result;
                }
            });
            sink.log(Log.INFO, TAG, "hooked " + CLS_ANIM_IV + ".setImageDrawable (color guard)");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "icon guard hook skip: " + t);
        }
    }

    /** ⚠ 2026-11-16 CPU 优化：HEAL-ALL 遍历降频（2.4s 一次） */
    private static volatile long sLastHealAllAt;
    /** ⚠ 2026-11-16 CPU 优化：pruneStale 遍历降频（2.4s 一次） */
    private static volatile long sLastPruneAt;

    private static void pruneStale() {
        // ⚠ 2026-11-16 CPU 优化：weak 表本身靠 GC 回收，遍历只用于
        // 提前清掉「已 detach 但仍被 vivo 持有」的 View。降到 2.4s 一次，
        // 不差这点回收延迟，省掉每 800ms 一次 new ArrayList + 6 表遍历。
        long now = android.os.SystemClock.uptimeMillis();
        if (now - sLastPruneAt < 2400L) return;
        sLastPruneAt = now;
        prune(LEVELS);
        prune(OWNED);
        prune(WIFI_OWNED);
        prune(WIFI_ORIG_VIS);
        prune(WIFI_ORIG_ALPHA);
        prune(WIFI_TAKEOVER);
    }

    private static void prune(java.util.Map<?, ?> m) {
        if (m.isEmpty()) return;
        for (Object o : new ArrayList<>(m.keySet())) {
            if (!(o instanceof View)) continue;
            View v = (View) o;
            if (!v.isAttachedToWindow() || v.getWindowToken() == null) m.remove(o);
        }
    }

    private static void onLevel(ImageView iv, int level, LogSink sink) {
        NetState.ensureStarted(iv.getContext());
        synchronized (LEVELS) {
            LEVELS.put(iv, level);
            refresh(sink);
        }
    }

    private static void refresh(LogSink sink) {
        if (Safety.tripped()) return;
        Map<View, List<View>> groups = new IdentityHashMap<>();

        for (View v : new ArrayList<>(LEVELS.keySet())) {
            if (!v.isAttachedToWindow()) {
                LEVELS.remove(v);
                OWNED.remove(v);
                continue;
            }

            // 必须属于 ModernStatusBarMobileView
            View mobile = findAncestor(v, "ModernStatusBarMobileView", 6);
            if (mobile == null) continue;

            // 必须在状态栏或锁屏状态栏内
            View root = v.getRootView();
            if (root == null) continue;
            boolean inStatusBar = root.getClass().getName().contains("StatusBarWindowView");
            boolean inKeyguard = findAncestor(v, "KeyguardStatusBarView", 14) != null;
            if (!inStatusBar && !inKeyguard) continue;

            groups.computeIfAbsent(root, k -> new ArrayList<>()).add(v);
        }

        // 每次刷新顺手清掉已销毁视图的登记项。弱键靠 GC 也能回收，但
        // detach 后仍被 vivo 临时持有的 View 会多留一段时间，显式清理更稳。
        pruneStale();

        // 开 Wi-Fi 画主题包扇形，关 Wi-Fi 画制式字样，二者共用同一个槽位。
        // ⚠ 不再因为「Wi-Fi 在用」停掉重申循环：vivo 的 wifi 视图现在两态
        // 都要保持 GONE（图标由我们画在信号宿主里），守卫必须常驻。
        final boolean wifi = NetState.wifiOn();
        final String label = wifi ? null : NetState.label();

        // ⚠⚠ 2026-11-16 修「扇形接管失效 / 偶发 wifi 和信号贴一起」的根因链：
        //   remember() 只在 manageWifiSlot 里调用，而 manageWifiSlot 已于
        //   v18.6 禁用（布局竞争）→ lastRootRef 恒为 null → WIFI_SWEEP 的
        //   rootRef() 拿不到 root → 第一行就停链 → reassertWifiGlyphs 永不
        //   执行 → wifi 槽位里是 vivo 原生扇形（WIFI_DX/knob 全无效，
        //   启动时机差时显示「原生扇形贴信号」）。
        //   refresh() 每轮都有 root，在这里补上 root 引用，给 WIFI_SWEEP 供能。
        // ⚠ 2026-11-16 22:41 v37b：不能只 break 第一个 root —— 桌面状态栏
        // 和锁屏状态栏是**两棵不同的 root**（StatusBarWindowView 各自实例），
        // WIFI_SWEEP 只扫一个 root 会漏掉锁屏的 wifi 槽位（锁屏永远显示
        // vivo 原生扇形，位置不受我们控制 = 用户报「锁屏的间距没改」）。
        // 全量记住，去重（DESKTOP 与 KEYGUARD 各一棵；通常 1~2 个）。
        for (View gRoot : groups.keySet()) {
            remember(gRoot, null);
        }
        traceS("REFRESH wifi=" + wifi + " label=" + label
                + " levels=" + LEVELS.size() + " groups=" + groups.size());

        for (Map.Entry<View, List<View>> e : groups.entrySet()) {
            List<View> views = new ArrayList<>(e.getValue());
            // 按屏幕 x 排序：最左的作宿主，其余并进宿主里做「下排」
            // ⚠ 2026-11-05 修「关 WiFi 后信号直接消失」：
            // 关 WiFi 时 vivo 会重建信号卡（网络制式 4G→5G），旧卡仍 attached
            // 但已被压成 0 宽 / alpha 0 / 容器 GONE。两张卡都还在 LEVELS 里，
            // 而死卡 x 更小（1100 < 1101）→ 被选成宿主 → 活卡被当作「第二张卡」
            // 压制掉，屏幕上一个信号都没有。必须先按「活」排序，死卡永远排后面。
            views.sort((a, b) -> {
                boolean da = deadCard(a), db = deadCard(b);
                if (da != db) return da ? 1 : -1;   // 活的在前
                return Integer.compare(xOnScreen(a), xOnScreen(b));
            });
            StringBuilder sb = new StringBuilder("  G n=" + views.size());
            for (View v : views) {
                View mob = findAncestor(v, "ModernStatusBarMobileView", 6);
                sb.append(" [x=").append(xOnScreen(v))
                        .append(" w=").append(v.getWidth())
                        .append(" vis=").append(v.getVisibility())
                        .append(" a=").append(v.getAlpha())
                        .append(" lv=").append(LEVELS.get(v))
                        .append(" mobVis=").append(mob == null ? -1 : mob.getVisibility())
                        .append(" mobW=").append(mob == null ? -1 : mob.getWidth())
                        .append("]");
            }
            traceS(sb.toString());
            applyStack(views, label, wifi, sink);
            // ⚠ 2026-11-10 v18.6：不再调用 manageWifiSlot —— 它强制
            // VISIBLE/tx=0 与 vivo 的隐藏/移动拉锯 = 乱飞。wifi 布局
            // 交还 vivo，图标由 drawable guard 保证是扇形。
            // if (WIFI_TAKEOVER_ENABLED && !views.isEmpty()) {
            //     manageWifiSlot(e.getKey(), views.get(0));
            // }
        }

        // 应保持压制的容器：正常路径的第二张卡 + 锁屏兜底扫描的第二张卡
        java.util.Set<View> keep =
                java.util.Collections.newSetFromMap(new IdentityHashMap<View, Boolean>());
        for (List<View> vs : groups.values()) {
            for (int i = 1; i < vs.size(); i++) {
                View m = findAncestor(vs.get(i), "ModernStatusBarMobileView", 6);
                if (m != null) keep.add(m);
            }
        }
        keep.addAll(sweepKeyguardCards(groups));
        restoreUnused(keep);

        // 唯一的重申链起点。manageWifiSlot 内部不再 post —— 以前它和 REASSERT
        // 末尾各 post 一次，一轮会挂上两个定时器，回调频率翻倍且互相 remove。
        // 稳态 800ms；窗口树全部销毁时停链，避免空转占主线程队列。
        MAIN.removeCallbacks(REASSERT);
        if (!groups.isEmpty()) {
            reassertScheduled = true;
            MAIN.postDelayed(REASSERT, 400);
        } else {
            reassertScheduled = false;
        }
    }

    /**
     * 所有 ModernStatusBarMobileView 实例（弱引用）。
     * 锁屏副本可能收不到 VivoMobileSignal.setLevel（updateTask 只保证推给
     * 已绑定的视图，时序上锁屏副本可能缺席），正常路径就漏掉它们——
     * 第二张卡原样占位，正是「锁屏信号和 wifi 有大空隙」的来源。
     */
    private static final java.util.WeakHashMap<View, Boolean> ALL_MOBILE =
            new java.util.WeakHashMap<>();

    /**
     * 锁屏第二卡压制：**从窗口树现场扫描**，不再依赖构造器注册表。
     *
     * 旧实现只遍历 ALL_MOBILE（靠 hook ModernStatusBarMobileView 的构造器填充），
     * 一旦该 hook 不被框架支持或类签名变化，注册表永远为空、sweep 全程空转，
     * 锁屏第二张卡原样占位 —— 这正是「锁屏空隙没修好」的一个来源。
     * 真机 dump（sui_dump_off.txt:6241~6302）确认锁屏状态栏是
     * VivoKeyguardStatusBarView 子树，里面正好两个 ModernStatusBarMobileView。
     *
     * ⚠ 另一个隐蔽 bug：返回值如果不包含「上一轮已经压成 GONE」的容器，
     * restoreUnused(keep) 会把它们当成「不再需要压制」而还原，空隙立刻复活。
     * 所以这里必须把所有应压制的容器（含已 GONE 的）全部返回。
     *
     * @return 需要保持压制的容器集合（并入 restoreUnused 的 keep）
     */
    private static List<View> sweepKeyguardCards(Map<View, List<View>> groups) {
        List<View> suppressed = new ArrayList<>();
        try {
            // 节流：整棵窗口树递归（深度 40）不必每 400ms 跑一次；
            // 跳过的帧必须把现有压制项原样带回 keep，否则 restoreUnused
            // 会误还原、锁屏空隙立刻复活。
            long now = android.os.SystemClock.uptimeMillis();
            if (now - lastSweepAt < 1000L) {
                suppressed.addAll(SUPPRESSED.keySet());
                return suppressed;
            }
            lastSweepAt = now;

            // ⚠ 2026-11-04 修「信号无故消失」：groups 因 vivo 重建视图而
            // 短暂为空时，旧逻辑会从窗口树重新挑宿主，把**唯一的主信号卡**
            // 当成第二张卡压成 GONE。此时只维持既有压制、绝不新增。
            if (groups.isEmpty()) {
                for (View c : new ArrayList<>(SUPPRESSED.keySet())) {
                    if (c != null && c.isAttachedToWindow()) {
                        shrinkTree(c, 0);
                        suppressed.add(c);
                    }
                }
                return suppressed;
            }

            // 正常路径已处理的容器绝不重碰（含宿主）
            java.util.Set<View> handled =
                    java.util.Collections.newSetFromMap(new IdentityHashMap<View, Boolean>());
            for (List<View> vs : groups.values()) {
                for (View v : vs) {
                    View m = findAncestor(v, "ModernStatusBarMobileView", 6);
                    if (m != null) handled.add(m);
                }
            }

            java.util.Set<View> roots =
                    java.util.Collections.newSetFromMap(new IdentityHashMap<View, Boolean>());
            roots.addAll(groups.keySet());
            View lr = rootRef();
            if (lr != null) roots.add(lr);

            // root -> 锁屏状态栏内所有 ModernStatusBarMobileView（身份去重）
            Map<View, List<View>> byRoot = new IdentityHashMap<>();
            java.util.Set<View> seen =
                    java.util.Collections.newSetFromMap(new IdentityHashMap<View, Boolean>());
            for (View root : roots) {
                if (root == null) continue;
                List<View> kgs = new ArrayList<>();
                collectDescendants(root, "KeyguardStatusBarView", 0, kgs);
                for (View kg : kgs) {
                    List<View> cards = new ArrayList<>();
                    collectDescendants(kg, "ModernStatusBarMobileView", 0, cards);
                    for (View c : cards) {
                        if (!c.isAttachedToWindow() || !seen.add(c)) continue;
                        byRoot.computeIfAbsent(root, k -> new ArrayList<>()).add(c);
                    }
                }
            }
            // 注册表作为补充（构造器 hook 生效时覆盖到窗口树暂未 attach 的场景）
            for (View v : new ArrayList<>(ALL_MOBILE.keySet())) {
                if (!v.isAttachedToWindow()) continue;
                if (findAncestor(v, "KeyguardStatusBarView", 20) == null) continue;
                View root = v.getRootView();
                if (root == null || !seen.add(v)) continue;
                byRoot.computeIfAbsent(root, k -> new ArrayList<>()).add(v);
            }

            for (Map.Entry<View, List<View>> e : byRoot.entrySet()) {
                List<View> cards = e.getValue();
                // 上一轮已压制的必须留在 keep，否则会被 restoreUnused 还原
                List<View> live = new ArrayList<>();
                for (View c : cards) {
                    if (c.getVisibility() == View.GONE && SUPPRESSED.containsKey(c)) {
                        shrinkTree(c, 0);   // 防 vivo 重新把 GONE 卡撑回 150px
                        suppressed.add(c);
                        continue;
                    }
                    if (c.getVisibility() == View.GONE || handled.contains(c)) continue;
                    live.add(c);
                }
                if (live.isEmpty()) continue;

                // 最左、最宽的一张作宿主（信号条位置不动）；同 x 时优先宽度大的，
                // 避免已收窄的残影被误选成宿主。
                live.sort((a, b) -> {
                    int dx = Integer.compare(xOnScreen(a), xOnScreen(b));
                    return dx != 0 ? dx : Integer.compare(b.getWidth(), a.getWidth());
                });
                for (int i = 1; i < live.size(); i++) {
                    suppressContainer(live.get(i));
                    suppressed.add(live.get(i));
                }
                int dbg = SWEEP_DBG.getAndIncrement();
                if (dbg < 10 && sinkRef != null) {
                    sinkRef.log(Log.INFO, TAG, "keyguard sweep: rootCards=" + cards.size()
                            + " live=" + live.size() + " keptGone=" + suppressed.size());
                }
            }
        } catch (Throwable t) {
            Safety.fail("keyguard-sweep", t);
        }
        return suppressed;
    }

    private static final java.util.concurrent.atomic.AtomicInteger SWEEP_DBG =
            new java.util.concurrent.atomic.AtomicInteger(0);
    private static volatile long lastSweepAt;

    /**
     * 注册表 hook：记下每个 ModernStatusBarMobileView 的诞生，并在
     * onAttachedToWindow 后触发一次刷新（锁屏装配完成的确切时机）。
     */
    private static void installMobileRegistry(XposedInterface xposed, ClassLoader cl,
                                              LogSink sink) {
        try {
            Class<?> cls = Class.forName(
                    "com.android.systemui.statusbar.pipeline.mobile.ui.view.ModernStatusBarMobileView",
                    false, cl);
            for (java.lang.reflect.Constructor<?> c : cls.getDeclaredConstructors()) {
                xposed.hook(c).intercept(new XposedInterface.Hooker() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        Object result = chain.proceed();
                        Object self = chain.getThisObject();
                        if (self instanceof View) {
                            synchronized (ALL_MOBILE) {
                                ALL_MOBILE.put((View) self, Boolean.TRUE);
                            }
                        }
                        return result;
                    }
                });
            }
            // attach 后延迟刷新一次：此时锁屏副本已就位、可测量。
            // 注意 onAttachedToWindow 声明在基类 ModernStatusBarView 上
            //（smali 取证：子类没有 override），要沿父类链找。
            Method attach = null;
            for (Class<?> c = cls; c != null && attach == null; c = c.getSuperclass()) {
                try {
                    attach = c.getDeclaredMethod("onAttachedToWindow");
                } catch (NoSuchMethodException ignored) {}
            }
            if (attach != null) {
                xposed.hook(attach).intercept(new XposedInterface.Hooker() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        Object result = chain.proceed();
                        MAIN.removeCallbacks(SWEEP);
                        MAIN.postDelayed(SWEEP, 500);
                        return result;
                    }
                });
            }
            sink.log(Log.INFO, TAG, "hooked ModernStatusBarMobileView (registry + attach sweep)");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "mobile registry hook skip: " + t);
        }
    }

    private static final Runnable SWEEP = new Runnable() {
        @Override
        public void run() {
            if (sinkRef == null || Safety.tripped()) return;
            try {
                refresh(sinkRef);
            } catch (Throwable t) {
                Safety.fail("attach-sweep", t);
            }
        }
    };

    private static int xOnScreen(View v) {
        try {
            int[] loc = new int[2];
            v.getLocationOnScreen(loc);
            return loc[0];
        } catch (Throwable t) {
            return v.getLeft();
        }
    }

    /**
     * 把同一 root 下的 N 个信号视图合成**一个上下 N 排**的图标。
     *
     * iOS 双卡定义（Apple 官方）：
     *   「上方一行长条表示用于蜂窝数据的号码的信号强度，下一行指示另一个号码」
     * 所以不是左右并排两个图标，而是同一个图标里上下两排。
     *
     * @param views 已按屏幕 x 排序，views[0] 为宿主（位置保留），其余收进它的下排
     */
    private static void applyStack(List<View> views, String label, boolean wifi, LogSink sink) {
        if (views.isEmpty()) return;

        View host = views.get(0);
        if (!(host instanceof ImageView)) return;

        int[] levels = new int[views.size()];
        for (int i = 0; i < views.size(); i++) {
            Integer lv = LEVELS.get(views.get(i));
            levels[i] = lv == null ? 0 : lv;
        }
        lastLevels = levels.clone();   // 视图重建后自愈用（vivo 不重发 setLevel）

        // 宿主自己不能再被压制（上一轮可能压制过）
        unsuppress(host);

        // ⚠⚠ 2026-11-13 兜底：无论 restore 走没走通，画之前强制宿主可见。
        // 实机 bug：宿主 alpha 停在 0（被 suppress 清过、restore 没补回来），
        // 位置/宽度/drawable 全正常，但整块透明 → 用户看到「信号消失」。
        // 这里从源头保证：只要被选为宿主，就一定 alpha=1、visibility=VISIBLE。
        try {
            if (host.getAlpha() < 1f) host.setAlpha(1f);
            if (host.getVisibility() != View.VISIBLE) host.setVisibility(View.VISIBLE);
            View mob0 = findAncestor(host, "ModernStatusBarMobileView", 6);
            if (mob0 != null) {
                if (mob0.getAlpha() < 1f) mob0.setAlpha(1f);
                if (mob0.getVisibility() != View.VISIBLE) mob0.setVisibility(View.VISIBLE);
            }
        } catch (Throwable ignored) {
        }

        // 网络类型字样：没在用 Wi-Fi 才显示（iOS 规则），显示在条形右侧 = Wi-Fi 图标的位置

        // 开 Wi-Fi：宿主只画信号条（75），扇形画进 vivo 原生 wifi 槽位（71）。
        // 关 Wi-Fi：宿主画信号条 + 5G（150），wifi 槽位压 GONE。
        // 两种总行宽 146 / 150，右侧锚定下信号条 1px 内不动（v7 真机实测）。
        final int needW = Math.round(StackedBarsDrawable.blockWidth(wifi ? null : label));
        final int needH = Math.round(StackedBarsDrawable.blockHeight());
        try {
            ViewGroup.LayoutParams lp = host.getLayoutParams();
            if (lp != null && (lp.width != needW || lp.height < needH)) {
                lp.width = needW;
                if (lp.height > 0 && lp.height < needH) lp.height = needH;
                host.setLayoutParams(lp);
            }
        } catch (Throwable ignored) {}

        // ⚠⚠ 2026-11-16 修「wifi 和信号贴一起 / 隔很远、熄屏再开恢复」的根因：
        // 实机 trace：5G→wifi 切换后宿主实测宽仍卡在 158（5G 态宽度），
        //   STACK host=… w=158x50 need=75x50 label=null wifi=true x=1034
        // vivo 重建信号卡为 158 宽后，切回 wifi 却不重测；signal 条 75 宽在
        // 158 宽的宿主里居中绘制 → 右移 (158-75)/2≈41px → 贴到 wifi 图标。
        // 熄屏重建视图后宽度恢复 75 → 「又正常了」。
        // 只改 lp.width 没用（vivo 不重测），必须显式 requestLayout 强制重测。
        if (host.getWidth() != needW || host.getHeight() < needH) {
            host.requestLayout();
        }

        // 放大后的 5G 墨迹右缘会略超出宿主 bounds。vivo 在这块留白里没有
        // 任何 View，放宽父级链的 clipChildren 让字能完整画出来；布局占位
        // 一律不变（信号条位置、两侧图标间距都不受影响）。
        try {
            ViewParent p = host.getParent();
            for (int i = 0; i < 4 && p instanceof ViewGroup; i++) {
                ViewGroup vg = (ViewGroup) p;
                if (vg.getClipChildren()) vg.setClipChildren(false);
                p = vg.getParent();
            }
        } catch (Throwable ignored) {}

        ImageView iv = (ImageView) host;

        traceS("STACK host=" + System.identityHashCode(iv)
                + " w=" + iv.getWidth() + "x" + iv.getHeight()
                + " need=" + needW + "x" + needH
                + " vis=" + iv.getVisibility() + " a=" + iv.getAlpha()
                + " x=" + xOnScreen(iv) + " tx=" + iv.getTranslationX()
                + " lv=" + java.util.Arrays.toString(levels)
                + " label=" + label + " wifi=" + wifi);

        // 颜色：以系统给这张图标的 tint 为准（与同容器其他图标同源，结构上不可能反色）。
        // 这里拿到的值只是兜底：紧接着 setImageDrawable() 会把系统的 tint list
        // 同步灌进 drawable，最终以那次为准。
        int color = StatusBarColor.resolve(iv);

        // 扇形不画在宿主里：vivo 会为 visibleState=ICON 的 wifi 槽位硬预留
        // 71px，宿主再画一个只会让两态行宽差 83px。改由 manageWifiSlot 把
        // 扇形装进那个槽位自己的 ImageView。
        StackedBarsDrawable d = new StackedBarsDrawable(levels, wifi ? null : label);
        d.setColor(color);
        // ⚠ 2026-11-14：锁屏副本补偿。
        // 锁屏状态栏是独立的一套 View 副本，vivo 给它的宿主位置比桌面副本
        // 右移约 9px；而 BARS_DX / WIFI_BARS_ALIGN 是全局常量，两边一起平移
        // → 锁屏上「信号条 ↔ wifi」间隙比桌面小 9px（实机 15px vs 24px），
        // 用户报「锁屏 wifi 和信号太近」。这里只对锁屏副本额外左移，
        // 让两个副本视觉一致，不碰 vivo 布局。
        d.setExtraDx(findAncestor(iv, "KeyguardStatusBarView", 14) != null
                ? StackedBarsDrawable.LOCK_EXTRA_DX : 0f);

        OWNED.put(iv, d);
        iv.setImageDrawable(d);
        // 记录本轮实际渲染的模式，供 REASSERT 判断「状态变了要全量重画」
        lastWifiMode = wifi;
        lastRenderedLabel = label;
        // 注意：绝不能 setImageTintList(null)。
        // vivo 就是靠 ImageView 的 tint list 决定图标黑/白的，
        // 清掉它等于把系统的反色信号一起扔掉。
        // 我们的 drawable 已经 override setTintList，会把非白 tint 直接吃进来。

        // 收起箭头
        if (!Config.NATIVE_ARROWS) {
            collapseArrows(iv, sink);
        }

        // 其余卡片整块收起，否则右边会留一个空洞
        for (int i = 1; i < views.size(); i++) {
            suppress(views.get(i), sink);
        }

        int dbg = DBG.getAndIncrement();
        if (dbg < 40) {
            sink.log(Log.INFO, TAG, "stack rows=" + levels.length
                    + " levels=" + java.util.Arrays.toString(levels)
                    + " label=" + label + " wifi=" + wifi
                    + " host=" + host.getWidth() + "x" + host.getHeight()
                    + " need=" + needW + "x" + needH
                    + " color=#" + Integer.toHexString(color)
                    + " draw=#" + Integer.toHexString(d.getColor()));
        }
        // 前几次把每条取色链路都打出来：真机上一条日志就能看出是谁跟系统不一致
        if (dbg < 6) {
            int ref = StatusBarColor.siblingTintFor(iv);
            String judge = (ref == 0) ? "no-ref"
                    : (d.getColor() == ref ? "MATCH" : "MISMATCH");
            sink.log(Log.INFO, TAG, "color selfcheck=" + judge
                    + " systemSibling=#" + Integer.toHexString(ref)
                    + " draw=#" + Integer.toHexString(d.getColor())
                    + " | " + StatusBarColor.describe(iv));
        }
    }

    private static volatile int[] lastLevels;

    /**
     * 宿主 drawable / 可见性丢失时直接重建，不依赖 LEVELS。
     * vivo 在网络切换、SIM 变化、状态栏重建时会新建 ImageView 却不重发
     * setLevel（等级没变就不推），refresh() 因此找不到宿主 —— 这正是
     * 「有时候信号无故消失」最难复现的一条路径。
     */
    private static void healHost(View host, boolean wifi, String label) {
        if (!(host instanceof ImageView)) return;
        try {
            if (host.getVisibility() != View.VISIBLE) host.setVisibility(View.VISIBLE);
            if (host.getAlpha() < 0.99f) host.setAlpha(1f);
            int[] lv = lastLevels;
            if (lv == null || lv.length == 0) lv = new int[]{LEVELS.get(host) == null
                    ? 0 : LEVELS.get(host)};
            StackedBarsDrawable d = new StackedBarsDrawable(lv, wifi ? null : label);
            d.setColor(StatusBarColor.resolve((ImageView) host));
            OWNED.put((ImageView) host, d);
            ((ImageView) host).setImageDrawable(d);
            lastWifiMode = wifi;
            lastRenderedLabel = label;
            diag("healed host drawable rows=" + lv.length);
        } catch (Throwable t) {
            Safety.fail("heal-host", t);
        }
    }

    /**
     * 把所有登记过的信号宿主的 vis/alpha 拉回正常
     *（2026-11-06 修「桌面正常、锁屏信号消失」）。
     *
     * 真机取证：vivo 桌面/锁屏各有一套状态栏视图副本，refresh() 会给两套都装
     * StackedBarsDrawable，所以 OWNED 里有两个 key；强制开关 Wi-Fi 跑完整
     * refresh 后打出：
     *   STACK host=54038129  … vis=0 a=0.0   ← 锁屏显示的那套，alpha 恒 0
     *   STACK host=262495409 … vis=0 a=1.0   ← REASSERT 锚定盯的那套，健康
     * 于是 REASSERT 每 800ms 都是 broken=false，a=0.0 那套从没被 healHost
     * 拉回，信号条画在全透明宿主上整块消失；桌面正常、强制 refresh 也救不回，
     * 与充电状态、BARS_DX、EXTRA_ICON_DP 都无关。11-06 凌晨补的两行只作用于
     * 锚定的单个 host，因此只修好了桌面。
     *
     * 这里每轮 REASSERT 无条件扫一遍 OWNED：只动宿主自身状态 + invalidate，
     * 不重建 drawable、不触发 refresh —— alpha 是静态值，拉回一次即可；若每轮
     * 都 refresh 反而会退化成 11-06 那种 800ms 反复重画。按窗口可见性过滤，
     * 避免把已 detach / 隐藏窗口的旧副本强行点亮。
     */
    private static int healAllHosts() {
        int fixed = 0;
        try {
            // 快照遍历：WeakHashMap 的弱键可能在遍历期间被 GC 回收
            for (ImageView iv : new ArrayList<>(OWNED.keySet())) {
                if (iv == null || !iv.isAttachedToWindow()) continue;
                if (iv.getWindowVisibility() != View.VISIBLE) continue;
                boolean changed = false;
                if (iv.getVisibility() != View.VISIBLE) {
                    iv.setVisibility(View.VISIBLE);
                    changed = true;
                }
                if (iv.getAlpha() < 0.99f) {
                    iv.setAlpha(1f);
                    changed = true;
                }
                if (changed) {
                    iv.invalidate();
                    fixed++;
                }
            }
        } catch (Throwable t) {
            Safety.fail("heal-all-hosts", t);
        }
        return fixed;
    }

    private static final java.util.concurrent.atomic.AtomicInteger DBG =
            new java.util.concurrent.atomic.AtomicInteger(0);
    /** 一次性诊断：打印 wifi ImageView 的父链与兄弟节点（定位槽位用） */
    private static final java.util.concurrent.atomic.AtomicInteger WIFI_TREE_DBG =
            new java.util.concurrent.atomic.AtomicInteger(0);

    /** 我们画过字样的 wifi 图标 view -> 当时的 label（弱键，值为纯字符串） */
    private static final Map<ImageView, String> WIFI_OWNED = new java.util.WeakHashMap<>();
    /** 被我们改过 visibility 的 wifi 视图 -> 原始 visibility */
    private static final Map<View, Integer> WIFI_ORIG_VIS = new java.util.WeakHashMap<>();
    /** 被我们改过 alpha 的 wifi 视图 -> 原始 alpha */
    private static final Map<View, Float> WIFI_ORIG_ALPHA = new java.util.WeakHashMap<>();
    /**
     * 当前正接管中的 wifi 视图。只有集合内的视图会被 installWifiGuard 保护，
     * 避免 hook View.setVisibility/setAlpha 影响 SystemUI 其它任何视图。
     */
    private static final Map<View, Boolean> WIFI_TAKEOVER = new java.util.WeakHashMap<>();
    /** 快速开关：关 Wi-Fi 压制态为真（此时才拦 vivo 的 setVisibility） */
    private static volatile boolean takeoverActive;
    /** 防纠正逻辑自己递归 */
    private static final ThreadLocal<Boolean> CORRECTING = new ThreadLocal<>();
    /** 本轮定位到的 candidate 槽位数（诊断用） */
    private static volatile int lastSlotsCount;

    /**
     * vivo 的 WifiViewBinder 会持续改 wifi 视图的 visibility：
     * 关 Wi-Fi → INVISIBLE + alpha=0（仍占 71px）；开 Wi-Fi → VISIBLE（占 71px）。
     * 真机取证还发现：关 Wi-Fi 时 vivo 内部标它为 visibleState=HIDDEN、不参与
     * 布局，强行设成 VISIBLE 会被排到 x=1103、与信号条 x=1096..1171 完全重叠。
     *
     * 现在只在**关 Wi-Fi** 时压 GONE 并拦住 vivo 的反向操作；开 Wi-Fi 时
     * 必须放行，让 wifi 视图正常 VISIBLE 占住容器固定预留的 71px，扇形由
     * installWifiGlyph 画进它自己的 ImageView。
     */
    /**
     * Wi-Fi 图标接管守卫：拦 vivo 把原生主题图塞回 wifi_signal。
     *
     * 为什么不能只靠 400ms 的 REASSERT：真机取证（v2_s_on*、v3_final_kg_on、
     * v3_home_idle）显示关→开或锁屏切换后 vivo 会重建 wifi_signal 子 View，
     * 而 host 短暂 detach 时 REASSERT 只保活定时器、不刷新 groups，链条可能
     * 就此停摆；一旦停摆，屏幕上就永久是原生 64x45 位图。
     *
     * 这里直接 hook 基类 ImageView.setImageDrawable，按资源 id 名 wifi_signal
     * + 状态栏行 y 过滤，任何一次覆盖都在「after」里立刻换回矢量扇形。
     * 换进来的 drawable 也走同一个 hook，用 IN_GUARD 防递归。
     */
    private static void installWifiDrawableGuard(XposedInterface xposed, LogSink sink) {
        try {
            Method m = ImageView.class.getDeclaredMethod("setImageDrawable", Drawable.class);
            xposed.hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object self = chain.getThisObject();
                    Object arg = chain.getArg(0);
                    if (!(self instanceof ImageView) || Safety.tripped()
                            || Boolean.TRUE.equals(IN_GUARD.get())
                            || arg == null
                            || !(arg instanceof Drawable)
                            || StatusBarInsets.islandActive) {
                        return chain.proceed();
                    }
                    final ImageView iv = (ImageView) self;
                    if (!isWifiSignalIcon(iv)) return chain.proceed();
                    // ⚠ 2026-11-16 v38b：guard 路径同样放宽父链裁剪
                    //（vivo 重建视图后新实例的父链可能重新 clip=true）。
                    unclipWifiIcon(iv);

                    // ⚠⚠ 2026-11-10 v18.5 修复 v18.4 自伤：参数劫持不能六亲不认。
                    // v18.4 对所有 setImageDrawable 一律 new 扇形替换 —— 包括
                    // installWifiGlyph / WIFI_SWEEP 自己 set 的扇形 → 每次自伤
                    // 调用都被换成新扇形实例，高频 new + setLevel → 乱飞。
                    // v18.5：
                    //   1) arg 已是模块扇形（我们装的）→ 直接放行，不劫持；
                    //   2) arg 是 vivo 原生图 → 复用 WIFI_OWNED 里已有实例
                    //      （没有才 new），只更新颜色，不制造新对象；
                    //   3) installWifiGlyph 等自伤路径已包 IN_GUARD（见下）。
                    Drawable argD = (Drawable) arg;
                    if (argD instanceof StackedBarsDrawable
                            && ((StackedBarsDrawable) argD).isWifiOnly()) {
                        // 我们自己的扇形：放行原样设置
                        return chain.proceed();
                    }
                    // vivo 原生（或其它）图：替换为扇形（复用实例）
                    Drawable existing = iv.getDrawable();
                    StackedBarsDrawable d;
                    if (existing instanceof StackedBarsDrawable
                            && ((StackedBarsDrawable) existing).isWifiOnly()) {
                        d = (StackedBarsDrawable) existing;   // 复用，不 new
                    } else {
                        d = StackedBarsDrawable.wifiOnly();
                    }
                    d.setColor(StatusBarColor.resolve(iv));
                    d.setAlpha(255);
                    try {
                        int lvl = argD.getLevel();
                        d.setWifiLevel(lvl);   // 不能用 setLevel：lvl=0 会被 mLevel==0 吞掉
                    } catch (Throwable ignored) {}
                    WIFI_OWNED.put(iv, "WIFI");
                    if (WIFI_TREE_DBG.getAndIncrement() < 2) {
                        try {
                            StringBuilder sb = new StringBuilder("wifi tree:");
                            View cur = iv;
                            for (int lvl = 0; lvl < 7 && cur != null; lvl++) {
                                sb.append(" | ").append(lvl).append("=").append(cur.getClass().getName())
                                        .append("[l=").append(cur.getLeft()).append(" t=").append(cur.getTop())
                                        .append(" w=").append(cur.getWidth()).append(" h=").append(cur.getHeight())
                                        .append("]");
                                android.view.ViewParent vp = cur.getParent();
                                if (!(vp instanceof View)) break;
                                View par = (View) vp;
                                if (par instanceof android.view.ViewGroup) {
                                    android.view.ViewGroup vg = (android.view.ViewGroup) par;
                                    sb.append(" {siblings:");
                                    for (int i = 0; i < vg.getChildCount() && i < 10; i++) {
                                        View ch = vg.getChildAt(i);
                                        sb.append(" ").append(ch.getClass().getSimpleName())
                                                .append("[").append(ch.getLeft()).append(",").append(ch.getTop())
                                                .append(",").append(ch.getWidth()).append("x").append(ch.getHeight())
                                                .append(ch.getVisibility() == View.VISIBLE ? "" : ",GONE").append("]");
                                    }
                                    sb.append("}");
                                }
                                cur = par;
                            }
                            sink.log(Log.INFO, TAG, sb.toString());
                        } catch (Throwable ignored) {}
                    }
                    IN_GUARD.set(Boolean.TRUE);
                    try {
                        iv.setImageDrawable(d);
                    } finally {
                        IN_GUARD.set(Boolean.FALSE);
                    }
                    return null;   // 已直接用 iv.setImageDrawable 设置，不再走原链
                }
            });
            sink.log(Log.INFO, TAG, "hooked ImageView.setImageDrawable (wifi glyph guard v18.4)");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "wifi drawable guard skip: " + t);
        }
    }

    /**
     * vivo 的 WifiViewBinder 装图标用的是 <b>setImageResource(int)</b>
     * （WifiViewBinder$bind$updateTask$1: this.$iconView.setImageResource(icon)），
     * 而 ImageView.setImageResource 走内部 updateDrawable()，<b>不会</b>经过
     * setImageDrawable → 上面那条 guard 一次都触发不了（lspd 无 wifi tree 日志，
     * 画面跟着主题包 PNG 走）。所以补这条。
     *
     * 原生先 setImageResource 再 setImageLevel(level)（等级走我们 drawable 的
     * onLevelChange，已支持）；这里直接把图标换成矢量扇形，等级从资源 id 推：
     * vivo_wifi_signal_0..3 → 0..3。
     */
    private static void installWifiResourceGuard(XposedInterface xposed, LogSink sink) {
        try {
            Method m2 = ImageView.class.getDeclaredMethod("setImageResource", int.class);
            xposed.hook(m2).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object self = chain.getThisObject();
                    Object arg = chain.getArg(0);
                    if (!(self instanceof ImageView) || Safety.tripped()
                            || Boolean.TRUE.equals(IN_GUARD.get())
                            || StatusBarInsets.islandActive) {
                        return chain.proceed();
                    }
                    final ImageView iv = (ImageView) self;
                    if (!isWifiSignalIcon(iv)) return chain.proceed();
                    unclipWifiIcon(iv);
                    Drawable existing = iv.getDrawable();
                    StackedBarsDrawable d;
                    if (existing instanceof StackedBarsDrawable
                            && ((StackedBarsDrawable) existing).isWifiOnly()) {
                        d = (StackedBarsDrawable) existing;
                    } else {
                        d = StackedBarsDrawable.wifiOnly();
                    }
                    d.setColor(StatusBarColor.resolve(iv));
                    d.setAlpha(255);
                    d.setWifiLevel(wifiLevelOfRes(iv, arg));
                    WIFI_OWNED.put(iv, "WIFI");
                    if (WIFI_TREE_DBG.getAndIncrement() < 3) {
                        try {
                            int id = iv.getId();
                            sink.log(Log.INFO, TAG, "wifi res: id="
                                    + (id == View.NO_ID ? "none" : iv.getResources().getResourceEntryName(id))
                                    + " res=" + arg + " lvl=" + d.getWifiLevel()
                                    + " b=" + iv.getWidth() + "x" + iv.getHeight());
                        } catch (Throwable ignored) {}
                    }
                    IN_GUARD.set(Boolean.TRUE);
                    try {
                        iv.setImageDrawable(d);
                    } finally {
                        IN_GUARD.set(Boolean.FALSE);
                    }
                    return null;   // 已直接装我们的扇形，不再走原链
                }
            });
            sink.log(Log.INFO, TAG, "hooked ImageView.setImageResource (wifi glyph guard v18.5)");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "wifi resource guard skip: " + t);
        }
    }

    /** vivo_wifi_signal_0..3 资源 id → 等级 0..3；其它（_empty / 未知）→ 0。 */
    private static int wifiLevelOfRes(ImageView iv, Object arg) {
        try {
            if (!(arg instanceof Integer)) return 0;
            int resId = (Integer) arg;
            int base = iv.getResources().getIdentifier("vivo_wifi_signal_0", "drawable", "com.android.systemui");
            if (base == 0) return 0;
            int lvl = resId - base;
            if (lvl < 0) lvl = 0;
            if (lvl > 4) lvl = 4;
            return lvl;
        } catch (Throwable t) {
            return 0;
        }
    }

    /** id 名判定结果缓存（新实例第一次查一次资源名即可） */
    private static final java.util.WeakHashMap<ImageView, Boolean> WIFI_ID_CACHE =
            new java.util.WeakHashMap<>();

    private static boolean isWifiSignalIcon(ImageView iv) {
        Boolean cached;
        synchronized (WIFI_ID_CACHE) {
            cached = WIFI_ID_CACHE.get(iv);
        }
        boolean named;
        if (cached != null) {
            named = cached;
        } else {
            named = false;
            try {
                int id = iv.getId();
                if (id != View.NO_ID) {
                    String n = iv.getResources().getResourceEntryName(id);
                    named = n != null && n.contains("wifi_signal");
                }
            } catch (Throwable ignored) {}
            synchronized (WIFI_ID_CACHE) {
                WIFI_ID_CACHE.put(iv, named);
            }
        }
        if (!named) return false;
        // ⚠ 2026-11-21 判定重写（v49 实测修正）：
        // 原「y<=240 坐标阈值」在 QS 展开动画期间 wifi 视图从屏幕外滑入，
        // 滑动过程中 y 短暂超过 240 → guard 放行 vivo 原生图 → 原生图落地、
        // 800ms 后 sweep 才换回 = 用户可见「控制中心 wifi 接管过程」（录屏实锤）。
        // v49 曾改成只认 ModernStatusBarWifiView 父链，但 uiautomator 实测
        // QS 顶栏副本（vivo_split_qs_status_icons_left 下的 wifi_group）
        // **不在** ModernStatusBarWifiView 下 → 控制中心 wifi 完全不被接管，
        // 退回原生图（更糟）。QS 容器根自带 clipChildren=false（布局取证），
        // 不会被裁，安全。
        // 现在两链都认：桌面/锁屏 ModernStatusBarWifiView + QS 顶栏
        // VivoQsStatusContainer；纯父链判定不依赖坐标，动画全程稳定。
        View up = iv;
        for (int i = 0; i < 10 && up != null; i++) {
            String cn = up.getClass().getName();
            if (cn.contains("ModernStatusBarWifiView")) return true;
            if (cn.contains("VivoQsStatusContainer")) return true;
            ViewParent pp = up.getParent();
            up = (pp instanceof View) ? (View) pp : null;
        }
        return false;
    }

    private static void installWifiGuard(XposedInterface xposed, ClassLoader cl, LogSink sink) {
        try {
            XposedInterface.Hooker guard = new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object result = chain.proceed();
                    if (!takeoverActive || Boolean.TRUE.equals(CORRECTING.get())) return result;
                    Object self = chain.getThisObject();
                    if (!(self instanceof View) || !WIFI_TAKEOVER.containsKey(self)) return result;
                    CORRECTING.set(Boolean.TRUE);
                    try {
                        View v = (View) self;
                        // 关 Wi-Fi 期间 vivo 会反复把视图设回 INVISIBLE
                        //（仍占 71px），统一压成 GONE 让出布局空间。
                        if (v.getVisibility() != View.GONE) v.setVisibility(View.GONE);
                    } catch (Throwable ignored) {
                    } finally {
                        CORRECTING.set(Boolean.FALSE);
                    }
                    return result;
                }
            };
            xposed.hook(View.class.getDeclaredMethod("setVisibility", int.class))
                    .intercept(guard);
            sink.log(Log.INFO, TAG, "hooked View.setVisibility (wifi slot GONE guard)");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "wifi slot guard skip: " + t);
        }
    }

    /**
     * Wi-Fi 槽位两态处理（v7 几何 + 图标接管）。
     *
     * vivo 的 StatusIconContainer 会为 visibleState=ICON 的 wifi 槽位固定预留
     * 71px，这个空间压 GONE / 归零子树宽高都躲不掉（真机：两态信号条差 83px）。
     * 既然一定要占，就把它用起来：
     *   · 开 Wi-Fi：视图正常 VISIBLE 占位，把它的 wifi_signal ImageView 的
     *     drawable 换成主题包矢量扇形（installWifiGlyph）；宿主只画信号条 75。
     *   · 关 Wi-Fi：视图压 GONE 让出布局，宿主画信号条 + 5G 共 150。
     * 总行宽 146 / 150，差 4px，信号条位置不动。
     *
     * ⚠ 关 Wi-Fi 时绝对不能把视图设 VISIBLE：vivo 内部标它 HIDDEN/不占位，
     * 会把它排到 x=1103、与信号条 x=1096..1171 完全重叠（真机实测）。
     *
     * 窗口里可能有多个 wifi 视图副本（锁屏/QS/分屏），只接管与信号条
     * **同容器、右侧且同行**的那一个/组，其余一律不动。
     */
    private static void manageWifiSlot(View root, View host) {
        try {
            // 定位真身：从 host 的 mobile 视图逐级向上，找第一个包含 wifi 视图的
            // 容器（图标行）。锁屏/QS/分屏里的其他 wifi 副本不在同一容器，天然排除。
            // （屏幕坐标过滤不可靠：hostX 会随 vivo 网速文本隐/现波动 979↔1128，
            //   wifi 视图与 host 还有部分重叠，x/y 阈值必然漏判。）
            // 不缓存 slots：vivo 的桌面状态栏与锁屏状态栏可能挂在同一个
            // StatusBarWindowView 下，按 root 缓存会让两个界面的 wifi 槽位互相串；
            // 视图重建/开机早期空结果也会永久毒化缓存。每次按 host 现场定位
            //（400ms 一次、深度 ≤4 层，成本可忽略）。
            List<View> slots = new ArrayList<>();
            View mobile = findAncestor(host, "ModernStatusBarMobileView", 6);
            View node = mobile;
            int hx = xOnScreen(host), hy = yOnScreen(host);
            // 8 层：真机 dump 里 host 到 statusIcons 只要 2 层，但锁屏/分屏/QS
            // 副本层级更深，4 层不够；一路走到 root 也覆盖不了时再做全树兜底。
            for (int up = 0; up < 8 && node != null; up++) {
                List<View> found = new ArrayList<>();
                collectDescendants(node, "ModernStatusBarWifiView", 0, found);
                if (!found.isEmpty()) {
                    // 容器关系定位 + 同行约束：向上层数多了可能命中的是
                    // 整个窗口容器（内含锁屏/QS 的 wifi 副本），必须只取
                    // 与信号条同一行、且在其右侧（宽松，容忍网速文本隐现
                    // 造成的整体平移）的那一个/一组。y 差比 x 差稳定得多。
                    List<View> row = new ArrayList<>();
                    for (View w : found) {
                        if (Math.abs(yOnScreen(w) - hy) <= 60
                                && xOnScreen(w) >= hx - 80) {
                            row.add(w);
                        }
                    }
                    if (!row.isEmpty()) {
                        slots = row;
                        break;
                    }
                }
                ViewParent p = node.getParent();
                node = (p instanceof View) ? (View) p : null;
            }
            // 最后兜底：从整棵窗口树找，仍用同一组同行/右侧约束排除 QS 副本。
            // 容器链因 vivo 版本变化而断开时，5G 不至于彻底不出现。
            if (slots.isEmpty() && root != null) {
                List<View> all = new ArrayList<>();
                collectDescendants(root, "ModernStatusBarWifiView", 0, all);
                for (View w : all) {
                    if (Math.abs(yOnScreen(w) - hy) <= 60
                            && xOnScreen(w) >= hx - 80) {
                        slots.add(w);
                    }
                }
                if (!slots.isEmpty()) diag("wifi slot found via full-tree fallback");
            }
            if (slots.isEmpty()) {
                diag("wifi slot NOT FOUND under host/root");
                return;
            }
            lastSlotsCount = slots.size();
            remember(root, host);

            // ⚠ 2026-11-10 岛激活豁免（双保险，REASSERT 已挡一道）：
            // 岛动画期间 vivo 会临时隐藏/移动 wifi 槽位做让位，此时任何
            // VISIBLE/GONE/装图干预都会和动画互相覆盖，偶发打乱布局时序
            //（表现为「岛出现后间距丢」）。岛激活期间直接不动槽位，
            // 岛消失后下一轮立即恢复正常接管。
            if (StatusBarInsets.islandActive) {
                traceS("SLOT skip: island active");
                return;
            }

            // ⚠ 容器为 visibleState=ICON 的 wifi 槽位固定预留 71px，压 GONE 和
            // 把子树宽高归零都躲不掉（真机：开 Wi-Fi 比关 Wi-Fi 左移 83px）。
            // 所以两态分开处理：
            //   开 Wi-Fi —— 让 vivo 的 wifi 视图正常 VISIBLE 占位，只把它的
            //                图标 drawable 换成主题包扇形（真正的「接管 WiFi」）；
            //   关 Wi-Fi —— 压 GONE 让出布局，5G 由宿主画。
            final boolean wifiOn = NetState.wifiOn();
            takeoverActive = !wifiOn;   // guard 只在关 Wi-Fi 时拦 vivo 的反向操作
            for (View slot : slots) {
                if (!WIFI_TAKEOVER.containsKey(slot)) {
                    WIFI_TAKEOVER.put(slot, Boolean.TRUE);
                    WIFI_ORIG_VIS.put(slot, slot.getVisibility());
                    WIFI_ORIG_ALPHA.put(slot, slot.getAlpha());
                }
                if (wifiOn) {
                    restoreWifiVisibility(slot);
                    installWifiGlyph(slot);
                } else {
                    if (slot.getVisibility() != View.GONE) slot.setVisibility(View.GONE);
                    clearWifiGlyph(slot);
                }
                stateLog(slot);
            }
            // vivo 重建视图后，旧实例不再属于当前状态栏：解除登记即可
            //（guard 只对登记中的视图生效，不会误伤任何其它 View）。
            StringBuilder sb = new StringBuilder("SLOT n=" + slots.size()
                    + " wifiOn=" + wifiOn + " hostVis=" + host.getVisibility());
            for (View s : slots) {
                sb.append(" [vis=").append(s.getVisibility())
                        .append(" a=").append(s.getAlpha())
                        .append(" w=").append(s.getWidth())
                        .append(" x=").append(xOnScreen(s))
                        .append(" tx=").append(s.getTranslationX()).append("]");
            }
            traceS(sb.toString());
            for (View w : new ArrayList<>(WIFI_TAKEOVER.keySet())) {
                if (!slots.contains(w)) WIFI_TAKEOVER.remove(w);
            }
        } catch (Throwable t) {
            Safety.fail("wifi-slot", t);
        }
    }

    /** 开 Wi-Fi：只撤销我们自己的 GONE/alpha，其余状态流转交回 vivo */
    private static void restoreWifiVisibility(View slot) {
        // ⚠ 2026-11-10 修复「wifi 图标消失」：vivo 岛动画会把 wifi 槽设成
        // INVISIBLE(4)（真机 trace: vis=4 残留，x 从 1111 漂到 203）。
        // 旧代码只认 GONE：`getVisibility()==View.GONE` 才恢复 → INVISIBLE
        // 永久残留，wifi 图标从此消失。开 Wi-Fi 时槽位本就该 VISIBLE 占位
        //（我们的设计），任何非 VISIBLE 状态都恢复到 VISIBLE。
        if (slot.getVisibility() != View.VISIBLE) slot.setVisibility(View.VISIBLE);
        if (slot.getAlpha() != 1f) slot.setAlpha(1f);
        // ⚠ 2026-11-10 v13g：复位岛让位动画残留的 translationX。
        // 实机 trace：岛消失后 wifi 槽 tx=-574 永久残留（vivo 复位动画未执行），
        // 槽位从 x=1111 漂到 x=203，wifi 图标消失。这里在岛消失后的接管
        // 路径里把 tx 归零 —— 只在 manageWifiSlot 里调用（islandActive=false
        // 才到达），岛激活期间不会碰。
        if (slot.getTranslationX() != 0f) slot.setTranslationX(0f);
        ImageView icon = wifiIcon(slot);
        if (icon != null) {
            if (icon.getVisibility() != View.VISIBLE) icon.setVisibility(View.VISIBLE);
            if (icon.getAlpha() != 1f) icon.setAlpha(1f);
            if (icon.getTranslationX() != 0f) icon.setTranslationX(0f);
        }
    }

    /**
     * 现场枚举 wifi 槽位里所有可能的图标 ImageView。
     *
     * ⚠ 不能用 WIFI_ICONS 的缓存：真机发现 Wi-Fi 关→开之后 vivo 会重建
     * wifi_signal 子 View（或换用叠放的另一个 ImageView），缓存仍指向旧实例，
     * installWifiGlyph 于是把扇形装到一个已经不显示的 View 上，屏幕上闪回
     * 主题包的原生位图（64x45、发虚），而我们的矢量是 52x39（v2_on1 对比
     * v2_s_on1，见 out/shots/_v2_glyph_cmp.png）。每 400ms 现场遍历一棵
     * 几层深的小子树，成本可忽略，但能保证重建/换实例后立刻重新接管。
     */
    private static List<ImageView> wifiIcons(View wifi) {
        List<View> found = new ArrayList<>();
        collectDescendants(wifi, "AlphaOptimizedImageView", 0, found);
        List<ImageView> res = new ArrayList<>();
        for (View v : found) {
            if (v instanceof ImageView) res.add((ImageView) v);
        }
        if (res.isEmpty()) {
            View f = findWifiSignalView(wifi, 0);
            if (f instanceof ImageView) res.add((ImageView) f);
        }
        return res;
    }

    /** 把主题包扇形装进 vivo 的 wifi_signal ImageView（幂等，vivo 覆盖就重装） */
    private static void installWifiGlyph(View slot) {
        List<ImageView> icons = wifiIcons(slot);
        if (icons.isEmpty()) { diag("wifi icon view not found in slot"); return; }
        for (ImageView icon : icons) {
            // ⚠ 2026-11-16 v37b 修「wifi 左边被切」：
            // WIFI_DX=-8 把扇形左移后，墨迹左缘超出 ImageView bounds，
            // drawable 内 clipRect 已放宽 ±10，但 **父容器 clipChildren=true**
            // 仍会把越界部分切掉（用户实报「wifi 左边被切了一部分」）。
            // 信号宿主那边 applyStack 已有同款放宽，这里补上。
            // ⚠ 2026-11-21：复用 unclipWifiIcon（8 层 + clipToOutline），
            // 与 reassertWifiGlyphs / drawable guard 两条活路径保持一致。
            unclipWifiIcon(icon);

            Drawable cur = icon.getDrawable();
            if (cur instanceof StackedBarsDrawable && ((StackedBarsDrawable) cur).isWifiOnly()) {
                StackedBarsDrawable d = (StackedBarsDrawable) cur;
                d.setAlpha(255);
                d.setColor(StatusBarColor.resolve(icon));
                WIFI_OWNED.put(icon, "WIFI");
                continue;
            }
            StackedBarsDrawable d = StackedBarsDrawable.wifiOnly();
            if (cur != null) d.setWifiLevel(cur.getLevel());
            d.setColor(StatusBarColor.resolve(icon));
            // ⚠ 2026-11-10 v18.5：包 IN_GUARD —— 否则这次 setImageDrawable
            // 会被 drawable guard 当成「vivo 原生图」再劫持替换成新扇形，
            // 造成自伤替换（每次 new 新对象 → 高频重绘 → 乱飞）。
            IN_GUARD.set(Boolean.TRUE);
            try {
                icon.setImageDrawable(d);
            } finally {
                IN_GUARD.set(Boolean.FALSE);
            }
            WIFI_OWNED.put(icon, "WIFI");
        }
    }

    /** 关 Wi-Fi：清掉我们装在槽位里的扇形，避免残留 */
    private static void clearWifiGlyph(View slot) {
        for (ImageView icon : wifiIcons(slot)) {
            Drawable cur = icon.getDrawable();
            if (cur instanceof StackedBarsDrawable && ((StackedBarsDrawable) cur).isWifiOnly()) {
                WIFI_OWNED.remove(icon);
                try { icon.setImageDrawable(null); } catch (Throwable ignored) {}
            }
        }
    }

    /** 还原一个被我们接管的 wifi 视图（visibility / alpha 交回 vivo 的值） */
    private static void restoreWifi(View wifi) {
        WIFI_TAKEOVER.remove(wifi);
        for (ImageView icon : wifiIcons(wifi)) {
            WIFI_OWNED.remove(icon);
            // 清掉上一代实现可能留在 wifi icon 上的字样 drawable
            if (icon.getDrawable() instanceof StackedBarsDrawable) {
                try { icon.setImageDrawable(null); } catch (Throwable ignored) {}
            }
        }
        Integer orig = WIFI_ORIG_VIS.remove(wifi);
        Float origA = WIFI_ORIG_ALPHA.remove(wifi);
        if (orig != null && wifi.getVisibility() != orig) {
            wifi.setVisibility(orig);
        }
        if (origA != null && wifi.getAlpha() != origA) {
            wifi.setAlpha(origA);
        }
    }

    /** 每 2s 一次的完整状态日志：一次部署就能看清接管链路卡在哪一环 */
    private static volatile long lastStateLogAt;
    private static void stateLog(View wifi) {
        long now = android.os.SystemClock.uptimeMillis();
        if (now - lastStateLogAt < 2000) return;
        lastStateLogAt = now;
        if (sinkRef == null) return;
        sinkRef.log(Log.INFO, TAG, "wifi-slot state: takeover=" + takeoverActive
                + " slots=" + lastSlotsCount + " mode=" + (lastWifiMode ? "WIFI" : lastRenderedLabel)
                + " wifi@" + xOnScreen(wifi) + "," + yOnScreen(wifi)
                + " vis=" + wifi.getVisibility()
                + " | " + NetState.diagnose());
    }

    /** 槽位定位诊断（限频 5s，走 LSPosed 模块日志） */
    private static volatile long lastDiagAt;
    private static void diag(String msg) {
        // ⚠ 以前 label==null 直接静默，恰恰把「真值链断了」这个最需要的信息
        // 吞掉了。现在无论成功失败都打，并附上 NetState 全链路状态。
        long now = android.os.SystemClock.uptimeMillis();
        if (now - lastDiagAt < 5000) return;
        lastDiagAt = now;
        if (sinkRef != null) sinkRef.log(Log.INFO, TAG, "wifi-slot: " + msg
                + " | " + NetState.diagnose());
    }

    private static int yOnScreen(View v) {
        try {
            int[] loc = new int[2];
            v.getLocationOnScreen(loc);
            return loc[1];
        } catch (Throwable t) {
            return 0;
        }
    }

    /* ---------------- 字样重申（对抗 vivo 的延迟 INVISIBLE） ---------------- */

    /**
     * 2026-11-04：改为**弱引用**。以前 lastRoot 是强引用，等于把整棵
     * StatusBarWindowView（含所有图标、Drawable、Context）永久钉在堆上；
     * SystemUI 每重建一次窗口就多钉一棵，是模块最明显的内存增长来源。
     * ⚠ 2026-11-16 v37b：单 root 引用升级为 ROOTS 集合（桌面+锁屏各一棵），
     * 见下。lastHostRef 仍是单锚（REASSERT 的宿主，只有桌面那棵有信号卡）。
     */
    private static volatile java.lang.ref.WeakReference<View> lastHostRef;

    /** ⚠ 2026-11-16 多 root：桌面+锁屏是两棵不同的 StatusBarWindowView */
    private static final java.util.Set<View> ROOTS =
            java.util.Collections.newSetFromMap(new java.util.WeakHashMap<View, Boolean>());

    private static View rootRef() {
        // 任意一个还 attach 的 root（WIFI_SWEEP 需要；取第一个可用的）
        for (View r : ROOTS) {
            if (r != null && r.isAttachedToWindow()) return r;
        }
        // 清理全部失效（弱键可能已回收，但显式清一遍免得膨胀）
        ROOTS.clear();
        return null;
    }

    /** 全部 root（WIFI_SWEEP 需要逐一扫描桌面+锁屏副本） */
    private static java.util.List<View> allRoots() {
        java.util.List<View> out = new java.util.ArrayList<>();
        for (View r : ROOTS) {
            if (r != null && r.isAttachedToWindow()) out.add(r);
        }
        if (out.size() != ROOTS.size()) {
            // 清掉失效项
            ROOTS.clear();
            ROOTS.addAll(out);
        }
        return out;
    }
    private static View hostRef() {
        return lastHostRef == null ? null : lastHostRef.get();
    }
    private static void remember(View root, View host) {
        if (root != null) ROOTS.add(root);
        if (host != null) lastHostRef = new java.lang.ref.WeakReference<>(host);
        ensureWifiSweep();
    }

    /** 本轮真正渲染进宿主 drawable 的模式，用于判断状态是否已切换 */
    private static volatile boolean lastWifiMode;
    private static volatile String lastRenderedLabel;
    private static final android.os.Handler MAIN =
            new android.os.Handler(android.os.Looper.getMainLooper());

    /**
     * 稳态重申（800ms，状态变化走 refresh 立即重画）。
     *
     * ⚠ 2026-11-04 修「有时候信号会无故消失」：vivo 在网络切换 / SIM 变化 /
     * 视图重建时会新建 ImageView 但**不重发 setLevel**（等级没变就不推），
     * 于是新宿主上没有我们的 drawable；另一种情况是重建后的 mobile 容器
     * 被上一轮 sweep 误判成「第二张卡」压成 GONE。两者都表现为信号凭空消失。
     * 这里每轮检查宿主的 drawable / 可见性，不对就立刻全量重画自愈。
     */
    private static final Runnable REASSERT = new Runnable() {
        @Override
        public void run() {
            // ⚠ 2026-11-10 熔断后停链：Safety.tripped() 后所有接管已停止，
            // 继续 800ms 空转只浪费主线程队列。窗口树销毁/熔断都停，
            // 新 root 出现时由 refresh() 重新拉起。
            if (Safety.tripped()) {
                synchronized (SWEEP_LOCK) { reassertScheduled = false; }
                return;
            }
            View root = rootRef();
            if (root == null || !root.isAttachedToWindow()) {
                synchronized (SWEEP_LOCK) { reassertScheduled = false; }
                return;   // 窗口树已销毁，停链；新视图由 refresh() 重新拉起
            }
            // ⚠ 2026-11-05 修复「不充电后信号时不时消失」：旧逻辑 host 锚点
            //（lastHostRef 弱引用）一旦因 vivo 重建视图而脱离窗口，就直接停链，
            // 新创建的信号卡既不在 LEVELS 里、又没被重新锚定 → 永远不再被画/修复，
            // 信号看起来就凭空消失。现在改为：host 失效时从窗口树重新认主信号卡
            // 并续上循环，而不是停摆。
            View host = hostRef();
            boolean reanchored = false;
            if (host == null || !host.isAttachedToWindow()) {
                host = findPrimaryMobile(root);
                if (host == null) {
                    synchronized (SWEEP_LOCK) { reassertScheduled = false; }
                    return;   // 当前确实没有可见信号卡，停链等下次 attach
                }
                lastHostRef = new java.lang.ref.WeakReference<>(host);
                reanchored = true;
            }
            // ⚠ 2026-11-06 修「桌面正常、锁屏信号消失」：OWNED 里有两套信号
            // 宿主（桌面/锁屏副本），REASSERT 只检查锚定的一个；锁屏显示的那套
            // alpha 恒为 0 却无人自愈，于是 broken=false 但整块信号条透明。
            // 每轮先全量扫一遍，只拉回 vis/alpha + invalidate，不触发 refresh。
            // ⚠ 2026-11-16 CPU 优化：降频到每 3 轮（2.4s）一次。
            // OWNED 通常只有 2~4 个实例，遍历本身很轻；但每轮调
            // isAttachedToWindow/getWindowVisibility/alpha 也在主线程累积。
            // 2.4s 的恢复延迟在「信号消失」场景仍远小于用户感知阈值。
            long nowMsHeal = android.os.SystemClock.uptimeMillis();
            if (nowMsHeal - sLastHealAllAt > 2400L) {
                sLastHealAllAt = nowMsHeal;
                int healed = healAllHosts();
                if (healed > 0) {
                    traceS("HEAL-ALL fixed=" + healed + " owned=" + OWNED.size());
                }
            }
            boolean broken = false;
            if (host instanceof ImageView) {
                Drawable d = ((ImageView) host).getDrawable();
                broken = !(d instanceof StackedBarsDrawable);
            }
            if (!broken && (host.getVisibility() != View.VISIBLE || host.getAlpha() < 0.99f)) {
                broken = true;
            }
            // ⚠ 2026-11-10 v13k/v13o/v13q/v14/v14.1：坐标异常自愈。
            // ⚠ v14.1：判据从「离屏」扩大为「明显错位」——
            // 实机：右簇被 vivo 让位左推后 wifi 停在 x=777（正常 ~1084），
            // 没离屏但明显错位，hx<-50 判定永远抓不到；而锚定 host 在
            // -3xxx 又被 v14 的 windowVisibility 过滤误伤（skip 日志刷屏）。
            // v14.1 两处都修：去掉窗口过滤（reset 不可见窗口副本无副作用，
            // 但能 cancel 它身上还在跑的让位动画，正是持续负增的源头），
            // 并把 wifi 槽错位自愈也加上（见 manageWifiSlot）。
            if (ISLAND_SELFHEAL_ENABLED && !broken) {
                int hx = xOnScreen(host);
                boolean offscreen = hx < -50 || hx > 2000;
                if (offscreen) {
                    long now = android.os.SystemClock.uptimeMillis();
                    if (now - sLastSelfHealAt < 5000L) {
                        traceS("REASSERT offscreen cooldown x=" + hx);
                    } else {
                        sLastSelfHealAt = now;
                        traceS("REASSERT offscreen x=" + hx);
                        // ⚠ v16：治本 —— 调 vivo 自己的 animateShowStatusBar
                        // 强制复位岛状态机（mStatusBarHideForIsland=false +
                        // 右簇完整复位动画）。v13~v15 手动清 tx 全失败：
                        // 实机 tx 恒 0，但 wifi 停 x=777、信号屏幕外 ——
                        // vivo 状态机卡在 true 每轮重排让位位，清 tx 只是
                        // 对抗。让 vivo 自己复位才从根上结束。
                        boolean reset = StatusBarInsets.forceIslandReset();
                        try {
                            traceS("force island reset=" + reset
                                    + " x=" + xOnScreen(host));
                        } catch (Throwable ignored) {
                        }
                        // ⚠ 严防自喂循环：不 requestLayout、不触发 refresh。
                    }
                }
            }
            // ⚠ 2026-11-16 CPU 优化：稳态日志频控 —— 轮询 800ms，但稳态
            // （broken=false 且 wifi/label 未变）只每 30s 打一条遥测，
            // 变化时立即打一条，保证诊断信息不丢。
            final boolean wifi = NetState.wifiOn();
            final String label = wifi ? null : NetState.label();
            final boolean changed = wifi != lastWifiMode || !sameText(label, lastRenderedLabel);
            if (broken || changed) {
                if (broken) {
                    // 重建后把其它可见信号卡收掉（双卡第二条合并进主卡），
                    // 避免 vivo 重建出的第二张卡残留系统原生图标。
                    if (reanchored) suppressStraySecondaries(root, host);
                    // 先走一次全量 refresh（正常路径能补齐 layout / 双卡）；
                    // 若 vivo 没重发 setLevel 导致 refresh 根本找不到宿主，
                    // 再直接把 drawable 重建到这个仍然 attached 的 host 上。
                    refresh(sinkRef);
                    // ⚠ 2026-11-06 修「信号又消失」：真机 trace 稳态为
                    //   REASSERT broken=true vis=0 a=0.0 draw=StackedBarsDrawable
                    //   REFRESH → STACK host=… w=75x50 need=75x50 vis=0 a=0.0
                    // 每 800ms 都判 broken 并跑 refresh，却始终不恢复。根因是
                    // 信号 ImageView 的 alpha 被压成 0 后 vivo 不再恢复，而
                    // refresh() 只重建 drawable、不碰 alpha；healHost() 虽会把
                    // alpha 拉回 1，却只在「refresh 后 drawable 仍不是
                    // StackedBarsDrawable」时才调用 —— refresh 每次都装好了
                    // drawable，于是 healHost 永远不跑，信号条画在 alpha=0 的
                    // 宿主上整块透明，看起来就是凭空消失。
                    // 这里在 broken 路径无条件恢复宿主 vis/alpha，补上漏修；
                    // 只动宿主自身状态，不改布局、不碰其它视图。
                    if (host.getVisibility() != View.VISIBLE) host.setVisibility(View.VISIBLE);
                    if (host.getAlpha() < 0.99f) host.setAlpha(1f);
                    if (host instanceof ImageView) {
                        Drawable after = ((ImageView) host).getDrawable();
                        if (!(after instanceof StackedBarsDrawable)) {
                            healHost(host, wifi, label);
                        }
                    }
                    ensureReassert();   // refresh 找不到宿主时会停链，这里补回来
                    return;
                }
                refresh(sinkRef);   // 内部会 removeCallbacks + 重新续期
                return;
            }
            // 稳态：wifi 布局/可见性完全交还 vivo —— 我们只保证 drawable 是扇形
            //（guard 参数劫持 + WIFI_SWEEP 兜底）。
            // ⚠⚠ 2026-11-10 v18.6 根治乱飞：不再调用 manageWifiSlot。
            // manageWifiSlot 每 800ms 强制 setVisibility(VISIBLE) +
            // setTranslationX(0) + setAlpha(1)，而 vivo 会频繁隐藏/移动
            // wifi 槽（net speed 文本显隐、信号刷新、重建），我们改回后
            // vivo 下一帧又改走 → 亚秒级拉锯 = 肉眼「乱飞」（连拍 1s
            // 间隔恰好采样不到，用户实测确认）。
            // 布局归 vivo，图标归我们（guard）→ 无竞争。
            // ⚠ 2026-11-16 CPU 优化：稳态遥测 30s 限频，避免每 800ms
            // 做字符串拼接（hot path 只留 volatile 比较 + 一次 uptimeMillis）。
            long nowMs = android.os.SystemClock.uptimeMillis();
            if (nowMs - sLastReassertLogAt > 30_000L) {
                sLastReassertLogAt = nowMs;
                String draw2 = "n/a";
                if (host instanceof ImageView) {
                    android.graphics.drawable.Drawable dd2 = ((ImageView) host).getDrawable();
                    draw2 = dd2 == null ? "null" : dd2.getClass().getSimpleName();
                }
                traceS("REASSERT steady host=" + System.identityHashCode(host)
                        + " vis=" + host.getVisibility() + " a=" + host.getAlpha()
                        + " draw=" + draw2
                        + " x=" + xOnScreen(host) + " tx=" + host.getTranslationX()
                        + " wifi=" + wifi + " label=" + label);
            }
            MAIN.postDelayed(this, 800);   // 唯一的续期点
        }
    };

    /**
     * 这张信号卡是不是「已经废掉的旧实例」。
     *
     * 判据：脱离窗口 / 自身不可见 / ModernStatusBarMobileView 容器不可见或已被压成
     * 0 宽且 alpha 0。关 Wi-Fi、切网络制式（4G↔5G）时 vivo 会重建信号卡，旧卡会
     * 保留在 LEVELS 里一段时间；若把它当成宿主，真卡就会被当作「第二张卡」压制，
     * 屏幕上一个信号都不剩 —— 这就是「关一下 Wi-Fi，信号直接消失」。
     */
    private static boolean deadCard(View v) {
        if (v == null || !v.isAttachedToWindow()) return true;
        if (v.getVisibility() != View.VISIBLE) return true;
        View mob = findAncestor(v, "ModernStatusBarMobileView", 6);
        if (mob != null) {
            if (mob.getVisibility() != View.VISIBLE) return true;
            if (mob.getAlpha() == 0f) return true;
            if (mob.getWidth() == 0) return true;
        }
        // ⚠ 2026-11-13：alpha 归零的卡一律算死卡，不再要求「且 width==0」。
        // 实机 bug：被 suppress 清过 alpha 的卡，restoreTree 已把宽度恢复成
        // 75，旧判据就认它是活卡 → 选成宿主 → 整块透明、信号消失。
        if (v.getAlpha() == 0f) return true;
        return v.getWidth() == 0;
    }

    /** 从窗口树找当前可见的主信号卡（最左的 ModernStatusBarMobileView）。 */
    private static View findPrimaryMobile(View root) {
        if (root == null) return null;
        List<View> cards = new ArrayList<>();
        collectDescendants(root, "ModernStatusBarMobileView", 0, cards);
        View best = null;
        int bestX = Integer.MAX_VALUE;
        for (View c : cards) {
            if (!c.isAttachedToWindow() || c.getVisibility() != View.VISIBLE) continue;
            int x = xOnScreen(c);
            if (x < bestX) { bestX = x; best = c; }
        }
        return best;
    }

    /**
     * 重建后把除 host 之外的其它可见信号卡收掉（双卡第二条合并进主卡）。
     * ⚠ 只在「与 host 同一 StatusIconContainer」内收，避免误伤桌面/锁屏另一套
     * 状态栏里的主卡（两者可能挂在同一个 StatusBarWindowView 根下）。
     */
    private static void suppressStraySecondaries(View root, View host) {
        try {
            View container = findAncestor(host, "StatusIconContainer", 8);
            if (container == null) return;   // 找不到容器就不动，宁可不收也别误伤
            List<View> others = new ArrayList<>();
            collectDescendants(container, "ModernStatusBarMobileView", 0, others);
            for (View o : others) {
                if (o != host && o.isAttachedToWindow()
                        && o.getVisibility() == View.VISIBLE) {
                    suppress(o, sinkRef);
                }
            }
        } catch (Throwable ignored) {}
    }
    private static volatile boolean reassertScheduled;

    private static void ensureReassert() {
        if (reassertScheduled && MAIN.hasCallbacks(REASSERT)) return;
        reassertScheduled = true;
        MAIN.removeCallbacks(REASSERT);
        MAIN.postDelayed(REASSERT, 400);
    }

    private static boolean sameText(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }

    /** wifi 视图里的图标 ImageView（类名 AlphaOptimizedImageView，箭头是普通 ImageView 可区分） */
    private static ImageView wifiIcon(View wifi) {
        List<ImageView> icons = wifiIcons(wifi);
        if (icons.isEmpty()) return null;
        ImageView icon = icons.get(0);
        return icon;
    }

    private static View findWifiSignalView(View v, int depth) {
        if (v == null || depth > 12) return null;
        if (v instanceof ImageView && v.getId() != View.NO_ID) {
            try {
                String n = v.getResources().getResourceEntryName(v.getId());
                if (n != null && n.contains("wifi_signal")) return v;
            } catch (Throwable ignored) {}
        }
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                View r = findWifiSignalView(vg.getChildAt(i), depth + 1);
                if (r != null) return r;
            }
        }
        return null;
    }

    /** 找类名含 name 的后代 View（深度 40：锁屏状态栏挂在窗口树深处，25 会漏） */
    private static void collectDescendants(View v, String name, int depth, List<View> out) {
        if (v == null || depth > 40) return;
        if (v.getClass().getName().contains(name)) { out.add(v); return; }
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                collectDescendants(vg.getChildAt(i), name, depth + 1, out);
            }
        }
    }

    /** 把非宿主的信号视图整块收成 0 宽 */
    private static void suppress(View v, LogSink sink) {
        try {
            if (v instanceof ImageView) {
                ((ImageView) v).setImageDrawable(null);
                v.setAlpha(0f);
            }
            View mobile = findAncestor(v, "ModernStatusBarMobileView", 6);
            suppressContainer(mobile != null ? mobile : v);
        } catch (Throwable t) {
            sink.log(Log.ERROR, TAG, "suppress failed: " + t);
        }
    }

    private static void suppressContainer(View container) {
        ViewGroup.LayoutParams lp = container.getLayoutParams();
        if (!SUPPRESSED.containsKey(container)) {
            SUPPRESSED.put(container, new int[]{lp != null ? lp.width : 0,
                    lp != null ? lp.height : 0,
                    container.getVisibility()});
        }
        // ⚠ 锁屏的 StatusIconContainer 对 GONE 子 View 仍按它的 measuredWidth
        // 参与排布（真机：第二卡 GONE 但宽 150，信号↔wifi 空出 176px）。
        // 所以除了 GONE，还必须把整棵子树的宽高压成 0，让容器测得 0。
        shrinkTree(container, 0);
        container.setAlpha(0f);
        if (container.getVisibility() != View.GONE) {
            container.setVisibility(View.GONE);
        }
    }

    /** 把被压制卡片的整棵子树宽高归 0；原值存 ORIG_LP，拔卡时由 restoreTree 还原 */
    private static void shrinkTree(View v, int depth) {
        if (v == null || depth > 12) return;
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                shrinkTree(vg.getChildAt(i), depth + 1);
            }
        }
        if (v instanceof ImageView) {
            try { ((ImageView) v).setImageDrawable(null); } catch (Throwable ignored) {}
        }
        try {
            ViewGroup.LayoutParams lp = v.getLayoutParams();
            if (lp != null) {
                if (!ORIG_LP.containsKey(v)) {
                    ORIG_LP.put(v, new int[]{lp.width, lp.height});
                }
                lp.width = 0;
                lp.height = 0;
                v.setLayoutParams(lp);
            }
        } catch (Throwable ignored) {}
    }

    private static void restoreTree(View v, int depth) {
        if (v == null || depth > 12) return;
        int[] o = ORIG_LP.remove(v);
        if (o != null) {
            try {
                ViewGroup.LayoutParams lp = v.getLayoutParams();
                if (lp != null) {
                    lp.width = o[0];
                    lp.height = o[1];
                    v.setLayoutParams(lp);
                }
            } catch (Throwable ignored) {}
        }
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                restoreTree(vg.getChildAt(i), depth + 1);
            }
        }
    }

    /** 把压制过的容器整棵子树 alpha 拉回 1（与 restoreTree 配套，2026-11-13） */
    private static void restoreAlpha(View v, int depth) {
        if (v == null || depth > 12) return;
        try {
            if (v.getAlpha() < 1f) v.setAlpha(1f);
        } catch (Throwable ignored) {
        }
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                restoreAlpha(vg.getChildAt(i), depth + 1);
            }
        }
    }

    /**
     * 被接管的 vivo wifi 槽位：整棵子树宽高归零（幂等、常驻）。
     *
     * 与 shrinkTree 的区别：这里不写 SUPPRESSED / ORIG_LP。wifi 视图是
     * 「永久让出布局」而非「临时压制第二张卡」，两套状态混在一起会让
     * restoreUnused() 误把 wifi 槽位还原。vivo 重建 lp / 重设 drawable 时，
     * 400ms 的 REASSERT 和 setVisibility 守卫都会再归零一次。
     */
    private static void zeroWifiSlot(View v, int depth) {
        if (v == null || depth > 12) return;
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                zeroWifiSlot(vg.getChildAt(i), depth + 1);
            }
        }
        if (v instanceof ImageView && ((ImageView) v).getDrawable() != null) {
            try { ((ImageView) v).setImageDrawable(null); } catch (Throwable ignored) {}
        }
        try {
            ViewGroup.LayoutParams lp = v.getLayoutParams();
            if (lp != null && (lp.width != 0 || lp.height != 0)) {
                lp.width = 0;
                lp.height = 0;
                v.setLayoutParams(lp);
            }
        } catch (Throwable ignored) {}
    }

    private static void unsuppress(View v) {
        View container = findAncestor(v, "ModernStatusBarMobileView", 6);
        restore(container != null ? container : v);
    }

    private static void restore(View container) {
        int[] orig = SUPPRESSED.remove(container);
        if (orig == null) return;
        restoreTree(container, 0);
        container.setAlpha(1f);
        container.setVisibility(orig.length >= 3 ? orig[2] : View.VISIBLE);
        // ⚠⚠ 2026-11-13 修「信号时不时消失」的根因：
        // suppress() 除了压容器，还把 ImageView 自身的 alpha 也清成 0
        // （v.setAlpha(0f)），但这里以前只恢复容器 alpha / 可见性，
        // ImageView 自己的 alpha 永远停在 0 —— 容器可见、drawable 也画了，
        // 整块却是透明的，屏幕上一个信号都没有。
        // 而且 deadCard() 当时判据是「alpha==0 且 width==0」，宽度被
        // restoreTree 恢复成 75 后就不算死卡了 → 这张 alpha=0 的卡继续被
        // 选成宿主 → 信号永久不可见。两卡交替被压就是「交替消失」。
        // 补：把整棵子树的 alpha 也拉回 1（只动我们压制过的容器内部）。
        restoreAlpha(container, 0);
    }

    /**
     * 恢复不再需要压制的容器。
     *
     * @param keep 应保持压制的容器（正常路径第二卡 + 锁屏兜底扫描第二卡）；
     *             不在集合内的旧压制条目一律还原（比如拔掉 SIM2 后）
     */
    private static void restoreUnused(java.util.Set<View> keep) {
        if (SUPPRESSED.isEmpty()) return;
        for (View c : new ArrayList<>(SUPPRESSED.keySet())) {
            if (!keep.contains(c)) restore(c);
        }
    }

    /** 把 ModernStatusBarMobileView 里的箭头子 View 收起 */
    private static void collapseArrows(View v, LogSink sink) {
        try {
            View mobile = findAncestor(v, "ModernStatusBarMobileView", 6);
            if (!(mobile instanceof ViewGroup)) return;

            ViewGroup vg = (ViewGroup) mobile;
            for (int i = 0; i < vg.getChildCount(); i++) {
                View child = vg.getChildAt(i);
                if (child == v) continue;
                String name = child.getClass().getName();
                if (name.contains("InOut") || name.contains("Arrow")) {
                    collapse(child);
                }
            }
        } catch (Throwable t) {
            sink.log(Log.ERROR, TAG, "collapseArrows failed: " + t);
        }
    }

    /** 收起单个 View：alpha=0 且宽高=0，并记录原始参数 */
    private static void collapse(View v) {
        if (v == null) return;
        try {
            if (v.getAlpha() != 0f) v.setAlpha(0f);

            ViewGroup.LayoutParams lp = v.getLayoutParams();
            if (lp == null) return;

            if (!ORIG_LP.containsKey(v)) {
                ORIG_LP.put(v, new int[]{lp.width, lp.height});
            }
            lp.width = 0;
            lp.height = 0;
            v.setLayoutParams(lp);
        } catch (Throwable ignored) {}
    }

    /** 向上查找类名包含 name 的祖先，最多 maxDepth 层 */
    private static View findAncestor(View v, String name, int maxDepth) {
        View cur = v;
        for (int i = 0; i < maxDepth && cur != null; i++) {
            if (cur.getClass().getName().contains(name)) return cur;
            android.view.ViewParent p = cur.getParent();
            cur = (p instanceof View) ? (View) p : null;
        }
        return null;
    }

    /** 日志接口，避免直接依赖 XposedModule 的 log 方法 */
    interface LogSink {
        void log(int priority, String tag, String msg);
    }

    /* ---------- 临时取证（信号消失排查，定位后删） ---------- */

    /**
     * Vector 的 log() 不进系统 logcat（实测），只能落文件。
     * SystemUI 对 /data/user_de/0/com.android.systemui/ 有写权限。
     */
    private static final String TRACE_S =
            "/data/user_de/0/com.android.systemui/bh_signal_trace.txt";

    private static void traceS(String msg) {
        // 开关文件控制：默认不落盘（稳态 800ms 一轮，关掉避免常驻 IO）
        if (!traceGate()) return;
        try {
            java.io.File f = new java.io.File(TRACE_S);
            if (f.length() > 256 * 1024) f.delete();
            java.io.FileWriter w = new java.io.FileWriter(f, true);
            try {
                w.write(android.os.SystemClock.uptimeMillis() + " " + msg + "\n");
            } finally {
                w.close();
            }
        } catch (Throwable ignored) {
        }
    }

    private static volatile long sTraceGateAt;
    private static volatile boolean sTraceGateOn;

    /** /data/local/tmp/bh_trace 存在才落盘；每 5s 复查一次，避免每轮 stat 文件 */
    private static boolean traceGate() {
        long now = android.os.SystemClock.uptimeMillis();
        if (now - sTraceGateAt > 5000L) {
            sTraceGateAt = now;
            sTraceGateOn = new java.io.File("/data/local/tmp/bh_trace").exists();
        }
        return sTraceGateOn;
    }
}

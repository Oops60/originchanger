package com.android.originchanger;

import android.os.SystemClock;
import android.view.View;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;

/**
 * 状态栏右侧图标之间的间距：信号簇 ↔ WiFi ↔ 电池，各加宽一点。
 *
 * 取证（iqoo15/decoded，SystemUI 资源与 smali）：
 *   res/layout/system_icons.xml
 *     StatusIconContainer(id/statusIcons)  width=0dp weight=1
 *         android:paddingEnd="@dimen/vivo_signal_cluster_battery_padding"  (= 3.0dp)
 *     VivoBatteryMeterView(id/battery)     wrap_content
 *   ⇒ **图标簇 → 电池** 的距离就是 statusIcons 的 paddingEnd。
 *
 *   StatusIconContainer 构造里：
 *     mIconSpacing = getDimensionPixelSize(R.dimen.vivo_status_icons_space_os5_0)  (= 3.0dp)
 *   calculateIconTranslations()（onMeasure 内部调用）从右边界往左排图标，
 *   每摆完一个就 `x -= measuredWidth + mIconSpacing`，**最后一个不加**。
 *   ⇒ **图标 ↔ 图标** 的距离就是 mIconSpacing。
 *
 *   两者都是 3.0dp，所以 vivo 本来就把「电池前」和「图标之间」取同一个值，
 *   这里也按同一个增量一起加，间距体系不变形。
 *
 * hook 点选 onMeasure 前置（public final，vivo 版签名与 AOSP 一致）：
 *   1) 改 mIconSpacing 必须在 calculateIconTranslations() 之前落地，onMeasure 入口正好；
 *   2) onConfigurationChanged 会走 reloadDimens$3() 把 mIconSpacing 重置回 3dp，
 *      每帧比对一次就能自动补回，不用另 hook 配置变更；
 *   3) 只在值不同的时候写，稳定后热路径就是两次 int 比较，没有额外开销。
 *
 * 生效范围：状态栏 + 锁屏状态栏。
 *   两份用的都是同一个 res/layout/system_icons.xml，初始 paddingEnd 与
 *   mIconSpacing 相同，共用一组 want 值。判据见 isTarget()。
 *   控制中心（QS）不走这个类，不受影响。
 */
final class IconSpacing {

    private static final String TAG = "BH-Gap";
    private static final String CLS_CONTAINER =
            "com.android.systemui.statusbar.phone.StatusIconContainer";

    /**
     * 图标之间（信号 ↔ WiFi，以及同容器内的其它图标）额外加宽的 dp。
     *
     * ⚠ 2026-11-06 实测结论：**不要把这一项调大来拉开「信号↔WiFi」**。
     * 真机扫档（0.75→20px / 1.5→23 / 2.5→27 / 3.5→31 / 4.5→35）看似线性，
     * 但把常量直接定成 3.5dp 后，同一版本重启间会从 31px 漂到 57px，
     * 再重启甚至 107px 且**信号条被 vivo 裁成残块** —— 因为
     * StatusIconContainer.calculateIconTranslations() 会在 onMeasure 内改动
     * mIconSpacing 并在总宽溢出时压缩/裁剪图标。基准随启动时机漂移，不可靠。
     * ⇒ 保持 0.75dp 原值；「信号↔WiFi」改由 StackedBarsDrawable.BARS_DX 在
     * 我们自己的 drawable 内左移信号条实现，完全不碰 vivo 布局。
     * iOS 参考（IMG_20261103_233552.jpg 归一化 2.20% 屏宽）= 31.7px。
     */
    /**
     * ⚠ 2026-12-03 改为 0（符合系统、不出 bug）。
     * 用户反馈状态栏信号↔WiFi 间距过大、不符合原生系统。原值 0.75dp 是为模拟
     * iOS 间距审美故意加的，但导致间距漂移（历史记录：调大曾漂到 57/107px 且
     * 信号条被裁）。归零 = 状态栏图标回到 vivo 原生 3dp 间距，完全符合系统、
     * 绝不变形。图标↔图标间距交由原生 StatusIconContainer 自己排，本模块不再干预。
     * iOS 那种间距若以后要，应走 StackedBarsDrawable.BARS_DX（自绘内左移），不碰布局。
     */
    private static final float EXTRA_ICON_DP = 0f;

    private static volatile long sIconReadAt = 0L;
    private static volatile float sIconExtra = -1f;   // -1 = 未覆盖

    /**
     * 运行时可调「图标 ↔ 图标」间距（dp）：/data/local/tmp/bh_extra_icon
     * 写一个浮点数（如 1.5）即覆盖默认值；删文件或内容非法则回退 EXTRA_ICON_DP。
     * 每 2s 复查一次，热路径只有一次 volatile 读。用于现场定量扫档，
     * 不必为每个候选值重新编译部署。
     */
    private static float iconExtraDp() {
        long now = android.os.SystemClock.uptimeMillis();
        if (now - sIconReadAt > 2000L) {
            sIconReadAt = now;
            try {
                java.io.File f = new java.io.File("/data/local/tmp/bh_extra_icon");
                if (f.exists() && f.length() > 0) {
                    byte[] b = new byte[(int) Math.min(12L, f.length())];
                    java.io.FileInputStream in = new java.io.FileInputStream(f);
                    try { in.read(b); } finally { in.close(); }
                    float v = Float.parseFloat(new String(b).trim());
                    sIconExtra = v < 0f ? 0f : (v > 8f ? 8f : v);
                } else {
                    sIconExtra = -1f;
                }
            } catch (Throwable ignored) {
                sIconExtra = -1f;
            }
        }
        return sIconExtra >= 0f ? sIconExtra : EXTRA_ICON_DP;
    }
    /**
     * 图标簇 ↔ 电池额外加宽的 dp。
     * 目标同样是 iOS 的 1.97% 屏宽 = 28.4px。
     * 实测：+1.25dp 时 wifi..电池 到 33px（偏大 4.6px），收到 +0.25dp。
     *
     * ⚠ 2026-11-05 19:11 电池整体放大 BATTERY_SIZE_SCALE=1.07 后，电池 pill 在
     * 自身 view 内居中，等比放大使左缘朝 WiFi 方向多探出约 (1.07-1)*26/2 ≈ 0.91dp，
     * 视觉上「WiFi↔电池」间隙被吃掉 ~0.91dp。故在 0.25dp 基础上补 0.91dp ≈ 1.15dp，
     * 把放大的那截间距还回去，恢复放大前 WiFi↔电池 的协调感。信号↔WiFi 不受影响。
     */
    /**
     * ⚠ 2026-12-03 改为 0（符合系统、不出 bug）。
     * 原值 1.15dp 是为补偿电池放大(BATTERY_SIZE_SCALE=1.07)吃掉的间隙而加的。
     * 用户要求状态栏符合原生系统，归零 = 图标簇↔电池回到 vivo 原生 3dp，
     * 完全符合系统。电池放大若仍吃间隙，应改 BATTERY_SIZE_SCALE 而非这里硬补。
     */
    private static final float EXTRA_BATTERY_DP = 0f;

    private static final int UNSET = Integer.MIN_VALUE;

    /** StatusIconContainer.mIconSpacing（public 字段，跨包仍需反射） */
    private static Field F_SPACING;
    /** BlockableLinearLayout.mIsTopStatusBar（public） */
    private static Field F_TOP;
    /** BlockableLinearLayout.mIsKeyguardStatusBar（public） */
    private static Field F_KG;

    /** 上次已落地的 extra（px）。变化时 post 一次 requestLayout，让新值立刻生效 */
    private static volatile int lastAppliedExtra = Integer.MIN_VALUE;

    /**
     * ⚠ 2026-11-10 修复「横屏偶尔大空隙」（v9 引入的累加缺陷）：
     * v9 改成「每次测量读当前值再叠加」，但 v9 自己写回的值会被下一帧读成
     * "当前值" → 每帧 +extra 不断累加（3 → 3.75 → 4.5 → 5.25…）。
     * vivo 只在 onConfigurationChanged（旋转/配置变更）时把 mIconSpacing /
     * paddingEnd 重置回资源常量 —— 于是横屏期间多次 measure 间距越加越大，
     * 表现为「横屏偶尔大空隙」；竖屏未爆只是被容器溢出压缩兜底。
     *
     * 正确做法：基准**直接读 vivo 资源常量**（vivo 自己重置也读这两个资源）：
     *   0x7f071464 = vivo_status_icons_space_os5_0        → mIconSpacing 基准 (3dp)
     *   0x7f0713fb = vivo_signal_cluster_battery_padding  → paddingEnd 基准 (3dp)
     * 目标 = 资源值 + extra 恒定。无论被累加 / 被重置 / 旋转多少次，
     * 每帧都收敛回同一个目标，绝不膨胀、绝不吃掉 vivo 的让位。
     * 资源读失败（跨版本 ID 漂移）→ 退回「当前字段值 + extra」防崩。
     *
     * ⚠ 2026-11-10 v10b 修正：RES_PAD_END 曾错配为 0x7f070c8d
     * （overflow_dot_radius，2.0sp，状态栏溢出圆点半径）——smali 里
     * reloadDimens 确实用它 setPaddingRelative，但那是 vivo 的复用习惯，
     * 不是「电池前间距」的语义基准；正确基准是布局 XML 用的
     * vivo_signal_cluster_battery_padding (0x7f0713fb, 3.0dp)。
     * 错配导致电池前间距被写成 2dp+extra，比正确值 3dp+extra 小 1dp(4px)。
     * 已对照 public.xml 核实：0x7f070c8d=overflow_dot_radius,
     * 0x7f0713fb=vivo_signal_cluster_battery_padding。
     */
    private static final int RES_SPACING = 0x7f071464;
    private static final int RES_PAD_END = 0x7f0713fb;

    private static int wantSpacing = UNSET;   // 最近一次写回的目标（资源值+extra）
    private static int wantPadEnd = UNSET;    // 最近一次写回的目标（资源值+extra）

    /**
     * 资源读失败时的 fallback 基准（2026-11-13 新增）。
     * 只锁定一次：首次读到的合理值当基准，之后恒定 `基准 + extra`。
     * 绝不再用「当前字段值 + extra」——那会把上一帧自己写回的值当基准，
     * 每帧多叠一次，最终胀到容器溢出、信号条被 vivo 裁掉。
     * -1 = 尚未锁定。
     */
    private static volatile int sFallbackBaseSpacing = -1;
    private static volatile int sFallbackBasePad = -1;

    /** 资源基准缓存（500ms 过期）；旋转后第一次读取自动刷新，与 reloadDimens 对齐 */
    private static volatile long sResReadAt = 0L;
    private static volatile int sBaseSpacing = -1;
    private static volatile int sBasePad = -1;

    /**
     * 一次性异常：跳过本帧，不永久熔断。
     * 旧实现任何异常都 disabled=true 整体停用，间距静默退回 3dp —— 也是
     * 「间距丢失」的一个来源。现在只跳过异常帧，下一帧正常就继续工作。
     * （若持续异常会每帧抛 —— 用限次熔断防刷屏：连续 8 次失败才停 5 分钟。）
     */
    private static int failCount = 0;
    private static volatile long failUntil = 0L;
    private static final int FAIL_MAX = 8;
    private static final long FAIL_BACKOFF_MS = 5 * 60 * 1000L;

    private IconSpacing() {}

    private static Field findField(Class<?> cls, String name) {
        for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (Throwable ignored) {
                // 继续往父类找
            }
        }
        return null;
    }

    static void install(XposedModule module, ClassLoader cl, final SignalStyler.LogSink sink) {
        try {
            Class<?> cls = Class.forName(CLS_CONTAINER, false, cl);
            F_SPACING = findField(cls, "mIconSpacing");
            F_TOP = findField(cls, "mIsTopStatusBar");
            F_KG = findField(cls, "mIsKeyguardStatusBar");

            Method m = cls.getDeclaredMethod("onMeasure", int.class, int.class);
            m.setAccessible(true);
            module.hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object self = chain.getThisObject();
                    if (self instanceof View) {
                        try {
                            apply((View) self);
                            failCount = 0;   // 成功一帧即清零
                        } catch (Throwable t) {
                            // 限次熔断：连续失败才短暂退避，不永久停用
                            failCount++;
                            if (failCount >= FAIL_MAX) {
                                failUntil = SystemClock.uptimeMillis() + FAIL_BACKOFF_MS;
                                failCount = 0;
                                sink.log(android.util.Log.WARN, TAG,
                                        "icon spacing backoff 5min: " + t);
                            }
                        }
                    }
                    return chain.proceed();
                }
            });

            sink.log(android.util.Log.INFO, TAG,
                    "hooked " + CLS_CONTAINER + " icon +" + EXTRA_ICON_DP
                            + "dp battery +" + EXTRA_BATTERY_DP + "dp");
        } catch (Throwable t) {
            sink.log(android.util.Log.WARN, TAG, "skip: " + t);
        }
    }

    private static void apply(View v) throws Throwable {
        if (F_SPACING == null) return;
        // 连续失败退避期内不做任何事
        if (SystemClock.uptimeMillis() < failUntil) return;
        if (!isTarget(v)) return;

        float d = v.getResources().getDisplayMetrics().density;
        int exIcon = Math.round(iconExtraDp() * d);
        int exBatt = Math.round(EXTRA_BATTERY_DP * d);
        // 调试覆盖值变化后主动重排一次（不会递归：重排后 exIcon 已相同，不再 post）
        if (exIcon != lastAppliedExtra) {
            lastAppliedExtra = exIcon;
            v.post(new Runnable() {
                @Override public void run() { v.requestLayout(); }
            });
        }

        // 岛激活期间全程跳过（vivo 动画持有这两个属性的写权，竞争必抖）
        if (StatusBarInsets.islandActive) return;

        // 基准直接读 vivo 资源常量（vivo 重置也读同一个资源）。
        // ⚠ 资源值缓存：getDimensionPixelSize 内部有 Resources 锁 + 表查找，
        // onMeasure 每帧调用是纯开销（横屏旋转时 measure 频繁）。资源值只在
        // 配置变更（旋转/字体/密度）时变化，缓存 500ms 足够，且旋转后第一次
        // 读取自然刷新 —— 与 vivo reloadDimens 的重置时序对齐。
        // 目标 = 资源值 + extra，恒定；无论当前字段被累加/重置成多少，
        // 每帧都收敛回同一目标 —— 消除 v9 的逐帧累加膨胀。
        final android.content.res.Resources res = v.getResources();
        long now = SystemClock.uptimeMillis();
        if (now - sResReadAt > 500L) {
            sResReadAt = now;
            int bs = -1, bp = -1;
            try {
                bs = res.getDimensionPixelSize(RES_SPACING);
            } catch (Throwable ignored) {}
            try {
                bp = res.getDimensionPixelSize(RES_PAD_END);
            } catch (Throwable ignored) {}
            sBaseSpacing = bs;
            sBasePad = bp;
        }
        int baseSpacing = sBaseSpacing, basePad = sBasePad;

        // 1) 图标之间的步进
        if (baseSpacing > 0) {
            int want = baseSpacing + exIcon;
            wantSpacing = want;
            int cur = F_SPACING.getInt(v);
            // 只朝目标收敛：当前值已经是目标（含被 vivo 重置为资源值）就不写
            if (cur != want) F_SPACING.setInt(v, want);
        } else {
            // ⚠⚠ 2026-11-13 修死循环膨胀（「信号被推出屏幕」的真正根源）：
            // 旧实现是 `want = cur + exIcon`，但 cur 就是上一帧自己写回的值，
            // 于是每帧多加一次 → 12 → 15 → 18 → 21 … 一直涨到容器溢出，
            // vivo 的 calculateIconTranslations() 就会压缩/裁掉信号条。
            // 现在改为**只缓存一次基准**：首次读到的合理值锁死为基准，
            // 之后永远 基准 + extra，绝不读自己写回的值当基准。
            int cur = F_SPACING.getInt(v);
            if (cur > 0) {
                if (sFallbackBaseSpacing <= 0 && cur <= 64) {
                    sFallbackBaseSpacing = cur;   // 首次：锁定基准（<=16dp 才算合理）
                }
                int base = sFallbackBaseSpacing > 0 ? sFallbackBaseSpacing : cur;
                int want = base + exIcon;
                wantSpacing = want;
                if (cur != want) F_SPACING.setInt(v, want);
            }
        }

        // 2) 图标簇到电池的留白（statusIcons 的 paddingEnd），同样恒定目标
        if (basePad >= 0) {
            int wantPad = basePad + exBatt;
            wantPadEnd = wantPad;
            int padEnd = v.getPaddingEnd();
            if (padEnd != wantPad) {
                v.setPaddingRelative(v.getPaddingStart(), v.getPaddingTop(),
                        wantPad, v.getPaddingBottom());
            }
        } else {
            // ⚠⚠ 2026-11-13 同款修复：cache 一次基准，绝不 padEnd + exBatt 累加。
            // 旧实现每帧 +exBatt，直到 200px 上限才停 —— 电池被越推越左，
            // 表现为「wifi 和电池间隙越来越大 / 整体挤成一团」。
            int padEnd = v.getPaddingEnd();
            if (padEnd >= 0 && padEnd <= 64) {
                if (sFallbackBasePad < 0) {
                    sFallbackBasePad = padEnd;   // 首次锁定基准（<=16dp 才算合理）
                }
                int base = sFallbackBasePad >= 0 ? sFallbackBasePad : padEnd;
                int wantPad = base + exBatt;
                wantPadEnd = wantPad;
                if (padEnd != wantPad) {
                    v.setPaddingRelative(v.getPaddingStart(), v.getPaddingTop(),
                            wantPad, v.getPaddingBottom());
                }
            }
        }
    }

    /**
     * 认状态栏与锁屏两份容器。
     *
     * mIsTopStatusBar / mIsKeyguardStatusBar 都由 setIconManagerID 写入：
     *   "Top_Status_Bar" -> mIsTopStatusBar
     *   "Keyguard"       -> mIsKeyguardStatusBar
     * 锁屏状态栏（vivo_keyguard_status_bar.xml）include 的也是同一个
     * res/layout/system_icons.xml，所以两份的 paddingEnd 与 mIconSpacing
     * 初始值完全一样，可以共用同一组 want 值。
     *
     * view 可能在 setId 之前先 measure 一次 —— 那一帧两个字段都还是 false，
     * 直接跳过；setId 之后自然命中。控制中心那份是
     * "MERGE_VIVO_QS_STATUS_CONTAINER_*"，两个字段都是 false，不会被碰到。
     */
    private static boolean isTarget(View v) {
        if (F_TOP == null && F_KG == null) return true;   // 字段都取不到时退化为全局生效
        try {
            if (F_TOP != null && F_TOP.getBoolean(v)) return true;
            if (F_KG != null && F_KG.getBoolean(v)) return true;
        } catch (Throwable ignored) {
            // 读失败按「不是目标」处理，绝不误伤 QS
        }
        return false;
    }
}

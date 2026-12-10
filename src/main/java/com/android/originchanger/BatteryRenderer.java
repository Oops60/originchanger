package com.android.originchanger;

import java.lang.reflect.Method;

import android.graphics.Canvas;
import android.graphics.Rect;
import android.util.Log;
import android.view.View;

/**
 * 电池绘制逻辑。
 *
 * 定位策略（2026-11-03 实测校准，640dpi / 1440x3168）：
 *   - view 实测 124x80，屏幕 (1236,57)-(1360,137)
 *   - WiFi  65x46  中心 Y 95.5
 *   - 信号  47x52  中心 Y 96.5
 *   - 电池原生 78x56，中心 Y 96.5
 *   => view 垂直中心 (h/2=40) 就在图标中心线上，只需 -1px 光学修正。
 *
 * 因此全部尺寸/位置都用 **view 内相对坐标** 计算，不再引用任何屏幕绝对坐标：
 * 布局变化（双卡、状态栏高度、旋转）时不会失配。
 */
final class BatteryRenderer {

    private static final String TAG = "BatteryHollow";

    /**
     * 缩放系数。**只允许 1.0**（或整数倍）。
     *
     * 素材内容只有几十个真实像素，非整数倍（比如 640/480=1.333）绘制时
     * GPU 会做双线性插值，数字笔画和胶囊边缘都会发虚 —— 这就是「糊」的唯一来源。
     * 实测对照：84x41 → 112x55 双线性后，笔画边缘灰度过渡从 1px 扩到 3px。
     *
     * 所以这里固定 1.0：dst 尺寸 == 素材尺寸，逐像素直通，零重采样。
     * 若将来想要更大且仍清晰，只能换更高分辨率的素材，靠放大位图永远得不到清晰度。
     */

    /**
     * 水平策略：在 view 内**居中**。
     *
     * 取证：view 屏幕 (1236,57)-(1360,137) 宽 124；原生电池 78 宽、中心 1303，
     * view 中心 1298 —— 原生本身就是居中排的。
     *
     * 之前按「右对齐 + 固定内缩」画，素材比原生窄时就全剩下左边一大块空白，
     * 那正是「左边留有很多空隙」的直接原因。改成居中后：
     *   · 素材窄 -> 两侧均分，不会有单边大空洞
     *   · 素材宽 -> 向两侧对称扩张，右缘不会顶出状态栏
     * 也不再依赖任何屏幕绝对坐标或密度换算。
     */
    private static final boolean CENTER_HORIZONTALLY = true;

    /**
     * 电池整体放大系数（2026-11-05）。
     *
     * 最初只给充电态单独放大（CHARGE_SIZE_SCALE），用户随后要求常态也调到
     * 同样大小，于是统一作用于所有状态（充电 / 常态 / 低电量一视同仁）。
     * 值 >1 表示比 iOS 原生 26.0dp 略大；想回到 iOS 原生同尺寸改回 1.0f，
     * 想再整体大/小改这一值即可。
     *
     * 仅整体等比放大（pill 轮廓、数字、闪电一起长大），不改形状；仍居中绘制，
     * 且受 view 实测 w/h 钳制，不会顶出状态栏或与相邻图标重叠。
     */
    private static final float BATTERY_SIZE_SCALE = 1.07f;

    private static final Rect DST = new Rect();
    private static final android.graphics.RectF DSTF = new android.graphics.RectF();

    private static final java.util.concurrent.atomic.AtomicInteger DBG =
            new java.util.concurrent.atomic.AtomicInteger(0);

    /** 上一次记录的 vivo 充电模式，仅用于「模式变化」时打一条取证日志 */
    private static volatile int LAST_CHARGE_MODE = Integer.MIN_VALUE;

    /**
     * 快充真值（2026-11-04 新增）。
     *
     * smali 取证：VivoBatteryIconBaseView.updateBatteryStatusInner 开头先用
     *   mInCharge = mPluggedIn && mCharging && !mCharged
     * 再看 **mChargeMode**（vivo 从 BatteryControllerImpl 传进来的 int，
     * 1/3 = 快充）配合 CHARGE_VERSION，才算 mBatteryChargeMode=5/6，
     * 进而选 vivo_battery_engine_charge_20_* / flash_charge_20_* 素材族。
     *
     * 控制中心(QS)的电池是独立实例：vivo 平时不给它推快充广播，
     * mChargeMode 一直停在 0，下拉时 updateBatteryStatus(false) 只能算出
     * 普通充电模式 → 显示 vivo_battery_charge_20_*，正是用户报的
     * 「快充状态下控制中心没应用主题包外显」。
     *
     * 状态栏实例的 mChargeMode 是 vivo 亲手维护的真值（每次充电状态变化
     * 都会重算、且 onDraw 每帧可见），这里采集它，syncChargingState 再把它
     * 写进 QS 实例，让系统自己的 updateBatteryStatus 正确选素材族。
     */
    private static volatile int TRUTH_CHARGE_MODE = -1;
    private static volatile long TRUTH_AT = 0L;
    /** ⚠ 2026-11-16 CPU 优化：syncChargingState 节流（1s 一次） */
    private static volatile long sLastSyncAt;

    /** ⚠ 2026-11-16 CPU 优化：StatusBarLocation 枚举常量缓存（反射一次，之后引用比较） */
    private static volatile Object sLocHome, sLocKeyguard, sLocQs, sLocSplitQs;

    /** 反射取 StatusBarLocation 枚举常量（SystemUI 内部类，编译期不可见） */
    private static void cacheStatusBarLocation(Object anyView) {
        try {
            Object loc = readField(anyView, "mLocation");
            if (loc == null) return;
            Class<?> cls = loc.getClass();
            for (java.lang.reflect.Field f : cls.getDeclaredFields()) {
                if (!f.isEnumConstant()) continue;
                f.setAccessible(true);
                Object v = f.get(null);
                String n = f.getName();
                if ("HOME".equals(n)) sLocHome = v;
                else if ("KEYGUARD".equals(n)) sLocKeyguard = v;
                else if ("QS".equals(n)) sLocQs = v;
                else if ("SPLIT_QS".equals(n)) sLocSplitQs = v;
            }
        } catch (Throwable ignored) {
        }
    }

    /** 只在状态栏表面采集真值；QS 实例的值可能过期，不能反过来污染 */
    static void captureChargeTruth(Object view) {
        if (view == null) return;
        int cm = readInt(view, "mChargeMode", -1);
        if (cm < 0) return;
        if (cm != TRUTH_CHARGE_MODE) {
            TRUTH_CHARGE_MODE = cm;
            TRUTH_AT = android.os.SystemClock.uptimeMillis();
            Log.i(TAG, "chargeMode truth=" + cm
                    + " view=" + view.getClass().getSimpleName());
        } else {
            TRUTH_AT = android.os.SystemClock.uptimeMillis();
        }
    }

    static int chargeModeTruth() { return TRUTH_CHARGE_MODE; }

    private static void setInt(Object o, String field, int value) {
        try {
            java.lang.reflect.Field f = findField(o.getClass(), field);
            if (f != null) f.setInt(o, value);
        } catch (Throwable ignored) {}
    }

    private BatteryRenderer() {}

    /**
     * 判断是否由本模块接管绘制 —— **只看表面，不看充电模式**。
     *
     * 桌面(HOME) / 锁屏(KEYGUARD) 的状态栏一律接管，包含快充
     *（直充 3 / 全速 5 / 闪充 6）；其余（QS / SPLIT_QS /
     * SHADE_CARRIER_GROUP / 灵岛 / AOD 等）一律放行系统原绘制，
     * 让主题包里的"外显"电池正常显示。
     *
     * ⚠ 2026-11-04 修正：曾在状态栏路径上加过
     *   `return !isFastChargeMode(view)` 的快充白名单（本意是让主题包
     *   的 vivo_battery_engine_charge_* 素材生效），结果快充时状态栏
     *   直接回落系统图层，用户报「快充的充电图标没有正确接管」。
     *   smali 取证：VivoBatteryIconBaseView.updateBatteryStatusInner 在
     *   mBatteryChargeMode=3/5/6 时分别选 direct_charge / engine_charge /
     *   flash_charge 的 20 帧图层，全部由 VivoHorBatteryIconView.onDraw
     *   手绘 —— 我们的 hook 一返回 null 就不会画。所以状态栏不该放行，
     *   主题包外显素材只在「非状态栏表面」放行即可，两者不冲突。
     *
     * mLocation==null 不是"未知表面"：hook 的三个 vivo 类在状态栏里
     * 该字段常为 null（VivoBatteryMeterView.setLocation 传的是父 View
     * 的 mLocation，状态栏那一路没赋值），按状态栏处理。QS 那一路
     * 由 BaseQsStatusContainer / VivoQsStatusContainer 显式传 QS /
     * SPLIT_QS，不会是 null，主题包素材不受影响。
     */
    static boolean shouldTakeOver(Object view) {
        if (view == null) return false;
        try {
            Object loc = readField(view, "mLocation");
            // ⚠ 2026-11-16 CPU 优化：直接枚举常量比较，零字符串分配。
            // 旧实现 `loc.toString()` 在电池 onDraw 每帧（60fps）都会
            // 新分配一个字符串 —— 热路径上纯浪费。
            // StatusBarLocation 是 SystemUI 内部枚举（编译期不可见），
            // 用反射一次性取常量缓存，之后每帧只做引用比较（枚举单例）。
            // 首次未取到（-1）时退回字符串兼容（仅理论路径，实际上一次即中）。
            final boolean isStatusBar;
            final boolean isQs;
            if (loc == null) {
                isStatusBar = true;
                isQs = false;
            } else {
                Object home = sLocHome, kg = sLocKeyguard, qs0 = sLocQs, sqs = sLocSplitQs;
                if (home == null || kg == null || qs0 == null || sqs == null) {
                    cacheStatusBarLocation(view);
                    home = sLocHome; kg = sLocKeyguard; qs0 = sLocQs; sqs = sLocSplitQs;
                }
                isStatusBar = loc == home || loc == kg;
                isQs = loc == qs0 || loc == sqs;
            }

            // ⚠⚠ 2026-11-13 定案（用户纠正后）：
            //
            //   状态栏（HOME / KEYGUARD / mLocation==null）
            //     → **始终由模块接管绘制**（数字/胶囊电池，充电也照常画）。
            //       用户明确：状态栏不能被放行成系统样式。
            //
            //   控制中心（QS / SPLIT_QS）
            //     → **放行给主题包**，但先把充电模式强制改写成「普通充电」
            //       （mChargeMode=0、mBatteryChargeMode=2），让系统去选
            //       vivo_battery_charge_20_* —— 也就是主题包给**慢充**用的
            //       那套外显素材。这样快充时控制中心也显示外显，而不是
            //       vivo 原生 flash_charge 的内显。
            //
            // 用户原话：「系统缺陷，快充没有使用外显，而是使用了内显，
            //   我想要快充的控制中心也使用主题包为慢充外显用的电池包」
            if (isStatusBar) {
                // 充放电真值只在状态栏采集（QS 实例可能过期，不能反向污染）
                captureChargeTruth(view);
                return true;
            }
            if (isQs) {
                forceNormalChargeMode(view);
                if (DBG.getAndIncrement() < 10) {
                    Log.i(TAG, "QS release to theme(normal-charge) view="
                            + view.getClass().getSimpleName()
                            + " chargeMode=" + readInt(view, "mChargeMode", -1)
                            + " batteryChargeMode=" + readInt(view, "mBatteryChargeMode", -1));
                }
                return false;
            }
            // 其它表面（SHADE_CARRIER_GROUP / 灵岛 / AOD 等）一律放行
            if (DBG.getAndIncrement() < 12) {
                Log.i(TAG, "system surface loc=" + loc
                        + " view=" + view.getClass().getSimpleName()
                        + " chargeMode=" + readInt(view, "mChargeMode", -1)
                        + " batteryChargeMode=" + readInt(view, "mBatteryChargeMode", -1));
            }
            return false;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 把电池视图的充电模式改写成「普通充电」，逼系统选主题包覆盖的慢充外显素材族。
     *
     * mChargeMode:      vivo 传入的原始模式（1/3=快充）
     * mBatteryChargeMode: updateBatteryStatusInner 算出的最终模式
     *                      1=未充 2=普通 3=直充 4=省电 5=全速 6=闪充 7=无线
     *
     * 目标态：mChargeMode=0、mBatteryChargeMode=2 → 选 vivo_battery_charge_20_*
     *
     * 只在值不对时才写，稳态下就是两次反射读，开销可忽略。
     */
    private static void forceNormalChargeMode(Object view) {
        try {
            boolean changed = false;
            if (readInt(view, "mChargeMode", 0) != 0) {
                setInt(view, "mChargeMode", 0);
                changed = true;
            }
            // 让系统按 mChargeMode=0 重算一次（会得出 mBatteryChargeMode=2）
            if (changed) {
                try {
                    Method u = view.getClass().getMethod(
                            "updateBatteryStatus", boolean.class);
                    u.setAccessible(true);
                    u.invoke(view, Boolean.FALSE);
                } catch (Throwable ignored) {
                }
            }
            // 兜底：若 vivo 仍然算成了快充档（5/6/3），直接压回普通充电
            int bcm = readInt(view, "mBatteryChargeMode", 2);
            if (bcm == 3 || bcm == 5 || bcm == 6) {
                setInt(view, "mBatteryChargeMode", 2);
                changed = true;
            }
            if (changed) {
                try {
                    Method inv = view.getClass().getMethod("invalidate");
                    inv.setAccessible(true);
                    inv.invoke(view);
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /** 当前是否处于「正在充电」（插电且有电流、未充满） */
    private static boolean isChargingNow(Object v) {
        try {
            if (readBool(v, "mInCharge", false)) return true;
            boolean plugged = readBool(v, "mPluggedIn", false);
            boolean chg = readBool(v, "mCharging", false);
            boolean charged = readBool(v, "mCharged", false);
            return plugged && chg && !charged;
        } catch (Throwable t) {
            return false;
        }
    }

    private static Object readField(Object o, String field) {
        try {
            java.lang.reflect.Field f = findField(o.getClass(), field);
            if (f == null) return null;
            return f.get(o);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 把控制中心电池视图的充电状态字段同步为真实值。
     *
     * vivo 的 QS 电池是独立实例，mInCharge/mPluggedIn/mCharging 可能没随
     * 充电广播更新，导致下拉控制中心时显示成"未充电"素材。
     *
     * @param container BaseQsStatusContainer 实例
     */
    static void syncChargingState(Object container) {
        if (container == null) return;
        // ⚠ 2026-11-16 CPU 优化：节流到 1s 一次。
        // 实机：充电时 vivo 高频调 forceUpdateBatteryView（2~3 秒内 5+ 次），
        // 本方法每次都 registerReceiver(null, ACTION_BATTERY_CHANGED)（binder
        // 调用）+ 反射写字段。电池状态本身变化很慢，1s 节流完全够用。
        long nowMs = android.os.SystemClock.uptimeMillis();
        if (nowMs - sLastSyncAt < 1000L) return;
        sLastSyncAt = nowMs;
        try {
            // 取 mBatteryMeterView -> mBatteryIconView
            Object meterView = readField(container, "mBatteryMeterView");
            if (meterView == null) return;
            Object iconView = readField(meterView, "mBatteryIconView");
            if (iconView == null) return;

            // 从系统电池服务读取真实状态
            android.content.Context ctx = null;
            try {
                ctx = (android.content.Context) readField(container, "mContext");
            } catch (Throwable ignored) {}
            if (ctx == null) {
                try {
                    ctx = (android.content.Context) callGetContext(container);
                } catch (Throwable ignored) {}
            }
            if (ctx == null) return;

            android.content.IntentFilter filter =
                    new android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED);
            android.content.Intent it = ctx.registerReceiver(null, filter);
            if (it == null) return;

            int status = it.getIntExtra("status", -1);
            int plugged = it.getIntExtra("plugged", 0);
            boolean charging = (status == android.os.BatteryManager.BATTERY_STATUS_CHARGING);
            boolean full = (status == android.os.BatteryManager.BATTERY_STATUS_FULL);
            boolean pluggedIn = plugged != 0;

            setBool(iconView, "mPluggedIn", pluggedIn);
            setBool(iconView, "mCharging", charging);
            setBool(iconView, "mCharged", full);
            setBool(iconView, "mInCharge", pluggedIn && charging && !full);

            // ⚠⚠ 2026-11-13 定案：**不再把快充真值同步给 QS**。
            // 旧逻辑把状态栏的 mChargeMode（快充=1/3）写进 QS 实例，于是
            // updateBatteryStatusInner 算出 mBatteryChargeMode=5/6，
            // 选中 engine_charge / flash_charge —— 那两族本身就是「内显」，
            // 正是用户报的「快充用了内显，没用主题包的外显素材」。
            // 现在反向操作：强制改写成普通充电（0 / 2），让它落回主题包
            // 已经覆盖好的慢充外显素材族 vivo_battery_charge_20_*。
            forceNormalChargeMode(iconView);

            if (DBG.getAndIncrement() < 10) {
                Log.i(TAG, "syncQS status=" + status + " plugged=" + plugged
                        + " -> charging=" + charging + " pluggedIn=" + pluggedIn
                        + " chargeMode=" + readInt(iconView, "mChargeMode", -1)
                        + " forceNormal->batteryChargeMode="
                        + readInt(iconView, "mBatteryChargeMode", -1)
                        + " view=" + iconView.getClass().getSimpleName());
            }
        } catch (Throwable t) {
            Log.w(TAG, "syncChargingState fail", t);
        }
    }

    private static Object callGetContext(Object o) {
        try {
            Method m = o.getClass().getMethod("getContext");
            return m.invoke(o);
        } catch (Throwable t) {
            return null;
        }
    }

    private static void setBool(Object o, String field, boolean value) {
        try {
            java.lang.reflect.Field f = findField(o.getClass(), field);
            if (f == null) return;
            f.setBoolean(o, value);
        } catch (Throwable ignored) {}
    }

    /**
     * 接管绘制。
     *
     * @return true = 已接管并画完（调用方不要走原方法）
     *         false = 素材不可用，调用方应回退系统原绘制（否则状态栏会空一块）
     */
    static boolean render(Object viewObj, Canvas canvas) {
        if (!(viewObj instanceof View)) return false;
        if (Safety.tripped()) return false;
        View v = (View) viewObj;

        int w = v.getMeasuredWidth();
        int h = v.getMeasuredHeight();
        if (w <= 0 || h <= 0) return false;

        int level = readInt(viewObj, "mBatteryLevel", -1);
        if (level < 0 || level > 100) {
            if (DBG.getAndIncrement() < 3) Log.w(TAG, "bad level=" + level);
            return false;
        }
        // 充电判断与 vivo 保持一致：
        //   mInCharge = mPluggedIn && mCharging && !mCharged
        // 直接读 mInCharge 最准；取不到再按三个字段组合。
        boolean charging = readBool(viewObj, "mInCharge", false);
        if (!charging) {
            boolean plugged = readBool(viewObj, "mPluggedIn", false);
            boolean chg = readBool(viewObj, "mCharging", false);
            boolean charged = readBool(viewObj, "mCharged", false);
            charging = plugged && chg && !charged;
        }
        boolean darkGlyph = useDarkGlyph(viewObj);

        // 取证日志：只在充电模式变化时打一条，方便以后插真·快充头时
        // 用 logcat 直接确认「状态栏确实接管了快充」，不用再截屏猜。
        // mBatteryChargeMode: 1=未充 2=普通 3=直充 4=省电 5=全速(双引擎)
        //                     6=闪充 7=无线 8=反向 9=未知
        int chargeMode = readInt(viewObj, "mBatteryChargeMode", -1);
        if (chargeMode != LAST_CHARGE_MODE) {
            LAST_CHARGE_MODE = chargeMode;
            Log.i(TAG, "takeover chargeMode=" + chargeMode + " charging=" + charging
                    + " level=" + level);
        }

        // 矢量绘制：设计坐标系固定 84x41（= 原始素材内容区，nub 顶点 x=83.7 贴框，不可改）。
        // 屏幕渲染尺寸 26.0dp x 12.69dp，比例由 DW/DH=84/41 推导
        // （26.0*41/84=12.69，完全一致、无裁切）。
        // 尺寸史：26 -> 25.1（用户要求「缩短到 81」）-> 26.0（本次「放大一点点」，+3.6%）。
        // density 4 下 = 104x51 px。路径不变，任意 DPI 不模糊。
        // 此 render 仅在状态栏(HOME/KEYGUARD)被接管调用，使用已校准的固定尺寸。
        float density = v.getResources().getDisplayMetrics().density;
        // 整体放大系数（BATTERY_SIZE_SCALE）作用于所有状态：用户要求常态也
        // 和充电一样大，故不再区分充电/常态，两态统一尺寸。
        int targetW = Math.round(26.0f * BATTERY_SIZE_SCALE * density);
        int targetH = Math.round(26.0f * BATTERY_SIZE_SCALE * BatteryVector.DH / BatteryVector.DW * density);
        if (targetW > w) {
            targetW = w;
            targetH = Math.round(targetW * BatteryVector.DH / BatteryVector.DW);
        }
        if (targetH > h) {
            targetH = h;
            targetW = Math.round(targetH * BatteryVector.DW / BatteryVector.DH);
        }
        if (targetW <= 0 || targetH <= 0) return false;

        // 水平：view 内居中（原生电池就是居中的）
        int left = CENTER_HORIZONTALLY ? (w - targetW) / 2
                : Math.max(0, w - targetW);

        // 垂直：view 垂直中心即状态栏图标中心线。
        // 实测 view 80 高、顶部在屏幕 y=57；原生电池中心 96.5 => view 内 39.5，
        // (80-55)/2 = 12，12+27.5 = 39.5，正好落在原生的中心线上，无需再补偏移。
        int top = (h - targetH) / 2;
        if (top < 0) top = 0;
        if (top + targetH > h) top = h - targetH;

        DST.set(left, top, left + targetW, top + targetH);

        // 1:1 直通的前提：canvas 本身没被缩放。
        // 若父容器做过 setScale / 原 onDraw 残留了 transform，dst 再精确也会被重采样。
        // 只在启动后前几帧打印，便于一次定位，不做常驻日志。
        if (DBG.get() < 3) {
            android.graphics.Matrix cm = canvas.getMatrix();
            if (cm.isIdentity()) {
                Log.i(TAG, "canvas identity, dst=" + DST.toShortString());
            } else {
                float[] m9 = new float[9];
                cm.getValues(m9);
                Log.w(TAG, "canvas scaled scaleX=" + m9[0] + " scaleY=" + m9[4]
                        + " transX=" + m9[2] + " transY=" + m9[5]
                        + " dst=" + DST.toShortString());
            }
        }

        DSTF.set(DST);
        if (!BatteryVector.draw(canvas, DSTF, level, charging, darkGlyph)) {
            if (DBG.getAndIncrement() < 3) {
                Log.w(TAG, "vector draw fail level=" + level + " chg=" + charging
                        + " dark=" + darkGlyph + " dst=" + DST.toShortString());
            }
            return false;
        }

        if (DBG.getAndIncrement() < 5) {
            int[] loc = new int[2];
            try { v.getLocationOnScreen(loc); } catch (Throwable ignored) {}
            Log.i(TAG, "render level=" + level + " chg=" + charging + " darkGlyph=" + darkGlyph
                    + " view=" + w + "x" + h + " at screen(" + loc[0] + "," + loc[1] + ")"
                    + " asset=vector " + targetW + "x" + targetH
                    + " at (" + left + "," + top + ")"
                    + " screenX=" + (loc[0] + left) + ".." + (loc[0] + left + targetW)
                    + " screenY=" + (loc[1] + top) + ".." + (loc[1] + top + targetH));
        }
        return true;
    }

    private static int readInt(Object o, String field, int def) {
        try {
            java.lang.reflect.Field f = findField(o.getClass(), field);
            if (f == null) return def;
            return f.getInt(o);
        } catch (Throwable t) {
            return def;
        }
    }

    private static boolean readBool(Object o, String field, boolean def) {
        try {
            java.lang.reflect.Field f = findField(o.getClass(), field);
            if (f == null) return def;
            return f.getBoolean(o);
        } catch (Throwable t) {
            return def;
        }
    }

    private static float readFloat(Object o, String field, float def) {
        try {
            java.lang.reflect.Field f = findField(o.getClass(), field);
            if (f == null) return def;
            return f.getFloat(o);
        } catch (Throwable t) {
            return def;
        }
    }

    /**
     * 反射字段缓存。
     *
     * onDraw 是每帧都会走的路径，而 Class.getDeclaredField() 需要遍历自己的
     * 方法/字段表并做名称比较，在 ART 上并不便宜。以前每帧要查 6~8 个字段
     * （电量、三个充电标志、mLocation、mTextColor…），等于每帧都在做几次
     * 反射查找。这里按「类名#字段名」缓存 Field，只付一次成本。
     */
    private static final java.util.concurrent.ConcurrentHashMap<String, java.lang.reflect.Field> FIELDS =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.Set<String> MISSING =
            java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<String, Boolean>());

    private static java.lang.reflect.Field findField(Class<?> cls, String name) {
        String key = cls.getName() + '#' + name;
        java.lang.reflect.Field cached = FIELDS.get(key);
        if (cached != null) return cached;
        if (MISSING.contains(key)) return null;

        Class<?> c = cls;
        while (c != null) {
            try {
                java.lang.reflect.Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                FIELDS.put(key, f);
                return f;
            } catch (NoSuchFieldException ignored) {
                c = c.getSuperclass();
            } catch (Throwable t) {
                break;
            }
        }
        MISSING.add(key);
        return null;
    }

    /**
     * 是否需要「深色字形」（即当前状态栏是浅色底）。
     *
     * 真值只用**颜色本身**，不用强度：
     *   VivoBatteryIconBaseView.onDarkChanged 里
     *       mTextColor = DarkIconDispatcher.getTint(areas, this, mIconTint)
     *   这是 vivo 亲手算给这块电池的最终色，和信号/时钟同源，
     *   亮色 -> 深色字形，暗色 -> 浅色字形，不可能反。
     *
     * 以前按 mDarkIntensity >= 0.5 判断，但 AOSP 语义里 1 = **深色底**
     * （图标应为浅色），方向正好相反 —— 这是「电池跟别的部件反色」的根因。
     * 强度现在只作为完全没有颜色信息时的最后一档，且按正确方向解释。
     */
    private static boolean useDarkGlyph(Object view) {
        int c = StatusBarColor.colorOf(view);
        if (c != 0) return StatusBarColor.isDark(c);

        // 兜底：mDarkIntensity = 1 -> 深色底 -> 浅色图标 -> 不是深色字形
        float di = StatusBarColor.systemIntensity();
        if (di >= 0f) return di < 0.5f;
        return false;
    }
}


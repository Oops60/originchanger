package com.android.originchanger;

import android.util.Log;

import java.lang.reflect.Method;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;

import io.github.libxposed.api.XposedInterface;

/**
 * 下拉控制中心「整体拉伸回弹」灵敏度/幅度加强。
 *
 * ══════════════════════════════════════════════════════════════
 * 真正机制（已确证）
 * ══════════════════════════════════════════════════════════════
 *   QSCenterWindowView.onTouchEvent（控制中心窗口）→
 *     VerticalSoftEffectSpringChainSystem.getLiquidAnimationHelper() → LiquidSpringHelper
 *     LiquidSpringHelper.onTouchEvent(ev) → onTransformUpdateViewSize(...) 应用拉伸。
 *
 *   LiquidSpringHelper 构造器默认值：
 *     dragScaleY          = 0.22f   ← 拉伸幅度关键参数
 *     maxDragDistanceY    = 100.0f  ← 只影响位移(translation)，不影响缩放
 *     stretchRadio        = 0.15f
 *     stretchRadio2       = 0.30f
 *     dampingInterpolator = PathInterpolator(0.25, 0.1, 0.25, 1.0) ← 阻尼曲线
 *
 *   数学（onTouchEvent 内）：
 *     progress = dampingInterpolator.getInterpolation(|dragY| / touchableHeightPx)
 *     moveDistanceY = ±progress × maxDragDistanceY        （位移）
 *     垂直缩放 scaleY = 1 + dragScaleY × progress           （拉伸幅度）
 *     水平缩放 scaleX = 1 / (1 + dragScaleY × progress)    （收缩）
 *
 *   ⇒ 拉伸幅度由 dragScaleY 决定，与 maxDragDistanceY 无关。
 *
 * ══════════════════════════════════════════════════════════════
 * 时序/内联注意（踩坑三次后修正）
 * ══════════════════════════════════════════════════════════════
 *   1) hook LiquidSpringHelper.<init> → 启动早期创建，改不到控制中心实例。
 *   2) hook getLiquidAnimationHelper() → R8 可能内联了这个平凡 getter，方法不存在。
 *   ★ 3) hook LiquidSpringHelper.onTouchEvent(MotionEvent) —— 每次控制中心触摸都调用，
 *     this 就是控制中心实例。设 dragScaleY=0.6（幂等），时序无关且方法必存在。
 *
 * ══════════════════════════════════════════════════════════════
 * 最终状态（用户确认）：
 *   整体下移基础：stretchRadio2 → 0.5（下拉整体下移幅度大一点）。
 *   间距：maxDragDistanceY 不动（系统默认 60，不产生多余间距）。
 *   拉伸：dragScaleY 不动，回归系统原生。阻尼：不动，系统原生。
 *   状态栏同步：已移除（多次尝试均无效/引入副作用，用户暂停）。
 *     证伪：mStatusBarContainerSpring 无 listener；mTransYSpring 拖动时滞后；
 *     fingerDragDistanceY 不归零；面板 translationY 收起时负值（导致上滑上升）。
 *     下次从 mStatusContainer 在 mSpringSystemToTop（活动系统是 mSpringSystemNew）查起。
 */
final class CcLiquidSpringStrengthen {

    private static final String TAG = "CcLiquidSpring";

    /** 诊断落盘总开关（关：不再产生 scale-call/trans-drag/viewscale-call 等追加日志）。 */
    private static final boolean DIAG_LOG = false;

    /** LiquidSpringHelper 目标类。 */
    private static final String CLS_HELPER =
            "com.originui.animation.liquid.LiquidSpringHelper";

    /**
     * 整体下移基础 stretchRadio2：默认 0.30 → 0.5（用户确认，整体下移加大）。
     * 每个组件的 setTranslationVertical = stretchRadio2×drag（刚性基础，所有区域共用）
     *                                     + areaIndex×0.6×moveDistanceY（间距项）。
     * ⇒ stretchRadio2 增大 = 整体下移加大；maxDragDistanceY（moveDistanceY）只驱动间距。
     * maxDragDistanceY 不动（回系统默认 60，消除多余间距）。拉伸 dragScaleY 不动（原生）。
     */
    private static final float STRETCH_RADIO2 = 0.5f;

    /**
     * 下移饱和上限（用户确认：保持下拉跟手，但有上限，后段像弹簧只位移一点）。
     * 作用在 computeAreaTranslations 的 drag 上：saturate(drag) = MAX_DISP×tanh(drag/MAX_DISP)。
     * 前段（小 drag）≈ drag（斜率 1，保持当前线性跟手）；后段渐近 MAX_DISP（增量递减）。
     * 二分定位：900 太硬（早卡）、2000 太软、1450 "还是多了一点点"（略偏软）。
     * 取 1150（900 与 1450 之间，偏硬一侧）：后段下移再少一点。
     * 合成实测 D_max≈2266。越大越接近线性（太软），越小越硬（早卡）。
     */
    private static final float MAX_DISP = 1150f;

    /**
     * 小行程下移放大（用户确认：轻拉小行程也要有可见下移，不只渐显）。
     * 系统把拖动距离衰减成 moveDistanceY：轻拉 fd≈38.79 → moveDistanceY≈38.79 → 下移=0.5×38.79≈19px（太小，渐显感）。
     * boostDrag 放大正向拖动：BOOST_CAP×tanh(drag×SMALL_GAIN/BOOST_CAP)。
     * BOOST_CAP=60 → 轻拉下移上限 30px（明显但温和，回弹不僵硬）。SMALL_GAIN=25 让放大渐进。
     * 负向（回弹）不放大，保原值，避免回弹被放大成上移。
     * 最终下移 = stretchRadio2 × boosted_drag。
     */
    private static final float SMALL_GAIN = 25f;
    private static final float BOOST_CAP = 60f;

    /**
     * 拉伸触发阈值（用户确认：几乎任何下拉都拉伸，只排除真的很慢很轻拉）。
     * 真正的阈值是 LiquidSpringHelper.touchSlop（isDragging 判定需要 abs(ΔY)>touchSlop，
     * 且 fingerDragDistanceY 初始值扣除 touchSlop）。系统默认 getScaledTouchSlop≈32px（density 4）。
     * 降到 2px：正常下拉（即使小位移）即触发拉伸。
     * 注：QSCenterWindowView.mTouchSlop 已证伪（降 32→2 无效），真正分界是 LiquidSpringHelper.touchSlop。
     * 在 onTouchEvent hook 里强制 touchSlop=TOUCH_SLOP_MIN。
     */
    private static final int TOUCH_SLOP_MIN = 2;

    // ── 回弹先恢复系统：true=完全禁用本文件 LiquidSpringHelper hook（回弹纯系统原生）。
    //    确认系统回弹正常后再置 false 并逐步恢复（stretchRadio2 → saturate → iOS 下移）。
    //    当前已确认系统回弹正常 → false。启用 stretchRadio2=0.5 + saturate + lastTranslateY 同步。
    private static final boolean DISABLED = false;

    private static int hitCount;
    private static float maxGridDragSeen;
    private static int satCount;
    private static int slopCount;
    private static int diagIdx;
    /** dragScaleY 归零命中计数（诊断用，限次落盘） */
    private static int dsyCount;

    private CcLiquidSpringStrengthen() {}

    static void install(final XposedInterface xposed, final ClassLoader cl,
                        final CcBigCardCorner.LogSink sink) {
        if (xposed == null) return;
        // ── 回弹先恢复系统（用户指示）────────────────────────────────────
        // 连续多版（boost / scale=1.0 / 纯 saturate + touchSlop 原生）回弹都"硬/跳变"。
        // 先完全禁用本文件所有 LiquidSpringHelper hook，让控制中心回弹回到纯系统原生，
        // 确认系统回弹正常，再逐步加回（stretchRadio2 → saturate → iOS 下移），
        // 每一步都让用户确认，避免方向越改越远。
        // 注：其他模块（CcBigCardCorner 等）不受影响，只关本文件的弹簧/拉伸 hook。
        // ⚠ 不能用 return（后面代码会 unreachable 编译错），用标志位 + if 包裹。
        if (DISABLED) {
            markText("liquidspring-disabled",
                    "回弹先恢复系统：LiquidSpringHelper hook 全部禁用");
            return;
        }
        // ── 以下为历史实现（DISABLED=true 时不执行，回弹恢复后按需逐步恢复）──
        try {
            Class<?> helper = loadClassAny(CLS_HELPER, cl);
            if (helper == null) {
                markText("installfail", CLS_HELPER + " not found");
                sink.log(Log.WARN, TAG, "skip: helper class not found");
                return;
            }
            Method m = null;
            for (Method cand : helper.getDeclaredMethods()) {
                if ("onTouchEvent".equals(cand.getName())
                        && cand.getParameterCount() == 1
                        && android.view.MotionEvent.class.isAssignableFrom(cand.getParameterTypes()[0])) {
                    m = cand;
                    break;
                }
            }
            if (m == null) {
                markText("installfail", "onTouchEvent not found");
                sink.log(Log.WARN, TAG, "skip: onTouchEvent not found");
                return;
            }
            m.setAccessible(true);

            xposed.hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    try {
                        Object self = chain.getThisObject();
                        // self 是控制中心的 LiquidSpringHelper 实例
                        // 只调整体下移基础：stretchRadio2。maxDragDistanceY 不动（系统默认 60，消间距）。
                        float radio2 = floatOf(getField(self, "stretchRadio2"));
                        if (Math.abs(radio2 - STRETCH_RADIO2) > 0.001f) {
                            setField(self, "stretchRadio2", STRETCH_RADIO2);
                            if (hitCount++ < 20) {
                                markText("hit-" + hitCount,
                                        "stretchRadio2=" + radio2 + " -> " + STRETCH_RADIO2
                                        + " (maxDragDistanceY native=60, dragScaleY native)");
                            }
                        }
                        // ── iOS 感核心：消灭"面板从小变到大"。 ─────────────────────
                        //  证据链（plugin_decoded smali_classes2 LiquidSpringHelper）：
                        //    :823  float v0 = this.dragScaleY * this.moveDistanceY + baseHeight;
                        //    :836        this.lastScaleY = v0;
                        //    :833        ratio = baseHeight / v0;
                        //    :872-879    newBaseW = ratio*baseWidthPx;  newBaseH = v0*baseHeightPx;
                        //    :886        callback.onTransformUpdateViewSize(map, newBaseW, newBaseH, moveDistanceY)
                        //  ⇒ 拖得越多 moveDistanceY 越大 → v0 越大 → newBaseH 越大 → 面板被"撑大"。
                        //  这就是用户说的"系统底层是渐显伴随组件放大"。
                        //  dragScaleY 归零后：v0 ≡ baseHeight，ratio ≡ 1.0，
                        //  newBaseW/newBaseH 恒为完整尺寸 —— 尺寸不再随下拉变化，
                        //  只剩 translationY（跟手上下移）+ alpha（渐显）= iOS 控制中心。
                        //  注：dragScaleY 由 updateSoftEffectConfig() 写入 computeMaxDragScaleY(panelWidth)
                        //      且每次 down 事件前都可能重写，所以必须每次 touch 都压回去（幂等）。
                        float dsy = floatOf(getField(self, "dragScaleY"));
                        if (Math.abs(dsy) > 0.0001f) {
                            setField(self, "dragScaleY", 0f);
                            if (dsyCount++ < 20) {
                                markText("dragscale-" + dsyCount,
                                        "dragScaleY=" + dsy + " -> 0.0 (panel size frozen)");
                            }
                        }
                        // 真正的拉伸触发阈值是 LiquidSpringHelper.touchSlop（isDragging 判定
                        // 需要 abs(ΔY)>touchSlop，且 fingerDragDistanceY 初始值扣除 touchSlop）。
                        // 注：touchSlop 降到 TOUCH_SLOP_MIN(2) 实测破坏回弹（用户"还异常"），
                        //     且"效果对了"版本（stretchRadio2=0.5+saturate 1150）touchSlop 是原生（32）。
                        //     恢复原生 touchSlop（不强制），回弹恢复正常。
                        // 注：QSCenterWindowView.mTouchSlop 不是真正的分界（已证伪，降 32→2 无效）。
                        // 记录网格 drag（fingerDragDistanceY），用于校准状态栏 boost
                        Object drag = getField(self, "fingerDragDistanceY");
                        if (drag instanceof Float) {
                            float d = ((Float) drag).floatValue();
                            float ad = Math.abs(d);
                            if (ad > maxGridDragSeen) {
                                maxGridDragSeen = ad;
                                markText("grid-drag",
                                        "fingerDragDistanceY=" + d
                                        + " maxDrag=" + maxGridDragSeen);
                            }
                        }
                        // 诊断：记录每次事件的 touchSlop/isDragging/fingerDragDistanceY/ΔY
                        try {
                            Object ev = chain.getArg(0);
                            float rawY = 0f;
                            int action = -1;
                            if (ev instanceof android.view.MotionEvent) {
                                rawY = ((android.view.MotionEvent) ev).getRawY();
                                action = ((android.view.MotionEvent) ev).getActionMasked();
                            }
                            int ts = intOf(getField(self, "touchSlop"));
                            boolean drag2 = boolOf(getField(self, "isDragging"));
                            float fd = floatOf(getField(self, "fingerDragDistanceY"));
                            float lastY = floatOf(getField(self, "lastTouchY"));
                            int idx = diagIdx++;
                            markAppend("diag",
                                    "i=" + idx + " act=" + action + " ts=" + ts
                                    + " dragging=" + drag2 + " fd=" + fd
                                    + " rawY=" + rawY + " lastY=" + lastY
                                    + " dY=" + (rawY - lastY));
                        } catch (Throwable t) {
                            Safety.fail("diag", t);
                        }
                    } catch (Throwable t) {
                        Safety.fail("liquidspring-touch", t);
                    }
                    return chain.proceed();
                }
            });

            // ── 下移映射：hook computeAreaTranslations(F drag)，同源→proceed 注入 boostDrag(drag)。
            //    boostDrag = max(saturate(MAX_DISP), small(BOOST_CAP×tanh))，保方向。
            //    小行程放大（轻拉也有下移），大行程保持 MAX_DISP 饱和（用力拉弹簧不变）。
            //    返回 map：area-1 = stretchRadio×p1，area0 = stretchRadio2×p1。p1=boost 后的 drag。
            try {
                Method compute = null;
                for (Method cand : helper.getDeclaredMethods()) {
                    if ("computeAreaTranslations".equals(cand.getName())
                            && cand.getParameterCount() == 1
                            && (cand.getParameterTypes()[0] == float.class
                                || cand.getParameterTypes()[0] == Float.class)) {
                        compute = cand;
                        break;
                    }
                }
                if (compute != null) {
                    compute.setAccessible(true);
                    xposed.hook(compute).intercept(new XposedInterface.Hooker() {
                        @Override
                        public Object intercept(XposedInterface.Chain chain) throws Throwable {
                            try {
                                Object arg = chain.getArg(0);
                                float drag = (arg instanceof Float) ? ((Float) arg).floatValue() : 0f;
                                Object selfC = chain.getThisObject();
                                // ── 效果对了版本：只注入饱和（不放大轻拉，不同步 lastTranslateY）。────
                                // 回弹起点（844 lastTranslateY=moveDistanceY）和 v11（947=fd）保持系统原值，
                                // 跟手渲染 = stretchRadio2×saturate(moveDistanceY)≈0.5×moveDistanceY（纯饱和≈线性），
                                // 差异 0.5 倍（同系统原生），回弹正常（用户确认"效果对了"）。
                                // ⚠ 不同步 lastTranslateY（同步会破坏 v10/v11 配对 → 回弹异常）。
                                float boosted = saturate(drag);
                                if (satCount++ < 8) {
                                    markText("saturate-hit",
                                            "drag=" + drag + " boosted=" + boosted
                                            + " (MAX_DISP=" + MAX_DISP + ")");
                                }
                                // 诊断：记录 computeAreaTranslations 收到的 drag
                                float touchH = floatOf(getField(selfC, "touchableHeightPx"));
                                float maxD = floatOf(getField(selfC, "maxDragDistanceY"));
                                markAppend("trans-drag",
                                        "drag=" + drag + " boosted=" + boosted
                                        + " touchH=" + touchH + " maxD=" + maxD);
                                return chain.proceed(new Object[]{boosted});
                            } catch (Throwable t) {
                                Safety.fail("saturate", t);
                                return chain.proceed();
                            }
                        }
                    });
                    markText("saturate-installed",
                            "ok computeAreaTranslations MAX_DISP=" + MAX_DISP
                            + " SMALL_GAIN=" + SMALL_GAIN + " BOOST_CAP=" + BOOST_CAP);
                } else {
                    markText("saturate-installfail", "computeAreaTranslations not found");
                }
            } catch (Throwable t) {
                markText("saturate-installfail", String.valueOf(t));
                sink.log(Log.WARN, TAG, "saturate skip: " + t);
            }

            // ── scale=1.0（第一帧完整大小）：hook Kt.applySoftEffectScale(View, F)，强制 F=0。
            //    scaleX=(F+width)/width → F=0 时 scaleX=1.0（不放大，完整大小）。
            //    ⚠ 之前实测"还是放大"（hook 可能没拦截实际调用）。这次 hook 里写"被调用"mark，
            //    验证：①mark 是否写（hook 生效）②若生效但 scale 仍放大 → 放大不是 Kt。
            //    435 实际调接口 QSGridSpringDisplayable.applySoftEffectScale(FF)（默认方法 38 调 Kt）。
            //    param=baseH（435 的 v2）。强制 Kt param=0 → scaleX=1.0。
            try {
                Class<?> kt = loadClassAny(
                        "com.vivo.systemuiplugin.systemui.qs.anim.QSGridSpringDisplayableKt", cl);
                if (kt != null) {
                    Method scaleM = null;
                    for (Method cand : kt.getDeclaredMethods()) {
                        if ("applySoftEffectScale".equals(cand.getName())
                                && cand.getParameterCount() == 2
                                && cand.getParameterTypes()[0] == android.view.View.class
                                && cand.getParameterTypes()[1] == float.class) {
                            scaleM = cand;
                            break;
                        }
                    }
                    if (scaleM != null) {
                        scaleM.setAccessible(true);
                        xposed.hook(scaleM).intercept(new XposedInterface.Hooker() {
                            @Override
                            public Object intercept(XposedInterface.Chain chain) throws Throwable {
                                Object view = chain.getArg(0);
                                Object param = chain.getArg(1);
                                // 验证 hook 是否真的被调用
                                markAppend("scale-call",
                                        "called view=" + (view == null ? "null" : view.getClass().getName())
                                        + " param=" + param);
                                // 强制 param=0 → scaleX=(0+width)/width=1.0（完整大小）
                                return chain.proceed(new Object[]{view, 0f});
                            }
                        });
                        markText("scale-installed", "ok applySoftEffectScale -> param=0 (scale=1.0)");
                    } else {
                        markText("scale-installfail", "applySoftEffectScale not found");
                    }
                } else {
                    markText("scale-installfail", "QSGridSpringDisplayableKt not found");
                }
            } catch (Throwable t) {
                markText("scale-installfail", String.valueOf(t));
                sink.log(Log.WARN, TAG, "scale skip: " + t);
            }

            // ── header 放大（VivoSuperQSHeader.setViewScale）不走 Kt，是 springHolderScaleY 驱动。
            //    hook 强制 setViewScale(p1)=1.0 → header 图标（mEdit/mSetting/mMoreMenu）完整大小。
            //    ⚠ Kt hook 只影响 Grid（GridItemContainer），header 另走 setViewScale（R8 lambda 126 绑定 springHolderScaleY）。
            //    强制 1.0 后 header 不放大（第一帧完整大小）。
            try {
                Class<?> hdr = loadClassAny(
                        "com.vivo.systemuiplugin.systemui.vivoqscenter.view.VivoSuperQSHeader", cl);
                if (hdr != null) {
                    Method viewScale = null;
                    for (Method cand : hdr.getDeclaredMethods()) {
                        if ("setViewScale".equals(cand.getName())
                                && cand.getParameterCount() == 1
                                && cand.getParameterTypes()[0] == float.class) {
                            viewScale = cand;
                            break;
                        }
                    }
                    if (viewScale != null) {
                        viewScale.setAccessible(true);
                        xposed.hook(viewScale).intercept(new XposedInterface.Hooker() {
                            @Override
                            public Object intercept(XposedInterface.Chain chain) throws Throwable {
                                Object p = chain.getArg(0);
                                markAppend("viewscale-call", "called scale=" + p);
                                // 强制 1.0（完整大小，不放大）
                                return chain.proceed(new Object[]{1.0f});
                            }
                        });
                        markText("viewscale-installed", "ok setViewScale -> 1.0");
                    } else {
                        markText("viewscale-installfail", "setViewScale not found");
                    }
                } else {
                    markText("viewscale-installfail", "VivoSuperQSHeader not found");
                }
            } catch (Throwable t) {
                markText("viewscale-installfail", String.valueOf(t));
                sink.log(Log.WARN, TAG, "viewscale skip: " + t);
            }

            // ── GridHolderWrapperView.applySoftEffectScale(FF) 独立实现（不走 Kt）：
            //    scaleX=(p1+width)/width，scaleY=1/scaleX，pivotY=0。p1=baseW（435 的第1参数）。
            //    ⚠ 这是真正放大来源（Grid 面板）——Kt hook 只影响 GridItemContainer（个体），
            //    GridHolderWrapperView 覆写 applySoftEffectScale 不调 Kt。强制 p1=0 → scaleX=1.0（完整大小）。
            try {
                Class<?> gh = loadClassAny(
                        "com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.view.GridHolderWrapperView", cl);
                if (gh != null) {
                    Method ghScale = null;
                    for (Method cand : gh.getDeclaredMethods()) {
                        if ("applySoftEffectScale".equals(cand.getName())
                                && cand.getParameterCount() == 2
                                && cand.getParameterTypes()[0] == float.class
                                && cand.getParameterTypes()[1] == float.class) {
                            ghScale = cand;
                            break;
                        }
                    }
                    if (ghScale != null) {
                        ghScale.setAccessible(true);
                        xposed.hook(ghScale).intercept(new XposedInterface.Hooker() {
                            @Override
                            public Object intercept(XposedInterface.Chain chain) throws Throwable {
                                Object a0 = chain.getArg(0);
                                Object a1 = chain.getArg(1);
                                markAppend("gridwrap-call", "called p1=" + a0 + " p2=" + a1);
                                // 强制 p1=0 → scaleX=(0+width)/width=1.0，scaleY=1/1.0=1.0（完整大小）
                                return chain.proceed(new Object[]{0f, a1});
                            }
                        });
                        markText("gridwrap-installed", "ok GridHolderWrapperView.applySoftEffectScale -> p1=0");
                    } else {
                        markText("gridwrap-installfail", "applySoftEffectScale not found");
                    }
                } else {
                    markText("gridwrap-installfail", "GridHolderWrapperView not found");
                }
            } catch (Throwable t) {
                markText("gridwrap-installfail", String.valueOf(t));
                sink.log(Log.WARN, TAG, "gridwrap skip: " + t);
            }

            // ── 【已证伪并移除】View.setScaleX/setScaleY 强制 1.0 ──────────────────
            //    曾假设"组件从小变到大 = View.setScaleX(1.8)"，实测强制后用户仍看到放大，
            //    且视频帧比对（WiFi 圆 80px@fr36 → 115px@fr42，等比不变形）证明真放大不走 setScaleX。
            //    真正来源是 LiquidSpringHelper.dragScaleY（已在 onTouchEvent hook 归零）。
            //    保留此注释避免后人重复踩坑。

            // ── 状态栏同步已移除（多次尝试均引入副作用/无效，用户暂停）。
            //    仅保留 stretchRadio2=0.5（整体下移基础），状态栏回原生（无 setTranslationY hook）。
            //    之前证伪：mStatusBarContainerSpring 无 listener；mTransYSpring 拖动时滞后；
            //    fingerDragDistanceY 不归零；面板 translationY 收起时负值（导致上滑上升）。
            //    下次从 mStatusContainer 在 mSpringSystemToTop（活动系统是 mSpringSystemNew）查起。
            //    注：QSCenterWindowView.mTouchSlop 已证伪（降 32→2 无效）；真正阈值是
            //    LiquidSpringHelper.touchSlop（在 onTouchEvent hook 里已强制降到 TOUCH_SLOP_MIN）。

            sink.log(Log.INFO, TAG,
                    "installed, stretchRadio2=" + STRETCH_RADIO2 + " MAX_DISP=" + MAX_DISP
                    + " SMALL_GAIN=" + SMALL_GAIN + " BOOST_CAP=" + BOOST_CAP
                    + " TOUCH_SLOP_MIN=" + TOUCH_SLOP_MIN);
            markText("installed",
                    "ok stretchRadio2=" + STRETCH_RADIO2 + " MAX_DISP=" + MAX_DISP
                    + " SMALL_GAIN=" + SMALL_GAIN + " BOOST_CAP=" + BOOST_CAP
                    + " TOUCH_SLOP_MIN=" + TOUCH_SLOP_MIN);
        } catch (Throwable t) {
            markText("installfail", String.valueOf(t));
            sink.log(Log.WARN, TAG, "skip: " + t);
        }
    }

    private static Object getField(Object o, String name) {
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

    private static void setField(Object o, String name, float v) {
        Class<?> c = o.getClass();
        while (c != null) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                try {
                    Field mods = Field.class.getDeclaredField("modifiers");
                    mods.setAccessible(true);
                    mods.setInt(f, f.getModifiers() & ~Modifier.FINAL);
                } catch (Throwable ignored) {
                }
                f.setFloat(o, v);
                return;
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            } catch (Throwable t) {
                return;
            }
        }
    }

    private static float floatOf(Object o) {
        return (o instanceof Float) ? (Float) o : 0f;
    }

    private static int intOf(Object o) {
        return (o instanceof Integer) ? (Integer) o : 0;
    }

    private static boolean boolOf(Object o) {
        return (o instanceof Boolean) ? (Boolean) o : false;
    }

    private static void setFieldInt(Object o, String name, int v) {
        Class<?> c = o.getClass();
        while (c != null) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                try {
                    Field mods = Field.class.getDeclaredField("modifiers");
                    mods.setAccessible(true);
                    mods.setInt(f, f.getModifiers() & ~Modifier.FINAL);
                } catch (Throwable ignored) {
                }
                f.setInt(o, v);
                return;
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            } catch (Throwable t) {
                return;
            }
        }
    }

    /**
     * 下移饱和：saturate(drag) = MAX_DISP × tanh(drag/MAX_DISP)，保方向。
     * 前段（|drag|≪MAX_DISP）≈ drag（斜率 1，保持当前线性跟手）；
     * 后段渐近 ±MAX_DISP（增量递减，像弹簧只位移一点）。
     */
    /**
     * 下移饱和（效果对了版本）：只 MAX_DISP×tanh(drag/MAX_DISP)。
     * 前段（小 drag）≈线性跟手（斜率 1），后段渐近 ±MAX_DISP（像弹簧只位移一点）。
     * 轻拉（小 drag）≈ 原值（无放大）→ 轻拉渐显（系统行为，非 iOS 下移）。
     * ⚠ 不加 small-gain（BOOST_CAP×tanh）：轻拉放大会破坏回弹（v10/v11 不匹配/跳变），
     *   用户确认"效果对了"版（纯饱和）回弹正常。iOS 轻拉下移需另寻不破坏回弹的方案。
     * 注：负 drag（回弹/收起）：保原值（不放大），避免回弹被放大成明显上移。
     */
    private static float saturate(float drag) {
        if (drag <= 0f) return drag; // 回弹/上移：不放大，保原值
        return (float) (MAX_DISP * Math.tanh(drag / MAX_DISP));
    }

    private static Class<?> loadClassAny(String name, ClassLoader cl) {
        for (ClassLoader c = cl; c != null; c = c.getParent()) {
            try {
                return Class.forName(name, false, c);
            } catch (Throwable ignored) {
            }
        }
        try {
            return Class.forName(name, false,
                    CcLiquidSpringStrengthen.class.getClassLoader());
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static void markText(String name, String text) {
        try {
            java.io.File dir = new java.io.File(
                    "/data/user_de/0/com.android.systemui/batteryhollow/");
            if (!dir.exists()) dir.mkdirs();
            java.io.FileWriter w = new java.io.FileWriter(
                    new java.io.File(dir, "bigcorner.liquidspring-" + name + ".mark"));
            try {
                w.write(text == null ? "null" : text);
            } finally {
                w.close();
            }
        } catch (Throwable ignored) {
        }
    }

    /** 追加写（用于记录事件序列），避免覆盖。 */
    private static void markAppend(String name, String text) {
        // ⚠ 2026-12-26 止血：这些是逐帧/逐调用的诊断追加，
        // 实测 scale-call.mark 已涨到 60MB、trans-drag.mark 1.5MB，
        // 持续写盘会拖垮 SystemUI（还会把 /data 写满）。
        // 需要排查时把 DIAG_LOG 改 true。
        if (!DIAG_LOG) return;
        try {
            java.io.File dir = new java.io.File(
                    "/data/user_de/0/com.android.systemui/batteryhollow/");
            if (!dir.exists()) dir.mkdirs();
            java.io.FileWriter w = new java.io.FileWriter(
                    new java.io.File(dir, "bigcorner.liquidspring-" + name + ".mark"),
                    true);
            try {
                w.write(text);
                w.write("\n");
            } finally {
                w.close();
            }
        } catch (Throwable ignored) {
        }
    }
}

package com.android.originchanger;

import android.view.View;
import android.view.ViewGroup;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * 需求①（2026-12-28）：横屏状态栏「单行 + 铃铛在第一行」。
 *
 * ── 背景 ─────────────────────────────────────────────────────────────
 * vivo 横屏状态栏固定两行（vivo_qs_status_container.xml）：
 *   first_line_qs_status_icon（18dp）+ second_line_qs_status_icon（20dp）。
 * 铃铛（slot=mute/volume，标准 StatusBarIconView）由 vivo 的
 * getRightExtraIconManagerClassify()="MERGE_VIVO_QS_STATUS_CONTAINER_RIGHT_EXTRA"
 * 路由到 second_line 的 split_extra_icons（rightExtraStatusIconContainer），
 * 该容器的 IconManager（mRightExtraDarkManager）绑定它，铃铛图标更新走
 * handleSet → onSetIcon 按 index 命中该容器 → 铃铛不能单独移走（会破坏
 * 图标更新），必须整容器移动。
 *
 * ── 实现（方案 D）─────────────────────────────────────────────────────
 * hook BaseQsStatusContainer.updateLayoutForOrientationChanged(boolean,boolean)，
 * 横屏（z=true）时：
 *   1) mSecondLineContainer.setVisibility(GONE)（隐藏整行 second_line）
 *   2) reparent 整个 rightExtraStatusIconContainer（split_extra_icons，含铃铛）
 *      到 mRightSystemIcons（system_icon_area，RTL），index 0 = 最右。
 *      ★ 铃铛 view 不变 → mRightExtraDarkManager.mGroup 引用不变 → 图标更新正常。
 *      ★ 整容器移动 → 绕开 StatusIconContainer 的 shouldShowByPolicy /
 *        underflow / mNextContainer 逻辑。
 *   3) OnLayoutChange 守护：vivo 每帧可能把 split_extra_icons 放回 second_line。
 *
 * 竖屏：还原 second_line 可见，split_extra_icons 放回 second_line。
 */
final class CcStatusBarSingleLine {

    private static final String TAG = "CcStatusBarSingleLine";
    static final boolean ENABLED = true;

    /** 目标类在 SystemUI 主 APK（非插件）。 */
    private static final String CLS_CTN =
            "com.vivo.systemui.qs.BaseQsStatusContainer";
    private static final String MARK = "statusbarl1.mark";

    private CcStatusBarSingleLine() {}

    static void install(XposedInterface xposed, ClassLoader sysuiCl,
                        CcBigCardCorner.LogSink sink) {
        if (!ENABLED || xposed == null || sysuiCl == null) return;
        try {
            final Class<?> ctn = Class.forName(CLS_CTN, false, sysuiCl);
            final Method m = ctn.getDeclaredMethod(
                    "updateLayoutForOrientationChanged", boolean.class, boolean.class);
            m.setAccessible(true);
            xposed.hook(m).intercept(chain -> {
                Object r = chain.proceed();
                try {
                    boolean land = ((Boolean) chain.getArgs().get(0)).booleanValue();
                    apply(chain.getThisObject(), land);
                } catch (Throwable t) {
                    CcFlowProbe.append(MARK, "hook err " + t + "\n");
                }
                return r;
            });
            CcFlowProbe.append(MARK, "install ok\n");
            sink.log(android.util.Log.INFO, TAG, "status bar single-line install ok");
        } catch (Throwable t) {
            CcFlowProbe.append(MARK, "install FAIL " + t + "\n");
            sink.log(android.util.Log.WARN, TAG, "install fail: " + t);
        }
    }

    /** 反射读字段（字段在 BaseQsStatusContainer 声明，this 可能是子类，需沿父类链找）。 */
    private static View getField(Object o, String name) {
        try {
            Class<?> c = o.getClass();
            Field f = null;
            while (c != null && f == null) {
                try {
                    f = c.getDeclaredField(name);
                } catch (NoSuchFieldException e) {
                    c = c.getSuperclass();
                }
            }
            if (f == null) return null;
            f.setAccessible(true);
            return (View) f.get(o);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 自定义 tag key（不用模块 R.id，避免资源依赖）。 */
    private static final int BELL_GUARD_TAG = 0x7F0A0B01;

    private static void apply(Object container, boolean land) {
        View secondLine = getField(container, "mSecondLineContainer");
        final ViewGroup rightSys = (ViewGroup) getField(container, "mRightSystemIcons");
        final View extraCtn = getField(container, "rightExtraStatusIconContainer");
        final View rightCtn = getField(container, "rightStatusIconContainer");
        // extra_system_icon_area（second_line 内，split_extra_icons 的原父，竖屏还原用）
        final ViewGroup extraArea = (ViewGroup) getField(container, "mExtraSystemIconArea");
        if (secondLine == null || rightSys == null || extraCtn == null) return;

        if (land) {
            // 1) 隐藏 second_line 整行
            if (secondLine.getVisibility() != View.GONE) secondLine.setVisibility(View.GONE);
            // 2) 方案 D：reparent 整个 rightExtraStatusIconContainer（split_extra_icons，
            //    含铃铛）到 system_icon_area（RTL）index 0 = 最右。
            //    ★ 铃铛留在 split_extra_icons（view 不变）→ mRightExtraDarkManager.mGroup
            //      引用不变 → 铃铛图标更新（铃声↔静音）走 handleSet 正常命中。
            //    ★ 整个容器（非铃铛）移动，绕开 StatusIconContainer 的
            //      shouldShowByPolicy / underflow / mNextContainer 逻辑。
            applyBell(extraCtn, rightSys);
            // 3) 持续守护：vivo 每帧可能把 split_extra_icons 重新放回 second_line，
            //    布局变化时 re-apply。
            if (rightCtn != null && rightCtn.getTag(BELL_GUARD_TAG) == null) {
                rightCtn.setTag(BELL_GUARD_TAG, Boolean.TRUE);
                rightCtn.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
                    @Override
                    public void onLayoutChange(View v, int l, int t, int r, int b,
                                               int ol, int ot, int or, int ob) {
                        applyBell(extraCtn, rightSys);
                    }
                });
            }
        } else {
            // 竖屏：还原 second_line 可见，split_extra_icons 还给 vivo 原父
            // extra_system_icon_area（mExtraSystemIconArea）。
            if (secondLine.getVisibility() != View.VISIBLE) secondLine.setVisibility(View.VISIBLE);
            try {
                ViewGroup restoreTo = extraArea != null ? extraArea : (ViewGroup) secondLine;
                if (extraCtn.getParent() != restoreTo) {
                    ViewGroup oldParent = (ViewGroup) extraCtn.getParent();
                    if (oldParent != null) oldParent.removeView(extraCtn);
                    restoreTo.addView(extraCtn);
                    CcFlowProbe.append(MARK, "extra container restored (portrait)\n");
                }
            } catch (Throwable t) {
                CcFlowProbe.append(MARK, "restore extra err " + t + "\n");
            }
        }
    }

    /** split_extra_icons reparent（幂等）：extraCtn 移到 rightSys（system_icon_area）index 0。竖屏不动作。 */
    private static void applyBell(View extraCtn, ViewGroup rightSys) {
        try {
            if (rightSys == null || extraCtn == null) return;
            boolean land = rightSys.getResources().getConfiguration().orientation
                    == android.content.res.Configuration.ORIENTATION_LANDSCAPE;
            if (!land) return; // 竖屏：vivo 原生管理，不干预
            if (extraCtn.getParent() == rightSys) return; // 已就位
            ViewGroup oldParent = (ViewGroup) extraCtn.getParent();
            if (oldParent != null) oldParent.removeView(extraCtn);
            rightSys.addView(extraCtn, 0);
            CcFlowProbe.append(MARK, "split_extra_icons -> system_icon_area[0]\n");
        } catch (Throwable t) {
            CcFlowProbe.append(MARK, "applyBell err " + t + "\n");
        }
    }
}

package com.android.originchanger;

import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.widget.RelativeLayout;
import android.widget.TextView;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * 修复控制中心开关状态文字提醒（Wi-Fi / 蓝牙 / 方向锁定等，id = qs_tile_tip）。
 *
 * ── 消失原因（实测 + XML 实证）──────────────────────────────────────
 * vivo_super_qs_header_layout.xml：
 *   qs_footer_actions_edit_container（FrameLayout）
 *       layout_toStartOf="@id/qs_footer_actions_container"
 *       → 装着 VivoQSPanelTileTipToast @id/qs_tile_tip
 * QsTopBarStyler 把按钮容器 qs_footer_actions_container 改成了
 * MATCH_PARENT + ALIGN_PARENT_START（x=140 起，铺满整行），于是
 * 「位于它左边」的 edit_container 宽度被挤成 0，qs_tile_tip 画不出来。
 *
 * ── 系统原生机制（不改动，天然保留）─────────────────────────────────
 * QSCenterWindowView.showQsTileTip(String)：
 *   弹出时调 notifyFgsTipsVisibilityChanged(tip, true, true) → 挤掉隐私条
 *   1.8s 后淡出并调 notifyFgsTipsVisibilityChanged(tip, false, true) → 恢复隐私条
 * 本类只修宽度与位置（translationX/Y），绝不碰 alpha / visibility / animate()，
 * 所以 200ms 淡入、1.8s 停留、淡出以及「挤掉隐私条」全部走原生。
 *
 * ── 目标位置 ───────────────────────────────────────────────────────
 * 与当前隐私条（privacy_chip）所在位置一致：状态栏上方、水平居中。
 * 实测 privacy_chip 盒子 x=428..1012（中心 720），y=176..256（中心 216）。
 */
final class CcTileTipFix {

    private static final String TAG = "CcTileTipFix";
    static final boolean ENABLED = true;

    private static final String CLS_CTN =
            "com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.VivoSuperQSContainer";
    private static final String MARK = "tiletip.mark";

    private CcTileTipFix() {}

    static void install(XposedInterface xposed, ClassLoader pluginCl,
                        CcBigCardCorner.LogSink sink) {
        if (!ENABLED || xposed == null || pluginCl == null) return;
        try {
            final Class<?> ctn = Class.forName(CLS_CTN, false, pluginCl);
            final Method onAttach = ctn.getDeclaredMethod("onAttachedToWindow");
            onAttach.setAccessible(true);
            xposed.hook(onAttach).intercept(chain -> {
                Object r = chain.proceed();
                try {
                    Field f = ctn.getDeclaredField("rvFirst");
                    f.setAccessible(true);
                    Object rv = f.get(chain.getThisObject());
                    if (rv instanceof View) attach((View) rv);
                } catch (Throwable t) {
                    CcFlowProbe.append(MARK, "hook err " + t + "\n");
                }
                return r;
            });
            CcFlowProbe.append(MARK, "install ok\n");
            sink.log(android.util.Log.INFO, TAG, "qs_tile_tip fix installed");
        } catch (Throwable t) {
            CcFlowProbe.append(MARK, "install FAIL " + t + "\n");
            sink.log(android.util.Log.WARN, TAG, "install fail: " + t);
        }
    }

    private static void attach(final View anchor) {
        anchor.getViewTreeObserver().addOnPreDrawListener(
                new ViewTreeObserver.OnPreDrawListener() {
                    private View cachedBox;
                    private View cachedTip;

                    @Override
                    public boolean onPreDraw() {
                        try {
                            View root = anchor.getRootView();
                            if (root == null) return true;
                            if (cachedTip == null || !cachedTip.isAttachedToWindow()) {
                                cachedTip = findByIdSuffix(root, "qs_tile_tip");
                            }
                            if (cachedBox == null || !cachedBox.isAttachedToWindow()) {
                                cachedBox = findByIdSuffix(root, "qs_footer_actions_edit_container");
                            }
                            android.util.DisplayMetrics cdm = root.getResources().getDisplayMetrics();
                            if (cdm.widthPixels > cdm.heightPixels) return true; // 横屏由 QsTopBarStyler 统一负责
                            if (cachedBox == null || !(cachedTip instanceof TextView)) return true;
                            apply(cachedBox, (TextView) cachedTip, root);
                        } catch (Throwable ignored) {
                        }
                        return true;
                    }
                });
    }

    private static void apply(View box, TextView tip, View root) {
        // 1) 修容器宽度：去掉一切左右约束规则，设 match_parent，保证不再被挤成 0 宽
        ViewGroup.LayoutParams lp = box.getLayoutParams();
        if (lp instanceof RelativeLayout.LayoutParams) {
            RelativeLayout.LayoutParams rlp = (RelativeLayout.LayoutParams) lp;
            boolean dirty = (rlp.width != ViewGroup.LayoutParams.MATCH_PARENT)
                    || rlp.leftMargin != 0 || rlp.rightMargin != 0;
            int[] horizRules = {
                    RelativeLayout.LEFT_OF, RelativeLayout.RIGHT_OF,
                    RelativeLayout.START_OF, RelativeLayout.END_OF,
                    RelativeLayout.ALIGN_LEFT, RelativeLayout.ALIGN_RIGHT,
                    RelativeLayout.ALIGN_START, RelativeLayout.ALIGN_END,
                    RelativeLayout.ALIGN_PARENT_LEFT, RelativeLayout.ALIGN_PARENT_RIGHT,
                    RelativeLayout.ALIGN_PARENT_START, RelativeLayout.ALIGN_PARENT_END
            };
            for (int rule : horizRules) {
                if (rlp.getRules()[rule] != 0) { dirty = true; break; }
            }
            if (dirty) {
                for (int rule : horizRules) rlp.removeRule(rule);
                rlp.leftMargin = 0;
                rlp.rightMargin = 0;
                rlp.width = ViewGroup.LayoutParams.MATCH_PARENT;
                if (rlp.height <= 0) rlp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                box.setLayoutParams(rlp);
            }
        }

        int w = tip.getWidth(), h = tip.getHeight();
        if (w <= 0 || h <= 0) return;

        // 2) 水平居中 & 固定垂直位置（不读正在做显示动画的 privacy_chip 屏幕坐标，
        //    否则隐私条动画期间 tip 每帧追着变并每帧写日志，抖且刷盘）
        float targetCenterX, targetCenterY;
        android.util.DisplayMetrics tdm = tip.getResources().getDisplayMetrics();
        boolean land = tdm.widthPixels > tdm.heightPixels;
        if (land) {
            // 横屏：开关提示位置与隐私条一致（iOS 顶部隐私提示实测中心 1560,56）
            targetCenterX = 1560f;
            targetCenterY = 56f;
        } else {
            targetCenterX = root.getWidth() > 0 ? root.getWidth() / 2f : 720f;
            targetCenterY = Float.NaN;
            View statusRow = findByIdSuffix(root, "first_line_qs_status_icon");
            if (statusRow != null) {
                int[] rl = new int[2];
                statusRow.getLocationOnScreen(rl);
                targetCenterY = rl[1] - 90f;   // 实测隐私条中心 y≈216，稳定不随隐私动画变
            }
            if (Float.isNaN(targetCenterY)) return;
        }

        if (tip.getGravity() != Gravity.CENTER) {
            tip.setGravity(Gravity.CENTER);
        }
        int[] tl = new int[2];
        tip.getLocationOnScreen(tl);
        float curCenterX = tl[0] + w / 2f;
        float curCenterY = tl[1] + h / 2f;
        float dx = targetCenterX - curCenterX;
        float dy = targetCenterY - curCenterY;
        if (Math.abs(dx) > 1f || Math.abs(dy) > 1f) {
            tip.setTranslationX(tip.getTranslationX() + dx);
            tip.setTranslationY(tip.getTranslationY() + dy);
        }
    }

    private static View findByIdSuffix(View v, String name) {
        try {
            int id = v.getId();
            if (id != View.NO_ID) {
                String n = v.getResources().getResourceEntryName(id);
                if (name.equals(n)) return v;
            }
        } catch (Throwable ignored) {
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                View hit = findByIdSuffix(g.getChildAt(i), name);
                if (hit != null) return hit;
            }
        }
        return null;
    }
}

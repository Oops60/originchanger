package com.android.originchanger;

import android.view.View;

import io.github.libxposed.api.XposedInterface;

/**
 * 隐私/服务提示定位（hook 版）。
 *
 * ══════════════════════════════════════════════════════════════
 * 前几轮全部失败的根本原因（反编译实证，2026-12-06）
 * ══════════════════════════════════════════════════════════════
 *   屏幕上的「相机 正在使用」在 `VivoAnimationLinearLayout`（id privacy_chip）
 *   里，而它**重写了 onLayout，把每个子 View 硬编码到 x=0**：
 *
 *       for (int i5 = 0; i5 < getChildCount(); i5++) {
 *           View childAt = getChildAt(i5);
 *           int i6 = (int) (height - (measuredHeight / 2.0f));
 *           childAt.layout(0, i6, measuredWidth, measuredHeight + i6);  // ← x 恒为 0
 *       }
 *
 *   并且位置/透明度由内部的 AnimationIconState 用**属性动画**驱动：
 *
 *       public final void applyToView(View view) {
 *           view.setTranslationX(this.mXTranslation - 60.0f);
 *           animateTo(view, ...);   // animateAlpha / animateX / animateScale
 *       }
 *
 *   → 所以我们 setTranslation / 改 marginTop 都会被它覆盖或忽略。
 *     这也解释了为什么「标记说 moved 了，视觉一点没动」。
 *
 * ══════════════════════════════════════════════════════════════
 * 现在怎么做
 * ══════════════════════════════════════════════════════════════
 *   1. hook `VivoAnimationLinearLayout.onLayout` —— vivo 摆完之后，
 *      把**整个容器**（privacy_chip 自己）挪到状态栏上方并水平居中。
 *      挪容器而不是挪子 View，就不会和它内部 x=0 的硬编码打架。
 *   2. hook 它的 `applyToView` 之后做一次校正 —— 因为属性动画每帧会
 *      改 translationX，我们在动画回调之后覆盖成目标值。
 *
 *   只改容器的 translation，不动 vivo 的布局与动画对象本身。
 */
final class PrivacyChipStyler {

    private static final String TAG = "PrivacyChip";

    /** 与状态栏之间的间距（dp）。 */
    private static final int GAP_DP = 8;

    private static boolean sHooked;

    private PrivacyChipStyler() {}

    /**
     * 依次用：给定的 loader → 本类的 loader → 系统 loader → 当前线程上下文 loader。
     *
     * 为什么需要多试：这个类在 SystemUI 主 dex，而传入的 pluginCl 是插件
     * ClassLoader，两者不是同一条链（2026-12-06 实证：直接 Class.forName 失败，
     * 连 privacy-hook-fail 都没写出来）。
     */
    private static Class<?> loadAny(ClassLoader primary, String name) {
        ClassLoader[] candidates = {
                primary,
                PrivacyChipStyler.class.getClassLoader(),
                ClassLoader.getSystemClassLoader(),
                Thread.currentThread().getContextClassLoader()
        };
        for (ClassLoader l : candidates) {
            if (l == null) continue;
            try {
                return Class.forName(name, false, l);
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    /** 安装 hook。由 CcGroupExpand 在模块 install 时调用。 */
    static void install(XposedInterface xposed, ClassLoader cl, Object sinkObj) {
        CcGroupExpand.debugMarkStatic("privacy-install-enter");
        if (sHooked) return;
        sHooked = true;
        try {
            // ⚠ VivoAnimationLinearLayout 在 **SystemUI 主 dex**，不在插件里。
            //   用 pluginCl 加载会 ClassNotFound（caller 那个 loader 找不到）。
            //   所以先试 pluginCl，失败再退回本模块自己的 ClassLoader 链。
            Class<?> cls = loadAny(cl,
                    "com.vivo.systemui.serviceAndPermission.VivoAnimationLinearLayout");
            if (cls == null) {
                CcGroupExpand.debugMarkStatic("privacy-class-notfound");
                return;
            }
            CcGroupExpand.debugMarkStatic("privacy-class-ok");

            // ① onLayout 之后校正（最可靠：每次布局都会经过）
            java.lang.reflect.Method onLayout = null;
            for (java.lang.reflect.Method m : cls.getDeclaredMethods()) {
                if ("onLayout".equals(m.getName()) && m.getParameterCount() == 4) {
                    onLayout = m;
                    break;
                }
            }
            if (onLayout != null) {
                onLayout.setAccessible(true);
                xposed.hook(onLayout).intercept(new XposedInterface.Hooker() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        Object r = chain.proceed();
                        try {
                            Object self = chain.getThisObject();
                            if (self instanceof View) {
                                position((View) self);
                            }
                        } catch (Throwable t) {
                            Safety.fail("privacy-layout", t);
                        }
                        return r;
                    }
                });
                CcGroupExpand.debugMarkStatic("privacy-hook-layout");
            } else {
                CcGroupExpand.debugMarkStatic("privacy-no-onlayout");
            }

            // ② applyToView 之后校正（属性动画每帧会改 translationX）
            Class<?> stateCls = null;
            for (Class<?> inner : cls.getDeclaredClasses()) {
                if ("AnimationIconState".equals(inner.getSimpleName())) {
                    stateCls = inner;
                    break;
                }
            }
            if (stateCls != null) {
                for (java.lang.reflect.Method m : stateCls.getDeclaredMethods()) {
                    if ("applyToView".equals(m.getName()) && m.getParameterCount() == 1) {
                        m.setAccessible(true);
                        xposed.hook(m).intercept(new XposedInterface.Hooker() {
                            @Override
                            public Object intercept(XposedInterface.Chain chain)
                                    throws Throwable {
                                Object r = chain.proceed();
                                try {
                                    Object arg = chain.getArg(0);
                                    if (arg instanceof View) {
                                        View v = (View) arg;
                                        // ⚠ applyToView 里 vivo 会执行
                                        //   view.setTranslationX(mXTranslation - 60f)
                                        //   这个 -60f 让内容整体左漂，必须清掉，
                                        //   否则即使容器居中，文字仍然偏左。
                                        if (Math.abs(v.getTranslationX()) > 0.5f) {
                                            v.setTranslationX(0f);
                                        }
                                        Object parent = v.getParent();
                                        if (parent instanceof View) {
                                            position((View) parent);
                                        }
                                    }
                                } catch (Throwable t) {
                                    Safety.fail("privacy-apply", t);
                                }
                                return r;
                            }
                        });
                        CcGroupExpand.debugMarkStatic("privacy-hook-apply");
                        break;
                    }
                }
            }
            CcGroupExpand.debugMarkStatic("privacy-hooked");
        } catch (Throwable t) {
            CcGroupExpand.debugMarkStatic("privacy-hook-fail");
        }
    }

    /**
     * 把 privacy_chip 容器挪到状态栏上方并水平居中。
     *
     * ══════════════════════════════════════════════════════════════
     * 实测关键数据（/sdcard/privacy_live.txt，2026-12-06）
     * ══════════════════════════════════════════════════════════════
     *   privacy_chip (VivoAnimationLinearLayout) 584x80  screen=152,536
     *        trans=0.0,160.0        ← vivo 确实在用 translationY，改它有效
     *     └─ split_front_service (VivoFrontServiceView) 479x80 alpha=0.13
     *          └─ front_service_content (LinearLayout) 479x112 alpha=1.0
     *               ├─ front_service_text "1 项服务正在运行" 446x112
     *               └─ front_service_arrow 25x112
     *   first_line_qs_status_icon  1136x80  screen=152,306  trans=0.0,138.0
     *
     *   真正可见的是 front_service_content（alpha=1.0），
     *   但它的 x 被 VivoAnimationLinearLayout.onLayout 硬编码成 0，
     *   所以只能改**容器 privacy_chip** 的 translation。
     */
    private static void position(View chip) {
        try {
            int w = chip.getWidth();
            int h = chip.getHeight();
            if (w <= 0 || h <= 0) return;

            View root = chip;
            while (root.getParent() instanceof View) {
                root = (View) root.getParent();
            }
            View statusRow = QsTopBarStyler.findByIdName(
                    root, "first_line_qs_status_icon", 0);
            if (statusRow == null) return;

            int[] chipLoc = new int[2];
            int[] rowLoc = new int[2];
            chip.getLocationOnScreen(chipLoc);
            statusRow.getLocationOnScreen(rowLoc);

            float density = chip.getResources().getDisplayMetrics().density;
            int screenW = root.getWidth();

            // 用**可见子 View** 的实际尺寸算居中（容器宽 584 但内容只有 479）
            int visW = w;
            int visH = h;
            View content = QsTopBarStyler.findByIdName(chip, "front_service_content", 0);
            if (content != null && content.getWidth() > 0) {
                visW = content.getWidth();
                visH = content.getHeight();
            }

            float wantX, wantY;
            boolean land = chip.getResources().getConfiguration().orientation
                    == android.content.res.Configuration.ORIENTATION_LANDSCAPE;
            if (land) {
                // 横屏参考 iOS 隐私提示：顶部水平居中，iOS 实测文字中心=(1560,56)。
                // （原逻辑放在状态栏正上方，横屏状态栏顶 y≈49，会把隐私条推到屏幕上方之外 y<0）
                wantX = 1560f - visW / 2f;
                wantY = 56f - visH / 2f;
            } else {
                wantX = (screenW - visW) / 2f;
                wantY = rowLoc[1] - visH - GAP_DP * density;
            }

            float dx = wantX - chipLoc[0];
            float dy = wantY - chipLoc[1];
            if (Math.abs(dx) < 1f && Math.abs(dy) < 1f) return;

            chip.setTranslationX(chip.getTranslationX() + dx);
            chip.setTranslationY(chip.getTranslationY() + dy);
            CcGroupExpand.debugMarkStatic("privacy-chip-pos");
            CcGroupExpand.writeFileStatic("/sdcard/privacy_chip.txt",
                    "chip wh=" + w + "x" + h + " screen=" + chipLoc[0] + "," + chipLoc[1]
                    + "\nvisibleContent=" + visW + "x" + visH
                    + "\nrow screen=" + rowLoc[0] + "," + rowLoc[1]
                    + "\nwant=" + wantX + "," + wantY
                    + "\ndx=" + dx + " dy=" + dy
                    + "\ntrans=" + chip.getTranslationX() + "," + chip.getTranslationY());
        } catch (Throwable ignored) {
        }
    }
}

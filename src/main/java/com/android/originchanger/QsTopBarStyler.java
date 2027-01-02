package com.android.originchanger;

import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.RelativeLayout;

/**
 * 仿 iOS：把「设置」和「编辑」两个按钮摆到 QS 顶部的左右两边。
 *
 * ══════════════════════════════════════════════════════════════
 * 现状（2026-12-06 实测 dump，见 /sdcard/qs_topbar_probe.txt）
 * ══════════════════════════════════════════════════════════════
 *   VivoSuperQSHeader (super_qs_header)                 1136x452
 *     └─ RelativeLayout (qs_header_inner)               1136x112   @ y=340
 *          rules: 12 = ALIGN_PARENT_BOTTOM  ← 贴在 header 底部
 *          ├─ HoverLinearLayout (qs_footer_actions_container)  284x112 @ x=852
 *          │     rules: 11 = ALIGN_PARENT_END  ← 靠右
 *          │     [0] vivo_icon_setting    112x112 @ x=0
 *          │     [1] vivo_icon_edit       112x112 @ x=172
 *          │     [2] vivo_icon_ai_launcher (GONE)
 *          │     [3] vivo_icon_menu        (GONE)
 *          └─ FrameLayout (qs_footer_actions_edit_container)   804x112 @ x=0
 *
 *   → 原状态：两个按钮并排挤在右上角，且整行贴在 header 底部。
 *   → iOS：设置在最左、编辑在最右，且紧贴状态栏下方（靠上）。
 *
 * ══════════════════════════════════════════════════════════════
 * 怎么改（不新建按钮，只重排现有的两个）
 * ══════════════════════════════════════════════════════════════
 *   1. 动作容器 284(wrap) → MATCH_PARENT，去掉 ALIGN_PARENT_END
 *   2. setting 与 edit 之间插一个 width=0/weight=1 的透明 spacer，
 *      把 edit 顶到最右边
 *   3. 把承载行 qs_header_inner 从「贴底」改成「贴顶」，整体上移
 *      —— 用户反馈「没有上移」就是这一步没做
 *
 *   为什么用 spacer：HoverLinearLayout 是水平 LinearLayout，子 View 的
 *   gravity 管不了横向落点，只有 weight 能吃掉剩余空间；给按钮本身设
 *   weight 会把图标拉宽变形，所以只能插占位 View。
 *
 *   GONE 的 ai_launcher / menu 原样留着，不动 vivo 的逻辑。
 */
final class QsTopBarStyler {

    /** spacer 的标记，避免重复插入。 */
    private static final String SPACER_TAG = "oc-topbar-spacer";

    /**
     * 是否用 translation 把按钮精确对齐到磁贴边缘。
     *
     * ⚠ 默认 **false**（2026-12-07）。
     *   true 会让按钮在通知中心/控制中心切换时抽搐 —— 因为 translation
     *   是绘制期偏移，不跟随布局，而 OnPreDraw 每帧重算会把它推来推去。
     *   现在只用 LayoutParams 分列，位置由 vivo 布局系统决定，绝对不跳。
     *   只有在你确实需要那 13px 精确对齐、且接受抖动时才改回 true。
     */
    private static final boolean ALIGN_BUTTONS_BY_TRANSLATION = false;

    /**
     * 隐私提示距父容器顶部的固定距离（dp）。
     *
     * ══════════════════════════════════════════════════════════════
     * 为什么必须是常量，不能按坐标算
     * ══════════════════════════════════════════════════════════════
     *  实测几何（2026-12-07，uiautomator dump）：
     *    vivo_split_qs_status_icons_container  top = 168px (42dp)
     *    first_line_qs_status_icon             y   = 306px (76.5dp)
     *    privacy_chip 原生位置                  y   = 536px  ← 在状态栏下面
     *
     *  可用空白 = 306 - 168 = 138px，chip 高 80px。取 2dp 让它紧贴父容器顶，
     *  视觉上就落在状态栏上方。
     *
     *  ⚠ 绝对不要改成「(状态栏top - 父容器top - chipH)/2」这种按坐标算的写法
     *    —— 那两个坐标在展开动画期间每帧都在变，会算出每帧不同的值 →
     *    上下抽搐。已实证：标记出现过 263/315/368/531/1032 五个不同值。
     */
    private static final int PRIVACY_TOP_DP = 2;

    /**
     * 是否把隐私提示移到「状态栏上方并水平居中」。
     *
     * ══════════════════════════════════════════════════════════════
     * 2026-12-10 重新开启（原来是 false）
     * ══════════════════════════════════════════════════════════════
     *  用户反馈：「隐私条又偶尔回归到原位置了，修复」。
     *
     *  之前关掉是因为 2026-12-07 观察到「通知中心/控制中心切换时抽搐」。
     *  但后来位移逻辑已经补了三道防护（见下方 shiftChip）：
     *    1) 引用失效检测：面板重建后旧引用游离 → 整体重新 resolveRefs
     *    2) 常量位移 PRIVACY_TOP_DP（不按坐标算，避免每帧算出不同值）
     *    3) 关闭时把残留 translation 清回 0
     *  抽搐的根因（按坐标算）已经不存在了，所以重新打开。
     *
     *  ⚠ 如果又出现抽搐，先查是不是有人在每帧改 translation，
     *    **不要**直接把这个开关关回去 —— 那样隐私条会退回原位。
     */
    private static final boolean ENABLE_PRIVACY_SHIFT = true;

    /**
     * 隐私提示「真身」定位器开关（只读，不改行为）。
     *
     * 前几轮一直在改错的 View：privacy_chip 实测 alpha 只有 0.04~0.06、
     * 宽度常为 0，不可能是屏幕上清晰可见的那条。这个探针在它真正显示
     * （alpha>0.9、宽高正常）的瞬间抓现场，一次性锁定真身。
     */
    private static final boolean ENABLE_PRIVACY_LIVE_PROBE = false;

    /**
     * 「设置/编辑」这一行距 header 顶部的距离（dp）。
     *
     * 原来是 ALIGN_PARENT_TOP 直接贴顶（y=0），用户反馈「太靠上」。
     * 往下让一段，落到状态栏那一带的视觉高度上。
     */
    private static final int BUTTON_TOP_DP = 22;

    /**
     * 顶部状态栏图标组下移量（dp）。
     *
     * ⚠ 调参记录（都是实测，别再凭感觉挪）：
     *   32dp(128px) → 偏上，用户「再下一点」
     *   42dp(168px) → 用户「没感觉有变化」（实测 translationY=167.74 确实生效，
     *                 只是 168px 在 1440x3168 的屏上仅占 5%，肉眼几乎看不出）
     *   72dp(288px) → 用户「状态栏太下」，过头
     *   → 回到 42dp 并保持不变。LiquidOS 的 55dp 不适用：它把原生 header
     *     整条 alpha=0 隐藏后自绘一套，需求的留白本来就不同。
     */
    private static final int STATUS_SHIFT_DP = 43;

    private QsTopBarStyler() {}

    /**
     * 从 QS 面板根往下找 header，应用左右分列 + 上移。
     *
     * 由 CcGroupExpand 在连接组布局完成后调用（那时整棵树都在）。
     *
     * ⚠ 不做全局「只做一次」短路：vivo 每次展开面板都可能重建 header，
     *   短路会导致第二次展开后又变回原样。这里每次都按当前实际状态判断，
     *   tryApply 本身是幂等的。
     */
    private static java.lang.ref.WeakReference<View> sPanelRootRef =
            new java.lang.ref.WeakReference<View>(null);

    static void apply(final View anyViewInPanel) {
        if (anyViewInPanel == null) return;
        // 修复（2026-12-28 晚）：不再在横屏直接 return —— apply 只在 attach 时调一次，
        // 若 attach 时是横屏，之后切到竖屏将永远不会执行 tryApply（按钮分列/状态栏偏移全丢）。
        // 改为按当前方向分派 + 主线程低频巡检兜底方向切换。
        try {
            View root = anyViewInPanel;
            while (root.getParent() instanceof View) {
                root = (View) root.getParent();
            }
            final View rootRef = root;
            sPanelRootRef = new java.lang.ref.WeakReference<View>(rootRef);
            // ══════════════════════════════════════════════════════════
            // ⚠⚠ 延迟 400ms 再动顶部栏（2026-12-07 alpha-trace 实证）
            // ══════════════════════════════════════════════════════════
            //  用户反馈：「顶部按钮出现两次，第一次在下面组件出现之前」。
            //
            //  alpha-trace 拿到了完整 alpha 序列：
            //    第 1 轮 0 → 0.2166 → … → 1.0   （38 步弹簧，vivo 的
            //             QSCenterWindowView.instantCollapsed）
            //    reset  → 0
            //    第 2 轮 0 → 1.0 → 0.7247 → … → 0  （instantExpand）
            //
            //  也就是说 vivo 在 QS 中心初始化时**本来就会跑两轮**：
            //  collapsed 一次、expand 一次。
            //
            //  但旧代码 `root.post(...)` 在**第一帧**就改 header/actions
            //  的 LayoutParams → requestLayout → vivo 认为布局需求变了
            //  → 再跑一遍 instantExpand → 多出第三轮弹簧。
            //
            //  解法：等 vivo 两轮动画彻底跑完（约 350ms）再动布局。
            //  那时改 LayoutParams 不会再触发重播。
            // ══════════════════════════════════════════════════════════
            root.postDelayed(new Runnable() {
                public void run() {
                    dispatchForOrientation(rootRef, 0);
                }
            }, 400L);
            ensurePeriodicCheck();
        } catch (Throwable t) {
            CcGroupExpand.debugMarkStatic("topbar-apply-fail");
        }
    }

    private static final android.os.Handler sMainHandler =
            new android.os.Handler(android.os.Looper.getMainLooper());
    private static boolean sPeriodicStarted = false;

    /** 按当前方向执行：竖屏跑完整 tryApply；横屏只确保按钮被隐藏（不碰横屏按钮排版与状态栏）。 */
    private static void dispatchForOrientation(View root, int attempt) {
        try {
            if (root == null) return;
            if (isPortrait(root)) {
                CcGroupExpand.debugMarkStatic("tryapply-fire");
                if (!tryApply(root, 0)) {
                    root.postDelayed(new Runnable() {
                        public void run() { tryApply(root, 1); }
                    }, 300L);
                }
            } else {
                ensureLandscapeButtonHidden(root);
            }
        } catch (Throwable t) {
            CcGroupExpand.debugMarkStatic("dispatch-fail");
        }
    }

    private static View sLandPrivRoot, sLandTipRoot;
    private static long sLastPrivLogMs = 0L, sLastTipLogMs = 0L;

    private static android.util.DisplayMetrics landDm(View v) {
        // 用系统级 DisplayMetrics：逻辑方向随旋转更新，且不依赖 View 是否 attach（privacy_chip 未显示时 0x0/未 attach）。
        return android.content.res.Resources.getSystem().getDisplayMetrics();
    }

    /** 横屏判断统一用 panel root 的 Display（逻辑方向），避免子 View resources 返回物理竖屏尺寸。 */
    private static boolean isLandScreen(View v) {
        android.util.DisplayMetrics dm = landDm(v);
        return dm.widthPixels > dm.heightPixels;
    }

    private static View sLandPrivacyVisible = null;
    /** 找屏幕上可见的 privacy_chip（存在多个同名实例，第一个常是隐藏 0x0 的；必须取 isShown 且尺寸>0 的）。 */
    private static View findVisiblePrivacyChip(View root) {
        if (root == null) return null;
        if (sLandPrivacyVisible != null && sLandPrivacyVisible.getWidth() > 0 && sLandPrivacyVisible.getHeight() > 0 && sLandPrivacyVisible.isShown()) {
            return sLandPrivacyVisible;
        }
        View first = null;
        try {
            java.util.ArrayDeque<View> stack = new java.util.ArrayDeque<>();
            stack.push(root);
            while (!stack.isEmpty()) {
                View v = stack.pop();
                if (v == null) continue;
                try {
                    if (v.getId() != View.NO_ID) {
                        String nm = v.getResources().getResourceEntryName(v.getId());
                        if ("privacy_chip".equals(nm)) {
                            if (first == null) first = v;
                            if (v.getWidth() > 0 && v.getHeight() > 0 && v.isShown()) {
                                sLandPrivacyVisible = v;
                                return v;
                            }
                        }
                    }
                } catch (Throwable ignored) {}
                if (v instanceof ViewGroup) {
                    ViewGroup g = (ViewGroup) v;
                    for (int i = g.getChildCount() - 1; i >= 0; i--) stack.push(g.getChildAt(i));
                }
            }
        } catch (Throwable ignored) {}
        return first != null ? first : sLandPrivacyVisible;
    }

    /** 沿父链关闭裁剪（直到 root 或到顶），保证移出原容器/被压扁容器里的提示能画出来。 */
    private static final java.util.Set<String> sOutlineMarked = new java.util.HashSet<>();
    private static void unclipUp(View child, View stopRoot) {
        try {
            if (child != null) {
                if (child.getClipBounds() != null) child.setClipBounds(null);
                if (child.getClipToOutline()) child.setClipToOutline(false);
                if (child instanceof ViewGroup) {
                    ViewGroup cg = (ViewGroup) child;
                    if (cg.getClipChildren()) cg.setClipChildren(false);
                    if (cg.getClipToPadding()) cg.setClipToPadding(false);
                }
            }
            android.view.ViewParent p = child != null ? child.getParent() : null;
            int guard = 0;
            while (p instanceof ViewGroup && guard++ < 30) {
                ViewGroup g = (ViewGroup) p;
                if (g.getClipChildren()) g.setClipChildren(false);
                if (g.getClipToPadding()) g.setClipToPadding(false);
                if (g.getClipToOutline()) {
                    g.setClipToOutline(false);
                    try {
                        String kk = "outline-" + g.getClass().getSimpleName();
                        if (!sOutlineMarked.contains(kk)) { sOutlineMarked.add(kk); CcGroupExpand.debugMarkStatic(kk); }
                    } catch (Throwable ignored) {}
                }
                if (g.getClipBounds() != null) g.setClipBounds(null);
                p = g.getParent();
            }
        } catch (Throwable ignored) {}
    }

    /** 横屏隐私条闭环定位：直接按屏幕坐标把 privacy_chip 中心放在 (1560,56)（iOS 隐私提示实测中心）。 */
    private static boolean sPrivTxResetOnce = false;
    private static View sPrivWatchChip = null;
    private static boolean sPrivTouched = false;
    private static final android.view.View.OnLayoutChangeListener sPrivLayoutListener = new android.view.View.OnLayoutChangeListener() {
        @Override
        public void onLayoutChange(View v, int left, int top, int right, int bottom,
                                   int oldLeft, int oldTop, int oldRight, int oldBottom) {
            alignPrivacyInParent(v);
        }
    };

    private static void alignPrivacyInParent(View c) {
        try {
            if (c == null) return;
            if (!isLandScreen(c)) {
                // 离开横屏：不手动挪动位置，仅触发一次原生布局归位，保证竖屏完全原生
                if (sPrivTouched) {
                    sPrivTouched = false;
                    c.requestLayout();
                }
                return;
            }
            android.view.ViewParent pvp = c.getParent();
            if (!(pvp instanceof ViewGroup)) return;
            int w = c.getWidth(), h = c.getHeight();
            int pw = ((ViewGroup) pvp).getWidth();
            if (w <= 0 || h <= 0 || pw <= 0) return;
            int targetLeft = (pw - w) / 2;
            int delta = targetLeft - c.getLeft();
            if (delta != 0) {
                sPrivTouched = true;
                c.offsetLeftAndRight(delta);
            }
        } catch (Throwable ignored) {}
    }

    private static void ensureLandscapePrivacy(final View root) { 
        try {
            if (sLandPrivRoot == root) return;
            sLandPrivRoot = root;
            root.getViewTreeObserver().addOnPreDrawListener(
                    new android.view.ViewTreeObserver.OnPreDrawListener() {
                        public boolean onPreDraw() {
                            try {
                                View c = findVisiblePrivacyChip(root);
                                if (c != null && !c.isAttachedToWindow()) c = null;
                                if (c == null) return true;
                                if (sPrivWatchChip != c) {
                                    if (sPrivWatchChip != null) {
                                        try { sPrivWatchChip.removeOnLayoutChangeListener(sPrivLayoutListener); } catch (Throwable ignored) {}
                                    }
                                    sPrivWatchChip = c;
                                    c.addOnLayoutChangeListener(sPrivLayoutListener);
                                }
                                // 节流：每帧只做绝对位置幂等对齐（内部无对象分配、不写文件、不读屏幕位置）
                                alignPrivacyInParent(c);
                            } catch (Throwable ignored) {}
                            return true;
                        }
                    });
            CcGroupExpand.debugMarkStatic("privacy-offset-guard-v2");
        } catch (Throwable ignored) {}
    }

    private static void ensureLandscapeTileTip(final View root) {
        try {
            if (sLandTipRoot == root) return;
            sLandTipRoot = root;
            root.getViewTreeObserver().addOnPreDrawListener(
                    new android.view.ViewTreeObserver.OnPreDrawListener() {
                        public boolean onPreDraw() {
                            try {
                                View t = findByIdName(root, "qs_tile_tip", 0);
                                if (!(t instanceof android.widget.TextView)) return true;
                                android.widget.TextView tip = (android.widget.TextView) t;
                                if (!isLandScreen(tip)) return true;
                                unclipUp(tip, root);
                                // 顶栏被压成 1px 高，会把 qs_tile_tip 测成 1px 高导致文字画不出；固定高度并居中
                                ViewGroup.LayoutParams tlp = tip.getLayoutParams();
                                if (tlp != null && tlp.height != 80) {
                                    tlp.height = 80;
                                    tip.setLayoutParams(tlp);
                                }
                                if (tip.getGravity() != android.view.Gravity.CENTER) {
                                    tip.setGravity(android.view.Gravity.CENTER);
                                }
                                int w = tip.getWidth(), h = tip.getHeight();
                                int[] loc = new int[2];
                                tip.getLocationOnScreen(loc);
                                if (w > 0 && h > 0) {
                                    float curCx = loc[0] + w / 2f;
                                    float curCy = loc[1] + h / 2f;
                                    float dx = (float) (landDm(tip).widthPixels / 2) - curCx;
                                    float dy = 56f - curCy;
                                    if (Math.abs(dx) > 1f) tip.setTranslationX(tip.getTranslationX() + dx);
                                    if (Math.abs(dy) > 1f) tip.setTranslationY(tip.getTranslationY() + dy);
                                    loc = new int[2];
                                    tip.getLocationOnScreen(loc);
                                }
                                long now = System.currentTimeMillis();
                                if (now - sLastTipLogMs > 800L) {
                                    sLastTipLogMs = now;
                                    java.io.FileWriter fw = new java.io.FileWriter(
                                        "/data/user_de/0/com.android.systemui/originchanger/land_tile_tip_pos.txt", false);
                                    fw.write("vis=" + tip.getVisibility() + " alpha=" + tip.getAlpha()
                                        + " text='" + tip.getText() + "' wh=" + w + "x" + h
                                        + " center=" + (int) (loc[0] + w / 2f) + "," + (int) (loc[1] + h / 2f)
                                        + " topLeft=" + loc[0] + "," + loc[1]
                                        + " tx=" + tip.getTranslationX() + " ty=" + tip.getTranslationY());
                                    fw.close();
                                }
                            } catch (Throwable ignored) {}
                            return true;
                        }
                    });
            CcGroupExpand.debugMarkStatic("tiletip-land-hooked");
        } catch (Throwable ignored) {}
    }

    private static void ensureLandscapeButtonHidden(View root) {
        ensureLandscapePrivacy(root);
        ensureLandscapeTileTip(root);
        try {
            View header = findByIdName(root, "super_qs_header", 0);
            if (header == null) return;
            View actions = findByIdName(header, "qs_footer_actions_container", 0);
            if (actions == null) return;
            View setting = findByIdName(actions, "vivo_icon_setting", 0);
            View edit = findByIdName(actions, "vivo_icon_edit", 0);
            if (setting == null || edit == null) return;
            if (setting.getParent() != actions || edit.getParent() != actions) return;
            ensureButtonGuard(root, setting, edit);
            // guardButtons 内部横屏已强制 GONE；这里同步立即设一次，不等下一帧
            if (setting.getVisibility() != View.GONE) setting.setVisibility(View.GONE);
            if (edit.getVisibility() != View.GONE) edit.setVisibility(View.GONE);
        } catch (Throwable ignored) {}
    }

    private static void ensurePeriodicCheck() {
        if (sPeriodicStarted) return;
        sPeriodicStarted = true;
        sMainHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                try {
                    periodicCheckOnce();
                } catch (Throwable ignored) {}
                sMainHandler.postDelayed(this, 2500L);
            }
        }, 1500L);
    }

    private static void periodicCheckOnce() {
        View root = sPanelRootRef.get();
        if (root == null || root.getWindowToken() == null) return;
        View header = findByIdName(root, "super_qs_header", 0);
        if (header == null) return;
        if (isPortrait(root)) {
            // 判据：qs_header_inner 已贴顶且 topMargin = BUTTON_TOP_DP
            View inner = findByIdName(header, "qs_header_inner", 0);
            if (inner == null) return;
            ViewGroup.LayoutParams lp = inner.getLayoutParams();
            int wantTop = Math.round(BUTTON_TOP_DP
                    * inner.getResources().getDisplayMetrics().density);
            boolean ok = false;
            if (lp instanceof RelativeLayout.LayoutParams) {
                RelativeLayout.LayoutParams rlp = (RelativeLayout.LayoutParams) lp;
                ok = (rlp.getRules()[RelativeLayout.ALIGN_PARENT_TOP] != 0)
                        && rlp.getRules()[RelativeLayout.ALIGN_PARENT_BOTTOM] == 0
                        && rlp.topMargin == wantTop;
            }
            if (!ok) {
                CcGroupExpand.debugMarkStatic("periodic-portrait-fix");
                tryApply(root, 0);
            }
        } else {
            View actions = findByIdName(header, "qs_footer_actions_container", 0);
            if (actions == null) return;
            View setting = findByIdName(actions, "vivo_icon_setting", 0);
            if (setting == null) return;
            if (setting.getVisibility() != View.GONE || sBtnGuardRoot != root) {
                CcGroupExpand.debugMarkStatic("periodic-landscape-gone-fix");
                ensureLandscapeButtonHidden(root);
            } else {
                ensureLandscapePrivacy(root);
                ensureLandscapeTileTip(root);
            }
        }
    }

    private static void ensureButtonGuard(View root, View setting, View edit) {
        if (sBtnGuardRoot != root) {
            sBtnGuardRoot = root;
            final java.lang.ref.WeakReference<View> ws = new java.lang.ref.WeakReference<>(setting);
            final java.lang.ref.WeakReference<View> we = new java.lang.ref.WeakReference<>(edit);
            final java.lang.ref.WeakReference<View> wr = new java.lang.ref.WeakReference<>(root);
            root.getViewTreeObserver().addOnPreDrawListener(
                    new android.view.ViewTreeObserver.OnPreDrawListener() {
                        public boolean onPreDraw() {
                            View s = ws.get(), e = we.get(), r = wr.get();
                            if (s != null && e != null && r != null) {
                                guardButtons(s, e);
                            }
                            return true;
                        }
                    });
            CcGroupExpand.debugMarkStatic("btn-guard-hooked");
        }
    }

    private static boolean tryApply(View root, int attempt) {
        try {
            // ⚠ 必须限定在 super_qs_header 子树里找。
            //   面板里还有另一套同名 id（VivoQSHeader / VivoSuperQSEditHeader 里
            //   的 vivo_icon_setting / vivo_icon_edit），尺寸 0x0、不可见，
            //   全树广搜会先撞上它们 → parent-mismatch（2026-12-06 实证）。
            View header = findByIdName(root, "super_qs_header", 0);
            if (header == null) {
                CcGroupExpand.debugMarkStatic("topbar-no-header" + attempt);
                return false;
            }
            View actions = findByIdName(header, "qs_footer_actions_container", 0);
            if (actions == null) {
                CcGroupExpand.debugMarkStatic("topbar-no-actions" + attempt);
                return false;
            }
            View setting = findByIdName(actions, "vivo_icon_setting", 0);
            View edit = findByIdName(actions, "vivo_icon_edit", 0);
            if (setting == null || edit == null) {
                CcGroupExpand.debugMarkStatic("topbar-no-buttons");
                return false;
            }
            // 两个按钮必须真在同一容器里，否则不碰（防御）
            if (setting.getParent() != actions || edit.getParent() != actions) {
                CcGroupExpand.debugMarkStatic("topbar-parent-mismatch");
                return false;
            }

            // ── 1) 容器铺满 header 宽度
            // ⚠ 实测（/sdcard/align_probe.txt 2026-12-06）：
            //   qs_header_inner 152..1288（1136 宽），但
            //   qs_footer_actions_container 仍是 1004..1288（284 宽）——
            //   即使设了 MATCH_PARENT 也没生效，说明 vivo 在 onLayout 里
            //   按自己的规则重排了（HoverLinearLayout 会重算宽度）。
            //   所以不能只靠 LayoutParams，下面用 translation 做最终定位。
            ViewGroup.LayoutParams lp = actions.getLayoutParams();
            if (lp instanceof RelativeLayout.LayoutParams) {
                RelativeLayout.LayoutParams rlp = (RelativeLayout.LayoutParams) lp;
                if (rlp.width != ViewGroup.LayoutParams.MATCH_PARENT) {
                    rlp.width = ViewGroup.LayoutParams.MATCH_PARENT;
                    rlp.removeRule(RelativeLayout.ALIGN_PARENT_END);
                    rlp.addRule(RelativeLayout.ALIGN_PARENT_START);
                    actions.setLayoutParams(rlp);
                }
            } else if (lp instanceof LinearLayout.LayoutParams) {
                LinearLayout.LayoutParams llp = (LinearLayout.LayoutParams) lp;
                if (llp.width != ViewGroup.LayoutParams.MATCH_PARENT) {
                    llp.width = ViewGroup.LayoutParams.MATCH_PARENT;
                    actions.setLayoutParams(llp);
                }
            }

            // ── 2) 整行移到 header 顶部附近（留出顶部边距）
            //       qs_header_inner 原规则 rules=12 (ALIGN_PARENT_BOTTOM)，
            //       贴在 header 底部（y=340）。改成 ALIGN_PARENT_TOP 后直接
            //       贴到 header 最顶（y=0），用户反馈「太靠上」，
            //       所以再给它一个 topMargin 往下让出安全区。
            View inner = (actions.getParent() instanceof View)
                    ? (View) actions.getParent() : null;
            if (inner != null) {
                int topMarginPx = Math.round(BUTTON_TOP_DP
                        * inner.getResources().getDisplayMetrics().density);
                ViewGroup.LayoutParams ilp = inner.getLayoutParams();
                if (ilp instanceof RelativeLayout.LayoutParams) {
                    RelativeLayout.LayoutParams irlp = (RelativeLayout.LayoutParams) ilp;
                    boolean atBottom = irlp.getRules()[RelativeLayout.ALIGN_PARENT_BOTTOM] != 0;
                    boolean atTop = irlp.getRules()[RelativeLayout.ALIGN_PARENT_TOP] != 0;
                    if (atBottom || !atTop || irlp.topMargin != topMarginPx) {
                        irlp.removeRule(RelativeLayout.ALIGN_PARENT_BOTTOM);
                        irlp.removeRule(RelativeLayout.CENTER_VERTICAL);
                        irlp.addRule(RelativeLayout.ALIGN_PARENT_TOP);
                        irlp.topMargin = topMarginPx;
                        inner.setLayoutParams(irlp);
                        CcGroupExpand.debugMarkStatic("topbar-moved-top");
                    }
                } else if (ilp instanceof android.widget.FrameLayout.LayoutParams) {
                    android.widget.FrameLayout.LayoutParams flp =
                            (android.widget.FrameLayout.LayoutParams) ilp;
                    if (flp.gravity != (Gravity.TOP | Gravity.START)
                            || flp.topMargin != topMarginPx) {
                        flp.gravity = Gravity.TOP | Gravity.START;
                        flp.topMargin = topMarginPx;
                        inner.setLayoutParams(flp);
                        CcGroupExpand.debugMarkStatic("topbar-moved-top-fl");
                    }
                } else {
                    // 其它容器类型：退化为 translationY（不动布局，只挪绘制）
                    if (Math.abs(inner.getTranslationY() - topMarginPx) > 0.5f) {
                        inner.setTranslationY(topMarginPx);
                        CcGroupExpand.debugMarkStatic("topbar-moved-top-ty");
                    }
                }

                // ── 2.1) 给 topMargin 加低频率兜底
                //
                // ⚠ 用户反馈（2026-12-07）：「有时候顶部按钮会顶到最上面」。
                //   实测 uiautomator dump：两个按钮 bounds 顶部都是 y=0，
                //   说明 BUTTON_TOP_DP(22dp=88px) 的 topMargin 被 vivo 的
                //   onLayout 改回去了，而 tryApply 只在面板打开时跑一次，
                //   之后没人再纠正。
                //
                //   ⚠ 不能用 OnPreDraw 逐帧纠正 —— 那正是抽搐的来源。
                //   改用 OnLayoutChangeListener：只有**布局真的变了**才回调，
                //   开销极低，且不会在动画期间每帧推一次。
                ensureTopMarginGuard(inner, topMarginPx);
            }

            // ── 3) 按钮保持方形，不被撑变形
            normalizeButton(setting);
            normalizeButton(edit);

            // ── 3.1) 两个按钮分列容器两端
            // ⚠ 容器现在是 MATCH_PARENT（152..1288 宽 1136），
            //   但两个按钮会挤在左边（实测设置 [152..176] w=24、
            //   编辑 [192..304]），因为 normalizeButton 把 weight 置 0 后
            //   它们退化成 wrap_content 紧挨着排。
            //   这里改成固定 112 宽 + 在两个按钮之间插入权重 1 的弹性间隔，
            //   让它们自然分列左右两端。
            setting.setLayoutParams(fixedSize(setting));
            edit.setLayoutParams(fixedSize(edit));
            if (actions instanceof ViewGroup) {
                ensureSpacer((ViewGroup) actions, setting, edit);
            }

            // ── 3.2) 强制恢复按钮不透明度/可见性
            //   ⚠ 实测（/sdcard/btn_state.txt）：vivo 会把 setting 的 alpha 设成 0，
            //     导致「设置图标不见了」。这不是位移问题，是透明度问题。
            // ⚠ 补充（2026-12-07 用户反馈「编辑直接不见了」）：
            //     vivo 在部分布局下还会把 edit 置 GONE 或 alpha=0。
            //     我们不碰它的业务逻辑，只保证这两个按钮在 QS 展开时可见。
            //     注意 GONE 的 View 不参与布局，getWidth()==0，
            //     后续 fixedSize() 会取不到正确宽度 —— 必须先恢复 VISIBLE。
            if (setting.getVisibility() != View.VISIBLE) setting.setVisibility(View.VISIBLE);
            if (edit.getVisibility() != View.VISIBLE) edit.setVisibility(View.VISIBLE);
            // ⚠ 不再无条件 alpha=1（那会让按钮一上来就全亮，很突兀）。
            //   改为跟随面板展开进度渐显，见 guardButtons 里的 applyButtonReveal。
            applyButtonReveal(setting, edit, root);
            ensureButtonGuard(root, setting, edit);

            // ── 3.3) 左右分列（用布局参数，不用 translation）
            //
            // ⚠⚠ 2026-12-07 用户反馈：「隐私和顶部的设置和编辑键，这两个是你手动
            //   固定的，不是跟随控制中心布局，会出现这种问题，我从通知中心左滑
            //   切换过去时，能看到他们抽搐」。
            //
            //   根因：之前用 setTranslationX/Y 每帧硬摆。translation 是**绘制期**
            //   的额外偏移，不参与布局，所以：
            //     · 它在通知中心/控制中心切换时不会自动归位
            //     · 而我们的 OnPreDraw 每帧都要重算一次，两边算法还不同
            //     · 于是切换过程中每帧被推来推去 → 抽搐
            //
            //   现在：只用 LayoutParams（容器 MATCH_PARENT + spacer 撑开），
            //   位置完全由 vivo 的布局系统决定。布局怎么变，按钮就怎么跟着变，
            //   不存在「跟不上」的问题。
            //
            //   代价：不再做「精确对齐到磁贴边缘 139/1300」那 13px 的微调。
            //   用户已确认接受这个折扣（宁可少 13px 对齐，也不要抽搐）。
            //
            //   ⚠ 分列本身靠第 3.1 步的 spacer + MATCH_PARENT 容器实现，
            //     这里不需要额外做什么。原 alignButtonsToCards 已停用。
            //
            //   如需恢复精确对齐，把下面这行改成 true 即可（但不建议，
            //   那会重新引入每帧翻译的抖动问题）。
            if (ALIGN_BUTTONS_BY_TRANSLATION) {
                alignButtonsToCards(setting, edit, root);
                hookAlignPredraw(root, setting, edit);
            }

            // 实时落盘两个按钮的 translation，确认没有被叠加成越界值
            CcGroupExpand.writeFileStatic("/sdcard/btn_state.txt",
                    "setting tx=" + setting.getTranslationX()
                    + " ty=" + setting.getTranslationY()
                    + " alpha=" + setting.getAlpha()
                    + " vis=" + setting.getVisibility()
                    + "\nedit tx=" + edit.getTranslationX()
                    + " ty=" + edit.getTranslationY()
                    + "\nsetting wh=" + setting.getWidth() + "x" + setting.getHeight()
                    + "\ncontainer wh=" + actions.getWidth() + "x" + actions.getHeight());

            // ── 3.5) 对齐量与卡片边界落盘（一次性，用于核对是否与下方组件左右对齐）
            if (ENABLE_ALIGN_PROBE) {
                reportAlign(root, setting, edit, actions);
            }

            // ⚠ 这里原本还有第 4 步「再插一个 spacer」，是历史残留：
            //   3.1 步的 ensureSpacer() 已经把 spacer 插好了。
            //   两处都插 → 容器里出现**两个 weight=1 的 width=0 间隔**，
            //   剩余空间被劈成两半，setting 被推离左端（跑到中间），
            //   edit 被挤出可视区（用户反馈：设置跑到摄像头右边、编辑不见）。
            //   现在 spacer 只由 ensureSpacer() 统一管理，这里不再插。

            CcGroupExpand.debugMarkStatic("topbar-applied");

            // ── 5) 顶部状态栏图标组下移，给按钮腾位置
            shiftStatusIcons(root);

            // ── 6) 隐私/前台服务提示：移到状态栏上方并水平居中
            centerPrivacyNotice(root);

            // ── 6.5) 上半部分「左不动右扩」造成的 25px 溢出，均分到左右
            if (ENABLE_OVERFLOW_FIX) {
                centerOverflow(root);
            }

            // ══════════════════════════════════════════════════════════
            // ⚠⚠ 布局改完后，压制 vivo 的 alpha 重播（2026-12-07 实证）
            // ══════════════════════════════════════════════════════════
            //  实测：只要改了 header/actions/inner 的 LayoutParams，
            //  vivo 的 AnimatableProperty 就会重算 header alpha，
            //  产生「1.0000 / 0.72 / 1.0000 / 0.65 …」的成对冲突，
            //  视觉上就是按钮闪烁 / 再次出现。
            //
            //  把延迟从 400ms 改到 3000ms，冲突起点同步后移 → 确认是我们造成的。
            //
            //  对策：改完布局后，持续 500ms 把按钮 alpha 钉在 1
            //  （此时面板已完全展开，按钮本就该是 1），冲突过去后自动停止。
            // ══════════════════════════════════════════════════════════
            // ⚠ 2026-12-07：pinButtonAlpha 实测压不住 vivo 的 AnimatableProperty，
            //   反而让冲突更明显（46 条中间态）。已停用，接受 vivo 的原生重播。

            // ── 7) 亮度/音量滑条：底边对齐「睡眠」2x1 组件的底边
            // ══════════════════════════════════════════════════════════
            // ⚠⚠ 布局改完后，压制 vivo 的 alpha 重播（2026-12-07 实证）
            // ══════════════════════════════════════════════════════════
            //  实测：只要改了 header/actions/inner 的 LayoutParams，
            //  vivo 的 AnimatableProperty 就会重算 header alpha，
            //  产生「1.0000 / 0.72 / 1.0000 / 0.65 …」的成对冲突，
            //  视觉上就是按钮闪烁 / 再次出现。
            //
            //  把延迟从 400ms 改到 3000ms，冲突起点同步后移 → 确认是我们造成的。
            //
            //  对策：改完布局后，持续 500ms 把按钮 alpha 钉在 1
            //  （此时面板已完全展开，按钮本就该是 1），冲突过去后自动停止。
            // ══════════════════════════════════════════════════════════

            // ── 7) 亮度/音量滑条：底边对齐「睡眠」2x1 组件的底边
            //   ⚠ 必须持续校正：vivo 在 onLayout 里会把高度改回去
            //     （实测标记 slider-grow-576 已写入，但界面仍 560），
            //     只做一次等于白做。挂 PreDraw 逐帧幂等修正。
            // ⚠ 无论 ENABLE_SLIDER_ALIGN 与否，都要挂 preDraw（亮度条居中需要有)
            if (true) {
                if (ENABLE_SLIDER_ALIGN) alignSliderBottom(root);
                if (sSliderPredrawRoot != root) {
                    sSliderPredrawRoot = root;
                    final java.lang.ref.WeakReference<View> wr =
                            new java.lang.ref.WeakReference<>(root);
                    root.getViewTreeObserver().addOnPreDrawListener(
                            new android.view.ViewTreeObserver.OnPreDrawListener() {
                                public boolean onPreDraw() {
                                    View r = wr.get();
                                    if (r != null) {
                                        if (ENABLE_SLIDER_ALIGN) alignSliderBottom(r);
                                        shiftBrightnessMirror(r);
                                        dumpSliderGeom(r);
                                    }
                                    return true;
                                }
                            });
                    CcGroupExpand.debugMarkStatic("slider-predraw");
                }
            }

            return true;
        } catch (Throwable t) {
            CcGroupExpand.debugMarkStatic("topbar-try-fail" + attempt);
            return false;
        }
    }

    /**
     * 把 QS 顶部那两条状态栏（信号/运营商/网速/电池）整体下移。
     *
     * ══════════════════════════════════════════════════════════════
     * 目标 View（2026-12-06 实测，见 /sdcard/qs_topbar_geom.txt）
     * ══════════════════════════════════════════════════════════════
     *   ConstraintLayout (vivo_split_qs_status_icons_container)  screen=152,0  1136x3168
     *     ├─ LinearLayout (first_line_qs_status_icon)   screen=152,0  1136x80
     *     ├─ LinearLayout (second_line_qs_status_icon)  screen=152,80 1136x80
     *     ├─ StatusIconContainer (vivo_split_qs_status_icons_left)   screen=467,0
     *     └─ StatusIconContainer (vivo_split_qs_status_icons_right)  screen=720,0
     *
     * ══════════════════════════════════════════════════════════════
     * 进度信号：用**状态栏那一行的 alpha**，不是 translationY
     * ══════════════════════════════════════════════════════════════
     *   前两版都错了，用户两次反馈「一拉就跳变」：
     *     1) 无条件 setTranslationY(常量) —— 和 vivo 动画抢属性，出现断层
     *     2) 用 super_qs_container.getTranslationY() 反推进度 —— 这个值在
     *        刚下拉时就已经是终值(-120)，不代表真实展开程度 → 一跳到底
     *
     *   参考 LiquidOS-v3.6（D:\Downloads，反编译见 D:\rom\_liq\src）的
     *   FreestyleIosHeader.enforce()：
     *       alpha = statusRow.isShown() ? statusRow.getAlpha()
     *                                    : vivoHeader.getAlpha();
     *       statusContainer.setTranslationY(remap(alpha,0,1) * 55dp);
     *   它用的是 `first_line_qs_status_icon` 的 **getAlpha()** 作为展开进度，
     *   并用 OnPreDrawListener 逐帧驱动。
     *
     *   道理上讲得通：面板下拉时 vivo 是让状态栏**渐显**（alpha 0→1），
     *   所以 alpha 才是与展开程度严格同步的量。
     *
     * 用 translationY 而不是 padding：这两行是 ConstraintLayout 按约束定位，
     * 改 padding 不会移动已约束好的子 View（StatusBarInsets 里有同样结论）。
     */
    /**
     * 当前是否是竖屏。
     *
     * ⚠ 用户反馈（2026-12-07）：横屏状态下状态栏也被下移了 42dp，位置偏下。
     *   STATUS_SHIFT_DP 这个偏移是为竖屏布局（给顶部设置/编辑按钮腾位置）
     *   设计的，横屏时 QS 布局完全不同，不该套用同一套偏移。
     */
    private static boolean isPortrait(View v) {
        try {
            if (v == null) return true;
            return v.getResources().getConfiguration().orientation
                    == android.content.res.Configuration.ORIENTATION_PORTRAIT;
        } catch (Throwable ignored) {
            return true;
        }
    }

    private static void shiftStatusIcons(final View root) {
        try {
            final View group = findByIdName(root, "vivo_split_qs_status_icons_container", 0);
            if (group == null) {
                CcGroupExpand.debugMarkStatic("shift-no-group");
                return;
            }
            final float wantPx = STATUS_SHIFT_DP * group.getResources()
                    .getDisplayMetrics().density;
            applyShift(group, root, wantPx);

            // 布局变化时重算（旋转屏幕会触发，applyShift 内部会按方向决定偏移）
            group.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
                public void onLayoutChange(View v, int l, int t, int r, int b,
                                           int ol, int ot, int or, int ob) {
                    applyShift(group, root, wantPx);
                }
            });

            // ⚠ 挂 onPreDraw 而不是 Choreographer 永久逐帧循环：
            //   · Choreographer.postFrameCallback 只回调一次就要重新注册，
            //     等于**永久运行**，锁屏、收面板时都在空转耗电。
            //   · onPreDraw 本来每帧就有，我们只是搭车，且**只在面板可见时
            //     才会跑**（不可见时 view 不参与绘制，不会有 preDraw）。
            if (sFrameLoopRoot != root) {
                sFrameLoopRoot = root;
                final java.lang.ref.WeakReference<View> grp = new java.lang.ref.WeakReference<>(group);
                final java.lang.ref.WeakReference<View> rt = new java.lang.ref.WeakReference<>(root);
                root.getViewTreeObserver().addOnPreDrawListener(
                        new android.view.ViewTreeObserver.OnPreDrawListener() {
                            public boolean onPreDraw() {
                                View g = grp.get();
                                View r = rt.get();
                                if (g != null && r != null) {
                                    applyShift(g, r, wantPx);
                                }
                                return true;
                            }
                        });
                CcGroupExpand.debugMarkStatic("shift-predraw");
            }
        } catch (Throwable t) {
            CcGroupExpand.debugMarkStatic("shift-fail");
        }
    }

    /** 已注册 preDraw 的 root（按实例去重，root 重建时自动重挂）。 */
    private static View sFrameLoopRoot;

    /** 按面板当前展开进度，决定偏移量（进度 0→1 对应 0→目标值）。 */
    private static void applyShift(View group, View root, float wantPx) {
        try {
            // ⚠ 这里是**每帧**执行的（Choreographer 逐帧 + onPreDraw），
            //   绝对不能做全树搜索、更不能写文件。
            //   2026-12-06 教训：原先每帧调 2 次 findByIdName 全树深搜
            //   （几千节点 × 2）再 debugMarkStatic + writeFileStatic 写盘，
            //   导致快速下拉时状态栏「跟到一半停一下」——卡在 IO 上。
            //
            //   现在：引用全部缓存，每帧只做读取 + 一次乘法 + 一次比较。
            if (sShiftRow == null || !sShiftRow.isAttachedToWindow()) {
                sShiftRow = findByIdName(root, "first_line_qs_status_icon", 0);
            }
            float alpha = 1f;
            if (sShiftRow != null) {
                alpha = sShiftRow.isShown() ? sShiftRow.getAlpha() : 0f;
            }
            if (alpha < 0f) alpha = 0f;
            if (alpha > 1f) alpha = 1f;

            // ⚠ 横屏不做偏移（42dp 是给竖屏布局设计的）
            //
            // ⚠⚠ 2026-12-07 用户「你怎么把状态栏上移了」—— 撤回上次的错误改动。
            //   上版我在这里加了 isTilesVisible 守卫，结果在桌面等非控制中心
            //   状态下把 translation 清零，状态栏位置随之突变，反而更糟。
            //
            //   状态栏这一项**不是**用户反映跳变的对象（跳变的是设置、编辑、隐私），
            //   不该被波及。恢复为只按 alpha 驱动的原逻辑。
            float want = isPortrait(root) ? wantPx * alpha : 0f;
            // 差值小于半像素就不动（绝大多数帧走这条，零副作用）
            if (Math.abs(group.getTranslationY() - want) <= 0.5f) return;

            group.setTranslationY(want);
        } catch (Throwable t) {
            // 每帧路径：不写文件（会拖慢下拉），只计数。
            // 真要排查时看 sShiftErrCount 是否为非 0。
            sShiftErrCount++;
        }
    }

    /** 磁贴可见性的每帧缓存（避免在帧内做全树搜索）。 */
    private static View sTilesVisibleRoot;
    private static boolean sTilesVisibleCached;

    /** 状态栏校正的异常计数（每帧路径不落盘，只在内存累加）。 */
    private static int sShiftErrCount;

    /** 状态栏那一行的引用缓存（每帧要用，不能在帧内查找）。 */
    private static View sShiftRow;

    /**
     * 仿 iOS（参考 LiquidOS-v3.6 的 FreestyleIosHeader）：
     * 把隐私/前台服务提示（「相机 正在使用」那一行）移到状态栏上方并水平居中。
     *
     * ══════════════════════════════════════════════════════════════
     * 实测几何（uiautomator dump，2026-12-06）
     * ══════════════════════════════════════════════════════════════
     *   split_front_service (VivoFrontServiceView)   bounds=[152,536][657,616]
     *     └─ front_service_content
     *          └─ front_service_text  "相机 正在使用"
     *   first_line_qs_status_icon                    bounds=[152,168][1288,...]
     *
     *   原状态：贴在**左下**（x=152 起，只占左半边），y=536 在状态栏下方。
     *   目标：状态栏**上方**、**水平居中**（iOS / LiquidOS 的样子）。
     *
     * ══════════════════════════════════════════════════════════════
     * 为什么用 translation 而不是改 LayoutParams
     * ══════════════════════════════════════════════════════════════
     *   VivoFrontServiceView 是 vivo 自定义 View，内部有自己的一套动画
     *   （显示/隐藏时改 alpha + translation，LiquidOS 也是靠读它的
     *   front_service_text 来做自己的胶囊）。直接改 LayoutParams 会破坏
     *   vivo 的布局假设；用 translation 只影响绘制位置，动画照常跑。
     *
     *   偏移量按「每次布局后重新算」：
     *     tx = (屏幕宽 - 自身宽)/2 - 当前左边缘
     *     ty = 状态栏顶部 - 自身底部 - 间距
     *   这样不依赖固定像素，换分辨率也不会错。
     */
    private static void centerPrivacyNotice(final View root) {
        try {
            // 横屏不做隐私提示居中（居中位置是竖屏量出来的）
            if (!isPortrait(root)) return;
            // ⚠ 加固：不靠「全局只装一次」的布尔短路。
            //   vivo 可能重建整棵 QS 树（主题切换 / 面板重建 / 配置变更），
            //   旧的 host / chip 都成了游离对象。所以这里比对 **root 实例**：
            //   root 变了就整体重绑，否则才跳过。
            if (sPrivacyHooked && sPrivacyRoot == root && sPrivacyHost != null
                    && sPrivacyHost.isAttachedToWindow()) {
                // 已经绑在同一个 root 上，只需要确认 chip 还在且引用有效
                if (sChip == null || !sChip.isAttachedToWindow()) {
                    sChip = null;
                    onPrivacyHostChanged(sPrivacyHost, root);
                }
                return;
            }

            // root 变了（或首次）→ 清掉旧绑定，重新来
            unbindPrivacy();

            final View statusRow = findByIdName(root, "first_line_qs_status_icon", 0);
            if (statusRow == null || !(statusRow.getParent() instanceof ViewGroup)) {
                CcGroupExpand.debugMarkStatic("privacy-no-host");
                return;
            }
            final ViewGroup host = (ViewGroup) statusRow.getParent();
            sPrivacyRoot = root;
            sPrivacyHost = host;
            sPrivacyHooked = true;

            // 零轮询设计：只监听宿主的子 View 增删。隐私提示就是它的子 View，
            // 没有提示时完全不耗 CPU。
            host.setOnHierarchyChangeListener(new ViewGroup.OnHierarchyChangeListener() {
                public void onChildViewAdded(View parent, View child) {
                    onPrivacyHostChanged(host, root);
                    // ⚠ 隐私条刚被 add 进来的这一刻就摆好，
                    //   不要等 onLayoutChange（那时已经画完一帧了）。
                    try {
                        if (child != null && "privacy_chip".equals(idShort(child))) {
                            final View c = child;
                            // ① add 的当下先摆一次（用预测位置）
                            applyPrivacyShift(c, root);
                            // ② 布局完成后立刻再摆一次（这时 getTop() 是对的）
                            //    post 在本帧消息末尾，但早于下一帧绘制
                            c.post(new Runnable() {
                                public void run() {
                                    applyPrivacyShift(c, root);
                                    CcGroupExpand.debugMarkStatic("privacy-post-layout");
                                }
                            });
                            CcGroupExpand.debugMarkStatic("privacy-on-added");
                        }
                    } catch (Throwable ignored) {
                    }
                }

                public void onChildViewRemoved(View parent, View child) {
                    // 移除时清缓存，下次进来重新绑定
                    sChip = null;
                    sPrivacyMeasured = false;   // 下次显示重新量测
                }
            });
            // 也许此刻已经在显示，立即试一次
            onPrivacyHostChanged(host, root);
            CcGroupExpand.debugMarkStatic("privacy-watching");
        } catch (Throwable t) {
            notePrivacyError("bind", t);
        }
    }

    private static boolean sPrivacyHooked;
    private static View sChip;
    private static View sPrivacyRoot;
    private static ViewGroup sPrivacyHost;
    private static android.view.ViewTreeObserver.OnPreDrawListener sPredraw;

    /** 解绑（root 重建时调用）。 */
    private static void unbindPrivacy() {
        sPrivacyHooked = false;
        if (sPredraw != null && sPrivacyRoot != null) {
            try {
                sPrivacyRoot.getViewTreeObserver().removeOnPreDrawListener(sPredraw);
            } catch (Throwable ignored) {
            }
        }
        sPredraw = null;
        if (sPrivacyHost != null) {
            try {
                sPrivacyHost.setOnHierarchyChangeListener(null);
            } catch (Throwable ignored) {
            }
        }
        sPrivacyHost = null;
        sPrivacyRoot = null;
        sChip = null;
        sContent = null;
        sRow = null;
        sScreenRoot = null;
        sImg = null;
        sText = null;
        sArrow = null;
        sPrivacyMeasured = false;
    }

    /**
     * 异常兜底：只记一次失败原因，不静默吞掉。
     *
     * 之前所有异常都被 catch(Throwable ignored) 吃掉，功能消失时毫无线索。
     * 现在写一个标记文件（每次进程生命周期最多一次），便于排查。
     */
    private static boolean sPrivacyErrored;

    private static void notePrivacyError(String stage, Throwable t) {
        if (sPrivacyErrored) return;
        sPrivacyErrored = true;
        try {
            CcGroupExpand.writeFileStatic("/sdcard/privacy_error.txt",
                    "stage=" + stage
                    + "\nerr=" + t.getClass().getName() + ": " + t.getMessage());
        } catch (Throwable ignored) {
        }
        CcGroupExpand.debugMarkStatic("privacy-error-" + stage);
    }

    /**
     * 宿主里有新子 View 进来 —— 判断是不是隐私提示，是就绑定校正。
     *
     * 这里做的是**缓存**：把 privacy_chip 容器和参考系（状态栏、屏幕宽）
     * 一次算好存起来，之后每帧只做纯数值比较，不再遍历 View 树。
     */
    /**
     * 重新挂一次性 OnPreDraw（每次隐私条重新出现时调用）。
     *
     * 用静态字段保存 listener，确保同一时刻只有一个，
     * 避免重复添加导致多次执行。
     */
    private static android.view.ViewTreeObserver.OnPreDrawListener sPrivacyOnce;
    /** alpha 监听：隐私条出现的瞬间摆位（不是永久逐帧，armed 标志控制）。 */
    /** 常驻预置：维持 translationY = 目标 - 布局位置（固定值，不抽搐）。 */
    private static android.view.ViewTreeObserver.OnPreDrawListener sPrivacyPreset;
    private static boolean sPrivacySettled;
    private static int sPrivacyLastTop = -1;
    private static android.view.ViewTreeObserver.OnPreDrawListener sPrivacyAlphaWatch;

    private static void rearmPrivacyPreDraw(final View chip, final View root) {
        try {
            if (sPrivacyOnce != null) {
                root.getViewTreeObserver().removeOnPreDrawListener(sPrivacyOnce);
                sPrivacyOnce = null;
            }
            sPrivacyOnce = new android.view.ViewTreeObserver.OnPreDrawListener() {
                public boolean onPreDraw() {
                    try {
                        applyPrivacyShift(chip, root);
                    } catch (Throwable ignored) {
                    }
                    // 只跑一次
                    try {
                        root.getViewTreeObserver().removeOnPreDrawListener(this);
                    } catch (Throwable ignored) {
                    }
                    if (sPrivacyOnce == this) sPrivacyOnce = null;
                    return true;
                }
            };
            root.getViewTreeObserver().addOnPreDrawListener(sPrivacyOnce);
            CcGroupExpand.debugMarkStatic("privacy-predraw-rearm");
        } catch (Throwable ignored) {
        }
    }

    private static void onPrivacyHostChanged(ViewGroup host, View root) {
        try {
            View chip = findByIdName(host, "privacy_chip", 0);
            if (chip == null || chip == sChip) return;
            sChip = chip;

            final View chipRef = chip;
            final View rootRef = root;

            // 绑定布局变化（尺寸/位置变了才重算，不是每帧）
            chip.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
                public void onLayoutChange(View v, int l, int t, int r, int b,
                                           int ol, int ot, int or, int ob) {
                    applyPrivacyShift(chipRef, rootRef);
                }
            });

            // ══════════════════════════════════════════════════════════
            // ⚠⚠ 关键：首次绘制前就要摆好，否则会看到「先在下、后跳到上」
            // ══════════════════════════════════════════════════════════
            //  用户反馈（2026-12-07）：「刚下拉时，隐私条还是在下面，
            //  过一会才到上面」。
            //
            //  原因：onLayoutChange 在 vivo 完成布局之后才触发，
            //        而那时这一帧已经画完了 —— 视觉上就是「先原位、后跳」。
            //
            //  解法：挂一个**一次性**的 OnPreDraw，在首帧绘制前摆好。
            //  ⚠ 必须只跑一次：常驻 OnPreDraw 会在展开动画期间逐帧重算
            //    → 抽搐（这是之前踩过的坑）。
            //   一次性 + 之后靠 onLayoutChange 复核，两者兼顾。
            // ══════════════════════════════════════════════════════════
            final boolean[] once = new boolean[]{false};
            final android.view.ViewTreeObserver.OnPreDrawListener[] holder =
                    new android.view.ViewTreeObserver.OnPreDrawListener[1];
            holder[0] = new android.view.ViewTreeObserver.OnPreDrawListener() {
                public boolean onPreDraw() {
                    if (once[0]) return true;
                    once[0] = true;
                    try {
                        applyPrivacyShift(chipRef, rootRef);
                        CcGroupExpand.debugMarkStatic("privacy-predraw-once");
                    } catch (Throwable ignored) {
                    }
                    // 移除自己，绝不留常驻监听
                    try {
                        rootRef.getViewTreeObserver().removeOnPreDrawListener(holder[0]);
                    } catch (Throwable ignored) {
                    }
                    return true;
                }
            };
            root.getViewTreeObserver().addOnPreDrawListener(holder[0]);

            // ══════════════════════════════════════════════════════════
            // ⚠⚠ 核心方案：**常驻预置 translationY**
            // ══════════════════════════════════════════════════════════
            //  用户反馈（2026-12-07）：「默认还是在下面，过渡时间才会矫正」
            //  → 任何「等它出现再改」的方案都晚了，因为 vivo 先按原位置
            //    画了一帧，之后改才有过渡动画。
            //
            //  正确做法：chip 一直在树里，那就**提前把它的 translationY
            //  设成目标值**。这样它 alpha 从 0 渐显时，位置就已经在上方，
            //  不存在「先下后上」。
            //
            //  目标 translationY = 目标屏幕y - 布局位置y
            //  目标屏幕y = 父容器屏幕y + PRIVACY_TOP_DP
            //  布局位置y = chip.getTop()（vivo 排的原始位置）
            //
            //  用一个常驻 preDraw 持续维护这个不变量（只在偏差>1px 时写），
            //  但因为它算的是**固定值**（不随动画变），所以不会抽搐。
            // ══════════════════════════════════════════════════════════
            if (sPrivacyPreset == null) {
                sPrivacyPreset = new android.view.ViewTreeObserver.OnPreDrawListener() {
                    public boolean onPreDraw() {
                        try {
                            View c = sChip;
                            View r = sPrivacyRoot;
                            if (c == null || r == null) return true;
                            if (!c.isAttachedToWindow()) return true;
                            if (!isPortrait(c)) return true; // 横屏由 ensureLandscapePrivacy 负责，避免互抢
                            int top = c.getTop();
                            if (top <= 0) {
                                // ⚠ 布局未完成时 getTop()=0，不能直接 return，
                                //   否则第一帧漏掉。用固定预测值兜底：
                                //   实测 first_line=80 + second_line=80 = 160
                                top = 160;
                                // 没布局完，本帧结束后一定还要再审一次
                                sPrivacySettled = false;
                            } else {
                                sPrivacySettled = true;
                                sPrivacyLastTop = top;
                            }
                            float density = c.getResources().getDisplayMetrics().density;
                            float target = Math.round(PRIVACY_TOP_DP * density);
                            float want = target - top;
                            if (Math.abs(c.getTranslationY() - want) > 1f) {
                                c.setTranslationY(want);
                            }
                            // 水平也要守住（vivo 可能重置 leftMargin）
                            try {
                                ViewGroup.LayoutParams lp = c.getLayoutParams();
                                if (lp instanceof ViewGroup.MarginLayoutParams) {
                                    ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) lp;
                                    View pv2 = (View) c.getParent();
                                    int pw = pv2 != null ? pv2.getWidth() : 0;
                                    int cw = c.getWidth();
                                    if (pw > 0 && cw > 0) {
                                        int want2 = Math.max(0, (pw - cw) / 2);
                                        if (Math.abs(mlp.leftMargin - want2) > 2) {
                                            mlp.leftMargin = want2;
                                            c.setLayoutParams(mlp);
                                        }
                                    }
                                }
                            } catch (Throwable ignored) {
                            }
                        } catch (Throwable ignored) {
                        }
                        return true;
                    }
                };
            }
            root.getViewTreeObserver().addOnPreDrawListener(sPrivacyPreset);
            CcGroupExpand.debugMarkStatic("privacy-preset-hooked");

            applyPrivacyShift(chip, root);
            CcGroupExpand.debugMarkStatic("privacy-bound");
        } catch (Throwable t) {
            // 不静默吞：记录一次原因，同时清掉 sChip 让下次重新尝试绑定
            sChip = null;
            notePrivacyError("bind-chip", t);
        }
    }


    static String idNameOf(View v) {
        int id = v.getId();
        if (id == View.NO_ID) return "NO_ID";
        try {
            String n = v.getResources().getResourceName(id);
            if (n == null) return "0x" + Integer.toHexString(id);
            int s = n.indexOf('/');
            return "0x" + Integer.toHexString(id) + ":" + (s >= 0 ? n.substring(s + 1) : n);
        } catch (Throwable t) {
            return "0x" + Integer.toHexString(id);
        }
    }

    static String lpDescOf(ViewGroup.LayoutParams lp) {
        if (lp == null) return "null";
        StringBuilder sb = new StringBuilder(lp.getClass().getSimpleName())
                .append('(').append(lp.width).append('x').append(lp.height).append(')');
        if (lp instanceof android.view.ViewGroup.MarginLayoutParams) {
            android.view.ViewGroup.MarginLayoutParams m =
                    (android.view.ViewGroup.MarginLayoutParams) lp;
            sb.append(" ml=").append(m.leftMargin).append(" mt=").append(m.topMargin)
              .append(" mr=").append(m.rightMargin).append(" mb=").append(m.bottomMargin);
        }
        if (lp instanceof android.widget.LinearLayout.LayoutParams) {
            android.widget.LinearLayout.LayoutParams l =
                    (android.widget.LinearLayout.LayoutParams) lp;
            sb.append(" weight=").append(l.weight).append(" gravity=").append(l.gravity);
        } else if (lp instanceof android.widget.RelativeLayout.LayoutParams) {
            android.widget.RelativeLayout.LayoutParams r =
                    (android.widget.RelativeLayout.LayoutParams) lp;
            sb.append(" rules=");
            for (int i = 0; i < r.getRules().length; i++) {
                if (r.getRules()[i] != 0) sb.append(i).append(',').append(r.getRules()[i]).append(' ');
            }
        }
        return sb.toString();
    }

    /**
     * 把 privacy_chip 容器挪到状态栏上方并水平居中（逐帧版）。
     *
     * ══════════════════════════════════════════════════════════════
     * 实测数据（/sdcard/privacy_live.txt，2026-12-06）
     * ══════════════════════════════════════════════════════════════
     *   privacy_chip (VivoAnimationLinearLayout) 584x80  screen=152,536
     *        trans=0.0,160.0     ← **vivo 自己用 translationY，说明设它有效**
     *     └─ split_front_service 479x80 alpha=0.13
     *          └─ front_service_content 479x112 alpha=1.0
     *               ├─ front_service_text "1 项服务正在运行"
     *               └─ front_service_arrow
     *   first_line_qs_status_icon  1136x80  screen=152,306  trans=0.0,138.0
     *
     * ══════════════════════════════════════════════════════════════
     * 为什么这次能成（前面几轮为什么不行）
     * ══════════════════════════════════════════════════════════════
     *   之前失败有两个硬伤：
     *     ① 改错对象：推的是 split_front_service 子 View，而它父容器
     *        VivoAnimationLinearLayout.onLayout 把子 View 硬编码在 x=0，
     *        推子 View 只会把它自己压变形（实测 505x80 → 137x368）。
     *     ② 宽度算错：容器宽 584，但真正可见的内容只有 479，
     *        用 584 居中会让文字整体偏左。
     *
     *   现在：对**容器**设 translation，用**可见子 View**的宽度算居中。
     *   容器 translation 是 vivo 自己在用的属性，设它不会被 onLayout 重置。
     *
     * ══════════════════════════════════════════════════════════════
     * 性能（OnPreDraw 每帧都会调，必须零树遍历）
     * ══════════════════════════════════════════════════════════════
     *   参考系（可见内容 / 状态栏 / 屏幕宽）全部缓存，只在
     *   resolveRefs() 里刷新一次。每帧只做：
     *     · 2 次 getLocationOnScreen
     *     · 4 次浮点比较
     *     · 必要时 2 次 setTranslation
     *   到位后 dx/dy 都 < 1px，直接 return，等于空转。
     */
    private static View sContent;
    private static View sRow;
    private static View sScreenRoot;

    /** 缓存参考系（每次重新绑定时调一次，不是每帧）。 */
    private static void resolveRefs(View chip, View root) {
        sContent = findByIdName(chip, "front_service_content", 0);
        sRow = findByIdName(root, "first_line_qs_status_icon", 0);
        sScreenRoot = findByIdName(root, "legacy_window_root", 0);
        // 内容边界的三个锚点也一起缓存（居中要按真实内容宽算）
        sImg = findByIdName(chip, "split_front_service_image", 0);
        sText = findByIdName(chip, "front_service_text", 0);
        sArrow = findByIdName(chip, "front_service_arrow", 0);
    }

    private static View sImg;
    private static View sText;
    private static View sArrow;

    private static void applyPrivacyShift(View svc, View root) {
        try {
            View chip = svc;
            if (chip == null || !"privacy_chip".equals(idShort(chip))) return;
            if (!isPortrait(svc)) return; // 横屏由 ensureLandscapePrivacy 负责

            // ⚠⚠ 2026-12-07 改：用**布局参数**居中，不再用 translation。
            //
            //   用户明确要求：「隐私和顶部的设置和编辑键…你手动固定的，
            //   不是跟随控制中心布局，会出现这种问题，从通知中心左滑切换
            //   过去时能看到他们抽搐」。
            //
            //   translation 是绘制期偏移，不参与布局，切换时不会自动归位；
            //   而 OnPreDraw 每帧重算 → 抽搐。
            //
            //   ══════════════════════════════════════════════════════
            //   为什么最终用 leftMargin（而不是 MATCH_PARENT + gravity）
            //   ══════════════════════════════════════════════════════
            //   实测（2026-12-07）：设 MATCH_PARENT + gravity=CENTER_HORIZONTAL
            //   之后标记 privacy-centered-layout 已写入，但**视觉上没居中**，
            //   chip 仍停在 x=152。原因就是父类 VivoAnimationLinearLayout
            //   的 onLayout 把子 View 硬编码在左边，完全忽略 gravity。
            //
            //   margin 不一样：margin 是父布局测量/布局时**必然读**的量，
            //   onLayout 里算子 View 的 x 时会加上 leftMargin。所以
            //   用 leftMargin 精确推到居中位置是真正生效的。
            //
            //   ⚠ 关键：margin 只在**布局参数变化时**算一次，不参与逐帧绘制，
            //     所以布局切换时它会跟着自己的测量走，不会像 translation
            //     那样每帧被重算 —— 这是「跟随布局」与「手动硬摆」的分界。
            //   ══════════════════════════════════════════════════════
            View parent = (chip.getParent() instanceof View)
                    ? (View) chip.getParent() : null;
            if (parent == null) return;
            int parentW = parent.getWidth();
            int chipW = chip.getWidth();
            int chipH = chip.getHeight();
            if (parentW <= 0 || chipW <= 0 || chipH <= 0) return;   // 还没测量，下一轮再来

            int wantLeft = Math.max(0, (parentW - chipW) / 2);

            // ══════════════════════════════════════════════════════════
            // 竖直方向：移到状态栏**上方**
            // ══════════════════════════════════════════════════════════
            //  用户要求（2026-12-07）：「隐私条还是需要上移，当前在状态栏
            //  下面，理想效果要在上面」。
            //
            //  实测几何（uiautomator dump，2026-12-07）：
            //    vivo_split_qs_status_icons_container  top=168  （父容器顶）
            //    first_line_qs_status_icon             y=306..386
            //    second_line_qs_status_icon            y=386..466
            //    privacy_chip（原生位置）              y=536..616  ← 在状态栏下方
            //
            //  目标：让 privacy_chip 落在父容器顶（168）与状态栏第一行
            //        顶（306）之间那块空白里。空间 138px，chip 高 80px，够放。
            //
            //  用 topMargin，不用 translation —— 理由同 x 方向：
            //  margin 由父布局 onLayout 必然读取，会跟随布局，不会抽搐。
            //  ══════════════════════════════════════════════════════════
            int wantTop = -1;
            try {
                // ══════════════════════════════════════════════════════
                // ⚠⚠ 必须用**固定 dp 偏移**，不能用每帧读到的屏幕坐标之差
                //
                //   2026-12-07 实证：最初写成
                //       wantTop = (状态栏top - 父容器top - chipH) / 2
                //   结果标记出现 privacy-margin-centered-263 / 315 / 368 /
                //   531 / 1032 五个不同值 —— 因为面板展开动画期间这两个
                //   坐标每帧都在变，而本方法挂在 OnPreDraw 上每帧执行，
                //   于是每帧都算出不同的 topMargin 并重设 → 持续抖动。
                //
                //   这正是「手动硬摆会抽搐」的同一个陷阱，只是换成了
                //   margin 而已：**只要输入是每帧变化的，输出就会抖**。
                //
                //   正确做法：把自己的目标位置定义成**与动画无关的常量**。
                //   父容器顶（168px = 42dp）在动画结束后是稳定值，
                //   而 privacy_chip 就该贴着它往下一点点。
                //   → 固定 topMargin = PRIVACY_TOP_DP
                //   ══════════════════════════════════════════════════════
                float density = chip.getResources().getDisplayMetrics().density;
                wantTop = Math.round(PRIVACY_TOP_DP * density);
            } catch (Throwable ignored) {
            }

            ViewGroup.LayoutParams lp = chip.getLayoutParams();
            if (!(lp instanceof ViewGroup.MarginLayoutParams)) return;
            ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) lp;

            // 宽度必须固定成实测内容宽（MATCH_PARENT 会让居中无意义）
            boolean bad = false;
            if (mlp.width == ViewGroup.LayoutParams.MATCH_PARENT) {
                mlp.width = chipW;
                bad = true;
            }
            if (mlp.leftMargin != wantLeft) {
                mlp.leftMargin = wantLeft;
                bad = true;
            }
            if (mlp.rightMargin != 0) {
                mlp.rightMargin = 0;
                bad = true;
            }
            // ══════════════════════════════════════════════════════════
            // ⚠ topMargin 不可靠（2026-12-07 实测）
            //   privacy_chip 是 vivo_split_qs_status_icons_container 的
            //   第三个子 View（垂直 LinearLayout），topMargin 会叠加在
            //   first_line / second_line 之后，实际 y = 496，
            //   而 topMargin 只有 8px → 完全没起作用。
            //
            //   改用 translationY 精确上移：
            //     目标 y = 父容器 top + PRIVACY_TOP_DP
            //     当前 y = chip.getTop()（布局位置）
            //     translationY = 目标 - 当前
            //
            //   只在 chip 布局位置变化时重算一次（onLayoutChange），
            //   不做逐帧校正，避免抽搐。
            // ══════════════════════════════════════════════════════════
            chip.setLayoutParams(mlp);

            // 水平：leftMargin（已验证有效）
            // 垂直：translationY 精确计算
            float targetY = wantTop;                    // 父容器顶 + 2dp
            float currentY = chip.getTop();             // 它在父容器里的布局位置

            // ⚠ 刚被 addView 时还没布局，getTop()=0，
            //   如果这时算 dy 会把 chip 推到错误位置。
            //   用父容器里「前面所有兄弟的高度之和」作为预测的布局位置。
            if (currentY <= 0) {
                int predicted = 0;
                if (parent instanceof ViewGroup) {
                    ViewGroup pv = (ViewGroup) parent;
                    for (int i = 0; i < pv.getChildCount(); i++) {
                        View c = pv.getChildAt(i);
                        if (c == chip) break;
                        if (c.getVisibility() != View.GONE) {
                            predicted += c.getHeight() + c.getTop() * 0;
                        }
                    }
                }
                // 前两个兄弟（first_line / second_line）高度合计 = 386-306 + 466-386
                // 但它们在第一次 add 时可能也没测量 —— 用固定值兜底：
                // 实测 first_line=80, second_line=80 → 160
                if (predicted <= 0) predicted = 160;
                currentY = predicted;
            }
            float dy = targetY - currentY;

            // 垂直位移交给常驻 preDraw（sPrivacyPreset）维护，
            // 这里只做一次初始设置，避免与之冲突。
            if (Math.abs(chip.getTranslationY() - dy) > 1f) {
                chip.setTranslationY(dy);
            }
            if (chip.getTranslationX() != 0f) chip.setTranslationX(0f);

            CcGroupExpand.debugMarkStatic("privacy-centered-" + wantLeft
                    + "-y" + (int) currentY + "->" + (int) targetY);
        } catch (Throwable t) {
            notePrivacyError("layout", t);
        }
    }

    private static void applyPrivacyShiftLegacy(View svc, View root) {
        if (true) return;   // 停用
        try {
            View chip = svc;
            if (chip == null || !"privacy_chip".equals(idShort(chip))) return;
            if (!isPortrait(svc)) return; // 横屏由 ensureLandscapePrivacy 负责

            // ⚠⚠ 2026-12-07 用户：「隐私和顶部的设置和编辑键，这两个是你手动
            //   固定的，不是跟随控制中心布局，会出现这种问题，我从通知中心
            //   左滑切换过去时，能看到他们抽搐」。
            //
            //   隐私提示同样是用 translation 硬摆到「状态栏上方并居中」的。
            //   translation 是绘制期偏移、不参与布局，切换布局时不会自动归位，
            //   而 OnPreDraw 每帧重算 → 抽搐。
            //
            //   现在默认完全不碰它，让它跟随 vivo 原生布局。
            //   需要恢复「移到状态栏上方居中」时，把开关改成 true
            //   （但那个效果本身就是抽搐的来源，不建议）。
            if (!ENABLE_PRIVACY_SHIFT) {
                // 确保没有残留偏移（从旧版本热更过来时可能还带着）
                if (chip.getTranslationX() != 0f) chip.setTranslationX(0f);
                if (chip.getTranslationY() != 0f) chip.setTranslationY(0f);
                return;
            }

            int w = chip.getWidth();
            int h = chip.getHeight();
            // 2026-12-10：布局未完成时不要放弃接下来的处理。
            //   原来这里直接 return，translation 保持 0 = 显示在原生位置。
            //   面板重建后的头几帧 w/h 常为 0，用户就会看到提示条
            //   「回归原位」，等布局好了才被摆回去。这里改成保留
            //   上一次的有效偏移，交给下一帧 OnPreDraw 重算。
            if (w <= 0 || h <= 0) return;

            // ⚠ 引用失效检测：面板重建后旧引用会变成游离对象，
            //   getLocationOnScreen 返回 0,0 —— 会导致错误校正（把提示推到屏幕外）。
            //   这里逐个检查 attach 状态，任一失效就整体重新解析。
            if (sRow == null || sScreenRoot == null || sContent == null
                    || sImg == null || sText == null
                    || !sRow.isAttachedToWindow()
                    || !sScreenRoot.isAttachedToWindow()
                    || !sContent.isAttachedToWindow()) {
                resolveRefs(chip, root);
                if (sRow == null || sScreenRoot == null
                        || !sRow.isAttachedToWindow()) return;
            }

            int visW = (sContent != null && sContent.getWidth() > 0)
                    ? sContent.getWidth() : w;
            int visH = (sContent != null && sContent.getHeight() > 0)
                    ? sContent.getHeight() : h;

            int[] chipLoc = new int[2];
            int[] rowLoc = new int[2];
            chip.getLocationOnScreen(chipLoc);
            sRow.getLocationOnScreen(rowLoc);

            // ⚠ 居中不能按「布局盒子宽度」算（原来用 visW=400），
            //   实测盒子 400 但真实内容铺到 604 宽，导致整体偏右 102px
            //   （/sdcard/privacy_measure.txt：CONTENT left=520 right=1124
            //    center=822, screenCenter=720, offset=+102）。
            //
            //   改成按**真实内容边界**算：取图标左边缘与最右元素（文字/箭头）
            // ══════════════════════════════════════════════════════════
            // 居中算法：照 LiquidOS 的做法 —— 以**容器自身中心**为对称轴。
            //
            // LiquidOS（FreestyleIosHeader.onDraw）:
            //     float half = contentW / 2f;
            //     pill.set(getWidth()/2f - half, ..., getWidth()/2f + half, ...);
            //   它把胶囊当一个整体，用自己 View 的中心做轴，不去追子 View 的坐标。
            //
            // 我们这里对应地：以 privacy_chip 容器的中心对齐屏幕中心。
            // 容器宽度已经包含了左右 padding，天然对称 ——
            // 之前用「图标左边 ~ 箭头右边」当内容边界是错的：
            // 那会把容器左侧/右侧的留白裁掉，而两者留白并不相等，
            // 算出来的重心必然偏（实测 chip 宽 729 但内容只有 479）。
            // ══════════════════════════════════════════════════════════
            int chipLeft = (int) chipLoc[0];
            int contentW = w;                      // 容器自身宽度（含 padding，天然对称）

            // 以容器中心对齐屏幕中心
            float wantX = (sScreenRoot.getWidth() - contentW) / 2f;
            float wantY = rowLoc[1] - visH - PRIVACY_GAP_DP
                    * chip.getResources().getDisplayMetrics().density;

            // ══════════════════════════════════════════════════════════
            // ⚠ 改绝对定位（原来用 += 增量累加）
            //
            //   旧写法：tx = getTranslationX() + (wantX - 实际左边)
            //   问题：布局切换（通知中心 ↔ 控制中心）时基准位突变，
            //   累加值会跟着漂，且每帧都在累加 → 用户看到的「抽搐」。
            //   这和 alignButtonsToCards 是同一类错误。
            //
            //   现在：先把 translation 归零，读出**纯布局位**，
            //   再一次性写出绝对偏移。结果只取决于当帧布局，不累积。
            // ══════════════════════════════════════════════════════════

            // ⚠ 只在控制中心布局下摆隐私提示（用户反馈这里也抽搐）。
            //   通知中心里「状态栏那一行」的位置和方向都不同，
            //   用控制中心的坐标去摆必然是错的。
            //
            // ══════════════════════════════════════════════════════
            // 2026-12-10 修复「偶尔回归到原位置」
            // ══════════════════════════════════════════════════════
            //  用户反馈：隐私条时不时退回原生位置。
            //  原因是这里原来只要 !isTilesVisible 就**立刻把 translation
            //  清零**。而 isTilesVisible 在两种情况下会短暂为 false：
            //    · 下拉/收起动画的过渡帧（面板还没完全展开）
            //    · 面板重建后的头一两帧
            //  这些瞬间一清零，用户就看到提示条「跳回原位」，下一帧
            //  再被摆回来 —— 表现为「偶尔回归 + 偶发抖动」。
            //
            //  修法：清零点只在**确实不在控制中心**时才执行；过渡期
            //  保持上一次的有效偏移不动，等布局稳定后 OnPreDraw 会
            //  自动算回正确位置。
            // ══════════════════════════════════════════════════════
            if (!isTilesVisible(root)) {
                // 连续多帧都不在控制中心 → 才算真的离开了，此时清零
                if (++sPrivacyAbsentFrames >= PRIVACY_CLEAR_AFTER_FRAMES) {
                    if (chip.getTranslationX() != 0f) chip.setTranslationX(0f);
                    if (chip.getTranslationY() != 0f) chip.setTranslationY(0f);
                }
                return;
            }
            sPrivacyAbsentFrames = 0;

            chip.setTranslationX(0f);
            chip.setTranslationY(0f);
            int[] base = new int[2];
            chip.getLocationOnScreen(base);

            float tx = wantX - base[0];
            float ty = wantY - base[1];
            // 合理性闸门：偏得离谱说明读到的是过渡态，这一帧不写
            float limit = sScreenRoot.getWidth();
            if (Math.abs(tx) > limit || Math.abs(ty) > limit) return;
            if (Math.abs(tx) < 0.5f && Math.abs(ty) < 0.5f) return;

            chip.setTranslationX(tx);
            chip.setTranslationY(ty);
        } catch (Throwable t) {
            notePrivacyError("apply", t);
        }
    }

    private static boolean sPrivacyMeasured;

    /**
     * 连续多少帧「不在控制中心」才把隐私提示的偏移清零。
     *
     * 2026-12-10：原来一帧就清，导致下拉/收起过渡期提示条跳回原位。
     * 取 8 帧（约 130ms @60fps）：短到用户感知不到延迟，
     * 又足够跨过过渡动画的抖动帧。
     */
    private static final int PRIVACY_CLEAR_AFTER_FRAMES = 8;

    /** 连续「不在控制中心」的帧计数。 */
    private static int sPrivacyAbsentFrames = 0;

    private static View findByDesc(View v, String desc, int depth) {
        if (v == null || depth > 40) return null;
        CharSequence cd = v.getContentDescription();
        if (cd != null && desc.equals(cd.toString().trim())) return v;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                View r = findByDesc(g.getChildAt(i), desc, depth + 1);
                if (r != null) return r;
            }
        }
        return null;
    }

    /** 对齐测量开关（一次性落盘，不参与每帧）。 */
    private static final boolean ENABLE_ALIGN_PROBE = false;

    /** 已挂对齐 preDraw 的 root（按实例去重）。仅在 ALIGN_BUTTONS_BY_TRANSLATION=true 时使用。 */
    private static View sAlignPredrawRoot;

    /** 已挂 topMargin 兜底的 View（按实例去重）。 */
    private static View sTopMarginGuardFor;

    /** 兜底时用的目标边距（px），跟随当前 density。 */
    private static int sTopMarginPx;

    /**
     * 保住 qs_header_inner 的顶部边距，防止按钮「顶到最上面」。
     *
     * ══════════════════════════════════════════════════════════════
     * 为什么用 OnLayoutChangeListener 而不是 OnPreDraw
     * ══════════════════════════════════════════════════════════════
     *  · OnPreDraw 每帧都跑。面板展开动画期间布局每帧在变，每帧纠正
     *    就等于每帧改一次 LayoutParams → 反复 requestLayout →
     *    用户看到的「抽搐」。这是已经踩过的坑。
     *  · OnLayoutChange 只在**尺寸或位置真的变化**时触发，
     *    频率低一到两个数量级，而且那时纠正一次就够。
     *
     * ⚠ 纠正必须幂等且带收敛判断：只有当 topMargin 确实不对时才 set，
     *   否则 setLayoutParams 会再次触发 layout，形成死循环。
     * ══════════════════════════════════════════════════════════════
     */
    private static void ensureTopMarginGuard(final View inner, final int topMarginPx) {
        if (inner == null) return;
        sTopMarginPx = topMarginPx;
        if (sTopMarginGuardFor == inner) return;
        sTopMarginGuardFor = inner;
        inner.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            public void onLayoutChange(View v, int l, int t, int r, int b,
                                       int ol, int ot, int or, int ob) {
                // 收敛判断：边距已经对了就什么都不做（绝大多数回调走这里）
                ViewGroup.LayoutParams lp = v.getLayoutParams();
                boolean bad;
                if (lp instanceof RelativeLayout.LayoutParams) {
                    RelativeLayout.LayoutParams rlp = (RelativeLayout.LayoutParams) lp;
                    bad = rlp.topMargin != sTopMarginPx
                            || rlp.getRules()[RelativeLayout.ALIGN_PARENT_TOP] == 0
                            || rlp.getRules()[RelativeLayout.ALIGN_PARENT_BOTTOM] != 0;
                    if (bad) {
                        rlp.removeRule(RelativeLayout.ALIGN_PARENT_BOTTOM);
                        rlp.removeRule(RelativeLayout.CENTER_VERTICAL);
                        rlp.addRule(RelativeLayout.ALIGN_PARENT_TOP);
                        rlp.topMargin = sTopMarginPx;
                        v.setLayoutParams(rlp);
                        CcGroupExpand.debugMarkStatic("topbar-margin-repair");
                    }
                } else if (lp instanceof android.widget.FrameLayout.LayoutParams) {
                    android.widget.FrameLayout.LayoutParams flp =
                            (android.widget.FrameLayout.LayoutParams) lp;
                    bad = flp.topMargin != sTopMarginPx
                            || flp.gravity != (Gravity.TOP | Gravity.START);
                    if (bad) {
                        flp.gravity = Gravity.TOP | Gravity.START;
                        flp.topMargin = sTopMarginPx;
                        v.setLayoutParams(flp);
                        CcGroupExpand.debugMarkStatic("topbar-margin-repair-fl");
                    }
                }
            }
        });
        CcGroupExpand.debugMarkStatic("topbar-margin-guard");
    }

    /**
     * 挂逐帧对齐校正（仅在 ALIGN_BUTTONS_BY_TRANSLATION=true 时使用）。
     *
     * ⚠ 这也是抽搐的直接来源：OnPreDraw 每帧都跑，
     *   面板切换期间布局每帧在变，每帧算出的修正量都不同。
     *   默认不启用。
     */
    private static void hookAlignPredraw(View root, View setting, View edit) {
        if (sAlignPredrawRoot == root) return;
        sAlignPredrawRoot = root;
        final java.lang.ref.WeakReference<View> ws =
                new java.lang.ref.WeakReference<>(setting);
        final java.lang.ref.WeakReference<View> we =
                new java.lang.ref.WeakReference<>(edit);
        final java.lang.ref.WeakReference<View> wr =
                new java.lang.ref.WeakReference<>(root);
        root.getViewTreeObserver().addOnPreDrawListener(
                new android.view.ViewTreeObserver.OnPreDrawListener() {
                    public boolean onPreDraw() {
                        View s = ws.get();
                        View e = we.get();
                        View r = wr.get();
                        if (s == null || e == null || r == null) return true;
                        if (!s.isAttachedToWindow() || !e.isAttachedToWindow()) {
                            sAlignPredrawRoot = null;
                            sTileEdges = null;
                            return true;
                        }
                        if (s.getWidth() > 0 && s.isShown()) {
                            alignButtonsToCards(s, e, r);
                        }
                        return true;
                    }
                });
        CcGroupExpand.debugMarkStatic("align-predraw");
    }

    /** 磁贴区首行左右边缘缓存（避免每帧遍历整树）。 */
    private static int[] sTileEdges;
    private static View sTileEdgesRoot;
    private static boolean sBtnPadded;

    private static boolean sAlignReported;

    /**
     * 把「设置」「编辑」两个按钮**边缘对齐**到下方磁贴的左右边缘。
     *
     * ══════════════════════════════════════════════════════════════
     * 目标（用户要求：边缘对齐，不是中心对齐）
     * ══════════════════════════════════════════════════════════════
     *   设置按钮的**左边缘** == 磁贴的**左边缘**
     *   编辑按钮的**右边缘** == 磁贴的**右边缘**
     *
     *   磁贴实测边缘（/sdcard/t3.xml，多行确认稳定）：
     *     首行磁贴  蓝牙 [139..388] ... 护眼 [1051..1300]
     *     → 左 139，右 1300
     *
     * ══════════════════════════════════════════════════════════════
     * 为什么不再用 findTileEdges 自动探测
     * ══════════════════════════════════════════════════════════════
     *   试过按「宽 200~320、高 240~280」找磁贴，但顶部按钮
     *   （112x112 或异常时）也会落入该区间，导致目标算成 195/435、
     *   208/1232 等错误值。磁贴与按钮的尺寸区间重叠，自动探测不可靠。
     *
     *   改为直接读**磁贴区的行容器**（rv_first 里第二个 RecycleView）
     *   并加上已知的固定内缩（磁贴相对容器内缩 27px），
     *   这是实测确定值，不依赖尺寸猜测。
     * ══════════════════════════════════════════════════════════════
     */
    private static int s0x(View v) {
        int[] a = new int[2]; v.getLocationOnScreen(a); return a[0];
    }

    private static void alignButtonsToCards(View setting, View edit, View root) {
        try {
            // 横屏不做按钮对齐（磁贴边缘 139/1300 是竖屏布局的实测值）
            if (!isPortrait(root)) {
                resetTranslation(setting, edit);
                return;
            }
            int screenW = root.getWidth() > 0 ? root.getWidth() : 1440;
            // ⚠ 布局尚未稳定时（宽高为 0 或正在展开动画）坐标不可信，
            //   必须直接跳过，否则算出的修正量会把按钮推飞。
            if (setting.getWidth() <= 0 || edit.getWidth() <= 0) return;

            // ══════════════════════════════════════════════════════════
            // ⚠⚠ 只在「控制中心布局」下平移，通知中心里必须归零
            //
            //   用户反馈（2026-12-07）：「从通知中心左滑切换过去时能看到他们抽搐」。
            //
            //   原因：磁贴边缘 sTileEdges 是**控制中心**的缓存值（139/1300）。
            //   切到通知中心后磁贴不显示，但这两个按钮的实例还在（同一套
            //   header 被复用），而 alignButtonsToCards 挂在 OnPreDraw 上
            //   **每帧**执行 —— 每帧都拿 139/1300 去算一遍，算出与通知中心
            //   布局无关的平移量，于是每帧推一下，表现为抽搐。
            //
            //   正确判据：**磁贴区此刻是否真的在屏幕上可见**。
            //   不可见 = 我们在通知中心（或过渡态），什么都不该动，
            //   直接清零把位置交还给 vivo 自己的布局。
            // ══════════════════════════════════════════════════════════
            if (!isTilesVisible(root)) {
                resetTranslation(setting, edit);
                return;
            }

            // 磁贴区左右边缘：优先用缓存
            if (sTileEdges == null || sTileEdgesRoot != root) {
                int[] e = measureTileEdges(root);
                if (e == null) {
                    resetTranslation(setting, edit);
                    return;
                }
                sTileEdges = e;
                sTileEdgesRoot = root;
            }
            int targetLeft = sTileEdges[0];
            int targetRight = sTileEdges[1];
            if (targetLeft <= 0 || targetRight <= targetLeft) return;

            // ══════════════════════════════════════════════════════════
            // ⚠ 改成**绝对定位**，不再做增量累加。
            //
            //   旧写法：nx = getTranslationX() + dS，其中 dS 用
            //   getLocationOnScreen 算出。而 getLocationOnScreen **已包含**
            //   当前 translation，于是：
            //       新tx = 旧tx + (目标 - (布局位 + 旧tx)) = 目标 - 布局位
            //   ——数学上是收敛的，**但只在「布局位」这一帧保持不变的
            //   前提下**。展开动画期间布局位每帧都变，且 OnPreDraw 读到的
            //   坐标可能还是上一帧的，误差就一帧帧累加，越修越偏，
            //   最终把 edit 推出屏幕（用户：「编辑直接不见了」）。
            //
            //   现在：先把 translation 归零，读出「纯布局位」，再一次性写出
            //   绝对偏移。任何一帧的结果只取决于当帧布局，不受历史影响。
            // ══════════════════════════════════════════════════════════

            // ── 设置：左边缘对齐磁贴左边缘
            setting.setTranslationX(0f);
            int[] s = new int[2];
            setting.getLocationOnScreen(s);
            float txSet = targetLeft - s[0];
            // 合理性闸门：偏得离谱说明读到的是动画中间态，这一帧不写
            if (Math.abs(txSet) <= screenW * 0.5f) {
                setting.setTranslationX(txSet);
            }

            // ── 编辑：右边缘对齐磁贴右边缘
            edit.setTranslationX(0f);
            int[] e2 = new int[2];
            edit.getLocationOnScreen(e2);
            float txEdit = targetRight - (e2[0] + edit.getWidth());
            if (Math.abs(txEdit) <= screenW * 0.5f) {
                edit.setTranslationX(txEdit);
            }
        } catch (Throwable t) {
            notePrivacyError("align-buttons", t);
        }
    }

    /**
     * 量磁贴区的左右边缘。
     *
     * 做法：找磁贴行容器（rv_first 的第二个 RecycleView），
     * 取其左上角屏幕坐标，加上实测的磁贴内缩量 27px。
     *
     * 实测依据（/sdcard/cc2.xml）：
     *   行容器 [112..1328]
     *   首行磁贴 [139..388] ... [1051..1300]
     *   → 左侧内缩 139-112 = 27，右侧内缩 1328-1300 = 28
     */
    private static int[] measureTileEdges(View root) {
        try {
            // 全局找「位于磁贴区（y>2000）且宽度接近 1216 的 RecycleView」
            // ⚠ 不能只看 rv_first_container 的直接子项：磁贴区的
            //   RecycleView 嵌在 GridHolderWrapperView 里，不是直接子项。
            int[][] found = new int[1][];
            findTilesRecycle(root, found, 0);
            if (found[0] == null) return null;
            return new int[]{
                    found[0][0] + TILE_INSET_LEFT,
                    found[0][1] - TILE_INSET_RIGHT};
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** 递归找磁贴区的 RecycleView，返回其 {左屏幕x, 右屏幕x}。 */
    private static void findTilesRecycle(View v, int[][] out, int depth) {
        if (v == null || depth > 30 || out[0] != null) return;
        String cn = v.getClass().getSimpleName();
        if (cn.contains("RecycleView") && v.getWidth() > 1100) {
            int[] loc = new int[2];
            v.getLocationOnScreen(loc);
            if (loc[1] > 2000) {
                out[0] = new int[]{loc[0], loc[0] + v.getWidth()};
                return;
            }
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount() && out[0] == null; i++) {
                findTilesRecycle(g.getChildAt(i), out, depth + 1);
            }
        }
    }

    /** 磁贴相对行容器的内缩量（实测值，不随分辨率变）。 */
    private static final int TILE_INSET_LEFT = 27;
    private static final int TILE_INSET_RIGHT = 28;

    /**
     * 磁贴区此刻是否真的显示在屏幕上。
     *
     * ══════════════════════════════════════════════════════════════
     * 为什么需要这个判据
     * ══════════════════════════════════════════════════════════════
     *  通知中心和控制中心**共用同一套 header**（同样的 View 实例），
     *  靠 alpha/translation 切换。所以「控制中心的磁贴边缘」这个缓存
     *  在通知中心里依然存在，但磁贴本身不可见。
     *
     *  不对可见性做判断，就会拿控制中心的坐标去摆通知中心的按钮，
     *  且因为挂在 OnPreDraw 上逐帧执行，表现为**持续抽搐**。
     *
     * 判据（全部满足才算可见）：
     *    · attached
     *    · getVisibility() == VISIBLE（自己和所有祖先）
     *    · alpha > 0.9（vivo 用 alpha 做切换，通知中心里接近 0）
     *    · 尺寸正常
     * ══════════════════════════════════════════════════════════════
     */
    private static boolean isTilesVisible(View root) {
        try {
            int[][] found = new int[1][];
            findTilesRecycle(root, found, 0);
            if (found[0] == null) {
                probeCC("no-recycle");
                return false;
            }
            // findTilesRecycle 只填了坐标，这里再单独确认那个 RecycleView 的可见性
            View[] holder = new View[1];
            findTilesRecycleView(root, holder, 0);
            View rv = holder[0];
            if (rv == null) {
                probeCC("no-rv");
                return false;
            }
            boolean attached = rv.isAttachedToWindow();
            boolean shown = rv.isShown();
            float a = rv.getAlpha();
            int w = rv.getWidth();
            int h = rv.getHeight();
            probeCC("attached=" + attached + " shown=" + shown
                    + " alpha=" + a + " wh=" + w + "x" + h);
            if (!attached) return false;
            if (!shown) return false;      // 自身及所有祖先 VISIBLE
            if (a < 0.9f) return false;
            if (w <= 0 || h <= 0) return false;
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 一次性把 isTilesVisible 的判定依据落盘（排查判据是否可靠用）。 */
    private static void probeCC(String detail) {
        try {
            CcGroupExpand.writeFileStatic("/sdcard/cc_visible.txt", detail);
        } catch (Throwable ignored) {
        }
    }

    /** 找磁贴区的 RecycleView 实例本身（isTilesVisible 用）。 */
    private static void findTilesRecycleView(View v, View[] out, int depth) {
        if (v == null || depth > 30 || out[0] != null) return;
        String cn = v.getClass().getSimpleName();
        if (cn.contains("RecycleView") && v.getWidth() > 1100) {
            int[] loc = new int[2];
            v.getLocationOnScreen(loc);
            if (loc[1] > 2000) {
                out[0] = v;
                return;
            }
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount() && out[0] == null; i++) {
                findTilesRecycleView(g.getChildAt(i), out, depth + 1);
            }
        }
    }

    /**
     * 把两个按钮的水平平移归零，位置完全交还给 vivo 的布局。
     *
     * 这是「跟随控制中心布局」的正确做法：不该我们摆的时候，
     * 就一点都不要碰，而不是摆到一个猜出来的位置。
     */
    private static void resetTranslation(View setting, View edit) {
        try {
            if (setting != null && setting.getTranslationX() != 0f) {
                setting.setTranslationX(0f);
            }
            if (edit != null && edit.getTranslationX() != 0f) {
                edit.setTranslationX(0f);
            }
        } catch (Throwable ignored) {
        }
    }

    /** 上半部分溢出修正开关。 */
    private static final boolean ENABLE_OVERFLOW_FIX = true;

    /** 已修正的 View（弱引用，避免重复叠加位移）。 */
    private static final java.util.List<java.lang.ref.WeakReference<View>>
            sOverflowFixed = new java.util.ArrayList<>();

    /**
     * 修正「放大时左边不动、往右扩」造成的水平溢出。
     *
     * ══════════════════════════════════════════════════════════════
     * 问题（2026-12-06 实测 /sdcard/fade.txt）
     * ══════════════════════════════════════════════════════════════
     *   vivo 的磁贴放大时**左边缘对齐父容器、向右溢出**：
     *
     *     父 GridItemContainer   w=528   screenX=152
     *     子 FrameLayout         w=553   screenX=152   ← 左边不动，右侧多 25px
     *
     *   这导致上半部分每一块都向右多探出 25px，
     *   于是右边距比左边距小 25px（像素实测：左 152 / 右 124）。
     *
     *   实测受影响的元素（全部 25px 溢出）：
     *     FrameLayout（连接组）          553 vs 528
     *     VivoQsMixMusicContainer（音乐） 553 vs 528
     *     FrameLayout（音量组）          553 vs 528
     *     VivoQsBrightnessSlider         249 vs 224
     *     VivoQsVolumeSlider             249 vs 224
     *     FrameLayout（睡眠）             553 vs 528
     *     VivoQSIOTContainer（连接中心）   1161 vs 1136
     *
     *   ⚠ 底部三行磁贴**没有**这个溢出（实测左右 139/140 对称），
     *     所以只处理「磁贴区以上」，不碰磁贴。
     *
     * ══════════════════════════════════════════════════════════════
     * 修正方式（方案 A：均分溢出）
     * ══════════════════════════════════════════════════════════════
     *   把溢出的 25px 均分到左右两侧：各 12.5px。
     *   用 translationX 左移 12.5px，让子 View 相对父容器视觉居中，
     *   而不是整体右探。这样左/右边距相等，视觉对称。
     *
     *   只改绘制偏移，不动布局参数 —— vivo 的 onLayout 改不动它。
     * ══════════════════════════════════════════════════════════════
     */
    private static void centerOverflow(View root) {
        try {
            View fade = findByIdName(root, "rv_first_container", 0);
            if (fade == null) return;

            // 分界线 = 磁贴网格区的顶部。
            // 实测磁贴区容器（宽 1216 的 RelativeLayout）起始 y=2076，
            // 但它没有 id，只能按「宽 1216 且 y > 磁贴区起始」来找。
            // 更稳的做法：用 vivo 磁贴网格回收器（第二层 RecycleView）的位置。
            int cutoffY = findTilesTop(fade);
            if (cutoffY <= 0) {
                // 兜底：fade 顶部 + 高度 * 0.52（实测 452 + 3168*0.52 ≈ 2100）
                int[] fLoc = new int[2];
                fade.getLocationOnScreen(fLoc);
                cutoffY = fLoc[1] + Math.round(fade.getHeight() * 0.52f);
            }

            int[] fixed = new int[]{0};
            fixOverflowRec(fade, cutoffY, fixed, 0);
            if (fixed[0] > 0) {
                CcGroupExpand.debugMarkStatic("overflow-centered-" + fixed[0]);
            }
        } catch (Throwable t) {
            notePrivacyError("overflow-fix", t);
        }
    }

    /**
     * 递归修正：子 View 比父容器宽时，左移超出量的一半。
     *
     * @param cutoffY 只处理顶部在这个 y 以上的区域（磁贴区不动）
     */
    private static void fixOverflowRec(View v, int cutoffY, int[] counter, int depth) {
        if (v == null || depth > 8) return;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            int pw = g.getWidth();
            for (int i = 0; i < g.getChildCount(); i++) {
                View ch = g.getChildAt(i);
                if (ch.getWidth() <= 0) continue;

                int[] loc = new int[2];
                ch.getLocationOnScreen(loc);
                // 磁贴区不动
                if (loc[1] >= cutoffY) continue;

                int cw = ch.getWidth();
                // 子宽 > 父宽 → 有右扩溢出
                if (pw > 0 && cw > pw + 1) {
                    // ══════════════════════════════════════════════════
                    // ⚠⚠ 恢复「一次性」行为（2026-12-07 用户反馈）
                    // ══════════════════════════════════════════════════
                    //  用户：「还是不能像原生一样顺畅，还是有右移感」。
                    //
                    //  原因：我把它改成幂等后，挂在 preDraw 上**每帧**核对
                    //  并可能写 translationX。而 vivo 在亮度条转场动画期间
                    //  也在平滑移动它 —— 两边每帧互相覆盖，就产生跳变感。
                    //
                    //  恢复：只在第一次（布局稳定后）修正一次，之后完全放手。
                    //  亮度条转场交给 vivo 自己处理，这才是「原生顺畅」。
                    // ══════════════════════════════════════════════════
                    float shift = (cw - pw) / 2f;
                    ch.setTranslationX(ch.getTranslationX() - shift);
                    sOverflowFixed.add(new java.lang.ref.WeakReference<>(ch));
                    counter[0]++;
                }
                fixOverflowRec(ch, cutoffY, counter, depth + 1);
            }
        }
    }

    /** 找磁贴网格区的顶部 y 坐标（非磁贴内容的分界）。 */
    private static int findTilesTop(View fade) {
        try {
            if (!(fade instanceof ViewGroup)) return -1;
            ViewGroup g = (ViewGroup) fade;
            // fade 的直接子项里，第二个 RecycleView 就是磁贴网格
            int seen = 0;
            for (int i = 0; i < g.getChildCount(); i++) {
                View ch = g.getChildAt(i);
                if (ch instanceof ViewGroup && ch.getClass().getSimpleName()
                        .contains("RecycleView")) {
                    seen++;
                    if (seen == 2) {
                        int[] loc = new int[2];
                        ch.getLocationOnScreen(loc);
                        return loc[1];
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return -1;
    }

    private static boolean isOverflowFixed(View v) {
        for (java.lang.ref.WeakReference<View> r : sOverflowFixed) {
            if (r.get() == v) return true;
        }
        return false;
    }

    private static void reportAlign(View root, View setting, View edit, View actions) {
        if (sAlignReported) return;
        sAlignReported = true;
        try {
            StringBuilder sb = new StringBuilder();
            int[] t = new int[2];

            sb.append("=== 顶部两个按钮 ===\n");
            for (String[] e : new String[][]{{"setting", "vivo_icon_setting"},
                                             {"edit", "vivo_icon_edit"}}) {
                View v = findByIdName(actions, e[1], 0);
                if (v == null) { sb.append(e[0]).append(" = (无)\n"); continue; }
                v.getLocationOnScreen(t);
                sb.append(e[0]).append(" left=").append(t[0])
                  .append(" right=").append(t[0] + v.getWidth())
                  .append(" top=").append(t[1])
                  .append(" bottom=").append(t[1] + v.getHeight())
                  .append(" wh=").append(v.getWidth()).append('x').append(v.getHeight())
                  .append('\n');
            }

            sb.append("\n=== 下方卡片/容器边界 ===\n");
            String[] ids = {
                    "super_qs_header", "qs_header_inner", "qs_footer_actions_container",
                    "rv_container", "rv_first_container", "rv_first",
                    "vivo_super_qs_container", "content_container",
                    "superCenter_expanded"
            };
            for (String id : ids) {
                View v = findByIdName(root, id, 0);
                if (v == null) { sb.append(id).append(" = (无)\n"); continue; }
                v.getLocationOnScreen(t);
                sb.append(id)
                  .append(" cls=").append(v.getClass().getSimpleName())
                  .append(" left=").append(t[0])
                  .append(" right=").append(t[0] + v.getWidth())
                  .append(" top=").append(t[1])
                  .append(" wh=").append(v.getWidth()).append('x').append(v.getHeight())
                  .append('\n');
            }

            // 第一个磁贴（连接组卡片）的真实左右边界 —— 这就是要对齐的目标
            sb.append("\n=== 首张卡片（连接组）===\n");
            View group = findByIdName(root, "connect_group", 0);
            if (group == null) {
                // tag 不是 id，兜底用 rv_first 的第一个子 View
                View rv = findByIdName(root, "rv_first", 0);
                if (rv instanceof ViewGroup && ((ViewGroup) rv).getChildCount() > 0) {
                    group = ((ViewGroup) rv).getChildAt(0);
                }
            }
            if (group != null) {
                group.getLocationOnScreen(t);
                sb.append("connect card left=").append(t[0])
                  .append(" right=").append(t[0] + group.getWidth())
                  .append(" top=").append(t[1])
                  .append(" wh=").append(group.getWidth()).append('x').append(group.getHeight())
                  .append('\n');
            } else {
                sb.append("(未找到)\n");
            }

            CcGroupExpand.writeFileStatic("/sdcard/align_probe.txt", sb.toString());
            CcGroupExpand.debugMarkStatic("align-reported");
        } catch (Throwable ignored) {
        }
    }

    /** 滑条底边对齐开关。 */
    /**
     * 滑条对齐（底边对齐睡眠磁贴 + 图标处理）。
     *
     * ⚠ 2026-12-07 临时关闭：用户要求「关掉滑条处理验证原生」，
     *   确认「音量图标偏上 28px」到底是原生就有的、还是我们改高度后造成的。
     *   验证完再决定恢复方式。
     */
    private static final boolean ENABLE_SLIDER_ALIGN = false;

    /** 滑条底边相对睡眠磁贴底边的额外下探量（px）。调大 = 更长。 */
    private static final int SLIDER_EXTRA_PX = 0;

    /** 滑条已按目标缩放（仅用于避免重复写标记）。 */
    private static boolean sSliderScaled;

    /** 已挂滑条校正 preDraw 的 root（按实例去重）。 */
    private static View sSliderPredrawRoot;



    /**
     * 让亮度/音量滑条的**底边**与「睡眠」2x1 组件的底边对齐。
     *
     * ══════════════════════════════════════════════════════════════
     * 实测几何（uiautomator dump，2026-12-06）
     * ══════════════════════════════════════════════════════════════
     *   睡眠 2x1 组件   [152,1476][680,1724]   ← 底边 1724（对齐目标）
     *   亮度滑条        [760,1148][984,1708]   ← 底边 1708
     *   音量滑条        [1064,1148][1288,1708] ← 底边 1708
     *
     *   滑条下面的容器（RelativeLayout）底边是 1764，SeekBar 只到 1708，
     *   内部还有 56px 留白。所以需要把 SeekBar 往下推 16px 才能和睡眠组件齐平。
     *
     * ══════════════════════════════════════════════════════════════
     * 为什么不是单纯下移（用户明确要求）
     * ══════════════════════════════════════════════════════════════
     *   只 setTranslationY 会把**顶边也推下去**，滑条顶部就跟上方卡片脱开了。
     *   ⚠ 改 SeekBar 自身 LayoutParams 无效（实测标记 slider-grow-576 写了但 UI 仍是 560）。
     *   真正决定高度的是它的**直接父级**：
     *     RelativeLayout [720,1108][1024,1764]  ← 列容器
     *       LinearLayout [760,1148][984,1708]  ← 直接父级（决定内容高）
     *         SeekBar     [760,1148][984,1708]
     *   所以改父级高度，顶边不动、只把底边拉长到对齐目标。
     */
    /**
     * 让亮度/音量滑条**等比放大**，底边与「睡眠」2x1 组件底边齐平。
     *
     * ══════════════════════════════════════════════════════════════
     * 实测原生尺寸（density=4.0，未经改动）
     * ══════════════════════════════════════════════════════════════
     *   滑条          224 x 560 px  =  56 x 140 dp
     *   1x1 icon      168 px        =  42 dp
     *   睡眠 2x1      248 px        =  62 dp（底边 1724）
     *   磁贴间距       20 dp
     *
     *   → 底边要从 1708 拉到 1724（+16px），
     *     高度 560 → 576（144dp），比例 1.0286，
     *     宽度同步按比例 224 → 230。
     *
     * ══════════════════════════════════════════════════════════════
     * 为什么要对「滑条列容器」缩放而不是对 SeekBar
     * ══════════════════════════════════════════════════════════════
     *   实测：改 SeekBar 自己的 LayoutParams 完全无效
     *   （标记 slider-grow-576 已写入，但 dump 仍是 560）——
     *   因为它的尺寸由父级 LinearLayout 决定并覆盖。
     *
     *   所以对**整列容器**做 scaleX/scaleY 变换：
     *   · 视觉上等比放大（宽高一起变），符合「按比例放大」的要求
     *   · scaleY 以顶边为锚点，底边自然延伸
     *   · 不碰布局参数，vivo 的 onLayout 改不动它
     */
    /**
     * 让亮度/音量滑条**等比放大**，底边与「睡眠」2x1 组件底边齐平。
     *
     * 实测原生（density=4.0）：滑条 224x560px = 56x140dp，
     * 睡眠 2x1 底边 1724，滑条底边 1708 → 需 +16px，
     * 等比放大比例约 1.029（140dp → 144dp）。
     *
     * ⚠ 用 scaleX/scaleY 而不是改 LayoutParams：
     *   改 SeekBar 自己的 LayoutParams 完全无效（被父级覆盖）；
     *   改父级高度 UI 也不变。scale 是绘制期变换，一定生效。
     *
     * ⚠ 必须用未缩放状态判断（getScaleY()==1 才执行），
     *   否则 getLocationOnScreen 会包含 scale 结果，
     *   每帧算出更大的比例，形成正反馈越放越大。
     */
    private static void alignSliderBottom(View root) {
        try {
            // 横屏不做滑条对齐（目标底边 1723 是竖屏实测值）
            if (!isPortrait(root)) return;

            // ══════════════════════════════════════════════════════════
            // ⚠⚠ 二级菜单展开时**完全跳过**缩放
            //
            //   用户反馈（2026-12-07）：「修按亮度条时，音量条不知道为什么
            //   也跟着膨胀」。
            //
            //   根因：点亮度条会打开二级菜单，此时亮度滑条变成另一个形态
            //   （VivoQsBrightnessDetailSeekBar），主面板里那条的尺寸/位置
            //   全变了。而本方法是拿「睡眠磁贴底边 - 滑条顶边」算 scale，
            //   升一级菜单里这个基准完全失真 → 算出一个不该有的比例，
            //   然后无条件套到**两条**滑条上 → 音量条跟着一起膨胀。
            //
            //   而且它挂在 OnPreDraw 上**逐帧**执行，所以一旦基准错了，
            //   就是每帧都在把两条滑条重新 scale 一次。
            //
            //   正确做法：二级菜单打开时，主面板的滑条对齐本就该停用。
            //   状态由 CcEditModeSize 在 showWithAnim() 里置位。
            // ══════════════════════════════════════════════════════════
            if (CcEditModeSize.isDetailOpen()) {
                // 顺手把之前可能已设上的 scale 复位，避免残留放大
                resetSliderScale(root);
                return;
            }

            // ⚠ 2026-12-07 停用：alignVolumeIconToBrightness 造成
            //   translationY 反馈振荡（标记 vol-icon-align--114 等），
            //   原因是 preDraw 里用 getLocationOnScreen（含 translation）
            //   反算增量并累加。已停用，图标位置交还原生。
            // alignVolumeIconToBrightness(root);

            int targetBottom = findSleepTileBottom(root);
            if (targetBottom <= 0) return;
            int wantBottom = targetBottom + SLIDER_EXTRA_PX;

            String[] ids = {"vivo_brightness_slider_summary", "vivo_volume_slider_summary"};

            // ══════════════════════════════════════════════════════════
            // 分两步：先统一算出「基准顶边」，再统一应用缩放。
            //
            // ⚠ 之前单循环里用 sSliderBaseTop 缓存，会被第一个滑条的
            //   continue 打断（它可能因布局未完成被跳过），导致第二个滑条
            //   用错基准 —— 实测音量滑条比亮度滑条长 23px。
            // ══════════════════════════════════════════════════════════

            // 第一步：找出两条滑条的公共基准顶边（取第一枚有效的）
            int sharedTop = -1;
            int baseH = -1;
            View firstBar = null;
            for (String id : ids) {
                View b = findByIdName(root, id, 0);
                if (b == null || b.getHeight() < 500) continue;
                View par = (b.getParent() instanceof View) ? (View) b.getParent() : null;
                if (par == null) continue;
                int[] pb = new int[2];
                par.getLocationOnScreen(pb);
                sharedTop = pb[1] + b.getTop();
                baseH = b.getHeight();
                firstBar = b;
                break;
            }
            if (sharedTop < 0 || baseH <= 0) return;

            int needH = wantBottom - sharedTop;
            if (needH <= baseH) return;
            float scale = needH / (float) baseH;
            if (scale <= 1.0f || scale > 1.15f) {
                CcGroupExpand.debugMarkStatic("slider-scale-out-" + (int) (scale * 1000));
                return;
            }

            // 第二步：每条滑条**独立**算自己的 scale 并应用
            //
            // ⚠ 2026-12-07 改：原来是「算出第一枚的 scale，无条件套到两条上」。
            //   一旦某条滑条被 vivo 临时改成别的尺寸（最典型的就是点开
            //   亮度二级菜单时），第一枚算出的比例就套到了另一条正确的滑条上
            //   → 用户看到「按亮度条时音量条也膨胀」。
            //
            //   现在每条按自己的「顶边 → 目标底边」算，互不影响。
            //   某条达不到目标就不动它，绝不连坐。
            String lastMark = null;
            for (String id : ids) {
                View bar = findByIdName(root, id, 0);
                if (bar == null || bar.getHeight() <= 0) continue;

                View par = (bar.getParent() instanceof View) ? (View) bar.getParent() : null;
                if (par == null) continue;
                int[] pb = new int[2];
                par.getLocationOnScreen(pb);
                int barTop = pb[1] + bar.getTop();
                int barH = bar.getHeight();

                // ⚠ 统一用 baseH（第一步量到的公共高度）做基准，
                //   而不是各自的 barH —— 两条滑条 barH 可能不同
                //   （vivo 会把其中一条临时改尺寸），各算各的就会一大一小。
                int myNeed = wantBottom - barTop;
                if (myNeed <= baseH) continue;             // 已达标
                float myScale = myNeed / (float) baseH;
                if (myScale <= 1.0f || myScale > 1.15f) continue;

                // ══════════════════════════════════════════════════════
                // ⚠⚠ 不缩放，改用**高度 + 位置**调整
                // ══════════════════════════════════════════════════════
                //  用户反馈（2026-12-07）：
                //    「整个滑条的形状放大不太合理，全去查系统原生」
                //    「会异常往下放大，正常是平衡放大的」
                //
                //  实测原生结构（uiautomator dump）：
                //    vivo_volume_slider_summary  y=1148..1708  h=560
                //      ├─ View (填充)            y=1661..1708  h=47   ← 底部
                //      └─ vivo_volume_slider_icon y=1542..1662  h=120  ← 底部
                //    睡眠磁贴                     y=1476..1724  底边 1724
                //
                //  目标：滑条底边对齐 1724（差 16px）。
                //
                //  ⚠ scaleY 的本质问题：它是**视觉缩放**，
                //    会把圆角、边框、图标全部按比例拉伸，
                //    和原生滑条的「整体形状」完全不是一回事 ——
                //    这就是「形状放大不合理」的来源。
                //
                //  正解：**改 LayoutParams 高度**（真布局），
                //  让滑条自然变高，圆角/描边/图标都保持原尺寸。
                //  向下延伸：底边不动（原生贴在底部），只把顶部抬高。
                // ══════════════════════════════════════════════════════
                // ══════════════════════════════════════════════════════
                // ⚠⚠ 两条滑条必须用**同一个顶边**，否则形状不对齐
                // ══════════════════════════════════════════════════════
                //  用户反馈（2026-12-07）：「整个滑条的形状放大不太合理」。
                //  实测：亮度条 h=560 没变，音量条 h=604 变高 →
                //  两条顶部差 22px、底部差 22px，看起来一大一小。
                //
                //  原因：每条各自用「自己的 barTop」算 need，
                //  而两条的 barTop 本来就差 26px（760 vs 1064 是 x，
                //  y 相同 1148；但 getTop() 相对父级可能不同）。
                //
                //  正解：用**父容器顶边**作为统一基准（两条父容器同高同 y）。
                // ══════════════════════════════════════════════════════
                // 用 baseH 算增量：两条滑条最终高度必须**完全一致**
                float d = myNeed - baseH;
                if (d <= 0.5f) continue;
                if (d > baseH * 0.25f) continue;      // 闸门：最多增 25%

                // 还原任何历史 scale（改用真布局，不再缩放）
                if (Math.abs(bar.getScaleY() - 1f) > 0.0005f) bar.setScaleY(1f);
                if (Math.abs(bar.getScaleX() - 1f) > 0.0005f) bar.setScaleX(1f);

                int newH = baseH + Math.round(d);     // 两条最终同高
                ViewGroup.LayoutParams blp = bar.getLayoutParams();
                if (blp != null && blp.height != newH) {
                    blp.height = newH;
                    bar.setLayoutParams(blp);
                    CcGroupExpand.debugMarkStatic("slider-h-" + newH);
                }
                float s = 1f;   // 供下方 icon 处理使用（不再缩放）

                // ══════════════════════════════════════════════════════
                // ⚠⚠ 图标是滑条的子 View，会被一起缩放 → 位置漂移
                // ══════════════════════════════════════════════════════
                //  用户反馈（2026-12-07）：「音量条的图标没有跟着变，
                //  还在原地，显突兀」。
                //
                //  实测 dump：
                //    vivo_volume_slider_summary [1064,1148][1288,1708]
                //      vivo_volume_slider_icon  [1116,1542][1236,1662]
                //  图标贴在滑条**底部**。滑条以中心为轴放大后，
                //  图标被推到了更靠下的位置，看起来和滑条脱节。
                //
                //  对策：给图标施加**反向缩放**，抵消父级缩放，
                //  让它保持原来的视觉大小和位置。
                //    图标 pivot 设在自己中心
                //    图标 scale = 1/s
                //    图标 translationY 补偿位置漂移
                // ══════════════════════════════════════════════════════
                // 不再缩放 → 图标无需反向变换，交给原生布局自然处理
                lastMark = "slider-h-" + newH;
            }
            if (lastMark != null && !sSliderScaled) {
                sSliderScaled = true;
                CcGroupExpand.debugMarkStatic(lastMark);
            }
        } catch (Throwable t) {
            notePrivacyError("align-slider", t);
        }
    }

    /**
     * 找「睡眠」2x1 组件的屏幕底边（滑条对齐基准）。
     *
     * ══════════════════════════════════════════════════════════════
     * 踩坑记录（2026-12-06，实测 /sdcard/v0.xml）
     * ══════════════════════════════════════════════════════════════
     *   之前按「左列最下面那个 View 的底边」取目标，拿到的是 **1764** ——
     *   那是包住整行的 RelativeLayout [112,1436][720,1764]，
     *   比真正的睡眠组件多出 40px 内边距，导致滑条被放得过大
     *   （标记 slider-scale-1100，应为 1029）。
     *
     *   正确的判定：QS 磁贴本体是 **android.widget.Switch**，
     *   而行容器是 RelativeLayout/FrameLayout。所以只认 Switch。
     *
     *   实测确认（同一份 dump）：
     *     Switch  [152,1476][680,1724]  cd=睡眠      ← 要的就是这个
     *     RelLay  [112,1436][720,1764]              ← 行容器，排除
     * ══════════════════════════════════════════════════════════════
     */
    /**
     * 找「睡眠」2x1 组件的屏幕底边（滑条对齐基准）。
     *
     * ══════════════════════════════════════════════════════════════
     * 为什么不能从 rv_first 往下遍历（2026-12-06 实证）
     * ══════════════════════════════════════════════════════════════
     *   rv_first 是 RecyclerView，实测 getChildCount() 拿不到目标磁贴
     *   （返回 -1，标记 /sdcard/slider_dbg.txt 可直接看到）。
     *   原因：RecyclerView 的子项按需 inflate/回收，且行容器嵌套很深，
     *   从它往下递归并不可靠。
     *
     *   改为**从 root 全局搜索 Switch**：
     *   QS 磁贴本体一律是 android.widget.Switch，实测 dump 里
     *     Switch [152,1476][680,1724] cd=睡眠      ← 目标
     *   全局找 Switch 再按「左列 + 底边最大」筛选，稳定得多。
     * ══════════════════════════════════════════════════════════════
     */
    /**
     * 找「睡眠」2x1 组件的屏幕底边（滑条对齐基准）。
     *
     * ══════════════════════════════════════════════════════════════
     * 为什么不按 Class 找 Switch（2026-12-06 实证）
     * ══════════════════════════════════════════════════════════════
     *   uiautomator dump 能列出十几个 android.widget.Switch，
     *   但模块在 tryApply 时遍历整棵树，Switch 数为 0
     *   （标记 slider-noswitch-0）。
     *
     *   原因：vivo 的 QS 磁贴可能不是 android.widget.Switch 的实例，
     *   dump 里的 class 是 accessibility 层面的映射，不等于实际类名。
     *   —— 这是之前所有「按类找」都失败的根本原因。
     *
     * ══════════════════════════════════════════════════════════════
     * 改用几何定位（不依赖类名/id，最稳）
     * ══════════════════════════════════════════════════════════════
     *   实测布局：
     *     亮度滑条 [760,1148][984,1708]   左边缘 760
     *     音量滑条 [1064,1148][1288,1708] 左边缘 1064
     *     睡眠磁贴 [152,1476][680,1724]   右边缘 680 < 760  ✓ 在滑条左侧
     *     上方磁贴 [152,1148][680,1396]   底边 1396
     *     行容器   [112,1436][720,1764]   底边 1764（要排除）
     *
     *   目标 = 「右边缘 < 滑条左边缘」的 View 中，**底边最大但不超过
     *   滑条底边太多**的那个 —— 精确取到磁贴本体，不会取到行容器，
     *   因为行容器宽度 608 会跨过滑条左边缘 760？不会，但它的
     *   bounds 是 [112,720]，右边缘 720 < 760 也算「左侧」。
     *
     *   所以再加一条：**排除宽度明显大于磁贴的容器**（磁贴宽 528，
     *   行容器宽 608，用它和滑条宽 224 的比例区分）。
     */
    /**
     * 找「睡眠」2x1 磁贴的屏幕底边（滑条对齐基准）。
     *
     * ══════════════════════════════════════════════════════════════
     * 最终定位方案（2026-12-06 实证 /sdcard/slider_scan.txt）
     * ══════════════════════════════════════════════════════════════
     *   滑条左边缘 748，底边 1708。
     *   在「完全位于滑条左侧」的 View 里，候选有十几个：
     *
     *     [112,1436][720,1764] GridItemContainer            ← 行容器，底边偏
     *     [152,1476][680,1724] VivoSuperQSFocusModeViewImpl  ← **真正的磁贴** ✓
     *     [152,1476][705,1724] VivoEffectSimpleView          ← 磁贴的装饰层
     *     [200,1516][368,1684] VivoQSIconViewImpl            ← 图标
     *     [156,1540][532,1812] VivoGlobalHotAreaLayout       ← 全局热区，底边 1812 ✗
     *     [208,1540][480,1812] VivoNumPadKey                 ← 数字键盘残留 ✗
     *
     *   之前按「底边最大」筛选，结果选中了 VivoGlobalHotAreaLayout(1812)，
     *   于是滑条被放到 1.185 倍，底边冲出卡片。
     *
     * ══════════════════════════════════════════════════════════════
     * 为什么改用「类名 = 磁贴本体」
     * ══════════════════════════════════════════════════════════════
     *   磁贴本体是 VivoSuperQSFocusModeViewImpl（实际类名，
     *   之前按 android.widget.Switch 找是因为 dump 里 accessibility
     *   把它映射成了 Switch —— 那是 dump 的类名，不是真实类）。
     *
     *   不再靠几何猜测，直接按类名精确命中；
     *   命中多个时取「最靠下」（同行容器里可能有多枚磁贴）。
     * ══════════════════════════════════════════════════════════════
     */
    /**
     * 找「睡眠」2x1 磁贴的屏幕底边（滑条对齐基准）。
     *
     * ══════════════════════════════════════════════════════════════
     * 为什么最终改用 content-desc 匹配（2026-12-06 全流程实证）
     * ══════════════════════════════════════════════════════════════
     *   试过三种定位方式，前两种都失败：
     *
     *   ① 按 View 类名找 android.widget.Switch —— 遍历数量为 0
     *      原因：dump 里的 class 是 accessibility 映射，
     *      真实类名是 VivoSuperQSFocusModeViewImpl 之类，不是 Switch。
     *
     *   ② 按几何（左列 + 底边最大）—— 选中了 VivoGlobalHotAreaLayout
     *      底边 1812（全局热区层），比真正的磁贴 1724 多 88px，
     *      导致滑条被放大到 1.185 倍冲出卡片。
     *
     *   ③ ✅ 按 content-desc 精确匹配「睡眠」
     *      dump 实测：cls=android.widget.Switch cd=睡眠
     *                  bounds=[152,1476][680,1724]
     *      这是我们**唯一能稳定区分「睡眠」和别的磁贴**的信息，
     *      因为左列还有专注模式、振动/静音等磁贴，几何上无法区分。
     *
     *   ⚠ 中文常量风险：源码是 UTF-8，javac 用 -encoding UTF-8 编译，
     *     dex 里是 UTF-16 字符串，运行时能正确比较。已确认编译链路 OK。
     *     若换语言（英文系统），desc 会变 —— 见下方多语言兜底。
     * ══════════════════════════════════════════════════════════════
     */
    /** 滑条基准缩放值（1.0 = 未放大）。 */
    private static final float SLIDER_SCALE_NONE = 1.0f;

    /**
     * 把两条主面板滑条的 scale 复位到 1.0。
     *
     * 二级菜单打开时调用：主面板的滑条此时不该再被缩放，
     * 之前算出来的 scale 必须撤掉，否则会停留在放大状态。
     */
    /**
     * 抵消滑条缩放对子图标的影响。
     *
     * 父级 bar 以 (W/2, H/2) 为轴放大 s 倍后，子 View 中心相对父级的
     * 偏移会被放大：newOffset = oldOffset * s。
     * 要让图标视觉位置不变，需要：
     *   icon.scale = 1/s           （抵消尺寸）
     *   icon.translationY = -offsetY * (s-1)   （抵消位置漂移）
     * 其中 offsetY = icon中心Y - bar中心Y。
     */
    private static void counterScaleIcon(View bar, float s, int barH) {
        try {
            String[] iconIds = {"vivo_volume_slider_icon", "vivo_brightness_slider_icon"};
            for (String id : iconIds) {
                View icon = findByIdName(bar, id, 0);
                if (icon == null) continue;

                icon.setPivotX(icon.getWidth() / 2f);
                icon.setPivotY(icon.getHeight() / 2f);

                float inv = 1f / s;
                if (Math.abs(icon.getScaleX() - inv) > 0.0005f) icon.setScaleX(inv);
                if (Math.abs(icon.getScaleY() - inv) > 0.0005f) icon.setScaleY(inv);

                // ══════════════════════════════════════════════════════
                // 位置补偿：让图标回到「视觉合理的位置」
                // ══════════════════════════════════════════════════════
                //  实测（2026-12-07 dump）：
                //    滑条  y=1148..1708 (h=560)
                //    图标  y=1542..1662 (h=120)  ← 原本就贴在底部
                //
                //  滑条以中心为轴放大后，底边向下延伸，图标被推到更靠下，
                //  视觉上「沉到底部」，很突兀。
                //
                //  用户要求：图标要跟着滑条一起「平衡」地变化。
                //  → 把图标放到滑条的**视觉中心**（不发散、不贴边）
                // ══════════════════════════════════════════════════════
                int iconTop = icon.getTop();
                int iconH = icon.getHeight();
                if (iconH <= 0) continue;

                // 目标：图标中心 = 滑条中心
                int barCenterY = barH / 2;
                int iconCenterY = iconTop + iconH / 2;
                float dy = barCenterY - iconCenterY;
                // 父级缩放会把子级的位移按 s 放大，所以这里除以 s 预补偿
                float ty = dy / s;
                if (Math.abs(icon.getTranslationY() - ty) > 0.5f) {
                    icon.setTranslationY(ty);
                }
                CcGroupExpand.debugMarkStatic("slider-icon-counter-" + (int)(inv*1000));
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * 把音量图标对齐到亮度图标的同一基准。
     *
     * ══════════════════════════════════════════════════════════════
     * 实测差异（2026-12-07 dump）
     * ══════════════════════════════════════════════════════════════
     *  亮度滑条 y=1148..1708
     *    └─ 轨道 View        y=1508..1708 h=200
     *        └─ Switch(图标) y=1578..1698 h=120   中心 1638
     *
     *  音量滑条 y=1148..1708
     *    ├─ 填充 View         y=1683..1708 h=25    （音量小时很矮）
     *    └─ vivo_volume_slider_icon y=1542..1662 h=120  中心 1602
     *
     *  → 音量图标比亮度图标**高 36px**，视觉上「偏上」。
     *    这是 vivo 原生布局差异：音量图标锚定在填充区上方，
     *    而亮度图标锚定在固定轨道里。
     *
     *  修法：把音量图标 translationY 下移，对齐到亮度图标的中心。
     * ══════════════════════════════════════════════════════════════
     */
    /**
     * 用几何找亮度滑条的图标（那个 120 高的 Switch）。
     *
     * 判据：
     *   · 是 android.widget.Switch
     *   · 高度在 110~130 之间（实测 120）
     *   · 中心 x 在屏幕左半（亮度条在左，音量条在右）
     *   · 中心 y 在滑条区域（1100~1750）
     */
    private static View findBrightSliderIconByGeometry(View v, int depth) {
        if (v == null || depth > 14) return null;
        if (v instanceof android.widget.Switch) {
            int[] loc = new int[2];
            v.getLocationOnScreen(loc);
            int w = v.getWidth();
            int h = v.getHeight();
            int cx = loc[0] + w / 2;
            int cy = loc[1] + h / 2;
            if (h >= 100 && h <= 140 && cy > 1100 && cy < 1780 && cx < 720) {
                return v;
            }
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                View r = findBrightSliderIconByGeometry(g.getChildAt(i), depth + 1);
                if (r != null) return r;
            }
        }
        return null;
    }

    /**
     * 全树找「亮度滑条里的图标」—— 即 content-desc 含「亮度」的 Switch。
     * 优先匹配「自动亮度」，否则任何含「亮度」的。
     */
    private static View findSliderIconByDesc(View v, int depth, int pass) {
        if (v == null || depth > 12) return null;
        if (v instanceof android.widget.Switch) {
            CharSequence cd = null;
            try {
                cd = v.getContentDescription();
            } catch (Throwable ignored) {
            }
            if (cd != null) {
                String t = cd.toString();
                if (pass == 0 && t.contains("自动亮度")) return v;
                if (pass == 1 && t.contains("亮度")) return v;
            }
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                View r = findSliderIconByDesc(g.getChildAt(i), depth + 1, pass);
                if (r != null) return r;
            }
        }
        return null;
    }

    /** 递归找第一个 Switch（亮度滑条里的图标就是它）。 */
    private static View findSwitchDeep(View v, int depth) {
        if (v == null || depth > 4) return null;
        if (v instanceof android.widget.Switch) return v;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                View r = findSwitchDeep(g.getChildAt(i), depth + 1);
                if (r != null) return r;
            }
        }
        return null;
    }

    private static void alignVolumeIconToBrightness(View root) {
        try {
            View volIcon = findByIdName(root, "vivo_volume_slider_icon", 0);
            View volBar = findByIdName(root, "vivo_volume_slider_summary", 0);
            if (volIcon == null || volBar == null) return;

            int[] vb2 = new int[2];
            volBar.getLocationOnScreen(vb2);
            int volBarTop = vb2[1];
            int volBarH = volBar.getHeight();
            int volIconH = volIcon.getHeight();
            if (volBarH <= 0 || volIconH <= 0) return;

            // 亮度图标中心占滑条高度的比例：实测 (1632-1148)/560 = 0.864
            int targetCenter = volBarTop + Math.round(volBarH * 0.864f);
            int[] vb = new int[2];
            volIcon.getLocationOnScreen(vb);
            int curCenter = vb[1] + volIconH / 2;

            float dy = targetCenter - curCenter;
            if (Math.abs(dy) <= 2f) {
                if (Math.abs(volIcon.getTranslationY()) > 0.5f) volIcon.setTranslationY(0f);
                return;
            }
            if (Math.abs(volIcon.getTranslationY() - dy) > 1f) {
                volIcon.setTranslationY(dy);
                CcGroupExpand.debugMarkStatic("vol-icon-align-" + (int) dy);
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * 亮度条独占显示时，把它居中。
     *
     * ══════════════════════════════════════════════════════════════
     * 实测（2026-12-07 dump / 截图）
     * ══════════════════════════════════════════════════════════════
     *  主面板（正常）：
     *    亮度条  x=760..984   中心 872   ← 左列，正常
     *    音量条  x=1064..1288 中心 1176  ← 右列，正常
     *
     *  亮度条独占形态（滑动亮度条后控制中心收起）：
     *    只剩亮度条，**仍在 x=760..984** → 中心 872，
     *    而屏幕中心是 720 → 视觉上明显偏右 152px。
     *
     * 判据：音量条不可见 = 亮度条独占。
     * 处置：把亮度条左移 (中心 - 屏幕中心)，使其居中。
     * ══════════════════════════════════════════════════════════════
     */
    /**
     * 把两条滑条的实时几何写到 /sdcard/slider_geom.txt。
     * 只在不同时才写，避免刷盘。
     */
    private static String sLastGeom;
    private static boolean sSoloShifted;

    private static void dumpSliderGeom(View root) {
        try {
            View b = findByIdName(root, "vivo_brightness_slider_summary", 0);
            View v = findByIdName(root, "vivo_volume_slider_summary", 0);
            if (b == null) return;
            int[] bl = new int[2];
            b.getLocationOnScreen(bl);
            String s = "bright x=" + bl[0] + " w=" + b.getWidth() + " tx=" + b.getTranslationX()
                    + " y=" + bl[1] + " h=" + b.getHeight()
                    + " vis=" + b.getVisibility() + " a=" + b.getAlpha();
            if (v != null) {
                int[] vl = new int[2];
                v.getLocationOnScreen(vl);
                s += "\nvol    x=" + vl[0] + " w=" + v.getWidth() + " tx=" + v.getTranslationX()
                        + " y=" + vl[1] + " vis=" + v.getVisibility() + " a=" + v.getAlpha()
                        + " shown=" + v.isShown();
            } else {
                s += "\nvol    NULL";
            }
            if (s.equals(sLastGeom)) return;
            sLastGeom = s;
            CcGroupExpand.writeFileStatic("/sdcard/slider_geom.txt", s + "\n");
        } catch (Throwable ignored) {
        }
    }

    /**
     * 独立形态（滑动亮度条后只剩亮度条）时，亮度条比一级滑条右偏约 14px。
     *
     * 实测（2026-12-07，用户截图 1380 宽 → 换算 1440）：
     *   一级滑条（主面板）        中心 872（设备 dump: 760..984）
     *   独立形态亮度条            中心 886
     *   → 右偏 14px
     *
     * 原因推断：独立形态下布局重建，centerOverflow 的 12.5px 左移
     *   没有完整生效（只差一部分），所以这里补足 14px。
     *
     * 判据：音量条不可见 = 亮度条独占。
     */

    /**
     * 独立形态的亮度条是 **qs_brightness_mirror**（镜像控件），
     * 它不跟随控制中心整体的 12.5px 左移。
     *
     * ══════════════════════════════════════════════════════════════
     * 实测（2026-12-07 uiautomator dump，独立形态保持时）
     * ══════════════════════════════════════════════════════════════
     *   主面板   vivo_brightness_slider_summary  x=748 w=249 中心 872.5
     *   独立形态 qs_brightness_mirror          x=751 w=269 中心 885.5
     *
     *  vivo 原生两者本来就差 13px。
     *  而我们对主面板施加了 -12.5px（centerOverflow），
     *  mirror 是**独立的另一个 View**，没被 centerOverflow 覆盖到，
     *  于是视觉差变成 13 + 12.5 = 25.5px → 用户看到的「滑动瞬间右移」。
     *
     *  → 给 mirror 同样施加 -12.5px，让两者重新对齐。
     * ══════════════════════════════════════════════════════════════
     */
    private static void shiftBrightnessMirror(View root) {
        try {
            View m = findByIdName(root, "qs_brightness_mirror", 0);
            if (m == null) return;
            // 2026-12-27 修正：旧值硬编码 -12.5 导致镜像中心左移 12.5px。
            // 实测主面板亮度条 x=748..994（中心 871），镜像不加偏移时中心也是 871，
            // 是 -12.5 把它推到了 727..990（中心 858.5）。
            // 改为按主面板亮度条的实际屏幕中心动态对齐：幂等（基于当前屏幕坐标反推），
            // 不干扰纵向拖动/缩放动画，宽度或间距调整时也自动跟随。
            float want = 0f;
            View main = findByIdName(root, "vivo_brightness_slider_summary", 0);
            if (main != null && main.getWidth() > 0) {
                int[] ml = new int[2], mm = new int[2];
                main.getLocationOnScreen(ml);
                m.getLocationOnScreen(mm);
                float mainCenter = ml[0] + main.getWidth() / 2f;
                float mirrorCenter = mm[0] + m.getWidth() / 2f;
                want = m.getTranslationX() + (mainCenter - mirrorCenter);
            }
            if (Math.abs(m.getTranslationX() - want) > 0.5f) {
                m.setTranslationX(want);
                
            }
        } catch (Throwable ignored) {
        }
    }

    private static void resetSliderScale(View root) {
        try {
            String[] ids = {"vivo_brightness_slider_summary", "vivo_volume_slider_summary"};
            for (String id : ids) {
                View bar = findByIdName(root, id, 0);
                if (bar == null) continue;
                if (Math.abs(bar.getScaleX() - SLIDER_SCALE_NONE) > 0.0005f) {
                    bar.setScaleX(SLIDER_SCALE_NONE);
                    CcGroupExpand.debugMarkStatic("slider-scale-reset");
                }
                if (Math.abs(bar.getScaleY() - SLIDER_SCALE_NONE) > 0.0005f) {
                    bar.setScaleY(SLIDER_SCALE_NONE);
                }
                // 子图标同步复位
                for (String iid : new String[]{"vivo_volume_slider_icon", "vivo_brightness_slider_icon"}) {
                    View icon = findByIdName(root, iid, 0);
                    if (icon == null) continue;
                    if (Math.abs(icon.getScaleX() - 1f) > 0.0005f) icon.setScaleX(1f);
                    if (Math.abs(icon.getScaleY() - 1f) > 0.0005f) icon.setScaleY(1f);
                    if (Math.abs(icon.getTranslationY()) > 0.5f) icon.setTranslationY(0f);
                }
            }
        } catch (Throwable t) {
            notePrivacyError("reset-slider-scale", t);
        }
    }

    private static int findSleepTileBottom(View root) {
        try {
            View bar = findByIdName(root, "vivo_brightness_slider_summary", 0);
            if (bar == null) return -1;
            int[] b = new int[2];
            bar.getLocationOnScreen(b);
            int barLeft = b[0];
            if (barLeft <= 0) return -1;

            int[] best = new int[]{-1};

            // ① 优先：content-desc 精确匹配「睡眠」（多语言都覆盖）
            String[] names = {"睡眠", "Sleep", "スリープ", "수면"};
            for (String n : names) {
                View t = findByDesc(root, n, 0);
                if (t != null && t.getWidth() > 0 && t.getHeight() > 0) {
                    int[] loc = new int[2];
                    t.getLocationOnScreen(loc);
                    best[0] = loc[1] + t.getHeight();
                    break;
                }
            }
            if (best[0] > 0) return best[0];

            // ② 兜底：几何 —— 取左列底边最接近「滑条底边 - 16」的磁贴
            int[] b2 = new int[2];
            bar.getLocationOnScreen(b2);
            int barBottom = b2[1] + bar.getHeight();
            scanLeftColumn(root, barLeft, barBottom, best, 0);
            return best[0];
        } catch (Throwable t) {
            notePrivacyError("find-sleep-tile", t);
        }
        return -1;
    }

    /**
     * 几何兜底：左列、高度是 2x1 磁贴量级、底边最接近滑条底边。
     *
     * 排除项：
     *   · 高度过小（图标、文字）
     *   · 高度过大（整行容器 GridItemContainer，高 328）
     *   · 宽度过小（图标 168、按钮 312）
     */
    private static void scanLeftColumn(View v, int barLeft, int barBottom,
                                       int[] best, int depth) {
        if (v == null || depth > 50) return;
        int w = v.getWidth();
        int h = v.getHeight();
        if (w > 0 && h > 0) {
            int[] loc = new int[2];
            v.getLocationOnScreen(loc);
            int right = loc[0] + w;
            int bottom = loc[1] + h;
            // 2x1 磁贴：宽度约 500、高度约 248
            if (right <= barLeft && w >= 400 && w <= 600
                    && h >= 200 && h <= 300
                    && Math.abs(bottom - barBottom) <= 100
                    && bottom > best[0]) {
                best[0] = bottom;
            }
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                scanLeftColumn(g.getChildAt(i), barLeft, barBottom, best, depth + 1);
            }
        }
    }

    /** 取 id 的资源短名（用于判断是不是目标容器）。 */
    private static String idShort(View v) {
        int id = v.getId();
        if (id == View.NO_ID) return "";
        try {
            String n = v.getResources().getResourceName(id);
            if (n == null) return "";
            int s = n.indexOf('/');
            return s >= 0 ? n.substring(s + 1) : n;
        } catch (Throwable t) {
            return "";
        }
    }

    /**
     * 隐私提示与状态栏之间的间距（dp）。
     *
     * 0 = 紧贴状态栏上沿。之前 8dp 时 wantY=56，用户反馈「太靠上」；
     * 缩到 0 后 wantY 会贴住状态栏顶部，视觉上在状态栏正上方而不悬空。
     */
    private static final int PRIVACY_GAP_DP = 0;

    /** 按钮尺寸保持方形，别被撑变形。 */
    /**
     * 按钮随面板展开进度渐显 —— 和 vivo 其他组件一样，不是一上来就全亮。
     *
     * ══════════════════════════════════════════════════════════════
     * 为什么要这样做
     * ══════════════════════════════════════════════════════════════
     *  用户反馈（2026-12-07）：「顶部按钮没有跟其他组件一样到合适距离才
     *  渐显，而是一开始就出现，很突兀」。
     *
     *  原因：之前为了防按钮消失，无条件 `setAlpha(1f)`，副作用就是
     *  面板刚下拉一点点按钮就全亮了。
     *
     * ── 展开进度怎么取 ────────────────────────────────────────
     *  复用 shiftStatusIcons 里验证过的量：
     *    first_line_qs_status_icon.getAlpha()
     *  vivo 让状态栏随展开渐显（alpha 0→1），它是最可靠的进度源。
     *
     * ── 曲线 ──────────────────────────────────────────────────
     *  按钮比状态栏晚一点出现、上升更快（避免和状态栏抢视线）：
     *    progress <= 0.35  → alpha 0（完全隐藏）
     *    progress 0.35~0.75 → 线性 0→1
     *    progress > 0.75   → 1
     * ══════════════════════════════════════════════════════════════
     */
    private static void applyButtonReveal(View setting, View edit, View root) {
        try {
            // 取展开进度（缓存引用，避免每帧全树搜索）
            if (sBtnProgressRow == null || !sBtnProgressRow.isAttachedToWindow()) {
                sBtnProgressRow = findByIdName(root, "first_line_qs_status_icon", 0);
            }
            float p = 1f;
            if (sBtnProgressRow != null) {
                p = sBtnProgressRow.isShown() ? sBtnProgressRow.getAlpha() : 0f;
            }
            if (p < 0f) p = 0f;
            if (p > 1f) p = 1f;

            float a;
            if (p <= 0.35f) {
                a = 0f;
            } else if (p >= 0.75f) {
                a = 1f;
            } else {
                a = (p - 0.35f) / 0.40f;
            }

            // 诊断：记录进度变化轨迹（只在变化明显时写，避免刷盘）
            if (Math.abs(p - sBtnLastP) > 0.15f) {
                sBtnLastP = p;
                
            }

            // 只有偏差超过 0.02 才写，避免每帧反复 setAlpha 触发重绘
            if (Math.abs(setting.getAlpha() - a) > 0.02f) setting.setAlpha(a);
            if (Math.abs(edit.getAlpha() - a) > 0.02f) edit.setAlpha(a);
        } catch (Throwable ignored) {
        }
    }

    private static float sBtnLastP = -1f;

    /** 展开进度来源（缓存）。 */
    private static View sBtnProgressRow;

    private static View sBtnGuardRoot;
    private static int sBtnGuardW = -1, sBtnGuardH = -1;
    private static boolean sBtnGuardSettled;

    /**
     * 按钮守卫：每次绘制前核对「可见 + 对齐」，只做常量比较。
     *
     * vivo 会重置 alpha / translationX，用户遇到过按钮消失。
     * 这里每帧只读 4 个值 + 最多 2 次写入，零搜索。
     */
    private static void guardButtons(View setting, View edit) {
        try {
            // ① 渐显（跟随面板展开进度，和其他组件一致）
            if (sBtnGuardRoot != null) {
                applyButtonReveal(setting, edit, sBtnGuardRoot);
            }
            // ═══ 需求③（2026-12-28）：横屏隐藏设置/编辑，让 vivo 原生 GONE 生效 ═══
            // vivo 原生 VivoSuperQSHeader.updateHeaderResources(false) 横屏已把两个按钮 GONE，
            // 但模块此前每帧强制 VISIBLE 覆盖了它。横屏时改为强制 GONE，竖屏保持原有逻辑。
            if (!isPortrait(setting)) {
                if (setting.getVisibility() != View.GONE) setting.setVisibility(View.GONE);
                if (edit.getVisibility() != View.GONE) edit.setVisibility(View.GONE);
                return;
            }
            if (setting.getVisibility() != View.VISIBLE) setting.setVisibility(View.VISIBLE);
            if (edit.getVisibility() != View.VISIBLE) edit.setVisibility(View.VISIBLE);

            // ② 对齐（目标值缓存，避免每帧算）
            //
            // ⚠ 性能：getLocationOnScreen 会向上遍历父链，每帧调两次
            //   在快速滚动时是浪费。所以用「布局版本号」节流：
            //   只有 root 的布局发生过变化（尺寸变过）才重新核对。
            if (sTileEdges != null && sTileEdgesRoot != null
                    && sBtnGuardRoot != null) {
                int curW = sBtnGuardRoot.getWidth();
                int curH = sBtnGuardRoot.getHeight();
                boolean layoutChanged = (curW != sBtnGuardW || curH != sBtnGuardH);
                if (!layoutChanged && sBtnGuardSettled) return;
                sBtnGuardW = curW;
                sBtnGuardH = curH;

                int targetLeft = sTileEdges[0];
                int targetRight = sTileEdges[1];
                int[] loc = new int[2];
                boolean ok = true;

                setting.getLocationOnScreen(loc);
                float dS = targetLeft - loc[0];
                if (Math.abs(dS) > 0.5f) {
                    setting.setTranslationX(setting.getTranslationX() + dS);
                    ok = false;
                }

                edit.getLocationOnScreen(loc);
                float dE = targetRight - (loc[0] + edit.getWidth());
                if (Math.abs(dE) > 0.5f) {
                    edit.setTranslationX(edit.getTranslationX() + dE);
                    ok = false;
                }
                sBtnGuardSettled = ok;
            }
        } catch (Throwable ignored) {
        }
    }

    private static void normalizeButton(View v) {
        try {
            ViewGroup.LayoutParams lp = v.getLayoutParams();
            if (lp instanceof LinearLayout.LayoutParams) {
                LinearLayout.LayoutParams llp = (LinearLayout.LayoutParams) lp;
                int size = llp.width > 0 ? llp.width : v.getWidth();
                if (size > 0 && (llp.width != size || llp.height != size
                        || llp.weight != 0f)) {
                    llp.width = size;
                    llp.height = size;
                    llp.weight = 0f;
                    v.setLayoutParams(llp);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /** 固定尺寸的 LayoutParams（宽高相等，方形，weight 0）。 */
    private static ViewGroup.LayoutParams fixedSize(View v) {
        ViewGroup.LayoutParams lp = v.getLayoutParams();
        // 取尺寸优先级：LayoutParams 里已写死的 width > 实测宽度 > 标准值 112。
        // ⚠ 原来只看 getWidth()，如果 View 刚被从 GONE 恢复、本帧还没测量，
        //   会拿到 0 然后退化成 112 —— 一旦真实尺寸不是 112 就会错位。
        int size = 0;
        if (lp != null && lp.width > 0) size = lp.width;
        if (size < 80 && v.getWidth() >= 80) size = v.getWidth();
        if (size < 80) size = 112;      // 都没有，用实测标准尺寸
        if (lp instanceof LinearLayout.LayoutParams) {
            LinearLayout.LayoutParams llp = (LinearLayout.LayoutParams) lp;
            llp.width = size;
            llp.height = size;
            llp.weight = 0f;
        }
        return lp;
    }

    /**
     * 在 setting 与 edit 之间插入一个 weight=1 的透明间隔，把它们推到左右两端。
     *
     * ══════════════════════════════════════════════════════════════
     * 为什么必须自愈（而不是「有就跳过」）
     * ══════════════════════════════════════════════════════════════
     *   vivo 每次展开都会重排 header。若上次留下了两个 spacer，
     *   单纯 `hasSpacer → return` 会把损坏状态**永久保留**：
     *     两个 width=0/weight=1 的间隔把剩余宽度劈成两半，
     *     setting 被顶到中间（用户：「设置跑到摄像头右边一点」），
     *     edit 被挤到容器可分配宽度之外（用户：「编辑直接不见了」）。
     *
     *   所以每次都先清掉多余/错位的 spacer，再确保恰好一个、且位置正确。
     *   本方法幂等，可以任意次调用。
     */
    private static void ensureSpacer(ViewGroup container, View setting, View edit) {
        try {
            if (container == null || setting == null || edit == null) return;

            // ══════════════════════════════════════════════════════════
            // ⚠⚠ 已经正确就**什么都不做**（2026-12-07 alpha-trace 实证）
            // ══════════════════════════════════════════════════════════
            //  旧写法每次都 removeView 旧 spacer 再 addView 新的。
            //  而 remove/add 子 View 会让 vive 的 AnimatableProperty
            //  系统**重新绑定动画属性** → 额外再播一遍 header 淡入
            //  （trace 里看到的成对冲突：1.0000 / 0.9288 / 1.0000 …）。
            //
            //  实测：延迟改 400ms / 1500ms 都一样，说明不是时机问题，
            //  而是每次 apply 都重建 spacer 这个动作本身。
            //
            //  现在：先扫一遍，若已存在**恰好一个**且在正确位置，直接返回。
            // ══════════════════════════════════════════════════════════
            int iSet0 = indexOfChild(container, setting);
            int iEdit0 = indexOfChild(container, edit);
            java.util.List<View> existing = new java.util.ArrayList<>();
            for (int i = 0; i < container.getChildCount(); i++) {
                View c = container.getChildAt(i);
                if (SPACER_TAG.equals(c.getTag())) existing.add(c);
            }
            if (existing.size() == 1) {
                int sIdx = container.indexOfChild(existing.get(0));
                // 期望位置：setting 和 edit 之间
                if (iSet0 >= 0 && iEdit0 >= 0
                        && sIdx == Math.min(iSet0, iEdit0) + 1) {
                    return;   // 已正确，绝不重建
                }
            }

            // 需要重建：先清掉所有旧 spacer
            for (View c : existing) container.removeView(c);
            if (!existing.isEmpty()) {
                CcGroupExpand.debugMarkStatic("spacer-purged-" + existing.size());
            }

            // ── 2) 重新插一个，紧跟在 setting 之后（即两按钮之间）
            int iSet = indexOfChild(container, setting);
            int iEdit = indexOfChild(container, edit);
            if (iSet < 0) {
                // setting 不在这个容器里，说明结构变了，不硬插
                CcGroupExpand.debugMarkStatic("spacer-no-setting");
                return;
            }
            // 目标插入位置：setting 之后。若 edit 本来就在 setting 之后，
            // 插在两者之间；否则插在 setting 之后即可（容器顺序由 vivo 决定）。
            int insertAt = iSet + 1;
            if (iEdit >= 0 && iEdit < insertAt) insertAt = iEdit + 1;

            View spacer = new View(container.getContext());
            spacer.setTag(SPACER_TAG);
            spacer.setImportantForAccessibility(
                    View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            spacer.setFocusable(false);
            spacer.setClickable(false);
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(0, 1, 1f);
            container.addView(spacer, insertAt, slp);
            CcGroupExpand.debugMarkStatic("spacer-ok-" + insertAt);
        } catch (Throwable t) {
            notePrivacyError("spacer", t);
        }
    }

    private static boolean hasSpacer(ViewGroup container) {
        for (int i = 0; i < container.getChildCount(); i++) {
            if (SPACER_TAG.equals(container.getChildAt(i).getTag())) return true;
        }
        return false;
    }

    private static int indexOfChild(ViewGroup container, View child) {
        for (int i = 0; i < container.getChildCount(); i++) {
            if (container.getChildAt(i) == child) return i;
        }
        return -1;
    }

    // ---------------------------------------------------------------- 查找

    static View findByIdName(View v, String idName, int depth) {
        if (v == null || depth > 40) return null;
        int id = v.getId();
        if (id != View.NO_ID) {
            try {
                String name = v.getResources().getResourceName(id);
                if (name != null) {
                    int slash = name.indexOf('/');
                    String shortName = slash >= 0 ? name.substring(slash + 1) : name;
                    if (idName.equals(shortName)) return v;
                }
            } catch (Throwable ignored) {
            }
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                View r = findByIdName(g.getChildAt(i), idName, depth + 1);
                if (r != null) return r;
            }
        }
        return null;
    }
}

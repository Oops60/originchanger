package com.vivo.batteryhollow;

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
    private static final int STATUS_SHIFT_DP = 42;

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
    static void apply(final View anyViewInPanel) {
        if (anyViewInPanel == null) return;
        try {
            View root = anyViewInPanel;
            while (root.getParent() instanceof View) {
                root = (View) root.getParent();
            }
            final View rootRef = root;
            // 布局可能还没稳定，推迟到下一帧；失败再重试一次
            root.post(new Runnable() {
                public void run() {
                    if (!tryApply(rootRef, 0)) {
                        rootRef.postDelayed(new Runnable() {
                            public void run() { tryApply(rootRef, 1); }
                        }, 300L);
                    }
                }
            });
        } catch (Throwable t) {
            CcGroupExpand.debugMarkStatic("topbar-apply-fail");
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

            // ── 3.2) 强制恢复按钮不透明度
            //   ⚠ 实测（/sdcard/btn_state.txt）：vivo 会把 setting 的 alpha 设成 0，
            //     导致「设置图标不见了」。这不是位移问题，是透明度问题。
            //     我们不碰它的可见性逻辑，只把被清零的 alpha 拉回 1。
            if (setting.getAlpha() < 0.99f) setting.setAlpha(1f);
            if (edit.getAlpha() < 0.99f) edit.setAlpha(1f);

            // ── 3.3) 用 translation 精确对齐到下方卡片的左右边缘
            //   目标（用户要求）：设置左边缘 = 卡片左边缘；
            //                   编辑右边缘 = 卡片右边缘。
            //   实测卡片 112..1328（rv_first_container 边界），
            //   而按钮容器被 vivo 固定在 1004..1288，所以必须靠 translation 摆。
            alignButtonsToCards(setting, edit, root);
            // 现在按钮已被 spacer 分到容器两端（208 / 208），
            // 但容器本身在 152，比磁贴边缘 139 还大 13px 的留白。
            // alignButtonsToCards 会把它们平移到磁贴边缘（139/140）。

            // ⚠ 对齐必须持续校正，不能只做一次：
            //   tryApply 可能发生在面板展开动画的中间态（实测 header top=-120），
            //   那时 getLocationOnScreen 是错乱值，算出的修正会把按钮推飞。
            //   这里挂 OnPreDraw 逐帧做幂等校正 —— 动画结束后自然收敛到正确位置，
            //   期间受上面的三重保护约束，不会越界。
            if (sAlignPredrawRoot != root) {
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
                                // ⚠ 按钮可能被 vivo 重建（同 id 新实例、甚至已脱离树）。
                                //   此时旧引用对齐的是「已经不显示的 View」，实际按钮没人管。
                                //   检测到脱离就清掉去重标记，让下一轮 tryApply 重新挂载。
                                if (!s.isAttachedToWindow() || !e.isAttachedToWindow()) {
                                    sAlignPredrawRoot = null;
                                    sTileEdges = null;
                                    return true;
                                }
                                // 只在面板完全展开、尺寸正常时校正
                                if (s.getWidth() > 0 && s.isShown()) {
                                    alignButtonsToCards(s, e, r);
                                }
                                return true;
                            }
                        });
                CcGroupExpand.debugMarkStatic("align-predraw");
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

            // ── 4) 在 setting 与 edit 之间插 spacer，把 edit 顶到最右
            if (!(actions instanceof ViewGroup)) return false;
            ViewGroup container = (ViewGroup) actions;
            if (!hasSpacer(container)) {
                View spacer = new View(actions.getContext());
                spacer.setTag(SPACER_TAG);
                spacer.setImportantForAccessibility(
                        View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                LinearLayout.LayoutParams slp =
                        new LinearLayout.LayoutParams(0, 1, 1f);
                int idx = indexOfChild(container, setting) + 1;
                container.addView(spacer, idx, slp);
                CcGroupExpand.debugMarkStatic("topbar-spacer-added-" + idx);
            }

            CcGroupExpand.debugMarkStatic("topbar-applied");

            // ── 5) 顶部状态栏图标组下移，给按钮腾位置
            shiftStatusIcons(root);

            // ── 6) 隐私/前台服务提示：移到状态栏上方并水平居中
            centerPrivacyNotice(root);

            // ── 6.5) 上半部分「左不动右扩」造成的 25px 溢出，均分到左右
            if (ENABLE_OVERFLOW_FIX) {
                centerOverflow(root);
            }

            // ── 7) 亮度/音量滑条：底边对齐「睡眠」2x1 组件的底边
            // ── 7) 亮度/音量滑条：底边对齐「睡眠」2x1 组件的底边
            //   ⚠ 必须持续校正：vivo 在 onLayout 里会把高度改回去
            //     （实测标记 slider-grow-576 已写入，但界面仍 560），
            //     只做一次等于白做。挂 PreDraw 逐帧幂等修正。
            if (ENABLE_SLIDER_ALIGN) {
                alignSliderBottom(root);
                if (sSliderPredrawRoot != root) {
                    sSliderPredrawRoot = root;
                    final java.lang.ref.WeakReference<View> wr =
                            new java.lang.ref.WeakReference<>(root);
                    root.getViewTreeObserver().addOnPreDrawListener(
                            new android.view.ViewTreeObserver.OnPreDrawListener() {
                                public boolean onPreDraw() {
                                    View r = wr.get();
                                    if (r != null) alignSliderBottom(r);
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

            // ⚠ 用 OnPreDraw 而不是 Choreographer：FrameCallback 在绘制**之后**跑，
            //   会先画在原位再飞上去（用户反馈的闪一下）。PreDraw 在绘制**前**跑，
            //   改完才画，看不到中间态。
            //   而且这里只做「已经缓存好的数值比较」，没有树遍历。
            if (sPredraw != null) {
                try {
                    root.getViewTreeObserver().removeOnPreDrawListener(sPredraw);
                } catch (Throwable ignored) {
                }
                sPredraw = null;
            }
            sPredraw = new android.view.ViewTreeObserver.OnPreDrawListener() {
                public boolean onPreDraw() {
                    // 只在提示可见时才计算，不可见直接放行（零成本）
                    if (chipRef.getWidth() > 0 && chipRef.getAlpha() > 0.01f) {
                        applyPrivacyShift(chipRef, rootRef);
                    }
                    return true;
                }
            };
            root.getViewTreeObserver().addOnPreDrawListener(sPredraw);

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

            int w = chip.getWidth();
            int h = chip.getHeight();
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

            // ⚠ 闭环逼近：只算当前实际误差，100% 加到 translation 上。
            //   不做任何「基准位置」推算 —— 2026-12-06 实证过那是循环依赖
            //   （baseContentLeft 依赖 contentLeft，contentLeft 又依赖 translation），
            //   每帧算出的目标值都不同，永远收敛不了，表现为「越跑越偏左」。
            //   增量修正天然单调收敛：vivo 当帧改回去，下一帧再补。
            float errX = wantX - chipLeft;
            float errY = wantY - chipLoc[1];
            if (Math.abs(errX) < 1f && Math.abs(errY) < 1f) return;

            chip.setTranslationX(chip.getTranslationX() + errX);
            chip.setTranslationY(chip.getTranslationY() + errY);
        } catch (Throwable t) {
            notePrivacyError("apply", t);
        }
    }

    private static boolean sPrivacyMeasured;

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

    /** 已挂对齐 preDraw 的 root（按实例去重）。 */
    private static View sAlignPredrawRoot;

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
            if (!isPortrait(root)) return;
            int screenW = root.getWidth() > 0 ? root.getWidth() : 1440;

            // 磁贴区左右边缘：优先用缓存
            if (sTileEdges == null || sTileEdgesRoot != root) {
                int[] e = measureTileEdges(root);
                if (e == null) return;
                sTileEdges = e;
                sTileEdgesRoot = root;
            }
            int targetLeft = sTileEdges[0];
            int targetRight = sTileEdges[1];
            CcGroupExpand.writeFileStatic("/sdcard/edge_dbg.txt",
                    "targetLeft=" + targetLeft
                    + "\ntargetRight=" + targetRight
                    + "\nsettingX=" + s0x(setting)
                    + "\neditRightX=" + (s0x(edit) + edit.getWidth())
                    + "\nsettingTx=" + setting.getTranslationX()
                    + "\neditTx=" + edit.getTranslationX());

            // 设置：左边缘对齐磁贴左边缘（增量修正，幂等）
            int[] s = new int[2];
            setting.getLocationOnScreen(s);
            float dS = targetLeft - s[0];
            if (Math.abs(dS) > 0.5f && Math.abs(dS) < screenW) {
                float nx = setting.getTranslationX() + dS;
                if (Math.abs(nx) < screenW) setting.setTranslationX(nx);
            }

            // 编辑：右边缘对齐磁贴右边缘
            int[] e2 = new int[2];
            edit.getLocationOnScreen(e2);
            float dE = targetRight - (e2[0] + edit.getWidth());
            if (Math.abs(dE) > 0.5f && Math.abs(dE) < screenW) {
                float nx = edit.getTranslationX() + dE;
                if (Math.abs(nx) < screenW) edit.setTranslationX(nx);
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
                if (pw > 0 && cw > pw + 1 && !isOverflowFixed(ch)) {
                    float shift = (cw - pw) / 2f;   // 均分：左移一半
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
    private static final boolean ENABLE_SLIDER_ALIGN = true;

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

            // 第二步：对两条滑条应用**同一个** scale
            for (String id : ids) {
                View bar = findByIdName(root, id, 0);
                if (bar == null || bar.getHeight() <= 0) continue;
                bar.setPivotX(bar.getWidth() / 2f);
                bar.setPivotY(0f);
                if (Math.abs(bar.getScaleX() - scale) > 0.0005f) bar.setScaleX(scale);
                if (Math.abs(bar.getScaleY() - scale) > 0.0005f) bar.setScaleY(scale);
            }
            if (!sSliderScaled) {
                sSliderScaled = true;
                CcGroupExpand.debugMarkStatic("slider-scale-" + (int) (scale * 1000));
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
        int size = v.getWidth() > 0 ? v.getWidth() : 112;
        if (size < 80) size = 112;      // 被压扁过，回退到标准尺寸
        if (lp instanceof LinearLayout.LayoutParams) {
            LinearLayout.LayoutParams llp = (LinearLayout.LayoutParams) lp;
            llp.width = size;
            llp.height = size;
            llp.weight = 0f;
        }
        return lp;
    }

    /** 在两个按钮之间插入一个 weight=1 的透明间隔，把它们推到左右两端。 */
    private static void ensureSpacer(ViewGroup container, View setting, View edit) {
        try {
            if (container == null || hasSpacer(container)) return;
            View spacer = new View(container.getContext());
            spacer.setTag(SPACER_TAG);
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                    0, 1, 1f);
            spacer.setLayoutParams(slp);
            // 插在 setting 之后（即两个按钮之间）
            int idx = -1;
            for (int i = 0; i < container.getChildCount(); i++) {
                if (container.getChildAt(i) == setting) { idx = i; break; }
            }
            if (idx < 0) idx = 0;
            container.addView(spacer, idx + 1);
            CcGroupExpand.debugMarkStatic("overflow-spacer-added");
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







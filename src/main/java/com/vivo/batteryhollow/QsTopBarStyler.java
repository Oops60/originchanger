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

            // 布局变化时重算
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

            float want = wantPx * alpha;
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

    /** 滑条底边对齐开关。 */
    private static final boolean ENABLE_SLIDER_ALIGN = true;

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
            int targetBottom = findSleepTileBottom(root);
            if (targetBottom <= 0) return;

            String[] ids = {"vivo_brightness_slider_summary", "vivo_volume_slider_summary"};
            for (String id : ids) {
                View bar = findByIdName(root, id, 0);
                if (bar == null) continue;
                if (Math.abs(bar.getScaleY() - 1f) > 0.001f) continue;

                // ══════════════════════════════════════════════════════
                // ⚠ 不用 getLocationOnScreen 算 dy：
                //   面板动画期间它返回中间态（实测 header top=-119），
                //   导致 dy 偏大、倍率算成 1.100，底边超出组件（用户反馈）。
                //
                //   改用**原生固定几何**推算：
                //     原生滑条 顶 1148 底 1708 高 560（density=4，已验证稳定）
                //     目标底边 = 睡眠组件底边（1724）
                //     → 需要高度 1724-1148 = 576，倍率 576/560 = 1.0286
                //   顶边在 pivotY=0 时缩放不变，所以直接用 1148 做基准是安全的。
                // ══════════════════════════════════════════════════════
                final int NATIVE_TOP = 1148;
                final int NATIVE_H = 560;
                int needH = targetBottom - NATIVE_TOP;
                if (needH <= NATIVE_H) continue;          // 不需要放大

                float scale = needH / (float) NATIVE_H;
                // 超出合理区间说明目标检测有问题，留标记便于排查（不静默吞）
                if (scale <= 1.0f || scale > 1.15f) {
                    CcGroupExpand.debugMarkStatic("slider-scale-out-" + (int) (scale * 1000));
                    continue;
                }

                bar.setPivotX(bar.getWidth() / 2f);
                bar.setPivotY(0f);
                bar.setScaleX(scale);
                bar.setScaleY(scale);
                CcGroupExpand.debugMarkStatic("slider-scale-" + (int)(scale * 1000));
            }
        } catch (Throwable t) {
            notePrivacyError("align-slider", t);
        }
    }


    private static int findSleepTileBottom(View root) {
        try {
            View rv = findByIdName(root, "rv_first", 0);
            if (!(rv instanceof ViewGroup)) return -1;
            ViewGroup g = (ViewGroup) rv;

            // ⚠ 用 container 自身的左上角做**相对坐标**基准，
            //   不要拿滑条的屏幕坐标与磁贴的屏幕坐标直接比较 ——
            //   两者处于不同的坐标系（滑条在 QS 面板内、磁贴在被滚动的列表里），
            //   面板动画期间各自的偏移量不同，绝对坐标对比会误判列归属。
            int[] base = new int[2];
            g.getLocationOnScreen(base);

            // 内容区半宽作为「左列」的分界：左列磁贴的右边缘落在前半幅内
            int halfW = g.getWidth() / 2;

            int best = -1;
            for (int i = 0; i < g.getChildCount(); i++) {
                View c = g.getChildAt(i);
                if (c.getWidth() <= 0 || c.getHeight() <= 0) continue;
                int[] loc = new int[2];
                c.getLocationOnScreen(loc);

                // 相对 container 的坐标
                int relLeft = loc[0] - base[0];
                int relRight = relLeft + c.getWidth();
                int relTop = loc[1] - base[1];
                int relBottom = relTop + c.getHeight();

                // 只取左列（横向落在前半幅）
                if (relLeft < 0 || relRight > halfW) continue;
                // 只要 2x1 这种矮磁贴（排除整块大卡）
                if (relBottom > best) best = loc[1] + c.getHeight();
            }
            return best;
        } catch (Throwable ignored) {
        }
        return -1;
    }
    /** 按 content-desc 找 View（精确/包含匹配）。 */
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

    /**
     * 把「设置」「编辑」两个按钮对齐到下方卡片的左右边缘。
     *
     * ══════════════════════════════════════════════════════════════
     * 目标（用户要求）
     * ══════════════════════════════════════════════════════════════
     *   设置按钮的左边缘  == 下方卡片的左边缘
     *   编辑按钮的右边缘  == 下方卡片的右边缘
     *   （即两个按钮分列在内容区两端，与卡片同宽对齐）
     *
     * ══════════════════════════════════════════════════════════════
     * 为什么用 translation 而不是改 LayoutParams
     * ══════════════════════════════════════════════════════════════
     *   实测：qs_footer_actions_container 设了 MATCH_PARENT 仍是 284 宽，
     *   vivo 的 HoverLinearLayout 在 onLayout 里按自己的规则重排，
     *   LayoutParams 改不动。而 translation 是绘制期偏移，vivo 不碰它，
     *   最稳。（同样思路在隐私提示那边已验证有效。）
     */
    private static void alignButtonsToCards(View setting, View edit, View root) {
        try {
            // 以 rv_first_container 的左右边界为目标（这就是卡片的可视范围）
            View cards = findByIdName(root, "rv_first_container", 0);
            if (cards == null) cards = findByIdName(root, "rv_first", 0);
            if (cards == null) return;
            int[] c = new int[2];
            cards.getLocationOnScreen(c);
            int cardsLeft = c[0];
            int cardsRight = c[0] + cards.getWidth();


            // ══════════════════════════════════════════════════════════
            // ⚠ 必须用「增量」而不是「绝对目标」，否则会二次位移！
            //
            // 2026-12-06 事故：原写法 wantTx = cardsLeft - s[0]，
            // 而 s[0] 是**已经含 translation** 的屏幕坐标，
            // getTranslationX() 也已经有值 → 每帧在既有平移上再叠一次，
            // 设置按钮被推出屏幕（用户：「设置图标不见了」）。
            //
            // 正确：只补「当前实际位置 → 目标位置」的差，累加到既有 translation。
            // 到位后差为 0，天然停止，幂等收敛。
            // ══════════════════════════════════════════════════════════

            // 设置：左边缘对齐卡片左边
            int[] s = new int[2];
            setting.getLocationOnScreen(s);
            float dS = cardsLeft - s[0];
            // ⚠ 阈值说明（2026-12-06 踩坑）：
            //   最初用 screenW/2 = 720 当上限，结果设置按钮需要位移 -892，
            //   被误判成「测量异常」拦掉 → 设置图标永远不动（用户反复反馈不见）。
            //   改成 screenW（1440）：一次校正不会超过一屏宽，仍能挡住
            //   动画中间态那种跑飞值（通常是数万像素级）。
            int screenW = root.getWidth() > 0 ? root.getWidth() : 1440;
            if (Math.abs(dS) > 0.5f && Math.abs(dS) < screenW) {
                float newTx = setting.getTranslationX() + dS;
                if (Math.abs(newTx) < screenW) {
                    setting.setTranslationX(newTx);
                } else {
                    CcGroupExpand.debugMarkStatic("align-reject-setting");
                }
            }

            // 编辑：右边缘对齐卡片右边
            int[] e = new int[2];
            edit.getLocationOnScreen(e);
            float dE = cardsRight - (e[0] + edit.getWidth());
            if (Math.abs(dE) > 0.5f && Math.abs(dE) < screenW) {
                float newTx = edit.getTranslationX() + dE;
                if (Math.abs(newTx) < screenW) {
                    edit.setTranslationX(newTx);
                } else {
                    CcGroupExpand.debugMarkStatic("align-reject-edit");
                }
            }
        } catch (Throwable t) {
            notePrivacyError("align-buttons", t);
        }
    }

    /** 对齐测量开关（一次性落盘，不参与每帧）。 */
    private static final boolean ENABLE_ALIGN_PROBE = false;

    /** 已挂对齐 preDraw 的 root（按实例去重）。 */
    private static View sAlignPredrawRoot;
    private static boolean sAlignReported;

    /**
     * 把「设置/编辑按钮」与「下方卡片」的屏幕边界一起写盘，
     * 用来核对是否左右对齐，以及还需要上移多少。
     */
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







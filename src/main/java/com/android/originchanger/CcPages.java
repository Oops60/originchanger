package com.android.originchanger;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.drawable.Drawable;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.Choreographer;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.ViewTreeObserver;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Constructor;
import java.util.ArrayList;
import java.util.WeakHashMap;

import io.github.libxposed.api.XposedInterface;

/**
 * 控制中心三页 + 右侧页码标志 + 上下滑动切页。
 *
 * 复刻自 com.haitai.hidecelltype QsToolbar：
 *   page 0 = 原生控制中心（VivoSuperQSContainer 自己的内容）
 *   page 1 = 音乐卡片（CcMusicPage）
 *   page 2 = 七合一（CcSevenPage）
 *
 * 右侧标志栏（build()）：
 *   宽 round(82*min(w,h)/872)，按钮高 round(110*min/872)，间距 13*min/872
 *   leftMargin = W - 宽，topMargin = (H - round(356*min/872))/2，gravity=51，translationZ=64
 *   图标 ICON_B64[3] 染白，未选中 alpha {0.45,0.41,0.425}，选中 1.0
 *   contentDescription = 控制中心 / 音乐卡片 / 七合一
 *
 * 切页手势：
 *   锁轴 |dy| > 6dp 且 |dy| > 1.25|dx|；横向 |dx| > 12dp 且 |dx| >= |dy| 交还原生
 *   松手 |dy| >= 72dp 或 (|dy| >= 40dp 且速度 >= 0.35dp/ms)，且 |dy| > 1.25|dx|
 *   上滑 (dy<0) → (page+1)%3，下滑 (dy>0) → (page+2)%3
 *   锁定后立刻向宿主发合成 ACTION_CANCEL，打断原生拖拽
 */
final class CcPages {

    static final boolean ENABLED = true;

    private static final String TAG = "CcPages";
    private static final String MARK = "ccpages.mark";

    private static final String CLS_CTN =
            "com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.VivoSuperQSContainer";
    private static final String CLS_WIN =
            "com.vivo.systemuiplugin.systemui.vivoqscenter.QSCenterWindowView";
    private static final String CLS_CTRL =
            "com.vivo.systemuiplugin.systemui.vivoqscenter.QSCenterWindowController";
    /** 长按连接区弹出的原生详情页（旧七合一）。 */
    private static final String CLS_CG =
            "com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.view.VivoQSConnectGroupEditView";

    static final int NP = 3;
    private static final String[] NAMES = {"控制中心", "音乐卡片", "七合一"};
    private static final float[] ICON_W = {37f, 31f, 41f};
    private static final float[] IDLE = {0.45f, 0.41f, 0.425f};

    private static ViewGroup sHost;
    private static LinearLayout sRail;
    private static final ImageView[] sBtns = new ImageView[NP];
    private static final FrameLayout[] sPanels = new FrameLayout[NP];
    private static View sNativeHeader;
    private static View sQsWindow;
    private static Field sFieldExpandedHeight;
    private static Field sFieldMaxDragDistance;
    private static int sPage = 0;
    private static boolean sShown;
    private static boolean sBuilt;

    private static final float[] sTy = new float[NP];
    private static View[] sNative;
    private static float[] sBaseTy;

    private static ValueAnimator sAnim;
    private static int sGen;

    private static ValueAnimator sGateAnim;
    private static int sGateGen;
    private static float sGateAlpha;
    private static float sGateEntryY;
    private static float sPrevGateFraction;
    private static float sFollowAlpha = 1f;
    private static boolean sGateActive;
    private static boolean sGateVisible;
    private static boolean sEntryFollow;
    private static boolean sShownSinceCollapse;
    private static long sLowSinceMs;
    private static int sLowTicks;
    private static long sHiddenSinceMs;
    private static boolean sGateFramePosted;
    private static boolean sDragFramePosted;
    private static boolean sCollapsing;
    /** 只在真正走完原生收起动画后才归位到第一页；临时不可见（切通知中心）不清状态。 */
    private static boolean sClosePending;
    /** 切通知中心等导致的临时不可见：不收起、不归位，回来直接恢复。 */
    private static boolean sTempHidden;
    private static int sGateLogTick;
    private static float sLoggedFollow = -1f;
    private static long sLoggedFollowAt;
    private static boolean sResetPending;
    private static boolean sBlankTapArmed;
    private static float sBlankTapX, sBlankTapY;
    private static long sBlankTapAt;
    private static int sBlankTapPage;

    // ── 长按连接区呼出的七合一（自写入口，不走原生详情页）────────────
    private static FrameLayout sConnPanel;
    private static FrameLayout sConnInner;
    private static boolean sConnArmed;
    private static float sConnX, sConnY;
    private static long sConnAt;
    private static boolean sConnDown;
    /** 面板刚打开的瞬间，避免同一次手势的抬起把它关掉。 */
    private static long sConnJustOpenedAt;
    /** 外部点击关闭面板后，吞掉这次手势剩下的 MOVE/UP，别漏给原生视图。 */
    private static boolean sConnSweep;
    /** 面板打开时被临时隐藏的原生子 View（含右侧栏），关闭时恢复。 */
    private static final ArrayList<View> sConnHidden = new ArrayList<>();
    private static final Runnable sConnLongPress = new Runnable() {
        @Override public void run() {
            try {
                if (!sConnArmed) return;
                sConnArmed = false;
                try { sHost.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS); } catch (Throwable ignored) {}
                openConnPanel();
            } catch (Throwable ignored) {}
        }
    };

    /** 长按连接区（左上 2×2 组合磁贴）→ 我们自己弹七合一，不依赖原生详情页。 */
    private static boolean connAreaHit(MotionEvent ev) {
        if (sHost == null) return false;
        try {
            View leaf = hitChild(sHost, ev.getX(), ev.getY(), 0);
            View v = leaf;
            for (int i = 0; i < 24 && v != null; i++) {
                String n = v.getClass().getName();
                if (n.contains("ConnectGroup") || n.contains("ConnectTile")) return true;
                ViewParent p = v.getParent();
                v = (p instanceof View) ? (View) p : null;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static void openConnPanel() {
        try {
            if (sHost == null) return;
            final Context ctx = sHost.getContext();
            if (sConnPanel == null) {
                sConnPanel = new FrameLayout(ctx);
                sConnPanel.setClickable(true);
                sConnPanel.setBackground(null);
                FrameLayout inner = CcSevenPage.build(ctx);
                inner.setClickable(true);
                sConnInner = inner;
                sConnPanel.addView(inner, new FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT));
                sHost.addView(sConnPanel, new FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT));
                try { sConnPanel.setTranslationZ(128f); } catch (Throwable ignored) {}
            }
            sConnPanel.setVisibility(View.VISIBLE);
            sConnPanel.setAlpha(0f);
            sConnPanel.animate().alpha(1f).setDuration(180L).start();
            CcSevenPage.refreshPanel(ctx, sConnPanel.getChildCount() > 0
                    ? (FrameLayout) sConnPanel.getChildAt(0) : null);
            sConnJustOpenedAt = SystemClock.uptimeMillis();
            hideNativeForConnPanel();
            log( "conn panel open\n");
        } catch (Throwable t) {
            log( "conn open err " + t + "\n");
        }
    }

    /** 面板打开：把宿主里除面板外的原生内容（状态栏、组件、右侧栏）全部隐藏，避免从磁贴缝隙里透出来。 */
    private static void hideNativeForConnPanel() {
        applyConnMask();
    }

    /** 每帧维持遮罩：宿主里除面板外的原生子 View 一律透明，右侧栏也隐藏。 */
    private static void applyConnMask() {
        if (sHost == null) return;
        try {
            for (int i = 0; i < sHost.getChildCount(); i++) {
                View c = sHost.getChildAt(i);
                if (c == null || c == sConnPanel) continue;
                if (c.getAlpha() != 0f) c.setAlpha(0f);
            }
        } catch (Throwable ignored) {}
    }

    /** 面板关闭：恢复被临时隐藏的原生内容。 */
    private static void restoreNativeAfterConnPanel() {
        try {
            if (sHost != null) {
                for (int i = 0; i < sHost.getChildCount(); i++) {
                    View c = sHost.getChildAt(i);
                    if (c == null || c == sConnPanel) continue;
                    c.setAlpha(1f);
                }
            }
        } catch (Throwable ignored) {}
        // 让 apply() 用基准 alpha 重新算一遍，避免把原生动画的透明度写死成 1。
        sBaseAlphaRec.clear();
    }

    private static void closeConnPanel() {
        if (sConnPanel == null) return;
        try {
            sConnPanel.animate().alpha(0f).setDuration(140L)
                    .withEndAction(new Runnable() {
                        @Override public void run() {
                            try {
                                if (sConnPanel != null) sConnPanel.setVisibility(View.GONE);
                                restoreNativeAfterConnPanel();
                            } catch (Throwable ignored) {}
                        }
                    }).start();
            log( "conn panel close\n");
        } catch (Throwable ignored) {
            try { sConnPanel.setVisibility(View.GONE); } catch (Throwable ignored2) {}
            restoreNativeAfterConnPanel();
        }
    }

    private static boolean sRouting;
    /** 0 = 未定，1 = 竖滑（我们接管），2 = 放弃（交还原生）。 */
    private static int sState;
    private static float sDownX, sDownY;
    private static float sLastDragY;
    private static float sPrevDragY;
    private static float sVelSmooth;
    private static long sLastMoveAt;
    private static boolean sDragLogged;
    private static long sDownAt;
    private static int sSwipePage;
    private static Runnable sRecapture;

    private static void cancelRecapture() {
        if (sRecapture != null && sHost != null) {
            try { sHost.removeCallbacks(sRecapture); } catch (Throwable ignored) {}
        }
        sRecapture = null;
    }

    private CcPages() {}

    /** 诊断开关：默认关闭，避免写日志。 */
    private static final boolean DIAG = true;

    private static void log(String s) {
        if (DIAG) CcFlowProbe.append(MARK, s);
    }

    // ══════════════════════════════════════════════════════════════
    //  安装
    // ══════════════════════════════════════════════════════════════

    static void install(XposedInterface xposed, ClassLoader pluginCl) {
        if (!ENABLED || xposed == null || pluginCl == null) return;
        try {
            final Class<?> ctn = Class.forName(CLS_CTN, false, pluginCl);

            Method onAttach = ctn.getDeclaredMethod("onAttachedToWindow");
            onAttach.setAccessible(true);
            xposed.hook(onAttach).intercept(chain -> {
                Object r = chain.proceed();
                try {
                    Object o = chain.getThisObject();
                    if (o instanceof ViewGroup) attach((ViewGroup) o);
                } catch (Throwable t) {
                    log( "attach err " + t + "\n");
                }
                return r;
            });

            Method setVis = ctn.getDeclaredMethod("setWindowViewIsVisible", boolean.class);
            setVis.setAccessible(true);
            xposed.hook(setVis).intercept(chain -> {
                Object r = chain.proceed();
                try {
                    onVisible((Boolean) chain.getArgs().get(0));
                } catch (Throwable t) {
                    log( "vis err " + t + "\n");
                }
                return r;
            });

            Class<?> win = Class.forName(CLS_WIN, false, pluginCl);
            Method disp = win.getDeclaredMethod("dispatchTouchEvent", MotionEvent.class);
            disp.setAccessible(true);
            xposed.hook(disp).intercept(chain -> {
                MotionEvent ev = (MotionEvent) chain.getArgs().get(0);
                if (route(ev)) return true;
                return chain.proceed();
            });

            try {
                Method expanded = win.getDeclaredMethod("updateExpandedHeight", float.class);
                expanded.setAccessible(true);
                xposed.hook(expanded).intercept(chain -> {
                    Object r = chain.proceed();
                    try {
                        onNativeExpandedHeight((Float) chain.getArgs().get(0));
                    } catch (Throwable t) {
                        log( "expanded err " + t + "\n");
                    }
                    return r;
                });
            } catch (Throwable t) {
                log( "expanded hook FAIL " + t + "\n");
            }

            try {
                Method disappear = win.getDeclaredMethod(
                        "runDisappearQSCenterAnimation", boolean.class);
                disappear.setAccessible(true);
                xposed.hook(disappear).intercept(chain -> {
                    try {
                        onNativeCollapseStart();
                    } catch (Throwable t) {
                        log( "disappear hook err " + t + "\n");
                    }
                    return chain.proceed();
                });
            } catch (Throwable t) {
                log( "disappear hook FAIL " + t + "\n");
            }

            try {
                Method expansionTy = ctn.getDeclaredMethod(
                        "setExpansionTranslationY", float.class);
                expansionTy.setAccessible(true);
                xposed.hook(expansionTy).intercept(chain -> {
                    Object r = chain.proceed();
                    try {
                        wakeGateLoop();
                    } catch (Throwable ignored) {}
                    return r;
                });
            } catch (Throwable t) {
                log( "expansionTy hook FAIL " + t + "\n");
            }

            try {
                Class<?> ctrl = Class.forName(CLS_CTRL, false, pluginCl);
                Method cn = ctrl.getDeclaredMethod("transferCNSwitch", MotionEvent.class);
                cn.setAccessible(true);
                xposed.hook(cn).intercept(chain -> {
                    try {
                        onNativeTransferToNotif();
                    } catch (Throwable t) {
                        log( "cn hook err " + t + "\n");
                    }
                    return chain.proceed();
                });
            } catch (Throwable t) {
                log( "cn hook FAIL " + t + "\n");
            }

            // 长按连接区弹出的详情页：原生是 VivoQSConnectGroupEditView（旧七合一），
            // 这里换成我们自己的七合一（与第三页同一套磁贴），其余动画/关闭逻辑照常走。
            try {
                Class<?> cg = Class.forName(CLS_CG, false, pluginCl);
                try {
                    Class<?> detail = Class.forName(
                            "com.vivo.systemuiplugin.systemui.vivoqscenter.tileimpl.VivoQSDetail",
                            false, pluginCl);
                    Method hs = detail.getDeclaredMethod("handleShowingDetail",
                            Class.forName("com.android.systemui.plugins.qs.DetailAdapter", false, pluginCl),
                            View.class, int.class, int.class, int.class, boolean.class,
                            Class.forName("com.android.systemui.plugins.qs.QSTileView", false, pluginCl));
                    hs.setAccessible(true);
                    xposed.hook(hs).intercept(chain -> {
                        try {
                            Object adapter = chain.getArgs().get(0);
                            log( "handleShowingDetail adapter="
                                    + (adapter == null ? "null" : adapter.getClass().getName()) + "\n");
                        } catch (Throwable t) {}
                        return chain.proceed();
                    });
                    log( "detail hook ok\n");
                } catch (Throwable t) {
                    log( "detail hook FAIL " + t + "\n");
                }
                try {
                    Class<?> fake = Class.forName(
                            "com.vivo.systemuiplugin.systemui.qs.tiles.VivoFakeTile$FakeTileAdapter",
                            false, pluginCl);
                    Method cdv = fake.getDeclaredMethod("createDetailView",
                            Context.class, View.class, ViewGroup.class);
                    cdv.setAccessible(true);
                    xposed.hook(cdv).intercept(chain -> {
                        Object r = chain.proceed();
                        try {
                            log( "createDetailView ret="
                                    + (r == null ? "null" : r.getClass().getName()) + "\n");
                        } catch (Throwable t) {}
                        return r;
                    });
                    log( "fake detail hook ok\n");
                } catch (Throwable t) {
                    log( "fake detail hook FAIL " + t + "\n");
                }
                try {
                    Class<?> fake = Class.forName(
                            "com.vivo.systemuiplugin.systemui.qs.tiles.VivoFakeTile$FakeTileAdapter",
                            false, pluginCl);
                    Class<?> dismiss = Class.forName(
                            "com.vivo.systemuiplugin.systemui.qs.DismissCallback",
                            false, pluginCl);
                    Method cdv4 = fake.getDeclaredMethod("createDetailView",
                            Context.class, View.class, ViewGroup.class, dismiss);
                    cdv4.setAccessible(true);
                    xposed.hook(cdv4).intercept(chain -> {
                        Object r = chain.proceed();
                        try {
                            log( "createDetailView4 ret="
                                    + (r == null ? "null" : r.getClass().getName()) + "\n");
                        } catch (Throwable t) {}
                        return r;
                    });
                    log( "fake detail4 hook ok\n");
                } catch (Throwable t) {
                    log( "fake detail4 hook FAIL " + t + "\n");
                }
                log( "cg class loaded=" + cg.getName() + " cl=" + cg.getClassLoader() + "\n");
                try {
                    Class<?> comp = Class.forName(CLS_CG + "$Companion", false, pluginCl);
                    Method coi = comp.getDeclaredMethod("convertOrInflate",
                            Context.class, ViewGroup.class);
                    coi.setAccessible(true);
                    xposed.hook(coi).intercept(chain -> {
                        Object r = chain.proceed();
                        try {
                            if (r instanceof ViewGroup) installConnectPanel((ViewGroup) r);
                            log( "convertOrInflate ret="
                                    + (r == null ? "null" : r.getClass().getName()) + "\n");
                        } catch (Throwable t) {
                            log( "coi err " + t + "\n");
                        }
                        return r;
                    });
                    log( "convertOrInflate hook ok\n");
                } catch (Throwable t) {
                    log( "convertOrInflate hook FAIL " + t + "\n");
                }
                try {
                    Class<?> ft = Class.forName(
                            "com.vivo.systemuiplugin.systemui.qs.tiles.VivoFakeTile",
                            false, pluginCl);
                    Method gda = ft.getDeclaredMethod("getDetailAdapter");
                    gda.setAccessible(true);
                    xposed.hook(gda).intercept(chain -> {
                        try {
                            Object o = chain.getThisObject();
                            String spec = null;
                            try {
                                Method gts = o.getClass().getMethod("getTileSpec");
                                Object r = gts.invoke(o);
                                spec = String.valueOf(r);
                            } catch (Throwable ignored) {}
                            log( "getDetailAdapter spec=" + spec + "\n");
                        } catch (Throwable t) {}
                        return chain.proceed();
                    });
                    log( "getDetailAdapter hook ok\n");
                } catch (Throwable t) {
                    log( "getDetailAdapter hook FAIL " + t + "\n");
                }
                try {
                    Class<?> cgt = Class.forName(
                            "com.vivo.systemuiplugin.systemui.qs.tileimpl.os7.VivoSuperQSConnectGroupTileViewImpl",
                            false, pluginCl);
                    Method og = cgt.getDeclaredMethod("onConnectGroupEditClick");
                    og.setAccessible(true);
                    xposed.hook(og).intercept(chain -> {
                        log( "onConnectGroupEditClick called\n");
                        return chain.proceed();
                    });
                    log( "onConnectGroupEditClick hook ok\n");
                } catch (Throwable t) {
                    log( "onConnectGroupEditClick hook FAIL " + t + "\n");
                }
                try {
                    // 构造函数 hook：确认旧七合一这个类到底有没有被实例化过。
                    Constructor<?> ctor = cg.getDeclaredConstructor(
                            Context.class, android.util.AttributeSet.class, int.class);
                    ctor.setAccessible(true);
                    xposed.hook(ctor).intercept(chain -> {
                        log( "VivoQSConnectGroupEditView ctor hit\n");
                        return chain.proceed();
                    });
                    log( "cg ctor hook ok\n");
                } catch (Throwable t) {
                    log( "cg ctor hook FAIL " + t + "\n");
                }
                Method cgAttach = cg.getDeclaredMethod("onAttachedToWindow");
                cgAttach.setAccessible(true);
                log( "cg hook installing: " + cg.getName() + " method=" + cgAttach + "\n");
                xposed.hook(cgAttach).intercept(chain -> {
                    Object r = chain.proceed();
                    try {
                        Object o = chain.getThisObject();
                        if (o instanceof ViewGroup) installConnectPanel((ViewGroup) o);
                    } catch (Throwable t) {
                        log( "cg attach err " + t + "\n");
                    }
                    return r;
                });
                log( "cg hook ok\n");

                // onFinishInflate 在 inflate 完成后必然触发，比 onAttachedToWindow 更早，
                // 用它在 XML inflate 后立即替换内容。
                try {
                    Method cgInflate = cg.getDeclaredMethod("onFinishInflate");
                    cgInflate.setAccessible(true);
                    xposed.hook(cgInflate).intercept(chain -> {
                        Object r = chain.proceed();
                        try {
                            Object o = chain.getThisObject();
                            if (o instanceof ViewGroup) installConnectPanel((ViewGroup) o);
                        } catch (Throwable t) {
                            log( "cg inflate err " + t + "\n");
                        }
                        return r;
                    });
                    log( "cg inflate hook ok\n");
                } catch (Throwable t) {
                    log( "cg inflate hook FAIL " + t + "\n");
                }
            } catch (Throwable t) {
                log( "cg hook FAIL " + t + "\n");
            }

            log( "install ok\n");
        } catch (Throwable t) {
            log( "install FAIL " + t + "\n");
        }
    }

    // ══════════════════════════════════════════════════════════════
    //  宿主
    // ══════════════════════════════════════════════════════════════

    // ── 长按连接区弹出的七合一（替换原生旧七合一）──────────────────

    /**
     * 原生 VivoQSConnectGroupEditView 是 LinearLayout，里面塞着旧七合一。
     * 做法：保留原生子 View（原生入场动画会改它们的 alpha，不能删），
     * 全部 GONE，再叠一个全屏 FrameLayout 承载我们的七合一。
     */
    private static void installConnectPanel(ViewGroup cg) {
        log( "cg attach cls=" + cg.getClass().getName()
                + " kids=" + cg.getChildCount()
                + " w=" + cg.getWidth() + " h=" + cg.getHeight() + "\n");
        try {
            if (cg.getChildCount() > 0 && cg.getChildAt(cg.getChildCount() - 1).getTag() != null
                    && "sevenPanel".equals(cg.getChildAt(cg.getChildCount() - 1).getTag())) {
                log( "cg already\n");
                return; // 已装过
            }
        } catch (Throwable ignored) {}
        try {
            for (int i = 0; i < cg.getChildCount(); i++) {
                View ch = cg.getChildAt(i);
                if (ch != null) ch.setVisibility(View.GONE);
            }
            final FrameLayout wrap = new FrameLayout(cg.getContext());
            wrap.setTag("sevenPanel");
            wrap.setClickable(true);
            wrap.setBackground(null);
            final FrameLayout panel = CcSevenPage.build(cg.getContext());
            wrap.addView(panel, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT));
            ViewGroup.LayoutParams lp;
            if (cg instanceof LinearLayout) {
                lp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.MATCH_PARENT);
            } else {
                lp = new ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT);
            }
            cg.addView(wrap, lp);
            cg.post(new Runnable() {
                @Override public void run() {
                    try { CcSevenPage.refreshPanel(cg.getContext(), panel); } catch (Throwable ignored) {}
                }
            });
        } catch (Throwable t) {
            log( "cg install err " + t + "\n");
        }
    }

    private static void attach(ViewGroup host) {
        if (host == null) return;
        if (host == sHost && sBuilt) return;
        if (sHost != null && sHost != host) {
            // 换宿主：注销旧窗口上的 PreDraw 监听，避免持有旧宿主泄漏。
            removePreDrawLoop();
            cancelRecapture();
            // 弹出面板挂在旧宿主上，换宿主时一并丢弃，避免悬挂引用/残影。
            if (sConnPanel != null) {
                try {
                    ViewParent p = sConnPanel.getParent();
                    if (p instanceof ViewGroup) ((ViewGroup) p).removeView(sConnPanel);
                } catch (Throwable ignored) {}
                sConnPanel = null;
                sConnInner = null;
                sConnJustOpenedAt = 0L;
                sConnDown = false;
                sConnArmed = false;
            }
        }
        if (sAnim != null) {
            sAnim.cancel();
            sAnim = null;
        }
        sGen++;
        sHost = host;
        try {
            ClassLoader hcl = host.getClass().getClassLoader();
            CcGlass.setHostClassLoader(hcl);
            log( "host cls=" + host.getClass().getName()
                    + " cl=" + hcl
                    + " effect=" + (hcl != null && CcGlass.has(hcl)) + "\n");
        } catch (Throwable ignored) {}
        sPage = 0;
        for (int k = 0; k < NP; k++) {
            sTy[k] = k == 0 ? 0f : 1f;
            sStretch[k] = 0f;
            sAlpha[k] = k == 0 ? 1f : 0f;
        }
        sNativeHeader = null;
        sQsWindow = null;
        sFieldExpandedHeight = null;
        sFieldMaxDragDistance = null;
        sNative = null;
        sBaseTy = null;
        sBaseSx = null;
        sBaseSy = null;
        sBaseRec.clear();
        sBaseScaleRec.clear();
        sBaseAlphaRec.clear();
        resetGateState();
        try {
            build();
            ensurePreDrawLoop();
            sBuilt = true;
            log( "attach ok kids=" + host.getChildCount()
                    + " " + host.getWidth() + "x" + host.getHeight() + "\n");
        } catch (Throwable t) {
            log( "build FAIL " + t + "\n");
        }
    }

    private static void build() {
        final ViewGroup host = sHost;
        final Context ctx = host.getContext();
        final float d = ctx.getResources().getDisplayMetrics().density;

        // 页：音乐（1）、七合一（2），都插到 index 0，压在原内容下方
        sPanels[1] = CcMusicPage.build(ctx);
        host.addView(sPanels[1], 0, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        try { sPanels[1].setTranslationZ(-16f); } catch (Throwable ignored) {}
        sPanels[1].setVisibility(View.GONE);

        sPanels[2] = CcSevenPage.build(ctx);
        host.addView(sPanels[2], 0, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        try { sPanels[2].setTranslationZ(-16f); } catch (Throwable ignored) {}
        sPanels[2].setVisibility(View.GONE);

        // 右侧标志栏
        final int w = host.getResources().getDisplayMetrics().widthPixels;
        final int h = host.getResources().getDisplayMetrics().heightPixels;
        final float min = Math.min(w, h);
        final int barW = Math.round(82f * min / 872f);
        final int btnH = Math.round(110f * min / 872f);
        final int gap = Math.round(13f * min / 872f);

        sRail = new LinearLayout(ctx);
        sRail.setOrientation(LinearLayout.VERTICAL);
        sRail.setBackground(null);
        sRail.setPadding(0, 0, 0, 0);
        sRail.setAlpha(0f);
        sRail.setVisibility(View.GONE);
        for (int i = 0; i < NP; i++) {
            ImageView iv = new ImageView(ctx);
            try {
                Drawable dd = icon(ctx, i);
                if (dd != null) iv.setImageDrawable(dd);
            } catch (Throwable ignored) {}
            iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
            iv.setContentDescription(NAMES[i]);
            iv.setAlpha(i == sPage ? 1f : IDLE[i]);
            iv.setBackground(null);
            int pad = Math.max(0, (barW - Math.round(ICON_W[i] * min / 872f)) / 2);
            iv.setPadding(pad, 0, pad, 0);
            final int idx = i;
            iv.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    try { v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY); } catch (Throwable ignored) {}
                    select(idx);
                }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(barW, btnH);
            int half = gap / 2;
            lp.topMargin = half;
            lp.bottomMargin = gap - half;
            sRail.addView(iv, lp);
            sBtns[i] = iv;
        }
        FrameLayout.LayoutParams rlp = new FrameLayout.LayoutParams(barW, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.gravity = Gravity.TOP | Gravity.LEFT;
        rlp.leftMargin = w - barW;
        rlp.topMargin = Math.max(0, (h - Math.round(min * 356f / 872f)) / 2);
        host.addView(sRail, rlp);
        try {
            sRail.setElevation(0f);
            sRail.setTranslationZ(64f);
            sRail.bringToFront();
        } catch (Throwable ignored) {}
    }

    private static Drawable icon(Context ctx, int i) {
        try {
            Context m = CcSevenPage.modCtx(ctx);
            if (m == null) return null;
            int res = i == 0 ? R.drawable.rail0 : (i == 1 ? R.drawable.rail1 : R.drawable.rail2);
            Drawable dd = m.getResources().getDrawable(res, m.getTheme());
            if (dd != null) {
                dd.mutate();
                return dd;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    // ══════════════════════════════════════════════════════════════
    //  展开 / 收起
    // ══════════════════════════════════════════════════════════════

    private static void onVisible(boolean vis) {
        sShown = vis;
        if (sHost == null || sRail == null) return;
        try {
            if (vis) {
                sGateActive = true;
                sCollapsing = false;
                sClosePending = false;
                sHiddenSinceMs = 0L;
                sLowSinceMs = 0L;
                sLowTicks = 0;
                boolean wasTemp = sTempHidden;
                sTempHidden = false;
                if (sResetPending && sPage != 0) {
                    resetPageToHome();
                }
                ensureNativeHeader();
                attachQsWindow();
                sRail.setVisibility(View.VISIBLE);
                sGateVisible = true;
                sGateAlpha = 1f;
                sGateEntryY = 0f;
                sFollowAlpha = 1f;
                if (wasTemp) {
                    sShownSinceCollapse = true;
                    sEntryFollow = false;
                    sPrevGateFraction = readExpansionFraction();
                }
                if (sPage == 1) CcMusicPage.onVisible(true);
                if (sPage == 2) CcSevenPage.refresh(sHost.getContext());
                raiseSelectedPanel();
                float f = readExpansionFraction();
                if (f > 0f) onNativeFraction(f);
                else apply();
                wakeGateLoop();
                log( "vis true f=" + f + " page=" + sPage
                        + " wasTemp=" + wasTemp + " rail=" + sRail.getVisibility()
                        + " v1=" + (sPanels[1] != null ? sPanels[1].getVisibility() : -9)
                        + " v2=" + (sPanels[2] != null ? sPanels[2].getVisibility() : -9) + "\n");
                // 等 vivo 自己的展开动画落定后再重采一次原生基准（否则会把动画中途的位移当基准）。
                cancelRecapture();
                sRecapture = new Runnable() {
                    @Override public void run() {
                        sRecapture = null;
                        try {
                            if (!sShown || sHost == null || sAnim != null
                                    || sState == 2 || Math.abs(sStretch[0]) > 0.001f) return;
                            sBaseRec.clear();
                            sBaseScaleRec.clear();
                            sBaseAlphaRec.clear();
                            captureNative();
                            apply();
                        } catch (Throwable ignored) {}
                    }
                };
                sHost.postDelayed(sRecapture, 700L);
            } else {
                CcMusicPage.onVisible(false);
                sState = 0;
                if (!sClosePending) {
                    sCollapsing = false;
                    if (!sTempHidden) {
                        sTempHidden = true;
                        // 原模块机制：头部 alpha 由原生淡出，面板透明度逐帧跟随它。
                        // 这里只冻结 gate，并让帧循环继续跑 sampleHeaderAlpha。
                        wakeGateLoop();
                        log( "temp hide page=" + sPage + "\n");
                    } else {
                        log( "temp hide skip (already fading) page="
                                + sPage + "\n");
                    }
                } else {
                    sCollapsing = true;
                    if (!sGateActive) {
                        if (sPage != 0) resetPageToHome();
                        else apply();
                    } else {
                        if (sHiddenSinceMs == 0L) sHiddenSinceMs = SystemClock.uptimeMillis();
                        wakeGateLoop();
                    }
                }
            }
            log( "visible=" + vis + " page=" + sPage
                    + " closePending=" + sClosePending + " temp=" + sTempHidden + "\n");
        } catch (Throwable t) {
            log( "onVisible err " + t + "\n");
        }
    }

    private static void onNativeCollapseStart() {
        if (sHost == null) return;
        float f = readExpansionFraction();
        log( "collapse start f=" + f + "\n");
        if (sConnPanel != null && sConnPanel.getVisibility() == View.VISIBLE) {
            try {
                sConnPanel.setVisibility(View.GONE);
                restoreNativeAfterConnPanel();
            } catch (Throwable ignored) {}
        }
        sConnDown = false;
        sConnArmed = false;
        try { sHost.removeCallbacks(sConnLongPress); } catch (Throwable ignored) {}
        sClosePending = true;
        sTempHidden = false;
        if (f > 0.02f) {
            sGateActive = true;
            sHiddenSinceMs = 0L;
        }
        onNativeFraction(f);
        wakeGateLoop();
    }

    /** 原生横向切到通知中心：此刻窗口仍可见，先让音乐页/七合一淡出并上移，保留当前页。 */
    private static void onNativeTransferToNotif() {
        if (sHost == null) return;
        if (sClosePending) return;
        if (!sShown && sTempHidden) return;
        sTempHidden = true;
        sCollapsing = false;
        wakeGateLoop();
        log( "transferCNSwitch page=" + sPage
                + " a=" + sGateAlpha + "\n");
    }

    private static void onNativeExpandedHeight(float expandedHeight) {
        if (sHost == null) return;
        float max = readMaxDragDistance();
        float f = max > 0f ? expandedHeight / max : readExpansionFraction();
        if (f > 0.02f) {
            sGateActive = true;
            sHiddenSinceMs = 0L;
        }
        onNativeFraction(f);
        wakeGateLoop();
    }

    private static void onNativeFraction(float f) {
        if (sHost == null) return;
        f = Math.max(0f, Math.min(1f, f));
        if (!sGateActive) {
            if (f <= 0.02f) return;
            sGateActive = true;
            sHiddenSinceMs = 0L;
        }
        sampleHeaderAlpha(f);
        int before = sGateGen;
        boolean keepGoing = updateDonorGate(f);
        apply();
        if (sState == 2) {
            reapplyDrag();
        }
        if (keepGoing && (!sGateVisible || f < 0.995f) && before == sGateGen) {
            wakeGateLoop();
        }
    }

    /** 拖动锁轴期间每帧重施跟手变换，防止被原生容器回调覆盖。 */
    private static void reapplyDrag() {
        if (sHost == null || sPage < 0) return;
        int H = sHost.getHeight();
        if (H <= 0) return;
        float dy = sLastDragY - sDownY;
        float f = dy / H;
        if (f > 1f) f = 1f;
        if (f < -1f) f = -1f;
        for (int k = 0; k < NP; k++) {
            sTy[k] = restOffset(k);
            sStretch[k] = 0f;
            sAlpha[k] = (k == sPage) ? 1f : 0f;
        }
        if (f < 0f) {
            int nx = sPage + 1;
            if (nx < NP) { sTy[sPage] = f; sTy[nx] = 1f + f; }
            else { sTy[sPage] = f * 0.12f; }
        } else {
            int pv = sPage - 1;
            if (pv >= 0) { sTy[sPage] = f; sTy[pv] = -1f + f; }
        }
        float q = Math.min(1f, Math.abs(f));
        float e = (float) Math.sqrt(q);
        sStretch[sPage] = 0.12f * e;
        if (f < 0f && sPage + 1 < NP) {
            sStretch[sPage + 1] = Math.max(targetStretchAt(sPage + 1, q), 0.08f * e);
        } else if (f > 0f && sPage > 0) {
            sStretch[sPage - 1] = Math.max(targetStretchAt(sPage - 1, q), 0.08f * e);
        } else if (f < 0f) {
            sStretch[sPage] = 0.08f * e;
        }
        for (int k = 0; k < NP; k++) {
            float visible = 1f - Math.min(1f, Math.abs(sTy[k]));
            sAlpha[k] = visible * visible * (3f - 2f * visible);
        }
        apply();
    }

    private static final Choreographer.FrameCallback DRAG_FRAME =
            new Choreographer.FrameCallback() {
                @Override public void doFrame(long frameTimeNanos) {
                    sDragFramePosted = false;
                    if (sState != 2 || sHost == null) return;
                    reapplyDrag();
                    if (sState == 2 && sAnim == null) {
                        sDragFramePosted = true;
                        Choreographer.getInstance().postFrameCallback(this);
                    }
                }
            };

    private static void wakeDragLoop() {
        if (sState != 2 || sHost == null || sDragFramePosted) return;
        sDragFramePosted = true;
        Choreographer.getInstance().postFrameCallback(DRAG_FRAME);
    }

    private static void stopDragLoop() {
        if (sDragFramePosted) {
            Choreographer.getInstance().removeFrameCallback(DRAG_FRAME);
            sDragFramePosted = false;
        }
    }

    private static void sampleHeaderAlpha(float f) {
        View h = sNativeHeader;
        if (h != null && h.isAttachedToWindow()) {
            // 原模块机制：面板/右侧栏透明度 = gateAlpha * followAlpha，
            // followAlpha 逐帧跟随原生头部 alpha（横向切通知中心时原生会淡出头部）。
            sFollowAlpha = Math.max(0f, Math.min(1f, h.getAlpha()));
            if (f <= 0.02f) sFollowAlpha = 1f;
        } else if (f <= 0.02f) {
            sFollowAlpha = 1f;
        }
    }

    private static boolean updateDonorGate(float f) {
        if (sTempHidden) {
            // 切通知中心期间：冻结 gate 不归位，followAlpha 仍逐帧跟随原生头部 alpha。
            return sGateVisible;
        }
        float prev = sPrevGateFraction;
        sPrevGateFraction = f;
        boolean rising = f > prev + 0.001f;

        if (f <= 0.02f && !sShown && !sTempHidden) {
            long now = SystemClock.uptimeMillis();
            if (sLowSinceMs == 0) sLowSinceMs = now;
            sLowTicks++;
            cancelGateAnim();
            sEntryFollow = false;
            sGateVisible = false;
            sGateEntryY = -30f * hostDensity();
            sGateAlpha = 0f;
            if (sLowTicks >= 10 && now - sLowSinceMs >= 200L) {
                sShownSinceCollapse = false;
                if (sGateActive) {
                    log( "gate done f=" + f
                            + " follow=" + sFollowAlpha + "\n");
                }
                sGateActive = false;
                resetPageToHome();
            }
            return false;
        }

        sLowSinceMs = 0L;
        sLowTicks = 0;
        if (f >= 0.995f) {
            if (sEntryFollow || !sShownSinceCollapse
                    || sGateAlpha < 0.999f || Math.abs(sGateEntryY) > 0.5f) {
                if (sGateAnim == null) {
                    sShownSinceCollapse = true;
                    sEntryFollow = false;
                    startEntryAnim();
                }
            } else {
                sShownSinceCollapse = true;
                sGateAlpha = 1f;
                sGateEntryY = 0f;
                sGateVisible = true;
            }
            return true;
        }

        if (sEntryFollow || rising || sGateAlpha <= 0.001f || !sShownSinceCollapse) {
            cancelGateAnim();
            sShownSinceCollapse = true;
            float q = (f - 0.5f) / 0.495f;
            q = Math.max(0f, Math.min(1f, q));
            float g = q * q * (3f - 2f * q);
            sEntryFollow = true;
            sGateAlpha = g;
            sGateEntryY = -30f * hostDensity() * (1f - g);
            sGateVisible = f > 0.5f;
            return sGateVisible;
        }

        cancelGateAnim();
        sEntryFollow = false;
        sGateEntryY = 0f;
        sGateAlpha = Math.max(0f, Math.min(1f, (f - 0.55f) / 0.445f));
        sGateVisible = f > 0.55f;
        return sGateVisible;
    }

    private static void startEntryAnim() {
        cancelGateAnim();
        final int gen = sGateGen;
        final float fromGate = sGateAlpha;
        final float fromY = sGateEntryY;
        final float toGate = 1f;
        final float toY = 0f;
        long duration = Math.max(140L, Math.round((1f - fromGate) * 320f));
        sGateVisible = true;
        sGateAnim = ValueAnimator.ofFloat(0f, 1f);
        sGateAnim.setDuration(duration);
        sGateAnim.setInterpolator(new DecelerateInterpolator(1f));
        sGateAnim.addUpdateListener(a -> {
            if (gen != sGateGen || !sGateActive) return;
            float t = (Float) a.getAnimatedValue();
            sGateAlpha = fromGate + (toGate - fromGate) * t;
            sGateEntryY = fromY + (toY - fromY) * t;
            apply();
        });
        sGateAnim.addListener(new AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(Animator a) {
                if (gen != sGateGen) return;
                sGateAlpha = 1f;
                sGateEntryY = 0f;
                sGateAnim = null;
                apply();
            }
        });
        sGateAnim.start();
    }

    private static void cancelGateAnim() {
        if (sGateAnim != null) {
            sGateGen++;
            sGateAnim.cancel();
            sGateAnim = null;
        }
    }

    private static void resetGateForHidden() {
        stopGateLoop();
        cancelGateAnim();
        sGateActive = false;
        sGateAlpha = 0f;
        sGateEntryY = -30f * hostDensity();
        sGateVisible = false;
        sPrevGateFraction = 0f;
        sFollowAlpha = 1f;
        sEntryFollow = false;
        sShownSinceCollapse = false;
        sLowSinceMs = 0L;
        sLowTicks = 0;
        sHiddenSinceMs = 0L;
    }

    private static void resetGateState() {
        resetGateForHidden();
        sGateFramePosted = false;
    }

    /** 真正隐藏完成后把页面重置回第一页（控制中心），避免再次打开还停在上次的页。 */
    private static void resetPageToHome() {
        int old = sPage;
        sPage = 0;
        for (int k = 0; k < NP; k++) {
            sTy[k] = (k == 0) ? 0f : restOffset(k);
            sStretch[k] = 0f;
            sAlpha[k] = (k == 0) ? 1f : 0f;
        }
        sinkPanels();
        if (sPanels[1] != null) sPanels[1].setVisibility(View.GONE);
        if (sPanels[2] != null) sPanels[2].setVisibility(View.GONE);
        CcMusicPage.onVisible(false);
        animateRailSelection();
        if (sNative != null && sNative.length > 0) {
            restoreNativeHome();
        }
        if (old != 0) {
            log( "reset home from=" + old + "\n");
        }
        sResetPending = false;
    }

    /** 回第一页时强制把原生子 View 的平移/缩放/透明度恢复到真实基准，防止系统动画留下的 0 透明度把组件永久隐藏。 */
    private static void restoreNativeHome() {
        int H = sHost != null ? sHost.getHeight() : 0;
        if (sNative == null || H <= 0) return;
        for (int i = 0; i < sNative.length; i++) {
            View v = sNative[i];
            try {
                float baseTy = (sBaseTy != null && i < sBaseTy.length) ? sBaseTy[i] : 0f;
                float baseSx = (sBaseSx != null && i < sBaseSx.length) ? sBaseSx[i] : 1f;
                float baseSy = (sBaseSy != null && i < sBaseSy.length) ? sBaseSy[i] : 1f;
                v.setTranslationY(baseTy);
                if (v.getWidth() > 0 && v.getHeight() > 0) {
                    v.setPivotX(v.getWidth() * 0.5f);
                    v.setPivotY(v.getHeight() * 0.5f);
                }
                v.setScaleX(baseSx);
                v.setScaleY(baseSy);
                float[] arec = sBaseAlphaRec.get(v);
                if (arec != null) {
                    v.setAlpha(arec[1]);
                    arec[0] = arec[1];
                }
                float[] rec = sBaseRec.get(v);
                if (rec != null) rec[0] = baseTy;
                float[] srec = sBaseScaleRec.get(v);
                if (srec != null) {
                    srec[0] = baseSx;
                    srec[1] = baseSy;
                }
            } catch (Throwable ignored) {}
        }
    }

    private static float hostDensity() {
        try {
            float d = sHost.getResources().getDisplayMetrics().density;
            return d > 0f ? d : 3f;
        } catch (Throwable ignored) {
            return 3f;
        }
    }

    private static void ensureNativeHeader() {
        if (sNativeHeader != null || sHost == null) return;
        try {
            Field field = sHost.getClass().getDeclaredField("header");
            field.setAccessible(true);
            Object value = field.get(sHost);
            if (value instanceof View) sNativeHeader = (View) value;
        } catch (Throwable ignored) {}
        if (sNativeHeader == null) {
            try {
                Field f = sHost.getClass().getDeclaredField("statusView");
                f.setAccessible(true);
                Object v = f.get(sHost);
                if (v instanceof View) sNativeHeader = (View) v;
            } catch (Throwable ignored) {}
        }
        if (sNativeHeader == null) sNativeHeader = findHeaderView(sHost, 0);
    }

    /** 兜底：遍历宿主子 View 找状态栏/头部 View（类名含 Status/Header/Time）。 */
    private static View findHeaderView(View root, int depth) {
        if (root == null || depth > 6) return null;
        try {
            String cn = root.getClass().getName();
            if (cn.contains("Status") || cn.contains("Header") || cn.contains("status_bar")
                    || cn.contains("StatusBar")) {
                return root;
            }
            if (root instanceof android.view.ViewGroup) {
                android.view.ViewGroup g = (android.view.ViewGroup) root;
                int n = Math.min(g.getChildCount(), 40);
                for (int i = 0; i < n; i++) {
                    View r = findHeaderView(g.getChildAt(i), depth + 1);
                    if (r != null) return r;
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    // ══════════════════════════════════════════════════════════════
    //  OnPreDraw 驱动：原模块机制，每帧读取原生头部 alpha 驱动面板淡出
    // ══════════════════════════════════════════════════════════════

    private static ViewTreeObserver.OnPreDrawListener sPreDraw;

    private static void ensurePreDrawLoop() {
        if (sHost == null || sPreDraw != null) return;
        try {
            final View host = sHost;
            ViewTreeObserver vto = host.getViewTreeObserver();
            if (!vto.isAlive()) return;
            sPreDraw = new ViewTreeObserver.OnPreDrawListener() {
                @Override public boolean onPreDraw() {
                    try {
                        if (!sGateActive || sHost == null) return true;
                        float f = readExpansionFraction();
                        sampleHeaderAlpha(f);
                        updateDonorGate(f);
                        apply();
                        if (sGateActive && (sGateVisible || sTempHidden
                                || (f > 0.02f && f < 0.995f))) {
                            wakeGateLoop();
                        }
                    } catch (Throwable ignored) {}
                    return true;
                }
            };
            vto.addOnPreDrawListener(sPreDraw);
        } catch (Throwable ignored) {
            sPreDraw = null;
        }
    }

    private static void removePreDrawLoop() {
        if (sPreDraw == null || sHost == null) { sPreDraw = null; return; }
        try {
            ViewTreeObserver vto = sHost.getViewTreeObserver();
            if (vto.isAlive()) vto.removeOnPreDrawListener(sPreDraw);
        } catch (Throwable ignored) {}
        sPreDraw = null;
    }

    private static void attachQsWindow() {
        if (sQsWindow != null || sHost == null) return;
        ViewParent parent = sHost.getParent();
        while (parent instanceof View) {
            View view = (View) parent;
            if (CLS_WIN.equals(view.getClass().getName())) {
                sQsWindow = view;
                break;
            }
            parent = view.getParent();
        }
    }

    private static float readMaxDragDistance() {
        View window = sQsWindow;
        if (window == null) {
            attachQsWindow();
            window = sQsWindow;
        }
        if (window == null) return 0f;
        try {
            if (sFieldMaxDragDistance == null) {
                sFieldMaxDragDistance = window.getClass().getDeclaredField("mMaxDragDistance");
                sFieldMaxDragDistance.setAccessible(true);
            }
            return sFieldMaxDragDistance.getFloat(window);
        } catch (Throwable ignored) {
            return 0f;
        }
    }

    private static float readExpansionFraction() {
        View window = sQsWindow;
        if (window == null) {
            attachQsWindow();
            window = sQsWindow;
        }
        if (window == null) return 0f;
        try {
            if (sFieldExpandedHeight == null) {
                sFieldExpandedHeight = window.getClass().getDeclaredField("mExpandedHeight");
                sFieldExpandedHeight.setAccessible(true);
            }
            float expanded = sFieldExpandedHeight.getFloat(window);
            float max = readMaxDragDistance();
            if (max <= 0f) return 0f;
            return Math.max(0f, Math.min(1f, expanded / max));
        } catch (Throwable ignored) {
            return 0f;
        }
    }

    private static final Choreographer.FrameCallback GATE_FRAME =
            new Choreographer.FrameCallback() {
                @Override public void doFrame(long frameTimeNanos) {
                    sGateFramePosted = false;
                    if (!sGateActive || sHost == null) return;
                    long now = SystemClock.uptimeMillis();
                    if (!sShown && sHiddenSinceMs > 0L && now - sHiddenSinceMs >= 1000L) {
                        resetGateForHidden();
                        if (sPage != 0) resetPageToHome();
                        else apply();
                        return;
                    }
                    float f = readExpansionFraction();
                    sampleHeaderAlpha(f);
                    updateDonorGate(f);
                    apply();
                    if (sTempHidden || sClosePending || sCollapsing) {
                        if (Math.abs(sFollowAlpha - sLoggedFollow) > 0.01f
                                && now - sLoggedFollowAt >= 100L) {
                            sLoggedFollow = sFollowAlpha;
                            sLoggedFollowAt = now;
                            log( "tf f=" + f
                                    + " fa=" + sFollowAlpha
                                    + " ga=" + sGateAlpha
                                    + " vis=" + sGateVisible
                                    + " p1=" + (sPanels[1] != null
                                    ? (sPanels[1].getVisibility() + "/" + sPanels[1].getAlpha()) : "-")
                                    + " hdr=" + (sNativeHeader != null
                                    ? (sNativeHeader.getVisibility() + "/"
                                    + sNativeHeader.getAlpha() + "/"
                                    + sNativeHeader.isAttachedToWindow()) : "null")
                                    + "\n");
                        }
                    }
                    if (sClosePending || sCollapsing) {
                        sGateLogTick++;
                        if ((sGateLogTick & 3) == 1) {
                            log( "gate f=" + f
                                    + " a=" + sGateAlpha + " fa=" + sFollowAlpha
                                    + " vis=" + sGateVisible + " act=" + sGateActive
                                    + " y=" + sGateEntryY + " p1=" + (sPanels[1] != null
                                    ? (sPanels[1].getVisibility() + "/" + sPanels[1].getAlpha()) : "-")
                                    + " rail=" + (sRail != null
                                    ? (sRail.getVisibility() + "/" + sRail.getAlpha()) : "-")
                                    + "\n");
                        }
                    }
                    if (sGateActive && ((f > 0.02f && f < 0.995f)
                            || sGateAnim != null
                            || (f >= 0.995f && sGateAlpha < 0.999f)
                            || sCollapsing
                            || (f <= 0.02f && sLowTicks < 10))) {
                        wakeGateLoop();
                    }
                }
            };

    private static void wakeGateLoop() {
        if (!sGateActive || sHost == null || sGateFramePosted) return;
        attachQsWindow();
        sGateFramePosted = true;
        Choreographer.getInstance().postFrameCallback(GATE_FRAME);
    }

    private static void stopGateLoop() {
        if (sGateFramePosted) {
            Choreographer.getInstance().removeFrameCallback(GATE_FRAME);
            sGateFramePosted = false;
        }
    }

    private static void raiseSelectedPanel() {
        if (sHost == null || sPage == 0) return;
        try {
            FrameLayout panel = sPanels[sPage];
            if (panel != null) {
                panel.bringToFront();
                panel.setTranslationZ(48f);
            }
            if (sRail != null) {
                sRail.bringToFront();
                sRail.setTranslationZ(64f);
            }
        } catch (Throwable ignored) {}
    }

    private static void sinkPanels() {
        for (int k = 1; k < NP; k++) {
            FrameLayout panel = sPanels[k];
            if (panel == null) continue;
            try { panel.setTranslationZ(-16f); } catch (Throwable ignored) {}
        }
    }

    // ══════════════════════════════════════════════════════════════
    //  切页
    // ══════════════════════════════════════════════════════════════

    private static int restOffset(int k) {
        if (k == sPage) return 0;
        return ((sPage < k) || (sPage == 2 && k == 0)) ? 1 : -1;
    }

    // ── 弹性动效：照抄原模块 QsToolbar 的 springY / springStretch 曲线 ──
    private static final float[] sStretch = new float[NP];
    private static final float[] sStart = new float[NP];
    private static final float[] sEnd = new float[NP];
    private static final float[] sStartStretch = new float[NP];
    private static final float[] sAlpha = {1f, 0f, 0f};
    private static float[][] sConv;

    private static final int[] OFF_A = {1111, 1090, 1020, 932, 863, 734, 519, 434, 396, 330, 253, 197, 170, 159, 142, 124, 116, 114, 114, 116, 118, 122, 125, 128, 130, 132, 135, 137, 139, 140, 142, 143, 145, 146, 147, 148, 149, 149, 150, 150, 150, 151, 151};
    private static final int[] STR_A = {1740, 1723, 1658, 1572, 1504, 1382, 1179, 1100, 1065, 1002, 932, 880, 855, 845, 828, 809, 798, 791, 785, 780, 776, 772, 770, 770, 770, 770, 771, 772, 774, 774, 776, 776, 777, 778, 779, 779, 780, 780, 780, 780, 780, 780, 780};
    private static final int[] OFF_B = {1157, 1136, 1066, 966, 846, 710, 596, 496, 352, 329, 290, 243, 220, 201, 187, 177, 168, 165, 165, 166, 168, 173, 176, 180, 181, 183, 185, 187, 188, 189, 190, 191, 192, 192, 193, 194, 195, 195, 196, 196, 196, 196, 197};
    private static final int[] STR_B = {1787, 1770, 1707, 1613, 1501, 1375, 1267, 1170, 1030, 1008, 970, 923, 901, 883, 868, 857, 843, 837, 831, 827, 824, 820, 819, 818, 817, 817, 818, 819, 819, 820, 821, 822, 823, 823, 824, 824, 825, 825, 825, 826, 826, 826, 827};
    private static final float[] EASE = {0.0f, 0.017f, 0.067f, 0.16f, 0.25f, 0.39f, 0.55f, 0.66f, 0.72f, 0.79f, 0.87f, 0.94f, 0.985f, 1.0f};

    private static float tableFilter(int[] a, int i) {
        int len = a.length - 1;
        int m = Math.max(0, Math.min(len, i));
        return (a[Math.max(0, m - 2)] + a[Math.max(0, m - 1)] * 4 + a[m] * 6
                + a[Math.min(len, m + 1)] * 4 + a[Math.min(len, m + 2)]) / 16f;
    }

    private static float[] converted(int[] off, int[] str, int which) {
        if (sConv == null) sConv = new float[4][];
        int i2 = (off == OFF_B ? 2 : 0) + which;
        if (sConv[i2] != null) return sConv[i2];
        int len = off.length, last = len - 1;
        int i4 = off[last];
        float f = str[last] - i4;
        float[] fa = new float[len], fb = new float[len];
        for (int i5 = 0; i5 < len; i5++) {
            float fo = tableFilter(off, i5);
            fb[i5] = ((tableFilter(str, i5) - fo) - f) / f;
            fa[i5] = ((fo - i4) + ((480 - i4) * fb[i5])) / 960f;
        }
        fa[0] = 1f; fa[last] = 0f; fb[0] = 0f; fb[last] = 0f;
        int i6 = i2 & ~1;
        sConv[i6] = fa; sConv[i6 + 1] = fb;
        return sConv[i2];
    }

    private static float tableSample(float[] a, int i, float f) {
        return i >= a.length - 1 ? a[a.length - 1] : a[i] + (a[i + 1] - a[i]) * f;
    }

    private static float easeAt(float f) {
        if (f <= 0f) return 0f;
        if (f >= 1f) return 1f;
        float scaled = f * (EASE.length - 1);
        int i = Math.min(EASE.length - 2, (int) scaled);
        return tableSample(EASE, i, scaled - i);
    }

    private static float targetStretchAt(int target, float f) {
        if (f <= 0f) return 0f;
        if (f >= 1f) return 0f;
        int[] off = target == 1 ? OFF_B : OFF_A;
        int[] str = target == 1 ? STR_B : STR_A;
        float scaled = f * (off.length - 1);
        int i = Math.min(off.length - 2, (int) scaled);
        float frac = scaled - i;
        float b = tableSample(converted(off, str, 1), i, frac);
        float e = tableSample(EASE, i, frac);
        return Math.max(0f, b * e);
    }

    /** 每帧采样：目标页 springY→0，原页 →-dir，越界页保持；同时叠加 0~0.075 的纵向拉伸。 */
    private static void springSample(float f) {
        if (f >= 1f) {
            for (int i = 0; i < NP; i++) {
                sTy[i] = sEnd[i];
                sStretch[i] = 0f;
                sAlpha[i] = (i == sPage) ? 1f : 0f;
            }
            return;
        }
        int[] off = sPage == 1 ? OFF_B : OFF_A;
        int[] str = sPage == 1 ? STR_B : STR_A;
        float len = f * (off.length - 1);
        int idx = (int) len;
        float frac = len - idx;
        float a = tableSample(converted(off, str, 0), idx, frac);
        float b = tableSample(converted(off, str, 1), idx, frac);
        float e = tableSample(EASE, idx, frac);
        float inv = 1f - e;
        for (int i = 0; i < NP; i++) {
            if (i == sPage) {
                sTy[i] = sStart[i] * a;
                sStretch[i] = sStartStretch[i] * inv + Math.abs(sStart[i]) * b * e;
            } else {
                sTy[i] = inv == 0f ? sEnd[i] : sStart[i] + (sEnd[i] - sStart[i]) * e;
                sStretch[i] = sStartStretch[i] * inv
                        + 0.075f * e * inv * Math.min(1f, Math.abs(sEnd[i] - sStart[i]));
            }
            float visible = 1f - Math.min(1f, Math.abs(sTy[i]));
            sAlpha[i] = visible * visible * (3f - 2f * visible);
        }
    }

    /** 每个原生子 View 的 [我们上次写入的 translationY, 基准 translationY]。
     *  系统（vivo 自己的展开/收起动画）会把子 View 的 translationY 清回 0，
     *  这时不能再用 `actual - cur` 反推基准（会把基准算成 -H，切回第 1 页时整页跑到屏外）。 */
    private static final WeakHashMap<View, float[]> sBaseRec = new WeakHashMap<>();
    private static final WeakHashMap<View, float[]> sBaseScaleRec = new WeakHashMap<>();
    private static final WeakHashMap<View, float[]> sBaseAlphaRec = new WeakHashMap<>();
    private static float[] sBaseSx;
    private static float[] sBaseSy;

    private static void captureNative() {
        ensureNativeHeader();
        attachQsWindow();
        ArrayList<View> kids = new ArrayList<>();
        int n = sHost.getChildCount();
        for (int i = 0; i < n; i++) {
            View c = sHost.getChildAt(i);
            if (c == sRail || c == sPanels[1] || c == sPanels[2]
                    || c == sNativeHeader) continue;
            kids.add(c);
        }
        sNative = kids.toArray(new View[0]);
        sBaseTy = new float[sNative.length];
        sBaseSx = new float[sNative.length];
        sBaseSy = new float[sNative.length];
        int H = sHost.getHeight();
        float cur = H > 0 ? sTy[0] * H : 0f;
        for (int i = 0; i < sNative.length; i++) {
            View v = sNative[i];
            float actual = v.getTranslationY();
            float[] rec = sBaseRec.get(v);
            float base;
            if (rec == null) {
                base = actual - cur;                 // 第一次见：按当前位移反推
            } else if (Math.abs(actual - rec[0]) > 0.5f) {
                base = actual;                       // 被别人改过 → 以实际值为新基准
            } else {
                base = rec[1];                       // 还是我们上次写进去的值 → 沿用
            }
            sBaseTy[i] = base;
            if (rec == null) { rec = new float[2]; sBaseRec.put(v, rec); }
            rec[0] = actual;
            rec[1] = base;

            float actualSx = v.getScaleX();
            float actualSy = v.getScaleY();
            float[] srec = sBaseScaleRec.get(v);
            float baseSx;
            float baseSy;
            if (srec == null) {
                baseSx = actualSx;
                baseSy = actualSy;
                srec = new float[4];
                sBaseScaleRec.put(v, srec);
            } else if (Math.abs(actualSx - srec[0]) > 0.002f
                    || Math.abs(actualSy - srec[1]) > 0.002f) {
                baseSx = actualSx;
                baseSy = actualSy;
            } else {
                baseSx = srec[2];
                baseSy = srec[3];
            }
            sBaseSx[i] = baseSx;
            sBaseSy[i] = baseSy;
            srec[0] = actualSx;
            srec[1] = actualSy;
            srec[2] = baseSx;
            srec[3] = baseSy;
        }
    }

    private static void select(int to) {
        if (sHost == null || to < 0 || to >= NP || to == sPage) return;
        int from = sPage;
        captureNative();
        sGen++;
        int dir = ((from < to) || (from == 2 && to == 0)) ? 1 : -1;
        for (int k = 0; k < NP; k++) {
            boolean off = Math.abs(sTy[k]) >= 1f;
            if (k == to && off) sTy[k] = dir;
            sStart[k] = sTy[k];
            sStartStretch[k] = sStretch[k];
            if (k == to) sEnd[k] = 0f;
            else if (off) sEnd[k] = sStart[k];
            else sEnd[k] = -dir;
        }
        sAlpha[from] = 1f;
        sAlpha[to] = 0f;
        sPage = to;
        for (int k = 1; k < NP; k++) {
            if (sPanels[k] != null) sPanels[k].setVisibility(View.VISIBLE);
        }
        animateRailSelection();
        if (sPage == 1) CcMusicPage.onVisible(true);
        else CcMusicPage.onVisible(false);
        if (sPage == 2) CcSevenPage.refresh(sHost.getContext());

        if (sAnim != null) sAnim.cancel();
        runSpring();
        log( "select " + from + "->" + to + "\n");
    }

    private static void animateRailSelection() {
        for (int i = 0; i < NP; i++) {
            ImageView button = sBtns[i];
            if (button == null) continue;
            float target = i == sPage ? 1f : IDLE[i];
            button.animate().cancel();
            if (i == sPage) {
                button.animate().alpha(target).setDuration(33L)
                        .setInterpolator(new DecelerateInterpolator(1.25f)).start();
            } else {
                button.animate().alpha(target).setDuration(250L)
                        .setInterpolator(t -> t * t * (3f - 2f * t)).start();
            }
        }
    }

    /** 跟手拖动：当前页跟着手指走，相邻页同时从屏外跟进来。 */
    private static void drag(MotionEvent ev) {
        if (sHost == null) return;
        if (sAnim != null) {
            sGen++;
            sAnim.cancel();
            sAnim = null;
        }
        if (sNative == null || sNative.length == 0) {
            captureNative();
        }
        int H = sHost.getHeight();
        if (H <= 0) return;
        float dy = ev.getY() - sDownY;
        sLastDragY = ev.getY();
        long now = ev.getEventTime();
        if (sLastMoveAt != 0L) {
            long dt = now - sLastMoveAt;
            if (dt > 0L && dt < 200L) {
                float inst = Math.abs(ev.getY() - sPrevDragY) / dt;
                sVelSmooth = sVelSmooth * 0.35f + inst * 0.65f;
            }
        }
        sPrevDragY = ev.getY();
        sLastMoveAt = now;
        float f = dy / H;
        if (f > 1f) f = 1f;
        if (f < -1f) f = -1f;
        for (int k = 0; k < NP; k++) {
            sTy[k] = restOffset(k);
            sStretch[k] = 0f;
            sAlpha[k] = (k == sPage) ? 1f : 0f;
        }
        if (f < 0f) {
            int nx = sPage + 1;
            if (nx < NP) { sTy[sPage] = f; sTy[nx] = 1f + f; }
            else { sTy[sPage] = f * 0.12f; }   // 最后一页：阻尼跟手，不切页
        } else {
            int pv = sPage - 1;
            if (pv >= 0) { sTy[sPage] = f; sTy[pv] = -1f + f; }
        }
        float q = Math.min(1f, Math.abs(f));
        float e = (float) Math.sqrt(q);
        float edgeStretch = 0.12f * e;
        sStretch[sPage] = edgeStretch;
        if (f < 0f && sPage + 1 < NP) {
            sStretch[sPage + 1] = Math.max(targetStretchAt(sPage + 1, q), 0.08f * e);
        } else if (f > 0f && sPage > 0) {
            sStretch[sPage - 1] = Math.max(targetStretchAt(sPage - 1, q), 0.08f * e);
        } else if (f < 0f) {
            sStretch[sPage] = 0.08f * e;
        }
        for (int k = 0; k < NP; k++) {
            float visible = 1f - Math.min(1f, Math.abs(sTy[k]));
            sAlpha[k] = visible * visible * (3f - 2f * visible);
        }
        apply();
        wakeDragLoop();
        if (!sDragLogged && Math.abs(f) > 0.02f) {
            sDragLogged = true;
            log( "drag f=" + f + " p=" + sPage
                    + " ty=" + sTy[0] + "," + sTy[1] + "," + sTy[2]
                    + " st=" + sStretch[0] + "," + sStretch[1] + "," + sStretch[2]
                    + " nat=" + (sNative != null && sNative.length > 0
                        ? (sNative[0].getTranslationY() + "," + sNative[0].getScaleX() + "," + sNative[0].getScaleY()) : "none")
                    + "\n");
        }
    }

    /** 松手未到阈值 / 越界：从当前跟手位置弹回原页。 */
    private static void springBack() {
        if (sHost == null) return;
        captureNative();
        sGen++;
        if (sAnim != null) sAnim.cancel();
        int to = sPage;
        for (int k = 0; k < NP; k++) {
            sStart[k] = sTy[k];
            sStartStretch[k] = sStretch[k];
            sEnd[k] = (k == to) ? 0f : restOffset(k);
        }
        for (int k = 0; k < NP; k++) sAlpha[k] = (k == to) ? 1f : 0f;
        runSpring();
        log( "springBack p=" + sPage + "\n");
    }

    private static void runSpring() {
        final int gen = sGen;
        sAnim = ValueAnimator.ofFloat(0f, 1f);
        sAnim.setDuration(700L);
        sAnim.setInterpolator(new android.view.animation.LinearInterpolator());
        sAnim.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override public void onAnimationUpdate(ValueAnimator a) {
                if (gen != sGen) return;
                springSample((Float) a.getAnimatedValue());
                apply();
            }
        });
        sAnim.addListener(new AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(Animator a) {
                if (gen == sGen) settle();
            }
        });
        sAnim.start();
    }

    /** 边界弹性回弹：不切页，当前页被拉一点再弹回（第 3 页上滑用）。 */
    private static void bounce(int k, int sign) {
        if (sHost == null || k < 0 || k >= NP) return;
        captureNative();
        sGen++;
        final int gen = sGen;
        if (sAnim != null) sAnim.cancel();
        final int kk = k;
        final int sg = sign;
        sAnim = ValueAnimator.ofFloat(0f, 1f);
        sAnim.setDuration(340L);
        sAnim.setInterpolator(new android.view.animation.LinearInterpolator());
        sAnim.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override public void onAnimationUpdate(ValueAnimator a) {
                if (gen != sGen) return;
                float f = (Float) a.getAnimatedValue();
                float e = (float) Math.sin(Math.PI * f);   // 0→1→0，带一点回弹
                for (int i = 0; i < NP; i++) {
                    sTy[i] = (i == sPage) ? 0f : restOffset(i);   // 其它页保持静止位置，不能归零
                    sStretch[i] = 0f;
                }
                sTy[kk] = sg * 0.055f * e;
                sStretch[kk] = 0.028f * e;
                for (int i = 0; i < NP; i++) {
                    float visible = 1f - Math.min(1f, Math.abs(sTy[i]));
                    sAlpha[i] = visible * visible * (3f - 2f * visible);
                }
                apply();
            }
        });
        sAnim.addListener(new AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(Animator a) {
                if (gen == sGen) settle();
            }
        });
        sAnim.start();
        log( "bounce k=" + k + " sign=" + sign + "\n");
    }

    private static void settle() {
        sAnim = null;
        for (int k = 0; k < NP; k++) {
            sTy[k] = (k == sPage) ? 0f : restOffset(k);
            sStretch[k] = 0f;
            sAlpha[k] = (k == sPage) ? 1f : 0f;
        }
        if (sPage == 0) sinkPanels();
        else raiseSelectedPanel();
        apply();
        log( "settle p=" + sPage
                + " ty=" + sTy[0] + "," + sTy[1] + "," + sTy[2]
                + " base0=" + (sBaseTy != null && sBaseTy.length > 0 ? sBaseTy[0] : -1f)
                + " nat=" + (sNative != null && sNative.length > 0 ? sNative[0].getTranslationY() : -1f)
                + " v1=" + (sPanels[1] != null ? sPanels[1].getVisibility() : -9)
                + " v2=" + (sPanels[2] != null ? sPanels[2].getVisibility() : -9) + "\n");
    }

    private static void apply() {
        if (sHost == null) return;
        int H = sHost.getHeight();
        if (H <= 0) return;
        if (sNative != null) {
            float sx = 1f / (1f + sStretch[0]);
            float sy = 1f + sStretch[0];
            for (int i = 0; i < sNative.length; i++) {
                try {
                    float want = sBaseTy[i] + sTy[0] * H;
                    View v = sNative[i];
                    v.setTranslationY(want);
                    if (v.getWidth() > 0 && v.getHeight() > 0) {
                        v.setPivotX(v.getWidth() * 0.5f);
                        v.setPivotY(v.getHeight() * 0.5f);
                    }
                    float wantSx = sBaseSx != null && i < sBaseSx.length ? sBaseSx[i] * sx : sx;
                    float wantSy = sBaseSy != null && i < sBaseSy.length ? sBaseSy[i] * sy : sy;
                    v.setScaleX(wantSx);
                    v.setScaleY(wantSy);
                    applyNativeAlpha(v, sAlpha[0]);
                    float[] rec = sBaseRec.get(sNative[i]);
                    if (rec != null) rec[0] = want;
                    float[] srec = sBaseScaleRec.get(v);
                    if (srec != null) {
                        srec[0] = wantSx;
                        srec[1] = wantSy;
                    }
                } catch (Throwable ignored) {}
            }
        }
        boolean gateShown = sGateActive && sGateVisible;
        boolean moving = (sAnim != null && sAnim.isRunning()) || sState == 2;
        for (int k = 1; k < NP; k++) {
            View p = sPanels[k];
            if (p == null) continue;
            if (!gateShown || (!moving && k != sPage)) {
                if (p.getVisibility() != View.GONE) p.setVisibility(View.GONE);
                continue;
            }
            if (p.getVisibility() != View.VISIBLE) p.setVisibility(View.VISIBLE);
            if (p.getWidth() > 0 && p.getHeight() > 0) {
                p.setPivotX(p.getWidth() * 0.5f);
                p.setPivotY(p.getHeight() * 0.5f);
            }
            p.setTranslationY(sTy[k] * H + sGateEntryY);
            p.setScaleX(1f / (1f + sStretch[k]));
            p.setScaleY(1f + sStretch[k]);
            p.setAlpha(Math.max(0f, Math.min(1f, sAlpha[k] * sGateAlpha * sFollowAlpha)));
        }
        if (sRail != null) {
            if (!gateShown) {
                if (sRail.getVisibility() != View.GONE) sRail.setVisibility(View.GONE);
            } else {
                if (sRail.getVisibility() != View.VISIBLE) sRail.setVisibility(View.VISIBLE);
                sRail.setTranslationY(sGateEntryY);
                sRail.setAlpha(Math.max(0f, Math.min(1f, sGateAlpha * sFollowAlpha)));
            }
        }
        // 长按连接区呼出的面板打开时：遮住原生内容（状态栏/组件）与右侧栏。
        if (sConnPanel != null && sConnPanel.getVisibility() == View.VISIBLE) {
            applyConnMask();
        }
    }

    private static void applyNativeAlpha(View v, float transitionAlpha) {
        float actual = v.getAlpha();
        float[] rec = sBaseAlphaRec.get(v);
        float base;
        if (rec == null) {
            base = transitionAlpha >= 0.999f ? actual : 1f;
            rec = new float[2];
            sBaseAlphaRec.put(v, rec);
        } else if (Math.abs(actual - rec[0]) > 0.002f) {
            base = transitionAlpha >= 0.999f ? actual : rec[1];
        } else {
            base = rec[1];
        }
        float want = Math.max(0f, Math.min(1f, base * transitionAlpha));
        v.setAlpha(want);
        rec[0] = want;
        rec[1] = base;
    }

    // ══════════════════════════════════════════════════════════════
    //  触摸：上下滑动切页
    // ══════════════════════════════════════════════════════════════

    private static boolean inRail(MotionEvent ev) {
        if (sRail == null || sRail.getVisibility() != View.VISIBLE) return false;
        int[] loc = new int[2];
        sRail.getLocationOnScreen(loc);
        float rx = ev.getRawX(), ry = ev.getRawY();
        return rx >= loc[0] && rx <= loc[0] + sRail.getWidth()
                && ry >= loc[1] && ry <= loc[1] + sRail.getHeight();
    }

    /** 锁轴时给宿主发一个坐标换算正确的合成 CANCEL（照抄原模块 QsToolbar 3865–3873）：
     *  不发的话原生容器会一直停在“手势进行中”，后面就表现为卡住/自己收起。 */
    private static void cancelHost(MotionEvent ev) {
        try {
            sRouting = true;
            MotionEvent c = MotionEvent.obtain(ev);
            c.setAction(MotionEvent.ACTION_CANCEL);
            int[] loc = new int[2];
            sHost.getLocationOnScreen(loc);
            c.offsetLocation((ev.getRawX() - loc[0]) - ev.getX(),
                             (ev.getRawY() - loc[1]) - ev.getY());
            sHost.dispatchTouchEvent(c);
            c.recycle();
        } catch (Throwable ignored) {
        } finally {
            sRouting = false;
        }
    }

    /** 锁轴时只给“手指按住的那个子 View”发 CANCEL（不是发给宿主）：
     *  发给宿主的话原生容器会当成收起手势，整个控制中心立刻合上（实测 select 后 visible=false）；
     *  只发给子 View 才能既清掉按压态、又不动容器。 */
    private static void cancelTouch(MotionEvent ev) {
        try {
            sRouting = true;
            View child = hitChild(sHost, ev.getX(), ev.getY(), 0);
            if (child == null || child instanceof ViewGroup) return;
            MotionEvent c = MotionEvent.obtain(ev);
            c.setAction(MotionEvent.ACTION_CANCEL);
            int[] loc = new int[2];
            child.getLocationOnScreen(loc);
            c.offsetLocation((ev.getRawX() - loc[0]) - ev.getX(),
                             (ev.getRawY() - loc[1]) - ev.getY());
            child.dispatchTouchEvent(c);
            c.recycle();
        } catch (Throwable ignored) {
        } finally {
            sRouting = false;
        }
    }

    private static View hitChild(ViewGroup g, float x, float y, int depth) {
        if (g == null || depth > 20) return null;
        for (int i = g.getChildCount() - 1; i >= 0; i--) {
            View c = g.getChildAt(i);
            if (c.getVisibility() != View.VISIBLE) continue;
            if (c == sRail || c == sPanels[1] || c == sPanels[2]) continue;
            float lx = x - c.getLeft() - c.getTranslationX();
            float ly = y - c.getTop() - c.getTranslationY();
            if (lx < 0 || ly < 0 || lx >= c.getWidth() || ly >= c.getHeight()) continue;
            if (c instanceof ViewGroup) {
                View inner = hitChild((ViewGroup) c, lx + c.getScrollX(), ly + c.getScrollY(), depth + 1);
                if (inner != null) return inner;
            }
            return c;
        }
        return null;
    }

    private static boolean sRailDown;
    private static int sRailIdx = -1;

    private static int railIndex(MotionEvent ev) {
        if (sRail == null) return -1;
        int[] loc = new int[2];
        sRail.getLocationOnScreen(loc);
        float ry = ev.getRawY() - loc[1];
        if (ry < 0 || ry > sRail.getHeight()) return -1;
        int n = sRail.getChildCount();
        for (int i = 0; i < n; i++) {
            View c = sRail.getChildAt(i);
            int top = c.getTop();
            if (ry >= top && ry < top + c.getHeight()) return i;
        }
        return -1;
    }

    private static boolean hitView(View v, MotionEvent ev) {
        if (v == null || !v.isShown() || v.getWidth() <= 0 || v.getHeight() <= 0) return false;
        int[] loc = new int[2];
        v.getLocationOnScreen(loc);
        float rx = ev.getRawX(), ry = ev.getRawY();
        return rx >= loc[0] && rx < loc[0] + v.getWidth()
                && ry >= loc[1] && ry < loc[1] + v.getHeight();
    }

    /** 七合一弹出面板：手指落在某个磁贴（或磁贴内子视图）上 → true；落在空白处 → false。 */
    private static boolean connPanelHitControl(View v, MotionEvent ev, int depth) {
        if (v == null || depth > 12 || !v.isShown() || v.getWidth() <= 0 || v.getHeight() <= 0) return false;
        if (v != sConnPanel && v != sConnInner && v.isClickable() && hitView(v, ev)) return true;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            int n = Math.min(g.getChildCount(), 80);
            for (int i = 0; i < n; i++) {
                if (connPanelHitControl(g.getChildAt(i), ev, depth + 1)) return true;
            }
        }
        return false;
    }

    /** 原模块 nativeSliderHitDfs：落在原生亮度/音量滑条（及其详情层）上就不接管滑动。 */
    private static boolean sliderHit(View v, MotionEvent ev, int depth) {
        if (v == null || depth > 14) return false;
        try {
            String n = v.getClass().getName();
            if ((n.contains("SeekBar") || n.contains("Slider") || n.contains("Brightness") || n.contains("Volume")
                    || n.endsWith("VivoMergeQsBrightnessSlider") || n.endsWith("BrightnessVolumeGroupBridgeContainer")
                    || n.endsWith("VivoQSFooterView") || n.endsWith("VivoQsBrightnessSeekBar")
                    || n.endsWith("VivoQsVolumeSeekBar") || n.endsWith("VivoQsBrightnessDetail")
                    || n.endsWith("VivoQsBarDetail") || n.endsWith("VivoQsBrightnessDetailSeekBar")
                    || n.endsWith("VivoQsDetailSeekBarContainer") || n.endsWith("BaseDetailLayout")
                    || n.endsWith("DetailAnimView"))
                    && v.isShown() && hitView(v, ev)) return true;
            if (v instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) v;
                int n2 = Math.min(g.getChildCount(), 80);
                for (int i = 0; i < n2; i++) {
                    View c = g.getChildAt(i);
                    if (c != sRail && c != sPanels[1] && c != sPanels[2]
                            && sliderHit(c, ev, depth + 1)) return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /** 原模块 detailPageShown：亮度/音量详情层展开时不接管。 */
    private static boolean detailShown(View v, int depth) {
        if (v == null || depth > 14) return false;
        try {
            String n = v.getClass().getName();
            if ((n.endsWith("VivoQsBrightnessDetail") || n.endsWith("VivoQsBarDetail")
                    || n.endsWith("BaseDetailLayout"))
                    && v.isShown() && v.getWidth() > 0 && v.getHeight() > 0) return true;
            if (v instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) v;
                int n2 = Math.min(g.getChildCount(), 80);
                for (int i = 0; i < n2; i++) {
                    View c = g.getChildAt(i);
                    if (c != sRail && c != sPanels[1] && c != sPanels[2]
                            && detailShown(c, depth + 1)) return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    // sState: 0=未接管  1=已接管未锁轴  2=竖向锁定(吞事件)  3=横向/放弃(交还原生)
    private static boolean route(MotionEvent ev) {
        if (sRouting) return false;
        if (sHost == null || !sShown || sRail == null
                || sRail.getVisibility() != View.VISIBLE) return false;
        try {
            DisplayMetrics dm = sHost.getResources().getDisplayMetrics();
            final float d = dm.density > 0 ? dm.density : 3f;
            final float W = dm.widthPixels, Hp = dm.heightPixels;
            final int action = ev.getActionMasked();
            final float x = ev.getX(), y = ev.getY();
            final float rx = ev.getRawX(), ry = ev.getRawY();

            // ── 面板被外部点击关闭后，剩余手势全部吞掉 ──
            if (sConnSweep) {
                if (action == MotionEvent.ACTION_DOWN) {
                    // 上一次手势丢了 UP（被系统打断）：新的一次按下正常处理。
                    sConnSweep = false;
                } else {
                    if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                        sConnSweep = false;
                    }
                    return true;
                }
            }

            // ── 七合一面板开着时：先处理关闭/放行，再走其它分支 ──
            // 命中磁贴 → 放行给磁贴；命中面板空白或面板外 → 关闭并消费。
            if (sConnPanel != null && sConnPanel.getVisibility() == View.VISIBLE
                    && action == MotionEvent.ACTION_DOWN) {
                // 面板接管这次手势：清掉残留的滑动状态，避免磁贴点击被拖拽逻辑抢走。
                sState = 0;
                if (SystemClock.uptimeMillis() - sConnJustOpenedAt < 250L) {
                    return true;
                }
                // 面板还没完成首次布局（width/height 为 0）：不做命中判断，避免误关。
                if (sConnPanel.getWidth() <= 0 || sConnPanel.getHeight() <= 0) {
                    return true;
                }
                if (connPanelHitControl(sConnPanel, ev, 0)) {
                    return false;
                }
                log( "conn panel close by outside tap\n");
                sConnSweep = true;
                closeConnPanel();
                return true;
            }

            if (action == MotionEvent.ACTION_DOWN) {
                sState = 0;
                sDownX = x;
                sDownY = y;
                sLastDragY = y;
                sPrevDragY = y;
                sVelSmooth = 0f;
                sLastMoveAt = 0L;
                sDragLogged = false;
                sDownAt = ev.getEventTime();
                sSwipePage = sPage;
                sRailDown = false;
                sRailIdx = -1;
                sBlankTapArmed = false;
                if (sPage == 1 || sPage == 2) {
                    if (sPanels[sPage] != null
                            && sPanels[sPage].getVisibility() == View.VISIBLE
                            && !blankTapOnControl(sPage, ev)) {
                        sBlankTapArmed = true;
                        sBlankTapX = rx;
                        sBlankTapY = ry;
                        sBlankTapAt = ev.getEventTime();
                        sBlankTapPage = sPage;
                    } else {
                        log( "blankTap skip page=" + sPage
                                + " panel=" + (sPanels[sPage] != null
                                    ? sPanels[sPage].getVisibility() : -1)
                                + " ctrl=" + blankTapOnControl(sPage, ev) + "\n");
                    }
                }
                if (inRail(ev)) {
                    sRailDown = true;
                    sRailIdx = railIndex(ev);
                    return true;   // 页码标志由我们接管，原生容器会把它当外部点击直接收起
                }
                // 长按连接区：自己接管，不走原生详情页（原生那个界面 hook 不到）
                sConnArmed = false;
                sConnDown = false;
                if (sPage == 0 && connAreaHit(ev)) {
                    sConnArmed = true;
                    sConnDown = true;
                    sConnX = rx;
                    sConnY = ry;
                    sConnAt = ev.getEventTime();
                    sHost.postDelayed(sConnLongPress, 500L);
                    log( "conn arm x=" + rx + " y=" + ry + "\n");
                }
                // ── 以下照抄原模块 swipeArm 的放行条件 ──
                if (detailShown(sHost, 0)) return false;
                if (!(rx >= 0.05f * W && rx <= 0.93f * W
                        && ry >= 0.16f * Hp && ry <= 0.85f * Hp)) return false;
                View leaf = hitChild(sHost, x, y, 0);
                boolean sl = sPage == 0 && sliderHit(sHost, ev, 0);
                log( "down x=" + rx + " y=" + ry + " page=" + sPage
                        + " leaf=" + (leaf == null ? "null" : leaf.getClass().getName())
                        + " slider=" + sl + "\n");
                // 第 0 页：右侧 28% 与原生亮度/音量滑条区不接管
                if (sPage == 0 && (rx > 0.72f * W || sl)) return false;
                // 第 1 页：进度条 / 音量条不接管
                if (sPage == 1 && CcMusicPage.barHit(ev)) return false;
                sState = 1;
                return false;
            }
            if (sRailDown) {
                if (action == MotionEvent.ACTION_UP) {
                    int idx = railIndex(ev);
                    if (idx >= 0 && idx == sRailIdx) select(idx);
                    sRailDown = false;
                    return true;
                }
                if (action == MotionEvent.ACTION_CANCEL) sRailDown = false;
                return true;
            }
            // ── 长按连接区：抬起/取消/移动太多都要收掉 ──
            if (sConnDown) {
                if (action == MotionEvent.ACTION_MOVE) {
                    if (Math.max(Math.abs(rx - sConnX), Math.abs(ry - sConnY)) > 14f * d) {
                        sConnDown = false;
                        sConnArmed = false;
                        try { sHost.removeCallbacks(sConnLongPress); } catch (Throwable ignored) {}
                    }
                } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    boolean wasOpen = sConnPanel != null && sConnPanel.getVisibility() == View.VISIBLE;
                    sConnDown = false;
                    sConnArmed = false;
                    try { sHost.removeCallbacks(sConnLongPress); } catch (Throwable ignored) {}
                    if (!wasOpen) return false;
                    // 面板刚由这次长按打开：这次抬起不要关它，吞掉即可。
                    return true;
                }
            }
            if (sBlankTapArmed) {
                if (action == MotionEvent.ACTION_MOVE) {
                    if (Math.max(Math.abs(rx - sBlankTapX), Math.abs(ry - sBlankTapY))
                            > 12f * d) {
                        sBlankTapArmed = false;
                    } else {
                        return false;
                    }
                }
                if (action == MotionEvent.ACTION_CANCEL) {
                    sBlankTapArmed = false;
                    return false;
                }
                if (action == MotionEvent.ACTION_UP) {
                    sBlankTapArmed = false;
                    if (sPage == sBlankTapPage
                            && Math.max(Math.abs(rx - sBlankTapX), Math.abs(ry - sBlankTapY))
                                    <= 12f * d
                            && ev.getEventTime() - sBlankTapAt <= 500L) {
                        collapseToDesktop();
                        return true;
                    }
                    return false;
                }
            }
            if (sState == 0 || sState == 3) return false;
            if (action == MotionEvent.ACTION_CANCEL) {
                boolean wasDragging = sState == 2;
                sState = 0;
                stopDragLoop();
                if (wasDragging) springBack();
                return false;
            }
            if (sState == 2) {
                if (action == MotionEvent.ACTION_MOVE) {
                    drag(ev);
                    return true;
                }
                if (action == MotionEvent.ACTION_UP) {
                    float dy = y - sDownY;
                    float dx = x - sDownX;
                    long dur = Math.max(1L, ev.getEventTime() - sDownAt);
                    float v = Math.abs(dy) / dur;
                    float vEnd = sVelSmooth;
                    int H = sHost.getHeight();
                    float f = H > 0 ? dy / H : 0f;
                    float absF = Math.abs(f);
                    boolean ok = (absF >= 0.30f
                            || (absF >= 0.18f && Math.max(v, vEnd) >= 0.80f)
                            || Math.max(v, vEnd) >= 1.60f)
                            && Math.abs(dy) > 1.25f * Math.abs(dx)
                            && sPage == sSwipePage;
                    sState = 0;
                    stopDragLoop();
                    log( "up dy=" + dy + " v=" + v
                            + " vEnd=" + vEnd + " ok=" + ok + "\n");
                    if (ok && dy < 0f) {
                        // 上滑：0→1→2；第 3 页上滑不循环，只做弹性回弹。
                        if (sPage >= NP - 1) springBack();
                        else select(sPage + 1);
                    } else if (ok) {
                        // 下滑：返回上一页（第 0 页已放行给系统，不会走到这里）
                        if (sPage > 0) select(sPage - 1);
                    } else {
                        springBack();   // 没到阈值：弹回原页
                    }
                    return true;
                }
                return true;
            }
            // sState == 1：已接管，还没锁轴
            float dy = y - sDownY;
            float dx = x - sDownX;
            if (Math.abs(dy) > 6f * d && Math.abs(dy) > 1.25f * Math.abs(dx)) {
                // 第 0 页下滑交给系统原生（保留控制中心原生下拉效果）；
                // 第 1/2 页下滑 = 返回上一页（2↔1↔0 之间要能来回切）。
                if (dy > 0f && sPage == 0) {
                    sState = 3;
                    log( "down pass dy=" + dy + "\n");
                    return false;
                }
                sState = 2;
                log( "lock dy=" + dy + "\n");
                // 锁轴时给宿主发合成 CANCEL（原模块 QsToolbar 3865–3873 的做法），
                // 让原生容器把手势作废，否则它停在“手势进行中”会自己把控制中心收起。
                cancelHost(ev);
                drag(ev);
                return true;
            }
            if (Math.abs(dx) > 12f * d && Math.abs(dx) >= Math.abs(dy)) {
                sState = 3;   // 明显横向：交还原生
                return false;
            }
            return false;
        } catch (Throwable t) {
            log( "route err " + t + "\n");
            sState = 3;
            return false;
        }
    }

    /** 第二/三页面板上的空白点击判定：命中可点击控件或滑条就不算空白。 */
    private static boolean blankTapOnControl(int page, MotionEvent ev) {
        View p = sPanels[page];
        if (p == null) return false;
        return hitClickable(p, ev, 0);
    }

    private static boolean hitClickable(View v, MotionEvent ev, int depth) {
        if (v == null || depth > 12) return false;
        try {
            if (v == sRail || v == sPanels[0] || v == sPanels[1] || v == sPanels[2]) {
                if (depth == 0 && v instanceof ViewGroup) {
                    ViewGroup g = (ViewGroup) v;
                    int n = Math.min(g.getChildCount(), 80);
                    for (int i = 0; i < n; i++) {
                        if (hitClickable(g.getChildAt(i), ev, depth + 1)) return true;
                    }
                }
                return false;
            }
            if (v.isClickable() && hitView(v, ev)) return true;
            if (v instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) v;
                int n = Math.min(g.getChildCount(), 80);
                for (int i = 0; i < n; i++) {
                    if (hitClickable(g.getChildAt(i), ev, depth + 1)) return true;
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    /** 复用系统原生的“收起控制中心”入口，收起完成后由 gate done 归位到第一页。 */
    private static void collapseToDesktop() {
        try {
            if (sHost == null) return;
            Object svc = sHost.getContext().getSystemService("statusbar");
            if (svc == null) return;
            svc.getClass().getMethod("collapsePanels").invoke(svc);
            log( "blankTap collapsePanels\n");
        } catch (Throwable t) {
            log( "collapsePanels FAIL " + t + "\n");
        }
    }
}

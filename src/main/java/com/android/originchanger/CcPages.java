package com.android.originchanger;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.drawable.Drawable;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.PathInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;

import java.lang.reflect.Method;
import java.util.ArrayList;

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

    static final int NP = 3;
    private static final String[] NAMES = {"控制中心", "音乐卡片", "七合一"};
    private static final float[] ICON_W = {37f, 31f, 41f};
    private static final float[] IDLE = {0.45f, 0.41f, 0.425f};

    private static ViewGroup sHost;
    private static LinearLayout sRail;
    private static final ImageView[] sBtns = new ImageView[NP];
    private static final FrameLayout[] sPanels = new FrameLayout[NP];
    private static int sPage = 0;
    private static boolean sShown;
    private static boolean sBuilt;

    private static final float[] sTy = new float[NP];
    private static View[] sNative;
    private static float[] sBaseTy;

    private static ValueAnimator sAnim;
    private static int sGen;

    private static boolean sRouting;
    /** 0 = 未定，1 = 竖滑（我们接管），2 = 放弃（交还原生）。 */
    private static int sState;
    private static float sDownX, sDownY;
    private static long sDownAt;
    private static int sSwipePage;

    private CcPages() {}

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
                    CcFlowProbe.append(MARK, "attach err " + t + "\n");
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
                    CcFlowProbe.append(MARK, "vis err " + t + "\n");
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

            CcFlowProbe.append(MARK, "install ok\n");
        } catch (Throwable t) {
            CcFlowProbe.append(MARK, "install FAIL " + t + "\n");
        }
    }

    // ══════════════════════════════════════════════════════════════
    //  宿主
    // ══════════════════════════════════════════════════════════════

    private static void attach(ViewGroup host) {
        if (host == null) return;
        if (host == sHost && sBuilt) return;
        sHost = host;
        try {
            ClassLoader hcl = host.getClass().getClassLoader();
            CcGlass.setHostClassLoader(hcl);
            CcFlowProbe.append(MARK, "host cls=" + host.getClass().getName()
                    + " cl=" + hcl
                    + " effect=" + (hcl != null && CcGlass.has(hcl)) + "\n");
        } catch (Throwable ignored) {}
        sPage = 0;
        for (int k = 0; k < NP; k++) sTy[k] = k == 0 ? 0f : 1f;
        try {
            build();
            sBuilt = true;
            CcFlowProbe.append(MARK, "attach ok kids=" + host.getChildCount()
                    + " " + host.getWidth() + "x" + host.getHeight() + "\n");
        } catch (Throwable t) {
            CcFlowProbe.append(MARK, "build FAIL " + t + "\n");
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
        sPanels[1].setVisibility(View.GONE);

        sPanels[2] = CcSevenPage.build(ctx);
        host.addView(sPanels[2], 0, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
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
                sRail.setVisibility(View.VISIBLE);
                sRail.animate().alpha(1f).setDuration(180L).start();
                apply();
                if (sPage == 1) CcMusicPage.onVisible(true);
                if (sPage == 2) CcSevenPage.refresh(sHost.getContext());
            } else {
                CcMusicPage.onVisible(false);
                sRail.animate().alpha(0f).setDuration(160L).withEndAction(new Runnable() {
                    @Override public void run() {
                        if (!sShown) sRail.setVisibility(View.GONE);
                    }
                }).start();
                if (sPage != 0) jumpTo(0);
            }
            CcFlowProbe.append(MARK, "visible=" + vis + " page=" + sPage + "\n");
        } catch (Throwable t) {
            CcFlowProbe.append(MARK, "onVisible err " + t + "\n");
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

    /** 每帧采样：目标页 springY→0，原页 →-dir，越界页保持；同时叠加 0~0.075 的纵向拉伸。 */
    private static void springSample(float f) {
        if (f >= 1f) {
            for (int i = 0; i < NP; i++) { sTy[i] = sEnd[i]; sStretch[i] = 0f; }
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
        }
    }

    private static void captureNative() {
        ArrayList<View> kids = new ArrayList<>();
        int n = sHost.getChildCount();
        for (int i = 0; i < n; i++) {
            View c = sHost.getChildAt(i);
            if (c == sRail || c == sPanels[1] || c == sPanels[2]) continue;
            kids.add(c);
        }
        sNative = kids.toArray(new View[0]);
        sBaseTy = new float[sNative.length];
        // 基准要减掉当前已经叠在上面的位移，否则切一次页基准就漂一屏。
        int H = sHost.getHeight();
        float cur = H > 0 ? sTy[0] * H : 0f;
        for (int i = 0; i < sNative.length; i++) {
            sBaseTy[i] = sNative[i].getTranslationY() - cur;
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
        sPage = to;
        for (int k = 1; k < NP; k++) {
            if (sPanels[k] != null) sPanels[k].setVisibility(View.VISIBLE);
        }
        for (int i = 0; i < NP; i++) {
            if (sBtns[i] != null) sBtns[i].setAlpha(i == sPage ? 1f : IDLE[i]);
        }
        if (sPage == 1) CcMusicPage.onVisible(true);
        else CcMusicPage.onVisible(false);
        if (sPage == 2) CcSevenPage.refresh(sHost.getContext());

        if (sAnim != null) sAnim.cancel();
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
        CcFlowProbe.append(MARK, "select " + from + "->" + to + "\n");
    }

    private static void jumpTo(int to) {
        if (sAnim != null) { sAnim.cancel(); sAnim = null; }
        sGen++;
        sPage = to;
        for (int k = 0; k < NP; k++) {
            sTy[k] = (k == sPage) ? 0f : restOffset(k);
            sStretch[k] = 0f;
        }
        apply();
        for (int k = 1; k < NP; k++) {
            if (sPanels[k] != null) sPanels[k].setVisibility(k == sPage ? View.VISIBLE : View.GONE);
        }
        for (int i = 0; i < NP; i++) {
            if (sBtns[i] != null) sBtns[i].setAlpha(i == sPage ? 1f : IDLE[i]);
        }
        if (sPage == 1) CcMusicPage.onVisible(true);
        else CcMusicPage.onVisible(false);
    }

    private static void settle() {
        for (int k = 0; k < NP; k++) {
            sTy[k] = (k == sPage) ? 0f : restOffset(k);
            sStretch[k] = 0f;
        }
        apply();
        for (int k = 1; k < NP; k++) {
            if (sPanels[k] != null) sPanels[k].setVisibility(k == sPage ? View.VISIBLE : View.GONE);
        }
    }

    private static void apply() {
        if (sHost == null) return;
        int H = sHost.getHeight();
        if (H <= 0) return;
        if (sNative != null) {
            float sc = 1f / (1f + sStretch[0]);
            for (int i = 0; i < sNative.length; i++) {
                try {
                    sNative[i].setTranslationY(sBaseTy[i] + sTy[0] * H);
                    sNative[i].setScaleY(sc);
                } catch (Throwable ignored) {}
            }
        }
        for (int k = 1; k < NP; k++) {
            View p = sPanels[k];
            if (p == null) continue;
            p.setTranslationY(sTy[k] * H);
            p.setScaleY(1f + sStretch[k]);
        }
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

            if (action == MotionEvent.ACTION_DOWN) {
                sState = 0;
                sDownX = x;
                sDownY = y;
                sDownAt = ev.getEventTime();
                sSwipePage = sPage;
                sRailDown = false;
                sRailIdx = -1;
                if (inRail(ev)) {
                    sRailDown = true;
                    sRailIdx = railIndex(ev);
                    return true;   // 页码标志由我们接管，原生容器会把它当外部点击直接收起
                }
                // ── 以下照抄原模块 swipeArm 的放行条件 ──
                if (detailShown(sHost, 0)) return false;
                if (!(rx >= 0.05f * W && rx <= 0.93f * W
                        && ry >= 0.16f * Hp && ry <= 0.85f * Hp)) return false;
                View leaf = hitChild(sHost, x, y, 0);
                boolean sl = sPage == 0 && sliderHit(sHost, ev, 0);
                CcFlowProbe.append(MARK, "down x=" + rx + " y=" + ry + " page=" + sPage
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
            if (sState == 0 || sState == 3) return false;
            if (action == MotionEvent.ACTION_CANCEL) {
                sState = 0;
                return false;
            }
            if (sState == 2) {
                if (action == MotionEvent.ACTION_UP) {
                    float dy = y - sDownY;
                    float dx = x - sDownX;
                    long dur = Math.max(1L, ev.getEventTime() - sDownAt);
                    float v = Math.abs(dy) / dur;
                    boolean ok = dy < 0f
                            && (Math.abs(dy) >= 72f * d
                            || (Math.abs(dy) >= 40f * d && v >= 0.35f))
                            && Math.abs(dy) > 1.25f * Math.abs(dx)
                            && sPage == sSwipePage;
                    sState = 0;
                    CcFlowProbe.append(MARK, "up dy=" + dy + " v=" + v + " ok=" + ok + "\n");
                    if (ok) {
                        // 只认上滑：page1→page2→page3→page1 循环，下滑不切页。
                        select((sPage + 1) % NP);
                    }
                    return true;
                }
                return true;
            }
            // sState == 1：已接管，还没锁轴
            float dy = y - sDownY;
            float dx = x - sDownX;
            if (Math.abs(dy) > 6f * d && Math.abs(dy) > 1.25f * Math.abs(dx)) {
                sState = 2;
                CcFlowProbe.append(MARK, "lock dy=" + dy + "\n");
                // 锁轴时给宿主发合成 CANCEL（原模块 QsToolbar 3865–3873 的做法），
                // 让原生容器把手势作废，否则它停在“手势进行中”会自己把控制中心收起。
                cancelHost(ev);
                return true;
            }
            if (Math.abs(dx) > 12f * d && Math.abs(dx) >= Math.abs(dy)) {
                sState = 3;   // 明显横向：交还原生
                return false;
            }
            return false;
        } catch (Throwable t) {
            CcFlowProbe.append(MARK, "route err " + t + "\n");
            sState = 3;
            return false;
        }
    }
}

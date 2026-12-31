package com.android.originchanger;

import android.content.res.Configuration;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * 横屏控制中心「右列（连接中心及以下）整体上移」，使距离顶部状态栏的间距与 iOS 一致。
 *
 * ── 范围（用户 2026-12-28 明确）──────────────────────────────────────
 * 不动：顶部状态栏 / 左列（rvFirst，网络开关+媒体+滑条）
 * 上移：右列 rvSecondContainer（连接中心 + 右侧网格），整体上移，左列不动。
 *
 * ── 实现 ─────────────────────────────────────────────────────────────
 * hook VivoSuperQSContainer.onAttachedToWindow 拿 rvSecondContainer，
 * 给整个 rvSecondContainer 设绝对 translationY = -SHIFT_DP*density（横屏），
 * 竖屏归零。OnPreDraw 里校对系统是否重置（幂等）。
 * 只改绘制偏移，不改 measure / topMargin / cellHeight，因此左列与内部行距全部保持。
 *
 * 依据（反编译 VivoSuperQSContainer.updateLayoutParams$1$1 行 2537-2545）：
 *   rvSecondContainer topMargin = superQsHeaderHeight = vivo_super_qs_tile_header_height_land(50dp=200px)
 * 参考 iOS（wood-window-speed.jpg）：状态栏底→连接中心顶间距 ≈130px；
 * 当前（world-power-shop.jpg）≈370px → 上移 ≈240px（60dp @density4，可调 SHIFT_DP）。
 */
final class CcRightColumnShift {

    private static final String TAG = "CcRightColumnShift";
    static final boolean ENABLED = true;

    /** 上移量（dp）：22dp = 88px，ty = -88，连接中心顶 y≈242（配合状态栏下移后图标底约110，间距≈132px）。 */
    private static final float SHIFT_DP = 22f;
    /** 额外往下移的像素：与 SHIFT_DP=22f(-88px) 配合，净 ty = -88+30 = -58 → 连接中心卡片上沿≈170（对齐 iOS 实测 170）。 */
    private static final float EXTRA_DOWN_PX = 30f;

    private static final String CLS_CTN =
            "com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.VivoSuperQSContainer";
    private static final String MARK = "rightcolshift.mark";

    private CcRightColumnShift() {}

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
                    Field f = ctn.getDeclaredField("rvSecondContainer");
                    f.setAccessible(true);
                    Object rv = f.get(chain.getThisObject());
                    if (rv instanceof ViewGroup) attach((ViewGroup) rv);
                } catch (Throwable t) {
                    CcFlowProbe.append(MARK, "hook err " + t + "\n");
                }
                try {
                    Object rv2 = getFieldAny(chain.getThisObject(), "rvSecond");
                    if (rv2 instanceof ViewGroup) attachTiles((ViewGroup) rv2);
                } catch (Throwable t) {
                    CcFlowProbe.append(MARK, "tiles hook err " + t + "\n");
                }
                return r;
            });
            CcFlowProbe.append(MARK, "install ok, shift rvSecondContainer=-" + SHIFT_DP + "dp(land)\n");
            sink.log(android.util.Log.INFO, TAG, "right column shift installed");
        } catch (Throwable t) {
            CcFlowProbe.append(MARK, "install FAIL " + t + "\n");
            sink.log(android.util.Log.WARN, TAG, "install fail: " + t);
        }
    }

    private static void attach(final ViewGroup rv) {
        rv.getViewTreeObserver().addOnPreDrawListener(
                new ViewTreeObserver.OnPreDrawListener() {
                    @Override
                    public boolean onPreDraw() {
                        apply(rv);
                        return true;
                    }
                });
        rv.post(new Runnable() {
            @Override
            public void run() {
                apply(rv);
            }
        });
    }

    /** 下方磁贴子项额外上移像素：把卡片→磁贴间距从当前 77px 收到 iOS 的 ≈48px，同时使底部磁贴底边对齐左列滑条底边。 */
    private static final float TILES_UP_PX = 0f; // 不再单独偏移磁贴 item，避免 RecyclerView 复用残留及与左列差 6px

    private static Field findField(Class<?> c, String name) {
        while (c != null) {
            try {
                return c.getDeclaredField(name);
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            }
        }
        return null;
    }

    private static Object getFieldAny(Object o, String name) {
        try {
            Field f = findField(o.getClass(), name);
            if (f == null) return null;
            f.setAccessible(true);
            return f.get(o);
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean containsMixIot(View v) {
        if (v == null) return false;
        try {
            int id = v.getId();
            if (id != View.NO_ID) {
                String entry = v.getResources().getResourceEntryName(id);
                if ("mix_iot_container".equals(entry)) return true;
            }
        } catch (Throwable ignored) {}
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                if (containsMixIot(g.getChildAt(i))) return true;
            }
        }
        return false;
    }

    private static long sTileLog = 0L;

    private static void attachTiles(final ViewGroup rv2) {
        rv2.getViewTreeObserver().addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
            @Override
            public boolean onPreDraw() {
                applyTiles(rv2);
                return true;
            }
        });
        rv2.post(new Runnable() {
            @Override
            public void run() { applyTiles(rv2); }
        });
    }

    private static void applyTiles(ViewGroup rv2) {
        try {
            boolean land = rv2.getResources().getConfiguration().orientation
                    == Configuration.ORIENTATION_LANDSCAPE;
            float want = land ? -TILES_UP_PX : 0f;
            int moved = 0;
            int firstTop = Integer.MIN_VALUE;
            for (int i = 0; i < rv2.getChildCount(); i++) {
                View ch = rv2.getChildAt(i);
                if (containsMixIot(ch)) continue; // 连接中心卡片本身不动
                if (Math.abs(ch.getTranslationY() - want) > 0.5f) {
                    ch.setTranslationY(want);
                    moved++;
                }
                if (firstTop == Integer.MIN_VALUE) firstTop = ch.getTop();
            }
            long now = android.os.SystemClock.uptimeMillis();
            if (moved > 0 && now - sTileLog > 2000L) {
                sTileLog = now;
                CcFlowProbe.append(MARK, "tiles item ty -> " + want + " (land=" + land
                        + ", moved=" + moved + ", childTop=" + firstTop + ")\n");
            }
        } catch (Throwable t) {
            CcFlowProbe.append(MARK, "applyTiles err " + t + "\n");
        }
    }

    private static void apply(View rv) {
        boolean land = rv.getResources().getConfiguration().orientation
                == Configuration.ORIENTATION_LANDSCAPE;
        float density = rv.getResources().getDisplayMetrics().density;
        if (!land) {
            if (Math.abs(rv.getTranslationY()) > 0.5f) {
                rv.setTranslationY(0f);
                CcFlowProbe.append(MARK, "rvSecondContainer translationY -> 0 (portrait)\n");
            }
            if (Math.abs(rv.getTranslationX()) > 0.5f) {
                rv.setTranslationX(0f);
            }
            return;
        }
        // 向中心靠拢（iOS 中缝≈56px）：右列向左移 66px
        if (Math.abs(rv.getTranslationX() - (-66f)) > 0.5f) {
            rv.setTranslationX(-66f);
            CcFlowProbe.append(MARK, "rvSecondContainer translationX -> -66.0 (land)\n");
        }
        // 上移量（px）。保护：不超 rvSecondContainer 的 topMargin（否则超出 QS 容器顶，
        // 连接中心被裁切）。topMargin 由 vivo 固定为 superQsHeaderHeight(200px)。
        // 与左列 CcBelowTopShift 严格一致：固定 -58px，绝不随 topMargin 变化（topMargin 在动画/档位切换时会变 0，曾导致 wantTy 在 -58 与 +30 间跳 88px → 右磁贴忽高忽低）
        float wantTy = -58f;
        if (Math.abs(rv.getTranslationY() - wantTy) > 0.5f) {
            rv.setTranslationY(wantTy);
            CcFlowProbe.append(MARK, "rvSecondContainer translationY -> " + wantTy
                    + " (land, fixed)\n");
        }
    }
}

package com.android.originchanger;

import android.graphics.Outline;
import android.graphics.Path;
import android.util.Log;
import android.view.View;
import android.view.ViewOutlineProvider;

import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * 媒体卡圆角 —— 最终方案：替换 media_parent 的 OutlineProvider（layout 后再换）。
 *
 * ══════════════════════════════════════════════════════════════
 * 已确证的事实（2026-12-15 draw 探针，勿再重测）
 * ══════════════════════════════════════════════════════════════
 * 给媒体卡 553x562 整条链的 View.draw() 打点，唯一 clipToOutline=true 的层是：
 *
 *   android.widget.RelativeLayout  clipToOutline=TRUE
 *     outlineProvider = com.originui.core.utils.c
 *     outline         = radius=124.0  rect=[0,0,553,562] alpha=0.99
 *
 * 祖先链确认是媒体卡：
 *   RelativeLayout(553x562) <- RelativeLayout(553x562) <- E(553x562)
 *    <- VivoQsMixMusicContainer(553x562) <- VivoSuperQSTileCustomViewImpl(528x562)
 *    <- GridItemContainer(608x656) <- QSRecycleView(1216x2716)
 *
 * ══════════════════════════════════════════════════════════════
 * 已经证伪的方案（别再试）
 * ══════════════════════════════════════════════════════════════
 * | 方案 | 结果 |
 * |---|---|
 * | VivoQsMixMusicContainer.setCustomRadius 等 | 方法体全是 return-void |
 * | VivoEffectHelper.getRadius() | 只处理 isCircle 分支 |
 * | VivoEffectHelper.tileRadius | 能改（日志读到 112），屏幕不变 |
 * | VivoEffectHelper.resizePath(FFFFFF) | 能改，屏幕不变 |
 * | 全局资源 QsUtils.getFixedDimensionPixelSize | 生效但**全系统共用** |
 * | media_parent 换 GradientDrawable + outline | 被原 provider 覆盖 |
 * | hook setOutlineProvider 直接包装 | 构造期 size=0x0，包装不上 |
 * | hook View.draw + canvas.clipPath | hit 全执行，屏幕不变（硬件层） |
 * | hook d.e(Outline,...) 改 radius | orig=124.0->4.0 传进去了，屏幕不变 |
 * | hook notifySystemFilletChanged | SystemUI ClassLoader 加载期不可见 |
 *
 * ══════════════════════════════════════════════════════════════
 * 本方案：hook View.layout()，layout 完成后再替换 provider
 * ══════════════════════════════════════════════════════════════
 * 前几版都在**构造期**或**绘制期**动手：
 *   · 构造期：getWidth()=0，判断不了是不是媒体卡
 *   · 绘制期：getOutline() 已被调用，RenderNode 已缓存，改了不生效
 *
 * 改成 **layout 之后**：此时尺寸已就绪（553x562 判断得准），
 * 且下一帧还没开始绘制，setOutlineProvider + invalidateOutline 能真正生效。
 *
 * 只认 553x562 + clipToOutline=true + provider 是 originui 的 c，
 * 三重条件确保只动媒体卡。
 */
final class CcMediaOutlineHook {

    private static final String TAG = "CcMediaOutline";

    /** 目标圆角（dp）。28dp 与连接区一致。 */
    private static final float TARGET_DP = 28f;

    /** ⚠ 极端值验证：true 时用 1dp（几乎直角），一眼能看出生效没有。 */
    private static final boolean EXTREME_TEST = true;
    private static final float EXTREME_DP = 1f;

    /** 媒体卡尺寸（像素）。 */
    private static final int CARD_W = 553;
    private static final int CARD_H = 562;

    private static int replacedCount;
    private static int layoutProbe;

    private CcMediaOutlineHook() {}

    static void install(final XposedInterface xposed, final ClassLoader cl,
                        final CcBigCardCorner.LogSink sink) {
        if (xposed == null) return;
        try {
            // ── hook View.layout(int,int,int,int) ──
            Class<?> viewCls = Class.forName("android.view.View", false, cl);
            Method layout = viewCls.getDeclaredMethod("layout",
                    int.class, int.class, int.class, int.class);
            layout.setAccessible(true);

            xposed.hook(layout).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object result = chain.proceed();
                    try {
                        Object self = chain.getThisObject();
                        if (self instanceof View) {
                            View v = (View) self;
                            if (isMediaCard(v)) {
                                replaceProvider(v);
                            }
                        }
                    } catch (Throwable t) {
                        Safety.fail("media-outline-layout", t);
                    }
                    return result;
                }
            });

            sink.log(Log.INFO, TAG, "installed (hook View.layout), target="
                    + (EXTREME_TEST ? EXTREME_DP : TARGET_DP) + "dp"
                    + (EXTREME_TEST ? " [EXTREME]" : ""));
            markText("installed", "ok dp=" + (EXTREME_TEST ? EXTREME_DP : TARGET_DP)
                    + " extreme=" + EXTREME_TEST);
        } catch (Throwable t) {
            markText("installfail", String.valueOf(t));
            sink.log(Log.WARN, TAG, "skip: " + t);
        }
    }

    /**
     * 是不是媒体卡：553x562 + clipToOutline=true + provider 是 originui 的。
     * 三重条件，其它磁贴/连接区/通知不可能同时满足。
     */
    private static boolean isMediaCard(View v) {
        if (v.getWidth() != CARD_W || v.getHeight() != CARD_H) return false;
        if (!v.getClipToOutline()) return false;
        ViewOutlineProvider p = v.getOutlineProvider();
        if (p == null) return false;
        String cls = p.getClass().getName();
        return cls.contains("originui.core.utils");
    }

    /** 换成我们自己的 provider，并强制 HWUI 重建裁剪。 */
    private static void replaceProvider(final View v) {
        ViewOutlineProvider orig = v.getOutlineProvider();
        if (orig instanceof Wrapper) return;    // 已换过

        v.setOutlineProvider(new Wrapper(orig, v));

        // ⚠ 关键：只 setOutlineProvider + invalidateOutline 不够。
        //   HWUI 认为几何没变就不重建 RenderNode 的 clip。
        //   实测（2026-12-15）：日志 orig=124.0->4.0 确实执行，屏幕不变。
        //   对策：先关 clipToOutline 再打开，强制它重新计算裁剪形状。
        try {
            v.setClipToOutline(false);
            v.setClipToOutline(true);
        } catch (Throwable ignored) {
        }
        v.invalidateOutline();
        v.invalidate();

        // 再兜一层：切一次图层类型，强制重建 displaylist
        try {
            v.post(new Runnable() {
                @Override
                public void run() {
                    try {
                        int lt = v.getLayerType();
                        v.setLayerType(View.LAYER_TYPE_NONE, null);
                        v.setLayerType(lt, null);
                        v.invalidateOutline();
                        v.invalidate();
                    } catch (Throwable ignored) {
                    }
                }
            });
        } catch (Throwable ignored) {
        }

        if (replacedCount++ < 20) {
            markText("replaced-" + replacedCount,
                    "provider=" + orig.getClass().getName()
                            + " size=" + v.getWidth() + "x" + v.getHeight()
                            + " layerType=" + v.getLayerType()
                            + "\n  chain=" + chainOf(v));
        }
    }

    /** 包装原 provider：保留形状计算，只把 radius 换成目标值。 */
    static final class Wrapper extends ViewOutlineProvider {
        private final ViewOutlineProvider mOrig;
        private final View mHost;

        Wrapper(ViewOutlineProvider orig, View host) {
            mOrig = orig;
            mHost = host;
        }

        @Override
        public void getOutline(View v, Outline o) {
            try {
                mOrig.getOutline(v, o);
            } catch (Throwable t) {
                return;
            }
            try {
                if (v.getWidth() != CARD_W || v.getHeight() != CARD_H) return;
                float density = v.getResources().getDisplayMetrics().density;
                float useDp = EXTREME_TEST ? EXTREME_DP : TARGET_DP;
                float want = useDp * (density > 0 ? density : 4f);
                float before = o.getRadius();
                if (before > 0.5f) {
                    android.graphics.Rect r = new android.graphics.Rect();
                    if (o.getRect(r)) {
                        o.setRoundRect(r, want);
                    } else {
                        o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), want);
                    }
                    if (appliedLog++ < 20) {
                        markText("applied-" + appliedLog,
                                "orig=" + before + " -> " + want
                                        + " size=" + v.getWidth() + "x" + v.getHeight()
                                        + " density=" + density
                                        + " extreme=" + EXTREME_TEST);
                    }
                }
            } catch (Throwable t) {
                Safety.fail("media-outline-apply", t);
            }
        }
    }

    private static int appliedLog;

    private static String chainOf(View v) {
        StringBuilder sb = new StringBuilder();
        View cur = v;
        int guard = 0;
        while (cur != null && guard++ < 8) {
            String n = cur.getClass().getName();
            int i = n.lastIndexOf('.');
            sb.append(i >= 0 ? n.substring(i + 1) : n);
            sb.append("(").append(cur.getWidth()).append('x').append(cur.getHeight()).append(")");
            android.view.ViewParent p = cur.getParent();
            cur = (p instanceof View) ? (View) p : null;
            if (cur != null) sb.append(" <- ");
        }
        return sb.toString();
    }

    private static void markText(String name, String text) {
        try {
            java.io.File dir = new java.io.File(
                    "/data/user_de/0/com.android.systemui/batteryhollow/");
            if (!dir.exists()) dir.mkdirs();
            java.io.FileWriter w = new java.io.FileWriter(
                    new java.io.File(dir, "bigcorner.mediaoutline-" + name + ".mark"));
            try {
                w.write(text == null ? "null" : text);
            } finally {
                w.close();
            }
        } catch (Throwable ignored) {
        }
    }
}

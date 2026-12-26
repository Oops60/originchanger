package com.android.originchanger;

import android.util.Log;
import android.view.View;
import android.view.ViewParent;

import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * 🔴 已回滚（2026-12-26）—— 不要再启用，除非先解决下面的问题。
 *
 * ══════════════════════════════════════════════════════════════
 * 实测数据（设备：iQOO 15 V2505A，density 4.0）
 * ══════════════════════════════════════════════════════════════
 *   bigcorner.detailradius-hit-1.mark:
 *     orig=252.0 -> 28.0dp (112.0px) parent=VivoQsTransitionContainer
 *   bigcorner.detailradius-hit-2.mark: 同上
 *
 *   ① 二级页面**原生圆角 = 252px = 63dp**。
 *      我之前靠 smali 静态推断成 32dp（vivo_qs_radius_xl_default），
 *      **这是错的，从未在设备上验证**。教训：静态推断的数值必须实测。
 *
 *   ② 用户反馈：「连接区的圆角过大（这次改动后才变过大）」
 *      —— 部分二级页面被压到 28dp 后，连接区相比之下显得更大。
 *
 *   ③ 用户反馈：「动画期间还是按系统原生的所有尺寸和圆角，
 *      导致跟一级界面交接可以很明显的发现跳变」
 *      —— 这是真正的诉求，而本类**碰不到动画帧**。
 *         它改的是 initCommonViews 里一次性写入的静态值，
 *         动画帧走的是另一条绘制路径（TransitionContainer / HWUI）。
 *
 * ══════════════════════════════════════════════════════════════
 * 重做前必须先做的事
 * ══════════════════════════════════════════════════════════════
 *   1. 实测动画帧里圆角/尺寸的实际来源（不是静态 setCustomRadius）
 *   2. 用录屏逐帧确认跳变发生在哪一帧
 *   3. 确认连接区、滑条、睡眠/勿扰 四者当前各自的真实圆角值
 *
 * ──────────────────────────────────────────────────────────────
 * 以下为原始设计记录（保留备查）
 * ──────────────────────────────────────────────────────────────
 *
 * ══════════════════════════════════════════════════════════════
 * 用户报告（2026-12-26）
 * ══════════════════════════════════════════════════════════════
 *   「2x2 组件、两个滑条、睡眠勿扰组件都有这种问题。
 *     是组件的大小和圆角调整过，可是动画执行时还是系统。」
 *
 *   即：一级控制中心的圆角已被改成 28dp（CcTileRadiusHook），
 *   但长按组件进入二级页面时，动画期间显示的仍是系统的 32dp。
 *
 * ══════════════════════════════════════════════════════════════
 * 根因（smali 实证）
 * ══════════════════════════════════════════════════════════════
 *   一级与二级是**两套完全独立的圆角路径**：
 *
 *   一级  CcOtherTilesRadius
 *         hook VivoEffectHelper.getRadius()  → 所有一级组件 40dp
 *
 *   二级  BaseDetailLayout.initCommonViews():2818-2832
 *           mRealDetailView.useTileRadius(false);          ← 明确不走磁贴圆角
 *           mRealDetailView.setCustomRadius(
 *               mDetailRadius, mDetailRadius);              ← 用系统自己的值
 *
 *         mDetailRadius 来自 VivoColorAndCornerPicker
 *           .getSecondPageRadiusValue() = 32dp（vivo_qs_radius_xl_default）
 *
 *   ⇒ 一级改成 40dp 对二级没有任何影响，二级永远显示 32dp。
 *
 * ══════════════════════════════════════════════════════════════
 * 为什么 hook setCustomRadius(FF) 而不是改 getSecondPageRadiusValue
 * ══════════════════════════════════════════════════════════════
 *   ⚠ 曾经试过改 getSecondPageRadiusValue()（见 CcSecondPageRadius），
 *     那是**全局**二级页面圆角，10 处调用方，会把连接区编辑、
 *     组件库、WiFi、蓝牙、蜂窝、晕车模式全部改小 —— 用户明确反对。
 *
 *   setCustomRadius(FF) 是**每个 View 实例独立**的写入点
 *   （VivoEffectLinearLayout:776 → mEffectHelper.setCustomRadius），
 *   可以精确判定 this 属于哪个二级页面，互不影响。
 *
 * ══════════════════════════════════════════════════════════════
 * 命中范围
 * ══════════════════════════════════════════════════════════════
 *   只命中父级链上有 BaseDetailLayout 的 View，即：
 *     · 亮度/音量滑条的二级页面
 *     · 睡眠 / 勿扰 4x2 组件的二级页面
 *     · 其它所有走 BaseDetailLayout 的组件二级页面
 *
 *   **不命中**：
 *     · 连接区（VivoQSConnectGroupEditView）
 *     · 媒体卡（VivoQsMixMusicContainer）
 *     · 组件库面板（AbstractLibraryPanel）
 *     · WiFi / 蓝牙 / 蜂窝 / 晕车（各自独立 DetailLayout 子类）
 *       ← 这些如果也要改，需单独确认，见下方 TARGET_ONLY_BASE_DETAIL
 *
 * ══════════════════════════════════════════════════════════════
 * 安全
 * ══════════════════════════════════════════════════════════════
 *   · 只改方法入参，不改返回值、不碰 View 结构
 *   · 不碰裁剪/触控/布局
 *   · 全 try/catch，异常原样放行
 */
final class CcDetailRadiusMatch {

    private static final String TAG = "CcDetailRadius";

    private static final String CLS_EFFECT_LINEAR_LAYOUT =
            "com.vivo.systemuiplugin.systemui.qs.ui.VivoEffectLinearLayout";

    private static final String CLS_BASE_DETAIL =
            "com.vivo.systemuiplugin.systemui.qs.ui.BaseDetailLayout";

    /** 二级页面圆角（dp），与一级 CcTileRadiusHook.TARGET_DP 保持一致（28dp）。 */
    private static final float DETAIL_RADIUS_DP = 28f;

    private static int hitCount;
    private static int skipCount;

    interface LogSink {
        void log(int priority, String tag, String msg);
    }

    private CcDetailRadiusMatch() {}

    static void install(final XposedInterface xposed, final ClassLoader pluginCl,
                        final LogSink sink) {
        if (xposed == null || pluginCl == null) return;
        try {
            Class<?> cls = Class.forName(CLS_EFFECT_LINEAR_LAYOUT, false, pluginCl);
            Method m = cls.getDeclaredMethod("setCustomRadius", float.class, float.class);
            m.setAccessible(true);
            xposed.hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object self = chain.getThisObject();
                    if (!(self instanceof View)) return chain.proceed();
                    View v = (View) self;

                    boolean target;
                    try {
                        target = isDetailPageView(v);
                    } catch (Throwable t) {
                        Safety.fail("detail-radius-detect", t);
                        return chain.proceed();
                    }
                    if (!target) {
                        skipCount++;
                        return chain.proceed();
                    }

                    try {
                        float density = v.getResources().getDisplayMetrics().density;
                        float r = DETAIL_RADIUS_DP * density;
                        Object[] args = chain.getArgs().toArray();
                        if (args.length == 2) {
                            Object orig = args[0];
                            if (hitCount++ < 8) {
                                markText("hit-" + hitCount,
                                        "orig=" + orig + " -> " + DETAIL_RADIUS_DP + "dp ("
                                                + r + "px) parent=" + parentName(v));
                            }
                            args[0] = Float.valueOf(r);
                            args[1] = Float.valueOf(r);
                            return chain.proceed(args);
                        }
                    } catch (Throwable t) {
                        Safety.fail("detail-radius-apply", t);
                    }
                    return chain.proceed();
                }
            });
            sink.log(Log.INFO, TAG, "installed: detail pages -> " + DETAIL_RADIUS_DP + "dp");
            markText("installed", "ok " + DETAIL_RADIUS_DP + "dp");
        } catch (Throwable t) {
            markText("installfail", String.valueOf(t));
            sink.log(Log.WARN, TAG, "install skip: " + t);
        }
    }

    /**
     * 判定这个 View 是否属于「长按展开的二级页面」。
     *
     * 判据：父级链上出现 BaseDetailLayout。
     *
     * BaseDetailLayout 是所有滑条/组件二级页面的基类
     * （VivoQsBrightnessDetailSeekBar / VivoQsVolumeDetailSeekBar 都继承它），
     * 而连接区、媒体卡、组件库走的是别的类，不会被命中。
     */
    private static boolean isDetailPageView(View v) {
        ViewParent p = v.getParent();
        int guard = 0;
        while (p != null && guard++ < 12) {
            if (p instanceof View) {
                View pv = (View) p;
                String n = pv.getClass().getName();
                if (n.equals(CLS_BASE_DETAIL) || n.startsWith(CLS_BASE_DETAIL + "$")) {
                    return true;
                }
                // BaseDetailLayout 的子类也认（滑条等）
                Class<?> c = pv.getClass();
                while (c != null) {
                    if (CLS_BASE_DETAIL.equals(c.getName())) return true;
                    c = c.getSuperclass();
                }
            }
            p = p.getParent();
        }
        return false;
    }

    private static String parentName(View v) {
        try {
            ViewParent p = v.getParent();
            return p instanceof View ? ((View) p).getClass().getSimpleName() : "null";
        } catch (Throwable t) {
            return "?";
        }
    }

    private static void markText(String name, String text) {
        try {
            java.io.File dir = new java.io.File(
                    "/data/user_de/0/com.android.systemui/batteryhollow/");
            if (!dir.exists()) dir.mkdirs();
            java.io.File f = new java.io.File(dir, "bigcorner.detailradius-" + name + ".mark");
            java.io.FileWriter w = new java.io.FileWriter(f);
            try {
                w.write(text == null ? "null" : text);
            } finally {
                w.close();
            }
        } catch (Throwable ignored) {
        }
    }
}

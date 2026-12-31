package com.android.originchanger;

import android.util.Log;
import android.view.View;

import io.github.libxposed.api.XposedInterface;

/**
 * 诊断探针：二级面板展开动画的关键参数（只读，不改行为）。
 *
 * ══════════════════════════════════════════════════════════════
 * 静态分析结论
 * ══════════════════════════════════════════════════════════════
 *   VivoQsBarDetail.showWithAnim():
 *     v10 = mHost.getScaleX()                        // 一级宿主滑条 scaleX
 *     scaleX_target = (mFrom.width * v10) / mBar.width
 *
 *   动画回调 lambda:
 *     mTo.setScaleX(getByLine(1.0f, scaleX_target, t))  // 缩放整个二级面板容器
 *
 *   用户看到的"滑条收缩"其实是 mTo 容器在收缩。
 *
 * ══════════════════════════════════════════════════════════════
 * 要验证的假设
 * ══════════════════════════════════════════════════════════════
 *   假设 A: mHost.getScaleX() < 1  → scaleX_target 偏小 → 收缩
 *   假设 B: mHost.getScaleX() == 1 → scaleX_target=0.519 恒定,与触摸无关
 *
 *   本探针打印所有关键值,一次区分 A/B。
 *
 * ══════════════════════════════════════════════════════════════
 * 日志输出
 * ══════════════════════════════════════════════════════════════
 *   同时写 logcat 和 /sdcard/originchanger_anim.log
 *   （后者不依赖 root, adb pull 即可读取）
 *
 * 安全约束：只 hook 精确方法,不碰全局 View 方法,不碰触摸事件。
 */
final class CcEditModeSize {

    private static final String TAG = "CcAnimDiag";

    private static final String CLS_BAR_DETAIL =
            "com.vivo.systemuiplugin.systemui.qs.ui.VivoQsBarDetail";

    private static final String LOG_FILE = "/sdcard/originchanger_anim.log";

    private static final boolean ENABLED = true;

    private static final int LOG_LIMIT = 12;
    private static int logCount;

    // ══════════════════════════════════════════════════════════════════
    // 二级菜单液态玻璃折射
    // ══════════════════════════════════════════════════════════════════
    //
    //  为什么挂在 VivoQsBarDetail 上（2026-12-07 实测纠正）：
    //    最初挂在 EditableBridgeContainer.setupContainer()，
    //    但设备实测证明那是 **QS 主面板的流式组件容器**（媒体/亮度/音量
    //    滑条都在里面，属于一级界面），且 setupContainer 在打开 QS 时
    //    根本没被调用（无任何 glass 标记产生）。
    //    VivoQsBarDetail 才是二级菜单（点滑条后展开的那个大面板）的根，
    //    showWithAnim() 就是它展开动画的入口。
    //
    //  调参（单位 dp，内部会乘 density）：
    //    GLASS_TINT               0x1AFFFFFF = 10% 白
    //    GLASS_RADIUS_DP          <0 = 自动取短边一半（胶囊形）
    //    GLASS_REFRACTION_HEIGHT_DP  折射影响高度，越大边缘光晕越宽
    //    GLASS_REFRACTION_AMOUNT_DP  位移量
    //    GLASS_DISPERSION         0 = 关色散（省 2 次采样）
    //
    // 2026-12-28 关闭：LiquidGlassRenderer 每次都在 setColorUniform("uTintColor") 抛
    // IllegalArgumentException（该 uniform 不是颜色类型），从未走到 setRenderEffect，
    // 自研折射从未生效；留着只会每次开二级页抛异常并写 /sdcard/glass_*.txt。
    private static final boolean GLASS_ENABLED = false;

    // ══════════════════════════════════════════════════════════════════
    // 二级菜单是否展开（供 QsTopBarStyler 判断要不要停用主面板滑条缩放）
    // ══════════════════════════════════════════════════════════════════
    //
    //  为什么需要这个状态：
    //    用户反馈「按亮度条时音量条也跟着膨胀」。根因是主面板滑条的
    //    底边对齐算法在二级菜单打开后基准全失真，却仍把同一个 scale
    //    套到两条滑条上。
    //
    //  为什么用 showWithAnim 当信号：
    //    实测（2026-12-07）它确实是亮度/音量二级菜单的展开入口，
    //    hook 挂在 VivoQsBarDetail 上，那一瞬就是「进入二级菜单」。
    //
    //  ⚠ 不需要精确的「关闭」信号：主面板滑条在二级菜单打开期间本就
    //    不可见，停用缩放不会影响视觉；关闭后下一次 OnPreDraw 重新
    //    按正常逻辑算即可。这里靠超时兜底，避免状态卡死。
    private static volatile long sDetailOpenedAt;

    /** 二级菜单展开状态的有效期（毫秒）。超时视为已关闭。 */
    private static final long DETAIL_OPEN_TIMEOUT_MS = 8000L;

    /** 二级菜单是否处于展开状态。 */
    static boolean isDetailOpen() {
        long t = sDetailOpenedAt;
        if (t == 0L) return false;
        return System.currentTimeMillis() - t < DETAIL_OPEN_TIMEOUT_MS;
    }

    /** 标记二级菜单刚展开（showWithAnim 里调用）。 */
    static void markDetailOpened() {
        sDetailOpenedAt = System.currentTimeMillis();
    }
    private static final int   GLASS_TINT = 0x1AFFFFFF;
    private static final float GLASS_RADIUS_DP = -1f;
    private static final float GLASS_REFRACTION_HEIGHT_DP = 14f;
    private static final float GLASS_REFRACTION_AMOUNT_DP = 40f;
    private static final float GLASS_DISPERSION = 1f;

    /** 已挂玻璃的 View（防重复挂——重复挂会叠加 RenderEffect 导致掉帧）。 */
    private static final java.util.WeakHashMap<View, Boolean> GLASS_DONE =
            new java.util.WeakHashMap<>();

    private static void applyGlass(View v) {
        try {
            // ⚠ 无条件标记：证明 applyGlass 真的被调到了。
            //   之前玻璃不出现时，无法区分「hook 没触发」和「内部提前返回」，
            //   这个标记把两种情况分开，不再靠猜。
            CcGroupExpand.debugMarkStatic("glass-enter");
            if (v == null) {
                CcGroupExpand.debugMarkStatic("glass-null");
                return;
            }
            if (GLASS_DONE.containsKey(v)) {
                CcGroupExpand.debugMarkStatic("glass-already");
                return;
            }
            if (!LiquidGlassRenderer.isSupported()) {
                CcGroupExpand.debugMarkStatic("glass-unsupported");
                return;
            }
            boolean ok = LiquidGlassRenderer.apply(v, GLASS_TINT, GLASS_RADIUS_DP,
                    GLASS_REFRACTION_HEIGHT_DP, GLASS_REFRACTION_AMOUNT_DP,
                    GLASS_DISPERSION);
            if (ok) {
                GLASS_DONE.put(v, Boolean.TRUE);
                CcGroupExpand.debugMarkStatic("glass-hooked-detail");
            } else {
                CcGroupExpand.debugMarkStatic("glass-hook-rejected");
            }
        } catch (Throwable t) {
            CcGroupExpand.debugMarkStatic("glass-throw");
            Safety.fail("cc-glass", t);
        }
    }

    private CcEditModeSize() {}

    static void install(final XposedInterface xposed, final ClassLoader pluginCl,
                        final CcBigCardCorner.LogSink sink) {
        if (!ENABLED || xposed == null || pluginCl == null) return;
        // 证明 install() 被调用过、且用的是含玻璃代码的这一版
        CcGroupExpand.debugMarkStatic("animdetail-install-enter");
        try {
            Class<?> cls = Class.forName(CLS_BAR_DETAIL, false, pluginCl);
            sink.log(Log.INFO, TAG, "loaded " + cls.getSimpleName());

            // 字段：mHost / mFrom / mTo / mBar（沿继承链找）
            final java.lang.reflect.Field fHost = field(cls, "mHost");
            final java.lang.reflect.Field fBar = field(cls, "mBar");
            final java.lang.reflect.Field fFrom = findFieldSuper(cls, "mFrom");
            final java.lang.reflect.Field fTo = findFieldSuper(cls, "mTo");

            // hook showWithAnim(): 方法执行后读取各值
            java.lang.reflect.Method sm = null;
            for (java.lang.reflect.Method cand : cls.getDeclaredMethods()) {
                if ("showWithAnim".equals(cand.getName()) && cand.getParameterCount() == 0) {
                    sm = cand;
                    break;
                }
            }
            if (sm == null) {
                sink.log(Log.WARN, TAG, "showWithAnim not found");
                return;
            }
            CcGroupExpand.writeFileStatic("/sdcard/glass_hook.txt",
                    "cls=" + cls.getName()
                    + "\nshowWithAnim=" + sm
                    + "\nGLASS_ENABLED=" + GLASS_ENABLED);
            CcGroupExpand.debugMarkStatic("animdetail-hook-armed");
            sm.setAccessible(true);
            xposed.hook(sm).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object r = chain.proceed();
                    try {
                        Object self = chain.getThisObject();
                        // 标记二级菜单已展开：QsTopBarStyler 据此停用
                        // 主面板滑条的底边缩放（否则音量条会跟着膨胀）。
                        markDetailOpened();
                        // ── 二级菜单液态玻璃折射（独立开关，失败只影响玻璃）
                        //    VivoQsBarDetail 是二级菜单的根，showWithAnim() 之后
                        //    它就可见了，此时挂 RenderEffect 才有效。
                        //
                        // ⚠ 先落盘 self 的真实类型：之前假设它是 View，
                        //   但 glass-enter 一直不出现，说明这个假设可能是错的。
                        //   用标记把「是不是 View」这件事确定下来，不再靠猜。
                        CcGroupExpand.writeFileStatic("/sdcard/glass_self.txt",
                                "self.class=" + (self == null ? "null"
                                        : self.getClass().getName())
                                + "\nisView=" + (self instanceof View)
                                + "\nGLASS_ENABLED=" + GLASS_ENABLED);
                        if (GLASS_ENABLED && self instanceof View) {
                            applyGlass((View) self);
                        } else {
                            CcGroupExpand.debugMarkStatic("glass-not-view");
                        }
                        if (self instanceof View && logCount++ < LOG_LIMIT) {
                            StringBuilder sb = new StringBuilder();
                            View host = getView(self, fHost);
                            View bar = getView(self, fBar);
                            View from = getView(self, fFrom);
                            View to = getView(self, fTo);
                            sb.append("host.scaleX=").append(host == null ? "null" : host.getScaleX());
                            sb.append(" from.w=").append(from == null ? "null" : from.getWidth());
                            sb.append(" bar.w=").append(bar == null ? "null" : bar.getWidth());
                            sb.append(" to.w=").append(to == null ? "null" : to.getWidth());
                            sb.append(" to.scaleX=").append(to == null ? "null" : to.getScaleX());
                            if (host != null && from != null && bar != null) {
                                float target = (from.getWidth() * host.getScaleX())
                                        / (float) Math.max(1, bar.getWidth());
                                sb.append(String.format(" => target=%.3f", target));
                            }
                            write(self, TAG, "showWithAnim " + sb);
                            sink.log(Log.INFO, TAG, sb.toString());
                        }
                    } catch (Throwable t) {
                        Safety.fail("anim-diag", t);
                    }
                    return r;
                }
            });

            // hook initFakeIcon(FF): 参数就是 scaleX_target/scaleY_target
            java.lang.reflect.Method im = null;
            for (java.lang.reflect.Method cand : cls.getDeclaredMethods()) {
                if ("initFakeIcon".equals(cand.getName()) && cand.getParameterCount() == 2) {
                    im = cand;
                    break;
                }
            }
            if (im != null) {
                im.setAccessible(true);
                xposed.hook(im).intercept(new XposedInterface.Hooker() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        try {
                            Object a0 = chain.getArg(0);
                            Object a1 = chain.getArg(1);
                            float sx = (a0 instanceof Number) ? ((Number) a0).floatValue() : -1f;
                            float sy = (a1 instanceof Number) ? ((Number) a1).floatValue() : -1f;
                            write(chain.getThisObject(), TAG,
                                    String.format("initFakeIcon scaleX=%.3f scaleY=%.3f", sx, sy));
                        } catch (Throwable t) {
                            Safety.fail("anim-diag-icon", t);
                        }
                        return chain.proceed();
                    }
                });
            }

            sink.log(Log.INFO, TAG, "probe installed on showWithAnim/initFakeIcon");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "skip: " + t);
        }
    }

    private static View getView(Object o, java.lang.reflect.Field f) {
        try {
            if (f == null) return null;
            Object v = f.get(o);
            return (v instanceof View) ? (View) v : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static java.lang.reflect.Field field(Class<?> cls, String name) {
        for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
            try {
                java.lang.reflect.Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static java.lang.reflect.Field findFieldSuper(Class<?> cls, String name) {
        return field(cls, name);
    }

    private static void write(Object self, String tag, String msg) {
        try {
            java.io.FileWriter fw = new java.io.FileWriter(LOG_FILE, true);
            fw.write(msg + "\n");
            fw.close();
        } catch (Throwable ignored) {
        }
    }
}

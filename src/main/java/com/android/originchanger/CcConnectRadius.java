package com.android.originchanger;

import android.util.Log;
import android.view.View;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * 连接区圆角 —— hook VivoEffectHelper.resizePath(FFFFFF)，只对连接组生效。
 *
 * ══════════════════════════════════════════════════════════════
 * 为什么不是改 getTileClipRadiusValue（那条只对媒体卡有效）
 * ══════════════════════════════════════════════════════════════
 * 实测（2026-12-15）：
 *   · 把连接区也纳入 getTileClipRadiusValue 的栈判定，日志确实返回了 4px
 *     （CONNECT orig=124 -> 4px），但屏幕**完全没变**。
 *   · 连接区探针（CcConnectProbe）显示：连接组所有层
 *       clip=false，provider=ViewOutlineProvider$1（默认）
 *     ⇒ 圆角**不是** Outline 画的。
 *
 *   连接卡的可见圆角来自 VivoEffectHelper 的 canvas clipPath：
 *     VivoEffectHelper.resizePath(FFFFFF)  → 生成 Path
 *     VivoEffectRelativeLayout.draw()      → canvasClipPath(canvas)
 *
 * ══════════════════════════════════════════════════════════════
 * 本方案
 * ══════════════════════════════════════════════════════════════
 * hook resizePath(FFFFFF)：p1..p4 = left/top/right/bottom，p5/p6 = radiusX/radiusY。
 * 若 helper 的 mView 的祖先链里有 ConnectGroup，就把 p5/p6 换成目标半径。
 *
 * 只改连接组，其它磁贴原样放行。
 */
final class CcConnectRadius {

    private static final String TAG = "CcConnectRadius";

    /**
     * 连接区目标圆角（dp）。
     *
     * 🔴 2026-12-26 用户澄清：本类改的是**一级**控制中心的连接卡，
     *    而用户要改的是**二级**（长按展开的大面板）。
     *    把这里调成 40dp 直接影响了用户已满意的一级界面 —— 方向错误，已回滚。
     *
     *    现在保持系统原生值：TARGET_DP = NATIVE_DP → SCALE = 1.0 → 不改变画面。
     */
    private static final float TARGET_DP = 31f;

    /**
     * 系统原生基准圆角（dp）。
     *
     * 实测（bigcorner.connectradius-hit-*.mark）：
     *   size=553x562（连接区大卡）  origR=124.0px = 31.0dp
     *   size=203x203（连接区小磁贴）origR=101.5px = 25.4dp
     * 系统圆角按 View 尺寸等比缩放，不是固定值。
     */
    private static final float NATIVE_DP = 31f;

    /** 等比缩放系数 = 目标 / 原生。 */
    private static final float SCALE = TARGET_DP / NATIVE_DP;

    /**
     * 总开关：false 时 install() 直接返回，完全不干预一级界面。
     *
     * 🔴 设为 false（2026-12-26）：用户明确要求「不要影响一级界面」。
     *    二级页面圆角走另一条路径，见 CcDetailRadiusMatch。
     */
    private static final boolean ENABLED = false;

    /** ⚠ 验证期用极端值 1dp（近直角），确认杠杆真的作用到连接区。 */
    private static final boolean EXTREME_TEST = false;
    private static final float EXTREME_DP = 1f;

    private static final String CLS_HELPER =
            "com.vivo.systemuiplugin.systemui.qs.utils.VivoEffectHelper";

    private static int hitCount;
    private static int passCount;

    private CcConnectRadius() {}

    static void install(final XposedInterface xposed, final ClassLoader cl,
                        final CcBigCardCorner.LogSink sink) {
        if (!ENABLED) {
            markText("disabled", "ENABLED=false, 一级连接区不干预");
            sink.log(Log.INFO, TAG, "disabled (一级界面不干预)");
            return;
        }
        if (xposed == null) return;
        try {
            Class<?> helper = loadClassAny(CLS_HELPER, cl);
            if (helper == null) {
                markText("installfail", CLS_HELPER + " not found");
                sink.log(Log.WARN, TAG, "skip: helper not found");
                return;
            }
            Method rp = null;
            for (Method m : helper.getDeclaredMethods()) {
                if (!"resizePath".equals(m.getName())) continue;
                Class<?>[] p = m.getParameterTypes();
                if (p.length != 6) continue;
                boolean allFloat = true;
                for (Class<?> c : p) if (c != float.class) allFloat = false;
                if (!allFloat) continue;
                rp = m;
                break;
            }
            if (rp == null) {
                markText("installfail", "resizePath(FFFFFF) not found");
                sink.log(Log.WARN, TAG, "skip: resizePath not found");
                return;
            }
            rp.setAccessible(true);

            final float useDp = EXTREME_TEST ? EXTREME_DP : TARGET_DP;
            // 极端测试时把缩放系数也换掉，否则 EXTREME_TEST 实际无效。
            final float scale = EXTREME_TEST ? (EXTREME_DP / NATIVE_DP) : SCALE;

            xposed.hook(rp).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    try {
                        Object helperObj = chain.getThisObject();
                        View host = viewOf(helperObj);
                        if (host != null && inConnectGroup(host)) {
                            float density = host.getResources()
                                    .getDisplayMetrics().density;
                            float origRx = ((Number) chain.getArg(4)).floatValue();
                            float origRy = ((Number) chain.getArg(5)).floatValue();
                            // 等比缩放：保持系统原有的「圆角随尺寸变化」规律，
                            // 只把整体幅度乘一个系数。动画中尺寸连续变化时
                            // 圆角同步跟随，不会出现绝对值替换导致的跳变。
                            float rx = origRx * scale;
                            float ry = origRy * scale;
                            Object[] a = new Object[6];
                            for (int i = 0; i < 6; i++) a[i] = chain.getArg(i);
                            a[4] = rx;
                            a[5] = ry;
                            if (hitCount++ < 20) {
                                markText("hit-" + hitCount,
                                        "origR=" + origRx + "," + origRy
                                                + " -> " + rx + "," + ry
                                                + " (x" + scale + " = " + useDp + "dp)"
                                                + " size=" + host.getWidth() + "x"
                                                + host.getHeight()
                                                + " density=" + density);
                            }
                            return chain.proceed(a);
                        } else if (passCount++ < 5) {
                            markText("pass-" + passCount,
                                    "host=" + (host == null ? "null"
                                            : host.getClass().getSimpleName()));
                        }
                    } catch (Throwable t) {
                        Safety.fail("connect-radius", t);
                    }
                    return chain.proceed();
                }
            });

            sink.log(Log.INFO, TAG, "installed, connect radius -> "
                    + useDp + "dp" + (EXTREME_TEST ? " [EXTREME]" : ""));
            markText("installed", "ok dp=" + useDp + " extreme=" + EXTREME_TEST);
        } catch (Throwable t) {
            markText("installfail", String.valueOf(t));
            sink.log(Log.WARN, TAG, "skip: " + t);
        }
    }

    /** 取 helper.mView。 */
    private static View viewOf(Object helper) {
        try {
            Field f = helper.getClass().getDeclaredField("mView");
            f.setAccessible(true);
            Object v = f.get(helper);
            return (v instanceof View) ? (View) v : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 祖先链里有连接组。 */
    private static boolean inConnectGroup(View v) {
        View cur = v;
        int guard = 0;
        while (cur != null && guard++ < 10) {
            String n = cur.getClass().getName();
            if (n.contains("ConnectGroup") || n.contains("ConnectTile")) return true;
            android.view.ViewParent p = cur.getParent();
            cur = (p instanceof View) ? (View) p : null;
        }
        return false;
    }

    private static Class<?> loadClassAny(String name, ClassLoader cl) {
        for (ClassLoader c = cl; c != null; c = c.getParent()) {
            try {
                return Class.forName(name, false, c);
            } catch (Throwable ignored) {
            }
        }
        try {
            return Class.forName(name, false,
                    CcConnectRadius.class.getClassLoader());
        } catch (Throwable ignored) {
        }
        try {
            ClassLoader tc = Thread.currentThread().getContextClassLoader();
            if (tc != null) return Class.forName(name, false, tc);
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static void markText(String name, String text) {
        try {
            java.io.File dir = new java.io.File(
                    "/data/user_de/0/com.android.systemui/originchanger/");
            if (!dir.exists()) dir.mkdirs();
            java.io.FileWriter w = new java.io.FileWriter(
                    new java.io.File(dir, "bigcorner.connectradius-" + name + ".mark"));
            try {
                w.write(text == null ? "null" : text);
            } finally {
                w.close();
            }
        } catch (Throwable ignored) {
        }
    }
}

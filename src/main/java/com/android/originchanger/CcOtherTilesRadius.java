package com.android.originchanger;

import android.util.Log;
import android.view.View;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * 只给「除两张卡之外的组件」设置大圆角。
 *
 * ══════════════════════════════════════════════════════════════
 * 需求
 * ══════════════════════════════════════════════════════════════
 * 用户要求：连接区 / 媒体卡 这两张卡的圆角**不要动**，
 * 只把其它组件（亮度/音量滑条、睡眠、通知卡片、小磁贴…）
 * 改成大圆角。
 *
 * ══════════════════════════════════════════════════════════════
 * 为什么可以做到（smali 实证）
 * ══════════════════════════════════════════════════════════════
 * VivoEffectHelper.getRadius() 的优先级：
 *
 *     isCircle      ? 半宽
 *   : useTileRadius ? tileRadius       ← 读全局资源 0x77071dd2
 *   :                 customRadiusX / customRadiusY   ← 每个 View 独立
 *
 * 那两张卡走的是全局资源（改全局值两张卡会一起变），
 * 而滑条/磁贴这类走 VivoEffectHelper —— 每个实例有自己的
 * customRadiusX/Y 字段，**可以单独控制**，互不影响。
 *
 * 本类 hook VivoEffectHelper.getRadius()：
 *   · 如果这个 helper 属于两张卡 → 原样放行（不动）
 *   · 其它 → 返回自定义大圆角
 *
 * ══════════════════════════════════════════════════════════════
 * 安全
 * ══════════════════════════════════════════════════════════════
 * 只改返回值，不碰 View 结构、不碰背景、不碰裁剪，
 * 因此不会影响触控与布局。
 */
final class CcOtherTilesRadius {

    private static final String TAG = "CcOtherRadius";

    private static final String CLS_HELPER =
            "com.vivo.systemuiplugin.systemui.qs.utils.VivoEffectHelper";

    /** 两张卡的容器特征：命中就不动 */
    private static final String[] CARD_MARKERS = {
            "VivoSuperQSConnectGroupTileViewImpl",     // 连接区
            "VivoQsMixMusicContainer",                // 媒体卡
            "VivoSuperQSTileCustomViewImpl",          // 两张卡的共同父级
    };

    /** 其它组件的大圆角（dp） */
    private static final float OTHER_RADIUS_DP = 40f;

    private static int appliedLog;
    private static int dumped;

    private CcOtherTilesRadius() {}

    static void install(final XposedInterface xposed, final ClassLoader pluginCl,
                        final CcBigCardCorner.LogSink sink) {
        if (xposed == null || pluginCl == null) return;
        try {
            Class<?> helper = Class.forName(CLS_HELPER, false, pluginCl);
            Method getRadius = helper.getDeclaredMethod("getRadius");
            getRadius.setAccessible(true);
            xposed.hook(getRadius).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object result = chain.proceed();
                    try {
                        Object self = chain.getThisObject();
                        View v = readView(self, "mView");
                        if (v == null) return result;
                        if (isOneOfTwoCards(v)) return result;   // 两张卡不动

                        if (dumped++ < 6) {
                            markText("view-" + dumped,
                                    "cls=" + v.getClass().getName()
                                            + " " + v.getWidth() + "x" + v.getHeight());
                        }

                        float density = v.getResources().getDisplayMetrics().density;
                        float r = OTHER_RADIUS_DP * density;
                        Object pair = KtPair.of(getRadius.getReturnType(), result, r, r);
                        if (pair != null) {
                            if (appliedLog++ < 6) {
                                markText("apply-" + appliedLog,
                                        v.getClass().getSimpleName()
                                                + " -> " + OTHER_RADIUS_DP + "dp");
                            }
                            return pair;
                        }
                    } catch (Throwable t) {
                        Safety.fail("other-tiles-radius", t);
                    }
                    return result;
                }
            });
            sink.log(Log.INFO, TAG, "installed, others -> " + OTHER_RADIUS_DP + "dp");
            markText("installed", "ok others=" + OTHER_RADIUS_DP + "dp");
        } catch (Throwable t) {
            markText("installfail", String.valueOf(t));
            sink.log(Log.WARN, TAG, "install skip: " + t);
        }
    }

    /** 这个 View 是否属于「两张卡」（连接区 / 媒体卡）。 */
    private static boolean isOneOfTwoCards(View v) {
        View cur = v;
        int guard = 0;
        while (cur != null && guard++ < 10) {
            String n = cur.getClass().getName();
            for (String m : CARD_MARKERS) {
                if (n.contains(m)) return true;
            }
            android.view.ViewParent p = cur.getParent();
            cur = (p instanceof View) ? (View) p : null;
        }
        return false;
    }

    private static View readView(Object o, String field) {
        try {
            Field f = o.getClass().getField(field);
            f.setAccessible(true);
            Object v = f.get(o);
            return (v instanceof View) ? (View) v : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static Object newPair(Object original, float rx, float ry) {
        try {
            Class<?> cls = (original != null) ? original.getClass()
                    : Class.forName("kotlin.Pair");
            java.lang.reflect.Constructor<?> c =
                    cls.getDeclaredConstructor(Object.class, Object.class);
            c.setAccessible(true);
            return c.newInstance(Float.valueOf(rx), Float.valueOf(ry));
        } catch (Throwable t) {
            return null;
        }
    }

    private static void markText(String name, String text) {
        try {
            java.io.File dir = new java.io.File(
                    "/data/user_de/0/com.android.systemui/originchanger/");
            if (!dir.exists()) dir.mkdirs();
            java.io.File f = new java.io.File(dir, "bigcorner.otherradius-" + name + ".mark");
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

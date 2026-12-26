package com.android.originchanger;

import android.util.Log;

import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * 二级页面圆角 —— hook VivoColorAndCornerPicker.getSecondPageRadiusValue()。
 *
 * ══════════════════════════════════════════════════════════════
 * 为什么改这里
 * ══════════════════════════════════════════════════════════════
 * 静态研究（已确证）：
 *   BaseDetailLayout.mDetailRadius 来自
 *     VivoColorAndCornerPicker.getSecondPageRadiusValue()   (BaseDetailLayout:2912)
 *   getSecondPageRadiusValue() 按 getFilletLevel() 分派返回 dimen：
 *     默认 level → vivo_qs_radius_xl_default = 32.0dp
 *   （dimens.xml: <dimen name="vivo_qs_radius_xl_default">32.0dp</dimen>）
 *
 * 用户已把控制中心媒体卡圆角改为 28dp（CcMediaFilletValue → getTileClipRadiusValue），
 * 但二级页面仍用 32dp，所以「长按呼出二级页面」时圆角/动画和改过的控制中心不一致、很突兀。
 *
 * 修复：让 getSecondPageRadiusValue() 返回与媒体卡一致的目标值。
 *
 * ══════════════════════════════════════════════════════════════
 * 🔴 已作废（2026-12-26）—— 不要再启用
 * ══════════════════════════════════════════════════════════════
 * 上面那句「这个方法只服务二级页面，无需调用栈判定」是**错的**。
 * 解码后 getSecondPageRadiusValue() 共有 10 处调用方：
 *   VivoQSConnectGroupEditView（连接区编辑）
 *   AbstractLibraryPanel ×3（组件库面板）
 *   FakeWifiDetailLayout / FakeBluetoothDetailLayout
 *   CellularDetailLayout / FakeCarsicknessDetailLayout
 *   VivoQSFragment / VivoQSCenterPluginImpl / BaseDetailLayout
 * 改这一处 = 连接区、WiFi、蓝牙、蜂窝、组件库的二级页面圆角全被改小。
 * 用户已明确指出「长按连接区组件展开的圆角被你调小了」。
 *
 * ⇒ 安装调用已从 PluginLoaderProbe 删除。
 *   正确做法见 CcDetailRadiusMatch：hook 每个 View 实例的
 *   VivoEffectLinearLayout.setCustomRadius(FF) 入参，
 *   只命中父链上有 BaseDetailLayout 的页面。
 *
 * ══════════════════════════════════════════════════════════════
 * 值来源（dp → px）
 * ══════════════════════════════════════════════════════════════
 * 目标值应与 CcTileRadiusHook.TARGET_DP 一致（28dp）。
 */
final class CcSecondPageRadius {

    private static final String TAG = "CcSecondPageRadius";

    /** 二级页面目标圆角（dp），与媒体卡一致。 */
    private static final float SECOND_DP = 28f;

    /** 插件包里的圆角取值类。 */
    private static final String CLS_PICKER =
            "com.vivo.systemuiplugin.systemui.qs.external.VivoColorAndCornerPicker";
    private static final String MTH_VALUE = "getSecondPageRadiusValue";

    private static int hitCount;

    private CcSecondPageRadius() {}

    static void install(final XposedInterface xposed, final ClassLoader cl,
                        final CcBigCardCorner.LogSink sink) {
        if (xposed == null) return;
        try {
            Class<?> picker = loadClassAny(CLS_PICKER, cl);
            if (picker == null) {
                markText("installfail", CLS_PICKER + " not found");
                sink.log(Log.WARN, TAG, "skip: picker not found");
                return;
            }
            Method value = null;
            for (Method m : picker.getDeclaredMethods()) {
                if (!MTH_VALUE.equals(m.getName())) continue;
                if (m.getParameterTypes().length != 0) continue;
                if (m.getReturnType() != int.class) continue;
                value = m;
                break;
            }
            if (value == null) {
                markText("installfail", MTH_VALUE + "()I not found");
                sink.log(Log.WARN, TAG, "skip: method not found");
                return;
            }
            value.setAccessible(true);

            xposed.hook(value).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object orig = chain.proceed();
                    try {
                        float density = densityOf(chain.getThisObject());
                        int want = Math.round(SECOND_DP * (density > 0 ? density : 4f));
                        if (hitCount++ < 30) {
                            markText("hit-" + hitCount,
                                    "orig=" + orig + " -> " + want + "px ("
                                            + SECOND_DP + "dp) density=" + density);
                        }
                        return want;
                    } catch (Throwable t) {
                        Safety.fail("second-page-radius", t);
                    }
                    return orig;
                }
            });

            sink.log(Log.INFO, TAG, "installed, secondPage=" + SECOND_DP + "dp");
            markText("installed", "ok secondPage=" + SECOND_DP + "dp");
        } catch (Throwable t) {
            markText("installfail", String.valueOf(t));
            sink.log(Log.WARN, TAG, "skip: " + t);
        }
    }

    private static float densityOf(Object picker) {
        try {
            java.lang.reflect.Field f = picker.getClass().getDeclaredField("mContext");
            f.setAccessible(true);
            Object ctx = f.get(picker);
            if (ctx instanceof android.content.Context) {
                return ((android.content.Context) ctx)
                        .getResources().getDisplayMetrics().density;
            }
        } catch (Throwable ignored) {
        }
        return 4f;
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
                    CcSecondPageRadius.class.getClassLoader());
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static void markText(String name, String text) {
        try {
            java.io.File dir = new java.io.File(
                    "/data/user_de/0/com.android.systemui/batteryhollow/");
            if (!dir.exists()) dir.mkdirs();
            java.io.FileWriter w = new java.io.FileWriter(
                    new java.io.File(dir, "bigcorner.secondpageradius-" + name + ".mark"));
            try {
                w.write(text == null ? "null" : text);
            } finally {
                w.close();
            }
        } catch (Throwable ignored) {
        }
    }
}

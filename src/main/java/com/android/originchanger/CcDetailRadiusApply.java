package com.android.originchanger;

import android.view.View;

import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * 连接区二级页面（蓝牙/wifi 等）圆角调大。
 *
 * 实测（detail_radius_probe.txt，2026-12-29）：
 *   FakeBluetoothDetailLayout  1096x1596  radius=124px (31dp)
 *   VivoQsTransitionContainer  1096x1596  radius=124px
 *   VivoEffectLinearLayout     1096x1596  radius=128px (32dp)
 *   VivoDetailCoverView        1300x1596  radius=124px
 *   → 二级页面面板实际画出来的圆角就是 ~124-128px（31-32dp），
 *     不是 getSecondPageRadiusValue 的 252px（那个值没被用来绘制）。
 *     （getSecondPageDetailBackgrount 只在 supportBlur()==false 时才调用，
 *       本机支持模糊所以从不触发。）
 *
 * 唯一同时作用于「裁剪路径」和「材质圆角」的入口：VivoEffectHelper.resizePath(FFFFFF)
 * 的 p5/p6（smali 5060-5190 已确认：addRoundRect(rx=p5, ry=p6) 且
 * setMaterialCornerRadius(..., px=p5, py=p6) 用的是同一对值）。
 *
 * 只改「大面板」级 view（w>=1000 && h>=1000），不动小控件。
 */
final class CcDetailRadiusApply {

    private static final String OUT =
            "/data/user_de/0/com.android.systemui/originchanger/detail_radius_apply.txt";
    private static final String CLS_HELPER =
            "com.vivo.systemuiplugin.systemui.qs.utils.VivoEffectHelper";

    /** 目标圆角（dp），原来 ~31-32dp。 */
    static final float TARGET_DP = 48f;

    private static int applied = 0;

    private CcDetailRadiusApply() {}

    static void install(XposedInterface xposed, ClassLoader cl) {
        try {
            Class<?> helper = Class.forName(CLS_HELPER, false, cl);
            Method m = helper.getDeclaredMethod("resizePath",
                    float.class, float.class, float.class,
                    float.class, float.class, float.class);
            m.setAccessible(true);
            xposed.hook(m).intercept(chain -> {
                try {
                    Object self = chain.getThisObject();
                    View v = getView(self);
                    if (v != null) {
                        // 自绘玻璃（CcGlass）的圆角由 CcGlass 自己下发（如音乐页 0.08*W=115px），
                        // 不能被这里的 48dp 全局规则覆盖。
                        if (CcGlass.radiusFor(v) != null) {
                            return chain.proceed();
                        }
                        int w = v.getWidth();
                        int h = v.getHeight();
                        if (w >= 1000 && h >= 1000) {
                            float want = TARGET_DP * v.getResources()
                                    .getDisplayMetrics().density;
                            Object[] args = chain.getArgs().toArray();
                            float rx = ((Number) args[4]).floatValue();
                            float ry = ((Number) args[5]).floatValue();
                            if (Math.abs(rx - want) > 0.5f || Math.abs(ry - want) > 0.5f) {
                                args[4] = Float.valueOf(want);
                                args[5] = Float.valueOf(want);
                                if (applied < 30) {
                                    applied++;
                                    log("apply " + v.getClass().getSimpleName()
                                            + " " + w + "x" + h
                                            + " rx " + rx + " -> " + want);
                                }
                                return chain.proceed(args);
                            }
                        }
                    }
                } catch (Throwable t) {
                    log("err " + t);
                }
                return chain.proceed();
            });
            log("installed target=" + TARGET_DP + "dp");
        } catch (Throwable t) {
            log("install FAIL " + t);
        }
    }

    private static View getView(Object helperSelf) {
        try {
            Class<?> c = helperSelf.getClass();
            while (c != null) {
                try {
                    Field f = c.getDeclaredField("mView");
                    f.setAccessible(true);
                    Object v = f.get(helperSelf);
                    return v instanceof View ? (View) v : null;
                } catch (NoSuchFieldException e) {
                    c = c.getSuperclass();
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static void log(String s) {
        try {
            File dir = new File(OUT).getParentFile();
            if (dir != null && !dir.exists()) dir.mkdirs();
            File t = new File(OUT);
            if (t.exists() && t.length() > 65536) return;
            FileOutputStream fo = new FileOutputStream(t, true);
            try {
                fo.write((s + "\n").getBytes("UTF-8"));
            } finally {
                fo.close();
            }
        } catch (Throwable ignored) {}
    }
}

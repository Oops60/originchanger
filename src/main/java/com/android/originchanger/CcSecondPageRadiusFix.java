package com.android.originchanger;

import android.view.View;

import java.io.FileWriter;
import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * 增大连接区二级页面（WiFi/蓝牙/流量/车机等）的圆角，接近 iOS 标准。
 *
 * vivo 的二级页面圆角来自 VivoColorAndCornerPicker.getSecondPageRadiusValue()，
 * 按 fillet 等级返回 11dp/32dp/45dp/63dp 之一（资源 0x77071dd5-d8，经
 * QsUtils.getFixedDimensionPixelSize 读成 px）。iOS 控制中心二级面板圆角约
 * 22pt（iPhone 屏宽 390pt），本机 360dp 屏宽 → 22dp ≈ density 4 → 88px。
 *
 * 修法：hook getSecondPageRadiusValue()（final，可 hook），返回 max(原值, 22dp)。
 * max 保证不会把当前更大的圆角改小；日志记录原值供确认当前档位。
 * 仅首次调用写一次日志，运行期零 IO。
 */
final class CcSecondPageRadiusFix {
    private static final String OUT = "/data/user_de/0/com.android.systemui/originchanger/second_page_radius.txt";
    private static final float IOS_RADIUS_DP = 22f;
    private static final float TARGET_BG_DP = 48f;  // 背景 drawable 目标圆角：调大到 48dp
    private static int logged = 0;

    static void install(XposedInterface xposed, ClassLoader cl) {
        try {
            Class<?> picker = Class.forName("com.vivo.systemuiplugin.systemui.qs.external.VivoColorAndCornerPicker", false, cl);
            Method m = picker.getDeclaredMethod("getSecondPageRadiusValue");
            m.setAccessible(true);
            xposed.hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object self = chain.getThisObject();
                    int orig = (Integer) chain.proceed();
                    int ios;
                    try {
                        // 用 Context 的 displayMetrics 拿 density
                        float density = 4.0f;
                        try {
                            android.content.Context ctx = (android.content.Context) self.getClass().getMethod("getLocalContext").invoke(self);
                            density = ctx.getResources().getDisplayMetrics().density;
                        } catch (Throwable t) {
                            // 反射拿不到就退回 4.0
                        }
                        ios = Math.round(IOS_RADIUS_DP * density);
                    } catch (Throwable t) {
                        ios = Math.round(IOS_RADIUS_DP * 4.0f);
                    }
                    int ret = Math.max(orig, ios);
                    if (logged < 3) {
                        logged++;
                        try {
                            FileWriter fw = new FileWriter(OUT, true);
                            fw.write("radius orig=" + orig + " ios=" + ios + " ret=" + ret + "\n");
                            fw.close();
                        } catch (Throwable ignored) {}
                    }
                    return ret;
                }
            });
            // 读背景 drawable 实际圆角，并调大到 TARGET_BG_DP
            try {
                Method bgm = picker.getDeclaredMethod("getSecondPageDetailBackgrount");
                bgm.setAccessible(true);
                xposed.hook(bgm).intercept(new XposedInterface.Hooker() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        Object d = chain.proceed();
                        try {
                            float cr = readCornerRadius(d);
                            float density = 4f;
                            float target = TARGET_BG_DP * density;
                            FileWriter fw = new FileWriter(OUT, true);
                            fw.write("bg drawable=" + d.getClass().getName() + " corner=" + cr + " target=" + target + "\n");
                            if (cr < target) {
                                setCornerRadius(d, target);
                                fw.write("  -> set " + target + "\n");
                            }
                            fw.close();
                        } catch (Throwable t) {
                            try {
                                FileWriter fw = new FileWriter(OUT, true);
                                fw.write("bg err " + t + "\n");
                                fw.close();
                            } catch (Throwable ignored) {}
                        }
                        return d;
                    }
                });
            } catch (Throwable t) {
                try {
                    FileWriter fw = new FileWriter(OUT, true);
                    fw.write("bg hook failed: " + t + "\n");
                    fw.close();
                } catch (Throwable ignored) {}
            }
        } catch (Throwable t) {
            try {
                FileWriter fw = new FileWriter(OUT, true);
                fw.write("install failed: " + t + "\n");
                fw.close();
            } catch (Throwable ignored) {}
        }
    }

    /** 反射读 drawable 的圆角（GradientDrawable.getCornerRadius / 逐层剥开）。 */
    private static float readCornerRadius(Object d) {
        Object cur = d;
        for (int i = 0; i < 6 && cur != null; i++) {
            if (cur instanceof android.graphics.drawable.GradientDrawable) {
                return ((android.graphics.drawable.GradientDrawable) cur).getCornerRadius();
            }
            if (cur instanceof android.graphics.drawable.RippleDrawable) {
                try {
                    Method m = cur.getClass().getMethod("getDrawable", int.class);
                    cur = m.invoke(cur, 0);
                    continue;
                } catch (Throwable t) { break; }
            }
            if (cur instanceof android.graphics.drawable.LayerDrawable) {
                try {
                    android.graphics.drawable.LayerDrawable ld = (android.graphics.drawable.LayerDrawable) cur;
                    cur = ld.getDrawable(0);
                    continue;
                } catch (Throwable t) { break; }
            }
            // 其它：尝试 getShape / getOutline
            try {
                Method m = cur.getClass().getMethod("getOutline");
                cur = m.invoke(cur);
                if (cur instanceof android.graphics.Outline) {
                    android.graphics.Outline o = (android.graphics.Outline) cur;
                    return o.getRadius();
                }
            } catch (Throwable t) {}
            break;
        }
        return -1f;
    }

    /** 递归设置 drawable 的圆角（GradientDrawable.setCornerRadius / 逐层剥开）。 */
    private static void setCornerRadius(Object d, float radius) {
        Object cur = d;
        for (int i = 0; i < 6 && cur != null; i++) {
            if (cur instanceof android.graphics.drawable.GradientDrawable) {
                ((android.graphics.drawable.GradientDrawable) cur).setCornerRadius(radius);
                return;
            }
            if (cur instanceof android.graphics.drawable.RippleDrawable) {
                try {
                    Method m = cur.getClass().getMethod("getDrawable", int.class);
                    cur = m.invoke(cur, 0);
                    continue;
                } catch (Throwable t) { return; }
            }
            if (cur instanceof android.graphics.drawable.LayerDrawable) {
                try {
                    android.graphics.drawable.LayerDrawable ld = (android.graphics.drawable.LayerDrawable) cur;
                    cur = ld.getDrawable(0);
                    continue;
                } catch (Throwable t) { return; }
            }
            return;
        }
    }
}

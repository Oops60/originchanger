package com.android.originchanger;

import android.view.View;

import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;

import io.github.libxposed.api.XposedInterface;

/**
 * 一次性诊断探针：连接区二级页面（蓝牙等）实际绘制的圆角来自哪里。
 *
 * 背景：
 *  - getSecondPageRadiusValue() 实测返回 252px（63dp），
 *    BaseDetailLayout.initCommonViews() 里 useTileRadius(false) + setCustomRadius(252,252)。
 *  - 但设备截图实测面板圆角 ≈ 126px（≈31.5dp，正好是 tile radius 31dp 的一半附近）。
 *  - getSecondPageDetailBackgrount() 在支持模糊的机型上不会被调用（bg hook 从未触发）。
 *
 * 探针记录三类调用（各限前 120 条）：
 *  1) VivoEffectHelper.getRadius() → mView 类名 + useTileRadius/tileRadius/customRadiusX/Y + 返回 Pair
 *  2) VivoEffectHelper.resizePath(FFFFFF) → mView 类名 + 6 个参数
 *  3) VivoMaterialBlurDelegator.setMaterialCornerRadius(View, 8 float) → view 类名 + 8 个值
 */
final class CcDetailRadiusProbe {

    private static final String DIR = "/data/user_de/0/com.android.systemui/originchanger/";
    private static final String FILE = "detail_radius_probe.txt";
    private static final int MAX_LINES = 120;

    private static int nGetRadius, nResize, nBlur;

    private CcDetailRadiusProbe() {}

    static void install(XposedInterface xposed, ClassLoader cl) {
        try {
            Class<?> helper = Class.forName(
                    "com.vivo.systemuiplugin.systemui.qs.utils.VivoEffectHelper", false, cl);

            // 1) getRadius()
            try {
                Method m = helper.getDeclaredMethod("getRadius");
                m.setAccessible(true);
                xposed.hook(m).intercept(chain -> {
                    Object ret = chain.proceed();
                    try {
                        if (nGetRadius < MAX_LINES) {
                            Object self = chain.getThisObject();
                            String cls = viewClass(self);
                            String s = "getRadius view=" + cls
                                    + " useTile=" + field(self, "useTileRadius")
                                    + " tile=" + field(self, "tileRadius")
                                    + " cx=" + field(self, "customRadiusX")
                                    + " cy=" + field(self, "customRadiusY")
                                    + " ret=" + ret;
                            append(s + "\n");
                            nGetRadius++;
                        }
                    } catch (Throwable ignored) {}
                    return ret;
                });
            } catch (Throwable t) {
                append("getRadius hook FAIL " + t + "\n");
            }

            // 2) resizePath(FFFFFF)
            try {
                Method m = helper.getDeclaredMethod("resizePath",
                        float.class, float.class, float.class,
                        float.class, float.class, float.class);
                m.setAccessible(true);
                xposed.hook(m).intercept(chain -> {
                    try {
                        if (nResize < MAX_LINES) {
                            Object self = chain.getThisObject();
                            List<Object> a = chain.getArgs();
                            String s = "resizePath view=" + viewClass(self)
                                    + " args=" + a;
                            append(s + "\n");
                            nResize++;
                        }
                    } catch (Throwable ignored) {}
                    return chain.proceed();
                });
            } catch (Throwable t) {
                append("resizePath hook FAIL " + t + "\n");
            }

            // 3) VivoMaterialBlurDelegator.setMaterialCornerRadius(View, 8 float)
            try {
                Class<?> d = Class.forName("com.vivo.blur.VivoMaterialBlurDelegator", false, cl);
                Method m = d.getDeclaredMethod("setMaterialCornerRadius",
                        View.class, float.class, float.class, float.class, float.class,
                        float.class, float.class, float.class, float.class);
                m.setAccessible(true);
                xposed.hook(m).intercept(chain -> {
                    try {
                        if (nBlur < MAX_LINES) {
                            List<Object> a = chain.getArgs();
                            Object v = a.size() > 0 ? a.get(0) : null;
                            String vc = v == null ? "null" : v.getClass().getName();
                            String s = "setMaterialCornerRadius view=" + vc
                                    + " vals=" + a.subList(1, a.size());
                            append(s + "\n");
                            nBlur++;
                        }
                    } catch (Throwable ignored) {}
                    return chain.proceed();
                });
            } catch (Throwable t) {
                append("setMaterialCornerRadius hook FAIL " + t + "\n");
            }

            append("probe installed ok\n");
        } catch (Throwable t) {
            append("probe install FAIL " + t + "\n");
        }
    }

    private static String viewClass(Object helperSelf) {
        try {
            Object v = field(helperSelf, "mView");
            return v == null ? "null" : v.getClass().getName();
        } catch (Throwable t) {
            return "?";
        }
    }

    private static Object field(Object o, String name) {
        try {
            Class<?> c = o.getClass();
            while (c != null) {
                try {
                    Field f = c.getDeclaredField(name);
                    f.setAccessible(true);
                    return f.get(o);
                } catch (NoSuchFieldException e) {
                    c = c.getSuperclass();
                }
            }
        } catch (Throwable ignored) {}
        return "?";
    }

    private static void append(String text) {
        try {
            File dir = new File(DIR);
            if (!dir.exists()) dir.mkdirs();
            File target = new File(dir, FILE);
            if (target.exists() && target.length() > 262144) return;
            FileOutputStream fo = new FileOutputStream(target, true);
            try {
                fo.write(text.getBytes("UTF-8"));
            } finally {
                fo.close();
            }
        } catch (Throwable ignored) {}
    }
}

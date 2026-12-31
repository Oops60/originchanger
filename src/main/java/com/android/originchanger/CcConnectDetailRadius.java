package com.android.originchanger;

import android.view.View;
import android.view.ViewParent;

import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import io.github.libxposed.api.XposedInterface;

/**
 * Wi-Fi / 蓝牙子格详情页（二级页）外框圆角 —— 精确改为 32dp（128px @ density 4.0）。
 *
 * 实测与源码结论：
 *   · 可见外框圆角由 mRealDetailView（VivoEffectLinearLayout）的 customRadius 决定，
 *     它经 VivoEffectHelper 画玻璃裁剪 path 与材质圆角。
 *   · 只改 onFinishInflate 无效，因为 BaseDetailLayout 的 onSystemFilletChanged(II) 回调
 *     （以及 initCommonViews 等）会再次执行 mDetailRadius = getSecondPageRadiusValue()(=252px)
 *     并调 mRealDetailView.setCustomRadius(252,252)，把之前的覆盖全部冲掉。
 *
 * 本类做法（精确、不被覆盖）：
 *   1) hook VivoEffectLinearLayout.setCustomRadius(FF)：仅当 self 是目标面板实例的
 *      mRealDetailView（父链面板类名匹配 + 字段引用 == 比对，绝不误伤面板内其它 View），
 *      把入参改为 32dp，同时把面板 mDetailRadius 字段同步为 128px（供 showWithAnim 等
 *      的 cardRadiusEnd 与 mCoverContainer 动画插值读取，静态与动画圆角一致）。
 *   2) hook 目标两类 onFinishInflate AFTER：提前写一次 mDetailRadius 字段。
 *   3) 记录「原生本来要设的非目标半径 + 调用栈前 5 帧」（最多 10 条，一次性覆盖写固定小文件），
 *      实证确认是谁在反复重刷圆角，文件绝不增长膨胀。
 */
final class CcConnectDetailRadius {

    static final boolean ENABLED = true;

    private static final float TARGET_DP = 32f;

    private static final String CLS_WIFI = "FakeWifiDetailLayout";
    private static final String CLS_BT = "FakeBluetoothDetailLayout";
    private static final String CLS_WIFI_FULL =
            "com.vivo.systemuiplugin.systemui.qs.wifi.FakeWifiDetailLayout";
    private static final String CLS_BT_FULL =
            "com.vivo.systemuiplugin.systemui.qs.bluetooth.FakeBluetoothDetailLayout";
    private static final String CLS_EFFECT_LINEAR =
            "com.vivo.systemuiplugin.systemui.qs.ui.VivoEffectLinearLayout";

    private static final List<String> sOverwriteLogs = new ArrayList<>();

    private CcConnectDetailRadius() {}

    static void install(final XposedInterface xposed, final ClassLoader pluginCl,
                        final CcBigCardCorner.LogSink sink) {
        if (!ENABLED || xposed == null || pluginCl == null) return;
        StringBuilder report = new StringBuilder();

        // 1) 拦截主容器 setCustomRadius：所有重刷入口统一归一到 32dp
        try {
            Class<?> linearCls = Class.forName(CLS_EFFECT_LINEAR, false, pluginCl);
            Method m = linearCls.getDeclaredMethod("setCustomRadius", float.class, float.class);
            m.setAccessible(true);
            xposed.hook(m).intercept(chain -> {
                Object selfObj = chain.getThisObject();
                if (selfObj instanceof View) {
                    View v = (View) selfObj;
                    View panel = findTargetPanel(v);
                    if (panel != null) {
                        try {
                            float density = v.getResources().getDisplayMetrics().density;
                            float want = TARGET_DP * density;
                            float origR = 0f;
                            Object a0 = chain.getArg(0);
                            if (a0 instanceof Float) origR = (Float) a0;
                            if (Math.abs(origR - want) > 0.5f) {
                                recordOverwrite(v, origR, want);
                            }
                            // 同步 mDetailRadius，保证动画 cardRadiusStart/End 与外层裁剪用同一值
                            Field fr = findField(panel.getClass(), "mDetailRadius");
                            if (fr != null) {
                                fr.setAccessible(true);
                                fr.setInt(panel, Math.round(want));
                            }
                            return chain.proceed(new Object[]{want, want});
                        } catch (Throwable t) {
                            return chain.proceed();
                        }
                    }
                }
                return chain.proceed();
            });
            report.append("setCustomRadius hook OK\n");
        } catch (Throwable t) {
            report.append("setCustomRadius hook FAIL: ").append(t).append('\n');
        }

        // 2) onFinishInflate AFTER 提前写字段
        for (String clsName : new String[]{CLS_WIFI_FULL, CLS_BT_FULL}) {
            try {
                Class<?> c = Class.forName(clsName, false, pluginCl);
                Method m = c.getDeclaredMethod("onFinishInflate");
                m.setAccessible(true);
                xposed.hook(m).intercept(chain -> {
                    Object r = chain.proceed();
                    try {
                        View v = (View) chain.getThisObject();
                        float density = v.getResources().getDisplayMetrics().density;
                        int px = Math.round(TARGET_DP * density);
                        Field fr = findField(v.getClass(), "mDetailRadius");
                        if (fr != null) {
                            fr.setAccessible(true);
                            fr.setInt(v, px);
                        }
                    } catch (Throwable ignored) {
                    }
                    return r;
                });
                report.append("onFinishInflate OK ").append(clsName).append('\n');
            } catch (Throwable t) {
                report.append("onFinishInflate SKIP ").append(clsName).append(' ').append(t).append('\n');
            }
        }

        writeSmall("connectdetailradius.mark", report.toString());
        if (sink != null) {
            sink.log(android.util.Log.INFO, "ConnectDetailR", "installed v2 -> " + TARGET_DP + "dp");
        }
    }

    /** 若 v 是目标面板实例的 mRealDetailView，返回该面板实例；否则返回 null。 */
    private static View findTargetPanel(View v) {
        ViewParent p = v.getParent();
        int guard = 0;
        while (p != null && guard++ < 14) {
            if (p instanceof View) {
                String name = p.getClass().getName();
                if (name.equals(CLS_WIFI_FULL) || name.equals(CLS_BT_FULL)) {
                    View panel = (View) p;
                    try {
                        Field f = findField(panel.getClass(), "mRealDetailView");
                        if (f != null) {
                            f.setAccessible(true);
                            if (f.get(panel) == v) {
                                return panel;
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                    return null;
                }
            }
            p = p.getParent();
        }
        return null;
    }

    private static void recordOverwrite(View v, float origR, float want) {
        String top;
        try {
            StackTraceElement[] st = Thread.currentThread().getStackTrace();
            StringBuilder sb = new StringBuilder();
            int printed = 0;
            for (StackTraceElement e : st) {
                String cn = e.getClassName();
                if (cn.startsWith("java.lang.Thread") || cn.startsWith("com.android.originchanger.CcConnectDetailRadius")) {
                    continue;
                }
                sb.append(cn.substring(cn.lastIndexOf('.') + 1)).append('.').append(e.getMethodName()).append(" > ");
                if (++printed >= 5) break;
            }
            top = sb.toString();
        } catch (Throwable t) {
            top = "?";
        }
        String line = "orig=" + origR + " -> " + want + " parent=" + v.getParent() + " stack: " + top + "\n";
        synchronized (sOverwriteLogs) {
            if (sOverwriteLogs.size() >= 10) return;
            sOverwriteLogs.add(line);
            final String dump;
            StringBuilder all = new StringBuilder();
            for (String s : sOverwriteLogs) all.append(s);
            dump = all.toString();
            new Thread(new Runnable() {
                @Override public void run() {
                    writeSmall("connectdetailradius.overwrites.log", dump);
                }
            }, "DetailRLog").start();
        }
    }

    private static Field findField(Class<?> c, String name) {
        while (c != null) {
            try {
                return c.getDeclaredField(name);
            } catch (Throwable ignored) {
            }
            c = c.getSuperclass();
        }
        return null;
    }

    private static void writeSmall(String name, String text) {
        try {
            File dir = new File("/data/user_de/0/com.android.systemui/originchanger/");
            if (!dir.exists()) dir.mkdirs();
            FileOutputStream fo = new FileOutputStream(new File(dir, name), false);
            try {
                fo.write(text.getBytes(StandardCharsets.UTF_8));
            } finally {
                fo.close();
            }
        } catch (Throwable ignored) {
        }
    }
}

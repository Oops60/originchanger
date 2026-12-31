package com.android.originchanger;

import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;

import io.github.libxposed.api.XposedInterface;

/**
 * 一次性探针：确认「控制中心格子像素高」到底由谁决定。
 *
 * 静态依据（本次已实证，2026-12-26）：
 *  - FlowLayoutManager.smali L87   iput p1, p0, ->cellHeight:I
 *      即 cellHeight 就是构造器第 1 个 int 参数，columnCount 写死 4。
 *  - VivoSuperQSContainer.smali L2888-2937（位于 onAttachedToWindow 内）
 *      v7 = QsUtils.getFixedDimensionPixelSize(0x77071f7e)  // flow_row_spacing
 *      v8 = QsUtils.getFixedDimensionPixelSize(0x77072017)  // tile_1x2_height
 *      v8 = v8 + v7                                          // 80 + 224 = 304（原生）
 *      new FlowLayoutManager(v8, Lambda6, true, 0x16)
 *  - 实测格子高 328 = 248 + 80 → 与上式同构，故格子高极可能就是 cellHeight。
 *
 * 探针做两件事：
 *  1) hook FlowLayoutManager.<init>，记录每次构造拿到的 cellHeight（若从不触发说明 hook 没装上）；
 *  2) hook VivoSuperQSContainer.onAttachedToWindow，反射读 firstLayoutManager.cellHeight
 *     —— 这是「布局真正在用的行高」，绕过一切 hook 拦截的干扰。
 *
 * 定论后把 ENABLED 改 false。
 */
final class CcFlowProbe {

    private static final String TAG = "CcFlowProbe";

    /** 定论后改成 false 即可整体停用（代码保留，零风险）。 */
    static final boolean ENABLED = true;

    private static final String CLS_FLM =
            "com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.view.FlowLayoutManager";
    private static final String CLS_FN1 = "kotlin.jvm.functions.Function1";
    private static final String CLS_CTN =
            "com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.VivoSuperQSContainer";

    private static final String DIR =
            "/data/user_de/0/com.android.systemui/originchanger/";

    private CcFlowProbe() {}

    static void install(XposedInterface xposed, ClassLoader pluginCl,
                        CcBigCardCorner.LogSink sink) {
        if (!ENABLED || xposed == null || pluginCl == null) return;

        // ── 1) FlowLayoutManager 构造器 ───────────────────────────────
        try {
            Class<?> flm = Class.forName(CLS_FLM, false, pluginCl);
            Class<?> fn1 = Class.forName(CLS_FN1, false, pluginCl);
            Constructor<?> c = flm.getDeclaredConstructor(
                    int.class, fn1, boolean.class, int.class);
            c.setAccessible(true);
            xposed.hook(c).intercept(chain -> {
                try {
                    List<Object> a = chain.getArgs();
                    Object h = a.size() > 0 ? a.get(0) : "?";
                    Object first = a.size() > 2 ? a.get(2) : "?";
                    Object cols = a.size() > 3 ? a.get(3) : "?";
                    append("flowlm.mark",
                            "ctor cellH=" + h + " isFirst=" + first
                                    + " cols=" + cols + "\n");
                } catch (Throwable ignored) {
                }
                return chain.proceed();
            });
            append("flowprobe.install", "flm-ctor hook ok\n");
            sink.log(android.util.Log.INFO, TAG, "FlowLayoutManager.<init> hooked ok");
        } catch (Throwable t) {
            append("flowprobe.install", "flm-ctor hook FAIL " + t + "\n");
            sink.log(android.util.Log.WARN, TAG, "flm hook fail: " + t);
        }

        // ── 2) 容器 attach 后读真正在用的 cellHeight ────────────────────
        try {
            Class<?> ctn = Class.forName(CLS_CTN, false, pluginCl);
            Method m = ctn.getDeclaredMethod("onAttachedToWindow");
            m.setAccessible(true);
            xposed.hook(m).intercept(chain -> {
                Object r = chain.proceed();
                try {
                    Object self = chain.getThisObject();
                    dumpLm(ctn, self, "firstLayoutManager", "first");
                } catch (Throwable t) {
                    append("flowlm.mark", "attach-probe err " + t + "\n");
                }
                return r;
            });
            append("flowprobe.install", "container-onAttach hook ok\n");
        } catch (Throwable t) {
            append("flowprobe.install", "container hook FAIL " + t + "\n");
            sink.log(android.util.Log.WARN, TAG, "container hook fail: " + t);
        }
    }

    /** 反射读容器里的某个 LayoutManager 字段，并把 cellHeight / columnCount 落盘。 */
    private static void dumpLm(Class<?> ctn, Object self, String fname, String tag) {
        try {
            Field f = ctn.getDeclaredField(fname);
            f.setAccessible(true);
            Object lm = f.get(self);
            if (lm == null) {
                append("flowlm.mark", tag + " " + fname + " = null\n");
                return;
            }
            Class<?> c = lm.getClass();
            int ch = -1, cc = -1;
            try {
                Field f1 = c.getField("cellHeight");
                ch = f1.getInt(lm);
            } catch (Throwable ignored) {
            }
            try {
                Field f2 = c.getField("columnCount");
                cc = f2.getInt(lm);
            } catch (Throwable ignored) {
            }
            append("flowlm.mark",
                    tag + " " + fname + " cellHeight=" + ch
                            + " columnCount=" + cc + "\n");
        } catch (Throwable t) {
            append("flowlm.mark", tag + " " + fname + " reflect-err " + t + "\n");
        }
    }

    /** 已达 256KB 上限的文件，记在内存里，避免热路径上每次调用都 stat 文件系统。 */
    private static final java.util.HashSet<String> sFull = new java.util.HashSet<>();
    private static volatile boolean sDirOk = false;

    /** 进程名：SystemUI 与 musicwidgetmix 两个进程共用同一个日志文件，没它分不清谁写的。 */
    private static final String PROC = procName();

    private static String procName() {
        try {
            java.io.InputStream is = new java.io.FileInputStream("/proc/self/cmdline");
            byte[] buf = new byte[128];
            int n = is.read(buf);
            is.close();
            if (n <= 0) return "?";
            String s = new String(buf, 0, n, java.nio.charset.StandardCharsets.UTF_8);
            int z = s.indexOf('\0');
            s = (z >= 0 ? s.substring(0, z) : s).trim();
            return s.isEmpty() ? "?" : s;
        } catch (Throwable t) {
            return "?";
        }
    }

    static void append(String file, String text) {
        synchronized (sFull) {
            if (sFull.contains(file)) return;
        }
        try {
            File dir = new File(DIR);
            if (!sDirOk) {
                if (!dir.exists()) dir.mkdirs();
                sDirOk = true;
            }
            File target = new File(dir, file);
            // 上限保护：超过 256KB 直接不写，避免再出现 264MB 那种事故
            if (target.exists() && target.length() > 262144) {
                synchronized (sFull) { sFull.add(file); }
                return;
            }
            FileOutputStream fo = new FileOutputStream(target, true);
            try {
                fo.write((PROC + " " + text).getBytes("UTF-8"));
            } finally {
                fo.close();
            }
        } catch (Throwable ignored) {
        }
    }
}

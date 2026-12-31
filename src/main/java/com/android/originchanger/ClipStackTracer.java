package com.android.originchanger;

import android.graphics.Rect;
import android.view.View;
import android.view.ViewGroup;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import java.io.FileWriter;
import java.lang.reflect.Method;
import java.util.ArrayList;

/**
 * 极低频诊断：只 hook 三个裁剪属性 setter（非 draw/clipRect），
 * 仅在调用作用于 privacy 相关视图/容器且是在"打开裁剪"时记录调用栈。
 * 自带每秒调用数熔断（>400 次暂停 3s）与写文件节流（200ms），防止任何卡顿。
 */
public class ClipStackTracer {
    private static final String DIR = "/data/user_de/0/com.android.systemui/originchanger/";
    private static volatile boolean sEnabled = true;
    private static long sWindowStart = 0;
    private static int sCount = 0;
    private static long sMuteUntil = 0;
    private static long sLastWrite = 0;
    private static final ArrayList<String> sBuf = new ArrayList<>();

    public static void install(XposedModule module) {
        int n = 0;
        try {
            Method m1 = ViewGroup.class.getDeclaredMethod("setClipChildren", boolean.class);
            module.hook(m1).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object a0 = chain.getArg(0);
                    if (sEnabled && Boolean.TRUE.equals(a0)) inspect(chain, "setClipChildren(true)");
                    return chain.proceed();
                }
            });
            n++;
            Method m2 = View.class.getDeclaredMethod("setClipBounds", Rect.class);
            module.hook(m2).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object a0 = chain.getArg(0);
                    if (sEnabled && a0 instanceof Rect) inspect(chain, "setClipBounds(" + a0 + ")");
                    return chain.proceed();
                }
            });
            n++;
            Method m3 = View.class.getDeclaredMethod("setClipToOutline", boolean.class);
            module.hook(m3).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object a0 = chain.getArg(0);
                    if (sEnabled && Boolean.TRUE.equals(a0)) inspect(chain, "setClipToOutline(true)");
                    return chain.proceed();
                }
            });
            n++;
        } catch (Throwable t) {
            CcGroupExpand.debugMarkStatic("cliptracer-fail");
        }
        CcGroupExpand.debugMarkStatic("cliptracer-" + n);
    }

    private static void inspect(XposedInterface.Chain chain, String what) {
        try {
            long now = System.currentTimeMillis();
            if (now < sMuteUntil) return;
            if (now - sWindowStart > 1000) { sWindowStart = now; sCount = 0; }
            if (++sCount > 400) { sMuteUntil = now + 3000; return; }

            View v = (View) chain.getThisObject();
            String path = viewPath(v);
            if (path == null) return; // 与 privacy 无关

            StringBuilder sb = new StringBuilder();
            sb.append(now % 100000).append(' ').append(what).append(" on ").append(path);
            StackTraceElement[] st = new Throwable().getStackTrace();
            int shown = 0;
            for (StackTraceElement e : st) {
                String cls = e.getClassName();
                if (cls.startsWith("android.view.View") || cls.startsWith("com.android.originchanger")
                        || cls.startsWith("java.lang") || cls.startsWith("org.lsposed") || cls.contains("Xposed")) continue;
                sb.append("\n    at ").append(cls).append('.').append(e.getMethodName())
                  .append('(').append(e.getFileName()).append(':').append(e.getLineNumber()).append(')');
                if (++shown >= 7) break;
            }
            synchronized (sBuf) {
                if (sBuf.size() < 120) sBuf.add(sb.toString());
                if (now - sLastWrite > 200) {
                    sLastWrite = now;
                    String out;
                    if (sBuf.size() > 80) sBuf.subList(0, 40).clear();
                    StringBuilder all = new StringBuilder();
                    for (String s : sBuf) all.append(s).append("\n");
                    out = all.toString();
                    try {
                        FileWriter fw = new FileWriter(DIR + "clip_stack_log.txt", false);
                        fw.write(out);
                        fw.close();
                    } catch (Throwable ignored) {}
                }
            }
        } catch (Throwable ignored) {}
    }

    /** 若 v 自身是 privacy 相关、或它父链中含 privacy/superCenter 容器则返回描述，否则 null */
    private static String viewPath(View v) {
        StringBuilder chain = new StringBuilder();
        View cur = v;
        boolean hit = false;
        for (int i = 0; i < 12 && cur != null; i++) {
            String cls = cur.getClass().getSimpleName();
            String idName = idName(cur);
            if (cls.contains("Privacy") || (idName != null && idName.contains("privacy"))
                    || cls.contains("superCenter") || cls.contains("qs_status_icons") || cls.contains("SplitQs")) {
                hit = true;
            }
            if (i > 0) chain.append(" <- ");
            chain.append(cls).append(idName != null ? "#" + idName : "");
            android.view.ViewParent p = cur.getParent();
            cur = (p instanceof View) ? (View) p : null;
        }
        return hit ? chain.toString() : null;
    }

    private static String idName(View v) {
        try {
            int id = v.getId();
            if (id <= 0) return null;
            String n = v.getResources().getResourceEntryName(id);
            return n;
        } catch (Throwable t) { return null; }
    }
}

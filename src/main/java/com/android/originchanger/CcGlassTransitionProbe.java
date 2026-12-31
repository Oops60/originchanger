package com.android.originchanger;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;

import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;

import io.github.libxposed.api.XposedInterface;

/**
 * 一二级过渡跳变只读探针 v4（不改任何参数与画面，不 hook 全局 View.setAlpha）。
 *
 * v3 结论：亮度二级页过渡期间没有任何 VivoMaterialBlurDelegator 模糊半径调用、没有
 * updateBgViewAlpha、没有壁纸可见性切换 —— 说明跳变不经这些 Java 材质 setter。
 * 同时 v3 存在窗口在 proceed() 之后开启、多窗口 clear 互清两个漏数缺陷。
 *
 * v4 方法（直接抓「画面属性突变」本身）：
 *   1) 窗口在 chain.proceed() 【之前】开启；多入口连续触发合并进同一会话，不 clear。
 *   2) 会话期间每 16ms 采样一次目标 detail 子树（≤6 层）与根视图中带 Blur/Floor 的背景层，
 *      记录 alpha / visibility / scaleX / scaleY，仅当与上次相比发生突跳时写一条记录
 *      （阈值：alpha 变化>0.2，vis 改变，scale 变化>0.12）——平滑插值不会超阈值，只有突跳会。
 *   3) 同时保留 VivoMaterialBlurDelegator / WallpaperClientUtils 的 Java 事件记录。
 *   所有记录都在主线程顺序写入同一个 List，天然按时间排序；会话结束后台线程一次性写文件。
 */
final class CcGlassTransitionProbe {

    static final boolean ENABLED = true;

    private static final String CLS_BAR_DETAIL =
            "com.vivo.systemuiplugin.systemui.qs.ui.VivoQsBarDetail";
    private static final String CLS_BASE_DETAIL =
            "com.vivo.systemuiplugin.systemui.qs.ui.BaseDetailLayout";
    private static final String CLS_BLUR_DEL =
            "com.vivo.blur.VivoMaterialBlurDelegator";
    private static final String CLS_WALL_UTIL =
            "com.vivo.systemuiplugin.systemui.statusbar.utils.WallpaperClientUtils";

    private static final String DIR =
            "/data/user_de/0/com.android.systemui/originchanger/";
    private static final long SESSION_MS = 2600L;
    private static final long SAMPLE_STEP_MS = 16L;
    private static final int MAX_LOGS = 6000;

    private static Handler sHandler;
    private static volatile boolean sActive = false;
    private static long sT0 = 0L;
    private static List<String> sLog = new ArrayList<>();
    private static final List<View> sTargets = new ArrayList<>();
    private static float[] sLastAlpha;
    private static int[] sLastVis;
    private static float[] sLastScale;
    private static int sSessionSeq = 0;
    private static String sModeLabel = "";

    private CcGlassTransitionProbe() {}

    static void install(final XposedInterface xposed, final ClassLoader pluginCl,
                        final CcBigCardCorner.LogSink sink) {
        if (!ENABLED || xposed == null || pluginCl == null) return;
        StringBuilder rep = new StringBuilder();
        try {
            sHandler = new Handler(Looper.getMainLooper());

            // Java 材质包装类事件（辅助对照）
            Class<?> bd = Class.forName(CLS_BLUR_DEL, false, pluginCl);
            for (Method m : bd.getDeclaredMethods()) {
                String n = m.getName();
                if (!(n.equals("setMaterialBlurRadius") || n.equals("setMaterialScale")
                        || n.equals("setMaterial") || n.equals("setGlassEffectCustomized")
                        || n.equals("clearMaterial"))) continue;
                try {
                    m.setAccessible(true);
                    final String label = "Del." + n;
                    xposed.hook(m).intercept(chain -> {
                        if (sActive) {
                            StringBuilder a = new StringBuilder();
                            View tv = null;
                            for (int i = 0; i < m.getParameterTypes().length; i++) {
                                Object v = chain.getArg(i);
                                if (i == 0 && v instanceof View) { tv = (View) v; continue; }
                                if (a.length() > 0) a.append(',');
                                a.append(v instanceof Float ? String.format(Locale.US, "%.3f", (Float) v) : String.valueOf(v));
                            }
                            addLog(label + "(" + a + ")" + (tv != null ? " " + brief(tv) : ""));
                        }
                        return chain.proceed();
                    });
                    rep.append("OK ").append(label).append('\n');
                } catch (Throwable t) {
                    rep.append("FAIL ").append(n).append('\n');
                }
            }
            try {
                Class<?> wu = Class.forName(CLS_WALL_UTIL, false, pluginCl);
                Method wm = wu.getDeclaredMethod("updateWallpaperClientVisibility", boolean.class);
                wm.setAccessible(true);
                xposed.hook(wm).intercept(chain -> {
                    if (sActive) addLog("WALL.updateWallpaperClientVisibility(" + chain.getArg(0) + ")");
                    return chain.proceed();
                });
                rep.append("OK wallpaperVis\n");
            } catch (Throwable ignored) {
            }

            // 动画窗口：proceed 之前开启会话
            int winHooks = 0;
            for (String cn : new String[]{CLS_BAR_DETAIL, CLS_BASE_DETAIL}) {
                try {
                    Class<?> dc = Class.forName(cn, false, pluginCl);
                    for (Method m : dc.getDeclaredMethods()) {
                        if (m.getParameterCount() != 0) continue;
                        final String mode;
                        if ("showWithAnim".equals(m.getName())) mode = "OPEN";
                        else if ("hideWithAnim".equals(m.getName())) mode = "CLOSE";
                        else continue;
                        m.setAccessible(true);
                        final String tagC = dc.getSimpleName();
                        xposed.hook(m).intercept(chain -> {
                            try {
                                Object self = chain.getThisObject();
                                onTrigger(mode + "_" + tagC, self instanceof View ? (View) self : null);
                            } catch (Throwable ignored) {
                            }
                            return chain.proceed();
                        });
                        winHooks++;
                    }
                } catch (Throwable t) {
                    rep.append("FAIL win ").append(cn).append('\n');
                }
            }

            rep.append("winHooks=").append(winHooks).append('\n');
            writeSmall("glasstrans4.install.log", rep.toString());
        } catch (Throwable t) {
            writeSmall("glasstrans4.install.log", rep + "\nERR " + t);
        }
    }

    private static synchronized void onTrigger(String mode, View detail) {
        long now = SystemClock.uptimeMillis();
        if (sActive && now - sT0 < 1200L) {
            // 合并进当前会话：只追加标签和新的目标子树，不重置时间基准、不清数据
            sModeLabel = sModeLabel + "+" + mode;
            if (detail != null) collectTargets(detail, 0, new IdentityHashMap<View, Boolean>());
            addLog("== extra trigger " + mode + " ==");
            return;
        }
        // 若已有会话在收尾（超过合并窗口但仍在采样），忽略本次触发，避免重叠混乱
        if (sActive) {
            addLog("== ignored trigger (late) " + mode + " ==");
            return;
        }
        sSessionSeq++;
        sT0 = now;
        sLog = new ArrayList<>();
        sTargets.clear();
        sModeLabel = mode;
        if (detail != null) collectTargets(detail, 0, new IdentityHashMap<View, Boolean>());
        // 把根视图里的背景模糊层也纳入采样
        if (detail != null) {
            try {
                View root = detail.getRootView();
                if (root instanceof ViewGroup) collectBgLayers((ViewGroup) root, 0, new IdentityHashMap<View, Boolean>());
            } catch (Throwable ignored) {
            }
        }
        sLastAlpha = new float[sTargets.size()];
        sLastVis = new int[sTargets.size()];
        sLastScale = new float[sTargets.size()];
        for (int i = 0; i < sTargets.size(); i++) {
            View v = sTargets.get(i);
            sLastAlpha[i] = v.getAlpha();
            sLastVis[i] = v.getVisibility();
            sLastScale[i] = v.getScaleX();
        }
        sActive = true;
        addLog("== SESSION START " + mode + " targets=" + sTargets.size() + " ==");

        final int mySeq = sSessionSeq;
        sHandler.postDelayed(new Runnable() {
            @Override public void run() {
                if (!sActive || sSessionSeq != mySeq) return;
                sampleStep();
                sHandler.postDelayed(this, SAMPLE_STEP_MS);
            }
        }, SAMPLE_STEP_MS);

        sHandler.postDelayed(new Runnable() {
            @Override public void run() {
                if (sSessionSeq != mySeq) return;
                finishSession();
            }
        }, SESSION_MS);
    }

    private static void sampleStep() {
        long dt = SystemClock.uptimeMillis() - sT0;
        if (sTargets.size() != sLastAlpha.length) {
            // 会话合并过新目标：扩展状态数组
            int n = sTargets.size();
            float[] a = new float[n]; System.arraycopy(sLastAlpha, 0, a, 0, sLastAlpha.length);
            int[] vi = new int[n]; System.arraycopy(sLastVis, 0, vi, 0, sLastVis.length);
            float[] sx = new float[n]; System.arraycopy(sLastScale, 0, sx, 0, sLastScale.length);
            for (int i = sLastAlpha.length; i < n; i++) {
                View v = sTargets.get(i);
                a[i] = v.getAlpha(); vi[i] = v.getVisibility(); sx[i] = v.getScaleX();
            }
            sLastAlpha = a; sLastVis = vi; sLastScale = sx;
        }
        for (int i = 0; i < sTargets.size(); i++) {
            View v = sTargets.get(i);
            float a = v.getAlpha();
            int vis = v.getVisibility();
            float sx = v.getScaleX();
            boolean jumpA = Math.abs(a - sLastAlpha[i]) > 0.2f;
            boolean jumpV = vis != sLastVis[i];
            boolean jumpS = Math.abs(sx - sLastScale[i]) > 0.12f;
            if (jumpA || jumpV || jumpS) {
                StringBuilder sb = new StringBuilder(120);
                sb.append("PROP ").append(brief(v)).append(" : ");
                if (jumpA) sb.append("alpha ").append(fmt(sLastAlpha[i])).append("->").append(fmt(a)).append(' ');
                if (jumpV) sb.append("vis ").append(sLastVis[i]).append("->").append(vis).append(' ');
                if (jumpS) sb.append("sx ").append(fmt(sLastScale[i])).append("->").append(fmt(sx)).append(' ');
                addLogRaw(dt, sb.toString());
                sLastAlpha[i] = a;
                sLastVis[i] = vis;
                sLastScale[i] = sx;
            }
        }
    }

    private static void finishSession() {
        String dump;
        synchronized (CcGlassTransitionProbe.class) {
            sActive = false;
            StringBuilder sb = new StringBuilder();
            sb.append("mode=").append(sModeLabel).append(" logs=").append(sLog.size()).append('\n');
            for (String s : sLog) sb.append(s).append('\n');
            dump = sb.toString();
            sTargets.clear();
            sLog = new ArrayList<>();
        }
        final String out = dump;
        final int sq = sSessionSeq % 8;
        new Thread(new Runnable() {
            @Override public void run() {
                writeSmall("glasstrans4." + sq + ".log", out);
                writeSmall("glasstrans4.last.log", out);
            }
        }, "GlassTrans4W").start();
    }

    private static void addLog(String s) {
        synchronized (CcGlassTransitionProbe.class) {
            if (!sActive || sLog.size() >= MAX_LOGS) return;
            addLogRaw(SystemClock.uptimeMillis() - sT0, s);
        }
    }

    private static void addLogRaw(long dt, String s) {
        sLog.add(dt + "ms " + s);
    }

    private static String fmt(float f) {
        return String.format(Locale.US, "%.2f", f);
    }

    private static String brief(View v) {
        return "[" + v.getClass().getSimpleName() + ' ' + v.getWidth() + 'x' + v.getHeight()
                + " id=" + idName(v) + ']';
    }

    private static String idName(View v) {
        try {
            if (v.getId() == View.NO_ID) return "";
            return v.getResources().getResourceEntryName(v.getId());
        } catch (Throwable t) {
            return "";
        }
    }

    private static void collectTargets(View v, int depth, IdentityHashMap<View, Boolean> seen) {
        if (v == null || depth > 5 || sTargets.size() > 120 || seen.containsKey(v)) return;
        seen.put(v, Boolean.TRUE);
        sTargets.add(v);
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                collectTargets(g.getChildAt(i), depth + 1, seen);
            }
        }
    }

    private static void collectBgLayers(ViewGroup g, int depth, IdentityHashMap<View, Boolean> seen) {
        if (g == null || depth > 4 || seen.containsKey(g)) return;
        seen.put(g, Boolean.TRUE);
        for (int i = 0; i < g.getChildCount(); i++) {
            View c = g.getChildAt(i);
            if (c == null) continue;
            String cn = c.getClass().getName();
            String idn = idName(c);
            if (cn.contains("Blur") || idn.contains("blur") || idn.contains("floor")) {
                if (!sTargets.contains(c) && sTargets.size() < 140) sTargets.add(c);
            }
            if (c instanceof ViewGroup) collectBgLayers((ViewGroup) c, depth + 1, seen);
        }
    }

    private static void writeSmall(String name, String text) {
        try {
            File dir = new File(DIR);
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

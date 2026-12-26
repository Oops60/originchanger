package com.android.originchanger;

import android.util.Log;
import android.view.View;
import android.view.ViewParent;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.Set;

import io.github.libxposed.api.XposedInterface;

/**
 * 二级展开动画 —— 实测探针（只观察，不改任何值）。
 *
 * ══════════════════════════════════════════════════════════════
 * 背景
 * ══════════════════════════════════════════════════════════════
 * 用户反馈：
 *   「动画期间还是按系统原生的所有尺寸和圆角，
 *     导致跟一级界面交接可以很明显的发现跳变」
 *
 * 已知（设备实测，不是静态推断）：
 *   · 二级展开入口 = VivoQsBarDetail.showWithAnim()
 *     实测对象 VivoVolumeDetail（音量二级页）
 *   · 二级页面圆角原生 = 252px = 63dp（density 4.0）
 *   · 连接区大卡原生圆角 = 124px，小磁贴 = 101.5px
 *     ⇒ 系统圆角**按 View 尺寸等比缩放**，不是固定值
 *
 * ══════════════════════════════════════════════════════════════
 * 本探针要回答的问题
 * ══════════════════════════════════════════════════════════════
 *   1. 二级页面根 View 的真实尺寸是多少？
 *   2. 它的圆角来自哪里 —— setCustomRadius？resizePath？还是别的？
 *   3. 动画过程中（setScaleX 变化时）圆角是否跟着变？
 *   4. 一级页面（VivoEffectSimpleView）在同一时刻的值是多少？
 *
 * 只写标记，不修改任何东西。拿到数据后再决定改哪里。
 */
final class CcAnimProbe {

    private static final String TAG = "CcAnimProbe";

    private static final String CLS_BAR_DETAIL =
            "com.vivo.systemuiplugin.systemui.qs.ui.VivoQsBarDetail";

    private static final String CLS_EFFECT_LINEAR =
            "com.vivo.systemuiplugin.systemui.qs.ui.VivoEffectLinearLayout";

    private static final String CLS_TRANSITION_CONTAINER =
            "com.vivo.systemuiplugin.systemui.qs.ui.VivoQsTransitionContainer";

    /** 每个 view 身份只写一次详情，避免刷爆文件。 */
    private static final Set<String> DUMPED = new HashSet<>();

    private static int hitCount;

    interface LogSink {
        void log(int priority, String tag, String msg);
    }

    private CcAnimProbe() {}

    static void install(final XposedInterface xposed, final ClassLoader pluginCl,
                        final LogSink sink) {
        if (xposed == null || pluginCl == null) return;
        try {
            Class<?> cls = Class.forName(CLS_BAR_DETAIL, false, pluginCl);
            Method showWithAnim = null;
            for (Method m : cls.getDeclaredMethods()) {
                if ("showWithAnim".equals(m.getName()) && m.getParameterCount() == 0) {
                    showWithAnim = m;
                    break;
                }
            }
            if (showWithAnim == null) {
                markText("installfail", "showWithAnim not found");
                sink.log(Log.WARN, TAG, "showWithAnim not found");
                return;
            }
            showWithAnim.setAccessible(true);

            final Field fHost = findField(cls, "mHost");
            final Field fBar = findField(cls, "mBar");
            final Field fFrom = findFieldSuper(cls, "mFrom");
            final Field fTo = findFieldSuper(cls, "mTo");

            xposed.hook(showWithAnim).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object r = chain.proceed();
                    try {
                        Object self = chain.getThisObject();
                        if (!(self instanceof View)) {
                            markText("notview", String.valueOf(self == null ? "null"
                                    : self.getClass().getName()));
                            return r;
                        }
                        View v = (View) self;
                        int n = hitCount++;
                        if (n >= 6) return r;

                        StringBuilder sb = new StringBuilder();
                        sb.append("self=").append(v.getClass().getSimpleName());
                        sb.append(" selfSize=").append(v.getWidth())
                          .append("x").append(v.getHeight());
                        sb.append(" selfScale=").append(v.getScaleX())
                          .append(",").append(v.getScaleY());

                        sb.append(" host=").append(dump(getView(self, fHost)));
                        sb.append(" bar=").append(dump(getView(self, fBar)));
                        sb.append(" from=").append(dump(getView(self, fFrom)));
                        sb.append(" to=").append(dump(getView(self, fTo)));

                        // 遍历 self 的子树，找出所有 VivoEffect* / Transition* View，
                        // 记录它们的尺寸和自定义圆角字段值。
                        sb.append("\n--- subtree ---\n");
                        walk(v, sb, 0, 6);

                        markText("dump-" + (n + 1), sb.toString());
                        sink.log(Log.INFO, TAG, "dump " + (n + 1) + " written");
                    } catch (Throwable t) {
                        markText("fail", String.valueOf(t));
                        Safety.fail("anim-probe", t);
                    }
                    return r;
                }
            });
            markText("installed", "ok");
            sink.log(Log.INFO, TAG, "probe installed on VivoQsBarDetail.showWithAnim");
        } catch (Throwable t) {
            markText("installfail", String.valueOf(t));
            sink.log(Log.WARN, TAG, "install skip: " + t);
        }
    }

    private static void walk(View v, StringBuilder sb, int depth, int maxDepth) {
        if (v == null || depth > maxDepth) return;
        String cn = v.getClass().getName();
        boolean interesting = cn.contains("VivoEffect") || cn.contains("Transition")
                || cn.contains("Detail") || cn.contains("SeekBar")
                || cn.contains("Connect");
        if (interesting) {
            String pad = "  ".repeat(depth);
            sb.append(pad).append(v.getClass().getSimpleName())
              .append(" ").append(v.getWidth()).append("x").append(v.getHeight())
              .append(" scale=").append(v.getScaleX())
              .append(" vis=").append(v.getVisibility())
              .append(" clip=").append(v.getClipToOutline());
            // 尝试读 VivoEffectHelper 的自定义圆角字段
            sb.append(" ").append(radiusInfo(v));
            sb.append("\n");
        }
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                walk(g.getChildAt(i), sb, depth + 1, maxDepth);
            }
        }
    }

    /** 尝试从 View 里读出 effectHelper 的自定义圆角字段（只读，失败就返回 -）。 */
    private static String radiusInfo(View v) {
        try {
            Field fh = findFieldSuper(v.getClass(), "mEffectHelper");
            if (fh == null) return "helper=-";
            fh.setAccessible(true);
            Object h = fh.get(v);
            if (h == null) return "helper=null";
            StringBuilder sb = new StringBuilder("helper{");
            for (String name : new String[]{"customRadiusX", "customRadiusY",
                    "customRadius", "tileRadius", "useTileRadius",
                    "mCustomRadiusX", "mCustomRadiusY", "mTileRadius"}) {
                Field f = findFieldSuper(h.getClass(), name);
                if (f != null) {
                    f.setAccessible(true);
                    sb.append(name).append("=").append(f.get(h)).append(" ");
                }
            }
            sb.append("}");
            return sb.toString();
        } catch (Throwable t) {
            return "helper=err:" + t.getClass().getSimpleName();
        }
    }

    private static String dump(View v) {
        if (v == null) return "null";
        return v.getClass().getSimpleName() + "(" + v.getWidth() + "x" + v.getHeight()
                + ",s=" + v.getScaleX() + ")";
    }

    private static View getView(Object o, Field f) {
        if (o == null || f == null) return null;
        try {
            f.setAccessible(true);
            Object v = f.get(o);
            return v instanceof View ? (View) v : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static Field findField(Class<?> c, String name) {
        try {
            return c.getDeclaredField(name);
        } catch (Throwable t) {
            return findFieldSuper(c, name);
        }
    }

    private static Field findFieldSuper(Class<?> c, String name) {
        Class<?> k = c;
        int guard = 0;
        while (k != null && guard++ < 12) {
            try {
                return k.getDeclaredField(name);
            } catch (Throwable ignored) {
            }
            k = k.getSuperclass();
        }
        return null;
    }

    private static void markText(String name, String text) {
        try {
            java.io.File dir = new java.io.File(
                    "/data/user_de/0/com.android.systemui/batteryhollow/");
            if (!dir.exists()) dir.mkdirs();
            java.io.File f = new java.io.File(dir, "animprobe." + name + ".mark");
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

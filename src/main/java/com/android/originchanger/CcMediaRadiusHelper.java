package com.android.originchanger;

import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * 媒体卡（2×4 音乐卡）圆角 —— 走 VivoEffectHelper 这一个决策点。
 *
 * ══════════════════════════════════════════════════════════════
 * 为什么之前所有方案都不可能生效（smali 实证，2026-12-13）
 * ══════════════════════════════════════════════════════════════
 *
 * VivoQsMixMusicContainer 上那 4 个“圆角 API”**方法体全是空的**：
 *
 *   setCustomRadius(F,F)     →  return-void
 *   updateFilletClipPath()   →  return-void
 *   useTileRadius(Z)         →  return-void
 *   setUseG2Corner(Z)        →  return-void
 *   applyGlass() / init() / invalidatePath()  →  同样全空
 *
 * 该类只是把「自己」包成一个 VivoEffectView 适配壳（getView() 直接 return p0）。
 * 所以之前 mediaredia.mark 里记的
 *   「applied via inst-1f … size=553x562」
 * 是**真的调到了方法、但方法什么都不做** —— 日志说成功，像素上永远是原生值。
 *
 * ══════════════════════════════════════════════════════════════
 * 圆角真正的唯一决策点
 * ══════════════════════════════════════════════════════════════
 *
 * VivoEffectHelper.getRadius() → kotlin.Pair   （updateFilletClipPath 里调）
 *
 *     isCircle      ? 半宽
 *   : useTileRadius ? tileRadius        ← 只要它是 true，customRadius 就被无视
 *   :                 customRadiusX / customRadiusY
 *
 * 然后 resizePath(w, h, 0, 0, rx, ry) 里再钳一次 r = min(r, min(w,h)/2)，
 * 最后 invalidatePath() 真正重画。
 *
 * ⚠ 关键优先级：useTileRadius == true 时 customRadius 永远不生效。
 *   这就是「怎么改圆角都不动」的根本原因。
 *
 * ══════════════════════════════════════════════════════════════
 * 本类做法
 * ══════════════════════════════════════════════════════════════
 *
 * hook VivoEffectHelper.getRadius()：
 *   只对 **媒体卡的 helper** 返回目标半径，其余（连接卡/滑条/普通磁贴）原样放行。
 *
 * 如何认定「媒体卡的 helper」：
 *   helper.mView 沿父链向上能找到 VivoQsMixMusicContainer，
 *   或 helper.mHwlayerParentView 子树里有它。
 *   这样不去猜别的东西，任何指向媒体卡的 helper 都被覆盖。
 *
 * 首次命中时把真实开关值落盘，便于确认判断是否正确。
 *
 * 安全：全 chain.proceed() 兜底、任何异常回落到原值。
 */
final class CcMediaRadiusHelper {

    private static final String TAG = "CcMediaRadius";

    /** VivoEffectHelper（插件内圆角引擎） */
    private static final String CLS_HELPER =
            "com.vivo.systemuiplugin.systemui.qs.utils.VivoEffectHelper";

    /** 媒体卡容器类名特征（父链匹配用） */
    private static final String CLS_MEDIA_CONTAINER = "VivoQsMixMusicContainer";

    /** 目标圆角：与连接卡完全一致 28dp */
    private static final float TARGET_RADIUS_DP = 28f;

    /** 折叠态 2×2 也保持同样观感 */
    private static final boolean APPLY_ALL_SIZES = true;

    private static final int LOG_LIMIT = 8;
    private static int hitCount;

    /** 已经落盘过的 helper，避免重复写文件 */
    private static final java.util.Set<Object> DUMPED =
            java.util.Collections.newSetFromMap(
                    new java.util.WeakHashMap<Object, Boolean>());

    private CcMediaRadiusHelper() {}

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
                        if (!isMediaHelper(self)) return result;
                        float density = densityOf(self);
                        float r = TARGET_RADIUS_DP * density;
                        if (hitCount++ < LOG_LIMIT) {
                            dumpOnce(self, r, result, sink);
                        }
                        notifySizeChanged(self, r);
                        // 返回 Kotlin Pair<Float,Float>
                        return KtPair.of(getRadius.getReturnType(), result, r, r);
                    } catch (Throwable t) {
                        Safety.fail("media-radius-helper", t);
                        return result;
                    }
                }
            });
            sink.log(Log.INFO, TAG, "installed on VivoEffectHelper.getRadius, target="
                    + TARGET_RADIUS_DP + "dp");
            markText("mediahelper", "installed ok target=" + TARGET_RADIUS_DP + "dp");
        } catch (Throwable t) {
            markText("mediahelper", "install fail: " + t);
            sink.log(Log.WARN, TAG, "install skip: " + t);
        }
    }

    // ------------------------------------------------------------ 认定

    /**
     * 这个 VivoEffectHelper 是否在为媒体卡算圆角。
     *
     * 两条独立判据，任一成立即可：
     *   ① helper.mView 或其祖先链上有 VivoQsMixMusicContainer
     *   ② helper.mHwlayerParentView 的子树里有它
     */
    private static boolean isMediaHelper(Object helper) {
        if (helper == null) return false;
        View mView = readView(helper, "mView");
        if (mView != null) {
            if (chainContains(mView, CLS_MEDIA_CONTAINER)) return true;
            ViewParent p = mView.getParent();
            int guard = 0;
            while (p instanceof View && guard++ < 12) {
                if (name(p).contains(CLS_MEDIA_CONTAINER)) return true;
                p = ((View) p).getParent();
            }
        }
        View hw = readView(helper, "mHwlayerParentView");
        if (hw != null && containsDescendant(hw, CLS_MEDIA_CONTAINER, 4)) return true;
        return false;
    }

    private static View readView(Object helper, String field) {
        try {
            Field f = helper.getClass().getField(field);
            f.setAccessible(true);
            Object v = f.get(helper);
            return (v instanceof View) ? (View) v : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean chainContains(View v, String cls) {
        return v.getClass().getName().contains(cls);
    }

    private static boolean containsDescendant(View root, String cls, int depth) {
        if (depth < 0) return false;
        if (!(root instanceof ViewGroup)) return false;
        ViewGroup g = (ViewGroup) root;
        for (int i = 0; i < g.getChildCount(); i++) {
            View ch = g.getChildAt(i);
            if (ch == null) continue;
            if (ch.getClass().getName().contains(cls)) return true;
            if (containsDescendant(ch, cls, depth - 1)) return true;
        }
        return false;
    }

    private static String name(Object o) {
        return o == null ? "null" : o.getClass().getName();
    }

    // ------------------------------------------------------------ 写回

    /**
     * 构造与 vivo getRadius() 同类型的返回值。
     *
     * 原实现返回 kotlin.Pair<Float,Float>；这里直接 new 一个同类实例，
     * 避免依赖反射调用构造器出问题。
     */
    private static Object newPair(Object original, float rx, float ry) {
        try {
            Class<?> cls = (original != null)
                    ? original.getClass()
                    : Class.forName("kotlin.Pair");
            java.lang.reflect.Constructor<?> c =
                    cls.getDeclaredConstructor(Object.class, Object.class);
            c.setAccessible(true);
            return c.newInstance(Float.valueOf(rx), Float.valueOf(ry));
        } catch (Throwable t) {
            try {
                Class<?> cls = Class.forName("kotlin.Pair");
                java.lang.reflect.Constructor<?> c = cls.getConstructor(
                        Object.class, Object.class);
                c.setAccessible(true);
                return c.newInstance(Float.valueOf(rx), Float.valueOf(ry));
            } catch (Throwable t2) {
                Safety.fail("media-radius-pair", t2);
                return original;
            }
        }
    }

    /**
     * 直接改 helper 的自定义半径字段并触发重画。
     *
     * getRadius 已经给出了正确值，但 vivo 内部某些路径会把 customRadiusX/Y
     * 重新写成默认值；这里同步一下，保证下一次 updateFilletClipPath 一致。
     */
    private static void notifySizeChanged(Object helper, float r) {
        try {
            Field fx = helper.getClass().getField("customRadiusX");
            Field fy = helper.getClass().getField("customRadiusY");
            fx.setAccessible(true);
            fy.setAccessible(true);
            fx.setFloat(helper, r);
            fy.setFloat(helper, r);
            // 关掉「跟随磁贴圆角」，否则 getRadius 里会走上分支盖掉自定义值
            Field ut = helper.getClass().getField("useTileRadius");
            ut.setAccessible(true);
            if (ut.getBoolean(helper)) ut.setBoolean(helper, false);
        } catch (Throwable t) {
            Safety.fail("media-radius-field", t);
        }
    }

    private static float densityOf(Object helper) {
        try {
            View v = readView(helper, "mView");
            if (v != null) {
                return v.getResources().getDisplayMetrics().density;
            }
        } catch (Throwable ignored) {
        }
        return 3.0f;
    }

    // ------------------------------------------------------------ 诊断

    /** 第一次命中时把真实开关值落盘，用来确认判定和优先级。 */
    private static void dumpOnce(Object helper, float r, Object original,
                                 CcBigCardCorner.LogSink sink) {
        if (!DUMPED.add(helper)) return;
        StringBuilder sb = new StringBuilder();
        sb.append("helper=").append(name(helper));
        for (String f : new String[]{"isCircle", "useTileRadius", "tileRadius",
                "customRadiusX", "customRadiusY"}) {
            sb.append(' ').append(f).append('=').append(readField(helper, f));
        }
        View mv = readView(helper, "mView");
        sb.append("\nmView=").append(name(mv));
        if (mv != null) {
            sb.append(' ').append(mv.getWidth()).append('x').append(mv.getHeight());
            sb.append("\nchain=");
            ViewParent p = mv.getParent();
            int g = 0;
            while (p instanceof View && g++ < 8) {
                View pv = (View) p;
                sb.append(pv.getClass().getSimpleName()).append(" <- ");
                p = pv.getParent();
            }
        }
        sb.append("\noriginal=").append(original);
        sb.append("\ntarget_px=").append(r).append(" (").append(TARGET_RADIUS_DP).append("dp)");
        markText("mediahelper-hit", sb.toString());
        sink.log(Log.INFO, TAG, sb.toString().replace('\n', ' '));
    }

    private static String readField(Object o, String field) {
        try {
            Field f = o.getClass().getField(field);
            f.setAccessible(true);
            return String.valueOf(f.get(o));
        } catch (Throwable t) {
            return "?";
        }
    }

    private static void markText(String name, String text) {
        try {
            java.io.File dir = new java.io.File(
                    "/data/user_de/0/com.android.systemui/originchanger/");
            if (!dir.exists()) dir.mkdirs();
            java.io.File f = new java.io.File(dir, "bigcorner." + name + ".mark");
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

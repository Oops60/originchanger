package com.vivo.batteryhollow;

import android.graphics.Canvas;
import android.graphics.Matrix;
import android.util.Log;
import android.view.View;

import io.github.libxposed.api.XposedInterface;

/**
 * 探针：VivoDetailCoverView.draw() —— 二级面板过渡动画的覆盖层。
 *
 * ── 为什么查这里 ──────────────────────────────────────────
 *   前 6 个探针全部落空，最后用 onDraw 证明：
 *     一级滑条在动画全程 view=249x560 scale=1.0,1.0 canvasScale=1.000
 *     —— 尺寸、缩放、画布变换纹丝不动。
 *   说明动画期间画面上那个形变的矩形不是滑条本身，而是覆盖层。
 *
 * ── 已知结构 ──────────────────────────────────────────────
 *   VivoDetailCoverView.draw(Canvas)  smali L148-176:
 *       mEffectHelper.canvasClipPath(canvas);   // 先按 path 裁剪
 *       super.draw(canvas);
 *
 *   VivoEffectHelper.resizePath(l, t, r, b, radiusX, radiusY)
 *   用它构建 path，其中圆角被截断：
 *       minHalf = Math.min(w, h) / 2
 *       radiusX = Math.min(p5, minHalf)
 *       radiusY = Math.min(p6, minHalf)
 *
 * 本探针打印覆盖层每次绘制的尺寸、缩放、画布矩阵，
 * 以及内部 path 的包围盒。
 */
final class CcEditModeSize {

    private static final String TAG = "CcCoverDraw";

    private static final String CLS_COVER =
            "com.vivo.systemuiplugin.systemui.vivoqscenter.view.VivoDetailCoverView";

    private static final boolean ENABLED = true;

    private static final int LOG_LIMIT = 25;
    private static int logCount;

    private CcEditModeSize() {}

    static void install(final XposedInterface xposed, final ClassLoader pluginCl,
                        final CcBigCardCorner.LogSink sink) {
        if (!ENABLED || xposed == null || pluginCl == null) return;
        try {
            Class<?> cls = Class.forName(CLS_COVER, false, pluginCl);
            sink.log(Log.INFO, TAG, "step1 loaded " + cls.getSimpleName());

            java.lang.reflect.Method m = null;
            for (java.lang.reflect.Method cand : cls.getDeclaredMethods()) {
                if ("draw".equals(cand.getName()) && cand.getParameterCount() == 1) {
                    m = cand;
                    break;
                }
            }
            if (m == null) {
                sink.log(Log.WARN, TAG, "draw not found");
                return;
            }
            m.setAccessible(true);
            final java.lang.reflect.Field fe = field(cls, "mEffectHelper");

            xposed.hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    try {
                        Object self = chain.getThisObject();
                        if (self instanceof View && logCount++ < LOG_LIMIT) {
                            View v = (View) self;
                            String info = "cover " + v.getWidth() + "x" + v.getHeight()
                                    + " scale=" + v.getScaleX() + "," + v.getScaleY()
                                    + " trans=" + v.getTranslationX() + "," + v.getTranslationY()
                                    + " vis=" + v.getVisibility();
                            Object cvs = chain.getArg(0);
                            if (cvs instanceof Canvas) {
                                Matrix mat = new Matrix();
                                ((Canvas) cvs).getMatrix(mat);
                                float[] f = new float[9];
                                mat.getValues(f);
                                info += String.format(" canvas=%.3f,%.3f", f[0], f[4]);
                            }
                            if (fe != null) {
                                Object helper = fe.get(self);
                                if (helper != null) {
                                    java.lang.reflect.Field fp =
                                            field(helper.getClass(), "path");
                                    if (fp != null) {
                                        Object path = fp.get(helper);
                                        if (path instanceof android.graphics.Path) {
                                            android.graphics.RectF r = new android.graphics.RectF();
                                            ((android.graphics.Path) path)
                                                    .computeBounds(r, true);
                                            info += String.format(
                                                    " path=[%.0f,%.0f,%.0f,%.0f] %.0fx%.0f",
                                                    r.left, r.top, r.right, r.bottom,
                                                    r.width(), r.height());
                                        }
                                    }
                                }
                            }
                            sink.log(Log.INFO, TAG, info);
                        }
                    } catch (Throwable t) {
                        Safety.fail("cover-draw", t);
                    }
                    return chain.proceed();
                }
            });
            sink.log(Log.INFO, TAG, "probe installed on VivoDetailCoverView.draw");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "skip: " + t);
        }
    }

    private static java.lang.reflect.Field field(Class<?> cls, String name) {
        for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
            try {
                java.lang.reflect.Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (Throwable ignored) {
            }
        }
        return null;
    }
}

package com.android.originchanger;

import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.graphics.RectF;
import android.util.Log;

import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;

/**
 * 横屏隐私条（privacy_chip，“2 项服务正在运行”胶囊）在面板展开/收起动画瞬间上半被裁切的修复。
 *
 * 注意：Canvas.clipRect 的参数是「局部坐标」（绘制 child 时 canvas 已平移到 child 原点），
 * 必须先用 canvas.getMatrix() 映射成屏幕坐标再与 chip 的屏幕位置比较。
 * 仅拦截「切进 chip 上半且横向覆盖 chip」的 INTERSECT 裁剪：改成全屏矩形（intersect 下原 clip 不变）。
 * 同时把 chip 附近（x 重叠）的裁剪矩形记录到日志，便于若未生效时精确定位真实裁剪来源。
 */
public final class PrivacyClipFix {
    private static final String TAG = "OriginChanger";
    public static volatile int[] sChipScreen = null;
    public static volatile android.view.View sChipView = null;
    public static volatile String sAncInfo = "";
    private static volatile long sLastLogMs = 0L;
    private static final StringBuilder sBuf = new StringBuilder();

    private PrivacyClipFix() {}

    public static void install(final XposedModule module) {
        try {
            int n = 0;
            for (Method m : Canvas.class.getDeclaredMethods()) {
                if (!"clipRect".equals(m.getName()) && !"clipOutRect".equals(m.getName())) continue;
                Class<?>[] pt = m.getParameterTypes();
                final int kind; // 0: 4f, 1: 4i, 2: RectF, 3: Rect, 4: 4f+flags, 5: RectF+flags, -1 跳过
                if (pt.length == 4 && pt[0] == float.class) kind = 0;
                else if (pt.length == 4 && pt[0] == int.class) kind = 1;
                else if (pt.length == 1 && pt[0] == RectF.class) kind = 2;
                else if (pt.length == 1 && pt[0] == Rect.class) kind = 3;
                else if (pt.length == 5 && pt[0] == float.class && pt[4] == int.class) kind = 4;
                else if (pt.length == 2 && pt[0] == RectF.class && pt[1] == int.class) kind = 5;
                else continue;
                if (kind < 0) continue;
                final boolean isOut = "clipOutRect".equals(m.getName());
                final boolean is4 = (kind == 0 || kind == 1 || kind == 4);
                module.hook(m).intercept(new XposedInterface.Hooker() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        int[] s = sChipScreen;
                        if (s == null) return chain.proceed();
                        if (isOut) return chain.proceed(); // clipOut 语义不同，只记录不改
                        try {
                            float l, t, r, b;
                            if (is4) {
                                l = ((Number) chain.getArg(0)).floatValue();
                                t = ((Number) chain.getArg(1)).floatValue();
                                r = ((Number) chain.getArg(2)).floatValue();
                                b = ((Number) chain.getArg(3)).floatValue();
                            } else {
                                Object ro = chain.getArg(0);
                                if (ro instanceof RectF) {
                                    l = ((RectF) ro).left; t = ((RectF) ro).top; r = ((RectF) ro).right; b = ((RectF) ro).bottom;
                                } else if (ro instanceof Rect) {
                                    l = ((Rect) ro).left; t = ((Rect) ro).top; r = ((Rect) ro).right; b = ((Rect) ro).bottom;
                                } else return chain.proceed();
                            }
                            // 局部坐标 -> 屏幕坐标
                            Matrix mat = new Matrix();
                            try { ((Canvas) chain.getThisObject()).getMatrix(mat); } catch (Throwable ignored) {}
                            RectF sr = new RectF(l, t, r, b);
                            mat.mapRect(sr);
                            float chipTop = s[1], chipBot = s[3], chipLeft = s[0], chipRight = s[2];
                            float chipW = chipRight - chipLeft;
                            if (chipW < 100) return chain.proceed();

                            // 记录 chip 附近的裁剪（每 500ms 一批写一次）
                            long now = System.currentTimeMillis();
                            boolean near = sr.bottom > chipTop - 120 && sr.top < chipBot + 120
                                    && sr.right > chipLeft - 200 && sr.left < chipRight + 200 && (sr.width() > 50);
                            if (near) {
                                synchronized (sBuf) {
                                    if (sBuf.length() > 0) sBuf.append(" | ");
                                    sBuf.append("t=").append((int) sr.top).append("-").append((int) sr.bottom)
                                        .append(" x=").append((int) sr.left).append("-").append((int) sr.right);
                                    if (now - sLastLogMs > 500L) {
                                        sLastLogMs = now;
                                        String out = "chip=" + (int) chipLeft + "," + (int) chipTop + "," + (int) chipRight + "," + (int) chipBot
                                            + " clips: " + sBuf + (isOut ? " [OUT]" : "");
                                        sBuf.setLength(0);
                                        try {
                                            java.io.FileWriter fw = new java.io.FileWriter(
                                                "/data/user_de/0/com.android.systemui/originchanger/privacy_clip_log.txt", false);
                                            fw.write(out);
                                            fw.close();
                                        } catch (Throwable ignored) {}
                                    }
                                }
                            }

                            boolean cutsTop = sr.top > chipTop + 2 && sr.top < chipBot - 2 && sr.bottom > chipBot - 2;
                            boolean coversX = sr.left <= chipLeft + chipW * 0.3f && sr.right >= chipRight - chipW * 0.3f;
                            if (cutsTop && coversX) {
                                if (kind == 4 || kind == 5) {
                                    Object fl = chain.getArg(kind == 4 ? 4 : 1);
                                    int flags = fl instanceof Number ? ((Number) fl).intValue() : -1;
                                    if (flags != 1 && flags != 0) return chain.proceed(); // 非 INTERSECT 不动
                                }
                                if (kind == 0 || kind == 4) {
                                    Object[] na = kind == 4 ? new Object[]{-10000f, -10000f, 10000f, 10000f, chain.getArg(4)}
                                                            : new Object[]{-10000f, -10000f, 10000f, 10000f};
                                    return chain.proceed(na);
                                } else if (kind == 1) {
                                    return chain.proceed(new Object[]{-10000, -10000, 10000, 10000});
                                } else if (kind == 2) {
                                    return chain.proceed(new Object[]{new RectF(-10000f, -10000f, 10000f, 10000f)});
                                } else if (kind == 3) {
                                    return chain.proceed(new Object[]{new Rect(-10000, -10000, 10000, 10000)});
                                } else {
                                    return chain.proceed(new Object[]{new RectF(-10000f, -10000f, 10000f, 10000f), chain.getArg(1)});
                                }
                            }
                        } catch (Throwable ignored) {}
                        return chain.proceed();
                    }
                });
                n++;
            }
            try {
                Method dm = android.view.View.class.getDeclaredMethod("draw", Canvas.class);
                module.hook(dm).intercept(new XposedInterface.Hooker() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        android.view.View v = PrivacyClipFix.sChipView;
                        if (v != null && chain.getThisObject() == v) {
                            try {
                                Canvas cv = (Canvas) chain.getArg(0);
                                Rect cr = new Rect();
                                cv.getClipBounds(cr);
                                int[] loc = new int[2];
                                v.getLocationOnScreen(loc);
                                String msg = System.currentTimeMillis() % 100000 + " draw chip loc=" + loc[0] + "," + loc[1]
                                    + " wh=" + v.getWidth() + "x" + v.getHeight()
                                    + " canvasClip=" + cr.left + "," + cr.top + "," + cr.right + "," + cr.bottom
                                    + " anc=[" + PrivacyClipFix.sAncInfo + "]";
                                java.io.FileWriter fw = new java.io.FileWriter(
                                    "/data/user_de/0/com.android.systemui/originchanger/chip_draw_log.txt", false);
                                fw.write(msg);
                                fw.close();
                            } catch (Throwable ignored) {}
                        }
                        return chain.proceed();
                    }
                });
                n++;
            } catch (Throwable t) {
                CcGroupExpand.debugMarkStatic("view-draw-hook-fail");
            }
            CcGroupExpand.debugMarkStatic("privacy-clipfix-v2-" + n);
        } catch (Throwable t) {
            Log.w(TAG, "PrivacyClipFix install failed", t);
            CcGroupExpand.debugMarkStatic("privacy-clipfix-v2-fail");
        }
    }
}

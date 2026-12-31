package com.android.originchanger;

import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * 二级滑条对齐 iOS 胶囊参考：细长比例 + 完整半圆端头，呼出转场平滑无跳变。
 *
 * ── 目标形态（用户提供的 iOS 亮度详情参考图实测）────────────────────
 * 参考图（1440 尺度）实测：宽 516px，高约 1367px → 高宽比 ≈ 2.65；
 * 上下端头为完整半圆，半径 ≈ 258px = 宽/2。
 *
 * ── 与一级 / 原生二级对照 ──────────────────────────────────────────
 * · 一级滑条：246 x 553 px（比例 2.248），半圆胶囊 r = 123px。
 * · 原生二级：440 x 1200 px（比例 2.73），loadRealRadius = 47dp = 188px（非胶囊）。
 * · 本类目标二级：高保持 300dp（1200px），宽 = 1200 / 2.65 ≈ 453px（比例 2.65），
 *   圆角 loadRealRadius = 宽度/2（226.5px 半圆胶囊）。
 *
 * ── 动画平滑（一级比例 2.25 → 二级比例 2.65 非等比缩放）────────────────
 * 滑条二级页是 VivoQsBarDetail（mTo = plain FrameLayout），每帧调用
 * mBar.updateRadius(rxLocal, ryLocal, true)。若直接线性插值 local 半径，
 * 非等比 scaleX ≠ scaleY 会把圆角拉成椭圆，交接处跳变。
 * 这里拦截二级滑条的 updateRadius（仅 z=true 的动画帧），按当前总屏幕缩放
 * (sx, sy) 反算 local 半径，使绘制后的屏幕半径 rx = ry = 当前视觉宽度的一半：
 *   rxLocal = W/2
 *   ryLocal = (W/2) * (sx / sy)
 * 从而每一帧都是标准圆端胶囊，从一级半圆滑顺过渡到二级半圆，无跳变。
 */
final class CcDetailBarMatch {

    private static final String TAG = "CcDetailBarMatch";
    static final boolean ENABLED = true;

    private static final String CLS_BAR_DETAIL =
            "com.vivo.systemuiplugin.systemui.qs.ui.VivoQsBarDetail";
    private static final String CLS_BASE_SEEKBAR =
            "com.vivo.systemuiplugin.systemui.qs.ui.VivoQsSeekBar";
    private static final String[] DETAIL_BAR_CLASSES = {
            "com.vivo.systemuiplugin.systemui.qs.ui.VivoQsBrightnessDetailSeekBar",
            "com.vivo.systemuiplugin.systemui.qs.volume.seekbar.VivoQsVolumeDetailSeekBar",
    };

    /** iOS 参考图实测高宽比 ≈ 2.65（用户明确要求保持 iOS 比例，不改回 553/246）。 */
    private static final float IOS_RATIO_HW = 2.65f;
    private static final String MARK = "detailbarmatch.mark";
    private static int mcrLogCount;

    private CcDetailBarMatch() {}

    static void install(XposedInterface xposed, ClassLoader pluginCl,
                        CcBigCardCorner.LogSink sink) {
        if (!ENABLED || xposed == null || pluginCl == null) return;
        try {
            Class<?> bd = Class.forName(CLS_BAR_DETAIL, false, pluginCl);

            // ① onFinishInflate 后统一 mBar / mFakeBar 宽度为 1200 / 2.65 ≈ 453px
            Method ofi = bd.getDeclaredMethod("onFinishInflate");
            ofi.setAccessible(true);
            xposed.hook(ofi).intercept(chain -> {
                Object r = chain.proceed();
                try {
                    applyWidths(chain.getThisObject());
                } catch (Throwable t) {
                    CcFlowProbe.append(MARK, "onFinishInflate err " + t + "\n");
                }
                return r;
            });

            // ③ setFrom 后把 mOutViewRadius 对齐一级滑条胶囊半宽
            Method setFrom = bd.getDeclaredMethod("setFrom", View.class);
            setFrom.setAccessible(true);
            xposed.hook(setFrom).intercept(chain -> {
                Object r = chain.proceed();
                try {
                    Object self = chain.getThisObject();
                    Object host = getField(self, "mHost");
                    if (host instanceof View && ((View) host).getWidth() > 0) {
                        int hr = Math.round(((View) host).getWidth() / 2f);
                        setIntField(self, "mOutViewRadius", hr);
                    }
                } catch (Throwable ignored) {
                }
                return r;
            });

            // ④ 动画帧圆角按屏幕实时缩放反算，使每帧屏幕 rx == ry（标准半圆胶囊）
            // ★ 先强制 seekbar_container（mTo）的 scaleY == scaleX（等比缩放）：
            //   vivo 每帧先调 setScaleX(byLine) 再调 setScaleY(byLine2)，把 scaleY 换成
            //   刚设置的 scaleX 即可让容器全程等比缩放（不碰 getByLine / CcAnimScaleFlat）。
            //   比例与一级一致 + 等比缩放 → 一级胶囊与二级胶囊形状相似，无半径截断。
            try {
                final java.lang.reflect.Method setScaleY = Class.forName("android.view.View")
                        .getDeclaredMethod("setScaleY", float.class);
                setScaleY.setAccessible(true);
                xposed.hook(setScaleY).intercept(chain -> {
                    Object vo = chain.getThisObject();
                    if (vo instanceof View && isBarDetailContainer((View) vo)) {
                        View v = (View) vo;
                        return chain.proceed(new Object[]{v.getScaleX()});
                    }
                    return chain.proceed();
                });
            } catch (Throwable t) {
                CcFlowProbe.append(MARK, "hook setScaleY fail " + t + "\n");
            }

            Class<?> sbBase = Class.forName(CLS_BASE_SEEKBAR, false, pluginCl);
            final java.util.Set<String> detailNames = new java.util.HashSet<>();
            for (String n : DETAIL_BAR_CLASSES) detailNames.add(n);
            Method updR = sbBase.getDeclaredMethod(
                    "updateRadius", float.class, float.class, boolean.class);
            updR.setAccessible(true);
            xposed.hook(updR).intercept(chain -> {
                Object self = chain.getThisObject();
                if (self instanceof View && detailNames.contains(self.getClass().getName())) {
                    Object zObj = chain.getArg(2);
                    boolean animating = zObj instanceof Boolean && (Boolean) zObj;
                    View v = (View) self;
                    int w = v.getWidth() > 0 ? v.getWidth() : targetWidthPx(v);
                    if (animating && v.getWidth() > 0) {
                        float[] sc = scaleFactors(v);
                        float sx = sc[0], sy = sc[1];
                        if (sy > 0.001f && sx > 0.001f) {
                            float rxLocal = w / 2f;
                            float ryLocal = (w / 2f) * (sx / sy);
                            Object[] a = {rxLocal, ryLocal, Boolean.TRUE};
                            return chain.proceed(a);
                        }
                    }
                    if (!animating) {
                        // 静态非动画写入也统一为半圆胶囊半径
                        Object[] a = {w / 2f, w / 2f, zObj != null ? zObj : Boolean.FALSE};
                        return chain.proceed(a);
                    }
                }
                return chain.proceed();
            });

            // ⑤ 未填充毛玻璃轨道圆角：绕过 resizePath 对 ry 的 min(w,h)/2 截断。
            //    白色 ProgressView 由外层 canvas clip 裁；灰轨道毛玻璃由材质层
            //    setMaterialCornerRadius(View, float×8) 直接画，必须给它相同的未截断补偿半径。
            Class<?> blurCls = Class.forName("com.vivo.blur.VivoMaterialBlurDelegator", false, pluginCl);
            Method mcr8 = blurCls.getDeclaredMethod("setMaterialCornerRadius", View.class,
                    float.class, float.class, float.class, float.class,
                    float.class, float.class, float.class, float.class);
            mcr8.setAccessible(true);
            xposed.hook(mcr8).intercept(chain -> {
                Object vo = chain.getArg(0);
                if (vo instanceof View && detailNames.contains(vo.getClass().getName())) {
                    View v = (View) vo;
                    int w = v.getWidth();
                    if (w > 0) {
                        float[] sc = scaleFactors(v);
                        float sx = sc[0], sy = sc[1];
                        float rxLocal = w / 2f;
                        float ryLocal = (sy > 0.001f) ? (w / 2f) * (sx / sy) : rxLocal;
                        Object[] a = {v, rxLocal, ryLocal, rxLocal, ryLocal,
                                rxLocal, ryLocal, rxLocal, ryLocal};
                        return chain.proceed(a);
                    }
                }
                return chain.proceed();
            });

            // ⑥ 直接 hook 真机 android.view.View 上的 setMaterialCornerRadius（OEM 注入隐藏方法，
            //    运行时按名枚举所有重载），确保未填充毛玻璃层拿到未截断补偿半径。
            try {
                Class<?> viewCls = Class.forName("android.view.View");
                for (final java.lang.reflect.Method vm : viewCls.getDeclaredMethods()) {
                    if (!"setMaterialCornerRadius".equals(vm.getName())) continue;
                    final int n = vm.getParameterTypes().length;
                    boolean allFloat = true;
                    for (Class<?> pt : vm.getParameterTypes()) {
                        if (pt != float.class) { allFloat = false; break; }
                    }
                    if (!allFloat) continue;
                    vm.setAccessible(true);
                    xposed.hook(vm).intercept(chain -> {
                        Object self = chain.getThisObject();
                        if (self instanceof View && detailNames.contains(self.getClass().getName())) {
                            View v = (View) self;
                            int w = v.getWidth();
                            if (w > 0) {
                                float[] sc = scaleFactors(v);
                                float rx = w / 2f;
                                float ry = (sc[1] > 0.001f) ? (w / 2f) * (sc[0] / sc[1]) : rx;
                                Object[] a = new Object[n];
                                if (n == 8) {
                                    for (int i = 0; i < 8; i++) {
                                        a[i] = (i % 2 == 0) ? rx : ry;
                                    }
                                } else if (n == 4) {
                                    for (int i = 0; i < 4; i++) a[i] = rx;
                                } else if (n == 1) {
                                    a[0] = rx;
                                } else {
                                    return chain.proceed();
                                }
                                return chain.proceed(a);
                            }
                        }
                        return chain.proceed();
                    });
                }
            } catch (Throwable t) {
                CcFlowProbe.append(MARK, "hook View.setMaterialCornerRadius fail " + t + "\n");
            }

            // ② 二级 SeekBar loadRealRadius = 宽/2 + 静态 mRealRadius 校对
            for (String name : DETAIL_BAR_CLASSES) {
                try {
                    final Class<?> sbCls = Class.forName(name, false, pluginCl);
                    Method lrr = findMethod(sbCls, "loadRealRadius");
                    lrr.setAccessible(true);
                    xposed.hook(lrr).intercept(chain -> {
                        chain.proceed();
                        Object self = chain.getThisObject();
                        if (self instanceof View) {
                            View v = (View) self;
                            int w = v.getWidth() > 0 ? v.getWidth() : targetWidthPx(v);
                            return (Object) Math.max(1, Math.round(w / 2f));
                        }
                        return (Object) 226;
                    });

                    Method onAttach = findMethod(sbCls, "onAttachedToWindow");
                    onAttach.setAccessible(true);
                    xposed.hook(onAttach).intercept(chain -> {
                        Object r = chain.proceed();
                        Object self = chain.getThisObject();
                        if (self instanceof View) {
                            ((View) self).addOnLayoutChangeListener((view, l, t, rr, b,
                                                                    ol, ot, or, ob) -> {
                                if (view.getWidth() <= 0 || view.getHeight() <= 0) return;
                                try {
                                    if (Math.abs(view.getScaleX() - 1f) > 0.001f) return;
                                    int want = Math.round(view.getWidth() / 2f);
                                    Field rf = findField(view.getClass(), "mRealRadius");
                                    if (rf != null && rf.getInt(view) != want) {
                                        rf.setInt(view, want);
                                        invokeUpdateRadius(view, want);
                                    }
                                } catch (Throwable ignored) {
                                }
                            });
                        }
                        return r;
                    });
                } catch (Throwable t) {
                    CcFlowProbe.append(MARK, "hook sb fail " + name + " " + t + "\n");
                }
            }

            CcFlowProbe.append(MARK, "install ok, iOS ratio=" + IOS_RATIO_HW + "\n");
            sink.log(android.util.Log.INFO, TAG, "iOS detail capsule installed");
        } catch (Throwable t) {
            CcFlowProbe.append(MARK, "install FAIL " + t + "\n");
            sink.log(android.util.Log.WARN, TAG, "install fail: " + t);
        }
    }

    private static void applyWidths(Object barDetail) throws Throwable {
        int targetW = targetWidthPx(null);
        StringBuilder sb = new StringBuilder();
        for (String fn : new String[]{"mBar", "mFakeBar"}) {
            Object bo = getField(barDetail, fn);
            if (bo instanceof View) {
                View v = (View) bo;
                ViewGroup.LayoutParams lp = v.getLayoutParams();
                if (lp != null && lp.width != targetW) {
                    lp.width = targetW;
                    v.setLayoutParams(lp);
                }
                sb.append(fn).append(" lpW=").append(lp == null ? -1 : lp.width).append(' ');
            }
        }
        CcFlowProbe.append(MARK, "widths set targetW=" + targetW + " " + sb + "\n");
    }

    private static int targetWidthPx(View v) {
        float density = v != null
                ? v.getResources().getDisplayMetrics().density
                : android.content.res.Resources.getSystem().getDisplayMetrics().density;
        return Math.round((300f * density) / IOS_RATIO_HW);
    }

    /** 精确匹配属于 VivoQsBarDetail 的 seekbar_container（id 名匹配 + 祖先类名双重校验）。 */
    private static boolean isBarDetailContainer(View v) {
        try {
            int id = v.getId();
            if (id == View.NO_ID || !"seekbar_container".equals(v.getResources().getResourceEntryName(id))) {
                return false;
            }
            android.view.ViewParent p = v.getParent();
            for (int i = 0; i < 4 && p instanceof View; i++) {
                if (p.getClass().getName().equals(CLS_BAR_DETAIL)) return true;
                p = p.getParent();
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static void invokeUpdateRadius(View v, int r) {
        try {
            Method m = findMethod(v.getClass(), "updateRadius");
            m.invoke(v, (float) r, (float) r, false);
        } catch (Throwable ignored) {
        }
    }

    private static Method findMethod(Class<?> cls, String name) throws Throwable {
        for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
            try {
                return c.getDeclaredMethod(name);
            } catch (NoSuchMethodException ignored) {
            }
        }
        throw new NoSuchMethodException(name + " on " + cls.getName());
    }

    private static Object getField(Object o, String name) throws Throwable {
        Field f = findField(o.getClass(), name);
        return f == null ? null : f.get(o);
    }

    private static void setIntField(Object o, String name, int val) throws Throwable {
        Field f = findField(o.getClass(), name);
        if (f != null) f.setInt(o, val);
    }

    private static Field findField(Class<?> cls, String name) {
        for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    /** 精确总屏幕缩放：级联 View.getMatrix()（与 HWUI canvas.getMatrix 一致），返回 {sx, sy}。 */
    static float[] scaleFactors(View v) {
        android.graphics.Matrix m = new android.graphics.Matrix();
        for (View cur = v; cur != null; ) {
            m.preConcat(cur.getMatrix());
            android.view.ViewParent p = cur.getParent();
            cur = (p instanceof View) ? (View) p : null;
        }
        float[] vals = new float[9];
        m.getValues(vals);
        float sx = Math.abs(vals[android.graphics.Matrix.MSCALE_X]);
        float sy = Math.abs(vals[android.graphics.Matrix.MSCALE_Y]);
        if (sx < 0.0005f) sx = 1f;
        if (sy < 0.0005f) sy = 1f;
        return new float[]{sx, sy};
    }
}

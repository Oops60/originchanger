package com.android.originchanger;

import android.content.Context;
import android.database.Cursor;
import android.graphics.Canvas;
import android.graphics.Path;
import android.net.Uri;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * iOS 风格连续曲率圆角 + 二级滑条动画交接圆角对齐。
 *
 * ── 为什么之前改 helper.path 屏幕不变 ─────────────────────────────────
 * VivoEffectHelper.canvasClipPath(Canvas) 内部调用 G2CornerUtil.canvasClipG2Path
 * → 反射隐藏方法 Canvas.clipG2Path(Path)。clipG2Path 按 vivo G2 规则重算裁剪，
 * 不直接采用普通 Path 折线几何 → 之前重建 helper.path 完全不改屏幕圆角。
 *
 * ── 本方案：直接拦截 canvasClipPath(Canvas) 并改用原生 canvas.clipPath(p) ──
 * 每个 View.draw() 都由 ViewGroup.drawChild 包在 save()/restore() 里，因此在
 * canvasClipPath 入口直接对 canvas.clipPath(ourPath) 即可替换整个 View 及其
 * 子 View 的裁剪区域，随后正常执行 super.draw()（不调用 chain.proceed()，
 * 避免 vivo 再执行一次 clipG2Path）。
 *
 * 1) 一级卡片（rv_first 内的非圆非胶囊圆角矩形卡片）：
 *    半径沿用系统 rx/ry，曲线用 iOS 实测拟合的超椭圆指数 N（默认 2.3，接近正圆
 *    但转角平滑连续，不偏方）。圆格与滑条胶囊由半径保护规则跳过，保持原生。
 *
 * 2) 二级详情滑条（VivoQsBrightnessDetailSeekBar / VivoQsVolumeDetailSeekBar，
 *    同时覆盖 mBar 与 mFakeBar）：
 *    按当前总屏幕缩放 (sx, sy) 计算 local 半径 rxLocal = W/2、
 *    ryLocal = (W/2) * (sx / sy)，不经过 resizePath 的 min(w,h)/2 截断。
 *    因为屏幕半径 = local半径 × 缩放，所以画出来永远 rx_screen == ry_screen
 *    == 当前视觉宽度的一半（标准半圆胶囊），且外层 clip 同时裁掉直角 ProgressView
 *    白底 → 从一级胶囊到二级胶囊的每一帧都是标准胶囊，交接零跳变。
 */
final class CcG3Corner {

    private static final String TAG = "CcG3Corner";
    static final boolean ENABLED = true;

    private static final String CLS_HELPER =
            "com.vivo.systemuiplugin.systemui.qs.utils.VivoEffectHelper";
    private static final String PROVIDER_URI =
            "content://com.android.originchanger.corner/config";

    private static final int SEGMENTS = 40;
    private static final String MARK = "g3corner.mark";

    /** 滑条 / 2×1 / 磁贴区的固定圆角（dp）——模块写死，不读系统 fillet 档位。 */
    private static final float TILE_DP = 31f;

    private static long sLastQuery = -1L;
    private static CcCornerConfig.Config sLiveCfg;
    private static final android.view.ViewOutlineProvider ROUND_OUTLINE =
            new android.view.ViewOutlineProvider() {
                @Override
                public void getOutline(View view, android.graphics.Outline outline) {
                    int ow = view.getWidth(), oh = view.getHeight();
                    outline.setRoundRect(0, 0, ow, oh, Math.min(ow, oh) / 2f);
                }
            };

    private static int logCount;
    private static int tileLogCount;

    private CcG3Corner() {}

    static void install(XposedInterface xposed, ClassLoader pluginCl,
                        CcBigCardCorner.LogSink sink) {
        if (!ENABLED || xposed == null || pluginCl == null) return;
        try {
            final Class<?> helper = Class.forName(CLS_HELPER, false, pluginCl);
            final Method clip = helper.getDeclaredMethod("canvasClipPath", Canvas.class);
            clip.setAccessible(true);
            final Field mViewField = helper.getDeclaredField("mView");
            mViewField.setAccessible(true);
            final Field pathField = helper.getDeclaredField("path");
            pathField.setAccessible(true);
            final Method getRadius = helper.getDeclaredMethod("getRadius");
            getRadius.setAccessible(true);

            xposed.hook(clip).intercept(chain -> {
                Object self = chain.getThisObject();
                Canvas canvas = (Canvas) chain.getArg(0);
                Object vo = null;
                try {
                    vo = mViewField.get(self);
                } catch (Throwable ignored) {
                }
                if (!(vo instanceof View)) return chain.proceed();
                View v = (View) vo;
                String clsName = v.getClass().getName();

                // ── 0. 二级滑条内部的 ProgressView（白色进度填充）──
                // 它自身 canvasClipPath → clipG2Path 会覆盖外层胶囊裁剪，
                // 露出其直角矩形底边，造成「某几帧圆角突然变小再变大」。
                // 让它自身不裁剪，统一由外层 mBar 的精确胶囊 Path 裁切。
                if (v.getTag() != null && "ProgressView".equals(v.getTag().toString())
                        && isInsideDetailSeekBar(v)) {
                    // 2026-12-30：之前直接 return null（不裁），结果填充层按原生超椭圆画出来还是"鹅卵石"。
                    // 现在用父滑条（mBar）的胶囊形状来裁填充层。
                    try {
                        ViewParent vp = v.getParent();
                        if (vp instanceof View) {
                            View pv = (View) vp;
                            int pw = pv.getWidth(), ph = pv.getHeight();
                            if (pw > 0 && ph > 0) {
                                float r = Math.min(pw, ph) / 2f;
                                Path cp = new Path();
                                cp.addRoundRect(-v.getLeft(), -v.getTop(),
                                        pw - v.getLeft(), ph - v.getTop(), r, r, Path.Direction.CW);
                                canvas.clipPath(cp);
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                    return null;
                }

                // ── A. 二级详情滑条：每帧精确胶囊裁剪 ──
                boolean isDetailSb = clsName.equals(DETAIL_BRIGHT) || clsName.equals(DETAIL_VOLUME);
                if (isDetailSb) {
                    try {
                        int w = v.getWidth(), h = v.getHeight();
                        if (w <= 0 || h <= 0) return chain.proceed();
                        float[] sc = CcDetailBarMatch.scaleFactors(v);
                        float sx = sc[0], sy = sc[1];
                        float rxLocal = w / 2f;
                        float ryLocal = (sy > 0.0005f) ? (w / 2f) * (sx / sy) : rxLocal;
                        // 保护：极端缩放比下别让 ryLocal 过大导致圆角超半高变成平头
                        float maxRy = h / 2f;
                        if (ryLocal > maxRy) ryLocal = maxRy;
                        // 2026-12-30：二级滑条的 HW 毛玻璃层同样要用真圆弧 outline 裁（否则拖动/展开时还是原生 47dp 方角）
                        try {
                            if (!v.getClipToOutline()) {
                                v.setOutlineProvider(ROUND_OUTLINE);
                                v.setClipToOutline(true);
                            }
                        } catch (Throwable ignored) {
                        }
                        Path p = new Path();
                        p.addRoundRect(0f, 0f, w, h, rxLocal, ryLocal, Path.Direction.CW);
                        canvas.clipPath(p);
                        return null;
                    } catch (Throwable ignored) {
                        return chain.proceed();
                    }
                }

                // ── C. 滑条 / 2×1 / 磁贴区：模块写死 31dp（不读系统数值）──
                try {
                    if (v.getTag() != null && v.getTag().toString().equals("ProgressView")) {
                        return chain.proceed();
                    }
                    int tw = v.getWidth(), th = v.getHeight();
                    if (isTileLikeView(v, clsName, tw, th)) {
                        CcCornerConfig.Config tcfg = liveConfig(v);
                        float tdensity = v.getResources().getDisplayMetrics().density;
                        float tr = Math.min(TILE_DP * tdensity, Math.min(tw, th) / 2f);
                        // 毛玻璃 HW 层自带的超椭圆(N=2.3)才是"鹅卵石"来源：用真圆弧 outline 盖掉它
                        try {
                            if (!v.getClipToOutline()) {
                                v.setOutlineProvider(ROUND_OUTLINE);
                                v.setClipToOutline(true);
                            }
                        } catch (Throwable ignored) {
                        }
                        Path tp = new Path();
                        buildSuperellipse(tp, 0f, 0f, tw, th, tr, 1f);
                        canvas.clipPath(tp);
                        if (tileLogCount++ < 12) {
                            CcFlowProbe.append(MARK, "canvas.clipPath G3 tile " + tw + "x" + th
                                    + " r=" + Math.round(tr) + " N=" + tcfg.g3N + " host="
                                    + clsName.substring(clsName.lastIndexOf('.') + 1) + "\n");
                        }
                        return null;
                    }
                } catch (Throwable ignored) {
                    return chain.proceed();
                }

                // ── B. 一级非圆非胶囊圆角卡片：iOS 圆润超椭圆 N（默认 2.3）──
                try {
                    if (v.getTag() != null && v.getTag().toString().equals("ProgressView")) {
                        return chain.proceed();
                    }
                    int w = v.getWidth(), h = v.getHeight();
                    if (!isFirstLevelCardView(v, w, h)) return chain.proceed();
                    Object pair = getRadius.invoke(self);
                    float rx = pairFloat(pair, "first");
                    float ry = pairFloat(pair, "second");
                    float halfMin = Math.min(w, h) / 2f;
                    if (rx <= 1f || ry <= 1f) return chain.proceed();

                    CcCornerConfig.Config cfg = liveConfig(v);
                    if (!cfg.enabled) return chain.proceed();
                    // 固定配置半径（不随动画中 customRadius 波动），避免圆角呼吸/跳变
                    float density = v.getResources().getDisplayMetrics().density;
                    float fixedR = (w <= 700f ? cfg.bigCardDp : cfg.rowCardDp) * density;
                    // 2026-12-30 用户要求：2×1 / 4×1 横条（h<=300）做成正胶囊 = 半高（真圆弧，不要超椭圆）
                    if (h <= 300) {
                        try {
                            if (!v.getClipToOutline()) {
                                v.setOutlineProvider(ROUND_OUTLINE);
                                v.setClipToOutline(true);
                            }
                        } catch (Throwable ignored) {
                        }
                        return chain.proceed();
                    }
                    float r = Math.min(fixedR, halfMin);
                    // 系统本来就是全胶囊（如 4×1 横条 r≈h/2）则保留原生胶囊
                    if (rx >= halfMin - 1f || ry >= halfMin - 1f || r >= halfMin - 1f) return chain.proceed();
                    Path p = new Path();
                    buildSuperellipse(p, 0f, 0f, w, h, r, 2f / cfg.g3N);
                    canvas.clipPath(p);
                    if (logCount++ < 12) {
                        CcFlowProbe.append(MARK, "canvas.clipPath G3 card " + w + "x" + h
                                + " r=" + Math.round(r) + " N=" + cfg.g3N
                                + " host=" + clsName.substring(clsName.lastIndexOf('.') + 1) + "\n");
                    }
                    return null;
                } catch (Throwable ignored) {
                    return chain.proceed();
                }
            });

            // 让一级 2×2 卡片的 HW 毛玻璃层也用同一个固定半径，和 canvas clip 保持一致
            try {
                Class<?> blurCls = Class.forName("com.vivo.blur.VivoMaterialBlurDelegator", false, pluginCl);
                Method mcr8 = blurCls.getDeclaredMethod("setMaterialCornerRadius", View.class,
                        float.class, float.class, float.class, float.class,
                        float.class, float.class, float.class, float.class);
                mcr8.setAccessible(true);
                xposed.hook(mcr8).intercept(chain -> {
                    Object vo = chain.getArg(0);
                    if (vo instanceof View) {
                        View v = (View) vo;
                        int w = v.getWidth(), h = v.getHeight();
                        if (w >= 450 && w <= 700 && h >= 450 && h <= 700
                                && !v.getClass().getName().contains("SeekBar")
                                && isUnderRvFirst(v)) {
                            CcCornerConfig.Config cfg = liveConfig(v);
                            float density = v.getResources().getDisplayMetrics().density;
                            float r = Math.min(cfg.bigCardDp * density, Math.min(w, h) / 2f);
                            Object[] a = {v, r, r, r, r, r, r, r, r};
                            return chain.proceed(a);
                        }
                    }
                    return chain.proceed();
                });
            } catch (Throwable t) {
                CcFlowProbe.append(MARK, "card blur radius hook fail " + t + "\n");
            }

            // 保持 pathField 引用可访问（兼容个别反射）
            pathField.getClass();
            CcFlowProbe.append(MARK, "install ok (canvasClipPath direct clip)\n");
            sink.log(android.util.Log.INFO, TAG, "canvasClipPath direct clip installed");
        } catch (Throwable t) {
            CcFlowProbe.append(MARK, "install FAIL " + t + "\n");
            sink.log(android.util.Log.WARN, TAG, "install fail: " + t);
        }
    }

    private static final String DETAIL_BRIGHT =
            "com.vivo.systemuiplugin.systemui.qs.ui.VivoQsBrightnessDetailSeekBar";
    private static final String DETAIL_VOLUME =
            "com.vivo.systemuiplugin.systemui.qs.volume.seekbar.VivoQsVolumeDetailSeekBar";

    private static float pairFloat(Object pair, String field) {
        try {
            Field f = pair.getClass().getField(field);
            return ((Number) f.get(pair)).floatValue();
        } catch (Throwable t) {
            return 0f;
        }
    }

    /**
     * 一级卡片筛选：在 rv_first 网格内，尺寸为卡片量级（240~700px）且非滑条/非圆格的 View。
     * 避免误伤 1×1 圆格（由 r≥halfMin 二次保护）和底部嵌套圆格网格（w≈246 且 r=W/2 已跳过）。
     */
    private static boolean isFirstLevelCardView(View v, int w, int h) {
        if (w < 240 || w > 1300 || h < 240 || h > 700) return false;
        // 亮度/音量 SeekBar 本体（虽然 246x553 是胶囊已被跳过，显式排除更稳）
        String cn = v.getClass().getName();
        if (cn.contains("SeekBar")) return false;
        View cur = v;
        for (int i = 0; i < 6 && cur != null; i++) {
            int id = cur.getId();
            if (id != View.NO_ID) {
                try {
                    String nm = cur.getResources().getResourceEntryName(id);
                    if ("rv_first".equals(nm)) return true;
                } catch (Throwable ignored) {
                }
            }
            ViewParent p = cur.getParent();
            cur = (p instanceof View) ? (View) p : null;
        }
        return false;
    }

    /** 滑条 / 2×1 / 磁贴区的玻璃视图（在 rv_first 内、尺寸 150~400 宽）。 */
    private static boolean isTileLikeView(View v, String clsName, int w, int h) {
        // 滑条（拖动时会展开，尺寸会变）单独放宽门限
        boolean isSlider = clsName.contains("SeekBar") || clsName.contains("Slider");
        if (isSlider) {
            if (w < 100 || w > 700 || h < 100 || h > 1400) return false;
        } else if (w < 150 || w > 400 || h < 150 || h > 700) {
            return false;
        }
        boolean glass = clsName.contains("VivoEffect") || clsName.contains("EffectLayout")
                || clsName.contains("SeekBar") || clsName.contains("Slider");
        if (isSlider && v.getWidth() > 0) {
            // 滑条即使在 rv_first 之外（拖动浮层）也要裁
            return true;
        }
        if (!glass) return false;
        return isUnderRvFirst(v);
    }

    private static boolean isUnderRvFirst(View v) {
        for (View cur = v; cur != null; ) {
            int id = cur.getId();
            if (id != View.NO_ID) {
                try {
                    if ("rv_first".equals(cur.getResources().getResourceEntryName(id))) return true;
                } catch (Throwable ignored) {
                }
            }
            ViewParent p = cur.getParent();
            cur = (p instanceof View) ? (View) p : null;
        }
        return false;
    }

    /** ProgressView 的祖先链里是否有二级滑条（区分一级滑条的 ProgressView，不干扰一级）。 */
    private static boolean isInsideDetailSeekBar(View v) {
        ViewParent p = v.getParent();
        for (int i = 0; i < 8 && p != null; i++) {
            if (p instanceof View) {
                String n = p.getClass().getName();
                if (n.equals(DETAIL_BRIGHT) || n.equals(DETAIL_VOLUME)) return true;
                p = p.getParent();
            } else {
                break;
            }
        }
        return false;
    }

    private static CcCornerConfig.Config liveConfig(View v) {
        long now = SystemClock.elapsedRealtime();
        if (sLiveCfg == null || now - sLastQuery >= 250L) {
            sLastQuery = now;
            Context ctx = v.getContext();
            CcCornerConfig.Config live = queryProvider(ctx);
            if (live != null) sLiveCfg = live;
            else if (sLiveCfg == null) sLiveCfg = CcCornerConfig.readCurrent();
        }
        return sLiveCfg;
    }

    private static CcCornerConfig.Config queryProvider(Context ctx) {
        Cursor c = null;
        try {
            c = ctx.getContentResolver().query(Uri.parse(PROVIDER_URI), null, null, null, null);
            if (c == null || !c.moveToFirst()) return null;
            CcCornerConfig.Config cfg = new CcCornerConfig.Config();
            cfg.enabled = c.getInt(0) != 0;
            cfg.g3N = c.getFloat(1);
            cfg.bigCardDp = c.getFloat(2);
            cfg.rowCardDp = c.getFloat(3);
            return cfg;
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (c != null) {
                try { c.close(); } catch (Throwable ignored) {}
            }
        }
    }

    private static void buildSuperellipse(Path p, float l, float t, float r, float b,
                                          float rad, float exp) {
        p.reset();
        float rx = rad, ry = rad;
        p.moveTo(l + rx, t);
        p.lineTo(r - rx, t);
        addCorner(p, r - rx, t + ry, rx, ry, +1, -1, true, exp);
        p.lineTo(r, b - ry);
        addCorner(p, r - rx, b - ry, rx, ry, +1, +1, false, exp);
        p.lineTo(l + rx, b);
        addCorner(p, l + rx, b - ry, rx, ry, -1, +1, true, exp);
        p.lineTo(l, t + ry);
        addCorner(p, l + rx, t + ry, rx, ry, -1, -1, false, exp);
        p.close();
    }

    private static void addCorner(Path p, float cx, float cy, float rx, float ry,
                                  int sx, int sy, boolean fromTop, float exp) {
        for (int i = 0; i <= SEGMENTS; i++) {
            double a = (Math.PI / 2) * (fromTop ? (SEGMENTS - i) : i) / SEGMENTS;
            double c = Math.cos(a), s = Math.sin(a);
            double x = cx + sx * rx * Math.signum(c) * Math.pow(Math.abs(c), exp);
            double y = cy + sy * ry * Math.signum(s) * Math.pow(Math.abs(s), exp);
            p.lineTo((float) x, (float) y);
        }
    }
}

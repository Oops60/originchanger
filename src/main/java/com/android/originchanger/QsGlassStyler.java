package com.android.originchanger;

import android.util.Log;
import android.view.View;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * 控制中心「玻璃」适配（P0-1 面板玻璃 + P0-2 磁贴玻璃卡片）。
 *
 * 设计依据（本地反编译实证，见 docs/HyperChanger控制中心适配iQOO15-设计文档.md）：
 *
 * ── P0-1 面板玻璃 ────────────────────────────────────────────────
 * 窗口级模糊的唯一入口是静态方法：
 *   VivoDynamicBlurBg.getDynamicBlurRadius() : float[3]
 * 它被 NotificationShadeWindowControllerImpl 直接喂给
 *   Material.enableMaterialBlurUseNpuByFieldWithParams(mLp, float[])
 * 返回值即「NPU 材质模糊参数」：{0.2f, 0.32f, 0.85f}（依
 * IS_SUPPORTED_NORMAL_BLUR 第三位 0.8/0.85）。
 * → hook 该静态方法返回增强后的数组，全局窗口玻璃更实，无实例时序问题。
 *
 * ── P0-2 磁贴玻璃卡片 ────────────────────────────────────────────
 * 磁贴背景是 VivoEffectSimpleView（bgView），材质参数来自插件 Kotlin 顶层文件
 *   VivoThreeLayerMaterialParamsKt.getQsInActiveMaterialParam() 及 Dark / Active 变体。
 * 实现每次 new VivoThreeLayerMaterialParams（非单例），因此：
 *   hook getter 返回对象 → 反射改写字段（blurRadius/maskOpacity/finalOpacity/saturation）
 *   → vivo 原生液态玻璃引擎输出更「实」更接近 iOS 的卡片，零自绘、零布局改动。
 *
 * 安全：全部走 chain.proceed()（不改调用时序、不塞异常），字段改动仅在返回前生效；
 * 任一步失败仅打日志，绝不外泄到框架。符合用户「非破坏 + 复用原生材质」约束。
 */
final class QsGlassStyler {

    private static final String TAG = "QsGlass";

    /** 最小日志出口，避免与 SignalStyler/QsNetworkCardStyler 的 LogSink 类型耦合 */
    interface LogSink {
        void log(int priority, String tag, String msg);
    }

    // ------------------------------------------------------------ P0-1 面板玻璃

    /** 面板动态模糊 getter（SystemUI 主 dex） */
    private static final String CLS_DYN_BLUR =
            "com.vivo.systemui.statusbar.panel.background.VivoDynamicBlurBg";

    /** 面板玻璃增强系数（对返回值数组整体放大；1 = 系统原样） */
    private static final float PANEL_BLUR_GAIN = 1.0f;

    /** P0-1 开关
     *  ⚠ 2026-12-04 按用户要求关闭：**玻璃材质完全采用系统原生**，
     *     不调 blur / 蒙层 / 饱和度，也不使用 LiquidOS 那套 AGSL 着色器。
     *     本类保留作为「如需调参」的备用实现，默认不安装任何材质 hook。 */
    private static final boolean PANEL_GLASS_ENABLED = false;

    // ------------------------------------------------------------ P0-2 磁贴玻璃

    /** 磁贴材质 getter 所在类（插件 classes.dex，经插件 ClassLoader 加载） */
    private static final String CLS_MATERIAL_KT =
            "com.vivo.systemuiplugin.systemui.qs.ui.VivoThreeLayerMaterialParamsKt";

    /** 磁贴材质参数类（反射改写字段用） */
    private static final String CLS_PARAMS =
            "com.vivo.systemuiplugin.systemui.qs.ui.VivoThreeLayerMaterialParams";

    /** 需要拦截的 getter 们 */
    private static final String[] MATERIAL_GETTERS = {
            "getQsInActiveMaterialParam",
            "getQsInActiveMaterialParamDark",
            "getQsActiveMaterialParam",
    };

    /** 磁贴玻璃增强系数（第 0/1/2 位 = 亮/暗/激活 各自策略，见 retune） */
    /** 磁贴玻璃开关
     *  ⚠ 2026-12-04 按用户要求关闭：玻璃材质完全采用系统原生。 */
    private static final boolean TILE_GLASS_ENABLED = false;

    /** 消费链软层：applyBlurBg（插件 classes3.dex） */
    private static final String CLS_BLUR_APPLIER =
            "com.vivo.systemuiplugin.systemui.qs.utils.effect.BlurEffectApplier";

    /** 消费链硬层：VivoMaterialBlurDelegator（插件可见） */
    private static final String CLS_DELEGATOR =
            "com.vivo.blur.VivoMaterialBlurDelegator";

    /**
     * 临时诊断开关：把磁贴材质推到极端（不透明红卡+零模糊+零饱和），
     * 用来一锤定音判断「改的字段是否真的被渲染消费」。
     * ⚠ 已通过红像素实测验证消费链生效（2026-12-03），现回退为 false。
     */
    private static final boolean TEST_EXTREME_TILE = false;

    private QsGlassStyler() {}

    // ============================================================ P0-1：面板玻璃

    /** 安装面板玻璃增强（SystemUI ClassLoader 上）。 */
    static void installPanelGlass(XposedInterface xposed, ClassLoader cl,
                                  LogSink sink) {
        if (!PANEL_GLASS_ENABLED || xposed == null || cl == null) return;
        try {
            Class<?> cls = Class.forName(CLS_DYN_BLUR, false, cl);
            Method m = cls.getDeclaredMethod("getDynamicBlurRadius");
            xposed.hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    markFired("panel-glass");
                    Object r = chain.proceed();
                    try {
                        if (r instanceof float[]) {
                            float[] src = (float[]) r;
                            float[] out = new float[src.length];
                            for (int i = 0; i < src.length; i++) {
                                out[i] = src[i] * PANEL_BLUR_GAIN;
                            }
                            return out;
                        }
                    } catch (Throwable t) {
                        Safety.fail("panel-glass", t);
                    }
                    return r;
                }
            });
            sink.log(Log.INFO, TAG, "panel glass: hooked getDynamicBlurRadius x"
                    + PANEL_BLUR_GAIN);
            markInstalled("panel-glass");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "panel glass skip: " + t);
        }
    }

    // ============================================================ P0-2：磁贴玻璃

    /** 安装标记路径基名（验证 hook 真的装上；SystemUI data 目录 uid 1000 可写） */
    private static final String[] MARK_DIRS = {
            "/data/user_de/0/com.android.systemui",
            "/data/data/com.android.systemui",
            "/data/user/0/com.android.systemui",
    };

    private static void markInstalled(String what) {
        java.io.FileOutputStream out = null;
        try {
            String body = "ok:" + what + ":" + android.os.Process.myPid()
                    + ":" + java.lang.System.currentTimeMillis();
            String name = "batteryhollow.qsglass." + safe(what);
            for (String dir : MARK_DIRS) {
                java.io.File d = new java.io.File(dir);
                if (!d.exists()) continue;
                java.io.File f = new java.io.File(d, name);
                out = new java.io.FileOutputStream(f, false);
                out.write(body.getBytes("US-ASCII"));
                out.flush();
                out.close();
                break;
            }
        } catch (Throwable ignored) {
        } finally {
            if (out != null) try { out.close(); } catch (Throwable ignored) {}
        }
    }

    private static String safe(String s) {
        if (s == null) return "x";
        StringBuilder sb = new StringBuilder();
        for (char c : s.toCharArray()) {
            sb.append((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '-' || c == '.' ? c : '_');
        }
        return sb.toString();
    }

    /** hook 首次触发计数（证明渲染路径真的调用了我们的回调） */
    private static volatile int firedPanel;
    private static volatile int firedTile;

    /** dump 当前 VivoThreeLayerMaterialParams 的全部相关字段值（诊断用） */
    private static void dumpTileParams(Object params, String tag) {
        try {
            StringBuilder sb = new StringBuilder("dump:").append(tag).append(':');
            String[] names = {"blurRadius", "contentType", "finalFusion", "finalOpacity",
                    "forceUpdate", "ignoreMaterialDownShift", "maskColor1", "maskColor2",
                    "maskColor3", "maskFusion1", "maskFusion2", "maskFusion3",
                    "maskOpacity1", "maskOpacity2", "maskOpacity3", "materialGroupId",
                    "saturation", "touchLightBlurRadius", "touchLightDayAlpha"};
            for (String n : names) {
                try {
                    Field f = params.getClass().getDeclaredField(n);
                    f.setAccessible(true);
                    sb.append(n).append('=').append(f.get(params)).append(';');
                } catch (Throwable ignored) {
                }
            }
            String name = "batteryhollow.qsglass.tile-dump";
            for (String dir : MARK_DIRS) {
                java.io.File d = new java.io.File(dir);
                if (!d.exists()) continue;
                java.io.FileOutputStream out = new java.io.FileOutputStream(
                        new java.io.File(d, name), true);
                try {
                    out.write((sb + "\n").getBytes("US-ASCII"));
                } finally {
                    out.close();
                }
                break;
            }
        } catch (Throwable ignored) {
        }
    }

    private static void markFired(String what) {
        try {
            String body;
            if ("panel-glass".equals(what)) {
                firedPanel++;
                body = "fired:panel:" + firedPanel + ":" + android.os.Process.myPid();
            } else {
                firedTile++;
                body = "fired:tile:" + firedTile + ":" + android.os.Process.myPid();
            }
            String name = "batteryhollow.qsglass." + safe(what) + ".fired";
            for (String dir : MARK_DIRS) {
                java.io.File d = new java.io.File(dir);
                if (!d.exists()) continue;
                java.io.FileOutputStream out = new java.io.FileOutputStream(
                        new java.io.File(d, name), false);
                try {
                    out.write(body.getBytes("US-ASCII"));
                } finally {
                    out.close();
                }
                break;
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * 安装磁贴玻璃卡片增强（插件 ClassLoader 上，经 PluginLoaderProbe 回调）。
     * 类可能尚未加载（惰性加载），先 Class.forName 主动加载，失败则延迟重试。
     */
    static void installTileGlass(final XposedInterface xposed, final ClassLoader cl,
                                 final LogSink sink) {
        if (!TILE_GLASS_ENABLED || xposed == null || cl == null) return;
        try {
            Class.forName(CLS_MATERIAL_KT, false, cl);
            Class.forName(CLS_PARAMS, false, cl);
            doInstallTileGlass(xposed, cl, sink);
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "tile glass classes not ready, retry later: " + t);
            retryTileGlass(xposed, cl, sink, 0);
        }
    }

    /** 最多重试 5 次（间隔 1s），覆盖插件类延迟加载 */
    private static void retryTileGlass(final XposedInterface xposed, final ClassLoader cl,
                                       final LogSink sink, final int attempt) {
        if (attempt >= 5) {
            sink.log(Log.WARN, TAG, "tile glass retries exhausted");
            return;
        }
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Thread.sleep(1000L);
                } catch (InterruptedException e) {
                    return;
                }
                try {
                    Class.forName(CLS_MATERIAL_KT, false, cl);
                    Class.forName(CLS_PARAMS, false, cl);
                    doInstallTileGlass(xposed, cl, sink);
                } catch (Throwable t2) {
                    retryTileGlass(xposed, cl, sink, attempt + 1);
                }
            }
        }, "BatteryHollow-tile-glass-retry");
        t.setDaemon(true);
        t.start();
    }

    /**
     * 安装「最终消费点」hook —— 反编译实证：
     *  BlurEffectApplier.applyBlurBg(View, EffectSystemStateManager, ZZ,
     *      VivoThreeLayerMaterialParams, F)          (classes3.dex, 插件 loader)
     *    ├─ copy$default() 复制一份 params
     *    ├─ ignoreMaterialDownShift=false 且 space level=0 时 setBlurRadius(0f) 清零
     *    └─ VivoMaterialBlurDelegator.setMaterialCustomized(View, params)  → native 渲染
     *
     * 之前 hook 材质 getter 能改字段，但整改后的对象会被 copy / 清零逻辑覆盖，
     * 且三色蒙层叠加（maskColor3=black）掩盖了改动 → 视觉无变化。
     *
     * 这里直接从消费链末端下手：
     *  · applyBlurBg（软层）：把入参 ignoreMaterialDownShift 置 true，阻止原生 blur 清零；
     *    同时拦截 applyBlurBg 的 View 参数，把强效参数直接写进该 View 的材质。
     *  · setMaterialCustomized(View, params)（硬层）：参数即最终渲染对象，改一个成一个。
     */
    private static void installMaterialConsumers(final XposedInterface xposed,
                                                 final ClassLoader pluginCl,
                                                 final LogSink sink) {
        // ---- 软层：applyBlurBg（插件 loader），阻止原生 blur 清零 ----
        try {
            Class<?> applier = Class.forName(CLS_BLUR_APPLIER, false, pluginCl);
            Method[] ms = applier.getDeclaredMethods();
            for (final Method m : ms) {
                if (!m.getName().equals("applyBlurBg")) continue;
                Class<?>[] ps = m.getParameterTypes();
                if (ps.length != 6) continue;
                xposed.hook(m).intercept(new XposedInterface.Hooker() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        try {
                            // 第 6 参 = VivoThreeLayerMaterialParams；置 ignoreMaterialDownShift=true
                            // 让 applyBlurBg 跳过 "space level=0 时 setBlurRadius(0)" 清零分支。
                            // copy$default() 保留该字段，所以这里改入参对象即可生效。
                            Object prm = chain.getArg(4);
                            if (prm != null) {
                                try {
                                    Field f = prm.getClass().getDeclaredField("ignoreMaterialDownShift");
                                    f.setAccessible(true);
                                    f.setBoolean(prm, true);
                                } catch (Throwable ignored) {
                                }
                            }
                        } catch (Throwable t) {
                            Safety.fail("consumer-applyBlur-pre", t);
                        }
                        Object r = chain.proceed();
                        try {
                            markFired("consumer-applyBlur");
                        } catch (Throwable t) {
                            Safety.fail("consumer-applyBlur", t);
                        }
                        return r;
                    }
                });
                sink.log(Log.INFO, TAG, "consumer: hooked applyBlurBg");
                break;
            }
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "consumer applyBlurBg class fail: " + t);
        }

        // ---- 硬层：setMaterialCustomized(View, params)（插件 loader 可见）----
        try {
            Class<?> deleg = Class.forName(CLS_DELEGATOR, false, pluginCl);
            Method[] ms2 = deleg.getDeclaredMethods();
            for (final Method m : ms2) {
                if (!m.getName().equals("setMaterialCustomized")) continue;
                Class<?>[] ps = m.getParameterTypes();
                if (ps.length != 2 || !View.class.isAssignableFrom(ps[0])) continue;
                final Class<?> paramsCls = ps[1];
                xposed.hook(m).intercept(new XposedInterface.Hooker() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        Object r = chain.proceed();
                        try {
                            Object prm = chain.getArg(1);
                            if (prm != null && paramsCls.isInstance(prm)) {
                                retuneFinal(prm, paramsCls);
                                markFired("consumer-setMaterial");
                            }
                        } catch (Throwable t) {
                            Safety.fail("consumer-setMaterial", t);
                        }
                        return r;
                    }
                });
                sink.log(Log.INFO, TAG, "consumer: hooked setMaterialCustomized(View, params)");
                markInstalled("consumer-setMaterial");
                break;
            }
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "consumer setMaterialCustomized fail: " + t);
        }
    }

    /** 硬层微调：作用于最终渲染对象（setMaterialCustomized 入参） */
    private static void retuneFinal(Object params, Class<?> paramsCls) {
        try {
            if (TEST_EXTREME_TILE) {
                setF(paramsCls, params, "blurRadius", 0f);
                setF(paramsCls, params, "maskOpacity1", 1f);
                setF(paramsCls, params, "maskOpacity2", 1f);
                setF(paramsCls, params, "maskOpacity3", 1f);
                setF(paramsCls, params, "finalOpacity", 1f);
                setF(paramsCls, params, "saturation", 0f);
                setI(paramsCls, params, "maskColor1", 0xFFFF0000);
                setI(paramsCls, params, "maskColor2", 0xFFFF0000);
                setI(paramsCls, params, "maskColor3", 0xFFFF0000);
                dumpTileParams(params, "final-extreme:" + paramsCls.getName());
                return;
            }
            Float blur = (Float) getF(paramsCls, params, "blurRadius");
            if (blur != null && blur > 0f) setF(paramsCls, params, "blurRadius", blur * 1.30f);
            Float o1 = (Float) getF(paramsCls, params, "maskOpacity1");
            Float o2 = (Float) getF(paramsCls, params, "maskOpacity2");
            Float o3 = (Float) getF(paramsCls, params, "maskOpacity3");
            if (o1 != null) setF(paramsCls, params, "maskOpacity1", o1 * 0.72f);
            if (o2 != null) setF(paramsCls, params, "maskOpacity2", o2 * 0.72f);
            if (o3 != null) setF(paramsCls, params, "maskOpacity3", o3 * 0.72f);
            Float fin = (Float) getF(paramsCls, params, "finalOpacity");
            if (fin != null && fin < 0.92f) setF(paramsCls, params, "finalOpacity", Math.min(fin * 1.08f, 0.92f));
            Float sat = (Float) getF(paramsCls, params, "saturation");
            if (sat != null && sat > 0.5f) setF(paramsCls, params, "saturation", sat * 0.92f);
        } catch (Throwable t) {
            Safety.fail("retune-final", t);
        }
    }

    private static void setF(Class<?> c, Object o, String n, float v) {
        try { Field f = c.getDeclaredField(n); f.setAccessible(true); f.set(o, v); } catch (Throwable ignored) {}
    }

    private static void setI(Class<?> c, Object o, String n, int v) {
        try { Field f = c.getDeclaredField(n); f.setAccessible(true); f.set(o, v); } catch (Throwable ignored) {}
    }

    private static Object getF(Class<?> c, Object o, String n) {
        try { Field f = c.getDeclaredField(n); f.setAccessible(true); return f.get(o); } catch (Throwable ignored) { return null; }
    }

    private static void doInstallTileGlass(XposedInterface xposed, ClassLoader cl,
                                           LogSink sink) {
        try {
            Class<?> kt = Class.forName(CLS_MATERIAL_KT, false, cl);
            Class<?> params = Class.forName(CLS_PARAMS, false, cl);

            // 预解析要改的字段（public 字段，跨版本直接反射）
            final Field fBlur = field(params, "blurRadius");
            final Field fOp1 = field(params, "maskOpacity1");
            final Field fOp2 = field(params, "maskOpacity2");
            final Field fOp3 = field(params, "maskOpacity3");
            final Field fFin = field(params, "finalOpacity");
            final Field fSat = field(params, "saturation");

            int hooked = 0;
            StringBuilder fail = new StringBuilder();
            for (final String name : MATERIAL_GETTERS) {
                try {
                    final Method m = kt.getDeclaredMethod(name);
                    xposed.hook(m).intercept(new XposedInterface.Hooker() {
                        @Override
                        public Object intercept(XposedInterface.Chain chain) throws Throwable {
                            markFired("tile-glass");
                            Object r = chain.proceed();
                            try {
                                if (r != null) {
                                    retune(r, name, fBlur, fOp1, fOp2, fOp3, fFin, fSat);
                                }
                            } catch (Throwable t) {
                                Safety.fail("tile-glass-" + name, t);
                            }
                            return r;
                        }
                    });
                    hooked++;
                } catch (Throwable t) {
                    fail.append(name).append(':').append(t).append(';');
                }
            }
            sink.log(Log.INFO, TAG, "tile glass: hooked " + hooked + "/"
                    + MATERIAL_GETTERS.length + " material getters");
            if (hooked > 0) {
                markInstalled("tile-glass");
                // 继续装消费链 hook（软层防清零 + 硬层最终渲染点）
                try {
                    installMaterialConsumers(xposed, cl, sink);
                } catch (Throwable t2) {
                    sink.log(Log.WARN, TAG, "material consumers install fail: " + t2);
                }
            } else {
                markInstalled("tile-glass-FAIL:" + fail);
            }
        } catch (Throwable t) {
            markInstalled("tile-glass-EX:" + t);
            sink.log(Log.WARN, TAG, "tile glass skip: " + t);
        }
    }

    /**
     * 按 getter 身份对材质参数做 iOS 风格微调。
     *   · 模糊半径 ×1.3（更「实」的奶玻璃）
     *   · 蒙层不透明度 ×0.72（更透，让墙纸透出来）
     *   · 最终不透明度 0.85→0.92（卡片实体感）
     *   · 饱和度微降（更接近 iOS 灰白系）
     * 动得温和：iQOO 原生液态玻璃已经不错，这里只是往 iOS 方向拉一档。
     */
    private static void retune(Object params, String getter,
                               Field fBlur, Field fOp1, Field fOp2, Field fOp3,
                               Field fFin, Field fSat) throws Throwable {
        boolean dark = getter.endsWith("Dark");

        if (TEST_EXTREME_TILE) {
            // ---- 临时诊断模式：推极端值验证字段是否被消费 ----
            // 不透明红卡 + 零模糊 + 零饱和 + 不透底，肉眼必见
            if (fBlur != null) safeSet(fBlur, params, 0f);
            if (fOp1 != null) safeSet(fOp1, params, 1f);
            if (fOp2 != null) safeSet(fOp2, params, 1f);
            if (fOp3 != null) safeSet(fOp3, params, 1f);
            if (fFin != null) safeSet(fFin, params, 1f);
            if (fSat != null) safeSet(fSat, params, 0f);
            try {
                Field fC1 = params.getClass().getDeclaredField("maskColor1");
                fC1.setAccessible(true);
                fC1.set(params, 0xFFFF0000);
                Field fC2 = params.getClass().getDeclaredField("maskColor2");
                fC2.setAccessible(true);
                fC2.set(params, 0xFFFF0000);
                // 注意：三色蒙层是叠加的，maskColor3 不一起改会得到黑色（上次就是被它掩盖）
                Field fC3 = params.getClass().getDeclaredField("maskColor3");
                fC3.setAccessible(true);
                fC3.set(params, 0xFFFF0000);
            } catch (Throwable t) {
                dumpTileParams(params, "colorset-fail:" + t);
            }
            dumpTileParams(params, "extreme:" + getter + ":dark=" + dark);
            return;
        }

        // 区分「选中态」与「未选中态」：
        //   选中态 = getQsActiveMaterialParam（不含 "InActive"）
        //   未选中 = getQsInActiveMaterialParam / ...Dark
        // 上一轮把两者一起加厚，导致选中态白色过实 → 选中态回退原生值。
        boolean selected = !getter.contains("InActive");

        Float blur = (Float) safeGet(fBlur, params);
        if (blur != null && blur > 0f && !selected) {
            safeSet(fBlur, params, blur * 1.30f);   // 仅未选中态加模糊
        }

        Float op1 = (Float) safeGet(fOp1, params);
        Float op2 = (Float) safeGet(fOp2, params);
        Float op3 = (Float) safeGet(fOp3, params);
        // 选中态：保持 vivo 原生白色（不动）。
        // 未选中态：原生偏透，略微加厚让 veil 站得住。
        // ⚠ 历史坑：曾把两者一起压到 0.55/0.62 → 磁贴太透（用户否决）。
        float q = selected ? 1.0f : (dark ? 1.15f : 1.10f);
        if (op1 != null) safeSet(fOp1, params, Math.min(op1 * q, 1f));
        if (op2 != null) safeSet(fOp2, params, Math.min(op2 * q, 1f));
        if (op3 != null) safeSet(fOp3, params, Math.min(op3 * q, 1f));

        Float fin = (Float) safeGet(fFin, params);
        if (fin != null && fin < 0.98f) {
            safeSet(fFin, params, Math.min(fin * 1.10f, 0.98f));
        }

        Float sat = (Float) safeGet(fSat, params);
        if (sat != null && sat > 0.4f) {
            safeSet(fSat, params, sat * 0.80f);     // 更接近 iOS 灰白系
        }
    }

    // ------------------------------------------------------------ 反射小工具

    private static Field field(Class<?> cls, String name) throws NoSuchFieldException {
        Field f = cls.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    private static Object safeGet(Field f, Object o) {
        if (f == null || o == null) return null;
        try {
            return f.get(o);
        } catch (Throwable t) {
            return null;
        }
    }

    private static void safeSet(Field f, Object o, Object v) {
        if (f == null || o == null) return;
        try {
            f.set(o, v);
        } catch (Throwable ignored) {
        }
    }
}
package com.android.originchanger;

import android.util.Log;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * 插件 ClassLoader 探测器（三条路 + 主动兜底，覆盖所有加载时机）。
 *
 * 控制中心网络卡片/四宫格的目标类在 vivo 插件 com.vivo.systemuiplugin 里，
 * 该插件 APK（/system/priv-app/SystemUIPlugin）由 SystemUI 的 PluginInstance
 * 动态加载进 SystemUI 进程，模块启动时可能尚未就绪，因此需要探测。
 *
 * ⚠ 2026-11-16 复盘：单路 loadPlugin 在「插件先于 hook 加载」时必然错过
 * （dex 已映射 = ClassLoader 已建，loadPlugin 已执行完）。必须多条路：
 *   1. hook ClassLoader.loadClass(String) —— 目标类被加载时立刻捕获 loader
 *      （覆盖「插件 ClassLoader 已存在、类尚未加载」：下拉控制中心创建
 *       tile 时一定会 loadClass）
 *   2. hook PluginInstance 构造函数 —— 插件实例创建时拿到 loader
 *   3. hook PluginInstance.loadPlugin() —— 插件加载完成后拿到 loader
 *   4. 主动探测已存在的候选 loader（线程上下文 / 父链 / 系统加载器）——
 *      兜底「插件早已完全加载，类已在缓存」的情况
 *
 * 拿到能加载目标类的 ClassLoader 后，安装：
 *   · QsNetworkCardStyler（去横线 + 第4容器）
 *   · Grid4（四宫格：2x2 布局 + 右上蓝牙 + WiFi 矢量图标）
 */
final class PluginLoaderProbe {

    private static final String TAG = "BatteryHollow";

    private static final String CLS_PLUGIN_INSTANCE =
            "com.android.systemui.shared.plugins.PluginInstance";

    private static final String PROBE_CLASS =
            "com.vivo.systemuiplugin.systemui.qs.tileimpl.os7.VivoSuperQSConnectGroupTileViewImpl";

    /** 已安装过就不再重复 */
    private static volatile boolean installed = false;

    /** 保存 XposedInterface，供插件加载后延迟安装 Grid4/QsNetworkCardStyler 用 */
    private static volatile XposedInterface sXposed;
    private static volatile QsNetworkCardStyler.LogSink sSink;

    private PluginLoaderProbe() {}

    static void install(XposedInterface xposed, ClassLoader sysuiCl,
                        QsNetworkCardStyler.LogSink sink) {
        if (xposed != null) sXposed = xposed;
        if (sink != null) sSink = sink;
        try {
            hookClassLoadProbe(xposed, sink);
            hookPluginInstanceCtor(xposed, sysuiCl, sink);
            hookLoadPlugin(xposed, sysuiCl, sink);
            // 兜底：如果插件此时已完全加载（类在缓存里），
            // 直接尝试用现有候选 loader 探测一次，避免干等。
            tryProbeExisting(sysuiCl, sink);
            // 定时轮询兜底（2026-11-18 用户明令「要载入插件、以后也正常」）：
            // 四条事件路可能全部错过（插件在模块 hook 前的空窗期已加载、
            // 或目标类一直没被 loadClass 触发），用定时器持续探测插件 loader，
            // 找到即补装，不依赖任何事件时序。
            startPolling(sysuiCl, sink);
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "plugin probe skip: " + t);
        }
    }

    // ------------------------------------------------------------ 定时轮询兜底

    /**
     * 启动后台定时探测：模块装入 SystemUI 后，插件 loader 可能在任何时刻就绪。
     * 每 3s 探测一次，最多 30 次（共 90s），找到能加载目标类的 loader 即安装并停。
     * ⚠ 用模块自己的线程（SystemUI 进程内），不依赖 Handler/Looper，避免主线程
     * 队列未就绪的问题；探测本身是 Class.forName 轻查询，开销可忽略。
     */
    private static void startPolling(final ClassLoader sysuiCl,
                                     final QsNetworkCardStyler.LogSink sink) {
        final QsNetworkCardStyler.LogSink use = sink != null ? sink : sSink;
        if (use == null) return;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                for (int i = 0; i < 30; i++) {
                    if (installed) return;          // 已装好，停
                    try {
                        tryProbeExisting(sysuiCl, use);
                    } catch (Throwable ignored) {
                    }
                    if (installed) {
                        use.log(Log.INFO, TAG, "plugin loader found via polling round "
                                + (i + 1));
                        return;
                    }
                    try {
                        Thread.sleep(3000L);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
                use.log(Log.WARN, TAG, "plugin loader not found after 90s polling");
            }
        }, "BatteryHollow-plugin-probe");
        t.setDaemon(true);
        t.start();
    }

    // ------------------------------------------------------------ 1. loadClass 探测

    /** hook ClassLoader.loadClass(String)：目标类被加载时立刻捕获 loader */
    private static void hookClassLoadProbe(XposedInterface xposed,
                                           QsNetworkCardStyler.LogSink sink) {
        try {
            Method lc = ClassLoader.class.getDeclaredMethod("loadClass", String.class);
            xposed.hook(lc).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object result = chain.proceed();
                    try {
                        Object nameArg = chain.getArg(0);
                        if (nameArg instanceof String
                                && PROBE_CLASS.equals((String) nameArg)
                                && result instanceof Class) {
                            Class<?> loaded = (Class<?>) result;
                            ClassLoader cl = loaded.getClassLoader();
                            if (cl != null) {
                                onPluginLoader(cl, sink);
                            }
                        }
                    } catch (Throwable t) {
                        sink.log(Log.ERROR, TAG, "classload probe failed: " + t);
                    }
                    return result;
                }
            });
            sink.log(Log.INFO, TAG, "probe installed on ClassLoader.loadClass");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "classload probe skip: " + t);
        }
    }

    // ------------------------------------------------------------ 2. PluginInstance 构造探测

    /** hook PluginInstance 构造函数，插件实例创建时拿到 loader */
    private static void hookPluginInstanceCtor(XposedInterface xposed, ClassLoader sysuiCl,
                                               QsNetworkCardStyler.LogSink sink) {
        try {
            Class<?> piCls = Class.forName(CLS_PLUGIN_INSTANCE, false, sysuiCl);
            int hooked = 0;
            for (Constructor<?> ctor : piCls.getDeclaredConstructors()) {
                try {
                    xposed.hook(ctor).intercept(new XposedInterface.Hooker() {
                        @Override
                        public Object intercept(XposedInterface.Chain chain) throws Throwable {
                            Object result = chain.proceed();
                            try {
                                onPluginInstance(chain.getThisObject(), sink);
                            } catch (Throwable t) {
                                sink.log(Log.ERROR, TAG, "probe(ctor) failed: " + t);
                            }
                            return result;
                        }
                    });
                    hooked++;
                } catch (Throwable ignored) {}
            }
            sink.log(Log.INFO, TAG, "probe installed on " + hooked + " PluginInstance ctor(s)");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "plugin ctor probe skip: " + t);
        }
    }

    // ------------------------------------------------------------ 3. loadPlugin 探测

    /** hook PluginInstance.loadPlugin()，插件加载完成后拿到 loader */
    private static void hookLoadPlugin(XposedInterface xposed, ClassLoader sysuiCl,
                                       QsNetworkCardStyler.LogSink sink) {
        try {
            Class<?> piCls = Class.forName(CLS_PLUGIN_INSTANCE, false, sysuiCl);
            Method m = piCls.getDeclaredMethod("loadPlugin");
            xposed.hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object result = chain.proceed();
                    try {
                        onPluginInstance(chain.getThisObject(), sink);
                    } catch (Throwable t) {
                        sink.log(Log.ERROR, TAG, "plugin probe failed: " + t);
                    }
                    return result;
                }
            });
            sink.log(Log.INFO, TAG, "hooked PluginInstance.loadPlugin (plugin probe)");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "plugin loadPlugin probe skip: " + t);
        }
    }

    // ------------------------------------------------------------ 4. 主动兜底：探测已存在的插件 loader

    /**
     * 插件若在我们 hook 之前已完全加载（类已在缓存），loadClass/ctor/loadPlugin
     * 都不会再触发。此时直接尝试候选 loader：线程上下文 + 父链 + 系统加载器。
     * Class.forName(name, false, loader) 对「已加载」是纯查询；对「未加载」会
     * 真的加载该类 —— 插件类本来就是用它的时候才加载，副作用可接受。
     */
    private static void tryProbeExisting(ClassLoader sysuiCl, QsNetworkCardStyler.LogSink sink) {
        try {
            if (installed) return;
            ClassLoader ctx = Thread.currentThread().getContextClassLoader();
            if (ctx != null && canLoad(ctx, PROBE_CLASS)) {
                onPluginLoader(ctx, sink);
                return;
            }
            ClassLoader p = sysuiCl;
            while (p != null) {
                if (canLoad(p, PROBE_CLASS)) {
                    onPluginLoader(p, sink);
                    return;
                }
                p = p.getParent();
            }
            ClassLoader sys = ClassLoader.getSystemClassLoader();
            if (sys != null && canLoad(sys, PROBE_CLASS)) {
                onPluginLoader(sys, sink);
            }
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "tryProbeExisting failed: " + t);
        }
    }

    // ------------------------------------------------------------ 处理

    private static void onPluginInstance(Object pluginInstance,
                                         QsNetworkCardStyler.LogSink sink) {
        if (installed) return;
        try {
            Object plugin = getField(pluginInstance, "mPlugin");
            if (plugin == null) return;      // mPlugin 还没赋值，等 loadPlugin 再触发
            ClassLoader cl = plugin.getClass().getClassLoader();
            if (cl == null) return;
            onPluginLoader(cl, sink);
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "onPluginInstance failed: " + t);
        }
    }

    private static void onPluginLoader(ClassLoader cl, QsNetworkCardStyler.LogSink sink) {
        if (installed) return;
        if (cl == null || !canLoad(cl, PROBE_CLASS)) return;

        synchronized (PluginLoaderProbe.class) {
            if (installed) return;
            installed = true;
        }

        QsNetworkCardStyler.LogSink use = sink != null ? sink : sSink;
        if (use == null) return;
        use.log(Log.INFO, TAG, "plugin ClassLoader ready: " + cl);
        QsNetworkCardStyler.install(null, cl, use);
        // P0-2 磁贴玻璃卡片：材质 getter 在插件 classes.dex，插件 loader 就绪即装
        try {
            final XposedInterface api = sXposed;
            if (api != null) {
                QsGlassStyler.installTileGlass(api, cl, new QsGlassStyler.LogSink() {
                    @Override
                    public void log(int priority, String tag, String msg) {
                        use.log(priority, tag, msg);
                    }
                });
            }
        } catch (Throwable t) {
            use.log(Log.WARN, TAG, "tile glass install failed: " + t);
        }
        // 插件类继承可行性探测（只读）：CL 隔离关系 + 抽象方法
        try {
            XposedInterface api0 = sXposed;
            if (api0 != null) {
                DetailGuard.install(api0, cl);
                TileSizeDiag.install(api0, cl);
                TileBgSizeFix.install(api0, cl);
                PluginExtendProbe.probe(cl, PluginLoaderProbe.class.getClassLoader());
            }
        } catch (Throwable t) {
            use.log(Log.WARN, TAG, "detailguard/extend probe failed: " + t);
        }
        // 原生级重构探测：插件 ClassLoader 就绪后 dump TileLayoutConfig
        try {
            XposedInterface api = sXposed;
            if (api != null) {
                TileModelProbe.install(api, cl, new TileModelProbe.LogSink() {
                    @Override
                    public void log(int priority, String tag, String msg) {
                        use.log(priority, tag, msg);
                    }
                });
            }
        } catch (Throwable t) {
            use.log(Log.WARN, TAG, "tile model probe failed: " + t);
        }
        // 四宫格扩展（集成自 qscard）：插件 ClassLoader 就绪后一并安装
        try {
            XposedInterface api = sXposed;
            if (api != null) {
                // ══════════════════════════════════════════════════════
                // 2026-12-10 排查用：暂时停用 Grid4
                // ══════════════════════════════════════════════════════
                //  现象：模块开着时，连接区主题 PNG 图标被弄坏
                //        （WiFi 大圆空白、数据只剩两根竖条、蓝牙变小）；
                //        关掉模块就正常。
                //  Grid4 是改图标相关内容最多的类（扣图标、改尺寸、
                //  改 topContainer 等），先单独关掉它做二分排查。
                //  确认根因后记得恢复或永久停用。
                // ══════════════════════════════════════════════════════
                // 2026-12-10：Grid4 已拆分 —— 只保留蓝牙添加，
                //   去掉 hideAllText / replaceWifiGlyph / hookWifiGlyphGuard
                //   / hookUpdateChildTilesPad（这些会改坏主题 PNG）。
                Grid4.install(api, cl, new Grid4.Log() {
                    @Override
                    public void i(String tag, String msg) {
                        use.log(Log.INFO, tag, msg);
                    }

                    @Override
                    public void w(String tag, String msg) {
                        use.log(Log.WARN, tag, msg);
                    }
                });
                use.log(Log.INFO, TAG, "Grid4 installed (split mode)");
            } else {
                use.log(Log.WARN, TAG, "Grid4 skip: no XposedInterface saved");
            }
        } catch (Throwable t) {
            use.log(Log.WARN, TAG, "Grid4 install failed: " + t);
        }
        // HyperChanger 磁贴玻璃卡片样式（GLASS_CARD）：插件 loader 就绪即装
        try {
            XposedInterface api = sXposed;
            if (api != null) {
                CcClassicStyler.install(api, cl, new CcClassicStyler.LogSink() {
                    @Override
                    public void log(int priority, String tag, String msg) {
                        use.log(priority, tag, msg);
                    }
                });
            }
        } catch (Throwable t) {
            use.log(Log.WARN, TAG, "CcClassicStyler install failed: " + t);
        }
        // HyperChanger 亮度/音量滑条胶囊样式：插件 loader 就绪即装
        try {
            XposedInterface api = sXposed;
            if (api != null) {
                CcSliderStyler.install(api, cl, new CcSliderStyler.LogSink() {
                    @Override
                    public void log(int priority, String tag, String msg) {
                        use.log(priority, tag, msg);
                    }
                });
            }
        } catch (Throwable t) {
            use.log(Log.WARN, TAG, "CcSliderStyler install failed: " + t);
        }
        // 控制中心磁贴圆形化：就地调用系统 setIsCircle，不改全局/颜色/叠层
        try {
            XposedInterface api = sXposed;
            if (api != null) {
                CcTileRoundness.install(api, cl, new CcTileRoundness.LogSink() {
                    @Override
                    public void log(int priority, String tag, String msg) {
                        use.log(priority, tag, msg);
                    }
                });
            }
        } catch (Throwable t) {
            use.log(Log.WARN, TAG, "CcTileRoundness install failed: " + t);
        }
        // 🎯 媒体卡圆角（2026-12-13 最终方案）：直接改系统圆角档位的取值。
        //   链路：VivoColorAndCornerPicker.getTileClipRadiusValue()
        //         → QsUtils.getFixedDimensionPixelSize(4 个圆角资源 ID)
        //   媒体卡可见圆角就是这里返回的值，改 View 一律无效。
        try {
            XposedInterface api = sXposed;
            if (api != null) {
                CcCornerLevelHook.install(api, cl, new CcBigCardCorner.LogSink() {
                    @Override
                    public void log(int priority, String tag, String msg) {
                        use.log(priority, tag, msg);
                    }
                });
            }
        } catch (Throwable t) {
            use.log(Log.WARN, TAG, "CcCornerLevelHook install failed: " + t);
        }
        // 🎯 控制中心圆角（2026-12-14 定稿方案）：hook VivoEffectHelper.resizePath(FFFFFF)。
        //   实测证明所有组件圆角本来就是 124px(31dp)，两张卡"看着不一样"是尺寸错觉。
        //   resizePath 的 p5/p6 是 per-View 的真实半径，改这里最安全、最精确。
        try {
            XposedInterface api = sXposed;
            if (api != null) {
                CcResizePathHook.install(api, cl, new CcBigCardCorner.LogSink() {
                    @Override
                    public void log(int priority, String tag, String msg) {
                        use.log(priority, tag, msg);
                    }
                });
            }
        } catch (Throwable t) {
            use.log(Log.WARN, TAG, "CcResizePathHook install failed: " + t);
        }
        // ⛔ 2026-12-14 关闭：实测 **媒体卡被波及**（用户反馈又变回大圆角）。
        //   原因是 isOneOfTwoCards() 靠父链类名判断，而媒体卡 VivoEffectHelper.mView
        //   并不在这条父链上 → 被误判为"其它组件"，圆角被强改成 40dp。
        //   在能可靠区分"两张卡"之前不要再开。
        // try {
        //     XposedInterface api = sXposed;
        //     if (api != null) {
        //         CcOtherTilesRadius.install(api, cl, ...);
        //     }
        // } catch (Throwable t) { ... }
        // 控制中心组件合理放大：hook 系统 QsUtils.getFixedDimensionPixelSize 等比放大
        try {
            XposedInterface api = sXposed;
            if (api != null) {
                CcScaleEnlarger.install(api, cl, new CcScaleEnlarger.LogSink() {
                    @Override
                    public void log(int priority, String tag, String msg) {
                        use.log(priority, tag, msg);
                    }
                });
            }
        } catch (Throwable t) {
            use.log(Log.WARN, TAG, "CcScaleEnlarger install failed: " + t);
        }
        // 只调「最上面两个大卡」（连接卡 + 媒体卡）圆角，其余磁贴不动
        try {
            XposedInterface api = sXposed;
            if (api != null) {
                CcBigCardCorner.install(api, cl, new CcBigCardCorner.LogSink() {
                    @Override
                    public void log(int priority, String tag, String msg) {
                        use.log(priority, tag, msg);
                    }
                });
            }
        } catch (Throwable t) {
            use.log(Log.WARN, TAG, "CcBigCardCorner install failed: " + t);
        }
        // 媒体卡圆角：VivoEffectHelper 路线已证伪（2026-12-13 实测 NO_HIT，
        // 全插件扫描确认 VivoQsMixMusicContainer 从不使用 VivoEffectHelper），
        // 因此不再安装。真正的圆角承载者由 CcMediaRadiusProbe 仪器化定位。
        // 网格尺寸调校：hook QsUtils.getFixedDimensionPixelOffset
        // 第一阶段为 passthrough（只观察不改值），确认零副作用后再逐个参数调。
        try {
            XposedInterface api = sXposed;
            if (api != null) {
                CcGridWidth.install(api, cl, new CcBigCardCorner.LogSink() {
                    @Override
                    public void log(int priority, String tag, String msg) {
                        use.log(priority, tag, msg);
                    }
                });
                CcDetailSliderShape.install(api, cl, new CcBigCardCorner.LogSink() {
                    @Override
                    public void log(int priority, String tag, String msg) {
                        use.log(priority, tag, msg);
                    }
                });
                CcMediaCardCornerRadius.install(api, cl, new CcBigCardCorner.LogSink() {
                    @Override
                    public void log(int priority, String tag, String msg) {
                        use.log(priority, tag, msg);
                    }
                });
                CcEditModeSize.install(api, cl, new CcBigCardCorner.LogSink() {
                    @Override
                    public void log(int priority, String tag, String msg) {
                        use.log(priority, tag, msg);
                    }
                });
                CcGroupExpand.install(api, cl, new CcBigCardCorner.LogSink() {
                    @Override
                    public void log(int priority, String tag, String msg) {
                        use.log(priority, tag, msg);
                    }
                });
                CcGridWidthProbe.install(api, cl, new CcBigCardCorner.LogSink() {
                    @Override
                    public void log(int priority, String tag, String msg) {
                        use.log(priority, tag, msg);
                    }
                });
                CcSliderCapsuleProbe.install(api, cl, new CcBigCardCorner.LogSink() {
                    @Override
                    public void log(int priority, String tag, String msg) {
                        use.log(priority, tag, msg);
                    }
                });
                CcSliderFill.install(api, cl, new CcBigCardCorner.LogSink() {
                    @Override
                    public void log(int priority, String tag, String msg) {
                        use.log(priority, tag, msg);
                    }
                });
                CcSliderWidth.install(api, cl, new CcBigCardCorner.LogSink() {
                    @Override
                    public void log(int priority, String tag, String msg) {
                        use.log(priority, tag, msg);
                    }
                });
                CcTileAreaShift.install(api, cl, new CcBigCardCorner.LogSink() {
                    @Override
                    public void log(int priority, String tag, String msg) {
                        use.log(priority, tag, msg);
                    }
                });
                CcConnectCenter.install(api, cl, new CcBigCardCorner.LogSink() {
                    @Override
                    public void log(int priority, String tag, String msg) {
                        use.log(priority, tag, msg);
                    }
                });
                CcParts.install(api, cl, new CcBigCardCorner.LogSink() {
                    @Override
                    public void log(int priority, String tag, String msg) {
                        use.log(priority, tag, msg);
                    }
                });
                CcContentOffset.install(api, cl, new CcBigCardCorner.LogSink() {
                    @Override
                    public void log(int priority, String tag, String msg) {
                        use.log(priority, tag, msg);
                    }
                });
                // ══════════════════════════════════════════════════════
                // 2026-12-10 停用 CcConnectTileSize
                // ══════════════════════════════════════════════════════
                //  用户说明：连接区那几个圆是**主题包的 PNG 素材**。
                //  这个类把连接卡内部的 4 个磁贴从 46dp 强行拉到 56dp，
                //  容器一放大，主题 PNG 的绘制区域跟着变，
                //  而素材本身是按 46dp 设计的 → 圆的边缘被裁、
                //  图标在圆里显得偏移/缩小。
                //  实测表现：WiFi 大圆空的、蓝牙只剩小图标、
                //  数据被压成两根竖条。
                //
                //  主题素材不归模块管，**停用**，让主题按自己的尺寸画。
                // ══════════════════════════════════════════════════════
                // CcConnectTileSize.install(api, cl, new CcBigCardCorner.LogSink() {
                //     @Override
                //     public void log(int priority, String tag, String msg) {
                //         use.log(priority, tag, msg);
                //     }
                // });
                CcCellPadding.install(api, cl, new CcBigCardCorner.LogSink() {
                    @Override
                    public void log(int priority, String tag, String msg) {
                        use.log(priority, tag, msg);
                    }
                });
                CcCellProbe.install(api, cl, new CcBigCardCorner.LogSink() {
                    @Override
                    public void log(int priority, String tag, String msg) {
                        use.log(priority, tag, msg);
                    }
                });
                CcSliderSize.install(api, cl, new CcBigCardCorner.LogSink() {
                    @Override
                    public void log(int priority, String tag, String msg) {
                        use.log(priority, tag, msg);
                    }
                });
                CcSliderProbe.install(api, cl, new CcBigCardCorner.LogSink() {
                    @Override
                    public void log(int priority, String tag, String msg) {
                        use.log(priority, tag, msg);
                    }
                });
                // 2026-12-12 滑条底边与睡眠胶囊齐平（+16px，scaleY 实现）
                CcSliderBottomAlign.install(api, cl, new CcBigCardCorner.LogSink() {
                    @Override
                    public void log(int priority, String tag, String msg) {
                        use.log(priority, tag, msg);
                    }
                });
                // ══════════════════════════════════════════════════════
                // 2026-12-10 停用 CcIconScale
                // ══════════════════════════════════════════════════════
                //  用户说明：连接区那几个圆是**主题包的 PNG 素材**。
                //  CcIconScale 把图标容器从原生 0.82 收窄到 iOS 的 0.50，
                //  等于拿主题素材去凑比例 —— 圆的素材被裁掉一截，
                //  于是：WiFi 大圆看起来空的、蓝牙只剩一个小图标、
                //  数据被压成两根竖条。
                //
                //  主题素材不归模块管。**停用**，让主题按自己的比例画。
                //  想恢复 iOS 比例时，先把主题素材设计成留白充足的形状。
                // ══════════════════════════════════════════════════════
                // CcIconScale.install(api, cl, new CcBigCardCorner.LogSink() {
                //     @Override
                //     public void log(int priority, String tag, String msg) {
                //         use.log(priority, tag, msg);
                //     }
                // });
                CcTileStyleProbe.install(api, cl, new CcBigCardCorner.LogSink() {
                    @Override
                    public void log(int priority, String tag, String msg) {
                        use.log(priority, tag, msg);
                    }
                });
                CcGridTuner.install(api, cl, new CcBigCardCorner.LogSink() {
                    @Override
                    public void log(int priority, String tag, String msg) {
                        use.log(priority, tag, msg);
                    }
                });
            }
        } catch (Throwable t) {
            use.log(Log.WARN, TAG, "CcGridTuner install failed: " + t);
        }
        // 阶段①②③ iOS 自绘 hook 独立开关：
        // ⚠ 2026-12-03 对照实验结论：三 hook 全禁用时 CC 恢复全原生（用户确认）→ 空白是它们造成的。
        //   标准磁贴网格开磁贴 hook 时正常（图标都对），故磁贴 hook 无辜；
        //   滑条/媒体 hook hook 的正是特殊 widget 走的 setupContainer/set4x2MixWidget，
        //   把原生设 INVISIBLE 换自绘但自绘未显示 → 盖空白。故先只开磁贴、禁滑条/媒体。
        final boolean TILE_HOOK_ENABLED = true;    // 始终调用 install：内部区分「排版 hook(装)」与「自绘 overlay(停)」
        final boolean SLIDER_HOOK_ENABLED = false; // 亮度/音量滑条（暂禁：盖空白特殊widget）
        final boolean MEDIA_HOOK_ENABLED = false;  // 媒体卡（暂禁：盖空白特殊widget）
        // 阶段① iOS 风格磁贴网格：hook addContentView 把原生磁贴换成自绘 CcIosTileCardView
        // （保留原生磁贴模型+交互，只换渲染外壳；原生隐藏非双渲染，符合"作用在原生控制中心"）
        if (TILE_HOOK_ENABLED) {
            try {
                XposedInterface api = sXposed;
                if (api != null) {
                    CcIosTileHook.install(api, cl, new CcIosTileHook.LogSink() {
                        @Override
                        public void log(int priority, String tag, String msg) {
                            use.log(priority, tag, msg);
                        }
                    });
                }
            } catch (Throwable t) {
                use.log(Log.WARN, TAG, "CcIosTileHook install failed: " + t);
            }
        }
        if (SLIDER_HOOK_ENABLED) {
            // 阶段③ iOS 风格亮度/音量滑条：hook EditableBridgeContainer.setupContainer 换自绘 CcIosSliderView
            try {
                XposedInterface api = sXposed;
                if (api != null) {
                    CcIosSliderHook.install(api, cl, new CcIosSliderHook.LogSink() {
                        @Override
                        public void log(int priority, String tag, String msg) {
                            use.log(priority, tag, msg);
                        }
                    });
                }
            } catch (Throwable t) {
                use.log(Log.WARN, TAG, "CcIosSliderHook install failed: " + t);
            }
        }
        if (MEDIA_HOOK_ENABLED) {
            // 阶段② iOS 风格媒体播放卡：hook VivoQs4x2MixWidgetController.set4x2MixWidget 换自绘 CcIosMediaCardView
            // （数据用标准 MediaSessionManager，独立于跨进程 musicwidgetmix AIDL）
            try {
                XposedInterface api = sXposed;
                if (api != null) {
                    CcIosMediaHook.install(api, cl, new CcIosMediaHook.LogSink() {
                        @Override
                        public void log(int priority, String tag, String msg) {
                            use.log(priority, tag, msg);
                        }
                    });
                }
            } catch (Throwable t) {
                use.log(Log.WARN, TAG, "CcIosMediaHook install failed: " + t);
            }
        }

        // ══════════════════════════════════════════════════════════════
        // 2026-12-12 媒体卡「内部排版」改造
        // ══════════════════════════════════════════════════════════════
        //  🔴 必须放在 MEDIA_HOOK_ENABLED 之外！
        //  那个开关是编译期常量 false，R8 会把 if 内的代码整块消除，
        //  连带着把 CcMediaLayout 判定为不可达一并裁掉
        //  （这也是 CcIosMediaHook 自绘卡从未上屏的真正原因）。
        //  本功能只调整原生卡的内部 LayoutParams，不替换整张卡。
        try {
            XposedInterface api = sXposed;
            if (api != null) {
                CcMediaLayout.install(api, cl, new CcBigCardCorner.LogSink() {
                    @Override
                    public void log(int priority, String tag, String msg) {
                        use.log(priority, tag, msg);
                    }
                });
            }
        } catch (Throwable t) {
            use.log(Log.WARN, TAG, "CcMediaLayout install failed: " + t);
        }
    }

    private static boolean canLoad(ClassLoader cl, String name) {
        try {
            Class.forName(name, false, cl);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static Object getField(Object o, String name) {
        if (o == null) return null;
        Class<?> c = o.getClass();
        while (c != null) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(o);
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            } catch (Throwable t) {
                return null;
            }
        }
        return null;
    }
}
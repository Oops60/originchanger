package com.android.originchanger;

import android.graphics.Canvas;
import android.util.Log;


import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;

/**
 * 镂空电量数字模块（现代 Xposed API / libxposed 102）
 *
 * 入口注册：META-INF/xposed/java_init.list
 * 作用域：  META-INF/xposed/scope.list
 *
 * 原理：
 *   拦截 vivo 电池视图的 onDraw，接管绘制，直接画自定义 101 帧素材
 *   （数字已镂空在素材里，按 1% 精确取帧，不会与系统数字重叠）。
 */
public class OriginChangerModule extends XposedModule {

    private static final String TAG = "OriginChanger";
    private static final String PKG_SYSUI = "com.android.systemui";

    private static final String CLS_HOR = "com.vivo.systemui.battery.VivoHorBatteryIconView";
    private static final String CLS_VER = "com.vivo.systemui.battery.VivoVerBatteryIconView";
    private static final String CLS_CIR = "com.vivo.systemui.battery.VivoCirBatteryIconView";

    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        log(Log.INFO, TAG, "onModuleLoaded: systemServer=" + param.isSystemServer()
                + " process=" + param.getProcessName());
        // 注入成功的证据：只要框架把模块加载进任意进程就留标记（与包名/hook 成败无关）。
        // APK 里的自愈工具靠它的 mtime 判断修复是否奏效；失败也不影响绘制。
        try {
            Health.markLoaded(param.getProcessName());
        } catch (Throwable ignored) {
        }
    }

    /** 已成功安装 hook 的进程，避免 onPackageReady 重复触发时重复 hook */
    private static final java.util.Set<String> INSTALLED =
            java.util.Collections.synchronizedSet(new java.util.HashSet<String>());

    /** 桌面（常驻栏圆角）。 */
    private static final String PKG_LAUNCHER = "com.bbk.launcher2";

    /** 媒体区二级页面（MusicCard 大卡片）。 */
    private static final String PKG_MUSIC = "com.vivo.musicwidgetmix";

    @Override
    public void onPackageReady(PackageReadyParam param) {
        String pkg = param.getPackageName();
        // 无条件记一条，确认 onPackageReady 到底被哪些进程调用
        try {
            java.io.FileOutputStream fo = new java.io.FileOutputStream(
                    new java.io.File("/sdcard/bh_pkgready.txt"), true);
            fo.write((pkg + "\n").getBytes());
            fo.close();
        } catch (Throwable ignored) {
        }
        // 桌面：只装常驻栏圆角 hook，与 SystemUI 那套完全独立
        if (PKG_LAUNCHER.equals(pkg)) {
            try {
                DockCornerRadius.install(this, param.getClassLoader());
            } catch (Throwable t) {
                Safety.fail("launcher-ready", t);
            }
            return;
        }
        if (!PKG_SYSUI.equals(pkg)) {
            // 媒体区二级页面：独立进程，只装 CcMusicPanelHook
            if (PKG_MUSIC.equals(pkg)) {
                String mkey = "music:" + android.os.Process.myPid();
                synchronized (INSTALLED) {
                    if (INSTALLED.contains(mkey)) return;
                    INSTALLED.add(mkey);
                }
                try {
                    CcMusicPanelHook.install(this, param.getClassLoader());
                } catch (Throwable t) {
                    Safety.fail("music-ready", t);
                }
            }
            return;
        }

        // 整个安装过程都包在 try 里：任何一步异常都不能外泄到框架，
        // 否则框架可能判定模块加载失败，或者让 SystemUI 在启动阶段反复崩溃。
        try {
            installHooks(param);
        } catch (Throwable t) {
            Safety.fail("package-ready", t);
        }
    }

    private void installHooks(PackageReadyParam param) {
        // 装载守卫：检测「连续快速重启」（SystemUI 起来几秒就死、再起再死）。
        // 判定崩溃循环时本次不接管，只画系统原图标——宁可「暂时不好看」，
        // 也不能让手机陷在崩溃循环里（用户表现为黑屏 + 长按电源键没反应）。
        // 正常部署/重启间隔是分钟级，不会触发；调试可用 originchanger.debug 旁路。
        if (!Guard.allow()) {
            log(Log.ERROR, TAG, "guard disarmed this load: SystemUI crash loop suspected,"
                    + " using system default rendering. 删除 originchanger.guard-tripped"
                    + " 并确认稳定后会自动恢复；调试可 touch originchanger.debug 旁路。");
            return;
        }

        ClassLoader cl = param.getClassLoader();

        // onPackageReady 可能对同一进程触发多次（第二次的 ClassLoader 不含目标类），
        // 用 ClassLoader 身份去重，避免重复 hook 与刷屏警告。
        String key = System.identityHashCode(cl) + ":" + android.os.Process.myPid();
        synchronized (INSTALLED) {
            if (INSTALLED.contains(key)) return;
            // 先探测目标类是否可加载，不可加载说明不是我们要的那个 ClassLoader
            if (!canLoad(cl, CLS_HOR)) {
                log(Log.WARN, TAG, "skip ClassLoader without target classes");
                return;
            }
            INSTALLED.add(key);
        }

        log(Log.INFO, TAG, "onPackageReady: " + param.getPackageName());

        // ── 调试广播：远程触发二级菜单 / 玻璃验证（2026-12-08）─────────
        //   目的：adb 的 input swipe 合成事件不满足长按判定，
        //   无法触发 br_container 的 onLongClickListener。
        //   这里在 SystemUI 进程内注册一个 receiver，用 am broadcast 直接调。
        //   ⚠ 仅供调试，正式版可移除。
        try {
            // ActivityThread 不在公开 SDK：走反射拿当前 Application
            android.content.Context sysCtx = null;
            try {
                Class<?> at = Class.forName("android.app.ActivityThread");
                java.lang.reflect.Method cm = at.getMethod("currentApplication");
                Object app = cm.invoke(null);
                if (app instanceof android.content.Context) {
                    sysCtx = (android.content.Context) app;
                }
                CcGroupExpand.debugMarkStatic("dbg-at-" + (sysCtx != null ? "ok" : "null"));
            } catch (Throwable t) {
                CcGroupExpand.debugMarkStatic("dbg-at-fail-" + t.getClass().getSimpleName());
            }
            // 兜底：currentApplication 为 null 时，延迟到第一次 installMiniCluster
            //   拿到 br_container 的 Context 后再注册
            if (sysCtx == null) {
                CcGroupExpand.sPendingDebugRx = true;
                CcGroupExpand.debugMarkStatic("dbg-rx-deferred");
            }
            if (sysCtx != null) {
                final android.content.BroadcastReceiver rx =
                        new android.content.BroadcastReceiver() {
                            @Override
                            public void onReceive(android.content.Context c,
                                                  android.content.Intent i) {
                                try {
                                    String cmd = i.getStringExtra("cmd");
                                    CcGroupExpand.debugMarkStatic(
                                            "dbg-rx-" + cmd);
                                    if ("open".equals(cmd)) {
                                        CcGroupExpand.debugOpenHub();
                                    } else if ("close".equals(cmd)) {
                                        MiniHub.close();
                                    } else if ("glassprobe".equals(cmd)) {
                                        MiniHub.probeGlassApi();
                                    }
                                } catch (Throwable t) {
                                    CcGroupExpand.debugMarkStatic(
                                            "dbg-rx-fail-" + t.getClass().getSimpleName());
                                }
                            }
                        };
                android.content.IntentFilter f = new android.content.IntentFilter(
                        "com.android.originchanger.DEBUG");
                sysCtx.registerReceiver(rx, f, android.content.Context.RECEIVER_EXPORTED);
                CcGroupExpand.debugMarkStatic("dbg-rx-registered");
            }
        } catch (Throwable t) {
            CcGroupExpand.debugMarkStatic("dbg-rx-regfail-"
                    + t.getClass().getSimpleName());
        }

        try {
            // PrivacyClipFix disabled: hooking Canvas.clipRect / View.draw froze SystemUI
            
        } catch (Throwable t) {
            Safety.fail("privacy-clipfix", t);
        }

        // 0) 媒体卡片控制按钮图标（集成自 qscard）
        //    目标 ImageButton 属于 com.vivo.musicmixcard 插件，hook 框架类
        //    ImageView 即可，不依赖插件 ClassLoader，直接装。
        try {
            MediaCardStyler.install(this, new MediaCardStyler.LogSink() {
                @Override
                public void log(int priority, String tag, String msg) {
                    OriginChangerModule.this.log(priority, tag, msg);
                }
            });
        } catch (Throwable t) {
            Safety.fail("media-card", t);
        }

        // 1) 电池镂空数字
        hookBatteryView(cl, CLS_HOR);
        hookBatteryView(cl, CLS_VER);
        hookBatteryView(cl, CLS_CIR);

        // 2) 控制中心充电态修复
        try {
            hookQsBatteryRefresh(cl);
        } catch (Throwable t) {
            Safety.fail("qs-battery", t);
        }

        // 2.5) 控制中心网络卡片：去横线 + 扩展为四宫格
        //      目标类在 vivo 插件（com.vivo.systemuiplugin）里，
        //      插件与 SystemUI 同进程，但用自己的 ClassLoader 加载。
        try {
            installQsNetworkCard(cl);
        } catch (Throwable t) {
            Safety.fail("qs-network-card", t);
        }

        // 2.6) P0-1 面板玻璃：窗口级 NPU 材质入口（SystemUI 主 dex，直接装）
        try {
            QsGlassStyler.installPanelGlass(this, cl, new QsGlassStyler.LogSink() {
                @Override
                public void log(int priority, String tag, String msg) {
                    OriginChangerModule.this.log(priority, tag, msg);
                }
            });
        } catch (Throwable t) {
            Safety.fail("panel-glass", t);
        }

        // 2.7) vivo 互传控制器捕获（2026-12-08）
        //   直接调 IVivoShareBasicService 会被 SELinux / Binder 权限拒绝，
        //   改 hook 系统自己的 VivoShareController，复用它已绑好的服务。
        try {
            // ⚠ 互传 hook 已永久禁用（调用会导致软重启），见 CcGroupExpand
        } catch (Throwable t) {
            Safety.fail("vivoshare-hook", t);
        }

        // 3) 信号图标定制（集成自「有5G无箭头」，已适配 OS7 三参数签名）
        try {
            SignalStyler.install(this, cl, new SignalStyler.LogSink() {
                @Override
                public void log(int priority, String tag, String msg) {
                    OriginChangerModule.this.log(priority, tag, msg);
                }
            });
        } catch (Throwable t) {
            Safety.fail("signal-install", t);
        }

        // 3b) 原生堆叠信号（双卡）自绘：只换两个 row 的 drawable，槽位/宽度不变
        try {
            StackedSignalStyler.install(this, cl, new SignalStyler.LogSink() {
                @Override
                public void log(int priority, String tag, String msg) {
                    OriginChangerModule.this.log(priority, tag, msg);
                }
            });
        } catch (Throwable t) {
            Safety.fail("stacked-signal-install", t);
        }

        // 3c) 网络类型标签（5G/5GA...）矢量绘制 + 居中定位
        try {
            NetworkLabelStyler.install(this, cl, new SignalStyler.LogSink() {
                @Override
                public void log(int priority, String tag, String msg) {
                    OriginChangerModule.this.log(priority, tag, msg);
                }
            });
        } catch (Throwable t) {
            Safety.fail("netlabel-install", t);
        }

        // 4) 状态栏两侧内容向内收（iOS 风格），与下拉头部共用同一 inset 源防错位
        try {
            StatusBarInsets.install(this, cl, new SignalStyler.LogSink() {
                @Override
                public void log(int priority, String tag, String msg) {
                    OriginChangerModule.this.log(priority, tag, msg);
                }
            });
        } catch (Throwable t) {
            Safety.fail("statusbar-insets", t);
        }

        // 5) 隐藏状态栏实时网速，控制中心（QS）那份保留
        try {
            SpeedHider.install(this, cl, new SignalStyler.LogSink() {
                @Override
                public void log(int priority, String tag, String msg) {
                    OriginChangerModule.this.log(priority, tag, msg);
                }
            });
        } catch (Throwable t) {
            Safety.fail("speed-hider", t);
        }

        // 6) 信号 / WiFi / 电池 三者间距 —— ⛔ 永久禁用（2026-11-13 二次实证）
        //
        // 2026-11-10 (v18.1)：禁用后信号/wifi 立刻回位 → 头号嫌疑。
        // 2026-11-13 (v20)：修掉 fallback 累加 bug 后重新启用，
        //   实机结果 **信号+wifi 再次被推出屏幕，右侧只剩电池** —— 
        //   即使 mIconSpacing 恒定（12+6px 不膨胀），依然复现。
        //   证明根因不是「累加」，而是 hook StatusIconContainer.onMeasure
        //   改 mIconSpacing 这个动作本身：vivo 的 calculateIconTranslations()
        //   在总宽变化时会重排/裁剪，一旦我们插手，右簇就被推出可视区。
        //
        // 结论：⛔ 不要再用 IconSpacing 改间距（任何幅度、任何修法）。
        //   需要视觉间距 → 用 StackedBarsDrawable 的 BARS_DX 在 drawable
        //   内部平移信号条（完全不碰 vivo 布局，已验证 16px→24px 稳定）。
        /*
        try {
            IconSpacing.install(this, cl, new SignalStyler.LogSink() {
                @Override
                public void log(int priority, String tag, String msg) {
                    OriginChangerModule.this.log(priority, tag, msg);
                }
            });
        } catch (Throwable t) {
            Safety.fail("icon-spacing", t);
        }
        */
    }

    private static boolean canLoad(ClassLoader cl, String name) {
        try {
            Class.forName(name, false, cl);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 安装控制中心网络卡片的 hook。
     *
     * 目标类在 vivo 插件 com.vivo.systemuiplugin 里，插件与 SystemUI 同进程，
     * 但由插件自己的 ClassLoader 加载。因此不能直接用 param.getClassLoader()，
     * 需要在 SystemUI 的 ClassLoader 体系里找到能加载该类的那个。
     */
    private void installQsNetworkCard(ClassLoader sysuiCl) {
        QsNetworkCardStyler.LogSink sink = new QsNetworkCardStyler.LogSink() {
            @Override
            public void log(int priority, String tag, String msg) {
                OriginChangerModule.this.log(priority, tag, msg);
            }
        };

        // 先把 XposedInterface 存进去，供插件加载后延迟安装用
        QsNetworkCardStyler.install(this, sysuiCl, sink);

        // 插件可能已加载，也可能稍后加载：两条路都试
        ClassLoader pluginCl = findPluginClassLoader(sysuiCl);
        if (pluginCl != null) {
            log(Log.INFO, TAG, "plugin ClassLoader found directly");
            // 保存 XposedInterface，供 DetailGuard / 延迟安装使用
            CcGroupExpand.sXposedForHook = this;
            DetailGuard.install(this, pluginCl);
            // 只读诊断：磁贴尺寸链路（不改变任何行为）
            TileSizeDiag.install(this, pluginCl);
            // 让 nomBgWidth 始终等于卡片尺寸（否则系统会把它改成 249）
            TileBgSizeFix.install(this, pluginCl);
            // 只读探测：插件类继承方案的可行性（写 /sdcard/plugin_extend.txt）
            try {
                PluginExtendProbe.probe(pluginCl,
                        OriginChangerModule.class.getClassLoader());
            } catch (Throwable ignored) {
            }
            QsNetworkCardStyler.install(this, pluginCl, sink);
            // 四宫格扩展（集成自 qscard）：也在插件 ClassLoader 上装
            installGrid4(this, pluginCl, sink);
            // P0-2 磁贴玻璃卡片：同样直接装（插件已加载是最常见路径，
            // 不能只依赖 PluginLoaderProbe 的「插件后加载」回调）
            installTileGlassOn(this, pluginCl);
            // 原生级重构可行性探测（只读）：dump TileLayoutConfig 真实结构
            try {
                TileModelProbe.install(this, pluginCl, new TileModelProbe.LogSink() {
                    @Override
                    public void log(int priority, String tag, String msg) {
                        OriginChangerModule.this.log(priority, tag, msg);
                    }
                });
            } catch (Throwable t) {
                log(Log.WARN, TAG, "tile model probe fail: " + t);
            }
            return;
        }

        // 还没加载 → 挂探测器，等 PluginInstance.loadPlugin 触发
        log(Log.INFO, TAG, "plugin not loaded yet, installing loader probe");
        PluginLoaderProbe.install(this, sysuiCl, sink);
    }

    /** 在插件 ClassLoader 上安装磁贴玻璃卡片（P0-2），失败仅日志 */
    private void installTileGlassOn(XposedModule module, ClassLoader pluginCl) {
        try {
            QsGlassStyler.installTileGlass(module, pluginCl,
                    new QsGlassStyler.LogSink() {
                        @Override
                        public void log(int priority, String tag, String msg) {
                            OriginChangerModule.this.log(priority, tag, msg);
                        }
                    });
        } catch (Throwable t) {
            log(Log.WARN, TAG, "tile glass direct install failed: " + t);
        }
    }

    /** 安装四宫格扩展（Grid4，集成自 qscard） */
    private void installGrid4(XposedModule module, ClassLoader pluginCl,
                              final QsNetworkCardStyler.LogSink sink) {
        try {
            // ══════════════════════════════════════════════════════════
            // 2026-12-10 排查用：暂时停用 Grid4（二分定位）
            // ══════════════════════════════════════════════════════════
            //  模块开着时连接区主题 PNG 图标被弄坏，关掉模块就正常。
            //  Grid4 是改图标相关内容最多的类，先单独关它。
            // ══════════════════════════════════════════════════════════
            // 2026-12-10：Grid4 拆分后恢复安装（只保留蓝牙添加）
            Grid4.install(module, pluginCl, new Grid4.Log() {
                @Override
                public void i(String tag, String msg) {
                    sink.log(Log.INFO, tag, msg);
                }

                @Override
                public void w(String tag, String msg) {
                    sink.log(Log.WARN, tag, msg);
                }
            });
            log(Log.INFO, TAG, "Grid4 installed (split mode)");
        } catch (Throwable t) {
            log(Log.WARN, TAG, "Grid4 install failed: " + t);
        }
    }

    /**
     * 找到能加载 vivo 插件类的 ClassLoader。
     * 优先用 SystemUI 的（部分构建会合并），不行再沿父/子链找。
     */
    private static ClassLoader findPluginClassLoader(ClassLoader sysuiCl) {
        final String probe =
                "com.vivo.systemuiplugin.systemui.qs.tileimpl.os7.VivoSuperQSConnectGroupTileViewImpl";

        if (canLoad(sysuiCl, probe)) return sysuiCl;

        // 遍历线程上下文 ClassLoader（插件常挂在这里）
        try {
            ClassLoader ctx = Thread.currentThread().getContextClassLoader();
            if (ctx != null && ctx != sysuiCl && canLoad(ctx, probe)) return ctx;
        } catch (Throwable ignored) {}

        // 沿父链找
        try {
            ClassLoader p = sysuiCl.getParent();
            while (p != null) {
                if (canLoad(p, probe)) return p;
                p = p.getParent();
            }
        } catch (Throwable ignored) {}

        return null;
    }

    /**
     * 在控制中心强制刷新电池视图前，把充电状态字段纠正为真实值。
     */
    private void hookQsBatteryRefresh(ClassLoader cl) {
        try {
            Class<?> cls = Class.forName("com.vivo.systemui.qs.BaseQsStatusContainer", false, cl);
            Method m = cls.getDeclaredMethod("forceUpdateBatteryView");

            hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    try {
                        Object container = chain.getThisObject();
                        BatteryRenderer.syncChargingState(container);
                    } catch (Throwable t) {
                        log(Log.ERROR, TAG, "sync QS battery failed", t);
                    }
                    return chain.proceed();
                }
            });
            log(Log.INFO, TAG, "hooked BaseQsStatusContainer.forceUpdateBatteryView");
        } catch (Throwable t) {
            log(Log.WARN, TAG, "hook QS skip: " + t);
        }
    }

    private void hookBatteryView(ClassLoader cl, String className) {
        try {
            Class<?> clz = Class.forName(className, false, cl);
            Method onDraw = clz.getDeclaredMethod("onDraw", Canvas.class);

            hook(onDraw).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object thisObj = chain.getThisObject();
                    Object canvasArg = chain.getArg(0);

                    // 只在桌面/锁屏状态栏接管绘制（含直充/全速/闪充等快充态）。
                    // 控制中心(QS/SPLIT_QS)等场景保留系统原绘制，
                    // 让主题包里的"外显"电池生效（内显素材不适合那里）。
                    if (!BatteryRenderer.shouldTakeOver(thisObj)) {
                        return chain.proceed();
                    }

                    try {
                        if (thisObj != null && canvasArg instanceof Canvas
                                && BatteryRenderer.render(thisObj, (Canvas) canvasArg)) {
                            // 已接管：返回 null 表示不执行原方法
                            //（原方法会画实心数字，导致与我们素材里的镂空数字重叠）
                            return null;
                        }
                    } catch (Throwable t) {
                        Safety.fail("battery-draw", t);
                    }
                    // 素材缺失等异常情况：回退系统原绘制，别让状态栏空一块
                    return chain.proceed();
                }
            });

            log(Log.INFO, TAG, "hooked " + className);
        } catch (Throwable t) {
            log(Log.WARN, TAG, "hook skip " + className + ": " + t);
        }
    }
}

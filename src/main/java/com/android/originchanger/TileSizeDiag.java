package com.android.originchanger;

import android.view.View;

import io.github.libxposed.api.XposedInterface;

import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 磁贴尺寸链路诊断（2026-12-09）—— 纯观察，不改变任何行为。
 *
 * ══════════════════════════════════════════════════════════════
 * 要回答的问题
 * ══════════════════════════════════════════════════════════════
 *  实测 dump 显示 iconFrame 的 LayoutParams 是 0x0，
 *  但静态分析认为这条链应该走通：
 *
 *      refreshAllState()
 *        → handleUpdateBgShapeState()  bgWidth = TileSizeEnum.getBgWidthPx()
 *        → onStateChanged → tileView.onStateChanged()
 *        → handleStateChanged() → copyFromState()  return |= 2
 *        → if ((changed & 2) != 0) updateBgSize()  iconFrame.LP = (w, h)
 *
 *  两种可能：
 *    A. updateBgSize() 从没被调用
 *    B. 被调用了，但读到的 mBgWidth / mBgHeight 是 0
 *
 *  静态分析无法区分，必须实测。
 *
 * ══════════════════════════════════════════════════════════════
 * 怎么做
 * ══════════════════════════════════════════════════════════════
 *  只 hook 两个方法，**只读、只记数、只写文件**：
 *    1. VivoBaseQSTileViewImpl.updateBgSize()
 *         - 调用了多少次
 *         - 调用时 params.mQSTileBgShapeParams.mBgWidth / mBgHeight
 *         - 调用前后 iconFrame 的 LayoutParams 宽高
 *    2. AbstractQSTileViewParams.copyFromState(QSTile.State)
 *         - 返回值（看 bit2 有没有置位）
 *         - 该 state 的 bgShapeState.bgWidth / bgHeight
 *
 *  两个 hook 都 proceed() 原样放行，返回原值，**不改任何字段**。
 * ══════════════════════════════════════════════════════════════
 */
final class TileSizeDiag {

    private static final String CLS_BASE_VIEW =
            "com.vivo.systemuiplugin.systemui.qs.tileimpl.os7.VivoBaseQSTileViewImpl";
    private static final String CLS_PARAMS =
            "com.vivo.systemuiplugin.systemui.qs.tileimpl.AbstractQSTileViewParams";

    private static final AtomicInteger sUpdateBgSizeCalls = new AtomicInteger();
    private static final AtomicInteger sCopyFromStateCalls = new AtomicInteger();

    private static volatile boolean sInstalled;

    /** 累积日志，最后一次性写盘（避免频繁 IO 影响主线程）。 */
    private static final StringBuilder sLog = new StringBuilder();

    private TileSizeDiag() {
    }

    private static void mark(String n) {
        try {
            CcGroupExpand.debugMarkStatic(n);
        } catch (Throwable ignored) {
        }
    }

    private static synchronized void append(String line) {
        if (sLog.length() > 12000) return;      // 防止无限增长
        sLog.append(line).append('\n');
    }

    /** 把累积日志写盘（在 hub 关闭或填完后调用）。 */
    static void flush() {
        String s;
        synchronized (TileSizeDiag.class) {
            s = "=== updateBgSizeCalls=" + sUpdateBgSizeCalls.get()
                    + " copyFromStateCalls=" + sCopyFromStateCalls.get() + " ===\n"
                    + sLog;
        }
        try {
            CcGroupExpand.writeFileStatic("/sdcard/tile_size_diag.txt", s);
        } catch (Throwable ignored) {
        }
        mark("tilesizediag-flushed");
    }

    static void install(final XposedInterface xposed, ClassLoader cl) {
        // 入口即写标记，确保能区分「没被调用」和「调用后失败」
        mark("tilesizediag-enter");
        if (sInstalled) {
            mark("tilesizediag-already");
            return;
        }
        try {
            // ── 1. updateBgSize（无参无返回） ──────────────────────
            Class<?> baseView = Class.forName(CLS_BASE_VIEW, false, cl);
            Method updateBgSize = null;
            for (Method m : baseView.getMethods()) {
                if (m.getName().equals("updateBgSize") && m.getParameterCount() == 0) {
                    updateBgSize = m;
                    break;
                }
            }
            if (updateBgSize != null) {
                xposed.hook(updateBgSize).intercept(new XposedInterface.Hooker() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        int n = sUpdateBgSizeCalls.incrementAndGet();
                        String info = "";
                        try {
                            Object self = chain.getThisObject();
                            Object params = field(self, "params");
                            Object shape = field(params, "mQSTileBgShapeParams");
                            Object iconFrame = field(self, "iconFrame");
                            int bw = shape == null ? -1 : intField(shape, "mBgWidth");
                            int bh = shape == null ? -1 : intField(shape, "mBgHeight");
                            String before = "";
                            if (iconFrame instanceof View) {
                                View f = (View) iconFrame;
                                android.view.ViewGroup.LayoutParams lp =
                                        f.getLayoutParams();
                                before = lp == null ? "null"
                                        : (lp.width + "x" + lp.height);
                            }
                            info = " spec=" + field(params, "mSpec")
                                    + " shape=" + bw + "x" + bh
                                    + " iconFrameLP_before=" + before;
                        } catch (Throwable t) {
                            info = " err=" + t;
                        }
                        Object r = chain.proceed();
                        try {
                            Object self = chain.getThisObject();
                            Object iconFrame = field(self, "iconFrame");
                            if (iconFrame instanceof View) {
                                View f = (View) iconFrame;
                                android.view.ViewGroup.LayoutParams lp =
                                        f.getLayoutParams();
                                info += " after=" + (lp == null ? "null"
                                        : (lp.width + "x" + lp.height));
                            }
                        } catch (Throwable ignored) {
                        }
                        append("#updateBgSize[" + n + "]" + info);
                        return r;
                    }
                });
            } else {
                mark("tilesizediag-no-updateBgSize");
            }

            // ── 2. copyFromState（返回 int） ──────────────────────
            Class<?> paramsCls = Class.forName(CLS_PARAMS, false, cl);
            Method copyFromState = null;
            for (Method m : paramsCls.getDeclaredMethods()) {
                if (!m.getName().equals("copyFromState")) continue;
                if (m.getParameterCount() != 1) continue;
                copyFromState = m;
                break;
            }
            if (copyFromState != null) {
                copyFromState.setAccessible(true);
                xposed.hook(copyFromState).intercept(new XposedInterface.Hooker() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        int n = sCopyFromStateCalls.incrementAndGet();
                        String info = "";
                        try {
                            Object self = chain.getThisObject();
                            String spec = String.valueOf(field(self, "mSpec"));
                            Object state = chain.getArg(0);
                            int bw = -1, bh = -1;
                            try {
                                Object tvs = field(state, "tileViewState");
                                Object shape = field(tvs, "bgShapeState");
                                if (shape != null) {
                                    bw = intField(shape, "bgWidth");
                                    bh = intField(shape, "bgHeight");
                                } else {
                                    bw = -2;
                                }
                            } catch (Throwable ignored) {
                            }
                            info = " spec=" + spec
                                    + " state.bgShape=" + bw + "x" + bh;
                        } catch (Throwable t) {
                            info = " err=" + t;
                        }
                        Object r = chain.proceed();
                        append("#copyFromState[" + n + "]" + info
                                + " ret=" + r
                                + " bit2=" + (((r instanceof Integer)
                                        && (((Integer) r) & 2) != 0) ? "Y" : "N"));
                        return r;
                    }
                });
            } else {
                mark("tilesizediag-no-copyFromState");
            }

            sInstalled = true;
            mark("tilesizediag-installed");
        } catch (Throwable t) {
            mark("tilesizediag-fail-" + t.getClass().getSimpleName());
        }
    }

    private static Object field(Object o, String name) {
        if (o == null) return null;
        Class<?> c = o.getClass();
        while (c != null) {
            try {
                java.lang.reflect.Field f = c.getDeclaredField(name);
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

    private static int intField(Object o, String name) {
        try {
            Object v = field(o, name);
            return v instanceof Integer ? (Integer) v : -1;
        } catch (Throwable t) {
            return -1;
        }
    }
}

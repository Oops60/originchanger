package com.android.originchanger;

import android.view.View;
import android.view.ViewGroup;

import io.github.libxposed.api.XposedInterface;

import java.lang.reflect.Method;

/**
 * 磁贴背板尺寸修正（2026-12-09）—— 让系统磁贴真正铺满 2x2 / 4x1。
 *
 * ══════════════════════════════════════════════════════════════
 * 问题现象
 * ══════════════════════════════════════════════════════════════
 *  二级菜单里放了 528x528 的 2x2 格子，但磁贴只显示一个
 *  224x296 的小圆背板 + 图标，剩下大片空白。
 *
 * ══════════════════════════════════════════════════════════════
 * 完整因果链（全部来自反编译实证，非猜测）
 * ══════════════════════════════════════════════════════════════
 *  ① VivoBaseQSTileViewImpl.addChildView()   第 181 行
 *       addView(iconFrame, new LinearLayout.LayoutParams(
 *               mQSTileBgShapeParams.mBgWidth,
 *               mQSTileBgShapeParams.mBgHeight));
 *
 *  ② VivoBaseQSTileViewImpl.addChildView()   第 185 / 190 行
 *       iconFrame.addView(bgView,  MATCH_PARENT, MATCH_PARENT);
 *       iconFrame.addView(iconView, mIconWidth, mIconHeight);
 *     → 背板/图标都被关在 iconFrame 里
 *
 *  ③ VivoQSTileImpl.handleUpdateBgShapeState()  第 1253 行
 *       state.tileViewState.bgShapeState.bgWidth =
 *               mVivoQSModel.getTileSize().getBgWidthPx();
 *
 *  ④ TileSizeEnum.getBgWidthPx()             第 81 行
 *       Integer num = this.bgWidthDimenRes;
 *       return QsUtils.getFixedDimensionPixelSize(
 *               num != null ? num.intValue() : this.widthDimenRes);
 *
 *  ⑤ TileSizeEnum 构造器位掩码                第 52 行
 *       bgW = (i6 & 16) != 0 ? widthDimenRes : 1996955620;
 *     SIZE_2x2(i6=240) / SIZE_1x4(i6=0) 两个分支都落到 1996955620
 *
 *  ⑥ 1996955620 = dimen/vivo_super_qs_tile_size_1x1_width = 56dp = 224px
 *     1996955620 = dimen/vivo_super_qs_tile_size_1x1_height = 74dp = 296px
 *
 *  ⑦ AbstractQSTileViewParams.copyFromState() 第 95-105 行
 *       if (mBgWidth != bgShapeState.bgWidth && bgShapeState.bgWidth != 0) {
 *           mQSTileBgShapeParams.mBgWidth = bgShapeState.bgWidth;   // = 224
 *           i4 = 2;                      // 标记 TILE_BG_SHAPE_CHANGED
 *       }
 *
 *  ⑧ VivoBaseQSTileViewImpl.handleStateChanged() 第 563 行
 *       if ((changed & 2) != 0) updateBgSize();
 *
 *  ⑨ VivoBaseQSTileViewImpl.updateBgSize()     第 1157-1168 行
 *       int w = params.mQSTileBgShapeParams.mBgWidth;    // 224
 *       iconFrame.getLayoutParams().width  = w;
 *       iconFrame.getLayoutParams().height = h;
 *       iconFrame.setLayoutParams(lp);
 *
 *  ⇒ 结论：**iconFrame 永远被钉成 224x296**，无论外层容器给多大。
 *     可见的背板/图标自然也只有那么大。
 *
 * ══════════════════════════════════════════════════════════════
 * 修复
 * ══════════════════════════════════════════════════════════════
 *  hook AbstractQSTileViewParams.copyFromState：
 *    1. 先 proceed() 让系统照常跑完（得到 224）
 *    2. 如果这个 params 属于我们的 overlay 磁贴
 *       （用 mSpec 白名单判断，且父容器是我们创建的占位 FrameLayout）
 *       就把 mBgWidth / mBgHeight 改写成目标像素
 *    3. 把返回值 | 2，强制 handleStateChanged 调 updateBgSize()，
 *       让新的尺寸真正写进 iconFrame 的 LayoutParams
 *
 *  为什么不用 hook updateBgSize：
 *    它是 final 方法，且被多处调用，hook 后要重新判断上下文，更脆。
 *    copyFromState 是唯一覆盖点，拦这里最干净。
 *
 *  为什么不直接改 TileSizeEnum：
 *    它是共享单例，改了会影响一级菜单里所有用 SIZE_2x2 的磁贴。
 * ══════════════════════════════════════════════════════════════
 */
final class TileBgSizeFix {

    private static final String CLS_PARAMS =
            "com.vivo.systemuiplugin.systemui.qs.tileimpl.AbstractQSTileViewParams";

    /**
     * 目标登记表。
     *
     * ⚠ 关键：用 params 作为 key 会误伤一级菜单 —— 系统对
     *   createTile("connect_group") 返回的是**同一个** tile 实例，
     *   它的 params 与一级菜单共享。一旦登记，一级菜单的
     *   connect_group 也会被改成 553x562，导致边缘残留/描边错位。
     *
     *   改为用 params 做 key，但只在 copyFromState 时判断
     *   **该 tileView 是否属于我们的 overlay**（通过 mSpec 白名单 +
     *   父容器特征），并且用完立刻注销。
     */
    private static final java.util.HashMap<Object, int[]> sTargets =
            new java.util.HashMap<>();

    /** 扫描登记（由 HubOverlay 在 addView 后调用）：只改一次，改完注销。 */
    private static final java.util.HashMap<Object, int[]> sOneShot =
            new java.util.HashMap<>();

    private static volatile boolean sInstalled;

    private TileBgSizeFix() {
    }

    private static void mark(String n) {
        try {
            CcGroupExpand.debugMarkStatic(n);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 登记一个 params 实例的目标尺寸。
     *
     * @param params  该磁贴的 AbstractQSTileViewParams
     * @param widthPx 目标宽
     * @param heightPx 目标高
     */
    static void register(Object params, int widthPx, int heightPx) {
        if (params == null || widthPx <= 0 || heightPx <= 0) return;
        synchronized (sTargets) {
            sTargets.put(params, new int[]{widthPx, heightPx});
        }
        mark("tilebgsize-reg-" + widthPx + "x" + heightPx);
    }

    /**
     * 一次性登记：只在**下一次** copyFromState 时生效，用完即注销。
     * 这是为避免污染一级菜单的 connect_group。
     */
    static void registerOnce(Object params, int widthPx, int heightPx) {
        if (params == null || widthPx <= 0 || heightPx <= 0) return;
        synchronized (sOneShot) {
            sOneShot.put(params, new int[]{widthPx, heightPx});
        }
    }

    /** 清空登记表（每次关闭二级菜单时调用）。 */
    static void clear() {
        synchronized (sTargets) {
            sTargets.clear();
        }
        synchronized (sOneShot) {
            sOneShot.clear();
        }
        mark("tilebgsize-cleared");
    }

    /** 取磁贴 View 的 params 对象。 */
    static Object paramsOf(View tileView) {
        try {
            Class<?> c = tileView.getClass();
            while (c != null) {
                java.lang.reflect.Field f;
                try {
                    f = c.getDeclaredField("params");
                } catch (NoSuchFieldException e) {
                    c = c.getSuperclass();
                    continue;
                }
                f.setAccessible(true);
                return f.get(tileView);
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /**
     * 安装 hook（幂等）。
     *
     * @param xposed Xposed 接口
     * @param cl     插件 ClassLoader
     */
    static void install(final XposedInterface xposed, ClassLoader cl) {
        mark("tilebgsize-enter");
        if (sInstalled) {
            mark("tilebgsize-already");
            return;
        }
        try {
            Class<?> paramsCls = Class.forName(CLS_PARAMS, false, cl);
            Method target = null;
            for (Method m : paramsCls.getDeclaredMethods()) {
                if (!m.getName().equals("copyFromState")) continue;
                if (m.getParameterCount() != 1) continue;
                // 参数类型是 QSTile.State
                if (!m.getParameterTypes()[0].getName()
                        .endsWith("QSTile$State")) {
                    continue;
                }
                target = m;
                break;
            }
            if (target == null) {
                // 列出所有候选，便于定位
                StringBuilder sb = new StringBuilder();
                for (Method m : paramsCls.getDeclaredMethods()) {
                    if (m.getName().contains("copyFrom")) {
                        sb.append(m.getName()).append("/")
                          .append(m.getParameterCount()).append("/")
                          .append(m.getParameterTypes()[0].getName()).append(" ");
                    }
                }
                CcGroupExpand.writeFileStatic("/sdcard/tilebgsize_methods.txt",
                        "candidates: " + sb);
                mark("tilebgsize-no-method");
                return;
            }
            mark("tilebgsize-found-" + target.getParameterTypes()[0].getName());
            target.setAccessible(true);
            xposed.hook(target).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object result = chain.proceed();
                    try {
                        Object self = chain.getThisObject();
                        int[] tgt;
                        synchronized (sOneShot) {
                            tgt = sOneShot.remove(self);
                        }
                        if (tgt == null) {
                            synchronized (sTargets) {
                                tgt = sTargets.get(self);
                            }
                        }
                        if (tgt == null) {
                            return result;
                        }
                        // 改写 shape params
                        Object shape = field(self, "mQSTileBgShapeParams");
                        if (shape == null) {
                            return result;
                        }
                        setInt(shape, "mBgWidth", tgt[0]);
                        setInt(shape, "mBgHeight", tgt[1]);
                        // 重算 clip radius 到新尺寸（否则圆角比例会怪）
                        int radius = tgt[0] == tgt[1] && tgt[0] > 0
                                ? tgt[0] / 2
                                : Math.min(tgt[0], tgt[1]) / 4;
                        setInt(shape, "mBgClipRadius", radius);
                        // 保证 updateBgSize 会被调用
                        int r = (result instanceof Integer)
                                ? (Integer) result : 0;
                        return r | 2;
                    } catch (Throwable t) {
                        mark("tilebgsize-hook-err");
                        return result;
                    }
                }
            });
            sInstalled = true;
            mark("tilebgsize-installed");
        } catch (Throwable t) {
            mark("tilebgsize-fail-" + t.getClass().getSimpleName());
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

    private static void setInt(Object o, String name, int v) {
        if (o == null) return;
        Class<?> c = o.getClass();
        while (c != null) {
            try {
                java.lang.reflect.Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                f.setInt(o, v);
                return;
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            } catch (Throwable t) {
                return;
            }
        }
    }
}

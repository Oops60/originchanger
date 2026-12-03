package com.vivo.batteryhollow;

import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * 控制中心磁贴「合理放大（只放大高度）」：照搬 HyperChanger 的网格方案，
 * 换成 OriginOS 7 载体。
 *
 * HyperChanger 原理（不错位的秘密）：
 *   它不整体缩放、不碰 dimen，而是在系统 updateResources() 之后，反射成套写
 *   MiuiTileLayout 的「mCellHeight（单元高度）+ mCellMarginHorizontal（间距）+
 *   mResourceColumns（列数）+ padding」，再 updateColumns() + requestLayout() +
 *   父容器强制重分发。**磁贴宽度由「可用宽 ÷ 列数」反算**，所以只动高度/间距/列数，
 *   列对齐永远不破。
 *
 * OriginOS 7 载体（反编译实证）：
 *   网格 = FlowLayoutManager（公开字段 cellHeight / columnCount），
 *   挂在 VivoSuperQSContainer.firstLayoutManager 上。
 *   系统在 VivoSuperQSContainer.updateLayoutParams$1$1()V 里读 isLand/isSpsMode、
 *   算出并写入 FlowLayoutManager.cellHeight / columnCount，末尾自带 requestLayout()。
 *
 * 做法（对应 HyperChanger）：after-hook updateLayoutParams$1$1()V —— 系统先按原值
 *   算完 cellHeight，我再把它放大 SCALE 倍。**只放大 cellHeight（高度），不碰宽度、
 *   不碰 columnCount**：宽度仍由「容器宽 ÷ columnCount」算，列对齐不破 → 不错位。
 *   这正是 HyperChanger 只动 mCellHeight 的做法。
 *
 * 上次错位的教训：之前误用 getFixedDimensionPixelSize 整体缩放，连磁贴宽度一起放大
 *   → 超出列宽 → 错位。现在只放大网格单元高度，宽度交给系统按列数算，规避该坑。
 *
 * 安全：全部 chain.proceed()、反射 try/catch、Safety 断路器；非破坏。
 */
final class CcScaleEnlarger {

    private static final String TAG = "CcScale";

    private static final String CLS_CONTAINER =
            "com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.VivoSuperQSContainer";
    private static final String CLS_FLOWLM =
            "com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.view.FlowLayoutManager";

    /** 磁贴高度放大系数。只放大 cellHeight（高度），宽度由列数自动算 → 不错位。 */
    private static final float SCALE = 1.18f;

    interface LogSink {
        void log(int priority, String tag, String msg);
    }

    private CcScaleEnlarger() {}

    static void install(final XposedInterface xposed, final ClassLoader pluginCl,
                        final LogSink sink) {
        // 已停用：照搬 HyperChanger 只放大 FlowLayoutManager.cellHeight 仍错位。
        // 实测 OriginOS 的 cellHeight 不只是高度，它同时决定单元宽度（方形单元），
        // 放大它 → 宽度超列宽 → 错位。两次方案（整体缩放 + 只放大 cellHeight）都错位。
        // 组件放大需更深入理解 FlowLayoutManager 的宽高/间距耦合关系，暂缓。
        sink.log(Log.INFO, TAG, "CcScaleEnlarger DISABLED (cellHeight 放大仍错位，已回滚)");
        return;
    }

    @SuppressWarnings("unused")
    private static void install_disabled(final XposedInterface xposed, final ClassLoader pluginCl,
                        final LogSink sink) {
        if (xposed == null || pluginCl == null) return;
        try {
            final Class<?> container = Class.forName(CLS_CONTAINER, false, pluginCl);
            // 系统算完 cellHeight 的方法（OriginOS 版 updateResources 对应物）
            Method m = container.getDeclaredMethod("updateLayoutParams$1$1");
            xposed.hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object r = chain.proceed();   // 系统先按原值算好 cellHeight
                    try {
                        Object self = chain.getThisObject();
                        if (self != null) {
                            enlargeCellHeight(self);
                        }
                    } catch (Throwable t) {
                        Safety.fail("cc-scale", t);
                    }
                    return r;
                }
            });
            sink.log(Log.INFO, TAG, "CcScaleEnlarger installed: cellHeight*=" + SCALE
                    + " on " + container.getName() + ".updateLayoutParams$1$1");
            mark("installed");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "CcScaleEnlarger install skip: " + t);
        }
    }

    /** 取 container.firstLayoutManager，把它的 cellHeight 放大 SCALE 倍并 requestLayout。 */
    private static void enlargeCellHeight(Object container) {
        Object lm = getField(container, "firstLayoutManager");
        if (lm == null) return;
        Class<?> flowLmCls = lm.getClass();
        // 确认是 FlowLayoutManager（有 cellHeight 公开字段）
        Field cellH = findField(flowLmCls, "cellHeight");
        if (cellH == null) return;
        try {
            cellH.setAccessible(true);
            int orig = cellH.getInt(lm);
            if (orig <= 0) return;
            int scaled = Math.round(orig * SCALE);
            if (scaled > orig) {
                cellH.setInt(lm, scaled);
                mark("cellHeight:" + orig + "->" + scaled);
                // 触发重排（系统原方法末尾已 requestLayout，这里再补一次确保生效）
                try {
                    Method rl = flowLmCls.getMethod("requestLayout");
                    rl.invoke(lm);
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable t) {
            Safety.fail("cc-scale-set", t);
        }
    }

    private static Field findField(Class<?> c, String name) {
        while (c != null) {
            try {
                return c.getDeclaredField(name);
            } catch (Throwable ignored) {
            }
            c = c.getSuperclass();
        }
        return null;
    }

    private static Object getField(Object obj, String name) {
        Field f = findField(obj.getClass(), name);
        if (f == null) return null;
        try {
            f.setAccessible(true);
            return f.get(obj);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void mark(String suffix) {
        try {
            java.io.File dir = new java.io.File(
                    "/data/user_de/0/com.android.systemui/batteryhollow/");
            if (!dir.exists()) dir.mkdirs();
            java.io.File f = new java.io.File(dir, "ccscale." + suffix + ".mark");
            if (!f.exists()) {
                java.io.FileWriter w = new java.io.FileWriter(f);
                w.write(String.valueOf(System.currentTimeMillis()));
                w.close();
            }
        } catch (Throwable ignored) {
        }
    }
}
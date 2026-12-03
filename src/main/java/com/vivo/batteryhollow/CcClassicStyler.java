package com.vivo.batteryhollow;

import android.content.Context;
import android.content.res.Configuration;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.util.Log;
import android.view.View;
import android.widget.TextView;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * HyperChanger「经典控制中心」磁贴样式的真移植（GLASS_CARD）。
 *
 * 目标：把 iQOO 15 控制中心的磁贴从「原生方块液态玻璃」改成 HyperChanger 的
 * 「半透明圆角玻璃卡片」：
 *   · 卡片底色  0x1EFFFFFF（亮）/ 0x0D000000（暗）
 *   · 1dp 描边  0x2EFFFFFF（亮）/ 0x18000000（暗）
 *   · 圆角 20dp
 *   · InsetDrawable 内缩 → 卡片之间有间隙（不再挤在一起）
 *   · 激活态刷成 HyperChanger 默认蓝 0xFF0D84FF，标签变白
 *
 * vivo 侧载体（插件 classes3.dex，反编译实证）：
 *   VivoBaseQSTileViewImpl（LinearLayout 竖排）
 *     ├─ iconFrame (FrameLayout, mBgWidth×mBgHeight 方块)   ← 玻璃在这
 *     │    ├─ bgView (VivoEffectSimpleView 液态玻璃卡片底)
 *     │    └─ iconView (VivoQSIconView, 居中)
 *     └─ labelView (VivoQSLabelTextView)
 *
 * 做法（与 HyperChanger applyTileViewLayout 同语义，换 vivo 类做载体）：
 *   1. hook VivoBaseQSTileViewImpl.onAttachedToWindow
 *        → tile.background = 圆角半透明卡片 + 描边 + inset 间隙
 *        → 隐藏内层方块玻璃 bgView（clearGlass/clearBlurBg + GONE）
 *   2. hook handleStateChanged(QSTile.State)
 *        → 读 params.mTileState：激活(==2)刷蓝、标签变白；否则深浅色卡片
 *   3. hook onConfigurationChanged(Configuration)——深浅色切换重刷
 *
 * 安全：全部 chain.proceed()、反射 try/catch、Safety 断路器；非破坏。
 * 范围：所有继承 VivoBaseQSTileViewImpl 的磁贴（PanelTile/Tile/GroupItem/
 *       FocusMode/VolumeGroup），跳过 ConnectGroupTileViewImpl（网络卡，
 *       由 Grid4/QsNetworkCardStyler 专门处理，避免冲突）。
 */
final class CcClassicStyler {

    private static final String TAG = "CcClassic";

    private static final String CLS_BASE =
            "com.vivo.systemuiplugin.systemui.qs.tileimpl.os7.VivoBaseQSTileViewImpl";

    // ---- HyperChanger 默认值（ClassicControlCenterSettings）----
    private static final int CARD_RADIUS_DP = 20;   // tileCornerRadiusDp 一族
    private static final int LIGHT_BG    = 0x1EFFFFFF;   // 亮：半透明白
    private static final int LIGHT_STROKE = 0x2EFFFFFF;
    private static final int DARK_BG     = 0x0D000000;   // 暗：半透明黑
    private static final int DARK_STROKE = 0x18000000;
    private static final int ACTIVE_BG   = 0xFF0D84FF;   // HyperChanger 默认激活蓝
    private static final int ACTIVE_ICON = 0xFFFFFFFF;
    private static final int INACTIVE_LIGHT_ICON = 0xDE1A1C20;
    private static final int INACTIVE_DARK_ICON  = 0xE6FFFFFF;
    private static final int INSET_DP = 3;              // 卡片间隙（InsetDrawable）

    /** 状态签名缓存：state/dark 变了才重建 drawable。
     *  用 WeakHashMap 而非 View.setTag(int,Object)——后者要求 key 是合法
     *  app 资源 ID，传常量会抛 IllegalArgumentException（已踩坑）。 */
    private static final java.util.Map<View, Integer> SIG_MAP =
            java.util.Collections.synchronizedMap(
                    new java.util.WeakHashMap<View, Integer>());

    interface LogSink {
        void log(int priority, String tag, String msg);
    }

    private CcClassicStyler() {}

    static void install(final XposedInterface xposed, final ClassLoader pluginCl,
                        final LogSink sink) {
        // 已停用：之前给磁贴叠了一层玻璃卡背景（setBackground + InsetDrawable），
        // 属于在原生控制中心上"叠一层"，违背就地改造原则。磁贴回归系统原生外观，
        // 本类不再挂钩子、不改颜色、不加层。
        sink.log(Log.INFO, TAG, "CcClassicStyler DISABLED (去叠层，磁贴回归原生)");
        return;
    }

    @SuppressWarnings("unused")
    private static void install_disabled(final XposedInterface xposed, final ClassLoader pluginCl,
                        final LogSink sink) {
        if (xposed == null || pluginCl == null) return;
        try {
            final Class<?> base = Class.forName(CLS_BASE, false, pluginCl);
            hookOnAttach(xposed, base, sink);
            hookStateChanged(xposed, base, sink);
            hookConfigChanged(xposed, base, sink);
            sink.log(Log.INFO, TAG, "CcClassicStyler installed on " + base.getName());
            mark("installed");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "CcClassicStyler install skip: " + t);
        }
    }

    // ------------------------------------------------ hook onAttachedToWindow

    private static void hookOnAttach(final XposedInterface xposed, final Class<?> base,
                                     final LogSink sink) throws Throwable {
        Method m = base.getDeclaredMethod("onAttachedToWindow");
        xposed.hook(m).intercept(new XposedInterface.Hooker() {
            @Override
            public Object intercept(XposedInterface.Chain chain) throws Throwable {
                Object r = chain.proceed();
                try {
                    Object self = chain.getThisObject();
                    if (self instanceof View) {
                        styleTile((View) self);
                        mark("cache:" + self.getClass().getName());
                    }
                } catch (Throwable t) {
                    Safety.fail("cc-attach", t);
                }
                return r;
            }
        });
        sink.log(Log.INFO, TAG, "hooked onAttachedToWindow");
    }

    // ------------------------------------------------ hook handleStateChanged

    private static void hookStateChanged(final XposedInterface xposed, final Class<?> base,
                                         final LogSink sink) throws Throwable {
        for (final Method m : base.getDeclaredMethods()) {
            if (!m.getName().equals("handleStateChanged") || m.getParameterTypes().length != 1) {
                continue;
            }
            xposed.hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object r = chain.proceed();
                    try {
                        Object self = chain.getThisObject();
                        if (self instanceof View) {
                            styleTile((View) self);
                            mark("state:" + self.getClass().getSimpleName());
                        }
                    } catch (Throwable t) {
                        Safety.fail("cc-state", t);
                    }
                    return r;
                }
            });
            sink.log(Log.INFO, TAG, "hooked handleStateChanged("
                    + (m.getParameterTypes().length > 0 ? m.getParameterTypes()[0].getSimpleName() : "?") + ")");
            return;
        }
        sink.log(Log.WARN, TAG, "handleStateChanged not found");
    }

    // ------------------------------------------------ hook onConfigurationChanged

    private static void hookConfigChanged(final XposedInterface xposed, final Class<?> base,
                                          final LogSink sink) throws Throwable {
        Method m = base.getDeclaredMethod("onConfigurationChanged", Configuration.class);
        xposed.hook(m).intercept(new XposedInterface.Hooker() {
            @Override
            public Object intercept(XposedInterface.Chain chain) throws Throwable {
                Object r = chain.proceed();
                try {
                    Object self = chain.getThisObject();
                    if (self instanceof View) styleTile((View) self);
                } catch (Throwable t) {
                    Safety.fail("cc-config", t);
                }
                return r;
            }
        });
        sink.log(Log.INFO, TAG, "hooked onConfigurationChanged");
    }

    // ------------------------------------------------ 样式核心

    private static void styleTile(View tile) {
        mark("enter-styletile"); // 诊断：确认进入
        try {
            if (tile.getClass().getName().contains("ConnectGroupTileViewImpl")) return;

            Context ctx = tile.getContext();
            if (ctx == null) return;
            boolean dark = isDarkMode(ctx);
            int state = readTileState(tile);

            int sig = (state * 31 + (dark ? 1 : 0));
            Integer old = SIG_MAP.get(tile);
            if (old != null && old == sig) {
                restyleInnerGlass(tile);
                mark("styled-cached:" + tile.getClass().getSimpleName());
                return;
            }
            SIG_MAP.put(tile, sig);

            GradientDrawable g = new GradientDrawable();
            g.setShape(GradientDrawable.RECTANGLE);
            g.setCornerRadius(dp(ctx, CARD_RADIUS_DP));
            if (state == 2) {
                g.setColor(ACTIVE_BG);
                g.setStroke(0, 0);
            } else {
                g.setColor(dark ? DARK_BG : LIGHT_BG);
                int stroke = dp(ctx, 1);
                g.setStroke(stroke, dark ? DARK_STROKE : LIGHT_STROKE);
            }
            int in = dp(ctx, INSET_DP);
            tile.setBackground(new InsetDrawable(g, in, in, in, in + 1));
            mark("styled-setbg:" + tile.getClass().getSimpleName()); // 诊断：背景已设

            restyleInnerGlass(tile);

            // 标签配色（激活白 / 未激活默认）
            Object label = getField(tile, "labelView");
            if (label instanceof TextView) {
                TextView tv = (TextView) label;
                int color = state == 2 ? ACTIVE_ICON
                        : (dark ? INACTIVE_DARK_ICON : INACTIVE_LIGHT_ICON);
                if (tv.getCurrentTextColor() != color) tv.setTextColor(color);
            }
            mark("styled:" + tile.getClass().getSimpleName());
        } catch (Throwable t) {
            mark("fail-cap:" + t.getClass().getSimpleName()); // 诊断：异常类别
            Safety.fail("cc-style", t);
        }
    }

    /**
     * 就地改原生玻璃样式（不隐藏、不移除）：
     * clearGlass/clearBlurBg 清掉原玻璃色（让方块玻璃透明化），但保留 View 本身
     * 在布局里（不设 GONE）。遵循「像 HyperChanger 作用 HyperOS 一样就地改，
     * 不覆盖/不隐藏/不替换」的原则。
     */
    private static void restyleInnerGlass(View tile) {
        try {
            Object bg = getField(tile, "bgView");
            if (!(bg instanceof View)) return;
            View v = (View) bg;
            try {
                Method m = v.getClass().getMethod("clearGlass");
                m.invoke(v);
            } catch (Throwable ignored) {
            }
            try {
                Method m = v.getClass().getMethod("clearBlurBg");
                m.invoke(v);
            } catch (Throwable ignored) {
            }
            // 注意：不再 setVisibility(GONE)——那会隐藏原生元素，违背就地改造原则
        } catch (Throwable t) {
            Safety.fail("cc-restyleglass", t);
        }
    }

    // ------------------------------------------------ 反射小工具

    private static int readTileState(View tile) {
        try {
            Object params = getField(tile, "params");
            if (params != null) {
                Field f = params.getClass().getDeclaredField("mTileState");
                f.setAccessible(true);
                return f.getInt(params);
            }
        } catch (Throwable ignored) {
        }
        return 1;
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

    private static boolean isDarkMode(Context ctx) {
        try {
            Configuration c = ctx.getResources().getConfiguration();
            return (c.uiMode & Configuration.UI_MODE_NIGHT_MASK)
                    == Configuration.UI_MODE_NIGHT_YES;
        } catch (Throwable t) {
            return false;
        }
    }

    private static int dp(Context ctx, int v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }

    // ------------------------------------------------ 验证标记（同 QsGlassStyler）

    private static final String[] MARK_DIRS = {
            "/data/user_de/0/com.android.systemui",
            "/data/data/com.android.systemui",
            "/data/user/0/com.android.systemui",
    };

    private static void mark(String what) {
        try {
            String name = "batteryhollow.ccclassic." + safe(what) + ".mark";
            String body = "yes:" + what + ":" + android.os.Process.myPid()
                    + ":" + java.lang.System.currentTimeMillis();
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

    private static String safe(String s) {
        if (s == null) return "x";
        StringBuilder sb = new StringBuilder();
        for (char c : s.toCharArray()) {
            sb.append((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '-' || c == '.' ? c : '_');
        }
        return sb.toString();
    }
}
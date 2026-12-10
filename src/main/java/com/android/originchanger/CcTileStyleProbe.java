package com.android.originchanger;

import android.graphics.drawable.Drawable;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;

import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * 测量 vivo 磁贴的实际视觉构成，用于与 HyperChanger 的规格做差。
 *
 * HC 规格（分析报告 §5.4）：
 *   CCTileButton  正圆 56dp，图标 = 直径 × 0.5，圆底色
 *                 激活 0xEC000001 / 未激活 0x66000000，标签 11sp
 *   CCNewTileCard 圆角 24dp，图标底座 46dp，
 *                 底座色 激活 0x1F000000 / 未激活 0x1FFFFFFF
 *
 * 本探针只读：dump 磁贴子树里每一层的 类名/尺寸/背景类型/圆角/裁剪，
 * 找出 vivo 的「圆形底座」到底由哪一层绘制、半径是多少。
 */
final class CcTileStyleProbe {

    private static final String TAG = "CcTileStyle";

    private static final String CLS_TILE =
            "com.vivo.systemuiplugin.systemui.qs.tileimpl.os7.VivoSuperQSTileViewImpl";

    /** 只 dump 前 N 个磁贴，避免刷屏 */
    private static final int MAX_DUMP = 2;

    private static int dumped;

    private CcTileStyleProbe() {}

    static void install(final XposedInterface xposed, final ClassLoader pluginCl,
                        final CcBigCardCorner.LogSink sink) {
        if (xposed == null || pluginCl == null) return;
        try {
            Class<?> cls = Class.forName(CLS_TILE, false, pluginCl);
            for (final java.lang.reflect.Constructor<?> ctor : cls.getDeclaredConstructors()) {
                try {
                    xposed.hook(ctor).intercept(new XposedInterface.Hooker() {
                        @Override
                        public Object intercept(XposedInterface.Chain chain) throws Throwable {
                            Object r = chain.proceed();
                            try {
                                Object self = chain.getThisObject();
                                if (self instanceof View) {
                                    final View v = (View) self;
                                    v.addOnLayoutChangeListener(
                                            new View.OnLayoutChangeListener() {
                                                @Override
                                                public void onLayoutChange(View view, int l, int t,
                                                                           int rr, int b,
                                                                           int ol, int ot,
                                                                           int or, int ob) {
                                                    if (dumped >= MAX_DUMP) return;
                                                    if (view.getWidth() == 0) return;
                                                    dumped++;
                                                    String[] lines = dump(view, 0,
                                                            new StringBuilder())
                                                            .toString().split("\n");
                                                    sink.log(Log.INFO, TAG, "=== tile "
                                                            + view.getWidth() + "x"
                                                            + view.getHeight() + " ===");
                                                    for (String ln : lines) {
                                                        sink.log(Log.INFO, TAG, ln);
                                                    }
                                                }
                                            });
                                }
                            } catch (Throwable t) {
                                Safety.fail("tile-style-ctor", t);
                            }
                            return r;
                        }
                    });
                } catch (Throwable t) {
                    sink.log(Log.WARN, TAG, "probe ctor skip: " + t);
                }
            }
            sink.log(Log.INFO, TAG, "CcTileStyleProbe installed");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "CcTileStyleProbe skip: " + t);
        }
    }

    private static StringBuilder dump(View v, int depth, StringBuilder sb) {
        if (depth > 5 || v == null) return sb;
        for (int i = 0; i < depth; i++) sb.append("  ");
        String cn = v.getClass().getName();
        sb.append(cn.startsWith("android.") ? v.getClass().getSimpleName() : cn);
        sb.append(' ').append(v.getWidth()).append('x').append(v.getHeight());
        Drawable bg = v.getBackground();
        if (bg == null) {
            sb.append(" bg=null");
        } else {
            sb.append(" bg=").append(bg.getClass().getSimpleName());
            sb.append(describeDrawable(bg));
        }
        if (v.getClipToOutline()) {
            sb.append(" clip");
        }
        if (v instanceof android.widget.ImageView) {
            android.widget.ImageView iv = (android.widget.ImageView) v;
            Drawable d = iv.getDrawable();
            if (d != null) {
                sb.append(" intrinsic=").append(d.getIntrinsicWidth())
                  .append('x').append(d.getIntrinsicHeight())
                  .append(" bounds=").append(d.getBounds().width())
                  .append('x').append(d.getBounds().height())
                  .append(" scaleType=").append(iv.getScaleType());
            }
            sb.append(" paddingL=").append(v.getPaddingLeft())
              .append(" paddingT=").append(v.getPaddingTop());
        }
        sb.append('\n');
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < Math.min(g.getChildCount(), 8); i++) {
                dump(g.getChildAt(i), depth + 1, sb);
            }
        }
        return sb;
    }

    /** 尝试读出 GradientDrawable 的圆角半径与填充色。 */
    private static String describeDrawable(Drawable d) {
        StringBuilder sb = new StringBuilder();
        try {
            if (d instanceof android.graphics.drawable.GradientDrawable) {
                Method getRadius = android.graphics.drawable.GradientDrawable.class
                        .getMethod("getCornerRadius");
                Object rad = getRadius.invoke(d);
                sb.append("{r=").append(rad).append('}');
            }
        } catch (Throwable ignored) {
            sb.append("{r=?}");
        }
        return sb.toString();
    }
}

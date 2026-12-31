package com.android.originchanger;

import android.view.View;

import java.io.FileWriter;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * 把控制中心「媒体区二级页面」的圆角改成 iOS 参考图（photo-round-look.jpg）的圆角。
 *
 * 媒体卡 VivoQsMixMusicContainer 不设 customFilletProvider（setCustomRadius 空方法），
 * 其圆角由 VivoEffectHelper.getRadius() 决定：useTileRadius=true → tileRadius
 * （= VivoColorAndCornerPicker.getTileClipRadiusValue，设备 fillet=3 → 31dp）。
 * iOS 参考图实测圆角约 24dp（1440 宽下 ≈ 96px），设备当前 31dp（124px）。
 *
 * 修法：hook VivoEffectHelper.getRadius()（public final，可 hook），当 mView 是
 * VivoQsMixMusicContainer（或其后代）时返回 iOS 圆角的 Pair(x,y)，其它视图原样。
 * 只影响媒体卡，不动其它磁贴。仅首次调用写一次日志。
 */
final class CcMediaRadiusFix {
    private static final String OUT = "/data/user_de/0/com.android.systemui/originchanger/media_radius.txt";
    private static final float IOS_RADIUS_DP = 28f;   // 2026-12-30 用户要求：媒体区与连接区统一 28dp
    private static int logged = 0;

    static void install(XposedInterface xposed, ClassLoader cl) {
        try {
            Class<?> helper = Class.forName("com.vivo.systemuiplugin.systemui.qs.utils.VivoEffectHelper", false, cl);
            Class<?> musicCls = Class.forName("com.vivo.systemuiplugin.systemui.vivoqscenter.view.VivoQsMixMusicContainer", false, cl);
            Method getRadius = helper.getDeclaredMethod("getRadius");
            getRadius.setAccessible(true);
            final Class<?> musicFinal = musicCls;
            xposed.hook(getRadius).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object self = chain.getThisObject();
                    Object orig = chain.proceed();
                    try {
                        View mv = (View) fieldUp(self, "mView");
                        if (mv != null && isMusic(mv, musicFinal)) {
                            float density = mv.getResources().getDisplayMetrics().density;
                            float r = IOS_RADIUS_DP * density;
                            if (logged < 3) {
                                logged++;
                                try {
                                    FileWriter fw = new FileWriter(OUT, true);
                                    fw.write("media radius -> " + r + "px (" + IOS_RADIUS_DP + "dp), density=" + density + ", orig=" + orig + "\n");
                                    fw.close();
                                } catch (Throwable ignored) {}
                            }
                            return KtPair.of(getRadius.getReturnType(), orig, r, r);
                        }
                    } catch (Throwable t) {
                        if (logged < 3) {
                            logged++;
                            try {
                                FileWriter fw = new FileWriter(OUT, true);
                                fw.write("err " + t + "\n");
                                fw.close();
                            } catch (Throwable ignored) {}
                        }
                    }
                    return orig;
                }
            });
        } catch (Throwable t) {
            try {
                FileWriter fw = new FileWriter(OUT, true);
                fw.write("install failed: " + t + "\n");
                fw.close();
            } catch (Throwable ignored) {}
        }
    }

    /** mView 是否媒体卡或其子视图（沿父链找媒体卡）。 */
    private static boolean isMusic(View v, Class<?> musicCls) {
        View cur = v;
        for (int i = 0; i < 8 && cur != null; i++) {
            // 宽容匹配：多种可能的类名关键字
            String clsName = cur.getClass().getName();
            if (clsName.contains("Music")
                    || clsName.contains("Widget")
                    || clsName.contains("Container")
                    || clsName.contains("QsMusic")
                    || clsName.contains("MusicWidget")) return true;
            if (musicCls.isInstance(cur)) return true;
            if (cur.getParent() instanceof View) cur = (View) cur.getParent();
            else break;
        }
        return false;
    }

    private static Object fieldUp(Object o, String name) throws Throwable {
        Class<?> c = o.getClass();
        while (c != null) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(o);
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            }
        }
        return null;
    }
}

package com.android.originchanger;

import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;

import io.github.libxposed.api.XposedInterface;

/**
 * 把连接卡内部的 4 个磁贴从 46dp 放大到 56dp（与独立磁贴、HC 一致）。
 *
 * ── 为什么这样能放大整张卡 ────────────────────────────
 * VivoSuperQSConnectGroupTileViewImpl 的 LayoutParams 是 wrap_content（lp=-2），
 * 卡片尺寸由内部 4 个磁贴撑开，而非父级分配。实测：
 *   卡片     528x528 px = 132x132 dp
 *   内部磁贴 184x184 px =  46x46 dp
 * 独立磁贴则是 224x224 px = 56dp。所以只有连接卡里的被压缩了。
 *
 * 把内部磁贴提到 56dp 后，2x2 排布会自然把卡片撑到约 152dp —— 正好填满格子，
 * 也与滑条、独立磁贴的尺寸语言统一。格子几何不变，因此不影响排版。
 */
final class CcConnectTileSize {

    private static final String TAG = "CcConnectSize";

    /** 磁贴基类（独立磁贴与连接卡内磁贴共用） */
    private static final String CLS_TILE =
            "com.vivo.systemuiplugin.systemui.qs.tileimpl.os7.VivoSuperQSTileViewImpl";

    /** 连接卡容器类名片段，用于识别「是不是连接卡里的磁贴」 */
    private static final String CONNECT_GROUP = "ConnectGroup";

    /** 目标边长（独立磁贴与 HC 均为 56dp） */
    private static final float TARGET_DP = 56f;

    private static final boolean ENABLED = false;

    private static final int LOG_LIMIT = 6;
    private static int logCount;

    private CcConnectTileSize() {}

    static void install(final XposedInterface xposed, final ClassLoader pluginCl,
                        final CcBigCardCorner.LogSink sink) {
        if (!ENABLED || xposed == null || pluginCl == null) return;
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
                                                private boolean done;

                                                @Override
                                                public void onLayoutChange(
                                                        View view, int l, int t, int rr, int b,
                                                        int ol, int ot, int or, int ob) {
                                                    if (done) return;
                                                    if (view.getWidth() == 0) return;
                                                    if (!insideConnectGroup(view)) return;
                                                    done = true;
                                                    try {
                                                        float d = view.getResources()
                                                                .getDisplayMetrics().density;
                                                        int want = Math.round(TARGET_DP * d);
                                                        if (view.getWidth() == want) return;
                                                        ViewGroup.LayoutParams lp =
                                                                view.getLayoutParams();
                                                        if (lp == null) return;
                                                        int oldW = view.getWidth();
                                                        lp.width = want;
                                                        lp.height = want;
                                                        view.setLayoutParams(lp);
                                                        view.requestLayout();
                                                        if (logCount++ < LOG_LIMIT) {
                                                            sink.log(Log.INFO, TAG,
                                                                    "connect tile " + oldW
                                                                            + " -> " + want
                                                                            + "px ("
                                                                            + TARGET_DP + "dp)");
                                                        }
                                                    } catch (Throwable th) {
                                                        Safety.fail("connect-size", th);
                                                    }
                                                }
                                            });
                                }
                            } catch (Throwable t) {
                                Safety.fail("connect-size-ctor", t);
                            }
                            return r;
                        }
                    });
                } catch (Throwable t) {
                    sink.log(Log.WARN, TAG, "ctor skip: " + t);
                }
            }
            sink.log(Log.INFO, TAG, "CcConnectTileSize installed -> " + TARGET_DP + "dp");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "CcConnectTileSize skip: " + t);
        }
    }

    /** 向上找祖先，判断是否位于连接卡容器内。 */
    private static boolean insideConnectGroup(View v) {
        ViewParent p = v.getParent();
        int depth = 0;
        while (p instanceof View && depth++ < 6) {
            String cn = p.getClass().getName();
            if (cn.contains(CONNECT_GROUP)) return true;
            p = ((View) p).getParent();
        }
        return false;
    }
}

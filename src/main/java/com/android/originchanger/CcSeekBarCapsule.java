package com.android.originchanger;

import android.util.Log;
import android.view.View;

import io.github.libxposed.api.XposedInterface;

/**
 * 滑条（亮度/音量，一级 + 二级 + 拖动展开态）圆角统一为胶囊 = min(宽,高)/2。
 *
 * 2026-12-30 用户反馈：拖动调亮度时滑条圆角没变（系统在拖动/展开态会用别的半径）。
 * 这里直接拦 VivoQsSeekBar.updateRadius(float,float,boolean)，不看系统传什么，一律半高。
 */
final class CcSeekBarCapsule {

    private static final String TAG = "CcSeekBarCapsule";
    private static final String CLS_SB = "com.vivo.systemuiplugin.systemui.qs.ui.VivoQsSeekBar";
    private static final String MARK = "originchanger.seekbarcapsule.mark";
    private static int logs;

    private CcSeekBarCapsule() {}

    static void install(final XposedInterface xposed, final ClassLoader cl,
                        final CcBigCardCorner.LogSink sink) {
        try {
            Class<?> cls = Class.forName(CLS_SB, false, cl);
            java.lang.reflect.Method target = null;
            for (java.lang.reflect.Method cand : cls.getDeclaredMethods()) {
                if ("updateRadius".equals(cand.getName()) && cand.getParameterCount() == 3
                        && cand.getParameterTypes()[0] == float.class
                        && cand.getParameterTypes()[1] == float.class) {
                    target = cand;
                    break;
                }
            }
            if (target == null) {
                sink.log(Log.WARN, TAG, "updateRadius(FFZ) not found");
                return;
            }
            target.setAccessible(true);
            xposed.hook(target).intercept(chain -> {
                Object self = chain.getThisObject();
                if (self instanceof View) {
                    View v = (View) self;
                    int w = v.getWidth() > 0 ? v.getWidth() : v.getMeasuredWidth();
                    int h = v.getHeight() > 0 ? v.getHeight() : v.getMeasuredHeight();
                    if (w > 0 && h > 0) {
                        float r = Math.min(w, h) / 2f;
                        Object anim = chain.getArg(2);
                        Object[] a = {r, r, anim};
                        if (logs++ < 8) {
                            CcFlowProbe.append(MARK, "updateRadius " + w + "x" + h
                                    + " orig=(" + chain.getArg(0) + "," + chain.getArg(1)
                                    + ") -> " + r + " " + v.getClass().getSimpleName() + "\n");
                        }
                        return chain.proceed(a);
                    }
                }
                return chain.proceed();
            });
            sink.log(Log.INFO, TAG, "seekbar capsule installed");
            CcFlowProbe.append(MARK, "install ok\n");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "install fail " + t);
            CcFlowProbe.append(MARK, "install fail " + t + "\n");
        }
    }
}

package com.vivo.batteryhollow;

import android.util.Log;
import android.view.View;

import io.github.libxposed.api.XposedInterface;

/**
 * 探针：抓动画期间的 setScaleX / setScaleY。
 *
 * ── 已确认现象 ─────────────────────────────────────────────
 *   慢放视频逐帧测宽（1080 宽视频）：
 *     0184 w=419  动画中
 *     0185 w=229  突然变细
 *     0186 w=371
 *     0187 w=229  再次变细
 *     0192 w=235  才开始正常增长
 *   229px ≈ 57dp ≈ 原生 56dp。
 *
 *   onLayout 日志显示一级滑条全程 249x560，View 尺寸从未变化，
 *   所以"变细"是缩放出来的。
 *
 * ── 本探针 ────────────────────────────────────────────────
 *   hook View.setScaleX / setScaleY，打印被缩放的 View 类型、尺寸、
 *   缩放值，用来定位到底哪个对象以原生宽度为基准被拉伸。
 */
final class CcEditModeSize {

    private static final String TAG = "CcScaleProbe";

    private static final boolean ENABLED = true;

    private static final int LOG_LIMIT = 40;
    private static int logCount;

    private CcEditModeSize() {}

    static void install(final XposedInterface xposed, final ClassLoader pluginCl,
                        final CcBigCardCorner.LogSink sink) {
        if (!ENABLED || xposed == null || pluginCl == null) return;
        try {
            for (final String name : new String[]{"setScaleX", "setScaleY"}) {
                java.lang.reflect.Method m = View.class.getDeclaredMethod(name, float.class);
                m.setAccessible(true);
                xposed.hook(m).intercept(new XposedInterface.Hooker() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        try {
                            Object self = chain.getThisObject();
                            if (self instanceof View && logCount++ < LOG_LIMIT) {
                                View v = (View) self;
                                String cn = v.getClass().getSimpleName();
                                // 只关心滑条相关与容器
                                if (cn.contains("SeekBar") || cn.contains("Detail")
                                        || cn.contains("Cover") || cn.contains("Transition")
                                        || cn.contains("Music")) {
                                    float f = (chain.getArg(0) instanceof Number)
                                            ? ((Number) chain.getArg(0)).floatValue() : -1f;
                                    sink.log(Log.INFO, TAG, name + "(" + f + ") on "
                                            + cn + " w=" + v.getWidth()
                                            + " h=" + v.getHeight()
                                            + " p=[" + v.getLeft() + "," + v.getTop() + "]");
                                }
                            }
                        } catch (Throwable t) {
                            Safety.fail("scale-probe", t);
                        }
                        return chain.proceed();
                    }
                });
            }
            sink.log(Log.INFO, TAG, "probe installed on View.setScaleX/setScaleY");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "skip: " + t);
        }
    }
}

package com.android.originchanger;

import android.os.SystemClock;
import android.util.Log;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * 运行期熔断器（保命用）。
 *
 * 模块跑在 SystemUI 进程里，任何一条 hook 如果每帧都抛异常，日志会刷爆、
 * GC 会飙升，最终表现就是「状态栏卡死 / 手机像死机」。框架本身不会因为我们
 * 抛异常就杀掉 SystemUI，但也不会替我们兜底。
 *
 * 规则：
 *   · 10 秒窗口内累计 20 次失败 -> 永久停止接管（直到 SystemUI 重启）
 *   · 只在前 3 次打印堆栈，避免日志风暴
 *
 * 熔断后：
 *   · 电池：render() 直接返回 false，系统原绘制接管
 *   · 信号：不再刷新/替换新 drawable（已经画上去的是纯静态内容，不会出错）
 */
final class Safety {

    private static final String TAG = "BatteryHollow";
    private static final long WINDOW_MS = 10_000L;
    private static final int LIMIT = 20;

    private static final AtomicInteger COUNT = new AtomicInteger();
    private static volatile long windowAt;
    private static volatile boolean tripped;

    private Safety() {}

    static boolean tripped() {
        return tripped;
    }

    static void fail(String where, Throwable t) {
        long now = SystemClock.uptimeMillis();
        if (now - windowAt > WINDOW_MS) {
            windowAt = now;
            COUNT.set(0);
        }
        int n = COUNT.incrementAndGet();
        if (n <= 3) {
            Log.e(TAG, "hook fail @" + where, t);
        }
        if (n >= LIMIT && !tripped) {
            tripped = true;
            Log.e(TAG, "too many failures (" + n + "/" + WINDOW_MS + "ms), "
                    + "stop takeover until SystemUI restarts");
        }
    }
}

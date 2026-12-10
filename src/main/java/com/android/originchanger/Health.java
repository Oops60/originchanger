package com.android.originchanger;

import android.os.SystemClock;

import java.io.File;
import java.io.FileOutputStream;

/**
 * 模块侧「注入成功」标记 + 自愈侧共用的路径常量。
 *
 * 为什么需要它：模块没被框架注入时 BatteryHollowModule 根本不会运行，
 * 所以自愈只能由 APK 里的普通 Activity/Receiver 完成；而它们要判断
 * 「这次修复到底有没有把模块注进去」，就需要一个模块侧留下的证据。
 *
 * 原来的 guard 文件不够可靠：它只在 onPackageReady 且包名等于
 * com.android.systemui 时才写（包名不匹配时会误报「没注入」）。
 * 这里在 onModuleLoaded —— 框架一加载模块就写，与包名、hook 成败无关。
 *
 * 落盘位置沿用 SystemUI 自己的 data 目录（uid 1000 一定可写，无需 root），
 * 自愈侧用 root 读 mtime 判断新鲜度。写不进去一律静默降级，绝不影响绘制。
 */
final class Health {

    static final String MARK = "batteryhollow.loaded";
    static final String[] MARK_PATHS = {
            "/data/user_de/0/com.android.systemui/" + MARK,
            "/data/data/com.android.systemui/" + MARK,
            "/data/user/0/com.android.systemui/" + MARK,
    };
    static final String[] GUARD_PATHS = {
            "/data/user_de/0/com.android.systemui/batteryhollow.guard",
            "/data/data/com.android.systemui/batteryhollow.guard",
            "/data/user/0/com.android.systemui/batteryhollow.guard",
    };

    private Health() {}

    /** 由 BatteryHollowModule.onModuleLoaded 调用 */
    static void markLoaded(String processName) {
        String body = android.os.Process.myPid() + " "
                + SystemClock.uptimeMillis() + " "
                + (processName == null ? "-" : processName);
        for (String path : MARK_PATHS) {
            try {
                File f = new File(path);
                File dir = f.getParentFile();
                if (dir == null || !dir.exists()) continue;
                FileOutputStream out = null;
                try {
                    out = new FileOutputStream(f, false);
                    out.write(body.getBytes("US-ASCII"));
                    out.flush();
                } finally {
                    if (out != null) try { out.close(); } catch (Throwable ignored) {}
                }
                return;                       // 写一个成功点就够了
            } catch (Throwable ignored) {
            }
        }
    }
}

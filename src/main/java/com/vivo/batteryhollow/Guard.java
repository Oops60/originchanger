package com.vivo.batteryhollow;

import android.os.SystemClock;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;

/**
 * 装载守卫（防「崩溃循环把手机拖死」）。
 *
 * Safety 只能挡住「异常刷屏」，挡不住整个进程被杀掉的情况
 * （例如 hook 里出现 StackOverflow / native crash / 瞬时 OOM）。
 * 一旦 SystemUI 每次启动都死在我们手上，系统就会不停重启它，
 * 表现就是状态栏闪烁 + 黑屏 + 长按电源键没反应——用户说的「死机」。
 *
 * 这里做一个「自暴自弃」的计数：
 *   · 每次 SystemUI 装载模块，就在自己的 data 目录里记一次时间戳
 *   · 180 秒内第 4 次装载 -> 本次直接不装 hook，只打一条日志
 *   · 不写「永久禁用」标志：窗口滑过去后下一次启动会自动恢复接管
 *
 * 这样最坏情况是「图标暂时变回系统默认，但手机是活的」，
 * 而且用户重启一次（间隔 > 180s）就自动恢复，不需要连电脑。
 *
 * 落盘位置只用 SystemUI 自己的 data 目录（uid 1000 一定可写）：
 * /data/user_de/0/com.android.systemui/  ->  /data/data/com.android.systemui/
 * 写不进去就静默降级为「不限制」，绝不影响正常绘制。
 */
final class Guard {

    private static final String TAG = "BatteryHollow";
    private static final String NAME = "batteryhollow.guard";

    /**
     * 统计窗口：60 秒（原 180 秒）。
     *
     * 为什么收紧：真正的崩溃循环是「SystemUI 秒级被反复杀掉重启」，
     * 60 秒内会远超阈值；而开发者「改代码 → 部署 → 看效果」的正常节奏
     * 间隔通常在 2 分钟以上，不该被误判为崩溃循环。
     * 原 180 秒窗口 + 阈值 4，导致连续部署 4 次就把 hook 全关（表现为
     * 「软重启几次模块就失效」）。
     */
    private static final long WINDOW_MS = 60_000L;
    /** 窗口内允许的最大装载次数（原 4，放宽到 6 给调试留余量） */
    private static final int MAX_LOADS = 6;

    private static final String[] CANDIDATES = {
            "/data/user_de/0/com.android.systemui/" + NAME,
            "/data/data/com.android.systemui/" + NAME,
            "/data/user/0/com.android.systemui/" + NAME,
    };

    private static boolean decided;
    private static boolean allowed = true;

    private Guard() {}

    /** true = 本次可以装 hook；false = 疑似崩溃循环，本次放行系统原绘制 */
    static boolean allow() {
        synchronized (Guard.class) {
            if (decided) return allowed;
            decided = true;
            try {
                allowed = compute();
            } catch (Throwable t) {
                allowed = true;   // 守卫自身出问题，绝不能连累绘制
            }
            return allowed;
        }
    }

    private static boolean compute() {
        File f = pick();
        if (f == null) return true;          // 没有可用落盘点 -> 不做限制

        // 用 uptime 而不是 wall clock：开机后单调递增，重启天然重置计数
        long now = SystemClock.uptimeMillis();
        long last = 0L;
        int count = 0;

        try {
            String s = read(f);
            if (s != null) {
                String[] p = s.trim().split("\\s+");
                if (p.length >= 2) {
                    count = Integer.parseInt(p[0]);
                    last = Long.parseLong(p[1]);
                }
            }
        } catch (Throwable ignored) {
        }

        count = (now - last >= 0 && now - last < WINDOW_MS) ? count + 1 : 1;

        try {
            write(f, count + " " + now);
        } catch (Throwable ignored) {
        }

        if (count >= MAX_LOADS) {
            Log.e(TAG, "guard: " + count + " loads within " + (WINDOW_MS / 1000)
                    + "s -> skip hooks this load (avoid SystemUI crash loop)");
            // 落一个可见标记：重启后日志会被冲掉，靠这个文件判断「模块为何不生效」
            try {
                File dir = f.getParentFile();
                if (dir != null) {
                    File m = new File(dir, "batteryhollow.guard-tripped");
                    write(m, count + " " + now);
                }
            } catch (Throwable ignored) {
            }
            return false;
        }
        if (count > 1) {
            Log.w(TAG, "guard: load #" + count + " within window");
        }
        return true;
    }

    /** 找第一个可写的落盘点；都不行就返回 null */
    private static File pick() {
        for (String path : CANDIDATES) {
            File f = new File(path);
            File dir = f.getParentFile();
            if (dir == null) continue;
            if (!dir.exists() && !dir.mkdirs()) continue;
            if (f.exists()) {
                if (f.canRead() && f.canWrite()) return f;
                continue;
            }
            try {
                if (f.createNewFile()) return f;
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static String read(File f) {
        RandomAccessFile raf = null;
        try {
            raf = new RandomAccessFile(f, "r");
            byte[] buf = new byte[(int) Math.min(raf.length(), 64L)];
            raf.readFully(buf);
            return new String(buf, "US-ASCII");
        } catch (Throwable t) {
            return null;
        } finally {
            if (raf != null) try { raf.close(); } catch (Throwable ignored) {}
        }
    }

    private static void write(File f, String s) {
        FileOutputStream out = null;
        try {
            out = new FileOutputStream(f, false);
            out.write(s.getBytes("US-ASCII"));
            out.flush();
        } catch (Throwable ignored) {
        } finally {
            if (out != null) try { out.close(); } catch (Throwable ignored) {}
        }
    }
}

package com.android.originchanger;

import android.os.SystemClock;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.List;

/**
 * 装载守卫（防「崩溃循环把手机拖死」）。
 *
 * ── 设计原则 ─────────────────────────────────────────────
 * 真正要防的是：SystemUI 每次启动都被我们的 hook 搞崩，系统不停重启它，
 * 表现是状态栏闪烁 + 黑屏 + 长按电源键没反应。
 * 这种崩溃循环的**特征不是「启动次数多」，而是「启动间隔极短」**——
 * 起来几秒就死、再起、再死。
 *
 * 而开发者「改代码 → 部署 → 看效果」的间隔是分钟级，
 * 旧实现（180 秒窗口内数次数）无法区分两者，连续部署几次就把模块自己关掉了。
 *
 * ── 现在的判据 ───────────────────────────────────────────
 *   记录最近若干次装载的 uptime，统计**连续**的「相邻启动间隔 < 15 秒」次数：
 *     · 连续快速重启 ≥ 3 次  → 判定崩溃循环，本次不装 hook（系统原样绘制）
 *     · 其余的启动间隔       → 视为正常（部署、手动重启、日常使用）
 *   这样正常调试永远不会误触发，崩溃循环几秒内就会被拦住。
 *
 * ── 调试旁路 ─────────────────────────────────────────────
 *   存在文件 /data/user_de/0/com.android.systemui/batteryhollow.debug 时，
 *   守卫完全失效（即使真在崩溃循环）。
 *   加功能/排查时：su -c "touch <该路径>"，结束后 rm 掉即可。
 *
 * ── 可观测性 ─────────────────────────────────────────────
 *   触发时写 batteryhollow.guard-tripped（含时间戳与连续次数），
 *   重启后 logcat 被冲掉也能查到「模块为什么没生效」。
 *
 * 落盘只用 SystemUI 自己的 data 目录（uid 1000 一定可写）；
 * 写不进去就静默降级为「不限制」，绝不影响正常绘制。
 */
final class Guard {

    private static final String TAG = "BatteryHollow";
    private static final String NAME = "batteryhollow.guard";
    private static final String NAME_TRIPPED = "batteryhollow.guard-tripped";
    private static final String NAME_DEBUG = "batteryhollow.debug";

    /** 相邻两次装载间隔小于此值 → 视为「快速重启」 */
    private static final long FAST_RESTART_MS = 15_000L;
    /** 连续快速重启达到此次数 → 判定崩溃循环 */
    private static final int FAST_RESTART_LIMIT = 3;
    /** 最多保留的历史启动时间戳数量 */
    private static final int KEEP = 6;

    private static final String DIR = "/data/user_de/0/com.android.systemui/";
    private static final String[] CANDIDATES = {
            DIR + NAME,
            "/data/data/com.android.systemui/" + NAME,
            "/data/user/0/com.android.systemui/" + NAME,
    };

    private static boolean decided;
    private static boolean allowed = true;

    private Guard() {}

    /** true = 本次可以装 hook；false = 判定崩溃循环，本次放行系统原绘制 */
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

    /** 调试旁路是否开启（存在 debug 文件即视为开启）。 */
    static boolean bypassed() {
        try {
            return new File(DIR + NAME_DEBUG).exists();
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean compute() {
        // ---- 调试旁路：无条件放行 ----
        if (bypassed()) {
            Log.w(TAG, "guard: bypassed by " + NAME_DEBUG + " (仅调试用，记得删除)");
            return true;
        }

        File f = pick();
        if (f == null) return true;          // 没有可用落盘点 -> 不做限制

        long now = SystemClock.uptimeMillis();
        List<Long> hist = new ArrayList<>();
        try {
            String s = read(f);
            if (s != null) {
                for (String part : s.trim().split(",")) {
                    if (part.isEmpty()) continue;
                    try {
                        hist.add(Long.parseLong(part.trim()));
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
        } catch (Throwable ignored) {
        }

        // 只保留「比当前 uptime 小」的历史（重启后旧的自动作废）
        List<Long> valid = new ArrayList<>();
        for (Long t : hist) {
            if (t != null && t > 0 && t <= now) valid.add(t);
        }

        // 统计连续快速重启次数（从最新往前看相邻间隔）
        int fast = 0;
        long prev = now;
        for (int i = valid.size() - 1; i >= 0; i--) {
            long t = valid.get(i);
            if (prev - t < FAST_RESTART_MS) {
                fast++;
                prev = t;
            } else {
                break;
            }
        }

        // 记录本次启动
        valid.add(now);
        while (valid.size() > KEEP) valid.remove(0);
        try {
            StringBuilder sb = new StringBuilder();
            for (Long t : valid) {
                if (sb.length() > 0) sb.append(',');
                sb.append(t);
            }
            write(f, sb.toString());
        } catch (Throwable ignored) {
        }

        if (fast >= FAST_RESTART_LIMIT) {
            Log.e(TAG, "guard: " + fast + " consecutive fast restarts (<"
                    + (FAST_RESTART_MS / 1000) + "s) -> skip hooks this load"
                    + " (avoid SystemUI crash loop)");
            writeSibling(f, NAME_TRIPPED, fast + " @uptime=" + now
                    + " history=" + valid);
            return false;
        }

        if (fast > 0) {
            Log.w(TAG, "guard: fast restart #" + fast + " (limit "
                    + FAST_RESTART_LIMIT + "), hooks still enabled");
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

    private static void writeSibling(File base, String name, String body) {
        try {
            File dir = base.getParentFile();
            if (dir == null) return;
            write(new File(dir, name), body);
        } catch (Throwable ignored) {
        }
    }

    private static String read(File f) {
        RandomAccessFile raf = null;
        try {
            raf = new RandomAccessFile(f, "r");
            byte[] buf = new byte[(int) Math.min(raf.length(), 128L)];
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

package com.android.originchanger;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.SystemClock;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * 模块「自我修复」引擎（不依赖 Xposed 注入，可直接由 Activity / Receiver 调用）。
 *
 * 背景（2026-11-09 实机）：从 Vector 换成 Zygisk Next 1.5.2 + LSPosed 2.2.1 后，
 * 配置库全对（enabled=1 / scope 勾选 / apk_path 一致）、lspctl 显示 connected，
 * 但 zygisk 模块没下发到 app 进程，模块一个都没加载。实测结论：
 *   · 重启 SystemUI、ctl.restart zygote、单独重建 lspd daemon —— 全部无效
 *   · `ksud soft-reboot`（= KSU 管理器软重启）才能让 zygote 与 lspd 一起重建，
 *     且不整机关机、不丢临时 root
 *
 * 因此自愈链 = 修库/清标记 → 补装管理器 → 复位 ZygiskNext 注入方式 → 软重启 → 验证。
 *
 * 2026-11-09 v3：用户确认 LSPosed 管理器显示「未激活」、手动软重启也无效
 * → 根因锁定在框架层（liblsposed.so 没进 zygote），与模块/配置/scope 无关。
 * 本版改为深度诊断优先：把 zygiskd 用法、KSU 模块列表与 disable 标记、
 * LSPosed 模块目录、配置库、框架错误日志一次性 dump 进报告；撤销 v2 引入的
 * exp_hook disable 倒退；**默认不自动软重启**（已实测无效且会打断手机），
 * 只有确实删掉 KSU 模块 disable 标记时才重启一次。
 *
 * 2026-11-09 v2 修正：首版用「logcat 里出现 originchanger」当健康兜底，
 * 结果被包名 / 安装 / Activity 启动日志污染（LOGCAT_HIT=46），误判「健康」
 * 而一次修复都没执行。现改为只认硬证据：模块加载标记、guard、
 * SystemUI 进程里的 LSPosed 注入痕迹、modules_*.log 实质内容。
 *
 * 两段式：软重启会杀掉本 App 进程，所以「验证」必须持久化成 pending 状态，
 * 由开机广播 / 90 秒后的 alarm / 用户再次打开 App 收尾，形成闭环。
 * 报告在发起软重启「之前」先落盘，否则进程被杀会留下旧报告误导判断。
 *
 * 节流：10 分钟内最多一次软重启，连续失败 2 次即停并给出「框架不兼容」结论。
 */
public final class SelfHeal {

    public interface Sink { void line(String s); }

    public static final String ACTION_VERIFY = "com.android.originchanger.SELFHEAL_VERIFY";
    public static final String REPORT_PUBLIC = "/sdcard/Download/BH_selfheal_report.txt";

    private static final String PREF = "originchanger_selfheal";
    private static final String K_PENDING  = "pending_verify";
    private static final String K_REPAIR   = "last_repair_ms";
    private static final String K_REBOOT   = "last_soft_reboot_ms";
    private static final String K_FAILS    = "consecutive_fail";
    private static final String K_RESULT   = "last_result";
    /** 修复前 SystemUI 里的注入痕迹计数，验证时用来判断「是否新增了注入」 */
    private static final String K_INJECT0  = "inject_before";

    /** v3：深度诊断模式——跳过软重启验证闭环、默认不软重启，保证每次都能出完整报告 */
    private static final boolean DEEP_DIAG = true;

    private static final long COOLDOWN_MS   = 10 * 60 * 1000L;
    private static final int  MAX_FAILS     = 2;
    private static final long VERIFY_DELAY  = 90_000L;
    /** 修复后给模块加载留的宽限：期间验证未通过不算失败，只保留 pending */
    private static final long WAIT_GRACE_MS = 3 * 60 * 1000L;

    private static final String PKG   = "com.android.originchanger";
    private static final String SCOPE = "com.android.systemui";
    private static final String DB    = "/data/adb/lspd/config/modules_config.db";
    private static final String LDIR  = "/data/adb/modules/zygisk_lsposed";
    private static final String ZD    = "/data/adb/modules/zygisksu/bin/zygiskd";
    private static final String BAK   = "/data/local/tmp/bh-selfheal-backup.db";
    /** 修复时创建的基准文件：验证用 -nt 判断标记是不是「本次修复之后」新生成的 */
    private static final String BASE  = "/data/local/tmp/bh-selfheal-base";

    private static final Sink NOOP = new Sink() {
        @Override public void line(String s) { }
    };

    private SelfHeal() {}

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    /**
     * ⚠⚠ 2026-11-13 自愈整体停用（用户明令）。
     *
     * 实测代价：
     *   · VectorRestore 会 `kill -9 zygote64` 重建 framework —— 说是「软重启
     *     不关机」，实际就是把手机重启一遍，用户完全不能接受
     *   · waitFramework() 每 5s 起一个 su 进程轮询 24 轮（≈2 分钟），叠加
     *     SignalStyler 的 400/800ms 常驻轮询 → CPU 常驻高负载、持续发热
     *   · 修复从来没真正解决过布局问题，纯属无效折腾
     *
     * 结论：自愈链废弃。这里直接返回，不再调用 VectorRestore（连带断掉
     * kill zygote / 冷启 daemon / 重启 SystemUI 全部副作用）。
     * 保留方法签名只为 RepairActivity 等旧调用点不报错。
     */
    public static String run(Context ctx, Sink sink, boolean auto) {
        final String msg = "自愈已停用（v20）：不再执行任何修复、不再重启 zygote/SystemUI。"
                + "\n本模块只做状态栏样式渲染，不再做框架修复。";
        if (sink != null) sink.line(msg);
        return msg;
    }

    /** v3 深度诊断逻辑，保留备用（v4 不再走） */
    private static String legacyRun(Context ctx, Sink sink, boolean auto) {
        final Sink out = sink == null ? NOOP : sink;
        final SharedPreferences p = prefs(ctx);
        final long now = System.currentTimeMillis();
        // v3：清掉 v2 遗留的 pending / 失败计数，避免历史状态干扰深度诊断
        if (DEEP_DIAG && (p.getBoolean(K_PENDING, false) || p.getInt(K_FAILS, 0) != 0)) {
            p.edit().putBoolean(K_PENDING, false).putInt(K_FAILS, 0).apply();
        }

        final Emitter e = new Emitter(out);
        e.line("OriginChanger 自愈 v3 · 深度诊断  " + stamp(now) + (auto ? "  [自动]" : "  [手动]"));
        e.line("目标：定位 LSPosed 管理器「未激活」的根因；本版默认不自动软重启。");
        e.line("健康判据：模块加载标记 / guard / SystemUI 里的 LSPosed 注入痕迹 / modules 日志。\n"
                + "（logcat 里出现包名不算证据——安装与 Activity 日志也会命中）\n");

        // ---------- 1) 只读体检 ----------
        e.line("== 1) 体检 ==");
        String probe = su(probeCommands());
        e.line(probe.trim().isEmpty() ? "(root shell 无输出)" : probe.trim());
        if (!probe.contains("uid=0")) {
            String r = "STOP：拿不到 root。请在本 App 弹出授权时允许；临时 root 需先弄好。";
            e.line("\n" + r);
            return finish(ctx, p, e, r);
        }

        Probe st = parseProbe(probe);
        long inject0 = p.getLong(K_INJECT0, 0L);
        e.line("root=OK  lspctl=" + (st.connected ? "connected" : "not-connected")
                + "  manager=" + (st.manager ? "已装" : "缺失")
                + "  manager.apk=" + (st.managerApk ? "有" : "无")
                + "  sqlite3=" + (st.sqlite ? "有" : "无")
                + "  ksud=" + (st.ksud ? "有" : "无"));
        e.line("判据明细：标记 mtime=" + st.markMax + " guard=" + st.guardMax
                + "  新标记=" + (st.markNewer || st.guardNewer)
                + "  注入痕迹=" + st.inject + "(修复前=" + inject0 + ")"
                + "  modules日志=" + st.modLogBytes + "B  hook日志=" + st.logHits
                + "  now=" + st.nowSec);

        boolean healthy = isHealthy(st, p.getLong(K_REPAIR, 0L), inject0);
        e.line("判定：" + (healthy ? "模块已被注入（健康）" : "模块未注入 → 需要修复"));

        // ---------- 2) 上次软重启的验证收尾（v3 深度诊断模式跳过，避免提前 return 挡掉报告） ----------
        if (!DEEP_DIAG && p.getBoolean(K_PENDING, false)) {
            e.line("\n== 2) 上次软重启的验证 ==");
            if (healthy) {
                p.edit().putBoolean(K_PENDING, false).putInt(K_FAILS, 0).apply();
                String r = "✓ 自愈成功：模块已重新注入 SystemUI，状态栏镂空电池应已恢复。";
                e.line(r);
                return finish(ctx, p, e, r);
            }
            long since = now - p.getLong(K_REPAIR, 0L);
            if (since < WAIT_GRACE_MS) {
                scheduleVerify(ctx);
                String r = "修复已发起 " + (since / 1000L) + " 秒，还没出现加载标记（framework 可能刚起来）。\n"
                        + "待验证状态保留，不会重复软重启。约 90 秒后自动再验，或稍后再打开一次本 App。";
                e.line("\n" + r);
                return finish(ctx, p, e, r);
            }
            int fails = p.getInt(K_FAILS, 0) + 1;
            p.edit().putBoolean(K_PENDING, false).putInt(K_FAILS, fails).apply();
            e.line("验证失败（连续第 " + fails + " 次）。");
            if (fails >= MAX_FAILS) {
                String r = "连续 " + fails + " 次修复后模块仍未被注入。\n"
                        + "结论：不是配置/模块代码问题，而是当前框架组合没把 libxposed 102 模块下发到 app 进程。\n"
                        + "建议换回支持 libxposed 102 的框架（JingMatrix LSPosed / Vector 系），"
                        + "或换与 Zygisk Next 匹配的 LSPosed 版本；本 App 不再自动软重启，避免循环。";
                e.line("\n" + r);
                return finish(ctx, p, e, r);
            }
        }

        // ---------- 3) 健康则什么都不动 ----------
        if (healthy && !p.getBoolean(K_PENDING, false)) {
            String r = "✓ 当前健康，未做任何改动（不会软重启、不会打断手机）。";
            e.line("\n" + r);
            return finish(ctx, p, e, r);
        }

        // v3 不再熔断诊断：本版默认不软重启，循环风险已消除，深度报告必须每次都能出。
        // ---------- 4) 修库 + 清标记 + 补管理器 + 撤销 v2 复位 ----------
        if (!st.sqlite) {
            String r = "STOP：设备没有 sqlite3，无法安全在线改库（覆盖被 WAL 打开的主库会毁配置）。";
            e.line("\n" + r);
            return finish(ctx, p, e, r);
        }

        e.line("\n== 3) 修配置库 / 清标记 / 撤销 v2 复位 / 清 KSU disable 标记 ==");
        String fix = su(fixCommands(st.manager));
        e.line(fix.trim().isEmpty() ? "(无输出)" : fix.trim());
        if (!fix.contains("BH_FIX_DONE")) {
            String r = "STOP：修复命令未跑完，未发起软重启；看上面输出。";
            e.line("\n" + r);
            return finish(ctx, p, e, r);
        }
        long repairedAt = System.currentTimeMillis();
        p.edit().putLong(K_REPAIR, repairedAt)
                .putLong(K_INJECT0, st.inject).apply();
        e.line("✓ 配置已复位，加载标记已清空（时间戳基准 " + (repairedAt / 1000) + "）");

        // v3：管理器「未激活」属框架层问题，软重启已实测无效且会打断手机。
        // 只有确实删掉了 KSU 模块的 disable 标记（确定性修复）才值得重启一次让它生效。
        boolean removedDisable = fix.contains("BH_DISABLE_REMOVED=1");
        if (!removedDisable) {
            String r = "✓ 深度诊断与确定性修复完成，本轮未发起软重启。\n"
                    + "原因：LSPosed 管理器显示「未激活」是框架层问题，软重启已实测无效；"
                    + "反复黑屏只会打扰手机。\n"
                    + "请把本报告发回——内含 zygiskd 用法、KSU 模块列表与 disable 标记、"
                    + "LSPosed 模块目录、配置库内容、框架错误日志。";
            e.line("\n" + r);
            return finish(ctx, p, e, r);
        }
        e.line("检测到并删除了 KSU 模块的 disable 标记 → 这次值得软重启一次使其生效。");

        // ---------- 5) 软重启（带节流） ----------
        long lastReboot = p.getLong(K_REBOOT, 0L);
        long waitMin = (COOLDOWN_MS - (now - lastReboot)) / 60000L;
        if (!st.ksud || (now - lastReboot) < COOLDOWN_MS) {
            String r = "未完成软重启："
                    + (!st.ksud ? "设备上找不到 ksud。" : "距上次软重启不足 10 分钟（还需约 "
                    + Math.max(1, waitMin) + " 分钟）。")
                    + "\n轻修已完成。请稍后再打开一次本 App（会自动继续），"
                    + "或去 KSU 管理器点一次「软重启」；别整机关机，会丢临时 root。";
            e.line("\n" + r);
            return finish(ctx, p, e, r);
        }

        // v7：即使用户态 legacy 分支被意外调用，也绝不软重启（用户 2026-11-09 明令停止该循环）。
        e.line("\n== 4) legacy 分支：软重启已禁用（v7 零软重启）==");
        String rb = su(Arrays.asList(
                "echo LEGACY_REBOOT_DISABLED_V7",
                "echo BH_REBOOT_SKIPPED"));
        e.line(rb.trim().isEmpty() ? "(无输出)" : rb.trim());

        p.edit().putBoolean(K_PENDING, true)
                .putLong(K_REBOOT, System.currentTimeMillis()).apply();
        scheduleVerify(ctx);

        String r = "本分支未发起软重启（v7 起所有软重启已停止）。\n"
                + "轻修已完成，请再打开一次「BH 自愈」收尾。期间不要整机关机。";
        e.line("\n" + r);
        return finish(ctx, p, e, r);
    }

    /** v4：后台闹钟的验证同样委托给 VectorRestore */
    /** ⚠⚠ 2026-11-13 同步停用：验证也不做了，避免再触发 VectorRestore。 */
    public static String verifyOnly(Context ctx, Sink sink) {
        final String msg = "自愈验证已停用（v20）。";
        if (sink != null) sink.line(msg);
        return msg;
    }

    /** v3 验证逻辑，保留备用 */
    private static String legacyVerifyOnly(Context ctx, Sink sink) {
        final Sink out = sink == null ? NOOP : sink;
        final SharedPreferences p = prefs(ctx);
        Emitter e = new Emitter(out);
        e.line("OriginChanger 自愈 v3 · 验证  " + stamp(System.currentTimeMillis()));
        if (!p.getBoolean(K_PENDING, false)) {
            String r = "没有待验证的修复任务，未做任何改动。";
            e.line(r);
            return finish(ctx, p, e, r);
        }
        String probe = su(probeCommands());
        e.line(probe.trim().isEmpty() ? "(root shell 无输出)" : probe.trim());
        if (!probe.contains("uid=0")) {
            String r = "STOP：验证时拿不到 root，状态保留，下次打开 App 会重试。";
            e.line(r);
            return finish(ctx, p, e, r);
        }
        Probe st = parseProbe(probe);
        long inject0 = p.getLong(K_INJECT0, 0L);
        if (isHealthy(st, p.getLong(K_REPAIR, 0L), inject0)) {
            p.edit().putBoolean(K_PENDING, false).putInt(K_FAILS, 0).apply();
            String r = "✓ 自愈成功：模块已重新注入 SystemUI。";
            e.line(r);
            return finish(ctx, p, e, r);
        }
        long since = System.currentTimeMillis() - p.getLong(K_REPAIR, 0L);
        if (since < WAIT_GRACE_MS) {
            scheduleVerify(ctx);          // 宽限期内每 90s 再验一次，不消耗失败次数
            String r = "尚未检测到加载标记（修复后 " + (since / 1000L)
                    + " 秒，注入痕迹=" + st.inject + "/修复前=" + inject0
                    + "），待验证状态保留，稍后自动重试。";
            e.line(r);
            return finish(ctx, p, e, r);
        }
        int fails = p.getInt(K_FAILS, 0) + 1;
        p.edit().putBoolean(K_PENDING, false).putInt(K_FAILS, fails).apply();
        String r = "验证未通过（连续 " + fails + " 次）。下次打开 App 会自动再修一轮。";
        e.line(r);
        return finish(ctx, p, e, r);
    }

    // ---------------------------------------------------------------- 判据

    /**
     * 只用硬证据判断模块是否已被框架注入。
     * 绝不把「logcat 里出现 originchanger」当证据：包名、安装、Activity 启动日志都会命中，
     * 2026-11-09 首版就是这样误报健康、导致修复链一次都没跑（LOGCAT_HIT=46 但标记=0）。
     */
    private static boolean isHealthy(Probe st, long repairMs, long injectBefore) {
        if (repairMs > 0) {
            if (st.markNewer || st.guardNewer) return true;        // 本次修复后新写的标记
            if (st.inject > injectBefore) return true;              // 修复后才出现的注入痕迹
            long base = repairMs / 1000L;
            if (st.markMax >= base - 2 || st.guardMax >= base - 2) return true;
            return st.modLogBytes > 21L && st.inject > 0;          // 双证据才算
        }
        // 没有修复记录（首次运行）：宽松一点，但仍不认 logcat 命中
        long recent = st.nowSec - 2 * 3600L;
        if (st.markMax >= recent || st.guardMax >= recent) return true;
        if (st.modLogBytes > 21L) return true;      // modules 日志有实质内容
        // 单独的「SystemUI 里有 lsposed 映射」不算证据：可能只是 zygisk 注入成功、
        // 但 LSPosed 模块没下发（2026-11-09 实测就是这个状态）。只留在「有修复记录」
        // 分支里作为「注入痕迹比修复前变多」的增量判据。
        return false;
    }

    private static final class Probe {
        boolean connected, manager, managerApk, sqlite, ksud;
        boolean markNewer, guardNewer;
        long markMax, guardMax, modLogBytes, logHits, nowSec, inject;
    }

    private static Probe parseProbe(String s) {
        Probe p = new Probe();
        p.connected  = s.contains("System server: connected");
        p.manager    = s.contains("MANAGER=yes");
        p.managerApk = s.contains("MANAGER_APK=yes");
        p.sqlite     = s.contains("SQLITE3=/");
        p.ksud       = s.contains("KSUD=yes");
        p.markNewer  = s.contains("MARK_NEWER=1");
        p.guardNewer = s.contains("GUARD_NEWER=1");
        p.markMax    = num(s, "MARK_MAX=");
        p.guardMax   = num(s, "GUARD_MAX=");
        p.modLogBytes = num(s, "MODLOG=");
        p.logHits    = num(s, "LOGCAT_HIT=");
        p.inject     = num(s, "INJECT_MAP=") + num(s, "INJECT_FD=");
        p.nowSec     = num(s, "NOW=");
        return p;
    }

    private static long num(String s, String key) {
        for (String line : s.split("\n")) {
            String t = line.trim();
            if (t.startsWith(key)) {
                String v = t.substring(key.length()).trim().replaceAll("[^0-9]", "");
                try { return v.isEmpty() ? 0L : Long.parseLong(v); } catch (Throwable ignored) {}
            }
        }
        return 0L;
    }

    // ---------------------------------------------------------------- shell

    private static List<String> probeCommands() {
        List<String> a = new ArrayList<>();
        a.add("id");
        a.add("echo '--- lspctl ---'");
        a.add("[ -f " + LDIR + "/lspctl ] && " + LDIR + "/lspctl status 2>&1 | head -8");
        a.add("echo '--- zygiskd ---'");
        a.add("[ -x " + ZD + " ] && { timeout 5 " + ZD + " status </dev/null 2>&1 | head -20; } || echo ZD_MISSING");
        a.add("echo ZN_DIR=$(ls /data/adb/modules/zygisksu/ 2>/dev/null | tr '\\n' ' ')");
        a.add("echo ZN_MODULES=$(ls /data/adb/modules/zygisksu/zygisk/ 2>/dev/null | tr '\\n' ' ')");
        a.add("echo '--- tools ---'");
        a.add("echo SQLITE3=$(command -v sqlite3 2>/dev/null)");
        a.add("command -v ksud >/dev/null 2>&1 && echo KSUD=yes || echo KSUD=no");
        a.add("pm list packages 2>/dev/null | grep -q '^package:org.lsposed.manager$' "
                + "&& echo MANAGER=yes || echo MANAGER=no");
        a.add("MAPK=\"\"; for z in " + LDIR + "/manager.apk /data/adb/lspd/manager.apk "
                + "/data/local/tmp/manager.apk; do [ -f \"$z\" ] && MAPK=\"$z\"; done; "
                + "[ -n \"$MAPK\" ] && echo MANAGER_APK=yes || echo MANAGER_APK=no");
        a.add("echo '--- apk ---'");
        a.add("pm path " + PKG);
        a.add("echo '--- health marks ---'");
        StringBuilder m = new StringBuilder("echo \"MARK_MAX=$(");
        m.append("for f in");
        for (String x : Health.MARK_PATHS) m.append(' ').append(x);
        m.append("; do stat -c %Y \"$f\" 2>/dev/null; done | sort -n | tail -1)\"");
        a.add(m.toString());
        StringBuilder g = new StringBuilder("echo \"GUARD_MAX=$(");
        g.append("for f in");
        for (String x : Health.GUARD_PATHS) g.append(' ').append(x);
        g.append("; do stat -c %Y \"$f\" 2>/dev/null; done | sort -n | tail -1)\"");
        a.add(g.toString());
        a.add(newerLine("MARK_NEWER", Health.MARK_PATHS));
        a.add(newerLine("GUARD_NEWER", Health.GUARD_PATHS));
        a.add("echo NOW=$(date +%s)");
        a.add("echo \"MODLOG=$(f=$(ls -t /data/adb/lspd/log/modules_*.log 2>/dev/null | head -1); "
                + "if [ -n \"$f\" ]; then wc -c < \"$f\"; else echo 0; fi)\"");
        // hook 专属日志（只做诊断展示，绝不作为健康判据）
        a.add("echo \"LOGCAT_HIT=$(logcat -d -t 3000 2>/dev/null | grep -cE ' (OriginChanger|OC-): ')\"");
        // 最硬的注入证据：SystemUI 进程里有没有 LSPosed 的内存映射 / framework.dex fd
        a.add("echo '--- injection evidence ---'");
        a.add("SUI=$(pidof com.android.systemui 2>/dev/null)");
        a.add("echo SUI_PIDS=$SUI");
        // 只认 lsposed：libzygisk 仅代表 ZygiskNext 自己注入成功，不代表 LSPosed 模块下发
        a.add("echo \"INJECT_MAP=$(for q in $SUI; do grep -qi lsposed /proc/$q/maps 2>/dev/null && echo x; done | wc -l)\"");
        a.add("echo \"INJECT_FD=$(for q in $SUI; do ls -l /proc/$q/fd 2>/dev/null | grep -qiE 'framework.dex|lsposed' && echo x; done | wc -l)\"");
        a.add("echo '--- lspd verbose tail ---'");
        a.add("f=$(ls -t /data/adb/lspd/log/verbose_*.log 2>/dev/null | head -1); "
                + "echo LSPD_LOG=$f; [ -n \"$f\" ] && tail -n 6 \"$f\" 2>/dev/null");
        // ---- v3 深度诊断：把框架「未激活」的定位材料一次性拉全 ----
        a.add("echo '--- zygiskd usage (真实子命令名) ---'");
        a.add("[ -x " + ZD + " ] && { echo ZD_HELP; timeout 5 " + ZD
                + " --help </dev/null 2>&1 | head -30; echo ZD_NOARG; timeout 5 " + ZD
                + " </dev/null 2>&1 | head -30; } || echo ZD_MISSING");
        a.add("echo '--- ksud module list ---'");
        a.add("timeout 10 ksud module list </dev/null 2>&1 | head -40");
        a.add("echo '--- KSU module dirs (找 disable 标记) ---'");
        a.add("for d in /data/adb/modules/*; do [ -d \"$d\" ] || continue; "
                + "echo MODDIR=$d; ls -la \"$d\" 2>/dev/null | head -25; done");
        a.add("echo '--- zygisk_lsposed tree ---'");
        a.add("ls -laR /data/adb/modules/zygisk_lsposed/ 2>/dev/null | head -90");
        a.add("echo '--- lspd dirs ---'");
        a.add("ls -la /data/adb/lspd/ /data/adb/lspd/config/ 2>/dev/null | head -50");
        a.add("echo '--- lspctl usage ---'");
        a.add("[ -f " + LDIR + "/lspctl ] && { timeout 5 " + LDIR
                + "/lspctl --help </dev/null 2>&1 | head -30; } || echo NO_LSPCTL");
        a.add("echo '--- module db ---'");
        a.add("sqlite3 " + DB + " \"select module_pkg_name||'|'||apk_path from modules;\" 2>/dev/null | head -20");
        a.add("sqlite3 " + DB + " \"select module_pkg_name||'|'||user_id||'|'||enabled from modules_state;\" 2>/dev/null | head -20");
        a.add("echo '--- framework errors ---'");
        a.add("logcat -d -t 4000 2>/dev/null | grep -iE 'zygisk|lsposed|zn-daemon|liblsposed|dlopen|failed to load' | tail -25");
        a.add("echo BH_PROBE_DONE");
        return a;
    }

    /** 生成一个不依赖 stat 的「标记比基准文件新」判据 */
    private static String newerLine(String key, String[] paths) {
        StringBuilder s = new StringBuilder("if [ -f ").append(BASE)
                .append(" ]; then echo \"").append(key).append("=$(for f in");
        for (String x : paths) s.append(' ').append(x);
        s.append("; do [ -f \"$f\" ] && [ \"$f\" -nt ").append(BASE)
                .append(" ] && echo 1; done | head -1)\"; else echo ")
                .append(key).append("=0; fi");
        return s.toString();
    }

    private static List<String> fixCommands(boolean managerInstalled) {
        List<String> b = new ArrayList<>();
        b.add("if command -v sqlite3 >/dev/null 2>&1; then "
                + "sqlite3 " + DB + " \".backup " + BAK + "\"; else cp " + DB + " " + BAK + "; fi");
        b.add("echo BACKUP=" + BAK);
        b.add("NEWPATH=$(pm path " + PKG + " | sed -n 's/^package://p' | head -1)");
        b.add("echo NEWPATH=$NEWPATH");
        b.add("[ -n \"$NEWPATH\" ] && sqlite3 " + DB + " \"INSERT OR IGNORE INTO modules"
                + "(module_pkg_name,apk_path) VALUES('" + PKG + "','$NEWPATH'); "
                + "UPDATE modules SET apk_path='$NEWPATH' WHERE module_pkg_name='" + PKG + "';\" 2>&1");
        b.add("sqlite3 " + DB + " \"INSERT OR REPLACE INTO modules_state"
                + "(module_pkg_name,user_id,enabled,scope_request_blocked) "
                + "VALUES('" + PKG + "',0,1,0);\" 2>&1");
        b.add("sqlite3 " + DB + " \"INSERT OR IGNORE INTO scope"
                + "(module_pkg_name,app_pkg_name,user_id) "
                + "VALUES('" + PKG + "','" + SCOPE + "',0);\" 2>&1");
        b.add("echo '--- after ---'");
        b.add("sqlite3 " + DB + " \"select 'PATH='||apk_path from modules where module_pkg_name='"
                + PKG + "';\" 2>&1");
        b.add("sqlite3 " + DB + " \"select 'ENABLED='||enabled from modules_state "
                + "where module_pkg_name='" + PKG + "' and user_id=0;\" 2>&1");
        b.add("sqlite3 " + DB + " \"select 'SCOPE='||count(*) from scope where module_pkg_name='"
                + PKG + "' and app_pkg_name='" + SCOPE + "';\" 2>&1");
        b.add("echo '--- clear marks / set baseline ---'");
        for (String x : Health.MARK_PATHS) b.add("rm -f " + x);
        for (String x : Health.GUARD_PATHS) b.add("rm -f " + x);
        b.add("rm -f " + BASE + "; touch " + BASE);
        if (!managerInstalled) {
            b.add("echo '--- install manager ---'");
            b.add("MAPK=\"\"; for z in " + LDIR + "/manager.apk /data/adb/lspd/manager.apk "
                    + "/data/local/tmp/manager.apk; do [ -f \"$z\" ] && MAPK=\"$z\"; done; "
                    + "if [ -n \"$MAPK\" ]; then echo MANAGER_SRC=$MAPK; "
                    + "pm install -r \"$MAPK\" 2>&1 | tail -3; echo MANAGER_INSTALL=done; "
                    + "else echo MANAGER_APK_MISSING; fi");
        }
        // v3：撤销 v2 引入的倒退（exp_hook disable 把 hook_mode 255→0），
        // 并清掉 KSU 模块 disable 标记（11-08 在 zygisk_vector 上踩过同样的坑）。
        // 不再猜 hook-mode / memory-type / linker 的参数值：由 deep probe 里的
        // zygiskd --help 给出真实用法后，下一轮再精确恢复。
        b.add("echo '--- revert v2 regression / clear KSU disable marks ---'");
        b.add("BH_DISABLE_REMOVED=0");
        b.add("for m in zygisksu zygisk_lsposed; do "
                + "if [ -f /data/adb/modules/$m/disable ]; then "
                + "rm -f /data/adb/modules/$m/disable; echo REMOVED_DISABLE=$m; "
                + "BH_DISABLE_REMOVED=1; fi; done");
        b.add("echo BH_DISABLE_REMOVED=$BH_DISABLE_REMOVED");
        b.add("[ -x " + ZD + " ] && { echo ZD_EXPHOOK_ENABLE; " + ZD
                + " exp_hook enable 2>&1; echo ZD_STATUS_AFTER; " + ZD
                + " status 2>&1 | head -20; } || echo ZD_MISSING");
        b.add("echo '--- lspctl after ---'");
        b.add("[ -f " + LDIR + "/lspctl ] && " + LDIR + "/lspctl status 2>&1 | head -10");
        b.add("echo BH_FIX_DONE");
        return b;
    }

    /** 一次 su 会话跑完所有命令，减少临时 root 的授权弹窗次数（package 内供 VectorRestore 复用） */
    static String su(List<String> cmds) {
        StringBuilder s = new StringBuilder();
        for (String c : cmds) s.append(c).append('\n');
        String out = runSu(s.toString(), true);
        if (out == null || out.trim().isEmpty()) {
            return "[su -c 无输出，已回退 stdin 模式]\n" + runSu(s.toString(), false);
        }
        return out;
    }

    private static String runSu(String script, boolean asArg) {
        final StringBuilder sb = new StringBuilder();
        java.lang.Process p = null;
        Thread reader = null;
        try {
            if (asArg) {
                p = new ProcessBuilder("su", "-c", script).redirectErrorStream(true).start();
            } else {
                p = new ProcessBuilder("su").redirectErrorStream(true).start();
                OutputStream os = p.getOutputStream();
                os.write(script.getBytes(StandardCharsets.UTF_8));
                os.write("exit\n".getBytes(StandardCharsets.UTF_8));
                os.flush();
                try { os.close(); } catch (Throwable ignored) {}
            }
            final java.lang.Process fp = p;
            reader = new Thread(new Runnable() {
                @Override public void run() {
                    try (BufferedReader br = new BufferedReader(
                            new InputStreamReader(fp.getInputStream(), StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = br.readLine()) != null) {
                            synchronized (sb) { sb.append(line).append('\n'); }
                        }
                    } catch (Throwable ignored) {}
                }
            }, "bh-selfheal-su");
            reader.start();
            boolean done = p.waitFor(90, TimeUnit.SECONDS);
            if (!done) {
                p.destroyForcibly();
                synchronized (sb) { sb.append("[su timeout 90s]\n"); }
            }
            reader.join(2000);
        } catch (Throwable t) {
            synchronized (sb) { sb.append("[su failed] ").append(t).append('\n'); }
            if (p != null) p.destroyForcibly();
        }
        synchronized (sb) { return sb.toString(); }
    }

    // ---------------------------------------------------------------- 报告 / 调度

    static void scheduleVerify(Context ctx) {
        try {
            AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
            Intent i = new Intent(ACTION_VERIFY).setPackage(ctx.getPackageName());
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (android.os.Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
            PendingIntent pi = PendingIntent.getBroadcast(ctx, 11, i, flags);
            am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    SystemClock.elapsedRealtime() + VERIFY_DELAY, pi);
        } catch (Throwable ignored) {}
    }

    /** 把当前进度写进公开报告（软重启前调用，避免进程被杀留下旧报告） */
    private static void persist(Context ctx, Emitter e, String note) {
        String text = e.report.toString()
                + "\n===== 进度 =====\n" + note + "\n"
                + "\n报告文件：" + REPORT_PUBLIC + "\n";
        writeReportFile(ctx, text);
    }

    private static String finish(Context ctx, SharedPreferences p, Emitter e, String result) {
        p.edit().putString(K_RESULT, result).apply();
        String text = e.report.toString();
        text += "\n===== 结论 =====\n" + result + "\n"
                + "\n报告文件：" + REPORT_PUBLIC + "\n";
        writeReportFile(ctx, text);
        e.line("\n报告已存：" + REPORT_PUBLIC);
        return text;
    }

    static void writeReportFile(Context ctx, String text) {
        try {
            File f = new File(ctx.getFilesDir(), "selfheal_report.txt");
            FileOutputStream o = null;
            try {
                o = new FileOutputStream(f, false);
                o.write(text.getBytes("UTF-8"));
                o.flush();
            } finally {
                if (o != null) try { o.close(); } catch (Throwable ignored) {}
            }
            su(Arrays.asList(
                    "mkdir -p /sdcard/Download 2>/dev/null",
                    "cat " + f.getAbsolutePath() + " > " + REPORT_PUBLIC + " 2>/dev/null",
                    "chmod 644 " + REPORT_PUBLIC + " 2>/dev/null"));
        } catch (Throwable ignored) {}
    }

    static String stamp(long ms) {
        try {
            return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(new Date(ms));
        } catch (Throwable t) { return Long.toString(ms); }
    }

    private static final class Emitter {
        final Sink sink;
        final StringBuilder report = new StringBuilder();
        Emitter(Sink s) { sink = s; }
        void line(String s) {
            report.append(s).append('\n');
            // v3 深度诊断会 dump 模块目录/配置库/框架日志，缓冲太小会砍掉开头的关键判据
            if (report.length() > 120000) report.delete(0, report.length() - 120000);
            try { sink.line(s); } catch (Throwable ignored) {}
        }
    }
}

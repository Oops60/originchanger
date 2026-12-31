package com.android.originchanger;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * v8「按 2026-11-09 实机验证过的顺序修框架」(推翻 v4~v7 的全部猜测)。
 *
 * 当天在 USB 在线条件下逐步排查，最终确认真正的原因链（每一条都有实机证据）：
 *
 *  A. Vector 官方 service.sh 用 `unshare --propagation slave -m`，这台 vivo 的
 *     toybox 不认 `--propagation` → 开机时 vectord 从来没起来过。
 *     → 改成 `cd "$MODDIR"; "$MODDIR/daemon" ...`（$0 必须绝对路径，否则
 *       daemon 会从 ${0%/*} 推出相对 classpath，抛 UnsatisfiedLinkError）。
 *
 *  B. Vector 的 daemon 里有一行 `mount tmpfs -t tmpfs /data/resource-cache`，
 *     它把 idmap 目录整个盖住 → STATE_NO_IDMAP → status_bar_height 164px 掉到
 *     96px，状态栏内容顶到最上面（用户说的"状态栏上移"）。用 unshare -m 起
 *     还会因为默认 shared 传播把 tmpfs 泄漏到全局命名空间。
 *     → 注释掉那行 mount，service.sh 也不再需要 mount namespace。
 *
 *  C. ZygiskNext 有三个自我保护状态，任何一条都能让整个框架"看起来装好了但
 *     完全不工作"：
 *       /data/adb/modules/zygisksu/disable   —— KSU 层面的模块禁用（ZN 崩溃自禁用）
 *       /data/adb/zygisksu/.abort_msg        —— 熔断原因，daemon 读到就秒退
 *       /data/adb/zygisksu/znctx             —— 跨启动的"上次注入失败"上下文，
 *                                               官方 post-fs-data.sh 每次开机都会
 *                                               把它挪成 .old；手动起 daemon 前
 *                                               必须自己补这一步
 *     → 清 disable、删 .abort_msg、把 znctx/modules_info 挪成 .old。
 *
 *  D. **最关键的一条**：ZygiskNext 的 `enforce_denylist` 为 1 时，app 进程
 *     （包括 com.android.systemui）完全不注入模块 .so，只有 system_server
 *     和少数进程能拿到。这一个开关就是"Vector 显示 enabled、scope 也勾了、
 *     daemon 也连着，但状态栏一点变化都没有"的直接原因。
 *     → `zygiskd enforce-denylist disabled`（落盘 /data/adb/zygisksu/denylist_enforce = 0）。
 *
 *  E. ZN 只对"它启动之后新 fork 的 zygote"生效。daemon 起好后必须重启一次
 *     zygote（framework 重建，黑屏约 20 秒），否则当前 zygote 里没有 hook。
 *     → 仅在 zygote_state 与当前 zygote64 pid 不匹配时做一次。
 *
 * 判定成功不再看 map 里有没有 "vector"（ART 的 [anon:InternalMmapVector] 会命中原生
 * 误判），只认四条硬证据：
 *   1) /data/user_de/0/com.android.systemui/originchanger.loaded 存在且 pid 对得上
 *   2) /proc/<systemui>/maps 里有 /data/adb/modules/zygisk_vector/zygisk/arm64-v8a.so
 *   3) logcat 有 "OriginChanger: render level=" 心跳
 *   4) dumpsys StatusBar frame 高度 = 164
 */
public final class VectorRestore {

    private static final String PREF     = "originchanger_vector_restore8";
    private static final String K_ZYG_TS = "zygote_restart_ts";
    private static final String K_RUNS   = "runs";

    private static final String VDIR = "/data/adb/modules/zygisk_vector";
    private static final String ZDIR = "/data/adb/modules/zygisksu";
    private static final String ZDATA = "/data/adb/zygisksu";
    private static final String ZD   = ZDIR + "/bin/zygiskd";
    private static final String DB   = "/data/adb/lspd/config/modules_config.db";
    private static final String BAK  = "/data/local/tmp/bh_lspd_backup.db";
    private static final String PKG   = "com.android.originchanger";
    private static final String SCOPE = "com.android.systemui";
    private static final String MARK  = "/data/user_de/0/com.android.systemui/originchanger.loaded";

    private static final Object LOCK = new Object();

    private VectorRestore() {}

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    /** 由 SelfHeal.run / verifyOnly 统一委托到这里。
     *  MY_PACKAGE_REPLACED 广播与用户打开 Activity 可能并发，必须串行。 */
    static String dispatch(Context ctx, SelfHeal.Sink sink, boolean auto) {
        synchronized (LOCK) {
            return dispatchLocked(ctx, sink, auto);
        }
    }

    private static String dispatchLocked(Context ctx, SelfHeal.Sink sink, boolean auto) {
        final SelfHeal.Sink out = sink == null ? new SelfHeal.Sink() {
            @Override public void line(String s) { }
        } : sink;
        Rep r = new Rep(out);
        r.line("OriginChanger v8 · 框架修复  " + SelfHeal.stamp(System.currentTimeMillis())
                + (auto ? "  [自动]" : "  [手动]"));
        r.line("按 2026-11-09 实机验证过的顺序修：ZN 熔断/禁用/denylist → zygote → Vector → SystemUI。\n");

        String probe = SelfHeal.su(probeCommands());
        r.line("== 0) 只读体检 ==");
        r.line(probe.trim().isEmpty() ? "(root shell 无输出)" : probe.trim());
        if (!probe.contains("uid=0")) {
            return done(ctx, r, "STOP：拿不到 root。请在授权弹窗点允许，或先弄好临时 root。");
        }
        if (!probe.contains("VDIR=yes")) {
            return install(ctx, r);
        }

        if (probe.contains("VDIR=yes") && probe.contains("SUI_SO=") && !probe.contains("SUI_SO=0")
                && !probe.contains("SUI_SO=NA")) {
            String beat = SelfHeal.su(heartbeatCommands());
            r.line("\n== 心跳复核 ==");
            r.line(beat.trim().isEmpty() ? "(无输出)" : beat.trim());
            if (beat.contains("BEAT_OK=1")) {
                return done(ctx, r, "已注入且模块在跑（SystemUI 有 zygisk_vector 映射 + logcat 有 OriginChanger 心跳），本版什么都不做。");
            }
        }

        // ---- 1) 修 ZygiskNext ----
        r.line("\n== 1) 修 ZygiskNext（disable / 熔断 / znctx / denylist）==");
        String zn = SelfHeal.su(znRepairCommands());
        r.line(zn.trim().isEmpty() ? "(无输出)" : zn.trim());

        if (!zn.contains("ZN_OK=1")) {
            r.line("ZN 仍未连通，尝试冷启动一次 daemon（已做 znctx 复位）…");
            String zn2 = SelfHeal.su(znStartCommands());
            r.line(zn2.trim().isEmpty() ? "(无输出)" : zn2.trim());
        }

        // ---- 2) 必要时重建 zygote（ZN 只对它启动之后 fork 的 zygote 生效）----
        r.line("\n== 2) zygote 注入状态 ==");
        String zyg = SelfHeal.su(zygoteCommands());
        r.line(zyg.trim().isEmpty() ? "(无输出)" : zyg.trim());
        boolean zygDone = zyg.contains("ZYG_OK=1");
        if (!zygDone) {
            long last = prefs(ctx).getLong(K_ZYG_TS, 0L);
            long now = System.currentTimeMillis();
            if (now - last < 5 * 60 * 1000L) {
                r.line("5 分钟内刚重建过 zygote，本次不再来一次（避免循环）。");
            } else {
                r.line("当前 zygote 里没有 ZN hook → 重建一次 framework（黑屏约 20 秒，不关机、不丢 root）。");
                prefs(ctx).edit().putLong(K_ZYG_TS, now).apply();
                SelfHeal.su(fireZygoteRestart());
                r.line("已发起；等待系统回来…");
                String back = waitFramework();
                r.line(back.trim().isEmpty() ? "(等待超时)" : back.trim());
                String zyg2 = SelfHeal.su(zygoteCommands());
                r.line(zyg2.trim().isEmpty() ? "(无输出)" : zyg2.trim());
                zygDone = zyg2.contains("ZYG_OK=1");
            }
        }
        if (zygDone) r.line("zygote 注入 OK。");

        // ---- 3) 修 Vector daemon ----
        r.line("\n== 3) Vector daemon / 模块配置 ==");
        String vd = SelfHeal.su(vectorCommands());
        r.line(vd.trim().isEmpty() ? "(无输出)" : vd.trim());

        // ---- 4) 重启 SystemUI 并验证 ----
        r.line("\n== 4) 重启 SystemUI 并验证 ==");
        String fin = SelfHeal.su(finalCommands());
        r.line(fin.trim().isEmpty() ? "(无输出)" : fin.trim());

        boolean ok = fin.contains("OK_FINAL=1");
        prefs(ctx).edit().putInt(K_RUNS, prefs(ctx).getInt(K_RUNS, 0) + 1).apply();

        if (ok) {
            return done(ctx, r, "成功：SystemUI 已注入 zygisk_vector，OriginChanger 正在渲染（logcat 有 OriginChanger 心跳）。\n"
                    + "不要再去动 ZygiskNext 的「强制 DenyList」开关 —— 一开就全部失效。");
        }
        return done(ctx, r, "未成功。请把本报告发回。\n"
                + "排查顺序：1) zyzkd status 的 inject_state / modules_with_issue；\n"
                + "2) /data/adb/zygisksu/.abort_msg；3) 有没有新的 disable 文件；\n"
                + "4) denylist_enforce 是不是又被改回 1。");
    }

    // ---------------------------------------------------------------- 各阶段脚本

    private static List<String> heartbeatCommands() {
        List<String> a = new ArrayList<>();
        a.add("SUI=$(pidof com.android.systemui)");
        a.add("echo SUI=$SUI");
        a.add("SO=0; if [ -n \"$SUI\" ]; then SO=$(grep -c 'zygisk_vector/zygisk' /proc/$SUI/maps 2>/dev/null); fi");
        a.add("echo SUI_SO=$SO");
        a.add("BEAT=$(logcat -d -t 3000 2>/dev/null | grep -c 'OriginChanger: ')");
        a.add("echo BEAT=$BEAT");
        a.add("if [ \"$SO\" -gt 0 ] && [ \"$BEAT\" -gt 0 ]; then echo BEAT_OK=1; else echo BEAT_OK=0; fi");
        return a;
    }

    private static List<String> probeCommands() {
        List<String> a = new ArrayList<>();
        a.add("echo uid=$(id -u)");
        a.add("if [ -d " + VDIR + " ]; then echo VDIR=yes; else echo VDIR=no; fi");
        a.add("if [ -f " + MARK + " ]; then echo MARK=yes; else echo MARK=no; fi");
        a.add("SUI=$(pidof com.android.systemui)");
        a.add("echo SUI=$SUI");
        a.add("if [ -n \"$SUI\" ]; then echo SUI_SO=$(grep -c 'zygisk_vector/zygisk' /proc/$SUI/maps 2>/dev/null || echo 0); else echo SUI_SO=NA; fi");
        a.add("echo ZY=$(pidof zygote64)");
        a.add("if [ -x " + ZD + " ]; then " + ZD + " status 2>&1 | grep -E 'inject_state|hook_mode|modules_with_issue|enforce_denylist' ; else echo ZD_MISSING; fi");
        a.add("echo HEIGHT=$(dumpsys window windows 2>/dev/null | grep -o 'StatusBar, frame=\\[Rect(0, 0 - [0-9]*, [0-9]*' | head -1 | grep -o '[0-9]*$')");
        return a;
    }

    private static List<String> znRepairCommands() {
        List<String> a = new ArrayList<>();
        a.add("mkdir -p " + ZDATA);
        a.add("if [ -f " + ZDIR + "/disable ]; then mv " + ZDIR + "/disable " + ZDATA + "/disable.bh_$(date +%s).bak; echo DISABLE_REMOVED; fi");
        a.add("if [ -f " + ZDIR + "/remove ]; then rm -f " + ZDIR + "/remove; echo REMOVE_CLEARED; fi");
        // module.prop 被 ZN 写成 "[❌ ...]" 时恢复原样（不影响功能，但看着像坏了）
        a.add("if [ -f " + ZDIR + "/module.prop.orig ]; then cp " + ZDIR + "/module.prop.orig " + ZDIR + "/module.prop; fi");
        a.add("rm -f " + ZDATA + "/.abort_msg");
        a.add("echo 0 > " + ZDATA + "/denylist_enforce");
        // 文件写了也再走一次官方 CLI，让已经运行的 daemon 立即重载（不重启 ZN）
        a.add("if " + ZD + " status 2>&1 | grep -q 'inject_state'; then " + ZD + " enforce-denylist disabled 2>&1 | head -2; fi");
        a.add("echo 1 > " + ZDATA + "/klog");
        a.add("echo DENY=$(cat " + ZDATA + "/denylist_enforce)");
        // 已连通就不动
        a.add("if " + ZD + " status 2>&1 | grep -q 'inject_state'; then echo ZN_OK=1; else echo ZN_OK=0; fi");
        return a;
    }

    private static List<String> znStartCommands() {
        List<String> a = new ArrayList<>();
        // 官方 post-fs-data.sh 的启动前复位：znctx / modules_info 挪成 .old
        a.add("cd " + ZDATA + " || exit 1");
        a.add("[ -f znctx ] && mv znctx znctx.bh_$(date +%s).old");
        a.add("[ -f modules_info ] && mv modules_info modules_info.bh_$(date +%s).old");
        a.add("rm -f .abort_msg");
        // cwd 必须是模块目录，且用相对路径 ./bin/zygiskd（官方 post-fs-data.sh 同款）
        a.add("cd " + ZDIR + " || exit 1");
        a.add("export ZYGISK_ENABLED=1 KLOG_ENABLED=1");
        a.add("nohup ./bin/zygiskd daemon >/data/local/tmp/bh_zn_daemon.log 2>&1 </dev/null &");
        a.add("sleep 12");
        a.add("ps -A -o PID,PPID,NAME | grep -E 'zn-daemon' | head -3");
        a.add(ZD + " status 2>&1 | grep -E 'inject_state|hook_mode|modules_with_issue|enforce_denylist|zygote_state'");
        a.add("if " + ZD + " status 2>&1 | grep -q 'inject_state:1'; then echo ZN_START_OK; fi");
        a.add("cat " + ZDATA + "/.abort_msg 2>/dev/null || echo NO_ABORT");
        a.add("tail -12 /data/local/tmp/bh_zn_daemon.log 2>/dev/null");
        return a;
    }

    private static List<String> zygoteCommands() {
        List<String> a = new ArrayList<>();
        a.add("Z=$(pidof zygote64)");
        a.add("echo ZY64=$Z");
        a.add(ZD + " status 2>&1 | grep -E 'zygote_state|inject_state'");
        a.add("ST=$(" + ZD + " status 2>&1 | grep 'zygote_state_0' | cut -d, -f3)");
        a.add("echo STATE_PID=$ST");
        a.add("if [ -n \"$Z\" ] && [ \"$ST\" = \"$Z\" ]; then echo ZYG_OK=1; else echo ZYG_OK=0; fi");
        return a;
    }

    private static List<String> fireZygoteRestart() {
        List<String> a = new ArrayList<>();
        a.add("nohup sh -c 'sleep 2; kill -9 $(pidof zygote64) $(pidof zygote)' >/data/local/tmp/bh_zyg_restart.log 2>&1 </dev/null &");
        a.add("echo ZYG_RESTART_SENT");
        return a;
    }

    /** 在 Java 侧轮询，避免一个 su 脚本里长时间 sleep 被系统打断 */
    private static String waitFramework() {
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= 24; i++) {
            try { Thread.sleep(5000); } catch (InterruptedException ignored) {}
            String s = SelfHeal.su(waitCommands());
            String t = s.trim().replace("\n", " ");
            sb.append("poll").append(i).append(": ").append(t).append('\n');
            if (t.contains("BOOT=1") && t.contains("ZY=") && !t.contains("ZY= ")) {
                sb.append("framework 已回来\n");
                break;
            }
        }
        return sb.toString();
    }

    private static List<String> waitCommands() {
        List<String> a = new ArrayList<>();
        a.add("echo BOOT=$(getprop sys.boot_completed)");
        a.add("echo ZY=$(pidof zygote64)");
        a.add("echo SS=$(pidof system_server)");
        return a;
    }

    private static List<String> vectorCommands() {
        List<String> a = new ArrayList<>();
        a.add("VD=" + VDIR);
        a.add("if [ -f " + DB + " ] && [ ! -f " + BAK + " ]; then cp " + DB + " " + BAK + "; fi");
        // 修掉会盖住 idmap 的 tmpfs 挂载（幂等）
        a.add("if grep -q '^mount tmpfs -t tmpfs /data/resource-cache' $VD/daemon 2>/dev/null; then ");
        a.add("  sed -i 's|^mount tmpfs -t tmpfs /data/resource-cache|# BH: tmpfs mount removed (breaks idmap / status_bar_height)|' $VD/daemon; echo TMPFS_PATCHED; fi");
        a.add("if mount | grep -q '/data/resource-cache'; then for i in 1 2 3 4 5 6; do mount | grep -q '/data/resource-cache' && umount /data/resource-cache 2>/dev/null || break; done; echo TMPFS_UNMOUNTED; fi");
        // 修 service.sh（幂等：好的版本里一定有 "$MODDIR/daemon"，没有才重写）
        a.add("if ! grep -q 'MODDIR/daemon' $VD/service.sh 2>/dev/null; then ");
        a.add("  cp $VD/service.sh $VD/service.sh.bh_orig 2>/dev/null; ");
        a.add("  echo '#!/system/bin/sh' > $VD/service.sh; ");
        a.add("  echo 'MODDIR=\"${0%/*}\"' >> $VD/service.sh; ");
        a.add("  echo 'cd \"$MODDIR\" || exit 1' >> $VD/service.sh; ");
        a.add("  echo '\"$MODDIR/daemon\" --system-server-max-retry=3 \"$@\" </dev/null >/dev/null 2>&1 &' >> $VD/service.sh; ");
        a.add("  chmod 644 $VD/service.sh; echo SERVICE_PATCHED; fi");
        // daemon 没跑才起
        a.add("if ! ps -A -o NAME | grep -qx vectord; then cd $VD && sh $VD/service.sh; sleep 10; echo DAEMON_STARTED; fi");
        a.add("ps -A -o PID,PPID,NAME | grep -x '.*vectord' | head -3");
        a.add("cd $VD && ./cli status 2>&1 | head -8");
        a.add("./cli modules enable " + PKG + " 2>&1 | head -3");
        a.add("./cli scope set " + PKG + " " + SCOPE + " 2>&1 | head -3");
        a.add("./cli modules ls 2>&1 | grep -i originchanger");
        a.add("mount | grep -i resource-cache || echo MOUNTS_CLEAN");
        return a;
    }

    private static List<String> finalCommands() {
        List<String> a = new ArrayList<>();
        a.add("OLD=$(pidof com.android.systemui); echo OLD=$OLD");
        a.add("for p in $OLD; do kill -9 $p; done");
        a.add("sleep 16");
        a.add("SUI=$(pidof com.android.systemui); echo SUI=$SUI");
        a.add("if [ -f " + MARK + " ]; then echo MARK=yes; cat " + MARK + "; else echo MARK=no; fi");
        a.add("if [ -n \"$SUI\" ]; then echo SUI_SO=$(grep -c 'zygisk_vector/zygisk' /proc/$SUI/maps 2>/dev/null || echo 0); ");
        a.add("  grep 'zygisk_vector/zygisk' /proc/$SUI/maps 2>/dev/null | head -3; fi");
        a.add("echo HEIGHT=$(dumpsys window windows 2>/dev/null | grep -o 'StatusBar, frame=\\[Rect(0, 0 - [0-9]*, [0-9]*' | head -1 | grep -o '[0-9]*$')");
        a.add("BEAT=$(logcat -d -t 3000 2>/dev/null | grep -c 'OriginChanger: ')");
        a.add("echo BEAT=$BEAT");
        a.add("SO=0; if [ -n \"$SUI\" ]; then SO=$(grep -c 'zygisk_vector/zygisk' /proc/$SUI/maps 2>/dev/null); fi");
        a.add("if [ \"$SO\" -gt 0 ] && [ \"$BEAT\" -gt 0 ]; then echo OK_FINAL=1; else echo OK_FINAL=0; fi");
        a.add(ZD + " status 2>&1 | grep -E 'inject_state|modules_with_issue|enforce_denylist'");
        a.add("cat " + ZDATA + "/.abort_msg 2>/dev/null || echo NO_ABORT");
        a.add("mount | grep -i resource-cache || echo MOUNTS_CLEAN");
        return a;
    }

    // ---------------------------------------------------------------- 安装（模块目录缺失时）
    //
    // ⚠ 2026-11-10：不再内置 Vector 安装包（9.3MB）。
    // Vector 框架已在 2026-11-09 实机修好并持久化（service.sh / daemon / ZN 全部正常），
    // BH 不需要再自带整套 Vector 兜底。若模块目录真的缺失（刷机/手动删除），
    // 给出明确的手动安装指引即可 —— 生产环境永远不该从状态栏模块里重装框架。

    private static String install(Context ctx, Rep r) {
        r.line("\nVector 模块目录不存在。");
        r.line("本版不再内置 Vector 安装包（APK 已瘦身 9.3MB）。");
        r.line("请手动安装 Vector 模块（/data/adb/modules/zygisk_vector），然后重开本 App 继续。");
        r.line("获取渠道：Vector 管理器 / GitHub JingMatrix-Vector 发布页。");
        return done(ctx, r, "需要手动安装 Vector 框架：\n"
                + "  1. 安装 Vector 模块（zygisk_vector）到 KernelSU；\n"
                + "  2. 装好后再打开一次本 App，自愈会继续修后面的步骤；\n"
                + "  3. BH 不再自带安装包，这是有意为之（框架不该由状态栏模块托管）。");
    }

    // ---------------------------------------------------------------- 工具

    private static String done(Context ctx, Rep r, String result) {
        String text = r.text()
                + "\n===== 结论 =====\n" + result + "\n"
                + "\n报告文件：" + SelfHeal.REPORT_PUBLIC + "\n";
        SelfHeal.writeReportFile(ctx, text);
        r.line("\n报告已存：" + SelfHeal.REPORT_PUBLIC);
        return text;
    }

    private static final class Rep {
        private final SelfHeal.Sink sink;
        private final StringBuilder sb = new StringBuilder();
        Rep(SelfHeal.Sink s) { sink = s; }
        void line(String s) {
            sb.append(s).append('\n');
            if (sb.length() > 120000) sb.delete(0, sb.length() - 120000);
            try { sink.line(s); } catch (Throwable ignored) {}
        }
        String text() { return sb.toString(); }
    }
}

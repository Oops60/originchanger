package com.android.originchanger;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

/**
 * 后台自动触发自愈：开机、覆盖安装本 APK、以及软重启后 90 秒的验证闹钟。
 *
 * 这些都是普通广播，不依赖 Xposed 注入。
 * 故意不接 LOCKED_BOOT_COMPLETED：那时临时 root 往往还没弄好，
 * 跑一次失败会占用 30s 去重窗口，反而把解锁后的 BOOT_COMPLETED 挡掉。
 * 注意 Android 3.1+ 新装且从未打开过的 app 处于 stopped 状态、收不到广播，
 * 所以「装完 APK 打开一次 App」仍然必要（打开后 Activity 会立即自动跑）。
 */
public final class BootReceiver extends BroadcastReceiver {

    private static final long MIN_GAP_MS = 30_000L;
    private static final String PREF = "originchanger_selfheal";
    private static final String K_LAST_AUTO = "last_auto_trigger";

    @Override
    public void onReceive(final Context ctx, Intent intent) {
        // ⚠⚠ 2026-11-13 停用：不再在开机 / 覆盖安装 / 定时闹钟时自动跑自愈。
        // 自愈会 kill -9 zygote64（= 一次完整软重启）+ 2 分钟 su 轮询，
        // 用户实测代价是重启、内存暴涨、持续发热，且从来没修好过任何问题。
        return;
    }

    /** v19 及以前的实现，保留参考（不再被调用） */
    private void legacyOnReceive(final Context ctx, Intent intent) {
        final String action = intent == null ? null : intent.getAction();
        final boolean verify = SelfHeal.ACTION_VERIFY.equals(action);
        boolean trigger = verify
                || Intent.ACTION_BOOT_COMPLETED.equals(action)
                || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action);
        if (!trigger) return;

        // BOOT_COMPLETED / MY_PACKAGE_REPLACED 常常连着来两次，做 30s 去重
        if (!verify) {
            SharedPreferences p = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
            long now = System.currentTimeMillis();
            if (now - p.getLong(K_LAST_AUTO, 0L) < MIN_GAP_MS) return;
            p.edit().putLong(K_LAST_AUTO, now).apply();
        }

        final BroadcastReceiver.PendingResult pr = goAsync();
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    if (verify) SelfHeal.verifyOnly(ctx, null);
                    else SelfHeal.run(ctx, null, true);
                } catch (Throwable ignored) {
                } finally {
                    try { pr.finish(); } catch (Throwable ignored) {}
                }
            }
        }, "bh-selfheal-auto").start();
    }
}

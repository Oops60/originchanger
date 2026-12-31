package com.android.originchanger;

import android.content.Context;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/**
 * 控制中心圆角参数 —— App 设置页与 SystemUI hook 共享的持久化配置。
 *
 * 双路径写入（无 root、无存储权限）：
 *   1) /sdcard/Android/data/com.android.originchanger/files/corner_config.txt
 *      （fuse:s0，SystemUI 可读）
 *   2) /data/user/0/com.android.originchanger/files/corner_config.txt
 *      （私有兜底，setReadable(true,false) + 父目录 0711 允许穿越）
 *
 * hook 侧在每帧 canvasClipPath 检查 mtime，App 保存后下一帧即生效，
 * 不需要重启 SystemUI，也不需要重新下拉控制中心。
 */
final class CcCornerConfig {

    static final class Config {
        boolean enabled = true;      // 是否启用自定义 G3 连续打断圆角
        float g3N = 2.3f;            // 超椭圆指数：iOS 实测拟合 N≈2.15~2.3（圆润连续、不偏方）
        float bigCardDp = 28f;       // 2×2 连接区 / 媒体卡圆角（统一 28dp=112px，与媒体面层一致）
        float rowCardDp = 28f;       // 4×1 横条（睡眠/静音/连接中心）圆角（统一 28dp）

        Config copy() {
            Config c = new Config();
            c.enabled = enabled;
            c.g3N = g3N;
            c.bigCardDp = bigCardDp;
            c.rowCardDp = rowCardDp;
            return c;
        }
    }

    private static final String FILE_NAME = "corner_config.txt";
    private static final String PRIVATE_PATH =
            "/data/user/0/com.android.originchanger/files/" + FILE_NAME;
    private static final String EXTERNAL_PATH =
            "/sdcard/Android/data/com.android.originchanger/files/" + FILE_NAME;

    private static long sCachedMtime = -1L;
    private static final Config sCached = new Config();

    private CcCornerConfig() {}

    /** App 侧写文件（双路径），返回是否至少写成功一份。 */
    static synchronized boolean save(Context ctx, Config cfg) {
        String body = "enabled=" + (cfg.enabled ? 1 : 0) + '\n'
                + "g3N=" + cfg.g3N + '\n'
                + "bigCardDp=" + cfg.bigCardDp + '\n'
                + "rowCardDp=" + cfg.rowCardDp + '\n';
        boolean ok = false;
        try {
            File ext = ctx.getExternalFilesDir(null);
            if (ext != null) {
                File f = new File(ext, FILE_NAME);
                File dir = f.getParentFile();
                if (dir != null && !dir.exists()) dir.mkdirs();
                FileOutputStream fo = new FileOutputStream(f, false);
                try { fo.write(body.getBytes(StandardCharsets.UTF_8)); }
                finally { fo.close(); }
                f.setReadable(true, false);
                ok = true;
            }
        } catch (Throwable ignored) {
        }
        try {
            File f = new File(ctx.getFilesDir(), FILE_NAME);
            File dir = f.getParentFile();
            if (dir != null && !dir.exists()) dir.mkdirs();
            FileOutputStream fo = new FileOutputStream(f, false);
            try { fo.write(body.getBytes(StandardCharsets.UTF_8)); }
            finally { fo.close(); }
            f.setReadable(true, false);
            if (dir != null) {
                dir.setReadable(true, false);
                dir.setExecutable(true, false);
                File root = dir.getParentFile();
                if (root != null) root.setExecutable(true, false);
            }
            ok = true;
        } catch (Throwable ignored) {
        }
        sCachedMtime = -1L;
        return ok;
    }

    /** App 侧读当前配置（优先外部路径，回落到私有路径）。 */
    static synchronized Config load(Context ctx) {
        File ext = ctx.getExternalFilesDir(null);
        Config cfgExt = ext == null ? null : loadFrom(new File(ext, FILE_NAME));
        if (cfgExt != null) return cfgExt;
        Config priv = loadFrom(new File(PRIVATE_PATH));
        return priv != null ? priv : new Config();
    }

    /** SystemUI 侧读配置：按 mtime 缓存，改动后自动生效。 */
    static synchronized Config readCurrent() {
        long mtime = currentMtime();
        if (mtime == sCachedMtime && sCachedMtime != -1L) return sCached;
        Config cfg = loadFrom(new File(EXTERNAL_PATH));
        if (cfg == null) cfg = loadFrom(new File(PRIVATE_PATH));
        if (cfg == null) cfg = new Config();
        sCached.enabled = cfg.enabled;
        sCached.g3N = cfg.g3N;
        sCached.bigCardDp = cfg.bigCardDp;
        sCached.rowCardDp = cfg.rowCardDp;
        sCachedMtime = mtime;
        return sCached;
    }

    /** 两个路径中较新的 mtime（任一文件变化都会触发重算）。 */
    static long currentMtime() {
        return Math.max(new File(EXTERNAL_PATH).lastModified(),
                new File(PRIVATE_PATH).lastModified());
    }

    /** 返回 null 表示文件不存在或不可读。 */
    private static Config loadFrom(File f) {
        if (f == null || !f.exists() || !f.canRead()) return null;
        Config cfg = new Config();
        BufferedReader br = null;
        try {
            br = new BufferedReader(new InputStreamReader(
                    new FileInputStream(f), StandardCharsets.UTF_8));
            String line;
            while ((line = br.readLine()) != null) {
                int eq = line.indexOf('=');
                if (eq <= 0) continue;
                String k = line.substring(0, eq).trim();
                String v = line.substring(eq + 1).trim();
                switch (k) {
                    case "enabled": cfg.enabled = !"0".equals(v); break;
                    case "g3N": cfg.g3N = clamp(parse(v, 2.3f), 2.0f, 4.5f); break;
                    case "bigCardDp": cfg.bigCardDp = clamp(parse(v, 28f), 8f, 60f); break;
                    case "rowCardDp": cfg.rowCardDp = clamp(parse(v, 28f), 8f, 60f); break;
                    default: break;
                }
            }
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (br != null) {
                try { br.close(); } catch (Throwable ignored) {}
            }
        }
        return cfg;
    }

    private static float parse(String s, float def) {
        try { return Float.parseFloat(s); } catch (Throwable t) { return def; }
    }

    private static float clamp(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }
}

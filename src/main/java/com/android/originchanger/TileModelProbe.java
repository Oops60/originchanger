package com.android.originchanger;

import android.util.Log;

import io.github.libxposed.api.XposedInterface;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;

/**
 * 磁贴布局模型探测器（2026-12-08）—— 只读，不改行为。
 *
 * ══════════════════════════════════════════════════════════════
 * 目的
 * ══════════════════════════════════════════════════════════════
 *  验证「原生级重构」路线是否可行：hook 系统自己的
 *  SuperQSTileRepository.getTileLayoutConfig()，dump 真实的
 *  TileLayoutConfig / TileLayoutItem / TileRecord 结构。
 *
 *  如果拿到完整的 items（含真实 tileRecord），就能证明：
 *  构造 TileLayoutItem 交给系统渲染 = 完全原生（点击/状态/动画
 *  都由系统的 TileRecord 提供），不需要自建 View。
 *
 * dexdump 实证的类路径（classes.dex / classes3.dex）：
 *   com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.repository.SuperQSTileRepository
 *     getTileLayoutConfig() : TileLayoutConfig
 *     reloadTileLayoutConfig() : V
 *   com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.model.TileLayoutConfig
 *     List<TileLayoutItem> items
 *   com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.model.TileLayoutItem
 *     String spec / TileSizeEnum size / TileSlot slot /
 *     TileRecord tileRecord / List childItems
 *   com.vivo.systemuiplugin.android.systemui.qs.TileRecord
 *     VivoQSTile tile / VivoQSTileView tileView / VivoCallback callback
 * ══════════════════════════════════════════════════════════════
 */
final class TileModelProbe {

    private static final String TAG = "TileModelProbe";
    private static final String REPO =
            "com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.repository.SuperQSTileRepository";
    private static final String REPO_MERGED =
            "com.vivo.systemuiplugin.systemui.qs.repository.MergedQSTileLayoutRepository";

    interface LogSink {
        void log(int priority, String tag, String msg);
    }

    private static int sDumpCount;

    static void install(XposedInterface xposed, ClassLoader cl, LogSink sink) {
        for (String repoName : new String[]{REPO, REPO_MERGED}) {
            try {
                Class<?> repo = Class.forName(repoName, false, cl);
                for (Method m : repo.getDeclaredMethods()) {
                    if (!m.getName().equals("getTileLayoutConfig")) continue;
                    xposed.hook(m).intercept(new XposedInterface.Hooker() {
                        @Override
                        public Object intercept(XposedInterface.Chain chain) throws Throwable {
                            Object result = chain.proceed();
                            try {
                                if (sDumpCount < 3) {
                                    sDumpCount++;
                                    dumpConfig(repoName, result);
                                }
                            } catch (Throwable t) {
                                CcGroupExpand.writeFileStatic("/sdcard/tile_probe_err.txt",
                                        "dump fail: " + t);
                            }
                            return result;   // 不改返回值
                        }
                    });
                    sink.log(Log.INFO, TAG, "hooked " + repoName + ".getTileLayoutConfig");
                    CcGroupExpand.debugMarkStatic("tileprobe-hooked-"
                            + repoName.substring(repoName.lastIndexOf('.') + 1));
                    break;
                }
            } catch (Throwable t) {
                CcGroupExpand.debugMarkStatic("tileprobe-miss-"
                        + repoName.substring(repoName.lastIndexOf('.') + 1));
            }
        }
    }

    private static Object getField(Object o, String name) {
        try {
            Class<?> c = o.getClass();
            while (c != null) {
                try {
                    Field f = c.getDeclaredField(name);
                    f.setAccessible(true);
                    return f.get(o);
                } catch (NoSuchFieldException ignored) {
                    c = c.getSuperclass();
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static String callStr(Object o, String method) {
        try {
            Method m = o.getClass().getMethod(method);
            m.setAccessible(true);
            Object r = m.invoke(o);
            return String.valueOf(r);
        } catch (Throwable t) {
            return "?";
        }
    }

    private static void dumpConfig(String repoName, Object config) {
        StringBuilder sb = new StringBuilder();
        sb.append("=== TileLayoutConfig probe ===\n");
        sb.append("repo=").append(repoName).append('\n');
        sb.append("configClass=").append(config == null ? "null" : config.getClass().getName()).append('\n');
        if (config == null) {
            CcGroupExpand.writeFileStatic("/sdcard/tile_probe.txt", sb.toString());
            return;
        }
        Object items = getField(config, "items");
        sb.append("items=").append(items == null ? "null" : items.getClass().getName()).append('\n');
        if (items instanceof List) {
            List<?> list = (List<?>) items;
            sb.append("itemCount=").append(list.size()).append('\n');
            for (int i = 0; i < list.size(); i++) {
                Object item = list.get(i);
                sb.append("\n--- item[").append(i).append("] ---\n");
                sb.append("  class=").append(item == null ? "null" : item.getClass().getName()).append('\n');
                if (item == null) continue;
                sb.append("  spec=").append(getField(item, "spec")).append('\n');
                Object size = getField(item, "size");
                sb.append("  size=").append(size).append('\n');
                Object slot = getField(item, "slot");
                sb.append("  slot=").append(slot).append('\n');
                if (slot != null) {
                    sb.append("    slot.row=").append(getField(slot, "row"))
                      .append(" col=").append(getField(slot, "column")).append('\n');
                }
                Object tr = getField(item, "tileRecord");
                sb.append("  tileRecord=").append(tr == null ? "null" : tr.getClass().getName()).append('\n');
                if (tr != null) {
                    Object tile = getField(tr, "tile");
                    sb.append("    tile=").append(tile == null ? "null" : tile.getClass().getName()).append('\n');
                    if (tile != null) {
                        sb.append("    tile.toString=").append(String.valueOf(tile)).append('\n');
                    }
                    Object tv = getField(tr, "tileView");
                    sb.append("    tileView=").append(tv == null ? "null" : tv.getClass().getName()).append('\n');
                }
                Object child = getField(item, "childItems");
                if (child instanceof List) {
                    sb.append("  childItems=").append(((List<?>) child).size()).append('\n');
                }
            }
        }
        // getAllSpecs
        try {
            Method ga = config.getClass().getMethod("getAllSpecs");
            ga.setAccessible(true);
            Object specs = ga.invoke(config);
            sb.append("\ngetAllSpecs=").append(String.valueOf(specs)).append('\n');
        } catch (Throwable ignored) {
        }
        CcGroupExpand.writeFileStatic("/sdcard/tile_probe.txt", sb.toString());
    }
}

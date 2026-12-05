package com.vivo.batteryhollow;

import android.util.Log;

import io.github.libxposed.api.XposedInterface;

/**
 * 展开组合磁贴 —— 只读诊断模块（不改任何配置）。
 *
 * ══════════════════════════════════════════════════════════════
 * 目标功能（HyperChanger 1.2.3）
 * ══════════════════════════════════════════════════════════════
 *   左上角 2x2 组合控件（connect_group），右下角那格是个「展开」按钮，
 *   点击后组合内的子磁贴（wifi/cellular/offline…）变成独立磁贴卡片。
 *
 * ══════════════════════════════════════════════════════════════
 * 已查清的 OriginOS 结构（纯静态）
 * ══════════════════════════════════════════════════════════════
 *   视图：VivoSuperQSConnectGroupTileViewImpl
 *           topContainer(0) / blContainer(1) / brContainer(2)
 *   模型：vivoqscenter.mvvm.model.TileLayoutItem
 *           { spec, size, slot, tileRecord, childItems }
 *   配置：vivoqscenter.mvvm.model.TileLayoutConfig { items }
 *   仓库：qs.repository.MergedQSTileLayoutRepository
 *           addTileToOuterLayout(int, String)   ← 加磁贴到外层（自动重排）
 *           removeSpecsFromOuterLayout(Collection)
 *           relayoutItems(ArrayList)
 *           tileLayoutConfigFlow: StateFlow<TileLayoutConfig>
 *   默认布局资源 vivo_super_qs_tiles_flex =
 *           "connect_group,music,volume_group,light_seek_bar,
 *            volume_seek_bar,focus_mode,iot,recycle_group"
 *   连接组子 spec：pref "vivo_super_qs_connect_group_tiles"，
 *           默认 "wifi,cellular,offline"
 *
 * ══════════════════════════════════════════════════════════════
 * 本模块做什么（只读）
 * ══════════════════════════════════════════════════════════════
 *   1. hook MergedQSTileLayoutRepository 构造，捕获实例
 *   2. 把当前 TileLayoutConfig 序列化成 JSON，写到
 *      /sdcard/originchanger_layout.json
 *   3. 同时把 connect_group 的 childItems / size / slot 打出来
 *
 *   不做任何修改。安全。
 *
 * 安全约束：只 hook 精确构造方法，不碰全局 View 方法、不碰触摸事件。
 */
final class CcGroupExpand {

    private static final String TAG = "CcGroupExpand";

    private static final String CLS_REPO =
            "com.vivo.systemuiplugin.systemui.qs.repository.MergedQSTileLayoutRepository";

    private static final String CLS_ITEM =
            "com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.model.TileLayoutItem";

    private static final String CLS_SLOT =
            "com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.model.TileSlot";

    private static final String OUT_JSON = "/sdcard/originchanger_layout.json";

    private static final String SPEC_GROUP = "connect_group";

    private static final boolean ENABLED = true;

    private static final int LOG_LIMIT = 6;
    private static int logCount;

    private CcGroupExpand() {}

    static void install(final XposedInterface xposed, final ClassLoader pluginCl,
                        final CcBigCardCorner.LogSink sink) {
        if (!ENABLED || xposed == null || pluginCl == null) return;
        try {
            Class<?> repoCls = Class.forName(CLS_REPO, false, pluginCl);
            Class<?> itemCls = Class.forName(CLS_ITEM, false, pluginCl);
            Class<?> slotCls = Class.forName(CLS_SLOT, false, pluginCl);
            Class<?> cfgCls = Class.forName(
                    "com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.model.TileLayoutConfig",
                    false, pluginCl);

            // 反射准备
            final java.lang.reflect.Field fGson = field(repoCls, "gson");
            final java.lang.reflect.Field fFlow = field(repoCls, "tileLayoutConfigFlow");
            final java.lang.reflect.Method mGetValue = findMethod(fFlow.getType(), "getValue");
            final java.lang.reflect.Field fItems = field(cfgCls, "items");
            final java.lang.reflect.Method mGetSpec = findMethod(itemCls, "getSpec");
            final java.lang.reflect.Method mGetSize = findMethod(itemCls, "getSize");
            final java.lang.reflect.Method mGetSlot = findMethod(itemCls, "getSlot");
            final java.lang.reflect.Method mGetChild = findMethod(itemCls, "getChildItems");
            final java.lang.reflect.Field fRow = field(slotCls, "row");
            final java.lang.reflect.Field fCol = field(slotCls, "column");

            sink.log(Log.INFO, TAG, "step1 classes loaded");

            xposed.hook(repoCls.getDeclaredConstructors()[0])
                    .intercept(new XposedInterface.Hooker() {
                        @Override
                        public Object intercept(XposedInterface.Chain chain) throws Throwable {
                            Object r = chain.proceed();
                            try {
                                dumpConfig(chain.getThisObject(), sink,
                                        fGson, fFlow, mGetValue, fItems, mGetSpec,
                                        mGetSize, mGetSlot, mGetChild, fRow, fCol);
                            } catch (Throwable t) {
                                Safety.fail("group-expand", t);
                            }
                            return r;
                        }
                    });

            sink.log(Log.INFO, TAG, "probe installed on MergedQSTileLayoutRepository");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "skip: " + t);
        }
    }

    private static void dumpConfig(Object repo, CcBigCardCorner.LogSink sink,
                                   java.lang.reflect.Field fGson,
                                   java.lang.reflect.Field fFlow,
                                   java.lang.reflect.Method mGetValue,
                                   java.lang.reflect.Field fItems,
                                   java.lang.reflect.Method mGetSpec,
                                   java.lang.reflect.Method mGetSize,
                                   java.lang.reflect.Method mGetSlot,
                                   java.lang.reflect.Method mGetChild,
                                   java.lang.reflect.Field fRow,
                                   java.lang.reflect.Field fCol) {
        if (repo == null || fFlow == null || mGetValue == null) return;
        if (logCount++ >= LOG_LIMIT) return;

        Object cfg;
        try {
            Object flow = fFlow.get(repo);
            cfg = (flow == null) ? null : mGetValue.invoke(flow);
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "get config fail: " + t);
            return;
        }
        if (cfg == null) {
            sink.log(Log.INFO, TAG, "config is null (yet)");
            return;
        }

        // 1) 整份配置 JSON 落盘
        String json = null;
        try {
            Object gson = (fGson == null) ? null : fGson.get(repo);
            if (gson != null) {
                java.lang.reflect.Method toJson =
                        gson.getClass().getMethod("toJson", Object.class);
                json = (String) toJson.invoke(gson, cfg);
            }
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "toJson fail: " + t);
        }
        if (json != null) {
            writeFile(OUT_JSON, json);
            sink.log(Log.INFO, TAG, "config json saved, len=" + json.length());
        }

        // 2) 摘出 connect_group 的关键信息
        try {
            Object items = (fItems == null) ? null : fItems.get(cfg);
            if (!(items instanceof java.util.List)) {
                sink.log(Log.INFO, TAG, "items not a List");
                return;
            }
            java.util.List<?> list = (java.util.List<?>) items;
            sink.log(Log.INFO, TAG, "items.size=" + list.size());
            for (int i = 0; i < list.size(); i++) {
                Object it = list.get(i);
                if (it == null) continue;
                String spec = str(mGetSpec, it);
                String size = String.valueOf(invoke(mGetSize, it));
                Object slot = (mGetSlot == null) ? null : mGetSlot.invoke(it);
                String slotStr = "";
                if (slot != null) {
                    slotStr = "[" + val(fRow, slot) + "," + val(fCol, slot) + "]";
                }
                Object child = (mGetChild == null) ? null : mGetChild.invoke(it);
                int childN = (child instanceof java.util.List)
                        ? ((java.util.List<?>) child).size() : -1;
                String line = "#" + i + " spec=" + spec
                        + " size=" + size.replaceAll(".*TileSizeEnum;", "")
                        + " slot=" + slotStr + " child=" + childN;
                sink.log(Log.INFO, TAG, line);

                if (SPEC_GROUP.equals(spec) && child instanceof java.util.List) {
                    java.util.List<?> kids = (java.util.List<?>) child;
                    for (int k = 0; k < kids.size(); k++) {
                        Object kid = kids.get(k);
                        Object ks = (mGetSlot == null || kid == null)
                                ? null : mGetSlot.invoke(kid);
                        sink.log(Log.INFO, TAG, "    child[" + k + "] spec="
                                + str(mGetSpec, kid)
                                + " size=" + String.valueOf(invoke(mGetSize, kid))
                                        .replaceAll(".*TileSizeEnum;", "")
                                + " slot=" + (ks == null ? "" :
                                        "[" + val(fRow, ks) + "," + val(fCol, ks) + "]"));
                    }
                }
            }
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "dump items fail: " + t);
        }
    }

    private static Object invoke(java.lang.reflect.Method m, Object o) {
        try {
            return (m == null || o == null) ? null : m.invoke(o);
        } catch (Throwable t) {
            return null;
        }
    }

    private static String str(java.lang.reflect.Method m, Object o) {
        Object v = invoke(m, o);
        return v == null ? "null" : v.toString();
    }

    private static String val(java.lang.reflect.Field f, Object o) {
        try {
            return (f == null || o == null) ? "?" : String.valueOf(f.get(o));
        } catch (Throwable t) {
            return "?";
        }
    }

    private static java.lang.reflect.Field field(Class<?> cls, String name) {
        for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
            try {
                java.lang.reflect.Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static java.lang.reflect.Method findMethod(Class<?> cls, String name) {
        if (cls == null) return null;
        for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
            for (java.lang.reflect.Method m : c.getDeclaredMethods()) {
                if (m.getName().equals(name) && m.getParameterCount() == 0) {
                    m.setAccessible(true);
                    return m;
                }
            }
        }
        return null;
    }

    private static void writeFile(String path, String content) {
        try {
            java.io.FileWriter fw = new java.io.FileWriter(path, false);
            fw.write(content);
            fw.close();
        } catch (Throwable ignored) {
        }
    }
}

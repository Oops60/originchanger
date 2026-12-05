package com.vivo.batteryhollow;

import android.util.Log;
import android.view.View;

import io.github.libxposed.api.XposedInterface;

/**
 * 展开组合磁贴（HyperChanger 1.2.3 移植）。
 *
 * ══════════════════════════════════════════════════════════════
 * 目标功能
 * ══════════════════════════════════════════════════════════════
 *   左上角 2x2 组合控件（connect_group）右下角那格是个「展开」按钮
 *   （占一个磁贴位）。点一下，组合内的子磁贴（wifi/cellular/offline…）
 *   变成独立的磁贴卡片。
 *
 * ══════════════════════════════════════════════════════════════
 * 已查清的 OriginOS 结构（纯静态，见 docs/OriginChanger-展开组合磁贴研究.md）
 * ══════════════════════════════════════════════════════════════
 *   视图
 *     VivoSuperQSConnectGroupTileViewImpl
 *       topContainer(0) / blContainer(1) / brContainer(2)
 *       布局 vivo_super_qs_tile_connect_layout:
 *         top_group_content > top_container + top_label
 *         divider
 *         bottom_layout > bl_container(start|bottom) + br_container(end|bottom)
 *
 *   模型（vivoqscenter.mvvm.model）
 *     TileLayoutConfig { List<TileLayoutItem> items }
 *     TileLayoutItem   { spec, size, slot, tileRecord, childItems }
 *     TileSlot         { int row; int column; }
 *     TileSizeEnum: 1x1/1x1_CONNECT_GROUP_ITEM/1x1_NO_LABEL/
 *                   1x1_VOLUME_GROUP_ITEM/1x2/1x4/2x1/2x2/2x4
 *
 *   仓库（qs.repository.MergedQSTileLayoutRepository）
 *     addTileToOuterLayout(int index, String spec)   把磁贴加到外层
 *     removeSpecsFromOuterLayout(Collection specs)    从外层移除
 *     relayoutItems(ArrayList)                        重排 slot
 *     tileLayoutConfigFlow: StateFlow<TileLayoutConfig>
 *
 *   relayoutItems 规则（4 列网格）
 *     SIZE_4x1 / SIZE_4x2 占 4 列；其余占 2 列；col+span>4 换行
 *
 * ══════════════════════════════════════════════════════════════
 * 本模块两个能力
 * ══════════════════════════════════════════════════════════════
 *   1【诊断，默认开】捕获 repo，导出布局 JSON 到
 *     /sdcard/originchanger_layout.json，打印 connect_group 子项结构。
 *
 *   2【展开/收起，默认关】ALLOW_MUTATION=false 时不改任何配置。
 *     置 true 后：hook 连接组 onAttachedToWindow，在 br_container 上加
 *     一个透明热区，点击 → expand()；再点 → collapse()。
 *
 * 安全约束（事故后定下）
 *   - 只 hook 精确方法/构造，不碰全局 View 方法，不碰触摸事件
 *   - 改配置前必须先把原始 JSON 备份到 /sdcard
 *   - 只调用 vivo 自己的 API，不手写重排逻辑
 */
final class CcGroupExpand {

    private static final String TAG = "CcGroupExpand";

    private static final String CLS_REPO =
            "com.vivo.systemuiplugin.systemui.qs.repository.MergedQSTileLayoutRepository";

    private static final String CLS_ITEM =
            "com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.model.TileLayoutItem";

    private static final String CLS_SLOT =
            "com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.model.TileSlot";

    private static final String CLS_CFG =
            "com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.model.TileLayoutConfig";

    private static final String CLS_GROUP_VIEW =
            "com.vivo.systemuiplugin.systemui.qs.tileimpl.os7.VivoSuperQSConnectGroupTileViewImpl";

    private static final String OUT_JSON = "/sdcard/originchanger_layout.json";

    private static final String SPEC_GROUP = "connect_group";

    /**
     * 连接组最少子磁贴数。
     * 来源：res/values-zh-rCN/strings.xml
     *       vivo_super_connect_group_tile_min_count_tip = "最少保留3个开关"。
     */
    private static final int GROUP_MIN_CHILDREN = 3;

    /**
     * 磁贴网格列数。
     * 来源：MergedQSTileLayoutRepository.relayoutItems 的 smali L410-480 ——
     * span 与 4 比较、col 到 4 就换行，全部围绕常量 4。
     */
    private static final int GRID_COLS = 4;

    /**
     * 连接类磁贴白名单（用于收起时识别哪些 spec 属于连接组）。
     *
     * 来源一：资源 string `vivo_super_qs_connect_group_tiles`
     *         = "wifi,cellular,bluetooth,offline,nfc,hotspot,vivo_share,data_switch"
     * 来源二：`getConnectGroupTileValue(sps=true)` 的硬编码默认值
     *         = "wifi,cellular,offline"
     * 这里取两者的并集，并补上连接组常见的 airplane / location。
     */
    private static final java.util.Set<String> CONNECT_SPECS =
            new java.util.HashSet<>(java.util.Arrays.asList(
                    // 资源 vivo_super_qs_connect_group_tiles 的 8 项
                    "wifi", "cellular", "bluetooth", "offline",
                    "nfc", "hotspot", "vivo_share", "data_switch",
                    // 常见补充
                    "airplane", "location"));

    /**
     * 展开后子磁贴的尺寸。
     *
     * 注意：不需要由我们指定。`addTileToOuterLayout` 内部（协程体 L480-496）
     * 硬编码使用 `TileSizeEnum.SIZE_2x1` 构造 TileLayoutItem：
     *
     *     sget-object v8, TileSizeEnum->SIZE_2x1
     *     new TileSlot(0, 0)
     *     new TileLayoutItem(spec, SIZE_2x1, slot)
     *
     * 所以展开后每个子磁贴必然是 2x1（4 列网格下一行两个），
     * 正好匹配 HC 宣传图的效果。此常量仅作记录，不参与逻辑。
     */
    private static final String EXPAND_SIZE_NOTE = "SIZE_2x1 (fixed inside addTileToOuterLayout)";

    /** ★ 总开关：true 才真的改配置。首次上机请先保持 false 看诊断数据 */
    private static final boolean ALLOW_MUTATION = false;

    private static final boolean ENABLE_DIAG = true;

    /** 在 br_container 上加展开热区 */
    private static final boolean ENABLE_HOTZONE = false;

    /**
     * 入口样式：
     *   false = 方案B，全透明热区，完全保留现有观感
     *   true  = 方案A，在右下格盖一个可见的圆形展开按钮（CcExpandButton）
     */
    private static final boolean VISIBLE_BUTTON = false;

    private static final int LOG_LIMIT = 6;
    private static int logCount;

    private CcGroupExpand() {}

    // ── 反射上下文（install 时一次性准备好） ────────────────────
    private static Class<?> sItemCls, sSlotCls, sSizeEnumCls, sCfgCls;
    private static Class<?> sRepoCls;   // MergedQSTileLayoutRepository 本身
    private static java.lang.reflect.Field sFItems, sFChild, sFRow, sFCol;
    private static java.lang.reflect.Method sMRemove, sMAdd, sMGetSpec, sMGetSize, sMGetSlot,
            sMGetChild, sMGetValue;
    private static java.lang.reflect.Method sMGetTileRecord;   // mvvm TileLayoutItem.getTileRecord

    // ── 原子展开路径所需 ───────────────────────────────────────
    private static java.lang.reflect.Method sMRelayout;          // access$relayoutItems(static)
    private static java.lang.reflect.Field sFUnderscoreFlow;     // _tileLayoutConfigFlow
    private static java.lang.reflect.Method sMSetValue;          // MutableStateFlow.setValue
    private static java.lang.reflect.Constructor<?> sMCtorItem5; // TileLayoutItem(spec,size,slot,record,child)
    private static java.lang.reflect.Constructor<?> sMCtorSlot;  // TileSlot(row,col)
    private static Object sSize2x1;                              // TileSizeEnum.SIZE_2x1
    private static Object sSize2x2;                              // TileSizeEnum.SIZE_2x2
    private static Object sSizeGroupItem;                        // TileSizeEnum.SIZE_1x1_CONNECT_GROUP_ITEM
    private static Class<?> sPersistCfgCls;                      // qs.data.model.TileLayoutConfig
    private static java.lang.reflect.Method sMPersistSave;       // saveTileLayoutConfig(persistCfg, cont)

    static void install(final XposedInterface xposed, final ClassLoader pluginCl,
                        final CcBigCardCorner.LogSink sink) {
        if (xposed == null || pluginCl == null) return;
        try {
            Class<?> repoCls = Class.forName(CLS_REPO, false, pluginCl);
            sRepoCls = repoCls;
            sItemCls = Class.forName(CLS_ITEM, false, pluginCl);
            sSlotCls = Class.forName(CLS_SLOT, false, pluginCl);
            sCfgCls = Class.forName(CLS_CFG, false, pluginCl);
            sSizeEnumCls = Class.forName(
                    "com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.model.TileSizeEnum",
                    false, pluginCl);

            final java.lang.reflect.Field fGson = field(repoCls, "gson");
            final java.lang.reflect.Field fFlow = field(repoCls, "tileLayoutConfigFlow");
            sMGetValue = findMethod(fFlow == null ? null : fFlow.getType(), "getValue");
            sFItems = field(sCfgCls, "items");
            sFChild = field(sItemCls, "childItems");
            sFRow = field(sSlotCls, "row");
            sFCol = field(sSlotCls, "column");
            sMGetSpec = findMethod(sItemCls, "getSpec");
            sMGetSize = findMethod(sItemCls, "getSize");
            sMGetSlot = findMethod(sItemCls, "getSlot");
            sMGetChild = findMethod(sItemCls, "getChildItems");
            sMGetTileRecord = findMethod(sItemCls, "getTileRecord");

            // 变更 API
            //   removeSpecsFromOuterLayout(Collection)V
            //   addTileToOuterLayout(int, String)V     ← 内部已含 relayout + 保存
            //   access$relayoutItems(repo, ArrayList)ArrayList  （static）
            sMRemove = findMethod1(repoCls, "removeSpecsFromOuterLayout",
                    java.util.Collection.class);
            sMAdd = findMethod2(repoCls, "addTileToOuterLayout", int.class, String.class);

            // ── 原子路径所需的反射件 ──────────────────────────
            for (java.lang.reflect.Method m : repoCls.getDeclaredMethods()) {
                if (m.getName().endsWith("relayoutItems")
                        && m.getParameterCount() == 2
                        && java.lang.reflect.Modifier.isStatic(m.getModifiers())) {
                    m.setAccessible(true);
                    sMRelayout = m;
                    break;
                }
            }
            sFUnderscoreFlow = field(repoCls, "_tileLayoutConfigFlow");
            sMSetValue = findMethod1(
                    sFUnderscoreFlow == null ? null : sFUnderscoreFlow.getType(),
                    "setValue", Object.class);
            try {
                // mvvm 版构造：<init>(String spec, TileSizeEnum size, TileSlot slot,
                //                     TileRecord record, List childItems)
                // 第 4 参是 TileRecord（另一个类），不硬编码类型，按位置匹配。
                for (java.lang.reflect.Constructor<?> c : sItemCls.getDeclaredConstructors()) {
                    Class<?>[] pt = c.getParameterTypes();
                    if (pt.length == 5
                            && pt[0] == String.class
                            && pt[1] == sSizeEnumCls
                            && pt[2] == sSlotCls
                            && java.util.List.class.isAssignableFrom(pt[4])) {
                        c.setAccessible(true);
                        sMCtorItem5 = c;
                        break;
                    }
                }
            } catch (Throwable t) {
                sMCtorItem5 = null;
            }
            try {
                sMCtorSlot = sSlotCls.getDeclaredConstructor(int.class, int.class);
                sMCtorSlot.setAccessible(true);
            } catch (Throwable t) {
                sMCtorSlot = null;
            }
            try {
                java.lang.reflect.Field f2x1 = sSizeEnumCls.getDeclaredField("SIZE_2x1");
                f2x1.setAccessible(true);
                sSize2x1 = f2x1.get(null);
            } catch (Throwable t) {
                sSize2x1 = null;
            }
            sSize2x2 = enumConst(sSizeEnumCls, "SIZE_2x2");
            sSizeGroupItem = enumConst(sSizeEnumCls, "SIZE_1x1_CONNECT_GROUP_ITEM");
            // 持久化层：qs.data.model.TileLayoutConfig + saveTileLayoutConfig
            try {
                sPersistCfgCls = Class.forName(
                        "com.vivo.systemuiplugin.systemui.qs.data.model.TileLayoutConfig",
                        false, pluginCl);
                for (java.lang.reflect.Method m : repoCls.getDeclaredMethods()) {
                    if ("saveTileLayoutConfig".equals(m.getName())
                            && m.getParameterCount() == 2
                            && m.getParameterTypes()[0] == sPersistCfgCls) {
                        m.setAccessible(true);
                        sMPersistSave = m;
                        break;
                    }
                }
            } catch (Throwable t) {
                sMPersistSave = null;
            }

            sink.log(Log.INFO, TAG, "classes ready; mutation=" + ALLOW_MUTATION
                    + " atomic=" + (sMRelayout != null && sMSetValue != null
                            && sMCtorItem5 != null && sSize2x1 != null)
                    + " persist=" + (sMPersistSave != null));

            if (ENABLE_DIAG) {
                xposed.hook(repoCls.getDeclaredConstructors()[0])
                        .intercept(new XposedInterface.Hooker() {
                            @Override
                            public Object intercept(XposedInterface.Chain chain)
                                    throws Throwable {
                                Object r = chain.proceed();
                                try {
                                    sRepo = chain.getThisObject();
                                    dumpConfig(sRepo, fGson, fFlow, sink);
                                } catch (Throwable t) {
                                    Safety.fail("group-expand-diag", t);
                                }
                                return r;
                            }
                        });
            }

            if (ENABLE_HOTZONE) {
                installHotzone(xposed, pluginCl, sink);
            }

            sink.log(Log.INFO, TAG, "probe installed");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "skip: " + t);
        }
    }

    private static Object sRepo;

    // ══════════════════════════════════════════════════════════
    // 展开 / 收起
    // ══════════════════════════════════════════════════════════

    /**
     * 展开：移除 connect_group，把它的子 spec 逐个加入外层布局。
     *
     * 子磁贴的尺寸不用我们指定 —— `addTileToOuterLayout` 内部硬编码
     * `SIZE_2x1`（协程体 L480-496），4 列网格下一行两个，正是想要的效果。
     */
    static boolean expand(CcBigCardCorner.LogSink sink) {
        if (!ALLOW_MUTATION) {
            sink.log(Log.INFO, TAG, "expand() skipped: ALLOW_MUTATION=false");
            return false;
        }
        try {
            Object repo = sRepo;
            if (repo == null) {
                sink.log(Log.WARN, TAG, "expand(): repo not captured");
                return false;
            }
            java.util.List<?> items = currentItems(repo);
            if (items == null) return false;

            int idx = -1;
            java.util.List<String> childSpecs = new java.util.ArrayList<>();
            for (int i = 0; i < items.size(); i++) {
                Object it = items.get(i);
                String spec = str(sMGetSpec, it);
                if (SPEC_GROUP.equals(spec)) {
                    idx = i;
                    Object kids = invoke(sMGetChild, it);
                    if (kids instanceof java.util.List) {
                        for (Object k : (java.util.List<?>) kids) {
                            String ks = str(sMGetSpec, k);
                            if (ks != null && !ks.isEmpty()) childSpecs.add(ks);
                        }
                    }
                    break;
                }
            }
            if (idx < 0 || childSpecs.isEmpty()) {
                sink.log(Log.WARN, TAG, "expand(): group not found or no children");
                return false;
            }
            sink.log(Log.INFO, TAG, "expand: group@" + idx + " children=" + childSpecs);

            // 备份当前配置
            backup(repo);

            // ★ 用一次性同步构造，避免多次异步调用（Dispatchers.IO 顺序不保证）
            if (expandAtomic(repo, idx, childSpecs, sink)) {
                sink.log(Log.INFO, TAG, "expand done (atomic)");
                return true;
            }

            // 回退：旧的多次异步路径（顺序可能不稳，仅当原子路径不可用时）
            sink.log(Log.WARN, TAG, "atomic path unavailable, falling back");
            removeSpecs(repo, java.util.Collections.singletonList(SPEC_GROUP));
            int at = idx;
            for (String sp : childSpecs) {
                addSpec(repo, at++, sp);
            }
            sink.log(Log.INFO, TAG, "expand done (fallback)");
            return true;
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "expand fail: " + t);
            return false;
        }
    }

    /**
     * 原子展开：一次同步构造出完整的新配置并写回 flow。
     *
     * 为什么需要它：`addTileToOuterLayout` 与 `removeSpecsFromOuterLayout`
     * 都是 `scope.launch`，而 scope 用的是 **Dispatchers.IO**（多线程池）。
     * 虽然两者共用 `outerLayoutMutex` 保证互斥不会损坏数据，但**执行顺序
     * 不确定**，多次调用可能导致子磁贴插入位置错乱、以及 N+1 次落盘。
     *
     * 这里改成：
     *   1 读当前 items
     *   2 内存里移除 connect_group、在原位置插入子项（各 SIZE_2x1）
     *   3 调 vivo 自己的 access$relayoutItems 重排 slot
     *   4 new TileLayoutConfig(list) 并 setValue 到 _tileLayoutConfigFlow
     *
     * 全程同步、单次，顺序与最终布局完全确定。
     *
     * @return true 表示原子路径成功
     */
    private static boolean expandAtomic(Object repo, int idx,
                                        java.util.List<String> childSpecs,
                                        CcBigCardCorner.LogSink sink) {
        try {
            if (sMRelayout == null || sFItems == null || sCfgCls == null
                    || sFUnderscoreFlow == null || sMSetValue == null
                    || sMCtorItem5 == null || sMCtorSlot == null || sSize2x1 == null) {
                return false;
            }
            java.util.List<?> items = currentItems(repo);
            if (items == null || items.isEmpty()) return false;

            java.util.ArrayList<Object> list = new java.util.ArrayList<>();
            boolean inserted = false;
            for (int i = 0; i < items.size(); i++) {
                if (!inserted && i == idx) {
                    // 在该位置插入所有子项（顺序保持 childSpecs 的顺序）
                    for (String sp : childSpecs) {
                        Object slot = sMCtorSlot.newInstance(
                                new Object[]{Integer.valueOf(0), Integer.valueOf(0)});
                        Object it = sMCtorItem5.newInstance(new Object[]{
                                sp, sSize2x1, slot, null, null});
                        list.add(it);
                    }
                    inserted = true;
                    continue;
                }
                Object it = items.get(i);
                String sp = str(sMGetSpec, it);
                if (SPEC_GROUP.equals(sp)) continue;   // 双保险：跳过组合本身
                list.add(it);
            }
            // 兜底：idx 越界时（理论上不会）把子项补在末尾，避免静默丢内容
            if (!inserted && !childSpecs.isEmpty()) {
                for (String sp : childSpecs) {
                    Object slot = sMCtorSlot.newInstance(
                            new Object[]{Integer.valueOf(0), Integer.valueOf(0)});
                    list.add(sMCtorItem5.newInstance(new Object[]{
                            sp, sSize2x1, slot, null, null}));
                }
                inserted = true;
            }
            if (list.isEmpty()) return false;

            // vivo 自己的重排逻辑，4 列网格
            Object relaid = relayoutMvvm(list);

            Object cfg = sCfgCls.getConstructor(java.util.List.class).newInstance(relaid);

            Object flow = sFUnderscoreFlow.get(repo);
            if (flow == null) return false;
            // 先同步更新内存态（UI 立即刷新，顺序确定）
            sMSetValue.invoke(flow, cfg);

            // 再异步落盘（内存态已生效，即使保存失败也不影响本次会话）
            boolean persisted = persistConfig(repo, cfg);

            sink.log(Log.INFO, TAG, "atomic expand: " + items.size()
                    + " -> " + ((java.util.List<?>) relaid).size() + " items"
                    + ", persisted=" + persisted);
            return true;
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "expandAtomic fail: " + t);
            return false;
        }
    }

    /**
     * 把 mvvm 版配置持久化。
     *
     * 为什么需要转换：`saveTileLayoutConfig` 收的是**持久化层**
     * `qs.data.model.TileLayoutConfig`，而运行时用的是 mvvm 版。
     * 两版结构一致（Config 都只有 items；Item 都有 spec/size/slot；
     * Slot 都有 row/column；枚举同名），所以用 repo 自带的 Gson
     * 按字段名转换即可（mvvm 的 transient tileRecord 会被跳过）。
     */
    private static boolean persistConfig(Object repo, Object mvvmCfg) {
        try {
            // 用 install 时缓存的真实类，避免 repo.getClass() 在某些代理/包装
            // 场景下不是 MergedQSTileLayoutRepository 本身
            Class<?> rc = (sRepoCls != null) ? sRepoCls : repo.getClass();
            java.lang.reflect.Field fGson = field(rc, "gson");
            if (fGson == null || sMPersistSave == null) return false;
            Object gsonObj = fGson.get(repo);
            if (gsonObj == null) return false;

            java.lang.reflect.Method toJson =
                    gsonObj.getClass().getMethod("toJson", Object.class);
            String json = (String) toJson.invoke(gsonObj, mvvmCfg);
            if (json == null) return false;

            java.lang.reflect.Method fromJson =
                    gsonObj.getClass().getMethod("fromJson", String.class, Class.class);
            Object persistCfg = fromJson.invoke(gsonObj, json, sPersistCfgCls);
            if (persistCfg == null) return false;

            sMPersistSave.invoke(repo, persistCfg, null);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 原子收起：从 items 里摘掉指定的连接类 spec，在 at 位置插入一个
     * 带 childItems 的 connect_group，重排后 setValue + 落盘。
     *
     * 与 expandAtomic 对称，同样避免 Dispatchers.IO 上的多次异步调用。
     *
     * 组合 item 的尺寸：vivo 的连接组在配置层用 SIZE_2x2（渲染时内部再排布
     * 子磁贴）。子项用 SIZE_1x1_CONNECT_GROUP_ITEM（46dp 那个）。
     */
    private static boolean collapseAtomic(Object repo, int at,
                                          java.util.List<String> childSpecs,
                                          CcBigCardCorner.LogSink sink) {
        try {
            if (sMRelayout == null || sFItems == null || sCfgCls == null
                    || sFUnderscoreFlow == null || sMSetValue == null
                    || sMCtorItem5 == null || sMCtorSlot == null
                    || sSize2x2 == null || sSizeGroupItem == null) {
                return false;
            }
            java.util.List<?> items = currentItems(repo);
            if (items == null || items.isEmpty()) return false;

            // 1) 造子项列表
            java.util.ArrayList<Object> kids = new java.util.ArrayList<>();
            for (String sp : childSpecs) {
                Object slot = sMCtorSlot.newInstance(
                        new Object[]{Integer.valueOf(0), Integer.valueOf(0)});
                kids.add(sMCtorItem5.newInstance(new Object[]{
                        sp, sSizeGroupItem, slot, null, null}));
            }

            // 2) 造组合 item（带 childItems）
            Object groupSlot = sMCtorSlot.newInstance(
                    new Object[]{Integer.valueOf(0), Integer.valueOf(0)});
            Object groupItem = sMCtorItem5.newInstance(new Object[]{
                    SPEC_GROUP, sSize2x2, groupSlot, null, kids});

            // 3) 重组：跳过所有连接类 spec 与已有 connect_group，在 at 处插入组合
            java.util.ArrayList<Object> list = new java.util.ArrayList<>();
            boolean inserted = false;
            for (int i = 0; i < items.size(); i++) {
                Object it = items.get(i);
                String sp = str(sMGetSpec, it);
                if (SPEC_GROUP.equals(sp)) continue;
                if (sp != null && CONNECT_SPECS.contains(sp)) continue;
                if (!inserted && i >= at) {
                    list.add(groupItem);
                    inserted = true;
                }
                list.add(it);
            }
            if (!inserted) list.add(0, groupItem);

            Object relaid = relayoutMvvm(list);
            Object cfg = sCfgCls.getConstructor(java.util.List.class).newInstance(relaid);

            Object flow = sFUnderscoreFlow.get(repo);
            if (flow == null) return false;
            sMSetValue.invoke(flow, cfg);
            boolean persisted = persistConfig(repo, cfg);

            sink.log(Log.INFO, TAG, "atomic collapse: " + items.size()
                    + " -> " + ((java.util.List<?>) relaid).size() + " items"
                    + " (group kids=" + childSpecs.size() + ")"
                    + ", persisted=" + persisted);
            return true;
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "collapseAtomic fail: " + t);
            return false;
        }
    }

    /**
     * 自己实现 slot 重排（等价于 vivo 的 access$relayoutItems）。
     *
     * ── 为什么不用 vivo 的那个 ────────────────────────────────
     * `MergedQSTileLayoutRepository.access$relayoutItems` 内部对元素做
     * `check-cast qs.data.model.TileLayoutItem`（**持久化层**），而运行时
     * `_tileLayoutConfigFlow` 里放的是 **mvvm 层** 的 item。直接把 mvvm
     * 列表传进去会抛 ClassCastException。
     *
     * 而规则本身很简单（已从 smali L347-483 逐行确认）：
     *   - 网格 4 列
     *   - SIZE_4x1 / SIZE_4x2 占 4 列
     *   - 其余（2x1 / 2x2 / 1x1 …）占 2 列
     *   - col + span > 4 时换行；col 走到 4 也换行
     *   - TileSlot(row, column)
     *
     * 所以这里用反射对 mvvm 的 item 调 copy$default(item, newSlot) 重建，
     * 保持层内一致。
     */
    private static java.util.ArrayList<Object> relayoutMvvm(java.util.List<Object> in) {
        java.util.ArrayList<Object> out = new java.util.ArrayList<>(in.size());
        int col = 0;
        int row = 0;
        for (Object item : in) {
            if (item == null) continue;
            int span = spanOf(item);
            if (col + span > GRID_COLS) {
                row++;
                col = 0;
            }
            try {
                Object slot = sMCtorSlot.newInstance(
                        new Object[]{Integer.valueOf(row), Integer.valueOf(col)});
                Object copied = copyWithSlot(item, slot);
                out.add(copied != null ? copied : item);
            } catch (Throwable t) {
                out.add(item);
            }
            col += span;
            if (col >= GRID_COLS) {
                row++;
                col = 0;
            }
        }
        return out;
    }

    /** 该 item 占几列：4x1 / 4x2 占满 4 列，其余 2 列。 */
    private static int spanOf(Object item) {
        String n = sizeName(item);   // 例如 "SIZE_4x2"
        return ("SIZE_4x1".equals(n) || "SIZE_4x2".equals(n)) ? GRID_COLS : 2;
    }

    /** 反射调用 Kotlin data class 的 copy(item, slot) 只替换 slot。 */
    private static Object copyWithSlot(Object item, Object slot) {
        try {
            for (java.lang.reflect.Method m : item.getClass().getDeclaredMethods()) {
                if (!m.getName().startsWith("copy")) continue;
                Class<?>[] pt = m.getParameterTypes();
                if (pt.length != 5) continue;               // copy(spec,size,slot,record,child)
                if ((pt[2] != sSlotCls) || (pt[4] != java.util.List.class)) continue;
                m.setAccessible(true);
                return m.invoke(item,
                        str(sMGetSpec, item),
                        invoke(sMGetSize, item),
                        slot,
                        invoke(sMGetTileRecord, item),
                        invoke(sMGetChild, item));
            }
        } catch (Throwable ignored) {
        }
        // 退化：直接用构造器重建
        try {
            return sMCtorItem5.newInstance(new Object[]{
                    str(sMGetSpec, item),
                    invoke(sMGetSize, item),
                    slot,
                    invoke(sMGetTileRecord, item),
                    invoke(sMGetChild, item)});
        } catch (Throwable t) {
            return null;
        }
    }

    /** 当前是否处于"组合态"（items 里存在 connect_group）。 */
    static boolean isGrouped() {
        try {
            Object repo = sRepo;
            if (repo == null) return true;
            java.util.List<?> items = currentItems(repo);
            if (items == null) return true;
            for (Object it : items) {
                if (SPEC_GROUP.equals(str(sMGetSpec, it))) return true;
            }
            return false;
        } catch (Throwable t) {
            return true;
        }
    }

    /**
     * 收起：把当前散开的连接类子磁贴收回成 connect_group。
     * 子 spec 从已知连接类磁贴白名单里取（不在外层的不动）。
     */
    static boolean collapseToGroup(CcBigCardCorner.LogSink sink) {
        if (!ALLOW_MUTATION) {
            sink.log(Log.INFO, TAG, "collapse skipped: ALLOW_MUTATION=false");
            return false;
        }
        try {
            Object repo = sRepo;
            if (repo == null) return false;
            java.util.List<?> items = currentItems(repo);
            if (items == null) return false;

            // 找出当前外层里属于连接类的 spec，并记录最靠前的位置
            java.util.List<String> present = new java.util.ArrayList<>();
            int first = Integer.MAX_VALUE;
            for (int i = 0; i < items.size(); i++) {
                String sp = str(sMGetSpec, items.get(i));
                if (sp != null && CONNECT_SPECS.contains(sp)) {
                    present.add(sp);
                    if (i < first) first = i;
                }
            }
            if (present.isEmpty()) {
                sink.log(Log.WARN, TAG, "collapse(): no connect specs on outer layout");
                return false;
            }
            // vivo 约束：连接组最少保留 3 个开关
            // （资源 vivo_super_connect_group_tile_min_count_tip = "最少保留3个开关"）
            if (present.size() < GROUP_MIN_CHILDREN) {
                sink.log(Log.WARN, TAG, "collapse(): only " + present.size()
                        + " connect specs, vivo requires >= " + GROUP_MIN_CHILDREN);
                return false;
            }
            int at = (first == Integer.MAX_VALUE) ? 0 : first;
            sink.log(Log.INFO, TAG, "collapse: specs=" + present + " at=" + at);

            backup(repo);

            // ★ 原子收起（与 expandAtomic 同理，避免 Dispatchers.IO 顺序不确定）
            if (collapseAtomic(repo, at, present, sink)) {
                sink.log(Log.INFO, TAG, "collapse done (atomic)");
                return true;
            }

            // 回退：旧的异步路径
            sink.log(Log.WARN, TAG, "atomic collapse unavailable, falling back");
            removeSpecs(repo, present);
            addSpec(repo, at, SPEC_GROUP);
            sink.log(Log.INFO, TAG, "collapse done (fallback)");
            return true;
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "collapse fail: " + t);
            return false;
        }
    }

    /** 收起：移除子 spec，把 connect_group 加回去。 */
    static boolean collapse(CcBigCardCorner.LogSink sink, java.util.List<String> childSpecs) {
        if (!ALLOW_MUTATION) {
            sink.log(Log.INFO, TAG, "collapse() skipped: ALLOW_MUTATION=false");
            return false;
        }
        try {
            Object repo = sRepo;
            if (repo == null || childSpecs == null || childSpecs.isEmpty()) return false;
            backup(repo);
            removeSpecs(repo, childSpecs);
            addSpec(repo, 0, SPEC_GROUP);
            sink.log(Log.INFO, TAG, "collapse done");
            return true;
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "collapse fail: " + t);
            return false;
        }
    }

    private static java.util.List<?> currentItems(Object repo) throws Throwable {
        Object flow = field(CLS_REPO, sRepo, "tileLayoutConfigFlow");
        Object cfg = (flow == null || sMGetValue == null) ? null : sMGetValue.invoke(flow);
        if (cfg == null || sFItems == null) return null;
        Object items = sFItems.get(cfg);
        return (items instanceof java.util.List) ? (java.util.List<?>) items : null;
    }

    private static void removeSpecs(Object repo, java.util.Collection<String> specs) {
        try {
            if (sMRemove != null) {
                sMRemove.invoke(repo, specs);
            }
        } catch (Throwable t) {
            Log.w(TAG, "removeSpecs: " + t);
        }
    }

    private static void addSpec(Object repo, int index, String spec) {
        try {
            if (sMAdd != null) {
                sMAdd.invoke(repo, index, spec);
            }
        } catch (Throwable t) {
            Log.w(TAG, "addSpec: " + t);
        }
    }

    // ══════════════════════════════════════════════════════════
    // br_container 热区
    // ══════════════════════════════════════════════════════════

    private static void installHotzone(final XposedInterface xposed,
                                       final ClassLoader pluginCl,
                                       final CcBigCardCorner.LogSink sink) {
        try {
            Class<?> gv = Class.forName(CLS_GROUP_VIEW, false, pluginCl);
            final java.lang.reflect.Field fBr = field(gv, "brContainer");
            java.lang.reflect.Method m = null;
            for (java.lang.reflect.Method cand : gv.getDeclaredMethods()) {
                if ("onAttachedToWindow".equals(cand.getName())
                        && cand.getParameterCount() == 0) {
                    m = cand;
                    break;
                }
            }
            if (m == null || fBr == null) {
                sink.log(Log.WARN, TAG, "hotzone: anchor not found");
                return;
            }
            m.setAccessible(true);
            xposed.hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object r = chain.proceed();
                    try {
                        Object self = chain.getThisObject();
                        Object br = fBr.get(self);
                        if (br instanceof android.view.ViewGroup) {
                            attachHotzone((android.view.ViewGroup) br, sink);
                        }
                    } catch (Throwable t) {
                        Safety.fail("group-hotzone", t);
                    }
                    return r;
                }
            });
            sink.log(Log.INFO, TAG, "hotzone installed on onAttachedToWindow");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "hotzone skip: " + t);
        }
    }

    private static void attachHotzone(android.view.ViewGroup br,
                                      final CcBigCardCorner.LogSink sink) {
        try {
            String tagKey = "originchanger.expand.hot";
            if (br.findViewWithTag(tagKey) != null) return;

            final View clickable;
            if (VISIBLE_BUTTON) {
                CcExpandButton btn = new CcExpandButton(br.getContext());
                btn.setTag(tagKey);
                clickable = btn;
            } else {
                View hot = new View(br.getContext());
                hot.setTag(tagKey);
                hot.setBackgroundColor(0x00000000);   // 全透明，不改变观感
                clickable = hot;
            }
            clickable.setClickable(true);
            clickable.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    // 状态感知：组合态 → 展开；已展开 → 收起
                    boolean grouped = isGrouped();
                    sink.log(Log.INFO, TAG, "hotzone clicked, grouped=" + grouped);
                    boolean ok = grouped ? expand(sink) : collapseToGroup(sink);
                    if (v instanceof CcExpandButton) {
                        ((CcExpandButton) v).setExpanded(!grouped);
                    }
                    if (!ok) {
                        sink.log(Log.INFO, TAG, "hotzone: toggle unavailable");
                    }
                }
            });

            // 尺寸：可见按钮与子磁贴同尺寸；透明热区撑满 br_container
            android.widget.FrameLayout.LayoutParams lp;
            if (VISIBLE_BUTTON) {
                int side = childItemSizePx(br);
                lp = new android.widget.FrameLayout.LayoutParams(side, side);
            } else {
                lp = new android.widget.FrameLayout.LayoutParams(
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT);
            }
            br.addView(clickable, lp);
            sink.log(Log.INFO, TAG, "hotzone added, visible=" + VISIBLE_BUTTON);
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "attachHotzone: " + t);
        }
    }

    /** 取连接组内小磁贴的边长（像素）；失败则用 46dp 兜底。 */
    private static int childItemSizePx(android.view.View any) {
        try {
            ClassLoader cl = any.getContext().getClassLoader();
            Class<?> qs = Class.forName(
                    "com.vivo.systemuiplugin.systemui.qs.utils.QsUtils", false, cl);
            for (java.lang.reflect.Method m : qs.getDeclaredMethods()) {
                if ("getFixedDimensionPixelSize".equals(m.getName())
                        && m.getParameterCount() == 1
                        && m.getParameterTypes()[0] == int.class) {
                    m.setAccessible(true);
                    Object v = m.invoke(null, 0x77071fdd);   // SIZE_1x1_CONNECT_GROUP_ITEM
                    if (v instanceof Integer && (Integer) v > 0) return (Integer) v;
                }
            }
        } catch (Throwable ignored) {
        }
        return Math.round(46f * any.getResources().getDisplayMetrics().density);
    }

    // ══════════════════════════════════════════════════════════
    // 诊断
    // ══════════════════════════════════════════════════════════

    private static void dumpConfig(Object repo, java.lang.reflect.Field fGson,
                                   java.lang.reflect.Field fFlow,
                                   CcBigCardCorner.LogSink sink) {
        if (repo == null || fFlow == null || sMGetValue == null) return;
        if (logCount++ >= LOG_LIMIT) return;
        Object cfg;
        try {
            Object flow = fFlow.get(repo);
            cfg = (flow == null) ? null : sMGetValue.invoke(flow);
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "get config fail: " + t);
            return;
        }
        if (cfg == null) {
            sink.log(Log.INFO, TAG, "config null yet");
            return;
        }

        // 整份 JSON 落盘
        try {
            Object gson = (fGson == null) ? null : fGson.get(repo);
            if (gson != null) {
                java.lang.reflect.Method toJson =
                        gson.getClass().getMethod("toJson", Object.class);
                String json = (String) toJson.invoke(gson, cfg);
                if (json != null) {
                    writeFile(OUT_JSON, json);
                    sink.log(Log.INFO, TAG, "config json saved, len=" + json.length());
                }
            }
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "toJson fail: " + t);
        }

        // 逐项打印
        try {
            Object items = (sFItems == null) ? null : sFItems.get(cfg);
            if (!(items instanceof java.util.List)) {
                sink.log(Log.INFO, TAG, "items not a List");
                return;
            }
            java.util.List<?> list = (java.util.List<?>) items;
            sink.log(Log.INFO, TAG, "items.size=" + list.size());
            for (int i = 0; i < list.size(); i++) {
                Object it = list.get(i);
                if (it == null) continue;
                String spec = str(sMGetSpec, it);
                Object child = invoke(sMGetChild, it);
                int cn = (child instanceof java.util.List)
                        ? ((java.util.List<?>) child).size() : -1;
                sink.log(Log.INFO, TAG, "#" + i + " " + spec
                        + " size=" + sizeName(it)
                        + " slot=" + slotOf(it) + " child=" + cn);

                if (SPEC_GROUP.equals(spec) && child instanceof java.util.List) {
                    java.util.List<?> kids = (java.util.List<?>) child;
                    for (int k = 0; k < kids.size(); k++) {
                        Object kid = kids.get(k);
                        sink.log(Log.INFO, TAG, "    child[" + k + "] "
                                + str(sMGetSpec, kid)
                                + " size=" + sizeName(kid)
                                + " slot=" + slotOf(kid));
                    }
                }
            }
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "dump items fail: " + t);
        }
    }

    private static String sizeName(Object item) {
        Object v = invoke(sMGetSize, item);
        if (v == null) return "null";
        String s = v.toString();
        int dot = s.lastIndexOf('.');
        return dot > 0 ? s.substring(dot + 1) : s;
    }

    private static String slotOf(Object item) {
        Object slot = invoke(sMGetSlot, item);
        if (slot == null) return "null";
        return "[" + val(sFRow, slot) + "," + val(sFCol, slot) + "]";
    }

    // ══════════════════════════════════════════════════════════
    // 工具
    // ══════════════════════════════════════════════════════════

    private static void backup(Object repo) {
        try {
            Object flow = field(CLS_REPO, repo, "tileLayoutConfigFlow");
            Object cfg = (flow == null) ? null : sMGetValue.invoke(flow);
            Object gson = field(CLS_REPO, repo, "gson");
            if (cfg == null || gson == null) return;
            java.lang.reflect.Method toJson = gson.getClass().getMethod("toJson", Object.class);
            String json = (String) toJson.invoke(gson, cfg);
            if (json != null) {
                writeFile("/sdcard/originchanger_layout.backup.json", json);
                Log.i(TAG, "backup written");
            }
        } catch (Throwable t) {
            Log.w(TAG, "backup fail: " + t);
        }
    }

    private static Object field(String cls, Object o, String name) {
        try {
            Class<?> c = Class.forName(cls, false, o.getClass().getClassLoader());
            java.lang.reflect.Field f = field(c, name);
            return (f == null) ? null : f.get(o);
        } catch (Throwable t) {
            return null;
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

    /** 取枚举常量（静态字段），失败返回 null。 */
    private static Object enumConst(Class<?> cls, String name) {
        try {
            java.lang.reflect.Field f = cls.getDeclaredField(name);
            f.setAccessible(true);
            return f.get(null);
        } catch (Throwable t) {
            return null;
        }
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

    private static java.lang.reflect.Method findMethod1(Class<?> cls, String name,
                                                        Class<?> p) {
        for (java.lang.reflect.Method m : cls.getDeclaredMethods()) {
            if (m.getName().equals(name) && m.getParameterCount() == 1
                    && m.getParameterTypes()[0].isAssignableFrom(p)) {
                m.setAccessible(true);
                return m;
            }
        }
        for (java.lang.reflect.Method m : cls.getDeclaredMethods()) {
            if (m.getName().equals(name) && m.getParameterCount() == 1) {
                m.setAccessible(true);
                return m;
            }
        }
        return null;
    }

    private static java.lang.reflect.Method findMethod2(Class<?> cls, String name,
                                                        Class<?> p1, Class<?> p2) {
        for (java.lang.reflect.Method m : cls.getDeclaredMethods()) {
            if (m.getName().equals(name) && m.getParameterCount() == 2) {
                m.setAccessible(true);
                return m;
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

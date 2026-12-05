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
            "com.vivo.systemuiplugin.systemui.qs.data.model.TileLayoutItem";

    private static final String CLS_SLOT =
            "com.vivo.systemuiplugin.systemui.qs.data.model.TileSlot";

    private static final String CLS_CFG =
            "com.vivo.systemuiplugin.systemui.qs.data.model.TileLayoutConfig";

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

    /** 连接组成员存设置时的键名（资源 vivo_super_qs_connect_group_tiles 同名）。 */
    private static final String PREF_CONNECT_TILES = "vivo_super_qs_connect_group_tiles";
    /** 资源 string vivo_super_qs_connect_group_tiles (0x77130b36) 的值。 */
    private static final String[] CONNECT_GROUP_RESOURCE_DEFAULT = {
            "wifi", "cellular", "bluetooth", "offline",
            "nfc", "hotspot", "vivo_share", "data_switch"};

    /** 布局持久化用的 Settings.Secure 键（smali L262 实证）。 */
    private static final String KEY_QS_TILES_LAYOUT = "sysui_qs_tiles_layout";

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
    private static java.lang.reflect.Field sFItems, sFSpec, sFSize, sFSlot, sFRow, sFCol;
    private static java.lang.reflect.Method sMRemove, sMAdd, sMGetValue;

    // ── 原子展开路径所需 ───────────────────────────────────────
    private static java.lang.reflect.Method sMRelayout;          // access$relayoutItems(static)
    private static java.lang.reflect.Field sFUnderscoreFlow;     // _tileLayoutConfigFlow
    private static java.lang.reflect.Field sFPublicFlow;         // tileLayoutConfigFlow (StateFlow)
    private static java.lang.reflect.Method sMSetValue;          // MutableStateFlow.setValue
    private static java.lang.reflect.Constructor<?> sMCtorItem3; // TileLayoutItem(spec,size,slot)
    private static java.lang.reflect.Constructor<?> sMCtorSlot;  // TileSlot(row,col)
    private static Object sSize2x1;                              // TileSizeEnum.SIZE_2x1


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
                    "com.vivo.systemuiplugin.systemui.qs.data.model.TileSizeEnum",
                    false, pluginCl);

            final java.lang.reflect.Field fGson = field(repoCls, "gson");
            final java.lang.reflect.Field fFlow = field(repoCls, "tileLayoutConfigFlow");
            // 优先用 StateFlow 接口上的 getValue —— 这样对
            // tileLayoutConfigFlow(StateFlow) 和 _tileLayoutConfigFlow(MutableStateFlow)
            // 两个实例都能调用。退回到字段声明类型。
            sMGetValue = null;
            try {
                Class<?> stateFlow = Class.forName(
                        "kotlinx.coroutines.flow.StateFlow", false, pluginCl);
                sMGetValue = findMethod(stateFlow, "getValue");
            } catch (Throwable ignored) {
            }
            if (sMGetValue == null) {
                sMGetValue = findMethod(fFlow == null ? null : fFlow.getType(), "getValue");
            }
            // data.model.TileLayoutItem 是极简 Kotlin data class：
            //   只有 <init>(spec,size,slot)、copy$default 和 equals/hashCode/toString，
            //   **没有任何 getter**，字段是 public final，直接读。
            sFItems = field(sCfgCls, "items");
            sFSpec = field(sItemCls, "spec");
            sFSize = field(sItemCls, "size");
            sFSlot = field(sItemCls, "slot");
            sFRow = field(sSlotCls, "row");
            sFCol = field(sSlotCls, "column");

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
            sFPublicFlow = field(repoCls, "tileLayoutConfigFlow");
            sMSetValue = findMethod1(
                    sFUnderscoreFlow == null ? null : sFUnderscoreFlow.getType(),
                    "setValue", Object.class);
            try {
                // data.model 版构造：<init>(String spec, TileSizeEnum size, TileSlot slot)
                // 只有 3 个参数 —— 布局配置层不存 childItems / tileRecord。
                sMCtorItem3 = sItemCls.getDeclaredConstructor(
                        String.class, sSizeEnumCls, sSlotCls);
                sMCtorItem3.setAccessible(true);
            } catch (Throwable t) {
                sMCtorItem3 = null;
            }
            try {
                sMCtorSlot = sSlotCls.getDeclaredConstructor(int.class, int.class);
                sMCtorSlot.setAccessible(true);
            } catch (Throwable t) {
                sMCtorSlot = null;
            }
            // qs.data.model.TileSizeEnum 只有三个值：SIZE_2x1 / SIZE_4x1 / SIZE_4x2。
            // getDefaultLayout 里**每个磁贴都用 SIZE_2x1**，真实尺寸由 spec 决定，
            // 所以展开/收起一律用 SIZE_2x1 即可。
            sSize2x1 = enumConst(sSizeEnumCls, "SIZE_2x1");
            // 持久化：直接写 Settings.Secure（saveTileLayoutConfig 是 suspend，传 null 会崩），
            // 有 Context 就能用；不需要额外的反射件。

            sink.log(Log.INFO, TAG, "classes ready; mutation=" + ALLOW_MUTATION
                    + " atomic=" + (sMRelayout != null && sMSetValue != null
                            && sMCtorItem3 != null && sSize2x1 != null)
                    + " ctx=" + (currentContext() != null));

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
                String spec = specOf(it);
                if (SPEC_GROUP.equals(spec)) {
                    idx = i;
                    // data.model 的 TileLayoutItem **不存 childItems**，
                    // 连接组子项存在系统设置里（见 readConnectChildSpecs）。
                    childSpecs.addAll(readConnectChildSpecs(sink));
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

            // 记录快照：收起时只收这些 spec，避免白名单误伤用户独立放置的磁贴
            sExpandedFrom = new java.util.ArrayList<>(childSpecs);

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
                    || sMCtorItem3 == null || sMCtorSlot == null || sSize2x1 == null) {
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
                        Object it = sMCtorItem3.newInstance(new Object[]{
                                sp, sSize2x1, slot});
                        list.add(it);
                    }
                    inserted = true;
                    continue;
                }
                Object it = items.get(i);
                String sp = specOf(it);
                if (SPEC_GROUP.equals(sp)) continue;   // 双保险：跳过组合本身
                list.add(it);
            }
            // 兜底：idx 越界时（理论上不会）把子项补在末尾，避免静默丢内容
            if (!inserted && !childSpecs.isEmpty()) {
                for (String sp : childSpecs) {
                    Object slot = sMCtorSlot.newInstance(
                            new Object[]{Integer.valueOf(0), Integer.valueOf(0)});
                    list.add(sMCtorItem3.newInstance(new Object[]{
                            sp, sSize2x1, slot}));
                }
                inserted = true;
            }
            if (list.isEmpty()) return false;

            // vivo 自己的重排逻辑，4 列网格
            Object relaid = sMRelayout.invoke(null, repo, list);
            if (!(relaid instanceof java.util.ArrayList)) relaid = list;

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
     * 持久化配置。
     *
     * 第 7 轮修正后，`sCfgCls` 已经是 `qs.data.model.TileLayoutConfig`，
     * 与 `saveTileLayoutConfig` 收的类型一致 —— 不需要跨层 Gson 转换，
     * 直接调用即可。
     *
     * ── 为什么不用 saveTileLayoutConfig ──────────────────────
     * 它是 **suspend 函数**，第二个参数是
     * `kotlin.coroutines.jvm.internal.ContinuationImpl`（具体类，不是接口）：
     *
     *   saveTileLayoutConfig(cfg, cont):
     *       Dispatchers.getIO()
     *       new saveTileLayoutConfig$2(cfg, this, null)
     *       withContext(io, block, cont)      ← L3341，cont 传 null 必崩
     *
     * 传 null 会直接抛异常；而 ContinuationImpl 是类，Proxy 也代理不了。
     *
     * 所以这里**自己完成它做的两件实质性的事**（已从 smali L180/262-266 确认）：
     *   1. json = repo.gson.toJson(cfg)
     *   2. Settings.Secure.putString(ctx, "sysui_qs_tiles_layout", json)
     *
     * 这比硬构造一个 Continuation 简单得多，而且行为等价 ——
     * 内存态我们在调用方已经 setValue 过了。
     */
    private static boolean persistConfig(Object repo, Object cfg) {
        try {
            if (repo == null || cfg == null) return false;

            android.content.Context ctx = currentContext();
            if (ctx == null) return false;

            Class<?> rc = (sRepoCls != null) ? sRepoCls : repo.getClass();
            java.lang.reflect.Field fGson = field(rc, "gson");
            if (fGson == null) return false;
            Object gsonObj = fGson.get(repo);
            if (gsonObj == null) return false;

            java.lang.reflect.Method toJson =
                    gsonObj.getClass().getMethod("toJson", Object.class);
            String json = (String) toJson.invoke(gsonObj, cfg);
            if (json == null) return false;

            android.provider.Settings.Secure.putString(
                    ctx.getContentResolver(), KEY_QS_TILES_LAYOUT, json);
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
                    || sMCtorItem3 == null || sMCtorSlot == null
                    || sSize2x1 == null) {
                return false;
            }
            java.util.List<?> items = currentItems(repo);
            if (items == null || items.isEmpty()) return false;

            // 组合 item：3 参构造（spec, size, slot）。
            // data.model 层不存 childItems —— 连接组的子项由系统从设置里重建，
            // 所以收起时只要把 "connect_group" 这个 spec 放回去即可。
            Object groupSlot = sMCtorSlot.newInstance(
                    new Object[]{Integer.valueOf(0), Integer.valueOf(0)});
            Object groupItem = sMCtorItem3.newInstance(new Object[]{
                    SPEC_GROUP, sSize2x1, groupSlot});

            // 3) 重组：跳过所有连接类 spec 与已有 connect_group，在 at 处插入组合
            java.util.ArrayList<Object> list = new java.util.ArrayList<>();
            boolean inserted = false;
            for (int i = 0; i < items.size(); i++) {
                Object it = items.get(i);
                String sp = specOf(it);
                if (SPEC_GROUP.equals(sp)) continue;
                if (sp != null && CONNECT_SPECS.contains(sp)) continue;
                if (!inserted && i >= at) {
                    list.add(groupItem);
                    inserted = true;
                }
                list.add(it);
            }
            if (!inserted) list.add(0, groupItem);

            Object relaid = sMRelayout.invoke(null, repo, list);
            if (!(relaid instanceof java.util.ArrayList)) relaid = list;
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


    /** 当前是否处于"组合态"（items 里存在 connect_group）。 */
    static boolean isGrouped() {
        try {
            Object repo = sRepo;
            if (repo == null) return true;
            java.util.List<?> items = currentItems(repo);
            if (items == null) return true;
            for (Object it : items) {
                if (SPEC_GROUP.equals(specOf(it))) return true;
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

            // 优先使用展开时记录下来的子项快照。
            // 只靠 CONNECT_SPECS 白名单有误收风险：如果用户故意把 hotspot /
            // nfc 之类放在组合外当独立磁贴用，白名单会把它们收进组合。
            // 有快照时只收快照里的那些。
            final java.util.List<String> wanted =
                    (sExpandedFrom == null || sExpandedFrom.isEmpty()) ? null : sExpandedFrom;
            if (wanted != null) {
                sink.log(Log.INFO, TAG, "collapse: using recorded snapshot " + wanted);
            }

            // 找出当前外层里属于连接类的 spec，并记录最靠前的位置
            java.util.List<String> present = new java.util.ArrayList<>();
            int first = Integer.MAX_VALUE;
            for (int i = 0; i < items.size(); i++) {
                String sp = specOf(items.get(i));
                boolean hit = (wanted != null)
                        ? wanted.contains(sp)
                        : (sp != null && CONNECT_SPECS.contains(sp));
                if (hit) {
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
                sExpandedFrom = null;   // 组合已收回，快照作废
                return true;
            }

            // 回退：旧的异步路径
            sink.log(Log.WARN, TAG, "atomic collapse unavailable, falling back");
            removeSpecs(repo, present);
            addSpec(repo, at, SPEC_GROUP);
            sink.log(Log.INFO, TAG, "collapse done (fallback)");
            sExpandedFrom = null;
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
        if (repo == null || sFPublicFlow == null || sMGetValue == null || sFItems == null) {
            return null;
        }
        Object flow = sFPublicFlow.get(repo);          // tileLayoutConfigFlow (StateFlow)
        if (flow == null) return null;
        Object cfg = sMGetValue.invoke(flow);
        if (cfg == null) return null;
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
                String spec = specOf(it);
                sink.log(Log.INFO, TAG, "#" + i + " " + spec
                        + " size=" + sizeName(it)
                        + " slot=" + slotOf(it));

                // 连接组的子项不在布局配置里，单独从设置读出来打印
                if (SPEC_GROUP.equals(spec)) {
                    java.util.List<String> kids = readConnectChildSpecs(sink);
                    sink.log(Log.INFO, TAG, "    connect group children("
                            + kids.size() + ")=" + kids);
                }
            }
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "dump items fail: " + t);
        }
    }

    private static String sizeName(Object item) {
        Object v = sizeOf(item);
        if (v == null) return "null";
        String s = v.toString();
        int dot = s.lastIndexOf('.');
        return dot > 0 ? s.substring(dot + 1) : s;
    }

    private static String slotOf(Object item) {
        Object slot = fieldValue(sFSlot, item);
        if (slot == null) return "null";
        return "[" + val(sFRow, slot) + "," + val(sFCol, slot) + "]";
    }

    /** data.model.TileLayoutItem 没有 getter，直接读 public final spec 字段。 */
    private static String specOf(Object item) {
        Object v = fieldValue(sFSpec, item);
        return v == null ? null : v.toString();
    }

    /** 读 size 字段。 */
    private static Object sizeOf(Object item) {
        return fieldValue(sFSize, item);
    }

    private static Object fieldValue(java.lang.reflect.Field f, Object o) {
        try {
            return (f == null || o == null) ? null : f.get(o);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 读连接组当前的子磁贴 spec 列表。
     *
     * 为什么要从设置读：`qs.data.model.TileLayoutItem` 只有
     * (spec, size, slot) 三个字段，**布局配置层不存 childItems**。
     * 连接组的成员存在系统设置里，键名来自资源
     * `vivo_super_qs_connect_group_tiles`（`vivo_super_qs_connect_group_tiles`）。
     *
     * 依次尝试：Settings.Secure / Settings.System / 常见 SharedPreferences 文件。
     * 全部失败时返回默认三件套（与
     * `getConnectGroupTileValue(sps=true)` 的硬编码默认值一致）。
     */
    private static java.util.List<String> readConnectChildSpecs(CcBigCardCorner.LogSink sink) {
        String raw = null;
        try {
            android.content.Context ctx = currentContext();
            if (ctx != null) {
                String[] names = {PREF_CONNECT_TILES, "vivo_super_qs_connect_group_tiles"};
                for (String n : names) {
                    try {
                        raw = android.provider.Settings.Secure.getString(
                                ctx.getContentResolver(), n);
                    } catch (Throwable ignored) {
                    }
                    if (raw != null && !raw.isEmpty()) break;
                    try {
                        raw = android.provider.Settings.System.getString(
                                ctx.getContentResolver(), n);
                    } catch (Throwable ignored) {
                    }
                    if (raw != null && !raw.isEmpty()) break;
                    // SharedPreferences 兜底
                    String[] files = {"vivo_qs", "super_qs", "qs_prefs", "systemui"};
                    for (String fn : files) {
                        try {
                            android.content.SharedPreferences sp =
                                    ctx.getSharedPreferences(fn, android.content.Context.MODE_PRIVATE);
                            String v2 = sp.getString(n, null);
                            if (v2 != null && !v2.isEmpty()) {
                                raw = v2;
                                break;
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                    if (raw != null && !raw.isEmpty()) break;
                }
            }
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "readConnectChildSpecs: " + t);
        }

        java.util.List<String> out = new java.util.ArrayList<>();
        if (raw != null && !raw.isEmpty()) {
            for (String s : raw.split(",")) {
                String t = s.trim();
                if (!t.isEmpty()) out.add(t);
            }
        }
        if (out.isEmpty()) {
            // 设置里为空时，vivo 会回落到**资源** string 0x77130b36
            // （getConnectGroupTileValue 的 smali L2393-2440：为空 -> ctx.getString(0x77130b36)），
            // 该资源 = wifi,cellular,bluetooth,offline,nfc,hotspot,vivo_share,data_switch。
            //
            // 注意不要用 "wifi,cellular,offline" —— 那是 sps=true 分支的硬编码值
            // （L2361-2369），不是普通路径的默认。
            for (String d : CONNECT_GROUP_RESOURCE_DEFAULT) out.add(d);
            sink.log(Log.INFO, TAG, "connect children: setting empty, resource default " + out);
        } else {
            sink.log(Log.INFO, TAG, "connect children from settings: " + out);
        }
        return out;
    }

    /** 拿一个可用的 Context（SystemUI 进程里通常是 ActivityThread.currentApplication）。 */
    private static android.content.Context currentContext() {
        if (sContext != null) return sContext;
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            java.lang.reflect.Method cur = at.getDeclaredMethod("currentApplication");
            cur.setAccessible(true);
            Object app = cur.invoke(null);
            if (app instanceof android.content.Context) {
                sContext = (android.content.Context) app;
            }
        } catch (Throwable ignored) {
        }
        return sContext;
    }

    private static android.content.Context sContext;

    /** 展开时记录的子项快照，收起时优先用它，避免白名单误收。 */
    private static java.util.List<String> sExpandedFrom;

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
        // 先沿类/父类链找
        for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
            for (java.lang.reflect.Method m : c.getDeclaredMethods()) {
                if (m.getName().equals(name) && m.getParameterCount() == 0) {
                    m.setAccessible(true);
                    return m;
                }
            }
        }
        // 再找接口方法（StateFlow.getValue 这类声明在接口上）
        for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
            for (Class<?> itf : allInterfaces(c)) {
                for (java.lang.reflect.Method m : itf.getDeclaredMethods()) {
                    if (m.getName().equals(name) && m.getParameterCount() == 0) {
                        m.setAccessible(true);
                        return m;
                    }
                }
            }
        }
        return null;
    }

    /** 递归收集一个类实现的所有接口。 */
    private static java.util.List<Class<?>> allInterfaces(Class<?> cls) {
        java.util.List<Class<?>> out = new java.util.ArrayList<>();
        java.util.ArrayDeque<Class<?>> queue = new java.util.ArrayDeque<>();
        for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
            for (Class<?> itf : c.getInterfaces()) queue.add(itf);
        }
        while (!queue.isEmpty()) {
            Class<?> itf = queue.poll();
            if (itf == null || out.contains(itf)) continue;
            out.add(itf);
            for (Class<?> sup : itf.getInterfaces()) queue.add(sup);
        }
        return out;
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

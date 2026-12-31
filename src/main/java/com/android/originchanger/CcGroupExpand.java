package com.android.originchanger;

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

    /** 连接组成员存设置时的键名（资源 vivo_super_qs_connect_group_tiles 同名）。 */
    private static final String PREF_CONNECT_TILES = "vivo_super_qs_connect_group_tiles";
    /** 资源 string vivo_super_qs_connect_group_tiles (0x77130b64) 的值。 */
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
     * ★ 总开关：false 时 install() 第一件事就 return，不装任何 hook、不碰任何 View。
     * 只留一个落盘标记 groupexpand.install-skipped.mark 证明代码已生效。
     * 需要打开任何能力（诊断 / 热区 / 浮层）前，必须先把这里改成 true。
     */
    private static final boolean INSTALL_ENABLED = true;
    private static final boolean ALLOW_MUTATION = false;

    private static final boolean ENABLE_DIAG = false;

    /**
     * 长按菜单识别探针（只记录，不改行为）。
     * 用户说的「长按可以展开二级菜单」到底是 vivo 原生的长按弹窗、还是
     * HC 那种 4 磁贴浮层，必须先看清楚；看清楚了再决定要不要自己画。
     */
    // 2026-12-30 关掉：alpha-trace（钩全局 View.setAlpha）和 longpress 探针（钩全局
    // View.setOnLongClickListener）都是诊断用，证据已收齐，留着只会在动画期做无谓的资源名解析、
    // 抓调用栈和写盘（/sdcard/alpha_trace.txt 已累积到 44MB）。注意下面的 installBackInterceptor
    // 是功能性代码（MiniHub 打开时拦返回键），已移出本开关块。
    private static final boolean IDENTIFY_LONGPRESS = false;

    /** 在 br_container 上加展开热区 */
    private static final boolean ENABLE_HOTZONE = false;

    /**
     * QS 面板顶部结构探测器（只读）。
     *
     * 用户要「仿 iOS，把设置和编辑两个按钮放到顶部左右两边」。
     * 动手画之前必须先摸清下拉面板的层级和顶部现状 —— 见 QsTopBarProbe。
     */
    private static final boolean ENABLE_TOP_BAR_PROBE = false;

    /**
     * 仿 iOS：设置 / 编辑 两个按钮摆到 QS 顶部左右两边（见 QsTopBarStyler）。
     */
    private static final boolean ENABLE_TOP_BAR_STYLE = true;

    /**
     * 隐私/服务提示（「相机 正在使用」）定位：移到状态栏上方并水平居中。
     *
     * 走 hook 路线（PrivacyChipStyler）：vivo 的 VivoAnimationLinearLayout
     * 在 onLayout 里把子 View 硬编码到 x=0，并用属性动画每帧覆盖 translation，
     * 所以改属性无效，必须 hook 方法。
     */
    // 隐私提示定位已改由 QsTopBarStyler 的运行时方案实现（OnPreDraw 闭环校正），
    // 这条 hook 路径加载不到 VivoAnimationLinearLayout（privacy-class-notfound），
    // 保留开关但关闭，避免每次启动都做无效的 hook 尝试。
    private static final boolean ENABLE_PRIVACY_CHIP_POS = false;

    /**
     * 在右下格里画 HC 风格的 4 小图标（CcMiniCluster，走 setBackground，
     * 不参与布局，不会重演 addView 事故）。
     *
     * 首轮上机只验证「画得出来、不破坏布局」，因此同时挂绘制探针，
     * 用来确认飞行模式那格到底由谁绘制（见 installDrawProbe）。
     */
    private static final boolean ENABLE_MINI_CLUSTER = true;

    /**
     * 入口样式：
     *   false = 方案B，全透明热区，完全保留现有观感
     *   true  = 方案A，在右下格盖一个可见的圆形展开按钮（CcExpandButton）
     */
    private static final boolean VISIBLE_BUTTON = false;

    /**
     * 点击后做什么 —— A / B 两种方案的岔路口。
     *
     *   false = 方案A：用 OriginOS 官方 API 真正重排磁贴。
     *           磁贴变成独立 2x1 卡片，写进 sysui_qs_tiles_layout，重启后保持。
     *           改的是系统配置（有备份）。
     *
     *   true  = 方案B：完全不改配置，弹一层浮层把磁贴铺开展示
     *           （CcGroupOverlay，照 HyperChanger 的做法）。
     *           关闭后一切恢复原样。
     */
    private static final boolean USE_OVERLAY_MODE = false;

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
        debugMark("install-entry");
        if (!INSTALL_ENABLED) {
            debugMark("install-skipped");
            return;
        }
        if (xposed == null || pluginCl == null) {
            debugMark("install-null-args");
            return;
        }
        try {
            Class<?> repoCls = Class.forName(CLS_REPO, false, pluginCl);
            sRepoCls = repoCls;
            debugMark("repo-class-ok");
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

            // 诊断（视图树 dump）和热区共用同一个锚点：连接组 View 的
            // onAttachedToWindow。所以这里必须无条件装 view hook —— 只装
            // repo 构造 hook 是白装：repo 在模块 install 之前就构造好了。
            if (ENABLE_DIAG || ENABLE_HOTZONE || ENABLE_MINI_CLUSTER
                    || ENABLE_TOP_BAR_PROBE) {
                sXposedRef = xposed;
                installViewHook(xposed, pluginCl, sink);
            }

            // 隐私/服务提示定位：必须 hook 在**类方法**上（onLayout / applyToView），
            // 而不是等视图出现后再改属性 —— 那两处是 vivo 硬编码 x=0 并每帧用
            // 属性动画覆盖 translation 的地方，见 PrivacyChipStyler 类头注释。
            if (ENABLE_PRIVACY_CHIP_POS) {
                PrivacyChipStyler.install(xposed, pluginCl, sink);
            }

            // repo 构造 hook 只用于拿 repo 对象本身（expand/collapse 需要它）。
            // 它拿不到布局 —— 见类头注释。
            if (ALLOW_MUTATION) {
                try {
                    xposed.hook(repoCls.getDeclaredConstructors()[0])
                            .intercept(new XposedInterface.Hooker() {
                                @Override
                                public Object intercept(XposedInterface.Chain chain)
                                        throws Throwable {
                                    Object r = chain.proceed();
                                    try {
                                        sRepo = chain.getThisObject();
                                    } catch (Throwable t) {
                                        Safety.fail("group-expand-repo", t);
                                    }
                                    return r;
                                }
                            });
                    debugMark("repo-hook-installed");
                } catch (Throwable t) {
                    sink.log(Log.WARN, TAG, "repo hook skip: " + t);
                }
            }

            sink.log(Log.INFO, TAG, "probe installed");
            debugMark("install-ok");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "skip: " + t);
            debugMark("install-fail-" + t.getClass().getSimpleName());
        }
    }

    /** 落盘诊断标记：install 走到哪一步（logcat 抓不到时用）。 */
    static void debugMarkStatic(String step) {
        debugMark(step);
    }

    static void writeFileStatic(String path, String content) {
        writeFile(path, content);
    }

    private static void debugMark(String step) {
        try {
            String dir = "/data/user_de/0/com.android.systemui/originchanger";
            new java.io.File(dir).mkdirs();
            java.io.FileWriter fw = new java.io.FileWriter(
                    dir + "/groupexpand." + step + ".mark", false);
            fw.write(String.valueOf(System.currentTimeMillis()));
            fw.close();
        } catch (Throwable ignored) {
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

    /**
     * 在连接组 View 的 onAttachedToWindow 上挂钩：拿到 br_container 后
     *   · ENABLE_DIAG   → dump 子 View 树到 /sdcard/originchanger_layout.json
     *   · ENABLE_HOTZONE → 给它挂点按/长按入口（不 addView）
     */
    private static void installViewHook(final XposedInterface xposed,
                                        final ClassLoader pluginCl,
                                        final CcBigCardCorner.LogSink sink) {
        debugMark("hotzone-install-enter");
        try {
            Class<?> gv = Class.forName(CLS_GROUP_VIEW, false, pluginCl);
            debugMark("hotzone-class-forname-ok");
            final java.lang.reflect.Field fBr = field(gv, "brContainer");
            debugMark("hotzone-field-done-" + (fBr != null));
            java.lang.reflect.Method m = null;
            for (Class<?> c = gv; c != null && m == null; c = c.getSuperclass()) {
                for (java.lang.reflect.Method cand : c.getDeclaredMethods()) {
                    if ("onAttachedToWindow".equals(cand.getName())
                            && cand.getParameterCount() == 0) {
                        m = cand;
                        break;
                    }
                }
            }
            if (m == null || fBr == null) {
                sink.log(Log.WARN, TAG, "hotzone: anchor not found");
                debugMark("hotzone-no-anchor-m" + (m != null) + "-f" + (fBr != null) + "-v2");
                return;
            }
            m.setAccessible(true);
            xposed.hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object r = chain.proceed();
                    final Object self = chain.getThisObject();
                    try {
                        Object br = fBr.get(self);
                        debugMark("hotzone-onattach-fired");
                        if (br instanceof android.view.ViewGroup) {
                            // ⚠ onAttachedToWindow 时还没 inflate / measure，
                            //   子 View 数是 0、尺寸全是 0。真正的 dump 必须
                            //   推迟到 layout 之后，见 scheduleDump()。
                            if (ENABLE_DIAG || ENABLE_HOTZONE || ENABLE_MINI_CLUSTER
                                    || ENABLE_TOP_BAR_PROBE) {
                                scheduleDump(self, fBr, sink);
                            }
                        }
                    } catch (Throwable t) {
                        Safety.fail("group-hotzone", t);
                    }
                    return r;
                }
            });
            sink.log(Log.INFO, TAG, "view hook installed on onAttachedToWindow");
            debugMark("hotzone-hook-installed");
            if (IDENTIFY_LONGPRESS) {
                installLongPressProbe(xposed, sink);
                installAlphaTrace(xposed, sink);
                // ⚠ 2026-12-07 回退：installHeaderAlphaControl 拦截 instantCollapsed
                //   后 vivo 状态机卡住、控制中心打不开、界面全黑。已停用。
                // installHeaderAlphaControl(xposed, pluginCl, sink);
            }
            // 功能性：MiniHub 打开时消费返回键（不依赖诊断开关）
            installBackInterceptor(xposed, pluginCl, sink);
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "hotzone skip: " + t);
        }
    }

    // ══════════════════════════════════════════════════════════
    // 诊断：长按之后冒出来的是哪个菜单
    // ══════════════════════════════════════════════════════════

    /**
     * 不改任何行为，只记录「长按磁贴后新加入窗口的 View 是什么」。
     *
     * 目的：用户说「长按可以展开二级菜单」，但 vivo 原生的长按大概只是弹
     * 一个设置项列表，跟 HC 那种 4 磁贴浮层不是一回事。在动手画 4 个小图标
     * 之前必须先分清是哪一个，否则又会照上次一样理解错需求。
     *
     * 落盘（每次进程只记第一条长按，避免刷屏）：
     *   /data/user_de/0/com.android.systemui/originchanger/longpress.probe.txt
     */
    /**
     * 拦截返回（含手势返回），二级页打开时先关它，不要让 QS 整体退出。
     *
     * ⚠ 手势返回走预测性返回（OnBackInvokedDispatcher），
     *   不一定触发 View.onKey，所以必须在 SystemUI 的 window 层拦截。
     *
     * 做法：hook Window.Callback 的 onBackPressed / onBackInvoked，
     *   若 MiniHub 正打开则消费掉并关闭。
     */
    /**
     * 拦截返回（含侧边手势返回），二级页打开时先关它，不让 QS 整体退出。
     *
     * ══════════════════════════════════════════════════════════════
     * 之前为什么失败
     * ══════════════════════════════════════════════════════════════
     *   1) hook Window.Callback 接口方法 —— 接口没有方法体，hook 不到实现；
     *   2) 在 root 上 setOnKeyListener —— 手势返回走预测性返回，
     *      根本不产生 KeyEvent，直接由 OnBackInvokedDispatcher 分发。
     *
     * ══════════════════════════════════════════════════════════════
     * 现在怎么做
     * ══════════════════════════════════════════════════════════════
     *   hook ViewRootImpl 的 onBackInvoked / handleOnBackPressed，
     *   这是所有返回（按键 + 手势）最终都会走到的点。
     *   MiniHub.isOpen() 为真时消费掉。
     */
    private static void installBackInterceptor(final XposedInterface xposed,
                                               final ClassLoader pluginCl,
                                               final CcBigCardCorner.LogSink sink) {
        int hooked = 0;
        // ① ViewRootImpl：按键返回 + 手势返回的公共汇聚点
        try {
            Class<?> vrCls = Class.forName("android.view.ViewRootImpl");
            String[] names = {"handleOnBackPressed", "onBackInvoked", "dispatchBackKeyEvent"};
            for (final String n : names) {
                try {
                    java.lang.reflect.Method m = vrCls.getDeclaredMethod(n);
                    m.setAccessible(true);
                    xposed.hook(m).intercept(new XposedInterface.Hooker() {
                        @Override
                        public Object intercept(XposedInterface.Chain chain) throws Throwable {
                            if (MiniHub.isOpen()) {
                                try {
                                    MiniHub.close();
                                    debugMark("back-vri-" + n);
                                } catch (Throwable ignored) {
                                }
                                return null;   // 消费，不再往下走
                            }
                            return chain.proceed();
                        }
                    });
                    hooked++;
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }

        // ② 兜底：Dialog / PhoneWindow 的 onBackPressed
        try {
            Class<?> actCls = Class.forName("android.app.Activity");
            java.lang.reflect.Method m = actCls.getDeclaredMethod("onBackPressed");
            m.setAccessible(true);
            xposed.hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    if (MiniHub.isOpen()) {
                        try {
                            MiniHub.close();
                            debugMark("back-activity");
                        } catch (Throwable ignored) {
                        }
                        return null;
                    }
                    return chain.proceed();
                }
            });
            hooked++;
        } catch (Throwable ignored) {
        }

        debugMark("back-hook-count-" + hooked);
        sink.log(Log.INFO, TAG, "back interceptor hooked " + hooked);
    }

    /**
     * 追踪顶部按钮的 alpha 写入 —— 用来定位「按钮出现两次」的真正来源。
     *
     * 记录：谁调的（调用栈）、改成多少。
     * 只记录「设置 / 编辑」两个按钮，其他 View 直接放行。
     */
    /**
     * 接管 VivoSuperQSHeader.setViewAlpha —— 修「顶部按钮出现两次」。
     *
     * ══════════════════════════════════════════════════════════════
     * alpha-trace 拿到的证据（2026-12-07）
     * ══════════════════════════════════════════════════════════════
     *  vivo 在 QS 中心初始化时会跑**两轮**弹簧动画：
     *    第 1 轮  QSCenterWindowView.instantCollapsed  →  0 → 1.0
     *       ↓ resetSpringItemState（归零）
     *    第 2 轮  QSCenterWindowView.instantExpand     →  0 → 1.0
     *
     *  这就是用户看到的「按钮出现两次」。是 vivo 原生行为，
     *  但两轮之间间隔极短、且第一轮对应的界面还没展开完，
     *  所以视觉上就是「闪了一下再出现」。
     *
     * ── 处理办法 ────────────────────────────────────────────────
     *  接管 setViewAlpha，**把 collapsed 那一轮直接吃掉**
     *  （保持 alpha=0，不启动第一轮弹簧），只让 expand 那一轮生效。
     *
     *  判据：调用栈里出现 `instantCollapsed` 就是第一轮，直接写 0 返回。
     */
    private static void installHeaderAlphaControl(final XposedInterface xposed,
                                                  final ClassLoader pluginCl,
                                                  final CcBigCardCorner.LogSink sink) {
        try {
            Class<?> cls = Class.forName(
                    "com.vivo.systemuiplugin.systemui.vivoqscenter.view.VivoSuperQSHeader",
                    false, pluginCl);
            java.lang.reflect.Method m = null;
            for (java.lang.reflect.Method cand : cls.getDeclaredMethods()) {
                if ("setViewAlpha".equals(cand.getName())) {
                    m = cand;
                    break;
                }
            }
            if (m == null) {
                debugMark("hdr-alpha-no-method");
                return;
            }
            m.setAccessible(true);
            final java.lang.reflect.Method target = m;
            xposed.hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    try {
                        if (isFromInstantCollapsed()) {
                            // 第一轮：强制 alpha=0，不播放弹簧
                            Object[] args = chain.getArgs().toArray();
                            for (int i = 0; i < args.length; i++) {
                                if (args[i] instanceof Float) args[i] = 0f;
                                else if (args[i] instanceof Integer) args[i] = 0;
                            }
                            debugMark("hdr-alpha-skip-collapsed");
                            return target.invoke(chain.getThisObject(), args);
                        }
                    } catch (Throwable ignored) {
                    }
                    return chain.proceed();
                }
            });
            debugMark("hdr-alpha-control-ok");
            sink.log(Log.INFO, TAG, "header alpha control installed");
        } catch (Throwable t) {
            debugMark("hdr-alpha-control-fail");
            sink.log(Log.WARN, TAG, "header alpha control skip: " + t);
        }
    }

    /** 当前调用栈里是否有 QSCenterWindowView.instantCollapsed。 */
    private static boolean isFromInstantCollapsed() {
        for (StackTraceElement e : Thread.currentThread().getStackTrace()) {
            String c = e.getClassName();
            if (c.endsWith("QSCenterWindowView") && "instantCollapsed".equals(e.getMethodName())) {
                return true;
            }
            if (c.endsWith("VivoSuperQSHeader") || c.endsWith("QSCenterWindowView")) continue;
            if (c.startsWith("com.android.originchanger")) continue;
            if (c.startsWith("java.lang.Thread")) continue;
        }
        return false;
    }

    private static void installAlphaTrace(final XposedInterface xposed,
                                          final CcBigCardCorner.LogSink sink) {
        try {
            java.lang.reflect.Method m = android.view.View.class
                    .getDeclaredMethod("setAlpha", float.class);
            m.setAccessible(true);
            xposed.hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    try {
                        Object self = chain.getThisObject();
                        if (self instanceof android.view.View) {
                            android.view.View v = (android.view.View) self;
                            int vid = v.getId();
                            String n = (vid != android.view.View.NO_ID) ? alphaTraceName(v, vid) : null;
                            if (n != null) {
                                float a = (Float) chain.getArg(0);
                                StringBuilder sb = new StringBuilder();
                                sb.append(n).append(" alpha=").append(a)
                                  .append(" t=").append(android.os.SystemClock.uptimeMillis())
                                  .append('\n');
                                StackTraceElement[] st = Thread.currentThread().getStackTrace();
                                int cnt = 0;
                                for (StackTraceElement e : st) {
                                    String c = e.getClassName();
                                    if (c.startsWith("java.lang.Thread")) continue;
                                    if (c.startsWith("com.android.originchanger")) continue;
                                    sb.append("    ").append(c).append('.').append(e.getMethodName())
                                      .append(':').append(e.getLineNumber()).append('\n');
                                    if (++cnt >= 14) break;
                                }
                                appendAlphaTrace(sb.toString());
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                    return chain.proceed();
                }
            });
            debugMark("alpha-trace-installed");
            sink.log(Log.INFO, TAG, "alpha trace installed");
        } catch (Throwable t) {
            debugMark("alpha-trace-fail");
            sink.log(Log.WARN, TAG, "alpha trace skip: " + t);
        }
    }

    /** 资源 id → 名字的缓存：View.setAlpha 是全局热路径，不能每次调用都 getResourceName。 */
    private static final java.util.HashMap<Integer, String> sAlphaIdNames = new java.util.HashMap<>();

    /** 返回命中 id 的名字（vivo_icon_setting / vivo_icon_edit），否则 null。 */
    private static String alphaTraceName(android.view.View v, int id) {
        String n;
        synchronized (sAlphaIdNames) {
            n = sAlphaIdNames.get(id);
        }
        if (n == null) {
            try {
                String r = v.getResources().getResourceName(id);
                int s = r != null ? r.indexOf('/') : -1;
                n = s >= 0 ? r.substring(s + 1) : "";
            } catch (Throwable ignored) {
                n = "";
            }
            synchronized (sAlphaIdNames) {
                if (sAlphaIdNames.size() < 256) sAlphaIdNames.put(id, n);
            }
        }
        return ("vivo_icon_setting".equals(n) || "vivo_icon_edit".equals(n)) ? n : null;
    }

    private static int sAlphaTraceCount;

    private static synchronized void appendAlphaTrace(String s) {
        if (sAlphaTraceCount > 200) return;   // 上限，防刷盘
        sAlphaTraceCount++;
        try {
            java.io.FileOutputStream out = new java.io.FileOutputStream(
                    "/sdcard/alpha_trace.txt", true);
            try {
                out.write(s.getBytes("UTF-8"));
                out.write("---\n".getBytes("UTF-8"));
            } finally {
                out.close();
            }
        } catch (Throwable ignored) {
        }
    }

    private static void installLongPressProbe(final XposedInterface xposed,
                                              final CcBigCardCorner.LogSink sink) {
        try {
            Class<?> v = android.view.View.class;
            java.lang.reflect.Method m = v.getDeclaredMethod(
                    "setOnLongClickListener", android.view.View.OnLongClickListener.class);
            fw = field(android.view.ViewGroup.class, "mChildren");
            debugMark("lp-probe-fields-" + (fw != null));
            xposed.hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    try {
                        return chain.proceed();
                    } finally {
                        try {
                            Object v = chain.getThisObject();
                            if (v instanceof android.view.View) {
                                armLongPressWatch((android.view.View) v, chain.getArg(0), sink);
                            }
                        } catch (Throwable t) {
                            Safety.fail("lp-probe", t);
                        }
                    }
                }
            });
            sink.log(Log.INFO, TAG, "longpress probe installed");
            debugMark("lp-probe-installed");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "longpress probe skip: " + t);
        }
    }

    private static java.lang.reflect.Field fw;   // ViewGroup.mChildren

    private static final java.util.Set<Object> sArmed =
            java.util.Collections.newSetFromMap(
                    java.util.Collections.synchronizedMap(
                            new java.util.WeakHashMap<Object, Boolean>()));

    /** 给「带自定义长按监听、且属于连接卡」的 View 包一层记录。 */
    private static void armLongPressWatch(final android.view.View v, Object listener,
                                          final CcBigCardCorner.LogSink sink) {
        if (listener == null) {
            // 实际走的是「View 自己实现 onLongClickListener()」这条路
            // （2026-12-06 实证：长按不会调用 setOnLongClickListener）。
            armLongPressWatch(v, Boolean.TRUE, sink);
            return;
        }
        if (!sArmed.add(v)) return;
        String self = v.getClass().getName();
        debugMark("lp-candidate-" + self.substring(self.lastIndexOf('.') + 1)
                + "-" + (listener.getClass() == Boolean.class ? "override" : "listener"));
        if (!(self.contains("SuperQSConnectGroup") || self.contains("Wifi")
                || self.contains("Bluetooth") || self.contains("Offline")
                || self.contains("Cellular") || self.contains("Airplane"))) {
            return;
        }
        final android.view.View.OnLongClickListener orig =
                (listener.getClass() == Boolean.class) ? null
                        : (android.view.View.OnLongClickListener) listener;
        v.setOnLongClickListener(new android.view.View.OnLongClickListener() {
            public boolean onLongClick(final android.view.View view) {
                debugMark("lp-before-" + safeName(view));
                // 记录「长按之前」窗口里已有的 View
                final java.util.Set<Object> before = new java.util.HashSet<>();
                collectWindowViews(before);
                final boolean[] result = new boolean[1];
                try {
                    // 没有 setOnLongClickListener 时，原实现是 View 子类自己
                    // 重写的 onLongClickListener()。该方法不在 SDK 里（hidden），
                    // 只能按约定名反射到具体子类上再调。
                    result[0] = (orig != null) ? orig.onLongClick(view)
                            : callOnLongClick(view);
                } catch (Throwable t) {
                    debugMark("lp-orig-throw-" + t.getClass().getSimpleName());
                }
                view.postDelayed(new Runnable() {
                    public void run() {
                        try {
                            java.util.Set<Object> after = new java.util.HashSet<>();
                            collectWindowViews(after);
                            after.removeAll(before);
                            StringBuilder sb = new StringBuilder();
                            sb.append("longPressedView=").append(view.getClass().getName())
                              .append(" result=").append(result[0])
                              .append(" newViewCount=").append(after.size())
                              .append('\n');
                            int i = 0;
                            for (Object o : after) {
                                if (++i > 40) break;
                                sb.append("  + ").append(describeDeep(o)).append('\n');
                            }
                            writeProbe(sb.toString(), sink);
                        } catch (Throwable t) {
                            Safety.fail("lp-probe-after", t);
                        }
                    }
                }, 350L);
                return result[0];
            }
        });
        debugMark("lp-armed");
    }

    /** 走 hidden API：View.onLongClickListener()（无参、返回 boolean）。 */
    private static boolean callOnLongClick(android.view.View v) {
        for (Class<?> c = v.getClass(); c != null; c = c.getSuperclass()) {
            try {
                java.lang.reflect.Method m = c.getDeclaredMethod("onLongClickListener");
                m.setAccessible(true);
                Object r = m.invoke(v);
                return Boolean.TRUE.equals(r);
            } catch (java.lang.NoSuchMethodException ignored) {
                // 继续往父类找
            } catch (Throwable t) {
                debugMark("lp-hidden-call-fail-" + t.getClass().getSimpleName());
                return false;
            }
        }
        return false;
    }

    private static String safeName(android.view.View v) {        int id = v.getId();
        if (id == 0) return v.getClass().getSimpleName();
        try {
            return v.getResources().getResourceName(id);
        } catch (Throwable t) {
            return v.getClass().getSimpleName();
        }
    }

    /** 遍历所有 ActivityThread 里的 WindowManagerGlobal.mViews，收集其中全部 View。 */
    private static void collectWindowViews(java.util.Set<Object> out) {
        try {
            Class<?> wmg = Class.forName("android.view.WindowManagerGlobal");
            java.lang.reflect.Field inst = wmg.getDeclaredField("sDefaultWindowManager");
            inst.setAccessible(true);
            Object global = inst.get(null);
            java.lang.reflect.Field fm = wmg.getDeclaredField("mViews");
            fm.setAccessible(true);
            Object views = fm.get(global);
            if (views instanceof java.util.List) {
                for (Object root : (java.util.List<?>) views) {
                    collectView(root, out, 0);
                }
            }
        } catch (Throwable t) {
            debugMark("collect-fail-" + t.getClass().getSimpleName());
        }
    }

    private static void collectView(Object o, java.util.Set<Object> out, int depth) {
        if (!(o instanceof android.view.View) || depth > 60) return;
        out.add(o);
        if (o instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) o;
            for (int i = 0; i < g.getChildCount(); i++) {
                collectView(g.getChildAt(i), out, depth + 1);
            }
            // 有些系统自绘容器把 View 藏在 mChildren 里、却不一定用 addView
            if (fw != null) {
                try {
                    Object kids = fw.get(g);
                    if (kids instanceof Object[]) {
                        for (Object k : (Object[]) kids) {
                            if (k != null && k != o) collectView(k, out, depth + 1);
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** 描述一个新冒出来的 View：类名 / id / 尺寸 / 文字 / 子 View 简表。 */
    private static String describeDeep(Object o) {
        if (!(o instanceof android.view.View)) {
            return String.valueOf(o);
        }
        android.view.View v = (android.view.View) o;
        StringBuilder sb = new StringBuilder();
        sb.append(v.getClass().getName());
        int id = v.getId();
        if (id != 0) {
            try {
                sb.append(" id=").append(v.getResources().getResourceName(id));
            } catch (Throwable ignored) {
            }
        }
        sb.append(" w=").append(v.getWidth()).append(" h=").append(v.getHeight())
          .append(" vis=").append(v.getVisibility());
        if (v instanceof android.widget.TextView) {
            CharSequence t = ((android.widget.TextView) v).getText();
            if (t != null && t.length() > 0) {
                sb.append(" text=\"").append(t.toString().replace('\n', ' ')).append('"');
            }
        }
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            sb.append(" kids=").append(g.getChildCount()).append('{');
            for (int i = 0; i < g.getChildCount() && i < 12; i++) {
                android.view.View c = g.getChildAt(i);
                if (i > 0) sb.append(", ");
                sb.append(c.getClass().getSimpleName());
                if (c instanceof android.widget.TextView) {
                    CharSequence t = ((android.widget.TextView) c).getText();
                    if (t != null && t.length() > 0) sb.append(":\"").append(t).append('"');
                }
            }
            sb.append('}');
        }
        return sb.toString();
    }

    private static void writeProbe(String content, CcBigCardCorner.LogSink sink) {
        writeFile("/sdcard/longpress.probe.txt", content);   // sdcard 更好拉取
        try {
            String dir = "/data/user_de/0/com.android.systemui/originchanger";
            new java.io.File(dir).mkdirs();
            java.io.FileWriter fw2 = new java.io.FileWriter(dir + "/longpress.probe.txt", false);
            fw2.write(content);
            fw2.close();
            sink.log(Log.INFO, TAG, "longpress probe written, len=" + content.length());
            debugMark("lp-probe-written");
        } catch (Throwable t) {
            debugMark("lp-probe-write-fail");
        }
    }

    /**
     * 在右下格里画 4 个小图标（iOS 连接卡 / HC miniCluster 样式）。
     *
     * 三件事：
     *   1. 把 br_container 自己的子 View（飞行模式那格）设成 INVISIBLE ——
     *      否则它的图标和半透明圆底会从 4 个小圆之间透出来（2026-12-06 实证）。
     *      INVISIBLE 不参与绘制但**仍然参与布局**，所以不会挤动任何坐标。
     *   2. 把 4 个小圆**直接画成本格的背景**：br.setBackground(new CcMiniCluster())。
     *      之前不敢这么干，是因为飞行格会画自己的不透明圆把背景盖住；现在格内容
     *      已隐藏，没人盖它了。而且走背景这条路，位置和尺寸由宿主决定，几何上
     *      不可能偏 —— 不用兄弟 View，就彻底避开了 1×1、重测没跑、越校越远的
     *      所有坑。
     *   3. 挂 refreshLabel(QSTile$State) hook，从 State.value 读真实开关态。
     *
     * 背景与子 View 隐藏都由 hideCellContent 里的 layout listener 复查兜底，
     * vivo 刷新重建也打不回来。
     */
    private static void installMiniCluster(android.view.ViewGroup br,
                                           Object groupView,
                                           final CcBigCardCorner.LogSink sink) {
        try {
            // ⚠ 2026-12-08：改成按 br 实例判断，而不是一次性全局标志。
            //   原来 sMiniApplied=true 后，vivo 重建视图树产生的**新 br**
            //   不会被挂上 sMini，概览区就消失了。
            if (sMiniApplied && br.getBackground() == sMini) return;
            sMiniApplied = true;
            sBgCellForDebug = br;   // 调试用：记录 br_container 引用
            if (sPendingDebugRx && !sDebugRxDone) {
                installDebugReceiver(br.getContext());
            }
            if (sMini == null) sMini = new CcMiniCluster();
            // 注入 Context，供 CcMiniCluster 加载模块的矢量图标资源
            CcMiniCluster.sCtxForRes = br.getContext();
            hideCellContent(br, sMini);
            // ⚠ 先让 MiniHub 把真实状态同步进来，再应用原生状态
            //   （2026-12-08：修复概览区「过一会儿才显示正确图标」的时序问题）
            try {
                android.content.Context c = br.getContext();
                MiniHub.ensureLoaded(c);
                MiniHub.syncRealStates(c);
            } catch (Throwable ignored) {
            }
            applyStatesFromGroup(groupView, sink);
            // 状态同步完，立即重绘一次
            try {
                sMini.invalidateSelf();
            } catch (Throwable ignored) {
            }
            try {
                // ⚠ 必须用连接组 View 的 ClassLoader（插件 loader）。
                //   br 是 android.widget.FrameLayout，它的 loader 是 boot，
                //   拿不到插件类 —— 上一版就是这么失败的（state-hook-no-class）。
                ClassLoader cl = groupView.getClass().getClassLoader();
                Class<?> itemCls = Class.forName(
                        "com.vivo.systemuiplugin.systemui.qs.tileimpl.os7.VivoSuperQSGroupItemTileViewImpl",
                        false, cl);
                installStateHook(sXposedRef, itemCls, sink);
            } catch (Throwable t) {
                debugMark("state-hook-no-class");
            }
            // ── 关键：br 上挂长按，弹出二级菜单（MiniHub）
            //   ⚠ 必须把 br 设成 clickable，否则长按事件收不到
            //     （AGENTS.md 第五条坑：不要往 brContainer 加 View，
            //      要把 brContainer 自己设成 clickable）。
            br.setClickable(true);
            br.setLongClickable(true);
            br.setOnLongClickListener(new android.view.View.OnLongClickListener() {
                public boolean onLongClick(android.view.View v) {
                    // ══════════════════════════════════════════════════
                    // ⚠ 2026-12-08 紧急停用
                    // ══════════════════════════════════════════════════
                    //  二级菜单接入 VivoQSDetail.mContent 后，内容不是
                    //  VivoQsTransitionLayout，导致 closeQsDetail 强转崩溃：
                    //    ClassCastException: FrameLayout cannot be cast to
                    //    VivoQsTransitionLayout at VivoQSDetail.closeQsDetail
                    //  表现为长按后整屏卡死/重启。
                    //
                    //  在做出「继承 VivoQsTransitionLayout 的完整原生子类」
                    //  之前，先返回 false 让系统走它自己的长按逻辑，
                    //  保证手机可以正常使用。
                    //
                    //  恢复开关：见 MINIHUB_LONGPRESS_ENABLED
                    // ══════════════════════════════════════════════════
                    if (!MINIHUB_LONGPRESS_ENABLED) {
                        debugMark("minihub-disabled");
                        return false;
                    }
                    // ══════════════════════════════════════════════════
                    // ⚠ 2026-12-08 修「长按卡死」
                    // ══════════════════════════════════════════════════
                    //  上一版在这里**同步**跑完 tryOpenNativeDetail：
                    //    Class.forName ×N → createTile ×7 → createTileRecord ×7
                    //    （后者内部 inflate View + tile.init + refreshAllState）
                    //  全在主线程串行，直接卡死 UI。
                    //
                    //  现在：长按回调只做「立即返回 + 后台准备 + 主线程挂载」，
                    //  并在关键步骤做异常隔离，任何一个失败都不阻塞。
                    // ══════════════════════════════════════════════════
                    final android.view.View host = v;
                    try {
                        if (sPluginClForHub == null) {
                            sPluginClForHub = groupView.getClass().getClassLoader();
                            debugMark("minihub-pcl-captured");
                        }
                        MiniHub.ensureLoaded(host.getContext());
                        // ══════════════════════════════════════════
                        // 2026-12-08 v2：自建覆盖层 + 系统磁贴
                        // ══════════════════════════════════════════
                        // 不再塞进 VivoQSDetail（那会被 closeQsDetail
                        // 强转崩溃）。这里自己挂窗口，里面放系统磁贴。
                        // ══════════════════════════════════════════
                        if (HubOverlay.isShowing()) {
                            HubOverlay.hide();
                            debugMark("huboverlay-toggle-off");
                        } else {
                            final ClassLoader pcl = sPluginClForHub;
                            final android.view.View ctxv = host;
                            new Thread(new Runnable() {
                                public void run() {
                                    // 后台预建 tile（不创建 View）
                                    NativeTiles.prewarm(pcl);
                                    ctxv.post(new Runnable() {
                                        public void run() {
                                            boolean ok = HubOverlay.show(
                                                    ctxv.getContext(), pcl, ctxv);
                                            debugMark(ok ? "huboverlay-open-ok"
                                                         : "huboverlay-open-fail");
                                        }
                                    });
                                }
                            }, "hub-build").start();
                        }
                    } catch (Throwable t) {
                        debugMark("minihub-launch-fail");
                        return true;
                    }

                    // ══════════════════════════════════════════════════
                    // ⚠ 线程模型（2026-12-08）
                    // ══════════════════════════════════════════════════
                    //  Android View 只能在主线程创建 —— 所以创建必须回主线程。
                    //  但「卡死」的根因是**一次同步做完 7 个 tile 的全部工作**。
                    //
                    //  解法：后台线程先做类加载预热（Class.forName 很慢，
                    //  且是纯 CPU，不碰 View），完成后再 post 主线程做
                    //  createTile/createTileRecord。这样主线程上只剩真正
                    //  必需的建 View 工作，且类已经加载好了，不会卡住。
                    // ══════════════════════════════════════════════════
                    MiniHub.prewarmMiniHubClasses();
                    try {
                        new Thread(new Runnable() {
                            public void run() {
                                // 只有类加载预热，不创建任何 View
                                NativeTiles.prewarm(sPluginClForHub);
                                host.post(new Runnable() {
                                    public void run() {
                                        // ══════════════════════════════════
                                        // 2026-12-08 v3：直接走 HubOverlay
                                        // ══════════════════════════════════
                                        // 不再调 tryOpenNativeDetail ——
                                        // 它的 hideQsContainer 用反射遍历
                                        // 类字段，是 ANR 的真凶（已抓栈确认）：
                                        //   Class.getDeclaredField
                                        //   NativeDetail.hideQsContainer:378
                                        //   NativeDetail.show:299
                                        // ══════════════════════════════════
                                        boolean ok = false;
                                        try {
                                            ok = HubOverlay.show(
                                                    host.getContext(),
                                                    sPluginClForHub, host);
                                        } catch (Throwable t) {
                                            debugMark("huboverlay-exc");
                                        }
                                        if (ok) {
                                            debugMark("huboverlay-ok");
                                        } else {
                                            debugMark("huboverlay-fallback");
                                        }
                                        if (ok) return;
                                        try {
                                            android.view.View root = host.getRootView();
                                            if (root == null) root = host;
                                            MiniHub.setQsRoot(root);
                                            MiniHub.openFrom(host, root, host.getContext());
                                        } catch (Throwable t) {
                                            debugMark("minihub-fallback-fail");
                                        }
                                    }
                                });
                            }
                        }, "minihub-warm").start();
                    } catch (Throwable t) {
                        debugMark("minihub-thread-fail");
                    }
                    return true;      // 吃掉事件，不让系统去处理飞行模式长按
                }
            });
            debugMark("minihub-longpress-armed");

            // 一次性探测 vivo 的详情对话框 API。
            // ⚠ ClassLoader 必须用 groupView 的（插件 loader）；
            //   br 是 FrameLayout，loader 是 boot，拿不到插件类
            //   （AGENTS.md：state-hook-no-class 同源问题）。
            try {
                ClassLoader pcl = groupView.getClass().getClassLoader();
                sPluginClForHub = pcl;
                MiniHub.probeDetailApi(pcl);
                // ⚠ 此时插件 CL 才可用，在这里安装 vivo 互传 hook
                //   （installHooks 阶段拿不到插件 CL，会 ClassNotFoundException）
                // ⚠⚠ 2026-12-08 紧急禁用：
                //   hook 系统 VivoShareController 后调用 toggleVivoShare()
                //   会导致**整机软重启**（用户实测：一点互传就重启）。
                //   永久禁用这个 hook，互传恢复成「切换无效」的安全状态。
                //   不要重新启用，除非彻底搞清崩溃根因。
                // if (sXposedForHook != null) { VivoShareHook.install(...); }
            } catch (Throwable ignored) {
            }

            sink.log(Log.INFO, TAG, "mini cluster applied to " + br.getWidth()
                    + "x" + br.getHeight());
            debugMark("mini-applied");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "installMiniCluster: " + t);
            debugMark("mini-fail");
        }
    }

    private static CcMiniCluster sMini;

    // ══════════════════════════════════════════════════════════════
    // 原生详情容器（2026-12-08）—— 原生级二级菜单
    // ══════════════════════════════════════════════════════════════
    //  把内容交给 vivo 自己的 VivoQSDetail：
    //    VivoQSDetail.handleShowingDetail(adapter, from, colors..., tileView)
    //  系统负责 mContent.addView + animateMergedPanel + animateIn。
    //
    //  返回 true 表示已交给系统容器；false 让调用方回退到旧实现。
    // ══════════════════════════════════════════════════════════════
    /** 上次打开时间，用于重入保护。 */
    private static long sLastOpenAt;

    /** 系统 dimen 是否已探测过（只跑一次）。 */
    private static boolean sResProbed;

    /**
     * 二级菜单长按开关（2026-12-08）。
     *
     * false = 长按交还系统（当前状态）。
     *        原因：VivoQSDetail 方案存在 closeQsDetail 强转崩溃，
     *        在做出原生 VivoQsTransitionLayout 子类之前不能开。
     *
     * true  = 走原生详情容器（实验，会导致卡死/重启，勿开）。
     */
    static final boolean MINIHUB_LONGPRESS_ENABLED = true;

    /**
     * 打开原生详情页。
     *
     * 返回 true 表示「已处理」（无论成功或限流），调用方不应回退；
     * 返回 false 表示环境不具备（拿不到 ClassLoader / 内容构建失败），
     * 调用方可以回退到旧实现。
     */
    static boolean tryOpenNativeDetail(final android.view.View from) {
        try {
            final android.content.Context ctx = from.getContext();
            if (ctx == null) return false;

            // 重入保护：连按长按会叠加多个实例
            long now = android.os.SystemClock.uptimeMillis();
            if (now - sLastOpenAt < 400L) {
                debugMark("native-throttled");
                return true;
            }
            sLastOpenAt = now;

            // 上次的磁贴若还留着，先销毁
            try {
                NativeTiles.destroyAll();
            } catch (Throwable ignored) {
            }

            // 一次性探测系统 dimen（只读，写 /sdcard/qs_dimen.txt）
            if (!sResProbed) {
                sResProbed = true;
                try {
                    QsResProbe.dump(ctx);
                } catch (Throwable ignored) {
                }
            }

            // 插件 ClassLoader（br 的 loader 是 boot，拿不到 vivo 类）
            ClassLoader pcl = sPluginClForHub;
            if (pcl == null && from.getClass().getClassLoader() != null
                    && canLoadForHub(from.getClass().getClassLoader())) {
                pcl = from.getClass().getClassLoader();
            }
            if (pcl == null) {
                debugMark("native-no-pcl");
                return false;
            }

            // 守卫：防止系统 closeQsDetail 强转崩溃（返回键路径）
            try {
                if (sXposedForHook != null) {
                    DetailGuard.install(sXposedForHook, pcl);
                }
            } catch (Throwable ignored) {
            }

            // ══════════════════════════════════════════════════════
            // 用 vivo 自己的 IFakeDetailLayout 做容器（2026-12-08）
            // ══════════════════════════════════════════════════════
            //  系统 closeQsDetail 会强转 (VivoQsTransitionLayout)，
            //  普通 FrameLayout 直接 ClassCastException 崩溃。
            //  Fake*DetailLayout 是 BaseDetailLayout 的具体子类，
            //  既满足强转、又带 IFakeDetailLayout 的专门关闭分支。
            // ══════════════════════════════════════════════════════
            Object detailLayout = NativeDetailLayout.create(pcl, ctx, null);
            android.view.View content;
            if (detailLayout instanceof android.view.View) {
                // 我们的磁贴塞进原生布局的内容区
                android.view.View tiles = NativeDetailContent.build(ctx, null, pcl);
                if (tiles != null) {
                    NativeDetailLayout.attach(detailLayout, tiles);
                }
                content = (android.view.View) detailLayout;
                debugMark("native-using-fake-layout");
            } else {
                // 原生布局造不出来 → 不再冒险（会崩溃），直接失败
                debugMark("native-no-fake-layout");
                return false;
            }

            NativeDetail.setSink(new NativeDetail.LogSink() {
                public void log(int priority, String tag, String msg) {
                    // 落盘诊断
                }
            });

            return NativeDetail.show(
                    pcl, ctx, content, from,
                    0xFF0A84FF,          // tileColor
                    0xFF3A3A3C,          // inactiveColor
                    0xFF0A84FF,          // iconBgColor
                    true,                // isActive
                    null);               // tileView（可空）
        } catch (Throwable t) {
            debugMark("native-err-" + t.getClass().getSimpleName());
            return false;
        }
    }


    private static boolean canLoadForHub(ClassLoader cl) {
        try {
            Class.forName("com.vivo.systemuiplugin.systemui.vivoqscenter.VivoQSCenter",
                    false, cl);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    // ══════════════════════════════════════════════════════════════
    // 调试入口（2026-12-08）：远程触发二级菜单
    // ══════════════════════════════════════════════════════════════
    //  adb 的 input swipe 合成事件不满足长按判定（minTime 门限），
    //  无法触发 br_container 的 onLongClickListener。
    //  这里用 SystemUI 进程内的 receiver 直接调 openFrom。
    // ══════════════════════════════════════════════════════════════
    static void debugOpenHub() {
        // ⚠ 与 MINIHUB_LONGPRESS_ENABLED 联动：长按停用期间，
        //   广播入口也不许开，否则一样会触发 closeQsDetail 崩溃。
        if (!MINIHUB_LONGPRESS_ENABLED) {
            debugMark("dbgopen-disabled");
            return;
        }
        try {
            android.view.View host = sBgCellForDebug;
            if (host == null) {
                debugMark("dbgopen-no-host");
                return;
            }
            // 2026-12-08：和长按走同一条路 —— 优先原生容器
            MiniHub.ensureLoaded(host.getContext());
            if (tryOpenNativeDetail(host)) {
                debugMark("dbgopen-native-ok");
                return;
            }
            debugMark("dbgopen-native-fallback");
            android.view.View root = host.getRootView();
            if (root == null) root = host;
            debugMark("dbgopen-" + root.getWidth() + "x" + root.getHeight());
            MiniHub.ensureLoaded(host.getContext());
            MiniHub.setQsRoot(root);
            MiniHub.openFrom(host, root, host.getContext());
            debugMark("dbgopen-ok");
        } catch (Throwable t) {
            debugMark("dbgopen-fail-" + t.getClass().getSimpleName());
        }
    }

    /** 远程触发二级菜单用的 host 引用（installMiniCluster 时记录） */
    static android.view.View sBgCellForDebug;

    /** 调试广播是否需要延迟注册（currentApplication 为 null 时置位） */
    static boolean sPendingDebugRx;

    /** 调试广播是否已注册 */
    private static boolean sDebugRxDone;

    /**
     * 注册调试广播接收器（用给定的 Context）。
     * 收到 com.android.originchanger.DEBUG 且 extra cmd=open/close/glassprobe 时执行。
     */
    static void installDebugReceiver(android.content.Context c) {
        if (sDebugRxDone || c == null) return;
        sDebugRxDone = true;
        try {
            final android.content.BroadcastReceiver rx =
                    new android.content.BroadcastReceiver() {
                        @Override
                        public void onReceive(final android.content.Context cx,
                                              final android.content.Intent i) {
                            // ══════════════════════════════════════════
                            // ⚠ 2026-12-08 修 ANR
                            // ══════════════════════════════════════════
                            //  onReceive 跑在主线程，超时判定是 60 秒。
                            //  之前直接同步调 debugOpenHub() → 建 7 个
                            //  系统磁贴 → 主线程活活被占住，
                            //  系统直接判 ANR：
                            //    "Broadcast of Intent act=com.android.originchanger.DEBUG
                            //     cmp=...CcGroupExpand$11 Timeout: 60091"
                            //
                            //  现在：广播只负责「投递」，真正的打开动作
                            //        post 到主线程队列，onReceive 立即返回。
                            // ══════════════════════════════════════════
                            try {
                                final String cmd = i.getStringExtra("cmd");
                                debugMark("dbg-rx-" + cmd);
                                new android.os.Handler(
                                        android.os.Looper.getMainLooper()).post(
                                        new Runnable() {
                                            public void run() {
                                                try {
                                                    if ("open".equals(cmd)) {
                                                        debugOpenHub();
                                                    } else if ("close".equals(cmd)) {
                                                        MiniHub.close();
                                                    } else if ("glassprobe".equals(cmd)) {
                                                        MiniHub.probeGlassApi();
                                                    }
                                                } catch (Throwable t) {
                                                    debugMark("dbg-rx-fail-"
                                                            + t.getClass().getSimpleName());
                                                }
                                            }
                                        });
                            } catch (Throwable t) {
                                debugMark("dbg-rx-fail-" + t.getClass().getSimpleName());
                            }
                        }
                    };
            android.content.IntentFilter f = new android.content.IntentFilter(
                    "com.android.originchanger.DEBUG");
            c.registerReceiver(rx, f, android.content.Context.RECEIVER_EXPORTED);
            debugMark("dbg-rx-registered");
        } catch (Throwable t) {
            debugMark("dbg-rx-regfail-" + t.getClass().getSimpleName());
        }
    }

    /** 让概览区立即重绘（MiniHub 同步完真实状态后调用）。 */
    static void refreshMiniCluster() {
        try {
            if (sMini != null) sMini.invalidateSelf();
        } catch (Throwable ignored) {
        }
    }
    /** 插件 ClassLoader（长按打开 MiniHub 时要用）。 */
    private static ClassLoader sPluginClForHub;

    /** 供 MiniHub 取插件 ClassLoader。 */
    /** 保存 XposedInterface，供插件 CL 就绪后安装 hook 用 */
    static io.github.libxposed.api.XposedInterface sXposedForHook;

    static ClassLoader pluginClassLoaderForHub() {
        return sPluginClForHub;
    }
    private static boolean sMiniApplied;

    /**
     * 隐藏 br_container 里的飞行模式那格，并把 4 个小圆画成本格背景。
     *
     * 子 View 设 INVISIBLE（保留布局、只是不画），背景设为自绘 mini cluster。
     * 每次 layout 都复查：vivo 刷新时可能重建子 View 或重设背景，这里一律打回。
     */
    private static void hideCellContent(final android.view.ViewGroup br,
                                        final CcMiniCluster cluster) {
        try {
            for (int i = 0; i < br.getChildCount(); i++) {
                br.getChildAt(i).setVisibility(View.INVISIBLE);
            }
            if (br.getBackground() != cluster) {
                br.setBackground(cluster);
            }
            debugMark("mini-cell-hidden-" + br.getChildCount());
            // 之后每次布局都复查一次（刷新会重建/重置可见性或背景）
            br.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
                public void onLayoutChange(View v, int l, int t, int r, int b,
                                           int ol, int ot, int or, int ob) {
                    for (int i = 0; i < br.getChildCount(); i++) {
                        android.view.View c = br.getChildAt(i);
                        if (c.getVisibility() == View.VISIBLE) {
                            c.setVisibility(View.INVISIBLE);
                            debugMark("mini-cell-rehidden");
                        }
                    }
                    if (br.getBackground() != cluster) {
                        br.setBackground(cluster);
                        debugMark("mini-bg-reapplied");
                    }
                }
            });
        } catch (Throwable t) {
            debugMark("mini-hide-fail");
        }
    }

    /**
     * 从连接组里找出 wifi / bluetooth / cellular / hotspot 子磁贴，
     * 读出真实开关态并映射到 4 个小圆上。
     *
     * ⚠ 不要用 isActivated()：2026-12-06 实证，wifi / 蓝牙明明是开的，
     *   四个 tile view 的 activated 全是 false。真正可靠的状态在
     *   `refreshLabel(QSTile$State)` 的 State.value 字段里，所以这里
     *   两件事一起做：先按 contentDescription 兜一个初值，再挂
     *   refreshLabel hook，等 vivo 下一次刷新时校正。
     */
    private static void applyStatesFromGroup(Object groupView,
                                             CcBigCardCorner.LogSink sink) {
        if (!(groupView instanceof android.view.View)) return;
        StringBuilder sb = new StringBuilder("groupTiles:\n");
        java.util.Map<String, android.view.View> byTag = new java.util.HashMap<>();
        collectByTag((android.view.View) groupView, byTag, 0);

        for (java.util.Map.Entry<String, android.view.View> e : byTag.entrySet()) {
            android.view.View v = e.getValue();
            String cd = v.getContentDescription() == null
                    ? "" : v.getContentDescription().toString();
            sb.append("  tag=").append(e.getKey())
              .append(" vis=").append(v.getVisibility())
              .append(" cd=").append(cd)
              .append('\n');
            Boolean st = guessOn(cd);
            if (st != null) setIfPresent(byTag, e.getKey(), st.booleanValue());
        }
        writeFile("/sdcard/mini_state.txt", sb.toString());
        debugMark("mini-state-" + byTag.size());
    }

    /** contentDescription 里带「关闭 / off」就是关，带「开启 / on」就是开。 */
    private static Boolean guessOn(String cd) {
        if (cd == null || cd.isEmpty()) return null;
        String s = cd.toLowerCase();
        if (cd.contains("关闭") || s.contains("off")) return Boolean.FALSE;
        if (cd.contains("开启") || cd.contains("已开") || s.contains("on")) return Boolean.TRUE;
        return null;
    }

    private static void setIfPresent(java.util.Map<String, android.view.View> byTag,
                                     String tag, boolean on) {
        CcMiniCluster.Slot slot = slotOf(tag);
        if (slot != null && sMini != null) sMini.setState(slot, on);
    }

    private static CcMiniCluster.Slot slotOf(String tag) {
        if (tag == null) return null;
        switch (tag) {
            case "wifi":        return CcMiniCluster.Slot.WIFI;
            case "bluetooth":   return CcMiniCluster.Slot.BLUETOOTH;
            case "cellular":
            case "data_switch": return CcMiniCluster.Slot.CELLULAR;
            case "hotspot":     return CcMiniCluster.Slot.HOTSPOT;
            default:            return null;
        }
    }

    /**
     * 挂 refreshLabel(QSTile$State) hook，从 State.value 读真实开关态。
     *
     * 为什么是这个方法：`VivoSuperQSGroupItemTileViewImpl` 没有
     * onStateChanged / refreshState（dexdump 实证，2026-12-06），
     * 唯一带 State 参数的方法就是 refreshLabel。
     */
    private static void installStateHook(final XposedInterface xposed,
                                         final Class<?> itemCls,
                                         final CcBigCardCorner.LogSink sink) {
        if (sStateHookInstalled) return;
        sStateHookInstalled = true;
        try {
            java.lang.reflect.Method target = null;
            for (java.lang.reflect.Method m : itemCls.getDeclaredMethods()) {
                if (!"refreshLabel".equals(m.getName()) || m.getParameterCount() != 1) continue;
                String p = m.getParameterTypes()[0].getName();
                if (p.endsWith("QSTile$State") || p.endsWith("QSTile.State")) {
                    target = m;
                    break;
                }
            }
            if (target == null) {
                debugMark("state-hook-no-method");
                return;
            }
                        // ⚠ 不要用 target.getParameterTypes()[0] 反射：它是编译期声明的参数类型
            //   （接口 QSTile$State），getSuperclass() 为 null，永远找不到 value 字段
            //   （state-hook-value-false，2026-12-06 实证）。必须用运行时实际类
            //   BooleanState（父类 AdapterState 里有 boolean value）。
            //   这里先按声明类型存一个"找得到就用"，hook 里再按运行时类重找。
            final java.lang.reflect.Field fValueDecl = fieldOf(
                    target.getParameterTypes()[0], "value");
            debugMark("state-hook-value-" + (fValueDecl != null));
            target.setAccessible(true);
            xposed.hook(target).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object r = chain.proceed();
                    try {
                        Object self = chain.getThisObject();
                        Object st = chain.getArg(0);
                        if (st == null) return r;
                        java.lang.reflect.Field fValue = fValueDecl;
                        if (fValue == null) {
                            // 运行时实际类（BooleanState/AdapterState）里找 value
                            fValue = fieldOf(st.getClass(), "value");
                            if (fValue == null) {
                                dumpStateFieldsOnce(st);
                                return r;
                            }
                        }
                        if (self instanceof android.view.View) {
                            Object tag = ((android.view.View) self).getTag();
                            if (tag instanceof String) {
                                Object val = fValue.get(st);
                                boolean on = Boolean.TRUE.equals(val);
                                CcMiniCluster.Slot slot = slotOf((String) tag);
                                if (slot != null && sMini != null) sMini.setState(slot, on);
                            }
                        }
                    } catch (Throwable t) {
                        Safety.fail("mini-state", t);
                    }
                    return r;
                }
            });
            debugMark("state-hook-installed");
            sink.log(Log.INFO, TAG, "state hook installed via refreshLabel");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "state hook skip: " + t);
            debugMark("state-hook-skip");
        }
    }

    private static boolean sStateHookInstalled;
    private static boolean sStateDumped;

    /**
     * 把 State 对象沿继承链的所有字段 dump 出来一次。
     *
     * 用途：`value` 字段不存在时（state-hook-value-false），先看清楚
     * 真正表示开关态的字段到底叫什么 —— 不靠猜，靠证据。
     */
    private static void dumpStateFieldsOnce(Object st) {
        if (sStateDumped) return;
        sStateDumped = true;
        try {
            StringBuilder sb = new StringBuilder();
            sb.append("state class=").append(st.getClass().getName()).append('\n');
            for (Class<?> c = st.getClass(); c != null; c = c.getSuperclass()) {
                sb.append("--- ").append(c.getName()).append(" ---\n");
                for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                    try {
                        f.setAccessible(true);
                        Object v = f.get(st);
                        sb.append("  ").append(f.getType().getSimpleName())
                          .append(' ').append(f.getName()).append(" = ").append(v)
                          .append('\n');
                    } catch (Throwable ignored) {
                        sb.append("  ").append(f.getName()).append(" = <err>\n");
                    }
                }
            }
            writeFile("/sdcard/mini_statedump.txt", sb.toString());
            debugMark("state-fields-dumped");
        } catch (Throwable t) {
            debugMark("state-dump-fail");
        }
    }

    private static java.lang.reflect.Field fieldOf(Class<?> cls, String name) {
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

    /** 按 tag 收集连接组内的子磁贴（tag 就是 spec，实证 offline 那格 tag=offline）。 */
    private static void collectByTag(android.view.View v,
                                     java.util.Map<String, android.view.View> out,
                                     int depth) {
        if (v == null || depth > 12) return;
        Object tag = v.getTag();
        if (tag instanceof String) {
            String s = (String) tag;
            if (("wifi".equals(s) || "bluetooth".equals(s) || "cellular".equals(s)
                    || "hotspot".equals(s) || "offline".equals(s) || "data_switch".equals(s))
                    && !out.containsKey(s)) {
                out.put(s, v);
            }
        }
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                collectByTag(g.getChildAt(i), out, depth + 1);
            }
        }
    }

    private static final android.util.SparseIntArray sDrawCount =
            new android.util.SparseIntArray();

    /** 对 br_container 及其子 View 挂 dispatchDraw 计数（不改返回值）。 */
    private static void installDrawProbe(final android.view.ViewGroup br,
                                         final CcBigCardCorner.LogSink sink) {
        if (sDrawProbeInstalled) return;
        sDrawProbeInstalled = true;
        try {
            final Class<?> vg = Class.forName("android.view.ViewGroup");
            java.lang.reflect.Method m = vg.getDeclaredMethod(
                    "dispatchDraw", android.graphics.Canvas.class);
            m.setAccessible(true);
            sXposedRef.hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    try {
                        Object self = chain.getThisObject();
                        if (self == br || chain.getThisObject().getClass()
                                .getName().contains("GroupItemTileView")) {
                            sDrawCount.put(System.identityHashCode(self),
                                    sDrawCount.get(System.identityHashCode(self)) + 1);
                            if (sDrawCount.get(System.identityHashCode(self)) == 30) {
                                writeDrawReport(br, self);
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                    return chain.proceed();
                }
            });
            sink.log(Log.INFO, TAG, "draw probe installed");
            debugMark("draw-probe-installed");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "draw probe skip: " + t);
            debugMark("draw-probe-skip");
        }
    }

    private static boolean sDrawProbeInstalled;
    private static XposedInterface sXposedRef;

    private static void writeDrawReport(android.view.ViewGroup br, Object self) {
        StringBuilder sb = new StringBuilder();
        sb.append("br=").append(br.getClass().getName())
          .append(" ").append(br.getWidth()).append("x").append(br.getHeight())
          .append(" draws=").append(sDrawCount.get(System.identityHashCode(br)))
          .append('\n');
        sb.append("brChildren=").append(br.getChildCount()).append('\n');
        for (int i = 0; i < br.getChildCount(); i++) {
            android.view.View c = br.getChildAt(i);
            sb.append("  child[").append(i).append("] ").append(c.getClass().getName())
              .append(" id=").append(Integer.toHexString(c.getId()))
              .append(" vis=").append(c.getVisibility())
              .append(" ").append(c.getWidth()).append("x").append(c.getHeight())
              .append(" draws=").append(sDrawCount.get(System.identityHashCode(c)))
              .append('\n');
            if (c instanceof android.view.ViewGroup) {
                android.view.ViewGroup g = (android.view.ViewGroup) c;
                sb.append("    children=").append(g.getChildCount()).append('\n');
                for (int j = 0; j < g.getChildCount(); j++) {
                    android.view.View cc = g.getChildAt(j);
                    sb.append("      ").append(cc.getClass().getName())
                      .append(" id=").append(Integer.toHexString(cc.getId()))
                      .append(" ").append(cc.getWidth()).append("x").append(cc.getHeight())
                      .append(" draws=").append(sDrawCount.get(System.identityHashCode(cc)))
                      .append('\n');
                }
            }
        }
        writeFile("/sdcard/drawprobe.txt", sb.toString());
        debugMark("draw-probe-written");
    }

    /**
     * 把 dump / 挂热区推迟到真正 layout 完成之后。
     *
     * onAttachedToWindow 的时机太早：那时连接组还没 inflate 完，br_container
     * 的子 View 数是 0、所有宽高都是 0（2026-12-06 实证）。
     * View.post 排在下一帧的消息队列里，那时 measure/layout 已经跑过。
     */
    private static void scheduleDump(final Object groupView,
                                     final java.lang.reflect.Field fBr,
                                     final CcBigCardCorner.LogSink sink) {
        if (!(groupView instanceof android.view.View)) return;
        ((android.view.View) groupView).post(new Runnable() {
            public void run() {
                try {
                    Object br = fBr.get(groupView);
                    if (!(br instanceof android.view.ViewGroup)) {
                        debugMark("post-no-br");
                        return;
                    }
                    android.view.ViewGroup g = (android.view.ViewGroup) br;
                    if (g.getChildCount() == 0 || g.getWidth() == 0) {
                        // 还没布好，再等一帧（只重试有限次）
                        debugMark("post-not-ready-" + g.getChildCount() + "x" + g.getWidth());
                    }
                    if (ENABLE_DIAG) {
                        dumpViewTree(g, sink);
                    }
                    if (ENABLE_TOP_BAR_PROBE && groupView instanceof android.view.View) {
                        QsTopBarProbe.probe((android.view.View) groupView);
                    }
                    if (ENABLE_TOP_BAR_STYLE && groupView instanceof android.view.View) {
                        QsTopBarStyler.apply((android.view.View) groupView);
                    }
                    if (ENABLE_MINI_CLUSTER) {
                        installMiniCluster(g, groupView, sink);
                    }
                    if (ENABLE_HOTZONE) {
                        attachHotzone(g, sink);
                    }
                } catch (Throwable t) {
                    Safety.fail("group-dump-post", t);
                }
            }
        });
        debugMark("post-scheduled");
    }

    // ══════════════════════════════════════════════════════════
    // 诊断：dump br_container 的子 View 树
    // ══════════════════════════════════════════════════════════

    private static final String OUT_VIEW_JSON = "/sdcard/originchanger_view.json";

    /** 同一份进程内只 dump 一次（onAttachedToWindow 会重复触发）。 */
    private static boolean sDumped;

    /**
     * 把 br_container（右下格）的子 View 树写进 /sdcard/originchanger_view.json。
     *
     * 为什么在这个时机：repo 的构造 hook 拿不到 View（repo 早于模块 install
     * 就构造好了，见 docs/交接-展开组合磁贴.md §4.3）。onAttachedToWindow
     * 是唯一能同时拿到连接组自身和 br_container 的确定时机。
     *
     * 字段全部是 View 的公开 API：类名 / 资源 id 名 / visibility / 左右上下 /
     * 宽高 / 内边距 / 与外层 br_container 的相对位置 / padding。
     */
    private static void dumpViewTree(android.view.ViewGroup br,
                                     CcBigCardCorner.LogSink sink) {
        if (sDumped) return;
        int[] loc = new int[2];
        br.getLocationOnScreen(loc);
        int brLeft = loc[0], brTop = loc[1];

        StringBuilder sb = new StringBuilder(4096);
        sb.append("{\n");
        sb.append("  \"density\": ").append(br.getResources().getDisplayMetrics().density)
          .append(",\n");
        sb.append("  \"br\": ").append(viewJson(br, brLeft, brTop)).append(",\n");
        sb.append("  \"brChildren\": [\n");
        int n = br.getChildCount();
        for (int i = 0; i < n; i++) {
            sb.append("    ").append(viewJson(br.getChildAt(i), brLeft, brTop));
            sb.append(i == n - 1 ? "\n" : ",\n");
        }
        sb.append("  ],\n");
        // 顺便把上层也带上：br_container 的父（bottom_layout）与祖父
        sb.append("  \"brParents\": [\n");
        java.util.List<String> parents = new java.util.ArrayList<>();
        android.view.ViewParent p = br.getParent();
        while (p instanceof android.view.View && parents.size() < 4) {
            parents.add(viewJson((android.view.View) p, brLeft, brTop));
            p = ((android.view.View) p).getParent();
        }
        for (int i = 0; i < parents.size(); i++) {
            sb.append("    ").append(parents.get(i));
            sb.append(i == parents.size() - 1 ? "\n" : ",\n");
        }
        sb.append("  ],\n");
        sb.append("  \"ts\": ").append(System.currentTimeMillis()).append("\n");
        sb.append("}\n");

        try {
            java.io.File f = new java.io.File(OUT_VIEW_JSON);
            f.delete();
            java.io.FileWriter fw = new java.io.FileWriter(f, false);
            fw.write(sb.toString());
            fw.close();
            sDumped = true;
            sink.log(Log.INFO, TAG, "view tree dumped -> " + OUT_VIEW_JSON);
            debugMark("view-dumped");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "dumpViewTree write fail: " + t);
            debugMark("view-dump-fail");
        }
    }

    /** 单个 View 的描述。dx/dy 为相对 br_container 左上角的坐标。 */
    private static String viewJson(android.view.View v, int originLeft, int originTop) {
        if (v == null) return "null";
        int[] loc = new int[2];
        v.getLocationOnScreen(loc);
        StringBuilder s = new StringBuilder(256);
        s.append("{\"cls\":\"").append(v.getClass().getName()).append('"');
        int id = v.getId();
        if (id != 0) {
            String name = null;
            try {
                name = v.getResources().getResourceName(id);
            } catch (Throwable ignored) {
            }
            s.append(",\"id\":\"0x").append(Integer.toHexString(id))
             .append("\",\"idName\":\"").append(name == null ? "?" : name).append('"');
        }
        s.append(",\"vis\":").append(v.getVisibility())
         .append(",\"dx\":").append(loc[0] - originLeft)
         .append(",\"dy\":").append(loc[1] - originTop)
         .append(",\"w\":").append(v.getWidth())
         .append(",\"h\":").append(v.getHeight())
         .append(",\"padL\":").append(v.getPaddingLeft())
         .append(",\"padT\":").append(v.getPaddingTop())
         .append(",\"padR\":").append(v.getPaddingRight())
         .append(",\"padB\":").append(v.getPaddingBottom())
         .append(",\"clickable\":").append(v.isClickable())
         .append(",\"longClickable\":").append(v.isLongClickable())
         .append(",\"tag\":\"").append(String.valueOf(v.getTag()).replace('"', '\''))
         .append('"');
        if (v instanceof android.widget.TextView) {
            CharSequence t = ((android.widget.TextView) v).getText();
            if (t != null && t.length() > 0) {
                s.append(",\"text\":\"").append(t.toString().replace('"', '\'')).append('"');
            }
        }
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            s.append(",\"childCount\":").append(g.getChildCount());
            // bg drawable 的类名，能看出这个格子的底是什么
            android.graphics.drawable.Drawable bg = v.getBackground();
            if (bg != null) {
                s.append(",\"bg\":\"").append(bg.getClass().getName()).append('"');
            }
        }
        s.append('}');
        return s.toString();
    }

    /**
     * 给 br_container（组合内右下格，当前是飞行模式）挂展开入口。
     *
     * **绝对不要往 br_container 里 addView** —— 那是 FrameLayout，
     * 加一个 MATCH_PARENT 的透明 View 会改变测量基准，
     * 把原本用 gravity/layout_* 定位的子 View（飞行模式）挤错位。
     * 正确做法：把 br_container 自己设成可点击。
     */
    private static void attachHotzone(android.view.ViewGroup br,
                                      final CcBigCardCorner.LogSink sink) {
        try {
            String tagKey = "originchanger.expand.hot";
            if (tagKey.equals(br.getTag())) return;   // 已挂过
            br.setTag(tagKey);

            br.setClickable(true);
            br.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    // ── 方案 B：浮层 ───────────────────────────
                    if (USE_OVERLAY_MODE) {
                        if (CcGroupOverlay.isShowing()) {
                            sink.log(Log.INFO, TAG, "overlay: dismiss");
                            CcGroupOverlay.dismiss(false);
                        } else {
                            java.util.List<String> specs = readConnectChildSpecs(sink);
                            sink.log(Log.INFO, TAG, "overlay: show " + specs);
                            CcGroupOverlay.show(br, specs, sink);
                        }
                        return;
                    }

                    // ── 方案 A：真正重排磁贴 ───────────────────
                    boolean grouped = isGrouped();
                    sink.log(Log.INFO, TAG, "hotzone clicked, grouped=" + grouped);
                    debugMark("clicked");
                    boolean ok = grouped ? expand(sink) : collapseToGroup(sink);
                    if (!ok) {
                        sink.log(Log.INFO, TAG, "hotzone: toggle unavailable");
                    }
                }
            });
            // 长按也给同一入口（用户要求点按和长按都能展开）
            br.setOnLongClickListener(new View.OnLongClickListener() {
                public boolean onLongClick(View v) {
                    v.performClick();
                    return true;
                }
            });
            sink.log(Log.INFO, TAG, "hotzone attached on br_container (no view added)");
            debugMark("hotzone-attached");
        } catch (Throwable t) {
            sink.log(Log.WARN, TAG, "attachHotzone: " + t);
        }
    }

    /** 取连接组内小磁贴的边长（像素）；失败则用 46dp 兜底。 */
    /**
     * 取连接组内小磁贴的边长（像素）。
     *
     * 0x7707200f = dimen vivo_super_qs_tile_size_1x1_connect_group_item_width = 46dp，
     * 直接读资源即可，不必绕 QsUtils。取不到时按 46dp 换算兜底。
     */
    private static int childItemSizePx(android.view.View any) {
        try {
            android.content.res.Resources res = any.getContext().getResources();
            int px = res.getDimensionPixelSize(0x7707200f);
            if (px > 0) return px;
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
            // 设置里为空时，vivo 会回落到**资源** string 0x77130b64
            // （getConnectGroupTileValue 的 smali L2393-2440：为空 -> ctx.getString(0x77130b64)），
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



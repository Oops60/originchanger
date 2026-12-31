# 展开组合磁贴：OriginOS 侧实现研究

> 目标：复刻 HyperChanger 1.2.3 的「展开组合磁贴」功能到 iQOO 15 OriginChanger。
> 状态：**数据模型已摸清，实现方案待定**。最后更新 2026-12-06 深夜（纯静态，未上机）。

## 一、HC 原功能（来自官方宣传图）

**收起态**：左上角 2x2 组合控件（玻璃卡片），内含 4 个小圆磁贴排成 2x2，
右下角那格是「展开」按钮（占一个磁贴位）。

**展开态**：点击后，4 个小磁贴变成 4 个独立的矩形磁贴卡片
（飞行模式 / WLAN / 移动数据 / 蓝牙…），各占标准磁贴位，带图标+标题+状态。

## 二、OriginOS 侧关键类

### 视图层

```
VivoSuperQSConnectGroupTileViewImpl          (2x2 组合控件)
  extends VivoSuperQSGroupTileViewImpl
    extends VivoBaseQSTileViewImpl
```

字段（`smali_classes3/.../qs/tileimpl/os7/`）：

| 字段 | 类型 | 说明 |
|---|---|---|
| `topContainer` | FrameLayout | index 0 容器（顶部） |
| `blContainer` | FrameLayout | index 1 容器（左下） |
| `brContainer` | FrameLayout | index 2 容器（右下） |
| `topGroupContent` | ViewGroup | 顶部组内容 |
| `editView` | TextView | 编辑视图 |
| `topTileRecord` | TileRecord | 顶部磁贴记录 |
| `viewModel` | ConnectGroupViewModel | MVVM |

`getTileContainerByIndex(int)` L992：0→topContainer, 1→blContainer, 2→brContainer, 其他→null。
即**2x2 组合由 3 个容器拼成**（顶部宽 + 左下 + 右下）。

其他方法：`addChildTileView(TileRecord,int)`、`updateChildTiles(List)`、
`moveChildTileView(II)`、`initChildTiles()`、`onEditModeChanged(Z)`、
`onConnectGroupEditClick()`（**仅 performLongClick + 埋点，不是展开功能**）。

子磁贴：`VivoSuperQSGroupItemTileViewImpl`，尺寸走
`QsUtils.getFixedDimensionPixelSize(SIZE_1x1_CONNECT_GROUP_ITEM)` = 46dp。

### 数据层（★ 这是实现展开的钥匙）

```
com.vivo.systemuiplugin.systemui.qs.data.model.TileLayoutConfig
    { List<TileLayoutItem> items }

com.vivo.systemuiplugin.systemui.qs.data.model.TileLayoutItem
    { String spec; TileSizeEnum size; TileSlot slot; }
    // Kotlin data class，有 copy$default(item, slot)

com.vivo.systemuiplugin.systemui.qs.data.model.TileSlot
    { int column; int row; }

com.vivo.systemuiplugin.systemui.qs.data.model.TileSizeEnum
    { SIZE_2x1, SIZE_4x1, SIZE_4x2 }     // 只有 3 个
```

> 注意有两个同名 `TileSizeEnum`：
> - `qs.data.model.TileSizeEnum`（3 值）← 布局配置层，`TileLayoutItem.size` 用它
> - `vivoqscenter.mvvm.model.TileSizeEnum`（9 值）← 渲染尺寸层

### 仓库层 API

```
com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.repository.SuperQSTileRepository
    getTileLayoutConfig()            → TileLayoutConfig
    loadTileLayoutConfig()           → TileLayoutConfig
    saveTileLayoutConfig(cfg, bool)  → boolean
    reloadTileLayoutConfig()
    createDefaultConfig()            → TileLayoutConfig
    getTileSizeFromConfig(String)    → TileSizeEnum
    checkLayoutSupport(cfg, String)  → TileLayoutConfig
    getConnectGroupTileSpecs(Boolean sps) → ArrayList<String>
    getConnectGroupTileValue(Boolean sps) → String
    saveConnectGroupTileSpecs(ArrayList)
    persistConfig(TileLayoutConfig)  → boolean
```

```
QSConnectGroupTileInteractor
    _tileSpecs: MutableStateFlow        ← 连接组当前子磁贴 spec 列表
    _candidateTileRecords: MutableStateFlow
    superTileRepo: SuperQSTileRepository
    loadTileSpec():                     // L216
        _tileSpecs.setValue(superTileRepo.getConnectGroupTileSpecs(spsMode))
```

### 连接组 spec 的存储格式（★ 关键）

`getConnectGroupTileValue(Boolean)` L2345：

```java
if (spsMode) return "wifi,cellular,offline";          // 默认值
else 读 SharedPreferences "vivo_super_qs_connect_group_tiles"，默认 ""
```

`getConnectGroupTileSpecs(Boolean)` L2166：

```java
return new ArrayList( getConnectGroupTileValue(sps).split(",") );
```

**即：连接组的子磁贴 = 一个逗号分隔的 spec 字符串。**
这是"展开"最直接的切入点。

## 三、实现方案候选

### 方案 A：改写 TileLayoutConfig（持久化）

1. `repo.getTileLayoutConfig()` 拿配置
2. 找到连接组对应的 item（推测是 `SIZE_4x2`，spec 名称待确认）
3. 把连接组子 spec 拆成独立 `TileLayoutItem(spec, SIZE_2x1, slot)`
4. `repo.saveTileLayoutConfig(newCfg, true)` → `reloadTileLayoutConfig()`

**优点**：走官方 API，最稳定。
**待确认**：连接组在 items 里的 spec 名；slot 分配规则；`checkLayoutSupport` 是否允许。

### 方案 B：hook getConnectGroupTileSpecs（内存态）

hook `getConnectGroupTileSpecs` 返回空列表 → 组合变空，
再想办法把 spec 注入顶层列表。
**风险**：内存态与持久化配置不一致，重进面板可能崩溃或回弹。

### 方案 C：仿 HC，在组合内加展开按钮 + 展开态标志

在 `brContainer`（右下）放一个自绘按钮，点击后切换模块内静态标志，
并 hook 布局/渲染让它按展开态显示。
**风险**：需要拦截 RecyclerView 的 item 数量，改动面大。

## 四、待确认的关键未知（下一步方向）

1. **连接组在 `TileLayoutConfig.items` 里长什么样** — spec 名？size 是 SIZE_4x2 吗？
2. `createDefaultConfig()` 的默认 items 内容（能直接看到连接组的 item 结构）
3. `TileSlot` 的分配规则（row/column 怎么算，是否固定网格）
4. `checkLayoutSupport()` 会不会拒绝新配置
5. 是否有运行时"临时展开"的能力（不改持久化 config）

## 五、安全约束（事故后定下）

- 纯静态研究阶段不碰设备
- 上机时：不 hook 全局 `android.view.View` 方法、不 hook 触摸事件
- 只用精确方法 hook
- 每次改动必须可回退（git）


---

## 六、★ 决定性发现：运行时模型有 childItems

> 2026-12-06 凌晨补充。推翻了第五节"要用 qs.data.model"的推测，
> 运行时真正用的是 `vivoqscenter.mvvm.model` 这套更丰富的模型。

### 运行时模型（实际生效的）

```java
// com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.model.TileLayoutConfig
TileLayoutConfig { List<TileLayoutItem> items; }
    List getAllSpecs();               // 所有 spec（父子全含）
    List getParentSpecs();            // 顶层 spec
    List getChildSpecs();             // 子项 spec
    Integer getChildRecyclerViewIndex();
    boolean hasChildRecyclerView();

// com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.model.TileLayoutItem
TileLayoutItem {
    String spec;
    TileSizeEnum size;          // 9 值枚举（见下）
    TileSlot slot;              // { int row; int column; }
    TileRecord tileRecord;      // transient，运行时磁贴记录
    List childItems;            // ★ 组合控件的子磁贴就在这里
}
    TileLayoutItem copy(String spec, TileSizeEnum size, TileSlot slot,
                        TileRecord record, List childItems);

// TileSizeEnum（9 值，vivoqscenter.mvvm.model）
SIZE_1x1
SIZE_1x1_CONNECT_GROUP_ITEM   ← 连接组内小磁贴
SIZE_1x1_NO_LABEL
SIZE_1x1_VOLUME_GROUP_ITEM
SIZE_1x2
SIZE_1x4
SIZE_2x1
SIZE_2x2
SIZE_2x4
```

> 另有 `qs.data.model.TileLayoutItem`（只有 spec/size/slot 三字段，
> size 用 3 值的 `qs.data.model.TileSizeEnum`）——那是**持久化/解析层**，
> `createDefaultConfig()` 解析默认字符串时用的是 mvvm 版（7 参构造）。

### 默认布局配置（资源实证）

`smali` 里 `createDefaultConfig()` L977 读 `getString(0x77130b47)`：

```xml
<!-- res/values/strings.xml -->
<string name="vivo_super_qs_tiles_flex">
  connect_group,music,volume_group,light_seek_bar,volume_seek_bar,focus_mode,iot,recycle_group
</string>
<string name="vivo_super_qs_tiles_flex_sps">
  connect_group,night_mode,zen_mode,bluetooth,sps_mode
</string>
```

对照 iQOO 15 界面：

| spec | 界面元素 |
|---|---|
| `connect_group` | ★ 左上角 2x2 连接组合（WiFi/蓝牙/移动数据/飞行） |
| `music` | 媒体卡 |
| `volume_group` | 通知/免打扰那组 |
| `light_seek_bar` | 亮度条 |
| `volume_seek_bar` | 音量条 |
| `focus_mode` | 免打扰组 |
| `iot` | 连接中心横条 |
| `recycle_group` | 底部 4x3 小磁贴组 |

### 连接组子 spec 的存储

```java
// SuperQSTileRepository
getConnectGroupTileValue(Boolean sps):
    sps ? "wifi,cellular,offline"
        : 读 pref "vivo_super_qs_connect_group_tiles"（默认 ""）

getConnectGroupTileSpecs(Boolean sps):
    return new ArrayList( value.split(",") )
```

### ★ 展开功能的核心算法

```
展开前 items:
  Item(connect_group, SIZE_2x2, slot(0,0),
       childItems=[Item(wifi), Item(cellular), Item(offline), ...])
  Item(music, SIZE_2x2, slot(0,2))
  ...

展开后 items:
  Item(wifi,     SIZE_2x1, slot(0,0))
  Item(cellular, SIZE_2x1, slot(0,1))
  Item(offline,  SIZE_2x1, slot(0,2))
  Item(music,    SIZE_2x2, slot(1,0))
  ...
```

即：**把 `childItems` 提升为兄弟 item，删掉父 item，重排所有 slot。**

落地 API：
```java
repo.getTileLayoutConfig()                 // 拿当前配置
item.getChildItems()                       // 拿组合的子项
item.copy(spec, size, slot, record, child) // 构造新 item
new TileLayoutConfig(newItems)             // 组装
repo.saveTileLayoutConfig(cfg, true)       // 持久化
repo.reloadTileLayoutConfig()              // 重载刷新
```

### 剩余待确认

1. `TileSlot` 的 row/column 网格规则（列数=4？行高怎么算？）
2. `checkLayoutSupport()` 会不会拒绝重排后的配置
3. `hasChildRecyclerView()` 为 true 时，组合内部用子 RecyclerView 渲染——
   展开后是否会自动消失（因为父 item 被移除了）
4. 收起功能（反向操作）的可行性


---

## 七、★★ 系统自带完整的展开/收起 API（最终方案依据）

> 2026-12-06 凌晨补充。这是最关键的一节——不需要自己写重排逻辑。

### MergedQSTileLayoutRepository

```
com.vivo.systemuiplugin.systemui.qs.repository.MergedQSTileLayoutRepository
```

字段：

| 字段 | 类型 | 说明 |
|---|---|---|
| `tileLayoutConfigFlow` | `StateFlow<TileLayoutConfig>` | 当前配置（只读流） |
| `_tileLayoutConfigFlow` | `MutableStateFlow` | 当前配置（可写流） |
| `outerLayoutMutex` | `Mutex` | 并发锁 |
| `gson` | `Gson` | JSON 序列化 |
| `scope` | `CoroutineScope` | 协程作用域 |

关键方法：

| 方法 | 签名 | 作用 |
|---|---|---|
| `addTileToOuterLayout` | `(int index, String spec) void` | **把磁贴加入外层布局** |
| `removeSpecsFromOuterLayout` | `(Collection specs) void` | **从外层布局移除** |
| `relayoutItems` | `static (repo, ArrayList) ArrayList` | **重排所有 slot** |
| `saveTileLayoutConfig` | `(TileLayoutConfig, Continuation) Object` | 保存（suspend） |
| `getOuterUsedTileSpecs` | `() Set<String>` | 外层已用的 spec |
| `getDefaultLayout` | `() TileLayoutConfig` | 默认布局 |
| `parseConfig` | `(String) TileLayoutConfig` | JSON → 配置 |
| `removeOuterUsedSpecsFromInnerTiles` | `(cfg, Continuation) Object` | 内层剔除外层已有 |
| `getTileSizeFromConfig` | `() TileSizeEnum` | 尺寸 |

### addTileToOuterLayout 的完整流程（L489-571 + 协程体）

```java
addTileToOuterLayout(int index, String spec):
    if (spec.isBlank()) { log.w("spec is blank, skip"); return; }
    scope.launch {                                  // 协程
        outerLayoutMutex.lock();
        List cur = _tileLayoutConfigFlow.getValue();
        if (cur 已包含 spec) { log.d("already in outer layout, skip"); return; }

        TileSlot slot = new TileSlot(0, 0);                       // 占位
        TileLayoutItem item = new TileLayoutItem(spec, size, slot);

        ArrayList list = new ArrayList(cur);
        list.add(index, item);                                    // 按 index 插入

        list = relayoutItems(repo, list);                         // ★ 自动重排 slot
        save(new TileLayoutConfig(list));                          // 持久化
    }
```

**关键洞察**：`new TileSlot(0,0)` 只是占位，真正的 row/column 由
`relayoutItems()` 统一计算。所以**不需要自己处理网格排布**。

### removeSpecsFromOuterLayout（L3160）

```java
removeSpecsFromOuterLayout(Collection specs):
    过滤掉空白 spec → toSet()
    if (set.isEmpty()) return;
    ... 从外层列表移除这些 spec，重排，保存 ...
```

### 持久化格式

`parseConfig` L2147 用 `gson.fromJson(String, TypeToken<TileLayoutConfig>)`，
即 **SharedPreferences 里存的是 JSON**。

### ★ 展开功能的最终实现

```java
// 展开：组合 → 独立磁贴
List<TileLayoutItem> items = repo.tileLayoutConfigFlow.getValue().getItems();
TileLayoutItem group = 找到 spec=="connect_group" 的 item;
List<String> childSpecs = group.getChildItems().stream().map(spec);

repo.removeSpecsFromOuterLayout(List.of("connect_group"));   // 移除组合
int idx = group 原来的位置;
for (String sp : childSpecs) {
    repo.addTileToOuterLayout(idx++, sp);                     // 逐个加入
}
```

```java
// 收起：反向
repo.removeSpecsFromOuterLayout(childSpecs);
repo.addTileToOuterLayout(idx, "connect_group");
```

### 实现要点与风险

1. **`addTileToOuterLayout` 内部已含保存**，不需要额外调 `saveTileLayoutConfig`。
2. 但逐个调用会触发多次保存/重排 —— 可以改为一次性构造 list + `relayoutItems` + 保存。
3. `MergedQSTileLayoutRepository` 由 `MergedQSTileLayoutRepository_Factory`（DI）创建，
   拿实例需要 hook 构造函数捕获，或在某个已知调用点取。
4. **改动会持久化到 SharedPreferences** —— 必须提供"收起"来恢复，
   且首次测试前应先备份原始配置 JSON。
5. 交互入口：在 `VivoSuperQSConnectGroupTileViewImpl.brContainer`（右下容器）
   加自绘按钮，或在现有 `editView` 上扩展。

### 下一步（上机前）

1. 先写**只读诊断**：捕获 repo 实例，dump 当前 `tileLayoutConfigFlow` 的 JSON
   → 看清真实 items 结构（connect_group 的 size / slot / childItems）
2. 备份原始 JSON 到 /sdcard
3. 再写展开/收起实现


---

## 八、relayoutItems 算法破解（网格规则确定）

> 2026-12-06 凌晨。最后一处未知已解，展开后如何排布不再是问题。

### 网格 = 4 列

`MergedQSTileLayoutRepository.relayoutItems(repo, ArrayList)` L347-483 反编译：

```java
static ArrayList relayoutItems(repo, ArrayList items) {
    ArrayList result = new ArrayList();
    int n   = items.size();
    int idx = 0;
    int col = 0;                       // v2
    int row = 0;                       // v3
    for (; idx < n; idx++) {
        TileLayoutItem item = items.get(idx);
        TileSizeEnum sz = item.size;

        int span = (sz == SIZE_4x1 || sz == SIZE_4x2) ? 4 : 2;   // L410-420

        if (col + span > 4) { row++; col = 0; }                  // L432 换行

        TileSlot slot = new TileSlot(row, col);                  // L444-448
        item = item.copy$default(item, slot);                    // L453
        result.add(item);

        col += span;
        if (col >= 4) { row++; col = 0; }                        // L469-480
    }
    return result;
}
```

**规则汇总**：

| 项目 | 值 |
|---|---|
| 网格列数 | **4** |
| `SIZE_4x1` / `SIZE_4x2` 占列 | 4（整行） |
| 其余（`SIZE_2x1` / `SIZE_2x2` 等）占列 | **2** |
| 换行条件 | `col + span > 4` |
| `TileSlot` 构造 | `TileSlot(int row, int column)`（row 在前） |

### 意义

- **不需要自己算 row/column**：`addTileToOuterLayout` 内部就会调
  `relayoutItems`，传入占位 slot 也会被重算。
- 若要一次性展开多个子磁贴，可以自己构造 list → 调静态 `relayoutItems` → 保存，
  避免逐个 `addTileToOuterLayout` 触发多次保存。
- 子磁贴用什么 size 决定展开后的观感：
  - 全部 `SIZE_2x1` → 每行 2 个（像 HC 宣传图那样一行两个卡片）
  - 全部 `SIZE_4x1` → 每个占满一行（更像设置列表）

> HC 宣传图里展开后是小方块卡片（费行 2 个），所以 **`SIZE_2x1` 最接近原效果**。


---

## 九、连接组控件的布局 XML（交互入口）

### 资源定位

`VivoSuperQSConnectGroupTileViewImpl.initView()` L1362-1370：

```java
const v2, 0x770e02af
inflate(0x770e02af, this, true)
```

`0x770e02af` = **`layout/vivo_super_qs_tile_connect_layout`**

另：L1477 读 `string 0x771309f0` = **`vivo_qs_edit`**（"编辑"），
配合 `TextView background=0x77086240` 生成 `editView`。

### 完整布局结构

```xml
com.vivo.systemuiplugin.systemui.qs.ui.VivoEffectRelativeLayout
    id=root_view  match_parent × match_parent  clickable=true

├── RelativeLayout id=top_group_content     match_parent × wrap_content
│       marginTop/Start/End = vivo_super_qs_wifi_tile_margin
│   ├── FrameLayout id=top_container        wrap_content（centerHorizontal + alignParentStart）
│   └── VivoQSLabelTextView id=top_label    match_parent × wrap_content
│           alignTop/Bottom = top_container，toEndOf=top_container
│
├── View id=divider                          1.3dp 高，centerInParent
│
└── FrameLayout id=bottom_layout             match_parent × match_parent，alignParentBottom
        paddingBottom/Horizontal = vivo_super_qs_wifi_tile_margin
    ├── FrameLayout id=bl_container          gravity=start|bottom   ← 左下
    └── FrameLayout id=br_container          gravity=end|bottom     ← 右下 ★
```

### 对「展开按钮」的意义

- 用户说的"右下角的小 2x2 按钮（实际占一个磁贴位）"对应 **`br_container`**。
- 但 `br_container` 平时**装的是真实子磁贴**（如飞行模式）。
- 所以要做 HC 那种「第 4 格是展开按钮」的效果，需要二选一：
  - **A**：让连接组只显示 3 个子磁贴，`br_container` 换成自绘展开按钮
    → 视觉最像 HC，但牺牲一个磁贴位
  - **B**：保持 4 个子磁贴原样，在 `br_container` 上**叠加**一个透明/半透明
    的展开热区（或长按触发）→ 不改变现有观感，风险最低
  - **C**：保留 4 个磁贴，把展开入口放到别处（如 `top_label` 区域）

> 需上机确认：`top_container` 是 `wrap_content`，实际渲染时是否横排了 2 个磁贴
> （这样 2+1+1=4 个圆才凑得齐 iQOO 15 截图里看到的 4 个圆）。
> 诊断探针会打印 `childItems` 数量与各自 slot，届时可直接确认。


---

## 十、实现代码（已写好并编译）

### CcGroupExpand.java 的能力矩阵

| 开关 | 默认 | 作用 |
|---|---|---|
| `ENABLE_DIAG` | **true** | 捕获 repo，导出布局 JSON，打印 connect_group 子项 |
| `ALLOW_MUTATION` | **false** | 只有 true 才真的改配置 |
| `ENABLE_HOTZONE` | **false** | 在 br_container 上加透明点击热区 |

### expand() 的最终实现

```java
static boolean expand(LogSink sink) {
    if (!ALLOW_MUTATION) return false;            // 默认不执行
    Object repo = sRepo;
    List<?> items = currentItems(repo);

    // 1. 找到 connect_group，收集它的 childItems 的 spec
    int idx = -1; List<String> childSpecs = new ArrayList<>();
    for (int i = 0; i < items.size(); i++) {
        if ("connect_group".equals(getSpec(items.get(i)))) {
            idx = i;
            for (Object k : getChildItems(items.get(i))) childSpecs.add(getSpec(k));
            break;
        }
    }

    // 2. 备份原始 JSON 到 /sdcard/originchanger_layout.backup.json
    backup(repo);

    // 3. 移除组合
    repo.removeSpecsFromOuterLayout(List.of("connect_group"));

    // 4. 逐个插回原位置
    int at = idx;
    for (String sp : childSpecs) repo.addTileToOuterLayout(at++, sp);
}
```

**索引安全性的证明**（`addTileToOuterLayout` 内部持 `outerLayoutMutex`，串行执行）：

```
原    [group(0), music(1), volume_group(2), ...]
移除后 [music(0), volume_group(1), ...]
add(0,wifi)     → [wifi(0), music(1), ...]
add(1,cellular) → [wifi(0), cellular(1), music(2), ...]
add(2,offline)  → [wifi(0), cellular(1), offline(2), music(3), ...]
```

每次 `addTileToOuterLayout` 内部都会 `access$relayoutItems` + 保存，
所以不需要额外调 `saveTileLayoutConfig`。

### 反射签名核对（已对 smali 逐一验证）

| 目标 | smali 实际签名 | 状态 |
|---|---|---|
| `removeSpecsFromOuterLayout` | `(Ljava/util/Collection;)V` | ✓ 匹配 |
| `addTileToOuterLayout` | `(ILjava/lang/String;)V` | ✓ 匹配 |
| `access$relayoutItems` | `static (repo, ArrayList)ArrayList` | 未直接调用（内部已有） |
| `saveTileLayoutConfig` | `(qs.data.model.TileLayoutConfig, ContinuationImpl)` | **未使用**（见下） |

> `saveTileLayoutConfig` 的入参是**持久化层** `qs.data.model.TileLayoutConfig`，
> 而运行时是 mvvm 版，跨层需要 Gson 转换。因为 `addTileToOuterLayout`
> 内部已经保存，代码里**没有**调用它，避免类型错配。

### 收起逻辑

```java
static boolean collapse(LogSink sink, List<String> childSpecs) {
    backup(repo);
    repo.removeSpecsFromOuterLayout(childSpecs);
    repo.addTileToOuterLayout(0, "connect_group");
}
```

### 上机验证顺序（用户醒来后）

1. `adb install -r out\OriginChanger-module.apk`（不需要 root）
2. 重启一次手机 → LSPosed 自动加载
3. 展开控制中心 → `adb shell cat /sdcard/originchanger_layout.json`
4. 看 logcat `CcGroupExpand` 打印的 items 与 connect_group 子项
5. **确认结构后**，把 `ALLOW_MUTATION` / `ENABLE_HOTZONE` 置 true，重新编译部署
6. 首次点击前先确认 `/sdcard/originchanger_layout.backup.json` 已生成


---

## 十一、风险排除：checkLayoutSupport 与 hasChildRecyclerView

> 2026-12-06 凌晨。这两项原本是"可能导致展开失败"的最大不确定，现已排除。

### checkLayoutSupport 不会拒绝展开

`SuperQSTileRepository.checkLayoutSupport(cfg, key)` L285 起：

```java
for (TileLayoutItem item : cfg.getItems()) {
    if (!"recycle_group".equals(item.getSpec())) continue;      // L393-405
    for (TileLayoutItem child : item.getChildItems()) {          // L409-417
        if (!QsExtKt.isCustomTile(child.getSpec())) continue;    // L475-483
        if (!VivoCustomTile.isComponentExists(ctx, child.getSpec())) {
            log("custom tile component missing, remove: " + spec);   // L526
            // 剔除该项
        }
    }
}
```

**只有 `recycle_group` 的子项、且是"自定义磁贴"且组件已卸载时才会被剔除。**

`wifi` / `cellular` / `offline` / `bluetooth` / `airplane` / `location` 等
都是系统标准磁贴，`isCustomTile()` 返回 false，**直接放行**。

→ **展开操作不会被 checkLayoutSupport 拒绝。** ✅

### hasChildRecyclerView 只对 recycle_group 为真

`TileLayoutConfig.hasChildRecyclerView()` L872 起：

```java
boolean hasChildRecyclerView() {
    for (TileLayoutItem item : items) {
        if ("recycle_group".equals(item.getSpec())) return true;   // L944-960
    }
    return false;
}
```

→ `connect_group` **不使用**子 RecyclerView，它是由
`top_container` / `bl_container` / `br_container` 三个 FrameLayout
直接承载子 View。

→ 移除 `connect_group` 后**不会留下悬空的子 RecyclerView**。 ✅

### 剩余唯一未验证项

只剩一项必须上机才能确认：

**`connect_group` 的实际 `childItems` 内容** —— 具体有几个子 spec、
各自什么 size/slot、`top_container` 里是否横排了两个磁贴。

诊断模块 `CcGroupExpand` 会在 repo 构造时把完整配置 JSON 写到
`/sdcard/originchanger_layout.json`，并逐项打印，届时一看即知。


---

## 十二、三种入口样式的实现状态

已把方案 A / B 都实现，用常量切换，用户选一个即可。

| 常量 | 值 | 效果 |
|---|---|---|
| `ENABLE_HOTZONE` | `false` | 是否挂载入口 |
| `VISIBLE_BUTTON` | `false` | `false`=方案B 透明热区；`true`=方案A 可见按钮 |
| `ALLOW_MUTATION` | `false` | 是否真的改配置 |

### 方案 B（已实现，默认）

`br_container` 上加一个全透明 `View`，撑满容器，`setOnClickListener` 触发展开/收起。
**完全不影响现有观感**，风险最低。

### 方案 A（已实现，可选）

`CcExpandButton` —— 纯代码绘制的圆形按钮，不使用任何图片资源：

- 底色 `0x1FFFFFFF` 半透明白，与未激活小磁贴一致
- 四角箭头用 `Path` 画，线宽/臂长/折角都是**相对尺寸的比例**，自适应任意边长
- `setExpanded(true)` 时臂长缩到 0.62x，形成"收拢"观感
- 边长取 `QsUtils.getFixedDimensionPixelSize(0x77071fdd)`
  （`SIZE_1x1_CONNECT_GROUP_ITEM` = 46dp），失败则 dp 兜底

打开方式：`VISIBLE_BUTTON = true` + `ENABLE_HOTZONE = true`。

### 方案 C（未实现）

展开入口放到 `top_label` 区域或长按触发。暂不实现，等 A/B 效果确认后再说。

### 点击行为（两个方案共用）

```java
onClick:
    boolean grouped = isGrouped();          // items 里是否还有 connect_group
    ok = grouped ? expand(sink) : collapseToGroup(sink);
    if (v instanceof CcExpandButton) ((CcExpandButton) v).setExpanded(!grouped);
```

即**一下展开、再一下收起**，与 HC 那个按钮的行为对齐。

### 当前编译产物

`out\OriginChanger-module.apk` = 184944 字节，构建通过。
所有变更开关默认关闭 —— 装上去也不会改动用户的磁贴布局。


---

## 十三、连接组的完整 spec 列表与数量约束（新发现）

### 资源实证

```xml
<!-- res/values/strings.xml -->
<string name="vivo_super_qs_connect_group_tiles">
  wifi,cellular,bluetooth,offline,nfc,hotspot,vivo_share,data_switch
</string>
<string name="vivo_super_connect_group_tile_min_count_tip">
  Keep at least 3 switches        <!-- zh-CN: 最少保留3个开关 -->
</string>
<string name="vivo_super_connect_group_tile_detail_tip">
  Hold and drag to the upper area to replace
</string>
```

**两个关键事实**：

1. **连接组候选 spec 共 8 个**：
   `wifi` / `cellular` / `bluetooth` / `offline` / `nfc` / `hotspot` /
   `vivo_share` / `data_switch`
   （而 `getConnectGroupTileValue(sps=true)` 的硬编码默认值只是
   `"wifi,cellular,offline"` 三项——两处来源不同，取并集才完整。）

2. **最少保留 3 个开关** —— 这是编辑态的约束，说明连接组至少要 3 个磁贴。

### 为什么最多显示 3 个子磁贴

`VivoSuperQSConnectGroupTileViewImpl.addChildTileView(TileRecord, int index)` L440：

```java
if (index == 0) topTileRecord = record;              // L453-457
FrameLayout container = getTileContainerByIndex(index);   // 0→top, 1→bl, 2→br
if (container != null) {
    for (View child : container.children) container.removeView(child);  // 先清空
    container.addView(record.tileView, -2, -2);      // 再放入 1 个
}
```

`getTileContainerByIndex(int)` L992 只认 **0/1/2**，其它返回 null。

→ 每个容器**只装 1 个** tileView，共 3 个容器 → **连接组最多同时显示 3 个子磁贴**。

> 注：iQOO 15 截图上看到 4 个圆形，可能是其中一个磁贴自身是 2 列宽
> （如 `data_switch`），或视觉上把相邻磁贴归并了。这个不影响展开实现，
> 因为代码是遍历 `childItems` 全部内容，不假设数量。

### CONNECT_SPECS 白名单已更新

收起时需要识别"哪些 spec 属于连接组"，白名单取三者并集：

```java
"wifi", "cellular", "bluetooth", "offline",
"nfc", "hotspot", "vivo_share", "data_switch",   // 资源里的 8 项
"airplane", "location"                            // 常见补充
```


---

## 十四、addTileToOuterLayout 硬编码 SIZE_2x1（实现无需管尺寸）

`MergedQSTileLayoutRepository$addTileToOuterLayout$1`（协程体）L476-496：

```java
new TileLayoutItem(
    spec,
    TileSizeEnum.SIZE_2x1,      // ← sget-object v8, ...->SIZE_2x1，硬编码
    new TileSlot(0, 0)          // 占位，稍后 relayoutItems 重算
);
```

**结论：调用 `addTileToOuterLayout(index, spec)` 时不需要也无法指定尺寸 ——
系统一律用 `SIZE_2x1`。**

结合 `relayoutItems` 的 4 列网格规则，展开后的实际布局必然是：

```
[wifi (2列)] [cellular (2列)]        ← 第 0 行
[bluetooth (2列)] [offline (2列)]    ← 第 1 行
...
```

**一行两个卡片**，与 HyperChanger 宣传图的展开效果一致，无需额外调尺寸。

> 代码里因此不需要 `EXPAND_SIZE` 参与逻辑；原常量已改成注释性说明
> `EXPAND_SIZE_NOTE`，避免误导后续维护者以为可以调。


---

## 十五、★ 竞态缺陷与原子化修复

### 缺陷：两套异步 API 跑在 Dispatchers.IO 上

`MergedQSTileLayoutRepository.scope` 的 dispatcher 是 **`Dispatchers.IO`**（L76）：

```java
Dispatchers.getIO()  →  CoroutineScope(...)  →  iput scope
```

而这两个方法都是 `scope.launch { ... }`：

| 方法 | 是否异步 | 是否持 outerLayoutMutex |
|---|---|---|
| `addTileToOuterLayout` | 是（L535-563 launch） | 是 |
| `removeSpecsFromOuterLayout` | 是（L3281-3309 launch） | 是（L273 lock / L672 unlock） |

**锁保证了不会数据损坏，但 `Dispatchers.IO` 是多线程池，执行顺序不保证。**

原来 `expand()` 的写法：

```java
removeSpecs(repo, ["connect_group"]);   // 协程 A
addSpec(repo, idx,   "wifi");           // 协程 B
addSpec(repo, idx+1, "cellular");       // 协程 C
addSpec(repo, idx+2, "offline");        // 协程 D
```

A/B/C/D 的执行顺序不确定 → 子磁贴插入位置可能错乱；
而且每次都会 `relayoutItems + saveTileLayoutConfig`，共 **N+1 次落盘**，
中间态可能被 UI 观察到。

> `addTileToOuterLayout` 内部对 index 有越界保护（L513-550）：
> `index < 0` 或 `index >= size` 时退化为**追加到末尾**，所以不会崩，
> 但位置就不对了。

### 修复：一次性同步构造 + 单次 setValue

新增 `expandAtomic(repo, idx, childSpecs, sink)`：

```java
1 read  repo.tileLayoutConfigFlow.getValue().getItems()
2 build 新 ArrayList<Object>：
     遍历原 items，遇到 idx 位置就把所有 childSpec 依次插入
     （每个 child 用 new TileLayoutItem(spec, SIZE_2x1, TileSlot(0,0), null, null)）
     跳过 connect_group 本身（双保险）
3 调    vivo 自己的 static access$relayoutItems(repo, list) 重排 slot
4 包成  new TileLayoutConfig(relaid)
5 写回  repo._tileLayoutConfigFlow.setValue(cfg)     ← 同步、原子
```

**全程同步、单次，顺序和最终布局完全确定，只更新一次 flow。**

`expand()` 的流程改为：先试 `expandAtomic`，失败才回退到旧的多次异步路径。

### 反射件（install 时一次性绑定）

| 字段 | 目标 |
|---|---|
| `sMRelayout` | `access$relayoutItems(repo, ArrayList)` static |
| `sFUnderscoreFlow` | `_tileLayoutConfigFlow` |
| `sMSetValue` | `MutableStateFlow.setValue(Object)` |
| `sMCtorItem5` | `TileLayoutItem(String,TileSizeEnum,TileSlot,TileRecord,List)` |
| `sMCtorSlot` | `TileSlot(int,int)` |
| `sSize2x1` | `TileSizeEnum.SIZE_2x1` |

> 构造器按**位置+类型**匹配（第 4 参是 `TileRecord`，不硬编码其类名），
> 避免 `getDeclaredConstructor` 因类型不符返回 null 导致整条原子路径失效。
> 数组化传参 `newInstance(new Object[]{...})` 避免连续 `null` 被当成 varargs。

启动日志会打印 `atomic=true/false`，一眼看出原子路径是否可用。


---

## 十六、原子路径的持久化（跨模型 Gson 转换）

### 问题

`_tileLayoutConfigFlow.setValue(cfg)` **只更新内存态**，不落盘。
vivo 里 setValue 与 `saveTileLayoutConfig` 是分离的（remove/add 内部各自会调 save）。
如果只 setValue，重启后面板会回到组合态。

### 两套模型结构一致，可 Gson 直转

| 类 | mvvm 版 | 持久化层 qs.data.model |
|---|---|---|
| `TileLayoutConfig` | `List items` | `List items` |
| `TileLayoutItem` | `spec` / `size` / `slot` / `childItems` / `tileRecord(transient)` | `spec` / `size` / `slot` |
| `TileSlot` | `row` / `column` | `row` / `column` |
| `TileSizeEnum` | `SIZE_2x1` … | `SIZE_2x1` … |

字段名一一对应，mvvm 多出的 `tileRecord` 是 **transient**（Gson 默认跳过），
`childItems` 在持久化层不存在（Gson 反序列化时忽略多余字段）——
所以 **`gson.toJson(mvvm)` → `gson.fromJson(json, qs.data.model.TileLayoutConfig.class)` 可以无损转换**。

### 实现

```java
private static boolean persistConfig(Object repo, Object mvvmCfg) {
    Gson gson = repo.gson;
    String json = gson.toJson(mvvmCfg);
    Object persistCfg = gson.fromJson(json, qs.data.model.TileLayoutConfig.class);
    repo.saveTileLayoutConfig(persistCfg, null);   // suspend，传 null continuation
    return true;
}
```

`expandAtomic` 的顺序：

```java
sMSetValue.invoke(flow, cfg);        // 1 同步更新内存（UI 立即刷新）
boolean persisted = persistConfig(repo, cfg);   // 2 异步落盘
log("atomic expand: n -> m items, persisted=" + persisted);
```

**内存态先成功，落盘失败也不影响本次会话**，重启才回退，属于软降级。

### 启动日志里的三个自检位

```
classes ready; mutation=false atomic=true persist=true
```

- `atomic`：relayoutItems / setValue / 5参构造 / SIZE_2x1 是否全部绑定成功
- `persist`：`saveTileLayoutConfig` 是否找到
两者任一为 false，展开会自动退回旧的多次异步路径。


---

## 十七、醒手上机清单（按顺序执行，每步都有验证点）

> 静态工作已全部完成：展开/收起都原子化、持久化、边界保护、编译通过、
> 全部开关默认关闭。剩下的是实机验证。

### 第 0 步：确认设备

```powershell
adb devices          # 需要 10AFA72R0F0039J 或 192.168.5.23:5555
```

若无线掉了而 USB 在：`powershell -File .\build\reconnect_wireless.ps1`

### 第 1 步：安装（不需要 root）

```powershell
adb -s 10AFA72R0F0039J install -r out\OriginChanger-module.apk
```

### 第 2 步：重启一次，让 LSPosed 加载新 dex

不需要 root —— LSPosed 开机自动注入。

### 第 3 步：★ 看自检日志（最关键的一步）

```powershell
adb logcat -d -s CcGroupExpand:I | Select-String "classes ready"
```

期望输出：

```
classes ready; mutation=false atomic=true persist=true
```

- `atomic=true` → relayoutItems / setValue / 5参构造 / SIZE_2x1 全部绑定成功
- `persist=true` → saveTileLayoutConfig 找到
- 任一为 false → 会走回退路径，需要查是哪一项绑定失败

### 第 4 步：导出现有布局，看清 connect_group 真实结构

打开一次控制中心（让 repo 构造），然后：

```powershell
adb -s 10AFA72R0F0039J shell cat /sdcard/originchanger_layout.json
adb logcat -d -s CcGroupExpand:I
```

日志会逐项打印 `#i spec=... size=... slot=[row,col] child=N`，
以及 connect_group 的每个 `child[k]`。

**这一步要确认三件事**：
1. `connect_group` 的 size 到底是 `SIZE_2x2` 还是别的
2. 它有 **几个** childItems（预期 3）
3. child 的 spec 是什么（预期 wifi/cellular/offline 之类）

> 如果 child 数量不是 3，或 spec 不在白名单里，需要先调整
> `CONNECT_SPECS` 再继续。

### 第 5 步：打开开关，重新编译部署

在 `CcGroupExpand.java` 里改：

```java
private static final boolean ALLOW_MUTATION  = true;
private static final boolean ENABLE_HOTZONE  = true;
private static final boolean VISIBLE_BUTTON  = false;   // 先试透明热区（方案B）
```

然后 `build.ps1` → 装 → 重启。

### 第 6 步：验证展开

1. 展开控制中心
2. **点连接组合的右下角**（透明热区覆盖 `br_container`）
3. 期望：组合消失，wifi/cellular/... 变成 2x1 卡片，一行两个
4. logcat 应出现 `hotzone clicked, grouped=true` → `atomic expand: N -> M items, persisted=true`

再点一次同样位置应触发收起（`grouped=false` → `atomic collapse`）。

### 第 7 步：出问题时的回退

- 备份在 `/sdcard/originchanger_layout.backup.json`
- 想恢复原布局：在控制中心编辑态里手动把磁贴拖回组合，或把
  `ALLOW_MUTATION` 改回 false 重新部署
- 最坏情况：清除 SystemUI 数据的 QS 布局（设置里重置控制中心布局）

### 已知待观察项

| 项 | 说明 |
|---|---|
| 展开后 `music`/`volume_group` 的位置 | relayoutItems 按 4 列网格重排，顺序可能与预期不同 |
| 收起时 child 数量 < 3 | 会主动拒绝（vivo 约束"最少保留3个开关"），日志有提示 |
| 落盘时机 | `persisted=true` 表示已排队保存；若重启后回退，说明持久化层转换需调整 |
| 方案 A 按钮观感 | `VISIBLE_BUTTON=true` 后再评估，可能需要调 `CcExpandButton` 的配色比例 |


---

## 十八、★★ 修复一个会导致 ClassCastException 的类型错配

> 2026-12-06 凌晨第 6 轮。这是实现里最危险的一个 bug，纯静态审查发现。

### 问题

`MergedQSTileLayoutRepository.access$relayoutItems` 内部对元素做**强制类型转换**：

```smali
; relayoutItems L398
check-cast v5, Lcom/vivo/systemuiplugin/systemui/qs/data/model/TileLayoutItem;
; L402
iget-object v6, v5, ...->size:Lcom/.../qs/data/model/TileSizeEnum;
; L444-453
new-instance v7, .../qs/data/model/TileSlot;
invoke-virtual {v5, v7}, .../qs/data/model/TileLayoutItem;->copy$default(...)
```

即它只接受 **`qs.data.model`（持久化层）** 的元素。

而运行时 `_tileLayoutConfigFlow` 里装的是 **`vivoqscenter.mvvm.model`** 的 `TileLayoutConfig` /
`TileLayoutItem`（见第十五、十六节）。

**把 mvvm 列表传给 `access$relayoutItems` 会在 `check-cast` 处抛
`ClassCastException`** —— 之前的原子路径正是这么写的，一上机必崩。

### 修复：自己实现 relayoutMvvm（层内一致）

不再跨层调用，改为在 mvvm 层内按 vivo 的规则重排。规则已从 smali
L347-483 逐行确认：

```java
private static ArrayList<Object> relayoutMvvm(List<Object> in) {
    int col = 0, row = 0;
    for (Object item : in) {
        int span = spanOf(item);              // SIZE_4x1/4x2 → 4，其余 → 2
        if (col + span > GRID_COLS) { row++; col = 0; }
        Object slot = new TileSlot(row, col);
        out.add(copyWithSlot(item, slot));    // 调 data class 的 copy(...) 只换 slot
        col += span;
        if (col >= GRID_COLS) { row++; col = 0; }
    }
}
```

`copyWithSlot` 优先反射调用 Kotlin data class 生成的
`copy(spec, size, slot, record, childItems)`（按参数类型定位，不硬编码下标）；
失败则退回 5 参构造器重建，两重保险。

`GRID_COLS = 4`，来源与 `relayoutItems` 里所有 4 值比较一致。

### 顺带验证：构造器的空值安全

`TileLayoutItem` 5 参构造器（mvvm）的 smali 只有**两处** `checkNotNullParameter`：

```smali
checkNotNullParameter(p1, "spec")    ; spec 不能为 null
checkNotNullParameter(p2, "size")    ; size 不能为 null
; slot / tileRecord / childItems 都没有检查
```

所以我们传 `tileRecord = null`、`childItems = null`（展开子项）或
`childItems = kids`（收起组合项）**都是合法的**，不会抛 `IllegalArgumentException`。

`TileLayoutConfig(List items)` 同样只有一处 items 非空检查，传 `relayoutMvvm`
的返回结果即可。


---

## 十九、★★★ 更正：flow 装的是 data.model 层，不是 mvvm 层

> 2026-12-06 凌晨第 7 轮。**推翻并更正第十八节的结论。**

### 决定性证据

```smali
; MergedQSTileLayoutRepository 构造 L164-181
invoke-virtual {p0}, ->getDefaultLayout()Lcom/.../qs/data/model/TileLayoutConfig;
invoke-static {v4}, StateFlowKt->MutableStateFlow(Ljava/lang/Object;)
iput-object v4, p0, ->_tileLayoutConfigFlow:Lkotlinx/coroutines/flow/MutableStateFlow;
```

```smali
; loadFromSettings  L1942 / L1950, L2125
invoke-virtual {p0, p2}, ->parseConfig(Ljava/lang/String;)Lcom/.../qs/data/model/TileLayoutConfig;
invoke-interface {v0, p2}, MutableStateFlow;->setValue(Ljava/lang/Object;)V

; saveTileLayoutConfig L275
invoke-interface {v3, p1}, MutableStateFlow;->setValue(Ljava/lang/Object;)V
```

**四条独立证据全部指向同一个结论：**

| 写入点 | 类型 |
|---|---|
| 构造初始化（L164/173） | `qs.data.model.TileLayoutConfig` |
| `getDefaultLayout()` | `qs.data.model.TileLayoutConfig` |
| `parseConfig(String)` | `qs.data.model.TileLayoutConfig` |
| `loadFromSettings` setValue（L1950/2125） | `qs.data.model.TileLayoutConfig` |
| `saveTileLayoutConfig` setValue（L275） | `qs.data.model.TileLayoutConfig` |

→ **`_tileLayoutConfigFlow` 装的是 `qs.data.model`（持久化层），不是 `vivoqscenter.mvvm.model`。**

### 两个仓库的层是分开的，别混

| 仓库 | 用的模型层 |
|---|---|
| `SuperQSTileRepository` | `vivoqscenter.mvvm.model.*`（磁贴内容、连接组子项） |
| `MergedQSTileLayoutRepository` | `qs.data.model.*`（**布局配置**） |

本模块用的是后者 —— 因为展开/收起改的是**布局配置**。
所以 `TileLayoutConfig` / `TileLayoutItem` / `TileSlot` / `TileSizeEnum`
**必须全部用 `qs.data.model.*`**。

### 更正内容

第 6 轮（第十八节）的判断是**错的**：
当时以为 flow 装 mvvm 层，于是把 vivo 的 `access$relayoutItems` 判定为"跨层会 CCE"，
自己重写了 `relayoutMvvm` / `spanOf` / `copyWithSlot`。

**实际上 `access$relayoutItems` 用 `qs.data.model` 完全正确**，
是我传错了元素类型。真正该修的是**类引用**，不是重写算法。

本轮实际操作：
1. 把四个类名常量从 `vivoqscenter.mvvm.model.*` 改为 `qs.data.model.*`
2. 删除自写的 `relayoutMvvm` / `spanOf` / `copyWithSlot`（共 83 行）
3. 恢复直接调用 `access$relayoutItems(repo, list)`
4. `persistConfig` 不再需要 Gson 跨层转换，改为直接 `saveTileLayoutConfig(cfg, null)`

### 关于 setValue 与 save 的关系（澄清第十七节的担心）

`saveTileLayoutConfig` 内部完整流程：

```
filterUnsupportedIot(cfg)
  → gson.toJson(cfg)
  → SettingsUtils$Secure.putString(ctx, "sysui_qs_tiles_layout", json)   ← 真正落盘
  → _tileLayoutConfigFlow.setValue(cfg)                                   ← 它自己也 set
  → removeOuterUsedSpecsFromInnerTiles(cfg, cont)
```

所以持久化的真相是 **`Settings.Secure` 里的 `sysui_qs_tiles_layout` 键**。
我们 setValue 一次、save 内部再 setValue 一次（同一对象），无害。

### 教训

第十六节据"两版字段一致"推断可以 Gson 跨层转换 ——
**推断本身没错，但前提错了**：根本不需要跨层。
正确的做法是先确认 **flow 里实际装的是哪个类**（看初始化和所有 setValue 点），
而不是从"我读到的那个类"反推。


---

## 二十、★ 验证：setValue 真的能驱动 UI 刷新

> 第 11 轮。这是整个"原子化 + setValue"方案能否成立的**前提**，必须验证。

### 订阅链

`MergedQSLayoutInteractor` 构造时（smali L80-137）：

```java
CoroutineScope(dispatcher + SupervisorJob)                      // L80-88
tileLayoutConfigFlow                                            // L96
    .combine(spsStateProvider.getSpsFlow(), transform)           // L117
    .stateIn(scope, SharingStarted.Eagerly(), defaultLayout)     // L129-137
```

关键在 **`SharingStarted.Eagerly()`**：这个 flow 从构造起就**常驻订阅**，
上游（也就是我们 setValue 的那个 `MutableStateFlow`）每次有新值都会往下游推。

### 结论

```
_tileLayoutConfigFlow.setValue(newCfg)
        ↓  （StateFlow 天然是热流，值变化即通知）
tileLayoutConfigFlow.subscribe
        ↓  （Eagerly，常驻）
MergedQSLayoutInteractor.layoutFlow
        ↓
QS 容器重建磁贴
```

**`setValue` 方案在视图层成立** —— 不需要额外调用任何 `notifyDataSetChanged`
或强制刷新接口。

### 这条验证为什么重要

前几轮的工作（原子化、跨层转换、构造器修正）**全部建立在"setValue 就能生效"这个假设上**。
如果 UI 不响应，前面所有努力都是无效的。现在这个假设有了 smali 层面的证据。

### 副作用说明

因为走的是真实订阅链，`setValue` 之后 UI 会**立即**重建磁贴列表，
可能伴随一次布局动画。这是预期行为，与用户手动编辑磁贴时的表现一致。


---

## 二十一、★★ HC 真实实现（源码级，推翻此前假设）

> 第 15 轮。找到了 HyperChanger 的 Kotlin 源码：
> `D:\rom\hyperchanger_src\app\src\main\java\btm\m\os4\systemuihook\ControlCenterConnectivityWidgetHook.kt`（2351 行）。

### HC 不是"重排布局"，而是"弹浮层"

**核心方法 `showExpandedOverlay(card, state)` L1657：**

```kotlin
1. dismissExpandedOverlay(immediate = true)              // 先关掉旧的
2. setTileBindingsListening(cardState, true)             // 开始监听磁贴状态
3. overlayRoot = FrameLayout(context)                    // 全屏透明覆盖层
       alpha = 0f                                        // 从透明淡入
       elevation = 24dp
       点击空白 → dismissExpandedOverlay(false)
       KEYCODE_BACK → dismissExpandedOverlay(false)
4. scrollView = ScrollView(...)                          // 可滚动
5. stack = LinearLayout(VERTICAL)                        // 垂直堆叠
6. addGroupOverlayRows(...)                              // 往里塞磁贴行
7. host.addView(overlayRoot, MATCH_PARENT × MATCH_PARENT)
8. 原主面板淡出：alpha → 0, scale → 0.95, 180ms DecelerateInterpolator
```

### 浮层里的磁贴样式（`addGroupOverlayRows` L1932）

```kotlin
group.expandedRows().forEachIndexed { index, slots ->
    row = LinearLayout
    slots.forEachIndexed { column, slotIndex ->
        style = group.expandedStyles[slotIndex]        // 三种样式
        width  = if (style == PILL) totalWidth else halfWidth    // 通栏 / 半栏
        height = if (style == SQUARE) halfWidth else pillHeight  // 正方 / 药丸
        row.addView(buildExpandedXxxCard(...), LayoutParams(width, height))
    }
    stack.addView(row)
}
```

样式常量 `CcGroupExpandedStyle`：

| 样式 | 宽 | 高 |
|---|---|---|
| `PILL` | 通栏 `totalWidth` | `pillHeight` = 72dp |
| `SQUARE` | 半栏 `halfWidth` | 半栏 `halfWidth` |
| `COMPACT` | 通栏 | 72dp（紧凑） |

尺寸常量（L1709-1714）：

```kotlin
totalWidth = min(dp(344), host.width - dp(32))     // 组合卡
rowGap     = dp(12)
colGap     = dp(12)
halfWidth  = (totalWidth - colGap) / 2
pillHeight = dp(72)
```

### HC 还自己画了整个 2x2 卡片

同一文件里还有一整套自绘逻辑：

| 方法 | 作用 |
|---|---|
| `layoutConnectivityWidget` L753 | 手动 layout 整个控件 |
| `layoutWidgetChildren` L767 | 手动摆子元素 |
| `layoutCircle` L786 | 摆圆形磁贴（x, y, size, iconRatio） |
| `makeCircle` L662 | 创建圆形视图 `CircleSlotViews` |
| `ensureWidgetViews` L634 | 往卡片里塞自己的 FrameLayout |
| `colX` / `miniColX` L780/935 | 手动算列坐标（含 RTL 处理） |

**HC 基本是绕开了 HyperOS 的布局系统，自己从头画了一遍。**

### 与当前 OriginChanger 方案的对比

| | HC（浮层方案） | OriginChanger（API 重排方案） |
|---|---|---|
| 展开表现 | 弹全屏浮层，原面板淡出到 0.95 | 磁贴原地变成独立 2x1 卡片 |
| 实现手段 | 自绘 View + 手动 layout | `removeSpecsFromOuterLayout` + `addTileToOuterLayout` |
| 是否持久 | 否（关掉即恢复） | **是**（写进 `sysui_qs_tiles_layout`） |
| 磁贴外观 | 自绘（可完全照 iOS） | 系统原生磁贴 |
| 改动量 | 很大（整套绘制） | 小（几十行） |
| 风险 | 低（只加 View，不碰配置） | 中（改系统配置，但有备份） |
| 与系统一致性 | 低 | **高** |

### 为什么两者路线不同

- **HyperOS** 的 QS 布局不易从外部改写 → HC 只能自绘
- **OriginOS** 的 `MergedQSTileLayoutRepository` 提供了官方的
  `addTileToOuterLayout` / `removeSpecsFromOuterLayout` API → 可以真正改布局

所以**不是 HC 不想改布局，而是它的宿主不给这个口子**。OriginOS 这边既然有官方 API，
用原生磁贴重排比自绘浮层更贴合系统、也更容易长期维护。

### 但 HC 有几个值得借鉴的点

1. **返回键关闭** —— `setOnKeyListener` 拦 `KEYCODE_BACK`
2. **点击空白关闭** —— `overlayRoot.setOnClickListener`
3. **原面板同步淡出** —— `alpha→0, scale→0.95, 180ms Decelerate`，
   让"展开"有明确的视觉因果
4. **状态同步** —— 展开时 `setTileBindingsListening(true)`，关闭时 `false`
5. **防重入** —— 每次展开先 `dismissExpandedOverlay(immediate = true)`

### 待用户决策

以下是一个**方向选择**，需要用户确认：

| 方案 | 说明 |
|---|---|
| **A（当前已实现）** | 用 OriginOS 官方 API 重排，磁贴变独立 2x1 卡片，持久生效 |
| **B（照 HC）** | 弹浮层展示，原面板淡出，不持久 |

当前代码是 A。如果用户更想要 HC 那种"浮层铺开"的观感，需要另写一套
（工作量大，但视觉上更接近 HC / iOS）。


---

## 二十二、待命 APK 的完整性校验（部署前确认）

> 第 18 轮。设备长期离线，先把"醒来后能不能直接装"这件事确认掉。

### 校验结果（全部通过）

| 项目 | 结果 |
|---|---|
| `META-INF/xposed/java_init.list` | ✅ 存在，指向 `com.vivo.batteryhollow.OriginChangerModule` |
| `META-INF/xposed/module.prop` | ✅ 存在 |
| `META-INF/xposed/scope.list` | ✅ 存在，内容 `com.android.systemui` |
| `classes.dex` | ✅ 存在 |
| `AndroidManifest.xml` | ✅ 存在（2804 字节） |
| 签名 | ✅ `META-INF/POWERBTN.SF` + `POWERBTN.RSA` |
| APK 大小 | 189,040 字节 |

### module.prop 内容

```properties
minApiVersion=101
targetApiVersion=102
staticScope=false
description=OriginChanger: HyperChanger 控制中心适配 (面板/磁贴玻璃 + 消费链) + 镂空电池 + 网络卡片(原 qscard 已并入)
```

> `staticScope=false` → 安装后**需要在 LSPosed 里手动勾选作用域**
> （SystemUI / com.android.systemui）。如果模块"装上没反应"，先查这里。

### 作用域

```
com.android.systemui
```

只声明了 SystemUI，符合本模块所有功能（控制中心）的需求。

### 部署步骤（不需要 root）

```powershell
adb -s 10AFA72R0F0039J install -r out\OriginChanger-module.apk
# 重启一次让 LSPosed 加载新 dex
# 然后在 LSPosed 里确认 OriginChanger 已启用且作用域勾选了系统界面
```

### 一项存疑（上床前记下）

`module.prop` 里的中文描述在**某些工具读取时会显示乱码**，
但源文件本身是正确的 UTF-8（已用十六进制逐字节确认）。
这只影响 LSPosed 管理器里的描述显示，不影响功能。
如果看着别扭，可以改成纯英文，但不值得为此重新打包。

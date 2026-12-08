# MiniHub 原生级重构 — 技术方案（实施蓝图）

> 2026-12-08 · 状态：**可行性研究完成，代码未实施**
> 目标：放弃自建 View，让 vivo 系统自己的 RecyclerView 渲染二级菜单。
> 关键发现记忆：`minihub-native-architecture`

---

## 1. 架构对比

### 当前（错误，割裂）
```
MiniHub.openFrom()
  → new FrameLayout(root)
  → addView 到 NotificationShadeWindowView
  → 自己画 7 个磁贴 + 自己播动画 + 自己管状态
  → 问题：割裂、点击打架、玻璃对不上、互传软重启
```

### 目标（原生级）
```
hook SuperQSTileRepository.getTileLayoutConfig()
  → 构造 TileLayoutConfig（塞入 TileLayoutItem）
  → 系统自己的 RecyclerView 渲染
  → TileRecord.tile 是真实系统磁贴
  → 点击/状态/动画/玻璃全部原生
```

---

## 2. 已验证的类结构（dexdump 实证）

```
com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.repository.SuperQSTileRepository
  getTileLayoutConfig() : TileLayoutConfig
  reloadTileLayoutConfig() : V
  resetTileLayoutConfig() : V
  saveTileLayoutConfig() : V
  getTileSizeFromConfig(String) : TileSizeEnum

com.vivo.systemuiplugin.systemui.qs.repository.MergedQSTileLayoutRepository
  getTileLayoutConfig() : TileLayoutConfig
  saveTileLayoutConfig(TileLayoutConfig, Continuation)  // IO 协程保存

com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.model.TileLayoutConfig
  items : List<TileLayoutItem>
  getAllSpecs() : List
  getParentSpecs() / getChildSpecs() : List
  copy(List) / copy$default

com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.model.TileLayoutItem
  spec : String
  size : TileSizeEnum
  slot : TileSlot
  tileRecord : TileRecord
  childItems : List<TileLayoutItem>

com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.model.TileSizeEnum
  SIZE_1x1 / SIZE_1x1_CONNECT_GROUP_ITEM / SIZE_1x1_NO_LABEL /
  SIZE_1x1_VOLUME_GROUP_ITEM / SIZE_1x2 / SIZE_1x4 /
  SIZE_2x1 / SIZE_2x2 / SIZE_2x4
  columnSpan / heightDimenRes / bgWidthDimenRes / bgHeightDimenRes

com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.model.TileSlot
  row : int / column : int

com.vivo.systemuiplugin.android.systemui.qs.TileRecord
  callback : VivoQSTile$VivoCallback
  tile : VivoQSTile        ← 真实系统磁贴
  tileView : VivoQSTileView
  wrapperView : QSTileBridgeContainer
```

---

## 3. 实施步骤

### 步骤 1：拿到真实数据（探测，代码已写待部署）
- `TileModelProbe.java` 已写好，hook 两个 repository 的 `getTileLayoutConfig()`
- 挂到两条路径：`installHooks` 直接路径 + `PluginLoaderProbe.onPluginLoader` 延迟路径
- dump 到 `/sdcard/tile_probe.txt`
- **部署后展开控制中心即可拿到真实 items 结构**

### 步骤 2：确定构造方式
拿到探测结果后确认：
- `items` 里现在有哪些 item（spec / size / slot / tileRecord.tile 类型）
- `tileRecord` 能否复用（从现有 items 里取真实的）
- `TileSizeEnum.SIZE_1x4` / `SIZE_2x2` 对应的实际尺寸

### 步骤 3：hook 改写配置
```java
// 伪代码
hook getTileLayoutConfig():
    original = chain.proceed()
    items = original.items
    // 取真实的 tileRecord（从现有 items 里找）
    // 构造 7 个 TileLayoutItem：
    //   [0] SIZE_1x4, slot(0,0), tileRecord=wifi
    //   [1] SIZE_2x2, slot(1,0), tileRecord=bluetooth
    //   [2] SIZE_2x2, slot(1,1), tileRecord=cellular
    //   [3] SIZE_2x2, slot(2,0), tileRecord=hotspot
    //   [4] SIZE_2x2, slot(2,1), tileRecord=location
    //   [5] SIZE_1x4, slot(3,0), tileRecord=?
    //   [6] SIZE_1x4, slot(4,0), tileRecord=?
    return original.copy(newItems)
```

### 步骤 4：长按展开/收起
- 用系统自己的 `TileTransformAnimHelper` / `Tile2x1Animator`
- 或 hook `getTileLayoutConfig` 根据展开状态返回不同配置

### 步骤 5：删除自建层
- 删除 `MiniHub.openFrom` 的 addView
- 删除 `computeSlotRects` / `makeTile` / `makeIconView` 等自建逻辑
- 保留设置持久化（order/enabled）

---

## 4. 待解决的关键问题

1. **tileRecord 来源**：互传、飞行、定位是否有现成的 VivoQSTile 实例？
   - 如果没有，需要 hook `VivoQSTile` 创建或复用其他 tile
2. **触发时机**：`getTileLayoutConfig()` 何时被调用？改完后是否需要 `reloadTileLayoutConfig()`
3. **两个 repository**：SuperQS 和 Merged 都要 hook 吗？当前设备用哪个？
   - 探测会告诉我们（`tile_probe.txt` 里 repo 字段）
4. **长按展开的入口**：MiniHub 现在是 `br_container` 长按；改模型后入口在哪？

---

## 5. 风险与纪律

- ⚠️ 曾因 hook `VivoShareController` 调 `toggleVivoShare()` 导致软重启
  → **绝不再调未知的系统私有方法**，只改数据模型
- ⚠️ 两次 SystemUI 重启间隔 ≥90 秒
- ⚠️ 改一次 = 部署一次 = 验证一次
- 用户要求：**写完前不上机**（当前遵守中）

---

## 6. 当前代码状态

- ✅ `TileModelProbe.java` 已创建（只读探测）
- ✅ 已挂到 `BatteryHollowModule.installHooks` + `PluginLoaderProbe.onPluginLoader`
- ✅ 编译通过（276087 字节）
- ⏸️ **未部署**（遵守用户要求）
- 📋 下一步：部署探测版 → 拿 `/sdcard/tile_probe.txt` → 确定构造方式

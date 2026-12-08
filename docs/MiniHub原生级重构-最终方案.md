# MiniHub 原生级重构 — 最终方案（jadx 源码实证版）

> 2026-12-08 · jadx 反编译本地 dex 后定稿
> 状态：**研究完成，代码未实施，未上机**
> 记忆：`minihub-native-architecture`

---

## 1. 一句话结论

**不需要 hook、不需要自建 View：vivo 把整个磁贴布局存在 `Settings.Secure["super_qs_tiles"]` 的 JSON 里，系统自己读它渲染。改这个 JSON = 原生级布局。**

而且系统原生就有 `recycle_group`（1x4 通栏 + childItems 1x1 小磁贴）——这就是"二级菜单容器"的原生实现。

---

## 2. 源码实证（jadx 输出在 build/jadx_out/sources）

### 2.1 配置读写（`SuperQSTileRepository.java`）

```java
// 读
String json = SettingsUtils.Secure.getString(ctx, "super_qs_tiles", "");
TileLayoutConfig config = jsonToTileLayoutConfig(json);   // Gson: {"items":[...]}

// 写（立即生效）
SettingsUtils.Secure.putString(ctx, "super_qs_tiles", gson.toJson(config));
_tileLayoutConfigFlow.setValue(config);   // StateFlow 触发 UI 重绘
```

方法：`loadTileLayoutConfig()` / `persistConfig(config)` / `saveTileLayoutConfig(config, boolean)` / `reloadTileLayoutConfig()` / `updateCacheOnly(config)`

### 2.2 默认布局（`QSTileConstant.buildTileSlots`）

```
connect_group      (0,0)  SIZE_2x2    ← 连接区卡
volume_seek_bar    (0,2)  SIZE_2x1
volume_group       (2,0)  / silent_mode (2,0)
focus_mode         (2,2)  / dnd (2,2)
recycle_group      (3,0)  SIZE_1x4    ← 二级菜单容器（原生就有！）
```

### 2.3 spec → 尺寸（`fixDefaultTile`）

```
connect_group / music / iot / recycle_group → SIZE_1x4 或 2x2
volume_seek_bar / light_seek_bar            → SIZE_2x1
其它普通 tile（wifi/bluetooth/...）          → SIZE_1x2
```

### 2.4 数据模型

```
TileLayoutConfig { List<TileLayoutItem> items; }
TileLayoutItem {
  String spec;
  TileSizeEnum size;      // SIZE_1x1/1x2/2x1/2x2/1x4/2x4
  TileSlot slot;          // row, column
  TileRecord tileRecord;  // 真实系统磁贴（点击/状态原生）
  List<TileLayoutItem> childItems;  // recycle_group 的子磁贴
}
TileSizeEnum 构造: (rowSpan, columnSpan, widthDimenRes, heightDimenRes, ...)
```

### 2.5 recycle_group = 二级菜单

`TileLayoutConfig.hasChildRecyclerView()` / `getChildSpecs()` / `getChildRecyclerViewIndex()` 都围绕 `spec == "recycle_group"`。

`createDefaultConfig()`：
```java
if (spec.equals("recycle_group")) {
    TileLayoutItem item = new TileLayoutItem("recycle_group", SIZE_1x4, slot, ...);
    // childItems 来自 context.getString(1997736777) 逗号分隔
    item.setChildItems(childItems);   // 每个 child SIZE_1x1
}
```

---

## 3. 实施方案（从轻到重）

### 方案 A：只改 JSON（最轻，先试）

1. 用 root 读当前配置：
   ```bash
   settings get secure super_qs_tiles
   ```
2. 用 Gson 结构解析，改 `items`：
   - 前 3 个：wifi / bluetooth / cellular（用系统 spec）
   - `recycle_group` 的 `childItems` 改成我们要的 4 个
3. 写回：
   ```bash
   settings put secure super_qs_tiles '<json>'
   ```
4. 触发 `reloadTileLayoutConfig()`（或直接等系统重启读）

**优点**：零代码 hook，系统完全原生渲染，点击/状态/动画全原生。
**风险**：改错 JSON 可能导致控制中心布局异常（可备份恢复）。

### 方案 B：hook `getTileLayoutConfig`（中等）

如果改 JSON 不生效（因为有 StateFlow 缓存），hook `getTileLayoutConfig()` 返回我们构造的 config，并调 `updateCacheOnly()`。

### 方案 C：复用 recycle_group 的展开机制

长按 `recycle_group` 时，让 childItems 从 1x1 展开成 2x2/1x4——用系统自己的 `TileTransformAnimHelper` / `Tile2x1Animator`，动画完全原生。

---

## 4. 第一步行动（等你批准）

1. 备份当前配置：`settings get secure super_qs_tiles > /sdcard/super_qs_tiles.bak`
2. dump 当前 JSON，看真实 items 结构
3. 构造新 JSON（7 个位置 + recycle_group childItems）
4. 写回并截图验证

**全程只改 Settings.Secure 一个键，不动代码、不自建 View。**

---

## 5. 需要你确认

- 是否批准按方案 A 开始（改 JSON）？
- 改之前我**不会上机**，等你明确说开始。

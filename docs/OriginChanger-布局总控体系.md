# 控制中心布局总控体系（核心架构）

分析对象：`SystemUIPlugin.apk` / OriginOS 7 / iQOO 15
日期：2026-12-05

---

## 一、布局总控：QSPanelGridConfig

`com.vivo.systemuiplugin.android.systemui.qs.utils.QSPanelGridConfig`

这是一个**全局静态配置类**，是所有布局计算的单一数据源：

```java
public static int   gridWidth;       // 网格总宽
public static float columnWidthPx;   // 列宽（自动计算）
public static float columnGapPx;     // 列间距
public static int   rowHeightPx;     // 行高
public static float rowGapPx;        // 行间距
```

全部带 `public static` setter。

**读取方**（说明它的全局性）：
| 类 | 用途 |
|---|---|
| `FlowItemResizeSizeResolver` | 部件尺寸解析 |
| `DragOverlayManager` | 拖拽覆盖层坐标 |
| `LibraryDragFacade` | 拖拽库坐标 |
| `Tile2x1BridgeContainer` | 2x1 容器尺寸 |

---

## 二、赋值逻辑（VivoQSFragment）

smali 实证（`VivoQSFragment` line 11820-11914）：

```java
gridWidth = mExpandedQSRecyclerView.getWidth()
            - getPaddingLeft() - getPaddingRight()

columnGapPx = QSItemDecoration.getHorizontalSpacing()
rowGapPx    = QSItemDecoration.getVerticalSpacing()
rowHeightPx = QsUtils.getFixedDimensionPixelSize(0x77071d3f)
              // 0x77071d3f = vivo_qs_grid_1x1_height = 66dp

columnWidthPx = (gridWidth - 3.0f * columnGapPx) / 4.0f
```

**列宽是自动算出来的，不是硬编码。**

---

## 三、验算

用 vivo 实测值（density 4.0）：

| 参数 | 值 |
|---|---|
| gridWidth | 1216px = 304dp |
| columnGapPx | 80px = 20dp（`grid_horizontal_spacing`） |
| rowGapPx | 24px = 6dp（`grid_vertical_spacing`） |
| rowHeightPx | 264px = 66dp（`vivo_qs_grid_1x1_height`） |
| **columnWidthPx** | **(1216 - 3×80) / 4 = 244px = 61dp** |

**但实测部件宽是 224px = 56dp**，与计算列宽差 **20px = 5dp**。

说明 `columnWidthPx` 与部件实际宽度之间还有一层扣减
（可能是每列左右各扣 2.5dp 作为物理间隙）。
这一层映射未完全确认，是后续可深入的点。

---

## 四、完整的尺寸链路

```
QSPanelGridConfig（全局布局参数）
    ↓
TileSizeEnum（部件枚举，持有 dimen 资源 id）
    ↓
QsUtils.getFixedDimensionPixelSize(resId)     ← 拦截点 A（已验证有效）
    ↓
SizeSpec(widthPx, heightPx, tileSize, ordinalIndex)
    ↓
ResizableContainerView.dimensionWidths / dimensionHeights
    ↓
部件实际宽高
    ↓
onLayout → setProgressViewSize / icon 定位（自适应）
```

**上游**还有：
```
VivoQSFragment  →  设置 QSPanelGridConfig（拦截点 B，未验证）
QSItemDecoration → 提供 horizontalSpacing / verticalSpacing
```

---

## 五、两条可用的调整路径

### 路径 A：拦截 `QsUtils.getFixedDimensionPixelSize`（已验证）

- **状态**：已用于滑条，244→249px 生效
- **能力**：精确控制每个部件的像素尺寸
- **范围**：只改部件本身大小，不改网格排布
- **风险**：低，不影响拖拽/编辑态

### 路径 B：直接设置 `QSPanelGridConfig` 字段（未验证）

- **状态**：仅静态分析，无设备验证
- **能力**：一次性控制整体排布（列宽/间距/行高/网格宽）
- **范围**：影响所有布局计算，包括拖拽坐标
- **风险**：`columnWidthPx` 与部件尺寸有间接映射（20px 差值未解释），
  需实测校准；可能影响拖拽/编辑态坐标

**当前选择路径 A**，因为：
1. 已设备验证通过
2. 路径 B 的映射关系未确认，无设备时无法校准
3. A 不会破坏拖拽/编辑态

---

## 六、资源 id 速查

| 资源名 | ID | 值 |
|---|---|---|
| `vivo_qs_grid_1x1_height`（行高） | `0x77071d3f` | 66dp |
| `vivo_qs_grid_empty_placeholder_height` | — | 92dp |
| `vivo_qs_grid_fading_edge_height` | — | 72dp |
| `vivo_super_qs_grid_horizontal_spacing` | `0x77071f55` | 20dp |
| `vivo_super_qs_grid_vertical_spacing` | `0x77071f56` | 6dp |
| `vivo_qs_center_content_width` | `0x77071cca` | 360dp |
| `vivo_super_qs_tile_size_1x1_width` | `0x77071fe4` | 56dp |
| `vivo_super_qs_tile_size_1x1_height` | `0x77071fdf` | 74dp |
| `vivo_super_qs_tile_size_2x1_width` | `0x77071fea` | 56dp |
| `vivo_super_qs_tile_size_2x1_height` | `0x77071fe9` | 132dp |
| `vivo_super_qs_tile_size_2x2_width` | `0x77071fec` | 132dp |
| `vivo_super_qs_tile_size_2x2_height` | `0x77071feb` | 132dp |

---

## 七、与 iOS 的关系

iOS 也是 4 列栅格，但参数不同：

| | iOS 26 | vivo 原生 |
|---|---|---|
| 屏宽 | 393pt | 360dp |
| 边距 | 38pt × 2 | (304-284)/2 = 10dp |
| 列宽 | 68pt | 61dp（计算）/ 56dp（实测） |
| 列间距 | 15pt | 20dp |
| 行高 | 68pt（1x1）/ 36.3pt（1x2） | 66dp |
| 行间距 | 78pt | 6dp |

**核心差异**：iOS 是「小行高 + 大行距」，vivo 是「大行高 + 小行距」。

这也是为什么直接照搬 iOS 的间距会出问题 —— 两套系统的行高定义完全不同。

---

## 八、重要修正：两条尺寸路径并存

进一步追踪 `FlowItemResizeSizeResolver` 的调用方，发现它**只用于特定容器**：

```
调用方                        容器类型
────────────────────────────────────────────
IotBridgeContainer            IoT 设备容器
EditableBridgeContainer       可编辑容器
ResizableFlowItemContainer    可缩放容器
FlowItemResizeDelegate        缩放委托
```

**普通部件（滑条、磁贴、大卡）不走这条路。**

### 两类部件，两条路径

| 部件类型 | 尺寸来源 | 例子 |
|---|---|---|
| **普通部件** | `TileSizeEnum` → `QsUtils.getFixedDimensionPixelSize(resId)` | 滑条、磁贴、大卡、媒体卡 |
| **可缩放部件** | `QSPanelGridConfig.columnWidthPx` 算式 | IoT 设备卡、可编辑容器 |

### 算式分支（`FlowItemResizeSizeResolver` line 542-593）

```java
if (columnWidthPx > 0 && columnGapPx >= 0) {
    width = round(n * columnWidthPx + (n-1) * columnGapPx);
} else {
    width = QsUtils.getFixedDimensionPixelSize(tileSize.widthDimenRes);
}
```

### 这解释了之前所有的困惑

1. **滑条改资源值有效** —— 它走普通路径
2. **改 `QSPanelGridConfig` 对滑条无效** —— 滑条不读这个
3. **`columnWidthPx` 算出来 244px 但部件是 224px** —— 因为滑条根本没用 `columnWidthPx`，
   224px 直接来自 `vivo_super_qs_tile_size_2x1_width = 56dp`

**所以那 20px 差值不是"未解之谜"，而是两种路径本来就不交叉。**
之前的记录已修正。

### 对后续调整的意义

- 要改**滑条/磁贴/大卡/媒体卡** → 走路径 A（拦截 `getFixedDimensionPixelSize`），已验证
- 要改**IoT 设备卡 / 可缩放容器** → 走路径 B（`QSPanelGridConfig`）
- 两者互不干扰，可以分别调整

---

## 九、按部件确认走哪条路径

追踪 `setSupportSizes` / `setResolvedSupportSizes` 的调用方，可以确定每个部件实际用哪条路径：

| 类 | 调用 | 部件 | 走的路径 |
|---|---|---|---|
| `VivoQsMixMusicContainer:799` | `setSupportSizes(SIZE_2x2)` | **媒体卡** | **B（算式）** |
| `VivoQSIOTContainer:563` | `setSupportSizes(...)` | IoT 设备卡 | B |
| `FlowItemResizeSizeResolver:191` | `setResolvedSupportSizes(...)` | 通用填充 | B |

### 媒体卡是 ResizableContainerView 的子类

```
VivoQsMixMusicContainer  extends  ResizableContainerView
```

而 `ResizableContainerView` 的尺寸来自 `supportSizes` → `SizeSpec.widthPx`
→ `FlowItemResizeSizeResolver.resolve()` → `columnWidthPx` 算式。

**实测更正（2026-12-05 下午）**：此前推断「给媒体卡设 `SIZE_2x2` 资源值不会生效」，
这个结论过强。实际部署 `tile_2x2_width 528px -> 553px` 后，
**连接卡和媒体卡都变大了**。

说明媒体卡在正常运行时**也会读取这个资源值**，只是 `ResizableContainerView`
的算式在某些路径上会覆盖/补充它。两者关系比「互斥」更复杂，
更准确的描述是「媒体卡同时受资源值和算式影响」。

### 修正后的完整分类

| 部件 | 基类 | 路径 | 改法 |
|---|---|---|---|
| 滑条 | `VivoQsSeekBar` | **A** 资源 | 拦截 `getFixedDimensionPixelSize` |
| 普通磁贴 | `VivoSuperQSTileViewImpl` | **A** 资源 | 同上 |
| 连接卡内小磁贴 | — | **A** 资源 | 同上 |
| **媒体卡** | `ResizableContainerView` | **B** 算式 | 改 `QSPanelGridConfig` |
| IoT 设备卡 | `ResizableContainerView` | **B** 算式 | 改 `QSPanelGridConfig` |

### 结论

我之前在 `CcGridTuner` 里给 `SIZE_2x2`（媒体卡）配的目标值 138.3dp
**不会生效**，因为媒体卡不走资源路径。

要改媒体卡，必须走路径 B：设置 `QSPanelGridConfig.columnWidthPx` 等字段。
而路径 B 影响所有可缩放部件，需要设备验证。

**因此 `ENABLE_TILE_2X2` 保持关闭是正确的** —— 打开也不会有效果。
这个发现避免了一次无效改动。

---

## 十、连接中心组件的尺寸路径

### 连接中心的类层次

```
VivoSuperQSConnectGroupTileViewImpl
  extends VivoSuperQSGroupTileViewImpl
    extends VivoBaseQSTileViewImpl
```

这条链上**没有**引用任何尺寸资源，说明连接中心的整体尺寸由子磁贴撑开
（实测 `lp=-2x-2`，即 wrap_content）。

### 子磁贴走路径 A

`VivoSuperQSGroupItemTileViewImpl$$ExternalSyntheticLambda1` 里：

```smali
const p0, 0x77071fdd                                    # 宽 = 46dp
invoke-static {p0}, QsUtils;->getFixedDimensionPixelSize(I)I
```

即连接中心里的小磁贴通过 `QsUtils.getFixedDimensionPixelSize` 取尺寸，
**走路径 A，可以被拦截。**

对应资源：

| 资源 | ID | 值 |
|---|---|---|
| `vivo_super_qs_tile_size_1x1_connect_group_item_width` | `0x77071fdd` | 46dp |
| `vivo_super_qs_tile_size_1x1_connect_group_item_height` | `0x77071fdc` | 46dp |
| `..._with_desc_icon_width` | — | 26dp |

### 其他使用 `SIZE_1x1_CONNECT_GROUP_ITEM` 的类

| 类 | 用途 |
|---|---|
| `BaseDetailLayout` | 详情页布局 |
| `QSConnectGroupTileInteractor` | 连接组交互 |
| `DragManager` | 拖拽 |
| `ConnectGroupEditViewModel` | 编辑态 ViewModel |

**注意**：编辑态（`ConnectGroupEditViewModel`）也用同一尺寸，
所以改 `0x77071fdd/0x77071fdc` 会同时影响普通态和编辑态 —— 这是一致的，不会跳变。

### 完整部件路径总表（最终版）

| 部件 | 尺寸来源 | 路径 | 可否用 CcGridTuner 改 |
|---|---|---|---|
| 音量/亮度滑条 | `0x77071fea/fe9` | A | ✅ 已改并验证 |
| 普通磁贴 | `0x77071fe4/fdf` | A | ✅ 可改（未启用） |
| 1x2 胶囊 | `0x77071fe8/fe5` | A | ✅ 可改（未启用） |
| **连接中心内小磁贴** | `0x77071fdd/fdc` | A | ✅ 可改（未接入） |
| 媒体卡 | `columnWidthPx` 算式 | B | ❌ 需改 QSPanelGridConfig |
| IoT 设备卡 | `columnWidthPx` 算式 | B | ❌ 需改 QSPanelGridConfig |

### iOS 对照

连接中心在 iOS 里没有直接对应物。最接近的是左侧的 2x2 连接组大卡：

- iOS 2x2 卡：453×453px = 151×151pt（占屏 38.42% × 17.72%）
- vivo 连接中心：整条 304×56dp 横向胶囊

**形态差异较大**：iOS 是方形 2x2 网格，vivo 是横向长条。
这不是尺寸问题，是布局结构不同，不宜强行对齐。

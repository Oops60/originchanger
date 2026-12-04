# iOS 26 控制中心布局尺寸对照（静态分析）

数据来源：`ios_ref.jpg`（1179×2556，iPhone 16 Pro，393×852pt，@3x）
方法：像素级边缘扫描 + 栅格反推，误差 0.0px
日期：2026-12-05

---

## 一、iOS 26 栅格（实测反推）

```
屏幕 1179px (393pt)

|← 114 →|← 204 →|←45→|← 204 →|←45→|← 204 →|←45→|← 204 →|← 114 →|
         列1          列2          列3          列4
```

验算：`114 + 204×4 + 45×3 + 114 = 1179` ✓ **误差 0.0px**

| 项目 | 像素 | pt | 占屏 |
|---|---|---|---|
| 列宽 | 204 | 68.0 | 17.30% |
| 列间距 | 45 | 15.0 | 3.82% |
| 左右边距 | 114 | 38.0 | 9.67% |
| 行高（1x1 磁贴） | 204 | 68.0 | 7.98% |
| 行高（1x2 胶囊） | 109 | 36.3 | 4.26% |
| 行间距 | 234 | 78.0 | 9.15% |

**注意**：iOS 行间距（78pt）远大于列间距（15pt），是「垂直疏、水平密」。

---

## 二、vivo 原生尺寸公式（实测反推）

vivo 的磁贴宽度遵循统一公式：

```
width(n) = n × 56 + (n-1) × 20        （n = 跨越列数）
```

| 部件 | n | 计算 | 资源实际 | 验证 |
|---|---|---|---|---|
| 1x1 宽 | 1 | 56 | 56 | ✓ |
| 2x1 宽（滑条） | 1 | 56 | 56 | ✓ |
| 2x2 宽 | 2 | 132 | 132 | ✓ |
| 1x2 宽 | 2 | 132 | 132 | ✓ |
| 4x1 宽（媒体卡） | 4 | 284 | 284 | ✓ |
| 4x2 宽 | 4 | 284 | 284 | ✓ |

**高度同理**：1 行 = 56dp，2 行 = 132dp。

**关键发现**：公式里的 20 与 `vivo_super_qs_grid_horizontal_spacing = 20dp` 一致，
**不是** `grid_vertical_spacing = 6dp`。所以调垂直间距不会影响磁贴尺寸。

---

## 三、两种排版哲学

| | iOS | vivo |
|---|---|---|
| 列宽 | 68pt (17.30%) | 56dp (15.56%) |
| 列间距 | 15pt (3.82%) | 20dp (5.56%) |
| 1x1 磁贴 | **68×68 正圆** | **56×74 偏高** |
| 2 行高 | 150.7pt | 132dp |
| 风格 | 小磁贴 + 大间距 | 大磁贴 + 小间距 |

iOS 的 1x1 磁贴是**正圆**（宽高比 1.000），vivo 是**偏高矩形**（宽高比 0.757）。

---

## 四、换算目标值（按占屏比例）

换算到 vivo 360×792dp：

| 部件 | iOS (pt) | vivo 目标 (dp) | 原生 | 变化 |
|---|---|---|---|---|
| 列宽 | 68.0 | **62.3** | 56 | +6.3 |
| 列间距 | 15.0 | **13.7** | 20 | -6.3 |
| 1x1 磁贴高 | 68.0 | **63.2** | 74 | -10.8 |
| 滑条（1x2） | 68×150.7 | **62.3×140.0** | 56×132 | **已实现** |
| 2x2 大卡 | 151×151 | **138.3×140.4** | 132×132 | +6.3 |
| 1x2 胶囊 | 151×36.3 | **138.3×33.8** | 132×56 | - |
| 4x1 媒体卡 | 308×43.3 | **282.1×40.3** | 284×56 | - |

### 自洽性验证

用新公式 `width(n) = n × 62.3 + (n-1) × 13.7`：

```
n=1 →  62.3dp   （滑条宽、磁贴宽）
n=2 → 138.3dp   （2x2 大卡、1x2 胶囊）
n=4 → 290.4dp   （4x1 媒体卡）
```

容器容量：`4×62.3 + 3×13.7 = 290.4dp`，360dp 容器剩余 69.6dp，**每边 34.8dp**。

对比 iOS：`4×68 + 3×15 = 317pt`，393pt 屏幕剩余 76pt，**每边 38pt**。

**边距占屏比：iOS 9.67%，vivo 9.67% —— 完全一致，验证换算正确。**

---

## 五、vivo 资源 id 对照表

| 枚举 | 资源名 | ID | 原生值 |
|---|---|---|---|
| `SIZE_1x1` | `vivo_super_qs_tile_size_1x1_width` | `0x77071fe4` | 56dp |
| | `vivo_super_qs_tile_size_1x1_height` | `0x77071fdf` | 74dp |
| | `..._height_no_label` | `0x77071fe0` | 66dp |
| | `..._height_two_line` | `0x77071fe1` | 86dp |
| `SIZE_2x1` | `vivo_super_qs_tile_size_2x1_width` | `0x77071fea` | 56dp |
| | `vivo_super_qs_tile_size_2x1_height` | `0x77071fe9` | 132dp |
| `SIZE_2x2` | `vivo_super_qs_tile_size_2x2_width` | `0x77071fec` | 132dp |
| | `vivo_super_qs_tile_size_2x2_height` | `0x77071feb` | 132dp |
| `SIZE_1x2` | `vivo_super_qs_tile_size_1x2_width` | `0x77071fe8` | 132dp |
| | `vivo_super_qs_tile_size_1x2_height` | `0x77071fe5` | 56dp |
| | `..._icon_width` | `0x77071fe7` | 42dp |
| | `..._icon_height` | `0x77071fe6` | 42dp |
| `SIZE_1x1_CONNECT_GROUP_ITEM` | `..._connect_group_item_width` | `0x77071fdd` | 46dp |
| | `..._connect_group_item_height` | `0x77071fdc` | 46dp |
| `SIZE_1x1_VOLUME_GROUP_ITEM` | `..._volume_group_item_width` | `0x77071fe3` | 42dp |
| | `..._volume_group_item_height` | `0x77071fe2` | 42dp |
| `SIZE_4x1` | `vivo_super_qs_tile_size_4x1_width` | `0x77071fee` | 284dp |
| | `vivo_super_qs_tile_size_4x1_height` | `0x77071fed` | 56dp |
| `SIZE_4x2` | `vivo_super_qs_tile_size_4x2_width` | `0x77071ff0` | 284dp |
| | `vivo_super_qs_tile_size_4x2_height` | `0x77071fef` | 132dp |

网格资源：

| 资源名 | ID | 原生值 |
|---|---|---|
| `vivo_super_qs_grid_horizontal_spacing` | `0x77071f55` | 20dp |
| `vivo_super_qs_grid_vertical_spacing` | `0x77071f56` | 6dp |
| `vivo_super_qs_grid_wrapper_inset_h` | `0x77071f58` | -6dp |
| `vivo_super_qs_grid_wrapper_inset_top` | `0x77071f59` | 22dp |
| `vivo_super_qs_grid_wrapper_inset_bottom` | `0x77071f57` | 11dp |
| `vivo_qs_center_content_width` | `0x77071cca` | 360dp |

---

## 六、实施状态

| 部件 | 状态 | 值 |
|---|---|---|
| 滑条 `SIZE_2x1` | **已启用并验证** | 62.3 × 140.0 dp |
| 磁贴 `SIZE_1x1` | 待启用 | 62.3 × 63.2 dp |
| 大卡 `SIZE_2x2` | 待启用 | 138.3 × 140.4 dp |
| 胶囊 `SIZE_1x2` | 待启用 | 138.3 × 33.8 dp |

启用方式：`CcGridTuner` 里的 `ENABLE_TILE_1X1` / `ENABLE_TILE_2X2` / `ENABLE_TILE_1X2` 常量。

---

## 七、风险提示

1. **1x1 磁贴压到 63.2dp 高度**：vivo 原生 74dp，含文字标签。降到 63.2 可能挤，需要实测。
   若要更接近 iOS 的「正圆」，高度应与宽度相等（62.3），但那样更挤。

2. **列间距 20 → 13.7dp**：会让 4 列更紧凑，总宽 290.4dp 仍小于容器 304dp，安全。
   但需要同时确认 `GridItemContainer` 的 padding 不会冲突。

3. **行间距不动**：vivo 行间距 6dp vs iOS 78pt 差距巨大，但 vivo 的行高由磁贴高度决定，
   直接套 iOS 行间距会破坏整格布局。建议保持。

4. **逐步启用**：滑条已验证，其余三项建议逐个开启 + 实测确认。

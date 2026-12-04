# OriginChanger 研究总览（2026-12-05 夜间静态分析）

设备离线期间，基于 `SystemUIPlugin.apk` 反编译产物 + iOS 参照截图做的完整静态研究。

---

## 已完成的改动（设备验证通过）

### 滑条尺寸：56×132dp → 62.3×140dp

| | 占屏宽 | 占屏高 |
|---|---|---|
| iOS 26 实测 | 17.30% | 17.68% |
| **vivo 现在** | **17.30%** | **17.68%** |

**实现方式**：拦截 `QsUtils.getFixedDimensionPixelSize(0x77071fea / 0x77071fe9)`。

**部署日志确认**：
```
tile_2x1_width  224px -> 249px
tile_2x1_height 528px -> 560px
```

**其余改动全部恢复官方原样**（网格宽度、间距、连接中心位移、padding、图标缩放均已关闭）。

---

## 核心架构发现

### 1. 尺寸的唯一源头：TileSizeEnum

```java
getWidthPx()  → QsUtils.getFixedDimensionPixelSize(widthDimenRes)
getHeightPx() → QsUtils.getFixedDimensionPixelSize(heightDimenRes)
```

尺寸**每次布局都从资源重新读取**，所以改 `LayoutParams` 一定被覆盖。
这解释了本次会话中多次「日志说改了、屏幕没变」的现象。

### 2. 两条尺寸路径并存

| 路径 | 尺寸来源 | 适用部件 |
|---|---|---|
| **A** | `TileSizeEnum` 资源 → `getFixedDimensionPixelSize` | 滑条、磁贴、1x2 胶囊、连接中心小磁贴 |
| **B** | `QSPanelGridConfig.columnWidthPx` 算式 | 媒体卡、IoT 设备卡 |

**媒体卡是路径 B**（`VivoQsMixMusicContainer extends ResizableContainerView`），
给 `SIZE_2x2` 设资源值对它**无效**。这一发现避免了一次无效改动。

### 3. 布局总控：QSPanelGridConfig

```java
gridWidth, columnWidthPx, columnGapPx, rowHeightPx, rowGapPx
```

由 `VivoQSFragment` 赋值，被所有布局与拖拽代码读取。
其中 `columnWidthPx = (gridWidth - 3*columnGapPx) / 4` 是**算出来的**。

### 4. vivo 尺寸公式

```
width(n) = n*56 + (n-1)*20        （n = 跨越列数）
  n=1 → 56     n=2 → 132     n=4 → 284
```

公式里的 20 对应 `grid_horizontal_spacing`，**不是** `grid_vertical_spacing(6dp)`。
所以调垂直间距不会改变磁贴尺寸。

---

## iOS 布局几何（实测反推，误差 0.0px）

```
4 列 × 204px + 3 间距 × 45px + 左右边距 × 114px = 1179px  ✓
```

| 项目 | iOS | 占屏 | vivo 目标 |
|---|---|---|---|
| 列宽 | 68pt | 17.30% | 62.3dp |
| 列间距 | 15pt | 3.82% | 13.7dp |
| 边距 | 38pt | 9.67% | 34.8dp |
| 行高(1x1) | 68pt | 7.98% | 63.2dp |
| 行高(1x2) | 36.3pt | 4.26% | 33.8dp |
| 行间距 | 78pt | 9.15% | — |

**自洽验证**：vivo 用新公式 `width(n) = n×62.3 + (n-1)×13.7` 后，
边距占屏 9.67%，与 iOS 的 9.67% 完全一致。

---

## 圆角体系（形状已一致）

| 控件 | iOS 规则 | vivo 现状 |
|---|---|---|
| 横向胶囊（滑条/媒体卡/Focus） | r = 高/2 | ✅ 一致 |
| 正圆磁贴（1x1） | r = 宽/2 | ✅ 一致 |
| 大圆角卡（2x2） | 固定 ~38pt | 接近 |

**结论**：形状体系两边一致，差异只在尺寸。所以只需调尺寸，形状自动正确。

---

## 代码状态

`CcGridTuner.java` 已接入全部部件，用开关分批验证：

```java
ENABLE_TILE_2X1  = true    // 滑条 62.3×140dp   ✅ 已验证
ENABLE_TILE_1X1  = false   // 磁贴 62.3×63.2dp
ENABLE_TILE_1X2  = false   // 胶囊 138.3×33.8dp
ENABLE_CG_ITEM   = false   // 连接中心小磁贴 51.2dp
ENABLE_TILE_2X2  = false   // ⚠️ 无效（媒体卡走路径 B）
```

---

## 待设备验证的下一步

1. **磁贴 1x1**（`ENABLE_TILE_1X1 = true`）
   62.3×63.2dp。风险：vivo 原生 74dp 含文字标签，压到 63.2 可能挤。

2. **连接中心小磁贴**（`ENABLE_CG_ITEM = true`）
   46→51.2dp。连带连接中心整体变大（它是 wrap_content）。

3. **媒体卡** —— 需要走路径 B，改 `QSPanelGridConfig`。
   这条路完全未验证，且会影响所有可缩放部件，需谨慎。

4. **网格容器宽度**（`CcGridWidth`）
   释放 `FadingEdgeNestedScrollLayout` 的 112px 边距，让每列 76dp→90dp。
   已验证有效，但当前关闭（因为会让部件间距变大而部件本身不变）。

---

## 文档索引

| 文档 | 内容 |
|---|---|
| `OriginChanger-尺寸体系静态分析.md` | TileSizeEnum 链路、历史失败复盘 |
| `OriginChanger-布局总控体系.md` | QSPanelGridConfig、两条路径、部件分类 |
| `OriginChanger-iOS布局尺寸对照.md` | iOS 栅格实测、换算目标、圆角体系 |

---

## 一条重要教训

本次会话多次出现「日志显示改动成功，屏幕没有变化」，根因有两个：

1. **编译静默失败** —— `build.ps1` 中文输出是乱码，用 grep 匹配错误关键词匹配不到；
   `androidx.constraintlayout` 缺包导致编译失败，但看起来像成功。
   → 现已改为检查 `javac ʧ��` 和退出码。

2. **改错了层** —— 尺寸每次布局从资源重读，改 `LayoutParams` 必被覆盖。
   → 必须改在 `getFixedDimensionPixelSize` 这个出口。

**判断改动是否生效，只能看实际渲染结果，不能看日志。**

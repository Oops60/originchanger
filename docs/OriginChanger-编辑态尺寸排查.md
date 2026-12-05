# 编辑态尺寸回退：完整排查（第二轮，静态分析）

日期：2026-12-05
状态：**已定位到根因方向，但仍需真机验证**

---

## 一、现象（uiautomator 实测）

| 部件 | 普通态 | 编辑态 |
|---|---|---|
| 滑条 | 249×560 px | **224×560 px** |
| 2x2 卡 | 553×562 px | **528×562 px** |
| 1x2 胶囊 | 553×248 px | **528×248 px** |

**规律：宽度回退到原生值，高度保持不变。**

---

## 二、重大发现：TileSizeEnum 有两个同名类

```
com.vivo.systemuiplugin.systemui.qs.data.model.TileSizeEnum
    只有 3 个常量：SIZE_2x1, SIZE_4x1, SIZE_4x2

com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.model.TileSizeEnum
    9 个常量（真正在用的）
```

**之前只按名字找，容易混淆。** 完整的 vivoqscenter 版资源表：

| 枚举 | widthDimenRes | heightDimenRes | 宽 | 高 |
|---|---|---|---|---|
| `SIZE_1x1_VOLUME_GROUP_ITEM` | `0x77071fe3` | `0x77071fe2` | 42dp | 42dp |
| `SIZE_1x1_CONNECT_GROUP_ITEM` | `0x77071fdd` | `0x77071fdc` | 46dp | 46dp |
| `SIZE_1x1` | `0x77071fe4` | `0x77071fdf` | 56dp | 74dp |
| `SIZE_1x1_NO_LABEL` | `0x77071fe4` | `0x77071fe3` | 56dp | 42dp |
| `SIZE_1x2` | `0x77071fe8` | `0x77071fe5` | 132dp | 56dp |
| `SIZE_2x1` | `0x77071fea` | `0x77071fe9` | 56dp | 132dp |
| `SIZE_2x2` | `0x77071fec` | `0x77071feb` | 132dp | 132dp |
| `SIZE_1x4` | `0x77071fee` | `0x77071fed` | 284dp | 56dp |
| `SIZE_2x4` | `0x77071ff0` | `0x77071fef` | 284dp | 132dp |

---

## 三、编辑态的布局真正由谁控制

### 3.1 布局管理器

主网格 `rvFirst` 的 LayoutManager 是 **`FlowLayoutManager`**（不是
`SpringGridLayoutManager`，后者只用于每行的 `GridHolderWrapperView` 内部）。

```
VivoSuperQSContainer
├── rvFirst : QSRecycleView          ← 普通态和编辑态是同一个实例
│   └── firstLayoutManager : FlowLayoutManager
│       ├── columnCount : I          ← 列数（4 或 6）
│       ├── cellHeight  : I          ← 格子高度
│       └── isEditMode  : Z          ← 编辑态标志
└── rvFirstContainer : FadingEdgeNestedScrollLayout
```

### 3.2 cellHeight 的来源

`VivoSuperQSContainer.updateLayoutParams$1$1()`（smali L11642 起）：

```java
v2 = getFixedDimensionPixelSize(SIZE_1x2.heightDimenRes)            // 56dp
v6 = getFixedDimensionPixelSize(SIZE_1x2.heightDimenRes)            // 56dp
v7 = getFixedDimensionPixelSize(SIZE_1x1_NO_LABEL.heightDimenRes)   // 42dp

columnCount = (isSpsMode && isLand) ? 6 : 4;
cellHeight  = isSpsMode ? (v2 + v7) : (v2 + v6);
```

**原生 cellHeight = 56 + 56 = 112dp**
**改后 cellHeight = 62 + 62 = 124dp**

### 3.3 cellHeight 只影响纵向

`FlowLayoutManager` 中 cellHeight 的 6 处使用全部在纵向计算里：

```java
// L1878-1886
int y = row * cellHeight + columnHeights[col];
```

**没有一处用它算宽度。**

---

## 四、根因分析

`FlowLayoutManager` 管理两个维度：

| 维度 | 来源 | 是否随我的拦截变化 |
|---|---|---|
| **高度** | `cellHeight`，来自 `getFixedDimensionPixelSize` | ✅ 变（56→62） |
| **宽度** | 未找到来源 | ❌ 不变 |

**所以问题不在「编辑态是另一套代码」，而在「宽度有独立的计算路径」。**

高度走 `cellHeight`（我覆盖了），宽度走另一条路，而那条路用的是原生列宽。

---

## 五、宽度可能的三个来源（待验证）

### 候选 1：`QSPanelGridConfig.columnWidthPx`

```java
columnWidthPx = (gridWidth - 3 * columnGapPx) / 4
```

普通态：gridWidth=1216px, columnGap=80px → (1216-240)/4 = **244px**

但实测部件宽是 224px（原生），249px（改后）。
244px 与两者都不等，说明这一层可能只影响**格子**而非**内容**。

**已验证的问题**：直接改它会同时影响普通态，且把普通态从 249px 打回 224px。
不能用无条件修改。

### 候选 2：子项 View 的 LayoutParams

普通态下部件宽度由 `TileSizeEnum` 资源直接设定，我拦截后变 249px。
编辑态若重新 measure 且不重新读资源，就会沿用缓存。

### 候选 3：`GridHolderWrapperView` 内部 RecyclerView

每行是一个 `GridHolderWrapperView`，内部有自己的 `RecyclerView` +
`SpringGridLayoutManager`，`applySpec` 里 `setSizeWidth(1)` 是硬编码常量。

这一层不产生像素宽度。

---

## 六、结论与建议

### 已确定的事实

1. 编辑态不再读 `getFixedDimensionPixelSize`（进入编辑态后零日志）
2. `cellHeight` 由高度资源算出，因此高度能保持正确
3. 宽度有独立路径，该路径使用原生列宽 224px
4. `QSPanelGridConfig` 是两种模式共享状态，无条件修改会破坏普通态

### 下一步最可靠的验证方法

需要在**有 root 的环境**下：

1. hook `getFixedDimensionPixelSize`，但在编辑态下打印**调用栈**
   ——之前只打印了 caller 类名，看不出完整链路
2. 或者在编辑态下手动遍历 `rvFirst` 的子项，打印每个 View 的
   `getWidth()` / `getLayoutParams().width` / `getMeasuredWidth()`
   ——定位到底是哪一层把宽度设成 224

### 不建议的方向

- 强行改 `QSPanelGridConfig`：已证明会破坏普通态
- 改 `SpringGridLayoutManager.applySpec`：它不含像素计算
- hook `VivoQSConnectGroupEditView`：该类无外部调用者，不是编辑态入口

---

## 七、文档勘误

第一轮排查中记录「编辑态由 `VivoQSConnectGroupEditView` 控制」——**这是错的**。

该类在 smali 里只被自身内部引用，没有任何外部调用者。
真正的编辑态入口是 `VivoSuperQSContainer.enterEditMode()` →
`VivoQSContainerViewModel.toggleEditMode()` → `onEditModeChanged(ZZ)` →
写入 `FlowLayoutManager.isEditMode`。

---

## 八、补充：measure 路径的最后一环

`FlowLayoutManager` 测量子项的方式（smali L1384）：

```smali
const/4 v9, 0x0
invoke-virtual {v0, v13, v9, v9},
    RecyclerView$LayoutManager;->measureChildWithMargins(Landroid/view/View;II)V

invoke-virtual {v0, v13},
    RecyclerView$LayoutManager;->getDecoratedMeasuredWidth(Landroid/view/View;)I
```

**`widthUsed = 0, heightUsed = 0`** —— 不给任何约束，
所以**子项宽度完全由它自己的 `LayoutParams.width` 决定**。

### 子项类型

编辑态下子项是 `GridHolderWrapperView`（每行一个容器），
它有自己的一套 `getFixedDimensionPixelSize` 调用：

| 资源 | ID | 值 | 用途 |
|---|---|---|---|
| `vivo_super_qs_grid_wrapper_inset_h` | `0x77071f58` | **-6.0dp** | 左右内缩（负值＝外扩） |
| `vivo_super_qs_grid_wrapper_inset_top` | `0x77071f59` | 22.0dp | 上内缩 |
| `vivo_super_qs_grid_wrapper_inset_bottom` | `0x77071f57` | 11.0dp | 下内缩 |

**这三个都是内边距，不是宽度。**
而且 `CcGridTuner` 里已经处理过它们（当前是透传原值）。

### 推论

wrapper 宽度既不是这三个资源，也不走 `cellHeight`。
剩下的唯一可能：wrapper 的 `LayoutParams.width` 由
`QSPanelGridConfig.columnWidthPx` 或 RecyclerView 宽度均分得出。

这与「改 grid config 会同时影响两种模式」的实测一致。

---

## 九、给下一次真机调试的具体指令

设备恢复 root 后，按以下顺序验证：

### 步骤 1：打印编辑态子项的真实宽度

在 `FlowLayoutManager.measureChildWithMargins` 调用前后加日志：

```
wrapper.getWidth()
wrapper.getLayoutParams().width
wrapper.getLayoutParams().getClass().getName()
```

**目的**：确认 224px 是写进 LayoutParams 的，还是 measure 后算出的。

### 步骤 2：区分 width 的来源

如果 `lp.width == 224`，往上追是谁设的（`GridHolderWrapperView.setLayoutParams`
在 L159/271/306/665 共 4 处）。

如果 `lp.width == -1`（MATCH_PARENT），说明宽度由父容器分配，
那就是 `QSPanelGridConfig.columnWidthPx`。

### 步骤 3：只在编辑态改 grid config

确认是候选 2/3 之后，用 `VivoSuperQSContainer.onEditModeChanged(ZZ)`
作为时机锚点：

```
onEditModeChanged 进入 -> 保存 columnWidthPx 原值，设为 62.3dp*density
onEditModeChanged 退出 -> 恢复原值
```

**这个方法已确认存在且参数是 (ZZ)**，比 hook 生命周期方法可靠。

---

## 十、结论汇总

| 项目 | 状态 |
|---|---|
| 现象确认 | ✅ 宽度回退、高度保持 |
| 编辑态入口定位 | ✅ `onEditModeChanged(ZZ)` → `FlowLayoutManager.isEditMode` |
| 高度为何正确 | ✅ `cellHeight` 由高度资源算出，被成功覆盖 |
| 宽度来源 | ⚠️ 缩小到 2 个候选，缺真机验证 |
| 安全的修复方式 | ❌ 未找到（唯一试过的方案破坏普通态，已回滚） |
| 完整枚举资源表 | ✅ 9 个常量全部整理 |

**当前代码状态**：`CcEditModeSize.ENABLED = false`，不影响任何现有功能。
普通态已验证正常（滑条 249px、2x2 卡 553px、1x2 胶囊 553px）。

---

## 十一、第三轮：宽度缓存链路的完整定位

### 11.1 磁贴宽度就是这么算出来的

`VivoSuperQSTileViewImpl.onAttachedToWindow()`（smali L2090-2222）：

```java
width1x1      = SIZE_1x1.getBgWidthPx();     // 0x77071fe4
height1x1     = SIZE_1x1.getBgHeightPx();    // 0x77071fdf
width1x2      = SIZE_1x2.getBgWidthPx();     // 0x77071fe8
height1x2     = SIZE_1x2.getBgHeightPx();    // 0x77071fe5
iconWidth1x2  = SIZE_1x2.getIconWidthPx();   // 0x77071fe7（未拦截）
iconMargin1x2 = getFixedDimensionPixelSize(0x77072009);  // 未拦截
```

**全部走 `getBgWidthPx/getBgHeightPx` → `QsUtils.getFixedDimensionPixelSize`，
也就是 CcGridTuner 拦截的那条路。**

### 11.2 实际宽度是弹簧插值

合成 lambda `$r8$lambda$eR56udWwDX5lJADyOLGNtnI_EO8`（L64-110）：

```java
width  = MathUtils.lerp(width1x1,  width1x2,  progress);   // progress 0.0~1.0
height = MathUtils.lerp(height1x1, height1x2, progress);
```

`progress = 0` → 1x1 尺寸，`progress = 1` → 1x2 尺寸。
由 `transToSize1x2(Z)` 驱动，内部是 `VAnimation.springAt` 弹簧动画。

### 11.3 滑条自己不定宽

`VivoQsSeekBar` **没有重写 `onMeasure`**（只有 `onLayout` 和
`setProgressViewSize`）。所以滑条宽度 = 父级 tile view 分配下来的宽度。

**结论：滑条的 224px 就是它所在 tile view 的宽度。**

### 11.4 矛盾点

| 事实 | 推断 |
|---|---|
| `width1x1` 在 `onAttachedToWindow` 里取 `getBgWidthPx()` | 应该拿到我改的 62.3dp=249px |
| 普通态滑条实测 249px | ✅ 符合 |
| 编辑态滑条实测 224px = 56dp（原生） | ❌ 不符合 |

**唯一剩余的可能**：编辑态下这些 tile view 的 `onAttachedToWindow`
要么没被重新调用（沿用旧对象的旧字段），要么调用时拦截未生效。

### 11.5 下一轮真机验证（三条命令即可定性）

**验证 A：编辑态下 tile view 的字段值**

hook `VivoSuperQSTileViewImpl.onAttachedToWindow`，打印：

```
this.width1x1  this.width1x2  this.height1x1  this.height1x2
```

- 若编辑态打印的值仍是 249/553 → 说明这些字段没问题，问题在 measure 阶段
- 若打印 224/528 → 说明 `onAttachedToWindow` 被跳过或在别处被覆盖

**验证 B：编辑态下是否调用了 onAttachedToWindow**

在 hook 里打一行标记。若编辑态完全没有该日志 → 确认是「View 复用，未重新 attach」。

**验证 C：如果确认是 View 复用未重新 attach**

修复方式就明确了：在编辑态切换到普通态的时机
（`VivoSuperQSContainer.onEditModeChanged(ZZ)`）手动对 rvFirst 的
所有子项调用一次 `requestLayout()`，强制重新走 `onAttachedToWindow`
以外的尺寸刷新路径。

---

## 十二、第三轮结论

| 项目 | 状态 |
|---|---|
| 磁贴宽度公式 | ✅ 完全确定（lerp(width1x1, width1x2, progress)） |
| width1x1 赋值时机 | ✅ `onAttachedToWindow` |
| 滑条为何跟随 tile view | ✅ SeekBar 无 onMeasure，填满父级 |
| 编辑态为何 224px | ⚠️ 缩小到「onAttachedToWindow 未重新执行」这一种可能 |
| 修复方案 | 待验证 A/B/C 三步后确定 |

**不要盲目再改代码。** 上一轮就是因为没有验证就改 grid config，
把普通态弄坏了。第三步验证成本很低（一条 hook + 一行日志）。

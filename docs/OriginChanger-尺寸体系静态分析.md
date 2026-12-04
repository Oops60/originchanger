# OriginChanger 控制中心尺寸体系 —— 静态分析报告

分析对象：`SystemUIPlugin.apk`（v121.7MB，iQOO 15 / V2505A / OriginOS 7）
反编译产物：`D:\rom\iqoo15\plugin_decoded`（smali）
日期：2026-12-05

> 本文全部结论来自 smali 静态分析，未依赖设备实测。设备实测仅用于交叉验证资源值。

---

## 一、核心结论：尺寸的唯一源头是 TileSizeEnum

`com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.model.TileSizeEnum`
是控制中心**所有部件尺寸的唯一出口**。

每个枚举常量持有 dimen 资源 id，并在调用时实时解析：

```
getWidthPx()      -> QsUtils.getFixedDimensionPixelSize(widthDimenRes)
getHeightPx()     -> QsUtils.getFixedDimensionPixelSize(heightDimenRes)
getBgWidthPx()    -> bgWidthDimenRes 为 null 时回落 widthDimenRes
getBgHeightPx()   -> bgHeightDimenRes 为 null 时回落 heightDimenRes
getIconWidthPx()  -> iconWidthDimenRes 为 null 时回落 bgWidthDimenRes -> widthDimenRes
getIconHeightPx() -> 同上，回落 heightDimenRes
```

**这解释了整件事的关键**：尺寸不是在布局时「算完缓存」，而是**每次布局都重新从资源取值**。
所以任何 `LayoutParams` / `MarginLayoutParams` / `setPadding` 的修改，
都会在下一帧被 vivo 自己重算覆盖 —— 这正是此前所有尺寸改动「日志说改了、屏幕没变」的根本原因。

唯一有效的改动点，就是 `QsUtils.getFixedDimensionPixelSize(int)` 这个出口。

---

## 二、部件的枚举与资源对照表

| 枚举常量 | 用途 | 宽资源 | 高资源 | 尺寸 (dp) |
|---|---|---|---|---|
| `SIZE_1x1` | 普通磁贴 | `0x77071fe4` | `0x77071fdf` | 见资源 |
| `SIZE_1x1_NO_LABEL` | 无标签磁贴 | `0x77071fe4` | `0x77071fdf` | 同上 |
| `SIZE_1x1_CONNECT_GROUP_ITEM` | 连接卡内小磁贴 | `0x77071fdd` | `0x77071fdc` | 46 |
| `SIZE_1x1_VOLUME_GROUP_ITEM` | 音量组内磁贴 | `0x77071fe3` | `0x77071fe2` | 见资源 |
| `SIZE_1x2` | 1x2 板 | `0x77071fe8` | `0x77071fe5` | 见资源 |
| **`SIZE_2x1`** | **音量/亮度滑条** | **`0x77071fea`** | **`0x77071fe9`** | **56 × 132** |
| `SIZE_2x2` | 大卡/媒体卡 | `0x77071fec` | `0x77071feb` | 132 × 132 |
| `SIZE_1x4` | 1x4 | `0x77071fee` | `0x77071fed` | 见资源 |
| `SIZE_2x4` | 2x4 | `0x77071ff0` | `0x77071fef` | 见资源 |

资源名单（`res/values/dimens.xml`）：

```
vivo_super_qs_tile_size_2x1_width    56.0dp   = 0x77071fea
vivo_super_qs_tile_size_2x1_height  132.0dp   = 0x77071fe9
```

**实测交叉验证**：滑条 uiautomator 报 `224×528px`，density 4.0
→ `56 × 132dp`，与资源**完全吻合**。

---

## 三、滑条尺寸的完整下游链路（已验证自适应）

改一个资源值，下游会自动跟随，不需要打补丁：

```
资源 2x1_w / 2x1_h
   ↓
QsUtils.getFixedDimensionPixelSize(int)          ← 拦截点
   ↓
TileSizeEnum.getWidthPx() / getHeightPx()
   ↓
部件 LayoutParams
   ↓
VivoQsSeekBar 的 width / height
   ↓
├─ onLayout: y_icon = getHeight() - mIcon.getHeight() - mIconMargin(11.4dp)
│                                                    ↑ 相对底部计算，自动跟随
└─ onLayout 调用 setProgressViewSize(p4, p5)        ← 传入自身的 r / b
        ↓
    填充区高度 = 传入高度 × progress
        ↑ 按比例计算，自动跟随
```

**关键实证**（`VivoQsSeekBar.onLayout` line 3905）：

```smali
invoke-virtual {p0, p4, p5}, ...->setProgressViewSize(II)V
```
`p4/p5` 就是 `onLayout(l, t, r, b)` 的右下角坐标，即 View 自身宽高。

**关键实证**（`setProgressViewSize` line 7406）：
```smali
mul-int/2addr p2, p1     # 高度 × 当前进度
```

结论：**填充区和图标位置都不需要单独调整**，改外壳尺寸即可。

---

## 四、网格容器：被 margin 吃掉的 224px

实测链路（uiautomator + 运行时反射）：

```
VivoSuperQSContainer           1440px = 360dp
  ConstraintLayout             1440px = 360dp
    FadingEdgeNestedScrollLayout 1216px = 304dp   marg[112, 452, 112, 0]
      QSRecycleView            1216px = 304dp
        GridItemContainer       304px =  76dp   (每列)
```

`1440 - 112×2 = 1216`。左右各 112px（28dp）被 `FadingEdgeNestedScrollLayout`
的 margin 占掉，导致每列只有 76dp，而按屏幕宽度 / 4 列应为 90dp。

对应资源：
```
vivo_qs_center_content_width   360.0dp   = 0x77071cca
```
即**网格的设计宽度本来就是 360dp**，被运行时 margin 压窄了。

`SpringGridLayoutManager` 构造时固定 4 列：
```smali
const/4 p1, 0x4
invoke-direct {p0, p1}, Landroidx/recyclerview/widget/GridLayoutManager;-><init>(I)V
```
所以列宽 = 容器宽 / 4。

补齐 margin 后：容器 1440px、每列 360px（90dp），所有部件随容器一起变宽。
这是一条**纯布局**路径，编辑态与动效天然保留。

---

## 五、目标尺寸推导（iOS 26）

### iOS 实测数据

来源：`ios_ref.jpg` 1179×2556，iPhone 16 Pro，393×852pt，@3x。

滑条可见胶囊（多次边缘扫描一致）：

```
宽 204px = 68.0pt   占屏宽 204/1179 = 17.30%
高 452px = 150.7pt  占屏高 452/2556 = 17.68%
宽高比 0.451
```

### 换算到 vivo（1440×3168, 360×792dp, density 4.0）

按**占屏比例**换算 —— 不能直接比 pt 与 dp，两者屏幕宽度不同（393pt vs 360dp）：

```
目标宽 = 1440 × 0.1730 = 249px = 62.3dp
目标高 = 3168 × 0.1768 = 560px = 140.0dp
宽高比 = 0.445   （iOS 0.451，误差 1.3%）
```

### 容量校验

```
每格宽 = 304dp / 4 = 76dp     62.3 ≤ 76    OK
格高   = 152dp               140.0 ≤ 152   OK
```

**两个方向都装得下**，不需要动 `GridLayoutManager`。

### 相比原生

```
原生  56.0 × 132.0 dp
目标  62.3 × 140.0 dp
倍数  1.112 宽  ×  1.061 高      面积 1.180 倍
```

---

## 六、历史失败复盘（为什么之前全部无效）

| 尝试 | 表面结果 | 真实原因 |
|---|---|---|
| 改 `LayoutParams.width` | 日志显示 224→249 | 每次布局从资源重取，覆盖回去 |
| 改 `GridItemContainer.setPadding` | 位置变了，宽度没变 | 子级宽度固定 224px，不受 padding 影响 |
| `setScaleX` / `setScaleY` | 真的变了 | 但只影响绘制，不参与布局，溢出格子压住邻居 |
| 关 `clipChildren` | 露出不该显示的内容 | 副作用大于收益 |
| 改 `FadingEdge` margin | 容器变宽、间距变大 | 方向对，但部件尺寸仍由资源决定，没有一起变大 |
| **编译失败却被当成成功** | 部署了旧 APK | `build.ps1` 中文乱码导致 grep 不到错误；`androidx.constraintlayout` 缺包 |

**教训**：
1. 判断改动是否生效，必须看**实际渲染结果**（截图/uiautomator），不能看日志。
2. 编译必须显式检查退出码，不能靠 grep 关键词匹配（中文乱码）。

---

## 七、下一步可做的事

1. **滑条尺寸**（已实现，待设备验证）
   `TILE_2X1_W_DP = 62.3f`，`TILE_2X1_H_DP = 140.0f`

2. **网格容器宽度**
   把 `FadingEdgeNestedScrollLayout` 的左右 margin 112px 归零
   → 每列 76dp → 90dp，全部件同步变宽

3. **其它部件尺寸**
   同一套拦截机制，改上表对应的资源 id 即可
   （磁贴 `0x77071fe4`、大卡 `0x77071fec` 等）

4. **需要设备验证的点**
   - 滑条 62.3×140dp 在 76×152dp 格子内的实际视觉效果
   - 图标在 140dp 高度下的位置（预期自动跟随，无需干预）
   - 编辑态（长按）下尺寸是否稳定不跳变

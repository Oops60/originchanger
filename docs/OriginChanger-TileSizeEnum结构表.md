# TileSizeEnum 完整结构表（第三轮，逐寄存器核对）

日期：2026-12-05
方法：解析 `<clinit>` 中每个常量的寄存器赋值，配合构造函数字段映射

---

## 一、构造函数签名与字段映射

```java
TileSizeEnum(
    String name,              // p1
    int ordinal,              // p2
    int rowSpan,              // p3
    int columnSpan,           // p4
    int widthDimenRes,        // p5  ← CcGridTuner 拦截
    int heightDimenRes,       // p6  ← CcGridTuner 拦截
    Integer iconWidthDimenRes,// p7
    Integer iconHeightDimenRes,// p8
    int shadowBackgroundRes,  // p9
    int MASK                  // p10
)
```

字段赋值（smali L619-651）：

```
p3  -> rowSpan
p4  -> columnSpan
p5  -> widthDimenRes
p6  -> heightDimenRes
v1  -> bgWidthDimenRes      (默认 = p5 或 0x77071fe4)
v0  -> bgHeightDimenRes     (默认 = p6 或 0x77071fe4)
p7  -> iconWidthDimenRes
p8  -> iconHeightDimenRes
p9  -> shadowBackgroundRes
```

### MASK 位含义（Kotlin 默认值标记）

| 位 | 含义 |
|---|---|
| `0x10` | `bgWidthDimenRes` 使用 `widthDimenRes`（否则固定 `0x77071fe4`=56dp） |
| `0x20` | `bgHeightDimenRes` 使用 `heightDimenRes`（否则固定 `0x77071fe4`=56dp） |
| `0x40` | `iconWidthDimenRes` 使用传入值 |
| `0x80` | `iconHeightDimenRes` 使用传入值 |
| `0x100` | `shadowBackgroundRes` 使用传入值 |

---

## 二、各常量逐寄存器解析

### SIZE_1x1_VOLUME_GROUP_ITEM

```
v2=0x0(ordinal) v3=0x1(rowSpan) v4=0x1(columnSpan)
v5=0x77071fe3(width=42dp) v6=0x77071fe2(height=42dp)
v7=0x0(iconW=null) v8=0x0(iconH=null)
范围 v0..v10  → mask 在 v10（沿用，未在本块赋值）
```

### SIZE_1x1_CONNECT_GROUP_ITEM

```
v5=0x1(rowSpan) v6=0x77071fdd(width=46dp) v7=0x77071fdc(height=46dp)
v9=0x0
范围 v1..v11
```

### SIZE_1x1

```
v5=0x2(ordinal) v6=0x1(rowSpan) v7=0x1(columnSpan)
v8=0x77071fe4(width=56dp) v9=0x77071fdf(height=74dp)
v11=v10 (iconH 沿用)
mask 在 v13
```

### SIZE_1x1_NO_LABEL

```
v5=0x3(ordinal)
v9=0x77071fe4     ← heightDimenRes = 56dp（注意！不是 42dp）
其余沿用 SIZE_1x1 的寄存器
mask 在 v13
```

**修正**：之前推测 `SIZE_1x1_NO_LABEL` 高度是 `0x77071fe3`(42dp)，
实际是 **`0x77071fe4`(56dp)**。

### SIZE_1x2

```
v6=0x4(ordinal) v8=0x2(columnSpan)
v9=0x77071fe8(width=132dp) v10=0x77071fe5(height=56dp)
v13=0x77086468(shadowRes)
mask 在 v14
```

### SIZE_2x1

```
v7=0x5(ordinal) v9=0x1(rowSpan)
v10=0x77071fea(width=56dp) v11=0x77071fe9(height=132dp)
v12=0x0(iconW=null) v13=0x0(iconH=null)
mask 在 v15
```

### SIZE_2x2

```
v8=0x6(ordinal) v9=0x2(rowSpan) v10=0x2(columnSpan)
v11=0x77071fec(width=132dp) v12=0x77071feb(height=132dp)
v14=0x0(iconH=null)
mask 在 v16 = 0xF0
```

**SIZE_2x2 的 mask = 0xF0 已确认**（`const/16 v16, 0xf0`），
0x10 位已设，所以 `bgWidthDimenRes = widthDimenRes = 0x77071fec` ✓

### SIZE_1x4 / SIZE_2x4

```
SIZE_1x4: v9=0x7 v10=0x1(rowSpan) v11=0x4(columnSpan)
          v12=0x77071fee(width=284dp) v13=0x77071fed(height=56dp)
SIZE_2x4: v10=0x8 v13=0x77071ff0(width=284dp) v14=0x77071fef(height=132dp)
```

---

## 三、修正后的完整资源表

| 枚举 | widthDimenRes | heightDimenRes | 宽 | 高 |
|---|---|---|---|---|
| `SIZE_1x1_VOLUME_GROUP_ITEM` | `0x77071fe3` | `0x77071fe2` | 42dp | 42dp |
| `SIZE_1x1_CONNECT_GROUP_ITEM` | `0x77071fdd` | `0x77071fdc` | 46dp | 46dp |
| `SIZE_1x1` | `0x77071fe4` | `0x77071fdf` | 56dp | 74dp |
| `SIZE_1x1_NO_LABEL` | `0x77071fe4` | **`0x77071fe4`** | 56dp | **56dp** |
| `SIZE_1x2` | `0x77071fe8` | `0x77071fe5` | 132dp | 56dp |
| `SIZE_2x1` | `0x77071fea` | `0x77071fe9` | 56dp | 132dp |
| `SIZE_2x2` | `0x77071fec` | `0x77071feb` | 132dp | 132dp |
| `SIZE_1x4` | `0x77071fee` | `0x77071fed` | 284dp | 56dp |
| `SIZE_2x4` | `0x77071ff0` | `0x77071fef` | 284dp | 132dp |

**加粗处是第二轮文档写错的地方，已修正。**

---

## 四、宽度动画机制（新发现）

`VivoSuperQSTileViewImpl` 有一个合成 lambda：

```java
// $r8$lambda$eR56udWwDX5lJADyOLGNtnI_EO8
width  = MathUtils.lerp(width1x1, width1x2, progress);   // progress: 0.0~1.0
height = MathUtils.lerp(height1x1, height1x2, progress);
```

其中：

```java
width1x1  = getBgWidthPx(SIZE_1x1)    // 56dp 原生 → 我改成 62.3dp
width1x2  = getBgWidthPx(SIZE_1x2)    // 132dp 原生 → 我改成 138.3dp
height1x1 = getBgHeightPx(SIZE_1x1)
height1x2 = getBgHeightPx(SIZE_1x2)
```

**这是磁贴尺寸的插值动画**：`progress=0` 时是 1x1 尺寸，`progress=1` 时是 1x2 尺寸。

### 与编辑态现象的关系

实测编辑态滑条宽度是 **224px = 56dp**，正好等于 `width1x1` 的**原生值**。

这说明：编辑态下 `width1x1` 拿到的是**原生 56dp 而不是我改后的 62.3dp**。

可能原因（待真机验证）：

1. `width1x1/width1x2` 字段在**构造时缓存**，编辑态重建 View 时重新取了原生值
2. 或编辑态走了另一条不经过 `getBgWidthPx` 的路径

---

## 五、下一步验证方向

草稿：需要在真机打印

```
VivoSuperQSTileViewImpl.width1x1 / width1x2 的实际值
（普通态 vs 编辑态）
```

若编辑态下这两个字段就是 224px/528px，说明是构造时缓存问题，
可在 `VivoSuperQSTileViewImpl` 构造完成后重新赋值修正。

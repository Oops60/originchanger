# 二级菜单动画问题：研究记录

> 状态：**未解决**。已定位现象性质，但尚未找到修改点。
> 最后更新：2026-12-05

## 现象

长按一级菜单的亮度条/音量条，进入二级面板的**过渡动画**期间，滑条会先"变细"一下，然后才放大到最终尺寸。动画结束时尺寸是正确的。

慢放视频逐帧测宽（1080 宽视频，y=0.50H 横扫）：

```
0184  w=419   动画中
0185  w=229   突然变细
0186  w=371
0187  w=229
0192  w=235   才开始正常增长
```

229px ≈ 57dp ≈ 原生 56dp（224px）。

在 720 宽录像中抓到的关键帧（`build/narrow/n037_w87.png`）显示：
亮度条的**上半部分被横向压扁**，下半部分仍是正常宽度，整体还没有开始变长。
说明动画第一段是"纵向压缩 + 横向收窄"，而不是整体等比缩放。

## 已排除的假设（7 个探针，均有实证）

| # | 探针目标 | 结果 |
|---|---|---|
| 1 | `VivoQsTransitionLayout.getFromWidth/getFromHeight` | **零触发** |
| 2 | `VivoQsSeekBar.setScale(F)` | **零触发** |
| 3 | `PropertyAnimator.setProperty(...)` | **零触发** |
| 4 | `View.setScaleX/setScaleY`（全量，类名过滤） | **零触发** |
| 5 | `VivoQsBrightnessSeekBar.onDraw(Canvas)` | **命中**，见下方关键证据 |
| 6 | `VivoEffectHelper.resizePath(l,t,r,b,rx,ry)` | 命中（装载阶段），圆角被 `min(w,h)/2` 截断 |
| 7 | `VivoDetailCoverView.draw(Canvas)` | **零触发**（探针确认已安装） |

### 关键证据：滑条本身在动画期间毫无变化

探针 5 连续 17 帧的原始日志：

```
onDraw(decl=View) view=249x560 scale=1.0,1.0 canvasScaleX=1.000 canvasScaleY=1.000
onDraw(decl=View) view=249x560 scale=1.0,1.0 canvasScaleX=1.000 canvasScaleY=1.000
...（17 帧完全一致）
```

View 尺寸、scale、canvas 矩阵三者自始至终没有变化。

**结论：画面上"变细"的那个东西不是 `VivoQsBrightnessSeekBar` 本身。**

### 另外两个可疑点

- `VivoDetailCoverView` 虽然结构上很像过渡覆盖层（`draw` 里先
  `mEffectHelper.canvasClipPath(canvas)` 再 `super.draw`），但实测零触发，
  说明亮度详情面板不走它。
- `updateRadius(FFZ)` 只对 `VivoQsBrightnessSeekBar` 和
  `VivoMergeQsBrightnessMirrorSeekBar` 生效（smali L9904-9924 的 instanceof 判断），
  与过渡动画无关。

## 下一步建议

滑条本体不动，那画面的形变只能来自**父级容器或某个承载绘制结果的自绘 View**。
下一步应该：

1. hook `seekbar_container`（`FrameLayout`）的 `draw`/`dispatchDraw`，看它是否被变换
2. hook `VivoQsDetailSeekBarContainer`（布局里 `seekbar_container` 的实际类型），
   它才是滑条的直接父容器
3. 如果仍然零触发，考虑动画期间画面由 `ViewEffect` / `systemlighteffect`
   这类 GPU 侧效果绘制，需要用 `dumpsys gfxinfo` 而非 Java hook

## 已排除的假设（早期版本，保留备查）


| 假设 | 排除依据 |
|---|---|
| `getFromWidth/getFromHeight` 返回旧值 | 探针挂在 `VivoQsTransitionLayout` 这两个方法上，长按后**零触发** |
| View 尺寸在动画中变化 | `onLayout` 日志显示一级滑条全程 `249x560`，从未改变 |
| `mScaleAnimator` 是元凶 | 它只有两个目标值：`0.96f`（按下）、`1.0f`（松开），没有放大逻辑 |
| `runAppearScaleAnimate()` 做缩放 | 名字带 Scale，实际只执行 alpha 动画（smali L2085-2118） |
| `PropertyAnimator.setProperty` 被调用 | 全量 hook 后长按**零触发** |

## 已查清的机制

### 滑条缩放作用在父容器

```java
// VivoQsSeekBar.setScale(F)  L7533
getParent().setScaleX(f);      // → seekbar_container
getParent().setScaleY(f);
```

`setScaleX/setScaleY` 还会同步缩放 `mSeekBarShadow`。

### 动画属性通过 View tag 存取

```java
// PropertyAnimator.setProperty(View, AnimatableProperty, float target, props)
ValueAnimator anim = (ValueAnimator) view.getTag(animatorTag);
Float start = (Float) view.getTag(startTag);
Float end   = (Float) view.getTag(endTag);
```

tag id：
- `ViewState$2`（SCALE_X）：start=`0x770b0708`，end=`0x770b0707`，animator=`0x770b0709`
- seekbar barScale：start=`0x770b0aac`，end=`0x770b0aab`，animator=`0x770b0aad`

**关键**：全项目搜索这些 id，只找到定义，**没有任何写入点**。所以动画每次都从当前值开始。

### 动画器配置

```java
mScaleAnimator = AnimatableProperty.from("barScale", setter, getter,
                                          0x770b0aac, 0x770b0aab, 0x770b0aad);
duration = 300ms (0x12c)
interpolator = PathInterpolator(0.25f, 0.1f, 0.25f, 1.0f)
```

三个调用点：
- L4772（hover 相关，`v11`）
- L6003（`1.0f`，松开恢复）
- L6391（`0.96f`，按下反馈）

## 下一步

需要抓到一个**确实在动画期间被调用的**缩放/尺寸方法。
之前的探针（`setScale`、`PropertyAnimator.setProperty`）都没有命中，说明动画走的是别的类。

建议方向：
1. hook `View.setScaleX/setScaleY`（父类，覆盖面最广），打印**滑条及其父容器**的所有缩放调用与调用栈
2. hook `VivoQsSeekBar` 的 `onDraw` / `draw`，观察绘制时的变换矩阵
3. 直接 hook `seekbar_container` 的 `layout()`，看动画期间的矩形变化

注意：hook `View` 级别方法会非常吵，必须用类名过滤，只记录滑条相关对象。


---

## 2026-12-05 深夜：静态研究突破 —— 动画起点的完整链路

> 这一节是纯静态分析（apktool smali）的成果，未经实机 hook 验证。
> 之后「继续静态研究，研究好了再上实机」。

### 动画参数的唯一来源：DetailAnimData

`BaseDetailLayout` 把所有动画起止参数写进 `DetailAnimData`（L5471-5520）：

```java
animData.setCardWidthStart(mFromWidth);     // 起始宽度
animData.setCardWidthEnd(mWidth);           // 结束宽度
animData.setCardHeightStart(mFromHeight);
animData.setCardHeightEnd(mHeight);
animData.setCardRadiusStart(mTileRadius);
animData.setCardRadiusEnd(mDetailRadius);
```

所以只要让 `mFromWidth` 等于改后的滑条宽度，动画起点就对了。

### mFromWidth 的来源

`BaseDetailLayout` L1446 / L4960：

```java
mFromWidth = getFromWidth();
```

`getFromWidth()`（`VivoQsTransitionLayout` L1074-1123）：

```java
if (mFrom instanceof VivoQSTileView && !mIsPanelTile) {
    return ((VivoQSTileView) mFrom).getViewWidth();  // = View.getWidth()
}
return mFrom.getMeasuredWidth();
```

### mFrom 是什么

`VivoQSDetail.handleShowingDetail(QSTile, QSTileView)` L1415 → 通过
`VivoQSDetail$$ExternalSyntheticLambda0` post → 调用完整版
`handleShowingDetail(DetailAdapter, View view, ..., QSTileView)` L1191：

```java
setFrom(p2);   // p2 = 传入的 View = QSTileView（用户点击的那个 tile）
```

**结论：`mFrom` 就是被点击的 tile 的 `QSTileView`，`getFromWidth()` 返回它的实时 `getWidth()`。**

这条链路是**动态**的，理论上会跟随我改的宽度（62.3dp = 249px）。

### 用户澄清的实质（最重要）

> 「滑条和动画滑条切换跳变时就是收缩的效果；如果不改滑条宽度，这个就正常。
>  但我需要滑条宽度，所以我需要你弄好动画。」

即：原生 56dp 时，动画起点（getFromWidth = 56dp）与静态滑条一致，无跳变。
改成 62.3dp 后，若动画起点仍取 56dp，就出现「先收缩到 56dp 再放大」。

### 尚未解决的矛盾

静态分析显示 `getFromWidth()` 应该返回实时宽度（249px），与改后一致。
但逐帧测量（720 宽录像）显示动画第一帧宽度约 87px（静止 126px，比例 0.69）。

两种可能：
1. **测量假象**：动画期间滑条半透明淡出，亮度阈值只捕捉到中间较亮区域，
   87px 不是真实宽度。需要用 alpha 无关的边界检测重测。
2. **时机问题**：`getWidth()` 在 `post(Runnable)` 执行时仍是旧值/0，
   需要确认 `handleShowingDetail` 的执行时布局是否已完成。

### 下一步（上实机前的安全方案）

严禁再用全局 View method hook 或触摸事件 hook（会封锁桌面手势，见事故记录）。

候选安全切入点（按优先级）：
1. hook `VivoQSDetail.handleShowingDetail(DetailAdapter, View, ..., QSTileView)`
   —— 精确方法、非全局，打印 p2 的 getWidth()，确认起点。
2. hook `VivoQsTransitionLayout.getFromWidth()` —— 这次确保用对 ClassLoader
   （它在 smali_classes3，之前用错 CL 导致零触发）。
3. hook `BaseDetailLayout` 里 `mFromWidth` 的赋值点附近，直接看数值。

注意：之前 `getFromWidth` 零触发极可能是 ClassLoader 用错了——
`VivoQsTransitionLayout` 在 `smali_classes3`，与 `smali` 不在同一个 CL。


---

## 2026-12-06 凌晨：找到收缩的真正计算式（纯静态，重大突破）

> 这一节推翻了之前"动画起点取 56dp"的推测。真正的收缩来自 scaleX 计算。

### 关键：VivoQsBarDetail.showWithAnim 里的目标 scaleX

`VivoQsBarDetail`（brightness/volume detail 宿主）有两类滑条：
- `mHost`  = 一级菜单里的真滑条（我改成 62.3dp/249px）
- `mBar`   = 二级面板里的真滑条（120dp/480px）
- `mFakeBar` = 动画用的假滑条（"动画滑条"）

`showWithAnim()` L2735-2767 计算 v10：

```java
boolean merged = isMergedCtrlCenter;   // 融合控制中心
float v4 = 1.0f;
if (merged) {
    if (mHost == null) v3 = 1.0f;
    else v3 = mHost.getScaleX();       // ★ 一级宿主滑条的 scaleX
}
v10 = v3;                              // scaleX 系数
```

`showWithAnim()` L2887-2920 计算目标 scaleX：

```java
int fromWidth = mFrom.getWidth();      // 一级 tile 宽度
float v3 = fromWidth * v10;            // ★ 乘上 mHost 的 scaleX
int barWidth = mBar.getWidth();        // 二级滑条宽度 480px
float scaleX_target = v3 / barWidth;   // = fromWidth * hostScaleX / barWidth
initFakeIcon(scaleX_target, scaleY_target);
```

动画 lambda（`$r8$lambda$SDO9...`）L68-101 每帧：

```java
float sx = getByLine(1.0f, p1, t);    // p1 = scaleX_target
view.setScaleX(sx);                    // ★ 从 1.0 收缩到 scaleX_target
view.setScaleY(getByLine(1.0f, p2, t));
```

### 完整因果链

1. 用户触摸/长按时，液态弹簧 `applySoftEffectScale` 给 host 所在的
   `GridItemContainer` 设了 `scaleX = (offset+w)/w < 1`（就是用户说的
   "左边不变、右边往左缩"，pivotX=0）。
2. 展开动画 `showWithAnim` 读 `mHost.getScaleX()`（此时 < 1）。
3. `scaleX_target = fromWidth × hostScaleX / barWidth` 因此偏小。
4. 动画把假条从 1.0 收缩到这个偏小值 → "先收缩"。
5. 原生 56dp 时这个比例恰好视觉无跳变；改成 249px 后比例失衡，跳变明显。

### 用户原话逐字（关键线索）

> 「滑条和动画滑条切换跳变时，就是收缩的效果，如果不改滑条宽度，这个就正常。
>  但我需要滑条宽度，所以我需要你弄好动画」

"滑条"= mHost/mBar（真滑条），"动画滑条"= mFakeBar（假滑条）。

### 修复方向（待验证）

不是改 getFromWidth，而是让 `scaleX_target` 不受 mHost 瞬时 scaleX 影响：
- 方案 A：hook `VivoQsBarDetail.showWithAnim()`，把 v10（=mHost.getScaleX()）
  强制当成 1.0 参与计算。
- 方案 B：hook `mHost.getScaleX()` 在动画期间返回 1.0（需精确限定调用来源，
  风险高，可能影响液态弹簧本身）。
- 方案 C：hook 动画 lambda 的 p1，把 scaleX_target 修正为
  `fromWidth / barWidth`（即假设 hostScaleX=1）。

方案 A/C 更安全（精确方法，非全局 View hook）。

### 注意：这与 width 改动的耦合

`fromWidth` = mFrom.getWidth() = 249px（改后）。`barWidth` = 480px。
若 hostScaleX=1，scaleX_target = 249/480 = 0.519。
若 hostScaleX=0.69（液态弹簧收缩中），scaleX_target = 249*0.69/480 = 0.358。
后者收缩更明显。需实机确认动画开始时 hostScaleX 的真实值。


---

## 2026-12-06 凌晨（续）：关键修正 —— 缩放的是 mTo，不是滑条

> 这一节推翻了"dying slider itself shrinks"的假设，解释了为什么之前
> hook 滑条的所有方法全部零触发。

### 决定性证据：动画回调作用在 mTo

`VivoQsBarDetail` 的动画回调 lambda（`$r8$lambda$SDO9...`）L88-101：

```java
View to = mTo;                          // VivoQsTransitionLayout.mTo = 二级面板目标容器
to.setScaleX(getByLine(1.0f, p1, t));    // ← 缩放整个二级面板容器
to.setScaleY(getByLine(1.0f, p2, t));
```

**用户看到的"滑条收缩"，实际是整个二级面板容器 mTo 在缩放。**
这解释了此前 7+ 个探针全部落空：我们一直在 hook `VivoQsSeekBar` /
`VivoQsDetailSeekBarContainer`，而真正变化的对象是 `mTo`。

### 目标 scaleX 的完整计算（showWithAnim）

```java
// L2735-2795
if (isMergedCtrlCenter)                  // = !isShowVivoQSCenter()，本设备为 true
    v10 = (mHost == null) ? 1.0f : mHost.getScaleX();

// L2887-2920
scaleX_target = (mFrom.getWidth() * v10) / mBar.getWidth();

// initFakeIcon(scaleX_target, scaleY_target)  // L2961，空方法，可被 hook
```

### 为什么不能 hook getScaleX

`mHost` 是 `VivoQsBrightnessSeekBar`，继承 `VivoQsSeekBar`，
而 `VivoQsSeekBar` **没有重写 getScaleX**（继承 View）。
hook 它 = 全局 hook `View.getScaleX()` —— 事故中明令禁止。

可选安全 hook 点（待上机验证）：
1. `VivoQsBarDetail.showWithAnim()` —— 入口处临时归一化 mHost.scaleX，
   proceed 后恢复。精确方法 hook。
2. `initFakeIcon(FF)` —— 空方法，参数就是 scaleX_target/scaleY_target，
   可直接 return `chain.proceed(new Object[]{1.0f, scaleY})`。最干净。
3. hook `View.setScaleX` 但仅当 this==mTo 时修正 —— 全局 View hook，高风险，排除。

### 尚未验证的关键假设

`mHost.getScaleX()` 在动画开始时是否真的 < 1：
- 液态弹簧作用于 `GridItemContainer`（父容器），未必是 host 本身。
- 若 host.getScaleX() 恒为 1.0，则整个因果链错误，
  scaleX_target = 249/480 = 0.519 恒定，收缩与触摸无关。

**必须用一次上机日志确认**：hook showWithAnim 打印
mHost.getScaleX()、mFrom.getWidth()、mBar.getWidth()、mTo.getWidth()。

诊断探针方案（不依赖 shell root）：
- 写日志到 logcat 和 /sdcard/originchanger_anim.log
- 装 APK 后重启手机（LSPosed 开机自动重载模块，无需 root）
- adb pull 读取日志文件（无需 root）

---

# ✅ 2026-12-26 已解决：宽度跳变（scaleX 根因 + pivot 补偿）

> 结论：本文档 L300-364 的「mHost.getScaleX() < 1」假设**错误**，`initFakeIcon` 也是**空方法**。
> 真正原因是 vivo 算 scaleX 时用了**磁贴宽度**而非**滑条宽度**。

## 实测尺寸（设备落盘 treeHost / treeFrom / treeTo）

```
VivoSuperQSTileCustomViewImpl  mFrom   224 × 560   s = 1.08   ← 磁贴（按下）
  VivoQsBrightnessSlider               249 × 560   s = 1.0    ← 一级滑条（宽 25px）
    VivoQsBrightnessSeekBar   mHost    249 × 560   s = 1.0
FrameLayout                   mTo      440 × 1200            ← 二级容器
VivoQsBrightnessDetailSeekBar mBar     440 × 1200            ← 二级滑条
```

**高度两边都是 560，所以 scaleY 本来就对，只有 scaleX 错。**

## 原式（VivoQsBarDetail.showWithAnim L2887-2920）

```smali
invoke-virtual {v3}, Landroid/view/View;->getWidth()I   # mFrom.getWidth() = 224  ❌
mul-float/2addr v3, v10                                 # × 1.08
iget-object v5, mBar
invoke-virtual {v5}, Landroid/view/View;->getWidth()I   # mBar = 440
div-float v9, v3, v5                                    # scaleX_target
```

- 展开：`224 × 1.08 / 440 = 0.5498`
- 收起：`224 × 1.00 / 440 = 0.5091`

## 修正

```
scaleX_target = mHost.getWidth() × mFrom.getScaleX() / mBar.getWidth()
              = 249 × 1.08 / 440 = 0.6112      # 展开
              = 249 × 1.00 / 440 = 0.5659      # 收起
```

验证（二级白色填充 328px，1080 尺度）：

| | 旧 | 新 | 一级实测 |
|---|---|---|---|
| 展开起点 | 180（540 尺度 90）| **200**（540 尺度 100）| 按下 100 ✅ |
| 收起终点 | 167（540 尺度 84）| **186**（540 尺度 93）| 静止 92 ✅ |

## ⚠ pivot 必须一起改（否则宽度修好、横向错位）

`mTo` 的 pivot 是 `(0,0)`（左缘锚定）。直接放大 11% 会让中心右移 13.5px。
设原值 `a`、新值 `b`、面板宽 `W`：

```
s_old(t) = a + (1-a)t      s_new(t) = b + (1-b)t
pivotX   = -W(b-a) / (2(1-b))        ← 与 t 无关的常数
```

- 展开：`-440 × 0.06138 / (2 × 0.38882) = -34.73`
- 收起：`-440 × 0.05682 / (2 × 0.43409) = -28.79`

`t=0` 左缘 `= L + 251 - 34.73 × (1-0.6112) = L + 237.5`，中心 `= L + 372`，与修正前完全重合 ✅
`t=1` 时 `1-s = 0`，pivot 自动失效，终点位置不受影响 ✅

## 实现（CcAnimScaleFlat.java，第六版）

hook `VivoQsTransitionLayout.getByLine(FFF)F`，**不改动画输出，只改 X 轴那个插值输入**。

轴判定用**双重校验**（改错 scaleY 会让面板高 12%）：

1. **顺序**：lambda 里固定先 X 后 Y
   - `L72 getByLine(1.0f, p1, t) → mTo.setScaleX`
   - `L80 getByLine(1.0f, p2, t) → mTo.setScaleY`
   - 每个 ValueAnimator 回调固定 2 次缩放调用（4 面板 ⇒ 8 次/帧）
2. **数值**：`|a - mFrom.w×s/mBar.w| < 0.02` 且比 Y 候选更接近

两者一致才改，否则原样放行。已验证反例会被挡住：若 `mFrom.getScaleX()` 读到旧值 1.0，
Y 值 0.504 会贴近 X 候选 0.509，但此时顺序是「Y」⇒ 放行不动。

**绝不动**：pivotY、translation（`getByLine(251, 0, t)` 原样放行，公式与它无关）。

## 验证结果

用户确认：**宽度跳变已消失** ✅

---

# 🔧 待解决（2026-12-26 用户反馈）

宽度修好后，动画首帧仍有另外两处跳变，且与 scaleX 无关，需单独定位：

## 1. 圆角跳变

`scaleX = 0.6112` 而 `scaleY = 0.5040`，**两轴不等比** ⇒ 圆形圆角被压成椭圆，
首帧圆角看起来比一级滑条更「扁」。根因是面板 `440×1200` 与一级胶囊 `249×560`
**长宽比不同**，任何非等比缩放都无法同时对齐两者。

可能方向（均未验证）：
- `applyRadius()`（L3069）里按 `scaleX/scaleY` 反向补偿半径 —— 只能修视觉半径，
  无法修「椭圆」本身
- 让二级面板本身的长宽比等于一级胶囊（改布局尺寸，影响面大）
- 一级/二级都用同一条自绘滑条（原方案 A 的彻底版，`CcIosSliderView` 已有代码）

## 2. 高度跳变

理论上 `1200 × 0.504 = 605 = 560 × 1.08`（磁贴按下高度）应当对齐，
但用户观察到高度仍跳变。**尚未测量**，下次上机需逐帧量一级胶囊的实际可见高度
（注意：可见胶囊可能比 `mHost` 的 560 矮，有内边距），
确认到底是 605 还是 560，再决定是否要改 scaleY。

## 下一步（用户指定优先级）

用户要求：**先调整组件之间的间距**，会提供参考图精确量取。
动画圆角/高度问题暂缓。

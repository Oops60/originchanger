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

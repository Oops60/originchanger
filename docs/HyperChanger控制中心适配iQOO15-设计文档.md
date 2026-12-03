# HyperChanger 控制中心 → iQOO 15 (V2505A) 适配设计文档

> 生成：2026-12-03 · 基于本地 `hyperchanger_src`（AGPL-3.0）与 `iqoo15/decoded`（SystemUI apktool 反编译）只读分析
> 性质：**设计文档**，不含任何破坏性操作，未触碰设备进程。

---

## 0. 一句话结论

HyperChanger 的控制中心（CC）能力全部建立在 **小米私有类与小米私有 View 材质 API** 之上；
直接移植代码在 iQOO 上 100% 空 hook。iQOO 15 的等价物是 **vivo 自己的 MaterialSDK
（`com.spacesystem.materialsdk.Material`）** + **SystemUI 插件 `com.vivo.systemuiplugin`** 中的
SuperQS 磁贴体系。适配的正确路线是：**保留 HyperChanger 的「视觉目标与调参理念」，把每个 hook 点换成
vivo 的类与 API**，而不是搬运代码。

---

## 1. HyperChanger 控制中心到底改了什么（源码实据）

### 1.1 两套 CC

| 套件 | 类前缀 | 作用 | 小米私有？ |
|---|---|---|---|
| ClassicControlCenterHook | `com.android.systemui.qs.Miui*` | 经典下拉 QS 深度定制（材质/磁贴/滑块/页签） | 全部是 |
| HyperSystemUiModule 里 CC 段 | `miui.systemui.controlcenter.*` + `View.setMiGlass/...` | 新版 CC：顶按钮、编辑按钮、玻璃调参、滑块玻璃 | 全部是 |

### 1.2 经典 CC 目标类（直接 hook 的类）

```
com.android.systemui.qs.MiuiQSContainer
com.android.systemui.qs.MiuiQSContainerController
com.android.systemui.qs.MiuiQSPanel
com.android.systemui.qs.MiuiQuickQSPanel
com.android.systemui.qs.MiuiTileLayout
com.android.systemui.qs.tileimpl.MiuiQSTileBaseView
com.android.systemui.qs.tileimpl.MiuiQSTileView
com.android.systemui.qs.tileimpl.MiuiQSIconViewImpl
com.android.systemui.qs.MiuiPageIndicator
com.android.systemui.qs.MiuiQSHeaderView
com.android.systemui.settings.brightness.BrightnessSliderView
com.android.systemui.qs.brightness.MiuiBrightnessMirrorController
```

### 1.3 小米私有 View API（素材/材质核心，vivo 上没有）

| 方法 | 作用 |
|---|---|
| `setMiGlass(FloatArray)` | 应用液态玻璃配方（42 槽 notification_glass_params_normal） |
| `setMiViewBlurMode(int)` / `setMiBackgroundBlurMode(int)` | 控制元素级模糊 |
| `addMiBackgroundBlendColor(int,int)` / `setMiBackgroundBlendColors(ArrayList)` | 堆叠混合色点 |
| `setMiBloomStroke(FloatArray)` | 玻璃泛光描边 |
| `setMiShadow(...)` | 阴影 |
| `setMixEffectEnabled(bool)` | 混色效果开关 |
| `chooseBackgroundBlurContainer(View)` | 背景模糊容器 |
| `setPassWindowBlurEnabled(bool)` | 透窗模糊 |

这些 **vivo 上不存在**（iQOO 15 的 `View` 没有这些方法）。`ClassicControlCenterHook` 对这些调用
全部 `runCatching{ getMethod(...) }.getOrNull()` 安全退化——所以"直接跑"在 vivo 上就是静默什么都不做。

### 1.4 经典 CC 的可调参数（设计目标清单）

- 面板：`panelCornerRadiusDp`(≤48)、`panelBlurRadius`(≤120)、`panelOpacity`、明暗背景色、
  描边宽/透明度、阴影、四周 margin/padding、`panelNotificationGapDp`
- 磁贴：`qsColumnsPortrait/Rows`、`qsColumnsLandscape/Rows`、`tileHeightDp`、`tileHorizontalSpacingDp`、
  `tileIconBgSizeDp`、`tileCornerRadiusDp`、`tileIconSizeDp`、标签字号/加粗、点击反馈缩放、
  `tileAccentMode`、明暗激活/非激活配色、描边开关
- 磁贴样式：`SQUIRCLE / PILL_CARD / GLASS_CARD`（玻璃卡片=半透明白卡片+描边）
- 亮度条：`brightnessSliderVisible/Position/ExpandedOnly/HeightPx/CornerRadius/Margins/ShowPercent/
  ShowAutoButton/ColorMode/Fill/Track/IconColor`
- 音量条：**HyperChanger 是自绘注入**（往 footer 加 LinearLayout+SeekBar+图标+百分比+静音键），非改原生
- 数据用量：可见性/分割线/现代胶囊 pill
- 头部：大时钟字号/字重、日期字号、`headerHeightOffsetDp`、隐藏运营商、紧凑模式、设置/编辑/电源按钮、
  动作 pill、`smoothOpenAnimation`
- 页签指示器：`pageIndicatorStyle`（pill）
- 拖拽手柄：`dragHandleStyle/Width/Height`
- QQS：`qqsTileCount`(3-7)、header tile 布局

---

## 2. iQOO 15 的真实控制中心结构（本地反编译实据）

### 2.1 三进程/三份代码

```
com.vivo.upslide                    ← SuperCard 窗口宿主（Type 2009 控制中心窗口）
com.android.systemui                ← QS 内容渲染（BaseQsStatusContainer 等 vivo 类）
com.vivo.systemuiplugin             ← 插件（与 SystemUI 同进程，但独立 ClassLoader）
   com.vivo.systemuiplugin.systemui.qs.tileimpl.os7.VivoSuperQS*TileViewImpl   ← 磁贴视图
   com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.*                        ← 磁贴 MVVM 模型
   com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.repository.SuperQSTileRepository
```

**关键事实**（本地反编译确认）：
- 控制中心 SuperCard 窗口在 `com.vivo.upslide` 进程；窗口类型 2009
- QS 磁贴实际由插件渲染进 SystemUI 进程，**不是** upslide 进程
- vivo 的 QS 容器类（SystemUI 主 dex）：`com.vivo.systemui.qs.BaseQsStatusContainer`
- 磁贴视图类：`...os7.VivoSuperQSConnectGroupTileViewImpl`（父 `VivoSuperQSGroupTileViewImpl`）
- 磁贴 MVVM：`TileType / TileSizeEnum / VivoQSModel / QSConnectGroupTileInteractor / SuperQSTileRepository`
- 既有模块（batteryhollow）已在这些类上稳定 hook（见 §5 已有能力）

### 2.2 面板背景（控制中心/通知栏共用）

```
com.vivo.systemui.statusbar.panel.background.VivoBackground      ← 面板容器
com.vivo.systemui.statusbar.panel.background.VivoDynamicBlurBg   ← 动态模糊控制器
com.vivo.blur.VivoMaterialBlurDelegator                          ← 材质静态门面（vivo 版 setMiGlass）
com.vivo.blur.MaterialParamProvider                              ← 强/中/弱模糊参数
com.spacesystem.materialsdk.Material / Builder / Scene           ← 底层 MaterialSDK
```

### 2.3 vivo 材质 API 全景（可反射调用，等价于小米 setMiGlass 系列）

| vivo API | HyperChanger 对应 | 说明 |
|---|---|---|
| `VivoMaterialBlurDelegator.setMaterial(View,int,int)` | `setMiViewMaterialType` | 指定材质类型 |
| `VivoMaterialBlurDelegator.setMaterialForce(View,int,int)` | `setMiGlass` 强应用 | 面板背景用的就是它 |
| `VivoMaterialBlurDelegator.setMaterialCornerRadius(View,CornerRadius)` | 面板圆角 | 圆角材质 |
| `VivoMaterialBlurDelegator.setMaterialAlpha(View,float)` | 面板透明度 | 透明度 |
| `VivoMaterialBlurDelegator.setMaterialCustomized(View,...)` | `setMiGlass` 定制配方 | 多组重载，直接定制模糊/泛光 |
| `VivoMaterialBlurDelegator.setMaterialMaskFusion(View,...)` | — | 遮罩融合 |
| `VivoMaterialBlurDelegator.setMaterialRegion(View,RectF,...)` | — | 区域材质 |
| `Material.host(View).setMaterialCustomized(BlurMaskParams).apply()` | `setMiGlass` | MaterialSDK 底层（`supportGlassEffect()` 需真机确认） |
| `MaterialParamProvider.getStrong/Medium/WeakBlurMaskParams(config)` | 模糊配方 | 直接复用 vivo 强弱档 |

---

## 3. 适配映射（HyperChanger 功能 → iQOO 实现方案）

> 可行性分级：🟢 低风险（直接做） / 🟡 中（需先摸清类结构） / 🔴 高（依赖私有结构，风险大）

### 3.1 面板（shade/控制中心背景）—— 🟢

HyperChanger 经典 CC 的 `applyPanelSurfaceMaterial`（4 种表面模式）对应：

| 模式 | iQOO 方案 |
|---|---|
| Default（跟随系统） | 不动作，保持 vivo 原生液态玻璃 |
| Solid（纯色圆角面板） | 直接给 `VivoBackground` / SuperCard 背景设 `GradientDrawable` + `clipToOutline` |
| Clear Frost（元素级透明磨砂） | `VivoMaterialBlurDelegator.setMaterialCustomized(View, ...)` 定制（用弱/中模糊参数） |
| Soft Glass（原生液态玻璃） | `VivoMaterialBlurDelegator.setMaterial(View, 强玻璃类型)` 或 `Material.host()...setMaterialCustomized(STRONG params)` |

**落地 hook 点**：
- SystemUI 进程：hook `VivoDynamicBlurBg` 的构造/`setMaterialBlur` 相关方法（反编译已定位 `setBlurRadius`、`setMaterialScale`、`setMaterialForce` 调用点）——这是面板背景材质入口
- upslide 进程：hook SuperCard 容器 addView / 根布局，改背景 Drawable + 圆角（qscard 的 BackgroundDim 已有 addView 抓层的先例）

### 3.2 磁贴布局 / 网格 / 尺寸 —— 🟡

HyperChanger 直接操作 `MiuiTileLayout` 私有字段（`mResourceColumns/mMaxAllowedRows/mCellHeight/mCellMarginHorizontal`）。

**iQOO 无 MiuiTileLayout**。vivo 的磁贴网格是插件 MVVM（`VivoQSModel` + `TileSizeEnum`）。适配路径二选一：
1. **改模型**（推荐）：hook `SuperQSTileRepository` / `QSConnectGroupTileInteractor` 的构造或查询方法，注入 `TileSizeEnum` 尺寸/行列数（既有 `Grid4` 已证明这条路走得通）
2. **改视图**：hook `VivoSuperQSGroupTileViewImpl` 的 `onLayout`/`updateResources` 后遍历子项调 `layoutParams`

> 需要先反编译插件 dex（`D:\rom\iqoo15\dump\SystemUIPlugin.apk`，127MB，本地有）读 `TileSizeEnum` 与模型字段。

### 3.3 磁贴样式（squircle / pill / glass card）—— 🟡

HyperChanger 在 `MiuiQSTileView` 上改 orientation/背景/内边距实现三种卡片。

**iQOO 方案**：hook `VivoSuperQS*TileViewImpl` 的 `onAttachedToWindow`（或父类方法），按设置改：
- `tileView.background` → `GradientDrawable(cornerRadius)` + 半透明白 + 描边（glass card 同款）
- `setPadding` / `clipChildren=false`
- 标签 `VivoQSLabelTextView` 字号/加粗（**既有模块已 hook 这个类**，`Grid4.hookCheckLabel`）

### 3.4 亮度条胶囊化/配色 —— 🟡

HyperChanger 直接读 `MiuiQSContainer` 字段 `brightnessView/footerBundle` 重排。

**iQOO 方案**：
- vivo 亮度条在 SystemUI 插件/主 dex（`com.vivo.systemui.qs.brightness.*`，主 dex 里确认存在）
- hook `VivoQSStatusContainer`/`BaseQsStatusContainer` 找 `brightness_fragment` 或亮度条布局，改
  `progressDrawable`（GradientDrawable 圆角）+ `thumb`（透明）
- 位置/边距：进容器 `onLayout` 后改 `MarginLayoutParams`
- 需要先反编译插件定位 vivo 亮度条视图类名（未验证）

### 3.5 音量条 —— 🟢（HyperChanger 是自绘注入）

HyperChanger 在经典 CC footer 里 **自建** `LinearLayout+SeekBar+图标+百分比+静音键`，不依赖小米类。

**iQOO 方案**：完全可移植（改注入位置为 vivo footer/`footerBundle` 等价容器）：
- 找一个 vivo 容器（`BaseQsStatusContainer` 内部 footer / 通知栏 footer view）在 `onLayout` 后注入
- 或直接注入到 SuperCard 窗口根布局底端
- 逻辑（音量监听、SeekBar 回写 AudioManager、配色）与设备无关，照搬

### 3.6 头部（大时钟/日期/运营商/编辑按钮）—— 🔴

HyperChanger 经典 CC 走 `MiuiQSHeaderView`；新版 CC 走 `miui.systemui.controlcenter.*` 六个控制器类（ControlCenterEditButtonController 等）。

**iQOO 方案**：
- vivo 头部是 `com.vivo.systemui.qs.BaseQsStatusContainer` 内部结构 + 插件时钟（`clock_styles.json` 在插件 assets 里，说明 vivo 头部时钟是可配置的）
- 改时钟字号/日期：**最稳路径是改 vivo 的系统设置**（云漾/主题自定义），而不是 hook
- 编辑按钮隐藏：hook `BaseQsStatusContainer` 找按钮视图 GONE（可行性需反编译确认字段）

### 3.7 页签指示器 / 拖拽手柄 —— 🟡

HyperChanger 直接改 `MiuiPageIndicator`。

**iQOO 方案**：vivo 的 QS 分页指示器在插件里（`vivo_qs_setting_*` lottie 可见分页 UI），需要先反编译定位类名，改 drawable 形状。**优先级低**（vivo 的翻页形态本来就接近）。

### 3.8 数据用量 / 运营商文本 —— 🟡→🔴

HyperChanger 操作 `MiuiQSPanel` footer 里的 dataUsage。

**iQOO 方案**：
- 数据用量：vivo 控制中心里"本月已用"卡片在插件里（qs 卡片体系之一），可 hook `VivoSuperQS*ConnectGroupTileViewImpl` 同族卡片改文本/颜色（既有模块的先例可复用）
- 运营商状态栏文本：HyperChanger 有 `StatusBarHooks`（net label），iQOO 已有信号 hook 先例，**不在 CC 适配范围**

---

## 4. 近期可实施方案（按 ROI 排序，全部非破坏性）

| # | 功能 | 对应 HyperChanger 能力 | 估时 | 风险 |
|---|---|---|---|---|
| P0-1 | 面板玻璃/圆角/透明度（软玻璃模式） | 经典 CC applyPanelSurfaceMaterial（Soft Glass / 圆角 / opacity） | 1 天 | 🟢 |
| P0-2 | 磁贴玻璃卡片样式（glass card 半透明白+描边） | CLASSIC_CC_TILE_STYLE_GLASS_CARD | 1 天 | 🟡 |
| P0-3 | 音量条自绘注入 | applyVolumeSliderRow | 0.5 天 | 🟢 |
| P1-1 | 磁贴尺寸/网格（行列数、间距） | applyTileLayoutResources | 1-2 天 | 🟡 |
| P1-2 | 亮度条胶囊+配色 | styleBrightnessSlider | 1 天 | 🟡 |
| P1-3 | 磁贴标签字号/加粗 | applyTileViewLayout label | 0.5 天 | 🟢 |
| P2-1 | 头部时钟字号/日期/编辑按钮 | 新版 CC header | 2 天+ | 🔴 |
| P2-2 | 数据用量卡片 | applyDataUsageStyling | 1 天 | 🟡 |
| P2-3 | 页签指示器 pill | pageIndicatorStyle | 1 天 | 🟡 |

## 5. 已有基础（batteryhollow 合并模块）可直接复用的部分

- **插件 ClassLoader 捕获**：`PluginLoaderProbe`（hook `ClassLoader.loadClass` + `PluginInstance` 构造 + 兜底轮询）——所有插件类 hook 的前置
- **插件类 hook 先例**：`Grid4`（网络卡 2x2 + WiFi 矢量）、`QsNetworkCardStyler`（connect 卡片样式）、`MediaCardStyler`（媒体按钮）——证明 `VivoSuperQS*TileViewImpl` 系列**只要不在布局/材质上越界就稳定**
- **MediaCardStyler** 里的媒体卡样式逻辑（HyperChanger 也有 media cover hook，可对照）
- 构建管线（`build.ps1` + verifier）+ 部署流程（软重启验证）均就绪

> ⚠️ 之前把 `classic-cc` 当作"直接复用"是错的：那套 hook 依赖小米类，**不能直接搬**。真正能复用的是 HyperChanger 的**视觉目标 + 参数体系 + 自绘组件**，载体换成 vivo 的类。

---

## 6. 前置条件与风险

1. **必须反编译插件**：`D:\rom\iqoo15\dump\SystemUIPlugin.apk`（127MB，已在本机）。用 baksmali/apktool 解出
   `TileSizeEnum`、`SuperQSTileRepository`、`VivoSuperQS*TileViewImpl` 的字段/方法签名后，P0-2/P1-1/P1-2 才能定稿。
2. **MaterialSDK 真机确认**：`Material.supportGlassEffect()` 返回值、`setMaterialForce(View,int,int)` 的 int 常量
   语义，需要一次**真机只读验证**（logcat + 反射，不杀进程）。若强玻璃类型常量未知，先试枚举常见值（Strong/Medium/Weak）。
3. **upslide 进程的 SuperCard 窗口结构**：qscard 的 `BackgroundDim` 只在 upslide 加过 view；面板背景接管的
   具体父容器需要一次 addView 探针（只读，不破坏）。
4. **不破坏原则**：所有验证只允许 logcat / screencap / 反射读；不允许 kill/force-stop/am 操作。
   软重启（激活 Vector 所需）是用户明确许可的唯一重启方式。
5. **部署节奏**：每完成一个 P0 项 → 构建 → 软重启 → logcat 验证 → 截图对比，再进下一项。

## 7. 参考文件索引

| 文件 | 用途 |
|---|---|
| `D:\rom\hyperchanger_src\app\src\main\java\btm\m\os4\systemuihook\ClassicControlCenterHook.kt` | 经典 CC 全实现（材质/磁贴/滑块/音量条） |
| `D:\rom\hyperchanger_src\app\src\main\java\btm\m\os4\systemuihook\ClassicControlCenterSettings.kt` | 全部可调参数与默认值 |
| `D:\rom\hyperchanger_src\app\src\main\java\btm\m\os4\systemuihook\HyperSystemUiModule.kt` | 新版 CC 控制器 + Glass 调参 |
| `D:\rom\iqoo15\decoded\smali\com\vivo\blur\VivoMaterialBlurDelegator.smali` | vivo 材质门面（setMaterial*/setMaterialCustomized） |
| `D:\rom\iqoo15\decoded\smali\com\vivo\systemui\statusbar\panel\background\VivoDynamicBlurBg.smali` | 面板动态模糊入口 |
| `D:\rom\iqoo15\decoded\smali\com\vivo\systemui\qs\BaseQsStatusContainer.smali` | vivo QS 容器（电量/亮度/头部） |
| `D:\rom\iqoo15\dump\SystemUIPlugin.apk` | 插件 APK（磁贴 MVVM 与卡片类所在，待反编译） |
| `D:\rom\lspbuild2\src\main\java\com\vivo\batteryhollow\PluginLoaderProbe.java` | 插件 ClassLoader 捕获（可复用） |
| `D:\rom\lspbuild2\src\main\java\com\vivo\batteryhollow\Grid4.java` | 既有插件卡片 hook 先例 |

---

*本文档只读完成，未修改设备、未运行任何破坏性命令。下一步待用户确认方向后进入 P0 实现。*
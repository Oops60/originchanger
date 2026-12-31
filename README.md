# OriginChanger

> 面向 vivo / iQOO（Android 17 / API 37）的 LSPosed 合并模块
> **控制中心玻璃适配（源自 HyperChanger 移植）· 镂空电量 · 网络卡片 · 媒体卡片**

[![License: AGPL-3.0](https://img.shields.io/badge/License-AGPL--3.0-yellow.svg)](LICENSE)

OriginChanger 是一个运行在 [LSPosed](https://github.com/LSPosed/LSPosed)
框架上的 Xposed 模块（现代 libxposed API 102），对 iQOO 15（V2505A / PD2505 /
Android 17）的系统 UI 做定制增强。模块是**合并模块**：早期「镂空电量」模块
（com.vivo.batteryhollow）与已并入的网络卡片四组件（原 qscard）能力、以及
HyperChanger 控制中心玻璃移植，统一以 **OriginChanger** 对外发布。

## App 设置界面

模块自带一个由 [Glassmio](https://github.com/NEORUAA/Glasmio)（iOS 27
Liquid Glass 风格的 Compose UI 库）实现的多 Tab 设置页，桌面图标打开的就是它：

```
src/main/kotlin/com/vivo/batteryhollow/SettingsActivity.kt
```

> ⚠️ 注意它在 **`src/main/kotlin/`** 下，不是 `src/main/java/`。
> 新增设置项请改这个文件（详见 [AGENTS.md](AGENTS.md) 第零节），
> 不要另起 Activity 或手撸 `LinearLayout` 页面。

当前四个 Tab：**外观 / 控制中心 / 二级菜单 / 状态 / 关于**。
其中「二级菜单」可编辑连接中心展开后的 7 个槽位（排序 + 开关），
改动通过 `/sdcard/originchanger/minihub.txt` 与 SystemUI 进程同步。

包含设置页的完整 APK 用 Gradle 流程构建：

```powershell
powershell -File tools\build-and-install.ps1
# → out/OriginChanger.apk（约 6.3 MB，已裁剪 SF Symbols 与 R8 压缩）
```

`build.ps1` 只编 Xposed 模块本体（约 0.2 MB），不含这个界面。

## 功能

| 模块 | 说明 |
|---|---|
| 🩸 镂空电池数字 | 状态栏电池 101 帧自定义素材，数字镂空精确到 1%，无重叠 |
| 🎴 网络卡片四宫格 | 控制中心网络卡片：去横线 + 2×2 布局 + 蓝牙 / WiFi 矢量图标（原 qscard 能力并入） |
| 🎵 媒体卡片 | 控制中心媒体卡片按钮图标定制 |
| 🪟 控制中心玻璃（P0-1） | 面板动态模糊增强：hook `VivoDynamicBlurBg.getDynamicBlurRadius()` 放大返回模糊数组 |
| 🧱 磁贴玻璃卡片（P0-2） | 磁贴材质增强：hook 插件 `VivoThreeLayerMaterialParamsKt` 各 getter + 消费链末端的 `BlurEffectApplier.applyBlurBg` / `VivoMaterialBlurDelegator.setMaterialCustomized`，做 iOS 风格「更实的奶玻璃」 |
| 📶 信号/状态栏微调 | 5G 文字、自定义箭头、状态栏 inset 内收、隐藏状态栏实时网速 |

## 致谢 HyperChanger

本项目的**控制中心玻璃部分的视觉目标与调参理念改编自
[HyperChanger](https://github.com/ColdP/HyperChanger)**（AGPL-3.0，作者 ColdP）。
HyperChanger 面向小米 HyperOS 4，其 hook 点是小米私有类；本项目把它们**重新实现在
vivo 自己的材质体系**（`com.spacesystem.materialsdk.Material`、
`com.vivo.blur.VivoMaterialBlurDelegator`、插件 `com.vivo.systemuiplugin`）上，
是"保留视觉目标、替换 hook 点"的移植作品。

> 许可与第三方声明详见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。

## 构建

```powershell
# 依赖：JDK 17+、Android SDK build-tools 37、platforms/android-37、
#       libxposed-classes.jar（API 102，compileOnly）
.\build.ps1
# 产物：out/OriginChanger-module.apk
```

关键环境变量在 `build.ps1` 顶部：`$JDK` `$BT` `$PLAT` `$API` `$KS`。

模块元数据：

- `META-INF/xposed/module.prop`：`minApiVersion=101` `targetApiVersion=102` `staticScope=false`
- `META-INF/xposed/java_init.list`：入口 `com.vivo.batteryhollow.OriginChangerModule`
- 作用域（推荐在 LSPosed 管理器中勾选）：`com.android.systemui`、`com.vivo.systemuiplugin`

## 部署（iQOO 15, USB serial 10AFA72R0F0039J）

```powershell
.\deploy_elegant.ps1     # push → pm install -r → 软重启 zygote → 验证注入
```

确认要点：

- 安装后到 **LSPosed 管理器**里确认模块显示 **OriginChanger**、已启用、作用域含
  `com.android.systemui` 与 `com.vivo.systemuiplugin`；
- 装完跑一次软重启：`su -c 'setprop ctl.restart zygote'`（框架级变更必须，USB 稳定）；
- 注入自检：`/data/user_de/0/com.android.systemui/originchanger.loaded`、
  `originchanger.qsglass.*.fired` 等标记文件。

## 设计文档

[HyperChanger 控制中心适配 iQOO15 设计文档](docs/HyperChanger控制中心适配iQOO15-设计文档.md)

## 许可

[AGPL-3.0](LICENSE) —— 因包含 HyperChanger（AGPL-3.0）的改编，本项目整体以
AGPL-3.0 发布，完整对应源码即本仓库。
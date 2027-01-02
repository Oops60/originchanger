# 交接：OriginChanger 控制中心三页（CcPages / CcMusicPage / CcSevenPage）

> 写给接手的人（或下一个 agent）。仓库：`D:\rom\lspbuild2`（OriginChanger，LSPosed/Xposed 模块）。
> 最后更新：2027-01-01。本文只描述「控制中心三页」这条线，不覆盖仓库其余功能。

---

## 0. 先看这三条（最容易翻车的地方）

1. **只装 `out/OriginChanger.apk`**（`tools/build-and-install.ps1` 产出的那个，约 7.2 MB）。
   `build.ps1` 产出的 `out/OriginChanger-module.apk`（约 0.2 MB）**绝对禁止 `pm install`** —— 已经出过 3 次事故（模块失效、界面消失）。
2. **第三页 `CcSevenPage` 不要动**。用户明确说过两次：第三页已经还原，尺寸旋钮不要碰。
   底部磁贴要改就改 `CcGridTuner`，不要改 `CcSevenPage`。
3. **不要凭感觉改，先看日志再改**。所有状态都写进 `CcFlowProbe` 的 `ccpages.mark`（见 §5），改完要真机验证再报。

---

## 1. 环境

| 项 | 值 |
|---|---|
| 仓库 | `D:\rom\lspbuild2` |
| 包名 | `com.android.originchanger`（2026-12-10 从 `com.vivo.batteryhollow` 改过来的） |
| 设备 | iQOO 15（V2505A / Android 17 / SDK 37），1440×3168，density 640（**1dp = 4px**） |
| 设备地址 | 网络 `192.168.5.23:5555`（**首选**）；USB `10AFA72R0F0039J` 经常掉线，别依赖 |
| 临时 root | 走 `su-temp-root` 模块（`ksud debug su`），**重启即失效**；用法 `ENV=/data/local/tmp/.mkshrc sh -ic 'su -c ...'` |
| shell | 用户偏好 bash（Git Bash/MSYS）。PowerShell 只在必要时用，且必须显式 `C:/Program Files/PowerShell/7/pwsh.exe`（不要用 `powershell` 这个名字，被 shim 劫持） |
| 屏幕坐标 | 上滑 `input swipe 600 2200 600 1800 250`；下滑 `input swipe 600 1800 600 2300 250` |

展开控制中心：`adb -s 192.168.5.23:5555 shell cmd statusbar expand-settings`
收起：`cmd statusbar collapse`（抓图前如果抓到了抖音/桌面页，先 collapse 再展开）

### 构建 + 安装

```bash
cd /d/rom/lspbuild2
"C:/Program Files/PowerShell/7/pwsh.exe" -NoProfile -ExecutionPolicy Bypass \
  -File "D:\rom\lspbuild2\tools\build-and-install.ps1" -DeviceId 192.168.5.23:5555
```

- 全流程约 130–150 秒，日志写 `build_installNN.log`，成功特征：`Success` → `lspd db apk_path: .../com.android.originchanger-xxx/base.apk` → `DONE`。
- 只安装不构建：加 `-SkipBuild`。
- 构建完 SystemUI 会重启（日志里 `systemui: <pid> 00:22`）。

---

## 2. 这条线在做什么

把原模块 `base(6).apk`（`com.haitai.hidecelltype`，v4.9.183 / vc 11695，vivo/iQOO OriginOS 7 的 libxposed 模块）的**三页控制中心**移植进 OriginChanger：

- 第 0 页：原生控制中心（爱心页，底部 12 个 1×1 圆形磁贴）
- 第 1 页：音乐卡片（iOS 媒体面板样式）
- 第 2 页：七合一（原模块的 sevenTile）

右侧有一条**页码栏（rail）**，三颗按钮 = 三页，未选中时半透明。

逆向产物在 `D:\rom\base6\`：`reports/REPORT.md`（467 行）+ `06_seven_rail_swipe.md`，jadx 源码 `base6/jadx_out/sources/com/haitai/hidecelltype/QsToolbar.java`（13,515 行）。
**移植蓝本行号**（指 `QsToolbar.java`）：

| 功能 | 行号 |
|---|---|
| 字段（panels / pageContents / springY / springStretch） | ~330–520 |
| `swipeArm`（手势接管判定） | 3797 |
| 锁轴合成 CANCEL | 3865–3873 |
| rail 尺寸与图标 | 4860–4929 |
| 玻璃（glassBg / glassDefaultBg / glassResetMaterial） | 4817+ |
| 七合一 sevenTile | 8116 |
| page2 布局 | 8232–8295 |
| `applyFrame(I)V`（smali 版本在 `apktool_out/smali/.../QsToolbar.smali:8210`） | 9772 `springDirection` |

---

## 3. 当前行为（用户确认过的规则，别改回去）

### 3.1 分页方向（用户纠正过两次，务必照做）

- 上滑：0 → 1 → 2。
- **在第 2 页（最后一页）继续上滑：不切页，只做弹性回弹**（`bounce(NP-1, -1)`，340ms `sin(PI*f)`，位移 0.055H，拉伸 0.028）。
- 下滑：2 → 1 → 0。
- **只有第 0 页下滑才放行给系统**（`if (dy > 0f && sPage == 0) { sState = 3; return false; }`），其余页面下滑 = 返回上一页。
- 用户原话：“1 不能切 3，3 不能切 1，不是说 2 和他们之间不能来回切换”——即 2↔1、2↔3 必须能来回切，只有 1↔3 禁止。

### 3.2 跟手

- 锁轴后每个 MOVE 调 `drag(ev)`：`f = dy/H` 夹 [-1,1]；当前页 `sTy = f`，相邻页 `1+f` / `-1+f` 跟进来；最后一页上滑阻尼 `f * 0.12f`。离场页拉伸用原模块公式 `0.075 * e * (1-e)`，峰值 `1.875%`；进入页按 `OFF_B/STR_B`（目标是音乐页）或 `OFF_A/STR_A` 采样，峰值约 `8.1–9.0%`。
- 松手阈值：`|f| >= 0.12f || v >= 0.40f`（v 单位 px/ms），且 `|dy| > 1.25|dx|` 且 `sPage == sSwipePage`。
- 回弹：`springBack()` / `runSpring()`，700ms 线性 + 43 点 `OFF_A/STR_A` 或 `OFF_B/STR_B` 表 + `tableFilter = [1,4,6,4,1]/16`；缩放必须是 `scaleX = 1/(1+stretch)`、`scaleY = 1+stretch`，原模块 `applyFrame` 的 `savedSx/savedSy` 也要乘回基准值。

### 3.3 基准（`sBaseTy` / `sBaseRec`）

- `captureNative()` 用 `WeakHashMap<View, float[]> sBaseRec` 记录「上次写入值 / 基准」：首次见 `base = actual - cur`；之后若 `|actual - rec[0]| > 0.5f` 就以实际值为新基准，否则沿用旧基准；`apply()` 写入后回写 `rec[0] = want`。
- **展开后 `postDelayed(700ms)` 清空 `sBaseRec` 再重采一次**——vivo 自己的展开动画期间采到的基准是错的（曾导致原生页整体下推 514px、底部磁贴漏到下一页）。
- 健康状态：`settle` 日志里 `base0=0.0`。

### 3.4 手势放行 / 接管

- 锁轴时必须给宿主发**合成 CANCEL**（坐标换算正确），否则原生容器 `visible=false` 收起。
- 第 1 页进度条/音量条命中（`CcMusicPage.barHit(ev)`）不接管手势，否则滑条拖不动。
- 第 0 页：`rawX > 0.72W` 或原生 slider 命中时不接管（照抄原模块 `swipeArm`）。
- 起点区：`rawX ∈ [0.05W, 0.93W]`，`rawY ∈ [0.16H, 0.85H]`。
- 锁定条件：`|dy| > 6dp && |dy| > 1.25|dx|`；横向 `|dx| > 12dp && |dx| >= |dy|` 放弃；窗口 1500ms。

---

## 4. 代码地图（`src/main/java/com/android/originchanger/`）

| 类 | 作用 | 关键点 |
|---|---|---|
| `CcPages.java` | 三页 + rail + 手势 + 动画 + 原生基准 | `sBaseTy`/`sBaseRec`/`captureNative`/`apply`/`drag`/`springBack`/`runSpring`/`bounce`/`select`/`cancelHost`/`restOffset`；`ensurePanel(i)` 插 index 0；`captureGroups()` 反射 `header/rvFirst/rvSecond/editHeader` |
| `CcMusicPage.java` | 第 1 页音乐卡片（iOS 媒体面板样式） | 见 §4.1 |
| `CcSevenPage.java` | 第 2 页七合一 | **不要动**：`discSize = px1028(rowW, 130)`、`tlp.leftMargin = px1028(rowW, square ? 58 : 201)` |
| `CcGlass.java` | vivo 液态玻璃材质（`VivoEffectSimpleView`） | 见 §4.2 |
| `CcGridTuner.java` | 磁贴尺寸/间距资源覆盖 | 见 §4.3 |
| `CcFlowProbe.java` | 日志探针 → `ccpages.mark` | `CcFlowProbe.append("ccpages.mark", msg)` |
| `PluginLoaderProbe.java` | 集中装 hook 的入口 | 新 hook 要在这里注册 |

### 4.1 CcMusicPage（2027-01-01 重写）

卡片：`0.80W × 0.65H`，左 `0.10W`，顶 `0.23H`，圆角 `0.11W`。
内部纵向 `LinearLayout`（左右 padding `0.06W`，上下 `0.03H`）：

1. 封面：正方形 `0.68W`，圆角 `0.055W`，`setClipToOutline`；未在播放时**不放占位图标**（iOS 是空的磨砂方块）。
2. 标题行：左标题 23sp 粗体白色（跑马灯）+ 右 `···`（点它 → `MediaRouter2.showSystemOutputSwitcher()`）。
3. 歌手：14sp `0x99FFFFFF`，空时 `GONE`。
4. 进度条：`0.028H` 高，track `0x40FFFFFF`，填充白色，**无滑块**；拖动 → `seekTo`。
5. 时间行：左当前 / 右总时长，12sp `0x99FFFFFF`，`--:--` 无曲目时。
   ⚠ 总时长必须 `sTotal.setGravity(Gravity.END)` —— 用 `LayoutParams.gravity` 没用（weight=1 时视图占满槽位）。
6. 播放控制：上一首 / 播放 / 下一首，`0.055H` 高，间距 `±0.145W`。
7. 音量行：小喇叭 + 滑条 + 大喇叭（`0.045H`）。
8. 隔空播放胶囊：居中 `0.24W × 0.034H`，`0x33FFFFFF` 圆角。

数据：`MediaSessionManager.getActiveSessions(null)` → 选播放状态得分最高的 controller；500ms tick；封面位图**只在曲目变化时取一次**（每 500ms 经 binder 拉会掉帧）。

### 4.2 CcGlass

- 玻璃类 `VivoEffectSimpleView` 只能通过**宿主 ClassLoader**（`VivoSuperQSContainer` 的 PathClassLoader）解析，否则 `ClassNotFoundException`。`setHostClassLoader(cl)` 要在安装前设好。
- `apply(ctx, parent, radius)` 会垫一层玻璃并把调用方的半透明背景清掉。
- **`apply(ctx, parent, radius, dayOnly=true)`**：强制用浅色（白天）材质——走 `setMaterialParam(light)`（单个参数，`VivoEffectHelper` 不做日夜切换），背景色走 `getDisabledBgColorRes(0, ...)`（0 = 白天）。
  用户要求：**音乐卡的专辑封面不分黑夜白天，永远是白天效果**。
- `resetMaterial(o, dark)`：`dark=false` 调 2 参 `setLightAndDarkMaterialParam(light, darkP)`，`dark=true` 调 3 参并传 `false`。
- `$UiModeChanged` 动作 → `resetMaterial(v, false)` + `defaultBg`；`$LiquidGlassChanged` → `resetMaterial(v, true)`。
- 已知坑：`sMatState` 用 `paramKey` 缓存，`setMaterialParam` 路径用 `"matday"+paramKey` 区分。

### 4.3 CcGridTuner（底部磁贴区）

用户说的「底部磁贴区」= 第 0 页底部 12 个 1×1 圆形磁贴。

- 旋钮：`TILE_1X1_W_DP` / `TILE_1X1_H_DP`。**当前 62 / 62 dp = 248px**（用户定的，真机量过 248px，行距 304px）。
- 曾经试过 68/68（272px），用户说太大，已调回 62/62。
- 其它常量：`COL_W_DP = 61.6f`、`COL_GAP_DP = 14.6f`、`TILE_2X1_H_DP = 138.2f`、`TILE_2X2_* = 138.2f`、`TILE_1X2_H_DP = 62.0f`、`scaleTo()`(677)、res 映射 762–843。
- **`CcScaleEnlarger` 是 DISABLED**（`install()` 直接 return）——旧缩放会错位且与 `CcIosTileHook` 冲突，别去开它。
- 参考图（用户给的 iOS 截图）底部磁贴实测 248px，和我们的 248px 一致。

---

## 5. 验证手段

- 日志：`/data/user_de/0/com.android.systemui/originchanger/ccpages.mark`
  用 `su -c 'tail -n 200 .../ccpages.mark'`，注意 `su -c '... | grep'` 的管道引号在设备端会报 `no closing quote`，**管道放宿主侧**。
- 日志关键行：
  - `settle p=… ty=a,b,c base0=… nat=… v1=… v2=…`
  - `select 0->1` / `bounce k=2 sign=-1` / `springBack p=2` / `down pass dy=…`
  - `lock dy=…` / `up dy=… v=… ok=true` / `music build WxH`
- 截图：`screencap -p /data/local/tmp/x.png` → `adb pull`，**pull 的目标要用 `D:/rom/tmp/x.png` 这种正斜杠原生路径**（`/d/rom/tmp/x.png` 会 `ls: cannot access`）。
- 像素测量用 PIL（沙箱**没有 numpy**）：`from PIL import Image`，纯 Python 循环找亮段。
- `execute_code` 里别用 `head/tail` 截断输出；大输出会落盘到 `Hermes/cache/pruned/...`，可用 `read_file` 读回。

---

## 6. 构建历史（最近这一段）

| build | 内容 | 结果 |
|---|---|---|
| 16–18 | 三页基准 / `bounce` / 下滑放行收窄 / UP 支持下滑返回 | 真机日志全对 |
| 19 | 跟手 `drag()` + `springBack()` + 阈值 `|f|>=0.12 || v>=0.40` | 已装，暴露 `base0=514.2002` |
| 20 | 展开后 700ms 重采基准 | `base0=0.0` |
| 21 | （误改）`CcSevenPage` discSize 130→235、leftMargin 201→300 | **已回滚**，用户要求别动第三页 |
| 22 | 底部磁贴 `TILE_1X1_*` 61.6/62.1 → 68/68（272px） | 已装，用户说太大 |
| 23 | 调回 62/62（248px） | 真机量 248px ✓ |
| 24 | **CcMusicPage 重写成 iOS 媒体面板** | 已装，用户说布局还要像 iOS |
| 25 | 音乐卡固定白天材质（`CcGlass.apply(..., true)`） | 已装 |
| 26 | 总时长右对齐（`setGravity(END)`）+ 收紧纵向间距防胶囊被裁 | 已装，截图确认 ✓ |

**当前已安装 = build 26**。`git status` 有 4 个未提交改动：`CcGlass.java`、`CcGridTuner.java`、`CcMusicPage.java`、`CcPages.java`。

---

## 6.1 横向切通知中心淡化（2026-01-02 修复，build 27）

**问题**：从音乐页/第三页横滑到通知中心时，音乐页/七合一没有跟着淡化。用户明确说原模块（`com.haitai.hidecelltype`）横向滑动正常淡化。

**根因**：原模块 `QsTrigger` 用 `OnPreDrawListener` 每帧驱动 `QsToolbar.tick()`，其中 `updateFollowX(f)` 读原生头部 `header.getAlpha()` 赋给 `followAlpha`，`applyEntry()` 里 `panels[i].setAlpha(gateAlpha * followAlpha)`。当前 `CcPages` 没有 PreDraw 驱动，只有 `Choreographer` 帧循环；窗口不可见后 `Choreographer` 帧回调不再被调度，`followAlpha` 永远不更新。

**修复**：
- `ensureNativeHeader()` 增加 `statusView` 字段兜底 + `findHeaderView()` 遍历子 View 找类名含 `Status/Header` 的 View（原来只找 `header` 字段，可能为空）。
- 新增 `ensurePreDrawLoop()`：在 `sHost` 上挂 `OnPreDrawListener`，每帧 `readExpansionFraction() → sampleHeaderAlpha(f) → updateDonorGate(f) → apply()`。在 `attach()` 里调用。
- 去掉 `GATE_FRAME` 循环条件里的 `|| sTempHidden`（那会让不可见窗口里 Choreographer 帧循环无限跑、日志刷屏）。
- `tf` 日志改为只在 `sFollowAlpha` 变化 > 0.01 且间隔 ≥100ms 时输出。

**真机验证（日志实锤）**：`input swipe 300 1600 1100 1600 250` 触发 `temp hide page=2`，随后帧日志：
```
tf f=1.0 fa=0.7263523 ga=1.0 vis=true p1=8/0.0 hdr=0/0.7263523/true
tf f=1.0 fa=0.54420644 ... rail=0/0.54420644
tf f=1.0 fa=0.28321886 ... rail=0/0.28321886
tf f=1.0 fa=0.06247896 ... rail=0/0.06247896
tf f=1.0 fa=0.0 ... rail=0/0.0
```
头部 alpha 逐帧下降，右侧栏 alpha 同步跟随到 0。用户确认"生效了"。

**遗留未验证（设备当时离线）**：
- 右滑到通知中心再回来，右侧栏是否恢复（`vis true ... wasTemp=true rail=0` 日志看起来正常，但没截图确认）。
- 从音乐页/第三页上滑收起时的淡化（`gate` 日志显示 `a` 逐帧下降，但那是 `sGateAlpha`，面板 alpha = `sAlpha*sGateAlpha*sFollowAlpha`，需要再确认）。
- 设备 192.168.5.23:5555 在 2026-01-02 14:5x 离线（`adb devices` 显示 offline / 无设备），重连后继续。

---

## 7. 未完成 / 未验证（接手先看）

- [ ] **音量条拦截**：滑条在页 1 可拖，但系统音量条在白名单放宽后没复测过。
- [ ] **七合一玻璃**：只确认 `effect=true` 且无 `glass fail`，没单独截过第 2 页。
- [ ] **卡顿**：怀疑是每 500ms 经 binder 拉封面位图，已加缓存，但没做 profiling。
- [ ] **rail 图标**：`rail0..2.png` 改白色 RGBA 后黑边是否消除，未真机确认。
- [ ] 未提交 git：4 个文件改动还在工作区，需要时 `git add` + commit（备份脚本是 `backup.ps1`）。
- [ ] 七合一的 7 个磁贴玻璃是否生效未验证。

---

## 8. 危险 / 禁忌

- **`MiniHub` tileId 14（vivo 互传）** 的 `readRealState` / `toggleRealState` 被**紧急禁用**（2026-12-08）：会触发 binder/transact 导致**整机软重启**。case 14 直接 `return false`，**永远不要启用**。
- `CcScaleEnlarger` 保持 DISABLED。
- 资源目录必须 `D:\rom\lspbuild2\res`。
- 不要把 `build.ps1` 的 `out/OriginChanger-module.apk` 装到设备。
- 重启设备会丢临时 root；用 root 命令前先确认 `su` 还活着。
- 用户不接受“视觉近似”，也不接受臆想：**先逆向/先看日志，再改代码**。

---

## 9. 用户偏好（沟通）

- 中文回复；结论先行，不要复述过程。
- 不要反复截图确认；改完代码 → 构建 → 安装 → 给结论。
- 用户描述“我要某行为是这样”是**需求**，不是 bug 报告。
- 用户说“线一直插着”时，不要归因于拔线（掉线是 adb 问题，改用网络地址）。
- 用户说“还原第三页”就是真的只动底部磁贴区。

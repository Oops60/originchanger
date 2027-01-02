# AGENTS.md — OriginChanger 项目约定

> 在这个仓库里工作的 agent 请先读本文件。
> 项目：OriginChanger（HyperChanger 的 OriginOS 移植），包名 **`com.android.originchanger`**。

> 🔴🔴 **2026-12-10 包名已正式从 `com.vivo.batteryhollow` 改为 `com.android.originchanger`。**
> 源码目录是 `src/main/java/com/android/originchanger/` 和
> `src/main/kotlin/com/android/originchanger/`。
> **`com/vivo/batteryhollow/` 已经不存在了。看到旧包名一律视为过时的记忆，不要据此改代码。**

---

## 🔴 零之前、视频/动画材料固定入口

控制中心动画录屏、抽帧、拼图、分析脚本已经在仓库外长期保存，**不要再向用户要视频，也不要找 ffmpeg**：

```text
D:\rom\analysis\cc-animation-20270102\
  README.md              # 已验证结论、关键时段、安全边界
  video_index.json       # 机器可读身份与时间索引
  videos\                # 四段原片，含 videos.sha256
  frames\ sheets\ data\  # 已抽帧、拼图、运动数据
  tools\analyze.py       # OpenCV + NumPy，不依赖 ffmpeg
  tools\run.ps1          # 自动寻找项目 Python
```

每次先跑：

```powershell
pwsh -NoProfile -File D:\rom\lspbuild2\tools\video-analysis.ps1 info
```

这个仓库内启动器会转发到固定目录的 `tools\run.ps1`；两者都可从任意工作目录运行。

四段身份已经人工按画面硬证据确认：

- `Screenrecording_20270102_021655.mp4`：iOS 长录屏。
- `video_20270102_021448.mp4`：iOS 短录屏（Dynamic Island 与 Apple 设置）。
- `video_20270102_021640.mp4`：目标机长录屏。
- `video_20270102_021520.mp4`：目标机短录屏（OriginOS 状态栏与 iQOO 桌面）。

两个短录屏过去曾被低分辨率均方误差标反，**禁止只靠相似度判断设备身份**。先读 `README.md` 和 `video_index.json`，完成动画改动后也要把新发现写回这两个文件。

---

## 🔴 零之一、部署铁律：只能装带界面的包（最高优先级）

**违反这一条会直接让用户的设置页消失，只留下 hook 功能。**

| 允许安装 | 禁止安装 |
|---|---|
| `out/OriginChanger.apk`（~6 MB，含 `SettingsActivity`） | `out/OriginChanger-module.apk`（~0.2 MB，**只有模块代码，没有界面**） |

> `build.ps1` 的产物 `OriginChanger-module.apk` **只能用来给 LSPosed 加载模块逻辑，
> 绝不能 `pm install` 到设备上**。装上去之后桌面图标一点就
> `ClassNotFoundException: com.android.originchanger.SettingsActivity` 闪退。
>
> **这个事故已经发生过 3 次（12-07、12-08、以及更早），每次都是我造成的。**
> `deploy_elegant.ps1` 已经内置 `Test-ApkHasUi` 预检会在这种情况下直接 throw，
> 但如果你绕过它直接 `pm install`，仍然会出问题。
>
> **动手装之前，先跑这一句自查：**
> ```powershell
> powershell -File .\tools\check-apk.ps1
> ```
> 它会检查当前装到设备上的包到底有没有界面。输出 `OK` 才继续。

### 装完必须验证

```powershell
adb shell "am start -n com.android.originchanger/.SettingsActivity"
adb shell "dumpsys activity activities | grep topResumedActivity"
```

必须是 `com.android.originchanger/.SettingsActivity`。**出现崩溃就立刻回滚。**

---

## ⚠️ 零、App 界面已经存在，不要另起炉灶

**桌面图标打开的是 `SettingsActivity`，一个 Glassmio（Compose）四 Tab 设置页。
源码在 `src/main/kotlin/com/android/originchanger/SettingsActivity.kt`。**

> 🔴 **它是 Kotlin，不在 `src/main/java/` 下。**
> 只 `grep`/`find` `*.java` 会看不到它，从而误以为"页面不存在"。
> 2026-12-07 已经因为这个问题误判过一次，另写了
> `MiniHubLayoutActivity` 顶掉了桌面入口。

### 想加新的设置项 / 页面，改这里

| 需求 | 改哪里 |
|---|---|
| 加一个 Tab | `SettingsActivity.kt` 的 `enum class Tab`（需要 `SfSymbol` 图标） |
| 给某个 Tab 加条目 | 对应的 `xxxItems()`（`LazyListScope` 扩展函数） |
| 加开关 | `GlasmioSwitchPreference`（记得回写状态并持久化） |
| 加可点击行 | `GlasmioListRow(title, subtitle, systemName, onClick = ...)` |

**不要**新建 Activity 当入口、不要用 `LinearLayout`/`TextView` 手撸页面。
现有 `MiniHubLayoutActivity` / `RepairActivity` 是历史遗留（后者在设置页里以「运行自愈」进入），
新功能一律做成设置页里的 Tab 或条目。

### 两个构建系统，共用同一份源码

| 构建 | 产物 | 用途 |
|---|---|---|
| `build.ps1` | `out/OriginChanger-module.apk`（~0.2 MB） | 只含 Xposed 模块代码，日常调试快速 |
| `tools/build-and-install.ps1` | `out/OriginChanger.apk`（~6.3 MB） | **含设置页的完整 APK**，用这个才有 UI |

`app/build.gradle.kts` 指向 `../src/main/java`、`../src/main/kotlin`、`../res`、
`../AndroidManifest.xml` —— **源码只有一份，不要复制到 `app/src/` 下**。

**新增的 Java 类放到 `src/main/java/com/android/originchanger/`**，两个构建都会带上。

### 构建陷阱

- **R8 增量构建不会重跑 keep 规则**，可能导致 `SettingsActivity` 被裁掉、点桌面图标直接闪退
  （`ClassNotFoundException`）。遇到就加 `--rerun-tasks`。
- APK 里的 `assets/glasmio/sfcompose/*.sfc` **必须是 STORED（不压缩）**，
  否则 `AssetManager.ACCESS_RANDOM` 寻址失败，所有 SF Symbols 图标静默消失。
- 裁剪 sfcompose 时必须保留 `symbols/index.json`、`symbols/resource-selection.json.sfgz`、
  `symbols/zzz.json`，丢了图标也全不显示。见 `tools/trim_sfcompose.py`。

---

### 怎么确认你装的 APK 带不带界面

```bash
# 带 UI：6 MB 左右，dex 里能找到 SettingsActivity
adb -s <dev> shell "sh /data/local/tmp/ksu-root.sh 'ls -l /data/app/*/com.android.originchanger*/base.apk'"

# 不带 UI：0.2 MB（build.ps1 的产物）—— 禁止安装
```

装错版本的表现：桌面图标点了没反应或闪退。

---

## ⚠️ 一、这台设备是临时 root，`su` 不可用

目标设备 **iQOO 15（V2505A / PD2505，Android 17 / SDK 37）**，
root 由用户用 realcred + SukiSU Nova 的 `ksud late-load` 注入，**重启即失效**。

### 拿 root 的方式（两种，都能用）

**方式一：`su`（已装兼容层，直接可用）**

```bash
adb shell "ENV=/data/local/tmp/.mkshrc sh -ic 'su -c id'"
# → uid=0(root) gid=0(root) context=u:r:ksu:s0
```

已装 KernelSU 模块 `su-temp-root`（`/data/adb/modules/su-temp-root/`），
把 `su -c CMD` 翻译成 `ksud debug su`。
**当前会话**必须带 `ENV=... sh -ic`（`.mkshrc` 往 PATH 里加 `/data/local/tmp`）；
**模块 overlay 生效后**（重启过一次）可以直接 `adb shell "su -c 'id'"`。

> 系统自带的 `/system/bin/su` 是 SukiSU Nova 的 userspace lease 假节点
> （`stat` 有、`open` 无、`execve` → EACCES），**不要直接调用它**。
> 装的模块会把它盖掉。

**方式二：`ksu-root.sh`（不依赖 PATH，最稳）**

```bash
adb shell "sh /data/local/tmp/ksu-root.sh 'id'"
adb shell "sh /data/local/tmp/ksu-root.sh 'ls -la /data/adb'"
```

**把命令塞进单引号。** PowerShell 里外层双引号、内层单引号。

> 设备用 **USB** 时优先级最高（`10AFA72R0F0039J`），比无线稳。
> `adb -s 10AFA72R0F0039J shell "..."`

### 关于 `su` 的真相（别再走弯路）

临时 root 下 `su` 失败**与 SELinux / TEE / 授权都无关**——
logcat 里没有任何 su 相关的 `avc: denied`。

**不要**再尝试：查 SELinux、怀疑 TEE、重装/切换 KernelSU 管理器、
`chmod 6755`、`mount -o rw,remount /system`（`/system` 走 overlayfs，根本没挂载）、
`chcon`。**全是永久 root 的做法，在这里无效。**

原理与手工排查过程见 `docs/AGENT-如何用root.md`。
重装模块：`powershell -File tools\install-su-module.ps1`

---

## ⚠️ 二、禁止擅自重启设备

临时 root 重启即失效，且会断无线 adb。**任何 `reboot`、`setprop ctl.restart zygote`
之前必须先问用户。**

---

## ⚠️ 三、别把 LSPosed 搞进安全模式

连续 `pkill -f com.android.systemui` **≥5 次** → LSPosed 进安全模式
（`lspctl status` 显示 `Safe mode: yes`，**所有模块全停**，只能重启 zygote 恢复）。

- 两次 SystemUI 重启之间**至少间隔 90 秒**
- `deploy_elegant.ps1` 已加硬防护（`.last_systemui_restart` 时间戳），会直接 throw
- **改一次代码 = 部署一次 = 验证一次**，不要连着试

---

## 四、调试这个模块的特殊技巧

### logcat 抓不到本模块的日志

`logcat -d | grep OriginChanger` **恒为空**，**不要据此判断模块没加载**。
（`log()` 被重定向或 TAG 被过滤。）

### 可靠证据是落盘文件

```
/data/user_de/0/com.android.systemui/originchanger/
  originchanger.loaded          onModuleLoaded 执行过（内容 "PID uptime 进程名"）
  originchanger.guard-tripped   Guard 判定崩溃循环（存在则本次不装 hook）
  originchanger.debug           调试旁路（存在则 Guard 完全失效）
  bigcorner.installed-3.mark    CcBigCardCorner.install() 成功
  groupexpand.*.mark            CcGroupExpand 各阶段标记
```

路径在 `/data/user_de/0/com.android.systemui/originchanger/`，
`originchanger.loaded` 等直接在 `/data/user_de/0/com.android.systemui/` 下。

### 判断设备上跑的是哪个版本

清空所有标记 → 重启一次 → **看写出了哪些标记名**。
标记名区分代码版本，不要靠"我以为部署了"来判断。

### apk_path 缓存坑

`pm install -r` 会换 APK 路径，LSPosed DB（`/data/adb/lspd/config/modules_config.db`
的 `modules` 表 `apk_path` 字段）**不会自动更新** → 加载旧 dex → "改了没生效"。
`deploy_elegant.ps1` 已自动同步。

---

## 五、已踩过的坑（改代码前必看）

1. **`VivoSuperQSConnectGroupTileViewImpl` 不重写 `onAttachedToWindow`**
   —— 方法在父类里。只查 `getDeclaredMethods()` 永远找不到，
   必须沿 `getSuperclass()` 链找。

2. **绝不要往 `brContainer` 里 `addView`**
   —— 它是 FrameLayout，加 `MATCH_PARENT` 的透明 View 会改变测量基准，
   把原本定位好的子 View（飞行模式）**挤错位**。已发生过一次。
   要挂交互就把 `brContainer` 自己设成 clickable。

3. **字符串替换可能静默失败**
   —— 每次改完代码都要 grep 确认改动真的写进去了，
   并检查编译产物里有没有新字符串。

---

## 六、部署

```powershell
cd D:\rom\lspbuild2
powershell -File .\build.ps1

# 只装，不重启（安全）
powershell -File .\deploy_elegant.ps1

# 装 + 重启 SystemUI（90 秒间隔保护）
powershell -File .\deploy_elegant.ps1 -Restart

# 装 + 重启 + 必要时重启 zygote 修复注入（有整机重启风险，慎用）
powershell -File .\deploy_elegant.ps1 -Restart -Heal
```

**默认不要带 `-Restart`**，先只装，验证时机由用户决定。

---

## 七、设备连接

- iQOO 15：`192.168.5.23`，端口**每次都变**（见过 5555 / 33469 / 34123 / 35025 / 44209）
- Redmi K20 Pro：`192.168.5.245:5555` ← **别连错**

扫端口见 `docs/AGENT-如何用root.md` 第 5 节。
确认设备：`adb shell getprop ro.product.model` 应为 `V2505A`。

---

## 八、用户偏好

- **诚实**：不确定就说不知道，不要编。搞错了要明确承认。
- **不弹可见的控制台窗口**。
- 用户会直接指出错误，认错，不要找借口。
- 改代码前先确认自己的理解对不对，方向错了越努力越远。

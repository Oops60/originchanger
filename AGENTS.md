# AGENTS.md — OriginChanger 项目约定

> 在这个仓库里工作的 agent 请先读本文件。
> 项目：OriginChanger（HyperChanger 的 OriginOS 移植），包名 `com.vivo.batteryhollow`。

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

`logcat -d | grep BatteryHollow` **恒为空**，**不要据此判断模块没加载**。
（`log()` 被重定向或 TAG 被过滤。）

### 可靠证据是落盘文件

```
/data/user_de/0/com.android.systemui/batteryhollow/
  batteryhollow.loaded          onModuleLoaded 执行过（内容 "PID uptime 进程名"）
  batteryhollow.guard-tripped   Guard 判定崩溃循环（存在则本次不装 hook）
  batteryhollow.debug           调试旁路（存在则 Guard 完全失效）
  bigcorner.installed-3.mark    CcBigCardCorner.install() 成功
  groupexpand.*.mark            CcGroupExpand 各阶段标记
```

路径在 `/data/user_de/0/com.android.systemui/batteryhollow/`，
`batteryhollow.loaded` 等直接在 `/data/user_de/0/com.android.systemui/` 下。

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

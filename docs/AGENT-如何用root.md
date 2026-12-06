# 教其他 agent 用 root（临时 root 环境）

> 目标读者：任何要在这台 iQOO 15 上跑 root 命令的 agent。
> **先读第 1 节，30 秒就能上手。** 后面是原理，出问题时再看。

---

## 1. 直接抄这三行（✅ 当前已验证可用）

```bash
# ① 先确认设备在线。USB 最稳，无线端口每次都变（连不上就扫）
adb devices
# 确认连对： iQOO 15 → getprop ro.product.model = V2505A

# ② 拿 root（唯一可靠方式；自动定位 ksud，不依赖 su/模块）
adb -s 10AFA72R0F0039J shell "sh /data/local/tmp/ksu-root.sh 'id'"
#    → uid=0(root) gid=0(root) context=u:r:ksu:s0

# ③ 执行任意 root 命令（把命令塞进单引号里）
adb -s 10AFA72R0F0039J shell "sh /data/local/tmp/ksu-root.sh 'ls -la /data/adb'"
```

**PowerShell 里也一样**，注意内层用单引号、外层用双引号：

```powershell
$d = "10AFA72R0F0039J"
adb -s $d shell "sh /data/local/tmp/ksu-root.sh 'cat /data/adb/lspd/config/modules_config.db > /sdcard/mc.db'"
adb -s $d pull /sdcard/mc.db .\mc.db
```

> 无线 adb 端口每次重开都变（见过 5555 / 33469 / 34123 / 35025 / 44209），
> 连不上时按第 5 节扫端口。**USB `10AFA72R0F0039J` 优先级最高。**

---

## 2. 绝对不要做的事

### ❌ 别用 `su`

```bash
adb shell "su -c id"     # → Permission denied
```

**这不是 SELinux 问题，不是 TEE 问题，不是授权问题。**
临时 root 下 `/system/bin/su` 是 SukiSU Nova 的 userspace lease 假节点：

| 操作 | 结果 |
|---|---|
| `ls -la /system/bin/su` | `-rwxr-xr-x 6844928`（看起来很正常） |
| `stat /system/bin/su` | `ino=5387418`（真实文件 ino 在 1.22 亿量级，差 20 倍） |
| `head -c 16 /system/bin/su` | `No such file or directory` |
| `su -c id` | `Permission denied`（execve 处 EACCES） |
| `logcat \| grep "avc:.*su"` | **完全为空** ← 所以绝不是 SELinux |

ksud 自己的 help 说得很清楚：

```
temporary-root — Best-effort userspace temporary root leases (not kernel-enforced)
```

未授权进程**连 su 存不存在都感知不到**。

### ❌ 别重启设备

临时 root 重启即失效，需要人工重新提权。**任何 `reboot` / `setprop ctl.restart zygote` 前必须征得用户同意。**

### ❌ 别连续重启 SystemUI

连续 `pkill -f com.android.systemui` ≥5 次 → LSPosed 进安全模式（`Safe mode: yes`）
→ **所有模块全停**，只能重启 zygote 才能恢复。间隔至少 90 秒。

---

## 3. 关于 `su`：当前会话已失效，别依赖它

`su-temp-root` 模块确实**已安装**（`/data/adb/modules/su-temp-root/`），
但其 shim 链路**在当前会话里是断的**：

```bash
# 实测（2026-12-06）→ 失败：
ENV=/data/local/tmp/.mkshrc sh -ic 'su -c id'
# /data/local/tmp/su[57]: head: inaccessible or not found
# /data/local/tmp/su[57]: sed: inaccessible or not found
# su: 找不到 ksud。临时 root 未生效，或 SukiSU Nova 未安装。
```

原因：`/data/local/tmp/su`（模块 shim）依赖 `head`/`sed` 在 PATH 里，
而 adb shell 会话里没有；它也定位不到 ksud。
**这不是授权/SELinux/TEE 问题**，是 shim 的依赖没就绪。

**要 `su` 就用回 `ksu-root.sh`（它不依赖 PATH、自己定位 ksud），别修 shim。**

---

## 4. 原理（出问题时看）

### 4.1 ksud 在哪

SukiSU Nova 把 **ksud 随机命名成 `lib*.so`**，放在自己 APK 的 lib 目录：

```bash
adb shell "pm path com.sukisu.nova"
# → /data/app/~~xxx==/com.sukisu.nova-yyy==/base.apk
#   对应 lib/arm64/libhbcotpfrnu.so  ← 这就是 ksud（6,844,928 字节，和 su 同大小）
```

### 4.2 怎么用它

```bash
KS=/data/app/~~xxx==/com.sukisu.nova-yyy==/lib/arm64/libhbcotpfrnu.so
adb shell "echo 'id' | $KS debug su"
```

**`debug su` 不支持 `-c`**，只能交互式，必须用 stdin 管道喂命令。

### 4.3 `ksu-root.sh` 做了什么

它就是把你传的命令用 `printf` 喂给 `debug su`，并自动按
`pm path` → `lib/arm64/lib*.so` → 大小 >1MB → `--version` 含 `ksud` 定位 ksud，
所以 **Nova 重装换了随机名也能用**。

```bash
adb shell "sh /data/local/tmp/ksu-root.sh '命令'"
```

脚本在仓库根目录 `ksu-root.sh`，如果设备上没有，重新 push：

```powershell
adb -s $D push D:\rom\lspbuild2\ksu-root.sh /data/local/tmp/ksu-root.sh
adb -s $D shell "chmod 755 /data/local/tmp/ksu-root.sh"
```

### 4.4 ksud 还能做什么

`temporary-root <set|clear|status|apply>`、`module`、`zygisk`、`late-load`、
`soft-reboot`、`install`、`sepolicy`、`profile`、`debug su|info|version`、
`kernel`、`susfs`、`umount`、`manager` 等。
**全部需要先有 root 才能调用**（除了 `debug su` 本身）。

---

## 5. 连不上设备怎么办

无线 adb 端口**每次重开都变**（见过 5555 / 33469 / 34123 / 35025 / 44209）。

已知设备：
- iQOO 15：`192.168.5.23` ← **目标设备**
- Redmi K20 Pro：`192.168.5.245:5555`（别搞错）

```powershell
# 扫 30000-50000 找端口
$ip = "192.168.5.23"
foreach ($p in 30000..50000) {
  try {
    $c = [System.Net.Sockets.TcpClient]::new()
    $t = $c.ConnectAsync($ip, $p)
    if ($t.Wait(60) -and $c.Connected) { "开放: $p" }
    $c.Close()
  } catch {}
}
adb connect 192.168.5.23:<port>
```

确认连对了设备：

```bash
adb shell getprop ro.product.model   # 应为 V2505A
```

---

## 6. 一句话总结

> **`su` 死了，用 `sh /data/local/tmp/ksu-root.sh '<命令>'`。**
> 记不住的话就照抄第 1 节。

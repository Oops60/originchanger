# iQOO 15 临时 root：正确的提权方法

> **给所有 agent 看**：这台机器是**临时 root**，`/system/bin/su` **永远不可用**。
> 不要再去试 `su -c`、SELinux、TEE、重装 KernelSU —— 那些都是永久 root 的思路，
> 在临时 root 下全部无效。直接用本文的方法。

## 一句话结论

```bash
adb shell "sh /data/local/tmp/ksu-root.sh 'id'"
# → uid=0(root) gid=0(root) context=u:r:ksu:s0
```

## 为什么 `su` 不能用

```
ls -la /system/bin/su    → -rwxr-xr-x  6,844,928        （看起来像真的）
stat /system/bin/su      → ino=5387418                  （真实文件 ino ≈ 1.22 亿）
head /system/bin/su      → No such file or directory
su -c id                 → Permission denied (EACCES at execve)
```

这是 SukiSU Nova 的 **userspace temporary-root lease** 机制。
ksud 自己的 help 写得很清楚：

> `temporary-root` — Best-effort userspace temporary root leases (**not kernel-enforced**)

未授权的进程**连 su 存不存在都感知不到**，所以 `stat` 有、`open` 无。
logcat 里**没有任何 su 相关的 avc denied**，所以不是 SELinux 问题。

## 正确做法

SukiSU Nova 把 **ksud 随机命名成 `lib*.so`**，放在自己 APK 的 lib 目录里：

```bash
adb shell "pm path com.sukisu.nova"
# → /data/app/~~xxx==/com.sukisu.nova-yyy==/base.apk
# 对应 lib/arm64/libhbcotpfrnu.so  ← 这就是 ksud（6844928 字节）
```

它的 `debug su` 子命令给出 `u:r:ksu:s0` 的 root shell。**注意它不支持 `-c`**，
必须用 stdin 管道喂命令：

```bash
KS=/data/app/~~xxx==/com.sukisu.nova-yyy==/lib/arm64/libhbcotpfrnu.so
adb shell "echo 'id' | $KS debug su"
# → uid=0(root) gid=0(root) context=u:r:ksu:s0
```

## 推荐：用封装脚本

仓库里有 [`ksu-root.sh`](../ksu-root.sh)，也已经推到设备上
`/data/local/tmp/ksu-root.sh`。它自动定位 ksud（按 `pm path` → `lib/arm64/lib*.so`
→ 大小 >1MB → `--version` 含 `ksud`），所以 Nova 重装换了随机名也能用。

```bash
# 通用形式
adb shell "sh /data/local/tmp/ksu-root.sh '<任意命令>'"

# 例子
adb shell "sh /data/local/tmp/ksu-root.sh 'ls -la /data/adb'"
adb shell "sh /data/local/tmp/ksu-root.sh 'cat /data/adb/lspd/config/modules_config.db > /sdcard/mc.db'"
```

如果设备上没有脚本，重新推一次：

```powershell
adb -s 192.168.5.23:44209 push D:\rom\lspbuild2\ksu-root.sh /data/local/tmp/ksu-root.sh
adb -s 192.168.5.23:44209 shell "chmod 755 /data/local/tmp/ksu-root.sh"
```

> 无线 adb 端口会变（见过 5555 / 34123 / 33469 / 44209）。
> 连不上时全端口扫 `192.168.5.23`，找 adb 监听端口。

## PowerShell 里怎么封装

[`deploy_elegant.ps1`](../deploy_elegant.ps1) 里的 `Invoke-Root` 函数就是范例：

```powershell
function Invoke-Root([string]$cmd) {
    $out = (adb -s $s shell "sh /data/local/tmp/ksu-root.sh '$cmd'" 2>&1 | Out-String)
    return $out.Trim()
}
```

注意脚本每次运行都会重新 push 最新的 `ksu-root.sh`，确保版本一致。

## ksud 其它可用子命令

`temporary-root <set|clear|status|apply>`、`module`、`zygisk`、`late-load`、
`soft-reboot`、`install`、`sepolicy`、`profile`、`debug su|info|version`、
`kernel`、`susfs` 等。它们同样需要先有 root 才能调用。

## 相关

- LSPosed 配置：`/data/adb/lspd/config/modules_config.db`（只有 root 能读）
- **apk_path 缓存坑**：`pm install -r` 后路径变了，LSPosed DB 不会自动更新，
  导致“改了没生效”。见 `docs/OriginChanger-展开组合磁贴研究.md` 与
  `deploy_elegant.ps1` 的同步逻辑。
- **绝对不要擅自重启**：临时 root 重启即失效。

# 部署 OriginChanger 到 iQOO15（自动识别设备：USB serial 或无线 adb 均可）
#
# 职责边界（按正规 Xposed 模块的部署方式）：
#   本脚本只做「安装 + 同步 LSPosed 记录」，**不自动重启任何进程**。
#   要让新代码生效，由调用方显式加 -Restart；不加就只安装。
#
#   ⚠ 为什么不再自动重启（2026-12-04 实证）：
#     · 每次部署都 pkill SystemUI，连发几次会让 LSPosed 判定崩溃循环、
#       进入安全模式（Safe mode: yes），所有模块全停。
#     · 每次部署都 setprop ctl.restart zygote，连续几次会导致整机重启，
#       SukiSU 内核模块被 seccomp 拦（could not retrieve kernelsu driver fd），
#       root 丢失。
#     这类「冷却 / 时间闸」是掩盖问题的补丁，不是机制；正确做法是不自动重启。
#
#   ⚠ pm install -r 后 APK 路径变化，LSPosed DB 的 modules.apk_path 不会自动
#     更新，daemon 仍按旧路径加载旧 dex → 视觉上「改了没生效」。
#     本脚本负责同步该字段。
#
# 用法：
#   powershell -File deploy_elegant.ps1                # 只安装（不动任何进程）
#   powershell -File deploy_elegant.ps1 -Restart       # 安装并重启 SystemUI
#   powershell -File deploy_elegant.ps1 -Restart -Heal # 必要时额外重启 zygote 修复注入
#   powershell -File deploy_elegant.ps1 -NoDebug       # 安装并关闭 Guard 调试旁路
param(
    [switch]$Restart,
    [switch]$Heal,
    [switch]$NoDebug
)
$ErrorActionPreference = 'Stop'
$apk = "D:\rom\lspbuild2\out\BatteryHollow.apk"
$DB  = "/data/adb/lspd/config/modules_config.db"

# 动态识别 iQOO15：遍历所有在线设备，取 model=V2505A/PD2505 的那个（排除 K20/raphael）
$s = $null
$devLines = adb devices | Select-Object -Skip 1 | Where-Object { $_ -match "\S+\s+device\s*$" }
foreach ($line in $devLines) {
    $dev = ($line -split "\s+")[0]
    $model = (adb -s $dev shell getprop ro.product.model 2>$null | Out-String).Trim()
    if ($model -match "V2505|PD2505") { $s = $dev; break }
}
if (-not $s) {
    throw "未找到 iQOO15（model V2505A/PD2505）！请用 USB 或无线 adb 连接后重试。"
}
Write-Host "目标设备: $s"

# ---- 预检：root 必须在，否则直接中止，绝不盲推 ----
$uid = (adb -s $s shell "su -c id" 2>$null | Out-String).Trim()
if ($uid -notmatch "uid=0") {
    throw "预检失败：root 不可用（$uid）。请先重启手机或打开 SukiSU 恢复 root，再部署。"
}
Write-Host "root 正常: $uid"

# ---- Guard 调试旁路 ----
if (-not $NoDebug) {
    adb -s $s shell "su -c 'touch /data/user_de/0/com.android.systemui/batteryhollow.debug'" 2>&1 | Out-Null
    Write-Host "调试旁路：开启（Guard 不生效）"
} else {
    adb -s $s shell "su -c 'rm -f /data/user_de/0/com.android.systemui/batteryhollow.debug'" 2>&1 | Out-Null
    Write-Host "调试旁路：关闭（Guard 生效）"
}

Write-Host "=== 1) push APK ==="
adb -s $s push $apk /data/local/tmp/originchanger.apk

Write-Host "=== 2) install -r ==="
adb -s $s shell "su -c 'pm install -r /data/local/tmp/originchanger.apk'"
if ($LASTEXITCODE -ne 0) { throw "install 失败" }

Write-Host "=== 3) 同步 LSPosed DB apk_path ==="
$pathLine = adb -s $s shell "pm path com.vivo.batteryhollow" | Select-Object -First 1
if ($pathLine -match 'package:(.+)') {
    $newPath = $matches[1].Trim()
    Write-Host "  新安装路径: $newPath"
    $sql = "UPDATE modules SET apk_path='$newPath' WHERE module_pkg_name='com.vivo.batteryhollow';"
    $sql | Set-Content -Path "$env:TEMP\oc_sync_path.sql" -Encoding UTF8
    adb -s $s push "$env:TEMP\oc_sync_path.sql" /data/local/tmp/oc_sync_path.sql 2>&1 | Out-Null
    adb -s $s shell "su -c 'sqlite3 $DB < /data/local/tmp/oc_sync_path.sql'" 2>&1
    Write-Host "  apk_path 已更新"
} else {
    Write-Host "  ⚠ 未读到安装路径，跳过（需手动处理）"
}

# ---- 可选：重启 SystemUI 让新 dex 生效 ----
if ($Restart) {
    Write-Host "=== 4) 重启 SystemUI ==="
    adb -s $s shell "su -c 'pkill -f com.android.systemui'" 2>&1
    Start-Sleep -Seconds 8
    $deadline = (Get-Date).AddSeconds(60)
    while ((Get-Date) -lt $deadline) {
        $p = (adb -s $s shell "pidof com.android.systemui" 2>$null | Out-String).Trim()
        if ($p) { Write-Host "  SystemUI 已重启 pid=$p"; break }
        Start-Sleep -Seconds 3
    }
    Start-Sleep -Seconds 12

    if ($Heal) {
        # 仅显式指定时执行：daemon 被重启过 / 退出安全模式后，注入会断，
        # 此时只有重启 zygote 才能恢复（代价：可能触发整机重启）。
        $st = (adb -s $s shell "su -c '/data/adb/modules/zygisk_lsposed/lspctl status'" 2>&1 | Out-String)
        if ($st -match "System server:\s*not connected" -or $st -match "Safe mode:\s*yes") {
            Write-Host "  ⚠ LSPosed 注入断开（或安全模式），-Heal 生效，重启 zygote…"
            adb -s $s shell "su -c 'setprop ctl.restart zygote'" 2>&1 | Out-Null
            Start-Sleep -Seconds 40
            for ($i = 0; $i -lt 12; $i++) {
                Start-Sleep -Seconds 5
                $b = (adb -s $s shell "getprop sys.boot_completed" 2>$null | Out-String).Trim()
                if ($b -eq "1") { break }
            }
            Write-Host "  zygote 已重启"
        } else {
            Write-Host "  注入正常，无需 -Heal"
        }
    }
} else {
    Write-Host "=== 4) 跳过重启（未指定 -Restart）==="
    Write-Host "  新代码将在下次 SystemUI / 设备重启后生效"
}

Write-Host "=== 5) 状态 ==="
adb -s $s shell "su -c '/data/adb/modules/zygisk_lsposed/lspctl status'" 2>&1 | Select-String "Safe mode|System server|Modules:"
$trip = (adb -s $s shell 'su -c "cat /data/user_de/0/com.android.systemui/batteryhollow.guard-tripped 2>/dev/null"' 2>&1 | Out-String).Trim()
if ($trip) {
    Write-Host "  ⚠ Guard 已触发（本次未接管）：$trip"
} else {
    Write-Host "  Guard 未触发"
}
adb -s $s shell 'su -c "cat /data/user_de/0/com.android.systemui/batteryhollow.loaded 2>/dev/null"' 2>&1

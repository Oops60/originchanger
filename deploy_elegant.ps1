# 部署 OriginChanger 到 iQOO15（自动识别设备：USB serial 或无线 adb 均可）
#
# ⚠ 关键坑（2026-12-03 实证）：pm install -r 后 APK 路径变化，
#   LSPosed DB 的 modules.apk_path 不会自动更新，daemon 仍按旧路径
#   加载旧 dex → 视觉上"改了没生效"。本脚本自动同步 apk_path：
#   install → 读 pm path → UPDATE DB apk_path → 重启 SystemUI。
#
# 用法：
#   powershell -File deploy_elegant.ps1            # 部署并开启 Guard 调试旁路
#   powershell -File deploy_elegant.ps1 -NoDebug   # 部署且关闭旁路（验证真实稳定性）
param(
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

# ---- 调试旁路：默认开启，让连续调试不会被 Guard 拦 ----
# 验证真实稳定性时用 -NoDebug 关闭，让 Guard 真正生效。
if (-not $NoDebug) {
    adb -s $s shell "su -c 'touch /data/user_de/0/com.android.systemui/batteryhollow.debug'" 2>&1 | Out-Null
    Write-Host "调试旁路：已开启 batteryhollow.debug（Guard 不生效）"
} else {
    adb -s $s shell "su -c 'rm -f /data/user_de/0/com.android.systemui/batteryhollow.debug'" 2>&1 | Out-Null
    Write-Host "调试旁路：已关闭（Guard 正常生效）"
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

# ---------------------------------------------------------------
# ⚠ 稳定性铁律（2026-12-04 血泪教训）：
#   旧版每次都 `setprop ctl.restart zygote`（软重启整个框架）。在 iQOO15 上
#   连续几次会导致：整机重启 → SukiSU 内核模块加载失败（seccomp 拦截）
#   → root 丢失 → LSPosed 模块全部失效。
#   现在改为：
#     · 绝不重启 zygote，只重启 com.android.systemui 这一个进程；
#     · LSPosed daemon 保持不动（模块 dex 已随 APK 更新，SystemUI 重起即重读）；
#     · 加冷却保护：距上次部署 < 120 秒直接拒绝，避免连点把系统搞崩。
# ---------------------------------------------------------------

$stampFile = Join-Path $env:TEMP "oc_last_deploy.txt"
if (Test-Path $stampFile) {
    $last = [int](Get-Content $stampFile -Raw).Trim()
    $now = [int][double]::Parse((Get-Date -UFormat %s))
    $gap = $now - $last
    if ($gap -lt 120) {
        throw "冷却中：距上次部署仅 ${gap}s（需 ≥120s）。频繁部署会把系统搞崩，请稍候。"
    }
}

Write-Host "=== 4) 重启 SystemUI（只重启这一个进程，不动 zygote）==="
adb -s $s shell "su -c 'pkill -f com.android.systemui'" 2>&1
Start-Sleep -Seconds 8
$deadline = (Get-Date).AddSeconds(60)
while ((Get-Date) -lt $deadline) {
    $p = (adb -s $s shell "pidof com.android.systemui" 2>$null | Out-String).Trim()
    if ($p) { Write-Host "  SystemUI 已重启 pid=$p"; break }
    Start-Sleep -Seconds 3
}
Start-Sleep -Seconds 12

# ---- 自愈：LSPosed 注入断开时（daemon 被重启过 / 安全模式退出后），
#      SystemUI 重启无法重新注入，此时才需要重启 zygote。
#      正常情况下绝不重启 zygote（避免整机重启风险）。----
$st = (adb -s $s shell "su -c '/data/adb/modules/zygisk_lsposed/lspctl status'" 2>&1 | Out-String)
if ($st -match "System server:\s*not connected" -or $st -match "Safe mode:\s*yes") {
    Write-Host "  ⚠ LSPosed 注入断开（或安全模式），重启 zygote 恢复…"
    adb -s $s shell "su -c 'setprop ctl.restart zygote'" 2>&1 | Out-Null
    Start-Sleep -Seconds 40
    for ($i = 0; $i -lt 12; $i++) {
        Start-Sleep -Seconds 5
        $b = (adb -s $s shell "getprop sys.boot_completed" 2>$null | Out-String).Trim()
        if ($b -eq "1") { break }
    }
    Write-Host "  zygote 已重启，注入恢复"
}
[int][double]::Parse((Get-Date -UFormat %s)) | Set-Content -Path $stampFile
Write-Host "  boot_completed = $(adb -s $s shell 'getprop sys.boot_completed')"

Write-Host "=== 6) 验证 ==="
adb -s $s shell 'su -c "cat /data/user_de/0/com.android.systemui/batteryhollow.loaded 2>/dev/null"'
adb -s $s shell 'su -c "cat /data/user_de/0/com.android.systemui/batteryhollow.qsglass.panel-glass.fired 2>/dev/null"'
adb -s $s shell 'su -c "cat /data/user_de/0/com.android.systemui/batteryhollow.qsglass.consumer-setMaterial.fired 2>/dev/null"'
Write-Host "--- Guard 状态 ---"
$trip = (adb -s $s shell 'su -c "cat /data/user_de/0/com.android.systemui/batteryhollow.guard-tripped 2>/dev/null"' 2>&1 | Out-String).Trim()
if ($trip) {
    Write-Host "  ⚠ Guard 已触发（模块本次未接管）：$trip"
    Write-Host "  → 说明判定为崩溃循环。确认系统稳定后删除该文件即恢复；调试可 touch batteryhollow.debug"
} else {
    Write-Host "  Guard 未触发（正常）"
}
$dbg = (adb -s $s shell 'su -c "ls /data/user_de/0/com.android.systemui/batteryhollow.debug 2>/dev/null"' 2>&1 | Out-String).Trim()
if ($dbg) { Write-Host "  调试旁路：开启（Guard 不生效）" } else { Write-Host "  调试旁路：关闭（Guard 生效）" }
adb -s $s shell "su -c '/data/adb/modules/zygisk_lsposed/lspctl status'" 2>&1 | Select-String "System server|Safe mode|Modules:"
Write-Host "完成。打开控制中心确认玻璃效果。"
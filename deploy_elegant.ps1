# 部署 OriginChanger 到 iQOO15（自动识别设备：USB serial 或无线 adb 均可）
#
# ⚠ 关键坑（2026-12-03 实证）：pm install -r 后 APK 路径变化，
#   LSPosed DB 的 modules.apk_path 不会自动更新，daemon 仍按旧路径
#   加载旧 dex → 视觉上"改了没生效"。本脚本自动同步 apk_path：
#   install → 读 pm path → UPDATE DB apk_path → 重启 daemon → 软重启 zygote。
#
# 用法：powershell -File deploy_elegant.ps1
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

Write-Host "=== 4) 重启 daemon（--force）==="
adb -s $s shell "su -c '/data/adb/modules/zygisk_lsposed/lspctl stop'" 2>&1
Start-Sleep -Seconds 3
adb -s $s shell "su -c 'nohup /data/adb/modules/zygisk_lsposed/daemon --force >/dev/null 2>&1 &'" 2>&1
Start-Sleep -Seconds 4

Write-Host "=== 5) 软重启 zygote（加载新 dex）==="
adb -s $s shell "su -c 'setprop ctl.restart zygote'"
Start-Sleep -Seconds 22
Write-Host "  boot_completed = $(adb -s $s shell 'getprop sys.boot_completed')"

Write-Host "=== 6) 验证 ==="
adb -s $s shell 'su -c "cat /data/user_de/0/com.android.systemui/batteryhollow.loaded 2>/dev/null"'
adb -s $s shell 'su -c "cat /data/user_de/0/com.android.systemui/batteryhollow.qsglass.panel-glass.fired 2>/dev/null"'
adb -s $s shell 'su -c "cat /data/user_de/0/com.android.systemui/batteryhollow.qsglass.consumer-setMaterial.fired 2>/dev/null"'
adb -s $s shell "su -c '/data/adb/modules/zygisk_lsposed/lspctl status'" 2>&1 | Select-String "System server|Modules:"
Write-Host "完成。打开控制中心确认玻璃效果。"
# 一键部署：编译 -> root 安装 -> 清 Guard -> 重启 SystemUI
#
# 为什么要清 Guard：Guard 在 180s 窗口内累计到 4 次装载就跳过 hook（防崩溃循环）。
#   反复调试时会一直被判定为异常重启，表现为「模块像没生效」。
#   ⚠ 落盘路径是 /data/user_de/0/com.android.systemui/originchanger.guard，
#      不是 /data/system/ —— 删错路径会白忙一轮。
$ErrorActionPreference = 'Stop'

$ROOT = "D:\rom\lspbuild2"
$ADB  = "D:\Android_SDK\platform-tools\adb.exe"
$APK  = "$ROOT\out\OriginChanger-module.apk"
$PKG  = "com.android.originchanger"

function Invoke-Adb {
    param([Parameter(ValueFromRemainingArguments = $true)][string[]]$Args)
    $out = & $ADB @Args 2>&1
    return $out
}

Write-Host "=== 1) 编译 ==="
& "C:\Program Files\PowerShell\7\pwsh.exe" -NoLogo -NoProfile -File "$ROOT\build.ps1" |
    Where-Object { $_ -match '^===|失败|error' }
if (-not (Test-Path $APK)) { throw "构建产物不存在: $APK" }

Write-Host "=== 2) 推送 + root 安装 ==="
Invoke-Adb push $APK /data/local/tmp/bh.apk | Out-Null
$r = Invoke-Adb shell "su -c 'pm install -r -d /data/local/tmp/bh.apk'"
Write-Host "  $r"

Write-Host "=== 3) 校验设备端 md5 ==="
$local = (Get-FileHash $APK -Algorithm MD5).Hash.ToLower()
$dev = (Invoke-Adb shell "su -c 'md5sum `$(pm path $PKG | cut -d: -f2)'") -join ''
if ($dev -match '([0-9a-f]{32})') {
    $devHash = $Matches[1]
    Write-Host "  local=$local"
    Write-Host "  device=$devHash"
    if ($devHash -ne $local) { throw "设备端 APK 与本地不一致，安装未生效" }
} else {
    Write-Host "  !! 取不到设备端 md5: $dev"
}

Write-Host "=== 4) 清 Guard ==="
$g = Invoke-Adb shell "su -c 'rm -f /data/user_de/0/com.android.systemui/originchanger.guard /data/data/com.android.systemui/originchanger.guard /data/user/0/com.android.systemui/originchanger.guard; ls /data/user_de/0/com.android.systemui/ | grep -i hollow || echo CLEARED'"
Write-Host "  $g"

Write-Host "=== 5) 重启 SystemUI ==="
Invoke-Adb shell "su -c 'kill -9 `$(pidof com.android.systemui)'" | Out-Null
Start-Sleep -Seconds 8
$pid2 = Invoke-Adb shell "pidof com.android.systemui"
Write-Host "  new pid = $pid2"
Write-Host "=== 完成 ==="

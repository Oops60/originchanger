param(
    [string]$DeviceId = ""
)

# ============================================================
#  用 root 静默安装 APK（绕过设备上的权限确认弹窗）
#
#  用法：
#      powershell -File tools\install-apk-root.ps1
#      powershell -File tools\install-apk-root.ps1 -DeviceId 10AFA72R0F0039J
# ============================================================

$ErrorActionPreference = "Stop"
$ROOT = Split-Path -Parent $PSScriptRoot
Set-Location $ROOT

$apk = Join-Path $ROOT "app\build\outputs\apk\release\app-release.apk"
if (-not (Test-Path $apk)) { throw "APK not found: $apk (run gradle assembleRelease first)" }

if (-not $DeviceId) {
    $lines = adb devices | Select-String "device$"
    $usb = $lines | Where-Object { $_ -notmatch ":\d+" }
    if ($usb) {
        $DeviceId = ($usb | Select-Object -First 1).ToString().Split("`t")[0]
    } else {
        $DeviceId = ($lines | Select-Object -First 1).ToString().Split("`t")[0]
    }
}
if (-not $DeviceId) { throw "no device" }
$s = $DeviceId
Write-Host "device: $s"

# root precheck
$uid = (adb -s $s shell "sh /data/local/tmp/ksu-root.sh 'id'" 2>&1 | Out-String).Trim()
if ($uid -notmatch "uid=0") { throw "root unavailable: $uid" }
Write-Host "root: $uid"

Write-Host "=== push APK ==="
adb -s $s push $apk /data/local/tmp/originchanger.apk 2>&1 | Select-Object -Last 1

Write-Host "=== silent install (as root) ==="
# pm install 以 root 身份执行，不会弹确认框
$out = (adb -s $s shell "sh /data/local/tmp/ksu-root.sh 'pm install -r /data/local/tmp/originchanger.apk'" 2>&1 | Out-String).Trim()
Write-Host $out

if ($out -notmatch "Success") {
    # 回退：用 pm 的 -S 流式安装（仍是 root 上下文）
    Write-Host "retry via stdin stream..."
    $out2 = (adb -s $s shell "sh /data/local/tmp/ksu-root.sh 'pm install -r -t /data/local/tmp/originchanger.apk'" 2>&1 | Out-String).Trim()
    Write-Host $out2
    if ($out2 -notmatch "Success") { throw "install failed" }
}

Write-Host "=== verify ==="
$ver = (adb -s $s shell "dumpsys package com.android.originchanger | grep -E 'versionName|versionCode|lastUpdateTime'" 2>&1 | Out-String).Trim()
Write-Host $ver

Write-Host "SUCCESS"

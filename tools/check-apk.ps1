# ============================================================
#  check-apk.ps1 — 装 APK 之前先跑这个
#
#  作用：检查设备上当前装的包到底有没有界面。
#  背景：build.ps1 产出的 OriginChanger-module.apk 只有 Xposed 模块代码、没有
#        SettingsActivity。不小心 pm install 上去，桌面图标就会闪退，
#        用户看到的现象是「App 打不开，只有 hook 功能」。
#        这个事故已经发生过 3 次，所以有了这个脚本。
#
#  用法：
#      powershell -File tools\check-apk.ps1
#      powershell -File tools\check-apk.ps1 -DeviceId 192.168.5.23:5555
#
#  退出码：0 = 正常；1 = 有问题（装的是无界面包 / 找不到设备 / 打不开）
# ============================================================
param(
    [string]$DeviceId = ""
)

$ErrorActionPreference = "Stop"
$PKG = "com.android.originchanger"
$OLD_PKG = "com.vivo.batteryhollow"
$MIN_UI_SIZE = 3000000   # 含 UI 的包约 6 MB；纯模块包约 0.2-0.3 MB

# ---------- 找设备 ----------
if (-not $DeviceId) {
    $lines = adb devices | Select-Object -Skip 1 | Where-Object { $_ -match "\S+\s+device\s*$" }
    foreach ($line in $lines) {
        $dev = ($line -split "\s+")[0]
        $model = (adb -s $dev shell getprop ro.product.model 2>$null | Out-String).Trim()
        if ($model -match "V2505|PD2505") { $DeviceId = $dev; break }
    }
}
if (-not $DeviceId) {
    Write-Host "FAIL: 没找到 iQOO15（model V2505A/PD2505）。" -ForegroundColor Red
    exit 1
}
Write-Host "设备: $DeviceId"
adb -s $DeviceId root 2>&1 | Out-Null
$R = "/data/local/tmp/ksu-root.sh"

function Rsh([string]$cmd) {
    (adb -s $DeviceId shell "sh $R '$cmd'" 2>&1 | Out-String).Trim()
}

$uid = Rsh "id"
if ($uid -notmatch "uid=0") {
    Write-Host "WARN: root 不可用（$uid），以下检查可能不完整" -ForegroundColor Yellow
}

# ---------- 1) 旧包是否还残留 ----------
$old = (adb -s $DeviceId shell "pm list packages $OLD_PKG" 2>&1 | Out-String).Trim()
if ($old -match $OLD_PKG) {
    Write-Host "WARN: 旧包 $OLD_PKG 仍然存在，两个模块会同时 hook SystemUI" -ForegroundColor Yellow
    Write-Host "      清理命令: adb shell pm uninstall $OLD_PKG"
}

# ---------- 2) 新包装没装 ----------
$installed = (adb -s $DeviceId shell "pm list packages $PKG" 2>&1 | Out-String).Trim()
if ($installed -notmatch $PKG) {
    Write-Host "FAIL: $PKG 没有安装。" -ForegroundColor Red
    Write-Host "      正确装法: powershell -File tools\build-and-install.ps1"
    exit 1
}

# ---------- 3) APK 体积 ----------
$apkPath = (Rsh "pm path $PKG" -replace "package:", "").Trim()
if (-not $apkPath) {
    Write-Host "FAIL: 拿不到 $PKG 的 apk 路径" -ForegroundColor Red
    exit 1
}
$sizeLine = (Rsh "stat -c '%s' '$apkPath'" 2>&1 | Out-String).Trim()
$size = 0
if (-not [int]::TryParse($sizeLine, [ref]$size)) { $size = 0 }

Write-Host ("APK: {0}" -f $apkPath)
Write-Host ("大小: {0:N0} 字节 ({1:N1} MB)" -f $size, ($size / 1MB))

if ($size -lt $MIN_UI_SIZE) {
    Write-Host ""
    Write-Host "FAIL: 装的是【无界面】的模块包！" -ForegroundColor Red
    Write-Host "      $PKG 只有 {0:N0} 字节，正常的含 UI 包约 6 MB。" -f $size
    Write-Host "      这样桌面图标点了会闪退（ClassNotFoundException）。"
    Write-Host ""
    Write-Host "      修复: powershell -File tools\build-and-install.ps1"
    exit 1
}

# ---------- 4) dex 里有没有 SettingsActivity ----------
$hasUi = (Rsh "unzip -p '$apkPath' classes.dex 2>/dev/null | grep -c SettingsActivity || echo 0" | Out-String).Trim()
if ($hasUi -match '^0$') {
    Write-Host "FAIL: APK 的 dex 里找不到 SettingsActivity" -ForegroundColor Red
    Write-Host "      修复: powershell -File tools\build-and-install.ps1"
    exit 1
}

# ---------- 5) 真的能打开吗 ----------
adb -s $DeviceId shell "am force-stop $PKG" 2>&1 | Out-Null
Start-Sleep -Milliseconds 500
$startOut = (adb -s $DeviceId shell "am start -n $PKG/.SettingsActivity" 2>&1 | Out-String).Trim()
Start-Sleep -Seconds 3
$top = (adb -s $DeviceId shell "dumpsys activity activities | grep -m1 topResumedActivity" 2>&1 | Out-String).Trim()
$crash = (adb -s $DeviceId shell "logcat -d -b crash -t 40 2>/dev/null | grep -c $PKG" 2>&1 | Out-String).Trim()

if ($top -notmatch "originchanger/\.SettingsActivity") {
    Write-Host "FAIL: SettingsActivity 没有成为前台页面" -ForegroundColor Red
    Write-Host "      start: $startOut"
    Write-Host "      top  : $top"
    Write-Host "      看崩溃: adb logcat -d -b crash | grep originchanger"
    exit 1
}
if ($crash -match '^[1-9]') {
    Write-Host "WARN: crash buffer 里有 $crash 条相关记录（可能是旧的）" -ForegroundColor Yellow
}

Write-Host ""
Write-Host "OK: 界面正常，SettingsActivity 在前台。" -ForegroundColor Green
Write-Host "    top: $top"
exit 0

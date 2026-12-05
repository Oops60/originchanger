# 稳定连接 iQOO 15（USB 优先，自动切无线）
#
# 用法:
#   .\connect.ps1           # 自动
#   .\connect.ps1 -Usb       # 强制用 USB
#
# 逻辑:
#   1. 先看 USB 在不在（10AFA72R0F0039J）
#   2. USB 在 → 读出 wlan0 IP + adbd 端口 → 开 tcpip 5555 → 连无线
#   3. USB 不在 → 直接用已知 IP 连 5555
#   4. 最后校验设备型号必须是 V2505A

param(
    [switch]$Usb,
    [string]$UsbSerial = "10AFA72R0F0039J",
    [string]$KnownIp = "192.168.5.23",
    [int]$TcpPort = 5555
)

$ErrorActionPreference = "Continue"

function Get-IqooSerial {
    $lines = adb devices -l 2>&1
    foreach ($ln in $lines) {
        if ($ln -match "model:V2505A") {
            return ($ln -split "\s+")[0]
        }
    }
    return $null
}

function Test-UsbPresent {
    $lines = adb devices 2>&1
    foreach ($ln in $lines) {
        if ($ln -match "^$UsbSerial\s+device") { return $true }
    }
    return $false
}

Write-Host "=== 连接 iQOO 15 ===" -ForegroundColor Cyan

# 1. 已经连上了？
$existing = Get-IqooSerial
if ($existing -and -not $Usb) {
    Write-Host "已连接: $existing" -ForegroundColor Green
    adb -s $existing shell "su -c 'id'" 2>&1 | Select-Object -First 1
    exit 0
}

# 2. USB 在 → 用它读出信息并开 tcpip
if (Test-UsbPresent) {
    Write-Host "USB 已连接，读取网络信息..." -ForegroundColor Yellow
    $ip = (adb -s $UsbSerial shell "ip addr show wlan0 2>/dev/null | grep 'inet '" 2>&1) -replace '.*inet ([0-9.]+)/.*','$1'
    $ip = $ip.Trim()
    if ($ip -match "^\d+\.\d+\.\d+\.\d+$") {
        $KnownIp = $ip
        Write-Host "  手机 IP: $KnownIp" -ForegroundColor Green
    }

    Write-Host "  开启 tcpip $TcpPort ..." -ForegroundColor Yellow
    adb -s $UsbSerial tcpip $TcpPort 2>&1 | Out-Null
    Start-Sleep 4
    adb -s $UsbSerial wait-for-device 2>&1 | Out-Null
    Start-Sleep 2
}

# 3. 连无线
Write-Host "连接 $KnownIp`:$TcpPort ..." -ForegroundColor Yellow
adb connect "${KnownIp}:${TcpPort}" 2>&1 | Out-Null
Start-Sleep 2

# 4. 校验
$serial = Get-IqooSerial
if ($serial) {
    Write-Host "连接成功: $serial (V2505A)" -ForegroundColor Green
    adb -s $serial shell "su -c 'id'" 2>&1 | Select-Object -First 1
    Write-Host ""
    Write-Host "后续命令请用 -s $serial" -ForegroundColor Cyan
} else {
    Write-Host "连接失败。检查手机是否在同一 WiFi、WiFi 调试是否开启。" -ForegroundColor Red
    Write-Host "快速自查:" -ForegroundColor Yellow
    Write-Host "  1) 手机是否连着 USB？插上再跑本脚本，它会自动开 tcpip 并读出 IP。" -ForegroundColor Yellow
    Write-Host "  2) adb tcpip 会新建一个监听端口（本机曾为 40669，每次会变）。" -ForegroundColor Yellow
    Write-Host "     USB 连接时执行: adb shell 'su -c \"netstat -tlnp | grep adbd\"' 看实际端口，" -ForegroundColor Yellow
    Write-Host "     然后 adb connect 192.168.5.23:<端口>" -ForegroundColor Yellow
    Write-Host "  3) 手机开发者选项「无线调试」里也能直接看到 IP:端口。" -ForegroundColor Yellow
    exit 1
}

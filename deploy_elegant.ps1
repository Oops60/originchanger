# 部署优雅参数版 OriginChanger 到 iQOO15（USB serial: 10AFA72R0F0039J）
# 用法：powershell -File deploy_elegant.ps1
$ErrorActionPreference = 'Stop'
$s   = "10AFA72R0F0039J"
$apk = "D:\rom\lspbuild2\out\BatteryHollow.apk"

if (-not (adb devices | Select-String $s)) {
    throw "设备 $s 未连接！请重新插上 iQOO15 的 USB（允许调试）或开启无线调试后重试。"
}

Write-Host "=== 1) push APK ==="
adb -s $s push $apk /data/local/tmp/originchanger.apk
Write-Host "=== 2) install -r ==="
adb -s $s shell "su -c 'pm install -r /data/local/tmp/originchanger.apk'"
Write-Host "=== 3) 软重启 zygote（加载新参数）==="
adb -s $s shell "su -c 'setprop ctl.restart zygote'"
Start-Sleep -Seconds 22
Write-Host "=== 4) 验证 ==="
adb -s $s shell 'su -c "cat /data/user_de/0/com.android.systemui/batteryhollow.loaded 2>/dev/null"'
adb -s $s shell "getprop sys.boot_completed"
Write-Host "完成。请打开控制中心确认玻璃效果（不再是红卡诊断态）。"
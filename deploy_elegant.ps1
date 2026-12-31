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
$apk = "D:\rom\lspbuild2\out\OriginChanger-module.apk"
$DB  = "/data/adb/lspd/config/modules_config.db"

# ── 预检：拒绝用「不含 UI」的 APK 覆盖已装版本 ─────────────────
# build.ps1 产物 out\OriginChanger-module.apk（~0.2 MB）**只有 Xposed 模块代码**，
# 没有 SettingsActivity / Glasmio / Compose 界面。
# 一旦用它 pm install -r，桌面图标就会「点了闪退/没反应」（ClassNotFoundException）。
# 2026-12-07 已经因为这个坑把 iQOO 上的设置页搞没了。
# 想看设置页必须用 tools\build-and-install.ps1 产出 out\OriginChanger.apk（~6.3 MB）。
function Test-ApkHasUi([string]$path) {
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $zip = [System.IO.Compression.ZipFile]::OpenRead($path)
    try {
        $e = $zip.Entries | Where-Object { $_.Name -eq 'classes.dex' } | Select-Object -First 1
        if (-not $e) { return $false }
        $ms = New-Object System.IO.MemoryStream
        $st = $e.Open(); $st.CopyTo($ms); $st.Close()
        $txt = [System.Text.Encoding]::UTF8.GetString($ms.ToArray())
        return $txt.Contains('SettingsActivity')
    } finally { $zip.Dispose() }
}
if (-not (Test-Path $apk)) { throw "APK 不存在: $apk" }
if (-not (Test-ApkHasUi $apk)) {
    $ui = "D:\rom\lspbuild2\out\OriginChanger.apk"
    $hint = if (Test-Path $ui) { "已有含 UI 的产物: $ui（请确认它是最新的）" } else { "请先运行 tools\build-and-install.ps1 生成 $ui" }
    throw @"
❌ 拒绝部署：$apk 不含 SettingsActivity（这是 build.ps1 的纯模块产物，无界面）。
   装下去会让桌面图标点开闪退。
   $hint
   要带界面请改用：powershell -File tools\build-and-install.ps1
"@
}
Write-Host "APK 预检通过（含 SettingsActivity）: $apk"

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

# ── root 执行器 ───────────────────────────────────────────────
# 临时 root（realcred + ksud late-load）下 /system/bin/su **不可用**：
# 它是 SukiSU Nova 的 userspace lease 机制伪造的节点，未授权进程 execve 直接 EACCES。
# 正确做法是调用 ksud 的 `debug su`（ksud 被随机命名成 lib*.so）。
# 详见项目根目录 ksu-root.sh 与其注释。
$ROOT_SH = "/data/local/tmp/ksu-root.sh"
function Invoke-Root([string]$cmd) {
    $out = (adb -s $s shell "sh $ROOT_SH '$cmd'" 2>&1 | Out-String)
    return $out.Trim()
}

# 确保封装脚本在设备上（每次覆盖，保证是最新版）
$localSh = Join-Path $PSScriptRoot "ksu-root.sh"
if (Test-Path $localSh) {
    adb -s $s push $localSh $ROOT_SH 2>&1 | Out-Null
    adb -s $s shell "chmod 755 $ROOT_SH" 2>&1 | Out-Null
}

# ---- 预检：root 必须在，否则直接中止，绝不盲推 ----
$uid = Invoke-Root "id"
if ($uid -notmatch "uid=0") {
    throw "预检失败：root 不可用（$uid）。请先重启手机或打开 SukiSU 恢复 root，再部署。"
}
Write-Host "root 正常: $uid"

# ---- Guard 调试旁路 ----
if (-not $NoDebug) {
    Invoke-Root "touch /data/user_de/0/com.android.systemui/originchanger.debug" | Out-Null
    Write-Host "调试旁路：开启（Guard 不生效）"
} else {
    Invoke-Root "rm -f /data/user_de/0/com.android.systemui/originchanger.debug" | Out-Null
    Write-Host "调试旁路：关闭（Guard 生效）"
}

Write-Host "=== 1) push APK ==="
adb -s $s push $apk /data/local/tmp/originchanger.apk

Write-Host "=== 2) install -r ==="
    Invoke-Root "pm install -r /data/local/tmp/originchanger.apk"
if ($LASTEXITCODE -ne 0) { throw "install 失败" }

Write-Host "=== 3) 同步 LSPosed DB apk_path ==="
$pathLine = adb -s $s shell "pm path com.android.originchanger" | Select-Object -First 1
if ($pathLine -match 'package:(.+)') {
    $newPath = $matches[1].Trim()
    Write-Host "  新安装路径: $newPath"
    $sql = "UPDATE modules SET apk_path='$newPath' WHERE module_pkg_name='com.android.originchanger';"
    $sql | Set-Content -Path "$env:TEMP\oc_sync_path.sql" -Encoding UTF8
    adb -s $s push "$env:TEMP\oc_sync_path.sql" /data/local/tmp/oc_sync_path.sql 2>&1 | Out-Null
    Invoke-Root "sqlite3 $DB < /data/local/tmp/oc_sync_path.sql"
    Write-Host "  apk_path 已更新"
} else {
    Write-Host "  ⚠ 未读到安装路径，跳过（需手动处理）"
}

# ---- 可选：重启 SystemUI 让新 dex 生效 ----
# 硬防护：连续 pkill SystemUI 是 LSPosed 进安全模式的直接原因（已经踩过一次，
# 所有模块全停、只能重启 zygote 才能恢复）。这里记录上次重启时间，间隔不足就拒绝。
$MIN_RESTART_INTERVAL_SEC = 90
$stampFile = Join-Path $PSScriptRoot ".last_systemui_restart"
if ($Restart) {
    $since = $null
    if (Test-Path $stampFile) {
        try {
            $since = [datetime]::Parse((Get-Content $stampFile -Raw).Trim())
        } catch { }
    }
    if ($since) {
        $elapsed = ((Get-Date) - $since).TotalSeconds
        if ($elapsed -lt $MIN_RESTART_INTERVAL_SEC) {
            $wait = [int]($MIN_RESTART_INTERVAL_SEC - $elapsed)
            throw ("拒绝重启：距上次 SystemUI 重启仅 {0:N0} 秒，" -f $elapsed) +
                  "LSPosed 会把连续重启判定为崩溃循环并进入安全模式（所有模块全停）。" +
                  "请等 $wait 秒后再试，或去掉 -Restart 只安装。"
        }
    }
    Set-Content $stampFile (Get-Date).ToString("o")

    Write-Host "=== 4) 重启 SystemUI ==="
    Invoke-Root "pkill -f com.android.systemui"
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
        $st = (Invoke-Root "/data/adb/modules/zygisk_lsposed/lspctl status")
        if ($st -match "System server:\s*not connected" -or $st -match "Safe mode:\s*yes") {
            Write-Host "  ⚠ LSPosed 注入断开（或安全模式），-Heal 生效，重启 zygote…"
            Invoke-Root "setprop ctl.restart zygote" | Out-Null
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
    (Invoke-Root "/data/adb/modules/zygisk_lsposed/lspctl status") | Select-String "Safe mode|System server|Modules:"
    $trip = (Invoke-Root "cat /data/user_de/0/com.android.systemui/originchanger.guard-tripped 2>/dev/null").Trim()
if ($trip) {
    Write-Host "  ⚠ Guard 已触发（本次未接管）：$trip"
} else {
    Write-Host "  Guard 未触发"
}
    Invoke-Root "cat /data/user_de/0/com.android.systemui/originchanger.loaded 2>/dev/null"

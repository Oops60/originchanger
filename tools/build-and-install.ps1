param(
    [string]$DeviceId = "",
    [switch]$SkipBuild,
    [switch]$NoRestart
)

# ============================================================
#  构建 + 裁剪 + 签名 + 静默安装（一条龙）
#
#  体积优化：
#    1. Gradle 侧已开 R8（isMinifyEnabled / isShrinkResources）
#    2. sfcompose 的 75 个分片（72MB）只保留用到的符号（~1MB）
#    3. zipalign + apksigner 重新签名
#
#  用法：
#      powershell -File tools\build-and-install.ps1
#      powershell -File tools\build-and-install.ps1 -SkipBuild
#      powershell -File tools\build-and-install.ps1 -DeviceId 192.168.5.23:43463
# ============================================================

$ErrorActionPreference = "Stop"
$ROOT = Split-Path -Parent $PSScriptRoot
Set-Location $ROOT

# 页面实际用到的 SF Symbols。改动 SettingsActivity 里的 systemName 后要同步这里。
$SYMBOLS = @(
    "sparkles", "square.stack", "waveform", "info.circle",
    "battery.100percent", "antenna.radiowaves.left.and.right",
    "square.on.square", "square.grid.2x2", "square.grid.3x3",
    "arrow.up.left.and.arrow.down.right", "music.note",
    "checkmark.seal", "shield", "wrench.and.screwdriver",
    "link", "scroll", "rotate.3d"
)

$PY = "C:\Users\Oops\AppData\Local\Programs\Python\Python311\python.exe"
$JDK  = "C:\Users\Oops\.jdks\jbr-21.0.11\bin"
$BT   = "D:\Android_SDK\build-tools\37.0.0"
$KS   = "D:\rom\tmp\apkbuild\key.jks"
$GRADLE_HOME = "D:\.gradle"
# Gradle 发行版路径会随 wrapper 更新而变（配 Gradle 版本号 + 哈希目录名）。
# 不要写死：先按已知路径找，找不到就扫 dists 目录取最新的 gradle.bat。
# ⚠ AGP 9.4.1 要求 Gradle >= 9.6.0，用 9.5.1 会直接失败：
#     Minimum supported Gradle version is 9.6.0. Current version is 9.5.1.
# 之前这里写死了 9.5.1 的完整路径，而该目录仍然存在 → Test-Path 通过
# → 永远不会去扫 9.7.1 → 构建必然失败。改为按版本号挑 >= 9.6.0 的最高版。
$MIN_GRADLE = [version]"9.6.0"
$GRADLE = $null
$cands = Get-ChildItem -Path "$GRADLE_HOME\wrapper\dists" -Recurse -Filter "gradle.bat" -ErrorAction SilentlyContinue |
    Where-Object { $_.FullName -match '\\bin\\gradle\.bat$' -and $_.FullName -match 'gradle-(\d+\.\d+(?:\.\d+)?)-bin' } |
    ForEach-Object {
        $v = $null
        if ($_.FullName -match 'gradle-(\d+\.\d+(?:\.\d+)?)-bin') {
            try { $v = [version]$Matches[1] } catch { $v = $null }
        }
        if ($v) { [PSCustomObject]@{ Path = $_.FullName; Version = $v } }
    } | Sort-Object Version -Descending
$ok = $cands | Where-Object { $_.Version -ge $MIN_GRADLE } | Select-Object -First 1
if ($ok) {
    $GRADLE = $ok.Path
} else {
    $have = ($cands | ForEach-Object { $_.Version.ToString() }) -join ", "
    throw "找不到 >= $MIN_GRADLE 的 Gradle（AGP 9.4.1 强制要求）。现有: $have"
}
Write-Host "gradle: $GRADLE"

$srcApk = Join-Path $ROOT "app\build\outputs\apk\release\app-release.apk"
$work   = Join-Path $ROOT "build\apk-final"
$outApk = Join-Path $ROOT "out\OriginChanger.apk"

# ---------- 1) Gradle 构建 ----------
if (-not $SkipBuild) {
    Write-Host "=== 1) gradle assembleRelease ==="
    $env:GRADLE_USER_HOME = $GRADLE_HOME
    # ⚠ 必须禁用 native services。
    #   Gradle 9.x 启动时要加载 native-platform.dll，在当前机器（含 DSH 沙箱
    #   与普通 shell）上会失败：
    #       Could not initialize native services.
    #       > Failed to load native library 'native-platform.dll' for Windows 11 amd64.
    #   注意这**不是**版本问题 —— 9.5.1 和 9.7.1 都同样失败。
    #   加这个属性后 `gradle --version` 与 assembleRelease 均正常。
    $env:GRADLE_OPTS = "-Dorg.gradle.native=false"
    # ⚠ 另外 D:\.gradle\daemon\<ver>\registry.bin.lock 需要可写权限；
    #   若运行在 workspace-write 沙箱下会报「拒绝访问」，需 full-access。
    Push-Location $ROOT
    & $GRADLE :app:assembleRelease --console=plain 2>&1 |
        Select-String -Pattern "FAILURE|BUILD|^e: " | ForEach-Object { $_.Line }
    Pop-Location
    if ($LASTEXITCODE -ne 0) { throw "gradle build failed" }
}
if (-not (Test-Path $srcApk)) { throw "missing $srcApk" }
$before = (Get-Item $srcApk).Length
Write-Host ("gradle APK: {0:N1} MB" -f ($before / 1MB))

# ---------- 2) 裁剪 sfcompose ----------
Write-Host "=== 2) trim sfcompose assets ==="
$trimDir = Join-Path $ROOT "build\sfcompose_trim"
Remove-Item $trimDir -Recurse -Force -ErrorAction SilentlyContinue
& $PY (Join-Path $PSScriptRoot "trim_sfcompose.py") $srcApk $trimDir @SYMBOLS
if ($LASTEXITCODE -ne 0) { throw "trim failed" }

# ---------- 3) 重组 APK ----------
Write-Host "=== 3) rebuild apk ==="
Remove-Item $work -Recurse -Force -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Path $work -Force | Out-Null
$unsig = Join-Path $work "unsigned.apk"

$pyRepack = @'
import os, sys, zipfile
src, trim, out = sys.argv[1], sys.argv[2], sys.argv[3]
PREFIX = "assets/glasmio/sfcompose/"
zin = zipfile.ZipFile(src)
zout = zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED)
dropped = 0
for item in zin.infolist():
    if item.filename.startswith(PREFIX):
        dropped += 1
        continue
    # 保留原始压缩方式（dex 等 STORED 项原样拷贝）
    zout.writestr(item, zin.read(item.filename), compress_type=item.compress_type)

# .sfc 必须 STORED：Glasmio 用 AssetManager.ACCESS_RANDOM + skipBytes 随机寻址，
# 压缩过的条目无法跳转，check(skipBytes...) 会抛异常导致图标全部加载失败。
for f in sorted(os.listdir(trim)):
    zout.write(os.path.join(trim, f), PREFIX + f, compress_type=zipfile.ZIP_STORED)
zout.close(); zin.close()
print(f"dropped {dropped} old sfcompose entries, added {len(os.listdir(trim))} (STORED)")
'@
$pyRepackPath = Join-Path $work "repack.py"
[System.IO.File]::WriteAllText($pyRepackPath, $pyRepack)
& $PY $pyRepackPath $srcApk $trimDir $unsig
if ($LASTEXITCODE -ne 0) { throw "repack failed" }

# ---------- 4) zipalign + 签名 ----------
Write-Host "=== 4) zipalign + sign ==="
$aligned = Join-Path $work "aligned.apk"
& "$BT\zipalign.exe" -f -p 4 $unsig $aligned
if ($LASTEXITCODE -ne 0) { throw "zipalign failed" }

New-Item -ItemType Directory -Force -Path (Split-Path -Parent $outApk) | Out-Null
if (Test-Path $outApk) { [System.IO.File]::Delete($outApk) }
& "$JDK\java.exe" -jar "$BT\lib\apksigner.jar" sign `
    --ks $KS --ks-pass pass:android --key-pass pass:android --ks-key-alias powerbtn `
    --out $outApk $aligned
if ($LASTEXITCODE -ne 0) { throw "apksigner failed" }

$after = (Get-Item $outApk).Length
Write-Host ("final APK: {0:N1} MB (was {1:N1} MB, -{2:N0}%)" -f `
    ($after / 1MB), ($before / 1MB), ((1 - $after / $before) * 100))

# ---------- 5) 验证 ----------
Write-Host "=== 5) verify ==="
& "$JDK\java.exe" -jar "$BT\lib\apksigner.jar" verify --print-certs $outApk 2>&1 |
    Select-String -Pattern "Signer|DN:" | Select-Object -First 2 | ForEach-Object { $_.Line }
Add-Type -AssemblyName System.IO.Compression.FileSystem
$z = [System.IO.Compression.ZipFile]::OpenRead($outApk)
foreach ($p in @("META-INF/xposed/java_init.list","META-INF/xposed/scope.list",
                 "META-INF/xposed/module.prop","classes.dex","AndroidManifest.xml")) {
    $e = $z.Entries | Where-Object { $_.FullName -eq $p }
    if ($e) { Write-Host "  OK  $p" } else { Write-Host "  MISSING  $p" }
}
$sfc = ($z.Entries | Where-Object { $_.FullName -match 'sfcompose' }).Count
Write-Host "  sfcompose entries: $sfc"
$z.Dispose()

if (-not $DeviceId) {
    # 手机可能只连着无线 adb（USB 掉线时只剩无线条目）：USB 优先，其次任何非 Redmi 的 device
    $lines = adb devices | Select-String "device$"
    $usb = $lines | Where-Object { $_ -notmatch ":\d+" -and $_ -notmatch "192.168.5.245" }
    $any = $lines | Where-Object { $_ -notmatch "192.168.5.245" }
    $pick = if ($usb) { $usb } elseif ($any) { $any } else { $null }
    if ($pick) { $DeviceId = ($pick | Select-Object -First 1).ToString().Split("`t")[0] }
}
if ($DeviceId) {
    Write-Host "=== 6) silent install on $DeviceId ==="
    & $PY -c "print('')" | Out-Null
    $uid = (adb -s $DeviceId shell "sh /data/local/tmp/ksu-root.sh 'id'" 2>&1 | Out-String).Trim()
    $rootPrefix = "sh /data/local/tmp/ksu-root.sh"
    if ($uid -notmatch "uid=0") {
        # ksu-root.sh 现在会返回 Killed；su -c 仍可用
        $uid = (adb -s $DeviceId shell "su -c 'id'" 2>&1 | Out-String).Trim()
        $rootPrefix = $null
    }
    if ($uid -match "uid=0") {
        adb -s $DeviceId push $outApk /data/local/tmp/originchanger.apk 2>&1 | Select-Object -Last 1
        if ($rootPrefix) {
            $r = (adb -s $DeviceId shell "$rootPrefix 'pm install -r /data/local/tmp/originchanger.apk'" 2>&1 | Out-String).Trim()
        } else {
            $r = (adb -s $DeviceId shell "su -c 'pm install -r /data/local/tmp/originchanger.apk'" 2>&1 | Out-String).Trim()
        }
        Write-Host $r
        if ($r -match "Success") {
            # pm install 换了 apk 路径，LSPosed DB 不跟随 → 不同步就加载旧 dex（静默不生效）
            if ($rootPrefix) {
                adb -s $DeviceId shell "$rootPrefix 'sh /data/local/tmp/oc_sync2.sh'" 2>&1 | Select-Object -Last 2
            } else {
                adb -s $DeviceId shell "su -c 'sh /data/local/tmp/oc_sync2.sh'" 2>&1 | Select-Object -Last 2
            }
            $dbPath = (adb -s $DeviceId shell "su -c 'sh /data/local/tmp/sync_db.sh'" 2>&1 | Out-String).Trim()
            Write-Host "lspd db apk_path: $dbPath"
            if (-not $NoRestart) {
                # 用户规则：装完立即重启 SystemUI（am force-stop 对 SystemUI 是 no-op，用 am crash）
                adb -s $DeviceId shell "su -c 'am crash com.android.systemui'" 2>&1 | Out-Null
                Start-Sleep -Seconds 22
                $pid2 = (adb -s $DeviceId shell "ps -A -o PID,ETIME,NAME | grep com.android.systemui" 2>&1 | Out-String).Trim()
                Write-Host "systemui: $pid2"
            }
        }
    } else {
        Write-Host "root unavailable, skipping install: $uid"
    }
} else {
    Write-Host "no device, skipping install"
}

Write-Host "DONE"

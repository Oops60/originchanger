param(
    [string]$DeviceId = "",
    [switch]$SkipBuild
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

$PY   = "C:\Users\Oops\.dsh\dsh-runtimes\dsh-primary-runtime\dependencies\python\python.exe"
$JDK  = "C:\Users\Oops\.jdks\jbr-21.0.11\bin"
$BT   = "D:\Android_SDK\build-tools\37.0.0"
$KS   = "D:\rom\tmp\apkbuild\key.jks"
$GRADLE_HOME = "D:\.gradle"
# Gradle 发行版路径会随 wrapper 更新而变（配 Gradle 版本号 + 哈希目录名）。
# 不要写死：先按已知路径找，找不到就扫 dists 目录取最新的 gradle.bat。
$GRADLE = "D:\.gradle\wrapper\dists\gradle-9.5.1-bin\iq79hdu3mqx29lgffhp8bfmx\gradle-9.5.1\bin\gradle.bat"
if (-not (Test-Path $GRADLE)) {
    $cand = Get-ChildItem -Path "$GRADLE_HOME\wrapper\dists" -Recurse -Filter "gradle.bat" -ErrorAction SilentlyContinue |
        Where-Object { $_.FullName -match '\\bin\\gradle\.bat$' } |
        Sort-Object LastWriteTime -Descending | Select-Object -First 1
    if (-not $cand) { throw "找不到 gradle.bat，请检查 $GRADLE_HOME\wrapper\dists" }
    $GRADLE = $cand.FullName
}
Write-Host "gradle: $GRADLE"

$srcApk = Join-Path $ROOT "app\build\outputs\apk\release\app-release.apk"
$work   = Join-Path $ROOT "build\apk-final"
$outApk = Join-Path $ROOT "out\OriginChanger.apk"

# ---------- 1) Gradle 构建 ----------
if (-not $SkipBuild) {
    Write-Host "=== 1) gradle assembleRelease ==="
    $env:GRADLE_USER_HOME = $GRADLE_HOME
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
    $lines = adb devices | Select-String "device$"
    $usb = $lines | Where-Object { $_ -notmatch ":\d+" -and $_ -notmatch "192.168.5.245" }
    if ($usb) { $DeviceId = ($usb | Select-Object -First 1).ToString().Split("`t")[0] }
}
if ($DeviceId) {
    Write-Host "=== 6) silent install on $DeviceId ==="
    & $PY -c "print('')" | Out-Null
    $uid = (adb -s $DeviceId shell "sh /data/local/tmp/ksu-root.sh 'id'" 2>&1 | Out-String).Trim()
    if ($uid -match "uid=0") {
        adb -s $DeviceId push $outApk /data/local/tmp/originchanger.apk 2>&1 | Select-Object -Last 1
        $r = (adb -s $DeviceId shell "sh /data/local/tmp/ksu-root.sh 'pm install -r /data/local/tmp/originchanger.apk'" 2>&1 | Out-String).Trim()
        Write-Host $r
    } else {
        Write-Host "root unavailable, skipping install: $uid"
    }
} else {
    Write-Host "no device, skipping install"
}

Write-Host "DONE"

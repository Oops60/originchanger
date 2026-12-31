# 只做裁剪 + 重组 + zipalign + 签名 + 验证（不含装机）
# 用途：用户入睡期间产出新的 out/OriginChanger.apk，不碰设备。
$ErrorActionPreference = "Stop"
$ROOT = "D:\rom\lspbuild2"
Set-Location $ROOT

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

$srcApk = Join-Path $ROOT "app\build\outputs\apk\release\app-release.apk"
$work   = Join-Path $ROOT "build\apk-final"
$outApk = Join-Path $ROOT "out\OriginChanger.apk"

if (-not (Test-Path $srcApk)) { throw "missing $srcApk" }
$before = (Get-Item $srcApk).Length
Write-Host ("gradle APK: {0:N1} MB" -f ($before / 1MB))

# 2) 裁剪 sfcompose
$trimDir = Join-Path $ROOT "build\sfcompose_trim"
Remove-Item $trimDir -Recurse -Force -ErrorAction SilentlyContinue
& $PY (Join-Path $PSScriptRoot "trim_sfcompose.py") $srcApk $trimDir @SYMBOLS
if ($LASTEXITCODE -ne 0) { throw "trim failed" }

# 3) 重组 APK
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
    zout.writestr(item, zin.read(item.filename), compress_type=item.compress_type)
for f in sorted(os.listdir(trim)):
    zout.write(os.path.join(trim, f), PREFIX + f, compress_type=zipfile.ZIP_STORED)
zout.close(); zin.close()
print(f"dropped {dropped} old sfcompose entries, added {len(os.listdir(trim))} (STORED)")
'@
$pyRepackPath = Join-Path $work "repack.py"
[System.IO.File]::WriteAllText($pyRepackPath, $pyRepack)
& $PY $pyRepackPath $srcApk $trimDir $unsig
if ($LASTEXITCODE -ne 0) { throw "repack failed" }

# 4) zipalign + 签名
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

# 5) 验证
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
Write-Host "DONE (no install)"

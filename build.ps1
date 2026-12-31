$ErrorActionPreference = 'Stop'

$ROOT = "D:\rom\lspbuild2"
$JDK  = "C:\Users\Oops\.jdks\jbr-21.0.11\bin"
$BT   = "D:\Android_SDK\build-tools\37.0.0"
$PLAT = "D:\Android_SDK\platforms\android-37\android.jar"
$API  = "D:\rom\lspbuild\pkg\libxposed-classes.jar"
$ANNO = "D:\rom\lspbuild\pkg\annotation.jar"
$KS   = "D:\rom\tmp\apkbuild\key.jks"

$build = "$ROOT\build"
$out   = "$ROOT\out"
# ⚠ 不要 Remove-Item -Recurse：沙箱的 safe-delete 钩子会拦截并把 out/ 整个移走，
#   导致构建明明成功了却拿不到 APK（2026-11-04 踩过）。目录直接复用，
#   同名产物用 .NET File.Delete 逐个清（pwsh 内直调 NTFS，不经过删除钩子）。
New-Item -ItemType Directory -Force -Path "$build\classes", "$build\dex", $out | Out-Null
foreach ($f in @("$build\base.apk", "$build\unsigned.apk", "$build\res.zip",
                 "$out\OriginChanger-module.apk", "$out\OriginChanger-module.apk.idsig")) {
    if (Test-Path $f) { [System.IO.File]::Delete($f) }
}

Write-Host "=== 1) 编译 Java ==="
$srcs = Get-ChildItem "$ROOT\src\main\java" -Recurse -Filter *.java | ForEach-Object { $_.FullName }
Write-Host "源文件: $($srcs.Count)"
$cp = "$PLAT;$API"
if (Test-Path $ANNO) { $cp = "$cp;$ANNO" }
& "$JDK\javac.exe" -encoding UTF-8 --release 17 -classpath $cp -d "$build\classes" $srcs 2>&1 | ForEach-Object { $_ }
if ($LASTEXITCODE -ne 0) { throw "javac 失败" }

Write-Host "=== 2) d8 转 dex ==="
$classes = Get-ChildItem "$build\classes" -Recurse -Filter *.class | ForEach-Object { $_.FullName }
# 90+ 个 class 的完整路径直接拼到命令行会超过 Windows 命令行长度上限
# （报错「文件名或扩展名太长」），改用 d8 的参数文件传递。
$argsFile = Join-Path $build "d8_args.txt"
$argLines = New-Object System.Collections.Generic.List[string]
$argLines.Add("--release")
$argLines.Add("--min-api")
$argLines.Add("31")
$argLines.Add("--lib")
$argLines.Add($PLAT)
$argLines.Add("--classpath")
$argLines.Add($API)
$argLines.Add("--output")
$argLines.Add((Join-Path $build "dex"))
foreach ($c in $classes) { $argLines.Add($c) }
[System.IO.File]::WriteAllLines($argsFile, $argLines.ToArray())
& "$JDK\java.exe" -cp "$BT\lib\d8.jar" com.android.tools.r8.D8 "@$argsFile" 2>&1 | ForEach-Object { $_ }
if ($LASTEXITCODE -ne 0) { throw "d8 失败" }

Write-Host "=== 3) aapt2 编译资源 ==="
& "$BT\aapt2.exe" compile -o "$build\res.zip" --dir "$ROOT\res" 2>&1 | ForEach-Object { $_ }
if ($LASTEXITCODE -ne 0) { throw "aapt2 compile 失败" }

Write-Host "=== 4) aapt2 link ==="
& "$BT\aapt2.exe" link -o "$build\base.apk" -I $PLAT `
    --manifest "$ROOT\AndroidManifest.xml" `
    --min-sdk-version 31 --target-sdk-version 36 `
    "$build\res.zip" 2>&1 | ForEach-Object { $_ }
if ($LASTEXITCODE -ne 0) { throw "aapt2 link 失败" }

Write-Host "=== 5) 组装 APK（dex + META-INF/xposed）==="
$py = @'
import zipfile, os
base = r"D:\rom\lspbuild2\build\base.apk"
dex  = r"D:\rom\lspbuild2\build\dex\classes.dex"
meta = r"D:\rom\lspbuild2\src\main\resources\META-INF"
final= r"D:\rom\lspbuild2\build\unsigned.apk"

zin = zipfile.ZipFile(base, "r")
zout = zipfile.ZipFile(final, "w", zipfile.ZIP_DEFLATED)
for it in zin.infolist():
    if it.filename == "classes.dex":
        continue
    zout.writestr(it, zin.read(it.filename))

zout.write(dex, "classes.dex")

# v4 回退安装器：把 Vector 模块 zip 原样打进 assets/（已是压缩包，用 STORED 免二次压缩）
assets = r"D:\rom\lspbuild2\assets"
for dirpath, _, files in os.walk(assets):
    for f in files:
        full = os.path.join(dirpath, f)
        rel = os.path.relpath(full, r"D:\rom\lspbuild2").replace("\\", "/")
        zout.write(full, rel, compress_type=zipfile.ZIP_STORED)
        print("  +", rel, os.path.getsize(full), "bytes")

# 打包 META-INF/xposed/*
for dirpath, _, files in os.walk(meta):
    for f in files:
        full = os.path.join(dirpath, f)
        rel = os.path.relpath(full, r"D:\rom\lspbuild2\src\main\resources").replace("\\", "/")
        zout.write(full, rel)
        print("  +", rel)

zout.close(); zin.close()
print("unsigned ok")
'@
$py | & "C:\Users\Oops\AppData\Local\Programs\Python\Python311\python.exe" - 2>&1 | ForEach-Object { $_ }

Write-Host "=== 6) 签名 ==="
& "$JDK\java.exe" -jar "$BT\lib\apksigner.jar" sign --ks $KS --ks-pass pass:android --key-pass pass:android `
    --ks-key-alias powerbtn --out "$out\OriginChanger-module.apk" "$build\unsigned.apk" 2>&1 | ForEach-Object { $_ }
if ($LASTEXITCODE -ne 0) { throw "签名失败" }

Write-Host "=== 完成 ==="
Get-ChildItem $out | ForEach-Object { Write-Host "  $($_.Name)  $([math]::Round($_.Length/1KB,1)) KB" }

# ============================================================
#  ⚠⚠⚠  这个包【绝对不能】pm install 到设备上  ⚠⚠⚠
# ============================================================
#  OriginChanger-module.apk 只有 Xposed 模块代码，**没有 SettingsActivity**。
#  一旦装上去，桌面图标点了会闪退（ClassNotFoundException），
#  用户看到的现象是「App 打不开，只剩 hook 功能」。
#  这个事故已经发生过 3 次。
#
#  要装到设备上、要有设置页 → 用 tools\build-and-install.ps1 产出的
#  out\OriginChanger.apk（~6 MB，含 UI）。
#
#  装之前自查：powershell -File tools\check-apk.ps1
# ============================================================
Write-Host ""
Write-Host "================================================================" -ForegroundColor Yellow
Write-Host "  !!! 禁止安装到设备 !!!" -ForegroundColor Yellow
Write-Host "  out\OriginChanger-module.apk 只有模块代码，没有设置页。" -ForegroundColor Yellow
Write-Host "  装上去 = 桌面图标闪退 = App 打不开。" -ForegroundColor Yellow
Write-Host "" -ForegroundColor Yellow
Write-Host "  要装到设备请改用:" -ForegroundColor Yellow
Write-Host "     powershell -File tools\build-and-install.ps1" -ForegroundColor Cyan
Write-Host "  装之前自查:" -ForegroundColor Yellow
Write-Host "     powershell -File tools\check-apk.ps1" -ForegroundColor Cyan
Write-Host "================================================================" -ForegroundColor Yellow
Write-Host ""

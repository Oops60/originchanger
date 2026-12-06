param(
    [string]$DeviceId = ""
)

# ============================================================
#  Install "TempRoot su Shim" KernelSU module
#
#  Makes `su -c "..."` work on this temporary-rooted iQOO 15.
#  Creates a NEW standalone module; does not touch vivo_battery_hollow.
#
#  Usage:
#      powershell -File tools\install-su-module.ps1
#      powershell -File tools\install-su-module.ps1 -DeviceId 10AFA72R0F0039J
# ============================================================

$ErrorActionPreference = "Stop"
$ROOT = Split-Path -Parent $PSScriptRoot
Set-Location $ROOT

# ---- pick device ----
if (-not $DeviceId) {
    $lines = adb devices | Select-String "device$"
    $usb = $lines | Where-Object { $_ -notmatch ":\d+" }
    if ($usb) {
        $DeviceId = ($usb | Select-Object -First 1).ToString().Split("`t")[0]
    } else {
        $DeviceId = ($lines | Select-Object -First 1).ToString().Split("`t")[0]
    }
}
if (-not $DeviceId) { throw "no device; connect adb first" }
$s = $DeviceId
Write-Host "device: $s"

# ---- root precheck via ksu-root.sh ----
$uid = (adb -s $s shell "sh /data/local/tmp/ksu-root.sh 'id'" 2>&1 | Out-String).Trim()
if ($uid -notmatch "uid=0") {
    throw "root unavailable: $uid  (restore temporary root first)"
}
Write-Host "root: $uid"

# ---- validate sources ----
$modSrc = Join-Path $ROOT "tools\su-module"
foreach ($f in @("module.prop", "post-fs-data.sh", "system\bin\su")) {
    if (-not (Test-Path (Join-Path $modSrc $f))) { throw "missing $modSrc\$f" }
}

# ---- stage ----
$stage = Join-Path $ROOT "build\su-module-stage"
Remove-Item $stage -Recurse -Force -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Path $stage -Force | Out-Null
Copy-Item "$modSrc\*" $stage -Recurse -Force

# normalize line endings to LF (CRLF breaks shell scripts on device)
foreach ($f in @("post-fs-data.sh", "system\bin\su")) {
    $p = Join-Path $stage $f
    $txt = [System.IO.File]::ReadAllText($p) -replace "`r`n", "`n"
    [System.IO.File]::WriteAllText($p, $txt)
}
Write-Host "staged: $stage"

$remoteTmp = "/data/local/tmp/su-module-stage"
$remoteDst = "/data/adb/modules/su-temp-root"

Write-Host "=== 1) push ==="
adb -s $s shell "sh /data/local/tmp/ksu-root.sh 'rm -rf $remoteTmp; mkdir -p $remoteTmp'" 2>&1 | Out-Null
adb -s $s push "$stage\." $remoteTmp 2>&1 | Select-Object -Last 1

Write-Host "=== 2) install to $remoteDst ==="
$cmd = "rm -rf $remoteDst; mkdir -p $remoteDst; cp -r $remoteTmp/. $remoteDst/; " +
       "chmod 644 $remoteDst/module.prop; chmod 755 $remoteDst/post-fs-data.sh; " +
       "chmod 755 $remoteDst/system/bin/su; find $remoteDst -type f | head -20"
$out = (adb -s $s shell "sh /data/local/tmp/ksu-root.sh '$cmd'" 2>&1 | Out-String).Trim()
Write-Host $out

Write-Host "=== 3) enable for current session ==="
$cmd2 = "cp $remoteDst/system/bin/su /data/local/tmp/su; chmod 755 /data/local/tmp/su; " +
        "echo 'export PATH=/data/local/tmp:$PATH' > /data/local/tmp/.mkshrc; " +
        "chmod 644 /data/local/tmp/.mkshrc; echo STAGED-OK"
$o2 = (adb -s $s shell "sh /data/local/tmp/ksu-root.sh '$cmd2'" 2>&1 | Out-String).Trim()
Write-Host $o2

Write-Host "=== 4) verify ==="
$testLines = @(
    '#!/system/bin/sh',
    'export PATH=/data/local/tmp:$PATH',
    'echo "--- su -c id ---"',
    'su -c "id" 2>&1',
    'echo "--- pipe whoami ---"',
    'echo whoami | su 2>&1',
    'echo "--- su -c ls /data/adb ---"',
    'su -c "ls /data/adb" 2>&1 | head -3'
)
$testPath = Join-Path $ROOT "build\_su_verify.sh"
[System.IO.File]::WriteAllText($testPath, (($testLines -join "`n") + "`n"))
adb -s $s push $testPath /data/local/tmp/_su_verify.sh 2>&1 | Out-Null
$v = (adb -s $s shell "sh /data/local/tmp/ksu-root.sh 'chmod 755 /data/local/tmp/_su_verify.sh; sh /data/local/tmp/_su_verify.sh'" 2>&1 | Out-String).Trim()
Write-Host $v

if ($v -match "uid=0") {
    Write-Host ""
    Write-Host "SUCCESS - su shim installed and verified"
    Write-Host "  after reboot  : adb shell \"su -c 'id'\""
    Write-Host "  current session: adb shell \"ENV=/data/local/tmp/.mkshrc sh -ic 'su -c id'\""
} else {
    Write-Host "FAILED - see output above"
    exit 1
}

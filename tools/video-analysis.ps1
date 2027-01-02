param(
    [Parameter(Position = 0)]
    [string]$Command = "info",

    [Parameter(ValueFromRemainingArguments = $true)]
    [string[]]$AnalyzeArgs
)

$ErrorActionPreference = "Stop"
$repoRoot = Split-Path -Parent $PSScriptRoot
$romRoot = Split-Path -Parent $repoRoot
$launcher = Join-Path $romRoot "analysis\cc-animation-20270102\tools\run.ps1"

if (-not (Test-Path -LiteralPath $launcher)) {
    throw "Video analysis launcher not found: $launcher"
}

if ($AnalyzeArgs -and $AnalyzeArgs.Count -gt 0) {
    & $launcher $Command @AnalyzeArgs
} else {
    & $launcher $Command
}
if ($LASTEXITCODE -ne 0) {
    exit $LASTEXITCODE
}

# 一键备份：commit + push 到 GitHub（防数据丢失）
# 用法：powershell -File backup.ps1 "提交说明"
$ErrorActionPreference = 'Stop'
cd D:\rom\lspbuild2

# 提交说明（默认带时间）
$msg = if ($args.Count -gt 0) { $args[0] } else { "backup " + (Get-Date -Format "yyyy-MM-dd HH:mm") }

$env:GIT_TERMINAL_PROMPT = '0'
$env:GCM_INTERACTIVE = 'never'

git add -A
$stageCount = (git diff --cached --name-only).Count
if ($stageCount -eq 0) {
    Write-Host "无改动，无需提交。"
    exit 0
}
Write-Host "暂存 $stageCount 个文件，提交: $msg"
git commit -m $msg
if ($LASTEXITCODE -ne 0) { throw "commit 失败" }
git push
if ($LASTEXITCODE -ne 0) { throw "push 失败" }
Write-Host "已备份到 https://github.com/Oops60/originchanger"
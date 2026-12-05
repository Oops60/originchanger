# 一键备份：commit + push 到 GitHub（防数据丢失）
# 用法：powershell -File backup.ps1 "提交说明"
$ErrorActionPreference = 'Stop'
cd D:\rom\lspbuild2

# 提交说明（默认带时间）
$msg = if ($args.Count -gt 0) { $args[0] } else { "backup " + (Get-Date -Format "yyyy-MM-dd HH:mm") }

$env:GIT_TERMINAL_PROMPT = '0'
$env:GCM_INTERACTIVE = 'never'

# ── 1. 提交工作区改动（如果有）─────────────────────────────
git add -A
$stageCount = @(git diff --cached --name-only).Count
if ($stageCount -gt 0) {
    Write-Host "暂存 $stageCount 个文件，提交: $msg"
    git commit -m $msg
    if ($LASTEXITCODE -ne 0) { throw "commit 失败" }
} else {
    Write-Host "工作区无改动。"
}

# ── 2. 检查是否有未推送的提交 ───────────────────────────────
# 早期版本在这里直接 exit 0，导致「本地已提交但没推上去」的情况永远不会被
# 备份，实测曾累积 64 个未推送提交。必须先 fetch 拿到远程真实状态再判断。
git fetch origin --quiet 2>$null

$branch = (git rev-parse --abbrev-ref HEAD).Trim()
$ahead = @(git rev-list "origin/$branch..HEAD" 2>$null).Count

if ($ahead -eq 0) {
    Write-Host "本地与远程已同步（$branch），无需推送。"
    exit 0
}

Write-Host "有 $ahead 个提交未推送，正在推送..."

# ── 3. 推送 ─────────────────────────────────────────────────
$pushOut = git push origin $branch 2>&1
if ($LASTEXITCODE -ne 0) {
    Write-Host "push 失败，错误输出：" -ForegroundColor Red
    $pushOut | ForEach-Object { Write-Host "  $_" -ForegroundColor Red }
    throw "push 失败"
}

# ── 4. 确认实际推送结果 ─────────────────────────────────────
git fetch origin --quiet 2>$null
$aheadAfter = @(git rev-list "origin/$branch..HEAD" 2>$null).Count
if ($aheadAfter -ne 0) {
    throw "推送后仍有 $aheadAfter 个提交未同步，请检查"
}

Write-Host "已备份 $ahead 个提交到 https://github.com/Oops60/originchanger" -ForegroundColor Green

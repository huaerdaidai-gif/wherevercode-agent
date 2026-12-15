# WhereverCode Hand 卸载脚本（Windows）。停计划任务、备份授权映射、删状态目录。
param([string]$StateDir = "")
$ErrorActionPreference = "Stop"
if (-not $StateDir) { $StateDir = Join-Path $env:LOCALAPPDATA "WhereverCode\HandInstall" }
$TaskName = "WhereverCodeHandInstall"
try { Stop-ScheduledTask -TaskName $TaskName -ErrorAction SilentlyContinue } catch { }
try { Unregister-ScheduledTask -TaskName $TaskName -Confirm:$false -ErrorAction SilentlyContinue } catch { }
if (-not (Test-Path $StateDir)) { Write-Host "找不到 WhereverCode Hand 配置。"; exit 0 }
$Marker = Join-Path $StateDir ".wherevercode-hand-state"
if ((Test-Path $Marker) -and ((Get-Content $Marker -Raw).Trim() -ne 'WhereverCode Hand state v1')) {
    Write-Error "设备状态目录标记无效；已停止卸载。"; exit 2
}
$Backup = Join-Path $env:USERPROFILE ("WhereverCode-hand-backup-" + (Get-Date -Format "yyyyMMddHHmmss") + ".json")
$Out = @{}
foreach ($name in @("agents.json","auth.json","paired_clients.json")) {
    $p = Join-Path $StateDir $name
    if (Test-Path $p) { try { $Out[$name] = Get-Content $p -Raw | ConvertFrom-Json } catch { $Out[$name] = $null } }
}
$Out | ConvertTo-Json -Depth 20 | Set-Content -Path $Backup -Encoding utf8
Write-Host "已备份 Agent 与授权映射：$Backup（设备身份未备份，重装须重新配对）"
Remove-Item $StateDir -Recurse -Force
Write-Host "WhereverCode Hand 已卸载。请在 App 里撤销该设备的配对。"

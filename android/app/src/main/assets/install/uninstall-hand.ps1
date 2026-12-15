# WhereverCode Hand 卸载脚本（Windows）。
# 停计划任务与直接启动的 Hand 进程、备份授权映射、校验状态目录归属后删状态目录。
param([string]$StateDir = "")
$ErrorActionPreference = "Stop"
$DefaultStateDir = Join-Path $env:LOCALAPPDATA "WhereverCode\HandInstall"
$IsDefaultStateDir = -not $StateDir
if ($IsDefaultStateDir) { $StateDir = $DefaultStateDir }
$TaskName = "WhereverCodeHandInstall"

function Stop-HandScheduledTask {
    try { Stop-ScheduledTask -TaskName $TaskName -ErrorAction SilentlyContinue } catch { }
    try { Unregister-ScheduledTask -TaskName $TaskName -Confirm:$false -ErrorAction SilentlyContinue } catch { }
}

if (-not (Test-Path -LiteralPath $StateDir -PathType Container)) {
    # 状态目录已不存在时仍停掉计划任务，避免登录时又把 Hand 拉起来。
    Stop-HandScheduledTask
    Write-Host "找不到 WhereverCode Hand 配置。"
    exit 0
}

# --- 状态目录归属验证：验证不过绝不递归删除。---
$StateItem = Get-Item -LiteralPath $StateDir -Force
# 逐级检查目标目录及其全部父级组件：任一级是重解析点（符号链接/联接 Junction/Symlink）
# 都拒绝，避免经父级联接把递归删除引到其他目录。
$CursorItem = $StateItem
while ($null -ne $CursorItem) {
    if ($CursorItem.Attributes -band [System.IO.FileAttributes]::ReparsePoint) {
        [Console]::Error.WriteLine("设备状态目录或其父级是重解析点（符号链接/联接）：$($CursorItem.FullName)；为避免删除其他目录，已停止卸载。")
        exit 2
    }
    $CursorItem = $CursorItem.Parent
}
$ResolvedStateDir = $StateItem.FullName.TrimEnd('\')
$ForbiddenDirs = @(
    [System.IO.Path]::GetPathRoot($ResolvedStateDir).TrimEnd('\'),
    $env:USERPROFILE, $env:LOCALAPPDATA, $env:APPDATA, $env:SystemRoot
) | Where-Object { $_ } | ForEach-Object { $_.TrimEnd('\') }
if ($ForbiddenDirs -contains $ResolvedStateDir) {
    Write-Error "设备状态目录路径不安全；已停止卸载。"
    exit 2
}
if ($env:USERPROFILE -and $env:USERPROFILE.TrimEnd('\').StartsWith(
        $ResolvedStateDir + '\', [System.StringComparison]::OrdinalIgnoreCase)) {
    Write-Error "设备状态目录是主目录的父级；已停止卸载。"
    exit 2
}
$Marker = Join-Path $ResolvedStateDir ".wherevercode-hand-state"
$HasValidMarker = $false
if (Test-Path -LiteralPath $Marker -PathType Leaf) {
    if ((Get-Content -LiteralPath $Marker -Raw).Trim() -ne 'WhereverCode Hand state v1') {
        Write-Error "设备状态目录标记无效；已停止卸载。"
        exit 2
    }
    $HasValidMarker = $true
}
if (-not $HasValidMarker) {
    # 无标记时只认默认目录，且必须带 Hand 已知产物；自定义目录无标记一律拒绝，
    # 防止把任意目录当状态目录递归删除。
    $HasKnownArtifact = (Test-Path -LiteralPath (Join-Path $ResolvedStateDir "server_key.json") -PathType Leaf) -or
        (Test-Path -LiteralPath (Join-Path $ResolvedStateDir "wherevercode-hand.bat") -PathType Leaf) -or
        (Test-Path -LiteralPath (Join-Path $ResolvedStateDir "current-version.txt") -PathType Leaf)
    if (-not $IsDefaultStateDir -or -not $HasKnownArtifact) {
        Write-Error "无法确认这是专用 WhereverCode Hand 目录；为避免删除其他文件，已停止卸载。"
        exit 2
    }
}

# --- 找 Hand 进程：计划任务启动与直接启动（Start-Process 启动器）都覆盖。---
# 只认命令行同时含 hand_server.py 与本状态目录的进程；hand.pid 仅作线索，
# 仍须命令行核对一致才停，避免 PID 复用误杀无关进程。
function Get-HandProcesses {
    $Found = @{}
    # CIM 枚举失败 fail-closed：无法确认进程已停止不等于进程不存在。
    # 绝不把查询失败转换成空进程列表，否则会误删运行中 Hand 的状态目录。
    try { $All = @(Get-CimInstance Win32_Process -ErrorAction Stop) }
    catch { throw "无法枚举 Hand 进程（CIM 查询失败）：$($_.Exception.Message)；已停止卸载，状态目录未删除。" }
    foreach ($Proc in $All) {
        if ($Proc.ProcessId -eq $PID) { continue }
        $Cmd = [string]$Proc.CommandLine
        if (-not $Cmd) { continue }
        if ($Cmd.IndexOf('hand_server.py', [System.StringComparison]::OrdinalIgnoreCase) -ge 0 -and
            $Cmd.IndexOf($ResolvedStateDir, [System.StringComparison]::OrdinalIgnoreCase) -ge 0) {
            $Found[[int]$Proc.ProcessId] = $Proc
        }
    }
    $PidFile = Join-Path $ResolvedStateDir "hand.pid"
    if (Test-Path -LiteralPath $PidFile -PathType Leaf) {
        $PidText = (Get-Content -LiteralPath $PidFile -Raw).Trim()
        $RecordedPid = 0
        if ([int]::TryParse($PidText, [ref]$RecordedPid) -and $RecordedPid -gt 0 -and
            -not $Found.ContainsKey($RecordedPid)) {
            foreach ($Proc in $All) {
                if ([int]$Proc.ProcessId -ne $RecordedPid) { continue }
                $Cmd = [string]$Proc.CommandLine
                if ($Cmd -and
                    $Cmd.IndexOf('hand_server.py', [System.StringComparison]::OrdinalIgnoreCase) -ge 0 -and
                    $Cmd.IndexOf($ResolvedStateDir, [System.StringComparison]::OrdinalIgnoreCase) -ge 0) {
                    $Found[$RecordedPid] = $Proc
                }
            }
        }
    }
    return @($Found.Values)
}

# 先停服务；停不下来就退出 1（不删目录），保护运行中的任务。
# 进程枚举（CIM）失败同样 fail-closed：退出非零，不备份、不删状态目录。
try {
Stop-HandScheduledTask
$Targets = @(Get-HandProcesses)
foreach ($Proc in $Targets) {
    try { Stop-Process -Id ([int]$Proc.ProcessId) -ErrorAction SilentlyContinue } catch { }
}
for ($i = 0; $i -lt 5 -and @(Get-HandProcesses).Count -gt 0; $i++) { Start-Sleep -Seconds 1 }
$Remaining = @(Get-HandProcesses)
foreach ($Proc in $Remaining) {
    try { Stop-Process -Id ([int]$Proc.ProcessId) -Force -ErrorAction SilentlyContinue } catch { }
}
for ($i = 0; $i -lt 5 -and @(Get-HandProcesses).Count -gt 0; $i++) { Start-Sleep -Seconds 1 }
if (@(Get-HandProcesses).Count -gt 0) {
    [Console]::Error.WriteLine("Hand 服务进程仍在运行；为保护数据，已停止卸载（状态目录未删除）。")
    exit 1
}
} catch {
    [Console]::Error.WriteLine($_.Exception.Message)
    exit 3
}

$Backup = Join-Path $env:USERPROFILE ("WhereverCode-hand-backup-" + (Get-Date -Format "yyyyMMddHHmmss") + ".json")
$Out = @{}
foreach ($name in @("agents.json","auth.json","paired_clients.json")) {
    $p = Join-Path $ResolvedStateDir $name
    if (Test-Path -LiteralPath $p -PathType Leaf) {
        try { $Out[$name] = Get-Content -LiteralPath $p -Raw | ConvertFrom-Json } catch { $Out[$name] = $null }
    }
}
$Out | ConvertTo-Json -Depth 20 | Set-Content -LiteralPath $Backup -Encoding utf8
Write-Host "已备份 Agent 与授权映射：$Backup（设备身份未备份，重装须重新配对）"
Remove-Item -LiteralPath $ResolvedStateDir -Recurse -Force
if (Test-Path -LiteralPath $ResolvedStateDir) {
    Write-Error "状态目录未能完全删除：$ResolvedStateDir"
    exit 1
}
Write-Host "WhereverCode Hand 已卸载。请在 App 里撤销该设备的配对。"

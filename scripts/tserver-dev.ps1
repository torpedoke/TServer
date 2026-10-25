# TServer 开发实例启停脚本。
# runDev 的顺序由 Gradle 保证：-StopOnly -> devDistribution -> -StartOnly。
# 也可以手工调用：
#   .\scripts\tserver-dev.ps1 -StopOnly
#   .\scripts\tserver-dev.ps1 -StartOnly

param(
    [switch]$StopOnly,
    [switch]$StartOnly
)

$ErrorActionPreference = 'Stop'
if ($StopOnly -and $StartOnly) { throw 'StopOnly 和 StartOnly 不能同时使用。' }
chcp 65001 > $null
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$OutputEncoding = [System.Text.Encoding]::UTF8
$repo = Split-Path -Parent $PSScriptRoot
$dist = Join-Path $repo 'dist\dev\tserver'
$bat = Join-Path $dist 'bin\tserver.bat'
$stateDir = Join-Path $repo '.testlab'
$launcherPidFile = Join-Path $stateDir 'dev-launcher.pid'

function Get-TServerProcesses {
    Get-CimInstance Win32_Process -Filter "Name='java.exe'" |
        Where-Object {
            $_.CommandLine -and $_.CommandLine -match 'tserver\.launcher\.MainKt' -and
            $_.CommandLine.Replace('/', '\').IndexOf($dist + '\', [System.StringComparison]::OrdinalIgnoreCase) -ge 0
        }
}

function Get-TServerListeners {
    $serverPids = @(Get-TServerProcesses | ForEach-Object ProcessId)
    if ($serverPids.Count -eq 0) { return }
    Get-NetTCPConnection -State Listen -ErrorAction SilentlyContinue |
        Where-Object { $serverPids -contains $_.OwningProcess }
}

function Test-DevLauncherProcess {
    param($Process)
    if (-not $Process -or $Process.Name -notmatch '^(pwsh|powershell)\.exe$' -or
        -not $Process.CommandLine) { return $false }

    $command = $Process.CommandLine
    if ($command -match '(?i)(?:^|\s)-EncodedCommand\s+([A-Za-z0-9+/=]+)(?:\s|$)') {
        try {
            $command = [Text.Encoding]::Unicode.GetString([Convert]::FromBase64String($Matches[1]))
        } catch { return $false }
    }
    # PID 文件可能比启动窗口活得更久；只有命令明确指向本实例启动器才允许结束进程树。
    $command.Replace('/', '\').IndexOf($bat, [System.StringComparison]::OrdinalIgnoreCase) -ge 0
}

function Get-DevLauncherProcessIds {
    $launcherPids = [System.Collections.Generic.HashSet[int]]::new()
    if (Test-Path -LiteralPath $launcherPidFile) {
        $saved = ([string](Get-Content -LiteralPath $launcherPidFile -Encoding utf8 -ErrorAction SilentlyContinue | Select-Object -First 1)).Trim()
        if ($saved -match '^\d+$') {
            $candidate = Get-CimInstance Win32_Process -Filter "ProcessId=$saved" -ErrorAction SilentlyContinue
            if (Test-DevLauncherProcess $candidate) { $launcherPids.Add([int]$saved) | Out-Null }
        }
    }
    foreach ($java in Get-TServerProcesses) {
        $walkPid = $java.ParentProcessId
        while ($walkPid) {
            $parent = Get-CimInstance Win32_Process -Filter "ProcessId=$walkPid" -ErrorAction SilentlyContinue
            if (-not $parent) { break }
            if (Test-DevLauncherProcess $parent) {
                $launcherPids.Add($walkPid) | Out-Null
                break
            }
            $walkPid = $parent.ParentProcessId
        }
    }
    @($launcherPids)
}

function Stop-DevLauncherWindows {
    $launcherPids = @(Get-DevLauncherProcessIds)
    if ($launcherPids.Count -eq 0) { return }
    foreach ($launcherPid in $launcherPids) {
        $alive = Get-CimInstance Win32_Process -Filter "ProcessId=$launcherPid" -ErrorAction SilentlyContinue
        if (-not (Test-DevLauncherProcess $alive)) { continue }
        Write-Host ("关闭 TServer 启动窗口 pid {0}" -f $launcherPid) -ForegroundColor Cyan
        taskkill.exe /F /T /PID $launcherPid 2>&1 | ForEach-Object { Write-Host "  $_" }
    }
    Start-Sleep -Seconds 1
    if (Test-Path -LiteralPath $launcherPidFile) {
        Remove-Item -LiteralPath $launcherPidFile -Force -ErrorAction SilentlyContinue
    }
}

function Stop-TServer {
    Stop-DevLauncherWindows

    $processes = @(Get-TServerProcesses)
    if ($processes.Count -eq 0) {
        Write-Host '没有正在运行的 TServer。' -ForegroundColor Yellow
    } else {
        $ids = @($processes | ForEach-Object ProcessId)
        $roots = @($processes | Where-Object { $ids -notcontains $_.ParentProcessId })
        foreach ($process in $roots) {
            Write-Host ("关闭 TServer 进程树 pid {0}" -f $process.ProcessId) -ForegroundColor Cyan
            taskkill.exe /F /T /PID $process.ProcessId 2>&1 |
                ForEach-Object { Write-Host "  $_" }
        }
        Start-Sleep -Seconds 2
    }

    # 临时目录属于引擎生命周期；不能在这里清理其他实例可能仍在使用的目录。
    if (Get-TServerProcesses) {
        throw 'TServer 进程仍然存在，拒绝启动新的实例。'
    }
}

if (-not $StartOnly) {
    Stop-TServer
}
if ($StopOnly) {
    exit 0
}
if (-not (Test-Path -LiteralPath $bat)) {
    throw "找不到 $bat，请先运行 ./dev build。"
}

New-Item -ItemType Directory -Force -Path $stateDir | Out-Null
$logDir = Join-Path $stateDir 'logs'
New-Item -ItemType Directory -Force -Path $logDir | Out-Null
$stamp = Get-Date -Format 'yyyyMMdd-HHmmss'
$log = Join-Path $logDir "server-$stamp.log"
$powerShell = (Get-Command pwsh.exe -ErrorAction SilentlyContinue).Source
if (-not $powerShell) { $powerShell = 'powershell.exe' }

# 可见 PowerShell 窗口运行发行目录，同时保留 UTF-8 日志。
$escapedBat = $bat.Replace("'", "''")
$escapedLog = $log.Replace("'", "''")
$inner = "`$Host.UI.RawUI.WindowTitle='TServer 服务端'; " +
    "chcp 65001 > `$null; [Console]::OutputEncoding=[System.Text.Encoding]::UTF8; " +
    "& '$escapedBat' 2>&1 | Tee-Object -FilePath '$escapedLog'"
$encoded = [Convert]::ToBase64String([Text.Encoding]::Unicode.GetBytes($inner))
$window = Start-Process -FilePath $powerShell -WindowStyle Normal `
    -WorkingDirectory $dist -ArgumentList @('-NoProfile', '-NoExit', '-EncodedCommand', $encoded) -PassThru

Set-Content -LiteralPath $launcherPidFile -Value $window.Id -Encoding ascii -NoNewline
Write-Host ("TServer 已在可见窗口启动，PowerShell pid {0}" -f $window.Id) -ForegroundColor Green
Write-Host ("日志：{0}" -f $log)

for ($i = 0; $i -lt 60; $i++) {
    Start-Sleep -Milliseconds 500
    # 监听端口由 server.properties 决定；只认本实例进程实际打开的监听。
    $listen = Get-TServerListeners | Select-Object -First 1
    if ($listen) {
        Write-Host ("{0} 已监听（引擎 pid {1}），战役室已开放。" -f $listen.LocalPort, $listen.OwningProcess) -ForegroundColor Green
        exit 0
    }
    if ($window.HasExited) {
        throw ("启动窗口已退出，退出码 {0}；请查看日志：{1}" -f $window.ExitCode, $log)
    }
}
throw "30 秒内未检测到本实例的游戏监听，请检查日志：$log"

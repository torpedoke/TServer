<#
搜打撤真机验收一键准备脚本（原版 PC 1.15）。

它只做三件事：准备隔离安装、启动服务端、在网页侧注册一个测试账号并打印绑定码。
不碰生产 5123，也不改游戏安装；客户端怎么连、怎么打由操作者完成。

用法：
  powershell -NoProfile -File run-acceptance.ps1            # 准备并启动
  powershell -NoProfile -File run-acceptance.ps1 -Stop      # 关服并打印最终金币

前置：先构建一次发行包（./gradlew :server-launcher:installDist）。
#>
param(
    [string]$Installation = (Join-Path $PSScriptRoot '..\..\server-launcher\build\install\tserver'),
    [string]$DataRoot = (Join-Path $PSScriptRoot '..\..\.testlab\acceptance\home'),
    [string]$GameDir = 'D:\Rusted Warfare',
    [int]$GamePort = 15330,
    [int]$WebPort = 15331,
    [string]$WebHost = '127.0.0.1',
    [string]$Token = 'acceptance-token-0123456789abcdef',
    [string]$Username = 'acceptance',
    [string]$Password = 'acceptance-password-123',
    [switch]$InstallClientMods,
    [string[]]$ClientModsRoots = @('D:\Rusted Warfare\mods\units', 'D:\RWJS\mods\units'),
    [switch]$Report,
    [switch]$Stop
)
$ErrorActionPreference = 'Stop'
$OutputEncoding = [Console]::OutputEncoding = [System.Text.UTF8Encoding]::new($false)
$homePath = [IO.Path]::GetFullPath($DataRoot)
$installPath = [IO.Path]::GetFullPath($Installation)
$pidFile = Join-Path $DataRoot 'server.pid'
$tokenFile = Join-Path $DataRoot 'session.token'
$webBase = "http://127.0.0.1:$WebPort/sw/api/v1"

function Stop-Acceptance {
    # 先读状态，再停服：停完就查不到金币了。
    if (Test-Path -LiteralPath $tokenFile) {
        $saved = (Get-Content -LiteralPath $tokenFile).Trim()
        try {
            $state = Invoke-RestMethod -Uri "$webBase/state" -Headers @{ 'X-Search-Withdraw-Session' = $saved }
            Write-Host ("账号 {0}：金币={1}，下一局投入={2}，绑定={3}" -f `
                $state.account.username, $state.account.coins, $state.account.matchSpend, $state.account.bound)
        } catch {
            Write-Warning "读取账号状态失败（服务端可能已停止）：$($_.Exception.Message)"
        }
    }
    if (Test-Path -LiteralPath $pidFile) {
        $processId = (Get-Content -LiteralPath $pidFile).Trim()
        if ($processId) {
            & taskkill.exe /PID $processId /T /F 2>$null | Out-Null
            Write-Host "已请求停止进程 $processId"
        }
        Remove-Item -LiteralPath $pidFile -Force -ErrorAction SilentlyContinue
    }
    # .bat 只是壳，真正监听的是子 java；壳先退出时用端口反查兜底。
    Start-Sleep -Seconds 2
    foreach ($port in @($GamePort, $WebPort)) {
        $owner = Get-NetTCPConnection -LocalPort $port -State Listen -ErrorAction SilentlyContinue |
            Select-Object -First 1
        if ($owner) {
            Write-Host "端口 $port 仍被 pid=$($owner.OwningProcess) 占用，强制结束"
            Stop-Process -Id $owner.OwningProcess -Force -ErrorAction SilentlyContinue
        }
    }
}

if ($Stop) {
    Stop-Acceptance
    return
}

function ConvertFrom-Base64Url([string]$value) {
    if ([string]::IsNullOrEmpty($value)) { return '' }
    $text = $value.Replace('-', '+').Replace('_', '/')
    switch ($text.Length % 4) {
        2 { $text += '==' }
        3 { $text += '=' }
    }
    return [Text.Encoding]::UTF8.GetString([Convert]::FromBase64String($text))
}

function Show-Report {
    $stateFile = Join-Path $homePath 'plugins/.tserver-search-withdraw/accounts.state'
    if (!(Test-Path -LiteralPath $stateFile)) { Write-Warning "还没有账号状态：$stateFile"; return }
    # TSW3 列序：0 uuid,1 别名,2 显示名,3 军衔索引,4 资金,5 待结算,6 当前档胜场,7 投入,
    # 8 salt,9 密码摘要,10 绑定码摘要,11 绑定码过期,12 会话,13 playerId,14 绑定名,15 槽位,
    # 16 最近扣款 key,17 扣款金额,18 扣款状态,19 最近结算 key,20 最近胜场 key
    $rankNames = @('游民','士兵','队长','排长','营长','连长','旅长','师长','将军','铁锈元帅')
    $found = $false
    foreach ($line in Get-Content -LiteralPath $stateFile -Encoding UTF8) {
        $fields = $line -split "`t"
        if ($fields.Count -lt 21) { continue }
        if ((ConvertFrom-Base64Url $fields[1]) -ne $Username) { continue }
        $found = $true
        $rankIndex = [int]$fields[3]
        $rank = if ($rankIndex -ge 0 -and $rankIndex -lt $rankNames.Count) { $rankNames[$rankIndex] } else { "index=$rankIndex" }
        $bound = if ($fields[15] -ne '-1') { "slot=$($fields[15]) name=$(ConvertFrom-Base64Url $fields[14])" } else { '未绑定' }
        Write-Host ("账号      : {0}" -f $Username)
        Write-Host ("客户端身份: {0}" -f (ConvertFrom-Base64Url $fields[0]))
        Write-Host ("军衔      : {0}" -f $rank)
        Write-Host ("资金      : {0}" -f $fields[4])
        Write-Host ("待结算    : {0}" -f $fields[5])
        Write-Host ("当前档胜场: {0}" -f $fields[6])
        Write-Host ("下一局投入: {0}" -f $fields[7])
        Write-Host ("绑定      : {0}" -f $bound)
        Write-Host ("最近扣款  : 金额={0} 状态={1} key={2}" -f $fields[17], (ConvertFrom-Base64Url $fields[18]), (ConvertFrom-Base64Url $fields[16]))
        Write-Host ("最近结算  : key={0}" -f (ConvertFrom-Base64Url $fields[19]))
        Write-Host ("最近胜场  : key={0}" -f (ConvertFrom-Base64Url $fields[20]))
    }
    if (-not $found) { Write-Warning "状态文件里没有账号 $Username" }
}

if ($Report) {
    Show-Report
    return
}

if ($InstallClientMods) {
    foreach ($root in $ClientModsRoots) {
        if (!(Test-Path -LiteralPath $root -PathType Container)) {
            Write-Warning "跳过不存在的客户端 mod 目录：$root"
            continue
        }
        $target = Join-Path $root 'tserver-search-withdraw'
        if (Test-Path -LiteralPath $target) { Remove-Item -LiteralPath $target -Recurse -Force }
        New-Item -ItemType Directory -Force -Path $target | Out-Null
        Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'mod-info.txt') -Destination $target -Force
        Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'units') -Destination $target -Recurse
        Write-Host "客户端 mod 已部署：$target"
    }
}

if (!(Test-Path -LiteralPath (Join-Path $installPath 'lib'))) {
    throw "找不到发行包：$installPath（先运行 ./gradlew :server-launcher:installDist）"
}
if (!(Test-Path -LiteralPath (Join-Path $GameDir 'game-lib.jar'))) {
    throw "找不到原版引擎：$GameDir"
}
foreach ($port in @($GamePort, $WebPort)) {
    # 只看 Listen：上一次运行留下的 TIME_WAIT / ESTABLISHED 不该挡住重启。
    $busy = Get-NetTCPConnection -LocalPort $port -State Listen -ErrorAction SilentlyContinue
    if ($busy) {
        $ownerPid = $busy[0].OwningProcess
        throw "端口 $port 已被占用（pid=$ownerPid）；先 -Stop 或换端口"
    }
}

# 1) 隔离安装：mods / plugins / config 全部在独立数据根下。
foreach ($name in 'config', 'mods', 'maps', 'plugins') {
    New-Item -ItemType Directory -Force -Path (Join-Path $homePath $name) | Out-Null
}
$modSource = $PSScriptRoot
$modTarget = Join-Path $homePath 'mods/tserver-search-withdraw'
if (Test-Path -LiteralPath $modTarget) { Remove-Item -LiteralPath $modTarget -Recurse -Force }
Copy-Item -LiteralPath $modSource -Destination $modTarget -Recurse
$pluginSource = Join-Path $installPath 'plugins'
Get-ChildItem -LiteralPath $pluginSource -Filter '*.jar' |
    Copy-Item -Destination (Join-Path $homePath 'plugins') -Force
if (-not (Test-Path -LiteralPath (Join-Path $homePath 'plugins/tserver-search-withdraw-web.jar'))) {
    throw "发行包里没有 search-withdraw 插件：$pluginSource"
}

$actions = (1..10 | ForEach-Object { "swDeployHelper/csw$_" }) -join ','
$utf8NoBom = New-Object System.Text.UTF8Encoding($false)
[IO.File]::WriteAllLines((Join-Path $homePath 'config/server.properties'), [string[]]@(
    'room.allow_controller_return=true'
    'room.auto_open=true'
    'plugins.disabled='
    "server.port=$GamePort"
    'mods.enabled=tserver-search-withdraw'
    "gameplay.unit_actions=$actions"
    # 需要原生 P0（PR #23）：把同一批 action 标成服务器专用，客户端点击会被宿主丢弃。
    "gameplay.server_only_actions=$actions"
    "gameplay.spawn_whitelist_enabled=true"
    "gameplay.spawn_units=swDeployHelper"
    'debug.allow_room_controller=false'
    'room.host_policy=first_player'
), $utf8NoBom)
[IO.File]::WriteAllLines((Join-Path $homePath 'config/web.properties'), [string[]]@(
    'web.enabled=true'
    "web.host=$WebHost"
    "web.port=$WebPort"
    "web.token=$Token"
), $utf8NoBom)

# 2) 启动服务端（隐藏窗口，日志留在数据根）。
$env:TSERVER_HOME = $homePath
$env:TSERVER_GAME_DIR = $GameDir
$log = Join-Path $homePath 'server.out.log'
$err = Join-Path $homePath 'server.err.log'
$process = Start-Process -FilePath (Join-Path $installPath 'bin/tserver.bat') -WindowStyle Hidden `
    -RedirectStandardOutput $log -RedirectStandardError $err -PassThru
$process.Id | Set-Content -LiteralPath $pidFile -Encoding ascii
Write-Host "服务端已启动：pid=$($process.Id)，日志 $log"

# 3) 等就绪：以端口实际监听为准，不依赖日志文本编码。
$deadline = (Get-Date).AddSeconds(120)
while ((Get-Date) -lt $deadline) {
    $game = Get-NetTCPConnection -LocalPort $GamePort -State Listen -ErrorAction SilentlyContinue
    $web = Get-NetTCPConnection -LocalPort $WebPort -State Listen -ErrorAction SilentlyContinue
    if ($game -and $web) { break }
    Start-Sleep -Seconds 2
}
$gameUp = Get-NetTCPConnection -LocalPort $GamePort -State Listen -ErrorAction SilentlyContinue
$webUp = Get-NetTCPConnection -LocalPort $WebPort -State Listen -ErrorAction SilentlyContinue
if (-not $gameUp) { throw "游戏端口 $GamePort 未监听，检查 $log 与 $err" }
if (-not $webUp) { throw "Web 端口 $WebPort 未监听，检查 $log 与 $err" }
# TCP 已监听后官方引擎还要几秒完成开局准备。
Start-Sleep -Seconds 5

# 4) 登录已存在的测试账号（注册只能在游戏内完成，脚本不再调用 /register）。
$body = @{ username = $Username; password = $Password } | ConvertTo-Json -Compress
$response = $null
try {
    $response = Invoke-RestMethod -Uri "$webBase/login" -Method Post -ContentType 'application/json' -Body $body -TimeoutSec 15
    Write-Host "网页登录成功：$Username（$($response.account.rank)）"
} catch {
    Write-Warning "网页登录失败：账号还不存在，或密码不对。"
    Write-Warning "请在游戏内先执行：sw register <密码>（密码至少 8 位、不含空格）"
}
if ($response) { $response.token | Set-Content -LiteralPath $tokenFile -Encoding ascii }

Write-Host ''
Write-Host '================ 客户端验收步骤 ================'
Write-Host ("1. 原版客户端连接 127.0.0.1:{0}（两端的 mods/units 里都要有 tserver-search-withdraw）" -f $GamePort)
Write-Host '2. 进服应看到：欢迎 游民 <名字> 介入战局! 以及 资金/待结算/胜场 三行明细'
Write-Host '3. 输入：.register <密码>   （6 位以上、不含空格；只设凭证，晋级仍看胜场）'
Write-Host ("   若该账号已设置过密码，改为：.login {0}" -f $Password)
Write-Host '   网页登录只用于恢复账号身份；所有玩家进服和终局都会自动结算，无需 .login'
Write-Host '4. 输入：.info 确认军衔/资金/待结算，再输入：.spend 3（每 1 金币 = 1 辆坦克，最多 10）'
Write-Host '5. 房主开局，观察自己基地的「搜打撤部署台」旁是否出现 3 辆小坦克'
Write-Host '6. 造 0/1/2 个采矿建筑，结束对局，核对结算消息里的矿井数与金币'
Write-Host '7. 回到大厅输入：.info 查看自动入账后的资金与溢出池；超额收益达到下一容量后自动吸收'
Write-Host ("8. 收尾核对：powershell -NoProfile -File {0} -Report" -f $PSCommandPath)
Write-Host ("             powershell -NoProfile -File {0} -Stop   （关服并读回金币）" -f $PSCommandPath)
Write-Host '==============================================='
if ($response) {
    Write-Host ("当前军衔={0}，金币={1}/{2}，投入={3}" -f $response.account.rank, $response.account.coins, $response.account.capacity, $response.account.matchSpend)
} else {
    Write-Host '账号尚未建立：先在游戏内 sw register <密码>，然后重新运行本脚本或直接 -Report 查看。'
}

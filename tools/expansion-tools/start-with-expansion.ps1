param(
    [Parameter(Mandatory=$true)][string]$Archive,
    [Parameter(Mandatory=$true)][string]$ServerHome,
    [string]$PlatformUrl = 'https://listup.xn--rhqr8xvr4ahqsgka.com'
)
$ErrorActionPreference = 'Stop'
$resolvedHome = (Resolve-Path -LiteralPath $ServerHome).Path
$resolvedArchive = (Resolve-Path -LiteralPath $Archive).Path
$pointer = Join-Path $resolvedHome 'cache\expansion-prepared-path.txt'
& python (Join-Path $PSScriptRoot 'game_expansion.py') prepare --archive $resolvedArchive --home $resolvedHome --platform-url $PlatformUrl --spec-pointer $pointer
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
$env:TSERVER_HOME = $resolvedHome
$env:TSERVER_PREPARED_CONTENT = (Get-Content -LiteralPath $pointer -Raw -Encoding UTF8).Trim()
if (-not $env:TSERVER_GAME_DIR) { $env:TSERVER_GAME_DIR = Join-Path $resolvedHome 'engine\official115' }
Push-Location -LiteralPath $resolvedHome
try { & (Join-Path $resolvedHome 'bin\tserver.bat'); exit $LASTEXITCODE }
finally { Pop-Location }

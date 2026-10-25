# Run with: powershell -NoProfile -File tools/test_dev_launcher.ps1
# Load only helper definitions: never start or stop a real process.
$ErrorActionPreference = 'Stop'
$OutputEncoding = [Console]::OutputEncoding = [Text.UTF8Encoding]::new($false)
$source = Join-Path (Split-Path -Parent $PSScriptRoot) 'scripts/tserver-dev.ps1'
$tokens = $null
$parseErrors = $null
$tree = [System.Management.Automation.Language.Parser]::ParseFile($source, [ref]$tokens, [ref]$parseErrors)
if ($parseErrors.Count) { throw ($parseErrors | Out-String) }
foreach ($name in @('Test-DevLauncherProcess', 'Get-TServerListeners')) {
    $definition = $tree.Find({
        param($node)
        $node -is [System.Management.Automation.Language.FunctionDefinitionAst] -and $node.Name -eq $name
    }, $true)
    if (-not $definition) { throw "Missing helper: $name" }
    Invoke-Expression $definition.Extent.Text
}

$bat = 'D:\test checkout\dist\dev\tserver\bin\tserver.bat'
$encoded = [Convert]::ToBase64String([Text.Encoding]::Unicode.GetBytes("& '$bat'"))
$otherEncoded = [Convert]::ToBase64String([Text.Encoding]::Unicode.GetBytes("Write-Host 'unrelated'"))
$cases = @(
    @{ Label='owned encoded launcher'; Name='pwsh.exe'; CommandLine="pwsh.exe -EncodedCommand $encoded"; Expected=$true },
    @{ Label='owned plain launcher'; Name='powershell.exe'; CommandLine="powershell.exe -Command & '$bat'"; Expected=$true },
    @{ Label='PID reused by another program'; Name='editor.exe'; CommandLine='editor.exe'; Expected=$false },
    @{ Label='unrelated encoded shell'; Name='powershell.exe'; CommandLine="powershell.exe -EncodedCommand $otherEncoded"; Expected=$false },
    @{ Label='another checkout'; Name='pwsh.exe'; CommandLine='pwsh.exe -Command D:\other\bin\tserver.bat'; Expected=$false },
    @{ Label='empty command line'; Name='pwsh.exe'; CommandLine=''; Expected=$false }
)
foreach ($case in $cases) {
    $process = [pscustomobject]@{Name=$case.Name; CommandLine=$case.CommandLine}
    if ((Test-DevLauncherProcess $process) -ne $case.Expected) { throw "FAIL: $($case.Label)" }
    Write-Output "PASS: $($case.Label)"
}
if (Test-DevLauncherProcess $null) { throw 'FAIL: exited launcher' }
Write-Output 'PASS: exited launcher'

function Get-TServerProcesses { [pscustomobject]@{ProcessId=4242} }
function Get-NetTCPConnection {
    param($State, $ErrorAction)
    [pscustomobject]@{OwningProcess=7777; LocalPort=5123}
    [pscustomobject]@{OwningProcess=4242; LocalPort=5138}
}
$listeners = @(Get-TServerListeners)
if ($listeners.Count -ne 1 -or $listeners[0].LocalPort -ne 5138) {
    throw 'FAIL: custom game port must be accepted and unrelated default port ignored'
}
Write-Output 'PASS: custom port and unrelated listener'
function Get-TServerProcesses { }
if (@(Get-TServerListeners).Count -ne 0) { throw 'FAIL: absent server reported ready' }
Write-Output 'PASS: absent server never reports ready'

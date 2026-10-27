#requires -Version 7.0
param(
    [ValidateSet('status', 'deploy', 'start')][string]$Action = 'status',
    [ValidateRange(1, 65535)][int]$Port = 5123,
    [string]$LabRoot = (Join-Path (Split-Path $PSScriptRoot) '.testlab/l4-client-lab'),
    [string[]]$ClientModDirectories = @('D:\RWJS\mods\units\tserver-l4-probe', 'D:\Rusted Warfare\mods\units\tserver-l4-probe'),
    [string]$ClientLog = 'D:\Rusted Warfare\lastrun.log'
)
$ErrorActionPreference = 'Stop'
$OutputEncoding = [Console]::OutputEncoding = [System.Text.UTF8Encoding]::new($false)
if (!(Test-Path -LiteralPath $LabRoot -PathType Container)) { throw "Local experimental assets missing: $LabRoot" }
$LabRoot = (Resolve-Path -LiteralPath $LabRoot).ProviderPath
if ($Port -in 5124, 5211, 5212) { throw 'Reserved port; default L4 port is 5123.' }

function Invoke-LabScript([string]$Name, [hashtable]$Arguments = @{}) {
    $scriptFile = Join-Path $LabRoot $Name
    if (!(Test-Path -LiteralPath $scriptFile -PathType Leaf)) {
        throw "Experimental helper is not included in the repository: $scriptFile"
    }
    & $scriptFile @Arguments
}

switch ($Action) {
    'deploy' { Invoke-LabScript 'deploy-local-clients.ps1' }
    'start' {
        $listener = @(Get-NetTCPConnection -State Listen -LocalPort $Port -ErrorAction SilentlyContinue)
        if ($listener.Count) { throw "Port $Port already listening. Use status; do not start a second host." }
        Write-Output "Connect BOTH clients to 127.0.0.1:$Port"
        Invoke-LabScript 'run-lab.ps1' @{ Mode = 'real'; Port = $Port }
    }
    'status' {
        if (!$ClientModDirectories.Count) { throw 'At least one client Mod directory is required.' }
        $source = Join-Path $LabRoot 'mod/tserver-l4-probe'
        if (!(Test-Path -LiteralPath $source -PathType Container)) { throw "Probe Mod source missing: $source" }
        $files = @(Get-ChildItem -LiteralPath $source -Recurse -File)
        if (!$files.Count) { throw "Probe Mod source is empty: $source" }
        Write-Output "L4 connection address: 127.0.0.1:$Port"
        Get-NetTCPConnection -State Listen -ErrorAction SilentlyContinue |
            Where-Object LocalPort -in $Port, 5123 |
            Select-Object LocalAddress, LocalPort, OwningProcess | Format-Table
        foreach ($target in $ClientModDirectories) {
            if (!(Test-Path -LiteralPath $target -PathType Container)) { throw "Client Mod directory missing: $target" }
            foreach ($file in $files) {
                $relative = [IO.Path]::GetRelativePath($source, $file.FullName)
                $destination = Join-Path $target $relative
                if (!(Test-Path -LiteralPath $destination -PathType Leaf) -or
                    (Get-FileHash -LiteralPath $file.FullName).Hash -ne (Get-FileHash -LiteralPath $destination).Hash) {
                    throw "Missing or mismatched client file: $destination"
                }
            }
            if (@(Get-ChildItem -LiteralPath $target -Recurse -File).Count -ne $files.Count) {
                throw "Extra client files: $target"
            }
            Write-Output "Files match: $target"
        }
        if ($ClientLog -and (Test-Path -LiteralPath $ClientLog -PathType Leaf)) {
            Write-Output 'Latest original-client connection attempts:'
            Select-String -LiteralPath $ClientLog -Pattern 'joinAddress=|Connect to server:|checksum c:' -Encoding utf8 |
                Select-Object -Last 6 | ForEach-Object Line
        }
    }
}

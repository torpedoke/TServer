param(
    [ValidateSet('status','deploy','start')][string]$Action = 'status',
    [int]$Port = 5123
)
$ErrorActionPreference = 'Stop'
$OutputEncoding = [Console]::OutputEncoding = [System.Text.UTF8Encoding]::new($false)
$project = Split-Path $PSScriptRoot
$lab = Join-Path $project '.testlab\l4-client-lab'
if (!(Test-Path -LiteralPath $lab)) { throw "Local experimental assets missing: $lab" }
if ($Port -in 5124,5211,5212) { throw 'Reserved port; default L4 port is 5123.' }
switch ($Action) {
    'deploy' { & (Join-Path $lab 'deploy-local-clients.ps1') }
    'start' {
        $listener = @(Get-NetTCPConnection -State Listen -LocalPort $Port -ErrorAction SilentlyContinue)
        if ($listener.Count) { throw "Port $Port already listening. Use status; do not start a second host." }
        Write-Output "Connect BOTH clients to 127.0.0.1:$Port"
        & (Join-Path $lab 'run-lab.ps1') -Mode real -Port $Port
    }
    'status' {
        Write-Output "L4 connection address: 127.0.0.1:$Port"
        Get-NetTCPConnection -State Listen -ErrorAction SilentlyContinue |
            Where-Object LocalPort -in $Port,5123 |
            Select-Object LocalAddress,LocalPort,OwningProcess | Format-Table
        $source = Join-Path $lab 'mod\tserver-l4-probe'
        foreach ($target in @('D:\RWJS\mods\units\tserver-l4-probe','D:\Rusted Warfare\mods\units\tserver-l4-probe')) {
            foreach ($file in Get-ChildItem -LiteralPath $source -Recurse -File) {
                $relative = [IO.Path]::GetRelativePath($source,$file.FullName)
                $destination = Join-Path $target $relative
                if (!(Test-Path -LiteralPath $destination) -or
                    (Get-FileHash -LiteralPath $file.FullName).Hash -ne (Get-FileHash -LiteralPath $destination).Hash) {
                    throw "Missing or mismatched client file: $destination"
                }
            }
            if (@(Get-ChildItem -LiteralPath $target -Recurse -File).Count -ne @(Get-ChildItem -LiteralPath $source -Recurse -File).Count) {
                throw "Extra client files: $target"
            }
            Write-Output "Files match: $target"
        }
        $log = 'D:\Rusted Warfare\lastrun.log'
        if (Test-Path -LiteralPath $log) {
            Write-Output 'Latest original-client connection attempts:'
            Select-String -LiteralPath $log -Pattern 'joinAddress=|Connect to server:|checksum c:' -Encoding utf8 |
                Select-Object -Last 6 | ForEach-Object Line
        }
    }
}

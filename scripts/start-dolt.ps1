param(
    [ValidateRange(1,65535)][int]$Port = 3307,
    [string]$Directory = (Join-Path $PSScriptRoot '../build/dolt')
)

. "$PSScriptRoot/environment.ps1"
$executable = $env:DOLT_EXECUTABLE
if (-not $executable) { $executable = (Get-Command dolt -ErrorAction Stop).Source }
$executable = (Resolve-Path -LiteralPath $executable).Path
[void](New-Item -ItemType Directory -Force -Path $Directory)
$homePath = (Resolve-Path -LiteralPath $Directory).Path
$dataPath = Join-Path $homePath 'data'
$env:DOLT_ROOT_PATH = Join-Path $homePath 'config'
[void](New-Item -ItemType Directory -Force -Path $dataPath,$env:DOLT_ROOT_PATH)
if (Get-NetTCPConnection -State Listen -LocalPort $Port -ErrorAction SilentlyContinue) {
    throw "Dolt SQL port $Port is already in use."
}
$arguments = @('--data-dir', ('"' + $dataPath + '"'), 'sql-server', '--host', '127.0.0.1', '--port', "$Port")
$process = Start-Process -FilePath $executable -ArgumentList $arguments -WorkingDirectory $homePath -RedirectStandardOutput (Join-Path $homePath 'sql-server.out.log') -RedirectStandardError (Join-Path $homePath 'sql-server.err.log') -WindowStyle Hidden -PassThru
$deadline = [DateTime]::UtcNow.AddSeconds(15)
while ([DateTime]::UtcNow -lt $deadline) {
    if ($process.HasExited) { throw "Dolt stopped during startup. See $homePath\sql-server.err.log." }
    $listener = Get-NetTCPConnection -LocalAddress '127.0.0.1' -LocalPort $Port -State Listen -ErrorAction SilentlyContinue
    if ($listener.OwningProcess -eq $process.Id) {
        [pscustomobject]@{ pid = $process.Id; port = $Port; data = $dataPath } |
            ConvertTo-Json | Set-Content -LiteralPath (Join-Path $homePath 'server.json')
        Write-Output "Dolt SQL server listening on 127.0.0.1:$Port (PID $($process.Id))."
        return
    }
    Start-Sleep -Milliseconds 300
}
throw "Dolt SQL server did not start. See $homePath\sql-server.err.log."

param(
    [string]$Directory = 'build/benchmark',
    [int]$PostgresPort = 55433,
    [int]$DoltPort = 33317,
    [string]$PostgresExe,
    [string]$DoltExe
)

$ErrorActionPreference = 'Stop'
function ExistingExecutable([int]$Port) {
    $connection = Get-NetTCPConnection -LocalAddress '127.0.0.1' -LocalPort $Port -State Listen | Select-Object -First 1
    (Get-Process -Id $connection.OwningProcess).Path
}
if (!$PostgresExe) { $PostgresExe = ExistingExecutable 54832 }
if (!$DoltExe) { $DoltExe = ExistingExecutable 3307 }
if ([IO.Path]::GetFileName($PostgresExe) -ne 'postgres.exe' -or [IO.Path]::GetFileName($DoltExe) -ne 'dolt.exe') {
    throw 'Supply the PostgreSQL and Dolt server executable paths.'
}
foreach ($port in $PostgresPort, $DoltPort) {
    if (Get-NetTCPConnection -LocalPort $port -State Listen -ErrorAction SilentlyContinue) { throw "Benchmark port $port is in use." }
}
$folder = (New-Item -ItemType Directory -Path $Directory -Force).FullName
$pgData = Join-Path $folder 'postgres'
$doltData = Join-Path $folder 'dolt'
if ((Test-Path -LiteralPath $pgData) -or (Test-Path -LiteralPath $doltData)) { throw 'Use a fresh benchmark directory.' }
$initdb = Join-Path (Split-Path -Parent $PostgresExe) 'initdb.exe'
& $initdb --pgdata $pgData --username bench --encoding UTF8 --locale C --auth trust | Set-Content -LiteralPath (Join-Path $folder 'initdb.log')
if ($LASTEXITCODE -ne 0) { throw 'The disposable PostgreSQL cluster could not be initialized.' }
[void](New-Item -ItemType Directory -Path $doltData, (Join-Path $folder 'dolt-config') -Force)
$env:DOLT_ROOT_PATH = Join-Path $folder 'dolt-config'
$postgres = Start-Process -FilePath $PostgresExe -ArgumentList @('-D', ('"' + $pgData + '"'), '-h', '127.0.0.1', '-p', "$PostgresPort") -WindowStyle Hidden -PassThru -RedirectStandardOutput (Join-Path $folder 'postgres.out.log') -RedirectStandardError (Join-Path $folder 'postgres.err.log')
$dolt = Start-Process -FilePath $DoltExe -ArgumentList @('--data-dir', ('"' + $doltData + '"'), 'sql-server', '--host', '127.0.0.1', '--port', "$DoltPort") -WorkingDirectory $folder -WindowStyle Hidden -PassThru -RedirectStandardOutput (Join-Path $folder 'dolt.out.log') -RedirectStandardError (Join-Path $folder 'dolt.err.log')
$metadata = [ordered]@{
    postgresPid = $postgres.Id
    postgresPort = $PostgresPort
    postgresExe = $PostgresExe
    postgresData = $pgData
    doltPid = $dolt.Id
    doltPort = $DoltPort
    doltExe = $DoltExe
    doltData = $doltData
}
$metadata | ConvertTo-Json | Set-Content -LiteralPath (Join-Path $folder 'engines.json')
foreach ($entry in @(@{Process=$postgres;Port=$PostgresPort}, @{Process=$dolt;Port=$DoltPort})) {
    $deadline = (Get-Date).AddSeconds(20)
    do {
        if ($entry.Process.HasExited) { throw "Benchmark engine on port $($entry.Port) exited. Check its log in $folder." }
        $listener = Get-NetTCPConnection -LocalAddress '127.0.0.1' -LocalPort $entry.Port -State Listen -ErrorAction SilentlyContinue
        if ($listener.OwningProcess -eq $entry.Process.Id) { break }
        Start-Sleep -Milliseconds 300
    } until ((Get-Date) -ge $deadline)
    if ($listener.OwningProcess -ne $entry.Process.Id) { throw "No benchmark listener on port $($entry.Port)." }
}
$metadata | ConvertTo-Json

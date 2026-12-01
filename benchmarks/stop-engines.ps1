param([string]$Directory = 'build/benchmark')

$ErrorActionPreference = 'Stop'
$folder = (Resolve-Path -LiteralPath $Directory).Path
$engines = Get-Content -LiteralPath (Join-Path $folder 'engines.json') -Raw | ConvertFrom-Json
foreach ($engine in @(
    @{ Port = $engines.postgresPort; Pid = $engines.postgresPid; Data = $engines.postgresData; Exe = $engines.postgresExe; Kind = 'postgres' },
    @{ Port = $engines.doltPort; Pid = $engines.doltPid; Data = $engines.doltData; Exe = $engines.doltExe; Kind = 'dolt' }
)) {
    $data = (Resolve-Path -LiteralPath $engine.Data).Path
    if (!$data.StartsWith($folder + [IO.Path]::DirectorySeparatorChar, [StringComparison]::OrdinalIgnoreCase)) {
        throw 'The data directory is outside the benchmark folder.'
    }
    $socket = Get-NetTCPConnection -LocalAddress '127.0.0.1' -LocalPort $engine.Port -State Listen -ErrorAction SilentlyContinue
    if (!$socket) { continue }
    $process = Get-CimInstance Win32_Process -Filter "ProcessId=$($socket.OwningProcess)"
    if ($process.ProcessId -ne $engine.Pid -or $process.ExecutablePath -ne $engine.Exe -or !$process.CommandLine.Contains($data)) {
        throw "The listener on $($engine.Port) is outside the benchmark engine."
    }
    if ($engine.Kind -eq 'postgres') {
        $control = Join-Path (Split-Path -Parent $engine.Exe) 'pg_ctl.exe'
        & $control stop -D $data -m fast -w -t 25
        if ($LASTEXITCODE -ne 0) { throw 'The isolated PostgreSQL engine did not stop.' }
    } else {
        Stop-Process -Id $process.ProcessId
    }
    "Stopped isolated $($engine.Kind) on port $($engine.Port)."
}

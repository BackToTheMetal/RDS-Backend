param(
    [string]$Directory = 'build/benchmark',
    [ValidateRange(16,5000)][int]$Roots = 500,
    [ValidateRange(32,248)][int]$Depth = 160,
    [ValidatePattern('^[a-z0-9]{1,8}$')][string]$Trial = 'api',
    [string[]]$Profiles = @('dolt', 'postgres-blocks', 'dolt-blocks', 'postgres')
)

. "$PSScriptRoot/../scripts/environment.ps1"
$folder = (Resolve-Path -LiteralPath $Directory).Path
$engines = Get-Content -LiteralPath (Join-Path $folder 'engines.json') -Raw | ConvertFrom-Json
if ($engines.postgresPort -eq 54832 -or $engines.doltPort -eq 3307) { throw 'Use the isolated benchmark engines.' }
$env:AGREEMENT_HOME = (Resolve-Path -LiteralPath (Join-Path $TestbedBuild 'samples/agreement')).Path
$env:TESTBED_PG_USER = 'bench'
$env:TESTBED_PG_PASSWORD = ''
$env:TESTBED_PG_BLOCKS_USER = 'bench'
$env:TESTBED_PG_BLOCKS_PASSWORD = ''
$env:TESTBED_DOLT_USER = 'root'
$env:TESTBED_DOLT_PASSWORD = ''
$env:TESTBED_DOLT_URL = "jdbc:mysql://127.0.0.1:$($engines.doltPort)/?sslMode=DISABLED&connectTimeout=5000&connectionTimeZone=UTC"
$env:TESTBED_DOLT_BLOCK_BYTES = '1024'
$env:TESTBED_PG_BLOCK_BYTES = '1024'
$env:TESTBED_EXPERIMENTS_FILE = Join-Path $TestbedRoot 'experiments.json'
$shell = (Get-Process -Id $PID).Path
$launcher = Join-Path $TestbedRoot 'scripts/start.ps1'
$port = 18410

foreach ($profile in $Profiles) {
    $url = "http://127.0.0.1:$port"
    if (Get-NetTCPConnection -State Listen -LocalPort $port -ErrorAction SilentlyContinue) { throw "REST benchmark port $port is in use." }
    & "$PSScriptRoot/run-store.ps1" -Directory $folder -Mode provision -Trial $Trial -Profiles $profile
    $database = "mpsbench_provision_${Trial}_$($profile.Replace('-', '_'))"
    $env:TESTBED_PG_URL = "jdbc:postgresql://127.0.0.1:$($engines.postgresPort)/$database"
    $env:TESTBED_PG_BLOCKS_URL = $env:TESTBED_PG_URL
    $env:TESTBED_DOLT_DATABASE = $database
    $env:TESTBED_DOLT_BLOCKS_DATABASE = $database
    $env:TESTBED_EDITOR_PORT = [string]$port
    $outLog = Join-Path $folder "rest-$profile.out.log"
    $errLog = Join-Path $folder "rest-$profile.err.log"
    $server = Start-Process -FilePath $shell -ArgumentList @('-NoProfile','-File',('"'+$launcher+'"'),'-Mode','editor','-Experiment',$profile) -WorkingDirectory $TestbedRoot -WindowStyle Hidden -RedirectStandardOutput $outLog -RedirectStandardError $errLog -PassThru
    try {
        $ready = $false
        $deadline = (Get-Date).AddSeconds(55)
        do {
            if ($server.HasExited) { Get-Content -LiteralPath $errLog -Tail 16; throw "The $profile REST benchmark server exited." }
            try { $ready = (Invoke-RestMethod "$url/api/health" -TimeoutSec 2).status -eq 'ready' }
            catch { $ready = $false }
            if (!$ready) { Start-Sleep -Milliseconds 450 }
        } until ($ready -or (Get-Date) -ge $deadline)
        if (!$ready) { throw "The $profile REST benchmark server did not become ready." }
        & node (Join-Path $PSScriptRoot 'api-workload.mjs') $url $profile (Join-Path $folder "rest-$profile.jsonl") "$Roots" "$Depth"
        if ($LASTEXITCODE -ne 0) { throw "The $profile REST benchmark failed." }
    } finally {
        $socket = Get-NetTCPConnection -LocalAddress '127.0.0.1' -LocalPort $port -State Listen -ErrorAction SilentlyContinue
        if ($socket) {
            $child = Get-CimInstance Win32_Process -Filter "ProcessId=$($socket.OwningProcess)"
            if ($child.ParentProcessId -ne $server.Id -or $child.CommandLine -notlike "*runs\$($server.Id)-editor*" -or $child.CommandLine -notmatch 'testbed.server.Main') {
                throw "The listener on $port is outside the disposable benchmark process."
            }
            Stop-Process -Id $child.ProcessId
        }
    }
    $port++
}

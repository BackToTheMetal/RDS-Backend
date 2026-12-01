param(
    [string]$Directory,
    [ValidateRange(10,120)][int]$Seconds = 30,
    [ValidateSet('postgres','postgres-blocks','dolt','dolt-blocks')]
    [string[]]$Profiles = @('postgres','dolt','postgres-blocks','dolt-blocks'),
    [string]$PostgresExe,
    [string]$DoltExe
)

. "$PSScriptRoot/../scripts/environment.ps1"
if (!$Directory) { $Directory = "build/concurrency-$(Get-Date -Format 'yyyyMMdd-HHmmss')" }
$folder = [IO.Path]::GetFullPath($Directory, $TestbedRoot)
$buildRoot = (Resolve-Path -LiteralPath $TestbedBuild).Path + [IO.Path]::DirectorySeparatorChar
if (!$folder.StartsWith($buildRoot, [StringComparison]::OrdinalIgnoreCase) -or (Test-Path -LiteralPath $folder)) {
    throw 'Choose a fresh directory inside build for the disposable run.'
}

$mps = Get-TestbedMps
$java = Join-Path $mps 'jbr/bin/java.exe'
$agreement = (Resolve-Path -LiteralPath (Join-Path $TestbedBuild 'samples/agreement')).Path
$pgJdbc = Get-TestbedJdbc
$doltJdbc = Get-TestbedDoltJdbc
$serverClasspath = Get-TestbedServerClasspath $mps
$serverJar = Join-Path $TestbedBuild 'distributions/persistence-testbed-server.jar'
$built = Get-Item -LiteralPath $serverJar
$sources = @('server/src','server/resources','shared/src') | ForEach-Object { Join-Path $TestbedRoot $_ }
$newer = Get-ChildItem -LiteralPath $sources -Recurse -File |
    Where-Object LastWriteTimeUtc -gt $built.LastWriteTimeUtc | Select-Object -First 1
if ($newer) { throw "The server build predates $($newer.Name). Build the current server before benchmarking." }

if (!$PostgresExe -or !$DoltExe) {
    $previous = Get-Content -LiteralPath (Join-Path $TestbedBuild 'benchmark-gib/engines.json') -Raw | ConvertFrom-Json
    if (!$PostgresExe) { $PostgresExe = $previous.postgresExe }
    if (!$DoltExe) { $DoltExe = $previous.doltExe }
}
$PostgresExe = (Resolve-Path -LiteralPath $PostgresExe).Path
$DoltExe = (Resolve-Path -LiteralPath $DoltExe).Path
$pgPort = 55479
$doltPort = 33379
$firstEditorPort = 18470
$jdbcPoolSize = $env:TESTBED_DB_POOL_SIZE ?? '32'
$httpMaxRequests = $env:TESTBED_HTTP_MAX_REQUESTS ?? '128'
foreach ($port in @($pgPort, $doltPort) + ($firstEditorPort..($firstEditorPort + $Profiles.Count - 1))) {
    if (Get-NetTCPConnection -State Listen -LocalPort $port -ErrorAction SilentlyContinue) {
        throw "Benchmark port $port is in use."
    }
}

$failures = [Collections.Generic.List[string]]::new()
$metadata = Join-Path $folder 'engines.json'
try {
    & "$PSScriptRoot/start-engines.ps1" -Directory $folder -PostgresPort $pgPort -DoltPort $doltPort -PostgresExe $PostgresExe -DoltExe $DoltExe | Out-Null
    $runtimeJar = Join-Path $folder 'server.jar'
    Copy-Item -LiteralPath $serverJar -Destination $runtimeJar
    $processor = Get-CimInstance Win32_Processor -ErrorAction SilentlyContinue | Select-Object -First 1
    [ordered]@{
        startedAt = [DateTimeOffset]::UtcNow.ToString('O')
        cpu = $processor.Name
        logicalProcessors = [Environment]::ProcessorCount
        os = [Environment]::OSVersion.VersionString
        java = (Get-Content -LiteralPath (Join-Path $mps 'jbr/release') | Where-Object { $_ -like 'JAVA_VERSION=*' }).Split('=')[1].Trim('"')
        postgres = (& $PostgresExe --version)
        dolt = (& $DoltExe version | Select-Object -First 1)
        jarSha256 = (Get-FileHash -LiteralPath $runtimeJar).Hash.ToLowerInvariant()
        heapMiB = 2048
        jdbcPoolSize = [int]$jdbcPoolSize
        httpMaxRequests = [int]$httpMaxRequests
        profiles = $Profiles
        pacedSeconds = $Seconds
    } | ConvertTo-Json | Set-Content -LiteralPath (Join-Path $folder 'host.json')

    & "$PSScriptRoot/run-store.ps1" -Directory $folder -Mode provision -Trial c100 -Profiles $Profiles -ServerJar $runtimeJar
    for ($index = 0; $index -lt $Profiles.Count; $index++) {
        $profile = $Profiles[$index]
        $port = $firstEditorPort + $index
        $origin = "http://127.0.0.1:$port"
        $database = "mpsbench_provision_c100_$($profile.Replace('-', '_'))"
        $homePath = (New-Item -ItemType Directory -Path (Join-Path $folder "editor-$profile")).FullName
        $stderr = Join-Path $homePath 'server.err.log'
        $jdbc = if ($profile.StartsWith('dolt')) { $doltJdbc } else { $pgJdbc }
        $classpath = @($runtimeJar, $jdbc, $serverClasspath) -join [IO.Path]::PathSeparator
        $arguments = @('-ea','-Xms256m','-Xmx2048m','-Djava.awt.headless=true',
            ('"-Didea.home.path=' + $mps + '"'), ('"-Didea.system.path=' + $homePath + '"'),
            ('"-Didea.log.path=' + $homePath + '"'), '-cp', ('"' + $classpath + '"'), 'testbed.server.Main', 'editor')
        $pgUrl = "jdbc:postgresql://127.0.0.1:$pgPort/$database"
        $environment = @{
            AGREEMENT_HOME = $agreement
            TESTBED_EXPERIMENT = $profile
            TESTBED_EXPERIMENTS_FILE = Join-Path $TestbedRoot 'experiments.json'
            TESTBED_EDITOR_PORT = [string]$port
            TESTBED_DB_POOL_SIZE = $jdbcPoolSize
            TESTBED_HTTP_MAX_REQUESTS = $httpMaxRequests
            TESTBED_PG_URL = $pgUrl
            TESTBED_PG_BLOCKS_URL = $pgUrl
            TESTBED_PG_USER = 'bench'
            TESTBED_PG_BLOCKS_USER = 'bench'
            TESTBED_PG_PASSWORD = ''
            TESTBED_PG_BLOCKS_PASSWORD = ''
            TESTBED_DOLT_URL = "jdbc:mysql://127.0.0.1:$doltPort/?sslMode=DISABLED&connectTimeout=5000&connectionTimeZone=UTC"
            TESTBED_DOLT_USER = 'root'
            TESTBED_DOLT_PASSWORD = ''
            TESTBED_DOLT_DATABASE = $database
            TESTBED_DOLT_BLOCKS_DATABASE = $database
            TESTBED_PG_BLOCK_BYTES = '1024'
            TESTBED_DOLT_BLOCK_BYTES = '1024'
        }
        $server = $null
        try {
            $launch = @{
                FilePath = $java
                ArgumentList = $arguments
                Environment = $environment
                WindowStyle = 'Hidden'
                WorkingDirectory = $TestbedRoot
                RedirectStandardOutput = Join-Path $homePath 'server.out.log'
                RedirectStandardError = $stderr
                PassThru = $true
            }
            $server = Start-Process @launch
            $ready = $false
            $deadline = (Get-Date).AddSeconds(50)
            do {
                if ($server.HasExited) { throw 'The editor exited during startup.' }
                $socket = Get-NetTCPConnection -LocalAddress '127.0.0.1' -LocalPort $port -State Listen -ErrorAction SilentlyContinue
                if ($socket.OwningProcess -eq $server.Id) {
                    try { $ready = (Invoke-RestMethod "$origin/api/health" -TimeoutSec 2).status -eq 'ready' }
                    catch { $ready = $false }
                }
                if (!$ready) { Start-Sleep -Milliseconds 400 }
            } until ($ready -or (Get-Date) -ge $deadline)
            if (!$ready) { throw 'The editor did not become ready on its isolated port.' }
            & node (Join-Path $PSScriptRoot 'concurrency-workload.mjs') $origin $profile (Join-Path $folder "$profile.jsonl") $Seconds
            if ($LASTEXITCODE -ne 0) { throw 'The workload or post-run verification failed.' }
        } catch {
            $failures.Add("$profile $($_.Exception.Message)")
            Write-Warning $failures[-1]
            if (Test-Path -LiteralPath $stderr) { Get-Content -LiteralPath $stderr -Tail 8 }
        } finally {
            if ($server -and !$server.HasExited) {
                Stop-Process -InputObject $server
                if (!$server.WaitForExit(6000)) { throw "The isolated $profile editor did not stop." }
            }
        }
    }
} finally {
    if (Test-Path -LiteralPath $metadata) { & "$PSScriptRoot/stop-engines.ps1" -Directory $folder }
}
"Results in $folder"
if ($failures.Count) { throw ($failures -join [Environment]::NewLine) }

param(
    [string]$Directory = 'build/benchmark',
    [ValidateSet('history', 'scale', 'recheck', 'provision', 'catalog', 'gigabyte')][string]$Mode = 'history',
    [int]$Depth = 2000,
    [string]$Trial = 'main',
    [string[]]$Profiles = @('postgres', 'dolt-blocks', 'postgres-blocks', 'dolt'),
    [string]$ServerJar,
    [int]$DataMiB = 1024,
    [int]$Topics = 48,
    [int]$EditsPerTopic = 12,
    [int]$HeapMiB = 5120
)

. "$PSScriptRoot/../scripts/environment.ps1"
if ($Trial -notmatch '^[a-z0-9]{1,8}$') { throw 'Use a short lowercase trial name.' }
$folder = (Resolve-Path -LiteralPath $Directory).Path
$engines = Get-Content -LiteralPath (Join-Path $folder 'engines.json') -Raw | ConvertFrom-Json
$env:BENCH_POSTGRES_PORT = [string]$engines.postgresPort
$env:BENCH_DOLT_PORT = [string]$engines.doltPort
$env:BENCH_DOLT_DATA = $engines.doltData
$mps = Get-TestbedMps
$jar = if ($ServerJar) { (Resolve-Path -LiteralPath $ServerJar).Path } else { Join-Path $TestbedBuild 'distributions/persistence-testbed-server.jar' }
if ($Mode -eq 'gigabyte') {
    if (!$PSBoundParameters.ContainsKey('Profiles')) { $Profiles = @('dolt-blocks', 'postgres-blocks') }
    $machine = Get-CimInstance Win32_ComputerSystem
    $processor = Get-CimInstance Win32_Processor | Select-Object -First 1
    $system = Get-CimInstance Win32_OperatingSystem
    $jvm = Get-Content -LiteralPath (Join-Path $mps 'jbr/release') |
        Where-Object { $_ -like 'JAVA_VERSION=*' } | Select-Object -First 1
    [ordered]@{
        cpu = $processor.Name
        cores = [int]$processor.NumberOfCores
        os = $system.Caption
        osVersion = $system.Version
        memoryGiB = [Math]::Round($machine.TotalPhysicalMemory / 1GB, 1)
        jvm = $jvm.Split('=')[1].Trim('"')
        serverSha256 = (Get-FileHash -LiteralPath $jar).Hash.ToLowerInvariant()
    } | ConvertTo-Json | Set-Content -LiteralPath (Join-Path $folder 'host.json')
}
$classes = (New-Item -ItemType Directory -Path (Join-Path $folder "classes-$PID") -Force).FullName
$classpath = @($classes, $jar, (Get-TestbedJdbc), (Get-TestbedDoltJdbc), (Get-TestbedServerClasspath $mps)) -join [IO.Path]::PathSeparator
& (Join-Path $mps 'jbr/bin/javac.exe') --release 21 -encoding UTF-8 -cp $classpath -d $classes (Join-Path $TestbedRoot 'tests/BlockFixtures.java') (Join-Path $PSScriptRoot 'PersistenceBenchmark.java') (Join-Path $PSScriptRoot 'LargeBlocksBenchmark.java')
if ($LASTEXITCODE -ne 0) { throw 'Could not compile the benchmark.' }
foreach ($profile in $Profiles) {
    $layout = if ($Mode -eq 'recheck') { 'history' } else { $Mode }
    $database = "mpsbench_${layout}_${Trial}_$($profile.Replace('-', '_'))"
    $output = Join-Path $folder "$Mode-$Trial-$profile.jsonl"
    if (Test-Path -LiteralPath $output) { throw "Use another trial name before rerunning $output." }
    "Benchmarking $profile $Mode trial $Trial in $database"
    $arguments = @($profile, $database, $Mode, $output, "$Depth")
    $heap = 2048
    if ($Mode -eq 'gigabyte') {
        $arguments += @("$DataMiB", "$Topics", "$EditsPerTopic")
        $heap = $HeapMiB
    }
    & (Join-Path $mps 'jbr/bin/java.exe') -ea -Xms256m "-Xmx$($heap)m" -cp $classpath testbed.server.PersistenceBenchmark @arguments
    if ($LASTEXITCODE -ne 0) { throw "The $profile benchmark failed." }
}

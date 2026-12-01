param(
    [ValidateSet('both', 'editor', 'inspector', 'probe')][string]$Mode = 'both',
    [string]$Experiment = 'postgres'
)

. "$PSScriptRoot/environment.ps1"
$mps = Get-TestbedMps
$java = Join-Path $mps 'jbr/bin/java.exe'
$jarPath = Join-Path $TestbedBuild 'distributions/persistence-testbed-server.jar'
if (-not (Test-Path -LiteralPath $jarPath)) { & "$PSScriptRoot/build.ps1" -ServerOnly }
$headlessHome = Join-Path $TestbedBuild "runs/$PID-$Mode"
$headlessLog = Join-Path $headlessHome 'log'
[void](New-Item -ItemType Directory -Force -Path $headlessLog)
$runtimeJar = Join-Path $headlessHome 'persistence-testbed-server.jar'
Copy-Item -LiteralPath $jarPath -Destination $runtimeJar
$env:TESTBED_EXPERIMENT = $Experiment
if (-not $env:TESTBED_EXPERIMENTS_FILE) { $env:TESTBED_EXPERIMENTS_FILE = Join-Path $TestbedRoot 'experiments.json' }
$profiles = Get-Content -LiteralPath $env:TESTBED_EXPERIMENTS_FILE -Raw | ConvertFrom-Json
$profile = $profiles | Where-Object id -eq $Experiment
if (-not $profile) { throw "Unknown experiment $Experiment." }
$jdbc = if ($profile.backend -eq 'dolt') { Get-TestbedDoltJdbc } else { Get-TestbedJdbc }
$classpath = @($runtimeJar, $jdbc, (Get-TestbedServerClasspath $mps)) -join [IO.Path]::PathSeparator
& $java '-ea' '-Djava.awt.headless=true' "-Didea.home.path=$mps" "-Didea.system.path=$headlessHome" "-Didea.log.path=$headlessLog" -cp $classpath testbed.server.Main $Mode
exit $LASTEXITCODE

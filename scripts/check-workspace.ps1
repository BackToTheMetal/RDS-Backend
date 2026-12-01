. "$PSScriptRoot/environment.ps1"

if (-not $env:TESTBED_PG_URL -or -not $env:TESTBED_PG_USER) { throw 'Set TESTBED_PG_URL and TESTBED_PG_USER for an empty disposable PostgreSQL database.' }
$mps = Get-TestbedMps
$sample = $env:AGREEMENT_HOME
if (-not $sample) { $sample = Join-Path $TestbedBuild 'samples/agreement' }
$jar = Join-Path $TestbedBuild 'distributions/persistence-testbed-server.jar'
if (-not (Test-Path -LiteralPath $jar)) { & "$PSScriptRoot/build.ps1" -ServerOnly }
$classes = (New-Item -ItemType Directory -Path (Join-Path $TestbedBuild "workspace-check/$PID/classes") -Force).FullName
$run = Split-Path -Parent $classes
$classpath = @($classes, $jar, (Get-TestbedJdbc), (Get-TestbedServerClasspath $mps)) -join [IO.Path]::PathSeparator
& (Join-Path $mps 'jbr/bin/javac.exe') --release 21 -encoding UTF-8 -cp $classpath -d $classes (Join-Path $TestbedRoot 'tests/WorkspaceIsolation.java')
if ($LASTEXITCODE -ne 0) { throw 'Could not compile the workspace isolation check.' }
& (Join-Path $mps 'jbr/bin/java.exe') '-ea' '-Djava.awt.headless=true' "-Didea.home.path=$mps" "-Didea.system.path=$run" "-Didea.log.path=$run" -cp $classpath testbed.server.WorkspaceIsolation $sample
exit $LASTEXITCODE

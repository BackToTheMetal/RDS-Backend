. "$PSScriptRoot/environment.ps1"
if (-not $env:TESTBED_PG_URL -or -not $env:TESTBED_PG_USER) { throw 'Set TESTBED_PG_URL and TESTBED_PG_USER for a disposable PostgreSQL database.' }
$mps = Get-TestbedMps
$serverJar = Join-Path $TestbedBuild 'distributions/persistence-testbed-server.jar'
if (-not (Test-Path -LiteralPath $serverJar)) { & "$PSScriptRoot/build.ps1" -ServerOnly }
$classes = Join-Path $TestbedBuild 'test-classes'
[void](New-Item -ItemType Directory -Force -Path $classes)
$classpath = @($classes, $serverJar, (Get-TestbedJdbc), (Get-TestbedServerClasspath $mps)) -join [IO.Path]::PathSeparator
& (Join-Path $mps 'jbr/bin/javac.exe') --release 21 -classpath $classpath -d $classes (Join-Path $TestbedRoot 'tests/RecordingBoundary.java')
if ($LASTEXITCODE -ne 0) { throw 'Could not compile the recording check.' }
& (Join-Path $mps 'jbr/bin/java.exe') -cp $classpath testbed.server.RecordingBoundary
exit $LASTEXITCODE

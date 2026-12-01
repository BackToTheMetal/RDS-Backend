. "$PSScriptRoot/environment.ps1"

$mps = Get-TestbedMps
$jar = Join-Path $TestbedBuild 'distributions/persistence-testbed-server.jar'
if (-not (Test-Path -LiteralPath $jar)) { & "$PSScriptRoot/build.ps1" -ServerOnly }
$driver = Get-TestbedDoltJdbc
$classes = Join-Path $TestbedBuild "dolt-blocks-check/$PID"
[void](New-Item -ItemType Directory -Path $classes -Force)
$classpath = @($classes, $jar, $driver, (Get-TestbedServerClasspath $mps)) -join [IO.Path]::PathSeparator
$sources = @('tests/BlockFixtures.java', 'tests/DoltBlocksCheck.java') | ForEach-Object { Join-Path $TestbedRoot $_ }
& (Join-Path $mps 'jbr/bin/javac.exe') --release 21 -encoding UTF-8 -cp $classpath -d $classes @sources
if ($LASTEXITCODE -ne 0) { throw 'Could not compile the Dolt Blocks check.' }
& (Join-Path $mps 'jbr/bin/java.exe') -ea -cp $classpath testbed.server.DoltBlocksCheck "mps_blocks_check_$PID"
exit $LASTEXITCODE

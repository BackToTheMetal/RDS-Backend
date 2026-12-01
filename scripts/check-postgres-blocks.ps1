. "$PSScriptRoot/environment.ps1"

if (-not $env:TESTBED_PG_BLOCKS_TEST_URL -or -not $env:TESTBED_PG_USER) {
    throw 'Set TESTBED_PG_BLOCKS_TEST_URL and TESTBED_PG_USER for an empty PostgreSQL verification database.'
}
$mps = Get-TestbedMps
$jar = Join-Path $TestbedBuild 'distributions/persistence-testbed-server.jar'
if (-not (Test-Path -LiteralPath $jar)) { & "$PSScriptRoot/build.ps1" -ServerOnly }
$classes = Join-Path $TestbedBuild "postgres-blocks-check/$PID"
[void](New-Item -ItemType Directory -Force -Path $classes)
$classpath = @($classes, $jar, (Get-TestbedJdbc), (Get-TestbedServerClasspath $mps)) -join [IO.Path]::PathSeparator
$sources = @('tests/BlockFixtures.java', 'tests/PostgresBlocksCheck.java') | ForEach-Object { Join-Path $TestbedRoot $_ }
& (Join-Path $mps 'jbr/bin/javac.exe') --release 21 -encoding UTF-8 -cp $classpath -d $classes @sources
if ($LASTEXITCODE -ne 0) { throw 'Could not compile the PostgreSQL Blocks check.' }
& (Join-Path $mps 'jbr/bin/java.exe') -ea -cp $classpath testbed.server.PostgresBlocksCheck
exit $LASTEXITCODE

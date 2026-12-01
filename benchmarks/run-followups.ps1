param(
    [string]$Directory = 'build/benchmark-1k',
    [string]$BaselineServerJar
)

. "$PSScriptRoot/../scripts/environment.ps1"
$folder = (Resolve-Path -LiteralPath $Directory).Path
& node (Join-Path $PSScriptRoot 'audit.mjs') $folder primary
if ($LASTEXITCODE -ne 0) { throw 'Audit of the primary run failed.' }

$reverse = @('dolt', 'postgres-blocks', 'dolt-blocks', 'postgres')
& "$PSScriptRoot/run-store.ps1" -Directory $folder -Mode scale -Depth 120 -Trial main -Profiles $reverse
& "$PSScriptRoot/run-api.ps1" -Directory $folder -Roots 500 -Depth 160 -Profiles $reverse
& "$PSScriptRoot/run-store.ps1" -Directory $folder -Mode recheck -Depth 2000 -Trial main -Profiles $reverse

if ($BaselineServerJar) {
    $postgresProfiles = @('postgres', 'postgres-blocks')
    & "$PSScriptRoot/run-store.ps1" -Directory $folder -Mode catalog -Depth 32 -Trial before -Profiles $postgresProfiles -ServerJar $BaselineServerJar
    & "$PSScriptRoot/run-store.ps1" -Directory $folder -Mode catalog -Depth 32 -Trial current -Profiles $postgresProfiles
}

$engines = Get-Content -LiteralPath (Join-Path $folder 'engines.json') -Raw | ConvertFrom-Json
$classes = (New-Item -ItemType Directory -Path (Join-Path $folder "plans-$PID") -Force).FullName
$mps = Get-TestbedMps
$classpath = @($classes, (Join-Path $TestbedBuild 'distributions/persistence-testbed-server.jar'), (Get-TestbedJdbc), (Get-TestbedServerClasspath $mps)) -join [IO.Path]::PathSeparator
& (Join-Path $mps 'jbr/bin/javac.exe') --release 21 -encoding UTF-8 -cp $classpath -d $classes (Join-Path $PSScriptRoot 'PgHistoryPlan.java')
if ($LASTEXITCODE -ne 0) { throw 'The PostgreSQL plan probe did not compile.' }
& (Join-Path $mps 'jbr/bin/java.exe') -cp $classpath testbed.server.PgHistoryPlan "$($engines.postgresPort)" (Join-Path $folder 'pg-plans.jsonl') (Join-Path $folder 'pg-root-page-checkpoint.jsonl')
if ($LASTEXITCODE -ne 0) { throw 'The PostgreSQL plan probe failed.' }

& node (Join-Path $PSScriptRoot 'audit.mjs') $folder expanded
if ($LASTEXITCODE -ne 0) { throw 'Audit of the expanded results failed.' }

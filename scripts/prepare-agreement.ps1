param([string]$Source = $env:AGREEMENT_HOME)

. "$PSScriptRoot/environment.ps1"
$mps = Get-TestbedMps
if (-not $Source) { $Source = 'C:/Work/MPSSamples/agreement' }
$agreement = (Resolve-Path -LiteralPath $Source).Path
$formula = (Resolve-Path -LiteralPath (Join-Path $agreement '../formulaLanguage')).Path
if (-not (Test-Path -LiteralPath (Join-Path $agreement '.mps/modules.xml'))) { throw 'Select the Agreement sample project directory.' }

$staged = Join-Path $TestbedBuild 'samples'
[void](New-Item -ItemType Directory -Force -Path $staged)
$stagedAgreement = Join-Path $staged 'agreement'
$stagedFormula = Join-Path $staged 'formulaLanguage'
foreach ($sample in @(@{from = $agreement; to = $stagedAgreement}, @{from = $formula; to = $stagedFormula})) {
    if ($sample.from -eq $sample.to) { continue }
    [void](New-Item -ItemType Directory -Force -Path $sample.to)
    Get-ChildItem -LiteralPath $sample.from -Force | Where-Object { $_.Name -ne '.git' } |
        Copy-Item -Destination $sample.to -Recurse -Force
}

$antClasspath = @((Join-Path $mps 'lib/ant/lib/*'), (Get-TestbedClasspath $mps)) -join [IO.Path]::PathSeparator
$logDirectory = Join-Path $TestbedBuild 'agreement-make/log'
[void](New-Item -ItemType Directory -Force -Path $logDirectory)
& (Join-Path $mps 'jbr/bin/java.exe') -cp $antClasspath org.apache.tools.ant.Main -f "$PSScriptRoot/agreement.xml" `
    "-Dmps.home=$mps" "-Dagreement.project=$stagedAgreement" "-Dmake.log=$logDirectory"
if ($LASTEXITCODE -ne 0) { throw 'Agreement sample generation failed.' }
Write-Output "Set AGREEMENT_HOME to: $stagedAgreement"

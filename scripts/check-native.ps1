param([string]$Backend = 'http://127.0.0.1:8080', [switch]$Reload, [switch]$WatchBrowser)

. "$PSScriptRoot/environment.ps1"
$mps = Get-TestbedMps
$sample = $env:AGREEMENT_HOME
if (-not $sample) { $sample = Join-Path $TestbedBuild 'samples/agreement' }
if (-not (Test-Path -LiteralPath (Join-Path $sample '.mps/modules.xml'))) { throw 'Build a staged copy of the Agreement sample first.' }
$pluginClasses = Join-Path $TestbedBuild 'plugin-classes'
if (-not (Test-Path -LiteralPath (Join-Path $pluginClasses 'testbed/plugin/SyncSession.class'))) { & "$PSScriptRoot/build.ps1" }
$testHome = Join-Path $TestbedBuild "native-check/$PID"
$classes = Join-Path $testHome 'classes'
$logs = Join-Path $testHome 'log'
[void](New-Item -ItemType Directory -Force -Path $classes, $logs)
$plugins = @('mps-core', 'mps-rcp', 'mps-ide', 'mps-make', 'mps-repository', 'mps-testing', 'mps-junit5', 'mps-java', 'java') |
    ForEach-Object { Join-Path $mps "plugins/$_/lib/*" }
$classpath = (@($classes, $pluginClasses, (Get-TestbedClasspath $mps)) + $plugins) -join [IO.Path]::PathSeparator
& (Join-Path $mps 'jbr/bin/javac.exe') --release 21 -classpath $classpath -d $classes (Join-Path $TestbedRoot 'tests/NativeMpsCheck.java')
if ($LASTEXITCODE -ne 0) { throw 'Could not compile the native MPS check.' }
$product = Get-Content -LiteralPath (Join-Path $mps 'product-info.json') -Raw | ConvertFrom-Json
$platformOptions = ($product.launch | Where-Object os -eq 'Windows' | Select-Object -First 1).additionalJvmArguments |
    Where-Object { $_ -match '^--add-opens=|^-D(java.system.class.loader|intellij.platform.load.app.info.from.resources|jna.boot.library.path)=' } |
    ForEach-Object { $_.Replace('%IDE_HOME%', $mps) }
$javaOptions = @('-ea', '-Xmx2048m', '-Dmps.test.keep.system.dir=true', "-Didea.home.path=$mps", "-Didea.config.path=$testHome/config",
    "-Didea.system.path=$testHome/system", "-Didea.log.path=$logs", "-Didea.plugins.path=$testHome/plugins") + $platformOptions
$mode = if ($Reload) { 'reload' } elseif ($WatchBrowser) { 'watch-browser' } else { 'edits' }
$runLog = Join-Path $testHome 'native-check.log'
& (Join-Path $mps 'jbr/bin/java.exe') @javaOptions "-Dtestbed.native.mode=$mode" -cp $classpath testbed.plugin.NativeMpsCheck $sample $Backend 2>&1 |
    Tee-Object -FilePath $runLog | Where-Object { $_ -match '^(Opened Regular|Open MPS editor|Native rename|The browser rename|Published from the MPS plugin|Native MPS reopened)' }
$result = $LASTEXITCODE
if ($result -ne 0) { Get-Content -LiteralPath $runLog -Tail 45 }
Write-Output "IDE test log: $runLog"
exit $result

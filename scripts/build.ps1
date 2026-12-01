param([switch]$ServerOnly)

. "$PSScriptRoot/environment.ps1"
$mps = Get-TestbedMps
$sdkClasspath = Get-TestbedClasspath $mps
$javac = Join-Path $mps 'jbr/bin/javac.exe'
$serverClasses = Join-Path $TestbedBuild 'server-classes'
$pluginClasses = Join-Path $TestbedBuild 'plugin-classes'
$distribution = Join-Path $TestbedBuild 'distributions'
[void](New-Item -ItemType Directory -Force -Path $serverClasses, $pluginClasses, $distribution)

function Compile-Testbed([string]$OutputPath, [string]$Classpath, [string[]]$SourcePaths) {
    $buildDirectory = (Resolve-Path -LiteralPath $TestbedBuild).Path + [IO.Path]::DirectorySeparatorChar
    $classDirectory = (Resolve-Path -LiteralPath $OutputPath).Path
    if (!$classDirectory.StartsWith($buildDirectory, [StringComparison]::OrdinalIgnoreCase)) { throw 'Class output must be inside the build directory.' }
    Get-ChildItem -LiteralPath $classDirectory -Filter '*.class' -Recurse -File | ForEach-Object {
        Remove-Item -LiteralPath $_.FullName
    }
    $sources = Get-ChildItem -LiteralPath $SourcePaths -Filter '*.java' -Recurse -File | ForEach-Object FullName
    # Quoted argument-file entries keep the command usable from a checkout with spaces.
    $argumentFile = "$OutputPath.sources"
    $sources | ForEach-Object { '"' + $_.Replace('\', '/') + '"' } | Set-Content -LiteralPath $argumentFile -Encoding utf8
    & $javac --release 21 -encoding UTF-8 -classpath $Classpath -d $OutputPath "@$argumentFile"
    if ($LASTEXITCODE -ne 0) { throw 'Java compilation failed.' }
}

function Pack-TestbedJar([string]$OutputPath, [System.Collections.IDictionary]$Roots) {
    $staging = "$OutputPath.$PID.tmp"
    $archive = [IO.Compression.ZipFile]::Open($staging, [IO.Compression.ZipArchiveMode]::Create)
    try {
        $manifest = $archive.CreateEntry('META-INF/MANIFEST.MF').Open()
        try {
            $manifestText = [Text.Encoding]::ASCII.GetBytes("Manifest-Version: 1.0`r`n`r`n")
            $manifest.Write($manifestText, 0, $manifestText.Length)
        } finally { $manifest.Dispose() }
        foreach ($root in $Roots.GetEnumerator()) {
            $source = $root.Value
            foreach ($file in (Get-ChildItem -LiteralPath $source -Recurse -File)) {
                $relative = [IO.Path]::GetRelativePath($source, $file.FullName).Replace('\', '/')
                [void][IO.Compression.ZipFileExtensions]::CreateEntryFromFile($archive, $file.FullName, ($root.Key + $relative))
            }
        }
    } finally { $archive.Dispose() }
    Move-Item -LiteralPath $staging -Destination $OutputPath -Force
}

$shared = Join-Path $TestbedRoot 'shared/src'
$server = Join-Path $TestbedRoot 'server/src'
$jdbc = Get-TestbedJdbc
Compile-Testbed $serverClasses (@((Get-TestbedServerClasspath $mps), $jdbc) -join [IO.Path]::PathSeparator) @($shared, $server)
$serverJar = Join-Path $distribution 'persistence-testbed-server.jar'
Pack-TestbedJar $serverJar ([ordered]@{ '' = $serverClasses; 'migrations/' = (Join-Path $TestbedRoot 'server/resources/migrations'); 'web/' = (Join-Path $TestbedRoot 'web') })
Write-Output $serverJar

if (-not $ServerOnly) {
    $plugin = Join-Path $TestbedRoot 'plugin/src'
    Compile-Testbed $pluginClasses $sdkClasspath @($shared, $plugin)
    $pluginDirectory = Join-Path $TestbedBuild 'PersistenceTestbed'
    $pluginLib = Join-Path $pluginDirectory 'lib'
    [void](New-Item -ItemType Directory -Force -Path $pluginLib)
    Pack-TestbedJar (Join-Path $pluginLib 'persistence-testbed-mps.jar') ([ordered]@{ '' = $pluginClasses; 'META-INF/' = (Join-Path $TestbedRoot 'plugin/resources/META-INF') })
    $pluginZip = Join-Path $distribution 'persistence-testbed-mps.zip'
    Compress-Archive -LiteralPath $pluginDirectory -DestinationPath $pluginZip -Force
    Write-Output $pluginZip
}

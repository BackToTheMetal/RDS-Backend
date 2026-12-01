$ErrorActionPreference = 'Stop'
$TestbedRoot = Split-Path -Parent $PSScriptRoot
$PinnedMpsVersion = '2026.1.2'
$TestbedBuild = Join-Path $TestbedRoot 'build'

function Get-TestbedMps {
    $installation = $env:MPS_HOME
    if (-not $installation) {
        $installation = Join-Path $env:ProgramFiles "JetBrains/MPS $PinnedMpsVersion"
    }
    $product = Get-Content -LiteralPath (Join-Path $installation 'product-info.json') -Raw | ConvertFrom-Json
    if ($product.version -ne $PinnedMpsVersion -or $product.buildNumber -ne '261.27258.1085') {
        throw "Set MPS_HOME to JetBrains MPS $PinnedMpsVersion (build 261.27258.1085)."
    }
    return (Resolve-Path -LiteralPath $installation).Path
}

function Get-TestbedClasspath([string]$Installation) {
    return @((Join-Path $Installation 'lib/*'), (Join-Path $Installation 'lib/mpsant/*')) -join [IO.Path]::PathSeparator
}

function Get-TestbedLibrary([string]$Group, [string]$Artifact, [string]$Version, [string]$Override) {
    if ($Override) { return (Resolve-Path -LiteralPath $Override).Path }
    $jarName = "$Artifact-$Version.jar"
    $library = Join-Path $TestbedBuild 'dependencies'
    $download = Join-Path $library $jarName
    if (Test-Path -LiteralPath $download) { return $download }
    $cacheHome = $env:GRADLE_USER_HOME
    if (-not $cacheHome) { $cacheHome = Join-Path $env:USERPROFILE '.gradle' }
    $cache = Join-Path $cacheHome "caches/modules-2/files-2.1/$Group/$Artifact/$Version"
    $cached = Get-ChildItem -LiteralPath $cache -Filter $jarName -Recurse -File -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($cached) { return $cached.FullName }
    [void](New-Item -ItemType Directory -Force -Path $library)
    $groupPath = $Group.Replace('.', '/')
    $staging = "$download.$PID.part"
    try {
        Invoke-WebRequest -Uri "https://repo.maven.apache.org/maven2/$groupPath/$Artifact/$Version/$jarName" -OutFile $staging
        try {
            [IO.File]::Move($staging, $download)
        } catch [IO.IOException] {
            if (-not (Test-Path -LiteralPath $download)) { throw }
        }
    } finally {
        if (Test-Path -LiteralPath $staging) { Remove-Item -LiteralPath $staging }
    }
    return $download
}

function Get-TestbedJdbc {
    Get-TestbedLibrary org.postgresql postgresql 42.7.13 $env:TESTBED_JDBC_JAR
}

function Get-TestbedDoltJdbc {
    Get-TestbedLibrary com.mysql mysql-connector-j 9.7.0 $env:TESTBED_DOLT_JDBC_JAR
}

function Get-TestbedServerClasspath([string]$Installation) {
    $pool = Get-TestbedLibrary com.zaxxer HikariCP 7.1.0 $env:TESTBED_HIKARICP_JAR
    $logging = Get-TestbedLibrary org.slf4j slf4j-api 2.0.17 $env:TESTBED_SLF4J_JAR
    return @((Get-TestbedClasspath $Installation), $pool, $logging) -join [IO.Path]::PathSeparator
}

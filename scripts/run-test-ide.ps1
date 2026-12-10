<#
.SYNOPSIS
Cleans Rust artifacts, builds CrossBreeze from source, and launches its sandbox WebStorm instance.
.PARAMETER ProjectPath
Optional project directory to open in the test IDE.
.PARAMETER JavaHome
Java 25 installation to use. Defaults to a cached WebStorm JetBrains runtime,
then JAVA_HOME or java on PATH.
.PARAMETER Release
Build optimized native executables instead of the default debug executables.
.PARAMETER PrepareOnly
Build and prepare the IDE sandbox without launching the IDE.
#>
[CmdletBinding()]
param(
    [string]$ProjectPath,
    [string]$JavaHome,
    [switch]$Release,
    [switch]$PrepareOnly
)

$ErrorActionPreference = 'Stop'
$repository = Split-Path -Parent $PSScriptRoot
$originalJavaHome = $env:JAVA_HOME
$originalGradleHome = $env:GRADLE_USER_HOME

try {
    if (-not $env:GRADLE_USER_HOME) {
        $env:GRADLE_USER_HOME = Join-Path $repository '.gradle-user'
    }

    if ($ProjectPath) {
        if (-not (Test-Path -LiteralPath $ProjectPath -PathType Container)) {
            throw "Project directory does not exist: $ProjectPath"
        }
        $ProjectPath = (Resolve-Path -LiteralPath $ProjectPath).Path
    }

    if (-not $JavaHome) {
        # Prefer the IDE runtime: some JDK distributions fail IntelliJ's code
        # instrumentation. Do not depend on a particular Gradle cache hash.
        $cache = Join-Path $env:GRADLE_USER_HOME 'caches'
        if (Test-Path -LiteralPath $cache) {
            $products = Get-ChildItem -LiteralPath $cache -Filter 'product-info.json' -File -Recurse
            foreach ($product in ($products | Sort-Object LastWriteTime -Descending)) {
                $info = Get-Content -LiteralPath $product.FullName -Raw | ConvertFrom-Json
                $runtime = Join-Path $product.DirectoryName 'jbr'
                if ($info.productCode -eq 'WS' -and $info.version -eq '2026.3' -and
                    (Test-Path -LiteralPath (Join-Path $runtime 'bin/java.exe'))) {
                    $JavaHome = $runtime
                    break
                }
            }
        }
    }
    if (-not $JavaHome) { $JavaHome = $originalJavaHome }
    if (-not $JavaHome) {
        $java = Get-Command java.exe -ErrorAction SilentlyContinue
        if ($java) { $JavaHome = Split-Path -Parent (Split-Path -Parent $java.Source) }
    }
    if (-not $JavaHome -or -not (Test-Path -LiteralPath (Join-Path $JavaHome 'bin/java.exe'))) {
        throw 'Java 25 is required. Set JAVA_HOME or pass -JavaHome <installation directory>.'
    }
    $env:JAVA_HOME = (Resolve-Path -LiteralPath $JavaHome).Path

    $task = if ($PrepareOnly) { 'prepareSandbox_runIde' } else { 'runIde' }
    $gradleArguments = @(
        $task
        "-Pcrossbreeze.nativeDebug=$((-not $Release.IsPresent).ToString().ToLowerInvariant())"
        '-Pcrossbreeze.prebuiltNative=false'
        '-Porg.gradle.java.installations.auto-detect=false'
        "-Porg.gradle.java.installations.paths=$env:JAVA_HOME"
    )
    if ($ProjectPath -and -not $PrepareOnly) {
        $gradleArguments += "--args=`"$ProjectPath`""
    }

    Write-Host "Using Java: $env:JAVA_HOME"
    Write-Host 'Building CrossBreeze and staging the plugin with its native server...'
    Push-Location -LiteralPath $repository
    try {
        Write-Host 'Cleaning Rust build artifacts...'
        $cargo = if ($env:CARGO) { $env:CARGO } else { 'cargo' }
        & $cargo clean
        if ($LASTEXITCODE -ne 0) {
            throw "Cargo clean failed with exit code $LASTEXITCODE."
        }

        & (Join-Path $repository 'gradlew.bat') @gradleArguments
        if ($LASTEXITCODE -ne 0) {
            throw "Gradle failed with exit code $LASTEXITCODE."
        }
    } finally {
        Pop-Location
    }
} finally {
    $env:JAVA_HOME = $originalJavaHome
    $env:GRADLE_USER_HOME = $originalGradleHome
}

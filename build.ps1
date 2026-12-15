param(
    [Parameter(Mandatory = $true)]
    [Alias('v')]
    [string]$Version,

    [Alias('c')]
    [string]$Configuration = 'Release',

    [switch]$Release
)

$ErrorActionPreference = 'Stop'

# Windows PowerShell may treat `--release` as a positional argument for
# Configuration, while newer PowerShell versions may leave it unbound. Accept
# both cases for a short CLI:
#   .\build.ps1 -v 1.6.4 --release
#   .\build.ps1 -v 1.6.4 -Release
$doubleDashReleaseBound = $Configuration -eq '--release'
if ($doubleDashReleaseBound) {
    $Configuration = 'Release'
}

$remainingArguments = @($args)
$unsupportedArguments = @($remainingArguments | Where-Object { $_ -and $_ -ne '--release' })
if ($unsupportedArguments.Count -gt 0) {
    throw "unsupported argument(s): $($unsupportedArguments -join ', ')"
}
if ($remainingArguments -contains '--release') {
    $Release = $true
}
if ($Release) {
    if ($PSBoundParameters.ContainsKey('Configuration') -and $Configuration -ne 'Release') {
        throw "-Release/--release cannot be combined with -Configuration $Configuration"
    }
    $Configuration = 'Release'
}
if ($Configuration -notin @('Debug', 'Release')) {
    throw "configuration must be Debug or Release"
}

if ($Version -notmatch '^\d+\.\d+\.\d+$') {
    throw "version must be in semver format like 1.2.3"
}

# ANDROID_HOME 回退仅在有 LOCALAPPDATA 的 Windows 生效；Linux/macOS（含 CI）
# 必须预先设置 ANDROID_HOME
if (-not $env:ANDROID_HOME -and $env:LOCALAPPDATA) { $env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk" }
$pathSeparator = [IO.Path]::PathSeparator
$env:Path += "$pathSeparator$($env:ANDROID_HOME)/platform-tools$pathSeparator$($env:ANDROID_HOME)/cmdline-tools/latest/bin"

$projectRoot = $PSScriptRoot
$gitCommitOutput = & git -C $projectRoot rev-parse --short=6 HEAD
if ($LASTEXITCODE -ne 0) {
    throw "failed to resolve the current git commit id"
}
$gitCommit = $gitCommitOutput.Trim()
if ($gitCommit -notmatch '^[0-9a-f]{6}$') {
    throw "failed to resolve the current git commit id"
}
$buildVersion = "$Version-$gitCommit"

if (-not $env:ANDROID_HOME) {
    throw "ANDROID_HOME must be set to the Android SDK directory"
}
if (-not (Test-Path -LiteralPath $env:ANDROID_HOME -PathType Container)) {
    throw "ANDROID_HOME does not exist: $env:ANDROID_HOME"
}

Write-Host "Building Android client version $buildVersion ($Configuration)"

Push-Location (Join-Path $projectRoot 'mobile')
try {
    & flutter pub get
    if ($LASTEXITCODE -ne 0) { throw 'Flutter dependency resolution failed' }
    Push-Location android
    try {
        # Gradle preBuild 按宿主系统选择原生构建脚本。
        $isWindowsHost = $IsWindows -or $env:OS -eq 'Windows_NT'
        $gradleWrapper = if ($isWindowsHost) { '.\gradlew.bat' } else { './gradlew' }
        & $gradleWrapper "assemble$Configuration" --no-daemon "-Pp2premoteClientVersion=$buildVersion" "-Ptarget-platform=android-arm64,android-x64"
        if ($LASTEXITCODE -ne 0) {
            throw "Gradle build failed with exit code $LASTEXITCODE"
        }
    } finally { Pop-Location }

    $configurationDirectory = $Configuration.ToLowerInvariant()
    $apkDirectory = Join-Path $projectRoot "mobile/build/app/outputs/apk/$configurationDirectory"
    $sourceApkName = switch ($Configuration) {
        'Debug' { 'app-debug.apk' }
        'Release' { 'app-release.apk' }
    }
    $sourceApk = Join-Path $apkDirectory $sourceApkName
    $artifactsDirectory = Join-Path $projectRoot "artifacts"
    $versionedApk = Join-Path $artifactsDirectory "p2pRemote-$buildVersion.apk"
    if (-not (Test-Path -LiteralPath $sourceApk)) {
        throw "$Configuration APK was not generated: $sourceApk"
    }
    New-Item -ItemType Directory -Path $artifactsDirectory -Force | Out-Null
    Move-Item -LiteralPath $sourceApk -Destination $versionedApk -Force
    Write-Host "Generated APK: $versionedApk"
}
finally {
    Pop-Location
}

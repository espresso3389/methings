<#
.SYNOPSIS
    Builds (optional) and publishes the me.things v2 APK to the Cloudflare Worker release server.

.EXAMPLE
    $env:METHINGS_UPDATE_URL = "https://methings-v2-updates.<subdomain>.workers.dev"
    $env:METHINGS_PUBLISH_TOKEN = "<your-secret-token>"
    .\scripts\publish_release.ps1 -Build -Notes "Add M5Stack REPL and Setup UI"
#>
param(
    [string]$WorkerUrl = $env:METHINGS_UPDATE_URL,
    [string]$Token = $env:METHINGS_PUBLISH_TOKEN,
    [int]$VersionCode = 0,
    [string]$VersionName = "",
    [string]$Notes = "",
    [string]$ApkPath = "",
    [switch]$Build
)

$ErrorActionPreference = "Stop"
$RepoRoot = Split-Path -Parent $PSScriptRoot
$GradleFile = Join-Path $RepoRoot "android\app\build.gradle.kts"

if (-not $WorkerUrl) { throw "Specify -WorkerUrl or set `$env:METHINGS_UPDATE_URL" }
if (-not $Token) { throw "Specify -Token or set `$env:METHINGS_PUBLISH_TOKEN" }

# Auto-read versionCode / versionName from build.gradle.kts if not passed
$gradleText = Get-Content -Raw $GradleFile
if ($VersionCode -le 0) {
    if ($gradleText -match 'versionCode\s*=\s*(\d+)') {
        $VersionCode = [int]$Matches[1]
    } else {
        throw "Could not parse versionCode from $GradleFile"
    }
}
if (-not $VersionName) {
    if ($gradleText -match 'versionName\s*=\s*"([^"]+)"') {
        $VersionName = $Matches[1]
    } else {
        throw "Could not parse versionName from $GradleFile"
    }
}

if ($Build) {
    Write-Host "[1/2] Building debug APK..." -ForegroundColor Cyan
    Push-Location (Join-Path $RepoRoot "android")
    try {
        & .\gradlew.bat assembleDebug --no-daemon
        if ($LASTEXITCODE -ne 0) { throw "Gradle build failed" }
    } finally {
        Pop-Location
    }
}

if (-not $ApkPath) {
    $ApkPath = Join-Path $RepoRoot "android\app\build\outputs\apk\debug\app-debug.apk"
}
if (-not (Test-Path $ApkPath)) {
    throw "APK not found at $ApkPath. Run with -Build or specify -ApkPath."
}

$base = $WorkerUrl.TrimEnd('/')
$qs = "versionCode=$VersionCode&versionName=$([Uri]::EscapeDataString($VersionName))"
if ($Notes) {
    $qs += "&notes=$([Uri]::EscapeDataString($Notes))"
}
$publishUrl = "$base/admin/publish?$qs"

Write-Host "[2/2] Uploading $ApkPath (v$VersionName / code $VersionCode) to $base ..." -ForegroundColor Cyan
$bytes = [System.IO.File]::ReadAllBytes($ApkPath)
$resp = Invoke-RestMethod `
    -Method Put `
    -Uri $publishUrl `
    -Headers @{ Authorization = "Bearer $Token" } `
    -ContentType "application/vnd.android.package-archive" `
    -Body $bytes

Write-Host "`nPublished successfully!" -ForegroundColor Green
$resp.manifest | ConvertTo-Json -Depth 4

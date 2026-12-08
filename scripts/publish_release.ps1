<#
.SYNOPSIS
    Builds (optional) and publishes the me.things v2 APK to the Cloudflare Worker release server
    using 10 MiB chunks (compatible with Cloudflare Workers KV).

.EXAMPLE
    .\scripts\publish_release.ps1 -Build -Notes "Initial v2 release"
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
$LocalEnvFile = Join-Path $RepoRoot ".local_config\update_publish.env"

# Auto-load .local_config/update_publish.env if present
if (Test-Path $LocalEnvFile) {
    foreach ($line in Get-Content $LocalEnvFile) {
        $t = $line.Trim()
        if (-not $t -or $t.StartsWith("#") -or -not $t.Contains("=")) { continue }
        $k, $v = $t.Split("=", 2)
        $k = $k.Trim()
        $v = $v.Trim().Trim('"')
        if ($k -eq "METHINGS_UPDATE_URL" -and -not $WorkerUrl) { $WorkerUrl = $v }
        if ($k -eq "METHINGS_PUBLISH_TOKEN" -and -not $Token) { $Token = $v }
    }
}

if (-not $WorkerUrl) { throw "Specify -WorkerUrl or set METHINGS_UPDATE_URL" }
if (-not $Token) { throw "Specify -Token or set METHINGS_PUBLISH_TOKEN" }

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
    Write-Host "[1/3] Building debug APK..." -ForegroundColor Cyan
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

$safeName = "methings-v2-$($VersionName -replace '[^a-zA-Z0-9._-]', '_').apk"
$sha256 = (Get-FileHash -Algorithm SHA256 -Path $ApkPath).Hash.ToLowerInvariant()
$allBytes = [System.IO.File]::ReadAllBytes($ApkPath)
$totalSize = $allBytes.Length
$chunkSize = 10 * 1024 * 1024 # 10 MiB per KV value
$chunkCount = [int][Math]::Ceiling($totalSize / [double]$chunkSize)
$base = $WorkerUrl.TrimEnd('/')
$headers = @{ Authorization = "Bearer $Token" }

Write-Host "[2/3] Uploading $safeName ($([Math]::Round($totalSize / 1MB, 2)) MB in $chunkCount chunks)..." -ForegroundColor Cyan
for ($i = 0; $i -lt $chunkCount; $i++) {
    $offset = $i * $chunkSize
    $len = [Math]::Min($chunkSize, $totalSize - $offset)
    $slice = New-Object byte[] $len
    [Array]::Copy($allBytes, $offset, $slice, 0, $len)
    $chunkUrl = "$base/admin/publish-chunk?filename=$([Uri]::EscapeDataString($safeName))&index=$i"
    Write-Host "  chunk $($i + 1)/$chunkCount ($len bytes)..."
    Invoke-RestMethod -Method Put -Uri $chunkUrl -Headers $headers -ContentType "application/octet-stream" -Body $slice | Out-Null
}

Write-Host "[3/3] Committing manifest for v$VersionName (code $VersionCode)..." -ForegroundColor Cyan
$payload = @{
    versionCode = $VersionCode
    versionName = $VersionName
    filename    = $safeName
    sha256      = $sha256
    sizeBytes   = $totalSize
    chunkCount  = $chunkCount
    notes       = $Notes
} | ConvertTo-Json -Compress

$resp = Invoke-RestMethod `
    -Method Post `
    -Uri "$base/admin/publish-commit" `
    -Headers $headers `
    -ContentType "application/json; charset=utf-8" `
    -Body ([System.Text.Encoding]::UTF8.GetBytes($payload))

Write-Host "`nPublished successfully!" -ForegroundColor Green
$resp.manifest | ConvertTo-Json -Depth 4

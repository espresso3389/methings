# Sign an unsigned release APK or independently check an existing signed APK.
[CmdletBinding(DefaultParameterSetName = 'Verify')]
param(
    [Parameter(Mandatory)][string]$ApkPath,
    [Parameter(Mandatory, ParameterSetName = 'Sign')][string]$SignedPath,
    [int]$VersionCode,
    [string]$VersionName,
    [switch]$PassThru
)

$ErrorActionPreference = 'Stop'
$pin = (Get-Content -LiteralPath "$PSScriptRoot/release_cert.sha256" -Raw).Trim()
if ($pin -cnotmatch '^[0-9a-f]{64}$') { throw 'Invalid release fingerprint.' }
$sdk = $env:ANDROID_HOME
if (!$sdk) { $sdk = $env:ANDROID_SDK_ROOT }
if (!$sdk -and $env:LOCALAPPDATA) { $sdk = Join-Path $env:LOCALAPPDATA 'Android/Sdk' }
if (!$sdk) { throw 'Set ANDROID_HOME to the Android SDK directory.' }
$tools = Join-Path $sdk 'build-tools/36.0.0'
$signer = Join-Path $tools 'apksigner'
$aapt = Join-Path $tools 'aapt'
if ($env:OS -eq 'Windows_NT') {
    $signer += '.bat'
    $aapt += '.exe'
}

function Test-ReleaseManifest([string]$File) {
    $info = & $aapt dump badging $File
    if ($LASTEXITCODE -or $info -match '^application-debuggable') { throw 'Invalid or debuggable APK.' }
    if ($info[0] -cnotmatch "^package: name='jp\.espresso3389\.methings\.v2' versionCode='(\d+)' versionName='([^']+)'") {
        throw 'Unexpected APK package.'
    }
    if (($VersionCode -and $VersionCode -ne [int]$Matches[1]) -or ($VersionName -and $VersionName -cne $Matches[2])) {
        throw 'APK version differs from the publication metadata.'
    }
    Write-Host $info[0]
    return [pscustomobject]@{ VersionCode = [int]$Matches[1]; VersionName = $Matches[2] }
}

$apk = (Resolve-Path -LiteralPath $ApkPath).Path
$metadata = Test-ReleaseManifest $apk
if ($SignedPath) {
    $vault = Join-Path $env:LOCALAPPDATA 'me.things/signing'
    $key = Join-Path $vault 'release.p12'
    $protected = Get-Content -LiteralPath "$vault/password.dpapi" -Raw | ConvertTo-SecureString
    $env:METHINGS_RELEASE_PASSWORD = [Net.NetworkCredential]::new('', $protected).Password
    try {
        & $signer sign --ks $key --ks-key-alias methings --ks-pass env:METHINGS_RELEASE_PASSWORD --v4-signing-enabled false --out $SignedPath $apk
        if ($LASTEXITCODE) { throw 'APK signing failed.' }
    } finally {
        Remove-Item Env:METHINGS_RELEASE_PASSWORD -ErrorAction SilentlyContinue
    }
    $apk = (Resolve-Path -LiteralPath $SignedPath).Path
    Add-Content -LiteralPath "$vault/audit.log" -Value "$([DateTime]::UtcNow.ToString('o')) Signed APK SHA256=$((Get-FileHash -LiteralPath $apk).Hash)"
    $metadata = Test-ReleaseManifest $apk
}

$verification = & $signer verify --print-certs $apk
if ($LASTEXITCODE) { throw 'APK signature verification failed.' }
$certs = @($verification -match '^Signer #\d+ certificate SHA-256 digest: ')
if ($certs.Count -ne 1 -or $certs[0] -ne "Signer #1 certificate SHA-256 digest: $pin") {
    throw 'APK signer differs from the alpha288 release certificate.'
}
Write-Host "Verified release signer SHA-256 $pin"
if ($PassThru) { $metadata }

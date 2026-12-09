<#
.SYNOPSIS
    One-command ADB bootstrap for me.things v2.
    Installs the APK (optionally building first) and grants Restricted Settings,
    Accessibility Service, Notification Listener, Battery Whitelist, and Notifications.

.EXAMPLE
    .\scripts\adb_setup.ps1
    .\scripts\adb_setup.ps1 -Build
    .\scripts\adb_setup.ps1 -Serial RZ8N123456A -SkipInstall
#>
param(
    [string]$Serial = "",
    [switch]$Build,
    [switch]$SkipInstall
)

$ErrorActionPreference = "Stop"

$Package = "jp.espresso3389.methings.v2"
$A11yComponent = "$Package/jp.espresso3389.methings.accessibility.AgentAccessibilityService"
$NotifComponent = "$Package/jp.espresso3389.methings.notification.AgentNotificationListener"
$RepoRoot = Split-Path -Parent $PSScriptRoot
$ApkPath = Join-Path $RepoRoot "android\app\build\outputs\apk\debug\app-debug.apk"

function Invoke-Adb {
    param([string[]]$AdbArgs)
    $cmdArgs = @()
    if ($Serial) { $cmdArgs += @("-s", $Serial) }
    $cmdArgs += $AdbArgs
    & adb @cmdArgs
}

if ($Build) {
    Write-Host "[1/7] Building debug APK..." -ForegroundColor Cyan
    Push-Location (Join-Path $RepoRoot "android")
    try {
        & .\gradlew.bat assembleDebug --no-daemon
        if ($LASTEXITCODE -ne 0) { throw "Gradle build failed" }
    } finally {
        Pop-Location
    }
}

Write-Host "[2/7] Checking connected ADB device..." -ForegroundColor Cyan
$devices = Invoke-Adb @("devices") | Select-String "\tdevice$"
if (-not $devices) {
    throw "No authorized ADB device found. Connect your phone with USB debugging enabled."
}

if (-not $SkipInstall) {
    if (-not (Test-Path $ApkPath)) {
        throw "APK not found at $ApkPath. Run with -Build first."
    }
    Write-Host "[3/7] Installing APK ($ApkPath)..." -ForegroundColor Cyan
    Invoke-Adb @("install", "-r", "-g", $ApkPath)
    if ($LASTEXITCODE -ne 0) { throw "adb install failed" }
}

Write-Host "[4/7] Allowing Restricted Settings & AppOps..." -ForegroundColor Cyan
Invoke-Adb @("shell", "appops", "set", $Package, "ACCESS_RESTRICTED_SETTINGS", "allow") | Out-Null
Invoke-Adb @("shell", "appops", "set", $Package, "SYSTEM_ALERT_WINDOW", "allow") | Out-Null
Invoke-Adb @("shell", "appops", "set", $Package, "REQUEST_INSTALL_PACKAGES", "allow") | Out-Null
Invoke-Adb @("shell", "pm", "grant", $Package, "android.permission.POST_NOTIFICATIONS") 2>$null | Out-Null
Invoke-Adb @("shell", "pm", "grant", $Package, "android.permission.CAMERA") 2>$null | Out-Null
Invoke-Adb @("shell", "pm", "grant", $Package, "android.permission.ACCESS_FINE_LOCATION") 2>$null | Out-Null
Invoke-Adb @("shell", "pm", "grant", $Package, "android.permission.ACCESS_COARSE_LOCATION") 2>$null | Out-Null

Write-Host "[5/7] Enabling Accessibility Service (preserving existing services)..." -ForegroundColor Cyan
$currentA11y = (Invoke-Adb @("shell", "settings", "get", "secure", "enabled_accessibility_services") | Out-String).Trim()
if ($currentA11y -eq "null" -or $currentA11y -eq "") {
    $newA11y = $A11yComponent
} elseif ($currentA11y -split ":" -contains $A11yComponent) {
    $newA11y = $currentA11y
} else {
    $newA11y = "$currentA11y`:$A11yComponent"
}
Invoke-Adb @("shell", "settings", "put", "secure", "enabled_accessibility_services", $newA11y)
Invoke-Adb @("shell", "settings", "put", "secure", "accessibility_enabled", "1")

Write-Host "[6/7] Enabling Notification Listener & Battery Optimization exemption..." -ForegroundColor Cyan
Invoke-Adb @("shell", "cmd", "notification", "allow_listener", $NotifComponent) | Out-Null
Invoke-Adb @("shell", "dumpsys", "deviceidle", "whitelist", "+$Package") | Out-Null

Write-Host "[7/7] Launching me.things v2..." -ForegroundColor Cyan
Invoke-Adb @("shell", "monkey", "-p", $Package, "-c", "android.intent.category.LAUNCHER", "1") | Out-Null

Write-Host "`nDone! All permissions & services for $Package are now active." -ForegroundColor Green

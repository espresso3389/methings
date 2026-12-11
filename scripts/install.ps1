<#
.SYNOPSIS
    me.things v2 — One-command full Android + Termux + Claude/Codex + MCP installer (Windows PowerShell)

.EXAMPLE
    irm https://methings.org/install.ps1 | iex
    $env:ADB_SERIAL="<device_serial>"; irm https://methings.org/install.ps1 | iex
    .\scripts\install.ps1 <device_serial>
    .\scripts\install.ps1 -Serial <device_serial>
#>
param(
    [Parameter(Position = 0)]
    [string]$Serial = $env:ADB_SERIAL,
    [string]$UpdateUrl = $(if ($env:METHINGS_UPDATE_URL) { $env:METHINGS_UPDATE_URL } else { "https://methings.org" }),
    [switch]$SkipMethingsInstall,
    [switch]$SkipCliBootstrap
)

$ErrorActionPreference = "Stop"

$Pkg = "jp.espresso3389.methings.v2"
$TermuxPkg = "com.termux"
$A11yComp = "$Pkg/jp.espresso3389.methings.accessibility.AgentAccessibilityService"
$NotifComp = "$Pkg/jp.espresso3389.methings.notification.AgentNotificationListener"
$TermuxFallbackUrl = "https://github.com/termux/termux-app/releases/download/v0.118.1/termux-app_v0.118.1+github-debug_arm64-v8a.apk"
$McpUrl = "http://127.0.0.1:33390/mcp"
$ProgressUrl = "http://127.0.0.1:33390/termux/progress"

# 1. Locate adb
$AdbBin = (Get-Command adb -ErrorAction SilentlyContinue | Select-Object -ExpandProperty Source -First 1)
if (-not $AdbBin) {
    $cand = Join-Path $env:LOCALAPPDATA "Android\Sdk\platform-tools\adb.exe"
    if (Test-Path $cand) { $AdbBin = $cand }
}
if (-not $AdbBin) {
    throw "adb.exe not found. Install Android Platform-Tools or Android Studio first."
}

if (-not $Serial) {
    $devices = @()
    foreach ($line in (& $AdbBin devices -l)) {
        if ($line -match '^(\S+)\s+device(?:\s+(.*))?$') {
            $id = $Matches[1].Trim()
            $meta = if ($Matches[2]) { $Matches[2].Trim() } else { "" }
            $model = if ($meta -match 'model:(\S+)') { $Matches[1] } else { "" }
            $devices += [PSCustomObject]@{ Serial = $id; Model = $model }
        }
    }
    if ($devices.Count -eq 1) {
        $Serial = $devices[0].Serial
    } elseif ($devices.Count -gt 1) {
        Write-Host ""
        Write-Host "Multiple ADB devices detected:" -ForegroundColor Yellow
        for ($i = 0; $i -lt $devices.Count; $i++) {
            $label = if ($devices[$i].Model) { "$($devices[$i].Serial)  ($($devices[$i].Model))" } else { $devices[$i].Serial }
            Write-Host ("  [{0}] {1}" -f ($i + 1), $label)
        }
        $choice = Read-Host "Select target device [1-$($devices.Count)] (default 1)"
        if ([string]::IsNullOrWhiteSpace($choice)) {
            $idx = 0
        } elseif ($choice -match '^\d+$' -and [int]$choice -ge 1 -and [int]$choice -le $devices.Count) {
            $idx = [int]$choice - 1
        } else {
            throw "Invalid selection: '$choice'. Re-run with -Serial <device_serial>."
        }
        $Serial = $devices[$idx].Serial
    }
}
if (-not $Serial) {
    throw "No authorized ADB device found. Enable USB/Wireless debugging and connect your Android phone."
}

function Invoke-Adb {
    param([string[]]$AdbArgs)
    & $AdbBin -s $Serial @AdbArgs
}

$TmpDir = Join-Path ([IO.Path]::GetTempPath()) ("methings_install_" + [Guid]::NewGuid().ToString("N").Substring(0, 8))
New-Item -ItemType Directory -Path $TmpDir | Out-Null

try {
    Write-Host "[1/7] Target device: $Serial" -ForegroundColor Cyan

    # 2. Download & install me.things v2 APK
    if (-not $SkipMethingsInstall) {
        Write-Host "[2/7] Fetching latest me.things v2 APK..." -ForegroundColor Cyan
        $latest = Invoke-RestMethod -Uri "$UpdateUrl/latest.json"
        $apkUrl = if ($latest.apkUrl) { $latest.apkUrl } else { $latest.apk_url }
        if (-not $apkUrl) { throw "Failed to resolve apkUrl from $UpdateUrl/latest.json" }
        if ($apkUrl.StartsWith("/")) { $apkUrl = "$UpdateUrl$apkUrl" }
        $apkFile = Join-Path $TmpDir "methings-v2.apk"
        Invoke-WebRequest -Uri $apkUrl -OutFile $apkFile -UseBasicParsing
        Invoke-Adb @("install", "-r", "-g", $apkFile)
        if ($LASTEXITCODE -ne 0) { throw "adb install me.things failed" }
    } else {
        Write-Host "[2/7] Skipping me.things APK install" -ForegroundColor Yellow
    }

    # 3. Download & install official GitHub Termux arm64 APK
    $hasTermux = (Invoke-Adb @("shell", "pm", "list", "packages", $TermuxPkg) | Out-String)
    if ($hasTermux -match "package:$TermuxPkg") {
        Write-Host "[3/7] Termux already installed." -ForegroundColor Green
    } else {
        Write-Host "[3/7] Downloading & installing Termux (arm64-v8a)..." -ForegroundColor Cyan
        $termuxUrl = $TermuxFallbackUrl
        try {
            $rel = Invoke-RestMethod -Uri "https://api.github.com/repos/termux/termux-app/releases/latest" -Headers @{ "User-Agent" = "methings-installer" }
            $asset = $rel.assets | Where-Object { $_.name -like "*arm64-v8a.apk" } | Select-Object -First 1
            if ($asset -and $asset.browser_download_url) { $termuxUrl = $asset.browser_download_url }
        } catch {}
        $termuxApk = Join-Path $TmpDir "termux-arm64.apk"
        Invoke-WebRequest -Uri $termuxUrl -OutFile $termuxApk -UseBasicParsing
        Invoke-Adb @("install", "-r", "-g", $termuxApk)
        if ($LASTEXITCODE -ne 0) { throw "adb install Termux failed" }
    }

    # 4. Grant all Android permissions, AppOps & Phantom Process Killer fix
    Write-Host "[4/7] Granting Android permissions, AppOps & Phantom Process fix..." -ForegroundColor Cyan
    Invoke-Adb @("shell", "appops", "set", $Pkg, "ACCESS_RESTRICTED_SETTINGS", "allow") 2>$null | Out-Null
    Invoke-Adb @("shell", "appops", "set", $Pkg, "SYSTEM_ALERT_WINDOW", "allow") 2>$null | Out-Null
    Invoke-Adb @("shell", "appops", "set", $TermuxPkg, "SYSTEM_ALERT_WINDOW", "allow") 2>$null | Out-Null
    Invoke-Adb @("shell", "appops", "set", $Pkg, "REQUEST_INSTALL_PACKAGES", "allow") 2>$null | Out-Null
    foreach ($perm in @(
        "android.permission.POST_NOTIFICATIONS",
        "android.permission.CAMERA",
        "android.permission.ACCESS_FINE_LOCATION",
        "android.permission.ACCESS_COARSE_LOCATION",
        "com.termux.permission.RUN_COMMAND"
    )) {
        Invoke-Adb @("shell", "pm", "grant", $Pkg, $perm) 2>$null | Out-Null
    }

    $curA11y = (Invoke-Adb @("shell", "settings", "get", "secure", "enabled_accessibility_services") | Out-String).Trim()
    if ($curA11y -eq "null" -or $curA11y -eq "") {
        $newA11y = $A11yComp
    } elseif ($curA11y -split ":" -contains $A11yComp) {
        $newA11y = $curA11y
    } else {
        $newA11y = "$curA11y`:$A11yComp"
    }
    Invoke-Adb @("shell", "settings", "put", "secure", "enabled_accessibility_services", $newA11y) 2>$null | Out-Null
    Invoke-Adb @("shell", "settings", "put", "secure", "accessibility_enabled", "1") 2>$null | Out-Null
    Invoke-Adb @("shell", "cmd", "notification", "allow_listener", $NotifComp) 2>$null | Out-Null
    Invoke-Adb @("shell", "dumpsys", "deviceidle", "whitelist", "+$Pkg") 2>$null | Out-Null
    Invoke-Adb @("shell", "dumpsys", "deviceidle", "whitelist", "+$TermuxPkg") 2>$null | Out-Null
    Invoke-Adb @("shell", "device_config", "set_sync_disabled_for_tests", "persistent") 2>$null | Out-Null
    Invoke-Adb @("shell", "device_config", "put", "activity_manager", "max_phantom_processes", "2147483647") 2>$null | Out-Null

    # 5. Launch me.things v2
    Write-Host "[5/7] Starting me.things v2..." -ForegroundColor Cyan
    Invoke-Adb @("shell", "am", "start", "-n", "$Pkg/jp.espresso3389.methings.ui.MainActivity") 2>$null | Out-Null
    Start-Sleep -Seconds 2

    # 6. Configure allow-external-apps=true in Termux
    if (-not $SkipCliBootstrap) {
        Write-Host "[6/7] Configuring Termux external-apps permission..." -ForegroundColor Cyan
        Invoke-Adb @("shell", "am", "start", "-n", "$TermuxPkg/.HomeActivity") 2>$null | Out-Null
        Start-Sleep -Seconds 4
        Invoke-Adb @("shell", "input", "text", "mkdir%s-p%s~/.termux%s%26%26%secho%sallow-external-apps=true%s%3E%3E%s~/.termux/termux.properties%s%26%26%stermux-reload-settings") 2>$null | Out-Null
        Invoke-Adb @("shell", "input", "keyevent", "66") 2>$null | Out-Null
        Start-Sleep -Seconds 2
        Invoke-Adb @("shell", "am", "start", "-n", "$Pkg/jp.espresso3389.methings.ui.MainActivity") 2>$null | Out-Null
    }

    Write-Host "[7/7] Done!" -ForegroundColor Green
    Write-Host "==============================================================" -ForegroundColor Green
    Write-Host " Setup complete! Open the Setup tab in me.things to finish" -ForegroundColor Green
    Write-Host " the Ubuntu + Claude / Codex + MCP bootstrap." -ForegroundColor Green
    Write-Host " Local MCP endpoint: $McpUrl" -ForegroundColor Green
    Write-Host "==============================================================" -ForegroundColor Green
} finally {
    Remove-Item -Recurse -Force $TmpDir -ErrorAction SilentlyContinue
}

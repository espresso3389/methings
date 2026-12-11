# me.things v2 — One-command full Android + Termux + Claude/Codex + MCP installer (Windows PowerShell)
#
# Examples:
#   irm https://methings.org/install.ps1 | iex
#   $env:ADB_SERIAL="<device_serial>"; irm https://methings.org/install.ps1 | iex
#   .\scripts\install.ps1 <device_serial>
#   .\scripts\install.ps1 -Serial <device_serial>
param(
    [Parameter(Position = 0)]
    [string]$Serial = $env:ADB_SERIAL,
    [string]$UpdateUrl = $(if ($env:METHINGS_UPDATE_URL) { $env:METHINGS_UPDATE_URL } else { "https://methings.org" }),
    [switch]$SkipMethingsInstall,
    [switch]$SkipShizuku,
    [switch]$SkipUbuntu,
    [switch]$SkipTailscale,
    [switch]$SkipCliBootstrap
)

$ErrorActionPreference = "Stop"

$Pkg = "jp.espresso3389.methings.v2"
$TermuxPkg = "com.termux"
$ShizukuPkg = "moe.shizuku.privileged.api"
$A11yComp = "$Pkg/jp.espresso3389.methings.accessibility.AgentAccessibilityService"
$NotifComp = "$Pkg/jp.espresso3389.methings.notification.AgentNotificationListener"
$TermuxFallbackUrl = "https://github.com/termux/termux-app/releases/download/v0.118.1/termux-app_v0.118.1+github-debug_arm64-v8a.apk"
$ShizukuFallbackUrl = "https://github.com/RikkaApps/Shizuku/releases/download/v13.6.0/shizuku-v13.6.0.r1086.2650830c-release.apk"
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
        if ($latest.sha256) {
            $actualSha = (Get-FileHash -Path $apkFile -Algorithm SHA256).Hash.ToLower()
            if ($actualSha -ne $latest.sha256.ToLower()) {
                throw "Downloaded APK SHA-256 mismatch! Expected $($latest.sha256), got $actualSha"
            }
            Write-Host "      SHA-256 verified ($($latest.versionName))." -ForegroundColor DarkGray
        }
        Invoke-Adb @("install", "-r", "-g", $apkFile)
        if ($LASTEXITCODE -ne 0) { throw "adb install me.things failed (exit $LASTEXITCODE)" }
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

    # 3b. Download, install & start official GitHub Shizuku APK (for standalone ADB & self-OTA)
    $shizukuStarted = $false
    if (-not $SkipShizuku) {
        $hasShizuku = (Invoke-Adb @("shell", "pm", "list", "packages", $ShizukuPkg) | Out-String)
        if ($hasShizuku -match "package:$ShizukuPkg") {
            Write-Host "[3b/7] Shizuku already installed." -ForegroundColor Green
        } else {
            Write-Host "[3b/7] Downloading & installing Shizuku (GitHub release)..." -ForegroundColor Cyan
            $shizukuUrl = $ShizukuFallbackUrl
            try {
                $sRel = Invoke-RestMethod -Uri "https://api.github.com/repos/RikkaApps/Shizuku/releases/latest" -Headers @{ "User-Agent" = "methings-installer" }
                $sAsset = $sRel.assets | Where-Object { $_.name -like "*.apk" } | Select-Object -First 1
                if ($sAsset -and $sAsset.browser_download_url) { $shizukuUrl = $sAsset.browser_download_url }
            } catch {}
            $shizukuApk = Join-Path $TmpDir "shizuku.apk"
            Invoke-WebRequest -Uri $shizukuUrl -OutFile $shizukuApk -UseBasicParsing
            Invoke-Adb @("install", "-r", "-g", $shizukuApk)
            if ($LASTEXITCODE -ne 0) {
                Write-Host "      [WARN] adb install Shizuku failed (exit $LASTEXITCODE); continuing..." -ForegroundColor Yellow
            }
        }
        $startShizukuCmd = 'p=$(pm path moe.shizuku.privileged.api | sed "s/^package://"); d=$(dirname "$p"); if [ -x "$d/lib/arm64/libshizuku.so" ]; then "$d/lib/arm64/libshizuku.so"; elif [ -x "$d/lib/arm/libshizuku.so" ]; then "$d/lib/arm/libshizuku.so"; else exit 1; fi'
        $szOut = (Invoke-Adb @("shell", $startShizukuCmd) 2>&1 | Out-String)
        if ($LASTEXITCODE -eq 0) {
            $shizukuStarted = $true
            Write-Host "      [OK] Shizuku service started via ADB." -ForegroundColor Green
        } else {
            Write-Host "      [WARN] Could not auto-start Shizuku daemon ($($szOut.Trim())). You can start it in the Shizuku app." -ForegroundColor Yellow
        }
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
    Start-Sleep -Seconds 3

    # 6. Configure allow-external-apps=true in Termux (verified via run-as, no fragile keystroke injection)
    $termuxExtOk = $false
    if (-not $SkipCliBootstrap) {
        Write-Host "[6/7] Configuring Termux external-apps permission..." -ForegroundColor Cyan
        $shScript = @"
mkdir -p /data/data/com.termux/files/home/.termux
f=/data/data/com.termux/files/home/.termux/termux.properties
if ! grep -q '^allow-external-apps *= *true' "`$f" 2>/dev/null; then
  printf '\nallow-external-apps=true\n' >> "`$f"
fi
grep '^allow-external-apps *= *true' "`$f"
"@ -replace "`r`n", "`n"
        $out = $shScript | & $AdbBin -s $Serial shell "run-as $TermuxPkg sh" 2>&1 | Out-String
        if ($LASTEXITCODE -eq 0 -and $out -match 'allow-external-apps\s*=\s*true') {
            Invoke-Adb @("shell", "am", "force-stop", $TermuxPkg) 2>$null | Out-Null
            $termuxExtOk = $true
            Write-Host "      [OK] allow-external-apps=true verified via run-as." -ForegroundColor Green
        } else {
            Write-Host "      [WARN] run-as com.termux failed; falling back to Termux UI input..." -ForegroundColor Yellow
            Invoke-Adb @("shell", "am", "start", "-n", "$TermuxPkg/.HomeActivity") 2>$null | Out-Null
            Start-Sleep -Seconds 5
            Invoke-Adb @("shell", "input", "text", "mkdir%s-p%s~/.termux%s%26%26%secho%sallow-external-apps=true%s%3E%3E%s~/.termux/termux.properties%s%26%26%stermux-reload-settings") 2>$null | Out-Null
            Invoke-Adb @("shell", "input", "keyevent", "66") 2>$null | Out-Null
            Start-Sleep -Seconds 2
            $verify = (Invoke-Adb @("shell", "run-as", $TermuxPkg, "grep", "-E", "^allow-external-apps *= *true", "/data/data/com.termux/files/home/.termux/termux.properties") 2>$null | Out-String)
            if ($verify -match 'allow-external-apps\s*=\s*true') { $termuxExtOk = $true }
        }
        Invoke-Adb @("shell", "am", "start", "-n", "$Pkg/jp.espresso3389.methings.ui.MainActivity") 2>$null | Out-Null
        Start-Sleep -Seconds 2
    }

    # 6b. Pre-install official Tailscale arm64 binaries into Termux (installed only, NOT started)
    $tailscalePreinstalled = $false
    if (-not $SkipTailscale -and -not $SkipCliBootstrap) {
        Write-Host "[6b/7] Pre-installing Tailscale (arm64) binaries (stopped by default)..." -ForegroundColor Cyan
        $tsCheck = (Invoke-Adb @("shell", "run-as", $TermuxPkg, "sh", "-c", "test -x /data/data/com.termux/files/home/.methings/tailscale/tailscaled && echo YES") 2>$null | Out-String)
        if ($tsCheck -match "YES") {
            $tailscalePreinstalled = $true
            Write-Host "      [OK] Tailscale binaries already installed." -ForegroundColor Green
        } else {
            try {
                $tsMeta = Invoke-RestMethod -Uri "https://pkgs.tailscale.com/stable/?mode=json" -TimeoutSec 15
                $tbName = $tsMeta.Tarballs.arm64
                if (-not $tbName) { throw "arm64 tarball not found in pkgs.tailscale.com" }
                $tsLocal = Join-Path $TmpDir "tailscale-arm64.tgz"
                Invoke-WebRequest -Uri "https://pkgs.tailscale.com/stable/$tbName" -OutFile $tsLocal -UseBasicParsing
                $tsRemote = "/data/local/tmp/methings_ts_install.tgz"
                Invoke-Adb @("push", $tsLocal, $tsRemote) 2>$null | Out-Null
                $tsExtract = @"
set -e
TS_DIR=/data/data/com.termux/files/home/.methings/tailscale
mkdir -p "`$TS_DIR/state"
tar -xzf $tsRemote -C "`$TS_DIR" --strip-components=1
chmod +x "`$TS_DIR/tailscale" "`$TS_DIR/tailscaled"
test -x "`$TS_DIR/tailscaled" && echo TS_READY
"@ -replace "`r`n", "`n"
                $tsOut = $tsExtract | & $AdbBin -s $Serial shell "run-as $TermuxPkg sh" 2>&1 | Out-String
                Invoke-Adb @("shell", "rm", "-f", $tsRemote) 2>$null | Out-Null
                if ($LASTEXITCODE -eq 0 -and $tsOut -match "TS_READY") {
                    $tailscalePreinstalled = $true
                    Write-Host "      [OK] Tailscale binaries pre-installed (start & sign in from Settings anytime)." -ForegroundColor Green
                } else {
                    Write-Host "      [WARN] Could not pre-install Tailscale ($($tsOut.Trim())); you can install it from Settings." -ForegroundColor Yellow
                }
            } catch {
                Write-Host "      [WARN] Tailscale pre-install skipped ($($_.Exception.Message)); you can install it from Settings." -ForegroundColor Yellow
            }
        }
    }

    # 7. Notify me.things, bootstrap Ubuntu base env, & run post-install verification
    Write-Host "[7/7] Bootstrapping Ubuntu & verifying installation..." -ForegroundColor Cyan
    $warnings = @()
    if (-not $SkipCliBootstrap -and -not $termuxExtOk) {
        $warnings += "Termux allow-external-apps=true could not be verified. Open Settings in me.things to finish that step."
    }

    $fwdPort = 33399
    $stateOk = $false
    $installedVer = ""
    $termuxStage = ""
    & $AdbBin -s $Serial forward "tcp:$fwdPort" "tcp:33390" 2>$null | Out-Null
    try {
        if ($termuxExtOk) {
            try { Invoke-RestMethod -Uri "http://127.0.0.1:$fwdPort/ui/termux/mark_external_apps" -Method Post -TimeoutSec 5 | Out-Null } catch {}
        }
        if ($tailscalePreinstalled) {
            try { Invoke-RestMethod -Uri "http://127.0.0.1:$fwdPort/ui/tailscale/refresh" -Method Post -TimeoutSec 5 | Out-Null } catch {}
        }
        $st = $null
        for ($try = 1; $try -le 4; $try++) {
            try {
                $st = Invoke-RestMethod -Uri "http://127.0.0.1:$fwdPort/ui/state" -TimeoutSec 4
                $stateOk = $true
                break
            } catch {
                Start-Sleep -Seconds 2
            }
        }
        if ($stateOk -and $st) {
            if (-not $SkipUbuntu -and -not $SkipCliBootstrap -and $termuxExtOk -and ($st.termux.stage -eq "NEED_BASE_UBUNTU")) {
                Write-Host "      Starting Ubuntu base environment setup in Termux (~1-2 min)..." -ForegroundColor Cyan
                try {
                    Invoke-RestMethod -Uri "http://127.0.0.1:$fwdPort/ui/termux/install_base" -Method Post -TimeoutSec 10 | Out-Null
                    $lastLabel = ""
                    $deadline = (Get-Date).AddMinutes(6)
                    while ((Get-Date) -lt $deadline) {
                        Start-Sleep -Seconds 3
                        $st = Invoke-RestMethod -Uri "http://127.0.0.1:$fwdPort/ui/state" -TimeoutSec 5
                        $pct = $st.termux.job_progress
                        $lbl = "$($st.termux.stage) ${pct}% $($st.termux.running_job_label)"
                        if ($lbl -ne $lastLabel) {
                            Write-Host "      [Ubuntu] $lbl" -ForegroundColor DarkCyan
                            $lastLabel = $lbl
                        }
                        if ($st.termux.base_ubuntu_ready -or $st.termux.stage -eq "READY") {
                            Write-Host "      [OK] Ubuntu base environment ready!" -ForegroundColor Green
                            break
                        }
                        if ($st.termux.stage -ne "BOOTSTRAPPING" -and $st.termux.stage -ne "NEED_BASE_UBUNTU") {
                            break
                        }
                    }
                    if (-not $st.termux.base_ubuntu_ready) {
                        $warnings += "Ubuntu base setup did not finish within timeout (current stage: $($st.termux.stage)). You can continue in me.things Settings."
                    }
                } catch {
                    $warnings += "Could not auto-start Ubuntu base setup ($($_.Exception.Message)). Tap 'Build Base Environment' in Settings."
                }
            }
            $installedVer = $st.status.app_version
            $termuxStage = $st.termux.stage
            $perms = $st.permissions
            $missingPerms = @()
            foreach ($pk in @("accessibility","notifications","camera","location","battery","post_notifications","overlay")) {
                if (-not $perms.$pk) { $missingPerms += $pk }
            }
            if ($missingPerms.Count -gt 0) {
                $warnings += "Missing Android permissions: $($missingPerms -join ', ') (grant them in Settings)."
            }
            if (-not $SkipShizuku -and $st.shizuku -and (-not $st.shizuku.binder_alive)) {
                $warnings += "Shizuku daemon is not active yet. Open Shizuku app and start via Wireless Debugging."
            }
        }
    } finally {
        & $AdbBin -s $Serial forward --remove "tcp:$fwdPort" 2>$null | Out-Null
    }

    if (-not $stateOk) {
        $warnings += "me.things local service (127.0.0.1:33390) did not respond yet. Open the me.things app on the phone."
    }

    Write-Host ""
    if ($warnings.Count -eq 0) {
        Write-Host "==============================================================" -ForegroundColor Green
        Write-Host " Setup complete! (me.things v$installedVer · stage: $termuxStage)" -ForegroundColor Green
        Write-Host " Open Settings in me.things to build Ubuntu & sign in to CLIs." -ForegroundColor Green
        Write-Host " Local MCP endpoint: $McpUrl" -ForegroundColor Green
        Write-Host "==============================================================" -ForegroundColor Green
    } else {
        Write-Host "==============================================================" -ForegroundColor Yellow
        Write-Host " Setup finished with warnings (me.things v$installedVer · stage: $termuxStage)" -ForegroundColor Yellow
        foreach ($w in $warnings) {
            Write-Host "  [WARN] $w" -ForegroundColor Yellow
        }
        Write-Host "==============================================================" -ForegroundColor Yellow
    }
} finally {
    Remove-Item -Recurse -Force $TmpDir -ErrorAction SilentlyContinue
}

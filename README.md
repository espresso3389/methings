<div align="center">

# me.things v2

**Turn your Android phone into the brain of an autonomous AI robot.**

[![Website](https://img.shields.io/badge/Website-methings.org-22d3ee?style=for-the-badge&logo=cloudflare&logoColor=white)](https://methings.org/)
[![Download APK](https://img.shields.io/badge/Download-Latest%20APK-2563eb?style=for-the-badge&logo=android&logoColor=white)](https://methings.org/)
[![Platform](https://img.shields.io/badge/Android-14%2B-34d399?style=for-the-badge&logo=android&logoColor=white)](#quick-install)
[![Kotlin](https://img.shields.io/badge/Kotlin-JVM%20%2F%20Android-7f52ff?style=for-the-badge&logo=kotlin&logoColor=white)](#build-from-source)

[Download & Releases](https://methings.org/) · [Quick Install](#quick-install) · [Capabilities](#key-capabilities) · [Architecture](#architecture) · [Build from Source](#build-from-source)

</div>

---

**me.things v2** is a self-hosted, standalone Android agent environment that unifies **ARCore 6-DoF SLAM**, **camera & depth sensing**, **USB-Serial / MicroPython hardware control**, an **on-device QuickJS runtime**, a **LAN & Tailscale Remote Web UI**, and **Shizuku autonomous OTA self-updates** inside a single Android app.

---

## Quick Install

Visit **[https://methings.org/](https://methings.org/)** for direct APK downloads and release notes, or run the **one-command ADB auto-installer** from your PC (enable **USB Debugging** or **Wireless Debugging** on your Android phone first):

### Windows (PowerShell)

```powershell
irm https://methings.org/install.ps1 | iex
```

### macOS / Linux

```bash
curl -fsSL https://methings.org/install.sh | bash
```

<details>
<summary>What the auto-installer does &amp; multi-device options</summary>

1. Downloads, verifies (SHA-256), and installs the latest **me.things v2** APK from [`methings.org`](https://methings.org/) along with official GitHub **Termux (arm64)** and **Shizuku** (auto-started via ADB).
2. Automatically grants restricted settings, Accessibility, Notification access, Camera/Location permissions, battery optimization whitelist, and disables Android's Phantom Process Killer.
3. Configures `allow-external-apps=true` in Termux, bootstraps the **Ubuntu arm64** base environment, and pre-installs **Tailscale** binaries (stopped by default until you start/sign in from Settings).
4. **Multiple ADB devices connected?** The installer prompts you to pick a target interactively, or pass a specific serial via `$env:ADB_SERIAL="<id>"` (PowerShell) / `bash -s -- <id>` (macOS/Linux).
5. Grant **Shizuku** permission once in Settings to unlock **zero-PC / ADB-free** self-updates and automatic restarts directly on-device or remotely over Tailscale.

</details>

---

## Key Capabilities

| Area | Highlights |
| --- | --- |
| **ARCore 6-DoF SLAM & Submaps** | Real-time 2D occupancy grid, geo-tagged photo keyframes, 2D correlative scan matching (`slam_relocalize`), temporary submaps with deferred SE(2) map-to-map merge & visual photo cross-check (`slam_start_submap`, `slam_merge_submap`, `slam_undo_merge`), dynamic runtime tuning (`ar_slam_config`). |
| **USB-Serial & MicroPython** | First-class `usb-serial-for-android` support (`CP210x`, `CH34x/CH9102`, `FTDI`, ESP32 native `CDC-ACM`), DTR/RTS reset, MicroPython Raw REPL (`mpy_exec`, `mpy_put_file`, `mpy_get_file`), and 20Hz closed-loop PID heading drive (`motor_pid_drive`). |
| **On-Device QuickJS Runtime** | ES2023+ `async/await` autonomous control scripts (`run_script`), native Android Bitmap CV primitives (`img.*`), and non-blocking parallel vision callbacks (`ask_ai`). |
| **LAN & Tailscale Remote Web UI** | Two-pane desktop/tablet dashboard with offline QR pairing, token auth, live interactive SLAM map (pan/zoom/pin previews), file browser, syntax-highlighted code viewer with line numbers, and an app-scoped userspace Tailscale tunnel (no Android VPN slot required). |
| **Shizuku Autonomous OTA** | Standalone on-device `uid=2000` ADB shell (`shizuku_exec`) with audit logging, plus SHA-256 verified self-install & automatic relaunch (`app_self_update`) from `https://methings.org/`. |
| **Android OS & CLI Harnesses** | `AccessibilityService` (UI tree, tap/swipe/type, screenshots), `NotificationListenerService`, camera + ML Kit OCR, sensors, and Termux CLI harness integration (Claude Code, Codex, Antigravity via local MCP). |

---

## Architecture

**me.things v2** coordinates four cooperating components on an unrooted Android 14+ phone — **me.things v2**, **Termux (Ubuntu proot)**, **Shizuku**, and **USB-C OTG hardware** — so AI agents can control both the phone and physical hardware, be accessed remotely over Tailscale, and self-update without PC ADB.

```mermaid
flowchart TB
  subgraph External["Remote & Cloud"]
    Remote["PC / Tablet Browser\n(LAN or Tailscale HTTPS)"]
    CloudOTA["https://methings.org\n(Cloudflare Worker + KV)"]
  end

  subgraph Phone["Android 14+ Device (Unrooted)"]
    subgraph Termux["Termux (com.termux · Ubuntu proot)"]
      CLIs["Agent CLIs\n(Claude Code / Codex / Antigravity)"]
      TS["Userspace Tailscale\n(tailscaled + tailscale serve)"]
    end

    subgraph App["me.things v2 App"]
      Bridge["DebugBridgeServer & MCP\n(127.0.0.1:33390)"]
      Runtime["ToolRegistry + QuickJS Engine\n(run_script / Bitmap CV)"]
      SLAM["ARCore 6-DoF SLAM\n+ MiniSlamEngine (2D Grid / Submaps)"]
      AndroidAPI["Camera / Sensors / A11y\nNotifications / WebView UI"]
      USBHost["Android USB Host\n(usb-serial-for-android / MicroPython REPL)"]
    end

    Shizuku["Shizuku Daemon\n(uid=2000 · adb_shell)"]
  end

  HW["USB-C OTG Hardware\n(M5Stack / ESP32 / Motor Drivers / Sensors)"]

  Remote <-->|"Tailscale HTTPS\n(no Android VPN slot)"| TS
  TS <-->|"Reverse Proxy\n127.0.0.1:33390"| Bridge
  Remote <-.->|"LAN HTTP + QR Token"| Bridge

  App -->|"RUN_COMMAND Intent"| Termux
  CLIs <-->|"Local MCP over HTTP\n(127.0.0.1:33390/mcp)"| Bridge
  Bridge <--> Runtime
  Runtime --> SLAM
  Runtime --> AndroidAPI
  Runtime --> USBHost
  USBHost <-->|"USB-C Serial\n115200bps / PWM / PID"| HW

  Runtime <-->|"Binder IPC\n(IShizukuService.newProcess)"| Shizuku
  CloudOTA -->|"SHA-256 Verified APK"| App
  Shizuku -.->|"Detached pm install -r ;\nam start (Self-OTA)"| App
```

### How the Components Connect

- **Termux & Agent CLIs (`Claude Code` / `Codex` / `Antigravity`)**: Launched and bootstrapped by `me.things v2` via Termux's `RUN_COMMAND` intent. Each CLI runs inside Termux and talks back to `me.things v2` over the local **MCP server** (`http://127.0.0.1:33390/mcp`) to call camera, SLAM, QuickJS, USB-Serial, and Android OS tools.
- **Tailscale (App-Scoped Remote Access)**: Runs official arm64 `tailscaled --tun=userspace-networking` + `tailscale serve` inside Termux Ubuntu proot, proxying only `127.0.0.1:33390` over HTTPS to your Tailnet (zero Android VPN slot consumed, and the tunnel stays alive in Termux even while `me.things v2` restarts during an OTA update).
- **Shizuku (`uid=2000` Standalone ADB & Self-OTA)**: Bound over Android Binder (`IShizukuService.newProcess`) for audited privileged shell commands (`shizuku_exec`) and detached self-updates (`app_self_update`) — staging a SHA-256-verified APK from `methings.org`, running `pm install -r -d`, and automatically relaunching `me.things v2` via `am start`.
- **USB-C OTG Hardware (`M5Stack` / `ESP32` / `Arduino`)**: Connected directly to Android's USB Host API via `usb-serial-for-android` (`CP210x`, `CH34x/CH9102`, `FTDI`, native `CDC-ACM`), exposing raw serial, MicroPython Raw REPL, and 20Hz closed-loop PID motor driving synchronized with ARCore SLAM.

### Repository Layout

- [`android/`](android/) — Android 14+ application (Kotlin, Jetpack Compose, WebView Remote UI, ARCore, QuickJS, Shizuku, unit tests)
- [`cloudflare/update-worker/`](cloudflare/update-worker/) — Cloudflare Worker hosting [`https://methings.org/`](https://methings.org/), `/latest.json`, `/releases/*.apk`, `/install.ps1`, and `/install.sh`
- [`scripts/`](scripts/) — Cross-platform ADB auto-installers (`install.ps1`, `install.sh`) and release publisher (`publish_release.ps1`)
- [`docs/`](docs/) — Design notes and debugging guides

---

## Build from Source

```bash
cd android
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

On Windows PowerShell:

```powershell
cd android
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug
```

### Publishing an OTA Release

```powershell
# Uploads the built debug APK to https://methings.org/ and updates latest.json
powershell -ExecutionPolicy Bypass -File .\scripts\publish_release.ps1 -Notes "Release notes"
```

---

<div align="center">
  <sub>Visit <a href="https://methings.org/">methings.org</a> for the latest APK and one-command installer.</sub>
</div>

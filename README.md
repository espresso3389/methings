<div align="center">

# me.things v2

**Turn your Android phone into the brain of an autonomous AI robot — with zero PC required.**

[![Website](https://img.shields.io/badge/Website-methings.org-22d3ee?style=for-the-badge&logo=cloudflare&logoColor=white)](https://methings.org/)
[![Download APK](https://img.shields.io/badge/Download-Latest%20APK-2563eb?style=for-the-badge&logo=android&logoColor=white)](https://methings.org/)
[![Platform](https://img.shields.io/badge/Android-14%2B%20(16KB%20Ready)-34d399?style=for-the-badge&logo=android&logoColor=white)](#quick-start-zero-pc)
[![Kotlin](https://img.shields.io/badge/Kotlin-JVM%20%2F%20Android-7f52ff?style=for-the-badge&logo=kotlin&logoColor=white)](#build-from-source)

[Download & Releases](https://methings.org/) · [Zero-PC Quick Start](#quick-start-zero-pc) · [Capabilities](#key-capabilities) · [Architecture](#architecture) · [Build from Source](#build-from-source)

</div>

---

**me.things v2** is a self-hosted, standalone Android 14+ agent environment (16KB page-size aligned for Android 15+/17) that unifies **Built-in Standalone Wireless ADB**, a **4-step Zero-PC Easy Setup Wizard**, **ARCore 6-DoF SLAM**, **camera & depth sensing**, **USB-Serial / MicroPython / on-device ESP32 & M5Stack Arduino C++ flashing**, an **on-device QuickJS runtime + Android AICore (Gemini Nano)**, and a **unified LAN & Tailscale Remote Web UI** inside a single Android app.

---

## Quick Start (Zero-PC)

You no longer need a PC or Shizuku to set up **me.things v2**:

1. Download and install the latest APK directly on your Android 14+ phone from **[https://methings.org/](https://methings.org/)**.
2. Open **me.things v2** and tap **Easy Setup** right on the Agent screen.
3. Follow the built-in 4-step wizard:
   - **Step 1 — Built-in Wireless ADB**: Pair once with Android Wireless Debugging via notification inline-reply (no PC, no Shizuku).
   - **Step 2 — Environment & AI Harnesses**: Choose **Termux (Ubuntu)** or **Android Linux Terminal (AVF)** (automatically shown on AVF-capable devices), and check one or more AI CLI harnesses (**Antigravity CLI**, **Claude Code**, **OpenAI Codex**).
   - **Step 3 — Automatic Setup & Permissions**: Automatically grants all Android permissions, Accessibility, Notification Listener, battery whitelist, and Phantom Process Killer fixes; silently installs Termux + Ubuntu (or connects Linux Terminal); and installs your selected CLIs with a collapsible live progress terminal.
   - **Step 4 — Sign In**: Sign in to at least one harness (OAuth or API key) directly inside the wizard and start chatting.

<details>
<summary>Optional: One-Command Auto-Installer via ADB from a PC (Windows / macOS / Linux)</summary>

Prefer provisioning from a PC (or bypassing Play Protect browser sideload warnings)? Enable **USB Debugging** or **Wireless Debugging**, connect your phone, and run:

**Windows (PowerShell)**
```powershell
irm https://methings.org/install.ps1 | iex
```

**macOS / Linux**
```bash
curl -fsSL https://methings.org/install.sh | bash
```

- Downloads, verifies (SHA-256), and installs the latest **me.things v2** APK and official GitHub **Termux (arm64)** (no Shizuku needed).
- Grants Android permissions, Accessibility, Notification access, battery whitelist, Phantom Process Killer fix, and bootstraps Ubuntu arm64 + Tailscale binaries.
- Multiple ADB devices connected? Pick one interactively or pass `$env:ADB_SERIAL="<id>"` (PowerShell) / `bash -s -- <id>` (macOS/Linux).

</details>

---

## Key Capabilities

| Area | Highlights |
| --- | --- |
| **Built-in Wireless ADB & Self-OTA** | Standalone on-device SPAKE2 + TLS 1.3 Wireless ADB client (`uid=2000`, `adb_exec`) with audit logging — **no Shizuku or PC required**. Powers the 4-step Zero-PC Easy Setup Wizard and SHA-256 verified silent self-updates (`app_self_update`) with automatic relaunch from `https://methings.org/`. |
| **Linux Environments & AI Harnesses** | Supports **Termux (Ubuntu arm64 proot)** and **Android Linux Terminal (AVF)** (auto-detected on devices supporting non-protected AVF VMs). Runs **Antigravity CLI**, **Claude Code**, and **OpenAI Codex** talking back to the phone over local MCP (`http://127.0.0.1:33390/mcp`). |
| **ARCore 6-DoF SLAM & Submaps** | Real-time 2D occupancy grid, geo-tagged photo keyframes, 2D correlative scan matching (`slam_relocalize`), temporary submaps with deferred SE(2) map-to-map merge & visual photo cross-check (`slam_start_submap`, `slam_merge_submap`, `slam_undo_merge`), dynamic runtime tuning (`ar_slam_config`). |
| **USB-Serial, MicroPython & ESP32 Flashing** | First-class `usb-serial-for-android` (`CP210x`, `CH34x/CH9102`, `FTDI`, ESP32 native `CDC-ACM`), MicroPython Raw REPL (`mpy_exec`, `mpy_put_file`, `mpy_get_file`), 20Hz closed-loop PID heading drive (`motor_pid_drive`), and a built-in loopback **RFC2217 serial bridge** (`rfc2217://127.0.0.1:33396`) for compiling and flashing **M5Stack / ESP32** Arduino C++ firmware directly on-device via `arduino-cli` + `esptool`. |
| **On-Device QuickJS & Android AICore** | ES2023+ `async/await` autonomous control scripts (`run_script`), native Android Bitmap CV primitives (`img.*`), non-blocking parallel vision callbacks (`ask_ai`), plus optional offline **Android AICore (Gemini Nano)** inference (`aicore_prompt`) exposed to scripts and MCP agents. |
| **Unified LAN & Tailscale Remote Web UI** | English / Japanese auto-locale UI, two-pane desktop/tablet dashboard with offline QR pairing, token auth, live interactive SLAM map (pan/zoom/pin previews), file browser, syntax-highlighted code viewer, and app-scoped userspace Tailscale HTTPS tunnel (no Android VPN slot consumed). |

---

## Architecture

**me.things v2** runs completely self-contained on an unrooted Android 14+ phone (with full 16KB ELF page-size alignment), coordinating **Built-in Wireless ADB**, **Termux (Ubuntu proot) or Android Linux Terminal (AVF)**, and **USB-C OTG hardware**:

```mermaid
flowchart TB
  subgraph External["Remote & Cloud"]
    Remote["PC / Tablet Browser\n(LAN or Tailscale HTTPS)"]
    CloudOTA["https://methings.org\n(Cloudflare Worker + KV)"]
  end

  subgraph Phone["Android 14+ Device (Unrooted · 16KB Aligned)"]
    subgraph Linux["Termux (Ubuntu proot) or Linux Terminal (AVF)"]
      CLIs["Agent CLIs\n(Antigravity / Claude Code / Codex)"]
      Toolchains["Optional Toolchains\n(arduino-cli / esptool / Node / Python)"]
      TS["Userspace Tailscale\n(tailscaled + tailscale serve)"]
    end

    subgraph App["me.things v2 App"]
      Bridge["DebugBridgeServer & MCP\n(127.0.0.1:33390)"]
      Runtime["ToolRegistry + QuickJS + AICore\n(run_script / Bitmap CV / Gemini Nano)"]
      SLAM["ARCore 6-DoF SLAM\n+ MiniSlamEngine (2D Grid / Submaps)"]
      AndroidAPI["Camera / Sensors / A11y / Notifications\nWebView UI & Easy Setup Wizard"]
      USBHost["Android USB Host\n(usb-serial / MicroPython / RFC2217 :33396)"]
      LocalADB["Built-in Wireless ADB Client\n(SPAKE2 + TLS 1.3 · uid=2000)"]
    end

    ADBD["Android Wireless Debugging\n(local adbd)"]
  end

  HW["USB-C OTG Hardware\n(M5Stack / ESP32 / Motor Drivers / Sensors)"]

  Remote <-->|"Tailscale HTTPS\n(no Android VPN slot)"| TS
  TS <-->|"Reverse Proxy\n127.0.0.1:33390"| Bridge
  Remote <-.->|"LAN HTTP + QR Token"| Bridge

  App -->|"RUN_COMMAND / AVF HTTP"| Linux
  CLIs <-->|"Local MCP over HTTP\n(127.0.0.1:33390/mcp)"| Bridge
  Toolchains <-->|"RFC2217 Bridge\n127.0.0.1:33396"| USBHost
  Bridge <--> Runtime
  Runtime --> SLAM
  Runtime --> AndroidAPI
  Runtime --> USBHost
  Runtime --> LocalADB
  USBHost <-->|"USB-C Serial / Flash\nup to 921600bps"| HW

  LocalADB <-->|"Loopback TLS ADB"| ADBD
  CloudOTA -->|"SHA-256 Verified APK"| App
  ADBD -.->|"Detached pm install -r ;\nam start (Self-OTA)"| App
```

### How the Components Connect

- **Built-in Wireless ADB (`LocalAdbController`)**: Pairs directly with Android's native Wireless Debugging over loopback (SPAKE2 + TLS 1.3, mDNS discovery, notification inline-reply) — zero Shizuku dependency. Powers 1-tap permission grants, silent Termux APK install, `adb_exec`, and detached SHA-256-verified self-updates (`app_self_update`).
- **Linux Environment (`Termux` or `Android Linux Terminal`)**: Runs **Antigravity CLI**, **Claude Code**, and **OpenAI Codex**, talking back to `me.things v2` over the local **MCP server** (`http://127.0.0.1:33390/mcp`) for camera, SLAM, QuickJS, USB-Serial, AICore, and Android OS tools.
- **Unified Remote Access (LAN & Tailscale)**: Switch LAN Wi-Fi access and userspace Tailscale (`tailscaled --tun=userspace-networking` + `tailscale serve`) from a single Remote Access card in Settings — zero Android VPN slot consumed, and Tailscale stays alive even while `me.things v2` restarts during an OTA update.
- **USB-C OTG Hardware (`M5Stack` / `ESP32` / `Arduino`)**: Direct Android USB Host serial (`CP210x`, `CH34x/CH9102`, `FTDI`, native `CDC-ACM`), MicroPython Raw REPL, 20Hz PID motor driving, and an on-device **RFC2217 bridge** (`127.0.0.1:33396`) so `esptool` inside Linux can flash compiled ESP32/M5Stack firmware directly over USB-C.

### Repository Layout

- [`android/`](android/) — Android 14+ application (Kotlin, Jetpack Compose, WebView UI & Easy Setup Wizard, ARCore, QuickJS, Built-in Wireless ADB, RFC2217 USB bridge, AICore, unit tests)
- [`cloudflare/update-worker/`](cloudflare/update-worker/) — Cloudflare Worker hosting [`https://methings.org/`](https://methings.org/), `/latest.json`, `/releases/*.apk`, `/install.ps1`, and `/install.sh`
- [`scripts/`](scripts/) — Optional cross-platform PC ADB auto-installers (`install.ps1`, `install.sh`) and release publisher (`publish_release.ps1`)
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
  <sub>Visit <a href="https://methings.org/">methings.org</a> for the latest APK and Zero-PC setup guide.</sub>
</div>

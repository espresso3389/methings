<div align="center">

# me.things v2

**Turn your Android phone into a self-contained autonomous AI agent & robot brain — with zero PC required.**

[![Website](https://img.shields.io/badge/Website-methings.org-22d3ee?style=for-the-badge&logo=cloudflare&logoColor=white)](https://methings.org/)
[![Download APK](https://img.shields.io/badge/Download-Latest%20APK-2563eb?style=for-the-badge&logo=android&logoColor=white)](https://methings.org/)
[![Platform](https://img.shields.io/badge/Android-14%2B%20(16KB%20Ready)-34d399?style=for-the-badge&logo=android&logoColor=white)](#quick-start-zero-pc)
[![Kotlin](https://img.shields.io/badge/Kotlin-JVM%20%2F%20Android-7f52ff?style=for-the-badge&logo=kotlin&logoColor=white)](#build-from-source)

[Download & Releases](https://methings.org/) · [Zero-PC Quick Start](#quick-start-zero-pc) · [Capabilities](#key-capabilities) · [`me` CLI](#me-terminal-cli) · [Architecture](#architecture) · [Build from Source](#build-from-source)

<br />

<img src="cloudflare/update-worker/src/assets/screenshots/desktop_remote.jpg" alt="me.things v2 E2EE Remote Web UI with Agent Chat and docked xterm.js Linux Terminal" width="840" />

<sub><i>Real unedited desktop browser view over Zero-Knowledge E2EE Remote Relay — Agent Chat inspecting USB-C ESP32 &amp; live Android sensors on the left, full-color <code>btop</code> inside the phone's Debian AVF VM via docked <code>xterm.js</code> on the right.</i></sub>

</div>

---

**me.things v2** is a self-hosted, standalone Android 14+ agent environment (16KB page-size aligned for Android 15–17) that unifies **Built-in Standalone Wireless ADB**, a **4-step Zero-PC Easy Setup Wizard**, **Zero-Knowledge E2EE Remote Web UI**, a **docked `xterm.js` Linux Terminal + `me` CLI**, **Linux VM File Browser / Editor & E2EE Local Port Preview**, **native Camera Photo/Video & Microphone Recording**, **BLE / Media / Device Control / Event Triggers**, **Interactive Fullscreen AI HTML Apps**, **ARCore 6-DoF SLAM**, **USB-Serial / MicroPython / on-device ESP32 & M5Stack flashing**, and **QuickJS + Android AICore** inside a single Android app.

---

## Quick Start (Zero-PC)

You do not need a PC to set up **me.things v2**:

1. Download and install the latest APK directly on your Android 14+ phone from **[https://methings.org/](https://methings.org/)**.
2. Open **me.things v2** and tap **Easy Setup** right on the Agent screen.
3. Follow the built-in 4-step wizard:
   - **Step 1 — Built-in Wireless ADB**: Pair once with Android Wireless Debugging via notification inline-reply (standalone SPAKE2 + TLS 1.3 — zero PC required).
   - **Step 2 — Environment & AI Harnesses**: Choose **Termux (Ubuntu)** or **Android Linux Terminal (AVF)** (automatically shown on AVF-capable devices), and check one or more AI CLI harnesses (**Antigravity CLI**, **Claude Code**, **OpenAI Codex**).
   - **Step 3 — Automatic Setup & Permissions**: Automatically grants Android permissions, Accessibility, Notification Listener, battery whitelist, and Phantom Process Killer fixes; installs Termux + Ubuntu (or connects Linux Terminal); and installs your selected CLIs with a live progress log.
   - **Step 4 — Sign In**: Sign in to at least one harness (OAuth / Device Code / API key — works both on-device and from a PC browser) and start chatting.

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

- Downloads, verifies (SHA-256), and installs the latest **me.things v2** APK and official GitHub **Termux (arm64)**.
- Grants Android permissions, Accessibility, Notification access, battery whitelist, Phantom Process Killer fix, and bootstraps Ubuntu arm64.
- Multiple ADB devices connected? Pick one interactively or pass `$env:ADB_SERIAL="<id>"` (PowerShell) / `bash -s -- <id>` (macOS/Linux).

</details>

---

## Key Capabilities

| Area | Highlights |
| --- | --- |
| **Zero-Knowledge E2EE Remote Web UI** | Access your phone from any PC or tablet browser via `AES-256-GCM` relay (`https://methings.org/r/...`) — decryption keys stay strictly in the URL `#fragment` and never touch the server. Supports TTL presets (`30m` / `2h` / `8h` / Unlimited), persistence across restarts & OTA updates, custom **Device Name** in browser title & header, auto-reload on update, and LAN QR pairing. |
| **Docked `xterm.js` Terminal & `me` CLI** | Full interactive Linux PTY terminal right inside the Web UI — docked side-by-side with Chat on desktop (fullscreen on mobile), running `btop`, `vim`, `esptool`, etc. even over E2EE Relay. Includes the auto-installed **`me` CLI** (`~/.local/bin/me`) to chat with the agent, send files, or call MCP tools straight from bash. |
| **Unified Workspace Tools (`⊞` Menu)** | On-demand closeable tabs in the right pane: **Terminal**, **Linux Files** (browse, syntax-highlighted `View`/`Edit` incl. C++/Arduino `.ino`, upload/download), **JS Scripts**, **Web Port Preview** (`/proxy/<port>/` over E2EE), **Camera** (Back/Front live & snap), **Android Screen** (live view with remote tap & swipe), and **SLAM Map**. |
| **117+ Local MCP Device Tools** | Full Android control: `camera_capture`, **`camera_record_video`** (H.264/AAC MP4), **`audio_record`** (M4A), `device_state`, volume/ringer/media controls, clipboard, recent photos, **BLE GATT** scan/connect/read/write, **Accessibility** screen tree & gestures, and persistent **Event Triggers** (notification, battery, power, Wi-Fi, USB). |
| **Hands-Free Voice Chat (Web & Android)** | Works seamlessly both in **PC browsers over E2EE Relay** (using browser mic & speaker) and **natively on Android** (on-device `SpeechRecognizer` + `TextToSpeech` with inline live status bar — no blocking popups). Supports independent speech language (`ja-JP` / `en-US`), up to **4.0×** playback speed, sentence-level streaming TTS, one-tap interrupt, and saved preferences. See [speech tools](user/docs/api/voice.md). |
| **Modern Multimodal Chat & Dynamic Models** | Clean 2-row pill composer with integrated Agent + Model picker, **per-chat agent & model persistence**, **live model discovery** (Antigravity `agy models` & Codex `app-server` `model/list`), **PC browser CLI sign-in** (Device Code & localhost callback forwarding), fullscreen AI HTML apps (`ui_app_*`), 25 MB file attachments, inline audio/video & syntax-highlighted source previews (incl. `.ino`), Mermaid diagrams, timeline timestamps & tool durations, multi-thread search/rename, and per-browser Dark/Light themes. |
| **Built-in Wireless ADB & Locked-Screen OTA** | Standalone on-device SPAKE2 + TLS 1.3 Wireless ADB client (`uid=2000`, `adb_exec`) with automatic reconnect on startup & Wi-Fi return. Powers SHA-256 verified silent self-updates (`setsid`-detached `pm install`) that revive automatically even while the screen is locked. |
| **USB-Serial, MicroPython & ESP32 Flashing** | First-class `usb-serial-for-android` (`CP210x`, `CH34x/CH9102`, `FTDI`, ESP32 native `CDC-ACM`), MicroPython Raw REPL, 20Hz PID driving, and an isolated **RFC2217 serial bridge** (works in both Termux and Android Linux Terminal AVF VM) to compile & flash ESP32/M5Stack C++ firmware at 1+ Mbps straight from the phone. |
| **ARCore 6-DoF SLAM, QuickJS & AICore** | Real-time 2D occupancy grid, geo-tagged photo keyframes, correlative scan matching, deferred SE(2) submap merging, on-device ES2023+ QuickJS scripts with native Bitmap CV, and optional offline **Android AICore (Gemini Nano)** inference. |

---

## `me` Terminal CLI

Automatically installed to `~/.local/bin/me` inside the Linux environment — bridge shell commands, pipes, and build artifacts directly to your on-device AI agent and Android MCP tools:

```bash
# Pipe diffs or logs straight to the agent and wait for the reply
git diff | me chat "Summarize these changes" -w
cat error.log | me chat "Find the root cause"

# Upload & send any file (images, audio, video, firmware binaries up to 25 MB)
me send chart.png "Analyze this graph"
me send firmware.bin "Flash this to the connected AtomS3"

# List & invoke any Android MCP tool directly (JSON or key=value)
me tools ble
me tool device_volume_set stream=music level=40
me tool camera_record_video duration_sec=5 lens=back

# Everyday shortcuts
me status                                     # App version, CLI, network & ADB
me state                                      # Battery, screen, volume, media
me notify -t "Build" "Compilation finished!"  # Android notification
echo "hello" | me clip                        # Sync Android clipboard
me photo out.jpg                              # Capture device camera photo
```

---

## Architecture

**me.things v2** runs completely self-contained on an unrooted Android 14+ phone (with full 16KB ELF page-size alignment), coordinating **Built-in Wireless ADB**, **Android Linux Terminal (AVF) or Termux (Ubuntu proot)**, **Zero-Knowledge E2EE Remote Relay**, and **USB-C OTG hardware**:

```mermaid
flowchart TB
  subgraph External["Remote & Cloud"]
    Remote["PC / Tablet Browser\n(Zero-Knowledge E2EE or LAN)"]
    Relay["https://methings.org\n(Cloudflare Worker + Durable Objects E2EE Relay + KV OTA)"]
  end

  subgraph Phone["Android 14+ Device (Unrooted · 16KB Aligned)"]
    subgraph Linux["Android Linux Terminal (AVF VM) or Termux (Ubuntu)"]
      Runner["AVF runner.py\n(PTY / FS / VM Port Proxy / RFC2217 Proxy)"]
      CLIs["Agent CLIs + 'me' CLI\n(Antigravity / Claude Code / Codex)"]
      Toolchains["Dev Toolchains\n(arduino-cli / esptool / Node / Python)"]
    end

    subgraph App["me.things v2 App"]
      Bridge["DebugBridgeServer & MCP\n(127.0.0.1:33390)"]
      RelayCli["E2EE Relay Client\n(AES-256-GCM WebSocket)"]
      Runtime["ToolRegistry (117+ Tools) + QuickJS + AICore\n(Camera/Video/Audio/BLE/Triggers/HTML Apps)"]
      SLAM["ARCore 6-DoF SLAM\n+ MiniSlamEngine (2D Grid / Submaps)"]
      USBHost["Android USB Host\n(usb-serial / MicroPython / RFC2217 :33396)"]
      LocalADB["Built-in Wireless ADB Client\n(SPAKE2 + TLS 1.3 · uid=2000)"]
    end

    ADBD["Android Wireless Debugging\n(local adbd)"]
  end

  HW["USB-C OTG Hardware\n(M5Stack / ESP32 / Motor Drivers / Sensors)"]

  Remote <-->|"AES-256-GCM E2EE\n(key only in #fragment)"| Relay
  Relay <-->|"Opaque Encrypted Envelopes"| RelayCli
  RelayCli <--> Bridge
  Remote <-.->|"LAN HTTP + QR Token"| Bridge

  Bridge <-->|"PTY / FS / /proxy/<port>"| Runner
  CLIs <-->|"Local MCP over HTTP\n(127.0.0.1:33394 -> 33390)"| Bridge
  Toolchains <-->|"RFC2217 Bridge\n127.0.0.1:33397 -> :33396"| USBHost
  Bridge <--> Runtime
  Runtime --> SLAM
  Runtime --> USBHost
  Runtime --> LocalADB
  USBHost <-->|"USB-C Serial / Flash\n1+ Mbps"| HW

  LocalADB <-->|"Loopback TLS ADB"| ADBD
  Relay -->|"SHA-256 Verified APK"| App
  ADBD -.->|"setsid pm install -r ;\nam start (Locked-Screen Self-OTA)"| App
```

### Repository Layout

- [`android/`](android/) — Android 14+ application (Kotlin, Jetpack Compose, modular WebView UI in `app/src/main/web/` & Easy Setup Wizard, 117+ MCP tools, ARCore, QuickJS, Built-in Wireless ADB, E2EE Relay Client, RFC2217 USB bridge, `me_cli.py`, AICore)
- [`cloudflare/update-worker/`](cloudflare/update-worker/) — Cloudflare Worker + Durable Objects hosting [`https://methings.org/`](https://methings.org/), Zero-Knowledge E2EE Remote Relay (`/r/<sid>/`), `/latest.json`, `/releases/*.apk`, `/install.ps1`, and `/install.sh`
- [`scripts/`](scripts/) — Cross-platform PC ADB auto-installers (`install.ps1`, `install.sh`), release publisher (`publish_release.ps1`), and bundled Web UI test suite (`web_ui.test.cjs`)
- [`user/docs/api/`](user/docs/api/) & [`docs/`](docs/) — Agent-facing MCP API references, design notes, and debugging guides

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

<div align="center">

# me.things v2

**Turn your Android phone into a self-contained autonomous AI agent & robot brain.**

[![Website](https://img.shields.io/badge/Website-methings.org-22d3ee?style=for-the-badge&logo=cloudflare&logoColor=white)](https://methings.org/)
[![Download APK](https://img.shields.io/badge/Download-Latest%20APK-2563eb?style=for-the-badge&logo=android&logoColor=white)](https://methings.org/)
[![Platform](https://img.shields.io/badge/Android-14%2B%20(16KB%20Ready)-34d399?style=for-the-badge&logo=android&logoColor=white)](#quick-start)
[![Kotlin](https://img.shields.io/badge/Kotlin-JVM%20%2F%20Android-7f52ff?style=for-the-badge&logo=kotlin&logoColor=white)](#build-from-source)

[Download & Releases](https://methings.org/) · [Quick Start](#quick-start) · [Capabilities](#key-capabilities) · [`me.me` Device Mesh](#meme-multi-device-e2ee-mesh) · [`me` CLI](#me-terminal-cli) · [Architecture](#architecture) · [Build from Source](#build-from-source)

<br />

<img src="cloudflare/update-worker/src/assets/screenshots/desktop_remote.jpg" alt="me.things v2 E2EE Remote Web UI with Agent Chat and docked xterm.js Linux Terminal" width="840" />

<sub><i>Real unedited desktop browser view over Zero-Knowledge E2EE Remote Relay — Agent Chat inspecting USB-C ESP32 &amp; live Android sensors on the left, full-color <code>btop</code> inside the phone's Debian AVF VM via docked <code>xterm.js</code> on the right.</i></sub>

</div>

---

**me.things v2** is a self-hosted, standalone Android 14+ agent environment (16KB page-size aligned for Android 15–17) that unifies **Built-in Standalone Wireless ADB**, a **4-step In-App Easy Setup Wizard**, **Zero-Knowledge E2EE Remote Web UI**, **`me.me` multi-device E2EE mesh** (same-LAN direct + relay fallback), **agent-surviving OTA self-updates**, a **docked `xterm.js` Linux Terminal + `me` CLI**, **Linux VM File Browser / Editor & E2EE Local Port Preview**, **150+ native Android MCP tools**, **hands-free Voice Chat**, **Interactive Fullscreen AI HTML Apps**, **ARCore 6-DoF SLAM**, **USB-Serial / MicroPython / Arduino / RP2040 UF2 flashing & rootless USB Ethernet (CDC-ECM)**, and **QuickJS + Android AICore** inside a single Android app.

---

## Quick Start

1. Download and install the latest APK directly on your Android 14+ phone from **[https://methings.org/](https://methings.org/)**.
2. Open **me.things v2** and tap **Easy Setup** right on the Agent screen.
3. Follow the built-in 4-step wizard:
   - **Step 1 — Built-in Wireless ADB**: Pair once with Android Wireless Debugging via notification inline-reply (standalone on-device SPAKE2 + TLS 1.3).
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
| **`me.me` Multi-Device E2EE Mesh** | Pair multiple Android phones by scanning a one-time QR with the stock Camera app (verified Android App Links) and confirming a **6-digit verification code (SAS)** on both screens. Uses **same-LAN E2EE direct** (mDNS/NSD) on Wi-Fi with automatic **Zero-Knowledge E2EE Relay fallback** anywhere on the internet. Address devices via `@handle` mentions in chat or `peer_*` MCP tools, with per-device permission scopes (`Chat only` / `Safe` / `Full`), automatic `@handle` & display-name sync, and instant key revocation. |
| **Zero-Knowledge E2EE Remote Web UI** | Access your phone from any PC or tablet browser via `AES-256-GCM` relay (`https://methings.org/r/...`) powered by **Cloudflare Durable Objects WebSocket Hibernation** — decryption keys stay strictly in the URL `#fragment` and never touch the server. Supports TTL presets (`30m` / `2h` / `8h` / Unlimited), persistence across restarts & OTA updates, custom **Device Name**, chunked 25 MB uploads with live progress, auto-reload on update, and LAN QR pairing. |
| **Agent-Surviving OTA & Wireless ADB** | Standalone on-device SPAKE2 + TLS 1.3 Wireless ADB client (`uid=2000`, `adb_exec`) powers SHA-256 verified silent self-updates that revive automatically even while locked. **External Linux CLI agents stay running across APK restarts** (with MCP proxy retry and active-turn resume), while non-resumable hardware tasks (Voice Chat, Video/Audio Recording, UF2 Flash, USB Serial, SLAM, USB Ethernet) safely defer the install with an optional **Force Interrupt & Update** control. |
| **Unified Activity Rail & Docked Workspace** | Permanent activity rail across mobile and desktop, resizable docked sidebar on wide screens, clean borderless chat header with status popover, and on-demand right-pane tabs: interactive **`xterm.js` Linux Terminal** (`btop`, `vim`, `esptool`), **Linux Files** (syntax-highlighted `View`/`Edit` incl. `.ino`/C++), **JS Scripts**, **Web Port Preview** (`/proxy/<port>/` over E2EE), **Camera**, **Android Screen** (live view with remote tap & swipe), and **SLAM Map**. |
| **150+ Local MCP Device Tools** | Full Android control: `camera_capture`, `camera_record_video` (H.264/AAC MP4), `audio_record` (M4A), `device_state`, volume/ringer/media controls, clipboard, recent photos, **BLE GATT** scan/connect/read/write, **Accessibility** screen tree & gestures, **`peer_*` multi-device mesh tools**, and persistent **Event Triggers** (notification, battery, power, Wi-Fi, USB). |
| **Hands-Free Voice Chat (Web & Android)** | Works seamlessly both in **PC browsers over E2EE Relay** (using browser mic & speaker) and **natively on Android** (on-device `SpeechRecognizer` + `TextToSpeech` with inline live status bar — no blocking popups). Supports independent speech language (`ja-JP` / `en-US`), up to **4.0×** playback speed, sentence-level streaming TTS, one-tap interrupt, and saved preferences. See [speech tools](user/docs/api/voice.md). |
| **Modern Multimodal Chat & Dynamic Models** | Clean pill composer with integrated Agent + Model picker, **`@` mention autocomplete** (CLIs & paired `me.me` phones), **drag-and-drop & clipboard paste attachments** (up to 25 MB), **per-chat agent & model persistence**, **live model discovery** (Antigravity & Codex), **PC browser CLI sign-in** (Device Code & localhost callback forwarding), fullscreen AI HTML apps (`ui_app_*`), inline audio/video & source previews, Mermaid diagrams, timeline metadata, and per-browser Dark/Light themes. |
| **Arduino, MicroPython, RP2040 & USB Ethernet** | First-class `usb-serial-for-android` (`CP210x`, `CH34x/CH9102`, `FTDI`, native `CDC-ACM`), MicroPython Raw REPL, an isolated **RFC2217 serial bridge** (Termux & Android Linux Terminal AVF) to compile & flash Arduino/ESP32 firmware from the phone, **RP2040 / RP2350 PICOBOOT UF2 flashing** (`usb_rp2_flash_uf2`), plus a rootless **userspace USB Ethernet (CDC-ECM) VpnService bridge** (DHCPv4/ARP/subnet-only TUN) for TinyUSB/RP2040 network devices. |
| **ARCore 6-DoF SLAM, QuickJS & AICore** | Real-time 2D occupancy grid, geo-tagged photo keyframes, correlative scan matching, deferred SE(2) submap merging, on-device ES2023+ QuickJS scripts with native Bitmap CV, and optional offline **Android AICore (Gemini Nano)** inference. |

---

## `me.me` (Multi-Device E2EE Mesh)

Connect multiple Android phones running **me.things v2** into a private, zero-knowledge peer mesh:

1. **QR-only physical pairing**: Tap **Show Pairing QR** inside **Settings → me.me** on one phone and scan it with the other phone's stock Camera app (opens **me.things v2** directly via verified Android App Links). Closing the QR modal immediately revokes the one-time invite key.
2. **6-digit verification code (SAS) & explicit approval**: Both phones independently derive the same 6-digit code (`NNN-NNN`). The receiving phone confirms the code and picks the initial permission level (**`Chat only`**, **`Safe`** [default], or **`Full`**) before issuing independent per-direction AES-256-GCM keys.
3. **Same-LAN direct + E2EE relay fallback**: Peers on the same Wi-Fi automatically discover each other via mDNS/NSD and talk over direct local E2EE HTTP (zero relay quota, low latency), falling back transparently to the Zero-Knowledge E2EE Relay whenever away from home.
4. **`@handle` mentions & multi-device agent tools**:
   - Type **`@pixel9a take a photo`** in Chat to message a paired phone directly (any captured photo is rendered inline in your chat).
   - Mentioning `@pixel9a` mid-sentence lets your local agent coordinate across phones via **`peer_list`**, **`peer_status`**, **`peer_tool`**, **`peer_chat`**, and **`peer_file_send`**.
   - Editing your device's display name or `@handle` automatically syncs to paired peers (with automatic collision disambiguation and local nickname protection).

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
me tool peer_list

# Everyday shortcuts
me status                                     # App version, CLI, network & ADB
me state                                      # Battery, screen, volume, media
me notify -t "Build" "Compilation finished!"  # Android notification
echo "hello" | me clip                        # Sync Android clipboard
me photo out.jpg                              # Capture device camera photo
```

---

## Architecture

**me.things v2** runs completely self-contained on an unrooted Android 14+ phone (with full 16KB ELF page-size alignment), coordinating **Built-in Wireless ADB**, **Android Linux Terminal (AVF) or Termux (Ubuntu proot)**, **Zero-Knowledge E2EE Remote Relay & `me.me` Same-LAN Direct Mesh**, and **USB-C OTG hardware**:

<p align="center">
  <img src="docs/architecture.svg" alt="me.things v2 System Architecture" width="900" />
</p>

### Repository Layout

- [`android/`](android/) — Android 14+ application (Kotlin, Jetpack Compose, modular WebView UI in `app/src/main/web/` & Easy Setup Wizard, 150+ MCP tools, `me.me` PeerMesh + Same-LAN NSD transport, ARCore, QuickJS, Built-in Wireless ADB, E2EE Relay Client, RFC2217 / PICOBOOT / CDC-ECM USB stack, `me_cli.py`, AICore)
- [`cloudflare/update-worker/`](cloudflare/update-worker/) — Cloudflare Worker + Durable Objects (WebSocket Hibernation) hosting [`https://methings.org/`](https://methings.org/), Zero-Knowledge E2EE Remote Relay (`/r/<sid>/`), `me.me` App Links (`/.well-known/assetlinks.json`, `/m/pair`), `/latest.json`, `/releases/*.apk`, `/install.ps1`, and `/install.sh`
- [`scripts/`](scripts/) — Cross-platform PC ADB auto-installers (`install.ps1`, `install.sh`), release publisher (`publish_release.ps1`), and bundled Web UI test suite (`web_ui.test.cjs`)
- [`user/docs/api/`](user/docs/api/) & [`docs/`](docs/) — Agent-facing MCP API references, design notes, architecture diagram, and debugging guides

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

> **Tip:** Default builds pack `arm64-v8a`. To install on an `x86_64` Android emulator, pass `-PabiFilters=x86_64`.

### Publishing an OTA Release

```powershell
# Uploads the built debug APK to https://methings.org/ and updates latest.json
powershell -ExecutionPolicy Bypass -File .\scripts\publish_release.ps1 -Notes "Release notes"
```

---

<div align="center">
  <sub>Visit <a href="https://methings.org/">methings.org</a> for the latest APK and setup guide.</sub>
</div>

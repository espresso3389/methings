<div align="center">

# me.things v2

**Turn your Android phone into a self-contained autonomous AI agent & robot brain.**

[![Website](https://img.shields.io/badge/Website-methings.org-22d3ee?style=for-the-badge&logo=cloudflare&logoColor=white)](https://methings.org/)
[![Download APK](https://img.shields.io/badge/Download-Latest%20APK-2563eb?style=for-the-badge&logo=android&logoColor=white)](https://methings.org/)
[![Platform](https://img.shields.io/badge/Android-14%2B%20(16KB%20Ready)-34d399?style=for-the-badge&logo=android&logoColor=white)](#quick-start)
[![Kotlin](https://img.shields.io/badge/Kotlin-JVM%20%2F%20Android-7f52ff?style=for-the-badge&logo=kotlin&logoColor=white)](#build-from-source)

[Download & Releases](https://methings.org/) · [Quick Start](#quick-start) · [Capabilities](#key-capabilities) · [`me.me` Device Mesh](#meme-multi-device-e2ee-mesh) · [`me` CLI](#me-terminal-cli) · [Architecture](#architecture) · [Build from Source](#build-from-source)

<br />

<img src="cloudflare/update-worker/src/assets/screenshots/desktop_remote.jpg" alt="me.things v2 End-to-End Encrypted Remote Web UI on desktop" width="840" />

<sub><i>Real unedited desktop browser view over End-to-End Encrypted Remote Access — controlling an Android phone, its USB-C hardware, sensors, and built-in Linux terminal directly from a PC browser.</i></sub>

</div>

---

**me.things v2** is a self-hosted, standalone Android 14+ agent environment that brings together **Zero-Knowledge E2EE Remote Access**, **`me.me` multi-device E2EE mesh**, **agent-surviving OTA self-updates via Built-in Wireless ADB**, **150+ native Android MCP tools**, **hands-free Voice Chat**, **Interactive Fullscreen AI HTML Apps**, **ARCore 6-DoF SLAM**, **USB-Serial / MicroPython / Arduino / RP2040 UF2 flashing & rootless USB Ethernet (CDC-ECM)**, and **Android Linux Terminal (AVF) / Termux + `me` CLI + QuickJS + Android AICore** inside a single Android app.

---

## Quick Start

1. Download and install the latest APK directly on your Android 14+ phone from **[https://methings.org/](https://methings.org/)**.
2. Open **me.things v2** and tap **Easy Setup** right on the Agent screen.
3. Follow the built-in 4-step wizard:
   - **Step 1 — Built-in Wireless ADB**: Pair once with Android Wireless Debugging via notification inline-reply (standalone on-device Wireless ADB).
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
| **Zero-Knowledge E2EE Remote Web UI** | Access and control your phone from any PC or tablet browser over end-to-end encryption — the relay server never sees your keys or data. Supports drag-and-drop file uploads up to 25 MB, custom device names, flexible session lifetimes (up to unlimited), automatic reconnect across restarts & OTA, and LAN QR access. |
| **`me.me` Multi-Device E2EE Mesh** | Pair multiple Android phones by scanning a one-time QR with the stock Camera app and confirming a **6-digit verification code (SAS)** on both screens. Uses **same-LAN E2EE direct** on Wi-Fi with automatic **E2EE Relay fallback** anywhere else. Address devices via `@handle` mentions in chat or `peer_*` MCP tools, with per-device permission scopes (`Chat only` / `Safe` / `Full`), automatic `@handle` & display-name sync, and instant key revocation. |
| **Agent-Surviving OTA & Wireless ADB** | Standalone on-device Wireless ADB powers silent self-updates that revive even while locked. External Linux CLI agents stay alive across APK restarts, while active hardware tasks safely defer updates with an optional Force Interrupt override. |
| **150+ Local MCP Device Tools** | Full Android control: `camera_capture`, `camera_record_video` (H.264/AAC MP4), `audio_record` (M4A), `device_state`, volume/ringer/media controls, clipboard, recent photos, **BLE GATT** scan/connect/read/write, **Accessibility** screen tree & gestures, **`peer_*` multi-device mesh tools**, and persistent **Event Triggers** (notification, battery, power, Wi-Fi, USB). |
| **Hands-Free Voice Chat & Multimodal Chat** | Talk hands-free from PC browsers or natively on Android (`ja-JP` / `en-US`, up to **4.0×** playback speed, sentence-level streaming TTS, one-tap interrupt). Includes `@` mention autocomplete (CLIs & paired `me.me` phones), drag-and-drop & clipboard paste attachments (up to 25 MB), per-chat agent/model memory, live model discovery, PC browser CLI sign-in, and fullscreen AI HTML apps. See [speech tools](user/docs/api/voice.md). |
| **Arduino, MicroPython, RP2040 & USB Ethernet** | First-class `usb-serial-for-android` (`CP210x`, `CH34x/CH9102`, `FTDI`, native `CDC-ACM`), MicroPython Raw REPL, an isolated **RFC2217 serial bridge** (Termux & Android Linux Terminal AVF) to compile & flash Arduino/ESP32 firmware from the phone, **RP2040 / RP2350 PICOBOOT UF2 flashing** (`usb_rp2_flash_uf2`), plus a rootless **userspace USB Ethernet (CDC-ECM) VpnService bridge** for TinyUSB/RP2040 network devices. |
| **ARCore 6-DoF SLAM** | Real-time 2D occupancy grid, geo-tagged photo keyframes, correlative scan matching, and deferred SE(2) submap merging. |
| **Linux Terminal (AVF), Termux, `me` CLI & QuickJS** | Run Antigravity CLI, Claude Code, or OpenAI Codex in Android Linux Terminal or Termux Ubuntu with the auto-installed **`me` CLI** (`~/.local/bin/me`) to chat, send files, or invoke Android MCP tools from bash — plus ES2023+ QuickJS scripts with Bitmap CV and optional offline **Android AICore (Gemini Nano)** inference. |

---

## `me.me` (Multi-Device E2EE Mesh)

Connect multiple Android phones running **me.things v2** into a private, zero-knowledge peer mesh:

1. **QR-only physical pairing**: Tap **Show Pairing QR** inside **Settings → me.me** on one phone and scan it with the other phone's stock Camera app (opens **me.things v2** directly via verified Android App Links). Closing the QR modal immediately revokes the one-time invite key.
2. **6-digit verification code (SAS) & explicit approval**: Both phones independently derive the same 6-digit code (`NNN-NNN`). The receiving phone confirms the code and picks the initial permission level (**`Chat only`**, **`Safe`** [default], or **`Full`**) before issuing independent per-direction encryption keys.
3. **Same-LAN direct + E2EE relay fallback**: Peers on the same Wi-Fi automatically discover each other locally for low-latency direct E2EE communication, falling back transparently to the E2EE Relay anywhere else.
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

**me.things v2** runs completely self-contained on an unrooted Android 14+ phone (16KB page-size aligned), coordinating **Built-in Wireless ADB**, **Android Linux Terminal (AVF) or Termux (Ubuntu)**, **Zero-Knowledge E2EE Remote Access & `me.me` Device Mesh**, and **USB-C OTG hardware**:

<p align="center">
  <img src="docs/architecture.svg" alt="me.things v2 System Architecture" width="900" />
</p>

### Repository Layout

- [`android/`](android/) — Android 14+ application (Kotlin, Jetpack Compose, modular WebView UI in `app/src/main/web/` & Easy Setup Wizard, 150+ MCP tools, `me.me` PeerMesh + Same-LAN transport, ARCore, QuickJS, Built-in Wireless ADB, E2EE Relay Client, RFC2217 / PICOBOOT / CDC-ECM USB stack, `me_cli.py`, AICore)
- [`cloudflare/update-worker/`](cloudflare/update-worker/) — Cloudflare Worker + Durable Objects hosting [`https://methings.org/`](https://methings.org/), Zero-Knowledge E2EE Remote Relay (`/r/<sid>/`), `me.me` App Links (`/.well-known/assetlinks.json`, `/m/pair`), `/latest.json`, `/releases/*.apk`, `/install.ps1`, and `/install.sh`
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

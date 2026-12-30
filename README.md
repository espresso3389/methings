<div align="center">

# me.things v2

**From *methinks* to *me.things* — an autonomous Android 14+ AI agent & robot brain that acts directly on your real-world *things*.**

[![Website](https://img.shields.io/badge/Website-methings.org-22d3ee?style=for-the-badge&logo=cloudflare&logoColor=white)](https://methings.org/)
[![Download APK](https://img.shields.io/badge/Download-Latest%20APK-2563eb?style=for-the-badge&logo=android&logoColor=white)](https://methings.org/)
[![Platform](https://img.shields.io/badge/Android-14%2B-34d399?style=for-the-badge&logo=android&logoColor=white)](#quick-start)
[![Kotlin](https://img.shields.io/badge/Kotlin-JVM%20%2F%20Android-7f52ff?style=for-the-badge&logo=kotlin&logoColor=white)](#build-from-source)

[Download & Releases](https://methings.org/) · [Philosophy](#philosophy) · [Quick Start](#quick-start) · [Capabilities](#key-capabilities) · [`me.me` Device Mesh](#meme-multi-device-e2ee-mesh) · [`me` CLI](#me-terminal-cli) · [Architecture](#architecture) · [Self-Changing Build](#a-methings-that-changes-itself-experimental) · [Build from Source](#build-from-source)

<br />

<img src="cloudflare/update-worker/src/assets/screenshots/desktop_remote.jpg" alt="me.things v2 End-to-End Encrypted Remote Web UI on desktop" width="840" />

<sub><i>Real unedited desktop browser view over End-to-End Encrypted Remote Access — controlling an Android phone, its live status, sensors, storage health, <code>me.me</code> paired devices, and built-in Linux terminal directly from a PC browser.</i></sub>

</div>

---

**me.things v2** is a self-hosted, standalone Android 14+ agent environment that brings together **Zero-Knowledge E2EE Remote Access**, **`me.me` multi-device E2EE mesh, remote chat & cross-device session handoff**, **multi-session concurrent execution**, **unified portable HTML, Linux & native Android app packages (`.mtapp.zip` / APK)**, **GitHub CLI (`gh`), signed hybrid Issue tracking & non-blocking `browser_device_auth`**, **automatic agent-surviving OTA self-updates & on-demand Linux wake via Built-in Wireless ADB**, **Storage & I/O Health Guard and Encrypted Backup & Restore**, **140+ native Android MCP tools (including scheduled triggers & safety-guarded UI automation)**, **offline-first hands-free Voice Chat (`tinyasr` / `tinylid` / `kome-tts`, native & browser WASM)**, **ARCore 6-DoF SLAM**, **USB-Serial / MicroPython / Arduino / RP2040 UF2 flashing & rootless USB Ethernet (CDC-ECM)**, and **Android Linux Terminal (AVF) / Termux + `me` CLI + QuickJS + Android AICore** inside a single Android app.

---

## Philosophy

- **`methinks` -> `me.things`**: Coined from the archaic English word *methinks* (*thinks* -> *things*), **me.things** goes beyond thinking and chat advice to act directly on the user's real-world *things* — cameras, sensors, USB-C peripherals, microcontrollers, robots, local Linux tools, and personal apps — under personal sovereignty (`me.`).
- **`meme` x `me.me`**: Coined from *meme* layered with *me to me*, **`me.me`** lets apps, files, device memory, and live sessions propagate organically across your own devices over a private zero-knowledge mesh, adapting cleanly to each device's hardware and explicit boundaries.

See [`docs/PHILOSOPHY.md`](docs/PHILOSOPHY.md) for the full design compass.

---

## Quick Start

1. Download and install the latest APK directly on your Android 14+ phone from **[https://methings.org/](https://methings.org/)**.
2. Open **me.things v2** and tap **Easy Setup** right on the Agent screen.
3. Follow the built-in 4-step wizard:
   - **Step 1 — Built-in Wireless ADB**: Pair once with Android Wireless Debugging via notification inline-reply (standalone on-device Wireless ADB).
   - **Step 2 — Environment & AI Harnesses**: Choose **Termux (Ubuntu)** or **Android Linux Terminal (AVF)** (automatically shown on AVF-capable devices), and check one or more AI CLI harnesses (**Antigravity CLI**, **Claude Code**, **OpenAI Codex**).
   - **Step 3 — Automatic Setup & Permissions**: Automatically grants Android permissions (Camera, Mic, Location, Bluetooth, Photos, Accessibility, Notification Listener, battery whitelist, and Phantom Process Killer fixes); automates Android Linux Terminal (AVF) bootstrap or installs Termux + Ubuntu; and installs your selected CLIs with a live progress log.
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
| **Zero-Knowledge E2EE Remote Web UI** | Access and control your phone from any PC or tablet browser over end-to-end encryption — the relay server never sees your keys or data. Supports drag-and-drop file uploads up to 25 MB, transparent E2EE media proxying inside HTML apps, touch pinch-zoom/pan fullscreen image lightbox, custom device names, flexible session lifetimes (up to unlimited), automatic reconnect across restarts & OTA, and LAN QR access. |
| **`me.me` Multi-Device Mesh, Remote Chat & Session Handoff** | Pair multiple Android phones via stock-camera QR and a **6-digit verification code (SAS)**. Uses **same-LAN E2EE direct** on Wi-Fi with automatic **E2EE Relay fallback**. Browse and operate paired phones' chats, tools, Brain, and Settings directly from the unified sidebar, summon specific sessions with `@handle#session_id` or parallel `@all`, carry **portable quote chips** across chats/devices, hand off live sessions across devices (**Push / Pull** with structured digest or AI summary, explicit device-boundary context, and artifact co-transfer), and transfer files or `.mtapp.zip` apps with timeline cards & notifications on the receiving phone. |
| **Multi-Session Concurrency & Portable App Packages** | Run multiple chat sessions simultaneously with per-session sidebar running/unread indicators and automatic hardware exclusion locks. Manage and inspect HTML apps, managed Linux-backed apps (explicit manifest/port metadata), and **native Android app packages (`kind="android"`)** through a unified **Apps & Scripts** hub and consistent artifact cards — with source viewer, clean source + APK `.mtapp.zip` export/import, Android Share, and `me.me` cross-device propagation. |
| **GitHub CLI (`gh`), Hybrid Issue Tracking & `browser_device_auth`** | 1-tap `gh` install and non-blocking OAuth Device Flow sign-in (`browser_device_auth` with Accessibility code auto-paste for `gh`, `codex`, `cf`, etc. — see [auth tools](user/docs/api/auth.md)). AI agents file issues with safe `methings-origin` + HMAC-signed `mt1` push-wakeup tokens and route notifications back to the originating session (or a dedicated session when missing). External comments stay strictly **read-only notification cards** with `closed_by` trust classification to prevent prompt injection. |
| **Automatic OTA, On-Demand Linux Wake & Wireless ADB** | Standalone on-device Wireless ADB powers **automatic OTA self-updates** (default ON, toggleable in Settings) that revive even while locked. External Linux CLI agents stay alive across APK restarts, active hardware tasks safely defer updates with an optional Force Interrupt override, and sleeping Android Linux Terminal (AVF) / Termux environments wake on demand via Wireless ADB or offline intent fallback. |
| **Storage, I/O Health & Encrypted Backup** | Protects device flash storage and disk space with real-time Android + Linux disk usage meters in Settings, Linux `/proc/<pid>/io` 5-minute write-burst detection, automatic log rotation, debounced background session persistence, startup hygiene, and safe or selective cleanup via Settings or MCP (`storage_health` / `storage_clean`). Includes native passphrase-encrypted **Backup & Restore** (PBKDF2 + AES-256-GCM, 7-day undo, optional `me.me` identity transfer) that keeps passphrases out of WebView and agents. See [storage tools](user/docs/api/storage.md) and [backup guide](docs/BACKUP.md). |
| **140+ Local MCP Device Tools** | Full Android control: `camera_capture`, `camera_record_video` (H.264/AAC MP4), `audio_record` (M4A), `device_state`, volume/ringer/media controls, clipboard, recent photos, **BLE GATT** scan/connect/read/write, **UI Automation & Safety Guards** (`screen_tree`, `ui_batch`, `ui_gesture`, Keystore `ui_unlock`, one-tap pause, app allowlist/blocklist, password/self-UI/lock-screen protection — see [UI tools](user/docs/api/ui.md)), **`peer_*` multi-device mesh tools**, **`github_issue_*` tools**, **`browser_device_auth`**, **`storage_health` / `storage_clean`**, in-task browser & `app_bring_to_front`, and persistent **Scheduled & Event Triggers** (one-shot/recurring time schedules, notification, battery, power, Wi-Fi, USB). |
| **Offline-First Hands-Free Voice & Rich Multimodal Chat** | Talk hands-free from PC browsers or natively on Android (`ja-JP` / `en-US`, up to **4.0×** playback speed, sentence-level streaming TTS, one-tap interrupt) with in-chat microphone consent cards. Bundles offline Japanese TTS (**`kome-tts`** / `kome-mio`) and on-demand offline STT (**`tinyasr`**) plus offline audio file transcription & 78-language detection (**`tinylid`**) — both natively on Android and via **WebAssembly** inside remote browsers. Includes 2-step keyboard `@` mention picker with recent summons, auto-linked URLs (skipping code spans/blocks) with SSRF-safe **OGP link preview cards**, drag-and-drop & clipboard paste attachments (up to 25 MB), format-specific file SVG badges with extension pills, per-chat agent/model memory, live model discovery, rich Markdown previews, and single-host exclusive **AI HTML apps** with mirrored host handoff banner. See [speech tools](user/docs/api/voice.md). |
| **Arduino, MicroPython, RP2040 & USB Ethernet** | First-class `usb-serial-for-android` (`CP210x`, `CH34x/CH9102`, `FTDI`, native `CDC-ACM`), MicroPython Raw REPL, an isolated **RFC2217 serial bridge** (Termux & Android Linux Terminal AVF) to compile & flash Arduino/ESP32 firmware from the phone, **RP2040 / RP2350 PICOBOOT UF2 flashing** (`usb_rp2_flash_uf2`), plus a rootless **userspace USB Ethernet (CDC-ECM) VpnService bridge** for TinyUSB/RP2040 network devices. |
| **ARCore 6-DoF SLAM** | Real-time 2D occupancy grid, geo-tagged photo keyframes, correlative scan matching, and deferred SE(2) submap merging. |
| **Linux Terminal (AVF), Termux, `me` CLI & On-Device/CI APK Builds** | Run Antigravity CLI, Claude Code, or OpenAI Codex in Android Linux Terminal or Termux Ubuntu with the auto-installed **`me` CLI** (`~/.local/bin/me`) to chat, send files, invoke Android MCP tools, build standalone mini Android APKs on-device in seconds (`me apk setup/init/build`), or download isolated branch builds from GitHub Actions (`me apk actions`) — plus ES2023+ QuickJS scripts with Bitmap CV and optional offline **Android AICore (Gemini Nano)** inference. |

---

## `me.me` (Multi-Device E2EE Mesh)

Inspired by *meme* — ideas, apps, and context that replicate and adapt from host to host — **`me.me`** connects multiple Android phones running **me.things v2** into a private, zero-knowledge peer mesh:

1. **QR-only physical pairing**: Tap **Show Pairing QR** inside **Settings → me.me** on one phone and scan it with the other phone's stock Camera app (opens **me.things v2** directly via verified Android App Links). Closing the QR modal immediately revokes the one-time invite key.
2. **6-digit verification code (SAS) & explicit approval**: Both phones independently derive the same 6-digit code (`NNN-NNN`). The receiving phone confirms the code and picks the initial permission level (**`Chat only`**, **`Safe`** [default], or **`Full`**) before issuing independent per-direction encryption keys.
3. **Same-LAN direct + E2EE relay fallback**: Peers on the same Wi-Fi automatically discover each other locally for low-latency direct E2EE communication, falling back transparently to the E2EE Relay anywhere else.
4. **Remote Chat, `@handle#session_id` Mentions & Portable Quotes**:
   - Open any paired phone's chats, tools, Brain, or Settings directly from the unified sidebar (distinct amber remote chrome shows which device you're controlling).
   - Type **`@pixel9a take a photo`** for direct peer routing, **`@pixel9a#session_id`** to summon a specific conversation, or **`@all`** for parallel multi-device broadcast (captured photos and `peer_file_send` attachments render inline automatically).
   - Use **Quote** on any message to carry a compact **portable quote chip** (with optional surrounding context or photo) into another chat or another device without bloating context.
   - Configure per-device **System Prompt** and **Long-Term Memory** in the **Brain** view. Editing your device's display name or `@handle` syncs automatically across paired phones.
5. **Cross-Device Session Handoff & Portable App Propagation**:
   - **Push or Pull** a live session from one phone to another with an instant structured digest or AI-generated summary, explicit device-boundary metadata (highlighting Linux environment and hardware differences), and optional artifact co-transfer.
   - Propagate HTML, Linux-backed, or native Android app packages (`.mtapp.zip`) to paired phones — the receiving device automatically shows a timeline card and Android notification when an app arrives.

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

# Build & install standalone mini Android APKs on-device in seconds (Route A)
me apk setup                                  # One-time ~500 MB ARM64 Mini-SDK
me apk init /tmp/clock com.methings.clock "Desk Clock"
me apk build /tmp/clock --install --launch

# Download a branch APK for a clean test device (Route B)
me apk actions --branch exp/my-feature

# Stream & install any local APK from Linux VM via Wireless ADB
me apk install /tmp/app-debug.apk --launch

# Let a me.things installed by the bootstrap build itself (experimental, see docs/BOOTSTRAP.md)
me apk self setup && me apk self build
me apk self build --bootstrap                 # The bootstrap itself, to start from the phone alone

# Everyday shortcuts
me status                                     # App version, CLI, network & ADB
me state                                      # Battery, screen, volume, media
me notify -t "Build" "Compilation finished!"  # Android notification
echo "hello" | me clip                        # Sync Android clipboard
me photo out.jpg                              # Capture device camera photo
```

---

## Architecture

**me.things v2** runs completely self-contained on an unrooted Android 14+ phone, coordinating **Built-in Wireless ADB**, **Android Linux Terminal (AVF) or Termux (Ubuntu)**, **Zero-Knowledge E2EE Remote Access & `me.me` Device Mesh**, and **USB-C OTG hardware**:

<p align="center">
  <img src="docs/architecture.svg" alt="me.things v2 System Architecture" width="900" />
</p>

### Repository Layout

- [`android/`](android/) — Android 14+ application (Kotlin, Jetpack Compose, modular WebView UI in `app/src/main/web/` & Easy Setup Wizard, 140+ MCP tools, multi-session runner & hardware locks, `me.me` PeerMesh + Same-LAN transport + session handoff, Storage & I/O Health Guard, Encrypted Backup & Restore, automatic OTA updater, ARCore, QuickJS, Built-in Wireless ADB, E2EE Relay Client, RFC2217 / PICOBOOT / CDC-ECM USB stack, `me_cli.py`, AICore), native speech libraries (`native/kome-tts`, `native/tinyasr`), and the experimental [`bootstrap/`](android/bootstrap/) companion app
- [`.github/workflows/`](.github/workflows/) — Branch tests with disposable development keys and [agent-triggered release signing](docs/RELEASE.md)
- [`cloudflare/update-worker/`](cloudflare/update-worker/) — Cloudflare Worker + Durable Objects hosting [`https://methings.org/`](https://methings.org/), Zero-Knowledge E2EE Remote Relay (`/r/<sid>/`), signed GitHub Issue push-wakeup webhook (`/webhook/github`), `me.me` App Links (`/.well-known/assetlinks.json`, `/m/pair`), `/latest.json`, `/releases/*.apk`, `/install.ps1`, and `/install.sh`
- [`scripts/`](scripts/) — Cross-platform PC ADB auto-installers (`install.ps1`, `install.sh`), OTA publisher (`publish_release.mjs`), Windows recovery publisher (`publish_release.ps1`), and bundled Web UI test suite (`web_ui.test.cjs`)
- [`user/docs/api/`](user/docs/api/) & [`docs/`](docs/) — Agent-facing MCP API references (`auth.md`, `chat.md`, `storage.md`, `ui.md`, `usb.md`, `voice.md`), design philosophy ([`PHILOSOPHY.md`](docs/PHILOSOPHY.md)), backup & restore ([`BACKUP.md`](docs/BACKUP.md)), experimental bootstrap ([`BOOTSTRAP.md`](docs/BOOTSTRAP.md)), signing & OTA ([`RELEASE.md`](docs/RELEASE.md)), architecture diagram, and debugging guide ([`DEBUGGING.md`](docs/DEBUGGING.md))

---

## A me.things That Changes Itself (Experimental)

me.things can build apps for you. It can also rebuild itself. Tell your agent what you would like to be different about me.things, and it edits the source code, builds a new version on the phone, and moves into it. The conversation continues where it left off, in the app you asked for.

### How it works

Android only accepts an update signed with the same key as the installed app. The official me.things is signed by this project, so nobody else can update it. A me.things of your own is signed with a key that is created on your phone and never leaves it.

A small companion app, the **bootstrap**, keeps that key and looks after me.things from the outside:

1. **Install:** it signs each new version, saves a copy of your data, and installs the update.
2. **Watch:** it checks that the new version starts.
3. **Rescue:** if it does not start, the bootstrap restores the last working version and tells the agent what went wrong, so that it can try again.

Your own me.things also receives official releases, as long as you have not changed it yourself. It can take over the data of the official app, and hand it back if you change your mind.

### What you need

| To | You need |
| --- | --- |
| Use it | A phone with Android 14 or later |
| Build on the phone | 12 GB of RAM recommended, 8 GB is tight, and 5 GB of free storage. A computer is not needed |
| Build on a computer instead | JDK 21 and the Android SDK |

### Before you try it

This is an experiment for people who enjoy taking their tools apart. Once Easy Setup is complete, updates install automatically, including versions your agent has written and no person has reviewed. You can turn automatic updates off in the bootstrap and approve each version yourself. The bootstrap detects a version that fails to start, but not one that starts and then misbehaves, so keep a backup of anything you cannot replace.

For everyday use, we recommend the official app from [methings.org](https://methings.org/).

To start, ask your agent in the official app: "Make me a me.things of my own." It builds the bootstrap on the phone and tells you what to press next.

**[Get started with your own me.things →](docs/BOOTSTRAP.md#build-and-install-it-yourself)**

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

Rehearse an OTA release on Linux without changing the live version.

```bash
gh workflow run sign-release.yml --repo espresso3389/methings --ref main -f ota=check
```

Push a new `v<versionName>` tag on the current main commit to publish OTA.
GitHub Actions sets the Android version at build time. No source edit is needed.
See [Android signing and OTA](docs/RELEASE.md) for version checks and release notes.

---

<div align="center">
  <sub>Visit <a href="https://methings.org/">methings.org</a> for the latest APK and setup guide.</sub>
</div>

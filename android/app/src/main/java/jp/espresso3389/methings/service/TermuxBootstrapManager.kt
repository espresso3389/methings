package jp.espresso3389.methings.service

import android.app.KeyguardManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import jp.espresso3389.methings.device.AppFocusBrowserHelper
import jp.espresso3389.methings.device.LocalAdbController
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

enum class LinuxBackend(val id: String) {
    TERMUX("termux"),
    LINUX_TERMINAL("linux_terminal"),
}

enum class CliHarness(val id: String, val displayName: String, val subtitle: String) {
    ANTIGRAVITY("agy", "Antigravity CLI (agy)", "Google 公式バイナリ・最速導入"),
    CLAUDE("claude", "Claude Code (claude)", "Anthropic CLI・Node 22 自動導入"),
    CODEX("codex", "OpenAI Codex (codex)", "OpenAI CLI・Node 22 自動導入"),
}

enum class TermuxSetupStage {
    NEED_TERMUX,
    NEED_RUN_COMMAND_PERMISSION,
    NEED_EXTERNAL_APPS,
    NEED_BASE_UBUNTU,
    BOOTSTRAPPING,
    READY,
}

data class CliUpdateInfo(
    val cli: CliHarness,
    val currentVersion: String,
    val latestVersion: String,
    val hasUpdate: Boolean,
)

data class GitHubCliStatus(
    val installed: Boolean = false,
    val version: String = "",
    val authenticated: Boolean = false,
    val username: String = "",
    val gitName: String = "",
    val gitEmail: String = "",
    val defaultRepo: String = "espresso3389/methings",
    val autoReactOwner: Boolean = false,
    val installing: Boolean = false,
    val authenticating: Boolean = false,
    val deviceCode: String? = null,
    val authUrl: String? = null,
    val statusText: String = "",
    val errorText: String? = null,
)

data class TermuxStatus(
    val backend: LinuxBackend = LinuxBackend.TERMUX,
    val linuxTerminalInstalled: Boolean = false,
    val linuxTerminalReady: Boolean = false,
    val linuxTerminalInfo: String? = null,
    val avfConfigured: Boolean = false,
    val termuxInstalled: Boolean = false,
    val termuxVersion: String? = null,
    val runCommandGranted: Boolean = false,
    val externalAppsReady: Boolean = false,
    val baseUbuntuReady: Boolean = false,
    val installedClis: Set<CliHarness> = emptySet(),
    val authenticatedClis: Set<CliHarness> = emptySet(),
    val selectedCli: CliHarness = CliHarness.CLAUDE,
    val selectedModels: Map<CliHarness, String> = emptyMap(),
    val availableAgyModels: List<Pair<String, String>> = emptyList(),
    val availableCodexModels: List<Pair<String, String>> = emptyList(),
    val authenticatingCli: CliHarness? = null,
    val installingCli: CliHarness? = null,
    val checkingCli: CliHarness? = null,
    val checkingUpdates: Boolean = false,
    val cliVersions: Map<CliHarness, String> = emptyMap(),
    val cliUpdates: Map<CliHarness, CliUpdateInfo> = emptyMap(),
    val updatingQueue: List<CliHarness> = emptyList(),
    val healthResults: Map<CliHarness, Pair<Boolean, String>> = emptyMap(),
    val pendingAuthUrl: String? = null,
    val pendingDeviceCode: String? = null,
    val authCodeSubmitted: Boolean = false,
    val runningJobLabel: String? = null,
    val jobProgress: Int = 0,
    val busy: Boolean = false,
    val statusText: String = "",
    val errorText: String? = null,
    val downloadProgress: Int? = null,
    val github: GitHubCliStatus = GitHubCliStatus(),
) {
    val linuxReady: Boolean
        get() = when (backend) {
            LinuxBackend.LINUX_TERMINAL -> linuxTerminalReady
            LinuxBackend.TERMUX -> baseUbuntuReady
        }

    val stage: TermuxSetupStage
        get() = when (backend) {
            LinuxBackend.LINUX_TERMINAL -> when {
                !linuxTerminalReady -> TermuxSetupStage.NEED_BASE_UBUNTU
                else -> TermuxSetupStage.READY
            }
            LinuxBackend.TERMUX -> when {
                !termuxInstalled -> TermuxSetupStage.NEED_TERMUX
                !runCommandGranted -> TermuxSetupStage.NEED_RUN_COMMAND_PERMISSION
                !externalAppsReady -> TermuxSetupStage.NEED_EXTERNAL_APPS
                !baseUbuntuReady && runningJobLabel != null -> TermuxSetupStage.BOOTSTRAPPING
                !baseUbuntuReady -> TermuxSetupStage.NEED_BASE_UBUNTU
                else -> TermuxSetupStage.READY
            }
        }
}

/**
 * Modular Termux + Ubuntu (proot-distro) manager:
 * 1. Minimal base Ubuntu arm64 setup (fast).
 * 2. On-demand 1-click install, MCP auto-registration, 1-click OAuth login, and launch
 *    for Antigravity (agy), Claude Code (claude), and OpenAI Codex (codex).
 */
class TermuxBootstrapManager(private val context: Context) {

    companion object {
        const val TERMUX_PACKAGE = "com.termux"
        const val LINUX_TERMINAL_PACKAGE = "com.android.virtualization.terminal"
        const val AVF_RUNNER_PORT = 33395
        const val TERMUX_RUNNER_PORT = 33392
        const val AVF_PROXY_PORT = 33394
        const val AVF_HOST_PORT = 33390
        const val AVF_RUNNER_BASE = "http://127.0.0.1:$AVF_RUNNER_PORT"
        const val TERMUX_RUNNER_BASE = "http://127.0.0.1:$TERMUX_RUNNER_PORT"
        const val PERM_RUN_COMMAND = "com.termux.permission.RUN_COMMAND"
        const val ACTION_RUN_COMMAND = "com.termux.RUN_COMMAND"
        const val TERMUX_SERVICE = "com.termux.app.RunCommandService"
        const val MCP_URL = "http://127.0.0.1:33390/mcp"
        const val PROGRESS_URL = "http://127.0.0.1:33390/termux/progress"
        const val OPEN_URL_ENDPOINT = "http://127.0.0.1:33390/termux/open_url"
        const val CHAT_EVENT_URL = "http://127.0.0.1:33390/termux/chat_event"
        const val FAST_VISION_URL = "http://127.0.0.1:33390/termux/fast_vision_result"
        const val ATTACHMENTS_BASE_URL = "http://127.0.0.1:33390/attachments"
        const val TERMUX_SCRIPT_BASE_URL = "http://127.0.0.1:33390/termux/script"
        internal const val TERMUX_INLINE_SCRIPT_MAX_BYTES = 16_384
        // Existing installs get a changed me_cli.py or guide only with a new number. ShippedVersionsTest checks this.
        internal const val CURRENT_ME_CLI_VERSION = 8
        internal const val WORKSPACE_GUIDE_VERSION = "v2-robot-34"
        internal const val WORKSPACE_GUIDE_CONTENT = """<!-- methings-guide:v2-robot-34 -->
# me.things Android Robot & Device Agent Guide

You are running directly on an Android smartphone via **me.things MCP** (`http://127.0.0.1:33390/mcp`, server name: `methings`).

## Project & Reference Links
- **GitHub Repository (public, read-only unless user configures GitHub auth)**: `https://github.com/espresso3389/methings`
- **Agent-Facing API Docs**: `https://github.com/espresso3389/methings/tree/main/user/docs/api` (raw files: `https://raw.githubusercontent.com/espresso3389/methings/main/user/docs/api/<topic>.md`)
- **Website & Releases**: `https://methings.org/` (`https://methings.org/latest.json`)
- You can inspect source code, docs, or issues via `curl`, `git clone`, or GitHub REST API without authentication. Do not push or open issues/PRs unless the user explicitly asks and provides GitHub credentials (`gh auth login` / token).

## Multi-Participant Chat & Issue Reporting
- Messages arrive prefixed with `[From: @user]` (the human on Android) or `[From: @<peer_handle>]` (another paired `me.me` device).
- Do NOT mention `@dev` (there is no external `@dev` listener). If the user asks to report a bug, propose a feature, or submit feedback for `me.things`, use GitHub Issues via `gh issue create` (see below).

## Core Rules (Speed & Efficiency First!)
- **Zero-Friction Permissions & Features**: Call `device_capabilities_status` to check all Android permissions (`camera`, `accessibility`, `notifications`, `location`, `battery`, `post_notifications`, `overlay`, `install_packages`), Settings features (`remote_lan`, `remote_relay`, `wireless_adb`, `aicore`), and Samsung `auto_blocker`. If any required permission/feature is OFF (or `auto_blocker.enabled` is true on Galaxy), **call `request_user_action(target, reason)`** instead of telling the user to open Settings manually — it displays an inline 1-tap button directly in the chat!
- **Full App Control & UI Customization**: You can customize the app UI live via `ui_prefs_get` / `ui_customize` (light/dark/auto theme, language, accent color, font_scale, custom_css), embed any interactive Settings card directly in chat via `show_settings_card(card)` (`appearance`, `voice`, `remote`, `peers`, `adb`, `cli`, `github`, `aicore`, `permissions`, `ota`), inspect/manage chat sessions (`session_list/read/create/rename/delete`), inspect/manage CLI harnesses (`cli_status`, `cli_manage`), check app updates (`app_update_check`), and share files with source previews directly in chat (`chat_send_file`).
- **Doing things later**: `trigger_add(event="time", ...)` wakes you up in this chat at a time (`at`, `in_minutes`), or again and again (`days`, `every_minutes`). Use it for reminders, routines, and to check on something that takes long, instead of asking the user to call you back or waiting in your turn. The prompt arrives from `@schedule`; write it so that you understand it without remembering this moment. Each run costs the user agent quota, so repeat only what the user asked for, and remove it with `trigger_remove` when it is no longer needed. If nobody may be looking, report with `notify_user`.
- **Multi-Device Coordination (`me.me`)**: Every `me.me` device has a unique `@handle` (e.g. `@pixel9a`, `@pixel11pro`), shown in `[me.me identity: ... | paired peers: ...]`. Incoming requests from another phone arrive as `[From: @<handle>]`. Call `peer_list` to discover paired devices, `peer_status(peer)` to check online/battery state, `peer_tool(peer, tool, arguments)` to directly invoke hardware on another phone without LLM latency (e.g. `camera_capture` returns the remote JPEG straight to you, `tts_speak`, `sensor_read`, `usb_list`, `serial_write`), `peer_chat(peer, prompt, wait)` to collaborate with another phone's agent, and `peer_file_send(peer, path)` to transfer files. Also works inside `run_script` via `await tool("peer_tool", ...)`!
- **Always use `methings` MCP tools** for anything involving the phone, camera, sensors, TTS, UI automation, SLAM, M5Stack robot hardware, or user-attached images/files.
- **NEVER call `read_file` on images already returned by MCP tools!** Tools like `camera_capture`, `camera_stitch`, `robot_drive_leg`, `slam_map`, and `attachment_get` ALREADY deliver the JPEG image directly inside the MCP response. Calling `read_file` on `saved_path` wastes 20–45 seconds per turn!
- **Skip intermediate `update_steps` calls** during active robot search/driving — keep driving continuously and report once finished.
- **File & Image Exchange via MCP ONLY**:
  - When the user attaches an image or file in chat, call `attachment_get` to inspect it directly!
  - NEVER ask the user to place files in `/root/workspace/`, NEVER write temp user files into `/root/workspace/`, and NEVER include `file:///` links in your replies.
- **Outcome first**: Execute multi-step tasks autonomously from start to finish without stopping to ask for intermediate confirmation.
- **Browser Auth & Auto-Return**:
  - When a CLI supports a localhost OAuth callback (e.g. `cf auth login --no-device --no-browser`), prefer it so the user just taps Allow with zero code copy-paste.
  - For OAuth Device Flows (`gh auth login`, `cf auth login`, `aws sso login`, etc.), **never block a turn** on a 5-minute waiting shell command (that delays your chat reply until the code expires). Detach the CLI login (`setsid <cmd> > /tmp/auth.log 2>&1 < /dev/null &`), wait ~2s to read `/tmp/auth.log`, and call `browser_device_auth(cli_output=...)` (or `url` + `code`). It immediately copies the code, opens an in-task Chrome Custom Tab, and runs a background Accessibility watcher to auto-paste the one-time code (never clicking final Allow/Authorize buttons) without blocking chat. Call `app_bring_to_front(reason)` once sign-in completes.
- **Filing & Tracking GitHub Issues (`gh`)**: When the user asks to file a bug report, feature request, or issue against `me.things` (or another repo), check `gh auth status`. If `gh` is not installed or not signed in, call `show_settings_card("github")` so the user can install and sign in with 1 tap right in chat! Once signed in:
  1. Call `github_issue_footer()` first — it returns a safe public footer containing `methings-origin` and (when relay is available) an opaque HMAC-signed `mt1` push-wakeup token (NEVER exposes relay SID, E2EE keys, or access tokens).
  2. Create the issue with `gh issue create --repo <repo>` (default `espresso3389/methings` unless specified) with a clear title & description and the exact `footer` appended at the bottom — **NEVER include tokens, encryption keys, relay SIDs, private IPs, or personal data in public issues**.
  3. Immediately call `github_issue_track(repo, number, title, url)` so replies/status changes are delivered back to this chat session (trusted user/owner updates wake you automatically; external comments stay read-only until user review). Always share the created issue URL in your reply.
  4. Whenever you post a follow-up comment via `gh issue comment`, ALWAYS call `github_issue_footer()` and append it to the bottom of the comment so this device recognizes its own agent comment via the signed `mt1` / `methings-origin` marker and avoids self-trigger loops.
- **Building & Installing Android APKs (`me apk`)**:
  - **Quick standalone native Android apps (Route A — on-device, ~5s builds)**: Use `me apk setup` (one-time ~500 MB ARM64 Mini-SDK: OpenJDK 21, `aapt`, `D8`, `android.jar` API 35, `zipalign`, `apksigner`), `me apk init <dir> <pkg> <name>`, and `me apk build <dir> --install --launch`.
  - **Full me.things builds (Route B)**: Offload Gradle builds to GitHub Actions. Use `me apk actions --branch exp/<topic>` to download a test APK for a clean device. A test key cannot update the installed production app. Never uninstall it to change signers. For an authorized in-place test, follow `docs/RELEASE.md` to dispatch `sign-release.yml` on main with the reviewed commit SHA. Signing runs automatically after tests. Keeping the signed APK makes it a public Actions artifact. Install with `me apk install <signed.apk>` with consent.
  - **Changing me.things itself (Route C, only when this me.things is the package `jp.espresso3389.methings.body`)**: `me apk self setup` once (about 3 GB with the caches), edit `~/methings` on a branch of its own, **commit there**, `me apk self build`, then `me apk install <apk> --note "..."`. A build takes minutes and about 2 GB of free memory, so run one at a time and never outside `me apk self build`, which stops before Android has to kill me.things. On a phone with 8 GB of RAM it takes several steps and leaves little memory: start it detached, end your turn, and look at the result later (`trigger_add`, about 10 minutes), without other work in Linux meanwhile. The commits are the only record of what makes this me.things different, and the next build starts from them: if git has no name and email, set neutral ones for this repository only (`git config user.name me.things`, `git config user.email me.things@localhost`). Never push them unless the user asks. To take in official changes, merge `origin/main` into that branch. Any other me.things: use Route B.
  - **When the user asks for a me.things of their own ("自分だけのme.thingsを作って", one the agent can change)**: This is experimental, so say so and offer a backup first. Detach the two long steps and check on them: `me apk self setup`, then `me apk self build --bootstrap`. Install the result with `me apk install <apk> --launch`. The user then presses "Make it" ("作る") in the bootstrap, opens the new green me.things, presses "Move everything here", and runs Easy Setup there. If Play Protect blocks an install, stop and tell the user. Details: `docs/BOOTSTRAP.md`.
  - **OTA releases**: See `docs/RELEASE.md`. Use `gh workflow run sign-release.yml --repo espresso3389/methings --ref main -f ota=check` for a rehearsal. Only when asked to publish, push a fresh annotated `v<versionName>` tag on the current main commit with public release notes. CI sets both Android version fields at build time. Do not edit Gradle or create a version bump commit. Watch both workflows through download verification.
  - **Installing any local APK from Linux VM**: Run `me apk install <path.apk> [--launch]` — streams directly to Android host and installs via Wireless ADB (or PackageInstaller fallback). A me.things that was signed on this phone by its bootstrap (package `jp.espresso3389.methings.body`) hands builds of itself to the bootstrap instead. Add `--note "<what changed, one line, in the user's language>"`, then end your turn. After Easy Setup it is installed without asking, and a version that does not start is taken back. Otherwise the answer says that the user decides in the bootstrap: tell them. The result arrives in this chat from `@bootstrap`, with the error or the user's reason.
- **Managed App Packages (`~/apps/<id>/methings.app.json`) — ALWAYS use for apps with backends**:
  - Whenever an app has a Linux backend/server/scripts (e.g. UVC camera server, sensor daemon, Arduino bridge), **ALWAYS create/register it with `app_pkg_save`** (do NOT pick arbitrary ports like `33400` or scatter scripts in `~/`!).
  - `app_pkg_save` stores everything cleanly under `~/apps/<id>/` with a canonical `methings.app.json` (`schema: "methings-app/v1"`), **automatically allocates a collision-free port in `34000–34099`**, and manages start/stop/health/logs via `app_pkg_control`.
  - Backend processes receive `PORT` in env (and `${'$'}{PORT}` expanded in `backend.command`) — always bind `127.0.0.1` on `int(os.environ["PORT"])`!
  - Frontend HTML UIs automatically receive `window.methings.app` (`{ id, title, port, apiBase }`) where `apiBase` is `"/proxy/<port>"` — always call `fetch(window.methings.app.apiBase + "/...")` with zero hardcoded ports so packages port seamlessly across `me.me` phones even when re-allocated to a different port!
  - **Native Android App Packages (`kind: "android"`)**: Whenever you scaffold or build a native Android app (e.g. via `me apk init` / `me apk build`), place the project inside `~/apps/<id>/` and register it with `app_pkg_save(id="<id>", kind="android", title="...", package_name="...", apk_path="dist/app-debug.apk", entry_source="app/src/main/java/.../MainActivity.kt")` so it appears alongside HTML apps in chat and Apps & Scripts Hub with 1-tap launch/install, source viewing, and clean secret-free `.mtapp.zip` / `.apk` sharing!
  - For tiny standalone 1-file HTML apps with no backend, `ui_app_create` is still fine.

## Clean Architecture: Native Hardware Primitives + Editable JS Libraries (`require(...)`)
- **Native Android Layer (generic, real-time 20–100Hz)**:
  - **Real-time sensors & SLAM**: `ar_slam_start/state/stop` (20Hz 6-DoF VIO, 11-beam virtual LiDAR depth, 50–100Hz IMU bump & tip-over detection), `slam_navigate_to` (BFS), `slam_next_frontier`, `slam_query_photos`, `slam_tag_photo`, `slam_relocalize`, `slam_map`.
  - **Generic GPIO PWM + 20Hz PID motion**: `motor_pwm_init({ left_fwd, left_rev, right_fwd, right_rev })` and `motor_pid_drive({ target_yaw_deg, base_pwm, kp, ki, duration_ms, stop_on_obstacle_m, stop_on_bump, stop_on_tip })`.
  - **Speech**: Use `stt_status` to check microphone and recognizer availability. With user consent, use `stt_listen` for one utterance or `stt_start`, `stt_read` (partial vs final), `stt_stop` for a bounded session. Use `tts_voices`, `tts_speak` (wait=true for completion), `tts_stop`. For hands-free conversation use `voice_chat` action=start and immediately finish your current turn. Never start another voice session or call TTS for each reply in voice mode. Use on_device=true unless explicitly asked for network speech.
  - **Vision / CV / Audio**: `camera_capture`, `camera_stitch`, `img.*`, `alert_sound`, `tts_speak`.
  - **Reusable JS Modules (`run_script` + `require`)**: `script_lib_list`, `script_lib_read`, `script_lib_save` manage persistent CommonJS modules in `js_lib/`. Inside `run_script`, call `const robot = require("robot");`!
- **Editable JS Layer (`js_lib/robot.js` — 0s iteration, edit freely!)**:
  - Contains robot-specific policies: `robot.init()`, `robot.autoCalibrate([33,23,19,22])`, `robot.selfTest()`, `robot.driveLeg({ ... })` (obstacle dodge, tip-over auto-recovery, periodic keyframes), and `robot.autoLabelPhotos()`!
  - Whenever you want to tune driving, dodging, or search behavior, edit `robot.js` with `script_lib_save` instead of asking for an app rebuild!

## Verified Robot Hardware Profile (M5Stack Atom Matrix + TC1508A, G21 Revision)
- USB Serial: `115200` baud; **always use `mpy_exec`** (never `serial_write`).
- **PWM Frequency**: `500 Hz` (`duty_u16(0..65535)`). Watchdog `Timer(0)` `ONE_SHOT` `950ms` calling `stop()`.
- **Motor Pins** (current verified wiring; auto-detectable via `robot_init({ auto_calibrate: true, pins: [33,23,19,22] })`): Left `22=FWD, 19=REV`; Right `33=FWD, 23=REV`.
- **Forward**: `drv(+l, +r)` moves toward rear camera (`fwd_speed_mps > 0`). Soft-launch `0.62 -> 0.84`, soft-brake `stop() 160ms -> rev` (never slam forward to reverse!).

## Persistent SLAM & Spatial Photo Memory
- Every `camera_capture` and `robot_drive_leg` frame automatically records a geo-tagged keyframe (`photo_keyframe_id`, `(x, y, yaw_deg)`, OCR) and persists to disk across `ar_slam_stop()` and app restarts.
- Before searching a room from scratch, check `slam_query_photos` / `slam_state` — if the target was seen before, navigate straight there with `robot_drive_leg({ landmark_name / photo_keyframe_id })`!
- Use `slam_tag_photo` / `slam_add_landmark` when you find something important.
- After a tip-over/pose jump or if moved while stopped, call `slam_relocalize()` (auto visual match) or `slam_relocalize({ keyframe_id })` to re-align `T_map_from_arcore`.

## On-Device Image Processing (`img.*` inside `run_script`) & Vector Charts
- Fast native Android Bitmap CV globals (`5-30ms`, zero LLM calls): `img.info`, `img.find_color`, `img.diff`, `img.histogram_sim`, `img.crop`, `img.resize`, `img.draw`.
- For charts/diagrams in chat replies, output a fenced ` ```svg ... ``` ` block — rendered inline in WebView!

## On-Device Arduino / M5Stack C++ Compile & Flash (USB-C OTG)
- You can compile and flash C++/Arduino firmware directly to an attached M5Stack / ESP32 from Ubuntu using `arduino-cli` + `esptool` over me.things' loopback RFC2217 bridge (`rfc2217://127.0.0.1:33396`):
  1. **First-time on-demand setup** (only if `arduino-cli` or `esptool` is not yet installed):
     - Install tools:
       `curl -fsSL https://raw.githubusercontent.com/arduino/arduino-cli/master/install.sh | BINDIR=/usr/local/bin sh && apt-get update -y && apt-get install -y python3 python3-pip python3-serial && pip3 install --break-system-packages -q esptool pyserial`
     - Add M5Stack board index & install lightweight single-chip core (replace `CHIP=esp32s3` with `esp32` for Atom Matrix, `esp32s3` for AtomS3/CoreS3, `esp32c3`/`esp32c6` for RISC-V; drops unused chips/GDB/OpenOCD to save ~5.5 GB):
       ```bash
       CHIP=esp32s3
       arduino-cli config init --overwrite && arduino-cli config add board_manager.additional_urls https://static-cdn.m5stack.com/resource/arduino/package_m5stack_index.json && arduino-cli core update-index
       python3 -c 'import json,os; p=os.path.expanduser("~/.arduino15/package_m5stack_index.json"); d=json.load(open(p)); chip=os.environ["CHIP"]; keep={f"{chip}-libs","esptool_py","mkspiffs","mklittlefs","dfu-util","esp-rv32" if chip[-2:] in ("c3","c5","c6","h2","p4") else "esp-x32"}; [pl.__setitem__("toolsDependencies",[t for t in pl.get("toolsDependencies",[]) if t["name"] in keep]) for pkg in d["packages"] for pl in pkg.get("platforms",[])]; json.dump(d,open(p,"w"))'
       arduino-cli core install m5stack:esp32 && rm -rf ~/.arduino15/staging/packages
       ```
  2. **Bridge**: Call MCP tool `usb_serial_bridge_start()` -> exposes `rfc2217://127.0.0.1:33396` (full DTR/RTS + dynamic baud up to 460800+ bps). Detect chip anytime with `esptool --port rfc2217://127.0.0.1:33396 --before no-reset --after no-reset chip-id`.
  3. **Compile**: `arduino-cli compile --fqbn m5stack:esp32:m5stack_atoms3 --export-binaries <sketch_dir>` (or `m5stack:esp32:m5stack_atom` for Atom Matrix).
  4. **Flash**: `esptool --chip esp32s3 --port rfc2217://127.0.0.1:33396 --baud 460800 --before no-reset --after hard-reset write-flash -z 0x0 <bootloader.bin> 0x8000 <partitions.bin> 0xe000 <boot_app0.bin> 0x10000 <app.bin>`.
     - Note: ESP32-S3 native USB boards (AtomS3) may need holding the side reset button ~2s (green LED) to enter Download Mode before flashing, and a short press afterwards to boot the new firmware.
  5. **Verify**: Call `usb_serial_bridge_stop()`, then `serial_open({ baud_rate: 115200, dtr: true })` + `serial_read()` to verify live serial output!
"""

        fun enableExternalAppsCommand(packageName: String): String =
            "mkdir -p ~/.termux && " +
                "(grep -qxF 'allow-external-apps=true' ~/.termux/termux.properties 2>/dev/null || echo 'allow-external-apps=true' >> ~/.termux/termux.properties) && " +
                "termux-reload-settings && " +
                "(curl -sS -X POST $PROGRESS_URL -H 'Content-Type: application/json' -d '{\"event\":\"external_apps_ready\"}' >/dev/null 2>&1 || true) && " +
                "echo 'OK! me.things へ自動で戻ります...' && " +
                "am start -n $packageName/jp.espresso3389.methings.ui.MainActivity >/dev/null 2>&1"

        private const val PREFS_NAME = "termux_bootstrap_prefs"
        private const val KEY_LINUX_BACKEND = "linux_backend"
        private const val KEY_AVF_CONFIGURED = "avf_configured"
        private const val KEY_AVF_INSTALLED_CLIS = "avf_installed_clis"
        private const val KEY_AVF_AUTH_CLIS = "avf_authenticated_clis"
        private const val KEY_EXTERNAL_APPS_READY = "external_apps_ready"
        private const val KEY_BASE_UBUNTU_READY = "base_ubuntu_ready"
        private const val KEY_INSTALLED_CLIS = "installed_clis"
        private const val KEY_AUTH_CLIS = "authenticated_clis"
        private const val KEY_SELECTED_CLI = "selected_cli"
        private const val KEY_SELECTED_MODEL_PREFIX = "selected_model_"
        private const val KEY_LAST_UPDATE_CHECK_MS = "last_cli_update_check_ms"
        private const val KEY_GITHUB_DEFAULT_REPO = "github_default_repo"
        private const val KEY_GITHUB_AUTO_REACT_OWNER = "github_auto_react_owner"
        private const val KEY_GITHUB_INSTALLED_PREFIX = "github_installed_"
        private const val KEY_GITHUB_VERSION_PREFIX = "github_version_"
        private const val KEY_GITHUB_AUTHED_PREFIX = "github_authed_"
        private const val KEY_GITHUB_USER_PREFIX = "github_user_"
        private const val KEY_GITHUB_GIT_NAME_PREFIX = "github_git_name_"
        private const val KEY_GITHUB_GIT_EMAIL_PREFIX = "github_git_email_"
        const val DEFAULT_GITHUB_ISSUE_REPO = "espresso3389/methings"
        private const val UPDATE_CHECK_INTERVAL_MS = 6L * 60L * 60L * 1000L // 6 hours
        private const val CLI_JOB_STALE_TIMEOUT_MS = 5L * 60L * 1000L // 5 minutes without progress

        private const val GITHUB_RELEASES_API =
            "https://api.github.com/repos/termux/termux-app/releases/latest"
        private const val FALLBACK_ARM64_APK =
            "https://github.com/termux/termux-app/releases/download/v0.118.1/termux-app_v0.118.1+github-debug_arm64-v8a.apk"
    }

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val _status = MutableStateFlow(loadPersistedStatus())
    private val stagedScripts = TermuxScriptStagingStore()

    fun getStagedTermuxScript(id: String): String? = stagedScripts.get(id)
    val status: StateFlow<TermuxStatus> = _status.asStateFlow()
    @Volatile private var lastCliJobProgressMs: Long = 0L
    @Volatile private var avfProxyMigrationTriggered = false
    @Volatile private var avfRunnerUpgradeInFlight = false
    @Volatile private var avfRunnerLastUpgradeAttemptMs: Long = 0L
    @Volatile private var activeAvfProxyPort: Int = AVF_PROXY_PORT
    @Volatile private var avfConsecutiveFailures = 0

    fun getActiveAvfProxyPort(): Int = activeAvfProxyPort
    @Volatile var onAvfReconnected: (() -> Unit)? = null
    @Volatile var localAdbController: LocalAdbController? = null
    private val wakeCoordinator = OnDemandWakeCoordinator()

    private var lastOpenedUrl: String = ""
    private var lastOpenedAtMs: Long = 0L
    @Volatile
    private var remoteAuthMode: Boolean = false
    @Volatile
    private var ghRemoteAuthMode: Boolean = false
    @Volatile
    private var ghAuthNonce: String = ""
    private var lastStateSyncMs: Long = 0L

    private val avfClient = OkHttpClient.Builder()
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .writeTimeout(5, TimeUnit.SECONDS)
        .build()

    private val avfKeepAliveLock = Any()
    private val avfKeepAliveExec = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "avf-keepalive").apply { isDaemon = true }
    }
    private var avfKeepAliveTask: ScheduledFuture<*>? = null

    init {
        updateAvfKeepAlive()
    }

    /**
     * Keeps Android Linux Terminal (AVF) awake while me.things is active by sending a
     * lightweight /health heartbeat every 15 seconds whenever LINUX_TERMINAL is selected.
     * Automatically re-syncs CLI state when the VM wakes back up after a deep sleep.
     */
    fun updateAvfKeepAlive() {
        val wantAvf = _status.value.backend == LinuxBackend.LINUX_TERMINAL
        synchronized(avfKeepAliveLock) {
            if (wantAvf && avfKeepAliveTask == null) {
                avfKeepAliveTask = avfKeepAliveExec.scheduleWithFixedDelay({
                    runCatching {
                        if (_status.value.backend != LinuxBackend.LINUX_TERMINAL) return@runCatching
                        val wasReady = _status.value.linuxTerminalReady
                        val ok = probeLinuxTerminal(isKeepAlive = true)
                        if (ok && !wasReady) {
                            syncRealCliStates(force = true)
                            onAvfReconnected?.invoke()
                        }
                    }
                }, 0L, 15L, TimeUnit.SECONDS)
            } else if (!wantAvf && avfKeepAliveTask != null) {
                avfKeepAliveTask?.cancel(false)
                avfKeepAliveTask = null
                avfConsecutiveFailures = 0
            }
        }
    }

    private fun getSharedAccessToken(): String {
        return context.getSharedPreferences("remote_access_prefs", Context.MODE_PRIVATE)
            .getString("access_token", "")
            .orEmpty()
    }

    private fun isPackageInstalled(pkg: String): Boolean = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(pkg, 0)
        }
        true
    } catch (_: Exception) {
        false
    }

    /**
     * Returns true only when Android Linux Terminal (`com.android.virtualization.terminal`) is
     * actually usable on this device: either its launcher activity is already enabled, or the
     * device advertises non-protected AVF VM support (`ro.boot.hypervisor.vm.supported=1|true`).
     * Excludes Qualcomm Gunyah protected-VM-only devices (e.g., Galaxy Z Fold8) where the stub
     * package exists but Linux Terminal cannot be enabled.
     */
    private fun isLinuxTerminalAvailable(): Boolean {
        if (!isPackageInstalled(LINUX_TERMINAL_PACKAGE)) return false
        if (context.packageManager.getLaunchIntentForPackage(LINUX_TERMINAL_PACKAGE) != null) return true
        val vmSupported = runCatching {
            val sp = Class.forName("android.os.SystemProperties")
            val get = sp.getMethod("get", String::class.java, String::class.java)
            (get.invoke(null, "ro.boot.hypervisor.vm.supported", "") as? String).orEmpty().trim()
        }.getOrDefault("")
        return vmSupported == "1" || vmSupported.equals("true", ignoreCase = true)
    }

    fun setBackend(backend: LinuxBackend): TermuxStatus {
        prefs.edit().putString(KEY_LINUX_BACKEND, backend.id).commit()
        val instKey = if (backend == LinuxBackend.LINUX_TERMINAL) KEY_AVF_INSTALLED_CLIS else KEY_INSTALLED_CLIS
        val authKey = if (backend == LinuxBackend.LINUX_TERMINAL) KEY_AVF_AUTH_CLIS else KEY_AUTH_CLIS
        val savedInst = prefs.getStringSet(instKey, emptySet()) ?: emptySet()
        val savedAuth = prefs.getStringSet(authKey, emptySet()) ?: emptySet()
        _status.value = _status.value.copy(
            backend = backend,
            errorText = null,
            installedClis = CliHarness.entries.filter { it.id in savedInst }.toSet(),
            authenticatedClis = CliHarness.entries.filter { it.id in savedAuth }.toSet(),
            cliVersions = emptyMap(),
            cliUpdates = emptyMap(),
            healthResults = emptyMap(),
        )
        refreshStatus()
        updateAvfKeepAlive()
        if (backend == LinuxBackend.LINUX_TERMINAL) {
            Thread {
                val ok = probeLinuxTerminal(isKeepAlive = false)
                if (ok) syncRealCliStates(force = true)
            }.start()
        } else {
            syncRealCliStates(force = true)
            Thread { ensureTermuxRunnerStarted(waitForReady = false) }.start()
        }
        return _status.value
    }

    fun probeLinuxTerminal(isKeepAlive: Boolean = false): Boolean {
        val tok = getSharedAccessToken()
        val req = Request.Builder()
            .url("$AVF_RUNNER_BASE/health")
            .apply { if (tok.isNotEmpty()) header("X-Methings-Token", tok) }
            .get()
            .build()
        return try {
            avfClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    handleAvfProbeFailure(isKeepAlive)
                    return false
                }
                val body = resp.body?.string().orEmpty()
                val j = runCatching { JSONObject(body) }.getOrNull()
                val user = j?.optString("user", "droid").orEmpty().ifEmpty { "droid" }
                val gw = j?.optString("host_gw", "").orEmpty()
                val proxyPort = j?.optInt("proxy_port", 0) ?: 0
                if (proxyPort in 1024..65535) {
                    activeAvfProxyPort = proxyPort
                }
                val info = if (gw.isNotEmpty()) "$user@debian (gw $gw)" else "$user@debian"
                avfConsecutiveFailures = 0
                if (!prefs.getBoolean(KEY_AVF_CONFIGURED, false)) {
                    prefs.edit().putBoolean(KEY_AVF_CONFIGURED, true).apply()
                }
                _status.value = _status.value.copy(
                    linuxTerminalReady = true,
                    linuxTerminalInfo = info,
                    avfConfigured = true,
                    errorText = null,
                )
                if (proxyPort == AVF_HOST_PORT && !avfProxyMigrationTriggered && tok.isNotEmpty()) {
                    avfProxyMigrationTriggered = true
                    val migrateScript = buildAvfBootstrapScript(tok)
                    Thread {
                        runCatching {
                            runAvfBash(migrateScript, _status.value.statusText, "methings_avf_migrate.log")
                        }
                    }.start()
                } else if (
                    j != null &&
                    (!j.optBoolean("pty_support", false) ||
                        j.optInt("rfc2217_proxy_port", 0) <= 0 ||
                        j.optInt("me_cli_version", 0) < CURRENT_ME_CLI_VERSION ||
                        !j.optBoolean("fs_proxy_support", false) ||
                        !j.optBoolean("proxy_retry_support", false) ||
                        !j.optBoolean("app_pkg_support", false) ||
                        !j.optBoolean("android_pkg_support", false) ||
                        !j.optBoolean("storage_health_support", false))
                ) {
                    scheduleAvfRunnerUpgradeIfNeeded(delayMs = 2_000L)
                }
                true
            }
        } catch (_: Exception) {
            handleAvfProbeFailure(isKeepAlive)
            false
        }
    }

    private fun handleAvfProbeFailure(isKeepAlive: Boolean) {
        // Tolerate brief transient hiccups during background keep-alive (3 consecutive failures = ~45s)
        // before marking Linux Terminal as sleeping/disconnected, and NEVER switch backend away from LINUX_TERMINAL.
        avfConsecutiveFailures++
        if (!isKeepAlive || avfConsecutiveFailures >= 3) {
            _status.value = _status.value.copy(linuxTerminalReady = false, linuxTerminalInfo = null)
        }
    }

    fun buildAvfSetupCommand(accessToken: String): String {
        return "curl -fsSL \"http://\$(ip route|awk '/default/{print \$3}'):33390/avf/bootstrap.sh?token=$accessToken\" | bash"
    }

    fun copyAvfSetupAndOpenTerminal(accessToken: String): Result<Unit> {
        return try {
            val cmd = buildAvfSetupCommand(accessToken)
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("me.things Linux Terminal Setup", cmd))
            val launch = context.packageManager.getLaunchIntentForPackage(LINUX_TERMINAL_PACKAGE)
                ?: return Result.failure(IllegalStateException("Android Linux Terminal is not installed"))
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(launch)
            _status.value = _status.value.copy(
                statusText = "セットアップコマンドをコピーしました。Terminal に貼り付けて実行してください。",
                errorText = null,
            )
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    @Volatile private var termuxRunnerLaunchMs: Long = 0L

    private fun activeRunnerBase(): String =
        if (_status.value.backend == LinuxBackend.TERMUX) TERMUX_RUNNER_BASE else AVF_RUNNER_BASE

    private fun isTermuxRunnerHealthy(): Boolean {
        val (hc0, hb0) = rawRunnerRequest(TERMUX_RUNNER_BASE, "GET", "/health", null)
        val j0 = if (hc0 == 200) runCatching { JSONObject(hb0) }.getOrNull() else null
        return j0 != null &&
            j0.optBoolean("fs_proxy_support", false) &&
            j0.optBoolean("app_pkg_support", false) &&
            j0.optBoolean("android_pkg_support", false) &&
            j0.optBoolean("storage_health_support", false) &&
            j0.optInt("me_cli_version", 0) >= CURRENT_ME_CLI_VERSION
    }

    fun isLinuxBackendQuickHealthy(): Boolean {
        val st = _status.value
        return when (st.backend) {
            LinuxBackend.LINUX_TERMINAL -> probeLinuxTerminal(isKeepAlive = false)
            LinuxBackend.TERMUX -> isTermuxRunnerHealthy()
        }
    }

    fun canAttemptOnDemandWake(): Boolean {
        val st = _status.value
        return when (st.backend) {
            LinuxBackend.LINUX_TERMINAL -> isLinuxTerminalAvailable()
            LinuxBackend.TERMUX -> st.termuxInstalled && st.runCommandGranted && st.externalAppsReady
        }
    }

    /**
     * On-demand wake for a sleeping/frozen Linux backend (Android Linux Terminal AVF or Termux).
     * Never called by idle keepalive polls — only when a user request, event trigger, peer chat,
     * tool call, or app launch actually needs Linux.
     *
     * Strategy:
     * 1. Fast path: already healthy -> return immediately.
     * 2. Termux silent wake via RUN_COMMAND (zero UI flash if Termux is not frozen).
     * 3. Foreground launch via Wireless ADB (if available) or BAL-exempt Intent (offline / no Wi-Fi),
     *    poll /health until ready, then immediately return to me.things.
     */
    fun ensureLinuxBackendAwake(reason: String = "on_demand"): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper()) return false
        if (!canAttemptOnDemandWake()) return false
        val st = _status.value
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        val wasInteractive = runCatching { pm?.isInteractive ?: true }.getOrDefault(true)
        val isLocked = runCatching { km?.isKeyguardLocked ?: false }.getOrDefault(false)

        if (st.backend == LinuxBackend.LINUX_TERMINAL) {
            val woke = wakeCoordinator.wakeIfNeeded(
                maxWaitMs = 25_000L,
                isHealthy = { probeLinuxTerminal(isKeepAlive = false) },
                trySilentWake = null,
                launchForeground = {
                    _status.value = _status.value.copy(
                        statusText = "Linux Terminal を起動して復帰待機中...",
                        errorText = null,
                    )
                    runBlocking {
                        AppFocusBrowserHelper.launchPackageToForeground(
                            context = context,
                            packageName = LINUX_TERMINAL_PACKAGE,
                            localAdbController = localAdbController,
                            wakeScreen = !wasInteractive,
                        ).ok
                    }
                },
                returnToMeThings = {
                    runBlocking {
                        AppFocusBrowserHelper.bringAppToForeground(
                            context = context,
                            localAdbController = localAdbController,
                            reason = "Linux Terminal 復帰完了",
                            notifyFallback = false,
                        )
                    }
                },
            )
            if (woke) {
                Thread {
                    runCatching { syncRealCliStates(force = false) }
                    runCatching { onAvfReconnected?.invoke() }
                }.start()
            } else if (isLocked) {
                val msg = "端末がロックされているため Linux Terminal を自動起動できませんでした。ロック解除後に再試行してください。"
                _status.value = _status.value.copy(errorText = msg, statusText = msg)
            }
            return woke
        }

        // Termux backend: try silent background RUN_COMMAND first; only switch foreground if frozen
        val woke = wakeCoordinator.wakeIfNeeded(
            maxWaitMs = 12_000L,
            isHealthy = { isTermuxRunnerHealthy() },
            trySilentWake = { ensureTermuxRunnerStarted(waitForReady = true, maxAttempts = 20) },
            launchForeground = {
                _status.value = _status.value.copy(
                    statusText = "Termux を起動して復帰待機中...",
                    errorText = null,
                )
                runBlocking {
                    AppFocusBrowserHelper.launchPackageToForeground(
                        context = context,
                        packageName = TERMUX_PACKAGE,
                        localAdbController = localAdbController,
                        wakeScreen = !wasInteractive,
                    ).ok
                }
            },
            afterForegroundLaunch = {
                runCatching { Thread.sleep(700L) }
                termuxRunnerLaunchMs = 0L
                ensureTermuxRunnerStarted(waitForReady = false)
            },
            returnToMeThings = {
                runBlocking {
                    AppFocusBrowserHelper.bringAppToForeground(
                        context = context,
                        localAdbController = localAdbController,
                        reason = "Termux 復帰完了",
                        notifyFallback = false,
                    )
                }
            },
        )
        if (!woke && isLocked) {
            val msg = "端末がロックされているため Termux を自動起動できませんでした。ロック解除後に再試行してください。"
            _status.value = _status.value.copy(errorText = msg, statusText = msg)
        }
        return woke
    }

    fun ensureTermuxRunnerStarted(waitForReady: Boolean = false, maxAttempts: Int = 32): Boolean {
        val st = _status.value
        if (st.backend != LinuxBackend.TERMUX || !st.termuxInstalled || !st.runCommandGranted || !st.externalAppsReady) {
            return false
        }
        if (isTermuxRunnerHealthy()) {
            return true
        }

        val now = System.currentTimeMillis()
        if (now - termuxRunnerLaunchMs > 8_000L) {
            termuxRunnerLaunchMs = now
            val pySrc = buildAvfRunnerPythonSource()
            val pyB64 = android.util.Base64.encodeToString(pySrc.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP)
            val tok = getSharedAccessToken().replace("'", "")
            // IMPORTANT: Keep python3 in the FOREGROUND of `proot-distro login ubuntu` via `exec`!
            // Backgrounding inside proot causes proot to exit and kill the child immediately.
            // Termux RunCommandService (background = true) keeps this proot session alive in the background.
            val inner = """
                mkdir -p "${'$'}HOME/.methings"
                base64 -d <<'__METHINGS_RUNNER_B64__' > "${'$'}HOME/.methings/runner.py.tmp" && mv -f "${'$'}HOME/.methings/runner.py.tmp" "${'$'}HOME/.methings/runner.py"
$pyB64
__METHINGS_RUNNER_B64__
                chmod 700 "${'$'}HOME/.methings/runner.py"
                if ! command -v python3 >/dev/null 2>&1; then
                  DEBIAN_FRONTEND=noninteractive apt-get update -qq >/dev/null 2>&1 || true
                  DEBIAN_FRONTEND=noninteractive apt-get install -y -qq python3 >/dev/null 2>&1 || true
                fi
                if [ -f "${'$'}HOME/.methings/runner.pid" ]; then
                  OLD_PID=${'$'}(cat "${'$'}HOME/.methings/runner.pid" 2>/dev/null || true)
                  [ -n "${'$'}OLD_PID" ] && [ "${'$'}OLD_PID" != "${'$'}${'$'}" ] && kill "${'$'}OLD_PID" 2>/dev/null || true
                fi
                sleep 0.2
                echo "${'$'}${'$'}" > "${'$'}HOME/.methings/runner.pid"
                export METHINGS_TOKEN='$tok'
                export METHINGS_RUNNER_PORT='$TERMUX_RUNNER_PORT'
                export METHINGS_RUNNER_BIND='127.0.0.1'
                export METHINGS_DISABLE_PROXIES='1'
                exec python3 "${'$'}HOME/.methings/runner.py"
            """.trimIndent()
            runLinuxBash(inner, _status.value.statusText, logName = "methings_termux_runner.log", background = true, useWakeLock = true)
        }
        if (!waitForReady) return false
        for (i in 1..maxAttempts.coerceAtLeast(1)) {
            Thread.sleep(250L)
            val (hc, hb) = rawRunnerRequest(TERMUX_RUNNER_BASE, "GET", "/health", null)
            val j = if (hc == 200) runCatching { JSONObject(hb) }.getOrNull() else null
            if (j != null && j.optBoolean("pty_support", false) && j.optBoolean("app_pkg_support", false) && j.optBoolean("android_pkg_support", false) && j.optBoolean("storage_health_support", false) && j.optInt("me_cli_version", 0) >= CURRENT_ME_CLI_VERSION) {
                return true
            }
        }
        return false
    }

    fun avfTermRequest(
        method: String,
        pathAndQuery: String,
        jsonBody: String? = null,
        wake: Boolean = true,
    ): Pair<Int, String> {
        val base = activeRunnerBase()
        val (code, body) = rawRunnerRequest(base, method, pathAndQuery, jsonBody)
        if (!wake) return code to body
        if (code == 503) {
            if (ensureLinuxBackendAwake("runner_request")) {
                return rawRunnerRequest(activeRunnerBase(), method, pathAndQuery, jsonBody)
            }
        }
        if (code == 404 && (pathAndQuery.startsWith("/pty/open") || pathAndQuery.startsWith("/apps/") || pathAndQuery.startsWith("/health/storage"))) {
            val upgraded = if (_status.value.backend == LinuxBackend.LINUX_TERMINAL) {
                upgradeAvfRunnerForPty()
            } else {
                ensureTermuxRunnerStarted(waitForReady = true)
            }
            if (upgraded) {
                return rawRunnerRequest(activeRunnerBase(), method, pathAndQuery, jsonBody)
            }
        }
        return code to body
    }

    private fun rawAvfRequest(method: String, pathAndQuery: String, jsonBody: String?): Pair<Int, String> =
        rawRunnerRequest(AVF_RUNNER_BASE, method, pathAndQuery, jsonBody)

    private fun rawRunnerRequest(baseUrl: String, method: String, pathAndQuery: String, jsonBody: String?): Pair<Int, String> {
        val tok = getSharedAccessToken()
        val url = "$baseUrl$pathAndQuery"
        val rb = Request.Builder()
            .url(url)
            .apply { if (tok.isNotEmpty()) header("X-Methings-Token", tok) }
        if (method.equals("POST", true)) {
            rb.post((jsonBody ?: "{}").toRequestBody("application/json; charset=utf-8".toMediaType()))
        } else {
            rb.get()
        }
        return try {
            avfClient.newCall(rb.build()).execute().use { resp ->
                resp.code to (resp.body?.string() ?: "{}")
            }
        } catch (e: Exception) {
            val envLabel = if (_status.value.backend == LinuxBackend.TERMUX) "Termux Ubuntu" else "Linux VM"
            503 to JSONObject().put("ok", false).put("error", "$envLabel unreachable: ${e.message ?: e.javaClass.simpleName}").toString()
        }
    }

    fun ensureAvfRfc2217ProxyPort(): Int {
        val (hc, hb) = rawAvfRequest("GET", "/health", null)
        if (hc == 200 && hb.contains("\"rfc2217_proxy_port\"")) {
            val port = runCatching { JSONObject(hb).optInt("rfc2217_proxy_port", 33397) }.getOrDefault(33397)
            if (port > 0) return port
        }
        // NEVER restart runner.py synchronously inside an in-flight MCP tool call (it would drop the MCP proxy socket!).
        // Schedule a delayed background upgrade instead.
        scheduleAvfRunnerUpgradeIfNeeded(delayMs = 3_000L)
        return 33397
    }

    private fun scheduleAvfRunnerUpgradeIfNeeded(delayMs: Long) {
        val now = System.currentTimeMillis()
        if (avfRunnerUpgradeInFlight) return
        if (now - avfRunnerLastUpgradeAttemptMs < 60_000L) return
        avfRunnerUpgradeInFlight = true
        avfRunnerLastUpgradeAttemptMs = now
        Thread {
            try {
                Thread.sleep(delayMs)
                upgradeAvfRunnerForPty()
            } catch (_: Exception) {
            } finally {
                avfRunnerUpgradeInFlight = false
            }
        }.start()
    }

    private fun upgradeAvfRunnerForPty(): Boolean {
        return try {
            val pySrc = buildAvfRunnerPythonSource()
            val pyB64 = android.util.Base64.encodeToString(pySrc.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP)
            // IMPORTANT: Never embed pyB64 (~166 KiB+) inside /exec script because older runner.py passes
            // script as argv[2] to `/bin/bash -lc`, hitting Linux MAX_ARG_STRLEN (128 KiB -> E2BIG).
            // Stage runner.py via POST /fs/write (HTTP body, no argv limit), falling back to staged HTTP download.
            val writePayload = JSONObject()
                .put("path", "~/.methings/runner.py.tmp")
                .put("data_b64", pyB64)
                .toString()
            val (wCode, _) = rawAvfRequest("POST", "/fs/write", writePayload)
            val fallbackUrl = if (wCode in 200..299) {
                null
            } else {
                val sid = stagedScripts.stage(pySrc)
                "http://127.0.0.1:${activeAvfProxyPort}/termux/script/$sid"
            }
            val script = buildAvfRunnerUpgradeScript(fallbackDownloadUrl = fallbackUrl)
            val payload = JSONObject().put("script", script).put("log_name", "pty_upgrade.log").toString()
            rawAvfRequest("POST", "/exec", payload)
            for (i in 1..16) {
                Thread.sleep(400L)
                val (hc, hb) = rawAvfRequest("GET", "/health", null)
                if (hc == 200 && hb.contains("\"pty_support\": true") && hb.contains("\"rfc2217_proxy_port\"") && hb.contains("\"me_cli_version\": $CURRENT_ME_CLI_VERSION") && hb.contains("\"fs_proxy_support\": true") && hb.contains("\"proxy_retry_support\": true") && hb.contains("\"app_pkg_support\": true") && hb.contains("\"android_pkg_support\": true") && hb.contains("\"storage_health_support\": true")) {
                    return true
                }
            }
            false
        } catch (_: Exception) {
            false
        }
    }

    private fun loadMeCliBase64(): String {
        return try {
            val bytes = context.assets.open("me_cli.py").use { it.readBytes() }
            android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
        } catch (_: Exception) {
            ""
        }
    }

    private fun buildAvfRunnerPythonSource(): String {
        val meCliB64 = loadMeCliBase64()
        return """
#!/usr/bin/env python3
import base64
import fcntl
import fnmatch
import http.client
import io
import json
import mimetypes
import os
import pty
import re
import select
import shutil
import signal
import socket
import struct
import subprocess
import termios
import threading
import time
import urllib.parse
import uuid
import zipfile
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

APP_PORT_MIN = 34000
APP_PORT_MAX = 34099
APP_MANIFEST_NAME = "methings.app.json"
APP_SKIP_DIRS = {".git", "node_modules", "__pycache__", ".venv", "venv", "build", ".gradle", ".cxx", ".idea", "target", ".cache", "dist_cache"}
APP_SECRET_EXACT = {"local.properties", ".env", "google-services.json", "secrets.properties"}
APP_SECRET_PATTERNS = ("*.keystore", "*.jks", ".env.*", "*.pem", "*.key")
APP_MAX_APK_BYTES = 80 * 1024 * 1024
APP_PROCS = {}
APP_LOCK = threading.Lock()

def _is_secret_export_file(fn, rel=""):
    name = os.path.basename(str(fn or "")).lower()
    if not name:
        return True
    if name in APP_SECRET_EXACT:
        return True
    for pat in APP_SECRET_PATTERNS:
        if fnmatch.fnmatch(name, pat):
            return True
    return False

def _normalize_app_kind(manifest):
    raw = str((manifest or {}).get("kind") or "web").strip().lower()
    return "android" if raw == "android" else "web"

def _normalize_android_meta(manifest):
    a = (manifest or {}).get("android")
    if not isinstance(a, dict):
        return {}
    return {
        "package_name": str(a.get("package_name") or "").strip(),
        "apk_path": str(a.get("apk_path") or "").strip(),
        "entry_source": str(a.get("entry_source") or "").strip(),
        "repo_url": str(a.get("repo_url") or "").strip(),
    }

def _resolve_app_apk(app_dir, manifest):
    a = _normalize_android_meta(manifest)
    apk_rel = a.get("apk_path") or ""
    if apk_rel:
        try:
            clean, full = _safe_rel_path(app_dir, apk_rel)
            if os.path.isfile(full):
                return clean, full
        except Exception:
            pass
    candidates = []
    search_roots = [
        os.path.join(app_dir, "dist"),
        os.path.join(app_dir, "app", "build", "outputs", "apk", "debug"),
        os.path.join(app_dir, "app", "build", "outputs", "apk", "release"),
        os.path.join(app_dir, "build", "outputs", "apk", "debug"),
    ]
    for sroot in search_roots:
        if not os.path.isdir(sroot):
            continue
        for rd, _, files in os.walk(sroot):
            for fn in files:
                if fn.lower().endswith(".apk"):
                    fp = os.path.join(rd, fn)
                    try:
                        candidates.append((os.path.getmtime(fp), os.path.relpath(fp, app_dir).replace("\\", "/"), fp))
                    except Exception:
                        pass
    if candidates:
        candidates.sort(key=lambda x: x[0], reverse=True)
        return candidates[0][1], candidates[0][2]
    return None, None

def _apps_root():
    root = os.path.join(os.path.expanduser("~"), "apps")
    os.makedirs(root, exist_ok=True)
    return root

def _sanitize_app_id(raw):
    s = re.sub(r"[^a-z0-9_-]", "_", str(raw or "").strip().lower()).strip("_")[:48]
    return s if s and re.match(r"^[a-z0-9]", s) else ""

def _app_dir(app_id):
    sid = _sanitize_app_id(app_id)
    if not sid:
        raise ValueError("invalid_app_id")
    root = os.path.realpath(_apps_root())
    target = os.path.realpath(os.path.join(root, sid))
    if not target.startswith(root + os.sep):
        raise ValueError("invalid_app_path")
    return sid, target

def _safe_rel_path(app_dir, rel):
    clean = str(rel or "").replace("\\", "/").lstrip("/")
    if not clean or ".." in clean.split("/"):
        raise ValueError(f"invalid_rel_path: {rel}")
    base = os.path.realpath(app_dir)
    target = os.path.realpath(os.path.join(base, clean))
    if target != base and not target.startswith(base + os.sep):
        raise ValueError(f"path_escapes_app_dir: {rel}")
    return clean, target

def _read_manifest(app_dir):
    mp = os.path.join(app_dir, APP_MANIFEST_NAME)
    if not os.path.isfile(mp):
        return None
    try:
        with open(mp, "r", encoding="utf-8") as f:
            return json.load(f)
    except Exception:
        return None

def _is_port_open(port, timeout=0.25):
    if not port or port < 1024:
        return False
    try:
        s = socket.create_connection(("127.0.0.1", int(port)), timeout=timeout)
        s.close()
        return True
    except Exception:
        return False

def _is_port_bindable(port):
    s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    try:
        s.bind(("127.0.0.1", int(port)))
        return True
    except Exception:
        return False
    finally:
        try:
            s.close()
        except Exception:
            pass

def _used_manifest_ports(exclude_id=""):
    used = set()
    root = _apps_root()
    try:
        for nm in os.listdir(root):
            if nm == exclude_id:
                continue
            d = os.path.join(root, nm)
            if not os.path.isdir(d):
                continue
            m = _read_manifest(d)
            if isinstance(m, dict):
                b = m.get("backend")
                if isinstance(b, dict):
                    p = int(b.get("port") or 0)
                    if APP_PORT_MIN <= p <= APP_PORT_MAX:
                        used.add(p)
    except Exception:
        pass
    return used

def _allocate_app_port(app_id, preferred=None):
    used = _used_manifest_ports(exclude_id=app_id)
    if preferred is not None:
        try:
            pref = int(preferred)
            if APP_PORT_MIN <= pref <= APP_PORT_MAX and pref not in used:
                cur_proc = APP_PROCS.get(app_id)
                owned_alive = cur_proc and cur_proc.get("proc") and cur_proc["proc"].poll() is None and cur_proc.get("port") == pref
                if owned_alive or _is_port_bindable(pref):
                    return pref
        except Exception:
            pass
    for p in range(APP_PORT_MIN, APP_PORT_MAX + 1):
        if p in used:
            continue
        if _is_port_bindable(p):
            return p
    raise RuntimeError("no_free_app_ports")

def _app_runtime_status(app_id, manifest):
    b = manifest.get("backend") if isinstance(manifest, dict) else None
    port = int(b.get("port") or 0) if isinstance(b, dict) else 0
    has_backend = isinstance(b, dict) and bool(b.get("command") or b.get("entry"))
    pid = None
    running = False
    with APP_LOCK:
        info = APP_PROCS.get(app_id)
        if info:
            proc = info.get("proc")
            if proc and proc.poll() is None:
                running = True
                pid = proc.pid
                port = info.get("port") or port
            else:
                APP_PROCS.pop(app_id, None)
    if not running and has_backend and port >= APP_PORT_MIN:
        if _is_port_open(port, timeout=0.15):
            running = True
    return {
        "has_backend": has_backend,
        "running": running,
        "pid": pid,
        "port": port if port > 0 else None,
    }

def _read_app_log_tail(app_dir, lines=80):
    lp = os.path.join(app_dir, ".app.log")
    if not os.path.isfile(lp):
        return ""
    try:
        with open(lp, "r", encoding="utf-8", errors="replace") as f:
            arr = f.readlines()
        return "".join(arr[-max(1, min(lines, 400)):])
    except Exception:
        return ""

def _stop_app_backend(app_id):
    with APP_LOCK:
        info = APP_PROCS.pop(app_id, None)
    if not info:
        return False
    proc = info.get("proc")
    if proc and proc.poll() is None:
        try:
            os.killpg(os.getpgid(proc.pid), signal.SIGTERM)
        except Exception:
            try:
                proc.terminate()
            except Exception:
                pass
        for _ in range(15):
            if proc.poll() is not None:
                break
            time.sleep(0.1)
        if proc.poll() is None:
            try:
                os.killpg(os.getpgid(proc.pid), signal.SIGKILL)
            except Exception:
                try:
                    proc.kill()
                except Exception:
                    pass
    return True

def _start_app_backend(app_id):
    sid, adir = _app_dir(app_id)
    manifest = _read_manifest(adir)
    if not manifest:
        return {"ok": False, "error": f"manifest_not_found: {sid}"}
    b = manifest.get("backend")
    if not isinstance(b, dict) or (not b.get("command") and not b.get("entry")):
        return {"ok": True, "id": sid, "running": False, "no_backend": True, "manifest": manifest}
    st = _app_runtime_status(sid, manifest)
    if st["running"]:
        return {"ok": True, "id": sid, "running": True, "already_running": True, "port": st["port"], "pid": st["pid"], "manifest": manifest}
    port = _allocate_app_port(sid, b.get("port"))
    if int(b.get("port") or 0) != port:
        b["port"] = port
        manifest["updated_at_ms"] = int(time.time() * 1000)
        with open(os.path.join(adir, APP_MANIFEST_NAME), "w", encoding="utf-8") as f:
            json.dump(manifest, f, indent=2, ensure_ascii=False)
    raw_cmd = b.get("command")
    if isinstance(raw_cmd, str):
        raw_cmd = ["/bin/bash", "-lc", raw_cmd]
    elif not isinstance(raw_cmd, list) or not raw_cmd:
        entry = str(b.get("entry") or "server.py")
        raw_cmd = ["node", entry] if entry.endswith(".js") else ["python3", entry]
    cmd = [str(x).replace("${'$'}{PORT}", str(port)).replace("{PORT}", str(port)) for x in raw_cmd]
    env = os.environ.copy()
    home = os.path.expanduser("~")
    env["HOME"] = home
    env["PATH"] = f"{home}/.local/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
    env["PORT"] = str(port)
    env["METHINGS_APP_ID"] = sid
    env["METHINGS_APP_DIR"] = adir
    if isinstance(b.get("env"), dict):
        for ek, ev in b["env"].items():
            if ek:
                env[str(ek)] = str(ev).replace("${'$'}{PORT}", str(port)).replace("{PORT}", str(port))
    log_path = os.path.join(adir, ".app.log")
    fp = open(log_path, "wb")
    proc = subprocess.Popen(
        cmd,
        cwd=adir,
        stdout=fp,
        stderr=subprocess.STDOUT,
        stdin=subprocess.DEVNULL,
        start_new_session=True,
        env=env,
    )
    with APP_LOCK:
        APP_PROCS[sid] = {"proc": proc, "port": port, "started_at": time.time(), "log_path": log_path, "cmd": cmd}
    health_path = str(b.get("health") or "").strip()
    ready = False
    for _ in range(28):
        if proc.poll() is not None:
            break
        if _is_port_open(port, timeout=0.15):
            ready = True
            if health_path.startswith("/"):
                try:
                    c = http.client.HTTPConnection("127.0.0.1", port, timeout=0.5)
                    c.request("GET", health_path)
                    hr = c.getresponse()
                    hr.read(256)
                    c.close()
                    if 200 <= hr.status < 400:
                        break
                except Exception:
                    pass
            else:
                break
        time.sleep(0.12)
    alive = proc.poll() is None
    if not alive:
        with APP_LOCK:
            APP_PROCS.pop(sid, None)
    return {
        "ok": alive,
        "id": sid,
        "running": alive,
        "ready": ready,
        "port": port,
        "pid": proc.pid if alive else None,
        "exit_code": proc.poll(),
        "log_tail": _read_app_log_tail(adir, 40),
        "manifest": manifest,
    }

def _list_app_packages():
    root = _apps_root()
    out = []
    for nm in sorted(os.listdir(root)):
        adir = os.path.join(root, nm)
        if not os.path.isdir(adir):
            continue
        m = _read_manifest(adir)
        if not isinstance(m, dict):
            continue
        sid = _sanitize_app_id(m.get("id") or nm) or nm
        kind = _normalize_app_kind(m)
        android_meta = _normalize_android_meta(m)
        st = _app_runtime_status(sid, m)
        ui = m.get("ui") if isinstance(m.get("ui"), dict) else {}
        ui_entry = str(ui.get("entry") or ("ui/index.html" if kind == "web" else ""))
        ui_path = os.path.join(adir, ui_entry) if ui_entry else ""
        ui_exists = bool(ui_path and os.path.isfile(ui_path))
        ui_size = os.path.getsize(ui_path) if ui_exists else 0
        apk_rel, apk_full = _resolve_app_apk(adir, m) if (kind == "android" or android_meta) else (None, None)
        has_apk = bool(apk_full and os.path.isfile(apk_full))
        apk_filename = os.path.basename(apk_full) if has_apk else ""
        apk_size = os.path.getsize(apk_full) if has_apk else 0
        entry_source = str(android_meta.get("entry_source") or "").strip()
        pkg_name = str(android_meta.get("package_name") or "").strip()
        size_bytes = apk_size if (kind == "android" and has_apk) else ui_size
        if kind == "android" and size_bytes == 0 and entry_source:
            try:
                _, es_full = _safe_rel_path(adir, entry_source)
                if os.path.isfile(es_full):
                    size_bytes = os.path.getsize(es_full)
            except Exception:
                pass
        out.append({
            "id": sid,
            "kind": kind,
            "title": str(m.get("title") or sid),
            "version": str(m.get("version") or "1.0.0"),
            "description": str(m.get("description") or ""),
            "packaged": True,
            "dir": adir,
            "ui_entry": ui_entry,
            "ui_exists": ui_exists,
            "size_bytes": size_bytes,
            "updated_at_ms": int(m.get("updated_at_ms") or (os.path.getmtime(adir) * 1000)),
            "has_backend": st["has_backend"],
            "backend_running": st["running"],
            "backend_pid": st["pid"],
            "port": st["port"],
            "android": android_meta if (kind == "android" or any(android_meta.values())) else None,
            "package_name": pkg_name,
            "has_apk": has_apk,
            "apk_filename": apk_filename,
            "apk_path": apk_rel or str(android_meta.get("apk_path") or ""),
            "apk_size_bytes": apk_size,
            "entry_source": entry_source,
            "requirements": m.get("requirements") if isinstance(m.get("requirements"), dict) else {},
            "manifest": m,
        })
    out.sort(key=lambda x: x.get("updated_at_ms", 0), reverse=True)
    return out

TOKEN = os.environ.get("METHINGS_TOKEN", "")
RUNNER_PORT = int(os.environ.get("METHINGS_RUNNER_PORT", "$AVF_RUNNER_PORT"))
PROXY_PORT = int(os.environ.get("METHINGS_PROXY_PORT", "$AVF_PROXY_PORT"))
HOST_PORT = int(os.environ.get("METHINGS_HOST_PORT", "$AVF_HOST_PORT"))
RFC2217_PROXY_PORT = int(os.environ.get("METHINGS_RFC2217_PROXY_PORT", "33397"))
RFC2217_HOST_PORT = int(os.environ.get("METHINGS_RFC2217_HOST_PORT", "33396"))
ME_CLI_VERSION = $CURRENT_ME_CLI_VERSION
ME_CLI_B64 = "$meCliB64"

def install_me_cli():
    if not ME_CLI_B64:
        return
    try:
        home = os.path.expanduser("~")
        bin_dir = os.path.join(home, ".local", "bin")
        os.makedirs(bin_dir, exist_ok=True)
        me_path = os.path.join(bin_dir, "me")
        data = base64.b64decode(ME_CLI_B64)
        cur = None
        if os.path.isfile(me_path):
            try:
                cur = open(me_path, "rb").read()
            except Exception:
                cur = None
        if cur != data:
            with open(me_path, "wb") as f:
                f.write(data)
            os.chmod(me_path, 0o755)
        bashrc = os.path.join(home, ".bashrc")
        path_line = 'export PATH="${'$'}HOME/.local/bin:${'$'}PATH"'
        try:
            bc = open(bashrc, "r", encoding="utf-8").read() if os.path.isfile(bashrc) else ""
            if ".local/bin" not in bc:
                with open(bashrc, "a", encoding="utf-8") as f:
                    f.write("\n" + path_line + "\n")
        except Exception:
            pass
    except Exception:
        pass

_gw_cache = {"ip": None, "ts": 0.0}

def get_host_gw():
    now = time.time()
    if _gw_cache["ip"] and (now - _gw_cache["ts"]) < 5.0:
        return _gw_cache["ip"]
    try:
        out = subprocess.check_output(["ip", "route", "show", "default"], text=True, timeout=2)
        for line in out.splitlines():
            parts = line.split()
            if "via" in parts:
                ip = parts[parts.index("via") + 1]
                _gw_cache["ip"] = ip
                _gw_cache["ts"] = now
                return ip
    except Exception:
        pass
    return _gw_cache["ip"] or "10.0.2.2"

def _pump(src, dst):
    try:
        while True:
            data = src.recv(16384)
            if not data:
                break
            dst.sendall(data)
    except Exception:
        pass
    finally:
        try:
            dst.shutdown(socket.SHUT_WR)
        except Exception:
            pass

PROXY_RETRY_DEADLINE_S = 35.0
PROXY_MAX_BUFFER_BYTES = 16 * 1024 * 1024

def _parse_http_headers(head_bytes):
    content_length = None
    is_chunked = False
    expect_100 = False
    lines = head_bytes.split(b"\r\n")
    method = lines[0].split(b" ", 1)[0].upper() if lines else b""
    for line in lines[1:]:
        low = line.lower()
        if low.startswith(b"content-length:"):
            try:
                content_length = int(line.split(b":", 1)[1].strip())
            except Exception:
                content_length = None
        elif low.startswith(b"transfer-encoding:") and b"chunked" in low:
            is_chunked = True
        elif low.startswith(b"expect:") and b"100-continue" in low:
            expect_100 = True
    return method, content_length, is_chunked, expect_100

def handle_proxy_client(cli_sock):
    up = None
    try:
        cli_sock.settimeout(10.0)
        buf = b""
        while b"\r\n\r\n" not in buf and len(buf) < 65536:
            chunk = cli_sock.recv(4096)
            if not chunk:
                break
            buf += chunk
        if not buf:
            return
        idx = buf.find(b"\r\n\r\n")
        full_buffered = False
        if idx != -1:
            head = buf[:idx]
            rest = buf[idx + 4:]
            method, content_length, is_chunked, expect_100 = _parse_http_headers(head)
            if not is_chunked and not expect_100:
                if content_length is not None and 0 <= content_length <= PROXY_MAX_BUFFER_BYTES:
                    while len(rest) < content_length:
                        chunk = cli_sock.recv(min(16384, content_length - len(rest)))
                        if not chunk:
                            break
                        rest += chunk
                    full_buffered = len(rest) >= content_length
                elif content_length is None and method in (b"GET", b"HEAD", b"DELETE", b"OPTIONS"):
                    full_buffered = True
            if TOKEN and b"\r\nauthorization:" not in head.lower():
                head = head + ("\r\nAuthorization: Bearer " + TOKEN).encode("utf-8")
            buf = head + b"\r\n\r\n" + rest
        cli_sock.settimeout(None)
        deadline = time.monotonic() + PROXY_RETRY_DEADLINE_S
        first_resp = None
        while True:
            gw = get_host_gw()
            try:
                up = socket.create_connection((gw, HOST_PORT), timeout=3.0)
                up.settimeout(None)
                up.sendall(buf)
                if full_buffered:
                    first_resp = up.recv(16384)
                    if not first_resp:
                        raise ConnectionResetError("upstream closed before response")
                break
            except Exception:
                if up:
                    try:
                        up.close()
                    except Exception:
                        pass
                    up = None
                if time.monotonic() >= deadline:
                    return
                time.sleep(0.25)
        if first_resp:
            cli_sock.sendall(first_resp)
        t1 = threading.Thread(target=_pump, args=(cli_sock, up), daemon=True)
        t2 = threading.Thread(target=_pump, args=(up, cli_sock), daemon=True)
        t1.start()
        t2.start()
        t1.join()
        t2.join()
    except Exception:
        pass
    finally:
        for s in (cli_sock, up):
            if s:
                try:
                    s.close()
                except Exception:
                    pass

def start_local_proxy():
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("127.0.0.1", PROXY_PORT))
    srv.listen(64)
    while True:
        try:
            c, _ = srv.accept()
            threading.Thread(target=handle_proxy_client, args=(c,), daemon=True).start()
        except Exception:
            time.sleep(0.1)

def handle_rfc2217_client(cli_sock):
    up = None
    try:
        gw = get_host_gw()
        up = socket.create_connection((gw, RFC2217_HOST_PORT), timeout=5.0)
        cli_sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        up.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        t1 = threading.Thread(target=_pump, args=(cli_sock, up), daemon=True)
        t2 = threading.Thread(target=_pump, args=(up, cli_sock), daemon=True)
        t1.start()
        t2.start()
        t1.join()
        t2.join()
    except Exception:
        pass
    finally:
        for s in (cli_sock, up):
            if s:
                try:
                    s.close()
                except Exception:
                    pass

def start_rfc2217_proxy():
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("127.0.0.1", RFC2217_PROXY_PORT))
    srv.listen(16)
    while True:
        try:
            c, _ = srv.accept()
            threading.Thread(target=handle_rfc2217_client, args=(c,), daemon=True).start()
        except Exception:
            time.sleep(0.1)

_pty_lock = threading.Lock()
_pty_sessions = {}

class PtySession:
    MAX_BUF = 512 * 1024
    def __init__(self, sid, cols=80, rows=24):
        self.id = sid
        self.master_fd, slave_fd = pty.openpty()
        self._set_winsize(cols, rows)
        env = os.environ.copy()
        home = os.path.expanduser("~")
        env["HOME"] = home
        env["TERM"] = "xterm-256color"
        env["COLORTERM"] = "truecolor"
        env["PATH"] = f"{home}/.local/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
        env["METHINGS_BACKEND"] = "linux_terminal"
        self.proc = subprocess.Popen(
            ["/bin/bash", "-l"],
            stdin=slave_fd,
            stdout=slave_fd,
            stderr=slave_fd,
            cwd=home,
            env=env,
            preexec_fn=os.setsid,
            close_fds=True,
        )
        os.close(slave_fd)
        self.cond = threading.Condition()
        self.buf = bytearray()
        self.base_seq = 0
        self.end_seq = 0
        self.alive = True
        self.last_used = time.time()
        threading.Thread(target=self._reader_loop, daemon=True).start()

    def _set_winsize(self, cols, rows):
        try:
            ws = struct.pack("HHHH", max(4, int(rows)), max(10, int(cols)), 0, 0)
            fcntl.ioctl(self.master_fd, termios.TIOCSWINSZ, ws)
        except Exception:
            pass

    def resize(self, cols, rows):
        self.last_used = time.time()
        self._set_winsize(cols, rows)
        try:
            os.killpg(os.getpgid(self.proc.pid), signal.SIGWINCH)
        except Exception:
            pass

    def write(self, data):
        self.last_used = time.time()
        if self.alive and data:
            os.write(self.master_fd, data)

    def _reader_loop(self):
        try:
            while True:
                r, _, _ = select.select([self.master_fd], [], [], 0.5)
                if r:
                    try:
                        chunk = os.read(self.master_fd, 8192)
                    except OSError:
                        break
                    if not chunk:
                        break
                    with self.cond:
                        self.buf.extend(chunk)
                        self.end_seq += len(chunk)
                        if len(self.buf) > self.MAX_BUF:
                            drop = len(self.buf) - self.MAX_BUF
                            del self.buf[:drop]
                            self.base_seq += drop
                        self.cond.notify_all()
                elif self.proc.poll() is not None:
                    break
        finally:
            with self.cond:
                self.alive = False
                self.cond.notify_all()
            try:
                os.close(self.master_fd)
            except Exception:
                pass

    def poll(self, cursor, wait_ms=400):
        self.last_used = time.time()
        deadline = time.time() + min(2.0, max(0.0, wait_ms / 1000.0))
        with self.cond:
            while self.end_seq <= cursor and self.alive:
                rem = deadline - time.time()
                if rem <= 0:
                    break
                self.cond.wait(timeout=rem)
            start = max(cursor, self.base_seq)
            off = start - self.base_seq
            out = bytes(self.buf[off:]) if off < len(self.buf) else b""
            return self.alive, self.end_seq, out

    def close(self):
        with self.cond:
            self.alive = False
            self.cond.notify_all()
        try:
            os.killpg(os.getpgid(self.proc.pid), signal.SIGHUP)
        except Exception:
            pass
        try:
            self.proc.terminate()
        except Exception:
            pass

class RunnerHandler(BaseHTTPRequestHandler):
    def log_message(self, fmt, *args):
        pass

    def _auth_ok(self):
        if not TOKEN:
            return True
        return self.headers.get("X-Methings-Token", "") == TOKEN

    def _send_json(self, code, obj):
        data = json.dumps(obj).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def _read_json(self):
        n = int(self.headers.get("Content-Length", "0"))
        raw = self.rfile.read(n) if n > 0 else b"{}"
        return json.loads(raw.decode("utf-8"))

    def do_GET(self):
        if not self._auth_ok():
            return self._send_json(401, {"error": "unauthorized"})
        parsed = urllib.parse.urlparse(self.path)
        if parsed.path == "/health":
            return self._send_json(200, {
                "ok": True,
                "user": os.environ.get("USER", "droid"),
                "home": os.path.expanduser("~"),
                "host_gw": get_host_gw(),
                "proxy_port": PROXY_PORT,
                "rfc2217_proxy_port": RFC2217_PROXY_PORT,
                "pty_support": True,
                "me_cli_version": ME_CLI_VERSION,
                "fs_proxy_support": True,
                "proxy_retry_support": True,
                "app_pkg_support": True,
                "android_pkg_support": True,
                "storage_health_support": True,
            })
        if parsed.path == "/health/storage":
            qs = urllib.parse.parse_qs(parsed.query)
            keep_raw = (qs.get("keep_sessions") or [""])[0]
            keep_set = {x.strip() for x in keep_raw.split(",") if x.strip()}
            try:
                max_age_days = max(1, min(365, int((qs.get("max_age_days") or ["14"])[0])))
            except Exception:
                max_age_days = 14
            return self._send_json(200, _collect_storage_health(keep_set, max_age_days))
        if parsed.path == "/apps/list":
            return self._send_json(200, {"ok": True, "root": _apps_root(), "port_range": [APP_PORT_MIN, APP_PORT_MAX], "apps": _list_app_packages()})
        if parsed.path == "/apps/ui":
            qs = urllib.parse.parse_qs(parsed.query)
            raw_id = (qs.get("id") or [""])[0]
            try:
                sid, adir = _app_dir(raw_id)
                m = _read_manifest(adir)
                if not m:
                    return self._send_json(404, {"ok": False, "error": "manifest_not_found"})
                ui = m.get("ui") if isinstance(m.get("ui"), dict) else {}
                _, ui_path = _safe_rel_path(adir, ui.get("entry") or "ui/index.html")
                if not os.path.isfile(ui_path):
                    return self._send_json(404, {"ok": False, "error": "ui_entry_not_found"})
                with open(ui_path, "rb") as f:
                    raw = f.read(4 * 1024 * 1024)
                st = _app_runtime_status(sid, m)
                return self._send_json(200, {"ok": True, "id": sid, "port": st["port"], "running": st["running"], "manifest": m, "html_b64": base64.b64encode(raw).decode("ascii")})
            except Exception as e:
                return self._send_json(400, {"ok": False, "error": str(e)})
        if parsed.path == "/apps/logs":
            qs = urllib.parse.parse_qs(parsed.query)
            raw_id = (qs.get("id") or [""])[0]
            lines = int((qs.get("lines") or ["80"])[0] or "80")
            try:
                sid, adir = _app_dir(raw_id)
                return self._send_json(200, {"ok": True, "id": sid, "logs": _read_app_log_tail(adir, lines)})
            except Exception as e:
                return self._send_json(400, {"ok": False, "error": str(e)})
        if parsed.path == "/apps/export_zip":
            qs = urllib.parse.parse_qs(parsed.query)
            raw_id = (qs.get("id") or [""])[0]
            include_apk = str((qs.get("include_apk") or ["0"])[0]).strip().lower() in ("1", "true", "yes")
            try:
                sid, adir = _app_dir(raw_id)
                m = _read_manifest(adir)
                if not m:
                    return self._send_json(404, {"ok": False, "error": "manifest_not_found"})
                buf = io.BytesIO()
                total_bytes = 0
                file_count = 0
                max_file_bytes = APP_MAX_APK_BYTES if include_apk else 4 * 1024 * 1024
                max_total_bytes = APP_MAX_APK_BYTES if include_apk else 15 * 1024 * 1024
                added_rels = set()
                with zipfile.ZipFile(buf, "w", zipfile.ZIP_DEFLATED) as zf:
                    for root_d, dirs, files in os.walk(adir):
                        dirs[:] = [d for d in dirs if d not in APP_SKIP_DIRS and not d.startswith(".")]
                        for fn in files:
                            if fn == ".app.log" or fn.endswith(".pyc"):
                                continue
                            fp = os.path.join(root_d, fn)
                            rel = os.path.relpath(fp, adir).replace("\\", "/")
                            if _is_secret_export_file(fn, rel):
                                continue
                            fn_low = fn.lower()
                            if not include_apk and fn_low.endswith((".apk", ".idsig", ".aab")):
                                continue
                            sz = os.path.getsize(fp)
                            if sz > max_file_bytes or total_bytes + sz > max_total_bytes or file_count >= 400:
                                continue
                            zf.write(fp, rel)
                            added_rels.add(rel)
                            total_bytes += sz
                            file_count += 1
                    if include_apk:
                        apk_rel, apk_full = _resolve_app_apk(adir, m)
                        if apk_rel and apk_full and apk_rel not in added_rels and os.path.isfile(apk_full):
                            sz = os.path.getsize(apk_full)
                            if sz <= max_file_bytes and total_bytes + sz <= max_total_bytes:
                                zf.write(apk_full, apk_rel)
                                total_bytes += sz
                                file_count += 1
                raw_zip = buf.getvalue()
                return self._send_json(200, {"ok": True, "id": sid, "include_apk": include_apk, "filename": f"{sid}.mtapp.zip", "size_bytes": len(raw_zip), "file_count": file_count, "zip_b64": base64.b64encode(raw_zip).decode("ascii")})
            except Exception as e:
                return self._send_json(400, {"ok": False, "error": str(e)})
        if parsed.path == "/apps/export_apk":
            qs = urllib.parse.parse_qs(parsed.query)
            raw_id = (qs.get("id") or [""])[0]
            try:
                sid, adir = _app_dir(raw_id)
                m = _read_manifest(adir)
                if not m:
                    return self._send_json(404, {"ok": False, "error": "manifest_not_found"})
                apk_rel, apk_full = _resolve_app_apk(adir, m)
                if not apk_full or not os.path.isfile(apk_full):
                    return self._send_json(404, {"ok": False, "error": "apk_not_found"})
                sz = os.path.getsize(apk_full)
                if sz > APP_MAX_APK_BYTES:
                    return self._send_json(413, {"ok": False, "error": "apk_too_large", "size_bytes": sz})
                with open(apk_full, "rb") as f:
                    raw_apk = f.read()
                return self._send_json(200, {
                    "ok": True,
                    "id": sid,
                    "filename": os.path.basename(apk_full),
                    "apk_path": apk_rel,
                    "size_bytes": len(raw_apk),
                    "apk_b64": base64.b64encode(raw_apk).decode("ascii"),
                })
            except Exception as e:
                return self._send_json(400, {"ok": False, "error": str(e)})
        if parsed.path == "/fs/list":
            qs = urllib.parse.parse_qs(parsed.query)
            home = os.path.expanduser("~")
            raw_p = (qs.get("path") or [home])[0] or home
            if raw_p.startswith("~"):
                raw_p = os.path.expanduser(raw_p)
            target = os.path.realpath(raw_p)
            if not os.path.isdir(target):
                return self._send_json(404, {"ok": False, "error": "not_a_directory", "path": target})
            entries = []
            try:
                for name in os.listdir(target):
                    full = os.path.join(target, name)
                    try:
                        st = os.stat(full)
                        is_dir = os.path.isdir(full)
                        entries.append({
                            "name": name,
                            "path": full,
                            "is_dir": is_dir,
                            "size": 0 if is_dir else st.st_size,
                            "mtime": int(st.st_mtime),
                        })
                    except Exception:
                        pass
            except Exception as e:
                return self._send_json(500, {"ok": False, "error": str(e)})
            entries.sort(key=lambda x: (not x["is_dir"], x["name"].lower()))
            parent = os.path.dirname(target) if target != "/" else "/"
            return self._send_json(200, {
                "ok": True,
                "path": target,
                "home": home,
                "parent": parent,
                "entries": entries[:400],
            })
        if parsed.path == "/fs/read":
            qs = urllib.parse.parse_qs(parsed.query)
            raw_p = (qs.get("path") or [""])[0]
            if not raw_p:
                return self._send_json(400, {"ok": False, "error": "missing_path"})
            if raw_p.startswith("~"):
                raw_p = os.path.expanduser(raw_p)
            target = os.path.realpath(raw_p)
            if not os.path.isfile(target):
                return self._send_json(404, {"ok": False, "error": "file_not_found"})
            sz = os.path.getsize(target)
            if sz > 8 * 1024 * 1024:
                return self._send_json(413, {"ok": False, "error": "file_too_large", "size": sz})
            raw = open(target, "rb").read()
            mime = mimetypes.guess_type(target)[0] or "application/octet-stream"
            force_bin = (qs.get("binary") or ["0"])[0] == "1"
            is_bin = force_bin or (b"\x00" in raw[:8192]) or mime.startswith(("image/", "audio/", "video/", "application/pdf", "application/zip"))
            if not is_bin:
                try:
                    txt = raw.decode("utf-8")
                    return self._send_json(200, {
                        "ok": True, "path": target, "name": os.path.basename(target),
                        "size": sz, "mime": mime, "binary": False, "content": txt,
                    })
                except UnicodeDecodeError:
                    is_bin = True
            return self._send_json(200, {
                "ok": True, "path": target, "name": os.path.basename(target),
                "size": sz, "mime": mime, "binary": True,
                "data_b64": base64.b64encode(raw).decode("ascii"),
            })
        if parsed.path == "/pty/poll":
            qs = urllib.parse.parse_qs(parsed.query)
            sid = (qs.get("id") or [""])[0]
            cursor = int((qs.get("cursor") or ["0"])[0] or 0)
            wait_ms = int((qs.get("wait_ms") or ["400"])[0] or 400)
            with _pty_lock:
                sess = _pty_sessions.get(sid)
            if not sess:
                return self._send_json(404, {"ok": False, "error": "session_not_found"})
            alive, new_cursor, data = sess.poll(cursor, wait_ms)
            return self._send_json(200, {
                "ok": True,
                "alive": alive,
                "cursor": new_cursor,
                "data_b64": base64.b64encode(data).decode("ascii") if data else "",
            })
        return self._send_json(404, {"error": "not_found"})

    def do_POST(self):
        if not self._auth_ok():
            return self._send_json(401, {"error": "unauthorized"})
        parsed = urllib.parse.urlparse(self.path)
        try:
            if parsed.path == "/pty/open":
                req = self._read_json()
                cols = int(req.get("cols") or 80)
                rows = int(req.get("rows") or 24)
                with _pty_lock:
                    if len(_pty_sessions) >= 4:
                        oldest_id = min(_pty_sessions, key=lambda k: _pty_sessions[k].last_used)
                        _pty_sessions.pop(oldest_id).close()
                    sid = uuid.uuid4().hex[:12]
                    sess = PtySession(sid, cols=cols, rows=rows)
                    _pty_sessions[sid] = sess
                return self._send_json(200, {"ok": True, "id": sid, "cursor": 0})
            if parsed.path == "/pty/input":
                req = self._read_json()
                sid = req.get("id", "")
                b64 = req.get("data_b64", "")
                with _pty_lock:
                    sess = _pty_sessions.get(sid)
                if not sess:
                    return self._send_json(404, {"ok": False, "error": "session_not_found"})
                sess.write(base64.b64decode(b64) if b64 else b"")
                return self._send_json(200, {"ok": True})
            if parsed.path == "/pty/resize":
                req = self._read_json()
                sid = req.get("id", "")
                cols = int(req.get("cols") or 80)
                rows = int(req.get("rows") or 24)
                with _pty_lock:
                    sess = _pty_sessions.get(sid)
                if not sess:
                    return self._send_json(404, {"ok": False, "error": "session_not_found"})
                sess.resize(cols, rows)
                return self._send_json(200, {"ok": True})
            if parsed.path == "/pty/close":
                req = self._read_json()
                sid = req.get("id", "")
                with _pty_lock:
                    sess = _pty_sessions.pop(sid, None)
                if sess:
                    sess.close()
                return self._send_json(200, {"ok": True})
            if parsed.path == "/fs/write":
                req = self._read_json()
                raw_p = req.get("path", "")
                if not raw_p:
                    return self._send_json(400, {"ok": False, "error": "missing_path"})
                if raw_p.startswith("~"):
                    raw_p = os.path.expanduser(raw_p)
                target = os.path.abspath(raw_p)
                os.makedirs(os.path.dirname(target), exist_ok=True)
                if "data_b64" in req and req["data_b64"] is not None:
                    raw = base64.b64decode(req["data_b64"])
                else:
                    raw = (req.get("content") or "").encode("utf-8")
                with open(target, "wb") as f:
                    f.write(raw)
                return self._send_json(200, {"ok": True, "path": target, "size": len(raw)})
            if parsed.path == "/fs/mkdir":
                req = self._read_json()
                raw_p = req.get("path", "")
                if not raw_p:
                    return self._send_json(400, {"ok": False, "error": "missing_path"})
                if raw_p.startswith("~"):
                    raw_p = os.path.expanduser(raw_p)
                target = os.path.abspath(raw_p)
                os.makedirs(target, exist_ok=True)
                return self._send_json(200, {"ok": True, "path": target})
            if parsed.path == "/fs/delete":
                req = self._read_json()
                raw_p = req.get("path", "")
                if not raw_p:
                    return self._send_json(400, {"ok": False, "error": "missing_path"})
                if raw_p.startswith("~"):
                    raw_p = os.path.expanduser(raw_p)
                target = os.path.realpath(raw_p)
                home = os.path.realpath(os.path.expanduser("~"))
                if target in ("/", home, "/root", "/home", "/etc", "/usr", "/var"):
                    return self._send_json(403, {"ok": False, "error": "protected_path"})
                if os.path.isdir(target):
                    shutil.rmtree(target)
                elif os.path.exists(target):
                    os.remove(target)
                return self._send_json(200, {"ok": True, "path": target})
            if parsed.path == "/apps/save":
                req = self._read_json()
                sid, adir = _app_dir(req.get("id"))
                os.makedirs(adir, exist_ok=True)
                prev = _read_manifest(adir) or {}
                kind_raw = str(req.get("kind") or prev.get("kind") or "web").strip().lower()
                kind = "android" if kind_raw == "android" else "web"
                title = str(req.get("title") or prev.get("title") or sid).strip()
                version = str(req.get("version") or prev.get("version") or "1.0.0").strip()
                desc = str(req.get("description") if "description" in req else prev.get("description", "")).strip()
                ui_in = req.get("ui") if isinstance(req.get("ui"), dict) else {}
                prev_ui = prev.get("ui") if isinstance(prev.get("ui"), dict) else {}
                ui_out = None
                if kind == "web" or req.get("ui_html") is not None or req.get("ui_entry") or ui_in or prev_ui:
                    ui_entry_raw = str(req.get("ui_entry") or ui_in.get("entry") or prev_ui.get("entry") or "ui/index.html").strip()
                    ui_entry, ui_full = _safe_rel_path(adir, ui_entry_raw)
                    fullscreen = bool(req.get("fullscreen", ui_in.get("fullscreen", prev_ui.get("fullscreen", True))))
                    if req.get("ui_html") is not None:
                        os.makedirs(os.path.dirname(ui_full), exist_ok=True)
                        with open(ui_full, "w", encoding="utf-8") as f:
                            f.write(str(req.get("ui_html")))
                    ui_out = {"entry": ui_entry, "fullscreen": fullscreen}
                files_map = req.get("files")
                if isinstance(files_map, dict):
                    for rel_k, content in files_map.items():
                        _, ffull = _safe_rel_path(adir, rel_k)
                        os.makedirs(os.path.dirname(ffull), exist_ok=True)
                        with open(ffull, "w", encoding="utf-8") as f:
                            f.write(str(content))
                android_in = req.get("android") if isinstance(req.get("android"), dict) else {}
                prev_android = _normalize_android_meta(prev)
                android_out = None
                has_android_fields = (
                    kind == "android"
                    or bool(android_in)
                    or any(k in req for k in ("package_name", "apk_path", "entry_source", "repo_url"))
                    or any(prev_android.values())
                )
                if has_android_fields:
                    pkg_name = str(req.get("package_name") if "package_name" in req else (android_in.get("package_name") if "package_name" in android_in else prev_android.get("package_name", ""))).strip()
                    apk_path_raw = str(req.get("apk_path") if "apk_path" in req else (android_in.get("apk_path") if "apk_path" in android_in else prev_android.get("apk_path", ""))).strip()
                    entry_src_raw = str(req.get("entry_source") if "entry_source" in req else (android_in.get("entry_source") if "entry_source" in android_in else prev_android.get("entry_source", ""))).strip()
                    repo_url = str(req.get("repo_url") if "repo_url" in req else (android_in.get("repo_url") if "repo_url" in android_in else prev_android.get("repo_url", ""))).strip()
                    apk_path_clean = _safe_rel_path(adir, apk_path_raw)[0] if apk_path_raw else ""
                    entry_src_clean = _safe_rel_path(adir, entry_src_raw)[0] if entry_src_raw else ""
                    android_out = {
                        "package_name": pkg_name,
                        "apk_path": apk_path_clean,
                        "entry_source": entry_src_clean,
                        "repo_url": repo_url,
                    }
                backend_out = None
                if "backend" in req:
                    b_in = req.get("backend")
                    if isinstance(b_in, dict) and (b_in.get("command") or b_in.get("entry")):
                        prev_b = prev.get("backend") if isinstance(prev.get("backend"), dict) else {}
                        pref_port = b_in.get("port") or prev_b.get("port")
                        alloc_port = _allocate_app_port(sid, pref_port)
                        entry = str(b_in.get("entry") or prev_b.get("entry") or "server.py").strip()
                        cmd = b_in.get("command") or prev_b.get("command") or (["node", entry] if entry.endswith(".js") else ["python3", entry])
                        backend_out = {
                            "entry": entry,
                            "command": cmd,
                            "port": alloc_port,
                            "health": str(b_in.get("health") if "health" in b_in else prev_b.get("health", "")).strip(),
                            "env": b_in.get("env") if isinstance(b_in.get("env"), dict) else (prev_b.get("env") if isinstance(prev_b.get("env"), dict) else {}),
                        }
                elif isinstance(prev.get("backend"), dict):
                    backend_out = prev.get("backend")
                    if not backend_out.get("port"):
                        backend_out["port"] = _allocate_app_port(sid, None)
                reqs_out = req.get("requirements") if isinstance(req.get("requirements"), dict) else (prev.get("requirements") if isinstance(prev.get("requirements"), dict) else {})
                manifest = {
                    "schema": "methings-app/v1",
                    "id": sid,
                    "kind": kind,
                    "title": title,
                    "version": version,
                    "description": desc,
                    "ui": ui_out,
                    "android": android_out,
                    "backend": backend_out,
                    "requirements": reqs_out,
                    "updated_at_ms": int(time.time() * 1000),
                }
                with open(os.path.join(adir, APP_MANIFEST_NAME), "w", encoding="utf-8") as f:
                    json.dump(manifest, f, indent=2, ensure_ascii=False)
                apk_rel, apk_full = _resolve_app_apk(adir, manifest) if (kind == "android" or android_out) else (None, None)
                has_apk = bool(apk_full and os.path.isfile(apk_full))
                return self._send_json(200, {
                    "ok": True,
                    "id": sid,
                    "kind": kind,
                    "dir": adir,
                    "port": (backend_out or {}).get("port"),
                    "android": android_out,
                    "package_name": (android_out or {}).get("package_name", ""),
                    "has_apk": has_apk,
                    "apk_filename": os.path.basename(apk_full) if has_apk else "",
                    "apk_path": apk_rel or (android_out or {}).get("apk_path", ""),
                    "entry_source": (android_out or {}).get("entry_source", ""),
                    "manifest": manifest,
                })
            if parsed.path == "/apps/start":
                req = self._read_json()
                res = _start_app_backend(req.get("id"))
                return self._send_json(200 if res.get("ok") else 400, res)
            if parsed.path == "/apps/stop":
                req = self._read_json()
                sid, _ = _app_dir(req.get("id"))
                stopped = _stop_app_backend(sid)
                return self._send_json(200, {"ok": True, "id": sid, "stopped": stopped})
            if parsed.path == "/apps/delete":
                req = self._read_json()
                sid, adir = _app_dir(req.get("id"))
                _stop_app_backend(sid)
                existed = os.path.isdir(adir)
                if existed:
                    shutil.rmtree(adir)
                return self._send_json(200, {"ok": existed, "id": sid})
            if parsed.path == "/apps/import_zip":
                req = self._read_json()
                raw_b64 = req.get("zip_b64") or ""
                if not raw_b64:
                    return self._send_json(400, {"ok": False, "error": "missing_zip_b64"})
                zbytes = base64.b64decode(raw_b64)
                with zipfile.ZipFile(io.BytesIO(zbytes), "r") as zf:
                    names = [n.replace("\\", "/").lstrip("/") for n in zf.namelist()]
                    manifest_entry = None
                    strip_prefix = ""
                    if APP_MANIFEST_NAME in names:
                        manifest_entry = APP_MANIFEST_NAME
                    else:
                        cands = [n for n in names if n.endswith("/" + APP_MANIFEST_NAME) and n.count("/") == 1]
                        if len(cands) == 1:
                            manifest_entry = cands[0]
                            strip_prefix = cands[0].split("/", 1)[0] + "/"
                    if not manifest_entry:
                        return self._send_json(400, {"ok": False, "error": "missing_methings_app_json"})
                    orig_manifest_name = next((n for n in zf.namelist() if n.replace("\\", "/").lstrip("/") == manifest_entry), manifest_entry)
                    m_raw = json.loads(zf.read(orig_manifest_name).decode("utf-8"))
                    fallback_stem = str(req.get("filename") or "").strip()
                    for suf in (".mtapp.zip", ".zip"):
                        if fallback_stem.lower().endswith(suf):
                            fallback_stem = fallback_stem[:-len(suf)]
                    sid, adir = _app_dir(req.get("id") or m_raw.get("id") or fallback_stem)
                    _stop_app_backend(sid)
                    os.makedirs(adir, exist_ok=True)
                    extracted = 0
                    for zi in zf.infolist():
                        if zi.is_dir():
                            continue
                        rel = zi.filename.replace("\\", "/").lstrip("/")
                        if strip_prefix and rel.startswith(strip_prefix):
                            rel = rel[len(strip_prefix):]
                        if not rel or ".." in rel.split("/") or rel == ".app.log":
                            continue
                        _, dest = _safe_rel_path(adir, rel)
                        os.makedirs(os.path.dirname(dest), exist_ok=True)
                        with open(dest, "wb") as out_f:
                            out_f.write(zf.read(zi.filename))
                        extracted += 1
                m = _read_manifest(adir) or m_raw
                m["id"] = sid
                kind = _normalize_app_kind(m)
                m["kind"] = kind
                b = m.get("backend")
                reallocated_port = None
                if isinstance(b, dict) and (b.get("command") or b.get("entry")):
                    reallocated_port = _allocate_app_port(sid, b.get("port"))
                    b["port"] = reallocated_port
                m["updated_at_ms"] = int(time.time() * 1000)
                with open(os.path.join(adir, APP_MANIFEST_NAME), "w", encoding="utf-8") as f:
                    json.dump(m, f, indent=2, ensure_ascii=False)
                android_meta = _normalize_android_meta(m)
                apk_rel, apk_full = _resolve_app_apk(adir, m) if (kind == "android" or any(android_meta.values())) else (None, None)
                has_apk = bool(apk_full and os.path.isfile(apk_full))
                reqs = m.get("requirements") if isinstance(m.get("requirements"), dict) else {}
                has_reqs = bool(reqs.get("pip") or reqs.get("apt") or reqs.get("npm"))
                return self._send_json(200, {
                    "ok": True,
                    "id": sid,
                    "kind": kind,
                    "dir": adir,
                    "port": reallocated_port,
                    "extracted_files": extracted,
                    "has_requirements": has_reqs,
                    "android": android_meta if (kind == "android" or any(android_meta.values())) else None,
                    "package_name": android_meta.get("package_name", ""),
                    "has_apk": has_apk,
                    "apk_filename": os.path.basename(apk_full) if has_apk else "",
                    "entry_source": android_meta.get("entry_source", ""),
                    "manifest": m,
                })
            if parsed.path == "/vmproxy":
                req = self._read_json()
                port = int(req.get("port") or 0)
                if port < 1024 or port > 65535 or port in (RUNNER_PORT, PROXY_PORT, HOST_PORT):
                    return self._send_json(400, {"ok": False, "error": "invalid_port"})
                method = (req.get("method") or "GET").upper()
                sub_path = req.get("path") or "/"
                if not sub_path.startswith("/"):
                    sub_path = "/" + sub_path
                body_b64 = req.get("body_b64") or ""
                body_bytes = base64.b64decode(body_b64) if body_b64 else None
                hdrs = {}
                if req.get("content_type"):
                    hdrs["Content-Type"] = req["content_type"]
                if req.get("accept"):
                    hdrs["Accept"] = req["accept"]
                conn = http.client.HTTPConnection("127.0.0.1", port, timeout=12)
                try:
                    conn.request(method, sub_path, body=body_bytes, headers=hdrs)
                    resp = conn.getresponse()
                    data = resp.read(8 * 1024 * 1024)
                    ct = resp.getheader("Content-Type") or "application/octet-stream"
                    loc = resp.getheader("Location") or ""
                    return self._send_json(200, {
                        "ok": True,
                        "status": resp.status,
                        "content_type": ct,
                        "location": loc,
                        "body_b64": base64.b64encode(data).decode("ascii"),
                    })
                finally:
                    conn.close()
            if parsed.path == "/health/storage/clean":
                req = self._read_json()
                mode = str(req.get("mode") or "safe").strip().lower()
                cats = req.get("categories") if isinstance(req.get("categories"), list) else []
                keep_list = req.get("keep_sessions") if isinstance(req.get("keep_sessions"), list) else []
                keep_set = {str(x).strip() for x in keep_list if str(x).strip()}
                try:
                    max_age_days = max(1, min(365, int(req.get("max_age_days", 14))))
                except Exception:
                    max_age_days = 14
                run_fstrim = bool(req.get("run_fstrim", True))
                return self._send_json(200, _clean_storage(mode, cats, keep_set, max_age_days, run_fstrim))
            if parsed.path != "/exec":
                return self._send_json(404, {"error": "not_found"})
            req = self._read_json()
            script = req.get("script", "")
            log_name = req.get("log_name") or "methings_exec.log"
            safe_log = os.path.basename(log_name)
            if safe_log.startswith("methings_chat_") and safe_log.endswith(".log"):
                _prune_chat_logs(keep=20)
            log_path = os.path.join(os.path.expanduser("~"), ".methings", safe_log)
            env = os.environ.copy()
            home = os.path.expanduser("~")
            env["HOME"] = home
            env["PATH"] = f"{home}/.local/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            env["METHINGS_BACKEND"] = "linux_terminal"
            fp = open(log_path, "wb")
            script_bytes = script.encode("utf-8") if isinstance(script, str) else bytes(script)
            if len(script_bytes) > 65536:
                import tempfile
                sf = tempfile.NamedTemporaryFile(prefix="methings_exec_", suffix=".sh", delete=False)
                sf.write(script_bytes)
                sf.close()
                os.chmod(sf.name, 0o700)
                cmd = ["/bin/bash", "-lc", f'trap "rm -f {sf.name}" EXIT; bash "{sf.name}"']
            else:
                cmd = ["/bin/bash", "-lc", script]
            proc = subprocess.Popen(
                cmd,
                stdout=fp,
                stderr=subprocess.STDOUT,
                stdin=subprocess.DEVNULL,
                start_new_session=True,
                env=env,
            )
            fp.close()
            return self._send_json(200, {"ok": True, "pid": proc.pid, "log": log_path})
        except Exception as e:
            return self._send_json(500, {"ok": False, "error": str(e)})

# --- Storage & I/O Health Monitor ---
IO_LOCK = threading.Lock()
IO_HISTORY = {}  # pid -> list of (ts, write_bytes, comm, cmdline)
IO_STATE = {
    "available": False,
    "last_sample_ms": 0,
    "total_5m_bytes": 0,
    "top_writers": [],
    "burst_alert": False,
    "burst_threshold_bytes": 200 * 1024 * 1024,
}
LOG_MAX_BYTES = 4 * 1024 * 1024
LOG_TAIL_KEEP_BYTES = 256 * 1024

def _truncate_log_keep_tail(path, max_bytes=LOG_MAX_BYTES, keep_bytes=LOG_TAIL_KEEP_BYTES):
    try:
        if not os.path.isfile(path):
            return 0
        sz = os.path.getsize(path)
        if sz <= max_bytes:
            return 0
        with open(path, "r+b") as f:
            f.seek(max(0, sz - keep_bytes))
            tail = f.read(keep_bytes)
            f.seek(0)
            f.write(tail)
            f.truncate()
        return max(0, sz - len(tail))
    except Exception:
        return 0

def _prune_chat_logs(keep=20):
    freed = 0
    try:
        mdir = os.path.join(os.path.expanduser("~"), ".methings")
        if not os.path.isdir(mdir):
            return 0
        logs = []
        for fn in os.listdir(mdir):
            if fn.startswith("methings_chat_") and fn.endswith(".log"):
                fp = os.path.join(mdir, fn)
                try:
                    st = os.stat(fp)
                    logs.append((st.st_mtime, st.st_size, fp))
                except Exception:
                    pass
        logs.sort(reverse=True)
        for _, sz, fp in logs[keep:]:
            try:
                os.remove(fp)
                freed += sz
            except Exception:
                pass
    except Exception:
        pass
    return freed

def _run_auto_log_hygiene():
    home = os.path.expanduser("~")
    _prune_chat_logs(keep=20)
    _truncate_log_keep_tail(os.path.join(home, ".methings", "runner.log"))
    _truncate_log_keep_tail("/tmp/methings_runner.log")
    apps_root = _apps_root()
    if os.path.isdir(apps_root):
        try:
            for d in os.listdir(apps_root):
                lp = os.path.join(apps_root, d, ".app.log")
                if os.path.isfile(lp):
                    _truncate_log_keep_tail(lp)
        except Exception:
            pass

def _sample_proc_io():
    now = time.time()
    my_uid = os.getuid()
    seen = set()
    readable = 0
    try:
        entries = os.listdir("/proc")
    except Exception:
        return
    for name in entries:
        if not name.isdigit():
            continue
        pid = int(name)
        pdir = f"/proc/{pid}"
        try:
            st = os.stat(pdir)
            if st.st_uid != my_uid:
                continue
            with open(f"{pdir}/io", "r", encoding="utf-8", errors="ignore") as f:
                io_txt = f.read()
            readable += 1
            wb = 0
            wchar = 0
            for line in io_txt.splitlines():
                if line.startswith("write_bytes:"):
                    wb = int(line.split(":", 1)[1].strip())
                elif line.startswith("wchar:"):
                    wchar = int(line.split(":", 1)[1].strip())
            metric = wb if wb > 0 else wchar
            try:
                comm = open(f"{pdir}/comm", "r", encoding="utf-8", errors="ignore").read().strip()
            except Exception:
                comm = f"pid-{pid}"
            try:
                cmd = open(f"{pdir}/cmdline", "rb").read().replace(b"\x00", b" ").decode("utf-8", errors="ignore").strip()[:160]
            except Exception:
                cmd = comm
            seen.add(pid)
            with IO_LOCK:
                hist = IO_HISTORY.setdefault(pid, [])
                hist.append((now, metric, comm, cmd))
                cutoff = now - 310.0
                while len(hist) > 2 and hist[0][0] < cutoff:
                    hist.pop(0)
        except Exception:
            continue
    with IO_LOCK:
        for dead in [p for p in list(IO_HISTORY.keys()) if p not in seen]:
            del IO_HISTORY[dead]
        writers = []
        total_5m = 0
        burst = False
        thresh = IO_STATE["burst_threshold_bytes"]
        for pid, hist in IO_HISTORY.items():
            if not hist:
                continue
            first_ts, first_b, _, _ = hist[0]
            last_ts, last_b, comm, cmd = hist[-1]
            delta = max(0, last_b - first_b)
            total_5m += delta
            if delta >= thresh:
                burst = True
            app_id = ""
            m_app = re.search(r"/apps/([A-Za-z0-9_.-]+)", cmd)
            if m_app:
                app_id = m_app.group(1)
            if delta > 0 or last_b >= 4 * 1024 * 1024:
                writers.append({
                    "pid": pid,
                    "name": comm,
                    "cmd": cmd,
                    "app_id": app_id,
                    "write_5m_bytes": delta,
                    "total_write_bytes": last_b,
                })
        writers.sort(key=lambda x: (x["write_5m_bytes"], x["total_write_bytes"]), reverse=True)
        if total_5m >= thresh * 2:
            burst = True
        IO_STATE["available"] = readable > 0
        IO_STATE["last_sample_ms"] = int(now * 1000)
        IO_STATE["total_5m_bytes"] = total_5m
        IO_STATE["top_writers"] = writers[:6]
        IO_STATE["burst_alert"] = burst

def _start_io_monitor():
    def _loop():
        ticks = 0
        while True:
            try:
                _sample_proc_io()
                if ticks % 20 == 0:
                    _run_auto_log_hygiene()
            except Exception:
                pass
            ticks += 1
            time.sleep(30)
    threading.Thread(target=_loop, daemon=True).start()

def _dir_size_bounded(root, max_files=25000, older_than_sec=0, allowed_exts=None):
    total = 0
    count = 0
    truncated = False
    if not os.path.exists(root):
        return 0, 0, False
    now = time.time()
    stack = [root]
    while stack:
        cur = stack.pop()
        try:
            with os.scandir(cur) as it:
                for entry in it:
                    if count >= max_files:
                        truncated = True
                        return total, count, truncated
                    try:
                        if entry.is_symlink():
                            continue
                        if entry.is_dir(follow_symlinks=False):
                            stack.append(entry.path)
                        elif entry.is_file(follow_symlinks=False):
                            st = entry.stat(follow_symlinks=False)
                            if older_than_sec > 0 and (now - st.st_mtime) < older_than_sec:
                                continue
                            if allowed_exts is not None:
                                low = entry.name.lower()
                                if not any(low.endswith(ext) for ext in allowed_exts):
                                    continue
                            total += st.st_size
                            count += 1
                    except Exception:
                        pass
        except Exception:
            pass
    return total, count, truncated

def _cli_log_dirs(home):
    return [
        os.path.join(home, ".claude", "projects"),
        os.path.join(home, ".claude", "debug"),
        os.path.join(home, ".claude", "file-history"),
        os.path.join(home, ".claude", "todos"),
        os.path.join(home, ".codex", "sessions"),
        os.path.join(home, ".codex", "log"),
        os.path.join(home, ".gemini", "tmp"),
    ]

CLI_LOG_SAFE_EXTS = (".jsonl", ".log", ".txt", ".out", ".err", ".tmp", ".cache")

def _collect_storage_health(keep_sessions, max_age_days=14):
    home = os.path.expanduser("~")
    fs_info = {"total_bytes": 0, "free_bytes": 0, "used_bytes": 0, "used_pct": 0.0}
    try:
        stv = os.statvfs(home)
        total_b = stv.f_frsize * stv.f_blocks
        free_b = stv.f_frsize * stv.f_bavail
        used_b = max(0, total_b - free_b)
        pct = round((used_b / total_b) * 100.0, 1) if total_b > 0 else 0.0
        fs_info = {"total_bytes": total_b, "free_bytes": free_b, "used_bytes": used_b, "used_pct": pct}
    except Exception:
        pass

    now = time.time()
    # 1) Safe: runner & turn logs + stale /tmp/methings_*
    runner_log_bytes = 0
    runner_log_count = 0
    mdir = os.path.join(home, ".methings")
    if os.path.isdir(mdir):
        chat_logs = []
        for fn in os.listdir(mdir):
            fp = os.path.join(mdir, fn)
            if not os.path.isfile(fp):
                continue
            try:
                st = os.stat(fp)
            except Exception:
                continue
            if fn.startswith("methings_chat_") and fn.endswith(".log"):
                chat_logs.append((st.st_mtime, st.st_size))
            elif fn.endswith(".log") and st.st_size > LOG_TAIL_KEEP_BYTES:
                runner_log_bytes += (st.st_size - LOG_TAIL_KEEP_BYTES)
                runner_log_count += 1
        chat_logs.sort(reverse=True)
        for _, sz in chat_logs[5:]:
            runner_log_bytes += sz
            runner_log_count += 1
    try:
        for fn in os.listdir("/tmp"):
            if fn.startswith("methings_") or fn.startswith("fv_"):
                fp = os.path.join("/tmp", fn)
                try:
                    st = os.stat(fp)
                    if os.path.isfile(fp) and (now - st.st_mtime) > 3600:
                        runner_log_bytes += st.st_size
                        runner_log_count += 1
                except Exception:
                    pass
    except Exception:
        pass

    # 2) Safe: oversized ~/apps/*/.app.log
    app_log_bytes = 0
    app_log_count = 0
    apps_root = _apps_root()
    if os.path.isdir(apps_root):
        try:
            for d in os.listdir(apps_root):
                lp = os.path.join(apps_root, d, ".app.log")
                if os.path.isfile(lp):
                    sz = os.path.getsize(lp)
                    if sz > LOG_TAIL_KEEP_BYTES:
                        app_log_bytes += (sz - LOG_TAIL_KEEP_BYTES)
                        app_log_count += 1
        except Exception:
            pass

    # 3) Safe: package caches (pip, uv, npm, gradle, apt)
    pkg_cache_dirs = [
        os.path.join(home, ".cache", "pip"),
        os.path.join(home, ".cache", "uv"),
        os.path.join(home, ".npm", "_cacache"),
        os.path.join(home, ".gradle", "caches"),
        "/var/cache/apt/archives",
    ]
    pkg_bytes = 0
    pkg_count = 0
    for d in pkg_cache_dirs:
        if os.path.isdir(d) and os.access(d, os.W_OK):
            b, c, _ = _dir_size_bounded(d, max_files=20000)
            pkg_bytes += b
            pkg_count += c

    # 4) Deep: old CLI session/debug traces (> max_age_days)
    age_sec = max_age_days * 86400
    cli_bytes = 0
    cli_count = 0
    for d in _cli_log_dirs(home):
        if os.path.isdir(d):
            b, c, _ = _dir_size_bounded(d, max_files=20000, older_than_sec=age_sec, allowed_exts=CLI_LOG_SAFE_EXTS)
            cli_bytes += b
            cli_count += c

    # 5) Deep: orphaned ~/sessions/<sid> directories (only when Android passes keep_sessions)
    orphan_bytes = 0
    orphan_count = 0
    sess_root = os.path.join(home, "sessions")
    if keep_sessions and os.path.isdir(sess_root):
        try:
            for name in os.listdir(sess_root):
                full = os.path.join(sess_root, name)
                if os.path.isdir(full) and name not in keep_sessions:
                    b, _, _ = _dir_size_bounded(full, max_files=8000)
                    orphan_bytes += b
                    orphan_count += 1
        except Exception:
            pass

    # Protected informational sizes
    apps_sz, _, _ = _dir_size_bounded(apps_root, max_files=15000)
    ws_sz, _, _ = _dir_size_bounded(os.path.join(home, "workspace"), max_files=15000)

    categories = [
        {"id": "linux_runner_logs", "tier": "safe", "bytes": runner_log_bytes, "count": runner_log_count},
        {"id": "linux_app_logs", "tier": "safe", "bytes": app_log_bytes, "count": app_log_count},
        {"id": "linux_pkg_caches", "tier": "safe", "bytes": pkg_bytes, "count": pkg_count},
        {"id": "linux_cli_logs", "tier": "deep", "bytes": cli_bytes, "count": cli_count, "max_age_days": max_age_days},
        {"id": "linux_orphan_sessions", "tier": "deep", "bytes": orphan_bytes, "count": orphan_count},
    ]

    with IO_LOCK:
        io_copy = {
            "available": IO_STATE["available"],
            "last_sample_ms": IO_STATE["last_sample_ms"],
            "total_5m_bytes": IO_STATE["total_5m_bytes"],
            "top_writers": list(IO_STATE["top_writers"]),
            "burst_alert": IO_STATE["burst_alert"],
            "burst_threshold_bytes": IO_STATE["burst_threshold_bytes"],
        }

    return {
        "ok": True,
        "fs": fs_info,
        "io_monitor": io_copy,
        "categories": categories,
        "protected": {
            "apps_bytes": apps_sz,
            "workspace_bytes": ws_sz,
        },
    }

def _clean_dir_contents(root, older_than_sec=0, allowed_exts=None):
    freed = 0
    removed = 0
    if not os.path.isdir(root):
        return 0, 0
    now = time.time()
    for dirpath, dirnames, filenames in os.walk(root, topdown=False, followlinks=False):
        for fn in filenames:
            fp = os.path.join(dirpath, fn)
            try:
                if os.path.islink(fp):
                    continue
                st = os.stat(fp)
                if older_than_sec > 0 and (now - st.st_mtime) < older_than_sec:
                    continue
                if allowed_exts is not None:
                    low = fn.lower()
                    if not any(low.endswith(ext) for ext in allowed_exts):
                        continue
                os.remove(fp)
                freed += st.st_size
                removed += 1
            except Exception:
                pass
        if dirpath != root:
            try:
                if not os.listdir(dirpath):
                    os.rmdir(dirpath)
            except Exception:
                pass
    return freed, removed

def _clean_storage(mode, categories, keep_sessions, max_age_days=14, run_fstrim=True):
    home = os.path.expanduser("~")
    if mode == "safe":
        selected = {"linux_runner_logs", "linux_app_logs", "linux_pkg_caches"}
    else:
        allowed = {"linux_runner_logs", "linux_app_logs", "linux_pkg_caches", "linux_cli_logs", "linux_orphan_sessions"}
        selected = {str(c).strip() for c in categories if str(c).strip() in allowed}

    results = []
    total_freed = 0
    now = time.time()

    if "linux_runner_logs" in selected:
        freed = _prune_chat_logs(keep=5)
        mdir = os.path.join(home, ".methings")
        if os.path.isdir(mdir):
            for fn in os.listdir(mdir):
                if fn.endswith(".log") and not fn.startswith("methings_chat_"):
                    freed += _truncate_log_keep_tail(os.path.join(mdir, fn), max_bytes=LOG_TAIL_KEEP_BYTES, keep_bytes=LOG_TAIL_KEEP_BYTES)
        freed += _truncate_log_keep_tail("/tmp/methings_runner.log", max_bytes=LOG_TAIL_KEEP_BYTES, keep_bytes=LOG_TAIL_KEEP_BYTES)
        try:
            for fn in os.listdir("/tmp"):
                if fn.startswith("methings_") or fn.startswith("fv_"):
                    fp = os.path.join("/tmp", fn)
                    try:
                        st = os.stat(fp)
                        if os.path.isfile(fp) and (now - st.st_mtime) > 3600:
                            os.remove(fp)
                            freed += st.st_size
                    except Exception:
                        pass
        except Exception:
            pass
        total_freed += freed
        results.append({"id": "linux_runner_logs", "freed_bytes": freed})

    if "linux_app_logs" in selected:
        freed = 0
        apps_root = _apps_root()
        if os.path.isdir(apps_root):
            for d in os.listdir(apps_root):
                lp = os.path.join(apps_root, d, ".app.log")
                if os.path.isfile(lp):
                    freed += _truncate_log_keep_tail(lp, max_bytes=LOG_TAIL_KEEP_BYTES, keep_bytes=LOG_TAIL_KEEP_BYTES)
        total_freed += freed
        results.append({"id": "linux_app_logs", "freed_bytes": freed})

    if "linux_pkg_caches" in selected:
        freed = 0
        for d in [
            os.path.join(home, ".cache", "pip"),
            os.path.join(home, ".cache", "uv"),
            os.path.join(home, ".npm", "_cacache"),
            os.path.join(home, ".gradle", "caches"),
        ]:
            if os.path.isdir(d) and os.access(d, os.W_OK):
                f_b, _ = _clean_dir_contents(d)
                freed += f_b
        apt_dir = "/var/cache/apt/archives"
        if os.path.isdir(apt_dir) and os.access(apt_dir, os.W_OK):
            f_b, _ = _clean_dir_contents(apt_dir, allowed_exts=(".deb",))
            freed += f_b
        total_freed += freed
        results.append({"id": "linux_pkg_caches", "freed_bytes": freed})

    if "linux_cli_logs" in selected:
        freed = 0
        age_sec = max(1, max_age_days) * 86400
        for d in _cli_log_dirs(home):
            if os.path.isdir(d):
                f_b, _ = _clean_dir_contents(d, older_than_sec=age_sec, allowed_exts=CLI_LOG_SAFE_EXTS)
                freed += f_b
        total_freed += freed
        results.append({"id": "linux_cli_logs", "freed_bytes": freed})

    if "linux_orphan_sessions" in selected and keep_sessions:
        freed = 0
        sess_root = os.path.join(home, "sessions")
        if os.path.isdir(sess_root):
            for name in os.listdir(sess_root):
                full = os.path.join(sess_root, name)
                if os.path.isdir(full) and name not in keep_sessions:
                    b, _, _ = _dir_size_bounded(full, max_files=8000)
                    try:
                        shutil.rmtree(full)
                        freed += b
                    except Exception:
                        pass
        total_freed += freed
        results.append({"id": "linux_orphan_sessions", "freed_bytes": freed})

    fstrim_ok = False
    if run_fstrim and total_freed > 0:
        try:
            r = subprocess.run(["fstrim", "/"], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=5)
            fstrim_ok = (r.returncode == 0)
        except Exception:
            fstrim_ok = False

    return {
        "ok": True,
        "mode": mode,
        "freed_bytes": total_freed,
        "results": results,
        "fstrim_ok": fstrim_ok,
    }

if __name__ == "__main__":
    install_me_cli()
    _start_io_monitor()
    if os.environ.get("METHINGS_DISABLE_PROXIES", "0") != "1":
        threading.Thread(target=start_local_proxy, daemon=True).start()
        threading.Thread(target=start_rfc2217_proxy, daemon=True).start()
    bind_host = os.environ.get("METHINGS_RUNNER_BIND", "0.0.0.0")
    httpd = ThreadingHTTPServer((bind_host, RUNNER_PORT), RunnerHandler)
    httpd.serve_forever()
    """.trimIndent()
    }

    fun buildAvfBootstrapScript(accessToken: String): String {
        val safeTok = accessToken.replace("'", "")
        return """
#!/usr/bin/env bash
set -euo pipefail

echo "=== me.things Android Linux Terminal (AVF) Setup ==="
SUDO=""
if [ "${'$'}(id -u)" != "0" ] && command -v sudo >/dev/null 2>&1; then
  SUDO="sudo"
fi

NEED_PKGS=""
for cmd in curl git python3; do
  command -v "${'$'}cmd" >/dev/null 2>&1 || NEED_PKGS="${'$'}NEED_PKGS ${'$'}cmd"
done
if [ -n "${'$'}NEED_PKGS" ]; then
  echo "Installing prerequisites:${'$'}NEED_PKGS ..."
  ${'$'}SUDO apt-get update -y
  ${'$'}SUDO apt-get install -y -o Dpkg::Options::="--force-confold" curl git ca-certificates gnupg python3
fi

mkdir -p "${'$'}HOME/.methings" "${'$'}HOME/.local/bin" "${'$'}HOME/workspace"
chmod 700 "${'$'}HOME/.methings"

cat <<'PYEOF' > "${'$'}HOME/.methings/runner.py"
${buildAvfRunnerPythonSource()}
PYEOF
chmod 700 "${'$'}HOME/.methings/runner.py"

cat <<ENVEOF > "${'$'}HOME/.methings/runner.env"
METHINGS_TOKEN=$safeTok
METHINGS_RUNNER_PORT=$AVF_RUNNER_PORT
METHINGS_PROXY_PORT=$AVF_PROXY_PORT
METHINGS_HOST_PORT=$AVF_HOST_PORT
ENVEOF
chmod 600 "${'$'}HOME/.methings/runner.env"

# Migrate any existing MCP configs inside AVF from 33390 -> $AVF_PROXY_PORT so AVF port-forwarding never steals host 33390
for _cfg in "${'$'}HOME/.claude.json" "${'$'}HOME/.codex/config.toml" "${'$'}HOME/.gemini/antigravity/mcp_config.json" "${'$'}HOME/.config/antigravity/mcp_config.json"; do
  if [ -f "${'$'}_cfg" ] && grep -q "127.0.0.1:$AVF_HOST_PORT" "${'$'}_cfg" 2>/dev/null; then
    sed -i "s|127.0.0.1:$AVF_HOST_PORT|127.0.0.1:$AVF_PROXY_PORT|g" "${'$'}_cfg" 2>/dev/null || true
  fi
done

USER_NAME="${'$'}(whoami)"
HOME_DIR="${'$'}HOME"
CAN_SUDO_NOPASS=0
if [ "${'$'}(id -u)" = "0" ]; then
  CAN_SUDO_NOPASS=1
elif command -v sudo >/dev/null 2>&1 && sudo -n true 2>/dev/null; then
  CAN_SUDO_NOPASS=1
fi
if [ "${'$'}CAN_SUDO_NOPASS" = "1" ] && command -v systemctl >/dev/null 2>&1 && [ -d /run/systemd/system ]; then
  ${'$'}SUDO tee /etc/systemd/system/methings-runner.service >/dev/null <<SVCEOF
[Unit]
Description=me.things AVF Linux Terminal Runner
After=network-online.target

[Service]
Type=simple
User=${'$'}USER_NAME
Environment=HOME=${'$'}HOME_DIR
EnvironmentFile=${'$'}HOME_DIR/.methings/runner.env
ExecStart=/usr/bin/python3 ${'$'}HOME_DIR/.methings/runner.py
KillMode=process
Restart=always
RestartSec=2

[Install]
WantedBy=multi-user.target
SVCEOF
  ${'$'}SUDO systemctl daemon-reload
  ${'$'}SUDO systemctl enable methings-runner.service >/dev/null 2>&1 || true
  nohup bash -lc "sleep 0.5; ${'$'}SUDO systemctl restart methings-runner.service" >/dev/null 2>&1 &
else
  nohup bash -lc "sleep 0.5; pkill -f '${'$'}HOME/.methings/runner.py' 2>/dev/null || true; sleep 0.3; set -a; source '${'$'}HOME/.methings/runner.env'; set +a; nohup /usr/bin/python3 '${'$'}HOME/.methings/runner.py' > '${'$'}HOME/.methings/runner.log' 2>&1 &" >/dev/null 2>&1 &
fi

for _i in 1 2 3 4 5 6; do
  if curl -fsS -H "X-Methings-Token: $safeTok" "http://127.0.0.1:$AVF_RUNNER_PORT/health" >/dev/null 2>&1; then
    break
  fi
  sleep 0.5
done

GW="${'$'}(ip route | awk '/default/{print ${'$'}3}' | head -n 1)"
curl -fsS -X POST "http://127.0.0.1:$AVF_PROXY_PORT/termux/progress" \
  -H 'Content-Type: application/json' \
  -d "{\"event\":\"avf_ready\",\"user\":\"${'$'}USER_NAME\",\"host_gw\":\"${'$'}GW\"}" >/dev/null 2>&1 || true

echo ""
echo "OK! me.things Linux Terminal (AVF) runner is active on port $AVF_RUNNER_PORT."
echo "Returning to me.things automatically (tap Allow if a port-forward prompt appears)..."
        """.trimIndent()
    }

    /**
     * Queries ground-truth installed & signed-in status directly from the active Linux environment
     * (binary presence + actual OAuth token / credentials files / ~/.methings_env).
     */
    fun syncRealCliStates(force: Boolean = false) {
        val st = _status.value
        if (st.backend == LinuxBackend.TERMUX) {
            if (!st.termuxInstalled || !st.runCommandGranted || !st.externalAppsReady) return
        } else {
            if (!st.linuxTerminalReady) return
        }
        if (st.installingCli != null || st.authenticatingCli != null) return
        val now = System.currentTimeMillis()
        if (!force && (now - lastStateSyncMs) < 8_000L) return
        lastStateSyncMs = now

        val inner = """
            export PATH="${'$'}HOME/.local/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            INST=""; AUTH=""; VERS=""
            add_i() { [ -n "${'$'}INST" ] && INST="${'$'}INST,"; INST="${'$'}INST\"${'$'}1\""; }
            add_a() { [ -n "${'$'}AUTH" ] && AUTH="${'$'}AUTH,"; AUTH="${'$'}AUTH\"${'$'}1\""; }
            add_v() { [ -z "${'$'}2" ] && return; [ -n "${'$'}VERS" ] && VERS="${'$'}VERS,"; VERS="${'$'}VERS\"${'$'}1\":\"${'$'}2\""; }
            if [ -x "${'$'}HOME/.local/bin/agy" ]; then
              add_i agy
              V=${'$'}("${'$'}HOME/.local/bin/agy" --version 2>/dev/null | grep -oE '[0-9]+\.[0-9]+\.[0-9]+' | head -n 1 || true)
              add_v agy "${'$'}V"
            fi
            if command -v claude >/dev/null 2>&1; then
              add_i claude
              V=${'$'}(claude --version 2>/dev/null | grep -oE '[0-9]+\.[0-9]+\.[0-9]+' | head -n 1 || true)
              add_v claude "${'$'}V"
            fi
            if command -v codex >/dev/null 2>&1; then
              add_i codex
              V=${'$'}(codex --version 2>/dev/null | grep -oE '[0-9]+\.[0-9]+\.[0-9]+' | head -n 1 || true)
              add_v codex "${'$'}V"
            fi
            if [ -s "${'$'}HOME/.gemini/antigravity-cli/antigravity-oauth-token-unified" ] || [ -s "${'$'}HOME/.gemini/antigravity-cli/antigravity-oauth-token" ] || grep -q '^export GEMINI_API_KEY=' ~/.methings_env 2>/dev/null || ( [ -x "${'$'}HOME/.local/bin/agy" ] && "${'$'}HOME/.local/bin/agy" login --status >/dev/null 2>&1 ); then add_a agy; fi
            if [ -s "${'$'}HOME/.claude/.credentials.json" ] || grep -q '^export ANTHROPIC_API_KEY=' ~/.methings_env 2>/dev/null; then add_a claude; fi
            if [ -s "${'$'}HOME/.codex/auth.json" ] || grep -q '^export OPENAI_API_KEY=' ~/.methings_env 2>/dev/null; then add_a codex; fi
            GH_INST=false; GH_VER=""; GH_AUTH=false; GH_USER=""
            if command -v gh >/dev/null 2>&1; then
              GH_INST=true
              GH_VER=${'$'}(gh --version 2>/dev/null | grep -oE '[0-9]+\.[0-9]+\.[0-9]+' | head -n 1 || true)
              GH_ST=${'$'}(gh auth status -h github.com 2>&1 || true)
              if printf '%s' "${'$'}GH_ST" | grep -qiE 'Logged in to github\.com'; then
                GH_AUTH=true
                GH_USER=${'$'}(printf '%s\n' "${'$'}GH_ST" | sed -nE 's/.*account[[:space:]]+([A-Za-z0-9_-]+).*/\1/p' | head -n 1 || true)
                [ -z "${'$'}GH_USER" ] && GH_USER=${'$'}(printf '%s\n' "${'$'}GH_ST" | sed -nE 's/.*as[[:space:]]+([A-Za-z0-9_-]+).*/\1/p' | head -n 1 || true)
              fi
            fi
            GIT_NAME=${'$'}(git config --global --get user.name 2>/dev/null | tr '\r\n' ' ' | sed 's/["\\]//g' | cut -c1-80 || true)
            GIT_EMAIL=${'$'}(git config --global --get user.email 2>/dev/null | tr '\r\n' ' ' | sed 's/["\\]//g' | cut -c1-120 || true)
            curl -sS -X POST "$PROGRESS_URL" -H 'Content-Type: application/json' \
              -d "{\"event\":\"state_sync\",\"base\":true,\"installed\":[${'$'}INST],\"authed\":[${'$'}AUTH],\"versions\":{${'$'}VERS},\"gh\":{\"installed\":${'$'}GH_INST,\"version\":\"${'$'}GH_VER\",\"authenticated\":${'$'}GH_AUTH,\"username\":\"${'$'}GH_USER\",\"git_name\":\"${'$'}GIT_NAME\",\"git_email\":\"${'$'}GIT_EMAIL\"}}" >/dev/null 2>&1 || true
        """.trimIndent()
        runLinuxBash(inner, _status.value.statusText, logName = "methings_sync.log", background = true)
    }

    private fun loadPersistedStatus(): TermuxStatus {
        val savedBackend = LinuxBackend.entries.firstOrNull {
            it.id == prefs.getString(KEY_LINUX_BACKEND, null)
        } ?: LinuxBackend.TERMUX
        val instKey = if (savedBackend == LinuxBackend.LINUX_TERMINAL) KEY_AVF_INSTALLED_CLIS else KEY_INSTALLED_CLIS
        val authKey = if (savedBackend == LinuxBackend.LINUX_TERMINAL) KEY_AVF_AUTH_CLIS else KEY_AUTH_CLIS
        val rawSet = prefs.getStringSet(instKey, emptySet()) ?: emptySet()
        val clis = CliHarness.entries.filter { it.id in rawSet }.toSet()
        val rawAuth = prefs.getStringSet(authKey, emptySet()) ?: emptySet()
        val authClis = CliHarness.entries.filter { it.id in rawAuth }.toSet()
        val savedSelected = prefs.getString(KEY_SELECTED_CLI, null)
        val selected = CliHarness.entries.firstOrNull { it.id == savedSelected }
            ?: authClis.firstOrNull()
            ?: clis.firstOrNull()
            ?: CliHarness.CLAUDE
        val savedModels = buildMap {
            CliHarness.entries.forEach { cli ->
                val m = prefs.getString(KEY_SELECTED_MODEL_PREFIX + cli.id, "").orEmpty().trim()
                if (m.isNotEmpty()) put(cli, m)
            }
        }
        val bKey = savedBackend.id
        val savedGh = GitHubCliStatus(
            installed = prefs.getBoolean(KEY_GITHUB_INSTALLED_PREFIX + bKey, false),
            version = prefs.getString(KEY_GITHUB_VERSION_PREFIX + bKey, "").orEmpty(),
            authenticated = prefs.getBoolean(KEY_GITHUB_AUTHED_PREFIX + bKey, false),
            username = prefs.getString(KEY_GITHUB_USER_PREFIX + bKey, "").orEmpty(),
            gitName = prefs.getString(KEY_GITHUB_GIT_NAME_PREFIX + bKey, "").orEmpty(),
            gitEmail = prefs.getString(KEY_GITHUB_GIT_EMAIL_PREFIX + bKey, "").orEmpty(),
            defaultRepo = prefs.getString(KEY_GITHUB_DEFAULT_REPO, DEFAULT_GITHUB_ISSUE_REPO) ?: DEFAULT_GITHUB_ISSUE_REPO,
            autoReactOwner = prefs.getBoolean(KEY_GITHUB_AUTO_REACT_OWNER, false),
        )
        return TermuxStatus(
            backend = savedBackend,
            linuxTerminalInstalled = isLinuxTerminalAvailable(),
            avfConfigured = prefs.getBoolean(KEY_AVF_CONFIGURED, false),
            externalAppsReady = prefs.getBoolean(KEY_EXTERNAL_APPS_READY, false),
            baseUbuntuReady = prefs.getBoolean(KEY_BASE_UBUNTU_READY, false),
            installedClis = clis,
            authenticatedClis = authClis,
            selectedCli = selected,
            selectedModels = savedModels,
            github = savedGh,
        )
    }

    fun selectActiveCli(cli: CliHarness) {
        prefs.edit().putString(KEY_SELECTED_CLI, cli.id).apply()
        _status.value = _status.value.copy(selectedCli = cli)
    }

    fun selectModelForCli(cli: CliHarness, model: String) {
        val clean = model.trim()
        prefs.edit().putString(KEY_SELECTED_MODEL_PREFIX + cli.id, clean).apply()
        val next = _status.value.selectedModels.toMutableMap()
        if (clean.isEmpty()) next.remove(cli) else next[cli] = clean
        _status.value = _status.value.copy(selectedModels = next)
    }

    val modelRefresh = ConcurrentHashMap<String, String>()

    fun fetchAgyModelsIfNeeded(force: Boolean = false): String? {
        val st = _status.value
        if (!st.linuxReady || CliHarness.ANTIGRAVITY !in st.installedClis) return null
        if (!force && st.availableAgyModels.isNotEmpty()) return null
        val requestId = java.util.UUID.randomUUID().toString()
        modelRefresh["agy"] = requestId
        val inner = """
            ITEMS=""
            while IFS=${'$'}'\t' read -r ID LABEL; do
              [ -z "${'$'}ID" ] && continue
              case "${'$'}ID" in Fetching*) continue ;; esac
              ID_E=${'$'}(printf '%s' "${'$'}ID" | tr '"' "'" | tr -d '\r\n')
              LB_E=${'$'}(printf '%s' "${'$'}LABEL" | tr '"' "'" | tr -d '\r\n')
              [ -z "${'$'}LB_E" ] && LB_E="${'$'}ID_E"
              [ -n "${'$'}ITEMS" ] && ITEMS="${'$'}ITEMS,"
              ITEMS="${'$'}ITEMS{\"id\":\"${'$'}ID_E\",\"label\":\"${'$'}LB_E\"}"
            done < <(timeout 25s "${'$'}HOME/.local/bin/agy" models 2>/dev/null)
            curl -sS -X POST "$PROGRESS_URL" -H 'Content-Type: application/json' \
              -d "{\"event\":\"agy_models\",\"request_id\":\"$requestId\",\"models\":[${'$'}ITEMS]}" >/dev/null 2>&1 || true
        """.trimIndent()
        runLinuxBash(inner, _status.value.statusText, logName = "methings_models.log", background = true)
            .onFailure { modelRefresh.replace("agy", requestId, "$requestId:error") }
        return requestId
    }

    fun fetchCodexModelsIfNeeded(force: Boolean = false): String? {
        val st = _status.value
        if (!st.linuxReady || CliHarness.CODEX !in st.installedClis) return null
        if (!force && st.availableCodexModels.isNotEmpty()) return null
        val requestId = java.util.UUID.randomUUID().toString()
        modelRefresh["codex"] = requestId
        val inner = """
            python3 - <<'PY'
import json, subprocess, urllib.request

models = []
try:
    p = subprocess.Popen(
        ['timeout', '25s', 'codex', 'app-server'],
        stdin=subprocess.PIPE,
        stdout=subprocess.PIPE,
        stderr=subprocess.DEVNULL,
        text=True,
    )
    p.stdin.write(json.dumps({"jsonrpc":"2.0","id":1,"method":"initialize","params":{"clientInfo":{"name":"methings","version":"2.0"}}}) + "\n")
    p.stdin.write(json.dumps({"jsonrpc":"2.0","method":"initialized"}) + "\n")
    p.stdin.write(json.dumps({"jsonrpc":"2.0","id":2,"method":"model/list","params":{}}) + "\n")
    p.stdin.flush()
    for _ in range(25):
        line = p.stdout.readline()
        if not line:
            break
        try:
            obj = json.loads(line)
        except Exception:
            continue
        if obj.get("id") == 2 and isinstance(obj.get("result"), dict):
            for m in obj["result"].get("data", []) or []:
                if not isinstance(m, dict) or m.get("hidden"):
                    continue
                mid = str(m.get("id") or m.get("model") or "").strip()
                if not mid:
                    continue
                label = str(m.get("displayName") or mid).strip()
                if m.get("isDefault"):
                    label = f"{label} (Default)"
                models.append({"id": mid, "label": label})
            break
    try:
        p.terminate()
    except Exception:
        pass
except Exception:
    pass

payload = json.dumps({"event": "codex_models", "request_id": "$requestId", "models": models}).encode("utf-8")
req = urllib.request.Request("$PROGRESS_URL", data=payload, headers={"Content-Type": "application/json"}, method="POST")
try:
    urllib.request.urlopen(req, timeout=5)
except Exception:
    pass
PY
        """.trimIndent()
        runLinuxBash(inner, _status.value.statusText, logName = "methings_codex_models.log", background = true)
            .onFailure { modelRefresh.replace("codex", requestId, "$requestId:error") }
        return requestId
    }

    private val pendingFastVision = ConcurrentHashMap<String, CompletableDeferred<String>>()

    fun onFastVisionResult(reqId: String, text: String) {
        pendingFastVision.remove(reqId)?.complete(text.trim())
    }

    /**
     * Lightweight one-shot fast vision query via the user's already-authenticated Termux CLI
     * (Antigravity Gemini Flash or Claude Haiku), used by `ask_ai()` inside `run_script` and
     * `ask_target` inside `robot_drive_leg` when no direct API key is configured.
     */
    suspend fun runFastVisionCheck(
        prompt: String,
        imageBase64Jpeg: String?,
        timeoutMs: Long = 22_000L,
    ): String? {
        val st = _status.value
        if (!st.linuxReady || st.authenticatedClis.isEmpty()) return null
        val cli = when {
            CliHarness.ANTIGRAVITY in st.authenticatedClis -> CliHarness.ANTIGRAVITY
            CliHarness.CLAUDE in st.authenticatedClis -> CliHarness.CLAUDE
            else -> st.authenticatedClis.first()
        }
        val reqId = java.util.UUID.randomUUID().toString().replace("-", "").take(10)
        val attachDir = File(context.cacheDir, "attachments").apply { mkdirs() }
        val promptFile = "fv_p_${reqId}.txt"
        val imgFile = if (!imageBase64Jpeg.isNullOrBlank()) "fv_i_${reqId}.jpg" else null
        File(attachDir, promptFile).writeText(prompt, Charsets.UTF_8)
        if (imgFile != null && imageBase64Jpeg != null) {
            runCatching {
                val bytes = android.util.Base64.decode(imageBase64Jpeg, android.util.Base64.DEFAULT)
                File(attachDir, imgFile).writeBytes(bytes)
            }
        }

        val deferred = CompletableDeferred<String>()
        pendingFastVision[reqId] = deferred

        val imgFetchLine = if (imgFile != null) {
            "curl -fsS \"$ATTACHMENTS_BASE_URL/$imgFile\" -o /tmp/$imgFile 2>/dev/null || true"
        } else ""
        val imgHint = if (imgFile != null) {
            "Inspect the image at /tmp/$imgFile carefully. "
        } else ""
        val runCmd = when (cli) {
            CliHarness.ANTIGRAVITY ->
                "timeout 20 \"${'$'}HOME/.local/bin/agy\" -p \"${'$'}FULL_PROMPT\" --model gemini-4-hydrogen-low --print-timeout 18s </dev/null 2>/dev/null"
            CliHarness.CLAUDE ->
                "timeout 20 claude -p \"${'$'}FULL_PROMPT\" --model haiku </dev/null 2>/dev/null"
            CliHarness.CODEX ->
                "timeout 20 codex exec --skip-git-repo-check \"${'$'}FULL_PROMPT\" </dev/null 2>/dev/null"
        }
        val inner = """
            export PATH="${'$'}HOME/.local/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            export BROWSER=/bin/true
            [ -f ~/.methings_env ] && source ~/.methings_env
            $imgFetchLine
            PROMPT_BODY=${'$'}(curl -fsS "$ATTACHMENTS_BASE_URL/$promptFile" 2>/dev/null || true)
            FULL_PROMPT="$imgHint${'$'}PROMPT_BODY"
            OUT=${'$'}($runCmd || true)
            curl -sS -X POST "$FAST_VISION_URL?req_id=$reqId" -H 'Content-Type: text/plain; charset=utf-8' --data-binary "${'$'}OUT" >/dev/null 2>&1 || true
            rm -f /tmp/$imgFile 2>/dev/null || true
        """.trimIndent()
        runLinuxBash(inner, _status.value.statusText, logName = "methings_fv.log", background = true)

        return try {
            withTimeoutOrNull(timeoutMs.coerceIn(5_000L, 35_000L)) { deferred.await() }
        } finally {
            pendingFastVision.remove(reqId)
            runCatching { File(attachDir, promptFile).delete() }
            if (imgFile != null) runCatching { File(attachDir, imgFile).delete() }
        }
    }

    /**
     * Launches a headless streaming turn of the selected external CLI (Antigravity / Claude / Codex)
     * inside Termux Ubuntu and forwards every JSONL event in real time to POST /termux/chat_event.
     */
    fun runCliChatTurn(
        cli: CliHarness,
        streamSpeech: Boolean = false,
        runId: String,
        prompt: String,
        cliSessionId: String? = null,
        sessionId: String = "",
        attachmentName: String? = null,
        attachmentBase64: String? = null,
        attachmentText: String? = null,
    ): Result<Unit> {
        val safeRunId = runId.replace(Regex("[^A-Za-z0-9_-]"), "").take(24).ifEmpty { "run" }
        val safeSessionId = sessionId.replace(Regex("[^A-Za-z0-9_-]"), "_").take(48).ifEmpty { "default" }
        val attachDir = File(context.cacheDir, "attachments").apply { mkdirs() }

        // Save prompt & any attached image/file to local cache and fetch over 127.0.0.1:33390/attachments
        // so the Termux RUN_COMMAND Intent stays tiny (< 2KB) and NEVER hits Android's 1MB Binder TransactionTooLargeException!
        val promptFileName = "prompt_${safeRunId}.txt"
        val promptSb = StringBuilder(prompt)
        if (!attachmentBase64.isNullOrBlank() || !attachmentText.isNullOrBlank()) {
            val kind = if (!attachmentBase64.isNullOrBlank()) "image" else "text file"
            val label = attachmentName ?: if (!attachmentBase64.isNullOrBlank()) "image.jpg" else "file.txt"
            if (promptSb.isNotEmpty()) promptSb.append("\n\n")
            promptSb.append("[User attached $kind \"$label\" — call methings MCP tool `attachment_get` to inspect it directly via MCP.]")
        }
        File(attachDir, promptFileName).writeText(promptSb.toString(), Charsets.UTF_8)

        // Prune old attachment cache files (keep latest 30)
        runCatching {
            attachDir.listFiles()
                ?.sortedByDescending { it.lastModified() }
                ?.drop(30)
                ?.forEach { it.delete() }
        }

        val safeSessId = cliSessionId?.replace(Regex("[^A-Za-z0-9_-]"), "")?.take(96).orEmpty()
        val safeModel = _status.value.selectedModels[cli]
            ?.replace(Regex("[^A-Za-z0-9._:/-]"), "")
            ?.take(80)
            .orEmpty()
        val scopedMcpUrl = "$MCP_URL?run=$safeRunId&session=$safeSessionId"
        val claudeMcpConfigPath = "/tmp/methings_mcp_${safeRunId}.json"
        val cliCmd = buildCliChatCommand(
            cli = cli,
            safeSessId = safeSessId,
            safeModel = safeModel,
            streamSpeech = streamSpeech,
            scopedMcpUrl = scopedMcpUrl,
            claudeMcpConfigPath = claudeMcpConfigPath,
        )
        val eventEndpoint = "$CHAT_EVENT_URL?run_id=$safeRunId&cli=${cli.id}"
        val effectiveMcpUrl = if (_status.value.backend == LinuxBackend.LINUX_TERMINAL && activeAvfProxyPort != AVF_HOST_PORT) {
            "http://127.0.0.1:$activeAvfProxyPort/mcp"
        } else {
            MCP_URL
        }
        val guideText = WORKSPACE_GUIDE_CONTENT.replace("http://127.0.0.1:$AVF_HOST_PORT/mcp", effectiveMcpUrl)
        val guideB64 = android.util.Base64.encodeToString(
            guideText.toByteArray(Charsets.UTF_8),
            android.util.Base64.NO_WRAP,
        )
        val ensureCliMcp = when (cli) {
            CliHarness.CLAUDE -> """
            cat <<'MCPEOF' > '$claudeMcpConfigPath'
{"mcpServers":{"methings":{"type":"http","url":"$scopedMcpUrl","headers":{"X-Methings-Run-Id":"$safeRunId","X-Methings-Session-Id":"$safeSessionId"}}}}
MCPEOF
            python3 - <<'PY' >/dev/null 2>&1 || true
import json, os
p = os.path.expanduser('~/.claude.json')
d = {}
if os.path.exists(p):
    try:
        with open(p, 'r', encoding='utf-8') as f:
            d = json.load(f) or {}
    except Exception:
        d = {}
ms = d.setdefault('mcpServers', {})
want = {'type': 'http', 'url': '$MCP_URL'}
if ms.get('methings') != want:
    ms['methings'] = want
    with open(p, 'w', encoding='utf-8') as f:
        json.dump(d, f, indent=2)
PY
            """.trimIndent()
            CliHarness.CODEX -> """
            mkdir -p "${'$'}HOME/.codex"
            if ! grep -q '^\[mcp_servers\.methings\]' "${'$'}HOME/.codex/config.toml" 2>/dev/null; then
              printf '\n[mcp_servers.methings]\nurl = "%s"\n' "$MCP_URL" >> "${'$'}HOME/.codex/config.toml"
            elif ! grep -q "$MCP_URL" "${'$'}HOME/.codex/config.toml" 2>/dev/null; then
              sed -i -E 's#http://127\.0\.0\.1:[0-9]+/mcp#$MCP_URL#g' "${'$'}HOME/.codex/config.toml" 2>/dev/null || true
            fi
            """.trimIndent()
            else -> ""
        }
        val inner = """
            export PATH="${'$'}HOME/.local/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            export BROWSER=/bin/true
            export METHINGS_SESSION_ID="$safeSessionId"
            export METHINGS_RUN_ID="$safeRunId"
            export METHINGS_MCP_URL="$scopedMcpUrl"
            [ -f ~/.methings_env ] && source ~/.methings_env
            SESSION_WORKDIR="${'$'}HOME/sessions/$safeSessionId"
            mkdir -p "${'$'}HOME/workspace" "${'$'}SESSION_WORKDIR"
            if ! grep -q 'methings-guide:$WORKSPACE_GUIDE_VERSION' "${'$'}HOME/workspace/AGENTS.md" 2>/dev/null || ! grep -q '$effectiveMcpUrl' "${'$'}HOME/workspace/AGENTS.md" 2>/dev/null; then
              printf '%s' '$guideB64' | base64 -d > "${'$'}HOME/workspace/AGENTS.md"
            fi
            ln -sf "${'$'}HOME/workspace/AGENTS.md" "${'$'}SESSION_WORKDIR/AGENTS.md" 2>/dev/null || cp -f "${'$'}HOME/workspace/AGENTS.md" "${'$'}SESSION_WORKDIR/AGENTS.md" 2>/dev/null || true
            if grep -q 'methings-guide:' "${'$'}HOME/workspace/CLAUDE.md" 2>/dev/null; then
              rm -f "${'$'}HOME/workspace/CLAUDE.md"
            fi
            cd "${'$'}SESSION_WORKDIR"
            $ensureCliMcp
            curl -fsSL --retry 15 --retry-delay 1 --retry-all-errors --connect-timeout 3 "$ATTACHMENTS_BASE_URL/$promptFileName" -o /tmp/methings_prompt_${safeRunId}.txt
            PROMPT=${'$'}(cat /tmp/methings_prompt_${safeRunId}.txt)
            rm -f /tmp/methings_prompt_${safeRunId}.txt /tmp/methings_chat_${safeRunId}.err /tmp/methings_chat_${safeRunId}.pipe
            mkfifo /tmp/methings_chat_${safeRunId}.pipe
            (
              $cliCmd > /tmp/methings_chat_${safeRunId}.pipe 2> /tmp/methings_chat_${safeRunId}.err
              echo ${'$'}? > /tmp/methings_chat_${safeRunId}.rc
            ) &
            CLI_WRAPPER_PID=${'$'}!
            echo "${'$'}CLI_WRAPPER_PID" > /tmp/methings_chat_${safeRunId}.pid
            while IFS= read -r LINE; do
              case "${'$'}LINE" in
                \{*)
                  curl -sS --retry 30 --retry-delay 1 --retry-all-errors --connect-timeout 3 --max-time 45 -X POST "$eventEndpoint" -H 'Content-Type: application/json' --data-binary "${'$'}LINE" >/dev/null 2>&1 || true
                  ;;
              esac
            done < /tmp/methings_chat_${safeRunId}.pipe
            wait "${'$'}CLI_WRAPPER_PID" 2>/dev/null || true
            RC=${'$'}(cat /tmp/methings_chat_${safeRunId}.rc 2>/dev/null || echo 0)
            ERR_TAIL=${'$'}(tail -n 3 /tmp/methings_chat_${safeRunId}.err 2>/dev/null | tr '\r\n' ' ' | tr '"' "'" | cut -c1-220)
            rm -f /tmp/methings_chat_${safeRunId}.pipe /tmp/methings_chat_${safeRunId}.rc /tmp/methings_chat_${safeRunId}.err /tmp/methings_chat_${safeRunId}.pid '$claudeMcpConfigPath'
            curl -sS --retry 30 --retry-delay 1 --retry-all-errors --connect-timeout 3 --max-time 45 -X POST "$eventEndpoint" -H 'Content-Type: application/json' \
              -d "{\"_methings_done\":true,\"rc\":${'$'}RC,\"stderr_tail\":\"${'$'}ERR_TAIL\"}" >/dev/null 2>&1 || true
        """.trimIndent()
        return runLinuxBash(
            innerScript = inner,
            label = "${cli.displayName} 実行中...",
            logName = "methings_chat_${cli.id}_${safeRunId}.log",
            background = true,
            useWakeLock = true,
        )
    }

    /**
     * Immediately stops a specific CLI chat turn (when [runId] is provided) or all active CLI turns.
     */
    fun cancelCliChatTurn(runId: String? = null) {
        val safeRunId = runId?.replace(Regex("[^A-Za-z0-9_-]"), "")?.take(24).orEmpty()
        val inner = if (safeRunId.isNotEmpty()) {
            """
            PID_FILE="/tmp/methings_chat_${safeRunId}.pid"
            if [ -f "${'$'}PID_FILE" ]; then
              PID=${'$'}(cat "${'$'}PID_FILE" 2>/dev/null || true)
              if [ -n "${'$'}PID" ]; then
                pkill -TERM -P "${'$'}PID" 2>/dev/null || true
                kill -TERM "${'$'}PID" 2>/dev/null || true
              fi
              rm -f "${'$'}PID_FILE"
            fi
            rm -f "/tmp/methings_mcp_${safeRunId}.json"
            """.trimIndent()
        } else {
            """
            for PF in /tmp/methings_chat_*.pid /tmp/methings_chat_active.pid; do
              if [ -f "${'$'}PF" ]; then
                PID=${'$'}(cat "${'$'}PF" 2>/dev/null || true)
                if [ -n "${'$'}PID" ]; then
                  pkill -TERM -P "${'$'}PID" 2>/dev/null || true
                  kill -TERM "${'$'}PID" 2>/dev/null || true
                fi
                rm -f "${'$'}PF"
              fi
            done
            rm -f /tmp/methings_mcp_*.json
            pkill -f 'agy -p|claude -p|codex exec' 2>/dev/null || true
            """.trimIndent()
        }
        runLinuxBash(inner, "停止しました", logName = "methings_cancel.log", background = true)
    }

    fun refreshStatus(): TermuxStatus {
        val pkgInfo = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    TERMUX_PACKAGE,
                    PackageManager.PackageInfoFlags.of(0),
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(TERMUX_PACKAGE, 0)
            }
        } catch (_: Exception) {
            null
        }
        val installed = pkgInfo != null
        val granted = ContextCompat.checkSelfPermission(context, PERM_RUN_COMMAND) ==
            PackageManager.PERMISSION_GRANTED
        val avfInstalled = isLinuxTerminalAvailable()

        val cur = _status.value
        val staleJob = cur.installingCli != null &&
            lastCliJobProgressMs > 0L &&
            (System.currentTimeMillis() - lastCliJobProgressMs) > CLI_JOB_STALE_TIMEOUT_MS
        if (staleJob) {
            lastCliJobProgressMs = 0L
        }
        val useTermuxPersisted = cur.backend == LinuxBackend.TERMUX
        val clis = if (useTermuxPersisted) {
            if (installed) {
                val rawSet = prefs.getStringSet(KEY_INSTALLED_CLIS, emptySet()) ?: emptySet()
                CliHarness.entries.filter { it.id in rawSet }.toSet()
            } else emptySet()
        } else cur.installedClis
        val authClis = if (useTermuxPersisted) {
            if (installed) {
                val rawAuth = prefs.getStringSet(KEY_AUTH_CLIS, emptySet()) ?: emptySet()
                CliHarness.entries.filter { it.id in rawAuth }.toSet()
            } else emptySet()
        } else cur.authenticatedClis

        val next = cur.copy(
            linuxTerminalInstalled = avfInstalled,
            installingCli = if (staleJob) null else cur.installingCli,
            runningJobLabel = if (staleJob) null else cur.runningJobLabel,
            jobProgress = if (staleJob) 0 else cur.jobProgress,
            updatingQueue = if (staleJob) emptyList() else cur.updatingQueue,
            errorText = if (staleJob) "CLI アップデート/導入がタイムアウトしました（VM 再起動または中断）。再試行してください。" else cur.errorText,
            termuxInstalled = installed,
            termuxVersion = pkgInfo?.versionName,
            runCommandGranted = granted,
            externalAppsReady = installed && prefs.getBoolean(KEY_EXTERNAL_APPS_READY, false),
            baseUbuntuReady = installed && prefs.getBoolean(KEY_BASE_UBUNTU_READY, false),
            installedClis = clis,
            authenticatedClis = authClis,
        )
        _status.value = next
        return next
    }

    /**
     * Called by DebugBridgeServer when Termux posts live progress to POST /termux/progress.
     */
    fun onOpenUrlRequest(url: String, code: String? = null): Boolean {
        if (url.isBlank() && code.isNullOrBlank()) return false
        val firstToken = url
            .replace(Regex("\u001B\\[[0-9;?]*[A-Za-z]"), "")
            .trim()
            .split(Regex("\\s+"))
            .firstOrNull { it.startsWith("http://") || it.startsWith("https://") }
        val cleanUrl = firstToken?.let { u ->
            val second = u.indexOf("https://", 8).takeIf { it > 0 }
                ?: u.indexOf("http://", 7).takeIf { it > 0 }
            if (second != null) u.substring(0, second) else u
        }
        val now = System.currentTimeMillis()
        // If we already opened a valid auth URL for the active sign-in within the last 12s,
        // ignore any secondary scraped URL so we never open a duplicate/broken tab on top!
        if (cleanUrl != null && _status.value.authenticatingCli != null &&
            _status.value.pendingAuthUrl != null && (now - lastOpenedAtMs) < 12_000L
        ) {
            return true
        }
        _status.value = _status.value.copy(
            pendingAuthUrl = cleanUrl ?: _status.value.pendingAuthUrl,
            pendingDeviceCode = code ?: _status.value.pendingDeviceCode,
            statusText = if (cleanUrl != null) "認証ページをブラウザで開いています..." else _status.value.statusText,
        )
        if (cleanUrl == null) return true
        if (remoteAuthMode) {
            lastOpenedUrl = cleanUrl
            lastOpenedAtMs = now
            return true
        }

        if (cleanUrl == lastOpenedUrl && (now - lastOpenedAtMs) < 5_000L) {
            return true
        }
        lastOpenedUrl = cleanUrl
        lastOpenedAtMs = now

        Handler(Looper.getMainLooper()).post {
            if (!code.isNullOrEmpty()) {
                runCatching {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                    cm?.setPrimaryClip(android.content.ClipData.newPlainText("CLI Auth code", code))
                }
            }
            runCatching {
                jp.espresso3389.methings.device.AppFocusBrowserHelper.openUrl(
                    context = context,
                    url = cleanUrl,
                    customTab = true,
                )
            }
            if (!code.isNullOrEmpty()) {
                runCatching {
                    jp.espresso3389.methings.device.DeviceAuthAutofillController.startAutofillOnly(
                        context = context,
                        url = cleanUrl,
                        code = code,
                        label = "CLI Auth",
                    )
                }
            }
        }
        return true
    }

    private fun bringAppToForeground() {
        jp.espresso3389.methings.device.AppFocusBrowserHelper.bringAppToForegroundAsync(context)
    }

    fun onProgressReport(json: JSONObject) {
        val event = json.optString("event", "")
        if (event == "avf_ready") {
            val user = json.optString("user", "droid").ifEmpty { "droid" }
            val gw = json.optString("host_gw", "")
            val info = if (gw.isNotEmpty()) "$user@debian (gw $gw)" else "$user@debian"
            prefs.edit()
                .putString(KEY_LINUX_BACKEND, LinuxBackend.LINUX_TERMINAL.id)
                .putBoolean(KEY_AVF_CONFIGURED, true)
                .commit()
            _status.value = _status.value.copy(
                backend = LinuxBackend.LINUX_TERMINAL,
                avfConfigured = true,
                linuxTerminalInfo = info,
                errorText = null,
                statusText = "Linux Terminal (AVF) 接続を確認中...",
            )
            updateAvfKeepAlive()
            Thread {
                var ready = false
                for (attempt in 0 until 20) {
                    if (probeLinuxTerminal()) {
                        ready = true
                        break
                    }
                    Thread.sleep(750L)
                }
                if (ready) {
                    _status.value = _status.value.copy(statusText = "Linux Terminal (AVF) 準備完了！")
                    syncRealCliStates(force = true)
                    bringAppToForeground()
                }
            }.start()
            return
        }
        if (event == "external_apps_ready") {
            prefs.edit().putBoolean(KEY_EXTERNAL_APPS_READY, true).apply()
            _status.value = _status.value.copy(
                externalAppsReady = true,
                errorText = null,
                statusText = "外部実行の許可を確認しました！",
            )
            return
        }
        if (event == "state_sync") {
            val baseReady = json.optBoolean("base", _status.value.baseUbuntuReady)
            val instArr = json.optJSONArray("installed")
            val authArr = json.optJSONArray("authed")
            val versObj = json.optJSONObject("versions")
            val instSet = mutableSetOf<CliHarness>()
            val authSet = mutableSetOf<CliHarness>()
            val verMap = _status.value.cliVersions.toMutableMap()
            if (instArr != null) {
                for (i in 0 until instArr.length()) {
                    val id = instArr.optString(i)
                    CliHarness.entries.firstOrNull { it.id == id }?.let { instSet.add(it) }
                }
            }
            if (authArr != null) {
                for (i in 0 until authArr.length()) {
                    val id = authArr.optString(i)
                    CliHarness.entries.firstOrNull { it.id == id }?.let { authSet.add(it) }
                }
            }
            if (versObj != null) {
                CliHarness.entries.forEach { cli ->
                    val v = versObj.optString(cli.id, "").trim()
                    if (v.isNotEmpty()) verMap[cli] = v
                }
            }
            val ghObj = json.optJSONObject("gh")
            val curGh = _status.value.github
            val nextGh = if (ghObj != null) {
                val ghInst = ghObj.optBoolean("installed", curGh.installed)
                val ghVer = ghObj.optString("version", "").trim().ifEmpty { if (ghInst) curGh.version else "" }
                val ghAuth = ghObj.optBoolean("authenticated", false)
                val ghUser = ghObj.optString("username", "").trim()
                val gitName = ghObj.optString("git_name", "").trim()
                val gitEmail = ghObj.optString("git_email", "").trim()
                val bKey = _status.value.backend.id
                prefs.edit()
                    .putBoolean(KEY_GITHUB_INSTALLED_PREFIX + bKey, ghInst)
                    .putString(KEY_GITHUB_VERSION_PREFIX + bKey, ghVer)
                    .putBoolean(KEY_GITHUB_AUTHED_PREFIX + bKey, ghAuth)
                    .putString(KEY_GITHUB_USER_PREFIX + bKey, ghUser)
                    .putString(KEY_GITHUB_GIT_NAME_PREFIX + bKey, gitName)
                    .putString(KEY_GITHUB_GIT_EMAIL_PREFIX + bKey, gitEmail)
                    .apply()
                curGh.copy(
                    installed = ghInst,
                    version = ghVer,
                    authenticated = ghAuth,
                    username = ghUser,
                    gitName = gitName,
                    gitEmail = gitEmail,
                    installing = if (ghInst) false else curGh.installing,
                )
            } else curGh
            if (_status.value.backend == LinuxBackend.TERMUX) {
                prefs.edit()
                    .putBoolean(KEY_EXTERNAL_APPS_READY, true)
                    .putBoolean(KEY_BASE_UBUNTU_READY, baseReady)
                    .putStringSet(KEY_INSTALLED_CLIS, instSet.map { it.id }.toSet())
                    .putStringSet(KEY_AUTH_CLIS, authSet.map { it.id }.toSet())
                    .apply()
                _status.value = _status.value.copy(
                    externalAppsReady = true,
                    baseUbuntuReady = baseReady,
                    installedClis = instSet,
                    authenticatedClis = authSet,
                    cliVersions = verMap,
                    github = nextGh,
                )
            } else {
                prefs.edit()
                    .putBoolean(KEY_AVF_CONFIGURED, true)
                    .putStringSet(KEY_AVF_INSTALLED_CLIS, instSet.map { it.id }.toSet())
                    .putStringSet(KEY_AVF_AUTH_CLIS, authSet.map { it.id }.toSet())
                    .apply()
                _status.value = _status.value.copy(
                    linuxTerminalReady = true,
                    avfConfigured = true,
                    installedClis = instSet,
                    authenticatedClis = authSet,
                    cliVersions = verMap,
                    github = nextGh,
                )
            }
            return
        }
        if (event == "gh_install_done") {
            val ver = json.optString("version", "").trim()
            val bKey = _status.value.backend.id
            prefs.edit()
                .putBoolean(KEY_GITHUB_INSTALLED_PREFIX + bKey, true)
                .putString(KEY_GITHUB_VERSION_PREFIX + bKey, ver)
                .apply()
            _status.value = _status.value.copy(
                github = _status.value.github.copy(
                    installed = true,
                    version = ver.ifEmpty { _status.value.github.version },
                    installing = false,
                    errorText = null,
                    statusText = if (ver.isNotEmpty()) "GitHub CLI v$ver をインストールしました" else "GitHub CLI をインストールしました",
                ),
            )
            return
        }
        if (event == "gh_install_failed") {
            val msg = json.optString("message", "GitHub CLI のインストールに失敗しました")
            _status.value = _status.value.copy(
                github = _status.value.github.copy(
                    installing = false,
                    errorText = msg,
                    statusText = msg,
                ),
            )
            return
        }
        if (event == "gh_auth_code") {
            val evNonce = json.optString("nonce", "").trim()
            if (evNonce.isNotEmpty() && evNonce != ghAuthNonce) return
            val code = json.optString("code", "").trim().takeIf { it.isNotEmpty() }
            val url = json.optString("url", "https://github.com/login/device").trim().ifEmpty { "https://github.com/login/device" }
            _status.value = _status.value.copy(
                github = _status.value.github.copy(
                    authenticating = true,
                    deviceCode = code,
                    authUrl = url,
                    errorText = null,
                    statusText = if (code != null) "ワンタイムコード $code をブラウザで入力してください" else "ブラウザで GitHub 認証を承認してください",
                ),
            )
            if (!ghRemoteAuthMode) {
                Handler(Looper.getMainLooper()).post {
                    if (!code.isNullOrEmpty()) {
                        runCatching {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                            cm?.setPrimaryClip(android.content.ClipData.newPlainText("GitHub code", code))
                        }
                    }
                    runCatching {
                        jp.espresso3389.methings.device.AppFocusBrowserHelper.openUrl(
                            context = context,
                            url = url,
                            customTab = true,
                        )
                    }
                    if (!code.isNullOrEmpty()) {
                        runCatching {
                            jp.espresso3389.methings.device.DeviceAuthAutofillController.startAutofillOnly(
                                context = context,
                                url = url,
                                code = code,
                                label = "GitHub CLI",
                            )
                        }
                    }
                }
            }
            return
        }
        if (event == "gh_auth_done") {
            val evNonce = json.optString("nonce", "").trim()
            if (evNonce.isNotEmpty() && evNonce != ghAuthNonce) return
            ghAuthNonce = ""
            jp.espresso3389.methings.device.DeviceAuthAutofillController.cancel()
            val user = json.optString("username", "").trim()
            val gName = json.optString("git_name", "").trim()
            val gEmail = json.optString("git_email", "").trim()
            val bKey = _status.value.backend.id
            val curGh = _status.value.github
            val finalName = gName.ifEmpty { curGh.gitName }
            val finalEmail = gEmail.ifEmpty { curGh.gitEmail }
            prefs.edit()
                .putBoolean(KEY_GITHUB_INSTALLED_PREFIX + bKey, true)
                .putBoolean(KEY_GITHUB_AUTHED_PREFIX + bKey, true)
                .putString(KEY_GITHUB_USER_PREFIX + bKey, user)
                .putString(KEY_GITHUB_GIT_NAME_PREFIX + bKey, finalName)
                .putString(KEY_GITHUB_GIT_EMAIL_PREFIX + bKey, finalEmail)
                .apply()
            _status.value = _status.value.copy(
                github = curGh.copy(
                    installed = true,
                    authenticated = true,
                    username = user,
                    gitName = finalName,
                    gitEmail = finalEmail,
                    authenticating = false,
                    deviceCode = null,
                    authUrl = null,
                    errorText = null,
                    statusText = if (user.isNotEmpty()) "@$user で GitHub にサインインしました！" else "GitHub にサインインしました！",
                ),
            )
            if (!ghRemoteAuthMode) {
                jp.espresso3389.methings.device.AppFocusBrowserHelper.bringAppToForegroundAsync(context, "GitHub sign-in completed")
            }
            return
        }
        if (event == "gh_auth_failed") {
            val evNonce = json.optString("nonce", "").trim()
            if (evNonce.isNotEmpty() && evNonce != ghAuthNonce) return
            ghAuthNonce = ""
            jp.espresso3389.methings.device.DeviceAuthAutofillController.cancel()
            val msg = json.optString("message", "GitHub サインインが完了しませんでした")
            _status.value = _status.value.copy(
                github = _status.value.github.copy(
                    authenticating = false,
                    deviceCode = null,
                    authUrl = null,
                    errorText = msg,
                    statusText = msg,
                ),
            )
            return
        }
        if (event == "agy_models" || event == "codex_models") {
            val key = event.removeSuffix("_models")
            val requestId = json.optString("request_id")
            if (modelRefresh[key] != requestId) return
            val arr = json.optJSONArray("models")
            val list = (0 until (arr?.length() ?: 0)).mapNotNull { i ->
                val item = arr?.optJSONObject(i) ?: return@mapNotNull null
                val id = item.optString("id").trim().ifEmpty { return@mapNotNull null }
                id to item.optString("label").trim().ifEmpty { id }
            }
            if (list.isNotEmpty()) {
                _status.value = if (key == "agy") _status.value.copy(availableAgyModels = list)
                    else _status.value.copy(availableCodexModels = list)
            }
            modelRefresh.replace(key, requestId, requestId + if (list.isEmpty()) ":error" else ":ok")
            return
        }
        if (event == "auth_failed") {
            jp.espresso3389.methings.device.DeviceAuthAutofillController.cancel()
            val msg = json.optString("message", "サインインが完了しませんでした")
            _status.value = _status.value.copy(
                authenticatingCli = null,
                pendingAuthUrl = null,
                pendingDeviceCode = null,
                authCodeSubmitted = false,
                errorText = msg,
                statusText = msg,
            )
            return
        }
        if (event == "auth_done") {
            val cliId = json.optString("cli", "")
            val matched = CliHarness.entries.firstOrNull { it.id == cliId }
            val nextAuth = if (matched != null) _status.value.authenticatedClis + matched else _status.value.authenticatedClis
            prefs.edit().putStringSet(KEY_AUTH_CLIS, nextAuth.map { it.id }.toSet()).apply()
            _status.value = _status.value.copy(
                authenticatedClis = nextAuth,
                authenticatingCli = null,
                pendingAuthUrl = null,
                pendingDeviceCode = null,
                authCodeSubmitted = false,
                errorText = null,
                statusText = "${matched?.displayName ?: "CLI"} にサインインしました！",
            )
            if (matched == CliHarness.CODEX) fetchCodexModelsIfNeeded(force = true)
            if (matched == CliHarness.ANTIGRAVITY) fetchAgyModelsIfNeeded(force = true)
            // Automatically bring me.things back to the foreground (auto-closing in-task Custom Tab)
            jp.espresso3389.methings.device.AppFocusBrowserHelper.bringAppToForegroundAsync(context)
            return
        }
        if (event == "health_result") {
            val cliId = json.optString("cli", "")
            val matched = CliHarness.entries.firstOrNull { it.id == cliId }
            val ok = json.optBoolean("ok", false)
            val msg = json.optString("message", if (ok) "OK" else "Failed")
            val nextMap = if (matched != null) {
                _status.value.healthResults + (matched to (ok to msg))
            } else {
                _status.value.healthResults
            }
            val nextAuth = if (matched != null && ok) {
                val updated = _status.value.authenticatedClis + matched
                prefs.edit().putStringSet(KEY_AUTH_CLIS, updated.map { it.id }.toSet()).apply()
                updated
            } else {
                _status.value.authenticatedClis
            }
            _status.value = _status.value.copy(
                checkingCli = null,
                healthResults = nextMap,
                authenticatedClis = nextAuth,
                statusText = "${matched?.displayName ?: "CLI"} ヘルスチェック: $msg",
            )
            return
        }
        if (event == "update_check_result") {
            val items = json.optJSONArray("items")
            val map = _status.value.cliUpdates.toMutableMap()
            val verMap = _status.value.cliVersions.toMutableMap()
            if (items != null) {
                for (i in 0 until items.length()) {
                    val obj = items.optJSONObject(i) ?: continue
                    val cli = CliHarness.entries.firstOrNull { it.id == obj.optString("cli") } ?: continue
                    val cur = obj.optString("current", "").trim()
                    val lat = obj.optString("latest", "").trim()
                    val hasUpd = obj.optBoolean("has_update", false) ||
                        (cur.isNotEmpty() && lat.isNotEmpty() && cur != lat)
                    if (cur.isNotEmpty()) verMap[cli] = cur
                    map[cli] = CliUpdateInfo(cli, cur.ifEmpty { "?" }, lat.ifEmpty { cur.ifEmpty { "?" } }, hasUpd)
                }
            }
            prefs.edit().putLong(KEY_LAST_UPDATE_CHECK_MS, System.currentTimeMillis()).apply()
            val availCount = map.values.count { it.hasUpdate }
            _status.value = _status.value.copy(
                checkingUpdates = false,
                cliVersions = verMap,
                cliUpdates = map,
                statusText = if (availCount > 0) "${availCount}件の CLI アップデートがあります" else "すべての CLI は最新です",
            )
            return
        }

        val pct = json.optInt("pct", _status.value.jobProgress).coerceIn(0, 100)
        val label = json.optString("label", _status.value.runningJobLabel ?: "")
        val done = json.optBoolean("done", false)
        val cliId = json.optString("cli", "")
        val err = json.optString("error", "").takeIf { it.isNotBlank() }

        if (err != null) {
            lastCliJobProgressMs = 0L
            _status.value = _status.value.copy(
                installingCli = null,
                runningJobLabel = null,
                errorText = err,
                statusText = "エラー: $err",
            )
            return
        }

        if (done) {
            val edit = prefs.edit().putBoolean(KEY_EXTERNAL_APPS_READY, true)
            var nextBase = _status.value.baseUbuntuReady
            var nextClis = _status.value.installedClis
            if (cliId == "base" || cliId.isBlank()) {
                nextBase = true
                edit.putBoolean(KEY_BASE_UBUNTU_READY, true)
            }
            val matchedCli = CliHarness.entries.firstOrNull { it.id == cliId }
            if (matchedCli != null) {
                nextBase = true
                nextClis = nextClis + matchedCli
                edit.putBoolean(KEY_BASE_UBUNTU_READY, true)
                edit.putStringSet(KEY_INSTALLED_CLIS, nextClis.map { it.id }.toSet())
            }
            edit.apply()

            // Clear update badge for the CLI that just finished installing/updating
            val nextUpdates = if (matchedCli != null) {
                val existing = _status.value.cliUpdates[matchedCli]
                if (existing != null) {
                    _status.value.cliUpdates + (matchedCli to existing.copy(currentVersion = existing.latestVersion, hasUpdate = false))
                } else {
                    _status.value.cliUpdates
                }
            } else {
                _status.value.cliUpdates
            }
            val remainingQueue = _status.value.updatingQueue.filterNot { it == matchedCli }

            lastCliJobProgressMs = 0L
            _status.value = _status.value.copy(
                externalAppsReady = true,
                baseUbuntuReady = nextBase,
                installedClis = nextClis,
                cliUpdates = nextUpdates,
                updatingQueue = remainingQueue,
                installingCli = null,
                runningJobLabel = null,
                jobProgress = 100,
                errorText = null,
                statusText = label.ifBlank { "完了しました！" },
            )
            // If a batch "Update All" queue still has CLIs waiting, automatically start the next one!
            if (remainingQueue.isNotEmpty()) {
                Handler(Looper.getMainLooper()).post {
                    updateCli(remainingQueue.first())
                }
            }
        } else {
            prefs.edit().putBoolean(KEY_EXTERNAL_APPS_READY, true).apply()
            val matchedCli = CliHarness.entries.firstOrNull { it.id == cliId }
            lastCliJobProgressMs = System.currentTimeMillis()
            _status.value = _status.value.copy(
                externalAppsReady = true,
                installingCli = matchedCli ?: _status.value.installingCli,
                runningJobLabel = label.ifBlank { "処理中..." },
                jobProgress = pct,
                errorText = null,
                statusText = label,
            )
        }
    }

    fun markExternalAppsReadyManually() {
        prefs.edit().putBoolean(KEY_EXTERNAL_APPS_READY, true).apply()
        _status.value = _status.value.copy(
            externalAppsReady = true,
            errorText = null,
            statusText = "次へ進みます。",
        )
    }

    fun cancelRunningJobState() {
        lastCliJobProgressMs = 0L
        _status.value = _status.value.copy(
            installingCli = null,
            checkingUpdates = false,
            updatingQueue = emptyList(),
            runningJobLabel = null,
            jobProgress = 0,
            errorText = null,
            statusText = "",
        )
    }

    /**
     * Periodically (every 6h) or manually checks installed vs latest versions for all installed CLIs.
     */
    fun checkCliUpdatesIfDue(force: Boolean = false) {
        val st = _status.value
        if (!st.linuxReady || st.installedClis.isEmpty()) return
        if (st.checkingUpdates || st.installingCli != null) return
        val lastMs = prefs.getLong(KEY_LAST_UPDATE_CHECK_MS, 0L)
        if (!force && (System.currentTimeMillis() - lastMs) < UPDATE_CHECK_INTERVAL_MS) return

        _status.value = st.copy(checkingUpdates = true, errorText = null)
        val checks = buildString {
            appendLine("ITEMS=\"\"")
            appendLine("add_item() { [ -n \"\$ITEMS\" ] && ITEMS=\"\$ITEMS,\"; ITEMS=\"\$ITEMS{\\\"cli\\\":\\\"\$1\\\",\\\"current\\\":\\\"\$2\\\",\\\"latest\\\":\\\"\$3\\\",\\\"has_update\\\":\$4}\"; }")
            if (CliHarness.ANTIGRAVITY in st.installedClis) {
                appendLine(
                    """
                    CUR=${'$'}("${'$'}HOME/.local/bin/agy" --version 2>/dev/null | grep -oE '[0-9]+\.[0-9]+\.[0-9]+' | head -n 1 || true)
                    LAT=${'$'}(curl -fsSL https://antigravity.google/cli/install.sh 2>/dev/null | grep -oE '[0-9]+\.[0-9]+\.[0-9]+' | head -n 1 || true)
                    [ -z "${'$'}LAT" ] && LAT="${'$'}CUR"
                    UPD=false; [ -n "${'$'}CUR" ] && [ -n "${'$'}LAT" ] && [ "${'$'}CUR" != "${'$'}LAT" ] && UPD=true
                    add_item agy "${'$'}CUR" "${'$'}LAT" "${'$'}UPD"
                    """.trimIndent()
                )
            }
            if (CliHarness.CLAUDE in st.installedClis) {
                appendLine(
                    """
                    CUR=${'$'}(claude --version 2>/dev/null | grep -oE '[0-9]+\.[0-9]+\.[0-9]+' | head -n 1 || true)
                    LAT=${'$'}(npm view @anthropic-ai/claude-code version 2>/dev/null | tr -d '\r\n' || true)
                    [ -z "${'$'}LAT" ] && LAT="${'$'}CUR"
                    UPD=false; [ -n "${'$'}CUR" ] && [ -n "${'$'}LAT" ] && [ "${'$'}CUR" != "${'$'}LAT" ] && UPD=true
                    add_item claude "${'$'}CUR" "${'$'}LAT" "${'$'}UPD"
                    """.trimIndent()
                )
            }
            if (CliHarness.CODEX in st.installedClis) {
                appendLine(
                    """
                    CUR=${'$'}(codex --version 2>/dev/null | grep -oE '[0-9]+\.[0-9]+\.[0-9]+' | head -n 1 || true)
                    LAT=${'$'}(npm view @openai/codex version 2>/dev/null | tr -d '\r\n' || true)
                    [ -z "${'$'}LAT" ] && LAT="${'$'}CUR"
                    UPD=false; [ -n "${'$'}CUR" ] && [ -n "${'$'}LAT" ] && [ "${'$'}CUR" != "${'$'}LAT" ] && UPD=true
                    add_item codex "${'$'}CUR" "${'$'}LAT" "${'$'}UPD"
                    """.trimIndent()
                )
            }
        }
        val inner = """
            export PATH="${'$'}HOME/.local/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            $checks
            curl -sS -X POST "$PROGRESS_URL" -H 'Content-Type: application/json' \
              -d "{\"event\":\"update_check_result\",\"items\":[${'$'}ITEMS]}" >/dev/null 2>&1 || true
        """.trimIndent()
        val res = runLinuxBash(inner, "CLI のアップデートを確認中...", logName = "methings_updcheck.log", background = true)
        if (res.isFailure) _status.value = _status.value.copy(checkingUpdates = false)
    }

    /**
     * Updates a single CLI in place with inline progress bar reporting.
     */
    fun updateCli(cli: CliHarness): Result<Unit> {
        if (_status.value.installingCli != null) {
            if (lastCliJobProgressMs > 0L && (System.currentTimeMillis() - lastCliJobProgressMs) > CLI_JOB_STALE_TIMEOUT_MS) {
                cancelRunningJobState()
            } else {
                return Result.failure(IllegalStateException("Another CLI job is running"))
            }
        }
        lastCliJobProgressMs = System.currentTimeMillis()
        _status.value = _status.value.copy(
            installingCli = cli,
            runningJobLabel = "${cli.displayName} をアップデート中...",
            jobProgress = 18,
            errorText = null,
        )
        val updateCmd = when (cli) {
            CliHarness.ANTIGRAVITY -> """
                report 25 "最新バージョンを確認中..." false
                CUR=${'$'}("${'$'}HOME/.local/bin/agy" --version 2>/dev/null | grep -oE '[0-9]+\.[0-9]+\.[0-9]+' | head -n 1 || true)
                LAT=${'$'}(curl -fsSL https://antigravity.google/cli/install.sh 2>/dev/null | grep -oE '[0-9]+\.[0-9]+\.[0-9]+' | head -n 1 || true)
                if [ -n "${'$'}CUR" ] && [ -n "${'$'}LAT" ] && [ "${'$'}CUR" = "${'$'}LAT" ]; then
                  report 100 "Antigravity CLI はすでに最新です (v${'$'}CUR)" true
                  exit 0
                fi
                report 50 "Antigravity CLI (v${'$'}CUR → v${'$'}LAT) を更新中..." false
                "${'$'}HOME/.local/bin/agy" update || (curl -fsSL https://antigravity.google/cli/install.sh | bash)
            """.trimIndent()
            CliHarness.CLAUDE -> """
                report 25 "最新バージョンを確認中..." false
                CUR=${'$'}(claude --version 2>/dev/null | grep -oE '[0-9]+\.[0-9]+\.[0-9]+' | head -n 1 || true)
                LAT=${'$'}(npm view @anthropic-ai/claude-code version 2>/dev/null | tr -d '\r\n' || true)
                if [ -n "${'$'}CUR" ] && [ -n "${'$'}LAT" ] && [ "${'$'}CUR" = "${'$'}LAT" ]; then
                  report 100 "Claude Code はすでに最新です (v${'$'}CUR)" true
                  exit 0
                fi
                report 50 "Claude Code (v${'$'}CUR → v${'$'}LAT) を更新中..." false
                ${'$'}SUDO npm install -g --no-audit --no-fund @anthropic-ai/claude-code@latest
            """.trimIndent()
            CliHarness.CODEX -> """
                report 25 "最新バージョンを確認中..." false
                CUR=${'$'}(codex --version 2>/dev/null | grep -oE '[0-9]+\.[0-9]+\.[0-9]+' | head -n 1 || true)
                LAT=${'$'}(npm view @openai/codex version 2>/dev/null | tr -d '\r\n' || true)
                if [ -n "${'$'}CUR" ] && [ -n "${'$'}LAT" ] && [ "${'$'}CUR" = "${'$'}LAT" ]; then
                  report 100 "OpenAI Codex はすでに最新です (v${'$'}CUR)" true
                  exit 0
                fi
                report 50 "OpenAI Codex (v${'$'}CUR → v${'$'}LAT) を更新中..." false
                ${'$'}SUDO npm install -g --no-audit --no-fund --include=optional @openai/codex@latest
            """.trimIndent()
        }
        val inner = """
            set -eE
            export PATH="${'$'}HOME/.local/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            SUDO=""; [ "${'$'}(id -u)" != "0" ] && command -v sudo >/dev/null 2>&1 && SUDO="sudo"
            report() {
              curl -sS -X POST "$PROGRESS_URL" -H 'Content-Type: application/json' \
                -d "{\"cli\":\"${cli.id}\",\"pct\":${'$'}1,\"label\":\"${'$'}2\",\"done\":${'$'}3}" >/dev/null 2>&1 || true
            }
            on_err() {
              curl -sS -X POST "$PROGRESS_URL" -H 'Content-Type: application/json' \
                -d "{\"error\":\"update ${cli.id} failed (line ${'$'}1)\"}" >/dev/null 2>&1 || true
            }
            trap 'on_err ${'$'}LINENO' ERR
            $updateCmd
            report 100 "${cli.displayName} を最新版へアップデートしました！" true
        """.trimIndent()
        val res = runLinuxBash(
            innerScript = inner,
            label = "${cli.displayName} をアップデート中...",
            logName = "methings_update_${cli.id}.log",
            background = true,
            useWakeLock = true,
        )
        if (res.isFailure) _status.value = _status.value.copy(installingCli = null, runningJobLabel = null)
        return res
    }

    /**
     * Sequentially updates all CLIs that currently have an available update.
     */
    fun updateAllPendingClis() {
        val pending = _status.value.cliUpdates.values.filter { it.hasUpdate }.map { it.cli }
        if (pending.isEmpty() || _status.value.installingCli != null) return
        _status.value = _status.value.copy(updatingQueue = pending)
        updateCli(pending.first())
    }

    suspend fun downloadAndInstallTermux(): Result<Unit> = withContext(Dispatchers.IO) {
        if (_status.value.busy) return@withContext Result.failure(IllegalStateException("Busy"))
        _status.value = _status.value.copy(
            busy = true,
            errorText = null,
            statusText = "最新の Termux (arm64) を確認中...",
            downloadProgress = 0,
        )
        try {
            val apkUrl = resolveLatestArm64ApkUrl()
            _status.value = _status.value.copy(statusText = "Termux APK をダウンロード中...")

            val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
            val outFile = File(updatesDir, "termux-app-arm64.apk")

            val req = Request.Builder()
                .url(apkUrl)
                .header("User-Agent", "me.things-v2")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code} downloading Termux APK")
                val body = resp.body ?: error("Empty response body")
                val total = body.contentLength()
                var readTotal = 0L
                body.byteStream().use { input ->
                    outFile.outputStream().use { output ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            output.write(buf, 0, n)
                            readTotal += n
                            if (total > 0) {
                                val pct = ((readTotal * 100L) / total).toInt().coerceIn(0, 100)
                                _status.value = _status.value.copy(
                                    downloadProgress = pct,
                                    statusText = "Termux をダウンロード中 ($pct%)...",
                                )
                            }
                        }
                    }
                }
            }

            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                outFile,
            )
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(installIntent)
            _status.value = _status.value.copy(
                busy = false,
                downloadProgress = null,
                statusText = "インストーラを開きました。完了後に戻ってください。",
            )
            Result.success(Unit)
        } catch (e: Exception) {
            _status.value = _status.value.copy(
                busy = false,
                downloadProgress = null,
                errorText = e.message,
                statusText = "ダウンロード失敗: ${e.message}",
            )
            Result.failure(e)
        }
    }

    private fun resolveLatestArm64ApkUrl(): String {
        return try {
            val req = Request.Builder()
                .url(GITHUB_RELEASES_API)
                .header("User-Agent", "me.things-v2")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return FALLBACK_ARM64_APK
                val json = JSONObject(resp.body?.string() ?: return FALLBACK_ARM64_APK)
                val assets = json.optJSONArray("assets") ?: return FALLBACK_ARM64_APK
                for (i in 0 until assets.length()) {
                    val a = assets.getJSONObject(i)
                    val name = a.optString("name", "")
                    if (name.contains("arm64-v8a") && name.endsWith(".apk")) {
                        val url = a.optString("browser_download_url", "")
                        if (url.isNotBlank()) return url
                    }
                }
                FALLBACK_ARM64_APK
            }
        } catch (_: Exception) {
            FALLBACK_ARM64_APK
        }
    }

    fun copyEnableExternalAppsAndOpenTermux(): Result<Unit> {
        return try {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Termux setup", enableExternalAppsCommand(context.packageName)))
            val launch = context.packageManager.getLaunchIntentForPackage(TERMUX_PACKAGE)
                ?: error("Termux is not installed")
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(launch)
            _status.value = _status.value.copy(
                errorText = null,
                statusText = "コピーしました。Termuxで長押し→貼り付け→Enter を押して戻ってください。",
            )
            Result.success(Unit)
        } catch (e: Exception) {
            _status.value = _status.value.copy(errorText = e.message, statusText = "Termux起動失敗: ${e.message}")
            Result.failure(e)
        }
    }

    /**
     * Step 3: Minimal fast base setup (proot-distro + Ubuntu arm64 + curl/git/ripgrep).
     */
    fun installBaseUbuntu(): Result<Unit> {
        _status.value = _status.value.copy(
            runningJobLabel = "[1/3] Termux に proot-distro を導入中...",
            jobProgress = 10,
            errorText = null,
        )
        val inner = """
            set -eE
            export DEBIAN_FRONTEND=noninteractive
            report() {
              curl -sS -X POST "$PROGRESS_URL" -H 'Content-Type: application/json' \
                -d "{\"cli\":\"base\",\"pct\":${'$'}1,\"label\":\"${'$'}2\",\"done\":${'$'}3}" >/dev/null 2>&1 || true
            }
            trap 'curl -sS -X POST "$PROGRESS_URL" -H "Content-Type: application/json" -d "{\"error\":\"Ubuntu base failed (line ${'$'}LINENO)\"}" >/dev/null 2>&1 || true' ERR
            report 70 "[3/3] Ubuntu 基本パッケージを導入中..." false
            apt-get update -y
            apt-get install -y -o Dpkg::Options::="--force-confold" curl git ripgrep ca-certificates gnupg
            report 100 "ベース環境 (Ubuntu) の準備完了！" true
        """.trimIndent()

        val script = """
            exec > "${'$'}HOME/methings_base.log" 2>&1
            set -eE
            export DEBIAN_FRONTEND=noninteractive
            report() {
              curl -sS -X POST "$PROGRESS_URL" -H 'Content-Type: application/json' \
                -d "{\"cli\":\"base\",\"pct\":${'$'}1,\"label\":\"${'$'}2\",\"done\":${'$'}3}" >/dev/null 2>&1 || true
            }
            on_err() {
              local line=${'$'}1
              local tail_msg=${'$'}(tail -n 1 "${'$'}HOME/methings_base.log" 2>/dev/null | tr '"' "'" | tr -d '\r\n' | cut -c1-140)
              curl -sS -X POST "$PROGRESS_URL" -H 'Content-Type: application/json' \
                -d "{\"error\":\"base line ${'$'}line: ${'$'}tail_msg\"}" >/dev/null 2>&1 || true
            }
            trap 'on_err ${'$'}LINENO' ERR
            termux-wake-lock 2>/dev/null || true
            report 15 "[1/3] Termux に proot-distro を導入中..." false
            apt-get update -y
            apt-get install -y -o Dpkg::Options::="--force-confold" openssl proot-distro curl
            if ! proot-distro login ubuntu -- true >/dev/null 2>&1; then
              report 40 "[2/3] Ubuntu arm64 をダウンロード＆展開中..." false
              proot-distro install ubuntu
            else
              report 55 "[2/3] Ubuntu arm64 は導入済み" false
            fi
            report 70 "[3/3] Ubuntu 基本パッケージを導入中..." false
            proot-distro login ubuntu -- bash -lc '${inner.replace("'", "'\"'\"'")}'
            report 100 "ベース環境 (Ubuntu) の準備完了！" true
        """.trimIndent()

        val res = runTermuxBash(script, "[1/3] ベース環境を構築中...", background = true)
        if (res.isFailure) _status.value = _status.value.copy(runningJobLabel = null)
        return res
    }

    /**
     * On-demand 1-click install for a single chosen CLI (Antigravity, Claude Code, or Codex)
     * plus automatic registration of http://127.0.0.1:33390/mcp.
     */
    fun installCli(cli: CliHarness): Result<Unit> {
        if (_status.value.installingCli != null) {
            return Result.failure(IllegalStateException("Another CLI installation is already running"))
        }
        lastCliJobProgressMs = System.currentTimeMillis()
        _status.value = _status.value.copy(
            installingCli = cli,
            runningJobLabel = "${cli.displayName} を導入中...",
            jobProgress = 12,
            errorText = null,
        )
        val ensureNode = """
            if ! command -v node >/dev/null 2>&1 || [ "${'$'}(node -v | sed 's/v//' | cut -d. -f1)" -lt 20 ]; then
              report 35 "${cli.displayName}: Node.js 22 を導入中..." false
              curl -fsSL https://deb.nodesource.com/setup_22.x | ${'$'}{SUDO:+${'$'}SUDO -E} bash -
              ${'$'}SUDO apt-get install -y -o Dpkg::Options::="--force-confold" nodejs
            fi
        """.trimIndent()

        val installBlock = when (cli) {
            CliHarness.ANTIGRAVITY -> """
                report 40 "Antigravity CLI (agy) をダウンロード中..." false
                curl -fsSL https://antigravity.google/cli/install.sh | bash
                export PATH="${'$'}HOME/.local/bin:${'$'}PATH"
                grep -q '.local/bin' ~/.bashrc 2>/dev/null || echo 'export PATH="${'$'}HOME/.local/bin:${'$'}PATH"' >> ~/.bashrc
                report 85 "me.things MCP を Antigravity に登録中..." false
                "${'$'}HOME/.local/bin/agy" mcp add --type http methings "$MCP_URL" || true
            """.trimIndent()

            CliHarness.CLAUDE -> """
                $ensureNode
                report 60 "Claude Code をインストール中..." false
                ${'$'}SUDO npm install -g @anthropic-ai/claude-code
                report 88 "me.things MCP を Claude Code に登録中..." false
                claude mcp remove methings -s local 2>/dev/null || true
                claude mcp remove methings -s user 2>/dev/null || true
                claude mcp add --scope user --transport http methings "$MCP_URL" || true
            """.trimIndent()

            CliHarness.CODEX -> """
                $ensureNode
                report 60 "OpenAI Codex CLI をインストール中..." false
                ${'$'}SUDO npm install -g --include=optional @openai/codex@latest
                report 88 "me.things MCP を Codex に登録中..." false
                mkdir -p ~/.codex
                grep -q 'methings' ~/.codex/config.toml 2>/dev/null || cat <<'EOF' >> ~/.codex/config.toml

[mcp_servers.methings]
url = "$MCP_URL"
EOF
            """.trimIndent()
        }

        val inner = """
            set -eE
            export DEBIAN_FRONTEND=noninteractive
            SUDO=""; [ "${'$'}(id -u)" != "0" ] && command -v sudo >/dev/null 2>&1 && SUDO="sudo"
            report() {
              curl -sS -X POST "$PROGRESS_URL" -H 'Content-Type: application/json' \
                -d "{\"cli\":\"${cli.id}\",\"pct\":${'$'}1,\"label\":\"${'$'}2\",\"done\":${'$'}3}" >/dev/null 2>&1 || true
            }
            on_err() {
              local line=${'$'}1
              curl -sS -X POST "$PROGRESS_URL" -H 'Content-Type: application/json' \
                -d "{\"error\":\"${cli.id} install failed (line ${'$'}line)\"}" >/dev/null 2>&1 || true
            }
            trap 'on_err ${'$'}LINENO' ERR
            $installBlock
            report 100 "${cli.displayName} の導入＆MCP登録が完了！" true
        """.trimIndent()

        val res = runLinuxBash(
            innerScript = inner,
            label = "${cli.displayName} を導入中...",
            logName = "methings_cli_${cli.id}.log",
            background = true,
            useWakeLock = true,
        )
        if (res.isFailure) _status.value = _status.value.copy(installingCli = null, runningJobLabel = null)
        return res
    }

    /**
     * Headless 1-click OAuth / Login flow inside background Termux (NO Termux UI / NO Overlay permission!).
     * Captures the OAuth URL via BROWSER / xdg-open hook AND stdout watcher, forwards it to
     * POST /termux/open_url so me.things opens Android's browser directly, and marks auth_done on completion.
     */
    fun authenticateCli(cli: CliHarness, remote: Boolean = false): Result<Unit> {
        remoteAuthMode = remote
        _status.value = _status.value.copy(
            authenticatingCli = cli,
            pendingAuthUrl = null,
            pendingDeviceCode = null,
            authCodeSubmitted = false,
            errorText = null,
            statusText = "${cli.displayName} のサインインページを準備中...",
        )
        // Run CLI inside a real PTY fed by a named FIFO (/tmp/methings_auth_in_<cli>)
        // so OAuth URLs open directly in Android's browser AND any pasted auth code/key
        // from me.things is piped straight into the waiting CLI with zero Termux UI!
        val fifo = "/tmp/methings_auth_in_${cli.id}"
        val openedFlag = "/tmp/methings_auth_opened_${cli.id}"
        val targetCmd = when (cli) {
            CliHarness.ANTIGRAVITY -> "\"${'$'}HOME/.local/bin/agy\" login --no-browser"
            CliHarness.CLAUDE -> "claude auth login"
            CliHarness.CODEX -> if (remote) "codex login --device-auth" else "codex login"
        }
        val autoEnter = if (cli == CliHarness.CLAUDE) {
            "(sleep 2; printf '\\r' > $fifo) &"
        } else {
            ""
        }
        val runAuthCmd = if (cli == CliHarness.ANTIGRAVITY) {
            "timeout 240 $targetCmd < $fifo >/tmp/methings_auth_tty_${cli.id}.log 2>&1 || true"
        } else {
            "timeout 240 script -qfc \"$targetCmd\" /dev/null < $fifo >/tmp/methings_auth_tty_${cli.id}.log 2>&1 || true"
        }
        val credCheck = when (cli) {
            CliHarness.ANTIGRAVITY -> "(\"${'$'}HOME/.local/bin/agy\" login --status >/dev/null 2>&1 || [ -s \"${'$'}HOME/.gemini/antigravity-cli/antigravity-oauth-token-unified\" ] || [ -s \"${'$'}HOME/.gemini/antigravity-cli/antigravity-oauth-token\" ])"
            CliHarness.CLAUDE -> "[ -s \"${'$'}HOME/.claude/.credentials.json\" ]"
            CliHarness.CODEX -> "[ -s \"${'$'}HOME/.codex/auth.json\" ]"
        }
        val preAuthRepair = if (cli == CliHarness.CODEX) {
            """
            if ! codex --version >/dev/null 2>&1; then
              SUDO=""; [ "${'$'}(id -u)" != "0" ] && command -v sudo >/dev/null 2>&1 && SUDO="sudo"
              ${'$'}SUDO npm install -g --include=optional @openai/codex@latest >/tmp/methings_auth_tty_${cli.id}.log 2>&1 || true
            fi
            """.trimIndent()
        } else {
            ""
        }
        val inner = """
            set -e
            mkdir -p "${'$'}HOME/.local/bin"
            cat <<'EOF' > "${'$'}HOME/.local/bin/methings-open"
#!/bin/sh
URL="${'$'}(printf '%s' "${'$'}1" | awk '{print ${'$'}1}')"
if [ -n "${'$'}URL" ]; then
  touch "$openedFlag" 2>/dev/null || true
  curl -sS -X POST "$OPEN_URL_ENDPOINT" -H 'Content-Type: application/json' \
    -d "{\"url\":\"${'$'}URL\"}" >/dev/null 2>&1 || true
fi
EOF
            chmod +x "${'$'}HOME/.local/bin/methings-open"
            ln -sf "${'$'}HOME/.local/bin/methings-open" "${'$'}HOME/.local/bin/xdg-open"
            export BROWSER="${'$'}HOME/.local/bin/methings-open"
            export DISPLAY=:0
            export PATH="${'$'}HOME/.local/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            export TERM=xterm-256color
            rm -f $fifo $openedFlag /tmp/methings_auth_tty_${cli.id}.log
            touch /tmp/methings_auth_tty_${cli.id}.log
            $preAuthRepair
            mkfifo $fifo
            exec 3<> $fifo
            (
              for _i in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15; do
                sleep 1
                [ -f "$openedFlag" ] && break
                CLEAN_LOG=${'$'}(tr '\r' '\n' < /tmp/methings_auth_tty_${cli.id}.log | sed -E 's/\x1B\[[0-9;?]*[A-Za-z]//g')
                U=${'$'}(printf '%s\n' "${'$'}CLEAN_LOG" | grep -oE 'https://(auth\.openai\.com|claude\.ai|accounts\.google\.com)[^[:space:]"'"'"'<>)]+' | head -n 1 || true)
                DC=${'$'}(printf '%s\n' "${'$'}CLEAN_LOG" | grep -oE '\b[A-Z0-9]{4,5}-[A-Z0-9]{4,5}\b' | head -n 1 || true)
                if [ -n "${'$'}U" ]; then
                  if [ -n "${'$'}DC" ]; then
                    touch "$openedFlag" 2>/dev/null || true
                    curl -sS -X POST "$OPEN_URL_ENDPOINT" -H 'Content-Type: application/json' \
                      -d "{\"url\":\"${'$'}U\",\"code\":\"${'$'}DC\"}" >/dev/null 2>&1 || true
                    break
                  elif [ "${cli.id}" != "codex" ] || [ ${'$'}_i -ge 4 ]; then
                    "${'$'}HOME/.local/bin/methings-open" "${'$'}U"
                    break
                  fi
                fi
              done
            ) &
            WATCH_PID=${'$'}!
            $autoEnter
            $runAuthCmd
            kill ${'$'}WATCH_PID 2>/dev/null || true
            exec 3>&-
            rm -f $fifo $openedFlag
            if $credCheck; then
              curl -sS -X POST "$PROGRESS_URL" -H 'Content-Type: application/json' \
                -d '{"event":"auth_done","cli":"${cli.id}"}' >/dev/null 2>&1 || true
            else
              ERR_HINT=${'$'}(tr '\r' '\n' < /tmp/methings_auth_tty_${cli.id}.log 2>/dev/null | sed -E 's/\x1B\[[0-9;?]*[A-Za-z]//g' | grep -E 'Error:|error:|ERR_|failed|Missing' | head -n 1 | tr -d '"\\' | cut -c1-180 || true)
              if [ -n "${'$'}ERR_HINT" ]; then
                ERR_MSG="サインインに失敗しました: ${'$'}ERR_HINT"
              else
                ERR_MSG="サインインが完了しませんでした"
              fi
              curl -sS -X POST "$PROGRESS_URL" -H 'Content-Type: application/json' \
                -d "{\"event\":\"auth_failed\",\"cli\":\"${cli.id}\",\"message\":\"${'$'}ERR_MSG\"}" >/dev/null 2>&1 || true
            fi
        """.trimIndent()

        return runLinuxBash(
            innerScript = inner,
            label = "${cli.displayName} のサインインページを開いています...",
            logName = "methings_auth_${cli.id}.log",
            background = true,
            useWakeLock = true,
        )
    }

    /**
     * Pipes a copied OAuth code / API key from the browser directly into the waiting CLI's PTY FIFO,
     * then sends Ctrl+D after a short delay to cleanly finish interactive login and mark auth_done.
     */
    fun submitAuthCode(cli: CliHarness, code: String): Result<Unit> {
        val clean = code.trim()
        if (clean.isEmpty()) return Result.failure(IllegalArgumentException("Empty code"))
        val isLocalhostCallback = cli != CliHarness.ANTIGRAVITY &&
            (clean.startsWith("http://localhost:") || clean.startsWith("http://127.0.0.1:"))
        val inner = if (isLocalhostCallback) {
            val urlB64 = android.util.Base64.encodeToString(
                clean.toByteArray(Charsets.UTF_8),
                android.util.Base64.NO_WRAP,
            )
            """
                CB_URL=${'$'}(printf '%s' '$urlB64' | base64 -d)
                curl -sS --max-time 15 "${'$'}CB_URL" >/dev/null 2>&1 || true
            """.trimIndent()
        } else {
            val eol = if (cli == CliHarness.ANTIGRAVITY) "\n" else "\r"
            val b64 = android.util.Base64.encodeToString(
                (clean + eol).toByteArray(Charsets.UTF_8),
                android.util.Base64.NO_WRAP,
            )
            val fifo = "/tmp/methings_auth_in_${cli.id}"
            val eofTail = if (cli == CliHarness.ANTIGRAVITY) "" else "\n  sleep 4\n  printf '\\004\\004' > $fifo 2>/dev/null || true"
            """
                if [ -p $fifo ]; then
                  printf '%s' '$b64' | base64 -d > $fifo$eofTail
                fi
            """.trimIndent()
        }
        _status.value = _status.value.copy(
            authCodeSubmitted = true,
            statusText = "サインインコードを送信しました。完了を確認中...",
        )
        return runLinuxBash(inner, "サインインコードを送信中...", logName = "methings_authcode.log", background = true)
    }

    /**
     * Signs in a CLI using an API key directly (stored in Ubuntu's ~/.methings_env + CLI native login).
     */
    fun signInWithApiKey(cli: CliHarness, apiKey: String): Result<Unit> {
        val clean = apiKey.trim()
        if (clean.isEmpty()) return Result.failure(IllegalArgumentException("APIキーが空です"))
        val envVar = when (cli) {
            CliHarness.ANTIGRAVITY -> "GEMINI_API_KEY"
            CliHarness.CLAUDE -> "ANTHROPIC_API_KEY"
            CliHarness.CODEX -> "OPENAI_API_KEY"
        }
        val b64 = android.util.Base64.encodeToString(clean.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP)
        val extraCmd = when (cli) {
            CliHarness.CODEX -> "printf '%s' \"\$KEY\" | codex login --with-api-key >/dev/null 2>&1 || true"
            else -> "true"
        }
        val inner = """
            set -e
            KEY=${'$'}(printf '%s' '$b64' | base64 -d)
            touch ~/.methings_env
            chmod 600 ~/.methings_env
            grep -v '^export $envVar=' ~/.methings_env > ~/.methings_env.tmp 2>/dev/null || true
            printf 'export %s=%q\n' '$envVar' "${'$'}KEY" >> ~/.methings_env.tmp
            mv ~/.methings_env.tmp ~/.methings_env
            grep -q 'methings_env' ~/.bashrc 2>/dev/null || echo '[ -f ~/.methings_env ] && source ~/.methings_env' >> ~/.bashrc
            export $envVar="${'$'}KEY"
            $extraCmd
            curl -sS -X POST "$PROGRESS_URL" -H 'Content-Type: application/json' \
              -d '{"event":"auth_done","cli":"${cli.id}"}' >/dev/null 2>&1 || true
        """.trimIndent()
        _status.value = _status.value.copy(
            statusText = "${cli.displayName} のAPIキーを保存中...",
        )
        return runLinuxBash(inner, "${cli.displayName} にAPIキーでサインイン中...", logName = "methings_apikey.log", background = true)
    }

    fun cancelAuthState() {
        _status.value = _status.value.copy(
            authenticatingCli = null,
            pendingAuthUrl = null,
            pendingDeviceCode = null,
            authCodeSubmitted = false,
        )
    }

    /**
     * Signs out a CLI by clearing its saved credentials inside Ubuntu and resetting local auth state.
     */
    fun signOutCli(cli: CliHarness): Result<Unit> {
        val nextAuth = _status.value.authenticatedClis - cli
        val nextHealth = _status.value.healthResults - cli
        prefs.edit().putStringSet(KEY_AUTH_CLIS, nextAuth.map { it.id }.toSet()).apply()
        _status.value = _status.value.copy(
            authenticatedClis = nextAuth,
            healthResults = nextHealth,
            authenticatingCli = if (_status.value.authenticatingCli == cli) null else _status.value.authenticatingCli,
            statusText = "${cli.displayName} からサインアウトしました",
        )
        val clearCmd = when (cli) {
            CliHarness.ANTIGRAVITY -> "(\"${'$'}HOME/.local/bin/agy\" logout >/dev/null 2>&1 || true); sed -i '/^export GEMINI_API_KEY=/d' ~/.methings_env 2>/dev/null || true; rm -rf \"${'$'}HOME/.gemini/antigravity-cli/antigravity-oauth-token\"* \"${'$'}HOME/.gemini/antigravity-cli/oauth\"* \"${'$'}HOME/.gemini/antigravity-cli/credentials\"* 2>/dev/null || true"
            CliHarness.CLAUDE -> "sed -i '/^export ANTHROPIC_API_KEY=/d' ~/.methings_env 2>/dev/null || true; (claude auth logout 2>/dev/null || true); rm -rf \"${'$'}HOME/.claude/.credentials.json\" \"${'$'}HOME/.claude/auth\"* 2>/dev/null || true"
            CliHarness.CODEX -> "sed -i '/^export OPENAI_API_KEY=/d' ~/.methings_env 2>/dev/null || true; (codex logout 2>/dev/null || true); rm -rf \"${'$'}HOME/.codex/auth.json\" 2>/dev/null || true"
        }
        return runLinuxBash(clearCmd, "${cli.displayName} からサインアウトしました", logName = "methings_signout.log", background = true)
    }

    /**
     * Headless end-to-end health check (NO Termux UI):
     * Verifies both MCP reachability from Ubuntu AND a real 1-word LLM response from the CLI.
     */
    fun healthCheckCli(cli: CliHarness): Result<Unit> {
        if (_status.value.checkingCli != null || _status.value.installingCli != null) {
            return Result.failure(IllegalStateException("Busy"))
        }
        _status.value = _status.value.copy(
            checkingCli = cli,
            errorText = null,
            statusText = "${cli.displayName} の疎通確認を実行中...",
        )
        val probeCmd = when (cli) {
            CliHarness.ANTIGRAVITY -> "timeout 35 \"${'$'}HOME/.local/bin/agy\" -p 'Reply with exactly: OK' --print-timeout 30s </dev/null"
            CliHarness.CLAUDE -> "timeout 35 claude -p 'Reply with exactly: OK' </dev/null"
            CliHarness.CODEX -> "timeout 35 codex exec --skip-git-repo-check 'Reply with exactly: OK' </dev/null"
        }
        val inner = """
            export PATH="${'$'}HOME/.local/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            export BROWSER=/bin/true
            [ -f ~/.methings_env ] && source ~/.methings_env
            MCP_OK=0
            if curl -fsS -X POST "$MCP_URL" -H 'Content-Type: application/json' -d '{"jsonrpc":"2.0","id":1,"method":"ping"}' >/dev/null 2>&1; then
              MCP_OK=1
            fi
            OUT=${'$'}($probeCmd 2>&1)
            RC=${'$'}?
            CLEAN=${'$'}(printf '%s' "${'$'}OUT" | tr '\r\n' ' ' | tr '"' "'" | cut -c1-90)
            if [ "${'$'}RC" -eq 0 ] && [ "${'$'}MCP_OK" -eq 1 ]; then
              curl -sS -X POST "$PROGRESS_URL" -H 'Content-Type: application/json' \
                -d "{\"event\":\"health_result\",\"cli\":\"${cli.id}\",\"ok\":true,\"message\":\"OK (MCP+LLM正常: ${'$'}CLEAN)\"}" >/dev/null 2>&1 || true
            else
              curl -sS -X POST "$PROGRESS_URL" -H 'Content-Type: application/json' \
                -d "{\"event\":\"health_result\",\"cli\":\"${cli.id}\",\"ok\":false,\"message\":\"NG (rc=${'$'}RC, mcp=${'$'}MCP_OK: ${'$'}CLEAN)\"}" >/dev/null 2>&1 || true
            fi
        """.trimIndent()
        val res = runLinuxBash(inner, "${cli.displayName} の疎通確認中...", logName = "methings_health_${cli.id}.log", background = true)
        if (res.isFailure) _status.value = _status.value.copy(checkingCli = null)
        return res
    }

    /**
     * Installs GitHub CLI (`gh`) arm64 binary into `$HOME/.local/bin/gh` (no root required; works in both Termux Ubuntu and AVF Debian).
     */
    fun installGitHubCli(): Result<Unit> {
        val st = _status.value
        if (!st.linuxReady) return Result.failure(IllegalStateException("Linux environment is not ready"))
        if (st.github.installing || st.github.authenticating) return Result.failure(IllegalStateException("GitHub CLI task already running"))
        _status.value = st.copy(
            github = st.github.copy(
                installing = true,
                errorText = null,
                statusText = "GitHub CLI (gh) をダウンロード・導入中...",
            ),
        )
        val inner = """
            set -e
            export PATH="${'$'}HOME/.local/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            mkdir -p "${'$'}HOME/.local/bin" /tmp/gh_inst
            rm -rf /tmp/gh_inst/*
            ARCH=${'$'}(uname -m)
            case "${'$'}ARCH" in
              aarch64|arm64) GH_ARCH="arm64" ;;
              x86_64|amd64)  GH_ARCH="amd64" ;;
              *)             GH_ARCH="arm64" ;;
            esac
            URL=${'$'}(curl -fsSL https://api.github.com/repos/cli/cli/releases/latest \
              | grep -oE "https://github\.com/cli/cli/releases/download/[^\"']+/gh_[^\"']+_linux_${'$'}{GH_ARCH}\.tar\.gz" \
              | head -n 1 || true)
            if [ -z "${'$'}URL" ]; then
              curl -sS -X POST "$PROGRESS_URL" -H 'Content-Type: application/json' \
                -d '{"event":"gh_install_failed","message":"GitHub CLI リリース URL の取得に失敗しました"}' >/dev/null 2>&1 || true
              exit 1
            fi
            curl -fsSL "${'$'}URL" -o /tmp/gh_inst/gh.tar.gz
            tar -xzf /tmp/gh_inst/gh.tar.gz -C /tmp/gh_inst
            BIN=${'$'}(find /tmp/gh_inst -type f -name gh -path '*/bin/gh' | head -n 1 || true)
            if [ -z "${'$'}BIN" ]; then
              curl -sS -X POST "$PROGRESS_URL" -H 'Content-Type: application/json' \
                -d '{"event":"gh_install_failed","message":"アーカイブ内に gh バイナリが見つかりません"}' >/dev/null 2>&1 || true
              exit 1
            fi
            cp "${'$'}BIN" "${'$'}HOME/.local/bin/gh"
            chmod +x "${'$'}HOME/.local/bin/gh"
            rm -rf /tmp/gh_inst
            VER=${'$'}("${'$'}HOME/.local/bin/gh" --version 2>/dev/null | grep -oE '[0-9]+\.[0-9]+\.[0-9]+' | head -n 1 || true)
            curl -sS -X POST "$PROGRESS_URL" -H 'Content-Type: application/json' \
              -d "{\"event\":\"gh_install_done\",\"version\":\"${'$'}VER\"}" >/dev/null 2>&1 || true
        """.trimIndent()
        val res = runLinuxBash(inner, "GitHub CLI (gh) をインストール中...", logName = "methings_gh_install.log", background = true, useWakeLock = true)
        if (res.isFailure) {
            _status.value = _status.value.copy(
                github = _status.value.github.copy(
                    installing = false,
                    errorText = res.exceptionOrNull()?.message ?: "Install failed",
                ),
            )
        }
        return res
    }

    /**
     * 1-tap GitHub OAuth Device Flow sign-in:
     * Runs `gh auth login`, extracts the one-time code, auto-copies & opens Chrome Custom Tab (local),
     * configures `gh auth setup-git` and Git user.name/user.email if empty, then auto-returns to me.things!
     */
    fun startGitHubAuth(remote: Boolean = false): Result<Unit> {
        val st = _status.value
        if (!st.linuxReady) return Result.failure(IllegalStateException("Linux environment is not ready"))
        if (st.github.installing) return Result.failure(IllegalStateException("GitHub CLI is installing"))
        ghRemoteAuthMode = remote
        val nonce = java.util.UUID.randomUUID().toString().replace("-", "").take(12)
        ghAuthNonce = nonce
        _status.value = st.copy(
            github = st.github.copy(
                authenticating = true,
                deviceCode = null,
                authUrl = null,
                errorText = null,
                statusText = "GitHub ワンタイムコードを発行中...",
            ),
        )
        // Run gh auth login non-interactively (no PTY + GH_PROMPT_DISABLED=1) so gh skips the
        // interactive "Authenticate Git with your GitHub credentials? (Y/n)" prompt and immediately
        // outputs the OAuth Device Flow one-time code and starts polling for approval.
        val inner = """
            export PATH="${'$'}HOME/.local/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            export BROWSER=/bin/true
            export GH_BROWSER=/bin/true
            export GH_PROMPT_DISABLED=1
            pkill -f "^gh auth login" 2>/dev/null || true
            pkill -f "^timeout 240 gh auth login" 2>/dev/null || true
            pkill -f "^script -qfc gh auth login" 2>/dev/null || true
            LOG=/tmp/methings_gh_auth_${nonce}.log
            rm -f "${'$'}LOG"
            touch "${'$'}LOG"
            (
              SENT=0
              for _i in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16 17 18 19 20 21 22 23 24 25 26 27 28 29 30 31 32 33 34 35 36 37 38 39 40; do
                sleep 0.5
                CLEAN=${'$'}(tr '\r' '\n' < "${'$'}LOG" 2>/dev/null | sed -E 's/\x1B\[[0-9;?]*[A-Za-z]//g')
                CODE=${'$'}(printf '%s\n' "${'$'}CLEAN" | grep -oE '\b[A-Z0-9]{4}-[A-Z0-9]{4}\b' | head -n 1 || true)
                if [ -n "${'$'}CODE" ] && [ "${'$'}SENT" -eq 0 ]; then
                  SENT=1
                  URL=${'$'}(printf '%s\n' "${'$'}CLEAN" | grep -oE 'https://github\.com/login/device[^[:space:]]*' | head -n 1 || true)
                  URL=${'$'}{URL:-"https://github.com/login/device"}
                  curl -sS -X POST "$PROGRESS_URL" -H 'Content-Type: application/json' \
                    -d "{\"event\":\"gh_auth_code\",\"nonce\":\"$nonce\",\"code\":\"${'$'}CODE\",\"url\":\"${'$'}URL\"}" >/dev/null 2>&1 || true
                  break
                fi
              done
            ) &
            WPID=${'$'}!
            timeout 240 gh auth login -h github.com -p https -w --scopes repo,read:org,gist </dev/null > "${'$'}LOG" 2>&1 || true
            kill ${'$'}WPID 2>/dev/null || true
            if gh auth status -h github.com >/dev/null 2>&1; then
              gh auth setup-git >/dev/null 2>&1 || true
              GH_USER=${'$'}(gh api user --jq '.login' 2>/dev/null | tr -d '\r\n"\\' | cut -c1-60 || true)
              CUR_NAME=${'$'}(git config --global --get user.name 2>/dev/null || true)
              CUR_EMAIL=${'$'}(git config --global --get user.email 2>/dev/null || true)
              if [ -z "${'$'}CUR_NAME" ]; then
                API_NAME=${'$'}(gh api user --jq '.name // .login' 2>/dev/null | tr '\r\n' ' ' | sed 's/["\\]//g' | cut -c1-80 || true)
                [ -n "${'$'}API_NAME" ] && git config --global user.name "${'$'}API_NAME" 2>/dev/null || true
                CUR_NAME="${'$'}API_NAME"
              fi
              if [ -z "${'$'}CUR_EMAIL" ]; then
                API_EMAIL=${'$'}(gh api user --jq '.email // empty' 2>/dev/null | tr -d '\r\n"\\' | cut -c1-120 || true)
                if [ -z "${'$'}API_EMAIL" ] && [ -n "${'$'}GH_USER" ]; then
                  API_ID=${'$'}(gh api user --jq '.id // empty' 2>/dev/null | tr -d '\r\n' || true)
                  [ -n "${'$'}API_ID" ] && API_EMAIL="${'$'}{API_ID}+${'$'}{GH_USER}@users.noreply.github.com"
                fi
                [ -n "${'$'}API_EMAIL" ] && git config --global user.email "${'$'}API_EMAIL" 2>/dev/null || true
                CUR_EMAIL="${'$'}API_EMAIL"
              fi
              CUR_NAME=${'$'}(printf '%s' "${'$'}CUR_NAME" | sed 's/["\\]//g' | cut -c1-80)
              CUR_EMAIL=${'$'}(printf '%s' "${'$'}CUR_EMAIL" | sed 's/["\\]//g' | cut -c1-120)
              curl -sS -X POST "$PROGRESS_URL" -H 'Content-Type: application/json' \
                -d "{\"event\":\"gh_auth_done\",\"nonce\":\"$nonce\",\"username\":\"${'$'}GH_USER\",\"git_name\":\"${'$'}CUR_NAME\",\"git_email\":\"${'$'}CUR_EMAIL\"}" >/dev/null 2>&1 || true
            else
              ERR=${'$'}(tr '\r' '\n' < "${'$'}LOG" 2>/dev/null | sed -E 's/\x1B\[[0-9;?]*[A-Za-z]//g' | grep -iE 'error|failed|expired|denied' | head -n 1 | tr -d '"\\' | cut -c1-160 || true)
              MSG=${'$'}{ERR:-"GitHub サインインが完了しませんでした"}
              curl -sS -X POST "$PROGRESS_URL" -H 'Content-Type: application/json' \
                -d "{\"event\":\"gh_auth_failed\",\"nonce\":\"$nonce\",\"message\":\"${'$'}MSG\"}" >/dev/null 2>&1 || true
            fi
            rm -f "${'$'}LOG"
        """.trimIndent()
        val res = runLinuxBash(inner, "GitHub にサインイン中...", logName = "methings_gh_auth_run.log", background = true, useWakeLock = true)
        if (res.isFailure) {
            ghAuthNonce = ""
            _status.value = _status.value.copy(
                github = _status.value.github.copy(
                    authenticating = false,
                    errorText = res.exceptionOrNull()?.message ?: "Auth failed",
                ),
            )
        }
        return res
    }

    fun cancelGitHubAuth() {
        ghAuthNonce = ""
        jp.espresso3389.methings.device.DeviceAuthAutofillController.cancel()
        _status.value = _status.value.copy(
            github = _status.value.github.copy(
                authenticating = false,
                deviceCode = null,
                authUrl = null,
                statusText = "",
            ),
        )
        runCatching {
            runLinuxBash("pkill -f \"^gh auth login\" 2>/dev/null || true; pkill -f \"^timeout 240 gh auth login\" 2>/dev/null || true", "GitHub 認証キャンセル", logName = "methings_gh_cancel.log", background = true)
        }
    }

    fun saveGitHubConfig(gitName: String, gitEmail: String, defaultRepo: String): Result<Unit> {
        val cleanName = gitName.trim().take(80)
        val cleanEmail = gitEmail.trim().take(120)
        val cleanRepo = defaultRepo.trim().take(120)
        val bKey = _status.value.backend.id
        prefs.edit()
            .putString(KEY_GITHUB_DEFAULT_REPO, cleanRepo)
            .putString(KEY_GITHUB_GIT_NAME_PREFIX + bKey, cleanName)
            .putString(KEY_GITHUB_GIT_EMAIL_PREFIX + bKey, cleanEmail)
            .apply()
        _status.value = _status.value.copy(
            github = _status.value.github.copy(
                gitName = cleanName,
                gitEmail = cleanEmail,
                defaultRepo = cleanRepo,
                errorText = null,
                statusText = "Git / GitHub 設定を保存しました",
            ),
        )
        if (!_status.value.linuxReady) return Result.success(Unit)
        val sqName = cleanName.replace("'", "'\"'\"'")
        val sqEmail = cleanEmail.replace("'", "'\"'\"'")
        val inner = buildString {
            appendLine("export PATH=\"\$HOME/.local/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin\"")
            if (cleanName.isNotEmpty()) appendLine("git config --global user.name '$sqName' 2>/dev/null || true")
            if (cleanEmail.isNotEmpty()) appendLine("git config --global user.email '$sqEmail' 2>/dev/null || true")
            appendLine("command -v gh >/dev/null 2>&1 && gh auth setup-git >/dev/null 2>&1 || true")
        }
        return runLinuxBash(inner, "Git 設定を反映中...", logName = "methings_gh_cfg.log", background = true)
    }

    fun setGitHubAutoReactOwner(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_GITHUB_AUTO_REACT_OWNER, enabled).apply()
        _status.value = _status.value.copy(
            github = _status.value.github.copy(autoReactOwner = enabled),
        )
    }

    fun signOutGitHubCli(): Result<Unit> {
        val bKey = _status.value.backend.id
        prefs.edit()
            .putBoolean(KEY_GITHUB_AUTHED_PREFIX + bKey, false)
            .putString(KEY_GITHUB_USER_PREFIX + bKey, "")
            .apply()
        _status.value = _status.value.copy(
            github = _status.value.github.copy(
                authenticated = false,
                username = "",
                authenticating = false,
                deviceCode = null,
                authUrl = null,
                errorText = null,
                statusText = "GitHub からサインアウトしました",
            ),
        )
        val inner = """
            export PATH="${'$'}HOME/.local/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            (gh auth logout -h github.com >/dev/null 2>&1 || true)
            rm -f "${'$'}HOME/.config/gh/hosts.yml" 2>/dev/null || true
        """.trimIndent()
        return runLinuxBash(inner, "GitHub からサインアウト中...", logName = "methings_gh_signout.log", background = true)
    }

    /**
     * Unified Linux script dispatcher:
     * - LinuxBackend.LINUX_TERMINAL -> POST http://127.0.0.1:33395/exec inside Pixel's AVF Debian VM
     * - LinuxBackend.TERMUX         -> proot-distro login ubuntu inside Termux RUN_COMMAND
     */
    fun runLinuxBash(
        innerScript: String,
        label: String,
        logName: String = "methings_exec.log",
        background: Boolean = true,
        useWakeLock: Boolean = false,
    ): Result<Unit> {
        if (_status.value.backend == LinuxBackend.LINUX_TERMINAL) {
            return runAvfBash(innerScript, label, logName)
        }
        val safeLog = logName.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val script = buildTermuxProotBashCommand(
            innerScript = innerScript,
            safeLog = safeLog,
            useWakeLock = useWakeLock,
            stageScript = { stagedScripts.stage(it) },
        )
        return runTermuxBash(script, label, background = background)
    }

    private fun runAvfBash(innerScript: String, label: String, logName: String): Result<Unit> {
        val tok = getSharedAccessToken()
        // Rewrite localhost:33390 to the actual proxy port currently served by runner.py
        // (33394 on updated runners, or 33390 while an older runner is still active).
        val targetPort = activeAvfProxyPort
        val rewrittenScript = if (targetPort != AVF_HOST_PORT) {
            innerScript.replace(
                "http://127.0.0.1:$AVF_HOST_PORT",
                "http://127.0.0.1:$targetPort",
            )
        } else {
            innerScript
        }
        val payload = JSONObject().apply {
            put("script", rewrittenScript)
            put("log_name", logName)
        }.toString()
        val execCall: () -> Result<Unit> = {
            fun tryPostOnce(): Result<Unit> {
                val req = Request.Builder()
                    .url("$AVF_RUNNER_BASE/exec")
                    .apply { if (tok.isNotEmpty()) header("X-Methings-Token", tok) }
                    .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .build()
                return try {
                    avfClient.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) {
                            val err = "Linux Terminal runner HTTP ${resp.code}"
                            Result.failure(IllegalStateException(err))
                        } else {
                            _status.value = _status.value.copy(linuxTerminalReady = true, statusText = label)
                            Result.success(Unit)
                        }
                    }
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }
            var res = tryPostOnce()
            if (res.isFailure && ensureLinuxBackendAwake("run_avf_bash")) {
                res = tryPostOnce()
            }
            if (res.isFailure) {
                val e = res.exceptionOrNull()
                val err = "Linux Terminal (AVF) に接続できません (port $AVF_RUNNER_PORT): ${e?.message ?: "unreachable"}"
                _status.value = _status.value.copy(linuxTerminalReady = false, errorText = err, statusText = err)
            }
            res
        }
        return if (Looper.myLooper() == Looper.getMainLooper()) {
            Thread { execCall() }.start()
            _status.value = _status.value.copy(statusText = label)
            Result.success(Unit)
        } else {
            execCall()
        }
    }

    fun runTermuxBash(bashCommand: String, label: String, background: Boolean = false): Result<Unit> {
        refreshStatus()
        if (!_status.value.termuxInstalled) {
            return Result.failure(IllegalStateException("Termux is not installed"))
        }
        val effectiveCommand = buildTermuxRunCommandArgument(
            bashCommand = bashCommand,
            stageScript = { stagedScripts.stage(it) },
        )
        return try {
            val intent = Intent(ACTION_RUN_COMMAND).apply {
                setClassName(TERMUX_PACKAGE, TERMUX_SERVICE)
                putExtra("com.termux.RUN_COMMAND_PATH", "/data/data/com.termux/files/usr/bin/bash")
                putExtra("com.termux.RUN_COMMAND_ARGUMENTS", arrayOf("-lc", effectiveCommand))
                putExtra("com.termux.RUN_COMMAND_WORKDIR", "/data/data/com.termux/files/home")
                putExtra("com.termux.RUN_COMMAND_BACKGROUND", background)
                putExtra("com.termux.RUN_COMMAND_SESSION_ACTION", "0")
            }
            if (!background) {
                // Bring Termux to foreground FIRST from me.things (foreground Activity)
                // so Termux does NOT need SYSTEM_ALERT_WINDOW ("Display over other apps")!
                context.packageManager.getLaunchIntentForPackage(TERMUX_PACKAGE)?.let { launch ->
                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(launch)
                }
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                    runCatching {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            context.startForegroundService(intent)
                        } else {
                            context.startService(intent)
                        }
                    }
                }, 450L)
            } else {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }
            _status.value = _status.value.copy(statusText = label)
            Result.success(Unit)
        } catch (e: Exception) {
            _status.value = _status.value.copy(
                errorText = e.message,
                statusText = "実行に失敗しました: ${e.message}",
            )
            Result.failure(e)
        }
    }
}

internal class TermuxScriptStagingStore(
    private val ttlMs: Long = 180_000L,
    private val maxEntries: Int = 64,
    private val nowProvider: () -> Long = { System.currentTimeMillis() },
) {
    private data class Entry(val script: String, val expiresAtMs: Long)

    private val entries = ConcurrentHashMap<String, Entry>()
    private val random = SecureRandom()
    private val idPattern = Regex("^[0-9a-f]{32}$")

    fun stage(script: String): String {
        val now = nowProvider()
        prune(now)
        val id = nextId()
        entries[id] = Entry(script = script, expiresAtMs = now + ttlMs)
        if (entries.size > maxEntries) {
            val overflow = entries.size - maxEntries
            entries.entries
                .sortedBy { it.value.expiresAtMs }
                .take(overflow)
                .forEach { entries.remove(it.key) }
        }
        return id
    }

    fun get(id: String): String? {
        if (!idPattern.matches(id)) return null
        val now = nowProvider()
        val entry = entries[id] ?: return null
        if (entry.expiresAtMs <= now) {
            entries.remove(id)
            return null
        }
        return entry.script
    }

    private fun prune(now: Long) {
        entries.entries.removeIf { it.value.expiresAtMs <= now }
    }

    private fun nextId(): String {
        val bytes = ByteArray(16)
        random.nextBytes(bytes)
        val hex = CharArray(32)
        val digits = "0123456789abcdef"
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xff
            hex[i * 2] = digits[v ushr 4]
            hex[i * 2 + 1] = digits[v and 0x0f]
        }
        return String(hex)
    }
}

internal fun buildTermuxProotBashCommand(
    innerScript: String,
    safeLog: String,
    useWakeLock: Boolean,
    stageScript: (String) -> String,
    maxInlineBytes: Int = TermuxBootstrapManager.TERMUX_INLINE_SCRIPT_MAX_BYTES,
    scriptBaseUrl: String = TermuxBootstrapManager.TERMUX_SCRIPT_BASE_URL,
): String {
    val wakeLine = if (useWakeLock) "termux-wake-lock 2>/dev/null || true\n" else ""
    val inlineScript = buildString {
        append("exec > \"\$HOME/$safeLog\" 2>&1\n")
        append(wakeLine)
        append("proot-distro login ubuntu -- bash -lc '")
        append(innerScript.replace("'", "'\"'\"'"))
        append("'")
    }
    if (inlineScript.toByteArray(Charsets.UTF_8).size <= maxInlineBytes) {
        return inlineScript
    }
    // Keep the RUN_COMMAND argument well below Linux MAX_ARG_STRLEN (128 KiB) to avoid execve E2BIG.
    val scriptId = stageScript(innerScript)
    val url = "$scriptBaseUrl/$scriptId"
    val loader = "SCRIPT_FILE=\$(mktemp /tmp/methings_run_XXXXXX.sh) && " +
        "trap \"rm -f \\\"\$SCRIPT_FILE\\\"\" EXIT && " +
        "chmod 600 \"\$SCRIPT_FILE\" && " +
        "curl -fsSL --retry 15 --retry-delay 1 --retry-all-errors --connect-timeout 3 \"$url\" -o \"\$SCRIPT_FILE\" && " +
        "bash \"\$SCRIPT_FILE\""
    return buildString {
        append("exec > \"\$HOME/$safeLog\" 2>&1\n")
        append(wakeLine)
        append("proot-distro login ubuntu -- bash -lc '")
        append(loader)
        append("'")
    }
}

internal fun buildTermuxRunCommandArgument(
    bashCommand: String,
    stageScript: (String) -> String,
    maxInlineBytes: Int = TermuxBootstrapManager.TERMUX_INLINE_SCRIPT_MAX_BYTES,
    scriptBaseUrl: String = TermuxBootstrapManager.TERMUX_SCRIPT_BASE_URL,
): String {
    if (bashCommand.toByteArray(Charsets.UTF_8).size <= maxInlineBytes) {
        return bashCommand
    }
    val scriptId = stageScript(bashCommand)
    val url = "$scriptBaseUrl/$scriptId"
    return "SCRIPT_FILE=\$(mktemp \"\${TMPDIR:-/data/data/com.termux/files/usr/tmp}/methings_termux_XXXXXX.sh\") && " +
        "trap \"rm -f \\\"\$SCRIPT_FILE\\\"\" EXIT && " +
        "chmod 600 \"\$SCRIPT_FILE\" && " +
        "curl -fsSL --retry 15 --retry-delay 1 --retry-all-errors --connect-timeout 3 \"$url\" -o \"\$SCRIPT_FILE\" && " +
        "bash \"\$SCRIPT_FILE\""
}

internal fun buildAvfRunnerUpgradeScript(fallbackDownloadUrl: String? = null): String {
    val fetchStep = if (!fallbackDownloadUrl.isNullOrBlank()) {
        """curl -fsSL --connect-timeout 5 "$fallbackDownloadUrl" -o "${'$'}HOME/.methings/runner.py.tmp" || exit 1"""
    } else {
        ""
    }
    return buildString {
        append("set -e\n")
        if (fetchStep.isNotEmpty()) {
            append(fetchStep).append("\n")
        }
        append("[ -s \"\${HOME}/.methings/runner.py.tmp\" ] || exit 1\n")
        append("chmod 700 \"\${HOME}/.methings/runner.py.tmp\"\n")
        append("mv -f \"\${HOME}/.methings/runner.py.tmp\" \"\${HOME}/.methings/runner.py\"\n")
        append("if [ -f /etc/systemd/system/methings-runner.service ] && ! grep -q '^KillMode=process' /etc/systemd/system/methings-runner.service 2>/dev/null; then\n")
        append("  sudo -n sed -i '/^Restart=/i KillMode=process' /etc/systemd/system/methings-runner.service 2>/dev/null && sudo -n systemctl daemon-reload 2>/dev/null || true\n")
        append("fi\n")
        append("(sleep 0.3; sudo -n systemctl restart methings-runner 2>/dev/null || (pkill -f '.methings/runner.py' 2>/dev/null; sleep 0.3; set -a; . ~/.methings/runner.env; set +a; nohup python3 ~/.methings/runner.py >/tmp/methings_runner.log 2>&1 &)) </dev/null >/dev/null 2>&1 &\n")
    }
}

internal fun buildCliChatCommand(
    cli: CliHarness,
    safeSessId: String,
    safeModel: String,
    streamSpeech: Boolean,
    scopedMcpUrl: String,
    claudeMcpConfigPath: String,
): String {
    val modelFlag = if (safeModel.isNotEmpty()) "--model '$safeModel' " else ""
    val partial = if (streamSpeech) "--include-partial-messages " else ""
    return when (cli) {
        CliHarness.ANTIGRAVITY -> if (safeSessId.isNotEmpty()) {
            "\"${'$'}HOME/.local/bin/agy\" ${modelFlag}-p \"${'$'}PROMPT\" --resume '$safeSessId' --output-format stream-json --dangerously-skip-permissions </dev/null"
        } else {
            "\"${'$'}HOME/.local/bin/agy\" ${modelFlag}-p \"${'$'}PROMPT\" --output-format stream-json --dangerously-skip-permissions </dev/null"
        }
        CliHarness.CLAUDE -> {
            // Termux proot-distro Ubuntu runs as simulated uid=0 inside Android's unprivileged app sandbox.
            // Claude Code rejects bypassPermissions under uid=0 unless IS_SANDBOX=1 is exported.
            val sandboxSetup = "if [ \"${'$'}(id -u 2>/dev/null || echo 1)\" = \"0\" ]; then export IS_SANDBOX=1; fi; "
            val resumeFlag = if (safeSessId.isNotEmpty()) "--resume '$safeSessId' " else ""
            "${sandboxSetup}claude ${partial}${modelFlag}--mcp-config '$claudeMcpConfigPath' -p \"${'$'}PROMPT\" ${resumeFlag}--output-format stream-json --verbose --permission-mode bypassPermissions </dev/null"
        }
        CliHarness.CODEX -> if (safeSessId.isNotEmpty()) {
            "codex exec resume ${modelFlag}-c 'mcp_servers.methings.url=\"$scopedMcpUrl\"' --skip-git-repo-check --dangerously-bypass-approvals-and-sandbox --json '$safeSessId' \"${'$'}PROMPT\" </dev/null"
        } else {
            "codex exec ${modelFlag}-c 'mcp_servers.methings.url=\"$scopedMcpUrl\"' --skip-git-repo-check --dangerously-bypass-approvals-and-sandbox --json \"${'$'}PROMPT\" </dev/null"
        }
    }
}

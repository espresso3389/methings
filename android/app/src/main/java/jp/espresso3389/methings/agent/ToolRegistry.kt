package jp.espresso3389.methings.agent

import android.Manifest
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.Build
import jp.espresso3389.methings.device.VoiceController
import java.io.File
import kotlin.math.sqrt
import jp.espresso3389.methings.accessibility.AccessDecision
import jp.espresso3389.methings.accessibility.AccessibilityPolicyEvaluator
import jp.espresso3389.methings.accessibility.AccessibilityPolicyStore
import jp.espresso3389.methings.accessibility.AgentAccessibilityService
import jp.espresso3389.methings.accessibility.UiTreeQueryOptions
import jp.espresso3389.methings.accessibility.UnlockCredentialStore
import jp.espresso3389.methings.device.AiCoreController
import jp.espresso3389.methings.device.ArCoreSlamEngine
import jp.espresso3389.methings.device.AudioRecorderController
import jp.espresso3389.methings.device.BleController
import jp.espresso3389.methings.device.CameraController
import jp.espresso3389.methings.device.DeviceControlController
import jp.espresso3389.methings.device.MediaClipboardController
import jp.espresso3389.methings.device.MiniSlamEngine
import jp.espresso3389.methings.device.PermissionHelper
import jp.espresso3389.methings.device.SensorController
import jp.espresso3389.methings.device.LocalAdbController
import jp.espresso3389.methings.notification.AgentNotificationListener
import jp.espresso3389.methings.script.ScriptEngine
import jp.espresso3389.methings.service.TriggerEngine
import jp.espresso3389.methings.update.AppUpdater
import jp.espresso3389.methings.usb.MicroPythonClient
import jp.espresso3389.methings.usb.PicobootProtocol
import jp.espresso3389.methings.usb.UsbSerialManager
import jp.espresso3389.methings.usb.UsbEcmBridgeController
import jp.espresso3389.methings.usb.UsbEcmState
import jp.espresso3389.methings.usb.UsbPicobootFlasher
import jp.espresso3389.methings.usb.UsbSerialRfc2217Bridge
import jp.espresso3389.methings.util.SharedFiles
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import kotlin.math.abs
import kotlin.math.hypot

class ToolRegistry(
    private val context: Context,
    private val usbSerial: UsbSerialManager,
    private val microPython: MicroPythonClient,
    private val cameraController: CameraController,
    private val sensorController: SensorController,
    private val memoryStore: MemoryStore,
    private val settingsStore: SettingsStore,
    private val llmClient: LlmClient,
    val scriptEngine: ScriptEngine = ScriptEngine(),
) {
    internal val voice = VoiceController(context)
    data class MediaAttachment(
        val file: File,
        val filename: String,
        val mimeType: String,
        val url: String,
        val kind: String,
    )

    @Volatile private var lastCaptureYawDeg: Double? = null
    @Volatile private var referenceImageBase64: String? = null
    @Volatile private var referenceImageName: String? = null
    @Volatile private var latestAttachmentText: String? = null
    @Volatile private var latestAttachmentName: String? = null
    @Volatile private var latestAttachmentFile: MediaAttachment? = null
    @Volatile var localBaseUrlProvider: (() -> String)? = null
    @Volatile var avfRfc2217ProxyProvider: (() -> Int?)? = null
    @Volatile var fastVisionFallback: (suspend (prompt: String, imageBase64Jpeg: String?) -> String)? = null
    private val jsLibDir: File = File(context.filesDir, "js_lib").apply { mkdirs() }
    val slamEngine = MiniSlamEngine(cellSizeM = 0.12, stateFile = File(context.filesDir, "slam_map_state.json"))
    val arCoreSlam = ArCoreSlamEngine(context, slamEngine)
    val localAdbController = LocalAdbController(context)
    val usbSerialBridge = UsbSerialRfc2217Bridge(usbSerial)
    val usbEcmBridge = UsbEcmBridgeController(context, usbSerial)
    val usbPicobootFlasher = UsbPicobootFlasher(context, usbSerial)
    val aiCoreController = AiCoreController()
    val deviceControlController = DeviceControlController(context)
    val audioRecorderController = AudioRecorderController(context)
    val mediaClipboardController = MediaClipboardController(context)
    val bleController = BleController(context)
    val accessibilityPolicyStore = AccessibilityPolicyStore(context)
    val unlockCredentialStore = UnlockCredentialStore(context)
    @Volatile var triggerEngine: TriggerEngine? = null
    /** The chat whose agent is calling. */
    @Volatile var callerSessionProvider: () -> String = { "" }
    @Volatile var peerMeshController: jp.espresso3389.methings.device.PeerMeshController? = null
    @Volatile var capabilitiesProvider: (() -> JSONObject)? = null
    @Volatile var appActionHandler: ((action: String, args: JSONObject) -> JSONObject)? = null
    private val appUpdater = AppUpdater(context)
    val hardwareLock = HardwareResourceLock()
    private val inFlightTools = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()

    /**
     * Collects non-resumable on-device hardware operations that cannot survive an APK restart.
     * External Linux CLI agent turns (Antigravity / Claude / Codex) intentionally do NOT block updates
     * because they run outside the Android app process and reconnect after restart.
     */
    fun collectUpdateBlockers(): List<jp.espresso3389.methings.update.UpdateBlocker> {
        val out = mutableListOf<jp.espresso3389.methings.update.UpdateBlocker>()
        fun count(name: String) = inFlightTools[name]?.get() ?: 0

        if (voice.chatActive) {
            out += jp.espresso3389.methings.update.UpdateBlocker("voice_chat", "Voice Chat", "Active voice conversation")
        }
        if (count("camera_record_video") > 0) {
            out += jp.espresso3389.methings.update.UpdateBlocker("camera_record_video", "Video Recording", "Camera video capture in progress")
        }
        if (count("audio_record") > 0) {
            out += jp.espresso3389.methings.update.UpdateBlocker("audio_record", "Audio Recording", "Microphone recording in progress")
        }
        if (count("usb_rp2_flash_uf2") > 0) {
            out += jp.espresso3389.methings.update.UpdateBlocker("usb_rp2_flash_uf2", "Firmware Flashing", "RP2040/RP2350 UF2 flash in progress")
        }
        if (usbSerial.isOpen || usbSerialBridge.isRunning) {
            out += jp.espresso3389.methings.update.UpdateBlocker("usb_serial", "USB Serial", "Serial / RFC2217 connection open")
        }
        if (usbEcmBridge.state.value.running) {
            out += jp.espresso3389.methings.update.UpdateBlocker("usb_ecm", "USB Ethernet (VPN)", "CDC-ECM network bridge active")
        }
        if (arCoreSlam.isRunning) {
            out += jp.espresso3389.methings.update.UpdateBlocker("slam", "ARCore SLAM", "Live SLAM mapping session")
        }
        val activeIo = listOf("motor_pid_drive", "mpy_exec", "serial_write", "ble_connect", "ble_write", "ble_read")
            .filter { count(it) > 0 }
        if (activeIo.isNotEmpty()) {
            out += jp.espresso3389.methings.update.UpdateBlocker("hardware_io", "Hardware I/O", activeIo.joinToString(", "))
        }
        return out
    }

    /**
     * Gracefully terminates interruptible hardware sessions when the user explicitly forces an OTA update.
     */
    fun forceStopInterruptibleUpdateBlockers() {
        runCatching { if (voice.chatActive) voice.stopFromUi() }
        runCatching { if (arCoreSlam.isRunning) arCoreSlam.stop() }
        runCatching { if (usbSerialBridge.isRunning) usbSerialBridge.stop() }
        runCatching { if (usbSerial.isOpen) usbSerial.close() }
        runCatching { if (usbEcmBridge.state.value.running) usbEcmBridge.stop("force_ota_update") }
    }

    init {
        seedDefaultJsLibs()
    }

    fun setReferenceImage(base64Jpeg: String?, name: String? = null) {
        if (!base64Jpeg.isNullOrBlank()) {
            referenceImageBase64 = base64Jpeg
            referenceImageName = name
            latestAttachmentName = name
            latestAttachmentText = null
            latestAttachmentFile = null
        }
    }

    fun setLatestAttachmentText(text: String?, name: String? = null) {
        if (!text.isNullOrBlank()) {
            latestAttachmentText = text
            latestAttachmentName = name
            referenceImageBase64 = null
            latestAttachmentFile = null
        }
    }

    fun setLatestAttachmentFile(file: File, filename: String, mimeType: String, url: String, kind: String) {
        latestAttachmentFile = MediaAttachment(file, filename, mimeType, url, kind)
        latestAttachmentName = filename
        referenceImageBase64 = null
        latestAttachmentText = null
    }

    private fun guessAttachmentMime(name: String): String {
        return when (name.substringAfterLast('.', "").lowercase()) {
            "mp3" -> "audio/mpeg"
            "m4a", "aac" -> "audio/mp4"
            "wav" -> "audio/wav"
            "ogg", "oga" -> "audio/ogg"
            "opus" -> "audio/opus"
            "flac" -> "audio/flac"
            "mp4", "m4v" -> "video/mp4"
            "webm" -> "video/webm"
            "mov" -> "video/quicktime"
            "mkv" -> "video/x-matroska"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "pdf" -> "application/pdf"
            "zip" -> "application/zip"
            "apk" -> "application/vnd.android.package-archive"
            "json" -> "application/json"
            "txt", "md", "csv", "log" -> "text/plain"
            else -> "application/octet-stream"
        }
    }

    private fun mediaKindFromMime(mime: String): String = when {
        mime.startsWith("audio/", true) -> "audio"
        mime.startsWith("video/", true) -> "video"
        mime.startsWith("image/", true) -> "image"
        else -> "file"
    }

    data class InstantSnapshot(
        val base64Jpeg: String,
        val savedPath: String,
        val keyframeId: String?,
        val x: Double?,
        val y: Double?,
        val yawDeg: Double?,
        val pitchDeg: Double?,
        val poseSummary: String,
    )

    /**
     * Immediate hardware E-Stop when the user taps Stop (or interrupts mid-run):
     * 1. Cancels any running QuickJS `run_script` control loop immediately.
     * 2. Stops ARCore SLAM cleanly when [stopSlam] is true (kept alive on mid-run steer interrupts).
     * 3. Sends an immediate motor stop() over USB serial if M5Stack is open.
     */
    suspend fun emergencyStopHardware(stopSlam: Boolean = true) {
        scriptEngine.cancelActiveScript()
        if (stopSlam) {
            runCatching { arCoreSlam.stop() }
        }
        if (usbSerial.isOpen) {
            runCatching {
                withTimeoutOrNull(1200L) {
                    microPython.exec("try:\n stop()\nexcept:\n pass\n", timeoutMs = 1000L)
                }
            }
        }
    }

    /**
     * Captures the current camera view + SLAM pose immediately (takes ~40ms when ARCore is active)
     * and records it as a geo-tagged PhotoKeyframe so "今見てるこれ！" never misses timing.
     */
    suspend fun captureInstantSnapshot(tag: String = "user_now"): InstantSnapshot? {
        val photoRes = if (arCoreSlam.isRunning) {
            arCoreSlam.captureLiveBitmap().fold(
                onSuccess = { bmp ->
                    cameraController.processExternalBitmap(
                        srcBitmap = bmp,
                        lens = "back",
                        cameraId = "arcore",
                        maxEdge = 1024,
                        annotateOcr = false,
                    )
                },
                onFailure = {
                    cameraController.capturePhoto(lens = "back", maxEdge = 1024, flash = false, annotateOcr = false)
                }
            )
        } else {
            cameraController.capturePhoto(lens = "back", maxEdge = 1024, flash = false, annotateOcr = false)
        }
        val photo = photoRes.getOrNull() ?: return null
        val arPose = if (arCoreSlam.isRunning) arCoreSlam.getCurrentPose() else null
        val tracking = arPose != null && arPose.trackingState == "TRACKING"
        val yawDeg = if (tracking) {
            kotlin.math.round(arPose!!.yawDeg * 10.0) / 10.0
        } else {
            sensorController.readHeadingYawDeg()?.let { kotlin.math.round(it * 10.0) / 10.0 }
        }
        val pkfId = if (photo.savedPath.isNotBlank()) {
            if (tracking) {
                slamEngine.recordPhotoKeyframe(
                    path = photo.savedPath,
                    x = arPose!!.x,
                    y = arPose.y,
                    z = arPose.z,
                    yawDeg = arPose.yawDeg,
                    pitchDeg = arPose.pitchDeg,
                    clearanceCenterM = arPose.centerMinM,
                    tag = tag,
                )
            } else {
                slamEngine.recordPhotoKeyframe(
                    path = photo.savedPath,
                    yawDeg = yawDeg ?: 0.0,
                    tag = tag,
                )
            }
        } else null
        val xVal = if (tracking) kotlin.math.round(arPose!!.x * 100.0) / 100.0 else null
        val yVal = if (tracking) kotlin.math.round(arPose!!.y * 100.0) / 100.0 else null
        val pitchVal = if (tracking) kotlin.math.round(arPose!!.pitchDeg * 10.0) / 10.0 else null
        val summary = buildString {
            if (pkfId != null) append("keyframe=#$pkfId ")
            if (xVal != null && yVal != null) {
                append("SLAM=(x=${"%.2f".format(xVal)}m, y=${"%.2f".format(yVal)}m, yaw=${"%.1f".format(yawDeg ?: 0.0)}deg)")
            } else if (yawDeg != null) {
                append("yaw=${"%.1f".format(yawDeg)}deg")
            }
            if (photo.savedPath.isNotBlank()) append(" path=${photo.savedPath}")
        }.trim()
        return InstantSnapshot(
            base64Jpeg = photo.jpegBase64,
            savedPath = photo.savedPath,
            keyframeId = pkfId,
            x = xVal,
            y = yVal,
            yawDeg = yawDeg,
            pitchDeg = pitchVal,
            poseSummary = summary,
        )
    }

    private fun speechOptions(input: Boolean, output: Boolean) = obj(
        "language" to prop("string", "BCP 47 language tag such as ja-JP or en-US. Defaults to device locale."),
        "on_device" to prop("boolean", "Default true. False explicitly allows network speech services."),
    ).apply {
        if (input) {
            put("chat_id", prop("string", "Optional current chat ID to reject a stale request."))
            put("duration_sec", prop("integer", "Maximum duration, 1-600 seconds (one-shot max 60)."))
            put("timeout_ms", prop("integer", "One recognition attempt, 1000-60000 ms, default 20000."))
            put("wake_phrase", prop("string", "Optional required prefix on each utterance. Filtered after recognition."))
            put("engine", prop("string", "STT backend: auto (default, prefers installed tinyasr offline model), tinyasr, or android."))
        }
        if (output) {
            put("rate", prop("number", "Speech rate 0.5-4, default 1."))
            put("pitch", prop("number", "Pitch 0.5-2, default 1."))
            put("voice", prop("string", "Voice name from tts_voices, or system for the voice chosen in Android settings."))
        }
    }

    private fun voiceSessionOptions() = obj(
        "session_id" to prop("string", "Opaque session_id returned when starting voice input."),
        "after_revision" to prop("integer", "Last observed revision for long polling."),
        "wait_ms" to prop("integer", "Wait up to 10000 ms for a change, default 0."),
    )

    val specs: List<ToolSpec> = listOf(
        tool(
            "alert_sound",
            "Play an immediate audible alert sound on Android STREAM_ALARM (works even if silent/vibrate). Use for emergency/tip-over alerts, target-found chimes, or status beeps.",
            obj(
                "kind" to prop("string", "Sound preset: 'tip_over', 'emergency', 'found', or 'beep' (default 'emergency')."),
                "repeat" to prop("integer", "Repeat count (default 2, max 6)."),
                "volume" to prop("integer", "Volume 10..100 (default 90)."),
            ),
        ),
        tool(
            "motor_pwm_init",
            "Generic 4-pin H-bridge GPIO PWM initializer over MicroPython (defines stop() and drv(l, r, wd_ms) with hardware watchdog). No hardcoded robot assumptions.",
            obj(
                "left_fwd" to prop("integer", "GPIO pin for left motor forward."),
                "left_rev" to prop("integer", "GPIO pin for left motor reverse."),
                "right_fwd" to prop("integer", "GPIO pin for right motor forward."),
                "right_rev" to prop("integer", "GPIO pin for right motor reverse."),
                "freq_hz" to prop("integer", "PWM frequency in Hz (default 500)."),
                "watchdog_ms" to prop("integer", "Default watchdog timeout in ms (default 950)."),
            ),
            required = listOf("left_fwd", "left_rev", "right_fwd", "right_rev"),
        ),
        tool(
            "motor_pid_drive",
            "Generic 20Hz closed-loop PID heading drive primitive with real-time sensor safety stops (obstacle clearance, IMU bump, tip-over, pitch warning, silent stall). Use inside JS control scripts (require('robot')) for smooth straight-line cruising and turning.",
            obj(
                "target_yaw_deg" to prop("number", "Desired heading in degrees [0..360)."),
                "duration_ms" to prop("integer", "Max drive duration in ms (default 3000, max 15000)."),
                "distance_m" to prop("number", "Optional target travel distance in meters (default 3.0)."),
                "base_pwm" to prop("number", "Base cruise PWM duty 0.4..0.9 (default 0.70)."),
                "kp" to prop("number", "Proportional gain per degree (default 0.028)."),
                "ki" to prop("number", "Integral trim gain per degree-tick to auto-compensate motor imbalance (default 0.0055)."),
                "kd" to prop("number", "Derivative damping gain (default 0.008)."),
                "initial_trim" to prop("number", "Optional initial L/R trim offset carried over from previous segment (default 0.0)."),
                "stop_on_obstacle_m" to prop("number", "Stop immediately if center clearance < this meters (default 0.48; 0 to disable)."),
                "stop_on_side_m" to prop("number", "Stop immediately if left/right clearance < this meters (default 0.34; 0 to disable)."),
                "stop_on_bump" to prop("boolean", "Stop on 50-100Hz IMU bump detection (default true)."),
                "stop_on_tip" to prop("boolean", "Stop on tip-over or >22 deg pitch warning (default true)."),
                "reverse" to prop("boolean", "Drive in reverse using negative PWM (default false)."),
            ),
            required = listOf("target_yaw_deg"),
        ),
        tool(
            "script_lib_list",
            "List reusable CommonJS modules stored in js_lib/ that can be imported via require('name') inside run_script.",
            obj(),
        ),
        tool(
            "script_lib_read",
            "Read the JS source code of a reusable module in js_lib/ (e.g. 'robot').",
            obj("name" to prop("string", "Module name without .js (e.g. 'robot').")),
            required = listOf("name"),
        ),
        tool(
            "script_lib_save",
            "Create or update a reusable CommonJS module in js_lib/ (0-second iteration, immediately loadable via require('name') inside run_script).",
            obj(
                "name" to prop("string", "Module name without .js (e.g. 'robot')."),
                "code" to prop("string", "JavaScript module source (assign exports to module.exports)."),
            ),
            required = listOf("name", "code"),
        ),
        // --- Built-in Standalone On-Device Wireless ADB (ADB-TLS, zero external apps) ---
        tool(
            "adb_status",
            "Check built-in standalone Wireless ADB status (paired, connected, enabled, ready, discovered_pairing_port).",
            obj(),
        ),
        tool(
            "adb_exec",
            "Execute a standalone on-device ADB-shell (UID 2000) command via built-in Wireless ADB (e.g. input tap, screencap, settings put, pm grant, dumpsys, logcat). Requires Wireless Debugging paired & enabled in me.things Settings. All calls are audit-logged.",
            obj(
                "command" to prop("string", "Shell command to run in ADB shell (sh -c)."),
                "timeout_sec" to prop("integer", "Timeout in seconds (default 15, max 120)."),
            ),
            required = listOf("command"),
        ),
        tool(
            "app_self_update",
            "Check https://methings.org/ (configured update_server_url) for a new me.things APK and optionally download, verify SHA-256, and self-install + auto-relaunch via built-in Wireless ADB (detached pm install -r -d ; am start) at your own safe idle timing without interrupting ongoing tasks. Set check_only=true to only check version info.",
            obj(
                "check_only" to prop("boolean", "If true, only check latest.json without downloading or installing (default false)."),
                "force" to prop("boolean", "If true, download and reinstall even if versionCode is not newer (default false)."),
            ),
        ),
        tool(
            "aicore_status",
            "Check on-device Android AICore (Gemini Nano) availability via ML Kit GenAI Prompt API (AVAILABLE, DOWNLOADABLE, DOWNLOADING, UNAVAILABLE). Set download=true to start downloading Gemini Nano when DOWNLOADABLE.",
            obj(
                "download" to prop("boolean", "If true and status is DOWNLOADABLE, start downloading the on-device Gemini Nano model (default false)."),
            ),
        ),
        tool(
            "device_capabilities_status",
            "Inspect the current ON/OFF status of all Android permissions (accessibility, notifications, camera, location, battery, post_notifications, overlay, install_packages) and me.things Settings features (remote_lan, remote_relay, wireless_adb, aicore, linux_backend).",
            obj(),
        ),
        tool(
            "request_user_action",
            "Show a zero-friction inline 1-tap action badge directly in the chat asking the user to enable a permission or Settings feature without navigating to Settings. Use this whenever a required permission or feature is OFF.",
            obj(
                "target" to prop(
                    "string",
                    "Target capability key: accessibility, notifications, camera, microphone, bluetooth, media_images, location, battery, post_notifications, overlay, install_packages, remote_lan, remote_relay, wireless_adb, aicore, auto_blocker, or easy_setup.",
                ),
                "reason" to prop(
                    "string",
                    "Short user-friendly explanation of why this permission or feature is needed.",
                ),
            ),
            listOf("target"),
        ),
        tool(
            "aicore_prompt",
            "Run fast, offline, zero-cost on-device inference on Android AICore (Gemini Nano) via ML Kit GenAI Prompt API. Supports text-only or multimodal (image_path + text) prompts — ideal for quick photo labeling, scene summaries, and lightweight classification from MCP or run_script.",
            obj(
                "prompt" to prop("string", "Prompt text to send to on-device Gemini Nano."),
                "image_path" to prop("string", "Optional local image file path (e.g. from camera_capture saved_path or slam_query_photos) for multimodal vision inference."),
                "temperature" to prop("number", "Optional sampling temperature [0.0..1.0]."),
                "max_output_tokens" to prop("integer", "Optional max output tokens [16..1024]."),
            ),
            required = listOf("prompt"),
        ),
        // --- UI Customization, Programs, Sessions, CLI, OTA Check & File Sharing ---
        tool(
            "ui_prefs_get",
            "Get current me.things UI customization preferences (theme: dark/light/auto, lang: auto/en/ja, accent: cyan/emerald/violet/amber/rose, font_scale, custom_css).",
            obj(),
        ),
        tool(
            "ui_customize",
            "Customize the me.things app UI live (theme light/dark/auto, language en/ja/auto, accent color, font_scale 0.85..1.3, or custom_css). Changes apply immediately in the WebView.",
            obj(
                "theme" to prop("string", "UI theme: 'dark', 'light', or 'auto' (follow OS)."),
                "lang" to prop("string", "Display language: 'auto', 'en', or 'ja'."),
                "accent" to prop("string", "Accent color: 'cyan', 'emerald', 'violet', 'amber', or 'rose'."),
                "font_scale" to prop("number", "Font size multiplier between 0.85 and 1.3 (default 1.0)."),
                "custom_css" to prop("string", "Optional custom CSS injected into the UI (pass empty string '' to clear)."),
            ),
        ),
        tool(
            "session_list",
            "List all saved chat sessions (id, title, updated_at_ms, message_count) and the active_session_id.",
            obj(),
        ),
        tool(
            "session_read",
            "Read messages from a chat session (defaults to the active session). When referencing a quoted message, pass `session_id` + `around_entry_id` + a small `radius` to fetch only the surrounding window instead of dumping the whole chat.",
            obj(
                "session_id" to prop("string", "Optional session id from quote header or session_list; omit for active session."),
                "around_entry_id" to prop("integer", "Optional entry ID to center the window around (for quoted context lookup)."),
                "radius" to prop("integer", "Messages before and after `around_entry_id` to include (0..8, default 3)."),
                "limit" to prop("integer", "Max recent entries to return when `around_entry_id` is omitted (1..100, default 30)."),
                "max_chars_per_entry" to prop("integer", "Max characters returned per message (200..4000, default 1200)."),
                "include_tools" to prop("boolean", "Include TOOL entries when using `around_entry_id` (default false)."),
            ),
        ),
        tool(
            "session_create",
            "Create a new chat session.",
            obj(
                "title" to prop("string", "Optional title for the new session."),
                "switch_to" to prop("boolean", "If true, switch the UI to the new session (default false)."),
            ),
        ),
        tool(
            "session_rename",
            "Rename a chat session by id.",
            obj(
                "session_id" to prop("string", "Session id from session_list."),
                "title" to prop("string", "New session title."),
            ),
            listOf("session_id", "title"),
        ),
        tool(
            "session_delete",
            "Delete a saved chat session by id.",
            obj("session_id" to prop("string", "Session id from session_list.")),
            listOf("session_id"),
        ),
        tool(
            "cli_status",
            "Inspect external CLI harnesses (backend, installed_clis, authenticated_clis, versions, selected_cli, selected_models, available_agy_models, cli_updates, health_results).",
            obj(),
        ),
        tool(
            "cli_manage",
            "Manage external CLI harnesses: check for updates, run a health check, or select the active CLI/model.",
            obj(
                "action" to prop("string", "Action: 'check_updates', 'select', or 'health'."),
                "cli" to prop("string", "Optional CLI id: 'agy', 'claude', or 'codex'."),
                "model" to prop("string", "Optional model id when action='select'."),
            ),
            listOf("action"),
        ),
        tool(
            "app_update_check",
            "Check methings.org for a newer me.things app release without installing it (returns current_version, latest_version, has_update, size_bytes, notes).",
            obj(),
        ),
        tool(
            "chat_send_file",
            "Share a generated file in chat. Source and text files (including Arduino .ino) open in a read-only preview. Use the original filename and extension.",
            obj(
                "filename" to prop("string", "Filename with extension, e.g. 'sensor_report.csv' or 'summary.md'."),
                "content_text" to prop("string", "UTF-8 text file content (use either content_text or content_base64)."),
                "content_base64" to prop("string", "Base64-encoded binary file content."),
                "mime_type" to prop("string", "Optional MIME type (auto-detected from extension if omitted)."),
                "caption" to prop("string", "Optional short description shown on the file card."),
            ),
            listOf("filename"),
        ),
        tool(
            "show_settings_card",
            "Embed an interactive Settings card component directly inline inside the chat so the user can view or operate it without leaving chat. Cards: 'appearance' (theme/accent/language), 'voice' (speech input/output: language, engine, offline models, voice), 'remote' (E2EE relay & LAN), 'peers' (me.me paired devices & QR pairing), 'adb' (Wireless ADB), 'cli' (Termux/AVF & CLI harnesses), 'github' (GitHub CLI gh install/login & issue repo), 'aicore' (Gemini Nano), 'permissions' (Android permissions), 'ota' (App OTA update).",
            obj(
                "card" to prop("string", "Card id: 'appearance', 'voice', 'remote', 'peers', 'adb', 'cli', 'github', 'aicore', 'permissions', or 'ota'."),
                "reason" to prop("string", "Optional short note shown above the inline card."),
            ),
            listOf("card"),
        ),
        tool(
            "github_issue_footer",
            "Generate the safe public markdown footer (methings-origin + optional HMAC-signed mt1 notification token) to append to a GitHub Issue body before running `gh issue create`. Never contains relay SIDs, E2EE keys, or access tokens.",
            obj(
                "session_id" to prop("string", "Optional chat session_id to route updates back to (defaults to current active session)."),
                "sign_notify" to prop("boolean", "Request a signed mt1 push-wakeup token from the relay if available (default true)."),
            ),
        ),
        tool(
            "github_issue_track",
            "Register a GitHub Issue for hybrid tracking (offline-safe ETag polling on startup/3h + online signal-only push wakeup). New comments or state changes arrive as read-only notification cards in the originating chat session.",
            obj(
                "repo" to prop("string", "Repository 'owner/repo' (defaults to configured default_repo, e.g. 'espresso3389/methings')."),
                "number" to prop("integer", "Issue number (e.g. 42)."),
                "title" to prop("string", "Optional issue title."),
                "url" to prop("string", "Optional issue HTML URL."),
                "session_id" to prop("string", "Optional originating chat session_id (defaults to current active session)."),
                "newly_created" to prop("boolean", "True when tracking a brand-new issue you just filed so the very first comment alerts immediately (default true)."),
            ),
            listOf("number"),
        ),
        tool(
            "github_issue_untrack",
            "Stop tracking a GitHub Issue for updates.",
            obj(
                "repo" to prop("string", "Repository 'owner/repo' (defaults to configured default_repo)."),
                "number" to prop("integer", "Issue number."),
            ),
            listOf("number"),
        ),
        tool(
            "github_issue_list",
            "List all currently tracked GitHub Issues on this device.",
            obj(),
        ),
        tool(
            "github_issue_check",
            "Immediately check tracked GitHub Issues (or a specific repo/number) for new comments or state changes using conditional ETag requests.",
            obj(
                "repo" to prop("string", "Optional 'owner/repo' filter."),
                "number" to prop("integer", "Optional issue number filter."),
            ),
        ),
        tool(
            "storage_health",
            "Inspect Android and Linux (AVF/Termux) free disk space, categorized caches/logs (safe vs selective deep cleanup), protected data sizes, and 5-minute Linux process disk write rates (/proc/<pid>/io) to detect runaway logging or flash wear.",
            obj(
                "max_age_days" to prop("integer", "Age threshold in days for deep cleanup categories such as old CLI logs and old shared files (default 14)."),
            ),
        ),
        tool(
            "storage_clean",
            "Reclaim storage safely without deleting protected user data (active sessions, ~/apps source code, credentials, Brain memory, ~/workspace). Use mode='safe' for zero-risk caches and tail-truncating oversized logs, or mode='selected' with explicit allowlisted category IDs.",
            obj(
                "mode" to prop("string", "'safe' (default: safe caches + log rotation only) or 'selected' (clean specific allowlisted category IDs)."),
                "categories" to prop("array", "When mode='selected', list of category IDs from storage_health (e.g. 'android_ota_apks', 'android_temp_caches', 'android_shared_files_old', 'linux_runner_logs', 'linux_app_logs', 'linux_pkg_caches', 'linux_cli_logs', 'linux_orphan_sessions')."),
                "max_age_days" to prop("integer", "Age threshold in days for deep cleanup categories (default 14)."),
                "run_fstrim" to prop("boolean", "Attempt best-effort fstrim after freeing Linux space (default true)."),
            ),
        ),
        // --- Interactive Fullscreen HTML Apps (Robot Face, Dashboards, Demos) ---
        tool(
            "ui_app_create",
            "Create or update an interactive HTML/CSS/JS app (e.g. animated robot face, live sensor dashboard, controller UI) and display it exclusively on one active host (the phone's fullscreen WebView by default, or the PC remote browser when claimed there, preventing hardware contention on USB-Serial/BLE/audio). The HTML automatically receives `window.methings`: `await methings.tool(name, args)` calls any MCP tool, `await methings.state()` reads `/ui/state`, `await methings.chat(prompt)` sends a chat prompt, and `methings.close()` exits the app. To reach HTTP servers running inside Linux VM / Termux, `/proxy/<port>/...` works seamlessly from both phone and remote browsers.",
            obj(
                "id" to prop("string", "Short alphanumeric app id (e.g. 'robot_face', 'sensor_dash')."),
                "title" to prop("string", "Display title of the app."),
                "html" to prop("string", "Complete self-contained HTML document (HTML + CSS + JS)."),
                "show" to prop("boolean", "Immediately display the app fullscreen after saving (default true)."),
                "fullscreen" to prop("boolean", "Display maximized fullscreen (default true)."),
            ),
            listOf("id", "html"),
        ),
        tool(
            "app_pkg_save",
            "Create or update a managed me.things App Package (schema: methings-app/v1) under ~/apps/<id>/ with canonical methings.app.json. Supports kind='web' (default, HTML UI + optional managed backend with automatic port allocation 34000-34099) and kind='android' (native Android app project/APK with package_name, apk_path, entry_source, repo_url). For kind='web', the backend receives PORT in env and the HTML UI receives window.methings.app = { id, title, port, apiBase }. For kind='android', registering makes the app appear alongside HTML apps in chat and Apps & Scripts Hub with 1-tap launch/install, source viewing, and clean secret-free .mtapp.zip / .apk sharing.",
            obj(
                "id" to prop("string", "Package id (lowercase alphanumeric/underscore/hyphen, e.g. 'insta360_link' or 'my_counter')."),
                "kind" to prop("string", "Package kind: 'web' (default) or 'android'."),
                "title" to prop("string", "Display title."),
                "version" to prop("string", "Semver version (default '1.0.0')."),
                "description" to prop("string", "Short description of the app."),
                "package_name" to prop("string", "Android applicationId / package name for kind='android' (e.g. 'jp.espresso3389.mycounter')."),
                "apk_path" to prop("string", "Relative path to built APK inside ~/apps/<id>/ for kind='android' (e.g. 'dist/app-debug.apk')."),
                "entry_source" to prop("string", "Relative path to primary source file inside ~/apps/<id>/ for kind='android' (e.g. 'app/src/main/java/.../MainActivity.kt')."),
                "repo_url" to prop("string", "Optional Git repository URL for kind='android'."),
                "android" to JSONObject().apply {
                    put("type", "object")
                    put("description", "Optional Android metadata object: { package_name, apk_path, entry_source, repo_url }.")
                },
                "ui_entry" to prop("string", "Relative UI HTML path inside ~/apps/<id>/ for kind='web' (default 'ui/index.html')."),
                "ui_html" to prop("string", "Optional HTML content to write to ui_entry (kind='web')."),
                "backend" to JSONObject().apply {
                    put("type", "object")
                    put("description", "Optional managed backend config for kind='web': { entry: 'server.py', command: ['python3','server.py'], health: '/status', env: {} }. Port is auto-allocated in 34000-34099.")
                },
                "requirements" to JSONObject().apply {
                    put("type", "object")
                    put("description", "Optional dependencies/permissions: { permissions: ['usb'], pip: ['pillow'], apt: [] }.")
                },
                "files" to JSONObject().apply {
                    put("type", "object")
                    put("description", "Optional map of relative paths to UTF-8 text file contents to write inside ~/apps/<id>/.")
                },
                "start" to prop("boolean", "Start the managed backend immediately after saving (default true when backend is configured)."),
                "show" to prop("boolean", "Display the web app UI after saving (default true for kind='web')."),
                "emit_card" to prop("boolean", "Emit an inline app card in chat (default true)."),
                "fullscreen" to prop("boolean", "Display maximized fullscreen (default true, kind='web')."),
            ),
            listOf("id"),
        ),
        tool(
            "app_pkg_list",
            "List all managed me.things App Packages (~/apps/*/methings.app.json, both kind='web' and kind='android') and standalone HTML apps, including assigned ports, live backend running status, APK availability, and Android installed status.",
            obj(),
        ),
        tool(
            "app_pkg_control",
            "Manage a packaged app's lifecycle: start or stop its backend server, read recent backend logs, or delete the package.",
            obj(
                "id" to prop("string", "Package id."),
                "action" to prop("string", "One of: 'start', 'stop', 'logs', 'delete'."),
                "lines" to prop("integer", "Number of log lines when action='logs' (default 80)."),
            ),
            listOf("id", "action"),
        ),
        tool(
            "ui_app_show",
            "Display a previously saved HTML app fullscreen inside me.things.",
            obj(
                "id" to prop("string", "Saved app id."),
                "fullscreen" to prop("boolean", "Display maximized fullscreen (default true)."),
            ),
            listOf("id"),
        ),
        tool(
            "ui_app_hide",
            "Close the currently displayed fullscreen HTML app overlay and return to chat.",
            obj(),
        ),
        tool(
            "ui_app_list",
            "List all saved interactive HTML apps and check which app (if any) is currently displayed.",
            obj(),
        ),
        tool(
            "ui_app_delete",
            "Delete a saved interactive HTML app by id.",
            obj(
                "id" to prop("string", "App id to delete."),
            ),
            listOf("id"),
        ),
        // --- Device State, Media/Volume Control & Quiet Notifications ---
        tool(
            "device_state",
            "Get live Android device state: screen ON/OFF, lock status, foreground app package, active media sessions (playing app, track title, artist, playback state), audio volumes, ringer mode, and screen brightness.",
            obj(),
        ),
        tool(
            "device_volume_set",
            "Set Android audio volume (0-100%) for a stream (music, ring, alarm, or notification).",
            obj(
                "stream" to prop("string", "Audio stream: 'music' (default), 'ring', 'alarm', or 'notification'."),
                "percent" to prop("integer", "Target volume percentage (0-100)."),
            ),
            listOf("percent"),
        ),
        tool(
            "device_ringer_set",
            "Set Android ringer mode ('normal', 'vibrate', or 'silent').",
            obj(
                "mode" to prop("string", "Ringer mode: 'normal', 'vibrate', or 'silent'."),
            ),
            listOf("mode"),
        ),
        tool(
            "media_control",
            "Control active media playback (e.g. YouTube, Spotify, music player): play, pause, toggle, next, previous, or stop.",
            obj(
                "action" to prop("string", "Action: 'play', 'pause', 'toggle', 'next', 'previous', or 'stop'."),
                "package" to prop("string", "Optional package filter (e.g. 'youtube', 'spotify')."),
            ),
            listOf("action"),
        ),
        tool(
            "notify_user",
            "Send a quiet (or alert) Android notification to the user's status bar without speaking aloud via TTS.",
            obj(
                "title" to prop("string", "Notification title."),
                "body" to prop("string", "Notification body text."),
                "silent" to prop("boolean", "If true (default), posts silently without sound/vibration."),
            ),
            listOf("body"),
        ),
        // --- Microphone Recording ---
        tool(
            "audio_record",
            "Record a short audio clip (1-30 seconds, M4A/AAC) from the device microphone with a visible recording indicator notification. Delivers the audio directly via MCP audio content block and local download_url.",
            obj(
                "duration_sec" to prop("integer", "Recording duration in seconds (1-30, default 5)."),
            ),
        ),
        // --- Clipboard & Recent Media ---
        tool(
            "clipboard_get",
            "Read the current text from the Android clipboard.",
            obj(),
        ),
        tool(
            "clipboard_set",
            "Write text to the Android clipboard.",
            obj(
                "text" to prop("string", "Text to copy to clipboard."),
                "label" to prop("string", "Optional clipboard label."),
            ),
            listOf("text"),
        ),
        tool(
            "media_recent_list",
            "List recent photos or screenshots from the Android gallery (MediaStore).",
            obj(
                "limit" to prop("integer", "Number of items to return (1-50, default 10)."),
                "kind" to prop("string", "Filter: 'all' (default), 'screenshots', or 'photos'."),
            ),
        ),
        tool(
            "media_recent_get",
            "Retrieve a recent photo or screenshot by MediaStore id or list index (0 = most recent) and return it directly as an MCP image content block.",
            obj(
                "id" to prop("integer", "Optional MediaStore image id from media_recent_list."),
                "index" to prop("integer", "0-based index when id is omitted (0 = most recent, default 0)."),
                "kind" to prop("string", "Filter when using index: 'all' (default), 'screenshots', or 'photos'."),
            ),
        ),
        // --- Bluetooth Low Energy (BLE) ---
        tool(
            "ble_scan",
            "Scan for nearby Bluetooth Low Energy (BLE) devices and return addresses, names, RSSI, service UUIDs, and manufacturer data.",
            obj(
                "duration_sec" to prop("integer", "Scan duration in seconds (1-15, default 5)."),
                "name_filter" to prop("string", "Optional case-insensitive substring filter on device name or MAC address."),
            ),
        ),
        tool(
            "ble_connect",
            "Connect to a BLE GATT device by MAC address and discover its services.",
            obj(
                "address" to prop("string", "BLE device MAC address (e.g. 'AA:BB:CC:DD:EE:FF')."),
            ),
            listOf("address"),
        ),
        tool(
            "ble_services",
            "List discovered GATT services and characteristics (with READ/WRITE/NOTIFY properties) for a connected BLE device.",
            obj(
                "address" to prop("string", "Connected BLE device MAC address."),
            ),
            listOf("address"),
        ),
        tool(
            "ble_read",
            "Read a GATT characteristic value from a connected BLE device (returns hex, base64, and utf8).",
            obj(
                "address" to prop("string", "Connected BLE device MAC address."),
                "service_uuid" to prop("string", "GATT service UUID."),
                "characteristic_uuid" to prop("string", "GATT characteristic UUID."),
            ),
            listOf("address", "service_uuid", "characteristic_uuid"),
        ),
        tool(
            "ble_write",
            "Write hex or UTF-8 bytes to a GATT characteristic on a connected BLE device.",
            obj(
                "address" to prop("string", "Connected BLE device MAC address."),
                "service_uuid" to prop("string", "GATT service UUID."),
                "characteristic_uuid" to prop("string", "GATT characteristic UUID."),
                "hex" to prop("string", "Hex string to write (e.g. '570100'). Provide either hex or utf8."),
                "utf8" to prop("string", "UTF-8 string to write. Provide either hex or utf8."),
                "with_response" to prop("boolean", "Use WRITE_TYPE_DEFAULT (true, default) or WRITE_TYPE_NO_RESPONSE (false)."),
            ),
            listOf("address", "service_uuid", "characteristic_uuid"),
        ),
        tool(
            "ble_disconnect",
            "Disconnect and close a BLE GATT connection.",
            obj(
                "address" to prop("string", "BLE device MAC address."),
            ),
            listOf("address"),
        ),
        // --- Event-Driven Trigger Engine ---
        tool(
            "trigger_list",
            "List all persistent automation triggers (time, notification, battery_low, power_connected, power_disconnected, wifi_connected, wifi_disconnected, usb_attached, usb_detached).",
            obj(),
        ),
        tool(
            "trigger_add",
            "Create a persistent trigger that sends a prompt to the agent or shows a notification, at a time (schedule, reminder, timer) or when a device event occurs. With event='time' you can wake yourself up later: the prompt comes back to this chat, also when the app was closed or the phone restarted in between.",
            obj(
                "name" to prop("string", "Short descriptive name for the trigger."),
                "event" to prop("string", "Event type: 'time', 'notification', 'battery_low', 'power_connected', 'power_disconnected', 'wifi_connected', 'wifi_disconnected', 'usb_attached', or 'usb_detached'."),
                "at" to prop("string", "For 'time': local time 'HH:MM' (the next one) or '2026-01-31T15:05'."),
                "in_minutes" to prop("integer", "For 'time': minutes from now, instead of 'at'."),
                "days" to prop("string", "For 'time': repeat at 'at' (HH:MM) on 'daily', 'weekdays', 'weekends' or 'mon,wed,fri'."),
                "every_minutes" to prop("integer", "For 'time': repeat at this interval (15 or more), from 'at', 'in_minutes' or now. Without 'days' and 'every_minutes' it fires once and is then removed."),
                "package_contains" to prop("string", "For 'notification': optional substring match on package name."),
                "text_contains" to prop("string", "For 'notification': optional substring match on title/text."),
                "threshold_pct" to prop("integer", "For 'battery_low': battery percentage threshold (1-99, default 20)."),
                "action_type" to prop("string", "Action on fire: 'prompt' (default, sends chat prompt to agent) or 'notify' (silent notification)."),
                "action_payload" to prop("string", "Prompt text (supports {event}, {package}, {title}, {text}, {battery_pct}) or notification text."),
                "cooldown_sec" to prop("integer", "Minimum seconds between firings (default 60)."),
            ),
            listOf("event", "action_payload"),
        ),
        tool(
            "trigger_remove",
            "Delete an event-driven trigger by id.",
            obj(
                "id" to prop("string", "Trigger id from trigger_list."),
            ),
            listOf("id"),
        ),
        tool(
            "trigger_toggle",
            "Enable or disable an event-driven trigger by id.",
            obj(
                "id" to prop("string", "Trigger id from trigger_list."),
                "enabled" to prop("boolean", "true to enable, false to pause."),
            ),
            listOf("id", "enabled"),
        ),
        // --- USB Serial (M5Stack / ESP32 / Arduino / Generic) ---
        tool(
            "serial_list",
            "List connected USB devices, their USB configurations (including CDC-ECM/NCM/RNDIS detection), and detected USB-Serial drivers (CP210x, CH34x/CH9102, FTDI, ESP32 CDC-ACM).",
            obj(),
        ),
        tool(
            "usb_set_configuration",
            "Switch the active USB configuration of a multi-configuration USB device (e.g. from Config 1 RNDIS to Config 2 CDC-ECM) via Android UsbDeviceConnection.setConfiguration, then release the connection so kernel drivers (such as cdc_ether) can bind and report before/after network interfaces.",
            obj(
                "device_id" to prop("integer", "Optional USB device_id from serial_list. Omit to auto-select the first multi-configuration USB device."),
                "config_id" to prop("integer", "Optional USB bConfigurationValue (e.g. 2). Omit with prefer_cdc_ecm=true to auto-select the CDC-ECM/NCM configuration."),
                "prefer_cdc_ecm" to prop("boolean", "Auto-select a CDC-ECM or CDC-NCM configuration when config_id is omitted (default true)."),
                "wait_after_ms" to prop("integer", "Milliseconds to wait for kernel network interface binding after switching (default 1500, max 5000)."),
            ),
        ),
        tool(
            "usb_ecm_start",
            "Start a rootless userspace USB Ethernet (CDC-ECM) bridge using Android VpnService (subnet-only TUN route; never hijacks 0.0.0.0/0 so Wi-Fi/internet stays intact). Automatically claims CDC-ECM, negotiates IPv4 via DHCPv4 (or static IP), and bridges Ethernet L2/ARP/IPv4 so Chrome, WebView, Termux, AVF, and HTTP/UDP/QUIC/WebTransport can reach the USB device directly.",
            obj(
                "device_id" to prop("integer", "Optional USB device_id from serial_list. Omit to auto-select the first CDC-ECM device."),
                "static_ip" to prop("string", "Optional static local IPv4 (e.g. '192.168.7.2'). Omit to negotiate via DHCPv4 automatically."),
                "prefix_len" to prop("integer", "Optional IPv4 subnet prefix length (default 24 when using static_ip or fallback)."),
                "gateway_ip" to prop("string", "Optional peer/gateway IPv4 (e.g. '192.168.7.1')."),
                "dhcp_timeout_ms" to prop("integer", "DHCPv4 handshake timeout in ms (default 4500, range 1000-12000)."),
                "mtu" to prop("integer", "TUN MTU in bytes (default 1500, range 576-1500)."),
            ),
        ),
        tool(
            "usb_ecm_stop",
            "Stop the userspace USB Ethernet (CDC-ECM) VpnService bridge and release the USB device.",
            obj(),
        ),
        tool(
            "usb_ecm_status",
            "Get the live status, negotiated IPv4/subnet/MAC, and packet counters of the userspace USB Ethernet (CDC-ECM) bridge.",
            obj(),
        ),
        tool(
            "usb_rp2_flash_uf2",
            "Flash a .uf2 firmware image directly to a Raspberry Pi RP2040 or RP2350 board in BOOTSEL mode (0x2e8a:0x0003 / 0x2e8a:0x000f) over the PICOBOOT USB vendor interface, bypassing Android vold mass-storage mount issues. Requests Android USB permission if needed.",
            obj(
                "device_id" to prop("integer", "Optional USB device_id from serial_list. Omit to auto-select the first connected RP2040/RP2350 BOOTSEL device."),
                "uf2_path" to prop("string", "Path to a .uf2 file readable by Android (e.g. '/sdcard/Download/RPI_PICO.uf2', '/files/<storedName>', or 'shared_files/<storedName>')."),
                "uf2_base64" to prop("string", "Base64-encoded .uf2 file contents (alternative to uf2_path)."),
                "verify" to prop("boolean", "Read back flashed bytes via PICOBOOT READ and verify byte-for-byte (default true)."),
                "reboot" to prop("boolean", "Reboot the board into the newly flashed firmware after writing (default true)."),
                "reboot_delay_ms" to prop("integer", "Delay before reboot in milliseconds (default 500, range 50-10000)."),
                "exclusive_mode" to prop("integer", "PICOBOOT exclusive mode: 2 = exclusive + eject MSC (default), 1 = exclusive lock."),
            ),
        ),
        tool(
            "usb_rp2_reboot",
            "Reboot a Raspberry Pi RP2040 or RP2350 board out of BOOTSEL mode over PICOBOOT without flashing.",
            obj(
                "device_id" to prop("integer", "Optional USB device_id from serial_list. Omit to auto-select the first connected RP2040/RP2350 BOOTSEL device."),
                "delay_ms" to prop("integer", "Delay before reboot in milliseconds (default 500, range 50-10000)."),
            ),
        ),
        tool(
            "serial_open",
            "Open a USB-Serial connection to a connected microcontroller (e.g. M5Stack, ESP32, Arduino). Requests Android USB permission if needed.",
            obj(
                "device_id" to prop("integer", "Optional USB device_id from serial_list. Omit to auto-select the first serial device."),
                "baud_rate" to prop("integer", "Baud rate (default 115200)."),
                "dtr" to prop("boolean", "Initial DTR state (default false so ESP32 does not reset)."),
                "rts" to prop("boolean", "Initial RTS state (default false)."),
            ),
        ),
        tool(
            "serial_write",
            "Write raw data or commands to the open USB-Serial port.",
            obj(
                "data" to prop("string", "Data to send."),
                "encoding" to prop("string", "utf8 (default), hex, or base64."),
                "append_newline" to prop("boolean", "Append \\r\\n when encoding is utf8 (default false)."),
            ),
            required = listOf("data"),
        ),
        tool(
            "serial_read",
            "Read buffered or incoming bytes from the open USB-Serial port.",
            obj(
                "timeout_ms" to prop("integer", "Max time to wait in milliseconds (default 1000)."),
                "until" to prop("string", "Optional UTF-8 delimiter string to stop reading at."),
                "max_bytes" to prop("integer", "Max bytes to read (default 16384)."),
            ),
        ),
        tool(
            "serial_set_signals",
            "Set DTR and/or RTS modem control lines on the open USB-Serial port.",
            obj(
                "dtr" to prop("boolean", "DTR line state."),
                "rts" to prop("boolean", "RTS line state."),
            ),
        ),
        tool(
            "serial_reset",
            "Reset an ESP32 / M5Stack board using the standard DTR/RTS auto-reset sequence.",
            obj(
                "mode" to prop("string", "normal (default) or bootloader."),
            ),
        ),
        tool(
            "serial_close",
            "Close the active USB-Serial connection.",
            obj(),
        ),
        tool(
            "usb_serial_bridge_start",
            "Start a local loopback RFC2217 TCP-to-USB-Serial bridge (rfc2217://127.0.0.1:33396) with full DTR/RTS bootloader reset and dynamic baud rate control, so esptool.py, arduino-cli, and mpremote inside Termux Ubuntu can flash/access the attached M5Stack/ESP32 directly.",
            obj(
                "device_id" to prop("integer", "Optional USB deviceId from usb_list_devices (defaults to first serial device)."),
                "baud_rate" to prop("integer", "Initial baud rate (default 115200)."),
            ),
        ),
        tool(
            "usb_serial_bridge_stop",
            "Stop the local RFC2217 TCP-to-USB-Serial bridge.",
            obj(),
        ),

        // --- MicroPython Raw REPL (M5Stack UIFlow2 / MicroPython) ---
        tool(
            "mpy_exec",
            "Execute Python code directly on a connected MicroPython / UIFlow2 board (e.g. M5Stack) via Raw REPL and return stdout/stderr.",
            obj(
                "code" to prop("string", "MicroPython code to execute."),
                "timeout_ms" to prop("integer", "Execution timeout in ms (default 10000)."),
            ),
            required = listOf("code"),
        ),
        tool(
            "mpy_put_file",
            "Write a file to the connected MicroPython board's flash filesystem (e.g. main.py or a helper module).",
            obj(
                "path" to prop("string", "Destination path on the board (e.g. main.py)."),
                "content" to prop("string", "UTF-8 file content."),
            ),
            required = listOf("path", "content"),
        ),
        tool(
            "mpy_get_file",
            "Read a UTF-8 file from the connected MicroPython board's flash filesystem.",
            obj(
                "path" to prop("string", "File path on the board."),
            ),
            required = listOf("path"),
        ),
        tool(
            "mpy_list_files",
            "List files in a directory on the connected MicroPython board.",
            obj(
                "dir" to prop("string", "Directory path (default '.')."),
            ),
        ),
        tool(
            "mpy_soft_reset",
            "Soft-reboot the connected MicroPython board (Ctrl-D in friendly REPL) and return its boot banner.",
            obj(),
        ),

        // --- Android OS Possession (Accessibility + Notifications) ---
        tool(
            "screen_tree",
            "Read the current Android screen's interactive UI elements (indices, labels, bounds, clickable/editable flags). Supports compact output, filtering, container collapsing, password redaction, and UI stability waiting.",
            obj(
                "max_nodes" to prop("integer", "Maximum UI nodes to return (default 120, range 10..300)."),
                "query" to prop("string", "Optional case-insensitive filter matching text, contentDesc, hint, or viewId."),
                "actionable_only" to prop("boolean", "Return only clickable, editable, or scrollable elements (default false)."),
                "text_only" to prop("boolean", "Return only labeled text elements in a minimal format (default false)."),
                "collapse_containers" to prop("boolean", "Collapse unlabeled wrapper containers around labeled descendants to save tokens (default true)."),
                "compact" to prop("boolean", "Compact text output (default true). Set false for structured JSON."),
                "wait_ms" to prop("integer", "Wait up to this many ms for UI content or query match to appear (default 0, max 10000)."),
                "wait_for_stable_ms" to prop("integer", "Wait until the UI tree stops changing for this many ms (default 0, max 3000)."),
            ),
        ),
        tool(
            "screen_capture",
            "Capture a screenshot of the current Android screen and return it as a vision image.",
            obj(
                "max_edge" to prop("integer", "Max image edge in pixels (default 1080)."),
                "jpeg_quality" to prop("integer", "JPEG quality 30..95 (default 75)."),
            ),
        ),
        tool(
            "ui_tap",
            "Tap a UI element by index from the latest screen_tree, by target text/desc/viewId, or by explicit (x, y) screen coordinates.",
            obj(
                "index" to prop("integer", "Element index from the last screen_tree call."),
                "target" to prop("string", "Direct text, contentDesc, hint, or viewId to find and tap."),
                "x" to prop("number", "X coordinate in pixels."),
                "y" to prop("number", "Y coordinate in pixels."),
                "long_press" to prop("boolean", "Hold for 600ms instead of a short tap (default false)."),
                "duration_ms" to prop("integer", "Custom press duration in ms (50..2000). Overrides long_press."),
                "allow_clickable_parent" to prop("boolean", "When tapping by index or target, tap the enclosing clickable parent if the matched node itself is not clickable (default true)."),
                "wait_ms" to prop("integer", "Wait up to this many ms for target to appear (default 0, max 10000)."),
                "wait_for_stable_ms" to prop("integer", "Wait until the UI tree is stable for this many ms before tapping target (default 0, max 3000)."),
            ),
        ),
        tool(
            "ui_swipe",
            "Swipe from (x1, y1) to (x2, y2) on the Android screen.",
            obj(
                "x1" to prop("number", "Start X"),
                "y1" to prop("number", "Start Y"),
                "x2" to prop("number", "End X"),
                "y2" to prop("number", "End Y"),
                "duration_ms" to prop("integer", "Swipe duration in ms (default 300)."),
            ),
            required = listOf("x1", "y1", "x2", "y2"),
        ),
        tool(
            "ui_gesture",
            "Perform an advanced touch gesture: continuous drag with optional hold_ms, multi-point path, or two-finger pinch/zoom.",
            obj(
                "mode" to prop("string", "Gesture mode: 'drag', 'path' (default), or 'pinch'."),
                "points" to prop("array", "Array of [x, y] coordinate pairs (at least 2 points)."),
                "second_points" to prop("array", "Second finger [x, y] path required when mode='pinch'."),
                "hold_ms" to prop("integer", "Initial hold duration in ms for mode='drag' (0..2000, default 0)."),
                "duration_ms" to prop("integer", "Gesture movement duration in ms (50..5000, default 400)."),
            ),
            required = listOf("points"),
        ),
        tool(
            "ui_scroll",
            "Scroll the current screen in a direction (down, up, left, right).",
            obj(
                "direction" to prop("string", "Scroll direction: down (default), up, left, or right."),
            ),
        ),
        tool(
            "ui_batch",
            "Execute 1 to 8 UI steps in a single round-trip to minimize token cost and latency. Supports sequential actions (stop on first failure) or parallel read-only queries, with optional per-step delay_ms, wait_for text, and final screen_tree snapshot. Nesting and ui_unlock are disallowed.",
            obj(
                "mode" to prop("string", "Execution mode: 'sequence' (default) or 'parallel' (read-only steps like 'tree')."),
                "steps" to prop("array", "List of 1..8 step objects. Each step has 'action' (tap, type, swipe, scroll, gesture, global_action, open_app, wait, tree) plus that action's parameters, optional 'delay_ms' (0..3000), and optional 'wait_for' text."),
                "return_tree" to prop("boolean", "Include the final compact screen_tree after all steps complete (default true)."),
            ),
            required = listOf("steps"),
        ),
        tool(
            "ui_unlock",
            "Zero-argument local screen unlock using credentials encrypted strictly inside Android Keystore. Requires explicit user opt-in in Settings -> UI Control & Safety.",
            obj(),
        ),
        tool(
            "open_url",
            "Open a URL or Android deep link. For http(s) URLs, defaults to an in-task Chrome Custom Tab (custom_tab=true) so Chrome login sessions/passkeys work seamlessly and calling app_bring_to_front automatically closes the tab with no leftover browser tabs. Set custom_tab=false for external browser launch; non-http(s) deep links always launch externally.",
            obj(
                "url" to prop("string", "URL or URI to open (e.g. https://github.com/login/device)."),
                "custom_tab" to prop("boolean", "Use in-task Chrome Custom Tabs for http(s) URLs (default true). Set false to launch external browser."),
                "mode" to prop("string", "Optional alias for custom_tab: 'custom_tab' or 'external'."),
            ),
            required = listOf("url"),
        ),
        tool(
            "browser_device_auth",
            "Non-blocking OAuth 2.0 Device Flow helper for CLI sign-ins (e.g. cf, gh, aws sso, codex, tailscale). Copies the one-time code to clipboard, opens the verification URL in an in-task Chrome Custom Tab, and runs a background Accessibility watcher that auto-pastes the code once the verification input appears (waiting cleanly through sign-in screens; never touches URL bars/passwords and never auto-clicks final Allow/Authorize consent buttons). Returns immediately so agent turns never block while waiting for approval.",
            obj(
                "action" to prop("string", "Action: 'start' (default), 'status' (check autofill progress), or 'cancel' (stop active watcher)."),
                "url" to prop("string", "Verification URL (e.g. https://dash.cloudflare.com/oauth2/device/verify). Optional when cli_output is supplied."),
                "code" to prop("string", "One-time device verification code. Optional when cli_output is supplied."),
                "cli_output" to prop("string", "Optional raw stdout/stderr from a CLI login command; automatically parses the verification URL and one-time code."),
                "label" to prop("string", "Optional human-readable label (e.g. 'Cloudflare CLI', 'GitHub CLI')."),
                "custom_tab" to prop("boolean", "Use in-task Chrome Custom Tabs (default true)."),
                "auto_fill" to prop("boolean", "Auto-paste the one-time code via Accessibility when the verification input appears (default true)."),
                "timeout_sec" to prop("integer", "Maximum seconds to watch for the device code input (default 90, range 10..300)."),
            ),
        ),
        tool(
            "app_bring_to_front",
            "Bring me.things back to the foreground and automatically close any in-task Chrome Custom Tab (ideal right after background OAuth / GitHub Device Flow login completes). Uses BAL-exempt CLEAR_TOP|SINGLE_TOP intent when overlay/accessibility is granted, Wireless ADB fallback if connected, or a 1-tap heads-up return notification.",
            obj(
                "reason" to prop("string", "Optional short message shown if falling back to a heads-up notification (e.g. 'GitHub login completed')."),
                "notify_fallback" to prop("boolean", "Post a high-priority 1-tap return notification if BAL prevents direct focus return (default true)."),
            ),
        ),
        tool(
            "camera_list",
            "List available Android cameras (back, front, external), flash availability, and max resolutions.",
            obj(),
        ),
        tool(
            "camera_capture",
            "Take a photo with the Android camera, run fast on-device ML Kit OCR on the full-resolution frame, and return the vision image plus: ocr_texts (text, cx, cy, w, h, zone), motion_score (0.0..1.0 visual change vs previous capture; <0.035 after a move means stuck/blocked!), continuous IMU heading yaw_deg (0..360) & yaw_delta_deg (-180..+180 vs previous capture), and visual place recognition revisit_similarity (0.0..1.0 NCC vs earlier keyframes; >=0.78 means you've already seen this view/dead-end before!) + matched_keyframe_id.",
            obj(
                "lens" to prop("string", "back (default) or front."),
                "max_edge" to prop("integer", "Max image edge in pixels (default 1024)."),
                "flash" to prop("boolean", "Use flash if available (default false)."),
                "annotate_ocr" to prop("boolean", "Draw detected OCR bounding boxes and labels onto the returned image (default false)."),
            ),
        ),
        tool(
            "camera_record_video",
            "Record an MP4 (H.264 + AAC) video clip directly from the Android camera (1-60s) with an ongoing recording indicator notification. Saves to shared_files and returns url/download_url/local_path so it can be played inline in chat via chat_send_file.",
            obj(
                "lens" to prop("string", "back (default) or front."),
                "duration_sec" to prop("integer", "Recording duration in seconds (1-60, default 5)."),
                "resolution" to prop("string", "480p, 720p (default), or 1080p."),
                "audio" to prop("boolean", "Record microphone audio alongside video if RECORD_AUDIO permission is granted (default true)."),
            ),
        ),
        tool(
            "image_annotate",
            "Draw labeled bounding boxes onto the latest captured photo and show it to the user so they can visually verify where a detected object/label is located.",
            obj(
                "x" to prop("number", "Normalized left edge 0.0..1.0."),
                "y" to prop("number", "Normalized top edge 0.0..1.0."),
                "w" to prop("number", "Normalized width 0.01..1.0."),
                "h" to prop("number", "Normalized height 0.01..1.0."),
                "label" to prop("string", "Label text to draw on the box (e.g. '2169')."),
            ),
            required = listOf("x", "y", "w", "h", "label"),
        ),
        tool(
            "camera_crop",
            "Zoom into a normalized region [x, y, w, h] (0.0..1.0) of the last full-resolution camera_capture photo and run OCR on the zoomed crop to verify small text/numbers.",
            obj(
                "x" to prop("number", "Left edge normalized 0.0..0.95."),
                "y" to prop("number", "Top edge normalized 0.0..0.95."),
                "w" to prop("number", "Width normalized 0.05..1.0."),
                "h" to prop("number", "Height normalized 0.05..1.0."),
            ),
            required = listOf("x", "y", "w", "h"),
        ),
        tool(
            "camera_torch",
            "Turn the Android rear camera LED flashlight (torch) on or off.",
            obj(
                "enabled" to prop("boolean", "true to turn torch on, false to turn off."),
            ),
            required = listOf("enabled"),
        ),
        tool(
            "camera_stitch",
            "Stitch 2..12 captured photo paths (from camera_capture's saved_path) into a single labeled contact-sheet grid JPEG (#1, #2, ...) so you can inspect a full 360-degree sweep in ONE vision call instead of 8 slow ones! Also updates lastImage for ask_ai(..., true) inside run_script.",
            obj(
                "paths" to JSONObject().apply {
                    put("type", "array")
                    put("items", JSONObject().put("type", "string"))
                    put("description", "Array of saved_path strings returned by camera_capture (2..12 items).")
                },
                "labels" to JSONObject().apply {
                    put("type", "array")
                    put("items", JSONObject().put("type", "string"))
                    put("description", "Optional short labels per tile (e.g. ['0deg','45deg',...]). Defaults to #1, #2, ...")
                },
                "columns" to prop("integer", "Optional grid columns (default auto: 2 for <=4, 3 for <=6, 4 for 7..12)."),
                "max_edge" to prop("integer", "Max output edge in pixels (default 1440)."),
            ),
            required = listOf("paths"),
        ),
        tool(
            "camera_memory_reset",
            "Clear the on-device visual keyframe memory (used for revisit_similarity) at the start of a new room exploration mission.",
            obj(),
        ),
        // --- Built-in 2D Occupancy Grid & Frontier SLAM Engine ---
        tool(
            "slam_reset",
            "Reset the built-in 2D SLAM occupancy grid, robot pose (0, 0), and visual keyframe memory at the start of a new room exploration mission.",
            obj(),
        ),
        tool(
            "slam_record_move",
            "Update the 2D SLAM occupancy grid after a robot move and automatically classify collision_type ('none', 'head_on', 'offset_left', 'offset_right') + recommended_action ('continue', 'rev_and_turn_90', 'nudge_rev_and_dodge_right', 'nudge_rev_and_dodge_left') + wheel_slip_warning! Pass motion_score and yaw_delta_deg directly from camera_capture.",
            obj(
                "distance_m" to prop("number", "Estimated move distance in meters (e.g. 0.25 for ~500ms fwd, -0.25 for rev)."),
                "motion_score" to prop("number", "Optional motion_score from camera_capture (0.0..1.0) for head-on collision detection."),
                "yaw_delta_deg" to prop("number", "Optional yaw_delta_deg from camera_capture (-180..+180) for offset left/right collision & wheel-slip detection."),
                "blocked" to prop("boolean", "Optional manual override: true if move was blocked."),
                "yaw_deg" to prop("number", "Optional heading in degrees; omits to use latest IMU yaw_deg."),
            ),
            required = listOf("distance_m"),
        ),
        tool(
            "slam_mark_observation",
            "Mark a visually observed ray (from a 360-degree scan) on the 2D SLAM grid as 'free' (open corridor) or 'obstacle' (wall/furniture) at distance_m.",
            obj(
                "yaw_deg" to prop("number", "Direction in degrees (0..360)."),
                "kind" to prop("string", "'free' or 'obstacle'."),
                "distance_m" to prop("number", "Observed distance in meters (default 0.5)."),
            ),
            required = listOf("yaw_deg", "kind"),
        ),
        tool(
            "slam_add_landmark",
            "Pin a named landmark (e.g. '2169 box', 'toy kitchen', 'sofa', 'dead end') onto the 2D SLAM map at the current pose/heading.",
            obj(
                "label" to prop("string", "Short descriptive landmark label."),
                "distance_m" to prop("number", "Estimated distance ahead in meters (default 0.35)."),
                "yaw_deg" to prop("number", "Optional heading override in degrees."),
            ),
            required = listOf("label"),
        ),
        tool(
            "slam_next_frontier",
            "Query the built-in SLAM engine for a global Far-Goal unexplored waypoint (with BFS obstacle avoidance). Locks a distant unvisited goal until reached or timed out so the robot roams the whole room instead of oscillating locally. Returns target_x/y (far goal), waypoint_x/y (BFS lookahead), target_yaw_deg, turn_delta_deg, distance_m, goal_reached, sector_clearance, and ascii_map.",
            obj(
                "mode" to prop("string", "'far' (default: sticky distant unvisited goal + BFS) or 'local' (nearest frontier)."),
                "force_new" to prop("boolean", "Force picking a new distant unvisited goal immediately (e.g. if current goal is blocked)."),
            ),
        ),
        tool(
            "slam_query_photos",
            "Query geo-tagged photos captured during SLAM by location (x, y, radius_m), viewing angle (yaw_deg ± yaw_tolerance_deg), or tag/OCR text.",
            obj(
                "x" to prop("number", "Optional target X coordinate in meters (defaults to current robot X if radius_m is given)."),
                "y" to prop("number", "Optional target Y coordinate in meters (defaults to current robot Y if radius_m is given)."),
                "radius_m" to prop("number", "Optional search radius in meters."),
                "yaw_deg" to prop("number", "Optional viewing heading angle filter (0..360 deg)."),
                "yaw_tolerance_deg" to prop("number", "Heading angle tolerance in degrees (default 45)."),
                "query" to prop("string", "Optional substring filter matching photo tag or OCR text."),
                "limit" to prop("integer", "Max results to return (default 12)."),
            ),
        ),
        tool(
            "slam_tag_photo",
            "Attach a semantic label/tag (e.g. 'mickey_plush', 'sofa_corridor') to a geo-tagged SLAM photo keyframe ID (e.g. 'pkf_3') for later spatial recall.",
            obj(
                "keyframe_id" to prop("string", "Photo keyframe ID returned by camera_capture (photo_keyframe_id) or slam_query_photos."),
                "tag" to prop("string", "Short descriptive tag."),
            ),
            required = listOf("keyframe_id", "tag"),
        ),
        tool(
            "slam_navigate_to",
            "BFS obstacle-avoiding path guidance on the 2D SLAM occupancy map to return to a target coordinate (target_x, target_y), landmark_name, or photo_keyframe_id — works even around corners out of camera sight!",
            obj(
                "target_x" to prop("number", "Target X coordinate in meters (optional if landmark_name or photo_keyframe_id is provided)."),
                "target_y" to prop("number", "Target Y coordinate in meters (optional if landmark_name or photo_keyframe_id is provided)."),
                "target_yaw_deg" to prop("number", "Optional desired final heading in degrees at the destination."),
                "landmark_name" to prop("string", "Optional landmark label or photo tag to navigate to (e.g. 'mickey_toy')."),
                "photo_keyframe_id" to prop("string", "Optional photo keyframe ID (e.g. 'pkf_3') to return to its exact shooting position and angle."),
                "tolerance_m" to prop("number", "Arrival distance tolerance in meters (default 0.25)."),
            ),
        ),
        tool(
            "slam_relocalize",
            "Re-anchor ARCore-to-Map pose `(x, y, yaw_deg)` and clear `localization_lost` / `was_tipped`. Default mode is 2D Correlative Scan Matching (`mode='scan_match'`) matching live Depth/LiDAR beams against the existing 2D occupancy map around `lost_pose` (fast & accurate, prevents false lookalike-furniture warps). Also supports explicit `(x, y, yaw_deg)`, `keyframe_id`, or `mode='visual'`.",
            obj(
                "mode" to prop("string", "Relocalization mode: 'scan_match' (default, 2D occupancy-grid scan matching) or 'visual' (photo keyframe matching)."),
                "search_radius_m" to prop("number", "For scan_match: search radius around lost_pose/current pose in meters (default 0.65, max 2.5)."),
                "hint_x" to prop("number", "Optional search center X in meters (defaults to lost_pose.x or current pose.x)."),
                "hint_y" to prop("number", "Optional search center Y in meters (defaults to lost_pose.y or current pose.y)."),
                "keyframe_id" to prop("string", "Optional keyframe ID to snap map pose to directly."),
                "x" to prop("number", "Optional explicit map X in meters (use with y and yaw_deg)."),
                "y" to prop("number", "Optional explicit map Y in meters."),
                "yaw_deg" to prop("number", "Optional explicit map heading in degrees."),
                "apply" to prop("boolean", "Whether to apply the re-aligned pose immediately (default true)."),
                "min_score" to prop("number", "Minimum match score [0.3..0.99] required to apply (default 0.60 for scan_match, 0.74 for visual)."),
                "min_margin" to prop("number", "For scan_match: minimum score margin above 2nd distinct pose hypothesis (default 0.03, range 0.0..0.5)."),
            ),
        ),
        tool(
            "slam_start_submap",
            "Freeze the current main map (preserving it safely on disk) and start a fresh temporary local submap at (0, 0, 0), clearing localization_lost / was_tipped so exploration can continue immediately when instant scan_match fails. Later merge back via slam_merge_submap.",
            obj(
                "hint_x" to prop("number", "Optional expected main-map X near where localization was lost (defaults to lost_pose.x or main robot X)."),
                "hint_y" to prop("number", "Optional expected main-map Y near where localization was lost (defaults to lost_pose.y or main robot Y)."),
            ),
        ),
        tool(
            "slam_merge_submap",
            "Align the active temporary submap against the frozen main map using 2D SE(2) correlative map-to-map matching (dx, dy, dyaw_deg) with obstacle/free-space overlap checks and optional photo keyframe visual cross-check. Defaults are stricter for global=true (min_score=0.74, min_margin=0.07) vs local (0.65 / 0.05). Saves a 1-step pre-merge backup so slam_undo_merge can roll back if needed.",
            obj(
                "search_radius_m" to prop("number", "Search radius around hint in meters (default 2.0, range 0.4..5.0). Ignored if global=true."),
                "global" to prop("boolean", "If true, search across the entire main map bounding box instead of around hint (default false)."),
                "min_score" to prop("number", "Minimum alignment score [0.3..0.99] required to apply merge (default 0.65 local, 0.74 global)."),
                "min_margin" to prop("number", "Minimum score margin above 2nd distinct SE(2) alignment (default 0.05 local, 0.07 global)."),
                "visual_verify" to prop("boolean", "Cross-check overlapping submap/main photo keyframes visually before applying merge (default true)."),
                "min_visual_score" to prop("number", "Minimum visual similarity [0.2..0.95] required when overlapping photo keyframes exist (default 0.55)."),
                "apply" to prop("boolean", "Whether to apply the merge into the main map immediately when thresholds pass (default true)."),
            ),
        ),
        tool(
            "slam_discard_submap",
            "Discard the active temporary submap without merging and restore the untouched frozen main map.",
            obj(),
        ),
        tool(
            "slam_undo_merge",
            "Roll back the most recently applied submap merge, restoring the exact pre-merge main map and pose.",
            obj(),
        ),
        tool(
            "slam_map",
            "Render the current 2D top-down SLAM occupancy map (visited cells, red obstacles, robot trail, frontier ring, landmarks) as a JPEG image for the user and AI.",
            obj(
                "size_px" to prop("integer", "Output square image size in pixels (default 640)."),
            ),
        ),
        // --- Real-Time Non-AI 6-DoF ARCore VIO + Depth/PointCloud SLAM ---
        tool(
            "ar_slam_start",
            "Start headless 20fps Google ARCore Visual-Inertial Odometry (6-DoF metric SLAM) + Depth/PointCloud obstacle sensing! Automatically feeds true metric (x, y, yaw) and obstacle rays into MiniSlamEngine AND makes camera_capture ~20x faster (~40ms) using ARCore's live stream. Call ar_slam_stop when finished.",
            obj(
                "reset_map" to prop("boolean", "Reset 2D SLAM map on start (default true)."),
            ),
        ),
        tool(
            "ar_slam_state",
            "Instant (<5ms) non-blocking snapshot of ARCore 6-DoF SLAM: tracking_state, true metric pose (x, y, z, yaw_deg, pitch_deg, roll_deg), tipped_over (instant tip-over detection!), moved_since_last_m, and real-time obstacle clearance (left_m, center_m, right_m) BEFORE colliding!",
            obj(),
        ),
        tool(
            "ar_slam_stop",
            "Stop ARCore VIO SLAM and release the rear camera.",
            obj(),
        ),
        tool(
            "ar_slam_config",
            "Get or dynamically tune ARCore SLAM depth band, overhang clearance, tip-over threshold, rollback window, and relocalization thresholds at runtime from JS/agent scripts (no hardcoded robot geometry).",
            obj(
                "depth_top_frac" to prop("number", "Top of portrait depth band [0.02..0.45] (lower catches higher overhangs, default 0.12)."),
                "depth_bottom_frac" to prop("number", "Bottom of portrait depth band [0.25..0.88] (excludes chassis/floor, default 0.56)."),
                "depth_upper_min_m" to prop("number", "Min valid obstacle distance in upper depth band in meters (default 0.24)."),
                "depth_mid_min_m" to prop("number", "Min valid obstacle distance in mid depth band in meters (default 0.32)."),
                "tip_obstacle_dist_m" to prop("number", "Distance ahead of tip-over spot to mark as OBSTACLE in meters (0 to disable, default 0.24)."),
                "lost_rollback_ms" to prop("integer", "Map rollback duration in ms on tip/tracking-loss [0..4000] (default 2000)."),
                "tip_angle_deg" to prop("number", "Pitch/roll angle threshold for tip-over detection [20..80] (default 45)."),
                "tip_debounce_frames" to prop("integer", "Consecutive frames required to latch tip-over [1..10] (default 3)."),
                "relocalize_low_kf_min_score" to prop("number", "Min visual match score when <4 keyframes exist [0.5..0.98] (default 0.84)."),
            ),
        ),
        tool(
            "sensor_list",
            "List available hardware sensors on this Android device (accelerometer, gyroscope, light, pressure, etc.).",
            obj(),
        ),
        tool(
            "sensor_read",
            "Read current values from Android hardware sensors (accelerometer, gyroscope, magnetometer, light, proximity, pressure, rotation_vector).",
            obj(
                "sensors" to prop("string", "Optional comma-separated sensor names (e.g. 'accelerometer,light,pressure'). Omit to read all common sensors."),
            ),
        ),
        tool(
            "location_get",
            "Get the device's current GPS/network location (latitude, longitude, accuracy, altitude). Requests Location permission automatically if needed.",
            obj(),
        ),
        tool(
            "ui_type",
            "Set text on an editable text field (by index, target label/hint/id, or currently focused field). Password fields are blocked by default policy.",
            obj(
                "text" to prop("string", "Text to enter."),
                "index" to prop("integer", "Optional element index from the last screen_tree."),
                "target" to prop("string", "Optional label, hint, or viewId of the target input field."),
                "clear" to prop("boolean", "Clear existing text before setting new text (default false)."),
                "wait_ms" to prop("integer", "Wait up to this many ms for target field to appear (default 0, max 10000)."),
            ),
            required = listOf("text"),
        ),
        tool(
            "ui_global_action",
            "Perform a global Android navigation or system action.",
            obj(
                "action" to prop("string", "One of: back, home, recents, notifications, quick_settings, lock_screen, take_screenshot, dismiss_notification_shade."),
            ),
            required = listOf("action"),
        ),
        tool(
            "app_launch",
            "Launch an installed Android app by package name.",
            obj(
                "package_name" to prop("string", "Android package name (e.g. com.android.settings)."),
            ),
            required = listOf("package_name"),
        ),
        tool(
            "app_list",
            "List launchable apps installed on this Android device, optionally filtered by keyword.",
            obj(
                "query" to prop("string", "Optional case-insensitive filter on app label or package name."),
            ),
        ),
        tool(
            "notifications_list",
            "Read current/recent Android notifications (requires Notification Listener permission).",
            obj(),
        ),

        // --- Programmable Autonomous Script Execution (QuickJS ES2023 + async/await) ---
        tool(
            "run_script",
            "Execute a JavaScript (QuickJS ES2023+ with native async/await & Promises) control program on-device! " +
                "Code runs inside an async function so top-level `await` and `return value;` work naturally. " +
                "Available globals: " +
                "tool(name, argsObj) -> calls any device/camera/serial/UI tool and returns parsed JSON object (works with or without await); " +
                "ask_ai(prompt, includeLastImage, includeReferenceImage?) -> ASYNC (returns Promise<string>; uses fast model like gemini-flash-latest automatically). Snapshots latest photo immediately and runs in parallel on a background thread so you can turn/move the robot WHILE recognition is running! Set 3rd arg includeReferenceImage=true when searching for a user-attached photo target to compare [TARGET REFERENCE] vs [LIVE CAMERA] side-by-side!; " +
                "sleep(ms) / delay(ms) -> async non-blocking delay (use `await sleep(ms)`); " +
                "img -> fast native Android Bitmap CV primitives: " +
                "img.info(path) (width/height/brightness/sharpness/mean_rgb), " +
                "img.crop(path, {x,y,w,h,out?,show?}), " +
                "img.resize(path, {max_edge,out?,show?}), " +
                "img.find_color(path, {h_min,h_max,s_min?,v_min?,min_pixels?}) (HSV blob centroid cx/cy/zone/bbox), " +
                "img.diff(pathA, pathB, {threshold?}) (motion/stall changed_ratio/cx/cy), " +
                "img.histogram_sim(pathA, pathB) (HSV cosine similarity 0..1), " +
                "img.draw(pathOrEmpty, shapes[{type:'rect'|'circle'|'line'|'text',...}], {width?,height?,bg?,out?,show?}); " +
                "log(msg) / console.log(msg) -> append output log.",
            obj(
                "code" to prop("string", "JavaScript (ES2023+ with top-level await) body to execute."),
                "timeout_ms" to prop("integer", "Max execution time in ms (default 120000, max 300000)."),
            ),
            required = listOf("code"),
        ),

        tool(
            "attachment_get",
            "Retrieve the latest file, audio, video, image, or text attached by the user in chat directly via MCP (returns MCP image/audio/resource content block for files <= 8 MB plus a local download_url reachable via curl from Termux or Linux Terminal).",
            obj(
                "url" to prop("string", "Optional /files/... URL from a [[MEDIA_ATTACHMENT:...]] tag to retrieve a specific uploaded file"),
                "filename" to prop("string", "Optional filename to retrieve a specific uploaded file"),
            ),
        ),

        // --- Persistent Long-Term Memory ---
        tool(
            "memory_save",
            "Save a persistent long-term memory note (key/value) that survives app restarts and is available in all future sessions and programs.",
            obj(
                "key" to prop("string", "Short descriptive key (e.g. 'user_name', 'm5stack_model', 'home_wifi_note')."),
                "value" to prop("string", "Fact or preference to remember."),
            ),
            required = listOf("key", "value"),
        ),
        tool(
            "memory_delete",
            "Delete a previously saved long-term memory note by key.",
            obj(
                "key" to prop("string", "Memory key to delete."),
            ),
            required = listOf("key"),
        ),
        tool(
            "memory_list",
            "List all currently saved persistent long-term memory notes.",
            obj(),
        ),

        // --- Device Utilities ---
        tool(
            "device_info",
            "Return basic Android device info and status of Accessibility, Notifications, and USB-Serial.",
            obj(),
        ),
        tool("stt_status", "Check foreground Android speech capabilities, installed tinyasr offline models, and microphone permission.",
            obj("language" to prop("string", "Optional BCP 47 language tag to check tinyasr readiness for."))),
        tool("stt_listen", "Ask for on-phone consent and return one final transcript.", speechOptions(true, false)),
        tool("stt_start", "Start continuous foreground recognition with on-phone consent. Use stt_read and stt_stop with the returned session_id.", speechOptions(true, false)),
        tool("stt_read", "Read final text and replaceable partial transcript. Supports long polling by revision.",
            voiceSessionOptions(), listOf("session_id")),
        tool("stt_stop", "Stop recognition and return the final transcript so far.",
            obj("session_id" to prop("string", "Session ID from stt_start.")), listOf("session_id")),
        tool("stt_transcribe_file", "Transcribe an audio file (.wav, .m4a, .mp3, .ogg) offline on-device using tinyasr. Supports automatic language detection with language='auto' when tinylid is installed.",
            obj(
                "path" to prop("string", "Path or /files/<name> of the audio file to transcribe."),
                "language" to prop("string", "BCP 47 language tag (e.g. ja-JP, en-US) or 'auto' (requires tinylid)."),
                "beam" to prop("integer", "Full-context beam width, 1-8, default 4."),
                "include_words" to prop("boolean", "Include word-level timestamps array, default false."),
            ), listOf("path")),
        tool("stt_detect_language", "Detect the spoken language of an audio file offline using tinylid (78 languages).",
            obj(
                "path" to prop("string", "Path or /files/<name> of the audio file."),
                "candidates" to prop("string", "Optional comma-separated candidate language codes (e.g. 'ja,en,zh')."),
            ), listOf("path")),
        tool("tts_speak", "Speak through the built-in Japanese kome-tts (default for Japanese) or Android TTS, replacing current speech. Optionally wait for actual playback completion.",
            speechOptions(false, true).apply {
                put("text", prop("string", "Text to speak."))
                put("enqueue", prop("boolean", "Append this speech chunk to the Android queue instead of replacing it. Default false."))
                put("wait", prop("boolean", "Wait for playback completion, default false."))
                put("timeout_ms", prop("integer", "Playback timeout, 1000-120000 ms, default 60000."))
            }, listOf("text")),
        tool("tts_voices", "List available TTS voices (including built-in offline kome-mio for Japanese and Android TTS voices), installation and network requirements.",
            obj("language" to prop("string", "Optional language or locale filter."))),
        tool("tts_stop", "Immediately stop Android text-to-speech.", obj()),
        tool("voice_chat", "Hands-free conversation with the selected CLI. Start requires foreground consent. Replies stream to Android TTS. Return from the current turn after starting.",
            speechOptions(true, true).apply {
                put("action", prop("string", "start (default), status or stop. Supply session_id for status and stop."))
                val session = voiceSessionOptions()
                session.keys().forEach { put(it, session.get(it)) }
            }),
        tool(
            "sleep",
            "Pause execution for a given number of milliseconds (e.g. while waiting for an app or microcontroller to settle).",
            obj(
                "ms" to prop("integer", "Milliseconds to sleep (max 30000)."),
            ),
            required = listOf("ms"),
        ),
        tool(
            "peer_list",
            "List paired me.me devices (names, IDs, models, permission scopes, and online status). Use check_online=true to live-ping all paired devices.",
            obj(
                "check_online" to prop("boolean", "If true, live-ping each paired device over E2EE relay. Default false."),
            ),
        ),
        tool(
            "peer_status",
            "Live-ping a paired me.me device by name or ID and retrieve its status (battery, charging, app version, running agent, latency).",
            obj(
                "peer" to prop("string", "Paired device name (e.g. 'Pixel 11 Pro') or ID."),
            ),
            required = listOf("peer"),
        ),
        tool(
            "peer_tool",
            "Directly execute any native me.things tool on a paired me.me device without LLM latency (e.g. camera_capture to take and receive a photo, sensor_read, tts_speak, location_get, serial_write, usb_list, ar_slam_state). Photos returned by the remote tool are delivered directly in the tool response.",
            obj(
                "peer" to prop("string", "Paired device name or ID."),
                "tool" to prop("string", "Tool name to execute on the paired device (e.g. 'camera_capture', 'tts_speak', 'sensor_read')."),
                "arguments" to prop("object", "JSON arguments object for the remote tool."),
                "timeout_sec" to prop("integer", "Timeout in seconds (5-180, default 60)."),
            ),
            required = listOf("peer", "tool"),
        ),
        tool(
            "peer_chat",
            "Send a message/task to a paired me.me device's AI agent and optionally wait for its reply.",
            obj(
                "peer" to prop("string", "Paired device name or ID."),
                "prompt" to prop("string", "Prompt or instruction to send to the paired device's agent."),
                "wait" to prop("boolean", "Wait for the paired agent to finish and return its reply. Default true."),
                "timeout_sec" to prop("integer", "Wait timeout in seconds (5-180, default 90)."),
                "interrupt" to prop("boolean", "Interrupt any currently running turn on the paired device. Default false."),
            ),
            required = listOf("peer", "prompt"),
        ),
        tool(
            "peer_file_send",
            "Send a local file (photo, firmware, log, archive up to 25 MB) directly to a paired me.me device over E2EE relay.",
            obj(
                "peer" to prop("string", "Paired device name or ID."),
                "path" to prop("string", "Absolute local path of the file to send."),
                "filename" to prop("string", "Optional override filename on the receiving device."),
                "mime_type" to prop("string", "Optional MIME type."),
            ),
            required = listOf("peer", "path"),
        ),
    )

    suspend fun execute(call: ToolCall): ToolResult {
        val start = android.os.SystemClock.elapsedRealtime()
        val counter = inFlightTools.computeIfAbsent(call.name) { java.util.concurrent.atomic.AtomicInteger(0) }
        counter.incrementAndGet()
        val result = try {
            hardwareLock.withResourceLock(call.name) {
                dispatch(call)
            }
        } catch (e: HardwareResourceBusyException) {
            err(call, e.message ?: "Hardware resource '${e.bucket}' is busy by another session")
        } finally {
            counter.decrementAndGet()
        }
        return result.copy(durationMs = android.os.SystemClock.elapsedRealtime() - start)
    }

    private suspend fun dispatch(call: ToolCall): ToolResult {
        val args = call.arguments
        return try {
            when (call.name) {
                "alert_sound" -> {
                    val kind = args.optString("kind", "emergency").trim().lowercase()
                    val repeat = args.optInt("repeat", 2).coerceIn(1, 6)
                    val vol = args.optInt("volume", 90).coerceIn(10, 100)
                    playAlertTone(kind, repeat, vol)
                    ok(call, JSONObject().put("ok", true).put("kind", kind).put("repeat", repeat).put("volume", vol).toString())
                }

                "motor_pwm_init" -> {
                    if (!usbSerial.isOpen) return err(call, "USB serial not open; call serial_open first.")
                    val lf = args.getInt("left_fwd")
                    val lr = args.getInt("left_rev")
                    val rf = args.getInt("right_fwd")
                    val rr = args.getInt("right_rev")
                    val freq = args.optInt("freq_hz", 500).coerceIn(50, 20000)
                    val wd = args.optInt("watchdog_ms", 950).coerceIn(200, 5000)
                    val code = """
                        from machine import Pin, PWM, Timer
                        _wd = Timer(0)
                        _lf = PWM(Pin($lf), freq=$freq); _lr = PWM(Pin($lr), freq=$freq)
                        _rf = PWM(Pin($rf), freq=$freq); _rr = PWM(Pin($rr), freq=$freq)
                        def stop(_=None):
                            for p in (_lf, _lr, _rf, _rr): p.duty_u16(0)
                        def drv(l, r, wd_ms=$wd):
                            l = max(-1.0, min(1.0, float(l))); r = max(-1.0, min(1.0, float(r)))
                            _lf.duty_u16(int(l*65535) if l>0 else 0); _lr.duty_u16(int(-l*65535) if l<0 else 0)
                            _rf.duty_u16(int(r*65535) if r>0 else 0); _rr.duty_u16(int(-r*65535) if r<0 else 0)
                            _wd.init(period=int(wd_ms), mode=Timer.ONE_SHOT, callback=stop)
                        stop()
                        print("PWM_READY")
                    """.trimIndent()
                    val r = microPython.exec(code, timeoutMs = 4_000L)
                    ok(
                        call,
                        JSONObject()
                            .put("ok", r.stdout.contains("PWM_READY"))
                            .put("pins", JSONObject().put("left_fwd", lf).put("left_rev", lr).put("right_fwd", rf).put("right_rev", rr))
                            .put("freq_hz", freq)
                            .put("watchdog_ms", wd)
                            .toString()
                    )
                }

                "motor_pid_drive" -> {
                    executeMotorPidDrive(call, args)
                }

                "adb_status" -> {
                    ok(call, localAdbController.getStatusJson().toString())
                }

                "adb_exec" -> {
                    val cmd = args.getString("command")
                    val timeoutMs = args.optInt("timeout_sec", 15).coerceIn(1, 120) * 1000L
                    val r = localAdbController.execShell(cmd, timeoutMs)
                    val out = JSONObject()
                        .put("ok", r.ok)
                        .put("exit_code", r.exitCode)
                        .put("stdout", r.stdout)
                        .put("stderr", r.stderr)
                    if (r.error != null) out.put("error", r.error)
                    ok(call, out.toString())
                }

                "app_self_update" -> {
                    val checkOnly = args.optBoolean("check_only", false)
                    val force = args.optBoolean("force", false)
                    val baseUrl = settingsStore.settings.value.updateServerUrl.ifBlank { "https://methings.org" }
                    val checkRes = appUpdater.checkForUpdate(baseUrl).getOrElse { ex ->
                        return err(call, "Update check failed: ${ex.message}")
                    }
                    val adbReady = localAdbController.isReady()
                    if (checkOnly || (!checkRes.hasUpdate && !force)) {
                        ok(
                            call,
                            JSONObject()
                                .put("ok", true)
                                .put("installing", false)
                                .put("has_update", checkRes.hasUpdate)
                                .put("current_version", checkRes.currentVersionName)
                                .put("current_version_code", checkRes.currentVersionCode)
                                .put("latest_version", checkRes.manifest.versionName)
                                .put("latest_version_code", checkRes.manifest.versionCode)
                                .put("notes", checkRes.manifest.notes)
                                .put("adb_ready", adbReady)
                                .toString()
                        )
                    } else {
                        val apkFile = appUpdater.downloadApk(checkRes.manifest) {}.getOrElse { ex ->
                            return err(call, "APK download/verify failed: ${ex.message}")
                        }
                        if (adbReady) {
                            val r = localAdbController.selfInstallApkAndRelaunch(apkFile)
                            if (r.isSuccess) {
                                ok(
                                    call,
                                    JSONObject()
                                        .put("ok", true)
                                        .put("installing", true)
                                        .put("method", "local_adb")
                                        .put("current_version", checkRes.currentVersionName)
                                        .put("latest_version", checkRes.manifest.versionName)
                                        .put("message", r.getOrNull() ?: "Updating...")
                                        .toString()
                                )
                            } else {
                                err(call, r.exceptionOrNull()?.message ?: "Local ADB self-install failed")
                            }
                        } else if (appUpdater.canInstallPackages()) {
                            context.startActivity(appUpdater.createInstallIntent(apkFile))
                            ok(
                                call,
                                JSONObject()
                                    .put("ok", true)
                                    .put("installing", true)
                                    .put("method", "android_installer_ui")
                                    .put("target_version", checkRes.manifest.versionName)
                                    .put("message", "Opened Android package installer UI (Wireless ADB not connected).")
                                    .toString()
                            )
                        } else {
                            err(call, "Neither Wireless ADB nor Android unknown-app install permission is enabled.")
                        }
                    }
                }

                "script_lib_list" -> {
                    val files = jsLibDir.listFiles { f -> f.isFile && f.name.endsWith(".js") }
                        .orEmpty().sortedBy { it.name }
                    val arr = JSONArray()
                    for (f in files) {
                        arr.put(JSONObject().put("name", f.name.removeSuffix(".js")).put("bytes", f.length()))
                    }
                    ok(call, JSONObject().put("count", arr.length()).put("modules", arr).toString())
                }

                "script_lib_read" -> {
                    val name = args.getString("name").trim().removeSuffix(".js")
                    if (!name.matches(Regex("^[A-Za-z0-9_.-]{1,48}$")) || name.contains("..")) {
                        return err(call, "Invalid module name: $name")
                    }
                    val f = File(jsLibDir, "$name.js")
                    if (!f.exists()) return err(call, "Module not found: $name")
                    ok(call, JSONObject().put("name", name).put("code", f.readText(Charsets.UTF_8)).toString())
                }

                "script_lib_save" -> {
                    val name = args.getString("name").trim().removeSuffix(".js")
                    val code = args.getString("code")
                    if (!name.matches(Regex("^[A-Za-z0-9_.-]{1,48}$")) || name.contains("..")) {
                        return err(call, "Invalid module name: $name")
                    }
                    val f = File(jsLibDir, "$name.js")
                    f.writeText(code, Charsets.UTF_8)
                    ok(call, JSONObject().put("ok", true).put("name", name).put("bytes", f.length()).toString())
                }

                "aicore_status" -> {
                    val wantDownload = args.optBoolean("download", false)
                    val st = aiCoreController.refreshStatus()
                    if (wantDownload && st.optBoolean("downloadable", false)) {
                        ok(call, aiCoreController.startDownload().toString())
                    } else {
                        ok(call, st.toString())
                    }
                }

                "aicore_prompt" -> {
                    val prompt = args.getString("prompt")
                    val imagePath = args.optString("image_path", "").takeIf { it.isNotBlank() }
                    val temp = if (args.has("temperature")) args.optDouble("temperature").toFloat() else null
                    val maxTok = if (args.has("max_output_tokens")) args.optInt("max_output_tokens") else null
                    val res = aiCoreController.generate(prompt, imagePath, temp, maxTok)
                    ok(call, res.toString())
                }

                "device_capabilities_status" -> {
                    val cap = capabilitiesProvider?.invoke() ?: JSONObject().put("error", "capabilities provider unavailable")
                    ok(call, cap.toString())
                }

                "ui_prefs_get", "ui_customize",
                "session_list", "session_read", "session_create", "session_rename", "session_delete",
                "cli_status", "cli_manage", "app_update_check", "chat_send_file", "show_settings_card",
                "github_issue_footer", "github_issue_track", "github_issue_untrack", "github_issue_list", "github_issue_check",
                "storage_health", "storage_clean",
                "ui_app_create", "ui_app_show", "ui_app_hide", "ui_app_list", "ui_app_delete",
                "app_pkg_save", "app_pkg_list", "app_pkg_control" -> {
                    val handler = appActionHandler
                        ?: return ToolResult(call.id, call.name, """{"ok":false,"error":"app action handler unavailable"}""", isError = true)
                    val res = handler(call.name, args)
                    ToolResult(call.id, call.name, res.toString(), isError = !res.optBoolean("ok", true))
                }

                "device_state" -> {
                    ok(call, deviceControlController.getDeviceState().toString())
                }
                "device_volume_set" -> {
                    val stream = args.optString("stream", "music")
                    val pct = args.optInt("percent", 50)
                    val res = deviceControlController.setVolume(stream, pct)
                    ToolResult(call.id, call.name, res.toString(), isError = !res.optBoolean("ok", true))
                }
                "device_ringer_set" -> {
                    val mode = args.optString("mode", "normal")
                    val res = deviceControlController.setRingerMode(mode)
                    ToolResult(call.id, call.name, res.toString(), isError = !res.optBoolean("ok", true))
                }
                "media_control" -> {
                    val action = args.optString("action", "toggle")
                    val pkg = args.optString("package", "").takeIf { it.isNotBlank() }
                    val res = deviceControlController.mediaControl(action, pkg)
                    ToolResult(call.id, call.name, res.toString(), isError = !res.optBoolean("ok", true))
                }
                "notify_user" -> {
                    val title = args.optString("title", "me.things")
                    val body = args.optString("body", "")
                    val silent = args.optBoolean("silent", true)
                    val res = deviceControlController.notifyUser(title, body, silent)
                    ToolResult(call.id, call.name, res.toString(), isError = !res.optBoolean("ok", true))
                }
                "audio_record" -> {
                    val dur = args.optInt("duration_sec", 5)
                    val rec = voice.record { audioRecorderController.record(dur) }
                    val baseUrl = (localBaseUrlProvider?.invoke() ?: "http://127.0.0.1:33390").trimEnd('/')
                    val downloadUrl = "$baseUrl${rec.url}"
                    setLatestAttachmentFile(rec.file, rec.filename, rec.mimeType, rec.url, "audio")
                    val meta = JSONObject()
                        .put("ok", true)
                        .put("filename", rec.filename)
                        .put("mime_type", rec.mimeType)
                        .put("duration_sec", rec.durationSec)
                        .put("size_bytes", rec.sizeBytes)
                        .put("url", rec.url)
                        .put("download_url", downloadUrl)
                        .put("inlined_mcp_media", rec.base64 != null)
                        .toString()
                    ToolResult(
                        toolCallId = call.id,
                        toolName = call.name,
                        text = meta,
                        mediaBase64 = rec.base64,
                        mediaMimeType = rec.mimeType,
                        mediaFilename = rec.filename,
                        mediaUri = "file:///shared_files/${rec.filename}",
                        isError = false,
                    )
                }
                "clipboard_get" -> {
                    val res = mediaClipboardController.getClipboard()
                    ToolResult(call.id, call.name, res.toString(), isError = !res.optBoolean("ok", true))
                }
                "clipboard_set" -> {
                    val text = args.optString("text", "")
                    val label = args.optString("label", "me.things")
                    val res = mediaClipboardController.setClipboard(text, label)
                    ToolResult(call.id, call.name, res.toString(), isError = !res.optBoolean("ok", true))
                }
                "media_recent_list" -> {
                    val limit = args.optInt("limit", 10)
                    val kind = args.optString("kind", "all")
                    val res = mediaClipboardController.listRecentMedia(limit, kind)
                    ToolResult(call.id, call.name, res.toString(), isError = !res.optBoolean("ok", true))
                }
                "media_recent_get" -> {
                    val id = if (args.has("id") && !args.isNull("id")) args.optLong("id", 0L).takeIf { it > 0L } else null
                    val idx = args.optInt("index", 0)
                    val kind = args.optString("kind", "all")
                    val img = mediaClipboardController.getRecentMediaImage(id = id, index = idx, kind = kind)
                    val meta = JSONObject()
                        .put("ok", true)
                        .put("id", img.id)
                        .put("name", img.displayName)
                        .put("relative_path", img.relativePath)
                        .put("width", img.width)
                        .put("height", img.height)
                        .put("date_added_sec", img.dateAddedSec)
                        .toString()
                    ToolResult(
                        toolCallId = call.id,
                        toolName = call.name,
                        text = meta,
                        imageBase64Jpeg = img.base64Jpeg,
                        isError = false,
                    )
                }
                "ble_scan" -> {
                    val dur = args.optInt("duration_sec", 5)
                    val filter = args.optString("name_filter", "")
                    val res = bleController.scan(dur, filter)
                    ToolResult(call.id, call.name, res.toString(), isError = !res.optBoolean("ok", true))
                }
                "ble_connect" -> {
                    val addr = args.optString("address", "")
                    val res = bleController.connect(addr)
                    ToolResult(call.id, call.name, res.toString(), isError = !res.optBoolean("ok", true))
                }
                "ble_services" -> {
                    val addr = args.optString("address", "")
                    val res = bleController.getServices(addr)
                    ToolResult(call.id, call.name, res.toString(), isError = !res.optBoolean("ok", true))
                }
                "ble_read" -> {
                    val addr = args.optString("address", "")
                    val svc = args.optString("service_uuid", "")
                    val ch = args.optString("characteristic_uuid", "")
                    val res = bleController.readCharacteristic(addr, svc, ch)
                    ToolResult(call.id, call.name, res.toString(), isError = !res.optBoolean("ok", true))
                }
                "ble_write" -> {
                    val addr = args.optString("address", "")
                    val svc = args.optString("service_uuid", "")
                    val ch = args.optString("characteristic_uuid", "")
                    val hex = args.optString("hex", "").takeIf { it.isNotBlank() }
                    val utf8 = if (args.has("utf8") && !args.isNull("utf8")) args.optString("utf8") else null
                    val withResp = args.optBoolean("with_response", true)
                    val res = bleController.writeCharacteristic(addr, svc, ch, hex, utf8, withResp)
                    ToolResult(call.id, call.name, res.toString(), isError = !res.optBoolean("ok", true))
                }
                "ble_disconnect" -> {
                    val addr = args.optString("address", "")
                    val res = bleController.disconnect(addr)
                    ToolResult(call.id, call.name, res.toString(), isError = !res.optBoolean("ok", true))
                }
                "trigger_list" -> {
                    val te = triggerEngine ?: return ToolResult(call.id, call.name, """{"ok":false,"error":"TriggerEngine unavailable"}""", isError = true)
                    ok(call, te.listJson().toString())
                }
                "trigger_add" -> {
                    val te = triggerEngine ?: return ToolResult(call.id, call.name, """{"ok":false,"error":"TriggerEngine unavailable"}""", isError = true)
                    if (args.optString("session_id").isBlank()) args.put("session_id", callerSessionProvider())
                    val res = te.addRule(args)
                    ToolResult(call.id, call.name, res.toString(), isError = !res.optBoolean("ok", true))
                }
                "trigger_remove" -> {
                    val te = triggerEngine ?: return ToolResult(call.id, call.name, """{"ok":false,"error":"TriggerEngine unavailable"}""", isError = true)
                    val res = te.removeRule(args.optString("id", ""))
                    ToolResult(call.id, call.name, res.toString(), isError = !res.optBoolean("ok", true))
                }
                "trigger_toggle" -> {
                    val te = triggerEngine ?: return ToolResult(call.id, call.name, """{"ok":false,"error":"TriggerEngine unavailable"}""", isError = true)
                    val res = te.setEnabled(args.optString("id", ""), args.optBoolean("enabled", true))
                    ToolResult(call.id, call.name, res.toString(), isError = !res.optBoolean("ok", true))
                }

                "request_user_action" -> {
                    val validTargets = setOf(
                        "accessibility", "notifications", "camera", "microphone", "bluetooth", "media_images", "location",
                        "battery", "post_notifications", "overlay", "install_packages",
                        "remote_lan", "remote_relay",
                        "wireless_adb", "aicore", "auto_blocker", "easy_setup",
                    )
                    val target = args.optString("target", "").trim().lowercase()
                    if (target !in validTargets) {
                        return ToolResult(
                            call.id, call.name,
                            JSONObject().put("ok", false).put("error", "Unknown target '$target'. Valid: ${validTargets.joinToString(",")}").toString(),
                            isError = true,
                        )
                    }
                    val reason = args.optString("reason", "").trim()
                    val cap = capabilitiesProvider?.invoke()
                    val perms = cap?.optJSONObject("permissions")
                    val feats = cap?.optJSONObject("features")
                    val alreadyEnabled = when (target) {
                        "accessibility", "notifications", "camera", "location",
                        "battery", "post_notifications", "overlay", "install_packages" ->
                            perms?.optBoolean(target, false) == true
                        "remote_lan" -> feats?.optJSONObject("remote_lan")?.optBoolean("enabled", false) == true
                        "remote_relay" -> feats?.optJSONObject("remote_relay")?.optBoolean("connected", false) == true
                        "wireless_adb" -> feats?.optJSONObject("wireless_adb")?.optBoolean("ready", false) == true
                        "aicore" -> feats?.optJSONObject("aicore")?.optBoolean("available", false) == true
                        "auto_blocker" -> feats?.optJSONObject("auto_blocker")?.optBoolean("enabled", false) == false
                        else -> false
                    }
                    val payload = JSONObject().apply {
                        put("ok", true)
                        put("action_badge", true)
                        put("target", target)
                        put("reason", reason)
                        put("already_enabled", alreadyEnabled)
                        put(
                            "note",
                            if (alreadyEnabled) "Already enabled."
                            else "Inline 1-tap action badge displayed to the user in chat. Wait for the user to tap it or confirm."
                        )
                    }
                    ok(call, payload.toString())
                }

                "serial_list" -> {
                    val devices = usbSerial.listDevices()
                    val arr = JSONArray()
                    for (d in devices) {
                        val cfgArr = JSONArray()
                        for (c in d.configurations) {
                            val ifArr = JSONArray()
                            for (iface in c.interfaces) {
                                ifArr.put(JSONObject().apply {
                                    put("id", iface.id)
                                    put("alt", iface.alternateSetting)
                                    put("class", iface.interfaceClass)
                                    put("subclass", iface.interfaceSubclass)
                                    put("protocol", iface.interfaceProtocol)
                                    put("endpoints", iface.endpointCount)
                                    if (!iface.name.isNullOrBlank()) put("name", iface.name)
                                })
                            }
                            cfgArr.put(JSONObject().apply {
                                put("index", c.index)
                                put("id", c.id)
                                put("name", c.name ?: "")
                                put("is_cdc_ecm", c.isCdcEcm)
                                put("is_cdc_ncm", c.isCdcNcm)
                                put("is_rndis", c.isRndis)
                                put("interfaces", ifArr)
                            })
                        }
                        arr.put(JSONObject().apply {
                            put("device_id", d.deviceId)
                            put("device_name", d.deviceName)
                            put("vid", "0x${d.vendorId.toString(16)}")
                            put("pid", "0x${d.productId.toString(16)}")
                            put("product_name", d.productName ?: "")
                            put("manufacturer", d.manufacturerName ?: "")
                            put("driver", d.driverName ?: "unsupported")
                            put("has_permission", d.hasPermission)
                            put("configuration_count", d.configurationCount)
                            put("configurations", cfgArr)
                        })
                    }
                    ok(call, JSONObject().put("count", devices.size).put("devices", arr).toString())
                }

                "usb_set_configuration" -> {
                    val deviceId = if (args.has("device_id")) args.optInt("device_id") else null
                    val configId = if (args.has("config_id")) args.optInt("config_id") else null
                    val preferCdcEcm = args.optBoolean("prefer_cdc_ecm", true)
                    val waitAfterMs = args.optLong("wait_after_ms", 1500L)
                    val res = usbSerial.setConfiguration(
                        deviceId = deviceId,
                        configId = configId,
                        preferCdcEcm = preferCdcEcm,
                        waitAfterMs = waitAfterMs,
                    )
                    res.fold(
                        onSuccess = { r ->
                            fun toNetArr(list: List<jp.espresso3389.methings.usb.NetInterfaceSnapshot>): JSONArray {
                                val a = JSONArray()
                                for (n in list) {
                                    a.put(JSONObject().apply {
                                        put("name", n.name)
                                        put("is_up", n.isUp)
                                        put("addresses", JSONArray(n.addresses))
                                    })
                                }
                                return a
                            }
                            ok(
                                call,
                                JSONObject()
                                    .put("ok", r.setConfigurationOk)
                                    .put("set_configuration_ok", r.setConfigurationOk)
                                    .put("device_id", r.deviceId)
                                    .put("device_name", r.deviceName)
                                    .put("vid", "0x${r.vendorId.toString(16)}")
                                    .put("pid", "0x${r.productId.toString(16)}")
                                    .put("product_name", r.productName ?: "")
                                    .put("selected_config_id", r.selectedConfigId)
                                    .put("selected_config_index", r.selectedConfigIndex)
                                    .put("selected_config_name", r.selectedConfigName ?: "")
                                    .put("is_cdc_ecm", r.isCdcEcm)
                                    .put("is_cdc_ncm", r.isCdcNcm)
                                    .put("new_interfaces", toNetArr(r.newInterfaces))
                                    .put("network_interfaces_after", toNetArr(r.networkInterfacesAfter))
                                    .toString()
                            )
                        },
                        onFailure = { err(call, it.message ?: "Failed to switch USB configuration") }
                    )
                }

                "serial_open" -> {
                    val deviceId = if (args.has("device_id")) args.optInt("device_id") else null
                    val baud = args.optInt("baud_rate", 115200)
                    val dtr = args.optBoolean("dtr", false)
                    val rts = args.optBoolean("rts", false)
                    val res = usbSerial.open(deviceId = deviceId, baudRate = baud, dtr = dtr, rts = rts)
                    res.fold(
                        onSuccess = { d ->
                            ok(
                                call,
                                JSONObject()
                                    .put("status", "open")
                                    .put("device_id", d.deviceId)
                                    .put("product_name", d.productName ?: d.deviceName)
                                    .put("driver", d.driverName)
                                    .put("baud_rate", baud)
                                    .toString()
                            )
                        },
                        onFailure = { err(call, it.message ?: "Failed to open serial port") }
                    )
                }

                "serial_write" -> {
                    val raw = args.getString("data")
                    val enc = args.optString("encoding", "utf8")
                    val newline = args.optBoolean("append_newline", false)
                    val payload = if (newline && enc.lowercase() in setOf("utf8", "text", "ascii")) "$raw\r\n" else raw
                    val written = usbSerial.writeEncoded(payload, enc)
                    ok(call, JSONObject().put("bytes_written", written).toString())
                }

                "serial_read" -> {
                    val timeoutMs = args.optLong("timeout_ms", 1000L).coerceIn(10L, 30_000L)
                    val until = args.optString("until", "").takeIf { it.isNotEmpty() }
                        ?.toByteArray(StandardCharsets.UTF_8)
                    val maxBytes = args.optInt("max_bytes", 16384).coerceIn(1, 65536)
                    val bytes = usbSerial.readBytes(timeoutMs = timeoutMs, until = until, maxBytes = maxBytes)
                    ok(
                        call,
                        JSONObject()
                            .put("bytes_read", bytes.size)
                            .put("text", String(bytes, StandardCharsets.UTF_8))
                            .toString()
                    )
                }

                "serial_set_signals" -> {
                    val dtr = if (args.has("dtr")) args.optBoolean("dtr") else null
                    val rts = if (args.has("rts")) args.optBoolean("rts") else null
                    usbSerial.setSignals(dtr, rts)
                    ok(call, JSONObject().put("status", "ok").toString())
                }

                "serial_reset" -> {
                    val mode = args.optString("mode", "normal").lowercase()
                    usbSerial.resetEsp32(bootloader = mode == "bootloader")
                    ok(call, JSONObject().put("status", "reset_sent").put("mode", mode).toString())
                }

                "serial_close" -> {
                    usbSerialBridge.stop()
                    usbSerial.close()
                    ok(call, JSONObject().put("status", "closed").toString())
                }

                "usb_serial_bridge_start" -> {
                    val baud = args.optInt("baud_rate", 115200)
                    val devId = if (args.has("device_id")) args.optInt("device_id") else null
                    if (!usbSerial.isOpen) {
                        val openRes = usbSerial.open(deviceId = devId, baudRate = baud, dtr = false, rts = false)
                        if (openRes.isFailure) {
                            return err(call, "Failed to open USB serial: ${openRes.exceptionOrNull()?.message}")
                        }
                    }
                    val avfProxyPort = avfRfc2217ProxyProvider?.invoke()
                    val isAvf = avfProxyPort != null
                    val startRes = usbSerialBridge.start(allowAvfBridge = isAvf)
                    if (startRes.isFailure) {
                        return err(call, "Failed to start RFC2217 bridge: ${startRes.exceptionOrNull()?.message}")
                    }
                    val clientPort = avfProxyPort ?: usbSerialBridge.port
                    val clientUrl = "rfc2217://127.0.0.1:$clientPort"
                    val st = usbSerial.state.value
                    ok(
                        call,
                        JSONObject()
                            .put("ok", true)
                            .put("url", clientUrl)
                            .put("port", clientPort)
                            .put("host_port", usbSerialBridge.port)
                            .put("avf_proxied", isAvf)
                            .put("device", st.deviceName ?: "")
                            .put("driver", st.driverName ?: "")
                            .put("baud_rate", st.baudRate)
                            .put("hint", "Use --port $clientUrl with esptool.py / mpremote / pyserial.")
                            .toString()
                    )
                }

                "usb_serial_bridge_stop" -> {
                    usbSerialBridge.stop()
                    ok(call, JSONObject().put("ok", true).put("status", "stopped").toString())
                }

                "usb_ecm_start" -> {
                    val deviceId = if (args.has("device_id")) args.optInt("device_id") else null
                    val staticIp = args.optString("static_ip", "").takeIf { it.isNotBlank() }
                    val prefixLen = if (args.has("prefix_len")) args.optInt("prefix_len") else null
                    val gatewayIp = args.optString("gateway_ip", "").takeIf { it.isNotBlank() }
                    val dhcpTimeoutMs = args.optLong("dhcp_timeout_ms", 4500L)
                    val mtu = args.optInt("mtu", 1500)
                    val res = usbEcmBridge.start(
                        deviceId = deviceId,
                        staticIp = staticIp,
                        prefixLen = prefixLen,
                        gatewayIp = gatewayIp,
                        dhcpTimeoutMs = dhcpTimeoutMs,
                        mtu = mtu,
                    )
                    res.fold(
                        onSuccess = { st -> ok(call, usbEcmStateToJson(st).put("ok", true).toString()) },
                        onFailure = { err(call, it.message ?: "Failed to start USB CDC-ECM bridge") },
                    )
                }

                "usb_ecm_stop" -> {
                    usbEcmBridge.stop()
                    ok(call, usbEcmStateToJson(usbEcmBridge.snapshotState()).put("ok", true).toString())
                }

                "usb_ecm_status" -> {
                    ok(call, usbEcmStateToJson(usbEcmBridge.snapshotState()).put("ok", true).toString())
                }

                "usb_rp2_flash_uf2" -> {
                    val deviceId = if (args.has("device_id")) args.optInt("device_id") else null
                    val uf2Path = args.optString("uf2_path", "").takeIf { it.isNotBlank() }
                    val uf2Base64 = args.optString("uf2_base64", "").takeIf { it.isNotBlank() }
                    val verify = args.optBoolean("verify", true)
                    val reboot = args.optBoolean("reboot", true)
                    val rebootDelayMs = args.optInt("reboot_delay_ms", 500)
                    val exclusiveMode = args.optInt("exclusive_mode", PicobootProtocol.EXCLUSIVE_AND_EJECT)
                    val res = usbPicobootFlasher.flashUf2(
                        deviceId = deviceId,
                        uf2Path = uf2Path,
                        uf2Base64 = uf2Base64,
                        verify = verify,
                        reboot = reboot,
                        rebootDelayMs = rebootDelayMs,
                        exclusiveMode = exclusiveMode,
                    )
                    res.fold(
                        onSuccess = { r ->
                            ok(
                                call,
                                JSONObject()
                                    .put("ok", true)
                                    .put("device_id", r.deviceId)
                                    .put("device_name", r.deviceName)
                                    .put("vid", "0x${r.vendorId.toString(16)}")
                                    .put("pid", "0x${r.productId.toString(16)}")
                                    .put("product_name", r.productName ?: "")
                                    .put("chip", r.chip)
                                    .put("source", r.source)
                                    .put("uf2_size_bytes", r.uf2SizeBytes)
                                    .put("uf2_blocks_total", r.totalBlocks)
                                    .put("uf2_blocks_flashed", r.flashedBlocks)
                                    .put("uf2_blocks_skipped", r.skippedBlocks)
                                    .put("family_ids", JSONArray(r.familyIds))
                                    .put("flash_start", r.flashStart ?: "")
                                    .put("flash_end", r.flashEnd ?: "")
                                    .put("erased_bytes", r.erasedBytes)
                                    .put("written_bytes", r.writtenBytes)
                                    .put("verified", r.verified)
                                    .put("rebooted", r.rebooted)
                                    .put("elapsed_ms", r.elapsedMs)
                                    .toString(),
                            )
                        },
                        onFailure = { err(call, it.message ?: "Failed to flash UF2 via PICOBOOT") },
                    )
                }

                "usb_rp2_reboot" -> {
                    val deviceId = if (args.has("device_id")) args.optInt("device_id") else null
                    val delayMs = args.optInt("delay_ms", 500)
                    val res = usbPicobootFlasher.reboot(deviceId = deviceId, delayMs = delayMs)
                    res.fold(
                        onSuccess = { r ->
                            ok(
                                call,
                                JSONObject()
                                    .put("ok", true)
                                    .put("device_id", r.deviceId)
                                    .put("device_name", r.deviceName)
                                    .put("vid", "0x${r.vendorId.toString(16)}")
                                    .put("pid", "0x${r.productId.toString(16)}")
                                    .put("product_name", r.productName ?: "")
                                    .put("chip", r.chip)
                                    .put("delay_ms", r.delayMs)
                                    .toString(),
                            )
                        },
                        onFailure = { err(call, it.message ?: "Failed to reboot RP2 device via PICOBOOT") },
                    )
                }

                "mpy_exec" -> {
                    val code = args.getString("code")
                    val timeoutMs = args.optLong("timeout_ms", 10_000L).coerceIn(500L, 60_000L)
                    val res = microPython.exec(code, timeoutMs)
                    val out = JSONObject()
                        .put("ok", res.ok)
                        .put("stdout", res.stdout)
                        .put("stderr", res.stderr)
                    if (res.error != null) out.put("error", res.error)
                    ToolResult(call.id, call.name, out.toString(), isError = !res.ok)
                }

                "mpy_put_file" -> {
                    val path = args.getString("path")
                    val content = args.getString("content").toByteArray(StandardCharsets.UTF_8)
                    val res = microPython.putFile(path, content)
                    val out = JSONObject()
                        .put("ok", res.ok)
                        .put("stdout", res.stdout)
                        .put("stderr", res.stderr)
                    if (res.error != null) out.put("error", res.error)
                    ToolResult(call.id, call.name, out.toString(), isError = !res.ok)
                }

                "mpy_get_file" -> {
                    val path = args.getString("path")
                    val res = microPython.getFile(path)
                    val out = JSONObject()
                        .put("ok", res.ok)
                        .put("content", res.stdout)
                        .put("stderr", res.stderr)
                    if (res.error != null) out.put("error", res.error)
                    ToolResult(call.id, call.name, out.toString(), isError = !res.ok)
                }

                "mpy_list_files" -> {
                    val dir = args.optString("dir", ".")
                    val res = microPython.listFiles(dir)
                    val out = JSONObject()
                        .put("ok", res.ok)
                        .put("files", res.stdout.trim())
                        .put("stderr", res.stderr)
                    if (res.error != null) out.put("error", res.error)
                    ToolResult(call.id, call.name, out.toString(), isError = !res.ok)
                }

                "mpy_soft_reset" -> {
                    val banner = microPython.softReset()
                    ok(call, JSONObject().put("banner", banner).toString())
                }

                "screen_tree" -> {
                    val svc = AgentAccessibilityService.instance.value
                        ?: return err(call, "Accessibility Service is not enabled. Ask the user to enable it in the Device tab.")
                    checkA11yAccess(svc, toolName = "screen_tree", isAction = false)?.let { return err(call, it) }
                    val policy = accessibilityPolicyStore.policy.value
                    val options = UiTreeQueryOptions(
                        maxNodes = args.optInt("max_nodes", 120).coerceIn(10, 300),
                        query = args.optString("query", "").trim().takeIf { it.isNotEmpty() },
                        actionableOnly = args.optBoolean("actionable_only", false),
                        textOnly = args.optBoolean("text_only", false),
                        collapseContainers = args.optBoolean("collapse_containers", true),
                        compact = args.optBoolean("compact", true),
                        redactPasswords = policy.protectPasswords,
                    )
                    val waitMs = args.optLong("wait_ms", 0L).coerceIn(0L, 10_000L)
                    val waitForStableMs = args.optLong("wait_for_stable_ms", 0L).coerceIn(0L, 3_000L)
                    val tree = svc.queryUiTree(options = options, waitMs = waitMs, waitForStableMs = waitForStableMs)
                    ok(call, tree.format(options))
                }

                "screen_capture" -> {
                    val svc = AgentAccessibilityService.instance.value
                        ?: return err(call, "Accessibility Service is not enabled. Ask the user to enable it in the Device tab.")
                    checkA11yAccess(svc, toolName = "screen_capture", isAction = false)?.let { return err(call, it) }
                    val maxEdge = args.optInt("max_edge", 1080).coerceIn(360, 1920)
                    val jpegQuality = args.optInt("jpeg_quality", 75).coerceIn(30, 95)
                    val res = svc.captureScreenshotBase64(maxEdge = maxEdge, jpegQuality = jpegQuality)
                    res.fold(
                        onSuccess = { b64 ->
                            ToolResult(
                                toolCallId = call.id,
                                toolName = call.name,
                                text = "Screenshot captured (JPEG, max_edge=$maxEdge, quality=$jpegQuality).",
                                imageBase64Jpeg = b64,
                            )
                        },
                        onFailure = { err(call, it.message ?: "Screenshot failed") }
                    )
                }

                "ui_tap" -> {
                    val svc = AgentAccessibilityService.instance.value
                        ?: return err(call, "Accessibility Service is not enabled.")
                    checkA11yAccess(svc, toolName = "ui_tap", isAction = true)?.let { return err(call, it) }
                    val longPress = args.optBoolean("long_press", false)
                    val duration = if (args.has("duration_ms")) {
                        args.optLong("duration_ms", 60L).coerceIn(50L, 2000L)
                    } else if (longPress) {
                        600L
                    } else {
                        60L
                    }
                    val allowClickableParent = args.optBoolean("allow_clickable_parent", true)
                    val target = args.optString("target", "").trim()
                    if (args.has("index")) {
                        val success = svc.tapNode(args.getInt("index"), durationMs = duration, allowClickableParent = allowClickableParent)
                        ok(call, JSONObject().put("tapped", success).toString())
                    } else if (target.isNotEmpty()) {
                        val policy = accessibilityPolicyStore.policy.value
                        val res = svc.tapTarget(
                            target = target,
                            durationMs = duration,
                            allowClickableParent = allowClickableParent,
                            waitMs = args.optLong("wait_ms", 0L).coerceIn(0L, 10_000L),
                            waitForStableMs = args.optLong("wait_for_stable_ms", 0L).coerceIn(0L, 3_000L),
                            redactPasswords = policy.protectPasswords,
                        )
                        if (!res.tapped) {
                            err(call, res.error ?: "Failed to tap target '$target'")
                        } else {
                            ok(
                                call,
                                JSONObject()
                                    .put("tapped", true)
                                    .put("matched", res.matchedLabel ?: target)
                                    .apply { res.bounds?.let { put("bounds", it.toJsonArray()) } }
                                    .toString(),
                            )
                        }
                    } else if (args.has("x") && args.has("y")) {
                        val success = svc.tap(args.getDouble("x").toFloat(), args.getDouble("y").toFloat(), duration)
                        ok(call, JSONObject().put("tapped", success).toString())
                    } else {
                        err(call, "Provide 'index', 'target', or both 'x' and 'y'.")
                    }
                }

                "ui_swipe" -> {
                    val svc = AgentAccessibilityService.instance.value
                        ?: return err(call, "Accessibility Service is not enabled.")
                    checkA11yAccess(svc, toolName = "ui_swipe", isAction = true)?.let { return err(call, it) }
                    val success = svc.swipe(
                        x1 = args.getDouble("x1").toFloat(),
                        y1 = args.getDouble("y1").toFloat(),
                        x2 = args.getDouble("x2").toFloat(),
                        y2 = args.getDouble("y2").toFloat(),
                        durationMs = args.optLong("duration_ms", 300L),
                    )
                    ok(call, JSONObject().put("swiped", success).toString())
                }

                "ui_gesture" -> {
                    val svc = AgentAccessibilityService.instance.value
                        ?: return err(call, "Accessibility Service is not enabled.")
                    checkA11yAccess(svc, toolName = "ui_gesture", isAction = true)?.let { return err(call, it) }
                    val mode = args.optString("mode", "path").trim().lowercase()
                    val points = parsePointList(args.optJSONArray("points"))
                        ?: return err(call, "'points' must be an array of at least 2 [x, y] pairs.")
                    val secondPoints = args.optJSONArray("second_points")?.let { parsePointList(it) }
                    if (mode == "pinch" && secondPoints == null) {
                        return err(call, "mode='pinch' requires 'second_points' with at least 2 [x, y] pairs.")
                    }
                    val success = svc.performGesture(
                        mode = mode,
                        points = points,
                        secondPoints = secondPoints,
                        holdMs = args.optLong("hold_ms", 0L),
                        durationMs = args.optLong("duration_ms", 400L),
                    )
                    ok(call, JSONObject().put("performed", success).put("mode", mode).toString())
                }

                "ui_scroll" -> {
                    val svc = AgentAccessibilityService.instance.value
                        ?: return err(call, "Accessibility Service is not enabled.")
                    checkA11yAccess(svc, toolName = "ui_scroll", isAction = true)?.let { return err(call, it) }
                    val dm = context.resources.displayMetrics
                    val w = dm.widthPixels.toFloat()
                    val h = dm.heightPixels.toFloat()
                    val dir = args.optString("direction", "down").lowercase()
                    val (x1, y1, x2, y2) = when (dir) {
                        "up" -> listOf(w * 0.5f, h * 0.25f, w * 0.5f, h * 0.75f)
                        "left" -> listOf(w * 0.2f, h * 0.5f, w * 0.8f, h * 0.5f)
                        "right" -> listOf(w * 0.8f, h * 0.5f, w * 0.2f, h * 0.5f)
                        else -> listOf(w * 0.5f, h * 0.75f, w * 0.5f, h * 0.25f) // down
                    }
                    val success = svc.swipe(x1, y1, x2, y2, 320L)
                    ok(call, JSONObject().put("scrolled", success).put("direction", dir).toString())
                }

                "ui_batch" -> {
                    val svc = AgentAccessibilityService.instance.value
                        ?: return err(call, "Accessibility Service is not enabled.")
                    executeUiBatch(call, svc, args)
                }

                "ui_unlock" -> {
                    val svc = AgentAccessibilityService.instance.value
                        ?: return err(call, "Accessibility Service is not enabled.")
                    checkA11yAccess(svc, toolName = "ui_unlock", isAction = true, isUnlockCall = true)
                        ?.let { return err(call, it) }
                    val res = svc.unlockDeviceLocal(unlockCredentialStore)
                    if (!res.unlocked) {
                        err(call, res.error ?: "Unlock failed")
                    } else {
                        ok(
                            call,
                            JSONObject()
                                .put("unlocked", true)
                                .put("already_unlocked", res.alreadyUnlocked)
                                .toString(),
                        )
                    }
                }

                "open_url" -> {
                    val url = args.getString("url").trim()
                    val modeArg = args.optString("mode", "").trim().lowercase()
                    val useCustomTab = when (modeArg) {
                        "external" -> false
                        "custom_tab" -> true
                        else -> args.optBoolean("custom_tab", true)
                    }
                    val res = jp.espresso3389.methings.device.AppFocusBrowserHelper.openUrl(
                        context = context,
                        url = url,
                        customTab = useCustomTab,
                    )
                    ok(call, res.toJson().toString())
                }

                "browser_device_auth" -> {
                    val action = args.optString("action", "start").trim().lowercase()
                    when (action) {
                        "status" -> {
                            ok(call, jp.espresso3389.methings.device.DeviceAuthAutofillController.status().toString())
                        }
                        "cancel" -> {
                            ok(call, jp.espresso3389.methings.device.DeviceAuthAutofillController.cancel().toString())
                        }
                        "start", "" -> {
                            val rawOutput = args.optString("cli_output", "")
                            val parsed = if (rawOutput.isNotBlank()) {
                                jp.espresso3389.methings.device.DeviceAuthAutofillHelper.parseCliOutput(rawOutput)
                            } else {
                                jp.espresso3389.methings.device.ParsedDeviceAuth()
                            }
                            val url = args.optString("url", "").trim().ifEmpty { parsed.url.orEmpty() }
                            if (url.isEmpty()) {
                                return err(call, "Missing verification url (provide 'url' or 'cli_output' containing a verification URL).")
                            }
                            val code = args.optString("code", "").trim().ifEmpty { parsed.code.orEmpty() }
                            val label = args.optString("label", "").trim()
                            val useCustomTab = args.optBoolean("custom_tab", true)
                            val autoFill = args.optBoolean("auto_fill", true)
                            val timeoutSec = args.optInt("timeout_sec", 90).coerceIn(10, 300)
                            val res = jp.espresso3389.methings.device.DeviceAuthAutofillController.start(
                                context = context,
                                url = url,
                                code = code.ifEmpty { null },
                                label = label,
                                customTab = useCustomTab,
                                autoFill = autoFill,
                                timeoutSec = timeoutSec,
                            )
                            val json = res.toJson().apply {
                                if (code.isNotEmpty()) put("code", code)
                            }
                            ok(call, json.toString())
                        }
                        else -> err(call, "Unsupported action '$action'. Use 'start', 'status', or 'cancel'.")
                    }
                }

                "app_bring_to_front" -> {
                    val reason = args.optString("reason", "").trim()
                    val notifyFallback = args.optBoolean("notify_fallback", true)
                    val res = jp.espresso3389.methings.device.AppFocusBrowserHelper.bringAppToForeground(
                        context = context,
                        localAdbController = localAdbController,
                        reason = reason,
                        notifyFallback = notifyFallback,
                    )
                    if (res.ok) ok(call, res.toJson().toString())
                    else err(call, res.toJson().toString())
                }

                "camera_list" -> {
                    val cams = cameraController.listCameras()
                    val arr = JSONArray()
                    for (c in cams) {
                        arr.put(JSONObject().apply {
                            put("id", c.id)
                            put("lens", c.lens)
                            put("has_flash", c.hasFlash)
                            put("max_resolution", "${c.maxWidth}x${c.maxHeight}")
                        })
                    }
                    ok(call, JSONObject().put("count", cams.size).put("cameras", arr).toString())
                }

                "camera_record_video" -> {
                    val lens = args.optString("lens", "").ifBlank { args.optString("camera", "back") }
                    val dur = args.optInt("duration_sec", 5)
                    val resStr = args.optString("resolution", "720p")
                    val withAudio = args.optBoolean("audio", true)
                    val r = cameraController.recordVideo(
                        lens = lens,
                        durationSec = dur,
                        resolution = resStr,
                        withAudio = withAudio,
                    )
                    r.fold(
                        onSuccess = { vid ->
                            val baseUrl = (localBaseUrlProvider?.invoke() ?: "http://127.0.0.1:33390").trimEnd('/')
                            val downloadUrl = "$baseUrl${vid.url}"
                            setLatestAttachmentFile(vid.file, vid.filename, vid.mimeType, vid.url, "video")
                            val out = JSONObject()
                                .put("ok", true)
                                .put("filename", vid.filename)
                                .put("mime_type", vid.mimeType)
                                .put("duration_sec", vid.durationSec)
                                .put("width", vid.width)
                                .put("height", vid.height)
                                .put("lens", vid.lens)
                                .put("has_audio", vid.hasAudio)
                                .put("size_bytes", vid.sizeBytes)
                                .put("url", vid.url)
                                .put("download_url", downloadUrl)
                                .put("local_path", vid.file.absolutePath)
                                .toString()
                            ToolResult(call.id, call.name, out, isError = false)
                        },
                        onFailure = { err ->
                            ToolResult(call.id, call.name, JSONObject().put("ok", false).put("error", err.message ?: "Video recording failed").toString(), isError = true)
                        }
                    )
                }

                "camera_capture" -> {
                    val lens = args.optString("lens", "").ifBlank { args.optString("camera", "back") }
                    val maxEdge = args.optInt("max_edge", 1024)
                    val flash = args.optBoolean("flash", false)
                    val annotateOcr = args.optBoolean("annotate_ocr", false)
                    var loopClosureJson: JSONObject? = null
                    val res = if (lens.equals("back", ignoreCase = true) && arCoreSlam.isRunning) {
                        arCoreSlam.captureLiveBitmap().fold(
                            onSuccess = { bmp ->
                                val snap = arCoreSlam.getCurrentPose()
                                if (snap.trackingState == "TRACKING" && snap.poseUnreliable) {
                                    loopClosureJson = tryAutoLoopClosure(bmp, snap, minScore = 0.85)
                                }
                                cameraController.processExternalBitmap(
                                    srcBitmap = bmp,
                                    lens = "back",
                                    cameraId = "arcore",
                                    maxEdge = maxEdge,
                                    annotateOcr = annotateOcr,
                                )
                            },
                            onFailure = { Result.failure(it) }
                        )
                    } else {
                        cameraController.capturePhoto(
                            lens = lens,
                            maxEdge = maxEdge,
                            flash = flash,
                            annotateOcr = annotateOcr,
                        )
                    }
                    res.fold(
                        onSuccess = { photo ->
                            val arPose = if (arCoreSlam.isRunning) arCoreSlam.getCurrentPose() else null
                            val yawDeg = if (arPose != null && arPose.trackingState == "TRACKING") {
                                kotlin.math.round(arPose.yawDeg * 10.0) / 10.0
                            } else {
                                sensorController.readHeadingYawDeg()
                            }
                            val prevYaw = lastCaptureYawDeg
                            val yawDeltaDeg = if (yawDeg != null && prevYaw != null) {
                                var d = yawDeg - prevYaw
                                while (d > 180.0) d -= 360.0
                                while (d < -180.0) d += 360.0
                                kotlin.math.round(d * 10.0) / 10.0
                            } else null
                            if (yawDeg != null) {
                                lastCaptureYawDeg = yawDeg
                                if (arPose == null || arPose.trackingState != "TRACKING") {
                                    slamEngine.updateHeading(yawDeg)
                                }
                            }

                            val json = formatPhotoResultJson(photo)
                            if (loopClosureJson != null) json.put("loop_closure", loopClosureJson)
                            if (yawDeg != null) json.put("yaw_deg", yawDeg)
                            if (yawDeltaDeg != null) json.put("yaw_delta_deg", yawDeltaDeg)
                            if (arPose != null && arPose.trackingState == "TRACKING") {
                                json.put("ar_pose", arPose.toJson().getJSONObject("pose"))
                                json.put("clearance", arPose.toJson().getJSONObject("clearance"))
                                json.put("tipped_over", arPose.tippedOver)
                                json.put("pose_unreliable", arPose.poseUnreliable)
                            }
                            val savedPath = photo.savedPath
                            if (savedPath.isNotBlank() && (arPose == null || (!arPose.poseUnreliable && !arPose.localizationLost))) {
                                val ocrSummary = photo.ocrTexts.joinToString(" | ") { it.text }.take(160)
                                val pkfId = if (arPose != null && arPose.trackingState == "TRACKING") {
                                    slamEngine.recordPhotoKeyframe(
                                        path = savedPath,
                                        x = arPose.x,
                                        y = arPose.y,
                                        z = arPose.z,
                                        yawDeg = arPose.yawDeg,
                                        pitchDeg = arPose.pitchDeg,
                                        clearanceCenterM = arPose.centerMinM,
                                        ocrSummary = ocrSummary,
                                    )
                                } else {
                                    slamEngine.recordPhotoKeyframe(
                                        path = savedPath,
                                        yawDeg = yawDeg ?: 0.0,
                                        ocrSummary = ocrSummary,
                                    )
                                }
                                json.put("photo_keyframe_id", pkfId)
                            }
                            ToolResult(
                                toolCallId = call.id,
                                toolName = call.name,
                                text = json.toString(),
                                imageBase64Jpeg = photo.jpegBase64,
                            )
                        },
                        onFailure = { err(call, it.message ?: "Camera capture failed") }
                    )
                }

                "image_annotate" -> {
                    val box = CameraController.AnnotationBox(
                        x = args.getDouble("x").toFloat(),
                        y = args.getDouble("y").toFloat(),
                        w = args.getDouble("w").toFloat(),
                        h = args.getDouble("h").toFloat(),
                        label = args.getString("label"),
                    )
                    val res = cameraController.annotateLastPhoto(listOf(box))
                    res.fold(
                        onSuccess = { photo ->
                            ToolResult(
                                toolCallId = call.id,
                                toolName = call.name,
                                text = JSONObject().put("annotated", true).put("label", box.label).toString(),
                                imageBase64Jpeg = photo.jpegBase64,
                            )
                        },
                        onFailure = { err(call, it.message ?: "Annotate failed") }
                    )
                }

                "camera_crop" -> {
                    val x = args.getDouble("x").toFloat()
                    val y = args.getDouble("y").toFloat()
                    val w = args.getDouble("w").toFloat()
                    val h = args.getDouble("h").toFloat()
                    val res = cameraController.cropLastPhoto(x = x, y = y, w = w, h = h)
                    res.fold(
                        onSuccess = { photo ->
                            ToolResult(
                                toolCallId = call.id,
                                toolName = call.name,
                                text = formatPhotoResultJson(photo).toString(),
                                imageBase64Jpeg = photo.jpegBase64,
                            )
                        },
                        onFailure = { err(call, it.message ?: "Camera crop failed") }
                    )
                }

                "camera_torch" -> {
                    val enabled = args.getBoolean("enabled")
                    val res = cameraController.setTorch(enabled)
                    res.fold(
                        onSuccess = { camId ->
                            ok(call, JSONObject().put("torch", enabled).put("camera_id", camId).toString())
                        },
                        onFailure = { err(call, it.message ?: "Torch failed") }
                    )
                }

                "camera_stitch" -> {
                    val pathsArr = args.optJSONArray("paths")
                        ?: return err(call, "camera_stitch requires a 'paths' array of saved_path strings")
                    val paths = List(pathsArr.length()) { pathsArr.optString(it) }.filter { it.isNotBlank() }
                    val labelsArr = args.optJSONArray("labels")
                    val labels = if (labelsArr != null) {
                        List(labelsArr.length()) { labelsArr.optString(it) }
                    } else emptyList()
                    val columns = args.optInt("columns", 0)
                    val maxEdge = args.optInt("max_edge", 1440)
                    val res = cameraController.stitchPhotos(
                        paths = paths,
                        labels = labels,
                        columns = columns,
                        maxEdge = maxEdge,
                    )
                    res.fold(
                        onSuccess = { photo ->
                            ToolResult(
                                toolCallId = call.id,
                                toolName = call.name,
                                text = JSONObject()
                                    .put("stitched_count", paths.size)
                                    .put("width", photo.width)
                                    .put("height", photo.height)
                                    .put("saved_path", photo.savedPath)
                                    .toString(),
                                imageBase64Jpeg = photo.jpegBase64,
                            )
                        },
                        onFailure = { err(call, it.message ?: "Camera stitch failed") }
                    )
                }

                "camera_memory_reset" -> {
                    val cleared = cameraController.resetVisualMemory()
                    lastCaptureYawDeg = null
                    ok(call, JSONObject().put("cleared_keyframes", cleared).toString())
                }

                "slam_reset" -> {
                    val arPose = if (arCoreSlam.isRunning) arCoreSlam.getCurrentPose() else null
                    val yaw = if (arPose != null && arPose.trackingState == "TRACKING") arPose.yawDeg else 0.0
                    slamEngine.reset(yaw)
                    val cleared = cameraController.resetVisualMemory()
                    lastCaptureYawDeg = yaw
                    ok(call, slamEngine.getStatus().put("cleared_keyframes", cleared).toString())
                }

                "slam_record_move" -> {
                    val dist = args.optDouble("distance_m", 0.25)
                    val blocked = args.optBoolean("blocked", false)
                    val motionScore = if (args.has("motion_score") && !args.isNull("motion_score")) args.optDouble("motion_score") else null
                    val yawDelta = if (args.has("yaw_delta_deg") && !args.isNull("yaw_delta_deg")) args.optDouble("yaw_delta_deg") else null
                    val arPose = if (arCoreSlam.isRunning) arCoreSlam.getCurrentPose() else null
                    val yaw = when {
                        args.has("yaw_deg") -> args.optDouble("yaw_deg")
                        arPose != null && arPose.trackingState == "TRACKING" -> arPose.yawDeg
                        else -> lastCaptureYawDeg ?: sensorController.readHeadingYawDeg()
                    }
                    ok(
                        call,
                        slamEngine.recordMove(
                            distanceM = dist,
                            yawDeg = yaw,
                            blocked = blocked,
                            motionScore = motionScore,
                            yawDeltaDeg = yawDelta,
                        ).toString()
                    )
                }

                "slam_mark_observation" -> {
                    val yaw = args.getDouble("yaw_deg")
                    val kind = args.getString("kind")
                    val dist = args.optDouble("distance_m", 0.5)
                    ok(call, slamEngine.markObservation(yawDeg = yaw, kind = kind, distanceM = dist).toString())
                }

                "slam_add_landmark" -> {
                    val label = args.getString("label")
                    val dist = args.optDouble("distance_m", 0.35)
                    val yaw = if (args.has("yaw_deg")) args.optDouble("yaw_deg") else null
                    ok(call, slamEngine.addLandmark(label = label, distanceM = dist, yawDeg = yaw).toString())
                }

                "slam_next_frontier" -> {
                    if (arCoreSlam.isRunning) {
                        val arPose = arCoreSlam.getCurrentPose()
                        if (arPose.trackingState == "TRACKING" && !arPose.poseJumped) {
                            slamEngine.updateHeading(arPose.yawDeg)
                        }
                    }
                    val mode = args.optString("mode", "far")
                    val forceNew = args.optBoolean("force_new", false)
                    val far = !mode.equals("local", ignoreCase = true)
                    ok(call, slamEngine.suggestFrontier(far = far, forceNew = forceNew).toString())
                }

                "slam_query_photos" -> {
                    val x = if (args.has("x")) args.getDouble("x") else null
                    val y = if (args.has("y")) args.getDouble("y") else null
                    val radius = if (args.has("radius_m")) args.getDouble("radius_m") else null
                    val yaw = if (args.has("yaw_deg")) args.getDouble("yaw_deg") else null
                    val yawTol = args.optDouble("yaw_tolerance_deg", 45.0)
                    val query = args.optString("query", "").takeIf { it.isNotBlank() }
                    val limit = args.optInt("limit", 12)
                    ok(call, slamEngine.queryPhotos(x, y, radius, yaw, yawTol, query, limit).toString())
                }

                "slam_tag_photo" -> {
                    val kfId = args.getString("keyframe_id")
                    val tag = args.getString("tag")
                    ok(call, slamEngine.tagPhotoKeyframe(kfId, tag).toString())
                }

                "slam_navigate_to" -> {
                    val tx = if (args.has("target_x")) args.optDouble("target_x") else null
                    val ty = if (args.has("target_y")) args.optDouble("target_y") else null
                    val tYaw = if (args.has("target_yaw_deg")) args.optDouble("target_yaw_deg") else null
                    val lmName = args.optString("landmark_name", "").takeIf { it.isNotBlank() }
                    val kfId = args.optString("photo_keyframe_id", "").takeIf { it.isNotBlank() }
                    val tol = args.optDouble("tolerance_m", 0.25)
                    ok(call, slamEngine.navigateTo(tx, ty, tYaw, lmName, kfId, tol).toString())
                }

                "slam_relocalize" -> {
                    val apply = args.optBoolean("apply", true)
                    val explicitKf = args.optString("keyframe_id", "").trim().removePrefix("#").takeIf { it.isNotBlank() }
                    if (args.has("x") && args.has("y") && args.has("yaw_deg")) {
                        val rx = args.getDouble("x")
                        val ry = args.getDouble("y")
                        val ryaw = args.getDouble("yaw_deg")
                        if (apply) {
                            arCoreSlam.reanchorMapPose(rx, ry, ryaw)
                            if (arCoreSlam.isRunning) delay(90L)
                        }
                        ok(
                            call,
                            JSONObject()
                                .put("ok", true)
                                .put("mode", "manual")
                                .put("applied", apply)
                                .put("x", rx)
                                .put("y", ry)
                                .put("yaw_deg", ryaw)
                                .toString()
                        )
                    } else if (explicitKf != null) {
                        val kf = slamEngine.getPhotoKeyframes().lastOrNull {
                            it.id.equals(explicitKf, ignoreCase = true) || it.tag?.equals(explicitKf, ignoreCase = true) == true
                        }
                        if (kf == null) {
                            err(call, "keyframe_not_found: $explicitKf")
                        } else {
                            if (apply) {
                                arCoreSlam.reanchorMapPose(kf.x, kf.y, kf.yawDeg)
                                if (arCoreSlam.isRunning) delay(90L)
                            }
                            ok(
                                call,
                                JSONObject()
                                    .put("ok", true)
                                    .put("mode", "keyframe_id")
                                    .put("applied", apply)
                                    .put("keyframe_id", kf.id)
                                    .put("x", kf.x)
                                    .put("y", kf.y)
                                    .put("yaw_deg", kf.yawDeg)
                                    .toString()
                            )
                        }
                    } else if (!args.optString("mode", "scan_match").equals("visual", ignoreCase = true)) {
                        // Default: 2D Correlative Scan Matching against existing occupancy map
                        val beams = if (arCoreSlam.isRunning) arCoreSlam.getLatestDepthFan() else emptyList()
                        val arPose = if (arCoreSlam.isRunning) arCoreSlam.getCurrentPose() else null
                        val hintX = if (args.has("hint_x")) args.optDouble("hint_x") else (arPose?.lostX ?: arPose?.x)
                        val hintY = if (args.has("hint_y")) args.optDouble("hint_y") else (arPose?.lostY ?: arPose?.y)
                        val searchRadius = args.optDouble("search_radius_m", 0.65).coerceIn(0.20, 2.50)
                        val minScore = args.optDouble("min_score", 0.60).coerceIn(0.30, 0.99)
                        val minMargin = args.optDouble("min_margin", 0.03).coerceIn(0.0, 0.50)
                        val sm = slamEngine.relocalizeByScanMatch(
                            beams = beams,
                            hintX = hintX,
                            hintY = hintY,
                            searchRadiusM = searchRadius,
                            minScore = minScore,
                            minMargin = minMargin,
                        )
                        val didApply = apply && sm.applied && sm.best != null
                        if (didApply && sm.best != null) {
                            arCoreSlam.reanchorMapPose(sm.best.x, sm.best.y, sm.best.yawDeg)
                            if (arCoreSlam.isRunning) delay(90L)
                        }
                        val topArr = JSONArray()
                        for (c in sm.topCandidates) {
                            topArr.put(
                                JSONObject()
                                    .put("x", c.x)
                                    .put("y", c.y)
                                    .put("yaw_deg", c.yawDeg)
                                    .put("score", c.score)
                            )
                        }
                        ok(
                            call,
                            JSONObject().apply {
                                put("ok", sm.ok)
                                put("mode", "scan_match")
                                put("applied", didApply)
                                put("min_score", minScore)
                                put("min_margin", minMargin)
                                put("score", sm.best?.score ?: 0.0)
                                put("margin", sm.margin)
                                put("obstacle_rays", sm.obstacleRays)
                                put("free_rays", sm.freeRays)
                                if (sm.reason != null) put("reason", sm.reason)
                                if (sm.best != null) {
                                    put(
                                        "pose",
                                        JSONObject()
                                            .put("x", sm.best.x)
                                            .put("y", sm.best.y)
                                            .put("yaw_deg", sm.best.yawDeg)
                                    )
                                }
                                if (hintX != null && hintY != null) {
                                    put(
                                        "search_center",
                                        JSONObject()
                                            .put("x", kotlin.math.round(hintX * 100.0) / 100.0)
                                            .put("y", kotlin.math.round(hintY * 100.0) / 100.0)
                                            .put("radius_m", searchRadius)
                                    )
                                }
                                put("candidates", topArr)
                            }.toString()
                        )
                    } else {
                        val kfs = slamEngine.getPhotoKeyframes().filter { File(it.path).exists() }
                        if (kfs.isEmpty()) {
                            ok(call, JSONObject().put("ok", false).put("error", "no_saved_photo_keyframes").toString())
                        } else {
                            val liveBmp = if (arCoreSlam.isRunning) {
                                arCoreSlam.captureLiveBitmap().getOrNull()
                            } else {
                                cameraController.capturePhoto("back", maxEdge = 640, flash = false, annotateOcr = false)
                                    .getOrNull()?.savedPath?.let { BitmapFactory.decodeFile(it) }
                            }
                            if (liveBmp == null) {
                                err(call, "Failed to capture live camera frame for relocalization")
                            } else {
                                val requestedMinScore = args.optDouble("min_score", 0.74).coerceIn(0.3, 0.99)
                                val lowKfFloor = arCoreSlam.runtimeConfig.relocalizeLowKfMinScore
                                val minScore = if (kfs.size < 4) maxOf(requestedMinScore, lowKfFloor) else requestedMinScore
                                val curYaw = if (arCoreSlam.isRunning) arCoreSlam.getCurrentPose().yawDeg else null
                                val maxYawDiff = args.optDouble("max_yaw_diff_deg", 75.0).coerceIn(15.0, 180.0)
                                val scored = try {
                                    kfs.mapNotNull { kf ->
                                        if (curYaw != null && maxYawDiff < 180.0) {
                                            val dy = abs(((kf.yawDeg - curYaw + 540.0) % 360.0) - 180.0)
                                            if (dy > maxYawDiff) return@mapNotNull null
                                        }
                                        val s = computeVisualSimilarity(liveBmp, kf.path)
                                        if (s >= 0.0) kf to s else null
                                    }.sortedByDescending { it.second }
                                } finally {
                                    if (!liveBmp.isRecycled) liveBmp.recycle()
                                }
                                val best = scored.firstOrNull()
                                val didApply = apply && best != null && best.second >= minScore
                                if (didApply && best != null) {
                                    arCoreSlam.reanchorMapPose(best.first.x, best.first.y, best.first.yawDeg)
                                    // Wait briefly (~90ms) so ARCore thread consumes pendingReanchor before returning
                                    if (arCoreSlam.isRunning) delay(90L)
                                }
                                val topArr = JSONArray()
                                for ((kf, sc) in scored.take(5)) {
                                    topArr.put(
                                        JSONObject()
                                            .put("id", kf.id)
                                            .put("score", kotlin.math.round(sc * 1000.0) / 1000.0)
                                            .put("x", kf.x)
                                            .put("y", kf.y)
                                            .put("yaw_deg", kf.yawDeg)
                                            .put("tag", kf.tag ?: "")
                                    )
                                }
                                ok(
                                    call,
                                    JSONObject()
                                        .put("ok", best != null)
                                        .put("mode", "visual")
                                        .put("applied", didApply)
                                        .put("min_score", minScore)
                                        .put("best_match", topArr.optJSONObject(0) ?: JSONObject.NULL)
                                        .put("candidates", topArr)
                                        .toString()
                                )
                            }
                        }
                    }
                }

                "slam_start_submap" -> {
                    val alreadySubmap = slamEngine.isSubmapActive()
                    val arPose = if (arCoreSlam.isRunning) arCoreSlam.getCurrentPose() else null
                    // Never overwrite the original main-map hint with submap-local lost_pose coordinates
                    val hintX = when {
                        args.has("hint_x") -> args.optDouble("hint_x")
                        !alreadySubmap -> arPose?.lostX
                        else -> null
                    }
                    val hintY = when {
                        args.has("hint_y") -> args.optDouble("hint_y")
                        !alreadySubmap -> arPose?.lostY
                        else -> null
                    }
                    val res = slamEngine.startSubmap(hintX = hintX, hintY = hintY)
                    // Re-anchor live ARCore to submap local origin (0, 0, 0) & clear localization_lost
                    arCoreSlam.reanchorMapPose(0.0, 0.0, 0.0)
                    if (arCoreSlam.isRunning) delay(90L)
                    ok(call, res.toString())
                }

                "slam_merge_submap" -> {
                    val searchRadius = args.optDouble("search_radius_m", 2.0).coerceIn(0.40, 5.0)
                    val globalSearch = args.optBoolean("global", false)
                    val defaultMinScore = if (globalSearch) 0.74 else 0.65
                    val defaultMinMargin = if (globalSearch) 0.07 else 0.05
                    val minScore = args.optDouble("min_score", defaultMinScore).coerceIn(0.30, 0.99)
                    val minMargin = args.optDouble("min_margin", defaultMinMargin).coerceIn(0.0, 0.50)
                    val visualVerify = args.optBoolean("visual_verify", true)
                    val minVisualScore = args.optDouble("min_visual_score", 0.55).coerceIn(0.20, 0.95)
                    val apply = args.optBoolean("apply", true)

                    // 1. Evaluate 2D SE(2) geometry alignment without mutating yet
                    val mr = slamEngine.mergeSubmap(
                        searchRadiusM = searchRadius,
                        globalSearch = globalSearch,
                        minScore = minScore,
                        minMargin = minMargin,
                        apply = false,
                    )

                    var finalApplied = false
                    var finalReason = mr.reason
                    var mergedPose: Triple<Double, Double, Double>? = null
                    var mergedCells = 0
                    var mergedPhotos = 0
                    var visualPairsChecked = 0
                    var bestVisualScore: Double? = null

                    // 2. If geometry passed, optionally cross-check overlapping photo keyframes visually
                    if (mr.ok && mr.reason == null && mr.best != null) {
                        var visualOk = true
                        if (visualVerify) {
                            val subKfs = slamEngine.getPhotoKeyframes().filter { File(it.path).exists() }
                            val mainKfs = slamEngine.getFrozenMainPhotoKeyframes().filter { File(it.path).exists() }
                            if (subKfs.isNotEmpty() && mainKfs.isNotEmpty()) {
                                val rad = Math.toRadians(mr.best.dyawDeg)
                                val cosT = kotlin.math.cos(rad)
                                val sinT = kotlin.math.sin(rad)
                                val candidatePairs = ArrayList<Triple<jp.espresso3389.methings.device.MiniSlamEngine.SpatialPhotoKeyframe, jp.espresso3389.methings.device.MiniSlamEngine.SpatialPhotoKeyframe, Double>>()
                                for (sk in subKfs) {
                                    val mx = sk.x * cosT + sk.y * sinT + mr.best.dx
                                    val my = -sk.x * sinT + sk.y * cosT + mr.best.dy
                                    val myaw = ((sk.yawDeg + mr.best.dyawDeg) % 360.0 + 360.0) % 360.0
                                    for (mk in mainKfs) {
                                        val d = kotlin.math.hypot(mx - mk.x, my - mk.y)
                                        val dy = abs(((myaw - mk.yawDeg + 540.0) % 360.0) - 180.0)
                                        if (d <= 0.85 && dy <= 45.0) {
                                            candidatePairs.add(Triple(sk, mk, d + dy / 90.0))
                                        }
                                    }
                                }
                                candidatePairs.sortBy { it.third }
                                var maxSim = -1.0
                                for ((sk, mk, _) in candidatePairs.take(6)) {
                                    val subBmp = BitmapFactory.decodeFile(sk.path) ?: continue
                                    try {
                                        val sim = computeVisualSimilarity(subBmp, mk.path)
                                        if (sim >= 0.0) {
                                            visualPairsChecked++
                                            if (sim > maxSim) maxSim = sim
                                        }
                                    } finally {
                                        if (!subBmp.isRecycled) subBmp.recycle()
                                    }
                                }
                                if (visualPairsChecked > 0) {
                                    bestVisualScore = kotlin.math.round(maxSim * 1000.0) / 1000.0
                                    if (maxSim < minVisualScore) {
                                        visualOk = false
                                        finalReason = "visual_crosscheck_failed (best_sim=$bestVisualScore < $minVisualScore over $visualPairsChecked pairs)"
                                    }
                                }
                            }
                        }

                        if (apply && visualOk) {
                            val appliedRes = slamEngine.applySubmapMerge(mr.best.dx, mr.best.dy, mr.best.dyawDeg)
                            if (appliedRes != null) {
                                finalApplied = true
                                mergedPose = appliedRes.first
                                mergedCells = appliedRes.second
                                mergedPhotos = appliedRes.third
                                arCoreSlam.reanchorMapPose(mergedPose.first, mergedPose.second, mergedPose.third)
                                if (arCoreSlam.isRunning) delay(90L)
                            }
                        }
                    }

                    val topArr = JSONArray()
                    for (c in mr.topCandidates) {
                        topArr.put(
                            JSONObject()
                                .put("dx", c.dx)
                                .put("dy", c.dy)
                                .put("dyaw_deg", c.dyawDeg)
                                .put("score", c.score)
                        )
                    }
                    ok(
                        call,
                        JSONObject().apply {
                            put("ok", mr.ok)
                            put("applied", finalApplied)
                            if (mr.submapId != null) put("submap_id", mr.submapId)
                            put("global", globalSearch)
                            put("min_score", minScore)
                            put("min_margin", minMargin)
                            put("score", mr.best?.score ?: 0.0)
                            put("margin", mr.margin)
                            put("submap_obstacles", mr.submapObstacles)
                            put("submap_free", mr.submapFree)
                            put("matched_obstacles", mr.matchedObstacles)
                            put("free_overlap_ratio", mr.freeOverlapRatio)
                            put("visual_verify", visualVerify)
                            put("visual_pairs_checked", visualPairsChecked)
                            if (bestVisualScore != null) put("visual_score", bestVisualScore)
                            if (mr.best != null) {
                                put(
                                    "transform",
                                    JSONObject()
                                        .put("dx", mr.best.dx)
                                        .put("dy", mr.best.dy)
                                        .put("dyaw_deg", mr.best.dyawDeg)
                                )
                            }
                            if (mergedPose != null) {
                                put(
                                    "merged_pose",
                                    JSONObject()
                                        .put("x", mergedPose.first)
                                        .put("y", mergedPose.second)
                                        .put("yaw_deg", mergedPose.third)
                                )
                                put("merged_cells", mergedCells)
                                put("merged_photos", mergedPhotos)
                            }
                            if (finalReason != null) put("reason", finalReason)
                            put("candidates", topArr)
                        }.toString()
                    )
                }

                "slam_discard_submap" -> {
                    val res = slamEngine.discardSubmap()
                    if (res.optBoolean("ok", false)) {
                        val (rx, ry, ryaw) = slamEngine.getCurrentPoseTriple()
                        arCoreSlam.reanchorMapPose(rx, ry, ryaw)
                        if (arCoreSlam.isRunning) delay(90L)
                    }
                    ok(call, res.toString())
                }

                "slam_undo_merge" -> {
                    val res = slamEngine.undoLastMerge()
                    if (res.optBoolean("ok", false)) {
                        val (rx, ry, ryaw) = slamEngine.getCurrentPoseTriple()
                        arCoreSlam.reanchorMapPose(rx, ry, ryaw)
                        if (arCoreSlam.isRunning) delay(90L)
                    }
                    ok(call, res.toString())
                }

                "slam_map" -> {
                    if (arCoreSlam.isRunning) {
                        val arPose = arCoreSlam.getCurrentPose()
                        if (arPose.trackingState == "TRACKING" && !arPose.poseJumped) {
                            slamEngine.updateHeading(arPose.yawDeg)
                        }
                    }
                    val sizePx = args.optInt("size_px", 640)
                    val (b64, path) = slamEngine.renderMapJpeg(context.cacheDir, sizePx)
                    val out = slamEngine.getStatus().put("saved_path", path)
                    ToolResult(
                        toolCallId = call.id,
                        toolName = call.name,
                        text = out.toString(),
                        imageBase64Jpeg = b64,
                    )
                }

                "ar_slam_start" -> {
                    val resetMap = args.optBoolean("reset_map", true)
                    val res = arCoreSlam.start(resetMap = resetMap)
                    res.fold(
                        onSuccess = { json -> ok(call, json.toString()) },
                        onFailure = { err(call, it.message ?: "Failed to start ARCore SLAM") }
                    )
                }

                "ar_slam_state" -> {
                    ok(call, arCoreSlam.getStateSnapshot().toString())
                }

                "ar_slam_stop" -> {
                    arCoreSlam.stop()
                    ok(call, JSONObject().put("stopped", true).toString())
                }

                "ar_slam_config" -> {
                    ok(call, arCoreSlam.updateRuntimeConfig(args).toString())
                }

                "sensor_list" -> {
                    val sensors = sensorController.listSensors()
                    val arr = JSONArray()
                    for (s in sensors) {
                        arr.put(JSONObject().put("key", s.key).put("name", s.name).put("vendor", s.vendor))
                    }
                    ok(call, JSONObject().put("count", sensors.size).put("sensors", arr).toString())
                }

                "sensor_read" -> {
                    val raw = args.optString("sensors", "").trim()
                    val keys = if (raw.isEmpty()) null else raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                    val data = sensorController.readSensors(keys)
                    ok(call, data.toString())
                }

                "location_get" -> {
                    val res = sensorController.getLocation()
                    res.fold(
                        onSuccess = { loc -> ok(call, loc.toString()) },
                        onFailure = { err(call, it.message ?: "Location failed") }
                    )
                }

                "ui_type" -> {
                    val svc = AgentAccessibilityService.instance.value
                        ?: return err(call, "Accessibility Service is not enabled.")
                    checkA11yAccess(svc, toolName = "ui_type", isAction = true)?.let { return err(call, it) }
                    val policy = accessibilityPolicyStore.policy.value
                    val res = svc.typeTextEnhanced(
                        text = args.getString("text"),
                        index = if (args.has("index")) args.getInt("index") else null,
                        target = args.optString("target", "").trim().takeIf { it.isNotEmpty() },
                        clear = args.optBoolean("clear", false),
                        waitMs = args.optLong("wait_ms", 0L).coerceIn(0L, 10_000L),
                        protectPasswords = policy.protectPasswords,
                    )
                    if (!res.typed) {
                        err(call, res.error ?: "Failed to set text")
                    } else {
                        ok(call, JSONObject().put("typed", true).toString())
                    }
                }

                "ui_global_action" -> {
                    val svc = AgentAccessibilityService.instance.value
                        ?: return err(call, "Accessibility Service is not enabled.")
                    checkA11yAccess(svc, toolName = "ui_global_action", isAction = true)?.let { return err(call, it) }
                    val action = args.getString("action")
                    val success = svc.performNamedGlobalAction(action)
                    ok(call, JSONObject().put("performed", success).put("action", action).toString())
                }

                "app_launch" -> {
                    val pkg = args.getString("package_name")
                    val intent = context.packageManager.getLaunchIntentForPackage(pkg)
                        ?: return err(call, "No launchable activity found for package '$pkg'")
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(intent)
                    ok(call, JSONObject().put("launched", pkg).toString())
                }

                "app_list" -> {
                    val query = args.optString("query", "").trim().lowercase()
                    val pm = context.packageManager
                    val launchIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                    val resolved = pm.queryIntentActivities(launchIntent, 0)
                    val arr = JSONArray()
                    for (ri in resolved) {
                        val pkg = ri.activityInfo.packageName
                        val label = ri.loadLabel(pm).toString()
                        if (query.isEmpty() || pkg.lowercase().contains(query) || label.lowercase().contains(query)) {
                            arr.put(JSONObject().put("label", label).put("package", pkg))
                        }
                        if (arr.length() >= 80) break
                    }
                    ok(call, JSONObject().put("count", arr.length()).put("apps", arr).toString())
                }

                "notifications_list" -> {
                    val listener = AgentNotificationListener.instance.value
                        ?: return err(call, "Notification Listener is not enabled. Ask the user to enable it in the Device tab.")
                    val items = listener.getCurrentNotifications()
                    val arr = JSONArray()
                    for (n in items.take(30)) {
                        arr.put(JSONObject().apply {
                            put("package", n.packageName)
                            put("title", n.title)
                            put("text", n.text)
                            put("post_time_ms", n.postTimeMs)
                        })
                    }
                    ok(call, JSONObject().put("count", arr.length()).put("notifications", arr).toString())
                }

                "run_script" -> {
                    val code = args.getString("code")
                    val timeoutMs = args.optLong("timeout_ms", 120_000L).coerceIn(1_000L, 300_000L)
                    val res = scriptEngine.execute(
                        code = code,
                        timeoutMs = timeoutMs,
                        cacheDir = context.cacheDir,
                        libDir = jsLibDir,
                        onToolCall = { innerCall -> execute(innerCall) },
                        onAskAi = { prompt, imgBase64, includeRef ->
                            askFastVision(prompt, imgBase64, includeRef)
                        },
                    )
                    val out = JSONObject().apply {
                        put("ok", res.ok)
                        if (res.returnValue.isNotBlank()) put("return_value", res.returnValue)
                        put("tool_calls_count", res.toolCallsCount)
                        put("ai_callbacks_count", res.aiCallbacksCount)
                        put("logs", JSONArray(res.logs))
                        if (res.error != null) put("error", res.error)
                    }
                    ToolResult(
                        toolCallId = call.id,
                        toolName = call.name,
                        text = out.toString(),
                        imageBase64Jpeg = res.lastImageBase64Jpeg,
                        isError = !res.ok,
                    )
                }

                "memory_save" -> {
                    val key = args.getString("key")
                    val value = args.getString("value")
                    val saved = memoryStore.save(key, value)
                    ok(call, JSONObject().put("saved", true).put("key", saved.key).put("value", saved.value).toString())
                }

                "memory_delete" -> {
                    val key = args.getString("key")
                    val deleted = memoryStore.delete(key)
                    ok(call, JSONObject().put("deleted", deleted).put("key", key).toString())
                }

                "memory_list" -> {
                    val items = memoryStore.items.value
                    val arr = JSONArray()
                    for (m in items) {
                        arr.put(JSONObject().put("key", m.key).put("value", m.value))
                    }
                    ok(call, JSONObject().put("count", items.size).put("memories", arr).toString())
                }

                "attachment_get" -> {
                    val reqUrl = args.optString("url", "").trim()
                    val reqFilename = args.optString("filename", "").trim()
                    val shared = SharedFiles(context)
                    var targetMedia: MediaAttachment? = null
                    if (reqUrl.startsWith("/files/")) {
                        val safeName = reqUrl.removePrefix("/files/").substringAfterLast('/')
                        val f = shared.find(safeName)
                        if (f != null) {
                            val dispName = reqFilename.ifBlank { safeName.substringAfter('_', safeName) }
                            val mime = guessAttachmentMime(dispName)
                            val kind = mediaKindFromMime(mime)
                            targetMedia = MediaAttachment(f, dispName, mime, "/files/$safeName", kind)
                        }
                    } else if (reqFilename.isNotBlank()) {
                        val hit = shared.list()
                            .filter { it.name == reqFilename || it.name.endsWith("_$reqFilename") }
                            .maxByOrNull { it.lastModified() }
                        if (hit != null) {
                            val mime = guessAttachmentMime(reqFilename)
                            val kind = mediaKindFromMime(mime)
                            targetMedia = MediaAttachment(hit, reqFilename, mime, "/files/${hit.name}", kind)
                        }
                    } else {
                        targetMedia = latestAttachmentFile?.takeIf { it.file.exists() }
                    }

                    val img = referenceImageBase64
                    val txt = latestAttachmentText
                    val name = latestAttachmentName ?: referenceImageName ?: "attachment"
                    when {
                        targetMedia != null -> {
                            val size = targetMedia.file.length()
                            val baseUrl = (localBaseUrlProvider?.invoke() ?: "http://127.0.0.1:33390").trimEnd('/')
                            val downloadUrl = "$baseUrl${targetMedia.url}"
                            val maxInlineBytes = 8L * 1024L * 1024L
                            val b64 = if (size in 1..maxInlineBytes) {
                                android.util.Base64.encodeToString(targetMedia.file.readBytes(), android.util.Base64.NO_WRAP)
                            } else null
                            val meta = JSONObject()
                                .put("ok", true)
                                .put("type", targetMedia.kind)
                                .put("name", targetMedia.filename)
                                .put("mime_type", targetMedia.mimeType)
                                .put("size_bytes", size)
                                .put("url", targetMedia.url)
                                .put("download_url", downloadUrl)
                                .put("inlined_mcp_media", b64 != null)
                                .put(
                                    "hint",
                                    if (b64 != null) {
                                        "Delivered via MCP content block. You can also download the raw file with: curl -fsSL \"$downloadUrl\" -o \"/tmp/${targetMedia.filename}\""
                                    } else {
                                        "File exceeds 8 MB MCP inline limit. Download it directly with: curl -fsSL \"$downloadUrl\" -o \"/tmp/${targetMedia.filename}\""
                                    }
                                )
                                .toString()
                            if (targetMedia.mimeType.startsWith("image/", true) && b64 != null) {
                                ToolResult(
                                    toolCallId = call.id,
                                    toolName = call.name,
                                    text = meta,
                                    imageBase64Jpeg = b64,
                                    mediaMimeType = targetMedia.mimeType,
                                    isError = false,
                                )
                            } else {
                                ToolResult(
                                    toolCallId = call.id,
                                    toolName = call.name,
                                    text = meta,
                                    mediaBase64 = b64,
                                    mediaMimeType = targetMedia.mimeType,
                                    mediaFilename = targetMedia.filename,
                                    mediaUri = "file:///shared_files/${targetMedia.file.name}",
                                    isError = false,
                                )
                            }
                        }
                        !img.isNullOrBlank() -> ToolResult(
                            toolCallId = call.id,
                            toolName = call.name,
                            text = JSONObject()
                                .put("type", "image")
                                .put("name", name)
                                .put("ok", true)
                                .toString(),
                            imageBase64Jpeg = img,
                            isError = false,
                        )
                        !txt.isNullOrBlank() -> ok(
                            call,
                            JSONObject()
                                .put("type", "text")
                                .put("name", name)
                                .put("content", txt)
                                .toString()
                        )
                        else -> ok(call, JSONObject().put("ok", false).put("error", "no_attachment").toString())
                    }
                }

                "device_info" -> {
                    val info = JSONObject().apply {
                        put("manufacturer", Build.MANUFACTURER)
                        put("model", Build.MODEL)
                        put("android_release", Build.VERSION.RELEASE)
                        put("sdk_int", Build.VERSION.SDK_INT)
                        put("accessibility_connected", AgentAccessibilityService.instance.value != null)
                        put("notification_listener_connected", AgentNotificationListener.instance.value != null)
                        put("camera_permission", PermissionHelper.hasAll(context, listOf(Manifest.permission.CAMERA)))
                        put("location_permission", PermissionHelper.hasAll(context, listOf(Manifest.permission.ACCESS_FINE_LOCATION)))
                        put("cameras_detected", cameraController.listCameras().size)
                        put("sensors_detected", sensorController.listSensors().size)
                        put("usb_serial_open", usbSerial.isOpen)
                        put("usb_devices_detected", usbSerial.listDevices().size)
                        put("has_reference_image", referenceImageBase64 != null)
                        val cap = capabilitiesProvider?.invoke()
                        if (cap != null) {
                            cap.optJSONObject("battery")?.let { put("battery", it) }
                            cap.optJSONObject("network")?.let { put("network", it) }
                            cap.optJSONObject("features")?.optJSONObject("wireless_adb")?.let { put("wireless_adb", it) }
                        }
                    }
                    ok(call, info.toString())
                }

                "tts_speak", "tts_stop", "tts_voices", "stt_listen", "stt_start", "stt_status",
                "stt_read", "stt_stop", "stt_transcribe_file", "stt_detect_language", "voice_chat" -> {
                    val safeArgs = if (call.id.startsWith("ext_")) args else JSONObject(args.toString()).apply { remove("ui_initiated") }
                    ok(call, voice.execute(call.name, safeArgs).toString())
                }

                "sleep" -> {
                    val ms = args.getLong("ms").coerceIn(0L, 30_000L)
                    delay(ms)
                    ok(call, JSONObject().put("slept_ms", ms).toString())
                }

                "peer_list" -> {
                    val mesh = peerMeshController ?: return err(call, "me.me peer mesh unavailable")
                    val checkOnline = args.optBoolean("check_online", false)
                    val out = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        if (checkOnline) {
                            for (p in mesh.listPeers()) {
                                mesh.pingPeer(p.id)
                            }
                        }
                        mesh.getStatusJson()
                    }
                    ok(call, out.toString(2))
                }

                "peer_status" -> {
                    val mesh = peerMeshController ?: return err(call, "me.me peer mesh unavailable")
                    val peerRef = args.optString("peer", "").trim()
                    val res = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        mesh.pingPeer(peerRef)
                    }
                    res.fold(
                        onSuccess = { ok(call, it.toString(2)) },
                        onFailure = { err(call, it.message ?: "peer_status failed") },
                    )
                }

                "peer_tool" -> {
                    val mesh = peerMeshController ?: return err(call, "me.me peer mesh unavailable")
                    val peerRef = args.optString("peer", "").trim()
                    val remoteTool = args.optString("tool", "").trim()
                    val remoteArgs = args.optJSONObject("arguments") ?: JSONObject()
                    val timeoutSec = args.optInt("timeout_sec", 60).coerceIn(5, 180)
                    val res = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        mesh.callPeerTool(peerRef, remoteTool, remoteArgs, timeoutSec)
                    }
                    res.fold(
                        onSuccess = { obj ->
                            val imgB64 = obj.optString("image_base64_jpeg", "").trim().takeIf { it.isNotEmpty() }
                            var localSavedPath: String? = null
                            if (imgB64 != null) {
                                runCatching {
                                    val dir = File(context.cacheDir, "captures").apply { mkdirs() }
                                    val outFile = File(dir, "peer_${System.currentTimeMillis()}.jpg")
                                    outFile.writeBytes(android.util.Base64.decode(imgB64, android.util.Base64.DEFAULT))
                                    localSavedPath = outFile.absolutePath
                                }
                                obj.remove("image_base64_jpeg")
                            }
                            if (localSavedPath != null) obj.put("local_saved_path", localSavedPath)
                            val isErr = !obj.optBoolean("ok", true)
                            ToolResult(
                                toolCallId = call.id,
                                toolName = call.name,
                                text = obj.toString(2),
                                imageBase64Jpeg = imgB64,
                                isError = isErr,
                            )
                        },
                        onFailure = { err(call, it.message ?: "peer_tool failed") },
                    )
                }

                "peer_chat" -> {
                    val mesh = peerMeshController ?: return err(call, "me.me peer mesh unavailable")
                    val peerRef = args.optString("peer", "").trim()
                    val prompt = args.optString("prompt", "").trim()
                    val wait = args.optBoolean("wait", true)
                    val timeoutSec = args.optInt("timeout_sec", 90).coerceIn(5, 180)
                    val interrupt = args.optBoolean("interrupt", false)
                    val targetSessionId = args.optString("session_id", "").trim()
                    val writeMode = args.optString("write_mode", "readonly").trim()
                    val res = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        if (wait) {
                            mesh.invokePeerChat(
                                idOrName = peerRef,
                                prompt = prompt,
                                targetSessionId = targetSessionId,
                                writeMode = writeMode,
                                timeoutSec = timeoutSec,
                            )
                        } else {
                            mesh.callPeerChat(peerRef, prompt, false, timeoutSec, interrupt)
                        }
                    }
                    res.fold(
                        onSuccess = { ok(call, it.toString(2)) },
                        onFailure = { err(call, it.message ?: "peer_chat failed") },
                    )
                }

                "peer_file_send" -> {
                    val mesh = peerMeshController ?: return err(call, "me.me peer mesh unavailable")
                    val peerRef = args.optString("peer", "").trim()
                    val path = args.optString("path", "").trim()
                    val f = File(path)
                    val fn = args.optString("filename", "").trim().ifEmpty { f.name }
                    val mime = args.optString("mime_type", "").trim().ifEmpty { guessAttachmentMime(fn) }
                    val res = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        mesh.sendFileToPeer(peerRef, f, fn, mime)
                    }
                    res.fold(
                        onSuccess = { ok(call, it.toString(2)) },
                        onFailure = { err(call, it.message ?: "peer_file_send failed") },
                    )
                }

                else -> err(call, "Unknown tool: ${call.name}")
            }
        } catch (e: Exception) {
            err(call, "${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun formatPhotoResultJson(photo: jp.espresso3389.methings.device.CapturedPhoto): JSONObject {
        val ocrArr = JSONArray()
        for (item in photo.ocrTexts) {
            ocrArr.put(
                JSONObject()
                    .put("text", item.text)
                    .put("cx", item.cx)
                    .put("cy", item.cy)
                    .put("w", item.w)
                    .put("h", item.h)
                    .put("zone", item.zone)
            )
        }
        return JSONObject()
            .put("lens", photo.lens)
            .put("camera_id", photo.cameraId)
            .put("width", photo.width)
            .put("height", photo.height)
            .put("full_resolution", "${photo.fullWidth}x${photo.fullHeight}")
            .put("ocr_count", photo.ocrTexts.size)
            .put("ocr_texts", ocrArr)
            .put("saved_path", photo.savedPath)
            .apply {
                if (photo.motionScore != null) put("motion_score", photo.motionScore)
                if (photo.keyframeId != null) put("keyframe_id", photo.keyframeId)
                if (photo.revisitSimilarity != null) put("revisit_similarity", photo.revisitSimilarity)
                if (photo.matchedKeyframeId != null) put("matched_keyframe_id", photo.matchedKeyframeId)
            }
    }

    private suspend fun askFastVision(
        prompt: String,
        imgBase64: String?,
        includeRef: Boolean = false,
    ): String {
        val base = settingsStore.settings.value
        val refB64 = if (includeRef) referenceImageBase64 else null
        val finalImage = when {
            refB64 != null && imgBase64 != null ->
                cameraController.composeSideBySideComparison(refB64, imgBase64) ?: imgBase64
            refB64 != null -> refB64
            else -> imgBase64
        }
        if (base.apiKey.isNotBlank()) {
            val callbackSettings = base.copy(
                model = base.resolvedFastModel(),
                systemPrompt = "You are a fast, concise vision/decision helper called from inside an autonomous robot/device script. Answer directly and concisely (follow JSON format if requested). If the image shows [TARGET REFERENCE] on the left and [LIVE CAMERA] on the right, compare them carefully. Do not call tools."
            )
            return llmClient.complete(
                settings = callbackSettings,
                messages = listOf(ConversationMessage.User(prompt, finalImage)),
                tools = emptyList(),
            ).text
        }
        val fb = fastVisionFallback
        if (fb != null) {
            return fb(prompt, finalImage)
        }
        return ""
    }

    /**
     * Generic 20Hz closed-loop PID heading drive with real-time hardware safety stops
     * (obstacle clearance, side clearance, 50-100Hz IMU bump, tip-over, pitch warning, silent stall).
     */
    private suspend fun executeMotorPidDrive(call: ToolCall, args: JSONObject): ToolResult {
        if (!usbSerial.isOpen) return err(call, "USB serial not open; call serial_open + motor_pwm_init first.")
        if (!arCoreSlam.isRunning) return err(call, "ARCore SLAM not running; call ar_slam_start first.")

        val targetYaw = args.getDouble("target_yaw_deg")
        val maxDurMs = args.optLong("duration_ms", 3_000L).coerceIn(150L, 15_000L)
        val targetDistM = args.optDouble("distance_m", 3.0).coerceIn(0.05, 10.0)
        val basePwmArg = args.optDouble("base_pwm", 0.70).coerceIn(0.40, 0.90)
        val kp = args.optDouble("kp", 0.028).coerceIn(0.0, 0.12)
        val ki = args.optDouble("ki", 0.0055).coerceIn(0.0, 0.05)
        val kd = args.optDouble("kd", 0.008).coerceIn(0.0, 0.05)
        var trim = args.optDouble("initial_trim", 0.0).coerceIn(-0.45, 0.45)
        val obsStopM = args.optDouble("stop_on_obstacle_m", 0.48).coerceIn(0.0, 2.0)
        val sideStopM = args.optDouble("stop_on_side_m", 0.34).coerceIn(0.0, 1.5)
        val stopOnBump = args.optBoolean("stop_on_bump", true)
        val stopOnTip = args.optBoolean("stop_on_tip", true)
        val driveSign = if (args.optBoolean("reverse", false)) -1.0 else 1.0

        suspend fun mpy(cmd: String) {
            runCatching { withTimeoutOrNull(900L) { microPython.exec(cmd, timeoutMs = 800L) } }
        }
        fun angDelta(from: Double, to: Double): Double = ((to - from + 540.0) % 360.0) - 180.0

        val s0 = arCoreSlam.getCurrentPose()
        var prevX = s0.x; var prevY = s0.y
        var prevErr = angDelta(s0.yawDeg, targetYaw)
        var distAccum = 0.0
        var stopReason = "time"
        var launchTicks = 0
        var wasTurning = false
        var turnTicks = 0
        var turnStartYaw = s0.yawDeg
        val t0 = System.currentTimeMillis()

        try {
            while ((System.currentTimeMillis() - t0) < maxDurMs && distAccum < targetDistM && arCoreSlam.isRunning) {
                val snap = arCoreSlam.getCurrentPose()
                val stepD = hypot(snap.x - prevX, snap.y - prevY)
                if (stepD in 0.002..0.35) distAccum += stepD
                prevX = snap.x; prevY = snap.y

                if (stopOnTip && snap.tippedOver) { stopReason = "tipped_over"; break }
                if (stopOnTip && snap.localizationLost) {
                    stopReason = if (snap.wasTipped) "tipped_over" else "localization_lost"
                    break
                }
                if (stopOnTip && (abs(snap.pitchDeg) > 22.0 || abs(snap.rollDeg) > 24.0)) { stopReason = "pitch_warning"; break }
                if (stopOnBump && snap.bumpDetected) { stopReason = "bump"; break }
                val cMin = snap.centerMinM
                if (obsStopM > 0.0 && cMin != null && cMin < obsStopM) { stopReason = "obstacle"; break }
                if (sideStopM > 0.0 && ((snap.leftMinM != null && snap.leftMinM < sideStopM) || (snap.rightMinM != null && snap.rightMinM < sideStopM))) {
                    stopReason = "side_obstacle"; break
                }
                if (launchTicks >= 5 && snap.fwdSpeedMps < 0.035) { stopReason = "silent_stall"; break }

                val err = angDelta(snap.yawDeg, targetYaw)
                val dErr = err - prevErr
                prevErr = err

                if (abs(err) > 30.0) {
                    if (!wasTurning) {
                        if (launchTicks > 0) { mpy("stop()"); delay(100L) }
                        wasTurning = true; turnTicks = 0; turnStartYaw = snap.yawDeg
                    }
                    turnTicks++
                    val turned = abs(angDelta(turnStartYaw, snap.yawDeg))
                    if (turnTicks >= 14 && turned < 6.0) { stopReason = "turn_stall"; break }
                    val turnPwm = when {
                        turned >= 6.0 -> 0.74
                        turnTicks <= 2 -> 0.72
                        turnTicks <= 5 -> 0.82
                        turnTicks <= 8 -> 0.90
                        else -> 0.96
                    }
                    val dir = if (err > 0) 1.0 else -1.0
                    mpy("drv(${"%.2f".format(turnPwm * dir)},${"%.2f".format(-turnPwm * dir)})")
                    launchTicks = 0
                    delay(110L)
                } else {
                    if (wasTurning) { mpy("stop()"); delay(100L); wasTurning = false; turnTicks = 0 }
                    launchTicks++
                    if (abs(err) > 3.0) trim = (trim + err * ki).coerceIn(-0.45, 0.45)
                    val base = when {
                        launchTicks <= 2 -> (basePwmArg * 0.80).coerceAtLeast(0.52)
                        cMin != null && cMin < 1.0 -> (basePwmArg * 0.88).coerceAtLeast(0.56)
                        else -> basePwmArg
                    }
                    val steer = (err * kp + trim + dErr * kd).coerceIn(-0.55, 0.55)
                    val lPwm = ((base + steer * driveSign).coerceIn(0.0, 0.96)) * driveSign
                    val rPwm = ((base - steer * driveSign).coerceIn(0.0, 0.96)) * driveSign
                    mpy("drv(${"%.2f".format(lPwm)},${"%.2f".format(rPwm)})")
                    delay(120L)
                }
            }
            if (distAccum >= targetDistM && stopReason == "time") stopReason = "distance_reached"
        } finally {
            mpy("stop()")
        }

        val end = arCoreSlam.getCurrentPose()
        return ok(
            call,
            JSONObject().apply {
                put("ok", true)
                put("stop_reason", stopReason)
                put("distance_m", kotlin.math.round(distAccum * 100.0) / 100.0)
                put("duration_ms", System.currentTimeMillis() - t0)
                put("trim", kotlin.math.round(trim * 1000.0) / 1000.0)
                put("pose", end.toJson().getJSONObject("pose"))
                put("clearance", end.toJson().getJSONObject("clearance"))
                put("pose_unreliable", end.poseUnreliable)
                put("localization_lost", end.localizationLost)
                put("was_tipped", end.wasTipped)
                put("recovered_upright", end.recoveredUpright)
            }.toString()
        )
    }

    /**
     * Seeds an editable CommonJS starter module `js_lib/robot.js` if missing,
     * keeping all robot-specific policies (pin calibration, dodge, recovery, auto-labeling) in JS (0s iteration!).
     */
    private fun seedDefaultJsLibs() {
        val robotFile = File(jsLibDir, "robot.js")
        if (robotFile.exists()) return
        runCatching {
            robotFile.writeText(
                """
                // Editable robot control library (load via `const robot = require("robot");` inside run_script)
                const DEFAULT_PINS = { left_fwd: 22, left_rev: 19, right_fwd: 33, right_rev: 23 };
                function angDelta(a, b) { return ((b - a + 540) % 360) - 180; }
                function normYaw(y) { return ((y % 360) + 360) % 360; }

                async function init(opts = {}) {
                  const pins = Object.assign({}, DEFAULT_PINS, opts.pins || {});
                  tool("serial_open", { baud_rate: opts.baud_rate || 115200 });
                  const pwm = tool("motor_pwm_init", pins);
                  const slam = tool("ar_slam_start", { reset_map: Boolean(opts.reset_map) });
                  return { ok: Boolean(pwm.ok && slam.running), pins, slam };
                }

                async function autoCalibrate(candPins = [33, 23, 19, 22]) {
                  tool("serial_open", { baud_rate: 115200 });
                  tool("ar_slam_start", { reset_map: false });
                  const tup = candPins.join(",");
                  tool("mpy_exec", {
                    code: `from machine import Pin, PWM\nimport time\n_CP={p:PWM(Pin(p),freq=500,duty_u16=0) for p in (${'$'}{tup})}\ndef _cs():\n for x in _CP.values(): x.duty_u16(0)\ndef _cp(p):\n _cs(); _CP[p].duty_u16(55000); time.sleep_ms(300); _cs()\n_cs()`
                  });
                  const probes = [];
                  for (const p of candPins) {
                    const s0 = tool("ar_slam_state");
                    tool("mpy_exec", { code: `_cp(${'$'}{p})` });
                    await sleep(240);
                    const s1 = tool("ar_slam_state");
                    const dyaw = angDelta(s0.pose.yaw_deg, s1.pose.yaw_deg);
                    const rad = s0.pose.yaw_deg * Math.PI / 180;
                    const fwd = (s1.pose.x - s0.pose.x) * Math.sin(rad) + (s1.pose.y - s0.pose.y) * Math.cos(rad);
                    probes.push({ pin: p, dyaw, fwd });
                  }
                  const pos = probes.filter(x => x.dyaw > 0).sort((a, b) => b.fwd - a.fwd);
                  const neg = probes.filter(x => x.dyaw <= 0).sort((a, b) => b.fwd - a.fwd);
                  if (pos.length === 2 && neg.length === 2) {
                    const pins = { left_fwd: pos[0].pin, right_rev: pos[1].pin, right_fwd: neg[0].pin, left_rev: neg[1].pin };
                    tool("motor_pwm_init", pins);
                    return { ok: true, pins, probes };
                  }
                  return { ok: false, probes };
                }

                async function waitUpright(maxSec = 90) {
                  tool("mpy_exec", { code: "stop()" });
                  tool("alert_sound", { kind: "tip_over", repeat: 3, volume: 95 });
                  tool("tts_speak", { text: "倒れました。起こしてください。" });
                  let streak = 0;
                  const end = Date.now() + maxSec * 1000;
                  while (Date.now() < end) {
                    await sleep(400);
                    const st = tool("ar_slam_state");
                    if (!st.tipped_over) {
                      if (++streak >= 3) {
                        tool("alert_sound", { kind: "found", repeat: 1, volume: 85 });
                        tool("tts_speak", { text: "ありがとうございます。再開します。" });
                        await sleep(300);
                        return true;
                      }
                    } else streak = 0;
                  }
                  return false;
                }

                async function dodge(st, hasGoal) {
                  tool("mpy_exec", { code: "stop()" }); await sleep(160);
                  tool("mpy_exec", { code: "drv(-0.55,-0.55)" }); await sleep(180);
                  tool("mpy_exec", { code: "drv(-0.66,-0.66)" }); await sleep(240);
                  tool("mpy_exec", { code: "stop()" }); await sleep(140);
                  const l = (st.clearance && st.clearance.left_m) || 1.0;
                  const r = (st.clearance && st.clearance.right_m) || 1.0;
                  const openSign = r >= l ? 1 : -1;
                  return normYaw((st.pose ? st.pose.yaw_deg : 0) + openSign * (hasGoal ? 65 : 75));
                }

                async function driveLeg(opts = {}) {
                  const maxMs = (opts.max_duration_s || 25) * 1000;
                  const targetDist = opts.distance_m || 4.0;
                  const hasGoal = Boolean(opts.photo_keyframe_id || opts.landmark_name || (opts.target_x !== undefined && opts.target_y !== undefined));
                  let trim = 0.0, dist = 0.0, dodges = 0;
                  const t0 = Date.now();
                  let desiredYaw = opts.target_yaw_deg;
                  let detourUntil = 0;
                  while (Date.now() - t0 < maxMs && dist < targetDist) {
                    if (hasGoal && Date.now() >= detourUntil) {
                      const nav = tool("slam_navigate_to", {
                        target_x: opts.target_x, target_y: opts.target_y,
                        landmark_name: opts.landmark_name, photo_keyframe_id: opts.photo_keyframe_id
                      });
                      if (nav.goal_reached) return { ok: true, goal_reached: true, dist, dodges, pose: nav.pose };
                      desiredYaw = nav.target_heading_deg;
                    } else if (desiredYaw === undefined) {
                      const fr = tool("slam_next_frontier", { mode: "far", force_new: false });
                      desiredYaw = fr.target_yaw_deg;
                    }
                    const seg = tool("motor_pid_drive", {
                      target_yaw_deg: desiredYaw, duration_ms: 2500, distance_m: Math.max(0.3, targetDist - dist),
                      initial_trim: trim, reverse: Boolean(opts.reverse_cruise)
                    });
                    dist += seg.distance_m || 0;
                    trim = seg.trim || trim;
                    tool("camera_capture", { max_edge: 640 });
                    if (seg.stop_reason === "tipped_over") {
                      if (!(await waitUpright(90))) return { ok: false, stop_reason: "tipped_over", dist, dodges };
                      continue;
                    }
                    if (["obstacle", "side_obstacle", "bump", "pitch_warning", "silent_stall", "turn_stall"].includes(seg.stop_reason)) {
                      dodges++;
                      desiredYaw = await dodge(seg, hasGoal);
                      if (hasGoal) detourUntil = Date.now() + 1600;
                      if (dodges >= (opts.max_dodges || 10)) return { ok: true, stop_reason: "obstacles", dist, dodges, pose: seg.pose };
                    }
                  }
                  return { ok: true, stop_reason: "done", dist: Math.round(dist * 100) / 100, dodges, pose: tool("ar_slam_state").pose };
                }

                async function autoLabelPhotos(maxPhotos = 6) {
                  const q = tool("slam_query_photos", { limit: 30 });
                  const untagged = (q.photos || []).filter(p => !p.tag).slice(-maxPhotos);
                  if (!untagged.length) return { ok: true, labeled: 0 };
                  tool("camera_stitch", {
                    paths: untagged.map(p => p.path),
                    labels: untagged.map((p, i) => `#${'$'}{i + 1} ${'$'}{p.id}`),
                    columns: untagged.length <= 4 ? 2 : 3, max_edge: 1280
                  });
                  const ans = await ask_ai(`Contact sheet of #1..#${'$'}{untagged.length}. Reply ONLY JSON mapping "#N" to short Japanese furniture/place label (2-6 chars, e.g. ソファ, 棚, イス).`, true, false);
                  const m = ans.match(/\{[\s\S]*\}/);
                  const out = [];
                  if (m) {
                    const obj = JSON.parse(m[0]);
                    untagged.forEach((p, i) => {
                      const lbl = (obj[`#${'$'}{i + 1}`] || obj[`${'$'}{i + 1}`] || "").trim().slice(0, 16);
                      if (lbl) { tool("slam_tag_photo", { keyframe_id: p.id, tag: lbl }); out.push({ id: p.id, tag: lbl }); }
                    });
                  }
                  return { ok: out.length > 0, labeled: out };
                }

                module.exports = { DEFAULT_PINS, init, autoCalibrate, waitUpright, dodge, driveLeg, autoLabelPhotos };
                """.trimIndent(),
                Charsets.UTF_8,
            )
        }
    }

    private suspend fun playAlertTone(kind: String = "emergency", repeat: Int = 2, volume: Int = 90) {
        runCatching {
            val tg = ToneGenerator(AudioManager.STREAM_ALARM, volume.coerceIn(10, 100))
            try {
                when (kind) {
                    "found" -> {
                        repeat(repeat.coerceIn(1, 4)) {
                            tg.startTone(ToneGenerator.TONE_PROP_ACK, 140)
                            delay(220L)
                        }
                    }
                    "beep" -> {
                        repeat(repeat.coerceIn(1, 6)) {
                            tg.startTone(ToneGenerator.TONE_PROP_BEEP, 120)
                            delay(200L)
                        }
                    }
                    "tip_over" -> {
                        repeat(repeat.coerceIn(1, 6)) {
                            tg.startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 220)
                            delay(300L)
                        }
                    }
                    else -> {
                        repeat(repeat.coerceIn(1, 6)) {
                            tg.startTone(ToneGenerator.TONE_CDMA_EMERGENCY_RINGBACK, 350)
                            delay(420L)
                        }
                    }
                }
            } finally {
                tg.release()
            }
        }
    }

    private fun tryAutoLoopClosure(
        liveBmp: Bitmap,
        snap: jp.espresso3389.methings.device.ArSlamSnapshot,
        minScore: Double = 0.85,
    ): JSONObject? {
        val now = System.currentTimeMillis()
        val kfs = slamEngine.getPhotoKeyframes()
            .dropLast(3)
            .filter { (now - it.timestampMs) >= 15_000L && File(it.path).exists() }
        if (kfs.isEmpty()) return null
        var bestKf: MiniSlamEngine.SpatialPhotoKeyframe? = null
        var bestScore = -1.0
        for (kf in kfs) {
            val dy = abs(((kf.yawDeg - snap.yawDeg + 540.0) % 360.0) - 180.0)
            if (dy > 65.0) continue
            val sc = computeVisualSimilarity(liveBmp, kf.path)
            if (sc > bestScore) {
                bestScore = sc
                bestKf = kf
            }
        }
        val matched = bestKf ?: return null
        if (bestScore < minScore) return null
        val driftM = hypot(matched.x - snap.x, matched.y - snap.y)
        if (!snap.poseUnreliable && driftM < 0.35) return null
        if (driftM > 1.5) return null
        arCoreSlam.reanchorMapPose(matched.x, matched.y, matched.yawDeg)
        return JSONObject()
            .put("loop_closed", true)
            .put("matched_keyframe_id", matched.id)
            .put("score", kotlin.math.round(bestScore * 1000.0) / 1000.0)
            .put("drift_corrected_m", kotlin.math.round(driftM * 100.0) / 100.0)
            .put("x", matched.x)
            .put("y", matched.y)
            .put("yaw_deg", matched.yawDeg)
    }

    private fun computeVisualSimilarity(liveBmp: Bitmap, kfPath: String): Double {
        val kfBmp = runCatching { BitmapFactory.decodeFile(kfPath) }.getOrNull() ?: return -1.0
        val w = 32
        val h = 24
        val a = Bitmap.createScaledBitmap(liveBmp, w, h, true)
        val b = Bitmap.createScaledBitmap(kfBmp, w, h, true)
        return try {
            val n = w * h
            val pxA = IntArray(n)
            val pxB = IntArray(n)
            a.getPixels(pxA, 0, w, 0, 0, w, h)
            b.getPixels(pxB, 0, w, 0, 0, w, h)

            val histA = DoubleArray(48)
            val histB = DoubleArray(48)
            val lumA = DoubleArray(n)
            val lumB = DoubleArray(n)
            var meanA = 0.0
            var meanB = 0.0

            for (i in 0 until n) {
                val ca = pxA[i]
                val ra = Color.red(ca); val ga = Color.green(ca); val ba = Color.blue(ca)
                histA[ra ushr 4] += 1.0
                histA[16 + (ga ushr 4)] += 1.0
                histA[32 + (ba ushr 4)] += 1.0
                val la = 0.299 * ra + 0.587 * ga + 0.114 * ba
                lumA[i] = la
                meanA += la

                val cb = pxB[i]
                val rb = Color.red(cb); val gb = Color.green(cb); val bb = Color.blue(cb)
                histB[rb ushr 4] += 1.0
                histB[16 + (gb ushr 4)] += 1.0
                histB[32 + (bb ushr 4)] += 1.0
                val lb = 0.299 * rb + 0.587 * gb + 0.114 * bb
                lumB[i] = lb
                meanB += lb
            }
            meanA /= n
            meanB /= n

            var dotH = 0.0; var normHA = 0.0; var normHB = 0.0
            for (i in 0 until 48) {
                dotH += histA[i] * histB[i]
                normHA += histA[i] * histA[i]
                normHB += histB[i] * histB[i]
            }
            val histSim = if (normHA > 1e-6 && normHB > 1e-6) dotH / (sqrt(normHA) * sqrt(normHB)) else 0.0

            var cov = 0.0; var varA = 0.0; var varB = 0.0
            for (i in 0 until n) {
                val da = lumA[i] - meanA
                val db = lumB[i] - meanB
                cov += da * db
                varA += da * da
                varB += db * db
            }
            val ncc = if (varA > 1e-6 && varB > 1e-6) cov / (sqrt(varA) * sqrt(varB)) else 0.0
            val ncc01 = ((ncc + 1.0) * 0.5).coerceIn(0.0, 1.0)

            (0.5 * histSim + 0.5 * ncc01).coerceIn(0.0, 1.0)
        } finally {
            if (a !== liveBmp && !a.isRecycled) a.recycle()
            if (b !== kfBmp && !b.isRecycled) b.recycle()
            if (!kfBmp.isRecycled) kfBmp.recycle()
        }
    }

    private fun usbEcmStateToJson(st: UsbEcmState): JSONObject = JSONObject().apply {
        put("running", st.running)
        put("phase", st.phase)
        if (st.deviceId != null) put("device_id", st.deviceId)
        put("device_name", st.deviceName)
        put("product_name", st.productName)
        put("vid", st.vid)
        put("pid", st.pid)
        put("local_ip", st.localIp)
        put("prefix_len", st.prefixLen)
        put("gateway_ip", st.gatewayIp)
        put("subnet_route", st.subnetRoute)
        put("host_mac", st.hostMac)
        put("peer_mac", st.peerMac)
        put("via_dhcp", st.viaDhcp)
        put("mtu", st.mtu)
        put("rx_packets", st.rxPackets)
        put("tx_packets", st.txPackets)
        put("rx_bytes", st.rxBytes)
        put("tx_bytes", st.txBytes)
        if (st.lastError.isNotBlank()) put("last_error", st.lastError)
    }

    private fun checkA11yAccess(
        svc: AgentAccessibilityService,
        toolName: String,
        isAction: Boolean,
        isUnlockCall: Boolean = false,
        overrideTargetPackage: String? = null,
    ): String? {
        val pkg = overrideTargetPackage ?: svc.activePackageName()
        val decision = AccessibilityPolicyEvaluator.evaluate(
            policy = accessibilityPolicyStore.policy.value,
            targetPackage = pkg,
            isAction = isAction,
            isKeyguardLocked = svc.isKeyguardLocked(),
            selfPackage = context.packageName,
            isUnlockCall = isUnlockCall,
        )
        return when (decision) {
            AccessDecision.Allowed -> {
                accessibilityPolicyStore.recordCall(toolName, pkg, allowed = true)
                null
            }
            is AccessDecision.Denied -> {
                accessibilityPolicyStore.recordCall(toolName, pkg, allowed = false)
                "[${decision.code}] ${decision.message}"
            }
        }
    }

    private fun parsePointList(arr: JSONArray?): List<Pair<Float, Float>>? {
        if (arr == null || arr.length() < 2) return null
        val out = ArrayList<Pair<Float, Float>>(arr.length())
        for (i in 0 until arr.length()) {
            val pt = arr.optJSONArray(i) ?: return null
            if (pt.length() < 2) return null
            val x = pt.optDouble(0, Double.NaN)
            val y = pt.optDouble(1, Double.NaN)
            if (x.isNaN() || y.isNaN()) return null
            out.add(x.toFloat() to y.toFloat())
        }
        return out
    }

    private suspend fun executeUiBatch(
        call: ToolCall,
        svc: AgentAccessibilityService,
        args: JSONObject,
    ): ToolResult {
        val steps = args.optJSONArray("steps")
            ?: return err(call, "Missing 'steps' array (1..8 steps).")
        if (steps.length() !in 1..8) {
            return err(call, "'steps' must contain between 1 and 8 steps (got ${steps.length()}).")
        }
        val mode = args.optString("mode", "sequence").trim().lowercase()
        val returnTree = args.optBoolean("return_tree", true)
        val policy = accessibilityPolicyStore.policy.value

        if (mode == "parallel") {
            checkA11yAccess(svc, toolName = "ui_batch", isAction = false)?.let { return err(call, it) }
            val stepObjs = (0 until steps.length()).map { steps.optJSONObject(it) ?: JSONObject() }
            val results = coroutineScope {
                stepObjs.mapIndexed { idx, step ->
                    async {
                        val action = step.optString("action", "").trim().lowercase()
                        if (action != "tree") {
                            JSONObject()
                                .put("step", idx)
                                .put("action", action)
                                .put("ok", false)
                                .put("error", "Only read-only action 'tree' is supported in parallel mode.")
                        } else {
                            val opts = UiTreeQueryOptions(
                                maxNodes = step.optInt("max_nodes", 80).coerceIn(10, 300),
                                query = step.optString("query", "").trim().takeIf { it.isNotEmpty() },
                                actionableOnly = step.optBoolean("actionable_only", false),
                                textOnly = step.optBoolean("text_only", false),
                                collapseContainers = step.optBoolean("collapse_containers", true),
                                compact = step.optBoolean("compact", true),
                                redactPasswords = policy.protectPasswords,
                            )
                            val tree = svc.queryUiTree(opts)
                            JSONObject()
                                .put("step", idx)
                                .put("action", "tree")
                                .put("ok", true)
                                .put("output", tree.format(opts))
                        }
                    }
                }.map { it.await() }
            }
            val arr = JSONArray()
            results.forEach { arr.put(it) }
            return ok(call, JSONObject().put("mode", "parallel").put("results", arr).toString())
        }

        val results = JSONArray()
        var failed = false
        for (i in 0 until steps.length()) {
            val step = steps.optJSONObject(i) ?: JSONObject()
            val action = step.optString("action", "").trim().lowercase()
            if (action == "batch" || action == "ui_batch" || action == "unlock" || action == "ui_unlock") {
                results.put(
                    JSONObject()
                        .put("step", i)
                        .put("action", action)
                        .put("ok", false)
                        .put("error", "Action '$action' is not allowed inside ui_batch.")
                )
                failed = true
                break
            }

            val waitFor = step.optString("wait_for", "").trim()
            if (waitFor.isNotEmpty()) {
                checkA11yAccess(svc, toolName = "ui_batch:wait_for", isAction = false)?.let { deny ->
                    results.put(JSONObject().put("step", i).put("action", action).put("ok", false).put("error", deny))
                    failed = true
                    break
                }
                val waitTimeout = step.optLong("wait_ms", 3000L).coerceIn(200L, 10_000L)
                val found = svc.queryUiTree(
                    options = UiTreeQueryOptions(
                        maxNodes = 200,
                        query = waitFor,
                        collapseContainers = false,
                        redactPasswords = policy.protectPasswords,
                    ),
                    waitMs = waitTimeout,
                )
                if (found.elements.isEmpty()) {
                    results.put(
                        JSONObject()
                            .put("step", i)
                            .put("action", action)
                            .put("ok", false)
                            .put("error", "Timed out waiting for '$waitFor'")
                    )
                    failed = true
                    break
                }
            }

            val stepResult = when (action) {
                "wait" -> {
                    val ms = step.optLong("delay_ms", step.optLong("ms", 300L)).coerceIn(0L, 5000L)
                    delay(ms)
                    JSONObject().put("ok", true).put("waited_ms", ms)
                }
                "tree" -> {
                    val deny = checkA11yAccess(svc, toolName = "ui_batch:tree", isAction = false)
                    if (deny != null) {
                        JSONObject().put("ok", false).put("error", deny)
                    } else {
                        val opts = UiTreeQueryOptions(
                            maxNodes = step.optInt("max_nodes", 100).coerceIn(10, 300),
                            query = step.optString("query", "").trim().takeIf { it.isNotEmpty() },
                            actionableOnly = step.optBoolean("actionable_only", false),
                            textOnly = step.optBoolean("text_only", false),
                            collapseContainers = step.optBoolean("collapse_containers", true),
                            compact = step.optBoolean("compact", true),
                            redactPasswords = policy.protectPasswords,
                        )
                        val t = svc.queryUiTree(
                            options = opts,
                            waitMs = step.optLong("wait_ms", 0L),
                            waitForStableMs = step.optLong("wait_for_stable_ms", 0L),
                        )
                        JSONObject().put("ok", true).put("output", t.format(opts))
                    }
                }
                "open_app" -> {
                    val pkg = step.optString("package_name", "").trim()
                    val deny = checkA11yAccess(svc, toolName = "ui_batch:open_app", isAction = true, overrideTargetPackage = pkg.ifEmpty { null })
                    if (deny != null) {
                        JSONObject().put("ok", false).put("error", deny)
                    } else if (pkg.isEmpty()) {
                        JSONObject().put("ok", false).put("error", "Missing package_name")
                    } else {
                        val intent = context.packageManager.getLaunchIntentForPackage(pkg)
                        if (intent == null) {
                            JSONObject().put("ok", false).put("error", "No launchable activity for '$pkg'")
                        } else {
                            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            context.startActivity(intent)
                            JSONObject().put("ok", true).put("launched", pkg)
                        }
                    }
                }
                "tap" -> {
                    val deny = checkA11yAccess(svc, toolName = "ui_batch:tap", isAction = true)
                    if (deny != null) {
                        JSONObject().put("ok", false).put("error", deny)
                    } else {
                        val duration = if (step.has("duration_ms")) {
                            step.optLong("duration_ms", 60L).coerceIn(50L, 2000L)
                        } else if (step.optBoolean("long_press", false)) {
                            600L
                        } else {
                            60L
                        }
                        val allowParent = step.optBoolean("allow_clickable_parent", true)
                        val target = step.optString("target", "").trim()
                        if (step.has("index")) {
                            val okTap = svc.tapNode(step.getInt("index"), duration, allowParent)
                            JSONObject().put("ok", okTap)
                        } else if (target.isNotEmpty()) {
                            val r = svc.tapTarget(
                                target = target,
                                durationMs = duration,
                                allowClickableParent = allowParent,
                                waitMs = step.optLong("wait_ms", 0L),
                                waitForStableMs = step.optLong("wait_for_stable_ms", 0L),
                                redactPasswords = policy.protectPasswords,
                            )
                            JSONObject().put("ok", r.tapped).apply {
                                if (!r.tapped && r.error != null) put("error", r.error)
                            }
                        } else if (step.has("x") && step.has("y")) {
                            val okTap = svc.tap(step.getDouble("x").toFloat(), step.getDouble("y").toFloat(), duration)
                            JSONObject().put("ok", okTap)
                        } else {
                            JSONObject().put("ok", false).put("error", "Provide index, target, or x/y")
                        }
                    }
                }
                "type" -> {
                    val deny = checkA11yAccess(svc, toolName = "ui_batch:type", isAction = true)
                    if (deny != null) {
                        JSONObject().put("ok", false).put("error", deny)
                    } else {
                        val r = svc.typeTextEnhanced(
                            text = step.optString("text", ""),
                            index = if (step.has("index")) step.getInt("index") else null,
                            target = step.optString("target", "").trim().takeIf { it.isNotEmpty() },
                            clear = step.optBoolean("clear", false),
                            waitMs = step.optLong("wait_ms", 0L),
                            protectPasswords = policy.protectPasswords,
                        )
                        JSONObject().put("ok", r.typed).apply {
                            if (!r.typed && r.error != null) put("error", r.error)
                        }
                    }
                }
                "swipe" -> {
                    val deny = checkA11yAccess(svc, toolName = "ui_batch:swipe", isAction = true)
                    if (deny != null) {
                        JSONObject().put("ok", false).put("error", deny)
                    } else {
                        val okSwipe = svc.swipe(
                            x1 = step.optDouble("x1", 0.0).toFloat(),
                            y1 = step.optDouble("y1", 0.0).toFloat(),
                            x2 = step.optDouble("x2", 0.0).toFloat(),
                            y2 = step.optDouble("y2", 0.0).toFloat(),
                            durationMs = step.optLong("duration_ms", 300L),
                        )
                        JSONObject().put("ok", okSwipe)
                    }
                }
                "scroll" -> {
                    val deny = checkA11yAccess(svc, toolName = "ui_batch:scroll", isAction = true)
                    if (deny != null) {
                        JSONObject().put("ok", false).put("error", deny)
                    } else {
                        val dm = context.resources.displayMetrics
                        val w = dm.widthPixels.toFloat()
                        val h = dm.heightPixels.toFloat()
                        val dir = step.optString("direction", "down").lowercase()
                        val (x1, y1, x2, y2) = when (dir) {
                            "up" -> listOf(w * 0.5f, h * 0.25f, w * 0.5f, h * 0.75f)
                            "left" -> listOf(w * 0.2f, h * 0.5f, w * 0.8f, h * 0.5f)
                            "right" -> listOf(w * 0.8f, h * 0.5f, w * 0.2f, h * 0.5f)
                            else -> listOf(w * 0.5f, h * 0.75f, w * 0.5f, h * 0.25f)
                        }
                        val okScroll = svc.swipe(x1, y1, x2, y2, 320L)
                        JSONObject().put("ok", okScroll).put("direction", dir)
                    }
                }
                "gesture" -> {
                    val deny = checkA11yAccess(svc, toolName = "ui_batch:gesture", isAction = true)
                    if (deny != null) {
                        JSONObject().put("ok", false).put("error", deny)
                    } else {
                        val gMode = step.optString("mode", "path").trim().lowercase()
                        val pts = parsePointList(step.optJSONArray("points"))
                        val pts2 = step.optJSONArray("second_points")?.let { parsePointList(it) }
                        if (pts == null || (gMode == "pinch" && pts2 == null)) {
                            JSONObject().put("ok", false).put("error", "Invalid gesture points")
                        } else {
                            val okG = svc.performGesture(
                                mode = gMode,
                                points = pts,
                                secondPoints = pts2,
                                holdMs = step.optLong("hold_ms", 0L),
                                durationMs = step.optLong("duration_ms", 400L),
                            )
                            JSONObject().put("ok", okG)
                        }
                    }
                }
                "global_action" -> {
                    val deny = checkA11yAccess(svc, toolName = "ui_batch:global_action", isAction = true)
                    if (deny != null) {
                        JSONObject().put("ok", false).put("error", deny)
                    } else {
                        val act = step.optString("global_action", step.optString("name", "")).trim()
                        val okAct = svc.performNamedGlobalAction(act)
                        JSONObject().put("ok", okAct).put("global_action", act)
                    }
                }
                else -> JSONObject().put("ok", false).put("error", "Unknown batch action '$action'")
            }

            stepResult.put("step", i).put("action", action)
            results.put(stepResult)
            if (!stepResult.optBoolean("ok", false)) {
                failed = true
                break
            }

            val delayMs = if (action == "wait") 0L else step.optLong("delay_ms", 120L).coerceIn(0L, 3000L)
            if (delayMs > 0L && i < steps.length() - 1) {
                delay(delayMs)
            }
        }

        val resp = JSONObject()
            .put("ok", !failed)
            .put("mode", "sequence")
            .put("completed_steps", results.length())
            .put("total_steps", steps.length())
            .put("results", results)

        if (returnTree) {
            val deny = checkA11yAccess(svc, toolName = "ui_batch:final_tree", isAction = false)
            if (deny == null) {
                val opts = UiTreeQueryOptions(
                    maxNodes = 100,
                    collapseContainers = true,
                    compact = true,
                    redactPasswords = policy.protectPasswords,
                )
                val finalTree = svc.queryUiTree(options = opts, waitForStableMs = 200L)
                resp.put("screen_tree", finalTree.format(opts))
            }
        }
        return if (failed) {
            ToolResult(call.id, call.name, resp.toString(), isError = true)
        } else {
            ok(call, resp.toString())
        }
    }

    private fun ok(call: ToolCall, text: String) = ToolResult(call.id, call.name, text, isError = false)
    private fun err(call: ToolCall, msg: String) = ToolResult(call.id, call.name, JSONObject().put("error", msg).toString(), isError = true)

    private fun tool(
        name: String,
        description: String,
        properties: JSONObject,
        required: List<String> = emptyList(),
    ): ToolSpec {
        val schema = JSONObject().apply {
            put("type", "object")
            put("properties", properties)
            if (required.isNotEmpty()) {
                put("required", JSONArray(required))
            }
        }
        return ToolSpec(name, description, schema)
    }

    private fun obj(vararg pairs: Pair<String, JSONObject>): JSONObject {
        val o = JSONObject()
        for ((k, v) in pairs) o.put(k, v)
        return o
    }

    private fun prop(type: String, description: String): JSONObject =
        JSONObject().put("type", type).put("description", description)
}

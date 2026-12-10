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
import android.speech.tts.TextToSpeech
import java.io.File
import kotlin.math.sqrt
import jp.espresso3389.methings.accessibility.AgentAccessibilityService
import jp.espresso3389.methings.device.ArCoreSlamEngine
import jp.espresso3389.methings.device.CameraController
import jp.espresso3389.methings.device.MiniSlamEngine
import jp.espresso3389.methings.device.PermissionHelper
import jp.espresso3389.methings.device.SensorController
import jp.espresso3389.methings.notification.AgentNotificationListener
import jp.espresso3389.methings.script.ScriptEngine
import jp.espresso3389.methings.usb.MicroPythonClient
import jp.espresso3389.methings.usb.UsbSerialManager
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
    private var tts: TextToSpeech? = null
    @Volatile private var lastCaptureYawDeg: Double? = null
    @Volatile private var referenceImageBase64: String? = null
    @Volatile private var referenceImageName: String? = null
    @Volatile private var latestAttachmentText: String? = null
    @Volatile private var latestAttachmentName: String? = null
    @Volatile private var pinLeftFwd: Int = 22
    @Volatile private var pinLeftRev: Int = 19
    @Volatile private var pinRightFwd: Int = 33
    @Volatile private var pinRightRev: Int = 23
    @Volatile var fastVisionFallback: (suspend (prompt: String, imageBase64Jpeg: String?) -> String)? = null
    val slamEngine = MiniSlamEngine(cellSizeM = 0.12, stateFile = File(context.filesDir, "slam_map_state.json"))
    val arCoreSlam = ArCoreSlamEngine(context, slamEngine)

    fun setReferenceImage(base64Jpeg: String?, name: String? = null) {
        if (!base64Jpeg.isNullOrBlank()) {
            referenceImageBase64 = base64Jpeg
            referenceImageName = name
            latestAttachmentName = name
            latestAttachmentText = null
        }
    }

    fun setLatestAttachmentText(text: String?, name: String? = null) {
        if (!text.isNullOrBlank()) {
            latestAttachmentText = text
            latestAttachmentName = name
        }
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
            "robot_self_test",
            "Run a fast (~2.5s) 4-channel H-bridge motor self-test (left_fwd=G21, left_rev=G19, right_fwd=G23, right_rev=G33) using ARCore/IMU yaw response. Pinpoints loose wires/dead pins, alerts via sound+TTS on fault, and recommends degraded drive mode (e.g. REVERSE_CRUISE_MODE using reverse + front camera!).",
            obj(
                "speak_alert" to prop("boolean", "Speak and beep if a motor channel fault is detected (default true)."),
            ),
        ),
        tool(
            "robot_init",
            "ONE-CALL fast robot initialization (~1.5s): opens USB serial to M5Stack, uploads the MicroPython motor driver (drv/stop + 950ms watchdog), and starts ARCore 6-DoF SLAM (preserving persistent map & pose by default). Set auto_calibrate=true with pins=[33,23,19,22] to automatically discover which pin is left_fwd/left_rev/right_fwd/right_rev via SLAM!",
            obj(
                "reset_map" to prop("boolean", "Whether to clear the persistent 2D SLAM map & keyframes (default false to keep room memory!)."),
                "baud_rate" to prop("integer", "USB serial baud rate (default 115200)."),
                "auto_calibrate" to prop("boolean", "Probe all 4 motor pins via ARCore SLAM (~4s) to auto-detect left_fwd/left_rev/right_fwd/right_rev (default false)."),
                "pins" to prop("array", "Optional 4 GPIO pin numbers for auto_calibrate (default [33, 23, 19, 22])."),
                "left_fwd" to prop("integer", "Optional explicit GPIO for left forward (default 22)."),
                "left_rev" to prop("integer", "Optional explicit GPIO for left reverse (default 19)."),
                "right_fwd" to prop("integer", "Optional explicit GPIO for right forward (default 33)."),
                "right_rev" to prop("integer", "Optional explicit GPIO for right reverse (default 23)."),
            ),
        ),
        tool(
            "robot_drive_leg",
            "Fast native 20Hz continuous driving + smooth heading steering + auto obstacle dodge + periodic geo-tagged 640px keyframe capture + stitched contact sheet returned directly as an MCP image! Supports free exploration (auto-frontier), point-to-point SLAM navigation (target_x/y, landmark_name, photo_keyframe_id), and optional pipelined fast vision target spotting (ask_target).",
            obj(
                "distance_m" to prop("number", "Target travel distance for this leg in meters (default 3.0, or 10.0 when ask_target is set; max 15.0)."),
                "max_duration_s" to prop("number", "Max leg duration in seconds (default 15, or 45 when ask_target is set; max 60)."),
                "target_yaw_deg" to prop("number", "Optional fixed heading to hold in degrees."),
                "target_x" to prop("number", "Optional SLAM destination X in meters (uses BFS obstacle-avoiding navigation)."),
                "target_y" to prop("number", "Optional SLAM destination Y in meters."),
                "landmark_name" to prop("string", "Optional SLAM landmark or photo tag to navigate to."),
                "photo_keyframe_id" to prop("string", "Optional photo keyframe ID (e.g. 'pkf_12') to return to."),
                "capture_interval_ms" to prop("integer", "Interval between 640px keyframe snapshots while driving (default 950ms)."),
                "ask_target" to prop("string", "Optional target description (e.g. 'yellow rabbit plushie') for pipelined background fast-vision spotting; stops immediately if spotted!"),
                "include_reference" to prop("boolean", "When ask_target is set, compare side-by-side with the user's attached reference image (default false)."),
                "reverse_cruise" to prop("boolean", "Degraded-mode driving: cruise in reverse using working REV channels (for REVERSE_CRUISE_MODE when a FWD pin is dead; default false)."),
            ),
        ),
        // --- USB Serial (M5Stack / ESP32 / Arduino / Generic) ---
        tool(
            "serial_list",
            "List connected USB devices and detected USB-Serial drivers (CP210x, CH34x/CH9102, FTDI, ESP32 CDC-ACM).",
            obj(),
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
            "Read the current Android screen's interactive UI elements (indices, labels, bounds, clickable/editable flags).",
            obj(
                "max_nodes" to prop("integer", "Maximum UI nodes to return (default 120)."),
            ),
        ),
        tool(
            "screen_capture",
            "Capture a screenshot of the current Android screen and return it as a vision image.",
            obj(
                "max_edge" to prop("integer", "Max image edge in pixels (default 1080)."),
            ),
        ),
        tool(
            "ui_tap",
            "Tap a UI element by index from the latest screen_tree, or by explicit (x, y) screen coordinates.",
            obj(
                "index" to prop("integer", "Element index from the last screen_tree call."),
                "x" to prop("number", "X coordinate in pixels."),
                "y" to prop("number", "Y coordinate in pixels."),
                "long_press" to prop("boolean", "Hold for 600ms instead of a short tap (default false)."),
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
            "ui_scroll",
            "Scroll the current screen in a direction (down, up, left, right).",
            obj(
                "direction" to prop("string", "Scroll direction: down (default), up, left, or right."),
            ),
        ),
        tool(
            "open_url",
            "Open a URL or Android deep link in the default browser or handling app.",
            obj(
                "url" to prop("string", "URL or URI to open (e.g. https://example.com)."),
            ),
            required = listOf("url"),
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
            "slam_auto_label_photos",
            "Automatically label untagged SLAM photo keyframes with short Japanese place/furniture names (e.g. 'ソファ', 'テレビ', 'トランポリン') in ONE fast-vision batch call so the interactive room map becomes human-readable at a glance.",
            obj(
                "max_photos" to prop("integer", "Max untagged photos to label in one batch (default 6, max 9)."),
            ),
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
            "Re-align ARCore-to-Map pose offset T_map_from_arcore after tip-over, pose jump, or moving the robot while stopped. Supports: (1) auto visual matching of the live camera against saved photo_keyframes, (2) snapping to a specific keyframe_id, or (3) explicit (x, y, yaw_deg).",
            obj(
                "keyframe_id" to prop("string", "Optional keyframe ID to snap map pose to directly."),
                "x" to prop("number", "Optional explicit map X in meters (use with y and yaw_deg)."),
                "y" to prop("number", "Optional explicit map Y in meters."),
                "yaw_deg" to prop("number", "Optional explicit map heading in degrees."),
                "apply" to prop("boolean", "Whether to apply the re-aligned pose immediately (default true)."),
                "min_score" to prop("number", "Minimum visual similarity score [0..1] for auto-relocalization (default 0.62)."),
            ),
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
            "Set text on the currently focused (or first visible) editable text field.",
            obj(
                "text" to prop("string", "Text to enter."),
            ),
            required = listOf("text"),
        ),
        tool(
            "ui_global_action",
            "Perform a global Android navigation action.",
            obj(
                "action" to prop("string", "One of: back, home, recents, notifications, quick_settings."),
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
            "Retrieve the latest image or text file attached by the user in chat directly via MCP (returns the image as an MCP image content block or text content — no local filesystem path needed).",
            obj(),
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
        tool(
            "tts_speak",
            "Speak text aloud through the Android device speaker using Text-To-Speech.",
            obj(
                "text" to prop("string", "Text to speak."),
            ),
            required = listOf("text"),
        ),
        tool(
            "sleep",
            "Pause execution for a given number of milliseconds (e.g. while waiting for an app or microcontroller to settle).",
            obj(
                "ms" to prop("integer", "Milliseconds to sleep (max 30000)."),
            ),
            required = listOf("ms"),
        ),
    )

    suspend fun execute(call: ToolCall): ToolResult {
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

                "robot_self_test" -> {
                    executeRobotSelfTest(call, args)
                }

                "robot_init" -> {
                    val resetMap = args.optBoolean("reset_map", false)
                    val baud = args.optInt("baud_rate", 115200)
                    val autoCal = args.optBoolean("auto_calibrate", false)
                    if (args.has("left_fwd")) pinLeftFwd = args.optInt("left_fwd", pinLeftFwd)
                    if (args.has("left_rev")) pinLeftRev = args.optInt("left_rev", pinLeftRev)
                    if (args.has("right_fwd")) pinRightFwd = args.optInt("right_fwd", pinRightFwd)
                    if (args.has("right_rev")) pinRightRev = args.optInt("right_rev", pinRightRev)

                    val serialErr = if (!usbSerial.isOpen) {
                        usbSerial.open(deviceId = null, baudRate = baud, dtr = false, rts = false).exceptionOrNull()?.message
                    } else null
                    val slamRes = arCoreSlam.start(resetMap = resetMap, waitLockMs = 3_000L)

                    var calReport: JSONObject? = null
                    if (autoCal && usbSerial.isOpen && arCoreSlam.isRunning) {
                        val candPins = mutableListOf<Int>()
                        args.optJSONArray("pins")?.let { arr ->
                            for (i in 0 until arr.length()) {
                                val p = arr.optInt(i, -1)
                                if (p >= 0 && p !in candPins) candPins.add(p)
                            }
                        }
                        if (candPins.size != 4) {
                            candPins.clear()
                            candPins.addAll(listOf(33, 23, 19, 22))
                        }
                        calReport = autoCalibrateFourPins(candPins)
                    }

                    val mpyDriverCode = """
                        from machine import Pin, PWM, Timer
                        _wd = Timer(0)
                        _lf = PWM(Pin($pinLeftFwd), freq=500); _lr = PWM(Pin($pinLeftRev), freq=500)
                        _rf = PWM(Pin($pinRightFwd), freq=500); _rr = PWM(Pin($pinRightRev), freq=500)
                        def stop(_=None):
                            for p in (_lf, _lr, _rf, _rr): p.duty_u16(0)
                        def drv(l, r, wd_ms=950):
                            l = max(-1.0, min(1.0, float(l))); r = max(-1.0, min(1.0, float(r)))
                            _lf.duty_u16(int(l*65535) if l>0 else 0); _lr.duty_u16(int(-l*65535) if l<0 else 0)
                            _rf.duty_u16(int(r*65535) if r>0 else 0); _rr.duty_u16(int(-r*65535) if r<0 else 0)
                            _wd.init(period=int(wd_ms), mode=Timer.ONE_SHOT, callback=stop)
                        stop()
                        print("ROBOT_READY")
                    """.trimIndent()
                    val mpyRes = if (usbSerial.isOpen) {
                        runCatching { microPython.exec(mpyDriverCode, timeoutMs = 4_000L) }.getOrNull()
                    } else null
                    val out = JSONObject().apply {
                        put("ok", usbSerial.isOpen && slamRes.isSuccess)
                        put("serial_open", usbSerial.isOpen)
                        if (serialErr != null) put("serial_error", serialErr)
                        put("mpy_driver_ready", mpyRes?.stdout?.contains("ROBOT_READY") == true)
                        put(
                            "pins",
                            JSONObject()
                                .put("left_fwd", pinLeftFwd)
                                .put("left_rev", pinLeftRev)
                                .put("right_fwd", pinRightFwd)
                                .put("right_rev", pinRightRev)
                        )
                        if (calReport != null) put("calibration", calReport)
                        put("slam_running", arCoreSlam.isRunning)
                        slamRes.getOrNull()?.let { put("slam", it) }
                        slamRes.exceptionOrNull()?.let { put("slam_error", it.message) }
                        val st = slamEngine.getStatus()
                        put("photo_keyframes_count", st.optInt("photo_keyframes_count", 0))
                        put("landmarks", st.optJSONArray("landmarks") ?: JSONArray())
                    }
                    ok(call, out.toString())
                }

                "robot_drive_leg" -> {
                    executeRobotDriveLeg(call, args)
                }

                "serial_list" -> {
                    val devices = usbSerial.listDevices()
                    val arr = JSONArray()
                    for (d in devices) {
                        arr.put(JSONObject().apply {
                            put("device_id", d.deviceId)
                            put("device_name", d.deviceName)
                            put("vid", "0x${d.vendorId.toString(16)}")
                            put("pid", "0x${d.productId.toString(16)}")
                            put("product_name", d.productName ?: "")
                            put("manufacturer", d.manufacturerName ?: "")
                            put("driver", d.driverName ?: "unsupported")
                            put("has_permission", d.hasPermission)
                        })
                    }
                    ok(call, JSONObject().put("count", devices.size).put("devices", arr).toString())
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
                    usbSerial.close()
                    ok(call, JSONObject().put("status", "closed").toString())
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
                    val maxNodes = args.optInt("max_nodes", 120).coerceIn(10, 300)
                    val snap = svc.dumpUiTree(maxNodes)
                    ok(call, snap.toCompactText())
                }

                "screen_capture" -> {
                    val svc = AgentAccessibilityService.instance.value
                        ?: return err(call, "Accessibility Service is not enabled. Ask the user to enable it in the Device tab.")
                    val maxEdge = args.optInt("max_edge", 1080).coerceIn(360, 1920)
                    val res = svc.captureScreenshotBase64(maxEdge = maxEdge)
                    res.fold(
                        onSuccess = { b64 ->
                            ToolResult(
                                toolCallId = call.id,
                                toolName = call.name,
                                text = "Screenshot captured (JPEG, max_edge=$maxEdge).",
                                imageBase64Jpeg = b64,
                            )
                        },
                        onFailure = { err(call, it.message ?: "Screenshot failed") }
                    )
                }

                "ui_tap" -> {
                    val svc = AgentAccessibilityService.instance.value
                        ?: return err(call, "Accessibility Service is not enabled.")
                    val longPress = args.optBoolean("long_press", false)
                    val duration = if (longPress) 600L else 60L
                    val success = if (args.has("index")) {
                        svc.tapNode(args.getInt("index"))
                    } else if (args.has("x") && args.has("y")) {
                        svc.tap(args.getDouble("x").toFloat(), args.getDouble("y").toFloat(), duration)
                    } else {
                        return err(call, "Provide either 'index' or both 'x' and 'y'.")
                    }
                    ok(call, JSONObject().put("tapped", success).toString())
                }

                "ui_swipe" -> {
                    val svc = AgentAccessibilityService.instance.value
                        ?: return err(call, "Accessibility Service is not enabled.")
                    val success = svc.swipe(
                        x1 = args.getDouble("x1").toFloat(),
                        y1 = args.getDouble("y1").toFloat(),
                        x2 = args.getDouble("x2").toFloat(),
                        y2 = args.getDouble("y2").toFloat(),
                        durationMs = args.optLong("duration_ms", 300L),
                    )
                    ok(call, JSONObject().put("swiped", success).toString())
                }

                "ui_scroll" -> {
                    val svc = AgentAccessibilityService.instance.value
                        ?: return err(call, "Accessibility Service is not enabled.")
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

                "open_url" -> {
                    val url = args.getString("url").trim()
                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(intent)
                    ok(call, JSONObject().put("opened", url).toString())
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

                "camera_capture" -> {
                    val lens = args.optString("lens", "back")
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
                            if (savedPath.isNotBlank() && (arPose == null || !arPose.poseUnreliable)) {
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
                    val yaw = sensorController.readHeadingYawDeg() ?: 0.0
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
                    val yaw = if (args.has("yaw_deg")) args.optDouble("yaw_deg")
                    else sensorController.readHeadingYawDeg() ?: lastCaptureYawDeg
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
                    sensorController.readHeadingYawDeg()?.let { slamEngine.updateHeading(it) }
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

                "slam_auto_label_photos" -> {
                    val maxN = args.optInt("max_photos", 6).coerceIn(1, 9)
                    val untagged = slamEngine.getPhotoKeyframes()
                        .filter { it.tag.isNullOrBlank() && File(it.path).exists() }
                        .takeLast(maxN)
                    if (untagged.isEmpty()) {
                        ok(call, JSONObject().put("ok", true).put("labeled", 0).put("message", "No untagged keyframes").toString())
                    } else {
                        val paths = untagged.map { it.path }
                        val labels = untagged.mapIndexed { idx, kf -> "#${idx + 1} ${kf.id}" }
                        val stitched = cameraController.stitchPhotos(paths, labels, columns = if (paths.size <= 4) 2 else 3, maxEdge = 1280).getOrNull()
                        if (stitched == null) {
                            err(call, "Failed to stitch keyframes for auto-labeling")
                        } else {
                            val prompt = "This image is a contact sheet of room photos labeled #1..#${paths.size}. For each tile, give a very short Japanese furniture/landmark label (2-6 chars, e.g. ソファ, テレビ, ゴミ箱, ランドセル, 棚, 廊下, テーブル, イス). Reply ONLY valid JSON object mapping tile number to label, e.g. {\"#1\":\"ソファ\",\"#2\":\"棚\"}."
                            val raw = runCatching { askFastVision(prompt, stitched.jpegBase64, false) }.getOrDefault("")
                            val jsonStr = Regex("\\{[\\s\\S]*\\}").find(raw)?.value
                            val labeledArr = JSONArray()
                            if (jsonStr != null) {
                                runCatching {
                                    val mapObj = JSONObject(jsonStr)
                                    for ((idx, kf) in untagged.withIndex()) {
                                        val key = "#${idx + 1}"
                                        val lbl = mapObj.optString(key, "").trim()
                                            .ifEmpty { mapObj.optString("${idx + 1}", "").trim() }
                                            .take(16)
                                        if (lbl.isNotEmpty()) {
                                            slamEngine.tagPhotoKeyframe(kf.id, lbl)
                                            labeledArr.put(JSONObject().put("id", kf.id).put("tag", lbl).put("x", kf.x).put("y", kf.y))
                                        }
                                    }
                                }
                            }
                            ok(
                                call,
                                JSONObject()
                                    .put("ok", labeledArr.length() > 0)
                                    .put("labeled_count", labeledArr.length())
                                    .put("labeled", labeledArr)
                                    .put("raw_response", raw.take(300))
                                    .toString()
                            )
                        }
                    }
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
                        if (apply) arCoreSlam.reanchorMapPose(rx, ry, ryaw)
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
                            if (apply) arCoreSlam.reanchorMapPose(kf.x, kf.y, kf.yawDeg)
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
                                val minScore = args.optDouble("min_score", 0.74).coerceIn(0.3, 0.99)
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

                "slam_map" -> {
                    sensorController.readHeadingYawDeg()?.let { slamEngine.updateHeading(it) }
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
                    val success = svc.typeText(args.getString("text"))
                    ok(call, JSONObject().put("typed", success).toString())
                }

                "ui_global_action" -> {
                    val svc = AgentAccessibilityService.instance.value
                        ?: return err(call, "Accessibility Service is not enabled.")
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
                    val img = referenceImageBase64
                    val txt = latestAttachmentText
                    val name = latestAttachmentName ?: referenceImageName ?: "attachment"
                    when {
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
                    }
                    ok(call, info.toString())
                }

                "tts_speak" -> {
                    val text = args.getString("text")
                    speakText(text)
                    ok(call, JSONObject().put("spoken", text).toString())
                }

                "sleep" -> {
                    val ms = args.getLong("ms").coerceIn(0L, 30_000L)
                    delay(ms)
                    ok(call, JSONObject().put("slept_ms", ms).toString())
                }

                else -> err(call, "Unknown tool: ${call.name}")
            }
        } catch (e: Exception) {
            err(call, "${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun speakText(text: String) {
        val engine = tts
        if (engine != null) {
            engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, "methings_tts")
        } else {
            tts = TextToSpeech(context) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "methings_tts")
                }
            }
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

    private suspend fun executeRobotDriveLeg(call: ToolCall, args: JSONObject): ToolResult = coroutineScope {
        if (!usbSerial.isOpen) return@coroutineScope err(call, "USB serial not open; call robot_init first.")
        if (!arCoreSlam.isRunning) return@coroutineScope err(call, "ARCore SLAM not running; call robot_init first.")

        val askTarget = args.optString("ask_target", "").trim().takeIf { it.isNotEmpty() }
        val targetDistM = args.optDouble("distance_m", if (askTarget != null) 10.0 else 3.0).coerceIn(0.2, 15.0)
        val maxDurMs = (args.optDouble("max_duration_s", if (askTarget != null) 45.0 else 15.0).coerceIn(2.0, 60.0) * 1000.0).toLong()
        val fixedYaw = if (args.has("target_yaw_deg")) args.optDouble("target_yaw_deg") else null
        val navX = if (args.has("target_x")) args.optDouble("target_x") else null
        val navY = if (args.has("target_y")) args.optDouble("target_y") else null
        val navLm = args.optString("landmark_name", "").takeIf { it.isNotBlank() }
        val navKf = args.optString("photo_keyframe_id", "").takeIf { it.isNotBlank() }
        val hasNavTarget = (navX != null && navY != null) || navLm != null || navKf != null
        val captureIntervalMs = args.optLong("capture_interval_ms", 950L).coerceIn(450L, 4_000L)
        val includeRef = args.optBoolean("include_reference", false)
        val reverseCruise = args.optBoolean("reverse_cruise", false)
        val driveSign = if (reverseCruise) -1.0 else 1.0
        val maxDodges = if (askTarget != null) 14 else if (hasNavTarget) 10 else 6

        suspend fun mpy(cmd: String) {
            runCatching { withTimeoutOrNull(900L) { microPython.exec(cmd, timeoutMs = 800L) } }
        }
        fun normYaw(d: Double): Double = ((d % 360.0) + 360.0) % 360.0
        fun angDelta(from: Double, to: Double): Double = ((to - from + 540.0) % 360.0) - 180.0

        val startPose = arCoreSlam.getCurrentPose()
        var prevX = startPose.x
        var prevY = startPose.y
        var distAccum = 0.0
        var stopReason = "time"
        var dodgeCount = 0
        var goalReached = false
        var spottedResult: String? = null
        var visionJob: kotlinx.coroutines.Deferred<String>? = null
        var lastVisionIdx = 0

        val framePaths = mutableListOf<String>()
        val frameLabels = mutableListOf<String>()
        val frameMeta = JSONArray()
        var lastCapMs = 0L

        // Resolve initial desired heading
        var desiredYaw: Double = fixedYaw ?: if (hasNavTarget) {
            val nav = slamEngine.navigateTo(navX, navY, null, navLm, navKf)
            if (nav.optBoolean("goal_reached", false)) {
                goalReached = true
                stopReason = "goal_reached"
            }
            nav.optDouble("target_heading_deg", startPose.yawDeg)
        } else {
            val fr = slamEngine.suggestFrontier(far = true, forceNew = false)
            fr.optDouble("target_yaw_deg", startPose.yawDeg)
        }

        var t0 = System.currentTimeMillis()
        var launchTicks = 0
        var lowSpeedTicks = 0
        var detourUntilMs = 0L
        var wasTurning = false
        var turnTicks = 0
        var turnStartYaw = startPose.yawDeg
        var steerTrim = 0.0
        var tipRecoveries = 0
        try {
            while (!goalReached && (System.currentTimeMillis() - t0) < maxDurMs && distAccum < targetDistM && arCoreSlam.isRunning) {
                val snap = arCoreSlam.getCurrentPose()
                if (snap.tippedOver) {
                    mpy("stop()")
                    playAlertTone("tip_over", repeat = 3, volume = 95)
                    runCatching { speakText("倒れました。起こしてください。") }
                    val pauseStart = System.currentTimeMillis()
                    var uprightStreak = 0
                    val waitDeadline = pauseStart + 90_000L
                    var recovered = false
                    while (System.currentTimeMillis() < waitDeadline && arCoreSlam.isRunning) {
                        delay(400L)
                        val cur = arCoreSlam.getCurrentPose()
                        if (!cur.tippedOver) {
                            uprightStreak++
                            if (uprightStreak >= 3) {
                                recovered = true
                                break
                            }
                        } else {
                            uprightStreak = 0
                        }
                    }
                    if (!recovered) {
                        stopReason = "tipped_over"
                        break
                    }
                    // Shift t0 forward so waiting time doesn't eat into driving duration
                    t0 += (System.currentTimeMillis() - pauseStart)
                    tipRecoveries++
                    playAlertTone("found", repeat = 1, volume = 85)
                    runCatching { speakText("ありがとうございます。再開します。") }
                    delay(400L)
                    val post = arCoreSlam.getCurrentPose()
                    // Try visual loop-closure first; if none matches, re-anchor at current map pose so baselineZ & poseUnreliable reset cleanly
                    val lcHit = arCoreSlam.captureLiveBitmap().getOrNull()?.let { bmp ->
                        try {
                            tryAutoLoopClosure(bmp, post, minScore = 0.68)
                        } finally {
                            if (!bmp.isRecycled) bmp.recycle()
                        }
                    }
                    if (lcHit == null) {
                        arCoreSlam.reanchorMapPose(post.x, post.y, post.yawDeg)
                    }
                    delay(100L)
                    val postFixed = arCoreSlam.getCurrentPose()
                    prevX = postFixed.x; prevY = postFixed.y
                    launchTicks = 0; lowSpeedTicks = 0; wasTurning = false; turnTicks = 0
                    continue
                }

                // Accumulate distance
                val stepD = hypot(snap.x - prevX, snap.y - prevY)
                if (stepD in 0.002..0.35) distAccum += stepD
                prevX = snap.x; prevY = snap.y

                // Check background fast-vision result if completed
                val vj = visionJob
                if (vj != null && vj.isCompleted) {
                    val ans = runCatching { vj.await() }.getOrDefault("")
                    visionJob = null
                    if (ans.contains("\"found\":true", true) || ans.contains("\"found\": true", true) || ans.uppercase().startsWith("FOUND")) {
                        mpy("stop()")
                        spottedResult = ans
                        stopReason = "target_spotted"
                        break
                    }
                }

                // Periodic fast 640px keyframe capture from live ARCore stream (~40ms)
                val now = System.currentTimeMillis()
                val maxFrames = if (askTarget != null) 30 else 6
                if (now - lastCapMs >= captureIntervalMs && framePaths.size < maxFrames) {
                    lastCapMs = now
                    arCoreSlam.captureLiveBitmap().getOrNull()?.let { bmp ->
                        // Only run automatic visual loop-closure when ARCore pose is explicitly unreliable
                        if (snap.poseUnreliable) {
                            tryAutoLoopClosure(bmp, snap, minScore = 0.85)
                        }
                        val freshSnap = arCoreSlam.getCurrentPose()
                        cameraController.processExternalBitmap(bmp, "back", "arcore", maxEdge = 640, annotateOcr = false).getOrNull()?.let { ph ->
                            if (ph.savedPath.isNotBlank()) {
                                val kfId = if (!freshSnap.poseUnreliable) {
                                    slamEngine.recordPhotoKeyframe(
                                        path = ph.savedPath,
                                        x = freshSnap.x, y = freshSnap.y, z = freshSnap.z,
                                        yawDeg = freshSnap.yawDeg, pitchDeg = freshSnap.pitchDeg,
                                        clearanceCenterM = freshSnap.centerMinM,
                                    )
                                } else null
                                val idx = framePaths.size + 1
                                framePaths.add(ph.savedPath)
                                val clrStr = freshSnap.centerMinM?.let { "${"%.1f".format(it)}m" } ?: "-"
                                frameLabels.add("#$idx ${Math.round(freshSnap.yawDeg)}d $clrStr")
                                frameMeta.put(JSONObject().apply {
                                    put("idx", idx)
                                    if (kfId != null) put("keyframe_id", kfId)
                                    put("path", ph.savedPath)
                                    put("x", kotlin.math.round(freshSnap.x * 100.0) / 100.0)
                                    put("y", kotlin.math.round(freshSnap.y * 100.0) / 100.0)
                                    put("yaw_deg", kotlin.math.round(freshSnap.yawDeg * 10.0) / 10.0)
                                    if (freshSnap.poseUnreliable) put("pose_unreliable", true)
                                })
                            }
                        }
                    }
                    // Fire pipelined background vision check every 3 new frames if ask_target is requested
                    if (askTarget != null && visionJob == null && framePaths.size - lastVisionIdx >= 3) {
                        val batchPaths = framePaths.subList(lastVisionIdx, framePaths.size).toList()
                        val batchLabels = frameLabels.subList(lastVisionIdx, frameLabels.size).toList()
                        lastVisionIdx = framePaths.size
                        val stitchB64 = cameraController.stitchPhotos(batchPaths, batchLabels, columns = 2, maxEdge = 1024)
                            .getOrNull()?.jpegBase64
                        if (stitchB64 != null) {
                            visionJob = async {
                                askFastVision(
                                    "Look at this contact sheet. Is the target '$askTarget' visible in any tile? Reply ONLY JSON: {\"found\":true/false,\"tile\":\"#N\",\"note\":\"short\"}",
                                    stitchB64,
                                    includeRef,
                                )
                            }
                        }
                    }
                }

                // Update navigation heading dynamically when navigating to a goal (unless holding a post-dodge detour)
                if (hasNavTarget && System.currentTimeMillis() >= detourUntilMs) {
                    val nav = slamEngine.navigateTo(navX, navY, null, navLm, navKf)
                    if (nav.optBoolean("goal_reached", false)) {
                        mpy("stop()")
                        goalReached = true
                        stopReason = "goal_reached"
                        break
                    }
                    desiredYaw = nav.optDouble("target_heading_deg", desiredYaw)
                }

                // Obstacle, side-clip, pitch-warning, silent-stall & bump avoidance (anti-tip!)
                val cMin = snap.centerMinM
                val lMin = snap.leftMinM
                val rMin = snap.rightMinM
                val bumped = snap.bumpDetected
                val pitchWarn = abs(snap.pitchDeg) > 22.0 || abs(snap.rollDeg) > 24.0
                val sideClip = (lMin != null && lMin < 0.36) || (rMin != null && rMin < 0.36)
                val silentStall = launchTicks >= 5 && snap.fwdSpeedMps < 0.04
                if (bumped || pitchWarn || sideClip || silentStall || (cMin != null && cMin < 0.50)) {
                    dodgeCount++
                    mpy("stop()"); delay(180L)
                    mpy("drv(-0.52,-0.52)"); delay(160L)
                    mpy("drv(-0.64,-0.64)"); delay(240L)
                    mpy("stop()"); delay(140L)
                    // Choose open turn direction: sidestep toward wider side & hold detour for 1.5s so we clear corners!
                    val lv = lMin ?: 1.0
                    val rv = rMin ?: 1.0
                    val openSign = if (rv >= lv) 1.0 else -1.0
                    desiredYaw = if (hasNavTarget) {
                        detourUntilMs = System.currentTimeMillis() + 1500L
                        normYaw(snap.yawDeg + openSign * 65.0)
                    } else {
                        val fr = slamEngine.suggestFrontier(far = true, forceNew = dodgeCount >= 2)
                        if (fr.optBoolean("has_frontier", false)) {
                            fr.optDouble("target_yaw_deg", normYaw(snap.yawDeg + openSign * 75.0))
                        } else {
                            normYaw(snap.yawDeg + openSign * 75.0)
                        }
                    }
                    launchTicks = 0
                    lowSpeedTicks = 0
                    wasTurning = false
                    turnTicks = 0
                    if (dodgeCount >= maxDodges) {
                        stopReason = "obstacles"
                        break
                    }
                    continue
                }

                // Smooth proportional steering with adaptive turn-torque ramp & gentle anti-tip forward ramp
                val errDeg = angDelta(snap.yawDeg, desiredYaw)
                if (abs(errDeg) > 30.0) {
                    if (!wasTurning) {
                        if (launchTicks > 0) {
                            mpy("stop()"); delay(100L)
                        }
                        wasTurning = true
                        turnTicks = 0
                        turnStartYaw = snap.yawDeg
                    }
                    turnTicks++
                    val turnedSoFar = abs(angDelta(turnStartYaw, snap.yawDeg))
                    // If physically wedged during turn even at high torque for ~1.8s, back up & flip turn direction!
                    if (turnTicks >= 14 && turnedSoFar < 6.0) {
                        dodgeCount++
                        mpy("stop()"); delay(140L)
                        mpy("drv(-0.66,-0.66)"); delay(300L)
                        mpy("stop()"); delay(120L)
                        desiredYaw = normYaw(snap.yawDeg + (if (errDeg > 0) -90.0 else 90.0))
                        turnTicks = 0
                        turnStartYaw = snap.yawDeg
                        if (dodgeCount >= maxDodges) {
                            stopReason = "obstacles"
                            break
                        }
                        continue
                    }
                    // Adaptive torque ramp: start gentle (0.72), boost up to 0.96 only if stuck on carpet stiction
                    val turnPwm = when {
                        turnedSoFar >= 6.0 -> 0.74
                        turnTicks <= 2 -> 0.72
                        turnTicks <= 5 -> 0.82
                        turnTicks <= 8 -> 0.90
                        else -> 0.96
                    }
                    val turnDir = if (errDeg > 0) 1.0 else -1.0
                    mpy("drv(${"%.2f".format(turnPwm * turnDir)},${"%.2f".format(-turnPwm * turnDir)})")
                    launchTicks = 0
                    lowSpeedTicks = 0
                    delay(120L)
                } else {
                    if (wasTurning) {
                        // Brief stop pause between spin and forward launch to prevent inertia tip-over!
                        mpy("stop()"); delay(110L)
                        wasTurning = false
                        turnTicks = 0
                    }
                    launchTicks++
                    if (snap.fwdSpeedMps < 0.04) lowSpeedTicks++ else lowSpeedTicks = 0
                    // PI heading controller: learn left/right motor imbalance automatically within ~0.5s!
                    if (abs(errDeg) > 3.0) {
                        steerTrim = (steerTrim + errDeg * 0.0055).coerceIn(-0.45, 0.45)
                    }
                    val basePwm = when {
                        launchTicks <= 2 -> 0.56
                        launchTicks <= 4 -> 0.66
                        cMin != null && cMin < 1.0 -> 0.62
                        else -> 0.72
                    }
                    val steer = (errDeg / 35.0 + steerTrim).coerceIn(-0.55, 0.55)
                    val lPwm = ((basePwm + steer * driveSign).coerceIn(0.0, 0.96)) * driveSign
                    val rPwm = ((basePwm - steer * driveSign).coerceIn(0.0, 0.96)) * driveSign
                    mpy("drv(${"%.2f".format(lPwm)},${"%.2f".format(rPwm)})")
                    delay(140L)
                }
            }
            if (distAccum >= targetDistM && stopReason == "time") stopReason = "distance_reached"
        } finally {
            mpy("stop()")
        }

        // Wait briefly if a background vision check is almost done
        if (spottedResult == null && visionJob != null) {
            val ans = withTimeoutOrNull(4_000L) { visionJob.await() }
            if (ans != null) spottedResult = ans
        }

        val endPose = arCoreSlam.getCurrentPose()
        val recentPaths = framePaths.takeLast(6)
        val recentLabels = frameLabels.takeLast(6)
        val stitched = if (recentPaths.size >= 2) {
            cameraController.stitchPhotos(recentPaths, recentLabels, columns = 2, maxEdge = 1280).getOrNull()
        } else if (recentPaths.size == 1) {
            val bmp = runCatching { BitmapFactory.decodeFile(recentPaths[0]) }.getOrNull()
            bmp?.let { cameraController.processExternalBitmap(it, "back", "arcore", maxEdge = 1024, annotateOcr = false).getOrNull() }
        } else null

        val out = JSONObject().apply {
            put("ok", true)
            put("stop_reason", stopReason)
            put("goal_reached", goalReached)
            put("distance_moved_m", kotlin.math.round(distAccum * 100.0) / 100.0)
            put("duration_s", kotlin.math.round((System.currentTimeMillis() - t0) / 100.0) / 10.0)
            put("dodge_count", dodgeCount)
            put("tip_recoveries", tipRecoveries)
            put("pose", endPose.toJson().getJSONObject("pose"))
            put("pose_unreliable", endPose.poseUnreliable)
            put("z_drift_m", kotlin.math.round(endPose.zDriftM * 100.0) / 100.0)
            put("clearance", endPose.toJson().getJSONObject("clearance"))
            put("frames_count", framePaths.size)
            put("frames", frameMeta)
            if (stitched != null) put("contact_sheet_path", stitched.savedPath)
            if (spottedResult != null) put("fast_vision_result", spottedResult)
        }
        ToolResult(
            toolCallId = call.id,
            toolName = call.name,
            text = out.toString(),
            imageBase64Jpeg = stitched?.jpegBase64,
        )
    }

    /**
     * Automatic visual loop-closure & post-jump relocalization:
     * compares live camera frame against older saved photo_keyframes (>15s old) and snaps
     * `T_map_from_arcore` back onto the matched keyframe when confidence exceeds [minScore]
     * and map pose has drifted by >= 0.35m (or poseUnreliable is active).
     */
    private fun tryAutoLoopClosure(
        liveBmp: Bitmap,
        snap: jp.espresso3389.methings.device.ArSlamSnapshot,
        minScore: Double = 0.84,
    ): JSONObject? {
        val now = System.currentTimeMillis()
        val kfs = slamEngine.getPhotoKeyframes()
            .dropLast(3)
            .filter { (now - it.timestampMs) >= 15_000L && File(it.path).exists() }
        if (kfs.isEmpty()) return null
        var bestKf: MiniSlamEngine.SpatialPhotoKeyframe? = null
        var bestScore = -1.0
        for (kf in kfs) {
            // Yaw gate: reject 180-deg opposite false matches on visually similar floors/walls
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

    /**
     * Automatically probes 4 arbitrary GPIO pins via short 300ms pulses and ARCore SLAM (dyaw, fwd)
     * to classify left_fwd, left_rev, right_fwd, and right_rev with zero manual wiring lookup!
     */
    private suspend fun autoCalibrateFourPins(candPins: List<Int>): JSONObject {
        val pinTuple = candPins.joinToString(",")
        val setup = """
            from machine import Pin, PWM
            import time
            _CP = {p: PWM(Pin(p), freq=500, duty_u16=0) for p in ($pinTuple)}
            def _cstop():
                for pwm in _CP.values(): pwm.duty_u16(0)
            def _cpulse(p, d=0.84, ms=300):
                _cstop(); _CP[p].duty_u16(int(d*65535)); time.sleep_ms(ms); _cstop()
            _cstop()
        """.trimIndent()
        runCatching { withTimeoutOrNull(3_000L) { microPython.exec(setup, timeoutMs = 2_500L) } }

        data class Probe(val pin: Int, val dyaw: Double, val fwd: Double)
        val probes = mutableListOf<Probe>()
        val arr = JSONArray()
        for (p in candPins) {
            val s0 = arCoreSlam.getCurrentPose()
            runCatching { withTimeoutOrNull(1_800L) { microPython.exec("_cpulse($p)", timeoutMs = 1_500L) } }
            delay(240L)
            val s1 = arCoreSlam.getCurrentPose()
            val dyaw = (((s1.yawDeg - s0.yawDeg + 540.0) % 360.0) - 180.0)
            val dx = s1.x - s0.x
            val dy = s1.y - s0.y
            val rad = Math.toRadians(s0.yawDeg)
            val fwd = dx * kotlin.math.sin(rad) + dy * kotlin.math.cos(rad)
            probes.add(Probe(p, dyaw, fwd))
            arr.put(
                JSONObject()
                    .put("pin", p)
                    .put("delta_yaw_deg", kotlin.math.round(dyaw * 10.0) / 10.0)
                    .put("fwd_m", kotlin.math.round(fwd * 1000.0) / 1000.0)
            )
        }

        val pos = probes.filter { it.dyaw > 0 }.sortedByDescending { it.fwd }
        val neg = probes.filter { it.dyaw <= 0 }.sortedByDescending { it.fwd }
        var matched = false
        if (pos.size == 2 && neg.size == 2) {
            pinLeftFwd = pos[0].pin
            pinRightRev = pos[1].pin
            pinRightFwd = neg[0].pin
            pinLeftRev = neg[1].pin
            matched = true
        }
        return JSONObject()
            .put("ok", matched)
            .put("left_fwd", pinLeftFwd)
            .put("left_rev", pinLeftRev)
            .put("right_fwd", pinRightFwd)
            .put("right_rev", pinRightRev)
            .put("probes", arr)
    }

    private suspend fun executeRobotSelfTest(call: ToolCall, args: JSONObject): ToolResult {
        val speakAlert = args.optBoolean("speak_alert", true)
        if (!usbSerial.isOpen) {
            usbSerial.open(deviceId = null, baudRate = 115200, dtr = false, rts = false)
        }
        if (!usbSerial.isOpen) return err(call, "USB serial not open")
        val startedSlamHere = !arCoreSlam.isRunning
        if (startedSlamHere) {
            arCoreSlam.start(resetMap = false, waitLockMs = 2_500L)
        }
        suspend fun readYaw(): Double {
            return if (arCoreSlam.isRunning && arCoreSlam.getCurrentPose().trackingState == "TRACKING") {
                arCoreSlam.getCurrentPose().yawDeg
            } else {
                sensorController.readHeadingYawDeg() ?: 0.0
            }
        }
        suspend fun pulseChannel(l: Double, r: Double): Double {
            val y0 = readYaw()
            runCatching {
                withTimeoutOrNull(1_500L) {
                    microPython.exec("drv(${"%.2f".format(l)},${"%.2f".format(r)}); import time; time.sleep_ms(280); stop()", timeoutMs = 1_400L)
                }
            }
            delay(220L)
            val y1 = readYaw()
            return kotlin.math.round((((y1 - y0 + 540.0) % 360.0) - 180.0) * 10.0) / 10.0
        }

        // Ensure driver is loaded
        runCatching {
            withTimeoutOrNull(2_000L) {
                microPython.exec("stop()", timeoutMs = 1_200L)
            }
        }
        val dLF = pulseChannel(0.84, 0.0)
        val dLR = pulseChannel(-0.84, 0.0)
        val dRF = pulseChannel(0.0, 0.84)
        val dRR = pulseChannel(0.0, -0.84)

        val lfOk = abs(dLF) >= 3.5
        val lrOk = abs(dLR) >= 3.5
        val rfOk = abs(dRF) >= 3.5
        val rrOk = abs(dRR) >= 3.5

        val deadPins = mutableListOf<String>()
        if (!lfOk) deadPins.add("G$pinLeftFwd(left_fwd)")
        if (!lrOk) deadPins.add("G$pinLeftRev(left_rev)")
        if (!rfOk) deadPins.add("G$pinRightFwd(right_fwd)")
        if (!rrOk) deadPins.add("G$pinRightRev(right_rev)")

        val mode = when {
            lfOk && lrOk && rfOk && rrOk -> "FULL_4CH"
            !lfOk && !lrOk && !rfOk && !rrOk -> "ALL_MOTORS_DEAD"
            lrOk && rrOk && (!lfOk || !rfOk) -> "REVERSE_CRUISE_MODE"
            lfOk && rfOk && (!lrOk || !rrOk) -> "FORWARD_ONLY_MODE"
            else -> "SINGLE_MOTOR_DEGRADED"
        }
        val recommendation = when (mode) {
            "FULL_4CH" -> "All 4 motor channels healthy."
            "REVERSE_CRUISE_MODE" -> "Forward pin(s) dead ($deadPins), but BOTH reverse channels work! You can drive in reverse (`robot_drive_leg({ reverse_cruise: true })`) and use the front camera (`camera_capture({ lens: 'front' })`) as your forward eye!"
            "FORWARD_ONLY_MODE" -> "Reverse pin(s) dead ($deadPins), but both forward channels work! Avoid reverse maneuvers."
            "SINGLE_MOTOR_DEGRADED" -> "One entire motor side is non-responsive ($deadPins). Check wiring/pins!"
            else -> "No motor channels responded. Check motor battery/power switch!"
        }
        if (speakAlert && mode != "FULL_4CH") {
            playAlertTone("emergency", repeat = 2, volume = 90)
            val jaMsg = when (mode) {
                "ALL_MOTORS_DEAD" -> "モーターが全く動きません。モーター電源を確認してください。"
                "REVERSE_CRUISE_MODE" -> "前進側の配線に異常がありますが、バック両輪は正常です。バック走行モードで続行できます。"
                "FORWARD_ONLY_MODE" -> "後退側の配線に異常がありますが、前進は正常です。"
                else -> "片側のモーターが反応しません。配線ピンを確認してください。"
            }
            runCatching { speakText(jaMsg) }
        }
        if (startedSlamHere) {
            runCatching { arCoreSlam.stop() }
        }
        val out = JSONObject().apply {
            put("ok", mode == "FULL_4CH")
            put("mode", mode)
            put("can_drive", mode == "FULL_4CH" || mode == "REVERSE_CRUISE_MODE" || mode == "FORWARD_ONLY_MODE")
            put("channels", JSONObject().apply {
                put("left_fwd_G$pinLeftFwd", JSONObject().put("ok", lfOk).put("delta_yaw_deg", dLF))
                put("left_rev_G$pinLeftRev", JSONObject().put("ok", lrOk).put("delta_yaw_deg", dLR))
                put("right_fwd_G$pinRightFwd", JSONObject().put("ok", rfOk).put("delta_yaw_deg", dRF))
                put("right_rev_G$pinRightRev", JSONObject().put("ok", rrOk).put("delta_yaw_deg", dRR))
            })
            put("dead_pins", JSONArray(deadPins))
            put("recommendation", recommendation)
        }
        return ok(call, out.toString())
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

package jp.espresso3389.methings.service

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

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

data class TermuxStatus(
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
    val runningJobLabel: String? = null,
    val jobProgress: Int = 0,
    val busy: Boolean = false,
    val statusText: String = "",
    val errorText: String? = null,
    val downloadProgress: Int? = null,
) {
    val stage: TermuxSetupStage
        get() = when {
            !termuxInstalled -> TermuxSetupStage.NEED_TERMUX
            !runCommandGranted -> TermuxSetupStage.NEED_RUN_COMMAND_PERMISSION
            !externalAppsReady -> TermuxSetupStage.NEED_EXTERNAL_APPS
            !baseUbuntuReady && runningJobLabel != null -> TermuxSetupStage.BOOTSTRAPPING
            !baseUbuntuReady -> TermuxSetupStage.NEED_BASE_UBUNTU
            else -> TermuxSetupStage.READY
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
        const val PERM_RUN_COMMAND = "com.termux.permission.RUN_COMMAND"
        const val ACTION_RUN_COMMAND = "com.termux.RUN_COMMAND"
        const val TERMUX_SERVICE = "com.termux.app.RunCommandService"
        const val MCP_URL = "http://127.0.0.1:33390/mcp"
        const val PROGRESS_URL = "http://127.0.0.1:33390/termux/progress"
        const val OPEN_URL_ENDPOINT = "http://127.0.0.1:33390/termux/open_url"
        const val CHAT_EVENT_URL = "http://127.0.0.1:33390/termux/chat_event"
        const val FAST_VISION_URL = "http://127.0.0.1:33390/termux/fast_vision_result"
        const val ATTACHMENTS_BASE_URL = "http://127.0.0.1:33390/attachments"
        private const val WORKSPACE_GUIDE_VERSION = "v2-robot-10"
        private const val WORKSPACE_GUIDE_CONTENT = """<!-- methings-guide:v2-robot-10 -->
# me.things Android Robot & Device Agent Guide

You are running directly on an Android smartphone via **me.things MCP** (`http://127.0.0.1:33390/mcp`, server name: `methings`).

## Multi-Participant Chat & @Mentions
- Messages arrive prefixed with `[From: @user]` (the human on Android) or `[From: @dev]` (the external PC developer agent).
- Always be aware of who is speaking and address them clearly (`@user` or `@dev`).
- If you discover an Android-side bug or want SLAM/app code tuned by the PC developer agent, include `@dev` in your message so `@dev` is notified!

## Core Rules (Speed & Efficiency First!)
- **Always use `methings` MCP tools** for anything involving the phone, camera, sensors, TTS, UI automation, SLAM, M5Stack robot hardware, or user-attached images/files.
- **NEVER call `read_file` on images already returned by MCP tools!** Tools like `camera_capture`, `camera_stitch`, `robot_drive_leg`, `slam_map`, and `attachment_get` ALREADY deliver the JPEG image directly inside the MCP response. Calling `read_file` on `saved_path` wastes 20–45 seconds per turn!
- **Skip intermediate `update_steps` calls** during active robot search/driving — keep driving continuously and report once finished.
- **File & Image Exchange via MCP ONLY**:
  - When the user attaches an image or file in chat, call `attachment_get` to inspect it directly!
  - NEVER ask the user to place files in `/root/workspace/`, NEVER write temp user files into `/root/workspace/`, and NEVER include `file:///` links in your replies.
- **Outcome first**: Execute multi-step tasks autonomously from start to finish without stopping to ask for intermediate confirmation.

## Fast Native Robot Tools (PREFER THESE over writing long JS loops!)
1. **`robot_init({ reset_map: false })`** — **ONE single call (~1.5s)** opens USB Serial, uploads the verified M5Stack G21 motor driver (`drv`, `stop`), and starts ARCore 6-DoF SLAM (preserving the persistent room map & pose!). Never waste 4 separate turns calling `serial_open` + `mpy_exec` + `ar_slam_start`!
2. **`robot_drive_leg({ distance_m: 10, max_duration_s: 45, ask_target: "..." })`** — Native 20Hz continuous cruise + smooth heading steering + auto obstacle dodge + tip-over safety + periodic 640px geo-tagged keyframe capture + **pipelined background fast-vision (`gemini-4-hydrogen-low`)**!
   - **Visual target search (FASTEST)**: ALWAYS pass `ask_target: "<short description>"` with `distance_m: 10, max_duration_s: 45` (and `include_reference: true` if user attached a photo). The robot explores non-stop for up to 45s while the fast model checks every 3 frames in parallel and halts immediately when spotted — NO slow 11s stop-and-go loops!
   - **Return to a known spot/toy**: pass `{ target_x, target_y, target_yaw_deg }` OR `{ landmark_name }` OR `{ photo_keyframe_id }` (auto-follows `slam_navigate_to` BFS path!).
3. **`robot_self_test()`** — Fast ~2.5s 4-channel H-bridge check (`G21/G19/G23/G33`). Pinpoints loose pins/power-off and detects degraded modes (`REVERSE_CRUISE_MODE` -> use `robot_drive_leg({ reverse_cruise: true })` + front camera `lens: "front"`!).
4. **`alert_sound({ kind: "emergency" | "tip_over" | "found" | "beep" })`** — Plays an immediate audible alarm/chime on Android `STREAM_ALARM` (works even in silent mode; `robot_drive_leg` triggers `tip_over` automatically on tip-over).
4. **`run_script` (QuickJS)** — Use for custom visual servoing, fine final approach, or `img.*` CV filtering when you need custom logic beyond `robot_drive_leg`. `ask_ai(prompt, true)` works asynchronously inside `run_script` using the fast model!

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
"""

        const val ENABLE_EXTERNAL_APPS_CMD =
            "mkdir -p ~/.termux && " +
                "(grep -qxF 'allow-external-apps=true' ~/.termux/termux.properties 2>/dev/null || echo 'allow-external-apps=true' >> ~/.termux/termux.properties) && " +
                "termux-reload-settings && " +
                "(curl -sS -X POST $PROGRESS_URL -H 'Content-Type: application/json' -d '{\"event\":\"external_apps_ready\"}' >/dev/null 2>&1 || true) && " +
                "echo 'OK! me.things へ自動で戻ります...' && " +
                "am start -n jp.espresso3389.methings.v2/jp.espresso3389.methings.ui.MainActivity >/dev/null 2>&1"

        private const val PREFS_NAME = "termux_bootstrap_prefs"
        private const val KEY_EXTERNAL_APPS_READY = "external_apps_ready"
        private const val KEY_BASE_UBUNTU_READY = "base_ubuntu_ready"
        private const val KEY_INSTALLED_CLIS = "installed_clis"
        private const val KEY_AUTH_CLIS = "authenticated_clis"
        private const val KEY_SELECTED_CLI = "selected_cli"
        private const val KEY_SELECTED_MODEL_PREFIX = "selected_model_"
        private const val KEY_LAST_UPDATE_CHECK_MS = "last_cli_update_check_ms"
        private const val UPDATE_CHECK_INTERVAL_MS = 6L * 60L * 60L * 1000L // 6 hours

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
    val status: StateFlow<TermuxStatus> = _status.asStateFlow()

    private var lastOpenedUrl: String = ""
    private var lastOpenedAtMs: Long = 0L
    private var lastStateSyncMs: Long = 0L

    /**
     * Queries ground-truth installed & signed-in status directly from Ubuntu's filesystem
     * (binary presence + actual OAuth token / credentials files / ~/.methings_env).
     */
    fun syncRealCliStates(force: Boolean = false) {
        val st = _status.value
        if (!st.termuxInstalled || !st.runCommandGranted || !st.externalAppsReady) return
        if (st.installingCli != null || st.authenticatingCli != null) return
        val now = System.currentTimeMillis()
        if (!force && (now - lastStateSyncMs) < 8_000L) return
        lastStateSyncMs = now

        val inner = """
            export PATH="/root/.local/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            INST=""; AUTH=""; VERS=""
            add_i() { [ -n "${'$'}INST" ] && INST="${'$'}INST,"; INST="${'$'}INST\"${'$'}1\""; }
            add_a() { [ -n "${'$'}AUTH" ] && AUTH="${'$'}AUTH,"; AUTH="${'$'}AUTH\"${'$'}1\""; }
            add_v() { [ -z "${'$'}2" ] && return; [ -n "${'$'}VERS" ] && VERS="${'$'}VERS,"; VERS="${'$'}VERS\"${'$'}1\":\"${'$'}2\""; }
            if [ -x /root/.local/bin/agy ]; then
              add_i agy
              V=${'$'}(/root/.local/bin/agy --version 2>/dev/null | grep -oE '[0-9]+\.[0-9]+\.[0-9]+' | head -n 1 || true)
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
            if [ -s /root/.gemini/antigravity-cli/antigravity-oauth-token ] || grep -q '^export GEMINI_API_KEY=' ~/.methings_env 2>/dev/null; then add_a agy; fi
            if [ -s /root/.claude/.credentials.json ] || grep -q '^export ANTHROPIC_API_KEY=' ~/.methings_env 2>/dev/null; then add_a claude; fi
            if [ -s /root/.codex/auth.json ] || grep -q '^export OPENAI_API_KEY=' ~/.methings_env 2>/dev/null; then add_a codex; fi
            curl -sS -X POST "$PROGRESS_URL" -H 'Content-Type: application/json' \
              -d "{\"event\":\"state_sync\",\"base\":true,\"installed\":[${'$'}INST],\"authed\":[${'$'}AUTH],\"versions\":{${'$'}VERS}}" >/dev/null 2>&1 || true
        """.trimIndent()
        val script = """
            exec > "${'$'}HOME/methings_sync.log" 2>&1
            proot-distro login ubuntu -- bash -lc '${inner.replace("'", "'\"'\"'")}' || true
        """.trimIndent()
        runTermuxBash(script, _status.value.statusText, background = true)
    }

    private fun loadPersistedStatus(): TermuxStatus {
        val rawSet = prefs.getStringSet(KEY_INSTALLED_CLIS, emptySet()) ?: emptySet()
        val clis = CliHarness.entries.filter { it.id in rawSet }.toSet()
        val rawAuth = prefs.getStringSet(KEY_AUTH_CLIS, emptySet()) ?: emptySet()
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
        return TermuxStatus(
            externalAppsReady = prefs.getBoolean(KEY_EXTERNAL_APPS_READY, false),
            baseUbuntuReady = prefs.getBoolean(KEY_BASE_UBUNTU_READY, false),
            installedClis = clis,
            authenticatedClis = authClis,
            selectedCli = selected,
            selectedModels = savedModels,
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

    fun fetchAgyModelsIfNeeded(force: Boolean = false) {
        val st = _status.value
        if (!st.baseUbuntuReady || CliHarness.ANTIGRAVITY !in st.installedClis) return
        if (!force && st.availableAgyModels.isNotEmpty()) return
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
            done < <(/root/.local/bin/agy models 2>/dev/null)
            curl -sS -X POST "$PROGRESS_URL" -H 'Content-Type: application/json' \
              -d "{\"event\":\"agy_models\",\"models\":[${'$'}ITEMS]}" >/dev/null 2>&1 || true
        """.trimIndent()
        val script = "proot-distro login ubuntu -- bash -lc '${inner.replace("'", "'\"'\"'")}' >/dev/null 2>&1 || true"
        runTermuxBash(script, _status.value.statusText, background = true)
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
        if (!st.baseUbuntuReady || st.authenticatedClis.isEmpty()) return null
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
                "timeout 20 /root/.local/bin/agy -p \"${'$'}FULL_PROMPT\" --model gemini-4-hydrogen-low --print-timeout 18s </dev/null 2>/dev/null"
            CliHarness.CLAUDE ->
                "timeout 20 claude -p \"${'$'}FULL_PROMPT\" --model haiku </dev/null 2>/dev/null"
            CliHarness.CODEX ->
                "timeout 20 codex exec --skip-git-repo-check \"${'$'}FULL_PROMPT\" </dev/null 2>/dev/null"
        }
        val inner = """
            export PATH="/root/.local/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            [ -f ~/.methings_env ] && source ~/.methings_env
            $imgFetchLine
            PROMPT_BODY=${'$'}(curl -fsS "$ATTACHMENTS_BASE_URL/$promptFile" 2>/dev/null || true)
            FULL_PROMPT="$imgHint${'$'}PROMPT_BODY"
            OUT=${'$'}($runCmd || true)
            curl -sS -X POST "$FAST_VISION_URL?req_id=$reqId" -H 'Content-Type: text/plain; charset=utf-8' --data-binary "${'$'}OUT" >/dev/null 2>&1 || true
            rm -f /tmp/$imgFile 2>/dev/null || true
        """.trimIndent()
        val script = "proot-distro login ubuntu -- bash -lc '${inner.replace("'", "'\"'\"'")}' >/dev/null 2>&1 || true"
        runTermuxBash(script, _status.value.statusText, background = true)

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
        runId: String,
        prompt: String,
        cliSessionId: String? = null,
        attachmentName: String? = null,
        attachmentBase64: String? = null,
        attachmentText: String? = null,
    ): Result<Unit> {
        val safeRunId = runId.replace(Regex("[^A-Za-z0-9_-]"), "").take(24).ifEmpty { "run" }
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
        val modelFlag = if (safeModel.isNotEmpty()) "--model '$safeModel' " else ""
        val cliCmd = when (cli) {
            CliHarness.ANTIGRAVITY -> if (safeSessId.isNotEmpty()) {
                "/root/.local/bin/agy ${modelFlag}-p \"${'$'}PROMPT\" --resume '$safeSessId' --output-format stream-json --dangerously-skip-permissions </dev/null"
            } else {
                "/root/.local/bin/agy ${modelFlag}-p \"${'$'}PROMPT\" --output-format stream-json --dangerously-skip-permissions </dev/null"
            }
            CliHarness.CLAUDE -> if (safeSessId.isNotEmpty()) {
                "claude ${modelFlag}-p \"${'$'}PROMPT\" --resume '$safeSessId' --output-format stream-json --verbose --permission-mode bypassPermissions </dev/null"
            } else {
                "claude ${modelFlag}-p \"${'$'}PROMPT\" --output-format stream-json --verbose --permission-mode bypassPermissions </dev/null"
            }
            CliHarness.CODEX -> if (safeSessId.isNotEmpty()) {
                "codex exec resume ${modelFlag}--skip-git-repo-check --dangerously-bypass-approvals-and-sandbox --json '$safeSessId' \"${'$'}PROMPT\" </dev/null"
            } else {
                "codex exec ${modelFlag}--skip-git-repo-check --dangerously-bypass-approvals-and-sandbox --json \"${'$'}PROMPT\" </dev/null"
            }
        }
        val eventEndpoint = "$CHAT_EVENT_URL?run_id=$safeRunId&cli=${cli.id}"
        val guideB64 = android.util.Base64.encodeToString(
            WORKSPACE_GUIDE_CONTENT.toByteArray(Charsets.UTF_8),
            android.util.Base64.NO_WRAP,
        )
        val inner = """
            export PATH="/root/.local/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            [ -f ~/.methings_env ] && source ~/.methings_env
            mkdir -p /root/workspace
            cd /root/workspace
            if ! grep -q 'methings-guide:$WORKSPACE_GUIDE_VERSION' /root/workspace/AGENTS.md 2>/dev/null; then
              printf '%s' '$guideB64' | base64 -d > /root/workspace/AGENTS.md
              cp /root/workspace/AGENTS.md /root/workspace/CLAUDE.md
            fi
            curl -fsSL "$ATTACHMENTS_BASE_URL/$promptFileName" -o /tmp/methings_prompt_${safeRunId}.txt
            PROMPT=${'$'}(cat /tmp/methings_prompt_${safeRunId}.txt)
            rm -f /tmp/methings_prompt_${safeRunId}.txt /tmp/methings_chat_${safeRunId}.err /tmp/methings_chat_${safeRunId}.pipe
            mkfifo /tmp/methings_chat_${safeRunId}.pipe
            (
              $cliCmd > /tmp/methings_chat_${safeRunId}.pipe 2> /tmp/methings_chat_${safeRunId}.err
              echo ${'$'}? > /tmp/methings_chat_${safeRunId}.rc
            ) &
            CLI_WRAPPER_PID=${'$'}!
            echo "${'$'}CLI_WRAPPER_PID" > /tmp/methings_chat_active.pid
            while IFS= read -r LINE; do
              case "${'$'}LINE" in
                \{*)
                  curl -sS -X POST "$eventEndpoint" -H 'Content-Type: application/json' --data-binary "${'$'}LINE" >/dev/null 2>&1 || true
                  ;;
              esac
            done < /tmp/methings_chat_${safeRunId}.pipe
            wait "${'$'}CLI_WRAPPER_PID" 2>/dev/null || true
            RC=${'$'}(cat /tmp/methings_chat_${safeRunId}.rc 2>/dev/null || echo 0)
            ERR_TAIL=${'$'}(tail -n 3 /tmp/methings_chat_${safeRunId}.err 2>/dev/null | tr '\r\n' ' ' | tr '"' "'" | cut -c1-220)
            rm -f /tmp/methings_chat_${safeRunId}.pipe /tmp/methings_chat_${safeRunId}.rc /tmp/methings_chat_${safeRunId}.err /tmp/methings_chat_active.pid
            curl -sS -X POST "$eventEndpoint" -H 'Content-Type: application/json' \
              -d "{\"_methings_done\":true,\"rc\":${'$'}RC,\"stderr_tail\":\"${'$'}ERR_TAIL\"}" >/dev/null 2>&1 || true
        """.trimIndent()
        val script = """
            exec > "${'$'}HOME/methings_chat_${cli.id}.log" 2>&1
            termux-wake-lock 2>/dev/null || true
            proot-distro login ubuntu -- bash -lc '${inner.replace("'", "'\"'\"'")}'
        """.trimIndent()
        return runTermuxBash(script, "${cli.displayName} 実行中...", background = true)
    }

    /**
     * Immediately stops any active external CLI chat process inside Ubuntu.
     */
    fun cancelCliChatTurn() {
        val inner = """
            if [ -f /tmp/methings_chat_active.pid ]; then
              PID=${'$'}(cat /tmp/methings_chat_active.pid 2>/dev/null || true)
              if [ -n "${'$'}PID" ]; then
                pkill -TERM -P "${'$'}PID" 2>/dev/null || true
                kill -TERM "${'$'}PID" 2>/dev/null || true
              fi
              rm -f /tmp/methings_chat_active.pid
            fi
            pkill -f 'agy -p|claude -p|codex exec' 2>/dev/null || true
        """.trimIndent()
        val script = "proot-distro login ubuntu -- bash -lc '${inner.replace("'", "'\"'\"'")}' >/dev/null 2>&1 || true"
        runTermuxBash(script, "停止しました", background = true)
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

        if (!installed) {
            prefs.edit().clear().apply()
        }

        val rawSet = if (installed) (prefs.getStringSet(KEY_INSTALLED_CLIS, emptySet()) ?: emptySet()) else emptySet()
        val clis = CliHarness.entries.filter { it.id in rawSet }.toSet()
        val rawAuth = if (installed) (prefs.getStringSet(KEY_AUTH_CLIS, emptySet()) ?: emptySet()) else emptySet()
        val authClis = CliHarness.entries.filter { it.id in rawAuth }.toSet()

        val next = _status.value.copy(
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
        val cleanUrl = url.takeIf { it.startsWith("http://") || it.startsWith("https://") }
        _status.value = _status.value.copy(
            pendingAuthUrl = cleanUrl ?: _status.value.pendingAuthUrl,
            pendingDeviceCode = code ?: _status.value.pendingDeviceCode,
            statusText = if (cleanUrl != null) "認証ページをブラウザで開いています..." else _status.value.statusText,
        )
        if (cleanUrl == null) return true

        val now = System.currentTimeMillis()
        if (cleanUrl == lastOpenedUrl && (now - lastOpenedAtMs) < 5_000L) {
            return true
        }
        lastOpenedUrl = cleanUrl
        lastOpenedAtMs = now

        Handler(Looper.getMainLooper()).post {
            runCatching {
                val browserIntent = Intent(Intent.ACTION_VIEW, Uri.parse(cleanUrl)).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(browserIntent)
            }
        }
        return true
    }

    fun onProgressReport(json: JSONObject) {
        val event = json.optString("event", "")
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
            )
            return
        }
        if (event == "agy_models") {
            val arr = json.optJSONArray("models")
            val list = mutableListOf<Pair<String, String>>()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.optString("id", "").trim()
                    val label = o.optString("label", "").trim().ifEmpty { id }
                    if (id.isNotEmpty()) list.add(id to label)
                }
            }
            if (list.isNotEmpty()) {
                _status.value = _status.value.copy(availableAgyModels = list)
            }
            return
        }
        if (event == "auth_failed") {
            val msg = json.optString("message", "サインインが完了しませんでした")
            _status.value = _status.value.copy(
                authenticatingCli = null,
                pendingAuthUrl = null,
                pendingDeviceCode = null,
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
                errorText = null,
                statusText = "${matched?.displayName ?: "CLI"} にサインインしました！",
            )
            // Automatically bring me.things back to the foreground after browser OAuth finishes!
            Handler(Looper.getMainLooper()).post {
                runCatching {
                    val backIntent = context.packageManager.getLaunchIntentForPackage(context.packageName)?.apply {
                        addFlags(
                            Intent.FLAG_ACTIVITY_NEW_TASK or
                                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                                Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                        )
                    }
                    if (backIntent != null) context.startActivity(backIntent)
                }
            }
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
        if (!st.baseUbuntuReady || st.installedClis.isEmpty()) return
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
                    CUR=${'$'}(/root/.local/bin/agy --version 2>/dev/null | grep -oE '[0-9]+\.[0-9]+\.[0-9]+' | head -n 1 || true)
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
            export PATH="/root/.local/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            $checks
            curl -sS -X POST "$PROGRESS_URL" -H 'Content-Type: application/json' \
              -d "{\"event\":\"update_check_result\",\"items\":[${'$'}ITEMS]}" >/dev/null 2>&1 || true
        """.trimIndent()
        val script = "proot-distro login ubuntu -- bash -lc '${inner.replace("'", "'\"'\"'")}'"
        val res = runTermuxBash(script, "CLI のアップデートを確認中...", background = true)
        if (res.isFailure) _status.value = _status.value.copy(checkingUpdates = false)
    }

    /**
     * Updates a single CLI in place with inline progress bar reporting.
     */
    fun updateCli(cli: CliHarness): Result<Unit> {
        if (_status.value.installingCli != null) {
            return Result.failure(IllegalStateException("Another CLI job is running"))
        }
        _status.value = _status.value.copy(
            installingCli = cli,
            runningJobLabel = "${cli.displayName} をアップデート中...",
            jobProgress = 18,
            errorText = null,
        )
        val updateCmd = when (cli) {
            CliHarness.ANTIGRAVITY -> """
                report 25 "最新バージョンを確認中..." false
                CUR=${'$'}(/root/.local/bin/agy --version 2>/dev/null | grep -oE '[0-9]+\.[0-9]+\.[0-9]+' | head -n 1 || true)
                LAT=${'$'}(curl -fsSL https://antigravity.google/cli/install.sh 2>/dev/null | grep -oE '[0-9]+\.[0-9]+\.[0-9]+' | head -n 1 || true)
                if [ -n "${'$'}CUR" ] && [ -n "${'$'}LAT" ] && [ "${'$'}CUR" = "${'$'}LAT" ]; then
                  report 100 "Antigravity CLI はすでに最新です (v${'$'}CUR)" true
                  exit 0
                fi
                report 50 "Antigravity CLI (v${'$'}CUR → v${'$'}LAT) を更新中..." false
                /root/.local/bin/agy update || (curl -fsSL https://antigravity.google/cli/install.sh | bash)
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
                npm install -g @anthropic-ai/claude-code@latest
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
                npm install -g @openai/codex@latest
            """.trimIndent()
        }
        val inner = """
            set -eE
            export PATH="/root/.local/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            report() {
              curl -sS -X POST "$PROGRESS_URL" -H 'Content-Type: application/json' \
                -d "{\"cli\":\"${cli.id}\",\"pct\":${'$'}1,\"label\":\"${'$'}2\",\"done\":${'$'}3}" >/dev/null 2>&1 || true
            }
            $updateCmd
            report 100 "${cli.displayName} を最新版へアップデートしました！" true
        """.trimIndent()
        val script = """
            exec > "${'$'}HOME/methings_update_${cli.id}.log" 2>&1
            set -eE
            on_err() {
              local tail_msg=${'$'}(tail -n 1 "${'$'}HOME/methings_update_${cli.id}.log" 2>/dev/null | tr '"' "'" | tr -d '\r\n' | cut -c1-140)
              curl -sS -X POST "$PROGRESS_URL" -H 'Content-Type: application/json' \
                -d "{\"error\":\"update ${cli.id}: ${'$'}tail_msg\"}" >/dev/null 2>&1 || true
            }
            trap 'on_err' ERR
            termux-wake-lock 2>/dev/null || true
            proot-distro login ubuntu -- bash -lc '${inner.replace("'", "'\"'\"'")}'
        """.trimIndent()
        val res = runTermuxBash(script, "${cli.displayName} をアップデート中...", background = true)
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
            cm.setPrimaryClip(ClipData.newPlainText("Termux setup", ENABLE_EXTERNAL_APPS_CMD))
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
        _status.value = _status.value.copy(
            installingCli = cli,
            runningJobLabel = "${cli.displayName} を導入中...",
            jobProgress = 12,
            errorText = null,
        )
        val ensureNode = """
            if ! command -v node >/dev/null 2>&1 || [ "${'$'}(node -v | sed 's/v//' | cut -d. -f1)" -lt 20 ]; then
              report 35 "${cli.displayName}: Node.js 22 を導入中..." false
              curl -fsSL https://deb.nodesource.com/setup_22.x | bash -
              apt-get install -y -o Dpkg::Options::="--force-confold" nodejs
            fi
        """.trimIndent()

        val installBlock = when (cli) {
            CliHarness.ANTIGRAVITY -> """
                report 40 "Antigravity CLI (agy) をダウンロード中..." false
                curl -fsSL https://antigravity.google/cli/install.sh | bash
                export PATH="${'$'}HOME/.local/bin:${'$'}PATH"
                grep -q '.local/bin' ~/.bashrc 2>/dev/null || echo 'export PATH="${'$'}HOME/.local/bin:${'$'}PATH"' >> ~/.bashrc
                report 85 "me.things MCP を Antigravity に登録中..." false
                /root/.local/bin/agy mcp add --type http methings "$MCP_URL" || true
            """.trimIndent()

            CliHarness.CLAUDE -> """
                $ensureNode
                report 60 "Claude Code をインストール中..." false
                npm install -g @anthropic-ai/claude-code
                report 88 "me.things MCP を Claude Code に登録中..." false
                claude mcp remove methings 2>/dev/null || true
                claude mcp add --transport http methings $MCP_URL || true
            """.trimIndent()

            CliHarness.CODEX -> """
                $ensureNode
                report 60 "OpenAI Codex CLI をインストール中..." false
                npm install -g @openai/codex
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

        val script = """
            exec > "${'$'}HOME/methings_cli_${cli.id}.log" 2>&1
            set -eE
            report() {
              curl -sS -X POST "$PROGRESS_URL" -H 'Content-Type: application/json' \
                -d "{\"cli\":\"${cli.id}\",\"pct\":${'$'}1,\"label\":\"${'$'}2\",\"done\":${'$'}3}" >/dev/null 2>&1 || true
            }
            on_err() {
              local line=${'$'}1
              local tail_msg=${'$'}(tail -n 1 "${'$'}HOME/methings_cli_${cli.id}.log" 2>/dev/null | tr '"' "'" | tr -d '\r\n' | cut -c1-140)
              curl -sS -X POST "$PROGRESS_URL" -H 'Content-Type: application/json' \
                -d "{\"error\":\"${cli.id} line ${'$'}line: ${'$'}tail_msg\"}" >/dev/null 2>&1 || true
            }
            trap 'on_err ${'$'}LINENO' ERR
            termux-wake-lock 2>/dev/null || true
            proot-distro login ubuntu -- bash -lc '${inner.replace("'", "'\"'\"'")}'
            report 100 "${cli.displayName} の導入＆MCP登録が完了！" true
        """.trimIndent()

        val res = runTermuxBash(script, "${cli.displayName} を導入中...", background = true)
        if (res.isFailure) _status.value = _status.value.copy(installingCli = null, runningJobLabel = null)
        return res
    }

    /**
     * Headless 1-click OAuth / Login flow inside background Termux (NO Termux UI / NO Overlay permission!).
     * Captures the OAuth URL via BROWSER / xdg-open hook AND stdout watcher, forwards it to
     * POST /termux/open_url so me.things opens Android's browser directly, and marks auth_done on completion.
     */
    fun authenticateCli(cli: CliHarness): Result<Unit> {
        _status.value = _status.value.copy(
            authenticatingCli = cli,
            pendingAuthUrl = null,
            pendingDeviceCode = null,
            errorText = null,
            statusText = "${cli.displayName} のサインインページを準備中...",
        )
        // Run CLI inside a real PTY fed by a named FIFO (/tmp/methings_auth_in_<cli>)
        // so OAuth URLs open directly in Android's browser AND any pasted auth code/key
        // from me.things is piped straight into the waiting CLI with zero Termux UI!
        val fifo = "/tmp/methings_auth_in_${cli.id}"
        val targetCmd = when (cli) {
            CliHarness.ANTIGRAVITY -> "/root/.local/bin/agy"
            CliHarness.CLAUDE -> "claude auth login"
            CliHarness.CODEX -> "codex login"
        }
        val autoEnter = if (cli == CliHarness.ANTIGRAVITY || cli == CliHarness.CLAUDE) {
            "(sleep 2; printf '\\r' > $fifo) &"
        } else {
            ""
        }
        val credCheck = when (cli) {
            CliHarness.ANTIGRAVITY -> "[ -s /root/.gemini/antigravity-cli/antigravity-oauth-token ]"
            CliHarness.CLAUDE -> "[ -s /root/.claude/.credentials.json ]"
            CliHarness.CODEX -> "[ -s /root/.codex/auth.json ]"
        }
        val inner = """
            set -e
            cat <<'EOF' > /usr/local/bin/methings-open
#!/bin/sh
URL="${'$'}1"
if [ -n "${'$'}URL" ]; then
  curl -sS -X POST "$OPEN_URL_ENDPOINT" -H 'Content-Type: application/json' \
    -d "{\"url\":\"${'$'}URL\"}" >/dev/null 2>&1 || true
fi
EOF
            chmod +x /usr/local/bin/methings-open
            ln -sf /usr/local/bin/methings-open /usr/local/bin/xdg-open
            export BROWSER=/usr/local/bin/methings-open
            export DISPLAY=:0
            export PATH="/root/.local/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            export TERM=xterm-256color
            rm -f $fifo /tmp/methings_auth_tty_${cli.id}.log
            touch /tmp/methings_auth_tty_${cli.id}.log
            mkfifo $fifo
            exec 3<> $fifo
            (
              for _i in 1 2 3 4 5 6 7 8 9 10 11 12; do
                sleep 1
                U=${'$'}(tr '\r' '\n' < /tmp/methings_auth_tty_${cli.id}.log | grep -oE 'https://(auth\.openai\.com|claude\.ai|accounts\.google\.com)[^[:space:]"'"'"'<>)]+' | head -n 1 || true)
                if [ -n "${'$'}U" ]; then
                  /usr/local/bin/methings-open "${'$'}U"
                  break
                fi
              done
            ) &
            WATCH_PID=${'$'}!
            $autoEnter
            timeout 240 script -qfc '$targetCmd' /dev/null < $fifo >/tmp/methings_auth_tty_${cli.id}.log 2>&1 || true
            kill ${'$'}WATCH_PID 2>/dev/null || true
            exec 3>&-
            rm -f $fifo
            if $credCheck; then
              curl -sS -X POST "$PROGRESS_URL" -H 'Content-Type: application/json' \
                -d '{"event":"auth_done","cli":"${cli.id}"}' >/dev/null 2>&1 || true
            else
              curl -sS -X POST "$PROGRESS_URL" -H 'Content-Type: application/json' \
                -d '{"event":"auth_failed","cli":"${cli.id}","message":"サインインが完了しませんでした"}' >/dev/null 2>&1 || true
            fi
        """.trimIndent()

        val script = """
            exec > "${'$'}HOME/methings_auth_${cli.id}.log" 2>&1
            set -eE
            on_err() {
              local tail_msg=${'$'}(tail -n 1 "${'$'}HOME/methings_auth_${cli.id}.log" 2>/dev/null | tr '"' "'" | tr -d '\r\n' | cut -c1-140)
              curl -sS -X POST "$PROGRESS_URL" -H 'Content-Type: application/json' \
                -d "{\"error\":\"auth failed: ${'$'}tail_msg\"}" >/dev/null 2>&1 || true
            }
            trap 'on_err' ERR
            termux-wake-lock 2>/dev/null || true
            proot-distro login ubuntu -- bash -lc '${inner.replace("'", "'\"'\"'")}'
        """.trimIndent()

        return runTermuxBash(
            bashCommand = script,
            label = "${cli.displayName} のサインインページを開いています...",
            background = true,
        )
    }

    /**
     * Pipes a copied OAuth code / API key from the browser directly into the waiting CLI's PTY FIFO,
     * then sends Ctrl+D after a short delay to cleanly finish interactive login and mark auth_done.
     */
    fun submitAuthCode(cli: CliHarness, code: String): Result<Unit> {
        val clean = code.trim()
        if (clean.isEmpty()) return Result.failure(IllegalArgumentException("Empty code"))
        val b64 = android.util.Base64.encodeToString(
            (clean + "\r").toByteArray(Charsets.UTF_8),
            android.util.Base64.NO_WRAP,
        )
        val fifo = "/tmp/methings_auth_in_${cli.id}"
        val inner = """
            if [ -p $fifo ]; then
              printf '%s' '$b64' | base64 -d > $fifo
              sleep 4
              printf '\004\004' > $fifo 2>/dev/null || true
            fi
        """.trimIndent()
        val script = "proot-distro login ubuntu -- bash -lc '${inner.replace("'", "'\"'\"'")}'"
        _status.value = _status.value.copy(
            statusText = "サインインコードを送信しました。完了を確認中...",
        )
        return runTermuxBash(script, "サインインコードを送信中...", background = true)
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
        val script = "proot-distro login ubuntu -- bash -lc '${inner.replace("'", "'\"'\"'")}'"
        _status.value = _status.value.copy(
            statusText = "${cli.displayName} のAPIキーを保存中...",
        )
        return runTermuxBash(script, "${cli.displayName} にAPIキーでサインイン中...", background = true)
    }

    fun cancelAuthState() {
        _status.value = _status.value.copy(
            authenticatingCli = null,
            pendingAuthUrl = null,
            pendingDeviceCode = null,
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
            CliHarness.ANTIGRAVITY -> "sed -i '/^export GEMINI_API_KEY=/d' ~/.methings_env 2>/dev/null || true; rm -rf /root/.gemini/antigravity-cli/antigravity-oauth-token /root/.gemini/antigravity-cli/oauth* /root/.gemini/antigravity-cli/credentials* 2>/dev/null || true"
            CliHarness.CLAUDE -> "sed -i '/^export ANTHROPIC_API_KEY=/d' ~/.methings_env 2>/dev/null || true; (claude auth logout 2>/dev/null || true); rm -rf /root/.claude/.credentials.json /root/.claude/auth* 2>/dev/null || true"
            CliHarness.CODEX -> "sed -i '/^export OPENAI_API_KEY=/d' ~/.methings_env 2>/dev/null || true; (codex logout 2>/dev/null || true); rm -rf /root/.codex/auth.json 2>/dev/null || true"
        }
        val script = "proot-distro login ubuntu -- bash -lc '$clearCmd'"
        return runTermuxBash(script, "${cli.displayName} からサインアウトしました", background = true)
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
            CliHarness.ANTIGRAVITY -> "timeout 35 /root/.local/bin/agy -p 'Reply with exactly: OK' --print-timeout 30s </dev/null"
            CliHarness.CLAUDE -> "timeout 35 claude -p 'Reply with exactly: OK' </dev/null"
            CliHarness.CODEX -> "timeout 35 codex exec --skip-git-repo-check 'Reply with exactly: OK' </dev/null"
        }
        val inner = """
            export PATH="/root/.local/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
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
        val script = """
            exec > "${'$'}HOME/methings_health_${cli.id}.log" 2>&1
            proot-distro login ubuntu -- bash -lc '${inner.replace("'", "'\"'\"'")}'
        """.trimIndent()
        val res = runTermuxBash(script, "${cli.displayName} の疎通確認中...", background = true)
        if (res.isFailure) _status.value = _status.value.copy(checkingCli = null)
        return res
    }

    fun runTermuxBash(bashCommand: String, label: String, background: Boolean = false): Result<Unit> {
        refreshStatus()
        if (!_status.value.termuxInstalled) {
            return Result.failure(IllegalStateException("Termux is not installed"))
        }
        return try {
            val intent = Intent(ACTION_RUN_COMMAND).apply {
                setClassName(TERMUX_PACKAGE, TERMUX_SERVICE)
                putExtra("com.termux.RUN_COMMAND_PATH", "/data/data/com.termux/files/usr/bin/bash")
                putExtra("com.termux.RUN_COMMAND_ARGUMENTS", arrayOf("-lc", bashCommand))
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

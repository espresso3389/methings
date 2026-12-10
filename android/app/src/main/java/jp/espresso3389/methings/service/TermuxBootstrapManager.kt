package jp.espresso3389.methings.service

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

enum class TermuxSetupStage {
    NEED_TERMUX,
    NEED_RUN_COMMAND_PERMISSION,
    NEED_EXTERNAL_APPS,
    READY_TO_BOOTSTRAP,
    BOOTSTRAPPING,
    READY_TO_LAUNCH,
}

data class TermuxStatus(
    val termuxInstalled: Boolean = false,
    val termuxVersion: String? = null,
    val runCommandGranted: Boolean = false,
    val externalAppsReady: Boolean = false,
    val bootstrapCompleted: Boolean = false,
    val bootstrapRunning: Boolean = false,
    val bootstrapProgress: Int = 0,
    val bootstrapStepLabel: String = "",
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
            bootstrapRunning -> TermuxSetupStage.BOOTSTRAPPING
            !bootstrapCompleted -> TermuxSetupStage.READY_TO_BOOTSTRAP
            else -> TermuxSetupStage.READY_TO_LAUNCH
        }
}

/**
 * Automates installing Termux (GitHub arm64 build) and bootstrapping
 * Ubuntu (proot-distro) + Claude Code / OpenAI Codex CLI pre-wired to
 * me.things's local Streamable-HTTP MCP server (http://127.0.0.1:33390/mcp),
 * with live progress callbacks via POST http://127.0.0.1:33390/termux/progress.
 */
class TermuxBootstrapManager(private val context: Context) {

    companion object {
        const val TERMUX_PACKAGE = "com.termux"
        const val PERM_RUN_COMMAND = "com.termux.permission.RUN_COMMAND"
        const val ACTION_RUN_COMMAND = "com.termux.RUN_COMMAND"
        const val TERMUX_SERVICE = "com.termux.app.RunCommandService"
        const val MCP_URL = "http://127.0.0.1:33390/mcp"
        const val PROGRESS_URL = "http://127.0.0.1:33390/termux/progress"

        const val ENABLE_EXTERNAL_APPS_CMD =
            "mkdir -p ~/.termux && " +
                "(grep -qxF 'allow-external-apps=true' ~/.termux/termux.properties 2>/dev/null || echo 'allow-external-apps=true' >> ~/.termux/termux.properties) && " +
                "termux-reload-settings && " +
                "(curl -sS -X POST $PROGRESS_URL -H 'Content-Type: application/json' -d '{\"event\":\"external_apps_ready\"}' >/dev/null 2>&1 || true) && " +
                "echo 'OK! me.things に戻ってください'"

        private const val PREFS_NAME = "termux_bootstrap_prefs"
        private const val KEY_EXTERNAL_APPS_READY = "external_apps_ready"
        private const val KEY_BOOTSTRAP_COMPLETED = "bootstrap_completed"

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

    private val _status = MutableStateFlow(
        TermuxStatus(
            externalAppsReady = prefs.getBoolean(KEY_EXTERNAL_APPS_READY, false),
            bootstrapCompleted = prefs.getBoolean(KEY_BOOTSTRAP_COMPLETED, false),
        )
    )
    val status: StateFlow<TermuxStatus> = _status.asStateFlow()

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

        // If Termux was uninstalled, reset persisted flags cleanly
        if (!installed && (prefs.getBoolean(KEY_EXTERNAL_APPS_READY, false) || prefs.getBoolean(KEY_BOOTSTRAP_COMPLETED, false))) {
            prefs.edit()
                .putBoolean(KEY_EXTERNAL_APPS_READY, false)
                .putBoolean(KEY_BOOTSTRAP_COMPLETED, false)
                .apply()
        }

        val next = _status.value.copy(
            termuxInstalled = installed,
            termuxVersion = pkgInfo?.versionName,
            runCommandGranted = granted,
            externalAppsReady = installed && prefs.getBoolean(KEY_EXTERNAL_APPS_READY, false),
            bootstrapCompleted = installed && prefs.getBoolean(KEY_BOOTSTRAP_COMPLETED, false),
        )
        _status.value = next
        return next
    }

    /**
     * Called by DebugBridgeServer when Termux posts live progress to POST /termux/progress.
     */
    fun onProgressReport(json: JSONObject) {
        val event = json.optString("event", "")
        if (event == "external_apps_ready") {
            prefs.edit().putBoolean(KEY_EXTERNAL_APPS_READY, true).apply()
            _status.value = _status.value.copy(
                externalAppsReady = true,
                errorText = null,
                statusText = "外部実行の許可を確認しました！次のステップへ進めます。",
            )
            return
        }

        val pct = json.optInt("pct", _status.value.bootstrapProgress).coerceIn(0, 100)
        val label = json.optString("label", _status.value.bootstrapStepLabel)
        val done = json.optBoolean("done", false)
        val err = json.optString("error", "").takeIf { it.isNotBlank() }

        if (err != null) {
            _status.value = _status.value.copy(
                bootstrapRunning = false,
                errorText = err,
                statusText = "構築エラー: $err",
            )
            return
        }

        if (done) {
            prefs.edit()
                .putBoolean(KEY_EXTERNAL_APPS_READY, true)
                .putBoolean(KEY_BOOTSTRAP_COMPLETED, true)
                .apply()
            _status.value = _status.value.copy(
                externalAppsReady = true,
                bootstrapCompleted = true,
                bootstrapRunning = false,
                bootstrapProgress = 100,
                bootstrapStepLabel = label.ifBlank { "セットアップ完了！" },
                errorText = null,
                statusText = "Ubuntu + Claude Code / Codex + MCP の構築が完了しました！",
            )
        } else {
            prefs.edit().putBoolean(KEY_EXTERNAL_APPS_READY, true).apply()
            _status.value = _status.value.copy(
                externalAppsReady = true,
                bootstrapRunning = true,
                bootstrapProgress = pct,
                bootstrapStepLabel = label,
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
            statusText = "設定完了として次へ進みます。",
        )
    }

    fun resetBootstrapForRebuild() {
        prefs.edit().putBoolean(KEY_BOOTSTRAP_COMPLETED, false).apply()
        _status.value = _status.value.copy(
            bootstrapCompleted = false,
            bootstrapRunning = false,
            bootstrapProgress = 0,
            bootstrapStepLabel = "",
            errorText = null,
            statusText = "",
        )
    }

    /**
     * Downloads the latest official GitHub arm64-v8a Termux APK into cache/updates/
     * and opens Android's standard package installer.
     */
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
                statusText = "インストーラを開きました。「インストール」完了後にこの画面へ戻ってください。",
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

    /**
     * Copies the one-liner that enables `allow-external-apps=true` in Termux and opens Termux.
     */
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
                statusText = "コマンドをコピーしました。Termux画面を長押し→貼り付け→Enter を押して戻ってください。",
            )
            Result.success(Unit)
        } catch (e: Exception) {
            _status.value = _status.value.copy(errorText = e.message, statusText = "Termux起動失敗: ${e.message}")
            Result.failure(e)
        }
    }

    /**
     * Runs automated bootstrap inside Termux via RUN_COMMAND Intent with live progress reporting.
     */
    fun runBootstrapInTermux(
        installClaude: Boolean = true,
        installCodex: Boolean = true,
        background: Boolean = true,
    ): Result<Unit> {
        _status.value = _status.value.copy(
            bootstrapRunning = true,
            bootstrapProgress = 5,
            bootstrapStepLabel = "[1/5] Termux に構築ジョブを送信中...",
            errorText = null,
            statusText = "[1/5] Termux に構築ジョブを送信中...",
        )
        val script = buildBootstrapScript(installClaude, installCodex)
        val res = runTermuxBash(
            bashCommand = script,
            label = "[1/5] Termux パッケージを準備中...",
            background = background,
        )
        if (res.isFailure) {
            _status.value = _status.value.copy(
                bootstrapRunning = false,
                errorText = res.exceptionOrNull()?.message,
            )
        }
        return res
    }

    fun launchClaudeInTermux(): Result<Unit> = runTermuxBash(
        bashCommand = "termux-wake-lock 2>/dev/null || true; proot-distro login ubuntu -- bash -lc 'claude'",
        label = "Claude Code を起動しました",
        background = false,
    )

    fun launchCodexInTermux(): Result<Unit> = runTermuxBash(
        bashCommand = "termux-wake-lock 2>/dev/null || true; proot-distro login ubuntu -- bash -lc 'codex --no-daemon'",
        label = "Codex CLI を起動しました",
        background = false,
    )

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
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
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

    internal fun buildBootstrapScript(installClaude: Boolean, installCodex: Boolean): String {
        val cliSteps = buildString {
            if (installClaude) {
                appendLine("""report 70 "[4/5] Claude Code をインストール中..." false""")
                appendLine("npm install -g @anthropic-ai/claude-code")
                appendLine("claude mcp remove methings 2>/dev/null || true")
                appendLine("claude mcp add --transport http methings $MCP_URL || true")
            }
            if (installCodex) {
                appendLine("""report 88 "[5/5] OpenAI Codex CLI と MCP を設定中..." false""")
                appendLine("npm install -g @openai/codex")
                appendLine("mkdir -p ~/.codex")
                appendLine(
                    "grep -q 'methings' ~/.codex/config.toml 2>/dev/null || cat <<'EOF' >> ~/.codex/config.toml\n" +
                        "\n[mcp_servers.methings]\nurl = \"$MCP_URL\"\nEOF"
                )
            }
        }.trim()

        val innerUbuntuScript = """
            set -eE
            export DEBIAN_FRONTEND=noninteractive
            report() {
              curl -sS -X POST "$PROGRESS_URL" -H 'Content-Type: application/json' \
                -d "{\"pct\":${'$'}1,\"label\":\"${'$'}2\",\"done\":${'$'}3}" >/dev/null 2>&1 || true
            }
            on_err() {
              local line=${'$'}1
              curl -sS -X POST "$PROGRESS_URL" -H 'Content-Type: application/json' \
                -d "{\"error\":\"Ubuntu setup failed (line ${'$'}line)\"}" >/dev/null 2>&1 || true
            }
            trap 'on_err ${'$'}LINENO' ERR
            report 45 "[3/5] Ubuntu パッケージと Node.js 22 を導入中..." false
            apt-get update -y
            apt-get install -y -o Dpkg::Options::="--force-confold" curl git ripgrep ca-certificates gnupg
            if ! command -v node >/dev/null 2>&1 || [ "${'$'}(node -v | sed 's/v//' | cut -d. -f1)" -lt 20 ]; then
              curl -fsSL https://deb.nodesource.com/setup_22.x | bash -
              apt-get install -y -o Dpkg::Options::="--force-confold" nodejs
            fi
            $cliSteps
            report 100 "セットアップ完了！" true
        """.trimIndent()

        return """
            exec > "${'$'}HOME/methings_bootstrap.log" 2>&1
            set -eE
            export DEBIAN_FRONTEND=noninteractive
            report() {
              curl -sS -X POST "$PROGRESS_URL" -H 'Content-Type: application/json' \
                -d "{\"pct\":${'$'}1,\"label\":\"${'$'}2\",\"done\":${'$'}3}" >/dev/null 2>&1 || true
            }
            on_err() {
              local line=${'$'}1
              local tail_msg=${'$'}(tail -n 1 "${'$'}HOME/methings_bootstrap.log" 2>/dev/null | tr '"' "'" | tr -d '\r\n' | cut -c1-140)
              curl -sS -X POST "$PROGRESS_URL" -H 'Content-Type: application/json' \
                -d "{\"error\":\"line ${'$'}line: ${'$'}tail_msg\"}" >/dev/null 2>&1 || true
            }
            trap 'on_err ${'$'}LINENO' ERR
            termux-wake-lock 2>/dev/null || true
            report 12 "[1/5] Termux に proot-distro を導入中..." false
            apt-get update -y
            apt-get install -y -o Dpkg::Options::="--force-confold" proot-distro curl git
            if [ ! -d "${'$'}PREFIX/var/lib/proot-distro/installed-rootfs/ubuntu" ]; then
              report 28 "[2/5] Ubuntu arm64 をダウンロード＆展開中..." false
              proot-distro install ubuntu
            else
              report 35 "[2/5] Ubuntu arm64 は導入済み" false
            fi
            proot-distro login ubuntu -- bash -lc '${innerUbuntuScript.replace("'", "'\"'\"'")}'
        """.trimIndent()
    }
}

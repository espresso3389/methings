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

data class TermuxStatus(
    val termuxInstalled: Boolean = false,
    val termuxVersion: String? = null,
    val runCommandGranted: Boolean = false,
    val busy: Boolean = false,
    val statusText: String = "",
    val downloadProgress: Int? = null,
)

/**
 * Automates installing Termux (GitHub arm64 build) and bootstrapping
 * Ubuntu (proot-distro) + Claude Code / OpenAI Codex CLI pre-wired to
 * me.things's local Streamable-HTTP MCP server (http://127.0.0.1:33390/mcp).
 */
class TermuxBootstrapManager(private val context: Context) {

    companion object {
        const val TERMUX_PACKAGE = "com.termux"
        const val PERM_RUN_COMMAND = "com.termux.permission.RUN_COMMAND"
        const val ACTION_RUN_COMMAND = "com.termux.RUN_COMMAND"
        const val TERMUX_SERVICE = "com.termux.app.RunCommandService"
        const val MCP_URL = "http://127.0.0.1:33390/mcp"

        const val ENABLE_EXTERNAL_APPS_CMD =
            "mkdir -p ~/.termux && (grep -qxF 'allow-external-apps=true' ~/.termux/termux.properties 2>/dev/null || echo 'allow-external-apps=true' >> ~/.termux/termux.properties) && termux-reload-settings && echo 'OK: allow-external-apps enabled!'"

        private const val GITHUB_RELEASES_API =
            "https://api.github.com/repos/termux/termux-app/releases/latest"
        private const val FALLBACK_ARM64_APK =
            "https://github.com/termux/termux-app/releases/download/v0.118.1/termux-app_v0.118.1+github-debug_arm64-v8a.apk"
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val _status = MutableStateFlow(TermuxStatus())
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
        val granted = ContextCompat.checkSelfPermission(context, PERM_RUN_COMMAND) ==
            PackageManager.PERMISSION_GRANTED
        val next = _status.value.copy(
            termuxInstalled = pkgInfo != null,
            termuxVersion = pkgInfo?.versionName,
            runCommandGranted = granted,
        )
        _status.value = next
        return next
    }

    /**
     * Downloads the latest official GitHub arm64-v8a Termux APK into cache/updates/
     * and opens Android's standard package installer.
     */
    suspend fun downloadAndInstallTermux(): Result<Unit> = withContext(Dispatchers.IO) {
        if (_status.value.busy) return@withContext Result.failure(IllegalStateException("Busy"))
        _status.value = _status.value.copy(
            busy = true,
            statusText = "Resolving latest Termux arm64 APK...",
            downloadProgress = 0,
        )
        try {
            val apkUrl = resolveLatestArm64ApkUrl()
            _status.value = _status.value.copy(statusText = "Downloading Termux APK...")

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
                                    statusText = "Downloading Termux ($pct%)...",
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
                statusText = "Installer opened. Tap Install, then return here.",
            )
            Result.success(Unit)
        } catch (e: Exception) {
            _status.value = _status.value.copy(
                busy = false,
                downloadProgress = null,
                statusText = "Download failed: ${e.message}",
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
                statusText = "Copied setup command! Paste & press Enter in Termux, then come back.",
            )
            Result.success(Unit)
        } catch (e: Exception) {
            _status.value = _status.value.copy(statusText = "Open Termux failed: ${e.message}")
            Result.failure(e)
        }
    }

    /**
     * Runs an automated bootstrap inside Termux via RUN_COMMAND Intent:
     * installs proot-distro + Ubuntu arm64 + Node.js + Claude Code & Codex CLI,
     * and wires http://127.0.0.1:33390/mcp into both CLIs automatically.
     */
    fun runBootstrapInTermux(installClaude: Boolean = true, installCodex: Boolean = true): Result<Unit> {
        val script = buildBootstrapScript(installClaude, installCodex)
        return runTermuxBash(
            bashCommand = script,
            label = "Bootstrapping Ubuntu + CLI + me.things MCP",
        )
    }

    fun launchClaudeInTermux(): Result<Unit> = runTermuxBash(
        bashCommand = "termux-wake-lock 2>/dev/null || true; proot-distro login ubuntu -- bash -lc 'claude'",
        label = "Launching Claude Code in Termux",
    )

    fun launchCodexInTermux(): Result<Unit> = runTermuxBash(
        bashCommand = "termux-wake-lock 2>/dev/null || true; proot-distro login ubuntu -- bash -lc 'codex --no-daemon'",
        label = "Launching Codex CLI in Termux",
    )

    fun runTermuxBash(bashCommand: String, label: String): Result<Unit> {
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
                putExtra("com.termux.RUN_COMMAND_BACKGROUND", false)
                putExtra("com.termux.RUN_COMMAND_SESSION_ACTION", "0")
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
            _status.value = _status.value.copy(statusText = "$label (check Termux window)")
            Result.success(Unit)
        } catch (e: Exception) {
            _status.value = _status.value.copy(
                statusText = "RUN_COMMAND failed: ${e.message}. Make sure allow-external-apps=true is set.",
            )
            Result.failure(e)
        }
    }

    internal fun buildBootstrapScript(installClaude: Boolean, installCodex: Boolean): String {
        val cliSteps = buildString {
            if (installClaude) {
                appendLine("echo '>>> Installing Claude Code...'")
                appendLine("npm install -g @anthropic-ai/claude-code")
                appendLine("claude mcp remove methings 2>/dev/null || true")
                appendLine("claude mcp add --transport http methings $MCP_URL || true")
            }
            if (installCodex) {
                appendLine("echo '>>> Installing OpenAI Codex CLI...'")
                appendLine("npm install -g @openai/codex")
                appendLine("mkdir -p ~/.codex")
                appendLine(
                    "grep -q 'methings' ~/.codex/config.toml 2>/dev/null || cat <<'EOF' >> ~/.codex/config.toml\n" +
                        "\n[mcp_servers.methings]\nurl = \"$MCP_URL\"\nEOF"
                )
            }
        }.trim()

        val innerUbuntuScript = """
            set -e
            export DEBIAN_FRONTEND=noninteractive
            echo '>>> Updating Ubuntu packages...'
            apt-get update -y
            apt-get install -y curl git ripgrep ca-certificates gnupg
            if ! command -v node >/dev/null 2>&1 || [ "${'$'}(node -v | sed 's/v//' | cut -d. -f1)" -lt 20 ]; then
              echo '>>> Installing Node.js 22 LTS...'
              curl -fsSL https://deb.nodesource.com/setup_22.x | bash -
              apt-get install -y nodejs
            fi
            $cliSteps
            echo ''
            echo '=============================================='
            echo ' DONE! me.things MCP registered at:'
            echo '   $MCP_URL'
            echo ' Next: run  claude  or  codex --no-daemon'
            echo '=============================================='
        """.trimIndent()

        return """
            set -e
            termux-wake-lock 2>/dev/null || true
            echo '>>> [1/3] Installing proot-distro in Termux...'
            pkg update -y
            pkg install -y proot-distro curl git
            if [ ! -d "${'$'}PREFIX/var/lib/proot-distro/installed-rootfs/ubuntu" ]; then
              echo '>>> [2/3] Installing Ubuntu arm64 rootfs...'
              proot-distro install ubuntu
            else
              echo '>>> [2/3] Ubuntu rootfs already installed.'
            fi
            echo '>>> [3/3] Bootstrapping Node + CLI + me.things MCP inside Ubuntu...'
            proot-distro login ubuntu -- bash -lc '${innerUbuntuScript.replace("'", "'\"'\"'")}'
            echo 'Press Enter to keep shell open...'
            exec bash
        """.trimIndent()
    }
}

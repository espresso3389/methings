package jp.espresso3389.methings.device

import jp.espresso3389.methings.BuildConfig
import jp.espresso3389.methings.body.BootstrapLink
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.android.AdbMdns
import jp.espresso3389.methings.accessibility.AgentAccessibilityService
import jp.espresso3389.methings.service.CliHarness
import jp.espresso3389.methings.service.LinuxBackend
import jp.espresso3389.methings.service.TermuxBootstrapManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.net.InetAddress
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Built-in standalone on-device Wireless ADB (ADB-TLS + SPAKE2 pairing) controller.
 * Connects directly to Android 11+ Wireless Debugging on 127.0.0.1 with zero external apps
 * (replaces Shizuku completely).
 */
class LocalAdbController(private val context: Context) {

    data class ShellResult(
        val ok: Boolean,
        val exitCode: Int,
        val stdout: String,
        val stderr: String,
        val error: String? = null,
    )

    companion object {
        private const val PREFS_NAME = "local_adb_prefs"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_PAIRED = "paired"
        private const val MAX_OUTPUT_BYTES = 256 * 1024
        private const val OPEN_TIMEOUT_MS = 10_000L
        const val ACTION_PAIR_REPLY = "jp.espresso3389.methings.v2.ADB_PAIR_REPLY"
        const val EXTRA_PAIR_CODE = "adb_pair_code"
        const val EXTRA_PAIR_HOST = "adb_pair_host"
        const val EXTRA_PAIR_PORT = "adb_pair_port"
        private const val NOTIF_CHANNEL_ID = "methings_adb_pairing"
        private const val NOTIF_ID = 33399
    }

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val keyDir = File(context.filesDir, "local_adb").apply { mkdirs() }
    private val auditLogFile = File(context.filesDir, "adb_audit.log")
    private val connLock = Any()

    @Volatile private var lastError: String? = null
    @Volatile private var pairingMdns: AdbMdns? = null
    @Volatile private var discoveredPairingHost: String? = null
    private val discoveredPairingPort = AtomicInteger(0)
    @Volatile private var autoSetupRunning: Boolean = false
    @Volatile private var autoSetupDone: Boolean = false
    @Volatile private var autoSetupProgress: Int = 0
    @Volatile private var autoSetupLabel: String? = null
    @Volatile private var autoSetupError: String? = null
    private val setupLogLock = Any()
    private val autoSetupLogs = ArrayDeque<String>()
    private val autoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var autoReconnectStarted: Boolean = false
    @Volatile private var autoReconnectInFlight: Boolean = false

    fun startAutoReconnect() {
        if (autoReconnectStarted) return
        autoReconnectStarted = true

        // 1) Startup auto-reconnect (e.g. right after OTA restart)
        autoScope.launch {
            delay(1_500L)
            tryQuietReconnect()
        }

        // 2) Wi-Fi return auto-reconnect
        runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val req = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()
            cm.registerNetworkCallback(req, object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    autoScope.launch {
                        delay(2_500L)
                        tryQuietReconnect()
                    }
                }
            })
        }
    }

    private suspend fun tryQuietReconnect() {
        if (autoReconnectInFlight) return
        if (!isEnabled() || !isPaired() || isConnected() || !isWifiConnected()) return
        autoReconnectInFlight = true
        val prevErr = lastError
        try {
            val res = connect(null)
            if (res.isFailure) {
                // Keep quiet on background auto-reconnect so we don't spam lastError when Wireless Debugging is OFF
                lastError = prevErr
            }
        } finally {
            autoReconnectInFlight = false
        }
    }

    private fun appendSetupLog(line: String) {
        val clean = line.trim()
        if (clean.isEmpty()) return
        val ts = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(Date())
        synchronized(setupLogLock) {
            val formatted = "[$ts] $clean"
            if (autoSetupLogs.lastOrNull() == formatted) return
            autoSetupLogs.addLast(formatted)
            while (autoSetupLogs.size > 150) autoSetupLogs.removeFirst()
        }
    }

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val manager: MethingsAdbManager by lazy {
        val (priv, cert) = loadOrCreateKeyPair()
        MethingsAdbManager(priv, cert).apply {
            setHostAddress("127.0.0.1")
            setApi(Build.VERSION.SDK_INT)
            setTimeout(10, TimeUnit.SECONDS)
        }
    }

    private class MethingsAdbManager(
        private val privKey: PrivateKey,
        private val cert: Certificate,
    ) : AbsAdbConnectionManager() {
        override fun getPrivateKey(): PrivateKey = privKey
        override fun getCertificate(): Certificate = cert
        override fun getDeviceName(): String = "me.things@${Build.MODEL}"
    }

    fun isEnabled(): Boolean = prefs.getBoolean(KEY_ENABLED, true)

    fun setEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_ENABLED, enabled).apply()
        if (!enabled) {
            runCatching { disconnect() }
        }
    }

    fun isPaired(): Boolean = prefs.getBoolean(KEY_PAIRED, false)

    /** Private key (PKCS#8) and certificate of a pairing in use. Only for the bootstrap that holds the key of this app. */
    fun pairedIdentity(): Pair<ByteArray, ByteArray>? {
        if (!isEnabled() || !isPaired()) return null
        val (key, cert) = loadOrCreateKeyPair()
        return key.encoded to cert.encoded
    }
    @Volatile var onPaired: () -> Unit = {}

    fun isConnected(): Boolean = runCatching { manager.isConnected }.getOrDefault(false)

    fun isReady(): Boolean = isEnabled() && isConnected()

    fun isWifiConnected(): Boolean = runCatching {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
            ?: return@runCatching false
        val active = cm.activeNetwork
        val activeCaps = active?.let { cm.getNetworkCapabilities(it) }
        if (activeCaps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true) {
            return@runCatching true
        }
        @Suppress("DEPRECATION")
        cm.allNetworks.any { net ->
            val caps = cm.getNetworkCapabilities(net)
            caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true &&
                caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }
    }.getOrDefault(false)

    fun startPairingDiscovery() {
        if (pairingMdns?.isRunning == true) return
        runCatching {
            val mdns = AdbMdns(context, AdbMdns.SERVICE_TYPE_TLS_PAIRING) { host: InetAddress?, port: Int ->
                if (host != null && port > 0) {
                    val hostStr = host.hostAddress
                    val prev = discoveredPairingPort.getAndSet(port)
                    discoveredPairingHost = hostStr
                    if (prev != port) {
                        showPairingInputNotification(hostStr ?: "127.0.0.1", port)
                    }
                }
            }
            pairingMdns = mdns
            mdns.start()
        }
    }

    fun stopPairingDiscovery() {
        runCatching { pairingMdns?.stop() }
        pairingMdns = null
        discoveredPairingHost = null
        discoveredPairingPort.set(0)
        cancelPairingNotification()
    }

    private fun ensureNotifChannel(nm: NotificationManager) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                NOTIF_CHANNEL_ID,
                "Wireless ADB Pairing",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = "Enter 6-digit Wireless Debugging pairing code without leaving Settings"
            }
            nm.createNotificationChannel(ch)
        }
    }

    /** Offers the code field again. A dialog discovered in the meantime takes precedence over the failed one. */
    fun showPairingRetryNotification(host: String?, port: Int, error: Throwable?) {
        val newerPort = discoveredPairingPort.get().takeIf { it > 0 }
        showPairingInputNotification(
            host = (if (newerPort != null) discoveredPairingHost else host) ?: "127.0.0.1",
            port = newerPort ?: port,
            message = pairingRetryHint(error, newDialog = newerPort != null && port > 0 && newerPort != port),
        )
    }

    fun showPairingInputNotification(
        host: String,
        port: Int,
        message: String = "Tap \"Enter pairing code\" and type the 6-digit code shown on screen.",
    ) {
        runCatching {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            ensureNotifChannel(nm)
            val remoteInput = RemoteInput.Builder(EXTRA_PAIR_CODE)
                .setLabel("6-digit pairing code")
                .build()
            val replyIntent = Intent(context, AdbPairingReplyReceiver::class.java).apply {
                action = ACTION_PAIR_REPLY
                putExtra(EXTRA_PAIR_HOST, host)
                putExtra(EXTRA_PAIR_PORT, port)
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val replyPi = PendingIntent.getBroadcast(context, 1, replyIntent, flags)
            val action = NotificationCompat.Action.Builder(
                android.R.drawable.ic_menu_send,
                "Enter pairing code",
                replyPi,
            ).addRemoteInput(remoteInput).build()

            val notif = NotificationCompat.Builder(context, NOTIF_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentTitle("me.things Wireless ADB Pairing ($port)")
                .setContentText(message)
                .setStyle(NotificationCompat.BigTextStyle().bigText(message))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setOngoing(false)
                .addAction(action)
                .build()
            nm.notify(NOTIF_ID, notif)
        }
    }

    fun showPairingResultNotification(ok: Boolean, message: String) {
        runCatching {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            ensureNotifChannel(nm)
            val notif = NotificationCompat.Builder(context, NOTIF_CHANNEL_ID)
                .setSmallIcon(if (ok) android.R.drawable.checkbox_on_background else android.R.drawable.stat_notify_error)
                .setContentTitle(if (ok) "me.things Wireless ADB Connected" else "me.things Pairing Failed")
                .setContentText(message)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .build()
            nm.notify(NOTIF_ID, notif)
        }
    }

    private fun cancelPairingNotification() {
        runCatching {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(NOTIF_ID)
        }
    }

    fun openWirelessDebugSettings(): Result<Unit> {
        return try {
            val intent = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                val key = "toggle_adb_wireless"
                putExtra(":settings:fragment_args_key", key)
                putExtra(
                    ":settings:show_fragment_args",
                    Bundle().apply { putString(":settings:fragment_args_key", key) }
                )
            }
            context.startActivity(intent)
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun pair(port: Int?, pairingCode: String, hostOverride: String? = null): Result<String> = withContext(Dispatchers.IO) {
        val cleanCode = pairingCode.replace(Regex("[^0-9]"), "")
        if (cleanCode.length != 6) {
            val msg = "6-digit pairing code required"
            lastError = msg
            return@withContext Result.failure(IllegalArgumentException(msg))
        }
        val targetPort = (port?.takeIf { it > 0 }) ?: discoveredPairingPort.get()
        if (targetPort <= 0) {
            val msg = "Pairing port not found. Keep the \"Pair device with pairing code\" dialog open and reply via the notification."
            lastError = msg
            return@withContext Result.failure(IllegalArgumentException(msg))
        }
        val candidates = linkedSetOf<String>().apply {
            if (!hostOverride.isNullOrBlank()) add(hostOverride)
            discoveredPairingHost?.takeIf { it.isNotBlank() }?.let { add(it) }
            add("127.0.0.1")
        }
        val connected = synchronized(connLock) {
            var lastEx: Exception? = null
            var ok = false
            for (h in candidates) {
                try {
                    if (manager.pair(h, targetPort, cleanCode)) {
                        ok = true
                        break
                    }
                } catch (e: Exception) {
                    lastEx = e
                    // Only an unreachable address is worth trying elsewhere; a wrong code fails everywhere.
                    if (!isAdbHostUnreachable(e)) break
                }
            }
            if (!ok) {
                val msg = lastEx?.message ?: "Pairing failed on port $targetPort (keep Android's pairing dialog open!)"
                lastError = msg
                return@withContext Result.failure(lastEx ?: IllegalStateException(msg))
            }
            prefs.edit()
                .putBoolean(KEY_PAIRED, true)
                .putBoolean(KEY_ENABLED, true)
                .apply()
            stopPairingDiscovery()
            lastError = null
            onPaired()
            runCatching { manager.autoConnect(context, 6_000L) }.getOrDefault(false)
        }
        // Automatically collapse notification shade and bring me.things back to the foreground!
        if (connected) {
            runCatching {
                val pkg = context.packageName
                execShell(
                    "cmd statusbar collapse 2>/dev/null || true; am start -n $pkg/jp.espresso3389.methings.ui.MainActivity",
                    timeoutMs = 6_000L,
                )
            }
        }
        val msg = if (connected) "Paired & connected to Wireless ADB!" else "Paired! Tap Connect once Wireless Debugging is ON."
        Result.success(msg)
    }

    suspend fun connect(port: Int? = null, probeOnly: Boolean = false): Result<String> = withContext(Dispatchers.IO) {
        synchronized(connLock) {
            try {
                if (probeOnly && (!isEnabled() || !isPaired())) {
                    return@withContext Result.failure(IllegalStateException("ADB must be enabled and paired"))
                }
                if (probeOnly) appendAudit("AUTO_BLOCKER_PROBE")
                if (manager.isConnected) {
                    lastError = null
                    return@withContext Result.success("Already connected")
                }
                val cr = context.contentResolver
                val autoBlockerOn = runCatching {
                    Settings.Secure.getInt(cr, "rampart_main_switch_enabled", 0) == 1
                }.getOrDefault(false)
                if (autoBlockerOn) {
                    val msg = "Samsung Auto Blocker is ON (it disables Wireless Debugging). Turn Auto Blocker OFF first."
                    lastError = msg
                    return@withContext Result.failure(WirelessDebuggingUnavailable(msg))
                }
                if (!isWifiConnected()) {
                    val msg = "Wi-Fi is not connected. Android Wireless Debugging requires an active Wi-Fi connection."
                    lastError = msg
                    return@withContext Result.failure(IllegalStateException(msg))
                }
                val ok = if (port != null && port > 0) {
                    manager.connect("127.0.0.1", port)
                } else {
                    manager.autoConnect(context, 10_000L)
                }
                if (!ok) {
                    val msg = "Could not find or connect to Wireless Debugging. Make sure Wi-Fi & Wireless Debugging are ON."
                    lastError = msg
                    return@withContext Result.failure(WirelessDebuggingUnavailable(msg))
                }
                if (!probeOnly) prefs.edit().putBoolean(KEY_PAIRED, true).putBoolean(KEY_ENABLED, true).apply()
                lastError = null
                Result.success("Connected to Wireless ADB (127.0.0.1)")
            } catch (e: Exception) {
                val msg = e.message ?: e.javaClass.simpleName
                lastError = msg
                Result.failure(e)
            }
        }.also { res ->
            if (res.isSuccess && !probeOnly) {
                runCatching { whitelistLinuxTerminalQuietly() }
            }
        }
    }

    fun disconnect() {
        synchronized(connLock) {
            runCatching { manager.disconnect() }
        }
    }

    /**
     * Exempts Android Linux Terminal (AVF) from Doze, background appops restrictions,
     * and standby bucket demotion so the Debian VM stays awake while me.things is active.
     */
    private suspend fun whitelistLinuxTerminalQuietly() {
        runCatching {
            val cmd = """
                if pm path com.android.virtualization.terminal >/dev/null 2>&1; then
                  dumpsys deviceidle whitelist +com.android.virtualization.terminal 2>/dev/null || true
                  cmd appops set com.android.virtualization.terminal RUN_IN_BACKGROUND allow 2>/dev/null || true
                  cmd appops set com.android.virtualization.terminal RUN_ANY_IN_BACKGROUND allow 2>/dev/null || true
                  am set-standby-bucket com.android.virtualization.terminal active 2>/dev/null || true
                fi
            """.trimIndent()
            execShell(cmd, timeoutMs = 8_000L)
        }
    }

    private fun ensureConnectedLocked(): Boolean {
        if (!isEnabled()) return false
        if (runCatching { manager.isConnected }.getOrDefault(false)) return true
        if (!isPaired()) return false
        return runCatching { manager.autoConnect(context, 5_000L) }.getOrDefault(false)
    }

    // Recovery must not enable ADB, pair, or run the normal post-connect setup.
    suspend fun retryPairedConnection(sessionId: String): Boolean = runInterruptible(Dispatchers.IO) {
        synchronized(connLock) {
            if (!isEnabled() || !isPaired() || !isWifiConnected()) return@synchronized false
            val ready = ensureConnectedLocked() && isReady()
            if (ready) lastError = null
            appendAudit("AUTO_BLOCKER_RETRY session=$sessionId ready=$ready")
            ready
        }
    }

    suspend fun execShell(command: String, timeoutMs: Long = 15_000L): ShellResult = withContext(Dispatchers.IO) {
        if (!isEnabled()) {
            return@withContext ShellResult(false, -1, "", "", "Local Wireless ADB is disabled in Settings")
        }
        val cleanCmd = command.trim()
        if (cleanCmd.isEmpty()) {
            return@withContext ShellResult(false, -1, "", "", "command is empty")
        }
        val clampedTimeout = timeoutMs.coerceIn(1_000L, 120_000L)
        appendAudit("EXEC: $cleanCmd")

        synchronized(connLock) {
            if (!ensureConnectedLocked()) {
                val err = "Wireless ADB not connected. Pair/Connect in Settings (requires Wi-Fi & Wireless Debugging ON)."
                lastError = err
                return@withContext ShellResult(false, -1, "", "", err)
            }
            try {
                val marker = "__METHINGS_ADB_RC_${System.nanoTime()}__"
                val connection = manager.adbConnection
                val stream = withDeadline(minOf(clampedTimeout, OPEN_TIMEOUT_MS), { connection?.close() }) {
                    manager.openStream("shell:${wrapShellCommand(cleanCmd, marker)}")
                }
                val output = AdbShellOutput(marker, MAX_OUTPUT_BYTES)
                val readerThread = Thread {
                    try {
                        stream.openInputStream().use { output.readFrom(it) }
                    } catch (_: Exception) {
                    }
                }
                readerThread.start()
                readerThread.join(clampedTimeout)
                val timedOut = readerThread.isAlive
                runCatching { stream.close() }
                if (timedOut) {
                    readerThread.interrupt()
                    return@withContext ShellResult(
                        ok = false,
                        exitCode = 124,
                        stdout = output.text(),
                        stderr = "",
                        error = "Command timed out after ${clampedTimeout}ms",
                    )
                }
                val exitCode = output.exitCode ?: 0
                val cleanOut = output.text()
                lastError = null
                appendAudit("RESULT rc=$exitCode len=${cleanOut.length}")
                ShellResult(ok = exitCode == 0, exitCode = exitCode, stdout = cleanOut, stderr = "")
            } catch (e: Exception) {
                runCatching { manager.disconnect() }
                val msg = e.message ?: e.javaClass.simpleName
                lastError = msg
                appendAudit("ERROR: $msg")
                ShellResult(false, -1, "", "", msg)
            }
        }
    }

    /**
     * Stages an already-downloaded & SHA-256-verified APK into /data/local/tmp via built-in Wireless ADB
     * and launches a detached `nohup sh -c 'sleep 1.2; pm install -r -d ...; am start ...' &`
     * so me.things can update and relaunch itself completely unattended!
     */
    suspend fun selfInstallApkAndRelaunch(apkFile: File, observeFailure: Boolean = false): Result<String> = withContext(Dispatchers.IO) {
        if (BootstrapLink.isBody(context)) return@withContext runCatching {
            // Only the bootstrap can sign this app. It goes on by itself, or asks the user.
            check(BootstrapLink.propose(apkFile, "me.things ${BuildConfig.VERSION_NAME} \u2192 update", "")) { "The new version waits for you in the bootstrap app" }
            "Updating through the bootstrap"
        }
        if (!apkFile.exists() || apkFile.length() < 1024L) {
            return@withContext Result.failure(IllegalArgumentException("APK file missing or too small"))
        }
        if (!isEnabled()) {
            return@withContext Result.failure(IllegalStateException("Local Wireless ADB is disabled"))
        }
        val stagePath = "/data/local/tmp/methings_self_update.apk"
        val logPath = "/data/local/tmp/methings_self_update.log"
        val expectedBytes = apkFile.length()
        appendAudit("SELF_UPDATE start bytes=$expectedBytes file=${apkFile.name}")

        val stageRes = stageFileViaAdb(apkFile, stagePath)
        val stagedBytes = stageRes.getOrElse {
            return@withContext Result.failure(it)
        }

        // 3) Launch detached pm install + am start surviving process death
        val pkg = context.packageName
        val mainActivity = "jp.espresso3389.methings.ui.MainActivity"
        val attempt = System.nanoTime()
        val detachCmd =
            "(setsid sh -c '" +
                "sleep 1.2; " +
                "echo ATTEMPT=$attempt >$logPath; " +
                "pm install -r -d $stagePath >>$logPath 2>&1; " +
                "RC=\$?; echo EXIT=\$RC >>$logPath; " +
                "rm -f $stagePath; " +
                "sleep 0.6; " +
                "am start -n $pkg/$mainActivity >>$logPath 2>&1" +
                "' </dev/null >/dev/null 2>&1 &); sleep 0.3; echo LAUNCHED"

        val launch = execShell(detachCmd, timeoutMs = 8_000L)
        if (!launch.ok) {
            return@withContext Result.failure(IllegalStateException("Failed to launch detached updater: ${launch.error ?: launch.stdout}"))
        }
        appendAudit("SELF_UPDATE detached launched staged=$stagedBytes")
        // Successful replacement kills this process. A rejected install leaves it running.
        if (observeFailure) {
            for (i in 1..12) {
                delay(1_500L)
                if (!isReady()) break
                val log = execShell("head -c 4096 $logPath", timeoutMs = 3_000L)
                if (!log.ok) break
                val result = parseInstallFailure(log.stdout, attempt) ?: continue
                return@withContext Result.failure(IllegalStateException(result))
            }
        }
        Result.success("Detached self-update started ($stagedBytes bytes). App will restart automatically in ~5-15s.")
    }

    /**
     * Installs an arbitrary (non-self) APK file via built-in Wireless ADB (`pm install -r -d [-g]`)
     * and optionally launches its launcher activity.
     */
    suspend fun installExternalApk(
        apkFile: File,
        grantPermissions: Boolean = true,
        launchPackage: String = "",
    ): Result<String> = withContext(Dispatchers.IO) {
        if (!apkFile.exists() || apkFile.length() < 1024L) {
            return@withContext Result.failure(IllegalArgumentException("APK file missing or too small"))
        }
        if (!isEnabled()) {
            return@withContext Result.failure(IllegalStateException("Local Wireless ADB is disabled"))
        }
        val stagePath = "/data/local/tmp/methings_ext_${System.currentTimeMillis()}.apk"
        appendAudit("EXT_INSTALL start bytes=${apkFile.length()} file=${apkFile.name}")
        val stagedBytes = stageFileViaAdb(apkFile, stagePath).getOrElse {
            return@withContext Result.failure(it)
        }
        val gFlag = if (grantPermissions) "-g " else ""
        val instRes = execShell(
            "pm install -r -d $gFlag$stagePath; RC=\$?; rm -f $stagePath; exit \$RC",
            timeoutMs = 90_000L,
        )
        val outText = instRes.stdout.trim()
        if (!instRes.ok || !outText.contains("Success", ignoreCase = true)) {
            appendAudit("EXT_INSTALL failed: $outText")
            return@withContext Result.failure(IllegalStateException("pm install failed: ${outText.ifBlank { instRes.error ?: "unknown" }}"))
        }
        val cleanPkg = launchPackage.trim().takeIf { it.matches(Regex("^[a-zA-Z0-9._]+$")) }.orEmpty()
        if (cleanPkg.isNotEmpty()) {
            execShell("monkey -p $cleanPkg -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1 || true", timeoutMs = 8_000L)
        }
        appendAudit("EXT_INSTALL success bytes=$stagedBytes pkg=${cleanPkg.ifEmpty { apkFile.name }}")
        Result.success("Installed successfully via Wireless ADB ($stagedBytes bytes). $outText")
    }

    /**
     * Stages a local app file into `/data/local/tmp/...` reliably via `getExternalFilesDir(null)`,
     * which `uid=2000 (shell)` can read directly (`ext_data_rw` / `sdcard_rw` group) with zero
     * base64/PTY truncation risk and native filesystem speed.
     */
    private suspend fun stageFileViaAdb(localFile: File, remotePath: String): Result<Long> {
        val expectedBytes = localFile.length()
        if (expectedBytes <= 0L) {
            return Result.failure(IllegalStateException("Local file is empty: ${localFile.name}"))
        }
        val extDir = context.getExternalFilesDir(null)
            ?: return Result.failure(IllegalStateException("External files directory unavailable"))
        extDir.mkdirs()
        val extFile = File(extDir, "adb_stage_${System.currentTimeMillis()}.apk")
        try {
            localFile.inputStream().use { ins ->
                extFile.outputStream().use { out ->
                    ins.copyTo(out, bufferSize = 64 * 1024)
                }
            }
            if (extFile.length() != expectedBytes) {
                return Result.failure(
                    IllegalStateException("Temp stage copy size mismatch: expected=$expectedBytes got=${extFile.length()}")
                )
            }
            val cpRes = execShell(
                "cp '${extFile.absolutePath}' '$remotePath' && chmod 644 '$remotePath'",
                timeoutMs = 60_000L,
            )
            if (!cpRes.ok) {
                return Result.failure(
                    IllegalStateException("ADB cp failed: ${cpRes.error ?: cpRes.stdout}")
                )
            }
            val verify = execShell("stat -c %s '$remotePath' 2>/dev/null || wc -c < '$remotePath'", timeoutMs = 8_000L)
            val stagedBytes = verify.stdout.trim().toLongOrNull() ?: -1L
            if (stagedBytes != expectedBytes) {
                execShell("rm -f '$remotePath'", timeoutMs = 5_000L)
                return Result.failure(
                    IllegalStateException("Staged file size mismatch: expected=$expectedBytes got=$stagedBytes")
                )
            }
            return Result.success(stagedBytes)
        } catch (e: Exception) {
            return Result.failure(IllegalStateException("Failed to stage file via ADB: ${e.message}", e))
        } finally {
            runCatching { extFile.delete() }
        }
    }

    /**
     * 1-Tap zero-PC full device setup via Built-in Wireless ADB:
     * 1) Grants all Android permissions, AppOps, Accessibility, Notification Listener, Battery whitelist, Phantom Process fix.
     * 2) Silently downloads & installs official GitHub Termux arm64 APK if missing.
     * 3) Grants RUN_COMMAND, enables Termux allow-external-apps=true via run-as, and reloads Termux.
     * 4) Starts Ubuntu base environment bootstrap if not yet ready.
     */
    private suspend fun setClipboardTextOnMain(text: String): Boolean {
        val done = CompletableDeferred<Boolean>()
        Handler(Looper.getMainLooper()).post {
            val ok = runCatching {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    ?: return@runCatching false
                cm.setPrimaryClip(ClipData.newPlainText("me.things", text))
                true
            }.getOrDefault(false)
            done.complete(ok)
        }
        return done.await()
    }

    private suspend fun clearClipboardOnMain() {
        val done = CompletableDeferred<Unit>()
        Handler(Looper.getMainLooper()).post {
            runCatching {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                if (cm != null) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        cm.clearPrimaryClip()
                    } else {
                        cm.setPrimaryClip(ClipData.newPlainText("", ""))
                    }
                }
            }
            done.complete(Unit)
        }
        done.await()
    }

    private suspend fun tryAutoBootstrapLinuxTerminal(
        termuxBootstrap: TermuxBootstrapManager,
        accessToken: String,
    ): Boolean {
        if (accessToken.isBlank()) return false
        val avfPkg = TermuxBootstrapManager.LINUX_TERMINAL_PACKAGE
        val pkgCheck = execShell("pm path $avfPkg", timeoutMs = 6_000L)
        if (!pkgCheck.stdout.contains("package:")) return false

        val pkg = context.packageName
        val setupCmd = termuxBootstrap.buildAvfSetupCommand(accessToken)
        autoSetupProgress = 38
        autoSetupLabel = "Opening Linux Terminal to connect automatically..."
        appendSetupLog("Launching Android Linux Terminal (AVF) for automated bootstrap...")

        // Set clipboard while me.things is foreground (required on Android 10+)
        val clipOk = setClipboardTextOnMain(setupCmd)
        if (!clipOk) {
            appendSetupLog("Could not prepare clipboard; falling back to manual setup.")
            return false
        }

        // Resolve launcher activity dynamically so OS updates to activity class names stay supported
        val resolveOut = execShell("cmd package resolve-activity --brief $avfPkg", timeoutMs = 6_000L).stdout
        val component = resolveOut.lineSequence()
            .map { it.trim() }
            .lastOrNull { it.startsWith("$avfPkg/") }
        if (!component.isNullOrBlank()) {
            execShell("am start -n $component", timeoutMs = 8_000L)
        } else {
            execShell("monkey -p $avfPkg -c android.intent.category.LAUNCHER 1", timeoutMs = 8_000L)
        }

        // Wait up to 45s for either (a) existing AVF runner waking up, or (b) Debian shell tab ready
        autoSetupProgress = 42
        autoSetupLabel = "Waiting for Debian VM shell in Linux Terminal..."
        var shellReady = false
        var sawInstallerPrompt = false
        for (attempt in 1..30) {
            delay(1_500L)
            if (termuxBootstrap.probeLinuxTerminal()) {
                clearClipboardOnMain()
                execShell("am start -n $pkg/jp.espresso3389.methings.ui.MainActivity", timeoutMs = 8_000L)
                appendSetupLog("Linux Terminal runner woke up and connected!")
                return true
            }
            val a11y = AgentAccessibilityService.instance.value
            if (a11y != null) {
                val tree = runCatching { a11y.dumpUiTree(60) }.getOrNull()
                if (tree?.packageName == avfPkg) {
                    val texts = tree.elements.mapNotNull { it.text }.filter { it.isNotBlank() }
                    val hasShellTab = texts.any { t ->
                        t.contains("@") && (t.contains(":") || t.contains("~") || t.contains("debian", ignoreCase = true))
                    }
                    if (hasShellTab) {
                        shellReady = true
                        break
                    }
                    if (!sawInstallerPrompt && texts.any { t ->
                            t.contains("Install", ignoreCase = true) ||
                                t.contains("Download", ignoreCase = true) ||
                                t.contains("インストール") ||
                                t.contains("ダウンロード")
                        }
                    ) {
                        sawInstallerPrompt = true
                        appendSetupLog("Linux Terminal is initializing/downloading its Debian image; waiting...")
                    }
                }
            } else if (attempt >= 8) {
                // Accessibility not bound yet: check window focus and proceed once Terminal is foreground
                val focus = execShell("dumpsys window | grep mCurrentFocus", timeoutMs = 5_000L).stdout
                if (focus.contains(avfPkg)) {
                    shellReady = true
                    break
                }
            }
        }

        if (!shellReady) {
            clearClipboardOnMain()
            execShell("am start -n $pkg/jp.espresso3389.methings.ui.MainActivity", timeoutMs = 8_000L)
            appendSetupLog("Debian shell prompt did not appear in time; showing manual command.")
            return false
        }

        // Tap terminal viewport, paste via KEYCODE_PASTE (279), press ENTER (66), then immediately clear clipboard
        autoSetupProgress = 46
        autoSetupLabel = "Sending bootstrap command to Linux Terminal..."
        appendSetupLog("Debian shell detected. Pasting & running bootstrap command...")
        val dm = context.resources.displayMetrics
        val cx = (dm.widthPixels / 2).coerceAtLeast(100)
        val cy = (dm.heightPixels * 0.42f).toInt().coerceAtLeast(240)
        execShell("input tap $cx $cy; sleep 0.4; input keyevent 279; sleep 0.4; input keyevent 66", timeoutMs = 10_000L)
        delay(500L)
        clearClipboardOnMain()

        // Poll for runner startup (up to 45s) and auto-return to me.things as soon as connected
        autoSetupProgress = 50
        autoSetupLabel = "Installing Debian runner in Linux Terminal..."
        for (attempt in 1..22) {
            delay(2_000L)
            if (termuxBootstrap.probeLinuxTerminal()) {
                execShell("am start -n $pkg/jp.espresso3389.methings.ui.MainActivity", timeoutMs = 8_000L)
                appendSetupLog("Linux Terminal runner installed and connected! Returned to me.things.")
                return true
            }
        }

        execShell("am start -n $pkg/jp.espresso3389.methings.ui.MainActivity", timeoutMs = 8_000L)
        appendSetupLog("Linux Terminal runner did not respond in time; you can check Terminal or retry.")
        return false
    }

    suspend fun runOneTapAutoSetup(
        termuxBootstrap: TermuxBootstrapManager,
        selectedCliIds: List<String> = emptyList(),
        accessToken: String = "",
    ): Result<String> = withContext(Dispatchers.IO) {
        if (autoSetupRunning) return@withContext Result.failure(IllegalStateException("Auto-setup already running"))
        if (!isEnabled()) return@withContext Result.failure(IllegalStateException("Built-in Wireless ADB is disabled"))
        autoSetupRunning = true
        autoSetupDone = false
        autoSetupProgress = 5
        autoSetupError = null
        autoSetupLabel = "Connecting to Wireless ADB..."
        synchronized(setupLogLock) { autoSetupLogs.clear() }
        appendSetupLog("Auto-setup started (CLIs: ${if (selectedCliIds.isEmpty()) "none" else selectedCliIds.joinToString(",")})")
        try {
            val connected = synchronized(connLock) { ensureConnectedLocked() }
            if (!connected) {
                val msg = "Wireless ADB not connected. Pair/Connect first."
                autoSetupError = msg
                appendSetupLog("ERROR: $msg")
                return@withContext Result.failure(IllegalStateException(msg))
            }
            appendSetupLog("Wireless ADB connected (UID 2000).")

            // 1) All Android permissions, AppOps, Accessibility, Notification Listener, Battery & Phantom Process Killer fix
            autoSetupProgress = 12
            autoSetupLabel = "Granting Android permissions & services..."
            appendSetupLog("Granting Android permissions, AppOps, Accessibility, Notification Listener & battery whitelist...")
            val pkg = context.packageName
            val a11yComp = "$pkg/jp.espresso3389.methings.accessibility.AgentAccessibilityService"
            val notifComp = "$pkg/jp.espresso3389.methings.notification.AgentNotificationListener"
            val permCmd = """
                appops set $pkg ACCESS_RESTRICTED_SETTINGS allow 2>/dev/null || true
                appops set $pkg SYSTEM_ALERT_WINDOW allow 2>/dev/null || true
                appops set $pkg REQUEST_INSTALL_PACKAGES allow 2>/dev/null || true
                cmd appops set $pkg RUN_IN_BACKGROUND allow 2>/dev/null || true
                cmd appops set $pkg RUN_ANY_IN_BACKGROUND allow 2>/dev/null || true
                pm grant $pkg android.permission.CAMERA 2>/dev/null || true
                pm grant $pkg android.permission.ACCESS_FINE_LOCATION 2>/dev/null || true
                pm grant $pkg android.permission.ACCESS_COARSE_LOCATION 2>/dev/null || true
                pm grant $pkg android.permission.POST_NOTIFICATIONS 2>/dev/null || true
                pm grant $pkg android.permission.RECORD_AUDIO 2>/dev/null || true
                pm grant $pkg android.permission.BLUETOOTH_SCAN 2>/dev/null || true
                pm grant $pkg android.permission.BLUETOOTH_CONNECT 2>/dev/null || true
                pm grant $pkg android.permission.READ_MEDIA_IMAGES 2>/dev/null || true
                dumpsys deviceidle whitelist +$pkg 2>/dev/null || true
                am set-standby-bucket $pkg active 2>/dev/null || true
                CUR_A11Y=${'$'}(settings get secure enabled_accessibility_services 2>/dev/null | tr -d '\r\n')
                case ":${'$'}CUR_A11Y:" in
                  *":$a11yComp:"*) ;;
                  *)
                    if [ -z "${'$'}CUR_A11Y" ] || [ "${'$'}CUR_A11Y" = "null" ]; then
                      settings put secure enabled_accessibility_services "$a11yComp"
                    else
                      settings put secure enabled_accessibility_services "${'$'}CUR_A11Y:$a11yComp"
                    fi
                    ;;
                esac
                settings put secure accessibility_enabled 1 2>/dev/null || true
                cmd notification allow_listener "$notifComp" 2>/dev/null || true
                CUR_NL=${'$'}(settings get secure enabled_notification_listeners 2>/dev/null | tr -d '\r\n')
                case ":${'$'}CUR_NL:" in
                  *":$notifComp:"*) ;;
                  *)
                    if [ -z "${'$'}CUR_NL" ] || [ "${'$'}CUR_NL" = "null" ]; then
                      settings put secure enabled_notification_listeners "$notifComp"
                    else
                      settings put secure enabled_notification_listeners "${'$'}CUR_NL:$notifComp"
                    fi
                    ;;
                esac
                device_config set_sync_disabled_for_tests persistent 2>/dev/null || true
                device_config put activity_manager max_phantom_processes 2147483647 2>/dev/null || true
                settings put global settings_enable_monitor_phantom_procs false 2>/dev/null || true
                echo PERMS_OK
            """.trimIndent()
            execShell(permCmd, timeoutMs = 20_000L)
            appendSetupLog("Android permissions & services configured.")

            val selectedClis = selectedCliIds.mapNotNull { id ->
                CliHarness.entries.firstOrNull { it.id == id }
            }.distinct()

            // If user selected Android Linux Terminal (AVF), skip Termux install/bootstrap
            if (termuxBootstrap.status.value.backend == LinuxBackend.LINUX_TERMINAL) {
                autoSetupProgress = 35
                autoSetupLabel = "Checking Android Linux Terminal..."
                appendSetupLog("Backend = Linux Terminal (AVF). Whitelisting terminal app...")
                execShell(
                    "dumpsys deviceidle whitelist +com.android.virtualization.terminal 2>/dev/null || true; " +
                        "cmd appops set com.android.virtualization.terminal RUN_IN_BACKGROUND allow 2>/dev/null || true; " +
                        "cmd appops set com.android.virtualization.terminal RUN_ANY_IN_BACKGROUND allow 2>/dev/null || true; " +
                        "am set-standby-bucket com.android.virtualization.terminal active 2>/dev/null || true",
                    timeoutMs = 8_000L,
                )
                var avfOk = termuxBootstrap.probeLinuxTerminal()
                if (!avfOk && accessToken.isNotBlank()) {
                    avfOk = tryAutoBootstrapLinuxTerminal(termuxBootstrap, accessToken)
                }
                termuxBootstrap.refreshStatus()
                if (!avfOk) {
                    autoSetupProgress = 50
                    autoSetupLabel = "Waiting for Linux Terminal connection..."
                    appendSetupLog("Linux Terminal runner not reachable yet. Complete one-time setup in Linux Terminal.")
                    appendAudit("AUTO_SETUP perms ok, waiting linux_terminal")
                    return@withContext Result.success("Permissions granted. Connect Linux Terminal to install CLIs.")
                }
                appendSetupLog("Linux Terminal connected!")
            } else {
                // 2) Install Termux silently if missing
                autoSetupProgress = 22
                autoSetupLabel = "Checking Termux..."
                val termuxCheck = execShell("pm list packages com.termux", timeoutMs = 8_000L)
                if (!termuxCheck.stdout.contains("package:com.termux")) {
                    autoSetupLabel = "Downloading official Termux arm64 APK..."
                    appendSetupLog("Termux not installed. Downloading official GitHub arm64 APK...")
                    var apkUrl = "https://github.com/termux/termux-app/releases/download/v0.118.1/termux-app_v0.118.1+github-debug_arm64-v8a.apk"
                    runCatching {
                        val relReq = Request.Builder()
                            .url("https://api.github.com/repos/termux/termux-app/releases/latest")
                            .header("User-Agent", "methings-auto-setup")
                            .build()
                        httpClient.newCall(relReq).execute().use { resp ->
                            if (resp.isSuccessful) {
                                val j = JSONObject(resp.body?.string().orEmpty())
                                val assets = j.optJSONArray("assets")
                                if (assets != null) {
                                    for (i in 0 until assets.length()) {
                                        val a = assets.optJSONObject(i) ?: continue
                                        val name = a.optString("name", "")
                                        if (name.contains("arm64-v8a") && name.endsWith(".apk")) {
                                            val u = a.optString("browser_download_url", "")
                                            if (u.startsWith("https://")) {
                                                apkUrl = u
                                                break
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    val tmpApk = File(context.cacheDir, "termux_auto_setup.apk")
                    val dlReq = Request.Builder().url(apkUrl).header("User-Agent", "methings-auto-setup").build()
                    httpClient.newCall(dlReq).execute().use { resp ->
                        if (!resp.isSuccessful) throw IllegalStateException("Termux download HTTP ${resp.code}")
                        resp.body!!.byteStream().use { ins -> tmpApk.outputStream().use { out -> ins.copyTo(out) } }
                    }
                    val header = ByteArray(2)
                    val headerRead = tmpApk.inputStream().use { it.read(header) }
                    if (tmpApk.length() < 1_000_000L || headerRead < 2 || header[0] != 0x50.toByte() || header[1] != 0x4B.toByte()) {
                        val sz = tmpApk.length()
                        runCatching { tmpApk.delete() }
                        throw IllegalStateException("Downloaded Termux APK is invalid (size=$sz bytes, url=$apkUrl)")
                    }
                    appendSetupLog("Downloaded Termux APK (${tmpApk.length() / 1024 / 1024} MB). Installing silently...")
                    autoSetupProgress = 32
                    autoSetupLabel = "Installing Termux silently via ADB..."
                    val remoteTermux = "/data/local/tmp/methings_termux_setup.apk"
                    val stageRes = stageFileViaAdb(tmpApk, remoteTermux)
                    runCatching { tmpApk.delete() }
                    if (stageRes.isFailure) {
                        throw stageRes.exceptionOrNull() ?: IllegalStateException("Failed to stage Termux APK")
                    }
                    val instRes = execShell("pm install -r -g $remoteTermux; RC=\$?; rm -f $remoteTermux; exit \$RC", timeoutMs = 60_000L)
                    if (!instRes.ok) {
                        throw IllegalStateException("Termux pm install failed: ${instRes.stdout}")
                    }
                    appendSetupLog("Termux installed successfully.")
                } else {
                    appendSetupLog("Termux already installed (skipped).")
                }

                // 3) Configure Termux RUN_COMMAND + allow-external-apps=true via run-as, and initialize Termux bootstrap if freshly installed
                autoSetupProgress = 38
                autoSetupLabel = "Configuring Termux external-apps & permissions..."
                val termuxCfgCmd = """
                    pm grant $pkg com.termux.permission.RUN_COMMAND 2>/dev/null || true
                    dumpsys deviceidle whitelist +com.termux 2>/dev/null || true
                    run-as com.termux sh -c 'mkdir -p /data/data/com.termux/files/home/.termux; (grep -qxF "allow-external-apps=true" /data/data/com.termux/files/home/.termux/termux.properties 2>/dev/null || echo "allow-external-apps=true" >> /data/data/com.termux/files/home/.termux/termux.properties)' 2>/dev/null || true
                    am force-stop com.termux 2>/dev/null || true
                    echo TERMUX_CFG_OK
                """.trimIndent()
                execShell(termuxCfgCmd, timeoutMs = 15_000L)

                val bashCheck = execShell("run-as com.termux test -x /data/data/com.termux/files/usr/bin/bash && echo BASH_READY", timeoutMs = 8_000L)
                if (!bashCheck.stdout.contains("BASH_READY")) {
                    autoSetupProgress = 42
                    autoSetupLabel = "Initializing Termux bootstrap (auto-returning)..."
                    appendSetupLog("Launching Termux once to unpack usr/bin/bash bootstrap...")
                    execShell("am start -n com.termux/.app.TermuxActivity", timeoutMs = 8_000L)
                    var bashReady = false
                    for (attempt in 1..30) {
                        delay(1500L)
                        val chk = execShell("run-as com.termux test -x /data/data/com.termux/files/usr/bin/bash && echo BASH_READY", timeoutMs = 6_000L)
                        if (chk.stdout.contains("BASH_READY")) {
                            bashReady = true
                            break
                        }
                    }
                    if (!bashReady) {
                        throw IllegalStateException("Termux bootstrap did not complete in time. Open Termux once and retry Auto-Setup.")
                    }
                    delay(1200L)
                    execShell(
                        "run-as com.termux sh -c 'mkdir -p /data/data/com.termux/files/home/.termux; (grep -qxF \"allow-external-apps=true\" /data/data/com.termux/files/home/.termux/termux.properties 2>/dev/null || echo \"allow-external-apps=true\" >> /data/data/com.termux/files/home/.termux/termux.properties)' 2>/dev/null || true; " +
                            "am start -n $pkg/jp.espresso3389.methings.ui.MainActivity",
                        timeoutMs = 10_000L,
                    )
                    delay(800L)
                    appendSetupLog("Termux bootstrap unpacked & returned to me.things.")
                } else {
                    appendSetupLog("Termux bootstrap & external-apps ready (skipped).")
                }
                termuxBootstrap.markExternalAppsReadyManually()
                termuxBootstrap.refreshStatus()

                // 4) Install Ubuntu base environment and wait until ready
                autoSetupProgress = 48
                val tState = termuxBootstrap.status.value
                if (!tState.baseUbuntuReady) {
                    if (tState.runningJobLabel == null) {
                        autoSetupLabel = "Installing Ubuntu base environment..."
                        appendSetupLog("Starting Ubuntu base environment setup (proot-distro + Node.js)...")
                        val r = termuxBootstrap.installBaseUbuntu()
                        if (r.isFailure) {
                            throw IllegalStateException("Ubuntu setup failed to start: ${r.exceptionOrNull()?.message}")
                        }
                    } else {
                        appendSetupLog("Ubuntu setup already in progress; waiting...")
                    }
                    var lastSeenLog = ""
                    val deadline = System.currentTimeMillis() + 12 * 60_000L
                    while (System.currentTimeMillis() < deadline) {
                        delay(1500L)
                        val cur = termuxBootstrap.status.value
                        val live = cur.runningJobLabel ?: cur.statusText
                        if (live.isNotBlank() && live != lastSeenLog) {
                            lastSeenLog = live
                            autoSetupLabel = live
                            appendSetupLog(live)
                        }
                        if (cur.jobProgress > 0) {
                            autoSetupProgress = 48 + (cur.jobProgress * 22 / 100)
                        }
                        if (cur.baseUbuntuReady && cur.runningJobLabel == null) {
                            appendSetupLog("Ubuntu base environment ready!")
                            break
                        }
                        if (cur.runningJobLabel == null && !cur.baseUbuntuReady) {
                            val err = cur.errorText ?: "Ubuntu base setup stopped unexpectedly."
                            throw IllegalStateException(err)
                        }
                    }
                    if (!termuxBootstrap.status.value.baseUbuntuReady) {
                        throw IllegalStateException("Ubuntu base setup timed out.")
                    }
                } else {
                    appendSetupLog("Ubuntu base environment already ready (skipped).")
                }
            }

            // 5) Install selected CLI harnesses (skip already-installed ones)
            autoSetupProgress = 72
            termuxBootstrap.syncRealCliStates(force = true)
            delay(800L)
            if (selectedClis.isNotEmpty()) {
                val perCliSpan = 26 / selectedClis.size.coerceAtLeast(1)
                selectedClis.forEachIndexed { idx, cli ->
                    val baseProg = 72 + idx * perCliSpan
                    autoSetupProgress = baseProg
                    val curInstalled = termuxBootstrap.status.value.installedClis
                    if (cli in curInstalled) {
                        appendSetupLog("${cli.displayName}: already installed (skipped).")
                    } else {
                        autoSetupLabel = "Installing ${cli.displayName}..."
                        appendSetupLog("Installing ${cli.displayName}...")
                        val ir = termuxBootstrap.installCli(cli)
                        if (ir.isFailure) {
                            throw IllegalStateException("${cli.displayName} install failed to start: ${ir.exceptionOrNull()?.message}")
                        }
                        var lastSeenLog = ""
                        val deadline = System.currentTimeMillis() + 8 * 60_000L
                        while (System.currentTimeMillis() < deadline) {
                            delay(1500L)
                            val cur = termuxBootstrap.status.value
                            val live = cur.runningJobLabel ?: cur.statusText
                            if (live.isNotBlank() && live != lastSeenLog) {
                                lastSeenLog = live
                                autoSetupLabel = live
                                appendSetupLog(live)
                            }
                            if (cur.jobProgress > 0) {
                                autoSetupProgress = baseProg + (cur.jobProgress * perCliSpan / 100)
                            }
                            if (cur.installingCli == null && cur.runningJobLabel == null) {
                                if (cli in cur.installedClis) {
                                    appendSetupLog("${cli.displayName} installed successfully!")
                                } else {
                                    val err = cur.errorText ?: "${cli.displayName} installation did not complete."
                                    throw IllegalStateException(err)
                                }
                                break
                            }
                        }
                    }
                }
                if (termuxBootstrap.status.value.authenticatedClis.isEmpty()) {
                    termuxBootstrap.selectActiveCli(selectedClis.first())
                }
            }

            autoSetupProgress = 100
            autoSetupDone = true
            autoSetupLabel = "Setup complete!"
            appendSetupLog("All setup steps completed!")
            appendAudit("AUTO_SETUP completed clis=${selectedClis.joinToString(",") { it.id }}")
            Result.success("1-Tap Auto-Setup complete!")
        } catch (e: Exception) {
            val msg = e.message ?: e.javaClass.simpleName
            autoSetupError = msg
            appendSetupLog("ERROR: $msg")
            appendAudit("AUTO_SETUP error: $msg")
            Result.failure(e)
        } finally {
            autoSetupRunning = false
        }
    }

    fun getStatusJson(): JSONObject = JSONObject().apply {
        val paired = isPaired()
        val connected = isConnected()
        val enabled = isEnabled()
        val wifiOk = isWifiConnected()
        val cr = context.contentResolver
        val autoBlockerOn = runCatching {
            Settings.Secure.getInt(cr, "rampart_main_switch_enabled", 0) == 1
        }.getOrDefault(false)
        val unavailableReason = when {
            connected -> null
            !enabled -> "Built-in Wireless ADB is disabled in me.things Settings."
            autoBlockerOn -> "Samsung Auto Blocker is ON (blocks Wireless Debugging)."
            !wifiOk -> "Wi-Fi is not connected (Android Wireless Debugging requires Wi-Fi)."
            else -> null
        }
        put("paired", paired)
        put("connected", connected)
        put("enabled", enabled)
        put("ready", enabled && connected)
        put("wifi_connected", wifiOk)
        put("can_connect", unavailableReason == null)
        put("unavailable_reason", unavailableReason ?: JSONObject.NULL)
        put("discovered_pairing_port", discoveredPairingPort.get())
        put("last_error", lastError ?: JSONObject.NULL)
        put("auto_setup_running", autoSetupRunning)
        put("auto_setup_done", autoSetupDone)
        put("auto_setup_progress", autoSetupProgress)
        put("auto_setup_label", autoSetupLabel ?: JSONObject.NULL)
        put("auto_setup_error", autoSetupError ?: JSONObject.NULL)
        val logsArr = JSONArray()
        synchronized(setupLogLock) {
            autoSetupLogs.forEach { logsArr.put(it) }
        }
        put("auto_setup_logs", logsArr)
    }

    private fun appendAudit(line: String) {
        runCatching {
            val ts = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(Date())
            auditLogFile.appendText("[$ts] $line\n")
            if (auditLogFile.length() > 128 * 1024) {
                val tail = auditLogFile.readText().takeLast(64 * 1024)
                auditLogFile.writeText(tail)
            }
        }
    }

    private fun loadOrCreateKeyPair(): Pair<PrivateKey, Certificate> {
        val privFile = File(keyDir, "adb_priv.pk8")
        val certFile = File(keyDir, "adb_cert.der")
        if (privFile.exists() && certFile.exists()) {
            runCatching {
                val kf = KeyFactory.getInstance("RSA")
                val priv = kf.generatePrivate(PKCS8EncodedKeySpec(privFile.readBytes()))
                val cf = CertificateFactory.getInstance("X.509")
                val cert = cf.generateCertificate(ByteArrayInputStream(certFile.readBytes()))
                return priv to cert
            }
        }
        val kpg = KeyPairGenerator.getInstance("RSA").apply { initialize(2048, SecureRandom()) }
        val kp = kpg.generateKeyPair()
        val certDer = buildSelfSignedX509Der(kp.private, kp.public.encoded)
        privFile.writeBytes(kp.private.encoded)
        certFile.writeBytes(certDer)
        val cf = CertificateFactory.getInstance("X.509")
        val cert = cf.generateCertificate(ByteArrayInputStream(certDer))
        return kp.private to cert
    }

    /**
     * Minimal zero-dependency RFC 5280 self-signed X.509 v3 certificate DER builder
     * using pure JDK SHA256withRSA Signature.
     */
    private fun buildSelfSignedX509Der(privateKey: PrivateKey, publicKeySpkiDer: ByteArray): ByteArray {
        fun derLen(len: Int): ByteArray = when {
            len < 0x80 -> byteArrayOf(len.toByte())
            len < 0x100 -> byteArrayOf(0x81.toByte(), len.toByte())
            else -> byteArrayOf(0x82.toByte(), (len ushr 8).toByte(), (len and 0xFF).toByte())
        }
        fun derTlv(tag: Int, vararg parts: ByteArray): ByteArray {
            val total = parts.sumOf { it.size }
            val out = ByteArrayOutputStream(total + 4)
            out.write(tag)
            out.write(derLen(total))
            for (p in parts) out.write(p)
            return out.toByteArray()
        }
        fun derInt(v: BigInteger): ByteArray = derTlv(0x02, v.toByteArray())
        fun derUtcTime(date: Date): ByteArray {
            val fmt = java.text.SimpleDateFormat("yyMMddHHmmss'Z'", java.util.Locale.US).apply {
                timeZone = java.util.TimeZone.getTimeZone("UTC")
            }
            return derTlv(0x17, fmt.format(date).toByteArray(StandardCharsets.US_ASCII))
        }

        // AlgorithmIdentifier: sha256WithRSAEncryption (1.2.840.113549.1.1.11) + NULL
        val oidSha256Rsa = derTlv(
            0x06,
            byteArrayOf(0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(), 0x0D, 0x01, 0x01, 0x0B)
        )
        val sigAlg = derTlv(0x30, oidSha256Rsa, byteArrayOf(0x05, 0x00))

        // Name: CN=me.things (OID 2.5.4.3 = 55 04 03)
        val oidCn = derTlv(0x06, byteArrayOf(0x55, 0x04, 0x03))
        val cnVal = derTlv(0x0C, "me.things".toByteArray(StandardCharsets.UTF_8))
        val dn = derTlv(0x30, derTlv(0x31, derTlv(0x30, oidCn, cnVal)))

        val serial = BigInteger(63, SecureRandom()).abs().add(BigInteger.ONE)
        val now = System.currentTimeMillis()
        val validity = derTlv(
            0x30,
            derUtcTime(Date(now - 24L * 60 * 60 * 1000)),
            derUtcTime(Date(now + 10L * 365 * 24 * 60 * 60 * 1000)),
        )
        val versionV3 = derTlv(0xA0, derInt(BigInteger.valueOf(2)))

        val tbsDer = derTlv(0x30, versionV3, derInt(serial), sigAlg, dn, validity, dn, publicKeySpkiDer)
        val sigBytes = Signature.getInstance("SHA256withRSA").apply {
            initSign(privateKey)
            update(tbsDer)
        }.sign()
        val sigBitString = derTlv(0x03, byteArrayOf(0x00), sigBytes)
        return derTlv(0x30, tbsDer, sigAlg, sigBitString)
    }
}

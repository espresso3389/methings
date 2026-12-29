package jp.espresso3389.methings.service

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.util.Base64
import androidx.core.content.ContextCompat
import jp.espresso3389.methings.BuildConfig
import jp.espresso3389.methings.MethingsApp
import jp.espresso3389.methings.accessibility.AccessMode
import jp.espresso3389.methings.accessibility.AccessibilityPolicy
import jp.espresso3389.methings.accessibility.AgentAccessibilityService
import jp.espresso3389.methings.accessibility.UnlockKind
import jp.espresso3389.methings.agent.LlmProvider
import jp.espresso3389.methings.agent.ToolCall
import jp.espresso3389.methings.body.BootstrapLink
import jp.espresso3389.methings.body.BatteryHint
import jp.espresso3389.methings.device.GitHubIssueWatcher
import jp.espresso3389.methings.device.PeerMeshController
import jp.espresso3389.methings.device.isAdbDiscoveryFailure
import jp.espresso3389.methings.notification.AgentNotificationListener
import jp.espresso3389.methings.update.AppUpdater
import jp.espresso3389.methings.update.OtaProgressState
import jp.espresso3389.methings.update.PeerApkInfo
import jp.espresso3389.methings.update.PeerAppUpdate
import jp.espresso3389.methings.update.PeerBuildTrust
import jp.espresso3389.methings.update.UpdateManifest
import jp.espresso3389.methings.util.SharedFiles
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Loopback-only (127.0.0.1:33390) External AI Control & MCP Bridge (`adb forward tcp:33390 tcp:33390`).
 *
 * REST routes:
 *   GET  /status
 *   GET  /settings
 *   POST /settings            (update model, provider, base_url, autonomous_mode, system_prompt, etc.)
 *   GET  /tools               (list all ToolRegistry specs)
 *   POST /tool                (execute any device/camera/serial/script tool directly)
 *   POST /chat                (send prompt to in-phone agent)
 *   POST /cancel | /compact
 *   GET  /entries?last=20
 *   GET  /sessions | POST /sessions/new | POST /sessions/switch | DELETE /sessions?id=...
 *   GET  /memory   | POST /memory       | DELETE /memory?key=...
 *   GET  /programs | POST /programs     | POST /programs/run
 *
 * MCP Streamable HTTP (JSON-RPC 2.0):
 *   POST /mcp                 (initialize, tools/list, tools/call)
 */
class DebugBridgeServer(
    private val app: MethingsApp,
    private val port: Int = 33390,
) {
    private val sharedFiles = SharedFiles(app)
    private val running = AtomicBoolean(false)
    private val listenRuns = AtomicInteger()
    private val executor = Executors.newCachedThreadPool()
    private val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val prefs = app.getSharedPreferences("remote_access_prefs", Context.MODE_PRIVATE)
    private val uiPrefs = app.getSharedPreferences("methings_ui_prefs", Context.MODE_PRIVATE)
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var lanEnabled: Boolean = prefs.getBoolean("lan_enabled", false)
    @Volatile private var boundAllInterfaces: Boolean = false
    @Volatile private var accessToken: String = prefs.getString("access_token", null)?.takeIf { it.length >= 6 }
        ?: generateToken().also { prefs.edit().putString("access_token", it).apply() }
    @Volatile private var autoBlockerWatchJob: kotlinx.coroutines.Job? = null
    @Volatile private var activeWebApp: JSONObject? = null
    @Volatile var onActiveWebAppChanged: ((title: String?) -> Unit)? = null
    private val callerSessionIdLocal = ThreadLocal<String?>()

    private inline fun <T> withCallerSession(runId: String?, sessionId: String?, block: () -> T): T {
        val prev = callerSessionIdLocal.get()
        val resolved = app.agentRunner.resolveSessionIdForCaller(runId, sessionId)
        callerSessionIdLocal.set(resolved)
        return try {
            block()
        } finally {
            if (prev == null) callerSessionIdLocal.remove() else callerSessionIdLocal.set(prev)
        }
    }

    private fun setActiveWebApp(next: JSONObject?) {
        activeWebApp = next
        val isPhoneHost = next != null && next.optString("host", "phone").ifBlank { "phone" } == "phone"
        val title = if (isPhoneHost) next?.optString("title", "")?.ifBlank { next.optString("id", "") } else null
        runCatching { onActiveWebAppChanged?.invoke(title) }
    }

    fun hideActiveWebApp() {
        setActiveWebApp(null)
    }
    private fun webAppsDir(): File = File(app.filesDir, "web_apps").apply { mkdirs() }
    private fun sanitizeAppId(raw: String): String =
        raw.trim().lowercase().replace(Regex("[^a-z0-9_-]"), "_").take(48).ifBlank { "app_${System.currentTimeMillis() % 100000}" }
    private fun sanitizeAppHost(raw: String): String {
        val clean = raw.trim().replace(Regex("[^a-zA-Z0-9_:-]"), "").take(64)
        return if (clean == "phone" || clean.startsWith("web:")) clean else "phone"
    }

    init {
        app.remoteRelayController.localAuthTokenProvider = { accessToken }
        app.toolRegistry.callerSessionProvider = {
            callerSessionIdLocal.get()?.trim().orEmpty().ifEmpty { app.agentRunner.activeSessionId.value }
        }
        app.toolRegistry.capabilitiesProvider = { buildCapabilitiesJson() }
        app.toolRegistry.appActionHandler = { action, args -> handleAppAction(action, args) }
        app.toolRegistry.localBaseUrlProvider = {
            val p = if (app.termuxBootstrap.status.value.backend == LinuxBackend.LINUX_TERMINAL) {
                app.termuxBootstrap.getActiveAvfProxyPort()
            } else {
                port
            }
            "http://127.0.0.1:$p"
        }
        app.toolRegistry.avfRfc2217ProxyProvider = {
            if (app.termuxBootstrap.status.value.backend == LinuxBackend.LINUX_TERMINAL) {
                app.termuxBootstrap.ensureAvfRfc2217ProxyPort()
            } else {
                null
            }
        }
    }

    private fun generateToken(): String {
        val chars = "abcdefghjkmnpqrstuvwxyz23456789"
        val rnd = SecureRandom()
        return buildString(8) { repeat(8) { append(chars[rnd.nextInt(chars.length)]) } }
    }

    fun getLanIpAddress(): String? {
        return runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching null
            var fallback: String? = null
            for (ni in ifaces) {
                if (!ni.isUp || ni.isLoopback) continue
                for (addr in ni.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (ni.name.startsWith("wlan") || ni.name.startsWith("eth")) return@runCatching ip
                        if (fallback == null) fallback = ip
                    }
                }
            }
            fallback
        }.getOrNull()
    }

    fun getRemoteUrl(): String? {
        val ip = getLanIpAddress() ?: return null
        return "http://$ip:$port/?token=$accessToken"
    }

    private fun shouldBindAllInterfaces(): Boolean {
        return lanEnabled || app.termuxBootstrap.status.value.backend == LinuxBackend.LINUX_TERMINAL
    }

    private fun ensureBindMatchesConfig() {
        if (shouldBindAllInterfaces() != boundAllInterfaces) {
            bgScope.launch {
                kotlinx.coroutines.delay(150L)
                rebindServer()
            }
        }
    }

    private fun isAvfBridgeClient(sock: Socket): Boolean {
        val localAddr = sock.localAddress ?: return false
        val remoteAddr = sock.inetAddress ?: return false
        if (localAddr.isLoopbackAddress || remoteAddr.isLoopbackAddress) return true
        val niName = runCatching { NetworkInterface.getByInetAddress(localAddr)?.name?.lowercase() }
            .getOrNull() ?: return false
        // When LAN remote access is OFF, reject external/Wi-Fi/cellular/tethering interfaces.
        val externalPrefixes = listOf(
            "wlan", "swlan", "ap", "p2p", "eth", "rmnet", "ccmni", "wwan", "clat",
            "rndis", "usb", "ncm", "bt-pan", "tun", "wg", "tailscale"
        )
        if (externalPrefixes.any { niName.startsWith(it) }) return false
        return localAddr.isSiteLocalAddress || localAddr.isLinkLocalAddress
    }

    private fun rebindServer() {
        val old = serverSocket
        serverSocket = null
        runCatching { old?.close() }
        if (running.get()) {
            startAcceptLoop()
        }
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        startAcceptLoop()
        app.remoteRelayController.restoreIfActive()
        app.peerMeshController.syncStandby()
        app.toolRegistry.localAdbController.startAutoReconnect()
    }

    private fun startAcceptLoop() {
        val run = listenRuns.incrementAndGet()
        val wanted = { running.get() && listenRuns.get() == run }
        executor.execute {
            try {
                // The other me.things of this phone may still hold the port for a moment after a move.
                val ss = bindPersistently(wanted, onFirstFailure = {
                    android.util.Log.w("DebugBridgeServer", "Port $port is not free yet, trying again: $it")
                }) {
                    val bindAll = shouldBindAllInterfaces()
                    boundAllInterfaces = bindAll
                    InetSocketAddress(InetAddress.getByName(if (bindAll) "0.0.0.0" else "127.0.0.1"), port)
                } ?: return@execute
                serverSocket = ss
                listening = ss
                if (!wanted()) { ss.close(); return@execute }
                while (running.get() && serverSocket === ss) {
                    val client = ss.accept()
                    executor.execute {
                        guardClientIo(
                            onError = { android.util.Log.w("DebugBridgeServer", "Client connection ended early: $it") },
                        ) { handleClient(client) }
                    }
                }
            } catch (e: Exception) {
                // Usually the socket was closed on stop or rebind.
                if (wanted()) android.util.Log.w("DebugBridgeServer", "Server ended: $e")
            }
        }
    }

    companion object {
        @Volatile private var listening: ServerSocket? = null

        /** True while this process owns the port. Otherwise an answer from it comes from another app. */
        val isListening: Boolean get() = listening?.isClosed == false
    }

    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    private fun handleClient(socket: Socket) {
        socket.use { sock ->
            sock.soTimeout = 120_000
            if (!lanEnabled && sock.inetAddress?.isLoopbackAddress != true) {
                val avfAllowed = app.termuxBootstrap.status.value.backend == LinuxBackend.LINUX_TERMINAL &&
                    isAvfBridgeClient(sock)
                if (!avfAllowed) return
            }
            val input = BufferedInputStream(sock.getInputStream())
            val headerBytes = readUntilHeadersEnd(input) ?: return
            val headerText = String(headerBytes, StandardCharsets.UTF_8)
            val lines = headerText.split("\r\n")
            val requestLine = lines.firstOrNull()?.split(" ") ?: return
            if (requestLine.size < 2) return

            val method = requestLine[0].uppercase()
            val fullPath = requestLine[1]
            val path = fullPath.substringBefore('?')
            val query = parseQuery(fullPath.substringAfter('?', ""))

            var contentLength = 0
            var cookieHeader = ""
            var authHeader = ""
            var rangeHeader = ""
            var contentTypeHeader = ""
            var proxiedRemote = false
            var peerIdHeader = ""
            var peerScopeHeader = ""
            var peerKidHeader = ""
            var mcpRunIdHeader = ""
            var mcpSessionIdHeader = ""
            val fromLoopback = sock.inetAddress?.isLoopbackAddress == true
            for (line in lines.drop(1)) {
                val idx = line.indexOf(':')
                if (idx > 0) {
                    val key = line.substring(0, idx).trim().lowercase()
                    val v = line.substring(idx + 1).trim()
                    when (key) {
                        "content-length" -> contentLength = v.toIntOrNull() ?: 0
                        "cookie" -> cookieHeader = v
                        "authorization" -> authHeader = v
                        "range" -> rangeHeader = v
                        "content-type" -> contentTypeHeader = v
                        "x-forwarded-for", "tailscale-user-login", "x-methings-remote-relay" -> proxiedRemote = true
                        "x-methings-peer-id" -> if (fromLoopback) peerIdHeader = v
                        "x-methings-peer-scope" -> if (fromLoopback) peerScopeHeader = v
                        "x-methings-peer-kid" -> if (fromLoopback) peerKidHeader = v
                        "x-methings-run-id" -> mcpRunIdHeader = v
                        "x-methings-session-id" -> mcpSessionIdHeader = v
                    }
                }
            }

            val isLocal = fromLoopback && !proxiedRemote
            val tok = accessToken
            val qTok = query["token"]
            val cookieTok = cookieHeader.split(';').map { it.trim() }
                .firstOrNull { it.startsWith("methings_tok=") }?.removePrefix("methings_tok=")
            val bearerTok = authHeader.removePrefix("Bearer ").takeIf { authHeader.startsWith("Bearer ") }
            val authed = isLocal || qTok == tok || cookieTok == tok || bearerTok == tok
            val shouldSetCookie = !isLocal && qTok == tok && cookieTok != tok

            val peerDeniedEarly = peerIdHeader.isNotEmpty() && peerScopeHeader != "invite" && path != "/tool" &&
                !jp.espresso3389.methings.device.PeerMeshController.isPeerRequestAllowed(peerScopeHeader, method, path)

            val resp = if (!authed) {
                if (method == "GET" && (path == "/" || path == "/index.html")) {
                    val html = """<!doctype html><html lang="ja"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>me.things Remote</title><style>body{background:#0b0d14;color:#e5e7eb;font-family:system-ui,sans-serif;display:flex;align-items:center;justify-content:center;min-height:100vh;margin:0}form{background:#141824;border:1px solid #263043;border-radius:14px;padding:24px;width:min(340px,90vw);display:flex;flex-direction:column;gap:12px}h2{margin:0;font-size:18px}input{padding:10px 12px;border-radius:9px;border:1px solid #334155;background:#0b0f18;color:#fff;font-size:15px}button{padding:10px;border-radius:9px;border:none;background:#6366f1;color:#fff;font-weight:700;font-size:14px;cursor:pointer}</style></head><body><form method="GET" action="/"><h2>me.things リモート認証</h2><input name="token" placeholder="アクセストークンを入力" autofocus required /><button type="submit">接続する</button></form></body></html>"""
                    HttpResp(401, "text/html; charset=utf-8", html.toByteArray(StandardCharsets.UTF_8))
                } else {
                    jsonResp(401, JSONObject().put("error", "unauthorized").toString())
                }
            } else if (peerDeniedEarly) {
                jsonResp(403, JSONObject().put("ok", false).put("error", "peer_scope_denied").put("scope", peerScopeHeader).toString())
            } else if (!isLocal && method == "POST" && (path == "/ui/relay/extend" || path == "/ui/relay/start")) {
                jsonResp(403, JSONObject().put("ok", false).put("error", "device_only").put("message", "Remote Relay can only be started or extended directly on the device.").toString())
            } else if (method == "POST" && path == "/ui/upload") {
                handleBinaryUpload(input, contentLength, query, contentTypeHeader, peerIdHeader)
            } else if (method == "POST" && path == "/termux/install_apk") {
                val fromVm = !fromLoopback && app.termuxBootstrap.status.value.backend == LinuxBackend.LINUX_TERMINAL &&
                    isAvfBridgeClient(sock)
                if (!mayInstallFrom(isLocal, fromVm, proxiedRemote, peerIdHeader)) {
                    jsonResp(403, JSONObject().put("ok", false).put("error", "device_only").put("message", "Local APK install is only permitted from this device's local Linux environment.").toString())
                } else {
                    handleLocalApkInstall(input, contentLength, query, mcpRunIdHeader, mcpSessionIdHeader)
                }
            } else if (method == "GET" && path == "/ui/linux/fs/download") {
                handleLinuxFsDownload(query)
            } else if (method == "GET" && path == "/ui/creations/export") {
                handleCreationExport(query)
            } else if (path.startsWith("/proxy/")) {
                handleVmPortProxy(method, path, query, contentTypeHeader, input, contentLength)
            } else if (path.startsWith("/peer/") && path != "/peer/chat_state" && path != "/peer/device_settings" && path != "/peer/invoke" && path != "/peer/invoke/status") {
                if (peerIdHeader.isNotEmpty()) {
                    jsonResp(403, JSONObject().put("ok", false).put("error", "peer_proxy_forbidden").toString())
                } else {
                    handlePeerHttpProxy(method, path, query, contentTypeHeader, input, contentLength)
                }
            } else {
                val maxBodyLen = if (method == "POST" && path == "/ui/apps/import") 24 * 1024 * 1024 else 8 * 1024 * 1024
                val bodyStr = if (contentLength > 0 && contentLength <= maxBodyLen) {
                    val buf = ByteArray(contentLength)
                    var read = 0
                    while (read < contentLength) {
                        val n = input.read(buf, read, contentLength - read)
                        if (n <= 0) break
                        read += n
                    }
                    String(buf, 0, read, StandardCharsets.UTF_8)
                } else ""
                val peerToolDenied = if (peerIdHeader.isNotEmpty() && peerScopeHeader != "invite" && method == "POST" && path == "/tool") {
                    val tName = runCatching { JSONObject(bodyStr).optString("name", "") }.getOrDefault("")
                    !jp.espresso3389.methings.device.PeerMeshController.isPeerRequestAllowed(peerScopeHeader, method, path, tName)
                } else false
                if (peerToolDenied) {
                    jsonResp(403, JSONObject().put("ok", false).put("error", "peer_scope_denied").put("scope", peerScopeHeader).toString())
                } else {
                    route(method, path, query, bodyStr, rangeHeader, peerIdHeader, peerKidHeader, mcpRunIdHeader, mcpSessionIdHeader)
                }
            }
            val statusText = when (resp.status) {
                200 -> "OK"
                206 -> "Partial Content"
                400 -> "Bad Request"
                401 -> "Unauthorized"
                404 -> "Not Found"
                413 -> "Payload Too Large"
                416 -> "Range Not Satisfiable"
                else -> "Error"
            }
            val httpResp = buildString {
                append("HTTP/1.1 ${resp.status} $statusText\r\n")
                append("Content-Type: ${resp.contentType}\r\n")
                append("Content-Length: ${resp.body.size}\r\n")
                for ((hk, hv) in resp.extraHeaders) {
                    append("$hk: $hv\r\n")
                }
                if (shouldSetCookie) {
                    append("Set-Cookie: methings_tok=$tok; Path=/; HttpOnly; SameSite=Lax\r\n")
                }
                append("Connection: close\r\n\r\n")
            }.toByteArray(StandardCharsets.UTF_8)

            val out = sock.getOutputStream()
            out.write(httpResp)
            out.write(resp.body)
            out.flush()
        }
    }

    private data class HttpResp(
        val status: Int,
        val contentType: String,
        val body: ByteArray,
        val extraHeaders: Map<String, String> = emptyMap(),
    )

    private fun handleLocalApkInstall(
        input: BufferedInputStream,
        contentLength: Int,
        query: Map<String, String>,
        runId: String,
        sessionId: String,
    ): HttpResp {
        val maxBytes = 200 * 1024 * 1024
        if (contentLength <= 0) {
            return jsonResp(400, JSONObject().put("ok", false).put("error", "empty_apk").toString())
        }
        if (contentLength > maxBytes) {
            return jsonResp(413, JSONObject().put("ok", false).put("error", "apk_too_large").toString())
        }
        val rawName = (query["filename"] ?: "local.apk").trim()
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .ifBlank { "local.apk" }
        val launch = query["launch"]?.lowercase() in setOf("1", "true", "yes")
        val grant = query["grant"]?.lowercase() !in setOf("0", "false", "no")

        val dir = File(app.cacheDir, "updates").apply { mkdirs() }
        val apkFile = File(dir, "local_${System.currentTimeMillis()}_$rawName")
        try {
            var remaining = contentLength
            val buf = ByteArray(64 * 1024)
            apkFile.outputStream().use { fos ->
                while (remaining > 0) {
                    val n = input.read(buf, 0, minOf(buf.size, remaining))
                    if (n <= 0) break
                    fos.write(buf, 0, n)
                    remaining -= n
                }
            }
            if (remaining > 0 || apkFile.length() < 1024L) {
                apkFile.delete()
                return jsonResp(400, JSONObject().put("ok", false).put("error", "incomplete_apk_upload").toString())
            }
            // Verify ZIP/APK header magic (PK\x03\x04)
            val magic = ByteArray(4)
            apkFile.inputStream().use { it.read(magic) }
            if (magic[0] != 0x50.toByte() || magic[1] != 0x4b.toByte() || magic[2] != 0x03.toByte() || magic[3] != 0x04.toByte()) {
                apkFile.delete()
                return jsonResp(400, JSONObject().put("ok", false).put("error", "invalid_apk_format").toString())
            }
            @Suppress("DEPRECATION")
            val pkgInfo = app.packageManager.getPackageArchiveInfo(apkFile.absolutePath, 0)
            if (pkgInfo == null || pkgInfo.packageName.isNullOrBlank()) {
                apkFile.delete()
                return jsonResp(400, JSONObject().put("ok", false).put("error", "invalid_apk_manifest").toString())
            }
            val pkgName = pkgInfo.packageName
            val verName = pkgInfo.versionName ?: ""
            val isSelf = pkgName == app.packageName

            // Only the bootstrap has the key of this app. It installs nothing before the user agrees.
            if (BootstrapLink.isBody(app) && (isSelf || pkgName == BuildConfig.APPLICATION_ID)) {
                val busy = app.toolRegistry.collectUpdateBlockers()
                if (busy.isNotEmpty()) {
                    apkFile.delete()
                    return jsonResp(409, JSONObject().put("ok", false)
                        .put("error", "Not installed, because this is running: ${busy.joinToString { it.label }}. Try again when it has ended").toString())
                }
                val auto = try {
                    app.agentRunner.flushStateForRestart()
                    BootstrapLink.propose(apkFile, query["note"].orEmpty(), app.agentRunner.resolveSessionIdForCaller(runId, sessionId))
                } finally {
                    apkFile.delete()
                }
                return jsonResp(
                    200,
                    JSONObject()
                        .put("ok", true)
                        .put("package_name", app.packageName)
                        .put("version_name", verName)
                        .put("self_update", true)
                        .put("method", "bootstrap")
                        .put("message", if (auto) "Being installed now without asking. me.things restarts in a moment. End your turn now: the result arrives in this chat."
                            else "Handed to the bootstrap, not installed yet. The user decides there. End your turn now: the answer arrives in this chat, and me.things restarts once it is installed.")
                        .toString(),
                )
            }

            if (app.toolRegistry.localAdbController.isReady()) {
                if (isSelf) {
                    app.agentRunner.flushStateForRestart()
                    val r = runBlocking {
                        app.toolRegistry.localAdbController.selfInstallApkAndRelaunch(
                            apkFile,
                            observeFailure = false,
                        )
                    }
                    return r.fold(
                        onSuccess = { msg ->
                            jsonResp(
                                200,
                                JSONObject()
                                    .put("ok", true)
                                    .put("package_name", pkgName)
                                    .put("version_name", verName)
                                    .put("self_update", true)
                                    .put("method", "local_adb")
                                    .put("message", msg)
                                    .toString(),
                            )
                        },
                        onFailure = { e ->
                            apkFile.delete()
                            jsonResp(
                                500,
                                JSONObject()
                                    .put("ok", false)
                                    .put("package_name", pkgName)
                                    .put("error", e.message ?: "self_install_failed")
                                    .toString(),
                            )
                        },
                    )
                } else {
                    val r = runBlocking {
                        app.toolRegistry.localAdbController.installExternalApk(
                            apkFile = apkFile,
                            grantPermissions = grant,
                            launchPackage = if (launch) pkgName else "",
                        )
                    }
                    apkFile.delete()
                    return r.fold(
                        onSuccess = { msg ->
                            jsonResp(
                                200,
                                JSONObject()
                                    .put("ok", true)
                                    .put("package_name", pkgName)
                                    .put("version_name", verName)
                                    .put("self_update", false)
                                    .put("launched", launch)
                                    .put("method", "local_adb")
                                    .put("message", msg)
                                    .toString(),
                            )
                        },
                        onFailure = { e ->
                            jsonResp(
                                500,
                                JSONObject()
                                    .put("ok", false)
                                    .put("package_name", pkgName)
                                    .put("error", e.message ?: "install_failed")
                                    .toString(),
                            )
                        },
                    )
                }
            } else if (app.appUpdater.canInstallPackages()) {
                app.appUpdater.setLastDownloadedApk(apkFile)
                runCatching { app.startActivity(app.appUpdater.createInstallIntent(apkFile)) }
                return jsonResp(
                    200,
                    JSONObject()
                        .put("ok", true)
                        .put("package_name", pkgName)
                        .put("version_name", verName)
                        .put("self_update", isSelf)
                        .put("method", "android_installer_ui")
                        .put("message", "Opened Android PackageInstaller UI for $pkgName.")
                        .toString(),
                )
            } else {
                apkFile.delete()
                return jsonResp(
                    503,
                    JSONObject()
                        .put("ok", false)
                        .put("package_name", pkgName)
                        .put("error", "installer_unavailable")
                        .put("message", "Wireless ADB is not connected and Install Unknown Apps permission is not granted.")
                        .toString(),
                )
            }
        } catch (e: Exception) {
            apkFile.delete()
            return jsonResp(500, JSONObject().put("ok", false).put("error", e.message ?: "install_apk_failed").toString())
        }
    }

    private fun handleBinaryUpload(
        input: BufferedInputStream,
        contentLength: Int,
        query: Map<String, String>,
        contentTypeHeader: String,
        peerIdHeader: String = "",
    ): HttpResp {
        val maxBytes = 25 * 1024 * 1024
        if (contentLength <= 0) {
            return jsonResp(400, JSONObject().put("ok", false).put("error", "Empty upload").toString())
        }
        if (contentLength > maxBytes) {
            return jsonResp(413, JSONObject().put("ok", false).put("error", "File too large (max 25 MB)").toString())
        }
        val rawName = (query["filename"] ?: "file.bin").trim()
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .ifBlank { "file.bin" }
        val dir = sharedFiles.dir()
        val uploadId = (query["upload_id"] ?: "").replace(Regex("[^A-Za-z0-9_-]"), "").take(48)
        val totalChunks = query["total_chunks"]?.toIntOrNull() ?: 1
        val chunkIndex = query["chunk_index"]?.toIntOrNull() ?: 0
        val isChunked = uploadId.isNotEmpty() && totalChunks > 1
        if (isChunked && (totalChunks > 128 || chunkIndex < 0 || chunkIndex >= totalChunks)) {
            return jsonResp(400, JSONObject().put("ok", false).put("error", "Invalid chunk parameters").toString())
        }

        val id = java.util.UUID.randomUUID().toString().take(8)
        val storedName = "${id}_$rawName"
        val outFile = File(dir, storedName)
        val writeTarget = if (isChunked) File(dir, ".part_$uploadId") else outFile
        if (isChunked && chunkIndex > 0) {
            if (!writeTarget.exists()) {
                return jsonResp(400, JSONObject().put("ok", false).put("error", "Missing initial upload chunk").toString())
            }
            if (writeTarget.length() + contentLength.toLong() > maxBytes.toLong()) {
                runCatching { writeTarget.delete() }
                return jsonResp(413, JSONObject().put("ok", false).put("error", "File too large (max 25 MB)").toString())
            }
        }
        var remaining = contentLength
        val buf = ByteArray(16 * 1024)
        java.io.FileOutputStream(writeTarget, isChunked && chunkIndex > 0).use { fos ->
            while (remaining > 0) {
                val n = input.read(buf, 0, minOf(buf.size, remaining))
                if (n <= 0) break
                fos.write(buf, 0, n)
                remaining -= n
            }
        }
        if (isChunked && chunkIndex < totalChunks - 1) {
            return jsonResp(
                200,
                JSONObject().apply {
                    put("ok", true)
                    put("partial", true)
                    put("upload_id", uploadId)
                    put("chunk_index", chunkIndex)
                    put("total_chunks", totalChunks)
                    put("received_bytes", writeTarget.length())
                }.toString()
            )
        }
        if (isChunked) {
            if (!writeTarget.renameTo(outFile)) {
                writeTarget.copyTo(outFile, overwrite = true)
                runCatching { writeTarget.delete() }
            }
        }
        val mime = (query["mime"]?.takeIf { it.isNotBlank() }
            ?: contentTypeHeader.substringBefore(';').trim().takeIf { it.isNotBlank() && it != "application/octet-stream" }
            ?: guessMimeType(rawName))
        val kind = when {
            mime.startsWith("audio/", true) -> "audio"
            mime.startsWith("video/", true) -> "video"
            mime.startsWith("image/", true) -> "image"
            else -> "file"
        }
        val urlPath = "/files/$storedName"
        app.toolRegistry.setLatestAttachmentFile(outFile, rawName, mime, urlPath, kind)
        // Composer uploads and app handoffs surface the file in their own chat message instead.
        if (peerIdHeader.isNotEmpty() && query["source"]?.lowercase() !in setOf("composer", "app_handoff")) {
            val peer = app.peerMeshController.resolvePeer(peerIdHeader).getOrNull()
            val senderTag = "@${peer?.effectiveHandle ?: peerIdHeader}"
            runCatching {
                app.agentRunner.appendPeerReceivedFile(
                    senderTag = senderTag,
                    file = outFile,
                    filename = rawName,
                    mime = mime,
                    urlPath = urlPath,
                    kind = kind,
                )
            }
        }
        return jsonResp(
            200,
            JSONObject().apply {
                put("ok", true)
                put("url", urlPath)
                put("filename", rawName)
                put("mime_type", mime)
                put("size_bytes", outFile.length())
                put("kind", kind)
                put("local_path", outFile.absolutePath)
            }.toString()
        )
    }

    private fun serveFileWithRange(file: File, mime: String, rangeHeader: String): HttpResp {
        val total = file.length()
        val baseHeaders = mutableMapOf("Accept-Ranges" to "bytes")
        if (rangeHeader.startsWith("bytes=", ignoreCase = true) && total > 0L) {
            val spec = rangeHeader.substring(6).substringBefore(',').trim()
            val dash = spec.indexOf('-')
            if (dash >= 0) {
                val startStr = spec.substring(0, dash).trim()
                val endStr = spec.substring(dash + 1).trim()
                val start = if (startStr.isEmpty()) {
                    val suffix = endStr.toLongOrNull() ?: 0L
                    (total - suffix).coerceAtLeast(0L)
                } else {
                    startStr.toLongOrNull() ?: 0L
                }
                val maxChunk = 4L * 1024L * 1024L
                val requestedEnd = if (endStr.isEmpty()) (total - 1L) else (endStr.toLongOrNull() ?: (total - 1L))
                val end = minOf(requestedEnd, total - 1L, start + maxChunk - 1L)
                if (start in 0 until total && end >= start) {
                    val len = (end - start + 1L).toInt()
                    val chunk = ByteArray(len)
                    java.io.RandomAccessFile(file, "r").use { raf ->
                        raf.seek(start)
                        raf.readFully(chunk)
                    }
                    baseHeaders["Content-Range"] = "bytes $start-$end/$total"
                    return HttpResp(206, mime, chunk, baseHeaders)
                }
                baseHeaders["Content-Range"] = "bytes */$total"
                return HttpResp(416, "text/plain", ByteArray(0), baseHeaders)
            }
        }
        return HttpResp(200, mime, file.readBytes(), baseHeaders)
    }

    private fun jsonResp(status: Int, json: String) =
        HttpResp(status, "application/json; charset=utf-8", json.toByteArray(StandardCharsets.UTF_8))

    private fun route(
        method: String,
        path: String,
        query: Map<String, String>,
        body: String,
        rangeHeader: String = "",
        peerId: String = "",
        peerKid: String = "",
        runIdHeader: String = "",
        sessionIdHeader: String = "",
    ): HttpResp {
        return try {
            when {
                method == "GET" && (path == "/" || path == "/index.html") -> {
                    val bytes = app.assets.open("www/index.html").use { it.readBytes() }
                    HttpResp(200, "text/html; charset=utf-8", bytes)
                }

                method == "GET" && path == "/mermaid.min.js" -> {
                    val bytes = app.assets.open("www/mermaid.min.js").use { it.readBytes() }
                    HttpResp(200, "application/javascript; charset=utf-8", bytes)
                }

                method == "GET" && (path == "/tinyasr.wasm" || path == "/tinyasr-relaxed.wasm" || path == "/kome-tts.wasm") -> {
                    val bytes = app.assets.open("www$path").use { it.readBytes() }
                    HttpResp(200, "application/wasm", bytes)
                }

                // Data of the built-in Japanese voice, for kome-tts.wasm.
                method == "GET" && path in listOf("/kome/voice.lzma", "/kome/mame-yomi.lzma", "/kome/words.lzma") -> {
                    val bytes = app.assets.open(path.drop(1)).use { it.readBytes() }
                    HttpResp(200, "application/octet-stream", bytes)
                }

                method == "GET" && path == "/xterm.min.js" -> {
                    val bytes = app.assets.open("www/xterm.min.js").use { it.readBytes() }
                    HttpResp(200, "application/javascript; charset=utf-8", bytes)
                }

                method == "GET" && path == "/xterm-addon-fit.min.js" -> {
                    val bytes = app.assets.open("www/xterm-addon-fit.min.js").use { it.readBytes() }
                    HttpResp(200, "application/javascript; charset=utf-8", bytes)
                }

                method == "GET" && path == "/xterm.css" -> {
                    val bytes = app.assets.open("www/xterm.css").use { it.readBytes() }
                    HttpResp(200, "text/css; charset=utf-8", bytes)
                }

                method == "GET" && path == "/icons/app.png" ->
                    HttpResp(200, "image/png", jp.espresso3389.methings.ui.AppIcon.png(app), mapOf("Cache-Control" to "no-cache"))

                method == "GET" && path.startsWith("/icons/") -> {
                    val name = path.removePrefix("/icons/")
                    if (name.contains("/") || name.contains("..")) {
                        return jsonResp(400, JSONObject().put("error", "invalid_icon").toString())
                    }
                    val bytes = app.assets.open("www/icons/$name").use { it.readBytes() }
                    HttpResp(200, "image/png", bytes)
                }

                method == "GET" && path == "/avf/bootstrap.sh" -> {
                    val script = app.termuxBootstrap.buildAvfBootstrapScript(accessToken)
                    HttpResp(200, "text/x-shellscript; charset=utf-8", script.toByteArray(StandardCharsets.UTF_8))
                }

                method == "GET" && path.startsWith("/termux/script/") -> {
                    if (peerId.isNotEmpty()) {
                        return jsonResp(403, JSONObject().put("error", "forbidden").toString())
                    }
                    val id = path.removePrefix("/termux/script/")
                    val script = app.termuxBootstrap.getStagedTermuxScript(id)
                        ?: return jsonResp(404, JSONObject().put("error", "script_not_found").toString())
                    HttpResp(
                        200,
                        "text/x-shellscript; charset=utf-8",
                        script.toByteArray(StandardCharsets.UTF_8),
                        mapOf("Cache-Control" to "no-store"),
                    )
                }

                method == "GET" && path == "/ui/remote_qr.svg" -> {
                    val targetUrl = when (query["target"]) {
                        "relay" -> app.remoteRelayController.getStatusJson(accessToken).optString("url", "")
                            .ifBlank { getRemoteUrl() ?: "http://127.0.0.1:$port/" }
                        "peer_invite" -> app.peerMeshController.getActiveInvite()?.uri
                            ?.ifBlank { "https://methings.org/m/pair#expired=1" }
                            ?: "https://methings.org/m/pair#expired=1"
                        else -> getRemoteUrl() ?: "http://127.0.0.1:$port/"
                    }
                    val svg = renderQrSvg(targetUrl)
                    HttpResp(200, "image/svg+xml; charset=utf-8", svg.toByteArray(StandardCharsets.UTF_8))
                }

                method == "GET" && path == "/ui/slam_map.json" -> {
                    jsonResp(200, app.toolRegistry.slamEngine.exportMapJson().toString())
                }

                method == "GET" && path == "/ui/slam_map.jpg" -> {
                    val (b64, pathSaved) = app.toolRegistry.slamEngine.renderMapJpeg(app.cacheDir, 480)
                    runCatching { File(pathSaved).delete() }
                    HttpResp(200, "image/jpeg", Base64.decode(b64, Base64.DEFAULT))
                }

                method == "GET" && path == "/entry/image" -> {
                    val id = query["id"]?.toLongOrNull()
                        ?: return jsonResp(400, JSONObject().put("error", "id query param required").toString())
                    val entry = app.agentRunner.chatEntries.value.firstOrNull { it.id == id }
                    val b64 = entry?.imageBase64Jpeg
                        ?: return jsonResp(404, JSONObject().put("error", "image_not_found").toString())
                    HttpResp(200, "image/jpeg", Base64.decode(b64, Base64.DEFAULT))
                }

                method == "GET" && path == "/captures" -> {
                    val dir = File(app.cacheDir, "captures")
                    val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".jpg") }
                        .orEmpty()
                        .sortedByDescending { it.lastModified() }
                    val arr = JSONArray()
                    for (f in files.take(50)) {
                        arr.put(JSONObject().apply {
                            put("name", f.name)
                            put("size_bytes", f.length())
                            put("modified_ms", f.lastModified())
                            put("url", "/captures/${f.name}")
                        })
                    }
                    jsonResp(200, JSONObject().put("count", arr.length()).put("files", arr).toString(2))
                }

                method == "GET" && path.startsWith("/captures/") -> {
                    val name = path.removePrefix("/captures/")
                    if (name.contains("/") || name.contains("..") || !name.endsWith(".jpg")) {
                        return jsonResp(400, JSONObject().put("error", "invalid_filename").toString())
                    }
                    val f = File(File(app.cacheDir, "captures"), name)
                    if (!f.exists()) return jsonResp(404, JSONObject().put("error", "file_not_found").toString())
                    HttpResp(200, "image/jpeg", f.readBytes())
                }

                method == "GET" && path.startsWith("/attachments/") -> {
                    val name = path.removePrefix("/attachments/")
                    if (name.isBlank() || name.contains("/") || name.contains("..")) {
                        return jsonResp(400, JSONObject().put("error", "invalid_filename").toString())
                    }
                    val f = File(File(app.cacheDir, "attachments"), name)
                    if (!f.exists()) return jsonResp(404, JSONObject().put("error", "file_not_found").toString())
                    serveFileWithRange(f, guessMimeType(name), rangeHeader)
                }

                method == "GET" && path.startsWith("/apps/") -> {
                    val safeId = sanitizeAppId(path.removePrefix("/apps/").substringBefore('/'))
                    val pkgUi = fetchPackagedAppUi(safeId)
                    if (pkgUi != null) {
                        return HttpResp(200, "text/html; charset=utf-8", pkgUi.first, mapOf("Cache-Control" to "no-store"))
                    }
                    val f = File(webAppsDir(), "$safeId.html")
                    if (!f.exists() || !f.isFile) {
                        return HttpResp(404, "text/plain; charset=utf-8", "Web app not found: $safeId".toByteArray(StandardCharsets.UTF_8))
                    }
                    return HttpResp(200, "text/html; charset=utf-8", f.readBytes(), mapOf("Cache-Control" to "no-store"))
                }

                method == "GET" && path == PeerMeshController.APK_CHUNK_PATH && peerId.isNotBlank() -> {
                    val (apk, info) = app.appUpdater.installedApk()
                        ?: return jsonResp(404, JSONObject().put("ok", false).put("error", "apk_unavailable").toString())
                    if (query["sha256"] != info.sha256) {
                        return jsonResp(409, JSONObject().put("ok", false).put("error", "apk_changed").toString())
                    }
                    val chunk = PeerAppUpdate.readChunk(
                        apk,
                        offset = query["offset"]?.toLongOrNull() ?: -1L,
                        length = query["length"]?.toIntOrNull() ?: 0,
                    ) ?: return jsonResp(416, JSONObject().put("ok", false).put("error", "invalid_range").toString())
                    HttpResp(200, "application/octet-stream", chunk)
                }

                method == "GET" && path.startsWith("/files/") -> {
                    val safeName = path.removePrefix("/files/")
                    if (safeName.isBlank() || safeName.contains("/") || safeName.contains("..")) {
                        return jsonResp(400, JSONObject().put("error", "invalid_filename").toString())
                    }
                    val f = sharedFiles.find(safeName)
                        ?: return jsonResp(404, JSONObject().put("error", "file_not_found").toString())
                    serveFileWithRange(f, guessMimeType(safeName), rangeHeader)
                }

                else -> {
                    val (status, respJson) = routeJson(method, path, query, body, peerId, peerKid, runIdHeader, sessionIdHeader)
                    jsonResp(status, respJson)
                }
            }
        } catch (e: Exception) {
            jsonResp(500, JSONObject().put("error", e.message ?: e.javaClass.simpleName).toString())
        }
    }

    private fun JSONObject.putChatTime(entry: jp.espresso3389.methings.agent.ChatEntry) {
        put("created_at_ms", entry.createdAtMs)
        put("duration_ms", entry.durationMs)
    }

    private fun conflict(reason: String = "session_busy") =
        409 to JSONObject().put("ok", false).put("error", reason).toString()

    private fun routeJson(
        method: String,
        path: String,
        query: Map<String, String>,
        body: String,
        peerId: String = "",
        peerKid: String = "",
        runIdHeader: String = "",
        sessionIdHeader: String = "",
    ): Pair<Int, String> {
        val reqRunId = query["run"]?.trim()?.takeIf { it.isNotEmpty() }
            ?: query["run_id"]?.trim()?.takeIf { it.isNotEmpty() }
            ?: runIdHeader.trim().takeIf { it.isNotEmpty() }
        val reqSessionId = query["session"]?.trim()?.takeIf { it.isNotEmpty() }
            ?: query["session_id"]?.trim()?.takeIf { it.isNotEmpty() }
            ?: sessionIdHeader.trim().takeIf { it.isNotEmpty() }
        return try {
            when {
                method == "GET" && path == "/status" -> 200 to buildStatusJson().toString(2)

                method == "GET" && path == "/settings" -> {
                    val s = app.settingsStore.settings.value
                    val obj = JSONObject().apply {
                        put("provider", s.provider.id)
                        put("base_url", s.baseUrl)
                        put("model", s.model)
                        put("fast_model", s.fastModel)
                        put("resolved_fast_model", s.resolvedFastModel())
                        put("autonomous_mode", s.autonomousMode)
                        put("update_server_url", s.updateServerUrl)
                        put("auto_update_enabled", s.autoUpdateEnabled)
                        put("system_prompt", s.systemPrompt)
                        put("api_key_set", s.apiKey.isNotBlank())
                    }
                    200 to obj.toString(2)
                }

                method == "POST" && path == "/settings" -> {
                    val req = JSONObject(body)
                    val cur = app.settingsStore.settings.value
                    val updated = cur.copy(
                        provider = if (req.has("provider")) LlmProvider.fromId(req.getString("provider")) else cur.provider,
                        baseUrl = if (req.has("base_url")) req.getString("base_url").trim() else cur.baseUrl,
                        model = if (req.has("model")) req.getString("model").trim() else cur.model,
                        fastModel = if (req.has("fast_model")) req.getString("fast_model").trim() else cur.fastModel,
                        autonomousMode = if (req.has("autonomous_mode")) req.getBoolean("autonomous_mode") else cur.autonomousMode,
                        systemPrompt = if (req.has("system_prompt")) req.getString("system_prompt") else cur.systemPrompt,
                        updateServerUrl = if (req.has("update_server_url")) req.getString("update_server_url").trim() else cur.updateServerUrl,
                        autoUpdateEnabled = if (req.has("auto_update_enabled")) req.getBoolean("auto_update_enabled") else cur.autoUpdateEnabled,
                        apiKey = if (req.has("api_key")) req.getString("api_key").trim() else cur.apiKey,
                    )
                    app.settingsStore.update(updated)
                    200 to JSONObject()
                        .put("ok", true)
                        .put("provider", updated.provider.id)
                        .put("base_url", updated.baseUrl)
                        .put("model", updated.model)
                        .put("fast_model", updated.fastModel)
                        .put("resolved_fast_model", updated.resolvedFastModel())
                        .put("autonomous_mode", updated.autonomousMode)
                        .put("auto_update_enabled", updated.autoUpdateEnabled)
                        .toString(2)
                }

                method == "GET" && path == "/agent/info" -> {
                    200 to buildAgentInfoJson().toString(2)
                }

                method == "GET" && path == "/tools" -> {
                    val arr = JSONArray()
                    for (t in app.toolRegistry.specs) {
                        arr.put(JSONObject().apply {
                            put("name", t.name)
                            put("description", t.description)
                            put("parameters", t.parametersSchema)
                        })
                    }
                    200 to JSONObject().put("count", arr.length()).put("tools", arr).toString(2)
                }

                method == "POST" && path == "/ui/voice/stop" -> {
                    app.toolRegistry.voice.stopFromUi()
                    200 to JSONObject().put("ok", true).toString()
                }

                method == "GET" && path == "/ui/voice/models" -> {
                    200 to app.toolRegistry.voice.tinyAsrModelsStatus().toString()
                }

                method == "POST" && path == "/ui/voice/models/download" -> {
                    val req = JSONObject(body)
                    val packId = req.getString("pack_id").trim()
                    200 to app.toolRegistry.voice.startTinyAsrDownload(packId).toString()
                }

                method == "POST" && path == "/ui/voice/models/delete" -> {
                    val req = JSONObject(body)
                    val packId = req.getString("pack_id").trim()
                    200 to app.toolRegistry.voice.deleteTinyAsrModel(packId).toString()
                }

                method == "POST" && path == "/tool" -> {
                    val req = JSONObject(body)
                    val name = req.getString("name").trim()
                    val args = req.optJSONObject("arguments") ?: JSONObject()
                    val call = ToolCall("ext_${UUID.randomUUID().toString().take(8)}", name, args)
                    val res = withCallerSession(reqRunId, reqSessionId) {
                        runBlocking { app.toolRegistry.execute(call) }
                    }
                    if ((reqRunId != null || reqSessionId != null) && !name.startsWith("stt_") && name != "voice_chat") {
                        app.agentRunner.onExternalMcpToolResult(
                            toolName = name,
                            args = args,
                            result = res,
                            runId = reqRunId,
                            sessionId = reqSessionId,
                        )
                    }
                    val out = JSONObject().apply {
                        put("ok", !res.isError)
                        put("tool", res.toolName)
                        put("text", res.text)
                        if (res.imageBase64Jpeg != null) put("image_base64_jpeg", res.imageBase64Jpeg)
                    }
                    200 to out.toString()
                }

                method == "GET" && path == "/entries" -> {
                    200 to buildEntriesJson(query["last"]?.toIntOrNull() ?: 20).toString(2)
                }

                method == "POST" && path == "/chat" -> {
                    val json = JSONObject(body)
                    val prompt = json.optString("prompt", "").trim()
                    val sender = json.optString("sender", "@user").trim().ifEmpty { "@user" }
                    val triggerCli = if (json.has("trigger_cli")) json.optBoolean("trigger_cli") else null
                    val imgB64 = json.optString("image_base64", "").trim().takeIf { it.isNotEmpty() }
                    val imgName = json.optString("image_name", "reference.jpg").trim().ifEmpty { "reference.jpg" }
                    val interrupt = json.optBoolean("interrupt", false)
                    val captureNow = json.optBoolean("capture_now", false)
                    if (prompt.isEmpty() && imgB64 == null && !captureNow) {
                        return 400 to JSONObject().put("error", "empty prompt").toString()
                    }
                    val wait = json.optBoolean("wait", false)
                    val timeoutMs = json.optLong("timeout_ms", 90_000L).coerceIn(5_000L, 180_000L)
                    val beforeCount = app.agentRunner.chatEntries.value.size
                    val attachment = imgB64?.let {
                        jp.espresso3389.methings.agent.PendingAttachment(
                            name = imgName,
                            mimeType = "image/jpeg",
                            imageBase64Jpeg = it,
                        )
                    }
                    if (attachment == null && prompt.contains("[[MEDIA_ATTACHMENT:")) {
                        runCatching {
                            val marker = "[[MEDIA_ATTACHMENT:"
                            val idx = prompt.lastIndexOf(marker)
                            val end = if (idx >= 0) prompt.indexOf("]]", idx + marker.length) else -1
                            if (idx >= 0 && end > idx) {
                                val meta = JSONObject(prompt.substring(idx + marker.length, end))
                                val u = meta.optString("url", "")
                                if (u.startsWith("/files/")) {
                                    val safeName = u.removePrefix("/files/").substringAfterLast('/')
                                    val f = sharedFiles.find(safeName)
                                    if (f != null) {
                                        val fn = meta.optString("filename", safeName)
                                        val mt = meta.optString("mime_type", guessMimeType(fn))
                                        val kd = meta.optString("kind", "file")
                                        app.toolRegistry.setLatestAttachmentFile(f, fn, mt, "/files/$safeName", kd)
                                    }
                                }
                            }
                        }
                    }
                    val summonsList = mutableListOf<jp.espresso3389.methings.agent.SummonTarget>()
                    val summonsArr = json.optJSONArray("summons")
                    if (summonsArr != null) {
                        for (i in 0 until summonsArr.length()) {
                            val o = summonsArr.optJSONObject(i) ?: continue
                            val h = o.optString("handle", "").trim().removePrefix("@")
                            val pid = o.optString("peer_id", "").trim()
                            val sid = o.optString("session_id", "").trim()
                            val stitle = o.optString("session_title", "").trim()
                            val wm = if (o.optString("write_mode", "readonly").equals("append", ignoreCase = true)) "append" else "readonly"
                            if (h.isNotEmpty() || pid.isNotEmpty()) {
                                summonsList.add(
                                    jp.espresso3389.methings.agent.SummonTarget(
                                        handle = h,
                                        peerId = pid,
                                        sessionId = sid,
                                        sessionTitle = stitle,
                                        writeMode = wm,
                                    )
                                )
                            }
                        }
                    }
                    val rejection = app.agentRunner.sendUserMessage(
                        prompt = prompt,
                        attachment = attachment,
                        sender = sender,
                        triggerCli = triggerCli,
                        interrupt = interrupt,
                        captureNow = captureNow,
                        expectedSession = json.optString("session_id").takeIf { it.isNotBlank() },
                        expectedCli = json.optString("selected_cli").takeIf { it.isNotBlank() },
                        summons = summonsList,
                    )
                    if (rejection != null) return conflict(rejection)
                    if (!wait) {
                        200 to JSONObject().put("ok", true).put("sender", sender).put("sent", prompt).put("has_image", imgB64 != null).toString()
                    } else {
                        val replyObj = waitForAgentTurn(beforeCount, timeoutMs)
                        200 to replyObj.toString(2)
                    }
                }

                method == "GET" && path == "/chat/wait_mention" -> {
                    val target = query["target"]?.trim()?.ifEmpty { "@dev" } ?: "@dev"
                    val afterId = query["after_id"]?.toLongOrNull()
                        ?: (app.agentRunner.chatEntries.value.lastOrNull()?.id ?: 0L)
                    val timeoutMs = query["timeout_ms"]?.toLongOrNull() ?: 55_000L
                    val hit = app.agentRunner.waitForMention(target, afterId, timeoutMs)
                    val lastId = app.agentRunner.chatEntries.value.lastOrNull()?.id ?: afterId
                    if (hit != null) {
                        val entryObj = JSONObject().apply {
                            put("id", hit.id)
                            put("role", hit.role.name)
                            putChatTime(hit)
                            if (hit.sender != null) put("sender", hit.sender)
                            put("text", hit.text)
                            put("has_image", hit.imageBase64Jpeg != null)
                        }
                        200 to JSONObject().put("ok", true).put("matched", true).put("last_id", hit.id).put("entry", entryObj).toString()
                    } else {
                        200 to JSONObject().put("ok", true).put("matched", false).put("last_id", lastId).toString()
                    }
                }

                method == "POST" && path == "/cancel" -> {
                    val req = runCatching { if (body.isBlank()) JSONObject() else JSONObject(body) }.getOrNull() ?: JSONObject()
                    val stopAllFlag = req.optBoolean("all", false) || query["all"] == "true" || query["all"] == "1"
                    val targetSid = req.optString("session_id", "").trim().ifEmpty { query["session_id"].orEmpty().trim() }
                    when {
                        stopAllFlag -> app.agentRunner.stopAll(stopSlam = true)
                        targetSid.isNotEmpty() -> app.agentRunner.stopCurrentSession(sessionId = targetSid, stopSlam = true)
                        else -> app.agentRunner.stopCurrentSession(stopSlam = true)
                    }
                    200 to JSONObject().put("ok", true).toString()
                }

                method == "POST" && path == "/cancel/all" -> {
                    app.agentRunner.stopAll(stopSlam = true)
                    200 to JSONObject().put("ok", true).toString()
                }

                method == "POST" && path == "/compact" -> {
                    app.agentRunner.compactNow()
                    200 to JSONObject().put("ok", true).toString()
                }

                method == "GET" && path == "/sessions" -> {
                    val arr = JSONArray()
                    for (s in app.sessionStore.listSummaries()) {
                        arr.put(JSONObject().apply {
                            put("id", s.id)
                            put("title", s.title)
                            put("updated_at_ms", s.updatedAtMs)
                            put("message_count", s.messageCount)
                            put("cli", s.lastCliId)
                            put("model", s.lastModel)
                            put("active", s.id == app.agentRunner.activeSessionId.value)
                            put("running", app.agentRunner.isSessionRunning(s.id))
                        })
                    }
                    200 to JSONObject().put("count", arr.length()).put("sessions", arr).toString(2)
                }

                method == "POST" && (path == "/new_session" || path == "/sessions/new") -> {
                    if (!app.agentRunner.newSession()) return conflict()
                    200 to openedSessionJson(body).toString()
                }

                method == "POST" && path == "/sessions/switch" -> {
                    val id = JSONObject(body).getString("id")
                    if (!app.agentRunner.switchSession(id)) return conflict()
                    200 to openedSessionJson(body).toString()
                }

                method == "DELETE" && path == "/sessions" -> {
                    val id = query["id"] ?: return 400 to JSONObject().put("error", "id query param required").toString()
                    if (!app.agentRunner.deleteSession(id)) return conflict()
                    200 to JSONObject().put("ok", true).put("deleted", id).toString()
                }

                method == "POST" && path == "/sessions/rename" -> {
                    val req = JSONObject(body)
                    val id = req.optString("id", "").ifBlank { app.agentRunner.activeSessionId.value }
                    val title = req.optString("title", "")
                    val ok = app.agentRunner.renameSession(id, title)
                    (if (ok) 200 else 400) to JSONObject().put("ok", ok).put("id", id).put("title", title.trim()).toString()
                }

                method == "GET" && path == "/sessions/search" -> {
                    val q = query["q"] ?: ""
                    val arr = app.agentRunner.searchSessions(q, limit = 40)
                    200 to JSONObject().put("ok", true).put("query", q).put("count", arr.length()).put("results", arr).toString()
                }

                method == "GET" && path == "/memory" -> {
                    val arr = JSONArray()
                    for (m in app.memoryStore.items.value) {
                        arr.put(JSONObject().put("key", m.key).put("value", m.value).put("updated_at_ms", m.updatedAtMs))
                    }
                    200 to JSONObject().put("count", arr.length()).put("memories", arr).toString(2)
                }

                method == "POST" && path == "/memory" -> {
                    val req = JSONObject(body)
                    val saved = app.memoryStore.save(req.getString("key"), req.getString("value"))
                    200 to JSONObject().put("ok", true).put("key", saved.key).put("value", saved.value).toString()
                }

                method == "DELETE" && path == "/memory" -> {
                    val key = query["key"] ?: return 400 to JSONObject().put("error", "key query param required").toString()
                    val deleted = app.memoryStore.delete(key)
                    200 to JSONObject().put("ok", true).put("deleted", deleted).toString()
                }

                method == "POST" && path == "/chat/clear" -> {
                    val sid = if (body.isBlank()) null else JSONObject(body).optString("session_id").takeIf { it.isNotBlank() }
                    if (!app.agentRunner.clearHistory(sid)) {
                        return conflict(if (sid != null && sid != app.agentRunner.activeSessionId.value) "session_changed" else "session_busy")
                    }
                    200 to JSONObject().put("ok", true).toString()
                }

                method == "POST" && path == "/ui/remote/config" -> {
                    val req = if (body.isBlank()) JSONObject() else JSONObject(body)
                    var changedBind = false
                    if (req.has("enabled")) {
                        val next = req.getBoolean("enabled")
                        if (next != lanEnabled) {
                            lanEnabled = next
                            prefs.edit().putBoolean("lan_enabled", next).apply()
                            changedBind = true
                        }
                    }
                    if (req.optBoolean("rotate_token", false)) {
                        accessToken = generateToken()
                        prefs.edit().putString("access_token", accessToken).apply()
                    }
                    if (changedBind) {
                        ensureBindMatchesConfig()
                    }
                    200 to buildRemoteJson().toString()
                }

                method == "POST" && path == "/ui/adb/config" -> {
                    val req = if (body.isBlank()) JSONObject() else JSONObject(body)
                    if (req.has("enabled")) {
                        app.toolRegistry.localAdbController.setEnabled(req.getBoolean("enabled"))
                    }
                    200 to app.toolRegistry.localAdbController.getStatusJson().toString()
                }

                method == "POST" && path == "/ui/adb/open_settings" -> {
                    val r = app.toolRegistry.localAdbController.openWirelessDebugSettings()
                    app.toolRegistry.localAdbController.startPairingDiscovery()
                    200 to JSONObject().put("ok", r.isSuccess).put("error", r.exceptionOrNull()?.message).toString()
                }

                method == "POST" && path == "/ui/adb/discovery" -> {
                    val req = if (body.isBlank()) JSONObject() else JSONObject(body)
                    if (req.optBoolean("start", true)) {
                        app.toolRegistry.localAdbController.startPairingDiscovery()
                    } else {
                        app.toolRegistry.localAdbController.stopPairingDiscovery()
                    }
                    200 to app.toolRegistry.localAdbController.getStatusJson().toString()
                }

                method == "POST" && path == "/ui/adb/pair" -> {
                    val req = if (body.isBlank()) JSONObject() else JSONObject(body)
                    val port = req.optInt("port", 0).takeIf { it > 0 }
                    val code = req.optString("code", "")
                    val r = runBlocking { app.toolRegistry.localAdbController.pair(port, code) }
                    200 to JSONObject()
                        .put("ok", r.isSuccess)
                        .put("message", r.getOrNull() ?: JSONObject.NULL)
                        .put("error", r.exceptionOrNull()?.message ?: JSONObject.NULL)
                        .put("status", app.toolRegistry.localAdbController.getStatusJson())
                        .toString()
                }

                method == "POST" && path == "/ui/adb/connect" -> {
                    val req = if (body.isBlank()) JSONObject() else JSONObject(body)
                    val port = req.optInt("port", 0).takeIf { it > 0 }
                    val probeOnly = req.optBoolean("probe_only", false)
                    val r = runBlocking { app.toolRegistry.localAdbController.connect(port, probeOnly) }
                    val failure = r.exceptionOrNull()
                    200 to JSONObject()
                        .put("ok", r.isSuccess)
                        .put("wireless_debugging_unavailable", port == null && isAdbDiscoveryFailure(failure))
                        .put("message", r.getOrNull() ?: JSONObject.NULL)
                        .put("error", r.exceptionOrNull()?.message ?: JSONObject.NULL)
                        .put("status", app.toolRegistry.localAdbController.getStatusJson())
                        .toString()
                }

                method == "POST" && path == "/ui/adb/disconnect" -> {
                    app.toolRegistry.localAdbController.disconnect()
                    200 to app.toolRegistry.localAdbController.getStatusJson().toString()
                }

                method == "POST" && path == "/ui/adb/test" -> {
                    val r = runBlocking { app.toolRegistry.localAdbController.execShell("id && uname -a", 10_000L) }
                    200 to JSONObject()
                        .put("ok", r.ok)
                        .put("exit_code", r.exitCode)
                        .put("stdout", r.stdout)
                        .put("stderr", r.stderr)
                        .put("error", r.error ?: JSONObject.NULL)
                        .toString()
                }

                method == "POST" && path == "/ui/adb/auto_setup" -> {
                    val req = runCatching { if (body.isBlank()) JSONObject() else JSONObject(body) }.getOrNull()
                    val clis = mutableListOf<String>()
                    val arr = req?.optJSONArray("clis")
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val id = arr.optString(i, "").trim()
                            if (id.isNotEmpty()) clis.add(id)
                        }
                    }
                    bgScope.launch {
                        app.toolRegistry.localAdbController.runOneTapAutoSetup(app.termuxBootstrap, clis, accessToken)
                    }
                    200 to JSONObject().put("ok", true).put("started", true).toString()
                }

                method == "POST" && path == "/ui/aicore/status" -> {
                    val res = runBlocking { app.toolRegistry.aiCoreController.refreshStatus() }
                    200 to res.toString()
                }

                method == "POST" && path == "/ui/aicore/download" -> {
                    200 to app.toolRegistry.aiCoreController.startDownload().toString()
                }

                method == "POST" && path == "/ui/aicore/test" -> {
                    val req = if (body.isBlank()) JSONObject() else JSONObject(body)
                    val prompt = req.optString("prompt", "Reply with one short sentence confirming Gemini Nano on-device inference works.")
                    val res = runBlocking { app.toolRegistry.aiCoreController.generate(prompt = prompt, maxOutputTokens = 64) }
                    200 to res.toString()
                }

                method == "POST" && path == "/ui/app_update/check" -> {
                    val baseUrl = app.settingsStore.settings.value.updateServerUrl.ifBlank { "https://methings.org" }
                    val res = runBlocking { app.appUpdater.checkForUpdate(baseUrl) }
                    res.fold(
                        onSuccess = { r ->
                            app.appUpdater.resetErrorIfNeeded()
                            200 to JSONObject()
                                .put("ok", true)
                                .put("has_update", r.hasUpdate)
                                .put("current_version", r.currentVersionName)
                                .put("current_version_code", r.currentVersionCode)
                                .put("latest_version", r.manifest.versionName)
                                .put("latest_version_code", r.manifest.versionCode)
                                .put("size_bytes", r.manifest.sizeBytes)
                                .put("notes", r.manifest.notes)
                                .put("published_at", r.manifest.publishedAt)
                                .put("adb_ready", app.toolRegistry.localAdbController.isReady())
                                .toString()
                        },
                        onFailure = { ex ->
                            200 to JSONObject().put("ok", false).put("error", ex.message ?: "Update check failed").toString()
                        }
                    )
                }

                method == "POST" && path == "/ui/app_update/install" -> {
                    val req = if (body.isBlank()) JSONObject() else JSONObject(body)
                    val force = req.optBoolean("force", false)
                    val forceInterrupt = req.optBoolean("force_interrupt", false)
                    val baseUrl = app.settingsStore.settings.value.updateServerUrl.ifBlank { "https://methings.org" }
                    if (app.appUpdater.isBusy()) {
                        if (forceInterrupt && app.appUpdater.getState().phase == "waiting_blockers") {
                            app.appUpdater.requestForceInterruptBlockers()
                        }
                        200 to JSONObject()
                            .put("ok", true)
                            .put("installing", true)
                            .put("already_running", true)
                            .put("state", currentAppUpdateStatusJson())
                            .toString()
                    } else {
                        app.appUpdater.clearForceInterruptRequested()
                        if (forceInterrupt) app.appUpdater.requestForceInterruptBlockers()
                        app.appUpdater.setState(
                            jp.espresso3389.methings.update.OtaProgressState(
                                phase = "checking",
                                detail = "latest.json",
                            )
                        )
                        bgScope.launch {
                            val check = app.appUpdater.checkForUpdate(baseUrl).getOrElse { ex ->
                                app.appUpdater.setState(
                                    jp.espresso3389.methings.update.OtaProgressState(
                                        phase = "error",
                                        error = "確認失敗: ${ex.message}",
                                    )
                                )
                                return@launch
                            }
                            if (!check.hasUpdate && !force) {
                                app.appUpdater.setState(jp.espresso3389.methings.update.OtaProgressState(phase = "idle"))
                                return@launch
                            }
                            runManualAppUpdate(check.manifest.versionName, check.manifest.sizeBytes) { onBytes, onVerifying ->
                                app.appUpdater.downloadApk(check.manifest, onByteProgress = onBytes, onVerifying = onVerifying)
                            }
                        }
                        200 to JSONObject()
                            .put("ok", true)
                            .put("installing", true)
                            .put("state", currentAppUpdateStatusJson())
                            .toString()
                    }
                }

                method == "POST" && path == "/ui/app_update/auto" -> {
                    val req = if (body.isBlank()) JSONObject() else JSONObject(body)
                    val enabled = req.optBoolean("enabled", true)
                    val cur = app.settingsStore.settings.value
                    app.settingsStore.update(cur.copy(autoUpdateEnabled = enabled))
                    if (enabled) {
                        app.appUpdater.clearAutoUpdateFailure()
                        bgScope.launch {
                            runCatching {
                                val latest = app.appUpdater.getLatestCheckResult()
                                if (latest != null && latest.hasUpdate) {
                                    maybeRunAutoOtaUpdate(latest)
                                }
                            }
                        }
                    }
                    200 to JSONObject()
                        .put("ok", true)
                        .put("auto_update_enabled", enabled)
                        .put("state", currentAppUpdateStatusJson())
                        .toString()
                }

                method == "POST" && path == "/ui/app_update/force_install" -> {
                    app.appUpdater.requestForceInterruptBlockers()
                    200 to JSONObject().put("ok", true).put("state", currentAppUpdateStatusJson()).toString()
                }

                method == "POST" && path == "/ui/app_update/reset" -> {
                    app.appUpdater.resetState()
                    app.appUpdater.clearAutoUpdateFailure()
                    200 to JSONObject().put("ok", true).put("state", currentAppUpdateStatusJson()).toString()
                }

                method == "POST" && path == "/ui/app_update/reopen_installer" -> {
                    val apk = app.appUpdater.getLastDownloadedApk()
                    if (apk != null && app.appUpdater.canInstallPackages()) {
                        runCatching { app.startActivity(app.appUpdater.createInstallIntent(apk)) }
                        200 to JSONObject().put("ok", true).put("reopened", true).toString()
                    } else {
                        app.appUpdater.resetState()
                        200 to JSONObject().put("ok", false).put("error", "Downloaded APK not found; please try updating again.").toString()
                    }
                }

                method == "POST" && path == "/ui/relay/start" -> {
                    val req = runCatching { if (body.isBlank()) JSONObject() else JSONObject(body) }.getOrNull()
                    val ttl = req?.optInt("ttl_minutes", 30) ?: 30
                    app.remoteRelayController.start(ttl)
                    200 to app.remoteRelayController.getStatusJson(accessToken).toString()
                }

                method == "POST" && path == "/ui/relay/extend" -> {
                    val req = runCatching { if (body.isBlank()) JSONObject() else JSONObject(body) }.getOrNull()
                    val unlimited = req?.optBoolean("unlimited", false) ?: false
                    val addMin = req?.optInt("add_minutes", 60) ?: 60
                    app.remoteRelayController.extend(addMinutes = addMin, setUnlimited = unlimited)
                    200 to app.remoteRelayController.getStatusJson(accessToken).toString()
                }

                method == "POST" && path == "/ui/relay/stop" -> {
                    app.remoteRelayController.stop()
                    200 to app.remoteRelayController.getStatusJson(accessToken).toString()
                }

                // === me.me (Peer Mesh) protocol & UI endpoints ===
                method == "POST" && path == "/peers/handshake" -> {
                    val req = runCatching { JSONObject(body) }.getOrElse {
                        return 400 to JSONObject().put("ok", false).put("error", "invalid_json").toString()
                    }
                    if (peerKid.isBlank()) {
                        403 to JSONObject().put("ok", false).put("error", "missing_invite_kid").toString()
                    } else {
                        app.peerMeshController.handleIncomingHandshake(peerKid, req).fold(
                            onSuccess = { 200 to it.toString() },
                            onFailure = { 403 to JSONObject().put("ok", false).put("error", it.message ?: "handshake_failed").toString() },
                        )
                    }
                }

                method == "POST" && path == "/peers/handshake_status" -> {
                    val req = runCatching { JSONObject(body) }.getOrElse {
                        return 400 to JSONObject().put("ok", false).put("error", "invalid_json").toString()
                    }
                    if (peerKid.isBlank()) {
                        403 to JSONObject().put("ok", false).put("error", "missing_invite_kid").toString()
                    } else {
                        app.peerMeshController.handleIncomingHandshakeStatus(peerKid, req).fold(
                            onSuccess = { 200 to it.toString() },
                            onFailure = { 403 to JSONObject().put("ok", false).put("error", it.message ?: "status_failed").toString() },
                        )
                    }
                }

                method == "GET" && path == "/peers/ping" -> {
                    val bat = buildBatteryJson()
                    val tSt = app.termuxBootstrap.status.value
                    200 to JSONObject().apply {
                        put("ok", true)
                        put("device_id", app.peerMeshController.getLocalDeviceId())
                        put("device_name", app.peerMeshController.getLocalDisplayName())
                        put("handle", app.peerMeshController.getLocalHandle())
                        put("model", android.os.Build.MODEL ?: "Android")
                        put("app_version", jp.espresso3389.methings.BuildConfig.VERSION_NAME)
                        put("self_signed", BootstrapLink.isBody(app))
                        put("app_version_code", BuildConfig.VERSION_CODE)
                        put("update_offer", true)
                        put(
                            "agent_ready",
                            (tSt.linuxReady && tSt.authenticatedClis.isNotEmpty()) ||
                                app.settingsStore.settings.value.apiKey.isNotBlank(),
                        )
                        put("battery_pct", bat.optInt("level", -1).takeIf { it >= 0 } ?: JSONObject.NULL)
                        put("charging", bat.optBoolean("charging", false))
                        put("running", app.agentRunner.isRunning.value)
                        put("active_cli", tSt.selectedCli.id)
                    }.toString()
                }

                path.startsWith("/peers/app_update/") -> {
                    if (peerId.isBlank()) {
                        403 to JSONObject().put("ok", false).put("error", "peer_auth_required").toString()
                    } else {
                        handlePeerAppUpdate(method, path, query, body, peerId)
                    }
                }

                method == "POST" && path == "/ui/peers/version_check" -> {
                    handlePeerVersionCheck(JSONObject(body).optString("id", "").trim())
                }

                method == "POST" && path == "/ui/peers/update_send" -> {
                    val req = JSONObject(body)
                    app.peerMeshController.resolvePeer(req.optString("peer_id", "").trim()).fold(
                        onSuccess = { peer ->
                            val (code, out) = peerUpdates.startSend(peer.id, peer.name, req.optString("title", "").take(80), req)
                            code to out.toString()
                        },
                        onFailure = { 404 to JSONObject().put("ok", false).put("error", "unknown_peer").toString() },
                    )
                }

                method == "POST" && path == "/ui/peers/update_send/cancel" -> {
                    peerUpdates.cancelSend(JSONObject(body).optString("id", "")).let { (code, out) -> code to out.toString() }
                }

                method == "POST" && path == "/ui/app_update/peer_offer/accept" -> {
                    val req = JSONObject(body)
                    peerUpdates.acceptOffer(req.optString("id", ""), req.optBoolean("allow_unverified", false))
                        .let { (code, out) -> code to out.toString() }
                }

                method == "POST" && path == "/ui/app_update/peer_offer/decline" -> {
                    peerUpdates.declineOffer(JSONObject(body).optString("id", "")).let { (code, out) -> code to out.toString() }
                }

                method == "POST" && path == "/ui/app_update/from_peer" -> {
                    handleUpdateFromPeer(JSONObject(body))
                }

                method == "POST" && path == "/peers/profile" -> {
                    val req = runCatching { if (body.isBlank()) JSONObject() else JSONObject(body) }.getOrNull()
                    if (peerId.isBlank()) {
                        403 to JSONObject().put("ok", false).put("error", "peer_auth_required").toString()
                    } else {
                        val updated = app.peerMeshController.handleRemoteProfileUpdate(
                            peerId = peerId,
                            nameRaw = req?.optString("name", "").orEmpty(),
                            handleRaw = req?.optString("handle", "").orEmpty(),
                            modelRaw = req?.optString("model", "").orEmpty(),
                        )
                        if (updated != null) {
                            200 to JSONObject().put("ok", true).put("peer", updated.toPublicJson()).toString()
                        } else {
                            404 to JSONObject().put("ok", false).put("error", "unknown_peer").toString()
                        }
                    }
                }

                method == "POST" && path == "/peers/unpair" -> {
                    val req = runCatching { if (body.isBlank()) JSONObject() else JSONObject(body) }.getOrNull()
                    val targetId = peerId.ifBlank { req?.optString("device_id", "").orEmpty() }
                    val removed = if (targetId.isNotBlank()) app.peerMeshController.handleRemoteUnpair(targetId) else false
                    200 to JSONObject().put("ok", true).put("removed", removed).toString()
                }

                method == "GET" && path == "/ui/peers/audit" -> {
                    200 to JSONObject().put("ok", true).put("entries", app.peerMeshController.getAuditJson()).toString()
                }

                method == "POST" && path == "/ui/peers/invite" -> {
                    app.peerMeshController.createInvite()
                    200 to app.peerMeshController.getStatusJson().toString()
                }

                method == "POST" && path == "/ui/peers/invite/cancel" -> {
                    app.peerMeshController.cancelInvite()
                    200 to app.peerMeshController.getStatusJson().toString()
                }

                method == "POST" && path == "/ui/peers/approve" -> {
                    val req = runCatching { JSONObject(body) }.getOrNull()
                    val requestId = req?.optString("request_id", "").orEmpty().trim()
                    val scope = req?.optString("scope", jp.espresso3389.methings.device.PeerMeshController.SCOPE_SAFE).orEmpty().trim()
                    app.peerMeshController.approvePendingPairing(requestId, scope).fold(
                        onSuccess = { p ->
                            200 to JSONObject().put("ok", true).put("peer", p.toPublicJson()).put("peers", app.peerMeshController.getStatusJson()).toString()
                        },
                        onFailure = { ex ->
                            400 to JSONObject().put("ok", false).put("error", ex.message ?: "approve_failed").toString()
                        },
                    )
                }

                method == "POST" && path == "/ui/peers/reject" -> {
                    val req = runCatching { JSONObject(body) }.getOrNull()
                    val requestId = req?.optString("request_id", "").orEmpty().trim()
                    val ok = app.peerMeshController.rejectPendingPairing(requestId)
                    200 to JSONObject().put("ok", ok).put("peers", app.peerMeshController.getStatusJson()).toString()
                }

                method == "POST" && path == "/ui/peers/pair/cancel" -> {
                    app.peerMeshController.cancelOutgoingPairing()
                    200 to JSONObject().put("ok", true).put("peers", app.peerMeshController.getStatusJson()).toString()
                }

                method == "POST" && path == "/ui/peers/pair" -> {
                    val req = runCatching { JSONObject(body) }.getOrNull()
                    val uri = req?.optString("uri", "").orEmpty().trim()
                    val customName = req?.optString("name", "").orEmpty().trim().takeIf { it.isNotEmpty() }
                    app.peerMeshController.initiatePairingFromUri(uri, customName).fold(
                        onSuccess = { init ->
                            val out = JSONObject()
                                .put("ok", true)
                                .put("pending", init.pending)
                                .put("sas_code", init.sasCode)
                                .put("request_id", init.requestId)
                                .put("remote_name", init.remoteName)
                                .put("remote_handle", init.remoteHandle)
                                .put("peers", app.peerMeshController.getStatusJson())
                            if (init.peer != null) out.put("peer", init.peer.toPublicJson())
                            200 to out.toString()
                        },
                        onFailure = { ex ->
                            400 to JSONObject().put("ok", false).put("error", ex.message ?: "pair_failed").toString()
                        },
                    )
                }

                method == "POST" && path == "/ui/peers/identity" -> {
                    val req = runCatching { JSONObject(body) }.getOrNull()
                    val handle = req?.optString("handle", "").orEmpty().trim()
                    val devName = req?.optString("device_name", "").orEmpty().trim()
                    if (devName.isNotEmpty()) {
                        uiPrefs.edit().putString("device_name", devName.take(40)).apply()
                    }
                    if (handle.isNotEmpty()) {
                        app.peerMeshController.setLocalHandle(handle).fold(
                            onSuccess = { h ->
                                200 to JSONObject()
                                    .put("ok", true)
                                    .put("local_handle", h)
                                    .put("local_device_name", app.peerMeshController.getLocalDisplayName())
                                    .put("peers", app.peerMeshController.getStatusJson())
                                    .toString()
                            },
                            onFailure = { ex ->
                                400 to JSONObject().put("ok", false).put("error", ex.message ?: "invalid_handle").toString()
                            },
                        )
                    } else {
                        if (devName.isNotEmpty()) {
                            app.peerMeshController.broadcastLocalProfileToPeers(minIntervalMs = 0L, async = true)
                        }
                        200 to JSONObject()
                            .put("ok", true)
                            .put("local_handle", app.peerMeshController.getLocalHandle())
                            .put("local_device_name", app.peerMeshController.getLocalDisplayName())
                            .put("peers", app.peerMeshController.getStatusJson())
                            .toString()
                    }
                }

                method == "POST" && path == "/ui/peers/rename" -> {
                    val req = runCatching { JSONObject(body) }.getOrNull()
                    val id = req?.optString("id", "").orEmpty().trim()
                    val name = req?.optString("name", "").orEmpty().trim()
                    val handle = req?.optString("handle", "").orEmpty().trim().takeIf { it.isNotEmpty() }
                    app.peerMeshController.renamePeer(id, name, handle).fold(
                        onSuccess = { p ->
                            200 to JSONObject().put("ok", true).put("peer", p.toPublicJson()).put("peers", app.peerMeshController.getStatusJson()).toString()
                        },
                        onFailure = { ex ->
                            400 to JSONObject().put("ok", false).put("error", ex.message ?: "rename_failed").toString()
                        },
                    )
                }

                method == "POST" && path == "/ui/peers/scope" -> {
                    val req = runCatching { JSONObject(body) }.getOrNull()
                    val id = req?.optString("id", "").orEmpty().trim()
                    val scope = req?.optString("scope", "").orEmpty().trim()
                    app.peerMeshController.updatePeerScope(id, scope).fold(
                        onSuccess = { p ->
                            200 to JSONObject().put("ok", true).put("peer", p.toPublicJson()).put("peers", app.peerMeshController.getStatusJson()).toString()
                        },
                        onFailure = { ex ->
                            400 to JSONObject().put("ok", false).put("error", ex.message ?: "scope_failed").toString()
                        },
                    )
                }

                method == "POST" && path == "/ui/peers/remove" -> {
                    val req = runCatching { JSONObject(body) }.getOrNull()
                    val id = req?.optString("id", "").orEmpty().trim()
                    app.peerMeshController.removePeer(id, notifyRemote = true).fold(
                        onSuccess = { p ->
                            200 to JSONObject().put("ok", true).put("removed", p.toPublicJson()).put("peers", app.peerMeshController.getStatusJson()).toString()
                        },
                        onFailure = { ex ->
                            400 to JSONObject().put("ok", false).put("error", ex.message ?: "remove_failed").toString()
                        },
                    )
                }

                method == "POST" && path == "/ui/peers/standby" -> {
                    val req = runCatching { JSONObject(body) }.getOrNull()
                    val en = req?.optBoolean("enabled", true) ?: true
                    200 to app.peerMeshController.setStandbyEnabled(en).toString()
                }

                method == "POST" && path == "/ui/peers/lan_direct" -> {
                    val req = runCatching { JSONObject(body) }.getOrNull()
                    val en = req?.optBoolean("enabled", true) ?: true
                    200 to app.peerMeshController.setLanDirectEnabled(en).toString()
                }

                method == "POST" && path == "/ui/peers/ping" -> {
                    val req = runCatching { JSONObject(body) }.getOrNull()
                    val id = req?.optString("id", "").orEmpty().ifBlank { req?.optString("peer", "").orEmpty() }.trim()
                    app.peerMeshController.pingPeer(id).fold(
                        onSuccess = { 200 to it.toString() },
                        onFailure = { ex -> 502 to JSONObject().put("ok", false).put("error", ex.message ?: "ping_failed").toString() },
                    )
                }

                method == "POST" && path == "/ui/peers/snap" -> {
                    val req = runCatching { JSONObject(body) }.getOrNull()
                    val id = req?.optString("id", "").orEmpty().ifBlank { req?.optString("peer", "").orEmpty() }.trim()
                    val lens = req?.optString("lens", "back").orEmpty().ifBlank { "back" }
                    app.peerMeshController.callPeerTool(id, "camera_capture", JSONObject().put("lens", lens), timeoutSec = 30).fold(
                        onSuccess = { 200 to it.toString() },
                        onFailure = { ex -> 502 to JSONObject().put("ok", false).put("error", ex.message ?: "snap_failed").toString() },
                    )
                }

                method == "POST" && path == "/ui/term/open" -> {
                    app.termuxBootstrap.avfTermRequest("POST", "/pty/open", body.ifBlank { "{}" })
                }

                method == "GET" && path == "/ui/term/poll" -> {
                    val sid = java.net.URLEncoder.encode(query["id"] ?: "", "UTF-8")
                    val cur = query["cursor"]?.toLongOrNull() ?: 0L
                    val waitMs = (query["wait_ms"]?.toIntOrNull() ?: 400).coerceIn(50, 1500)
                    app.termuxBootstrap.avfTermRequest("GET", "/pty/poll?id=$sid&cursor=$cur&wait_ms=$waitMs", null)
                }

                method == "POST" && path == "/ui/term/input" -> {
                    app.termuxBootstrap.avfTermRequest("POST", "/pty/input", body.ifBlank { "{}" })
                }

                method == "POST" && path == "/ui/term/resize" -> {
                    app.termuxBootstrap.avfTermRequest("POST", "/pty/resize", body.ifBlank { "{}" })
                }

                method == "POST" && path == "/ui/term/close" -> {
                    app.termuxBootstrap.avfTermRequest("POST", "/pty/close", body.ifBlank { "{}" })
                }

                method == "GET" && path == "/ui/linux/fs/list" -> {
                    val p = java.net.URLEncoder.encode(query["path"] ?: "", "UTF-8")
                    app.termuxBootstrap.avfTermRequest("GET", "/fs/list?path=$p", null)
                }

                method == "GET" && path == "/ui/linux/fs/read" -> {
                    val p = java.net.URLEncoder.encode(query["path"] ?: "", "UTF-8")
                    app.termuxBootstrap.avfTermRequest("GET", "/fs/read?path=$p", null)
                }

                method == "POST" && path == "/ui/linux/fs/write" -> {
                    app.termuxBootstrap.avfTermRequest("POST", "/fs/write", body.ifBlank { "{}" })
                }

                method == "POST" && path == "/ui/linux/fs/mkdir" -> {
                    app.termuxBootstrap.avfTermRequest("POST", "/fs/mkdir", body.ifBlank { "{}" })
                }

                method == "POST" && path == "/ui/linux/fs/delete" -> {
                    app.termuxBootstrap.avfTermRequest("POST", "/fs/delete", body.ifBlank { "{}" })
                }

                method == "GET" && path == "/ui/triggers" -> {
                    200 to app.triggerEngine.listJson().toString()
                }

                method == "POST" && path == "/ui/triggers" -> {
                    val req = runCatching { JSONObject(body) }.getOrNull() ?: JSONObject()
                    val res = app.triggerEngine.addRule(req)
                    (if (res.optBoolean("ok")) 200 else 400) to res.toString()
                }

                method == "POST" && path == "/ui/triggers/toggle" -> {
                    val req = runCatching { JSONObject(body) }.getOrNull() ?: JSONObject()
                    val id = req.optString("id", "")
                    val en = req.optBoolean("enabled", true)
                    val res = app.triggerEngine.setEnabled(id, en)
                    (if (res.optBoolean("ok")) 200 else 404) to res.toString()
                }

                method == "DELETE" && path == "/ui/triggers" -> {
                    val id = query["id"] ?: ""
                    val res = app.triggerEngine.removeRule(id)
                    200 to res.toString()
                }

                method == "DELETE" && path == "/ui/apps" -> {
                    val safeId = sanitizeAppId(query["id"] ?: "")
                    val (_, pkgDelBody) = app.termuxBootstrap.avfTermRequest("POST", "/apps/delete", JSONObject().put("id", safeId).toString())
                    val pkgDeleted = runCatching { JSONObject(pkgDelBody).optBoolean("ok", false) }.getOrDefault(false)
                    val dir = webAppsDir()
                    val f = File(dir, "$safeId.html")
                    val m = File(dir, "$safeId.meta.json")
                    val ok = f.delete() || pkgDeleted
                    m.delete()
                    if (activeWebApp?.optString("id") == safeId) setActiveWebApp(null)
                    200 to JSONObject().put("ok", ok).put("id", safeId).toString()
                }

                method == "GET" && path == "/ui/apps" -> {
                    200 to listWebAppsJson(wake = query["wake"] != "0").toString()
                }

                method == "POST" && path == "/ui/apps/start" -> {
                    val req = runCatching { if (body.isBlank()) JSONObject() else JSONObject(body) }.getOrNull() ?: JSONObject()
                    val safeId = sanitizeAppId(req.optString("id", ""))
                    app.termuxBootstrap.avfTermRequest("POST", "/apps/start", JSONObject().put("id", safeId).toString())
                }

                method == "POST" && path == "/ui/apps/stop" -> {
                    val req = runCatching { if (body.isBlank()) JSONObject() else JSONObject(body) }.getOrNull() ?: JSONObject()
                    val safeId = sanitizeAppId(req.optString("id", ""))
                    app.termuxBootstrap.avfTermRequest("POST", "/apps/stop", JSONObject().put("id", safeId).toString())
                }

                method == "GET" && path == "/ui/apps/logs" -> {
                    val safeId = sanitizeAppId(query["id"] ?: "")
                    val lines = query["lines"]?.toIntOrNull()?.coerceIn(10, 400) ?: 80
                    app.termuxBootstrap.avfTermRequest("GET", "/apps/logs?id=$safeId&lines=$lines", null)
                }

                method == "POST" && path == "/ui/apps/import" -> {
                    handleAppPackageImport(body)
                }

                method == "DELETE" && path == "/ui/js_lib" -> {
                    val name = (query["name"] ?: "").trim().removeSuffix(".js")
                    if (!name.matches(Regex("^[A-Za-z0-9_.-]{1,48}$")) || name.contains("..")) {
                        400 to JSONObject().put("ok", false).put("error", "Invalid module name").toString()
                    } else {
                        val f = File(File(app.filesDir, "js_lib"), "$name.js")
                        val ok = f.exists() && f.delete()
                        200 to JSONObject().put("ok", ok).put("name", name).toString()
                    }
                }

                method == "POST" && path == "/ui/creations/transfer" -> {
                    if (peerId.isNotEmpty()) {
                        403 to JSONObject().put("ok", false).put("error", "peer_transfer_local_only").toString()
                    } else {
                        handleCreationTransfer(body)
                    }
                }

                method == "GET" && path == "/ui/sessions/handoff_preview" -> {
                    handleSessionHandoffPreview(query)
                }

                method == "POST" && path == "/ui/sessions/receive_handoff" -> {
                    handleSessionReceiveHandoff(body)
                }

                method == "POST" && path == "/ui/apps/receive_handoff" -> {
                    handleAppReceiveHandoff(body, peerId)
                }

                method == "POST" && path == "/ui/sessions/handoff" -> {
                    if (peerId.isNotEmpty()) {
                        403 to JSONObject().put("ok", false).put("error", "peer_handoff_local_only").toString()
                    } else {
                        handleSessionHandoff(body)
                    }
                }

                method == "GET" && path == "/ui/storage/health" -> {
                    val maxAge = query["max_age_days"]?.toIntOrNull()?.coerceIn(1, 365) ?: 14
                    200 to app.storageHealthManager.inspect(maxAgeDays = maxAge).toString()
                }

                method == "POST" && path == "/ui/accessibility/policy" -> {
                    val req = runCatching { if (body.isBlank()) JSONObject() else JSONObject(body) }.getOrNull() ?: JSONObject()
                    val store = app.toolRegistry.accessibilityPolicyStore
                    val cur = store.policy.value
                    fun readPkgSet(key: String, fallback: Set<String>): Set<String> {
                        if (!req.has(key)) return fallback
                        val arr = req.optJSONArray(key)
                        if (arr != null) {
                            val list = mutableListOf<String>()
                            for (i in 0 until arr.length()) list.add(arr.optString(i, ""))
                            return AccessibilityPolicy.parsePackageSet(list)
                        }
                        val str = req.optString(key, "")
                        return AccessibilityPolicy.parsePackageSet(str.split(',', '\n', ';'))
                    }
                    val updated = cur.copy(
                        paused = if (req.has("paused")) req.optBoolean("paused", cur.paused) else cur.paused,
                        mode = if (req.has("mode")) AccessMode.fromId(req.optString("mode")) else cur.mode,
                        allowlistPackages = readPkgSet("allowlist", cur.allowlistPackages),
                        blocklistPackages = readPkgSet("blocklist", cur.blocklistPackages),
                        protectPasswords = if (req.has("protect_passwords")) req.optBoolean("protect_passwords", cur.protectPasswords) else cur.protectPasswords,
                        protectSelf = if (req.has("protect_self")) req.optBoolean("protect_self", cur.protectSelf) else cur.protectSelf,
                        protectLockScreen = if (req.has("protect_lock_screen")) req.optBoolean("protect_lock_screen", cur.protectLockScreen) else cur.protectLockScreen,
                        unlockEnabled = if (req.has("unlock_enabled")) req.optBoolean("unlock_enabled", cur.unlockEnabled) else cur.unlockEnabled,
                    )
                    store.update(updated)
                    200 to JSONObject()
                        .put("ok", true)
                        .put("policy", buildAccessibilityPolicyJson())
                        .toString()
                }

                method == "POST" && path == "/ui/accessibility/unlock_credential" -> {
                    val req = runCatching { if (body.isBlank()) JSONObject() else JSONObject(body) }.getOrNull() ?: JSONObject()
                    val kindRaw = req.optString("kind", "").trim().lowercase()
                    val credStore = app.toolRegistry.unlockCredentialStore
                    try {
                        when (kindRaw) {
                            "clear", "none" -> credStore.clear()
                            "swipe_only" -> credStore.saveSwipeOnly()
                            "pin" -> credStore.saveSecret(UnlockKind.PIN, req.optString("secret", ""))
                            "password" -> credStore.saveSecret(UnlockKind.PASSWORD, req.optString("secret", ""))
                            else -> return 400 to JSONObject().put("ok", false).put("error", "Invalid unlock kind").toString()
                        }
                        200 to JSONObject()
                            .put("ok", true)
                            .put("policy", buildAccessibilityPolicyJson())
                            .toString()
                    } catch (e: IllegalArgumentException) {
                        400 to JSONObject().put("ok", false).put("error", e.message ?: "Invalid unlock credential").toString()
                    }
                }

                method == "POST" && path == "/ui/storage/clean" -> {
                    val req = runCatching { if (body.isBlank()) JSONObject() else JSONObject(body) }.getOrNull() ?: JSONObject()
                    val mode = req.optString("mode", "safe").trim().lowercase()
                    val cats = mutableListOf<String>()
                    val arr = req.optJSONArray("categories")
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val s = arr.optString(i, "").trim()
                            if (s.isNotEmpty()) cats.add(s)
                        }
                    }
                    val maxAge = req.optInt("max_age_days", 14).coerceIn(1, 365)
                    val runFstrim = req.optBoolean("run_fstrim", true)
                    200 to app.storageHealthManager.clean(
                        mode = mode,
                        categories = cats,
                        maxAgeDays = maxAge,
                        runFstrim = runFstrim,
                    ).toString()
                }

                method == "POST" && path == "/ui/apps/show" -> {
                    val req = runCatching { if (body.isBlank()) JSONObject() else JSONObject(body) }.getOrNull() ?: JSONObject()
                    val safeId = sanitizeAppId(req.optString("id", ""))
                    val host = sanitizeAppHost(req.optString("host", "phone"))
                    val fullscreen = req.optBoolean("fullscreen", true)
                    val androidRes = launchOrInstallAndroidApp(safeId)
                    if (androidRes != null) {
                        androidRes.first to androidRes.second.toString()
                    } else {
                        val active = activateAppForDisplay(safeId, host, fullscreen)
                        if (active == null) {
                            404 to JSONObject().put("ok", false).put("error", "App not found: $safeId").toString()
                        } else {
                            200 to JSONObject().put("ok", true).put("active_app", active).toString()
                        }
                    }
                }

                method == "POST" && path == "/ui/apps/hide" -> {
                    val req = runCatching { if (body.isBlank()) JSONObject() else JSONObject(body) }.getOrNull() ?: JSONObject()
                    val reqHost = req.optString("host", "").trim()
                    val curHost = activeWebApp?.optString("host", "phone")?.ifBlank { "phone" }
                    val didHide = reqHost.isBlank() || curHost == null || curHost == reqHost
                    if (didHide) setActiveWebApp(null)
                    200 to JSONObject().put("ok", true).put("hidden", didHide).toString()
                }

                method == "POST" && path == "/ui/prefs" -> {
                    val req = runCatching { if (body.isBlank()) JSONObject() else JSONObject(body) }.getOrNull() ?: JSONObject()
                    val updated = updateUiPrefs(req)
                    val handleReq = req.optString("handle", "").trim()
                    if (handleReq.isNotEmpty()) {
                        val hRes = app.peerMeshController.setLocalHandle(handleReq)
                        if (hRes.isFailure) {
                            return 400 to JSONObject().put("ok", false).put("error", hRes.exceptionOrNull()?.message ?: "invalid_handle").toString()
                        }
                    } else if (req.has("device_name")) {
                        app.peerMeshController.broadcastLocalProfileToPeers(minIntervalMs = 0L, async = true)
                    }
                    200 to JSONObject()
                        .put("ok", true)
                        .put("ui_prefs", updated)
                        .put("local_handle", app.peerMeshController.getLocalHandle())
                        .toString()
                }

                method == "POST" && path == "/ui/device/open_auto_blocker" -> {
                    val req = runCatching { if (body.isBlank()) JSONObject() else JSONObject(body) }.getOrNull()
                    val watchOnly = req?.optBoolean("watch_only", false) == true
                    val opened = openAutoBlockerSettingsAndWatch(watchOnly = watchOnly)
                    200 to JSONObject()
                        .put("ok", opened)
                        .put("auto_blocker", buildAutoBlockerJson())
                        .toString()
                }

                method == "GET" && path == "/peer/chat_state" -> {
                    val st = buildStatusJson()
                    val t = app.termuxBootstrap.status.value
                    val ar = app.toolRegistry.arCoreSlam.liveState.value
                    val bat = buildBatteryJson()
                    val net = buildNetworkJson()
                    val adb = app.toolRegistry.localAdbController.getStatusJson()
                    val selCli = t.selectedCli.id
                    val selModel = t.selectedModels[t.selectedCli].orEmpty()
                    val linuxReady = t.linuxReady || t.baseUbuntuReady
                    val agentReady = (linuxReady && t.authenticatedClis.isNotEmpty()) ||
                        app.settingsStore.settings.value.apiKey.isNotBlank()
                    val out = JSONObject().apply {
                        put("ok", true)
                        put("device_name", st.optString("device_name", getDeviceName()))
                        put("app_version", BuildConfig.VERSION_NAME)
                        put("running", st.optBoolean("running", false))
                        put("any_running", st.optBoolean("any_running", false))
                        put("running_session_ids", st.optJSONArray("running_session_ids") ?: JSONArray())
                        put("status_text", st.optString("status_text", ""))
                        put("active_session_id", st.optString("active_session_id", ""))
                        put("active_session_title", st.optString("active_session_title", ""))
                        put("entries_count", st.optInt("entries_count", 0))
                        put("entries_rev", st.optString("entries_rev", ""))
                        put("selected_cli", selCli)
                        put("selected_model", selModel)
                        put("authenticated_clis", JSONArray(t.authenticatedClis.map { it.id }))
                        put("selected_models", JSONObject().apply {
                            for ((k, v) in t.selectedModels) put(k.id, v)
                        })
                        put("model_refresh", JSONObject(app.termuxBootstrap.modelRefresh.toMap()))
                        put("available_agy_models", JSONArray().apply {
                            for ((id, label) in t.availableAgyModels) {
                                put(JSONObject().put("id", id).put("label", label))
                            }
                        })
                        put("available_codex_models", JSONArray().apply {
                            for ((id, label) in t.availableCodexModels) {
                                put(JSONObject().put("id", id).put("label", label))
                            }
                        })
                        put("agent_ready", agentReady)
                        put("backend", t.backend.id)
                        put("linux_ready", linuxReady)
                        put("adb_ready", adb.optBoolean("ready", false))
                        put("network_connected", net.optBoolean("connected", false))
                        put("network_transport", net.optString("transport", ""))
                        put("usb_open", st.optBoolean("usb_open", false))
                        put("usb_devices", st.optInt("usb_devices", 0))
                        put("usb_ecm", st.optJSONObject("usb_ecm") ?: JSONObject())
                        put("slam", ar.toJson())
                        if (bat.has("level_pct")) put("battery_pct", bat.optInt("level_pct"))
                        if (bat.has("charging")) put("charging", bat.optBoolean("charging"))
                    }
                    200 to out.toString()
                }

                method == "GET" && path == "/ui/brain" -> {
                    val s = app.settingsStore.settings.value
                    val memArr = JSONArray().apply {
                        for (m in app.memoryStore.items.value) {
                            put(
                                JSONObject()
                                    .put("key", m.key)
                                    .put("value", m.value)
                                    .put("updated_at_ms", m.updatedAtMs)
                            )
                        }
                    }
                    200 to JSONObject()
                        .put("ok", true)
                        .put("device_name", getDeviceName())
                        .put("handle", app.peerMeshController.getLocalHandle())
                        .put("system_prompt", s.deviceSystemPrompt)
                        .put("memories", memArr)
                        .toString()
                }

                method == "POST" && path == "/ui/brain/prompt" -> {
                    val req = runCatching { if (body.isBlank()) JSONObject() else JSONObject(body) }.getOrNull() ?: JSONObject()
                    val nextPrompt = req.optString("system_prompt", "").take(8000)
                    val cur = app.settingsStore.settings.value
                    app.settingsStore.update(cur.copy(deviceSystemPrompt = nextPrompt))
                    200 to JSONObject().put("ok", true).put("system_prompt", nextPrompt).toString()
                }

                method == "POST" && path == "/ui/brain/memory" -> {
                    val req = runCatching { if (body.isBlank()) JSONObject() else JSONObject(body) }.getOrNull() ?: JSONObject()
                    val key = req.optString("key", "").trim()
                    val value = req.optString("value", "").trim()
                    if (key.isEmpty()) {
                        400 to JSONObject().put("ok", false).put("error", "Memory key is required").toString()
                    } else {
                        val saved = app.memoryStore.save(key, value)
                        200 to JSONObject()
                            .put("ok", true)
                            .put("key", saved.key)
                            .put("value", saved.value)
                            .put("updated_at_ms", saved.updatedAtMs)
                            .toString()
                    }
                }

                method == "DELETE" && path == "/ui/brain/memory" -> {
                    val key = (query["key"] ?: "").trim()
                    if (key.isEmpty()) {
                        400 to JSONObject().put("ok", false).put("error", "key query parameter is required").toString()
                    } else {
                        val deleted = app.memoryStore.delete(key)
                        200 to JSONObject().put("ok", true).put("deleted", deleted).toString()
                    }
                }

                method == "POST" && path == "/ui/brain/memory/clear" -> {
                    app.memoryStore.clearAll()
                    200 to JSONObject().put("ok", true).toString()
                }

                method == "POST" && path == "/peer/invoke" -> {
                    val json = runCatching { JSONObject(body) }.getOrNull() ?: JSONObject()
                    val prompt = json.optString("prompt", "").trim()
                    val sender = json.optString("sender", "@peer").trim().ifEmpty { "@peer" }
                    val targetSessionId = json.optString("target_session_id", "").trim()
                    val writeMode = json.optString("write_mode", "readonly").trim()
                    val timeoutMs = json.optLong("timeout_ms", 180_000L).coerceIn(5_000L, 240_000L)
                    val waitMs = json.optLong("wait_ms", 35_000L).coerceIn(1_000L, 45_000L)
                    val imgB64 = json.optString("image_base64", "").trim().takeIf { it.isNotEmpty() }
                    val imgName = json.optString("image_name", "shared.jpg").trim().ifEmpty { "shared.jpg" }
                    if (prompt.isEmpty() && imgB64 == null) {
                        return 400 to JSONObject().put("ok", false).put("error", "empty prompt").toString()
                    }
                    val attachment = imgB64?.let {
                        jp.espresso3389.methings.agent.PendingAttachment(
                            name = imgName,
                            mimeType = "image/jpeg",
                            imageBase64Jpeg = it,
                        )
                    }
                    val result = runBlocking {
                        app.agentRunner.startAndAwaitIsolatedTurn(
                            prompt = prompt,
                            sender = sender,
                            targetSessionId = targetSessionId,
                            writeMode = writeMode,
                            attachment = attachment,
                            totalTimeoutMs = timeoutMs,
                            initialWaitMs = waitMs,
                        )
                    }
                    200 to result.toString()
                }

                method == "GET" && path == "/peer/invoke/status" -> {
                    val jobId = query["job_id"]?.trim().orEmpty()
                    if (jobId.isEmpty()) {
                        return 400 to JSONObject().put("ok", false).put("error", "missing job_id").toString()
                    }
                    val waitMs = query["wait_ms"]?.toLongOrNull()?.coerceIn(1_000L, 45_000L) ?: 30_000L
                    val result = runBlocking {
                        app.agentRunner.awaitInvokeJob(jobId, waitMs = waitMs)
                    }
                    if (result == null) {
                        404 to JSONObject().put("ok", false).put("error", "job_not_found").toString()
                    } else {
                        200 to result.toString()
                    }
                }

                method == "GET" && path == "/peer/device_settings" -> {
                    val t = app.termuxBootstrap.status.value
                    val pm = app.getSystemService(Context.POWER_SERVICE) as PowerManager
                    val perms = JSONObject().apply {
                        put("accessibility", AgentAccessibilityService.instance.value != null)
                        put("notifications", AgentNotificationListener.instance.value != null)
                        put("battery", pm.isIgnoringBatteryOptimizations(app.packageName))
                        put(
                            "post_notifications",
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                ContextCompat.checkSelfPermission(app, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
                            } else true
                        )
                        put("camera", ContextCompat.checkSelfPermission(app, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
                        put("microphone", app.toolRegistry.audioRecorderController.hasPermission())
                        put("bluetooth", app.toolRegistry.bleController.hasPermissions())
                        put("media_images", app.toolRegistry.mediaClipboardController.hasMediaImagesPermission())
                        put("location", ContextCompat.checkSelfPermission(app, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED)
                        put("overlay", Settings.canDrawOverlays(app))
                    }
                    val termuxSafe = JSONObject().apply {
                        put("backend", t.backend.id)
                        put("linux_terminal_installed", t.linuxTerminalInstalled)
                        put("linux_terminal_ready", t.linuxTerminalReady)
                        put("termux_installed", t.termuxInstalled)
                        put("linux_ready", t.linuxReady)
                        put("base_ubuntu_ready", t.baseUbuntuReady)
                        put("selected_cli", t.selectedCli.id)
                        put("installed_clis", JSONArray(t.installedClis.map { it.id }))
                        put("authenticated_clis", JSONArray(t.authenticatedClis.map { it.id }))
                        put("selected_models", JSONObject().apply {
                            for ((k, v) in t.selectedModels) put(k.id, v)
                        })
                        put("available_agy_models", JSONArray().apply {
                            for ((id, label) in t.availableAgyModels) {
                                put(JSONObject().put("id", id).put("label", label))
                            }
                        })
                        put("available_codex_models", JSONArray().apply {
                            for ((id, label) in t.availableCodexModels) {
                                put(JSONObject().put("id", id).put("label", label))
                            }
                        })
                        put("cli_versions", JSONObject().apply {
                            for ((k, v) in t.cliVersions) put(k.id, v)
                        })
                        put("cli_updates", JSONObject().apply {
                            for ((k, u) in t.cliUpdates) {
                                put(
                                    k.id,
                                    JSONObject()
                                        .put("current", u.currentVersion)
                                        .put("latest", u.latestVersion)
                                        .put("has_update", u.hasUpdate)
                                )
                            }
                        })
                        put("health_results", JSONObject().apply {
                            for ((k, h) in t.healthResults) {
                                put(k.id, JSONObject().put("ok", h.first).put("message", h.second))
                            }
                        })
                        put("installing_cli", t.installingCli?.id ?: JSONObject.NULL)
                        put("checking_cli", t.checkingCli?.id ?: JSONObject.NULL)
                        put("checking_updates", t.checkingUpdates)
                        put("job_progress", t.jobProgress)
                        put("running_job_label", t.runningJobLabel ?: JSONObject.NULL)
                        put("error_text", t.errorText ?: JSONObject.NULL)
                    }
                    val adbRaw = app.toolRegistry.localAdbController.getStatusJson()
                    val adbSafe = JSONObject().apply {
                        put("paired", adbRaw.optBoolean("paired", false))
                        put("connected", adbRaw.optBoolean("connected", false))
                        put("ready", adbRaw.optBoolean("ready", false))
                        put("enabled", adbRaw.optBoolean("enabled", false))
                        put("last_error", adbRaw.opt("last_error") ?: JSONObject.NULL)
                    }
                    val out = JSONObject().apply {
                        put("ok", true)
                        put("device_name", getDeviceName())
                        put("handle", app.peerMeshController.getLocalHandle())
                        put("model", listOf(Build.MANUFACTURER, Build.MODEL).filter { it.isNotBlank() }.joinToString(" ").trim())
                        put("app_version", BuildConfig.VERSION_NAME)
                        put("app_version_code", BuildConfig.VERSION_CODE)
                        put("termux", termuxSafe)
                        put("permissions", perms)
                        put("adb", adbSafe)
                        put("app_update", currentAppUpdateStatusJson())
                    }
                    200 to out.toString()
                }

                method == "GET" && path == "/ui/state" -> 200 to buildUiStateJson().toString()

                method == "POST" && path == "/ui/cli/select" -> {
                    val req = JSONObject(body)
                    val cli = CliHarness.entries.firstOrNull { it.id == req.optString("cli") }
                        ?: return 400 to JSONObject().put("error", "unknown cli").toString()
                    val model = if (req.has("model")) req.optString("model").trim() else null
                    val sid = req.optString("session_id").takeIf { it.isNotBlank() }
                    if (!app.agentRunner.recordSessionAgentSelection(cli, model, sid)) return conflict()
                    200 to JSONObject().put("ok", true).toString()
                }

                method == "POST" && path == "/ui/cli/refresh_models" -> {
                    val cli = if (body.isBlank()) "" else JSONObject(body).optString("cli")
                    val requests = JSONObject()
                    if (cli.isEmpty() || cli == "agy") requests.put("agy", app.termuxBootstrap.fetchAgyModelsIfNeeded(true))
                    if (cli.isEmpty() || cli == "codex") requests.put("codex", app.termuxBootstrap.fetchCodexModelsIfNeeded(true))
                    200 to JSONObject().put("ok", requests.length() > 0).put("requests", requests).toString()
                }

                method == "POST" && path == "/ui/cli/install" -> {
                    val cli = CliHarness.entries.firstOrNull { it.id == JSONObject(body).optString("cli") }
                        ?: return 400 to JSONObject().put("error", "unknown cli").toString()
                    val r = app.termuxBootstrap.installCli(cli)
                    200 to JSONObject().put("ok", r.isSuccess).put("error", r.exceptionOrNull()?.message).toString()
                }

                method == "POST" && path == "/ui/cli/update" -> {
                    val req = if (body.isBlank()) JSONObject() else JSONObject(body)
                    if (req.optBoolean("all", false)) {
                        app.termuxBootstrap.updateAllPendingClis()
                        200 to JSONObject().put("ok", true).toString()
                    } else {
                        val cli = CliHarness.entries.firstOrNull { it.id == req.optString("cli") }
                            ?: return 400 to JSONObject().put("error", "unknown cli").toString()
                        val r = app.termuxBootstrap.updateCli(cli)
                        200 to JSONObject().put("ok", r.isSuccess).put("error", r.exceptionOrNull()?.message).toString()
                    }
                }

                method == "POST" && path == "/ui/cli/check_updates" -> {
                    app.termuxBootstrap.checkCliUpdatesIfDue(force = true)
                    200 to JSONObject().put("ok", true).toString()
                }

                method == "POST" && path == "/ui/cli/health" -> {
                    val cli = CliHarness.entries.firstOrNull { it.id == JSONObject(body).optString("cli") }
                        ?: return 400 to JSONObject().put("error", "unknown cli").toString()
                    val r = app.termuxBootstrap.healthCheckCli(cli)
                    200 to JSONObject().put("ok", r.isSuccess).put("error", r.exceptionOrNull()?.message).toString()
                }

                method == "POST" && path == "/ui/cli/signin" -> {
                    val req = JSONObject(body)
                    val cli = CliHarness.entries.firstOrNull { it.id == req.optString("cli") }
                        ?: return 400 to JSONObject().put("error", "unknown cli").toString()
                    val mode = req.optString("mode", "oauth")
                    val remote = req.optBoolean("remote", false)
                    val r = if (mode == "apikey") {
                        app.termuxBootstrap.signInWithApiKey(cli, req.optString("api_key", ""))
                    } else {
                        app.termuxBootstrap.authenticateCli(cli, remote = remote)
                    }
                    200 to JSONObject().put("ok", r.isSuccess).put("error", r.exceptionOrNull()?.message).toString()
                }

                method == "POST" && path == "/ui/cli/submit_code" -> {
                    val req = JSONObject(body)
                    val cli = CliHarness.entries.firstOrNull { it.id == req.optString("cli") }
                        ?: return 400 to JSONObject().put("error", "unknown cli").toString()
                    val r = app.termuxBootstrap.submitAuthCode(cli, req.optString("code", ""))
                    200 to JSONObject().put("ok", r.isSuccess).toString()
                }

                method == "POST" && path == "/ui/cli/signout" -> {
                    val cli = CliHarness.entries.firstOrNull { it.id == JSONObject(body).optString("cli") }
                        ?: return 400 to JSONObject().put("error", "unknown cli").toString()
                    app.termuxBootstrap.signOutCli(cli)
                    200 to JSONObject().put("ok", true).toString()
                }

                method == "POST" && path == "/ui/cli/cancel_auth" -> {
                    app.termuxBootstrap.cancelAuthState()
                    200 to JSONObject().put("ok", true).toString()
                }

                method == "POST" && path == "/ui/cli/cancel_job" -> {
                    app.termuxBootstrap.cancelRunningJobState()
                    200 to JSONObject().put("ok", true).toString()
                }

                method == "POST" && path == "/ui/github/install" -> {
                    val r = app.termuxBootstrap.installGitHubCli()
                    200 to JSONObject().apply {
                        put("ok", r.isSuccess)
                        if (r.isFailure) put("error", r.exceptionOrNull()?.message ?: "install_failed")
                    }.toString()
                }

                method == "POST" && path == "/ui/github/auth" -> {
                    val req = runCatching { if (body.isBlank()) JSONObject() else JSONObject(body) }.getOrNull()
                    val remote = req?.optBoolean("remote", false) == true
                    val r = app.termuxBootstrap.startGitHubAuth(remote = remote)
                    200 to JSONObject().apply {
                        put("ok", r.isSuccess)
                        if (r.isFailure) put("error", r.exceptionOrNull()?.message ?: "auth_failed")
                    }.toString()
                }

                method == "POST" && path == "/ui/github/cancel_auth" -> {
                    app.termuxBootstrap.cancelGitHubAuth()
                    200 to JSONObject().put("ok", true).toString()
                }

                method == "POST" && path == "/ui/github/signout" -> {
                    app.termuxBootstrap.signOutGitHubCli()
                    200 to JSONObject().put("ok", true).toString()
                }

                method == "POST" && path == "/ui/github/config" -> {
                    val req = runCatching { if (body.isBlank()) JSONObject() else JSONObject(body) }.getOrNull() ?: JSONObject()
                    val r = app.termuxBootstrap.saveGitHubConfig(
                        gitName = req.optString("git_name", ""),
                        gitEmail = req.optString("git_email", ""),
                        defaultRepo = req.optString("default_repo", ""),
                    )
                    200 to JSONObject().put("ok", r.isSuccess).toString()
                }

                method == "POST" && path == "/ui/github/refresh" -> {
                    app.termuxBootstrap.syncRealCliStates(force = true)
                    200 to JSONObject().put("ok", true).toString()
                }

                method == "POST" && path == "/ui/github/issues/check" -> {
                    val req = runCatching { if (body.isBlank()) JSONObject() else JSONObject(body) }.getOrNull() ?: JSONObject()
                    val repo = req.optString("repo", "").trim()
                    val num = req.optInt("number", 0)
                    val notes = app.githubIssueWatcher.checkNow(repoFilter = repo, numberFilter = num, bypassEtag = true)
                    val arr = JSONArray().apply { notes.forEach { put(it.toJson()) } }
                    200 to JSONObject()
                        .put("ok", true)
                        .put("count", notes.size)
                        .put("notifications", arr)
                        .put("tracked_issues", app.githubIssueWatcher.toPublicJsonArray())
                        .toString()
                }

                method == "POST" && path == "/ui/github/auto_react" -> {
                    val req = runCatching { if (body.isBlank()) JSONObject() else JSONObject(body) }.getOrNull() ?: JSONObject()
                    val enabled = req.optBoolean("enabled", false)
                    app.termuxBootstrap.setGitHubAutoReactOwner(enabled)
                    200 to JSONObject().put("ok", true).put("auto_react_owner", enabled).toString()
                }

                method == "POST" && path == "/ui/github/issues/track" -> {
                    val req = runCatching { if (body.isBlank()) JSONObject() else JSONObject(body) }.getOrNull() ?: JSONObject()
                    val repo = req.optString("repo", "").trim()
                        .ifEmpty { app.termuxBootstrap.status.value.github.defaultRepo.ifBlank { "espresso3389/methings" } }
                    val num = req.optInt("number", 0)
                    val item = app.githubIssueWatcher.trackIssue(
                        repoRaw = repo,
                        number = num,
                        title = req.optString("title", ""),
                        url = req.optString("url", ""),
                        sessionId = req.optString("session_id", "").ifBlank { app.agentRunner.activeSessionId.value },
                        originHandle = app.peerMeshController.getLocalHandle(),
                        newlyCreated = req.optBoolean("newly_created", false),
                    )
                    if (item == null) {
                        400 to JSONObject().put("ok", false).put("error", "invalid_repo_or_number").toString()
                    } else {
                        200 to JSONObject()
                            .put("ok", true)
                            .put("issue", item.toJson())
                            .put("tracked_issues", app.githubIssueWatcher.toPublicJsonArray())
                            .toString()
                    }
                }

                method == "POST" && path == "/ui/github/issues/untrack" -> {
                    val req = runCatching { if (body.isBlank()) JSONObject() else JSONObject(body) }.getOrNull() ?: JSONObject()
                    val repo = req.optString("repo", "").trim()
                    val num = req.optInt("number", 0)
                    val removed = app.githubIssueWatcher.untrackIssue(repo, num)
                    200 to JSONObject()
                        .put("ok", true)
                        .put("removed", removed)
                        .put("tracked_issues", app.githubIssueWatcher.toPublicJsonArray())
                        .toString()
                }

                method == "GET" && path == "/ui/ogp" -> {
                    val targetUrl = query["url"]?.trim().orEmpty()
                    if (targetUrl.isEmpty()) {
                        400 to JSONObject().put("ok", false).put("error", "missing_url").toString()
                    } else {
                        val preview = app.ogpPreviewFetcher.fetch(targetUrl)
                        200 to preview.toJson().toString()
                    }
                }

                method == "POST" && path == "/ui/termux/install_base" -> {
                    val r = app.termuxBootstrap.installBaseUbuntu()
                    200 to JSONObject().put("ok", r.isSuccess).toString()
                }

                method == "POST" && path == "/ui/termux/verify_external_apps" -> {
                    app.termuxBootstrap.markExternalAppsReadyManually()
                    200 to JSONObject().put("ok", true).toString()
                }

                method == "POST" && path == "/ui/termux/mark_external_apps" -> {
                    app.termuxBootstrap.markExternalAppsReadyManually()
                    200 to JSONObject().put("ok", true).toString()
                }

                method == "POST" && path == "/ui/termux/download_apk" -> {
                    bgScope.launch { app.termuxBootstrap.downloadAndInstallTermux() }
                    200 to JSONObject().put("ok", true).toString()
                }

                method == "POST" && path == "/ui/termux/sync" -> {
                    app.termuxBootstrap.refreshStatus()
                    if (app.termuxBootstrap.status.value.backend == jp.espresso3389.methings.service.LinuxBackend.LINUX_TERMINAL) {
                        app.termuxBootstrap.probeLinuxTerminal()
                    }
                    app.termuxBootstrap.syncRealCliStates(force = true)
                    app.termuxBootstrap.fetchAgyModelsIfNeeded(force = false)
                    app.termuxBootstrap.fetchCodexModelsIfNeeded(force = false)
                    200 to JSONObject().put("ok", true).toString()
                }

                method == "POST" && path == "/ui/linux/backend" -> {
                    val req = if (body.isBlank()) JSONObject() else JSONObject(body)
                    val id = req.optString("backend", "termux")
                    val b = jp.espresso3389.methings.service.LinuxBackend.entries.firstOrNull { it.id == id }
                        ?: jp.espresso3389.methings.service.LinuxBackend.TERMUX
                    app.termuxBootstrap.setBackend(b)
                    ensureBindMatchesConfig()
                    200 to JSONObject().put("ok", true).put("backend", b.id).toString()
                }

                method == "POST" && path == "/ui/linux/avf_probe" -> {
                    ensureBindMatchesConfig()
                    val ok = app.termuxBootstrap.probeLinuxTerminal()
                    if (ok) app.termuxBootstrap.syncRealCliStates(force = true)
                    val st = app.termuxBootstrap.status.value
                    200 to JSONObject()
                        .put("ok", ok)
                        .put("ready", st.linuxTerminalReady)
                        .put("info", st.linuxTerminalInfo ?: JSONObject.NULL)
                        .toString()
                }

                method == "POST" && path == "/ui/linux/avf_open_terminal" -> {
                    ensureBindMatchesConfig()
                    val r = app.termuxBootstrap.copyAvfSetupAndOpenTerminal(accessToken)
                    200 to JSONObject().put("ok", r.isSuccess).put("error", r.exceptionOrNull()?.message).toString()
                }

                method == "POST" && path == "/mcp" -> handleMcpJsonRpc(body, runId = reqRunId, sessionId = reqSessionId)
                method == "GET" && path == "/mcp" -> 405 to JSONObject().put("error", "Use POST for MCP Streamable HTTP").toString()
                method == "DELETE" && path == "/mcp" -> 200 to JSONObject().put("ok", true).toString()

                method == "POST" && path == "/termux/progress" -> {
                    val json = if (body.isBlank()) JSONObject() else JSONObject(body)
                    app.termuxBootstrap.onProgressReport(json)
                    200 to JSONObject().put("ok", true).toString()
                }

                method == "POST" && path == "/termux/open_url" -> {
                    val json = if (body.isBlank()) JSONObject() else JSONObject(body)
                    val url = json.optString("url", "").trim()
                    val code = json.optString("code", "").trim().takeIf { it.isNotEmpty() }
                    val opened = app.termuxBootstrap.onOpenUrlRequest(url, code)
                    200 to JSONObject().put("ok", opened).put("url", url).toString()
                }

                method == "POST" && path == "/termux/fast_vision_result" -> {
                    val reqId = query["req_id"].orEmpty()
                    if (reqId.isNotBlank()) {
                        app.termuxBootstrap.onFastVisionResult(reqId, body)
                    }
                    200 to JSONObject().put("ok", true).toString()
                }

                method == "POST" && path == "/termux/chat_event" -> {
                    val runId = query["run_id"].orEmpty()
                    val cliId = query["cli"].orEmpty()
                    val json = runCatching { if (body.isBlank()) JSONObject() else JSONObject(body) }.getOrNull()
                    if (json != null) {
                        app.agentRunner.onCliStreamEvent(runId, cliId, json)
                    }
                    200 to JSONObject().put("ok", true).toString()
                }

                else -> 404 to JSONObject().put("error", "not_found").toString()
            }
        } catch (e: Exception) {
            500 to JSONObject().put("error", e.message ?: e.javaClass.simpleName).toString()
        }
    }

    private fun handleMcpJsonRpc(
        body: String,
        runId: String? = null,
        sessionId: String? = null,
    ): Pair<Int, String> {
        val req = JSONObject(body)
        val id = req.opt("id")
        val method = req.optString("method")
        val params = req.optJSONObject("params") ?: JSONObject()

        fun okRpc(result: JSONObject): Pair<Int, String> =
            200 to JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", result).toString()

        fun errRpc(code: Int, message: String): Pair<Int, String> =
            200 to JSONObject().put("jsonrpc", "2.0").put("id", id)
                .put("error", JSONObject().put("code", code).put("message", message)).toString()

        return when {
            method.startsWith("notifications/") -> 202 to ""
            method == "ping" -> okRpc(JSONObject())
            method == "initialize" -> okRpc(
                JSONObject()
                    .put("protocolVersion", "2024-11-05")
                    .put("capabilities", JSONObject().put("tools", JSONObject()))
                    .put("serverInfo", JSONObject().put("name", "methings-v2-android").put("version", "2.0"))
            )

            method == "tools/list" -> {
                val arr = JSONArray()
                // Include meta-control tools + all ToolRegistry device tools
                arr.put(mcpToolDef("agent_status", "Get current in-phone agent status, model, USB state, and session info.", JSONObject().put("type", "object").put("properties", JSONObject())))
                arr.put(
                    mcpToolDef(
                        "agent_chat",
                        "Send a prompt to the in-phone autonomous agent and optionally wait for its complete reply.",
                        JSONObject()
                            .put("type", "object")
                            .put(
                                "properties",
                                JSONObject()
                                    .put("prompt", JSONObject().put("type", "string"))
                                    .put("wait", JSONObject().put("type", "boolean").put("description", "Wait for the agent turn to finish and return its reply (default true)."))
                            )
                            .put("required", JSONArray().put("prompt"))
                    )
                )
                arr.put(mcpToolDef("agent_set_model", "Change the in-phone agent's LLM model or autonomous_mode.", JSONObject().put("type", "object").put("properties", JSONObject().put("model", JSONObject().put("type", "string")).put("autonomous_mode", JSONObject().put("type", "boolean")))))
                for (t in app.toolRegistry.specs) {
                    arr.put(mcpToolDef(t.name, t.description, t.parametersSchema))
                }
                okRpc(JSONObject().put("tools", arr))
            }

            method == "tools/call" -> {
                val name = params.getString("name")
                val args = params.optJSONObject("arguments") ?: JSONObject()
                when (name) {
                    "agent_status" -> okRpc(mcpTextResult(buildStatusJson().toString(2)))
                    "agent_chat" -> {
                        val prompt = args.getString("prompt")
                        val wait = args.optBoolean("wait", true)
                        val beforeCount = app.agentRunner.chatEntries.value.size
                        val rejection = app.agentRunner.sendUserMessage(prompt)
                        if (rejection != null) {
                            okRpc(mcpTextResult(JSONObject().put("ok", false).put("error", rejection).toString()))
                        } else if (!wait) {
                            okRpc(mcpTextResult(JSONObject().put("ok", true).put("sent", prompt).toString()))
                        } else {
                            val replyObj = waitForAgentTurn(beforeCount, 90_000L)
                            okRpc(mcpTextResult(replyObj.toString(2)))
                        }
                    }
                    "agent_set_model" -> {
                        val cur = app.settingsStore.settings.value
                        val updated = cur.copy(
                            model = if (args.has("model")) args.getString("model").trim() else cur.model,
                            autonomousMode = if (args.has("autonomous_mode")) args.getBoolean("autonomous_mode") else cur.autonomousMode,
                        )
                        app.settingsStore.update(updated)
                        okRpc(mcpTextResult(JSONObject().put("ok", true).put("model", updated.model).put("autonomous_mode", updated.autonomousMode).toString()))
                    }
                    else -> {
                        val call = ToolCall("mcp_${UUID.randomUUID().toString().take(8)}", name, args)
                        val res = withCallerSession(runId, sessionId) {
                            runBlocking { app.toolRegistry.execute(call) }
                        }
                        // Keep transcript fragments and voice session handles out of chat/tool previews.
                        if (!name.startsWith("stt_") && name != "voice_chat") {
                            app.agentRunner.onExternalMcpToolResult(
                                toolName = name,
                                args = args,
                                result = res,
                                runId = runId,
                                sessionId = sessionId,
                            )
                        }
                        val content = JSONArray().apply {
                            put(JSONObject().put("type", "text").put("text", res.text))
                            if (res.imageBase64Jpeg != null) {
                                put(JSONObject().put("type", "image").put("data", res.imageBase64Jpeg).put("mimeType", res.mediaMimeType ?: "image/jpeg"))
                            } else if (res.mediaBase64 != null && res.mediaMimeType != null) {
                                when {
                                    res.mediaMimeType.startsWith("audio/", true) -> {
                                        put(JSONObject().put("type", "audio").put("data", res.mediaBase64).put("mimeType", res.mediaMimeType))
                                    }
                                    res.mediaMimeType.startsWith("image/", true) -> {
                                        put(JSONObject().put("type", "image").put("data", res.mediaBase64).put("mimeType", res.mediaMimeType))
                                    }
                                    else -> {
                                        put(
                                            JSONObject()
                                                .put("type", "resource")
                                                .put(
                                                    "resource",
                                                    JSONObject()
                                                        .put("uri", res.mediaUri ?: "file:///attachment")
                                                        .put("mimeType", res.mediaMimeType)
                                                        .put("blob", res.mediaBase64)
                                                )
                                        )
                                    }
                                }
                            }
                        }
                        okRpc(JSONObject().put("content", content).put("isError", res.isError))
                    }
                }
            }

            else -> errRpc(-32601, "Method not found: $method")
        }
    }

    private fun mcpToolDef(name: String, desc: String, schema: JSONObject): JSONObject =
        JSONObject().put("name", name).put("description", desc).put("inputSchema", schema)

    private fun mcpTextResult(text: String): JSONObject =
        JSONObject().put("content", JSONArray().put(JSONObject().put("type", "text").put("text", text)))

    private fun waitForAgentTurn(beforeCount: Int, timeoutMs: Long): JSONObject {
        val deadline = System.currentTimeMillis() + timeoutMs
        // Give coroutine a moment to flip isRunning = true
        Thread.sleep(150)
        while (app.agentRunner.isRunning.value && System.currentTimeMillis() < deadline) {
            Thread.sleep(250)
        }
        val all = app.agentRunner.chatEntries.value
        val newEntries = if (all.size > beforeCount) all.subList(beforeCount, all.size) else emptyList()
        val arr = JSONArray()
        var lastAssistantText = ""
        var lastReplyImageB64: String? = null
        for (e in newEntries) {
            if (e.role.name == "ASSISTANT") lastAssistantText = e.text
            if (e.role.name != "USER" && !e.imageBase64Jpeg.isNullOrEmpty() && e.imageBase64Jpeg.length <= 600_000) {
                lastReplyImageB64 = e.imageBase64Jpeg
            }
            arr.put(JSONObject().apply {
                put("id", e.id)
                put("role", e.role.name)
                putChatTime(e)
                if (e.title != null) put("title", e.title)
                put("text", e.text.take(1500))
                put("has_image", e.imageBase64Jpeg != null)
                if (e.imageBase64Jpeg != null) put("image_url", "/entry/image?id=${e.id}")
            })
        }
        return JSONObject()
            .put("ok", true)
            .put("completed", !app.agentRunner.isRunning.value)
            .put("reply", lastAssistantText)
            .put("new_entries_count", arr.length())
            .put("entries", arr)
            .apply {
                if (lastReplyImageB64 != null) put("reply_image_base64_jpeg", lastReplyImageB64)
            }
    }

    private fun buildUiStateJson(): JSONObject {
        val refresh = app.termuxBootstrap.modelRefresh.toMap()
        val t = app.termuxBootstrap.status.value
        val ar = app.toolRegistry.arCoreSlam.liveState.value
        val pm = app.getSystemService(Context.POWER_SERVICE) as PowerManager
        val perms = JSONObject().apply {
            put("accessibility", AgentAccessibilityService.instance.value != null)
            put("notifications", AgentNotificationListener.instance.value != null)
            put("battery", pm.isIgnoringBatteryOptimizations(app.packageName))
            put(
                "post_notifications",
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    ContextCompat.checkSelfPermission(app, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
                } else true
            )
            put("camera", ContextCompat.checkSelfPermission(app, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
            put("microphone", app.toolRegistry.audioRecorderController.hasPermission())
            put("bluetooth", app.toolRegistry.bleController.hasPermissions())
            put("media_images", app.toolRegistry.mediaClipboardController.hasMediaImagesPermission())
            put("location", ContextCompat.checkSelfPermission(app, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED)
            put("overlay", Settings.canDrawOverlays(app))
        }
        val termuxObj = JSONObject().apply {
            put("backend", t.backend.id)
            put("linux_terminal_installed", t.linuxTerminalInstalled)
            put("linux_terminal_ready", t.linuxTerminalReady)
            put("linux_terminal_info", t.linuxTerminalInfo ?: JSONObject.NULL)
            put("avf_configured", t.avfConfigured)
            put("avf_proxy_port", app.termuxBootstrap.getActiveAvfProxyPort())
            put("linux_ready", t.linuxReady)
            put("avf_setup_cmd", app.termuxBootstrap.buildAvfSetupCommand(accessToken))
            put("stage", t.stage.name)
            put("termux_installed", t.termuxInstalled)
            put("run_command_granted", t.runCommandGranted)
            put("external_apps_ready", t.externalAppsReady)
            put("base_ubuntu_ready", t.baseUbuntuReady)
            put("installed_clis", JSONArray(t.installedClis.map { it.id }))
            put("authenticated_clis", JSONArray(t.authenticatedClis.map { it.id }))
            put("selected_cli", t.selectedCli.id)
            put("selected_models", JSONObject().apply {
                for ((k, v) in t.selectedModels) put(k.id, v)
            })
            put("model_refresh", JSONObject(refresh))
            put("available_agy_models", JSONArray().apply {
                for ((id, label) in t.availableAgyModels) {
                    put(JSONObject().put("id", id).put("label", label))
                }
            })
            put("available_codex_models", JSONArray().apply {
                for ((id, label) in t.availableCodexModels) {
                    put(JSONObject().put("id", id).put("label", label))
                }
            })
            put("cli_versions", JSONObject().apply {
                for ((k, v) in t.cliVersions) put(k.id, v)
            })
            put("cli_updates", JSONObject().apply {
                for ((k, u) in t.cliUpdates) {
                    put(
                        k.id,
                        JSONObject()
                            .put("current", u.currentVersion)
                            .put("latest", u.latestVersion)
                            .put("has_update", u.hasUpdate)
                    )
                }
            })
            put("health_results", JSONObject().apply {
                for ((k, h) in t.healthResults) {
                    put(k.id, JSONObject().put("ok", h.first).put("message", h.second))
                }
            })
            put("installing_cli", t.installingCli?.id ?: JSONObject.NULL)
            put("checking_cli", t.checkingCli?.id ?: JSONObject.NULL)
            put("checking_updates", t.checkingUpdates)
            put("authenticating_cli", t.authenticatingCli?.id ?: JSONObject.NULL)
            put("pending_auth_url", t.pendingAuthUrl ?: JSONObject.NULL)
            put("pending_device_code", t.pendingDeviceCode ?: JSONObject.NULL)
            put("auth_code_submitted", t.authCodeSubmitted)
            put("updating_queue", JSONArray(t.updatingQueue.map { it.id }))
            put("job_progress", t.jobProgress)
            put("running_job_label", t.runningJobLabel ?: JSONObject.NULL)
            put("status_text", t.statusText)
            put("error_text", t.errorText ?: JSONObject.NULL)
            put("download_progress", t.downloadProgress ?: JSONObject.NULL)
            put("enable_cmd", TermuxBootstrapManager.enableExternalAppsCommand(app.packageName))
            put("github", JSONObject().apply {
                val g = t.github
                put("installed", g.installed)
                put("version", g.version)
                put("authenticated", g.authenticated)
                put("username", g.username)
                put("git_name", g.gitName)
                put("git_email", g.gitEmail)
                put("default_repo", g.defaultRepo)
                put("auto_react_owner", g.autoReactOwner)
                put("installing", g.installing)
                put("authenticating", g.authenticating)
                put("device_code", g.deviceCode ?: JSONObject.NULL)
                put("auth_url", g.authUrl ?: JSONObject.NULL)
                put("status_text", g.statusText)
                put("error_text", g.errorText ?: JSONObject.NULL)
                put("tracked_issues", app.githubIssueWatcher.toPublicJsonArray())
            })
        }
        return JSONObject().apply {
            put("status", buildStatusJson().apply {
                put("app_version", BuildConfig.VERSION_NAME)
                put("app_version_code", BuildConfig.VERSION_CODE)
                put("update_server_url", app.settingsStore.settings.value.updateServerUrl)
                put("auto_update_enabled", app.settingsStore.settings.value.autoUpdateEnabled)
            })
            put("termux", termuxObj)
            put("permissions", perms)
            put("accessibility_policy", buildAccessibilityPolicyJson())
            put("slam", ar.toJson())
            put("remote", buildRemoteJson())
            put("relay", app.remoteRelayController.getStatusJson(accessToken))
            put("peers", app.peerMeshController.getStatusJson())
            put("adb", app.toolRegistry.localAdbController.getStatusJson())
            put("aicore", app.toolRegistry.aiCoreController.getStatusJson())
            put("auto_blocker", buildAutoBlockerJson())
            put("battery", buildBatteryJson())
            put("network", buildNetworkJson())
            put("app_update", currentAppUpdateStatusJson())
            put("peer_update", peerUpdates.toStateJson())
            put("battery_hint", BatteryHint.pending(app))
            put("ui_prefs", buildUiPrefsJson())
            put("active_app", activeWebApp ?: JSONObject.NULL)
            put("has_builtin_llm", app.settingsStore.settings.value.apiKey.isNotBlank())
        }
    }

    private fun buildAccessibilityPolicyJson(): JSONObject {
        val policy = app.toolRegistry.accessibilityPolicyStore.policy.value
        val unlock = app.toolRegistry.unlockCredentialStore.status()
        val recentArr = JSONArray()
        for (c in app.toolRegistry.accessibilityPolicyStore.recentCalls.value.take(5)) {
            recentArr.put(c.toJson())
        }
        return policy.toJson().apply {
            put("unlock_configured", unlock.configured)
            put("unlock_kind", unlock.kind.id)
            put("recent_calls", recentArr)
        }
    }

    /** Downloads, waits for hardware blockers and installs. Every step is reported through [AppUpdater]'s state. */
    private suspend fun runManualAppUpdate(
        targetVer: String,
        sizeBytes: Long,
        download: suspend (
            onByteProgress: (downloaded: Long, total: Long, percent: Int) -> Unit,
            onVerifying: () -> Unit,
        ) -> Result<File>,
    ) {
        app.appUpdater.setState(
            OtaProgressState(
                phase = "downloading",
                targetVersion = targetVer,
                downloadedBytes = 0L,
                totalBytes = sizeBytes,
                percent = 0,
            )
        )
        // A reset turns the phase back to idle. Progress reported after that must not revive the job.
        val apkFile = download(
            { dl, tot, pct ->
                if (app.appUpdater.isBusy()) {
                    app.appUpdater.setState(
                        OtaProgressState(
                            phase = "downloading",
                            targetVersion = targetVer,
                            downloadedBytes = dl,
                            totalBytes = tot,
                            percent = pct,
                        )
                    )
                }
            },
            {
                if (app.appUpdater.isBusy()) {
                    app.appUpdater.setState(
                        OtaProgressState(
                            phase = "verifying",
                            targetVersion = targetVer,
                            downloadedBytes = sizeBytes,
                            totalBytes = sizeBytes,
                            percent = 100,
                            detail = "SHA-256",
                        )
                    )
                }
            },
        ).getOrElse { ex ->
            if (!app.appUpdater.isBusy()) return
            app.appUpdater.setState(
                OtaProgressState(
                    phase = "error",
                    targetVersion = targetVer,
                    error = "ダウンロード/検証失敗: ${ex.message}",
                )
            )
            return
        }

        // Wait for non-resumable hardware blockers (voice chat, video/audio recording,
        // firmware flash, USB serial/ECM, ARCore SLAM). External Linux CLI agent turns
        // survive the restart via MCP proxy retry + active run persistence and do NOT block!
        var blockers = app.toolRegistry.collectUpdateBlockers()
        while (blockers.isNotEmpty() && !app.appUpdater.isForceInterruptRequested()) {
            if (app.appUpdater.getState().phase == "idle") return
            app.appUpdater.setState(
                OtaProgressState(
                    phase = "waiting_blockers",
                    targetVersion = targetVer,
                    downloadedBytes = sizeBytes,
                    totalBytes = sizeBytes,
                    percent = 100,
                    detail = blockers.joinToString(", ") { it.label },
                    blockers = blockers,
                )
            )
            kotlinx.coroutines.delay(400L)
            if (app.appUpdater.getState().phase == "idle") return
            blockers = app.toolRegistry.collectUpdateBlockers()
        }
        if (blockers.isNotEmpty() && app.appUpdater.isForceInterruptRequested()) {
            app.toolRegistry.forceStopInterruptibleUpdateBlockers()
            kotlinx.coroutines.delay(250L)
        }
        app.appUpdater.clearForceInterruptRequested()
        if (app.appUpdater.getState().phase == "idle") return
        app.agentRunner.flushStateForRestart()

        if (app.toolRegistry.localAdbController.isReady()) {
            app.appUpdater.setState(
                OtaProgressState(
                    phase = "installing",
                    targetVersion = targetVer,
                    downloadedBytes = sizeBytes,
                    totalBytes = sizeBytes,
                    percent = 82,
                    detail = "pm install -r",
                    method = "local_adb",
                )
            )
            val installing = app.appUpdater.getState()
            val r = app.toolRegistry.localAdbController.selfInstallApkAndRelaunch(
                apkFile, observeFailure = isSamsungAutoBlockerPresent(),
            )
            if (app.appUpdater.getState() !== installing) return
            if (r.isSuccess) {
                app.appUpdater.setState(
                    OtaProgressState(
                        phase = "restarting",
                        targetVersion = targetVer,
                        downloadedBytes = sizeBytes,
                        totalBytes = sizeBytes,
                        percent = 100,
                        detail = "am start",
                        method = "local_adb",
                    )
                )
            } else {
                app.appUpdater.setState(
                    OtaProgressState(
                        phase = "error",
                        targetVersion = targetVer,
                        error = r.exceptionOrNull()?.message ?: "ADB 更新失敗",
                    )
                )
            }
        } else if (app.appUpdater.canInstallPackages()) {
            app.appUpdater.setLastDownloadedApk(apkFile)
            app.appUpdater.setState(
                OtaProgressState(
                    phase = "installing",
                    targetVersion = targetVer,
                    downloadedBytes = sizeBytes,
                    totalBytes = sizeBytes,
                    percent = 90,
                    detail = "Android Installer",
                    method = "android_installer_ui",
                )
            )
            app.startActivity(app.appUpdater.createInstallIntent(apkFile))
        } else {
            app.appUpdater.setState(
                OtaProgressState(
                    phase = "error",
                    targetVersion = targetVer,
                    error = "内蔵 Wireless ADB が未接続かつ「不明なアプリのインストール」が未許可です。",
                )
            )
        }
    }

    private val autoOtaRunning = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun currentAppUpdateStatusJson(): JSONObject =
        app.appUpdater.getStatusJson(app.settingsStore.settings.value.autoUpdateEnabled)

    internal suspend fun maybeRunAutoOtaUpdate(check: jp.espresso3389.methings.update.UpdateCheckResult): Boolean {
        val autoEnabled = app.settingsStore.settings.value.autoUpdateEnabled
        val adbReady = app.toolRegistry.localAdbController.isReady()
        val blockers = app.toolRegistry.collectUpdateBlockers()
        val (allowed, skipReason) = app.appUpdater.canAttemptAutoUpdate(
            autoUpdateEnabled = autoEnabled,
            check = check,
            adbReady = adbReady,
            hasBlockers = blockers.isNotEmpty(),
        )
        if (!allowed) {
            app.appUpdater.setLastAutoSkipReason(skipReason)
            return false
        }
        if (!autoOtaRunning.compareAndSet(false, true)) return false
        try {
            if (app.appUpdater.isBusy()) return false
            val targetVer = check.manifest.versionName
            app.appUpdater.setState(
                jp.espresso3389.methings.update.OtaProgressState(
                    phase = "downloading",
                    targetVersion = targetVer,
                    downloadedBytes = 0L,
                    totalBytes = check.manifest.sizeBytes,
                    percent = 0,
                    detail = "auto",
                )
            )
            val apkFile = app.appUpdater.downloadApk(
                manifest = check.manifest,
                onByteProgress = { dl, tot, pct ->
                    app.appUpdater.setState(
                        jp.espresso3389.methings.update.OtaProgressState(
                            phase = "downloading",
                            targetVersion = targetVer,
                            downloadedBytes = dl,
                            totalBytes = tot,
                            percent = pct,
                            detail = "auto",
                        )
                    )
                },
                onVerifying = {
                    app.appUpdater.setState(
                        jp.espresso3389.methings.update.OtaProgressState(
                            phase = "verifying",
                            targetVersion = targetVer,
                            downloadedBytes = check.manifest.sizeBytes,
                            totalBytes = check.manifest.sizeBytes,
                            percent = 100,
                            detail = "SHA-256",
                        )
                    )
                },
            ).getOrElse { ex ->
                app.appUpdater.recordAutoUpdateFailure(
                    check.manifest.versionCode,
                    ex.message ?: "download_failed",
                )
                app.appUpdater.setState(jp.espresso3389.methings.update.OtaProgressState(phase = "idle"))
                return false
            }

            // Re-check setting, blockers, and Wireless ADB right before restarting.
            if (!app.settingsStore.settings.value.autoUpdateEnabled) {
                app.appUpdater.setLastAutoSkipReason("disabled")
                app.appUpdater.setState(jp.espresso3389.methings.update.OtaProgressState(phase = "idle"))
                return false
            }
            if (app.appUpdater.getState().phase == "idle") return false
            if (app.toolRegistry.collectUpdateBlockers().isNotEmpty()) {
                app.appUpdater.setLastAutoSkipReason("blockers_active")
                app.appUpdater.setState(jp.espresso3389.methings.update.OtaProgressState(phase = "idle"))
                return false
            }
            if (!app.toolRegistry.localAdbController.isReady()) {
                app.appUpdater.setLastAutoSkipReason("adb_not_ready")
                app.appUpdater.setState(jp.espresso3389.methings.update.OtaProgressState(phase = "idle"))
                return false
            }

            app.agentRunner.flushStateForRestart()
            val installing = jp.espresso3389.methings.update.OtaProgressState(
                phase = "installing",
                targetVersion = targetVer,
                downloadedBytes = check.manifest.sizeBytes,
                totalBytes = check.manifest.sizeBytes,
                percent = 82,
                detail = "pm install -r",
                method = "local_adb",
            )
            app.appUpdater.setState(installing)
            val r = app.toolRegistry.localAdbController.selfInstallApkAndRelaunch(
                apkFile,
                observeFailure = isSamsungAutoBlockerPresent(),
            )
            if (app.appUpdater.getState() !== installing) return false
            if (r.isSuccess) {
                app.appUpdater.clearAutoUpdateFailure()
                app.appUpdater.setState(
                    jp.espresso3389.methings.update.OtaProgressState(
                        phase = "restarting",
                        targetVersion = targetVer,
                        downloadedBytes = check.manifest.sizeBytes,
                        totalBytes = check.manifest.sizeBytes,
                        percent = 100,
                        detail = "am start",
                        method = "local_adb",
                    )
                )
                return true
            } else {
                app.appUpdater.recordAutoUpdateFailure(
                    check.manifest.versionCode,
                    r.exceptionOrNull()?.message ?: "adb_install_failed",
                )
                app.appUpdater.setState(jp.espresso3389.methings.update.OtaProgressState(phase = "idle"))
                return false
            }
        } finally {
            autoOtaRunning.set(false)
        }
    }

    private fun isSamsungAutoBlockerPresent(): Boolean = runCatching {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            app.packageManager.getPackageInfo(
                "com.samsung.android.rampart",
                android.content.pm.PackageManager.PackageInfoFlags.of(0),
            )
        } else {
            @Suppress("DEPRECATION")
            app.packageManager.getPackageInfo("com.samsung.android.rampart", 0)
        }
        true
    }.getOrDefault(false)

    private fun buildAutoBlockerJson(): JSONObject {
        val present = isSamsungAutoBlockerPresent()
        if (!present) {
            return JSONObject()
                .put("present", false)
                .put("enabled", false)
                .put("strict", false)
                .put("blocking_adb", false)
                .put("blocking_unknown_apps", false)
        }
        val cr = app.contentResolver
        var readErr: String? = null
        val mainOn = try {
            android.provider.Settings.Secure.getInt(cr, "rampart_main_switch_enabled", 0) == 1
        } catch (e: Exception) {
            readErr = e.message ?: e.javaClass.simpleName
            false
        }
        val strictOn = runCatching { android.provider.Settings.Secure.getInt(cr, "rampart_strict_protection_switch_enabled", 0) == 1 }.getOrDefault(false)
        val blockAdb = runCatching { android.provider.Settings.Secure.getInt(cr, "rampart_blocked_adb_cmd", 0) == 1 }.getOrDefault(false)
        val blockUnknown = runCatching { android.provider.Settings.Secure.getInt(cr, "rampart_blocked_unknown_apps", 0) == 1 }.getOrDefault(false)
        return JSONObject()
            .put("present", true)
            .put("enabled", mainOn)
            .put("strict", strictOn)
            .put("blocking_adb", mainOn || blockAdb)
            .put("blocking_unknown_apps", mainOn || blockUnknown)
            .put("read_error", readErr ?: JSONObject.NULL)
    }

    private fun openAutoBlockerSettingsAndWatch(watchOnly: Boolean = false): Boolean {
        val opened = if (watchOnly) true else runCatching {
            val intent = android.content.Intent("com.samsung.android.rampart.action.MAIN_SETTING_ACTIVITY").apply {
                addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            app.startActivity(intent)
            true
        }.getOrElse {
            runCatching {
                val fallback = android.content.Intent(android.provider.Settings.ACTION_SECURITY_SETTINGS).apply {
                    addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                app.startActivity(fallback)
                true
            }.getOrDefault(false)
        }
        if (opened) {
            autoBlockerWatchJob?.cancel()
            // Only start auto-return watcher if we can actually read rampart_main_switch_enabled == 1 right now!
            // If SettingsProvider blocks reading or it is already 0, never yank the user back out of Settings.
            val initiallyOn = runCatching {
                android.provider.Settings.Secure.getInt(app.contentResolver, "rampart_main_switch_enabled") == 1
            }.getOrDefault(false)
            if (initiallyOn) {
                autoBlockerWatchJob = bgScope.launch {
                    val cr = app.contentResolver
                    val deadline = System.currentTimeMillis() + 180_000L
                    while (System.currentTimeMillis() < deadline) {
                        kotlinx.coroutines.delay(1500L)
                        val curVal = runCatching {
                            android.provider.Settings.Secure.getInt(cr, "rampart_main_switch_enabled")
                        }.getOrNull() ?: break
                        if (curVal == 0) {
                            val pkg = app.packageName
                            if (app.toolRegistry.localAdbController.isReady()) {
                                runCatching {
                                    app.toolRegistry.localAdbController.execShell(
                                        "am start -n $pkg/jp.espresso3389.methings.ui.MainActivity",
                                        timeoutMs = 5_000L,
                                    )
                                }
                            } else {
                                runCatching {
                                    val back = android.content.Intent(app, jp.espresso3389.methings.ui.MainActivity::class.java).apply {
                                        addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP or android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                                    }
                                    app.startActivity(back)
                                }
                            }
                            break
                        }
                    }
                }
            }
        }
        return opened
    }

    private fun buildCapabilitiesJson(): JSONObject {
        val state = buildUiStateJson()
        val perms = state.optJSONObject("permissions") ?: JSONObject()
        perms.put("install_packages", app.appUpdater.canInstallPackages())
        val t = state.optJSONObject("termux") ?: JSONObject()
        val features = JSONObject().apply {
            put("remote_lan", state.optJSONObject("remote") ?: JSONObject())
            put("remote_relay", state.optJSONObject("relay") ?: JSONObject())
            put("wireless_adb", state.optJSONObject("adb") ?: JSONObject())
            put("aicore", state.optJSONObject("aicore") ?: JSONObject())
            put("auto_blocker", state.optJSONObject("auto_blocker") ?: JSONObject())
            put("linux_backend", JSONObject().apply {
                put("backend", t.optString("backend", "termux"))
                put("ready", t.optBoolean("linux_ready", false))
                put("linux_terminal_installed", t.optBoolean("linux_terminal_installed", false))
            })
        }
        return JSONObject().apply {
            put("permissions", perms)
            put("features", features)
            put("battery", state.optJSONObject("battery") ?: buildBatteryJson())
            put("network", state.optJSONObject("network") ?: buildNetworkJson())
        }
    }

    private fun buildBatteryJson(): JSONObject = JSONObject().apply {
        val intent = runCatching {
            app.registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        val level = intent?.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100) ?: 100
        val pct = if (level >= 0 && scale > 0) ((level * 100) / scale).coerceIn(0, 100) else -1
        val statusCode = intent?.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1) ?: -1
        val pluggedCode = intent?.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        val tempTenths = intent?.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
        val voltageMv = intent?.getIntExtra(android.os.BatteryManager.EXTRA_VOLTAGE, -1) ?: -1
        val charging = statusCode == android.os.BatteryManager.BATTERY_STATUS_CHARGING ||
            statusCode == android.os.BatteryManager.BATTERY_STATUS_FULL ||
            pluggedCode != 0
        val statusStr = when (statusCode) {
            android.os.BatteryManager.BATTERY_STATUS_CHARGING -> "charging"
            android.os.BatteryManager.BATTERY_STATUS_FULL -> "full"
            android.os.BatteryManager.BATTERY_STATUS_DISCHARGING -> "discharging"
            android.os.BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "not_charging"
            else -> "unknown"
        }
        val pluggedStr = when (pluggedCode) {
            android.os.BatteryManager.BATTERY_PLUGGED_AC -> "ac"
            android.os.BatteryManager.BATTERY_PLUGGED_USB -> "usb"
            android.os.BatteryManager.BATTERY_PLUGGED_WIRELESS -> "wireless"
            else -> "none"
        }
        put("level_pct", pct)
        put("charging", charging)
        put("status", statusStr)
        put("plugged", pluggedStr)
        if (tempTenths != Int.MIN_VALUE) put("temperature_c", tempTenths / 10.0)
        if (voltageMv > 0) put("voltage_mv", voltageMv)
    }

    private fun buildNetworkJson(): JSONObject = JSONObject().apply {
        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
        val active = cm?.activeNetwork
        val caps = active?.let { cm.getNetworkCapabilities(it) }
        val wifi = app.toolRegistry.localAdbController.isWifiConnected()
        val cellular = caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) == true
        val ethernet = caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) == true
        val vpn = caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) == true
        val connected = caps?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        val transport = when {
            wifi -> "wifi"
            ethernet -> "ethernet"
            cellular -> "cellular"
            vpn -> "vpn"
            else -> "none"
        }
        put("connected", connected)
        put("transport", transport)
        put("wifi_connected", wifi)
        put("cellular_connected", cellular)
        put("vpn_active", vpn)
        put("metered", cm?.isActiveNetworkMetered == true)
        put("lan_ip", getLanIpAddress() ?: JSONObject.NULL)
    }

    private fun buildRemoteJson(): JSONObject = JSONObject().apply {
        put("enabled", lanEnabled)
        put("port", port)
        put("lan_ip", getLanIpAddress() ?: JSONObject.NULL)
        put("token", accessToken)
        put("url", getRemoteUrl() ?: JSONObject.NULL)
    }

    private fun getDefaultDeviceName(): String {
        val sysName = runCatching {
            android.provider.Settings.Global.getString(app.contentResolver, android.provider.Settings.Global.DEVICE_NAME)
        }.getOrNull()?.trim()
        if (!sysName.isNullOrBlank()) return sysName
        return android.os.Build.MODEL?.trim()?.ifBlank { "Android" } ?: "Android"
    }

    private fun getDeviceName(): String {
        val custom = uiPrefs.getString("device_name", "").orEmpty().trim()
        return custom.ifEmpty { getDefaultDeviceName() }
    }

    private fun buildUiPrefsJson(): JSONObject = JSONObject().apply {
        put("theme", uiPrefs.getString("theme", "dark").orEmpty().ifBlank { "dark" })
        put("lang", uiPrefs.getString("lang", "auto").orEmpty().ifBlank { "auto" })
        put("accent", uiPrefs.getString("accent", "cyan").orEmpty().ifBlank { "cyan" })
        put("font_scale", uiPrefs.getFloat("font_scale", 1.0f).toDouble())
        put("custom_css", uiPrefs.getString("custom_css", "").orEmpty())
        put("device_name", getDeviceName())
        put("default_device_name", getDefaultDeviceName())
    }

    private fun updateUiPrefs(req: JSONObject): JSONObject {
        val ed = uiPrefs.edit()
        if (req.has("device_name") && !req.isNull("device_name")) {
            val dn = req.optString("device_name", "").trim().take(40)
            ed.putString("device_name", dn)
        }
        if (req.has("theme") && !req.isNull("theme")) {
            val v = req.optString("theme", "").trim().lowercase()
            if (v in setOf("dark", "light", "auto")) ed.putString("theme", v)
        }
        if (req.has("lang") && !req.isNull("lang")) {
            val v = req.optString("lang", "").trim().lowercase()
            if (v in setOf("auto", "en", "ja")) ed.putString("lang", v)
        }
        if (req.has("accent") && !req.isNull("accent")) {
            val v = req.optString("accent", "").trim().lowercase()
            if (v in setOf("cyan", "emerald", "violet", "amber", "rose")) ed.putString("accent", v)
        }
        if (req.has("font_scale") && !req.isNull("font_scale")) {
            val v = req.optDouble("font_scale", 1.0).toFloat().coerceIn(0.85f, 1.30f)
            ed.putFloat("font_scale", v)
        }
        if (req.has("custom_css") && !req.isNull("custom_css")) {
            val css = req.optString("custom_css", "").take(8192)
            ed.putString("custom_css", css)
        }
        ed.commit()
        return buildUiPrefsJson()
    }

    private fun guessMimeType(name: String): String = when {
        name.endsWith(".jpg", true) || name.endsWith(".jpeg", true) -> "image/jpeg"
        name.endsWith(".png", true) -> "image/png"
        name.endsWith(".gif", true) -> "image/gif"
        name.endsWith(".webp", true) -> "image/webp"
        name.endsWith(".svg", true) -> "image/svg+xml; charset=utf-8"
        name.endsWith(".mp3", true) -> "audio/mpeg"
        name.endsWith(".m4a", true) || name.endsWith(".aac", true) -> "audio/mp4"
        name.endsWith(".wav", true) -> "audio/wav"
        name.endsWith(".ogg", true) || name.endsWith(".opus", true) -> "audio/ogg"
        name.endsWith(".flac", true) -> "audio/flac"
        name.endsWith(".mp4", true) || name.endsWith(".m4v", true) -> "video/mp4"
        name.endsWith(".webm", true) -> "video/webm"
        name.endsWith(".mov", true) -> "video/quicktime"
        name.endsWith(".mkv", true) -> "video/x-matroska"
        name.endsWith(".csv", true) -> "text/csv; charset=utf-8"
        name.endsWith(".md", true) -> "text/markdown; charset=utf-8"
        name.endsWith(".txt", true) || name.endsWith(".log", true) -> "text/plain; charset=utf-8"
        name.endsWith(".html", true) || name.endsWith(".htm", true) -> "text/html; charset=utf-8"
        name.endsWith(".json", true) -> "application/json; charset=utf-8"
        name.endsWith(".pdf", true) -> "application/pdf"
        name.endsWith(".zip", true) -> "application/zip"
        else -> "application/octet-stream"
    }

    private fun handleAppAction(action: String, args: JSONObject): JSONObject {
        return try {
            when (action) {
                "ui_prefs_get" -> JSONObject().put("ok", true).put("ui_prefs", buildUiPrefsJson())

                "ui_customize" -> {
                    val updated = updateUiPrefs(args)
                    JSONObject().put("ok", true).put("ui_prefs", updated)
                }

                "session_list" -> {
                    val activeId = app.agentRunner.activeSessionId.value
                    val arr = JSONArray()
                    for (s in app.sessionStore.listSummaries()) {
                        arr.put(JSONObject().apply {
                            put("id", s.id)
                            put("title", s.title)
                            put("updated_at_ms", s.updatedAtMs)
                            put("message_count", s.messageCount)
                            put("active", s.id == activeId)
                    put("running", app.agentRunner.isSessionRunning(s.id))
                        })
                    }
                    JSONObject().put("ok", true).put("active_session_id", activeId).put("sessions", arr)
                }

                "session_read" -> {
                    val sid = args.optString("session_id", "").trim().ifEmpty { app.agentRunner.activeSessionId.value }
                    val aroundId = if (args.has("around_entry_id") && !args.isNull("around_entry_id")) {
                        args.optLong("around_entry_id", -1L).takeIf { it > 0L }
                    } else null
                    val limit = args.optInt("limit", 30).coerceIn(1, 100)
                    val radius = args.optInt("radius", 3).coerceIn(0, 8)
                    val maxChars = args.optInt("max_chars_per_entry", if (aroundId != null) 1200 else 2000).coerceIn(200, 4000)
                    val includeTools = args.optBoolean("include_tools", aroundId == null)

                    val (title, allEntries) = synchronized(app.agentRunner) {
                        if (app.agentRunner.activeSessionId.value == sid) {
                            val sumTitle = app.sessionStore.listSummaries().firstOrNull { it.id == sid }?.title ?: "Chat"
                            sumTitle to app.agentRunner.chatEntries.value.toList()
                        } else {
                            val data = app.sessionStore.loadSession(sid)
                                ?: return JSONObject().put("ok", false).put("error", "session not found: $sid")
                            data.title to data.entries
                        }
                    }
                    val filtered = if (includeTools) {
                        allEntries
                    } else {
                        allEntries.filter { it.role.name != "TOOL" || (aroundId != null && it.id == aroundId) }
                    }
                    val slice = if (aroundId != null) {
                        val center = filtered.indexOfFirst { it.id == aroundId }
                        if (center >= 0) {
                            val start = (center - radius).coerceAtLeast(0)
                            val end = (center + radius).coerceAtMost(filtered.size - 1)
                            filtered.subList(start, end + 1)
                        } else {
                            filtered.takeLast(radius * 2 + 1)
                        }
                    } else {
                        filtered.takeLast(limit)
                    }
                    val arr = JSONArray()
                    for (e in slice) {
                        val truncated = e.text.length > maxChars
                        val clipped = if (truncated) e.text.take(maxChars) + "… [truncated]" else e.text
                        arr.put(JSONObject().apply {
                            put("id", e.id)
                            put("role", e.role.name)
                            putChatTime(e)
                            if (e.sender != null) put("sender", e.sender)
                            if (e.title != null) put("title", e.title)
                            put("text", clipped)
                            if (truncated) put("truncated", true)
                            put("has_image", !e.imageBase64Jpeg.isNullOrBlank())
                        })
                    }
                    JSONObject()
                        .put("ok", true)
                        .put("session_id", sid)
                        .put("title", title)
                        .put("total_entries", filtered.size)
                        .put("entries", arr)
                }

                "session_create" -> {
                    val title = args.optString("title", "").trim().ifEmpty { "New Chat" }
                    val switchTo = args.optBoolean("switch_to", false)
                    val created = jp.espresso3389.methings.agent.ChatSessionData(title = title)
                    app.sessionStore.saveSession(created)
                    val switched = switchTo && app.agentRunner.switchSession(created.id)
                    JSONObject().put("ok", true).put("session_id", created.id).put("title", created.title).put("switched", switched)
                }

                "session_rename" -> {
                    val sid = args.optString("session_id", "").trim()
                    val title = args.optString("title", "").trim()
                    if (sid.isEmpty() || title.isEmpty()) {
                        return JSONObject().put("ok", false).put("error", "session_id and title are required")
                    }
                    if (!app.agentRunner.renameSession(sid, title)) return JSONObject().put("ok", false).put("error", "session not found")
                    JSONObject().put("ok", true).put("session_id", sid).put("title", title)
                }

                "session_delete" -> {
                    val sid = args.optString("session_id", "").trim()
                    if (sid.isEmpty()) return JSONObject().put("ok", false).put("error", "session_id is required")
                    if (!app.agentRunner.deleteSession(sid)) return JSONObject().put("ok", false).put("error", "session_busy")
                    JSONObject().put("ok", true).put("session_id", sid).put("deleted", true)
                }

                "cli_status" -> {
                    val state = buildUiStateJson()
                    JSONObject().put("ok", true).put("cli", state.optJSONObject("termux") ?: JSONObject())
                }

                "cli_manage" -> {
                    val sub = args.optString("action", "").trim().lowercase()
                    val cliId = args.optString("cli", "").trim().lowercase()
                    val cli = jp.espresso3389.methings.service.CliHarness.entries.firstOrNull { it.id == cliId }
                    when (sub) {
                        "check_updates" -> {
                            app.termuxBootstrap.checkCliUpdatesIfDue(force = true)
                            JSONObject().put("ok", true).put("action", "check_updates").put("started", true)
                        }
                        "select" -> {
                            val targetCli = cli ?: app.termuxBootstrap.status.value.selectedCli
                            val model = if (args.has("model")) args.optString("model").trim() else null
                            if (!app.agentRunner.recordSessionAgentSelection(targetCli, model, null)) {
                                return JSONObject().put("ok", false).put("error", "session_busy")
                            }
                            JSONObject().put("ok", true).put("action", "select")
                                .put("selected_cli", app.termuxBootstrap.status.value.selectedCli.id)
                        }
                        "health" -> {
                            val targetCli = cli ?: app.termuxBootstrap.status.value.selectedCli
                            app.termuxBootstrap.healthCheckCli(targetCli)
                            JSONObject().put("ok", true).put("action", "health").put("cli", targetCli.id).put("started", true)
                        }
                        else -> JSONObject().put("ok", false).put("error", "Unknown cli_manage action '$sub'. Use check_updates, select, or health.")
                    }
                }

                "app_update_check" -> {
                    val baseUrl = app.settingsStore.settings.value.updateServerUrl.ifBlank { "https://methings.org" }
                    val res = runBlocking { app.appUpdater.checkForUpdate(baseUrl) }
                    res.fold(
                        onSuccess = { r ->
                            JSONObject()
                                .put("ok", true)
                                .put("has_update", r.hasUpdate)
                                .put("current_version", r.currentVersionName)
                                .put("latest_version", r.manifest.versionName)
                                .put("size_bytes", r.manifest.sizeBytes)
                                .put("notes", r.manifest.notes)
                        },
                        onFailure = { ex ->
                            JSONObject().put("ok", false).put("error", ex.message ?: "Update check failed")
                        }
                    )
                }

                "chat_send_file" -> {
                    val rawName = args.optString("filename", "").trim().replace(Regex("[^A-Za-z0-9._-]"), "_")
                    if (rawName.isBlank()) return JSONObject().put("ok", false).put("error", "filename is required")
                    val bytes = when {
                        args.has("content_base64") && !args.optString("content_base64").isBlank() ->
                            Base64.decode(args.optString("content_base64"), Base64.DEFAULT)
                        args.has("content_text") ->
                            args.optString("content_text").toByteArray(StandardCharsets.UTF_8)
                        else -> return JSONObject().put("ok", false).put("error", "Either content_text or content_base64 is required")
                    }
                    if (bytes.size > 8 * 1024 * 1024) {
                        return JSONObject().put("ok", false).put("error", "file too large (max 8 MB)")
                    }
                    val dir = sharedFiles.dir()
                    val id = java.util.UUID.randomUUID().toString().take(8)
                    val storedName = "${id}_$rawName"
                    val outFile = File(dir, storedName)
                    outFile.writeBytes(bytes)
                    val mime = args.optString("mime_type", "").trim().ifEmpty { guessMimeType(rawName) }
                    val caption = args.optString("caption", "").trim()
                    JSONObject().apply {
                        put("ok", true)
                        put("file_card", true)
                        put("filename", rawName)
                        put("url", "/files/$storedName")
                        put("size_bytes", bytes.size)
                        put("mime_type", mime)
                        put("caption", caption)
                    }
                }

                "show_settings_card" -> {
                    val validCards = setOf("appearance", "voice", "remote", "peers", "adb", "cli", "github", "aicore", "permissions", "ota", "storage")
                    val card = args.optString("card", "").trim().lowercase()
                    if (card !in validCards) {
                        return JSONObject().put("ok", false).put("error", "Unknown card '$card'. Valid: ${validCards.joinToString(",")}")
                    }
                    val reason = args.optString("reason", "").trim()
                    JSONObject().apply {
                        put("ok", true)
                        put("settings_card", true)
                        put("card", card)
                        put("reason", reason)
                    }
                }

                "github_issue_footer" -> {
                    val handle = app.peerMeshController.getLocalHandle()
                    val sid = args.optString("session_id", "").trim()
                        .ifEmpty { callerSessionIdLocal.get()?.trim().orEmpty() }
                        .ifEmpty { app.agentRunner.activeSessionId.value }
                    val appVer = BuildConfig.VERSION_NAME
                    val ghUser = app.termuxBootstrap.status.value.github.username.trim()
                    val signNotify = args.optBoolean("sign_notify", true)
                    val notifyToken = if (signNotify && ghUser.isNotEmpty()) {
                        app.remoteRelayController.requestSignedNotifyToken(
                            githubUser = ghUser,
                            handle = handle,
                            sessionId = sid,
                        ).orEmpty()
                    } else {
                        ""
                    }
                    val footer = GitHubIssueWatcher.buildIssueOriginFooter(
                        handle = handle,
                        sessionId = sid,
                        appVersion = appVer,
                        notifyToken = notifyToken,
                    )
                    JSONObject().apply {
                        put("ok", true)
                        put("footer", footer)
                        put("notify_token_signed", notifyToken.isNotEmpty())
                        put("handle", handle)
                        put("session_id", sid)
                        put("app_version", appVer)
                        put("github_user", ghUser)
                    }
                }

                "github_issue_track" -> {
                    val repo = args.optString("repo", "").trim()
                        .ifEmpty { app.termuxBootstrap.status.value.github.defaultRepo.ifBlank { "espresso3389/methings" } }
                    val number = args.optInt("number", 0)
                    val title = args.optString("title", "").trim()
                    val url = args.optString("url", "").trim()
                    val sid = args.optString("session_id", "").trim()
                        .ifEmpty { callerSessionIdLocal.get()?.trim().orEmpty() }
                        .ifEmpty { app.agentRunner.activeSessionId.value }
                    val newlyCreated = args.optBoolean("newly_created", true)
                    val item = app.githubIssueWatcher.trackIssue(
                        repoRaw = repo,
                        number = number,
                        title = title,
                        url = url,
                        sessionId = sid,
                        originHandle = app.peerMeshController.getLocalHandle(),
                        newlyCreated = newlyCreated,
                    )
                    if (item == null) {
                        JSONObject().put("ok", false).put("error", "Valid repo ('owner/repo') and positive issue number are required.")
                    } else {
                        JSONObject().apply {
                            put("ok", true)
                            put("tracked", item.toJson())
                            put("total_tracked", app.githubIssueWatcher.listTrackedIssues().size)
                        }
                    }
                }

                "github_issue_untrack" -> {
                    val repo = args.optString("repo", "").trim()
                        .ifEmpty { app.termuxBootstrap.status.value.github.defaultRepo.ifBlank { "espresso3389/methings" } }
                    val number = args.optInt("number", 0)
                    val removed = app.githubIssueWatcher.untrackIssue(repo, number)
                    JSONObject().put("ok", true).put("removed", removed)
                }

                "github_issue_list" -> {
                    JSONObject().apply {
                        put("ok", true)
                        put("issues", app.githubIssueWatcher.toPublicJsonArray())
                    }
                }

                "github_issue_check" -> {
                    val repo = args.optString("repo", "").trim()
                    val number = args.optInt("number", 0)
                    val notes = app.githubIssueWatcher.checkNow(repoFilter = repo, numberFilter = number)
                    val arr = JSONArray().apply { notes.forEach { put(it.toJson()) } }
                    JSONObject().apply {
                        put("ok", true)
                        put("count", notes.size)
                        put("notifications", arr)
                    }
                }

                "storage_health" -> {
                    val maxAge = args.optInt("max_age_days", 14).coerceIn(1, 365)
                    app.storageHealthManager.inspect(maxAgeDays = maxAge)
                }

                "storage_clean" -> {
                    val mode = args.optString("mode", "safe").trim().lowercase()
                    val cats = mutableListOf<String>()
                    val arr = args.optJSONArray("categories")
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val s = arr.optString(i, "").trim()
                            if (s.isNotEmpty()) cats.add(s)
                        }
                    }
                    val maxAge = args.optInt("max_age_days", 14).coerceIn(1, 365)
                    val runFstrim = args.optBoolean("run_fstrim", true)
                    app.storageHealthManager.clean(
                        mode = mode,
                        categories = cats,
                        maxAgeDays = maxAge,
                        runFstrim = runFstrim,
                    )
                }

                "ui_app_create" -> {
                    val rawId = args.optString("id", "").ifBlank { args.optString("title", "app") }
                    val safeId = sanitizeAppId(rawId)
                    val title = args.optString("title", safeId).trim().ifBlank { safeId }
                    val html = args.optString("html", "")
                    if (html.isBlank()) {
                        return JSONObject().put("ok", false).put("error", "html is required")
                    }
                    val dir = webAppsDir()
                    val htmlFile = File(dir, "$safeId.html")
                    val now = System.currentTimeMillis()
                    htmlFile.writeText(html, StandardCharsets.UTF_8)
                    val metaObj = JSONObject().apply {
                        put("id", safeId)
                        put("title", title)
                        put("updated_at_ms", now)
                        put("size_bytes", htmlFile.length())
                    }
                    File(dir, "$safeId.meta.json").writeText(metaObj.toString(), StandardCharsets.UTF_8)
                    val show = args.optBoolean("show", true)
                    val fullscreen = args.optBoolean("fullscreen", true)
                    if (show) {
                        val prev = activeWebApp
                        val host = if (prev != null && prev.optString("id") == safeId) {
                            sanitizeAppHost(prev.optString("host", "phone"))
                        } else {
                            sanitizeAppHost(args.optString("host", "phone"))
                        }
                        setActiveWebApp(
                            JSONObject().apply {
                                put("id", safeId)
                                put("title", title)
                                put("url", "/apps/$safeId")
                                put("fullscreen", fullscreen)
                                put("host", host)
                                put("updated_at_ms", now)
                                put("show_seq", now)
                            }
                        )
                    }
                    JSONObject().apply {
                        put("ok", true)
                        put("app_card", true)
                        put("id", safeId)
                        put("title", title)
                        put("url", "/apps/$safeId")
                        put("shown", show)
                        put("fullscreen", fullscreen)
                        put("size_bytes", htmlFile.length())
                    }
                }

                "ui_app_show" -> {
                    val safeId = sanitizeAppId(args.optString("id", ""))
                    val fullscreen = args.optBoolean("fullscreen", true)
                    val prev = activeWebApp
                    val host = if (args.has("host")) {
                        sanitizeAppHost(args.optString("host", "phone"))
                    } else if (prev != null && prev.optString("id") == safeId) {
                        sanitizeAppHost(prev.optString("host", "phone"))
                    } else {
                        "phone"
                    }
                    val androidRes = launchOrInstallAndroidApp(safeId)
                    if (androidRes != null) {
                        return androidRes.second
                    }
                    val active = activateAppForDisplay(safeId, host, fullscreen)
                        ?: return JSONObject().put("ok", false).put("error", "Web app not found: $safeId")
                    JSONObject().apply {
                        put("ok", true)
                        put("app_card", true)
                        put("id", safeId)
                        put("title", active.optString("title", safeId))
                        put("url", "/apps/$safeId")
                        if (active.optInt("port", 0) > 0) {
                            put("port", active.optInt("port"))
                            put("api_base", "/proxy/${active.optInt("port")}")
                        }
                        put("packaged", active.optBoolean("packaged", false))
                        put("shown", true)
                        put("fullscreen", fullscreen)
                    }
                }

                "ui_app_hide" -> {
                    setActiveWebApp(null)
                    JSONObject().put("ok", true).put("hidden", true)
                }

                "ui_app_list", "app_pkg_list" -> listWebAppsJson()

                "ui_app_delete" -> {
                    val safeId = sanitizeAppId(args.optString("id", ""))
                    val (_, pkgDelBody) = app.termuxBootstrap.avfTermRequest("POST", "/apps/delete", JSONObject().put("id", safeId).toString())
                    val pkgDeleted = runCatching { JSONObject(pkgDelBody).optBoolean("ok", false) }.getOrDefault(false)
                    val dir = webAppsDir()
                    val deleted = File(dir, "$safeId.html").delete() || pkgDeleted
                    File(dir, "$safeId.meta.json").delete()
                    if (activeWebApp?.optString("id") == safeId) setActiveWebApp(null)
                    JSONObject().put("ok", deleted).put("id", safeId)
                }

                "app_pkg_save" -> {
                    val safeId = sanitizeAppId(args.optString("id", ""))
                    val saveReq = JSONObject(args.toString()).apply { put("id", safeId) }
                    val (code, resBody) = app.termuxBootstrap.avfTermRequest("POST", "/apps/save", saveReq.toString())
                    val resObj = runCatching { JSONObject(resBody) }.getOrNull()
                        ?: return JSONObject().put("ok", false).put("error", "runner_unavailable (HTTP $code)")
                    if (code !in 200..299 || !resObj.optBoolean("ok", false)) {
                        return resObj
                    }
                    val manifest = resObj.optJSONObject("manifest") ?: JSONObject()
                    val pkgKind = manifest.optString("kind", args.optString("kind", "web")).trim().lowercase()
                        .let { if (it == "android") "android" else "web" }
                    val emitCard = args.optBoolean("emit_card", true)
                    val title = manifest.optString("title", safeId)
                    val version = manifest.optString("version", "1.0.0")
                    if (pkgKind == "android") {
                        val androidObj = manifest.optJSONObject("android") ?: resObj.optJSONObject("android")
                        val pkgName = resObj.optString("package_name", "")
                            .ifBlank { androidObj?.optString("package_name", "").orEmpty() }
                            .trim()
                        val hasApk = resObj.optBoolean("has_apk", false)
                        val apkFilename = resObj.optString("apk_filename", "")
                        val entrySource = resObj.optString("entry_source", "")
                            .ifBlank { androidObj?.optString("entry_source", "").orEmpty() }
                            .trim()
                        val installed = isAndroidPackageInstalled(pkgName)
                        return JSONObject().apply {
                            put("ok", true)
                            put("app_card", emitCard)
                            put("packaged", true)
                            put("kind", "android")
                            put("id", safeId)
                            put("title", title)
                            put("version", version)
                            put("dir", resObj.optString("dir", "~/apps/$safeId"))
                            if (androidObj != null) put("android", androidObj)
                            put("package_name", pkgName)
                            put("has_apk", hasApk)
                            put("apk_filename", apkFilename)
                            put("entry_source", entrySource)
                            put("installed", installed)
                            put("manifest", manifest)
                        }
                    }
                    val hasBackend = manifest.optJSONObject("backend") != null
                    var backendRunning = false
                    var startLog = ""
                    val wantStart = args.optBoolean("start", hasBackend)
                    if (hasBackend && wantStart) {
                        val (_, sBody) = app.termuxBootstrap.avfTermRequest("POST", "/apps/start", JSONObject().put("id", safeId).toString())
                        val sj = runCatching { JSONObject(sBody) }.getOrNull()
                        backendRunning = sj?.optBoolean("running", false) == true
                        startLog = sj?.optString("log_tail", "").orEmpty()
                    }
                    val port = manifest.optJSONObject("backend")?.optInt("port", 0) ?: 0
                    val wantShow = args.optBoolean("show", true)
                    val fullscreen = args.optBoolean("fullscreen", true)
                    if (wantShow) {
                        val prev = activeWebApp
                        val host = if (prev != null && prev.optString("id") == safeId) {
                            sanitizeAppHost(prev.optString("host", "phone"))
                        } else {
                            sanitizeAppHost(args.optString("host", "phone"))
                        }
                        activateAppForDisplay(safeId, host, fullscreen, autoStart = false)
                    }
                    JSONObject().apply {
                        put("ok", true)
                        put("app_card", emitCard)
                        put("packaged", true)
                        put("kind", "web")
                        put("id", safeId)
                        put("title", title)
                        put("version", version)
                        put("dir", resObj.optString("dir", "~/apps/$safeId"))
                        put("url", "/apps/$safeId")
                        if (port > 0) {
                            put("port", port)
                            put("api_base", "/proxy/$port")
                        }
                        put("has_backend", hasBackend)
                        put("backend_running", backendRunning)
                        if (startLog.isNotEmpty() && !backendRunning) put("log_tail", startLog)
                        put("manifest", manifest)
                        put("shown", wantShow)
                        put("fullscreen", fullscreen)
                    }
                }

                "app_pkg_control" -> {
                    val safeId = sanitizeAppId(args.optString("id", ""))
                    val ctrl = args.optString("action", "").trim().lowercase()
                    when (ctrl) {
                        "start" -> {
                            val (_, rb) = app.termuxBootstrap.avfTermRequest("POST", "/apps/start", JSONObject().put("id", safeId).toString())
                            runCatching { JSONObject(rb) }.getOrDefault(JSONObject().put("ok", false).put("error", rb))
                        }
                        "stop" -> {
                            val (_, rb) = app.termuxBootstrap.avfTermRequest("POST", "/apps/stop", JSONObject().put("id", safeId).toString())
                            runCatching { JSONObject(rb) }.getOrDefault(JSONObject().put("ok", false).put("error", rb))
                        }
                        "logs" -> {
                            val lines = args.optInt("lines", 80).coerceIn(10, 400)
                            val (_, rb) = app.termuxBootstrap.avfTermRequest("GET", "/apps/logs?id=$safeId&lines=$lines", null)
                            runCatching { JSONObject(rb) }.getOrDefault(JSONObject().put("ok", false).put("error", rb))
                        }
                        "delete" -> {
                            val (_, rb) = app.termuxBootstrap.avfTermRequest("POST", "/apps/delete", JSONObject().put("id", safeId).toString())
                            File(webAppsDir(), "$safeId.html").delete()
                            File(webAppsDir(), "$safeId.meta.json").delete()
                            if (activeWebApp?.optString("id") == safeId) setActiveWebApp(null)
                            runCatching { JSONObject(rb) }.getOrDefault(JSONObject().put("ok", true).put("id", safeId))
                        }
                        else -> JSONObject().put("ok", false).put("error", "Unknown app_pkg_control action: $ctrl")
                    }
                }

                else -> JSONObject().put("ok", false).put("error", "Unknown app action: $action")
            }
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", e.message ?: e.javaClass.simpleName)
        }
    }

    private fun readWebAppMeta(safeId: String, htmlFile: File): JSONObject {
        val mf = File(webAppsDir(), "$safeId.meta.json")
        return runCatching { if (mf.exists()) JSONObject(mf.readText()) else JSONObject() }
            .getOrDefault(JSONObject())
            .apply {
                if (!has("id")) put("id", safeId)
                if (!has("title")) put("title", safeId)
                if (!has("updated_at_ms")) put("updated_at_ms", htmlFile.lastModified())
                put("size_bytes", htmlFile.length())
                put("url", "/apps/$safeId")
            }
    }

    private fun fetchPackagedAppUi(safeId: String): Pair<ByteArray, JSONObject>? {
        val enc = java.net.URLEncoder.encode(safeId, "UTF-8")
        val (code, body) = app.termuxBootstrap.avfTermRequest("GET", "/apps/ui?id=$enc", null)
        if (code != 200) return null
        return runCatching {
            val j = JSONObject(body)
            val b64 = j.optString("html_b64", "")
            if (!j.optBoolean("ok", false) || b64.isEmpty()) return null
            Base64.decode(b64, Base64.DEFAULT) to j
        }.getOrNull()
    }

    private fun isAndroidPackageInstalled(packageName: String): Boolean {
        val pkg = packageName.trim()
        if (pkg.isEmpty()) return false
        return try {
            @Suppress("DEPRECATION")
            app.packageManager.getPackageInfo(pkg, 0)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun findAppPackageMeta(safeId: String): JSONObject? {
        if (safeId.isBlank()) return null
        val (code, body) = app.termuxBootstrap.avfTermRequest("GET", "/apps/list", null)
        if (code != 200) return null
        val arr = runCatching { JSONObject(body).optJSONArray("apps") }.getOrNull() ?: return null
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("id") == safeId) return o
        }
        return null
    }

    private fun launchOrInstallAndroidApp(safeId: String): Pair<Int, JSONObject>? {
        val meta = findAppPackageMeta(safeId) ?: return null
        val kind = meta.optString("kind", "web").trim().lowercase()
        if (kind != "android") return null
        val title = meta.optString("title", safeId)
        val androidObj = meta.optJSONObject("android")
        val pkgName = meta.optString("package_name", "")
            .ifBlank { androidObj?.optString("package_name", "").orEmpty() }
            .trim()
        val hasApk = meta.optBoolean("has_apk", false)

        // 1. Already installed on this device -> launch directly
        if (pkgName.isNotEmpty() && isAndroidPackageInstalled(pkgName)) {
            val launchIntent = runCatching { app.packageManager.getLaunchIntentForPackage(pkgName) }.getOrNull()
            if (launchIntent != null) {
                launchIntent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                runCatching { app.startActivity(launchIntent) }
                return 200 to JSONObject()
                    .put("ok", true)
                    .put("kind", "android")
                    .put("launched_android", true)
                    .put("id", safeId)
                    .put("title", title)
                    .put("package_name", pkgName)
            }
        }

        // 2. Not installed yet, but built APK is present -> fetch and install via Wireless ADB or PackageInstaller UI
        if (hasApk) {
            val enc = java.net.URLEncoder.encode(safeId, "UTF-8")
            val (aCode, aBody) = app.termuxBootstrap.avfTermRequest("GET", "/apps/export_apk?id=$enc", null)
            val aj = runCatching { JSONObject(aBody) }.getOrNull()
            val apkB64 = aj?.optString("apk_b64", "").orEmpty()
            if (aCode != 200 || aj == null || !aj.optBoolean("ok", false) || apkB64.isEmpty()) {
                return 500 to JSONObject()
                    .put("ok", false)
                    .put("kind", "android")
                    .put("id", safeId)
                    .put("error", aj?.optString("error", "apk_fetch_failed") ?: "apk_fetch_failed")
            }
            val apkBytes = runCatching { Base64.decode(apkB64, Base64.DEFAULT) }.getOrNull()
                ?: return 500 to JSONObject().put("ok", false).put("error", "invalid_apk_base64")
            val updatesDir = File(app.cacheDir, "updates").apply { mkdirs() }
            val apkFile = File(updatesDir, "$safeId.apk")
            try {
                apkFile.writeBytes(apkBytes)
                @Suppress("DEPRECATION")
                val pkgInfo = runCatching { app.packageManager.getPackageArchiveInfo(apkFile.absolutePath, 0) }.getOrNull()
                val resolvedPkg = pkgName.ifBlank { pkgInfo?.packageName.orEmpty() }
                if (app.toolRegistry.localAdbController.isReady()) {
                    val r = runBlocking {
                        app.toolRegistry.localAdbController.installExternalApk(
                            apkFile = apkFile,
                            grantPermissions = true,
                            launchPackage = resolvedPkg,
                        )
                    }
                    if (r.isSuccess) {
                        apkFile.delete()
                        return 200 to JSONObject()
                            .put("ok", true)
                            .put("kind", "android")
                            .put("installing_android", true)
                            .put("launched_android", resolvedPkg.isNotEmpty())
                            .put("method", "local_adb")
                            .put("id", safeId)
                            .put("title", title)
                            .put("package_name", resolvedPkg)
                    }
                }
                if (app.appUpdater.canInstallPackages()) {
                    app.appUpdater.setLastDownloadedApk(apkFile)
                    runCatching { app.startActivity(app.appUpdater.createInstallIntent(apkFile)) }
                    return 200 to JSONObject()
                        .put("ok", true)
                        .put("kind", "android")
                        .put("installing_android", true)
                        .put("method", "android_installer_ui")
                        .put("id", safeId)
                        .put("title", title)
                        .put("package_name", resolvedPkg)
                }
                apkFile.delete()
                return 503 to JSONObject()
                    .put("ok", false)
                    .put("kind", "android")
                    .put("id", safeId)
                    .put("package_name", resolvedPkg)
                    .put("error", "installer_unavailable")
                    .put("message", "Wireless ADB is not connected and Install Unknown Apps permission is not granted.")
            } catch (e: Exception) {
                apkFile.delete()
                return 500 to JSONObject()
                    .put("ok", false)
                    .put("kind", "android")
                    .put("id", safeId)
                    .put("error", e.message ?: "install_apk_failed")
            }
        }

        // 3. Source-only Android package -> let UI offer 1-tap "Ask agent to build & install"
        return 200 to JSONObject()
            .put("ok", true)
            .put("kind", "android")
            .put("needs_build", true)
            .put("id", safeId)
            .put("title", title)
            .put("package_name", pkgName)
            .put("dir", "~/apps/$safeId")
    }

    private fun activateAppForDisplay(safeId: String, host: String, fullscreen: Boolean, autoStart: Boolean = true): JSONObject? {
        val pkgUi = fetchPackagedAppUi(safeId)
        val now = System.currentTimeMillis()
        if (pkgUi != null) {
            val info = pkgUi.second
            val manifest = info.optJSONObject("manifest") ?: JSONObject()
            var port = info.optInt("port", 0)
            var running = info.optBoolean("running", false)
            val hasBackend = manifest.optJSONObject("backend") != null
            if (autoStart && hasBackend && !running) {
                val (_, sb) = app.termuxBootstrap.avfTermRequest("POST", "/apps/start", JSONObject().put("id", safeId).toString())
                val sj = runCatching { JSONObject(sb) }.getOrNull()
                if (sj != null) {
                    if (sj.optInt("port", 0) > 0) port = sj.optInt("port")
                    running = sj.optBoolean("running", running)
                }
            }
            val active = JSONObject().apply {
                put("id", safeId)
                put("title", manifest.optString("title", safeId))
                put("url", "/apps/$safeId")
                put("fullscreen", fullscreen)
                put("host", host)
                put("packaged", true)
                if (port > 0) {
                    put("port", port)
                    put("api_base", "/proxy/$port")
                }
                put("backend_running", running)
                put("updated_at_ms", manifest.optLong("updated_at_ms", now))
                put("show_seq", now)
            }
            setActiveWebApp(active)
            return active
        }
        val f = File(webAppsDir(), "$safeId.html")
        if (!f.exists() || !f.isFile) return null
        val meta = readWebAppMeta(safeId, f)
        val active = JSONObject().apply {
            put("id", safeId)
            put("title", meta.optString("title", safeId))
            put("url", "/apps/$safeId")
            put("fullscreen", fullscreen)
            put("host", host)
            put("packaged", false)
            put("updated_at_ms", meta.optLong("updated_at_ms", f.lastModified()))
            put("show_seq", now)
        }
        setActiveWebApp(active)
        return active
    }

    // Waking Linux can turn the screen on, so listings across devices pass wake = false.
    private fun listWebAppsJson(wake: Boolean = true): JSONObject {
        val arr = JSONArray()
        val seenIds = HashSet<String>()
        // 1. Managed App Packages (~/apps/*/methings.app.json)
        val (pkgCode, pkgBody) = app.termuxBootstrap.avfTermRequest("GET", "/apps/list", null, wake = wake)
        if (pkgCode == 200) {
            runCatching {
                val pj = JSONObject(pkgBody)
                val pArr = pj.optJSONArray("apps") ?: JSONArray()
                for (i in 0 until pArr.length()) {
                    val o = pArr.optJSONObject(i) ?: continue
                    val id = o.optString("id", "")
                    if (id.isBlank()) continue
                    seenIds.add(id)
                    val kind = o.optString("kind", "web").trim().lowercase()
                        .let { if (it == "android") "android" else "web" }
                    o.put("kind", kind)
                    if (kind == "android") {
                        val pkgName = o.optString("package_name", "")
                            .ifBlank { o.optJSONObject("android")?.optString("package_name", "").orEmpty() }
                            .trim()
                        o.put("package_name", pkgName)
                        o.put("installed", isAndroidPackageInstalled(pkgName))
                    } else {
                        o.put("url", "/apps/$id")
                        val p = o.optInt("port", 0)
                        if (p > 0) o.put("api_base", "/proxy/$p")
                    }
                    arr.put(o)
                }
            }
        }
        // 2. Standalone legacy HTML apps (files/web_apps/*.html)
        val dir = webAppsDir()
        dir.listFiles { f -> f.isFile && f.name.endsWith(".html") }
            ?.sortedByDescending { it.lastModified() }
            ?.forEach { f ->
                val id = f.name.removeSuffix(".html")
                if (seenIds.add(id)) {
                    arr.put(readWebAppMeta(id, f).put("packaged", false).put("kind", "web"))
                }
            }
        return JSONObject()
            .put("ok", true)
            .put("count", arr.length())
            .put("packages_ok", pkgCode == 200)
            .put("active_app", activeWebApp ?: JSONObject.NULL)
            .put("apps", arr)
    }

    private fun renderQrSvg(content: String): String {
        val hints = mapOf(EncodeHintType.MARGIN to 2)
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, 0, 0, hints)
        val w = matrix.width
        val h = matrix.height
        val sb = StringBuilder()
        sb.append("<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 $w $h\" shape-rendering=\"crispEdges\">")
        sb.append("<rect width=\"$w\" height=\"$h\" fill=\"#ffffff\"/>")
        sb.append("<path fill=\"#0b0d14\" d=\"")
        for (y in 0 until h) {
            for (x in 0 until w) {
                if (matrix.get(x, y)) {
                    sb.append("M${x},${y}h1v1h-1z")
                }
            }
        }
        sb.append("\"/></svg>")
        return sb.toString()
    }

    private fun buildAgentInfoJson(): JSONObject {
        val t = app.termuxBootstrap.status.value
        val pm = app.getSystemService(Context.POWER_SERVICE) as PowerManager
        val perms = JSONObject().apply {
            put("accessibility", AgentAccessibilityService.instance.value != null)
            put("notifications", AgentNotificationListener.instance.value != null)
            put("battery", pm.isIgnoringBatteryOptimizations(app.packageName))
            put(
                "post_notifications",
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    ContextCompat.checkSelfPermission(app, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
                } else true
            )
            put("camera", ContextCompat.checkSelfPermission(app, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
            put("microphone", app.toolRegistry.audioRecorderController.hasPermission())
            put("bluetooth", app.toolRegistry.bleController.hasPermissions())
            put("media_images", app.toolRegistry.mediaClipboardController.hasMediaImagesPermission())
            put("location", ContextCompat.checkSelfPermission(app, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED)
            put("overlay", Settings.canDrawOverlays(app))
        }
        val linux = JSONObject().apply {
            put("backend", t.backend.id)
            put("linux_ready", t.linuxReady)
            put("selected_cli", t.selectedCli.id)
            put("authenticated_clis", JSONArray(t.authenticatedClis.map { it.id }))
        }
        val endpoints = JSONObject().apply {
            put("GET /agent/info", "This self-describing device & API overview")
            put("GET /status", "Current device, agent, and USB status")
            put("GET /tools", "Full list of native device tools with JSON parameter schemas")
            put("POST /tool", "Invoke a native tool: {\"name\": \"<tool_name>\", \"arguments\": {...}}")
            put("GET /entries?last=50", "Recent chat timeline entries for the active session")
            put("POST /chat", "Send a prompt to the on-device agent: {\"prompt\": \"...\", \"wait\": true}")
            put("GET /sessions", "List chat sessions")
            put("POST /mcp", "MCP JSON-RPC 2.0 endpoint (initialize, tools/list, tools/call)")
        }
        val toolNames = JSONArray()
        for (spec in app.toolRegistry.specs) {
            toolNames.put(spec.name)
        }
        return JSONObject().apply {
            put("product", "me.things")
            put("summary", "Android agentic device environment. Call GET /tools for full parameter schemas and POST /tool to invoke device capabilities.")
            put("device_name", getDeviceName())
            put("app_version", BuildConfig.VERSION_NAME)
            put("app_version_code", BuildConfig.VERSION_CODE)
            put("android_sdk", Build.VERSION.SDK_INT)
            put("status", buildStatusJson())
            put("linux", linux)
            put("permissions", perms)
            put("endpoints", endpoints)
            put("tools_count", toolNames.length())
            put("tool_names", toolNames)
        }
    }

    private fun buildEntriesJson(lastN: Int): JSONObject {
        val (sessionId, entries) = synchronized(app.agentRunner) {
            app.agentRunner.activeSessionId.value to app.agentRunner.chatEntries.value.takeLast(lastN.coerceIn(1, 200))
        }
        val arr = JSONArray()
        for (e in entries) {
            arr.put(JSONObject().apply {
                put("id", e.id)
                put("role", e.role.name)
                putChatTime(e)
                if (e.sender != null) put("sender", e.sender)
                if (e.title != null) put("title", e.title)
                put("text", e.text)
                put("has_image", e.imageBase64Jpeg != null)
                if (e.imageBase64Jpeg != null) put("image_url", "/entry/image?id=${e.id}")
                if (e.slamX != null) put("slam_x", e.slamX)
                if (e.slamY != null) put("slam_y", e.slamY)
                if (e.slamYawDeg != null) put("slam_yaw", e.slamYawDeg)
                if (e.slamKeyframeId != null) put("slam_keyframe_id", e.slamKeyframeId)
            })
        }
        return JSONObject().put("session_id", sessionId).put("count", arr.length()).put("entries", arr)
    }

    /**
     * Response of the calls that open another chat. With `entries_last` in the request it also carries what is
     * needed to draw that chat, which saves the client two more round trips over the relay.
     */
    private fun openedSessionJson(body: String): JSONObject {
        val lastN = runCatching { JSONObject(body).optInt("entries_last", 0) }.getOrDefault(0)
        val runner = app.agentRunner
        return synchronized(runner) {
            val out = if (lastN > 0) buildEntriesJson(lastN) else JSONObject().put("session_id", runner.activeSessionId.value)
            out.put("ok", true)
            if (lastN > 0) {
                out.put("title", runner.activeSessionTitle.value)
                    .put("running", runner.isRunning.value)
                    .put("entries_rev", entriesRev())
                val agent = app.termuxBootstrap.status.value
                out.put("selected_cli", agent.selectedCli.id)
                    .put("selected_model", agent.selectedModels[agent.selectedCli].orEmpty())
            }
            out
        }
    }

    private fun entriesRev(): String {
        val entries = app.agentRunner.chatEntries.value
        val last = entries.lastOrNull()
        return "${app.agentRunner.activeSessionId.value}:${entries.size}:${last?.id ?: ""}:${last?.text?.length ?: 0}:${last?.durationMs ?: 0}"
    }

    private fun buildStatusJson(): JSONObject {
        val settings = app.settingsStore.settings.value
        return JSONObject().apply {
            val runningIds = app.agentRunner.getRunningSessionIds()
            val runningMap = app.agentRunner.getRunningSessionsInfo()
            put("running", app.agentRunner.isRunning.value)
            put("any_running", app.agentRunner.anyRunning.value)
            put("running_session_ids", JSONArray(runningIds))
            put("running_sessions", JSONObject().apply {
                for ((sid, info) in runningMap) put(sid, info)
            })
            put("max_concurrent_sessions", app.agentRunner.maxConcurrentSessions)
            put("voice_chat_active", app.toolRegistry.voice.chatActive)
            put("voice_chat_state", app.toolRegistry.voice.activeState)
            put("voice_chat_partial", app.toolRegistry.voice.activePartial)
            put("voice_chat_mode", app.toolRegistry.voice.activeMode)
            app.toolRegistry.voice.requestJson()?.let { put("voice_request", it) }
            put("status_text", app.agentRunner.statusText.value)
            put("active_session_id", app.agentRunner.activeSessionId.value)
            put("active_session_title", app.agentRunner.activeSessionTitle.value)
            val curEntries = app.agentRunner.chatEntries.value
            put("entries_count", curEntries.size)
            put(
                "entries_rev",
                entriesRev()
            )
            put("provider", settings.provider.id)
            put("model", settings.model)
            put("autonomous_mode", settings.autonomousMode)
            put("usb_open", app.usbSerial.isOpen)
            put("usb_devices", app.usbSerial.listDevices().size)
            val ecm = app.toolRegistry.usbEcmBridge.snapshotState()
            put("usb_ecm", JSONObject().apply {
                put("running", ecm.running)
                put("phase", ecm.phase)
                put("product_name", ecm.productName)
                put("local_ip", ecm.localIp)
                put("gateway_ip", ecm.gatewayIp)
                put("subnet_route", ecm.subnetRoute)
                put("via_dhcp", ecm.viaDhcp)
                put("rx_packets", ecm.rxPackets)
                put("tx_packets", ecm.txPackets)
                put("last_error", ecm.lastError)
            })
            put("memories_count", app.memoryStore.items.value.size)
            put("device_name", getDeviceName())
        }
    }

    private data class ExportPayload(
        val filename: String,
        val mime: String,
        val bytes: ByteArray,
        val isBundle: Boolean = false,
        val summary: String = "",
    )

    private fun writeZipText(zos: ZipOutputStream, entryName: String, text: String) {
        zos.putNextEntry(ZipEntry(entryName))
        zos.write(text.toByteArray(StandardCharsets.UTF_8))
        zos.closeEntry()
    }

    private fun writeZipBytes(zos: ZipOutputStream, entryName: String, bytes: ByteArray) {
        zos.putNextEntry(ZipEntry(entryName))
        zos.write(bytes)
        zos.closeEntry()
    }

    private fun collectLinuxPathIntoZip(
        zos: ZipOutputStream,
        rawPath: String,
        zipRoot: String,
        limits: IntArray, // [filesRemaining, bytesRemaining]
        depth: Int = 0,
    ): Int {
        if (depth > 6 || limits[0] <= 0 || limits[1] <= 0) return 0
        val skipDirs = setOf(".git", "node_modules", "__pycache__", ".venv", "venv", "build", "dist", ".gradle", "target", ".cache")
        val enc = java.net.URLEncoder.encode(rawPath, "UTF-8")
        // First try reading as a file
        val (rCode, rBody) = app.termuxBootstrap.avfTermRequest("GET", "/fs/read?binary=1&path=$enc", null)
        if (rCode == 200) {
            val j = runCatching { JSONObject(rBody) }.getOrNull()
            val b64 = j?.optString("data_b64", "").orEmpty()
            if (j != null && j.optBoolean("ok", true) && b64.isNotEmpty()) {
                val bytes = runCatching { Base64.decode(b64, Base64.DEFAULT) }.getOrNull() ?: return 0
                if (bytes.size > 4 * 1024 * 1024 || bytes.size > limits[1]) return 0
                val baseName = rawPath.trimEnd('/').substringAfterLast('/').ifBlank { "file" }
                val entryName = if (zipRoot.isBlank()) baseName else "${zipRoot.trimEnd('/')}/$baseName"
                writeZipBytes(zos, entryName, bytes)
                limits[0] -= 1
                limits[1] -= bytes.size
                return 1
            }
        }
        // Otherwise treat as directory
        val (lCode, lBody) = app.termuxBootstrap.avfTermRequest("GET", "/fs/list?path=$enc", null)
        if (lCode != 200) return 0
        val parsed = runCatching { JSONObject(lBody) }.getOrNull() ?: return 0
        val entries = parsed.optJSONArray("entries") ?: return 0
        val resolvedDir = parsed.optString("path", rawPath).trimEnd('/')
        val dirBase = resolvedDir.substringAfterLast('/').ifBlank { "dir" }
        val nextPrefix = if (zipRoot.isBlank()) dirBase else "${zipRoot.trimEnd('/')}/$dirBase"
        var added = 0
        for (i in 0 until entries.length()) {
            if (limits[0] <= 0 || limits[1] <= 0) break
            val e = entries.optJSONObject(i) ?: continue
            val nm = e.optString("name", "")
            if (nm.isBlank() || nm == "." || nm == "..") continue
            val isDir = e.optBoolean("is_dir", false)
            val childPath = e.optString("path", "$resolvedDir/$nm")
            if (isDir) {
                if (nm in skipDirs) continue
                added += collectLinuxPathIntoZip(zos, childPath, nextPrefix, limits, depth + 1)
            } else {
                val sz = e.optLong("size", 0L)
                if (sz > 4 * 1024 * 1024L || sz > limits[1]) continue
                val cEnc = java.net.URLEncoder.encode(childPath, "UTF-8")
                val (fc, fb) = app.termuxBootstrap.avfTermRequest("GET", "/fs/read?binary=1&path=$cEnc", null)
                if (fc != 200) continue
                val fj = runCatching { JSONObject(fb) }.getOrNull() ?: continue
                val b64 = fj.optString("data_b64", "")
                val bytes = runCatching { Base64.decode(b64, Base64.DEFAULT) }.getOrNull() ?: continue
                if (bytes.size > limits[1]) continue
                writeZipBytes(zos, "$nextPrefix/$nm", bytes)
                limits[0] -= 1
                limits[1] -= bytes.size
                added++
            }
        }
        return added
    }

    private fun buildLocalCreationExport(
        kind: String,
        id: String,
        name: String,
        path: String,
        forceBundle: Boolean,
        includeLinux: Boolean = true,
        format: String = "",
        includeApk: Boolean = false,
    ): Result<ExportPayload> = runCatching {
        val devHandle = app.peerMeshController.getLocalHandle()
        val devName = app.peerMeshController.getLocalDisplayName()
        when (kind.lowercase()) {
            "app" -> {
                val safeId = sanitizeAppId(id)
                val enc = java.net.URLEncoder.encode(safeId, "UTF-8")
                // 0. Native Android APK export when format=apk
                if (format.equals("apk", ignoreCase = true)) {
                    val (aCode, aBody) = app.termuxBootstrap.avfTermRequest("GET", "/apps/export_apk?id=$enc", null)
                    val aj = runCatching { JSONObject(aBody) }.getOrNull()
                    val aB64 = aj?.optString("apk_b64", "").orEmpty()
                    if (aCode != 200 || aj == null || !aj.optBoolean("ok", false) || aB64.isEmpty()) {
                        throw IllegalArgumentException(aj?.optString("error", "apk_not_found") ?: "apk_not_found")
                    }
                    val aBytes = Base64.decode(aB64, Base64.DEFAULT)
                    val outFn = "$safeId.apk"
                    return@runCatching ExportPayload(
                        filename = outFn,
                        mime = "application/vnd.android.package-archive",
                        bytes = aBytes,
                        isBundle = false,
                        summary = "Android APK '$safeId' ($outFn)",
                    )
                }
                // 1. Managed App Package (~/apps/<id>/methings.app.json) -> clean secret-free .mtapp.zip
                val zQuery = if (includeApk) "/apps/export_zip?id=$enc&include_apk=1" else "/apps/export_zip?id=$enc"
                val (zCode, zBody) = app.termuxBootstrap.avfTermRequest("GET", zQuery, null)
                if (zCode == 200) {
                    val zj = runCatching { JSONObject(zBody) }.getOrNull()
                    val zB64 = zj?.optString("zip_b64", "").orEmpty()
                    if (zj != null && zj.optBoolean("ok", false) && zB64.isNotEmpty()) {
                        val zBytes = Base64.decode(zB64, Base64.DEFAULT)
                        val fn = zj.optString("filename", "$safeId.mtapp.zip")
                        val fc = zj.optInt("file_count", 0)
                        return@runCatching ExportPayload(
                            filename = fn,
                            mime = "application/zip",
                            bytes = zBytes,
                            isBundle = true,
                            summary = "App Package '$safeId' ($fn, $fc files)",
                        )
                    }
                }
                // 2. Standalone HTML App (files/web_apps/<id>.html)
                val f = File(webAppsDir(), "$safeId.html")
                if (!f.exists() || !f.isFile) throw IllegalArgumentException("HTML app not found: $safeId")
                val meta = readWebAppMeta(safeId, f)
                val htmlBytes = f.readBytes()
                ExportPayload(
                    filename = "$safeId.html",
                    mime = "text/html; charset=utf-8",
                    bytes = htmlBytes,
                    isBundle = false,
                    summary = "HTML App '${meta.optString("title", safeId)}' ($safeId.html)",
                )
            }

            "js" -> {
                val safeName = name.trim().removeSuffix(".js")
                if (!safeName.matches(Regex("^[A-Za-z0-9_.-]{1,48}$")) || safeName.contains("..")) {
                    throw IllegalArgumentException("Invalid JS module name: $safeName")
                }
                val f = File(File(app.filesDir, "js_lib"), "$safeName.js")
                if (!f.exists() || !f.isFile) throw IllegalArgumentException("JS module not found: $safeName")
                ExportPayload(
                    filename = "$safeName.js",
                    mime = "application/javascript; charset=utf-8",
                    bytes = f.readBytes(),
                    isBundle = false,
                    summary = "QuickJS module '$safeName.js'",
                )
            }

            "trigger" -> {
                val listObj = app.triggerEngine.listJson()
                val arr = listObj.optJSONArray("triggers") ?: JSONArray()
                var found: JSONObject? = null
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    if (o.optString("id") == id) {
                        found = o
                        break
                    }
                }
                val rule = found ?: throw IllegalArgumentException("Trigger not found: $id")
                val safeId = id.replace(Regex("[^A-Za-z0-9_.-]"), "_").ifBlank { "trigger" }
                ExportPayload(
                    filename = "$safeId.trigger.json",
                    mime = "application/json; charset=utf-8",
                    bytes = rule.toString(2).toByteArray(StandardCharsets.UTF_8),
                    isBundle = false,
                    summary = "Event Trigger '${rule.optString("name", safeId)}' (${rule.optString("event")})",
                )
            }

            "linux" -> {
                val cleanPath = path.trim()
                if (cleanPath.isEmpty() || cleanPath.contains("..")) throw IllegalArgumentException("Invalid Linux path")
                val enc = java.net.URLEncoder.encode(cleanPath, "UTF-8")
                val baseName = cleanPath.trimEnd('/').substringAfterLast('/').ifBlank { "project" }
                // Try direct file first unless forceBundle
                if (!forceBundle) {
                    val (rCode, rBody) = app.termuxBootstrap.avfTermRequest("GET", "/fs/read?binary=1&path=$enc", null)
                    if (rCode == 200) {
                        val j = runCatching { JSONObject(rBody) }.getOrNull()
                        val b64 = j?.optString("data_b64", "").orEmpty()
                        if (j != null && j.optBoolean("ok", true) && b64.isNotEmpty()) {
                            val bytes = Base64.decode(b64, Base64.DEFAULT)
                            val mime = j.optString("mime", guessMimeType(baseName))
                            return@runCatching ExportPayload(
                                filename = baseName,
                                mime = mime,
                                bytes = bytes,
                                isBundle = false,
                                summary = "Linux file '$cleanPath'",
                            )
                        }
                    }
                }
                val baos = ByteArrayOutputStream()
                val limits = intArrayOf(150, 15 * 1024 * 1024)
                var added = 0
                ZipOutputStream(baos).use { zos ->
                    added = collectLinuxPathIntoZip(zos, cleanPath, "linux", limits)
                    if (added == 0) throw IllegalArgumentException("Linux path not found or empty: $cleanPath")
                    val manifest = JSONObject().apply {
                        put("format", "methings-creation-bundle/v1")
                        put("kind", "linux")
                        put("name", baseName)
                        put("linux_path", cleanPath)
                        put("linux_files_included", added)
                        put("source_device", devName)
                        put("source_handle", devHandle)
                        put("exported_at_ms", System.currentTimeMillis())
                    }
                    writeZipText(zos, "manifest.json", manifest.toString(2))
                }
                val safeBase = baseName.replace(Regex("[^A-Za-z0-9_.-]"), "_").ifBlank { "project" }
                ExportPayload(
                    filename = "$safeBase.zip",
                    mime = "application/zip",
                    bytes = baos.toByteArray(),
                    isBundle = true,
                    summary = "Linux project '$cleanPath' ($added files)",
                )
            }

            "file" -> {
                val cleanUrl = path.trim().substringBefore('?')
                if (!cleanUrl.startsWith("/files/")) {
                    throw IllegalArgumentException("Unsupported file path: $cleanUrl")
                }
                val safeStored = cleanUrl.removePrefix("/files/")
                if (safeStored.isBlank() || safeStored.contains("/") || safeStored.contains("..")) {
                    throw IllegalArgumentException("Invalid file name")
                }
                val f = sharedFiles.find(safeStored)
                    ?: throw IllegalArgumentException("File not found: $safeStored")
                val outName = name.trim().ifBlank { safeStored }
                val mime = guessMimeType(outName)
                ExportPayload(
                    filename = outName,
                    mime = mime,
                    bytes = f.readBytes(),
                    isBundle = false,
                    summary = "File '$outName'",
                )
            }

            else -> throw IllegalArgumentException("Unsupported creation kind: $kind")
        }
    }

    private fun handleCreationExport(query: Map<String, String>): HttpResp {
        val kind = query["kind"]?.trim().orEmpty()
        val id = query["id"]?.trim().orEmpty()
        val name = query["name"]?.trim().orEmpty()
        val path = query["path"]?.trim().orEmpty()
        val bundle = query["bundle"] == "1" || query["bundle"] == "true"
        val format = query["format"]?.trim().orEmpty()
        val includeApk = query["include_apk"] == "1" || query["include_apk"] == "true"
        val res = buildLocalCreationExport(kind, id, name, path, forceBundle = bundle, format = format, includeApk = includeApk)
        return res.fold(
            onSuccess = { p ->
                val safeFn = p.filename.replace("\"", "_")
                HttpResp(
                    status = 200,
                    contentType = p.mime,
                    body = p.bytes,
                    extraHeaders = mapOf(
                        "Content-Disposition" to "attachment; filename=\"$safeFn\"",
                        "Cache-Control" to "no-store",
                    ),
                )
            },
            onFailure = { e ->
                jsonResp(400, JSONObject().put("ok", false).put("error", e.message ?: "export_failed").toString())
            },
        )
    }

    private fun localDeviceDisplayName(): String {
        val prefs = app.getSharedPreferences("methings_ui_prefs", android.content.Context.MODE_PRIVATE)
        return prefs.getString("device_name", "")?.trim().orEmpty().ifEmpty { android.os.Build.MODEL ?: "Android" }
    }

    private fun localBackendDisplayName(): String {
        return when (app.termuxBootstrap.status.value.backend) {
            jp.espresso3389.methings.service.LinuxBackend.LINUX_TERMINAL -> "Android Linux Terminal (AVF)"
            jp.espresso3389.methings.service.LinuxBackend.TERMUX -> "Termux Ubuntu"
        }
    }

    private fun handleSessionHandoffPreview(query: Map<String, String>): Pair<Int, String> {
        val sid = query["session_id"]?.trim().orEmpty()
        val aiSummary = query["ai_summary"] == "1" || query["ai_summary"].equals("true", ignoreCase = true)
        val devName = localDeviceDisplayName()
        val devHandle = app.peerMeshController.getLocalHandle()
        val backendName = localBackendDisplayName()
        val preview = if (aiSummary) {
            runBlocking {
                app.agentRunner.generateAiHandoffSummary(
                    sessionId = sid.ifEmpty { null },
                    sourceDeviceName = devName,
                    sourceHandle = devHandle,
                    sourceBackend = backendName,
                )
            }
        } else {
            app.agentRunner.buildSessionHandoffPreview(
                sessionId = sid.ifEmpty { null },
                sourceDeviceName = devName,
                sourceHandle = devHandle,
                sourceBackend = backendName,
            )
        } ?: return 404 to JSONObject().put("ok", false).put("error", "session_not_found").toString()
        return 200 to preview.toJson().toString()
    }

    private fun handleSessionReceiveHandoff(body: String): Pair<Int, String> {
        val req = runCatching { JSONObject(body) }.getOrNull()
            ?: return 400 to JSONObject().put("ok", false).put("error", "invalid_json").toString()
        val sourceDeviceName = req.optString("source_device_name", "").trim()
        val sourceHandle = req.optString("source_handle", "").trim()
        val sourceBackend = req.optString("source_backend", "").trim()
        val sourceSessionId = req.optString("source_session_id", "").trim()
        val sourceTitle = req.optString("source_title", "").trim()
        val summary = req.optString("summary", "").trim()
        if (summary.isEmpty()) {
            return 400 to JSONObject().put("ok", false).put("error", "missing_summary").toString()
        }
        val initialPrompt = req.optString("initial_prompt", "").trim()
        val switchTo = req.optBoolean("switch_to", true)
        val transferred = mutableListOf<String>()
        val tArr = req.optJSONArray("transferred_items")
        if (tArr != null) {
            for (i in 0 until tArr.length()) {
                val s = tArr.optString(i, "").trim()
                if (s.isNotEmpty()) transferred.add(s)
            }
        }
        val created = app.agentRunner.createHandedOffSession(
            sourceDeviceName = sourceDeviceName,
            sourceHandle = sourceHandle,
            sourceBackend = sourceBackend,
            sourceSessionId = sourceSessionId,
            sourceTitle = sourceTitle,
            targetDeviceName = localDeviceDisplayName(),
            targetHandle = app.peerMeshController.getLocalHandle(),
            targetBackend = localBackendDisplayName(),
            summary = summary,
            transferredItems = transferred,
            initialPrompt = initialPrompt,
            switchTo = switchTo,
        )
        return 200 to JSONObject().apply {
            put("ok", true)
            put("session_id", created.id)
            put("title", created.title)
            put("started_turn", initialPrompt.isNotEmpty())
        }.toString()
    }

    private fun handleSessionHandoff(body: String): Pair<Int, String> {
        val req = runCatching { JSONObject(body) }.getOrNull()
            ?: return 400 to JSONObject().put("ok", false).put("error", "invalid_json").toString()
        val sourcePeerId = req.optString("source_peer_id", "").trim()
        val targetPeerId = req.optString("target_peer_id", "").trim()
        val sessionId = req.optString("session_id", "").trim()
        val aiSummary = req.optBoolean("ai_summary", false)
        val initialPrompt = req.optString("initial_prompt", "").trim().take(2000)
        val switchTo = req.optBoolean("switch_to", true)
        if (targetPeerId.isEmpty()) {
            return 400 to JSONObject().put("ok", false).put("error", "missing_target_peer_id").toString()
        }
        val toLocal = targetPeerId == "__local__"
        if (toLocal && sourcePeerId.isEmpty()) {
            return 400 to JSONObject().put("ok", false).put("error", "cannot_handoff_local_to_local").toString()
        }
        if (!toLocal && sourcePeerId == targetPeerId) {
            return 400 to JSONObject().put("ok", false).put("error", "cannot_handoff_to_same_device").toString()
        }

        // 1) Build or fetch handoff preview/summary from source device
        val previewJson: JSONObject = if (sourcePeerId.isEmpty()) {
            val (code, text) = handleSessionHandoffPreview(
                mapOf("session_id" to sessionId, "ai_summary" to if (aiSummary) "1" else "0")
            )
            if (code !in 200..299) return code to text
            runCatching { JSONObject(text) }.getOrNull()
                ?: return 500 to JSONObject().put("ok", false).put("error", "preview_parse_failed").toString()
        } else {
            val q = buildList {
                if (sessionId.isNotEmpty()) add("session_id=${java.net.URLEncoder.encode(sessionId, "UTF-8")}")
                if (aiSummary) add("ai_summary=1")
            }.joinToString("&")
            val res = app.peerMeshController.proxyHttpToPeer(
                idOrName = sourcePeerId,
                method = "GET",
                path = "/ui/sessions/handoff_preview",
                query = q,
                timeoutSec = if (aiSummary) 60 else 25,
            ).getOrElse { e ->
                return 502 to JSONObject().put("ok", false).put("error", "source_preview_failed: ${e.message}").toString()
            }
            if (res.status !in 200..299) {
                return res.status to res.bodyText.ifBlank { JSONObject().put("ok", false).put("error", "source_preview_http_${res.status}").toString() }
            }
            runCatching { JSONObject(res.bodyText) }.getOrNull()
                ?: return 502 to JSONObject().put("ok", false).put("error", "invalid_source_preview").toString()
        }

        // 2) Optionally transfer selected session artifacts (best-effort; never blocks handoff)
        val transferredItems = mutableListOf<String>()
        val artArr = req.optJSONArray("include_artifacts")
        if (artArr != null) {
            for (i in 0 until minOf(artArr.length(), 8)) {
                val a = artArr.optJSONObject(i) ?: continue
                val aKind = a.optString("kind", "").trim().lowercase()
                if (aKind != "app" && aKind != "file") continue
                val xferBody = JSONObject().apply {
                    put("peer_id", targetPeerId)
                    put("source_peer_id", sourcePeerId)
                    put("kind", aKind)
                    put("id", a.optString("id", ""))
                    put("name", a.optString("name", ""))
                    put("path", a.optString("path", ""))
                    put("title", a.optString("title", ""))
                    put("mode", "install")
                }.toString()
                val (xc, xb) = handleCreationTransfer(xferBody)
                if (xc in 200..299) {
                    val xj = runCatching { JSONObject(xb) }.getOrNull()
                    val label = a.optString("title", "").ifBlank { a.optString("name", "").ifBlank { a.optString("id", "") } }
                    val port = xj?.optInt("port", 0) ?: 0
                    val tag = if (aKind == "app") {
                        "App `${a.optString("id", label)}`" + (if (port > 0) " (port :$port)" else "")
                    } else {
                        "File `$label`"
                    }
                    transferredItems.add(tag)
                }
            }
        }

        // 3) Deliver handoff to destination device -> creates a fresh session with explicit handoff context
        val receivePayload = JSONObject().apply {
            put("source_device_name", previewJson.optString("source_device_name", ""))
            put("source_handle", previewJson.optString("source_handle", ""))
            put("source_backend", previewJson.optString("source_backend", ""))
            put("source_session_id", previewJson.optString("session_id", sessionId))
            put("source_title", previewJson.optString("title", ""))
            put("summary", previewJson.optString("preview_brief", ""))
            put("initial_prompt", initialPrompt)
            put("switch_to", switchTo)
            put("transferred_items", JSONArray(transferredItems))
        }

        val recvJson: JSONObject = if (toLocal) {
            val (rc, rb) = handleSessionReceiveHandoff(receivePayload.toString())
            if (rc !in 200..299) return rc to rb
            runCatching { JSONObject(rb) }.getOrDefault(JSONObject().put("ok", true))
        } else {
            val res = app.peerMeshController.proxyHttpToPeer(
                idOrName = targetPeerId,
                method = "POST",
                path = "/ui/sessions/receive_handoff",
                bodyBytes = receivePayload.toString().toByteArray(StandardCharsets.UTF_8),
                contentType = "application/json",
                timeoutSec = 30,
            ).getOrElse { e ->
                return 502 to JSONObject().put("ok", false).put("error", "target_handoff_failed: ${e.message}").toString()
            }
            if (res.status !in 200..299) {
                return res.status to res.bodyText.ifBlank { JSONObject().put("ok", false).put("error", "target_handoff_http_${res.status}").toString() }
            }
            runCatching { JSONObject(res.bodyText) }.getOrDefault(JSONObject().put("ok", true))
        }

        return 200 to JSONObject().apply {
            put("ok", true)
            put("target_peer_id", targetPeerId)
            put("source_handle", previewJson.optString("source_handle", ""))
            put("new_session_id", recvJson.optString("session_id", ""))
            put("title", recvJson.optString("title", ""))
            put("started_turn", recvJson.optBoolean("started_turn", false))
            put("transferred_count", transferredItems.size)
            put("transferred_items", JSONArray(transferredItems))
        }.toString()
    }

    private fun handleCreationTransfer(body: String): Pair<Int, String> {
        val req = runCatching { JSONObject(body) }.getOrNull()
            ?: return 400 to JSONObject().put("ok", false).put("error", "invalid_json").toString()
        val targetPeerId = req.optString("peer_id", "").trim()
        val sourcePeerId = req.optString("source_peer_id", "").trim()
        val kind = req.optString("kind", "").trim().lowercase()
        val id = req.optString("id", "").trim()
        val name = req.optString("name", "").trim()
        val path = req.optString("path", "").trim()
        val mode = req.optString("mode", "handoff").trim().lowercase()
        val includeLinux = req.optBoolean("include_linux", true)
        val note = req.optString("note", "").trim().take(1000)
        if (targetPeerId.isEmpty() || kind.isEmpty()) {
            return 400 to JSONObject().put("ok", false).put("error", "missing peer_id or kind").toString()
        }
        val toLocal = targetPeerId == "__local__"
        if (toLocal && sourcePeerId.isEmpty()) {
            return 400 to JSONObject().put("ok", false).put("error", "cannot_transfer_local_to_local").toString()
        }

        // Helper to invoke a tool or JSON endpoint on the target (either local or remote peer)
        fun callTargetJson(method: String, epPath: String, payloadObj: JSONObject): Result<JSONObject> = runCatching {
            if (toLocal) {
                val (code, respStr) = when {
                    method == "POST" && epPath == "/tool" -> {
                        val tName = payloadObj.optString("name", "")
                        val tArgs = payloadObj.optJSONObject("arguments") ?: JSONObject()
                        val tr = runBlocking { app.toolRegistry.execute(ToolCall("xfer_${System.currentTimeMillis()}", tName, tArgs)) }
                        (if (tr.isError) 400 else 200) to tr.text
                    }
                    method == "POST" && epPath == "/ui/triggers" -> {
                        val r = app.triggerEngine.addRule(payloadObj)
                        (if (r.optBoolean("ok")) 200 else 400) to r.toString()
                    }
                    method == "POST" && epPath == "/ui/apps/import" -> {
                        handleAppPackageImport(payloadObj.toString())
                    }
                    else -> 400 to JSONObject().put("ok", false).put("error", "unsupported_local_target").toString()
                }
                val parsed = runCatching { JSONObject(respStr) }.getOrNull() ?: JSONObject().put("ok", code in 200..299).put("raw", respStr)
                if (code !in 200..299 || !parsed.optBoolean("ok", true)) {
                    throw IllegalStateException(parsed.optString("error", "Target error HTTP $code"))
                }
                parsed
            } else {
                val res = app.peerMeshController.proxyHttpToPeer(
                    idOrName = targetPeerId,
                    method = method,
                    path = epPath,
                    bodyBytes = payloadObj.toString().toByteArray(StandardCharsets.UTF_8),
                    contentType = "application/json",
                    timeoutSec = 30,
                ).getOrThrow()
                val parsed = runCatching { JSONObject(res.bodyText) }.getOrNull() ?: JSONObject().put("ok", res.status in 200..299)
                if (res.status !in 200..299 || !parsed.optBoolean("ok", true)) {
                    throw IllegalStateException(parsed.optString("error", "Peer HTTP ${res.status}"))
                }
                parsed
            }
        }

        // Fetch raw export bytes & metadata from either local device or source_peer_id
        val exportResult: Result<ExportPayload> = if (sourcePeerId.isEmpty()) {
            buildLocalCreationExport(kind, id, name, path, forceBundle = (mode == "handoff" && kind == "linux"), includeLinux = includeLinux)
        } else {
            runCatching {
                val qParts = mutableListOf("kind=${java.net.URLEncoder.encode(kind, "UTF-8")}")
                if (id.isNotEmpty()) qParts.add("id=${java.net.URLEncoder.encode(id, "UTF-8")}")
                if (name.isNotEmpty()) qParts.add("name=${java.net.URLEncoder.encode(name, "UTF-8")}")
                if (path.isNotEmpty()) qParts.add("path=${java.net.URLEncoder.encode(path, "UTF-8")}")
                if (mode == "handoff" && kind == "linux") qParts.add("bundle=1")
                val res = app.peerMeshController.proxyHttpToPeer(
                    idOrName = sourcePeerId,
                    method = "GET",
                    path = "/ui/creations/export",
                    query = qParts.joinToString("&"),
                    timeoutSec = 45,
                ).getOrThrow()
                if (res.status !in 200..299) {
                    throw IllegalStateException("Source export failed (HTTP ${res.status}): ${res.bodyText.take(200)}")
                }
                fun peerHeader(hName: String): String {
                    val keys = res.headers.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        if (k.equals(hName, ignoreCase = true)) return res.headers.optString(k, "")
                    }
                    return ""
                }
                val cd = peerHeader("Content-Disposition")
                val fnMatch = Regex("filename=\"?([^\";]+)\"?").find(cd)?.groupValues?.getOrNull(1)
                val fallbackFn = when (kind) {
                    "app" -> "${sanitizeAppId(id)}.html"
                    "js" -> "${name.removeSuffix(".js")}.js"
                    "trigger" -> "${id.ifBlank { "trigger" }}.trigger.json"
                    else -> path.trimEnd('/').substringAfterLast('/').ifBlank { "bundle.zip" }
                }
                val fn = fnMatch?.ifBlank { fallbackFn } ?: fallbackFn
                val ct = peerHeader("Content-Type").ifBlank { guessMimeType(fn) }
                ExportPayload(
                    filename = fn,
                    mime = ct,
                    bytes = res.bodyBytes,
                    isBundle = fn.endsWith(".zip", ignoreCase = true),
                    summary = "$kind '$fn'",
                )
            }
        }

        val payload = exportResult.getOrElse { e ->
            return 400 to JSONObject().put("ok", false).put("error", e.message ?: "export_failed").toString()
        }

        val sourceLabel = if (sourcePeerId.isEmpty()) {
            "@${app.peerMeshController.getLocalHandle()}"
        } else {
            val sp = app.peerMeshController.resolvePeer(sourcePeerId).getOrNull()
            "@${sp?.effectiveHandle ?: sourcePeerId}"
        }

        // Direct file delivery mode (send general file / image / archive to peer chat without prompting agent)
        if (kind == "file" && mode != "handoff") {
            val sendRes = runCatching {
                val tmpDir = File(app.cacheDir, "creation_transfers").apply { mkdirs() }
                val tmpFile = File(tmpDir, "${System.currentTimeMillis()}_${payload.filename.replace(Regex("[^A-Za-z0-9_.-]"), "_")}")
                tmpFile.writeBytes(payload.bytes)
                try {
                    val fileKind = when {
                        payload.mime.startsWith("image/") -> "image"
                        payload.mime.startsWith("audio/") -> "audio"
                        payload.mime.startsWith("video/") -> "video"
                        else -> "file"
                    }
                    if (toLocal) {
                        val sharedDir = sharedFiles.dir()
                        val storedName = "${java.util.UUID.randomUUID().toString().take(8)}_${payload.filename.replace(Regex("[^A-Za-z0-9_.-]"), "_")}"
                        val destFile = File(sharedDir, storedName)
                        destFile.writeBytes(payload.bytes)
                        val urlPath = "/files/$storedName"
                        app.toolRegistry.setLatestAttachmentFile(destFile, payload.filename, payload.mime, urlPath, fileKind)
                        app.agentRunner.appendPeerReceivedFile(
                            senderTag = sourceLabel,
                            file = destFile,
                            filename = payload.filename,
                            mime = payload.mime,
                            urlPath = urlPath,
                            kind = fileKind,
                        )
                        JSONObject().put("ok", true).put("url", urlPath).put("filename", payload.filename)
                    } else {
                        app.peerMeshController.sendFileToPeer(targetPeerId, tmpFile, payload.filename, payload.mime).getOrThrow()
                    }
                } finally {
                    tmpFile.delete()
                }
            }
            return sendRes.fold(
                onSuccess = { r ->
                    200 to JSONObject()
                        .put("ok", true)
                        .put("mode", "install")
                        .put("kind", "file")
                        .put("filename", payload.filename)
                        .put("target", if (toLocal) "local" else targetPeerId)
                        .put("result", r)
                        .toString()
                },
                onFailure = { e ->
                    400 to JSONObject().put("ok", false).put("error", e.message ?: "file_send_failed").toString()
                },
            )
        }

        // Direct install mode (standalone HTML/JS/Trigger OR managed .mtapp.zip package with auto port reallocation!)
        if (mode == "install" && kind in setOf("app", "js", "trigger")) {
            val installRes = when {
                kind == "app" && payload.isBundle -> {
                    val impBody = JSONObject()
                        .put("id", sanitizeAppId(id))
                        .put("zip_b64", Base64.encodeToString(payload.bytes, Base64.NO_WRAP))
                        .put("source_label", sourceLabel)
                        .put("notify", true)
                    callTargetJson("POST", "/ui/apps/import", impBody)
                }
                kind == "app" -> {
                    val safeId = sanitizeAppId(id)
                    val meta = if (sourcePeerId.isEmpty()) {
                        readWebAppMeta(safeId, File(webAppsDir(), "$safeId.html"))
                    } else {
                        JSONObject().put("id", safeId).put("title", req.optString("title", safeId))
                    }
                    val tArgs = JSONObject().apply {
                        put("id", safeId)
                        put("title", meta.optString("title", safeId))
                        put("html", String(payload.bytes, StandardCharsets.UTF_8))
                        put("show", false)
                    }
                    callTargetJson("POST", "/tool", JSONObject().put("name", "ui_app_create").put("arguments", tArgs))
                }
                kind == "js" -> {
                    val safeName = name.trim().removeSuffix(".js")
                    val tArgs = JSONObject().put("name", safeName).put("code", String(payload.bytes, StandardCharsets.UTF_8))
                    callTargetJson("POST", "/tool", JSONObject().put("name", "script_lib_save").put("arguments", tArgs))
                }
                kind == "trigger" -> {
                    val rule = JSONObject(String(payload.bytes, StandardCharsets.UTF_8))
                    rule.remove("id")
                    rule.put("enabled", false) // Safe default on import
                    callTargetJson("POST", "/ui/triggers", rule)
                }
                else -> Result.failure(IllegalArgumentException("unsupported"))
            }
            return installRes.fold(
                onSuccess = { r ->
                    200 to JSONObject()
                        .put("ok", true)
                        .put("mode", "install")
                        .put("kind", kind)
                        .put("filename", payload.filename)
                        .put("target", if (toLocal) "local" else targetPeerId)
                        .put("port", r.optInt("port", 0))
                        .put("has_requirements", r.optBoolean("has_requirements", false))
                        .put("result", r)
                        .toString()
                },
                onFailure = { e ->
                    400 to JSONObject().put("ok", false).put("error", e.message ?: "install_failed").toString()
                },
            )
        }

        // Handoff mode: for managed .mtapp.zip packages, try pre-importing into ~/apps/<id>/ with auto port reallocation first!
        val preImported = if (kind == "app" && payload.isBundle) {
            val impBody = JSONObject()
                .put("id", sanitizeAppId(id))
                .put("zip_b64", Base64.encodeToString(payload.bytes, Base64.NO_WRAP))
                .put("source_label", sourceLabel)
                .put("notify", false)
            callTargetJson("POST", "/ui/apps/import", impBody).getOrNull()
        } else null

        val uploadRes = if (preImported != null) {
            JSONObject().put("ok", true).put("imported_dir", preImported.optString("dir", "")).put("port", preImported.optInt("port", 0))
        } else {
            runCatching {
                val tmpDir = File(app.cacheDir, "creation_transfers").apply { mkdirs() }
                val tmpFile = File(tmpDir, "${System.currentTimeMillis()}_${payload.filename.replace(Regex("[^A-Za-z0-9_.-]"), "_")}")
                tmpFile.writeBytes(payload.bytes)
                try {
                    if (toLocal) {
                        val sharedDir = sharedFiles.dir()
                        val storedName = "${java.util.UUID.randomUUID().toString().take(8)}_${payload.filename.replace(Regex("[^A-Za-z0-9_.-]"), "_")}"
                        val destFile = File(sharedDir, storedName)
                        destFile.writeBytes(payload.bytes)
                        val urlPath = "/files/$storedName"
                        app.toolRegistry.setLatestAttachmentFile(destFile, payload.filename, payload.mime, urlPath, "file")
                        JSONObject().put("ok", true).put("url", urlPath).put("filename", payload.filename)
                    } else {
                        app.peerMeshController.sendFileToPeer(targetPeerId, tmpFile, payload.filename, payload.mime, source = "app_handoff").getOrThrow()
                    }
                } finally {
                    tmpFile.delete()
                }
            }.getOrElse { e ->
                return 400 to JSONObject().put("ok", false).put("error", "Upload failed: ${e.message}").toString()
            }
        }

        val uploadedUrl = uploadRes.optString("url", "")
        val handoffPrompt = buildString {
            append("[App Package Handoff from $sourceLabel]\n")
            if (preImported != null) {
                val impId = preImported.optString("id", sanitizeAppId(id))
                val impDir = preImported.optString("dir", "~/apps/$impId")
                val impPort = preImported.optInt("port", 0)
                val impKind = resolveImportedAppKind(preImported)
                append("Imported managed package `$impId` into `$impDir` (`methings.app.json`)")
                if (impPort > 0) append(" with auto-allocated port `$impPort` (`/proxy/$impPort`)")
                append(".\n")
                if (impKind == "android") {
                    append("Please inspect `$impDir/methings.app.json`, build and install the native Android app on this device (e.g. via `me apk build`), and update its registration via `app_pkg_save(id=\"$impId\", kind=\"android\", ...)`.")
                } else {
                    append("Please inspect `$impDir/methings.app.json`, install any `requirements` (pip/apt/permissions), verify/adapt for this device, and start it with `app_pkg_control(id=\"$impId\", action=\"start\")`.")
                }
            } else {
                append("Transferred `${payload.filename}` (${payload.summary})")
                if (uploadedUrl.isNotEmpty()) append(" — attached at `$uploadedUrl` (call `attachment_get` or read the uploaded file).")
                append("\n")
                when {
                    payload.isBundle -> append("Please unpack this package into `~/apps/`, register/verify `methings.app.json` via `app_pkg_save`, install any dependencies, and start it.")
                    kind == "app" -> append("Please inspect this HTML app and register it on this device via `ui_app_create` (or `app_pkg_save` if it needs a backend).")
                    kind == "js" -> append("Please inspect this QuickJS module and save it on this device via `script_lib_save`.")
                    kind == "trigger" -> append("Please review this Event Trigger JSON and register it via `trigger_add` if appropriate.")
                    else -> append("Please inspect this Linux file/archive and place it cleanly under `~/apps/` (or package it with `app_pkg_save`) so it works on this device.")
                }
            }
            if (note.isNotEmpty()) append("\nUser note: $note")
        }

        val handoffBody = JSONObject()
            .put("title", preImported?.optJSONObject("manifest")?.optString("title", "").orEmpty()
                .ifBlank { req.optString("title", "").trim() }
                .ifBlank { payload.filename })
            .put("prompt", handoffPrompt)
            .put("source_handle", sourceLabel)
        var chatError = ""
        var handoffSession = JSONObject()
        val chatDispatched = runCatching {
            val received = if (toLocal) {
                JSONObject(handleAppReceiveHandoff(handoffBody.toString(), peerId = "").second)
            } else {
                val res = app.peerMeshController.proxyHttpToPeer(
                    idOrName = targetPeerId,
                    method = "POST",
                    path = "/ui/apps/receive_handoff",
                    bodyBytes = handoffBody.toString().toByteArray(StandardCharsets.UTF_8),
                    contentType = "application/json",
                    timeoutSec = 20,
                ).getOrThrow()
                val json = runCatching { JSONObject(res.bodyText) }.getOrNull() ?: JSONObject()
                if (isAppHandoffUnsupported(res.status, json.optString("error", ""))) {
                    null
                } else {
                    json
                }
            }
            if (received != null) {
                handoffSession = received
                chatError = received.optString("chat_error", "").ifBlank { received.optString("error", "") }
                received.optBoolean("chat_dispatched", false)
            } else {
                // Peers running an older app version only accept handoffs in their open chat.
                val chatBody = JSONObject().put("prompt", handoffPrompt).put("sender", sourceLabel).toString()
                val res = app.peerMeshController.proxyHttpToPeer(
                    idOrName = targetPeerId,
                    method = "POST",
                    path = "/chat",
                    bodyBytes = chatBody.toByteArray(StandardCharsets.UTF_8),
                    contentType = "application/json",
                    timeoutSec = 20,
                ).getOrThrow()
                if (res.status in 200..299) {
                    true
                } else {
                    val errJson = runCatching { JSONObject(res.bodyText) }.getOrNull()
                    chatError = errJson?.optString("error", "").orEmpty()
                        .ifBlank { errJson?.optString("message", "").orEmpty() }
                        .ifBlank { "HTTP ${res.status}" }
                    false
                }
            }
        }.getOrElse { e ->
            chatError = e.message ?: "chat_dispatch_failed"
            false
        }

        return 200 to JSONObject()
            .put("ok", true)
            .put("mode", "handoff")
            .put("kind", kind)
            .put("filename", payload.filename)
            .put("url", uploadedUrl)
            .put("target", if (toLocal) "local" else targetPeerId)
            .put("chat_dispatched", chatDispatched)
            .put("session_id", handoffSession.optString("session_id", ""))
            .put("session_title", handoffSession.optString("session_title", ""))
            .apply { if (chatError.isNotEmpty()) put("chat_error", chatError) }
            .toString()
    }

    private val peerUpdates by lazy {
        PeerUpdateCoordinator(
            localVersionCode = BuildConfig.VERSION_CODE,
            scope = bgScope,
            callPeer = ::callPeerJson,
            localApk = { app.appUpdater.installedApk()?.second },
            fetchOfficial = ::fetchOfficialManifest,
            updateState = { app.appUpdater.getState() },
            startUpdate = ::startUpdateFromPeer,
            transfer = ::handleCreationTransfer,
            onOfferReceived = { offer ->
                val ja = isUiJapanese()
                app.toolRegistry.deviceControlController.notifyUser(
                    title = if (ja) "me.things を v${offer.info.versionName} に更新しますか？" else "Update me.things to v${offer.info.versionName}?",
                    body = if (ja) {
                        "${offer.peerName} がアプリを送る前に、この端末の更新を求めています。タップして確認してください。"
                    } else {
                        "${offer.peerName} wants to update this device before sending an app. Tap to review."
                    },
                    silent = false,
                    notificationId = PEER_OFFER_NOTIFICATION_ID,
                )
            },
            onOfferClosed = {
                app.getSystemService(android.app.NotificationManager::class.java)?.cancel(PEER_OFFER_NOTIFICATION_ID)
            },
            onSendFinished = { send ->
                val ja = isUiJapanese()
                val done = send.phase == "done"
                app.toolRegistry.deviceControlController.notifyUser(
                    title = when {
                        done -> if (ja) "${send.peerName} へ送信しました" else "Sent to ${send.peerName}"
                        else -> if (ja) "${send.peerName} へ送信できませんでした" else "Could not send to ${send.peerName}"
                    },
                    body = if (done) send.title else "${send.title} (${send.error})",
                    silent = true,
                )
            },
        )
    }

    private fun isUiJapanese(): Boolean =
        handoffReplyLanguage(uiPrefs.getString("lang", "auto").orEmpty(), java.util.Locale.getDefault().language) == "Japanese"

    private fun callPeerJson(peerId: String, method: String, path: String, query: String, body: JSONObject?): Pair<Int, JSONObject>? {
        val res = app.peerMeshController.proxyHttpToPeer(
            idOrName = peerId,
            method = method,
            path = path,
            query = query,
            bodyBytes = body?.toString()?.toByteArray(StandardCharsets.UTF_8),
            contentType = if (body != null) "application/json" else null,
            timeoutSec = 15,
        ).getOrNull() ?: return null
        return res.status to (runCatching { JSONObject(res.bodyText) }.getOrNull() ?: JSONObject())
    }

    private suspend fun fetchOfficialManifest(): UpdateManifest? {
        val baseUrl = app.settingsStore.settings.value.updateServerUrl.ifBlank { "https://methings.org" }
        return app.appUpdater.checkForUpdate(baseUrl).getOrNull()?.manifest
    }

    private fun handlePeerAppUpdate(
        method: String,
        path: String,
        query: Map<String, String>,
        body: String,
        peerId: String,
    ): Pair<Int, String> {
        val (code, out) = when {
            method == "GET" && path == "/peers/app_update/info" -> {
                val info = app.appUpdater.installedApk()?.second
                if (info != null) 200 to info.toJson().put("ok", true)
                else 404 to JSONObject().put("ok", false).put("error", "apk_unavailable")
            }
            method == "POST" && path == "/peers/app_update/offer" -> {
                val peerName = app.peerMeshController.resolvePeer(peerId).getOrNull()?.name ?: peerId
                peerUpdates.receiveOffer(peerId, peerName, JSONObject(body))
            }
            method == "GET" && path == "/peers/app_update/offer_status" ->
                peerUpdates.offerStatus(peerId, query["id"].orEmpty())
            else -> 404 to JSONObject().put("ok", false).put("error", "not_found")
        }
        return code to out.toString()
    }

    /** Compares versions before a transfer. Never blocks it: an unreachable peer is reported as `unknown`. */
    private fun handlePeerVersionCheck(id: String): Pair<Int, String> {
        val ping = app.peerMeshController.pingPeer(id).getOrNull()
        val peerName = ping?.optString("app_version", "").orEmpty()
        val order = PeerAppUpdate.comparePeerVersion(
            peerCode = ping?.optInt("app_version_code", 0) ?: 0,
            peerName = peerName,
            localCode = BuildConfig.VERSION_CODE,
            localName = BuildConfig.VERSION_NAME,
        )
        val out = JSONObject()
            .put("ok", true)
            .put("relation", when { order == null -> "unknown"; order < 0 -> "older"; order > 0 -> "newer"; else -> "same" })
            .put("peer_version", peerName)
            .put("local_version", BuildConfig.VERSION_NAME)
            .put("can_update", false)
        if (ping?.optBoolean("update_offer", false) == true) {
            if (order != null && order < 0) {
                out.put("can_update", app.appUpdater.installedApk() != null)
            } else if (order != null && order > 0) {
                val info = PeerApkInfo.fromJson(callPeerJson(id, "GET", "/peers/app_update/info", "", null)?.second)
                val official = runBlocking { fetchOfficialManifest() }
                if (info != null) {
                    out.put("can_update", true).put("trust", PeerAppUpdate.assessTrust(info, official).id)
                }
            }
        }
        return 200 to out.toString()
    }

    private fun handleUpdateFromPeer(req: JSONObject): Pair<Int, String> {
        fun fail(status: Int, error: String) = status to JSONObject().put("ok", false).put("error", error).toString()
        val peer = app.peerMeshController.resolvePeer(req.optString("peer_id", "").trim()).getOrElse { return fail(404, "unknown_peer") }
        if (app.appUpdater.isBusy()) return fail(409, "update_in_progress")
        val info = PeerApkInfo.fromJson(callPeerJson(peer.id, "GET", "/peers/app_update/info", "", null)?.second)
            ?: return fail(502, "apk_unavailable")
        if (!AppUpdater.isNewer(info.versionCode, BuildConfig.VERSION_CODE)) return fail(409, "already_up_to_date")
        val official = runBlocking { fetchOfficialManifest() }
        val trust = PeerAppUpdate.assessTrust(info, official)
        if (trust.needsConfirmation && !req.optBoolean("allow_unverified", false)) return fail(409, "confirmation_required")
        startUpdateFromPeer(peer.id, info, trust, official)
        return 200 to JSONObject().put("ok", true).put("installing", true).toString()
    }

    private fun startUpdateFromPeer(peerId: String, info: PeerApkInfo, trust: PeerBuildTrust, official: UpdateManifest?) {
        val published = official?.takeIf { trust == PeerBuildTrust.PREFER_OFFICIAL || trust == PeerBuildTrust.OFFICIAL }
        val targetVer = published?.versionName ?: info.versionName
        val sizeBytes = published?.sizeBytes ?: info.sizeBytes
        app.appUpdater.clearForceInterruptRequested()
        app.appUpdater.setState(OtaProgressState(phase = "downloading", targetVersion = targetVer, totalBytes = sizeBytes))
        bgScope.launch {
            runManualAppUpdate(targetVer, sizeBytes) { onBytes, onVerifying ->
                if (published != null && trust == PeerBuildTrust.PREFER_OFFICIAL) {
                    return@runManualAppUpdate app.appUpdater.downloadApk(published, onByteProgress = onBytes, onVerifying = onVerifying)
                }
                val copied = PeerAppUpdate.download(
                    info = info,
                    outFile = app.appUpdater.peerApkFile(),
                    fetch = { offset, length -> fetchPeerApkChunk(peerId, info, offset, length) },
                    onByteProgress = onBytes,
                    onVerifying = onVerifying,
                    isCancelled = { !app.appUpdater.isBusy() },
                ).mapCatching { apk -> apk.also { app.appUpdater.verifyPeerApk(it, info) } }
                if (copied.isFailure && published != null && app.appUpdater.isBusy()) {
                    // Not on the same LAN, or it dropped out: the published file is identical.
                    app.appUpdater.downloadApk(published, onByteProgress = onBytes, onVerifying = onVerifying)
                } else {
                    copied
                }
            }
        }
    }

    private fun fetchPeerApkChunk(peerId: String, info: PeerApkInfo, offset: Long, length: Int): ByteArray {
        val res = app.peerMeshController.proxyHttpToPeer(
            idOrName = peerId,
            method = "GET",
            path = PeerMeshController.APK_CHUNK_PATH,
            query = "offset=$offset&length=$length&sha256=${info.sha256}",
            timeoutSec = 30,
            lanOnly = true,
        ).getOrThrow()
        check(res.status == 200) { "The other device refused the APK (HTTP ${res.status})" }
        return res.bodyBytes
    }

    /** Starts a handed-off app in its own chat and notifies the user on this (receiving) device. */
    private fun handleAppReceiveHandoff(body: String, peerId: String): Pair<Int, String> {
        val req = runCatching { JSONObject(body) }.getOrNull()
            ?: return 400 to JSONObject().put("ok", false).put("error", "invalid_json").toString()
        val prompt = req.optString("prompt", "").trim()
        if (prompt.isEmpty()) {
            return 400 to JSONObject().put("ok", false).put("error", "missing_prompt").toString()
        }
        // Prefer the authenticated peer identity over the label claimed in the request body.
        val sourceHandle = if (peerId.isNotEmpty()) {
            app.peerMeshController.resolvePeer(peerId).getOrNull()?.effectiveHandle ?: peerId
        } else {
            req.optString("source_handle", "").trim().removePrefix("@")
        }
        val appTitle = req.optString("title", "").trim().take(80).ifBlank { "App" }
        // The handoff prompt is English and a new chat has no other hint of the user's language.
        val replyLanguage = handoffReplyLanguage(
            uiPrefs.getString("lang", "auto").orEmpty(),
            java.util.Locale.getDefault().language,
        )
        val result = app.agentRunner.receiveAppHandoff(sourceHandle, appTitle, "$prompt\n\nReply in $replyLanguage.")
        runCatching {
            app.toolRegistry.deviceControlController.notifyUser(
                title = "me.me アプリを受信: $appTitle",
                body = if (result.rejection == null) {
                    "@$sourceHandle から引き継ぎました。専用チャットでエージェントが作業を始めています。"
                } else {
                    "@$sourceHandle から受信しましたが、エージェントを起動できませんでした（${result.rejection}）。タップして専用チャットから再開できます。"
                },
                silent = false,
                openSessionId = result.sessionId,
            )
        }
        return 200 to JSONObject().apply {
            put("ok", true)
            put("session_id", result.sessionId)
            put("session_title", result.title)
            put("chat_dispatched", result.rejection == null)
            if (result.rejection != null) put("chat_error", result.rejection)
        }.toString()
    }

    private fun handleAppPackageImport(rawBody: String): Pair<Int, String> {
        val reqObj = runCatching { if (rawBody.isBlank()) JSONObject() else JSONObject(rawBody) }.getOrNull() ?: JSONObject()
        val sourceLabel = reqObj.optString("source_label", "").trim()
        val shouldNotify = if (reqObj.has("notify")) reqObj.optBoolean("notify", false) else sourceLabel.isNotEmpty()
        val (code, respBody) = app.termuxBootstrap.avfTermRequest("POST", "/apps/import_zip", rawBody.ifBlank { "{}" })
        if (code !in 200..299) return code to respBody
        val resObj = runCatching { JSONObject(respBody) }.getOrNull() ?: return code to respBody
        if (!resObj.optBoolean("ok", false)) return code to respBody
        val resolvedKind = resolveImportedAppKind(resObj)
        if (!resObj.has("kind")) {
            resObj.put("kind", resolvedKind)
        }
        if (sourceLabel.isNotEmpty() && shouldNotify) {
            notifyLocalAppImported(resObj, sourceLabel)
        }
        return code to resObj.toString()
    }

    private fun notifyLocalAppImported(resObj: JSONObject, sourceLabel: String) {
        val manifest = resObj.optJSONObject("manifest")
        val appId = resObj.optString("id", "").ifBlank { manifest?.optString("id", "").orEmpty() }.ifBlank { "app" }
        val title = manifest?.optString("title", "").orEmpty().ifBlank { appId }
        val kind = resolveImportedAppKind(resObj)
        val dir = resObj.optString("dir", "~/apps/$appId")
        val port = resObj.optInt("port", 0)
        val hasApk = resObj.optBoolean("has_apk", false)
        val pkgName = resObj.optString("package_name", "")
            .ifBlank { manifest?.optJSONObject("android")?.optString("package_name", "").orEmpty() }
        runCatching {
            app.agentRunner.appendPeerReceivedApp(
                senderTag = sourceLabel,
                appId = appId,
                title = title,
                kind = kind,
                dir = dir,
                port = port,
                hasApk = hasApk,
                packageName = pkgName,
            )
        }
        runCatching {
            val notifBody = if (kind == "android") {
                "$sourceLabel から Android アプリ「$title」を受信しました（$dir）"
            } else {
                "$sourceLabel からアプリ「$title」を受信しました（$dir）"
            }
            app.toolRegistry.deviceControlController.notifyUser(
                title = "me.me アプリを受信: $title",
                body = notifBody,
                silent = false,
            )
        }
    }

    private fun handleLinuxFsDownload(query: Map<String, String>): HttpResp {
        val rawPath = query["path"]?.trim().orEmpty()
        if (rawPath.isEmpty()) return jsonResp(400, JSONObject().put("error", "missing path").toString())
        val enc = java.net.URLEncoder.encode(rawPath, "UTF-8")
        val (code, body) = app.termuxBootstrap.avfTermRequest("GET", "/fs/read?binary=1&path=$enc", null)
        if (code != 200) return jsonResp(code, body)
        return try {
            val j = JSONObject(body)
            val b64 = j.optString("data_b64", "")
            val mime = j.optString("mime", "application/octet-stream")
            val bytes = android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
            HttpResp(200, mime, bytes)
        } catch (e: Exception) {
            jsonResp(500, JSONObject().put("error", e.message ?: "decode error").toString())
        }
    }

    private fun handlePeerHttpProxy(
        method: String,
        path: String,
        query: Map<String, String>,
        contentTypeHeader: String,
        input: BufferedInputStream,
        contentLength: Int,
    ): HttpResp {
        val rest = path.removePrefix("/peer/")
        val slash = rest.indexOf('/')
        if (slash <= 0) {
            return jsonResp(400, JSONObject().put("ok", false).put("error", "invalid_peer_proxy_path").toString())
        }
        val peerId = java.net.URLDecoder.decode(rest.substring(0, slash), "UTF-8").trim()
        val subPath = rest.substring(slash).ifBlank { "/" }
        if (peerId.isEmpty()) {
            return jsonResp(400, JSONObject().put("ok", false).put("error", "missing_peer_id").toString())
        }
        val qs = if (query.isEmpty()) "" else query.entries.joinToString("&") { (k, v) ->
            "${java.net.URLEncoder.encode(k, "UTF-8")}=${java.net.URLEncoder.encode(v, "UTF-8")}"
        }
        val reqBytes = if (contentLength in 1..(8 * 1024 * 1024)) {
            val buf = ByteArray(contentLength)
            var read = 0
            while (read < contentLength) {
                val n = input.read(buf, read, contentLength - read)
                if (n <= 0) break
                read += n
            }
            buf.copyOf(read)
        } else null
        val res = app.peerMeshController.proxyHttpToPeer(
            idOrName = peerId,
            method = method,
            path = subPath,
            query = qs,
            bodyBytes = reqBytes,
            contentType = contentTypeHeader.takeIf { it.isNotBlank() },
            timeoutSec = 35,
        )
        return res.fold(
            onSuccess = { rpc ->
                val ct = rpc.headers.optString("content-type", "")
                    .ifBlank { rpc.headers.optString("Content-Type", "application/json; charset=utf-8") }
                HttpResp(rpc.status, ct, rpc.bodyBytes)
            },
            onFailure = { e ->
                jsonResp(502, JSONObject().put("ok", false).put("error", e.message ?: "peer_unreachable").toString())
            },
        )
    }

    private fun handleVmPortProxy(
        method: String,
        path: String,
        query: Map<String, String>,
        contentTypeHeader: String,
        input: BufferedInputStream,
        contentLength: Int,
    ): HttpResp {
        val rest = path.removePrefix("/proxy/")
        val slash = rest.indexOf('/')
        val portStr = if (slash >= 0) rest.substring(0, slash) else rest
        val port = portStr.toIntOrNull()
            ?: return jsonResp(400, JSONObject().put("error", "invalid port").toString())
        if (port !in 1024..65535) {
            return jsonResp(400, JSONObject().put("error", "port out of range (1024-65535)").toString())
        }
        val subPathBase = if (slash >= 0) rest.substring(slash) else "/"
        val qs = if (query.isEmpty()) "" else "?" + query.entries.joinToString("&") { (k, v) ->
            "${java.net.URLEncoder.encode(k, "UTF-8")}=${java.net.URLEncoder.encode(v, "UTF-8")}"
        }
        val subPath = subPathBase + qs
        val reqBytes = if (contentLength in 1..(8 * 1024 * 1024)) {
            val buf = ByteArray(contentLength)
            var read = 0
            while (read < contentLength) {
                val n = input.read(buf, read, contentLength - read)
                if (n <= 0) break
                read += n
            }
            buf.copyOf(read)
        } else ByteArray(0)

        val payload = JSONObject().apply {
            put("method", method)
            put("port", port)
            put("path", subPath)
            if (contentTypeHeader.isNotBlank()) put("content_type", contentTypeHeader)
            if (reqBytes.isNotEmpty()) {
                put("body_b64", android.util.Base64.encodeToString(reqBytes, android.util.Base64.NO_WRAP))
            }
        }
        val (code, body) = app.termuxBootstrap.avfTermRequest("POST", "/vmproxy", payload.toString())
        if (code != 200) {
            val htmlErr = "<!doctype html><html><body style='background:#0b0f19;color:#e2e8f0;font-family:system-ui;padding:24px'><h3>Port $port unreachable</h3><pre style='color:#fca5a5;white-space:pre-wrap'>${body.replace("<", "&lt;")}</pre></body></html>"
            return HttpResp(502, "text/html; charset=utf-8", htmlErr.toByteArray(StandardCharsets.UTF_8))
        }
        return try {
            val j = JSONObject(body)
            val st = j.optInt("status", 200)
            val ct = j.optString("content_type", "application/octet-stream")
            val rawBytes = android.util.Base64.decode(j.optString("body_b64", ""), android.util.Base64.DEFAULT)
            val outBytes = if (ct.lowercase().contains("text/html")) {
                var html = String(rawBytes, StandardCharsets.UTF_8)
                val baseTag = "<base href=\"/proxy/$port/\">"
                if (!html.contains("<base ", ignoreCase = true)) {
                    html = if (html.contains("<head>", ignoreCase = true)) {
                        html.replaceFirst(Regex("<head>", RegexOption.IGNORE_CASE), "<head>$baseTag")
                    } else {
                        baseTag + html
                    }
                }
                html.toByteArray(StandardCharsets.UTF_8)
            } else rawBytes
            HttpResp(st, ct, outBytes)
        } catch (e: Exception) {
            jsonResp(502, JSONObject().put("error", e.message ?: "proxy error").toString())
        }
    }

    private fun parseQuery(query: String): Map<String, String> {
        if (query.isBlank()) return emptyMap()
        return query.split("&").mapNotNull { pair ->
            val idx = pair.indexOf('=')
            if (idx <= 0) null
            else URLDecoder.decode(pair.substring(0, idx), "UTF-8") to URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
        }.toMap()
    }

    private fun readUntilHeadersEnd(input: BufferedInputStream): ByteArray? {
        val baos = ByteArrayOutputStream()
        var state = 0
        while (baos.size() < 16384) {
            val b = input.read()
            if (b < 0) return if (baos.size() > 0) baos.toByteArray() else null
            baos.write(b)
            state = when {
                state == 0 && b == '\r'.code -> 1
                state == 1 && b == '\n'.code -> 2
                state == 2 && b == '\r'.code -> 3
                state == 3 && b == '\n'.code -> return baos.toByteArray()
                b == '\r'.code -> 1
                else -> 0
            }
        }
        return baos.toByteArray()
    }
}

/** Below the range that `notifyUser` assigns, so a repeated offer replaces the previous one. */
private const val PEER_OFFER_NOTIFICATION_ID = 4090

/** True when a peer's app version predates `/ui/apps/receive_handoff` (unknown route or not in its scope list). */
internal fun isAppHandoffUnsupported(status: Int, error: String): Boolean =
    status == 404 || (status == 403 && error == "peer_scope_denied")

/** Resolves the UI language preference (`auto`, `en` or `ja`) the same way the web UI does. */
internal fun handoffReplyLanguage(uiLang: String, systemLanguage: String): String {
    val lang = uiLang.trim().lowercase().takeIf { it == "en" || it == "ja" } ?: systemLanguage.lowercase()
    return if (lang == "ja") "Japanese" else "English"
}

internal fun resolveImportedAppKind(importResult: JSONObject): String {
    val topKind = importResult.optString("kind", "").trim().lowercase()
    if (topKind == "android" || topKind == "web") return topKind
    val manifest = importResult.optJSONObject("manifest")
    val manifestKind = manifest?.optString("kind", "")?.trim()?.lowercase().orEmpty()
    if (manifestKind == "android" || manifestKind == "web") return manifestKind
    val androidObj = importResult.optJSONObject("android") ?: manifest?.optJSONObject("android")
    if (androidObj != null && (androidObj.optString("package_name", "").isNotBlank() || androidObj.optString("apk_path", "").isNotBlank())) {
        return "android"
    }
    return "web"
}

/** Binds to [address] as soon as the port is free. Null when it is not [wanted] any more. */
internal fun bindPersistently(
    wanted: () -> Boolean,
    pauseMs: Long = 250,
    onFirstFailure: (IOException) -> Unit = {},
    address: () -> InetSocketAddress,
): ServerSocket? {
    var failed = false
    while (wanted()) {
        val socket = ServerSocket()
        try {
            socket.reuseAddress = true
            socket.bind(address(), 32)
            return socket
        } catch (e: IOException) {
            socket.close()
            if (!failed) onFirstFailure(e)
            failed = true
            Thread.sleep(pauseMs)
        }
    }
    return null
}

/** Only the Linux of this phone may install: Termux over loopback, or the Linux Terminal VM over its bridge with the token. */
internal fun mayInstallFrom(isLocal: Boolean, fromVm: Boolean, proxiedRemote: Boolean, peerId: String): Boolean =
    (isLocal || fromVm) && !proxiedRemote && peerId.isEmpty()

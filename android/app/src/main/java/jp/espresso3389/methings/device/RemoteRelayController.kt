package jp.espresso3389.methings.device

import android.content.Context
import android.util.Base64
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pure-Android native Remote Relay & Rescue Bridge over OkHttp WebSocket.
 *
 * - Zero external binaries, zero dependency on Termux or Android Linux Terminal (AVF).
 * - OFF by default. When enabled, opens an outbound WebSocket to `wss://methings.org/r/<sid>/ws`
 *   and proxies authenticated HTTPS requests from PC browsers or external AI agents directly to
 *   me.things' local HTTP server (`127.0.0.1:33390`).
 * - Automatically expires after `ttlMinutes` (default 30 min) or immediately when turned OFF.
 */
class RemoteRelayController(private val context: Context) {

    companion object {
        private const val RELAY_BASE_HTTPS = "https://methings.org"
        private const val RELAY_BASE_WSS = "wss://methings.org"
        private const val LOCAL_BASE = "http://127.0.0.1:33390"
        private const val MAX_BODY_BYTES = 8 * 1024 * 1024
        private val HEX = "0123456789abcdef".toCharArray()
    }

    private val lock = Any()
    private val rng = SecureRandom()

    private val wsClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private val localClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(55, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .followRedirects(false)
        .build()

    private val exec = Executors.newScheduledThreadPool(3) { r ->
        Thread(r, "methings-relay").apply { isDaemon = true }
    }

    @Volatile private var enabled: Boolean = false
    @Volatile private var connected: Boolean = false
    @Volatile private var sessionId: String = ""
    @Volatile private var deviceKey: String = ""
    @Volatile private var clientKey: String = ""
    @Volatile private var expiresAtMs: Long = 0L
    @Volatile private var statusText: String = ""
    @Volatile private var errorText: String = ""
    private val reqCount = AtomicInteger(0)

    private var activeWs: WebSocket? = null
    private var heartbeatTask: ScheduledFuture<*>? = null
    private var reconnectTask: ScheduledFuture<*>? = null

    private fun randomHex(len: Int): String {
        val bytes = ByteArray((len + 1) / 2)
        rng.nextBytes(bytes)
        val sb = StringBuilder(len)
        for (b in bytes) {
            val v = b.toInt() and 0xff
            sb.append(HEX[v ushr 4])
            if (sb.length < len) sb.append(HEX[v and 0x0f])
        }
        return sb.toString()
    }

    fun isEnabled(): Boolean = enabled
    fun isConnected(): Boolean = enabled && connected

    fun start(ttlMinutes: Int = 30): JSONObject {
        val clampedTtl = ttlMinutes.coerceIn(5, 180)
        synchronized(lock) {
            stopLocked(clearKeys = true)
            sessionId = randomHex(12)
            deviceKey = randomHex(32)
            clientKey = randomHex(32)
            expiresAtMs = System.currentTimeMillis() + clampedTtl * 60_000L
            enabled = true
            connected = false
            reqCount.set(0)
            errorText = ""
            statusText = "methings.org へ接続中..."
            connectLocked()
            heartbeatTask = exec.scheduleWithFixedDelay({
                runCatching { tickHeartbeat() }
            }, 20L, 20L, TimeUnit.SECONDS)
        }
        return getStatusJson()
    }

    fun stop(): JSONObject {
        synchronized(lock) {
            stopLocked(clearKeys = true)
            statusText = ""
            errorText = ""
        }
        return getStatusJson()
    }

    private fun stopLocked(clearKeys: Boolean) {
        enabled = false
        connected = false
        heartbeatTask?.cancel(false)
        heartbeatTask = null
        reconnectTask?.cancel(false)
        reconnectTask = null
        runCatching { activeWs?.close(1000, "stopped") }
        activeWs = null
        if (clearKeys) {
            sessionId = ""
            deviceKey = ""
            clientKey = ""
            expiresAtMs = 0L
        }
    }

    private fun tickHeartbeat() {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            if (!enabled) return
            if (expiresAtMs > 0L && now >= expiresAtMs) {
                stopLocked(clearKeys = true)
                statusText = "有効期限切れのため自動切断しました。"
                return
            }
            val ws = activeWs
            if (ws != null && connected) {
                ws.send("""{"type":"ping"}""")
            }
        }
    }

    private fun connectLocked() {
        if (!enabled || sessionId.isEmpty()) return
        val wsUrl = "$RELAY_BASE_WSS/r/$sessionId/ws?dk=$deviceKey&ck=$clientKey"
        val req = Request.Builder().url(wsUrl).build()
        val mySid = sessionId
        activeWs = wsClient.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                synchronized(lock) {
                    if (!enabled || sessionId != mySid) {
                        webSocket.close(1000, "stale")
                        return
                    }
                    connected = true
                    errorText = ""
                    statusText = "接続中 (methings.org)"
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                exec.execute { handleWsMessage(webSocket, text) }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                onSocketDown(mySid, if (reason.isNotBlank()) "切断: $reason ($code)" else "")
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val httpInfo = response?.let { "HTTP ${it.code}" } ?: ""
                val msg = listOf(httpInfo, t.message.orEmpty()).filter { it.isNotBlank() }.joinToString(": ")
                onSocketDown(mySid, msg.ifBlank { "接続エラー" })
            }
        })
    }

    private fun onSocketDown(sid: String, err: String) {
        synchronized(lock) {
            if (!enabled || sessionId != sid) return
            connected = false
            activeWs = null
            if (System.currentTimeMillis() >= expiresAtMs) {
                stopLocked(clearKeys = true)
                statusText = "有効期限切れのため自動切断しました。"
                return
            }
            errorText = err
            statusText = "再接続中..."
            reconnectTask?.cancel(false)
            reconnectTask = exec.schedule({
                synchronized(lock) {
                    if (enabled && sessionId == sid && activeWs == null) {
                        connectLocked()
                    }
                }
            }, 3L, TimeUnit.SECONDS)
        }
    }

    private fun handleWsMessage(ws: WebSocket, text: String) {
        val msg = runCatching { JSONObject(text) }.getOrNull() ?: return
        if (msg.optString("type") != "http_req") return
        val id = msg.optString("id", "")
        if (id.isEmpty()) return
        reqCount.incrementAndGet()

        val method = msg.optString("method", "GET").uppercase()
        val path = msg.optString("path", "/").let { if (it.startsWith("/")) it else "/$it" }
        val query = msg.optString("query", "")
        val targetUrl = if (query.isNotEmpty()) "$LOCAL_BASE$path?$query" else "$LOCAL_BASE$path"

        val resJson = try {
            val reqBuilder = Request.Builder().url(targetUrl)
            val hdrObj = msg.optJSONObject("headers")
            if (hdrObj != null) {
                val keys = hdrObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = hdrObj.optString(k, "")
                    if (k.equals("host", true) || k.equals("content-length", true) || k.equals("connection", true)) continue
                    if (v.isNotEmpty()) reqBuilder.header(k, v)
                }
            }
            val bodyB64 = msg.optString("body_b64", "")
            val ct = hdrObj?.optString("content-type", "")?.takeIf { it.isNotBlank() }
            if (method == "GET" || method == "HEAD") {
                reqBuilder.method(method, null)
            } else {
                val bytes = if (bodyB64.isNotEmpty()) Base64.decode(bodyB64, Base64.DEFAULT) else ByteArray(0)
                reqBuilder.method(method, bytes.toRequestBody(ct?.toMediaTypeOrNull()))
            }

            localClient.newCall(reqBuilder.build()).execute().use { resp ->
                val rawBytes = resp.body?.bytes() ?: ByteArray(0)
                val outBytes = if (rawBytes.size > MAX_BODY_BYTES) rawBytes.copyOf(MAX_BODY_BYTES) else rawBytes
                val outHeaders = JSONObject()
                for (name in resp.headers.names()) {
                    if (name.equals("content-length", true) || name.equals("transfer-encoding", true)) continue
                    val vals = resp.headers.values(name)
                    if (vals.size == 1) {
                        outHeaders.put(name, vals[0])
                    } else if (vals.size > 1) {
                        val arr = org.json.JSONArray()
                        vals.forEach { arr.put(it) }
                        outHeaders.put(name, arr)
                    }
                }
                JSONObject().apply {
                    put("type", "http_res")
                    put("id", id)
                    put("status", resp.code)
                    put("headers", outHeaders)
                    put("body_b64", Base64.encodeToString(outBytes, Base64.NO_WRAP))
                }
            }
        } catch (e: Exception) {
            val errBody = JSONObject().put("error", e.message ?: "local_proxy_failed").toString()
            JSONObject().apply {
                put("type", "http_res")
                put("id", id)
                put("status", 502)
                put("headers", JSONObject().put("content-type", "application/json; charset=utf-8"))
                put("body_b64", Base64.encodeToString(errBody.toByteArray(Charsets.UTF_8), Base64.NO_WRAP))
            }
        }
        runCatching { ws.send(resJson.toString()) }
    }

    fun getStatusJson(accessToken: String? = null): JSONObject {
        val now = System.currentTimeMillis()
        val remSec = if (enabled && expiresAtMs > now) ((expiresAtMs - now) / 1000L).toInt() else 0
        val url = if (enabled && sessionId.isNotEmpty() && clientKey.isNotEmpty()) {
            val tokPart = if (!accessToken.isNullOrBlank()) "&token=$accessToken" else ""
            "$RELAY_BASE_HTTPS/r/$sessionId/?k=$clientKey$tokPart"
        } else {
            ""
        }
        return JSONObject().apply {
            put("enabled", enabled)
            put("connected", enabled && connected)
            put("session_id", sessionId)
            put("url", url)
            put("expires_at_ms", expiresAtMs)
            put("remaining_sec", remSec)
            put("req_count", reqCount.get())
            put("status_text", statusText)
            put("error", errorText)
        }
    }
}

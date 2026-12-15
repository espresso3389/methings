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
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Pure-Android Zero-Knowledge E2EE Remote Relay & Rescue Bridge over OkHttp WebSocket.
 *
 * - Zero external binaries, zero dependency on Termux or Android Linux Terminal (AVF).
 * - OFF by default. When enabled, opens an outbound WebSocket to `wss://methings.org/r/<sid>/ws?dk=...`.
 * - Generates a fresh 256-bit AES-GCM key (`e2eeKey`) that is NEVER sent to Cloudflare; it is placed
 *   strictly in the URL `#fragment` (`https://methings.org/r/<sid>/#k=<b64url>&t=<appToken>`).
 * - All requests and responses are encrypted end-to-end with AES-256-GCM (96-bit random IV,
 *   128-bit auth tag, AAD = sessionId). Tampered or unauthenticated packets are rejected on-device.
 * - Automatically expires after `ttlMinutes` (default 30 min) or immediately when turned OFF.
 */
data class RelayPeerAuth(
    val keyBytes: ByteArray,
    val peerId: String,
    val peerName: String,
    val scope: String,
    val isInvite: Boolean = false,
)

data class E2eeEnvelopeResult(
    val ok: Boolean,
    val httpStatus: Int,
    val ivB64: String = "",
    val ctB64: String = "",
    val error: String = "",
)

class RemoteRelayController(private val context: Context) {

    companion object {
        const val RELAY_BASE_HTTPS = "https://methings.org"
        private const val RELAY_BASE_WSS = "wss://methings.org"
        private const val LOCAL_BASE = "http://127.0.0.1:33390"
        private const val MAX_BODY_BYTES = 8 * 1024 * 1024
        private val HEX = "0123456789abcdef".toCharArray()

        internal fun decryptEnvelope(sid: String, keyBytes: ByteArray, ivB64: String, ctB64: String): JSONObject {
            val iv = Base64.decode(ivB64, Base64.DEFAULT)
            val ct = Base64.decode(ctB64, Base64.DEFAULT)
            require(iv.size == 12 && ct.size >= 16) { "invalid_iv_or_ct" }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv))
            cipher.updateAAD(sid.toByteArray(StandardCharsets.UTF_8))
            val pt = cipher.doFinal(ct)
            return JSONObject(String(pt, StandardCharsets.UTF_8))
        }

        internal fun encryptEnvelope(
            rng: SecureRandom,
            sid: String,
            keyBytes: ByteArray,
            payload: JSONObject,
        ): Pair<String, String> {
            val iv = ByteArray(12)
            rng.nextBytes(iv)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv))
            cipher.updateAAD(sid.toByteArray(StandardCharsets.UTF_8))
            val ct = cipher.doFinal(payload.toString().toByteArray(StandardCharsets.UTF_8))
            val ivB64 = Base64.encodeToString(iv, Base64.NO_WRAP)
            val ctB64 = Base64.encodeToString(ct, Base64.NO_WRAP)
            return ivB64 to ctB64
        }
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
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .followRedirects(false)
        .build()

    private val prefs = context.getSharedPreferences("remote_relay_prefs", Context.MODE_PRIVATE)
    private val exec = Executors.newScheduledThreadPool(3) { r ->
        Thread(r, "methings-e2ee-relay").apply { isDaemon = true }
    }

    @Volatile private var enabled: Boolean = false
    @Volatile private var peerStandbyNeeded: Boolean = false
    @Volatile private var connected: Boolean = false
    @Volatile private var sessionId: String = ""
    @Volatile private var deviceKey: String = ""
    @Volatile private var e2eeKeyBytes: ByteArray? = null
    @Volatile private var e2eeKeyB64Url: String = ""
    @Volatile private var expiresAtMs: Long = 0L
    @Volatile private var statusText: String = ""
    @Volatile private var errorText: String = ""
    private val reqCount = AtomicInteger(0)

    @Volatile var peerKeyResolver: ((kid: String) -> RelayPeerAuth?)? = null
    @Volatile var localAuthTokenProvider: (() -> String)? = null
    @Volatile var onPeerRequestAudited: ((peerId: String, peerName: String, method: String, path: String, status: Int) -> Unit)? = null
    @Volatile var onMeshConnected: (() -> Unit)? = null
    @Volatile var onGitHubWakeup: ((repo: String, issueNumber: Int) -> Unit)? = null

    private val wsDesired: Boolean get() = enabled || peerStandbyNeeded

    private var activeWs: WebSocket? = null
    private var heartbeatTask: ScheduledFuture<*>? = null
    private var reconnectTask: ScheduledFuture<*>? = null
    private var reconnectAttempt: Int = 0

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

    private fun generateE2eeKey(): Pair<ByteArray, String> {
        val raw = ByteArray(32) // 256-bit AES key
        rng.nextBytes(raw)
        val b64Url = Base64.encodeToString(raw, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
        return raw to b64Url
    }

    private fun decryptEnvelope(sid: String, keyBytes: ByteArray, ivB64: String, ctB64: String): JSONObject =
        Companion.decryptEnvelope(sid, keyBytes, ivB64, ctB64)

    private fun encryptEnvelope(sid: String, keyBytes: ByteArray, payload: JSONObject): Pair<String, String> =
        Companion.encryptEnvelope(rng, sid, keyBytes, payload)

    fun isEnabled(): Boolean = enabled
    fun isConnected(): Boolean = enabled && connected
    fun isMeshConnected(): Boolean = wsDesired && connected
    fun getMeshError(): String = errorText

    private fun ensureIdentityLocked() {
        if (sessionId.isEmpty()) {
            sessionId = prefs.getString("session_id", "")?.trim().orEmpty().ifEmpty { randomHex(16) }
        }
        if (deviceKey.isEmpty()) {
            deviceKey = prefs.getString("device_key", "")?.trim().orEmpty().ifEmpty { randomHex(32) }
        }
    }

    fun ensureMeshSessionId(): String {
        synchronized(lock) {
            ensureIdentityLocked()
            saveStateLocked()
            return sessionId
        }
    }

    fun setPeerStandbyNeeded(needed: Boolean) {
        synchronized(lock) {
            peerStandbyNeeded = needed
            if (needed) {
                ensureIdentityLocked()
                saveStateLocked()
                if (activeWs == null) {
                    errorText = ""
                    if (!enabled) statusText = "Peer Mesh 待機接続中..."
                    connectLocked()
                }
                ensureHeartbeatLocked()
            } else if (!enabled) {
                closeSocketLocked()
                statusText = ""
                errorText = ""
            }
        }
    }

    private fun ensureHeartbeatLocked() {
        if (heartbeatTask == null || heartbeatTask?.isCancelled == true) {
            heartbeatTask = exec.scheduleWithFixedDelay({
                runCatching { tickHeartbeat() }
            }, 20L, 20L, TimeUnit.SECONDS)
        }
    }

    fun start(ttlMinutes: Int = 30): JSONObject {
        val unlimited = ttlMinutes <= 0
        val clampedTtl = if (unlimited) 0 else ttlMinutes.coerceIn(5, 1440)
        synchronized(lock) {
            ensureIdentityLocked()
            val (rawKey, b64Key) = generateE2eeKey()
            e2eeKeyBytes = rawKey
            e2eeKeyB64Url = b64Key
            expiresAtMs = if (unlimited) 0L else System.currentTimeMillis() + clampedTtl * 60_000L
            enabled = true
            reqCount.set(0)
            errorText = ""
            if (activeWs == null) {
                connected = false
                statusText = "methings.org (E2EE) へ接続中..."
                connectLocked()
            } else if (connected) {
                statusText = "E2EE 接続中 (AES-256-GCM)"
            }
            saveStateLocked()
            ensureHeartbeatLocked()
        }
        return getStatusJson()
    }

    fun restoreIfActive() {
        synchronized(lock) {
            val savedSid = prefs.getString("session_id", "")?.trim().orEmpty()
            val savedDk = prefs.getString("device_key", "")?.trim().orEmpty()
            if (savedSid.isNotEmpty() && savedDk.isNotEmpty()) {
                sessionId = savedSid
                deviceKey = savedDk
            }
            if (!enabled && prefs.getBoolean("enabled", false)) {
                val savedKeyB64 = prefs.getString("e2ee_key", "")?.trim().orEmpty()
                val savedExp = prefs.getLong("expires_at_ms", 0L)
                val expired = savedExp > 0L && System.currentTimeMillis() >= savedExp
                val rawKey = if (!expired && savedKeyB64.isNotEmpty()) {
                    runCatching {
                        Base64.decode(savedKeyB64, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
                    }.getOrNull()?.takeIf { it.size == 32 }
                } else null
                if (rawKey != null && sessionId.isNotEmpty() && deviceKey.isNotEmpty()) {
                    e2eeKeyBytes = rawKey
                    e2eeKeyB64Url = savedKeyB64
                    expiresAtMs = savedExp
                    enabled = true
                    statusText = "methings.org (E2EE) へ再接続中..."
                } else {
                    clearBrowserStateLocked()
                }
            }
            if (wsDesired && sessionId.isNotEmpty() && deviceKey.isNotEmpty() && activeWs == null) {
                connected = false
                errorText = ""
                connectLocked()
                ensureHeartbeatLocked()
            }
        }
    }

    private fun saveStateLocked() {
        prefs.edit()
            .putBoolean("enabled", enabled)
            .putString("session_id", sessionId)
            .putString("device_key", deviceKey)
            .putString("e2ee_key", e2eeKeyB64Url)
            .putLong("expires_at_ms", expiresAtMs)
            .commit()
    }

    private fun clearBrowserStateLocked() {
        enabled = false
        e2eeKeyBytes = null
        e2eeKeyB64Url = ""
        expiresAtMs = 0L
        saveStateLocked()
    }

    fun extend(addMinutes: Int = 60, setUnlimited: Boolean = false): JSONObject {
        synchronized(lock) {
            if (!enabled) return getStatusJson()
            if (setUnlimited) {
                expiresAtMs = 0L
            } else {
                val base = maxOf(System.currentTimeMillis(), expiresAtMs)
                expiresAtMs = base + addMinutes.coerceIn(5, 1440) * 60_000L
            }
            saveStateLocked()
        }
        return getStatusJson()
    }

    fun stop(): JSONObject {
        synchronized(lock) {
            clearBrowserStateLocked()
            if (!peerStandbyNeeded) {
                closeSocketLocked()
                statusText = ""
                errorText = ""
            }
        }
        return getStatusJson()
    }

    private fun closeSocketLocked() {
        connected = false
        heartbeatTask?.cancel(false)
        heartbeatTask = null
        reconnectTask?.cancel(false)
        reconnectTask = null
        reconnectAttempt = 0
        runCatching { activeWs?.close(1000, "stopped") }
        activeWs = null
    }

    private fun tickHeartbeat() {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            if (enabled && expiresAtMs > 0L && now >= expiresAtMs) {
                clearBrowserStateLocked()
                if (!peerStandbyNeeded) {
                    closeSocketLocked()
                    statusText = "有効期限切れのため自動切断しました。"
                }
                return
            }
            // OkHttp pingInterval(20s) handles WebSocket protocol-level keepalive
            // without consuming Cloudflare Durable Object application message quota.
        }
    }

    private fun connectLocked() {
        if (!wsDesired || sessionId.isEmpty()) return
        // Notice: e2eeKey is NEVER sent to Cloudflare Worker; only deviceKey for uplink auth.
        val wsUrl = "$RELAY_BASE_WSS/r/$sessionId/ws?dk=$deviceKey"
        val req = Request.Builder().url(wsUrl).build()
        val mySid = sessionId
        activeWs = wsClient.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                synchronized(lock) {
                    if (!wsDesired || sessionId != mySid) {
                        webSocket.close(1000, "stale")
                        return
                    }
                    connected = true
                    reconnectAttempt = 0
                    errorText = ""
                    statusText = "E2EE 接続中 (AES-256-GCM)"
                }
                exec.execute { runCatching { onMeshConnected?.invoke() } }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                exec.execute { handleWsMessage(webSocket, mySid, text) }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                onSocketDown(mySid, if (reason.isNotBlank()) "切断: $reason ($code)" else "")
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val code = response?.code ?: 0
                val errBody = runCatching { response?.body?.string().orEmpty() }.getOrDefault("")
                val isQuota = code == 503 && errBody.contains("relay_quota_exceeded")
                val httpInfo = if (code > 0) "HTTP $code" else ""
                val msg = if (isQuota) {
                    "Cloudflare Durable Objects の日次上限に到達 (UTC 0:00 リセット待ち)"
                } else {
                    listOf(httpInfo, t.message.orEmpty()).filter { it.isNotBlank() }.joinToString(": ")
                }
                val isServerError = code >= 500 || isQuota
                onSocketDown(mySid, msg.ifBlank { "接続エラー" }, serverError = isServerError)
            }
        })
    }

    private fun onSocketDown(sid: String, err: String, serverError: Boolean = false) {
        synchronized(lock) {
            if (!wsDesired || sessionId != sid) return
            connected = false
            activeWs = null
            if (enabled && expiresAtMs > 0L && System.currentTimeMillis() >= expiresAtMs) {
                clearBrowserStateLocked()
                if (!peerStandbyNeeded) {
                    closeSocketLocked()
                    statusText = "有効期限切れのため自動切断しました。"
                    return
                }
            }
            val attempt = reconnectAttempt++
            val delaySec = if (serverError) {
                minOf(300L, 60L shl minOf(attempt, 3))
            } else {
                minOf(60L, 3L shl minOf(attempt, 5))
            }
            errorText = err
            statusText = "再接続待機中 (${delaySec}秒後)..."
            reconnectTask?.cancel(false)
            reconnectTask = exec.schedule({
                synchronized(lock) {
                    if (wsDesired && sessionId == sid && activeWs == null) {
                        connectLocked()
                    }
                }
            }, delaySec, TimeUnit.SECONDS)
        }
    }

    /**
     * Requests a short, opaque, HMAC-signed `mt1.<payload>.<sig>` notification token from the
     * Cloudflare Worker so GitHub Issues can route Signal-Only Wakeups without exposing
     * `relaySid` or E2EE keys.
     */
    fun requestSignedNotifyToken(
        githubUser: String,
        handle: String,
        sessionId: String,
    ): String? {
        val mySid: String
        val dk: String
        synchronized(lock) {
            ensureIdentityLocked()
            saveStateLocked()
            mySid = this.sessionId
            dk = this.deviceKey
        }
        if (mySid.isBlank() || dk.isBlank()) return null
        val url = "$RELAY_BASE_HTTPS/r/$mySid/notify/token?dk=${java.net.URLEncoder.encode(dk, "UTF-8")}"
        val payload = JSONObject().apply {
            put("gh", githubUser.trim())
            put("h", handle.trim().removePrefix("@"))
            put("s", sessionId.trim())
        }
        return runCatching {
            val req = Request.Builder()
                .url(url)
                .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaTypeOrNull()))
                .build()
            localClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val j = JSONObject(resp.body?.string().orEmpty())
                j.optString("token", "").trim().takeIf { it.startsWith("mt1.") }
            }
        }.getOrNull()
    }

    private fun handleWsMessage(ws: WebSocket, sid: String, text: String) {
        val msg = runCatching { JSONObject(text) }.getOrNull() ?: return
        val type = msg.optString("type")
        if (type == "github_wakeup") {
            val repo = msg.optString("repo", "").trim()
            val issue = msg.optInt("issue", 0)
            if (repo.isNotEmpty() && issue > 0) {
                runCatching { onGitHubWakeup?.invoke(repo, issue) }
            }
            return
        }
        if (type != "e2ee_req") return
        val id = msg.optString("id", "")
        if (id.isEmpty()) return

        val res = handleIncomingE2eeEnvelope(
            sid = sid,
            kid = msg.optString("kid", ""),
            ivB64 = msg.optString("iv", ""),
            ctB64 = msg.optString("ct", ""),
            allowBrowserSession = true,
        )
        runCatching {
            if (res.ok) {
                ws.send(
                    JSONObject()
                        .put("type", "e2ee_res")
                        .put("id", id)
                        .put("iv", res.ivB64)
                        .put("ct", res.ctB64)
                        .toString()
                )
            } else {
                ws.send(
                    JSONObject()
                        .put("type", "e2ee_err")
                        .put("id", id)
                        .put("status", res.httpStatus)
                        .put("error", res.error)
                        .toString()
                )
            }
        }
    }

    /**
     * Decrypts an incoming AES-256-GCM E2EE envelope, enforces peer/invite scopes,
     * forwards the inner HTTP request to the loopback bridge (127.0.0.1:33390),
     * and returns the encrypted response envelope. Shared by both the Cloudflare
     * WebSocket relay uplink and the optional same-LAN E2EE listener.
     */
    fun handleIncomingE2eeEnvelope(
        sid: String,
        kid: String,
        ivB64: String,
        ctB64: String,
        allowBrowserSession: Boolean = true,
    ): E2eeEnvelopeResult {
        val cleanKid = kid.trim()
        val peerAuth: RelayPeerAuth? = if (cleanKid.isNotEmpty()) peerKeyResolver?.invoke(cleanKid) else null
        val keyBytes = if (cleanKid.isNotEmpty()) {
            peerAuth?.keyBytes
        } else {
            if (allowBrowserSession && enabled) e2eeKeyBytes else null
        }
        if (keyBytes == null || sessionId != sid) {
            val errCode = if (cleanKid.isNotEmpty()) "unknown_peer_key" else "session_closed"
            return E2eeEnvelopeResult(ok = false, httpStatus = 403, error = errCode)
        }

        val plainReq = try {
            decryptEnvelope(sid, keyBytes, ivB64, ctB64)
        } catch (_: Exception) {
            return E2eeEnvelopeResult(ok = false, httpStatus = 403, error = "e2ee_decrypt_failed")
        }

        reqCount.incrementAndGet()

        val method = plainReq.optString("method", "GET").uppercase()
        val path = plainReq.optString("path", "/").let { if (it.startsWith("/")) it else "/$it" }
        val query = plainReq.optString("query", "")

        // Strictly confine one-time invite keys to POST /peers/handshake and /peers/handshake_status only
        if (peerAuth?.isInvite == true && !(method == "POST" && (path == "/peers/handshake" || path == "/peers/handshake_status"))) {
            val errBody = JSONObject().put("ok", false).put("error", "invite_path_forbidden").toString()
            val forbiddenRes = JSONObject().apply {
                put("status", 403)
                put("headers", JSONObject().put("content-type", "application/json; charset=utf-8"))
                put("body_b64", Base64.encodeToString(errBody.toByteArray(Charsets.UTF_8), Base64.NO_WRAP))
            }
            return try {
                val (outIv, outCt) = encryptEnvelope(sid, keyBytes, forbiddenRes)
                E2eeEnvelopeResult(ok = true, httpStatus = 200, ivB64 = outIv, ctB64 = outCt)
            } catch (e: Exception) {
                E2eeEnvelopeResult(ok = false, httpStatus = 500, error = e.message ?: "encrypt_failed")
            }
        }

        val targetUrl = if (query.isNotEmpty()) "$LOCAL_BASE$path?$query" else "$LOCAL_BASE$path"

        val plainRes = try {
            val reqBuilder = Request.Builder().url(targetUrl)
            val hdrObj = plainReq.optJSONObject("headers")
            if (hdrObj != null) {
                val keys = hdrObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = hdrObj.optString(k, "")
                    if (k.equals("host", true) || k.equals("content-length", true) || k.equals("connection", true) ||
                        k.equals("x-methings-remote-relay", true) || k.startsWith("x-methings-peer-", ignoreCase = true)
                    ) continue
                    if (peerAuth != null && k.equals("authorization", true)) continue
                    if (v.isNotEmpty()) reqBuilder.header(k, v)
                }
            }
            reqBuilder.header("X-Methings-Remote-Relay", "1")
            if (peerAuth != null) {
                reqBuilder.header("X-Methings-Peer-Id", peerAuth.peerId)
                reqBuilder.header("X-Methings-Peer-Name", peerAuth.peerName)
                reqBuilder.header("X-Methings-Peer-Scope", peerAuth.scope)
                reqBuilder.header("X-Methings-Peer-Kid", cleanKid)
                val localTok = localAuthTokenProvider?.invoke().orEmpty()
                if (localTok.isNotEmpty()) {
                    reqBuilder.header("Authorization", "Bearer $localTok")
                }
            }
            val bodyB64 = plainReq.optString("body_b64", "")
            val ct = hdrObj?.optString("content-type", "")?.takeIf { it.isNotBlank() }
            if (method == "GET" || method == "HEAD") {
                reqBuilder.method(method, null)
            } else {
                val bytes = if (bodyB64.isNotEmpty()) Base64.decode(bodyB64, Base64.DEFAULT) else ByteArray(0)
                reqBuilder.method(method, bytes.toRequestBody(ct?.toMediaTypeOrNull()))
            }

            localClient.newCall(reqBuilder.build()).execute().use { resp ->
                if (peerAuth != null && !peerAuth.isInvite) {
                    runCatching { onPeerRequestAudited?.invoke(peerAuth.peerId, peerAuth.peerName, method, path, resp.code) }
                }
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
                    put("status", resp.code)
                    put("headers", outHeaders)
                    put("body_b64", Base64.encodeToString(outBytes, Base64.NO_WRAP))
                }
            }
        } catch (e: Exception) {
            val errBody = JSONObject().put("error", e.message ?: "local_proxy_failed").toString()
            JSONObject().apply {
                put("status", 502)
                put("headers", JSONObject().put("content-type", "application/json; charset=utf-8"))
                put("body_b64", Base64.encodeToString(errBody.toByteArray(Charsets.UTF_8), Base64.NO_WRAP))
            }
        }

        return try {
            val (outIv, outCt) = encryptEnvelope(sid, keyBytes, plainRes)
            E2eeEnvelopeResult(ok = true, httpStatus = 200, ivB64 = outIv, ctB64 = outCt)
        } catch (e: Exception) {
            E2eeEnvelopeResult(ok = false, httpStatus = 500, error = e.message ?: "encrypt_failed")
        }
    }

    fun getStatusJson(accessToken: String? = null): JSONObject {
        val now = System.currentTimeMillis()
        val remSec = if (enabled && expiresAtMs > now) ((expiresAtMs - now) / 1000L).toInt() else 0
        val url = if (enabled && sessionId.isNotEmpty() && e2eeKeyB64Url.isNotEmpty()) {
            val tokPart = if (!accessToken.isNullOrBlank()) "&t=$accessToken" else ""
            "$RELAY_BASE_HTTPS/r/$sessionId/#k=$e2eeKeyB64Url$tokPart"
        } else {
            ""
        }
        return JSONObject().apply {
            put("enabled", enabled)
            put("connected", enabled && connected)
            put("mesh_connected", peerStandbyNeeded && connected)
            put("e2ee", true)
            put("unlimited", enabled && expiresAtMs == 0L)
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

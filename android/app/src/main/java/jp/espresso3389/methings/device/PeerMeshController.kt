package jp.espresso3389.methings.device

import android.content.Context
import android.graphics.BitmapFactory
import android.os.Build
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

data class PairedPeer(
    val id: String,
    val name: String,
    val handle: String = "",
    val model: String = "",
    val relaySid: String,
    val outgoingKid: String,
    val outgoingKeyB64: String,
    val incomingKid: String,
    val incomingKeyB64: String,
    val scope: String = PeerMeshController.SCOPE_SAFE, // full | safe | chat_only
    val pairedAtMs: Long = System.currentTimeMillis(),
    val lastSeenMs: Long = 0L,
    val lastOnline: Boolean? = null,
    val lastBatteryPct: Int? = null,
    val lastAppVersion: String = "",
    val lastVia: String = "",
    val customNameOverride: Boolean = false,
    val customHandleOverride: Boolean = false,
) {
    val effectiveHandle: String
        get() = handle.ifBlank { PeerMeshController.sanitizeHandle(name, fallbackId = id) }

    fun toPublicJson(lanAvailable: Boolean = false): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("handle", effectiveHandle)
        put("model", model)
        put("scope", scope)
        put("paired_at_ms", pairedAtMs)
        put("last_seen_ms", lastSeenMs)
        if (lastOnline != null) put("online", lastOnline)
        if (lastBatteryPct != null) put("battery_pct", lastBatteryPct)
        if (lastAppVersion.isNotEmpty()) put("app_version", lastAppVersion)
        if (lastVia.isNotEmpty()) put("via", lastVia)
        put("lan_available", lanAvailable)
    }

    internal fun toStorageJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("handle", effectiveHandle)
        put("model", model)
        put("relaySid", relaySid)
        put("outgoingKid", outgoingKid)
        put("outgoingKeyB64", outgoingKeyB64)
        put("incomingKid", incomingKid)
        put("incomingKeyB64", incomingKeyB64)
        put("scope", scope)
        put("pairedAtMs", pairedAtMs)
        put("lastSeenMs", lastSeenMs)
        if (lastAppVersion.isNotEmpty()) put("lastAppVersion", lastAppVersion)
        if (customNameOverride) put("customNameOverride", true)
        if (customHandleOverride) put("customHandleOverride", true)
    }

    companion object {
        internal fun fromStorageJson(o: JSONObject): PairedPeer? {
            val id = o.optString("id", "").trim()
            val name = o.optString("name", "").trim()
            val relaySid = o.optString("relaySid", "").trim()
            val outKid = o.optString("outgoingKid", "").trim()
            val outKey = o.optString("outgoingKeyB64", "").trim()
            val inKid = o.optString("incomingKid", "").trim()
            val inKey = o.optString("incomingKeyB64", "").trim()
            if (id.isEmpty() || name.isEmpty() || relaySid.isEmpty() || outKid.isEmpty() || outKey.isEmpty() || inKid.isEmpty() || inKey.isEmpty()) {
                return null
            }
            val scope = o.optString("scope", PeerMeshController.SCOPE_FULL).let {
                if (it in PeerMeshController.VALID_SCOPES) it else PeerMeshController.SCOPE_FULL
            }
            val storedHandle = o.optString("handle", "").trim()
            val handle = if (storedHandle.isNotEmpty()) {
                PeerMeshController.sanitizeHandle(storedHandle, fallbackId = id)
            } else {
                PeerMeshController.sanitizeHandle(name, fallbackId = id)
            }
            return PairedPeer(
                id = id,
                name = name,
                handle = handle,
                model = o.optString("model", ""),
                relaySid = relaySid,
                outgoingKid = outKid,
                outgoingKeyB64 = outKey,
                incomingKid = inKid,
                incomingKeyB64 = inKey,
                scope = scope,
                pairedAtMs = o.optLong("pairedAtMs", 0L),
                lastSeenMs = o.optLong("lastSeenMs", 0L),
                lastAppVersion = o.optString("lastAppVersion", ""),
                customNameOverride = o.optBoolean("customNameOverride", false),
                customHandleOverride = o.optBoolean("customHandleOverride", false),
            )
        }
    }
}

data class PeerInvite(
    val kid: String,
    val keyB64Url: String,
    val keyBytes: ByteArray,
    val relaySid: String,
    val uri: String,
    val createdAtMs: Long,
    val expiresAtMs: Long,
)

data class ParsedPairInvite(
    val relaySid: String,
    val kid: String,
    val keyBytes: ByteArray,
    val remoteDeviceId: String,
    val remoteName: String,
    val remoteHandle: String,
    val remoteModel: String,
)

data class PeerRpcResponse(
    val status: Int,
    val headers: JSONObject,
    val bodyBytes: ByteArray,
    val via: String = "relay",
) {
    val bodyText: String get() = String(bodyBytes, StandardCharsets.UTF_8)
}

data class PeerAuditEntry(
    val tsMs: Long,
    val peerId: String,
    val peerName: String,
    val method: String,
    val path: String,
    val status: Int,
)

data class PendingPeerApproval(
    val requestId: String,
    val inviteKid: String,
    val inviteKeyBytes: ByteArray,
    val remoteId: String,
    val remoteName: String,
    val remoteHandle: String,
    val remoteModel: String,
    val remoteSid: String,
    val outKid: String,
    val outKeyB64: String,
    val sasCode: String,
    val createdAtMs: Long,
    val expiresAtMs: Long,
)

private data class ResolvedPeerApproval(
    val requestId: String,
    val inviteKid: String,
    val inviteKeyBytes: ByteArray,
    val approved: Boolean,
    val responseJson: JSONObject,
    val expiresAtMs: Long,
)

data class OutgoingPairingState(
    val id: String,
    val remoteName: String,
    val remoteHandle: String,
    val remoteModel: String,
    val sasCode: String,
    val status: String, // pending | approved | rejected | expired | cancelled | error
    val error: String = "",
    val createdAtMs: Long,
    val expiresAtMs: Long,
)

data class PairingInitResult(
    val pending: Boolean,
    val sasCode: String = "",
    val requestId: String = "",
    val remoteName: String = "",
    val remoteHandle: String = "",
    val remoteModel: String = "",
    val peer: PairedPeer? = null,
    internal val completionLatch: CountDownLatch? = null,
    internal val completionResult: AtomicReference<Result<PairedPeer>?>? = null,
)

/**
 * Multi-device Peer Mesh controller built on top of the zero-knowledge E2EE relay.
 *
 * - Each paired device has an independent 256-bit AES-GCM key (`kid`), multiplexed over
 *   the single persistent RelaySession WebSocket without touching browser remote sessions.
 * - One QR scan performs a mutual authenticated E2EE handshake, exchanging independent
 *   per-direction keys and device names.
 * - Devices are addressable by user-editable name (case-insensitive / normalized) or ID,
 *   and can be renamed, scope-limited, or deleted (revoked) individually at any time.
 */
class PeerMeshController internal constructor(
    private val storeFile: File,
    private val localModel: String,
    private val localNameProvider: () -> String,
    private val ensureRelaySid: () -> String,
    private val onStandbyChanged: (Boolean) -> Unit,
    private val isMeshConnectedProvider: () -> Boolean,
    private val meshErrorProvider: () -> String,
    private val e2eeTransport: ((relaySid: String, kid: String, keyBytes: ByteArray, plainReq: JSONObject, timeoutSec: Int) -> PeerRpcResponse)? = null,
    private val pairingPollIntervalMs: Long = 1000L,
    private val relayBaseUrl: String = RemoteRelayController.RELAY_BASE_HTTPS,
    lanEndpointResolverInit: ((relaySid: String) -> Pair<String, Int>?)? = null,
    onLanEndpointFailedInit: ((relaySid: String) -> Unit)? = null,
    onLanStateChangedInit: ((serve: Boolean, discover: Boolean) -> Unit)? = null,
    lanPortProviderInit: (() -> Int)? = null,
    lanDiscoveredCountProviderInit: (() -> Int)? = null,
) {
    @Volatile private var lanTransport: PeerLanTransport? = null
    @Volatile private var lanEndpointResolver: ((relaySid: String) -> Pair<String, Int>?)? = lanEndpointResolverInit
    @Volatile private var onLanEndpointFailed: ((relaySid: String) -> Unit)? = onLanEndpointFailedInit
    @Volatile private var onLanStateChanged: ((serve: Boolean, discover: Boolean) -> Unit)? = onLanStateChangedInit
    @Volatile private var lanPortProvider: (() -> Int)? = lanPortProviderInit
    @Volatile private var lanDiscoveredCountProvider: (() -> Int)? = lanDiscoveredCountProviderInit

    constructor(
        context: Context,
        relay: RemoteRelayController,
        localNameProvider: () -> String,
    ) : this(
        storeFile = File(context.filesDir, "peers_mesh.json"),
        localModel = listOf(Build.MANUFACTURER, Build.MODEL)
            .filter { it.isNotBlank() }
            .distinct()
            .joinToString(" ")
            .ifBlank { Build.MODEL ?: "Android" },
        localNameProvider = localNameProvider,
        ensureRelaySid = { relay.ensureMeshSessionId() },
        onStandbyChanged = { needed -> relay.setPeerStandbyNeeded(needed) },
        isMeshConnectedProvider = { relay.isMeshConnected() },
        meshErrorProvider = { relay.getMeshError() },
    ) {
        relay.peerKeyResolver = { kid -> resolveIncomingKey(kid) }
        relay.onPeerRequestAudited = { peerId, peerName, method, path, status ->
            recordAudit(peerId, peerName, method, path, status)
        }
        relay.onMeshConnected = {
            broadcastLocalProfileToPeers(minIntervalMs = 30_000L, async = true)
        }
        val lan = PeerLanTransport(
            context = context,
            ensureRelaySid = { relay.ensureMeshSessionId() },
            onE2eeEnvelope = { sid, kid, iv, ct ->
                relay.handleIncomingE2eeEnvelope(sid, kid, iv, ct, allowBrowserSession = false)
            },
        )
        lanTransport = lan
        lanEndpointResolver = { sid -> lan.resolveEndpoint(sid) }
        onLanEndpointFailed = { sid -> lan.markFailed(sid) }
        onLanStateChanged = { serve, discover -> lan.syncState(serve, discover) }
        lanPortProvider = { lan.getBoundPort() }
        lanDiscoveredCountProvider = { lan.getDiscoveredCount() }
    }

    companion object {
        const val SCOPE_FULL = "full"
        const val SCOPE_SAFE = "safe"
        const val SCOPE_CHAT_ONLY = "chat_only"
        val VALID_SCOPES = setOf(SCOPE_FULL, SCOPE_SAFE, SCOPE_CHAT_ONLY)

        private const val INVITE_TTL_MS = 5L * 60L * 1000L
        private const val APPROVAL_TTL_MS = 60L * 1000L
        private const val RESOLVED_TTL_MS = 30L * 1000L
        private const val OUTGOING_TERMINAL_TTL_MS = 12L * 1000L
        private const val CHUNK_BYTES = 384 * 1024
        const val APK_CHUNK_PATH = "/peers/app_update/apk"
        private val HEX = "0123456789abcdef".toCharArray()

        private val SAFE_TOOL_PREFIXES = listOf(
            "camera_", "sensor_", "location_", "audio_", "tts_", "battery_",
            "notify_", "status", "device_info", "screen_capture", "slam_state",
            "slam_map", "ar_slam_state", "file_read", "file_list", "attachment_",
            "memory_list", "memory_get", "peer_list", "peer_status", "session_read",
            "storage_health",
        )

        private val BLOCKED_PEER_PATHS = listOf(
            "/ui/relay/", "/ui/remote/", "/ui/peers/", "/ui/app_update/", "/ui/adb/pair", "/ui/adb/config",
            "/peer/",
        )

        fun computePairingSasCode(
            inviteKeyBytes: ByteArray,
            inviterDeviceId: String,
            joinerDeviceId: String,
            joinerReturnKid: String,
        ): String {
            val md = MessageDigest.getInstance("SHA-256")
            md.update(inviteKeyBytes)
            md.update("|".toByteArray(StandardCharsets.UTF_8))
            md.update(inviterDeviceId.toByteArray(StandardCharsets.UTF_8))
            md.update("|".toByteArray(StandardCharsets.UTF_8))
            md.update(joinerDeviceId.toByteArray(StandardCharsets.UTF_8))
            md.update("|".toByteArray(StandardCharsets.UTF_8))
            md.update(joinerReturnKid.toByteArray(StandardCharsets.UTF_8))
            val digest = md.digest()
            val num = (((digest[0].toInt() and 0x7F) shl 24) or
                ((digest[1].toInt() and 0xFF) shl 16) or
                ((digest[2].toInt() and 0xFF) shl 8) or
                (digest[3].toInt() and 0xFF)) % 1_000_000
            val s = String.format(Locale.US, "%06d", num)
            return "${s.substring(0, 3)}-${s.substring(3, 6)}"
        }

        val RESERVED_HANDLES = setOf(
            "user", "dev", "pc", "ext", "agy", "claude", "codex", "all", "me", "system", "assistant",
        )

        private val LEADING_MENTION_RE = Regex("""^@([a-zA-Z0-9][a-zA-Z0-9_-]{0,23})(?:[:：,\s]+(.*)|$)""", RegexOption.DOT_MATCHES_ALL)

        fun normalizeName(raw: String): String =
            raw.lowercase().replace(Regex("[^a-z0-9\\p{L}\\p{N}]"), "")

        fun sanitizeHandle(raw: String, fallbackId: String = ""): String {
            val cleaned = raw.trim().removePrefix("@").lowercase()
                .replace(Regex("\\s+"), "")
                .replace(Regex("[^a-z0-9_-]"), "")
                .trim('_', '-')
                .take(24)
            val suffix = fallbackId.replace(Regex("[^a-zA-Z0-9]"), "").lowercase().takeLast(4).ifEmpty { "01" }
            if (cleaned.length < 2) return "dev_$suffix"
            if (cleaned in RESERVED_HANDLES) return "${cleaned}_$suffix".take(24)
            return cleaned
        }

        fun parsePairInviteUri(rawInput: String): Result<ParsedPairInvite> {
            val trimmed = rawInput.trim()
            val startIdx = trimmed.indexOf("https://methings.org/m/pair")
            if (startIdx < 0) {
                return Result.failure(IllegalArgumentException("Not a valid me.me pairing link"))
            }
            val uriStr = trimmed.substring(startIdx).lineSequence().first().trim()
            val queryStr = when {
                uriStr.startsWith("https://methings.org/m/pair#") -> uriStr.substringAfter("https://methings.org/m/pair#", "")
                uriStr.startsWith("https://methings.org/m/pair/#") -> uriStr.substringAfter("https://methings.org/m/pair/#", "")
                uriStr.startsWith("https://methings.org/m/pair?") -> uriStr.substringAfter("https://methings.org/m/pair?", "").substringBefore('#')
                else -> return Result.failure(IllegalArgumentException("Not a valid me.me pairing link"))
            }
            val params = mutableMapOf<String, String>()
            for (part in queryStr.split('&')) {
                if (part.isBlank()) continue
                val eq = part.indexOf('=')
                if (eq <= 0) continue
                val k = runCatching { URLDecoder.decode(part.substring(0, eq), "UTF-8") }.getOrDefault("")
                val v = runCatching { URLDecoder.decode(part.substring(eq + 1), "UTF-8") }.getOrDefault("")
                if (k.isNotEmpty()) params[k] = v
            }
            val ver = params["v"] ?: ""
            val sid = params["sid"]?.trim().orEmpty()
            val kid = params["kid"]?.trim().orEmpty()
            val kStr = params["k"]?.trim().orEmpty()
            val id = params["id"]?.trim().orEmpty()
            val name = params["name"]?.trim().orEmpty().ifEmpty { "Device" }
            val handle = params["h"]?.trim().orEmpty().ifEmpty { sanitizeHandle(name, fallbackId = id) }
            val model = params["model"]?.trim().orEmpty()
            if (ver != "1" || sid.length < 8 || !kid.startsWith("inv_") || kStr.isEmpty() || id.isEmpty()) {
                return Result.failure(IllegalArgumentException("Incomplete pairing code"))
            }
            val keyBytes = runCatching { Base64.getUrlDecoder().decode(kStr) }.getOrNull()
            if (keyBytes == null || keyBytes.size != 32) {
                return Result.failure(IllegalArgumentException("Invalid pairing encryption key"))
            }
            return Result.success(
                ParsedPairInvite(
                    relaySid = sid,
                    kid = kid,
                    keyBytes = keyBytes,
                    remoteDeviceId = id,
                    remoteName = name,
                    remoteHandle = sanitizeHandle(handle, fallbackId = id),
                    remoteModel = model,
                )
            )
        }

        fun isPeerRequestAllowed(scope: String, method: String, path: String, toolName: String? = null): Boolean {
            if (path == "/peers/ping" || path == "/peers/unpair" || path == "/peers/profile") return true
            if (path == "/peers/app_update/offer") return method.equals("POST", ignoreCase = true) && scope in VALID_SCOPES
            if (path == "/peers/app_update/offer_status") return method.equals("GET", ignoreCase = true) && scope in VALID_SCOPES
            if (path == "/peers/app_update/info" || path == APK_CHUNK_PATH) {
                return method.equals("GET", ignoreCase = true) && (scope == SCOPE_SAFE || scope == SCOPE_FULL)
            }
            if (path == "/peer/chat_state") return method.equals("GET", ignoreCase = true)
            if (path == "/peer/invoke") return method.equals("POST", ignoreCase = true) && scope in VALID_SCOPES
            if (path == "/peer/invoke/status") return method.equals("GET", ignoreCase = true) && scope in VALID_SCOPES
            if (path == "/peer/device_settings") return scope == SCOPE_FULL && method.equals("GET", ignoreCase = true)
            if (scope == SCOPE_FULL && method.equals("POST", ignoreCase = true) && (
                    path == "/ui/app_update/check" ||
                        path == "/ui/app_update/install" ||
                        path == "/ui/app_update/force_install" ||
                        path == "/ui/app_update/reset" ||
                        path == "/ui/app_update/auto"
                    )
            ) return true
            if (BLOCKED_PEER_PATHS.any { path.startsWith(it) }) return false
            val isRemoteChatPath =
                path == "/agent/info" ||
                    path == "/chat" ||
                    path == "/entries" ||
                    path == "/cancel" ||
                    path == "/compact" ||
                    (path == "/sessions" && method.equals("GET", ignoreCase = true)) ||
                    path == "/sessions/new" ||
                    path == "/new_session" ||
                    path == "/sessions/switch" ||
                    path == "/sessions/rename" ||
                    path == "/sessions/search" ||
                    path == "/ui/sessions/handoff_preview" ||
                    path == "/ui/sessions/receive_handoff" ||
                    (path == "/ui/apps/receive_handoff" && method.equals("POST", ignoreCase = true)) ||
                    path == "/ui/cli/select" ||
                    path == "/ui/cli/refresh_models" ||
                    path == "/ui/upload" ||
                    path.startsWith("/files/") ||
                    path == "/entry/image" ||
                    ((path == "/apps" || path.startsWith("/apps/")) && method.equals("GET", ignoreCase = true))
            return when (scope) {
                SCOPE_FULL -> true
                SCOPE_CHAT_ONLY -> isRemoteChatPath
                SCOPE_SAFE -> {
                    when {
                        path == "/tool" -> {
                            val t = (toolName ?: "").lowercase()
                            t.isNotEmpty() && SAFE_TOOL_PREFIXES.any { t.startsWith(it) }
                        }
                        path == "/ui/slam_map.json" && method.equals("GET", ignoreCase = true) -> true
                        path == "/ui/storage/health" && method.equals("GET", ignoreCase = true) -> true
                        path == "/mcp" -> false
                        else -> isRemoteChatPath || path == "/tools"
                    }
                }
                else -> false
            }
        }

        fun encryptEnvelope(rng: SecureRandom, sid: String, keyBytes: ByteArray, payload: JSONObject): Pair<String, String> {
            val iv = ByteArray(12)
            rng.nextBytes(iv)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv))
            cipher.updateAAD(sid.toByteArray(StandardCharsets.UTF_8))
            val ct = cipher.doFinal(payload.toString().toByteArray(StandardCharsets.UTF_8))
            return Base64.getEncoder().encodeToString(iv) to Base64.getEncoder().encodeToString(ct)
        }

        fun decryptEnvelope(sid: String, keyBytes: ByteArray, ivB64: String, ctB64: String): JSONObject {
            val iv = Base64.getDecoder().decode(ivB64)
            val ct = Base64.getDecoder().decode(ctB64)
            require(iv.size == 12 && ct.size >= 16) { "invalid_iv_or_ct" }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv))
            cipher.updateAAD(sid.toByteArray(StandardCharsets.UTF_8))
            val pt = cipher.doFinal(ct)
            return JSONObject(String(pt, StandardCharsets.UTF_8))
        }

        fun decodeQrFromImageBytes(imageBytes: ByteArray): String? {
            if (imageBytes.isEmpty()) return null
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.size, opts)
            if (opts.outWidth <= 0 || opts.outHeight <= 0) return null
            var sample = 1
            while (opts.outWidth / sample > 1400 || opts.outHeight / sample > 1400) sample *= 2
            val decOpts = BitmapFactory.Options().apply { inSampleSize = sample }
            val bmp = BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.size, decOpts) ?: return null
            return try {
                val w = bmp.width
                val h = bmp.height
                val pixels = IntArray(w * h)
                bmp.getPixels(pixels, 0, w, 0, 0, w, h)
                val source = RGBLuminanceSource(w, h, pixels)
                val bitmap = BinaryBitmap(HybridBinarizer(source))
                val hints = mapOf(DecodeHintType.TRY_HARDER to true)
                QRCodeReader().decode(bitmap, hints).text
            } catch (_: Exception) {
                null
            } finally {
                bmp.recycle()
            }
        }
    }

    private val lock = Any()
    private val rng = SecureRandom()
    private val peers = LinkedHashMap<String, PairedPeer>()
    private val auditLog = ArrayDeque<PeerAuditEntry>()

    private var localDeviceId: String = ""
    private var localHandle: String = ""
    @Volatile private var standbyEnabled: Boolean = true
    @Volatile private var lanDirectEnabled: Boolean = true
    @Volatile private var activeInvite: PeerInvite? = null
    @Volatile private var pendingApproval: PendingPeerApproval? = null
    @Volatile private var resolvedApproval: ResolvedPeerApproval? = null
    @Volatile private var outgoingPairing: OutgoingPairingState? = null
    @Volatile private var outgoingCancelFlag: AtomicBoolean? = null
    @Volatile private var lastPairedEvent: Pair<String, Long>? = null // peerName to tsMs
    @Volatile private var lastProfileBroadcastMs: Long = 0L

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(95, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    private val lanHttpClient = OkHttpClient.Builder()
        .connectTimeout(1500, TimeUnit.MILLISECONDS)
        .readTimeout(95, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    init {
        loadFromDisk()
    }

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

    private fun generateKey32(): Pair<ByteArray, String> {
        val raw = ByteArray(32)
        rng.nextBytes(raw)
        val b64Url = Base64.getUrlEncoder().withoutPadding().encodeToString(raw)
        return raw to b64Url
    }

    private fun loadFromDisk() {
        synchronized(lock) {
            if (storeFile.exists()) {
                runCatching {
                    val root = JSONObject(storeFile.readText(StandardCharsets.UTF_8))
                    localDeviceId = root.optString("localDeviceId", "").trim()
                    localHandle = root.optString("localHandle", "").trim()
                    standbyEnabled = root.optBoolean("standbyEnabled", true)
                    lanDirectEnabled = root.optBoolean("lanDirectEnabled", true)
                    val arr = root.optJSONArray("peers")
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val p = PairedPeer.fromStorageJson(arr.getJSONObject(i)) ?: continue
                            val uniqueHandle = ensureUniqueHandleLocked(p.effectiveHandle, excludeId = p.id)
                            peers[p.id] = p.copy(handle = uniqueHandle)
                        }
                    }
                }
            }
            var dirty = false
            if (localDeviceId.isEmpty()) {
                localDeviceId = "d_${randomHex(10)}"
                dirty = true
            }
            if (localHandle.isEmpty()) {
                localHandle = sanitizeHandle(getLocalDisplayName(), fallbackId = localDeviceId)
                dirty = true
            }
            if (dirty) saveToDiskLocked()
        }
    }

    private fun saveToDiskLocked() {
        val root = JSONObject().apply {
            put("schema", "methings.peers.v1")
            put("localDeviceId", localDeviceId)
            put("localHandle", localHandle)
            put("standbyEnabled", standbyEnabled)
            put("lanDirectEnabled", lanDirectEnabled)
            put("peers", JSONArray().apply {
                for (p in peers.values) put(p.toStorageJson())
            })
        }
        storeFile.parentFile?.mkdirs()
        val tmp = File(storeFile.parentFile, "${storeFile.name}.tmp")
        try {
            tmp.outputStream().use {
                it.write(root.toString(2).toByteArray(StandardCharsets.UTF_8))
                it.fd.sync()
            }
            Files.move(tmp.toPath(), storeFile.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            tmp.delete()
        }
    }

    fun getLocalDeviceId(): String = synchronized(lock) { localDeviceId }

    fun getLocalDisplayName(): String = localNameProvider().trim().ifEmpty { localModel }

    fun getLocalHandle(): String = synchronized(lock) {
        if (localHandle.isBlank()) {
            localHandle = sanitizeHandle(getLocalDisplayName(), fallbackId = localDeviceId)
        }
        localHandle
    }

    fun setLocalHandle(rawHandle: String): Result<String> {
        val cleaned = rawHandle.trim().removePrefix("@").lowercase()
            .replace(Regex("\\s+"), "")
            .replace(Regex("[^a-z0-9_-]"), "")
            .trim('_', '-')
            .take(24)
        if (cleaned.length < 2) {
            return Result.failure(IllegalArgumentException("Handle must be 2–24 ASCII characters (a-z, 0-9, _, -)"))
        }
        if (cleaned in RESERVED_HANDLES) {
            return Result.failure(IllegalArgumentException("'@$cleaned' is reserved for built-in commands"))
        }
        synchronized(lock) {
            localHandle = cleaned
            saveToDiskLocked()
        }
        broadcastLocalProfileToPeers(minIntervalMs = 0L, async = true)
        return Result.success(cleaned)
    }

    fun formatMeshPromptContext(): String {
        val all = listPeers()
        if (all.isEmpty()) return ""
        val self = "@${getLocalHandle()} (${getLocalDisplayName()})"
        val roster = all.joinToString(", ") { "@${it.effectiveHandle} (${it.name})" }
        return "[me.me identity: $self | paired peers: $roster]"
    }

    /**
     * Checks if a user chat message directly addresses a paired me.me device at the start
     * (e.g. "@pixel9a take a photo"). Returns the matched peer and the remaining prompt text.
     */
    fun findDirectPeerMention(prompt: String): Pair<PairedPeer, String>? {
        val trimmed = prompt.trim()
        val m = LEADING_MENTION_RE.find(trimmed) ?: return null
        val token = m.groupValues[1].lowercase()
        if (token in RESERVED_HANDLES) return null
        val peer = listPeers().firstOrNull { it.effectiveHandle.equals(token, ignoreCase = true) } ?: return null
        val remainder = m.groupValues.getOrNull(2)?.trim().orEmpty()
        return peer to remainder
    }

    fun isStandbyEnabled(): Boolean = standbyEnabled

    fun isLanDirectEnabled(): Boolean = lanDirectEnabled

    fun syncStandby() {
        val (needed, serveLan, discoverLan) = synchronized(lock) {
            pruneExpiredPairingStateLocked()
            val hasInvite = activeInvite != null || pendingApproval != null || resolvedApproval != null
            val hasOutgoing = outgoingPairing?.status == "pending"
            val relayNeeded = hasInvite || (standbyEnabled && peers.isNotEmpty())
            val lanServe = lanDirectEnabled && relayNeeded
            val lanDiscover = lanDirectEnabled && (hasInvite || hasOutgoing || peers.isNotEmpty())
            Triple(relayNeeded, lanServe, lanDiscover)
        }
        onStandbyChanged(needed)
        onLanStateChanged?.invoke(serveLan, discoverLan)
    }

    fun setStandbyEnabled(enabled: Boolean): JSONObject {
        synchronized(lock) {
            standbyEnabled = enabled
            saveToDiskLocked()
        }
        syncStandby()
        return getStatusJson()
    }

    fun setLanDirectEnabled(enabled: Boolean): JSONObject {
        synchronized(lock) {
            lanDirectEnabled = enabled
            saveToDiskLocked()
        }
        syncStandby()
        return getStatusJson()
    }

    private fun pruneExpiredPairingStateLocked() {
        val now = System.currentTimeMillis()
        activeInvite?.let { if (now >= it.expiresAtMs) activeInvite = null }
        pendingApproval?.let { if (now >= it.expiresAtMs) pendingApproval = null }
        resolvedApproval?.let { if (now >= it.expiresAtMs) resolvedApproval = null }
        outgoingPairing?.let {
            if (it.status != "pending" && now >= it.expiresAtMs) {
                outgoingPairing = null
            }
        }
    }

    private fun ensureUniqueNameLocked(desiredRaw: String, excludeId: String? = null): String {
        val base = desiredRaw.trim().take(48).ifEmpty { "Device" }
        val existing = peers.values.filter { it.id != excludeId }.map { it.name.lowercase() }.toSet()
        if (base.lowercase() !in existing) return base
        var n = 2
        while (true) {
            val cand = "$base ($n)"
            if (cand.lowercase() !in existing) return cand
            n++
        }
    }

    private fun ensureUniqueHandleLocked(desiredRaw: String, excludeId: String? = null): String {
        val base = sanitizeHandle(desiredRaw, fallbackId = excludeId.orEmpty())
        val existing = peers.values.filter { it.id != excludeId }.map { it.effectiveHandle.lowercase() }.toMutableSet()
        val selfHandle = localHandle.trim().lowercase()
        if (selfHandle.isNotEmpty()) existing.add(selfHandle)
        if (base !in existing) return base
        var n = 2
        while (true) {
            val cand = "${base.take(21)}$n"
            if (cand !in existing && cand !in RESERVED_HANDLES) return cand
            n++
        }
    }

    fun listPeers(): List<PairedPeer> = synchronized(lock) { peers.values.toList() }

    fun resolvePeer(query: String): Result<PairedPeer> {
        val q = query.trim().removePrefix("@").trim()
        if (q.isEmpty()) return Result.failure(IllegalArgumentException("Peer handle, name, or ID is required"))
        val all = listPeers()
        if (all.isEmpty()) {
            return Result.failure(IllegalStateException("No paired devices yet. Pair a device in Settings -> me.me."))
        }
        // 1. Exact @handle match
        all.firstOrNull { it.effectiveHandle.equals(q, ignoreCase = true) }?.let { return Result.success(it) }
        // 2. Exact ID match
        all.firstOrNull { it.id.equals(q, ignoreCase = true) }?.let { return Result.success(it) }
        // 3. Exact name match
        all.firstOrNull { it.name.equals(q, ignoreCase = true) }?.let { return Result.success(it) }
        // 4. Normalized exact match
        val normQ = normalizeName(q)
        if (normQ.isNotEmpty()) {
            val normMatches = all.filter { normalizeName(it.effectiveHandle) == normQ || normalizeName(it.name) == normQ }
            if (normMatches.size == 1) return Result.success(normMatches.first())
            // 5. Unambiguous prefix / contains match
            val subMatches = all.filter {
                normalizeName(it.effectiveHandle).contains(normQ) ||
                    normalizeName(it.name).contains(normQ) ||
                    normalizeName(it.model).contains(normQ)
            }
            if (subMatches.size == 1) return Result.success(subMatches.first())
            if (subMatches.size > 1) {
                val names = subMatches.joinToString(", ") { "@${it.effectiveHandle} (${it.name})" }
                return Result.failure(IllegalArgumentException("Ambiguous device '$q' (matches: $names). Use an exact @handle."))
            }
        }
        val avail = all.joinToString(", ") { "@${it.effectiveHandle} (${it.name})" }
        return Result.failure(IllegalArgumentException("Paired device '$q' not found (paired devices: $avail)"))
    }

    fun renamePeer(idOrName: String, newNameRaw: String, newHandleRaw: String? = null): Result<PairedPeer> {
        val clean = newNameRaw.trim().take(48)
        if (clean.isEmpty()) return Result.failure(IllegalArgumentException("Device name cannot be empty"))
        synchronized(lock) {
            val target = resolvePeer(idOrName).getOrElse { return Result.failure(it) }
            val uniqueName = ensureUniqueNameLocked(clean, excludeId = target.id)
            val nextHandle = if (!newHandleRaw.isNullOrBlank()) {
                val cleaned = newHandleRaw.trim().removePrefix("@").lowercase()
                    .replace(Regex("\\s+"), "")
                    .replace(Regex("[^a-z0-9_-]"), "")
                    .trim('_', '-')
                    .take(24)
                if (cleaned.length < 2) {
                    return Result.failure(IllegalArgumentException("Handle must be 2–24 ASCII characters (a-z, 0-9, _, -)"))
                }
                if (cleaned in RESERVED_HANDLES) {
                    return Result.failure(IllegalArgumentException("'@$cleaned' is reserved for built-in commands"))
                }
                ensureUniqueHandleLocked(cleaned, excludeId = target.id)
            } else {
                target.effectiveHandle
            }
            val nameChanged = uniqueName != target.name
            val handleChanged = !newHandleRaw.isNullOrBlank() && !nextHandle.equals(target.effectiveHandle, ignoreCase = true)
            val updated = target.copy(
                name = uniqueName,
                handle = nextHandle,
                customNameOverride = target.customNameOverride || nameChanged,
                customHandleOverride = target.customHandleOverride || handleChanged,
            )
            peers[target.id] = updated
            saveToDiskLocked()
            return Result.success(updated)
        }
    }

    fun handleRemoteProfileUpdate(
        peerId: String,
        nameRaw: String,
        handleRaw: String,
        modelRaw: String = "",
    ): PairedPeer? {
        if (peerId.isBlank()) return null
        synchronized(lock) {
            val cur = peers[peerId] ?: return null
            val cleanName = nameRaw.trim().take(48)
            val nextName = if (!cur.customNameOverride && cleanName.isNotEmpty()) {
                ensureUniqueNameLocked(cleanName, excludeId = cur.id)
            } else {
                cur.name
            }
            val cleanHandleRaw = handleRaw.trim()
            val nextHandle = if (!cur.customHandleOverride && cleanHandleRaw.isNotEmpty()) {
                ensureUniqueHandleLocked(cleanHandleRaw, excludeId = cur.id)
            } else {
                cur.effectiveHandle
            }
            val cleanModel = modelRaw.trim().take(64)
            val nextModel = if (cleanModel.isNotEmpty()) cleanModel else cur.model
            val changed = nextName != cur.name || nextHandle != cur.effectiveHandle || nextModel != cur.model
            val updated = cur.copy(
                name = nextName,
                handle = nextHandle,
                model = nextModel,
                lastOnline = true,
                lastSeenMs = System.currentTimeMillis(),
            )
            peers[cur.id] = updated
            if (changed) saveToDiskLocked()
            return updated
        }
    }

    fun broadcastLocalProfileToPeers(minIntervalMs: Long = 0L, async: Boolean = true) {
        val snapshot = listPeers()
        if (snapshot.isEmpty()) return
        val now = System.currentTimeMillis()
        if (minIntervalMs > 0L && now - lastProfileBroadcastMs < minIntervalMs) return
        lastProfileBroadcastMs = now
        val payload = JSONObject().apply {
            put("name", getLocalDisplayName())
            put("handle", getLocalHandle())
            put("model", localModel)
        }.toString().toByteArray(StandardCharsets.UTF_8)
        val task = Runnable {
            for (peer in snapshot) {
                runCatching {
                    callPeerRaw(
                        peer = peer,
                        method = "POST",
                        path = "/peers/profile",
                        bodyBytes = payload,
                        contentType = "application/json",
                        timeoutSec = 10,
                    )
                }
            }
        }
        if (async) {
            Thread(task, "meme-profile-sync").apply { isDaemon = true }.start()
        } else {
            task.run()
        }
    }

    fun updatePeerScope(idOrName: String, scopeRaw: String): Result<PairedPeer> {
        val scope = scopeRaw.trim().lowercase()
        if (scope !in VALID_SCOPES) {
            return Result.failure(IllegalArgumentException("Invalid scope '$scopeRaw' (expected: full, safe, chat_only)"))
        }
        synchronized(lock) {
            val target = resolvePeer(idOrName).getOrElse { return Result.failure(it) }
            val updated = target.copy(scope = scope)
            peers[target.id] = updated
            saveToDiskLocked()
            return Result.success(updated)
        }
    }

    fun removePeer(idOrName: String, notifyRemote: Boolean = true): Result<PairedPeer> {
        val removed = synchronized(lock) {
            val target = resolvePeer(idOrName).getOrElse { return Result.failure(it) }
            peers.remove(target.id)
            saveToDiskLocked()
            target
        }
        syncStandby()
        if (notifyRemote) {
            // Best-effort remote notification so the other device knows pairing was removed
            Thread {
                runCatching {
                    val body = JSONObject().put("device_id", getLocalDeviceId()).toString()
                    callPeerRaw(removed, "POST", "/peers/unpair", "", body.toByteArray(StandardCharsets.UTF_8), "application/json", timeoutSec = 5)
                }
            }.start()
        }
        return Result.success(removed)
    }

    fun handleRemoteUnpair(peerId: String): Boolean {
        val removed = synchronized(lock) {
            val existed = peers.remove(peerId) != null
            if (existed) saveToDiskLocked()
            existed
        }
        if (removed) syncStandby()
        return removed
    }

    fun resolveIncomingKey(kid: String): RelayPeerAuth? {
        synchronized(lock) {
            pruneExpiredPairingStateLocked()
            val inv = activeInvite
            if (inv != null && inv.kid == kid) {
                return RelayPeerAuth(
                    keyBytes = inv.keyBytes,
                    peerId = "invite",
                    peerName = "pairing_invite",
                    scope = "invite",
                    isInvite = true,
                )
            }
            val pend = pendingApproval
            if (pend != null && pend.inviteKid == kid) {
                return RelayPeerAuth(
                    keyBytes = pend.inviteKeyBytes,
                    peerId = "invite",
                    peerName = "pairing_approval",
                    scope = "invite",
                    isInvite = true,
                )
            }
            val res = resolvedApproval
            if (res != null && res.inviteKid == kid) {
                return RelayPeerAuth(
                    keyBytes = res.inviteKeyBytes,
                    peerId = "invite",
                    peerName = "pairing_approval",
                    scope = "invite",
                    isInvite = true,
                )
            }
            if (!standbyEnabled) return null
            val peer = peers.values.firstOrNull { it.incomingKid == kid } ?: return null
            val keyBytes = runCatching { Base64.getUrlDecoder().decode(peer.incomingKeyB64) }.getOrNull()
                ?.takeIf { it.size == 32 } ?: return null
            return RelayPeerAuth(
                keyBytes = keyBytes,
                peerId = peer.id,
                peerName = peer.name,
                scope = peer.scope,
                isInvite = false,
            )
        }
    }

    fun createInvite(ttlMs: Long = INVITE_TTL_MS): PeerInvite {
        val sid = ensureRelaySid()
        val (keyBytes, keyB64Url) = generateKey32()
        val kid = "inv_${randomHex(8)}"
        val now = System.currentTimeMillis()
        val nameEnc = URLEncoder.encode(getLocalDisplayName(), "UTF-8")
        val handleEnc = URLEncoder.encode(getLocalHandle(), "UTF-8")
        val modelEnc = URLEncoder.encode(localModel, "UTF-8")
        val devId = getLocalDeviceId()
        val uri = "${RemoteRelayController.RELAY_BASE_HTTPS}/m/pair#v=1&sid=$sid&kid=$kid&k=$keyB64Url&id=$devId&h=$handleEnc&name=$nameEnc&model=$modelEnc"
        val invite = PeerInvite(
            kid = kid,
            keyB64Url = keyB64Url,
            keyBytes = keyBytes,
            relaySid = sid,
            uri = uri,
            createdAtMs = now,
            expiresAtMs = now + ttlMs.coerceIn(30_000L, 15 * 60_000L),
        )
        synchronized(lock) {
            activeInvite = invite
            lastPairedEvent = null
        }
        syncStandby()
        return invite
    }

    fun getActiveInvite(): PeerInvite? = synchronized(lock) {
        pruneExpiredPairingStateLocked()
        activeInvite
    }

    fun getPendingApproval(): PendingPeerApproval? = synchronized(lock) {
        pruneExpiredPairingStateLocked()
        pendingApproval
    }

    fun getOutgoingPairing(): OutgoingPairingState? = synchronized(lock) {
        pruneExpiredPairingStateLocked()
        outgoingPairing
    }

    fun cancelInvite() {
        synchronized(lock) {
            activeInvite = null
        }
        syncStandby()
    }

    fun cancelOutgoingPairing() {
        synchronized(lock) {
            outgoingCancelFlag?.set(true)
            outgoingCancelFlag = null
            outgoingPairing = null
        }
        syncStandby()
    }

    fun handleIncomingHandshake(inviteKid: String, body: JSONObject): Result<JSONObject> {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            pruneExpiredPairingStateLocked()
            val inv = activeInvite
            if (inv == null || inv.kid != inviteKid) {
                return Result.failure(IllegalStateException("Pairing invite has expired or was already used"))
            }
            if (pendingApproval != null) {
                return Result.failure(IllegalStateException("Another pairing request is awaiting approval"))
            }
            val remoteId = body.optString("device_id", "").trim()
            val remoteName = body.optString("name", "").trim().ifEmpty { "Device" }
            val remoteHandleRaw = body.optString("handle", "").trim().ifEmpty { remoteName }
            val remoteModel = body.optString("model", "").trim()
            val remoteSid = body.optString("relay_sid", "").trim()
            val outKeyB64 = body.optString("key_for_peer", "").trim()
            val outKid = body.optString("kid_for_peer", "").trim()
            if (remoteId.isEmpty() || remoteSid.length < 8 || outKeyB64.isEmpty() || outKid.isEmpty()) {
                return Result.failure(IllegalArgumentException("Invalid handshake payload"))
            }
            if (remoteId == localDeviceId) {
                return Result.failure(IllegalArgumentException("Cannot pair a device with itself"))
            }
            val decodedOutKey = runCatching { Base64.getUrlDecoder().decode(outKeyB64) }.getOrNull()
            if (decodedOutKey == null || decodedOutKey.size != 32) {
                return Result.failure(IllegalArgumentException("Invalid peer key"))
            }

            val reqId = "req_${randomHex(10)}"
            val sasCode = computePairingSasCode(inv.keyBytes, localDeviceId, remoteId, outKid)
            val previewHandle = sanitizeHandle(remoteHandleRaw, fallbackId = remoteId)
            pendingApproval = PendingPeerApproval(
                requestId = reqId,
                inviteKid = inv.kid,
                inviteKeyBytes = inv.keyBytes,
                remoteId = remoteId,
                remoteName = remoteName,
                remoteHandle = previewHandle,
                remoteModel = remoteModel,
                remoteSid = remoteSid,
                outKid = outKid,
                outKeyB64 = outKeyB64,
                sasCode = sasCode,
                createdAtMs = now,
                expiresAtMs = now + APPROVAL_TTL_MS,
            )
            // Consume activeInvite immediately so no second device can submit another handshake
            activeInvite = null
            resolvedApproval = null

            val resp = JSONObject().apply {
                put("ok", true)
                put("status", "pending")
                put("request_id", reqId)
                put("sas_code", sasCode)
                put("expires_in_sec", (APPROVAL_TTL_MS / 1000L).toInt())
            }
            syncStandby()
            return Result.success(resp)
        }
    }

    fun handleIncomingHandshakeStatus(inviteKid: String, body: JSONObject): Result<JSONObject> {
        val reqId = body.optString("request_id", "").trim()
        if (reqId.isEmpty()) return Result.failure(IllegalArgumentException("request_id is required"))
        var needStandbySync = false
        val out = synchronized(lock) {
            pruneExpiredPairingStateLocked()
            val res = resolvedApproval
            if (res != null && res.inviteKid == inviteKid && res.requestId == reqId) {
                resolvedApproval = null // One-time delivery
                needStandbySync = true
                return@synchronized Result.success(res.responseJson)
            }
            val pend = pendingApproval
            if (pend != null && pend.inviteKid == inviteKid && pend.requestId == reqId) {
                val remSec = ((pend.expiresAtMs - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L)
                return@synchronized Result.success(
                    JSONObject()
                        .put("ok", true)
                        .put("status", "pending")
                        .put("remaining_sec", remSec)
                )
            }
            Result.success(JSONObject().put("ok", true).put("status", "expired"))
        }
        if (needStandbySync) syncStandby()
        return out
    }

    fun approvePendingPairing(requestId: String = "", requestedScope: String = SCOPE_SAFE): Result<PairedPeer> {
        val now = System.currentTimeMillis()
        val mySid = ensureRelaySid()
        val peer = synchronized(lock) {
            pruneExpiredPairingStateLocked()
            val pend = pendingApproval
                ?: return Result.failure(IllegalStateException("No pending pairing request (it may have expired)"))
            if (requestId.isNotBlank() && pend.requestId != requestId.trim()) {
                return Result.failure(IllegalArgumentException("Pairing request mismatch"))
            }
            val finalScope = requestedScope.trim().lowercase().takeIf { it in VALID_SCOPES } ?: SCOPE_SAFE
            val (_, myKeyForRemoteB64) = generateKey32()
            val myKidForRemote = "peer_${pend.remoteId.replace(Regex("[^A-Za-z0-9_-]"), "").take(24)}"
            val existing = peers[pend.remoteId]
            val finalName = existing?.name ?: ensureUniqueNameLocked(pend.remoteName, excludeId = pend.remoteId)
            val finalHandle = existing?.effectiveHandle ?: ensureUniqueHandleLocked(pend.remoteHandle, excludeId = pend.remoteId)
            val saved = PairedPeer(
                id = pend.remoteId,
                name = finalName,
                handle = finalHandle,
                model = pend.remoteModel,
                relaySid = pend.remoteSid,
                outgoingKid = pend.outKid,
                outgoingKeyB64 = pend.outKeyB64,
                incomingKid = myKidForRemote,
                incomingKeyB64 = myKeyForRemoteB64,
                scope = finalScope,
                pairedAtMs = now,
                lastSeenMs = now,
                lastOnline = true,
            )
            peers[pend.remoteId] = saved
            lastPairedEvent = finalName to now
            standbyEnabled = true
            saveToDiskLocked()

            val resp = JSONObject().apply {
                put("ok", true)
                put("status", "approved")
                put("device_id", localDeviceId)
                put("name", getLocalDisplayName())
                put("handle", getLocalHandle())
                put("model", localModel)
                put("relay_sid", mySid)
                put("key_for_peer", myKeyForRemoteB64)
                put("kid_for_peer", myKidForRemote)
            }
            resolvedApproval = ResolvedPeerApproval(
                requestId = pend.requestId,
                inviteKid = pend.inviteKid,
                inviteKeyBytes = pend.inviteKeyBytes,
                approved = true,
                responseJson = resp,
                expiresAtMs = now + RESOLVED_TTL_MS,
            )
            pendingApproval = null
            saved
        }
        syncStandby()
        return Result.success(peer)
    }

    fun rejectPendingPairing(requestId: String = ""): Boolean {
        val now = System.currentTimeMillis()
        val rejected = synchronized(lock) {
            pruneExpiredPairingStateLocked()
            val pend = pendingApproval ?: return@synchronized false
            if (requestId.isNotBlank() && pend.requestId != requestId.trim()) return@synchronized false
            resolvedApproval = ResolvedPeerApproval(
                requestId = pend.requestId,
                inviteKid = pend.inviteKid,
                inviteKeyBytes = pend.inviteKeyBytes,
                approved = false,
                responseJson = JSONObject().put("ok", true).put("status", "rejected"),
                expiresAtMs = now + RESOLVED_TTL_MS,
            )
            pendingApproval = null
            true
        }
        syncStandby()
        return rejected
    }

    fun initiatePairingFromUri(rawUri: String, customName: String? = null): Result<PairingInitResult> {
        val parsed = parsePairInviteUri(rawUri).getOrElse { return Result.failure(it) }
        val myId = getLocalDeviceId()
        if (parsed.remoteDeviceId == myId) {
            return Result.failure(IllegalArgumentException("Cannot pair a device with itself"))
        }
        val mySid = ensureRelaySid()
        synchronized(lock) {
            standbyEnabled = true
            saveToDiskLocked()
        }
        syncStandby()

        val (_, myKeyForRemoteB64) = generateKey32()
        val myKidForRemote = "peer_${parsed.remoteDeviceId.replace(Regex("[^A-Za-z0-9_-]"), "").take(24)}"
        val expectedSas = computePairingSasCode(parsed.keyBytes, parsed.remoteDeviceId, myId, myKidForRemote)
        val reqBody = JSONObject().apply {
            put("device_id", myId)
            put("name", getLocalDisplayName())
            put("handle", getLocalHandle())
            put("model", localModel)
            put("relay_sid", mySid)
            put("key_for_peer", myKeyForRemoteB64)
            put("kid_for_peer", myKidForRemote)
        }
        val rpc = runCatching {
            sendE2eeHttp(
                relaySid = parsed.relaySid,
                kid = parsed.kid,
                keyBytes = parsed.keyBytes,
                method = "POST",
                path = "/peers/handshake",
                query = "",
                bodyBytes = reqBody.toString().toByteArray(StandardCharsets.UTF_8),
                contentType = "application/json",
                timeoutSec = 20,
            )
        }.getOrElse { return Result.failure(it) }

        if (rpc.status !in 200..299) {
            val errMsg = runCatching { JSONObject(rpc.bodyText).optString("error") }.getOrDefault("").ifEmpty { "Handshake failed (HTTP ${rpc.status})" }
            return Result.failure(IllegalStateException(errMsg))
        }
        val resp = runCatching { JSONObject(rpc.bodyText) }.getOrElse {
            return Result.failure(IllegalStateException("Invalid handshake response"))
        }
        if (!resp.optBoolean("ok", false)) {
            return Result.failure(IllegalStateException(resp.optString("error", "Handshake rejected")))
        }

        // Legacy immediate handshake response (alpha240/241 peer)
        if (resp.optString("status", "") != "pending" && resp.optString("key_for_peer", "").isNotBlank()) {
            val peer = finalizeOutgoingPairing(parsed, customName, myKidForRemote, myKeyForRemoteB64, resp)
                .getOrElse { return Result.failure(it) }
            return Result.success(
                PairingInitResult(
                    pending = false,
                    sasCode = expectedSas,
                    remoteName = peer.name,
                    remoteHandle = peer.effectiveHandle,
                    remoteModel = peer.model,
                    peer = peer,
                )
            )
        }

        val reqId = resp.optString("request_id", "").trim()
        val remoteSas = resp.optString("sas_code", "").trim()
        if (reqId.isEmpty() || (remoteSas.isNotEmpty() && remoteSas != expectedSas)) {
            return Result.failure(IllegalStateException("Verification code mismatch"))
        }
        val expiresInSec = resp.optInt("expires_in_sec", 60).coerceIn(15, 120)
        val now = System.currentTimeMillis()
        val cancelFlag = AtomicBoolean(false)
        val latch = CountDownLatch(1)
        val resultRef = AtomicReference<Result<PairedPeer>?>(null)

        synchronized(lock) {
            outgoingCancelFlag?.set(true)
            outgoingCancelFlag = cancelFlag
            outgoingPairing = OutgoingPairingState(
                id = reqId,
                remoteName = customName?.trim()?.takeIf { it.isNotEmpty() } ?: parsed.remoteName,
                remoteHandle = parsed.remoteHandle,
                remoteModel = parsed.remoteModel,
                sasCode = expectedSas,
                status = "pending",
                createdAtMs = now,
                expiresAtMs = now + expiresInSec * 1000L,
            )
        }

        val pollThread = Thread({
            val deadline = now + (expiresInSec + 5) * 1000L
            var terminal: Result<PairedPeer>? = null
            var termStatus = "expired"
            var termErr = "Approval timed out"
            try {
                while (!cancelFlag.get() && System.currentTimeMillis() < deadline) {
                    val statusReq = JSONObject().put("request_id", reqId)
                    val pollRes = runCatching {
                        sendE2eeHttp(
                            relaySid = parsed.relaySid,
                            kid = parsed.kid,
                            keyBytes = parsed.keyBytes,
                            method = "POST",
                            path = "/peers/handshake_status",
                            query = "",
                            bodyBytes = statusReq.toString().toByteArray(StandardCharsets.UTF_8),
                            contentType = "application/json",
                            timeoutSec = 15,
                        )
                    }.getOrNull()

                    if (pollRes != null && pollRes.status in 200..299) {
                        val j = runCatching { JSONObject(pollRes.bodyText) }.getOrNull()
                        when (j?.optString("status", "")) {
                            "approved" -> {
                                val finalized = finalizeOutgoingPairing(parsed, customName, myKidForRemote, myKeyForRemoteB64, j)
                                terminal = finalized
                                termStatus = if (finalized.isSuccess) "approved" else "error"
                                termErr = finalized.exceptionOrNull()?.message.orEmpty()
                                break
                            }
                            "rejected" -> {
                                terminal = Result.failure(IllegalStateException("Pairing was rejected on the remote device"))
                                termStatus = "rejected"
                                termErr = "Pairing was rejected on the remote device"
                                break
                            }
                            "expired" -> {
                                terminal = Result.failure(IllegalStateException("Pairing request expired"))
                                termStatus = "expired"
                                termErr = "Pairing request expired"
                                break
                            }
                        }
                    } else if (pollRes != null && pollRes.status == 403) {
                        terminal = Result.failure(IllegalStateException("Pairing request expired or was cancelled"))
                        termStatus = "expired"
                        termErr = "Pairing request expired or was cancelled"
                        break
                    }
                    try {
                        Thread.sleep(pairingPollIntervalMs.coerceIn(5L, 2000L))
                    } catch (_: InterruptedException) {
                        break
                    }
                }
                if (cancelFlag.get() && terminal == null) {
                    terminal = Result.failure(IllegalStateException("Pairing cancelled"))
                    termStatus = "cancelled"
                    termErr = "Pairing cancelled"
                }
                val finalRes = terminal ?: Result.failure(IllegalStateException(termErr))
                resultRef.set(finalRes)
                synchronized(lock) {
                    if (outgoingPairing?.id == reqId) {
                        if (finalRes.isSuccess) {
                            outgoingPairing = null
                        } else if (termStatus == "cancelled") {
                            outgoingPairing = null
                        } else {
                            val cur = outgoingPairing!!
                            outgoingPairing = cur.copy(
                                status = termStatus,
                                error = termErr,
                                expiresAtMs = System.currentTimeMillis() + OUTGOING_TERMINAL_TTL_MS,
                            )
                        }
                    }
                    if (outgoingCancelFlag === cancelFlag) outgoingCancelFlag = null
                }
            } finally {
                latch.countDown()
            }
        }, "meme-pair-poll")
        pollThread.isDaemon = true
        pollThread.start()

        return Result.success(
            PairingInitResult(
                pending = true,
                sasCode = expectedSas,
                requestId = reqId,
                remoteName = customName?.trim()?.takeIf { it.isNotEmpty() } ?: parsed.remoteName,
                remoteHandle = parsed.remoteHandle,
                remoteModel = parsed.remoteModel,
                completionLatch = latch,
                completionResult = resultRef,
            )
        )
    }

    private fun finalizeOutgoingPairing(
        parsed: ParsedPairInvite,
        customName: String?,
        myKidForRemote: String,
        myKeyForRemoteB64: String,
        resp: JSONObject,
    ): Result<PairedPeer> {
        val remoteId = resp.optString("device_id", parsed.remoteDeviceId).trim().ifEmpty { parsed.remoteDeviceId }
        val remoteName = customName?.trim()?.takeIf { it.isNotEmpty() }
            ?: resp.optString("name", parsed.remoteName).trim().ifEmpty { parsed.remoteName }
        val remoteHandleRaw = resp.optString("handle", parsed.remoteHandle).trim().ifEmpty { remoteName }
        val remoteModel = resp.optString("model", parsed.remoteModel).trim()
        val remoteSid = resp.optString("relay_sid", parsed.relaySid).trim().ifEmpty { parsed.relaySid }
        val outKeyB64 = resp.optString("key_for_peer", "").trim()
        val outKid = resp.optString("kid_for_peer", "").trim()
        if (outKeyB64.isEmpty() || outKid.isEmpty()) {
            return Result.failure(IllegalStateException("Peer did not return credentials"))
        }
        val now = System.currentTimeMillis()
        val peer = synchronized(lock) {
            val existing = peers[remoteId]
            val finalName = customName?.trim()?.takeIf { it.isNotEmpty() }?.let { ensureUniqueNameLocked(it, excludeId = remoteId) }
                ?: existing?.name
                ?: ensureUniqueNameLocked(remoteName, excludeId = remoteId)
            val finalHandle = existing?.effectiveHandle ?: ensureUniqueHandleLocked(remoteHandleRaw, excludeId = remoteId)
            val saved = PairedPeer(
                id = remoteId,
                name = finalName,
                handle = finalHandle,
                model = remoteModel,
                relaySid = remoteSid,
                outgoingKid = outKid,
                outgoingKeyB64 = outKeyB64,
                incomingKid = myKidForRemote,
                incomingKeyB64 = myKeyForRemoteB64,
                scope = existing?.scope ?: SCOPE_SAFE,
                pairedAtMs = now,
                lastSeenMs = now,
                lastOnline = true,
            )
            peers[remoteId] = saved
            lastPairedEvent = finalName to now
            saveToDiskLocked()
            saved
        }
        syncStandby()
        return Result.success(peer)
    }

    fun pairFromUri(rawUri: String, customName: String? = null, timeoutSec: Int = 70): Result<PairedPeer> {
        val init = initiatePairingFromUri(rawUri, customName).getOrElse { return Result.failure(it) }
        if (!init.pending && init.peer != null) return Result.success(init.peer)
        val latch = init.completionLatch ?: return Result.failure(IllegalStateException("Pairing failed to start"))
        val done = runCatching { latch.await(timeoutSec.toLong(), TimeUnit.SECONDS) }.getOrDefault(false)
        if (!done) {
            cancelOutgoingPairing()
            return Result.failure(IllegalStateException("Approval timed out"))
        }
        return init.completionResult?.get() ?: Result.failure(IllegalStateException("Pairing failed"))
    }

    private fun sendE2eeHttp(
        relaySid: String,
        kid: String,
        keyBytes: ByteArray,
        method: String,
        path: String,
        query: String,
        bodyBytes: ByteArray? = null,
        contentType: String? = null,
        timeoutSec: Int = 60,
        lanOnly: Boolean = false,
    ): PeerRpcResponse {
        val hdrs = JSONObject()
        if (!contentType.isNullOrBlank()) hdrs.put("content-type", contentType)
        val plainReq = JSONObject().apply {
            put("method", method.uppercase())
            put("path", if (path.startsWith("/")) path else "/$path")
            put("query", query)
            put("headers", hdrs)
            put("body_b64", if (bodyBytes != null && bodyBytes.isNotEmpty()) Base64.getEncoder().encodeToString(bodyBytes) else "")
        }
        val customTransport = e2eeTransport
        if (customTransport != null) {
            return customTransport(relaySid, kid, keyBytes, plainReq, timeoutSec)
        }
        val (ivB64, ctB64) = encryptEnvelope(rng, relaySid, keyBytes, plainReq)
        val envJson = JSONObject().apply {
            put("kid", kid)
            put("iv", ivB64)
            put("ct", ctB64)
        }.toString()

        // Try same-LAN direct E2EE first when enabled and discovered; fall back transparently to relay
        // ONLY on transport/socket IO errors (never when the peer actually replied over LAN with an app error).
        if (lanDirectEnabled) {
            val lanEp = lanEndpointResolver?.invoke(relaySid)
            if (lanEp != null) {
                val urlHost = if (lanEp.first.contains(':')) "[${lanEp.first}]" else lanEp.first
                val lanUrl = "http://$urlHost:${lanEp.second}/r/$relaySid/e2ee"
                val lanClient = if (timeoutSec <= 90) lanHttpClient else lanHttpClient.newBuilder()
                    .readTimeout(timeoutSec.toLong(), TimeUnit.SECONDS)
                    .build()
                try {
                    return executeE2eePost(lanClient, lanUrl, relaySid, keyBytes, envJson, via = "lan")
                } catch (e: java.io.IOException) {
                    // The cooldown that follows would defeat the caller's own retries.
                    if (lanOnly) throw e
                    onLanEndpointFailed?.invoke(relaySid)
                }
            }
        }
        if (lanOnly) throw java.io.IOException("lan_unavailable")

        val client = if (timeoutSec <= 90) httpClient else httpClient.newBuilder()
            .readTimeout(timeoutSec.toLong(), TimeUnit.SECONDS)
            .build()
        val relayUrl = "${relayBaseUrl.trimEnd('/')}/r/$relaySid/e2ee"
        return executeE2eePost(client, relayUrl, relaySid, keyBytes, envJson, via = "relay")
    }

    private fun executeE2eePost(
        client: OkHttpClient,
        url: String,
        relaySid: String,
        keyBytes: ByteArray,
        envJson: String,
        via: String,
    ): PeerRpcResponse {
        val req = Request.Builder()
            .url(url)
            .post(envJson.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        client.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            val env = runCatching { JSONObject(raw) }.getOrNull()
            if (!resp.isSuccessful || env == null || env.has("error")) {
                val err = env?.optString("error").orEmpty().ifEmpty { "Relay HTTP ${resp.code}" }
                throw IllegalStateException(err)
            }
            val dec = decryptEnvelope(relaySid, keyBytes, env.optString("iv", ""), env.optString("ct", ""))
            val outBytes = Base64.getDecoder().decode(dec.optString("body_b64", ""))
            return PeerRpcResponse(
                status = dec.optInt("status", 200),
                headers = dec.optJSONObject("headers") ?: JSONObject(),
                bodyBytes = outBytes,
                via = via,
            )
        }
    }

    private fun callPeerRaw(
        peer: PairedPeer,
        method: String,
        path: String,
        query: String = "",
        bodyBytes: ByteArray? = null,
        contentType: String? = null,
        timeoutSec: Int = 60,
        lanOnly: Boolean = false,
    ): PeerRpcResponse {
        val keyBytes = Base64.getUrlDecoder().decode(peer.outgoingKeyB64)
        return try {
            val res = sendE2eeHttp(peer.relaySid, peer.outgoingKid, keyBytes, method, path, query, bodyBytes, contentType, timeoutSec, lanOnly)
            updatePeerPresence(peer.id, online = true, via = res.via)
            res
        } catch (e: Exception) {
            // A failed LAN-only call says nothing about reachability over the relay.
            if (!lanOnly) updatePeerPresence(peer.id, online = false)
            throw e
        }
    }

    /**
     * Transparent E2EE / Same-LAN HTTP proxy to a paired peer (used by local `/peer/<id>/<subpath>`).
     * With [lanOnly], bulk data never goes through the relay: the call fails when the peer is not on this LAN.
     */
    fun proxyHttpToPeer(
        idOrName: String,
        method: String,
        path: String,
        query: String = "",
        bodyBytes: ByteArray? = null,
        contentType: String? = null,
        timeoutSec: Int = 30,
        lanOnly: Boolean = false,
    ): Result<PeerRpcResponse> {
        val peer = resolvePeer(idOrName).getOrElse { return Result.failure(it) }
        val cleanPath = if (path.startsWith("/")) path else "/$path"
        return runCatching {
            callPeerRaw(
                peer = peer,
                method = method,
                path = cleanPath,
                query = query,
                bodyBytes = bodyBytes,
                contentType = contentType,
                timeoutSec = timeoutSec,
                lanOnly = lanOnly,
            )
        }
    }

    private fun updatePeerPresence(
        peerId: String,
        online: Boolean,
        batteryPct: Int? = null,
        appVersion: String? = null,
        via: String? = null,
    ) {
        synchronized(lock) {
            val cur = peers[peerId] ?: return
            peers[peerId] = cur.copy(
                lastOnline = online,
                lastSeenMs = if (online) System.currentTimeMillis() else cur.lastSeenMs,
                lastBatteryPct = batteryPct ?: cur.lastBatteryPct,
                lastAppVersion = appVersion?.takeIf { it.isNotBlank() } ?: cur.lastAppVersion,
                lastVia = via?.takeIf { it.isNotBlank() } ?: cur.lastVia,
            )
        }
    }

    fun pingPeer(idOrName: String): Result<JSONObject> {
        val peer = resolvePeer(idOrName).getOrElse { return Result.failure(it) }
        val t0 = System.currentTimeMillis()
        return runCatching {
            val res = callPeerRaw(peer, "GET", "/peers/ping", timeoutSec = 15)
            val elapsed = System.currentTimeMillis() - t0
            if (res.status !in 200..299) {
                throw IllegalStateException("HTTP ${res.status}: ${res.bodyText.take(200)}")
            }
            val j = JSONObject(res.bodyText)
            val bat = if (j.has("battery_pct") && !j.isNull("battery_pct")) j.optInt("battery_pct") else null
            val ver = j.optString("app_version", "")
            val updatedPeer = handleRemoteProfileUpdate(
                peerId = peer.id,
                nameRaw = j.optString("device_name", ""),
                handleRaw = j.optString("handle", ""),
                modelRaw = j.optString("model", ""),
            ) ?: peer
            updatePeerPresence(peer.id, online = true, batteryPct = bat, appVersion = ver, via = res.via)
            j.put("peer_id", updatedPeer.id)
            j.put("peer_name", updatedPeer.name)
            j.put("peer_handle", updatedPeer.effectiveHandle)
            j.put("online", true)
            j.put("via", res.via)
            j.put("latency_ms", elapsed)
            j
        }
    }

    fun callPeerTool(idOrName: String, toolName: String, arguments: JSONObject = JSONObject(), timeoutSec: Int = 60): Result<JSONObject> {
        val peer = resolvePeer(idOrName).getOrElse { return Result.failure(it) }
        val cleanTool = toolName.trim()
        if (cleanTool.isEmpty()) return Result.failure(IllegalArgumentException("tool name is required"))
        val reqBody = JSONObject().apply {
            put("name", cleanTool)
            put("arguments", arguments)
        }
        return runCatching {
            val res = callPeerRaw(
                peer = peer,
                method = "POST",
                path = "/tool",
                bodyBytes = reqBody.toString().toByteArray(StandardCharsets.UTF_8),
                contentType = "application/json",
                timeoutSec = timeoutSec,
            )
            val parsed = runCatching { JSONObject(res.bodyText) }.getOrElse {
                JSONObject().put("ok", false).put("error", res.bodyText.take(400))
            }
            if (res.status !in 200..299) {
                val err = parsed.optString("error", "Remote tool failed (HTTP ${res.status})")
                throw IllegalStateException(err)
            }
            parsed.put("peer_id", peer.id)
            parsed.put("peer_name", peer.name)
            parsed
        }
    }

    fun invokePeerChat(
        idOrName: String,
        prompt: String,
        targetSessionId: String = "",
        writeMode: String = "readonly",
        timeoutSec: Int = 180,
        imageBase64: String? = null,
        imageName: String? = null,
    ): Result<JSONObject> {
        val peer = resolvePeer(idOrName).getOrElse { return Result.failure(it) }
        val cleanPrompt = prompt.trim()
        if (cleanPrompt.isEmpty() && imageBase64.isNullOrBlank()) {
            return Result.failure(IllegalArgumentException("prompt is required"))
        }
        val clampedTimeoutSec = timeoutSec.coerceIn(5, 240)
        val deadlineMs = System.currentTimeMillis() + clampedTimeoutSec * 1000L
        val normWrite = if (writeMode.trim().equals("append", ignoreCase = true)) "append" else "readonly"
        val firstWaitMs = minOf(35_000L, clampedTimeoutSec * 1000L)
        val reqBody = JSONObject().apply {
            put("prompt", cleanPrompt)
            put("sender", "@${getLocalHandle()}")
            put("target_session_id", targetSessionId.trim())
            put("write_mode", normWrite)
            put("timeout_ms", clampedTimeoutSec * 1000L)
            put("wait_ms", firstWaitMs)
            if (!imageBase64.isNullOrBlank()) {
                put("image_base64", imageBase64)
                put("image_name", imageName?.ifBlank { "shared.jpg" } ?: "shared.jpg")
            }
        }
        return runCatching {
            val res = callPeerRaw(
                peer = peer,
                method = "POST",
                path = "/peer/invoke",
                bodyBytes = reqBody.toString().toByteArray(StandardCharsets.UTF_8),
                contentType = "application/json",
                timeoutSec = 50,
            )
            // Backward-compatible fallback if target peer runs an older APK without /peer/invoke
            if (res.status == 404 && targetSessionId.isBlank()) {
                return callPeerChat(
                    idOrName = idOrName,
                    prompt = prompt,
                    wait = true,
                    timeoutSec = minOf(clampedTimeoutSec, 90),
                    interrupt = false,
                    imageBase64 = imageBase64,
                    imageName = imageName,
                )
            }
            var parsed = runCatching { JSONObject(res.bodyText) }.getOrElse {
                JSONObject().put("ok", false).put("error", res.bodyText.take(400))
            }
            if (res.status !in 200..299 || !parsed.optBoolean("ok", true)) {
                throw IllegalStateException(parsed.optString("error", "Remote invoke failed (HTTP ${res.status})"))
            }

            // Long-running turn: poll /peer/invoke/status in <=30s slices so neither localClient nor Cloudflare 60s limit ever trips
            val jobId = parsed.optString("job_id", "").trim()
            var transientErrs = 0
            while (!parsed.optBoolean("completed", true) && jobId.isNotEmpty()) {
                val remMs = deadlineMs - System.currentTimeMillis()
                if (remMs <= 1_000L) {
                    throw IllegalStateException("Remote invoke timed out after ${clampedTimeoutSec}s")
                }
                val sliceWaitMs = minOf(30_000L, remMs)
                val q = "job_id=${URLEncoder.encode(jobId, "UTF-8")}&wait_ms=$sliceWaitMs"
                val pollRes = try {
                    val pr = callPeerRaw(
                        peer = peer,
                        method = "GET",
                        path = "/peer/invoke/status",
                        query = q,
                        timeoutSec = 45,
                    )
                    transientErrs = 0
                    pr
                } catch (ex: Exception) {
                    val msg = ex.message.orEmpty()
                    if ((msg.contains("relay_timeout", ignoreCase = true) || msg.contains("timeout", ignoreCase = true)) && transientErrs < 2) {
                        transientErrs++
                        continue
                    }
                    throw ex
                }
                parsed = runCatching { JSONObject(pollRes.bodyText) }.getOrElse {
                    JSONObject().put("ok", false).put("error", pollRes.bodyText.take(400))
                }
                if (pollRes.status !in 200..299 || !parsed.optBoolean("ok", true)) {
                    throw IllegalStateException(parsed.optString("error", "Remote invoke poll failed (HTTP ${pollRes.status})"))
                }
            }

            parsed.put("peer_id", peer.id)
            parsed.put("peer_name", peer.name)
            parsed.put("peer_handle", peer.effectiveHandle)
            parsed
        }
    }

    fun callPeerChat(
        idOrName: String,
        prompt: String,
        wait: Boolean = true,
        timeoutSec: Int = 90,
        interrupt: Boolean = false,
        imageBase64: String? = null,
        imageName: String? = null,
    ): Result<JSONObject> {
        val peer = resolvePeer(idOrName).getOrElse { return Result.failure(it) }
        val cleanPrompt = prompt.trim()
        if (cleanPrompt.isEmpty() && imageBase64.isNullOrBlank()) {
            return Result.failure(IllegalArgumentException("prompt is required"))
        }
        val clampedTimeoutSec = timeoutSec.coerceIn(5, 180)
        val reqBody = JSONObject().apply {
            put("prompt", cleanPrompt)
            put("sender", "@${getLocalHandle()}")
            put("wait", wait)
            put("timeout_ms", clampedTimeoutSec * 1000L)
            put("interrupt", interrupt)
            if (!imageBase64.isNullOrBlank()) {
                put("image_base64", imageBase64)
                put("image_name", imageName?.ifBlank { "shared.jpg" } ?: "shared.jpg")
            }
        }
        return runCatching {
            val res = callPeerRaw(
                peer = peer,
                method = "POST",
                path = "/chat",
                bodyBytes = reqBody.toString().toByteArray(StandardCharsets.UTF_8),
                contentType = "application/json",
                timeoutSec = if (wait) clampedTimeoutSec + 15 else 25,
            )
            val parsed = runCatching { JSONObject(res.bodyText) }.getOrElse {
                JSONObject().put("ok", false).put("error", res.bodyText.take(400))
            }
            if (res.status !in 200..299) {
                throw IllegalStateException(parsed.optString("error", "Remote chat failed (HTTP ${res.status})"))
            }
            parsed.put("peer_id", peer.id)
            parsed.put("peer_name", peer.name)
            parsed.put("peer_handle", peer.effectiveHandle)
            parsed
        }
    }

    fun sendFileToPeer(
        idOrName: String,
        file: File,
        filename: String = file.name,
        mime: String = "application/octet-stream",
        source: String = "peer_file_send",
    ): Result<JSONObject> {
        val peer = resolvePeer(idOrName).getOrElse { return Result.failure(it) }
        if (!file.exists() || !file.isFile) {
            return Result.failure(IllegalArgumentException("File not found: ${file.absolutePath}"))
        }
        val maxBytes = 25 * 1024 * 1024L
        if (file.length() <= 0L) return Result.failure(IllegalArgumentException("File is empty"))
        if (file.length() > maxBytes) return Result.failure(IllegalArgumentException("File too large (max 25 MB)"))

        return runCatching {
            val bytes = file.readBytes()
            val encName = URLEncoder.encode(filename.ifBlank { file.name }, "UTF-8")
            val encMime = URLEncoder.encode(mime.ifBlank { "application/octet-stream" }, "UTF-8")
            var lastJson: JSONObject? = null
            if (bytes.size > CHUNK_BYTES) {
                val totalChunks = (bytes.size + CHUNK_BYTES - 1) / CHUNK_BYTES
                val uploadId = "p_${randomHex(10)}"
                for (i in 0 until totalChunks) {
                    val start = i * CHUNK_BYTES
                    val end = minOf(bytes.size, start + CHUNK_BYTES)
                    val slice = bytes.copyOfRange(start, end)
                    val q = "filename=$encName&mime=$encMime&source=$source&upload_id=$uploadId&chunk_index=$i&total_chunks=$totalChunks"
                    val res = callPeerRaw(peer, "POST", "/ui/upload", q, slice, mime, timeoutSec = 45)
                    val j = JSONObject(res.bodyText)
                    if (res.status !in 200..299 || !j.optBoolean("ok", false)) {
                        throw IllegalStateException(j.optString("error", "Chunk upload failed ($i/$totalChunks)"))
                    }
                    lastJson = j
                }
            } else {
                val q = "filename=$encName&mime=$encMime&source=$source"
                val res = callPeerRaw(peer, "POST", "/ui/upload", q, bytes, mime, timeoutSec = 45)
                val j = JSONObject(res.bodyText)
                if (res.status !in 200..299 || !j.optBoolean("ok", false)) {
                    throw IllegalStateException(j.optString("error", "Upload failed (HTTP ${res.status})"))
                }
                lastJson = j
            }
            (lastJson ?: JSONObject()).apply {
                put("peer_id", peer.id)
                put("peer_name", peer.name)
            }
        }
    }

    fun recordAudit(peerId: String, peerName: String, method: String, path: String, status: Int) {
        synchronized(auditLog) {
            // One APK copy takes dozens of requests. Keep a single entry so it cannot push out the rest.
            if (path == APK_CHUNK_PATH) {
                auditLog.lastOrNull()?.takeIf { it.path == path && it.peerId == peerId && it.status == status }
                    ?.let { auditLog.removeLast() }
            }
            auditLog.addLast(PeerAuditEntry(System.currentTimeMillis(), peerId, peerName, method, path, status))
            while (auditLog.size > 50) auditLog.removeFirst()
        }
    }

    fun getStatusJson(): JSONObject = synchronized(lock) {
        pruneExpiredPairingStateLocked()
        val now = System.currentTimeMillis()
        val inv = activeInvite
        val pend = pendingApproval
        val out = outgoingPairing
        val recentPaired = lastPairedEvent?.takeIf { now - it.second < 15_000L }
        JSONObject().apply {
            put("local_device_id", localDeviceId)
            put("local_device_name", getLocalDisplayName())
            put("local_handle", getLocalHandle())
            put("local_model", localModel)
            put("standby_enabled", standbyEnabled)
            put("lan_direct_enabled", lanDirectEnabled)
            put("lan_port", lanPortProvider?.invoke() ?: 0)
            put("lan_discovered_count", lanDiscoveredCountProvider?.invoke() ?: 0)
            put("mesh_connected", isMeshConnectedProvider())
            put("mesh_error", meshErrorProvider())
            put("peer_count", peers.size)
            put("peers", JSONArray().apply {
                for (p in peers.values) {
                    val lanAvail = lanDirectEnabled && (lanEndpointResolver?.invoke(p.relaySid) != null)
                    put(p.toPublicJson(lanAvailable = lanAvail))
                }
            })
            if (inv != null) {
                put("active_invite", JSONObject().apply {
                    put("kid", inv.kid)
                    put("uri", inv.uri)
                    put("expires_at_ms", inv.expiresAtMs)
                    put("remaining_sec", ((inv.expiresAtMs - now) / 1000L).coerceAtLeast(0L))
                })
            } else {
                put("active_invite", JSONObject.NULL)
            }
            if (pend != null) {
                put("pending_approval", JSONObject().apply {
                    put("request_id", pend.requestId)
                    put("name", pend.remoteName)
                    put("handle", pend.remoteHandle)
                    put("model", pend.remoteModel)
                    put("sas_code", pend.sasCode)
                    put("default_scope", SCOPE_SAFE)
                    put("remaining_sec", ((pend.expiresAtMs - now) / 1000L).coerceAtLeast(0L))
                })
            } else {
                put("pending_approval", JSONObject.NULL)
            }
            if (out != null) {
                put("outgoing_pairing", JSONObject().apply {
                    put("id", out.id)
                    put("name", out.remoteName)
                    put("handle", out.remoteHandle)
                    put("model", out.remoteModel)
                    put("sas_code", out.sasCode)
                    put("status", out.status)
                    put("error", out.error)
                    put("remaining_sec", ((out.expiresAtMs - now) / 1000L).coerceAtLeast(0L))
                })
            } else {
                put("outgoing_pairing", JSONObject.NULL)
            }
            if (recentPaired != null) {
                put("just_paired_name", recentPaired.first)
                put("just_paired_at_ms", recentPaired.second)
            }
        }
    }

    fun getAuditJson(): JSONArray = synchronized(auditLog) {
        JSONArray().apply {
            for (e in auditLog.reversed()) {
                put(JSONObject().apply {
                    put("ts_ms", e.tsMs)
                    put("peer_id", e.peerId)
                    put("peer_name", e.peerName)
                    put("method", e.method)
                    put("path", e.path)
                    put("status", e.status)
                })
            }
        }
    }
}

package jp.espresso3389.methings.device

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

data class LanPeerEndpoint(
    val host: String,
    val port: Int,
    val discoveredAtMs: Long = System.currentTimeMillis(),
)

/**
 * Same-LAN direct E2EE transport for me.me Peer Mesh.
 *
 * - Runs a dedicated ephemeral-port HTTP listener accepting ONLY `POST /r/<sid>/e2ee`
 *   with AES-256-GCM authenticated envelopes, preserving DebugBridgeServer's loopback-only
 *   guarantee on port 33390.
 * - Advertises and discovers peers on the local Wi-Fi via Android NSD (mDNS `_methings._tcp.`),
 *   publishing only a truncated SHA-256 hash of `relaySid` (`h`) so raw session IDs and keys
 *   are never broadcast on the network.
 */
class PeerLanTransport(
    private val context: Context?,
    private val ensureRelaySid: () -> String,
    private val onE2eeEnvelope: (sid: String, kid: String, ivB64: String, ctB64: String) -> E2eeEnvelopeResult,
    private val newServerSocket: () -> ServerSocket = { ServerSocket() },
) {
    constructor(
        ensureRelaySid: () -> String,
        onE2eeEnvelope: (sid: String, kid: String, ivB64: String, ctB64: String) -> E2eeEnvelopeResult,
    ) : this(null, ensureRelaySid, onE2eeEnvelope)

    companion object {
        const val SERVICE_TYPE = "_methings._tcp."
        private const val MAX_BODY_BYTES = 12 * 1024 * 1024
        private const val SOCKET_TIMEOUT_MS = 30_000
        private const val FAILURE_COOLDOWN_MS = 30_000L
        private val HEX = "0123456789abcdef".toCharArray()
        private val E2EE_PATH_RE = Regex("""^/r/([a-zA-Z0-9_-]{8,48})/e2ee$""")

        fun sidHash(sid: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(sid.toByteArray(StandardCharsets.UTF_8))
            val sb = StringBuilder(16)
            for (i in 0 until 8) {
                val v = digest[i].toInt() and 0xff
                sb.append(HEX[v ushr 4])
                sb.append(HEX[v and 0x0f])
            }
            return sb.toString()
        }
    }

    private val lock = Any()
    private val serverRunning = AtomicBoolean(false)
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var boundPort: Int = 0
    @Volatile private var localSidHash: String = ""

    private val workerExec: ExecutorService = Executors.newCachedThreadPool { r ->
        Thread(r, "methings-lan-e2ee").apply { isDaemon = true }
    }

    private val discoveredByHash = ConcurrentHashMap<String, LanPeerEndpoint>()
    private val serviceNameToHash = ConcurrentHashMap<String, String>()
    private val failedUntilByHash = ConcurrentHashMap<String, Long>()

    // Android NSD state (only used when context != null)
    private var registrationListener: NsdManager.RegistrationListener? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private val serviceInfoCallbacks = ConcurrentHashMap<String, Any>()

    fun getBoundPort(): Int = boundPort

    fun getDiscoveredCount(): Int = discoveredByHash.size

    fun resolveEndpoint(relaySid: String): Pair<String, Int>? {
        if (relaySid.isBlank()) return null
        val h = sidHash(relaySid)
        val cooldownUntil = failedUntilByHash[h] ?: 0L
        if (cooldownUntil > System.currentTimeMillis()) return null
        val ep = discoveredByHash[h] ?: return null
        return ep.host to ep.port
    }

    fun markFailed(relaySid: String) {
        if (relaySid.isBlank()) return
        val h = sidHash(relaySid)
        failedUntilByHash[h] = System.currentTimeMillis() + FAILURE_COOLDOWN_MS
    }

    fun clearFailure(relaySid: String) {
        if (relaySid.isBlank()) return
        failedUntilByHash.remove(sidHash(relaySid))
    }

    /**
     * Synchronizes LAN listener, mDNS advertisement, and mDNS discovery state.
     * - [serve]: start the E2EE LAN HTTP listener and advertise via mDNS.
     * - [discover]: discover peer LAN endpoints via mDNS.
     */
    fun syncState(serve: Boolean, discover: Boolean) {
        synchronized(lock) {
            if (serve) {
                val sid = runCatching { ensureRelaySid() }.getOrDefault("")
                if (sid.isNotEmpty()) {
                    localSidHash = sidHash(sid)
                    startServerLocked()
                    startAdvertisingLocked(localSidHash, boundPort)
                }
            } else {
                stopAdvertisingLocked()
                stopServerLocked()
            }

            if (discover) {
                val sid = runCatching { ensureRelaySid() }.getOrDefault("")
                if (sid.isNotEmpty()) localSidHash = sidHash(sid)
                startDiscoveryLocked()
            } else {
                stopDiscoveryLocked()
                discoveredByHash.clear()
                serviceNameToHash.clear()
                failedUntilByHash.clear()
            }
        }
    }

    fun stopAll() {
        syncState(serve = false, discover = false)
    }

    private fun startServerLocked() {
        if (serverRunning.get() && serverSocket != null && boundPort > 0) return
        try {
            val ss = newServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress("0.0.0.0", 0))
            }
            serverSocket = ss
            boundPort = ss.localPort
            serverRunning.set(true)
            workerExec.execute {
                while (serverRunning.get() && serverSocket === ss) {
                    val sock = try {
                        ss.accept()
                    } catch (_: Exception) {
                        break
                    }
                    // A pending accept() can still return a connection after close(). Do not serve it.
                    if (!serverRunning.get() || serverSocket !== ss) {
                        runCatching { sock.close() }
                        break
                    }
                    workerExec.execute { handleClientSocket(sock) }
                }
            }
        } catch (_: Exception) {
            stopServerLocked()
        }
    }

    private fun stopServerLocked() {
        serverRunning.set(false)
        boundPort = 0
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    private fun handleClientSocket(socket: Socket) {
        socket.use { s ->
            runCatching {
                s.soTimeout = SOCKET_TIMEOUT_MS
                val input = BufferedInputStream(s.getInputStream())
                val headerBytes = readUntilHeadersEnd(input) ?: return
                val headerText = String(headerBytes, StandardCharsets.ISO_8859_1)
                val lines = headerText.split("\r\n")
                if (lines.isEmpty()) return
                val parts = lines[0].trim().split(" ")
                if (parts.size < 2) return
                val method = parts[0].uppercase()
                val rawPath = parts[1].substringBefore('?')

                var contentLength = 0
                for (i in 1 until lines.size) {
                    val line = lines[i]
                    val colon = line.indexOf(':')
                    if (colon <= 0) continue
                    val name = line.substring(0, colon).trim()
                    val value = line.substring(colon + 1).trim()
                    if (name.equals("content-length", ignoreCase = true)) {
                        contentLength = value.toIntOrNull() ?: -1
                    }
                }

                val match = E2EE_PATH_RE.matchEntire(rawPath)
                if (method != "POST" || match == null) {
                    writeJsonResponse(s, 404, """{"error":"e2ee_only_endpoint"}""")
                    return
                }
                if (contentLength < 0 || contentLength > MAX_BODY_BYTES) {
                    writeJsonResponse(s, 413, """{"error":"payload_too_large"}""")
                    return
                }

                val bodyBytes = readExactBytes(input, contentLength)
                val bodyJson = runCatching { JSONObject(String(bodyBytes, StandardCharsets.UTF_8)) }.getOrNull()
                if (bodyJson == null) {
                    writeJsonResponse(s, 400, """{"error":"invalid_json"}""")
                    return
                }
                val kid = bodyJson.optString("kid", "").trim()
                val iv = bodyJson.optString("iv", "")
                val ct = bodyJson.optString("ct", "")
                if (kid.isEmpty() || iv.isEmpty() || ct.isEmpty()) {
                    writeJsonResponse(s, 400, """{"error":"invalid_e2ee_envelope"}""")
                    return
                }

                val sid = match.groupValues[1]
                val res = onE2eeEnvelope(sid, kid, iv, ct)
                if (res.ok) {
                    val out = JSONObject()
                        .put("iv", res.ivB64)
                        .put("ct", res.ctB64)
                        .toString()
                    writeJsonResponse(s, 200, out)
                } else {
                    val out = JSONObject()
                        .put("error", res.error.ifBlank { "e2ee_error" })
                        .toString()
                    writeJsonResponse(s, res.httpStatus, out)
                }
            }
        }
    }

    private fun readUntilHeadersEnd(input: BufferedInputStream): ByteArray? {
        val baos = ByteArrayOutputStream(512)
        var state = 0
        while (baos.size() < 16 * 1024) {
            val b = input.read()
            if (b < 0) return null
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
        return null
    }

    private fun readExactBytes(input: BufferedInputStream, len: Int): ByteArray {
        val buf = ByteArray(len)
        var offset = 0
        while (offset < len) {
            val n = input.read(buf, offset, len - offset)
            if (n <= 0) break
            offset += n
        }
        return if (offset == len) buf else buf.copyOf(offset)
    }

    private fun writeJsonResponse(socket: Socket, status: Int, jsonBody: String) {
        val bodyBytes = jsonBody.toByteArray(StandardCharsets.UTF_8)
        val reason = when (status) {
            200 -> "OK"
            400 -> "Bad Request"
            403 -> "Forbidden"
            404 -> "Not Found"
            413 -> "Payload Too Large"
            else -> "Error"
        }
        val header = "HTTP/1.1 $status $reason\r\n" +
            "Content-Type: application/json; charset=utf-8\r\n" +
            "Content-Length: ${bodyBytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        val out = socket.getOutputStream()
        out.write(header.toByteArray(StandardCharsets.ISO_8859_1))
        out.write(bodyBytes)
        out.flush()
    }

    // ---- Android NSD (mDNS) ----

    private fun getNsdManager(): NsdManager? {
        val ctx = context ?: return null
        return runCatching { ctx.getSystemService(Context.NSD_SERVICE) as? NsdManager }.getOrNull()
    }

    private fun startAdvertisingLocked(sidHashHex: String, port: Int) {
        if (port <= 0 || sidHashHex.isEmpty() || registrationListener != null) return
        val nsd = getNsdManager() ?: return
        val info = NsdServiceInfo().apply {
            serviceName = "mt-${sidHashHex.take(8)}"
            serviceType = SERVICE_TYPE
            this.port = port
            setAttribute("h", sidHashHex)
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {}
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                synchronized(lock) { registrationListener = null }
            }
            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {}
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
        }
        registrationListener = listener
        runCatching {
            nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
        }.onFailure {
            registrationListener = null
        }
    }

    private fun stopAdvertisingLocked() {
        val listener = registrationListener ?: return
        registrationListener = null
        val nsd = getNsdManager() ?: return
        runCatching { nsd.unregisterService(listener) }
    }

    private fun startDiscoveryLocked() {
        if (discoveryListener != null) return
        val ctx = context ?: return
        val nsd = getNsdManager() ?: return

        runCatching {
            val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            if (wm != null && multicastLock == null) {
                multicastLock = wm.createMulticastLock("methings-peer-nsd").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        }

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                synchronized(lock) { discoveryListener = null }
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onDiscoveryStopped(serviceType: String) {}

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                val sName = serviceInfo.serviceName ?: return
                if (localSidHash.isNotEmpty() && sName.startsWith("mt-${localSidHash.take(8)}")) return
                resolveServiceInfo(nsd, serviceInfo)
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                val sName = serviceInfo.serviceName ?: return
                unregisterServiceInfoCallback(nsd, sName)
                val h = serviceNameToHash.remove(sName)
                if (h != null) {
                    discoveredByHash.remove(h)
                    failedUntilByHash.remove(h)
                }
            }
        }
        discoveryListener = listener
        runCatching {
            nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        }.onFailure {
            discoveryListener = null
        }
    }

    private fun stopDiscoveryLocked() {
        val nsd = getNsdManager()
        if (nsd != null) {
            for (name in serviceInfoCallbacks.keys.toList()) {
                unregisterServiceInfoCallback(nsd, name)
            }
            discoveryListener?.let { l ->
                runCatching { nsd.stopServiceDiscovery(l) }
            }
        }
        discoveryListener = null
        runCatching {
            multicastLock?.let { if (it.isHeld) it.release() }
        }
        multicastLock = null
    }

    private fun resolveServiceInfo(nsd: NsdManager, info: NsdServiceInfo) {
        val sName = info.serviceName ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            if (serviceInfoCallbacks.containsKey(sName)) return
            val cb = object : NsdManager.ServiceInfoCallback {
                override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                    serviceInfoCallbacks.remove(sName)
                }
                override fun onServiceUpdated(updated: NsdServiceInfo) {
                    recordResolvedService(sName, updated)
                }
                override fun onServiceLost() {
                    val h = serviceNameToHash.remove(sName)
                    if (h != null) {
                        discoveredByHash.remove(h)
                        failedUntilByHash.remove(h)
                    }
                }
                override fun onServiceInfoCallbackUnregistered() {
                    serviceInfoCallbacks.remove(sName)
                }
            }
            serviceInfoCallbacks[sName] = cb
            runCatching {
                nsd.registerServiceInfoCallback(info, workerExec, cb)
            }.onFailure {
                serviceInfoCallbacks.remove(sName)
            }
        } else {
            @Suppress("DEPRECATION")
            runCatching {
                nsd.resolveService(info, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
                    override fun onServiceResolved(resolved: NsdServiceInfo) {
                        recordResolvedService(sName, resolved)
                    }
                })
            }
        }
    }

    private fun unregisterServiceInfoCallback(nsd: NsdManager, serviceName: String) {
        val cb = serviceInfoCallbacks.remove(serviceName) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && cb is NsdManager.ServiceInfoCallback) {
            runCatching { nsd.unregisterServiceInfoCallback(cb) }
        }
    }

    private fun recordResolvedService(serviceName: String, resolved: NsdServiceInfo) {
        val hBytes = resolved.attributes["h"] ?: return
        val h = String(hBytes, StandardCharsets.UTF_8).trim().lowercase()
        if (h.length < 16 || h == localSidHash) return
        val port = resolved.port
        if (port <= 0) return

        val addrs: List<InetAddress> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            resolved.hostAddresses
        } else {
            @Suppress("DEPRECATION")
            listOfNotNull(resolved.host)
        }
        val chosen = pickBestAddress(addrs) ?: return
        val hostStr = chosen.hostAddress?.substringBefore('%').orEmpty()
        if (hostStr.isEmpty()) return

        val prev = discoveredByHash[h]
        serviceNameToHash[serviceName] = h
        discoveredByHash[h] = LanPeerEndpoint(host = hostStr, port = port)
        if (prev == null || prev.host != hostStr || prev.port != port) {
            failedUntilByHash.remove(h)
        }
    }

    private fun pickBestAddress(addrs: List<InetAddress>): InetAddress? {
        val usable = addrs.filter { !it.isLoopbackAddress && !it.isAnyLocalAddress && !it.isMulticastAddress }
        if (usable.isEmpty()) return null
        return usable.firstOrNull { it is Inet4Address && it.isSiteLocalAddress }
            ?: usable.firstOrNull { it is Inet4Address }
            ?: usable.first()
    }
}

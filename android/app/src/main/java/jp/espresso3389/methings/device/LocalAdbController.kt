package jp.espresso3389.methings.device

import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.android.AdbMdns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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
        private const val RC_MARKER = "__METHINGS_ADB_RC__"
    }

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val keyDir = File(context.filesDir, "local_adb").apply { mkdirs() }
    private val auditLogFile = File(context.filesDir, "adb_audit.log")
    private val connLock = Any()

    @Volatile private var lastError: String? = null
    @Volatile private var pairingMdns: AdbMdns? = null
    private val discoveredPairingPort = AtomicInteger(0)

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

    fun isConnected(): Boolean = runCatching { manager.isConnected }.getOrDefault(false)

    fun isReady(): Boolean = isEnabled() && isConnected()

    fun startPairingDiscovery() {
        if (pairingMdns?.isRunning == true) return
        runCatching {
            val mdns = AdbMdns(context, AdbMdns.SERVICE_TYPE_TLS_PAIRING) { host: InetAddress?, port: Int ->
                if (host != null && port > 0) {
                    discoveredPairingPort.set(port)
                }
            }
            pairingMdns = mdns
            mdns.start()
        }
    }

    fun stopPairingDiscovery() {
        runCatching { pairingMdns?.stop() }
        pairingMdns = null
        discoveredPairingPort.set(0)
    }

    fun openWirelessDebugSettings(): Result<Unit> {
        return try {
            val intent = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun pair(port: Int?, pairingCode: String): Result<String> = withContext(Dispatchers.IO) {
        val cleanCode = pairingCode.replace(Regex("[^0-9]"), "")
        if (cleanCode.length != 6) {
            val msg = "6-digit pairing code required"
            lastError = msg
            return@withContext Result.failure(IllegalArgumentException(msg))
        }
        val targetPort = (port?.takeIf { it > 0 }) ?: discoveredPairingPort.get()
        if (targetPort <= 0) {
            val msg = "Pairing port not found. Enter the port shown in Wireless Debugging -> Pair device with pairing code."
            lastError = msg
            return@withContext Result.failure(IllegalArgumentException(msg))
        }
        synchronized(connLock) {
            try {
                val ok = manager.pair("127.0.0.1", targetPort, cleanCode)
                if (!ok) {
                    val msg = "Pairing failed (check port $targetPort and 6-digit code)"
                    lastError = msg
                    return@withContext Result.failure(IllegalStateException(msg))
                }
                prefs.edit()
                    .putBoolean(KEY_PAIRED, true)
                    .putBoolean(KEY_ENABLED, true)
                    .apply()
                stopPairingDiscovery()
                lastError = null
                // Immediately auto-connect to the active Wireless Debugging daemon
                val connected = runCatching { manager.autoConnect(context, 6_000L) }.getOrDefault(false)
                val msg = if (connected) "Paired & connected to Wireless ADB!" else "Paired! Tap Connect once Wireless Debugging is ON."
                Result.success(msg)
            } catch (e: Exception) {
                val msg = e.message ?: e.javaClass.simpleName
                lastError = msg
                Result.failure(e)
            }
        }
    }

    suspend fun connect(port: Int? = null): Result<String> = withContext(Dispatchers.IO) {
        synchronized(connLock) {
            try {
                if (manager.isConnected) {
                    lastError = null
                    return@withContext Result.success("Already connected")
                }
                val ok = if (port != null && port > 0) {
                    manager.connect("127.0.0.1", port)
                } else {
                    manager.autoConnect(context, 6_000L)
                }
                if (!ok) {
                    val msg = "Could not find or connect to Wireless Debugging. Make sure Wi-Fi & Wireless Debugging are ON."
                    lastError = msg
                    return@withContext Result.failure(IllegalStateException(msg))
                }
                prefs.edit().putBoolean(KEY_PAIRED, true).putBoolean(KEY_ENABLED, true).apply()
                lastError = null
                Result.success("Connected to Wireless ADB (127.0.0.1)")
            } catch (e: Exception) {
                val msg = e.message ?: e.javaClass.simpleName
                lastError = msg
                Result.failure(e)
            }
        }
    }

    fun disconnect() {
        synchronized(connLock) {
            runCatching { manager.disconnect() }
        }
    }

    private fun ensureConnectedLocked(): Boolean {
        if (!isEnabled()) return false
        if (runCatching { manager.isConnected }.getOrDefault(false)) return true
        if (!isPaired()) return false
        return runCatching { manager.autoConnect(context, 5_000L) }.getOrDefault(false)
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
                val wrapped = "($cleanCmd) 2>&1; printf '\\n${RC_MARKER}%d__\\n' \$?"
                val stream = manager.openStream("shell:$wrapped")
                val baos = ByteArrayOutputStream()
                val readerThread = Thread {
                    try {
                        stream.openInputStream().use { ins ->
                            val buf = ByteArray(8192)
                            while (true) {
                                val n = ins.read(buf)
                                if (n <= 0) break
                                if (baos.size() < MAX_OUTPUT_BYTES) {
                                    baos.write(buf, 0, n.coerceAtMost(MAX_OUTPUT_BYTES - baos.size()))
                                }
                            }
                        }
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
                        stdout = baos.toString(StandardCharsets.UTF_8.name()),
                        stderr = "",
                        error = "Command timed out after ${clampedTimeout}ms",
                    )
                }
                val raw = baos.toString(StandardCharsets.UTF_8.name())
                val markerIdx = raw.lastIndexOf(RC_MARKER)
                var exitCode = 0
                val cleanOut = if (markerIdx >= 0) {
                    val tail = raw.substring(markerIdx + RC_MARKER.length)
                    val endIdx = tail.indexOf("__")
                    if (endIdx > 0) {
                        exitCode = tail.substring(0, endIdx).trim().toIntOrNull() ?: 0
                    }
                    raw.substring(0, markerIdx).trimEnd('\r', '\n')
                } else {
                    raw.trimEnd('\r', '\n')
                }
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
    suspend fun selfInstallApkAndRelaunch(apkFile: File): Result<String> = withContext(Dispatchers.IO) {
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

        synchronized(connLock) {
            if (!ensureConnectedLocked()) {
                return@withContext Result.failure(IllegalStateException("Wireless ADB not connected"))
            }
            try {
                // 1) Stream APK into /data/local/tmp via base64-free binary cat over ADB shell stream
                //    Note: Android `adbd` shell defaults to PTY unless raw, so use base64 to guarantee 100% binary safety!
                val stream = manager.openStream("shell:base64 -d > $stagePath")
                stream.openOutputStream().use { out ->
                    val b64Out = android.util.Base64OutputStream(out, android.util.Base64.NO_CLOSE)
                    apkFile.inputStream().use { ins ->
                        val buf = ByteArray(32 * 1024)
                        while (true) {
                            val n = ins.read(buf)
                            if (n <= 0) break
                            b64Out.write(buf, 0, n)
                        }
                    }
                    b64Out.flush()
                    out.write('\n'.code)
                    out.flush()
                }
                runCatching { stream.close() }
                Thread.sleep(400L)
            } catch (e: Exception) {
                return@withContext Result.failure(IllegalStateException("Failed to stage APK via ADB: ${e.message}", e))
            }
        }

        // 2) Verify staged APK size matches exactly
        val verify = execShell("stat -c %s $stagePath 2>/dev/null || wc -c < $stagePath", timeoutMs = 8_000L)
        val stagedBytes = verify.stdout.trim().toLongOrNull() ?: -1L
        if (stagedBytes != expectedBytes) {
            return@withContext Result.failure(
                IllegalStateException("Staged APK size mismatch: expected=$expectedBytes got=$stagedBytes")
            )
        }

        // 3) Launch detached pm install + am start surviving process death
        val pkg = context.packageName
        val mainActivity = "jp.espresso3389.methings.ui.MainActivity"
        val detachCmd =
            "nohup sh -c '" +
                "sleep 1.2; " +
                "pm install -r -d $stagePath >$logPath 2>&1; " +
                "RC=\$?; echo EXIT=\$RC >>$logPath; " +
                "rm -f $stagePath; " +
                "sleep 0.6; " +
                "am start -n $pkg/$mainActivity >>$logPath 2>&1" +
                "' </dev/null >/dev/null 2>&1 &"

        val launch = execShell(detachCmd, timeoutMs = 8_000L)
        if (!launch.ok) {
            return@withContext Result.failure(IllegalStateException("Failed to launch detached updater: ${launch.error ?: launch.stdout}"))
        }
        appendAudit("SELF_UPDATE detached launched staged=$stagedBytes")
        Result.success("Detached self-update started ($stagedBytes bytes). App will restart automatically in ~5-15s.")
    }

    fun getStatusJson(): JSONObject = JSONObject().apply {
        val paired = isPaired()
        val connected = isConnected()
        val enabled = isEnabled()
        put("paired", paired)
        put("connected", connected)
        put("enabled", enabled)
        put("ready", enabled && connected)
        put("discovered_pairing_port", discoveredPairingPort.get())
        put("last_error", lastError ?: JSONObject.NULL)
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

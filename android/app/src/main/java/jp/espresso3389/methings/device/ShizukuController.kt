package jp.espresso3389.methings.device

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.shizuku.server.IShizukuService
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import rikka.shizuku.Shizuku
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Manages optional Shizuku integration for standalone on-device ADB-shell (UID 2000) execution.
 *
 * Security model:
 * - Disabled by default (`enabled = false`); user must explicitly grant Shizuku permission AND enable it in Settings.
 * - Every command execution is audit-logged to `filesDir/shizuku_audit.jsonl`.
 */
class ShizukuController(private val context: Context) {

    private val prefs = context.getSharedPreferences("shizuku_prefs", Context.MODE_PRIVATE)
    private val auditFile = File(context.filesDir, "shizuku_audit.jsonl")

    @Volatile
    private var binderAlive: Boolean = false

    @Volatile
    var enabled: Boolean = prefs.getBoolean("enabled", false)
        private set

    @Volatile
    private var downloadProgress: Int? = null

    @Volatile
    private var downloadStatus: String? = null

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        binderAlive = true
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        binderAlive = false
    }

    private val permissionListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == REQ_CODE_SHIZUKU && grantResult == PackageManager.PERMISSION_GRANTED) {
            setEnabled(true)
        }
    }

    init {
        runCatching {
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
            Shizuku.addBinderDeadListener(binderDeadListener)
            Shizuku.addRequestPermissionResultListener(permissionListener)
            binderAlive = Shizuku.pingBinder()
        }
    }

    fun isInstalled(): Boolean = runCatching {
        context.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
        true
    }.getOrDefault(false)

    fun isBinderAliveNow(): Boolean {
        val alive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        binderAlive = alive
        return alive
    }

    fun isPermissionGranted(): Boolean {
        if (!isBinderAliveNow()) return false
        return runCatching {
            !Shizuku.isPreV11() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
    }

    fun getUid(): Int {
        if (!isBinderAliveNow()) return -1
        return runCatching { Shizuku.getUid() }.getOrDefault(-1)
    }

    fun setEnabled(value: Boolean) {
        enabled = value
        prefs.edit().putBoolean("enabled", value).apply()
    }

    fun requestPermission(): JSONObject {
        if (!isBinderAliveNow()) {
            return JSONObject()
                .put("ok", false)
                .put("error", "Shizuku service is not running. Open Shizuku app and start it via Wireless Debugging first.")
        }
        if (isPermissionGranted()) {
            setEnabled(true)
            return JSONObject().put("ok", true).put("already_granted", true)
        }
        return runCatching {
            if (Shizuku.isPreV11()) {
                JSONObject().put("ok", false).put("error", "Shizuku pre-v11 is not supported")
            } else {
                Shizuku.requestPermission(REQ_CODE_SHIZUKU)
                JSONObject().put("ok", true).put("requested", true)
            }
        }.getOrElse {
            JSONObject().put("ok", false).put("error", it.message ?: it.javaClass.simpleName)
        }
    }

    fun openShizukuApp(): JSONObject {
        return runCatching {
            val launch = context.packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE)
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(launch)
                JSONObject().put("ok", true).put("opened", "app")
            } else {
                val urlIntent = Intent(Intent.ACTION_VIEW, Uri.parse("https://shizuku.rikka.app/download/")).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(urlIntent)
                JSONObject().put("ok", true).put("opened", "download_page")
            }
        }.getOrElse {
            JSONObject().put("ok", false).put("error", it.message ?: it.javaClass.simpleName)
        }
    }

    fun getStatusJson(): JSONObject {
        val installed = isInstalled()
        val alive = isBinderAliveNow()
        val granted = if (alive) isPermissionGranted() else false
        val uid = if (alive) getUid() else -1
        val mode = when {
            !alive -> "unavailable"
            uid == 0 -> "root"
            uid == 2000 -> "adb_shell"
            else -> "uid_$uid"
        }
        return JSONObject().apply {
            put("installed", installed)
            put("binder_alive", alive)
            put("permission_granted", granted)
            put("enabled", enabled)
            put("ready", installed && alive && granted && enabled)
            put("service_bound", alive && granted)
            put("uid", uid)
            put("mode", mode)
            if (downloadProgress != null) put("download_progress", downloadProgress)
            if (downloadStatus != null) put("download_status", downloadStatus)
        }
    }

    /**
     * One-tap Shizuku APK download from official RikkaApps/Shizuku GitHub Releases
     * and launch Android's package installer via FileProvider.
     */
    suspend fun downloadAndInstallApk(): Result<Unit> = withContext(Dispatchers.IO) {
        if (downloadProgress != null) return@withContext Result.success(Unit)
        try {
            if (!context.packageManager.canRequestPackageInstalls()) {
                downloadStatus = "「不明なアプリのインストール」を許可してから再度お試しください。"
                val permIntent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${context.packageName}")
                ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                context.startActivity(permIntent)
                return@withContext Result.failure(IllegalStateException("Install permission required"))
            }

            downloadProgress = 5
            downloadStatus = "Shizuku 最新版を確認中..."
            val apiReq = Request.Builder()
                .url("https://api.github.com/repos/RikkaApps/Shizuku/releases/latest")
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "methings-v2")
                .build()
            val apkUrl = httpClient.newCall(apiReq).execute().use { resp ->
                if (!resp.isSuccessful) throw IllegalStateException("GitHub API HTTP ${resp.code}")
                val root = JSONObject(resp.body?.string().orEmpty())
                val assets = root.optJSONArray("assets")
                var found: String? = null
                if (assets != null) {
                    for (i in 0 until assets.length()) {
                        val a = assets.optJSONObject(i) ?: continue
                        val name = a.optString("name", "")
                        if (name.endsWith(".apk", ignoreCase = true)) {
                            found = a.optString("browser_download_url", "").takeIf { it.isNotBlank() }
                            break
                        }
                    }
                }
                found ?: throw IllegalStateException("Shizuku APK asset not found in latest release")
            }

            downloadProgress = 12
            downloadStatus = "Shizuku APK をダウンロード中..."
            val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
            val outFile = File(updatesDir, "shizuku-latest.apk")
            val dlReq = Request.Builder().url(apkUrl).header("User-Agent", "methings-v2").build()
            httpClient.newCall(dlReq).execute().use { resp ->
                if (!resp.isSuccessful) throw IllegalStateException("Download HTTP ${resp.code}")
                val body = resp.body ?: throw IllegalStateException("Empty APK body")
                val total = body.contentLength().coerceAtLeast(1L)
                body.byteStream().use { input ->
                    outFile.outputStream().use { output ->
                        val buf = ByteArray(16_384)
                        var readTotal = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            output.write(buf, 0, n)
                            readTotal += n
                            downloadProgress = (12 + ((readTotal * 88) / total).toInt()).coerceIn(12, 99)
                        }
                    }
                }
            }

            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", outFile)
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(installIntent)
            downloadProgress = null
            downloadStatus = "インストーラを開きました。完了後に戻ってください。"
            Result.success(Unit)
        } catch (e: Exception) {
            downloadProgress = null
            downloadStatus = "ダウンロード失敗: ${e.message}"
            Result.failure(e)
        }
    }

    suspend fun exec(command: String, timeoutSec: Int = 15): JSONObject = withContext(Dispatchers.IO) {
        val cmd = command.trim()
        if (cmd.isEmpty()) {
            return@withContext JSONObject().put("ok", false).put("error", "command is required")
        }
        if (!isInstalled()) {
            return@withContext JSONObject()
                .put("ok", false)
                .put("error", "Shizuku app is not installed. Install Shizuku from Settings first.")
        }
        if (!isBinderAliveNow()) {
            return@withContext JSONObject()
                .put("ok", false)
                .put("error", "Shizuku is not running. Open Shizuku and start via Wireless Debugging.")
        }
        if (!isPermissionGranted()) {
            return@withContext JSONObject()
                .put("ok", false)
                .put("error", "Shizuku permission not granted. Grant permission in me.things Settings.")
        }
        if (!enabled) {
            return@withContext JSONObject()
                .put("ok", false)
                .put("error", "Shizuku execution is turned OFF in me.things Settings. Enable it first.")
        }

        val t0 = System.currentTimeMillis()
        val limitMs = timeoutSec.coerceIn(1, 60) * 1000L
        val res = runCatching {
            val binder = Shizuku.getBinder()
                ?: throw IllegalStateException("Shizuku binder is null")
            val svc = IShizukuService.Stub.asInterface(binder)
                ?: throw IllegalStateException("IShizukuService unavailable")
            val proc = svc.newProcess(arrayOf("sh", "-c", cmd), null, null)
                ?: throw IllegalStateException("Shizuku newProcess returned null")

            val outBuf = ByteArrayOutputStream()
            val errBuf = ByteArrayOutputStream()
            val tOut = Thread {
                runCatching {
                    ParcelFileDescriptor.AutoCloseInputStream(proc.inputStream).use { copyCapped(it, outBuf, MAX_CAPTURE_BYTES) }
                }
            }.apply { start() }
            val tErr = Thread {
                runCatching {
                    ParcelFileDescriptor.AutoCloseInputStream(proc.errorStream).use { copyCapped(it, errBuf, MAX_CAPTURE_BYTES) }
                }
            }.apply { start() }

            val exitHolder = AtomicInteger(-1)
            val tWait = Thread {
                runCatching { exitHolder.set(proc.waitFor()) }
            }.apply { start() }
            tWait.join(limitMs)
            val timedOut = tWait.isAlive
            if (timedOut) {
                runCatching { proc.destroy() }
            }
            tOut.join(1_500L)
            tErr.join(1_500L)
            runCatching { proc.destroy() }

            val exitCode = if (timedOut) -1 else exitHolder.get()
            JSONObject()
                .put("ok", !timedOut && exitCode == 0)
                .put("exit_code", exitCode)
                .put("timed_out", timedOut)
                .put("uid", getUid())
                .put("stdout", outBuf.toString("UTF-8"))
                .put("stderr", errBuf.toString("UTF-8"))
        }.getOrElse { ex ->
            JSONObject()
                .put("ok", false)
                .put("error", ex.message ?: ex.javaClass.simpleName)
        }

        val durMs = System.currentTimeMillis() - t0
        res.put("duration_ms", durMs)
        appendAudit(cmd, res.optBoolean("ok", false), res.optInt("exit_code", -1), durMs)
        res
    }

    private fun copyCapped(input: InputStream, out: ByteArrayOutputStream, maxBytes: Int) {
        val chunk = ByteArray(4096)
        var total = 0
        while (true) {
            val n = input.read(chunk)
            if (n <= 0) break
            val remain = maxBytes - total
            if (remain > 0) {
                val toWrite = minOf(n, remain)
                out.write(chunk, 0, toWrite)
                total += toWrite
            }
        }
    }

    private fun appendAudit(command: String, ok: Boolean, exitCode: Int, durationMs: Long) {
        runCatching {
            val line = JSONObject()
                .put("ts", System.currentTimeMillis())
                .put("ok", ok)
                .put("exit_code", exitCode)
                .put("duration_ms", durationMs)
                .put("command", command.take(500))
                .toString()
            auditFile.appendText("$line\n")
        }
    }

    companion object {
        private const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
        private const val REQ_CODE_SHIZUKU = 33891
        private const val MAX_CAPTURE_BYTES = 16_384
    }
}

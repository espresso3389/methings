package jp.espresso3389.methings.device

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.IBinder
import android.provider.Settings
import androidx.core.content.FileProvider
import jp.espresso3389.methings.BuildConfig
import jp.espresso3389.methings.shizuku.IShizukuShellService
import jp.espresso3389.methings.shizuku.ShizukuShellUserService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import rikka.shizuku.Shizuku
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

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
    private var shellService: IShizukuShellService? = null

    private val pendingBind = AtomicReference<CompletableDeferred<IShizukuShellService?>?>(null)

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
        shellService = null
    }

    private val permissionListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == REQ_CODE_SHIZUKU && grantResult == PackageManager.PERMISSION_GRANTED) {
            // Keep explicit user toggle honored; user can also turn ON immediately
            setEnabled(true)
        }
    }

    private val userServiceArgs: Shizuku.UserServiceArgs by lazy {
        Shizuku.UserServiceArgs(
            ComponentName(BuildConfig.APPLICATION_ID, ShizukuShellUserService::class.java.name)
        )
            .daemon(false)
            .processNameSuffix("shizuku_shell")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val svc = if (binder != null && binder.pingBinder()) {
                IShizukuShellService.Stub.asInterface(binder)
            } else {
                null
            }
            shellService = svc
            pendingBind.getAndSet(null)?.complete(svc)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            shellService = null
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
        if (!alive) shellService = null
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
        if (!value) {
            unbindServiceQuietly()
        }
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
        val bound = shellService?.asBinder()?.pingBinder() == true
        return JSONObject().apply {
            put("installed", installed)
            put("binder_alive", alive)
            put("permission_granted", granted)
            put("enabled", enabled)
            put("ready", installed && alive && granted && enabled)
            put("service_bound", bound)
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

    private suspend fun ensureService(): IShizukuShellService? {
        val existing = shellService
        if (existing != null && existing.asBinder().pingBinder()) {
            return existing
        }
        shellService = null
        val deferred = CompletableDeferred<IShizukuShellService?>()
        pendingBind.getAndSet(deferred)?.complete(null)
        val bindRes = runCatching {
            Shizuku.bindUserService(userServiceArgs, serviceConnection)
        }
        if (bindRes.isFailure) {
            pendingBind.compareAndSet(deferred, null)
            return null
        }
        return withTimeoutOrNull(4_500L) { deferred.await() }
    }

    private fun unbindServiceQuietly() {
        runCatching { Shizuku.unbindUserService(userServiceArgs, serviceConnection, true) }
        shellService = null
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
        val svc = ensureService()
            ?: return@withContext JSONObject()
                .put("ok", false)
                .put("error", "Failed to bind Shizuku UserService (check Shizuku app status)")

        val raw = runCatching {
            svc.exec(cmd, timeoutSec.coerceIn(1, 60))
        }.getOrElse { ex ->
            shellService = null
            JSONObject()
                .put("ok", false)
                .put("error", ex.message ?: ex.javaClass.simpleName)
                .toString()
        }
        val res = runCatching { JSONObject(raw) }.getOrElse {
            JSONObject().put("ok", false).put("error", "Invalid response from Shizuku service")
        }
        val durMs = System.currentTimeMillis() - t0
        res.put("duration_ms", durMs)
        appendAudit(cmd, res.optBoolean("ok", false), res.optInt("exit_code", -1), durMs)
        res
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
    }
}

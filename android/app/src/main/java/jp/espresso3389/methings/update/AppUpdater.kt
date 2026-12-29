package jp.espresso3389.methings.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import jp.espresso3389.methings.BuildConfig
import jp.espresso3389.methings.body.BootstrapLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

data class UpdateManifest(
    val versionCode: Int,
    val versionName: String,
    val apkUrl: String,
    val sha256: String,
    val sizeBytes: Long,
    val notes: String,
    val publishedAt: String,
)

data class UpdateCheckResult(
    val currentVersionCode: Int,
    val currentVersionName: String,
    val manifest: UpdateManifest,
    val hasUpdate: Boolean,
)

data class UpdateBlocker(
    val id: String,
    val label: String,
    val detail: String = "",
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("label", label)
        if (detail.isNotBlank()) put("detail", detail)
    }
}

data class OtaProgressState(
    val phase: String = "idle", // idle | checking | downloading | verifying | waiting_blockers | installing | restarting | error
    val targetVersion: String = "",
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val percent: Int = 0,
    val detail: String = "",
    val method: String = "",
    val error: String = "",
    val blockers: List<UpdateBlocker> = emptyList(),
) {
    fun isBusy(): Boolean = phase in BUSY_PHASES

    companion object {
        private val BUSY_PHASES = setOf("checking", "downloading", "verifying", "waiting_blockers", "installing", "restarting")
    }
}

class AppUpdater(private val context: Context) {

    @Volatile
    private var otaState: OtaProgressState = OtaProgressState()

    @Volatile
    private var lastDownloadedApk: File? = null

    @Volatile
    private var latestCheckResult: UpdateCheckResult? = null

    @Volatile
    private var lastCheckMs: Long = 0L

    @Volatile
    private var forceInterruptBlockers: Boolean = false

    @Volatile
    private var lastAutoFailedVersionCode: Int = 0

    @Volatile
    private var lastAutoFailCount: Int = 0

    @Volatile
    private var lastAutoFailAtMs: Long = 0L

    @Volatile
    private var lastAutoSkipReason: String = ""

    fun getState(): OtaProgressState = otaState

    fun getLatestCheckResult(): UpdateCheckResult? = latestCheckResult

    fun isBusy(): Boolean = otaState.isBusy()

    fun requestForceInterruptBlockers() {
        forceInterruptBlockers = true
    }

    fun isForceInterruptRequested(): Boolean = forceInterruptBlockers

    fun clearForceInterruptRequested() {
        forceInterruptBlockers = false
    }

    fun setState(next: OtaProgressState) {
        otaState = next
    }

    fun setLastDownloadedApk(file: File?) {
        lastDownloadedApk = file
    }

    fun getLastDownloadedApk(): File? = lastDownloadedApk?.takeIf { it.exists() && it.length() > 0L }

    fun resetState() {
        forceInterruptBlockers = false
        otaState = OtaProgressState()
    }

    fun clearAutoUpdateFailure() {
        lastAutoFailedVersionCode = 0
        lastAutoFailCount = 0
        lastAutoFailAtMs = 0L
        lastAutoSkipReason = ""
    }

    fun setLastAutoSkipReason(reason: String) {
        lastAutoSkipReason = reason
    }

    fun recordAutoUpdateFailure(versionCode: Int, reason: String, nowMs: Long = System.currentTimeMillis()) {
        if (lastAutoFailedVersionCode == versionCode) {
            lastAutoFailCount += 1
        } else {
            lastAutoFailedVersionCode = versionCode
            lastAutoFailCount = 1
        }
        lastAutoFailAtMs = nowMs
        lastAutoSkipReason = reason
    }

    fun canAttemptAutoUpdate(
        autoUpdateEnabled: Boolean,
        check: UpdateCheckResult,
        adbReady: Boolean,
        hasBlockers: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ): Pair<Boolean, String> = shouldAttemptAutoUpdate(
        autoUpdateEnabled = autoUpdateEnabled,
        hasUpdate = check.hasUpdate && isNewer(check.manifest.versionCode, BuildConfig.VERSION_CODE),
        targetVersionCode = check.manifest.versionCode,
        isBusy = isBusy(),
        adbReady = adbReady,
        hasBlockers = hasBlockers,
        lastFailedVersionCode = lastAutoFailedVersionCode,
        failCount = lastAutoFailCount,
        lastFailAtMs = lastAutoFailAtMs,
        nowMs = nowMs,
    )

    fun resetErrorIfNeeded() {
        if (otaState.phase == "error") {
            otaState = OtaProgressState()
        }
    }

    fun getStatusJson(autoUpdateEnabled: Boolean = true): JSONObject {
        val s = otaState
        val latest = latestCheckResult
        val hasUpd = latest != null && isNewer(latest.manifest.versionCode, BuildConfig.VERSION_CODE)
        return JSONObject().apply {
            put("phase", s.phase)
            put("busy", isBusy())
            put("auto_update_enabled", autoUpdateEnabled)
            put("auto_fail_count", lastAutoFailCount)
            put("auto_failed_version_code", lastAutoFailedVersionCode)
            put("auto_skip_reason", lastAutoSkipReason)
            put("target_version", s.targetVersion)
            put("downloaded_bytes", s.downloadedBytes)
            put("total_bytes", s.totalBytes)
            put("percent", s.percent)
            put("detail", s.detail)
            put("method", s.method)
            put("error", s.error)
            put("has_update", hasUpd)
            put("latest_version", latest?.manifest?.versionName ?: "")
            put("latest_version_code", latest?.manifest?.versionCode ?: 0)
            put("notes", latest?.manifest?.notes ?: "")
            put("last_checked_ms", lastCheckMs)
            put("blockers", org.json.JSONArray().apply {
                for (b in s.blockers) put(b.toJson())
            })
        }
    }

    suspend fun checkForUpdateIfDue(
        serverBaseUrl: String,
        intervalMs: Long = 6L * 60L * 60L * 1000L,
        force: Boolean = false,
    ): Result<UpdateCheckResult>? {
        if (isBusy()) return null
        val now = System.currentTimeMillis()
        if (!force && lastCheckMs > 0L && (now - lastCheckMs) < intervalMs) return null
        return checkForUpdate(serverBaseUrl)
    }

    companion object {
        const val MAX_AUTO_UPDATE_RETRIES = 3
        const val AUTO_UPDATE_RETRY_BACKOFF_MS = 60L * 60L * 1000L

        fun parseManifest(jsonText: String): UpdateManifest {
            val obj = JSONObject(jsonText)
            return UpdateManifest(
                versionCode = obj.getInt("versionCode"),
                versionName = obj.getString("versionName"),
                apkUrl = obj.getString("apkUrl"),
                sha256 = obj.optString("sha256", "").lowercase(),
                sizeBytes = obj.optLong("sizeBytes", 0L),
                notes = obj.optString("notes", ""),
                publishedAt = obj.optString("publishedAt", ""),
            )
        }

        fun isNewer(remoteVersionCode: Int, currentVersionCode: Int): Boolean =
            remoteVersionCode > currentVersionCode

        fun shouldAttemptAutoUpdate(
            autoUpdateEnabled: Boolean,
            hasUpdate: Boolean,
            targetVersionCode: Int,
            isBusy: Boolean,
            adbReady: Boolean,
            hasBlockers: Boolean,
            lastFailedVersionCode: Int,
            failCount: Int,
            lastFailAtMs: Long,
            nowMs: Long,
            maxRetries: Int = MAX_AUTO_UPDATE_RETRIES,
            baseBackoffMs: Long = AUTO_UPDATE_RETRY_BACKOFF_MS,
        ): Pair<Boolean, String> {
            if (!autoUpdateEnabled) return false to "disabled"
            if (!hasUpdate) return false to "up_to_date"
            if (isBusy) return false to "busy"
            if (!adbReady) return false to "adb_not_ready"
            if (hasBlockers) return false to "blockers_active"
            if (lastFailedVersionCode == targetVersionCode && failCount > 0) {
                if (failCount >= maxRetries) return false to "max_retries_reached"
                val waitMs = baseBackoffMs * failCount.toLong()
                if (nowMs - lastFailAtMs < waitMs) return false to "retry_backoff"
            }
            return true to ""
        }
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .build()

    fun canInstallPackages(): Boolean = context.packageManager.canRequestPackageInstalls()

    fun createInstallPermissionIntent(): Intent =
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))

    fun createInstallIntent(apkFile: File): Intent {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile
        )
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    /** The installed APK as offered to paired devices, or null when it is split into several files or signed for this device only. */
    fun installedApk(): Pair<File, PeerApkInfo>? {
        val appInfo = context.applicationInfo
        if (!appInfo.splitSourceDirs.isNullOrEmpty() || BootstrapLink.isBody(context)) return null
        val apk = File(appInfo.sourceDir ?: return null)
        val info = installedApkInfo ?: PeerApkInfo(
            versionCode = BuildConfig.VERSION_CODE,
            versionName = BuildConfig.VERSION_NAME,
            sizeBytes = apk.length(),
            sha256 = PeerAppUpdate.sha256Of(apk),
        ).also { installedApkInfo = it }
        return apk to info
    }

    @Volatile
    private var installedApkInfo: PeerApkInfo? = null

    /** Shares the name used by [downloadApk], so that only one APK is ever kept in the cache. */
    fun peerApkFile(): File = File(File(context.cacheDir, "updates").apply { mkdirs() }, "methings-v2-update.apk")

    /** Rejects anything but a newer build of this app signed with the same certificate. */
    fun verifyPeerApk(apk: File, info: PeerApkInfo) {
        val pm = context.packageManager
        val flags = PackageManager.GET_SIGNING_CERTIFICATES
        val archive = checkNotNull(pm.getPackageArchiveInfo(apk.absolutePath, flags)) { "Invalid APK" }
        check(archive.packageName == context.packageName) { "The APK is a different app" }
        check(archive.longVersionCode == info.versionCode.toLong()) { "The APK version does not match the offer" }
        check(archive.longVersionCode > BuildConfig.VERSION_CODE) { "The APK is not newer" }
        val offered = signerDigests(archive)
        check(offered.isNotEmpty() && offered == signerDigests(pm.getPackageInfo(context.packageName, flags))) {
            "The APK is signed with a different certificate"
        }
    }

    private fun signerDigests(pkg: PackageInfo): Set<String> =
        pkg.signingInfo?.apkContentsSigners.orEmpty().map { sig ->
            MessageDigest.getInstance("SHA-256").digest(sig.toByteArray()).joinToString("") { "%02x".format(it) }
        }.toSet()

    suspend fun checkForUpdate(serverBaseUrl: String): Result<UpdateCheckResult> = withContext(Dispatchers.IO) {
        runCatching {
            // An official release would undo what the user's agent has changed.
            check(!BootstrapLink.isBody(context) || BuildConfig.OFFICIAL_RELEASE) {
                "This me.things was changed on this phone. An official version can be installed from the bootstrap app"
            }
            val cleanBase = serverBaseUrl.trim().trimEnd('/')
            require(cleanBase.startsWith("http://") || cleanBase.startsWith("https://")) {
                "Update Server URL must start with https:// (or http://)"
            }
            val manifestUrl = if (cleanBase.endsWith("/latest.json")) cleanBase else "$cleanBase/latest.json"
            val req = Request.Builder().url(manifestUrl).get().build()
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    throw IllegalStateException("Update check failed: HTTP ${resp.code} (${body.take(120)})")
                }
                val manifest = parseManifest(body)
                val result = UpdateCheckResult(
                    currentVersionCode = BuildConfig.VERSION_CODE,
                    currentVersionName = BuildConfig.VERSION_NAME,
                    manifest = manifest,
                    hasUpdate = isNewer(manifest.versionCode, BuildConfig.VERSION_CODE),
                )
                latestCheckResult = result
                lastCheckMs = System.currentTimeMillis()
                result
            }
        }
    }

    suspend fun downloadApk(
        manifest: UpdateManifest,
        onByteProgress: ((downloadedBytes: Long, totalBytes: Long, percent: Int) -> Unit)? = null,
        onVerifying: (() -> Unit)? = null,
        onProgress: (percent: Int) -> Unit = {},
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val dir = File(context.cacheDir, "updates").apply { mkdirs() }
            val outFile = File(dir, "methings-v2-update.apk")
            val tmpFile = File(dir, "methings-v2-update.apk.part")

            val req = Request.Builder().url(manifest.apkUrl).get().build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IllegalStateException("APK download failed: HTTP ${resp.code}")
                }
                val body = resp.body ?: throw IllegalStateException("Empty APK response")
                val totalBytes = body.contentLength().takeIf { it > 0 } ?: manifest.sizeBytes
                val digest = MessageDigest.getInstance("SHA-256")

                body.byteStream().use { input ->
                    FileOutputStream(tmpFile).use { output ->
                        val buf = ByteArray(16 * 1024)
                        var downloaded = 0L
                        var lastPct = -1
                        var lastEmitMs = 0L
                        onByteProgress?.invoke(0L, totalBytes, 0)
                        while (true) {
                            val read = input.read(buf)
                            if (read <= 0) break
                            output.write(buf, 0, read)
                            digest.update(buf, 0, read)
                            downloaded += read
                            val pct = if (totalBytes > 0) ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100) else 0
                            val now = System.currentTimeMillis()
                            if (pct != lastPct || (now - lastEmitMs) >= 200L) {
                                lastPct = pct
                                lastEmitMs = now
                                onProgress(pct)
                                onByteProgress?.invoke(downloaded, totalBytes, pct)
                            }
                        }
                        onByteProgress?.invoke(downloaded, if (totalBytes > 0) totalBytes else downloaded, 100)
                    }
                }

                onVerifying?.invoke()
                val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
                if (manifest.sha256.isNotBlank() && actualSha != manifest.sha256.lowercase()) {
                    tmpFile.delete()
                    throw IllegalStateException("SHA-256 mismatch! Expected ${manifest.sha256.take(12)}..., got ${actualSha.take(12)}...")
                }

                if (outFile.exists()) outFile.delete()
                if (!tmpFile.renameTo(outFile)) {
                    tmpFile.copyTo(outFile, overwrite = true)
                    tmpFile.delete()
                }
                onProgress(100)
                outFile
            }
        }
    }
}

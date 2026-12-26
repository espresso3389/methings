package jp.espresso3389.methings.device

import android.content.Context
import android.os.StatFs
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import jp.espresso3389.methings.util.SharedFiles

data class StorageFsStats(
    val totalBytes: Long,
    val freeBytes: Long,
) {
    val usedBytes: Long get() = (totalBytes - freeBytes).coerceAtLeast(0L)
    val usedPct: Double
        get() = if (totalBytes > 0L) kotlin.math.round((usedBytes.toDouble() / totalBytes.toDouble()) * 1000.0) / 10.0 else 0.0

    fun toJson(): JSONObject = JSONObject().apply {
        put("total_bytes", totalBytes)
        put("free_bytes", freeBytes)
        put("used_bytes", usedBytes)
        put("used_pct", usedPct)
    }
}

/**
 * Monitors Android + Linux (Termux / AVF) disk usage, flash write-burst activity,
 * and performs safe, allowlisted cleanup without ever deleting protected user data
 * (active sessions, apps, credentials, Brain memory, or workspace files).
 */
class StorageHealthManager(
    private val filesDir: File,
    private val cacheDir: File,
    private val sharedFilesDir: File,
    private val fsStatsProvider: () -> StorageFsStats,
    private val activeSessionIdsProvider: () -> Set<String> = { emptySet() },
    private val linuxHealthFetcher: ((keepSessions: Set<String>, maxAgeDays: Int) -> JSONObject?)? = null,
    private val linuxCleanExecutor: ((mode: String, categories: List<String>, keepSessions: Set<String>, maxAgeDays: Int, runFstrim: Boolean) -> JSONObject?)? = null,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    constructor(
        context: Context,
        activeSessionIdsProvider: () -> Set<String>,
        linuxHealthFetcher: (keepSessions: Set<String>, maxAgeDays: Int) -> JSONObject?,
        linuxCleanExecutor: (mode: String, categories: List<String>, keepSessions: Set<String>, maxAgeDays: Int, runFstrim: Boolean) -> JSONObject?,
    ) : this(
        filesDir = context.filesDir,
        cacheDir = context.cacheDir,
        sharedFilesDir = SharedFiles(context).dir(),
        fsStatsProvider = { readAndroidStatFs(context.filesDir) },
        activeSessionIdsProvider = activeSessionIdsProvider,
        linuxHealthFetcher = linuxHealthFetcher,
        linuxCleanExecutor = linuxCleanExecutor,
    )

    companion object {
        const val WARN_FREE_ANDROID_BYTES = 3L * 1024 * 1024 * 1024
        const val CRIT_FREE_ANDROID_BYTES = 1L * 1024 * 1024 * 1024
        const val WARN_FREE_LINUX_BYTES = 2L * 1024 * 1024 * 1024
        const val CRIT_FREE_LINUX_BYTES = 1L * 1024 * 1024 * 1024
        const val WARN_SAFE_BLOAT_BYTES = 500L * 1024 * 1024

        private val ANDROID_SAFE_CATEGORIES = setOf("android_ota_apks", "android_temp_caches")
        private val ANDROID_DEEP_CATEGORIES = setOf("android_shared_files_old")
        private val LINUX_CATEGORIES = setOf(
            "linux_runner_logs",
            "linux_app_logs",
            "linux_pkg_caches",
            "linux_cli_logs",
            "linux_orphan_sessions",
        )

        fun readAndroidStatFs(dir: File): StorageFsStats = runCatching {
            val st = StatFs(dir.absolutePath)
            StorageFsStats(
                totalBytes = st.totalBytes,
                freeBytes = st.availableBytes,
            )
        }.getOrDefault(StorageFsStats(0L, 0L))
    }

    @Volatile
    private var lastSnapshotJson: JSONObject? = null

    fun getLastSnapshot(): JSONObject? = lastSnapshotJson

    /**
     * Lightweight, strictly safe startup hygiene (only removes expired temp caches > 24h
     * and stale OTA APKs > 24h; never touches user sessions, apps, shared files, or memory).
     */
    fun runStartupHygiene(): Long {
        val now = clockMs()
        val age24h = 24L * 3600L * 1000L
        var freed = 0L
        freed += deleteOldFilesInDir(File(cacheDir, "attachments"), now, age24h)
        freed += deleteOldFilesInDir(File(cacheDir, "creation_transfers"), now, age24h)
        freed += deleteOldFilesInDir(File(cacheDir, "share_tmp"), now, age24h)
        freed += deleteOldFilesInDir(File(cacheDir, "ota"), now, age24h)
        return freed
    }

    fun inspect(maxAgeDays: Int = 14): JSONObject {
        val clampedDays = maxAgeDays.coerceIn(1, 365)
        val now = clockMs()
        val androidFs = fsStatsProvider()
        val keepSessions = runCatching { activeSessionIdsProvider() }.getOrDefault(emptySet())

        // Android safe categories
        val (otaBytes, otaCount) = measureOldFilesInDir(File(cacheDir, "ota"), now, 3600_000L)
        val (attBytes, attCount) = measureOldFilesInDir(File(cacheDir, "attachments"), now, 24L * 3600_000L)
        val (xferBytes, xferCount) = measureOldFilesInDir(File(cacheDir, "creation_transfers"), now, 3600_000L)
        val (shareTmpBytes, shareTmpCount) = measureOldFilesInDir(File(cacheDir, "share_tmp"), now, 3600_000L)
        val tempBytes = attBytes + xferBytes + shareTmpBytes
        val tempCount = attCount + xferCount + shareTmpCount

        // Android deep category: old shared files (> maxAgeDays)
        val (sharedOldBytes, sharedOldCount) = measureOldFilesInDir(
            sharedFilesDir,
            now,
            clampedDays.toLong() * 86_400_000L,
        )

        // Protected Android data (informational only; NEVER deleted)
        val (sessionsBytes, _) = measureDirTotal(File(filesDir, "sessions"))
        val (webAppsBytes, _) = measureDirTotal(File(filesDir, "web_apps"))
        val (brainBytes, _) = measureDirTotal(File(filesDir, "brain"))
        val (jsLibBytes, _) = measureDirTotal(File(filesDir, "js_lib"))

        val categories = JSONArray().apply {
            put(categoryJson("android_ota_apks", "safe", "android", otaBytes, otaCount))
            put(categoryJson("android_temp_caches", "safe", "android", tempBytes, tempCount))
            put(categoryJson("android_shared_files_old", "deep", "android", sharedOldBytes, sharedOldCount, clampedDays))
        }

        val linuxRaw = runCatching { linuxHealthFetcher?.invoke(keepSessions, clampedDays) }.getOrNull()
        val linuxAvailable = linuxRaw != null && linuxRaw.optBoolean("ok", false)
        val linuxFs = if (linuxAvailable) linuxRaw!!.optJSONObject("fs") else null
        val ioMonitor = if (linuxAvailable) linuxRaw!!.optJSONObject("io_monitor") else null

        if (linuxAvailable) {
            val lCats = linuxRaw!!.optJSONArray("categories")
            if (lCats != null) {
                for (i in 0 until lCats.length()) {
                    val c = lCats.optJSONObject(i) ?: continue
                    val copy = JSONObject(c.toString()).put("scope", "linux")
                    categories.put(copy)
                }
            }
        }

        var safeTotal = 0L
        var deepTotal = 0L
        for (i in 0 until categories.length()) {
            val c = categories.optJSONObject(i) ?: continue
            val b = c.optLong("bytes", 0L).coerceAtLeast(0L)
            if (c.optString("tier") == "safe") safeTotal += b else deepTotal += b
        }

        val alerts = JSONArray()
        var severity = "healthy"
        fun addAlert(code: String, level: String, detail: String) {
            alerts.put(JSONObject().put("code", code).put("level", level).put("detail", detail))
            if (level == "critical") {
                severity = "critical"
            } else if (level == "warning" && severity == "healthy") {
                severity = "warning"
            }
        }

        if (androidFs.totalBytes > 0L) {
            if (androidFs.freeBytes < CRIT_FREE_ANDROID_BYTES || androidFs.usedPct >= 95.0) {
                addAlert("android_low_storage", "critical", "Android free space critically low (${formatMb(androidFs.freeBytes)} left)")
            } else if (androidFs.freeBytes < WARN_FREE_ANDROID_BYTES || androidFs.usedPct >= 90.0) {
                addAlert("android_low_storage", "warning", "Android free space running low (${formatMb(androidFs.freeBytes)} left)")
            }
        }

        if (linuxFs != null && linuxFs.optLong("total_bytes", 0L) > 0L) {
            val lFree = linuxFs.optLong("free_bytes", 0L)
            val lPct = linuxFs.optDouble("used_pct", 0.0)
            if (lFree < CRIT_FREE_LINUX_BYTES || lPct >= 95.0) {
                addAlert("linux_low_storage", "critical", "Linux disk free space critically low (${formatMb(lFree)} left)")
            } else if (lFree < WARN_FREE_LINUX_BYTES || lPct >= 90.0) {
                addAlert("linux_low_storage", "warning", "Linux disk free space running low (${formatMb(lFree)} left)")
            }
        }

        if (ioMonitor != null && ioMonitor.optBoolean("burst_alert", false)) {
            val w5m = ioMonitor.optLong("total_5m_bytes", 0L)
            addAlert("io_write_burst", "critical", "High Linux disk write rate detected (${formatMb(w5m)} in last 5 min)")
        }

        if (safeTotal >= WARN_SAFE_BLOAT_BYTES) {
            addAlert("reclaimable_bloat", "warning", "${formatMb(safeTotal)} of safe caches & logs can be reclaimed")
        }

        val report = JSONObject().apply {
            put("ok", true)
            put("checked_at_ms", now)
            put("status", severity)
            put("alerts", alerts)
            put("max_age_days", clampedDays)
            put("android", androidFs.toJson())
            put("linux", JSONObject().apply {
                put("available", linuxAvailable)
                if (linuxFs != null) {
                    put("total_bytes", linuxFs.optLong("total_bytes", 0L))
                    put("free_bytes", linuxFs.optLong("free_bytes", 0L))
                    put("used_bytes", linuxFs.optLong("used_bytes", 0L))
                    put("used_pct", linuxFs.optDouble("used_pct", 0.0))
                }
            })
            put("io_monitor", ioMonitor ?: JSONObject().put("available", false).put("top_writers", JSONArray()).put("total_5m_bytes", 0L).put("burst_alert", false))
            put("categories", categories)
            put("reclaimable_safe_bytes", safeTotal)
            put("reclaimable_deep_bytes", deepTotal)
            put("protected", JSONObject().apply {
                put("android_sessions_bytes", sessionsBytes)
                put("android_web_apps_bytes", webAppsBytes)
                put("android_brain_bytes", brainBytes)
                put("android_js_lib_bytes", jsLibBytes)
                val lProt = linuxRaw?.optJSONObject("protected")
                if (lProt != null) {
                    put("linux_apps_bytes", lProt.optLong("apps_bytes", 0L))
                    put("linux_workspace_bytes", lProt.optLong("workspace_bytes", 0L))
                }
            })
        }
        lastSnapshotJson = report
        return report
    }

    fun clean(
        mode: String = "safe",
        categories: List<String> = emptyList(),
        maxAgeDays: Int = 14,
        runFstrim: Boolean = true,
    ): JSONObject {
        val cleanMode = if (mode.trim().lowercase() == "selected") "selected" else "safe"
        val clampedDays = maxAgeDays.coerceIn(1, 365)
        val now = clockMs()
        val keepSessions = runCatching { activeSessionIdsProvider() }.getOrDefault(emptySet())

        val selectedAndroid = if (cleanMode == "safe") {
            ANDROID_SAFE_CATEGORIES
        } else {
            categories.map { it.trim() }.filter { it in ANDROID_SAFE_CATEGORIES || it in ANDROID_DEEP_CATEGORIES }.toSet()
        }
        val selectedLinux = if (cleanMode == "safe") {
            listOf("linux_runner_logs", "linux_app_logs", "linux_pkg_caches")
        } else {
            categories.map { it.trim() }.filter { it in LINUX_CATEGORIES }.distinct()
        }

        val results = JSONArray()
        var totalFreed = 0L

        if ("android_ota_apks" in selectedAndroid) {
            val freed = deleteOldFilesInDir(File(cacheDir, "ota"), now, 3600_000L)
            totalFreed += freed
            results.put(JSONObject().put("id", "android_ota_apks").put("freed_bytes", freed))
        }
        if ("android_temp_caches" in selectedAndroid) {
            var freed = 0L
            freed += deleteOldFilesInDir(File(cacheDir, "attachments"), now, 24L * 3600_000L)
            freed += deleteOldFilesInDir(File(cacheDir, "creation_transfers"), now, 3600_000L)
            freed += deleteOldFilesInDir(File(cacheDir, "share_tmp"), now, 3600_000L)
            totalFreed += freed
            results.put(JSONObject().put("id", "android_temp_caches").put("freed_bytes", freed))
        }
        if ("android_shared_files_old" in selectedAndroid) {
            val freed = deleteOldFilesInDir(sharedFilesDir, now, clampedDays.toLong() * 86_400_000L)
            totalFreed += freed
            results.put(JSONObject().put("id", "android_shared_files_old").put("freed_bytes", freed))
        }

        var fstrimOk = false
        if (selectedLinux.isNotEmpty()) {
            val lRes = runCatching {
                linuxCleanExecutor?.invoke(cleanMode, selectedLinux, keepSessions, clampedDays, runFstrim)
            }.getOrNull()
            if (lRes != null && lRes.optBoolean("ok", false)) {
                totalFreed += lRes.optLong("freed_bytes", 0L).coerceAtLeast(0L)
                fstrimOk = lRes.optBoolean("fstrim_ok", false)
                val lArr = lRes.optJSONArray("results")
                if (lArr != null) {
                    for (i in 0 until lArr.length()) {
                        lArr.optJSONObject(i)?.let { results.put(it) }
                    }
                }
            }
        }

        val freshHealth = inspect(clampedDays)
        return JSONObject().apply {
            put("ok", true)
            put("mode", cleanMode)
            put("freed_bytes", totalFreed)
            put("fstrim_ok", fstrimOk)
            put("results", results)
            put("health", freshHealth)
        }
    }

    private fun categoryJson(
        id: String,
        tier: String,
        scope: String,
        bytes: Long,
        count: Int,
        maxAgeDays: Int? = null,
    ): JSONObject = JSONObject().apply {
        put("id", id)
        put("tier", tier)
        put("scope", scope)
        put("bytes", bytes)
        put("count", count)
        if (maxAgeDays != null) put("max_age_days", maxAgeDays)
    }

    private fun measureDirTotal(dir: File): Pair<Long, Int> = measureOldFilesInDir(dir, clockMs(), 0L)

    private fun measureOldFilesInDir(dir: File, nowMs: Long, minAgeMs: Long): Pair<Long, Int> {
        if (!dir.exists() || !dir.isDirectory) return 0L to 0
        var total = 0L
        var count = 0
        val stack = ArrayDeque<File>()
        stack.add(dir)
        while (stack.isNotEmpty() && count < 10_000) {
            val cur = stack.removeLast()
            val children = cur.listFiles() ?: continue
            for (f in children) {
                if (f.isDirectory) {
                    stack.add(f)
                } else if (f.isFile) {
                    if (minAgeMs <= 0L || (nowMs - f.lastModified()) >= minAgeMs) {
                        total += f.length().coerceAtLeast(0L)
                        count += 1
                    }
                }
            }
        }
        return total to count
    }

    private fun deleteOldFilesInDir(dir: File, nowMs: Long, minAgeMs: Long): Long {
        if (!dir.exists() || !dir.isDirectory) return 0L
        var freed = 0L
        val children = dir.listFiles() ?: return 0L
        for (f in children) {
            if (f.isDirectory) {
                freed += deleteOldFilesInDir(f, nowMs, minAgeMs)
                if (f.listFiles()?.isEmpty() == true) {
                    runCatching { f.delete() }
                }
            } else if (f.isFile) {
                if (minAgeMs <= 0L || (nowMs - f.lastModified()) >= minAgeMs) {
                    val sz = f.length().coerceAtLeast(0L)
                    if (runCatching { f.delete() }.getOrDefault(false)) {
                        freed += sz
                    }
                }
            }
        }
        return freed
    }

    private fun formatMb(bytes: Long): String {
        val gb = bytes / (1024.0 * 1024.0 * 1024.0)
        return if (gb >= 1.0) String.format(java.util.Locale.US, "%.1f GB", gb)
        else String.format(java.util.Locale.US, "%d MB", (bytes / (1024L * 1024L)).coerceAtLeast(0L))
    }
}

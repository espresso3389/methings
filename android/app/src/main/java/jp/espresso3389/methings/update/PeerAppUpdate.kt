package jp.espresso3389.methings.update

import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

/** The APK a paired device is running, as advertised over the authenticated peer channel. */
data class PeerApkInfo(
    val versionCode: Int,
    val versionName: String,
    val sizeBytes: Long,
    val sha256: String,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("version_code", versionCode)
        .put("version_name", versionName)
        .put("size_bytes", sizeBytes)
        .put("sha256", sha256)

    companion object {
        const val MAX_APK_BYTES = 300L * 1024L * 1024L
        private val SHA256_RE = Regex("^[0-9a-f]{64}$")

        fun fromJson(o: JSONObject?): PeerApkInfo? {
            if (o == null) return null
            val info = PeerApkInfo(
                versionCode = o.optInt("version_code", 0),
                versionName = o.optString("version_name", "").trim().take(48),
                sizeBytes = o.optLong("size_bytes", 0L),
                sha256 = o.optString("sha256", "").trim().lowercase(),
            )
            val valid = info.versionCode > 0 && info.versionName.isNotEmpty() &&
                info.sizeBytes in 1024L..MAX_APK_BYTES && SHA256_RE.matches(info.sha256)
            return info.takeIf { valid }
        }
    }
}

/** How far a peer's build can be trusted beyond carrying this app's signature. */
enum class PeerBuildTrust(val id: String) {
    /** Byte-identical to the published release: copy it from the peer. */
    OFFICIAL("official"),

    /** The published release is as new but differs, or is newer: install the published one instead. */
    PREFER_OFFICIAL("prefer_official"),

    /** Newer than anything published. Needs explicit confirmation. */
    UNLISTED("unlisted"),

    /** The published release could not be checked. Needs explicit confirmation. */
    OFFLINE("offline");

    val needsConfirmation: Boolean get() = this == UNLISTED || this == OFFLINE
}

object PeerAppUpdate {
    /** Fits the 8 MiB peer response limit after nested base64 encoding. */
    const val CHUNK_BYTES = 2 * 1024 * 1024
    private const val CHUNK_ATTEMPTS = 3

    fun assessTrust(info: PeerApkInfo, official: UpdateManifest?): PeerBuildTrust = when {
        official == null -> PeerBuildTrust.OFFLINE
        official.versionCode < info.versionCode -> PeerBuildTrust.UNLISTED
        official.versionCode == info.versionCode && official.sha256.equals(info.sha256, ignoreCase = true) ->
            PeerBuildTrust.OFFICIAL
        else -> PeerBuildTrust.PREFER_OFFICIAL
    }

    /**
     * Compares a peer's version with ours: negative when the peer is older, null when unknown.
     * Peers that predate `app_version_code` only report a name such as `2.0.0-alpha285`.
     */
    fun comparePeerVersion(peerCode: Int, peerName: String, localCode: Int, localName: String): Int? {
        if (peerCode > 0) return peerCode.compareTo(localCode)
        val peer = parseVersionName(peerName) ?: return null
        val local = parseVersionName(localName) ?: return null
        for (i in peer.indices) {
            val c = peer[i].compareTo(local[i])
            if (c != 0) return c
        }
        return 0
    }

    /** Returns [major, minor, patch, prerelease]; a final release sorts after its prereleases. */
    internal fun parseVersionName(name: String): List<Int>? {
        val m = Regex("""^v?(\d{1,6})\.(\d{1,6})\.(\d{1,6})(?:-[A-Za-z]+\.?(\d{1,8}))?$""").matchEntire(name.trim())
            ?: return null
        val (major, minor, patch, pre) = m.destructured
        return listOf(major.toInt(), minor.toInt(), patch.toInt(), if (pre.isEmpty()) Int.MAX_VALUE else pre.toInt())
    }

    /** Copies the APK in chunks and keeps it only when both size and SHA-256 match [info]. */
    fun download(
        info: PeerApkInfo,
        outFile: File,
        fetch: (offset: Long, length: Int) -> ByteArray,
        onByteProgress: (downloaded: Long, total: Long, percent: Int) -> Unit = { _, _, _ -> },
        onVerifying: () -> Unit = {},
        isCancelled: () -> Boolean = { false },
        retryDelayMs: Long = 1_000L,
    ): Result<File> {
        val part = File(outFile.parentFile, "${outFile.name}.part")
        return runCatching {
            val digest = MessageDigest.getInstance("SHA-256")
            var offset = 0L
            onByteProgress(0L, info.sizeBytes, 0)
            FileOutputStream(part).use { out ->
                while (offset < info.sizeBytes) {
                    val want = minOf(CHUNK_BYTES.toLong(), info.sizeBytes - offset).toInt()
                    val bytes = fetchWithRetry(offset, want, fetch, isCancelled, retryDelayMs)
                    out.write(bytes)
                    digest.update(bytes)
                    offset += bytes.size
                    onByteProgress(offset, info.sizeBytes, ((offset * 100L) / info.sizeBytes).toInt())
                }
            }
            onVerifying()
            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            check(actual == info.sha256) { "SHA-256 mismatch" }
            if (outFile.exists()) outFile.delete()
            check(part.renameTo(outFile)) { "Could not store the received APK" }
            outFile
        }.onFailure { part.delete() }
    }

    private fun fetchWithRetry(
        offset: Long,
        want: Int,
        fetch: (offset: Long, length: Int) -> ByteArray,
        isCancelled: () -> Boolean,
        retryDelayMs: Long,
    ): ByteArray {
        var attempt = 1
        while (true) {
            check(!isCancelled()) { "cancelled" }
            try {
                val bytes = fetch(offset, want)
                if (bytes.size != want) throw java.io.IOException("Incomplete chunk at $offset")
                return bytes
            } catch (e: java.io.IOException) {
                if (attempt++ >= CHUNK_ATTEMPTS) throw e
                Thread.sleep(retryDelayMs)
            }
        }
    }

    /** Reads one chunk of the installed APK, or null when the requested range is invalid. */
    fun readChunk(apk: File, offset: Long, length: Int): ByteArray? {
        val size = apk.length()
        if (offset < 0L || offset >= size || length !in 1..CHUNK_BYTES) return null
        val buf = ByteArray(minOf(length.toLong(), size - offset).toInt())
        java.io.RandomAccessFile(apk, "r").use { raf ->
            raf.seek(offset)
            raf.readFully(buf)
        }
        return buf
    }

    fun sha256Of(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(256 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}

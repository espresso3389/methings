package jp.espresso3389.methings.device

import android.content.Context
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

internal const val TINYASR_MODEL_BASE_URL =
    "https://raw.githubusercontent.com/dkaraush/tinyasr/c2e03f26442ab2e4b9e14c3919a85eede2f86d84/models/"

internal data class TinyAsrPack(
    val id: String,
    val remoteFile: String,
    val localFile: String,
    val label: String,
    val languages: List<String>,
    val approxSizeBytes: Long,
    val kind: String = "asr", // "asr" | "lid" | "para" | "vad"
)

internal data class ResolvedTinyAsrPack(
    val pack: TinyAsrPack,
    val langCode: String,
)

internal data class DownloadProgress(
    val packId: String,
    val state: String, // "downloading" | "extracting" | "done" | "error"
    val bytesDownloaded: Long = 0L,
    val totalBytes: Long = 0L,
    val error: String = "",
)

internal val TINYASR_VAD_PACK = TinyAsrPack(
    id = "silero_vad",
    remoteFile = "silero_vad.onnx.gz",
    localFile = "silero_vad.onnx",
    label = "Silero VAD",
    languages = emptyList(),
    approxSizeBytes = 1_936_861L,
    kind = "vad",
)

internal val TINYASR_LID_PACK = TinyAsrPack(
    id = "tinylid",
    remoteFile = "tinylid.bin.gz",
    localFile = "tinylid.bin",
    label = "Spoken Language ID (78 languages)",
    languages = emptyList(),
    approxSizeBytes = 3_878_012L,
    kind = "lid",
)

internal val TINYASR_PARA_PACK = TinyAsrPack(
    id = "tinypar",
    remoteFile = "tinypar.tpar.gz",
    localFile = "tinypar.tpar",
    label = "Paragraph Formatter",
    languages = emptyList(),
    approxSizeBytes = 714_848L,
    kind = "para",
)

internal val TINYASR_CATALOG: List<TinyAsrPack> = listOf(
    TinyAsrPack("ja", "ja.tzf.gz", "models/ja.tzf", "Japanese (日本語)", listOf("ja"), 38_764_152L),
    TinyAsrPack("en-es-it-pt", "en-es-it-pt.tzf.gz", "models/en-es-it-pt.tzf", "English / Spanish / Italian / Portuguese", listOf("en", "es", "it", "pt"), 32_201_841L),
    TinyAsrPack("zh", "zh.tzf.gz", "models/zh.tzf", "Chinese (中文)", listOf("zh", "zh-Hans", "zh-Hant"), 37_248_441L),
    TinyAsrPack("ko", "ko.tzf.gz", "models/ko.tzf", "Korean (한국어)", listOf("ko"), 37_771_646L),
    TinyAsrPack("fr-de", "fr-de.tzf.gz", "models/fr-de.tzf", "French / German", listOf("fr", "de"), 32_274_593L),
    TinyAsrPack("en-ru-uk", "en-ru-uk.tzf.gz", "models/en-ru-uk.tzf", "English / Russian / Ukrainian", listOf("en", "ru", "uk"), 33_400_935L),
    TinyAsrPack("vi", "vi.tzf.gz", "models/vi.tzf", "Vietnamese", listOf("vi"), 36_000_000L),
    TinyAsrPack("id-ms", "id-ms.tzf.gz", "models/id-ms.tzf", "Indonesian / Malay", listOf("id", "ms"), 34_000_000L),
    TinyAsrPack("th-lo", "th-lo.tzf.gz", "models/th-lo.tzf", "Thai / Lao", listOf("th", "lo"), 35_000_000L),
    TinyAsrPack("ar", "ar.tzf.gz", "models/ar.tzf", "Arabic", listOf("ar"), 36_000_000L),
    TinyAsrPack("hi-mr-ur", "hi-mr-ur.tzf.gz", "models/hi-mr-ur.tzf", "Hindi / Marathi / Urdu", listOf("hi", "mr", "ur"), 35_000_000L),
    TinyAsrPack("nl-sv-no-da-is-af", "nl-sv-no-da-is-af.tzf.gz", "models/nl-sv-no-da-is-af.tzf", "Dutch / Swedish / Norwegian / Danish", listOf("nl", "sv", "no", "da", "is", "af"), 34_000_000L),
    TinyAsrPack("pl-cs-sk", "pl-cs-sk.tzf.gz", "models/pl-cs-sk.tzf", "Polish / Czech / Slovak", listOf("pl", "cs", "sk"), 34_000_000L),
    TinyAsrPack("tr-az", "tr-az.tzf.gz", "models/tr-az.tzf", "Turkish / Azerbaijani", listOf("tr", "az"), 34_000_000L),
    TinyAsrPack("yue", "yue.tzf.gz", "models/yue.tzf", "Cantonese (粵語)", listOf("yue"), 36_000_000L),
    TINYASR_LID_PACK,
    TINYASR_PARA_PACK,
)

internal fun normalizeTinyAsrLanguage(languageTag: String): String {
    val clean = languageTag.trim().replace('_', '-')
    if (clean.isEmpty()) return ""
    val lower = clean.lowercase(Locale.ROOT)
    return when {
        lower == "zh-tw" || lower == "zh-hk" || lower == "zh-mo" || lower.contains("hant") -> "zh-Hant"
        lower == "zh-cn" || lower == "zh-sg" || lower.contains("hans") -> "zh-Hans"
        lower == "zh" -> "zh"
        else -> lower.substringBefore('-')
    }
}

internal fun matchTinyAsrLanguageInPack(pack: TinyAsrPack, languageTag: String): String? {
    if (pack.kind != "asr") return null
    val norm = normalizeTinyAsrLanguage(languageTag)
    if (norm.isEmpty()) return null
    pack.languages.firstOrNull { it.equals(norm, ignoreCase = true) }?.let { return it }
    val base = norm.substringBefore('-')
    return pack.languages.firstOrNull {
        it.equals(base, ignoreCase = true) || it.substringBefore('-').equals(base, ignoreCase = true)
    }
}

internal class TinyAsrModelManager(
    private val rootDir: File,
    private val httpClient: OkHttpClient = OkHttpClient(),
) {
    constructor(context: Context) : this(File(context.filesDir, "tinyasr"))

    private val downloadMutex = Mutex()
    private val progressMap = ConcurrentHashMap<String, DownloadProgress>()

    fun vadFile(): File = File(rootDir, TINYASR_VAD_PACK.localFile)
    fun lidFile(): File = File(rootDir, TINYASR_LID_PACK.localFile)
    fun paraFile(): File = File(rootDir, TINYASR_PARA_PACK.localFile)
    fun packFile(pack: TinyAsrPack): File = File(rootDir, pack.localFile)

    fun isVadInstalled(): Boolean = vadFile().let { it.isFile && it.length() > 0L }
    fun isLidInstalled(): Boolean = lidFile().let { it.isFile && it.length() > 0L }
    fun isParaInstalled(): Boolean = paraFile().let { it.isFile && it.length() > 0L }
    fun isPackInstalled(pack: TinyAsrPack): Boolean = packFile(pack).let { it.isFile && it.length() > 0L }

    fun findPackById(id: String): TinyAsrPack? {
        if (id == TINYASR_VAD_PACK.id) return TINYASR_VAD_PACK
        return TINYASR_CATALOG.firstOrNull { it.id == id }
    }

    fun findPackForLanguage(languageTag: String): ResolvedTinyAsrPack? {
        for (pack in TINYASR_CATALOG) {
            val lang = matchTinyAsrLanguageInPack(pack, languageTag)
            if (lang != null) return ResolvedTinyAsrPack(pack, lang)
        }
        return null
    }

    fun resolveInstalledPack(languageTag: String): ResolvedTinyAsrPack? {
        if (!isVadInstalled()) return null
        for (pack in TINYASR_CATALOG) {
            if (pack.kind != "asr" || !isPackInstalled(pack)) continue
            val lang = matchTinyAsrLanguageInPack(pack, languageTag)
            if (lang != null) return ResolvedTinyAsrPack(pack, lang)
        }
        return null
    }

    fun installedLanguages(): List<String> {
        if (!isVadInstalled()) return emptyList()
        val seen = LinkedHashSet<String>()
        for (pack in TINYASR_CATALOG) {
            if (pack.kind == "asr" && isPackInstalled(pack)) {
                seen.addAll(pack.languages)
            }
        }
        return seen.toList()
    }

    fun progress(packId: String): DownloadProgress? = progressMap[packId]

    suspend fun downloadPack(packId: String): JSONObject = withContext(Dispatchers.IO) {
        val pack = findPackById(packId) ?: error("unknown_pack")
        downloadMutex.withLock {
            // Ensure Silero VAD is installed whenever any ASR or LID pack is downloaded.
            if ((pack.kind == "asr" || pack.kind == "lid") && !isVadInstalled()) {
                downloadAndExtractSingle(TINYASR_VAD_PACK, reportUnderId = pack.id)
            }
            val sha = downloadAndExtractSingle(pack, reportUnderId = pack.id)
            JSONObject()
                .put("ok", true)
                .put("pack_id", pack.id)
                .put("installed", isPackInstalled(pack))
                .put("size_bytes", packFile(pack).length())
                .put("sha256", sha)
        }
    }

    fun deletePack(packId: String, onDeleted: (() -> Unit)? = null): Boolean {
        val pack = findPackById(packId) ?: return false
        val target = packFile(pack)
        val deleted = !target.exists() || target.delete()
        progressMap.remove(packId)
        if (deleted) onDeleted?.invoke()
        return deleted
    }

    fun statusJson(nativeAvailable: Boolean = TinyAsrNative.isLibraryLoaded()): JSONObject {
        val arr = JSONArray()
        for (pack in TINYASR_CATALOG) {
            val file = packFile(pack)
            val installed = file.isFile && file.length() > 0L
            val prog = progressMap[pack.id]
            arr.put(
                JSONObject()
                    .put("id", pack.id)
                    .put("kind", pack.kind)
                    .put("label", pack.label)
                    .put("languages", JSONArray(pack.languages))
                    .put("approx_size_bytes", pack.approxSizeBytes)
                    .put("installed", installed)
                    .put("size_bytes", if (installed) file.length() else 0L)
                    .put("state", prog?.state ?: if (installed) "installed" else "not_installed")
                    .put("bytes_downloaded", prog?.bytesDownloaded ?: 0L)
                    .put("total_bytes", prog?.totalBytes ?: pack.approxSizeBytes)
                    .put("error", prog?.error ?: "")
            )
        }
        return JSONObject()
            .put("native_available", nativeAvailable)
            .put("vad_installed", isVadInstalled())
            .put("lid_installed", isLidInstalled())
            .put("para_installed", isParaInstalled())
            .put("installed_languages", JSONArray(installedLanguages()))
            .put("packs", arr)
    }

    private fun downloadAndExtractSingle(pack: TinyAsrPack, reportUnderId: String): String {
        val dest = packFile(pack)
        dest.parentFile?.mkdirs()
        val tmpGz = File(dest.parentFile, "${dest.name}.tmp.gz")
        val tmpOut = File(dest.parentFile, "${dest.name}.tmp")
        val url = TINYASR_MODEL_BASE_URL + pack.remoteFile
        try {
            progressMap[reportUnderId] = DownloadProgress(reportUnderId, "downloading", 0L, pack.approxSizeBytes)
            val req = Request.Builder().url(url).build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("download_http_${resp.code}")
                val body = resp.body ?: error("empty_response")
                val total = body.contentLength().takeIf { it > 0L } ?: pack.approxSizeBytes
                val digest = MessageDigest.getInstance("SHA-256")
                var downloaded = 0L
                val buf = ByteArray(65536)
                body.byteStream().use { input ->
                    FileOutputStream(tmpGz).use { out ->
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            digest.update(buf, 0, n)
                            downloaded += n
                            progressMap[reportUnderId] = DownloadProgress(reportUnderId, "downloading", downloaded, total)
                        }
                    }
                }
                progressMap[reportUnderId] = DownloadProgress(reportUnderId, "extracting", downloaded, total)
                gunzipFile(tmpGz, tmpOut)
                check(tmpOut.length() > 0L) { "empty_extracted_model" }
                if (dest.exists()) dest.delete()
                check(tmpOut.renameTo(dest)) { "rename_failed" }
                val sha = digest.digest().joinToString("") { "%02x".format(it) }
                progressMap[reportUnderId] = DownloadProgress(reportUnderId, "done", downloaded, total)
                return sha
            }
        } catch (e: Exception) {
            progressMap[reportUnderId] = DownloadProgress(reportUnderId, "error", error = e.message ?: "download_failed")
            throw e
        } finally {
            runCatching { tmpGz.delete() }
            runCatching { tmpOut.delete() }
        }
    }
}

internal fun gunzipFile(gzFile: File, outFile: File) {
    GZIPInputStream(BufferedInputStream(FileInputStream(gzFile), 65536)).use { gz ->
        FileOutputStream(outFile).use { out ->
            val buf = ByteArray(65536)
            while (true) {
                val n = gz.read(buf)
                if (n <= 0) break
                out.write(buf, 0, n)
            }
        }
    }
}

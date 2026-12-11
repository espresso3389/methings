package jp.espresso3389.methings.device

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.prompt.Generation
import com.google.mlkit.genai.prompt.GenerativeModel
import com.google.mlkit.genai.prompt.ImagePart
import com.google.mlkit.genai.prompt.TextPart
import com.google.mlkit.genai.prompt.generateContentRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/**
 * On-device Android AICore (Gemini Nano) controller via ML Kit GenAI Prompt API.
 *
 * Provides zero-cost, offline text & multimodal (image + text) inference on supported devices
 * (e.g., Pixel 9 / 9a / 9 Pro, Galaxy S25+) — exposed via MCP (`aicore_status`, `aicore_prompt`)
 * and `run_script` so external CLI agents and on-device scripts can offload quick vision/text tasks.
 */
class AiCoreController {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private var model: GenerativeModel? = null

    @Volatile private var cachedStatus: String = "UNKNOWN"
    @Volatile private var cachedStatusCode: Int = -1
    @Volatile private var lastCheckMs: Long = 0L
    @Volatile private var downloading: Boolean = false
    @Volatile private var downloadedBytes: Long = 0L
    @Volatile private var totalDownloadBytes: Long = 0L
    @Volatile private var lastError: String = ""

    private fun getModel(): GenerativeModel = synchronized(lock) {
        model ?: Generation.getClient().also { model = it }
    }

    private fun statusName(code: Int): String = when (code) {
        FeatureStatus.AVAILABLE -> "AVAILABLE"
        FeatureStatus.DOWNLOADABLE -> "DOWNLOADABLE"
        FeatureStatus.DOWNLOADING -> "DOWNLOADING"
        FeatureStatus.UNAVAILABLE -> "UNAVAILABLE"
        else -> "UNKNOWN($code)"
    }

    suspend fun refreshStatus(): JSONObject = withContext(Dispatchers.IO) {
        runCatching {
            val code = getModel().checkStatus()
            cachedStatusCode = code
            cachedStatus = statusName(code)
            lastCheckMs = System.currentTimeMillis()
            if (code == FeatureStatus.AVAILABLE) {
                downloading = false
                lastError = ""
            }
        }.onFailure { ex ->
            cachedStatusCode = FeatureStatus.UNAVAILABLE
            cachedStatus = "UNAVAILABLE"
            lastCheckMs = System.currentTimeMillis()
            lastError = ex.message ?: ex.javaClass.simpleName
        }
        getStatusJson()
    }

    fun getStatusJson(): JSONObject {
        // Trigger lazy background probe once on startup (and refresh at most every 30s)
        val now = System.currentTimeMillis()
        if (cachedStatus == "UNKNOWN" || (!downloading && now - lastCheckMs > 30_000L)) {
            lastCheckMs = now
            scope.launch { refreshStatus() }
        }
        val available = cachedStatusCode == FeatureStatus.AVAILABLE
        val downloadable = cachedStatusCode == FeatureStatus.DOWNLOADABLE
        val isDl = downloading || cachedStatusCode == FeatureStatus.DOWNLOADING
        return JSONObject().apply {
            put("status", if (isDl && !available) "DOWNLOADING" else cachedStatus)
            put("available", available)
            put("downloadable", downloadable)
            put("downloading", isDl)
            put("downloaded_bytes", downloadedBytes)
            put("total_download_bytes", totalDownloadBytes)
            put("model", "gemini-nano-aicore")
            if (lastError.isNotBlank()) put("error", lastError)
        }
    }

    fun startDownload(): JSONObject {
        if (downloading) return getStatusJson()
        downloading = true
        downloadedBytes = 0L
        totalDownloadBytes = 0L
        lastError = ""
        cachedStatus = "DOWNLOADING"
        scope.launch {
            runCatching {
                getModel().download().collect { ds ->
                    when (ds) {
                        is DownloadStatus.DownloadStarted -> {
                            totalDownloadBytes = ds.bytesToDownload
                        }
                        is DownloadStatus.DownloadProgress -> {
                            downloadedBytes = ds.totalBytesDownloaded
                        }
                        is DownloadStatus.DownloadCompleted -> {
                            downloading = false
                            cachedStatusCode = FeatureStatus.AVAILABLE
                            cachedStatus = "AVAILABLE"
                            lastError = ""
                        }
                        is DownloadStatus.DownloadFailed -> {
                            downloading = false
                            lastError = ds.e.message ?: ds.e.javaClass.simpleName
                            refreshStatus()
                        }
                    }
                }
            }.onFailure { ex ->
                downloading = false
                lastError = ex.message ?: ex.javaClass.simpleName
                refreshStatus()
            }
        }
        return getStatusJson()
    }

    suspend fun generate(
        prompt: String,
        imagePath: String? = null,
        temperature: Float? = null,
        maxOutputTokens: Int? = null,
    ): JSONObject = withContext(Dispatchers.IO) {
        val cleanPrompt = prompt.trim()
        if (cleanPrompt.isEmpty()) {
            return@withContext JSONObject().put("ok", false).put("error", "prompt is required")
        }
        val t0 = System.currentTimeMillis()
        runCatching {
            val client = getModel()
            val status = client.checkStatus()
            cachedStatusCode = status
            cachedStatus = statusName(status)
            lastCheckMs = System.currentTimeMillis()

            if (status != FeatureStatus.AVAILABLE) {
                return@withContext JSONObject()
                    .put("ok", false)
                    .put("status", cachedStatus)
                    .put(
                        "error",
                        when (status) {
                            FeatureStatus.DOWNLOADABLE -> "Gemini Nano model is downloadable but not installed yet. Trigger download in Settings or call aicore_status(download=true)."
                            FeatureStatus.DOWNLOADING -> "Gemini Nano model is currently downloading."
                            else -> "Android AICore (Gemini Nano) is unavailable on this device."
                        }
                    )
            }

            var bmp: Bitmap? = null
            try {
                if (!imagePath.isNullOrBlank()) {
                    val f = File(imagePath.trim())
                    if (!f.exists()) throw IllegalArgumentException("Image file not found: $imagePath")
                    bmp = loadScaledBitmap(f, 768)
                        ?: throw IllegalArgumentException("Failed to decode image: $imagePath")
                }

                val req = if (bmp != null) {
                    generateContentRequest(ImagePart(bmp), TextPart(cleanPrompt)) {
                        if (temperature != null) this.temperature = temperature.coerceIn(0.0f, 1.0f)
                        if (maxOutputTokens != null) this.maxOutputTokens = maxOutputTokens.coerceIn(16, 1024)
                    }
                } else {
                    generateContentRequest(TextPart(cleanPrompt)) {
                        if (temperature != null) this.temperature = temperature.coerceIn(0.0f, 1.0f)
                        if (maxOutputTokens != null) this.maxOutputTokens = maxOutputTokens.coerceIn(16, 1024)
                    }
                }

                val resp = client.generateContent(req)
                val text = resp.candidates.firstOrNull()?.text.orEmpty()
                JSONObject()
                    .put("ok", true)
                    .put("model", "gemini-nano-aicore")
                    .put("has_image", bmp != null)
                    .put("text", text)
                    .put("duration_ms", System.currentTimeMillis() - t0)
            } finally {
                if (bmp != null && !bmp.isRecycled) bmp.recycle()
            }
        }.getOrElse { ex ->
            JSONObject()
                .put("ok", false)
                .put("error", ex.message ?: ex.javaClass.simpleName)
                .put("duration_ms", System.currentTimeMillis() - t0)
        }
    }

    private fun loadScaledBitmap(file: File, maxEdge: Int): Bitmap? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, opts)
        val w = opts.outWidth
        val h = opts.outHeight
        if (w <= 0 || h <= 0) return null
        var sample = 1
        while ((w / sample) > maxEdge * 2 || (h / sample) > maxEdge * 2) {
            sample *= 2
        }
        val decOpts = BitmapFactory.Options().apply { inSampleSize = sample }
        val raw = BitmapFactory.decodeFile(file.absolutePath, decOpts) ?: return null
        val curMax = maxOf(raw.width, raw.height)
        if (curMax <= maxEdge) return raw
        val scale = maxEdge.toFloat() / curMax.toFloat()
        val scaled = Bitmap.createScaledBitmap(
            raw,
            (raw.width * scale).toInt().coerceAtLeast(1),
            (raw.height * scale).toInt().coerceAtLeast(1),
            true,
        )
        if (scaled !== raw) raw.recycle()
        return scaled
    }
}

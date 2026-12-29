package jp.espresso3389.methings.device

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaRecorder
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

internal const val TINYASR_SAMPLE_RATE = 16000
// Time beyond the listening limit for loading the model and decoding the last audio.
internal const val TINYASR_GRACE_MS = 4000L

internal object TinyAsrNative {
    private val loaded: Boolean by lazy {
        runCatching {
            System.loadLibrary("tinyasr_jni")
            true
        }.getOrDefault(false)
    }

    fun isLibraryLoaded(): Boolean = loaded

    @JvmStatic external fun nativeVersion(): Int
    @JvmStatic external fun nativePinToBigCores(): Int
    @JvmStatic external fun nativeLoadModel(asrPath: String, vadPath: String, paraPath: String?, threads: Int): Long
    @JvmStatic external fun nativeFreeModel(modelPtr: Long)
    @JvmStatic external fun nativeModelLanguages(modelPtr: Long): Array<String>?
    @JvmStatic external fun nativeChunkMs(modelPtr: Long): Int

    @JvmStatic external fun nativeSessionNew(modelPtr: Long, lang: String, beam: Int, lowCpu: Boolean): Long
    @JvmStatic external fun nativeSessionPush(sessionPtr: Long, pcm: FloatArray, count: Int): String?
    @JvmStatic external fun nativeSessionFinish(sessionPtr: Long): String?
    @JvmStatic external fun nativeSessionFree(sessionPtr: Long)

    @JvmStatic external fun nativeFileNew(modelPtr: Long, lang: String, beam: Int): Long
    @JvmStatic external fun nativeFilePush(filePtr: Long, pcm: FloatArray, count: Int)
    @JvmStatic external fun nativeFileFinish(filePtr: Long)
    @JvmStatic external fun nativeFileNext(filePtr: Long): String?
    @JvmStatic external fun nativeFileFree(filePtr: Long)

    @JvmStatic external fun nativeLidLoad(lidPath: String, vadPath: String?, threads: Int): Long
    @JvmStatic external fun nativeLidDetect(
        lidPtr: Long,
        pcm: FloatArray,
        count: Int,
        sampleRate: Int,
        candidates: String,
    ): String?
    @JvmStatic external fun nativeLidFree(lidPtr: Long)
}

internal data class TinyAsrWord(
    val text: String,
    val start: Double,
    val end: Double,
    val join: Boolean,
)

internal fun parseTinyAsrWords(arr: JSONArray?): List<TinyAsrWord> {
    if (arr == null || arr.length() == 0) return emptyList()
    val out = ArrayList<TinyAsrWord>(arr.length())
    for (i in 0 until arr.length()) {
        val obj = arr.optJSONObject(i) ?: continue
        out.add(
            TinyAsrWord(
                text = obj.optString("text"),
                start = obj.optDouble("start", 0.0),
                end = obj.optDouble("end", 0.0),
                join = obj.optBoolean("join", false),
            )
        )
    }
    return out
}

// The Japanese model may end a sentence with both periods. webasr.js has the same rule.
private val DOUBLE_PERIOD = Regex("([。？！])\\.(?=\\s|$)")

internal fun joinTinyAsrWords(words: List<TinyAsrWord>): String {
    if (words.isEmpty()) return ""
    val sb = StringBuilder()
    for (w in words) {
        if (w.text.isEmpty()) continue
        if (sb.isNotEmpty() && !w.join && !sb.endsWith("\n") && !sb.endsWith(" ") && !w.text.startsWith("\n")) {
            sb.append(' ')
        }
        sb.append(w.text)
    }
    return sb.toString().replace(DOUBLE_PERIOD, "$1").trim()
}

internal class TinyAsrTranscriptAccumulator {
    private val committed = mutableListOf<TinyAsrWord>()
    private var openWords: List<TinyAsrWord> = emptyList()
    private var tailWords: List<TinyAsrWord> = emptyList()
    var eouTriggered: Boolean = false
        private set
    var lastEouProb: Double = 0.0
        private set

    fun applyEventsJson(json: String?) {
        if (json.isNullOrBlank() || json == "[]") return
        val arr = runCatching { JSONArray(json) }.getOrNull() ?: return
        for (i in 0 until arr.length()) {
            val ev = arr.optJSONObject(i) ?: continue
            when (ev.optString("type")) {
                "commit" -> {
                    val words = parseTinyAsrWords(ev.optJSONArray("words"))
                    committed.addAll(words)
                    openWords = emptyList()
                    tailWords = emptyList()
                    // tinyasr emits Eou at q=6 (0.24s) BEFORE Commit at q=12 (0.48s),
                    // or Commit after 3s silence; a non-empty Commit completes the utterance.
                    if (words.isNotEmpty()) {
                        eouTriggered = true
                    }
                }
                "replace" -> {
                    committed.clear()
                    committed.addAll(parseTinyAsrWords(ev.optJSONArray("words")))
                    openWords = emptyList()
                    tailWords = emptyList()
                }
                "partial" -> {
                    openWords = parseTinyAsrWords(ev.optJSONArray("open"))
                    tailWords = parseTinyAsrWords(ev.optJSONArray("tail"))
                }
                "eou" -> {
                    val p = ev.optDouble("p", 0.0)
                    lastEouProb = p
                    if (p > 0.5 && committed.isNotEmpty()) {
                        eouTriggered = true
                    }
                }
            }
        }
    }

    fun hasCommittedSpeech(): Boolean = committed.isNotEmpty()

    fun currentPreview(): String {
        val all = ArrayList<TinyAsrWord>(committed.size + openWords.size + tailWords.size)
        all.addAll(committed)
        all.addAll(openWords)
        all.addAll(tailWords)
        return joinTinyAsrWords(all)
    }

    fun finalText(): String = joinTinyAsrWords(committed)

    fun committedWords(): List<TinyAsrWord> = committed.toList()
}

internal data class TinyAsrFileResult(
    val text: String,
    val language: String,
    val detectedLanguage: String?,
    val detectedProbability: Double?,
    val words: List<TinyAsrWord>,
    val durationSec: Double,
)

internal data class TinyLidResult(
    val language: String,
    val probability: Double,
)

internal class TinyAsrEngine(
    private val context: Context,
    val models: TinyAsrModelManager,
) {
    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "tinyasr-worker").apply { isDaemon = true }
    }

    @Volatile private var workerPinned = false
    @Volatile private var workerThreads = 1
    private var loadedPackId: String? = null
    private var loadedModelPtr: Long = 0L
    private var loadedLidPtr: Long = 0L

    fun isNativeAvailable(): Boolean = TinyAsrNative.isLibraryLoaded()

    fun isReadyForLanguage(languageTag: String): Boolean {
        if (!isNativeAvailable()) return false
        return models.resolveInstalledPack(languageTag) != null
    }

    fun isLidReady(): Boolean = isNativeAvailable() && models.isLidInstalled()

    fun shutdown() {
        worker.execute {
            releaseModelLocked()
            releaseLidLocked()
        }
        worker.shutdown()
    }

    fun unloadCachedModels() {
        worker.execute {
            releaseModelLocked()
            releaseLidLocked()
        }
    }

    private fun ensurePinnedLocked() {
        if (workerPinned) return
        workerPinned = true
        val big = runCatching { TinyAsrNative.nativePinToBigCores() }.getOrDefault(0)
        workerThreads = if (big > 0) big.coerceAtMost(4) else 2
    }

    private fun releaseModelLocked() {
        if (loadedModelPtr != 0L) {
            TinyAsrNative.nativeFreeModel(loadedModelPtr)
            loadedModelPtr = 0L
            loadedPackId = null
        }
    }

    private fun releaseLidLocked() {
        if (loadedLidPtr != 0L) {
            TinyAsrNative.nativeLidFree(loadedLidPtr)
            loadedLidPtr = 0L
        }
    }

    private fun ensureModelLocked(pack: TinyAsrPack): Long {
        ensurePinnedLocked()
        if (loadedPackId == pack.id && loadedModelPtr != 0L) {
            return loadedModelPtr
        }
        releaseModelLocked()
        val asrFile = models.packFile(pack)
        val vadFile = models.vadFile()
        check(asrFile.exists() && vadFile.exists()) { "tinyasr_model_missing" }
        val paraPath = models.paraFile().takeIf { it.exists() }?.absolutePath
        val ptr = TinyAsrNative.nativeLoadModel(
            asrFile.absolutePath,
            vadFile.absolutePath,
            paraPath,
            workerThreads,
        )
        check(ptr != 0L) { "tinyasr_load_failed" }
        loadedModelPtr = ptr
        loadedPackId = pack.id
        return ptr
    }

    private fun ensureLidLocked(): Long {
        ensurePinnedLocked()
        if (loadedLidPtr != 0L) return loadedLidPtr
        val lidFile = models.lidFile()
        check(lidFile.exists()) { "tinylid_model_missing" }
        val vadPath = models.vadFile().takeIf { it.exists() }?.absolutePath
        val ptr = TinyAsrNative.nativeLidLoad(lidFile.absolutePath, vadPath, workerThreads)
        check(ptr != 0L) { "tinylid_load_failed" }
        loadedLidPtr = ptr
        return ptr
    }

    private suspend fun <T> runOnWorker(block: () -> T): T {
        val deferred = CompletableDeferred<T>()
        worker.execute {
            try {
                deferred.complete(block())
            } catch (t: Throwable) {
                deferred.completeExceptionally(t)
            }
        }
        return deferred.await()
    }

    @SuppressLint("MissingPermission")
    suspend fun recognizeOnce(
        languageTag: String,
        timeoutMs: Long,
        partial: (String) -> Unit,
    ): String {
        check(isNativeAvailable()) { "tinyasr_unavailable" }
        val resolved = models.resolveInstalledPack(languageTag) ?: error("tinyasr_model_missing")
        val stopFlag = AtomicBoolean(false)
        val done = CompletableDeferred<String>()

        worker.execute {
            var sessionPtr = 0L
            var recorder: AudioRecord? = null
            try {
                val modelPtr = ensureModelLocked(resolved.pack)
                sessionPtr = TinyAsrNative.nativeSessionNew(modelPtr, resolved.langCode, 4, false)
                check(sessionPtr != 0L) { "tinyasr_session_failed" }

                val minBuf = AudioRecord.getMinBufferSize(
                    TINYASR_SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                ).coerceAtLeast(TINYASR_SAMPLE_RATE / 2)

                val rec = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    TINYASR_SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf * 2,
                )
                check(rec.state == AudioRecord.STATE_INITIALIZED) { "audio_record_init_failed" }
                recorder = rec
                rec.startRecording()

                val acc = TinyAsrTranscriptAccumulator()
                val shortBuf = ShortArray(1600) // 100 ms at 16 kHz
                val floatBuf = FloatArray(1600)
                val deadline = System.currentTimeMillis() + timeoutMs
                var lastPreview = ""

                while (!stopFlag.get() && System.currentTimeMillis() < deadline) {
                    val read = rec.read(shortBuf, 0, shortBuf.size)
                    if (read <= 0) continue
                    for (i in 0 until read) {
                        floatBuf[i] = shortBuf[i] / 32768.0f
                    }
                    val eventsJson = TinyAsrNative.nativeSessionPush(sessionPtr, floatBuf, read)
                    acc.applyEventsJson(eventsJson)
                    val preview = acc.currentPreview()
                    if (preview != lastPreview) {
                        lastPreview = preview
                        partial(preview)
                    }
                    if (acc.eouTriggered) {
                        break
                    }
                }

                runCatching { rec.stop() }
                val finishJson = TinyAsrNative.nativeSessionFinish(sessionPtr)
                acc.applyEventsJson(finishJson)
                val finalText = acc.finalText().ifBlank { acc.currentPreview() }
                done.complete(finalText.trim())
            } catch (t: Throwable) {
                done.completeExceptionally(t)
            } finally {
                if (sessionPtr != 0L) TinyAsrNative.nativeSessionFree(sessionPtr)
                recorder?.let {
                    runCatching { it.stop() }
                    runCatching { it.release() }
                }
            }
        }

        return try {
            withTimeoutOrNull(timeoutMs + TINYASR_GRACE_MS) { done.await() }.orEmpty()
        } catch (e: CancellationException) {
            stopFlag.set(true)
            throw e
        } finally {
            stopFlag.set(true)
        }
    }

    suspend fun detectLanguage(
        audioFile: File,
        candidates: List<String> = emptyList(),
    ): TinyLidResult? {
        check(isLidReady()) { "tinylid_model_missing" }
        val pcm16k = withContext(Dispatchers.IO) { decodeAudioToMono16k(audioFile) }
        if (pcm16k.isEmpty()) return null
        val candCsv = candidates.joinToString(",")
        return runOnWorker {
            val lidPtr = ensureLidLocked()
            val jsonStr = TinyAsrNative.nativeLidDetect(lidPtr, pcm16k, pcm16k.size, TINYASR_SAMPLE_RATE, candCsv)
                ?: return@runOnWorker null
            val obj = JSONObject(jsonStr)
            TinyLidResult(
                language = obj.optString("language"),
                probability = obj.optDouble("probability", 0.0),
            )
        }
    }

    suspend fun transcribeFile(
        audioFile: File,
        languageTag: String?,
        beam: Int = 4,
    ): TinyAsrFileResult {
        check(isNativeAvailable()) { "tinyasr_unavailable" }
        require(audioFile.exists() && audioFile.isFile) { "file_not_found" }
        val pcm16k = withContext(Dispatchers.IO) { decodeAudioToMono16k(audioFile) }
        val durationSec = pcm16k.size.toDouble() / TINYASR_SAMPLE_RATE.toDouble()
        if (pcm16k.isEmpty()) {
            return TinyAsrFileResult("", languageTag.orEmpty(), null, null, emptyList(), 0.0)
        }

        var detectedLang: String? = null
        var detectedProb: Double? = null
        val requested = languageTag?.trim().orEmpty()
        val targetLang = if (requested.isEmpty() || requested.equals("auto", ignoreCase = true)) {
            check(isLidReady()) { "tinylid_model_missing" }
            val installedLangs = models.installedLanguages()
            check(installedLangs.isNotEmpty()) { "tinyasr_model_missing" }
            val lid = runOnWorker {
                val lidPtr = ensureLidLocked()
                val jsonStr = TinyAsrNative.nativeLidDetect(
                    lidPtr,
                    pcm16k,
                    pcm16k.size,
                    TINYASR_SAMPLE_RATE,
                    installedLangs.joinToString(","),
                ) ?: return@runOnWorker null
                val obj = JSONObject(jsonStr)
                TinyLidResult(obj.optString("language"), obj.optDouble("probability", 0.0))
            }
            if (lid != null && lid.language.isNotEmpty()) {
                detectedLang = lid.language
                detectedProb = lid.probability
                lid.language
            } else {
                installedLangs.first()
            }
        } else {
            requested
        }

        val resolved = models.resolveInstalledPack(targetLang) ?: error("tinyasr_model_missing")

        val allWords = runOnWorker {
            val modelPtr = ensureModelLocked(resolved.pack)
            val filePtr = TinyAsrNative.nativeFileNew(modelPtr, resolved.langCode, beam.coerceIn(1, 8))
            check(filePtr != 0L) { "tinyasr_file_init_failed" }
            try {
                val words = mutableListOf<TinyAsrWord>()
                val chunk = 16000 * 4 // 4 seconds per push
                var offset = 0
                while (offset < pcm16k.size) {
                    val count = minOf(chunk, pcm16k.size - offset)
                    val slice = if (offset == 0 && count == pcm16k.size) pcm16k else pcm16k.copyOfRange(offset, offset + count)
                    TinyAsrNative.nativeFilePush(filePtr, slice, count)
                    while (true) {
                        val nextJson = TinyAsrNative.nativeFileNext(filePtr) ?: break
                        words.addAll(parseTinyAsrWords(JSONArray(nextJson)))
                    }
                    offset += count
                }
                TinyAsrNative.nativeFileFinish(filePtr)
                while (true) {
                    val nextJson = TinyAsrNative.nativeFileNext(filePtr) ?: break
                    words.addAll(parseTinyAsrWords(JSONArray(nextJson)))
                }
                words
            } finally {
                TinyAsrNative.nativeFileFree(filePtr)
            }
        }

        return TinyAsrFileResult(
            text = joinTinyAsrWords(allWords),
            language = resolved.langCode,
            detectedLanguage = detectedLang,
            detectedProbability = detectedProb,
            words = allWords,
            durationSec = durationSec,
        )
    }
}

internal fun decodeAudioToMono16k(file: File): FloatArray {
    if (file.extension.equals("wav", ignoreCase = true)) {
        runCatching { decodeWavToMono16k(file) }.getOrNull()?.let { return it }
    }
    return decodeMediaCodecToMono16k(file)
}

internal fun decodeWavToMono16k(file: File): FloatArray {
    val bytes = FileInputStream(file).use { it.readBytes() }
    require(bytes.size >= 44) { "invalid_wav" }
    val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    val riff = String(bytes, 0, 4, Charsets.US_ASCII)
    val wave = String(bytes, 8, 4, Charsets.US_ASCII)
    require(riff == "RIFF" && wave == "WAVE") { "invalid_wav" }

    var pos = 12
    var audioFormat = 1
    var channels = 1
    var sampleRate = TINYASR_SAMPLE_RATE
    var bitsPerSample = 16
    var dataOffset = -1
    var dataSize = 0

    while (pos + 8 <= bytes.size) {
        val chunkId = String(bytes, pos, 4, Charsets.US_ASCII)
        val chunkSize = bb.getInt(pos + 4)
        val body = pos + 8
        if (chunkId == "fmt " && body + 16 <= bytes.size) {
            audioFormat = bb.getShort(body).toInt() and 0xFFFF
            channels = bb.getShort(body + 2).toInt() and 0xFFFF
            sampleRate = bb.getInt(body + 4)
            bitsPerSample = bb.getShort(body + 14).toInt() and 0xFFFF
        } else if (chunkId == "data") {
            dataOffset = body
            dataSize = minOf(chunkSize, bytes.size - body)
            break
        }
        pos = body + chunkSize + (chunkSize and 1)
    }
    require(dataOffset >= 0 && channels >= 1 && sampleRate > 0) { "invalid_wav" }

    val frameBytes = channels * (bitsPerSample / 8)
    val frames = dataSize / frameBytes
    val mono = FloatArray(frames)
    var p = dataOffset
    if (audioFormat == 1 && bitsPerSample == 16) {
        for (i in 0 until frames) {
            var sum = 0f
            for (c in 0 until channels) {
                sum += bb.getShort(p) / 32768.0f
                p += 2
            }
            mono[i] = sum / channels
        }
    } else if (audioFormat == 3 && bitsPerSample == 32) {
        for (i in 0 until frames) {
            var sum = 0f
            for (c in 0 until channels) {
                sum += bb.getFloat(p)
                p += 4
            }
            mono[i] = sum / channels
        }
    } else {
        error("unsupported_wav_format")
    }
    return resampleLinear(mono, sampleRate, TINYASR_SAMPLE_RATE)
}

private fun decodeMediaCodecToMono16k(file: File): FloatArray {
    val extractor = MediaExtractor()
    var codec: MediaCodec? = null
    try {
        extractor.setDataSource(file.absolutePath)
        var trackIndex = -1
        var format: MediaFormat? = null
        for (i in 0 until extractor.trackCount) {
            val fmt = extractor.getTrackFormat(i)
            val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
            if (mime.startsWith("audio/")) {
                trackIndex = i
                format = fmt
                break
            }
        }
        check(trackIndex >= 0 && format != null) { "no_audio_track" }
        extractor.selectTrack(trackIndex)

        var sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        val mime = format.getString(MediaFormat.KEY_MIME)!!
        val dec = MediaCodec.createDecoderByType(mime)
        codec = dec
        dec.configure(format, null, null, 0)
        dec.start()

        val pcmChunks = ArrayList<FloatArray>()
        var totalSamples = 0
        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var outputDone = false

        while (!outputDone) {
            if (!inputDone) {
                val inIdx = dec.dequeueInputBuffer(10_000)
                if (inIdx >= 0) {
                    val buf = dec.getInputBuffer(inIdx)!!
                    val size = extractor.readSampleData(buf, 0)
                    if (size < 0) {
                        dec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        dec.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                }
            }
            val outIdx = dec.dequeueOutputBuffer(info, 10_000)
            when {
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val outFmt = dec.outputFormat
                    if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                        sampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    }
                    if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                        channels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    }
                }
                outIdx >= 0 -> {
                    if (info.size > 0) {
                        val outBuf = dec.getOutputBuffer(outIdx)!!
                        outBuf.position(info.offset)
                        outBuf.limit(info.offset + info.size)
                        val shorts = ShortArray(info.size / 2)
                        outBuf.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(shorts)
                        val frames = shorts.size / channels.coerceAtLeast(1)
                        val mono = FloatArray(frames)
                        if (channels <= 1) {
                            for (i in 0 until frames) mono[i] = shorts[i] / 32768.0f
                        } else {
                            var sIdx = 0
                            for (i in 0 until frames) {
                                var sum = 0f
                                for (c in 0 until channels) sum += shorts[sIdx++] / 32768.0f
                                mono[i] = sum / channels
                            }
                        }
                        pcmChunks.add(mono)
                        totalSamples += frames
                    }
                    dec.releaseOutputBuffer(outIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outputDone = true
                    }
                }
            }
        }

        val joined = FloatArray(totalSamples)
        var offset = 0
        for (c in pcmChunks) {
            c.copyInto(joined, offset)
            offset += c.size
        }
        return resampleLinear(joined, sampleRate, TINYASR_SAMPLE_RATE)
    } finally {
        codec?.let {
            runCatching { it.stop() }
            runCatching { it.release() }
        }
        runCatching { extractor.release() }
    }
}

internal fun resampleLinear(input: FloatArray, fromRate: Int, toRate: Int): FloatArray {
    if (input.isEmpty() || fromRate == toRate || fromRate <= 0 || toRate <= 0) return input
    val ratio = fromRate.toDouble() / toRate.toDouble()
    val outLen = ((input.size - 1) / ratio).toInt().coerceAtLeast(1)
    val out = FloatArray(outLen)
    for (i in 0 until outLen) {
        val src = i * ratio
        val idx = src.toInt()
        val frac = (src - idx).toFloat()
        val a = input[idx]
        val b = input[(idx + 1).coerceAtMost(input.size - 1)]
        out[i] = a + (b - a) * frac
    }
    return out
}

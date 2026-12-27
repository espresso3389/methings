package jp.espresso3389.methings.device

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

internal const val KOME_VOICE_NAME = "kome-mio"
internal const val KOME_LANGUAGE = "ja-JP"
internal const val KOME_SAMPLE_RATE = 24000

internal object KomeTtsNative {
    private val loaded: Boolean by lazy {
        runCatching {
            System.loadLibrary("kome_tts")
            true
        }.getOrDefault(false)
    }

    fun isLibraryLoaded(): Boolean = loaded

    @JvmStatic
    external fun nativeInit(voiceBytes: ByteArray, yomiBytes: ByteArray, wordsBytes: ByteArray?): Boolean

    @JvmStatic
    external fun nativeSplitSentences(text: String): Array<String>?

    @JvmStatic
    external fun nativeSynthesizeSentence(sentence: String, speed: Float): ShortArray?
}

internal class KomeTtsEngine(private val context: Context) {
    private val initMutex = Mutex()
    @Volatile private var initialized = false
    @Volatile private var availableCache: Boolean? = null

    private val generation = AtomicInteger(0)
    private val pending = ConcurrentHashMap<String, CompletableDeferred<String>>()
    @Volatile private var activeTrack: AudioTrack? = null

    private val playbackExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "kome-tts").apply { isDaemon = true }
    }

    fun isAvailable(): Boolean {
        availableCache?.let { return it }
        val ok = KomeTtsNative.isLibraryLoaded() &&
            assetExists("kome/voice.lzma") &&
            assetExists("kome/mame-yomi.lzma")
        availableCache = ok
        return ok
    }

    private fun assetExists(path: String): Boolean =
        runCatching { context.assets.open(path).use { true } }.getOrDefault(false)

    private fun readAsset(path: String): ByteArray =
        context.assets.open(path).use { it.readBytes() }

    private suspend fun ensureInitialized() {
        if (initialized) return
        initMutex.withLock {
            if (initialized) return
            check(isAvailable()) { "tts_unavailable" }
            val ok = withContext(Dispatchers.IO) {
                val voice = readAsset("kome/voice.lzma")
                val yomi = readAsset("kome/mame-yomi.lzma")
                val words = runCatching { readAsset("kome/words.lzma") }.getOrNull()
                KomeTtsNative.nativeInit(voice, yomi, words)
            }
            check(ok) { "tts_unavailable" }
            initialized = true
        }
    }

    fun stop() {
        generation.incrementAndGet()
        pending.keys.toList().forEach { pending.remove(it)?.complete("tts_stopped") }
        activeTrack?.let { track ->
            runCatching { track.pause() }
            runCatching { track.flush() }
            runCatching { track.stop() }
        }
    }

    fun shutdown() {
        stop()
        playbackExecutor.shutdownNow()
    }

    suspend fun speak(
        text: String,
        rate: Float,
        wait: Boolean,
        timeoutMs: Long,
        enqueue: Boolean = false,
    ): JSONObject {
        require(text.isNotBlank() && text.length <= 4000) { "invalid_text_length" }
        ensureInitialized()
        val ticket = if (enqueue) generation.get() else {
            stop()
            generation.get()
        }
        check(pending.size < 32) { "tts_queue_full" }
        val id = UUID.randomUUID().toString()
        val done = CompletableDeferred<String>()
        pending[id] = done

        playbackExecutor.execute {
            runUtterance(id, text, rate.coerceIn(0.5f, 4.0f), ticket, done)
        }

        if (wait) {
            try {
                val result = withTimeoutOrNull(timeoutMs) { done.await() } ?: error("tts_timeout")
                check(result == "completed") { result }
            } finally {
                if (pending.containsKey(id) && !done.isCompleted) stop()
            }
        }

        return JSONObject()
            .put("status", if (wait) "completed" else "queued")
            .put("voice", KOME_VOICE_NAME)
            .put("utterance_id", id)
            .put("spoken", text)
    }

    private fun runUtterance(
        id: String,
        text: String,
        rate: Float,
        ticket: Int,
        done: CompletableDeferred<String>,
    ) {
        try {
            if (ticket != generation.get()) {
                done.complete("tts_stopped")
                return
            }
            val sentences = KomeTtsNative.nativeSplitSentences(text).orEmpty().filter { it.isNotBlank() }
            if (sentences.isEmpty()) {
                done.complete("completed")
                return
            }

            val minBuf = AudioTrack.getMinBufferSize(
                KOME_SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            ).coerceAtLeast(4800 * 2)

            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(KOME_SAMPLE_RATE)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(minBuf * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()

            activeTrack = track
            try {
                track.play()
                val gap = ShortArray(4800) // 0.2s pause between sentences
                val tail = ShortArray(2400) // 0.1s trailing silence to avoid clipping
                for ((idx, sentence) in sentences.withIndex()) {
                    if (ticket != generation.get()) break
                    val pcm = KomeTtsNative.nativeSynthesizeSentence(sentence, rate) ?: continue
                    if (pcm.isEmpty()) continue
                    if (!writePcm(track, pcm, ticket)) break
                    if (idx + 1 < sentences.size && ticket == generation.get()) {
                        writePcm(track, gap, ticket)
                    }
                }
                if (ticket == generation.get()) {
                    writePcm(track, tail, ticket)
                }
            } finally {
                if (activeTrack === track) activeTrack = null
                runCatching { track.stop() }
                runCatching { track.release() }
            }

            done.complete(if (ticket == generation.get()) "completed" else "tts_stopped")
        } catch (_: Throwable) {
            done.complete("tts_error")
        } finally {
            pending.remove(id)
        }
    }

    private fun writePcm(track: AudioTrack, pcm: ShortArray, ticket: Int): Boolean {
        var offset = 0
        val chunkSize = 4096
        while (offset < pcm.size) {
            if (ticket != generation.get()) return false
            val count = minOf(chunkSize, pcm.size - offset)
            val written = track.write(pcm, offset, count, AudioTrack.WRITE_BLOCKING)
            if (written <= 0) return false
            offset += written
        }
        return true
    }
}

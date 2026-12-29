package jp.espresso3389.methings.device

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

internal data class SpeechOptions(
    val language: String,
    val voice: String,
    val rate: Float,
    val pitch: Float,
    val offline: Boolean,
    val engine: String = "auto",
) {
    companion object {
        fun parse(args: JSONObject): SpeechOptions {
            val tag = args.optString("language").trim().ifEmpty { Locale.getDefault().toLanguageTag() }
            val locale = Locale.Builder().setLanguageTag(tag).build()
            require(locale.language.isNotEmpty()) { "invalid_language" }
            fun factor(key: String, max: Double = 2.0): Float {
                val value = if (args.has(key)) args.getDouble(key) else 1.0
                require(value in 0.5..max) { "invalid_$key" }
                return value.toFloat()
            }
            val engine = args.optString("engine").trim().lowercase(Locale.ROOT).ifEmpty { "auto" }
            require(engine in listOf("auto", "tinyasr", "android")) { "invalid_engine" }
            return SpeechOptions(locale.toLanguageTag(), args.optString("voice"), factor("rate", 4.0),
                factor("pitch", 2.0), args.optBoolean("on_device", true), engine)
        }
    }
}

// Asks for the phone's own speech engine and the voice chosen there.
internal const val SYSTEM_VOICE_NAME = "system"

internal enum class TtsBackend { KOME, ANDROID }

internal fun selectTtsBackend(options: SpeechOptions, komeAvailable: Boolean): TtsBackend {
    if (options.voice == KOME_VOICE_NAME) return TtsBackend.KOME
    if (options.voice.isNotEmpty()) return TtsBackend.ANDROID
    val lang = Locale.forLanguageTag(options.language).language
    if (lang.equals("ja", ignoreCase = true) && komeAvailable) return TtsBackend.KOME
    return TtsBackend.ANDROID
}

// Engine operations run on Main. Binder callbacks only resolve their own utterance.
internal class SpeechOutput(private val context: Context) {
    private val kome = KomeTtsEngine(context)
    private var engine: TextToSpeech? = null
    private var ready: CompletableDeferred<Boolean>? = null
    private var generation = 0
    private val pending = ConcurrentHashMap<String, CompletableDeferred<String>>()
    private val listener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) = Unit
        override fun onDone(utteranceId: String) { pending.remove(utteranceId)?.complete("completed") }
        @Deprecated("Android compatibility callback")
        override fun onError(utteranceId: String) { pending.remove(utteranceId)?.complete("tts_error") }
        @Suppress("OVERRIDE_DEPRECATION")
        override fun onError(utteranceId: String, errorCode: Int) {
            pending.remove(utteranceId)?.complete("tts_error_$errorCode")
        }
        override fun onStop(utteranceId: String, interrupted: Boolean) {
            pending.remove(utteranceId)?.complete("tts_stopped")
        }
    }

    private suspend fun engine(): TextToSpeech {
        val init = ready ?: CompletableDeferred<Boolean>().also { deferred ->
            engine = TextToSpeech(context) { deferred.complete(it == TextToSpeech.SUCCESS) }
            ready = deferred
        }
        if (withTimeoutOrNull(8000) { init.await() } != true) {
            if (ready === init) shutdown()
            error("tts_unavailable")
        }
        return engine ?: error("tts_stopped")
    }

    suspend fun voices(language: String): JSONObject = withContext(Dispatchers.Main.immediate) {
        val items = JSONArray()
        if (kome.isAvailable() &&
            (language.isBlank() || KOME_LANGUAGE.equals(language, true) || language.equals("ja", true) || language.startsWith("ja-", true))
        ) {
            items.put(
                JSONObject()
                    .put("name", KOME_VOICE_NAME)
                    .put("language", KOME_LANGUAGE)
                    .put("network_required", false)
                    .put("installed", true)
                    .put("engine", "kome-tts")
            )
        }
        val tts = runCatching { engine() }.getOrNull()
        tts?.voices.orEmpty().sortedBy { it.name }.forEach { voice ->
            val tag = voice.locale.toLanguageTag()
            if (language.isBlank() || tag.equals(language, true) || tag.startsWith("$language-", true)) {
                items.put(JSONObject().put("name", voice.name).put("language", tag)
                    .put("network_required", voice.isNetworkConnectionRequired)
                    .put("installed", TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in voice.features.orEmpty()))
            }
        }
        if (items.length() == 0 && tts == null) error("tts_unavailable")
        JSONObject().put("voices", items)
    }

    private fun stopAndroid() {
        generation++
        pending.keys.toList().forEach { pending.remove(it)?.complete("tts_stopped") }
        engine?.stop()
    }

    fun stop() {
        kome.stop()
        stopAndroid()
    }

    fun shutdown() {
        kome.shutdown()
        stopAndroid()
        ready?.complete(false)
        ready = null
        engine?.shutdown()
        engine = null
    }

    suspend fun speak(text: String, options: SpeechOptions, wait: Boolean, timeoutMs: Long, enqueue: Boolean = false): JSONObject {
        when (selectTtsBackend(options, kome.isAvailable())) {
            TtsBackend.KOME -> {
                if (!enqueue) {
                    withContext(Dispatchers.Main.immediate) { stopAndroid() }
                }
                return kome.speak(text, options.rate, wait, timeoutMs, enqueue)
            }
            TtsBackend.ANDROID -> {
                if (!enqueue) kome.stop()
                return speakAndroid(text, options, wait, timeoutMs, enqueue)
            }
        }
    }

    private suspend fun speakAndroid(text: String, options: SpeechOptions, wait: Boolean, timeoutMs: Long, enqueue: Boolean): JSONObject =
        withContext(Dispatchers.Main.immediate) {
            require(text.isNotBlank() && text.length <= TextToSpeech.getMaxSpeechInputLength()) { "invalid_text_length" }
            val ticket = if (enqueue) generation else ++generation
            val tts = engine()
            check(ticket == generation) { "tts_stopped" }
            val locale = Locale.forLanguageTag(options.language)
            val voices = tts.voices.orEmpty()
            val system = options.voice == SYSTEM_VOICE_NAME
            val voice = if (options.voice.isNotEmpty() && !system) {
                voices.firstOrNull { it.name == options.voice } ?: error("voice_not_found")
            } else {
                val usable = voices.filter { it.locale.language == locale.language &&
                    (locale.country.isEmpty() || it.locale.country == locale.country) &&
                    (!options.offline || !it.isNetworkConnectionRequired) &&
                    TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in it.features.orEmpty()
                }
                val preferred = if (system) runCatching { tts.defaultVoice }.getOrNull()?.name else null
                usable.firstOrNull { it.name == preferred } ?: usable.maxByOrNull { it.quality }
                    ?: error("tts_language_unavailable")
            }
            check(!options.offline || !voice.isNetworkConnectionRequired) { "voice_requires_network" }
            check(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in voice.features.orEmpty()) { "voice_not_installed" }
            if (!enqueue) {
                pending.keys.toList().forEach { pending.remove(it)?.complete("tts_stopped") }
                tts.stop()
            }
            check(pending.size < 32) { "tts_queue_full" }
            check(tts.setVoice(voice) == TextToSpeech.SUCCESS &&
                tts.setSpeechRate(options.rate) == TextToSpeech.SUCCESS &&
                tts.setPitch(options.pitch) == TextToSpeech.SUCCESS) { "tts_configuration_failed" }
            val id = UUID.randomUUID().toString()
            val done = CompletableDeferred<String>()
            pending[id] = done
            tts.setOnUtteranceProgressListener(listener)
            if (tts.speak(text, if (enqueue) TextToSpeech.QUEUE_ADD else TextToSpeech.QUEUE_FLUSH, null, id) != TextToSpeech.SUCCESS) {
                pending.remove(id)
                error("tts_rejected")
            }
            if (wait) {
                try {
                    val result = withTimeoutOrNull(timeoutMs) { done.await() } ?: error("tts_timeout")
                    check(result == "completed") { result }
                } finally {
                    if (pending.containsKey(id) && !done.isCompleted) stop()
                }
            }
            JSONObject().put("status", if (wait) "completed" else "queued")
                .put("voice", voice.name).put("utterance_id", id).put("spoken", text)
        }
}

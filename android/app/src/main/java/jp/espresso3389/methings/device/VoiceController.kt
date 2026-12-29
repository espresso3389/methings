package jp.espresso3389.methings.device

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.speech.SpeechRecognizer
import android.widget.Toast
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import jp.espresso3389.methings.agent.AgentRunner
import jp.espresso3389.methings.util.SharedFiles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import org.json.JSONArray
import org.json.JSONObject

internal class VoiceController(private val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val output = SpeechOutput(context)
    val tinyAsrModels = TinyAsrModelManager(context)
    val tinyAsr = TinyAsrEngine(context, tinyAsrModels)
    private val auditWriter = Executors.newSingleThreadExecutor()
    private var activity: Activity? = null
    private val microphone = Mutex()
    lateinit var runner: AgentRunner
    private var active: Session? = null
    private var last: Session? = null
    @Volatile var chatActive = false
        private set
    val activeState: String get() = active?.state.orEmpty()
    val activePartial: String get() = active?.partial.orEmpty()
    val activeMode: String get() = active?.mode.orEmpty()

    private class Session(val mode: String, val chat: String, val cli: String) {
        val id = UUID.randomUUID().toString()
        val started = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()
        var state = "pending"
        var reason = ""
        var transcript = ""
        val revision = MutableStateFlow(0)
        var partial = ""
        fun changed() { revision.value++ }
        var turns = 0
        var job: Job? = null
        fun status() = JSONObject().put("session_id", id).put("mode", mode).put("status", state)
            .put("turns", turns).put("reason", reason).apply {
                put("revision", revision.value)
                if (mode != "voice_chat") put("text", transcript.trimEnd()).put("partial", partial)
            }
    }

    fun attach(host: Activity) { activity = host }
    fun detach(host: Activity) {
        if (activity !== host) return
        activity = null
        stopInput("background")
    }

    fun cancelSession() {
        scope.launch {
            stopInput("session_changed")
            last = null
        }
    }

    fun emergencyStop() {
        scope.launch {
            stopInput("stopped")
            output.stop()
        }
    }

    fun stopFromUi() {
        scope.launch {
            stopInput("stopped")
            output.stop()
        }
    }

    fun shutdown() {
        scope.launch {
            stopInput("service_stopped")
            output.shutdown()
            tinyAsr.shutdown()
        }
    }

    fun tinyAsrModelsStatus(): JSONObject = tinyAsrModels.statusJson(tinyAsr.isNativeAvailable())

    fun startTinyAsrDownload(packId: String): JSONObject {
        val pack = tinyAsrModels.findPackById(packId) ?: error("unknown_pack")
        val existing = tinyAsrModels.progress(pack.id)
        if (existing != null && (existing.state == "downloading" || existing.state == "extracting")) {
            return JSONObject().put("ok", true).put("pack_id", pack.id).put("state", existing.state)
        }
        scope.launch(Dispatchers.IO) {
            runCatching { tinyAsrModels.downloadPack(pack.id) }
        }
        return JSONObject().put("ok", true).put("pack_id", pack.id).put("state", "downloading")
    }

    fun deleteTinyAsrModel(packId: String): JSONObject {
        val deleted = tinyAsrModels.deletePack(packId) { tinyAsr.unloadCachedModels() }
        return JSONObject().put("ok", deleted).put("pack_id", packId)
    }

    private fun audit(event: String, chat: String = runner.activeSessionId.value) {
        val line = "${System.currentTimeMillis()} $chat $event\n"
        auditWriter.execute {
            runCatching {
                val file = File(context.filesDir, "voice_audit.log")
                if (file.length() > 131072) file.writeText(file.readText().takeLast(65536))
                file.appendText(line)
            }
        }
    }

    suspend fun <T> record(block: suspend () -> T): T {
        check(microphone.tryLock()) { "microphone_busy" }
        return try { block() } finally { microphone.unlock() }
    }

    private fun stopInput(reason: String) {
        val session = active ?: return
        session.reason = reason
        session.job?.cancel()
    }

    private fun local(en: String, ja: String) = if (Locale.getDefault().language == "ja") ja else en

    private suspend fun approve(host: Activity, s: Session, opts: SpeechOptions, seconds: Int) {
        val consent = CompletableDeferred<Boolean>()
        val destination = if (s.mode == "voice_chat") {
            local("Send each recognized message to ${s.cli} and read replies aloud.",
                "認識した発話を ${s.cli} に送信し、返答を読み上げます。")
        } else local("Return recognized speech to the requesting agent or client.",
            "認識した音声をテキストにして、要求元のエージェントまたはクライアントに渡します。")
        val engine = if (opts.offline) local("On-device speech only.", "音声処理は端末内のみです。")
            else local("System speech services may send audio or text online.", "音声やテキストが外部の音声サービスに送られる場合があります。")
        val dialog = AlertDialog.Builder(host)
            .setTitle(local("Allow microphone access?", "マイクの使用を許可しますか？"))
            .setMessage("$destination\n$engine\n${opts.language} · $seconds " + local("seconds maximum", "秒まで"))
            .setPositiveButton(android.R.string.ok) { _, _ -> consent.complete(true) }
            .setNegativeButton(android.R.string.cancel) { _, _ -> consent.complete(false) }
            .setOnCancelListener { consent.complete(false) }.show()
        try {
            check(withTimeoutOrNull(30000) { consent.await() } == true) { "consent_denied" }
        } finally { dialog.dismiss() }
    }

    private suspend fun runInput(s: Session, args: JSONObject, host: Activity) {
        val opts = SpeechOptions.parse(args)
        val once = s.mode == "stt_listen"
        val chat = s.mode == "voice_chat"
        val seconds = args.optInt("duration_sec", if (once) 20 else 180).coerceIn(1, if (once) 60 else 600)
        val phrase = args.optString("wake_phrase").trim()
        val timeout = args.optLong("timeout_ms", 20000).coerceIn(1000, 60000)
            .let { if (once) it.coerceAtMost(seconds * 1000L) else it }
        // A one-shot attempt can listen for the whole session. Let it return its text before the session ends.
        val sessionLimit = seconds * 1000L + if (once) TINYASR_GRACE_MS + 1000L else 0L
        val uiInitiated = args.optBoolean("ui_initiated", false)
        val backend = selectSttBackend(
            options = opts,
            tinyAsrReady = tinyAsr.isReadyForLanguage(opts.language),
            androidOnDeviceAvailable = onDeviceAvailable(context),
            androidSystemAvailable = SpeechRecognizer.isRecognitionAvailable(context),
        )
        check(backend != null) {
            when {
                opts.engine == "tinyasr" -> "tinyasr_model_missing"
                opts.offline -> "on_device_unavailable"
                else -> "recognizer_unavailable"
            }
        }
        check(PermissionHelper.hasAll(context, listOf(Manifest.permission.RECORD_AUDIO))) { "microphone_permission_required" }
        if (!uiInitiated) {
            approve(host, s, opts, seconds)
        }
        check(activity === host && runner.activeSessionId.value == s.chat) { "session_changed" }
        audit("${s.mode} approved on_device=${opts.offline} engine=${backend.name.lowercase()} ui=$uiInitiated", s.chat)
        val panel = if (!uiInitiated) {
            AlertDialog.Builder(host)
                .setTitle(if (chat) local("Voice chat", "音声会話") else local("Speech recognition", "音声認識"))
                .setMessage("")
                .setNegativeButton(local("Stop", "停止")) { _, _ -> stopInput("stopped") }
                .setOnCancelListener { stopInput("stopped") }.show()
        } else null
        fun state(key: String, en: String, ja: String) {
            s.state = key
            s.changed()
            panel?.setMessage(local(en, ja))
        }
        try {
            chatActive = chat
            output.stop()
            s.state = "starting"
            s.started.complete(Unit)
            withTimeout(sessionLimit) {
                if (chat) {
                    state("waiting", "Waiting for the current turn…", "現在の応答を待っています…")
                    runner.isRunning.first { !it }
                }
                while (isActive) {
                    check(activity === host && runner.activeSessionId.value == s.chat) { "session_changed" }
                    state("listening", "Listening… $phrase", "聞き取り中… $phrase")
                    val heard = recognize(context, opts, timeout, tinyAsr) { partial ->
                        val visible = voiceMessage(partial, phrase)
                        if (visible != s.partial) {
                            s.partial = visible
                            s.changed()
                        }
                        panel?.setMessage(partial.ifBlank { local("Listening…", "聞き取り中…") })
                    }
                    s.partial = ""
                    val text = voiceMessage(heard, phrase)
                    if (text.isEmpty()) {
                        s.changed()
                        if (once) error("no_speech")
                        delay(350)
                        continue
                    }
                    s.turns++
                    audit("${s.mode} recognized", s.chat)
                    if (chat) {
                        state("thinking", "Waiting for ${s.cli}…", "${s.cli} の応答を待っています…")
                        // Keep at most one utterance ahead of playback so Android can synthesize it early.
                        coroutineScope {
                            val stream = VoiceStream()
                            var playing: Deferred<JSONObject>? = null
                            suspend fun readChunks(parts: List<String>) {
                                for (part in parts) {
                                    ensureActive()
                                    state("speaking", "Speaking…", "読み上げ中…")
                                    audit("voice_chat speak", s.chat)
                                    val queued = async(start = CoroutineStart.UNDISPATCHED) {
                                        output.speak(part, opts, wait = true, timeoutMs = 120000, enqueue = true)
                                    }
                                    playing?.await()
                                    playing = queued
                                }
                            }
                            runner.voiceTurn(text, s.chat, s.cli).collect { delta ->
                                readChunks(stream.feed(delta))
                            }
                            readChunks(stream.feed("", finished = true))
                            playing?.await()
                        }
                    } else {
                        s.transcript = (s.transcript + text + "\n").takeLast(16000)
                        s.changed()
                        if (once) break
                    }
                    delay(350)
                }
            }
        } finally { panel?.dismiss() }
    }

    private suspend fun start(mode: String, args: JSONObject): JSONObject {
        val host = activity ?: error("foreground_required")
        val cli = runner.selectedVoiceCli()
        val expectedChat = args.optString("chat_id")
        check(expectedChat.isEmpty() || expectedChat == runner.activeSessionId.value) { "session_changed" }
        if (mode == "voice_chat") check(cli != null) { "agent_unavailable" }
        check(microphone.tryLock()) { "microphone_busy" }
        val s = Session(mode, expectedChat.ifEmpty { runner.activeSessionId.value }, cli.orEmpty())
        active = s
        last = null
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                runInput(s, args, host)
                s.state = "completed"
            } catch (_: TimeoutCancellationException) {
                s.reason = "timeout"
            } catch (_: CancellationException) {
                if (s.reason.isEmpty()) s.reason = "stopped"
            } catch (e: Exception) {
                s.reason = e.message?.takeIf { it.matches(Regex("[a-z0-9_]+")) } ?: "voice_error"
                if (s.started.isCompleted && activity === host) {
                    Toast.makeText(host, local("Voice stopped", "音声機能を停止しました") + " (${s.reason})", Toast.LENGTH_LONG).show()
                }
            } finally {
                if (s.reason.isNotEmpty()) s.state = "stopped"
                audit("$mode ${s.state} ${s.reason}", s.chat)
                chatActive = false
                active = null
                last = s
                microphone.unlock()
                s.started.complete(Unit)
                s.partial = ""
                s.changed()
                s.finished.complete(Unit)
                scope.launch { delay(60000); if (last === s) last = null }
            }
        }
        s.job = job
        job.start()
        try {
            s.started.await()
            if (mode == "stt_listen") s.finished.await()
        } catch (e: CancellationException) {
            job.cancel()
            throw e
        }
        check(s.reason.isEmpty()) { s.reason }
        return s.status()
    }

    suspend fun execute(name: String, args: JSONObject): JSONObject = withContext(Dispatchers.Main.immediate) {
        audit(name)
        when (name) {
            "tts_voices" -> output.voices(args.optString("language"))
            "tts_stop" -> {
                if (active?.state == "speaking") stopInput("tts_stopped")
                output.stop()
                JSONObject().put("status", "stopped")
            }
            "tts_speak" -> {
                check(active == null) { "voice_busy" }
                output.speak(args.getString("text"), SpeechOptions.parse(args), args.optBoolean("wait", false),
                    args.optLong("timeout_ms", 60000).coerceIn(1000, 120000), args.optBoolean("enqueue", false))
            }
            "stt_listen", "stt_start" -> start(name, args)
            "stt_status" -> {
                val lang = args.optString("language").trim().ifEmpty { Locale.getDefault().toLanguageTag() }
                val androidLocal = onDeviceAvailable(context)
                val tinyReady = tinyAsr.isReadyForLanguage(lang)
                val tinyLangs = tinyAsrModels.installedLanguages()
                JSONObject()
                    .put("active", active != null)
                    .put("foreground", activity != null)
                    .put("on_device_available", androidLocal || tinyReady || tinyLangs.isNotEmpty())
                    .put("android_on_device_available", androidLocal)
                    .put("system_available", SpeechRecognizer.isRecognitionAvailable(context))
                    .put("microphone_granted", PermissionHelper.hasAll(context, listOf(Manifest.permission.RECORD_AUDIO)))
                    .put("tinyasr_available", tinyAsr.isNativeAvailable())
                    .put("tinyasr_ready", tinyReady)
                    .put("tinyasr_languages", JSONArray(tinyLangs))
                    .put("tinylid_ready", tinyAsr.isLidReady())
            }
            "stt_transcribe_file" -> {
                val file = resolveAudioFile(args.getString("path"))
                val language = args.optString("language").trim().ifEmpty { null }
                val beam = args.optInt("beam", 4).coerceIn(1, 8)
                val includeWords = args.optBoolean("include_words", false)
                val result = tinyAsr.transcribeFile(file, language, beam)
                JSONObject()
                    .put("text", result.text)
                    .put("language", result.language)
                    .put("duration_sec", result.durationSec)
                    .put("engine", "tinyasr")
                    .apply {
                        if (result.detectedLanguage != null) {
                            put("detected_language", result.detectedLanguage)
                            put("detected_probability", result.detectedProbability ?: 0.0)
                        }
                        if (includeWords) {
                            val arr = JSONArray()
                            result.words.forEach { w ->
                                arr.put(JSONObject().put("text", w.text).put("start", w.start).put("end", w.end))
                            }
                            put("words", arr)
                        }
                    }
            }
            "stt_detect_language" -> {
                val file = resolveAudioFile(args.getString("path"))
                val candidates = args.optString("candidates").trim()
                    .split(',').map { it.trim() }.filter { it.isNotEmpty() }
                val lid = tinyAsr.detectLanguage(file, candidates)
                JSONObject()
                    .put("detected", lid != null)
                    .put("language", lid?.language.orEmpty())
                    .put("probability", lid?.probability ?: 0.0)
                    .put("engine", "tinylid")
            }
            else -> {
                val action = if (name == "voice_chat") args.optString("action", "start")
                    else if (name == "stt_stop") "stop" else "read"
                if (action == "start") return@withContext start(name, args)
                require(action in listOf("read", "status", "stop")) { "invalid_action" }
                val s = active ?: last ?: error("session_not_found")
                check(s.chat == runner.activeSessionId.value && s.id == args.optString("session_id") &&
                    (s.mode == "voice_chat") == (name == "voice_chat")) { "session_not_found" }
                if (action == "stop" && active === s) {
                    stopInput("stopped")
                    s.finished.await()
                }
                val after = args.optInt("after_revision", -1)
                if (active === s && after == s.revision.value) {
                    withTimeoutOrNull(args.optLong("wait_ms", 0).coerceIn(0, 10000)) {
                        s.revision.first { it != after }
                    }
                }
                s.status()
            }
        }
    }

    private fun resolveAudioFile(rawPath: String): File {
        val trimmed = rawPath.trim()
        require(trimmed.isNotEmpty()) { "invalid_path" }
        val clean = trimmed.removePrefix("/files/")
        val candidate = File(trimmed)
        val file = when {
            candidate.isAbsolute && candidate.isFile -> candidate
            else -> {
                val shared = File(SharedFiles(context).dir(), clean)
                if (shared.isFile) shared else File(context.filesDir, clean)
            }
        }
        require(file.isFile && file.canRead()) { "file_not_found" }
        return file
    }
}

internal fun voiceMessage(text: String, phrase: String): String {
    if (phrase.isEmpty()) return text.trim()
    if (!text.startsWith(phrase, ignoreCase = true)) return ""
    return text.drop(phrase.length).trimStart(' ', ',', '.', '、', '。', ':')
}

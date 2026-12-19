package jp.espresso3389.methings.agent

import jp.espresso3389.methings.device.GitHubNotificationPayload
import jp.espresso3389.methings.service.CliHarness
import jp.espresso3389.methings.service.TermuxBootstrapManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

enum class ChatRole { USER, ASSISTANT, TOOL, ERROR }

data class ChatEntry(
    val id: Long = System.nanoTime(),
    val role: ChatRole,
    val sender: String? = null,
    val title: String? = null,
    val text: String,
    val imageBase64Jpeg: String? = null,
    val attachmentName: String? = null,
    val slamX: Double? = null,
    val slamY: Double? = null,
    val slamYawDeg: Double? = null,
    val slamKeyframeId: String? = null,
    val createdAtMs: Long? = System.currentTimeMillis(),
    val durationMs: Long? = null,
)

data class PendingAttachment(
    val name: String,
    val mimeType: String,
    val imageBase64Jpeg: String? = null,
    val textContent: String? = null,
    val sizeBytes: Long = 0L,
)

data class SummonTarget(
    val handle: String,
    val peerId: String = "",
    val sessionId: String = "",
    val sessionTitle: String = "",
    val writeMode: String = "readonly", // "readonly" | "append"
)

private class IsolatedCliRun(
    val runId: String,
    val done: CompletableDeferred<Pair<Int, String>> = CompletableDeferred(),
    val textParts: MutableList<String> = mutableListOf(),
    val streamBuf: StringBuilder = StringBuilder(),
    @Volatile var finalFallback: String = "",
    @Volatile var errorText: String = "",
    @Volatile var capturedImageB64: String? = null,
    @Volatile var sentFileToPeer: Boolean = false,
)

private class AsyncInvokeJob(
    val id: String,
    val createdAtMs: Long = System.currentTimeMillis(),
    val done: CompletableDeferred<JSONObject> = CompletableDeferred(),
)

class AgentRunner(
    private val settingsStore: SettingsStore,
    private val llmClient: LlmClient,
    private val toolRegistry: ToolRegistry,
    private val sessionStore: SessionStore,
    private val memoryStore: MemoryStore,
    private val termuxBootstrap: TermuxBootstrapManager? = null,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val history = mutableListOf<ConversationMessage>()
    private val cliSessionIds = mutableMapOf<String, String>()
    private var activeSessionCliId: String? = null
    private var activeSessionModel: String? = null
    private val mentionLock = Object()
    private var voiceStream: Channel<String>? = null
    private var claudePartial = false
    private val toolTimes = CliToolTimes()
    private val isolatedRuns = ConcurrentHashMap<String, IsolatedCliRun>()
    private val invokeJobs = ConcurrentHashMap<String, AsyncInvokeJob>()
    private var activeRunId: String? = null
    private var activeRunCliId: String? = null
    private var activeRunStartedAtMs: Long = 0L
    private var activeStreamEntryId: Long? = null
    private var activeRunEmittedAssistant: Boolean = false
    private var activeRunSenderLabel: String = "Assistant"

    private val _sessions = MutableStateFlow<List<ChatSessionSummary>>(emptyList())
    val sessions: StateFlow<List<ChatSessionSummary>> = _sessions.asStateFlow()

    private val _activeSessionId = MutableStateFlow("")
    val activeSessionId: StateFlow<String> = _activeSessionId.asStateFlow()

    private val _activeSessionTitle = MutableStateFlow("New Chat")
    val activeSessionTitle: StateFlow<String> = _activeSessionTitle.asStateFlow()

    private val _chatEntries = MutableStateFlow<List<ChatEntry>>(emptyList())
    val chatEntries: StateFlow<List<ChatEntry>> = _chatEntries.asStateFlow()

    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    private val _statusText = MutableStateFlow("Idle")
    val statusText: StateFlow<String> = _statusText.asStateFlow()

    private var activeJob: Job? = null

    init {
        restoreOrInitSession()
    }

    private fun restoreOrInitSession() {
        val activeRun = sessionStore.loadActiveRun()
        val lastId = activeRun?.sessionId ?: sessionStore.getLastActiveSessionId()
        val summaries = sessionStore.listSummaries()
        val toLoad = when {
            lastId != null -> sessionStore.loadSession(lastId)
            summaries.isNotEmpty() -> sessionStore.loadSession(summaries.first().id)
            else -> null
        }
        if (toLoad != null) {
            applySession(toLoad)
        } else {
            val fresh = ChatSessionData()
            sessionStore.saveSession(fresh)
            applySession(fresh)
        }
        if (activeRun != null && _activeSessionId.value == activeRun.sessionId) {
            activeRunId = activeRun.runId
            activeRunCliId = activeRun.cliId.ifBlank { activeSessionCliId }
            activeRunSenderLabel = activeRun.senderLabel
            activeStreamEntryId = activeRun.streamEntryId
            activeRunEmittedAssistant = activeRun.emittedAssistant
            activeRunStartedAtMs = activeRun.startedAtMs
            _isRunning.value = true
            _statusText.value = "${activeRun.senderLabel} 継続中..."
        } else if (activeRun != null) {
            sessionStore.clearActiveRun()
        }
        refreshSessionList()
    }

    private fun applySession(session: ChatSessionData) {
        if (_activeSessionId.value.isNotEmpty()) toolRegistry.voice.cancelSession()
        history.clear()
        history.addAll(session.messages)
        cliSessionIds.clear()
        cliSessionIds.putAll(session.cliSessionIds)
        activeSessionCliId = session.lastCliId
        activeSessionModel = session.lastModel
        if (session.lastCliId != null) {
            val matched = CliHarness.entries.firstOrNull { it.id == session.lastCliId }
            if (matched != null) {
                termuxBootstrap?.selectActiveCli(matched)
                if (session.lastModel != null) {
                    termuxBootstrap?.selectModelForCli(matched, session.lastModel)
                }
            }
        }
        _activeSessionId.value = session.id
        _activeSessionTitle.value = session.title
        _chatEntries.value = session.entries
        sessionStore.setLastActiveSessionId(session.id)
    }

    @Synchronized
    fun recordSessionAgentSelection(cli: CliHarness, model: String?, expectedSession: String?): Boolean {
        if (sessionBusy || (expectedSession != null && expectedSession != _activeSessionId.value)) return false
        toolRegistry.voice.cancelSession()
        termuxBootstrap?.selectActiveCli(cli)
        if (model != null) termuxBootstrap?.selectModelForCli(cli, model)
        activeSessionCliId = cli.id
        activeSessionModel = model ?: (termuxBootstrap?.status?.value?.selectedModels?.get(cli) ?: "")
        persistActiveSession()
        return true
    }

    @Synchronized
    private fun persistActiveSession() {
        val id = _activeSessionId.value.ifBlank { return }
        // Keep only the latest 2 images in LLM message history and latest 8 in UI entries so session JSON stays fast & small
        val trimmedMessages = trimImagesInMessages(history.toList(), maxImages = 2)
        val trimmedEntries = trimImagesInEntries(_chatEntries.value, maxImages = 8)
        val curSt = termuxBootstrap?.status?.value
        val savedCliId = activeSessionCliId ?: curSt?.selectedCli?.id
        val savedModel = activeSessionModel ?: curSt?.selectedCli?.let { curSt.selectedModels[it] ?: "" }
        val data = ChatSessionData(
            id = id,
            title = _activeSessionTitle.value,
            updatedAtMs = System.currentTimeMillis(),
            entries = trimmedEntries,
            messages = trimmedMessages,
            cliSessionIds = cliSessionIds.toMap(),
            lastCliId = savedCliId,
            lastModel = savedModel,
        )
        sessionStore.saveSession(data)
        if (activeRunId != null) {
            persistActiveRunSnapshot()
        }
        refreshSessionList()
    }

    private fun persistActiveRunSnapshot() {
        val rid = activeRunId ?: return
        val sid = _activeSessionId.value.ifBlank { return }
        sessionStore.saveActiveRun(
            ActiveRunSnapshot(
                runId = rid,
                sessionId = sid,
                cliId = activeRunCliId.orEmpty(),
                senderLabel = activeRunSenderLabel,
                streamEntryId = activeStreamEntryId,
                emittedAssistant = activeRunEmittedAssistant,
                startedAtMs = activeRunStartedAtMs.takeIf { it > 0L } ?: System.currentTimeMillis(),
            )
        )
    }

    @Synchronized
    fun flushStateForRestart() {
        persistActiveSession()
        if (activeRunId != null) {
            persistActiveRunSnapshot()
        }
    }

    private fun refreshSessionList() {
        _sessions.value = sessionStore.listSummaries()
    }

    private var pendingTurn: Any? = null
    private val sessionBusy get() = pendingTurn != null || _isRunning.value || activeJob?.isActive == true

    @Synchronized
    fun newSession(): Boolean {
        if (sessionBusy) return false
        val curSt = termuxBootstrap?.status?.value
        val curCli = curSt?.selectedCli
        val fresh = ChatSessionData(
            lastCliId = curCli?.id,
            lastModel = curCli?.let { curSt.selectedModels[it] ?: "" },
        )
        sessionStore.saveSession(fresh)
        applySession(fresh)
        refreshSessionList()
        return true
    }

    @Synchronized
    fun switchSession(id: String): Boolean {
        if (id == _activeSessionId.value) return true
        if (sessionBusy) return false
        val loaded = sessionStore.loadSession(id) ?: return false
        applySession(loaded)
        refreshSessionList()
        return true
    }

    @Synchronized
    fun deleteSession(id: String): Boolean {
        val deletingActive = id == _activeSessionId.value
        if (deletingActive && sessionBusy) return false
        sessionStore.deleteSession(id)
        val remaining = sessionStore.listSummaries()
        if (deletingActive) {
            val next = remaining.firstOrNull()?.let { sessionStore.loadSession(it.id) } ?: ChatSessionData().also {
                sessionStore.saveSession(it)
            }
            applySession(next)
        }
        refreshSessionList()
        return true
    }

    @Synchronized
    fun renameSession(id: String, newTitle: String): Boolean {
        val clean = newTitle.trim().take(80)
        if (clean.isEmpty()) return false
        if (id == _activeSessionId.value) {
            _activeSessionTitle.value = clean
            persistActiveSession()
            return true
        }
        val loaded = sessionStore.loadSession(id) ?: return false
        sessionStore.saveSession(loaded.copy(title = clean, updatedAtMs = System.currentTimeMillis()))
        refreshSessionList()
        return true
    }

    fun searchSessions(query: String, limit: Int = 30): org.json.JSONArray {
        val q = query.trim().lowercase()
        val results = org.json.JSONArray()
        if (q.isEmpty()) return results
        val summaries = sessionStore.listSummaries()
        for (sum in summaries) {
            if (results.length() >= limit) break
            val sess = sessionStore.loadSession(sum.id) ?: continue
            for (e in sess.entries.asReversed()) {
                if (results.length() >= limit) break
                val txt = e.text
                val idx = txt.lowercase().indexOf(q)
                if (idx >= 0) {
                    val start = (idx - 40).coerceAtLeast(0)
                    val end = (idx + q.length + 80).coerceAtMost(txt.length)
                    val snippet = (if (start > 0) "…" else "") +
                        txt.substring(start, end).replace('\n', ' ') +
                        (if (end < txt.length) "…" else "")
                    results.put(JSONObject().apply {
                        put("session_id", sess.id)
                        put("session_title", sess.title)
                        put("entry_id", e.id)
                        put("role", e.role.name)
                        put("sender", e.sender ?: e.role.name)
                        put("snippet", snippet)
                    })
                }
            }
        }
        return results
    }

    fun exportSessionJson(id: String = _activeSessionId.value): String? {
        if (id == _activeSessionId.value) {
            persistActiveSession()
        }
        return sessionStore.exportSessionJson(id)
    }

    @Synchronized
    fun importSessionJson(jsonText: String): Result<ChatSessionData> = runCatching {
        check(!sessionBusy) { "Session busy" }
        val imported = sessionStore.importSessionJson(jsonText)
        applySession(imported)
        refreshSessionList()
        imported
    }

    internal fun selectedVoiceCli(): String? {
        val st = termuxBootstrap?.status?.value ?: return null
        return st.selectedCli.takeIf { st.linuxReady && it in st.authenticatedClis }?.id
    }

    internal fun voiceTurn(text: String, session: String, cli: String) = flow {
        val stream = Channel<String>(2048)
        try {
            synchronized(this@AgentRunner) {
                check(!sessionBusy && voiceStream == null) { "session_busy" }
                check(requestedCli(text, CliHarness.entries.first { it.id == cli }).id == cli) { "agent_changed" }
                val rejection = sendUserMessage(text, triggerCli = true, expectedSession = session,
                    expectedCli = cli, voiceInput = true)
                check(rejection == null) { rejection ?: "agent_unavailable" }
                check(activeRunId != null) { "agent_start_failed" }
                voiceStream = stream
            }
            for (delta in stream) emit(delta)
        } finally {
            synchronized(this@AgentRunner) { if (voiceStream === stream) voiceStream = null }
            stream.cancel()
        }
    }.flowOn(Dispatchers.IO)

    private fun voiceDelta(delta: String) {
        val stream = voiceStream ?: return
        if (!stream.trySend(delta).isSuccess) stream.close(IllegalStateException("voice_backlog"))
    }

    private fun extractInlineExtendedMentions(text: String): Pair<List<SummonTarget>, String> {
        val re = Regex("""@([a-zA-Z0-9][a-zA-Z0-9_-]{0,23})#([a-zA-Z0-9_-]{3,48})""")
        val found = mutableListOf<SummonTarget>()
        val seen = mutableSetOf<String>()
        for (m in re.findAll(text)) {
            val h = m.groupValues[1]
            val sid = m.groupValues[2]
            val key = "${h.lowercase()}#$sid"
            if (seen.add(key)) {
                found.add(SummonTarget(handle = h, sessionId = sid))
            }
        }
        val cleaned = if (found.isNotEmpty()) {
            re.replace(text, "").replace(Regex("[ \\t]{2,}"), " ").trim()
        } else text
        return found to cleaned
    }

    @Synchronized
    fun sendUserMessage(
        prompt: String,
        attachment: PendingAttachment? = null,
        maxSteps: Int = 60,
        sender: String = "@user",
        triggerCli: Boolean? = null,
        interrupt: Boolean = false,
        captureNow: Boolean = false,
        expectedSession: String? = null,
        expectedCli: String? = null,
        voiceInput: Boolean = false,
        summons: List<SummonTarget> = emptyList(),
    ): String? {
        if (expectedSession != null && expectedSession != _activeSessionId.value) return "session_changed"
        val trimmed = prompt.trim()
        if (trimmed.isEmpty() && attachment == null && !captureNow) return "empty_prompt"
        val normalizedSender = sender.trim().ifEmpty { "@user" }
        val lower = trimmed.lowercase()

        val (inlineSummons, promptWithoutInline) = if (summons.isEmpty()) {
            val allMatch = Regex("""^@all(?:\s+([\s\S]*))?$""", RegexOption.IGNORE_CASE).matchEntire(trimmed)
            val mesh = toolRegistry.peerMeshController
            if (allMatch != null && mesh != null) {
                val peers = mesh.listPeers()
                val online = peers.filter { it.lastOnline == true }
                val targets = (if (online.isNotEmpty()) online else peers).map { p ->
                    SummonTarget(
                        handle = p.effectiveHandle,
                        peerId = p.id,
                        sessionId = "",
                        sessionTitle = "",
                        writeMode = "readonly",
                    )
                }
                if (targets.isNotEmpty()) {
                    targets to allMatch.groupValues[1].trim()
                } else {
                    emptyList<SummonTarget>() to trimmed
                }
            } else {
                extractInlineExtendedMentions(trimmed)
            }
        } else {
            emptyList<SummonTarget>() to trimmed
        }
        val effectiveSummons = if (summons.isNotEmpty()) summons else inlineSummons

        // Direct @<peer_handle> routing (when not using extended/all summons or explicit CLI override)
        val directPeerTarget = if (effectiveSummons.isEmpty() && !cliMention.containsMatchIn(trimmed) && !lower.contains("@all")) {
            toolRegistry.peerMeshController?.findDirectPeerMention(trimmed)
        } else null
        val shouldTriggerCli = triggerCli ?: true

        val state = termuxBootstrap?.status?.value
        if (shouldTriggerCli && directPeerTarget == null && effectiveSummons.isEmpty() && state != null) {
            if (expectedCli != null && expectedCli != state.selectedCli.id) return "session_changed"
            if (!state.linuxReady || requestedCli(trimmed, state.selectedCli) !in state.authenticatedClis) {
                return "agent_unavailable"
            }
        }
        // If interrupting an active run or capturing live view right now, run async so we freeze hardware
        // & snap the exact frame/SLAM pose at this millisecond before dispatching the new turn.
        val needsPreAction = (shouldTriggerCli && _isRunning.value && interrupt) || captureNow
        if (!voiceInput && toolRegistry.voice.chatActive && shouldTriggerCli) return "session_busy"
        if (pendingTurn != null || (shouldTriggerCli && _isRunning.value && !interrupt)) return "session_busy"
        if (needsPreAction) {
            val token = Any()
            pendingTurn = token
            scope.launch {
                val wasRunning = _isRunning.value
                if (wasRunning && interrupt) {
                    // Halt QuickJS script & M5Stack motors IMMEDIATELY, keeping ARCore SLAM alive!
                    toolRegistry.emergencyStopHardware(stopSlam = false)
                }
                val snap = if (captureNow || (wasRunning && interrupt && attachment == null && toolRegistry.arCoreSlam.isRunning)) {
                    runCatching { toolRegistry.captureInstantSnapshot(tag = "user_now") }.getOrNull()
                } else null
                val finalAttachment = attachment ?: snap?.let {
                    PendingAttachment(
                        name = "now_${it.keyframeId ?: "view"}.jpg",
                        mimeType = "image/jpeg",
                        imageBase64Jpeg = it.base64Jpeg,
                    )
                }
                val effectivePrompt = trimmed.ifEmpty {
                    if (captureNow) "今カメラに映っているこれだよ！確認してください。" else ""
                }
                synchronized(this@AgentRunner) {
                    if (pendingTurn !== token) return@launch
                    if (wasRunning && interrupt) cancel(stopSlam = false, silent = true)
                    dispatchUserMessageInternal(
                        trimmed = if (effectiveSummons.isNotEmpty() && summons.isEmpty()) promptWithoutInline else effectivePrompt,
                        attachment = finalAttachment,
                        maxSteps = maxSteps,
                        normalizedSender = normalizedSender,
                        shouldTriggerCli = shouldTriggerCli,
                        snap = snap,
                        wasInterrupt = wasRunning && interrupt,
                        directPeerTarget = directPeerTarget,
                        summons = effectiveSummons,
                    )
                }
            }.invokeOnCompletion {
                synchronized(this@AgentRunner) {
                    if (pendingTurn === token) pendingTurn = null
                }
            }
            return null
        }

        dispatchUserMessageInternal(
            trimmed = if (effectiveSummons.isNotEmpty() && summons.isEmpty()) promptWithoutInline else trimmed,
            attachment = attachment,
            maxSteps = maxSteps,
            normalizedSender = normalizedSender,
            shouldTriggerCli = shouldTriggerCli,
            snap = null,
            wasInterrupt = false,
            voiceInput = voiceInput,
            directPeerTarget = directPeerTarget,
            summons = effectiveSummons,
        )
        return null
    }

    // Both direct sends and asynchronous captures hold the session monitor here.
    private fun dispatchUserMessageInternal(
        trimmed: String,
        attachment: PendingAttachment?,
        maxSteps: Int,
        normalizedSender: String,
        shouldTriggerCli: Boolean,
        snap: ToolRegistry.InstantSnapshot?,
        wasInterrupt: Boolean,
        voiceInput: Boolean = false,
        directPeerTarget: Pair<jp.espresso3389.methings.device.PairedPeer, String>? = null,
        summons: List<SummonTarget> = emptyList(),
    ) {
        // Auto-title session from the first user prompt
        if (_activeSessionTitle.value == "New Chat" && _chatEntries.value.isEmpty()) {
            val rawTitle = trimmed.ifBlank { attachment?.name ?: "New Chat" }
            _activeSessionTitle.value = rawTitle.replace("\n", " ").take(32)
        }

        val llmText = buildString {
            if (wasInterrupt) {
                append("[ユーザー割り込み指示 — モーターと実行中スクリプトを即時停止しました]\n")
            }
            if (snap != null) {
                append("[発話瞬間のカメラ映像を自動撮影しました: ${snap.poseSummary}]\n")
                append("(この画像は attachment_get または saved_path=${snap.savedPath} で確認できます)\n")
            }
            if (trimmed.isNotEmpty()) append(trimmed)
            if (attachment?.textContent != null) {
                if (isNotEmpty()) append("\n\n")
                val ext = attachment.name.substringAfterLast('.', "").lowercase()
                append("Attached file `${attachment.name}`:\n")
                append("```$ext\n")
                append(attachment.textContent)
                if (!attachment.textContent.endsWith("\n")) append("\n")
                append("```")
            } else if (trimmed.isEmpty() && attachment?.imageBase64Jpeg != null) {
                append("Attached image: ${attachment.name}")
            }
        }

        val summonChipPrefix = if (summons.isNotEmpty()) {
            val arr = JSONArray()
            for (s in summons) {
                arr.put(
                    JSONObject()
                        .put("handle", s.handle)
                        .put("session_id", s.sessionId)
                        .put("session_title", s.sessionTitle)
                        .put("write_mode", s.writeMode)
                )
            }
            "[[SUMMON_CHIPS:${arr}]]\n"
        } else ""

        val displayText = buildString {
            if (summonChipPrefix.isNotEmpty()) append(summonChipPrefix)
            if (trimmed.isNotEmpty()) append(trimmed)
            if (attachment?.textContent != null) {
                if (isNotEmpty()) append("\n\n")
                val ext = attachment.name.substringAfterLast('.', "").lowercase()
                append("```$ext\n")
                append(attachment.textContent.take(4000))
                if (attachment.textContent.length > 4000) append("\n... (truncated preview)")
                if (!attachment.textContent.endsWith("\n")) append("\n")
                append("```")
            }
        }

        if (attachment?.imageBase64Jpeg != null) {
            toolRegistry.setReferenceImage(attachment.imageBase64Jpeg, attachment.name)
        } else if (attachment?.textContent != null) {
            toolRegistry.setLatestAttachmentText(attachment.textContent, attachment.name)
        }
        history.add(ConversationMessage.User(llmText, attachment?.imageBase64Jpeg))
        appendEntry(
            ChatEntry(
                role = ChatRole.USER,
                sender = normalizedSender,
                text = displayText,
                imageBase64Jpeg = attachment?.imageBase64Jpeg,
                attachmentName = attachment?.name,
                slamX = snap?.x,
                slamY = snap?.y,
                slamYawDeg = snap?.yawDeg,
                slamKeyframeId = snap?.keyframeId,
            )
        )
        persistActiveSession()
        notifyMentionWaiters()

        if (!shouldTriggerCli) return

        // Multi-target summon (@handle#session_id chips or @all broadcast)
        val mesh = toolRegistry.peerMeshController
        if (summons.isNotEmpty()) {
            val basePrompt = buildString {
                if (trimmed.isNotEmpty()) append(trimmed)
                if (attachment?.textContent != null) {
                    if (isNotEmpty()) append("\n\n")
                    append("Attached file `${attachment.name}`:\n```\n${attachment.textContent}\n```")
                }
            }.ifBlank { if (attachment?.imageBase64Jpeg != null) "添付した画像を確認してください。" else "この話題について意見を聞かせてください。" }
            val localHandle = mesh?.getLocalHandle().orEmpty()
            val runParallel = summons.size > 1 && summons.all { it.sessionId.isBlank() }
            activeJob = scope.launch {
                _isRunning.value = true
                val priorReplies = mutableListOf<Pair<String, String>>()
                try {
                    suspend fun invokeOne(target: SummonTarget, turnPrompt: String): Pair<String, String>? {
                        val cleanHandle = target.handle.trim().removePrefix("@")
                        val isLocalTarget = target.peerId.isBlank() &&
                            localHandle.isNotBlank() &&
                            cleanHandle.equals(localHandle, ignoreCase = true)
                        val resolvedPeer = if (!isLocalTarget && mesh != null) {
                            mesh.resolvePeer(target.peerId.ifBlank { cleanHandle }).getOrNull()
                        } else null
                        val dispHandle = resolvedPeer?.effectiveHandle ?: cleanHandle.ifEmpty { "peer" }
                        val dispTitle = target.sessionTitle.ifBlank {
                            if (target.sessionId.isNotBlank() && isLocalTarget) {
                                sessionStore.loadSession(target.sessionId)?.title.orEmpty()
                            } else ""
                        }
                        val badge = if (dispTitle.isNotBlank()) "@$dispHandle · $dispTitle"
                            else if (target.sessionId.isNotBlank()) "@$dispHandle#${target.sessionId}"
                            else "@$dispHandle"

                        val res: Result<JSONObject> = kotlinx.coroutines.withContext(Dispatchers.IO) {
                            if (isLocalTarget) {
                                runCatching {
                                    runIsolatedTurn(
                                        prompt = turnPrompt,
                                        sender = normalizedSender,
                                        targetSessionId = target.sessionId,
                                        writeMode = target.writeMode,
                                        attachment = attachment,
                                        timeoutMs = 120_000L,
                                    )
                                }
                            } else if (resolvedPeer != null && mesh != null) {
                                mesh.invokePeerChat(
                                    idOrName = resolvedPeer.id,
                                    prompt = turnPrompt,
                                    targetSessionId = target.sessionId,
                                    writeMode = target.writeMode,
                                    timeoutSec = 180,
                                    imageBase64 = attachment?.imageBase64Jpeg,
                                    imageName = attachment?.name,
                                )
                            } else {
                                Result.failure(IllegalArgumentException("Unknown target @$dispHandle"))
                            }
                        }

                        var pairOut: Pair<String, String>? = null
                        res.fold(
                            onSuccess = { obj ->
                                val finalTitle = obj.optString("session_title", "").trim().ifEmpty { dispTitle }
                                val finalBadge = if (finalTitle.isNotBlank()) "@$dispHandle · $finalTitle"
                                    else if (target.sessionId.isNotBlank()) "@$dispHandle#${target.sessionId}"
                                    else "@$dispHandle"
                                val reply = obj.optString("reply", "").trim()
                                val replyImg = obj.optString("reply_image_base64_jpeg", "").trim().takeIf { it.isNotEmpty() }
                                val textOut = reply.ifEmpty {
                                    if (replyImg != null) "📷 $finalBadge から画像を受信しました。"
                                    else "（$finalBadge からの応答テキストなし）"
                                }
                                pairOut = finalBadge to textOut
                                synchronized(this@AgentRunner) {
                                    history.add(ConversationMessage.Assistant("[$finalBadge] $textOut", emptyList()))
                                    appendEntry(
                                        ChatEntry(
                                            role = ChatRole.ASSISTANT,
                                            sender = finalBadge,
                                            text = textOut,
                                            imageBase64Jpeg = replyImg,
                                        )
                                    )
                                    persistActiveSession()
                                    notifyMentionWaiters()
                                }
                            },
                            onFailure = { ex ->
                                synchronized(this@AgentRunner) {
                                    appendEntry(
                                        ChatEntry(
                                            role = ChatRole.ERROR,
                                            title = "me.me $badge",
                                            text = ex.message ?: "呼び出しに失敗しました",
                                        )
                                    )
                                    persistActiveSession()
                                }
                            },
                        )
                        return pairOut
                    }

                    if (runParallel) {
                        val doneCount = java.util.concurrent.atomic.AtomicInteger(0)
                        _statusText.value = "me.me (0/${summons.size}): 並列一斉応答待ち..."
                        coroutineScope {
                            summons.map { target ->
                                async {
                                    invokeOne(target, basePrompt)
                                    val c = doneCount.incrementAndGet()
                                    if (c < summons.size) {
                                        _statusText.value = "me.me ($c/${summons.size}): 並列一斉応答待ち..."
                                    }
                                }
                            }.awaitAll()
                        }
                    } else {
                        for ((idx, target) in summons.withIndex()) {
                            val cleanHandle = target.handle.trim().removePrefix("@")
                            val badge = if (target.sessionTitle.isNotBlank()) "@$cleanHandle · ${target.sessionTitle}"
                                else if (target.sessionId.isNotBlank()) "@$cleanHandle#${target.sessionId}"
                                else "@$cleanHandle"
                            _statusText.value = "me.me (${idx + 1}/${summons.size}): $badge 応答待ち..."

                            val turnPrompt = if (priorReplies.isEmpty()) {
                                basePrompt
                            } else {
                                buildString {
                                    appendLine(basePrompt)
                                    appendLine()
                                    appendLine("[Earlier replies in this discussion]")
                                    for ((who, msg) in priorReplies) {
                                        appendLine("- $who: ${msg.take(1200)}")
                                    }
                                    appendLine()
                                    append("Please respond concisely from your own perspective, engaging with the earlier replies where relevant.")
                                }
                            }
                            invokeOne(target, turnPrompt)?.let { priorReplies.add(it) }
                        }
                    }
                } finally {
                    _isRunning.value = false
                    _statusText.value = "Idle"
                }
            }
            return
        }

        // Direct @<peer_handle> mention routing via non-polluting /peer/invoke (carries peer's Device Prompt + Memory)
        if (directPeerTarget != null && mesh != null) {
            val (peer, remainder) = directPeerTarget
            val peerPrompt = buildString {
                if (remainder.isNotEmpty()) append(remainder)
                if (attachment?.textContent != null) {
                    if (isNotEmpty()) append("\n\n")
                    append("Attached file `${attachment.name}`:\n```\n${attachment.textContent}\n```")
                }
            }.ifBlank { if (attachment?.imageBase64Jpeg != null) "添付した画像を確認してください。" else "現在の状況を教えてください。" }
            activeJob = scope.launch {
                _isRunning.value = true
                _statusText.value = "me.me: @${peer.effectiveHandle} (${peer.name}) 応答待ち..."
                try {
                    val res = kotlinx.coroutines.withContext(Dispatchers.IO) {
                        mesh.invokePeerChat(
                            idOrName = peer.id,
                            prompt = peerPrompt,
                            targetSessionId = "",
                            writeMode = "readonly",
                            timeoutSec = 180,
                            imageBase64 = attachment?.imageBase64Jpeg,
                            imageName = attachment?.name,
                        )
                    }
                    res.fold(
                        onSuccess = { obj ->
                            val reply = obj.optString("reply", "").trim()
                            val replyImg = obj.optString("reply_image_base64_jpeg", "").trim().takeIf { it.isNotEmpty() }
                            val textOut = reply.ifEmpty {
                                if (replyImg != null) "📷 @${peer.effectiveHandle} から画像を受信しました。"
                                else if (obj.optBoolean("completed", true)) "（@${peer.effectiveHandle} からの応答テキストなし）"
                                else "（@${peer.effectiveHandle} はまだ処理中です）"
                            }
                            synchronized(this@AgentRunner) {
                                history.add(ConversationMessage.Assistant("[@${peer.effectiveHandle}] $textOut", emptyList()))
                                appendEntry(
                                    ChatEntry(
                                        role = ChatRole.ASSISTANT,
                                        sender = "@${peer.effectiveHandle}",
                                        text = textOut,
                                        imageBase64Jpeg = replyImg,
                                    )
                                )
                                persistActiveSession()
                                notifyMentionWaiters()
                            }
                        },
                        onFailure = { ex ->
                            synchronized(this@AgentRunner) {
                                appendEntry(
                                    ChatEntry(
                                        role = ChatRole.ERROR,
                                        title = "me.me @${peer.effectiveHandle}",
                                        text = ex.message ?: "ペア端末への送信に失敗しました",
                                    )
                                )
                                persistActiveSession()
                            }
                        },
                    )
                } finally {
                    _isRunning.value = false
                    _statusText.value = "Idle"
                }
            }
            return
        }

        // Primary execution path: External CLI Harness (Antigravity / Claude Code / OpenAI Codex) via Termux + MCP
        val bootstrap = termuxBootstrap
        if (bootstrap != null) {
            val initialSt = bootstrap.status.value
            val chosenCli = requestedCli(trimmed, initialSt.selectedCli)
            if (!bootstrap.canAttemptOnDemandWake() && (!initialSt.linuxReady || chosenCli !in initialSt.authenticatedClis)) {
                appendEntry(
                    ChatEntry(
                        role = ChatRole.ERROR,
                        title = chosenCli.displayName,
                        text = "Agent unavailable. Sign in or choose another agent.",
                    )
                )
                persistActiveSession()
                return
            }
            _isRunning.value = true
            _statusText.value = if (initialSt.linuxReady) "${chosenCli.displayName} 実行中..." else "Linux 環境を起動中..."
            activeJob = scope.launch {
                var st = bootstrap.status.value
                if (bootstrap.canAttemptOnDemandWake() && (!st.linuxReady || !bootstrap.isLinuxBackendQuickHealthy())) {
                    _statusText.value = "Linux 環境を起動中..."
                    bootstrap.ensureLinuxBackendAwake("chat_turn")
                    st = bootstrap.status.value
                }
                if (!st.linuxReady || chosenCli !in st.authenticatedClis) {
                    _isRunning.value = false
                    _statusText.value = "Idle"
                    appendEntry(
                        ChatEntry(
                            role = ChatRole.ERROR,
                            title = chosenCli.displayName,
                            text = if (!st.linuxReady && !st.errorText.isNullOrBlank()) {
                                st.errorText
                            } else {
                                "Agent unavailable. Sign in or choose another agent."
                            },
                        )
                    )
                    persistActiveSession()
                    return@launch
                }
                if (chosenCli != st.selectedCli) {
                    bootstrap.selectActiveCli(chosenCli)
                }
                activeSessionCliId = chosenCli.id
                activeSessionModel = st.selectedModels[chosenCli] ?: ""
                val runId = UUID.randomUUID().toString().replace("-", "").take(12)
                val senderTag = when (chosenCli) {
                    CliHarness.ANTIGRAVITY -> "Antigravity"
                    CliHarness.CLAUDE -> "Claude"
                    CliHarness.CODEX -> "Codex"
                }
                claudePartial = false
                toolTimes.clear()
                activeRunId = runId
                activeRunCliId = chosenCli.id
                activeRunStartedAtMs = System.currentTimeMillis()
                activeStreamEntryId = null
                activeRunEmittedAssistant = false
                activeRunSenderLabel = senderTag
                _isRunning.value = true
                _statusText.value = "${chosenCli.displayName} 実行中..."
                persistActiveRunSnapshot()

                val existingCliSession = cliSessionIds[chosenCli.id]
                val meshCtx = toolRegistry.peerMeshController?.formatMeshPromptContext().orEmpty()
                val includeMeshCtx = meshCtx.isNotEmpty() && (existingCliSession.isNullOrBlank() || llmText.contains("@"))
                val taggedInput = if (includeMeshCtx) {
                    "$meshCtx\n[From: $normalizedSender]\n$llmText"
                } else {
                    "[From: $normalizedSender]\n$llmText"
                }
                val promptForCli = if (existingCliSession.isNullOrBlank()) {
                    val devPrompt = settingsStore.settings.value.formatDeviceSystemPromptForInjection()
                    val mem = memoryStore.formatForSystemPrompt().trim()
                    listOf(devPrompt, mem, taggedInput).filter { it.isNotBlank() }.joinToString("\n\n")
                } else {
                    taggedInput
                }
                val res = bootstrap.runCliChatTurn(
                    cli = chosenCli,
                    streamSpeech = voiceInput,
                    runId = runId,
                    prompt = promptForCli,
                    cliSessionId = existingCliSession,
                    attachmentName = attachment?.name,
                    attachmentBase64 = attachment?.imageBase64Jpeg,
                    attachmentText = attachment?.textContent,
                )
                if (res.isFailure) {
                    activeRunId = null
                    activeRunCliId = null
                    activeRunStartedAtMs = 0L
                    activeStreamEntryId = null
                    sessionStore.clearActiveRun()
                    _isRunning.value = false
                    _statusText.value = "Idle"
                    appendEntry(
                        ChatEntry(
                            role = ChatRole.ERROR,
                            title = "${chosenCli.displayName} 起動エラー",
                            text = res.exceptionOrNull()?.message ?: "Termux の実行に失敗しました",
                        )
                    )
                    persistActiveSession()
                }
            }
            return
        }

        activeJob = scope.launch {
            _isRunning.value = true
            _statusText.value = "Thinking..."
            try {
                var step = 0
                var autoNudges = 0
                while (step < maxSteps) {
                    step++
                    _statusText.value = "Thinking (step $step)..."
                    val baseSettings = settingsStore.settings.value

                    // Auto-compact when history grows large so long autonomous runs stay fast & never lose key context
                    if (history.size >= AUTO_COMPACT_THRESHOLD) {
                        _statusText.value = "Compacting context..."
                        runCatching { performCompaction(baseSettings, keepTail = COMPACT_KEEP_TAIL) }
                    }

                    val autonomousDirective = if (baseSettings.autonomousMode) {
                        """

                        [Autonomous Execution Policy]
                        - Execute multi-step tasks continuously from start to finish without stopping to ask the user for confirmation or intermediate check-ins.
                        - NEVER end your turn with a progress update or future-intent statement (e.g. "引き続き探します！", "接近させます！", "次に○○します", "Would you like me to continue?") without calling the next tool in the SAME turn.
                        - If the user's goal is NOT yet achieved, you MUST emit the next tool call(s) immediately instead of replying with text only.
                        - Once `serial_open` succeeds, KEEP the serial port open across steps. Do NOT call `serial_close` until the entire goal is completely finished.
                        - [Visual & OCR Grounding] Every `camera_capture` automatically runs on-device OCR on the full-resolution frame and returns `ocr_texts` (`text`, `cx`, `cy`, `w`, `zone`: left/center/right). When searching for a labeled target (e.g., a box with a specific number/text), NEVER guess or hallucinate that you found it unless it is verified in `ocr_texts` or clearly legible via `camera_crop`. Use `zone`/`cx` (target ~0.5) to steer left/right and `w` (bounding box width) to judge distance before declaring arrival.
                        - [Program-First Habit (`run_script` — QuickJS ES2023+)] Whenever a task involves repeated scanning, visual servoing, motor control loops, sensor monitoring, or multi-step conditional logic, DO NOT grind one slow LLM turn per step. Instead, write a concise async JavaScript control program and run it via `run_script`!
                          - `ask_ai(prompt, true)` is **async** (returns a Promise and automatically uses the fast vision model) and snapshots the latest photo immediately: **pipeline recognition while turning/moving** (`const p = ask_ai("...", true); tool("serial_write", ...); await sleep(400); const ans = await p;`) so you never waste time idling!
                          - For a 360-degree room scan, capture 6-8 frames quickly (`saved_path`), combine them with `tool("camera_stitch", { paths })` into one labeled `#1..#8` contact sheet, and inspect all directions in ONE `await ask_ai("Which tile #1..#8 shows the target or open path?", true)` call!
                          - [Real-Time Non-AI ARCore 6-DoF SLAM (`ar_slam_*`) + 2D Occupancy Map (`slam_*`)] For room exploration, start `ar_slam_start({reset_map: true})` (remember to call `ar_slam_stop()` in `finally`!). While active, ARCore runs continuous 20fps Visual-Inertial SLAM + Depth/PointCloud obstacle sensing + 50-100Hz IMU virtual bumper (`TYPE_LINEAR_ACCELERATION` + `TYPE_GYROSCOPE`), automatically updating the 2D `slam_*` map (rendered live on screen!) with true metric `(x, y, yaw)` and making `camera_capture` ~20x faster (~40ms)! Poll `ar_slam_state()` (<5ms) to check `tipped_over` (stop immediately!), `bump_detected` / `bump_side` (physical impact shock -> immediately reverse & dodge away from `bump_side`!), `speed_mps` (silent stall < 0.04 m/s while commanding forward -> reverse & turn!), and `clearance.center_m / left_m / right_m` (avoid obstacles BEFORE colliding!).
                          - [Sensorimotor Self-Calibration] NEVER blindly assume motor wiring or phone mounting orientation! At the start of a driving mission, pulse a forward candidate (~300ms) and check `forward_dot = (dx * sin(yaw) + dy * cos(yaw))` from `ar_slam_state()` to empirically determine which pattern is FWD vs REV, and pulse a turn candidate (~220ms) and check `delta_yaw` to determine RIGHT vs LEFT and measure `deg_per_ms` on the current floor. Scale forward drive duration proportionally to `clearance.center_m` and prefer gentle PWM soft-start ramps (`duty_u16` 38000->65535 over ~60ms). Use `slam_next_frontier()` to pick unexplored directions, `slam_map()` to show the 2D room map, and `ask_ai(prompt, true, true)` to compare `[TARGET REFERENCE]` vs `[LIVE CAMERA]` side-by-side!
                        - Only pause to ask the user for truly irreversible or external-impact actions (purchases, deleting important data, messaging other people) or when required info cannot be observed on the device.
                        """.trimIndent()
                    } else ""

                    val devExtra = baseSettings.formatDeviceSystemPromptForInjection()
                    val effectiveSettings = baseSettings.copy(
                        systemPrompt = baseSettings.systemPrompt +
                            (if (devExtra.isNotEmpty()) "\n\n$devExtra" else "") +
                            autonomousDirective +
                            memoryStore.formatForSystemPrompt()
                    )
                    val requestMessages = buildLlmWindow(history.toList(), maxMessages = 180, maxImages = 2)
                    val resp = llmClient.complete(effectiveSettings, requestMessages, toolRegistry.specs)

                    history.add(ConversationMessage.Assistant(resp.text, resp.toolCalls))
                    if (resp.text.isNotBlank()) {
                        appendEntry(ChatEntry(role = ChatRole.ASSISTANT, text = resp.text))
                    }
                    persistActiveSession()

                    if (resp.toolCalls.isEmpty()) {
                        if (baseSettings.autonomousMode && autoNudges < 10 && looksLikePrematureCheckIn(resp.text)) {
                            autoNudges++
                            _statusText.value = "Continuing autonomously ($autoNudges)..."
                            history.add(
                                ConversationMessage.User(
                                    "[Auto-Continue] Do not stop with a status update or ask for confirmation. Keep the serial port open if needed and immediately call the next tool(s) to continue working toward the goal."
                                )
                            )
                            continue
                        }
                        break
                    }

                    val results = mutableListOf<ToolResult>()
                    for (tc in resp.toolCalls) {
                        _statusText.value = "Running ${tc.name}..."
                        appendEntry(
                            ChatEntry(
                                role = ChatRole.TOOL,
                                title = "→ ${tc.name}",
                                text = tc.arguments.toString(),
                            )
                        )
                        val result = toolRegistry.execute(tc)
                        results.add(result)
                        appendEntry(
                            ChatEntry(
                                role = if (result.isError) ChatRole.ERROR else ChatRole.TOOL,
                                title = "← ${tc.name}${if (result.imageBase64Jpeg != null) " [+image]" else ""}",
                                text = result.text.take(1200),
                                durationMs = result.durationMs,
                                imageBase64Jpeg = result.imageBase64Jpeg,
                            )
                        )
                    }
                    history.add(ConversationMessage.ToolResults(results))
                    persistActiveSession()
                }
                if (step >= maxSteps) {
                    appendEntry(ChatEntry(role = ChatRole.ERROR, text = "Stopped after reaching max steps ($maxSteps)."))
                    persistActiveSession()
                }
            } catch (e: CancellationException) {
                appendEntry(ChatEntry(role = ChatRole.ERROR, text = "Cancelled."))
                persistActiveSession()
                throw e
            } catch (e: Exception) {
                appendEntry(ChatEntry(role = ChatRole.ERROR, text = e.message ?: e.javaClass.simpleName))
                persistActiveSession()
            } finally {
                _isRunning.value = false
                _statusText.value = "Idle"
            }
        }
    }

    @Synchronized
    fun cancel(stopSlam: Boolean = true, silent: Boolean = false) {
        pendingTurn = null
        voiceStream?.close(IllegalStateException("stopped"))
        voiceStream = null
        toolRegistry.voice.emergencyStop()
        toolTimes.clear()
        val hadCliRun = activeRunId != null
        activeRunId = null
        activeRunCliId = null
        activeRunStartedAtMs = 0L
        activeStreamEntryId = null
        sessionStore.clearActiveRun()
        if (hadCliRun) {
            termuxBootstrap?.cancelCliChatTurn()
            scope.launch { toolRegistry.emergencyStopHardware(stopSlam = stopSlam) }
            _isRunning.value = false
            _statusText.value = "Idle"
            if (!silent) {
                appendEntry(ChatEntry(role = ChatRole.ERROR, text = "停止しました（スクリプト・SLAM・モーター緊急停止）。"))
            }
            persistActiveSession()
        } else if (!silent) {
            // Even if no CLI turn is active, allow Stop to halt any lingering script/SLAM/motors
            scope.launch { toolRegistry.emergencyStopHardware(stopSlam = stopSlam) }
        }
        activeJob?.cancel()
        activeJob = null
    }

    /**
     * Receives real-time JSONL stream events from Termux (Antigravity / Claude Code / Codex)
     * via POST /termux/chat_event and updates the chat timeline live.
     */
    private fun formatSessionContextForInvocation(targetSessionId: String): Pair<String, String> {
        if (targetSessionId.isBlank()) return "" to ""
        val (title, entries) = synchronized(this) {
            if (targetSessionId == _activeSessionId.value) {
                _activeSessionTitle.value to _chatEntries.value
            } else {
                val loaded = sessionStore.loadSession(targetSessionId)
                (loaded?.title ?: "") to (loaded?.entries ?: emptyList())
            }
        }
        val dialog = entries.filter { it.role == ChatRole.USER || it.role == ChatRole.ASSISTANT }.takeLast(24)
        if (dialog.isEmpty()) return title to ""
        val sb = StringBuilder()
        sb.appendLine("[Referenced Chat Context: \"${title.ifBlank { targetSessionId }}\" (session_id=$targetSessionId)]")
        sb.appendLine("You are responding from the perspective and accumulated context of this chat session.")
        var budget = 11_000
        for (e in dialog) {
            val cleanTxt = e.text.replace(Regex("""^\[\[SUMMON_CHIPS:[^\n]*\]\]\n?"""), "").trim().take(800)
            if (cleanTxt.isEmpty()) continue
            val who = e.sender?.takeIf { it.isNotBlank() } ?: e.role.name
            val line = "- $who: $cleanTxt\n"
            if (budget - line.length < 0) break
            sb.append(line)
            budget -= line.length
        }
        return title to sb.toString().trim()
    }

    private fun appendToTargetSession(targetSessionId: String, sender: String, prompt: String, reply: String, replySender: String) {
        if (targetSessionId.isBlank()) return
        synchronized(this) {
            val uEntry = ChatEntry(role = ChatRole.USER, sender = sender, text = prompt)
            val aEntry = ChatEntry(role = ChatRole.ASSISTANT, sender = replySender, text = reply)
            if (targetSessionId == _activeSessionId.value) {
                history.add(ConversationMessage.User(prompt, null))
                history.add(ConversationMessage.Assistant(reply, emptyList()))
                appendEntry(uEntry)
                appendEntry(aEntry)
                persistActiveSession()
                notifyMentionWaiters()
            } else {
                val existing = sessionStore.loadSession(targetSessionId) ?: return
                val updated = existing.copy(
                    updatedAtMs = System.currentTimeMillis(),
                    entries = existing.entries + uEntry + aEntry,
                )
                sessionStore.saveSession(updated)
                refreshSessionList()
            }
        }
    }

    /**
     * Runs an isolated, non-polluting single turn (used for normal @peer mentions and extended
     * @handle#session_id summons). Always injects the Device System Prompt + Long-Term Memory,
     * optionally loads referenced session context, and only writes back when writeMode == "append".
     */
    suspend fun runIsolatedTurn(
        prompt: String,
        sender: String = "@peer",
        targetSessionId: String = "",
        writeMode: String = "readonly",
        attachment: PendingAttachment? = null,
        timeoutMs: Long = 110_000L,
    ): JSONObject {
        val cleanPrompt = prompt.trim()
        val normWrite = if (writeMode.equals("append", ignoreCase = true)) "append" else "readonly"
        val (sessionTitle, sessionCtx) = formatSessionContextForInvocation(targetSessionId)
        val devPrompt = settingsStore.settings.value.formatDeviceSystemPromptForInjection()
        val mem = memoryStore.formatForSystemPrompt().trim()
        val meshCtx = toolRegistry.peerMeshController?.formatMeshPromptContext().orEmpty()
        val fullPrompt = listOf(
            devPrompt,
            mem,
            meshCtx,
            sessionCtx,
            "[From: $sender]\n$cleanPrompt",
        ).filter { it.isNotBlank() }.joinToString("\n\n")

        val bootstrap = termuxBootstrap
        var st = bootstrap?.status?.value
        if (bootstrap != null && st != null && bootstrap.canAttemptOnDemandWake() &&
            (!st.linuxReady || !withContext(Dispatchers.IO) { bootstrap.isLinuxBackendQuickHealthy() })
        ) {
            withContext(Dispatchers.IO) { bootstrap.ensureLinuxBackendAwake("peer_chat_turn") }
            st = bootstrap.status.value
        }
        if (bootstrap != null && st != null && st.linuxReady && st.selectedCli in st.authenticatedClis) {
            val chosenCli = st.selectedCli
            val runId = "iso_" + UUID.randomUUID().toString().replace("-", "").take(12)
            val iso = IsolatedCliRun(runId = runId)
            isolatedRuns[runId] = iso
            try {
                val startRes = bootstrap.runCliChatTurn(
                    cli = chosenCli,
                    streamSpeech = false,
                    runId = runId,
                    prompt = fullPrompt,
                    cliSessionId = null,
                    attachmentName = attachment?.name,
                    attachmentBase64 = attachment?.imageBase64Jpeg,
                    attachmentText = attachment?.textContent,
                )
                if (startRes.isFailure) {
                    return JSONObject()
                        .put("ok", false)
                        .put("error", startRes.exceptionOrNull()?.message ?: "CLI launch failed")
                }
                val donePair = withTimeoutOrNull(timeoutMs) { iso.done.await() }
                val replyText = synchronized(iso) {
                    val joined = iso.textParts.joinToString("\n\n").trim()
                    when {
                        joined.isNotEmpty() -> joined
                        iso.streamBuf.isNotEmpty() -> iso.streamBuf.toString().trim()
                        else -> iso.finalFallback.trim()
                    }
                }
                if (donePair == null && replyText.isEmpty()) {
                    return JSONObject().put("ok", false).put("error", "Timed out waiting for agent reply")
                }
                if (donePair != null && donePair.first != 0 && replyText.isEmpty()) {
                    return JSONObject()
                        .put("ok", false)
                        .put("error", iso.errorText.ifBlank { donePair.second }.ifBlank { "CLI exited with rc=${donePair.first}" })
                }
                if (normWrite == "append" && targetSessionId.isNotBlank() && replyText.isNotEmpty()) {
                    val senderTag = when (chosenCli) {
                        CliHarness.ANTIGRAVITY -> "Antigravity"
                        CliHarness.CLAUDE -> "Claude"
                        CliHarness.CODEX -> "Codex"
                    }
                    appendToTargetSession(targetSessionId, sender, cleanPrompt, replyText, senderTag)
                }
                val replyImg = if (!iso.sentFileToPeer) iso.capturedImageB64 else null
                return JSONObject()
                    .put("ok", true)
                    .put("completed", donePair != null)
                    .put("reply", replyText)
                    .put("session_id", targetSessionId)
                    .put("session_title", sessionTitle)
                    .put("write_mode", normWrite)
                    .apply {
                        if (!replyImg.isNullOrBlank()) put("reply_image_base64_jpeg", replyImg)
                    }
            } finally {
                isolatedRuns.remove(runId)
            }
        }

        // Fallback: built-in LLM client if configured
        val baseSettings = settingsStore.settings.value
        if (baseSettings.apiKey.isBlank()) {
            return JSONObject().put("ok", false).put("error", "agent_unavailable")
        }
        val sys = listOf(baseSettings.systemPrompt, devPrompt, mem, sessionCtx).filter { it.isNotBlank() }.joinToString("\n\n")
        val replyRes = runCatching {
            val r = llmClient.complete(
                settings = baseSettings.copy(systemPrompt = sys),
                messages = listOf(ConversationMessage.User("[From: $sender]\n$cleanPrompt", attachment?.imageBase64Jpeg)),
                tools = emptyList(),
            )
            r.text.trim()
        }
        return replyRes.fold(
            onSuccess = { replyText ->
                if (normWrite == "append" && targetSessionId.isNotBlank() && replyText.isNotEmpty()) {
                    appendToTargetSession(targetSessionId, sender, cleanPrompt, replyText, "Assistant")
                }
                JSONObject()
                    .put("ok", true)
                    .put("completed", true)
                    .put("reply", replyText)
                    .put("session_id", targetSessionId)
                    .put("session_title", sessionTitle)
                    .put("write_mode", normWrite)
            },
            onFailure = { ex ->
                JSONObject().put("ok", false).put("error", ex.message ?: "LLM request failed")
            },
        )
    }

    private fun pruneOldInvokeJobs() {
        val cutoff = System.currentTimeMillis() - 10L * 60_000L
        val it = invokeJobs.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (e.value.done.isCompleted && e.value.createdAtMs < cutoff) {
                it.remove()
            }
        }
    }

    suspend fun startAndAwaitIsolatedTurn(
        prompt: String,
        sender: String = "@peer",
        targetSessionId: String = "",
        writeMode: String = "readonly",
        attachment: PendingAttachment? = null,
        totalTimeoutMs: Long = 180_000L,
        initialWaitMs: Long = 35_000L,
    ): JSONObject {
        pruneOldInvokeJobs()
        val jobId = "inv_" + UUID.randomUUID().toString().replace("-", "").take(12)
        val job = AsyncInvokeJob(jobId)
        invokeJobs[jobId] = job
        scope.launch(Dispatchers.IO) {
            val res = runCatching {
                runIsolatedTurn(
                    prompt = prompt,
                    sender = sender,
                    targetSessionId = targetSessionId,
                    writeMode = writeMode,
                    attachment = attachment,
                    timeoutMs = totalTimeoutMs.coerceIn(5_000L, 240_000L),
                )
            }.getOrElse { ex ->
                JSONObject().put("ok", false).put("error", ex.message ?: "invoke_failed")
            }
            if (!res.has("completed")) res.put("completed", true)
            res.put("job_id", jobId)
            job.done.complete(res)
        }
        val waitSlice = initialWaitMs.coerceIn(1_000L, 45_000L)
        val finished = withTimeoutOrNull(waitSlice) { job.done.await() }
        return finished ?: JSONObject()
            .put("ok", true)
            .put("completed", false)
            .put("pending", true)
            .put("job_id", jobId)
    }

    suspend fun awaitInvokeJob(jobId: String, waitMs: Long = 30_000L): JSONObject? {
        val job = invokeJobs[jobId.trim()] ?: return null
        val waitSlice = waitMs.coerceIn(1_000L, 45_000L)
        val finished = withTimeoutOrNull(waitSlice) { job.done.await() }
        return finished ?: JSONObject()
            .put("ok", true)
            .put("completed", false)
            .put("pending", true)
            .put("job_id", job.id)
    }

    private fun handleIsolatedCliEvent(iso: IsolatedCliRun, json: JSONObject) {
        synchronized(iso) {
            if (json.optBoolean("_methings_done", false)) {
                val rc = json.optInt("rc", 0)
                val errTail = json.optString("stderr_tail", "").trim()
                if (errTail.isNotEmpty()) iso.errorText = errTail
                iso.done.complete(rc to errTail)
                return
            }
            val agyEvent = json.opt("event") as? String ?: ""
            if (agyEvent.isNotEmpty()) {
                when (agyEvent) {
                    "step_update" -> {
                        val su = json.optJSONObject("step_update") ?: return
                        if (su.optString("step_type", "") == "agent_response") {
                            val delta = su.optString("text_delta", "")
                            if (delta.isNotEmpty()) iso.streamBuf.append(delta)
                        }
                    }
                    "result" -> {
                        val finalResp = json.optJSONObject("result")?.optString("response", "").orEmpty().trim()
                        if (finalResp.isNotEmpty()) iso.finalFallback = finalResp
                    }
                }
                return
            }
            when (json.optString("type", "")) {
                "assistant" -> {
                    val arr = json.optJSONObject("message")?.optJSONArray("content") ?: return
                    for (i in 0 until arr.length()) {
                        val b = arr.optJSONObject(i) ?: continue
                        if (b.optString("type", "") == "text") {
                            val txt = b.optString("text", "").trim()
                            if (txt.isNotEmpty()) iso.textParts.add(txt)
                        }
                    }
                }
                "item.completed" -> {
                    val item = json.optJSONObject("item") ?: return
                    if (item.optString("type", "") == "agent_message") {
                        val txt = item.optString("text", "").trim()
                        if (txt.isNotEmpty()) iso.textParts.add(txt)
                    }
                }
                "result" -> {
                    val isErr = json.optBoolean("is_error", false)
                    val resText = json.optString("result", "").trim()
                    if (isErr && resText.isNotEmpty()) iso.errorText = resText
                    else if (resText.isNotEmpty()) iso.finalFallback = resText
                }
            }
        }
    }

    fun onCliStreamEvent(runId: String, cliId: String, json: JSONObject) {
        val iso = isolatedRuns[runId]
        if (iso != null) {
            handleIsolatedCliEvent(iso, json)
            return
        }
        synchronized(this) {
            if (activeRunId == null || runId != activeRunId) return
            val cliName = CliHarness.entries.firstOrNull { it.id == cliId }?.displayName ?: cliId

            // Final process completion sentinel
            if (json.optBoolean("_methings_done", false)) {
                val rc = json.optInt("rc", 0)
                val errTail = json.optString("stderr_tail", "").trim()
                if (rc != 0 && !activeRunEmittedAssistant) {
                    appendEntry(
                        ChatEntry(
                            role = ChatRole.ERROR,
                            title = "$cliName エラー (rc=$rc)",
                            text = errTail.ifEmpty { "CLI がエラー終了しました (exit code $rc)" },
                        )
                    )
                }
                toolTimes.clear()
                voiceStream?.close(if (rc == 0) null else IllegalStateException("agent_error"))
                voiceStream = null
                activeRunId = null
                activeRunCliId = null
                activeRunStartedAtMs = 0L
                activeStreamEntryId = null
                sessionStore.clearActiveRun()
                _isRunning.value = false
                _statusText.value = "Idle"
                persistActiveSession()
                notifyMentionWaiters()
                return
            }

            // 1. Antigravity CLI (agy --output-format stream-json)
            val agyEvent = json.opt("event") as? String ?: ""
            if (agyEvent.isNotEmpty()) {
                val convId = json.optString("conversation_id", "").trim()
                    .ifEmpty { json.optJSONObject("result")?.optString("conversation_id", "").orEmpty().trim() }
                    .ifEmpty { json.optJSONObject("step_update")?.optString("conversation_id", "").orEmpty().trim() }
                if (convId.isNotEmpty()) cliSessionIds[cliId] = convId

                when (agyEvent) {
                    "init" -> _statusText.value = "$cliName 思考中..."
                    "step_update" -> {
                        val su = json.optJSONObject("step_update") ?: return
                        val stepType = su.optString("step_type", "")
                        val delta = su.optString("text_delta", "")
                        if (stepType == "agent_response" && delta.isNotEmpty()) {
                            appendStreamingAssistantDelta(delta)
                        } else if (stepType.isNotEmpty() && stepType != "user_input" && stepType != "agent_response") {
                            val toolName = su.optString("tool_name", "").ifEmpty { stepType }
                            _statusText.value = "$cliName: $toolName"
                            // Skip noisy internal/generic MCP wrapper steps (real MCP tool cards arrive via onMcpToolExecuted)
                            val skipGeneric = toolName == "system_message" || toolName == "call_mcp_tool"
                            val stepId = su.optString("step_id").ifEmpty { su.optString("step_index") }
                            val state = su.optString("state")
                            if (state in listOf("STARTED", "RUNNING", "IN_PROGRESS") && !skipGeneric) {
                                toolTimes.start(stepId)
                            }
                            if (state == "DONE" && !skipGeneric) {
                                activeStreamEntryId = null
                                val summary = su.optString("summary", "")
                                    .ifEmpty { su.optString("output", "") }
                                    .take(280)
                                appendEntry(
                                    ChatEntry(
                                        role = ChatRole.TOOL,
                                        title = "🔧 $toolName",
                                        text = summary.ifEmpty { "完了" },
                                        durationMs = toolTimes.finish(stepId, su)?.elapsedMs,
                                    )
                                )
                            }
                        }
                    }
                    "result" -> {
                        val resObj = json.optJSONObject("result")
                        val finalResp = resObj?.optString("response", "").orEmpty().trim()
                        if (!activeRunEmittedAssistant && finalResp.isNotEmpty()) {
                            appendEntry(ChatEntry(role = ChatRole.ASSISTANT, sender = activeRunSenderLabel, text = finalResp))
                            activeRunEmittedAssistant = true
                        }
                        persistActiveSession()
                    }
                }
                return
            }

            // 2. Claude Code (--output-format stream-json --verbose) & OpenAI Codex (exec --json)
            val type = json.optString("type", "")
            when (type) {
                "system" -> {
                    val sid = json.optString("session_id", "").trim()
                    if (sid.isNotEmpty()) cliSessionIds[cliId] = sid
                    _statusText.value = "$cliName 思考中..."
                }
                "thread.started" -> {
                    val tid = json.optString("thread_id", "").trim()
                    if (tid.isNotEmpty()) cliSessionIds[cliId] = tid
                    _statusText.value = "$cliName 思考中..."
                }
                "stream_event" -> {
                    val event = json.optJSONObject("event") ?: return
                    val delta = event.optJSONObject("delta") ?: return
                    if (delta.optString("type") == "text_delta") {
                        claudePartial = true
                        voiceDelta(delta.optString("text"))
                    }
                }
                "user" -> {
                    val content = json.optJSONObject("message")?.optJSONArray("content") ?: return
                    val completed = mutableMapOf<Long, Long>()
                    for (i in 0 until content.length()) {
                        val block = content.optJSONObject(i) ?: continue
                        if (block.optString("type") != "tool_result") continue
                        val timing = toolTimes.finish(block.optString("tool_use_id"), block) ?: continue
                        timing.entryId?.let { completed[it] = timing.elapsedMs }
                    }
                    if (completed.isNotEmpty()) {
                        _chatEntries.value = _chatEntries.value.map { entry ->
                            completed[entry.id]?.let { entry.copy(durationMs = it) } ?: entry
                        }
                        persistActiveSession()
                    }
                }
                "assistant" -> {
                    val contentArr = json.optJSONObject("message")?.optJSONArray("content") ?: return
                    for (i in 0 until contentArr.length()) {
                        val block = contentArr.optJSONObject(i) ?: continue
                        when (block.optString("type", "")) {
                            "text" -> {
                                val txt = block.optString("text", "").trim()
                                if (txt.isNotEmpty()) {
                                    activeStreamEntryId = null
                                    appendEntry(ChatEntry(role = ChatRole.ASSISTANT, sender = activeRunSenderLabel, text = txt))
                                    activeRunEmittedAssistant = true
                                }
                            }
                            "tool_use" -> {
                                val tName = block.optString("name", "tool")
                                val tInput = block.opt("input")?.toString().orEmpty().take(260)
                                _statusText.value = "$cliName: $tName"
                                activeStreamEntryId = null
                                val entry = ChatEntry(
                                    role = ChatRole.TOOL,
                                    title = "🔧 $tName",
                                    text = tInput.ifEmpty { "{}" },
                                )
                                toolTimes.start(block.optString("id"), entry.id)
                                appendEntry(entry)
                            }
                        }
                    }
                    persistActiveSession()
                }
                "item.started" -> {
                    val item = json.optJSONObject("item") ?: return
                    val itemType = item.optString("type", "")
                    if (itemType == "mcp_tool_call" || itemType == "command_execution") {
                        toolTimes.start(item.optString("id"))
                        val label = item.optString("tool", "")
                            .ifEmpty { item.optString("name", "") }
                            .ifEmpty { item.optString("command", "").take(48) }
                            .ifEmpty { itemType }
                        _statusText.value = "$cliName: $label"
                    }
                }
                "item.completed" -> {
                    val item = json.optJSONObject("item") ?: return
                    when (item.optString("type", "")) {
                        "agent_message" -> {
                            val txt = item.optString("text", "").trim()
                            if (txt.isNotEmpty()) {
                                activeStreamEntryId = null
                                appendEntry(ChatEntry(role = ChatRole.ASSISTANT, sender = activeRunSenderLabel, text = txt))
                                activeRunEmittedAssistant = true
                                persistActiveSession()
                            }
                        }
                        "mcp_tool_call", "command_execution" -> {
                            val label = item.optString("tool", "")
                                .ifEmpty { item.optString("name", "") }
                                .ifEmpty { item.optString("command", "").take(60) }
                                .ifEmpty { "tool" }
                            val detail = item.optString("aggregated_output", "")
                                .ifEmpty { item.opt("result")?.toString().orEmpty() }
                                .ifEmpty { item.opt("arguments")?.toString().orEmpty() }
                                .take(280)
                            activeStreamEntryId = null
                            appendEntry(
                                ChatEntry(
                                    role = ChatRole.TOOL,
                                    title = "🔧 $label",
                                    text = detail.ifEmpty { "完了" },
                                    durationMs = toolTimes.finish(item.optString("id"), item)?.elapsedMs,
                                )
                            )
                            persistActiveSession()
                        }
                    }
                }
                "result" -> {
                    val isErr = json.optBoolean("is_error", false)
                    val resText = json.optString("result", "").trim()
                    if (isErr && resText.isNotEmpty()) {
                        appendEntry(ChatEntry(role = ChatRole.ERROR, title = "$cliName エラー", text = resText))
                    } else if (!activeRunEmittedAssistant && resText.isNotEmpty()) {
                        appendEntry(ChatEntry(role = ChatRole.ASSISTANT, sender = activeRunSenderLabel, text = resText))
                        activeRunEmittedAssistant = true
                    }
                    persistActiveSession()
                }
                "error" -> {
                    val msg = json.optString("message", "").ifEmpty { json.toString().take(240) }
                    appendEntry(ChatEntry(role = ChatRole.ERROR, title = "$cliName エラー", text = msg))
                    persistActiveSession()
                }
            }
        }
    }

    /**
     * Called by DebugBridgeServer whenever an external CLI invokes a real Android hardware tool via POST /mcp,
     * surfacing live photos (camera_capture / camera_stitch / slam_map) and tool results directly in Chat UI.
     */
    fun onMcpToolExecuted(toolName: String, res: ToolResult) {
        if (isolatedRuns.isNotEmpty()) {
            for (iso in isolatedRuns.values) {
                if (res.imageBase64Jpeg != null) iso.capturedImageB64 = res.imageBase64Jpeg
                if (toolName == "peer_file_send" && !res.isError) iso.sentFileToPeer = true
            }
        }
        synchronized(this) {
            if (activeRunId == null) return
            activeStreamEntryId = null
            _statusText.value = "MCP: $toolName"
            val preview = res.text.trim().take(360)
            var slamX: Double? = null
            var slamY: Double? = null
            var slamYaw: Double? = null
            var slamKfId: String? = null
            if (res.imageBase64Jpeg != null && res.text.trimStart().startsWith("{")) {
                runCatching {
                    val obj = JSONObject(res.text)
                    val arPose = obj.optJSONObject("ar_pose")
                    if (arPose != null && arPose.has("x") && arPose.has("y")) {
                        slamX = kotlin.math.round(arPose.getDouble("x") * 100.0) / 100.0
                        slamY = kotlin.math.round(arPose.getDouble("y") * 100.0) / 100.0
                        if (arPose.has("yaw_deg")) {
                            slamYaw = kotlin.math.round(arPose.getDouble("yaw_deg") * 10.0) / 10.0
                        }
                    }
                    if (slamYaw == null && obj.has("yaw_deg")) {
                        slamYaw = kotlin.math.round(obj.getDouble("yaw_deg") * 10.0) / 10.0
                    }
                    slamKfId = obj.optString("photo_keyframe_id", "").takeIf { it.isNotBlank() }
                }
            }
            if (res.imageBase64Jpeg != null && slamX == null) {
                val latestKf = toolRegistry.slamEngine.getLatestPhotoKeyframe()
                if (latestKf != null && (System.currentTimeMillis() - latestKf.timestampMs) <= 15_000L) {
                    slamX = kotlin.math.round(latestKf.x * 100.0) / 100.0
                    slamY = kotlin.math.round(latestKf.y * 100.0) / 100.0
                    slamYaw = kotlin.math.round(latestKf.yawDeg * 10.0) / 10.0
                    slamKfId = latestKf.id
                }
            }
            appendEntry(
                ChatEntry(
                    role = ChatRole.TOOL,
                    title = if (res.isError) "⚠ $toolName" else "⚡ $toolName",
                    text = preview.ifEmpty { "OK" },
                    durationMs = res.durationMs,
                    imageBase64Jpeg = res.imageBase64Jpeg,
                    slamX = slamX,
                    slamY = slamY,
                    slamYawDeg = slamYaw,
                    slamKeyframeId = slamKfId,
                )
            )
            persistActiveSession()
        }
    }

    /**
     * Unconditionally displays a file/photo received from a paired me.me peer via `peer_file_send`
     * on the active chat timeline so multi-device captures appear immediately on screen.
     */
    fun appendPeerReceivedFile(
        senderTag: String,
        file: java.io.File,
        filename: String,
        mime: String,
        urlPath: String,
        kind: String,
    ) {
        val cleanSender = senderTag.trim().ifEmpty { "@peer" }
        val imgB64: String? = if (kind == "image" && file.exists() && file.length() > 0L) {
            runCatching {
                val isJpeg = mime.equals("image/jpeg", ignoreCase = true) ||
                    filename.endsWith(".jpg", ignoreCase = true) ||
                    filename.endsWith(".jpeg", ignoreCase = true)
                if (isJpeg && file.length() <= 1_500_000L) {
                    android.util.Base64.encodeToString(file.readBytes(), android.util.Base64.NO_WRAP)
                } else {
                    val opts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    android.graphics.BitmapFactory.decodeFile(file.absolutePath, opts)
                    var sample = 1
                    val maxDim = maxOf(opts.outWidth, opts.outHeight)
                    while (maxDim / sample > 1600) sample *= 2
                    val decOpts = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
                    val bmp = android.graphics.BitmapFactory.decodeFile(file.absolutePath, decOpts)
                    if (bmp != null) {
                        val baos = java.io.ByteArrayOutputStream()
                        bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 88, baos)
                        bmp.recycle()
                        android.util.Base64.encodeToString(baos.toByteArray(), android.util.Base64.NO_WRAP)
                    } else null
                }
            }.getOrNull()
        } else null

        synchronized(this) {
            if (imgB64 != null) {
                history.add(
                    ConversationMessage.Assistant(
                        "[$cleanSender sent photo `$filename` (url=$urlPath, path=${file.absolutePath})]",
                        emptyList(),
                    )
                )
                appendEntry(
                    ChatEntry(
                        role = ChatRole.ASSISTANT,
                        sender = cleanSender,
                        text = "",
                        imageBase64Jpeg = imgB64,
                        attachmentName = filename,
                    )
                )
            } else {
                val meta = JSONObject()
                    .put("url", urlPath)
                    .put("filename", filename)
                    .put("mime_type", mime)
                    .put("size_bytes", file.length())
                    .put("kind", kind)
                    .put("local_path", file.absolutePath)
                history.add(
                    ConversationMessage.Assistant(
                        "[$cleanSender sent file `$filename` ($mime, url=$urlPath, path=${file.absolutePath})]",
                        emptyList(),
                    )
                )
                appendEntry(
                    ChatEntry(
                        role = ChatRole.ASSISTANT,
                        sender = cleanSender,
                        text = "[[MEDIA_ATTACHMENT:$meta]]",
                        attachmentName = filename,
                    )
                )
            }
            persistActiveSession()
            notifyMentionWaiters()
        }
    }

    /**
     * Delivers a GitHub issue update notification card to the originating chat session.
     * - For untrusted external commenters (`autoReacted == false`), stays strictly READ-ONLY
     *   (never auto-invokes the AI agent; requires an explicit human click).
     * - For trusted user/owner comments or state changes (`autoReacted == true`), automatically
     *   wakes the originating session's AI agent so it reads, understands, and responds!
     */
    fun appendGitHubNotificationCard(ev: GitHubNotificationPayload) {
        val entry = ChatEntry(
            role = ChatRole.TOOL,
            title = "GitHub ${ev.repo}#${ev.number}",
            text = "[[GITHUB_NOTIFY:${ev.toJson()}]]",
        )
        var targetIsActive = false
        var targetExists = false
        val targetId = ev.sessionId.trim()
        synchronized(this) {
            if (targetId.isBlank() || targetId == _activeSessionId.value) {
                targetIsActive = true
                targetExists = true
                appendEntry(entry)
                persistActiveSession()
            } else {
                val existing = sessionStore.loadSession(targetId)
                if (existing != null) {
                    targetExists = true
                    val updated = existing.copy(
                        entries = existing.entries + entry,
                        updatedAtMs = System.currentTimeMillis(),
                    )
                    sessionStore.saveSession(updated)
                    refreshSessionList()
                } else {
                    targetIsActive = true
                    targetExists = true
                    appendEntry(entry)
                    persistActiveSession()
                }
            }
        }

        if (!ev.autoReacted || !targetExists) return

        val summaryLine = when {
            ev.newCommentCount > 0 && ev.stateChanged ->
                "@${ev.latestAuthor} (${ev.latestAuthorTrust}) から新規コメント (+${ev.newCommentCount}件) および Issue 状態変更 (${ev.state.uppercase()})"
            ev.newCommentCount > 0 ->
                "@${ev.latestAuthor} (${ev.latestAuthorTrust}) から新規コメント (+${ev.newCommentCount}件)"
            else ->
                "Issue の状態が ${ev.state.uppercase()} に変更されました"
        }
        val bodySection = ev.latestBodyFull.ifBlank { ev.latestBodyExcerpt }.trim()
        val reactPrompt = buildString {
            appendLine("[GitHub Issue 更新通知] ${ev.repo}#${ev.number} (${ev.title})")
            appendLine("URL: ${ev.latestCommentUrl}")
            appendLine("更新内容: $summaryLine")
            if (bodySection.isNotEmpty()) {
                appendLine()
                appendLine("コメント本文:")
                appendLine(bodySection)
            }
            appendLine()
            appendLine("[安全制約: 読み取り・報告・提案モード]")
            append("この自動反応ターンでは、内容の要約・状況確認（読み取り専用ツールのみ）・対応案の提案までをこのチャットに報告してください。")
            append("ファイルの変更・破壊的/変更を伴うコマンド実行・ハードウェア/ロボット操作・GitHub への返信やクローズ等の外部アクションは実行せず、必ずユーザーの明示的な承認を待ってください。")
            append("（※ユーザー承認後に GitHub へ返信コメントを投稿する場合は、無限ループ防止のため `github_issue_footer()` の出力を末尾に付与してください）")
        }

        if (targetIsActive) {
            scope.launch(Dispatchers.IO) {
                // Wait briefly if another turn is finishing so we don't collide
                var waits = 0
                while (_isRunning.value && waits < 30) {
                    kotlinx.coroutines.delay(1000L)
                    waits++
                }
                if (!_isRunning.value) {
                    sendUserMessage(prompt = reactPrompt, sender = "@github")
                }
            }
        } else {
            scope.launch(Dispatchers.IO) {
                runCatching {
                    runIsolatedTurn(
                        prompt = reactPrompt,
                        sender = "@github",
                        targetSessionId = targetId,
                        writeMode = "append",
                        timeoutMs = 120_000L,
                    )
                }
            }
        }
    }

    private fun appendStreamingAssistantDelta(delta: String) {
        voiceDelta(delta)
        val currentId = activeStreamEntryId
        val list = _chatEntries.value
        if (currentId != null) {
            val idx = list.indexOfLast { it.id == currentId }
            if (idx >= 0) {
                val updated = list.toMutableList()
                val old = updated[idx]
                updated[idx] = old.copy(text = old.text + delta)
                _chatEntries.value = updated
                activeRunEmittedAssistant = true
                return
            }
        }
        val fresh = ChatEntry(role = ChatRole.ASSISTANT, sender = activeRunSenderLabel, text = delta)
        activeStreamEntryId = fresh.id
        activeRunEmittedAssistant = true
        _chatEntries.value = list + fresh
    }

    private fun notifyMentionWaiters() {
        synchronized(mentionLock) {
            mentionLock.notifyAll()
        }
    }

    /**
     * Long-poll helper for external agents (e.g. PC dev agent listening for `@dev` mentions).
     * Wakes up immediately when any USER or ASSISTANT entry with id > [afterId] contains [target].
     */
    fun waitForMention(target: String, afterId: Long, timeoutMs: Long = 55_000L): ChatEntry? {
        val needle = target.trim().lowercase().ifEmpty { "@dev" }
        val deadline = System.currentTimeMillis() + timeoutMs.coerceIn(1_000L, 120_000L)
        fun findMatch(): ChatEntry? = _chatEntries.value.firstOrNull { e ->
            e.id > afterId &&
                (e.role == ChatRole.USER || e.role == ChatRole.ASSISTANT) &&
                !e.sender.equals(needle, ignoreCase = true) &&
                e.text.lowercase().contains(needle)
        }
        findMatch()?.let { return it }
        synchronized(mentionLock) {
            while (true) {
                findMatch()?.let { return it }
                val rem = deadline - System.currentTimeMillis()
                if (rem <= 0L) return null
                try {
                    mentionLock.wait(rem.coerceAtMost(2_000L))
                } catch (_: InterruptedException) {
                    return null
                }
            }
        }
    }

    @Synchronized
    fun compactNow() {
        if (sessionBusy) return
        if (history.size < 6) {
            appendEntry(
                ChatEntry(
                    role = ChatRole.TOOL,
                    title = "🗜 Compact skipped",
                    text = "履歴が短いためコンパクト化は不要です (${history.size} msgs)。",
                )
            )
            return
        }
        activeJob = scope.launch {
            _isRunning.value = true
            _statusText.value = "Compacting context..."
            try {
                performCompaction(settingsStore.settings.value, keepTail = 6)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                appendEntry(ChatEntry(role = ChatRole.ERROR, title = "Compact failed", text = e.message ?: "Unknown error"))
            } finally {
                _isRunning.value = false
                _statusText.value = "Idle"
            }
        }
    }

    private suspend fun performCompaction(baseSettings: AgentSettings, keepTail: Int) {
        val sanitized = sanitizeForApi(history.toList())
        if (sanitized.size <= keepTail + 2) return

        var splitIdx = (sanitized.size - keepTail).coerceAtLeast(1)
        // Never leave an orphaned ToolResults at the start of tail
        while (splitIdx < sanitized.size && sanitized[splitIdx] is ConversationMessage.ToolResults) {
            splitIdx++
        }
        if (splitIdx <= 1) return

        val older = sanitized.subList(0, splitIdx)
        val tail = sanitized.subList(splitIdx, sanitized.size)

        val transcript = buildString {
            for (m in older) {
                when (m) {
                    is ConversationMessage.User -> appendLine("USER: ${m.text.take(600)}")
                    is ConversationMessage.Assistant -> {
                        if (m.text.isNotBlank()) appendLine("ASSISTANT: ${m.text.take(600)}")
                        for (tc in m.toolCalls) {
                            appendLine("TOOL_CALL: ${tc.name}(${tc.arguments.toString().take(200)})")
                        }
                    }
                    is ConversationMessage.ToolResults -> {
                        for (r in m.results) {
                            val imgTag = if (r.imageBase64Jpeg != null) " [+image]" else ""
                            appendLine("TOOL_RESULT(${r.toolName}$imgTag): ${r.text.take(300)}")
                        }
                    }
                }
            }
        }.take(24_000)

        val compactSettings = baseSettings.copy(
            systemPrompt = """
                You are a context compaction assistant for an autonomous Android + M5Stack AI agent.
                Summarize the conversation transcript below into a concise, high-density handoff summary in the same language as the user.
                You MUST preserve:
                1. The user's overarching goal and any constraints/preferences.
                2. All discovered hardware/environment facts (pinouts, drivers, serial commands, baud rates, file paths, app package names).
                3. What has already been tried, what succeeded, and what failed (with key error causes).
                4. Current state and the immediate next step to continue seamlessly.
                Keep it compact and structured with bullet points. Do NOT call any tools.
            """.trimIndent()
        )

        val resp = llmClient.complete(
            settings = compactSettings,
            messages = listOf(ConversationMessage.User("Compact this session transcript:\n\n$transcript")),
            tools = emptyList(),
        )
        val summary = resp.text.trim().ifBlank { return }

        val oldSize = history.size
        val newHistory = mutableListOf<ConversationMessage>()
        newHistory.add(
            ConversationMessage.User(
                "[Compacted Session Summary — earlier $splitIdx messages compressed]\n$summary"
            )
        )
        if (tail.firstOrNull() !is ConversationMessage.Assistant) {
            newHistory.add(
                ConversationMessage.Assistant("Understood. Continuing from the compacted session summary.")
            )
        }
        newHistory.addAll(tail)

        history.clear()
        history.addAll(newHistory)
        appendEntry(
            ChatEntry(
                role = ChatRole.TOOL,
                title = "🗜 Compacted context ($oldSize → ${history.size} msgs)",
                text = summary,
            )
        )
        persistActiveSession()
    }

    @Synchronized
    fun clearHistory(expectedSession: String? = null): Boolean {
        if (sessionBusy || (expectedSession != null && _activeSessionId.value != expectedSession)) return false
        toolRegistry.voice.cancelSession()
        history.clear()
        cliSessionIds.clear()
        _chatEntries.value = emptyList()
        _activeSessionTitle.value = "New Chat"
        persistActiveSession()
        return true
    }

    private fun appendEntry(entry: ChatEntry) {
        if (entry.role == ChatRole.ASSISTANT && voiceStream != null) {
            if (!claudePartial) voiceDelta(entry.text)
            voiceDelta("\n")
            claudePartial = false
        }
        _chatEntries.value = _chatEntries.value + entry
    }

    internal companion object {
        const val AUTO_COMPACT_THRESHOLD = 80
        const val COMPACT_KEEP_TAIL = 16

        fun buildLlmWindow(
            allMessages: List<ConversationMessage>,
            maxMessages: Int,
            maxImages: Int,
        ): List<ConversationMessage> {
            val sanitized = sanitizeForApi(allMessages)
            if (sanitized.isEmpty()) return emptyList()

            val windowed = if (sanitized.size <= maxMessages) {
                sanitized
            } else {
                val targetStart = sanitized.size - maxMessages
                // Prefer starting at a User message near targetStart
                val forwardUser = (targetStart until sanitized.size).firstOrNull {
                    sanitized[it] is ConversationMessage.User
                }
                if (forwardUser != null && forwardUser < sanitized.size - 1) {
                    sanitized.subList(forwardUser, sanitized.size)
                } else {
                    // Long autonomous turn (> maxMessages without a new User message):
                    // Keep the triggering User prompt + the latest complete Assistant/ToolResults pairs!
                    val lastUserIdx = (sanitized.indices.reversed()).firstOrNull {
                        sanitized[it] is ConversationMessage.User
                    } ?: 0
                    val tailStart = (sanitized.size - (maxMessages - 1)).coerceAtLeast(lastUserIdx + 1)
                    // Advance tailStart to the next Assistant message so we never start with an orphaned ToolResults
                    var alignedTail = tailStart
                    while (alignedTail < sanitized.size && sanitized[alignedTail] is ConversationMessage.ToolResults) {
                        alignedTail++
                    }
                    buildList {
                        add(sanitized[lastUserIdx])
                        if (alignedTail < sanitized.size) {
                            addAll(sanitized.subList(alignedTail, sanitized.size))
                        }
                    }
                }
            }

            return trimImagesInMessages(sanitizeForApi(windowed), maxImages)
        }

        /**
         * Ensures strict API invariants:
         * 1. Never starts with an orphaned ToolResults.
         * 2. Every Assistant(toolCalls) is immediately followed by ToolResults (drops dangling toolCalls from cancelled turns).
         * 3. Every ToolResults is immediately preceded by Assistant(toolCalls) (drops orphaned ToolResults).
         */
        fun sanitizeForApi(messages: List<ConversationMessage>): List<ConversationMessage> {
            val out = mutableListOf<ConversationMessage>()
            var i = 0
            while (i < messages.size) {
                when (val m = messages[i]) {
                    is ConversationMessage.User -> {
                        out.add(m)
                        i++
                    }
                    is ConversationMessage.Assistant -> {
                        if (m.toolCalls.isNotEmpty()) {
                            val next = messages.getOrNull(i + 1)
                            if (next is ConversationMessage.ToolResults && next.results.isNotEmpty()) {
                                out.add(m)
                                out.add(next)
                                i += 2
                            } else {
                                // Dangling tool call (e.g. user pressed Stop mid-tool): keep text only if present
                                if (m.text.isNotBlank()) {
                                    out.add(ConversationMessage.Assistant(m.text, emptyList()))
                                }
                                i++
                            }
                        } else {
                            out.add(m)
                            i++
                        }
                    }
                    is ConversationMessage.ToolResults -> {
                        // Orphaned ToolResults without preceding Assistant(toolCalls): drop it
                        i++
                    }
                }
            }
            return out
        }

        fun trimImagesInMessages(
            messages: List<ConversationMessage>,
            maxImages: Int,
        ): List<ConversationMessage> {
            var remainingImages = maxImages
            val reversed = ArrayList<ConversationMessage>(messages.size)
            for (i in messages.indices.reversed()) {
                val m = messages[i]
                val cleaned = when (m) {
                    is ConversationMessage.User -> {
                        if (m.imageBase64Jpeg != null) {
                            if (remainingImages > 0) {
                                remainingImages--
                                m
                            } else {
                                m.copy(imageBase64Jpeg = null)
                            }
                        } else m
                    }
                    is ConversationMessage.ToolResults -> {
                        val newResults = m.results.reversed().map { r ->
                            if (r.imageBase64Jpeg != null) {
                                if (remainingImages > 0) {
                                    remainingImages--
                                    r
                                } else {
                                    r.copy(imageBase64Jpeg = null)
                                }
                            } else r
                        }.reversed()
                        m.copy(results = newResults)
                    }
                    is ConversationMessage.Assistant -> m
                }
                reversed.add(cleaned)
            }
            return reversed.reversed()
        }
    }

    private fun trimImagesInEntries(entries: List<ChatEntry>, maxImages: Int): List<ChatEntry> {
        var remaining = maxImages
        val reversed = ArrayList<ChatEntry>(entries.size)
        for (i in entries.indices.reversed()) {
            val e = entries[i]
            if (e.imageBase64Jpeg != null) {
                if (remaining > 0) {
                    remaining--
                    reversed.add(e)
                } else {
                    reversed.add(e.copy(imageBase64Jpeg = null))
                }
            } else {
                reversed.add(e)
            }
        }
        return reversed.reversed()
    }

    private fun looksLikePrematureCheckIn(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return false
        val lower = t.lowercase()
        val jpPatterns = listOf(
            "続けますか", "続けましょうか", "よろしいでしょうか", "よろしいですか",
            "実行しますか", "実行しても", "進めても", "進めましょうか", "操作しますか",
            "試してみますか", "確認しますか", "どうしますか", "いかがでしょうか",
            "次へ進みます", "これから実行します",
            // Mid-task progress / future-intent declarations where the model forgot to call the next tool
            "続けます", "探します", "接近させます", "探索を続け", "スキャンを続け",
            "進めます", "試します", "調整します", "移行します", "開始します", "向かいます"
        )
        val enPatterns = listOf(
            "shall i ", "should i ", "would you like me to ", "do you want me to ",
            "let me know if you want me to", "ready to proceed",
            "i will now ", "next, i will ", "continuing to ", "i'll continue "
        )
        return jpPatterns.any { t.contains(it) } || enPatterns.any { lower.contains(it) }
    }
}

private val cliMention = Regex("""(?:^|\s)@(agy|claude|codex)\b""", RegexOption.IGNORE_CASE)

internal fun requestedCli(prompt: String, selected: CliHarness): CliHarness {
    val message = prompt.substringBefore("\n\nAttached file `")
    val handle = cliMention.find(message)?.groupValues?.get(1) ?: return selected
    return CliHarness.entries.first { it.id.equals(handle, ignoreCase = true) }
}

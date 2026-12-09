package jp.espresso3389.methings.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

enum class ChatRole { USER, ASSISTANT, TOOL, ERROR }

data class ChatEntry(
    val id: Long = System.nanoTime(),
    val role: ChatRole,
    val title: String? = null,
    val text: String,
    val imageBase64Jpeg: String? = null,
    val attachmentName: String? = null,
)

data class PendingAttachment(
    val name: String,
    val mimeType: String,
    val imageBase64Jpeg: String? = null,
    val textContent: String? = null,
    val sizeBytes: Long = 0L,
)

class AgentRunner(
    private val settingsStore: SettingsStore,
    private val llmClient: LlmClient,
    private val toolRegistry: ToolRegistry,
    private val sessionStore: SessionStore,
    private val memoryStore: MemoryStore,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val history = mutableListOf<ConversationMessage>()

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
        val lastId = sessionStore.getLastActiveSessionId()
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
        refreshSessionList()
    }

    private fun applySession(session: ChatSessionData) {
        history.clear()
        history.addAll(session.messages)
        _activeSessionId.value = session.id
        _activeSessionTitle.value = session.title
        _chatEntries.value = session.entries
        sessionStore.setLastActiveSessionId(session.id)
    }

    private fun persistActiveSession() {
        val id = _activeSessionId.value.ifBlank { return }
        val data = ChatSessionData(
            id = id,
            title = _activeSessionTitle.value,
            updatedAtMs = System.currentTimeMillis(),
            entries = _chatEntries.value,
            messages = history.toList(),
        )
        sessionStore.saveSession(data)
        refreshSessionList()
    }

    private fun refreshSessionList() {
        _sessions.value = sessionStore.listSummaries()
    }

    fun newSession() {
        cancel()
        val fresh = ChatSessionData()
        sessionStore.saveSession(fresh)
        applySession(fresh)
        refreshSessionList()
    }

    fun switchSession(id: String) {
        if (id == _activeSessionId.value) return
        cancel()
        val loaded = sessionStore.loadSession(id) ?: return
        applySession(loaded)
        refreshSessionList()
    }

    fun deleteSession(id: String) {
        val deletingActive = id == _activeSessionId.value
        if (deletingActive) cancel()
        sessionStore.deleteSession(id)
        val remaining = sessionStore.listSummaries()
        if (deletingActive) {
            val next = remaining.firstOrNull()?.let { sessionStore.loadSession(it.id) } ?: ChatSessionData().also {
                sessionStore.saveSession(it)
            }
            applySession(next)
        }
        refreshSessionList()
    }

    fun exportSessionJson(id: String = _activeSessionId.value): String? {
        if (id == _activeSessionId.value) {
            persistActiveSession()
        }
        return sessionStore.exportSessionJson(id)
    }

    fun importSessionJson(jsonText: String): Result<ChatSessionData> = runCatching {
        cancel()
        val imported = sessionStore.importSessionJson(jsonText)
        applySession(imported)
        refreshSessionList()
        imported
    }

    fun sendUserMessage(
        prompt: String,
        attachment: PendingAttachment? = null,
        maxSteps: Int = 40,
    ) {
        val trimmed = prompt.trim()
        if ((trimmed.isEmpty() && attachment == null) || _isRunning.value) return

        // Auto-title session from the first user prompt
        if (_activeSessionTitle.value == "New Chat" && _chatEntries.value.isEmpty()) {
            val rawTitle = trimmed.ifBlank { attachment?.name ?: "New Chat" }
            _activeSessionTitle.value = rawTitle.replace("\n", " ").take(32)
        }

        val llmText = buildString {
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

        val displayText = buildString {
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

        history.add(ConversationMessage.User(llmText, attachment?.imageBase64Jpeg))
        appendEntry(
            ChatEntry(
                role = ChatRole.USER,
                text = displayText,
                imageBase64Jpeg = attachment?.imageBase64Jpeg,
                attachmentName = attachment?.name,
            )
        )
        persistActiveSession()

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
                    val autonomousDirective = if (baseSettings.autonomousMode) {
                        """

                        [Autonomous Execution Policy]
                        - Execute multi-step tasks continuously from start to finish without stopping to ask the user for confirmation or intermediate check-ins.
                        - NEVER say "Would you like me to continue?", "Shall I proceed?", "次に○○してもよろしいですか？", or announce what you plan to do without immediately calling the tool in the same turn.
                        - Chain tool calls (e.g., app_launch -> sleep -> screen_tree/screen_capture -> ui_tap/ui_type -> verify) until the entire user goal is genuinely completed.
                        - Only pause to ask the user for truly irreversible or external-impact actions (e.g., purchases, deleting important data, sending public posts/messages to other people) or when required credentials/info cannot be observed on the device.
                        """.trimIndent()
                    } else ""

                    val effectiveSettings = baseSettings.copy(
                        systemPrompt = baseSettings.systemPrompt + autonomousDirective + memoryStore.formatForSystemPrompt()
                    )
                    val resp = llmClient.complete(effectiveSettings, history.toList(), toolRegistry.specs)

                    history.add(ConversationMessage.Assistant(resp.text, resp.toolCalls))
                    if (resp.text.isNotBlank()) {
                        appendEntry(ChatEntry(role = ChatRole.ASSISTANT, text = resp.text))
                    }
                    persistActiveSession()

                    if (resp.toolCalls.isEmpty()) {
                        if (baseSettings.autonomousMode && autoNudges < 3 && looksLikePrematureCheckIn(resp.text)) {
                            autoNudges++
                            _statusText.value = "Continuing autonomously..."
                            history.add(
                                ConversationMessage.User(
                                    "[Auto-Continue] Do not stop to ask for confirmation or wait for a reply. Immediately execute the next required tool call(s) to finish the task completely."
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

    fun cancel() {
        activeJob?.cancel()
        activeJob = null
    }

    fun clearHistory() {
        cancel()
        history.clear()
        _chatEntries.value = emptyList()
        _activeSessionTitle.value = "New Chat"
        persistActiveSession()
    }

    private fun appendEntry(entry: ChatEntry) {
        _chatEntries.value = _chatEntries.value + entry
    }

    private fun looksLikePrematureCheckIn(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return false
        val lower = t.lowercase()
        val jpPatterns = listOf(
            "続けますか", "続けましょうか", "よろしいでしょうか", "よろしいですか",
            "実行しますか", "実行しても", "進めても", "進めましょうか", "操作しますか",
            "試してみますか", "確認しますか", "どうしますか", "いかがでしょうか",
            "次へ進みます", "これから実行します"
        )
        val enPatterns = listOf(
            "shall i ", "should i ", "would you like me to ", "do you want me to ",
            "let me know if you want me to", "ready to proceed"
        )
        return jpPatterns.any { t.contains(it) } || enPatterns.any { lower.contains(it) }
    }
}

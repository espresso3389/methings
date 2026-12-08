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
)

class AgentRunner(
    private val settingsStore: SettingsStore,
    private val llmClient: LlmClient,
    private val toolRegistry: ToolRegistry,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val history = mutableListOf<ConversationMessage>()

    private val _chatEntries = MutableStateFlow<List<ChatEntry>>(emptyList())
    val chatEntries: StateFlow<List<ChatEntry>> = _chatEntries.asStateFlow()

    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    private val _statusText = MutableStateFlow("Idle")
    val statusText: StateFlow<String> = _statusText.asStateFlow()

    private var activeJob: Job? = null

    fun sendUserMessage(prompt: String, maxSteps: Int = 25) {
        val trimmed = prompt.trim()
        if (trimmed.isEmpty() || _isRunning.value) return

        history.add(ConversationMessage.User(trimmed))
        appendEntry(ChatEntry(role = ChatRole.USER, text = trimmed))

        activeJob = scope.launch {
            _isRunning.value = true
            _statusText.value = "Thinking..."
            try {
                val settings = settingsStore.settings.value
                var step = 0
                while (step < maxSteps) {
                    step++
                    _statusText.value = "Thinking (step $step)..."
                    val resp = llmClient.complete(settings, history.toList(), toolRegistry.specs)

                    history.add(ConversationMessage.Assistant(resp.text, resp.toolCalls))
                    if (resp.text.isNotBlank()) {
                        appendEntry(ChatEntry(role = ChatRole.ASSISTANT, text = resp.text))
                    }

                    if (resp.toolCalls.isEmpty()) {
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
                            )
                        )
                    }
                    history.add(ConversationMessage.ToolResults(results))
                }
                if (step >= maxSteps) {
                    appendEntry(ChatEntry(role = ChatRole.ERROR, text = "Stopped after reaching max steps ($maxSteps)."))
                }
            } catch (e: CancellationException) {
                appendEntry(ChatEntry(role = ChatRole.ERROR, text = "Cancelled."))
                throw e
            } catch (e: Exception) {
                appendEntry(ChatEntry(role = ChatRole.ERROR, text = e.message ?: e.javaClass.simpleName))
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
    }

    private fun appendEntry(entry: ChatEntry) {
        _chatEntries.value = _chatEntries.value + entry
    }
}

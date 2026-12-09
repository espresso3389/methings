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
        // Keep only the latest 2 images in LLM message history and latest 8 in UI entries so session JSON stays fast & small
        val trimmedMessages = trimImagesInMessages(history.toList(), maxImages = 2)
        val trimmedEntries = trimImagesInEntries(_chatEntries.value, maxImages = 8)
        val data = ChatSessionData(
            id = id,
            title = _activeSessionTitle.value,
            updatedAtMs = System.currentTimeMillis(),
            entries = trimmedEntries,
            messages = trimmedMessages,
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
        maxSteps: Int = 60,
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

        if (attachment?.imageBase64Jpeg != null) {
            toolRegistry.setReferenceImage(attachment.imageBase64Jpeg, attachment.name)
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

                    val effectiveSettings = baseSettings.copy(
                        systemPrompt = baseSettings.systemPrompt + autonomousDirective + memoryStore.formatForSystemPrompt()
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

    fun compactNow() {
        if (_isRunning.value) return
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

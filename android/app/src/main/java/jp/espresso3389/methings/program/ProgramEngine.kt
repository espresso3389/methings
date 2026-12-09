package jp.espresso3389.methings.program

import android.content.Context
import jp.espresso3389.methings.agent.ConversationMessage
import jp.espresso3389.methings.agent.LlmClient
import jp.espresso3389.methings.agent.MemoryStore
import jp.espresso3389.methings.agent.SettingsStore
import jp.espresso3389.methings.agent.ToolRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

enum class ProgramTrigger(val id: String, val label: String) {
    MANUAL("manual", "Manual (1回実行)"),
    PERIODIC("periodic", "Periodic (定期ループ)");

    companion object {
        fun fromId(id: String?): ProgramTrigger = entries.firstOrNull { it.id == id } ?: MANUAL
    }
}

data class AgentProgram(
    val id: String = UUID.randomUUID().toString().take(8),
    val name: String,
    val prompt: String,
    val trigger: ProgramTrigger = ProgramTrigger.MANUAL,
    val intervalSec: Int = 60,
    val enabled: Boolean = false,
    val lastRunAt: String = "",
    val lastOutput: String = "",
    val isRunning: Boolean = false,
)

class ProgramEngine(
    context: Context,
    private val settingsStore: SettingsStore,
    private val llmClient: LlmClient,
    private val toolRegistry: ToolRegistry,
    private val memoryStore: MemoryStore,
) {
    private val prefs = context.getSharedPreferences("methings_v2_programs", Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeJobs = ConcurrentHashMap<String, Job>()

    private val _programs = MutableStateFlow<List<AgentProgram>>(load())
    val programs: StateFlow<List<AgentProgram>> = _programs.asStateFlow()

    init {
        // Auto-resume enabled periodic programs on app/service start
        _programs.value.filter { it.trigger == ProgramTrigger.PERIODIC && it.enabled }.forEach {
            startPeriodicLoop(it.id)
        }
    }

    fun upsert(program: AgentProgram): AgentProgram {
        val current = _programs.value.toMutableList()
        val idx = current.indexOfFirst { it.id == program.id }
        val sanitized = program.copy(intervalSec = program.intervalSec.coerceIn(10, 86400))
        if (idx >= 0) {
            current[idx] = sanitized
        } else {
            current.add(0, sanitized)
        }
        _programs.value = current
        save(current)

        if (sanitized.trigger == ProgramTrigger.PERIODIC && sanitized.enabled) {
            startPeriodicLoop(sanitized.id)
        } else {
            stopProgram(sanitized.id)
        }
        return sanitized
    }

    fun delete(id: String) {
        stopProgram(id)
        val updated = _programs.value.filterNot { it.id == id }
        _programs.value = updated
        save(updated)
    }

    fun setEnabled(id: String, enabled: Boolean) {
        val prog = _programs.value.firstOrNull { it.id == id } ?: return
        upsert(prog.copy(enabled = enabled))
    }

    fun runOnce(id: String) {
        val prog = _programs.value.firstOrNull { it.id == id } ?: return
        if (prog.isRunning) return
        scope.launch {
            executeSingleRun(id)
        }
    }

    fun stopProgram(id: String) {
        activeJobs.remove(id)?.cancel()
        updateProgramState(id) { it.copy(isRunning = false) }
    }

    private fun startPeriodicLoop(id: String) {
        activeJobs.remove(id)?.cancel()
        val job = scope.launch {
            while (isActive) {
                val prog = _programs.value.firstOrNull { it.id == id } ?: break
                if (!prog.enabled || prog.trigger != ProgramTrigger.PERIODIC) break
                executeSingleRun(id)
                val waitSec = (_programs.value.firstOrNull { it.id == id }?.intervalSec ?: 60).coerceAtLeast(10)
                delay(waitSec * 1000L)
            }
        }
        activeJobs[id] = job
    }

    private suspend fun executeSingleRun(id: String, maxSteps: Int = 15) {
        val prog = _programs.value.firstOrNull { it.id == id } ?: return
        val timestamp = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        updateProgramState(id) { it.copy(isRunning = true, lastRunAt = timestamp) }

        val log = StringBuilder()
        try {
            val baseSettings = settingsStore.settings.value
            val settings = baseSettings.copy(
                systemPrompt = baseSettings.systemPrompt + memoryStore.formatForSystemPrompt()
            )
            val history = mutableListOf<ConversationMessage>(
                ConversationMessage.User(
                    "[Autonomous Program: ${prog.name}]\n${prog.prompt}"
                )
            )
            var finalText = ""
            var step = 0
            while (step < maxSteps) {
                step++
                val resp = llmClient.complete(settings, history.toList(), toolRegistry.specs)
                history.add(ConversationMessage.Assistant(resp.text, resp.toolCalls))
                if (resp.text.isNotBlank()) {
                    finalText = resp.text
                }
                if (resp.toolCalls.isEmpty()) break

                val results = mutableListOf<jp.espresso3389.methings.agent.ToolResult>()
                for (tc in resp.toolCalls) {
                    log.appendLine("→ ${tc.name}(${tc.arguments.toString().take(80)})")
                    val res = toolRegistry.execute(tc)
                    results.add(res)
                    log.appendLine("← ${tc.name}: ${res.text.take(120)}")
                }
                history.add(ConversationMessage.ToolResults(results))
            }
            val output = buildString {
                if (finalText.isNotBlank()) appendLine(finalText)
                if (log.isNotEmpty()) {
                    appendLine("---")
                    append(log.toString().trim())
                }
            }.trim().take(2000)

            updateProgramState(id) {
                it.copy(
                    isRunning = false,
                    lastRunAt = timestamp,
                    lastOutput = output.ifBlank { "Completed." },
                )
            }
        } catch (e: CancellationException) {
            updateProgramState(id) { it.copy(isRunning = false, lastOutput = "Cancelled.") }
            throw e
        } catch (e: Exception) {
            updateProgramState(id) {
                it.copy(
                    isRunning = false,
                    lastRunAt = timestamp,
                    lastOutput = "Error: ${e.message ?: e.javaClass.simpleName}",
                )
            }
        }
    }

    private fun updateProgramState(id: String, transform: (AgentProgram) -> AgentProgram) {
        val updated = _programs.value.map { if (it.id == id) transform(it) else it }
        _programs.value = updated
        save(updated)
    }

    private fun load(): List<AgentProgram> {
        val raw = prefs.getString("programs_json", null)
        if (raw.isNullOrBlank()) return defaultPrograms()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                AgentProgram(
                    id = o.optString("id", UUID.randomUUID().toString().take(8)),
                    name = o.optString("name", "Untitled"),
                    prompt = o.optString("prompt", ""),
                    trigger = ProgramTrigger.fromId(o.optString("trigger")),
                    intervalSec = o.optInt("intervalSec", 60),
                    enabled = o.optBoolean("enabled", false),
                    lastRunAt = o.optString("lastRunAt", ""),
                    lastOutput = o.optString("lastOutput", ""),
                )
            }
        }.getOrElse { defaultPrograms() }
    }

    private fun save(list: List<AgentProgram>) {
        val arr = JSONArray()
        for (p in list) {
            arr.put(JSONObject().apply {
                put("id", p.id)
                put("name", p.name)
                put("prompt", p.prompt)
                put("trigger", p.trigger.id)
                put("intervalSec", p.intervalSec)
                put("enabled", p.enabled)
                put("lastRunAt", p.lastRunAt)
                put("lastOutput", p.lastOutput)
            })
        }
        prefs.edit().putString("programs_json", arr.toString()).apply()
    }

    private fun defaultPrograms(): List<AgentProgram> = listOf(
        AgentProgram(
            id = "sensor_check",
            name = "周囲環境スキャン（カメラ＋センサー）",
            prompt = "背面カメラで写真を1枚撮り、照度・加速度・気圧センサーを読んで、今の周囲の状況を簡潔に日本語で報告してください。",
            trigger = ProgramTrigger.MANUAL,
            intervalSec = 60,
        ),
        AgentProgram(
            id = "m5_monitor",
            name = "M5Stack 通知ミラー（60秒ループ）",
            prompt = "最新の通知を確認し、USB接続されたM5StackがあればMicroPython経由で最新通知のタイトルを出力してください。M5Stackが未接続ならそのまま終了してください。",
            trigger = ProgramTrigger.PERIODIC,
            intervalSec = 60,
            enabled = false,
        ),
    )
}

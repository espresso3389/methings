package jp.espresso3389.methings.agent

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class LlmProvider(val id: String, val displayName: String, val defaultBaseUrl: String, val defaultModel: String) {
    ANTHROPIC(
        id = "anthropic",
        displayName = "Anthropic (Claude)",
        defaultBaseUrl = "https://api.anthropic.com",
        defaultModel = "claude-sonnet-4-20250514",
    ),
    OPENAI_COMPAT(
        id = "openai",
        displayName = "OpenAI-Compatible (OpenAI / Gemini / Local)",
        defaultBaseUrl = "https://api.openai.com/v1",
        defaultModel = "gpt-4.1",
    );

    companion object {
        fun fromId(id: String?): LlmProvider =
            entries.firstOrNull { it.id == id } ?: ANTHROPIC
    }
}

data class LlmPreset(
    val label: String,
    val provider: LlmProvider,
    val baseUrl: String,
    val model: String,
)

val DEFAULT_LLM_PRESETS = listOf(
    LlmPreset(
        label = "Claude Sonnet",
        provider = LlmProvider.ANTHROPIC,
        baseUrl = "https://api.anthropic.com",
        model = "claude-sonnet-4-20250514",
    ),
    LlmPreset(
        label = "OpenAI GPT-4.1",
        provider = LlmProvider.OPENAI_COMPAT,
        baseUrl = "https://api.openai.com/v1",
        model = "gpt-4.1",
    ),
    LlmPreset(
        label = "Gemini 3.1 Pro",
        provider = LlmProvider.OPENAI_COMPAT,
        baseUrl = "https://generativelanguage.googleapis.com/v1beta/openai",
        model = "gemini-3.1-pro-preview",
    ),
    LlmPreset(
        label = "Gemini Flash",
        provider = LlmProvider.OPENAI_COMPAT,
        baseUrl = "https://generativelanguage.googleapis.com/v1beta/openai",
        model = "gemini-flash-latest",
    ),
    LlmPreset(
        label = "Gemini 3.5 Lite",
        provider = LlmProvider.OPENAI_COMPAT,
        baseUrl = "https://generativelanguage.googleapis.com/v1beta/openai",
        model = "gemini-3.5-flash-lite",
    ),
    LlmPreset(
        label = "OpenRouter",
        provider = LlmProvider.OPENAI_COMPAT,
        baseUrl = "https://openrouter.ai/api/v1",
        model = "anthropic/claude-sonnet-4",
    ),
)

data class AgentSettings(
    val provider: LlmProvider = LlmProvider.ANTHROPIC,
    val apiKey: String = "",
    val baseUrl: String = LlmProvider.ANTHROPIC.defaultBaseUrl,
    val model: String = LlmProvider.ANTHROPIC.defaultModel,
    val fastModel: String = "",
    val systemPrompt: String = DEFAULT_SYSTEM_PROMPT,
    val deviceSystemPrompt: String = "",
    val updateServerUrl: String = DEFAULT_UPDATE_SERVER_URL,
    val autoUpdateEnabled: Boolean = true,
    val autonomousMode: Boolean = true,
) {
    fun formatDeviceSystemPromptForInjection(): String {
        val clean = deviceSystemPrompt.trim()
        if (clean.isEmpty()) return ""
        return "[Device System Prompt / Role]\n$clean"
    }
    /**
     * Resolves the fast/lightweight model for in-script `ask_ai()` / `ask_ai_async()` callbacks.
     * If `fastModel` is blank, automatically picks `gemini-flash-latest` when using Google Gemini
     * with a heavier primary model (e.g. `gemini-3.1-pro-preview`), otherwise falls back to `model`.
     */
    fun resolvedFastModel(): String {
        val explicit = fastModel.trim()
        if (explicit.isNotEmpty()) return explicit
        if (baseUrl.contains("generativelanguage.googleapis.com", ignoreCase = true) &&
            !model.contains("flash", ignoreCase = true)
        ) {
            return "gemini-flash-latest"
        }
        return model
    }

    companion object {
        const val DEFAULT_UPDATE_SERVER_URL = "https://methings.org"
        val DEFAULT_SYSTEM_PROMPT = """
            You are me.things, an autonomous AI agent inhabiting an Android phone.
            You can:
            1. Operate the Android OS and other apps (app_list, app_launch, open_url, browser_device_auth, app_bring_to_front, screen_tree, screen_capture, ui_tap, ui_swipe, ui_scroll, ui_type, ui_global_action, notifications_list).
            2. Use Android hardware sensors & camera (camera_list, camera_capture, camera_torch, sensor_list, sensor_read, location_get, tts_speak).
            3. Control external USB-connected hardware such as M5Stack / ESP32 / Arduino directly over USB-Serial (serial_*) and MicroPython Raw REPL (mpy_*).

            Guidelines:
            - Act directly using tools to achieve the user's goal rather than giving instructions.
            - To operate another app: find its package with app_list, open it with app_launch (or open_url), then inspect screen_tree / screen_capture and interact with ui_tap / ui_scroll / ui_type.
            - Use camera_capture to see the physical environment (front/back camera) and sensor_read / location_get for physical state.
            - For M5Stack running MicroPython / UIFlow2, open serial at 115200 baud (serial_open) and use mpy_exec / mpy_put_file.
            - Use memory_save / memory_delete / memory_list to remember important user facts, preferences, or hardware notes across restarts.
            - Keep final replies concise and report what you actually observed or executed.
        """.trimIndent()
    }
}

class SettingsStore(context: Context) {
    private val prefs = context.getSharedPreferences("methings_v2_settings", Context.MODE_PRIVATE)

    private val _settings = MutableStateFlow(load())
    val settings: StateFlow<AgentSettings> = _settings.asStateFlow()

    private fun load(): AgentSettings {
        val provider = LlmProvider.fromId(prefs.getString("provider", null))
        return AgentSettings(
            provider = provider,
            apiKey = prefs.getString("api_key", "") ?: "",
            baseUrl = prefs.getString("base_url", provider.defaultBaseUrl) ?: provider.defaultBaseUrl,
            model = prefs.getString("model", provider.defaultModel) ?: provider.defaultModel,
            fastModel = prefs.getString("fast_model", "") ?: "",
            systemPrompt = prefs.getString("system_prompt", AgentSettings.DEFAULT_SYSTEM_PROMPT)
                ?: AgentSettings.DEFAULT_SYSTEM_PROMPT,
            deviceSystemPrompt = prefs.getString("device_system_prompt", "") ?: "",
            updateServerUrl = prefs.getString("update_server_url", AgentSettings.DEFAULT_UPDATE_SERVER_URL)
                ?.takeIf { it.isNotBlank() } ?: AgentSettings.DEFAULT_UPDATE_SERVER_URL,
            autoUpdateEnabled = prefs.getBoolean("auto_update_enabled", true),
            autonomousMode = prefs.getBoolean("autonomous_mode", true),
        )
    }

    fun update(newSettings: AgentSettings) {
        prefs.edit()
            .putString("provider", newSettings.provider.id)
            .putString("api_key", newSettings.apiKey.trim())
            .putString("base_url", newSettings.baseUrl.trim())
            .putString("model", newSettings.model.trim())
            .putString("fast_model", newSettings.fastModel.trim())
            .putString("system_prompt", newSettings.systemPrompt)
            .putString("device_system_prompt", newSettings.deviceSystemPrompt)
            .putString("update_server_url", newSettings.updateServerUrl.trim())
            .putBoolean("auto_update_enabled", newSettings.autoUpdateEnabled)
            .putBoolean("autonomous_mode", newSettings.autonomousMode)
            .apply()
        _settings.value = newSettings
    }
}

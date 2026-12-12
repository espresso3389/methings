package jp.espresso3389.methings.agent

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class ToolSpec(
    val name: String,
    val description: String,
    val parametersSchema: JSONObject,
)

data class ToolCall(
    val id: String,
    val name: String,
    val arguments: JSONObject,
    val extraContent: JSONObject? = null,
)

data class ToolResult(
    val toolCallId: String,
    val toolName: String,
    val text: String,
    val imageBase64Jpeg: String? = null,
    val isError: Boolean = false,
    val mediaBase64: String? = null,
    val mediaMimeType: String? = null,
    val mediaFilename: String? = null,
    val mediaUri: String? = null,
    val durationMs: Long? = null,
)

sealed class ConversationMessage {
    data class User(val text: String, val imageBase64Jpeg: String? = null) : ConversationMessage()
    data class Assistant(val text: String, val toolCalls: List<ToolCall> = emptyList()) : ConversationMessage()
    data class ToolResults(val results: List<ToolResult>) : ConversationMessage()
}

data class LlmResponse(
    val text: String,
    val toolCalls: List<ToolCall>,
    val stopReason: String?,
)

class LlmClient {

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    suspend fun complete(
        settings: AgentSettings,
        messages: List<ConversationMessage>,
        tools: List<ToolSpec>,
    ): LlmResponse = withContext(Dispatchers.IO) {
        if (settings.apiKey.isBlank()) {
            throw IllegalStateException("API key is empty. Set your API key in Settings.")
        }
        when (settings.provider) {
            LlmProvider.ANTHROPIC -> callAnthropic(settings, messages, tools)
            LlmProvider.OPENAI_COMPAT -> callOpenAiCompat(settings, messages, tools)
        }
    }

    suspend fun testConnection(settings: AgentSettings): Result<String> = runCatching {
        val testSettings = settings.copy(systemPrompt = "Reply with a single word: OK.")
        val resp = complete(
            settings = testSettings,
            messages = listOf(ConversationMessage.User("ping")),
            tools = emptyList(),
        )
        "Connected (${settings.model}): ${resp.text.take(80).ifBlank { "OK" }}"
    }

    private fun callAnthropic(
        settings: AgentSettings,
        messages: List<ConversationMessage>,
        tools: List<ToolSpec>,
    ): LlmResponse {
        val url = settings.baseUrl.trimEnd('/') + "/v1/messages"
        val body = JSONObject().apply {
            put("model", settings.model)
            put("max_tokens", 4096)
            if (settings.systemPrompt.isNotBlank()) {
                put("system", settings.systemPrompt)
            }
            if (tools.isNotEmpty()) {
                put("tools", JSONArray().apply {
                    for (t in tools) {
                        put(JSONObject().apply {
                            put("name", t.name)
                            put("description", t.description)
                            put("input_schema", t.parametersSchema)
                        })
                    }
                })
            }
            put("messages", JSONArray().apply {
                for (m in messages) {
                    when (m) {
                        is ConversationMessage.User -> {
                            put(JSONObject().apply {
                                put("role", "user")
                                if (m.imageBase64Jpeg != null) {
                                    put("content", JSONArray().apply {
                                        put(JSONObject().apply {
                                            put("type", "image")
                                            put("source", JSONObject().apply {
                                                put("type", "base64")
                                                put("media_type", "image/jpeg")
                                                put("data", m.imageBase64Jpeg)
                                            })
                                        })
                                        put(JSONObject().put("type", "text").put("text", m.text))
                                    })
                                } else {
                                    put("content", m.text)
                                }
                            })
                        }
                        is ConversationMessage.Assistant -> {
                            put(JSONObject().apply {
                                put("role", "assistant")
                                put("content", JSONArray().apply {
                                    if (m.text.isNotBlank()) {
                                        put(JSONObject().put("type", "text").put("text", m.text))
                                    }
                                    for (tc in m.toolCalls) {
                                        put(JSONObject().apply {
                                            put("type", "tool_use")
                                            put("id", tc.id)
                                            put("name", tc.name)
                                            put("input", tc.arguments)
                                        })
                                    }
                                })
                            })
                        }
                        is ConversationMessage.ToolResults -> {
                            put(JSONObject().apply {
                                put("role", "user")
                                put("content", JSONArray().apply {
                                    for (r in m.results) {
                                        put(JSONObject().apply {
                                            put("type", "tool_result")
                                            put("tool_use_id", r.toolCallId)
                                            if (r.isError) put("is_error", true)
                                            if (r.imageBase64Jpeg != null) {
                                                put("content", JSONArray().apply {
                                                    put(JSONObject().put("type", "text").put("text", r.text))
                                                    put(JSONObject().apply {
                                                        put("type", "image")
                                                        put("source", JSONObject().apply {
                                                            put("type", "base64")
                                                            put("media_type", "image/jpeg")
                                                            put("data", r.imageBase64Jpeg)
                                                        })
                                                    })
                                                })
                                            } else {
                                                put("content", r.text)
                                            }
                                        })
                                    }
                                })
                            })
                        }
                    }
                }
            })
        }

        val req = Request.Builder()
            .url(url)
            .header("x-api-key", settings.apiKey)
            .header("anthropic-version", "2023-06-01")
            .post(body.toString().toRequestBody(jsonMediaType))
            .build()

        client.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IllegalStateException("Anthropic HTTP ${resp.code}: ${raw.take(400)}")
            }
            val json = JSONObject(raw)
            val content = json.optJSONArray("content") ?: JSONArray()
            val textParts = mutableListOf<String>()
            val toolCalls = mutableListOf<ToolCall>()
            for (i in 0 until content.length()) {
                val block = content.getJSONObject(i)
                when (block.optString("type")) {
                    "text" -> textParts.add(block.optString("text"))
                    "tool_use" -> toolCalls.add(
                        ToolCall(
                            id = block.optString("id"),
                            name = block.optString("name"),
                            arguments = block.optJSONObject("input") ?: JSONObject(),
                        )
                    )
                }
            }
            return LlmResponse(
                text = textParts.joinToString("\n").trim(),
                toolCalls = toolCalls,
                stopReason = json.optString("stop_reason").takeIf { it.isNotBlank() },
            )
        }
    }

    private fun callOpenAiCompat(
        settings: AgentSettings,
        messages: List<ConversationMessage>,
        tools: List<ToolSpec>,
    ): LlmResponse {
        val url = settings.baseUrl.trimEnd('/') + "/chat/completions"
        val msgArray = JSONArray()
        if (settings.systemPrompt.isNotBlank()) {
            msgArray.put(JSONObject().put("role", "system").put("content", settings.systemPrompt))
        }
        for (m in messages) {
            when (m) {
                is ConversationMessage.User -> {
                    if (m.imageBase64Jpeg != null) {
                        msgArray.put(JSONObject().apply {
                            put("role", "user")
                            put("content", JSONArray().apply {
                                put(JSONObject().put("type", "text").put("text", m.text))
                                put(JSONObject().apply {
                                    put("type", "image_url")
                                    put("image_url", JSONObject().put("url", "data:image/jpeg;base64,${m.imageBase64Jpeg}"))
                                })
                            })
                        })
                    } else {
                        msgArray.put(JSONObject().put("role", "user").put("content", m.text))
                    }
                }
                is ConversationMessage.Assistant -> {
                    msgArray.put(JSONObject().apply {
                        put("role", "assistant")
                        if (m.text.isNotBlank()) {
                            put("content", m.text)
                        } else if (m.toolCalls.isEmpty()) {
                            put("content", "")
                        }
                        if (m.toolCalls.isNotEmpty()) {
                            put("tool_calls", JSONArray().apply {
                                for (tc in m.toolCalls) {
                                    put(JSONObject().apply {
                                        put("id", tc.id)
                                        put("type", "function")
                                        if (tc.extraContent != null) {
                                            put("extra_content", tc.extraContent)
                                        }
                                        put("function", JSONObject().apply {
                                            put("name", tc.name)
                                            put("arguments", tc.arguments.toString())
                                        })
                                    })
                                }
                            })
                        }
                    })
                }
                is ConversationMessage.ToolResults -> {
                    val images = mutableListOf<String>()
                    for (r in m.results) {
                        msgArray.put(JSONObject().apply {
                            put("role", "tool")
                            put("tool_call_id", r.toolCallId)
                            put("name", r.toolName)
                            put("content", r.text)
                        })
                        if (r.imageBase64Jpeg != null) {
                            images.add(r.imageBase64Jpeg)
                        }
                    }
                    // OpenAI Chat Completions tool messages are text-only, so attach captured images as a follow-up user vision block.
                    if (images.isNotEmpty()) {
                        msgArray.put(JSONObject().apply {
                            put("role", "user")
                            put("content", JSONArray().apply {
                                put(JSONObject().put("type", "text").put("text", "Screenshot(s) returned by the previous tool call:"))
                                for (img in images) {
                                    put(JSONObject().apply {
                                        put("type", "image_url")
                                        put("image_url", JSONObject().put("url", "data:image/jpeg;base64,$img"))
                                    })
                                }
                            })
                        })
                    }
                }
            }
        }

        val body = JSONObject().apply {
            put("model", settings.model)
            put("messages", msgArray)
            if (tools.isNotEmpty()) {
                put("tools", JSONArray().apply {
                    for (t in tools) {
                        put(JSONObject().apply {
                            put("type", "function")
                            put("function", JSONObject().apply {
                                put("name", t.name)
                                put("description", t.description)
                                val props = t.parametersSchema.optJSONObject("properties")
                                if (props != null && props.length() > 0) {
                                    put("parameters", t.parametersSchema)
                                }
                            })
                        })
                    }
                })
            }
        }

        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${settings.apiKey}")
            .post(body.toString().toRequestBody(jsonMediaType))
            .build()

        client.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IllegalStateException("OpenAI-compat HTTP ${resp.code}: ${raw.take(400)}")
            }
            val json = JSONObject(raw)
            val choice = json.getJSONArray("choices").getJSONObject(0)
            val msg = choice.getJSONObject("message")
            val text = if (msg.isNull("content")) "" else msg.optString("content", "")
            val toolCalls = mutableListOf<ToolCall>()
            val rawCalls = msg.optJSONArray("tool_calls")
            if (rawCalls != null) {
                for (i in 0 until rawCalls.length()) {
                    val tc = rawCalls.getJSONObject(i)
                    val fn = tc.getJSONObject("function")
                    val argStr = fn.optString("arguments", "{}").ifBlank { "{}" }
                    val argJson = runCatching { JSONObject(argStr) }.getOrDefault(JSONObject())
                    toolCalls.add(
                        ToolCall(
                            id = tc.optString("id"),
                            name = fn.optString("name"),
                            arguments = argJson,
                            extraContent = tc.optJSONObject("extra_content"),
                        )
                    )
                }
            }
            return LlmResponse(
                text = text.trim(),
                toolCalls = toolCalls,
                stopReason = choice.optString("finish_reason").takeIf { it.isNotBlank() },
            )
        }
    }
}

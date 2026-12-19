package jp.espresso3389.methings.agent

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

data class ChatSessionSummary(
    val id: String,
    val title: String,
    val updatedAtMs: Long,
    val messageCount: Int,
    val lastCliId: String?,
    val lastModel: String?,
)

data class ActiveRunSnapshot(
    val runId: String,
    val sessionId: String,
    val cliId: String,
    val senderLabel: String,
    val streamEntryId: Long? = null,
    val emittedAssistant: Boolean = false,
    val startedAtMs: Long = System.currentTimeMillis(),
)

data class ChatSessionData(
    val id: String = UUID.randomUUID().toString().take(8),
    val title: String = "New Chat",
    val updatedAtMs: Long = System.currentTimeMillis(),
    val entries: List<ChatEntry> = emptyList(),
    val messages: List<ConversationMessage> = emptyList(),
    val cliSessionIds: Map<String, String> = emptyMap(),
    val lastCliId: String? = null,
    val lastModel: String? = null,
    val handoffContext: String? = null,
)

/**
 * Multi-session JSON persistence + export/import serializer under filesDir/sessions/.
 */
class SessionStore internal constructor(
    private val dir: File,
    private val readActiveId: () -> String?,
    private val saveActiveId: (String) -> Unit,
) {
    constructor(context: Context) : this(
        File(context.filesDir, "sessions").apply { mkdirs() },
        { context.getSharedPreferences("methings_v2_sessions", Context.MODE_PRIVATE).getString("active_session_id", null) },
        { id -> context.getSharedPreferences("methings_v2_sessions", Context.MODE_PRIVATE)
            .edit().putString("active_session_id", id).apply() },
    )

    companion object {
        private const val ACTIVE_RUN_FILE = "active_run.state"
        const val ACTIVE_RUN_TTL_MS = 15L * 60L * 1000L

        fun serializeSession(session: ChatSessionData): String {
            val root = JSONObject().apply {
                put("schema", "methings.session.v1")
                put("id", session.id)
                put("title", session.title)
                put("updatedAtMs", session.updatedAtMs)
                if (session.lastCliId != null) put("lastCliId", session.lastCliId)
                if (session.lastModel != null) put("lastModel", session.lastModel)
                if (!session.handoffContext.isNullOrBlank()) put("handoffContext", session.handoffContext)
                if (session.cliSessionIds.isNotEmpty()) {
                    put("cliSessionIds", JSONObject().apply {
                        for ((k, v) in session.cliSessionIds) put(k, v)
                    })
                }
                put("entries", JSONArray().apply {
                    for (e in session.entries) {
                        put(JSONObject().apply {
                            put("id", e.id)
                            put("role", e.role.name)
                            put("createdAtMs", e.createdAtMs)
                            put("durationMs", e.durationMs)
                            if (e.sender != null) put("sender", e.sender)
                            if (e.title != null) put("title", e.title)
                            put("text", e.text)
                            if (e.imageBase64Jpeg != null) put("imageBase64Jpeg", e.imageBase64Jpeg)
                            if (e.attachmentName != null) put("attachmentName", e.attachmentName)
                            if (e.slamX != null) put("slamX", e.slamX)
                            if (e.slamY != null) put("slamY", e.slamY)
                            if (e.slamYawDeg != null) put("slamYawDeg", e.slamYawDeg)
                            if (e.slamKeyframeId != null) put("slamKeyframeId", e.slamKeyframeId)
                        })
                    }
                })
                put("messages", JSONArray().apply {
                    for (m in session.messages) {
                        when (m) {
                            is ConversationMessage.User -> put(JSONObject().apply {
                                put("type", "user")
                                put("text", m.text)
                                if (m.imageBase64Jpeg != null) put("imageBase64Jpeg", m.imageBase64Jpeg)
                            })
                            is ConversationMessage.Assistant -> put(JSONObject().apply {
                                put("type", "assistant")
                                put("text", m.text)
                                put("toolCalls", JSONArray().apply {
                                    for (tc in m.toolCalls) {
                                        put(JSONObject().apply {
                                            put("id", tc.id)
                                            put("name", tc.name)
                                            put("arguments", tc.arguments)
                                            if (tc.extraContent != null) put("extraContent", tc.extraContent)
                                        })
                                    }
                                })
                            })
                            is ConversationMessage.ToolResults -> put(JSONObject().apply {
                                put("type", "tool_results")
                                put("results", JSONArray().apply {
                                    for (r in m.results) {
                                        put(JSONObject().apply {
                                            put("toolCallId", r.toolCallId)
                                            put("toolName", r.toolName)
                                            put("text", r.text)
                                            if (r.imageBase64Jpeg != null) put("imageBase64Jpeg", r.imageBase64Jpeg)
                                            put("isError", r.isError)
                                        })
                                    }
                                })
                            })
                        }
                    }
                })
            }
            return root.toString(2)
        }

        fun deserializeSession(jsonText: String, forceNewId: Boolean = false): ChatSessionData {
            val root = JSONObject(jsonText)
            val id = if (forceNewId) UUID.randomUUID().toString().take(8)
            else root.optString("id").ifBlank { UUID.randomUUID().toString().take(8) }
            val title = root.optString("title", "Imported Chat").ifBlank { "Imported Chat" }
            val updatedAtMs = root.optLong("updatedAtMs", System.currentTimeMillis())

            val entries = mutableListOf<ChatEntry>()
            val eArr = root.optJSONArray("entries")
            if (eArr != null) {
                for (i in 0 until eArr.length()) {
                    val o = eArr.getJSONObject(i)
                    val role = runCatching { ChatRole.valueOf(o.getString("role")) }.getOrDefault(ChatRole.ASSISTANT)
                    entries.add(
                        ChatEntry(
                            id = o.optLong("id", System.nanoTime() + i),
                            role = role,
                            createdAtMs = o.optLong("createdAtMs", 0).takeIf { it > 0 },
                            durationMs = o.optLong("durationMs", -1).takeIf { it >= 0 },
                            sender = o.optString("sender").takeIf { it.isNotEmpty() },
                            title = o.optString("title").takeIf { it.isNotEmpty() },
                            text = o.optString("text", ""),
                            imageBase64Jpeg = o.optString("imageBase64Jpeg").takeIf { it.isNotEmpty() },
                            attachmentName = o.optString("attachmentName").takeIf { it.isNotEmpty() },
                            slamX = if (o.has("slamX")) o.optDouble("slamX") else null,
                            slamY = if (o.has("slamY")) o.optDouble("slamY") else null,
                            slamYawDeg = if (o.has("slamYawDeg")) o.optDouble("slamYawDeg") else null,
                            slamKeyframeId = o.optString("slamKeyframeId").takeIf { it.isNotEmpty() },
                        )
                    )
                }
            }

            val messages = mutableListOf<ConversationMessage>()
            val mArr = root.optJSONArray("messages")
            if (mArr != null) {
                for (i in 0 until mArr.length()) {
                    val o = mArr.getJSONObject(i)
                    when (o.optString("type")) {
                        "user" -> messages.add(
                            ConversationMessage.User(
                                text = o.optString("text", ""),
                                imageBase64Jpeg = o.optString("imageBase64Jpeg").takeIf { it.isNotEmpty() },
                            )
                        )
                        "assistant" -> {
                            val tcs = mutableListOf<ToolCall>()
                            val tcArr = o.optJSONArray("toolCalls")
                            if (tcArr != null) {
                                for (j in 0 until tcArr.length()) {
                                    val tc = tcArr.getJSONObject(j)
                                    tcs.add(
                                        ToolCall(
                                            id = tc.optString("id"),
                                            name = tc.optString("name"),
                                            arguments = tc.optJSONObject("arguments") ?: JSONObject(),
                                            extraContent = tc.optJSONObject("extraContent"),
                                        )
                                    )
                                }
                            }
                            messages.add(ConversationMessage.Assistant(o.optString("text", ""), tcs))
                        }
                        "tool_results" -> {
                            val resList = mutableListOf<ToolResult>()
                            val rArr = o.optJSONArray("results")
                            if (rArr != null) {
                                for (j in 0 until rArr.length()) {
                                    val r = rArr.getJSONObject(j)
                                    resList.add(
                                        ToolResult(
                                            toolCallId = r.optString("toolCallId"),
                                            toolName = r.optString("toolName"),
                                            text = r.optString("text", ""),
                                            imageBase64Jpeg = r.optString("imageBase64Jpeg").takeIf { it.isNotEmpty() },
                                            isError = r.optBoolean("isError", false),
                                        )
                                    )
                                }
                            }
                            messages.add(ConversationMessage.ToolResults(resList))
                        }
                    }
                }
            }

            val cliSessionIds = mutableMapOf<String, String>()
            val cliSessObj = root.optJSONObject("cliSessionIds")
            if (cliSessObj != null) {
                val keys = cliSessObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = cliSessObj.optString(k, "").trim()
                    if (v.isNotEmpty()) cliSessionIds[k] = v
                }
            }

            val lastCliId = if (root.has("lastCliId")) root.optString("lastCliId").takeIf { it.isNotBlank() } else null
            val lastModel = if (root.has("lastModel")) root.optString("lastModel") else null
            val handoffContext = if (root.has("handoffContext")) root.optString("handoffContext").takeIf { it.isNotBlank() } else null

            return ChatSessionData(
                id = id,
                title = title,
                updatedAtMs = updatedAtMs,
                entries = entries,
                messages = messages,
                cliSessionIds = cliSessionIds,
                lastCliId = lastCliId,
                lastModel = lastModel,
                handoffContext = handoffContext,
            )
        }
    }

    fun getLastActiveSessionId(): String? = readActiveId()

    fun setLastActiveSessionId(id: String) = saveActiveId(id)

    private val summaries by lazy { readSummaries().associateBy { it.id }.toMutableMap() }

    @Synchronized
    fun listSummaries() = summaries.values.sortedByDescending { it.updatedAtMs }

    private fun readSummaries(): List<ChatSessionSummary> {
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".json") }.orEmpty()
        return files.mapNotNull { f ->
            runCatching {
                val root = JSONObject(f.readText())
                val id = root.optString("id").ifBlank { f.nameWithoutExtension }
                val title = root.optString("title", "New Chat")
                val updatedAt = root.optLong("updatedAtMs", f.lastModified())
                val count = root.optJSONArray("entries")?.length() ?: 0
                ChatSessionSummary(id, title, updatedAt, count,
                    root.optString("lastCliId").ifBlank { null },
                    if (root.has("lastModel")) root.optString("lastModel") else null)
            }.getOrNull()
        }
    }

    fun loadSession(id: String): ChatSessionData? {
        val f = fileFor(id)
        if (!f.exists()) return null
        return runCatching { deserializeSession(f.readText(), forceNewId = false) }.getOrNull()
    }

    @Synchronized
    fun saveSession(session: ChatSessionData) {
        val f = fileFor(session.id)
        val tmp = File(dir, "${f.name}.tmp")
        try {
            tmp.outputStream().use {
                it.write(serializeSession(session).toByteArray())
                it.fd.sync()
            }
            Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            tmp.delete()
        }
        summaries[session.id] = ChatSessionSummary(session.id, session.title, session.updatedAtMs,
            session.entries.size, session.lastCliId, session.lastModel)
    }

    @Synchronized
    fun deleteSession(id: String) {
        val file = fileFor(id)
        check(!file.exists() || file.delete()) { "Could not delete session" }
        summaries.remove(id)
    }

    fun exportSessionJson(id: String): String? {
        val f = fileFor(id)
        return if (f.exists()) f.readText() else null
    }

    fun importSessionJson(jsonText: String): ChatSessionData {
        val imported = deserializeSession(jsonText, forceNewId = true)
            .copy(updatedAtMs = System.currentTimeMillis())
        saveSession(imported)
        return imported
    }

    private val activeRunFile: File get() = File(dir, ACTIVE_RUN_FILE)

    private fun snapshotToJson(snapshot: ActiveRunSnapshot): JSONObject = JSONObject().apply {
        put("runId", snapshot.runId)
        put("sessionId", snapshot.sessionId)
        put("cliId", snapshot.cliId)
        put("senderLabel", snapshot.senderLabel)
        if (snapshot.streamEntryId != null) put("streamEntryId", snapshot.streamEntryId)
        put("emittedAssistant", snapshot.emittedAssistant)
        put("startedAtMs", snapshot.startedAtMs)
    }

    private fun parseSnapshot(obj: JSONObject): ActiveRunSnapshot? {
        val runId = obj.optString("runId", "").trim()
        val sessionId = obj.optString("sessionId", "").trim()
        val cliId = obj.optString("cliId", "").trim()
        if (runId.isEmpty() || sessionId.isEmpty()) return null
        return ActiveRunSnapshot(
            runId = runId,
            sessionId = sessionId,
            cliId = cliId,
            senderLabel = obj.optString("senderLabel", "Assistant").ifBlank { "Assistant" },
            streamEntryId = if (obj.has("streamEntryId") && !obj.isNull("streamEntryId")) obj.optLong("streamEntryId") else null,
            emittedAssistant = obj.optBoolean("emittedAssistant", false),
            startedAtMs = obj.optLong("startedAtMs", 0L),
        )
    }

    @Synchronized
    fun saveActiveRun(snapshot: ActiveRunSnapshot) {
        val obj = snapshotToJson(snapshot)
        val f = activeRunFile
        val tmp = File(dir, "${f.name}.tmp")
        try {
            tmp.outputStream().use {
                it.write(obj.toString().toByteArray(Charsets.UTF_8))
                it.fd.sync()
            }
            Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            tmp.delete()
        }
    }

    @Synchronized
    fun saveActiveRuns(snapshots: List<ActiveRunSnapshot>) {
        if (snapshots.isEmpty()) {
            clearActiveRun()
            return
        }
        val root = JSONObject().apply {
            put("runs", JSONArray().apply {
                for (snap in snapshots) put(snapshotToJson(snap))
            })
        }
        val f = activeRunFile
        val tmp = File(dir, "${f.name}.tmp")
        try {
            tmp.outputStream().use {
                it.write(root.toString().toByteArray(Charsets.UTF_8))
                it.fd.sync()
            }
            Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            tmp.delete()
        }
    }

    @Synchronized
    fun loadActiveRuns(maxAgeMs: Long = ACTIVE_RUN_TTL_MS, nowMs: Long = System.currentTimeMillis()): List<ActiveRunSnapshot> {
        val f = activeRunFile
        if (!f.exists()) return emptyList()
        val parsed = runCatching {
            val obj = JSONObject(f.readText(Charsets.UTF_8))
            val arr = obj.optJSONArray("runs")
            if (arr != null) {
                buildList {
                    for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i) ?: continue
                        parseSnapshot(item)?.let { add(it) }
                    }
                }
            } else {
                listOfNotNull(parseSnapshot(obj))
            }
        }.getOrDefault(emptyList())
        val valid = parsed.filter { it.startedAtMs > 0L && (nowMs - it.startedAtMs) <= maxAgeMs }
        if (valid.isEmpty()) {
            runCatching { f.delete() }
        }
        return valid
    }

    @Synchronized
    fun loadActiveRun(maxAgeMs: Long = ACTIVE_RUN_TTL_MS, nowMs: Long = System.currentTimeMillis()): ActiveRunSnapshot? {
        return loadActiveRuns(maxAgeMs, nowMs).firstOrNull()
    }

    @Synchronized
    fun clearActiveRun() {
        runCatching { activeRunFile.delete() }
    }

    private fun fileFor(id: String): File {
        val safe = id.replace(Regex("[^a-zA-Z0-9_-]"), "_")
        return File(dir, "$safe.json")
    }
}

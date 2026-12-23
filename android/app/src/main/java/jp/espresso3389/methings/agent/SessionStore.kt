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
 *
 * Large images live next to the JSON in images/<session>/ so that opening a chat or appending one entry
 * does not have to parse and rewrite megabytes of base64. Exports stay self-contained.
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

        private const val MIN_EXTERNAL_IMAGE_CHARS = 8 * 1024
        private val IMAGE_REF = Regex("[0-9a-f]{64}\\.b64")
        private const val CACHE_MAX_CHARS = 24L * 1024 * 1024

        private fun JSONObject.putImage(image: String?, externalize: ((String) -> String?)?) {
            if (image == null) return
            val ref = if (image.length >= MIN_EXTERNAL_IMAGE_CHARS) externalize?.invoke(image) else null
            if (ref != null) put("imageRef", ref) else put("imageBase64Jpeg", image)
        }

        private fun JSONObject.readImage(resolve: ((String) -> String?)?): String? {
            val ref = optString("imageRef")
            if (ref.isNotEmpty()) return resolve?.invoke(ref)
            return optString("imageBase64Jpeg").takeIf { it.isNotEmpty() }
        }

        /** [externalize] stores an image elsewhere and returns its reference, or null to keep it inline. */
        fun serializeSession(session: ChatSessionData, externalize: ((String) -> String?)? = null): String {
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
                            putImage(e.imageBase64Jpeg, externalize)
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
                                putImage(m.imageBase64Jpeg, externalize)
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
                                            putImage(r.imageBase64Jpeg, externalize)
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

        fun deserializeSession(
            jsonText: String,
            forceNewId: Boolean = false,
            resolveImage: ((String) -> String?)? = null,
        ): ChatSessionData {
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
                            imageBase64Jpeg = o.readImage(resolveImage),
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
                                imageBase64Jpeg = o.readImage(resolveImage),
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
                                            imageBase64Jpeg = r.readImage(resolveImage),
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

    // Recently used sessions, least recent first. Everything written goes through saveSession(), so this never goes stale.
    private val cache = LinkedHashMap<String, ChatSessionData>(8, 0.75f, true)
    private val imageRefs = java.util.WeakHashMap<String, String>()

    @Synchronized
    fun loadSession(id: String): ChatSessionData? =
        cache[id] ?: readSession(id)?.also { remember(it) }

    /** Reads a session without displacing the recently opened ones, e.g. while searching all of them. */
    @Synchronized
    fun peekSession(id: String): ChatSessionData? = cache[id] ?: readSession(id)

    private fun readSession(id: String): ChatSessionData? {
        val f = fileFor(id)
        if (!f.exists()) return null
        val images = imageDirFor(id)
        return runCatching {
            deserializeSession(f.readText(), forceNewId = false) { ref -> readImageFile(images, ref) }
        }.getOrNull()
    }

    private fun remember(session: ChatSessionData) {
        cache[session.id] = session
        var total = cache.values.sumOf { it.weightChars() }
        val oldest = cache.entries.iterator()
        while (total > CACHE_MAX_CHARS && oldest.hasNext()) {
            total -= oldest.next().value.weightChars()
            oldest.remove()
        }
    }

    private fun ChatSessionData.weightChars(): Long =
        entries.sumOf { it.text.length.toLong() + (it.imageBase64Jpeg?.length ?: 0) } +
            messages.sumOf { m ->
                when (m) {
                    is ConversationMessage.User -> m.text.length.toLong() + (m.imageBase64Jpeg?.length ?: 0)
                    is ConversationMessage.Assistant -> m.text.length.toLong()
                    is ConversationMessage.ToolResults ->
                        m.results.sumOf { it.text.length.toLong() + (it.imageBase64Jpeg?.length ?: 0) }
                }
            }

    @Synchronized
    fun saveSession(session: ChatSessionData) {
        val images = imageDirFor(session.id)
        val used = mutableSetOf<String>()
        // A failed image write falls back to the inline form, so the picture is never lost.
        val json = serializeSession(session) { image ->
            runCatching { writeImageFile(images, image) }.getOrNull()?.also { used += it }
        }
        writeAtomically(fileFor(session.id), json)
        images.listFiles()?.forEach { if (it.name !in used) it.delete() }
        summaries[session.id] = ChatSessionSummary(session.id, session.title, session.updatedAtMs,
            session.entries.size, session.lastCliId, session.lastModel)
        remember(session)
    }

    private fun writeAtomically(target: File, text: String) {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        try {
            tmp.outputStream().use {
                it.write(text.toByteArray())
                it.fd.sync()
            }
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            tmp.delete()
        }
    }

    private fun writeImageFile(images: File, image: String): String {
        val ref = imageRefs.getOrPut(image) {
            java.security.MessageDigest.getInstance("SHA-256").digest(image.toByteArray())
                .joinToString("") { "%02x".format(it) } + ".b64"
        }
        val file = File(images, ref)
        if (file.length() != image.length.toLong()) {
            images.mkdirs()
            writeAtomically(file, image)
        }
        return ref
    }

    private fun readImageFile(images: File, ref: String): String? {
        if (!IMAGE_REF.matches(ref)) return null
        return runCatching { File(images, ref).readText() }.getOrNull()?.also { imageRefs[it] = ref }
    }

    /** Moves images out of session files written by older versions. Slow for big chats, so call it off the main thread. */
    fun externalizeInlineImages() {
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".json") && f.length() > MIN_EXTERNAL_IMAGE_CHARS }
        for (f in files.orEmpty()) {
            runCatching {
                synchronized(this) {
                    val text = f.readText()
                    if ("\"imageBase64Jpeg\"" in text) {
                        val session = deserializeSession(text) { ref -> readImageFile(imageDirFor(f.nameWithoutExtension), ref) }
                        val cached = cache.containsKey(session.id)
                        if (fileFor(session.id) == f && session.hasExternalizableImage()) {
                            saveSession(session)
                            if (!cached) cache.remove(session.id)
                        }
                    }
                }
            }
        }
    }

    private fun ChatSessionData.hasExternalizableImage(): Boolean {
        fun big(image: String?) = image != null && image.length >= MIN_EXTERNAL_IMAGE_CHARS
        return entries.any { big(it.imageBase64Jpeg) } || messages.any { m ->
            when (m) {
                is ConversationMessage.User -> big(m.imageBase64Jpeg)
                is ConversationMessage.Assistant -> false
                is ConversationMessage.ToolResults -> m.results.any { big(it.imageBase64Jpeg) }
            }
        }
    }

    @Synchronized
    fun deleteSession(id: String) {
        val file = fileFor(id)
        check(!file.exists() || file.delete()) { "Could not delete session" }
        imageDirFor(id).deleteRecursively()
        summaries.remove(id)
        cache.remove(id)
    }

    fun exportSessionJson(id: String): String? = peekSession(id)?.let { serializeSession(it) }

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

    private fun safeName(id: String) = id.replace(Regex("[^a-zA-Z0-9_-]"), "_")

    private fun fileFor(id: String) = File(dir, "${safeName(id)}.json")

    private fun imageDirFor(id: String) = File(File(dir, "images"), safeName(id))
}

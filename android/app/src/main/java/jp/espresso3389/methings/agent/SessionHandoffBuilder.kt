package jp.espresso3389.methings.agent

import org.json.JSONArray
import org.json.JSONObject

data class HandoffArtifact(
    val kind: String, // "app" | "file"
    val id: String = "",
    val name: String = "",
    val path: String = "",
    val title: String = "",
    val packaged: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("kind", kind)
        if (id.isNotEmpty()) put("id", id)
        if (name.isNotEmpty()) put("name", name)
        if (path.isNotEmpty()) put("path", path)
        put("title", title.ifBlank { name.ifBlank { id } })
        if (packaged) put("packaged", true)
    }
}

data class SessionHandoffPreview(
    val sessionId: String,
    val title: String,
    val entryCount: Int,
    val sourceDeviceName: String,
    val sourceHandle: String,
    val sourceBackend: String,
    val artifacts: List<HandoffArtifact>,
    val summaryText: String,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("ok", true)
        put("session_id", sessionId)
        put("title", title)
        put("entry_count", entryCount)
        put("source_device_name", sourceDeviceName)
        put("source_handle", sourceHandle)
        put("source_backend", sourceBackend)
        put("artifacts", JSONArray().apply { artifacts.forEach { put(it.toJson()) } })
        put("preview_brief", summaryText)
    }
}

object SessionHandoffBuilder {

    private val MEDIA_MARKER_RE = Regex("""\[\[MEDIA_ATTACHMENT:\{[^\n]+\}\]\]""")

    fun extractArtifacts(entries: List<ChatEntry>, maxItems: Int = 12): List<HandoffArtifact> {
        val out = mutableListOf<HandoffArtifact>()
        val seenKeys = HashSet<String>()
        for (e in entries.asReversed()) {
            if (out.size >= maxItems) break
            if (e.role != ChatRole.TOOL) continue
            val t = e.text.trim()
            if (!t.startsWith("{")) continue
            val j = runCatching { JSONObject(t) }.getOrNull() ?: continue
            if (j.optBoolean("app_card", false)) {
                val id = j.optString("id", "").trim()
                if (id.isNotEmpty()) {
                    val isPackaged = j.optBoolean("packaged", false)
                    val appTitle = j.optString("title", id).ifBlank { id }
                    if (seenKeys.add("app:$id")) {
                        out.add(
                            HandoffArtifact(
                                kind = "app",
                                id = id,
                                title = appTitle,
                                packaged = isPackaged,
                            )
                        )
                    } else if (isPackaged) {
                        val idx = out.indexOfFirst { it.kind == "app" && it.id == id }
                        if (idx >= 0 && !out[idx].packaged) {
                            out[idx] = out[idx].copy(packaged = true)
                        }
                    }
                }
            } else if (j.optBoolean("file_card", false)) {
                val url = j.optString("url", "").trim()
                val fn = j.optString("filename", "").trim()
                if (url.startsWith("/files/") && fn.isNotEmpty() && seenKeys.add("file:$url")) {
                    out.add(
                        HandoffArtifact(
                            kind = "file",
                            name = fn,
                            path = url,
                            title = fn,
                        )
                    )
                }
            }
        }
        return out
    }

    internal fun cleanDisplayText(raw: String, maxLen: Int): String {
        val cleaned = raw.replace(MEDIA_MARKER_RE, "")
            .replace(Regex("""\n{3,}"""), "\n\n")
            .trim()
        return if (cleaned.length <= maxLen) cleaned else cleaned.take(maxLen).trimEnd() + "..."
    }

    fun buildStructuredDigest(
        session: ChatSessionData,
        sourceDeviceName: String,
        sourceHandle: String,
        sourceBackend: String,
        maxTailTurns: Int = 10,
        maxChars: Int = 5_500,
    ): SessionHandoffPreview {
        val artifacts = extractArtifacts(session.entries)
        val convTurns = session.entries.filter {
            (it.role == ChatRole.USER || it.role == ChatRole.ASSISTANT) && it.text.isNotBlank()
        }
        val firstUser = convTurns.firstOrNull { it.role == ChatRole.USER }
        val tail = convTurns.takeLast(maxTailTurns)
        val omittedCount = (convTurns.size - tail.size).coerceAtLeast(0)

        val sb = StringBuilder()
        sb.appendLine("### Source Session")
        sb.appendLine("- Device: $sourceDeviceName (@$sourceHandle, $sourceBackend)")
        sb.appendLine("- Session: \"${session.title}\" (id: ${session.id}, ${convTurns.size} turns)")
        if (firstUser != null && (omittedCount > 0 || tail.firstOrNull()?.id != firstUser.id)) {
            sb.appendLine()
            sb.appendLine("### Original Request")
            sb.appendLine(cleanDisplayText(firstUser.text, 500))
        }
        if (artifacts.isNotEmpty()) {
            sb.appendLine()
            sb.appendLine("### Artifacts Mentioned / Created on Source Device")
            for (a in artifacts) {
                val label = if (a.kind == "app") "App `${a.id}` (${a.title})" else "File `${a.name}` (${a.path})"
                sb.appendLine("- $label")
            }
        }
        if (tail.isNotEmpty()) {
            sb.appendLine()
            if (omittedCount > 0) {
                sb.appendLine("### Recent Conversation ($omittedCount earlier turns omitted)")
            } else {
                sb.appendLine("### Conversation")
            }
            val perTurnLimit = if (tail.size > 6) 450 else 800
            for (t in tail) {
                val roleLabel = if (t.role == ChatRole.USER) "User" else (t.sender?.ifBlank { "Assistant" } ?: "Assistant")
                sb.appendLine("**$roleLabel**: ${cleanDisplayText(t.text, perTurnLimit)}")
                if (sb.length >= maxChars) break
            }
        }
        val finalSummary = sb.toString().trim().let {
            if (it.length <= maxChars) it else it.take(maxChars).trimEnd() + "\n...(truncated)"
        }
        return SessionHandoffPreview(
            sessionId = session.id,
            title = session.title,
            entryCount = session.entries.size,
            sourceDeviceName = sourceDeviceName,
            sourceHandle = sourceHandle,
            sourceBackend = sourceBackend,
            artifacts = artifacts,
            summaryText = finalSummary,
        )
    }

    fun buildAiSummaryPrompt(
        preview: SessionHandoffPreview,
        session: ChatSessionData,
    ): String {
        val transcript = session.entries
            .filter { it.role == ChatRole.USER || it.role == ChatRole.ASSISTANT }
            .takeLast(30)
            .joinToString("\n\n") { e ->
                val who = if (e.role == ChatRole.USER) "USER" else "ASSISTANT"
                "[$who] ${cleanDisplayText(e.text, 700)}"
            }
            .take(12_000)

        return buildString {
            appendLine("Summarize the following chat session into a concise cross-device handoff brief so an AI agent on a DIFFERENT Android phone can seamlessly continue the work.")
            appendLine("Write the summary in the same language as the user's messages. Use concise bullet points under:")
            appendLine("1. Goal / Context")
            appendLine("2. Progress & Key Decisions")
            appendLine("3. Open Tasks / Next Steps")
            appendLine("4. Environment/Hardware Notes (note anything specific to ${preview.sourceDeviceName} / ${preview.sourceBackend})")
            appendLine("Do NOT call any tools. Reply with ONLY the concise handoff brief (under 1500 characters).")
            appendLine()
            appendLine("Source device: ${preview.sourceDeviceName} (@${preview.sourceHandle}, ${preview.sourceBackend})")
            appendLine("Session title: ${preview.title}")
            appendLine()
            appendLine("Transcript:")
            appendLine(transcript)
        }
    }

    fun buildReceivingAgentContext(
        sourceDeviceName: String,
        sourceHandle: String,
        sourceBackend: String,
        sourceSessionId: String,
        sourceTitle: String,
        targetDeviceName: String,
        targetHandle: String,
        targetBackend: String,
        summary: String,
        transferredItems: List<String> = emptyList(),
    ): String = buildString {
        appendLine("[Cross-Device Session Handoff]")
        appendLine("This is a NEW session on **$targetDeviceName** (@$targetHandle, backend: $targetBackend), explicitly handed off from **$sourceDeviceName** (@$sourceHandle, backend: $sourceBackend, original session: \"$sourceTitle\" / id: $sourceSessionId).")
        appendLine("Important cross-device rules:")
        appendLine("- You are now running on @$targetHandle ($targetBackend), NOT @$sourceHandle. Do NOT assume local file paths, running processes, port numbers, installed CLI/packages, or USB/camera hardware from @$sourceHandle exist locally unless verified on this device.")
        appendLine("- If you need files, apps, or hardware located on the original device, you can reach it over me.me using `peer_tool(\"@$sourceHandle\", ...)` or `peer_chat(\"@$sourceHandle\", ...)`.")
        if (transferredItems.isNotEmpty()) {
            appendLine("- The following artifacts were transferred together with this handoff:")
            transferredItems.forEach { appendLine("  - $it") }
        }
        appendLine()
        appendLine("## Handoff Summary")
        appendLine(summary.trim())
    }.trim()
}

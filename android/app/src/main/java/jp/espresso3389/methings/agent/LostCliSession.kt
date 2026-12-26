package jp.espresso3389.methings.agent

/**
 * Recovery for a chat whose CLI-side session is gone (Linux environment reinstalled, CLI history cleaned,
 * chat restored on another install). Every CLI refuses such a resume before it does any work, so the turn
 * can safely be sent again as a new CLI session.
 */
internal object LostCliSession {
    /** True only for the messages Claude Code, Codex and Antigravity print when the session to resume is unknown. */
    fun isReportedBy(stderrTail: String, resumedId: String): Boolean {
        if (resumedId.isBlank()) return false
        // Claude Code rejects an id that is not a UUID without looking it up.
        if (stderrTail.contains("--resume requires a valid session ID")) return true
        if (!stderrTail.contains(resumedId)) return false
        return stderrTail.contains("No conversation found with session ID") || // Claude Code
            stderrTail.contains("no rollout found for thread id") || // Codex
            Regex("""conversation ['"]?${Regex.escape(resumedId)}['"]? not found""").containsMatchIn(stderrTail) // Antigravity
    }

    /** What was said in this chat before the message now being answered, newest turns kept first. */
    fun recap(entries: List<ChatEntry>, maxTurns: Int = 12, maxChars: Int = 6_000): String {
        val current = entries.indexOfLast { it.role == ChatRole.USER }
        val lines = ArrayDeque<String>()
        var budget = maxChars
        val earlier = entries.take(current.coerceAtLeast(0))
            .filter { (it.role == ChatRole.USER || it.role == ChatRole.ASSISTANT) && it.text.isNotBlank() }
        for (e in earlier.takeLast(maxTurns).asReversed()) {
            val who = if (e.role == ChatRole.USER) "User" else e.sender?.ifBlank { null } ?: "Assistant"
            val line = "**$who**: ${SessionHandoffBuilder.cleanDisplayText(e.text, 800)}"
            if (line.length > budget) break
            budget -= line.length
            lines.addFirst(line)
        }
        if (lines.isEmpty()) return ""
        return buildString {
            appendLine("[Earlier in This Chat]")
            appendLine("Your previous session for this chat could not be reopened, so this is a new session. Below are the latest turns, possibly shortened. If you need something that is not here, say so instead of guessing.")
            if (lines.size < earlier.size) appendLine("(${earlier.size - lines.size} earlier turns omitted)")
            appendLine()
            append(lines.joinToString("\n"))
        }
    }
}

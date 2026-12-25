package jp.espresso3389.methings.device

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.Base64

/**
 * libadb-android 3.1.1 sizes its OPEN message by UTF-16 length but writes UTF-8, so any non-ASCII
 * character overflows the buffer. Such commands travel as Base64 and are evaluated by the same shell.
 */
internal fun asciiShellCommand(command: String): String {
    if (command.all { it.code < 0x80 }) return command
    val encoded = Base64.getEncoder().encodeToString(command.toByteArray(Charsets.UTF_8))
    return "eval \"\$(echo $encoded | base64 -d)\""
}

/** Runs [command] and then prints [marker] with its exit code, so completion is visible in the output. */
internal fun wrapShellCommand(command: String, marker: String): String =
    "(${asciiShellCommand(command)}) 2>&1; printf '\\n$marker%d__\\n' \$?"

/** Collects shell output up to [maxBytes] and recognizes the exit marker even beyond that limit. */
internal class AdbShellOutput(private val marker: String, private val maxBytes: Int) {
    private val kept = ByteArrayOutputStream()
    private val trailer = Regex(Regex.escape(marker) + "(\\d+)__")
    private var tail = ""
    private var total = 0L

    /** Byte offset of the marker in the whole stream, which may lie beyond [maxBytes]. */
    @Volatile private var markerAt = Long.MAX_VALUE

    @Volatile var exitCode: Int? = null
        private set

    /**
     * Reads until the exit marker or end of stream. It must not wait for the end of stream alone:
     * libadb-android can miss a close that arrives while data is still queued, and then blocks forever.
     */
    fun readFrom(input: InputStream) {
        val buf = ByteArray(8192)
        while (exitCode == null) {
            val n = input.read(buf)
            if (n <= 0) return
            val room = maxBytes - kept.size()
            if (room > 0) kept.write(buf, 0, n.coerceAtMost(room))
            val seen = tail + String(buf, 0, n, Charsets.ISO_8859_1)
            tail = seen.takeLast(marker.length + 32)
            total += n
            val match = trailer.find(seen) ?: continue
            markerAt = total - seen.length + match.range.first // ISO-8859-1 maps one byte to one char.
            exitCode = match.groupValues[1].toIntOrNull()
        }
    }

    /** Output without the exit marker. */
    fun text(): String {
        val bytes = kept.toByteArray()
        val end = minOf(bytes.size.toLong(), markerAt).toInt()
        return String(bytes, 0, end, Charsets.UTF_8).trimEnd('\r', '\n')
    }
}

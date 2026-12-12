package jp.espresso3389.methings.device

// Hold incomplete sentences, fenced code and internal cards across CLI delta boundaries.
internal class VoiceStream {
    private var pending = ""
    private var inside = ""
    private var received = 0

    fun feed(delta: String, finished: Boolean = false): List<String> {
        received += delta.length
        check(received <= 256000) { "response_too_long" }
        pending += delta
        val chunks = mutableListOf<String>()
        fun emit(raw: String) {
            val text = raw.replace(Regex("[#*_`>|~]+|\\s+"), " ").trim()
            if (text.isNotEmpty()) chunks.add(text)
        }
        while (pending.isNotEmpty()) {
            if (inside.isNotEmpty()) {
                val end = pending.indexOf(inside)
                if (end == -1) {
                    pending = pending.takeLast(inside.length - 1)
                    break
                }
                pending = pending.drop(end + inside.length)
                inside = ""
                continue
            }
            val match = boundary.find(pending)
            if (match != null && match.range.first < 240) {
                val marker = match.value
                if (marker == "```" || marker == "[[") {
                    emit(pending.take(match.range.first))
                    inside = if (marker == "[[") "]]" else marker
                } else emit(pending.take(match.range.last + 1))
                pending = pending.drop(match.range.last + 1)
            } else if (pending.length > 242) {
                val cut = pending.lastIndexOf(' ', 240).takeIf { it > 80 }
                    ?: if (pending[239].isHighSurrogate()) 239 else 240
                emit(pending.take(cut))
                pending = pending.drop(cut)
            } else {
                if (finished) { emit(pending); pending = "" }
                break
            }
        }
        return chunks
    }

    private companion object {
        val boundary = Regex("""```|\[\[|[。！？!?\n]|\.(?=\s)""")
    }
}

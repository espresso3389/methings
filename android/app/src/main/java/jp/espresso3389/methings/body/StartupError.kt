package jp.espresso3389.methings.body

/** Describes an error for the agent that built this version: what went wrong and where, without the whole trace. */
internal object StartupError {
    private const val MAX_CAUSES = 4
    private const val MAX_MESSAGE = 200
    private const val TOP_FRAMES = 2
    private const val OWN_FRAMES = 5
    private const val OWN = "jp.espresso3389.methings."

    /** Messages are cut short, because some libraries quote the data they failed on. */
    fun describe(error: Throwable): String = generateSequence(error) { it.cause }.take(MAX_CAUSES)
        .joinToString("\nCaused by: ") { e ->
            val message = e.message?.lineSequence()?.firstOrNull().orEmpty()
            val short = if (message.length > MAX_MESSAGE) message.take(MAX_MESSAGE) + "..." else message
            val own = e.stackTrace.filter { it.className.startsWith(OWN) }.take(OWN_FRAMES)
            val frames = (e.stackTrace.take(TOP_FRAMES) + own).distinct()
            e.javaClass.name + (if (short.isEmpty()) "" else ": $short") + frames.joinToString("") { "\n  at $it" }
        }
}

package jp.espresso3389.methings.agent

import android.os.SystemClock
import org.json.JSONObject

// Accessed under the runner monitor. Parallel tools may finish out of order.
internal class CliToolTimes(private val now: () -> Long = SystemClock::elapsedRealtime) {
    private data class Start(val at: Long, val entryId: Long?)
    data class Timing(val elapsedMs: Long, val entryId: Long?)
    private val starts = mutableMapOf<String, Start>()

    fun start(id: String, entryId: Long? = null) {
        if (id.isNotBlank()) starts.putIfAbsent(id, Start(now(), entryId))
    }

    fun finish(id: String, event: JSONObject): Timing? {
        val start = starts.remove(id)
        val elapsed = event.optLong("duration_ms", -1).takeIf { it >= 0 }
            ?: start?.let { (now() - it.at).coerceAtLeast(0) }
            ?: return null
        return Timing(elapsed, start?.entryId)
    }

    fun clear() = starts.clear()
}

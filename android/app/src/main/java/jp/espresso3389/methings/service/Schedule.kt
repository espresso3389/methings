package jp.espresso3389.methings.service

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit
import org.json.JSONObject

/** When a 'time' trigger fires: once at [atMs], every [everyMinutes] counted from [atMs], or at [time] on [days]. */
data class Schedule(
    val atMs: Long = 0,
    val everyMinutes: Int = 0,
    val time: LocalTime? = null,
    val days: Set<DayOfWeek> = emptySet(),
) {
    val repeats get() = everyMinutes > 0 || time != null

    /** The first time after [now], or null if there is none. */
    fun next(now: Long, zone: ZoneId = ZoneId.systemDefault()): Long? {
        if (time != null) {
            val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
            return (0L..7L).map { today.plusDays(it) }.filter { it.dayOfWeek in days }
                .map { ZonedDateTime.of(it, time, zone).toInstant().toEpochMilli() }.firstOrNull { it > now }
        }
        if (atMs > now) return atMs
        if (everyMinutes == 0) return null
        val step = everyMinutes * 60_000L
        return atMs + ((now - atMs) / step + 1) * step
    }

    /** In the words of [parse]. */
    fun putInto(o: JSONObject, zone: ZoneId = ZoneId.systemDefault()) {
        if (time != null) {
            o.put("at", time.toString()).put("days", days.sorted().joinToString(",") { it.short })
            return
        }
        o.put("at", Instant.ofEpochMilli(atMs).atZone(zone).toLocalDateTime().truncatedTo(ChronoUnit.SECONDS).toString())
        if (everyMinutes > 0) o.put("every_minutes", everyMinutes)
    }

    companion object {
        /** Every run of the agent costs the user something, also while nobody looks. */
        const val MIN_EVERY = 15
        private const val YEAR_MIN = 366 * 24 * 60
        private val DayOfWeek.short get() = name.take(3).lowercase()
        private val CLOCK = Regex("""([01]?\d|2[0-3]):([0-5]\d)""")

        /** Throws IllegalArgumentException with a text for the agent. */
        fun parse(o: JSONObject, now: Long, zone: ZoneId = ZoneId.systemDefault()): Schedule {
            val at = o.optString("at", "").trim()
            val days = o.optString("days", "").trim().lowercase()
            val every = o.optInt("every_minutes", 0)
            val inMinutes = o.optInt("in_minutes", 0)
            require(at.isEmpty() || inMinutes == 0) { "Use either 'at' or 'in_minutes'" }
            require(days.isEmpty() || every == 0) { "Use either 'days' or 'every_minutes'" }
            require(every == 0 || every in MIN_EVERY..YEAR_MIN) { "'every_minutes' must be at least $MIN_EVERY" }
            require(inMinutes in 0..YEAR_MIN) { "'in_minutes' must be between 1 and $YEAR_MIN" }
            val clock = CLOCK.matchEntire(at)?.destructured?.let { (h, m) -> LocalTime.of(h.toInt(), m.toInt()) }
            if (days.isNotEmpty()) {
                require(clock != null) { "'days' needs 'at' as HH:MM" }
                return Schedule(time = clock, days = parseDays(days))
            }
            val start = when {
                inMinutes > 0 -> now + inMinutes * 60_000L
                clock != null -> Schedule(time = clock, days = DayOfWeek.entries.toSet()).next(now, zone)!!
                at.isNotEmpty() -> parseDate(at, zone)
                every > 0 -> now + every * 60_000L
                else -> throw IllegalArgumentException("A 'time' trigger needs 'at', 'in_minutes' or 'every_minutes'")
            }
            return Schedule(atMs = start, everyMinutes = every)
        }

        private fun parseDays(days: String): Set<DayOfWeek> = when (days) {
            "daily" -> DayOfWeek.entries.toSet()
            "weekdays" -> DayOfWeek.entries.filter { it < DayOfWeek.SATURDAY }.toSet()
            "weekends" -> setOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY)
            else -> days.split(',', ' ').filter { it.isNotBlank() }.map { d ->
                requireNotNull(DayOfWeek.entries.find { it.short == d.take(3) }) { "Unknown day '$d'. Use daily, weekdays, weekends or mon,tue,..." }
            }.toSet()
        }

        private fun parseDate(at: String, zone: ZoneId): Long {
            val s = at.replace(' ', 'T')
            return runCatching { OffsetDateTime.parse(s).toInstant() }
                .recoverCatching { LocalDateTime.parse(s).atZone(zone).toInstant() }
                .getOrElse { throw IllegalArgumentException("Cannot read 'at': use HH:MM or ${LocalDate.now(zone)}T15:05") }
                .toEpochMilli()
        }

        fun read(o: JSONObject, zone: ZoneId = ZoneId.systemDefault()): Schedule =
            parse(o, 0, zone).let { if (it.time == null && o.has("at_ms")) it.copy(atMs = o.getLong("at_ms")) else it }
    }
}

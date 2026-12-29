package jp.espresso3389.methings.service

import java.time.LocalDateTime
import java.time.ZoneId
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScheduleTest {
    private val tokyo = ZoneId.of("Asia/Tokyo")
    private fun ms(s: String, zone: ZoneId = tokyo) = LocalDateTime.parse(s).atZone(zone).toInstant().toEpochMilli()
    private val now = ms("2026-12-29T14:30:20") // a Tuesday
    private fun parse(json: String) = Schedule.parse(JSONObject(json), now, tokyo)
    private fun error(json: String) = runCatching { parse(json) }.exceptionOrNull().let { it as IllegalArgumentException; it.message!! }

    @Test
    fun once() {
        assertEquals(ms("2026-12-29T15:05:00"), parse("""{"at":"15:05"}""").next(now, tokyo))
        assertEquals(ms("2026-12-30T09:00:00"), parse("""{"at":"9:00"}""").next(now, tokyo))
        assertEquals(now + 30 * 60_000, parse("""{"in_minutes":30}""").next(now, tokyo))
        val s = parse("""{"at":"2026-12-31 23:59"}""")
        assertFalse(s.repeats)
        assertEquals(ms("2026-12-31T23:59:00"), s.next(now, tokyo))
        assertNull(s.next(ms("2026-12-31T23:59:00"), tokyo))
        assertEquals(ms("2026-12-29T15:05:00"), parse("""{"at":"2026-12-29T06:05:00Z"}""").atMs)
        assertNull(parse("""{"at":"2026-12-29T14:00"}""").next(now, tokyo))
    }

    @Test
    fun onDays() {
        val s = parse("""{"at":"07:00","days":"weekdays"}""")
        assertTrue(s.repeats)
        assertEquals(ms("2026-12-30T07:00:00"), s.next(now, tokyo))
        assertEquals(ms("2027-01-04T07:00:00"), s.next(ms("2027-01-01T07:00:00"), tokyo)) // Friday to Monday
        val weekly = parse("""{"at":"14:00","days":"tuesday"}""")
        assertEquals(ms("2027-01-05T14:00:00"), weekly.next(now, tokyo)) // today's has passed
    }

    @Test
    fun atAnInterval() {
        val s = parse("""{"at":"15:00","every_minutes":120}""")
        assertEquals(ms("2026-12-29T15:00:00"), s.next(now, tokyo))
        assertEquals(ms("2026-12-29T17:00:00"), s.next(ms("2026-12-29T15:00:00"), tokyo))
        assertEquals(ms("2026-12-30T01:00:00"), s.next(ms("2026-12-30T00:10:00"), tokyo)) // missed ones are skipped
    }

    @Test
    fun aClockTimeSurvivesTheSwitchToSummerTime() {
        val ny = ZoneId.of("America/New_York")
        val s = Schedule.parse(JSONObject("""{"at":"07:00","days":"daily"}"""), now, ny)
        assertEquals(ms("2027-03-14T07:00:00", ny), s.next(ms("2027-03-13T07:00:00", ny), ny))
        assertEquals(23 * 3_600_000L, ms("2027-03-14T07:00:00", ny) - ms("2027-03-13T07:00:00", ny))
    }

    @Test
    fun refusesWhatItCannotDo() {
        assertTrue("15" in error("""{"every_minutes":5}"""))
        assertTrue("needs" in error("{}"))
        assertTrue("HH:MM" in error("""{"at":"tomorrow"}"""))
        assertTrue("HH:MM" in error("""{"days":"daily"}"""))
        assertTrue("Unknown day" in error("""{"at":"07:00","days":"someday"}"""))
        assertTrue("either" in error("""{"at":"07:00","in_minutes":5}"""))
        assertTrue("in_minutes" in error("""{"in_minutes":-5}"""))
    }

    @Test
    fun comesBackFromTheFile() {
        for (json in listOf("""{"in_minutes":7}""", """{"at":"07:00","days":"mon,wed"}""", """{"every_minutes":45}""")) {
            val s = parse(json)
            val o = JSONObject().put("at_ms", s.atMs).also { s.putInto(it, tokyo) }
            assertEquals(s, Schedule.read(JSONObject(o.toString()), tokyo))
        }
    }
}

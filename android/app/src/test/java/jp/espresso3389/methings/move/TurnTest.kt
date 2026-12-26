package jp.espresso3389.methings.move

import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import jp.espresso3389.methings.move.Turn.Other
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TurnTest {
    private fun awake(n: Long) = Other.Says(Turn(true, n))
    private fun asleep(n: Long) = Other.Says(Turn(false, n))
    private val new = Other.Says(Turn.NEW)

    @Test fun aloneItSimplyStarts() {
        assertTrue(Turn.mayWake(null, Other.Absent, body = false))
        assertTrue(Turn.mayWake(null, Other.Absent, body = true))
    }

    @Test fun aNewBodySleepsBesideAnyOfficialApp() {
        for (o in listOf(Other.Silent, new, awake(1), asleep(1))) assertFalse("$o", Turn.mayWake(null, o, body = true))
    }

    @Test fun anUpdatedOfficialAppStartsBesideANewBodyButNotBesideOneInUse() {
        assertTrue(Turn.mayWake(null, new, body = false))
        assertTrue(Turn.mayWake(null, Other.Silent, body = false))
        assertFalse(Turn.mayWake(null, awake(1), body = false))
    }

    @Test fun ofTwoAwakeAppsExactlyOneGoesToSleep() {
        for ((official, body) in listOf(1L to 2L, 3L to 2L, 2L to 2L)) {
            val o = Turn.mayWake(Turn(true, official), awake(body), body = false)
            val b = Turn.mayWake(Turn(true, body), awake(official), body = true)
            assertTrue("$official $body", o != b)
        }
    }

    @Test fun anAppInUseKeepsRunningWhenTheOtherSleepsOrIsSilent() {
        for (o in listOf(Other.Absent, Other.Silent, new, asleep(9))) for (b in listOf(true, false))
            assertTrue("$o", Turn.mayWake(Turn(true, 1), o, b))
    }

    @Test fun anAppPutToSleepStaysAsleep() {
        for (o in listOf(Other.Absent, Other.Silent, new, asleep(1))) assertFalse("$o", Turn.mayWake(Turn(false, 1), o, body = false))
    }

    @Test fun wakingByHandWinsOverAnAppThatDidNotAnswer() {
        // It handed over as 1, so the silent one is 2.
        val woken = Turn.next(Turn(false, 1), Other.Silent)
        assertFalse(Turn.mayWake(Turn(true, 2), Other.Says(woken), body = true))
    }

    @Test fun survivesTheFile() {
        val f = Files.createTempDirectory("turn").resolve("sub/turn").toFile()
        assertNull(Turn.read(f))
        for (t in listOf(Turn(true, 4), Turn(false, 5, "a-b"))) { Turn.write(f, t); assertEquals(t, Turn.read(f)) }
    }

    @Test fun rewritesOwnPathsOnly() {
        val a = "jp.espresso3389.methings.v2"; val b = "jp.espresso3389.methings.body"
        fun fix(s: String) = PathFix.rewrite(s, a, b)
        assertEquals("/data/user/0/$b/files/x.jpg", fix("/data/user/0/$a/files/x.jpg"))
        assertEquals("\\/data\\/data\\/$b\\/files", fix("\\/data\\/data\\/$a\\/files"))
        assertEquals("/data/user/0/${a}x/files", fix("/data/user/0/${a}x/files"))
        assertEquals("the app $a/", fix("the app $a/"))
    }

    @Test fun offerExpiresAfterWindow() {
        val t0 = 1_000_000L
        assertTrue(Move.isOfferFresh(t0, t0))
        assertTrue(Move.isOfferFresh(t0, t0 + 10L * 60 * 1000))
        assertFalse(Move.isOfferFresh(t0, t0 + 10L * 60 * 1000 + 1))
        assertFalse(Move.isOfferFresh(t0, t0 - 1))
    }

    @Test fun offeredFileNamesRestrictsToManifest() {
        val f = Files.createTempDirectory("move-list").resolve("files.json").toFile()
        f.writeText(JSONArray().put(JSONObject().put("name", "a.jpg")).put(JSONObject().put("name", "b.mp4")).toString())
        assertEquals(setOf("a.jpg", "b.mp4"), Move.offeredFileNames(f))
        assertFalse(Move.offeredFileNames(f).contains("later.jpg"))
    }

    @Test fun sharedFileSkipChecksContentDigest() {
        val dir = Files.createTempDirectory("move-sha").toFile()
        val existing = File(dir, "same.bin").apply { writeText("aaaa") }
        fun sha(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
        assertFalse(Move.needsSharedFile(existing, 4L, sha("aaaa")))
        assertTrue(Move.needsSharedFile(existing, 4L, sha("bbbb")))
        assertTrue(Move.needsSharedFile(existing, 5L, sha("aaaa")))
        assertTrue(Move.needsSharedFile(null, 4L, sha("aaaa")))
    }

    @Test fun auditAppendsStructuredMetadata() {
        val log = Files.createTempDirectory("move-audit").resolve("move/audit.log").toFile()
        Move.appendAudit(log, "offer_approved", mapOf("to" to "jp.espresso3389.methings.body", "shared_files" to 3), nowMs = 1234L)
        Move.appendAudit(log, "commit", mapOf("to" to "jp.espresso3389.methings.body", "result" to "OK", "turn" to 2L), nowMs = 5678L)
        val lines = log.readLines()
        assertEquals(2, lines.size)
        val first = JSONObject(lines[0])
        assertEquals("offer_approved", first.getString("event"))
        assertEquals(1234L, first.getLong("at_ms"))
        assertEquals("jp.espresso3389.methings.body", first.getString("to"))
        assertEquals(3, first.getInt("shared_files"))
        val second = JSONObject(lines[1])
        assertEquals("commit", second.getString("event"))
        assertEquals("OK", second.getString("result"))
        assertEquals(2L, second.getLong("turn"))
    }
}

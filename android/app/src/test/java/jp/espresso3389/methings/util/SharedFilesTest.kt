package jp.espresso3389.methings.util

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SharedFilesTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun filesLeaveTheCacheAndStayReachable() {
        val cache = temp.newFolder("cache"); val home = temp.newFolder("no_backup")
        val old = File(cache, "shared_files").apply { mkdirs() }
        File(old, "a_photo.jpg").apply { writeText("photo"); setLastModified(1_000_000L) }
        File(old, ".part_x").writeText("half")
        val s = SharedFiles(home, cache)
        assertEquals("reachable before the move", "photo", s.find("a_photo.jpg")!!.readText())
        assertNull("dotfile in cache is hidden", s.find(".part_x"))
        assertEquals(listOf("a_photo.jpg"), s.list().map { it.name })

        s.leaveCache()
        cache.deleteRecursively()
        val f = s.find("a_photo.jpg")!!
        assertEquals("photo", f.readText())
        assertEquals("age decides about cleaning", 1_000_000L, f.lastModified())
        assertNull(s.find(".part_x"))
        s.leaveCache()
        assertEquals(1, s.list().size)
    }

    @Test
    fun aMoveThatHasToCopyKeepsContentAndAge() {
        val cache = temp.newFolder("cache"); val s = SharedFiles(temp.newFolder("no_backup"), cache)
        val from = File(cache, "v.mp4").apply { writeBytes(ByteArray(300_000) { it.toByte() }); setLastModified(2_000_000L) }
        val want = from.readBytes(); val to = File(s.dir(), "v.mp4")
        s.copyThenDelete(from, to)
        assertTrue(want.contentEquals(to.readBytes()))
        assertEquals(2_000_000L, to.lastModified())
        assertFalse(from.exists()); assertEquals(1, s.dir().list()!!.size)
    }

    @Test
    fun aNewerFileIsNotReplacedAndNamesStayInside() {
        val cache = temp.newFolder("cache"); val home = temp.newFolder("no_backup")
        val s = SharedFiles(home, cache)
        File(s.dir(), "x").writeText("new")
        File(File(cache, "shared_files").apply { mkdirs() }, "x").writeText("old")
        s.leaveCache()
        assertEquals("new", s.find("x")!!.readText())
        File(s.dir(), ".moving_x").writeText("tmp")
        File(home, "secret").writeText("s")
        for (n in listOf("../secret", "..", ".", "", ".moving_x", "a/b", "/etc/hosts", "..\\secret")) assertNull(n, s.find(n))
        assertTrue(s.dir().isDirectory); assertFalse(File(home, "shared_files/secret").exists())
    }
}

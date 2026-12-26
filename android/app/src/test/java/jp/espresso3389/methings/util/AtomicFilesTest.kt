package jp.espresso3389.methings.util

import java.io.File
import java.nio.file.Files
import jp.espresso3389.methings.agent.MemoryStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AtomicFilesTest {
    private val dir = Files.createTempDirectory("atomic").toFile()
    private val file = File(dir, "memory.json")

    @Test
    fun replacesTextAndLeavesNoTemporaryFile() {
        AtomicFiles.writeText(file, "古い")
        AtomicFiles.writeText(file, "新しい")
        assertEquals("新しい", file.readText())
        assertEquals(listOf("memory.json"), dir.list()!!.toList())
    }

    @Test
    fun failedWriteKeepsTheOldText() {
        file.writeText("old")
        File(dir, "memory.json.tmp/blocker").mkdirs()
        assertTrue(runCatching { AtomicFiles.writeText(file, "new") }.isFailure)
        assertEquals("old", file.readText())
    }

    /** A second link to the old file shows whether a save wrote into it, which a crash could leave half done. */
    @Test
    fun savingMemoryNeverWritesIntoTheExistingFile() {
        val store = MemoryStore(file)
        store.save("first", "1")
        val before = file.readText()
        val oldFile = File(dir, "old.json")
        Files.createLink(oldFile.toPath(), file.toPath())
        store.save("second", "2")
        assertEquals(before, oldFile.readText())
        assertEquals(setOf("first", "second"), MemoryStore(file).items.value.map { it.key }.toSet())
    }
}

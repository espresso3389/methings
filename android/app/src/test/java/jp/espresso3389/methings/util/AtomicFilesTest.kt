package jp.espresso3389.methings.util

import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import jp.espresso3389.methings.agent.MemoryStore
import org.json.JSONArray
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

    /** What a reader sees at any moment is what a crash at that moment would leave behind. */
    @Test
    fun memoryFileIsCompleteAtEveryMomentOfASave() {
        val store = MemoryStore(file)
        store.save("first", "x".repeat(200_000))
        val done = AtomicBoolean(false)
        var broken = 0
        var reads = 0
        val reader = Thread {
            while (!done.get()) {
                reads++
                if (runCatching { JSONArray(file.readText()).getJSONObject(0) }.isFailure) broken++
            }
        }.apply { start() }
        repeat(100) { store.save("k", "$it") }
        done.set(true)
        reader.join()
        assertTrue(reads > 0)
        assertEquals(0, broken)
        assertEquals("99", MemoryStore(file).items.value.first { it.key == "k" }.value)
    }
}

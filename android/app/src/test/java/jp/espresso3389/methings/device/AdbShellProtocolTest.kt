package jp.espresso3389.methings.device

import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class AdbShellProtocolTest {
    private val marker = "__RC_1__"

    /** Delivers the chunks one by one, then blocks like a stream whose close was missed. */
    private class NeverClosing(chunks: List<ByteArray>) : InputStream() {
        private val left = ArrayDeque(chunks)
        override fun read(): Int = throw UnsupportedOperationException()
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val c = left.removeFirstOrNull() ?: run { CountDownLatch(1).await(); return -1 }
            c.copyInto(b, off)
            return c.size
        }
    }

    private fun readWithoutClose(out: AdbShellOutput, vararg chunks: String): Boolean {
        val done = CountDownLatch(1)
        val t = thread(isDaemon = true) {
            runCatching { out.readFrom(NeverClosing(chunks.map { it.toByteArray() })) }
            done.countDown()
        }
        return done.await(3, TimeUnit.SECONDS).also { t.interrupt() }
    }

    @Test fun finishesAtTheMarkerWhenTheStreamNeverCloses() {
        val out = AdbShellOutput(marker, 1024)
        assertTrue(readWithoutClose(out, "hello\n\n__RC", "_1__3", "__\r\n"))
        assertEquals(3, out.exitCode)
        assertEquals("hello", out.text())
    }

    @Test fun ignoresTheMarkerInEchoedCommandText() {
        val out = AdbShellOutput(marker, 1024)
        assertTrue(readWithoutClose(out, "printf '\\n${marker}%d__\\n'\n", "more\n${marker}0__\n"))
        assertEquals(0, out.exitCode)
        assertEquals("printf '\\n${marker}%d__\\n'\nmore", out.text())
    }

    @Test fun keepsTheExitCodeWhenOutputIsTruncated() {
        val out = AdbShellOutput(marker, 4)
        out.readFrom(ByteArrayInputStream("0123456789\n${marker}7__\n".toByteArray()))
        assertEquals(7, out.exitCode)
        assertEquals("0123", out.text())
    }

    @Test fun keepsTheExitCodeWhenABackgroundProcessWritesAfterTheMarker() {
        for (late in listOf("late\n", "x".repeat(100))) {
            val out = AdbShellOutput(marker, 1024)
            assertTrue(readWithoutClose(out, "failed\n${marker}7__\n$late"))
            assertEquals(7, out.exitCode)
            assertEquals("failed", out.text())
        }
    }

    @Test fun neverLeavesPartOfTheMarkerWhereverTheLimitFalls() {
        val body = "日本_" // Ends like the marker starts, so it must not be trimmed by guesswork.
        val size = body.toByteArray().size
        val all = "$body\n${marker}7__\n"
        for (limit in size..all.toByteArray().size) {
            for (chunk in listOf(1, 5, 8192)) {
                val out = AdbShellOutput(marker, limit)
                val chunks = all.toByteArray().toList().chunked(chunk).map { it.toByteArray() }
                out.readFrom(NeverClosing(chunks))
                assertEquals(7, out.exitCode)
                assertEquals("limit=$limit chunk=$chunk", body, out.text())
            }
        }
    }

    @Test fun reportsNoExitCodeWhenTheStreamEndsEarly() {
        val out = AdbShellOutput(marker, 1024)
        out.readFrom(ByteArrayInputStream("partial\n".toByteArray()))
        assertNull(out.exitCode)
        assertEquals("partial", out.text())
    }

    @Test fun onlyNonAsciiCommandsAreEncoded() {
        assertEquals("ls -l", asciiShellCommand("ls -l"))
        assertTrue(wrapShellCommand("echo 日本語 😀", marker).all { it.code < 0x80 })
    }

    @Test fun encodedCommandsBehaveLikeTheOriginal() {
        assumeTrue(java.io.File("/bin/sh").canExecute())
        val command = "x='日本 語'\necho \"\$x\" '\$x' 😀; echo err >&2; exit 5"
        val p = ProcessBuilder("/bin/sh", "-c", wrapShellCommand(command, marker)).start()
        val out = AdbShellOutput(marker, 1024)
        out.readFrom(p.inputStream)
        assertEquals("日本 語 \$x 😀\nerr", out.text())
        assertEquals(5, out.exitCode)
    }
}

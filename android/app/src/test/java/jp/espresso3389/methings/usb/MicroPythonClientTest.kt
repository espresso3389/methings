package jp.espresso3389.methings.usb

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

class MicroPythonClientTest {

    private class FakeMicroPythonTransport(
        private val onExec: (String) -> Pair<String, String>
    ) : SerialTransport {
        override var isOpen: Boolean = true
        private val outBuf = ByteArrayOutputStream()
        private val codeBuf = ByteArrayOutputStream()
        private var inRawRepl = false

        override fun writeBytes(data: ByteArray, timeoutMs: Int) {
            for (b in data) {
                when (b.toInt()) {
                    0x01 -> {
                        inRawRepl = true
                        codeBuf.reset()
                        outBuf.write("raw REPL; CTRL-B to exit\r\n>".toByteArray(StandardCharsets.UTF_8))
                    }
                    0x02 -> {
                        inRawRepl = false
                    }
                    0x03 -> {
                        codeBuf.reset()
                    }
                    0x04 -> {
                        if (inRawRepl) {
                            val code = String(codeBuf.toByteArray(), StandardCharsets.UTF_8)
                            codeBuf.reset()
                            val (stdout, stderr) = onExec(code)
                            outBuf.write("OK".toByteArray(StandardCharsets.UTF_8))
                            outBuf.write(stdout.toByteArray(StandardCharsets.UTF_8))
                            outBuf.write(0x04)
                            outBuf.write(stderr.toByteArray(StandardCharsets.UTF_8))
                            outBuf.write(0x04)
                            outBuf.write('>'.code)
                        } else {
                            outBuf.write("MPY: soft reboot\r\n>>> ".toByteArray(StandardCharsets.UTF_8))
                        }
                    }
                    else -> {
                        if (inRawRepl) codeBuf.write(b.toInt())
                    }
                }
            }
        }

        override suspend fun readBytes(timeoutMs: Long, until: ByteArray?, maxBytes: Int): ByteArray {
            val current = outBuf.toByteArray()
            if (until != null && until.isNotEmpty()) {
                val idx = indexOf(current, until)
                if (idx >= 0) {
                    val end = (idx + until.size).coerceAtMost(maxBytes)
                    val res = current.copyOf(end)
                    outBuf.reset()
                    if (end < current.size) outBuf.write(current, end, current.size - end)
                    return res
                }
            }
            outBuf.reset()
            return current
        }

        override fun clearReadBuffer() {
            outBuf.reset()
        }

        override fun setSignals(dtr: Boolean?, rts: Boolean?) = Unit

        private fun indexOf(haystack: ByteArray, needle: ByteArray): Int {
            outer@ for (i in 0..(haystack.size - needle.size)) {
                for (j in needle.indices) {
                    if (haystack[i + j] != needle[j]) continue@outer
                }
                return i
            }
            return -1
        }
    }

    @Test
    fun execReturnsStdoutOnSuccess() = runTest {
        val transport = FakeMicroPythonTransport { code ->
            assertEquals("print(1 + 2)", code)
            "3\r\n" to ""
        }
        val client = MicroPythonClient(transport)
        val result = client.exec("print(1 + 2)")

        assertTrue(result.ok)
        assertEquals("3\r\n", result.stdout)
        assertEquals("", result.stderr)
    }

    @Test
    fun execReturnsStderrOnException() = runTest {
        val transport = FakeMicroPythonTransport { _ ->
            "" to "Traceback (most recent call last):\r\nZeroDivisionError: divide by zero\r\n"
        }
        val client = MicroPythonClient(transport)
        val result = client.exec("1 / 0")

        assertFalse(result.ok)
        assertTrue(result.stderr.contains("ZeroDivisionError"))
    }

    @Test
    fun softResetReturnsBanner() = runTest {
        val transport = FakeMicroPythonTransport { "" to "" }
        val client = MicroPythonClient(transport)
        val banner = client.softReset()

        assertTrue(banner.contains("soft reboot"))
    }
}

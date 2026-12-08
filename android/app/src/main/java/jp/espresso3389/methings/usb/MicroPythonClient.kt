package jp.espresso3389.methings.usb

import android.util.Base64
import kotlinx.coroutines.delay
import java.nio.charset.StandardCharsets

data class MicroPythonResult(
    val ok: Boolean,
    val stdout: String,
    val stderr: String,
    val error: String? = null,
)

/**
 * High-level MicroPython Raw REPL client over any [SerialTransport].
 *
 * Works with M5Stack (UIFlow2 / MicroPython) and any ESP32/RP2040 running MicroPython
 * without needing a compiler toolchain on Android.
 */
class MicroPythonClient(private val transport: SerialTransport) {

    private companion object {
        val CTRL_A = byteArrayOf(0x01) // Enter raw REPL
        val CTRL_B = byteArrayOf(0x02) // Exit raw REPL (friendly REPL)
        val CTRL_C = byteArrayOf(0x03) // KeyboardInterrupt
        val CTRL_D = byteArrayOf(0x04) // Execute in raw REPL / Soft reboot in friendly REPL
        val RAW_REPL_PROMPT = "raw REPL; CTRL-B to exit\r\n>".toByteArray(StandardCharsets.UTF_8)
        val EOT = byteArrayOf(0x04)
        val OK_PREFIX = "OK".toByteArray(StandardCharsets.UTF_8)
        const val WRITE_CHUNK_SIZE = 256
    }

    suspend fun exec(code: String, timeoutMs: Long = 10_000L): MicroPythonResult {
        if (!transport.isOpen) {
            return MicroPythonResult(false, "", "", "Serial port is not open. Call serial_open first.")
        }

        return try {
            enterRawRepl(timeoutMs = 3_000L)
            try {
                // Send code in chunks to avoid overflowing small ESP32 USB-serial RX FIFOs
                val payload = code.toByteArray(StandardCharsets.UTF_8)
                var offset = 0
                while (offset < payload.size) {
                    val end = (offset + WRITE_CHUNK_SIZE).coerceAtMost(payload.size)
                    transport.writeBytes(payload.copyOfRange(offset, end))
                    offset = end
                    if (offset < payload.size) delay(10)
                }
                transport.writeBytes(CTRL_D)

                // Read until "OK"
                val ack = transport.readBytes(timeoutMs = 2_000L, until = OK_PREFIX)
                val ackStr = String(ack, StandardCharsets.UTF_8)
                if (!ackStr.endsWith("OK")) {
                    return MicroPythonResult(
                        ok = false,
                        stdout = "",
                        stderr = "",
                        error = "Did not receive Raw REPL OK acknowledgement (got: ${ackStr.take(120)})"
                    )
                }

                // Read stdout until first Ctrl-D (\x04)
                val stdoutRaw = transport.readBytes(timeoutMs = timeoutMs, until = EOT)
                val hasStdoutEot = stdoutRaw.isNotEmpty() && stdoutRaw.last() == 0x04.toByte()
                val stdout = String(
                    if (hasStdoutEot) stdoutRaw.copyOf(stdoutRaw.size - 1) else stdoutRaw,
                    StandardCharsets.UTF_8
                )
                if (!hasStdoutEot) {
                    return MicroPythonResult(
                        ok = false,
                        stdout = stdout,
                        stderr = "",
                        error = "Timed out waiting for MicroPython execution to finish (${timeoutMs}ms)"
                    )
                }

                // Read stderr until second Ctrl-D (\x04)
                val stderrRaw = transport.readBytes(timeoutMs = 2_000L, until = EOT)
                val hasStderrEot = stderrRaw.isNotEmpty() && stderrRaw.last() == 0x04.toByte()
                val stderr = String(
                    if (hasStderrEot) stderrRaw.copyOf(stderrRaw.size - 1) else stderrRaw,
                    StandardCharsets.UTF_8
                )

                // Consume trailing '>' prompt if present
                transport.readBytes(timeoutMs = 100L, until = ">".toByteArray(StandardCharsets.UTF_8))

                MicroPythonResult(
                    ok = stderr.isBlank(),
                    stdout = stdout,
                    stderr = stderr,
                )
            } finally {
                runCatching { exitRawRepl() }
            }
        } catch (e: Exception) {
            MicroPythonResult(false, "", "", e.message ?: e.javaClass.simpleName)
        }
    }

    suspend fun putFile(remotePath: String, content: ByteArray, timeoutMs: Long = 15_000L): MicroPythonResult {
        val b64 = Base64.encodeToString(content, Base64.NO_WRAP)
        val escapedPath = remotePath.replace("\\", "\\\\").replace("'", "\\'")
        val script = buildString {
            append("import ubinascii\n")
            append("with open('$escapedPath', 'wb') as _f:\n")
            // Write in small base64 slices to keep RAM usage low on microcontrollers
            val step = 512
            var i = 0
            while (i < b64.length) {
                val slice = b64.substring(i, (i + step).coerceAtMost(b64.length))
                append("    _f.write(ubinascii.a2b_base64('$slice'))\n")
                i += step
            }
            append("print('WROTE', ${content.size})\n")
        }
        return exec(script, timeoutMs)
    }

    suspend fun getFile(remotePath: String, timeoutMs: Long = 10_000L): MicroPythonResult {
        val escapedPath = remotePath.replace("\\", "\\\\").replace("'", "\\'")
        val script = """
            import ubinascii
            with open('$escapedPath', 'rb') as _f:
                print(ubinascii.b2a_base64(_f.read()).decode('ascii').strip())
        """.trimIndent()
        val res = exec(script, timeoutMs)
        if (!res.ok) return res
        return try {
            val decoded = Base64.decode(res.stdout.trim(), Base64.DEFAULT)
            res.copy(stdout = String(decoded, StandardCharsets.UTF_8))
        } catch (e: Exception) {
            res.copy(ok = false, error = "Failed to decode file base64: ${e.message}")
        }
    }

    suspend fun listFiles(dir: String = ".", timeoutMs: Long = 5_000L): MicroPythonResult {
        val escapedDir = dir.replace("\\", "\\\\").replace("'", "\\'")
        val script = """
            import os, json
            print(json.dumps(os.listdir('$escapedDir')))
        """.trimIndent()
        return exec(script, timeoutMs)
    }

    suspend fun softReset(timeoutMs: Long = 3_000L): String {
        if (!transport.isOpen) throw IllegalStateException("Serial port is not open")
        transport.writeBytes(byteArrayOf('\r'.code.toByte(), 0x03, 0x03))
        delay(100)
        transport.clearReadBuffer()
        transport.writeBytes(CTRL_D)
        val banner = transport.readBytes(timeoutMs = timeoutMs, until = ">>> ".toByteArray(StandardCharsets.UTF_8))
        return String(banner, StandardCharsets.UTF_8)
    }

    private suspend fun enterRawRepl(timeoutMs: Long) {
        // Interrupt any running user code twice
        transport.writeBytes(byteArrayOf('\r'.code.toByte(), 0x03))
        delay(80)
        transport.writeBytes(CTRL_C)
        delay(120)
        transport.clearReadBuffer()

        // Request Raw REPL
        transport.writeBytes(CTRL_A)
        val resp = transport.readBytes(timeoutMs = timeoutMs, until = RAW_REPL_PROMPT)
        val text = String(resp, StandardCharsets.UTF_8)
        if (!text.contains("raw REPL")) {
            throw IllegalStateException(
                "Device did not enter MicroPython Raw REPL (got: '${text.take(120)}'). " +
                    "Make sure MicroPython / UIFlow2 is running on the board and baud rate is 115200."
            )
        }
    }

    private fun exitRawRepl() {
        transport.writeBytes(CTRL_B)
    }
}

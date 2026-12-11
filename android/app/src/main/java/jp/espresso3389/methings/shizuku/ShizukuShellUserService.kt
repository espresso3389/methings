package jp.espresso3389.methings.shizuku

import android.content.Context
import android.os.Process
import androidx.annotation.Keep
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * Shizuku UserService running in the privileged Shizuku process (UID 2000 adb shell or UID 0 root).
 * Executes shell commands cleanly without reflection or hidden APIs.
 */
@Keep
class ShizukuShellUserService : IShizukuShellService.Stub {

    @Keep
    constructor() : super()

    @Keep
    constructor(@Suppress("UNUSED_PARAMETER") context: Context) : super()

    override fun destroy() {
        exitProcess(0)
    }

    override fun exec(command: String?, timeoutSec: Int): String {
        val cmd = command?.trim().orEmpty()
        if (cmd.isEmpty()) {
            return JSONObject()
                .put("ok", false)
                .put("error", "command is empty")
                .toString()
        }
        val limitSec = timeoutSec.coerceIn(1, 60).toLong()
        return try {
            val proc = ProcessBuilder("sh", "-c", cmd).start()
            val outBuf = ByteArrayOutputStream()
            val errBuf = ByteArrayOutputStream()
            val tOut = Thread { copyCapped(proc.inputStream, outBuf, MAX_CAPTURE_BYTES) }.apply { start() }
            val tErr = Thread { copyCapped(proc.errorStream, errBuf, MAX_CAPTURE_BYTES) }.apply { start() }
            val finished = proc.waitFor(limitSec, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
            }
            tOut.join(1_500L)
            tErr.join(1_500L)
            val exitCode = if (finished) proc.exitValue() else -1
            JSONObject()
                .put("ok", finished && exitCode == 0)
                .put("exit_code", exitCode)
                .put("timed_out", !finished)
                .put("uid", Process.myUid())
                .put("stdout", outBuf.toString("UTF-8"))
                .put("stderr", errBuf.toString("UTF-8"))
                .toString()
        } catch (t: Throwable) {
            JSONObject()
                .put("ok", false)
                .put("error", t.message ?: t.javaClass.simpleName)
                .toString()
        }
    }

    private fun copyCapped(input: InputStream, out: ByteArrayOutputStream, maxBytes: Int) {
        try {
            val chunk = ByteArray(4096)
            var total = 0
            while (true) {
                val n = input.read(chunk)
                if (n <= 0) break
                val remain = maxBytes - total
                if (remain > 0) {
                    val toWrite = minOf(n, remain)
                    out.write(chunk, 0, toWrite)
                    total += toWrite
                }
            }
        } catch (_: Throwable) {
        }
    }

    companion object {
        private const val MAX_CAPTURE_BYTES = 16_384
    }
}

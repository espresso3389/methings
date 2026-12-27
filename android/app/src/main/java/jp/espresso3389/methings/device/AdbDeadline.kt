package jp.espresso3389.methings.device

import java.io.IOException
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Runs [block], which may wait forever, for at most [timeoutMs]. The ADB library does so while opening a stream if
 * the phone never answers, for example after Wi-Fi is lost, and it holds its lock meanwhile. So on a timeout the wait
 * is interrupted and [abort] closes the connection, and only then may the caller use the library again.
 */
internal fun <T> withDeadline(timeoutMs: Long, abort: () -> Unit, block: () -> T): T {
    val task = FutureTask(block)
    val worker = Thread(task, "adb-open").apply { isDaemon = true; start() }
    try {
        return task.get(timeoutMs, TimeUnit.MILLISECONDS)
    } catch (e: ExecutionException) {
        throw e.cause ?: e
    } catch (_: TimeoutException) {
        worker.interrupt()
        // Closing may wait as well.
        Thread({ runCatching(abort) }, "adb-abort").apply { isDaemon = true; start() }
        worker.join(3_000L)
        throw IOException("Wireless debugging did not answer, so the connection was closed. Check Wi-Fi and try again.")
    }
}

package jp.espresso3389.methings.device

import java.io.IOException
import java.net.ConnectException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AdbDeadlineTest {
    @Test fun `returns the result and passes errors on`() {
        assertEquals(5, withDeadline(5_000, { error("not needed") }) { 5 })
        assertThrows(ConnectException::class.java) { withDeadline(5_000, {}) { throw ConnectException("rejected") } }
    }

    @Test(timeout = 5_000) fun `an endless wait ends, and frees the lock it held`() {
        val lock = Any()
        val aborted = CountDownLatch(1)
        // What the library does: wait without a limit for the answer, inside the manager's lock.
        assertThrows(IOException::class.java) {
            withDeadline(100, { aborted.countDown() }) {
                synchronized(lock) { val answer = Object(); synchronized(answer) { answer.wait() } }
            }
        }
        assertTrue(aborted.await(1, TimeUnit.SECONDS))
        synchronized(lock) { }
    }

    @Test(timeout = 5_000) fun `a blocked write that ignores interrupts is freed by closing`() {
        val closed = CountDownLatch(1)
        assertThrows(IOException::class.java) {
            withDeadline(100, { closed.countDown() }) {
                while (true) try { closed.await(); break } catch (_: InterruptedException) { }
            }
        }
        assertEquals(0L, closed.count)
    }
}

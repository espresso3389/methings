package jp.espresso3389.methings.service

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BindPersistentlyTest {
    private val loopback = InetAddress.getByName("127.0.0.1")

    @Test
    fun takesThePortOnceTheOtherAppReleasesIt() {
        val other = ServerSocket(0, 1, loopback)
        val failures = AtomicInteger()
        val blocked = CountDownLatch(1)
        val mine = CompletableFuture<ServerSocket?>()
        thread {
            mine.complete(bindPersistently({ true }, 5, { failures.incrementAndGet(); blocked.countDown() }) {
                InetSocketAddress(loopback, other.localPort)
            })
        }
        assertTrue(blocked.await(5, TimeUnit.SECONDS))
        assertFalse(mine.isDone)
        other.close()
        mine.get(5, TimeUnit.SECONDS)!!.use { assertEquals(other.localPort, it.localPort) }
        assertEquals(1, failures.get())
    }

    @Test
    fun givesUpWhenTheServerIsStopped() {
        ServerSocket(0, 1, loopback).use { other ->
            val wanted = AtomicBoolean(true)
            assertNull(bindPersistently(wanted::get, 5, { wanted.set(false) }) { InetSocketAddress(loopback, other.localPort) })
        }
    }
}

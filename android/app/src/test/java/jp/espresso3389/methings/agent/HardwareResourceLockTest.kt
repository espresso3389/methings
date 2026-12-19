package jp.espresso3389.methings.agent

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class HardwareResourceLockTest {

    @Test
    fun bucketMappingCoversAllPhysicalHardwareBuckets() {
        // camera bucket
        assertEquals(HardwareResourceLock.BUCKET_CAMERA, HardwareResourceLock.bucketForTool("camera_capture"))
        assertEquals(HardwareResourceLock.BUCKET_CAMERA, HardwareResourceLock.bucketForTool("uvc_capture"))
        assertEquals(HardwareResourceLock.BUCKET_CAMERA, HardwareResourceLock.bucketForTool("uvc_stream_start"))
        assertEquals(HardwareResourceLock.BUCKET_CAMERA, HardwareResourceLock.bucketForTool("uvc_stream_stop"))

        // audio bucket
        assertEquals(HardwareResourceLock.BUCKET_AUDIO, HardwareResourceLock.bucketForTool("voice_chat"))
        assertEquals(HardwareResourceLock.BUCKET_AUDIO, HardwareResourceLock.bucketForTool("voice_stop"))
        assertEquals(HardwareResourceLock.BUCKET_AUDIO, HardwareResourceLock.bucketForTool("audio_record"))
        assertEquals(HardwareResourceLock.BUCKET_AUDIO, HardwareResourceLock.bucketForTool("tts_speak"))

        // usb_serial bucket
        for (t in listOf("serial_open", "serial_write", "serial_read", "mpy_exec", "arduino_flash", "esptool_flash", "uf2_flash")) {
            assertEquals(HardwareResourceLock.BUCKET_USB_SERIAL, HardwareResourceLock.bucketForTool(t))
        }

        // ui_automation bucket
        for (t in listOf("ui_click", "ui_type", "ui_swipe", "ui_press_key", "ui_open_app")) {
            assertEquals(HardwareResourceLock.BUCKET_UI_AUTOMATION, HardwareResourceLock.bucketForTool(t))
        }

        // non-hardware tools do not lock
        assertNull(HardwareResourceLock.bucketForTool("memory_get"))
        assertNull(HardwareResourceLock.bucketForTool("session_list"))
        assertNull(HardwareResourceLock.bucketForTool("sensor_read"))
        assertNull(HardwareResourceLock.bucketForTool("run_script"))
    }

    @Test
    fun sameBucketToolsSerializeStrictly() = runBlocking(Dispatchers.Default) {
        val lock = HardwareResourceLock(defaultTimeoutMs = 5_000L)
        val inFlight = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val events = mutableListOf<String>()
        val firstEntered = CompletableDeferred<Unit>()

        val job1 = async {
            lock.withResourceLock("camera_capture") {
                val cur = inFlight.incrementAndGet()
                maxConcurrent.accumulateAndGet(cur, Math::max)
                synchronized(events) { events.add("start_1") }
                firstEntered.complete(Unit)
                delay(60L)
                synchronized(events) { events.add("end_1") }
                inFlight.decrementAndGet()
                "one"
            }
        }
        firstEntered.await()
        val job2 = async {
            lock.withResourceLock("uvc_capture") {
                val cur = inFlight.incrementAndGet()
                maxConcurrent.accumulateAndGet(cur, Math::max)
                synchronized(events) { events.add("start_2") }
                delay(20L)
                synchronized(events) { events.add("end_2") }
                inFlight.decrementAndGet()
                "two"
            }
        }

        assertEquals(listOf("one", "two"), awaitAll(job1, job2))
        assertEquals(1, maxConcurrent.get())
        assertEquals(listOf("start_1", "end_1", "start_2", "end_2"), events)
        assertFalse(lock.isLocked(HardwareResourceLock.BUCKET_CAMERA))
    }

    @Test
    fun differentBucketsAndUnlockedToolsRunInParallel() = runBlocking(Dispatchers.Default) {
        val lock = HardwareResourceLock(defaultTimeoutMs = 5_000L)
        val tools = listOf("camera_capture", "tts_speak", "serial_write", "ui_click", "memory_get")
        val arrived = AtomicInteger(0)
        val allEntered = CompletableDeferred<Unit>()

        val jobs = tools.map { toolName ->
            async {
                lock.withResourceLock(toolName) {
                    if (arrived.incrementAndGet() == tools.size) {
                        allEntered.complete(Unit)
                    }
                    // Every bucket must be able to enter simultaneously without waiting on any other bucket
                    allEntered.await()
                    toolName
                }
            }
        }

        assertEquals(tools, jobs.awaitAll())
    }

    @Test
    fun timeoutThrowsClearHardwareResourceBusyErrorAndReleasesCleanly() = runBlocking(Dispatchers.Default) {
        val lock = HardwareResourceLock(defaultTimeoutMs = 80L)
        val holderEntered = CompletableDeferred<Unit>()
        val releaseHolder = CompletableDeferred<Unit>()

        val holder = async {
            lock.withResourceLock("serial_write") {
                holderEntered.complete(Unit)
                releaseHolder.await()
                "held"
            }
        }

        holderEntered.await()
        assertTrue(lock.isLocked(HardwareResourceLock.BUCKET_USB_SERIAL))

        try {
            lock.withResourceLock("mpy_exec", timeoutMs = 60L) {
                fail("Expected HardwareResourceBusyException while usb_serial is held")
            }
            fail("Expected HardwareResourceBusyException")
        } catch (e: HardwareResourceBusyException) {
            assertEquals(HardwareResourceLock.BUCKET_USB_SERIAL, e.bucket)
            assertEquals("mpy_exec", e.toolName)
            assertEquals("Hardware resource 'usb_serial' is busy by another session", e.message)
        }

        releaseHolder.complete(Unit)
        assertEquals("held", holder.await())
        assertFalse(lock.isLocked(HardwareResourceLock.BUCKET_USB_SERIAL))

        // Subsequent acquisition succeeds immediately
        val afterRelease = lock.withResourceLock("mpy_exec", timeoutMs = 200L) { "ok" }
        assertEquals("ok", afterRelease)
    }
}

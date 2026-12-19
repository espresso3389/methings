package jp.espresso3389.methings.agent

import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

class HardwareResourceBusyException(
    val bucket: String,
    val toolName: String,
) : Exception("Hardware resource '$bucket' is busy by another session")

/**
 * Exclusive per-resource lock buckets for physical device hardware tools so concurrent
 * agent sessions serialize safely on shared hardware without crashing or interleaving I/O.
 */
class HardwareResourceLock(
    private val defaultTimeoutMs: Long = DEFAULT_TIMEOUT_MS,
) {
    private val locks = ConcurrentHashMap<String, Semaphore>()

    fun isLocked(bucket: String): Boolean = (locks[bucket]?.availablePermits ?: 1) == 0

    suspend fun <T> withResourceLock(
        toolName: String,
        timeoutMs: Long = defaultTimeoutMs,
        block: suspend () -> T,
    ): T {
        val bucket = bucketForTool(toolName) ?: return block()
        val sem = locks.computeIfAbsent(bucket) { Semaphore(1) }
        val acquired = if (sem.tryAcquire()) {
            true
        } else {
            withTimeoutOrNull(timeoutMs.coerceAtLeast(1L)) {
                sem.acquire()
                true
            } ?: false
        }
        if (!acquired) {
            throw HardwareResourceBusyException(bucket, toolName)
        }
        return try {
            block()
        } finally {
            sem.release()
        }
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS = 20_000L

        const val BUCKET_CAMERA = "camera"
        const val BUCKET_AUDIO = "audio"
        const val BUCKET_USB_SERIAL = "usb_serial"
        const val BUCKET_UI_AUTOMATION = "ui_automation"

        fun bucketForTool(toolName: String): String? {
            val name = toolName.trim().lowercase()
            if (name.isEmpty()) return null
            return when {
                name == "camera_capture" ||
                    name == "camera_record_video" ||
                    name == "uvc_capture" ||
                    name.startsWith("uvc_stream_") -> BUCKET_CAMERA

                name.startsWith("voice_") ||
                    name == "audio_record" ||
                    name == "tts_speak" -> BUCKET_AUDIO

                name == "serial_open" ||
                    name == "serial_write" ||
                    name == "serial_read" ||
                    name == "mpy_exec" ||
                    name == "arduino_flash" ||
                    name.startsWith("esptool_") ||
                    name == "uf2_flash" ||
                    name == "usb_rp2_flash_uf2" ||
                    name == "motor_pwm_init" ||
                    name == "motor_pid_drive" -> BUCKET_USB_SERIAL

                name == "ui_click" ||
                    name == "ui_type" ||
                    name == "ui_swipe" ||
                    name == "ui_press_key" ||
                    name == "ui_open_app" -> BUCKET_UI_AUTOMATION

                else -> null
            }
        }
    }
}

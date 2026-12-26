package jp.espresso3389.methings.device

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaRecorder
import android.os.Build
import android.util.Base64
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import jp.espresso3389.methings.R
import jp.espresso3389.methings.util.SharedFiles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

class AudioRecorderController(private val context: Context) {

    companion object {
        private const val RECORD_NOTIF_CHANNEL = "methings_mic_recording"
        private const val RECORD_NOTIF_ID = 4099
    }

    data class RecordResult(
        val file: File,
        val filename: String,
        val url: String,
        val mimeType: String,
        val durationSec: Int,
        val sizeBytes: Long,
        val base64: String?,
    )

    private val mutex = Mutex()
    private val notifManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    fun hasPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    suspend fun record(durationSec: Int = 5): RecordResult = mutex.withLock {
        if (!hasPermission()) {
            throw SecurityException("RECORD_AUDIO permission not granted. Call request_user_action(target=\"microphone\") first.")
        }
        val clampedSec = durationSec.coerceIn(1, 30)
        val dir = SharedFiles(context).dir()
        val filename = "mic_${System.currentTimeMillis()}.m4a"
        val outFile = File(dir, filename)

        showRecordingNotification(clampedSec)
        var recorder: MediaRecorder? = null
        try {
            withContext(Dispatchers.IO) {
                @Suppress("DEPRECATION")
                val r = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    MediaRecorder(context)
                } else {
                    MediaRecorder()
                }
                recorder = r
                r.setAudioSource(MediaRecorder.AudioSource.MIC)
                r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                r.setAudioSamplingRate(44100)
                r.setAudioEncodingBitRate(64000)
                r.setAudioChannels(1)
                r.setOutputFile(outFile.absolutePath)
                r.prepare()
                r.start()
            }
            delay(clampedSec * 1000L)
            withContext(Dispatchers.IO) {
                runCatching { recorder?.stop() }
                runCatching { recorder?.reset() }
                runCatching { recorder?.release() }
                recorder = null
            }
        } catch (e: Exception) {
            withContext(Dispatchers.IO) {
                runCatching { recorder?.reset() }
                runCatching { recorder?.release() }
                recorder = null
                runCatching { outFile.delete() }
            }
            throw e
        } finally {
            hideRecordingNotification()
        }

        val size = outFile.length()
        if (size <= 0L) {
            throw IllegalStateException("Audio recording produced an empty file")
        }
        val b64 = if (size <= 8L * 1024L * 1024L) {
            withContext(Dispatchers.IO) {
                Base64.encodeToString(outFile.readBytes(), Base64.NO_WRAP)
            }
        } else null

        RecordResult(
            file = outFile,
            filename = filename,
            url = "/files/$filename",
            mimeType = "audio/mp4",
            durationSec = clampedSec,
            sizeBytes = size,
            base64 = b64,
        )
    }

    private fun showRecordingNotification(durationSec: Int) {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && notifManager.getNotificationChannel(RECORD_NOTIF_CHANNEL) == null) {
                val ch = NotificationChannel(
                    RECORD_NOTIF_CHANNEL,
                    "Microphone Recording Indicator",
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = "Shown while the AI agent is recording audio from the microphone"
                    setSound(null, null)
                }
                notifManager.createNotificationChannel(ch)
            }
            val n = NotificationCompat.Builder(context, RECORD_NOTIF_CHANNEL)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle("me.things: Recording audio")
                .setContentText("Capturing ${durationSec}s microphone clip...")
                .setOngoing(true)
                .setSilent(true)
                .build()
            notifManager.notify(RECORD_NOTIF_ID, n)
        }
    }

    private fun hideRecordingNotification() {
        runCatching { notifManager.cancel(RECORD_NOTIF_ID) }
    }
}

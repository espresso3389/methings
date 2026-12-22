package jp.espresso3389.methings.device

import android.app.KeyguardManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import androidx.core.app.NotificationCompat
import jp.espresso3389.methings.ui.MainActivity
import jp.espresso3389.methings.R
import jp.espresso3389.methings.accessibility.AgentAccessibilityService
import jp.espresso3389.methings.notification.AgentNotificationListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicInteger

class DeviceControlController(private val context: Context) {

    companion object {
        private const val CHANNEL_SILENT = "methings_agent_silent"
        private const val CHANNEL_ALERT = "methings_agent_alert"
        private val nextNotifId = AtomicInteger(4100)
    }

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val keyguardManager = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
    private val notifManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    fun getDeviceState(): JSONObject {
        val screenOn = runCatching { powerManager.isInteractive }.getOrDefault(false)
        val locked = runCatching { keyguardManager.isKeyguardLocked }.getOrDefault(false)
        val fgPkg = runCatching {
            AgentAccessibilityService.instance.value?.rootInActiveWindow?.packageName?.toString()
        }.getOrNull()

        val mediaSessions = JSONArray()
        runCatching {
            val msm = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
            val comp = ComponentName(context, AgentNotificationListener::class.java)
            val controllers = msm.getActiveSessions(comp)
            for (c in controllers) {
                mediaSessions.put(controllerToJson(c))
            }
        }

        val audioJson = JSONObject().apply {
            put("music_pct", streamPct(AudioManager.STREAM_MUSIC))
            put("ring_pct", streamPct(AudioManager.STREAM_RING))
            put("alarm_pct", streamPct(AudioManager.STREAM_ALARM))
            put("notification_pct", streamPct(AudioManager.STREAM_NOTIFICATION))
            put("music_active", runCatching { audioManager.isMusicActive }.getOrDefault(false))
            put(
                "ringer_mode",
                when (runCatching { audioManager.ringerMode }.getOrDefault(AudioManager.RINGER_MODE_NORMAL)) {
                    AudioManager.RINGER_MODE_SILENT -> "silent"
                    AudioManager.RINGER_MODE_VIBRATE -> "vibrate"
                    else -> "normal"
                }
            )
        }

        val brightness = runCatching {
            Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
        }.getOrNull()
        val autoBrightness = runCatching {
            Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE) ==
                Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
        }.getOrNull()

        return JSONObject().apply {
            put("ok", true)
            put("screen_on", screenOn)
            put("screen_locked", locked)
            put("foreground_package", fgPkg ?: JSONObject.NULL)
            put("active_media_sessions", mediaSessions)
            put("audio", audioJson)
            put(
                "brightness",
                JSONObject().apply {
                    put("value_0_255", brightness ?: JSONObject.NULL)
                    put("auto", autoBrightness ?: JSONObject.NULL)
                }
            )
        }
    }

    fun setVolume(streamName: String, percent: Int): JSONObject {
        val stream = when (streamName.lowercase()) {
            "ring", "ringer" -> AudioManager.STREAM_RING
            "alarm" -> AudioManager.STREAM_ALARM
            "notification", "notif" -> AudioManager.STREAM_NOTIFICATION
            else -> AudioManager.STREAM_MUSIC
        }
        val clamped = percent.coerceIn(0, 100)
        val max = audioManager.getStreamMaxVolume(stream).coerceAtLeast(1)
        val target = ((clamped / 100.0) * max).toInt().coerceIn(0, max)
        return try {
            audioManager.setStreamVolume(stream, target, 0)
            JSONObject()
                .put("ok", true)
                .put("stream", streamName.lowercase())
                .put("percent", streamPct(stream))
                .put("level", target)
                .put("max", max)
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", "${e.javaClass.simpleName}: ${e.message}")
        }
    }

    fun setRingerMode(mode: String): JSONObject {
        val target = when (mode.lowercase()) {
            "silent", "mute" -> AudioManager.RINGER_MODE_SILENT
            "vibrate", "manner" -> AudioManager.RINGER_MODE_VIBRATE
            "normal", "sound" -> AudioManager.RINGER_MODE_NORMAL
            else -> return JSONObject().put("ok", false).put("error", "Unknown ringer mode: $mode (use normal|vibrate|silent)")
        }
        return try {
            audioManager.ringerMode = target
            JSONObject().put("ok", true).put("ringer_mode", mode.lowercase())
        } catch (e: SecurityException) {
            JSONObject().put("ok", false).put("error", "Do Not Disturb access required for silent mode: ${e.message}")
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", "${e.javaClass.simpleName}: ${e.message}")
        }
    }

    fun mediaControl(action: String, packageFilter: String? = null): JSONObject {
        val act = action.lowercase().trim()
        val activeController = runCatching {
            val msm = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
            val comp = ComponentName(context, AgentNotificationListener::class.java)
            val list = msm.getActiveSessions(comp)
            if (!packageFilter.isNullOrBlank()) {
                list.firstOrNull { it.packageName.contains(packageFilter, ignoreCase = true) }
            } else {
                list.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING } ?: list.firstOrNull()
            }
        }.getOrNull()

        if (activeController != null) {
            val tc = activeController.transportControls
            val isPlaying = activeController.playbackState?.state == PlaybackState.STATE_PLAYING
            when (act) {
                "play" -> tc.play()
                "pause" -> tc.pause()
                "toggle", "play_pause" -> if (isPlaying) tc.pause() else tc.play()
                "next", "skip_next" -> tc.skipToNext()
                "previous", "prev", "skip_previous" -> tc.skipToPrevious()
                "stop" -> tc.stop()
                else -> return JSONObject().put("ok", false).put("error", "Unknown media action: $action (use play|pause|toggle|next|previous|stop)")
            }
            return JSONObject()
                .put("ok", true)
                .put("action", act)
                .put("method", "media_session")
                .put("package", activeController.packageName)
        }

        val keyCode = when (act) {
            "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
            "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
            "toggle", "play_pause" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            "next", "skip_next" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "previous", "prev", "skip_previous" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            "stop" -> KeyEvent.KEYCODE_MEDIA_STOP
            else -> return JSONObject().put("ok", false).put("error", "Unknown media action: $action")
        }
        val now = SystemClock.uptimeMillis()
        audioManager.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
        audioManager.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0))
        return JSONObject()
            .put("ok", true)
            .put("action", act)
            .put("method", "media_key_event")
    }

    /** [openSessionId], when set, is the chat session opened by tapping the notification. */
    fun notifyUser(
        title: String,
        body: String,
        silent: Boolean = true,
        notificationId: Int? = null,
        openSessionId: String = "",
    ): JSONObject {
        ensureNotificationChannels()
        val channelId = if (silent) CHANNEL_SILENT else CHANNEL_ALERT
        val id = notificationId ?: nextNotifId.getAndIncrement()
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            if (openSessionId.isNotBlank()) putExtra(MainActivity.EXTRA_OPEN_SESSION_ID, openSessionId)
        }
        val pi = PendingIntent.getActivity(
            context,
            id,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notif = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title.ifBlank { "me.things" })
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .setSilent(silent)
            .setPriority(if (silent) NotificationCompat.PRIORITY_DEFAULT else NotificationCompat.PRIORITY_HIGH)
            .build()
        return try {
            notifManager.notify(id, notif)
            JSONObject()
                .put("ok", true)
                .put("notification_id", id)
                .put("silent", silent)
                .put("title", title)
        } catch (e: SecurityException) {
            JSONObject().put("ok", false).put("error", "POST_NOTIFICATIONS permission required: ${e.message}")
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", "${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun ensureNotificationChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (notifManager.getNotificationChannel(CHANNEL_SILENT) == null) {
            val ch = NotificationChannel(
                CHANNEL_SILENT,
                "Agent Silent Notifications",
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = "Quiet notifications sent by the on-device AI agent"
                setSound(null, null)
                enableVibration(false)
            }
            notifManager.createNotificationChannel(ch)
        }
        if (notifManager.getNotificationChannel(CHANNEL_ALERT) == null) {
            val ch = NotificationChannel(
                CHANNEL_ALERT,
                "Agent Alert Notifications",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = "High-priority alerts sent by the on-device AI agent"
            }
            notifManager.createNotificationChannel(ch)
        }
    }

    private fun streamPct(stream: Int): Int {
        val max = audioManager.getStreamMaxVolume(stream).coerceAtLeast(1)
        val cur = audioManager.getStreamVolume(stream)
        return ((cur * 100.0) / max).toInt().coerceIn(0, 100)
    }

    private fun controllerToJson(c: MediaController): JSONObject {
        val md = c.metadata
        val ps = c.playbackState
        val stateName = when (ps?.state) {
            PlaybackState.STATE_PLAYING -> "PLAYING"
            PlaybackState.STATE_PAUSED -> "PAUSED"
            PlaybackState.STATE_BUFFERING -> "BUFFERING"
            PlaybackState.STATE_STOPPED -> "STOPPED"
            PlaybackState.STATE_NONE -> "NONE"
            else -> "OTHER(${ps?.state ?: -1})"
        }
        return JSONObject().apply {
            put("package", c.packageName)
            put("state", stateName)
            put("title", md?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: "")
            put("artist", md?.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: md?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST) ?: "")
            put("album", md?.getString(MediaMetadata.METADATA_KEY_ALBUM) ?: "")
            put("duration_ms", md?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L)
            put("position_ms", ps?.position ?: 0L)
        }
    }
}

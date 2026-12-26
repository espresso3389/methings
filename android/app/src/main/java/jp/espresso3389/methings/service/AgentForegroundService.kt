package jp.espresso3389.methings.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import jp.espresso3389.methings.MethingsApp
import jp.espresso3389.methings.move.Move
import jp.espresso3389.methings.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class AgentForegroundService : Service() {

    private var debugBridge: DebugBridgeServer? = null
    private var periodicScope: CoroutineScope? = null

    companion object {
        private const val CHANNEL_ID = "methings_agent_channel"
        private const val NOTIFICATION_ID = 1001
        const val ACTION_CLOSE_HTML_APP = "jp.espresso3389.methings.action.CLOSE_HTML_APP"

        fun start(context: Context) {
            val intent = Intent(context, AgentForegroundService::class.java)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, AgentForegroundService::class.java))
        }
    }

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        startForeground(NOTIFICATION_ID, buildNotification())
        if (Move.asleep) { // Android restarted the service after the data had moved away.
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        val app = application as? MethingsApp
        if (app != null) {
            debugBridge = DebugBridgeServer(app).also { server ->
                server.onActiveWebAppChanged = { title -> updateNotification(title) }
                server.start()
            }
            periodicScope = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scope ->
                scope.launch {
                    delay(15_000L)
                    while (isActive) {
                        runCatching {
                            val settings = app.settingsStore.settings.value
                            val url = settings.updateServerUrl
                            if (url.isNotBlank()) {
                                val checkRes = app.appUpdater.checkForUpdateIfDue(url)?.getOrNull()
                                    ?: app.appUpdater.getLatestCheckResult()
                                if (settings.autoUpdateEnabled && checkRes != null && checkRes.hasUpdate) {
                                    debugBridge?.maybeRunAutoOtaUpdate(checkRes)
                                }
                            }
                        }
                        runCatching {
                            app.termuxBootstrap.checkCliUpdatesIfDue(force = false)
                        }
                        delay(60L * 60L * 1000L) // re-check eligibility every 1h (actual checks are 6h gated)
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        periodicScope?.cancel()
        periodicScope = null
        if (!Move.asleep) (application as MethingsApp).toolRegistry.voice.shutdown()
        debugBridge?.stop()
        debugBridge = null
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CLOSE_HTML_APP) {
            debugBridge?.hideActiveWebApp()
        }
        return if (Move.asleep) START_NOT_STICKY else START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun ensureChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "me.things Agent",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Keeps the on-device AI agent and USB-Serial session active across apps."
        }
        nm.createNotificationChannel(channel)
    }

    private fun updateNotification(activeAppTitle: String?) {
        runCatching {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIFICATION_ID, buildNotification(activeAppTitle))
        }
    }

    private fun buildNotification(activeAppTitle: String? = null): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("me.things v2 active")
            .setContentText(
                if (!activeAppTitle.isNullOrBlank()) "HTML app active: $activeAppTitle"
                else "Agent runtime & USB-Serial ready"
            )
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentIntent(openIntent)
            .setOngoing(true)
        if (!activeAppTitle.isNullOrBlank()) {
            val closeIntent = PendingIntent.getService(
                this,
                1,
                Intent(this, AgentForegroundService::class.java).setAction(ACTION_CLOSE_HTML_APP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "Close $activeAppTitle",
                closeIntent,
            )
        }
        return builder.build()
    }
}

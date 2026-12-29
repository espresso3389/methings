package jp.espresso3389.methings.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import jp.espresso3389.methings.MethingsApp
import jp.espresso3389.methings.move.Move

/** Runs what is due, and sets the alarm again after a restart of the phone or a change of its clock. */
class ScheduleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (Move.asleep) return
        val app = context.applicationContext as MethingsApp
        when (intent?.action) {
            ACTION_DUE -> {
                // The agent reaches the phone's tools through this service. An exact alarm may start it from the background.
                runCatching { AgentForegroundService.start(app) }
                app.triggerEngine.runDue()
            }
            Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED -> app.triggerEngine.clockChanged()
            // After a restart, the start of the app itself has set the alarm.
        }
    }

    companion object {
        const val ACTION_DUE = "jp.espresso3389.methings.action.SCHEDULE_DUE"
    }
}

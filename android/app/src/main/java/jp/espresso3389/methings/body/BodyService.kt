package jp.espresso3389.methings.body

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import jp.espresso3389.methings.move.Move
import jp.espresso3389.methings.service.AgentForegroundService

/** The bootstrap binds here to start the app without a screen. Its presence also marks a version that knows the link. */
class BodyService : Service() {
    override fun onBind(intent: Intent?): IBinder? {
        if (!BootstrapLink.isBody(this)) return null
        if (Move.asleep) BootstrapLink.reportAsleep() else AgentForegroundService.start(this)
        return Binder()
    }
}

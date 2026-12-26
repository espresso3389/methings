package jp.espresso3389.methings.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import jp.espresso3389.methings.move.Move

/**
 * Automatically revives AgentForegroundService immediately after an OTA app update
 * (even while the screen is locked / off), so DebugBridgeServer, E2EE Remote Relay,
 * and paired Wireless ADB come right back online without unlocking the phone.
 */
class PackageReplacedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action == Intent.ACTION_MY_PACKAGE_REPLACED && !Move.asleep) {
            runCatching {
                AgentForegroundService.start(context.applicationContext)
            }
        }
    }
}

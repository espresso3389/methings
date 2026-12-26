package jp.espresso3389.methings.device

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.RemoteInput
import jp.espresso3389.methings.MethingsApp
import jp.espresso3389.methings.move.Move
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Receives the 6-digit Wireless Debugging pairing code directly from the notification's
 * inline RemoteInput reply so the user never leaves Android's "Pair device with pairing code" dialog.
 */
class AdbPairingReplyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != LocalAdbController.ACTION_PAIR_REPLY || Move.asleep) return
        val bundle = RemoteInput.getResultsFromIntent(intent) ?: return
        val code = bundle.getCharSequence(LocalAdbController.EXTRA_PAIR_CODE)?.toString()?.trim().orEmpty()
        val host = intent.getStringExtra(LocalAdbController.EXTRA_PAIR_HOST)
        val port = intent.getIntExtra(LocalAdbController.EXTRA_PAIR_PORT, 0).takeIf { it > 0 }
        val app = context.applicationContext as? MethingsApp ?: return
        val ctrl = app.toolRegistry.localAdbController

        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val res = ctrl.pair(port = port, pairingCode = code, hostOverride = host)
                if (res.isSuccess) {
                    ctrl.showPairingResultNotification(true, res.getOrNull() ?: "Connected!")
                } else {
                    ctrl.showPairingRetryNotification(host, port ?: 0, res.exceptionOrNull())
                }
            } finally {
                pending.finish()
            }
        }
    }
}

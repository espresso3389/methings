package jp.espresso3389.methings.body

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import java.io.File
import jp.espresso3389.methings.R
import jp.espresso3389.methings.move.Inherit

/**
 * Asks the user for unrestricted battery use, when [Inherit] cannot set it. Android grants it to each app separately, so it does not come along
 * with a move, and without it the bootstrap may not start this app again in the background.
 */
object BatteryHint {
    // Describes this installation and must not travel with the data.
    private fun file(c: Context) = File(c.noBackupFilesDir, "battery_hint")

    fun wanted(c: Context): Boolean = file(c).exists()

    /** Has the app explain it the next time it is on the screen. */
    fun want(c: Context) { runCatching { file(c).writeText("") } }

    /** The dialog, or null when there is nothing to ask. It comes back until it is answered. */
    fun show(a: Activity): AlertDialog? {
        if (!wanted(a) || Inherit.trying) return null
        if (a.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(a.packageName)) {
            file(a).delete()
            return null
        }
        return AlertDialog.Builder(a)
            .setTitle(R.string.battery_hint_title)
            .setMessage(R.string.battery_hint_text)
            .setPositiveButton(R.string.battery_hint_yes) { _, _ ->
                file(a).delete()
                val ask = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${a.packageName}"))
                runCatching { a.startActivity(ask) }.onFailure {
                    runCatching { a.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
                }
            }
            .setNegativeButton(R.string.battery_hint_no) { _, _ -> file(a).delete() }
            .show()
    }
}

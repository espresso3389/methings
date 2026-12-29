package jp.espresso3389.methings.body

import android.content.Context
import android.os.PowerManager
import java.io.File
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

    /** Whether the chat should show the card. It stays until it is answered. */
    fun pending(c: Context): Boolean {
        if (!wanted(c) || Inherit.trying) return false
        if (c.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(c.packageName)) {
            file(c).delete()
            return false
        }
        return true
    }

    fun answered(c: Context) { file(c).delete() }
}

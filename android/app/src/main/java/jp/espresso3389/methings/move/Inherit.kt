package jp.espresso3389.methings.move

import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import java.io.File
import jp.espresso3389.methings.body.BatteryHint
import jp.espresso3389.methings.body.BootstrapLink
import jp.espresso3389.methings.device.LocalAdbController
import jp.espresso3389.methings.util.AtomicFiles
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking

/**
 * After a move, gives this app what the user had allowed the other one. Android keeps permissions per app,
 * and asking for each of them again would undo Easy Setup. Nothing is granted that the other app does not have.
 */
object Inherit {
    private const val TAG = "Inherit"
    private const val WAIT_S = 90
    private val PERMISSIONS = listOf(
        "CAMERA", "RECORD_AUDIO", "ACCESS_FINE_LOCATION", "ACCESS_COARSE_LOCATION", "POST_NOTIFICATIONS",
        "BLUETOOTH_SCAN", "BLUETOOTH_CONNECT", "READ_MEDIA_IMAGES",
    ).map { "android.permission.$it" } + "com.termux.permission.RUN_COMMAND"

    /** True while it is still open whether this works without the user. */
    @Volatile var trying = false
        private set

    // Describes this installation. Holds the number of the move that was dealt with.
    private fun doneFile(c: Context) = File(c.noBackupFilesDir, "inherited")

    internal fun due(number: Long, done: Long): Boolean = number > 1 && number > done

    fun start(c: Context, adb: LocalAdbController, onDone: () -> Unit) {
        val number = Move.turn(c).number
        val moved = due(number, runCatching { doneFile(c).readText().trim().toLong() }.getOrDefault(0))
        if (!moved && !BatteryHint.wanted(c)) return
        if (!adb.isEnabled() || !adb.isPaired()) { BatteryHint.want(c); return }
        trying = true
        thread(name = "inherit") {
            var ok = false
            try {
                for (i in 1..WAIT_S) { if (adb.isReady()) break; Thread.sleep(1000) }
                if (adb.isReady()) {
                    val other = Move.other(c)
                    val has = if (moved && Move.otherInstalled(c)) PERMISSIONS.filter {
                        c.packageManager.checkPermission(it, other) == PackageManager.PERMISSION_GRANTED
                    } else emptyList()
                    val r = runBlocking { adb.execShell(script(c.packageName, other.takeIf { moved }, has), 20_000L) }
                    ok = r.stdout.contains("INHERITED")
                }
                if (ok) {
                    AtomicFiles.writeText(doneFile(c), "$number")
                    if (moved) BootstrapLink.reportInherited()
                    onDone()
                }
            } catch (e: Exception) { Log.w(TAG, "Not taken over: $e") } finally {
                if (!ok) BatteryHint.want(c)
                trying = false
            }
        }
    }

    /** Shell commands for [pkg]. Everything but the battery setting depends on what [other] has. */
    internal fun script(pkg: String, other: String?, permissions: List<String>): String {
        val d = '$'
        val copy = if (other == null) "" else """
            appops set $pkg ACCESS_RESTRICTED_SETTINGS allow
            for o in SYSTEM_ALERT_WINDOW REQUEST_INSTALL_PACKAGES; do
              case "$d(cmd appops get $other ${d}o)" in *"${d}o: allow"*) cmd appops set $pkg ${d}o allow ;; esac
            done
            take() {
              CUR=$d(settings get secure ${d}1 | tr -d '\r\n')
              case ":${d}CUR:" in
                *":$pkg/${d}2:"*) ;;
                *":$other/${d}2:"*) settings put secure ${d}1 "${d}CUR:$pkg/${d}2" ;;
              esac
            }
            take enabled_accessibility_services jp.espresso3389.methings.accessibility.AgentAccessibilityService
            case "$d(settings get secure enabled_notification_listeners)" in
              *"$other/"*) cmd notification allow_listener $pkg/jp.espresso3389.methings.notification.AgentNotificationListener ;;
            esac
        """.trimIndent() + "\n"
        return permissions.joinToString("") { "pm grant $pkg $it\n" } + copy +
            "cmd deviceidle whitelist +$pkg\necho INHERITED"
    }
}

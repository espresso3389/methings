package jp.espresso3389.methings.device

import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.app.NotificationCompat
import jp.espresso3389.methings.accessibility.AgentAccessibilityService
import jp.espresso3389.methings.ui.MainActivity
import kotlinx.coroutines.CompletableDeferred
import org.json.JSONObject
import java.lang.ref.WeakReference

data class OpenUrlResult(
    val opened: String,
    val mode: String, // "custom_tab" | "external"
    val inTask: Boolean,
    val provider: String = "",
    val fallbackReason: String = "",
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("opened", opened)
        put("mode", mode)
        put("in_task", inTask)
        if (provider.isNotEmpty()) put("provider", provider)
        if (fallbackReason.isNotEmpty()) put("fallback_reason", fallbackReason)
    }
}

data class BringToFrontResult(
    val ok: Boolean,
    val method: String, // "already_foreground" | "activity_intent" | "adb" | "notification_fallback" | "bal_restricted"
    val balExempt: Boolean,
    val message: String = "",
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("ok", ok)
        put("method", method)
        put("bal_exempt", balExempt)
        if (message.isNotEmpty()) put("message", message)
    }
}

/**
 * Coordinates in-task Chrome Custom Tabs launching and BAL-aware foreground return
 * so OAuth / GitHub Device Flow / temporary web previews close seamlessly without
 * leaving orphaned tabs in the external browser.
 */
object AppFocusBrowserHelper {

    private const val FOCUS_CHANNEL_ID = "methings_focus_return"
    private const val FOCUS_NOTIF_ID = 33398

    @Volatile private var activityRef: WeakReference<Activity>? = null
    @Volatile private var activityResumed: Boolean = false

    fun onActivityCreated(activity: Activity) {
        activityRef = WeakReference(activity)
    }

    fun onActivityResumed(activity: Activity) {
        activityRef = WeakReference(activity)
        activityResumed = true
    }

    fun onActivityPaused(activity: Activity) {
        if (activityRef?.get() === activity) {
            activityResumed = false
        }
    }

    fun onActivityDestroyed(activity: Activity) {
        if (activityRef?.get() === activity) {
            activityResumed = false
            activityRef = null
        }
    }

    internal fun isHttpUrl(url: String): Boolean {
        val trimmed = url.trim().lowercase()
        return trimmed.startsWith("http://") || trimmed.startsWith("https://")
    }

    internal fun shouldUseCustomTab(url: String, customTabRequested: Boolean): Boolean {
        return customTabRequested && isHttpUrl(url)
    }

    private fun liveActivity(): Activity? {
        val act = activityRef?.get() ?: return null
        if (act.isFinishing || act.isDestroyed) return null
        return act
    }

    private fun runOnMainSync(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
            return
        }
        val latch = java.util.concurrent.CountDownLatch(1)
        var err: Throwable? = null
        Handler(Looper.getMainLooper()).post {
            try {
                block()
            } catch (t: Throwable) {
                err = t
            } finally {
                latch.countDown()
            }
        }
        latch.await(5, java.util.concurrent.TimeUnit.SECONDS)
        err?.let { throw it }
    }

    /**
     * Opens [url] in an in-task Chrome Custom Tab when [customTab] is true and [url] is http(s),
     * falling back cleanly to the external browser / Android deep-link handler when unavailable.
     */
    fun openUrl(
        context: Context,
        url: String,
        customTab: Boolean = true,
    ): OpenUrlResult {
        val cleanUrl = url.trim()
        require(cleanUrl.isNotEmpty()) { "url is required" }
        val uri = Uri.parse(cleanUrl)

        if (shouldUseCustomTab(cleanUrl, customTab)) {
            val providerPkg = runCatching {
                CustomTabsClient.getPackageName(context, null)
            }.getOrNull().orEmpty()
            if (providerPkg.isNotEmpty()) {
                val act = liveActivity()
                val ctResult = runCatching {
                    val ctIntent = CustomTabsIntent.Builder()
                        .setShowTitle(true)
                        .setUrlBarHidingEnabled(true)
                        .build()
                    ctIntent.intent.setPackage(providerPkg)
                    runOnMainSync {
                        if (act != null) {
                            // Launch inside MainActivity's task (NO FLAG_ACTIVITY_NEW_TASK) so
                            // MainActivity CLEAR_TOP|SINGLE_TOP automatically dismisses this tab.
                            ctIntent.launchUrl(act, uri)
                        } else {
                            ctIntent.intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            ctIntent.launchUrl(context, uri)
                        }
                    }
                }
                if (ctResult.isSuccess) {
                    return OpenUrlResult(
                        opened = cleanUrl,
                        mode = "custom_tab",
                        inTask = act != null,
                        provider = providerPkg,
                    )
                }
                // Fall through to external ACTION_VIEW if Custom Tabs launch fails
                val extIntent = Intent(Intent.ACTION_VIEW, uri).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                runOnMainSync { context.startActivity(extIntent) }
                return OpenUrlResult(
                    opened = cleanUrl,
                    mode = "external",
                    inTask = false,
                    fallbackReason = ctResult.exceptionOrNull()?.message ?: "custom_tab_launch_failed",
                )
            }
            val extIntent = Intent(Intent.ACTION_VIEW, uri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runOnMainSync { context.startActivity(extIntent) }
            return OpenUrlResult(
                opened = cleanUrl,
                mode = "external",
                inTask = false,
                fallbackReason = "no_custom_tabs_provider",
            )
        }

        val extIntent = Intent(Intent.ACTION_VIEW, uri).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runOnMainSync { context.startActivity(extIntent) }
        return OpenUrlResult(
            opened = cleanUrl,
            mode = "external",
            inTask = false,
        )
    }

    fun isActivityForeground(): Boolean = activityResumed && liveActivity() != null

    fun hasBalExemption(context: Context): Boolean {
        val hasOverlay = runCatching { Settings.canDrawOverlays(context) }.getOrDefault(false)
        val hasA11y = AgentAccessibilityService.instance.value != null
        return hasOverlay || hasA11y
    }

    /**
     * Brings an external helper package (e.g. Android Linux Terminal or Termux) to the foreground
     * so Android unfreezes it or boots its AVF VM, working BOTH with Wireless ADB and completely
     * offline via BAL-exempt Activity launch (Overlay / Accessibility / foreground me.things).
     */
    suspend fun launchPackageToForeground(
        context: Context,
        packageName: String,
        localAdbController: LocalAdbController? = null,
        wakeScreen: Boolean = false,
    ): BringToFrontResult {
        val balExempt = isActivityForeground() || hasBalExemption(context)

        // Route 1: Wireless ADB (UID 2000 — always BAL-exempt and can wake a sleeping screen)
        if (localAdbController != null && localAdbController.isEnabled()) {
            val adbReady = if (localAdbController.isConnected()) {
                true
            } else if (localAdbController.isPaired() && localAdbController.isWifiConnected()) {
                runCatching { localAdbController.retryPairedConnection("on_demand_wake") }.getOrDefault(false)
            } else {
                false
            }
            if (adbReady) {
                if (wakeScreen) {
                    val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
                    val interactive = runCatching { pm?.isInteractive ?: true }.getOrDefault(true)
                    if (!interactive) {
                        runCatching { localAdbController.execShell("input keyevent KEYCODE_WAKEUP", timeoutMs = 4_000L) }
                    }
                }
                val resolveOut = runCatching {
                    localAdbController.execShell("cmd package resolve-activity --brief $packageName", timeoutMs = 5_000L).stdout
                }.getOrDefault("")
                val component = resolveOut.lineSequence()
                    .map { it.trim() }
                    .lastOrNull { it.startsWith("$packageName/") }
                val launchCmd = if (!component.isNullOrBlank()) {
                    "am start -n $component"
                } else {
                    "monkey -p $packageName -c android.intent.category.LAUNCHER 1"
                }
                val res = runCatching { localAdbController.execShell(launchCmd, timeoutMs = 8_000L) }.getOrNull()
                if (res?.ok == true) {
                    return BringToFrontResult(
                        ok = true,
                        method = "adb",
                        balExempt = true,
                    )
                }
            }
        }

        // Route 2: Direct Android Intent (works 100% offline with NO Wi-Fi and NO ADB when BAL-exempt)
        if (balExempt) {
            val launchIntent = context.packageManager.getLaunchIntentForPackage(packageName)?.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (launchIntent != null) {
                val done = CompletableDeferred<Boolean>()
                Handler(Looper.getMainLooper()).post {
                    val started = runCatching {
                        context.startActivity(launchIntent)
                        true
                    }.getOrDefault(false)
                    done.complete(started)
                }
                if (done.await()) {
                    return BringToFrontResult(
                        ok = true,
                        method = "activity_intent",
                        balExempt = true,
                    )
                }
            }
        }

        return BringToFrontResult(
            ok = false,
            method = "bal_restricted",
            balExempt = balExempt,
            message = "Wireless ADB, Overlay, or Accessibility permission is required to wake $packageName automatically.",
        )
    }

    /**
     * Brings [MainActivity] back to the foreground (also auto-closing any in-task Chrome Custom Tab).
     * 1) Direct CLEAR_TOP|SINGLE_TOP Activity Intent when BAL-exempt (overlay or accessibility enabled).
     * 2) Wireless ADB `am start` (UID 2000, always BAL-exempt) when connected.
     * 3) High-priority heads-up notification fallback when [notifyFallback] is true.
     */
    suspend fun bringAppToForeground(
        context: Context,
        localAdbController: LocalAdbController? = null,
        reason: String = "",
        notifyFallback: Boolean = true,
    ): BringToFrontResult {
        val hasOverlay = runCatching { Settings.canDrawOverlays(context) }.getOrDefault(false)
        val hasA11y = AgentAccessibilityService.instance.value != null
        val balExempt = hasOverlay || hasA11y

        if (activityResumed && liveActivity() != null) {
            return BringToFrontResult(
                ok = true,
                method = "already_foreground",
                balExempt = balExempt,
            )
        }

        val mainIntent = Intent(context, MainActivity::class.java).apply {
            action = Intent.ACTION_MAIN
            addCategory(Intent.CATEGORY_LAUNCHER)
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            )
        }

        if (balExempt) {
            val done = CompletableDeferred<Boolean>()
            Handler(Looper.getMainLooper()).post {
                val started = runCatching {
                    context.startActivity(mainIntent)
                    true
                }.getOrDefault(false)
                done.complete(started)
            }
            if (done.await()) {
                return BringToFrontResult(
                    ok = true,
                    method = "activity_intent",
                    balExempt = true,
                )
            }
        }

        // Route 2: Wireless ADB UID 2000 (always exempt from Android BAL restrictions)
        if (localAdbController != null && localAdbController.isReady()) {
            val flagsHex = "0x34000000" // NEW_TASK | CLEAR_TOP | SINGLE_TOP
            val res = runCatching {
                localAdbController.execShell(
                    "am start -n ${context.packageName}/jp.espresso3389.methings.ui.MainActivity -f $flagsHex",
                    timeoutMs = 6_000L,
                )
            }.getOrNull()
            if (res?.ok == true) {
                return BringToFrontResult(
                    ok = true,
                    method = "adb",
                    balExempt = true,
                )
            }
        }

        // Route 3: High-priority heads-up notification with 1-tap return intent
        if (notifyFallback) {
            val posted = runCatching {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                    ?: return@runCatching false
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    val ch = NotificationChannel(
                        FOCUS_CHANNEL_ID,
                        "Return to me.things",
                        NotificationManager.IMPORTANCE_HIGH,
                    ).apply {
                        description = "Tap to return to me.things after sign-in or external tasks."
                    }
                    nm.createNotificationChannel(ch)
                }
                val pi = PendingIntent.getActivity(
                    context,
                    FOCUS_NOTIF_ID,
                    mainIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                val contentText = reason.trim().ifEmpty { "タップして me.things に戻る" }
                val notif = NotificationCompat.Builder(context, FOCUS_CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setContentTitle("me.things")
                    .setContentText(contentText)
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setAutoCancel(true)
                    .setContentIntent(pi)
                    .build()
                nm.notify(FOCUS_NOTIF_ID, notif)
                true
            }.getOrDefault(false)
            if (posted) {
                return BringToFrontResult(
                    ok = true,
                    method = "notification_fallback",
                    balExempt = false,
                    message = "BAL restricted; posted high-priority return notification.",
                )
            }
        }

        return BringToFrontResult(
            ok = false,
            method = "bal_restricted",
            balExempt = false,
            message = "Overlay, Accessibility, or Wireless ADB is required for automatic foreground return.",
        )
    }

    /**
     * Fire-and-forget convenience helper for internal callers (e.g. CLI OAuth completion).
     */
    fun bringAppToForegroundAsync(
        context: Context,
        reason: String = "",
    ) {
        Handler(Looper.getMainLooper()).post {
            runCatching {
                val mainIntent = Intent(context, MainActivity::class.java).apply {
                    action = Intent.ACTION_MAIN
                    addCategory(Intent.CATEGORY_LAUNCHER)
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP or
                            Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                    )
                }
                context.startActivity(mainIntent)
            }
        }
    }
}

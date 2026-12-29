package jp.espresso3389.methings.service

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.BatteryManager
import android.os.Build
import jp.espresso3389.methings.notification.AgentNotificationListener
import jp.espresso3389.methings.notification.NotificationItem
import jp.espresso3389.methings.util.AtomicFiles
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

class TriggerEngine(
    private val context: Context,
    private val onFirePrompt: (prompt: String, ruleName: String) -> Unit,
    private val onFireNotify: (title: String, body: String) -> Unit,
    /** Brings a scheduled prompt to its chat, and returns when that is done or [Due.wanted] has become false. */
    private val onDue: (Due) -> Unit = {},
) {
    class Due(val name: String, val prompt: String, val sessionId: String, val dueMs: Long, val wanted: () -> Boolean)


    data class TriggerRule(
        val id: String,
        val name: String,
        val event: String,
        val packageContains: String = "",
        val textContains: String = "",
        val thresholdPct: Int = 20,
        val actionType: String = "prompt",
        val actionPayload: String = "",
        val cooldownSec: Int = 60,
        @Volatile var enabled: Boolean = true,
        @Volatile var lastFiredMs: Long = 0L,
        @Volatile var fireCount: Int = 0,
        val schedule: Schedule? = null,
        /** The chat that a scheduled prompt goes to. */
        val sessionId: String = "",
        /** Stays in the past until the prompt has been delivered, so that nothing is lost if the app ends before. */
        @Volatile var nextMs: Long = 0L,
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("id", id)
            put("name", name)
            put("event", event)
            put("package_contains", packageContains)
            put("text_contains", textContains)
            put("threshold_pct", thresholdPct)
            put("action_type", actionType)
            put("action_payload", actionPayload)
            put("cooldown_sec", cooldownSec)
            put("enabled", enabled)
            put("last_fired_ms", lastFiredMs)
            put("fire_count", fireCount)
            if (schedule != null) {
                schedule.putInto(this)
                put("at_ms", schedule.atMs)
                put("session_id", sessionId)
                put("next_ms", nextMs)
            }
        }

        companion object {
            fun fromJson(o: JSONObject): TriggerRule = TriggerRule(
                id = o.optString("id", "trg_${UUID.randomUUID().toString().take(6)}"),
                name = o.optString("name", "Trigger"),
                event = o.optString("event", "notification").lowercase(),
                packageContains = o.optString("package_contains", ""),
                textContains = o.optString("text_contains", ""),
                thresholdPct = o.optInt("threshold_pct", 20),
                actionType = o.optString("action_type", "prompt").lowercase(),
                actionPayload = o.optString("action_payload", ""),
                cooldownSec = o.optInt("cooldown_sec", 60).coerceAtLeast(5),
                enabled = o.optBoolean("enabled", true),
                lastFiredMs = o.optLong("last_fired_ms", 0L),
                fireCount = o.optInt("fire_count", 0),
                schedule = if (o.optString("event") == TIME) Schedule.read(o) else null,
                sessionId = o.optString("session_id", ""),
                nextMs = o.optLong("next_ms", 0L),
            )
        }
    }

    private val storeFile = File(context.filesDir, "triggers.json")
    private val rules = CopyOnWriteArrayList<TriggerRule>()
    @Volatile private var started = false
    @Volatile private var lastBatteryPct = 100

    init {
        load()
    }

    companion object {
        const val TIME = "time"
        private const val MAX_TIMES = 50
        /** What was missed waits this long after a start of the app, until the rest of it is ready. */
        private const val SETTLE_MS = 30_000L
    }

    private val running = ConcurrentHashMap.newKeySet<String>()

    /** Sets the one alarm that all schedules share. */
    @Synchronized
    private fun setAlarm() {
        val next = rules.filter { it.enabled && it.schedule != null && it.id !in running }.minOfOrNull { it.nextMs }
        runCatching {
            val alarms = context.getSystemService(AlarmManager::class.java)
            val pi = PendingIntent.getBroadcast(context, 0, Intent(context, ScheduleReceiver::class.java).setAction(ScheduleReceiver.ACTION_DUE),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            if (next == null) return alarms.cancel(pi)
            val at = maxOf(next, System.currentTimeMillis() + if (next <= System.currentTimeMillis()) SETTLE_MS else 0)
            if (Build.VERSION.SDK_INT < 31 || alarms.canScheduleExactAlarms()) {
                alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
            } else {
                alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
            }
        }.onFailure { android.util.Log.w("TriggerEngine", "Cannot set the alarm", it) }
    }

    fun runDue() {
        val now = System.currentTimeMillis()
        for (rule in rules) {
            if (!rule.enabled || rule.schedule == null || rule.nextMs > now || !running.add(rule.id)) continue
            thread(name = "schedule-${rule.id}") {
                val due = rule.nextMs
                val wanted = { rule.enabled && rule in rules }
                val done = runCatching {
                    if (rule.actionType == "notify") onFireNotify(rule.name, rule.actionPayload)
                    else onDue(Due(rule.name, rule.actionPayload, rule.sessionId, due, wanted))
                }.onFailure { android.util.Log.w("TriggerEngine", "Schedule ${rule.id} failed", it) }
                synchronized(this) {
                    // Switched off and on again in the meantime: that has set a new time already.
                    if (wanted() && rule.nextMs == due) {
                        val ended = System.currentTimeMillis()
                        if (done.isSuccess) {
                            rule.lastFiredMs = ended
                            rule.fireCount += 1
                        }
                        val next = rule.schedule.next(ended)
                        if (next == null) rules.remove(rule) else rule.nextMs = next
                        save()
                    }
                    running.remove(rule.id)
                }
                setAlarm()
            }
        }
        setAlarm()
    }

    /** "At 7:00" means another moment now. What is due already stays due. */
    fun clockChanged() {
        val now = System.currentTimeMillis()
        synchronized(this) {
            for (r in rules) if (r.schedule?.repeats == true && r.nextMs > now) r.nextMs = r.schedule.next(now) ?: r.nextMs
            save()
        }
        setAlarm()
    }

    fun start() {
        if (started) return
        started = true
        setAlarm()
        AgentNotificationListener.onNotificationCallback = { item -> handleNotification(item) }

        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_BATTERY_CHANGED)
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                val act = intent?.action ?: return
                when (act) {
                    Intent.ACTION_BATTERY_CHANGED -> {
                        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
                        if (level >= 0) {
                            val pct = (level * 100) / scale
                            val prev = lastBatteryPct
                            lastBatteryPct = pct
                            if (pct < prev) {
                                dispatchEvent("battery_low", mapOf("battery_pct" to pct.toString())) { r ->
                                    pct <= r.thresholdPct
                                }
                            }
                        }
                    }
                    Intent.ACTION_POWER_CONNECTED -> dispatchEvent("power_connected", mapOf("battery_pct" to lastBatteryPct.toString()))
                    Intent.ACTION_POWER_DISCONNECTED -> dispatchEvent("power_disconnected", mapOf("battery_pct" to lastBatteryPct.toString()))
                    UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                        @Suppress("DEPRECATION")
                        val dev = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
                        dispatchEvent("usb_attached", mapOf("text" to (dev?.productName ?: dev?.deviceName ?: "USB device")))
                    }
                    UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                        @Suppress("DEPRECATION")
                        val dev = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
                        dispatchEvent("usb_detached", mapOf("text" to (dev?.productName ?: dev?.deviceName ?: "USB device")))
                    }
                }
            }
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                context.registerReceiver(receiver, filter)
            }
        }

        runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val req = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()
            cm.registerNetworkCallback(req, object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    dispatchEvent("wifi_connected", mapOf("text" to "Wi-Fi connected"))
                }

                override fun onLost(network: Network) {
                    dispatchEvent("wifi_disconnected", mapOf("text" to "Wi-Fi disconnected"))
                }
            })
        }
    }

    private fun handleNotification(item: NotificationItem) {
        val combined = "${item.title} ${item.text}".trim()
        dispatchEvent(
            "notification",
            mapOf(
                "package" to item.packageName,
                "title" to item.title,
                "text" to item.text,
            )
        ) { r ->
            val pkgOk = r.packageContains.isBlank() || item.packageName.contains(r.packageContains, ignoreCase = true)
            val txtOk = r.textContains.isBlank() || combined.contains(r.textContains, ignoreCase = true)
            pkgOk && txtOk
        }
    }

    private fun dispatchEvent(
        eventName: String,
        vars: Map<String, String>,
        extraFilter: (TriggerRule) -> Boolean = { true },
    ) {
        val now = System.currentTimeMillis()
        var mutated = false
        for (rule in rules) {
            if (!rule.enabled) continue
            if (rule.event != eventName) continue
            if (!extraFilter(rule)) continue
            if (now - rule.lastFiredMs < rule.cooldownSec * 1000L) continue
            rule.lastFiredMs = now
            rule.fireCount += 1
            mutated = true

            var payload = rule.actionPayload
            payload = payload.replace("{event}", eventName)
            for ((k, v) in vars) {
                payload = payload.replace("{$k}", v)
            }
            if (payload.isBlank()) {
                payload = "[Trigger: ${rule.name}] Event '$eventName' fired: ${vars.entries.joinToString(", ") { "${it.key}=${it.value}" }}"
            }

            when (rule.actionType) {
                "notify" -> runCatching { onFireNotify(rule.name, payload) }
                else -> runCatching { onFirePrompt(payload, rule.name) }
            }
        }
        if (mutated) save()
    }

    fun listJson(): JSONObject {
        val arr = JSONArray()
        for (r in rules) arr.put(r.toJson())
        return JSONObject().put("ok", true).put("count", arr.length()).put("triggers", arr)
    }

    fun addRule(args: JSONObject): JSONObject {
        val validEvents = setOf(
            "notification", "battery_low", "power_connected", "power_disconnected",
            "wifi_connected", "wifi_disconnected", "usb_attached", "usb_detached", TIME
        )
        val event = args.optString("event", "").trim().lowercase()
        if (event !in validEvents) {
            return JSONObject().put("ok", false).put("error", "Invalid event '$event'. Valid: ${validEvents.joinToString(", ")}")
        }
        val actionType = args.optString("action_type", "prompt").trim().lowercase()
        if (actionType !in setOf("prompt", "notify")) {
            return JSONObject().put("ok", false).put("error", "Invalid action_type '$actionType'. Use prompt|notify")
        }
        val enabled = args.optBoolean("enabled", true)
        val now = System.currentTimeMillis()
        val schedule = if (event != TIME) null else try {
            Schedule.parse(args, now)
        } catch (e: IllegalArgumentException) {
            return JSONObject().put("ok", false).put("error", e.message)
        }
        val next = schedule?.next(now)
        val problem = when {
            schedule == null -> null
            args.optString("action_payload", "").isBlank() -> "'action_payload' is needed: what to do at that time"
            enabled && next == null -> "That time has passed. It is ${java.time.LocalDateTime.now().withNano(0)} now"
            rules.count { it.schedule != null } >= MAX_TIMES -> "There are $MAX_TIMES time triggers already. Remove some first"
            else -> null
        }
        if (problem != null) return JSONObject().put("ok", false).put("error", problem)
        val rule = TriggerRule(
            id = "trg_${UUID.randomUUID().toString().take(6)}",
            name = args.optString("name", "$event trigger").trim().ifBlank { "$event trigger" },
            event = event,
            packageContains = args.optString("package_contains", "").trim(),
            textContains = args.optString("text_contains", "").trim(),
            thresholdPct = args.optInt("threshold_pct", 20).coerceIn(1, 99),
            actionType = actionType,
            actionPayload = args.optString("action_payload", "").trim(),
            cooldownSec = args.optInt("cooldown_sec", 60).coerceIn(5, 86400),
            enabled = enabled,
            schedule = schedule,
            sessionId = if (schedule != null) args.optString("session_id", "").trim() else "",
            nextMs = next ?: 0L,
        )
        rules.add(rule)
        save()
        if (schedule != null) setAlarm()
        return JSONObject().put("ok", true).put("trigger", rule.toJson())
    }

    fun removeRule(id: String): JSONObject {
        val removed = rules.removeAll { it.id == id }
        if (removed) {
            save()
            setAlarm()
        }
        return JSONObject().put("ok", removed).put("id", id)
    }

    fun setEnabled(id: String, enabled: Boolean): JSONObject {
        val hit = rules.firstOrNull { it.id == id }
            ?: return JSONObject().put("ok", false).put("error", "Trigger not found: $id")
        synchronized(this) {
            if (enabled && !hit.enabled && hit.schedule != null) {
                hit.nextMs = hit.schedule.next(System.currentTimeMillis())
                    ?: return JSONObject().put("ok", false).put("error", "That time has passed")
            }
            hit.enabled = enabled
        }
        save()
        setAlarm()
        return JSONObject().put("ok", true).put("trigger", hit.toJson())
    }

    private fun load() {
        runCatching {
            if (!storeFile.exists()) return
            val arr = JSONArray(storeFile.readText())
            rules.clear()
            for (i in 0 until arr.length()) {
                runCatching { rules.add(TriggerRule.fromJson(arr.getJSONObject(i))) }
            }
        }
    }

    @Synchronized
    private fun save() {
        runCatching {
            val arr = JSONArray()
            for (r in rules) arr.put(r.toJson())
            AtomicFiles.writeText(storeFile, arr.toString(2))
        }
    }
}

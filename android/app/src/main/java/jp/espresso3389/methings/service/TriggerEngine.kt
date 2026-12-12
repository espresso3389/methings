package jp.espresso3389.methings.service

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
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

class TriggerEngine(
    private val context: Context,
    private val onFirePrompt: (prompt: String, ruleName: String) -> Unit,
    private val onFireProgram: (programId: String) -> Unit,
    private val onFireNotify: (title: String, body: String) -> Unit,
) {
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

    fun start() {
        if (started) return
        started = true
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
                "program" -> runCatching { onFireProgram(payload.trim()) }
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
            "wifi_connected", "wifi_disconnected", "usb_attached", "usb_detached"
        )
        val event = args.optString("event", "").trim().lowercase()
        if (event !in validEvents) {
            return JSONObject().put("ok", false).put("error", "Invalid event '$event'. Valid: ${validEvents.joinToString(", ")}")
        }
        val actionType = args.optString("action_type", "prompt").trim().lowercase()
        if (actionType !in setOf("prompt", "program", "notify")) {
            return JSONObject().put("ok", false).put("error", "Invalid action_type '$actionType'. Use prompt|program|notify")
        }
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
            enabled = args.optBoolean("enabled", true),
        )
        rules.add(rule)
        save()
        return JSONObject().put("ok", true).put("trigger", rule.toJson())
    }

    fun removeRule(id: String): JSONObject {
        val removed = rules.removeAll { it.id == id }
        if (removed) save()
        return JSONObject().put("ok", removed).put("id", id)
    }

    fun setEnabled(id: String, enabled: Boolean): JSONObject {
        val hit = rules.firstOrNull { it.id == id }
            ?: return JSONObject().put("ok", false).put("error", "Trigger not found: $id")
        hit.enabled = enabled
        save()
        return JSONObject().put("ok", true).put("trigger", hit.toJson())
    }

    private fun load() {
        runCatching {
            if (!storeFile.exists()) return
            val arr = JSONArray(storeFile.readText())
            rules.clear()
            for (i in 0 until arr.length()) {
                rules.add(TriggerRule.fromJson(arr.getJSONObject(i)))
            }
        }
    }

    private fun save() {
        runCatching {
            val arr = JSONArray()
            for (r in rules) arr.put(r.toJson())
            storeFile.writeText(arr.toString(2))
        }
    }
}

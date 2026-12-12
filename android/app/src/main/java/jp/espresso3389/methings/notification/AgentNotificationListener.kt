package jp.espresso3389.methings.notification

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class NotificationItem(
    val key: String,
    val packageName: String,
    val title: String,
    val text: String,
    val postTimeMs: Long,
)

class AgentNotificationListener : NotificationListenerService() {

    companion object {
        private const val MAX_HISTORY = 50
        private val _instance = MutableStateFlow<AgentNotificationListener?>(null)
        val instance: StateFlow<AgentNotificationListener?> = _instance.asStateFlow()

        private val _recent = MutableStateFlow<List<NotificationItem>>(emptyList())
        val recent: StateFlow<List<NotificationItem>> = _recent.asStateFlow()

        @Volatile
        var onNotificationCallback: ((NotificationItem) -> Unit)? = null
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        _instance.value = this
        refreshActive()
    }

    override fun onListenerDisconnected() {
        if (_instance.value === this) {
            _instance.value = null
        }
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val item = toItem(sbn)
        val updated = (listOf(item) + _recent.value.filterNot { it.key == item.key }).take(MAX_HISTORY)
        _recent.value = updated
        if (item.packageName != packageName) {
            runCatching { onNotificationCallback?.invoke(item) }
        }
    }

    fun getCurrentNotifications(): List<NotificationItem> {
        val active = runCatching { activeNotifications?.map { toItem(it) } }.getOrNull()
        return if (!active.isNullOrEmpty()) active else _recent.value
    }

    private fun refreshActive() {
        val active = runCatching { activeNotifications?.map { toItem(it) } }.getOrNull() ?: return
        _recent.value = active.take(MAX_HISTORY)
    }

    private fun toItem(sbn: StatusBarNotification): NotificationItem {
        val extras = sbn.notification.extras
        val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
            ?: extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        return NotificationItem(
            key = sbn.key,
            packageName = sbn.packageName,
            title = title,
            text = text,
            postTimeMs = sbn.postTime,
        )
    }
}

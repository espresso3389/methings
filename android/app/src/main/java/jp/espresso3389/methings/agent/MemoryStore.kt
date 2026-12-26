package jp.espresso3389.methings.agent

import android.content.Context
import jp.espresso3389.methings.util.AtomicFiles
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class MemoryItem(
    val key: String,
    val value: String,
    val updatedAtMs: Long = System.currentTimeMillis(),
)

/**
 * Persistent long-term memory stored in filesDir/memory.json.
 * Automatically injected into the system prompt for both interactive Agent and Programs.
 */
class MemoryStore internal constructor(private val file: File) {
    constructor(context: Context) : this(File(context.filesDir, "memory.json"))

    private val lock = Any()

    private val _items = MutableStateFlow<List<MemoryItem>>(load())
    val items: StateFlow<List<MemoryItem>> = _items.asStateFlow()

    fun save(key: String, value: String): MemoryItem {
        val cleanKey = key.trim()
        require(cleanKey.isNotEmpty()) { "Memory key must not be empty" }
        val item = MemoryItem(cleanKey, value.trim(), System.currentTimeMillis())
        synchronized(lock) {
            val next = _items.value.filterNot { it.key == cleanKey } + item
            val sorted = next.sortedByDescending { it.updatedAtMs }
            _items.value = sorted
            persistLocked(sorted)
        }
        return item
    }

    fun delete(key: String): Boolean {
        val cleanKey = key.trim()
        synchronized(lock) {
            val before = _items.value.size
            val next = _items.value.filterNot { it.key == cleanKey }
            if (next.size == before) return false
            _items.value = next
            persistLocked(next)
            return true
        }
    }

    fun clearAll() {
        synchronized(lock) {
            _items.value = emptyList()
            persistLocked(emptyList())
        }
    }

    fun formatForSystemPrompt(): String {
        val list = _items.value
        if (list.isEmpty()) return ""
        return buildString {
            appendLine("\n\n[Persistent Long-Term Memory]")
            appendLine("The following facts were saved across sessions:")
            for (m in list.take(50)) {
                appendLine("- ${m.key}: ${m.value}")
            }
        }
    }

    private fun load(): List<MemoryItem> {
        if (!file.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(file.readText())
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                MemoryItem(
                    key = o.getString("key"),
                    value = o.getString("value"),
                    updatedAtMs = o.optLong("updatedAtMs", 0L),
                )
            }.sortedByDescending { it.updatedAtMs }
        }.getOrDefault(emptyList())
    }

    private fun persistLocked(list: List<MemoryItem>) {
        val arr = JSONArray()
        for (m in list) {
            arr.put(
                JSONObject()
                    .put("key", m.key)
                    .put("value", m.value)
                    .put("updatedAtMs", m.updatedAtMs)
            )
        }
        AtomicFiles.writeText(file, arr.toString(2))
    }
}

package jp.espresso3389.methings.accessibility

import org.json.JSONArray
import org.json.JSONObject

data class UiBounds(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2
    val isEmpty: Boolean get() = left >= right || top >= bottom

    fun contains(other: UiBounds): Boolean =
        left <= other.left && top <= other.top && right >= other.right && bottom >= other.bottom

    fun toJsonArray(): JSONArray = JSONArray().put(left).put(top).put(right).put(bottom)
}

data class RawUiNode(
    val className: String,
    val text: String?,
    val contentDesc: String?,
    val hintText: String?,
    val viewId: String?,
    val bounds: UiBounds,
    val clickable: Boolean,
    val editable: Boolean,
    val scrollable: Boolean,
    val checked: Boolean?,
    val focused: Boolean = false,
    val selected: Boolean = false,
    val enabled: Boolean = true,
    val isPassword: Boolean = false,
    val clickableParentBounds: UiBounds? = null,
    val childCount: Int = 0,
)

data class ProcessedUiElement(
    val index: Int,
    val className: String,
    val text: String?,
    val contentDesc: String?,
    val hintText: String?,
    val viewId: String?,
    val bounds: UiBounds,
    val clickable: Boolean,
    val editable: Boolean,
    val scrollable: Boolean,
    val checked: Boolean?,
    val focused: Boolean,
    val selected: Boolean,
    val enabled: Boolean,
    val isPassword: Boolean,
    val clickableParentBounds: UiBounds?,
) {
    fun tapBounds(allowClickableParent: Boolean): UiBounds {
        if (!clickable && allowClickableParent && clickableParentBounds != null && !clickableParentBounds.isEmpty) {
            return clickableParentBounds
        }
        return bounds
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("index", index)
        put("class", className.substringAfterLast('.'))
        if (!text.isNullOrBlank()) put("text", text)
        if (!contentDesc.isNullOrBlank()) put("desc", contentDesc)
        if (!hintText.isNullOrBlank()) put("hint", hintText)
        if (!viewId.isNullOrBlank()) put("id", viewId.substringAfterLast('/'))
        put("bounds", bounds.toJsonArray())
        if (clickable) put("clickable", true)
        if (editable) put("editable", true)
        if (scrollable) put("scrollable", true)
        if (checked != null) put("checked", checked)
        if (focused) put("focused", true)
        if (selected) put("selected", true)
        if (!enabled) put("enabled", false)
        if (isPassword) put("password", true)
    }
}

data class UiTreeQueryOptions(
    val maxNodes: Int = 120,
    val query: String? = null,
    val actionableOnly: Boolean = false,
    val textOnly: Boolean = false,
    val collapseContainers: Boolean = true,
    val compact: Boolean = true,
    val redactPasswords: Boolean = true,
)

data class ProcessedUiTree(
    val packageName: String?,
    val elements: List<ProcessedUiElement>,
    val totalRawNodes: Int,
    val truncated: Boolean,
) {
    fun stabilitySignature(): String {
        val sb = StringBuilder()
        sb.append(packageName ?: "")
        sb.append('|')
        sb.append(elements.size)
        for (el in elements.take(60)) {
            sb.append(';')
            sb.append(el.text?.take(24) ?: "")
            sb.append(',')
            sb.append(el.contentDesc?.take(24) ?: "")
            sb.append(',')
            sb.append(el.bounds.left).append(',').append(el.bounds.top)
            sb.append(',').append(el.bounds.right).append(',').append(el.bounds.bottom)
            if (el.checked == true) sb.append(",C")
            if (el.focused) sb.append(",F")
        }
        return sb.toString()
    }

    fun format(options: UiTreeQueryOptions): String {
        if (!options.compact) {
            val arr = JSONArray()
            elements.forEach { arr.put(it.toJson()) }
            return JSONObject()
                .put("active_package", packageName ?: "unknown")
                .put("count", elements.size)
                .put("total_raw", totalRawNodes)
                .put("truncated", truncated)
                .put("elements", arr)
                .toString()
        }

        if (options.textOnly) {
            return buildString {
                appendLine("active_package: ${packageName ?: "unknown"}")
                appendLine("texts (${elements.size}):")
                for (el in elements) {
                    val parts = buildList {
                        if (!el.text.isNullOrBlank()) add("\"${el.text.replace("\n", " ").take(100)}\"")
                        if (!el.contentDesc.isNullOrBlank() && el.contentDesc != el.text) {
                            add("desc=\"${el.contentDesc.replace("\n", " ").take(80)}\"")
                        }
                        if (!el.hintText.isNullOrBlank() && el.text.isNullOrBlank()) {
                            add("hint=\"${el.hintText.replace("\n", " ").take(60)}\"")
                        }
                    }
                    if (parts.isNotEmpty()) {
                        appendLine("[${el.index}] ${parts.joinToString(" ")}")
                    }
                }
            }.trimEnd()
        }

        return buildString {
            appendLine("active_package: ${packageName ?: "unknown"}")
            appendLine("elements (${elements.size}${if (truncated) ", truncated" else ""}):")
            for (el in elements) {
                val shortClass = el.className.substringAfterLast('.')
                val flags = buildList {
                    if (el.clickable) add("clickable")
                    if (el.editable) add("editable")
                    if (el.scrollable) add("scrollable")
                    if (el.checked == true) add("checked")
                    if (el.focused) add("focused")
                    if (el.selected) add("selected")
                    if (!el.enabled) add("disabled")
                    if (el.isPassword) add("password")
                }.joinToString(",")
                val label = buildList {
                    if (!el.text.isNullOrBlank()) add("\"${el.text.replace("\n", " ").take(80)}\"")
                    if (!el.contentDesc.isNullOrBlank() && el.contentDesc != el.text) {
                        add("desc=\"${el.contentDesc.replace("\n", " ").take(60)}\"")
                    }
                    if (!el.hintText.isNullOrBlank() && el.text.isNullOrBlank()) {
                        add("hint=\"${el.hintText.replace("\n", " ").take(50)}\"")
                    }
                    if (!el.viewId.isNullOrBlank()) add("id=${el.viewId.substringAfterLast('/')}")
                }.joinToString(" ")
                val b = el.bounds
                val labelPart = if (label.isNotEmpty()) " $label" else ""
                val flagPart = if (flags.isNotEmpty()) " ($flags)" else ""
                appendLine("[${el.index}] $shortClass$labelPart bounds=[${b.left},${b.top},${b.right},${b.bottom}]$flagPart")
            }
        }.trimEnd()
    }
}

object UiTreeProcessor {
    const val REDACTED_PASSWORD = "[REDACTED]"

    private val CONTAINER_SIMPLE_NAMES = setOf(
        "View",
        "ViewGroup",
        "FrameLayout",
        "LinearLayout",
        "RelativeLayout",
        "ConstraintLayout",
        "CoordinatorLayout",
        "ScrollView",
        "NestedScrollView",
        "RecyclerView",
        "ListView",
        "CardView",
    )

    fun process(
        packageName: String?,
        rawNodes: List<RawUiNode>,
        options: UiTreeQueryOptions = UiTreeQueryOptions(),
    ): ProcessedUiTree {
        val maxNodes = options.maxNodes.coerceIn(1, 300)
        val q = options.query?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }

        val candidates = mutableListOf<RawUiNode>()
        for (raw in rawNodes) {
            if (raw.bounds.isEmpty) continue
            val redactedText = if (options.redactPasswords && raw.isPassword && !raw.text.isNullOrEmpty()) {
                REDACTED_PASSWORD
            } else {
                raw.text
            }
            val node = if (redactedText !== raw.text) raw.copy(text = redactedText) else raw

            val hasLabel = !node.text.isNullOrBlank() || !node.contentDesc.isNullOrBlank() || !node.hintText.isNullOrBlank()
            val isActionable = node.clickable || node.editable || node.scrollable

            if (options.textOnly && !hasLabel) continue
            if (options.actionableOnly && !isActionable) continue
            if (!hasLabel && !isActionable) continue

            if (options.collapseContainers && isCollapsibleWrapper(node, rawNodes)) {
                continue
            }

            if (q != null && !matchesQuery(node, q)) {
                continue
            }

            candidates.add(node)
        }

        val truncated = candidates.size > maxNodes
        val limited = if (truncated) candidates.subList(0, maxNodes) else candidates
        val elements = limited.mapIndexed { idx, node ->
            ProcessedUiElement(
                index = idx,
                className = node.className,
                text = node.text,
                contentDesc = node.contentDesc,
                hintText = node.hintText,
                viewId = node.viewId,
                bounds = node.bounds,
                clickable = node.clickable,
                editable = node.editable,
                scrollable = node.scrollable,
                checked = node.checked,
                focused = node.focused,
                selected = node.selected,
                enabled = node.enabled,
                isPassword = node.isPassword,
                clickableParentBounds = node.clickableParentBounds,
            )
        }
        return ProcessedUiTree(
            packageName = packageName,
            elements = elements,
            totalRawNodes = rawNodes.size,
            truncated = truncated,
        )
    }

    /**
     * Finds the best matching element for a target string (exact text/desc/id first, then case-insensitive exact,
     * then substring match). When [editableOnly] is true, restricts matches to editable fields.
     */
    fun findTarget(
        elements: List<ProcessedUiElement>,
        target: String,
        editableOnly: Boolean = false,
    ): ProcessedUiElement? {
        val needle = target.trim()
        if (needle.isEmpty()) return null
        val pool = if (editableOnly) elements.filter { it.editable } else elements
        if (pool.isEmpty()) return null

        val lower = needle.lowercase()

        // 1. Exact match (case-sensitive) on text, desc, or short viewId
        pool.firstOrNull { el ->
            el.text == needle ||
                el.contentDesc == needle ||
                el.hintText == needle ||
                el.viewId?.substringAfterLast('/') == needle
        }?.let { return it }

        // 2. Exact match (case-insensitive)
        pool.firstOrNull { el ->
            el.text?.equals(needle, ignoreCase = true) == true ||
                el.contentDesc?.equals(needle, ignoreCase = true) == true ||
                el.hintText?.equals(needle, ignoreCase = true) == true ||
                el.viewId?.substringAfterLast('/')?.equals(needle, ignoreCase = true) == true
        }?.let { return it }

        // 3. Substring match (prefer actionable elements when multiple match)
        val substrMatches = pool.filter { el ->
            el.text?.lowercase()?.contains(lower) == true ||
                el.contentDesc?.lowercase()?.contains(lower) == true ||
                el.hintText?.lowercase()?.contains(lower) == true ||
                el.viewId?.lowercase()?.contains(lower) == true
        }
        return substrMatches.firstOrNull { it.clickable || it.editable } ?: substrMatches.firstOrNull()
    }

    private fun matchesQuery(node: RawUiNode, lowerQuery: String): Boolean {
        return node.text?.lowercase()?.contains(lowerQuery) == true ||
            node.contentDesc?.lowercase()?.contains(lowerQuery) == true ||
            node.hintText?.lowercase()?.contains(lowerQuery) == true ||
            node.viewId?.lowercase()?.contains(lowerQuery) == true
    }

    private fun isCollapsibleWrapper(node: RawUiNode, allNodes: List<RawUiNode>): Boolean {
        if (node.editable || node.scrollable) return false
        val hasLabel = !node.text.isNullOrBlank() || !node.contentDesc.isNullOrBlank() || !node.hintText.isNullOrBlank()
        if (hasLabel) return false
        val simpleName = node.className.substringAfterLast('.')
        if (simpleName !in CONTAINER_SIMPLE_NAMES) return false
        if (node.childCount <= 0) return false
        // Collapse if there is a labeled or actionable descendant inside the same bounds.
        return allNodes.any { other ->
            other !== node &&
                node.bounds.contains(other.bounds) &&
                (!other.text.isNullOrBlank() || !other.contentDesc.isNullOrBlank() || other.editable)
        }
    }
}

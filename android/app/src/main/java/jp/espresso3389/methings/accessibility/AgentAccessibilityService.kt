package jp.espresso3389.methings.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.KeyguardManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Base64
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import jp.espresso3389.methings.device.AuthSelectionOutcome
import jp.espresso3389.methings.device.AuthUiNode
import jp.espresso3389.methings.device.AutofillAttemptResult
import jp.espresso3389.methings.device.DeviceAuthAutofillHelper
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap

data class UiElement(
    val index: Int,
    val className: String,
    val text: String?,
    val contentDesc: String?,
    val viewId: String?,
    val bounds: Rect,
    val clickable: Boolean,
    val editable: Boolean,
    val scrollable: Boolean,
    val checked: Boolean?,
)

data class UiTreeSnapshot(
    val packageName: String?,
    val elements: List<UiElement>,
) {
    fun toCompactText(): String = buildString {
        appendLine("active_package: ${packageName ?: "unknown"}")
        appendLine("elements (${elements.size}):")
        for (el in elements) {
            val shortClass = el.className.substringAfterLast('.')
            val flags = buildList {
                if (el.clickable) add("clickable")
                if (el.editable) add("editable")
                if (el.scrollable) add("scrollable")
                if (el.checked == true) add("checked")
            }.joinToString(",")
            val label = buildList {
                if (!el.text.isNullOrBlank()) add("\"${el.text.replace("\n", " ").take(80)}\"")
                if (!el.contentDesc.isNullOrBlank()) add("desc=\"${el.contentDesc.replace("\n", " ").take(60)}\"")
                if (!el.viewId.isNullOrBlank()) add("id=${el.viewId.substringAfterLast('/')}")
            }.joinToString(" ")
            val b = el.bounds
            appendLine("[${el.index}] $shortClass $label bounds=[${b.left},${b.top},${b.right},${b.bottom}]${if (flags.isNotEmpty()) " ($flags)" else ""}")
        }
    }
}

data class TapTargetResult(
    val tapped: Boolean,
    val matchedLabel: String? = null,
    val bounds: UiBounds? = null,
    val error: String? = null,
)

data class TypeTextResult(
    val typed: Boolean,
    val blockedByPasswordGuard: Boolean = false,
    val error: String? = null,
)

data class UnlockResult(
    val unlocked: Boolean,
    val alreadyUnlocked: Boolean = false,
    val error: String? = null,
)

class AgentAccessibilityService : AccessibilityService() {

    companion object {
        private val _instance = MutableStateFlow<AgentAccessibilityService?>(null)
        val instance: StateFlow<AgentAccessibilityService?> = _instance.asStateFlow()
    }

    private val lastElementsByIndex = ConcurrentHashMap<Int, ProcessedUiElement>()

    override fun onServiceConnected() {
        super.onServiceConnected()
        _instance.value = this
    }

    override fun onDestroy() {
        if (_instance.value === this) {
            _instance.value = null
        }
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // On-demand observation; no heavy per-event work needed here.
    }

    override fun onInterrupt() {
        // Required override.
    }

    fun activePackageName(): String? = rootInActiveWindow?.packageName?.toString()

    fun isKeyguardLocked(): Boolean {
        val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager ?: return false
        return km.isKeyguardLocked
    }

    /**
     * Legacy helper preserved for internal callers (e.g. LocalAdbController).
     */
    fun dumpUiTree(maxNodes: Int = 120): UiTreeSnapshot {
        val processed = captureProcessedTree(
            UiTreeQueryOptions(
                maxNodes = maxNodes,
                collapseContainers = false,
                redactPasswords = true,
            )
        )
        return UiTreeSnapshot(
            packageName = processed.packageName,
            elements = processed.elements.map { el ->
                UiElement(
                    index = el.index,
                    className = el.className,
                    text = el.text,
                    contentDesc = el.contentDesc,
                    viewId = el.viewId,
                    bounds = Rect(el.bounds.left, el.bounds.top, el.bounds.right, el.bounds.bottom),
                    clickable = el.clickable,
                    editable = el.editable,
                    scrollable = el.scrollable,
                    checked = el.checked,
                )
            }
        )
    }

    /**
     * Queries the UI tree with filtering, container collapsing, password redaction, and optional
     * wait-for-content / wait-for-stability polling.
     */
    suspend fun queryUiTree(
        options: UiTreeQueryOptions = UiTreeQueryOptions(),
        waitMs: Long = 0L,
        waitForStableMs: Long = 0L,
    ): ProcessedUiTree {
        val clampedWait = waitMs.coerceIn(0L, 10_000L)
        val clampedStable = waitForStableMs.coerceIn(0L, 3_000L)
        if (clampedWait == 0L && clampedStable == 0L) {
            return captureProcessedTree(options)
        }

        val deadline = System.currentTimeMillis() + maxOf(clampedWait, clampedStable)
        var latest = captureProcessedTree(options)
        var lastSig = latest.stabilitySignature()
        var stableSince = System.currentTimeMillis()

        while (System.currentTimeMillis() < deadline) {
            val satisfied = if (!options.query.isNullOrBlank()) {
                latest.elements.isNotEmpty()
            } else {
                latest.elements.isNotEmpty()
            }
            val now = System.currentTimeMillis()
            if (satisfied && (clampedStable == 0L || now - stableSince >= clampedStable)) {
                break
            }
            delay(80L)
            latest = captureProcessedTree(options)
            val sig = latest.stabilitySignature()
            if (sig != lastSig) {
                lastSig = sig
                stableSince = System.currentTimeMillis()
            }
        }
        return latest
    }

    private fun captureProcessedTree(options: UiTreeQueryOptions): ProcessedUiTree {
        val (pkg, rawNodes) = collectRawNodes(maxRawNodes = 500)
        val processed = UiTreeProcessor.process(pkg, rawNodes, options)
        lastElementsByIndex.clear()
        for (el in processed.elements) {
            lastElementsByIndex[el.index] = el
        }
        return processed
    }

    private fun collectRawNodes(maxRawNodes: Int = 500): Pair<String?, List<RawUiNode>> {
        val root = rootInActiveWindow ?: return null to emptyList()
        val pkg = root.packageName?.toString()
        val rawNodes = mutableListOf<RawUiNode>()

        fun visit(node: AccessibilityNodeInfo?, clickableParentBounds: UiBounds?) {
            if (node == null || rawNodes.size >= maxRawNodes) return
            var nextClickableParent = clickableParentBounds
            if (node.isVisibleToUser) {
                val rect = Rect()
                node.getBoundsInScreen(rect)
                val bounds = UiBounds(rect.left, rect.top, rect.right, rect.bottom)
                val clickable = node.isClickable
                val editable = node.isEditable
                val scrollable = node.isScrollable
                val text = node.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                val desc = node.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                val hint = node.hintText?.toString()?.trim()?.takeIf { it.isNotEmpty() }

                if (!bounds.isEmpty) {
                    rawNodes.add(
                        RawUiNode(
                            className = node.className?.toString() ?: "View",
                            text = text,
                            contentDesc = desc,
                            hintText = hint,
                            viewId = node.viewIdResourceName,
                            bounds = bounds,
                            clickable = clickable,
                            editable = editable,
                            scrollable = scrollable,
                            checked = if (node.isCheckable) node.isChecked else null,
                            focused = node.isFocused,
                            selected = node.isSelected,
                            enabled = node.isEnabled,
                            isPassword = node.isPassword,
                            clickableParentBounds = clickableParentBounds,
                            childCount = node.childCount,
                        )
                    )
                    if (clickable) {
                        nextClickableParent = bounds
                    }
                }
            }
            for (i in 0 until node.childCount) {
                if (rawNodes.size >= maxRawNodes) break
                visit(node.getChild(i), nextClickableParent)
            }
        }

        visit(root, null)
        return pkg to rawNodes
    }

    suspend fun tapNode(
        index: Int,
        durationMs: Long = 60L,
        allowClickableParent: Boolean = true,
    ): Boolean {
        val el = lastElementsByIndex[index] ?: return false
        val targetBounds = el.tapBounds(allowClickableParent)
        return tap(targetBounds.centerX.toFloat(), targetBounds.centerY.toFloat(), durationMs)
    }

    suspend fun tapTarget(
        target: String,
        durationMs: Long = 60L,
        allowClickableParent: Boolean = true,
        waitMs: Long = 0L,
        waitForStableMs: Long = 0L,
        redactPasswords: Boolean = true,
    ): TapTargetResult {
        val tree = queryUiTree(
            options = UiTreeQueryOptions(
                maxNodes = 250,
                collapseContainers = false,
                redactPasswords = redactPasswords,
            ),
            waitMs = waitMs,
            waitForStableMs = waitForStableMs,
        )
        val matched = UiTreeProcessor.findTarget(tree.elements, target, editableOnly = false)
            ?: return TapTargetResult(tapped = false, error = "Target '$target' not found on screen")
        val targetBounds = matched.tapBounds(allowClickableParent)
        val ok = tap(targetBounds.centerX.toFloat(), targetBounds.centerY.toFloat(), durationMs)
        return TapTargetResult(
            tapped = ok,
            matchedLabel = matched.text ?: matched.contentDesc ?: matched.hintText ?: matched.viewId,
            bounds = targetBounds,
            error = if (ok) null else "Gesture tap failed",
        )
    }

    suspend fun tap(x: Float, y: Float, durationMs: Long = 60L): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(20L, 2000L))
        return dispatchGestureSuspend(GestureDescription.Builder().addStroke(stroke).build())
    }

    suspend fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long = 300L): Boolean {
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(50L, 3000L))
        return dispatchGestureSuspend(GestureDescription.Builder().addStroke(stroke).build())
    }

    suspend fun performGesture(
        mode: String,
        points: List<Pair<Float, Float>>,
        secondPoints: List<Pair<Float, Float>>? = null,
        holdMs: Long = 0L,
        durationMs: Long = 400L,
    ): Boolean {
        if (points.size < 2) return false
        val clampedDuration = durationMs.coerceIn(50L, 5000L)
        val clampedHold = holdMs.coerceIn(0L, 2000L)

        return when (mode.lowercase()) {
            "drag" -> {
                if (clampedHold > 0L) {
                    val holdPath = Path().apply { moveTo(points[0].first, points[0].second) }
                    val holdStroke = GestureDescription.StrokeDescription(holdPath, 0L, clampedHold, true)
                    val movePath = buildPath(points)
                    val moveStroke = holdStroke.continueStroke(movePath, clampedHold, clampedDuration, false)
                    val firstOk = dispatchGestureSuspend(GestureDescription.Builder().addStroke(holdStroke).build())
                    if (!firstOk) return false
                    dispatchGestureSuspend(GestureDescription.Builder().addStroke(moveStroke).build())
                } else {
                    val path = buildPath(points)
                    val stroke = GestureDescription.StrokeDescription(path, 0L, clampedDuration)
                    dispatchGestureSuspend(GestureDescription.Builder().addStroke(stroke).build())
                }
            }
            "pinch" -> {
                val second = secondPoints?.takeIf { it.size >= 2 } ?: return false
                val s1 = GestureDescription.StrokeDescription(buildPath(points), 0L, clampedDuration)
                val s2 = GestureDescription.StrokeDescription(buildPath(second), 0L, clampedDuration)
                dispatchGestureSuspend(
                    GestureDescription.Builder()
                        .addStroke(s1)
                        .addStroke(s2)
                        .build()
                )
            }
            else -> {
                // "path"
                val stroke = GestureDescription.StrokeDescription(buildPath(points), 0L, clampedDuration)
                dispatchGestureSuspend(GestureDescription.Builder().addStroke(stroke).build())
            }
        }
    }

    private fun buildPath(points: List<Pair<Float, Float>>): Path = Path().apply {
        moveTo(points[0].first, points[0].second)
        for (i in 1 until points.size) {
            lineTo(points[i].first, points[i].second)
        }
    }

    /**
     * Legacy simple signature preserved for compatibility.
     */
    fun typeText(text: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val target = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: findFirstEditable(root)
            ?: return false
        if (target.isPassword) return false
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    suspend fun typeTextEnhanced(
        text: String,
        index: Int? = null,
        target: String? = null,
        clear: Boolean = false,
        waitMs: Long = 0L,
        protectPasswords: Boolean = true,
    ): TypeTextResult {
        if (index != null) {
            val el = lastElementsByIndex[index]
                ?: return TypeTextResult(typed = false, error = "Element index $index not found in last screen_tree")
            if (protectPasswords && el.isPassword) {
                return TypeTextResult(
                    typed = false,
                    blockedByPasswordGuard = true,
                    error = "Password field input is blocked by policy.",
                )
            }
            val b = el.tapBounds(allowClickableParent = true)
            tap(b.centerX.toFloat(), b.centerY.toFloat(), 50L)
            delay(120L)
            val node = findNodeNearBounds(rootInActiveWindow, b, preferEditable = true)
                ?: rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                ?: return TypeTextResult(typed = false, error = "No editable node found for index $index")
            return setTextOnNode(node, text, clear, protectPasswords)
        }

        if (!target.isNullOrBlank()) {
            val tree = queryUiTree(
                options = UiTreeQueryOptions(
                    maxNodes = 250,
                    collapseContainers = false,
                    redactPasswords = protectPasswords,
                ),
                waitMs = waitMs,
            )
            val matched = UiTreeProcessor.findTarget(tree.elements, target, editableOnly = true)
                ?: UiTreeProcessor.findTarget(tree.elements, target, editableOnly = false)
                ?: return TypeTextResult(typed = false, error = "Input target '$target' not found on screen")
            if (protectPasswords && matched.isPassword) {
                return TypeTextResult(
                    typed = false,
                    blockedByPasswordGuard = true,
                    error = "Password field input is blocked by policy.",
                )
            }
            val b = matched.tapBounds(allowClickableParent = true)
            tap(b.centerX.toFloat(), b.centerY.toFloat(), 50L)
            delay(120L)
            val node = findNodeNearBounds(rootInActiveWindow, b, preferEditable = true)
                ?: rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                ?: return TypeTextResult(typed = false, error = "No editable node found for target '$target'")
            return setTextOnNode(node, text, clear, protectPasswords)
        }

        val root = rootInActiveWindow ?: return TypeTextResult(typed = false, error = "No active window")
        val node = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: findFirstEditable(root)
            ?: return TypeTextResult(typed = false, error = "No focused or editable field found")
        return setTextOnNode(node, text, clear, protectPasswords)
    }

    private fun setTextOnNode(
        node: AccessibilityNodeInfo,
        text: String,
        clear: Boolean,
        protectPasswords: Boolean,
    ): TypeTextResult {
        if (protectPasswords && node.isPassword) {
            return TypeTextResult(
                typed = false,
                blockedByPasswordGuard = true,
                error = "Password field input is blocked by policy.",
            )
        }
        node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        if (clear) {
            val clearArgs = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
            }
            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, clearArgs)
        }
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        return TypeTextResult(typed = ok, error = if (ok) null else "ACTION_SET_TEXT failed")
    }

    private fun findNodeNearBounds(
        root: AccessibilityNodeInfo?,
        target: UiBounds,
        preferEditable: Boolean,
    ): AccessibilityNodeInfo? {
        if (root == null) return null
        var bestEditable: AccessibilityNodeInfo? = null
        var bestEditableDist = Int.MAX_VALUE
        var bestAny: AccessibilityNodeInfo? = null
        var bestAnyDist = Int.MAX_VALUE

        fun visit(node: AccessibilityNodeInfo?) {
            if (node == null) return
            if (node.isVisibleToUser) {
                val r = Rect()
                node.getBoundsInScreen(r)
                if (!r.isEmpty) {
                    val cx = (r.left + r.right) / 2
                    val cy = (r.top + r.bottom) / 2
                    val dist = kotlin.math.abs(cx - target.centerX) + kotlin.math.abs(cy - target.centerY)
                    if (node.isEditable && dist < bestEditableDist) {
                        bestEditableDist = dist
                        bestEditable = node
                    }
                    if (dist < bestAnyDist) {
                        bestAnyDist = dist
                        bestAny = node
                    }
                }
            }
            for (i in 0 until node.childCount) {
                visit(node.getChild(i))
            }
        }

        visit(root)
        return if (preferEditable && bestEditable != null && bestEditableDist <= 220) {
            bestEditable
        } else if (bestAnyDist <= 120) {
            bestAny
        } else {
            bestEditable
        }
    }

    /**
     * Zero-argument local device unlock using credentials encrypted in Android Keystore.
     * Credentials never leave this method's stack frame and are zeroed immediately after use.
     */
    suspend fun unlockDeviceLocal(credentialStore: UnlockCredentialStore): UnlockResult {
        if (!isKeyguardLocked()) {
            return UnlockResult(unlocked = true, alreadyUnlocked = true)
        }
        val status = credentialStore.status()
        if (!status.configured) {
            return UnlockResult(
                unlocked = false,
                error = "No local unlock credential configured. Set it in Settings -> UI Control & Safety.",
            )
        }

        wakeScreenBriefly()
        delay(350L)

        // Swipe up to dismiss lock screen or reveal PIN/password keypad
        val dm = resources.displayMetrics
        val w = dm.widthPixels.toFloat()
        val h = dm.heightPixels.toFloat()
        swipe(w * 0.5f, h * 0.82f, w * 0.5f, h * 0.22f, 260L)
        delay(450L)

        if (!isKeyguardLocked()) {
            return UnlockResult(unlocked = true)
        }
        if (status.kind == UnlockKind.SWIPE_ONLY) {
            return UnlockResult(
                unlocked = false,
                error = "Device is still locked after swipe. Configure PIN or Password unlock in Settings if a credential is required.",
            )
        }

        var attemptError: String? = null
        credentialStore.withDecryptedCredential { kind, chars ->
            if (chars == null || chars.isEmpty()) {
                attemptError = "Failed to decrypt local unlock credential"
                return@withDecryptedCredential
            }
            when (kind) {
                UnlockKind.PIN -> {
                    val tappedAll = enterPinOnKeyguard(chars)
                    if (!tappedAll) {
                        attemptError = "Could not locate lock-screen PIN keypad or input field"
                    }
                }
                UnlockKind.PASSWORD -> {
                    val ok = enterPasswordOnKeyguard(chars)
                    if (!ok) {
                        attemptError = "Could not locate lock-screen password input field"
                    }
                }
                else -> Unit
            }
        }

        // Wait briefly for Keyguard dismissal
        for (i in 0 until 8) {
            if (!isKeyguardLocked()) {
                return UnlockResult(unlocked = true)
            }
            delay(200L)
        }

        return UnlockResult(
            unlocked = false,
            error = attemptError ?: "Device remained locked after unlock attempt",
        )
    }

    @Suppress("DEPRECATION")
    private fun wakeScreenBriefly() {
        runCatching {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            if (!pm.isInteractive) {
                val wl = pm.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                    "methings:local_unlock",
                )
                wl.acquire(3_000L)
                if (wl.isHeld) wl.release()
            }
        }
    }

    private suspend fun enterPinOnKeyguard(pin: CharArray): Boolean {
        val root = rootInActiveWindow ?: return false
        val digitBounds = HashMap<Char, Rect>()
        var enterButton: Rect? = null
        var passwordField: AccessibilityNodeInfo? = null

        fun scan(node: AccessibilityNodeInfo?) {
            if (node == null) return
            val id = node.viewIdResourceName?.substringAfterLast('/')?.lowercase().orEmpty()
            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            if (node.isEditable && (node.isPassword || id.contains("pin") || id.contains("password"))) {
                if (passwordField == null) passwordField = node
            }
            if (node.isVisibleToUser) {
                val r = Rect()
                node.getBoundsInScreen(r)
                if (!r.isEmpty) {
                    val digitFromId = if (id.startsWith("key") && id.length == 4 && id[3].isDigit()) id[3] else null
                    val digitFromText = if (text.length == 1 && text[0].isDigit()) text[0] else null
                    val digitFromDesc = if (desc.length == 1 && desc[0].isDigit()) desc[0] else null
                    val d = digitFromId ?: digitFromText ?: digitFromDesc
                    if (d != null && !digitBounds.containsKey(d)) {
                        digitBounds[d] = r
                    }
                    if (enterButton == null && (
                            id == "key_enter" ||
                                id.contains("enter") ||
                                id == "ok" ||
                                desc.equals("enter", ignoreCase = true) ||
                                desc.equals("ok", ignoreCase = true) ||
                                text.equals("ok", ignoreCase = true)
                            )
                    ) {
                        enterButton = r
                    }
                }
            }
            for (i in 0 until node.childCount) {
                scan(node.getChild(i))
            }
        }

        scan(root)

        if (pin.all { digitBounds.containsKey(it) }) {
            for (ch in pin) {
                val r = digitBounds[ch] ?: return false
                tap(r.centerX().toFloat(), r.centerY().toFloat(), 45L)
                delay(70L)
            }
            delay(150L)
            if (isKeyguardLocked()) {
                enterButton?.let { r ->
                    tap(r.centerX().toFloat(), r.centerY().toFloat(), 50L)
                }
            }
            return true
        }

        val field = passwordField ?: return false
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, String(pin))
        }
        val ok = field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (ok) {
            delay(100L)
            enterButton?.let { r ->
                tap(r.centerX().toFloat(), r.centerY().toFloat(), 50L)
            }
        }
        return ok
    }

    private suspend fun enterPasswordOnKeyguard(password: CharArray): Boolean {
        val root = rootInActiveWindow ?: return false
        val field = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: findFirstEditable(root)
            ?: return false
        field.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, String(password))
        }
        val ok = field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (!ok) return false
        delay(120L)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            field.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        }
        return true
    }

    /**
     * Safely inspects the foreground browser window and auto-pastes [code] into an OAuth
     * device verification input field when present. Never targets URL bars or credential fields,
     * and never clicks authorization/consent buttons.
     */
    suspend fun tryAutofillDeviceCode(
        code: String,
        context: Context,
        label: String = "",
    ): AutofillAttemptResult {
        val (pkg, nodes, nodeMap) = collectAuthNodes()
        val selection = DeviceAuthAutofillHelper.selectCodeInputTarget(pkg, nodes, code)
        if (selection.outcome != AuthSelectionOutcome.TARGET_FOUND) {
            return AutofillAttemptResult(
                outcome = selection.outcome,
                filled = selection.outcome == AuthSelectionOutcome.ALREADY_FILLED,
                method = if (selection.outcome == AuthSelectionOutcome.ALREADY_FILLED) "already_filled" else "",
                detail = selection.reason,
            )
        }

        val targetIdx = selection.targetIndex ?: return AutofillAttemptResult(
            outcome = AuthSelectionOutcome.NO_TARGET,
            filled = false,
            detail = "missing_target_index",
        )
        val targetNode = nodeMap[targetIdx] ?: return AutofillAttemptResult(
            outcome = AuthSelectionOutcome.NO_TARGET,
            filled = false,
            detail = "stale_target_node",
        )

        // Ensure clipboard holds the exact code right before pasting
        setClipboardOnMain(context, code, label)

        // Focus & click the input node (fallback to gesture tap if needed)
        targetNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val clicked = targetNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        if (!clicked) {
            val rect = Rect()
            targetNode.getBoundsInScreen(rect)
            if (!rect.isEmpty) {
                tap(rect.centerX().toFloat(), rect.centerY().toFloat())
            }
        }
        delay(100L)

        // Primary: ACTION_PASTE triggers native DOM paste events (works on React/Vue and segmented 8-box OTP forms)
        val pasted = targetNode.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        delay(200L)

        val (afterPkg, afterNodes, afterNodeMap) = collectAuthNodes()
        val afterSel = DeviceAuthAutofillHelper.selectCodeInputTarget(afterPkg, afterNodes, code)
        if (afterSel.outcome == AuthSelectionOutcome.ALREADY_FILLED) {
            return AutofillAttemptResult(
                outcome = AuthSelectionOutcome.TARGET_FOUND,
                filled = true,
                method = "paste",
                detail = selection.reason,
            )
        }

        val isSegmented = selection.segmentedBoxIndices.size >= 4
        if (pasted && isSegmented) {
            val anyPopulated = selection.segmentedBoxIndices.any { idx ->
                afterNodes.firstOrNull { it.index == idx }?.text?.isNotBlank() == true
            }
            if (anyPopulated) {
                return AutofillAttemptResult(
                    outcome = AuthSelectionOutcome.TARGET_FOUND,
                    filled = true,
                    method = "paste",
                    detail = "${selection.reason}:populated",
                )
            }
        }

        // Fallback for single-box inputs: ACTION_SET_TEXT on the refreshed node
        if (!isSegmented) {
            val freshTarget = afterSel.targetIndex?.let { afterNodeMap[it] } ?: targetNode
            val setArgs = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, code)
            }
            val setOk = freshTarget.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, setArgs)
            delay(150L)
            val (verifyPkg, verifyNodes, _) = collectAuthNodes()
            val verifySel = DeviceAuthAutofillHelper.selectCodeInputTarget(verifyPkg, verifyNodes, code)
            if (setOk || verifySel.outcome == AuthSelectionOutcome.ALREADY_FILLED) {
                return AutofillAttemptResult(
                    outcome = AuthSelectionOutcome.TARGET_FOUND,
                    filled = true,
                    method = "set_text",
                    detail = selection.reason,
                )
            }
        }

        return AutofillAttemptResult(
            outcome = AuthSelectionOutcome.TARGET_FOUND,
            filled = false,
            method = if (pasted) "paste_unverified" else "failed",
            detail = "${selection.reason}:paste=$pasted",
        )
    }

    private fun setClipboardOnMain(context: Context, code: String, label: String) {
        val appCtx = context.applicationContext
        val clipLabel = label.ifBlank { "Device auth code" }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            runCatching {
                val cm = appCtx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText(clipLabel, code))
            }
            return
        }
        val latch = java.util.concurrent.CountDownLatch(1)
        Handler(Looper.getMainLooper()).post {
            runCatching {
                val cm = appCtx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText(clipLabel, code))
            }
            latch.countDown()
        }
        latch.await(2, java.util.concurrent.TimeUnit.SECONDS)
    }

    private fun collectAuthNodes(maxNodes: Int = 220): Triple<String?, List<AuthUiNode>, Map<Int, AccessibilityNodeInfo>> {
        val root = rootInActiveWindow ?: return Triple(null, emptyList(), emptyMap())
        val pkg = root.packageName?.toString()
        val nodes = mutableListOf<AuthUiNode>()
        val nodeMap = HashMap<Int, AccessibilityNodeInfo>()

        fun visit(node: AccessibilityNodeInfo?) {
            if (node == null || nodes.size >= maxNodes) return
            if (node.isVisibleToUser) {
                val text = node.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                val hint = node.hintText?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                val desc = node.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                val editable = node.isEditable
                val clickable = node.isClickable
                val focusable = node.isFocusable
                val password = node.isPassword
                val focused = node.isFocused
                if (editable || text != null || hint != null || desc != null) {
                    val rect = Rect()
                    node.getBoundsInScreen(rect)
                    if (!rect.isEmpty) {
                        val idx = nodes.size
                        nodes.add(
                            AuthUiNode(
                                index = idx,
                                className = node.className?.toString() ?: "View",
                                text = text,
                                hintText = hint,
                                contentDesc = desc,
                                viewId = node.viewIdResourceName,
                                left = rect.left,
                                top = rect.top,
                                right = rect.right,
                                bottom = rect.bottom,
                                editable = editable,
                                clickable = clickable,
                                focusable = focusable,
                                password = password,
                                focused = focused,
                            )
                        )
                        if (editable) {
                            nodeMap[idx] = node
                        }
                    }
                }
            }
            for (i in 0 until node.childCount) {
                if (nodes.size >= maxNodes) break
                visit(node.getChild(i))
            }
        }

        visit(root)
        return Triple(pkg, nodes, nodeMap)
    }

    fun performNamedGlobalAction(action: String): Boolean {
        val code = when (action.lowercase()) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings" -> GLOBAL_ACTION_QUICK_SETTINGS
            "lock_screen" -> GLOBAL_ACTION_LOCK_SCREEN
            "take_screenshot" -> GLOBAL_ACTION_TAKE_SCREENSHOT
            "dismiss_notification_shade" ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE else return false
            else -> return false
        }
        return performGlobalAction(code)
    }

    suspend fun captureScreenshotBase64(maxEdge: Int = 1080, jpegQuality: Int = 75): Result<String> {
        val deferred = CompletableDeferred<Result<String>>()
        takeScreenshot(
            Display.DEFAULT_DISPLAY,
            mainExecutor,
            object : TakeScreenshotCallback {
                override fun onSuccess(screenshot: ScreenshotResult) {
                    try {
                        val hwBitmap = Bitmap.wrapHardwareBuffer(screenshot.hardwareBuffer, screenshot.colorSpace)
                        screenshot.hardwareBuffer.close()
                        if (hwBitmap == null) {
                            deferred.complete(Result.failure(IllegalStateException("Failed to wrap screenshot buffer")))
                            return
                        }
                        val swBitmap = hwBitmap.copy(Bitmap.Config.ARGB_8888, false)
                        hwBitmap.recycle()

                        val scaled = scaleDownIfNeeded(swBitmap, maxEdge)
                        if (scaled !== swBitmap) swBitmap.recycle()

                        val baos = ByteArrayOutputStream()
                        scaled.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(30, 95), baos)
                        scaled.recycle()

                        val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
                        deferred.complete(Result.success(b64))
                    } catch (e: Exception) {
                        deferred.complete(Result.failure(e))
                    }
                }

                override fun onFailure(errorCode: Int) {
                    deferred.complete(Result.failure(IllegalStateException("takeScreenshot failed with code $errorCode")))
                }
            }
        )
        return withTimeoutOrNull(5_000L) { deferred.await() }
            ?: Result.failure(IllegalStateException("takeScreenshot timed out"))
    }

    private suspend fun dispatchGestureSuspend(gesture: GestureDescription): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        val started = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    deferred.complete(true)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    deferred.complete(false)
                }
            },
            null
        )
        if (!started) return false
        return withTimeoutOrNull(5_000L) { deferred.await() } ?: false
    }

    private fun findFirstEditable(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isEditable && node.isVisibleToUser) return node
        for (i in 0 until node.childCount) {
            findFirstEditable(node.getChild(i))?.let { return it }
        }
        return null
    }

    private fun scaleDownIfNeeded(src: Bitmap, maxEdge: Int): Bitmap {
        val maxDim = maxOf(src.width, src.height)
        if (maxDim <= maxEdge) return src
        val ratio = maxEdge.toFloat() / maxDim.toFloat()
        val w = (src.width * ratio).toInt().coerceAtLeast(1)
        val h = (src.height * ratio).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(src, w, h, true)
    }
}

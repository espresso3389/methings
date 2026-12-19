package jp.espresso3389.methings.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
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

class AgentAccessibilityService : AccessibilityService() {

    companion object {
        private val _instance = MutableStateFlow<AgentAccessibilityService?>(null)
        val instance: StateFlow<AgentAccessibilityService?> = _instance.asStateFlow()
    }

    private val lastBoundsByIndex = ConcurrentHashMap<Int, Rect>()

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

    fun dumpUiTree(maxNodes: Int = 120): UiTreeSnapshot {
        val root = rootInActiveWindow
            ?: return UiTreeSnapshot(packageName = null, elements = emptyList())

        val pkg = root.packageName?.toString()
        val elements = mutableListOf<UiElement>()
        lastBoundsByIndex.clear()

        fun visit(node: AccessibilityNodeInfo?) {
            if (node == null || elements.size >= maxNodes) return
            if (node.isVisibleToUser) {
                val text = node.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                val desc = node.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                val clickable = node.isClickable
                val editable = node.isEditable
                val scrollable = node.isScrollable

                if (text != null || desc != null || clickable || editable || scrollable) {
                    val rect = Rect()
                    node.getBoundsInScreen(rect)
                    if (!rect.isEmpty) {
                        val idx = elements.size
                        lastBoundsByIndex[idx] = Rect(rect)
                        elements.add(
                            UiElement(
                                index = idx,
                                className = node.className?.toString() ?: "View",
                                text = text,
                                contentDesc = desc,
                                viewId = node.viewIdResourceName,
                                bounds = rect,
                                clickable = clickable,
                                editable = editable,
                                scrollable = scrollable,
                                checked = if (node.isCheckable) node.isChecked else null,
                            )
                        )
                    }
                }
            }
            for (i in 0 until node.childCount) {
                if (elements.size >= maxNodes) break
                visit(node.getChild(i))
            }
        }

        visit(root)
        return UiTreeSnapshot(packageName = pkg, elements = elements)
    }

    suspend fun tapNode(index: Int): Boolean {
        val rect = lastBoundsByIndex[index] ?: return false
        return tap(rect.centerX().toFloat(), rect.centerY().toFloat())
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

    fun typeText(text: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val target = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: findFirstEditable(root)
            ?: return false
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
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
            // Check whether segmented boxes received any characters (some sites mask or split asynchronously)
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

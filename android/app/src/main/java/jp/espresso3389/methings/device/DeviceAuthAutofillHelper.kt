package jp.espresso3389.methings.device

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import jp.espresso3389.methings.accessibility.AgentAccessibilityService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.net.URLDecoder
import java.util.UUID
import kotlin.math.abs

data class ParsedDeviceAuth(
    val url: String? = null,
    val code: String? = null,
)

data class AuthUiNode(
    val index: Int,
    val className: String,
    val text: String? = null,
    val hintText: String? = null,
    val contentDesc: String? = null,
    val viewId: String? = null,
    val left: Int = 0,
    val top: Int = 0,
    val right: Int = 0,
    val bottom: Int = 0,
    val editable: Boolean = false,
    val clickable: Boolean = false,
    val focusable: Boolean = false,
    val password: Boolean = false,
    val focused: Boolean = false,
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2
}

enum class AuthSelectionOutcome {
    NOT_BROWSER,
    ALREADY_FILLED,
    WAITING_FOR_LOGIN,
    NO_TARGET,
    TARGET_FOUND,
}

data class AuthNodeSelection(
    val outcome: AuthSelectionOutcome,
    val targetIndex: Int? = null,
    val segmentedBoxIndices: List<Int> = emptyList(),
    val reason: String = "",
)

data class AutofillAttemptResult(
    val outcome: AuthSelectionOutcome,
    val filled: Boolean = false,
    val method: String = "",
    val detail: String = "",
)

data class DeviceAuthStartResult(
    val ok: Boolean,
    val sessionId: String,
    val opened: String,
    val mode: String,
    val inTask: Boolean,
    val provider: String = "",
    val fallbackReason: String = "",
    val codeCopied: Boolean = false,
    val autofillStarted: Boolean = false,
    val autofillAvailable: Boolean = false,
    val state: String = "idle",
    val message: String = "",
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("ok", ok)
        put("session_id", sessionId)
        put("opened", opened)
        put("mode", mode)
        put("in_task", inTask)
        if (provider.isNotEmpty()) put("provider", provider)
        if (fallbackReason.isNotEmpty()) put("fallback_reason", fallbackReason)
        put("code_copied", codeCopied)
        put("autofill_started", autofillStarted)
        put("autofill_available", autofillAvailable)
        put("state", state)
        if (message.isNotEmpty()) put("message", message)
    }
}

/**
 * Pure, unit-testable parsing and Accessibility node selection rules for OAuth 2.0
 * Device Authorization Grant flows (Cloudflare CLI, GitHub CLI, AWS SSO, Codex/Claude, etc.).
 *
 * Security invariants:
 * - Never targets browser chrome / omnibox / URL bars.
 * - Never targets password, email, username, or search fields.
 * - Never clicks OAuth authorization / consent buttons (user remains human-in-the-loop).
 */
object DeviceAuthAutofillHelper {

    private val ANSI_REGEX = Regex("\u001B\\[[0-9;?]*[A-Za-z]")
    private val URL_REGEX = Regex("""https?://[^\s<>"'`)\]]+""")
    private val USER_CODE_QUERY_REGEX = Regex("""[?&](?:user_code|code)=([A-Za-z0-9%_-]{4,32})""", RegexOption.IGNORE_CASE)
    private val HYPHEN_CODE_REGEX = Regex("""\b([A-Z0-9]{4}-[A-Z0-9]{4}(?:-[A-Z0-9]{4})?)\b""")
    private val CODE_PROMPT_REGEX = Regex(
        """(?i)(?:one[- ]time\s+code|device\s+code|verification\s+code|activation\s+code|enter\s+(?:the\s+|this\s+)?code|paste\s+(?:the\s+|this\s+)?code|user\s+code|コード)\s*(?:[:：]\s*([A-Za-z0-9][A-Za-z0-9-]{3,23})?)?"""
    )
    private val TOKEN_LINE_REGEX = Regex("""^\s*([A-Za-z0-9][A-Za-z0-9-]{3,23})\s*$""")

    private val NON_CODE_WORDS = setOf(
        "http", "https", "code", "true", "false", "login", "verify", "oauth", "oauth2",
        "device", "please", "browser", "minutes", "minute", "seconds", "approve", "request",
        "press", "enter", "open", "visit", "copy", "paste", "github", "cloudflare", "google",
        "continue", "submit", "allow", "token", "error", "failed", "attempting", "starting",
    )

    private val AUTH_URL_HINTS = listOf(
        "device", "oauth", "verify", "activate", "activation", "login", "authorize", "signin", "sso",
    )

    private val KNOWN_BROWSER_PACKAGES = setOf(
        "com.android.chrome",
        "com.chrome.beta",
        "com.chrome.dev",
        "com.chrome.canary",
        "com.sec.android.app.sbrowser",
        "org.mozilla.firefox",
        "org.mozilla.firefox_beta",
        "org.mozilla.fenix",
        "com.brave.browser",
        "com.microsoft.emmx",
        "com.opera.browser",
        "com.opera.mini.native",
        "com.vivaldi.browser",
        "com.duckduckgo.mobile.android",
        "com.kiwibrowser.browser",
        "org.chromium.webview_shell",
    )

    private val BROWSER_CHROME_VIEW_IDS = listOf(
        "url_bar",
        "location_bar",
        "search_box",
        "search_box_text",
        "omnibox",
        "find_query",
        "toolbar",
        "address_bar",
        "url_field",
        "mozac_browser_toolbar",
        "tab_switcher",
    )

    private val SENSITIVE_FIELD_TOKENS = listOf(
        "password",
        "passphrase",
        "passcode",
        "email",
        "e-mail",
        "username",
        "user name",
        "user_name",
        "login_field",
        "phone",
        "mobile",
        "search",
        "query",
        "captcha",
        "パスワード",
        "メール",
        "検索",
        "電話番号",
    )

    private val CODE_FIELD_HINTS = listOf(
        "code",
        "otp",
        "verify",
        "verification",
        "device",
        "activation",
        "user_code",
        "token",
        "pin",
        "コード",
        "確認",
        "認証",
    )

    private val LOGIN_PAGE_HINTS = listOf(
        "sign in",
        "log in",
        "password",
        "forgot password",
        "email address",
        "サインイン",
        "ログイン",
        "パスワード",
    )

    fun stripAnsi(raw: String): String =
        raw.replace("\r\n", "\n")
            .replace("\r", "\n")
            .replace(ANSI_REGEX, "")

    fun normalizeCode(code: String): String =
        code.replace(Regex("[\\s-]+"), "").lowercase()

    internal fun isLikelyDeviceCode(candidate: String, hasExplicitContext: Boolean): Boolean {
        val clean = candidate.trim().trimEnd('.', ',', ';', ':', ')', ']', '"', '\'')
        if (clean.length !in 4..24) return false
        if (!clean.all { it.isLetterOrDigit() || it == '-' }) return false
        if (clean.startsWith("-") || clean.endsWith("-")) return false
        val lower = clean.lowercase()
        if (lower in NON_CODE_WORDS) return false
        // Exclude pure ISO year-month or dates like 2026-12 or 2026-12-19
        if (Regex("""^\d{4}-\d{2}(?:-\d{2})?$""").matches(clean)) return false
        val hasLetter = clean.any { it.isLetter() }
        val hasDigit = clean.any { it.isDigit() }
        val hasUpper = clean.any { it.isUpperCase() }
        val hasLower = clean.any { it.isLowerCase() }
        if (hasExplicitContext) {
            return (hasLetter || hasDigit) && (hasUpper || hasDigit || clean.contains('-'))
        }
        // Without explicit prompt context, require a hyphenated code with at least one letter or digit mix
        return clean.contains('-') && (hasLetter || hasDigit) && (hasUpper || hasDigit) && !(hasLower && !hasDigit)
    }

    /**
     * Extracts the verification URL and one-time user code from raw CLI output.
     */
    fun parseCliOutput(raw: String): ParsedDeviceAuth {
        val clean = stripAnsi(raw)
        if (clean.isBlank()) return ParsedDeviceAuth()

        val urls = URL_REGEX.findAll(clean)
            .map { it.value.trimEnd('.', ',', ';', ':', ')', ']', '"', '\'') }
            .distinct()
            .toList()

        val bestUrl = urls.maxByOrNull { url ->
            val lower = url.lowercase()
            var score = 0
            for (hint in AUTH_URL_HINTS) {
                if (lower.contains(hint)) score += 10
            }
            if (lower.contains("user_code=")) score += 20
            if (lower.startsWith("https://")) score += 2
            score
        }

        // Priority 1: user_code= query param in the URL
        val queryCode = bestUrl?.let { u ->
            USER_CODE_QUERY_REGEX.find(u)?.groupValues?.getOrNull(1)?.let { encoded ->
                runCatching { URLDecoder.decode(encoded, "UTF-8") }.getOrDefault(encoded)
            }
        }?.takeIf { isLikelyDeviceCode(it, hasExplicitContext = true) }

        if (queryCode != null) {
            return ParsedDeviceAuth(url = bestUrl, code = queryCode)
        }

        // Priority 2: Explicit prompt line ("enter the code:", "one-time code:", etc.)
        val lines = clean.lines()
        var contextCode: String? = null
        for (i in lines.indices) {
            val line = lines[i]
            val m = CODE_PROMPT_REGEX.find(line) ?: continue
            val inlineCandidate = m.groupValues.getOrNull(1)?.trim().orEmpty()
            if (inlineCandidate.isNotEmpty() && isLikelyDeviceCode(inlineCandidate, hasExplicitContext = true)) {
                contextCode = inlineCandidate
                break
            }
            // Look ahead up to 3 lines for a standalone code token (e.g. Cloudflare CLI format)
            for (j in (i + 1)..minOf(lines.lastIndex, i + 3)) {
                val nextLine = lines[j].trim()
                if (nextLine.isEmpty()) continue
                val tm = TOKEN_LINE_REGEX.matchEntire(nextLine)
                val token = tm?.groupValues?.getOrNull(1)?.trim().orEmpty()
                if (token.isNotEmpty() && isLikelyDeviceCode(token, hasExplicitContext = true)) {
                    contextCode = token
                    break
                }
                // Stop scanning past a non-empty descriptive sentence
                break
            }
            if (contextCode != null) break
        }

        if (contextCode != null) {
            return ParsedDeviceAuth(url = bestUrl, code = contextCode)
        }

        // Priority 3: Standalone hyphenated device code like A1B2-C3D4
        val hyphenCode = HYPHEN_CODE_REGEX.findAll(clean)
            .map { it.groupValues[1] }
            .firstOrNull { isLikelyDeviceCode(it, hasExplicitContext = false) }

        return ParsedDeviceAuth(url = bestUrl, code = hyphenCode)
    }

    fun isBrowserPackage(packageName: String?): Boolean {
        val pkg = packageName?.trim()?.lowercase().orEmpty()
        if (pkg.isEmpty()) return false
        if (pkg.startsWith("jp.espresso3389.methings")) return false
        if (pkg == "com.android.systemui" || pkg == "android") return false
        if (pkg in KNOWN_BROWSER_PACKAGES) return true
        return pkg.contains("browser") || pkg.contains("chrome") || pkg.contains("webview")
    }

    fun isBrowserChromeNode(node: AuthUiNode): Boolean {
        val id = node.viewId?.substringAfterLast('/')?.lowercase().orEmpty()
        if (id.isNotEmpty() && BROWSER_CHROME_VIEW_IDS.any { id.contains(it) }) {
            return true
        }
        val desc = node.contentDesc?.lowercase().orEmpty()
        if (desc.contains("address bar") || desc.contains("search or type web address") || desc.contains("アドレスバー")) {
            return true
        }
        val txt = node.text?.trim()?.lowercase().orEmpty()
        if (node.top in 0..260 && (txt.startsWith("http://") || txt.startsWith("https://") ||
                (txt.contains("/") && txt.contains(".") && !txt.contains(" ")))
        ) {
            return true
        }
        return false
    }

    fun isCodeInputHint(node: AuthUiNode): Boolean {
        val meta = listOfNotNull(
            node.viewId?.substringAfterLast('/'),
            node.hintText,
            node.contentDesc,
        ).joinToString(" ").lowercase()
        if (meta.isEmpty()) return false
        return CODE_FIELD_HINTS.any { meta.contains(it) }
    }

    fun isSensitiveOrNonCodeField(node: AuthUiNode): Boolean {
        if (node.password) return true
        val meta = listOfNotNull(
            node.viewId?.substringAfterLast('/'),
            node.hintText,
            node.contentDesc,
        ).joinToString(" ").lowercase()
        if (meta.isEmpty()) return false
        if (SENSITIVE_FIELD_TOKENS.any { meta.contains(it) }) {
            // Only allow if explicitly labeled as a code/OTP field AND NOT password/email
            val hardSensitive = meta.contains("password") || meta.contains("passphrase") ||
                meta.contains("email") || meta.contains("e-mail") || meta.contains("パスワード") || meta.contains("メール")
            if (hardSensitive) return true
            return !isCodeInputHint(node)
        }
        return false
    }

    private fun findSegmentedOtpRows(candidates: List<AuthUiNode>): List<List<AuthUiNode>> {
        if (candidates.size < 4) return emptyList()
        val sorted = candidates.sortedWith(compareBy<AuthUiNode> { it.top }.thenBy { it.left })
        val rows = mutableListOf<MutableList<AuthUiNode>>()
        for (node in sorted) {
            val match = rows.firstOrNull { row ->
                val ref = row.first()
                val tol = maxOf(40, minOf(ref.height, node.height).coerceAtLeast(24))
                abs(ref.centerY - node.centerY) <= tol
            }
            if (match != null) {
                match.add(node)
            } else {
                rows.add(mutableListOf(node))
            }
        }
        return rows
            .map { row -> row.sortedBy { it.left } }
            .filter { row -> row.size in 4..12 }
    }

    /**
     * Selects the safest editable input node on a browser verification screen to receive [code].
     */
    fun selectCodeInputTarget(
        packageName: String?,
        nodes: List<AuthUiNode>,
        code: String,
    ): AuthNodeSelection {
        if (!isBrowserPackage(packageName)) {
            return AuthNodeSelection(
                outcome = AuthSelectionOutcome.NOT_BROWSER,
                reason = "active_package=${packageName ?: "unknown"}",
            )
        }

        val normalizedTarget = normalizeCode(code)
        val editableWebNodes = nodes.filter { it.editable && !isBrowserChromeNode(it) }

        if (editableWebNodes.isEmpty()) {
            return AuthNodeSelection(
                outcome = AuthSelectionOutcome.NO_TARGET,
                reason = "no_editable_web_inputs",
            )
        }

        // Check if code is already filled in a single field
        if (normalizedTarget.isNotEmpty()) {
            val alreadySingle = editableWebNodes.any { node ->
                val t = node.text?.let { normalizeCode(it) }.orEmpty()
                t.isNotEmpty() && t == normalizedTarget
            }
            if (alreadySingle) {
                return AuthNodeSelection(
                    outcome = AuthSelectionOutcome.ALREADY_FILLED,
                    reason = "single_field_matches_code",
                )
            }
        }

        val sensitiveNodes = editableWebNodes.filter { isSensitiveOrNonCodeField(it) }
        val candidateNodes = editableWebNodes.filterNot { isSensitiveOrNonCodeField(it) }

        // Check if segmented OTP row is already filled or ready to fill
        val segmentedRows = findSegmentedOtpRows(candidateNodes)
        if (segmentedRows.isNotEmpty()) {
            val bestRow = segmentedRows.maxByOrNull { row ->
                row.count { isCodeInputHint(it) } * 10 + row.size
            }!!
            if (normalizedTarget.isNotEmpty()) {
                val combined = normalizeCode(bestRow.joinToString("") { it.text.orEmpty() })
                if (combined == normalizedTarget) {
                    return AuthNodeSelection(
                        outcome = AuthSelectionOutcome.ALREADY_FILLED,
                        segmentedBoxIndices = bestRow.map { it.index },
                        reason = "segmented_boxes_match_code",
                    )
                }
            }
            val target = bestRow.firstOrNull { it.text.isNullOrBlank() } ?: bestRow.first()
            return AuthNodeSelection(
                outcome = AuthSelectionOutcome.TARGET_FOUND,
                targetIndex = target.index,
                segmentedBoxIndices = bestRow.map { it.index },
                reason = "segmented_otp_row(${bestRow.size})",
            )
        }

        // Explicit code-hinted input (works even if a search box is elsewhere, as long as not sensitive)
        val hinted = candidateNodes.filter { isCodeInputHint(it) }
        if (hinted.isNotEmpty()) {
            val target = hinted.firstOrNull { it.focused }
                ?: hinted.firstOrNull { it.text.isNullOrBlank() }
                ?: hinted.first()
            return AuthNodeSelection(
                outcome = AuthSelectionOutcome.TARGET_FOUND,
                targetIndex = target.index,
                reason = "code_hint_match",
            )
        }

        // Defer cleanly while user is signing in (password / email / username field visible)
        val hasLoginCredentialField = sensitiveNodes.any { n ->
            n.password || listOfNotNull(n.viewId, n.hintText, n.contentDesc)
                .joinToString(" ")
                .lowercase()
                .let { m ->
                    m.contains("password") || m.contains("email") || m.contains("e-mail") ||
                        m.contains("username") || m.contains("パスワード") || m.contains("メール")
                }
        }
        if (hasLoginCredentialField) {
            return AuthNodeSelection(
                outcome = AuthSelectionOutcome.WAITING_FOR_LOGIN,
                reason = "credential_field_visible",
            )
        }

        if (candidateNodes.isEmpty()) {
            return AuthNodeSelection(
                outcome = AuthSelectionOutcome.NO_TARGET,
                reason = "only_excluded_inputs_visible",
            )
        }

        // Single generic editable input on a clean verification page
        if (candidateNodes.size == 1) {
            val pageText = nodes.asSequence()
                .filter { !it.editable }
                .mapNotNull { it.text ?: it.contentDesc }
                .joinToString(" ")
                .lowercase()
            val looksLikeLoginOnly = LOGIN_PAGE_HINTS.any { pageText.contains(it) } &&
                CODE_FIELD_HINTS.none { pageText.contains(it) }
            if (looksLikeLoginOnly) {
                return AuthNodeSelection(
                    outcome = AuthSelectionOutcome.WAITING_FOR_LOGIN,
                    reason = "login_page_without_code_prompt",
                )
            }
            return AuthNodeSelection(
                outcome = AuthSelectionOutcome.TARGET_FOUND,
                targetIndex = candidateNodes.first().index,
                reason = "single_generic_web_input",
            )
        }

        // Multiple generic inputs: only target if the page clearly shows a device/verification code prompt
        val pageText = nodes.asSequence()
            .filter { !it.editable }
            .mapNotNull { it.text ?: it.contentDesc }
            .joinToString(" ")
            .lowercase()
        if (CODE_FIELD_HINTS.any { pageText.contains(it) }) {
            val target = candidateNodes.firstOrNull { it.focused }
                ?: candidateNodes.firstOrNull { it.text.isNullOrBlank() }
                ?: candidateNodes.first()
            return AuthNodeSelection(
                outcome = AuthSelectionOutcome.TARGET_FOUND,
                targetIndex = target.index,
                reason = "page_code_prompt_with_generic_input",
            )
        }

        return AuthNodeSelection(
            outcome = AuthSelectionOutcome.NO_TARGET,
            reason = "ambiguous_multiple_inputs",
        )
    }
}

/**
 * Coordinates non-blocking OAuth Device Flow browser launch + Accessibility one-time code auto-paste.
 *
 * Returns immediately so agent turns never block while waiting for the user to approve in the browser.
 * Never clicks final OAuth consent / Allow / Authorize buttons.
 */
object DeviceAuthAutofillController {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val lock = Any()

    @Volatile private var activeJob: Job? = null
    @Volatile private var sessionId: String = ""
    @Volatile private var activeUrl: String = ""
    @Volatile private var activeLabel: String = ""
    @Volatile private var state: String = "idle"
    @Volatile private var detail: String = ""
    @Volatile private var method: String = ""
    @Volatile private var attempts: Int = 0
    @Volatile private var startedAtMs: Long = 0L
    @Volatile private var updatedAtMs: Long = 0L

    private fun copyCodeToClipboardSync(context: Context, code: String, label: String): Boolean {
        if (code.isBlank()) return false
        val appCtx = context.applicationContext
        val clipLabel = label.ifBlank { "Device auth code" }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return runCatching {
                val cm = appCtx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText(clipLabel, code))
                cm != null
            }.getOrDefault(false)
        }
        val latch = java.util.concurrent.CountDownLatch(1)
        var ok = false
        Handler(Looper.getMainLooper()).post {
            ok = runCatching {
                val cm = appCtx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText(clipLabel, code))
                cm != null
            }.getOrDefault(false)
            latch.countDown()
        }
        latch.await(3, java.util.concurrent.TimeUnit.SECONDS)
        return ok
    }

    /**
     * Copies [code] (if present), opens [url] in Chrome Custom Tabs, and starts a non-blocking
     * Accessibility watcher that auto-pastes [code] into the verification input once visible.
     */
    fun start(
        context: Context,
        url: String,
        code: String? = null,
        label: String = "",
        customTab: Boolean = true,
        autoFill: Boolean = true,
        timeoutSec: Int = 90,
    ): DeviceAuthStartResult {
        val cleanUrl = url.trim()
        require(cleanUrl.isNotEmpty()) { "url is required" }
        val cleanCode = code?.trim().orEmpty()
        val cleanLabel = label.trim()

        val copied = if (cleanCode.isNotEmpty()) {
            copyCodeToClipboardSync(context, cleanCode, cleanLabel)
        } else {
            false
        }

        val openRes = AppFocusBrowserHelper.openUrl(
            context = context,
            url = cleanUrl,
            customTab = customTab,
        )

        val a11yAvailable = AgentAccessibilityService.instance.value != null
        val sid = UUID.randomUUID().toString().replace("-", "").take(12)

        if (!autoFill || cleanCode.isEmpty()) {
            synchronized(lock) {
                activeJob?.cancel()
                activeJob = null
                sessionId = sid
                activeUrl = cleanUrl
                activeLabel = cleanLabel
                state = if (cleanCode.isEmpty()) "opened_no_code" else "opened_manual"
                detail = if (cleanCode.isEmpty()) "Opened verification URL without a device code." else "Opened verification URL (auto_fill=false)."
                method = ""
                attempts = 0
                startedAtMs = System.currentTimeMillis()
                updatedAtMs = startedAtMs
            }
            return DeviceAuthStartResult(
                ok = true,
                sessionId = sid,
                opened = openRes.opened,
                mode = openRes.mode,
                inTask = openRes.inTask,
                provider = openRes.provider,
                fallbackReason = openRes.fallbackReason,
                codeCopied = copied,
                autofillStarted = false,
                autofillAvailable = a11yAvailable,
                state = state,
                message = detail,
            )
        }

        if (!a11yAvailable) {
            synchronized(lock) {
                activeJob?.cancel()
                activeJob = null
                sessionId = sid
                activeUrl = cleanUrl
                activeLabel = cleanLabel
                state = "unavailable"
                detail = "Accessibility service is off; code copied to clipboard for manual paste."
                method = ""
                attempts = 0
                startedAtMs = System.currentTimeMillis()
                updatedAtMs = startedAtMs
            }
            return DeviceAuthStartResult(
                ok = true,
                sessionId = sid,
                opened = openRes.opened,
                mode = openRes.mode,
                inTask = openRes.inTask,
                provider = openRes.provider,
                fallbackReason = openRes.fallbackReason,
                codeCopied = copied,
                autofillStarted = false,
                autofillAvailable = false,
                state = "unavailable",
                message = detail,
            )
        }

        launchWatcher(
            context = context.applicationContext,
            sid = sid,
            url = cleanUrl,
            code = cleanCode,
            label = cleanLabel,
            timeoutSec = timeoutSec,
        )

        return DeviceAuthStartResult(
            ok = true,
            sessionId = sid,
            opened = openRes.opened,
            mode = openRes.mode,
            inTask = openRes.inTask,
            provider = openRes.provider,
            fallbackReason = openRes.fallbackReason,
            codeCopied = copied,
            autofillStarted = true,
            autofillAvailable = true,
            state = "waiting_browser",
            message = "Opened verification page and started Accessibility code auto-paste watcher (consent buttons are never auto-clicked).",
        )
    }

    /**
     * Starts only the background Accessibility auto-paste watcher when the caller
     * (e.g., TermuxBootstrapManager) has already copied the code and launched Chrome Custom Tabs.
     */
    fun startAutofillOnly(
        context: Context,
        url: String,
        code: String,
        label: String = "",
        timeoutSec: Int = 90,
    ): Boolean {
        val cleanCode = code.trim()
        if (cleanCode.isEmpty()) return false
        if (AgentAccessibilityService.instance.value == null) return false
        val sid = UUID.randomUUID().toString().replace("-", "").take(12)
        launchWatcher(
            context = context.applicationContext,
            sid = sid,
            url = url.trim(),
            code = cleanCode,
            label = label.trim(),
            timeoutSec = timeoutSec,
        )
        return true
    }

    private fun launchWatcher(
        context: Context,
        sid: String,
        url: String,
        code: String,
        label: String,
        timeoutSec: Int,
    ) {
        val clampedTimeoutMs = timeoutSec.coerceIn(10, 300) * 1000L
        val now = System.currentTimeMillis()
        synchronized(lock) {
            activeJob?.cancel()
            sessionId = sid
            activeUrl = url
            activeLabel = label
            state = "waiting_browser"
            detail = "Waiting for browser verification page"
            method = ""
            attempts = 0
            startedAtMs = now
            updatedAtMs = now

            activeJob = scope.launch {
                val deadline = System.currentTimeMillis() + clampedTimeoutMs
                var sawBrowser = false
                // Brief initial delay to let Custom Tab animate onto screen
                delay(450L)

                while (isActive && System.currentTimeMillis() < deadline) {
                    val svc = AgentAccessibilityService.instance.value
                    if (svc == null) {
                        updateState(sid, "unavailable", "Accessibility service disconnected")
                        return@launch
                    }

                    if (sawBrowser && AppFocusBrowserHelper.isActivityForeground()) {
                        updateState(sid, "returned_to_app", "User returned to me.things")
                        return@launch
                    }

                    attempts += 1
                    val attempt = runCatching {
                        svc.tryAutofillDeviceCode(code = code, context = context, label = label)
                    }.getOrElse { e ->
                        AutofillAttemptResult(
                            outcome = AuthSelectionOutcome.NO_TARGET,
                            filled = false,
                            detail = "${e.javaClass.simpleName}: ${e.message}",
                        )
                    }

                    when (attempt.outcome) {
                        AuthSelectionOutcome.NOT_BROWSER -> {
                            updateState(sid, "waiting_browser", attempt.detail)
                        }
                        AuthSelectionOutcome.WAITING_FOR_LOGIN -> {
                            sawBrowser = true
                            updateState(sid, "waiting_login", "Waiting for user sign-in before device code screen")
                        }
                        AuthSelectionOutcome.ALREADY_FILLED -> {
                            sawBrowser = true
                            updateState(sid, "filled", "Device code already filled", "already_filled")
                            return@launch
                        }
                        AuthSelectionOutcome.TARGET_FOUND -> {
                            sawBrowser = true
                            if (attempt.filled) {
                                updateState(sid, "filled", attempt.detail, attempt.method)
                                return@launch
                            } else {
                                updateState(sid, "retrying", attempt.detail, attempt.method)
                            }
                        }
                        AuthSelectionOutcome.NO_TARGET -> {
                            sawBrowser = true
                            updateState(sid, "waiting_input", attempt.detail)
                        }
                    }

                    delay(500L)
                }

                if (isActive) {
                    updateState(sid, "timeout", "Timed out waiting for device code input field")
                }
            }
        }
    }

    private fun updateState(sid: String, newState: String, newDetail: String, newMethod: String = "") {
        synchronized(lock) {
            if (sessionId != sid) return
            state = newState
            detail = newDetail
            if (newMethod.isNotEmpty()) method = newMethod
            updatedAtMs = System.currentTimeMillis()
        }
    }

    fun status(): JSONObject = synchronized(lock) {
        JSONObject().apply {
            put("ok", true)
            put("session_id", sessionId)
            put("active", activeJob?.isActive == true)
            put("state", state)
            put("url", activeUrl)
            if (activeLabel.isNotEmpty()) put("label", activeLabel)
            if (method.isNotEmpty()) put("method", method)
            if (detail.isNotEmpty()) put("detail", detail)
            put("attempts", attempts)
            put("autofill_available", AgentAccessibilityService.instance.value != null)
            put("started_at_ms", startedAtMs)
            put("updated_at_ms", updatedAtMs)
        }
    }

    fun cancel(): JSONObject = synchronized(lock) {
        val wasActive = activeJob?.isActive == true
        activeJob?.cancel()
        activeJob = null
        if (wasActive || state.startsWith("waiting") || state == "retrying") {
            state = "canceled"
            detail = "Canceled"
            updatedAtMs = System.currentTimeMillis()
        }
        JSONObject().apply {
            put("ok", true)
            put("canceled", wasActive)
            put("state", state)
        }
    }
}

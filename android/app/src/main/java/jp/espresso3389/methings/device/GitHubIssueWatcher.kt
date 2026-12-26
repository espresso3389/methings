package jp.espresso3389.methings.device

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import jp.espresso3389.methings.ui.MainActivity
import jp.espresso3389.methings.util.AtomicFiles
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

data class TrackedGitHubIssue(
    val repo: String, // "owner/repo"
    val number: Int,
    val title: String = "",
    val url: String = "",
    val sessionId: String = "",
    val originHandle: String = "",
    val state: String = "open", // "open" | "closed"
    val lastCommentId: Long = 0L,
    val issueEtag: String = "",
    val commentsEtag: String = "",
    val lastCheckedMs: Long = 0L,
    val createdAtMs: Long = System.currentTimeMillis(),
) {
    val key: String get() = "${repo.lowercase()}#$number"

    fun toJson(): JSONObject = JSONObject().apply {
        put("repo", repo)
        put("number", number)
        put("title", title)
        put("url", url.ifBlank { "https://github.com/$repo/issues/$number" })
        put("session_id", sessionId)
        put("origin_handle", originHandle)
        put("state", state)
        put("last_comment_id", lastCommentId)
        put("issue_etag", issueEtag)
        put("comments_etag", commentsEtag)
        put("last_checked_ms", lastCheckedMs)
        put("created_at_ms", createdAtMs)
    }

    companion object {
        fun fromJson(obj: JSONObject): TrackedGitHubIssue? {
            val repo = obj.optString("repo", "").trim()
            val num = obj.optInt("number", 0)
            if (repo.isEmpty() || !repo.contains('/') || num <= 0) return null
            return TrackedGitHubIssue(
                repo = repo,
                number = num,
                title = obj.optString("title", ""),
                url = obj.optString("url", ""),
                sessionId = obj.optString("session_id", ""),
                originHandle = obj.optString("origin_handle", ""),
                state = obj.optString("state", "open"),
                lastCommentId = obj.optLong("last_comment_id", 0L),
                issueEtag = obj.optString("issue_etag", ""),
                commentsEtag = obj.optString("comments_etag", ""),
                lastCheckedMs = obj.optLong("last_checked_ms", 0L),
                createdAtMs = obj.optLong("created_at_ms", System.currentTimeMillis()),
            )
        }
    }
}

data class GitHubHttpReply(
    val status: Int,
    val body: String,
    val etag: String = "",
)

data class GitHubNotificationPayload(
    val repo: String,
    val number: Int,
    val title: String,
    val url: String,
    val sessionId: String,
    val state: String,
    val stateChanged: Boolean,
    val newCommentCount: Int,
    val latestAuthor: String,
    val latestAuthorTrust: String, // "self" | "owner" | "external"
    val latestBodyExcerpt: String,
    val latestBodyFull: String = "",
    val latestCommentUrl: String,
    val autoReacted: Boolean = false,
    val updatedAtMs: Long,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("repo", repo)
        put("number", number)
        put("title", title)
        put("url", url)
        put("session_id", sessionId)
        put("state", state)
        put("state_changed", stateChanged)
        put("new_comment_count", newCommentCount)
        put("latest_author", latestAuthor)
        put("latest_author_trust", latestAuthorTrust)
        put("latest_body_excerpt", latestBodyExcerpt)
        put("latest_comment_url", latestCommentUrl)
        put("auto_reacted", autoReacted)
        put("updated_at_ms", updatedAtMs)
    }
}

/**
 * Hybrid GitHub Issue watcher (Pull with ETag + Signal-Only Push wakeup):
 * - Startup/foreground pull guarded by cooldown (default 5 min) + 15s initial settle delay.
 * - Low-frequency periodic pull every 3 hours when tracked issues exist.
 * - Real-time per-issue pull (30s debounce) when Cloudflare Worker sends a verified `github_wakeup` signal.
 * - Delivers strictly READ-ONLY notification cards to the originating chat session (NEVER auto-executes tools).
 */
class GitHubIssueWatcher internal constructor(
    private val storeFile: File,
    private val myGitHubUsernameProvider: () -> String,
    private val localHandleProvider: () -> String = { "" },
    private val autoReactEnabledProvider: () -> Boolean = { false },
    private val onNotification: (GitHubNotificationPayload) -> Unit,
    private val postSystemNotification: ((GitHubNotificationPayload) -> Unit)? = null,
    private val httpFetcher: ((url: String, etag: String) -> GitHubHttpReply)? = null,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    constructor(
        context: Context,
        myGitHubUsernameProvider: () -> String,
        localHandleProvider: () -> String = { "" },
        autoReactEnabledProvider: () -> Boolean = { false },
        onNotification: (GitHubNotificationPayload) -> Unit,
    ) : this(
        storeFile = File(context.filesDir, "github_tracked_issues.json"),
        myGitHubUsernameProvider = myGitHubUsernameProvider,
        localHandleProvider = localHandleProvider,
        autoReactEnabledProvider = autoReactEnabledProvider,
        onNotification = onNotification,
        postSystemNotification = { ev -> postAndroidNotification(context, ev) },
    )

    companion object {
        const val MIN_AUTO_POLL_COOLDOWN_MS = 5L * 60_000L // 5 min between auto polls
        const val INITIAL_STARTUP_DELAY_MS = 15_000L // 15s settle after boot
        const val PERIODIC_POLL_INTERVAL_MS = 3L * 60L * 60_000L // 3 hours
        const val PUSH_WAKEUP_DEBOUNCE_MS = 5_000L // 5s per-issue debounce
        const val MAX_TRACKED_ISSUES = 40
        private const val GH_NOTIF_CHANNEL_ID = "methings_github_updates"
        private val ORIGIN_MARKER_RX = Regex("""<!--\s*methings-origin:\s*(\{[^\n]+\})\s*-->""")
        private val NOTIFY_TOKEN_RX = Regex("""<!--\s*methings-notify:\s*(mt1\.([A-Za-z0-9_-]+)\.[A-Za-z0-9_-]+)\s*-->""")

        /**
         * Returns true when a comment posted under `myGitHubUser` carries this device's own
         * `methings-origin` metadata or `mt1` signed notify token payload (`h` / `s`), proving
         * it was generated by this device's AI agent rather than the human user on GitHub Web.
         */
        fun isOwnAgentComment(
            commentAuthor: String,
            commentBody: String,
            myGitHubUser: String,
            localHandle: String,
            sessionId: String,
        ): Boolean {
            val cleanMe = myGitHubUser.trim()
            if (cleanMe.isNotEmpty() && !commentAuthor.trim().equals(cleanMe, ignoreCase = true)) {
                return false
            }
            val cleanHandle = localHandle.trim().removePrefix("@")
            val cleanSid = sessionId.trim()

            // 1. Check embedded mt1 JWT-like notify token payload (Base64URL JSON: {t, gh, h, s, exp})
            val tokMatch = NOTIFY_TOKEN_RX.find(commentBody)
            if (tokMatch != null) {
                val payloadJson = runCatching {
                    val b64 = tokMatch.groupValues[2]
                    val raw = java.util.Base64.getUrlDecoder().decode(b64)
                    JSONObject(String(raw, StandardCharsets.UTF_8))
                }.getOrNull()
                if (payloadJson != null) {
                    val tokH = payloadJson.optString("h", "").trim().removePrefix("@")
                    val tokS = payloadJson.optString("s", "").trim()
                    if ((cleanHandle.isNotEmpty() && tokH.equals(cleanHandle, ignoreCase = true)) ||
                        (cleanSid.isNotEmpty() && tokS == cleanSid)
                    ) {
                        return true
                    }
                }
            }

            // 2. Check embedded methings-origin JSON marker ({handle, session_id, app_version})
            val origMatch = ORIGIN_MARKER_RX.find(commentBody)
            if (origMatch != null) {
                val origJson = runCatching { JSONObject(origMatch.groupValues[1]) }.getOrNull()
                if (origJson != null) {
                    val origH = origJson.optString("handle", "").trim().removePrefix("@")
                    val origS = origJson.optString("session_id", "").trim()
                    if ((cleanHandle.isNotEmpty() && origH.equals(cleanHandle, ignoreCase = true)) ||
                        (cleanSid.isNotEmpty() && origS == cleanSid)
                    ) {
                        return true
                    }
                }
            }
            return false
        }

        fun shouldAutoReact(
            newCommentCount: Int,
            latestAuthorTrust: String,
            stateChanged: Boolean,
            autoReactEnabled: Boolean = true,
        ): Boolean {
            if (!autoReactEnabled) return false
            if (newCommentCount > 0) {
                return latestAuthorTrust == "self" || latestAuthorTrust == "owner"
            }
            return stateChanged
        }

        fun normalizeRepo(repo: String): String {
            val clean = repo.trim().removePrefix("https://github.com/").removePrefix("http://github.com/").trim('/')
            val parts = clean.split('/').filter { it.isNotBlank() }
            return if (parts.size >= 2) "${parts[0]}/${parts[1]}" else ""
        }

        fun classifyAuthorTrust(authorLogin: String, authorAssociation: String, myGitHubUser: String): String {
            val cleanAuthor = authorLogin.trim()
            val cleanMe = myGitHubUser.trim()
            if (cleanMe.isNotEmpty() && cleanAuthor.equals(cleanMe, ignoreCase = true)) return "self"
            val assoc = authorAssociation.trim().uppercase()
            if (assoc in setOf("OWNER", "MEMBER", "COLLABORATOR")) return "owner"
            return "external"
        }

        /**
         * Builds the safe public Issue footer (NEVER includes relaySid, E2EE keys, or access tokens).
         */
        fun buildIssueOriginFooter(
            handle: String,
            sessionId: String,
            appVersion: String,
            notifyToken: String = "",
        ): String {
            val cleanHandle = handle.trim().removePrefix("@").ifEmpty { "device" }
            val cleanSid = sessionId.trim()
            val cleanVer = appVersion.trim()
            val originJson = JSONObject().apply {
                put("handle", cleanHandle)
                if (cleanSid.isNotEmpty()) put("session_id", cleanSid)
                if (cleanVer.isNotEmpty()) put("app_version", cleanVer)
            }
            val ref = if (cleanSid.isNotEmpty()) "@$cleanHandle#$cleanSid" else "@$cleanHandle"
            val verPart = if (cleanVer.isNotEmpty()) " · v$cleanVer" else ""
            return buildString {
                appendLine()
                appendLine("<!-- methings-origin: $originJson -->")
                if (notifyToken.trim().startsWith("mt1.")) {
                    appendLine("<!-- methings-notify: ${notifyToken.trim()} -->")
                }
                append("<sub>Reported via me.things (`$ref`$verPart)</sub>")
            }
        }

        private fun postAndroidNotification(context: Context, ev: GitHubNotificationPayload) {
            runCatching {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    val ch = NotificationChannel(
                        GH_NOTIF_CHANNEL_ID,
                        "GitHub Issue Updates",
                        NotificationManager.IMPORTANCE_DEFAULT,
                    ).apply {
                        description = "Read-only alerts when tracked GitHub Issues receive comments or close."
                    }
                    nm.createNotificationChannel(ch)
                }
                val intent = Intent(context, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    if (ev.sessionId.isNotBlank()) {
                        putExtra(MainActivity.EXTRA_OPEN_SESSION_ID, ev.sessionId)
                    }
                }
                val pi = PendingIntent.getActivity(
                    context,
                    (ev.repo.hashCode() * 31 + ev.number) and 0x7fffffff,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                val trustTag = when (ev.latestAuthorTrust) {
                    "owner" -> "[Owner] "
                    "self" -> ""
                    else -> "[External] "
                }
                val title = "${ev.repo} #${ev.number}"
                val body = when {
                    ev.newCommentCount > 0 -> "$trustTag@${ev.latestAuthor} (+${ev.newCommentCount}): ${ev.latestBodyExcerpt.take(120)}"
                    ev.stateChanged -> "Status changed to ${ev.state.uppercase()}: ${ev.title}"
                    else -> ev.title
                }
                val notif = NotificationCompat.Builder(context, GH_NOTIF_CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setContentTitle(title)
                    .setContentText(body)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                    .setAutoCancel(true)
                    .setContentIntent(pi)
                    .build()
                nm.notify((ev.repo.hashCode() * 31 + ev.number) and 0x7fffffff, notif)
            }
        }
    }

    private val lock = Any()
    private val tracked = LinkedHashMap<String, TrackedGitHubIssue>()
    private val lastWakeupByKey = ConcurrentHashMap<String, Long>()
    @Volatile private var lastAutoPollMs: Long = 0L
    @Volatile private var periodicTask: ScheduledFuture<*>? = null

    private val exec = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "methings-gh-watcher").apply { isDaemon = true }
    }

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    init {
        loadFromDisk()
    }

    fun startPeriodicPolling() {
        synchronized(lock) {
            if (periodicTask != null) return
            // First startup check after 15s settle delay, then every 3 hours
            periodicTask = exec.scheduleWithFixedDelay(
                { runCatching { pollAutoIfDue() } },
                INITIAL_STARTUP_DELAY_MS,
                PERIODIC_POLL_INTERVAL_MS,
                TimeUnit.MILLISECONDS,
            )
        }
    }

    fun onAppForeground() {
        exec.execute { runCatching { pollAutoIfDue() } }
    }

    fun onPushWakeup(repoRaw: String, number: Int) {
        val repo = normalizeRepo(repoRaw)
        if (repo.isEmpty() || number <= 0) return
        val key = "${repo.lowercase()}#$number"
        val now = clockMs()
        val prev = lastWakeupByKey[key] ?: 0L
        if (now - prev < PUSH_WAKEUP_DEBOUNCE_MS) return
        lastWakeupByKey[key] = now
        val isTracked = synchronized(lock) { tracked.containsKey(key) }
        if (!isTracked) return
        // Wait 1.5s for GitHub write->read propagation, bypass stale 60s CDN ETag cache,
        // and perform one fallback retry at +6s if GitHub's edge hadn't reflected the write yet.
        exec.schedule({
            val notes = runCatching {
                checkNow(repoFilter = repo, numberFilter = number, bypassEtag = true)
            }.getOrDefault(emptyList())
            if (notes.isEmpty()) {
                exec.schedule({
                    runCatching { checkNow(repoFilter = repo, numberFilter = number, bypassEtag = true) }
                }, 6_000L, TimeUnit.MILLISECONDS)
            }
        }, 1_500L, TimeUnit.MILLISECONDS)
    }

    fun pollAutoIfDue(): List<GitHubNotificationPayload> {
        val now = clockMs()
        val hasItems = synchronized(lock) { tracked.isNotEmpty() }
        if (!hasItems) return emptyList()
        if (lastAutoPollMs > 0L && (now - lastAutoPollMs) < MIN_AUTO_POLL_COOLDOWN_MS) {
            return emptyList()
        }
        lastAutoPollMs = now
        return checkNow()
    }

    fun trackIssue(
        repoRaw: String,
        number: Int,
        title: String = "",
        url: String = "",
        sessionId: String = "",
        originHandle: String = "",
        newlyCreated: Boolean = false,
    ): TrackedGitHubIssue? {
        val repo = normalizeRepo(repoRaw)
        if (repo.isEmpty() || number <= 0) return null
        val key = "${repo.lowercase()}#$number"
        val now = clockMs()
        val item = synchronized(lock) {
            val existing = tracked[key]
            val next = TrackedGitHubIssue(
                repo = repo,
                number = number,
                title = title.trim().ifEmpty { existing?.title.orEmpty() },
                url = url.trim().ifEmpty { existing?.url.orEmpty().ifEmpty { "https://github.com/$repo/issues/$number" } },
                sessionId = sessionId.trim().ifEmpty { existing?.sessionId.orEmpty() },
                originHandle = originHandle.trim().ifEmpty { existing?.originHandle.orEmpty() },
                state = existing?.state ?: "open",
                lastCommentId = existing?.lastCommentId ?: 0L,
                issueEtag = existing?.issueEtag.orEmpty(),
                commentsEtag = existing?.commentsEtag.orEmpty(),
                lastCheckedMs = existing?.lastCheckedMs ?: if (newlyCreated) now else 0L,
                createdAtMs = existing?.createdAtMs ?: now,
            )
            tracked[key] = next
            while (tracked.size > MAX_TRACKED_ISSUES) {
                val oldestKey = tracked.keys.firstOrNull() ?: break
                tracked.remove(oldestKey)
            }
            saveToDiskLocked()
            next
        }
        return item
    }

    fun updateTrackedSessionId(repoRaw: String, number: Int, newSessionId: String): Boolean {
        val repo = normalizeRepo(repoRaw)
        val cleanSid = newSessionId.trim()
        if (repo.isEmpty() || number <= 0 || cleanSid.isEmpty()) return false
        val key = "${repo.lowercase()}#$number"
        return synchronized(lock) {
            val cur = tracked[key] ?: return false
            if (cur.sessionId == cleanSid) return true
            tracked[key] = cur.copy(sessionId = cleanSid)
            saveToDiskLocked()
            true
        }
    }

    fun untrackIssue(repoRaw: String, number: Int): Boolean {
        val repo = normalizeRepo(repoRaw)
        if (repo.isEmpty() || number <= 0) return false
        val key = "${repo.lowercase()}#$number"
        return synchronized(lock) {
            val removed = tracked.remove(key) != null
            if (removed) saveToDiskLocked()
            removed
        }
    }

    fun listTrackedIssues(): List<TrackedGitHubIssue> = synchronized(lock) {
        tracked.values.sortedByDescending { it.createdAtMs }
    }

    fun toPublicJsonArray(): JSONArray = JSONArray().apply {
        for (it in listTrackedIssues()) put(it.toJson())
    }

    fun checkNow(repoFilter: String = "", numberFilter: Int = 0, bypassEtag: Boolean = false): List<GitHubNotificationPayload> {
        val normFilter = normalizeRepo(repoFilter)
        val targets = synchronized(lock) {
            tracked.values.filter { item ->
                (normFilter.isEmpty() || item.repo.equals(normFilter, ignoreCase = true)) &&
                    (numberFilter <= 0 || item.number == numberFilter)
            }
        }
        if (targets.isEmpty()) return emptyList()
        val emitted = mutableListOf<GitHubNotificationPayload>()
        val myUser = myGitHubUsernameProvider().trim()
        val myHandle = localHandleProvider().trim().removePrefix("@")
        val autoReactAllowed = autoReactEnabledProvider()
        val now = clockMs()

        for (item in targets) {
            val cb = if (bypassEtag && httpFetcher == null) "_mt=$now" else ""
            val issueUrl = if (cb.isNotEmpty()) {
                "https://api.github.com/repos/${item.repo}/issues/${item.number}?$cb"
            } else {
                "https://api.github.com/repos/${item.repo}/issues/${item.number}"
            }
            val commentsUrl = if (cb.isNotEmpty()) {
                "https://api.github.com/repos/${item.repo}/issues/${item.number}/comments?per_page=30&$cb"
            } else {
                "https://api.github.com/repos/${item.repo}/issues/${item.number}/comments?per_page=30"
            }

            var nextTitle = item.title
            var nextUrl = item.url.ifBlank { "https://github.com/${item.repo}/issues/${item.number}" }
            var nextState = item.state
            var nextIssueEtag = item.issueEtag
            var stateChanged = false
            var closedByLogin = ""

            val issueRes = runCatching { fetchUrl(issueUrl, if (bypassEtag) "" else item.issueEtag) }.getOrNull()
            if (issueRes != null && issueRes.status == 200) {
                if (issueRes.etag.isNotBlank()) nextIssueEtag = issueRes.etag
                val j = runCatching { JSONObject(issueRes.body) }.getOrNull()
                if (j != null) {
                    val t = j.optString("title", "").trim()
                    if (t.isNotEmpty()) nextTitle = t
                    val hu = j.optString("html_url", "").trim()
                    if (hu.isNotEmpty()) nextUrl = hu
                    closedByLogin = j.optJSONObject("closed_by")?.optString("login", "")?.trim().orEmpty()
                    val st = j.optString("state", "").trim().lowercase()
                    if (st.isNotEmpty() && st != item.state) {
                        stateChanged = item.lastCheckedMs > 0L
                        nextState = st
                    }
                }
            }

            var nextCommentsEtag = item.commentsEtag
            var nextLastCommentId = item.lastCommentId
            var newCommentCount = 0
            var latestAuthor = ""
            var latestTrust = "external"
            var latestExcerpt = ""
            var latestFull = ""
            var latestCommentUrl = nextUrl

            val commentsRes = runCatching { fetchUrl(commentsUrl, if (bypassEtag) "" else item.commentsEtag) }.getOrNull()
            if (commentsRes != null && commentsRes.status == 200) {
                if (commentsRes.etag.isNotBlank()) nextCommentsEtag = commentsRes.etag
                val arr = runCatching { JSONArray(commentsRes.body) }.getOrNull()
                if (arr != null) {
                    val isInitialBaseline = item.lastCheckedMs == 0L && item.lastCommentId == 0L
                    var maxId = item.lastCommentId
                    val newOnes = mutableListOf<JSONObject>()
                    for (i in 0 until arr.length()) {
                        val c = arr.optJSONObject(i) ?: continue
                        val cid = c.optLong("id", 0L)
                        if (cid > maxId) maxId = cid
                        if (!isInitialBaseline && cid > item.lastCommentId) {
                            newOnes.add(c)
                        }
                    }
                    nextLastCommentId = maxId
                    // Ignore comments posted by THIS device's own agent (identified via embedded
                    // mt1 token / methings-origin marker), while keeping human comments even under
                    // the same GitHub account (`myUser`)!
                    val notable = newOnes.filter { c ->
                        val author = c.optJSONObject("user")?.optString("login", "").orEmpty()
                        val body = c.optString("body", "")
                        !isOwnAgentComment(
                            commentAuthor = author,
                            commentBody = body,
                            myGitHubUser = myUser,
                            localHandle = myHandle.ifEmpty { item.originHandle },
                            sessionId = item.sessionId,
                        )
                    }
                    if (notable.isNotEmpty()) {
                        newCommentCount = notable.size
                        val last = notable.last()
                        latestAuthor = last.optJSONObject("user")?.optString("login", "").orEmpty().ifBlank { "unknown" }
                        val assoc = last.optString("author_association", "")
                        latestTrust = classifyAuthorTrust(latestAuthor, assoc, myUser)
                        val rawBody = last.optString("body", "").trim()
                        latestFull = rawBody.take(1600)
                        latestExcerpt = rawBody.replace(Regex("\\s+"), " ").trim().take(360)
                        latestCommentUrl = last.optString("html_url", "").trim().ifEmpty { nextUrl }
                    }
                }
            }

            synchronized(lock) {
                val cur = tracked[item.key]
                if (cur != null) {
                    tracked[item.key] = cur.copy(
                        title = nextTitle,
                        url = nextUrl,
                        state = nextState,
                        lastCommentId = nextLastCommentId,
                        issueEtag = nextIssueEtag,
                        commentsEtag = nextCommentsEtag,
                        lastCheckedMs = now,
                    )
                    saveToDiskLocked()
                }
            }

            if (newCommentCount > 0 || stateChanged) {
                if (newCommentCount == 0 && stateChanged) {
                    if (closedByLogin.isNotEmpty()) {
                        latestAuthor = closedByLogin
                        latestTrust = if (myUser.isNotEmpty() && closedByLogin.equals(myUser, ignoreCase = true)) "self" else "owner"
                    } else {
                        latestTrust = "owner"
                    }
                }
                val autoReact = shouldAutoReact(newCommentCount, latestTrust, stateChanged, autoReactAllowed)
                val payload = GitHubNotificationPayload(
                    repo = item.repo,
                    number = item.number,
                    title = nextTitle,
                    url = nextUrl,
                    sessionId = item.sessionId,
                    state = nextState,
                    stateChanged = stateChanged,
                    newCommentCount = newCommentCount,
                    latestAuthor = latestAuthor,
                    latestAuthorTrust = latestTrust,
                    latestBodyExcerpt = latestExcerpt,
                    latestBodyFull = latestFull,
                    latestCommentUrl = latestCommentUrl,
                    autoReacted = autoReact,
                    updatedAtMs = now,
                )
                emitted.add(payload)
                runCatching { onNotification(payload) }
                val resolvedSid = synchronized(lock) { tracked[item.key]?.sessionId }.orEmpty().ifBlank { payload.sessionId }
                runCatching { postSystemNotification?.invoke(payload.copy(sessionId = resolvedSid)) }
            }
        }
        return emitted
    }

    private fun fetchUrl(url: String, etag: String): GitHubHttpReply {
        httpFetcher?.let { return it(url, etag) }
        val req = Request.Builder()
            .url(url)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "me.things-android")
            .apply {
                if (etag.isNotBlank()) {
                    header("If-None-Match", etag)
                } else {
                    header("Cache-Control", "no-cache")
                }
            }
            .build()
        httpClient.newCall(req).execute().use { resp ->
            return GitHubHttpReply(
                status = resp.code,
                body = if (resp.code == 304) "" else resp.body?.string().orEmpty(),
                etag = resp.header("ETag").orEmpty(),
            )
        }
    }

    private fun loadFromDisk() {
        if (!storeFile.exists()) return
        runCatching {
            val arr = JSONArray(storeFile.readText(StandardCharsets.UTF_8))
            synchronized(lock) {
                tracked.clear()
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i)?.let { TrackedGitHubIssue.fromJson(it) } ?: continue
                    tracked[item.key] = item
                }
            }
        }
    }

    private fun saveToDiskLocked() {
        runCatching {
            storeFile.parentFile?.mkdirs()
            val arr = JSONArray()
            for (item in tracked.values) arr.put(item.toJson())
            AtomicFiles.writeText(storeFile, arr.toString())
        }
    }
}

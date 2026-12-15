package jp.espresso3389.methings.device

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

data class OgpFetchResponse(
    val finalUrl: String,
    val contentType: String,
    val html: String,
)

data class OgpPreview(
    val ok: Boolean,
    val url: String,
    val title: String = "",
    val description: String = "",
    val image: String = "",
    val siteName: String = "",
    val host: String = "",
    val error: String = "",
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("ok", ok)
        put("url", url)
        put("title", title)
        put("description", description)
        put("image", image)
        put("site_name", siteName)
        put("host", host)
        if (error.isNotEmpty()) put("error", error)
    }
}

/**
 * Lightweight, SSRF-hardened Open Graph / HTML metadata fetcher for chat link previews.
 * - Strictly allows only public http(s) targets (blocks loopback, private, link-local, ULA, CGNAT).
 * - Re-validates every redirect hop (max 3 redirects).
 * - Caps HTML read to 128 KiB and caches results in memory with TTL.
 */
class OgpPreviewFetcher internal constructor(
    private val hostValidator: (String) -> Boolean = Companion::isPublicHost,
    private val htmlFetcher: ((String) -> OgpFetchResponse?)? = null,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    constructor() : this(
        hostValidator = Companion::isPublicHost,
        htmlFetcher = null,
    )

    private data class CacheEntry(
        val preview: OgpPreview,
        val expiresAtMs: Long,
    )

    private val lock = Any()
    private val cache = object : LinkedHashMap<String, CacheEntry>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry>?): Boolean = size > MAX_CACHE_ENTRIES
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    fun fetch(rawUrl: String): OgpPreview {
        val cleanUrl = rawUrl.trim()
        val uri = runCatching { URI(cleanUrl) }.getOrNull()
            ?: return OgpPreview(ok = false, url = cleanUrl, error = "invalid_url")
        val scheme = uri.scheme?.lowercase().orEmpty()
        val host = uri.host?.trim()?.lowercase().orEmpty()
        if ((scheme != "http" && scheme != "https") || host.isEmpty()) {
            return OgpPreview(ok = false, url = cleanUrl, error = "unsupported_scheme")
        }
        if (isPrivateRelayPath(uri)) {
            return OgpPreview(ok = false, url = cleanUrl, host = host, error = "private_url_skipped")
        }

        val now = clockMs()
        synchronized(lock) {
            val cached = cache[cleanUrl]
            if (cached != null && cached.expiresAtMs > now) {
                return cached.preview
            }
        }

        if (!hostValidator(host)) {
            val denied = OgpPreview(ok = false, url = cleanUrl, host = host, error = "private_host_blocked")
            putCache(cleanUrl, denied, NEGATIVE_TTL_MS)
            return denied
        }

        val fetched = runCatching {
            if (htmlFetcher != null) htmlFetcher.invoke(cleanUrl) else fetchHtmlSafely(cleanUrl)
        }.getOrNull()

        if (fetched == null) {
            val fail = OgpPreview(ok = false, url = cleanUrl, host = host, error = "fetch_failed")
            putCache(cleanUrl, fail, NEGATIVE_TTL_MS)
            return fail
        }

        val ct = fetched.contentType.lowercase()
        if (ct.isNotEmpty() && !ct.contains("text/html") && !ct.contains("application/xhtml")) {
            val skip = OgpPreview(ok = false, url = fetched.finalUrl, host = host, error = "non_html")
            putCache(cleanUrl, skip, NEGATIVE_TTL_MS)
            return skip
        }

        val parsed = parseHtmlMetadata(fetched.html, fetched.finalUrl.ifBlank { cleanUrl })
        val ttl = if (parsed.ok) POSITIVE_TTL_MS else NEGATIVE_TTL_MS
        putCache(cleanUrl, parsed, ttl)
        return parsed
    }

    private fun putCache(key: String, preview: OgpPreview, ttlMs: Long) {
        synchronized(lock) {
            cache[key] = CacheEntry(preview, clockMs() + ttlMs)
        }
    }

    private fun fetchHtmlSafely(startUrl: String): OgpFetchResponse? {
        var currentUrl = startUrl
        for (hop in 0..MAX_REDIRECTS) {
            val uri = runCatching { URI(currentUrl) }.getOrNull() ?: return null
            val scheme = uri.scheme?.lowercase().orEmpty()
            val host = uri.host?.trim()?.lowercase().orEmpty()
            if ((scheme != "http" && scheme != "https") || host.isEmpty() || !hostValidator(host)) {
                return null
            }
            val req = Request.Builder()
                .url(currentUrl)
                .header("User-Agent", "methings-ogp/2.0 (+https://methings.org)")
                .header("Accept", "text/html,application/xhtml+xml;q=0.9,*/*;q=0.1")
                .header("Accept-Language", "ja,en-US;q=0.9,en;q=0.8")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (resp.code in 300..399) {
                    val loc = resp.header("Location")?.trim().orEmpty()
                    if (loc.isEmpty() || hop == MAX_REDIRECTS) return null
                    val nextUri = runCatching { uri.resolve(loc) }.getOrNull() ?: return null
                    currentUrl = nextUri.toString()
                    continue
                }
                if (!resp.isSuccessful) return null
                val ct = resp.header("Content-Type").orEmpty()
                if (ct.isNotEmpty() && !ct.lowercase().contains("text/html") && !ct.lowercase().contains("application/xhtml")) {
                    return OgpFetchResponse(currentUrl, ct, "")
                }
                val body = resp.body ?: return null
                val buf = ByteArray(8192)
                val out = ByteArrayOutputStream()
                body.byteStream().use { ins ->
                    var total = 0
                    while (total < MAX_HTML_BYTES) {
                        val n = ins.read(buf, 0, minOf(buf.size, MAX_HTML_BYTES - total))
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        total += n
                    }
                }
                val charset = runCatching { body.contentType()?.charset(StandardCharsets.UTF_8) }.getOrNull() ?: StandardCharsets.UTF_8
                return OgpFetchResponse(currentUrl, ct, String(out.toByteArray(), charset))
            }
        }
        return null
    }

    companion object {
        private const val MAX_HTML_BYTES = 128 * 1024
        private const val MAX_REDIRECTS = 3
        private const val MAX_CACHE_ENTRIES = 120
        private const val POSITIVE_TTL_MS = 30L * 60_000L
        private const val NEGATIVE_TTL_MS = 5L * 60_000L

        private val META_TAG_RX = Regex("<meta\\b[^>]*>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        private val ATTR_RX = Regex("([a-zA-Z0-9_:-]+)\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s\"'=<>`]+))")
        private val TITLE_TAG_RX = Regex("<title\\b[^>]*>([\\s\\S]*?)</title>", RegexOption.IGNORE_CASE)
        private val HEAD_END_RX = Regex("</head>", RegexOption.IGNORE_CASE)

        fun isPrivateRelayPath(uri: URI): Boolean {
            val host = uri.host?.lowercase().orEmpty()
            val path = uri.path.orEmpty()
            if (host == "methings.org" || host == "www.methings.org") {
                if (path.startsWith("/r/") || path == "/m/pair" || path.startsWith("/m/pair/")) return true
            }
            return false
        }

        fun isPublicHost(hostRaw: String): Boolean {
            val host = hostRaw.trim().lowercase().trimEnd('.')
            if (host.isEmpty()) return false
            if (host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local") || host.endsWith(".internal")) {
                return false
            }
            val addrs = runCatching { InetAddress.getAllByName(host) }.getOrNull() ?: return false
            if (addrs.isEmpty()) return false
            return addrs.all { isPublicAddress(it) }
        }

        fun isPublicAddress(addr: InetAddress): Boolean {
            if (addr.isAnyLocalAddress || addr.isLoopbackAddress || addr.isLinkLocalAddress ||
                addr.isSiteLocalAddress || addr.isMulticastAddress
            ) {
                return false
            }
            val bytes = addr.address
            if (addr is Inet4Address && bytes.size == 4) {
                val b0 = bytes[0].toInt() and 0xff
                val b1 = bytes[1].toInt() and 0xff
                if (b0 == 0 || b0 == 10 || b0 == 127) return false
                if (b0 == 100 && b1 in 64..127) return false // CGNAT 100.64.0.0/10
                if (b0 == 169 && b1 == 254) return false // link-local
                if (b0 == 172 && b1 in 16..31) return false // RFC1918
                if (b0 == 192 && b1 == 168) return false // RFC1918
                if (b0 >= 224) return false // multicast/reserved
            } else if (addr is Inet6Address && bytes.size == 16) {
                val b0 = bytes[0].toInt() and 0xff
                if ((b0 and 0xfe) == 0xfc) return false // ULA fc00::/7
                if (b0 == 0xfe && (bytes[1].toInt() and 0xc0) == 0x80) return false // fe80::/10
            }
            return true
        }

        fun parseHtmlMetadata(html: String, baseUrl: String): OgpPreview {
            val baseUri = runCatching { URI(baseUrl) }.getOrNull()
            val host = baseUri?.host?.lowercase().orEmpty()
            val headSlice = HEAD_END_RX.find(html)?.let { html.substring(0, it.range.last + 1) } ?: html.take(65536)

            val props = LinkedHashMap<String, String>()
            for (m in META_TAG_RX.findAll(headSlice)) {
                val tag = m.value
                var key = ""
                var content = ""
                for (a in ATTR_RX.findAll(tag)) {
                    val name = a.groupValues[1].lowercase()
                    val value = a.groupValues[2].ifEmpty { a.groupValues[3].ifEmpty { a.groupValues[4] } }
                    when (name) {
                        "property", "name" -> if (key.isEmpty()) key = value.trim().lowercase()
                        "content" -> content = value
                    }
                }
                if (key.isNotEmpty() && content.isNotBlank() && !props.containsKey(key)) {
                    props[key] = decodeHtmlEntities(content).replace(Regex("\\s+"), " ").trim()
                }
            }

            val htmlTitle = TITLE_TAG_RX.find(headSlice)?.groupValues?.getOrNull(1)
                ?.let { decodeHtmlEntities(it).replace(Regex("\\s+"), " ").trim() }
                .orEmpty()

            val title = (props["og:title"] ?: props["twitter:title"] ?: htmlTitle).take(180)
            val description = (props["og:description"] ?: props["twitter:description"] ?: props["description"] ?: "").take(260)
            val siteName = (props["og:site_name"] ?: host).take(80)

            val rawImage = (props["og:image:secure_url"] ?: props["og:image"] ?: props["twitter:image"] ?: props["twitter:image:src"] ?: "").trim()
            val image = resolvePublicHttpUrl(baseUri, rawImage)

            val rawCanonical = (props["og:url"] ?: "").trim()
            val finalUrl = resolvePublicHttpUrl(baseUri, rawCanonical).ifEmpty { baseUrl }

            if (title.isEmpty() && description.isEmpty() && image.isEmpty()) {
                return OgpPreview(ok = false, url = baseUrl, host = host, error = "no_metadata")
            }
            return OgpPreview(
                ok = true,
                url = finalUrl,
                title = title.ifEmpty { siteName.ifEmpty { host } },
                description = description,
                image = image,
                siteName = siteName.ifEmpty { host },
                host = host,
            )
        }

        private fun resolvePublicHttpUrl(baseUri: URI?, candidate: String): String {
            if (candidate.isBlank()) return ""
            val resolved = runCatching {
                if (baseUri != null) baseUri.resolve(candidate) else URI(candidate)
            }.getOrNull() ?: return ""
            val scheme = resolved.scheme?.lowercase().orEmpty()
            val host = resolved.host?.lowercase().orEmpty()
            if ((scheme != "http" && scheme != "https") || host.isEmpty()) return ""
            return resolved.toString()
        }

        fun decodeHtmlEntities(input: String): String {
            if (!input.contains('&')) return input
            val sb = StringBuilder(input.length)
            var i = 0
            while (i < input.length) {
                if (input[i] == '&') {
                    val semi = input.indexOf(';', i + 1)
                    if (semi in (i + 2)..(i + 10)) {
                        val ent = input.substring(i + 1, semi)
                        val decoded = when {
                            ent == "amp" -> "&"
                            ent == "lt" -> "<"
                            ent == "gt" -> ">"
                            ent == "quot" -> "\""
                            ent == "apos" || ent == "#39" || ent == "#x27" -> "'"
                            ent == "nbsp" -> " "
                            ent.startsWith("#x", ignoreCase = true) -> {
                                ent.substring(2).toIntOrNull(16)?.let { cp ->
                                    if (Character.isValidCodePoint(cp)) String(Character.toChars(cp)) else null
                                }
                            }
                            ent.startsWith("#") -> {
                                ent.substring(1).toIntOrNull(10)?.let { cp ->
                                    if (Character.isValidCodePoint(cp)) String(Character.toChars(cp)) else null
                                }
                            }
                            else -> null
                        }
                        if (decoded != null) {
                            sb.append(decoded)
                            i = semi + 1
                            continue
                        }
                    }
                }
                sb.append(input[i])
                i++
            }
            return sb.toString()
        }
    }
}

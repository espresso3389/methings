package jp.espresso3389.methings.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class OgpPreviewFetcherTest {

    @Test
    fun parsesOpenGraphMetadataDecodesEntitiesAndResolvesRelativeImage() {
        val html = """
            <!doctype html>
            <html>
              <head>
                <title>Fallback Title</title>
                <meta property="og:title" content="Issue #42 &amp; Fix &quot;Demo&quot;" />
                <meta property="og:description" content="Hybrid GitHub watcher &lt;read-only&gt; preview" />
                <meta property="og:site_name" content="GitHub" />
                <meta property="og:image" content="/assets/og-card.png" />
                <meta property="og:url" content="https://github.com/espresso3389/methings/issues/42" />
              </head>
              <body><h1>Hello</h1></body>
            </html>
        """.trimIndent()

        val ogp = OgpPreviewFetcher.parseHtmlMetadata(html, "https://github.com/espresso3389/methings/issues/42")
        assertTrue(ogp.ok)
        assertEquals("Issue #42 & Fix \"Demo\"", ogp.title)
        assertEquals("Hybrid GitHub watcher <read-only> preview", ogp.description)
        assertEquals("GitHub", ogp.siteName)
        assertEquals("https://github.com/assets/og-card.png", ogp.image)
        assertEquals("https://github.com/espresso3389/methings/issues/42", ogp.url)
    }

    @Test
    fun blocksPrivateAndLoopbackAddressesAndRelayLinks() {
        assertFalse(OgpPreviewFetcher.isPublicAddress(InetAddress.getByName("127.0.0.1")))
        assertFalse(OgpPreviewFetcher.isPublicAddress(InetAddress.getByName("10.0.0.5")))
        assertFalse(OgpPreviewFetcher.isPublicAddress(InetAddress.getByName("192.168.1.10")))
        assertFalse(OgpPreviewFetcher.isPublicAddress(InetAddress.getByName("172.16.0.1")))
        assertFalse(OgpPreviewFetcher.isPublicAddress(InetAddress.getByName("169.254.169.254")))
        assertFalse(OgpPreviewFetcher.isPublicAddress(InetAddress.getByName("100.64.0.1")))
        assertFalse(OgpPreviewFetcher.isPublicAddress(InetAddress.getByName("::1")))
        assertTrue(OgpPreviewFetcher.isPublicAddress(InetAddress.getByName("1.1.1.1")))
        assertTrue(OgpPreviewFetcher.isPublicAddress(InetAddress.getByName("140.82.121.4")))

        val fetcher = OgpPreviewFetcher(
            hostValidator = { it == "example.com" },
            htmlFetcher = {
                OgpFetchResponse(
                    finalUrl = it,
                    contentType = "text/html; charset=utf-8",
                    html = "<html><head><title>Example Site</title></head></html>",
                )
            },
        )
        assertFalse(fetcher.fetch("https://methings.org/r/0469ec9bed479fd0/#k=secret").ok)
        assertFalse(fetcher.fetch("http://127.0.0.1:33390/ui/state").ok)
        assertFalse(fetcher.fetch("javascript:alert(1)").ok)

        val ok1 = fetcher.fetch("https://example.com/page")
        assertTrue(ok1.ok)
        assertEquals("Example Site", ok1.title)
    }

    @Test
    fun cachesPositiveResultsWithinTtl() {
        var calls = 0
        var now = 10_000L
        val fetcher = OgpPreviewFetcher(
            hostValidator = { true },
            htmlFetcher = { url ->
                calls++
                OgpFetchResponse(
                    finalUrl = url,
                    contentType = "text/html",
                    html = "<html><head><meta property='og:title' content='Cached #$calls'></head></html>",
                )
            },
            clockMs = { now },
        )
        val first = fetcher.fetch("https://example.org/docs")
        val second = fetcher.fetch("https://example.org/docs")
        assertEquals(1, calls)
        assertEquals("Cached #1", first.title)
        assertEquals("Cached #1", second.title)

        now += 31L * 60_000L
        val third = fetcher.fetch("https://example.org/docs")
        assertEquals(2, calls)
        assertEquals("Cached #2", third.title)
    }
}

package jp.espresso3389.methings.update

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class PeerAppUpdateTest {
    @get:Rule val temp = TemporaryFolder()

    private val sha = "ab".repeat(32)
    private val info = PeerApkInfo(286, "2.0.0-alpha286", 95_000_000L, sha)

    private fun manifest(code: Int, sha256: String) =
        UpdateManifest(code, "2.0.0-alpha$code", "https://example.com/a.apk", sha256, 1L, "", "")

    @Test
    fun peerInfoRoundTripsAndRejectsMalformedValues() {
        assertEquals(info, PeerApkInfo.fromJson(info.toJson()))
        assertNull(PeerApkInfo.fromJson(null))
        assertNull(PeerApkInfo.fromJson(info.toJson().put("sha256", "abc")))
        assertNull(PeerApkInfo.fromJson(info.toJson().put("version_code", 0)))
        assertNull(PeerApkInfo.fromJson(info.toJson().put("size_bytes", PeerApkInfo.MAX_APK_BYTES + 1)))
    }

    @Test
    fun onlyThePublishedBuildIsTrustedWithoutConfirmation() {
        assertEquals(PeerBuildTrust.OFFICIAL, PeerAppUpdate.assessTrust(info, manifest(286, sha.uppercase())))
        // Same version, different bytes: a local build must not pass as the release.
        assertEquals(PeerBuildTrust.PREFER_OFFICIAL, PeerAppUpdate.assessTrust(info, manifest(286, "cd".repeat(32))))
        assertEquals(PeerBuildTrust.PREFER_OFFICIAL, PeerAppUpdate.assessTrust(info, manifest(286, "")))
        assertEquals(PeerBuildTrust.PREFER_OFFICIAL, PeerAppUpdate.assessTrust(info, manifest(287, sha)))
        assertEquals(PeerBuildTrust.UNLISTED, PeerAppUpdate.assessTrust(info, manifest(285, sha)))
        assertEquals(PeerBuildTrust.OFFLINE, PeerAppUpdate.assessTrust(info, null))
        assertEquals(
            listOf(PeerBuildTrust.UNLISTED, PeerBuildTrust.OFFLINE),
            PeerBuildTrust.entries.filter { it.needsConfirmation },
        )
    }

    @Test
    fun comparesVersionCodesAndFallsBackToNamesForOlderPeers() {
        fun cmp(code: Int, name: String) =
            PeerAppUpdate.comparePeerVersion(code, name, 286, "2.0.0-alpha286")?.let { Integer.signum(it) }
        assertEquals(-1, cmp(285, ""))
        assertEquals(0, cmp(286, ""))
        assertEquals(1, cmp(287, ""))
        assertEquals(-1, cmp(0, "2.0.0-alpha99"))
        assertEquals(0, cmp(0, "2.0.0-alpha286"))
        assertEquals(1, cmp(0, "2.0.0"))
        assertEquals(1, cmp(0, "2.0.1-alpha1"))
        assertNull(cmp(0, ""))
        assertNull(cmp(0, "dev"))
    }

    @Test
    fun copiesTheApkInChunksAndRetriesNetworkErrors() {
        val source = temp.newFile("base.apk").apply {
            writeBytes(ByteArray(PeerAppUpdate.CHUNK_BYTES * 2 + 123) { (it * 31).toByte() })
        }
        val expected = PeerApkInfo(286, "2.0.0-alpha286", source.length(), PeerAppUpdate.sha256Of(source))
        val out = File(temp.root, "out.apk")
        var calls = 0
        var lastPercent = 0
        val res = PeerAppUpdate.download(
            expected, out,
            fetch = { offset, length ->
                if (++calls == 2) throw IOException("dropped")
                PeerAppUpdate.readChunk(source, offset, length)!!
            },
            onByteProgress = { _, _, pct -> lastPercent = pct },
            retryDelayMs = 0L,
        )
        assertTrue(res.isSuccess)
        assertArrayEquals(source.readBytes(), out.readBytes())
        assertEquals(4, calls)
        assertEquals(100, lastPercent)
    }

    @Test
    fun discardsTheFileWhenItIsTamperedIncompleteOrCancelled() {
        val out = File(temp.root, "out.apk")
        val small = PeerApkInfo(286, "2.0.0-alpha286", 2048L, sha)
        fun attempt(cancelled: Boolean = false, fetch: (Long, Int) -> ByteArray) =
            PeerAppUpdate.download(small, out, fetch, isCancelled = { cancelled }, retryDelayMs = 0L)

        assertEquals("SHA-256 mismatch", attempt { _, n -> ByteArray(n) }.exceptionOrNull()?.message)
        assertTrue(attempt { _, n -> ByteArray(n - 1) }.isFailure)
        assertTrue(attempt { _, n -> ByteArray(n + 1) }.isFailure)
        assertEquals("cancelled", attempt(cancelled = true) { _, n -> ByteArray(n) }.exceptionOrNull()?.message)
        assertFalse(out.exists())
        assertFalse(File(temp.root, "out.apk.part").exists())
    }

    @Test
    fun readChunkRejectsInvalidRanges() {
        val f = temp.newFile("a.apk").apply { writeBytes(ByteArray(10) { it.toByte() }) }
        assertArrayEquals(byteArrayOf(8, 9), PeerAppUpdate.readChunk(f, 8L, 100))
        assertNotNull(PeerAppUpdate.readChunk(f, 0L, PeerAppUpdate.CHUNK_BYTES))
        assertNull(PeerAppUpdate.readChunk(f, -1L, 5))
        assertNull(PeerAppUpdate.readChunk(f, 10L, 5))
        assertNull(PeerAppUpdate.readChunk(f, 0L, 0))
        assertNull(PeerAppUpdate.readChunk(f, 0L, PeerAppUpdate.CHUNK_BYTES + 1))
    }
}

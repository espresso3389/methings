package jp.espresso3389.methings.device

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.util.zip.GZIPOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TinyAsrModelManagerTest {

    @Test
    fun normalizesBcp47Tags() {
        assertEquals("ja", normalizeTinyAsrLanguage("ja-JP"))
        assertEquals("en", normalizeTinyAsrLanguage("en_US"))
        assertEquals("zh-Hant", normalizeTinyAsrLanguage("zh-TW"))
        assertEquals("zh-Hans", normalizeTinyAsrLanguage("zh-CN"))
        assertEquals("ko", normalizeTinyAsrLanguage("ko-KR"))
    }

    @Test
    fun resolvesInstalledPackOnlyWhenVadAndModelExist() {
        val root = Files.createTempDirectory("tinyasr_mgr_test").toFile()
        try {
            val mgr = TinyAsrModelManager(root)
            assertNull(mgr.resolveInstalledPack("ja-JP"))

            val jaPack = mgr.findPackById("ja")!!
            mgr.packFile(jaPack).apply {
                parentFile?.mkdirs()
                writeBytes(byteArrayOf(1, 2, 3, 4))
            }
            // Still null without silero_vad.onnx
            assertNull(mgr.resolveInstalledPack("ja-JP"))

            mgr.vadFile().apply {
                parentFile?.mkdirs()
                writeBytes(byteArrayOf(5, 6, 7, 8))
            }
            val resolved = mgr.resolveInstalledPack("ja-JP")
            assertNotNull(resolved)
            assertEquals("ja", resolved!!.pack.id)
            assertEquals("ja", resolved.langCode)
            assertEquals(listOf("ja"), mgr.installedLanguages())

            var deletedCallback = false
            assertTrue(mgr.deletePack("ja") { deletedCallback = true })
            assertTrue(deletedCallback)
            assertFalse(mgr.isPackInstalled(jaPack))
            assertNull(mgr.resolveInstalledPack("ja-JP"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun gunzipsModelPayloadCleanly() {
        val root = Files.createTempDirectory("tinyasr_gz_test").toFile()
        try {
            val gz = File(root, "sample.tzf.gz")
            val out = File(root, "sample.tzf")
            val payload = "TZF7-test-payload".toByteArray(Charsets.UTF_8)
            GZIPOutputStream(FileOutputStream(gz)).use { it.write(payload) }
            gunzipFile(gz, out)
            assertEquals("TZF7-test-payload", out.readText(Charsets.UTF_8))
        } finally {
            root.deleteRecursively()
        }
    }
}

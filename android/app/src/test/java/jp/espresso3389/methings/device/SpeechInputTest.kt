package jp.espresso3389.methings.device

import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechInputTest {

    @Test
    fun deliversWorkerPartialsInTheCallerContext() = runBlocking {
        val caller = Thread.currentThread()
        val delivered = CompletableDeferred<Pair<String, Thread>>()
        val result = withCallerPartials({ delivered.complete(it to Thread.currentThread()) }) { report ->
            thread { report("hello") }.join()
            withTimeout(5000) { delivered.await() }
            "done"
        }
        assertEquals("done", result)
        assertEquals("hello", delivered.await().first)
        assertSame(caller, delivered.await().second)
    }

    @Test
    fun prefersTinyAsrWhenReadyInAutoMode() {
        val opts = SpeechOptions.parse(JSONObject().put("language", "ja-JP"))
        assertEquals(
            SttBackend.TINYASR,
            selectSttBackend(opts, tinyAsrReady = true, androidOnDeviceAvailable = true, androidSystemAvailable = true)
        )
        assertEquals(
            SttBackend.TINYASR,
            selectSttBackend(opts, tinyAsrReady = true, androidOnDeviceAvailable = false, androidSystemAvailable = false)
        )
    }

    @Test
    fun fallsBackToAndroidOnDeviceWhenTinyAsrNotInstalled() {
        val opts = SpeechOptions.parse(JSONObject().put("language", "ja-JP"))
        assertEquals(
            SttBackend.ANDROID_ON_DEVICE,
            selectSttBackend(opts, tinyAsrReady = false, androidOnDeviceAvailable = true, androidSystemAvailable = true)
        )
        // Must never silently fall back to network speech when offline=true.
        assertNull(
            selectSttBackend(opts, tinyAsrReady = false, androidOnDeviceAvailable = false, androidSystemAvailable = true)
        )
    }

    @Test
    fun honorsExplicitEngineSelection() {
        val tinyOnly = SpeechOptions.parse(JSONObject().put("language", "en-US").put("engine", "tinyasr"))
        assertEquals(
            SttBackend.TINYASR,
            selectSttBackend(tinyOnly, tinyAsrReady = true, androidOnDeviceAvailable = true, androidSystemAvailable = true)
        )
        assertNull(
            selectSttBackend(tinyOnly, tinyAsrReady = false, androidOnDeviceAvailable = true, androidSystemAvailable = true)
        )

        val androidOnly = SpeechOptions.parse(JSONObject().put("language", "en-US").put("engine", "android"))
        assertEquals(
            SttBackend.ANDROID_ON_DEVICE,
            selectSttBackend(androidOnly, tinyAsrReady = true, androidOnDeviceAvailable = true, androidSystemAvailable = true)
        )

        val androidOnline = SpeechOptions.parse(
            JSONObject().put("language", "en-US").put("engine", "android").put("on_device", false)
        )
        assertEquals(
            SttBackend.ANDROID_SYSTEM,
            selectSttBackend(androidOnline, tinyAsrReady = true, androidOnDeviceAvailable = false, androidSystemAvailable = true)
        )
    }

    @Test
    fun joinsEnglishAndCjkWordsRespectingJoinFlag() {
        val en = listOf(
            TinyAsrWord("Hello,", 0.1, 0.4, false),
            TinyAsrWord("world!", 0.4, 0.8, false),
        )
        assertEquals("Hello, world!", joinTinyAsrWords(en))

        val ja = listOf(
            TinyAsrWord("今日", 0.1, 0.3, false),
            TinyAsrWord("は", 0.3, 0.4, true),
            TinyAsrWord("晴れ", 0.4, 0.7, true),
            TinyAsrWord("です。", 0.7, 0.9, true),
        )
        assertEquals("今日は晴れです。", joinTinyAsrWords(ja))

        // The Japanese model may end a sentence with both periods.
        assertEquals("はい。", joinTinyAsrWords(listOf(TinyAsrWord("はい。.", 0.1, 0.4, false))))
        assertEquals("はい。 本当？", joinTinyAsrWords(listOf(
            TinyAsrWord("はい。.", 0.1, 0.4, false), TinyAsrWord("本当？.", 0.6, 0.9, false))))
        assertEquals("It is 3.5.", joinTinyAsrWords(listOf(TinyAsrWord("It is 3.5.", 0.1, 0.4, false))))
    }

    @Test
    fun accumulatorProcessesPartialCommitReplaceAndEou() {
        val acc = TinyAsrTranscriptAccumulator()
        acc.applyEventsJson("""[{"type":"partial","open":[{"text":"Hello","start":0.1,"end":0.3}],"tail":[{"text":"there","start":0.3,"end":0.5}]}]""")
        assertEquals("Hello there", acc.currentPreview())
        assertFalse(acc.eouTriggered)

        // tinyasr emits Eou at q=6 (0.24s) BEFORE Commit at q=12 (0.48s)
        acc.applyEventsJson("""[{"type":"eou","at":0.9,"p":0.92}]""")
        assertFalse(acc.eouTriggered)

        acc.applyEventsJson("""[{"type":"commit","words":[{"text":"Hello,","start":0.1,"end":0.4},{"text":"world.","start":0.4,"end":0.8}]}]""")
        assertTrue(acc.eouTriggered)
        assertEquals("Hello, world.", acc.finalText())

        acc.applyEventsJson("""[{"type":"replace","words":[{"text":"Hello, world.","start":0.1,"end":0.8}]}]""")
        assertEquals("Hello, world.", acc.finalText())
    }

    @Test
    fun decodesAndResamplesPcm16Wav() {
        val tmp = File.createTempFile("tinyasr_test_", ".wav")
        try {
            val sr = 32000
            val samples = 3200 // 0.1s
            val dataSize = samples * 2
            val buf = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN)
            buf.put("RIFF".toByteArray(Charsets.US_ASCII))
            buf.putInt(36 + dataSize)
            buf.put("WAVE".toByteArray(Charsets.US_ASCII))
            buf.put("fmt ".toByteArray(Charsets.US_ASCII))
            buf.putInt(16)
            buf.putShort(1) // PCM
            buf.putShort(1) // mono
            buf.putInt(sr)
            buf.putInt(sr * 2)
            buf.putShort(2)
            buf.putShort(16)
            buf.put("data".toByteArray(Charsets.US_ASCII))
            buf.putInt(dataSize)
            for (i in 0 until samples) {
                buf.putShort((16384 * kotlin.math.sin(2.0 * Math.PI * 440.0 * i / sr)).toInt().toShort())
            }
            FileOutputStream(tmp).use { it.write(buf.array()) }

            val pcm = decodeWavToMono16k(tmp)
            assertTrue("expected ~1600 samples at 16kHz, got ${pcm.size}", pcm.size in 1590..1605)
        } finally {
            tmp.delete()
        }
    }
}

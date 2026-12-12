package jp.espresso3389.methings.device

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class VoiceStreamTest {
    @Test fun emitsBeforeCompletionAndFlushesTheRemainderOnce() {
        val stream = VoiceStream()
        assertTrue(stream.feed("こん").isEmpty())
        assertEquals(listOf("こんにちは。"), stream.feed("にちは。続きを"))
        assertEquals(listOf("続きを話します！", "Ready?"), stream.feed("話します！Ready? Next"))
        assertEquals(listOf("Next"), stream.feed("", finished = true))
        assertTrue(stream.feed("", finished = true).isEmpty())
    }

    @Test fun ignoresSplitCodeFencesAndInternalCards() {
        val stream = VoiceStream()
        val text = "First. ```js\nsecret!\n```[[MEDIA_ATTACHMENT:private?]]Last!"
        val spoken = text.flatMap { stream.feed(it.toString()) } + stream.feed("", true)
        assertEquals(listOf("First.", "Last!"), spoken)
        assertTrue(stream.feed("```unfinished!", true).isEmpty())
    }

    @Test fun streamsLongSentencesWithoutBreakingDecimalsOrSurrogatePairs() {
        val stream = VoiceStream()
        assertEquals(listOf("Value 1.25."), stream.feed("Value 1.25. "))
        val long = "a".repeat(238) + "🎤" + "b".repeat(300)
        val parts = stream.feed(long) + stream.feed("", true)
        assertTrue(parts.size >= 3)
        assertEquals(long, parts.joinToString(""))
        assertTrue(parts.none { it.last().isHighSurrogate() })
    }

    @Test fun defaultsToDeviceOnlyAndRejectsInvalidOptions() {
        val opts = SpeechOptions.parse(JSONObject().put("language", "ja-JP"))
        assertTrue(opts.offline)
        assertEquals("ja-JP", opts.language)
        assertFalse(SpeechOptions.parse(JSONObject().put("on_device", false)).offline)
        assertEquals(4.0f, SpeechOptions.parse(JSONObject().put("rate", 4.0)).rate)
        for (args in listOf(JSONObject().put("pitch", 0), JSONObject().put("rate", 5), JSONObject().put("language", "!!"))) {
            assertTrue(runCatching { SpeechOptions.parse(args) }.isFailure)
        }
    }

    @Test fun onlyForwardsUtterancesWithTheRequestedPrefix() {
        assertEquals("", voiceMessage("ignore this", "Hello"))
        assertEquals("", voiceMessage("Hello", "Hello"))
        assertEquals("listen", voiceMessage("HELLO, listen", "Hello"))
        assertEquals("教えて", voiceMessage("ねえ、教えて", "ねえ"))
        assertEquals("normal", voiceMessage("normal", ""))
    }
}

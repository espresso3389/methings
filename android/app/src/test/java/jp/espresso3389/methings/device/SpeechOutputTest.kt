package jp.espresso3389.methings.device

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class SpeechOutputTest {

    @Test
    fun selectsKomeByDefaultForJapaneseWhenAvailable() {
        val opts = SpeechOptions.parse(JSONObject().put("language", "ja-JP"))
        assertEquals(TtsBackend.KOME, selectTtsBackend(opts, komeAvailable = true))

        val shortJa = SpeechOptions.parse(JSONObject().put("language", "ja"))
        assertEquals(TtsBackend.KOME, selectTtsBackend(shortJa, komeAvailable = true))
    }

    @Test
    fun fallsBackToAndroidForJapaneseWhenKomeUnavailable() {
        val opts = SpeechOptions.parse(JSONObject().put("language", "ja-JP"))
        assertEquals(TtsBackend.ANDROID, selectTtsBackend(opts, komeAvailable = false))
    }

    @Test
    fun selectsAndroidForNonJapaneseLanguages() {
        val opts = SpeechOptions.parse(JSONObject().put("language", "en-US"))
        assertEquals(TtsBackend.ANDROID, selectTtsBackend(opts, komeAvailable = true))
    }

    @Test
    fun honorsExplicitVoiceSelection() {
        val explicitKome = SpeechOptions.parse(
            JSONObject().put("language", "en-US").put("voice", KOME_VOICE_NAME)
        )
        assertEquals(TtsBackend.KOME, selectTtsBackend(explicitKome, komeAvailable = true))

        val explicitAndroid = SpeechOptions.parse(
            JSONObject().put("language", "ja-JP").put("voice", "ja-jp-x-jab-local")
        )
        assertEquals(TtsBackend.ANDROID, selectTtsBackend(explicitAndroid, komeAvailable = true))
    }

    @Test
    fun systemVoiceUsesAndroidEvenForJapanese() {
        val opts = SpeechOptions.parse(JSONObject().put("language", "ja-JP").put("voice", SYSTEM_VOICE_NAME))
        assertEquals(TtsBackend.ANDROID, selectTtsBackend(opts, komeAvailable = true))
    }
}

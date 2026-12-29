package jp.espresso3389.methings.body

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BuildAnswerTest {
    private fun message(result: String, detail: String = "", japanese: Boolean = false) =
        BuildAnswer("1", "s", "self-made-2", result, detail).message(japanese)

    @Test
    fun aDeclinedBuildCarriesTheUsersReason() {
        assertTrue(message("declined", "Too dark").endsWith("The user's reason: Too dark"))
        assertTrue(message("declined", "\u6697\u3059\u304e\u308b", japanese = true).endsWith("\uff1a\u6697\u3059\u304e\u308b"))
        assertTrue(message("declined").contains("without a reason"))
    }

    @Test
    fun anAutomaticUpdateDoesNotClaimThatTheUserAgreed() {
        assertTrue(message("installed").contains("The user agreed"))
        assertFalse(message("installed", "auto").contains("agreed"))
    }

    @Test
    fun aBrokenBuildCarriesItsError() {
        assertTrue(message("broken", "a.B: c\n  at d").endsWith("```\na.B: c\n  at d\n```"))
        assertTrue(message("broken").endsWith("could not report an error."))
    }

    @Test
    fun everyResultNamesTheBuildAndDiffers() {
        val all = listOf("installed", "declined", "cancelled", "broken", "failed")
        for (japanese in listOf(false, true)) {
            val texts = all.map { message(it, japanese = japanese) }
            assertEquals(all.size, texts.toSet().size)
            assertTrue(texts.all { "self-made-2" in it })
            assertFalse(texts.drop(1).any { it == texts.first() })
        }
        assertTrue(message("failed", "timeout").endsWith("Cause: timeout"))
    }
}

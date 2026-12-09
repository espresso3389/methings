package jp.espresso3389.methings.agent

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentWindowTest {

    @Test
    fun longAutonomousTurnNeverStartsWithOrphanedToolResults() {
        val history = mutableListOf<ConversationMessage>(
            ConversationMessage.User("Find the orange box in the room")
        )
        // Simulate 30 back-to-back Assistant(toolCall) + ToolResults turns without any new User message
        for (i in 1..30) {
            history.add(
                ConversationMessage.Assistant(
                    text = "",
                    toolCalls = listOf(ToolCall("call_$i", "camera_capture", JSONObject()))
                )
            )
            history.add(
                ConversationMessage.ToolResults(
                    listOf(ToolResult("call_$i", "camera_capture", "{}", imageBase64Jpeg = "img_$i"))
                )
            )
        }

        val window = AgentRunner.buildLlmWindow(history, maxMessages = 20, maxImages = 2)

        assertTrue(window.first() is ConversationMessage.User)
        assertEquals("Find the orange box in the room", (window.first() as ConversationMessage.User).text)
        assertTrue(window[1] is ConversationMessage.Assistant)
        assertTrue(window.last() is ConversationMessage.ToolResults)

        val imagesKept = window.filterIsInstance<ConversationMessage.ToolResults>()
            .flatMap { it.results }
            .mapNotNull { it.imageBase64Jpeg }
        assertEquals(listOf("img_29", "img_30"), imagesKept)
    }

    @Test
    fun cancelledTurnDanglingToolCallIsStripped() {
        val history = listOf(
            ConversationMessage.User("Turn right"),
            ConversationMessage.Assistant(
                text = "Turning...",
                toolCalls = listOf(ToolCall("call_1", "serial_write", JSONObject()))
            ),
            // No ToolResults because user hit Stop!
            ConversationMessage.User("Continue"),
        )

        val window = AgentRunner.buildLlmWindow(history, maxMessages = 40, maxImages = 2)
        assertEquals(3, window.size)
        val mid = window[1] as ConversationMessage.Assistant
        assertTrue(mid.toolCalls.isEmpty())
        assertEquals("Turning...", mid.text)
    }
}

package jp.espresso3389.methings.agent

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionStoreTest {

    @Test
    fun serializeAndDeserializePreservesEntriesAndToolCalls() {
        val original = ChatSessionData(
            id = "sess0001",
            title = "M5Stack Test",
            updatedAtMs = 1700000000000L,
            entries = listOf(
                ChatEntry(id = 1L, role = ChatRole.USER, text = "Hello", attachmentName = "test.py"),
                ChatEntry(id = 2L, role = ChatRole.ASSISTANT, text = "Done!"),
            ),
            messages = listOf(
                ConversationMessage.User("Hello"),
                ConversationMessage.Assistant(
                    text = "",
                    toolCalls = listOf(
                        ToolCall(
                            id = "tc1",
                            name = "mpy_exec",
                            arguments = JSONObject().put("code", "print(1)"),
                            extraContent = JSONObject().put("google", JSONObject().put("thought_signature", "sig123")),
                        )
                    )
                ),
                ConversationMessage.ToolResults(
                    listOf(ToolResult("tc1", "mpy_exec", "{\"ok\":true}", isError = false))
                ),
                ConversationMessage.Assistant("Done!"),
            )
        )

        val json = SessionStore.serializeSession(original)
        val restored = SessionStore.deserializeSession(json, forceNewId = false)

        assertEquals("sess0001", restored.id)
        assertEquals("M5Stack Test", restored.title)
        assertEquals(2, restored.entries.size)
        assertEquals("test.py", restored.entries[0].attachmentName)
        assertEquals(4, restored.messages.size)

        val assistantWithTool = restored.messages[1] as ConversationMessage.Assistant
        assertEquals("mpy_exec", assistantWithTool.toolCalls[0].name)
        assertEquals(
            "sig123",
            assistantWithTool.toolCalls[0].extraContent?.getJSONObject("google")?.getString("thought_signature")
        )

        val imported = SessionStore.deserializeSession(json, forceNewId = true)
        assertNotEquals("sess0001", imported.id)
        assertTrue(imported.id.isNotBlank())
    }
}

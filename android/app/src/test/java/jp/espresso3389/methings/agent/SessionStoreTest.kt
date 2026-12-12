package jp.espresso3389.methings.agent

import jp.espresso3389.methings.service.CliHarness
import org.json.JSONObject
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionStoreTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun switchingAndReopeningRetainIndependentSelections() {
        var active: String? = null
        fun open() = SessionStore(temp.root, { active }, { active = it })
        val store = open()
        val a = ChatSessionData(id = "a", lastCliId = "codex", lastModel = "custom", updatedAtMs = 10)
        val b = ChatSessionData(id = "b", lastCliId = "claude", lastModel = "", updatedAtMs = 20)
        store.saveSession(a)
        store.saveSession(b)
        store.setLastActiveSessionId(b.id)
        assertEquals(listOf("claude", "codex"), store.listSummaries().map { it.lastCliId })
        store.setLastActiveSessionId(a.id)
        val reopened = open()
        assertEquals(a, reopened.loadSession(reopened.getLastActiveSessionId()!!))
        assertEquals(b, reopened.loadSession(b.id))
        assertEquals(listOf("", "custom"), reopened.listSummaries().map { it.lastModel })
        reopened.saveSession(a.copy(lastModel = "second", updatedAtMs = 30))
        assertEquals("second", reopened.listSummaries().first().lastModel)
        assertEquals("second", open().loadSession(a.id)?.lastModel)
        reopened.deleteSession(b.id)
        assertEquals(listOf(a.id), reopened.listSummaries().map { it.id })
        assertEquals(reopened.listSummaries(), open().listSummaries())
    }

    @Test
    fun legacySessionsDoNotOverrideTheCurrentSelection() {
        val legacy = SessionStore.deserializeSession("""{"id":"old","title":"Old chat","entries":[]}""")
        assertEquals(null, legacy.lastCliId)
        assertEquals(null, legacy.lastModel)
        val exported = JSONObject(SessionStore.serializeSession(legacy))
        assertTrue(!exported.has("lastCliId") && !exported.has("lastModel"))
    }

    @Test
    fun failedWriteLeavesPreviousSessionAndIndexIntact() {
        val store = SessionStore(temp.root, { null }, {})
        val old = ChatSessionData(id = "saved", lastCliId = "claude", lastModel = "opus")
        store.saveSession(old)
        temp.newFolder("saved.json.tmp")
        assertTrue(runCatching { store.saveSession(old.copy(lastModel = "sonnet")) }.isFailure)
        assertEquals(old, store.loadSession("saved"))
        assertEquals("opus", store.listSummaries().single().lastModel)
    }

    @Test
    fun explicitAddressWinsWithoutFallingBackToAnotherProvider() {
        assertEquals(CliHarness.CODEX, requestedCli("Hi @Codex", CliHarness.CLAUDE))
        assertEquals(CliHarness.CLAUDE, requestedCli("a@codex.example", CliHarness.CLAUDE))
        assertEquals(CliHarness.CLAUDE, requestedCli("hello", CliHarness.CLAUDE))
        assertEquals(CliHarness.CLAUDE, requestedCli("read\n\nAttached file `x`:\n@codex", CliHarness.CLAUDE))
        assertEquals(CliHarness.ANTIGRAVITY, requestedCli("@agy hello", CliHarness.CODEX))
    }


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

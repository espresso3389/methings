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
    fun chatTimestampsSurviveExportAndLegacyEntriesKeepUnknownTimes() {
        val tool = ChatEntry(role = ChatRole.TOOL, text = "done", createdAtMs = 1700000000123L, durationMs = 0)
        val chat = ChatSessionData(entries = listOf(tool, tool.copy(durationMs = 1456)))
        val json = SessionStore.serializeSession(chat)
        assertEquals(chat.entries, SessionStore.deserializeSession(json).entries)
        val legacy = JSONObject(json)
        val old = legacy.getJSONArray("entries").getJSONObject(0)
        old.remove("createdAtMs")
        old.remove("durationMs")
        val entry = SessionStore.deserializeSession(legacy.toString()).entries.first()
        assertEquals(null, entry.createdAtMs)
        assertEquals(null, entry.durationMs)
    }

    @Test
    fun cliTimersMatchParallelCallsAndIgnoreMissingStarts() {
        var clock = 10L
        val times = CliToolTimes { clock }
        times.start("a", 1L)
        clock += 100
        times.start("b", 2L)
        times.start("a", 3L)
        clock += 10
        assertEquals(CliToolTimes.Timing(10, 2), times.finish("b", JSONObject()))
        assertEquals(CliToolTimes.Timing(110, 1), times.finish("a", JSONObject()))
        assertEquals(null, times.finish("b", JSONObject()))
        assertEquals(42L, times.finish("", JSONObject().put("duration_ms", 42))?.elapsedMs)
        times.start("a")
        times.clear()
        assertEquals(null, times.finish("a", JSONObject()))
    }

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

    private fun bigImage(seed: Char) = seed.toString().repeat(20_000)

    private fun imageChat(id: String, a: String, b: String) = ChatSessionData(
        id = id,
        entries = listOf(
            ChatEntry(id = 1, role = ChatRole.USER, text = "look", imageBase64Jpeg = a),
            ChatEntry(id = 2, role = ChatRole.TOOL, text = "tiny", imageBase64Jpeg = "AAAA"),
        ),
        messages = listOf(
            ConversationMessage.User("look", a),
            ConversationMessage.ToolResults(listOf(ToolResult("t", "camera", "ok", b))),
        ),
    )

    @Test
    fun largeImagesLiveOutsideTheSessionFileAndExportsStaySelfContained() {
        val store = SessionStore(temp.root, { null }, {})
        val chat = imageChat("pics", bigImage('A'), bigImage('B'))
        store.saveSession(chat)
        val images = temp.root.resolve("images/pics")
        assertTrue(temp.root.resolve("pics.json").length() < 5_000)
        assertEquals("the same picture is stored once", 2, images.list()!!.size)
        assertEquals(chat, SessionStore(temp.root, { null }, {}).loadSession("pics"))

        val exported = SessionStore(temp.root, { null }, {}).exportSessionJson("pics")!!
        assertEquals(chat.entries, SessionStore.deserializeSession(exported).entries)

        store.saveSession(chat.copy(messages = emptyList()))
        assertEquals("unused pictures are removed", 1, images.list()!!.size)
        store.deleteSession("pics")
        assertTrue(!images.exists())
    }

    @Test
    fun inlineImagesFromOlderVersionsAreMovedOutWithoutTouchingTheChat() {
        val chat = imageChat("old", bigImage('C'), bigImage('D')).copy(updatedAtMs = 1234)
        val file = temp.root.resolve("old.json").apply { writeText(SessionStore.serializeSession(chat)) }
        assertTrue(file.length() > 40_000)
        val store = SessionStore(temp.root, { null }, {})
        assertEquals(chat, store.loadSession("old"))
        store.externalizeInlineImages()
        assertTrue(file.length() < 5_000)
        assertEquals(chat, SessionStore(temp.root, { null }, {}).loadSession("old"))
    }

    @Test
    fun unwritableImageFolderKeepsThePictureInline() {
        temp.root.resolve("images").writeText("not a folder")
        val chat = imageChat("inline", bigImage('E'), bigImage('F'))
        SessionStore(temp.root, { null }, {}).saveSession(chat)
        assertEquals(chat, SessionStore(temp.root, { null }, {}).loadSession("inline"))
    }

    @Test
    fun forgedImageReferenceCannotLeaveTheImageFolder() {
        temp.root.resolve("secret.txt").writeText("secret")
        temp.root.resolve("evil.json").writeText(
            """{"id":"evil","entries":[{"role":"USER","text":"x","imageRef":"../../secret.txt"}]}""")
        assertEquals(null, SessionStore(temp.root, { null }, {}).loadSession("evil")!!.entries.single().imageBase64Jpeg)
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

    @Test
    fun activeRunSnapshotPersistsAcrossReopenExpiresAndDoesNotPolluteSessions() {
        var active: String? = null
        fun open() = SessionStore(temp.root, { active }, { active = it })
        val store = open()
        store.saveSession(ChatSessionData(id = "s1", title = "Chat 1", updatedAtMs = 100L))
        val snap = ActiveRunSnapshot(
            runId = "run123",
            sessionId = "s1",
            cliId = "antigravity",
            senderLabel = "Antigravity",
            streamEntryId = 42L,
            emittedAssistant = true,
            startedAtMs = 1_000_000L,
        )
        store.saveActiveRun(snap)

        val reopened = open()
        assertEquals(listOf("s1"), reopened.listSummaries().map { it.id })
        assertEquals(snap, reopened.loadActiveRun(maxAgeMs = 60_000L, nowMs = 1_030_000L))
        // Stale snapshot beyond TTL is auto-cleared
        assertEquals(null, reopened.loadActiveRun(maxAgeMs = 60_000L, nowMs = 1_100_000L))
        assertEquals(null, reopened.loadActiveRun(maxAgeMs = 60_000L, nowMs = 1_030_000L))

        reopened.saveActiveRun(snap)
        reopened.clearActiveRun()
        assertEquals(null, reopened.loadActiveRun(maxAgeMs = 60_000L, nowMs = 1_030_000L))
    }
}

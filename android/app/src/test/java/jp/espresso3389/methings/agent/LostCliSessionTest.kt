package jp.espresso3389.methings.agent

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LostCliSessionTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val id = "11111111-2222-4333-8444-555555555555"

    private fun done(rc: Int, err: String) =
        JSONObject().put("_methings_done", true).put("rc", rc).put("stderr_tail", err)

    private fun runner(vararg sessions: ChatSessionData): Pair<SessionStore, AgentRunner> {
        var activeId: String? = sessions.first().id
        val store = SessionStore(temp.root, { activeId }, { activeId = it })
        sessions.forEach(store::saveSession)
        return store to AgentRunner(store)
    }

    private fun chat(sid: String) = ChatSessionData(
        id = sid, title = sid, cliSessionIds = mapOf("claude" to id, "codex" to "other"),
        entries = listOf(ChatEntry(id = 1, role = ChatRole.USER, text = "hello")),
    )

    @Test
    fun recognisesEachCliButNotOtherFailures() {
        // As they arrive: the last stderr lines joined, with double quotes turned into single quotes.
        assertTrue(LostCliSession.isReportedBy("No conversation found with session ID: $id", id))
        assertTrue(LostCliSession.isReportedBy("Error: --resume requires a valid session ID or session title when used with --print. Usage: claude -p", "fake-1"))
        assertTrue(LostCliSession.isReportedBy("Reading additional input from stdin. Error: thread/resume: thread/resume failed: no rollout found for thread id $id (code -32600)", id))
        assertTrue(LostCliSession.isReportedBy("error: conversation '$id' not found", id))

        assertFalse(LostCliSession.isReportedBy("Error: Not logged in. Run `codex login`", id))
        assertFalse(LostCliSession.isReportedBy("API Error: 529 overloaded (session $id)", id))
        assertFalse(LostCliSession.isReportedBy("error: model not found", id))
        assertFalse(LostCliSession.isReportedBy("No conversation found with session ID: $id", ""))
    }

    @Test
    fun activeAndBackgroundChatsForgetTheDeadIdAndRestartOnce() {
        val (store, runner) = runner(chat("a"), chat("b"))
        for (sid in listOf("a", "b")) {
            var restarts = 0
            runner.registerExternalCliRun(sid, "r_$sid", "claude", "Claude", resumedCliSessionId = id) {
                restarts++
                runner.registerExternalCliRun(sid, "r2_$sid", "claude", "Claude")
            }
            runner.onCliStreamEvent("r_$sid", "claude", done(1, "No conversation found with session ID: $id"))
            assertEquals(1, restarts)
            assertEquals(mapOf("codex" to "other"), store.loadSession(sid)!!.cliSessionIds)
            assertTrue("chat stays busy", sid in runner.runningSessionIds.value)

            // The same failure from the new run is an ordinary error, not another restart.
            runner.onCliStreamEvent("r2_$sid", "claude", done(1, "No conversation found with session ID: $id"))
            assertEquals(1, restarts)
            assertFalse(sid in runner.runningSessionIds.value)
            assertEquals(ChatRole.ERROR, store.loadSession(sid)!!.entries.last().role)
        }
    }

    @Test
    fun runRestoredAfterAppRestartStillForgetsTheDeadId() {
        val (store, runner) = runner(chat("a"))
        runner.registerExternalCliRun("a", "r", "claude", "Claude") // Neither id nor restart survives a restart.
        runner.onCliStreamEvent("r", "claude", done(1, "No conversation found with session ID: $id"))
        assertEquals(mapOf("codex" to "other"), store.loadSession("a")!!.cliSessionIds)
        assertEquals(ChatRole.ERROR, store.loadSession("a")!!.entries.last().role)
    }

    @Test
    fun otherFailuresKeepTheSession() {
        val (store, runner) = runner(chat("a"))
        runner.registerExternalCliRun("a", "r", "claude", "Claude", resumedCliSessionId = id) { error("must not restart") }
        runner.onCliStreamEvent("r", "claude", done(1, "API Error: 529 overloaded"))
        assertEquals(id, store.loadSession("a")!!.cliSessionIds["claude"])
    }

    @Test
    fun recapKeepsTheNewestTurnsAndLeavesOutTheCurrentMessage() {
        val entries = (1..20).flatMap {
            listOf(
                ChatEntry(role = ChatRole.USER, text = "question $it."),
                ChatEntry(role = ChatRole.TOOL, text = "tool $it."),
                ChatEntry(role = ChatRole.ASSISTANT, sender = "Claude", text = "answer $it."),
            )
        } + ChatEntry(role = ChatRole.USER, text = "current message")
        val recap = LostCliSession.recap(entries)
        assertTrue(recap.endsWith("**User**: question 20.\n**Claude**: answer 20."))
        assertTrue(recap.contains("(28 earlier turns omitted)"))
        assertFalse(recap.contains("current message") || recap.contains("tool 20.") || recap.contains("question 14."))
        assertTrue(LostCliSession.recap(entries, maxChars = 60).contains("answer 20."))
        assertEquals("", LostCliSession.recap(entries.takeLast(1)))
    }
}

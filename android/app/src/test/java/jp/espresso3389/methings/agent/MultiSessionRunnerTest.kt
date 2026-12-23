package jp.espresso3389.methings.agent

import jp.espresso3389.methings.service.CliHarness
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MultiSessionRunnerTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun createRunner(): Pair<SessionStore, AgentRunner> {
        var activeId: String? = null
        val store = SessionStore(temp.root, { activeId }, { activeId = it })
        val runner = AgentRunner(store)
        return store to runner
    }

    @Test
    fun lookingAtAnotherChatDoesNotRewriteOrReorderChats() {
        var activeId: String? = null
        val store = SessionStore(temp.root, { activeId }, { activeId = it })
        store.saveSession(ChatSessionData(id = "newer", title = "Newer", updatedAtMs = 2000, lastCliId = "claude", lastModel = ""))
        store.saveSession(ChatSessionData(id = "older", title = "Older", updatedAtMs = 1000))
        val runner = AgentRunner(store)
        assertEquals("newer", runner.activeSessionId.value)
        val before = temp.root.resolve("newer.json").readText()

        assertTrue(runner.switchSession("older"))
        assertTrue(runner.switchSession("newer"))
        assertEquals(listOf("newer" to 2000L, "older" to 1000L), store.listSummaries().map { it.id to it.updatedAtMs })
        assertEquals(before, temp.root.resolve("newer.json").readText())

        assertTrue(runner.renameSession("newer", "Renamed"))
        assertTrue(runner.switchSession("older"))
        assertEquals("Renamed", store.loadSession("newer")!!.title)
        assertTrue(store.listSummaries().first { it.id == "newer" }.updatedAtMs > 2000)
    }

    @Test
    fun switchCreateDeleteAndSelectCliWorkWhileOtherSessionsAreRunning() {
        val (_, runner) = createRunner()
        val sidA = runner.activeSessionId.value

        // Session A starts running
        runner.registerExternalCliRun(sidA, "run_a", "claude", "Claude", "Claude running...")
        assertTrue(runner.isRunning.value)
        assertTrue(runner.anyRunning.value)
        assertEquals(listOf(sidA), runner.getRunningSessionIds())

        // Cannot delete running Session A
        assertFalse(runner.deleteSession(sidA))
        // Cannot change CLI on running Session A
        assertFalse(runner.recordSessionAgentSelection(CliHarness.CODEX, "gpt-5.4", sidA))

        // Creating a new Session B succeeds while Session A is running!
        assertTrue(runner.newSession())
        val sidB = runner.activeSessionId.value
        assertNotEquals(sidA, sidB)

        // Viewed session B is idle, while anyRunning remains true
        assertFalse(runner.isRunning.value)
        assertTrue(runner.anyRunning.value)
        assertEquals("Idle", runner.statusText.value)
        assertTrue(runner.isSessionRunning(sidA))
        assertFalse(runner.isSessionRunning(sidB))

        // Can select CLI on idle Session B while Session A is running
        assertTrue(runner.recordSessionAgentSelection(CliHarness.CODEX, "gpt-5.4", sidB))

        // Can create Session C and delete idle Session C while Session A is running
        assertTrue(runner.newSession())
        val sidC = runner.activeSessionId.value
        assertTrue(runner.deleteSession(sidC))

        // Switching back to running Session A reflects A's running state
        assertTrue(runner.switchSession(sidA))
        assertTrue(runner.isRunning.value)
        assertEquals("Claude running...", runner.statusText.value)
    }

    @Test
    fun backgroundCliEventsAndMcpToolResultsRouteToExactSessionWithoutCrossTalk() {
        val (store, runner) = createRunner()
        val sidA = runner.activeSessionId.value
        assertTrue(runner.newSession())
        val sidB = runner.activeSessionId.value

        // Both Session A (background) and Session B (currently viewed) are running concurrently
        runner.registerExternalCliRun(sidA, "run_a", "agy", "Antigravity", "A running")
        runner.registerExternalCliRun(sidB, "run_b", "claude", "Claude", "B running")
        assertEquals(sidB, runner.activeSessionId.value)

        // Stream assistant deltas into background Session A
        runner.onCliStreamEvent(
            runId = "run_a",
            cliId = "agy",
            json = JSONObject()
                .put("event", "step_update")
                .put("conversation_id", "conv_a_123")
                .put("step_update", JSONObject().put("step_type", "agent_response").put("text_delta", "Hello from ")),
        )
        runner.onCliStreamEvent(
            runId = "run_a",
            cliId = "agy",
            json = JSONObject()
                .put("event", "step_update")
                .put("step_update", JSONObject().put("step_type", "agent_response").put("text_delta", "Session A!")),
        )

        // Route an external MCP tool result with photo specifically to Session A by runId
        runner.onExternalMcpToolResult(
            toolName = "camera_capture",
            args = JSONObject().put("lens", "back"),
            result = ToolResult("t1", "camera_capture", "{\"ok\":true}", imageBase64Jpeg = "IMG_A_B64", durationMs = 120L),
            runId = "run_a",
            sessionId = sidA,
        )

        // Route a different MCP tool result specifically to Session B by sessionId
        runner.onExternalMcpToolResult(
            toolName = "sensor_read",
            args = JSONObject(),
            result = ToolResult("t2", "sensor_read", "{\"temp\":24.5}", durationMs = 15L),
            runId = null,
            sessionId = sidB,
        )

        // Viewed Session B must ONLY contain Session B's tool result (zero leakage from Session A!)
        val bEntries = runner.chatEntries.value
        assertEquals(1, bEntries.size)
        assertTrue(bEntries[0].title?.contains("sensor_read") == true)
        assertNull(bEntries[0].imageBase64Jpeg)

        // Complete background Session A while still viewing Session B
        runner.onCliStreamEvent(
            runId = "run_a",
            cliId = "agy",
            json = JSONObject().put("_methings_done", true).put("rc", 0),
        )
        assertFalse(runner.isSessionRunning(sidA))
        assertTrue(runner.isSessionRunning(sidB))
        assertTrue(runner.isRunning.value)

        // Stored Session A on disk has its streamed message, MCP tool card + image, and CLI conversation_id intact
        val savedA = store.loadSession(sidA)
        assertNotNull(savedA)
        assertEquals("conv_a_123", savedA!!.cliSessionIds["agy"])
        assertEquals(2, savedA.entries.size)
        assertEquals("Hello from Session A!", savedA.entries[0].text)
        assertTrue(savedA.entries[1].title?.contains("camera_capture") == true)
        assertEquals("IMG_A_B64", savedA.entries[1].imageBase64Jpeg)

        // Switching back to Session A displays all live background entries cleanly
        assertTrue(runner.switchSession(sidA))
        assertFalse(runner.isRunning.value)
        assertTrue(runner.anyRunning.value)
        assertEquals(2, runner.chatEntries.value.size)
        assertEquals("Hello from Session A!", runner.chatEntries.value[0].text)
        assertEquals("IMG_A_B64", runner.chatEntries.value[1].imageBase64Jpeg)
    }

    @Test
    fun enforcesMaxConcurrentSessionsLimitAndSeparatesStopCurrentFromStopAll() {
        val (_, runner) = createRunner()
        val s1 = runner.activeSessionId.value
        assertTrue(runner.newSession())
        val s2 = runner.activeSessionId.value
        assertTrue(runner.newSession())
        val s3 = runner.activeSessionId.value
        assertTrue(runner.newSession())
        val s4 = runner.activeSessionId.value

        runner.registerExternalCliRun(s1, "r1", "agy", "Antigravity")
        runner.registerExternalCliRun(s2, "r2", "claude", "Claude")
        runner.registerExternalCliRun(s3, "r3", "codex", "Codex")
        assertEquals(3, runner.getRunningSessionIds().size)

        // 4th concurrent session triggers max_concurrent_sessions
        assertEquals(s4, runner.activeSessionId.value)
        val rejection = runner.sendUserMessage("Run fourth session", triggerCli = true)
        assertEquals("max_concurrent_sessions", rejection)

        // stopCurrentSession stops ONLY s2 while s1 and s3 keep running
        runner.stopCurrentSession(sessionId = s2, stopSlam = false, silent = true)
        assertFalse(runner.isSessionRunning(s2))
        assertTrue(runner.isSessionRunning(s1))
        assertTrue(runner.isSessionRunning(s3))
        assertEquals(2, runner.getRunningSessionIds().size)

        // stopAll stops ALL remaining running sessions
        runner.stopAll(stopSlam = false, silent = true)
        assertTrue(runner.getRunningSessionIds().isEmpty())
        assertFalse(runner.anyRunning.value)
        assertFalse(runner.isRunning.value)
    }

    @Test
    fun multiActiveRunsPersistAndRestoreAcrossRestart() {
        var activeId: String? = null
        val store1 = SessionStore(temp.root, { activeId }, { activeId = it })
        val runner1 = AgentRunner(store1)
        val s1 = runner1.activeSessionId.value
        assertTrue(runner1.newSession())
        val s2 = runner1.activeSessionId.value

        runner1.registerExternalCliRun(s1, "run_persist_1", "agy", "Antigravity")
        runner1.registerExternalCliRun(s2, "run_persist_2", "claude", "Claude")
        runner1.flushStateForRestart()

        // Reopen SessionStore & AgentRunner simulating app restart
        val store2 = SessionStore(temp.root, { activeId }, { activeId = it })
        val runner2 = AgentRunner(store2)
        assertEquals(setOf(s1, s2), runner2.getRunningSessionIds().toSet())
        assertTrue(runner2.anyRunning.value)
        assertTrue(runner2.isRunning.value) // active session s2 is running

        // Late Claude event for background s1 still routes cleanly after restart
        runner2.onCliStreamEvent(
            runId = "run_persist_1",
            cliId = "agy",
            json = JSONObject()
                .put("type", "assistant")
                .put("message", JSONObject().put("content", JSONArray().put(JSONObject().put("type", "text").put("text", "Recovered A")))),
        )
        assertEquals("Recovered A", store2.loadSession(s1)!!.entries.last().text)
    }
}

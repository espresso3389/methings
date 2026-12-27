package jp.espresso3389.methings.agent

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

class SessionHandoffTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun createRunner(): Pair<SessionStore, AgentRunner> {
        var activeId: String? = null
        val store = SessionStore(temp.root, { activeId }, { activeId = it })
        val runner = AgentRunner(store)
        return store to runner
    }

    @Test
    fun buildStructuredDigestExtractsArtifactsAndBoundsLongTranscript() {
        val entries = mutableListOf<ChatEntry>()
        entries.add(ChatEntry(id = 1L, role = ChatRole.USER, text = "Build an Insta360 Link controller web app."))
        for (i in 2..20) {
            entries.add(ChatEntry(id = i.toLong(), role = ChatRole.USER, text = "Follow-up request #$i " + "x".repeat(200)))
            entries.add(ChatEntry(id = (i + 100).toLong(), role = ChatRole.ASSISTANT, text = "Completed step #$i " + "y".repeat(200)))
        }
        entries.add(
            ChatEntry(
                id = 201L,
                role = ChatRole.TOOL,
                title = "ui_app_create",
                text = JSONObject()
                    .put("app_card", true)
                    .put("id", "insta360_link")
                    .put("title", "Insta360 Link Controller")
                    .put("packaged", true)
                    .toString(),
            )
        )
        entries.add(
            ChatEntry(
                id = 202L,
                role = ChatRole.TOOL,
                title = "file_send",
                text = JSONObject()
                    .put("file_card", true)
                    .put("url", "/files/pano_01.jpg")
                    .put("filename", "pano_01.jpg")
                    .toString(),
            )
        )
        // Duplicate app_card should be deduplicated
        entries.add(
            ChatEntry(
                id = 203L,
                role = ChatRole.TOOL,
                title = "ui_app_create",
                text = JSONObject()
                    .put("app_card", true)
                    .put("id", "insta360_link")
                    .put("title", "Insta360 Link Controller")
                    .toString(),
            )
        )

        val session = ChatSessionData(
            id = "sess_src_1",
            title = "Insta360 Controller",
            entries = entries,
        )
        val preview = SessionHandoffBuilder.buildStructuredDigest(
            session = session,
            sourceDeviceName = "Pixel 11 Pro",
            sourceHandle = "pixel11pro",
            sourceBackend = "Android Linux Terminal (AVF)",
            maxTailTurns = 6,
            maxChars = 2_400,
        )

        assertEquals("sess_src_1", preview.sessionId)
        assertEquals(2, preview.artifacts.size)
        assertTrue(preview.artifacts.any { it.kind == "app" && it.id == "insta360_link" && it.packaged })
        assertTrue(preview.artifacts.any { it.kind == "file" && it.name == "pano_01.jpg" && it.path == "/files/pano_01.jpg" })
        assertTrue(preview.summaryText.contains("Pixel 11 Pro (@pixel11pro, Android Linux Terminal (AVF))"))
        assertTrue(preview.summaryText.contains("Build an Insta360 Link controller web app."))
        assertTrue(preview.summaryText.contains("earlier turns omitted"))
        assertTrue(preview.summaryText.length <= 2_430)
    }

    @Test
    fun buildReceivingAgentContextIncludesExplicitDeviceBoundaryGuardrails() {
        val ctx = SessionHandoffBuilder.buildReceivingAgentContext(
            sourceDeviceName = "Pixel 11 Pro",
            sourceHandle = "pixel11pro",
            sourceBackend = "Android Linux Terminal (AVF)",
            sourceSessionId = "s_orig",
            sourceTitle = "Camera Tuning",
            targetDeviceName = "Fold8",
            targetHandle = "fold8",
            targetBackend = "Termux Ubuntu",
            summary = "1. Goal: Tune camera exposure.",
            transferredItems = listOf("App `cam_ctrl` (port :34005)", "File `sample.jpg`"),
        )
        assertTrue(ctx.contains("[Cross-Device Session Handoff]"))
        assertTrue(ctx.contains("Fold8") && ctx.contains("@fold8") && ctx.contains("Termux Ubuntu"))
        assertTrue(ctx.contains("Pixel 11 Pro") && ctx.contains("@pixel11pro"))
        assertTrue(ctx.contains("Do NOT assume local file paths"))
        assertTrue(ctx.contains("peer_tool(\"@pixel11pro\""))
        assertTrue(ctx.contains("App `cam_ctrl` (port :34005)"))
        assertTrue(ctx.contains("1. Goal: Tune camera exposure."))
    }

    @Test
    fun sessionStoreRoundTripsHandoffContextAndOmitsWhenNull() {
        val withCtx = ChatSessionData(
            id = "h1",
            title = "Handed Off",
            handoffContext = "[Cross-Device Session Handoff]\nSummary here",
        )
        val raw = SessionStore.serializeSession(withCtx)
        val restored = SessionStore.deserializeSession(raw)
        assertEquals(withCtx.handoffContext, restored.handoffContext)

        val plain = ChatSessionData(id = "h2", title = "Plain")
        val plainRaw = SessionStore.serializeSession(plain)
        assertFalse(JSONObject(plainRaw).has("handoffContext"))
        assertNull(SessionStore.deserializeSession(plainRaw).handoffContext)
    }

    @Test
    fun createHandedOffSessionCreatesCleanNewSessionWithCardAndPreservesOriginal() {
        val (store, runner) = createRunner()
        val origId = runner.activeSessionId.value
        assertNotNull(origId)

        val created = runner.createHandedOffSession(
            sourceDeviceName = "Pixel 11 Pro",
            sourceHandle = "@pixel11pro",
            sourceBackend = "Android Linux Terminal (AVF)",
            sourceSessionId = "src_42",
            sourceTitle = "Rover Nav",
            targetDeviceName = "Fold8",
            targetHandle = "fold8",
            targetBackend = "Termux Ubuntu",
            summary = "Built rover PID loop; next step is testing indoors.",
            transferredItems = listOf("App `rover_ui` (port :34001)"),
            initialPrompt = "",
            switchTo = true,
        )

        assertNotEquals(origId, created.id)
        assertEquals(created.id, runner.activeSessionId.value)
        assertEquals("Rover Nav (from @pixel11pro)", created.title)
        assertTrue(created.cliSessionIds.isEmpty())
        assertTrue(created.handoffContext?.contains("[Cross-Device Session Handoff]") == true)
        assertEquals(1, created.entries.size)
        val cardJson = JSONObject(created.entries.first().text)
        assertTrue(cardJson.optBoolean("handoff_card", false))
        assertEquals("pixel11pro", cardJson.optString("source_handle"))
        assertEquals("Fold8", cardJson.optString("target_device_name"))
        assertEquals("App `rover_ui` (port :34001)", cardJson.getJSONArray("transferred_items").getString(0))

        // Persisted cleanly in SessionStore and original session remains intact
        val reloaded = store.loadSession(created.id)
        assertNotNull(reloaded)
        assertEquals(created.handoffContext, reloaded?.handoffContext)
        assertNotNull(store.loadSession(origId))
    }

    @Test
    fun appHandoffRunsInItsOwnChatAndLeavesTheOpenChatAlone() {
        val (store, runner) = createRunner()
        val openId = runner.activeSessionId.value

        val first = runner.receiveAppHandoff("@pixel11pro", "Wi-Fi CSI Motion Radar", "Start wifi_csi_radar")

        assertNull(first.rejection)
        assertEquals("Wi-Fi CSI Motion Radar (from @pixel11pro)", first.title)
        assertNotEquals(openId, first.sessionId)
        assertEquals(openId, runner.activeSessionId.value)
        assertTrue(runner.chatEntries.value.isEmpty())
        val entry = store.loadSession(first.sessionId)!!.entries.first()
        assertEquals(ChatRole.USER, entry.role)
        assertEquals("@pixel11pro", entry.sender)
        assertEquals("Start wifi_csi_radar", entry.text)

        val second = runner.receiveAppHandoff("pixel11pro", "x".repeat(200), "Again")
        assertNotEquals(first.sessionId, second.sessionId)
        assertTrue(second.title.length <= 64 && second.title.endsWith(" (from @pixel11pro)"))
        awaitIdle(runner)
    }

    @Test
    fun aBuildAnswerGoesToTheChatThatAskedAndWaitsWhileItIsBusy() {
        val (store, runner) = createRunner()
        val asked = runner.activeSessionId.value
        runner.sendUserMessage("Change yourself", triggerCli = false)
        runner.newSession()
        val open = runner.activeSessionId.value
        assertNotEquals(asked, open)

        runner.registerExternalCliRun(asked, "r1", "claude", "Claude")
        assertEquals(AgentRunner.Delivery.BUSY, runner.deliver(asked, "@bootstrap", "Installed"))
        assertEquals(1, store.loadSession(asked)!!.entries.size)

        runner.stopCurrentSession(sessionId = asked, silent = true)
        assertEquals(AgentRunner.Delivery.DONE, runner.deliver(asked, "@bootstrap", "Installed"))
        assertTrue(store.loadSession(asked)!!.entries.any { it.sender == "@bootstrap" && it.text == "Installed" })
        assertTrue(runner.chatEntries.value.isEmpty())
        awaitIdle(runner)

        assertEquals(AgentRunner.Delivery.DONE, runner.deliver("gone", "@bootstrap", "Declined", wake = false))
        assertEquals("Declined", runner.chatEntries.value.single().text)
        assertFalse(runner.isSessionRunning(open))
    }

    @Test
    fun appHandoffIsHeldInItsOwnChatWhenNoAgentSlotIsFree() {
        val (store, runner) = createRunner()
        val openId = runner.activeSessionId.value
        runner.maxConcurrentSessions = 1
        runner.registerExternalCliRun(openId, "r1", "claude", "Claude")

        val held = runner.receiveAppHandoff("pixel11pro", "Radar", "Start wifi_csi_radar")

        assertEquals("max_concurrent_sessions", held.rejection)
        assertFalse(runner.isSessionRunning(held.sessionId))
        assertEquals(openId, runner.activeSessionId.value)
        val saved = store.loadSession(held.sessionId)!!
        assertEquals("Start wifi_csi_radar", saved.handoffContext)
        assertEquals(1, saved.entries.size)
        assertTrue(saved.entries.first().text.contains("Start wifi_csi_radar"))
        runner.stopAll(stopSlam = false, silent = true)
    }

    private fun awaitIdle(runner: AgentRunner) {
        val deadline = System.currentTimeMillis() + 5_000L
        while (runner.anyRunning.value && System.currentTimeMillis() < deadline) Thread.sleep(20L)
        assertFalse(runner.anyRunning.value)
    }
}

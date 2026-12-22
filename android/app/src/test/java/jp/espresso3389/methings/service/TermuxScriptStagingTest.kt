package jp.espresso3389.methings.service

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TermuxScriptStagingTest {

    @Test
    fun stagingStoreStoresRetrievesAndExpiresScripts() {
        var now = 1_000L
        val store = TermuxScriptStagingStore(
            ttlMs = 60_000L,
            maxEntries = 2,
            nowProvider = { now },
        )

        val id1 = store.stage("echo one")
        assertTrue(Regex("^[0-9a-f]{32}$").matches(id1))
        assertEquals("echo one", store.get(id1))
        assertNull(store.get("../etc/passwd"))
        assertNull(store.get("not-a-valid-hex-id"))

        now += 10_000L
        val id2 = store.stage("echo two")
        now += 10_000L
        val id3 = store.stage("echo three")

        // Oldest entry (id1) is evicted when exceeding maxEntries=2
        assertNull(store.get(id1))
        assertEquals("echo two", store.get(id2))
        assertEquals("echo three", store.get(id3))

        // After TTL expires, remaining entries are purged on read
        now += 60_000L
        assertNull(store.get(id2))
        assertNull(store.get(id3))
    }

    @Test
    fun prootCommandKeepsSmallScriptsInline() {
        var stagedCount = 0
        val cmd = buildTermuxProotBashCommand(
            innerScript = "echo 'hello world'",
            safeLog = "methings_test.log",
            useWakeLock = false,
            stageScript = {
                stagedCount++
                "0123456789abcdef0123456789abcdef"
            },
        )

        assertEquals(0, stagedCount)
        assertTrue(cmd.contains("exec > \"\$HOME/methings_test.log\" 2>&1"))
        assertFalse(cmd.contains("termux-wake-lock"))
        assertTrue(cmd.contains("proot-distro login ubuntu -- bash -lc 'echo '\"'\"'hello world'\"'\"''"))
    }

    @Test
    fun prootCommandStagesLargeScriptsWellBelowMaxArgStrlen() {
        val store = TermuxScriptStagingStore()
        val largeScript = "#!/usr/bin/env bash\n" + "echo 'payload'\n".repeat(12_000)
        assertTrue(largeScript.toByteArray(Charsets.UTF_8).size > 131_072)

        val cmd = buildTermuxProotBashCommand(
            innerScript = largeScript,
            safeLog = "methings_termux_runner.log",
            useWakeLock = true,
            stageScript = { store.stage(it) },
        )

        val cmdBytes = cmd.toByteArray(Charsets.UTF_8).size
        assertTrue("Expected compact loader command, got $cmdBytes bytes", cmdBytes < 1024)
        assertTrue(cmd.contains("termux-wake-lock 2>/dev/null || true"))
        assertTrue(cmd.contains("http://127.0.0.1:33390/termux/script/"))

        val match = Regex("http://127\\.0\\.0\\.1:33390/termux/script/([0-9a-f]{32})").find(cmd)
        assertNotNull(match)
        val id = match!!.groupValues[1]
        assertEquals(largeScript, store.get(id))
    }

    @Test
    fun runCommandArgumentStagesOversizedRawBashCommand() {
        val store = TermuxScriptStagingStore()
        val small = "echo ok"
        assertEquals(small, buildTermuxRunCommandArgument(small, stageScript = { store.stage(it) }))

        val oversized = "A".repeat(150_000)
        val stagedCmd = buildTermuxRunCommandArgument(oversized, stageScript = { store.stage(it) })
        assertTrue(stagedCmd.toByteArray(Charsets.UTF_8).size < 1024)

        val match = Regex("http://127\\.0\\.0\\.1:33390/termux/script/([0-9a-f]{32})").find(stagedCmd)
        assertNotNull(match)
        assertEquals(oversized, store.get(match!!.groupValues[1]))
    }

    @Test
    fun avfRunnerUpgradeScriptStaysTinyAndAtomicWithoutInlineBase64() {
        val directScript = buildAvfRunnerUpgradeScript(fallbackDownloadUrl = null)
        assertTrue(directScript.toByteArray(Charsets.UTF_8).size < 1024)
        assertFalse(directScript.contains("curl"))
        assertTrue(directScript.contains("runner.py.tmp"))
        assertTrue(directScript.contains("mv -f"))

        val fallbackUrl = "http://127.0.0.1:33394/termux/script/0123456789abcdef0123456789abcdef"
        val fallbackScript = buildAvfRunnerUpgradeScript(fallbackDownloadUrl = fallbackUrl)
        assertTrue(fallbackScript.toByteArray(Charsets.UTF_8).size < 1024)
        assertTrue(fallbackScript.contains("curl -fsSL"))
        assertTrue(fallbackScript.contains(fallbackUrl))
        assertTrue(fallbackScript.contains("mv -f"))
    }

    @Test
    fun resolveImportedAppKindHandlesStaleRunnerManifestFallback() {
        assertEquals("android", resolveImportedAppKind(JSONObject().put("kind", "android")))
        assertEquals("web", resolveImportedAppKind(JSONObject().put("kind", "web")))

        // Older runner.py omits top-level "kind" and only includes manifest.kind
        val staleRunnerRes = JSONObject().put(
            "manifest",
            JSONObject().put("id", "melody-ear").put("kind", "android"),
        )
        assertEquals("android", resolveImportedAppKind(staleRunnerRes))

        // Fallback via manifest.android.package_name
        val androidMetaOnly = JSONObject().put(
            "manifest",
            JSONObject().put("android", JSONObject().put("package_name", "org.methings.melodyear")),
        )
        assertEquals("android", resolveImportedAppKind(androidMetaOnly))

        assertEquals("web", resolveImportedAppKind(JSONObject()))
    }

    @Test
    fun claudeChatCommandExportsSandboxWhenRunningAsRoot() {
        val fresh = buildCliChatCommand(
            cli = CliHarness.CLAUDE,
            safeSessId = "",
            safeModel = "claude-sonnet-4-6",
            streamSpeech = true,
            scopedMcpUrl = "http://127.0.0.1:33390/mcp?run=r1&session=s1",
            claudeMcpConfigPath = "/tmp/methings_mcp_r1.json",
        )
        assertTrue(fresh.contains("export IS_SANDBOX=1"))
        assertTrue(fresh.contains("id -u"))
        assertTrue(fresh.contains("--permission-mode bypassPermissions"))
        assertTrue(fresh.contains("--include-partial-messages"))
        assertTrue(fresh.contains("--model 'claude-sonnet-4-6'"))
        assertFalse(fresh.contains("--resume"))

        val resumed = buildCliChatCommand(
            cli = CliHarness.CLAUDE,
            safeSessId = "sess_123",
            safeModel = "",
            streamSpeech = false,
            scopedMcpUrl = "http://127.0.0.1:33390/mcp?run=r2&session=s1",
            claudeMcpConfigPath = "/tmp/methings_mcp_r2.json",
        )
        assertTrue(resumed.contains("export IS_SANDBOX=1"))
        assertTrue(resumed.contains("--resume 'sess_123'"))
        assertTrue(resumed.contains("--permission-mode bypassPermissions"))

        val codex = buildCliChatCommand(
            cli = CliHarness.CODEX,
            safeSessId = "",
            safeModel = "",
            streamSpeech = false,
            scopedMcpUrl = "http://127.0.0.1:33390/mcp?run=r3&session=s1",
            claudeMcpConfigPath = "/tmp/methings_mcp_r3.json",
        )
        assertFalse(codex.contains("IS_SANDBOX"))
    }

    @Test
    fun appHandoffRepliesInTheReceivingDevicesDisplayLanguage() {
        assertEquals("Japanese", handoffReplyLanguage("ja", "en"))
        assertEquals("English", handoffReplyLanguage("en", "ja"))
        assertEquals("Japanese", handoffReplyLanguage("auto", "ja"))
        assertEquals("English", handoffReplyLanguage("", "fr"))
    }

    @Test
    fun appHandoffFallsBackToOpenChatOnlyForPeersWithoutTheRoute() {
        assertTrue(isAppHandoffUnsupported(404, "not_found"))
        assertTrue(isAppHandoffUnsupported(403, "peer_scope_denied"))
        assertFalse(isAppHandoffUnsupported(200, ""))
        assertFalse(isAppHandoffUnsupported(400, "missing_prompt"))
        assertFalse(isAppHandoffUnsupported(500, ""))
    }
}

package jp.espresso3389.methings.device

import jp.espresso3389.methings.agent.AgentRunner
import jp.espresso3389.methings.agent.SessionStore
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class StorageHealthManagerTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun inspectAndCleanPreserveProtectedDataAndRecentFilesWhileReclaimingSafeAndDeep() {
        val filesDir = tmp.newFolder("files")
        val cacheDir = tmp.newFolder("cache")
        val nowMs = 1_800_000_000_000L

        // Protected files (must NEVER be touched)
        val protSession = File(File(filesDir, "sessions").apply { mkdirs() }, "s1.json").apply { writeText("{\"id\":\"s1\"}") }
        val protApp = File(File(filesDir, "web_apps").apply { mkdirs() }, "demo.html").apply { writeText("<h1>app</h1>") }
        val protBrain = File(File(filesDir, "brain").apply { mkdirs() }, "memory.md").apply { writeText("remember me") }

        // Safe cleanable: old OTA APK (> 1h) + fresh OTA APK (< 1h, must be kept)
        val otaDir = File(cacheDir, "ota").apply { mkdirs() }
        val oldApk = File(otaDir, "old.apk").apply {
            writeBytes(ByteArray(4096))
            setLastModified(nowMs - 3L * 3600_000L)
        }
        val freshApk = File(otaDir, "downloading.apk").apply {
            writeBytes(ByteArray(2048))
            setLastModified(nowMs - 10_000L)
        }

        // Safe cleanable: expired attachment (> 24h)
        val attDir = File(cacheDir, "attachments").apply { mkdirs() }
        val oldAtt = File(attDir, "prompt.txt").apply {
            writeBytes(ByteArray(1024))
            setLastModified(nowMs - 48L * 3600_000L)
        }

        // Deep cleanable: shared_files > 14d vs recent shared file
        val sharedDir = File(filesDir.parentFile, "no_backup/shared_files").apply { mkdirs() }
        val oldShared = File(sharedDir, "old_pano.jpg").apply {
            writeBytes(ByteArray(8192))
            setLastModified(nowMs - 20L * 86_400_000L)
        }
        val newShared = File(sharedDir, "recent.jpg").apply {
            writeBytes(ByteArray(1024))
            setLastModified(nowMs - 2L * 86_400_000L)
        }

        val linuxCleanCalls = mutableListOf<Pair<String, List<String>>>()
        val mgr = StorageHealthManager(
            filesDir = filesDir,
            cacheDir = cacheDir,
            sharedFilesDir = sharedDir,
            fsStatsProvider = { StorageFsStats(totalBytes = 100L * 1024 * 1024 * 1024, freeBytes = 20L * 1024 * 1024 * 1024) },
            activeSessionIdsProvider = { setOf("s1") },
            linuxHealthFetcher = { keep, _ ->
                assertEquals(setOf("s1"), keep)
                JSONObject().apply {
                    put("ok", true)
                    put("fs", JSONObject().put("total_bytes", 32L * 1024 * 1024 * 1024).put("free_bytes", 12L * 1024 * 1024 * 1024).put("used_bytes", 20L * 1024 * 1024 * 1024).put("used_pct", 62.5))
                    put("io_monitor", JSONObject().put("available", true).put("total_5m_bytes", 250L * 1024 * 1024).put("burst_alert", true).put("top_writers", JSONArray().put(JSONObject().put("pid", 99).put("name", "node").put("write_5m_bytes", 250L * 1024 * 1024))))
                    put("categories", JSONArray()
                        .put(JSONObject().put("id", "linux_runner_logs").put("tier", "safe").put("bytes", 50_000L).put("count", 10))
                        .put(JSONObject().put("id", "linux_cli_logs").put("tier", "deep").put("bytes", 90_000L).put("count", 5))
                    )
                }
            },
            linuxCleanExecutor = { mode, cats, _, _, _ ->
                linuxCleanCalls.add(mode to cats)
                JSONObject().put("ok", true).put("freed_bytes", 50_000L).put("fstrim_ok", true).put("results", JSONArray())
            },
            clockMs = { nowMs },
        )

        val rep = mgr.inspect(maxAgeDays = 14)
        assertEquals("critical", rep.getString("status"))
        assertTrue(rep.getJSONArray("alerts").toString().contains("io_write_burst"))
        assertEquals(4096L + 1024L + 50_000L, rep.getLong("reclaimable_safe_bytes"))
        assertEquals(8192L + 90_000L, rep.getLong("reclaimable_deep_bytes"))

        // Safe clean removes oldApk + oldAtt + calls Linux safe clean, but preserves freshApk, oldShared, newShared, and protected files
        val safeRes = mgr.clean(mode = "safe")
        assertTrue(safeRes.getBoolean("ok"))
        assertTrue(safeRes.getBoolean("fstrim_ok"))
        assertFalse(oldApk.exists())
        assertFalse(oldAtt.exists())
        assertTrue(freshApk.exists())
        assertTrue(oldShared.exists())
        assertTrue(newShared.exists())
        assertTrue(protSession.exists() && protApp.exists() && protBrain.exists())
        assertEquals("safe", linuxCleanCalls.single().first)

        // Selected deep clean removes oldShared (>14d) only, preserving newShared and protected files
        val deepRes = mgr.clean(mode = "selected", categories = listOf("android_shared_files_old", "linux_cli_logs"))
        assertTrue(deepRes.getBoolean("ok"))
        assertFalse(oldShared.exists())
        assertTrue(newShared.exists())
        assertTrue(protSession.exists() && protApp.exists() && protBrain.exists())
        assertEquals("selected", linuxCleanCalls.last().first)
        assertEquals(listOf("linux_cli_logs"), linuxCleanCalls.last().second)
    }

    @Test
    fun debouncedBackgroundStreamingAvoidsPerTokenWritesAndFlushesCleanlyOnSwitch() {
        val sessDir = tmp.newFolder("debounce_sessions")
        var activeId: String? = null
        val store = SessionStore(sessDir, { activeId }, { activeId = it })
        val runner = AgentRunner(store)
        runner.bgStreamFlushIntervalMs = 60_000L // Long debounce window for deterministic testing

        val sidBg = runner.activeSessionId.value
        assertTrue(runner.newSession())
        val sidFg = runner.activeSessionId.value

        runner.registerExternalCliRun(sidBg, "run_bg", "agy", "Antigravity", "Streaming")
        assertEquals(sidFg, runner.activeSessionId.value)

        // Stream 30 small deltas into background session
        for (i in 1..30) {
            runner.onCliStreamEvent(
                runId = "run_bg",
                cliId = "agy",
                json = JSONObject()
                    .put("event", "step_update")
                    .put("step_update", JSONObject().put("step_type", "agent_response").put("text_delta", "t$i ")),
            )
        }

        // Only the very first delta created the disk entry; deltas 2..30 remained buffered in RAM (zero flash churn!)
        val onDiskMidStream = store.loadSession(sidBg)!!.entries.single().text
        assertEquals("t1 ", onDiskMidStream)

        // Switching to sidBg flushes all buffered deltas cleanly with zero data loss
        assertTrue(runner.switchSession(sidBg))
        val expected = (1..30).joinToString("") { "t$it " }
        assertEquals(expected, runner.chatEntries.value.single().text)
        assertEquals(expected, store.loadSession(sidBg)!!.entries.single().text)
    }

    @Test
    fun peerScopeAllowsStorageHealthInSafeAndRestrictsCleanToFull() {
        assertTrue(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_SAFE, "GET", "/ui/storage/health"))
        assertTrue(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_SAFE, "POST", "/tool", "storage_health"))
        assertFalse(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_SAFE, "POST", "/ui/storage/clean"))
        assertFalse(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_SAFE, "POST", "/tool", "storage_clean"))
        assertTrue(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_FULL, "POST", "/ui/storage/clean"))
        assertTrue(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_FULL, "POST", "/tool", "storage_clean"))
    }
}

package jp.espresso3389.methings.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdaterTest {

    @Test
    fun parseManifestParsesFieldsCorrectly() {
        val json = """
            {
              "versionCode": 3,
              "versionName": "2.0.0-alpha3",
              "apkUrl": "https://example.workers.dev/releases/methings-v2-2.0.0-alpha3.apk",
              "sha256": "ABCDEF123456",
              "sizeBytes": 12345678,
              "notes": "M5Stack improvements",
              "publishedAt": "2026-12-08T08:00:00Z"
            }
        """.trimIndent()

        val manifest = AppUpdater.parseManifest(json)
        assertEquals(3, manifest.versionCode)
        assertEquals("2.0.0-alpha3", manifest.versionName)
        assertEquals("abcdef123456", manifest.sha256)
        assertEquals(12345678L, manifest.sizeBytes)
        assertEquals("M5Stack improvements", manifest.notes)
    }

    @Test
    fun isNewerComparesVersionCodes() {
        assertTrue(AppUpdater.isNewer(2, 1))
        assertFalse(AppUpdater.isNewer(1, 1))
        assertFalse(AppUpdater.isNewer(1, 2))
    }

    @Test
    fun waitingBlockersStateIsBusyAndSerializesBlockerJson() {
        val blocker = UpdateBlocker(id = "camera_record_video", label = "Video Recording", detail = "camera_record_video")
        val state = OtaProgressState(
            phase = "waiting_blockers",
            targetVersion = "2.0.0-alpha238",
            percent = 100,
            blockers = listOf(blocker),
        )
        assertTrue(state.isBusy())
        val j = blocker.toJson()
        assertEquals("camera_record_video", j.getString("id"))
        assertEquals("Video Recording", j.getString("label"))
        assertEquals("camera_record_video", j.getString("detail"))
        assertFalse(OtaProgressState(phase = "idle").isBusy())
    }

    @Test
    fun shouldAttemptAutoUpdateEnforcesSettingAdbBlockersAndRetryBackoff() {
        val now = 10_000_000L
        assertEquals(
            true to "",
            AppUpdater.shouldAttemptAutoUpdate(
                autoUpdateEnabled = true,
                hasUpdate = true,
                targetVersionCode = 300,
                isBusy = false,
                adbReady = true,
                hasBlockers = false,
                lastFailedVersionCode = 0,
                failCount = 0,
                lastFailAtMs = 0L,
                nowMs = now,
            )
        )
        assertEquals(
            false to "disabled",
            AppUpdater.shouldAttemptAutoUpdate(
                autoUpdateEnabled = false,
                hasUpdate = true,
                targetVersionCode = 300,
                isBusy = false,
                adbReady = true,
                hasBlockers = false,
                lastFailedVersionCode = 0,
                failCount = 0,
                lastFailAtMs = 0L,
                nowMs = now,
            )
        )
        assertEquals(
            false to "adb_not_ready",
            AppUpdater.shouldAttemptAutoUpdate(
                autoUpdateEnabled = true,
                hasUpdate = true,
                targetVersionCode = 300,
                isBusy = false,
                adbReady = false,
                hasBlockers = false,
                lastFailedVersionCode = 0,
                failCount = 0,
                lastFailAtMs = 0L,
                nowMs = now,
            )
        )
        assertEquals(
            false to "blockers_active",
            AppUpdater.shouldAttemptAutoUpdate(
                autoUpdateEnabled = true,
                hasUpdate = true,
                targetVersionCode = 300,
                isBusy = false,
                adbReady = true,
                hasBlockers = true,
                lastFailedVersionCode = 0,
                failCount = 0,
                lastFailAtMs = 0L,
                nowMs = now,
            )
        )
        assertEquals(
            false to "retry_backoff",
            AppUpdater.shouldAttemptAutoUpdate(
                autoUpdateEnabled = true,
                hasUpdate = true,
                targetVersionCode = 300,
                isBusy = false,
                adbReady = true,
                hasBlockers = false,
                lastFailedVersionCode = 300,
                failCount = 1,
                lastFailAtMs = now - 30 * 60 * 1000L,
                nowMs = now,
            )
        )
        assertEquals(
            true to "",
            AppUpdater.shouldAttemptAutoUpdate(
                autoUpdateEnabled = true,
                hasUpdate = true,
                targetVersionCode = 300,
                isBusy = false,
                adbReady = true,
                hasBlockers = false,
                lastFailedVersionCode = 300,
                failCount = 1,
                lastFailAtMs = now - AppUpdater.AUTO_UPDATE_RETRY_BACKOFF_MS,
                nowMs = now,
            )
        )
        assertEquals(
            false to "max_retries_reached",
            AppUpdater.shouldAttemptAutoUpdate(
                autoUpdateEnabled = true,
                hasUpdate = true,
                targetVersionCode = 300,
                isBusy = false,
                adbReady = true,
                hasBlockers = false,
                lastFailedVersionCode = 300,
                failCount = AppUpdater.MAX_AUTO_UPDATE_RETRIES,
                lastFailAtMs = now - 24 * 60 * 60 * 1000L,
                nowMs = now,
            )
        )
        // A newer versionCode should bypass previous version's failure count
        assertEquals(
            true to "",
            AppUpdater.shouldAttemptAutoUpdate(
                autoUpdateEnabled = true,
                hasUpdate = true,
                targetVersionCode = 301,
                isBusy = false,
                adbReady = true,
                hasBlockers = false,
                lastFailedVersionCode = 300,
                failCount = AppUpdater.MAX_AUTO_UPDATE_RETRIES,
                lastFailAtMs = now - 1000L,
                nowMs = now,
            )
        )
    }
}

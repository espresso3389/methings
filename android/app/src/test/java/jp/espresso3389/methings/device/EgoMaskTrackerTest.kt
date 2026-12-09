package jp.espresso3389.methings.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EgoMaskTrackerTest {

    @Test
    fun masksPersistentCloseMotionlessWireWhileKeepingMovingWorldUnmasked() {
        val tracker = EgoMaskTracker(gridW = 8, gridH = 6)
        val size = 8 * 6

        // Simulate 6 motion frames (robot rotating):
        // - Cell (6, 5) is a dangling wire fixed at ~0.24m (+/- 1cm) in front of the camera
        // - Cell (3, 2) is a real chair/wall whose depth varies as the robot rotates (0.9m -> 2.1m)
        val wireIdx = 5 * 8 + 6
        val worldIdx = 2 * 8 + 3
        val wireDepths = floatArrayOf(0.24f, 0.25f, 0.24f, 0.23f, 0.25f, 0.24f)
        val worldDepths = floatArrayOf(0.90f, 1.35f, 1.80f, 0.75f, 1.60f, 2.10f)

        for (f in 0 until 6) {
            val grid = FloatArray(size) { 1.5f + f * 0.15f }
            grid[wireIdx] = wireDepths[f]
            grid[worldIdx] = worldDepths[f]
            tracker.updateOnMotion(grid)
        }

        assertEquals(1, tracker.maskedCount)
        assertTrue(tracker.isMasked(sx = 65, sy = 55, imgW = 80, imgH = 60))
        assertFalse(tracker.isMasked(sx = 35, sy = 25, imgW = 80, imgH = 60))
    }
}

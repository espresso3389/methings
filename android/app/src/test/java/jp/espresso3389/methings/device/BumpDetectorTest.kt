package jp.espresso3389.methings.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class BumpDetectorTest {

    @Test
    fun detectsCollisionSpikeAboveFloorVibrationAndClassifiesCornerSide() {
        val detector = BumpDetector(spikeThresholdMps2 = 7.5, debounceMs = 1200L)

        // Warm up with normal floor vibration (~0.9 m/s^2)
        for (i in 1..12) {
            assertNull(detector.onLinearAccel(0.6, 0.2, 0.7, nowMs = i * 20L))
        }

        // Normal motor launch jerk (~4.2 m/s^2) must NOT false-trigger!
        assertNull(detector.onLinearAccel(0.5, 0.3, 4.2, nowMs = 300L))

        // Vertical floor-seam / mat jolt (strong ay, weak horizontal) must NOT false-trigger!
        assertNull(detector.onLinearAccel(1.0, 14.0, 1.2, nowMs = 340L))

        // Sharp head-on impact (9.2 m/s^2) -> triggers "center" bump
        detector.onGyroYaw(0.1)
        val centerBump = detector.onLinearAccel(0.5, 0.3, 9.2, nowMs = 400L)
        assertNotNull(centerBump)
        assertEquals("center", centerBump!!.side)

        // Debounced within 1200ms
        assertNull(detector.onLinearAccel(0.5, 0.3, 9.8, nowMs = 900L))

        // Corner clip after debounce with strong CCW yaw kick -> "right"
        detector.onGyroYaw(2.4)
        val rightBump = detector.onLinearAccel(8.2, 0.2, 4.5, nowMs = 1700L)
        assertNotNull(rightBump)
        assertEquals("right", rightBump!!.side)

        // Consume clears latch
        assertNotNull(detector.consumeBump(nowMs = 1750L))
        assertNull(detector.peekActiveBump(nowMs = 1780L))
    }
}

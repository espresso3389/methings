package jp.espresso3389.methings.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class BumpDetectorTest {

    @Test
    fun detectsCollisionSpikeAboveFloorVibrationAndClassifiesCornerSide() {
        val detector = BumpDetector(spikeThresholdMps2 = 3.8, debounceMs = 500L)

        // Warm up with normal floor vibration (~0.9 m/s^2)
        for (i in 1..12) {
            assertNull(detector.onLinearAccel(0.6, 0.2, 0.7, nowMs = i * 20L))
        }

        // Sharp head-on impact (5.5 m/s^2) -> triggers "center" bump
        detector.onGyroYaw(0.1)
        val centerBump = detector.onLinearAccel(0.5, 0.3, 5.5, nowMs = 300L)
        assertNotNull(centerBump)
        assertEquals("center", centerBump!!.side)

        // Debounced within 500ms
        assertNull(detector.onLinearAccel(0.5, 0.3, 6.0, nowMs = 450L))

        // Corner clip after debounce with strong CCW yaw kick -> "right"
        detector.onGyroYaw(2.4)
        val rightBump = detector.onLinearAccel(4.8, 0.2, 3.2, nowMs = 950L)
        assertNotNull(rightBump)
        assertEquals("right", rightBump!!.side)

        // Consume clears latch
        assertNotNull(detector.consumeBump(nowMs = 1000L))
        assertNull(detector.peekActiveBump(nowMs = 1020L))
    }
}

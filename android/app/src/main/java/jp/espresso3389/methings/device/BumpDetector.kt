package jp.espresso3389.methings.device

import kotlin.math.abs
import kotlin.math.hypot

/**
 * Virtual physical bumper powered by high-rate linear acceleration + gyroscope readings.
 *
 * Detects sharp impact shocks above the rolling floor-vibration baseline and classifies
 * whether the impact was head-on ("center") or clipped a corner ("left" / "right") from
 * the simultaneous yaw-rate kick. Latches bump events so slower 10Hz control loops never
 * miss brief 20ms collisions.
 */
class BumpDetector(
    private val spikeThresholdMps2: Double = 10.5,
    private val minHorizontalMps2: Double = 8.5,
    private val debounceMs: Long = 1200L,
    private val latchDurationMs: Long = 800L,
) {
    data class BumpEvent(
        val side: String, // "center", "left", "right"
        val peakMps2: Double,
        val timestampMs: Long,
    )

    private var baselineMps2: Double = 0.0
    private var sampleCount: Int = 0
    private var lastBumpMs: Long = Long.MIN_VALUE / 2
    private var latestGyroYawRadS: Double = 0.0
    private var latchedBump: BumpEvent? = null

    fun reset() {
        baselineMps2 = 0.0
        sampleCount = 0
        lastBumpMs = Long.MIN_VALUE / 2
        latestGyroYawRadS = 0.0
        latchedBump = null
    }

    /**
     * Updates latest yaw-axis angular velocity (rad/s; positive = CCW / left, negative = CW / right
     * in Android portrait phone coordinates around +Y).
     */
    fun onGyroYaw(yawRadS: Double) {
        latestGyroYawRadS = yawRadS
    }

    /**
     * Feeds a gravity-removed linear acceleration sample (m/s^2).
     * In upright portrait mounting, horizontal plane is (ax, az); we use full 3D magnitude
     * so tilted/landscape mountings also detect bumps cleanly.
     *
     * @return newly triggered [BumpEvent] if a physical collision just occurred, or null.
     */
    fun onLinearAccel(ax: Double, ay: Double, az: Double, nowMs: Long): BumpEvent? {
        // Focus on horizontal impact (ax, az) and strongly attenuate vertical floor-seam/mat jolts (ay)
        val horizMag = hypot(ax, az)
        val mag = hypot(horizMag, ay * 0.15)
        sampleCount++
        if (sampleCount <= 8) {
            baselineMps2 = if (sampleCount == 1) mag else baselineMps2 * 0.7 + mag * 0.3
            return null
        }

        val spike = mag - baselineMps2
        // Adapt baseline slowly on normal vibration; do not let a collision spike poison the baseline
        if (spike < spikeThresholdMps2 * 0.7) {
            baselineMps2 = baselineMps2 * 0.88 + mag * 0.12
        }

        if (spike >= spikeThresholdMps2 && horizMag >= minHorizontalMps2 && (nowMs - lastBumpMs) >= debounceMs) {
            lastBumpMs = nowMs
            val side = when {
                latestGyroYawRadS > 1.2 -> "right" // right corner hit -> kicked CCW (+yaw)
                latestGyroYawRadS < -1.2 -> "left" // left corner hit -> kicked CW (-yaw)
                else -> "center"
            }
            val ev = BumpEvent(side = side, peakMps2 = mag, timestampMs = nowMs)
            latchedBump = ev
            return ev
        }
        return null
    }

    fun peekActiveBump(nowMs: Long): BumpEvent? {
        val ev = latchedBump ?: return null
        return if (nowMs - ev.timestampMs <= latchDurationMs) ev else null
    }

    fun consumeBump(nowMs: Long): BumpEvent? {
        val ev = peekActiveBump(nowMs)
        latchedBump = null
        return ev
    }
}

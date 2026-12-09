package jp.espresso3389.methings.device

import kotlin.math.abs

/**
 * Self-body ("Ego-Mask") automatic detector for Depth SLAM.
 *
 * When the robot is actively rotating or translating, real-world walls/furniture change depth
 * across pixels while attached chassis parts, bumpers, and dangling wires stay at a constant
 * close depth in the exact same sensor pixels.
 *
 * Accumulates motion-gated depth constancy on a lightweight 32x24 grid and automatically
 * masks out persistent close-range motionless pixels from obstacle sensing.
 */
class EgoMaskTracker(
    val gridW: Int = 32,
    val gridH: Int = 24,
) {
    private val size = gridW * gridH
    private val prevDepthM = FloatArray(size) { Float.NaN }
    private val staticHits = IntArray(size)
    private val masked = BooleanArray(size)
    var motionFrames: Int = 0
        private set
    var maskedCount: Int = 0
        private set

    fun reset() {
        prevDepthM.fill(Float.NaN)
        staticHits.fill(0)
        masked.fill(false)
        motionFrames = 0
        maskedCount = 0
    }

    /**
     * Feeds one depth grid sample (`gridW * gridH` values in meters, NaN for invalid pixels)
     * captured ONLY when the robot has rotated (>= 4 deg) or translated (>= 4 cm) since the previous feed.
     */
    fun updateOnMotion(depthsM: FloatArray) {
        if (depthsM.size != size) return
        motionFrames++
        var count = 0
        for (i in 0 until size) {
            val cur = depthsM[i]
            val prev = prevDepthM[i]
            if (!cur.isNaN() && cur in 0.10f..5.0f) {
                if (!prev.isNaN()) {
                    val delta = abs(cur - prev)
                    if (cur <= 0.55f && delta <= 0.045f) {
                        staticHits[i] = (staticHits[i] + 1).coerceAtMost(12)
                    } else if (cur >= 0.70f || delta >= 0.09f) {
                        staticHits[i] = (staticHits[i] - 1).coerceAtLeast(0)
                    }
                }
                prevDepthM[i] = cur
            }
            val isNowMasked = motionFrames >= 5 && staticHits[i] >= 4
            masked[i] = isNowMasked
            if (isNowMasked) count++
        }
        maskedCount = count
    }

    fun isMasked(sx: Int, sy: Int, imgW: Int, imgH: Int): Boolean {
        if (maskedCount == 0 || imgW <= 0 || imgH <= 0) return false
        val gx = ((sx * gridW) / imgW).coerceIn(0, gridW - 1)
        val gy = ((sy * gridH) / imgH).coerceIn(0, gridH - 1)
        return masked[gy * gridW + gx]
    }
}

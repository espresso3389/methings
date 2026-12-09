package jp.espresso3389.methings.device

import kotlin.math.abs

/**
 * Self-body ("Ego-Mask") automatic detector for Depth SLAM.
 *
 * Learns ONLY during the initial rotation warm-up (`maxLearningFrames` frames where the robot
 * actively rotates >= 8 deg) and then FREEZES permanently so bumping into a real wall later
 * can NEVER mask out walls or obstacles!
 *
 * Only ultra-close attached parts (`<= 0.35m` with `<= 0.025m` variation across rotations)
 * are eligible to be masked, capped at 20% of the grid.
 */
class EgoMaskTracker(
    val gridW: Int = 32,
    val gridH: Int = 24,
    private val maxLearningFrames: Int = 12,
) {
    private val size = gridW * gridH
    private val maxMaskedCells = (size * 0.20).toInt().coerceAtLeast(1)
    private val prevDepthM = FloatArray(size) { Float.NaN }
    private val staticHits = IntArray(size)
    private val masked = BooleanArray(size)
    var motionFrames: Int = 0
        private set
    var maskedCount: Int = 0
        private set
    var frozen: Boolean = false
        private set

    fun reset() {
        prevDepthM.fill(Float.NaN)
        staticHits.fill(0)
        masked.fill(false)
        motionFrames = 0
        maskedCount = 0
        frozen = false
    }

    /**
     * Feeds one depth grid sample (`gridW * gridH` values in meters, NaN for invalid pixels)
     * captured ONLY when the robot has rotated >= 8 deg since the previous sample.
     * Automatically freezes after [maxLearningFrames] samples.
     */
    fun updateOnMotion(depthsM: FloatArray) {
        if (frozen || depthsM.size != size) return
        motionFrames++
        var count = 0
        for (i in 0 until size) {
            val cur = depthsM[i]
            val prev = prevDepthM[i]
            if (!cur.isNaN() && cur in 0.08f..5.0f) {
                if (!prev.isNaN()) {
                    val delta = abs(cur - prev)
                    if (cur <= 0.35f && delta <= 0.025f) {
                        staticHits[i] = (staticHits[i] + 1).coerceAtMost(10)
                    } else if (cur >= 0.45f || delta >= 0.06f) {
                        staticHits[i] = (staticHits[i] - 1).coerceAtLeast(0)
                    }
                }
                prevDepthM[i] = cur
            }
            val isNowMasked = motionFrames >= 5 && staticHits[i] >= 4 && count < maxMaskedCells
            masked[i] = isNowMasked
            if (isNowMasked) count++
        }
        maskedCount = count
        if (motionFrames >= maxLearningFrames) {
            frozen = true
        }
    }

    fun isMasked(sx: Int, sy: Int, imgW: Int, imgH: Int): Boolean {
        if (maskedCount == 0 || imgW <= 0 || imgH <= 0) return false
        val gx = ((sx * gridW) / imgW).coerceIn(0, gridW - 1)
        val gy = ((sy * gridH) / imgH).coerceIn(0, gridH - 1)
        return masked[gy * gridW + gx]
    }
}

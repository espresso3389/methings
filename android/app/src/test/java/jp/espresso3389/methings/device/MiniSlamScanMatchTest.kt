package jp.espresso3389.methings.device

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

class MiniSlamScanMatchTest {

    @Test
    fun relocalizeByScanMatchRecoversPoseFromCornerWalls() {
        val slam = MiniSlamEngine(cellSizeM = 0.12)
        slam.reset(0.0)

        // Build an L-shaped corner at x = 1.0m (east wall) and y = 1.2m (north wall)
        slam.updateTruePose(0.0, 0.0, 45.0)
        for (i in 0 until 4) {
            // North wall (y = 1.2m) and East wall (x = 1.0m) scanned repeatedly so obstacle votes >= 3
            for (deg in 0..90 step 5) {
                val rad = Math.toRadians(deg.toDouble())
                val sx = sin(rad)
                val sy = cos(rad)
                val dNorth = if (sy > 0.05) 1.2 / sy else 9.0
                val dEast = if (sx > 0.05) 1.0 / sx else 9.0
                val dist = minOf(dNorth, dEast)
                if (dist in 0.35..1.80) {
                    slam.markDepthRay(deg.toDouble(), dist, isObstacle = true)
                }
            }
        }

        // Simulate robot actually at (0.20, 0.10) facing yaw = 40 deg, generating live 11-beam fan
        val trueX = 0.20
        val trueY = 0.10
        val trueYaw = 40.0
        val beams = (-5..5).map { idx ->
            val rel = idx * 5.5
            val rad = Math.toRadians(trueYaw + rel)
            val sx = sin(rad)
            val sy = cos(rad)
            val dNorth = if (sy > 0.05) (1.2 - trueY) / sy else 9.0
            val dEast = if (sx > 0.05) (1.0 - trueX) / sx else 9.0
            rel to minOf(dNorth, dEast)
        }

        // Perturb hint by 0.25m and unknown yaw (0..360 search)
        val res = slam.relocalizeByScanMatch(
            beams = beams,
            hintX = 0.0,
            hintY = 0.0,
            searchRadiusM = 0.65,
            minScore = 0.60,
        )

        assertTrue("Expected scan match ok & applied, got $res", res.ok && res.applied && res.best != null)
        val best = res.best!!
        val posErr = hypot(best.x - trueX, best.y - trueY)
        val yawErr = abs(((best.yawDeg - trueYaw + 540.0) % 360.0) - 180.0)
        assertTrue("Position error too large: $posErr m (best=$best)", posErr <= 0.18)
        assertTrue("Yaw error too large: $yawErr deg (best=$best)", yawErr <= 12.0)
    }
}

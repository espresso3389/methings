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
        assertTrue("Expected positive margin without score saturation, got $res", res.margin >= 0.03)
    }

    @Test
    fun relocalizeByScanMatchDoesNotSaturateWithAllObstacleRays() {
        val slam = MiniSlamEngine(cellSizeM = 0.12)
        slam.reset(0.0)

        // Build an asymmetric room corner with dense obstacle walls + visited interior floor
        val scanPositions = listOf(0.0 to 0.0, -0.35 to -0.25, -0.50 to -0.35)
        for ((sx0, sy0) in scanPositions) {
            slam.updateTruePose(sx0, sy0, 300.0)
            for (rep in 0 until 4) {
                for (deg in 0 until 360 step 10) {
                    val rad = Math.toRadians(deg.toDouble())
                    val sx = sin(rad)
                    val sy = cos(rad)
                    // Asymmetric box: x in [-1.1, 0.9], y in [-0.9, 0.7]
                    val dxPos = if (sx > 0.05) (0.9 - sx0) / sx else 9.0
                    val dxNeg = if (sx < -0.05) (-1.1 - sx0) / sx else 9.0
                    val dyPos = if (sy > 0.05) (0.7 - sy0) / sy else 9.0
                    val dyNeg = if (sy < -0.05) (-0.9 - sy0) / sy else 9.0
                    val dist = minOf(dxPos, dxNeg, dyPos, dyNeg)
                    if (dist in 0.28..1.80) {
                        slam.markDepthRay(deg.toDouble(), dist, isObstacle = true)
                    }
                }
            }
        }

        // True pose (-0.49, -0.34, yaw=302.1) with all 11 beams hitting walls (free_rays = 0)
        val trueX = -0.49
        val trueY = -0.34
        val trueYaw = 302.1
        val beams = (-5..5).map { idx ->
            val rel = idx * 5.5
            val rad = Math.toRadians(trueYaw + rel)
            val sx = sin(rad)
            val sy = cos(rad)
            val dxPos = if (sx > 0.05) (0.9 - trueX) / sx else 9.0
            val dxNeg = if (sx < -0.05) (-1.1 - trueX) / sx else 9.0
            val dyPos = if (sy > 0.05) (0.7 - trueY) / sy else 9.0
            val dyNeg = if (sy < -0.05) (-0.9 - trueY) / sy else 9.0
            rel to minOf(dxPos, dxNeg, dyPos, dyNeg)
        }

        val res = slam.relocalizeByScanMatch(
            beams = beams,
            hintX = -0.45,
            hintY = -0.30,
            searchRadiusM = 0.65,
            minScore = 0.60,
            minMargin = 0.03,
        )

        assertTrue("Expected scan match ok & applied, got $res", res.ok && res.applied && res.best != null)
        val best = res.best!!
        val posErr = hypot(best.x - trueX, best.y - trueY)
        val yawErr = abs(((best.yawDeg - trueYaw + 540.0) % 360.0) - 180.0)
        assertTrue("Score must not saturate at 1.0 across candidates: $res", best.score < 0.995 && res.margin >= 0.03)
        assertTrue("Position error too large: $posErr m (best=$best, top=${res.topCandidates})", posErr <= 0.18)
        assertTrue("Yaw error too large: $yawErr deg (best=$best, top=${res.topCandidates})", yawErr <= 12.0)
    }

    @Test
    fun submapAlignsAndMergesWithRotatedTranslation() {
        val slam = MiniSlamEngine(cellSizeM = 0.12)
        slam.reset(0.0)

        // Helper: scan an asymmetric L-shaped corridor/room from any true world pose (wx, wy)
        // Room geometry: west wall x=-1.0, north wall y=1.1, east wall x=1.2, south wall y=-0.9,
        // plus an inner pillar/alcove corner at x=0.2..1.2, y=-0.9..-0.2 to break 180-deg symmetry.
        fun scanRoomAt(wx: Double, wy: Double, yawOffsetDeg: Double, engine: MiniSlamEngine, localX: Double, localY: Double) {
            engine.updateTruePose(localX, localY, 0.0)
            for (rep in 0 until 4) {
                for (deg in 0 until 360 step 8) {
                    val worldYaw = deg.toDouble()
                    val rad = Math.toRadians(worldYaw)
                    val sx = sin(rad)
                    val sy = cos(rad)
                    var bestD = 9.0
                    if (sx > 0.05) bestD = minOf(bestD, (1.2 - wx) / sx)
                    if (sx < -0.05) bestD = minOf(bestD, (-1.0 - wx) / sx)
                    if (sy > 0.05) bestD = minOf(bestD, (1.1 - wy) / sy)
                    if (sy < -0.05) bestD = minOf(bestD, (-0.9 - wy) / sy)
                    // Inner block: x in [0.25, 1.2], y in [-0.9, -0.15]
                    if (sx > 0.05 && wx < 0.25) {
                        val d = (0.25 - wx) / sx
                        val iy = wy + sy * d
                        if (d > 0.0 && iy in -0.9..-0.15) bestD = minOf(bestD, d)
                    }
                    if (sy < -0.05 && wy > -0.15) {
                        val d = (-0.15 - wy) / sy
                        val ix = wx + sx * d
                        if (d > 0.0 && ix in 0.25..1.2) bestD = minOf(bestD, d)
                    }
                    if (bestD in 0.24..1.80) {
                        val localDeg = ((worldYaw - yawOffsetDeg) % 360.0 + 360.0) % 360.0
                        engine.markDepthRay(localDeg, bestD, isObstacle = true)
                    }
                }
            }
        }

        // 1. Build main map from two world positions
        scanRoomAt(0.0, 0.0, 0.0, slam, 0.0, 0.0)
        scanRoomAt(-0.40, 0.35, 0.0, slam, -0.40, 0.35)
        slam.recordPhotoKeyframe(path = "/tmp/main_1.jpg", x = -0.40, y = 0.35, yawDeg = 10.0, tag = "main_pin")

        // 2. Start temporary submap at true world pose (trueDx = -0.25, trueDy = 0.20, trueDyaw = +70 deg)
        val trueDx = -0.25
        val trueDy = 0.20
        val trueDyaw = 70.0
        val startRes = slam.startSubmap(hintX = -0.40, hintY = 0.35)
        assertTrue("startSubmap must succeed: $startRes", startRes.optBoolean("submap_active"))
        assertTrue(slam.isSubmapActive())
        // Consecutive startSubmap without explicit hint must preserve original main-map hint (-0.40, 0.35)
        val startRes2 = slam.startSubmap()
        val hint2 = startRes2.getJSONObject("hint")
        assertTrue("Consecutive submap must preserve main hint, got $hint2", abs(hint2.getDouble("x") - (-0.40)) < 0.02 && abs(hint2.getDouble("y") - 0.35) < 0.02)

        // Robot walks in submap local frame from (0, 0) to (0.30, 0.40) and takes a photo pin
        val radT = Math.toRadians(trueDyaw)
        val cosT = cos(radT)
        val sinT = sin(radT)
        fun localToWorld(lx: Double, ly: Double) =
            (lx * cosT + ly * sinT + trueDx) to (-lx * sinT + ly * cosT + trueDy)

        val (w0x, w0y) = localToWorld(0.0, 0.0)
        val (w1x, w1y) = localToWorld(0.30, 0.40)
        scanRoomAt(w0x, w0y, trueDyaw, slam, 0.0, 0.0)
        scanRoomAt(w1x, w1y, trueDyaw, slam, 0.30, 0.40)
        slam.updateTruePose(0.30, 0.40, 15.0)
        slam.recordPhotoKeyframe(path = "/tmp/sub_1.jpg", x = 0.30, y = 0.40, yawDeg = 15.0, tag = "sub_pin")

        // 3. Merge submap back into main map via SE(2) alignment
        val mergeRes = slam.mergeSubmap(searchRadiusM = 1.5, minScore = 0.55, minMargin = 0.03, apply = true)
        assertTrue("Expected submap merge ok & applied, got $mergeRes", mergeRes.ok && mergeRes.applied && mergeRes.best != null)
        assertTrue("Expected matchedObstacles >= 8 and freeOverlapRatio >= 0.30, got $mergeRes", mergeRes.matchedObstacles >= 8 && mergeRes.freeOverlapRatio >= 0.30)
        assertTrue("Submap must exit active state after merge", !slam.isSubmapActive())

        val tr = mergeRes.best!!
        val transErr = hypot(tr.dx - trueDx, tr.dy - trueDy)
        val yawErr = abs(((tr.dyawDeg - trueDyaw + 540.0) % 360.0) - 180.0)
        assertTrue("Transform translation error too large: $transErr m (tr=$tr)", transErr <= 0.22)
        assertTrue("Transform yaw error too large: $yawErr deg (tr=$tr)", yawErr <= 12.0)

        // Verify both main_pin and transformed sub_pin exist in unified main map
        val kfs = slam.getPhotoKeyframes()
        assertTrue("Expected both main and submap photo pins after merge, got ${kfs.size}", kfs.size == 2)
        val subPin = kfs.first { it.tag == "sub_pin" }
        val pinErr = hypot(subPin.x - w1x, subPin.y - w1y)
        assertTrue("Merged photo pin position error too large: $pinErr m ($subPin vs $w1x,$w1y)", pinErr <= 0.25)

        // 4. Verify undoLastMerge rolls back cleanly to pre-merge main map (only main_pin)
        assertTrue("Undo backup must exist right after merge", slam.hasUndoMerge())
        val undoRes = slam.undoLastMerge()
        assertTrue("undoLastMerge must succeed: $undoRes", undoRes.optBoolean("ok") && undoRes.optBoolean("undone"))
        assertTrue("Photo keyframes must roll back to 1 (main_pin), got ${slam.getPhotoKeyframes().size}", slam.getPhotoKeyframes().size == 1)

        // 5. Verify discardSubmap restores main map cleanly
        slam.startSubmap()
        assertTrue(slam.isSubmapActive())
        val disc = slam.discardSubmap()
        assertTrue("discardSubmap must succeed: $disc", disc.optBoolean("ok") && !slam.isSubmapActive())
        assertTrue("Main map photo pins must remain intact after discard", slam.getPhotoKeyframes().size == 1)
    }
}

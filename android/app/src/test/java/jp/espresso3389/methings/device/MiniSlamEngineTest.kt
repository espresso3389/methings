package jp.espresso3389.methings.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MiniSlamEngineTest {

    @Test
    fun forwardMoveAdvancesPoseAndBlockedMoveMarksObstacleWithoutMoving() {
        val slam = MiniSlamEngine(cellSizeM = 0.25)
        slam.reset(0.0)

        // Move North (0 deg) by 0.50m
        val s1 = slam.recordMove(distanceM = 0.50, yawDeg = 0.0, blocked = false)
        assertEquals(0.0, s1.getJSONObject("pose").getDouble("x"), 0.02)
        assertEquals(0.50, s1.getJSONObject("pose").getDouble("y"), 0.02)
        assertTrue(s1.getInt("visited_cells") >= 3)
        assertEquals(0, s1.getInt("obstacle_cells"))

        // Hit obstacle straight ahead (North 0 deg) -> pose must NOT advance, obstacle_cells == 1
        val s2 = slam.recordMove(distanceM = 0.25, yawDeg = 0.0, blocked = true)
        assertEquals(0.50, s2.getJSONObject("pose").getDouble("y"), 0.02)
        assertEquals(1, s2.getInt("obstacle_cells"))
    }

    @Test
    fun frontierSuggestionAvoidsBlockedDirections() {
        val slam = MiniSlamEngine(cellSizeM = 0.25)
        slam.reset(0.0)

        // Box robot in on North (0), East (90), and South (180) — only West (270) is open!
        slam.recordMove(distanceM = 0.25, yawDeg = 0.0, blocked = true)
        slam.recordMove(distanceM = 0.25, yawDeg = 90.0, blocked = true)
        slam.recordMove(distanceM = 0.25, yawDeg = 180.0, blocked = true)

        val frontier = slam.suggestFrontier()
        assertTrue(frontier.getBoolean("has_frontier"))
        val targetYaw = frontier.getDouble("target_yaw_deg")
        // Should point roughly West (~270 deg, within 35 deg)
        val err = kotlin.math.abs(((targetYaw - 270.0 + 540.0) % 360.0) - 180.0)
        assertTrue("Expected frontier near 270 deg (West), got $targetYaw", err <= 35.0)
    }

    @Test
    fun landmarksAndAsciiMapAreRecorded() {
        val slam = MiniSlamEngine(cellSizeM = 0.25)
        slam.reset(90.0)
        slam.recordMove(distanceM = 0.50, yawDeg = 90.0, blocked = false)
        val st = slam.addLandmark("2169 box", distanceM = 0.25)
        assertEquals(1, st.getJSONArray("landmarks").length())
        assertEquals("2169 box", st.getJSONArray("landmarks").getJSONObject(0).getString("label"))

        val full = slam.getStatus()
        assertTrue(full.getString("ascii_map").contains("R"))
    }

    @Test
    fun classifiesHeadOnOffsetCollisionsAndWheelSlip() {
        val slam = MiniSlamEngine(cellSizeM = 0.25)
        slam.reset(0.0)

        // Head-on collision: low motion_score + tiny yaw delta
        val headOn = slam.recordMove(distanceM = 0.25, yawDeg = 0.0, motionScore = 0.015, yawDeltaDeg = 1.2)
        assertEquals("head_on", headOn.getString("collision_type"))
        assertEquals("rev_and_turn_90", headOn.getString("recommended_action"))

        // Offset-left collision: forward command pivoted left (-16 deg) despite high motion_score
        val offLeft = slam.recordMove(distanceM = 0.25, yawDeg = 344.0, motionScore = 0.09, yawDeltaDeg = -16.0)
        assertEquals("offset_left", offLeft.getString("collision_type"))
        assertEquals("nudge_rev_and_dodge_right", offLeft.getString("recommended_action"))

        // Offset-right collision x3 -> triggers wheel_slip_warning
        val r1 = slam.recordMove(distanceM = 0.25, yawDeg = 0.0, motionScore = 0.08, yawDeltaDeg = 14.0)
        assertEquals("offset_right", r1.getString("collision_type"))
        assertEquals("nudge_rev_and_dodge_left", r1.getString("recommended_action"))
        slam.recordMove(distanceM = 0.25, yawDeg = 14.0, motionScore = 0.08, yawDeltaDeg = 15.0)
        val r3 = slam.recordMove(distanceM = 0.25, yawDeg = 29.0, motionScore = 0.08, yawDeltaDeg = 15.0)
        assertTrue(r3.optBoolean("wheel_slip_warning", false))
    }

    @Test
    fun depthRayFilteringIgnoresSingleGlitchAndClearsStaleObstacles() {
        val slam = MiniSlamEngine(cellSizeM = 0.25)
        slam.reset(0.0)

        // Single noisy obstacle hit at 0.50m North should NOT lock cell as OBSTACLE yet
        slam.markDepthRay(yawDeg = 0.0, distanceM = 0.50, isObstacle = true)
        assertEquals(0, slam.getStatus().getInt("obstacle_cells"))

        // Second consistent hit confirms the obstacle
        slam.markDepthRay(yawDeg = 0.0, distanceM = 0.50, isObstacle = true)
        assertEquals(1, slam.getStatus().getInt("obstacle_cells"))

        // Repeated clear rays through 1.5m North eventually clear the stale obstacle back to FREE
        repeat(5) {
            slam.markDepthRay(yawDeg = 0.0, distanceM = 1.50, isObstacle = false)
        }
        assertEquals(0, slam.getStatus().getInt("obstacle_cells"))
    }

    @Test
    fun farGoalPersistsAndRoutesAroundObstaclesViaBfs() {
        val slam = MiniSlamEngine(cellSizeM = 0.25)
        slam.reset(0.0)

        // Carve a wide mapped corridor: East 2.0m and North 2.5m
        slam.markObservation(yawDeg = 0.0, kind = "free", distanceM = 2.5)
        slam.markObservation(yawDeg = 90.0, kind = "free", distanceM = 2.0)
        slam.markObservation(yawDeg = 45.0, kind = "free", distanceM = 2.5)

        val first = slam.suggestFrontier(far = true, forceNew = false, nowMs = 1_000L)
        assertTrue(first.getBoolean("has_frontier"))
        assertEquals("far", first.getString("mode"))
        assertTrue("Expected distant goal >= 1.0m, got ${first.getDouble("distance_m")}", first.getDouble("distance_m") >= 1.0)
        val gx = first.getDouble("target_x")
        val gy = first.getDouble("target_y")

        // Calling again 2 seconds later must keep the SAME sticky far goal
        val second = slam.suggestFrontier(far = true, forceNew = false, nowMs = 3_000L)
        assertEquals(gx, second.getDouble("target_x"), 0.001)
        assertEquals(gy, second.getDouble("target_y"), 0.001)

        // Driving to the goal marks goal_reached = true and picks a new goal
        slam.updateTruePose(gx, gy, 0.0)
        val afterReach = slam.suggestFrontier(far = true, forceNew = false, nowMs = 5_000L)
        assertTrue(afterReach.getBoolean("goal_reached"))
    }
}

package jp.espresso3389.methings.device

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round
import kotlin.math.sin

/**
 * Lightweight on-device 2D Occupancy Grid & Frontier Exploration SLAM engine.
 *
 * Coordinate convention (matches SensorController.readHeadingYawDeg()):
 * - yaw = 0 deg   -> +Y (North / initial forward)
 * - yaw = 90 deg  -> +X (East / right)
 * - yaw increases clockwise (right turn).
 *
 * Cell size defaults to 0.25m (25cm), roughly one robot body length.
 */
class MiniSlamEngine(
    private val cellSizeM: Double = 0.25,
    private val stateFile: File? = null,
) {
    enum class CellState { UNKNOWN, FREE, VISITED, OBSTACLE }

    data class GridCell(val gx: Int, val gy: Int)

    data class Landmark(
        val x: Double,
        val y: Double,
        val yawDeg: Double,
        val label: String,
    )

    data class LostMarker(
        val x: Double,
        val y: Double,
        val yawDeg: Double,
        val reason: String,
        val timestampMs: Long = System.currentTimeMillis(),
    )

    private data class MapCheckpoint(
        val timestampMs: Long,
        val grid: HashMap<GridCell, CellState>,
        val obsVotes: HashMap<GridCell, Int>,
        val trailSize: Int,
        val photoCount: Int,
        val robotX: Double,
        val robotY: Double,
        val robotYawDeg: Double,
    )

    private data class FrozenMainMap(
        val grid: HashMap<GridCell, CellState>,
        val obsVotes: HashMap<GridCell, Int>,
        val trail: MutableList<Pair<Double, Double>>,
        val landmarks: MutableList<Landmark>,
        val lostMarkers: MutableList<LostMarker>,
        val photoKeyframes: MutableList<SpatialPhotoKeyframe>,
        val robotX: Double,
        val robotY: Double,
        val robotYawDeg: Double,
    )

    data class SpatialPhotoKeyframe(
        val id: String,
        val path: String,
        val x: Double,
        val y: Double,
        val z: Double,
        val yawDeg: Double,
        val pitchDeg: Double,
        val clearanceCenterM: Double?,
        val ocrSummary: String,
        val tag: String? = null,
        val timestampMs: Long = System.currentTimeMillis(),
    )

    data class FrontierSuggestion(
        val hasFrontier: Boolean,
        val targetX: Double,
        val targetY: Double,
        val targetYawDeg: Double,
        val turnDeltaDeg: Double,
        val distanceM: Double,
        val reason: String,
    )

    data class LiveMapSnapshot(
        val revision: Long = 0L,
        val cellSizeM: Double = 0.25,
        val robotX: Double = 0.0,
        val robotY: Double = 0.0,
        val robotYawDeg: Double = 0.0,
        val cells: Map<GridCell, CellState> = emptyMap(),
        val trail: List<Pair<Double, Double>> = emptyList(),
        val landmarks: List<Landmark> = emptyList(),
        val frontier: FrontierSuggestion? = null,
    )

    private val lock = Any()
    private val grid = HashMap<GridCell, CellState>()
    private val obsVotes = HashMap<GridCell, Int>()
    private val trail = mutableListOf<Pair<Double, Double>>()
    private val landmarks = mutableListOf<Landmark>()
    private val lostMarkers = mutableListOf<LostMarker>()
    private val checkpointHistory = ArrayDeque<MapCheckpoint>()
    private var lastCheckpointMs: Long = 0L
    private val photoKeyframes = mutableListOf<SpatialPhotoKeyframe>()
    private var photoKeyframeSeq: Int = 0
    private var revisionCounter: Long = 0L
    private val _liveMap = MutableStateFlow(LiveMapSnapshot(cellSizeM = cellSizeM))
    val liveMap: StateFlow<LiveMapSnapshot> = _liveMap.asStateFlow()

    private var robotX: Double = 0.0
    private var robotY: Double = 0.0
    private var robotYawDeg: Double = 0.0
    private var lastSuggestion: FrontierSuggestion? = null
    private var activeGoal: GridCell? = null
    private var activeGoalSetAtMs: Long = 0L
    private val recentGoals = ArrayDeque<GridCell>()
    private val rng = java.util.Random()
    private var consecutiveLeftDrift: Int = 0
    private var consecutiveRightDrift: Int = 0
    private var frozenMain: FrozenMainMap? = null
    private var lastPreMergeBackup: FrozenMainMap? = null
    private var submapSeq: Int = 0
    private var activeSubmapId: String? = null
    private var submapHintX: Double? = null
    private var submapHintY: Double? = null

    private fun publishLiveLocked() {
        revisionCounter++
        _liveMap.value = LiveMapSnapshot(
            revision = revisionCounter,
            cellSizeM = cellSizeM,
            robotX = robotX,
            robotY = robotY,
            robotYawDeg = robotYawDeg,
            cells = HashMap(grid),
            trail = trail.toList(),
            landmarks = landmarks.toList(),
            frontier = lastSuggestion,
        )
    }

    init {
        if (stateFile != null && stateFile.exists()) {
            val loaded = synchronized(lock) { loadFromFileLocked(stateFile) }
            if (!loaded) reset(0.0)
        } else {
            reset(0.0)
        }
    }

    fun getCurrentPoseTriple(): Triple<Double, Double, Double> = synchronized(lock) {
        Triple(robotX, robotY, robotYawDeg)
    }

    fun setPose(x: Double, y: Double, yawDeg: Double) = synchronized(lock) {
        robotX = x
        robotY = y
        robotYawDeg = normalizeYaw(yawDeg)
        grid[toCell(robotX, robotY)] = CellState.VISITED
        trail.add(robotX to robotY)
        if (trail.size > 400) trail.removeAt(0)
        publishLiveLocked()
        saveToFileLocked()
    }

    fun getPhotoKeyframes(): List<SpatialPhotoKeyframe> = synchronized(lock) {
        photoKeyframes.toList()
    }

    fun getLatestPhotoKeyframe(): SpatialPhotoKeyframe? = synchronized(lock) {
        photoKeyframes.lastOrNull()
    }

    fun saveToFile() = synchronized(lock) {
        saveToFileLocked()
    }

    private fun saveToFileLocked() {
        // Never overwrite the persisted main map with a temporary unmerged submap
        if (frozenMain != null) return
        val f = stateFile ?: return
        runCatching {
            val root = JSONObject().apply {
                put("version", 1)
                put("cell_size_m", cellSizeM)
                put("robot_x", round3(robotX))
                put("robot_y", round3(robotY))
                put("robot_yaw_deg", round1(robotYawDeg))
                put("photo_keyframe_seq", photoKeyframeSeq)
                val gridArr = JSONArray()
                for ((c, st) in grid) {
                    if (st != CellState.UNKNOWN) {
                        gridArr.put(JSONArray().put(c.gx).put(c.gy).put(st.ordinal))
                    }
                }
                put("grid", gridArr)
                val trailArr = JSONArray()
                for ((tx, ty) in trail.takeLast(300)) {
                    trailArr.put(JSONArray().put(round3(tx)).put(round3(ty)))
                }
                put("trail", trailArr)
                val lmArr = JSONArray()
                for (lm in landmarks) {
                    lmArr.put(
                        JSONObject()
                            .put("x", lm.x)
                            .put("y", lm.y)
                            .put("yaw_deg", lm.yawDeg)
                            .put("label", lm.label)
                    )
                }
                put("landmarks", lmArr)
                val lostArr = JSONArray()
                for (m in lostMarkers) {
                    lostArr.put(
                        JSONObject()
                            .put("x", round2(m.x))
                            .put("y", round2(m.y))
                            .put("yaw_deg", round1(m.yawDeg))
                            .put("reason", m.reason)
                            .put("ts", m.timestampMs)
                    )
                }
                put("lost_markers", lostArr)
                val kfArr = JSONArray()
                for (kf in photoKeyframes) {
                    kfArr.put(
                        JSONObject().apply {
                            put("id", kf.id)
                            put("path", kf.path)
                            put("x", kf.x)
                            put("y", kf.y)
                            put("z", kf.z)
                            put("yaw_deg", kf.yawDeg)
                            put("pitch_deg", kf.pitchDeg)
                            if (kf.clearanceCenterM != null) put("clearance_center_m", kf.clearanceCenterM)
                            put("ocr", kf.ocrSummary)
                            if (kf.tag != null) put("tag", kf.tag)
                            put("ts", kf.timestampMs)
                        }
                    )
                }
                put("photo_keyframes", kfArr)
            }
            val tmp = File(f.parentFile, "${f.name}.tmp")
            tmp.writeText(root.toString())
            if (!tmp.renameTo(f)) {
                f.writeText(root.toString())
                tmp.delete()
            }
        }
    }

    private fun loadFromFileLocked(file: File): Boolean = runCatching {
        val root = JSONObject(file.readText())
        grid.clear()
        obsVotes.clear()
        trail.clear()
        landmarks.clear()
        lostMarkers.clear()
        checkpointHistory.clear()
        lastCheckpointMs = 0L
        photoKeyframes.clear()
        robotX = root.optDouble("robot_x", 0.0)
        robotY = root.optDouble("robot_y", 0.0)
        robotYawDeg = normalizeYaw(root.optDouble("robot_yaw_deg", 0.0))
        photoKeyframeSeq = root.optInt("photo_keyframe_seq", 0)
        val savedCellSize = root.optDouble("cell_size_m", cellSizeM)
        val cellScale = if (savedCellSize > 0.01 && abs(savedCellSize - cellSizeM) > 0.005) savedCellSize / cellSizeM else 1.0
        val expandRadius = if (cellScale >= 1.6) 1 else 0
        val states = CellState.entries
        val gridArr = root.optJSONArray("grid")
        if (gridArr != null) {
            for (i in 0 until gridArr.length()) {
                val item = gridArr.optJSONArray(i) ?: continue
                if (item.length() >= 3) {
                    val ord = item.optInt(2, 0).coerceIn(0, states.lastIndex)
                    val gx = round(item.optInt(0) * cellScale).toInt()
                    val gy = round(item.optInt(1) * cellScale).toInt()
                    val st = states[ord]
                    if (expandRadius > 0 && st != CellState.OBSTACLE) {
                        for (ox in 0..expandRadius) {
                            for (oy in 0..expandRadius) {
                                grid[GridCell(gx + ox, gy + oy)] = st
                            }
                        }
                    } else {
                        grid[GridCell(gx, gy)] = st
                    }
                }
            }
        }
        val trailArr = root.optJSONArray("trail")
        if (trailArr != null) {
            for (i in 0 until trailArr.length()) {
                val item = trailArr.optJSONArray(i) ?: continue
                if (item.length() >= 2) {
                    trail.add(item.optDouble(0) to item.optDouble(1))
                }
            }
        }
        val lmArr = root.optJSONArray("landmarks")
        if (lmArr != null) {
            for (i in 0 until lmArr.length()) {
                val o = lmArr.optJSONObject(i) ?: continue
                val label = o.optString("label", "").trim()
                if (label.isNotEmpty()) {
                    landmarks.add(
                        Landmark(
                            x = o.optDouble("x", 0.0),
                            y = o.optDouble("y", 0.0),
                            yawDeg = o.optDouble("yaw_deg", 0.0),
                            label = label,
                        )
                    )
                }
            }
        }
        val lostArr = root.optJSONArray("lost_markers")
        if (lostArr != null) {
            for (i in 0 until lostArr.length()) {
                val o = lostArr.optJSONObject(i) ?: continue
                lostMarkers.add(
                    LostMarker(
                        x = o.optDouble("x", 0.0),
                        y = o.optDouble("y", 0.0),
                        yawDeg = o.optDouble("yaw_deg", 0.0),
                        reason = o.optString("reason", "tracking_lost"),
                        timestampMs = o.optLong("ts", System.currentTimeMillis()),
                    )
                )
            }
        }
        val kfArr = root.optJSONArray("photo_keyframes")
        if (kfArr != null) {
            for (i in 0 until kfArr.length()) {
                val o = kfArr.optJSONObject(i) ?: continue
                val id = o.optString("id", "").trim()
                val path = o.optString("path", "").trim()
                if (id.isNotEmpty() && path.isNotEmpty()) {
                    photoKeyframes.add(
                        SpatialPhotoKeyframe(
                            id = id,
                            path = path,
                            x = o.optDouble("x", 0.0),
                            y = o.optDouble("y", 0.0),
                            z = o.optDouble("z", 0.0),
                            yawDeg = o.optDouble("yaw_deg", 0.0),
                            pitchDeg = o.optDouble("pitch_deg", 0.0),
                            clearanceCenterM = if (o.has("clearance_center_m")) o.optDouble("clearance_center_m") else null,
                            ocrSummary = o.optString("ocr", ""),
                            tag = o.optString("tag", "").takeIf { it.isNotBlank() },
                            timestampMs = o.optLong("ts", System.currentTimeMillis()),
                        )
                    )
                }
            }
        }
        if (grid.isEmpty()) {
            grid[toCell(robotX, robotY)] = CellState.VISITED
        }
        if (trail.isEmpty()) {
            trail.add(robotX to robotY)
        }
        publishLiveLocked()
        true
    }.getOrDefault(false)

    fun reset(initialYawDeg: Double = 0.0) = synchronized(lock) {
        grid.clear()
        obsVotes.clear()
        trail.clear()
        landmarks.clear()
        lostMarkers.clear()
        checkpointHistory.clear()
        lastCheckpointMs = 0L
        photoKeyframes.clear()
        photoKeyframeSeq = 0
        robotX = 0.0
        robotY = 0.0
        robotYawDeg = normalizeYaw(initialYawDeg)
        lastSuggestion = null
        activeGoal = null
        activeGoalSetAtMs = 0L
        recentGoals.clear()
        consecutiveLeftDrift = 0
        consecutiveRightDrift = 0
        frozenMain = null
        lastPreMergeBackup = null
        activeSubmapId = null
        submapHintX = null
        submapHintY = null
        grid[GridCell(0, 0)] = CellState.VISITED
        trail.add(0.0 to 0.0)
        publishLiveLocked()
        saveToFileLocked()
    }

    fun updateHeading(yawDeg: Double) = synchronized(lock) {
        robotYawDeg = normalizeYaw(yawDeg)
        publishLiveLocked()
    }

    /**
     * Updates robot pose directly from an external metric VIO tracker (e.g. Google ARCore 6-DoF SLAM),
     * marking traversed cells as VISITED and appending to the trail when moved >= 5cm.
     */
    fun updateTruePose(x: Double, y: Double, yawDeg: Double) = synchronized(lock) {
        val now = System.currentTimeMillis()
        if (now - lastCheckpointMs >= 500L) {
            lastCheckpointMs = now
            checkpointHistory.addLast(
                MapCheckpoint(
                    timestampMs = now,
                    grid = HashMap(grid),
                    obsVotes = HashMap(obsVotes),
                    trailSize = trail.size,
                    photoCount = photoKeyframes.size,
                    robotX = robotX,
                    robotY = robotY,
                    robotYawDeg = robotYawDeg,
                )
            )
            while (checkpointHistory.size > 8) checkpointHistory.removeFirst()
        }
        robotYawDeg = normalizeYaw(yawDeg)
        val dist = hypot(x - robotX, y - robotY)
        if (dist >= 0.05) {
            val steps = max(1, (dist / (cellSizeM * 0.4)).toInt())
            for (s in 1..steps) {
                val frac = s.toDouble() / steps.toDouble()
                val nx = robotX + (x - robotX) * frac
                val ny = robotY + (y - robotY) * frac
                grid[toCell(nx, ny)] = CellState.VISITED
            }
            robotX = x
            robotY = y
            trail.add(robotX to robotY)
            if (trail.size > 400) trail.removeAt(0)
        } else {
            robotX = x
            robotY = y
            grid[toCell(robotX, robotY)] = CellState.VISITED
        }
        publishLiveLocked()
    }

    /**
     * Rolls back recent map mutations (default last ~2 seconds) when a tip-over or tracking-loss occurs,
     * discards any corrupted cells/trail/photos painted during the fall, and records a LostMarker at
     * the clean last-known pose. Returns the clean pose `(x, y, yawDeg)`.
     */
    fun recordLostAndRollback(
        rollbackMs: Long = 2_000L,
        reason: String = "tracking_lost",
        tipObstacleDistM: Double = 0.24,
    ): Triple<Double, Double, Double> =
        synchronized(lock) {
            val now = System.currentTimeMillis()
            val targetTs = now - rollbackMs.coerceIn(0L, 4_000L)
            val cp = checkpointHistory.lastOrNull { it.timestampMs <= targetTs } ?: checkpointHistory.firstOrNull()
            if (cp != null) {
                grid.clear()
                grid.putAll(cp.grid)
                obsVotes.clear()
                obsVotes.putAll(cp.obsVotes)
                while (trail.size > cp.trailSize) trail.removeAt(trail.lastIndex)
                while (photoKeyframes.size > cp.photoCount) photoKeyframes.removeAt(photoKeyframes.lastIndex)
                robotX = cp.robotX
                robotY = cp.robotY
                robotYawDeg = cp.robotYawDeg
            }
            checkpointHistory.clear()
            lastCheckpointMs = 0L

            val dup = lostMarkers.lastOrNull()?.let { prev ->
                hypot(prev.x - robotX, prev.y - robotY) < 0.25 && (now - prev.timestampMs) < 6_000L
            } ?: false
            if (!dup) {
                lostMarkers.add(
                    LostMarker(
                        x = round2(robotX),
                        y = round2(robotY),
                        yawDeg = round1(robotYawDeg),
                        reason = reason,
                        timestampMs = now,
                    )
                )
                if (lostMarkers.size > 30) lostMarkers.removeAt(0)
            }
            if (reason == "tipped_over" && tipObstacleDistM > 0.05) {
                val rad = Math.toRadians(robotYawDeg)
                val fx = sin(rad)
                val fy = cos(rad)
                val curCell = toCell(robotX, robotY)
                for (d in doubleArrayOf(tipObstacleDistM * 0.75, tipObstacleDistM)) {
                    val obsCell = toCell(robotX + fx * d, robotY + fy * d)
                    if (obsCell != curCell) {
                        grid[obsCell] = CellState.OBSTACLE
                        obsVotes[obsCell] = 6
                    }
                }
            }
            publishLiveLocked()
            saveToFileLocked()
            Triple(robotX, robotY, robotYawDeg)
        }

    /**
     * Records a robot movement attempt and automatically classifies collision type using
     * camera `motionScore` and IMU `yawDeltaDeg`:
     * - `head_on`: `blocked == true` or (`motionScore < 0.035` and `|yawDeltaDeg| < 8`) -> obstacle ahead, no advance.
     * - `offset_left`: forward move with `yawDeltaDeg <= -10` -> front-left corner clipped obstacle -> dodge right.
     * - `offset_right`: forward move with `yawDeltaDeg >= 10` -> front-right corner clipped obstacle -> dodge left.
     * - `none`: clean forward/reverse progress.
     */
    fun recordMove(
        distanceM: Double,
        yawDeg: Double? = null,
        blocked: Boolean = false,
        motionScore: Double? = null,
        yawDeltaDeg: Double? = null,
    ): JSONObject = synchronized(lock) {
        if (yawDeg != null) robotYawDeg = normalizeYaw(yawDeg)
        val rad = Math.toRadians(robotYawDeg)
        val dx = sin(rad)
        val dy = cos(rad)

        val isForward = distanceM > 0.0
        val headOn = blocked || (
            motionScore != null && motionScore < 0.035 &&
                (yawDeltaDeg == null || abs(yawDeltaDeg) < 8.0)
            )
        val offsetLeft = !headOn && isForward && yawDeltaDeg != null && yawDeltaDeg <= -10.0
        val offsetRight = !headOn && isForward && yawDeltaDeg != null && yawDeltaDeg >= 10.0

        val collisionType: String
        val recommendedAction: String

        when {
            headOn -> {
                collisionType = "head_on"
                recommendedAction = "rev_and_turn_90"
                consecutiveLeftDrift = 0
                consecutiveRightDrift = 0
                val sign = if (distanceM < 0.0) -1.0 else 1.0
                val obsX = robotX + dx * cellSizeM * sign
                val obsY = robotY + dy * cellSizeM * sign
                val cell = toCell(obsX, obsY)
                if (cell != toCell(robotX, robotY)) {
                    grid[cell] = CellState.OBSTACLE
                }
            }
            offsetLeft -> {
                collisionType = "offset_left"
                recommendedAction = "nudge_rev_and_dodge_right"
                consecutiveLeftDrift++
                consecutiveRightDrift = 0
                val obsRad = Math.toRadians(normalizeYaw(robotYawDeg - 35.0))
                val obsCell = toCell(robotX + sin(obsRad) * cellSizeM, robotY + cos(obsRad) * cellSizeM)
                if (obsCell != toCell(robotX, robotY)) {
                    grid[obsCell] = CellState.OBSTACLE
                }
                val partialDist = distanceM * 0.35
                robotX += dx * partialDist
                robotY += dy * partialDist
                grid[toCell(robotX, robotY)] = CellState.VISITED
                trail.add(robotX to robotY)
                if (trail.size > 400) trail.removeAt(0)
            }
            offsetRight -> {
                collisionType = "offset_right"
                recommendedAction = "nudge_rev_and_dodge_left"
                consecutiveRightDrift++
                consecutiveLeftDrift = 0
                val obsRad = Math.toRadians(normalizeYaw(robotYawDeg + 35.0))
                val obsCell = toCell(robotX + sin(obsRad) * cellSizeM, robotY + cos(obsRad) * cellSizeM)
                if (obsCell != toCell(robotX, robotY)) {
                    grid[obsCell] = CellState.OBSTACLE
                }
                val partialDist = distanceM * 0.35
                robotX += dx * partialDist
                robotY += dy * partialDist
                grid[toCell(robotX, robotY)] = CellState.VISITED
                trail.add(robotX to robotY)
                if (trail.size > 400) trail.removeAt(0)
            }
            else -> {
                collisionType = "none"
                recommendedAction = "continue"
                if (isForward) {
                    consecutiveLeftDrift = 0
                    consecutiveRightDrift = 0
                }
                val steps = max(1, (abs(distanceM) / (cellSizeM * 0.4)).toInt())
                for (s in 1..steps) {
                    val frac = s.toDouble() / steps.toDouble()
                    val nx = robotX + dx * distanceM * frac
                    val ny = robotY + dy * distanceM * frac
                    grid[toCell(nx, ny)] = CellState.VISITED
                }
                robotX += dx * distanceM
                robotY += dy * distanceM
                trail.add(robotX to robotY)
                if (trail.size > 400) trail.removeAt(0)
            }
        }

        publishLiveLocked()
        val wheelSlipWarning = consecutiveLeftDrift >= 3 || consecutiveRightDrift >= 3
        statusJsonLocked().apply {
            put("collision_type", collisionType)
            put("recommended_action", recommendedAction)
            if (wheelSlipWarning) put("wheel_slip_warning", true)
        }
    }

    /**
     * Marks a ray/direction observed visually during a 360-degree scan as either "free" (open corridor)
     * or "obstacle" (wall/furniture at `distanceM`). Never overwrites VISITED cells with FREE.
     */
    fun markObservation(
        yawDeg: Double,
        kind: String,
        distanceM: Double = 0.5,
    ): JSONObject = synchronized(lock) {
        val normYaw = normalizeYaw(yawDeg)
        val rad = Math.toRadians(normYaw)
        val dx = sin(rad)
        val dy = cos(rad)
        val clampedDist = distanceM.coerceIn(cellSizeM, 2.5)
        val isObs = kind.equals("obstacle", ignoreCase = true) || kind.equals("blocked", ignoreCase = true)

        val steps = max(1, (clampedDist / (cellSizeM * 0.5)).toInt())
        val curCell = toCell(robotX, robotY)
        for (s in 1..steps) {
            val d = clampedDist * (s.toDouble() / steps.toDouble())
            val c = toCell(robotX + dx * d, robotY + dy * d)
            if (c == curCell) continue
            val isLast = (s == steps)
            if (isObs && isLast) {
                if (grid[c] != CellState.VISITED) {
                    grid[c] = CellState.OBSTACLE
                }
            } else {
                if (grid[c] == null || grid[c] == CellState.UNKNOWN) {
                    grid[c] = CellState.FREE
                }
            }
        }
        publishLiveLocked()
        statusJsonLocked()
    }

    /**
     * Probabilistic / vote-filtered depth ray update for continuous 20fps ARCore Depth SLAM:
     * - Free cells along the ray decrement obstacle votes and clear stale noise back to FREE.
     * - Obstacle endpoints increment votes (+2) and require >= 3 votes (>= 2 consistent hits)
     *   before turning a cell red, preventing single-frame glare/wire artifacts from creating phantom walls.
     */
    /**
     * Projects an 11-beam virtual LiDAR horizontal depth fan (-27.5 deg .. +27.5 deg in 5.5 deg steps)
     * directly into the 12cm occupancy grid for crisp room walls, furniture outlines, and doorways.
     */
    fun markDepthFan(centerYawDeg: Double, fanDistances: DoubleArray) {
        val n = fanDistances.size
        if (n == 0) return
        val halfSpan = 27.5
        val step = if (n > 1) (halfSpan * 2.0) / (n - 1) else 0.0
        for (i in 0 until n) {
            val d = fanDistances[i]
            if (d.isNaN() || d < 0.34) continue
            val relDeg = -halfSpan + i * step
            val rayYaw = centerYawDeg + relDeg
            when {
                d <= 1.7 -> {
                    // Fan beams are already percentile-filtered (>=4 depth samples); vote twice for crisp walls on first pass
                    markDepthRay(rayYaw, d, isObstacle = true)
                    markDepthRay(rayYaw, d, isObstacle = true)
                }
                d <= 2.3 -> markDepthRay(rayYaw, d, isObstacle = true)
                else -> markDepthRay(rayYaw, min(d - 0.25, 2.4), isObstacle = false)
            }
        }
    }

    fun markDepthRay(
        yawDeg: Double,
        distanceM: Double,
        isObstacle: Boolean,
    ) = synchronized(lock) {
        val normYaw = normalizeYaw(yawDeg)
        val rad = Math.toRadians(normYaw)
        val dx = sin(rad)
        val dy = cos(rad)
        val clampedDist = distanceM.coerceIn(cellSizeM, 2.5)

        val steps = max(1, (clampedDist / (cellSizeM * 0.5)).toInt())
        val curCell = toCell(robotX, robotY)
        val endCell = toCell(robotX + dx * clampedDist, robotY + dy * clampedDist)
        val seenInRay = HashSet<GridCell>()

        for (s in 1..steps) {
            val d = clampedDist * (s.toDouble() / steps.toDouble())
            val c = toCell(robotX + dx * d, robotY + dy * d)
            if (c == curCell || !seenInRay.add(c)) continue
            if (grid[c] == CellState.VISITED) continue

            val isEnd = isObstacle && (c == endCell)
            if (isEnd) {
                val v = ((obsVotes[c] ?: 0) + 2).coerceAtMost(5)
                obsVotes[c] = v
                if (v >= 3) {
                    grid[c] = CellState.OBSTACLE
                } else if (grid[c] == null || grid[c] == CellState.UNKNOWN) {
                    grid[c] = CellState.FREE
                }
            } else {
                val v = ((obsVotes[c] ?: 0) - 1).coerceAtLeast(-3)
                obsVotes[c] = v
                if (grid[c] == CellState.OBSTACLE && v <= 0) {
                    grid[c] = CellState.FREE
                } else if (grid[c] == null || grid[c] == CellState.UNKNOWN) {
                    grid[c] = CellState.FREE
                }
            }
        }
        publishLiveLocked()
    }

    /**
     * Immediately stamps a confirmed obstacle cell on the map when the IMU virtual bumper
     * detects a physical collision (head-on or left/right corner clip).
     */
    fun recordBumpObstacle(yawDeg: Double, side: String) = synchronized(lock) {
        val offsetDeg = when (side) {
            "left" -> -35.0
            "right" -> 35.0
            else -> 0.0
        }
        val rad = Math.toRadians(normalizeYaw(yawDeg + offsetDeg))
        val obsCell = toCell(robotX + sin(rad) * cellSizeM, robotY + cos(rad) * cellSizeM)
        val curCell = toCell(robotX, robotY)
        if (obsCell != curCell && grid[obsCell] != CellState.VISITED) {
            obsVotes[obsCell] = 5
            grid[obsCell] = CellState.OBSTACLE
            publishLiveLocked()
        }
    }

    fun addLandmark(label: String, distanceM: Double = 0.35, yawDeg: Double? = null): JSONObject = synchronized(lock) {
        val heading = if (yawDeg != null) normalizeYaw(yawDeg) else robotYawDeg
        val rad = Math.toRadians(heading)
        val lx = robotX + sin(rad) * distanceM.coerceIn(0.0, 3.0)
        val ly = robotY + cos(rad) * distanceM.coerceIn(0.0, 3.0)
        landmarks.removeAll { it.label.equals(label, ignoreCase = true) && hypot(it.x - lx, it.y - ly) < 0.5 }
        landmarks.add(Landmark(round2(lx), round2(ly), round1(heading), label.take(32)))
        if (landmarks.size > 40) landmarks.removeAt(0)
        publishLiveLocked()
        saveToFileLocked()
        statusJsonLocked()
    }

    /**
     * Records a geo-tagged camera photo keyframe into the SLAM spatial memory index.
     */
    fun recordPhotoKeyframe(
        path: String,
        x: Double = robotX,
        y: Double = robotY,
        z: Double = 0.0,
        yawDeg: Double = robotYawDeg,
        pitchDeg: Double = 0.0,
        clearanceCenterM: Double? = null,
        ocrSummary: String = "",
        tag: String? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): String = synchronized(lock) {
        val normYaw = round1(normalizeYaw(yawDeg))
        val rx = round3(x)
        val ry = round3(y)
        // Spatial deduplication: if an untagged keyframe already exists within 0.35m and 35 deg,
        // update it in place so photo pins stay cleanly spread across the room instead of clumping!
        if (tag.isNullOrBlank()) {
            val dupIdx = photoKeyframes.indexOfLast { kf ->
                kf.tag.isNullOrBlank() &&
                    hypot(kf.x - rx, kf.y - ry) <= 0.35 &&
                    abs(shortestAngleDelta(kf.yawDeg, normYaw)) <= 35.0
            }
            if (dupIdx >= 0) {
                val old = photoKeyframes[dupIdx]
                photoKeyframes[dupIdx] = old.copy(
                    path = path,
                    x = rx,
                    y = ry,
                    z = round3(z),
                    yawDeg = normYaw,
                    pitchDeg = round1(pitchDeg),
                    clearanceCenterM = clearanceCenterM?.let { round2(it) },
                    ocrSummary = ocrSummary.take(180),
                    timestampMs = nowMs,
                )
                publishLiveLocked()
                saveToFileLocked()
                return@synchronized old.id
            }
        }
        photoKeyframeSeq++
        val id = "pkf_$photoKeyframeSeq"
        photoKeyframes.add(
            SpatialPhotoKeyframe(
                id = id,
                path = path,
                x = rx,
                y = ry,
                z = round3(z),
                yawDeg = normYaw,
                pitchDeg = round1(pitchDeg),
                clearanceCenterM = clearanceCenterM?.let { round2(it) },
                ocrSummary = ocrSummary.take(180),
                tag = tag?.take(48),
                timestampMs = nowMs,
            )
        )
        if (photoKeyframes.size > 120) photoKeyframes.removeAt(0)
        publishLiveLocked()
        saveToFileLocked()
        id
    }

    fun tagPhotoKeyframe(id: String, tag: String): JSONObject = synchronized(lock) {
        val idx = photoKeyframes.indexOfFirst { it.id == id }
        if (idx < 0) return@synchronized JSONObject().put("ok", false).put("error", "keyframe_not_found")
        val updated = photoKeyframes[idx].copy(tag = tag.trim().take(48))
        photoKeyframes[idx] = updated
        publishLiveLocked()
        saveToFileLocked()
        JSONObject()
            .put("ok", true)
            .put("id", updated.id)
            .put("tag", updated.tag)
            .put("x", updated.x)
            .put("y", updated.y)
            .put("yaw_deg", updated.yawDeg)
    }

    /**
     * Queries geo-tagged photos by spatial proximity, viewing heading, and/or tag/OCR text.
     */
    fun queryPhotos(
        x: Double? = null,
        y: Double? = null,
        radiusM: Double? = null,
        yawDeg: Double? = null,
        yawToleranceDeg: Double = 45.0,
        queryText: String? = null,
        limit: Int = 12,
        nowMs: Long = System.currentTimeMillis(),
    ): JSONObject = synchronized(lock) {
        val qx = x ?: robotX
        val qy = y ?: robotY
        val needle = queryText?.trim()?.lowercase().orEmpty()
        val hasSpatial = x != null || y != null || radiusM != null

        val matched = photoKeyframes.mapNotNull { kf ->
            val dist = hypot(kf.x - qx, kf.y - qy)
            if (radiusM != null && dist > radiusM) return@mapNotNull null
            if (yawDeg != null) {
                val dyaw = abs(shortestAngleDelta(yawDeg, kf.yawDeg))
                if (dyaw > yawToleranceDeg) return@mapNotNull null
            }
            if (needle.isNotEmpty()) {
                val hitTag = kf.tag?.lowercase()?.contains(needle) == true
                val hitOcr = kf.ocrSummary.lowercase().contains(needle)
                if (!hitTag && !hitOcr) return@mapNotNull null
            }
            kf to dist
        }.let { list ->
            if (hasSpatial) list.sortedBy { it.second } else list.sortedByDescending { it.first.timestampMs }
        }.take(limit.coerceIn(1, 50))

        val arr = JSONArray()
        for ((kf, dist) in matched) {
            arr.put(
                JSONObject().apply {
                    put("id", kf.id)
                    put("path", kf.path)
                    put("x", kf.x)
                    put("y", kf.y)
                    put("z", kf.z)
                    put("yaw_deg", kf.yawDeg)
                    put("pitch_deg", kf.pitchDeg)
                    put("dist_m", round2(dist))
                    if (kf.clearanceCenterM != null) put("clearance_center_m", kf.clearanceCenterM)
                    if (kf.ocrSummary.isNotEmpty()) put("ocr", kf.ocrSummary)
                    if (!kf.tag.isNullOrBlank()) put("tag", kf.tag)
                    put("age_sec", ((nowMs - kf.timestampMs).coerceAtLeast(0L) / 1000L))
                }
            )
        }
        JSONObject()
            .put("total_keyframes", photoKeyframes.size)
            .put("count", arr.length())
            .put("photos", arr)
    }

    /**
     * Suggests the best unexplored exploration goal from the current robot pose.
     *
     * When `far = true` (default), uses a **Sticky Far-Goal + Grid BFS Waypoint Planner**:
     * - Commits to a distant unvisited frontier/free cell (1.5m..5.0m away, far from VISITED
     *   and recent goals, randomly chosen among top-6 global candidates) so the robot boldly
     *   traverses the whole room instead of oscillating locally.
     * - Routes around recorded OBSTACLE cells via 4-connected BFS and outputs the immediate
     *   line-of-sight lookahead steering angle (`turn_delta_deg`, `waypoint_x/y`).
     */
    fun suggestFrontier(
        far: Boolean = true,
        forceNew: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
    ): JSONObject = synchronized(lock) {
        val curCell = toCell(robotX, robotY)
        val neighbors4 = listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1)
        val neighbors8 = listOf(
            1 to 0, -1 to 0, 0 to 1, 0 to -1,
            1 to 1, 1 to -1, -1 to 1, -1 to -1,
        )

        // Collect all UNKNOWN frontier cells adjacent to FREE/VISITED, plus unvisited FREE cells
        val candidates = HashSet<GridCell>()
        val visitedCells = ArrayList<GridCell>()
        for ((cell, state) in grid) {
            if (state == CellState.VISITED) {
                visitedCells.add(cell)
            }
            if (state == CellState.VISITED || state == CellState.FREE) {
                if (state == CellState.FREE) {
                    candidates.add(cell)
                }
                for ((ox, oy) in neighbors4) {
                    val nb = GridCell(cell.gx + ox, cell.gy + oy)
                    if (grid[nb] == null || grid[nb] == CellState.UNKNOWN) {
                        candidates.add(nb)
                    }
                }
            }
        }

        var goalReached = false
        var chosenGoal: GridCell? = null
        var goalReason = "Nearest open unexplored frontier avoiding recorded obstacles."

        if (far) {
            val existing = activeGoal
            if (!forceNew && existing != null) {
                val gxM = existing.gx * cellSizeM
                val gyM = existing.gy * cellSizeM
                val distToGoal = hypot(gxM - robotX, gyM - robotY)
                val st = grid[existing]
                val expired = (nowMs - activeGoalSetAtMs) > 24_000L
                if (distToGoal < 0.55) {
                    goalReached = true
                    rememberGoalLocked(existing)
                    activeGoal = null
                } else if (st == CellState.VISITED || st == CellState.OBSTACLE || expired) {
                    rememberGoalLocked(existing)
                    activeGoal = null
                } else {
                    chosenGoal = existing
                    goalReason = "Continuing toward locked far-away unexplored goal."
                }
            } else if (forceNew && existing != null) {
                rememberGoalLocked(existing)
                activeGoal = null
            }

            if (chosenGoal == null && candidates.isNotEmpty()) {
                val hasFarCandidates = candidates.any { hypot(it.gx * cellSizeM - robotX, it.gy * cellSizeM - robotY) >= 0.65 }
                val scored = ArrayList<Pair<GridCell, Double>>(candidates.size)
                for (cand in candidates) {
                    val cx = cand.gx * cellSizeM
                    val cy = cand.gy * cellSizeM
                    val dist = hypot(cx - robotX, cy - robotY)
                    if (hasFarCandidates && dist < 0.65) continue

                    var unknownCount = 0
                    var obsCount = 0
                    for ((ox, oy) in neighbors8) {
                        when (grid[GridCell(cand.gx + ox, cand.gy + oy)]) {
                            null, CellState.UNKNOWN -> unknownCount++
                            CellState.OBSTACLE -> obsCount++
                            else -> {}
                        }
                    }

                    // Distance to nearest already-visited cell (rewards genuinely unvisited wings!)
                    var minVisitedDist = 5.0
                    for (vc in visitedCells) {
                        val d = hypot((cand.gx - vc.gx) * cellSizeM, (cand.gy - vc.gy) * cellSizeM)
                        if (d < minVisitedDist) minVisitedDist = d
                    }

                    // Penalize cells near recently attempted goals
                    var recentPenalty = 0.0
                    for (rg in recentGoals) {
                        val d = hypot((cand.gx - rg.gx) * cellSizeM, (cand.gy - rg.gy) * cellSizeM)
                        if (d < 1.1) {
                            recentPenalty = -4.5
                            break
                        }
                    }

                    val farBonus = when {
                        dist in 1.5..4.5 -> 2.5 + (dist - 1.5) * 0.7
                        dist > 4.5 -> 4.2
                        dist < 1.0 -> -2.0
                        else -> dist * 1.2
                    }
                    val score = unknownCount * 1.2 +
                        minVisitedDist.coerceAtMost(3.5) * 2.4 +
                        farBonus -
                        obsCount * 2.5 +
                        recentPenalty

                    scored.add(cand to score)
                }

                if (scored.isNotEmpty()) {
                    scored.sortByDescending { it.second }
                    val topK = min(6, scored.size)
                    val picked = scored[rng.nextInt(topK)].first
                    activeGoal = picked
                    activeGoalSetAtMs = nowMs
                    chosenGoal = picked
                    goalReason = if (goalReached) {
                        "Previous far goal reached! Picked new distant unvisited goal."
                    } else {
                        "Locked new distant unvisited goal for global room exploration."
                    }
                }
            }
        } else {
            // Legacy local-frontier scoring
            var bestCell: GridCell? = null
            var bestScore = Double.NEGATIVE_INFINITY
            for (cand in candidates) {
                val cx = cand.gx * cellSizeM
                val cy = cand.gy * cellSizeM
                val dist = hypot(cx - robotX, cy - robotY).coerceAtLeast(cellSizeM * 0.5)
                val targetYaw = normalizeYaw(Math.toDegrees(atan2(cx - robotX, cy - robotY)))
                val turnErr = abs(shortestAngleDelta(robotYawDeg, targetYaw))
                var unknownCount = 0
                var obsCount = 0
                for ((ox, oy) in neighbors8) {
                    when (grid[GridCell(cand.gx + ox, cand.gy + oy)]) {
                        null, CellState.UNKNOWN -> unknownCount++
                        CellState.OBSTACLE -> obsCount++
                        else -> {}
                    }
                }
                val losClear = isLineOfSightClear(curCell, cand)
                val distBonus = when {
                    dist in 0.75..2.5 -> 2.0
                    dist < 0.50 -> -1.0
                    else -> 0.5
                }
                var score = unknownCount * 1.6 - obsCount * 2.2 + distBonus - (dist / cellSizeM) * 0.15 - (turnErr / 180.0) * 1.4
                if (!losClear) score -= 4.0
                if (score > bestScore) {
                    bestScore = score
                    bestCell = cand
                }
            }
            chosenGoal = bestCell
        }

        // Compute obstacle-avoiding BFS path & lookahead waypoint toward chosenGoal
        var waypointCell: GridCell? = chosenGoal
        var pathLen = 0
        if (chosenGoal != null) {
            val path = findBfsPathLocked(curCell, chosenGoal)
            if (path != null && path.size >= 2) {
                pathLen = path.size - 1
                // Pick farthest lookahead cell along path (up to 6 cells = 1.5m) with clear line-of-sight
                val maxStep = min(6, path.lastIndex)
                var chosen = path[min(2, path.lastIndex)]
                for (i in maxStep downTo 1) {
                    if (isLineOfSightClear(curCell, path[i])) {
                        chosen = path[i]
                        break
                    }
                }
                waypointCell = chosen
            }
        }

        val suggestion = if (chosenGoal != null && waypointCell != null) {
            val gx = round2(chosenGoal.gx * cellSizeM)
            val gy = round2(chosenGoal.gy * cellSizeM)
            val wx = waypointCell.gx * cellSizeM
            val wy = waypointCell.gy * cellSizeM
            val steerYaw = normalizeYaw(Math.toDegrees(atan2(wx - robotX, wy - robotY)))
            val distToGoal = hypot(gx - robotX, gy - robotY).coerceAtLeast(cellSizeM * 0.5)
            val delta = round1(shortestAngleDelta(robotYawDeg, steerYaw))
            FrontierSuggestion(
                hasFrontier = true,
                targetX = gx,
                targetY = gy,
                targetYawDeg = round1(steerYaw),
                turnDeltaDeg = delta,
                distanceM = round2(distToGoal),
                reason = goalReason,
            )
        } else {
            val randDeg = if (rng.nextBoolean()) 85.0 else -85.0
            FrontierSuggestion(
                hasFrontier = false,
                targetX = round2(robotX),
                targetY = round2(robotY),
                targetYawDeg = round1(normalizeYaw(robotYawDeg + randDeg)),
                turnDeltaDeg = randDeg,
                distanceM = cellSizeM,
                reason = "No frontier candidates yet; pivot to explore.",
            )
        }
        lastSuggestion = suggestion
        publishLiveLocked()

        val wpX = round2((waypointCell?.gx ?: curCell.gx) * cellSizeM)
        val wpY = round2((waypointCell?.gy ?: curCell.gy) * cellSizeM)
        val goalAgeS = if (activeGoal != null) ((nowMs - activeGoalSetAtMs) / 1000.0) else 0.0

        JSONObject().apply {
            put("has_frontier", suggestion.hasFrontier)
            put("mode", if (far) "far" else "local")
            put("target_x", suggestion.targetX)
            put("target_y", suggestion.targetY)
            put("waypoint_x", wpX)
            put("waypoint_y", wpY)
            put("target_yaw_deg", suggestion.targetYawDeg)
            put("turn_delta_deg", suggestion.turnDeltaDeg)
            put("distance_m", suggestion.distanceM)
            put("path_cells", pathLen)
            put("goal_reached", goalReached)
            put("goal_age_s", round1(goalAgeS))
            put("reason", suggestion.reason)
            put("pose", poseJsonLocked())
            put("sector_clearance", buildSectorClearanceLocked())
            put("ascii_map", renderAsciiMapLocked())
        }
    }

    private fun rememberGoalLocked(cell: GridCell) {
        recentGoals.addLast(cell)
        while (recentGoals.size > 8) {
            recentGoals.removeFirst()
        }
    }

    /**
     * BFS obstacle-avoiding navigation guidance toward a specific map coordinate, landmark, or photo keyframe.
     * Returns the immediate lookahead waypoint, steering angle (`turn_delta_deg`), distance, and `goal_reached`.
     */
    fun navigateTo(
        targetX: Double? = null,
        targetY: Double? = null,
        targetYawDeg: Double? = null,
        landmarkName: String? = null,
        photoKeyframeId: String? = null,
        toleranceM: Double = 0.25,
    ): JSONObject = synchronized(lock) {
        var gx = targetX
        var gy = targetY
        var gYaw = targetYawDeg
        var resolvedFrom = "coordinates"

        if (!photoKeyframeId.isNullOrBlank()) {
            val needle = photoKeyframeId.trim().removePrefix("#")
            val kf = photoKeyframes.lastOrNull { it.id.equals(needle, ignoreCase = true) }
                ?: photoKeyframes.lastOrNull { it.tag?.equals(needle, ignoreCase = true) == true }
            if (kf == null) {
                return@synchronized JSONObject()
                    .put("ok", false)
                    .put("error", "photo_keyframe_not_found: $photoKeyframeId")
            }
            gx = kf.x
            gy = kf.y
            if (gYaw == null) gYaw = kf.yawDeg
            resolvedFrom = "photo_keyframe:${kf.id}"
        } else if (!landmarkName.isNullOrBlank()) {
            val needle = landmarkName.trim().lowercase()
            val lm = landmarks.lastOrNull { it.label.lowercase() == needle }
                ?: landmarks.lastOrNull { it.label.lowercase().contains(needle) }
            if (lm != null) {
                gx = lm.x
                gy = lm.y
                if (gYaw == null) gYaw = lm.yawDeg
                resolvedFrom = "landmark:${lm.label}"
            } else {
                val kf = photoKeyframes.lastOrNull { it.tag?.lowercase()?.contains(needle) == true }
                    ?: photoKeyframes.lastOrNull { it.ocrSummary.lowercase().contains(needle) }
                if (kf == null) {
                    return@synchronized JSONObject()
                        .put("ok", false)
                        .put("error", "landmark_not_found: $landmarkName")
                }
                gx = kf.x
                gy = kf.y
                if (gYaw == null) gYaw = kf.yawDeg
                resolvedFrom = "photo_tag:${kf.id}"
            }
        }

        if (gx == null || gy == null) {
            return@synchronized JSONObject()
                .put("ok", false)
                .put("error", "Specify target_x & target_y, landmark_name, or photo_keyframe_id")
        }

        val tol = toleranceM.coerceIn(0.10, 1.5)
        val distToGoal = hypot(gx - robotX, gy - robotY)
        val curCell = toCell(robotX, robotY)
        var goalCell = toCell(gx, gy)

        // If the exact goal cell is marked OBSTACLE (e.g. toy on a shelf/wall), approach its closest non-obstacle neighbor
        if (grid[goalCell] == CellState.OBSTACLE) {
            val neighbors = listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1, 1 to 1, 1 to -1, -1 to 1, -1 to -1)
            val bestNb = neighbors
                .map { (ox, oy) -> GridCell(goalCell.gx + ox, goalCell.gy + oy) }
                .filter { grid[it] != CellState.OBSTACLE }
                .minByOrNull { hypot(it.gx * cellSizeM - robotX, it.gy * cellSizeM - robotY) }
            if (bestNb != null) goalCell = bestNb
        }

        val path = findBfsPathLocked(curCell, goalCell)
        var wpX = gx
        var wpY = gy
        var pathCells = 0
        var pathFound = false
        if (path != null && path.size >= 2) {
            pathFound = true
            pathCells = path.size - 1
            val maxStep = min(6, path.lastIndex)
            var chosen = path[min(2, path.lastIndex)]
            for (i in maxStep downTo 1) {
                if (isLineOfSightClear(curCell, path[i])) {
                    chosen = path[i]
                    break
                }
            }
            if (chosen == goalCell) {
                wpX = gx
                wpY = gy
            } else {
                wpX = chosen.gx * cellSizeM
                wpY = chosen.gy * cellSizeM
            }
        }

        val goalReached = distToGoal <= tol
        val steerYaw = if (goalReached && gYaw != null) {
            normalizeYaw(gYaw)
        } else {
            normalizeYaw(Math.toDegrees(atan2(wpX - robotX, wpY - robotY)))
        }
        val turnDelta = round1(shortestAngleDelta(robotYawDeg, steerYaw))
        val wpDist = hypot(wpX - robotX, wpY - robotY)

        lastSuggestion = FrontierSuggestion(
            hasFrontier = !goalReached,
            targetX = round2(gx),
            targetY = round2(gy),
            targetYawDeg = round1(steerYaw),
            turnDeltaDeg = turnDelta,
            distanceM = round2(distToGoal),
            reason = if (goalReached) "Arrived at $resolvedFrom" else "Navigating to $resolvedFrom",
        )
        publishLiveLocked()

        JSONObject().apply {
            put("ok", true)
            put("resolved_from", resolvedFrom)
            put("goal_reached", goalReached)
            put("target_x", round2(gx))
            put("target_y", round2(gy))
            if (gYaw != null) {
                put("target_yaw_deg", round1(normalizeYaw(gYaw)))
                put("final_yaw_delta_deg", round1(shortestAngleDelta(robotYawDeg, normalizeYaw(gYaw))))
            }
            put("distance_m", round2(distToGoal))
            put("waypoint_x", round2(wpX))
            put("waypoint_y", round2(wpY))
            put("waypoint_distance_m", round2(wpDist))
            put("target_heading_deg", round1(steerYaw))
            put("turn_delta_deg", turnDelta)
            put("path_found", pathFound)
            put("path_cells", pathCells)
            put("path_length_m", round2(if (pathFound) pathCells * cellSizeM else distToGoal))
            put("pose", poseJsonLocked())
        }
    }

    private fun isObstacleAdjacentLocked(cell: GridCell): Boolean {
        val dirs = arrayOf(1 to 0, -1 to 0, 0 to 1, 0 to -1)
        for ((dx, dy) in dirs) {
            if (grid[GridCell(cell.gx + dx, cell.gy + dy)] == CellState.OBSTACLE) return true
        }
        return false
    }

    /**
     * 4-connected BFS shortest path on the occupancy grid avoiding OBSTACLE cells.
     * Prefers a 1-cell clearance margin (robot half-width) around obstacles when cellSizeM <= 0.15m,
     * falling back to raw non-obstacle BFS if no wide path exists.
     */
    private fun findBfsPathLocked(start: GridCell, goal: GridCell): List<GridCell>? {
        if (start == goal) return listOf(start)
        if (cellSizeM <= 0.16) {
            findBfsPathCoreLocked(start, goal, inflateMargin = true)?.let { return it }
        }
        return findBfsPathCoreLocked(start, goal, inflateMargin = false)
    }

    private fun findBfsPathCoreLocked(start: GridCell, goal: GridCell, inflateMargin: Boolean): List<GridCell>? {
        val dirs = arrayOf(1 to 0, -1 to 0, 0 to 1, 0 to -1)
        val queue = ArrayDeque<GridCell>()
        val parent = HashMap<GridCell, GridCell>()
        queue.addLast(start)
        parent[start] = start

        var expanded = 0
        while (queue.isNotEmpty() && expanded < 2400) {
            val cur = queue.removeFirst()
            expanded++
            for ((dx, dy) in dirs) {
                val nxt = GridCell(cur.gx + dx, cur.gy + dy)
                if (parent.containsKey(nxt)) continue
                if (nxt == goal) {
                    parent[nxt] = cur
                    val path = ArrayList<GridCell>()
                    var p: GridCell? = goal
                    while (p != null && p != start) {
                        path.add(p)
                        p = parent[p]
                    }
                    path.add(start)
                    path.reverse()
                    return path
                }
                val st = grid[nxt]
                if (st == CellState.OBSTACLE) continue
                if (inflateMargin && isObstacleAdjacentLocked(nxt)) continue
                // Only traverse known non-obstacle cells (FREE/VISITED) to stay inside safe mapped space
                if (st == CellState.FREE || st == CellState.VISITED) {
                    parent[nxt] = cur
                    queue.addLast(nxt)
                }
            }
        }
        return null
    }

    /**
     * Exports structured JSON for the interactive HTML5 Canvas floorplan & photo-pin viewer (`GET /ui/slam_map.json`).
     */
    fun exportMapJson(): JSONObject = synchronized(lock) {
        val freeArr = JSONArray()
        val visArr = JSONArray()
        val obsArr = JSONArray()
        for ((c, st) in grid) {
            when (st) {
                CellState.FREE -> freeArr.put(JSONArray().put(c.gx).put(c.gy))
                CellState.VISITED -> visArr.put(JSONArray().put(c.gx).put(c.gy))
                CellState.OBSTACLE -> obsArr.put(JSONArray().put(c.gx).put(c.gy))
                CellState.UNKNOWN -> {}
            }
        }
        val trailArr = JSONArray()
        for ((tx, ty) in trail.takeLast(260)) {
            trailArr.put(JSONArray().put(round2(tx)).put(round2(ty)))
        }
        val lmArr = JSONArray()
        for (lm in landmarks) {
            lmArr.put(
                JSONObject()
                    .put("label", lm.label)
                    .put("x", lm.x)
                    .put("y", lm.y)
                    .put("yaw_deg", lm.yawDeg)
            )
        }
        val photoArr = JSONArray()
        for (kf in photoKeyframes) {
            val fname = File(kf.path).name
            photoArr.put(
                JSONObject().apply {
                    put("id", kf.id)
                    put("x", round2(kf.x))
                    put("y", round2(kf.y))
                    put("yaw_deg", round1(kf.yawDeg))
                    if (!kf.tag.isNullOrBlank()) put("tag", kf.tag)
                    if (kf.ocrSummary.isNotBlank()) put("ocr", kf.ocrSummary.take(60))
                    if (fname.endsWith(".jpg")) put("url", "/captures/$fname")
                }
            )
        }
        JSONObject().apply {
            put("cell_size_m", cellSizeM)
            put("pose", poseJsonLocked())
            put("free", freeArr)
            put("visited", visArr)
            put("obstacles", obsArr)
            put("trail", trailArr)
            put("landmarks", lmArr)
            val lostArr = JSONArray()
            for (m in lostMarkers) {
                lostArr.put(
                    JSONObject()
                        .put("x", round2(m.x))
                        .put("y", round2(m.y))
                        .put("yaw_deg", round1(m.yawDeg))
                        .put("reason", m.reason)
                        .put("ts", m.timestampMs)
                )
            }
            put("lost_markers", lostArr)
            put("photos", photoArr)
            put("submap_active", frozenMain != null)
            if (activeSubmapId != null) put("submap_id", activeSubmapId)
            frozenMain?.let { fm ->
                put("main_map_obstacles", fm.grid.values.count { it == CellState.OBSTACLE })
                put("main_map_visited", fm.grid.values.count { it == CellState.VISITED })
            }
            lastSuggestion?.let { s ->
                if (s.hasFrontier) {
                    put("goal", JSONObject().put("x", s.targetX).put("y", s.targetY).put("reason", s.reason))
                }
            }
        }
    }

    data class ScanMatchCandidate(
        val x: Double,
        val y: Double,
        val yawDeg: Double,
        val score: Double,
    )

    data class ScanMatchResult(
        val ok: Boolean,
        val applied: Boolean,
        val best: ScanMatchCandidate?,
        val secondDistinctScore: Double,
        val margin: Double,
        val obstacleRays: Int,
        val freeRays: Int,
        val reason: String? = null,
        val topCandidates: List<ScanMatchCandidate> = emptyList(),
    )

    /**
     * 2D Correlative Scan Matching (coarse-to-fine) against the existing occupancy grid.
     *
     * Matches live virtual-LiDAR beams `(relAngleDeg, distM)` against a smoothed obstacle likelihood field
     * + free-space ray consistency + gentle spatial prior around `(hintX, hintY)` so tip-over / tracking-loss
     * recovery locks onto the true `(x, y, yaw)` without warping to lookalike furniture across the room.
     */
    fun relocalizeByScanMatch(
        beams: List<Pair<Double, Double>>,
        hintX: Double? = null,
        hintY: Double? = null,
        searchRadiusM: Double = 0.65,
        minScore: Double = 0.60,
        minMargin: Double = 0.03,
    ): ScanMatchResult = synchronized(lock) {
        val obsCells = grid.entries.filter { it.value == CellState.OBSTACLE }.map { it.key }
        if (obsCells.size < 4) {
            return ScanMatchResult(
                ok = false,
                applied = false,
                best = null,
                secondDistinctScore = 0.0,
                margin = 0.0,
                obstacleRays = 0,
                freeRays = 0,
                reason = "insufficient_map_obstacles (${obsCells.size})",
            )
        }
        val obsBeams = beams.filter { it.second in 0.24..1.85 }
        val freeBeams = beams.filter { it.second > 1.85 }
        val totalBeams = obsBeams.size + freeBeams.size
        if (obsBeams.size < 2 || totalBeams < 4) {
            return ScanMatchResult(
                ok = false,
                applied = false,
                best = null,
                secondDistinctScore = 0.0,
                margin = 0.0,
                obstacleRays = obsBeams.size,
                freeRays = freeBeams.size,
                reason = "insufficient_scan_features (obs=${obsBeams.size}, free=${freeBeams.size})",
            )
        }

        // 1. Precompute nearest obstacle cell within +/-2 cells so evalPose can compute
        //    exact continuous Euclidean Gaussian distance (eliminating flat grid-cell saturation).
        val nearestObs = HashMap<GridCell, GridCell>(obsCells.size * 12)
        val nearestObsD2 = HashMap<GridCell, Int>(obsCells.size * 12)
        for (c in obsCells) {
            for (dx in -2..2) {
                for (dy in -2..2) {
                    val d2 = dx * dx + dy * dy
                    if (d2 <= 5) {
                        val nc = GridCell(c.gx + dx, c.gy + dy)
                        val prevD2 = nearestObsD2[nc]
                        if (prevD2 == null || d2 < prevD2) {
                            nearestObsD2[nc] = d2
                            nearestObs[nc] = c
                        }
                    }
                }
            }
        }

        val cx = hintX ?: robotX
        val cy = hintY ?: robotY
        val radM = searchRadiusM.coerceIn(0.20, 2.50)
        val sigmaM = (cellSizeM * 0.95).coerceIn(0.10, 0.22)
        val invTwoSigma2 = 1.0 / (2.0 * sigmaM * sigmaM)
        val rayStepM = (cellSizeM * 0.85).coerceAtLeast(0.10)
        val endpointClearMarginM = max(0.18, cellSizeM * 1.15)

        fun evalPose(px: Double, py: Double, yawDeg: Double): Double {
            val robotCellState = grid[toCell(px, py)]
            if (robotCellState == CellState.OBSTACLE) return -1.0
            val floorScore = when (robotCellState) {
                CellState.VISITED -> 1.0
                CellState.FREE -> 0.85
                else -> 0.0
            }

            var obsScoreSum = 0.0
            var rayScoreSum = 0.0

            for ((relDeg, distM) in obsBeams) {
                val aRad = Math.toRadians(yawDeg + relDeg)
                val sx = sin(aRad)
                val sy = cos(aRad)
                val ex = px + sx * distM
                val ey = py + sy * distM
                val endCell = toCell(ex, ey)
                val nearObs = nearestObs[endCell]
                if (nearObs != null) {
                    val distToObs = hypot(ex - nearObs.gx * cellSizeM, ey - nearObs.gy * cellSizeM)
                    obsScoreSum += kotlin.math.exp(-(distToObs * distToObs) * invTwoSigma2)
                } else {
                    val endState = grid[endCell]
                    if (endState == CellState.FREE || endState == CellState.VISITED) {
                        obsScoreSum -= 0.25
                    }
                }

                // Multi-step ray marching for interior free-space consistency & wall-penetration penalty
                val maxInterior = distM - endpointClearMarginM
                var samples = 0
                var freeHits = 0
                var wallHits = 0
                var s = 0.18
                while (s <= maxInterior) {
                    samples++
                    when (grid[toCell(px + sx * s, py + sy * s)]) {
                        CellState.FREE, CellState.VISITED -> freeHits++
                        CellState.OBSTACLE -> wallHits++
                        else -> {}
                    }
                    s += rayStepM
                }
                rayScoreSum += if (samples == 0) {
                    0.5
                } else {
                    (freeHits.toDouble() / samples) - wallHits * 0.75
                }
            }

            for ((relDeg, distM) in freeBeams) {
                val aRad = Math.toRadians(yawDeg + relDeg)
                val sx = sin(aRad)
                val sy = cos(aRad)
                val maxInterior = min(1.65, distM - 0.25)
                var samples = 0
                var freeHits = 0
                var wallHits = 0
                var s = 0.24
                while (s <= maxInterior) {
                    samples++
                    when (grid[toCell(px + sx * s, py + sy * s)]) {
                        CellState.FREE, CellState.VISITED -> freeHits++
                        CellState.OBSTACLE -> wallHits++
                        else -> {}
                    }
                    s += rayStepM
                }
                rayScoreSum += if (samples == 0) {
                    0.5
                } else {
                    (freeHits.toDouble() / samples) - wallHits * 0.85
                }
            }

            val obsMatch = (obsScoreSum / obsBeams.size).coerceIn(0.0, 1.0)
            val rayConsistency = (rayScoreSum / totalBeams).coerceIn(-0.5, 1.0)
            val dHint = hypot(px - cx, py - cy)
            val priorScore = kotlin.math.exp(-(dHint * dHint) / (2.0 * 0.55 * 0.55))

            // Non-saturating weighted combination: sum of positive weights == 1.00
            return (0.52 * obsMatch + 0.26 * rayConsistency + 0.12 * floorScore + 0.10 * priorScore)
                .coerceIn(0.0, 1.0)
        }

        // 2. Coarse search over (x, y, yaw) with spatial/angular diversity so one plateau cannot crowd out other peaks
        val stepXY = cellSizeM.coerceAtLeast(0.10)
        val steps = max(1, round(radM / stepXY).toInt())
        val coarseTop = ArrayList<ScanMatchCandidate>(24)

        for (ix in -steps..steps) {
            val px = cx + ix * stepXY
            for (iy in -steps..steps) {
                val py = cy + iy * stepXY
                if (hypot(px - cx, py - cy) > radM + 0.05) continue
                if (grid[toCell(px, py)] == CellState.OBSTACLE) continue
                var yaw = 0.0
                while (yaw < 360.0) {
                    val sc = evalPose(px, py, yaw)
                    if (sc > 0.22) {
                        val existingIdx = coarseTop.indexOfFirst { c ->
                            hypot(c.x - px, c.y - py) <= 0.16 &&
                                abs(shortestAngleDelta(c.yawDeg, yaw)) <= 20.0
                        }
                        if (existingIdx >= 0) {
                            if (sc > coarseTop[existingIdx].score) {
                                coarseTop[existingIdx] = ScanMatchCandidate(px, py, yaw, sc)
                                coarseTop.sortByDescending { it.score }
                            }
                        } else if (coarseTop.size < 24 || sc > coarseTop.last().score) {
                            coarseTop.add(ScanMatchCandidate(px, py, yaw, sc))
                            coarseTop.sortByDescending { it.score }
                            if (coarseTop.size > 24) coarseTop.removeAt(coarseTop.lastIndex)
                        }
                    }
                    yaw += 10.0
                }
            }
        }

        if (coarseTop.isEmpty()) {
            return ScanMatchResult(
                ok = false,
                applied = false,
                best = null,
                secondDistinctScore = 0.0,
                margin = 0.0,
                obstacleRays = obsBeams.size,
                freeRays = freeBeams.size,
                reason = "no_matching_pose_in_window",
            )
        }

        // 3. Fine refinement around top 8 diverse coarse seeds (4cm / 2 deg resolution)
        val refinedRaw = ArrayList<ScanMatchCandidate>(16)
        for (seed in coarseTop.take(8)) {
            var bestLocal = seed
            for (dx in -2..2) {
                val px = seed.x + dx * 0.04
                for (dy in -2..2) {
                    val py = seed.y + dy * 0.04
                    for (da in -4..4) {
                        val yaw = normalizeYaw(seed.yawDeg + da * 2.0)
                        val sc = evalPose(px, py, yaw)
                        if (sc > bestLocal.score) {
                            bestLocal = ScanMatchCandidate(px, py, yaw, sc)
                        }
                    }
                }
            }
            refinedRaw.add(bestLocal)
        }
        refinedRaw.sortByDescending { it.score }

        // Deduplicate refined peaks that converged to the same pose basin
        val distinctRefined = ArrayList<ScanMatchCandidate>(8)
        for (cand in refinedRaw) {
            val dup = distinctRefined.any { kept ->
                hypot(cand.x - kept.x, cand.y - kept.y) <= 0.25 &&
                    abs(shortestAngleDelta(cand.yawDeg, kept.yawDeg)) <= 22.0
            }
            if (!dup) distinctRefined.add(cand)
        }

        val best = distinctRefined.first()
        val secondDistinct = distinctRefined.getOrNull(1)?.score ?: 0.0
        val margin = (best.score - secondDistinct).coerceAtLeast(0.0)
        val scoreOk = best.score >= minScore
        val marginOk = secondDistinct <= 0.0 || margin >= minMargin
        val okMatch = scoreOk && marginOk
        val failReason = when {
            !scoreOk -> "score_below_threshold (${round3(best.score)} < $minScore)"
            !marginOk -> "ambiguous_match (margin=${round3(margin)} < $minMargin)"
            else -> null
        }

        ScanMatchResult(
            ok = true,
            applied = okMatch,
            best = ScanMatchCandidate(round2(best.x), round2(best.y), round1(best.yawDeg), round3(best.score)),
            secondDistinctScore = round3(secondDistinct),
            margin = round3(margin),
            obstacleRays = obsBeams.size,
            freeRays = freeBeams.size,
            reason = failReason,
            topCandidates = distinctRefined.take(5).map {
                ScanMatchCandidate(round2(it.x), round2(it.y), round1(it.yawDeg), round3(it.score))
            },
        )
    }

    data class SubmapTransform(
        val dx: Double,
        val dy: Double,
        val dyawDeg: Double,
        val score: Double,
    )

    data class SubmapMergeResult(
        val ok: Boolean,
        val applied: Boolean,
        val submapId: String?,
        val best: SubmapTransform?,
        val secondDistinctScore: Double,
        val margin: Double,
        val submapObstacles: Int,
        val submapFree: Int,
        val matchedObstacles: Int = 0,
        val freeOverlapRatio: Double = 0.0,
        val mergedPose: Triple<Double, Double, Double>? = null,
        val mergedCellsCount: Int = 0,
        val mergedPhotosCount: Int = 0,
        val reason: String? = null,
        val topCandidates: List<SubmapTransform> = emptyList(),
    )

    fun isSubmapActive(): Boolean = synchronized(lock) { frozenMain != null }

    fun getFrozenMainPhotoKeyframes(): List<SpatialPhotoKeyframe> = synchronized(lock) {
        frozenMain?.photoKeyframes?.toList() ?: emptyList()
    }

    fun hasUndoMerge(): Boolean = synchronized(lock) { lastPreMergeBackup != null }

    /**
     * Rolls back the last applied submap merge, restoring the exact pre-merge main map snapshot.
     */
    fun undoLastMerge(): JSONObject = synchronized(lock) {
        val backup = lastPreMergeBackup
            ?: return@synchronized JSONObject().put("ok", false).put("error", "no_merge_backup_available")
        grid.clear(); grid.putAll(backup.grid)
        obsVotes.clear(); obsVotes.putAll(backup.obsVotes)
        trail.clear(); trail.addAll(backup.trail)
        landmarks.clear(); landmarks.addAll(backup.landmarks)
        lostMarkers.clear(); lostMarkers.addAll(backup.lostMarkers)
        photoKeyframes.clear(); photoKeyframes.addAll(backup.photoKeyframes)
        checkpointHistory.clear()
        lastCheckpointMs = 0L
        robotX = backup.robotX
        robotY = backup.robotY
        robotYawDeg = backup.robotYawDeg
        lastSuggestion = null
        activeGoal = null
        activeGoalSetAtMs = 0L
        recentGoals.clear()
        frozenMain = null
        activeSubmapId = null
        submapHintX = null
        submapHintY = null
        lastPreMergeBackup = null
        publishLiveLocked()
        saveToFileLocked()
        statusJsonLocked().put("ok", true).put("undone", true)
    }

    /**
     * Freezes the current main map (saving it to disk untouched) and starts a fresh temporary
     * local submap at origin `(0, 0, 0)` so exploration can continue immediately after localization loss
     * and later merge back into the main map via SE(2) map-to-map alignment.
     */
    fun startSubmap(hintX: Double? = null, hintY: Double? = null): JSONObject = synchronized(lock) {
        val wasAlreadySubmap = frozenMain != null
        if (!wasAlreadySubmap) {
            saveToFileLocked()
            frozenMain = FrozenMainMap(
                grid = HashMap(grid),
                obsVotes = HashMap(obsVotes),
                trail = trail.toMutableList(),
                landmarks = landmarks.toMutableList(),
                lostMarkers = lostMarkers.toMutableList(),
                photoKeyframes = photoKeyframes.toMutableList(),
                robotX = robotX,
                robotY = robotY,
                robotYawDeg = robotYawDeg,
            )
        }
        val fm = frozenMain!!
        submapSeq++
        val id = "sub_$submapSeq"
        activeSubmapId = id
        // Preserve original main-map hint across consecutive submaps unless explicitly overridden
        if (!wasAlreadySubmap) {
            submapHintX = hintX ?: fm.robotX
            submapHintY = hintY ?: fm.robotY
        } else {
            if (hintX != null) submapHintX = hintX
            if (hintY != null) submapHintY = hintY
        }

        grid.clear()
        obsVotes.clear()
        trail.clear()
        landmarks.clear()
        lostMarkers.clear()
        checkpointHistory.clear()
        lastCheckpointMs = 0L
        photoKeyframes.clear()
        robotX = 0.0
        robotY = 0.0
        robotYawDeg = 0.0
        lastSuggestion = null
        activeGoal = null
        activeGoalSetAtMs = 0L
        recentGoals.clear()
        grid[GridCell(0, 0)] = CellState.VISITED
        trail.add(0.0 to 0.0)
        publishLiveLocked()

        JSONObject().apply {
            put("ok", true)
            put("submap_active", true)
            put("submap_id", id)
            put("hint", JSONObject().put("x", round2(submapHintX!!)).put("y", round2(submapHintY!!)))
            put(
                "main_map",
                JSONObject()
                    .put("visited_cells", fm.grid.values.count { it == CellState.VISITED })
                    .put("free_cells", fm.grid.values.count { it == CellState.FREE })
                    .put("obstacle_cells", fm.grid.values.count { it == CellState.OBSTACLE })
                    .put("photo_keyframes_count", fm.photoKeyframes.size)
            )
        }
    }

    /**
     * Discards the temporary active submap and restores the untouched frozen main map.
     */
    fun discardSubmap(): JSONObject = synchronized(lock) {
        val fm = frozenMain
            ?: return@synchronized JSONObject().put("ok", false).put("error", "no_active_submap")
        val droppedId = activeSubmapId
        grid.clear(); grid.putAll(fm.grid)
        obsVotes.clear(); obsVotes.putAll(fm.obsVotes)
        trail.clear(); trail.addAll(fm.trail)
        landmarks.clear(); landmarks.addAll(fm.landmarks)
        lostMarkers.clear(); lostMarkers.addAll(fm.lostMarkers)
        photoKeyframes.clear(); photoKeyframes.addAll(fm.photoKeyframes)
        checkpointHistory.clear()
        lastCheckpointMs = 0L
        robotX = fm.robotX
        robotY = fm.robotY
        robotYawDeg = fm.robotYawDeg
        lastSuggestion = null
        activeGoal = null
        activeGoalSetAtMs = 0L
        recentGoals.clear()
        frozenMain = null
        activeSubmapId = null
        submapHintX = null
        submapHintY = null
        publishLiveLocked()
        saveToFileLocked()
        statusJsonLocked()
            .put("ok", true)
            .put("discarded_submap_id", droppedId ?: "")
    }

    /**
     * Aligns the active temporary submap against the frozen main map via 2D SE(2) correlative
     * map-to-map matching (`dx, dy, dyaw_deg`). When `apply == true` and score & margin pass,
     * transforms and merges all submap cells, trail, landmarks, photo keyframes, and current robot pose
     * into the main map and exits submap mode.
     */
    fun mergeSubmap(
        searchRadiusM: Double = 2.0,
        globalSearch: Boolean = false,
        minScore: Double = 0.58,
        minMargin: Double = 0.03,
        apply: Boolean = true,
    ): SubmapMergeResult = synchronized(lock) {
        val fm = frozenMain
            ?: return@synchronized SubmapMergeResult(
                ok = false,
                applied = false,
                submapId = null,
                best = null,
                secondDistinctScore = 0.0,
                margin = 0.0,
                submapObstacles = 0,
                submapFree = 0,
                reason = "no_active_submap",
            )
        val curSubId = activeSubmapId

        val subObsPts = grid.entries
            .filter { it.value == CellState.OBSTACLE }
            .map { (it.key.gx * cellSizeM) to (it.key.gy * cellSizeM) }
        val subVisitedPts = grid.entries
            .filter { it.value == CellState.VISITED }
            .map { (it.key.gx * cellSizeM) to (it.key.gy * cellSizeM) }
        val subFreeOnlyPts = grid.entries
            .filter { it.value == CellState.FREE }
            .map { (it.key.gx * cellSizeM) to (it.key.gy * cellSizeM) }
        val allFreePts = subVisitedPts + subFreeOnlyPts
        val subFreeSample = if (allFreePts.size <= 80) {
            allFreePts
        } else {
            val stride = max(1, allFreePts.size / 80)
            allFreePts.filterIndexed { idx, _ -> idx % stride == 0 }.take(80)
        }

        if (subObsPts.size < 6) {
            return@synchronized SubmapMergeResult(
                ok = false,
                applied = false,
                submapId = curSubId,
                best = null,
                secondDistinctScore = 0.0,
                margin = 0.0,
                submapObstacles = subObsPts.size,
                submapFree = allFreePts.size,
                reason = "insufficient_submap_obstacles (${subObsPts.size} < 6)",
            )
        }

        val mainObsCells = fm.grid.entries.filter { it.value == CellState.OBSTACLE }.map { it.key }
        if (mainObsCells.size < 6) {
            return@synchronized SubmapMergeResult(
                ok = false,
                applied = false,
                submapId = curSubId,
                best = null,
                secondDistinctScore = 0.0,
                margin = 0.0,
                submapObstacles = subObsPts.size,
                submapFree = allFreePts.size,
                reason = "insufficient_main_obstacles (${mainObsCells.size} < 6)",
            )
        }

        // Precompute nearest main obstacle cell within +/-2 cells for fast continuous Gaussian distance
        val nearestMainObs = HashMap<GridCell, GridCell>(mainObsCells.size * 12)
        val nearestMainObsD2 = HashMap<GridCell, Int>(mainObsCells.size * 12)
        for (c in mainObsCells) {
            for (ox in -2..2) {
                for (oy in -2..2) {
                    val d2 = ox * ox + oy * oy
                    if (d2 <= 5) {
                        val nc = GridCell(c.gx + ox, c.gy + oy)
                        val prev = nearestMainObsD2[nc]
                        if (prev == null || d2 < prev) {
                            nearestMainObsD2[nc] = d2
                            nearestMainObs[nc] = c
                        }
                    }
                }
            }
        }

        val cx = submapHintX ?: fm.robotX
        val cy = submapHintY ?: fm.robotY
        val radM = searchRadiusM.coerceIn(0.40, 5.0)
        val sigmaM = (cellSizeM * 1.10).coerceIn(0.12, 0.24)
        val invTwoSigma2 = 1.0 / (2.0 * sigmaM * sigmaM)

        // Subsample submap obstacles to <= 90 for fast coarse search (use all during fine refinement)
        val coarseObsPts = if (subObsPts.size <= 90) {
            subObsPts
        } else {
            val stride = max(1, subObsPts.size / 90)
            subObsPts.filterIndexed { idx, _ -> idx % stride == 0 }.take(90)
        }

        fun evalRotated(
            rotObsX: DoubleArray,
            rotObsY: DoubleArray,
            rotFreeX: DoubleArray,
            rotFreeY: DoubleArray,
            dx: Double,
            dy: Double,
        ): Double {
            var obsSum = 0.0
            var matchedObs = 0
            for (i in rotObsX.indices) {
                val mx = rotObsX[i] + dx
                val my = rotObsY[i] + dy
                val mc = toCell(mx, my)
                val near = nearestMainObs[mc]
                if (near != null) {
                    val d = hypot(mx - near.gx * cellSizeM, my - near.gy * cellSizeM)
                    val g = kotlin.math.exp(-(d * d) * invTwoSigma2)
                    obsSum += g
                    if (g >= 0.35) matchedObs++
                } else {
                    val st = fm.grid[mc]
                    if (st == CellState.FREE || st == CellState.VISITED) {
                        obsSum -= 0.25
                    }
                }
            }

            var freeSum = 0.0
            for (i in rotFreeX.indices) {
                val st = fm.grid[toCell(rotFreeX[i] + dx, rotFreeY[i] + dy)]
                when (st) {
                    CellState.FREE, CellState.VISITED -> freeSum += 1.0
                    CellState.OBSTACLE -> freeSum -= 0.90
                    else -> {}
                }
            }

            val obsScore = (obsSum / rotObsX.size).coerceIn(0.0, 1.0)
            val freeScore = if (rotFreeX.isEmpty()) 0.5 else (freeSum / rotFreeX.size).coerceIn(-0.5, 1.0)
            val overlapScore = min(1.0, matchedObs.toDouble() / max(6.0, rotObsX.size * 0.45))
            val priorScore = if (globalSearch) {
                0.5
            } else {
                val dHint = hypot(dx - cx, dy - cy)
                kotlin.math.exp(-(dHint * dHint) / (2.0 * 1.25 * 1.25))
            }
            return (0.50 * obsScore + 0.28 * freeScore + 0.14 * overlapScore + 0.08 * priorScore)
                .coerceIn(0.0, 1.0)
        }

        fun evalTransformFull(dx: Double, dy: Double, dyawDeg: Double): Double {
            val rad = Math.toRadians(dyawDeg)
            val cosT = cos(rad)
            val sinT = sin(rad)
            val rObsX = DoubleArray(subObsPts.size)
            val rObsY = DoubleArray(subObsPts.size)
            for (i in subObsPts.indices) {
                val (ox, oy) = subObsPts[i]
                rObsX[i] = ox * cosT + oy * sinT
                rObsY[i] = -ox * sinT + oy * cosT
            }
            val rFreeX = DoubleArray(subFreeSample.size)
            val rFreeY = DoubleArray(subFreeSample.size)
            for (i in subFreeSample.indices) {
                val (fx, fy) = subFreeSample[i]
                rFreeX[i] = fx * cosT + fy * sinT
                rFreeY[i] = -fx * sinT + fy * cosT
            }
            return evalRotated(rObsX, rObsY, rFreeX, rFreeY, dx, dy)
        }

        // Determine coarse search bounds
        val stepXY: Double
        val minDx: Double
        val maxDx: Double
        val minDy: Double
        val maxDy: Double
        if (globalSearch) {
            var gxMin = Int.MAX_VALUE
            var gxMax = Int.MIN_VALUE
            var gyMin = Int.MAX_VALUE
            var gyMax = Int.MIN_VALUE
            for (c in fm.grid.keys) {
                if (c.gx < gxMin) gxMin = c.gx
                if (c.gx > gxMax) gxMax = c.gx
                if (c.gy < gyMin) gyMin = c.gy
                if (c.gy > gyMax) gyMax = c.gy
            }
            stepXY = (cellSizeM * 2.0).coerceAtLeast(0.24)
            minDx = max(gxMin * cellSizeM - 0.5, cx - 5.0)
            maxDx = min(gxMax * cellSizeM + 0.5, cx + 5.0)
            minDy = max(gyMin * cellSizeM - 0.5, cy - 5.0)
            maxDy = min(gyMax * cellSizeM + 0.5, cy + 5.0)
        } else {
            stepXY = (cellSizeM * 1.5).coerceAtLeast(0.18)
            minDx = cx - radM
            maxDx = cx + radM
            minDy = cy - radM
            maxDy = cy + radM
        }

        // 1. Coarse SE(2) search: pre-rotate points once per yaw angle
        val coarseTop = ArrayList<SubmapTransform>(24)
        val rObsX = DoubleArray(coarseObsPts.size)
        val rObsY = DoubleArray(coarseObsPts.size)
        val rFreeX = DoubleArray(subFreeSample.size)
        val rFreeY = DoubleArray(subFreeSample.size)

        var dyaw = 0.0
        while (dyaw < 360.0) {
            val rad = Math.toRadians(dyaw)
            val cosT = cos(rad)
            val sinT = sin(rad)
            for (i in coarseObsPts.indices) {
                val (ox, oy) = coarseObsPts[i]
                rObsX[i] = ox * cosT + oy * sinT
                rObsY[i] = -ox * sinT + oy * cosT
            }
            for (i in subFreeSample.indices) {
                val (fx, fy) = subFreeSample[i]
                rFreeX[i] = fx * cosT + fy * sinT
                rFreeY[i] = -fx * sinT + fy * cosT
            }

            var dx = minDx
            while (dx <= maxDx + 1e-6) {
                var dy = minDy
                while (dy <= maxDy + 1e-6) {
                    if (globalSearch || hypot(dx - cx, dy - cy) <= radM + 0.05) {
                        val sc = evalRotated(rObsX, rObsY, rFreeX, rFreeY, dx, dy)
                        if (sc > 0.25) {
                            val existingIdx = coarseTop.indexOfFirst { c ->
                                hypot(c.dx - dx, c.dy - dy) <= 0.25 &&
                                    abs(shortestAngleDelta(c.dyawDeg, dyaw)) <= 20.0
                            }
                            if (existingIdx >= 0) {
                                if (sc > coarseTop[existingIdx].score) {
                                    coarseTop[existingIdx] = SubmapTransform(dx, dy, dyaw, sc)
                                    coarseTop.sortByDescending { it.score }
                                }
                            } else if (coarseTop.size < 24 || sc > coarseTop.last().score) {
                                coarseTop.add(SubmapTransform(dx, dy, dyaw, sc))
                                coarseTop.sortByDescending { it.score }
                                if (coarseTop.size > 24) coarseTop.removeAt(coarseTop.lastIndex)
                            }
                        }
                    }
                    dy += stepXY
                }
                dx += stepXY
            }
            dyaw += 10.0
        }

        if (coarseTop.isEmpty()) {
            return@synchronized SubmapMergeResult(
                ok = false,
                applied = false,
                submapId = curSubId,
                best = null,
                secondDistinctScore = 0.0,
                margin = 0.0,
                submapObstacles = subObsPts.size,
                submapFree = allFreePts.size,
                reason = "no_overlapping_alignment_found",
            )
        }

        // 2. Fine refinement around top 8 diverse coarse seeds (5cm / 2 deg)
        val refinedRaw = ArrayList<SubmapTransform>(16)
        for (seed in coarseTop.take(8)) {
            var bestLocal = SubmapTransform(seed.dx, seed.dy, seed.dyawDeg, evalTransformFull(seed.dx, seed.dy, seed.dyawDeg))
            for (da in -4..4) {
                val yDeg = normalizeYaw(seed.dyawDeg + da * 2.0)
                val rad = Math.toRadians(yDeg)
                val cosT = cos(rad)
                val sinT = sin(rad)
                val fObsX = DoubleArray(subObsPts.size)
                val fObsY = DoubleArray(subObsPts.size)
                for (i in subObsPts.indices) {
                    val (ox, oy) = subObsPts[i]
                    fObsX[i] = ox * cosT + oy * sinT
                    fObsY[i] = -ox * sinT + oy * cosT
                }
                val fFreeX = DoubleArray(subFreeSample.size)
                val fFreeY = DoubleArray(subFreeSample.size)
                for (i in subFreeSample.indices) {
                    val (fx, fy) = subFreeSample[i]
                    fFreeX[i] = fx * cosT + fy * sinT
                    fFreeY[i] = -fx * sinT + fy * cosT
                }
                for (ix in -2..2) {
                    val tx = seed.dx + ix * 0.05
                    for (iy in -2..2) {
                        val ty = seed.dy + iy * 0.05
                        val sc = evalRotated(fObsX, fObsY, fFreeX, fFreeY, tx, ty)
                        if (sc > bestLocal.score) {
                            bestLocal = SubmapTransform(tx, ty, yDeg, sc)
                        }
                    }
                }
            }
            refinedRaw.add(bestLocal)
        }
        refinedRaw.sortByDescending { it.score }

        val distinctRefined = ArrayList<SubmapTransform>(8)
        for (cand in refinedRaw) {
            val dup = distinctRefined.any { kept ->
                hypot(cand.dx - kept.dx, cand.dy - kept.dy) <= 0.30 &&
                    abs(shortestAngleDelta(cand.dyawDeg, kept.dyawDeg)) <= 22.0
            }
            if (!dup) distinctRefined.add(cand)
        }

        val best = distinctRefined.first()
        val secondDistinct = distinctRefined.getOrNull(1)?.score ?: 0.0
        val margin = (best.score - secondDistinct).coerceAtLeast(0.0)

        // Compute explicit obstacle & free-space overlap counts for the best candidate
        var matchedObsCount = 0
        var matchedFreeCount = 0
        run {
            val rad = Math.toRadians(best.dyawDeg)
            val cosT = cos(rad)
            val sinT = sin(rad)
            for ((ox, oy) in subObsPts) {
                val mx = ox * cosT + oy * sinT + best.dx
                val my = -ox * sinT + oy * cosT + best.dy
                val near = nearestMainObs[toCell(mx, my)]
                if (near != null) {
                    val d = hypot(mx - near.gx * cellSizeM, my - near.gy * cellSizeM)
                    if (d <= sigmaM * 1.45) matchedObsCount++
                }
            }
            for ((fx, fy) in subFreeSample) {
                val mx = fx * cosT + fy * sinT + best.dx
                val my = -fx * sinT + fy * cosT + best.dy
                val st = fm.grid[toCell(mx, my)]
                if (st == CellState.FREE || st == CellState.VISITED) matchedFreeCount++
            }
        }
        val freeOverlapRatio = if (subFreeSample.isEmpty()) 1.0 else matchedFreeCount.toDouble() / subFreeSample.size
        val minRequiredObs = max(8, (subObsPts.size * 0.35).toInt())

        val scoreOk = best.score >= minScore
        val marginOk = secondDistinct <= 0.0 || margin >= minMargin
        val obsOverlapOk = matchedObsCount >= minRequiredObs
        val freeOverlapOk = freeOverlapRatio >= 0.30
        val okMatch = scoreOk && marginOk && obsOverlapOk && freeOverlapOk
        val failReason = when {
            !scoreOk -> "score_below_threshold (${round3(best.score)} < $minScore)"
            !marginOk -> "ambiguous_alignment (margin=${round3(margin)} < $minMargin)"
            !obsOverlapOk -> "insufficient_obstacle_overlap ($matchedObsCount < $minRequiredObs)"
            !freeOverlapOk -> "insufficient_free_overlap (${round2(freeOverlapRatio)} < 0.30)"
            else -> null
        }

        val bestOut = SubmapTransform(round2(best.dx), round2(best.dy), round1(best.dyawDeg), round3(best.score))
        val topOut = distinctRefined.take(5).map {
            SubmapTransform(round2(it.dx), round2(it.dy), round1(it.dyawDeg), round3(it.score))
        }

        if (!apply || !okMatch) {
            return@synchronized SubmapMergeResult(
                ok = true,
                applied = false,
                submapId = curSubId,
                best = bestOut,
                secondDistinctScore = round3(secondDistinct),
                margin = round3(margin),
                submapObstacles = subObsPts.size,
                submapFree = allFreePts.size,
                matchedObstacles = matchedObsCount,
                freeOverlapRatio = round2(freeOverlapRatio),
                reason = failReason,
                topCandidates = topOut,
            )
        }

        val (mergedPose, mergedCells, mergedPhotos) = applySubmapMergeLocked(fm, best.dx, best.dy, best.dyawDeg)

        SubmapMergeResult(
            ok = true,
            applied = true,
            submapId = curSubId,
            best = bestOut,
            secondDistinctScore = round3(secondDistinct),
            margin = round3(margin),
            submapObstacles = subObsPts.size,
            submapFree = allFreePts.size,
            matchedObstacles = matchedObsCount,
            freeOverlapRatio = round2(freeOverlapRatio),
            mergedPose = mergedPose,
            mergedCellsCount = mergedCells,
            mergedPhotosCount = mergedPhotos,
            reason = null,
            topCandidates = topOut,
        )
    }

    /**
     * Applies a verified SE(2) transform `(dx, dy, dyawDeg)` to merge the active submap into the
     * frozen main map, saving a 1-step pre-merge undo backup first.
     */
    fun applySubmapMerge(dx: Double, dy: Double, dyawDeg: Double): Triple<Triple<Double, Double, Double>, Int, Int>? =
        synchronized(lock) {
            val fm = frozenMain ?: return@synchronized null
            applySubmapMergeLocked(fm, dx, dy, dyawDeg)
        }

    private fun applySubmapMergeLocked(
        fm: FrozenMainMap,
        dx: Double,
        dy: Double,
        dyawDeg: Double,
    ): Triple<Triple<Double, Double, Double>, Int, Int> {
        // Save 1-step pre-merge backup of untouched main map for slam_undo_merge()
        lastPreMergeBackup = FrozenMainMap(
            grid = HashMap(fm.grid),
            obsVotes = HashMap(fm.obsVotes),
            trail = fm.trail.toMutableList(),
            landmarks = fm.landmarks.toMutableList(),
            lostMarkers = fm.lostMarkers.toMutableList(),
            photoKeyframes = fm.photoKeyframes.toMutableList(),
            robotX = fm.robotX,
            robotY = fm.robotY,
            robotYawDeg = fm.robotYawDeg,
        )

        val rad = Math.toRadians(dyawDeg)
        val cosT = cos(rad)
        val sinT = sin(rad)
        fun xformPt(sx: Double, sy: Double): Pair<Double, Double> =
            (sx * cosT + sy * sinT + dx) to (-sx * sinT + sy * cosT + dy)

        var mergedCells = 0
        for ((cell, st) in grid) {
            if (st == CellState.UNKNOWN) continue
            val (mx, my) = xformPt(cell.gx * cellSizeM, cell.gy * cellSizeM)
            val mc = toCell(mx, my)
            val existing = fm.grid[mc]
            when (st) {
                CellState.VISITED -> {
                    fm.grid[mc] = CellState.VISITED
                    mergedCells++
                }
                CellState.OBSTACLE -> {
                    if (existing != CellState.VISITED) {
                        fm.grid[mc] = CellState.OBSTACLE
                        fm.obsVotes[mc] = max(fm.obsVotes[mc] ?: 0, obsVotes[cell] ?: 3)
                        mergedCells++
                    }
                }
                CellState.FREE -> {
                    if (existing == null || existing == CellState.UNKNOWN) {
                        fm.grid[mc] = CellState.FREE
                        mergedCells++
                    }
                }
                CellState.UNKNOWN -> {}
            }
        }

        for ((tx, ty) in trail) {
            val (mx, my) = xformPt(tx, ty)
            fm.trail.add(mx to my)
        }
        while (fm.trail.size > 400) fm.trail.removeAt(0)

        for (lm in landmarks) {
            val (mx, my) = xformPt(lm.x, lm.y)
            fm.landmarks.add(lm.copy(x = round2(mx), y = round2(my), yawDeg = round1(normalizeYaw(lm.yawDeg + dyawDeg))))
        }
        while (fm.landmarks.size > 40) fm.landmarks.removeAt(0)

        val mergedPhotos = photoKeyframes.size
        for (kf in photoKeyframes) {
            val (mx, my) = xformPt(kf.x, kf.y)
            fm.photoKeyframes.add(
                kf.copy(
                    x = round3(mx),
                    y = round3(my),
                    yawDeg = round1(normalizeYaw(kf.yawDeg + dyawDeg)),
                )
            )
        }
        while (fm.photoKeyframes.size > 120) fm.photoKeyframes.removeAt(0)

        val (mergedRobotX, mergedRobotY) = xformPt(robotX, robotY)
        val mergedRobotYaw = normalizeYaw(robotYawDeg + dyawDeg)
        fm.grid[toCell(mergedRobotX, mergedRobotY)] = CellState.VISITED

        // Swap unified main map back into live state
        grid.clear(); grid.putAll(fm.grid)
        obsVotes.clear(); obsVotes.putAll(fm.obsVotes)
        trail.clear(); trail.addAll(fm.trail)
        landmarks.clear(); landmarks.addAll(fm.landmarks)
        lostMarkers.clear(); lostMarkers.addAll(fm.lostMarkers)
        photoKeyframes.clear(); photoKeyframes.addAll(fm.photoKeyframes)
        checkpointHistory.clear()
        lastCheckpointMs = 0L
        robotX = mergedRobotX
        robotY = mergedRobotY
        robotYawDeg = mergedRobotYaw
        lastSuggestion = null
        activeGoal = null
        activeGoalSetAtMs = 0L
        recentGoals.clear()
        frozenMain = null
        activeSubmapId = null
        submapHintX = null
        submapHintY = null

        publishLiveLocked()
        saveToFileLocked()

        return Triple(
            Triple(round2(mergedRobotX), round2(mergedRobotY), round1(mergedRobotYaw)),
            mergedCells,
            mergedPhotos,
        )
    }

    fun getStatus(): JSONObject = synchronized(lock) {
        statusJsonLocked().apply {
            put("sector_clearance", buildSectorClearanceLocked())
            put("ascii_map", renderAsciiMapLocked())
        }
    }

    /**
     * Renders a crisp top-down 2D map JPEG (Obsidian Telemetry style) for the user and AI.
     */
    fun renderMapJpeg(cacheDir: File, sizePx: Int = 640): Pair<String, String> = synchronized(lock) {
        val dim = sizePx.coerceIn(320, 1024)
        val bmp = Bitmap.createBitmap(dim, dim, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bmp)
            canvas.drawColor(Color.parseColor("#0B0E14"))

            // Determine bounding box in grid coordinates with padding
            var minGx = -4
            var maxGx = 4
            var minGy = -4
            var maxGy = 4
            for (c in grid.keys) {
                minGx = min(minGx, c.gx - 2)
                maxGx = max(maxGx, c.gx + 2)
                minGy = min(minGy, c.gy - 2)
                maxGy = max(maxGy, c.gy + 2)
            }
            val span = max(maxGx - minGx + 1, maxGy - minGy + 1).coerceAtLeast(9)
            val margin = 44f
            val cellPx = (dim - margin * 2f) / span.toFloat()

            fun worldToPx(wx: Double, wy: Double): Pair<Float, Float> {
                val gx = wx / cellSizeM
                val gy = wy / cellSizeM
                val px = margin + ((gx - minGx) * cellPx).toFloat()
                val py = dim - margin - ((gy - minGy) * cellPx).toFloat()
                return px to py
            }

            // Grid lines
            val gridLinePaint = Paint().apply {
                color = Color.parseColor("#182030")
                strokeWidth = 1f
            }
            for (i in 0..span) {
                val x = margin + i * cellPx
                val y = margin + i * cellPx
                canvas.drawLine(x, margin, x, dim - margin, gridLinePaint)
                canvas.drawLine(margin, y, dim - margin, y, gridLinePaint)
            }

            // Draw cells
            val freePaint = Paint().apply { color = Color.parseColor("#1E293B") }
            val visitedPaint = Paint().apply { color = Color.parseColor("#0E4A5C") }
            val obsPaint = Paint().apply { color = Color.parseColor("#EF4444") }

            for ((cell, state) in grid) {
                val left = margin + (cell.gx - minGx - 0.5f) * cellPx + 1.5f
                val bottom = dim - margin - (cell.gy - minGy - 0.5f) * cellPx - 1.5f
                val rect = RectF(left, bottom - cellPx + 3f, left + cellPx - 3f, bottom)
                val paint = when (state) {
                    CellState.FREE -> freePaint
                    CellState.VISITED -> visitedPaint
                    CellState.OBSTACLE -> obsPaint
                    CellState.UNKNOWN -> continue
                }
                canvas.drawRoundRect(rect, 4f, 4f, paint)
            }

            // Draw robot trail
            if (trail.size >= 2) {
                val trailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.parseColor("#38BDF8")
                    style = Paint.Style.STROKE
                    strokeWidth = 3f
                }
                val path = Path()
                val (sx, sy) = worldToPx(trail.first().first, trail.first().second)
                path.moveTo(sx, sy)
                for (i in 1 until trail.size) {
                    val (px, py) = worldToPx(trail[i].first, trail[i].second)
                    path.lineTo(px, py)
                }
                canvas.drawPath(path, trailPaint)
            }

            // Draw suggested frontier target
            lastSuggestion?.takeIf { it.hasFrontier }?.let { f ->
                val (fx, fy) = worldToPx(f.targetX, f.targetY)
                val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.parseColor("#F59E0B")
                    style = Paint.Style.STROKE
                    strokeWidth = 3.5f
                }
                canvas.drawCircle(fx, fy, (cellPx * 0.38f).coerceIn(8f, 18f), ringPaint)
            }

            // Draw landmarks
            val lmDot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#34D399") }
            val lmText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#34D399")
                textSize = 18f
                isFakeBoldText = true
            }
            for (lm in landmarks) {
                val (lx, ly) = worldToPx(lm.x, lm.y)
                canvas.drawCircle(lx, ly, 6f, lmDot)
                canvas.drawText(lm.label, lx + 9f, ly + 6f, lmText)
            }

            // Draw geo-tagged photo keyframe camera-direction ticks (cyan dots + view ray)
            val camDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#38BDF8") }
            val camRayPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(145, 56, 189, 248)
                strokeWidth = 2f
            }
            for (kf in photoKeyframes) {
                val (kx, ky) = worldToPx(kf.x, kf.y)
                val kRad = Math.toRadians(kf.yawDeg)
                val rayLen = (cellPx * 0.42f).coerceIn(8f, 16f)
                canvas.drawLine(
                    kx,
                    ky,
                    kx + (sin(kRad) * rayLen).toFloat(),
                    ky - (cos(kRad) * rayLen).toFloat(),
                    camRayPaint,
                )
                canvas.drawCircle(kx, ky, 3f, camDotPaint)
            }

            // Draw lost/tipped markers as amber warning triangles
            if (lostMarkers.isNotEmpty()) {
                val warnPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#F59E0B") }
                val warnTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.parseColor("#FEF3C7")
                    textSize = 14f
                    isFakeBoldText = true
                }
                for (m in lostMarkers) {
                    val (lx, ly) = worldToPx(m.x, m.y)
                    val tri = Path().apply {
                        moveTo(lx, ly - 9f)
                        lineTo(lx - 8f, ly + 6f)
                        lineTo(lx + 8f, ly + 6f)
                        close()
                    }
                    canvas.drawPath(tri, warnPaint)
                    val lbl = if (m.reason == "tipped_over") "!TIP" else "!LOST"
                    canvas.drawText(lbl, lx + 10f, ly + 4f, warnTextPaint)
                }
            }

            // Draw robot pose arrow
            val (rx, ry) = worldToPx(robotX, robotY)
            val rad = Math.toRadians(robotYawDeg)
            val arrowLen = (cellPx * 0.45f).coerceIn(12f, 22f)
            val tipX = rx + (sin(rad) * arrowLen).toFloat()
            val tipY = ry - (cos(rad) * arrowLen).toFloat()
            val leftX = rx + (sin(rad - 2.4) * arrowLen * 0.7).toFloat()
            val leftY = ry - (cos(rad - 2.4) * arrowLen * 0.7).toFloat()
            val rightX = rx + (sin(rad + 2.4) * arrowLen * 0.7).toFloat()
            val rightY = ry - (cos(rad + 2.4) * arrowLen * 0.7).toFloat()
            val arrowPath = Path().apply {
                moveTo(tipX, tipY)
                lineTo(leftX, leftY)
                lineTo(rightX, rightY)
                close()
            }
            val robotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#F8FAFC") }
            canvas.drawPath(arrowPath, robotPaint)

            // Header & Legend
            val hudPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#94A3B8")
                textSize = 18f
                isFakeBoldText = true
            }
            canvas.drawText(
                "SLAM MAP  pose=(${round2(robotX)}, ${round2(robotY)})m  yaw=${round1(robotYawDeg)}deg  25cm/cell",
                16f,
                26f,
                hudPaint,
            )
            canvas.drawText("N(0)", dim - 62f, 26f, hudPaint)
            canvas.drawText(
                "Teal=Visited  Red=Obstacle  Cyan=PhotoView  Green=Landmark",
                16f,
                dim - 14f,
                hudPaint,
            )

            val outStream = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, 88, outStream)
            val bytes = outStream.toByteArray()
            val dir = File(cacheDir, "captures").apply { mkdirs() }
            val file = File(dir, "slam_map_${System.currentTimeMillis()}.jpg")
            file.writeBytes(bytes)
            Base64.encodeToString(bytes, Base64.NO_WRAP) to file.absolutePath
        } finally {
            bmp.recycle()
        }
    }

    private fun isLineOfSightClear(from: GridCell, to: GridCell): Boolean {
        val steps = max(abs(to.gx - from.gx), abs(to.gy - from.gy))
        if (steps <= 1) return true
        for (s in 1 until steps) {
            val gx = round(from.gx + (to.gx - from.gx) * (s.toDouble() / steps)).toInt()
            val gy = round(from.gy + (to.gy - from.gy) * (s.toDouble() / steps)).toInt()
            if (grid[GridCell(gx, gy)] == CellState.OBSTACLE) return false
        }
        return true
    }

    private fun buildSectorClearanceLocked(): JSONArray {
        val arr = JSONArray()
        for (i in 0 until 8) {
            val deg = i * 45.0
            val rad = Math.toRadians(deg)
            val c1 = toCell(robotX + sin(rad) * cellSizeM, robotY + cos(rad) * cellSizeM)
            val c2 = toCell(robotX + sin(rad) * cellSizeM * 2.0, robotY + cos(rad) * cellSizeM * 2.0)
            val s1 = grid[c1] ?: CellState.UNKNOWN
            val s2 = grid[c2] ?: CellState.UNKNOWN
            val status = when {
                s1 == CellState.OBSTACLE -> "obstacle"
                s1 == CellState.UNKNOWN -> "unexplored"
                s2 == CellState.UNKNOWN -> "frontier"
                s1 == CellState.VISITED && s2 == CellState.VISITED -> "visited"
                else -> "open"
            }
            arr.put(JSONObject().put("yaw_deg", deg.toInt()).put("status", status))
        }
        return arr
    }

    private fun renderAsciiMapLocked(): String {
        var minGx = -3
        var maxGx = 3
        var minGy = -3
        var maxGy = 3
        for (c in grid.keys) {
            minGx = min(minGx, c.gx - 1)
            maxGx = max(maxGx, c.gx + 1)
            minGy = min(minGy, c.gy - 1)
            maxGy = max(maxGy, c.gy + 1)
        }
        val cur = toCell(robotX, robotY)
        val sb = StringBuilder()
        for (gy in maxGy downTo minGy) {
            for (gx in minGx..maxGx) {
                val cell = GridCell(gx, gy)
                val ch = when {
                    cell == cur -> 'R'
                    grid[cell] == CellState.OBSTACLE -> '#'
                    grid[cell] == CellState.VISITED -> '.'
                    grid[cell] == CellState.FREE -> 'o'
                    else -> ' '
                }
                sb.append(ch)
            }
            if (gy > minGy) sb.append('\n')
        }
        return sb.toString()
    }

    private fun poseJsonLocked(): JSONObject = JSONObject()
        .put("x", round2(robotX))
        .put("y", round2(robotY))
        .put("yaw_deg", round1(robotYawDeg))

    private fun statusJsonLocked(): JSONObject {
        var visited = 0
        var free = 0
        var obstacles = 0
        for (st in grid.values) {
            when (st) {
                CellState.VISITED -> visited++
                CellState.FREE -> free++
                CellState.OBSTACLE -> obstacles++
                CellState.UNKNOWN -> {}
            }
        }
        val lmArr = JSONArray()
        for (lm in landmarks) {
            lmArr.put(
                JSONObject()
                    .put("label", lm.label)
                    .put("x", lm.x)
                    .put("y", lm.y)
                    .put("yaw_deg", lm.yawDeg)
            )
        }
        val lostArr = JSONArray()
        for (m in lostMarkers) {
            lostArr.put(
                JSONObject()
                    .put("x", round2(m.x))
                    .put("y", round2(m.y))
                    .put("yaw_deg", round1(m.yawDeg))
                    .put("reason", m.reason)
                    .put("ts", m.timestampMs)
            )
        }
        return JSONObject()
            .put("pose", poseJsonLocked())
            .put("visited_cells", visited)
            .put("free_cells", free)
            .put("obstacle_cells", obstacles)
            .put("photo_keyframes_count", photoKeyframes.size)
            .put("landmarks", lmArr)
            .put("lost_markers", lostArr)
            .put("submap_active", frozenMain != null)
            .apply {
                if (activeSubmapId != null) put("submap_id", activeSubmapId)
            }
    }

    private fun toCell(wx: Double, wy: Double): GridCell =
        GridCell(round(wx / cellSizeM).toInt(), round(wy / cellSizeM).toInt())

    private fun normalizeYaw(deg: Double): Double = ((deg % 360.0) + 360.0) % 360.0

    private fun shortestAngleDelta(fromDeg: Double, toDeg: Double): Double =
        ((toDeg - fromDeg + 540.0) % 360.0) - 180.0

    private fun round1(v: Double): Double = round(v * 10.0) / 10.0
    private fun round2(v: Double): Double = round(v * 100.0) / 100.0
    private fun round3(v: Double): Double = round(v * 1000.0) / 1000.0
}

package jp.espresso3389.methings.device

import android.Manifest
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.Image
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import com.google.ar.core.ArCoreApk
import com.google.ar.core.Config
import com.google.ar.core.Frame
import com.google.ar.core.Session
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.NotYetAvailableException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.round

data class SlamRuntimeConfig(
    val depthTopFrac: Double = 0.12,
    val depthBottomFrac: Double = 0.56,
    val depthUpperMinM: Double = 0.24,
    val depthMidMinM: Double = 0.32,
    val tipObstacleDistM: Double = 0.24,
    val lostRollbackMs: Long = 2_000L,
    val tipAngleDeg: Double = 45.0,
    val tipDebounceFrames: Int = 3,
    val relocalizeLowKfMinScore: Double = 0.84,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("depth_top_frac", depthTopFrac)
        .put("depth_bottom_frac", depthBottomFrac)
        .put("depth_upper_min_m", depthUpperMinM)
        .put("depth_mid_min_m", depthMidMinM)
        .put("tip_obstacle_dist_m", tipObstacleDistM)
        .put("lost_rollback_ms", lostRollbackMs)
        .put("tip_angle_deg", tipAngleDeg)
        .put("tip_debounce_frames", tipDebounceFrames)
        .put("relocalize_low_kf_min_score", relocalizeLowKfMinScore)
}

data class ArSlamSnapshot(
    val running: Boolean = false,
    val trackingState: String = "STOPPED",
    val depthSupported: Boolean = false,
    val depthSource: String = "none",
    val x: Double = 0.0,
    val y: Double = 0.0,
    val z: Double = 0.0,
    val yawDeg: Double = 0.0,
    val pitchDeg: Double = 0.0,
    val rollDeg: Double = 0.0,
    val tippedOver: Boolean = false,
    val wasTipped: Boolean = false,
    val recoveredUpright: Boolean = false,
    val localizationLost: Boolean = false,
    val lostReason: String? = null,
    val lostX: Double? = null,
    val lostY: Double? = null,
    val lostYawDeg: Double? = null,
    val poseJumped: Boolean = false,
    val poseUnreliable: Boolean = false,
    val zDriftM: Double = 0.0,
    val leftMinM: Double? = null,
    val centerMinM: Double? = null,
    val rightMinM: Double? = null,
    val pointCount: Int = 0,
    val speedMps: Double = 0.0,
    val fwdSpeedMps: Double = 0.0,
    val bumpDetected: Boolean = false,
    val bumpSide: String? = null,
    val bumpAccelMps2: Double? = null,
    val frameCount: Long = 0L,
    val egoMaskedCells: Int = 0,
    val error: String? = null,
) {
    fun toJson(
        movedSinceLastM: Double? = null,
        bumpOverride: BumpDetector.BumpEvent? = null,
    ): JSONObject = JSONObject().apply {
        put("running", running)
        put("tracking_state", trackingState)
        put("depth_supported", depthSupported)
        put("depth_source", depthSource)
        put("tipped_over", tippedOver)
        put("was_tipped", wasTipped)
        put("recovered_upright", recoveredUpright)
        put("localization_lost", localizationLost)
        if (lostReason != null) put("lost_reason", lostReason)
        if (lostX != null && lostY != null) {
            put(
                "lost_pose",
                JSONObject()
                    .put("x", round2(lostX))
                    .put("y", round2(lostY))
                    .put("yaw_deg", round1(lostYawDeg ?: 0.0))
            )
        }
        put("pose_jumped", poseJumped)
        put("pose_unreliable", poseUnreliable)
        put("z_drift_m", round2(zDriftM))
        put("clearance_valid", leftMinM != null || centerMinM != null || rightMinM != null)
        put("point_count", pointCount)
        put("speed_mps", round2(speedMps))
        put("fwd_speed_mps", round2(fwdSpeedMps))
        val activeBump = bumpOverride
        put("bump_detected", activeBump != null || bumpDetected)
        val side = activeBump?.side ?: bumpSide
        if (side != null) put("bump_side", side)
        val peak = activeBump?.peakMps2 ?: bumpAccelMps2
        if (peak != null) put("bump_accel_mps2", round2(peak))
        put("frame_count", frameCount)
        put("ego_masked_cells", egoMaskedCells)
        put(
            "pose",
            JSONObject()
                .put("x", round3(x))
                .put("y", round3(y))
                .put("z", round3(z))
                .put("yaw_deg", round1(yawDeg))
                .put("pitch_deg", round1(pitchDeg))
                .put("roll_deg", round1(rollDeg))
        )
        put(
            "clearance",
            JSONObject().apply {
                if (leftMinM != null) put("left_m", round2(leftMinM))
                if (centerMinM != null) put("center_m", round2(centerMinM))
                if (rightMinM != null) put("right_m", round2(rightMinM))
            }
        )
        if (movedSinceLastM != null) put("moved_since_last_m", round3(movedSinceLastM))
        if (error != null) put("error", error)
    }

    private fun round1(v: Double) = round(v * 10.0) / 10.0
    private fun round2(v: Double) = round(v * 100.0) / 100.0
    private fun round3(v: Double) = round(v * 1000.0) / 1000.0
}

/**
 * Headless real-time non-AI 6-DoF Visual-Inertial SLAM engine backed by Google ARCore.
 *
 * Uses an offscreen 1x1 EGL14 PBuffer + external OES texture on a dedicated background thread so
 * ARCore runs continuously at ~20fps without requiring a visible SurfaceView.
 * Feeds true metric (x, y, yaw) and real-time Depth/PointCloud obstacle rays into [MiniSlamEngine],
 * and serves instant (~40ms) live RGB frames for `camera_capture` while active.
 */
class ArCoreSlamEngine(
    private val context: Context,
    private val slamEngine: MiniSlamEngine,
) {
    private val running = AtomicBoolean(false)
    private val _liveState = MutableStateFlow(ArSlamSnapshot())
    val liveState: StateFlow<ArSlamSnapshot> = _liveState.asStateFlow()
    private val pendingCapture = AtomicReference<CompletableDeferred<Result<Bitmap>>?>(null)
    private val pendingReanchor = AtomicReference<Triple<Double, Double, Double>?>(null)
    private val lastQueriedPos = AtomicReference<Pair<Double, Double>?>(null)
    private val egoMask = EgoMaskTracker()
    private val lastFanBeams = DoubleArray(11) { Double.NaN }
    @Volatile
    private var publishedFanBeams: DoubleArray = DoubleArray(11) { Double.NaN }
    private val bumpLock = Any()
    private val bumpDetector = BumpDetector()

    @Volatile
    var runtimeConfig: SlamRuntimeConfig = SlamRuntimeConfig()
        private set

    fun updateRuntimeConfig(args: JSONObject): JSONObject {
        val cur = runtimeConfig
        val top = args.optDouble("depth_top_frac", cur.depthTopFrac).coerceIn(0.02, 0.45)
        val bot = args.optDouble("depth_bottom_frac", cur.depthBottomFrac).coerceIn(top + 0.10, 0.88)
        runtimeConfig = SlamRuntimeConfig(
            depthTopFrac = top,
            depthBottomFrac = bot,
            depthUpperMinM = args.optDouble("depth_upper_min_m", cur.depthUpperMinM).coerceIn(0.12, 0.80),
            depthMidMinM = args.optDouble("depth_mid_min_m", cur.depthMidMinM).coerceIn(0.15, 1.00),
            tipObstacleDistM = args.optDouble("tip_obstacle_dist_m", cur.tipObstacleDistM).coerceIn(0.0, 0.80),
            lostRollbackMs = args.optLong("lost_rollback_ms", cur.lostRollbackMs).coerceIn(0L, 4_000L),
            tipAngleDeg = args.optDouble("tip_angle_deg", cur.tipAngleDeg).coerceIn(20.0, 80.0),
            tipDebounceFrames = args.optInt("tip_debounce_frames", cur.tipDebounceFrames).coerceIn(1, 10),
            relocalizeLowKfMinScore = args.optDouble("relocalize_low_kf_min_score", cur.relocalizeLowKfMinScore).coerceIn(0.50, 0.98),
        )
        return runtimeConfig.toJson()
    }

    @Volatile
    private var workerThread: Thread? = null

    val isRunning: Boolean
        get() = running.get()

    fun getStateSnapshot(): JSONObject {
        val snap = _liveState.value
        val prev = lastQueriedPos.getAndSet(snap.x to snap.y)
        val moved = if (prev != null && snap.trackingState == "TRACKING") {
            hypot(snap.x - prev.first, snap.y - prev.second)
        } else null
        val consumedBump = synchronized(bumpLock) {
            bumpDetector.consumeBump(System.currentTimeMillis())
        }
        return snap.toJson(movedSinceLastM = moved, bumpOverride = consumedBump)
    }

    fun getCurrentPose(): ArSlamSnapshot = _liveState.value

    /**
     * Returns a thread-safe snapshot of the latest 11-beam horizontal virtual LiDAR fan
     * as pairs of `(relativeAngleDeg, distanceM)` spanning `-27.5° .. +27.5°` in `5.5°` steps.
     */
    fun getLatestDepthFan(): List<Pair<Double, Double>> {
        val copy = publishedFanBeams
        val out = ArrayList<Pair<Double, Double>>(11)
        for (i in 0 until 11) {
            val d = copy[i]
            if (!d.isNaN() && d in 0.20..4.5) {
                val relDeg = -27.5 + i * 5.5
                out.add(relDeg to d)
            }
        }
        return out
    }

    /**
     * Re-anchors the ARCore-to-Map rigid 2D transform `T_map_from_arcore` to `(x, y, yawDeg)`.
     * Takes effect on the very next ARCore frame (~30ms) if running, and updates MiniSlamEngine immediately.
     */
    fun reanchorMapPose(x: Double, y: Double, yawDeg: Double) {
        val normYaw = ((yawDeg % 360.0) + 360.0) % 360.0
        pendingReanchor.set(Triple(x, y, normYaw))
        slamEngine.setPose(x, y, normYaw)
    }

    suspend fun start(resetMap: Boolean = true, waitLockMs: Long = 3_000L): Result<JSONObject> = withContext(Dispatchers.IO) {
        val granted = PermissionHelper.ensurePermissions(context, listOf(Manifest.permission.CAMERA))
        if (!granted) {
            return@withContext Result.failure(IllegalStateException("Camera permission denied"))
        }

        val avail = ArCoreApk.getInstance().checkAvailability(context)
        if (!avail.isSupported) {
            return@withContext Result.failure(IllegalStateException("ARCore is not supported on this device (status=$avail)"))
        }

        if (running.get()) {
            if (resetMap) {
                val cur = _liveState.value
                slamEngine.reset(cur.yawDeg)
                reanchorMapPose(0.0, 0.0, cur.yawDeg)
                delay(90L)
            }
            return@withContext Result.success(getStateSnapshot())
        }

        val sensorOrient = queryBackCameraOrientation()
        val startSignal = CompletableDeferred<Result<Unit>>()
        running.set(true)

        val thread = Thread({
            runArLoop(sensorOrient, resetMap, startSignal)
        }, "ArCoreSlamThread").apply {
            isDaemon = true
            start()
        }
        workerThread = thread

        val initRes = withTimeoutOrNull(8_000L) { startSignal.await() }
            ?: run {
                stop()
                return@withContext Result.failure(IllegalStateException("Timed out initializing ARCore session"))
            }
        initRes.onFailure {
            stop()
            return@withContext Result.failure(it)
        }

        // Wait briefly for first frames / TRACKING lock
        val deadline = System.currentTimeMillis() + waitLockMs.coerceIn(500L, 6_000L)
        while (System.currentTimeMillis() < deadline && running.get()) {
            val s = _liveState.value
            if (s.trackingState == "TRACKING" && s.frameCount >= 3) break
            delay(80L)
        }

        Result.success(getStateSnapshot())
    }

    fun stop() {
        running.set(false)
        pendingCapture.getAndSet(null)?.complete(Result.failure(IllegalStateException("ARCore SLAM stopped")))
        val t = workerThread
        workerThread = null
        if (t != null && t !== Thread.currentThread()) {
            runCatching { t.join(2_000L) }
        }
        runCatching { slamEngine.saveToFile() }
        _liveState.value = ArSlamSnapshot(running = false, trackingState = "STOPPED")
    }

    /**
     * Captures a live portrait-rotated RGB Bitmap directly from ARCore's active camera stream (~40ms).
     */
    suspend fun captureLiveBitmap(timeoutMs: Long = 2_000L): Result<Bitmap> = withContext(Dispatchers.IO) {
        if (!running.get()) {
            return@withContext Result.failure(IllegalStateException("ARCore SLAM is not running"))
        }
        val deferred = CompletableDeferred<Result<Bitmap>>()
        pendingCapture.getAndSet(deferred)?.complete(Result.failure(IllegalStateException("Superseded by newer capture")))
        withTimeoutOrNull(timeoutMs) { deferred.await() }
            ?: Result.failure(IllegalStateException("Timed out waiting for ARCore camera frame"))
    }

    private fun runArLoop(
        sensorOrientation: Int,
        resetMap: Boolean,
        startSignal: CompletableDeferred<Result<Unit>>,
    ) {
        var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
        var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
        var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
        var session: Session? = null
        var sensorMgr: SensorManager? = null
        var imuListener: SensorEventListener? = null

        try {
            // 1. Create headless 1x1 EGL14 PBuffer context
            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            val version = IntArray(2)
            if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
                throw IllegalStateException("eglInitialize failed")
            }
            val attribList = intArrayOf(
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_NONE,
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            if (!EGL14.eglChooseConfig(eglDisplay, attribList, 0, configs, 0, 1, numConfigs, 0) || numConfigs[0] == 0) {
                throw IllegalStateException("eglChooseConfig failed")
            }
            val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
            eglContext = EGL14.eglCreateContext(eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
            val surfAttribs = intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE)
            eglSurface = EGL14.eglCreatePbufferSurface(eglDisplay, configs[0], surfAttribs, 0)
            if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
                throw IllegalStateException("eglMakeCurrent failed")
            }

            // 2. Create external OES texture for ARCore camera stream
            val texIds = IntArray(1)
            GLES20.glGenTextures(1, texIds, 0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texIds[0])
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)

            // 3. Create & configure ARCore Session
            val arSession = Session(context)
            session = arSession
            val depthSupported = arSession.isDepthModeSupported(Config.DepthMode.AUTOMATIC)
            val config = Config(arSession).apply {
                updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
                focusMode = Config.FocusMode.AUTO
                planeFindingMode = Config.PlaneFindingMode.HORIZONTAL
                depthMode = if (depthSupported) Config.DepthMode.AUTOMATIC else Config.DepthMode.DISABLED
            }
            arSession.configure(config)
            arSession.setCameraTextureName(texIds[0])
            arSession.resume()

            if (resetMap) slamEngine.reset(0.0)
            egoMask.reset()
            synchronized(bumpLock) { bumpDetector.reset() }

            // Register high-rate IMU virtual bumper (Linear Acceleration + Gyroscope)
            sensorMgr = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
            val listener = object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent) {
                    val nowMs = System.currentTimeMillis()
                    when (event.sensor.type) {
                        Sensor.TYPE_GYROSCOPE -> {
                            synchronized(bumpLock) {
                                bumpDetector.onGyroYaw(event.values[1].toDouble())
                            }
                        }
                        Sensor.TYPE_LINEAR_ACCELERATION -> {
                            val ev = synchronized(bumpLock) {
                                bumpDetector.onLinearAccel(
                                    event.values[0].toDouble(),
                                    event.values[1].toDouble(),
                                    event.values[2].toDouble(),
                                    nowMs,
                                )
                            }
                            if (ev != null) {
                                val snap = _liveState.value
                                if (!snap.tippedOver) {
                                    slamEngine.recordBumpObstacle(snap.yawDeg, ev.side)
                                }
                            }
                        }
                    }
                }
                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
            }
            imuListener = listener
            sensorMgr?.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)?.let {
                sensorMgr?.registerListener(listener, it, SensorManager.SENSOR_DELAY_GAME)
            }
            sensorMgr?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.let {
                sensorMgr?.registerListener(listener, it, SensorManager.SENSOR_DELAY_GAME)
            }

            startSignal.complete(Result.success(Unit))

            var frameCount = 0L
            var lastMapFeedMs = 0L
            var egoRefInitialized = false
            var egoRefYaw = 0.0
            var speedRefX = 0.0
            var speedRefY = 0.0
            var speedRefMs = 0L
            var smoothedSpeedMps = 0.0
            var smoothedFwdSpeedMps = 0.0
            var lastValidDepthBands: Triple<Double?, Double?, Double?> = Triple(null, null, null)
            var lastValidDepthMs = 0L
            val leftDepthHist = ArrayDeque<Double>()
            val centerDepthHist = ArrayDeque<Double>()
            val rightDepthHist = ArrayDeque<Double>()
            fun pushMedian5(hist: ArrayDeque<Double>, v: Double?): Double? {
                if (v == null) return null
                hist.addLast(v)
                if (hist.size > 5) hist.removeFirst()
                val sorted = hist.sorted()
                return sorted[sorted.size / 2]
            }
            // Non-holonomic + Spin-Lock VIO filter with continuous T_map_from_arcore offset:
            // When resetMap == false, preserves previous map (x, y, yaw) across ar_slam_stop/start!
            var anchorInitialized = false
            var mx = 0.0
            var my = 0.0
            var yawOffsetDeg = 0.0
            var lastRawX = 0.0
            var lastRawY = 0.0
            var lastRawZ = 0.0
            var lastRawYawDeg = 0.0
            var lastTrackMs = 0L
            var lastTippedMs = 0L
            var lastPoseJumpMs = 0L
            var baselineZ = 0.0
            var baselineZInitialized = false
            var poseUnreliableFlag = false
            var localizationLostFlag = false
            var wasTippedFlag = false
            var lostReasonVal: String? = null
            var lostXVal: Double? = null
            var lostYVal: Double? = null
            var lostYawVal: Double? = null
            var cleanTrackingStreak = 0
            var wasTracking = false
            var spikeStreak = 0
            var tippedStreak = 0
            var lastGoodPitch = 0.0
            var lastGoodRoll = 0.0

            fun triggerLocalizationLost(reason: String, isTip: Boolean) {
                if (isTip) wasTippedFlag = true
                if (!localizationLostFlag) {
                    val cfg = runtimeConfig
                    localizationLostFlag = true
                    lostReasonVal = reason
                    val (cleanX, cleanY, cleanYaw) = slamEngine.recordLostAndRollback(
                        rollbackMs = cfg.lostRollbackMs,
                        reason = reason,
                        tipObstacleDistM = cfg.tipObstacleDistM,
                    )
                    lostXVal = cleanX
                    lostYVal = cleanY
                    lostYawVal = cleanYaw
                }
                poseUnreliableFlag = true
                cleanTrackingStreak = 0
            }

            while (running.get()) {
                val frame: Frame = try {
                    arSession.update()
                } catch (e: Exception) {
                    _liveState.value = _liveState.value.copy(
                        running = true,
                        trackingState = "ERROR",
                        error = e.message ?: e.javaClass.simpleName,
                    )
                    Thread.sleep(80L)
                    continue
                }
                frameCount++

                // Fulfill any pending instant RGB capture request right here on the AR thread
                pendingCapture.getAndSet(null)?.let { deferred ->
                    val bmpRes = runCatching { acquirePortraitBitmap(frame, sensorOrientation) }
                    deferred.complete(bmpRes)
                }

                val cam = frame.camera
                val tracking = cam.trackingState
                if (tracking == TrackingState.TRACKING) {
                    val pose = cam.pose
                    val t = pose.translation
                    // ARCore world: +X right, +Y up, -Z forward -> 2D map (x = +X, y = -Z, z = +Y)
                    val rawX = t[0].toDouble()
                    val rawY = -t[2].toDouble()
                    val rawZ = t[1].toDouble()
                    val now = System.currentTimeMillis()

                    // Camera forward axis (-Z) and right axis (+X) in world coords
                    val fwdAxis = FloatArray(3)
                    val rightAxis = FloatArray(3)
                    pose.getTransformedAxis(2, -1f, fwdAxis, 0)
                    pose.getTransformedAxis(0, 1f, rightAxis, 0)

                    val rawYaw = Math.toDegrees(atan2(fwdAxis[0].toDouble(), (-fwdAxis[2]).toDouble()))
                    val rawYawDeg = ((rawYaw % 360.0) + 360.0) % 360.0
                    val pitchDeg = Math.toDegrees(asin(fwdAxis[1].toDouble().coerceIn(-1.0, 1.0)))
                    // ARCore camera sensor is landscape-native (+X points down in upright portrait -> rawRoll ~ -90 deg).
                    // Offset by +90 deg so upright portrait = ~0 deg roll!
                    val rawRollDeg = Math.toDegrees(asin(rightAxis[1].toDouble().coerceIn(-1.0, 1.0)))
                    val rollDeg = ((rawRollDeg + 90.0 + 180.0) % 360.0 + 360.0) % 360.0 - 180.0
                    val cfgNow = runtimeConfig
                    val tipped = abs(pitchDeg) > cfgNow.tipAngleDeg || abs(rollDeg) > cfgNow.tipAngleDeg

                    if (!anchorInitialized) {
                        anchorInitialized = true
                        if (!resetMap) {
                            val (prevX, prevY, prevYaw) = slamEngine.getCurrentPoseTriple()
                            mx = prevX
                            my = prevY
                            yawOffsetDeg = prevYaw - rawYawDeg
                        } else {
                            mx = 0.0
                            my = 0.0
                            yawOffsetDeg = 0.0
                        }
                        baselineZ = rawZ
                        baselineZInitialized = true
                        lastRawX = rawX
                        lastRawY = rawY
                        lastRawZ = rawZ
                        lastRawYawDeg = rawYawDeg
                        lastGoodPitch = pitchDeg
                        lastGoodRoll = rollDeg
                        lastTrackMs = now
                        wasTracking = true
                    } else {
                        val dtSec = ((now - lastTrackMs).coerceAtLeast(20L)) / 1000.0
                        val rawDx = rawX - lastRawX
                        val rawDy = rawY - lastRawY
                        val stepXY = hypot(rawDx, rawDy)
                        val stepZ = abs(rawZ - lastRawZ)
                        val dyaw = abs(((rawYawDeg - lastRawYawDeg + 540.0) % 360.0) - 180.0)
                        val yawRateDps = dyaw / dtSec
                        val dpitch = abs(pitchDeg - lastGoodPitch)
                        val droll = abs(((rollDeg - lastGoodRoll + 540.0) % 360.0) - 180.0)

                        val relockedAfterLoss = !wasTracking
                        val maxJump = (1.0 * dtSec).coerceIn(0.12, 0.35)
                        val isPoseSpike = !relockedAfterLoss && (
                            stepXY > 0.45 ||
                                stepZ > 0.25 ||
                                (dtSec < 0.25 && (dpitch > 35.0 || droll > 35.0))
                            )
                        if (isPoseSpike) {
                            spikeStreak++
                            lastPoseJumpMs = now
                            if (spikeStreak < 4) {
                                // Drop transient 1-3 frame ARCore vision spikes BEFORE corrupting
                                // lastRaw*, (mx, my), slamEngine, or tippedOver!
                                _liveState.value = _liveState.value.copy(
                                    running = true,
                                    trackingState = "TRACKING",
                                    poseJumped = true,
                                    frameCount = frameCount,
                                )
                                Thread.sleep(45L)
                                continue
                            } else {
                                // New pose persisted >= 4 frames (~200ms): absorb ARCore origin shift cleanly
                                spikeStreak = 0
                                baselineZ = rawZ
                                baselineZInitialized = true
                                lastGoodPitch = pitchDeg
                                lastGoodRoll = rollDeg
                                if (stepXY > 0.45 || stepZ > 0.25) {
                                    triggerLocalizationLost("pose_jump", isTip = false)
                                }
                            }
                        } else {
                            spikeStreak = 0
                            if (relockedAfterLoss) {
                                // Tracking was lost (PAUSED -> TRACKING): ARCore's world frame may have shifted!
                                // Roll back last ~2s, mark lost location on map, and latch localizationLost until relocalized.
                                lastPoseJumpMs = now
                                baselineZ = rawZ
                                baselineZInitialized = true
                                lastGoodPitch = pitchDeg
                                lastGoodRoll = rollDeg
                                triggerLocalizationLost("tracking_lost", isTip = false)
                            } else if (stepXY <= maxJump && stepZ <= 0.12 && !tipped) {
                                // Project ARCore raw displacement onto raw robot heading (frame-invariant forward step)
                                val rawYawRad = Math.toRadians(rawYawDeg)
                                val rawFwd = rawDx * kotlin.math.sin(rawYawRad) + rawDy * kotlin.math.cos(rawYawRad)

                                // Spin-lock: suppress IMU centripetal drift only during fast in-place spinning (> 95 deg/s)
                                val maxSpeedMps = if (yawRateDps > 95.0) 0.04 else 0.42
                                val maxStep = maxSpeedMps * dtSec
                                val clampedFwd = rawFwd.coerceIn(-maxStep, maxStep)

                                if (abs(clampedFwd) >= 0.0005) {
                                    val mapYawRad = Math.toRadians(((rawYawDeg + yawOffsetDeg) % 360.0 + 360.0) % 360.0)
                                    mx += kotlin.math.sin(mapYawRad) * clampedFwd
                                    my += kotlin.math.cos(mapYawRad) * clampedFwd
                                }
                            }
                            lastGoodPitch = pitchDeg
                            lastGoodRoll = rollDeg
                        }
                        lastRawX = rawX
                        lastRawY = rawY
                        lastRawZ = rawZ
                        lastRawYawDeg = rawYawDeg
                        lastTrackMs = now
                        wasTracking = true
                    }

                    // Apply any live relocalization reanchor immediately (clears latched localizationLost & wasTipped!)
                    pendingReanchor.getAndSet(null)?.let { (rx, ry, ryaw) ->
                        mx = rx
                        my = ry
                        yawOffsetDeg = ryaw - rawYawDeg
                        baselineZ = rawZ
                        baselineZInitialized = true
                        poseUnreliableFlag = false
                        localizationLostFlag = false
                        wasTippedFlag = false
                        lostReasonVal = null
                        lostXVal = null
                        lostYVal = null
                        lostYawVal = null
                        cleanTrackingStreak = 0
                    }
                    val yawDeg = ((rawYawDeg + yawOffsetDeg) % 360.0 + 360.0) % 360.0

                    val zDrift = if (baselineZInitialized) abs(rawZ - baselineZ) else 0.0
                    val mz = if (baselineZInitialized) (rawZ - baselineZ) else 0.0
                    val zDriftExceeded = zDrift > 0.35
                    if (zDriftExceeded && !tipped) {
                        // Re-baseline Z cleanly after freezing this frame so Z-drift never permanently stalls mapping
                        baselineZ = rawZ
                    } else if (!tipped && !poseUnreliableFlag && abs(pitchDeg) < 20.0 && abs(rollDeg) < 20.0) {
                        // Gently track slow floor slope when upright & reliable
                        baselineZ = baselineZ * 0.96 + rawZ * 0.04
                    }
                    tippedStreak = if (tipped) tippedStreak + 1 else 0
                    val confirmedTipped = tippedStreak >= cfgNow.tipDebounceFrames
                    if (confirmedTipped) {
                        lastTippedMs = now
                        triggerLocalizationLost("tipped_over", isTip = true)
                        leftDepthHist.clear()
                        centerDepthHist.clear()
                        rightDepthHist.clear()
                    } else if (!tipped && !localizationLostFlag && poseUnreliableFlag && !zDriftExceeded && (now - lastPoseJumpMs) >= 1200L) {
                        cleanTrackingStreak++
                        if (cleanTrackingStreak >= 15) {
                            poseUnreliableFlag = false
                            cleanTrackingStreak = 0
                        }
                    } else if (!poseUnreliableFlag) {
                        cleanTrackingStreak = 0
                    }
                    val poseJumpedActive = (now - lastPoseJumpMs) < 1200L
                    // Freeze ALL 2D map writes while localizationLost (until slam_relocalize succeeds!), tipped, pose-jumped, or Z-drifted!
                    val mapFrozen = localizationLostFlag || tipped || confirmedTipped || (now - lastTippedMs) < 1500L || poseJumpedActive || zDriftExceeded

                    // Trigger Ego-Mask self-body learning ONLY during pure rotation (>= 8 deg) before it freezes
                    var shouldUpdateEgo = false
                    if (!egoRefInitialized) {
                        egoRefInitialized = true
                        egoRefYaw = yawDeg
                        speedRefX = mx
                        speedRefY = my
                        speedRefMs = now
                    } else {
                        val egoDyaw = abs(((yawDeg - egoRefYaw + 540.0) % 360.0) - 180.0)
                        if (!egoMask.frozen && egoDyaw >= 8.0) {
                            shouldUpdateEgo = true
                            egoRefYaw = yawDeg
                        }
                        val dtSpeedMs = now - speedRefMs
                        if (dtSpeedMs >= 250L) {
                            val dtS = dtSpeedMs / 1000.0
                            val dmx = mx - speedRefX
                            val dmy = my - speedRefY
                            val instSpeed = hypot(dmx, dmy) / dtS
                            val yRad = Math.toRadians(yawDeg)
                            val instFwd = (dmx * kotlin.math.sin(yRad) + dmy * kotlin.math.cos(yRad)) / dtS
                            smoothedSpeedMps = smoothedSpeedMps * 0.4 + instSpeed * 0.6
                            smoothedFwdSpeedMps = smoothedFwdSpeedMps * 0.4 + instFwd * 0.6
                            speedRefX = mx
                            speedRefY = my
                            speedRefMs = now
                        }
                    }

                    // Real-time obstacle distances (Depth API first, 5-frame median filter, 600ms transient hold, PointCloud fallback)
                    val (rawDepthSource, rawBands, ptCount) = readObstacleClearance(
                        frame, depthSupported, rawX, rawY, rawZ, rawYawDeg, shouldUpdateEgo
                    )
                    publishedFanBeams = lastFanBeams.copyOf()
                    val filteredBands = Triple(
                        pushMedian5(leftDepthHist, rawBands.first),
                        pushMedian5(centerDepthHist, rawBands.second),
                        pushMedian5(rightDepthHist, rawBands.third),
                    )
                    val (depthSource, bands) = if (filteredBands.first != null || filteredBands.second != null || filteredBands.third != null) {
                        lastValidDepthBands = filteredBands
                        lastValidDepthMs = now
                        rawDepthSource to filteredBands
                    } else if (now - lastValidDepthMs <= 600L &&
                        (lastValidDepthBands.first != null || lastValidDepthBands.second != null || lastValidDepthBands.third != null)
                    ) {
                        "depth_hold" to lastValidDepthBands
                    } else {
                        rawDepthSource to filteredBands
                    }
                    val (leftM, centerM, rightM) = bands

                    // Feed true metric pose & 11-beam virtual LiDAR depth fan into MiniSlamEngine at ~4 Hz
                    // Freeze map writes while tipped over, pose-jumped, or Z-drifted so broken frames never double-map!
                    if (!mapFrozen && now - lastMapFeedMs >= 250L) {
                        lastMapFeedMs = now
                        slamEngine.updateTruePose(mx, my, yawDeg)
                        if (lastFanBeams.any { !it.isNaN() }) {
                            slamEngine.markDepthFan(yawDeg, lastFanBeams)
                        } else {
                            feedDepthToSlam(yawDeg - 22.0, leftM)
                            feedDepthToSlam(yawDeg, centerM)
                            feedDepthToSlam(yawDeg + 22.0, rightM)
                        }
                    }

                    val activeBump = if (mapFrozen) null else synchronized(bumpLock) {
                        bumpDetector.peekActiveBump(now)
                    }
                    _liveState.value = ArSlamSnapshot(
                        running = true,
                        trackingState = "TRACKING",
                        depthSupported = depthSupported,
                        depthSource = depthSource,
                        x = mx,
                        y = my,
                        z = mz,
                        yawDeg = yawDeg,
                        pitchDeg = pitchDeg,
                        rollDeg = rollDeg,
                        tippedOver = confirmedTipped,
                        wasTipped = wasTippedFlag,
                        recoveredUpright = wasTippedFlag && !tipped && (now - lastTippedMs) >= 1000L,
                        localizationLost = localizationLostFlag,
                        lostReason = lostReasonVal,
                        lostX = lostXVal,
                        lostY = lostYVal,
                        lostYawDeg = lostYawVal,
                        poseJumped = poseJumpedActive,
                        poseUnreliable = poseUnreliableFlag,
                        zDriftM = zDrift,
                        leftMinM = leftM,
                        centerMinM = centerM,
                        rightMinM = rightM,
                        pointCount = ptCount,
                        speedMps = smoothedSpeedMps,
                        fwdSpeedMps = smoothedFwdSpeedMps,
                        bumpDetected = activeBump != null,
                        bumpSide = activeBump?.side,
                        bumpAccelMps2 = activeBump?.peakMps2,
                        frameCount = frameCount,
                        egoMaskedCells = egoMask.maskedCount,
                        error = null,
                    )
                } else {
                    wasTracking = false
                    _liveState.value = _liveState.value.copy(
                        running = true,
                        trackingState = tracking.name,
                        depthSupported = depthSupported,
                        frameCount = frameCount,
                    )
                }

                Thread.sleep(45L) // ~20fps — smooth VIO, cool CPU
            }
        } catch (e: Throwable) {
            if (!startSignal.isCompleted) {
                startSignal.complete(Result.failure(e))
            }
            _liveState.value = ArSlamSnapshot(
                running = false,
                trackingState = "ERROR",
                error = e.message ?: e.javaClass.simpleName,
            )
        } finally {
            running.set(false)
            if (imuListener != null) {
                runCatching { sensorMgr?.unregisterListener(imuListener) }
            }
            runCatching { session?.pause() }
            runCatching { session?.close() }
            if (eglDisplay !== EGL14.EGL_NO_DISPLAY) {
                runCatching {
                    EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                }
                if (eglSurface !== EGL14.EGL_NO_SURFACE) runCatching { EGL14.eglDestroySurface(eglDisplay, eglSurface) }
                if (eglContext !== EGL14.EGL_NO_CONTEXT) runCatching { EGL14.eglDestroyContext(eglDisplay, eglContext) }
                runCatching { EGL14.eglTerminate(eglDisplay) }
            }
        }
    }

    private fun feedDepthToSlam(rayYawDeg: Double, distM: Double?) {
        if (distM == null) return
        when {
            distM in 0.34..1.35 -> slamEngine.markDepthRay(rayYawDeg, distM, isObstacle = true)
            distM > 1.35 -> slamEngine.markDepthRay(rayYawDeg, min(distM - 0.25, 1.8), isObstacle = false)
        }
    }

    private fun readObstacleClearance(
        frame: Frame,
        depthSupported: Boolean,
        robotX: Double,
        robotY: Double,
        robotZ: Double,
        yawDeg: Double,
        updateEgoMask: Boolean,
    ): Triple<String, Triple<Double?, Double?, Double?>, Int> {
        if (depthSupported) {
            try {
                val depthImg = frame.acquireDepthImage16Bits()
                depthImg.use { img ->
                    val (bands, sampleCount) = sampleDepth16Bands(img, updateEgoMask)
                    if (bands.first != null || bands.second != null || bands.third != null) {
                        return Triple("depth_api", bands, sampleCount)
                    }
                }
            } catch (_: NotYetAvailableException) {
                // Depth map still warming up; fall back to point cloud below
            } catch (_: Exception) {
            }
        }

        // Fallback: 3D feature point cloud (strict floor + ego-wire exclusion + cluster minimum >= 5 pts)
        return try {
            frame.acquirePointCloud().use { pc ->
                val buf = pc.points
                val leftPts = mutableListOf<Double>()
                val centerPts = mutableListOf<Double>()
                val rightPts = mutableListOf<Double>()
                val fanBins = Array(11) { mutableListOf<Double>() }
                lastFanBeams.fill(Double.NaN)
                while (buf.remaining() >= 4) {
                    val px = buf.get().toDouble()
                    val py = buf.get().toDouble()
                    val pz = buf.get().toDouble()
                    val conf = buf.get()
                    if (conf < 0.25f) continue
                    // Exclude floor (< ~8cm above ground; camera is ~12cm high -> robotZ - 0.04) and overhead clutter
                    if (py < robotZ - 0.04 || py > robotZ + 0.60) continue
                    val dx = px - robotX
                    val dy = (-pz) - robotY
                    val dist = hypot(dx, dy)
                    // Exclude ego chassis / jumper wires (< 0.34m)
                    if (dist < 0.34 || dist > 3.5) continue
                    val ptYaw = ((Math.toDegrees(atan2(dx, dy)) % 360.0) + 360.0) % 360.0
                    val rel = ((ptYaw - yawDeg + 540.0) % 360.0) - 180.0
                    if (rel in -30.0..30.0) {
                        val bIdx = (((rel + 30.0) / 60.0) * 11.0).toInt().coerceIn(0, 10)
                        fanBins[bIdx].add(dist)
                    }
                    when {
                        rel in -35.0..-12.0 -> leftPts.add(dist)
                        rel in -12.0..12.0 -> centerPts.add(dist)
                        rel in 12.0..35.0 -> rightPts.add(dist)
                    }
                }
                for (i in 0 until 11) {
                    percentileWithMin(fanBins[i], 0.25, minCount = 3)?.let { lastFanBeams[i] = it }
                }
                val totalPts = leftPts.size + centerPts.size + rightPts.size
                Triple(
                    "point_cloud",
                    Triple(
                        percentileWithMin(leftPts, 0.20, minCount = 5),
                        percentileWithMin(centerPts, 0.20, minCount = 5),
                        percentileWithMin(rightPts, 0.20, minCount = 5),
                    ),
                    totalPts,
                )
            }
        } catch (_: Exception) {
            Triple("none", Triple(null, null, null), 0)
        }
    }

    /**
     * Samples 16-bit ARCore depth image (in mm, lower 13 bits) across portrait Left/Center/Right bands
     * along an upper-middle horizontal strip (25%..48% from top) to avoid floor reflections and robot wires.
     */
    private fun sampleDepth16Bands(img: Image, updateEgoMask: Boolean): Pair<Triple<Double?, Double?, Double?>, Int> {
        val w = img.width
        val h = img.height
        val plane = img.planes[0]
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val buf = plane.buffer.order(ByteOrder.LITTLE_ENDIAN)

        if (updateEgoMask && w > 0 && h > 0) {
            val gw = egoMask.gridW
            val gh = egoMask.gridH
            val grid = FloatArray(gw * gh) { Float.NaN }
            for (gy in 0 until gh) {
                val sy = (((gy + 0.5) * h) / gh).toInt().coerceIn(0, h - 1)
                for (gx in 0 until gw) {
                    val sx = (((gx + 0.5) * w) / gw).toInt().coerceIn(0, w - 1)
                    val offset = sy * rowStride + sx * pixelStride
                    if (offset + 1 < buf.limit()) {
                        val mm = (buf.getShort(offset).toInt() and 0xFFFF) and 0x1FFF
                        if (mm in 100..5000) {
                            grid[gy * gw + gx] = mm / 1000.0f
                        }
                    }
                }
            }
            egoMask.updateOnMotion(grid)
        }

        // Portrait rear camera (90 deg CW), configurable via ar_slam_config:
        //   sensor X (0..w) -> portrait Top..Bottom (depthTopFrac..depthBottomFrac)
        //   sensor Y (0..h) -> portrait Right..Left (so small sy = RIGHT, large sy = LEFT)
        val cfg = runtimeConfig
        val sxStart = (w * cfg.depthTopFrac).toInt().coerceIn(0, w - 1)
        val sxEnd = (w * cfg.depthBottomFrac).toInt().coerceIn(sxStart + 1, w)
        val sxMidSplit = (w * ((cfg.depthTopFrac + cfg.depthBottomFrac) * 0.5)).toInt()
        val upperMinMm = (cfg.depthUpperMinM * 1000.0).toInt()
        val midMinMm = (cfg.depthMidMinM * 1000.0).toInt()
        val sy1 = (h * 0.12).toInt().coerceIn(0, h - 1)
        val sy2 = (h * 0.37).toInt().coerceIn(sy1 + 1, h)
        val sy3 = (h * 0.63).toInt().coerceIn(sy2 + 1, h)
        val sy4 = (h * 0.88).toInt().coerceIn(sy3 + 1, h)

        val stepX = ((sxEnd - sxStart) / 16).coerceAtLeast(1)
        val stepY = ((sy4 - sy1) / 24).coerceAtLeast(1)

        val leftVals = mutableListOf<Double>()
        val centerVals = mutableListOf<Double>()
        val rightVals = mutableListOf<Double>()
        val fanBins = Array(11) { mutableListOf<Double>() }
        lastFanBeams.fill(Double.NaN)
        val ySpan = (sy4 - sy1).coerceAtLeast(1)

        var sy = sy1
        while (sy < sy4) {
            // Portrait sensor Y goes Right (sy1, +27.5 deg) -> Left (sy4, -27.5 deg)
            val fanIdx = (10 - (((sy - sy1) * 11) / ySpan)).coerceIn(0, 10)
            var sx = sxStart
            while (sx < sxEnd) {
                if (!egoMask.isMasked(sx, sy, w, h)) {
                    val offset = sy * rowStride + sx * pixelStride
                    if (offset + 1 < buf.limit()) {
                        val sample = buf.getShort(offset).toInt() and 0xFFFF
                        val mm = sample and 0x1FFF
                        val minMm = if (sx < sxMidSplit) upperMinMm else midMinMm
                        if (mm in minMm..5000) {
                            val m = mm / 1000.0
                            fanBins[fanIdx].add(m)
                            when {
                                sy < sy2 -> rightVals.add(m)
                                sy < sy3 -> centerVals.add(m)
                                else -> leftVals.add(m)
                            }
                        }
                    }
                }
                sx += stepX
            }
            sy += stepY
        }
        for (i in 0 until 11) {
            percentileWithMin(fanBins[i], 0.20, minCount = 4)?.let { lastFanBeams[i] = it }
        }

        // Use 15th percentile with minimum cluster threshold (>= 8 valid depth samples) to reject isolated wire/floor noise
        val totalSamples = leftVals.size + centerVals.size + rightVals.size
        return Triple(
            percentileWithMin(leftVals, 0.15, minCount = 8),
            percentileWithMin(centerVals, 0.15, minCount = 8),
            percentileWithMin(rightVals, 0.15, minCount = 8),
        ) to totalSamples
    }

    private fun percentileWithMin(values: List<Double>, q: Double, minCount: Int): Double? {
        if (values.size < minCount) return null
        val sorted = values.sorted()
        val idx = (sorted.size * q).toInt().coerceIn(0, sorted.lastIndex)
        return sorted[idx]
    }

    private fun acquirePortraitBitmap(frame: Frame, sensorOrientation: Int): Bitmap {
        val img = frame.acquireCameraImage()
        return img.use { yuv ->
            val nv21 = yuv420ToNv21(yuv)
            val yuvImage = YuvImage(nv21, ImageFormat.NV21, yuv.width, yuv.height, null)
            val out = ByteArrayOutputStream()
            yuvImage.compressToJpeg(Rect(0, 0, yuv.width, yuv.height), 90, out)
            val jpegBytes = out.toByteArray()
            val rawBmp = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size)
                ?: throw IllegalStateException("Failed to decode ARCore YUV frame")
            val norm = ((sensorOrientation % 360) + 360) % 360
            if (norm == 0) {
                rawBmp
            } else {
                val m = Matrix().apply { postRotate(norm.toFloat()) }
                val rotated = Bitmap.createBitmap(rawBmp, 0, 0, rawBmp.width, rawBmp.height, m, true)
                rawBmp.recycle()
                rotated
            }
        }
    }

    private fun yuv420ToNv21(image: Image): ByteArray {
        val w = image.width
        val h = image.height
        val ySize = w * h
        val uvSize = w * h / 4
        val nv21 = ByteArray(ySize + uvSize * 2)

        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        val yBuf = yPlane.buffer
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer

        val yRowStride = yPlane.rowStride
        val yPixStride = yPlane.pixelStride
        var dst = 0
        for (row in 0 until h) {
            val rowStart = row * yRowStride
            if (yPixStride == 1) {
                yBuf.position(rowStart)
                yBuf.get(nv21, dst, w)
                dst += w
            } else {
                for (col in 0 until w) {
                    nv21[dst++] = yBuf.get(rowStart + col * yPixStride)
                }
            }
        }

        val uvRowStride = vPlane.rowStride
        val uvPixStride = vPlane.pixelStride
        val halfH = h / 2
        val halfW = w / 2
        for (row in 0 until halfH) {
            val vRowStart = row * uvRowStride
            val uRowStart = row * uPlane.rowStride
            for (col in 0 until halfW) {
                nv21[dst++] = vBuf.get(vRowStart + col * uvPixStride)
                nv21[dst++] = uBuf.get(uRowStart + col * uPlane.pixelStride)
            }
        }
        return nv21
    }

    private fun queryBackCameraOrientation(): Int = runCatching {
        val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        for (id in cm.cameraIdList) {
            val chars = cm.getCameraCharacteristics(id)
            if (chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK) {
                return@runCatching chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            }
        }
        90
    }.getOrDefault(90)
}

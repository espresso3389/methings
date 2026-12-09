package jp.espresso3389.methings.device

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationManager
import android.os.CancellationSignal
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

data class SensorSummary(
    val key: String,
    val name: String,
    val vendor: String,
    val type: Int,
)

class SensorController(private val context: Context) {

    private val sensorManager: SensorManager by lazy {
        context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    }

    private val locationManager: LocationManager by lazy {
        context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    }

    // Persistent GAME_ROTATION_VECTOR listener so relative yaw origin NEVER resets between captures!
    private val headingRegistered = AtomicBoolean(false)
    private val latestHeadingYawDeg = AtomicReference<Double?>(null)
    private val headingListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            val r = FloatArray(9)
            SensorManager.getRotationMatrixFromVector(r, event.values)
            // Rear camera points along device -Z -> world horizontal (East=-R[2], North=-R[5])
            var fx = -r[2].toDouble()
            var fy = -r[5].toDouble()
            if (kotlin.math.hypot(fx, fy) < 0.25) {
                // Phone lying nearly flat: fall back to device +Y
                fx = r[1].toDouble()
                fy = r[4].toDouble()
            }
            val rawDeg = Math.toDegrees(kotlin.math.atan2(fx, fy))
            val normDeg = ((rawDeg % 360.0) + 360.0) % 360.0
            latestHeadingYawDeg.set(kotlin.math.round(normDeg * 10.0) / 10.0)
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    private fun ensureHeadingListenerStarted(): Boolean {
        if (headingRegistered.get()) return true
        val sensor = sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
            ?: return false
        if (headingRegistered.compareAndSet(false, true)) {
            sensorManager.registerListener(headingListener, sensor, SensorManager.SENSOR_DELAY_UI)
        }
        return true
    }

    private val namedTypes: Map<String, Pair<Int, String>> = mapOf(
        "accelerometer" to (Sensor.TYPE_ACCELEROMETER to "m/s^2 [x,y,z]"),
        "gyroscope" to (Sensor.TYPE_GYROSCOPE to "rad/s [x,y,z]"),
        "magnetometer" to (Sensor.TYPE_MAGNETIC_FIELD to "uT [x,y,z]"),
        "light" to (Sensor.TYPE_LIGHT to "lux"),
        "pressure" to (Sensor.TYPE_PRESSURE to "hPa"),
        "proximity" to (Sensor.TYPE_PROXIMITY to "cm"),
        "gravity" to (Sensor.TYPE_GRAVITY to "m/s^2 [x,y,z]"),
        "linear_acceleration" to (Sensor.TYPE_LINEAR_ACCELERATION to "m/s^2 [x,y,z]"),
        "rotation_vector" to (Sensor.TYPE_ROTATION_VECTOR to "unitless [x,y,z,w]"),
        "step_counter" to (Sensor.TYPE_STEP_COUNTER to "steps"),
        "ambient_temperature" to (Sensor.TYPE_AMBIENT_TEMPERATURE to "C"),
        "relative_humidity" to (Sensor.TYPE_RELATIVE_HUMIDITY to "%"),
    )

    fun listSensors(): List<SensorSummary> {
        val result = mutableListOf<SensorSummary>()
        for ((key, pair) in namedTypes) {
            val s = sensorManager.getDefaultSensor(pair.first) ?: continue
            result.add(SensorSummary(key, s.name, s.vendor, s.type))
        }
        return result
    }

    suspend fun readSensors(
        requestedKeys: List<String>? = null,
        timeoutMs: Long = 1_500L,
    ): JSONObject = withContext(Dispatchers.IO) {
        val keys = if (requestedKeys.isNullOrEmpty()) {
            listOf("accelerometer", "gyroscope", "magnetometer", "light", "proximity", "pressure", "rotation_vector")
        } else {
            requestedKeys.map { it.trim().lowercase() }
        }

        val targetSensors = mutableListOf<Triple<String, Sensor, String>>()
        for (k in keys) {
            val spec = namedTypes[k] ?: continue
            val sensor = sensorManager.getDefaultSensor(spec.first) ?: continue
            targetSensors.add(Triple(k, sensor, spec.second))
        }

        if (targetSensors.isEmpty()) {
            return@withContext JSONObject().put("readings", JSONObject()).put("note", "No matching sensors available")
        }

        val readings = ConcurrentHashMap<String, JSONObject>()
        val doneDeferred = CompletableDeferred<Unit>()
        val listeners = mutableListOf<SensorEventListener>()

        try {
            for ((key, sensor, unit) in targetSensors) {
                val listener = object : SensorEventListener {
                    override fun onSensorChanged(event: SensorEvent) {
                        if (readings.containsKey(key)) return
                        val vals = JSONArray()
                        for (v in event.values) {
                            vals.put(kotlin.math.round(v * 1000.0) / 1000.0)
                        }
                        readings[key] = JSONObject()
                            .put("values", vals)
                            .put("unit", unit)
                            .put("accuracy", event.accuracy)
                        if (readings.size >= targetSensors.size) {
                            doneDeferred.complete(Unit)
                        }
                    }

                    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
                }
                listeners.add(listener)
                sensorManager.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_GAME)
            }

            withTimeoutOrNull(timeoutMs.coerceIn(200L, 10_000L)) { doneDeferred.await() }
        } finally {
            for (l in listeners) {
                runCatching { sensorManager.unregisterListener(l) }
            }
        }

        val readingsJson = JSONObject()
        for ((k, v) in readings) {
            readingsJson.put(k, v)
        }
        JSONObject()
            .put("count", readings.size)
            .put("readings", readingsJson)
    }

    /**
     * Reads the current continuous horizontal heading (yaw in degrees, 0..360, increasing clockwise / right turn)
     * of the rear camera using a persistent GAME_ROTATION_VECTOR listener (gyro+accel fusion, immune to motor
     * magnetic interference and never resets its 0-degree origin between captures).
     */
    suspend fun readHeadingYawDeg(timeoutMs: Long = 350L): Double? = withContext(Dispatchers.IO) {
        if (!ensureHeadingListenerStarted()) return@withContext null
        latestHeadingYawDeg.get()?.let { return@withContext it }
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            latestHeadingYawDeg.get()?.let { return@withContext it }
            kotlinx.coroutines.delay(25L)
        }
        latestHeadingYawDeg.get()
    }

    @SuppressLint("MissingPermission")
    suspend fun getLocation(timeoutMs: Long = 6_000L): Result<JSONObject> = withContext(Dispatchers.IO) {
        val granted = PermissionHelper.ensurePermissions(
            context,
            listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        )
        if (!granted) {
            return@withContext Result.failure(
                IllegalStateException("Location permission was denied. Grant Location permission in Setup.")
            )
        }

        val provider = when {
            locationManager.isProviderEnabled(LocationManager.FUSED_PROVIDER) -> LocationManager.FUSED_PROVIDER
            locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER) -> LocationManager.GPS_PROVIDER
            locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER) -> LocationManager.NETWORK_PROVIDER
            else -> null
        }

        var loc: Location? = null
        if (provider != null) {
            val deferred = CompletableDeferred<Location?>()
            val cancel = CancellationSignal()
            val exec = Executors.newSingleThreadExecutor()
            try {
                locationManager.getCurrentLocation(provider, cancel, exec) { l ->
                    deferred.complete(l)
                }
                loc = withTimeoutOrNull(timeoutMs.coerceIn(1_000L, 15_000L)) { deferred.await() }
            } catch (_: Exception) {
                // Fall back to lastKnownLocation below
            } finally {
                cancel.cancel()
                exec.shutdown()
            }
        }

        if (loc == null) {
            val candidates = listOf(
                LocationManager.FUSED_PROVIDER,
                LocationManager.GPS_PROVIDER,
                LocationManager.NETWORK_PROVIDER,
                LocationManager.PASSIVE_PROVIDER,
            ).mapNotNull { p -> runCatching { locationManager.getLastKnownLocation(p) }.getOrNull() }
            loc = candidates.maxByOrNull { it.time }
        }

        if (loc == null) {
            return@withContext Result.failure(
                IllegalStateException("Unable to acquire location. Ensure GPS/Location is turned on.")
            )
        }

        val now = System.currentTimeMillis()
        Result.success(
            JSONObject().apply {
                put("latitude", loc.latitude)
                put("longitude", loc.longitude)
                put("accuracy_m", loc.accuracy)
                put("altitude_m", loc.altitude)
                put("speed_mps", loc.speed)
                put("provider", loc.provider ?: "unknown")
                put("age_ms", (now - loc.time).coerceAtLeast(0L))
            }
        )
    }
}

package jp.espresso3389.methings.device

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Base64
import android.util.Size
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.Executors

data class CameraSummary(
    val id: String,
    val lens: String,
    val hasFlash: Boolean,
    val sensorOrientation: Int,
    val maxWidth: Int,
    val maxHeight: Int,
)

data class CapturedPhoto(
    val cameraId: String,
    val lens: String,
    val width: Int,
    val height: Int,
    val jpegBase64: String,
    val savedPath: String,
)

class CameraController(private val context: Context) {

    private val cameraManager: CameraManager by lazy {
        context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    }

    fun listCameras(): List<CameraSummary> {
        return cameraManager.cameraIdList.mapNotNull { id ->
            runCatching {
                val chars = cameraManager.getCameraCharacteristics(id)
                val facing = when (chars.get(CameraCharacteristics.LENS_FACING)) {
                    CameraCharacteristics.LENS_FACING_BACK -> "back"
                    CameraCharacteristics.LENS_FACING_FRONT -> "front"
                    CameraCharacteristics.LENS_FACING_EXTERNAL -> "external"
                    else -> "unknown"
                }
                val flash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                val orient = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
                val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                val sizes = map?.getOutputSizes(ImageFormat.JPEG).orEmpty()
                val best = sizes.maxByOrNull { it.width.toLong() * it.height.toLong() } ?: Size(0, 0)
                CameraSummary(id, facing, flash, orient, best.width, best.height)
            }.getOrNull()
        }
    }

    suspend fun setTorch(enabled: Boolean, cameraId: String? = null): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val targetId = cameraId
                ?: listCameras().firstOrNull { it.lens == "back" && it.hasFlash }?.id
                ?: listCameras().firstOrNull { it.hasFlash }?.id
                ?: throw IllegalStateException("No camera with flash/torch found")
            cameraManager.setTorchMode(targetId, enabled)
            targetId
        }
    }

    @SuppressLint("MissingPermission")
    suspend fun capturePhoto(
        lens: String = "back",
        cameraId: String? = null,
        maxEdge: Int = 1024,
        jpegQuality: Int = 80,
        flash: Boolean = false,
    ): Result<CapturedPhoto> = withContext(Dispatchers.IO) {
        val granted = PermissionHelper.ensurePermissions(context, listOf(Manifest.permission.CAMERA))
        if (!granted) {
            return@withContext Result.failure(
                IllegalStateException("CAMERA permission was denied. Grant Camera permission in Setup.")
            )
        }

        val cameras = listCameras()
        val chosen = if (!cameraId.isNullOrBlank()) {
            cameras.firstOrNull { it.id == cameraId }
        } else {
            cameras.firstOrNull { it.lens.equals(lens, ignoreCase = true) } ?: cameras.firstOrNull()
        } ?: return@withContext Result.failure(IllegalStateException("No matching camera found"))

        val thread = HandlerThread("methings_camera2").apply { start() }
        val handler = Handler(thread.looper)
        val callbackExec = Executors.newSingleThreadExecutor()

        var cameraDevice: CameraDevice? = null
        var captureSession: CameraCaptureSession? = null
        var imageReader: ImageReader? = null

        try {
            val chars = cameraManager.getCameraCharacteristics(chosen.id)
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val jpegSizes = map?.getOutputSizes(ImageFormat.JPEG).orEmpty()
            // Pick a moderate resolution around 1280..1920 for fast, crisp captures
            val chosenSize = jpegSizes
                .filter { maxOf(it.width, it.height) in 800..2048 }
                .minByOrNull { kotlin.math.abs(maxOf(it.width, it.height) - 1280) }
                ?: jpegSizes.minByOrNull { kotlin.math.abs(maxOf(it.width, it.height) - 1280) }
                ?: Size(1280, 720)

            val openDeferred = CompletableDeferred<Result<CameraDevice>>()
            cameraManager.openCamera(
                chosen.id,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        openDeferred.complete(Result.success(camera))
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        camera.close()
                        openDeferred.complete(Result.failure(IllegalStateException("Camera disconnected")))
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        camera.close()
                        openDeferred.complete(Result.failure(IllegalStateException("Camera open error: $error")))
                    }
                },
                handler
            )

            cameraDevice = (withTimeoutOrNull(6_000L) { openDeferred.await() }
                ?: return@withContext Result.failure(IllegalStateException("Timed out opening camera")))
                .getOrElse { return@withContext Result.failure(it) }

            val imageDeferred = CompletableDeferred<ByteArray>()
            imageReader = ImageReader.newInstance(chosenSize.width, chosenSize.height, ImageFormat.JPEG, 2)
            imageReader.setOnImageAvailableListener({ reader ->
                val img = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    val buf = img.planes[0].buffer
                    val bytes = ByteArray(buf.remaining())
                    buf.get(bytes)
                    imageDeferred.complete(bytes)
                } finally {
                    img.close()
                }
            }, handler)

            val sessionDeferred = CompletableDeferred<Result<CameraCaptureSession>>()
            val outputConfig = OutputConfiguration(imageReader.surface)
            val sessionConfig = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                listOf(outputConfig),
                callbackExec,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        sessionDeferred.complete(Result.success(session))
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        sessionDeferred.complete(Result.failure(IllegalStateException("Camera session configure failed")))
                    }
                }
            )
            cameraDevice.createCaptureSession(sessionConfig)

            captureSession = (withTimeoutOrNull(6_000L) { sessionDeferred.await() }
                ?: return@withContext Result.failure(IllegalStateException("Timed out creating capture session")))
                .getOrElse { return@withContext Result.failure(it) }

            // Brief delay for sensor AE/AWB convergence
            delay(350)

            val captureReq = cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(imageReader.surface)
                set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                set(
                    CaptureRequest.CONTROL_AE_MODE,
                    if (flash && chosen.hasFlash) CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH
                    else CaptureRequest.CONTROL_AE_MODE_ON
                )
                set(CaptureRequest.JPEG_QUALITY, jpegQuality.coerceIn(40, 95).toByte())
            }.build()

            captureSession.capture(captureReq, null, handler)

            val rawJpeg = withTimeoutOrNull(8_000L) { imageDeferred.await() }
                ?: return@withContext Result.failure(IllegalStateException("Timed out waiting for photo capture"))

            val decoded = BitmapFactory.decodeByteArray(rawJpeg, 0, rawJpeg.size)
                ?: return@withContext Result.failure(IllegalStateException("Failed to decode captured JPEG"))

            val rotated = rotateIfNeeded(decoded, chosen.sensorOrientation)
            if (rotated !== decoded) decoded.recycle()

            val scaled = scaleDownIfNeeded(rotated, maxEdge.coerceIn(320, 1920))
            if (scaled !== rotated) rotated.recycle()

            val outStream = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(40, 95), outStream)
            val finalBytes = outStream.toByteArray()
            val outW = scaled.width
            val outH = scaled.height
            scaled.recycle()

            val dir = File(context.cacheDir, "captures").apply { mkdirs() }
            val file = File(dir, "cam_${chosen.lens}_${System.currentTimeMillis()}.jpg")
            file.writeBytes(finalBytes)

            Result.success(
                CapturedPhoto(
                    cameraId = chosen.id,
                    lens = chosen.lens,
                    width = outW,
                    height = outH,
                    jpegBase64 = Base64.encodeToString(finalBytes, Base64.NO_WRAP),
                    savedPath = file.absolutePath,
                )
            )
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            runCatching { captureSession?.close() }
            runCatching { cameraDevice?.close() }
            runCatching { imageReader?.close() }
            runCatching { thread.quitSafely() }
            runCatching { callbackExec.shutdown() }
        }
    }

    private fun rotateIfNeeded(src: Bitmap, degrees: Int): Bitmap {
        val norm = ((degrees % 360) + 360) % 360
        if (norm == 0) return src
        val matrix = Matrix().apply { postRotate(norm.toFloat()) }
        return Bitmap.createBitmap(src, 0, 0, src.width, src.height, matrix, true)
    }

    private fun scaleDownIfNeeded(src: Bitmap, maxEdge: Int): Bitmap {
        val maxDim = maxOf(src.width, src.height)
        if (maxDim <= maxEdge) return src
        val ratio = maxEdge.toFloat() / maxDim.toFloat()
        return Bitmap.createScaledBitmap(
            src,
            (src.width * ratio).toInt().coerceAtLeast(1),
            (src.height * ratio).toInt().coerceAtLeast(1),
            true
        )
    }
}

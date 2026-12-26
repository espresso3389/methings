package jp.espresso3389.methings.device

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Base64
import android.util.Size
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import jp.espresso3389.methings.R
import jp.espresso3389.methings.util.SharedFiles
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.round

data class CameraSummary(
    val id: String,
    val lens: String,
    val hasFlash: Boolean,
    val sensorOrientation: Int,
    val maxWidth: Int,
    val maxHeight: Int,
)

data class OcrTextBox(
    val text: String,
    val cx: Double,
    val cy: Double,
    val w: Double,
    val h: Double,
    val zone: String,
)

data class CapturedPhoto(
    val cameraId: String,
    val lens: String,
    val width: Int,
    val height: Int,
    val fullWidth: Int,
    val fullHeight: Int,
    val jpegBase64: String,
    val savedPath: String,
    val ocrTexts: List<OcrTextBox> = emptyList(),
    val motionScore: Double? = null,
    val keyframeId: String? = null,
    val revisitSimilarity: Double? = null,
    val matchedKeyframeId: String? = null,
)

class CameraController(private val context: Context) {

    private data class VisualKeyframe(
        val id: String,
        val frameIndex: Int,
        val normVec: FloatArray,
    )

    private val cameraManager: CameraManager by lazy {
        context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    }

    private val textRecognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    private val lastFullCaptureFile: File
        get() = File(File(context.cacheDir, "captures").apply { mkdirs() }, "last_full.jpg")

    private val lastLumaThumb = AtomicReference<ByteArray?>(null)
    private val keyframeLock = Any()
    private val keyframes = mutableListOf<VisualKeyframe>()
    private var captureCounter = 0

    fun resetVisualMemory(): Int = synchronized(keyframeLock) {
        val cleared = keyframes.size
        keyframes.clear()
        captureCounter = 0
        lastLumaThumb.set(null)
        cleared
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
        runOcr: Boolean = true,
        annotateOcr: Boolean = false,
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
            // Capture at ~1920px so small labels/numbers are sharp for on-device OCR & camera_crop
            val chosenSize = jpegSizes
                .filter { maxOf(it.width, it.height) in 1280..2560 }
                .minByOrNull { kotlin.math.abs(maxOf(it.width, it.height) - 1920) }
                ?: jpegSizes.minByOrNull { kotlin.math.abs(maxOf(it.width, it.height) - 1920) }
                ?: Size(1920, 1080)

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
                set(CaptureRequest.JPEG_QUALITY, 90.toByte())
            }.build()

            captureSession.capture(captureReq, null, handler)

            val rawJpeg = withTimeoutOrNull(8_000L) { imageDeferred.await() }
                ?: return@withContext Result.failure(IllegalStateException("Timed out waiting for photo capture"))

            val decoded = BitmapFactory.decodeByteArray(rawJpeg, 0, rawJpeg.size)
                ?: return@withContext Result.failure(IllegalStateException("Failed to decode captured JPEG"))

            val rotated = rotateIfNeeded(decoded, chosen.sensorOrientation)
            if (rotated !== decoded) decoded.recycle()

            val fullW = rotated.width
            val fullH = rotated.height

            // Save full-res rotated JPEG for subsequent camera_crop zoom calls
            runCatching {
                val fullStream = ByteArrayOutputStream()
                rotated.compress(Bitmap.CompressFormat.JPEG, 92, fullStream)
                lastFullCaptureFile.writeBytes(fullStream.toByteArray())
            }

            // Run fast on-device ML Kit OCR on the full-resolution frame BEFORE downscaling!
            val ocrResults = if (runOcr) runOcrOnBitmap(rotated) else emptyList()

            val scaled = scaleDownIfNeeded(rotated, maxEdge.coerceIn(320, 1920))
            if (scaled !== rotated) rotated.recycle()

            // Fast on-device visual motion score (0.0..1.0) vs previous capture for instant stall/stuck detection
            // + lightweight keyframe place recognition (revisit_similarity via 32x32 zero-mean NCC)
            val motionScore = computeAndStoreMotionScore(scaled)
            val (kfId, revisitSim, matchedKfId) = matchAndStoreKeyframe(scaled)

            val annotated = if (annotateOcr && ocrResults.isNotEmpty()) {
                drawBoxesOnBitmap(scaled, ocrResults.map {
                    AnnotationBox(
                        x = (it.cx - it.w / 2.0).toFloat(),
                        y = (it.cy - it.h / 2.0).toFloat(),
                        w = it.w.toFloat(),
                        h = it.h.toFloat(),
                        label = it.text,
                    )
                }).also { scaled.recycle() }
            } else {
                scaled
            }

            val outStream = ByteArrayOutputStream()
            annotated.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(40, 95), outStream)
            val finalBytes = outStream.toByteArray()
            val outW = annotated.width
            val outH = annotated.height
            annotated.recycle()

            val dir = File(context.cacheDir, "captures").apply { mkdirs() }
            val file = File(dir, "cam_${chosen.lens}_${System.currentTimeMillis()}.jpg")
            file.writeBytes(finalBytes)

            Result.success(
                CapturedPhoto(
                    cameraId = chosen.id,
                    lens = chosen.lens,
                    width = outW,
                    height = outH,
                    fullWidth = fullW,
                    fullHeight = fullH,
                    jpegBase64 = Base64.encodeToString(finalBytes, Base64.NO_WRAP),
                    savedPath = file.absolutePath,
                    ocrTexts = ocrResults,
                    motionScore = motionScore,
                    keyframeId = kfId,
                    revisitSimilarity = revisitSim,
                    matchedKeyframeId = matchedKfId,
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

    /**
     * Processes an already-decoded portrait Bitmap (e.g. live frame from ARCore VIO) through the
     * exact same OCR + motion_score + keyframe revisit_similarity + capture save pipeline as Camera2.
     */
    suspend fun processExternalBitmap(
        srcBitmap: Bitmap,
        lens: String = "back",
        cameraId: String = "arcore",
        maxEdge: Int = 1024,
        jpegQuality: Int = 82,
        runOcr: Boolean = true,
        annotateOcr: Boolean = false,
    ): Result<CapturedPhoto> = withContext(Dispatchers.IO) {
        runCatching {
            try {
                val fullW = srcBitmap.width
                val fullH = srcBitmap.height
                runCatching {
                    val fullStream = ByteArrayOutputStream()
                    srcBitmap.compress(Bitmap.CompressFormat.JPEG, 90, fullStream)
                    lastFullCaptureFile.writeBytes(fullStream.toByteArray())
                }
                val ocrResults = if (runOcr) runOcrOnBitmap(srcBitmap) else emptyList()
                val scaled = scaleDownIfNeeded(srcBitmap, maxEdge.coerceIn(320, 1920))
                val motionScore = computeAndStoreMotionScore(scaled)
                val (kfId, revisitSim, matchedKfId) = matchAndStoreKeyframe(scaled)
                val annotated = if (annotateOcr && ocrResults.isNotEmpty()) {
                    drawBoxesOnBitmap(scaled, ocrResults.map {
                        AnnotationBox(
                            x = (it.cx - it.w / 2.0).toFloat(),
                            y = (it.cy - it.h / 2.0).toFloat(),
                            w = it.w.toFloat(),
                            h = it.h.toFloat(),
                            label = it.text,
                        )
                    })
                } else {
                    scaled
                }
                val outStream = ByteArrayOutputStream()
                annotated.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(40, 95), outStream)
                val finalBytes = outStream.toByteArray()
                val outW = annotated.width
                val outH = annotated.height
                if (annotated !== scaled) annotated.recycle()
                if (scaled !== srcBitmap) scaled.recycle()

                val dir = File(context.cacheDir, "captures").apply { mkdirs() }
                val file = File(dir, "cam_${lens}_${System.currentTimeMillis()}.jpg")
                file.writeBytes(finalBytes)

                CapturedPhoto(
                    cameraId = cameraId,
                    lens = lens,
                    width = outW,
                    height = outH,
                    fullWidth = fullW,
                    fullHeight = fullH,
                    jpegBase64 = Base64.encodeToString(finalBytes, Base64.NO_WRAP),
                    savedPath = file.absolutePath,
                    ocrTexts = ocrResults,
                    motionScore = motionScore,
                    keyframeId = kfId,
                    revisitSimilarity = revisitSim,
                    matchedKeyframeId = matchedKfId,
                )
            } finally {
                srcBitmap.recycle()
            }
        }
    }

    /**
     * Crops a normalized region [x, y, w, h] (0.0..1.0) from the latest full-resolution capture
     * and runs on-device OCR on the zoomed crop for verification of small text/labels.
     */
    suspend fun cropLastPhoto(
        x: Float,
        y: Float,
        w: Float,
        h: Float,
        maxEdge: Int = 1024,
        jpegQuality: Int = 85,
    ): Result<CapturedPhoto> = withContext(Dispatchers.IO) {
        runCatching {
            val f = lastFullCaptureFile
            if (!f.exists()) throw IllegalStateException("No captured photo available yet. Call camera_capture first.")
            val full = BitmapFactory.decodeFile(f.absolutePath)
                ?: throw IllegalStateException("Failed to decode last full-resolution photo")
            try {
                val nx = x.coerceIn(0f, 0.95f)
                val ny = y.coerceIn(0f, 0.95f)
                val nw = w.coerceIn(0.05f, 1f - nx)
                val nh = h.coerceIn(0.05f, 1f - ny)

                val px = (nx * full.width).toInt().coerceIn(0, full.width - 1)
                val py = (ny * full.height).toInt().coerceIn(0, full.height - 1)
                val pw = (nw * full.width).toInt().coerceIn(1, full.width - px)
                val ph = (nh * full.height).toInt().coerceIn(1, full.height - py)

                val cropped = Bitmap.createBitmap(full, px, py, pw, ph)
                try {
                    val ocr = runOcrOnBitmap(cropped)
                    val scaled = scaleDownIfNeeded(cropped, maxEdge.coerceIn(320, 1920))
                    val outStream = ByteArrayOutputStream()
                    scaled.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(50, 95), outStream)
                    val outW = scaled.width
                    val outH = scaled.height
                    if (scaled !== cropped) scaled.recycle()

                    val b64 = Base64.encodeToString(outStream.toByteArray(), Base64.NO_WRAP)
                    CapturedPhoto(
                        cameraId = "crop",
                        lens = "crop",
                        width = outW,
                        height = outH,
                        fullWidth = full.width,
                        fullHeight = full.height,
                        jpegBase64 = b64,
                        savedPath = f.absolutePath,
                        ocrTexts = ocr,
                    )
                } finally {
                    cropped.recycle()
                }
            } finally {
                full.recycle()
            }
        }
    }

    data class AnnotationBox(
        val x: Float,
        val y: Float,
        val w: Float,
        val h: Float,
        val label: String,
    )

    suspend fun annotateLastPhoto(
        boxes: List<AnnotationBox>,
        maxEdge: Int = 1024,
        jpegQuality: Int = 85,
    ): Result<CapturedPhoto> = withContext(Dispatchers.IO) {
        runCatching {
            val f = lastFullCaptureFile
            if (!f.exists()) throw IllegalStateException("No captured photo available yet. Call camera_capture first.")
            val full = BitmapFactory.decodeFile(f.absolutePath)
                ?: throw IllegalStateException("Failed to decode last full-resolution photo")
            try {
                val scaled = scaleDownIfNeeded(full, maxEdge.coerceIn(320, 1920))
                val annotated = drawBoxesOnBitmap(scaled, boxes)
                if (scaled !== full) scaled.recycle()
                try {
                    val outStream = ByteArrayOutputStream()
                    annotated.compress(Bitmap.CompressFormat.JPEG, jpegQuality, outStream)
                    val b64 = Base64.encodeToString(outStream.toByteArray(), Base64.NO_WRAP)
                    CapturedPhoto(
                        cameraId = "annotated",
                        lens = "annotated",
                        width = annotated.width,
                        height = annotated.height,
                        fullWidth = full.width,
                        fullHeight = full.height,
                        jpegBase64 = b64,
                        savedPath = f.absolutePath,
                    )
                } finally {
                    annotated.recycle()
                }
            } finally {
                full.recycle()
            }
        }
    }

    /**
     * Stitches multiple captured photos (e.g. a 360-degree sweep of 4-8 frames) into a single
     * labeled contact-sheet grid JPEG so an LLM can inspect all directions in ONE vision call.
     */
    suspend fun stitchPhotos(
        paths: List<String>,
        labels: List<String> = emptyList(),
        columns: Int = 0,
        maxEdge: Int = 1440,
        jpegQuality: Int = 82,
    ): Result<CapturedPhoto> = withContext(Dispatchers.IO) {
        runCatching {
            val validFiles = paths.take(12).mapIndexedNotNull { idx, rawPath ->
                val f = File(rawPath)
                if (f.exists() && f.isFile) {
                    val label = labels.getOrNull(idx)?.takeIf { it.isNotBlank() } ?: "#${idx + 1}"
                    f to label
                } else null
            }
            if (validFiles.isEmpty()) {
                throw IllegalArgumentException("No valid image files found in paths.")
            }

            val count = validFiles.size
            val cols = if (columns in 1..6) {
                columns.coerceAtMost(count)
            } else {
                when {
                    count <= 2 -> count
                    count <= 4 -> 2
                    count <= 6 -> 3
                    else -> 4
                }
            }
            val rows = (count + cols - 1) / cols

            // Decode first image bounds to preserve aspect ratio of tiles
            val probeOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(validFiles.first().first.absolutePath, probeOpts)
            val srcW = probeOpts.outWidth.coerceAtLeast(1)
            val srcH = probeOpts.outHeight.coerceAtLeast(1)
            val aspect = srcW.toFloat() / srcH.toFloat()

            val clampedMax = maxEdge.coerceIn(640, 2048)
            val pad = 6
            // Fit total width & height within clampedMax while keeping aspect ratio per tile
            var tileW = ((clampedMax - pad * (cols + 1)) / cols).coerceAtLeast(120)
            var tileH = (tileW / aspect).toInt().coerceAtLeast(120)
            val totalHGuess = rows * tileH + pad * (rows + 1)
            if (totalHGuess > clampedMax) {
                tileH = ((clampedMax - pad * (rows + 1)) / rows).coerceAtLeast(120)
                tileW = (tileH * aspect).toInt().coerceAtLeast(120)
            }

            val outW = cols * tileW + pad * (cols + 1)
            val outH = rows * tileH + pad * (rows + 1)

            val sheet = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(sheet)
                canvas.drawColor(Color.parseColor("#0B0E14"))

                val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.parseColor("#334155")
                    style = Paint.Style.STROKE
                    strokeWidth = 2f
                }
                val badgeBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.argb(215, 9, 11, 15)
                    style = Paint.Style.FILL
                }
                val badgeText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.parseColor("#38BDF8")
                    textSize = (tileW / 8.5f).coerceIn(18f, 34f)
                    isFakeBoldText = true
                }

                for ((index, pair) in validFiles.withIndex()) {
                    val (file, label) = pair
                    val r = index / cols
                    val c = index % cols
                    val left = pad + c * (tileW + pad)
                    val top = pad + r * (tileH + pad)
                    val dstRect = RectF(left.toFloat(), top.toFloat(), (left + tileW).toFloat(), (top + tileH).toFloat())

                    // Subsample during decode to keep RAM low
                    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(file.absolutePath, opts)
                    var sample = 1
                    while (opts.outWidth / (sample * 2) >= tileW && opts.outHeight / (sample * 2) >= tileH) {
                        sample *= 2
                    }
                    val bmp = BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
                    if (bmp != null) {
                        try {
                            canvas.drawBitmap(bmp, null, dstRect, null)
                        } finally {
                            bmp.recycle()
                        }
                    }
                    canvas.drawRect(dstRect, borderPaint)

                    // Draw high-contrast tile label badge at top-left
                    val tw = badgeText.measureText(label)
                    val th = badgeText.textSize
                    val badgeRect = RectF(left + 4f, top + 4f, left + tw + 18f, top + th + 14f)
                    canvas.drawRoundRect(badgeRect, 6f, 6f, badgeBg)
                    canvas.drawText(label, left + 11f, top + th + 6f, badgeText)
                }

                val outStream = ByteArrayOutputStream()
                sheet.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(50, 95), outStream)
                val finalBytes = outStream.toByteArray()

                val dir = File(context.cacheDir, "captures").apply { mkdirs() }
                val outFile = File(dir, "stitch_${System.currentTimeMillis()}.jpg")
                outFile.writeBytes(finalBytes)

                CapturedPhoto(
                    cameraId = "stitch",
                    lens = "stitch",
                    width = outW,
                    height = outH,
                    fullWidth = outW,
                    fullHeight = outH,
                    jpegBase64 = Base64.encodeToString(finalBytes, Base64.NO_WRAP),
                    savedPath = outFile.absolutePath,
                )
            } finally {
                sheet.recycle()
            }
        }
    }

    /**
     * Composes a side-by-side comparison JPEG of a user-provided [TARGET REFERENCE] image
     * and the current [LIVE CAMERA] frame so any vision LLM can directly match arbitrary toys/objects
     * without relying solely on text descriptions.
     */
    fun composeSideBySideComparison(refBase64: String, liveBase64: String, targetHeight: Int = 640): String? {
        val refBytes = runCatching { Base64.decode(refBase64, Base64.DEFAULT) }.getOrNull() ?: return null
        val liveBytes = runCatching { Base64.decode(liveBase64, Base64.DEFAULT) }.getOrNull() ?: return null
        val refBmp = BitmapFactory.decodeByteArray(refBytes, 0, refBytes.size) ?: return null
        val liveBmp = BitmapFactory.decodeByteArray(liveBytes, 0, liveBytes.size) ?: run {
            refBmp.recycle()
            return null
        }
        return try {
            val h = targetHeight.coerceIn(320, 960)
            val refW = (refBmp.width.toFloat() * h / refBmp.height.coerceAtLeast(1)).toInt().coerceIn(200, 900)
            val liveW = (liveBmp.width.toFloat() * h / liveBmp.height.coerceAtLeast(1)).toInt().coerceIn(200, 900)
            val pad = 10
            val outW = refW + liveW + pad * 3
            val outH = h + pad * 2

            val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(out)
                canvas.drawColor(Color.parseColor("#0B0E14"))

                val refRect = RectF(pad.toFloat(), pad.toFloat(), (pad + refW).toFloat(), (pad + h).toFloat())
                val liveRect = RectF((pad * 2 + refW).toFloat(), pad.toFloat(), (pad * 2 + refW + liveW).toFloat(), (pad + h).toFloat())
                canvas.drawBitmap(refBmp, null, refRect, null)
                canvas.drawBitmap(liveBmp, null, liveRect, null)

                val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(220, 9, 11, 15) }
                val refLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.parseColor("#F59E0B")
                    textSize = 24f
                    isFakeBoldText = true
                }
                val liveLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.parseColor("#38BDF8")
                    textSize = 24f
                    isFakeBoldText = true
                }

                fun drawTag(rect: RectF, text: String, paint: Paint) {
                    val tw = paint.measureText(text)
                    val th = paint.textSize
                    canvas.drawRoundRect(RectF(rect.left + 6f, rect.top + 6f, rect.left + tw + 24f, rect.top + th + 18f), 6f, 6f, bgPaint)
                    canvas.drawText(text, rect.left + 15f, rect.top + th + 8f, paint)
                }
                drawTag(refRect, "TARGET REFERENCE", refLabelPaint)
                drawTag(liveRect, "LIVE CAMERA", liveLabelPaint)

                val outStream = ByteArrayOutputStream()
                out.compress(Bitmap.CompressFormat.JPEG, 85, outStream)
                Base64.encodeToString(outStream.toByteArray(), Base64.NO_WRAP)
            } finally {
                out.recycle()
            }
        } finally {
            refBmp.recycle()
            liveBmp.recycle()
        }
    }

    private fun drawBoxesOnBitmap(src: Bitmap, boxes: List<AnnotationBox>): Bitmap {
        val out = src.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(out)
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#38BDF8")
            style = Paint.Style.STROKE
            strokeWidth = (maxOf(out.width, out.height) / 220f).coerceAtLeast(3f)
        }
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(200, 9, 11, 15)
            style = Paint.Style.FILL
        }
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#34D399")
            textSize = (maxOf(out.width, out.height) / 36f).coerceAtLeast(20f)
            isFakeBoldText = true
        }
        for (b in boxes) {
            val left = (b.x.coerceIn(0f, 1f)) * out.width
            val top = (b.y.coerceIn(0f, 1f)) * out.height
            val right = ((b.x + b.w).coerceIn(0f, 1f)) * out.width
            val bottom = ((b.y + b.h).coerceIn(0f, 1f)) * out.height
            canvas.drawRect(RectF(left, top, right, bottom), strokePaint)
            if (b.label.isNotBlank()) {
                val tw = textPaint.measureText(b.label)
                val th = textPaint.textSize
                val labelTop = (top - th - 10f).coerceAtLeast(0f)
                canvas.drawRect(RectF(left, labelTop, left + tw + 14f, labelTop + th + 10f), bgPaint)
                canvas.drawText(b.label, left + 7f, labelTop + th + 2f, textPaint)
            }
        }
        return out
    }

    private suspend fun runOcrOnBitmap(bitmap: Bitmap): List<OcrTextBox> {
        val deferred = CompletableDeferred<List<OcrTextBox>>()
        val input = InputImage.fromBitmap(bitmap, 0)
        val imgW = bitmap.width.toDouble().coerceAtLeast(1.0)
        val imgH = bitmap.height.toDouble().coerceAtLeast(1.0)

        textRecognizer.process(input)
            .addOnSuccessListener { visionText ->
                val out = mutableListOf<OcrTextBox>()
                for (block in visionText.textBlocks) {
                    for (line in block.lines) {
                        val txt = line.text.trim()
                        val box = line.boundingBox ?: continue
                        if (txt.isEmpty()) continue
                        val cx = round(((box.left + box.right) / 2.0 / imgW) * 1000.0) / 1000.0
                        val cy = round(((box.top + box.bottom) / 2.0 / imgH) * 1000.0) / 1000.0
                        val bw = round((box.width() / imgW) * 1000.0) / 1000.0
                        val bh = round((box.height() / imgH) * 1000.0) / 1000.0
                        val zone = when {
                            cx < 0.36 -> "left"
                            cx > 0.64 -> "right"
                            else -> "center"
                        }
                        out.add(OcrTextBox(txt, cx, cy, bw, bh, zone))
                    }
                }
                deferred.complete(out.take(40))
            }
            .addOnFailureListener {
                deferred.complete(emptyList())
            }

        return withTimeoutOrNull(3_000L) { deferred.await() } ?: emptyList()
    }

    private fun rotateIfNeeded(src: Bitmap, degrees: Int): Bitmap {
        val norm = ((degrees % 360) + 360) % 360
        if (norm == 0) return src
        val matrix = Matrix().apply { postRotate(norm.toFloat()) }
        return Bitmap.createBitmap(src, 0, 0, src.width, src.height, matrix, true)
    }

    private fun computeAndStoreMotionScore(src: Bitmap): Double? {
        val thumbSize = 64
        val small = Bitmap.createScaledBitmap(src, thumbSize, thumbSize, true)
        return try {
            val pixels = IntArray(thumbSize * thumbSize)
            small.getPixels(pixels, 0, thumbSize, 0, 0, thumbSize, thumbSize)
            val luma = ByteArray(pixels.size)
            for (i in pixels.indices) {
                val p = pixels[i]
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                luma[i] = ((r * 77 + g * 150 + b * 29) shr 8).toByte()
            }
            val prev = lastLumaThumb.getAndSet(luma)
            if (prev == null || prev.size != luma.size) {
                null
            } else {
                var diffSum = 0L
                for (i in luma.indices) {
                    diffSum += abs((luma[i].toInt() and 0xFF) - (prev[i].toInt() and 0xFF))
                }
                val mad = diffSum.toDouble() / (luma.size * 255.0)
                round(mad * 10_000.0) / 10_000.0
            }
        } finally {
            if (small !== src) small.recycle()
        }
    }

    private fun matchAndStoreKeyframe(src: Bitmap): Triple<String, Double?, String?> {
        val dim = 32
        val small = Bitmap.createScaledBitmap(src, dim, dim, true)
        val vec = try {
            val pixels = IntArray(dim * dim)
            small.getPixels(pixels, 0, dim, 0, 0, dim, dim)
            val raw = FloatArray(pixels.size)
            var mean = 0.0
            for (i in pixels.indices) {
                val p = pixels[i]
                val luma = (((p shr 16) and 0xFF) * 0.299 + ((p shr 8) and 0xFF) * 0.587 + (p and 0xFF) * 0.114)
                raw[i] = luma.toFloat()
                mean += luma
            }
            mean /= pixels.size
            var normSq = 0.0
            for (i in raw.indices) {
                val v = raw[i] - mean.toFloat()
                raw[i] = v
                normSq += (v * v).toDouble()
            }
            val invNorm = if (normSq > 1e-6) (1.0 / kotlin.math.sqrt(normSq)).toFloat() else 0f
            for (i in raw.indices) raw[i] *= invNorm
            raw
        } finally {
            if (small !== src) small.recycle()
        }

        return synchronized(keyframeLock) {
            captureCounter++
            val idx = captureCounter
            var bestSim = -1.0
            var bestId: String? = null
            // Exclude the most recent 2 captures so normal sequential overlap isn't flagged as a revisit
            for (kf in keyframes) {
                if (idx - kf.frameIndex <= 2) continue
                var dot = 0.0
                val kv = kf.normVec
                for (i in vec.indices) dot += (vec[i] * kv[i]).toDouble()
                if (dot > bestSim) {
                    bestSim = dot
                    bestId = kf.id
                }
            }
            val clampedSim = if (bestId != null) {
                round(bestSim.coerceIn(0.0, 1.0) * 1000.0) / 1000.0
            } else null

            // Store novel views as keyframes (up to 80 in memory)
            val newId = "kf_$idx"
            if (clampedSim == null || clampedSim < 0.82) {
                keyframes.add(VisualKeyframe(newId, idx, vec))
                if (keyframes.size > 80) keyframes.removeAt(0)
            }
            Triple(bestId?.takeIf { (clampedSim ?: 0.0) >= 0.82 } ?: newId, clampedSim, bestId)
        }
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

    data class RecordedVideo(
        val file: File,
        val filename: String,
        val url: String,
        val mimeType: String,
        val durationSec: Int,
        val width: Int,
        val height: Int,
        val lens: String,
        val hasAudio: Boolean,
        val sizeBytes: Long,
    )

    @SuppressLint("MissingPermission")
    suspend fun recordVideo(
        lens: String = "back",
        durationSec: Int = 5,
        resolution: String = "720p",
        withAudio: Boolean = true,
    ): Result<RecordedVideo> = withContext(Dispatchers.IO) {
        val camGranted = PermissionHelper.ensurePermissions(context, listOf(Manifest.permission.CAMERA))
        if (!camGranted) {
            return@withContext Result.failure(
                IllegalStateException("CAMERA permission was denied. Grant Camera permission in Setup.")
            )
        }
        val clampedSec = durationSec.coerceIn(1, 60)
        val audioGranted = withAudio && ContextCompat.checkSelfPermission(
            context, Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        val cameras = listCameras()
        val chosen = cameras.firstOrNull { it.lens.equals(lens, ignoreCase = true) } ?: cameras.firstOrNull()
            ?: return@withContext Result.failure(IllegalStateException("No matching camera found"))

        val targetHeight = when (resolution.lowercase()) {
            "1080p", "fhd" -> 1080
            "480p", "sd" -> 480
            else -> 720
        }
        val chars = cameraManager.getCameraCharacteristics(chosen.id)
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val videoSizes = map?.getOutputSizes(MediaRecorder::class.java).orEmpty()
        val chosenSize = videoSizes
            .filter { it.width <= 1920 && it.height <= 1080 }
            .minByOrNull { abs(minOf(it.width, it.height) - targetHeight) + abs(maxOf(it.width, it.height) - (targetHeight * 16 / 9)) }
            ?: Size(1280, 720)

        val dir = SharedFiles(context).dir()
        val filename = "video_${System.currentTimeMillis()}.mp4"
        val outFile = File(dir, filename)

        val notifMgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val chId = "methings_video_recording"
        val notifId = 4100
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && notifMgr.getNotificationChannel(chId) == null) {
                notifMgr.createNotificationChannel(
                    NotificationChannel(chId, "Video Recording Indicator", NotificationManager.IMPORTANCE_LOW)
                )
            }
            val n = NotificationCompat.Builder(context, chId)
                .setSmallIcon(android.R.drawable.presence_video_online)
                .setContentTitle("me.things")
                .setContentText("Recording video (${clampedSec}s, ${chosen.lens})...")
                .setOngoing(true)
                .setSilent(true)
                .build()
            notifMgr.notify(notifId, n)
        }

        val thread = HandlerThread("methings_video2").apply { start() }
        val handler = Handler(thread.looper)
        val callbackExec = Executors.newSingleThreadExecutor()
        var cameraDevice: CameraDevice? = null
        var captureSession: CameraCaptureSession? = null
        var recorder: MediaRecorder? = null
        var started = false

        try {
            @Suppress("DEPRECATION")
            val r = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(context) else MediaRecorder()
            recorder = r
            if (audioGranted) r.setAudioSource(MediaRecorder.AudioSource.MIC)
            r.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setOutputFile(outFile.absolutePath)
            r.setVideoEncodingBitRate(if (targetHeight >= 1080) 6_000_000 else if (targetHeight >= 720) 3_500_000 else 1_500_000)
            r.setVideoFrameRate(30)
            r.setVideoSize(chosenSize.width, chosenSize.height)
            r.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            if (audioGranted) {
                r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                r.setAudioSamplingRate(44100)
                r.setAudioEncodingBitRate(96000)
                r.setAudioChannels(1)
            }
            r.setOrientationHint(chosen.sensorOrientation)
            r.prepare()

            val openDeferred = CompletableDeferred<Result<CameraDevice>>()
            cameraManager.openCamera(
                chosen.id,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) { openDeferred.complete(Result.success(camera)) }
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

            val recSurface = r.surface
            val sessionDeferred = CompletableDeferred<Result<CameraCaptureSession>>()
            val sessionConfig = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                listOf(OutputConfiguration(recSurface)),
                callbackExec,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        sessionDeferred.complete(Result.success(session))
                    }
                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        sessionDeferred.complete(Result.failure(IllegalStateException("Camera video session configure failed")))
                    }
                }
            )
            cameraDevice.createCaptureSession(sessionConfig)
            captureSession = (withTimeoutOrNull(6_000L) { sessionDeferred.await() }
                ?: return@withContext Result.failure(IllegalStateException("Timed out configuring video session")))
                .getOrElse { return@withContext Result.failure(it) }

            val reqBuilder = cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                addTarget(recSurface)
                set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            }
            captureSession.setRepeatingRequest(reqBuilder.build(), null, handler)
            r.start()
            started = true
            delay(clampedSec * 1000L)

            runCatching { captureSession.stopRepeating() }
            runCatching { captureSession.abortCaptures() }
            r.stop()
            started = false
            val size = outFile.length()
            if (size <= 0L) {
                return@withContext Result.failure(IllegalStateException("Video recording produced an empty file"))
            }
            Result.success(
                RecordedVideo(
                    file = outFile,
                    filename = filename,
                    url = "/files/$filename",
                    mimeType = "video/mp4",
                    durationSec = clampedSec,
                    width = chosenSize.width,
                    height = chosenSize.height,
                    lens = chosen.lens,
                    hasAudio = audioGranted,
                    sizeBytes = size,
                )
            )
        } catch (e: Exception) {
            if (started) runCatching { recorder?.stop() }
            runCatching { outFile.delete() }
            Result.failure(e)
        } finally {
            runCatching { captureSession?.close() }
            runCatching { cameraDevice?.close() }
            runCatching { recorder?.reset() }
            runCatching { recorder?.release() }
            runCatching { notifMgr.cancel(notifId) }
            runCatching { thread.quitSafely() }
            runCatching { callbackExec.shutdown() }
        }
    }
}

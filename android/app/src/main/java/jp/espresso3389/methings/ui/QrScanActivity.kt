package jp.espresso3389.methings.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Surface
import android.view.TextureView
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight offline Camera2 + ZXing QR code scanner for instant device-to-device pairing.
 */
class QrScanActivity : ComponentActivity() {

    companion object {
        const val EXTRA_QR_TEXT = "qr_text"
    }

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var textureViewRef: TextureView? = null
    private val finished = AtomicBoolean(false)
    private var lastDecodeMs = 0L
    private val statusMsg = mutableStateOf("相手の me.me ペアリング QR を枠内に映してください")

    private val requestCamPerm =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                val tv = textureViewRef
                if (tv != null && tv.isAvailable) {
                    openCamera(tv)
                }
            } else {
                statusMsg.value = "カメラ権限が必要です"
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black)
            ) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        TextureView(ctx).also { tv ->
                            textureViewRef = tv
                            tv.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                                    ensureCameraPermissionAndOpen(tv)
                                }
                                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
                                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                                    closeCamera()
                                    return true
                                }
                                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
                            }
                        }
                    }
                )

                // Viewfinder frame
                Box(
                    modifier = Modifier
                        .size(250.dp)
                        .align(Alignment.Center)
                        .border(2.5.dp, Color(0xFF22D3EE), RoundedCornerShape(18.dp))
                )

                Column(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .statusBarsPadding()
                        .padding(top = 24.dp, start = 20.dp, end = 20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = "me.me QR スキャン",
                        color = Color.White,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = statusMsg.value,
                        color = Color(0xFFCBD5E1),
                        fontSize = 13.sp,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }

                Column(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .navigationBarsPadding()
                        .padding(bottom = 28.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Button(
                        onClick = {
                            setResult(RESULT_CANCELED)
                            finish()
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xCC1E293B),
                            contentColor = Color.White,
                        ),
                    ) {
                        Text("キャンセル")
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        startBackgroundThread()
        val tv = textureViewRef
        if (tv != null && tv.isAvailable && cameraDevice == null) {
            ensureCameraPermissionAndOpen(tv)
        }
    }

    override fun onPause() {
        closeCamera()
        stopBackgroundThread()
        super.onPause()
    }

    private fun startBackgroundThread() {
        if (cameraThread != null) return
        val ht = HandlerThread("methings-qr-cam").apply { start() }
        cameraThread = ht
        cameraHandler = Handler(ht.looper)
    }

    private fun stopBackgroundThread() {
        val ht = cameraThread ?: return
        ht.quitSafely()
        runCatching { ht.join(1000L) }
        cameraThread = null
        cameraHandler = null
    }

    private fun ensureCameraPermissionAndOpen(tv: TextureView) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            openCamera(tv)
        } else {
            requestCamPerm.launch(Manifest.permission.CAMERA)
        }
    }

    @SuppressLint("MissingPermission")
    private fun openCamera(tv: TextureView) {
        if (cameraDevice != null || finished.get()) return
        val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val camId = cm.cameraIdList.firstOrNull { id ->
            cm.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        } ?: cm.cameraIdList.firstOrNull() ?: return

        val chars = cm.getCameraCharacteristics(camId)
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return
        val previewSize = chooseSize(map.getOutputSizes(SurfaceTexture::class.java), 1280, 720)
        val yuvSize = chooseSize(map.getOutputSizes(ImageFormat.YUV_420_888), 960, 720)

        val reader = ImageReader.newInstance(yuvSize.width, yuvSize.height, ImageFormat.YUV_420_888, 2)
        val qrReader = QRCodeReader()
        val hints = mapOf(DecodeHintType.TRY_HARDER to true)

        reader.setOnImageAvailableListener({ r ->
            val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                val now = System.currentTimeMillis()
                if (finished.get() || now - lastDecodeMs < 180L) return@setOnImageAvailableListener
                lastDecodeMs = now
                val w = img.width
                val h = img.height
                val plane = img.planes[0]
                val buf = plane.buffer
                val rowStride = plane.rowStride
                val yData = ByteArray(w * h)
                if (rowStride == w) {
                    buf.get(yData, 0, w * h)
                } else {
                    for (row in 0 until h) {
                        buf.position(row * rowStride)
                        buf.get(yData, row * w, w)
                    }
                }
                val source = PlanarYUVLuminanceSource(yData, w, h, 0, 0, w, h, false)
                val decoded = runCatching {
                    qrReader.decode(BinaryBitmap(HybridBinarizer(source)), hints).text
                }.getOrNull()
                if (!decoded.isNullOrBlank()) {
                    if (decoded.contains("https://methings.org/m/pair")) {
                        if (finished.compareAndSet(false, true)) {
                            runOnUiThread {
                                setResult(RESULT_OK, Intent().putExtra(EXTRA_QR_TEXT, decoded))
                                finish()
                            }
                        }
                    } else {
                        runOnUiThread {
                            statusMsg.value = "me.me のペアリング QR ではありません"
                        }
                    }
                }
            } finally {
                img.close()
            }
        }, cameraHandler)
        imageReader = reader

        runCatching {
            cm.openCamera(camId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice = camera
                    val st = tv.surfaceTexture ?: return
                    st.setDefaultBufferSize(previewSize.width, previewSize.height)
                    val previewSurface = Surface(st)
                    val readerSurface = reader.surface
                    val reqBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                        addTarget(previewSurface)
                        addTarget(readerSurface)
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                    }
                    @Suppress("DEPRECATION")
                    camera.createCaptureSession(
                        listOf(previewSurface, readerSurface),
                        object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(session: CameraCaptureSession) {
                                captureSession = session
                                runCatching {
                                    session.setRepeatingRequest(reqBuilder.build(), null, cameraHandler)
                                }
                            }
                            override fun onConfigureFailed(session: CameraCaptureSession) {}
                        },
                        cameraHandler,
                    )
                }
                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    cameraDevice = null
                }
                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    cameraDevice = null
                }
            }, cameraHandler)
        }.onFailure {
            runOnUiThread { statusMsg.value = "カメラを起動できません: ${it.message}" }
        }
    }

    private fun chooseSize(choices: Array<Size>?, maxW: Int, maxH: Int): Size {
        val list = choices?.toList().orEmpty()
        return list
            .filter { it.width <= maxW && it.height <= maxH && it.width >= 480 }
            .maxByOrNull { it.width * it.height }
            ?: list.minByOrNull { it.width * it.height }
            ?: Size(640, 480)
    }

    private fun closeCamera() {
        runCatching { captureSession?.close() }
        captureSession = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null
        runCatching { imageReader?.close() }
        imageReader = null
    }
}

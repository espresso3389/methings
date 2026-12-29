package jp.espresso3389.methings.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Color as AndroidColor
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import android.util.Log
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import jp.espresso3389.methings.MethingsApp
import jp.espresso3389.methings.body.BatteryHint
import jp.espresso3389.methings.move.Move
import jp.espresso3389.methings.device.AppFocusBrowserHelper
import jp.espresso3389.methings.device.awaitAdbRecovery
import jp.espresso3389.methings.service.AgentForegroundService
import jp.espresso3389.methings.service.TermuxBootstrapManager
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    companion object {
        const val EXTRA_OPEN_SESSION_ID = "methings_open_session_id"
        private const val PREF_KEEP_SCREEN_ON = "keep_screen_on"
    }

    private var fileChooserCallback: ValueCallback<Array<Uri>>? = null
    private var webViewRef: WebView? = null
    private var adbRecovery: Job? = null
    @Volatile private var pendingPairUri: String? = null
    private val immersiveFullscreen = mutableStateOf(false)
    private val uiPrefs by lazy { getSharedPreferences("methings_ui_prefs", Context.MODE_PRIVATE) }
    private val keepScreenOn = mutableStateOf(false)

    private fun applyImmersiveSystemBars(enabled: Boolean) {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        if (enabled) {
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    private val requestRuntimePermissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            (application as? MethingsApp)?.termuxBootstrap?.refreshStatus()
        }

    private val openDocumentLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            val cb = fileChooserCallback
            fileChooserCallback = null
            if (uri != null) {
                cb?.onReceiveValue(arrayOf(uri))
            } else {
                cb?.onReceiveValue(null)
            }
        }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Move.asleep) {
            // Links belong to the app that is awake. Attached USB devices must not bring up a screen here.
            if (intent?.action == Intent.ACTION_VIEW) Move.openOther(this, intent)
            else if (intent?.action != UsbManager.ACTION_USB_DEVICE_ATTACHED) startActivity(Intent(this, MoveActivity::class.java))
            finish() // Android goes straight to onDestroy, so nothing else here runs.
            return
        }
        keepScreenOn.value = uiPrefs.getBoolean(PREF_KEEP_SCREEN_ON, false)
        AppFocusBrowserHelper.onActivityCreated(this)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(AndroidColor.parseColor("#16161A")),
            navigationBarStyle = SystemBarStyle.dark(AndroidColor.parseColor("#111115")),
        )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            requestRuntimePermissions.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
        }
        AgentForegroundService.start(this)
        handleIncomingPairIntent(intent)
        handleIncomingSessionIntent(intent)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val wv = webViewRef
                if (wv == null) {
                    moveTaskToBack(true)
                    return
                }
                wv.evaluateJavascript("(function(){try{return !!(window.__handleAndroidBack&&window.__handleAndroidBack());}catch(e){return false;}})()") { res ->
                    if (res != "true") {
                        moveTaskToBack(true)
                    }
                }
            }
        })

        val app = application as MethingsApp
        setContent {
            val isRunning by app.agentRunner.isRunning.collectAsState()
            val anyRunning by app.agentRunner.anyRunning.collectAsState()
            val arState by app.toolRegistry.arCoreSlam.liveState.collectAsState()
            val isImmersive = immersiveFullscreen.value
            val keepAwake = isRunning || anyRunning || arState.running || isImmersive || keepScreenOn.value
            val rootView = LocalView.current
            DisposableEffect(rootView, keepAwake) {
                rootView.keepScreenOn = keepAwake
                onDispose { rootView.keepScreenOn = false }
            }

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0xFF0E0E10))
                    .let { if (isImmersive) it else it.statusBarsPadding().navigationBarsPadding() }
                    .imePadding()
            ) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        WebView.setWebContentsDebuggingEnabled(true)
                        WebView(ctx).apply {
                            layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT,
                            )
                            setBackgroundColor(AndroidColor.parseColor("#0E0E10"))
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.allowFileAccess = false
                            settings.cacheMode = WebSettings.LOAD_NO_CACHE
                            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                            webViewClient = object : WebViewClient() {
                                @Suppress("OVERRIDE_DEPRECATION")
                                override fun onReceivedError(
                                    view: WebView?,
                                    errorCode: Int,
                                    description: String?,
                                    failingUrl: String?,
                                ) {
                                    Log.w("MethingsWebView", "onReceivedError $errorCode $description url=$failingUrl")
                                    if (failingUrl?.startsWith("http://127.0.0.1:33390") == true) {
                                        view?.postDelayed({ view.loadUrl("http://127.0.0.1:33390/") }, 350L)
                                    }
                                }
                            }
                            webChromeClient = object : WebChromeClient() {
                                override fun onConsoleMessage(msg: ConsoleMessage?): Boolean {
                                    if (msg != null) {
                                        Log.i("MethingsWebView", "JS[${msg.messageLevel()}]: ${msg.message()} (${msg.lineNumber()})")
                                    }
                                    return super.onConsoleMessage(msg)
                                }
                                override fun onShowFileChooser(
                                    webView: WebView?,
                                    filePathCallback: ValueCallback<Array<Uri>>?,
                                    fileChooserParams: FileChooserParams?,
                                ): Boolean {
                                    fileChooserCallback?.onReceiveValue(null)
                                    fileChooserCallback = filePathCallback
                                    openDocumentLauncher.launch(arrayOf("*/*"))
                                    return true
                                }
                            }
                            addJavascriptInterface(MethingsJsBridge(app), "MethingsBridge")
                            setDownloadListener { url, _, contentDisposition, mimeType, _ ->
                                val fn = android.webkit.URLUtil.guessFileName(url, contentDisposition, mimeType)
                                saveLocalUrlToDownloads(url, fn, mimeType ?: "application/octet-stream")
                            }
                            webViewRef = this
                            postDelayed({ loadUrl("http://127.0.0.1:33390/") }, 200L)
                        }
                    },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingPairIntent(intent)
        handleIncomingSessionIntent(intent)
    }

    private fun handleIncomingSessionIntent(intent: Intent?) {
        val targetSid = intent?.getStringExtra(EXTRA_OPEN_SESSION_ID)?.trim().orEmpty()
        if (targetSid.isEmpty()) return
        intent?.removeExtra(EXTRA_OPEN_SESSION_ID)
        val app = application as? MethingsApp ?: return
        if (app.agentRunner.switchSession(targetSid)) {
            val wv = webViewRef ?: return
            wv.post {
                wv.evaluateJavascript("(function(){try{if(typeof pollOnce==='function')pollOnce();}catch(e){}})()", null)
            }
        }
    }

    private fun handleIncomingPairIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_VIEW) return
        val raw = intent.dataString?.trim().orEmpty()
        if (raw.isEmpty()) return
        if (!raw.contains("https://methings.org/m/pair")) return
        pendingPairUri = raw
        val wv = webViewRef ?: return
        val quoted = org.json.JSONObject.quote(raw)
        wv.post {
            wv.evaluateJavascript(
                "(function(){try{if(window.__onPeerQrScanned){window.__onPeerQrScanned($quoted);return 'ok';}}catch(e){}return '';})()",
            ) { res ->
                if (res == "\"ok\"") {
                    pendingPairUri = null
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        AppFocusBrowserHelper.onActivityResumed(this)
        if (immersiveFullscreen.value) {
            applyImmersiveSystemBars(true)
        }
        adbRecovery?.cancel()
        adbRecovery = null
        (application as MethingsApp).toolRegistry.voice.attach(this)
        (application as? MethingsApp)?.termuxBootstrap?.let {
            it.refreshStatus()
            it.syncRealCliStates(force = false)
            it.checkCliUpdatesIfDue(force = false)
        }
        (application as? MethingsApp)?.githubIssueWatcher?.onAppForeground()
    }

    override fun onPause() {
        AppFocusBrowserHelper.onActivityPaused(this)
        (application as MethingsApp).toolRegistry.voice.detach(this)
        super.onPause()
    }

    override fun onDestroy() {
        AppFocusBrowserHelper.onActivityDestroyed(this)
        webViewRef?.destroy()
        webViewRef = null
        super.onDestroy()
    }

    inner class MethingsJsBridge(private val app: MethingsApp) {

        @JavascriptInterface
        fun openAccessibilitySettings() = runOnUiThread {
            runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        }

        @JavascriptInterface
        fun openNotificationListenerSettings() = runOnUiThread {
            runCatching { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
        }

        @JavascriptInterface
        fun requestCameraPermission() = runOnUiThread {
            requestRuntimePermissions.launch(arrayOf(Manifest.permission.CAMERA))
        }

        @JavascriptInterface
        fun requestMicrophonePermission() = runOnUiThread {
            requestRuntimePermissions.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
        }

        @JavascriptInterface
        fun requestBluetoothPermission() = runOnUiThread {
            val perms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
            } else {
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
            }
            requestRuntimePermissions.launch(perms)
        }

        @JavascriptInterface
        fun requestMediaImagesPermission() = runOnUiThread {
            val perm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                Manifest.permission.READ_MEDIA_IMAGES
            } else {
                Manifest.permission.READ_EXTERNAL_STORAGE
            }
            requestRuntimePermissions.launch(arrayOf(perm))
        }

        @JavascriptInterface
        fun requestLocationPermission() = runOnUiThread {
            requestRuntimePermissions.launch(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                )
            )
        }

        @JavascriptInterface
        fun openBackup() = runOnUiThread {
            startActivity(Intent(this@MainActivity, BackupActivity::class.java))
        }

        /** Answers the voice card. There is no HTTP route for this, so remote viewers cannot allow the microphone. */
        @JavascriptInterface
        fun answerVoiceConsent(id: String, allow: Boolean) = app.toolRegistry.voice.answerConsent(id, allow)

        @JavascriptInterface
        fun answerBatteryHint(allow: Boolean) {
            BatteryHint.answered(this@MainActivity)
            if (allow) requestIgnoreBatteryOptimizations()
        }

        @JavascriptInterface
        fun requestIgnoreBatteryOptimizations() = runOnUiThread {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            runCatching { startActivity(intent) }.onFailure {
                runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
            }
        }

        @JavascriptInterface
        fun requestPostNotificationsPermission() = runOnUiThread {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                requestRuntimePermissions.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
            }
        }

        @JavascriptInterface
        fun openOverlaySettings() = runOnUiThread {
            val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            runCatching { startActivity(intent) }
        }

        @JavascriptInterface
        fun openAutoBlockerSettings() = runOnUiThread { launchAutoBlockerSettings() }

        private fun launchAutoBlockerSettings(): Boolean =
            runCatching {
                startActivity(Intent("com.samsung.android.rampart.action.MAIN_SETTING_ACTIVITY"))
            }.recoverCatching {
                startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS))
            }.isSuccess

        @JavascriptInterface
        fun openAutoBlockerForAdb() = runOnUiThread {
            val adb = app.toolRegistry.localAdbController
            if (lifecycle.currentState != Lifecycle.State.RESUMED || adb.isReady()) return@runOnUiThread
            if (!adb.isEnabled() || !adb.isPaired() || !adb.isWifiConnected()) return@runOnUiThread
            if (!launchAutoBlockerSettings()) return@runOnUiThread
            val session = app.agentRunner.activeSessionId.value
            adbRecovery?.cancel()
            adbRecovery = lifecycleScope.launch {
                val recovered = awaitAdbRecovery(
                    canRetry = { adb.isEnabled() && adb.isPaired() && adb.isWifiConnected() },
                    connect = { adb.retryPairedConnection(session) },
                )
                if (recovered && adb.isReady() && lifecycle.currentState != Lifecycle.State.RESUMED) {
                    adb.execShell("am start -n $packageName/jp.espresso3389.methings.ui.MainActivity", 5_000L)
                }
            }
        }

        @JavascriptInterface
        fun requestRunCommandPermission() = runOnUiThread {
            requestRuntimePermissions.launch(arrayOf(TermuxBootstrapManager.PERM_RUN_COMMAND))
        }

        @JavascriptInterface
        fun openInstallPermission() = runOnUiThread {
            runCatching { startActivity(app.appUpdater.createInstallPermissionIntent()) }
        }

        @JavascriptInterface
        fun openUrl(url: String) = runOnUiThread {
            runCatching { AppFocusBrowserHelper.openUrl(this@MainActivity, url, customTab = true) }
        }

        @JavascriptInterface
        fun setImmersiveFullscreen(enabled: Boolean) = runOnUiThread {
            immersiveFullscreen.value = enabled
            applyImmersiveSystemBars(enabled)
        }

        @JavascriptInterface
        fun isKeepScreenOn(): Boolean = uiPrefs.getBoolean(PREF_KEEP_SCREEN_ON, false)

        @JavascriptInterface
        fun setKeepScreenOn(enabled: Boolean) {
            uiPrefs.edit().putBoolean(PREF_KEEP_SCREEN_ON, enabled).apply()
            runOnUiThread { keepScreenOn.value = enabled }
        }

        @JavascriptInterface
        fun consumePendingPairUri(): String {
            val u = pendingPairUri ?: return ""
            pendingPairUri = null
            return u
        }

        @JavascriptInterface
        fun copyAndOpenTermux(cmd: String) = runOnUiThread {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("termux_cmd", cmd))
            Toast.makeText(this@MainActivity, "コマンドをコピーしました。Termux に貼り付けて実行してください。", Toast.LENGTH_LONG).show()
            packageManager.getLaunchIntentForPackage(TermuxBootstrapManager.TERMUX_PACKAGE)?.let { launch ->
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                runCatching { startActivity(launch) }
            }
        }

        @JavascriptInterface
        fun shareUrl(urlOrPath: String, filename: String, mimeType: String) {
            shareLocalUrl(urlOrPath, filename, mimeType)
        }

        @JavascriptInterface
        fun saveUrl(urlOrPath: String, filename: String, mimeType: String) {
            saveLocalUrlToDownloads(urlOrPath, filename, mimeType)
        }
    }

    private fun resolveLocalServerUrl(urlOrPath: String): String? {
        val raw = urlOrPath.trim()
        if (raw.isEmpty()) return null
        return when {
            raw.startsWith("/") -> "http://127.0.0.1:33390$raw"
            raw.startsWith("http://127.0.0.1:33390/") || raw.startsWith("http://localhost:33390/") -> raw
            else -> null
        }
    }

    private fun sanitizeExportFilename(filename: String): String {
        val clean = filename.trim().substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[\\r\\n\\t\"<>|:*?]"), "_")
            .trim('.')
        return clean.ifBlank { "methings-file" }
    }

    private data class FetchedArtifact(val bytes: ByteArray, val contentType: String, val filename: String)

    private fun fetchLocalArtifactBlocking(urlOrPath: String, fallbackName: String, fallbackMime: String): FetchedArtifact {
        val target = resolveLocalServerUrl(urlOrPath)
            ?: throw IllegalArgumentException("Only local me.things URLs are supported")
        val conn = (URL(target).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 30_000
            instanceFollowRedirects = true
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code")
            }
            val bytes = conn.inputStream.use { it.readBytes() }
            val ct = conn.contentType?.substringBefore(';')?.trim()?.ifBlank { null }
                ?: fallbackMime.ifBlank { "application/octet-stream" }
            val cd = conn.getHeaderField("Content-Disposition").orEmpty()
            val cdFn = Regex("filename=\"?([^\";]+)\"?").find(cd)?.groupValues?.getOrNull(1)?.trim().orEmpty()
            val fn = sanitizeExportFilename(fallbackName.ifBlank { cdFn })
            return FetchedArtifact(bytes, ct, fn)
        } finally {
            conn.disconnect()
        }
    }

    private fun shareLocalUrl(urlOrPath: String, filename: String, mimeType: String) {
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    val art = fetchLocalArtifactBlocking(urlOrPath, filename, mimeType)
                    val sharedDir = File(cacheDir, "shared").apply { mkdirs() }
                    val now = System.currentTimeMillis()
                    sharedDir.listFiles()?.forEach { f ->
                        if (now - f.lastModified() > 3_600_000L) runCatching { f.delete() }
                    }
                    val outFile = File(sharedDir, art.filename)
                    outFile.writeBytes(art.bytes)
                    val uri = FileProvider.getUriForFile(this@MainActivity, "$packageName.fileprovider", outFile)
                    Triple(uri, art.contentType, art.filename)
                }
            }
            res.onSuccess { (uri, ct, fn) ->
                val sendIntent = Intent(Intent.ACTION_SEND).apply {
                    type = ct
                    putExtra(Intent.EXTRA_STREAM, uri)
                    putExtra(Intent.EXTRA_SUBJECT, fn)
                    clipData = ClipData.newRawUri(fn, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                runCatching {
                    startActivity(Intent.createChooser(sendIntent, fn))
                }.onFailure { e ->
                    Toast.makeText(this@MainActivity, "Share failed: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }.onFailure { e ->
                Log.w("MethingsShare", "shareLocalUrl failed: ${e.message}")
                Toast.makeText(this@MainActivity, "Share failed: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun saveLocalUrlToDownloads(urlOrPath: String, filename: String, mimeType: String) {
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    val art = fetchLocalArtifactBlocking(urlOrPath, filename, mimeType)
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, art.filename)
                        put(MediaStore.Downloads.MIME_TYPE, art.contentType)
                        put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                        put(MediaStore.Downloads.IS_PENDING, 1)
                    }
                    val resolver = contentResolver
                    val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                        ?: throw IllegalStateException("MediaStore insert returned null")
                    resolver.openOutputStream(uri)?.use { it.write(art.bytes) }
                        ?: throw IllegalStateException("Could not open output stream")
                    values.clear()
                    values.put(MediaStore.Downloads.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                    art.filename
                }
            }
            res.onSuccess { fn ->
                Toast.makeText(this@MainActivity, "Downloads/$fn", Toast.LENGTH_SHORT).show()
            }.onFailure { e ->
                Log.w("MethingsSave", "saveLocalUrlToDownloads failed: ${e.message}")
                Toast.makeText(this@MainActivity, "Save failed: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }
}

package jp.espresso3389.methings.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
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
import jp.espresso3389.methings.device.AppFocusBrowserHelper
import jp.espresso3389.methings.device.awaitAdbRecovery
import jp.espresso3389.methings.service.AgentForegroundService
import jp.espresso3389.methings.service.TermuxBootstrapManager
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private var fileChooserCallback: ValueCallback<Array<Uri>>? = null
    private var webViewRef: WebView? = null
    private var adbRecovery: Job? = null
    @Volatile private var pendingPairUri: String? = null
    private val immersiveFullscreen = mutableStateOf(false)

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
            val arState by app.toolRegistry.arCoreSlam.liveState.collectAsState()
            val isImmersive = immersiveFullscreen.value
            val keepAwake = isRunning || arState.running || isImmersive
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
    }
}

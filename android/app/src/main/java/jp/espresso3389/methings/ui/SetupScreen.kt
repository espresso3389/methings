package jp.espresso3389.methings.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.filled.Upgrade
import androidx.compose.material.icons.filled.VpnKey
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import jp.espresso3389.methings.service.CliHarness
import jp.espresso3389.methings.service.TermuxBootstrapManager
import jp.espresso3389.methings.service.TermuxSetupStage
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import jp.espresso3389.methings.R
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import jp.espresso3389.methings.BuildConfig
import jp.espresso3389.methings.MethingsApp
import jp.espresso3389.methings.accessibility.AgentAccessibilityService
import jp.espresso3389.methings.notification.AgentNotificationListener
import jp.espresso3389.methings.ui.theme.MethingsColors
import jp.espresso3389.methings.ui.theme.PanelCard
import jp.espresso3389.methings.ui.theme.SectionLabel
import jp.espresso3389.methings.ui.theme.StatusPill
import jp.espresso3389.methings.ui.theme.TerminalBox
import jp.espresso3389.methings.update.UpdateCheckResult

data class SetupSnapshot(
    val accessibilityReady: Boolean,
    val notificationsReady: Boolean,
    val batteryUnrestricted: Boolean,
    val postNotificationsGranted: Boolean,
    val cameraGranted: Boolean,
    val locationGranted: Boolean,
    val overlayGranted: Boolean,
    val apiKeyConfigured: Boolean,
) {
    val completedCount: Int
        get() = listOf(
            accessibilityReady,
            notificationsReady,
            batteryUnrestricted,
            postNotificationsGranted,
            cameraGranted,
            locationGranted,
            overlayGranted,
            apiKeyConfigured,
        ).count { it }

    val totalCount: Int get() = 8
    val missingEssentialCount: Int
        get() = listOf(accessibilityReady, apiKeyConfigured).count { !it }
}

@Composable
fun rememberSetupSnapshot(app: MethingsApp): SetupSnapshot {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val a11y by AgentAccessibilityService.instance.collectAsState()
    val notif by AgentNotificationListener.instance.collectAsState()
    val termuxState by app.termuxBootstrap.status.collectAsState()
    var resumeTick by remember { mutableIntStateOf(0) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                resumeTick++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    return remember(resumeTick, a11y, notif, termuxState.baseUbuntuReady, termuxState.authenticatedClis) {
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val batteryOk = pm.isIgnoringBatteryOptimizations(context.packageName)
        val postNotifOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        val cameraOk = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        val locationOk = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        val overlayOk = Settings.canDrawOverlays(context)
        val cliReady = termuxState.baseUbuntuReady && termuxState.authenticatedClis.isNotEmpty()
        SetupSnapshot(
            accessibilityReady = a11y != null,
            notificationsReady = notif != null,
            batteryUnrestricted = batteryOk,
            postNotificationsGranted = postNotifOk,
            cameraGranted = cameraOk,
            locationGranted = locationOk,
            overlayGranted = overlayOk,
            apiKeyConfigured = cliReady,
        )
    }
}

@Composable
fun SetupScreen(
    app: MethingsApp,
    snapshot: SetupSnapshot,
    onRequestRuntimePermissions: (Array<String>) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val pkg = context.packageName
    val allReady = snapshot.completedCount == snapshot.totalCount
    val settings by app.settingsStore.settings.collectAsState()
    var updateServerUrl by remember(settings.updateServerUrl) { mutableStateOf(settings.updateServerUrl) }
    var checkingUpdate by remember { mutableStateOf(false) }
    var downloadingUpdate by remember { mutableStateOf(false) }
    var downloadProgress by remember { mutableIntStateOf(0) }
    var updateResult by remember { mutableStateOf<UpdateCheckResult?>(null) }
    var updateStatusMsg by remember { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Progress Overview Card
        PanelCard(
            borderColor = if (allReady) MethingsColors.Emerald.copy(alpha = 0.45f) else MethingsColors.CyanBorder,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column {
                    SectionLabel("System Readiness")
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = if (allReady) "All Systems Online" else "Setup & Settings",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                        color = MethingsColors.TextPrimary,
                    )
                }
                StatusPill(
                    label = "${snapshot.completedCount} / ${snapshot.totalCount} READY",
                    dotColor = if (allReady) MethingsColors.Emerald else MethingsColors.Cyan,
                    containerColor = if (allReady) MethingsColors.EmeraldDim else MethingsColors.CyanDim,
                    textColor = if (allReady) MethingsColors.Emerald else MethingsColors.Cyan,
                )
            }
            LinearProgressIndicator(
                progress = { snapshot.completedCount.toFloat() / snapshot.totalCount.toFloat() },
                color = if (allReady) MethingsColors.Emerald else MethingsColors.Cyan,
                trackColor = MethingsColors.SurfaceAlt,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(6.dp)
                    .clip(RoundedCornerShape(999.dp)),
            )
            Text(
                text = if (allReady) {
                    "すべての権限と外部 CLI ハーネスの準備が完了しています。"
                } else {
                    "外部 CLI ハーネスと Android 権限、アプリ更新をここでまとめて管理します。"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MethingsColors.TextSecondary,
            )
        }

        // External CLI Harness (Termux + Antigravity / Claude Code / Codex + me.things MCP)
        TermuxCliHarnessCard(
            app = app,
            onRequestRunCommandPermission = {
                onRequestRuntimePermissions(arrayOf(TermuxBootstrapManager.PERM_RUN_COMMAND))
            },
        )

        // Restricted Settings Guide
        if (!snapshot.accessibilityReady || !snapshot.notificationsReady) {
            PanelCard(
                containerColor = MethingsColors.AmberDim,
                borderColor = MethingsColors.Amber.copy(alpha = 0.45f),
            ) {
                SectionLabel("Android 13+ Sideload Guide")
                Text(
                    text = "「制限付き設定」の解除手順",
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = MethingsColors.Amber,
                )
                Text(
                    text = "① 下の「ユーザー補助」を開いて一度警告を出す\n" +
                        "②「アプリ情報」→「制限付き設定を許可」を ON（Android 13-14 は右上︙、Android 15+ は画面最下部）\n" +
                        "③ 戻ってユーザー補助・通知アクセスを ON にする",
                    style = MaterialTheme.typography.bodySmall,
                    color = MethingsColors.TextPrimary,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, MethingsColors.Amber.copy(alpha = 0.6f)),
                        onClick = { context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                    ) { Text("① ユーザー補助", color = MethingsColors.Amber, fontSize = 12.sp) }
                    Button(
                        shape = RoundedCornerShape(10.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MethingsColors.Amber,
                            contentColor = Color(0xFF1A1202),
                        ),
                        onClick = {
                            val intent = Intent(
                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.fromParts("package", pkg, null)
                            )
                            context.startActivity(intent)
                        }
                    ) { Text("② アプリ情報", fontWeight = FontWeight.SemiBold, fontSize = 12.sp) }
                }
            }
        }

        val runtimeMissing = buildList {
            if (!snapshot.cameraGranted) add(Manifest.permission.CAMERA)
            if (!snapshot.locationGranted) {
                add(Manifest.permission.ACCESS_FINE_LOCATION)
                add(Manifest.permission.ACCESS_COARSE_LOCATION)
            }
            if (!snapshot.postNotificationsGranted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (runtimeMissing.isNotEmpty()) {
            Button(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MethingsColors.Emerald,
                    contentColor = Color(0xFF041A13),
                ),
                onClick = { onRequestRuntimePermissions(runtimeMissing.toTypedArray()) },
            ) {
                Text("カメラ・位置情報・通知の権限をまとめて許可", fontWeight = FontWeight.SemiBold)
            }
        }

        // Checklist Items
        SetupItemCard(
            title = "1. ユーザー補助 (AccessibilityService)",
            description = "他アプリのUIツリー取得・スクリーンショット・タップ/スワイプ/文字入力に必要です。",
            ready = snapshot.accessibilityReady,
            actionLabel = "設定",
            onAction = { context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) },
        )

        SetupItemCard(
            title = "2. 通知へのアクセス (NotificationListener)",
            description = "届いた通知をAIが読み取り、M5Stack表示や自動応答に使います。",
            ready = snapshot.notificationsReady,
            actionLabel = "設定",
            onAction = { context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) },
        )

        SetupItemCard(
            title = "3. カメラ権限 (Camera2 / トーチ)",
            description = "前面・背面カメラで撮影してAIが周囲を視覚認識するために必要です。",
            ready = snapshot.cameraGranted,
            actionLabel = "許可",
            onAction = { onRequestRuntimePermissions(arrayOf(Manifest.permission.CAMERA)) },
        )

        SetupItemCard(
            title = "4. 位置情報権限 (GPS / Location)",
            description = "現在地センサーの取得に必要です（加速度・照度・気圧等は権限不要で利用可能）。",
            ready = snapshot.locationGranted,
            actionLabel = "許可",
            onAction = {
                onRequestRuntimePermissions(
                    arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
                )
            },
        )

        SetupItemCard(
            title = "5. バッテリー最適化の除外",
            description = "バックグラウンド待機中や定期プログラム実行中にOSから終了されないようにします。",
            ready = snapshot.batteryUnrestricted,
            actionLabel = "許可",
            onAction = {
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$pkg")
                }
                runCatching { context.startActivity(intent) }.onFailure {
                    context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                }
            },
        )

        SetupItemCard(
            title = "6. 通知権限 (フォアグラウンド常駐)",
            description = "エージェント実行ステータスを通知バーに表示します。",
            ready = snapshot.postNotificationsGranted,
            actionLabel = "許可",
            onAction = {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    onRequestRuntimePermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
                }
            },
        )

        SetupItemCard(
            title = "7. 他のアプリの上に重ねて表示 (Overlay)",
            description = "フローティング停止ボタンやステータス表示に使用します（任意）。",
            ready = snapshot.overlayGranted,
            actionLabel = "設定",
            onAction = {
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$pkg")
                )
                context.startActivity(intent)
            },
        )

        // OTA App Update Card (merged from Settings)
        PanelCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column {
                    SectionLabel("OTA Release")
                    Spacer(Modifier.height(2.dp))
                    Text(
                        "me.things アプリ更新",
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = MethingsColors.TextPrimary,
                    )
                }
                StatusPill(
                    label = "v${BuildConfig.VERSION_NAME}",
                    dotColor = MethingsColors.Cyan,
                    containerColor = MethingsColors.CyanDim,
                    textColor = MethingsColors.Cyan,
                )
            }

            OutlinedTextField(
                value = updateServerUrl,
                onValueChange = { updateServerUrl = it },
                label = { Text("Update Server URL") },
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
            )

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    enabled = !checkingUpdate && !downloadingUpdate && updateServerUrl.isNotBlank(),
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MethingsColors.Cyan,
                        contentColor = Color(0xFF04131D),
                    ),
                    onClick = {
                        app.settingsStore.update(settings.copy(updateServerUrl = updateServerUrl.trim()))
                        checkingUpdate = true
                        updateStatusMsg = "Checking latest.json..."
                        scope.launch {
                            val res = app.appUpdater.checkForUpdate(updateServerUrl.trim())
                            res.fold(
                                onSuccess = { check ->
                                    updateResult = check
                                    updateStatusMsg = if (check.hasUpdate) {
                                        "アップデートあり: v${check.manifest.versionName} (code ${check.manifest.versionCode})"
                                    } else {
                                        "最新です (v${check.manifest.versionName} / code ${check.manifest.versionCode})"
                                    }
                                },
                                onFailure = { e ->
                                    updateResult = null
                                    updateStatusMsg = "Error: ${e.message}"
                                }
                            )
                            checkingUpdate = false
                        }
                    }
                ) { Text(if (checkingUpdate) "確認中..." else "アップデート確認", fontSize = 12.sp, fontWeight = FontWeight.SemiBold) }
            }

            val check = updateResult
            if (check != null) {
                val m = check.manifest
                val sizeMb = if (m.sizeBytes > 0) "%.2f MB".format(m.sizeBytes / 1024.0 / 1024.0) else "unknown size"
                TerminalBox(
                    text = buildString {
                        appendLine("Latest: v${m.versionName} (code ${m.versionCode}) • $sizeMb")
                        if (m.notes.isNotBlank()) appendLine(m.notes)
                    }.trim()
                )

                if (downloadingUpdate) {
                    LinearProgressIndicator(
                        progress = { downloadProgress / 100f },
                        color = MethingsColors.Cyan,
                        trackColor = MethingsColors.SurfaceAlt,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(RoundedCornerShape(999.dp)),
                    )
                    Text(
                        "Downloading & verifying SHA-256... $downloadProgress%",
                        style = MaterialTheme.typography.bodySmall,
                        color = MethingsColors.Cyan,
                    )
                } else {
                    Button(
                        shape = RoundedCornerShape(10.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MethingsColors.Emerald,
                            contentColor = Color(0xFF041A13),
                        ),
                        onClick = {
                            if (!app.appUpdater.canInstallPackages()) {
                                updateStatusMsg = "「不明なアプリのインストール」を許可してからもう一度押してください。"
                                context.startActivity(app.appUpdater.createInstallPermissionIntent())
                                return@Button
                            }
                            downloadingUpdate = true
                            downloadProgress = 0
                            updateStatusMsg = "Downloading APK..."
                            scope.launch {
                                val dl = app.appUpdater.downloadApk(m) { pct -> downloadProgress = pct }
                                downloadingUpdate = false
                                dl.fold(
                                    onSuccess = { apkFile ->
                                        updateStatusMsg = "SHA-256 verified. Opening Android installer..."
                                        context.startActivity(app.appUpdater.createInstallIntent(apkFile))
                                    },
                                    onFailure = { e ->
                                        updateStatusMsg = "Download failed: ${e.message}"
                                    }
                                )
                            }
                        }
                    ) {
                        Text(
                            if (check.hasUpdate) "ダウンロードして更新" else "最新 APK を再インストール",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            }

            if (updateStatusMsg.isNotEmpty()) {
                Text(updateStatusMsg, style = MaterialTheme.typography.bodySmall, color = MethingsColors.TextSecondary)
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    shape = RoundedCornerShape(10.dp),
                    onClick = { context.startActivity(app.appUpdater.createInstallPermissionIntent()) }
                ) { Text("不明なアプリ許可", fontSize = 12.sp) }
                OutlinedButton(
                    shape = RoundedCornerShape(10.dp),
                    onClick = {
                        val playProtect = Intent().apply {
                            component = ComponentName(
                                "com.google.android.gms",
                                "com.google.android.gms.security.settings.VerifyAppsSettingsActivity"
                            )
                        }
                        runCatching { context.startActivity(playProtect) }.onFailure {
                            context.startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS))
                        }
                    }
                ) { Text("Play プロテクト", fontSize = 12.sp) }
            }
        }

        // PC One-Command Setup Guide (redirect to web)
        PanelCard {
            SectionLabel("PC Quick Setup")
            Text(
                text = "PC (ADB) からの一発セットアップ",
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                color = MethingsColors.TextPrimary,
            )
            Text(
                text = "Windows / macOS / Linux から 1 コマンドで権限付与と初期構築を行う手順は Web ガイドをご覧ください。",
                style = MaterialTheme.typography.bodySmall,
                color = MethingsColors.TextSecondary,
            )
            OutlinedButton(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, MethingsColors.Cyan.copy(alpha = 0.55f)),
                onClick = {
                    val intent = Intent(
                        Intent.ACTION_VIEW,
                        Uri.parse("https://github.com/espresso3389/methings/tree/v2"),
                    )
                    runCatching { context.startActivity(intent) }
                },
            ) {
                Text("Web セットアップガイドを開く", fontSize = 12.sp, color = MethingsColors.Cyan)
            }
        }
    }
}

@Composable
private fun SetupItemCard(
    title: String,
    description: String,
    ready: Boolean,
    actionLabel: String,
    onAction: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = MethingsColors.Surface,
        border = BorderStroke(
            1.dp,
            if (ready) MethingsColors.Emerald.copy(alpha = 0.3f) else MethingsColors.Border
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = if (ready) Icons.Default.CheckCircle else Icons.Default.RadioButtonUnchecked,
                contentDescription = null,
                tint = if (ready) MethingsColors.Emerald else MethingsColors.Amber,
            )
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                    color = MethingsColors.TextPrimary,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MethingsColors.TextSecondary,
                )
            }
            Spacer(Modifier.width(10.dp))
            if (ready) {
                OutlinedButton(
                    onClick = onAction,
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, MethingsColors.Emerald.copy(alpha = 0.4f)),
                ) { Text("OK", color = MethingsColors.Emerald, fontSize = 12.sp) }
            } else {
                Button(
                    onClick = onAction,
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MethingsColors.Cyan,
                        contentColor = Color(0xFF04131D),
                    ),
                ) { Text(actionLabel, fontWeight = FontWeight.SemiBold, fontSize = 12.sp) }
            }
        }
    }
}

private fun copyToClipboard(context: Context, label: String, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText(label, text))
}

@Composable
private fun TermuxCliHarnessCard(
    app: MethingsApp,
    onRequestRunCommandPermission: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val termuxState by app.termuxBootstrap.status.collectAsState()
    var pendingSignOutCli by remember { mutableStateOf<CliHarness?>(null) }
    var pendingSignInCli by remember { mutableStateOf<CliHarness?>(null) }
    var pendingUpdateCli by remember { mutableStateOf<CliHarness?>(null) }
    var signInApiKeyMode by remember { mutableStateOf(false) }
    var signInApiKeyText by remember { mutableStateOf("") }

    pendingSignInCli?.let { targetCli ->
        val isReSignIn = targetCli in termuxState.authenticatedClis
        val keyHint = when (targetCli) {
            CliHarness.ANTIGRAVITY -> "AIza... (Gemini API Key)"
            CliHarness.CLAUDE -> "sk-ant-... (Anthropic API Key)"
            CliHarness.CODEX -> "sk-... (OpenAI API Key)"
        }
        AlertDialog(
            onDismissRequest = {
                pendingSignInCli = null
                signInApiKeyMode = false
                signInApiKeyText = ""
            },
            title = { Text(if (isReSignIn) "${targetCli.displayName} に再サインイン" else "${targetCli.displayName} にサインイン") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (!signInApiKeyMode) {
                        Text(
                            text = if (isReSignIn) {
                                "現在サインイン済みです。再サインインすると認証情報が上書きされます。よろしいですか？"
                            } else {
                                "サインイン方法を選んでください。"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MethingsColors.TextSecondary,
                        )
                        Button(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(10.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MethingsColors.Cyan,
                                contentColor = Color(0xFF04131D),
                            ),
                            onClick = {
                                app.termuxBootstrap.authenticateCli(targetCli)
                                pendingSignInCli = null
                                signInApiKeyMode = false
                            },
                        ) { Text("ブラウザでサインイン (OAuth)", fontWeight = FontWeight.SemiBold) }
                        OutlinedButton(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(10.dp),
                            onClick = { signInApiKeyMode = true },
                        ) { Text("APIキーでサインイン") }
                    } else {
                        Text(
                            text = "APIキーを入力してください：",
                            style = MaterialTheme.typography.bodySmall,
                            color = MethingsColors.TextSecondary,
                        )
                        OutlinedTextField(
                            value = signInApiKeyText,
                            onValueChange = { signInApiKeyText = it },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            placeholder = { Text(keyHint, fontSize = 12.sp) },
                        )
                    }
                }
            },
            confirmButton = {
                if (signInApiKeyMode) {
                    Button(
                        enabled = signInApiKeyText.isNotBlank(),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MethingsColors.Emerald,
                            contentColor = Color(0xFF041A13),
                        ),
                        onClick = {
                            app.termuxBootstrap.signInWithApiKey(targetCli, signInApiKeyText)
                            pendingSignInCli = null
                            signInApiKeyMode = false
                            signInApiKeyText = ""
                        },
                    ) { Text("保存してサインイン", fontWeight = FontWeight.SemiBold) }
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        if (signInApiKeyMode) {
                            signInApiKeyMode = false
                        } else {
                            pendingSignInCli = null
                            signInApiKeyText = ""
                        }
                    },
                ) { Text(if (signInApiKeyMode) "戻る" else "キャンセル") }
            },
        )
    }

    pendingUpdateCli?.let { targetCli ->
        val curVer = termuxState.cliVersions[targetCli]
            ?: termuxState.cliUpdates[targetCli]?.currentVersion?.takeIf { it.isNotBlank() && it != "?" }
        val updInfo = termuxState.cliUpdates[targetCli]
        val detail = when {
            updInfo?.hasUpdate == true -> "v${updInfo.currentVersion} → v${updInfo.latestVersion} へアップデートします。よろしいですか？"
            curVer != null -> "現在のバージョンは v$curVer です。最新版を確認し、更新がある場合のみアップデートします。実行しますか？"
            else -> "最新版を確認し、更新がある場合のみアップデートします。実行しますか？"
        }
        AlertDialog(
            onDismissRequest = { pendingUpdateCli = null },
            title = { Text("${targetCli.displayName} をアップデート") },
            text = { Text(detail) },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MethingsColors.Cyan,
                        contentColor = Color(0xFF04131D),
                    ),
                    onClick = {
                        app.termuxBootstrap.updateCli(targetCli)
                        pendingUpdateCli = null
                    },
                ) { Text("アップデート", fontWeight = FontWeight.SemiBold) }
            },
            dismissButton = {
                TextButton(onClick = { pendingUpdateCli = null }) {
                    Text("キャンセル")
                }
            },
        )
    }

    pendingSignOutCli?.let { targetCli ->
        AlertDialog(
            onDismissRequest = { pendingSignOutCli = null },
            title = { Text("${targetCli.displayName} からサインアウト") },
            text = {
                Text("保存されているサインイン情報を削除します。再度利用するにはサインインが必要になります。よろしいですか？")
            },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MethingsColors.Amber,
                        contentColor = Color(0xFF1A1202),
                    ),
                    onClick = {
                        app.termuxBootstrap.signOutCli(targetCli)
                        pendingSignOutCli = null
                    },
                ) { Text("サインアウト", fontWeight = FontWeight.SemiBold) }
            },
            dismissButton = {
                TextButton(onClick = { pendingSignOutCli = null }) {
                    Text("キャンセル")
                }
            },
        )
    }

    // Clean modal popup while launching browser OAuth (auto-dismisses when auth_done fires)
    termuxState.authenticatingCli?.let { authCli ->
        var oauthCodeInput by remember(authCli) { mutableStateOf("") }
        val browserOpened = termuxState.pendingAuthUrl != null
        AlertDialog(
            onDismissRequest = { app.termuxBootstrap.cancelAuthState() },
            title = { Text("${authCli.displayName}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (!browserOpened) {
                        Text(
                            text = "ブラウザを起動しています...",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MethingsColors.Cyan,
                        )
                        LinearProgressIndicator(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(4.dp)
                                .clip(RoundedCornerShape(2.dp)),
                            color = MethingsColors.Cyan,
                            trackColor = MethingsColors.Border,
                        )
                    } else {
                        Text(
                            text = if (authCli == CliHarness.ANTIGRAVITY) {
                                "ブラウザでサインイン後、表示されたコードを貼り付けてください。"
                            } else {
                                "ブラウザでサインインを完了してください。完了すると自動でこの画面に戻ります。"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MethingsColors.TextSecondary,
                        )
                        if (authCli == CliHarness.ANTIGRAVITY) {
                            OutlinedTextField(
                                value = oauthCodeInput,
                                onValueChange = { oauthCodeInput = it },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true,
                                placeholder = { Text("コードを貼り付け", fontSize = 12.sp) },
                            )
                        }
                    }
                    if (termuxState.pendingDeviceCode != null) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = "コード: ${termuxState.pendingDeviceCode}",
                                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold),
                                color = MethingsColors.Emerald,
                            )
                            OutlinedButton(
                                shape = RoundedCornerShape(8.dp),
                                onClick = {
                                    copyToClipboard(context, "device_code", termuxState.pendingDeviceCode!!)
                                    Toast.makeText(context, "コピーしました", Toast.LENGTH_SHORT).show()
                                },
                            ) { Text("コピー", fontSize = 11.sp) }
                        }
                    }
                }
            },
            confirmButton = {
                if (browserOpened && authCli == CliHarness.ANTIGRAVITY) {
                    Button(
                        enabled = oauthCodeInput.isNotBlank(),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MethingsColors.Emerald,
                            contentColor = Color(0xFF041A13),
                        ),
                        onClick = {
                            app.termuxBootstrap.submitAuthCode(authCli, oauthCodeInput)
                            oauthCodeInput = ""
                        },
                    ) { Text("送信", fontWeight = FontWeight.SemiBold) }
                } else if (browserOpened && termuxState.pendingAuthUrl != null) {
                    TextButton(
                        onClick = { app.termuxBootstrap.onOpenUrlRequest(termuxState.pendingAuthUrl!!) },
                    ) { Text("ブラウザを再度開く") }
                }
            },
            dismissButton = {
                TextButton(onClick = { app.termuxBootstrap.cancelAuthState() }) {
                    Text("キャンセル")
                }
            },
        )
    }

    LaunchedEffect(Unit) {
        app.termuxBootstrap.refreshStatus()
        app.termuxBootstrap.syncRealCliStates(force = true)
        app.termuxBootstrap.checkCliUpdatesIfDue(force = false)
    }
    DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                app.termuxBootstrap.refreshStatus()
                app.termuxBootstrap.syncRealCliStates(force = false)
                app.termuxBootstrap.checkCliUpdatesIfDue(force = false)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val stage = termuxState.stage
    val stepIndex = when (stage) {
        TermuxSetupStage.NEED_TERMUX -> 1
        TermuxSetupStage.NEED_RUN_COMMAND_PERMISSION, TermuxSetupStage.NEED_EXTERNAL_APPS -> 2
        TermuxSetupStage.NEED_BASE_UBUNTU, TermuxSetupStage.BOOTSTRAPPING -> 3
        TermuxSetupStage.READY -> 4
    }

    PanelCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SectionLabel("External CLI Harness")
            if (stage != TermuxSetupStage.READY) {
                Surface(
                    color = MethingsColors.Cyan.copy(alpha = 0.14f),
                    shape = RoundedCornerShape(8.dp),
                ) {
                    Text(
                        text = "Step $stepIndex / 3",
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MethingsColors.Cyan,
                    )
                }
            } else if (termuxState.installedClis.isNotEmpty()) {
                val anyBusyHdr = termuxState.installingCli != null || termuxState.checkingCli != null
                OutlinedButton(
                    enabled = !anyBusyHdr && !termuxState.checkingUpdates,
                    shape = RoundedCornerShape(8.dp),
                    onClick = { app.termuxBootstrap.checkCliUpdatesIfDue(force = true) },
                ) {
                    Text(
                        text = if (termuxState.checkingUpdates) "確認中..." else "更新確認",
                        fontSize = 11.sp,
                    )
                }
            }
        }

        // Show ONLY the next required action, or per-CLI install/auth/launch cards once base is ready
        when (stage) {
            TermuxSetupStage.NEED_TERMUX -> {
                Text(
                    text = "まず、CLI実行の土台となる Termux（GitHub arm64版）をインストールします。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MethingsColors.TextSecondary,
                )
                if (termuxState.downloadProgress != null) {
                    LinearProgressIndicator(
                        progress = { (termuxState.downloadProgress ?: 0) / 100f },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(8.dp)
                            .clip(RoundedCornerShape(4.dp)),
                        color = MethingsColors.Cyan,
                        trackColor = MethingsColors.Border,
                    )
                }
                if (termuxState.statusText.isNotBlank()) {
                    Text(
                        text = termuxState.statusText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MethingsColors.Cyan,
                    )
                }
                Button(
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !termuxState.busy,
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MethingsColors.Cyan,
                        contentColor = Color(0xFF04131D),
                    ),
                    onClick = {
                        scope.launch { app.termuxBootstrap.downloadAndInstallTermux() }
                    },
                ) {
                    Text("Termux をダウンロード＆インストール", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                }
            }

            TermuxSetupStage.NEED_RUN_COMMAND_PERMISSION -> {
                Text(
                    text = "Termux (${termuxState.termuxVersion ?: "導入済み"}) を検出しました。\n" +
                        "次に、me.things から Termux を操作するための Android 権限を許可してください。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MethingsColors.TextSecondary,
                )
                Button(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MethingsColors.Cyan,
                        contentColor = Color(0xFF04131D),
                    ),
                    onClick = onRequestRunCommandPermission,
                ) {
                    Text("Termux 実行権限を許可する", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                }
            }

            TermuxSetupStage.NEED_EXTERNAL_APPS -> {
                Text(
                    text = "初回だけ Termux 側の外部実行を許可します：\n" +
                        "1. 下のボタンをタップ（コマンド自動コピー＋Termux起動）\n" +
                        "2. 黒い画面を【長押し → Paste（貼り付け）→ Enter】\n" +
                        "3. 設定完了と同時に自動で me.things に戻ります！",
                    style = MaterialTheme.typography.bodySmall,
                    color = MethingsColors.TextSecondary,
                )
                Button(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MethingsColors.Cyan,
                        contentColor = Color(0xFF04131D),
                    ),
                    onClick = {
                        app.termuxBootstrap.copyEnableExternalAppsAndOpenTermux()
                        Toast.makeText(
                            context,
                            "コピーしました！Termuxで長押し→貼り付け→Enterを押してください",
                            Toast.LENGTH_LONG,
                        ).show()
                    },
                ) {
                    Text("設定コマンドをコピーして Termux を開く", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                }
                OutlinedButton(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                    onClick = { app.termuxBootstrap.markExternalAppsReadyManually() },
                ) {
                    Text("すでに設定済み → 次へ進む", fontSize = 12.sp)
                }
            }

            TermuxSetupStage.NEED_BASE_UBUNTU -> {
                Text(
                    text = "最小限のベース環境（Ubuntu arm64）だけを先に構築します（約1〜2分）。完了後、使いたい CLI だけ選んで導入できます。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MethingsColors.TextSecondary,
                )
                if (termuxState.errorText != null) {
                    Text(
                        text = "前回のエラー: ${termuxState.errorText}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MethingsColors.Amber,
                    )
                }
                Button(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MethingsColors.Emerald,
                        contentColor = Color(0xFF041A13),
                    ),
                    onClick = { app.termuxBootstrap.installBaseUbuntu() },
                ) {
                    Text(
                        text = if (termuxState.errorText != null) "ベース環境構築を再試行" else "ベース環境 (Ubuntu) を構築する",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }

            TermuxSetupStage.BOOTSTRAPPING -> {
                val pct = termuxState.jobProgress.coerceIn(0, 100)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = termuxState.runningJobLabel ?: "処理中...",
                        style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                        color = MethingsColors.Cyan,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "$pct%",
                        style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Bold),
                        color = MethingsColors.Emerald,
                    )
                }
                LinearProgressIndicator(
                    progress = { pct / 100f },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(8.dp)
                        .clip(RoundedCornerShape(4.dp)),
                    color = MethingsColors.Emerald,
                    trackColor = MethingsColors.Border,
                )
                Text(
                    text = "このままお待ちください。進捗はリアルタイムで更新されます。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MethingsColors.TextSecondary,
                )
                OutlinedButton(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                    onClick = { app.termuxBootstrap.cancelRunningJobState() },
                ) {
                    Text("進捗が止まった場合はキャンセル", fontSize = 11.sp, color = MethingsColors.TextSecondary)
                }
            }

            TermuxSetupStage.READY -> {
                val anyBusy = termuxState.installingCli != null || termuxState.checkingCli != null
                val availableUpdates = termuxState.cliUpdates.values.filter { it.hasUpdate }

                // Unified Multi-CLI Update Banner (Update All + Individual Update buttons)
                if (availableUpdates.isNotEmpty()) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        color = MethingsColors.AmberDim,
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, MethingsColors.Amber.copy(alpha = 0.55f)),
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "CLI アップデートがあります (${availableUpdates.size}件)",
                                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                                    color = MethingsColors.Amber,
                                )
                                Button(
                                    enabled = !anyBusy,
                                    shape = RoundedCornerShape(8.dp),
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = MethingsColors.Amber,
                                        contentColor = Color(0xFF1A1202),
                                    ),
                                    onClick = { app.termuxBootstrap.updateAllPendingClis() },
                                ) {
                                    Text(
                                        text = "すべて更新",
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                }
                            }
                            availableUpdates.forEach { upd ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = upd.cli.displayName,
                                            style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
                                            color = MethingsColors.TextPrimary,
                                        )
                                        Text(
                                            text = "v${upd.currentVersion} → v${upd.latestVersion}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MethingsColors.Amber,
                                        )
                                    }
                                    OutlinedButton(
                                        enabled = !anyBusy,
                                        shape = RoundedCornerShape(8.dp),
                                        border = BorderStroke(1.dp, MethingsColors.Amber.copy(alpha = 0.6f)),
                                        onClick = { app.termuxBootstrap.updateCli(upd.cli) },
                                    ) {
                                        Text("更新", fontSize = 11.sp, color = MethingsColors.Amber)
                                    }
                                }
                            }
                        }
                    }
                }

                if (termuxState.errorText != null) {
                    Text(
                        text = "エラー: ${termuxState.errorText}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MethingsColors.Amber,
                    )
                }
                CliHarness.entries.forEach { cli ->
                    val installed = cli in termuxState.installedClis
                    val authed = cli in termuxState.authenticatedClis
                    val isThisInstalling = termuxState.installingCli == cli
                    val isThisChecking = termuxState.checkingCli == cli
                    val health = termuxState.healthResults[cli]
                    val updInfo = termuxState.cliUpdates[cli]
                    val currentVer = termuxState.cliVersions[cli]
                        ?: updInfo?.currentVersion?.takeIf { it.isNotBlank() && it != "?" }
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        color = Color(0xFF0E131D),
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(
                            1.dp,
                            when {
                                isThisInstalling || isThisChecking -> MethingsColors.Cyan.copy(alpha = 0.6f)
                                health?.first == true -> MethingsColors.Emerald.copy(alpha = 0.6f)
                                health?.first == false -> MethingsColors.Amber.copy(alpha = 0.6f)
                                installed -> MethingsColors.Emerald.copy(alpha = 0.35f)
                                else -> MethingsColors.Border
                            },
                        ),
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                CliBrandIcon(cli = cli)
                                Spacer(Modifier.width(10.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Text(
                                            text = cli.displayName,
                                            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                                            color = MethingsColors.TextPrimary,
                                        )
                                        if (installed && currentVer != null) {
                                            Text(
                                                text = "v$currentVer",
                                                fontSize = 11.sp,
                                                color = if (updInfo?.hasUpdate == true) MethingsColors.Amber else MethingsColors.TextSecondary,
                                            )
                                        }
                                    }
                                    Text(
                                        text = when {
                                            isThisInstalling -> termuxState.runningJobLabel ?: "導入中..."
                                            isThisChecking -> "MCP & LLM 疎通確認中..."
                                            health != null -> health.second
                                            updInfo?.hasUpdate == true -> "更新あり: v${updInfo.currentVersion} → v${updInfo.latestVersion}"
                                            authed -> "MCP接続OK"
                                            installed -> "サインインが必要です"
                                            else -> cli.subtitle
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = when {
                                            isThisInstalling || isThisChecking -> MethingsColors.Cyan
                                            health?.first == true -> MethingsColors.Emerald
                                            health?.first == false -> MethingsColors.Amber
                                            updInfo?.hasUpdate == true -> MethingsColors.Amber
                                            authed -> MethingsColors.Emerald
                                            installed -> MethingsColors.Amber
                                            else -> MethingsColors.TextSecondary
                                        },
                                    )
                                }
                                Spacer(Modifier.width(8.dp))
                                if (isThisInstalling) {
                                    Text(
                                        text = "${termuxState.jobProgress.coerceIn(0, 100)}%",
                                        style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Bold),
                                        color = MethingsColors.Emerald,
                                    )
                                } else if (!installed) {
                                    Button(
                                        enabled = !anyBusy,
                                        shape = RoundedCornerShape(8.dp),
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = MethingsColors.Cyan,
                                            contentColor = Color(0xFF04131D),
                                        ),
                                        onClick = { app.termuxBootstrap.installCli(cli) },
                                    ) {
                                        Text("導入", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                    }
                                } else {
                                    Surface(
                                        color = if (authed) MethingsColors.Emerald.copy(alpha = 0.16f) else MethingsColors.AmberDim,
                                        shape = RoundedCornerShape(6.dp),
                                    ) {
                                        Text(
                                            text = if (authed) "準備完了" else "未サインイン",
                                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = if (authed) MethingsColors.Emerald else MethingsColors.Amber,
                                        )
                                    }
                                }
                            }
                            // Clean action row: prominent primary button + compact icon buttons for secondary actions
                            if (installed && !isThisInstalling) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    if (!authed) {
                                        Button(
                                            modifier = Modifier.weight(1f),
                                            enabled = !anyBusy,
                                            shape = RoundedCornerShape(8.dp),
                                            colors = ButtonDefaults.buttonColors(
                                                containerColor = MethingsColors.Cyan,
                                                contentColor = Color(0xFF04131D),
                                            ),
                                            onClick = {
                                                signInApiKeyMode = false
                                                signInApiKeyText = ""
                                                pendingSignInCli = cli
                                            },
                                        ) {
                                            Text("サインイン", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                        }
                                    } else {
                                        Button(
                                            modifier = Modifier.weight(1f),
                                            enabled = !anyBusy,
                                            shape = RoundedCornerShape(8.dp),
                                            colors = ButtonDefaults.buttonColors(
                                                containerColor = MethingsColors.Emerald,
                                                contentColor = Color(0xFF041A13),
                                            ),
                                            onClick = { app.termuxBootstrap.healthCheckCli(cli) },
                                        ) {
                                            Text(
                                                text = if (isThisChecking) "確認中..." else "疎通確認",
                                                fontSize = 12.sp,
                                                fontWeight = FontWeight.SemiBold,
                                            )
                                        }
                                        // Re-sign-in icon button
                                        Surface(
                                            shape = RoundedCornerShape(8.dp),
                                            color = Color(0xFF141B29),
                                            border = BorderStroke(1.dp, MethingsColors.Border),
                                        ) {
                                            IconButton(
                                                modifier = Modifier.size(36.dp),
                                                enabled = !anyBusy,
                                                onClick = {
                                                    signInApiKeyMode = false
                                                    signInApiKeyText = ""
                                                    pendingSignInCli = cli
                                                },
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Default.VpnKey,
                                                    contentDescription = "再サインイン",
                                                    tint = MethingsColors.TextSecondary,
                                                    modifier = Modifier.size(18.dp),
                                                )
                                            }
                                        }
                                    }
                                    // Update icon button
                                    Surface(
                                        shape = RoundedCornerShape(8.dp),
                                        color = if (updInfo?.hasUpdate == true) MethingsColors.AmberDim else Color(0xFF141B29),
                                        border = BorderStroke(
                                            1.dp,
                                            if (updInfo?.hasUpdate == true) MethingsColors.Amber.copy(alpha = 0.6f) else MethingsColors.Border,
                                        ),
                                    ) {
                                        IconButton(
                                            modifier = Modifier.size(36.dp),
                                            enabled = !anyBusy,
                                            onClick = { pendingUpdateCli = cli },
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.Upgrade,
                                                contentDescription = "アップデート",
                                                tint = if (updInfo?.hasUpdate == true) MethingsColors.Amber else MethingsColors.TextSecondary,
                                                modifier = Modifier.size(20.dp),
                                            )
                                        }
                                    }
                                    if (authed) {
                                        // Sign-out icon button (opens confirmation dialog)
                                        Surface(
                                            shape = RoundedCornerShape(8.dp),
                                            color = Color(0xFF141B29),
                                            border = BorderStroke(1.dp, MethingsColors.Amber.copy(alpha = 0.45f)),
                                        ) {
                                            IconButton(
                                                modifier = Modifier.size(36.dp),
                                                enabled = !anyBusy,
                                                onClick = { pendingSignOutCli = cli },
                                            ) {
                                                Icon(
                                                    imageVector = Icons.AutoMirrored.Filled.Logout,
                                                    contentDescription = "サインアウト",
                                                    tint = MethingsColors.Amber,
                                                    modifier = Modifier.size(18.dp),
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                            if (isThisInstalling) {
                                LinearProgressIndicator(
                                    progress = { termuxState.jobProgress.coerceIn(0, 100) / 100f },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(6.dp)
                                        .clip(RoundedCornerShape(3.dp)),
                                    color = MethingsColors.Emerald,
                                    trackColor = MethingsColors.Border,
                                )
                                OutlinedButton(
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(8.dp),
                                    onClick = { app.termuxBootstrap.cancelRunningJobState() },
                                ) {
                                    Text("キャンセル", fontSize = 11.sp, color = MethingsColors.TextSecondary)
                                }
                            } else if (isThisChecking) {
                                LinearProgressIndicator(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(4.dp)
                                        .clip(RoundedCornerShape(2.dp)),
                                    color = MethingsColors.Cyan,
                                    trackColor = MethingsColors.Border,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CliBrandIcon(cli: CliHarness) {
    val resId = when (cli) {
        CliHarness.ANTIGRAVITY -> R.drawable.ic_brand_antigravity
        CliHarness.CLAUDE -> R.drawable.ic_brand_claude
        CliHarness.CODEX -> R.drawable.ic_brand_codex
    }
    val tileBg = when (cli) {
        CliHarness.ANTIGRAVITY -> Color.White
        CliHarness.CLAUDE -> Color(0xFFD97757)
        CliHarness.CODEX -> Color.White
    }
    val innerPad = when (cli) {
        CliHarness.CLAUDE -> 0.dp
        else -> 4.dp
    }
    Surface(
        modifier = Modifier.size(34.dp),
        color = tileBg,
        shape = RoundedCornerShape(9.dp),
        border = BorderStroke(1.dp, MethingsColors.Border),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPad),
            contentAlignment = Alignment.Center,
        ) {
            Image(
                painter = painterResource(id = resId),
                contentDescription = cli.displayName,
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

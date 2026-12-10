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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import jp.espresso3389.methings.service.TermuxBootstrapManager
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import jp.espresso3389.methings.MethingsApp
import jp.espresso3389.methings.accessibility.AgentAccessibilityService
import jp.espresso3389.methings.notification.AgentNotificationListener
import jp.espresso3389.methings.ui.theme.MethingsColors
import jp.espresso3389.methings.ui.theme.PanelCard
import jp.espresso3389.methings.ui.theme.SectionLabel
import jp.espresso3389.methings.ui.theme.StatusPill
import jp.espresso3389.methings.ui.theme.TerminalBox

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
    val settings by app.settingsStore.settings.collectAsState()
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

    return remember(resumeTick, a11y, notif, settings.apiKey) {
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
        SetupSnapshot(
            accessibilityReady = a11y != null,
            notificationsReady = notif != null,
            batteryUnrestricted = batteryOk,
            postNotificationsGranted = postNotifOk,
            cameraGranted = cameraOk,
            locationGranted = locationOk,
            overlayGranted = overlayOk,
            apiKeyConfigured = settings.apiKey.isNotBlank(),
        )
    }
}

@Composable
fun SetupScreen(
    app: MethingsApp,
    snapshot: SetupSnapshot,
    onGoToSettings: () -> Unit,
    onRequestRuntimePermissions: (Array<String>) -> Unit,
) {
    val context = LocalContext.current
    val pkg = context.packageName
    val allReady = snapshot.completedCount == snapshot.totalCount

    val adbOneLiner = """
        adb shell appops set $pkg ACCESS_RESTRICTED_SETTINGS allow
        adb shell settings put secure enabled_accessibility_services $pkg/jp.espresso3389.methings.accessibility.AgentAccessibilityService
        adb shell settings put secure accessibility_enabled 1
        adb shell cmd notification allow_listener $pkg/jp.espresso3389.methings.notification.AgentNotificationListener
        adb shell dumpsys deviceidle whitelist +$pkg
    """.trimIndent()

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
                        text = if (allReady) "All Systems Online" else "Setup Checklist",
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
                    "すべての権限と設定が完了しています。Agent タブから自律操作を始められます。"
                } else {
                    "各項目のボタンから設定を開いて戻ると、自動で状態が更新されます。"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MethingsColors.TextSecondary,
            )
        }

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

        SetupItemCard(
            title = "8. LLM API キー設定",
            description = "Gemini / Claude / OpenAI などの API キーを設定します。",
            ready = snapshot.apiKeyConfigured,
            actionLabel = "開く",
            onAction = onGoToSettings,
        )

        // External CLI Harness (Termux + Claude Code / Codex + me.things MCP)
        TermuxCliHarnessCard(
            app = app,
            onRequestRunCommandPermission = {
                onRequestRuntimePermissions(arrayOf(TermuxBootstrapManager.PERM_RUN_COMMAND))
            },
        )

        // Unverified developer helper
        PanelCard {
            SectionLabel("Install Protection")
            Text(
                text = "「未確認のデベロッパー」で更新が止められる場合",
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                color = MethingsColors.TextPrimary,
            )
            Text(
                text = "• 警告画面の「詳細」→「インストールする」を選択\n" +
                    "• それでも不可な場合は Play プロテクト設定を確認するか、PC から ADB で上書きインストールしてください",
                style = MaterialTheme.typography.bodySmall,
                color = MethingsColors.TextSecondary,
            )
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

        // ADB Bootstrap Card
        PanelCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column {
                    SectionLabel("Developer Fast-Path")
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = "PC (ADB) 一発セットアップ",
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = MethingsColors.TextPrimary,
                    )
                }
                IconButton(onClick = {
                    copyToClipboard(context, "adb_setup", adbOneLiner)
                    Toast.makeText(context, "ADB commands copied", Toast.LENGTH_SHORT).show()
                }) {
                    Icon(Icons.Default.ContentCopy, contentDescription = "Copy ADB commands", tint = MethingsColors.Cyan)
                }
            }
            Text(
                text = "PC 接続時は .\\scripts\\adb_setup.ps1（または下のコマンド）で全権限を一括有効化できます。",
                style = MaterialTheme.typography.bodySmall,
                color = MethingsColors.TextSecondary,
            )
            TerminalBox(text = adbOneLiner)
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
    val scope = rememberCoroutineScope()
    val termuxState by app.termuxBootstrap.status.collectAsState()

    LaunchedEffect(Unit) {
        app.termuxBootstrap.refreshStatus()
    }

    PanelCard {
        SectionLabel("External CLI Harness (MCP)")
        Text(
            text = "Termux + Claude Code / Codex 自動構築",
            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
            color = MethingsColors.TextPrimary,
        )
        Text(
            text = "出来合いの CLI ハーネス（Claude Code / Codex）を Termux (Ubuntu arm64) に自動導入し、" +
                "me.things の MCP サーバー（${TermuxBootstrapManager.MCP_URL}）へ接続します。",
            style = MaterialTheme.typography.bodySmall,
            color = MethingsColors.TextSecondary,
        )

        // Status chips
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val termuxText = if (termuxState.termuxInstalled) {
                "Termux: ${termuxState.termuxVersion ?: "OK"}"
            } else {
                "Termux: 未導入"
            }
            Surface(
                color = if (termuxState.termuxInstalled) MethingsColors.Emerald.copy(alpha = 0.14f) else MethingsColors.AmberDim,
                shape = RoundedCornerShape(8.dp),
            ) {
                Text(
                    text = termuxText,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    fontSize = 11.sp,
                    color = if (termuxState.termuxInstalled) MethingsColors.Emerald else MethingsColors.Amber,
                )
            }
            Surface(
                color = if (termuxState.runCommandGranted) MethingsColors.Emerald.copy(alpha = 0.14f) else MethingsColors.AmberDim,
                shape = RoundedCornerShape(8.dp),
            ) {
                Text(
                    text = if (termuxState.runCommandGranted) "RUN_COMMAND: 許可済" else "RUN_COMMAND: 未許可",
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    fontSize = 11.sp,
                    color = if (termuxState.runCommandGranted) MethingsColors.Emerald else MethingsColors.Amber,
                )
            }
        }

        if (termuxState.downloadProgress != null) {
            LinearProgressIndicator(
                progress = { (termuxState.downloadProgress ?: 0) / 100f },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(6.dp)
                    .clip(RoundedCornerShape(3.dp)),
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

        // Step 1 & 2 buttons
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Button(
                modifier = Modifier.weight(1f),
                enabled = !termuxState.busy,
                shape = RoundedCornerShape(10.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (termuxState.termuxInstalled) MethingsColors.Border else MethingsColors.Cyan,
                    contentColor = if (termuxState.termuxInstalled) MethingsColors.TextPrimary else Color(0xFF04131D),
                ),
                onClick = {
                    scope.launch {
                        app.termuxBootstrap.downloadAndInstallTermux()
                    }
                },
            ) {
                Text(
                    text = if (termuxState.termuxInstalled) "① Termux再導入" else "① Termux導入",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }

            OutlinedButton(
                modifier = Modifier.weight(1f),
                enabled = termuxState.termuxInstalled && !termuxState.busy,
                shape = RoundedCornerShape(10.dp),
                onClick = {
                    if (!termuxState.runCommandGranted) {
                        onRequestRunCommandPermission()
                    }
                    app.termuxBootstrap.copyEnableExternalAppsAndOpenTermux()
                    Toast.makeText(
                        context,
                        "許可コマンドをコピーしました。Termuxで貼り付けてEnterを押してください",
                        Toast.LENGTH_LONG,
                    ).show()
                },
            ) {
                Text("② 外部実行を許可", fontSize = 12.sp)
            }
        }

        // Step 3: Full automated Ubuntu + Claude + Codex + MCP bootstrap
        Button(
            modifier = Modifier.fillMaxWidth(),
            enabled = termuxState.termuxInstalled && !termuxState.busy,
            shape = RoundedCornerShape(10.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = MethingsColors.Emerald,
                contentColor = Color(0xFF041A13),
            ),
            onClick = {
                app.termuxBootstrap.refreshStatus()
                if (!app.termuxBootstrap.status.value.runCommandGranted) {
                    onRequestRunCommandPermission()
                    Toast.makeText(context, "まず RUN_COMMAND 権限を許可してください", Toast.LENGTH_SHORT).show()
                } else {
                    app.termuxBootstrap.runBootstrapInTermux(installClaude = true, installCodex = true)
                }
            },
        ) {
            Text(
                text = "③ Ubuntu + Claude / Codex + MCP を全自動構築",
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }

        // Step 4: Launchers
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(
                modifier = Modifier.weight(1f),
                enabled = termuxState.termuxInstalled && !termuxState.busy,
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, MethingsColors.Cyan.copy(alpha = 0.5f)),
                onClick = { app.termuxBootstrap.launchClaudeInTermux() },
            ) {
                Text("Claude 起動", color = MethingsColors.Cyan, fontSize = 12.sp)
            }
            OutlinedButton(
                modifier = Modifier.weight(1f),
                enabled = termuxState.termuxInstalled && !termuxState.busy,
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, MethingsColors.Cyan.copy(alpha = 0.5f)),
                onClick = { app.termuxBootstrap.launchCodexInTermux() },
            ) {
                Text("Codex 起動", color = MethingsColors.Cyan, fontSize = 12.sp)
            }
        }
    }
}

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
import androidx.compose.foundation.background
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
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import jp.espresso3389.methings.MethingsApp
import jp.espresso3389.methings.accessibility.AgentAccessibilityService
import jp.espresso3389.methings.notification.AgentNotificationListener

data class SetupSnapshot(
    val accessibilityReady: Boolean,
    val notificationsReady: Boolean,
    val batteryUnrestricted: Boolean,
    val postNotificationsGranted: Boolean,
    val overlayGranted: Boolean,
    val apiKeyConfigured: Boolean,
) {
    val completedCount: Int
        get() = listOf(
            accessibilityReady,
            notificationsReady,
            batteryUnrestricted,
            postNotificationsGranted,
            overlayGranted,
            apiKeyConfigured,
        ).count { it }

    val totalCount: Int get() = 6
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

    // Re-evaluated whenever resumeTick, a11y, notif, or settings changes
    return remember(resumeTick, a11y, notif, settings.apiKey) {
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val batteryOk = pm.isIgnoringBatteryOptimizations(context.packageName)
        val postNotifOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        val overlayOk = Settings.canDrawOverlays(context)
        SetupSnapshot(
            accessibilityReady = a11y != null,
            notificationsReady = notif != null,
            batteryUnrestricted = batteryOk,
            postNotificationsGranted = postNotifOk,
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
    onRequestPostNotifications: () -> Unit,
) {
    val context = LocalContext.current
    val pkg = context.packageName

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
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Progress overview card
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Setup Checklist (${snapshot.completedCount} / ${snapshot.totalCount})",
                    style = MaterialTheme.typography.titleMedium,
                )
                LinearProgressIndicator(
                    progress = { snapshot.completedCount.toFloat() / snapshot.totalCount.toFloat() },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = if (snapshot.completedCount == snapshot.totalCount) {
                        "すべてのセットアップが完了しています。Agent タブから自律操作を始められます。"
                    } else {
                        "各項目のボタンから設定を開いて戻ると、自動で状態が更新されます。"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // Restricted Settings helper (shown prominently when A11y or Notif is still off)
        if (!snapshot.accessibilityReady || !snapshot.notificationsReady) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer),
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Android 13+「制限付き設定」の解除手順",
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Text(
                        text = "サイドロード時は OS がユーザー補助・通知アクセスをブロックします。\n" +
                            "① まず下の「ユーザー補助を開く」で一度警告を表示する\n" +
                            "② 次に「アプリ情報を開く」→「制限付き設定を許可」をON（Android 13-14は右上︙、Android 15+は画面最下部）\n" +
                            "③ もう一度ユーザー補助・通知アクセスをONにする",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = {
                            context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                        }) { Text("① ユーザー補助") }
                        Button(onClick = {
                            val intent = Intent(
                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.fromParts("package", pkg, null)
                            )
                            context.startActivity(intent)
                        }) { Text("② アプリ情報") }
                    }
                }
            }
        }

        // Individual checklist items
        SetupItemCard(
            title = "1. ユーザー補助 (AccessibilityService)",
            description = "画面のUIツリー取得・スクリーンショット・タップ/スワイプ/文字入力に必要です。",
            ready = snapshot.accessibilityReady,
            actionLabel = "設定を開く",
            onAction = { context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) },
        )

        SetupItemCard(
            title = "2. 通知へのアクセス (NotificationListener)",
            description = "届いた通知をAIが読み取り、M5Stack表示や自動応答に使うために必要です。",
            ready = snapshot.notificationsReady,
            actionLabel = "設定を開く",
            onAction = { context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) },
        )

        SetupItemCard(
            title = "3. バッテリー最適化の除外",
            description = "他アプリ操作中やバックグラウンド待機中にOSから強制終了されないようにします。",
            ready = snapshot.batteryUnrestricted,
            actionLabel = "除外を許可",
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
            title = "4. 通知権限 (フォアグラウンド常駐)",
            description = "エージェント実行中ステータスを通知バーに常駐表示します。",
            ready = snapshot.postNotificationsGranted,
            actionLabel = "許可する",
            onAction = onRequestPostNotifications,
        )

        SetupItemCard(
            title = "5. 他のアプリの上に重ねて表示 (Overlay)",
            description = "今後のフローティング停止ボタンやステータス表示に使用します（任意）。",
            ready = snapshot.overlayGranted,
            actionLabel = "設定を開く",
            onAction = {
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$pkg")
                )
                context.startActivity(intent)
            },
        )

        SetupItemCard(
            title = "6. LLM API キー設定",
            description = "Claude / OpenAI / Gemini などの API キーを設定します。",
            ready = snapshot.apiKeyConfigured,
            actionLabel = "Settings へ",
            onAction = onGoToSettings,
        )

        // ADB one-command shortcut card
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("「未確認のデベロッパー」で更新が止められる場合", style = MaterialTheme.typography.titleSmall)
                Text(
                    text = "野良ビルド（未登録署名）のAPKは Android のデベロッパー確認／Play プロテクトでブロックされることがあります。\n" +
                        "• インストール警告画面の「詳細」→「インストールする」\n" +
                        "• 「不明なアプリのインストール」を許可\n" +
                        "• それでも不可な場合は Play プロテクト設定を確認するか、下の ADB コマンドで上書きインストールしてください（ADB経由はデベロッパー確認の対象外です）。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = {
                        context.startActivity(app.appUpdater.createInstallPermissionIntent())
                    }) { Text("不明なアプリ許可") }
                    OutlinedButton(onClick = {
                        val playProtect = Intent().apply {
                            component = ComponentName(
                                "com.google.android.gms",
                                "com.google.android.gms.security.settings.VerifyAppsSettingsActivity"
                            )
                        }
                        runCatching { context.startActivity(playProtect) }.onFailure {
                            context.startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS))
                        }
                    }) { Text("Play プロテクト設定") }
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("PC (ADB) から一発セットアップ", style = MaterialTheme.typography.titleSmall)
                    IconButton(onClick = {
                        copyToClipboard(context, "adb_setup", adbOneLiner)
                        Toast.makeText(context, "ADB commands copied", Toast.LENGTH_SHORT).show()
                    }) {
                        Icon(Icons.Default.ContentCopy, contentDescription = "Copy ADB commands")
                    }
                }
                Text(
                    text = "PCに繋いでいるならリポジトリの .\\scripts\\adb_setup.ps1（または下のコマンド）で制限付き設定〜全サービス有効化まで一括完了できます。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = adbOneLiner,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(6.dp))
                        .padding(8.dp),
                )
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
    Card(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = if (ready) Icons.Default.CheckCircle else Icons.Default.Warning,
                contentDescription = null,
                tint = if (ready) Color(0xFF4CAF50) else Color(0xFFFFB74D),
            )
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.height(2.dp))
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.width(8.dp))
            if (ready) {
                OutlinedButton(onClick = onAction) { Text("OK") }
            } else {
                Button(onClick = onAction) { Text(actionLabel) }
            }
        }
    }
}

private fun copyToClipboard(context: Context, label: String, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText(label, text))
}

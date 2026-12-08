package jp.espresso3389.methings.ui

import android.content.ComponentName
import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import jp.espresso3389.methings.BuildConfig
import jp.espresso3389.methings.MethingsApp
import jp.espresso3389.methings.agent.DEFAULT_LLM_PRESETS
import jp.espresso3389.methings.agent.LlmProvider
import jp.espresso3389.methings.update.UpdateCheckResult
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(app: MethingsApp) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val current by app.settingsStore.settings.collectAsState()

    var provider by remember(current) { mutableStateOf(current.provider) }
    var apiKey by remember(current) { mutableStateOf(current.apiKey) }
    var baseUrl by remember(current) { mutableStateOf(current.baseUrl) }
    var model by remember(current) { mutableStateOf(current.model) }
    var systemPrompt by remember(current) { mutableStateOf(current.systemPrompt) }
    var updateServerUrl by remember(current) { mutableStateOf(current.updateServerUrl) }

    var statusMsg by remember { mutableStateOf("") }
    var testing by remember { mutableStateOf(false) }

    var checkingUpdate by remember { mutableStateOf(false) }
    var downloadingUpdate by remember { mutableStateOf(false) }
    var downloadProgress by remember { mutableIntStateOf(0) }
    var updateResult by remember { mutableStateOf<UpdateCheckResult?>(null) }
    var updateStatusMsg by remember { mutableStateOf("") }

    fun saveCurrent() {
        app.settingsStore.update(
            current.copy(
                provider = provider,
                apiKey = apiKey,
                baseUrl = baseUrl,
                model = model,
                systemPrompt = systemPrompt,
                updateServerUrl = updateServerUrl,
            )
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("Quick Presets", style = MaterialTheme.typography.titleSmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (preset in DEFAULT_LLM_PRESETS) {
                FilterChip(
                    selected = provider == preset.provider && baseUrl == preset.baseUrl && model == preset.model,
                    onClick = {
                        provider = preset.provider
                        baseUrl = preset.baseUrl
                        model = preset.model
                    },
                    label = { Text(preset.label) },
                )
            }
        }

        Text("Protocol", style = MaterialTheme.typography.labelMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (p in LlmProvider.entries) {
                FilterChip(
                    selected = provider == p,
                    onClick = { provider = p },
                    label = { Text(p.id) },
                )
            }
        }

        OutlinedTextField(
            value = apiKey,
            onValueChange = { apiKey = it },
            label = { Text("API Key") },
            visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
        )

        OutlinedTextField(
            value = baseUrl,
            onValueChange = { baseUrl = it },
            label = { Text("Base URL") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
        )

        OutlinedTextField(
            value = model,
            onValueChange = { model = it },
            label = { Text("Model") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
        )

        OutlinedTextField(
            value = systemPrompt,
            onValueChange = { systemPrompt = it },
            label = { Text("System Prompt") },
            modifier = Modifier.fillMaxWidth(),
            minLines = 5,
            maxLines = 10,
        )

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                saveCurrent()
                statusMsg = "Saved!"
            }) { Text("Save") }

            OutlinedButton(
                enabled = !testing,
                onClick = {
                    val candidate = current.copy(
                        provider = provider,
                        apiKey = apiKey.trim(),
                        baseUrl = baseUrl.trim(),
                        model = model.trim(),
                        systemPrompt = systemPrompt,
                        updateServerUrl = updateServerUrl.trim(),
                    )
                    app.settingsStore.update(candidate)
                    testing = true
                    statusMsg = "Testing API connection..."
                    scope.launch {
                        val res = app.llmClient.testConnection(candidate)
                        statusMsg = res.fold(
                            onSuccess = { "OK: $it" },
                            onFailure = { "Error: ${it.message}" },
                        )
                        testing = false
                    }
                }
            ) { Text(if (testing) "Testing..." else "Test Connection") }
        }

        if (statusMsg.isNotEmpty()) {
            Text(statusMsg, style = MaterialTheme.typography.bodySmall)
        }

        HorizontalDivider(modifier = Modifier.padding(vertical = 6.dp))

        // Semi-manual App Update card (Cloudflare Worker)
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("App Update (Cloudflare Worker)", style = MaterialTheme.typography.titleSmall)
                Text(
                    text = "Current: v${BuildConfig.VERSION_NAME} (code ${BuildConfig.VERSION_CODE})",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                OutlinedTextField(
                    value = updateServerUrl,
                    onValueChange = { updateServerUrl = it },
                    label = { Text("Update Server URL") },
                    placeholder = { Text("https://methings-v2-updates.<subdomain>.workers.dev") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        enabled = !checkingUpdate && !downloadingUpdate && updateServerUrl.isNotBlank(),
                        onClick = {
                            saveCurrent()
                            checkingUpdate = true
                            updateStatusMsg = "Checking latest.json..."
                            scope.launch {
                                val res = app.appUpdater.checkForUpdate(updateServerUrl)
                                res.fold(
                                    onSuccess = { check ->
                                        updateResult = check
                                        updateStatusMsg = if (check.hasUpdate) {
                                            "Update available: v${check.manifest.versionName} (code ${check.manifest.versionCode})"
                                        } else {
                                            "Up to date (latest: v${check.manifest.versionName} / code ${check.manifest.versionCode})"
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
                    ) { Text(if (checkingUpdate) "Checking..." else "Check for Update") }
                }

                val check = updateResult
                if (check != null) {
                    val m = check.manifest
                    val sizeMb = if (m.sizeBytes > 0) "%.2f MB".format(m.sizeBytes / 1024.0 / 1024.0) else "unknown size"
                    Text(
                        text = buildString {
                            appendLine("Latest: v${m.versionName} (code ${m.versionCode}) • $sizeMb")
                            if (m.notes.isNotBlank()) appendLine(m.notes)
                        }.trim(),
                        style = MaterialTheme.typography.bodySmall,
                    )

                    if (downloadingUpdate) {
                        LinearProgressIndicator(
                            progress = { downloadProgress / 100f },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Text("Downloading & verifying SHA-256... $downloadProgress%", style = MaterialTheme.typography.bodySmall)
                    } else {
                        Button(onClick = {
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
                        }) {
                            Text(if (check.hasUpdate) "Download & Install" else "Reinstall Latest APK")
                        }
                    }
                }

                if (updateStatusMsg.isNotEmpty()) {
                    Text(updateStatusMsg, style = MaterialTheme.typography.bodySmall)
                }

                Text(
                    text = "※「未確認のデベロッパーのアプリ」でブロックされる場合:\n" +
                        "• 警告ダイアログの「詳細」→「インストールする」を選択\n" +
                        "• それでも止められる場合は Play プロテクト設定を確認するか、PC から .\\scripts\\adb_setup.ps1 で上書きインストールしてください",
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
    }
}

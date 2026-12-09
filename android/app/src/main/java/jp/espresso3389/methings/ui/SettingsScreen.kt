package jp.espresso3389.methings.ui

import android.content.ComponentName
import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import jp.espresso3389.methings.BuildConfig
import jp.espresso3389.methings.MethingsApp
import jp.espresso3389.methings.agent.DEFAULT_LLM_PRESETS
import jp.espresso3389.methings.agent.LlmProvider
import jp.espresso3389.methings.ui.theme.MethingsColors
import jp.espresso3389.methings.ui.theme.PanelCard
import jp.espresso3389.methings.ui.theme.SectionLabel
import jp.espresso3389.methings.ui.theme.StatusPill
import jp.espresso3389.methings.ui.theme.TerminalBox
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
    var fastModel by remember(current) { mutableStateOf(current.fastModel) }
    var systemPrompt by remember(current) { mutableStateOf(current.systemPrompt) }
    var updateServerUrl by remember(current) { mutableStateOf(current.updateServerUrl) }
    var autonomousMode by remember(current) { mutableStateOf(current.autonomousMode) }

    var statusMsg by remember { mutableStateOf("") }
    var statusIsError by remember { mutableStateOf(false) }
    var testing by remember { mutableStateOf(false) }

    var checkingUpdate by remember { mutableStateOf(false) }
    var downloadingUpdate by remember { mutableStateOf(false) }
    var downloadProgress by remember { mutableIntStateOf(0) }
    var updateResult by remember { mutableStateOf<UpdateCheckResult?>(null) }
    var updateStatusMsg by remember { mutableStateOf("") }

    val chipColors = FilterChipDefaults.filterChipColors(
        containerColor = MethingsColors.SurfaceAlt,
        labelColor = MethingsColors.TextSecondary,
        selectedContainerColor = MethingsColors.CyanDim,
        selectedLabelColor = MethingsColors.Cyan,
    )
    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedBorderColor = MethingsColors.Cyan,
        unfocusedBorderColor = MethingsColors.BorderStrong,
        focusedContainerColor = MethingsColors.TerminalBg,
        unfocusedContainerColor = MethingsColors.TerminalBg,
        cursorColor = MethingsColors.Cyan,
    )

    fun saveCurrent() {
        app.settingsStore.update(
            current.copy(
                provider = provider,
                apiKey = apiKey,
                baseUrl = baseUrl,
                model = model,
                fastModel = fastModel,
                systemPrompt = systemPrompt,
                updateServerUrl = updateServerUrl,
                autonomousMode = autonomousMode,
            )
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        // LLM Provider Card
        PanelCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column {
                    SectionLabel("AI Brain")
                    Spacer(Modifier.height(2.dp))
                    Text(
                        "LLM Provider & API Key",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = MethingsColors.TextPrimary,
                    )
                }
                StatusPill(
                    label = if (apiKey.isNotBlank()) "KEY SET" else "NO KEY",
                    dotColor = if (apiKey.isNotBlank()) MethingsColors.Emerald else MethingsColors.Amber,
                    containerColor = if (apiKey.isNotBlank()) MethingsColors.EmeraldDim else MethingsColors.AmberDim,
                    textColor = if (apiKey.isNotBlank()) MethingsColors.Emerald else MethingsColors.Amber,
                )
            }

            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (preset in DEFAULT_LLM_PRESETS) {
                    FilterChip(
                        selected = provider == preset.provider && baseUrl == preset.baseUrl && model == preset.model,
                        colors = chipColors,
                        onClick = {
                            provider = preset.provider
                            baseUrl = preset.baseUrl
                            model = preset.model
                        },
                        label = { Text(preset.label, fontSize = 12.sp) },
                    )
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (p in LlmProvider.entries) {
                    FilterChip(
                        selected = provider == p,
                        colors = chipColors,
                        onClick = { provider = p },
                        label = { Text(p.id, fontFamily = FontFamily.Monospace, fontSize = 12.sp) },
                    )
                }
            }

            OutlinedTextField(
                value = apiKey,
                onValueChange = { apiKey = it },
                label = { Text("API Key") },
                visualTransformation = PasswordVisualTransformation(),
                colors = fieldColors,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
            )

            OutlinedTextField(
                value = baseUrl,
                onValueChange = { baseUrl = it },
                label = { Text("Base URL") },
                colors = fieldColors,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
            )

            OutlinedTextField(
                value = model,
                onValueChange = { model = it },
                label = { Text("Model") },
                colors = fieldColors,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
            )

            OutlinedTextField(
                value = fastModel,
                onValueChange = { fastModel = it },
                label = { Text("Fast Vision Model for ask_ai() (blank = auto)") },
                placeholder = { Text(current.resolvedFastModel(), color = MethingsColors.TextMuted) },
                colors = fieldColors,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
            )

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MethingsColors.Cyan,
                        contentColor = Color(0xFF04131D),
                    ),
                    onClick = {
                        saveCurrent()
                        statusIsError = false
                        statusMsg = "Settings saved."
                    }
                ) { Text("Save", fontWeight = FontWeight.SemiBold) }

                OutlinedButton(
                    enabled = !testing,
                    shape = RoundedCornerShape(12.dp),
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
                        statusIsError = false
                        statusMsg = "Testing API connection..."
                        scope.launch {
                            val res = app.llmClient.testConnection(candidate)
                            res.fold(
                                onSuccess = {
                                    statusIsError = false
                                    statusMsg = "OK: $it"
                                },
                                onFailure = {
                                    statusIsError = true
                                    statusMsg = "Error: ${it.message}"
                                },
                            )
                            testing = false
                        }
                    }
                ) { Text(if (testing) "Testing..." else "Test Connection") }
            }

            if (statusMsg.isNotEmpty()) {
                Text(
                    text = statusMsg,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (statusIsError) MethingsColors.Coral else MethingsColors.Emerald,
                )
            }
        }

        // System Prompt & Autonomy Card
        PanelCard {
            SectionLabel("Behavior")
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "Autonomous Mode (自律連続実行)",
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = MethingsColors.TextPrimary,
                    )
                    Text(
                        "途中で「続けますか？」と止まらず、完了までツールを連続実行します。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MethingsColors.TextSecondary,
                    )
                }
                Switch(
                    checked = autonomousMode,
                    onCheckedChange = {
                        autonomousMode = it
                        app.settingsStore.update(current.copy(autonomousMode = it))
                    },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = Color(0xFF041A13),
                        checkedTrackColor = MethingsColors.Emerald,
                    ),
                )
            }
            Text(
                "System Prompt",
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                color = MethingsColors.TextPrimary,
            )
            OutlinedTextField(
                value = systemPrompt,
                onValueChange = { systemPrompt = it },
                colors = fieldColors,
                shape = RoundedCornerShape(12.dp),
                textStyle = MaterialTheme.typography.bodySmall.copy(color = MethingsColors.TextPrimary),
                modifier = Modifier.fillMaxWidth(),
                minLines = 4,
                maxLines = 10,
            )
        }

        // OTA Update Card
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
                        "App Update (Cloudflare Worker)",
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
                colors = fieldColors,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
            )

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    enabled = !checkingUpdate && !downloadingUpdate && updateServerUrl.isNotBlank(),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MethingsColors.Cyan,
                        contentColor = Color(0xFF04131D),
                    ),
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
                ) { Text(if (checkingUpdate) "Checking..." else "Check for Update", fontWeight = FontWeight.SemiBold) }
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
                        shape = RoundedCornerShape(12.dp),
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
                            if (check.hasUpdate) "Download & Install" else "Reinstall Latest APK",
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
                ) { Text("Play プロテクト設定", fontSize = 12.sp) }
            }
        }
    }
}

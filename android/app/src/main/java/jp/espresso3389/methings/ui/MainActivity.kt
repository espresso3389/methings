package jp.espresso3389.methings.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings
import android.util.Base64
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Compress
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.PlayCircleOutline
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import jp.espresso3389.methings.R
import jp.espresso3389.methings.service.CliHarness
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import jp.espresso3389.methings.MethingsApp
import jp.espresso3389.methings.agent.ChatEntry
import jp.espresso3389.methings.agent.ChatRole
import jp.espresso3389.methings.agent.PendingAttachment
import jp.espresso3389.methings.service.AgentForegroundService
import jp.espresso3389.methings.ui.theme.MethingsColors
import jp.espresso3389.methings.ui.theme.MethingsTheme
import jp.espresso3389.methings.ui.theme.StatusPill
import jp.espresso3389.methings.ui.theme.TerminalBox
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

class MainActivity : ComponentActivity() {

    private val requestRuntimePermissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
        )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            requestRuntimePermissions.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
        }
        AgentForegroundService.start(this)

        val app = application as MethingsApp
        setContent {
            MethingsTheme {
                MethingsRootScreen(
                    app = app,
                    onRequestRuntimePermissions = { perms ->
                        requestRuntimePermissions.launch(perms)
                    }
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MethingsRootScreen(
    app: MethingsApp,
    onRequestRuntimePermissions: (Array<String>) -> Unit,
) {
    val setupSnapshot = rememberSetupSnapshot(app)
    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
    val drawerScope = rememberCoroutineScope()
    var selectedTab by remember { mutableIntStateOf(0) }
    val statusText by app.agentRunner.statusText.collectAsState()
    val isRunning by app.agentRunner.isRunning.collectAsState()
    val termuxState by app.termuxBootstrap.status.collectAsState()
    var showAgentPicker by remember { mutableStateOf(false) }
    val arState by app.toolRegistry.arCoreSlam.liveState.collectAsState()
    val keepAwake = isRunning || arState.running
    val rootView = LocalView.current
    DisposableEffect(rootView, keepAwake) {
        rootView.keepScreenOn = keepAwake
        onDispose { rootView.keepScreenOn = false }
    }
    val remainingSetup = setupSnapshot.totalCount - setupSnapshot.completedCount

    ModalNavigationDrawer(
        drawerState = drawerState,
        drawerContent = {
            SessionDrawerContent(
                app = app,
                onCloseDrawer = { drawerScope.launch { drawerState.close() } },
                onSelectAgentTab = { selectedTab = 0 },
            )
        },
    ) {
        Scaffold(
            containerColor = MethingsColors.Bg,
            topBar = {
                Column {
                    TopAppBar(
                        colors = TopAppBarDefaults.topAppBarColors(
                            containerColor = MethingsColors.Bg,
                            titleContentColor = MethingsColors.TextPrimary,
                        ),
                        navigationIcon = {
                            IconButton(onClick = { drawerScope.launch { drawerState.open() } }) {
                                Icon(
                                    Icons.Default.Menu,
                                    contentDescription = "Sessions & Memory",
                                    tint = MethingsColors.TextPrimary,
                                )
                            }
                        },
                        title = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = "me.things",
                                style = MaterialTheme.typography.titleLarge.copy(
                                    fontWeight = FontWeight.Bold,
                                    letterSpacing = (-0.5).sp,
                                ),
                            )
                            Spacer(Modifier.width(8.dp))
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(MethingsColors.CyanDim)
                                    .border(1.dp, MethingsColors.CyanBorder, RoundedCornerShape(6.dp))
                                    .padding(horizontal = 6.dp, vertical = 2.dp)
                            ) {
                                Text(
                                    text = "v2",
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = MethingsColors.Cyan,
                                )
                            }
                            Spacer(Modifier.width(10.dp))
                            StatusPill(
                                label = if (isRunning) statusText.take(18) else "READY",
                                dotColor = if (isRunning) MethingsColors.Cyan else MethingsColors.Emerald,
                                containerColor = if (isRunning) MethingsColors.CyanDim else MethingsColors.EmeraldDim,
                                textColor = if (isRunning) MethingsColors.Cyan else MethingsColors.Emerald,
                            )
                        }
                    },
                    actions = {
                        if (selectedTab == 0) {
                            val activeCli = termuxState.selectedCli
                            val activeIconRes = when (activeCli) {
                                CliHarness.ANTIGRAVITY -> R.drawable.ic_brand_antigravity
                                CliHarness.CLAUDE -> R.drawable.ic_brand_claude
                                CliHarness.CODEX -> R.drawable.ic_brand_codex
                            }
                            IconButton(
                                enabled = !isRunning,
                                onClick = {
                                    app.termuxBootstrap.fetchAgyModelsIfNeeded(force = false)
                                    showAgentPicker = true
                                },
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(28.dp)
                                        .clip(RoundedCornerShape(8.dp))
                                        .border(1.dp, MethingsColors.CyanBorder, RoundedCornerShape(8.dp)),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Image(
                                        painter = painterResource(id = activeIconRes),
                                        contentDescription = "Switch agent & model",
                                        modifier = Modifier
                                            .size(24.dp)
                                            .clip(RoundedCornerShape(6.dp)),
                                        contentScale = ContentScale.Crop,
                                    )
                                }
                            }
                            IconButton(
                                enabled = !isRunning,
                                onClick = { app.agentRunner.compactNow() },
                            ) {
                                Icon(
                                    Icons.Default.Compress,
                                    contentDescription = "Compact context",
                                    tint = if (isRunning) MethingsColors.TextMuted else MethingsColors.Cyan,
                                )
                            }
                            IconButton(onClick = { app.agentRunner.clearHistory() }) {
                                Icon(
                                    Icons.Default.DeleteOutline,
                                    contentDescription = "Clear chat",
                                    tint = MethingsColors.TextSecondary,
                                )
                            }
                        }
                    }
                )
                HorizontalDivider(color = MethingsColors.Border, thickness = 1.dp)
            }
        },
        bottomBar = {
            Column {
                HorizontalDivider(color = MethingsColors.Border, thickness = 1.dp)
                NavigationBar(
                    containerColor = Color(0xFF0C0F16),
                    tonalElevation = 0.dp,
                ) {
                    val navColors = NavigationBarItemDefaults.colors(
                        selectedIconColor = MethingsColors.Cyan,
                        selectedTextColor = MethingsColors.Cyan,
                        indicatorColor = MethingsColors.CyanDim,
                        unselectedIconColor = MethingsColors.TextMuted,
                        unselectedTextColor = MethingsColors.TextMuted,
                    )
                    NavigationBarItem(
                        selected = selectedTab == 0,
                        onClick = { selectedTab = 0 },
                        colors = navColors,
                        icon = { Icon(Icons.AutoMirrored.Filled.Chat, contentDescription = null) },
                        label = { Text("Agent", fontSize = 10.sp) }
                    )
                    NavigationBarItem(
                        selected = selectedTab == 1,
                        onClick = { selectedTab = 1 },
                        colors = navColors,
                        icon = { Icon(Icons.Default.PlayCircleOutline, contentDescription = null) },
                        label = { Text("Programs", fontSize = 10.sp) }
                    )
                    NavigationBarItem(
                        selected = selectedTab == 2,
                        onClick = { selectedTab = 2 },
                        colors = navColors,
                        icon = { Icon(Icons.Default.Memory, contentDescription = null) },
                        label = { Text("USB/M5", fontSize = 10.sp) }
                    )
                    NavigationBarItem(
                        selected = selectedTab == 3,
                        onClick = { selectedTab = 3 },
                        colors = navColors,
                        icon = {
                            BadgedBox(
                                badge = {
                                    if (remainingSetup > 0) {
                                        Badge(
                                            containerColor = MethingsColors.Amber,
                                            contentColor = Color(0xFF1A1202),
                                        ) { Text("$remainingSetup") }
                                    }
                                }
                            ) {
                                Icon(Icons.Default.Settings, contentDescription = null)
                            }
                        },
                        label = { Text("Settings", fontSize = 10.sp) }
                    )
                }
            }
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .consumeWindowInsets(padding)
                .imePadding()
        ) {
            when (selectedTab) {
                0 -> ChatTab(
                    app = app,
                    setupSnapshot = setupSnapshot,
                    onOpenSetup = { selectedTab = 3 },
                )
                1 -> ProgramsScreen(app)
                2 -> DeviceUsbScreen(app)
                3 -> SetupScreen(
                    app = app,
                    snapshot = setupSnapshot,
                    onRequestRuntimePermissions = onRequestRuntimePermissions,
                )
            }
        }
    }
    }

    if (showAgentPicker) {
        AgentAndModelPickerDialog(
            app = app,
            onDismiss = { showAgentPicker = false },
            onOpenSetup = {
                showAgentPicker = false
                selectedTab = 3
            },
        )
    }
}

@Composable
private fun AgentAndModelPickerDialog(
    app: MethingsApp,
    onDismiss: () -> Unit,
    onOpenSetup: () -> Unit,
) {
    val termuxState by app.termuxBootstrap.status.collectAsState()
    val selectedCli = termuxState.selectedCli
    val currentModel = termuxState.selectedModels[selectedCli].orEmpty()
    var customModel by remember(selectedCli, currentModel) { mutableStateOf(currentModel) }

    val modelOptions: List<Pair<String, String>> = when (selectedCli) {
        CliHarness.ANTIGRAVITY -> {
            val dynamic = termuxState.availableAgyModels
            val base = if (dynamic.isNotEmpty()) dynamic else listOf(
                "gemini-4-neon-high" to "Gemini 4 Neon (High)",
                "gemini-4-neon-medium" to "Gemini 4 Neon (Medium)",
                "gemini-4-carbon-medium" to "Gemini 4 Carbon (Medium)",
                "claude-opus-5-5-medium" to "Claude Opus 5.5 (Medium)",
                "claude-sonnet-5-5-medium" to "Claude Sonnet 5.5 (Medium)",
            )
            listOf("" to "デフォルト (CLI設定)") + base
        }
        CliHarness.CLAUDE -> listOf(
            "" to "デフォルト (CLI設定)",
            "opus" to "Claude Opus (最新)",
            "sonnet" to "Claude Sonnet (最新)",
            "haiku" to "Claude Haiku (高速)",
        )
        CliHarness.CODEX -> listOf(
            "" to "デフォルト (CLI設定)",
            "gpt-5.4" to "GPT-5.4",
            "gpt-5.3-codex" to "GPT-5.3 Codex",
            "gpt-5.2-codex" to "GPT-5.2 Codex",
            "gpt-5-mini" to "GPT-5 Mini (高速)",
            "o3" to "o3",
        )
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("エージェント / モデル選択", fontSize = 16.sp, fontWeight = FontWeight.SemiBold) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "エージェント",
                    style = MaterialTheme.typography.labelMedium,
                    color = MethingsColors.Cyan,
                )
                CliHarness.entries.forEach { cli ->
                    val authed = cli in termuxState.authenticatedClis
                    val isSelected = cli == selectedCli
                    val iconRes = when (cli) {
                        CliHarness.ANTIGRAVITY -> R.drawable.ic_brand_antigravity
                        CliHarness.CLAUDE -> R.drawable.ic_brand_claude
                        CliHarness.CODEX -> R.drawable.ic_brand_codex
                    }
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .clickable(enabled = authed) {
                                app.termuxBootstrap.selectActiveCli(cli)
                                if (cli == CliHarness.ANTIGRAVITY) {
                                    app.termuxBootstrap.fetchAgyModelsIfNeeded(force = false)
                                }
                            },
                        color = if (isSelected) MethingsColors.CyanDim else MethingsColors.Surface,
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(
                            1.dp,
                            if (isSelected) MethingsColors.Cyan else MethingsColors.Border,
                        ),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Image(
                                painter = painterResource(id = iconRes),
                                contentDescription = cli.displayName,
                                modifier = Modifier
                                    .size(22.dp)
                                    .clip(RoundedCornerShape(5.dp)),
                                contentScale = ContentScale.Crop,
                            )
                            Spacer(Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = cli.displayName,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (authed) MethingsColors.TextPrimary else MethingsColors.TextMuted,
                                )
                                val cliModel = termuxState.selectedModels[cli]
                                Text(
                                    text = if (!authed) "未サインイン (Settingsで設定)" else (cliModel?.ifBlank { null } ?: "デフォルトモデル"),
                                    fontSize = 11.sp,
                                    color = if (authed) MethingsColors.TextSecondary else MethingsColors.Amber,
                                )
                            }
                            if (isSelected) {
                                Icon(
                                    imageVector = Icons.Default.Check,
                                    contentDescription = null,
                                    tint = MethingsColors.Cyan,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    }
                }

                HorizontalDivider(color = MethingsColors.Border)

                Text(
                    text = "モデル (${selectedCli.displayName})",
                    style = MaterialTheme.typography.labelMedium,
                    color = MethingsColors.Cyan,
                )
                modelOptions.forEach { (id, label) ->
                    val active = currentModel == id
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .clickable {
                                app.termuxBootstrap.selectModelForCli(selectedCli, id)
                                customModel = id
                            },
                        color = if (active) MethingsColors.EmeraldDim else Color(0xFF0E131D),
                        shape = RoundedCornerShape(8.dp),
                        border = BorderStroke(
                            1.dp,
                            if (active) MethingsColors.Emerald else MethingsColors.Border,
                        ),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = label,
                                    fontSize = 12.sp,
                                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                    color = if (active) MethingsColors.Emerald else MethingsColors.TextPrimary,
                                )
                                if (id.isNotEmpty() && id != label) {
                                    Text(
                                        text = id,
                                        fontSize = 10.sp,
                                        fontFamily = FontFamily.Monospace,
                                        color = MethingsColors.TextSecondary,
                                    )
                                }
                            }
                            if (active) {
                                Icon(
                                    imageVector = Icons.Default.Check,
                                    contentDescription = null,
                                    tint = MethingsColors.Emerald,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }
                    }
                }

                OutlinedTextField(
                    value = customModel,
                    onValueChange = { customModel = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text("カスタムモデル名 (任意)", fontSize = 11.sp) },
                    placeholder = { Text("空欄でCLIデフォルト", fontSize = 11.sp) },
                )
            }
        },
        confirmButton = {
            Button(
                colors = ButtonDefaults.buttonColors(
                    containerColor = MethingsColors.Cyan,
                    contentColor = Color(0xFF04131D),
                ),
                onClick = {
                    if (customModel.trim() != currentModel) {
                        app.termuxBootstrap.selectModelForCli(selectedCli, customModel.trim())
                    }
                    onDismiss()
                },
            ) { Text("閉じる", fontWeight = FontWeight.SemiBold) }
        },
        dismissButton = {
            if (termuxState.authenticatedClis.isEmpty()) {
                TextButton(onClick = onOpenSetup) { Text("Settingsを開く") }
            }
        },
    )
}

@Composable
private fun ChatTab(
    app: MethingsApp,
    setupSnapshot: SetupSnapshot,
    onOpenSetup: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val entries by app.agentRunner.chatEntries.collectAsState()
    val isRunning by app.agentRunner.isRunning.collectAsState()
    val termuxState by app.termuxBootstrap.status.collectAsState()
    var input by remember { mutableStateOf("") }
    var pendingAttachment by remember { mutableStateOf<PendingAttachment?>(null) }
    val listState = rememberLazyListState()

    LaunchedEffect(Unit) {
        app.termuxBootstrap.refreshStatus()
        app.termuxBootstrap.syncRealCliStates(force = false)
    }

    val pickFileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val loaded = withContext(Dispatchers.IO) { loadAttachmentFromUri(context, uri) }
            loaded.fold(
                onSuccess = { pendingAttachment = it },
                onFailure = { Toast.makeText(context, "添付失敗: ${it.message}", Toast.LENGTH_SHORT).show() }
            )
        }
    }

    LaunchedEffect(entries.size) {
        if (entries.isNotEmpty()) {
            listState.animateScrollToItem(entries.size - 1)
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        if (setupSnapshot.missingEssentialCount > 0) {
            Surface(
                color = MethingsColors.AmberDim,
                border = BorderStroke(1.dp, MethingsColors.Amber.copy(alpha = 0.4f)),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp)
                    .clickable { onOpenSetup() },
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "Settings ${setupSnapshot.completedCount}/${setupSnapshot.totalCount} — 権限・CLIハーネス設定を完了してください",
                        style = MaterialTheme.typography.bodySmall,
                        color = MethingsColors.Amber,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = "開く →",
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                        color = MethingsColors.Amber,
                    )
                }
            }
        }

        LiveSlamMapCard(app = app)

        LazyColumn(
            state = listState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (entries.isEmpty()) {
                item {
                    AgentHeroEmptyState(
                        onQuickPrompt = { prompt ->
                            if (!isRunning) app.agentRunner.sendUserMessage(prompt)
                        }
                    )
                }
            }
            items(entries, key = { it.id }) { entry ->
                ChatBubble(entry)
            }
        }

        // Pending attachment preview chip
        val att = pendingAttachment
        if (att != null) {
            Surface(
                color = MethingsColors.SurfaceAlt,
                border = BorderStroke(1.dp, MethingsColors.CyanBorder),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 4.dp),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val thumbBitmap = remember(att.imageBase64Jpeg) {
                        att.imageBase64Jpeg?.let { b64 ->
                            runCatching {
                                val bytes = Base64.decode(b64, Base64.DEFAULT)
                                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
                            }.getOrNull()
                        }
                    }
                    if (thumbBitmap != null) {
                        Image(
                            bitmap = thumbBitmap,
                            contentDescription = att.name,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .size(44.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .border(1.dp, MethingsColors.BorderStrong, RoundedCornerShape(8.dp)),
                        )
                    } else {
                        Icon(
                            imageVector = if (att.imageBase64Jpeg != null) Icons.Default.Image else Icons.Default.Description,
                            contentDescription = null,
                            tint = MethingsColors.Cyan,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                    Spacer(Modifier.width(10.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = att.name,
                            style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                            color = MethingsColors.TextPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = if (att.imageBase64Jpeg != null) "Image ready for vision" else "${att.sizeBytes} bytes text/code",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.sp,
                            color = MethingsColors.TextMuted,
                        )
                    }
                    IconButton(
                        onClick = { pendingAttachment = null },
                        modifier = Modifier.size(28.dp),
                    ) {
                        Icon(Icons.Default.Close, contentDescription = "Remove", tint = MethingsColors.TextSecondary, modifier = Modifier.size(16.dp))
                    }
                }
            }
        }

        // Floating pill composer
        Surface(
            color = MethingsColors.Surface,
            border = BorderStroke(1.dp, MethingsColors.BorderStrong),
            shape = RoundedCornerShape(26.dp),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 6.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(
                    enabled = !isRunning,
                    onClick = { pickFileLauncher.launch(arrayOf("*/*")) },
                    modifier = Modifier.size(38.dp),
                ) {
                    Icon(
                        Icons.Default.AttachFile,
                        contentDescription = "Attach image or code/text file",
                        tint = MethingsColors.Cyan,
                        modifier = Modifier.size(20.dp),
                    )
                }
                TextField(
                    value = input,
                    onValueChange = { input = it },
                    modifier = Modifier.weight(1f),
                    placeholder = {
                        Text(
                            "指示を入力（画像・コード添付可）...",
                            color = MethingsColors.TextMuted,
                            fontSize = 14.sp,
                        )
                    },
                    colors = TextFieldDefaults.colors(
                        focusedContainerColor = Color.Transparent,
                        unfocusedContainerColor = Color.Transparent,
                        focusedIndicatorColor = Color.Transparent,
                        unfocusedIndicatorColor = Color.Transparent,
                        cursorColor = MethingsColors.Cyan,
                        focusedTextColor = MethingsColors.TextPrimary,
                        unfocusedTextColor = MethingsColors.TextPrimary,
                    ),
                    maxLines = 4,
                )
                Spacer(Modifier.width(6.dp))
                if (isRunning) {
                    IconButton(
                        onClick = { app.agentRunner.cancel() },
                        modifier = Modifier
                            .size(40.dp)
                            .clip(CircleShape)
                            .background(MethingsColors.CoralDim)
                            .border(1.dp, MethingsColors.Coral.copy(alpha = 0.5f), CircleShape),
                    ) {
                        Icon(Icons.Default.Stop, contentDescription = "Stop", tint = MethingsColors.Coral)
                    }
                } else {
                    val canSend = input.isNotBlank() || pendingAttachment != null
                    IconButton(
                        enabled = canSend,
                        onClick = {
                            val msg = input.trim()
                            val attached = pendingAttachment
                            if (msg.isNotEmpty() || attached != null) {
                                input = ""
                                pendingAttachment = null
                                app.agentRunner.sendUserMessage(msg, attachment = attached)
                            }
                        },
                        modifier = Modifier
                            .size(40.dp)
                            .clip(CircleShape)
                            .background(if (canSend) MethingsColors.Cyan else MethingsColors.SurfaceAlt),
                    ) {
                        Icon(
                            Icons.AutoMirrored.Filled.Send,
                            contentDescription = "Send",
                            tint = if (canSend) Color(0xFF04131D) else MethingsColors.TextMuted,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AgentHeroEmptyState(onQuickPrompt: (String) -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 36.dp, bottom = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .size(68.dp)
                .clip(CircleShape)
                .background(
                    Brush.radialGradient(
                        colors = listOf(
                            MethingsColors.Cyan.copy(alpha = 0.28f),
                            MethingsColors.CyanDim.copy(alpha = 0.4f),
                            Color.Transparent,
                        )
                    )
                )
                .border(1.dp, MethingsColors.CyanBorder, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Default.Build,
                contentDescription = null,
                tint = MethingsColors.Cyan,
                modifier = Modifier.size(28.dp),
            )
        }
        Spacer(Modifier.height(16.dp))
        Text(
            text = "Android × M5Stack Agent",
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
            color = MethingsColors.TextPrimary,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = "画面認識・他アプリ操作・通知読み取り・USBシリアル / MicroPython 実行まで自律的に行います。",
            style = MaterialTheme.typography.bodySmall,
            color = MethingsColors.TextSecondary,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 24.dp),
        )
        Spacer(Modifier.height(24.dp))

        val quickPrompts = listOf(
            "背面カメラで周囲を撮って、センサー値と一緒に今の状況を教えて",
            "設定アプリを開いて画面の内容を確認して",
            "M5Stack にシリアル接続して MicroPython で挨拶を実行して",
        )
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            for (prompt in quickPrompts) {
                Surface(
                    color = MethingsColors.Surface,
                    border = BorderStroke(1.dp, MethingsColors.Border),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onQuickPrompt(prompt) },
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "›",
                            color = MethingsColors.Cyan,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            fontSize = 16.sp,
                        )
                        Spacer(Modifier.width(10.dp))
                        Text(
                            text = prompt,
                            style = MaterialTheme.typography.bodySmall,
                            color = MethingsColors.TextPrimary,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ChatBubble(entry: ChatEntry) {
    when (entry.role) {
        ChatRole.USER -> {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                Surface(
                    color = MethingsColors.CyanDim,
                    border = BorderStroke(1.dp, MethingsColors.CyanBorder),
                    shape = RoundedCornerShape(18.dp, 18.dp, 4.dp, 18.dp),
                    modifier = Modifier.widthIn(max = 320.dp),
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (!entry.attachmentName.isNullOrBlank()) {
                            Text(
                                text = "📎 ${entry.attachmentName}",
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                color = MethingsColors.Cyan,
                            )
                        }
                        if (!entry.imageBase64Jpeg.isNullOrBlank()) {
                            Base64ImageCard(
                                base64Jpeg = entry.imageBase64Jpeg,
                                caption = entry.attachmentName,
                            )
                        }
                        if (entry.text.isNotBlank()) {
                            RichMarkdownText(markdown = entry.text)
                        }
                    }
                }
            }
        }

        ChatRole.ASSISTANT -> {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Start,
            ) {
                Surface(
                    color = MethingsColors.Surface,
                    border = BorderStroke(1.dp, MethingsColors.Border),
                    shape = RoundedCornerShape(18.dp, 18.dp, 18.dp, 4.dp),
                    modifier = Modifier.widthIn(max = 340.dp),
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 11.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (!entry.imageBase64Jpeg.isNullOrBlank()) {
                            Base64ImageCard(base64Jpeg = entry.imageBase64Jpeg)
                        }
                        if (entry.text.isNotBlank()) {
                            RichMarkdownText(markdown = entry.text)
                        }
                    }
                }
            }
        }

        ChatRole.TOOL -> {
            var expanded by remember(entry.id) { mutableStateOf(false) }
            Surface(
                color = MethingsColors.TerminalBg,
                border = BorderStroke(1.dp, MethingsColors.Border),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded },
            ) {
                Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.Default.Terminal,
                            contentDescription = null,
                            tint = MethingsColors.Cyan,
                            modifier = Modifier.size(14.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = entry.title ?: "tool",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MethingsColors.Cyan,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Icon(
                            imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                            contentDescription = null,
                            tint = MethingsColors.TextMuted,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    if (!entry.imageBase64Jpeg.isNullOrBlank()) {
                        Spacer(Modifier.height(8.dp))
                        Base64ImageCard(
                            base64Jpeg = entry.imageBase64Jpeg,
                            caption = entry.title?.removePrefix("← ")?.trim(),
                        )
                    }
                    if (expanded) {
                        Spacer(Modifier.height(6.dp))
                        TerminalBox(text = entry.text)
                    } else if (entry.text.isNotBlank() && entry.text != "{}") {
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = entry.text.replace("\n", " "),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.sp,
                            color = MethingsColors.TextMuted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }

        ChatRole.ERROR -> {
            Surface(
                color = MethingsColors.CoralDim,
                border = BorderStroke(1.dp, MethingsColors.Coral.copy(alpha = 0.45f)),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    if (!entry.title.isNullOrBlank()) {
                        Text(
                            text = entry.title,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = MethingsColors.Coral,
                        )
                        Spacer(Modifier.height(4.dp))
                    }
                    Text(
                        text = entry.text,
                        style = MaterialTheme.typography.bodySmall,
                        color = MethingsColors.Coral,
                    )
                }
            }
        }
    }
}

private fun loadAttachmentFromUri(context: Context, uri: Uri): Result<PendingAttachment> = runCatching {
    val cr = context.contentResolver
    val mime = cr.getType(uri) ?: "application/octet-stream"
    var name = "attachment"
    var size = 0L
    cr.query(uri, null, null, null, null)?.use { c ->
        val nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
        val sizeIdx = c.getColumnIndex(OpenableColumns.SIZE)
        if (c.moveToFirst()) {
            if (nameIdx >= 0) name = c.getString(nameIdx) ?: name
            if (sizeIdx >= 0) size = c.getLong(sizeIdx)
        }
    }

    val bytes = cr.openInputStream(uri)?.use { it.readBytes() }
        ?: throw IllegalStateException("Cannot read selected file")
    if (size <= 0L) size = bytes.size.toLong()

    val isImage = mime.startsWith("image/") ||
        name.lowercase().let { it.endsWith(".jpg") || it.endsWith(".jpeg") || it.endsWith(".png") || it.endsWith(".webp") }

    if (isImage) {
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            ?: throw IllegalStateException("Failed to decode image")
        val maxEdge = 1080
        val maxDim = maxOf(bmp.width, bmp.height)
        val scaled = if (maxDim > maxEdge) {
            val ratio = maxEdge.toFloat() / maxDim.toFloat()
            Bitmap.createScaledBitmap(bmp, (bmp.width * ratio).toInt().coerceAtLeast(1), (bmp.height * ratio).toInt().coerceAtLeast(1), true)
        } else {
            bmp
        }
        val baos = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 82, baos)
        if (scaled !== bmp) bmp.recycle()
        scaled.recycle()
        val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
        PendingAttachment(
            name = name,
            mimeType = "image/jpeg",
            imageBase64Jpeg = b64,
            sizeBytes = size,
        )
    } else {
        val maxTextBytes = 64 * 1024
        val slice = if (bytes.size > maxTextBytes) bytes.copyOf(maxTextBytes) else bytes
        val text = String(slice, StandardCharsets.UTF_8)
        PendingAttachment(
            name = name,
            mimeType = mime,
            textContent = text,
            sizeBytes = size,
        )
    }
}

package jp.espresso3389.methings.ui

import android.Manifest
import android.content.Intent
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Checklist
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.PlayCircleOutline
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import jp.espresso3389.methings.MethingsApp
import jp.espresso3389.methings.agent.ChatEntry
import jp.espresso3389.methings.agent.ChatRole
import jp.espresso3389.methings.service.AgentForegroundService
import jp.espresso3389.methings.ui.theme.MethingsColors
import jp.espresso3389.methings.ui.theme.MethingsTheme
import jp.espresso3389.methings.ui.theme.StatusPill
import jp.espresso3389.methings.ui.theme.TerminalBox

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
    var selectedTab by remember { mutableIntStateOf(0) }
    val statusText by app.agentRunner.statusText.collectAsState()
    val isRunning by app.agentRunner.isRunning.collectAsState()
    val remainingSetup = setupSnapshot.totalCount - setupSnapshot.completedCount

    Scaffold(
        containerColor = MethingsColors.Bg,
        topBar = {
            Column {
                TopAppBar(
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MethingsColors.Bg,
                        titleContentColor = MethingsColors.TextPrimary,
                    ),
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
                                Icon(Icons.Default.Checklist, contentDescription = null)
                            }
                        },
                        label = { Text("Setup", fontSize = 10.sp) }
                    )
                    NavigationBarItem(
                        selected = selectedTab == 4,
                        onClick = { selectedTab = 4 },
                        colors = navColors,
                        icon = { Icon(Icons.Default.Settings, contentDescription = null) },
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
                    onGoToSettings = { selectedTab = 4 },
                    onRequestRuntimePermissions = onRequestRuntimePermissions,
                )
                4 -> SettingsScreen(app)
            }
        }
    }
}

@Composable
private fun ChatTab(
    app: MethingsApp,
    setupSnapshot: SetupSnapshot,
    onOpenSetup: () -> Unit,
) {
    val entries by app.agentRunner.chatEntries.collectAsState()
    val isRunning by app.agentRunner.isRunning.collectAsState()
    var input by remember { mutableStateOf("") }
    val listState = rememberLazyListState()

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
                        text = "Setup ${setupSnapshot.completedCount}/${setupSnapshot.totalCount} — 権限・API設定を完了してください",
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
                    .padding(start = 8.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextField(
                    value = input,
                    onValueChange = { input = it },
                    modifier = Modifier.weight(1f),
                    placeholder = {
                        Text(
                            "指示を入力（他アプリ操作・M5Stack制御など）...",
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
                    val canSend = input.isNotBlank()
                    IconButton(
                        enabled = canSend,
                        onClick = {
                            val msg = input.trim()
                            if (msg.isNotEmpty()) {
                                input = ""
                                app.agentRunner.sendUserMessage(msg)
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
                    modifier = Modifier.widthIn(max = 310.dp),
                ) {
                    Text(
                        text = entry.text,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MethingsColors.TextPrimary,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    )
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
                    modifier = Modifier.widthIn(max = 330.dp),
                ) {
                    Text(
                        text = entry.text,
                        style = MaterialTheme.typography.bodyMedium.copy(lineHeight = 21.sp),
                        color = MethingsColors.TextPrimary,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 11.dp),
                    )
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

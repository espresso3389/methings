package jp.espresso3389.methings.ui

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material.icons.filled.FileUpload
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import jp.espresso3389.methings.MethingsApp
import jp.espresso3389.methings.agent.ChatSessionSummary
import jp.espresso3389.methings.ui.theme.MethingsColors
import jp.espresso3389.methings.ui.theme.SectionLabel
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun SessionDrawerContent(
    app: MethingsApp,
    onCloseDrawer: () -> Unit,
    onSelectAgentTab: () -> Unit,
) {
    val context = LocalContext.current
    val sessions by app.agentRunner.sessions.collectAsState()
    val activeId by app.agentRunner.activeSessionId.collectAsState()
    val memories by app.memoryStore.items.collectAsState()

    var pendingExportId by remember { mutableStateOf<String?>(null) }

    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        val id = pendingExportId
        pendingExportId = null
        if (uri == null || id == null) return@rememberLauncherForActivityResult
        val json = app.agentRunner.exportSessionJson(id)
        if (json == null) {
            Toast.makeText(context, "Export failed: session not found", Toast.LENGTH_SHORT).show()
            return@rememberLauncherForActivityResult
        }
        runCatching {
            context.contentResolver.openOutputStream(uri)?.use {
                it.write(json.toByteArray(StandardCharsets.UTF_8))
            }
        }.fold(
            onSuccess = { Toast.makeText(context, "会話をエクスポートしました", Toast.LENGTH_SHORT).show() },
            onFailure = { Toast.makeText(context, "Export failed: ${it.message}", Toast.LENGTH_SHORT).show() }
        )
    }

    val importLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        runCatching {
            val text = context.contentResolver.openInputStream(uri)?.use {
                String(it.readBytes(), StandardCharsets.UTF_8)
            } ?: throw IllegalStateException("Cannot read file")
            app.agentRunner.importSessionJson(text).getOrThrow()
        }.fold(
            onSuccess = { imported ->
                Toast.makeText(context, "インポート完了: ${imported.title}", Toast.LENGTH_SHORT).show()
                onSelectAgentTab()
                onCloseDrawer()
            },
            onFailure = { Toast.makeText(context, "Import failed: ${it.message}", Toast.LENGTH_SHORT).show() }
        )
    }

    ModalDrawerSheet(
        drawerContainerColor = Color(0xFF0C0F16),
        drawerContentColor = MethingsColors.TextPrimary,
        modifier = Modifier.width(316.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxHeight()
                .padding(horizontal = 14.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SectionLabel("Conversations")

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MethingsColors.Cyan,
                        contentColor = Color(0xFF04131D),
                    ),
                    onClick = {
                        app.agentRunner.newSession()
                        onSelectAgentTab()
                        onCloseDrawer()
                    },
                ) {
                    Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("新規会話", fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                }

                OutlinedButton(
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, MethingsColors.BorderStrong),
                    onClick = { importLauncher.launch(arrayOf("application/json", "text/plain", "*/*")) },
                ) {
                    Icon(Icons.Default.FileUpload, contentDescription = "Import", modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("読込", fontSize = 12.sp)
                }
            }

            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(sessions, key = { it.id }) { session ->
                    SessionRow(
                        session = session,
                        active = session.id == activeId,
                        onSelect = {
                            app.agentRunner.switchSession(session.id)
                            onSelectAgentTab()
                            onCloseDrawer()
                        },
                        onExport = {
                            pendingExportId = session.id
                            val safeName = session.title.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(24).ifBlank { session.id }
                            exportLauncher.launch("methings_${safeName}.json")
                        },
                        onDelete = {
                            app.agentRunner.deleteSession(session.id)
                        },
                    )
                }
            }

            HorizontalDivider(color = MethingsColors.Border)

            // Long-Term Memory section
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Default.Psychology,
                    contentDescription = null,
                    tint = MethingsColors.Emerald,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(Modifier.width(6.dp))
                SectionLabel("Long-Term Memory (${memories.size})")
            }

            if (memories.isEmpty()) {
                Text(
                    text = "AI が「覚えておいて」と言われた情報や端末メモをここに永続保存します。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MethingsColors.TextMuted,
                )
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(140.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(memories, key = { it.key }) { mem ->
                        Surface(
                            color = MethingsColors.Surface,
                            border = BorderStroke(1.dp, MethingsColors.Border),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = mem.key,
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MethingsColors.Emerald,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = mem.value,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MethingsColors.TextSecondary,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                IconButton(
                                    onClick = { app.memoryStore.delete(mem.key) },
                                    modifier = Modifier.size(28.dp),
                                ) {
                                    Icon(
                                        Icons.Default.DeleteOutline,
                                        contentDescription = "Delete memory",
                                        tint = MethingsColors.TextMuted,
                                        modifier = Modifier.size(15.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SessionRow(
    session: ChatSessionSummary,
    active: Boolean,
    onSelect: () -> Unit,
    onExport: () -> Unit,
    onDelete: () -> Unit,
) {
    val timeText = remember(session.updatedAtMs) {
        SimpleDateFormat("MM/dd HH:mm", Locale.US).format(Date(session.updatedAtMs))
    }

    Surface(
        color = if (active) MethingsColors.CyanDim else MethingsColors.Surface,
        border = BorderStroke(1.dp, if (active) MethingsColors.CyanBorder else MethingsColors.Border),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onSelect() },
    ) {
        Row(
            modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = session.title,
                    style = MaterialTheme.typography.bodySmall.copy(
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal
                    ),
                    color = if (active) MethingsColors.TextPrimary else MethingsColors.TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = "$timeText  •  ${session.messageCount} items",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                    color = MethingsColors.TextMuted,
                )
            }
            IconButton(onClick = onExport, modifier = Modifier.size(30.dp)) {
                Icon(
                    Icons.Default.FileDownload,
                    contentDescription = "Export JSON",
                    tint = MethingsColors.TextSecondary,
                    modifier = Modifier.size(16.dp),
                )
            }
            IconButton(onClick = onDelete, modifier = Modifier.size(30.dp)) {
                Icon(
                    Icons.Default.DeleteOutline,
                    contentDescription = "Delete session",
                    tint = MethingsColors.TextMuted,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

package jp.espresso3389.methings.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import jp.espresso3389.methings.MethingsApp
import jp.espresso3389.methings.program.AgentProgram
import jp.espresso3389.methings.program.ProgramTrigger
import jp.espresso3389.methings.ui.theme.MethingsColors
import jp.espresso3389.methings.ui.theme.PanelCard
import jp.espresso3389.methings.ui.theme.SectionLabel
import jp.espresso3389.methings.ui.theme.StatusPill
import jp.espresso3389.methings.ui.theme.TerminalBox

@Composable
fun ProgramsScreen(app: MethingsApp) {
    val programs by app.programEngine.programs.collectAsState()
    var showCreate by remember { mutableStateOf(false) }

    var newName by remember { mutableStateOf("") }
    var newPrompt by remember { mutableStateOf("") }
    var newTrigger by remember { mutableStateOf(ProgramTrigger.MANUAL) }
    var newInterval by remember { mutableStateOf("60") }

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

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        PanelCard(borderColor = MethingsColors.CyanBorder) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    SectionLabel("Autonomous Routines")
                    Spacer(Modifier.height(2.dp))
                    Text(
                        "Programs (${programs.size})",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                        color = MethingsColors.TextPrimary,
                    )
                }
                Button(
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MethingsColors.Cyan,
                        contentColor = Color(0xFF04131D),
                    ),
                    onClick = { showCreate = !showCreate },
                ) {
                    Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(if (showCreate) "閉じる" else "新規作成", fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                }
            }
            Text(
                text = "カメラ・センサー・他アプリ操作・M5Stack制御を組み合わせた自律タスクを保存し、ワンタップまたは定期ループで実行できます。",
                style = MaterialTheme.typography.bodySmall,
                color = MethingsColors.TextSecondary,
            )
        }

        if (showCreate) {
            PanelCard {
                SectionLabel("New Program")
                OutlinedTextField(
                    value = newName,
                    onValueChange = { newName = it },
                    label = { Text("プログラム名") },
                    colors = fieldColors,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                OutlinedTextField(
                    value = newPrompt,
                    onValueChange = { newPrompt = it },
                    label = { Text("実行内容（AIへの自律指示）") },
                    placeholder = { Text("例: 照度センサーを読んで暗ければライトをONにし、M5Stackに状態を表示する") },
                    colors = fieldColors,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 3,
                    maxLines = 6,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (t in ProgramTrigger.entries) {
                        FilterChip(
                            selected = newTrigger == t,
                            colors = chipColors,
                            onClick = { newTrigger = t },
                            label = { Text(t.label, fontSize = 12.sp) },
                        )
                    }
                }
                if (newTrigger == ProgramTrigger.PERIODIC) {
                    OutlinedTextField(
                        value = newInterval,
                        onValueChange = { newInterval = it.filter { ch -> ch.isDigit() } },
                        label = { Text("実行間隔（秒 / 最小10秒）") },
                        colors = fieldColors,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                    )
                }
                Button(
                    enabled = newName.isNotBlank() && newPrompt.isNotBlank(),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MethingsColors.Emerald,
                        contentColor = Color(0xFF041A13),
                    ),
                    onClick = {
                        app.programEngine.upsert(
                            AgentProgram(
                                name = newName.trim(),
                                prompt = newPrompt.trim(),
                                trigger = newTrigger,
                                intervalSec = newInterval.toIntOrNull()?.coerceAtLeast(10) ?: 60,
                                enabled = newTrigger == ProgramTrigger.PERIODIC,
                            )
                        )
                        newName = ""
                        newPrompt = ""
                        showCreate = false
                    }
                ) { Text("保存して登録", fontWeight = FontWeight.SemiBold) }
            }
        }

        for (prog in programs) {
            ProgramItemCard(
                prog = prog,
                onRun = { app.programEngine.runOnce(prog.id) },
                onStop = { app.programEngine.stopProgram(prog.id) },
                onToggleLoop = { enabled -> app.programEngine.setEnabled(prog.id, enabled) },
                onDelete = { app.programEngine.delete(prog.id) },
            )
        }
    }
}

@Composable
private fun ProgramItemCard(
    prog: AgentProgram,
    onRun: () -> Unit,
    onStop: () -> Unit,
    onToggleLoop: (Boolean) -> Unit,
    onDelete: () -> Unit,
) {
    PanelCard(
        borderColor = when {
            prog.isRunning -> MethingsColors.Cyan
            prog.trigger == ProgramTrigger.PERIODIC && prog.enabled -> MethingsColors.Emerald.copy(alpha = 0.5f)
            else -> MethingsColors.Border
        }
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = prog.name,
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = MethingsColors.TextPrimary,
                )
                Spacer(Modifier.height(4.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    StatusPill(
                        label = when {
                            prog.isRunning -> "RUNNING"
                            prog.trigger == ProgramTrigger.PERIODIC && prog.enabled -> "LOOP ${prog.intervalSec}s"
                            prog.trigger == ProgramTrigger.PERIODIC -> "PAUSED ${prog.intervalSec}s"
                            else -> "MANUAL"
                        },
                        dotColor = when {
                            prog.isRunning -> MethingsColors.Cyan
                            prog.trigger == ProgramTrigger.PERIODIC && prog.enabled -> MethingsColors.Emerald
                            else -> MethingsColors.TextMuted
                        },
                        containerColor = when {
                            prog.isRunning -> MethingsColors.CyanDim
                            prog.trigger == ProgramTrigger.PERIODIC && prog.enabled -> MethingsColors.EmeraldDim
                            else -> MethingsColors.SurfaceAlt
                        },
                        textColor = when {
                            prog.isRunning -> MethingsColors.Cyan
                            prog.trigger == ProgramTrigger.PERIODIC && prog.enabled -> MethingsColors.Emerald
                            else -> MethingsColors.TextSecondary
                        },
                    )
                    if (prog.lastRunAt.isNotBlank()) {
                        Text(
                            text = "last: ${prog.lastRunAt}",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.sp,
                            color = MethingsColors.TextMuted,
                        )
                    }
                }
            }
            if (prog.trigger == ProgramTrigger.PERIODIC) {
                Switch(
                    checked = prog.enabled,
                    onCheckedChange = onToggleLoop,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = Color(0xFF041A13),
                        checkedTrackColor = MethingsColors.Emerald,
                    ),
                )
            }
        }

        Text(
            text = prog.prompt,
            style = MaterialTheme.typography.bodySmall,
            color = MethingsColors.TextSecondary,
        )

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (prog.isRunning) {
                OutlinedButton(
                    onClick = onStop,
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, MethingsColors.Coral.copy(alpha = 0.6f)),
                ) {
                    Icon(Icons.Default.Stop, contentDescription = null, tint = MethingsColors.Coral, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("停止", color = MethingsColors.Coral, fontSize = 12.sp)
                }
            } else {
                Button(
                    onClick = onRun,
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MethingsColors.Cyan,
                        contentColor = Color(0xFF04131D),
                    ),
                ) {
                    Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("今すぐ実行", fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                }
            }
            Spacer(Modifier.weight(1f))
            IconButton(onClick = onDelete) {
                Icon(Icons.Default.DeleteOutline, contentDescription = "Delete", tint = MethingsColors.TextMuted)
            }
        }

        if (prog.lastOutput.isNotBlank()) {
            SectionLabel("Last Result")
            TerminalBox(text = prog.lastOutput.take(1000))
        }
    }
}

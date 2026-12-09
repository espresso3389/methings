package jp.espresso3389.methings.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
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
import androidx.compose.material3.Surface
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import jp.espresso3389.methings.MethingsApp
import jp.espresso3389.methings.ui.theme.MethingsColors
import jp.espresso3389.methings.ui.theme.PanelCard
import jp.espresso3389.methings.ui.theme.SectionLabel
import jp.espresso3389.methings.ui.theme.StatusPill
import jp.espresso3389.methings.ui.theme.TerminalBox
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

@Composable
fun DeviceUsbScreen(app: MethingsApp) {
    val scope = rememberCoroutineScope()
    val serialState by app.usbSerial.state.collectAsState()
    val usbDevices by app.usbSerial.devices.collectAsState()

    var baudRate by remember { mutableIntStateOf(115200) }
    var useMicroPythonMode by remember { mutableStateOf(true) }
    var mpyCode by remember { mutableStateOf("import sys, os\nprint(sys.platform, os.listdir())") }
    var rawCommand by remember { mutableStateOf("") }
    var quickOutput by remember { mutableStateOf("") }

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
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        // Hardware Connection Card
        PanelCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column {
                    SectionLabel("USB-OTG Hardware")
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = if (serialState.connected) {
                            serialState.deviceName ?: "USB Serial Device"
                        } else {
                            "M5Stack / ESP32 / Arduino"
                        },
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = MethingsColors.TextPrimary,
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    StatusPill(
                        label = if (serialState.connected) "${serialState.baudRate} BPS" else "OFFLINE",
                        dotColor = if (serialState.connected) MethingsColors.Emerald else MethingsColors.TextMuted,
                        containerColor = if (serialState.connected) MethingsColors.EmeraldDim else MethingsColors.SurfaceAlt,
                        textColor = if (serialState.connected) MethingsColors.Emerald else MethingsColors.TextSecondary,
                    )
                    IconButton(onClick = { app.usbSerial.refreshDevices() }) {
                        Icon(Icons.Default.Refresh, contentDescription = "Refresh USB", tint = MethingsColors.TextSecondary)
                    }
                }
            }

            if (usbDevices.isEmpty()) {
                Surface(
                    color = MethingsColors.TerminalBg,
                    border = BorderStroke(1.dp, MethingsColors.Border),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "USB-C ケーブルで M5Stack / ESP32 を接続すると自動で検出されます。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MethingsColors.TextSecondary,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (d in usbDevices) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(MethingsColors.TerminalBg)
                                .border(1.dp, MethingsColors.Border, RoundedCornerShape(10.dp))
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = d.productName ?: d.deviceName,
                                    style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                                    color = MethingsColors.TextPrimary,
                                )
                                Text(
                                    text = "VID:0x${d.vendorId.toString(16)}  PID:0x${d.productId.toString(16)}  ${d.driverName ?: "unsupported"}",
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 10.sp,
                                    color = MethingsColors.TextMuted,
                                )
                            }
                            StatusPill(
                                label = if (d.hasPermission) "PERM OK" else "NEED PERM",
                                dotColor = if (d.hasPermission) MethingsColors.Emerald else MethingsColors.Amber,
                                containerColor = if (d.hasPermission) MethingsColors.EmeraldDim else MethingsColors.AmberDim,
                                textColor = if (d.hasPermission) MethingsColors.Emerald else MethingsColors.Amber,
                            )
                        }
                    }
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (baud in listOf(9600, 115200, 921600)) {
                    FilterChip(
                        selected = baudRate == baud,
                        onClick = { baudRate = baud },
                        colors = chipColors,
                        label = { Text("$baud", fontFamily = FontFamily.Monospace, fontSize = 12.sp) },
                    )
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!serialState.connected) {
                    Button(
                        onClick = {
                            scope.launch(Dispatchers.IO) {
                                val res = app.usbSerial.open(baudRate = baudRate)
                                app.usbSerial.refreshDevices()
                                quickOutput = res.fold(
                                    onSuccess = { "Opened ${it.productName ?: it.deviceName} (${it.driverName}) @ $baudRate" },
                                    onFailure = { "Error: ${it.message}" }
                                )
                            }
                        },
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MethingsColors.Cyan,
                            contentColor = Color(0xFF04131D),
                        ),
                    ) { Text("Connect", fontWeight = FontWeight.SemiBold) }
                } else {
                    OutlinedButton(
                        onClick = { app.usbSerial.close() },
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, MethingsColors.Coral.copy(alpha = 0.5f)),
                    ) { Text("Disconnect", color = MethingsColors.Coral) }
                    OutlinedButton(
                        onClick = {
                            scope.launch(Dispatchers.IO) {
                                app.usbSerial.resetEsp32(bootloader = false)
                                quickOutput = "ESP32 normal reset sent."
                            }
                        },
                        shape = RoundedCornerShape(12.dp),
                    ) { Text("Reset") }
                    OutlinedButton(
                        onClick = {
                            scope.launch(Dispatchers.IO) {
                                app.usbSerial.resetEsp32(bootloader = true)
                                quickOutput = "ESP32 bootloader reset sent."
                            }
                        },
                        shape = RoundedCornerShape(12.dp),
                    ) { Text("Boot") }
                }
            }
        }

        // Workbench Card
        PanelCard {
            SectionLabel("Interactive Workbench")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = useMicroPythonMode,
                    onClick = { useMicroPythonMode = true },
                    colors = chipColors,
                    label = { Text("MicroPython REPL") },
                )
                FilterChip(
                    selected = !useMicroPythonMode,
                    onClick = { useMicroPythonMode = false },
                    colors = chipColors,
                    label = { Text("Raw Serial") },
                )
            }

            if (useMicroPythonMode) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        enabled = serialState.connected,
                        shape = RoundedCornerShape(10.dp),
                        onClick = { mpyCode = "import sys, gc\nprint(sys.implementation)\nprint('free:', gc.mem_free())" }
                    ) { Text("SysInfo", fontSize = 12.sp) }
                    OutlinedButton(
                        enabled = serialState.connected,
                        shape = RoundedCornerShape(10.dp),
                        onClick = { mpyCode = "import os\nprint(os.listdir())" }
                    ) { Text("Files", fontSize = 12.sp) }
                    OutlinedButton(
                        enabled = serialState.connected,
                        shape = RoundedCornerShape(10.dp),
                        onClick = {
                            scope.launch(Dispatchers.IO) {
                                quickOutput = "Soft resetting..."
                                quickOutput = runCatching { app.microPython.softReset() }
                                    .getOrElse { "Error: ${it.message}" }
                            }
                        }
                    ) { Text("SoftReset", fontSize = 12.sp) }
                }

                OutlinedTextField(
                    value = mpyCode,
                    onValueChange = { mpyCode = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("MicroPython snippet") },
                    textStyle = MaterialTheme.typography.bodySmall.copy(
                        fontFamily = FontFamily.Monospace,
                        color = MethingsColors.TextPrimary,
                    ),
                    colors = fieldColors,
                    shape = RoundedCornerShape(12.dp),
                    minLines = 3,
                    maxLines = 7,
                )

                Button(
                    enabled = serialState.connected,
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MethingsColors.Emerald,
                        contentColor = Color(0xFF041A13),
                    ),
                    onClick = {
                        scope.launch(Dispatchers.IO) {
                            quickOutput = "Running MicroPython..."
                            val res = app.microPython.exec(mpyCode)
                            quickOutput = buildString {
                                appendLine("ok=${res.ok}")
                                if (res.stdout.isNotEmpty()) appendLine("stdout:\n${res.stdout}")
                                if (res.stderr.isNotEmpty()) appendLine("stderr:\n${res.stderr}")
                                if (res.error != null) appendLine("error: ${res.error}")
                            }.trim()
                        }
                    }
                ) {
                    Icon(Icons.Default.PlayArrow, contentDescription = null)
                    Text(" Run on M5Stack", fontWeight = FontWeight.SemiBold)
                }
            } else {
                OutlinedTextField(
                    value = rawCommand,
                    onValueChange = { rawCommand = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Serial line (appends \\r\\n)") },
                    textStyle = MaterialTheme.typography.bodySmall.copy(
                        fontFamily = FontFamily.Monospace,
                        color = MethingsColors.TextPrimary,
                    ),
                    colors = fieldColors,
                    shape = RoundedCornerShape(12.dp),
                    singleLine = true,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        enabled = serialState.connected,
                        shape = RoundedCornerShape(12.dp),
                        onClick = {
                            scope.launch(Dispatchers.IO) {
                                val written = app.usbSerial.writeEncoded("$rawCommand\r\n", "utf8")
                                val resp = app.usbSerial.readBytes(timeoutMs = 800L)
                                quickOutput = "Sent $written bytes.\nRead (${resp.size}B):\n${String(resp)}"
                            }
                        }
                    ) { Text("Send + Read") }
                    OutlinedButton(
                        enabled = serialState.connected,
                        shape = RoundedCornerShape(12.dp),
                        onClick = {
                            scope.launch(Dispatchers.IO) {
                                val resp = app.usbSerial.readBytes(timeoutMs = 1000L)
                                quickOutput = "Read (${resp.size}B):\n${String(resp)}"
                            }
                        }
                    ) { Text("Read") }
                }
            }

            if (quickOutput.isNotEmpty()) {
                SectionLabel("Output")
                TerminalBox(text = quickOutput)
            }

            if (serialState.recentLog.isNotEmpty()) {
                SectionLabel("Live Serial Log")
                TerminalBox(text = serialState.recentLog.takeLast(1500))
            }
        }
    }
}

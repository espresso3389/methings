package jp.espresso3389.methings.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import jp.espresso3389.methings.MethingsApp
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

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Connection card
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("USB-Serial / M5Stack", style = MaterialTheme.typography.titleSmall)
                    IconButton(onClick = { app.usbSerial.refreshDevices() }) {
                        Icon(Icons.Default.Refresh, contentDescription = "Refresh USB")
                    }
                }

                Text(
                    text = if (serialState.connected) {
                        "Connected: ${serialState.deviceName} (${serialState.driverName} @ ${serialState.baudRate})"
                    } else {
                        "Disconnected (${usbDevices.size} USB device(s) detected)"
                    },
                    style = MaterialTheme.typography.bodySmall,
                )

                if (usbDevices.isEmpty()) {
                    Text(
                        text = "M5Stack / ESP32 / Arduino を USB-C ケーブルで接続してください（自動検知されます）。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    for (d in usbDevices) {
                        Text(
                            text = "• ${d.productName ?: d.deviceName} [VID=0x${d.vendorId.toString(16)} PID=0x${d.productId.toString(16)}] driver=${d.driverName ?: "unsupported"} perm=${d.hasPermission}",
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }

                // Baud rate chips
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (baud in listOf(9600, 115200, 921600)) {
                        FilterChip(
                            selected = baudRate == baud,
                            onClick = { baudRate = baud },
                            label = { Text("$baud") },
                        )
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!serialState.connected) {
                        Button(onClick = {
                            scope.launch(Dispatchers.IO) {
                                val res = app.usbSerial.open(baudRate = baudRate)
                                app.usbSerial.refreshDevices()
                                quickOutput = res.fold(
                                    onSuccess = { "Opened ${it.productName ?: it.deviceName} (${it.driverName}) @ $baudRate" },
                                    onFailure = { "Error: ${it.message}" }
                                )
                            }
                        }) { Text("Connect") }
                    } else {
                        OutlinedButton(onClick = { app.usbSerial.close() }) { Text("Disconnect") }
                        OutlinedButton(onClick = {
                            scope.launch(Dispatchers.IO) {
                                app.usbSerial.resetEsp32(bootloader = false)
                                quickOutput = "ESP32 normal reset sent."
                            }
                        }) { Text("Reset") }
                        OutlinedButton(onClick = {
                            scope.launch(Dispatchers.IO) {
                                app.usbSerial.resetEsp32(bootloader = true)
                                quickOutput = "ESP32 bootloader reset sent."
                            }
                        }) { Text("Boot") }
                    }
                }
            }
        }

        // Interactive console card (MicroPython or Raw Serial)
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = useMicroPythonMode,
                        onClick = { useMicroPythonMode = true },
                        label = { Text("MicroPython REPL") },
                    )
                    FilterChip(
                        selected = !useMicroPythonMode,
                        onClick = { useMicroPythonMode = false },
                        label = { Text("Raw Serial") },
                    )
                }

                if (useMicroPythonMode) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedButton(
                            enabled = serialState.connected,
                            onClick = { mpyCode = "import sys, gc\nprint(sys.implementation)\nprint('free:', gc.mem_free())" }
                        ) { Text("SysInfo") }
                        OutlinedButton(
                            enabled = serialState.connected,
                            onClick = { mpyCode = "import os\nprint(os.listdir())" }
                        ) { Text("Files") }
                        OutlinedButton(
                            enabled = serialState.connected,
                            onClick = {
                                scope.launch(Dispatchers.IO) {
                                    quickOutput = "Soft resetting..."
                                    quickOutput = runCatching { app.microPython.softReset() }
                                        .getOrElse { "Error: ${it.message}" }
                                }
                            }
                        ) { Text("SoftReset") }
                    }

                    OutlinedTextField(
                        value = mpyCode,
                        onValueChange = { mpyCode = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("MicroPython code") },
                        minLines = 2,
                        maxLines = 6,
                    )

                    Button(
                        enabled = serialState.connected,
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
                    ) { Text("Run on M5Stack (Raw REPL)") }
                } else {
                    OutlinedTextField(
                        value = rawCommand,
                        onValueChange = { rawCommand = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("Serial line to send (appends \\r\\n)") },
                        singleLine = true,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            enabled = serialState.connected,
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
                    Text(
                        text = quickOutput,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(6.dp))
                            .padding(8.dp),
                    )
                }

                if (serialState.recentLog.isNotEmpty()) {
                    Text("Serial Log:", style = MaterialTheme.typography.labelMedium)
                    Text(
                        text = serialState.recentLog.takeLast(1500),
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
}

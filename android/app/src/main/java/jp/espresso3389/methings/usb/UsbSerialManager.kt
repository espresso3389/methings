package jp.espresso3389.methings.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConfiguration
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.util.Base64
import java.net.Inet4Address
import java.net.NetworkInterface
import androidx.core.content.ContextCompat
import com.hoho.android.usbserial.driver.CdcAcmSerialDriver
import com.hoho.android.usbserial.driver.Ch34xSerialDriver
import com.hoho.android.usbserial.driver.Cp21xxSerialDriver
import com.hoho.android.usbserial.driver.FtdiSerialDriver
import com.hoho.android.usbserial.driver.ProbeTable
import com.hoho.android.usbserial.driver.UsbSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import com.hoho.android.usbserial.util.SerialInputOutputManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

data class UsbInterfaceSummary(
    val id: Int,
    val alternateSetting: Int,
    val interfaceClass: Int,
    val interfaceSubclass: Int,
    val interfaceProtocol: Int,
    val endpointCount: Int,
    val name: String?,
)

data class UsbConfigSummary(
    val index: Int,
    val id: Int,
    val name: String?,
    val isCdcEcm: Boolean,
    val isCdcNcm: Boolean,
    val isRndis: Boolean,
    val interfaces: List<UsbInterfaceSummary>,
)

data class NetInterfaceSnapshot(
    val name: String,
    val isUp: Boolean,
    val addresses: List<String>,
)

data class UsbConfigSwitchResult(
    val deviceId: Int,
    val deviceName: String,
    val vendorId: Int,
    val productId: Int,
    val productName: String?,
    val setConfigurationOk: Boolean,
    val selectedConfigId: Int,
    val selectedConfigIndex: Int,
    val selectedConfigName: String?,
    val isCdcEcm: Boolean,
    val isCdcNcm: Boolean,
    val networkInterfacesBefore: List<NetInterfaceSnapshot>,
    val networkInterfacesAfter: List<NetInterfaceSnapshot>,
    val newInterfaces: List<NetInterfaceSnapshot>,
)

data class UsbDeviceSummary(
    val deviceId: Int,
    val deviceName: String,
    val vendorId: Int,
    val productId: Int,
    val productName: String?,
    val manufacturerName: String?,
    val driverName: String?,
    val hasPermission: Boolean,
    val configurationCount: Int = 0,
    val configurations: List<UsbConfigSummary> = emptyList(),
)

internal object UsbConfigClassifier {
    fun isCdcEcm(interfaces: List<UsbInterfaceSummary>): Boolean =
        interfaces.any { it.interfaceClass == 2 && it.interfaceSubclass == 6 }

    fun isCdcNcm(interfaces: List<UsbInterfaceSummary>): Boolean =
        interfaces.any { it.interfaceClass == 2 && it.interfaceSubclass == 13 }

    fun isRndis(interfaces: List<UsbInterfaceSummary>): Boolean =
        interfaces.any {
            (it.interfaceClass == 224 && it.interfaceSubclass == 1 && it.interfaceProtocol == 3) ||
                (it.interfaceClass == 2 && it.interfaceSubclass == 2 && it.interfaceProtocol == 0xff)
        }

    fun selectConfig(
        configs: List<UsbConfigSummary>,
        configId: Int?,
        preferCdcEcm: Boolean,
    ): UsbConfigSummary? {
        if (configs.isEmpty()) return null
        if (configId != null) {
            return configs.firstOrNull { it.id == configId }
        }
        if (preferCdcEcm) {
            return configs.firstOrNull { it.isCdcEcm } ?: configs.firstOrNull { it.isCdcNcm }
        }
        return configs.firstOrNull()
    }
}

data class SerialConnectionState(
    val connected: Boolean = false,
    val deviceName: String? = null,
    val driverName: String? = null,
    val baudRate: Int = 115200,
    val recentLog: String = "",
)

/**
 * Minimal transport interface so MicroPythonClient can be unit-tested without Android USB hardware.
 */
interface SerialTransport {
    val isOpen: Boolean
    fun writeBytes(data: ByteArray, timeoutMs: Int = 2000)
    suspend fun readBytes(timeoutMs: Long = 1000, until: ByteArray? = null, maxBytes: Int = 65536): ByteArray
    fun clearReadBuffer()
    fun setSignals(dtr: Boolean? = null, rts: Boolean? = null)
}

class UsbSerialManager(private val context: Context) : SerialTransport {

    private companion object {
        const val ACTION_USB_PERMISSION = "jp.espresso3389.methings.v2.USB_PERMISSION"
        const val MAX_BUFFER_BYTES = 256 * 1024
        const val MAX_LOG_CHARS = 8000
    }

    private val usbManager: UsbManager by lazy {
        context.getSystemService(Context.USB_SERVICE) as UsbManager
    }

    private val prober: UsbSerialProber by lazy {
        val table = UsbSerialProber.getDefaultProbeTable()
        // Explicitly register common M5Stack / ESP32 USB-serial bridges
        table.addProduct(0x10C4, 0xEA60, Cp21xxSerialDriver::class.java) // CP2102/CP2104
        table.addProduct(0x1A86, 0x55D4, CdcAcmSerialDriver::class.java) // CH9102 (CDC-ACM)
        table.addProduct(0x1A86, 0x55D3, CdcAcmSerialDriver::class.java) // CH343 (CDC-ACM)
        table.addProduct(0x1A86, 0x7523, Ch34xSerialDriver::class.java)  // CH340
        table.addProduct(0x303A, 0x1001, CdcAcmSerialDriver::class.java) // ESP32-S3/C3/C6 USB-JTAG/Serial
        table.addProduct(0x303A, 0x0002, CdcAcmSerialDriver::class.java) // ESP32-S2
        table.addProduct(0x0403, 0x6001, FtdiSerialDriver::class.java)   // FT232R
        UsbSerialProber(table)
    }

    private val lock = Object()
    private val readBuffer = ByteArrayOutputStream()
    private val logBuilder = StringBuilder()

    private var activePort: UsbSerialPort? = null
    private var ioManager: SerialInputOutputManager? = null
    @Volatile
    var rawReadListener: ((ByteArray) -> Unit)? = null

    private val _state = MutableStateFlow(SerialConnectionState())
    val state: StateFlow<SerialConnectionState> = _state.asStateFlow()

    private val _devices = MutableStateFlow<List<UsbDeviceSummary>>(emptyList())
    val devices: StateFlow<List<UsbDeviceSummary>> = _devices.asStateFlow()

    init {
        refreshDevices()
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                if (intent.action == UsbManager.ACTION_USB_DEVICE_DETACHED) {
                    close()
                }
                refreshDevices()
            }
        }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    fun refreshDevices(): List<UsbDeviceSummary> {
        val list = listDevices()
        _devices.value = list
        return list
    }

    override val isOpen: Boolean
        get() = synchronized(lock) { activePort != null }

    fun listDevices(): List<UsbDeviceSummary> {
        return usbManager.deviceList.values.map { dev ->
            val driver = probeDriver(dev)
            val configs = inspectConfigurations(dev)
            UsbDeviceSummary(
                deviceId = dev.deviceId,
                deviceName = dev.deviceName,
                vendorId = dev.vendorId,
                productId = dev.productId,
                productName = dev.productName,
                manufacturerName = dev.manufacturerName,
                driverName = driver?.javaClass?.simpleName,
                hasPermission = usbManager.hasPermission(dev),
                configurationCount = configs.size,
                configurations = configs,
            )
        }
    }

    private fun inspectConfigurations(device: UsbDevice): List<UsbConfigSummary> {
        val out = ArrayList<UsbConfigSummary>(device.configurationCount)
        for (cIdx in 0 until device.configurationCount) {
            val cfg: UsbConfiguration = device.getConfiguration(cIdx)
            val ifs = ArrayList<UsbInterfaceSummary>(cfg.interfaceCount)
            for (iIdx in 0 until cfg.interfaceCount) {
                val iface = cfg.getInterface(iIdx)
                ifs.add(
                    UsbInterfaceSummary(
                        id = iface.id,
                        alternateSetting = iface.alternateSetting,
                        interfaceClass = iface.interfaceClass,
                        interfaceSubclass = iface.interfaceSubclass,
                        interfaceProtocol = iface.interfaceProtocol,
                        endpointCount = iface.endpointCount,
                        name = iface.name,
                    )
                )
            }
            out.add(
                UsbConfigSummary(
                    index = cIdx,
                    id = cfg.id,
                    name = cfg.name,
                    isCdcEcm = UsbConfigClassifier.isCdcEcm(ifs),
                    isCdcNcm = UsbConfigClassifier.isCdcNcm(ifs),
                    isRndis = UsbConfigClassifier.isRndis(ifs),
                    interfaces = ifs,
                )
            )
        }
        return out
    }

    fun listNetworkInterfaces(): List<NetInterfaceSnapshot> {
        val result = ArrayList<NetInterfaceSnapshot>()
        runCatching {
            val en = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            while (en.hasMoreElements()) {
                val ni = en.nextElement()
                val addrs = ArrayList<String>()
                val ia = ni.inetAddresses
                while (ia.hasMoreElements()) {
                    val addr = ia.nextElement()
                    val host = addr.hostAddress ?: continue
                    if (addr is Inet4Address || !host.startsWith("fe80")) {
                        addrs.add(host)
                    } else {
                        addrs.add(host)
                    }
                }
                result.add(
                    NetInterfaceSnapshot(
                        name = ni.name,
                        isUp = runCatching { ni.isUp }.getOrDefault(false),
                        addresses = addrs,
                    )
                )
            }
        }
        return result.sortedBy { it.name }
    }

    /**
     * Switch a multi-configuration USB device (e.g. Config 1 RNDIS -> Config 2 CDC-ECM) via
     * Android's UsbDeviceConnection.setConfiguration() (USBDEVFS_SETCONFIGURATION), then release
     * the connection so kernel class drivers (such as cdc_ether) can probe and bind if available.
     */
    suspend fun setConfiguration(
        deviceId: Int? = null,
        configId: Int? = null,
        preferCdcEcm: Boolean = true,
        waitAfterMs: Long = 1500L,
        permissionTimeoutMs: Long = 20_000L,
    ): Result<UsbConfigSwitchResult> {
        val candidates = usbManager.deviceList.values.toList()
        val device = if (deviceId != null) {
            candidates.firstOrNull { it.deviceId == deviceId }
        } else {
            candidates.firstOrNull { it.configurationCount > 1 } ?: candidates.firstOrNull()
        } ?: return Result.failure(IllegalStateException("No USB device connected"))

        val configs = inspectConfigurations(device)
        val targetSummary = UsbConfigClassifier.selectConfig(configs, configId, preferCdcEcm)
            ?: return Result.failure(
                IllegalStateException(
                    if (configId != null) {
                        "USB configuration id=$configId not found (available: ${configs.map { it.id }})"
                    } else {
                        "No matching CDC-ECM/NCM configuration found on ${device.productName ?: device.deviceName} (configs=${configs.size})"
                    }
                )
            )
        val targetConfig = device.getConfiguration(targetSummary.index)

        if (!usbManager.hasPermission(device)) {
            val granted = requestUsbPermission(device, permissionTimeoutMs)
            if (!granted) {
                return Result.failure(IllegalStateException("USB permission denied or timed out"))
            }
        }

        // Release any active serial connection before reconfiguring the device.
        close()

        val beforeIfs = listNetworkInterfaces()
        val beforeNames = beforeIfs.map { it.name }.toSet()

        val connection = usbManager.openDevice(device)
            ?: return Result.failure(IllegalStateException("Failed to open USB device connection"))

        val setOk = try {
            connection.setConfiguration(targetConfig)
        } finally {
            // Close immediately so kernel drivers (e.g. cdc_ether) are free to bind the interfaces.
            runCatching { connection.close() }
        }

        val clampedWait = waitAfterMs.coerceIn(0L, 5000L)
        var afterIfs = listNetworkInterfaces()
        if (clampedWait > 0L) {
            val deadline = System.currentTimeMillis() + clampedWait
            while (System.currentTimeMillis() < deadline) {
                delay(250L)
                afterIfs = listNetworkInterfaces()
                val appeared = afterIfs.filter { it.name !in beforeNames }
                if (appeared.any { it.addresses.isNotEmpty() }) break
            }
        }
        val newIfs = afterIfs.filter { it.name !in beforeNames }

        return Result.success(
            UsbConfigSwitchResult(
                deviceId = device.deviceId,
                deviceName = device.deviceName,
                vendorId = device.vendorId,
                productId = device.productId,
                productName = device.productName,
                setConfigurationOk = setOk,
                selectedConfigId = targetSummary.id,
                selectedConfigIndex = targetSummary.index,
                selectedConfigName = targetSummary.name,
                isCdcEcm = targetSummary.isCdcEcm,
                isCdcNcm = targetSummary.isCdcNcm,
                networkInterfacesBefore = beforeIfs,
                networkInterfacesAfter = afterIfs,
                newInterfaces = newIfs,
            )
        )
    }

    private fun probeDriver(device: UsbDevice): UsbSerialDriver? {
        prober.probeDevice(device)?.let { return it }
        // Fallback: only treat CDC-ACM (class=2, subclass=2) as serial; avoid misclassifying CDC-ECM (subclass=6).
        for (i in 0 until device.interfaceCount) {
            val iface = device.getInterface(i)
            if (iface.interfaceClass == UsbConstants.USB_CLASS_COMM && iface.interfaceSubclass == 2) {
                return CdcAcmSerialDriver(device)
            }
        }
        return null
    }

    suspend fun open(
        deviceId: Int? = null,
        baudRate: Int = 115200,
        dataBits: Int = 8,
        stopBits: Int = UsbSerialPort.STOPBITS_1,
        parity: Int = UsbSerialPort.PARITY_NONE,
        dtr: Boolean = false,
        rts: Boolean = false,
        permissionTimeoutMs: Long = 20_000L,
    ): Result<UsbDeviceSummary> {
        val candidates = usbManager.deviceList.values.toList()
        val device = if (deviceId != null) {
            candidates.firstOrNull { it.deviceId == deviceId }
        } else {
            candidates.firstOrNull { probeDriver(it) != null } ?: candidates.firstOrNull()
        } ?: return Result.failure(IllegalStateException("No USB serial device connected"))

        val driver = probeDriver(device)
            ?: return Result.failure(
                IllegalStateException(
                    "Unsupported USB device VID=0x${device.vendorId.toString(16)} PID=0x${device.productId.toString(16)}"
                )
            )

        if (!usbManager.hasPermission(device)) {
            val granted = requestUsbPermission(device, permissionTimeoutMs)
            if (!granted) {
                return Result.failure(IllegalStateException("USB permission denied or timed out"))
            }
        }

        close()

        val connection = usbManager.openDevice(device)
            ?: return Result.failure(IllegalStateException("Failed to open USB device connection"))

        val port = driver.ports.firstOrNull()
            ?: run {
                connection.close()
                return Result.failure(IllegalStateException("USB driver reported no serial ports"))
            }

        try {
            port.open(connection)
            port.setParameters(baudRate, dataBits, stopBits, parity)
            // Keep DTR/RTS low by default so ESP32/M5Stack does not unexpectedly reset into bootloader
            runCatching { port.dtr = dtr }
            runCatching { port.rts = rts }
        } catch (e: Exception) {
            runCatching { port.close() }
            runCatching { connection.close() }
            return Result.failure(e)
        }

        val listener = object : SerialInputOutputManager.Listener {
            override fun onNewData(data: ByteArray) {
                synchronized(lock) {
                    if (readBuffer.size() + data.size > MAX_BUFFER_BYTES) {
                        val existing = readBuffer.toByteArray()
                        readBuffer.reset()
                        val keep = (MAX_BUFFER_BYTES / 2).coerceAtMost(existing.size)
                        readBuffer.write(existing, existing.size - keep, keep)
                    }
                    readBuffer.write(data)
                    appendLogLocked(String(data, StandardCharsets.UTF_8))
                    lock.notifyAll()
                }
                rawReadListener?.invoke(data)
            }

            override fun onRunError(e: Exception) {
                synchronized(lock) {
                    appendLogLocked("\n[USB error: ${e.message}]\n")
                    lock.notifyAll()
                }
                close()
            }
        }

        val manager = SerialInputOutputManager(port, listener)
        synchronized(lock) {
            readBuffer.reset()
            activePort = port
            ioManager = manager
            appendLogLocked("[Connected: ${device.productName ?: device.deviceName} @ $baudRate]\n")
            _state.value = SerialConnectionState(
                connected = true,
                deviceName = device.productName ?: device.deviceName,
                driverName = driver.javaClass.simpleName,
                baudRate = baudRate,
                recentLog = logBuilder.toString(),
            )
        }
        manager.start()

        return Result.success(
            UsbDeviceSummary(
                deviceId = device.deviceId,
                deviceName = device.deviceName,
                vendorId = device.vendorId,
                productId = device.productId,
                productName = device.productName,
                manufacturerName = device.manufacturerName,
                driverName = driver.javaClass.simpleName,
                hasPermission = true,
            )
        )
    }

    fun close() {
        val oldManager: SerialInputOutputManager?
        val oldPort: UsbSerialPort?
        synchronized(lock) {
            oldManager = ioManager
            oldPort = activePort
            ioManager = null
            activePort = null
            _state.value = _state.value.copy(connected = false)
            lock.notifyAll()
        }
        runCatching {
            oldManager?.listener = null
            oldManager?.stop()
        }
        runCatching { oldPort?.close() }
    }

    override fun writeBytes(data: ByteArray, timeoutMs: Int) {
        val port = synchronized(lock) { activePort }
            ?: throw IllegalStateException("Serial port is not open")
        port.write(data, timeoutMs)
    }

    fun writeEncoded(data: String, encoding: String = "utf8", timeoutMs: Int = 2000): Int {
        val bytes = when (encoding.lowercase()) {
            "utf8", "text", "ascii" -> data.toByteArray(StandardCharsets.UTF_8)
            "hex" -> hexToBytes(data)
            "base64" -> Base64.decode(data, Base64.DEFAULT)
            else -> throw IllegalArgumentException("Unsupported encoding: $encoding")
        }
        writeBytes(bytes, timeoutMs)
        return bytes.size
    }

    override suspend fun readBytes(timeoutMs: Long, until: ByteArray?, maxBytes: Int): ByteArray {
        val deadline = System.currentTimeMillis() + timeoutMs.coerceAtLeast(0L)
        while (true) {
            synchronized(lock) {
                val current = readBuffer.toByteArray()
                if (until != null && until.isNotEmpty()) {
                    val idx = indexOfSubarray(current, until)
                    if (idx >= 0) {
                        val end = (idx + until.size).coerceAtMost(maxBytes)
                        return consumeLocked(current, end)
                    }
                } else if (current.isNotEmpty() && System.currentTimeMillis() >= deadline) {
                    return consumeLocked(current, current.size.coerceAtMost(maxBytes))
                }

                if (current.size >= maxBytes) {
                    return consumeLocked(current, maxBytes)
                }

                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0L) {
                    return consumeLocked(current, current.size.coerceAtMost(maxBytes))
                }
                try {
                    lock.wait(remaining.coerceAtMost(50L))
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return consumeLocked(current, current.size.coerceAtMost(maxBytes))
                }
            }
        }
    }

    override fun clearReadBuffer() {
        synchronized(lock) {
            readBuffer.reset()
        }
    }

    override fun setSignals(dtr: Boolean?, rts: Boolean?) {
        val port = synchronized(lock) { activePort }
            ?: throw IllegalStateException("Serial port is not open")
        if (dtr != null) port.dtr = dtr
        if (rts != null) port.rts = rts
    }

    fun setParameters(
        baudRate: Int,
        dataBits: Int = 8,
        stopBits: Int = UsbSerialPort.STOPBITS_1,
        parity: Int = UsbSerialPort.PARITY_NONE,
    ) {
        val port = synchronized(lock) { activePort }
            ?: throw IllegalStateException("Serial port is not open")
        port.setParameters(baudRate, dataBits, stopBits, parity)
        synchronized(lock) {
            _state.value = _state.value.copy(baudRate = baudRate)
        }
    }

    /**
     * Standard ESP32 / M5Stack auto-reset circuit sequence via DTR (IO0) and RTS (EN).
     */
    suspend fun resetEsp32(bootloader: Boolean = false) {
        if (!isOpen) throw IllegalStateException("Serial port is not open")
        if (bootloader) {
            // Pull EN low, then IO0 low, then release EN while holding IO0 low
            setSignals(dtr = false, rts = true)
            delay(100)
            setSignals(dtr = true, rts = false)
            delay(50)
            setSignals(dtr = false, rts = false)
        } else {
            // Normal reset: pulse RTS (EN low -> high) with DTR=false
            setSignals(dtr = false, rts = true)
            delay(100)
            setSignals(dtr = false, rts = false)
        }
    }

    private fun consumeLocked(current: ByteArray, count: Int): ByteArray {
        val out = current.copyOf(count)
        readBuffer.reset()
        if (count < current.size) {
            readBuffer.write(current, count, current.size - count)
        }
        return out
    }

    private fun appendLogLocked(text: String) {
        logBuilder.append(text)
        if (logBuilder.length > MAX_LOG_CHARS) {
            logBuilder.delete(0, logBuilder.length - MAX_LOG_CHARS)
        }
        _state.value = _state.value.copy(recentLog = logBuilder.toString())
    }

    suspend fun ensurePermission(device: UsbDevice, timeoutMs: Long = 20_000L): Boolean {
        if (usbManager.hasPermission(device)) return true
        return requestUsbPermission(device, timeoutMs)
    }

    private suspend fun requestUsbPermission(device: UsbDevice, timeoutMs: Long): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                if (intent.action != ACTION_USB_PERMISSION) return
                val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                deferred.complete(granted)
            }
        }
        val filter = IntentFilter(ACTION_USB_PERMISSION)
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)

        return try {
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val intent = Intent(ACTION_USB_PERMISSION).setPackage(context.packageName)
            val pi = PendingIntent.getBroadcast(context, device.deviceId, intent, flags)
            usbManager.requestPermission(device, pi)
            withTimeoutOrNull(timeoutMs) { deferred.await() } ?: false
        } finally {
            runCatching { context.unregisterReceiver(receiver) }
        }
    }

    private fun indexOfSubarray(haystack: ByteArray, needle: ByteArray): Int {
        if (needle.isEmpty() || haystack.size < needle.size) return -1
        outer@ for (i in 0..(haystack.size - needle.size)) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }

    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.replace(Regex("\\s+"), "")
        require(clean.length % 2 == 0) { "Hex string must have even length" }
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }
}

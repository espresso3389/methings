package jp.espresso3389.methings.usb

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

data class PicobootFlashResult(
    val deviceId: Int,
    val deviceName: String,
    val vendorId: Int,
    val productId: Int,
    val productName: String?,
    val chip: String,
    val source: String,
    val uf2SizeBytes: Int,
    val totalBlocks: Int,
    val flashedBlocks: Int,
    val skippedBlocks: Int,
    val familyIds: List<String>,
    val flashStart: String?,
    val flashEnd: String?,
    val erasedBytes: Long,
    val writtenBytes: Int,
    val verified: Boolean,
    val rebooted: Boolean,
    val elapsedMs: Long,
)

data class PicobootRebootResult(
    val deviceId: Int,
    val deviceName: String,
    val vendorId: Int,
    val productId: Int,
    val productName: String?,
    val chip: String,
    val delayMs: Int,
)

class UsbPicobootFlasher(
    private val context: Context,
    private val usbSerial: UsbSerialManager,
) {
    private companion object {
        const val MAX_UF2_BYTES = 32 * 1024 * 1024 // 32 MB
        const val MAX_BULK_CHUNK = 16 * 1024
        const val USB_REQ_CLEAR_FEATURE = 0x01
        const val USB_RECIP_ENDPOINT_OUT = 0x02
        const val USB_VENDOR_IF_OUT = 0x41 // DIR_OUT | TYPE_VENDOR | RECIP_INTERFACE
        const val USB_VENDOR_IF_IN = 0xC1  // DIR_IN  | TYPE_VENDOR | RECIP_INTERFACE
    }

    private val usbManager: UsbManager by lazy {
        context.getSystemService(Context.USB_SERVICE) as UsbManager
    }

    private data class PicobootEndpoints(
        val iface: UsbInterface,
        val outEp: UsbEndpoint,
        val inEp: UsbEndpoint,
    )

    suspend fun flashUf2(
        deviceId: Int? = null,
        uf2Path: String? = null,
        uf2Base64: String? = null,
        verify: Boolean = true,
        reboot: Boolean = true,
        rebootDelayMs: Int = 500,
        exclusiveMode: Int = PicobootProtocol.EXCLUSIVE_AND_EJECT,
    ): Result<PicobootFlashResult> = withContext(Dispatchers.IO) {
        runCatching {
            val startedAt = System.currentTimeMillis()
            val (uf2Bytes, sourceLabel) = loadUf2Bytes(uf2Path, uf2Base64)
            val (device, chip) = findTargetDevice(deviceId)
            val endpoints = findPicobootEndpoints(device)
                ?: error(
                    "USB device ${device.deviceName} (0x${device.vendorId.toString(16)}:0x${device.productId.toString(16)}) " +
                        "does not expose a PICOBOOT vendor interface (class=255, subclass=0, protocol=0, bulk IN/OUT)"
                )

            val image = Uf2Parser.parse(uf2Bytes, chip)

            val granted = usbSerial.ensurePermission(device)
            if (!granted) {
                error("USB permission denied for ${device.productName ?: device.deviceName}")
            }

            val conn = usbManager.openDevice(device)
                ?: error("Failed to open USB device ${device.deviceName}")

            try {
                if (!conn.claimInterface(endpoints.iface, true)) {
                    error("Failed to claim PICOBOOT interface ${endpoints.iface.id} on ${device.deviceName}")
                }
                try {
                    val transport = AndroidPicobootTransport(conn, endpoints)
                    val zlpBufSize = endpoints.inEp.maxPacketSize.coerceAtLeast(64)
                    val client = PicobootClient(
                        transport = transport,
                        zlpReadBufSize = zlpBufSize,
                    )
                    val clampedMode = exclusiveMode.coerceIn(
                        PicobootProtocol.EXCLUSIVE_LOCK,
                        PicobootProtocol.EXCLUSIVE_AND_EJECT,
                    )
                    client.flashImage(
                        image = image,
                        chip = chip,
                        exclusiveMode = clampedMode,
                        verify = verify,
                        reboot = reboot,
                        rebootDelayMs = rebootDelayMs,
                    )
                } finally {
                    runCatching { conn.releaseInterface(endpoints.iface) }
                }
            } finally {
                runCatching { conn.close() }
            }

            PicobootFlashResult(
                deviceId = device.deviceId,
                deviceName = device.deviceName,
                vendorId = device.vendorId,
                productId = device.productId,
                productName = device.productName,
                chip = chip.displayName,
                source = sourceLabel,
                uf2SizeBytes = image.totalSizeBytes,
                totalBlocks = image.totalBlocks,
                flashedBlocks = image.flashedBlocks,
                skippedBlocks = image.skippedBlocks,
                familyIds = image.familyIds.map { "0x${it.toString(16)}" },
                flashStart = image.flashStart?.let { "0x${it.toString(16)}" },
                flashEnd = image.flashEnd?.let { "0x${it.toString(16)}" },
                erasedBytes = image.totalErasedBytes,
                writtenBytes = image.totalWrittenBytes,
                verified = verify,
                rebooted = reboot,
                elapsedMs = System.currentTimeMillis() - startedAt,
            )
        }
    }

    suspend fun reboot(
        deviceId: Int? = null,
        delayMs: Int = 500,
    ): Result<PicobootRebootResult> = withContext(Dispatchers.IO) {
        runCatching {
            val (device, chip) = findTargetDevice(deviceId)
            val endpoints = findPicobootEndpoints(device)
                ?: error("USB device ${device.deviceName} does not expose a PICOBOOT interface")

            val granted = usbSerial.ensurePermission(device)
            if (!granted) {
                error("USB permission denied for ${device.productName ?: device.deviceName}")
            }

            val conn = usbManager.openDevice(device)
                ?: error("Failed to open USB device ${device.deviceName}")
            val clampedDelay = delayMs.coerceIn(50, 10_000)

            try {
                if (!conn.claimInterface(endpoints.iface, true)) {
                    error("Failed to claim PICOBOOT interface ${endpoints.iface.id} on ${device.deviceName}")
                }
                try {
                    val transport = AndroidPicobootTransport(conn, endpoints)
                    val client = PicobootClient(
                        transport = transport,
                        zlpReadBufSize = endpoints.inEp.maxPacketSize.coerceAtLeast(64),
                    )
                    client.resetInterface()
                    client.reboot(chip, clampedDelay)
                } finally {
                    runCatching { conn.releaseInterface(endpoints.iface) }
                }
            } finally {
                runCatching { conn.close() }
            }

            PicobootRebootResult(
                deviceId = device.deviceId,
                deviceName = device.deviceName,
                vendorId = device.vendorId,
                productId = device.productId,
                productName = device.productName,
                chip = chip.displayName,
                delayMs = clampedDelay,
            )
        }
    }

    private fun findTargetDevice(deviceId: Int?): Pair<UsbDevice, RpChip> {
        val devices = usbManager.deviceList.values.toList()
        if (deviceId != null) {
            val dev = devices.firstOrNull { it.deviceId == deviceId }
                ?: error("USB device_id=$deviceId not found")
            val chip = RpChip.fromVidPid(dev.vendorId, dev.productId)
                ?: error(
                    "USB device_id=$deviceId (0x${dev.vendorId.toString(16)}:0x${dev.productId.toString(16)}) " +
                        "is not a recognized RP2040 (0x2e8a:0x0003) or RP2350 (0x2e8a:0x000f) BOOTSEL device"
                )
            return dev to chip
        }

        for (dev in devices) {
            val chip = RpChip.fromVidPid(dev.vendorId, dev.productId)
            if (chip != null) {
                return dev to chip
            }
        }
        error(
            "No RP2040/RP2350 BOOTSEL device found (expected VID 0x2e8a, PID 0x0003 or 0x000f). " +
                "Hold BOOTSEL while reconnecting USB and try again."
        )
    }

    private fun findPicobootEndpoints(device: UsbDevice): PicobootEndpoints? {
        for (i in 0 until device.interfaceCount) {
            val iface = device.getInterface(i)
            if (iface.interfaceClass != UsbConstants.USB_CLASS_VENDOR_SPEC) continue
            if (iface.interfaceSubclass != 0 || iface.interfaceProtocol != 0) continue

            var outEp: UsbEndpoint? = null
            var inEp: UsbEndpoint? = null
            for (e in 0 until iface.endpointCount) {
                val ep = iface.getEndpoint(e)
                if (ep.type != UsbConstants.USB_ENDPOINT_XFER_BULK) continue
                if (ep.direction == UsbConstants.USB_DIR_OUT && outEp == null) {
                    outEp = ep
                } else if (ep.direction == UsbConstants.USB_DIR_IN && inEp == null) {
                    inEp = ep
                }
            }
            if (outEp != null && inEp != null) {
                return PicobootEndpoints(iface, outEp, inEp)
            }
        }
        return null
    }

    private fun loadUf2Bytes(uf2Path: String?, uf2Base64: String?): Pair<ByteArray, String> {
        if (!uf2Base64.isNullOrBlank()) {
            val decoded = try {
                Base64.decode(uf2Base64.trim(), Base64.DEFAULT)
            } catch (e: IllegalArgumentException) {
                throw IllegalArgumentException("Invalid uf2_base64: ${e.message}", e)
            }
            require(decoded.isNotEmpty()) { "uf2_base64 decoded to 0 bytes" }
            require(decoded.size <= MAX_UF2_BYTES) {
                "UF2 image too large (${decoded.size} bytes, max $MAX_UF2_BYTES)"
            }
            return decoded to "uf2_base64"
        }

        val rawPath = uf2Path?.trim().orEmpty()
        require(rawPath.isNotEmpty()) {
            "Either uf2_path or uf2_base64 is required"
        }

        val file = resolveUf2File(rawPath)
        if (!file.exists()) {
            error(
                "UF2 file not found: $rawPath (resolved: ${file.absolutePath}). " +
                    "You can also upload via POST /files/upload and pass /files/<storedName>, or pass uf2_base64."
            )
        }
        if (!file.isFile || !file.canRead()) {
            error(
                "UF2 file is not readable by the Android app: ${file.absolutePath}. " +
                    "Upload via POST /files/upload and pass /files/<storedName>, or pass uf2_base64."
            )
        }
        val len = file.length()
        require(len in 1..MAX_UF2_BYTES.toLong()) {
            "UF2 file size out of range: $len bytes (max $MAX_UF2_BYTES)"
        }
        return file.readBytes() to "uf2_path:${file.absolutePath}"
    }

    private fun resolveUf2File(rawPath: String): File {
        val sharedDir = File(context.cacheDir, "shared_files")
        val normalized = rawPath.replace('\\', '/')
        val sharedName = when {
            normalized.startsWith("/files/") -> normalized.removePrefix("/files/")
            normalized.startsWith("shared_files/") -> normalized.removePrefix("shared_files/")
            else -> null
        }
        if (sharedName != null) {
            val candidate = File(sharedDir, sharedName).canonicalFile
            val baseCanonical = sharedDir.canonicalFile
            require(candidate.path.startsWith(baseCanonical.path + File.separator)) {
                "Invalid shared_files path: $rawPath"
            }
            return candidate
        }
        return File(rawPath)
    }

    private class AndroidPicobootTransport(
        private val conn: UsbDeviceConnection,
        private val endpoints: PicobootEndpoints,
    ) : PicobootTransport {

        override fun interfaceReset(timeoutMs: Int): Boolean {
            // Clear any stalled endpoints before issuing PICOBOOT IF_RESET.
            conn.controlTransfer(
                USB_RECIP_ENDPOINT_OUT,
                USB_REQ_CLEAR_FEATURE,
                0,
                endpoints.outEp.address,
                null,
                0,
                timeoutMs,
            )
            conn.controlTransfer(
                USB_RECIP_ENDPOINT_OUT,
                USB_REQ_CLEAR_FEATURE,
                0,
                endpoints.inEp.address,
                null,
                0,
                timeoutMs,
            )
            val rc = conn.controlTransfer(
                USB_VENDOR_IF_OUT,
                PicobootProtocol.IF_RESET_REQ,
                0,
                endpoints.iface.id,
                null,
                0,
                timeoutMs,
            )
            return rc >= 0
        }

        override fun getCommandStatus(timeoutMs: Int): PicobootStatus? {
            val buf = ByteArray(PicobootProtocol.STATUS_PACKET_SIZE)
            val rc = conn.controlTransfer(
                USB_VENDOR_IF_IN,
                PicobootProtocol.IF_CMD_STATUS_REQ,
                0,
                endpoints.iface.id,
                buf,
                buf.size,
                timeoutMs,
            )
            if (rc < PicobootProtocol.STATUS_PACKET_SIZE) return null
            return PicobootProtocol.parseStatusPacket(buf)
        }

        override fun bulkOut(data: ByteArray, length: Int, timeoutMs: Int): Int {
            if (length == 0) {
                return conn.bulkTransfer(endpoints.outEp, ByteArray(0), 0, timeoutMs)
            }
            if (length <= MAX_BULK_CHUNK && length == data.size) {
                return conn.bulkTransfer(endpoints.outEp, data, length, timeoutMs)
            }
            var offset = 0
            while (offset < length) {
                val chunkLen = minOf(MAX_BULK_CHUNK, length - offset)
                val chunk = if (offset == 0 && chunkLen == data.size) {
                    data
                } else {
                    data.copyOfRange(offset, offset + chunkLen)
                }
                val n = conn.bulkTransfer(endpoints.outEp, chunk, chunkLen, timeoutMs)
                if (n < 0) return n
                if (n == 0) return offset
                offset += n
            }
            return offset
        }

        override fun bulkIn(buffer: ByteArray, length: Int, timeoutMs: Int): Int {
            val want = minOf(length, buffer.size, MAX_BULK_CHUNK)
            return conn.bulkTransfer(endpoints.inEp, buffer, want, timeoutMs)
        }
    }
}

package jp.espresso3389.methings.usb

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Low-level USB transport abstraction for PICOBOOT so protocol logic can be unit-tested
 * without Android USB hardware.
 */
interface PicobootTransport {
    fun interfaceReset(timeoutMs: Int = 2000): Boolean
    fun getCommandStatus(timeoutMs: Int = 2000): PicobootStatus?
    fun bulkOut(data: ByteArray, length: Int = data.size, timeoutMs: Int = 5000): Int
    fun bulkIn(buffer: ByteArray, length: Int = buffer.size, timeoutMs: Int = 5000): Int
}

data class PicobootStatus(
    val token: Long,
    val statusCode: Int,
    val cmdId: Int,
    val inProgress: Boolean,
) {
    val statusName: String
        get() = PicobootProtocol.statusName(statusCode)
}

class PicobootException(
    message: String,
    val statusCode: Int? = null,
) : RuntimeException(message)

object PicobootProtocol {
    const val MAGIC = 0x431FD10BL
    const val CMD_PACKET_SIZE = 32
    const val STATUS_PACKET_SIZE = 16

    const val IF_RESET_REQ = 0x41
    const val IF_CMD_STATUS_REQ = 0x42

    // Command IDs (bit 7 = 1 means IN data phase)
    const val CMD_EXCLUSIVE_ACCESS = 0x01
    const val CMD_REBOOT = 0x02
    const val CMD_FLASH_ERASE = 0x03
    const val CMD_READ = 0x84
    const val CMD_WRITE = 0x05
    const val CMD_EXIT_XIP = 0x06
    const val CMD_ENTER_CMD_XIP = 0x07
    const val CMD_EXEC = 0x08
    const val CMD_VECTORIZE_FLASH = 0x09
    const val CMD_REBOOT2 = 0x0A

    // Exclusive access modes
    const val EXCLUSIVE_NOT = 0
    const val EXCLUSIVE_LOCK = 1
    const val EXCLUSIVE_AND_EJECT = 2

    // RP2350 REBOOT2 flags
    const val REBOOT2_FLAG_NORMAL = 0x0000_0000L

    // Status codes
    const val STATUS_OK = 0
    const val STATUS_REBOOTING = 7

    private const val U32_MASK = 0xFFFF_FFFFL

    fun statusName(code: Int): String = when (code) {
        0 -> "OK"
        1 -> "UNKNOWN_CMD"
        2 -> "INVALID_CMD_LENGTH"
        3 -> "INVALID_TRANSFER_LENGTH"
        4 -> "INVALID_ADDRESS"
        5 -> "BAD_ALIGNMENT"
        6 -> "INTERLEAVED_WRITE"
        7 -> "REBOOTING"
        8 -> "UNKNOWN_ERROR"
        9 -> "INVALID_STATE"
        10 -> "NOT_PERMITTED"
        11 -> "INVALID_ARG"
        12 -> "BUFFER_TOO_SMALL"
        13 -> "PRECONDITION_NOT_MET"
        14 -> "MODIFIED_DATA"
        15 -> "INVALID_DATA"
        16 -> "NOT_FOUND"
        17 -> "UNSUPPORTED_MODIFICATION"
        else -> "STATUS_$code"
    }

    fun buildCommandPacket(
        token: Long,
        cmdId: Int,
        cmdSize: Int,
        transferLength: Int = 0,
        args: ByteArray = ByteArray(0),
    ): ByteArray {
        require(cmdSize in 0..16) { "cmdSize must be 0..16, got $cmdSize" }
        require(args.size <= 16) { "args length must be <= 16, got ${args.size}" }
        val buf = ByteBuffer.allocate(CMD_PACKET_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(MAGIC.toInt())
        buf.putInt(token.toInt())
        buf.put((cmdId and 0xFF).toByte())
        buf.put((cmdSize and 0xFF).toByte())
        buf.putShort(0)
        buf.putInt(transferLength)
        if (args.isNotEmpty()) {
            buf.put(args)
        }
        return buf.array()
    }

    fun parseStatusPacket(bytes: ByteArray): PicobootStatus {
        require(bytes.size >= STATUS_PACKET_SIZE) {
            "Expected at least $STATUS_PACKET_SIZE bytes for PICOBOOT status, got ${bytes.size}"
        }
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val token = bb.getInt(0).toLong() and U32_MASK
        val statusCode = bb.getInt(4)
        val cmdId = bytes[8].toInt() and 0xFF
        val inProgress = (bytes[9].toInt() and 0xFF) != 0
        return PicobootStatus(token, statusCode, cmdId, inProgress)
    }

    fun rangeArgs(addr: Long, size: Long): ByteArray {
        val bb = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(addr.toInt())
        bb.putInt(size.toInt())
        return bb.array()
    }

    fun rebootArgs(pc: Long, sp: Long, delayMs: Long): ByteArray {
        val bb = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(pc.toInt())
        bb.putInt(sp.toInt())
        bb.putInt(delayMs.toInt())
        return bb.array()
    }

    fun reboot2Args(flags: Long, delayMs: Long, param0: Long = 0L, param1: Long = 0L): ByteArray {
        val bb = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(flags.toInt())
        bb.putInt(delayMs.toInt())
        bb.putInt(param0.toInt())
        bb.putInt(param1.toInt())
        return bb.array()
    }
}

class PicobootClient(
    private val transport: PicobootTransport,
    private val zlpReadBufSize: Int = 64,
    private val eraseChunkSize: Int = 64 * 1024,
    private val ioChunkSize: Int = 4 * 1024,
) {
    private var nextToken: Long = 1L

    fun resetInterface() {
        transport.interfaceReset()
    }

    fun exclusiveAccess(mode: Int) {
        val args = byteArrayOf((mode and 0xFF).toByte())
        executeOutCommand(
            cmdId = PicobootProtocol.CMD_EXCLUSIVE_ACCESS,
            cmdSize = 1,
            args = args,
            timeoutMs = 5000,
        )
    }

    fun exitXip() {
        executeOutCommand(
            cmdId = PicobootProtocol.CMD_EXIT_XIP,
            cmdSize = 0,
            timeoutMs = 5000,
        )
    }

    fun enterCmdXip() {
        executeOutCommand(
            cmdId = PicobootProtocol.CMD_ENTER_CMD_XIP,
            cmdSize = 0,
            timeoutMs = 5000,
        )
    }

    fun flashErase(addr: Long, size: Long) {
        require((addr and 0xFFFL) == 0L) {
            "FLASH_ERASE address 0x${addr.toString(16)} must be 4096-byte aligned"
        }
        require((size and 0xFFFL) == 0L && size > 0L) {
            "FLASH_ERASE size $size must be a positive multiple of 4096"
        }
        var offset = 0L
        val maxChunk = eraseChunkSize.toLong()
        while (offset < size) {
            val chunk = minOf(maxChunk, size - offset)
            executeOutCommand(
                cmdId = PicobootProtocol.CMD_FLASH_ERASE,
                cmdSize = 8,
                args = PicobootProtocol.rangeArgs(addr + offset, chunk),
                timeoutMs = 15_000,
            )
            offset += chunk
        }
    }

    fun write(addr: Long, data: ByteArray) {
        if (data.isEmpty()) return
        var offset = 0
        while (offset < data.size) {
            val chunkLen = minOf(ioChunkSize, data.size - offset)
            val chunk = if (offset == 0 && chunkLen == data.size) {
                data
            } else {
                data.copyOfRange(offset, offset + chunkLen)
            }
            executeOutCommand(
                cmdId = PicobootProtocol.CMD_WRITE,
                cmdSize = 8,
                args = PicobootProtocol.rangeArgs(addr + offset.toLong(), chunkLen.toLong()),
                payload = chunk,
                timeoutMs = 10_000,
            )
            offset += chunkLen
        }
    }

    fun read(addr: Long, size: Int): ByteArray {
        if (size <= 0) return ByteArray(0)
        val out = ByteArray(size)
        var offset = 0
        while (offset < size) {
            val chunkLen = minOf(ioChunkSize, size - offset)
            val chunk = executeInCommand(
                cmdId = PicobootProtocol.CMD_READ,
                cmdSize = 8,
                args = PicobootProtocol.rangeArgs(addr + offset.toLong(), chunkLen.toLong()),
                transferLength = chunkLen,
                timeoutMs = 10_000,
            )
            System.arraycopy(chunk, 0, out, offset, chunkLen)
            offset += chunkLen
        }
        return out
    }

    fun reboot(chip: RpChip, delayMs: Int = 500) {
        val clampedDelay = delayMs.coerceIn(50, 10_000).toLong()
        val token = nextToken++
        val packet = when (chip) {
            RpChip.RP2040 -> PicobootProtocol.buildCommandPacket(
                token = token,
                cmdId = PicobootProtocol.CMD_REBOOT,
                cmdSize = 12,
                transferLength = 0,
                args = PicobootProtocol.rebootArgs(0L, 0L, clampedDelay),
            )
            RpChip.RP2350 -> PicobootProtocol.buildCommandPacket(
                token = token,
                cmdId = PicobootProtocol.CMD_REBOOT2,
                cmdSize = 16,
                transferLength = 0,
                args = PicobootProtocol.reboot2Args(PicobootProtocol.REBOOT2_FLAG_NORMAL, clampedDelay),
            )
        }
        val sent = transport.bulkOut(packet, packet.size, 5000)
        if (sent != packet.size) {
            throw PicobootException("Failed to send REBOOT command (sent=$sent)")
        }
        // Device may acknowledge with ZLP or immediately start rebooting.
        val ack = transport.bulkIn(ByteArray(zlpReadBufSize), zlpReadBufSize, 3000)
        if (ack < 0) {
            val st = transport.getCommandStatus(1000)
            if (st != null && st.statusCode != PicobootProtocol.STATUS_OK && st.statusCode != PicobootProtocol.STATUS_REBOOTING) {
                throw PicobootException(
                    "REBOOT failed: ${st.statusName} (code=${st.statusCode})",
                    st.statusCode,
                )
            }
        }
    }

    /**
     * Full flash workflow for a parsed [Uf2Image]:
     * IF_RESET -> EXCLUSIVE_ACCESS -> (EXIT_XIP -> FLASH_ERASE -> WRITE -> optional ENTER_CMD_XIP + READ verify) -> optional REBOOT.
     */
    fun flashImage(
        image: Uf2Image,
        chip: RpChip,
        exclusiveMode: Int = PicobootProtocol.EXCLUSIVE_AND_EJECT,
        verify: Boolean = true,
        reboot: Boolean = true,
        rebootDelayMs: Int = 500,
    ) {
        resetInterface()
        try {
            exclusiveAccess(exclusiveMode)
        } catch (e: PicobootException) {
            if (exclusiveMode == PicobootProtocol.EXCLUSIVE_AND_EJECT) {
                resetInterface()
                exclusiveAccess(PicobootProtocol.EXCLUSIVE_LOCK)
            } else {
                throw e
            }
        }

        val hasFlash = image.flashSegments.isNotEmpty()
        if (hasFlash) {
            exitXip()
            for (er in image.eraseRanges) {
                flashErase(er.startAddr, er.size)
            }
        }

        for (seg in image.segments) {
            write(seg.startAddr, seg.data)
        }

        if (verify) {
            if (hasFlash) {
                enterCmdXip()
            }
            for (seg in image.segments) {
                val readBack = read(seg.startAddr, seg.data.size)
                if (!readBack.contentEquals(seg.data)) {
                    val mismatchIdx = seg.data.indices.firstOrNull { readBack[it] != seg.data[it] } ?: 0
                    val addr = seg.startAddr + mismatchIdx.toLong()
                    throw PicobootException(
                        "Verification mismatch at 0x${addr.toString(16)}: " +
                            "expected 0x${(seg.data[mismatchIdx].toInt() and 0xFF).toString(16)}, " +
                            "got 0x${(readBack[mismatchIdx].toInt() and 0xFF).toString(16)}"
                    )
                }
            }
        }

        if (reboot) {
            reboot(chip, rebootDelayMs)
        }
    }

    private fun executeOutCommand(
        cmdId: Int,
        cmdSize: Int,
        args: ByteArray = ByteArray(0),
        payload: ByteArray? = null,
        timeoutMs: Int,
    ) {
        val token = nextToken++
        val transferLen = payload?.size ?: 0
        val packet = PicobootProtocol.buildCommandPacket(
            token = token,
            cmdId = cmdId,
            cmdSize = cmdSize,
            transferLength = transferLen,
            args = args,
        )
        val sentCmd = transport.bulkOut(packet, packet.size, timeoutMs)
        if (sentCmd != packet.size) {
            throw buildCommandError("Command 0x${cmdId.toString(16)} header send failed (sent=$sentCmd)")
        }
        if (payload != null && payload.isNotEmpty()) {
            val sentData = transport.bulkOut(payload, payload.size, timeoutMs)
            if (sentData != payload.size) {
                throw buildCommandError("Command 0x${cmdId.toString(16)} data send failed (sent=$sentData/${payload.size})")
            }
        }
        // Status phase: receive Bulk IN ZLP
        val ackBuf = ByteArray(zlpReadBufSize)
        val ack = transport.bulkIn(ackBuf, ackBuf.size, timeoutMs)
        if (ack < 0) {
            throw buildCommandError("Command 0x${cmdId.toString(16)} ZLP ACK failed (ret=$ack)")
        }
    }

    private fun executeInCommand(
        cmdId: Int,
        cmdSize: Int,
        args: ByteArray,
        transferLength: Int,
        timeoutMs: Int,
    ): ByteArray {
        val token = nextToken++
        val packet = PicobootProtocol.buildCommandPacket(
            token = token,
            cmdId = cmdId,
            cmdSize = cmdSize,
            transferLength = transferLength,
            args = args,
        )
        val sentCmd = transport.bulkOut(packet, packet.size, timeoutMs)
        if (sentCmd != packet.size) {
            throw buildCommandError("Command 0x${cmdId.toString(16)} header send failed (sent=$sentCmd)")
        }

        val out = ByteArray(transferLength)
        var received = 0
        val tmp = ByteArray(minOf(transferLength, 16 * 1024).coerceAtLeast(64))
        while (received < transferLength) {
            val want = minOf(tmp.size, transferLength - received)
            val n = transport.bulkIn(tmp, want, timeoutMs)
            if (n <= 0) {
                throw buildCommandError(
                    "Command 0x${cmdId.toString(16)} data receive failed at $received/$transferLength (ret=$n)"
                )
            }
            System.arraycopy(tmp, 0, out, received, n)
            received += n
        }

        // Status phase for IN command: send Bulk OUT ZLP
        val ack = transport.bulkOut(ByteArray(0), 0, timeoutMs)
        if (ack < 0) {
            throw buildCommandError("Command 0x${cmdId.toString(16)} OUT ZLP ACK failed (ret=$ack)")
        }
        return out
    }

    private fun buildCommandError(fallback: String): PicobootException {
        val st = runCatching { transport.getCommandStatus(1500) }.getOrNull()
        return if (st != null && st.statusCode != PicobootProtocol.STATUS_OK) {
            PicobootException(
                "$fallback; PICOBOOT status=${st.statusName} (code=${st.statusCode}, cmd=0x${st.cmdId.toString(16)})",
                st.statusCode,
            )
        } else {
            PicobootException(fallback)
        }
    }
}

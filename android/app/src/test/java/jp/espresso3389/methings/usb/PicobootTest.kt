package jp.espresso3389.methings.usb

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class PicobootTest {

    private fun makeUf2Block(
        targetAddr: Long,
        payload: ByteArray,
        blockNo: Int = 0,
        numBlocks: Int = 1,
        flags: Long = Uf2Parser.FLAG_FAMILY_ID_PRESENT,
        familyId: Long = Uf2Parser.FAMILY_ID_RP2040,
    ): ByteArray {
        val block = ByteArray(Uf2Parser.BLOCK_SIZE)
        val bb = ByteBuffer.wrap(block).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(0, Uf2Parser.MAGIC_START0.toInt())
        bb.putInt(4, Uf2Parser.MAGIC_START1.toInt())
        bb.putInt(8, flags.toInt())
        bb.putInt(12, targetAddr.toInt())
        bb.putInt(16, payload.size)
        bb.putInt(20, blockNo)
        bb.putInt(24, numBlocks)
        bb.putInt(28, familyId.toInt())
        System.arraycopy(payload, 0, block, 32, payload.size)
        bb.putInt(508, Uf2Parser.MAGIC_END.toInt())
        return block
    }

    private fun concat(vararg arrays: ByteArray): ByteArray {
        val total = arrays.sumOf { it.size }
        val out = ByteArray(total)
        var pos = 0
        for (a in arrays) {
            System.arraycopy(a, 0, out, pos, a.size)
            pos += a.size
        }
        return out
    }

    @Test
    fun parsesContiguousAndSparseUf2BlocksWithPagePadding() {
        val p0 = ByteArray(256) { (it and 0xFF).toByte() }
        val p1 = ByteArray(100) { ((it + 7) and 0xFF).toByte() } // partial page -> padded with 0xFF
        val p2 = ByteArray(256) { 0x5A.toByte() } // in a separate sector (0x10002000)

        // Deliberately out of order
        val uf2 = concat(
            makeUf2Block(0x1000_2000L, p2, blockNo = 2, numBlocks = 3),
            makeUf2Block(0x1000_0000L, p0, blockNo = 0, numBlocks = 3),
            makeUf2Block(0x1000_0100L, p1, blockNo = 1, numBlocks = 3),
        )

        val img = Uf2Parser.parse(uf2, RpChip.RP2040)
        assertEquals(3, img.totalBlocks)
        assertEquals(3, img.flashedBlocks)
        assertEquals(0, img.skippedBlocks)
        assertEquals(2, img.segments.size)

        // First segment: 0x1000_0000 .. 0x1000_0200 (512 bytes)
        assertEquals(0x1000_0000L, img.segments[0].startAddr)
        assertEquals(512, img.segments[0].data.size)
        assertArrayEquals(p0, img.segments[0].data.copyOfRange(0, 256))
        assertArrayEquals(p1, img.segments[0].data.copyOfRange(256, 356))
        for (i in 356 until 512) {
            assertEquals(0xFF.toByte(), img.segments[0].data[i])
        }

        // Second segment: 0x1000_2000 .. 0x1000_2100 (256 bytes)
        assertEquals(0x1000_2000L, img.segments[1].startAddr)
        assertArrayEquals(p2, img.segments[1].data)

        // Erase ranges: two separate 4KB sectors (0x1000_0000 and 0x1000_2000)
        assertEquals(2, img.eraseRanges.size)
        assertEquals(Uf2EraseRange(0x1000_0000L, 4096L), img.eraseRanges[0])
        assertEquals(Uf2EraseRange(0x1000_2000L, 4096L), img.eraseRanges[1])
    }

    @Test
    fun filtersUniversalUf2ByTargetChipAndRejectsMismatchedFamily() {
        val rp2040Payload = ByteArray(256) { 0x11 }
        val rp2350Payload = ByteArray(256) { 0x22 }
        val notFlashPayload = ByteArray(64) { 0x33 }

        val universal = concat(
            makeUf2Block(0x1000_0000L, rp2040Payload, 0, 3, familyId = Uf2Parser.FAMILY_ID_RP2040),
            makeUf2Block(0x1000_0000L, rp2350Payload, 1, 3, familyId = Uf2Parser.FAMILY_ID_RP2350_ARM_S),
            makeUf2Block(
                0x1000_0100L,
                notFlashPayload,
                2,
                3,
                flags = Uf2Parser.FLAG_NOT_MAIN_FLASH or Uf2Parser.FLAG_FAMILY_ID_PRESENT,
                familyId = Uf2Parser.FAMILY_ID_RP2040,
            ),
        )

        val img2040 = Uf2Parser.parse(universal, RpChip.RP2040)
        assertEquals(1, img2040.flashedBlocks)
        assertEquals(2, img2040.skippedBlocks)
        assertArrayEquals(rp2040Payload, img2040.segments[0].data)

        val img2350 = Uf2Parser.parse(universal, RpChip.RP2350)
        assertEquals(1, img2350.flashedBlocks)
        assertArrayEquals(rp2350Payload, img2350.segments[0].data)

        val rp2350Only = makeUf2Block(0x1000_0000L, rp2350Payload, familyId = Uf2Parser.FAMILY_ID_RP2350_ARM_S)
        try {
            Uf2Parser.parse(rp2350Only, RpChip.RP2040)
            fail("Expected IllegalArgumentException for mismatched family ID")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("RP2040"))
        }
    }

    @Test
    fun flashesVerifiesAndRebootsRp2040OverSimulatedPicobootTransport() {
        val payloadA = ByteArray(256) { (it * 3).toByte() }
        val payloadB = ByteArray(256) { (0xFF - it).toByte() }
        val uf2 = concat(
            makeUf2Block(0x1000_0000L, payloadA, 0, 2),
            makeUf2Block(0x1000_0100L, payloadB, 1, 2),
        )
        val image = Uf2Parser.parse(uf2, RpChip.RP2040)
        val fake = FakePicobootTransport()
        val client = PicobootClient(fake)

        client.flashImage(image, RpChip.RP2040, verify = true, reboot = true, rebootDelayMs = 500)

        assertEquals(
            listOf(
                PicobootProtocol.CMD_EXCLUSIVE_ACCESS,
                PicobootProtocol.CMD_EXIT_XIP,
                PicobootProtocol.CMD_FLASH_ERASE,
                PicobootProtocol.CMD_WRITE,
                PicobootProtocol.CMD_ENTER_CMD_XIP,
                PicobootProtocol.CMD_READ,
                PicobootProtocol.CMD_REBOOT,
            ),
            fake.commandsSeen,
        )
        assertEquals(1, fake.resetCount)
        assertArrayEquals(payloadA, fake.readFlash(0x1000_0000L, 256))
        assertArrayEquals(payloadB, fake.readFlash(0x1000_0100L, 256))
    }

    @Test
    fun usesReboot2OnRp2350AndDetectsVerifyMismatch() {
        val payload = ByteArray(256) { 0xAB.toByte() }
        val uf2 = makeUf2Block(0x1000_0000L, payload, familyId = Uf2Parser.FAMILY_ID_RP2350_ARM_S)
        val image = Uf2Parser.parse(uf2, RpChip.RP2350)

        val fake = FakePicobootTransport()
        PicobootClient(fake).flashImage(image, RpChip.RP2350, verify = true, reboot = true)
        assertEquals(PicobootProtocol.CMD_REBOOT2, fake.commandsSeen.last())

        val corruptFake = FakePicobootTransport(corruptReadByte = true)
        try {
            PicobootClient(corruptFake).flashImage(image, RpChip.RP2350, verify = true, reboot = true)
            fail("Expected verification mismatch error")
        } catch (e: PicobootException) {
            assertTrue(e.message!!.contains("Verification mismatch"))
        }
    }

    @Test
    fun fallsBackFromExclusiveAndEjectToExclusiveLock() {
        val payload = ByteArray(256) { 0x42 }
        val image = Uf2Parser.parse(makeUf2Block(0x1000_0000L, payload), RpChip.RP2040)
        val fake = FakePicobootTransport(failExclusiveEject = true)

        PicobootClient(fake).flashImage(
            image = image,
            chip = RpChip.RP2040,
            exclusiveMode = PicobootProtocol.EXCLUSIVE_AND_EJECT,
            verify = false,
            reboot = false,
        )

        assertEquals(2, fake.resetCount)
        assertEquals(
            listOf(
                PicobootProtocol.CMD_EXCLUSIVE_ACCESS,
                PicobootProtocol.CMD_EXCLUSIVE_ACCESS,
                PicobootProtocol.CMD_EXIT_XIP,
                PicobootProtocol.CMD_FLASH_ERASE,
                PicobootProtocol.CMD_WRITE,
            ),
            fake.commandsSeen,
        )
    }

    private class FakePicobootTransport(
        private val corruptReadByte: Boolean = false,
        private val failExclusiveEject: Boolean = false,
    ) : PicobootTransport {
        val commandsSeen = mutableListOf<Int>()
        var resetCount = 0

        private val flash = ByteArray(64 * 1024) { 0xFF.toByte() }
        private var pendingCmdId: Int? = null
        private var pendingAddr: Long = 0L
        private var pendingTransferLen: Int = 0
        private var pendingReadData: ByteArray? = null
        private var pendingReadOffset: Int = 0
        private var lastStatus = PicobootStatus(0L, PicobootProtocol.STATUS_OK, 0, false)
        private var failNextZlp = false

        fun readFlash(addr: Long, len: Int): ByteArray {
            val off = (addr - 0x1000_0000L).toInt()
            return flash.copyOfRange(off, off + len)
        }

        override fun interfaceReset(timeoutMs: Int): Boolean {
            resetCount++
            pendingCmdId = null
            pendingReadData = null
            failNextZlp = false
            return true
        }

        override fun getCommandStatus(timeoutMs: Int): PicobootStatus = lastStatus

        override fun bulkOut(data: ByteArray, length: Int, timeoutMs: Int): Int {
            // OUT ZLP acknowledging an IN command (READ)
            if (length == 0 && pendingCmdId == PicobootProtocol.CMD_READ) {
                pendingCmdId = null
                return 0
            }

            // Data phase for WRITE
            if (pendingCmdId == PicobootProtocol.CMD_WRITE && pendingTransferLen > 0) {
                val off = (pendingAddr - 0x1000_0000L).toInt()
                System.arraycopy(data, 0, flash, off, length)
                pendingTransferLen -= length
                return length
            }

            // Command packet (32 bytes)
            assertEquals(PicobootProtocol.CMD_PACKET_SIZE, length)
            val bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(PicobootProtocol.MAGIC, bb.getInt(0).toLong() and 0xFFFF_FFFFL)
            val token = bb.getInt(4).toLong() and 0xFFFF_FFFFL
            val cmdId = data[8].toInt() and 0xFF
            val transferLen = bb.getInt(12)
            commandsSeen.add(cmdId)
            pendingCmdId = cmdId
            pendingTransferLen = transferLen
            failNextZlp = false
            lastStatus = PicobootStatus(token, PicobootProtocol.STATUS_OK, cmdId, false)

            when (cmdId) {
                PicobootProtocol.CMD_EXCLUSIVE_ACCESS -> {
                    val mode = data[16].toInt() and 0xFF
                    if (failExclusiveEject && mode == PicobootProtocol.EXCLUSIVE_AND_EJECT) {
                        failNextZlp = true
                        lastStatus = PicobootStatus(token, 11, cmdId, false) // INVALID_ARG
                    }
                }
                PicobootProtocol.CMD_FLASH_ERASE -> {
                    val addr = bb.getInt(16).toLong() and 0xFFFF_FFFFL
                    val size = bb.getInt(20)
                    val off = (addr - 0x1000_0000L).toInt()
                    for (i in off until off + size) {
                        flash[i] = 0xFF.toByte()
                    }
                }
                PicobootProtocol.CMD_WRITE -> {
                    pendingAddr = bb.getInt(16).toLong() and 0xFFFF_FFFFL
                }
                PicobootProtocol.CMD_READ -> {
                    val addr = bb.getInt(16).toLong() and 0xFFFF_FFFFL
                    val size = bb.getInt(20)
                    val slice = readFlash(addr, size)
                    if (corruptReadByte && slice.isNotEmpty()) {
                        slice[0] = (slice[0].toInt() xor 0x01).toByte()
                    }
                    pendingReadData = slice
                    pendingReadOffset = 0
                }
            }
            return length
        }

        override fun bulkIn(buffer: ByteArray, length: Int, timeoutMs: Int): Int {
            if (failNextZlp) {
                failNextZlp = false
                pendingCmdId = null
                return -1
            }
            val rd = pendingReadData
            if (rd != null) {
                val rem = rd.size - pendingReadOffset
                val n = minOf(rem, length)
                System.arraycopy(rd, pendingReadOffset, buffer, 0, n)
                pendingReadOffset += n
                if (pendingReadOffset >= rd.size) {
                    pendingReadData = null
                }
                return n
            }
            // ZLP ACK for OUT / no-data commands
            pendingCmdId = null
            return 0
        }
    }
}

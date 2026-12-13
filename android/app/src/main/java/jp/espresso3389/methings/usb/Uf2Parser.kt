package jp.espresso3389.methings.usb

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.TreeMap
import java.util.TreeSet

enum class RpChip(
    val displayName: String,
    val usbPid: Int,
    val flashStart: Long,
    val flashEnd: Long,
    val ramStart: Long,
    val ramEnd: Long,
    val acceptedFamilyIds: Set<Long>,
) {
    RP2040(
        displayName = "RP2040",
        usbPid = 0x0003,
        flashStart = 0x1000_0000L,
        flashEnd = 0x1100_0000L,
        ramStart = 0x2000_0000L,
        ramEnd = 0x2004_2000L,
        acceptedFamilyIds = setOf(
            Uf2Parser.FAMILY_ID_RP2040,
            Uf2Parser.FAMILY_ID_ABSOLUTE,
            Uf2Parser.FAMILY_ID_DATA,
        ),
    ),
    RP2350(
        displayName = "RP2350",
        usbPid = 0x000F,
        flashStart = 0x1000_0000L,
        flashEnd = 0x1200_0000L,
        ramStart = 0x2000_0000L,
        ramEnd = 0x2008_2000L,
        acceptedFamilyIds = setOf(
            Uf2Parser.FAMILY_ID_RP2350_ARM_S,
            Uf2Parser.FAMILY_ID_RP2350_RISCV,
            Uf2Parser.FAMILY_ID_RP2350_ARM_NS,
            Uf2Parser.FAMILY_ID_ABSOLUTE,
            Uf2Parser.FAMILY_ID_DATA,
        ),
    );

    fun isFlashAddress(addr: Long, size: Long): Boolean =
        addr >= flashStart && (addr + size) <= flashEnd

    fun isRamAddress(addr: Long, size: Long): Boolean =
        addr >= ramStart && (addr + size) <= ramEnd

    companion object {
        const val RASPBERRY_PI_VID = 0x2E8A

        fun fromVidPid(vid: Int, pid: Int): RpChip? {
            if (vid != RASPBERRY_PI_VID) return null
            return entries.firstOrNull { it.usbPid == pid }
        }
    }
}

data class Uf2MemorySegment(
    val startAddr: Long,
    val data: ByteArray,
    val isFlash: Boolean,
) {
    val endAddr: Long get() = startAddr + data.size.toLong()
}

data class Uf2EraseRange(
    val startAddr: Long,
    val size: Long,
) {
    val endAddr: Long get() = startAddr + size
}

data class Uf2Image(
    val totalSizeBytes: Int,
    val totalBlocks: Int,
    val flashedBlocks: Int,
    val skippedBlocks: Int,
    val familyIds: List<Long>,
    val segments: List<Uf2MemorySegment>,
    val eraseRanges: List<Uf2EraseRange>,
) {
    val flashSegments: List<Uf2MemorySegment> get() = segments.filter { it.isFlash }
    val ramSegments: List<Uf2MemorySegment> get() = segments.filter { !it.isFlash }
    val totalWrittenBytes: Int get() = segments.sumOf { it.data.size }
    val totalErasedBytes: Long get() = eraseRanges.sumOf { it.size }
    val flashStart: Long? get() = flashSegments.minOfOrNull { it.startAddr }
    val flashEnd: Long? get() = flashSegments.maxOfOrNull { it.endAddr }
}

object Uf2Parser {
    const val BLOCK_SIZE = 512
    const val MAX_PAYLOAD_SIZE = 476
    const val FLASH_PAGE_SIZE = 256
    const val FLASH_SECTOR_SIZE = 4096

    const val MAGIC_START0 = 0x0A324655L // "UF2\n"
    const val MAGIC_START1 = 0x9E5D5157L
    const val MAGIC_END = 0x0AB16F30L

    const val FLAG_NOT_MAIN_FLASH = 0x00000001L
    const val FLAG_FAMILY_ID_PRESENT = 0x00002000L

    const val FAMILY_ID_RP2040 = 0xE48BFF56L
    const val FAMILY_ID_ABSOLUTE = 0xE48BFF57L
    const val FAMILY_ID_DATA = 0xE48BFF58L
    const val FAMILY_ID_RP2350_ARM_S = 0xE48BFF59L
    const val FAMILY_ID_RP2350_RISCV = 0xE48BFF5AL
    const val FAMILY_ID_RP2350_ARM_NS = 0xE48BFF5BL

    private const val U32_MASK = 0xFFFF_FFFFL

    fun parse(bytes: ByteArray, chip: RpChip = RpChip.RP2040): Uf2Image {
        require(bytes.isNotEmpty()) { "UF2 image is empty" }
        require(bytes.size % BLOCK_SIZE == 0) {
            "Invalid UF2 size ${bytes.size}: must be a multiple of $BLOCK_SIZE bytes"
        }

        val blockCount = bytes.size / BLOCK_SIZE
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

        val flashPages = TreeMap<Long, ByteArray>()
        val ramBytes = TreeMap<Long, Byte>()
        val allFamilyIds = LinkedHashSet<Long>()
        val matchedFamilyIds = LinkedHashSet<Long>()
        var flashedBlocks = 0
        var skippedBlocks = 0

        for (i in 0 until blockCount) {
            val base = i * BLOCK_SIZE
            val magic0 = bb.getInt(base).toLong() and U32_MASK
            val magic1 = bb.getInt(base + 4).toLong() and U32_MASK
            val magicEnd = bb.getInt(base + 508).toLong() and U32_MASK
            if (magic0 != MAGIC_START0 || magic1 != MAGIC_START1 || magicEnd != MAGIC_END) {
                throw IllegalArgumentException(
                    "Invalid UF2 magic at block $i (magic0=0x${magic0.toString(16)}, " +
                        "magic1=0x${magic1.toString(16)}, magicEnd=0x${magicEnd.toString(16)})"
                )
            }

            val flags = bb.getInt(base + 8).toLong() and U32_MASK
            val targetAddr = bb.getInt(base + 12).toLong() and U32_MASK
            val payloadSize = bb.getInt(base + 16)
            val familyId = if ((flags and FLAG_FAMILY_ID_PRESENT) != 0L) {
                bb.getInt(base + 28).toLong() and U32_MASK
            } else {
                null
            }
            if (familyId != null) {
                allFamilyIds.add(familyId)
            }

            if ((flags and FLAG_NOT_MAIN_FLASH) != 0L) {
                skippedBlocks++
                continue
            }

            if (familyId != null && familyId !in chip.acceptedFamilyIds) {
                skippedBlocks++
                continue
            }

            if (payloadSize < 0 || payloadSize > MAX_PAYLOAD_SIZE) {
                throw IllegalArgumentException(
                    "Invalid UF2 payloadSize=$payloadSize at block $i (max $MAX_PAYLOAD_SIZE)"
                )
            }
            if (payloadSize == 0) {
                skippedBlocks++
                continue
            }

            val payloadLenL = payloadSize.toLong()
            val isFlash = chip.isFlashAddress(targetAddr, payloadLenL)
            val isRam = !isFlash && chip.isRamAddress(targetAddr, payloadLenL)
            if (!isFlash && !isRam) {
                throw IllegalArgumentException(
                    "UF2 block $i targets unsupported ${chip.displayName} address " +
                        "0x${targetAddr.toString(16)} (size $payloadSize)"
                )
            }

            if (familyId != null) {
                matchedFamilyIds.add(familyId)
            }

            val dataOffset = base + 32
            if (isFlash) {
                for (offset in 0 until payloadSize) {
                    val addr = targetAddr + offset.toLong()
                    val pageBase = addr and 0xFFFF_FF00L
                    val pageOffset = (addr - pageBase).toInt()
                    val page = flashPages.getOrPut(pageBase) {
                        ByteArray(FLASH_PAGE_SIZE) { 0xFF.toByte() }
                    }
                    page[pageOffset] = bytes[dataOffset + offset]
                }
            } else {
                for (offset in 0 until payloadSize) {
                    ramBytes[targetAddr + offset.toLong()] = bytes[dataOffset + offset]
                }
            }
            flashedBlocks++
        }

        if (flashedBlocks == 0) {
            val found = allFamilyIds.joinToString(", ") { "0x${it.toString(16)}" }
            val detail = if (found.isNotEmpty()) " (found family IDs: $found)" else ""
            throw IllegalArgumentException(
                "UF2 contains no flashable blocks for ${chip.displayName}$detail"
            )
        }

        val segments = mutableListOf<Uf2MemorySegment>()
        segments.addAll(coalesceFlashPages(flashPages))
        segments.addAll(coalesceRamBytes(ramBytes))

        val eraseRanges = computeEraseRanges(flashPages.keys)

        return Uf2Image(
            totalSizeBytes = bytes.size,
            totalBlocks = blockCount,
            flashedBlocks = flashedBlocks,
            skippedBlocks = skippedBlocks,
            familyIds = matchedFamilyIds.toList(),
            segments = segments,
            eraseRanges = eraseRanges,
        )
    }

    private fun coalesceFlashPages(pages: TreeMap<Long, ByteArray>): List<Uf2MemorySegment> {
        if (pages.isEmpty()) return emptyList()
        val result = mutableListOf<Uf2MemorySegment>()
        val pageSizeL = FLASH_PAGE_SIZE.toLong()
        var currentStart: Long? = null
        var expectedNext = 0L
        val currentPages = mutableListOf<ByteArray>()

        fun flush() {
            val start = currentStart ?: return
            val merged = ByteArray(currentPages.size * FLASH_PAGE_SIZE)
            for (idx in currentPages.indices) {
                System.arraycopy(currentPages[idx], 0, merged, idx * FLASH_PAGE_SIZE, FLASH_PAGE_SIZE)
            }
            result.add(Uf2MemorySegment(startAddr = start, data = merged, isFlash = true))
            currentStart = null
            currentPages.clear()
        }

        for ((pageAddr, pageData) in pages) {
            if (currentStart == null) {
                currentStart = pageAddr
                expectedNext = pageAddr + pageSizeL
                currentPages.add(pageData)
            } else if (pageAddr == expectedNext) {
                currentPages.add(pageData)
                expectedNext += pageSizeL
            } else {
                flush()
                currentStart = pageAddr
                expectedNext = pageAddr + pageSizeL
                currentPages.add(pageData)
            }
        }
        flush()
        return result
    }

    private fun coalesceRamBytes(ramBytes: TreeMap<Long, Byte>): List<Uf2MemorySegment> {
        if (ramBytes.isEmpty()) return emptyList()
        val result = mutableListOf<Uf2MemorySegment>()
        var currentStart: Long? = null
        var expectedNext = 0L
        val buf = ArrayList<Byte>()

        fun flush() {
            val start = currentStart ?: return
            val arr = ByteArray(buf.size) { buf[it] }
            result.add(Uf2MemorySegment(startAddr = start, data = arr, isFlash = false))
            currentStart = null
            buf.clear()
        }

        for ((addr, b) in ramBytes) {
            if (currentStart == null) {
                currentStart = addr
                expectedNext = addr + 1L
                buf.add(b)
            } else if (addr == expectedNext) {
                buf.add(b)
                expectedNext += 1L
            } else {
                flush()
                currentStart = addr
                expectedNext = addr + 1L
                buf.add(b)
            }
        }
        flush()
        return result
    }

    private fun computeEraseRanges(pageAddrs: Set<Long>): List<Uf2EraseRange> {
        if (pageAddrs.isEmpty()) return emptyList()
        val sectorSizeL = FLASH_SECTOR_SIZE.toLong()
        val sectors = TreeSet<Long>()
        for (addr in pageAddrs) {
            sectors.add(addr and 0xFFFF_F000L)
        }
        val ranges = mutableListOf<Uf2EraseRange>()
        var rangeStart: Long? = null
        var rangeSize = 0L

        for (sector in sectors) {
            if (rangeStart == null) {
                rangeStart = sector
                rangeSize = sectorSizeL
            } else if (sector == rangeStart + rangeSize) {
                rangeSize += sectorSizeL
            } else {
                ranges.add(Uf2EraseRange(rangeStart, rangeSize))
                rangeStart = sector
                rangeSize = sectorSizeL
            }
        }
        if (rangeStart != null) {
            ranges.add(Uf2EraseRange(rangeStart, rangeSize))
        }
        return ranges
    }
}

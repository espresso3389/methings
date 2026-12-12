package jp.espresso3389.methings.usb

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap

data class DhcpOfferOrAck(
    val msgType: Int, // 2 = OFFER, 5 = ACK, 6 = NAK
    val xid: Int,
    val offeredIp: Int,
    val serverIp: Int,
    val subnetMask: Int,
    val routerIp: Int,
    val dnsServers: List<Int>,
    val leaseTimeSec: Int,
    val serverMac: ByteArray,
)

data class EcmIpConfig(
    val localIp: Int,
    val prefixLen: Int,
    val gatewayIp: Int,
    val subnetMask: Int,
    val dnsServers: List<Int> = emptyList(),
    val peerMac: ByteArray? = null,
    val viaDhcp: Boolean = false,
) {
    val localIpStr: String get() = UsbEcmL2Engine.ipToString(localIp)
    val gatewayIpStr: String get() = UsbEcmL2Engine.ipToString(gatewayIp)
    val networkAddressStr: String get() = UsbEcmL2Engine.ipToString(localIp and subnetMask)
    val peerMacStr: String get() = peerMac?.let { UsbEcmL2Engine.macToString(it) } ?: ""
}

sealed class InboundFrameAction {
    data class ForwardIpv4ToTun(val ipv4Packet: ByteArray) : InboundFrameAction()
    data class SendEthernetReply(val ethernetFrame: ByteArray) : InboundFrameAction()
    data class DhcpMessage(val dhcp: DhcpOfferOrAck) : InboundFrameAction()
    data object Ignore : InboundFrameAction()
}

/**
 * Pure Kotlin Ethernet II / ARP / DHCPv4 engine for userspace USB CDC-ECM bridging.
 * No Android framework dependencies so every frame builder and parser is unit-testable.
 */
class UsbEcmL2Engine(
    val hostMac: ByteArray,
) {
    init {
        require(hostMac.size == 6) { "MAC address must be 6 bytes" }
    }

    @Volatile
    var ipConfig: EcmIpConfig? = null

    @Volatile
    var peerMac: ByteArray? = null

    val arpTable = ConcurrentHashMap<Int, ByteArray>()

    fun configure(config: EcmIpConfig) {
        ipConfig = config
        if (config.peerMac != null && config.peerMac.size == 6) {
            peerMac = config.peerMac.copyOf()
            if (config.gatewayIp != 0) {
                arpTable[config.gatewayIp] = config.peerMac.copyOf()
            }
        }
    }

    fun handleInboundEthernetFrame(frame: ByteArray, length: Int = frame.size): InboundFrameAction {
        if (length < ETH_HEADER_LEN) return InboundFrameAction.Ignore
        val etherType = ((frame[12].toInt() and 0xFF) shl 8) or (frame[13].toInt() and 0xFF)
        val srcMac = frame.copyOfRange(6, 12)
        if (!isBroadcastOrZeroMac(srcMac) && !srcMac.contentEquals(hostMac)) {
            peerMac = srcMac
        }

        return when (etherType) {
            ETHERTYPE_ARP -> handleArp(frame, length, srcMac)
            ETHERTYPE_IPV4 -> handleIpv4(frame, length, srcMac)
            else -> InboundFrameAction.Ignore
        }
    }

    private fun handleArp(frame: ByteArray, length: Int, ethSrcMac: ByteArray): InboundFrameAction {
        if (length < ETH_HEADER_LEN + 28) return InboundFrameAction.Ignore
        val off = ETH_HEADER_LEN
        val htype = readU16(frame, off)
        val ptype = readU16(frame, off + 2)
        val hlen = frame[off + 4].toInt() and 0xFF
        val plen = frame[off + 5].toInt() and 0xFF
        val oper = readU16(frame, off + 6)
        if (htype != 1 || ptype != ETHERTYPE_IPV4 || hlen != 6 || plen != 4) {
            return InboundFrameAction.Ignore
        }

        val senderMac = frame.copyOfRange(off + 8, off + 14)
        val senderIp = readI32(frame, off + 14)
        val targetIp = readI32(frame, off + 24)

        if (senderIp != 0 && !isBroadcastOrZeroMac(senderMac)) {
            arpTable[senderIp] = senderMac
            if (!senderMac.contentEquals(hostMac)) {
                peerMac = senderMac
            }
        }

        val cfg = ipConfig ?: return InboundFrameAction.Ignore
        if (oper == ARP_OP_REQUEST && targetIp == cfg.localIp) {
            val reply = buildArpReply(
                dstMac = if (!isBroadcastOrZeroMac(senderMac)) senderMac else ethSrcMac,
                targetIp = senderIp,
                localIp = cfg.localIp,
            )
            return InboundFrameAction.SendEthernetReply(reply)
        }
        return InboundFrameAction.Ignore
    }

    private fun handleIpv4(frame: ByteArray, length: Int, srcMac: ByteArray): InboundFrameAction {
        val ipLen = length - ETH_HEADER_LEN
        if (ipLen < 20) return InboundFrameAction.Ignore
        val version = (frame[ETH_HEADER_LEN].toInt() ushr 4) and 0x0F
        if (version != 4) return InboundFrameAction.Ignore
        val ihl = (frame[ETH_HEADER_LEN].toInt() and 0x0F) * 4
        if (ihl < 20 || ipLen < ihl) return InboundFrameAction.Ignore

        val totalLen = readU16(frame, ETH_HEADER_LEN + 2)
        val effectiveIpLen = if (totalLen in ihl..ipLen) totalLen else ipLen
        val proto = frame[ETH_HEADER_LEN + 9].toInt() and 0xFF
        val srcIp = readI32(frame, ETH_HEADER_LEN + 12)

        if (srcIp != 0 && !isBroadcastOrZeroMac(srcMac) && !srcMac.contentEquals(hostMac)) {
            arpTable[srcIp] = srcMac
            peerMac = srcMac
        }

        // Check for DHCPv4 reply (UDP src port 67 -> dst port 68)
        if (proto == 17 && effectiveIpLen >= ihl + 8) {
            val udpOff = ETH_HEADER_LEN + ihl
            val srcPort = readU16(frame, udpOff)
            val dstPort = readU16(frame, udpOff + 2)
            if (srcPort == 67 && dstPort == 68) {
                val dhcp = parseDhcpPayload(frame, udpOff + 8, ETH_HEADER_LEN + effectiveIpLen - (udpOff + 8), srcMac)
                if (dhcp != null) {
                    return InboundFrameAction.DhcpMessage(dhcp)
                }
            }
        }

        return InboundFrameAction.ForwardIpv4ToTun(
            frame.copyOfRange(ETH_HEADER_LEN, ETH_HEADER_LEN + effectiveIpLen)
        )
    }

    /**
     * Wrap an outbound IPv4 packet from Android's TUN interface into an Ethernet II frame.
     * Returns one or two frames (an optional ARP Request first if destination MAC is unknown,
     * plus the Ethernet II IPv4 frame if a destination MAC or peerMac is available).
     */
    fun wrapOutboundIpv4FromTun(ipv4Packet: ByteArray, length: Int = ipv4Packet.size): List<ByteArray> {
        if (length < 20) return emptyList()
        val version = (ipv4Packet[0].toInt() ushr 4) and 0x0F
        if (version != 4) return emptyList()

        val dstIp = readI32(ipv4Packet, 16)
        val cfg = ipConfig

        val isBroadcast = dstIp == -1 ||
            (cfg != null && (dstIp and cfg.subnetMask.inv()) == cfg.subnetMask.inv())
        val isMulticast = (dstIp ushr 28) == 0x0E

        val out = ArrayList<ByteArray>(2)
        val dstMac: ByteArray = when {
            isBroadcast -> BROADCAST_MAC
            isMulticast -> byteArrayOf(
                0x01, 0x00, 0x5E,
                ((dstIp ushr 16) and 0x7F).toByte(),
                ((dstIp ushr 8) and 0xFF).toByte(),
                (dstIp and 0xFF).toByte(),
            )
            else -> {
                val nextHopIp = if (cfg != null && (dstIp and cfg.subnetMask) != (cfg.localIp and cfg.subnetMask) && cfg.gatewayIp != 0) {
                    cfg.gatewayIp
                } else {
                    dstIp
                }
                val resolved = arpTable[nextHopIp]
                if (resolved != null) {
                    resolved
                } else {
                    if (cfg != null) {
                        out.add(buildArpRequest(localIp = cfg.localIp, targetIp = nextHopIp))
                    }
                    // On a point-to-point USB CDC-ECM link, peerMac is almost always the single USB device.
                    peerMac ?: BROADCAST_MAC
                }
            }
        }

        val frameLen = (ETH_HEADER_LEN + length).coerceAtLeast(MIN_ETH_FRAME_LEN)
        val frame = ByteArray(frameLen)
        System.arraycopy(dstMac, 0, frame, 0, 6)
        System.arraycopy(hostMac, 0, frame, 6, 6)
        frame[12] = ((ETHERTYPE_IPV4 ushr 8) and 0xFF).toByte()
        frame[13] = (ETHERTYPE_IPV4 and 0xFF).toByte()
        System.arraycopy(ipv4Packet, 0, frame, ETH_HEADER_LEN, length)
        out.add(frame)
        return out
    }

    fun buildArpRequest(localIp: Int, targetIp: Int): ByteArray {
        val frame = ByteArray(MIN_ETH_FRAME_LEN)
        System.arraycopy(BROADCAST_MAC, 0, frame, 0, 6)
        System.arraycopy(hostMac, 0, frame, 6, 6)
        writeU16(frame, 12, ETHERTYPE_ARP)
        val off = ETH_HEADER_LEN
        writeU16(frame, off, 1) // Ethernet
        writeU16(frame, off + 2, ETHERTYPE_IPV4)
        frame[off + 4] = 6
        frame[off + 5] = 4
        writeU16(frame, off + 6, ARP_OP_REQUEST)
        System.arraycopy(hostMac, 0, frame, off + 8, 6)
        writeI32(frame, off + 14, localIp)
        // target MAC = 00:00:00:00:00:00
        writeI32(frame, off + 24, targetIp)
        return frame
    }

    fun buildArpReply(dstMac: ByteArray, targetIp: Int, localIp: Int): ByteArray {
        val frame = ByteArray(MIN_ETH_FRAME_LEN)
        System.arraycopy(dstMac, 0, frame, 0, 6)
        System.arraycopy(hostMac, 0, frame, 6, 6)
        writeU16(frame, 12, ETHERTYPE_ARP)
        val off = ETH_HEADER_LEN
        writeU16(frame, off, 1)
        writeU16(frame, off + 2, ETHERTYPE_IPV4)
        frame[off + 4] = 6
        frame[off + 5] = 4
        writeU16(frame, off + 6, ARP_OP_REPLY)
        System.arraycopy(hostMac, 0, frame, off + 8, 6)
        writeI32(frame, off + 14, localIp)
        System.arraycopy(dstMac, 0, frame, off + 18, 6)
        writeI32(frame, off + 24, targetIp)
        return frame
    }

    fun buildDhcpDiscover(xid: Int): ByteArray {
        val opts = byteArrayOf(
            53, 1, 1, // DHCP Message Type = DISCOVER
            55, 3, 1, 3, 6, // Parameter Request List: Subnet, Router, DNS
            255.toByte(), // End
        )
        return buildDhcpEthernetFrame(xid, opts)
    }

    fun buildDhcpRequest(xid: Int, requestedIp: Int, serverIp: Int): ByteArray {
        val opts = ByteArray(21)
        var p = 0
        opts[p++] = 53; opts[p++] = 1; opts[p++] = 3 // REQUEST (3)
        opts[p++] = 50; opts[p++] = 4; writeI32(opts, p, requestedIp); p += 4 // Requested IP (6)
        opts[p++] = 54; opts[p++] = 4; writeI32(opts, p, serverIp); p += 4 // Server ID (6)
        opts[p++] = 55; opts[p++] = 3; opts[p++] = 1; opts[p++] = 3; opts[p++] = 6 // Param list (5)
        opts[p] = 255.toByte() // End (1) -> total 21
        return buildDhcpEthernetFrame(xid, opts)
    }

    private fun buildDhcpEthernetFrame(xid: Int, dhcpOptions: ByteArray): ByteArray {
        val bootpLen = (240 + dhcpOptions.size).coerceAtLeast(300)
        val udpLen = 8 + bootpLen
        val ipLen = 20 + udpLen
        val frame = ByteArray(ETH_HEADER_LEN + ipLen)

        // Ethernet header: broadcast
        System.arraycopy(BROADCAST_MAC, 0, frame, 0, 6)
        System.arraycopy(hostMac, 0, frame, 6, 6)
        writeU16(frame, 12, ETHERTYPE_IPV4)

        // IPv4 header (0.0.0.0 -> 255.255.255.255, proto UDP=17)
        val ipOff = ETH_HEADER_LEN
        frame[ipOff] = 0x45
        frame[ipOff + 1] = 0x00
        writeU16(frame, ipOff + 2, ipLen)
        writeU16(frame, ipOff + 4, (xid and 0xFFFF))
        writeU16(frame, ipOff + 6, 0x0000)
        frame[ipOff + 8] = 64
        frame[ipOff + 9] = 17 // UDP
        writeU16(frame, ipOff + 10, 0)
        writeI32(frame, ipOff + 12, 0) // 0.0.0.0
        writeI32(frame, ipOff + 16, -1) // 255.255.255.255
        writeU16(frame, ipOff + 10, ipv4HeaderChecksum(frame, ipOff, 20))

        // UDP header (68 -> 67)
        val udpOff = ipOff + 20
        writeU16(frame, udpOff, 68)
        writeU16(frame, udpOff + 2, 67)
        writeU16(frame, udpOff + 4, udpLen)
        writeU16(frame, udpOff + 6, 0)

        // BOOTP / DHCP payload
        val dOff = udpOff + 8
        frame[dOff] = 1 // BOOTREQUEST
        frame[dOff + 1] = 1 // Ethernet
        frame[dOff + 2] = 6 // MAC len
        frame[dOff + 3] = 0 // hops
        writeI32(frame, dOff + 4, xid)
        writeU16(frame, dOff + 10, 0x8000) // Broadcast flag
        System.arraycopy(hostMac, 0, frame, dOff + 28, 6) // chaddr
        // Magic cookie: 99.130.83.99
        frame[dOff + 236] = 99
        frame[dOff + 237] = 130.toByte()
        frame[dOff + 238] = 83
        frame[dOff + 239] = 99
        System.arraycopy(dhcpOptions, 0, frame, dOff + 240, dhcpOptions.size)

        // Compute UDP checksum over IPv4 pseudo-header + UDP segment
        writeU16(frame, udpOff + 6, udpIpv4Checksum(frame, ipOff, udpOff, udpLen))
        return frame
    }

    private fun parseDhcpPayload(buf: ByteArray, off: Int, len: Int, srcMac: ByteArray): DhcpOfferOrAck? {
        if (len < 240) return null
        if ((buf[off].toInt() and 0xFF) != 2) return null // BOOTREPLY
        if (buf[off + 236] != 99.toByte() ||
            buf[off + 237] != 130.toByte() ||
            buf[off + 238] != 83.toByte() ||
            buf[off + 239] != 99.toByte()
        ) {
            return null
        }

        val xid = readI32(buf, off + 4)
        val yiaddr = readI32(buf, off + 16)
        val siaddr = readI32(buf, off + 20)

        var msgType = 0
        var serverId = siaddr
        var subnetMask = 0xFFFFFF00.toInt() // default /24
        var routerIp = 0
        var leaseTime = 3600
        val dnsList = ArrayList<Int>()

        var p = off + 240
        val end = off + len
        while (p < end) {
            val code = buf[p++].toInt() and 0xFF
            if (code == 0) continue // PAD
            if (code == 255) break // END
            if (p >= end) break
            val optLen = buf[p++].toInt() and 0xFF
            if (p + optLen > end) break
            when (code) {
                53 -> if (optLen >= 1) msgType = buf[p].toInt() and 0xFF
                1 -> if (optLen >= 4) subnetMask = readI32(buf, p)
                3 -> if (optLen >= 4) routerIp = readI32(buf, p)
                51 -> if (optLen >= 4) leaseTime = readI32(buf, p)
                54 -> if (optLen >= 4) serverId = readI32(buf, p)
                6 -> {
                    var dp = 0
                    while (dp + 4 <= optLen) {
                        dnsList.add(readI32(buf, p + dp))
                        dp += 4
                    }
                }
            }
            p += optLen
        }

        if (msgType != 2 && msgType != 5 && msgType != 6) return null
        if (routerIp == 0) routerIp = serverId

        return DhcpOfferOrAck(
            msgType = msgType,
            xid = xid,
            offeredIp = yiaddr,
            serverIp = serverId,
            subnetMask = subnetMask,
            routerIp = routerIp,
            dnsServers = dnsList,
            leaseTimeSec = leaseTime,
            serverMac = srcMac.copyOf(),
        )
    }

    companion object {
        const val ETH_HEADER_LEN = 14
        const val MIN_ETH_FRAME_LEN = 60
        const val ETHERTYPE_IPV4 = 0x0800
        const val ETHERTYPE_ARP = 0x0806
        const val ARP_OP_REQUEST = 1
        const val ARP_OP_REPLY = 2
        val BROADCAST_MAC = byteArrayOf(
            0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(),
            0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(),
        )

        /**
         * Parse the CDC-ECM Functional Descriptor (bDescriptorType=0x24, bDescriptorSubtype=0x0F)
         * from raw USB descriptors to obtain iMACAddress (string descriptor index).
         */
        fun parseCdcEcmMacStringIndex(rawDescriptors: ByteArray): Int? {
            var pos = 0
            while (pos + 2 <= rawDescriptors.size) {
                val len = rawDescriptors[pos].toInt() and 0xFF
                if (len < 2 || pos + len > rawDescriptors.size) break
                val type = rawDescriptors[pos + 1].toInt() and 0xFF
                // CS_INTERFACE (0x24), Ethernet Networking Functional Descriptor (0x0F), iMACAddress at offset 3
                if (type == 0x24 && len >= 4 && (rawDescriptors[pos + 2].toInt() and 0xFF) == 0x0F) {
                    val idx = rawDescriptors[pos + 3].toInt() and 0xFF
                    if (idx > 0) return idx
                }
                pos += len
            }
            return null
        }

        fun parseHexMac(text: String): ByteArray? {
            val clean = text.replace(":", "").replace("-", "").trim()
            if (clean.length != 12) return null
            return runCatching {
                ByteArray(6) { i -> clean.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
            }.getOrNull()
        }

        /**
         * Per USB CDC-ECM 1.2 spec (5.2.3.1), iMACAddress in the Ethernet Networking Functional
         * Descriptor specifies the host interface's 48-bit MAC address (e.g. TinyUSB uses
         * iMACAddress for the host and XORs the last byte for the device's own lwIP MAC).
         * Use iMACAddress directly as the host MAC when present (ensuring unicast bit=0).
         */
        fun deriveHostMac(cdcEcmHostMac: ByteArray?): ByteArray {
            if (cdcEcmHostMac != null && cdcEcmHostMac.size == 6) {
                val m = cdcEcmHostMac.copyOf()
                m[0] = (m[0].toInt() and 0xFE).toByte() // ensure unicast
                return m
            }
            return byteArrayOf(0x02, 0x4D, 0x65, 0x54, 0x68, 0x02) // 02:4d:65:54:68:02
        }

        fun parseIpv4(ip: String): Int {
            val parts = ip.trim().split(".")
            require(parts.size == 4) { "Invalid IPv4 address: $ip" }
            var res = 0
            for (p in parts) {
                val v = p.toInt()
                require(v in 0..255) { "Invalid IPv4 octet in $ip" }
                res = (res shl 8) or v
            }
            return res
        }

        fun ipToString(ip: Int): String =
            "${(ip ushr 24) and 0xFF}.${(ip ushr 16) and 0xFF}.${(ip ushr 8) and 0xFF}.${ip and 0xFF}"

        fun macToString(mac: ByteArray): String =
            mac.joinToString(":") { "%02x".format(it.toInt() and 0xFF) }

        fun subnetMaskToPrefixLen(mask: Int): Int {
            var count = 0
            var m = mask
            for (i in 0 until 32) {
                if ((m and Int.MIN_VALUE) != 0) {
                    count++
                    m = m shl 1
                } else {
                    break
                }
            }
            return count.coerceIn(8, 30)
        }

        fun prefixLenToSubnetMask(prefixLen: Int): Int {
            val p = prefixLen.coerceIn(1, 32)
            return if (p == 32) -1 else (-1 shl (32 - p))
        }

        fun ipv4HeaderChecksum(buf: ByteArray, off: Int, len: Int): Int {
            var sum = 0L
            var i = 0
            while (i + 1 < len) {
                sum += (((buf[off + i].toInt() and 0xFF) shl 8) or (buf[off + i + 1].toInt() and 0xFF))
                i += 2
            }
            if (i < len) {
                sum += (buf[off + i].toInt() and 0xFF) shl 8
            }
            while ((sum ushr 16) != 0L) {
                sum = (sum and 0xFFFFL) + (sum ushr 16)
            }
            return (sum.inv() and 0xFFFFL).toInt()
        }

        fun udpIpv4Checksum(buf: ByteArray, ipOff: Int, udpOff: Int, udpLen: Int): Int {
            var sum = 0L
            // Pseudo-header: src IP, dst IP, 0x00, proto(17), udpLen
            sum += readU16(buf, ipOff + 12)
            sum += readU16(buf, ipOff + 14)
            sum += readU16(buf, ipOff + 16)
            sum += readU16(buf, ipOff + 18)
            sum += 17 // UDP
            sum += udpLen
            var i = 0
            while (i + 1 < udpLen) {
                sum += readU16(buf, udpOff + i)
                i += 2
            }
            if (i < udpLen) {
                sum += (buf[udpOff + i].toInt() and 0xFF) shl 8
            }
            while ((sum ushr 16) != 0L) {
                sum = (sum and 0xFFFFL) + (sum ushr 16)
            }
            val res = (sum.inv() and 0xFFFFL).toInt()
            return if (res == 0) 0xFFFF else res
        }

        private fun isBroadcastOrZeroMac(mac: ByteArray): Boolean {
            if (mac.size != 6) return true
            val allZero = mac.all { it == 0.toByte() }
            val allFf = mac.all { it == 0xFF.toByte() }
            return allZero || allFf
        }

        private fun readU16(buf: ByteArray, off: Int): Int =
            ((buf[off].toInt() and 0xFF) shl 8) or (buf[off + 1].toInt() and 0xFF)

        private fun readI32(buf: ByteArray, off: Int): Int =
            ByteBuffer.wrap(buf, off, 4).order(ByteOrder.BIG_ENDIAN).int

        private fun writeU16(buf: ByteArray, off: Int, v: Int) {
            buf[off] = ((v ushr 8) and 0xFF).toByte()
            buf[off + 1] = (v and 0xFF).toByte()
        }

        private fun writeI32(buf: ByteArray, off: Int, v: Int) {
            buf[off] = ((v ushr 24) and 0xFF).toByte()
            buf[off + 1] = ((v ushr 16) and 0xFF).toByte()
            buf[off + 2] = ((v ushr 8) and 0xFF).toByte()
            buf[off + 3] = (v and 0xFF).toByte()
        }
    }
}

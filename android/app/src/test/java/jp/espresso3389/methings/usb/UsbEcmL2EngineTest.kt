package jp.espresso3389.methings.usb

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UsbEcmL2EngineTest {

    @Test
    fun parsesCdcEcmMacStringIndexAndDerivesDistinctHostMac() {
        // Minimal raw descriptor stream containing a CDC-ECM Functional Descriptor (len=13, type=0x24, subtype=0x0F, iMACAddress=6)
        val raw = byteArrayOf(
            0x09, 0x04, 0x00, 0x00, 0x01, 0x02, 0x06, 0x00, 0x00,
            0x0D, 0x24, 0x0F, 0x06, 0x00, 0x00, 0x00, 0x00, 0xEA.toByte(), 0x05, 0x00, 0x00, 0x00,
        )
        assertEquals(6, UsbEcmL2Engine.parseCdcEcmMacStringIndex(raw))

        val devMac = UsbEcmL2Engine.parseHexMac("0202846A9600")
        assertNotNull(devMac)
        val hostMac = UsbEcmL2Engine.deriveHostMac(devMac)
        assertFalse(hostMac.contentEquals(devMac!!))
        assertEquals(0x02, hostMac[0].toInt() and 0x03) // locally administered, unicast
    }

    @Test
    fun repliesToArpRequestForLocalIpAndLearnsPeerMac() {
        val hostMac = byteArrayOf(0x02, 0x4D, 0x65, 0x54, 0x68, 0x02)
        val peerMac = byteArrayOf(0x02, 0x02, 0x84.toByte(), 0x6A, 0x96.toByte(), 0x00)
        val engine = UsbEcmL2Engine(hostMac)
        val localIp = UsbEcmL2Engine.parseIpv4("192.168.7.2")
        val peerIp = UsbEcmL2Engine.parseIpv4("192.168.7.1")
        engine.configure(
            EcmIpConfig(
                localIp = localIp,
                prefixLen = 24,
                gatewayIp = peerIp,
                subnetMask = UsbEcmL2Engine.prefixLenToSubnetMask(24),
            )
        )

        // Build ARP request from peer asking "who has 192.168.7.2? tell 192.168.7.1"
        val peerEngine = UsbEcmL2Engine(peerMac)
        val req = peerEngine.buildArpRequest(localIp = peerIp, targetIp = localIp)

        val action = engine.handleInboundEthernetFrame(req)
        assertTrue(action is InboundFrameAction.SendEthernetReply)
        val reply = (action as InboundFrameAction.SendEthernetReply).ethernetFrame
        assertArrayEquals(peerMac, reply.copyOfRange(0, 6))
        assertArrayEquals(hostMac, reply.copyOfRange(6, 12))
        // ARP opcode = 2 (REPLY)
        assertEquals(2, ((reply[20].toInt() and 0xFF) shl 8) or (reply[21].toInt() and 0xFF))
        // Learned peer MAC in ARP table
        assertArrayEquals(peerMac, engine.arpTable[peerIp])
    }

    @Test
    fun wrapsAndUnwrapsIpv4FramesWithLearnedArp() {
        val hostMac = byteArrayOf(0x02, 0x4D, 0x65, 0x54, 0x68, 0x02)
        val peerMac = byteArrayOf(0x02, 0x02, 0x84.toByte(), 0x6A, 0x96.toByte(), 0x00)
        val engine = UsbEcmL2Engine(hostMac)
        val localIp = UsbEcmL2Engine.parseIpv4("192.168.7.2")
        val peerIp = UsbEcmL2Engine.parseIpv4("192.168.7.1")
        engine.configure(
            EcmIpConfig(
                localIp = localIp,
                prefixLen = 24,
                gatewayIp = peerIp,
                subnetMask = UsbEcmL2Engine.prefixLenToSubnetMask(24),
                peerMac = peerMac,
            )
        )

        // Construct minimal 20-byte IPv4 packet from 192.168.7.2 -> 192.168.7.1
        val pkt = ByteArray(20)
        pkt[0] = 0x45
        pkt[3] = 20
        pkt[9] = 1 // ICMP
        pkt[12] = 192.toByte(); pkt[13] = 168.toByte(); pkt[14] = 7; pkt[15] = 2
        pkt[16] = 192.toByte(); pkt[17] = 168.toByte(); pkt[18] = 7; pkt[19] = 1

        val outFrames = engine.wrapOutboundIpv4FromTun(pkt)
        assertEquals(1, outFrames.size)
        val eth = outFrames[0]
        assertTrue(eth.size >= UsbEcmL2Engine.MIN_ETH_FRAME_LEN)
        assertArrayEquals(peerMac, eth.copyOfRange(0, 6))
        assertArrayEquals(hostMac, eth.copyOfRange(6, 12))
        assertEquals(0x0800, ((eth[12].toInt() and 0xFF) shl 8) or (eth[13].toInt() and 0xFF))

        // Unwrap inbound IPv4 frame (swap src/dst MACs to simulate peer sending)
        val inbound = eth.copyOf()
        System.arraycopy(hostMac, 0, inbound, 0, 6)
        System.arraycopy(peerMac, 0, inbound, 6, 6)
        val action = engine.handleInboundEthernetFrame(inbound)
        assertTrue(action is InboundFrameAction.ForwardIpv4ToTun)
        val unwrapped = (action as InboundFrameAction.ForwardIpv4ToTun).ipv4Packet
        assertEquals(20, unwrapped.size)
        assertArrayEquals(pkt, unwrapped)
    }

    @Test
    fun buildsValidDhcpDiscoverAndParsesDhcpOffer() {
        val hostMac = byteArrayOf(0x02, 0x4D, 0x65, 0x54, 0x68, 0x02)
        val serverMac = byteArrayOf(0x02, 0x02, 0x84.toByte(), 0x6A, 0x96.toByte(), 0x00)
        val engine = UsbEcmL2Engine(hostMac)
        val xid = 0x12345678
        val discover = engine.buildDhcpDiscover(xid)

        // Verify IPv4 header checksum validates to 0
        assertEquals(0, UsbEcmL2Engine.ipv4HeaderChecksum(discover, 14, 20))
        // Verify UDP ports 68 -> 67
        assertEquals(68, ((discover[34].toInt() and 0xFF) shl 8) or (discover[35].toInt() and 0xFF))
        assertEquals(67, ((discover[36].toInt() and 0xFF) shl 8) or (discover[37].toInt() and 0xFF))

        // Build a synthetic DHCP OFFER from 192.168.7.1 offering 192.168.7.2/24
        val offer = discover.copyOf()
        System.arraycopy(hostMac, 0, offer, 0, 6)
        System.arraycopy(serverMac, 0, offer, 6, 6)
        // Swap UDP ports to 67 -> 68
        offer[34] = 0; offer[35] = 67
        offer[36] = 0; offer[37] = 68
        // BOOTREPLY
        val dOff = 14 + 20 + 8
        offer[dOff] = 2
        // yiaddr = 192.168.7.2
        offer[dOff + 16] = 192.toByte(); offer[dOff + 17] = 168.toByte(); offer[dOff + 18] = 7; offer[dOff + 19] = 2
        // siaddr = 192.168.7.1
        offer[dOff + 20] = 192.toByte(); offer[dOff + 21] = 168.toByte(); offer[dOff + 22] = 7; offer[dOff + 23] = 1
        // Options: 53=2 (OFFER), 1=255.255.255.0, 3=192.168.7.1, 54=192.168.7.1, 255=END
        val opts = byteArrayOf(
            53, 1, 2,
            1, 4, 255.toByte(), 255.toByte(), 255.toByte(), 0,
            3, 4, 192.toByte(), 168.toByte(), 7, 1,
            54, 4, 192.toByte(), 168.toByte(), 7, 1,
            255.toByte(),
        )
        System.arraycopy(opts, 0, offer, dOff + 240, opts.size)

        val action = engine.handleInboundEthernetFrame(offer)
        assertTrue(action is InboundFrameAction.DhcpMessage)
        val parsed = (action as InboundFrameAction.DhcpMessage).dhcp
        assertEquals(2, parsed.msgType)
        assertEquals(xid, parsed.xid)
        assertEquals("192.168.7.2", UsbEcmL2Engine.ipToString(parsed.offeredIp))
        assertEquals("192.168.7.1", UsbEcmL2Engine.ipToString(parsed.routerIp))
        assertEquals(24, UsbEcmL2Engine.subnetMaskToPrefixLen(parsed.subnetMask))
        assertArrayEquals(serverMac, parsed.serverMac)

        // Verify DHCP REQUEST builds cleanly without IndexOutOfBounds and has valid IPv4 checksum
        val reqFrame = engine.buildDhcpRequest(xid, parsed.offeredIp, parsed.serverIp)
        assertEquals(0, UsbEcmL2Engine.ipv4HeaderChecksum(reqFrame, 14, 20))
        assertEquals(3, reqFrame[dOff + 242].toInt() and 0xFF) // DHCP REQUEST
        assertEquals(255, reqFrame[dOff + 260].toInt() and 0xFF) // END option
    }
}

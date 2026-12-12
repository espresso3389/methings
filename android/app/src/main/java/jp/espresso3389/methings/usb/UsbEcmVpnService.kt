package jp.espresso3389.methings.usb

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConfiguration
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.content.ContextCompat
import jp.espresso3389.methings.device.PermissionHelper
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

data class UsbEcmState(
    val running: Boolean = false,
    val phase: String = "stopped", // stopped | starting | dhcp | running | error
    val deviceId: Int? = null,
    val deviceName: String = "",
    val productName: String = "",
    val vid: String = "",
    val pid: String = "",
    val localIp: String = "",
    val prefixLen: Int = 0,
    val gatewayIp: String = "",
    val subnetRoute: String = "",
    val hostMac: String = "",
    val peerMac: String = "",
    val viaDhcp: Boolean = false,
    val mtu: Int = 1500,
    val rxPackets: Long = 0,
    val txPackets: Long = 0,
    val rxBytes: Long = 0,
    val txBytes: Long = 0,
    val lastError: String = "",
)

/**
 * Android VpnService that creates a subnet-only TUN interface (never hijacking 0.0.0.0/0)
 * for bridging standard IPv4 traffic (HTTP, TCP, UDP, QUIC, WebTransport) to a USB CDC-ECM device.
 */
class UsbEcmVpnService : VpnService() {

    companion object {
        private const val TAG = "UsbEcmVpnService"
        const val ACTION_START = "jp.espresso3389.methings.v2.USB_ECM_VPN_START"
        const val ACTION_STOP = "jp.espresso3389.methings.v2.USB_ECM_VPN_STOP"

        const val EXTRA_LOCAL_IP = "local_ip"
        const val EXTRA_PREFIX_LEN = "prefix_len"
        const val EXTRA_ROUTE_NET = "route_net"
        const val EXTRA_MTU = "mtu"

        @Volatile
        internal var pendingEstablish: CompletableDeferred<ParcelFileDescriptor?>? = null

        @Volatile
        internal var onRevokedCallback: (() -> Unit)? = null

        @Volatile
        private var activeInstance: UsbEcmVpnService? = null

        fun requestStop(context: Context) {
            runCatching {
                activeInstance?.stopSelf()
                val intent = Intent(context, UsbEcmVpnService::class.java).setAction(ACTION_STOP)
                context.startService(intent)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        activeInstance = this
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val localIp = intent.getStringExtra(EXTRA_LOCAL_IP).orEmpty()
                val prefixLen = intent.getIntExtra(EXTRA_PREFIX_LEN, 24)
                val routeNet = intent.getStringExtra(EXTRA_ROUTE_NET).orEmpty()
                val mtu = intent.getIntExtra(EXTRA_MTU, 1500).coerceIn(576, 1500)
                val deferred = pendingEstablish
                pendingEstablish = null
                val pfd = runCatching {
                    val builder = Builder()
                        .setSession("me.things USB Ethernet")
                        .setMtu(mtu)
                        .addAddress(localIp, prefixLen)
                        .addRoute(routeNet, prefixLen)
                        .setBlocking(true)
                    builder.establish()
                }.onFailure { e ->
                    Log.e(TAG, "Failed to establish USB ECM TUN", e)
                }.getOrNull()
                deferred?.complete(pfd)
                if (pfd == null) {
                    stopSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onRevoke() {
        Log.i(TAG, "VPN permission revoked by user/system")
        onRevokedCallback?.invoke()
        stopSelf()
        super.onRevoke()
    }

    override fun onDestroy() {
        if (activeInstance === this) activeInstance = null
        super.onDestroy()
    }
}

/**
 * Userspace USB CDC-ECM driver + Android VpnService TUN bridge.
 * Switches/claims CDC-ECM interfaces, negotiates IPv4 via DHCPv4 (or static fallback),
 * opens a subnet-only TUN via UsbEcmVpnService, and bridges L2 Ethernet frames full-duplex.
 */
class UsbEcmBridgeController(
    private val context: Context,
    private val usbSerial: UsbSerialManager,
) {
    private companion object {
        const val TAG = "UsbEcmBridge"
        const val DEFAULT_FALLBACK_IP = "192.168.7.2"
        const val DEFAULT_FALLBACK_GATEWAY = "192.168.7.1"
        const val DEFAULT_FALLBACK_PREFIX = 24
        const val DEFAULT_MTU = 1500
    }

    private val usbManager: UsbManager by lazy {
        context.getSystemService(Context.USB_SERVICE) as UsbManager
    }

    private val _state = MutableStateFlow(UsbEcmState())
    val state: StateFlow<UsbEcmState> = _state.asStateFlow()

    private val lifecycleLock = Any()
    private val usbWriteLock = Any()
    private val runningFlag = AtomicBoolean(false)

    private var activeConnection: UsbDeviceConnection? = null
    private var activeCommIf: UsbInterface? = null
    private var activeDataIf: UsbInterface? = null
    private var activeOutEp: UsbEndpoint? = null
    private var activeInEp: UsbEndpoint? = null
    private var activeTunPfd: ParcelFileDescriptor? = null
    private var activeDeviceId: Int? = null
    private var usbRxThread: Thread? = null
    private var tunRxThread: Thread? = null

    private val rxPackets = AtomicLong(0)
    private val txPackets = AtomicLong(0)
    private val rxBytes = AtomicLong(0)
    private val txBytes = AtomicLong(0)

    init {
        UsbEcmVpnService.onRevokedCallback = { stop("VPN revoked") }
        val filter = IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                if (intent.action != UsbManager.ACTION_USB_DEVICE_DETACHED) return
                val dev = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                }
                if (dev != null && dev.deviceId == activeDeviceId) {
                    stop("USB device detached")
                }
            }
        }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    fun snapshotState(): UsbEcmState = _state.value.copy(
        rxPackets = rxPackets.get(),
        txPackets = txPackets.get(),
        rxBytes = rxBytes.get(),
        txBytes = txBytes.get(),
    )

    suspend fun start(
        deviceId: Int? = null,
        staticIp: String? = null,
        prefixLen: Int? = null,
        gatewayIp: String? = null,
        dhcpTimeoutMs: Long = 4500L,
        mtu: Int = DEFAULT_MTU,
    ): Result<UsbEcmState> = withContext(Dispatchers.IO) {
        stop()

        val candidates = usbManager.deviceList.values.toList()
        val device = if (deviceId != null) {
            candidates.firstOrNull { it.deviceId == deviceId }
        } else {
            candidates.firstOrNull { findCdcEcmConfig(it) != null } ?: candidates.firstOrNull()
        } ?: return@withContext Result.failure(IllegalStateException("No USB CDC-ECM device connected"))

        val ecmMatch = findCdcEcmConfig(device)
            ?: return@withContext Result.failure(
                IllegalStateException(
                    "Device ${device.productName ?: device.deviceName} has no CDC-ECM configuration"
                )
            )

        _state.value = UsbEcmState(
            running = false,
            phase = "starting",
            deviceId = device.deviceId,
            deviceName = device.deviceName,
            productName = device.productName ?: "",
            vid = "0x${device.vendorId.toString(16)}",
            pid = "0x${device.productId.toString(16)}",
        )

        // 1. Ensure Android USB permission
        if (!usbSerial.ensurePermission(device)) {
            val msg = "USB permission denied or timed out"
            _state.value = _state.value.copy(phase = "error", lastError = msg)
            return@withContext Result.failure(IllegalStateException(msg))
        }

        // 2. Ensure Android VPN permission
        if (!PermissionHelper.ensureVpnPermission(context)) {
            val msg = "VPN permission denied or timed out (approve the Android VPN prompt on device)"
            _state.value = _state.value.copy(phase = "error", lastError = msg)
            return@withContext Result.failure(IllegalStateException(msg))
        }

        // Release any active serial connection first
        usbSerial.close()

        val conn = usbManager.openDevice(device)
            ?: return@withContext failStart("Failed to open USB device connection")

        try {
            // 3. Switch to CDC-ECM configuration (detaching any kernel driver if needed)
            val setOk = conn.setConfiguration(ecmMatch.config)
            if (!setOk) {
                Log.w(TAG, "setConfiguration(${ecmMatch.config.id}) returned false; attempting force-detach and claim")
                // If another config's interface is kernel-claimed, try detaching config 0 interfaces and retrying once
                if (device.configurationCount > 1 && ecmMatch.configIndex != 0) {
                    val cfg0 = device.getConfiguration(0)
                    for (i in 0 until cfg0.interfaceCount) {
                        val iface = cfg0.getInterface(i)
                        runCatching {
                            if (conn.claimInterface(iface, true)) {
                                conn.releaseInterface(iface)
                            }
                        }
                    }
                    val retryOk = conn.setConfiguration(ecmMatch.config)
                    Log.i(TAG, "setConfiguration retry result=$retryOk")
                }
            }

            // 4. Claim CDC-ECM Comm & Data interfaces (force=true detaches kernel cdc_ether if bound)
            if (!conn.claimInterface(ecmMatch.commIf, true)) {
                return@withContext failStart("Failed to claim CDC-ECM comm interface #${ecmMatch.commIf.id}", conn)
            }
            if (!conn.claimInterface(ecmMatch.dataAltIf, true)) {
                runCatching { conn.releaseInterface(ecmMatch.commIf) }
                return@withContext failStart("Failed to claim CDC-ECM data interface #${ecmMatch.dataAltIf.id}", conn)
            }
            if (!conn.setInterface(ecmMatch.dataAltIf)) {
                Log.w(TAG, "setInterface(alt=${ecmMatch.dataAltIf.alternateSetting}) returned false")
            }

            // 5. Read device MAC from CDC-ECM functional descriptor (if exposed) and derive host MAC
            val deviceMac = readCdcEcmDeviceMac(conn)
            val hostMac = UsbEcmL2Engine.deriveHostMac(deviceMac)
            val l2 = UsbEcmL2Engine(hostMac)
            if (deviceMac != null) {
                l2.peerMac = deviceMac
            }

            // 6. Send SET_ETHERNET_PACKET_FILTER (0x21, 0x43, wValue=0x000F, wIndex=commIf.id)
            val filterRes = conn.controlTransfer(
                0x21, // Host->Device | Class | Interface
                0x43, // SET_ETHERNET_PACKET_FILTER
                0x000F, // PROMISCUOUS | ALL_MULTICAST | DIRECTED | BROADCAST
                ecmMatch.commIf.id,
                null,
                0,
                1000,
            )
            Log.i(TAG, "SET_ETHERNET_PACKET_FILTER result=$filterRes hostMac=${UsbEcmL2Engine.macToString(hostMac)} devMac=${deviceMac?.let { UsbEcmL2Engine.macToString(it) }}")

            // 7. Negotiate IPv4 via DHCPv4 (unless explicit staticIp provided)
            val ipCfg: EcmIpConfig = if (!staticIp.isNullOrBlank()) {
                val pLen = (prefixLen ?: DEFAULT_FALLBACK_PREFIX).coerceIn(8, 30)
                val localInt = UsbEcmL2Engine.parseIpv4(staticIp)
                val mask = UsbEcmL2Engine.prefixLenToSubnetMask(pLen)
                val gwInt = if (!gatewayIp.isNullOrBlank()) {
                    UsbEcmL2Engine.parseIpv4(gatewayIp)
                } else {
                    (localInt and mask) or 1
                }
                EcmIpConfig(
                    localIp = localInt,
                    prefixLen = pLen,
                    gatewayIp = gwInt,
                    subnetMask = mask,
                    peerMac = l2.peerMac,
                    viaDhcp = false,
                )
            } else {
                _state.value = _state.value.copy(phase = "dhcp", hostMac = UsbEcmL2Engine.macToString(hostMac))
                val negotiated = runDhcpHandshake(conn, ecmMatch.inEp, ecmMatch.outEp, l2, dhcpTimeoutMs.coerceIn(1000L, 12000L))
                negotiated ?: run {
                    Log.w(TAG, "DHCPv4 timed out; falling back to $DEFAULT_FALLBACK_IP/$DEFAULT_FALLBACK_PREFIX")
                    val pLen = (prefixLen ?: DEFAULT_FALLBACK_PREFIX).coerceIn(8, 30)
                    val mask = UsbEcmL2Engine.prefixLenToSubnetMask(pLen)
                    val localInt = UsbEcmL2Engine.parseIpv4(DEFAULT_FALLBACK_IP)
                    val gwInt = UsbEcmL2Engine.parseIpv4(gatewayIp?.takeIf { it.isNotBlank() } ?: DEFAULT_FALLBACK_GATEWAY)
                    EcmIpConfig(
                        localIp = localInt,
                        prefixLen = pLen,
                        gatewayIp = gwInt,
                        subnetMask = mask,
                        peerMac = l2.peerMac,
                        viaDhcp = false,
                    )
                }
            }

            l2.configure(ipCfg)

            // 8. Establish subnet-only Android TUN interface via UsbEcmVpnService
            val clampedMtu = mtu.coerceIn(576, 1500)
            val deferred = CompletableDeferred<ParcelFileDescriptor?>()
            UsbEcmVpnService.pendingEstablish = deferred
            val vpnIntent = Intent(context, UsbEcmVpnService::class.java).apply {
                action = UsbEcmVpnService.ACTION_START
                putExtra(UsbEcmVpnService.EXTRA_LOCAL_IP, ipCfg.localIpStr)
                putExtra(UsbEcmVpnService.EXTRA_PREFIX_LEN, ipCfg.prefixLen)
                putExtra(UsbEcmVpnService.EXTRA_ROUTE_NET, ipCfg.networkAddressStr)
                putExtra(UsbEcmVpnService.EXTRA_MTU, clampedMtu)
            }
            context.startService(vpnIntent)
            val tunPfd = withTimeoutOrNull(8000L) { deferred.await() }
            if (tunPfd == null) {
                UsbEcmVpnService.pendingEstablish = null
                return@withContext failStart("Failed to establish Android VpnService TUN interface", conn, ecmMatch.commIf, ecmMatch.dataAltIf)
            }

            // 9. Start full-duplex USB <-> TUN IO loops
            rxPackets.set(0)
            txPackets.set(0)
            rxBytes.set(0)
            txBytes.set(0)

            synchronized(lifecycleLock) {
                activeConnection = conn
                activeCommIf = ecmMatch.commIf
                activeDataIf = ecmMatch.dataAltIf
                activeInEp = ecmMatch.inEp
                activeOutEp = ecmMatch.outEp
                activeTunPfd = tunPfd
                activeDeviceId = device.deviceId
                runningFlag.set(true)
            }

            // Send initial ARP probe for gateway so peer MAC & ARP table are warm immediately
            if (ipCfg.gatewayIp != 0) {
                sendEthernetFrame(conn, ecmMatch.outEp, l2.buildArpRequest(ipCfg.localIp, ipCfg.gatewayIp))
            }

            val tunIn = FileInputStream(tunPfd.fileDescriptor)
            val tunOut = FileOutputStream(tunPfd.fileDescriptor)

            val rxT = Thread({
                val buf = ByteArray(2048)
                while (runningFlag.get()) {
                    val n = conn.bulkTransfer(ecmMatch.inEp, buf, buf.size, 500)
                    if (n < 0) {
                        continue // timeout or transient EAGAIN
                    }
                    if (n < UsbEcmL2Engine.ETH_HEADER_LEN) continue
                    when (val action = l2.handleInboundEthernetFrame(buf, n)) {
                        is InboundFrameAction.ForwardIpv4ToTun -> {
                            rxPackets.incrementAndGet()
                            rxBytes.addAndGet(action.ipv4Packet.size.toLong())
                            runCatching { tunOut.write(action.ipv4Packet) }
                                .onFailure { if (runningFlag.get()) Log.w(TAG, "TUN write error: ${it.message}") }
                        }
                        is InboundFrameAction.SendEthernetReply -> {
                            sendEthernetFrame(conn, ecmMatch.outEp, action.ethernetFrame)
                        }
                        is InboundFrameAction.DhcpMessage, InboundFrameAction.Ignore -> {}
                    }
                }
            }, "UsbEcm-UsbRx").apply { isDaemon = true }

            val txT = Thread({
                val buf = ByteArray(2048)
                while (runningFlag.get()) {
                    val n = try {
                        tunIn.read(buf)
                    } catch (e: Exception) {
                        if (runningFlag.get()) Log.w(TAG, "TUN read ended: ${e.message}")
                        break
                    }
                    if (n <= 0) break
                    val frames = l2.wrapOutboundIpv4FromTun(buf, n)
                    for (frame in frames) {
                        if (sendEthernetFrame(conn, ecmMatch.outEp, frame)) {
                            txPackets.incrementAndGet()
                            txBytes.addAndGet(frame.size.toLong())
                        }
                    }
                }
            }, "UsbEcm-TunRx").apply { isDaemon = true }

            synchronized(lifecycleLock) {
                usbRxThread = rxT
                tunRxThread = txT
            }
            rxT.start()
            txT.start()

            val newState = UsbEcmState(
                running = true,
                phase = "running",
                deviceId = device.deviceId,
                deviceName = device.deviceName,
                productName = device.productName ?: "",
                vid = "0x${device.vendorId.toString(16)}",
                pid = "0x${device.productId.toString(16)}",
                localIp = ipCfg.localIpStr,
                prefixLen = ipCfg.prefixLen,
                gatewayIp = ipCfg.gatewayIpStr,
                subnetRoute = "${ipCfg.networkAddressStr}/${ipCfg.prefixLen}",
                hostMac = UsbEcmL2Engine.macToString(hostMac),
                peerMac = l2.peerMac?.let { UsbEcmL2Engine.macToString(it) } ?: "",
                viaDhcp = ipCfg.viaDhcp,
                mtu = clampedMtu,
            )
            _state.value = newState
            Result.success(newState)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start USB CDC-ECM bridge", e)
            failStart(e.message ?: "USB CDC-ECM start error", conn, ecmMatch.commIf, ecmMatch.dataAltIf)
        }
    }

    fun stop(reason: String = "") {
        val oldConn: UsbDeviceConnection?
        val oldComm: UsbInterface?
        val oldData: UsbInterface?
        val oldPfd: ParcelFileDescriptor?
        val oldRx: Thread?
        val oldTx: Thread?

        synchronized(lifecycleLock) {
            runningFlag.set(false)
            oldConn = activeConnection
            oldComm = activeCommIf
            oldData = activeDataIf
            oldPfd = activeTunPfd
            oldRx = usbRxThread
            oldTx = tunRxThread
            activeConnection = null
            activeCommIf = null
            activeDataIf = null
            activeInEp = null
            activeOutEp = null
            activeTunPfd = null
            activeDeviceId = null
            usbRxThread = null
            tunRxThread = null
        }

        runCatching { oldPfd?.close() }
        runCatching { oldRx?.interrupt() }
        runCatching { oldTx?.interrupt() }
        if (oldConn != null) {
            runCatching { if (oldData != null) oldConn.releaseInterface(oldData) }
            runCatching { if (oldComm != null) oldConn.releaseInterface(oldComm) }
            runCatching { oldConn.close() }
        }
        UsbEcmVpnService.requestStop(context)

        _state.value = _state.value.copy(
            running = false,
            phase = "stopped",
            lastError = reason,
            rxPackets = rxPackets.get(),
            txPackets = txPackets.get(),
            rxBytes = rxBytes.get(),
            txBytes = txBytes.get(),
        )
    }

    private fun failStart(
        message: String,
        conn: UsbDeviceConnection? = null,
        commIf: UsbInterface? = null,
        dataIf: UsbInterface? = null,
    ): Result<UsbEcmState> {
        if (conn != null) {
            runCatching { if (dataIf != null) conn.releaseInterface(dataIf) }
            runCatching { if (commIf != null) conn.releaseInterface(commIf) }
            runCatching { conn.close() }
        }
        _state.value = _state.value.copy(running = false, phase = "error", lastError = message)
        return Result.failure(IllegalStateException(message))
    }

    private fun sendEthernetFrame(conn: UsbDeviceConnection, outEp: UsbEndpoint, frame: ByteArray): Boolean {
        synchronized(usbWriteLock) {
            val written = conn.bulkTransfer(outEp, frame, frame.size, 1000)
            if (written < 0) return false
            // CDC-ECM requires a Zero-Length Packet (ZLP) when frame length is an exact multiple of maxPacketSize.
            val mps = outEp.maxPacketSize
            if (mps > 0 && frame.isNotEmpty() && frame.size % mps == 0) {
                conn.bulkTransfer(outEp, ByteArray(0), 0, 500)
            }
            return true
        }
    }

    private fun runDhcpHandshake(
        conn: UsbDeviceConnection,
        inEp: UsbEndpoint,
        outEp: UsbEndpoint,
        l2: UsbEcmL2Engine,
        timeoutMs: Long,
    ): EcmIpConfig? {
        val xid = Random.nextInt()
        val deadline = System.currentTimeMillis() + timeoutMs
        val buf = ByteArray(2048)

        var offer: DhcpOfferOrAck? = null
        var nextSendAt = 0L

        while (System.currentTimeMillis() < deadline) {
            val now = System.currentTimeMillis()
            if (now >= nextSendAt) {
                val frame = if (offer == null) {
                    l2.buildDhcpDiscover(xid)
                } else {
                    l2.buildDhcpRequest(xid, offer.offeredIp, offer.serverIp)
                }
                sendEthernetFrame(conn, outEp, frame)
                nextSendAt = now + 800L
            }

            val n = conn.bulkTransfer(inEp, buf, buf.size, 250)
            if (n < UsbEcmL2Engine.ETH_HEADER_LEN) continue
            val action = l2.handleInboundEthernetFrame(buf, n)
            if (action is InboundFrameAction.DhcpMessage && action.dhcp.xid == xid) {
                val msg = action.dhcp
                if (msg.msgType == 2 && offer == null && msg.offeredIp != 0) {
                    offer = msg
                    Log.i(TAG, "DHCP OFFER: ip=${UsbEcmL2Engine.ipToString(msg.offeredIp)} gw=${UsbEcmL2Engine.ipToString(msg.routerIp)}")
                    sendEthernetFrame(conn, outEp, l2.buildDhcpRequest(xid, msg.offeredIp, msg.serverIp))
                    nextSendAt = System.currentTimeMillis() + 800L
                } else if (msg.msgType == 5 && msg.offeredIp != 0) {
                    Log.i(TAG, "DHCP ACK: ip=${UsbEcmL2Engine.ipToString(msg.offeredIp)} gw=${UsbEcmL2Engine.ipToString(msg.routerIp)}")
                    val mask = if (msg.subnetMask != 0) msg.subnetMask else 0xFFFFFF00.toInt()
                    val prefix = UsbEcmL2Engine.subnetMaskToPrefixLen(mask)
                    return EcmIpConfig(
                        localIp = msg.offeredIp,
                        prefixLen = prefix,
                        gatewayIp = msg.routerIp,
                        subnetMask = mask,
                        dnsServers = msg.dnsServers,
                        peerMac = msg.serverMac,
                        viaDhcp = true,
                    )
                }
            }
        }
        return null
    }

    private fun readCdcEcmDeviceMac(conn: UsbDeviceConnection): ByteArray? {
        return runCatching {
            val raw = conn.rawDescriptors ?: return null
            val macStrIdx = UsbEcmL2Engine.parseCdcEcmMacStringIndex(raw) ?: return null
            val strBuf = ByteArray(256)
            // GET_DESCRIPTOR (0x06), STRING (0x03) << 8 | macStrIdx, lang 0x0409
            val n = conn.controlTransfer(0x80, 0x06, (0x03 shl 8) or macStrIdx, 0x0409, strBuf, strBuf.size, 1000)
            if (n < 4) return null
            val text = String(strBuf, 2, n - 2, StandardCharsets.UTF_16LE).trim()
            UsbEcmL2Engine.parseHexMac(text)
        }.getOrNull()
    }

    private data class CdcEcmMatch(
        val configIndex: Int,
        val config: UsbConfiguration,
        val commIf: UsbInterface,
        val dataAltIf: UsbInterface,
        val inEp: UsbEndpoint,
        val outEp: UsbEndpoint,
    )

    private fun findCdcEcmConfig(device: UsbDevice): CdcEcmMatch? {
        for (cIdx in 0 until device.configurationCount) {
            val cfg = device.getConfiguration(cIdx)
            var commIf: UsbInterface? = null
            var dataAltIf: UsbInterface? = null
            var inEp: UsbEndpoint? = null
            var outEp: UsbEndpoint? = null

            for (iIdx in 0 until cfg.interfaceCount) {
                val iface = cfg.getInterface(iIdx)
                if (iface.interfaceClass == UsbConstants.USB_CLASS_COMM && iface.interfaceSubclass == 6) {
                    commIf = iface
                } else if (iface.interfaceClass == UsbConstants.USB_CLASS_CDC_DATA && iface.endpointCount >= 2) {
                    var foundIn: UsbEndpoint? = null
                    var foundOut: UsbEndpoint? = null
                    for (eIdx in 0 until iface.endpointCount) {
                        val ep = iface.getEndpoint(eIdx)
                        if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                            if (ep.direction == UsbConstants.USB_DIR_IN) foundIn = ep
                            else if (ep.direction == UsbConstants.USB_DIR_OUT) foundOut = ep
                        }
                    }
                    if (foundIn != null && foundOut != null) {
                        dataAltIf = iface
                        inEp = foundIn
                        outEp = foundOut
                    }
                }
            }

            if (commIf != null && dataAltIf != null && inEp != null && outEp != null) {
                return CdcEcmMatch(cIdx, cfg, commIf, dataAltIf, inEp, outEp)
            }
        }
        return null
    }
}

package jp.espresso3389.methings.usb

import com.hoho.android.usbserial.driver.UsbSerialPort
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight loopback-only RFC2217 (Telnet COM Port Control) TCP-to-USB-Serial bridge.
 * Allows esptool.py, arduino-cli, mpremote, and pyserial inside Termux Ubuntu to flash and
 * communicate directly with the phone's USB-C OTG serial device (including DTR/RTS bootloader
 * auto-reset and dynamic baud rate switching up to 921600 bps) via:
 *   rfc2217://127.0.0.1:33396
 */
class UsbSerialRfc2217Bridge(
    private val usbSerial: UsbSerialManager,
    val port: Int = DEFAULT_PORT,
) {
    companion object {
        const val DEFAULT_PORT = 33396

        private const val IAC = 0xFF
        private const val DONT = 0xFE
        private const val DO = 0xFD
        private const val WONT = 0xFC
        private const val WILL = 0xFB
        private const val SB = 0xFA
        private const val SE = 0xF0

        private const val OPT_BINARY = 0
        private const val OPT_SGA = 3
        private const val OPT_COM_PORT = 44

        private const val CMD_SET_BAUDRATE = 1
        private const val CMD_SET_DATASIZE = 2
        private const val CMD_SET_PARITY = 3
        private const val CMD_SET_STOPSIZE = 4
        private const val CMD_SET_CONTROL = 5
        private const val CMD_SET_LINESTATE_MASK = 10
        private const val CMD_SET_MODEMSTATE_MASK = 11
        private const val CMD_PURGE_DATA = 12
    }

    private val running = AtomicBoolean(false)
    @Volatile private var boundAvfBridge: Boolean = false
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var activeClient: Socket? = null
    @Volatile private var acceptThread: Thread? = null

    val isRunning: Boolean get() = running.get()
    val url: String get() = "rfc2217://127.0.0.1:$port"

    fun start(allowAvfBridge: Boolean = false): Result<String> {
        if (running.get() && boundAvfBridge == allowAvfBridge) return Result.success(url)
        if (running.get()) stop()
        return try {
            val bindAddr = if (allowAvfBridge) InetAddress.getByName("0.0.0.0") else InetAddress.getByName("127.0.0.1")
            val srv = ServerSocket(port, 4, bindAddr)
            srv.reuseAddress = true
            serverSocket = srv
            boundAvfBridge = allowAvfBridge
            running.set(true)
            val t = Thread({ acceptLoop(srv, allowAvfBridge) }, "usb-rfc2217-bridge").apply { isDaemon = true }
            acceptThread = t
            t.start()
            Result.success(url)
        } catch (e: Exception) {
            stop()
            Result.failure(e)
        }
    }

    private fun isAvfBridgeClient(sock: Socket): Boolean {
        val localAddr = sock.localAddress ?: return false
        val remoteAddr = sock.inetAddress ?: return false
        if (localAddr.isLoopbackAddress || remoteAddr.isLoopbackAddress) return true
        val niName = runCatching { NetworkInterface.getByInetAddress(localAddr)?.name?.lowercase() }
            .getOrNull() ?: return false
        val externalPrefixes = listOf(
            "wlan", "swlan", "ap", "p2p", "eth", "rmnet", "ccmni", "wwan", "clat",
            "rndis", "usb", "ncm", "bt-pan", "tun", "wg", "tailscale"
        )
        if (externalPrefixes.any { niName.startsWith(it) }) return false
        return localAddr.isSiteLocalAddress || localAddr.isLinkLocalAddress
    }

    fun stop() {
        running.set(false)
        boundAvfBridge = false
        usbSerial.rawReadListener = null
        runCatching { activeClient?.close() }
        activeClient = null
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    private fun acceptLoop(srv: ServerSocket, allowAvfBridge: Boolean) {
        while (running.get()) {
            val sock = try {
                srv.accept()
            } catch (_: Exception) {
                if (!running.get()) break
                continue
            }
            if (allowAvfBridge && !isAvfBridgeClient(sock)) {
                runCatching { sock.close() }
                continue
            }
            // Single active client at a time (close any stale connection)
            runCatching { activeClient?.close() }
            activeClient = sock
            handleClient(sock)
            if (activeClient === sock) activeClient = null
        }
    }

    private fun handleClient(sock: Socket) {
        sock.tcpNoDelay = true
        val outLock = Object()
        val out: OutputStream = sock.getOutputStream()

        var curBaud = usbSerial.state.value.baudRate.takeIf { it > 0 } ?: 115200
        var curDataBits = 8
        var curParity = UsbSerialPort.PARITY_NONE
        var curStopBits = UsbSerialPort.STOPBITS_1
        var curDtr = false
        var curRts = false

        fun sendRaw(bytes: ByteArray) {
            synchronized(outLock) {
                runCatching {
                    out.write(bytes)
                    out.flush()
                }
            }
        }

        fun sendSubneg(cmdReply: Int, payload: ByteArray) {
            val baos = ByteArrayOutputStream(payload.size + 8)
            baos.write(IAC)
            baos.write(SB)
            baos.write(OPT_COM_PORT)
            baos.write(cmdReply)
            for (b in payload) {
                val v = b.toInt() and 0xFF
                baos.write(v)
                if (v == IAC) baos.write(IAC)
            }
            baos.write(IAC)
            baos.write(SE)
            sendRaw(baos.toByteArray())
        }

        // Advertise RFC2217 binary + suppress-go-ahead + com-port-option
        sendRaw(
            byteArrayOf(
                IAC.toByte(), WILL.toByte(), OPT_BINARY.toByte(),
                IAC.toByte(), DO.toByte(), OPT_BINARY.toByte(),
                IAC.toByte(), WILL.toByte(), OPT_SGA.toByte(),
                IAC.toByte(), DO.toByte(), OPT_SGA.toByte(),
                IAC.toByte(), WILL.toByte(), OPT_COM_PORT.toByte(),
                IAC.toByte(), DO.toByte(), OPT_COM_PORT.toByte(),
            )
        )

        // Forward USB serial RX -> TCP socket with IAC escaping
        usbSerial.rawReadListener = { data ->
            if (data.isNotEmpty() && !sock.isClosed) {
                val escaped = ByteArrayOutputStream(data.size + 8)
                for (b in data) {
                    val v = b.toInt() and 0xFF
                    escaped.write(v)
                    if (v == IAC) escaped.write(IAC)
                }
                sendRaw(escaped.toByteArray())
            }
        }

        fun handleComPortSubneg(sb: ByteArray) {
            if (sb.size < 2 || (sb[0].toInt() and 0xFF) != OPT_COM_PORT) return
            val cmd = sb[1].toInt() and 0xFF
            when (cmd) {
                CMD_SET_BAUDRATE -> {
                    if (sb.size >= 6) {
                        val reqBaud = ((sb[2].toInt() and 0xFF) shl 24) or
                            ((sb[3].toInt() and 0xFF) shl 16) or
                            ((sb[4].toInt() and 0xFF) shl 8) or
                            (sb[5].toInt() and 0xFF)
                        if (reqBaud > 0) {
                            curBaud = reqBaud
                            runCatching { usbSerial.setParameters(curBaud, curDataBits, curStopBits, curParity) }
                        }
                    }
                    sendSubneg(
                        100 + CMD_SET_BAUDRATE,
                        byteArrayOf(
                            ((curBaud ushr 24) and 0xFF).toByte(),
                            ((curBaud ushr 16) and 0xFF).toByte(),
                            ((curBaud ushr 8) and 0xFF).toByte(),
                            (curBaud and 0xFF).toByte(),
                        )
                    )
                }
                CMD_SET_DATASIZE -> {
                    val req = if (sb.size >= 3) sb[2].toInt() and 0xFF else 0
                    if (req in 5..8) {
                        curDataBits = req
                        runCatching { usbSerial.setParameters(curBaud, curDataBits, curStopBits, curParity) }
                    }
                    sendSubneg(100 + CMD_SET_DATASIZE, byteArrayOf(curDataBits.toByte()))
                }
                CMD_SET_PARITY -> {
                    val req = if (sb.size >= 3) sb[2].toInt() and 0xFF else 0
                    val mapped = when (req) {
                        1 -> UsbSerialPort.PARITY_NONE
                        2 -> UsbSerialPort.PARITY_ODD
                        3 -> UsbSerialPort.PARITY_EVEN
                        4 -> UsbSerialPort.PARITY_MARK
                        5 -> UsbSerialPort.PARITY_SPACE
                        else -> null
                    }
                    if (mapped != null) {
                        curParity = mapped
                        runCatching { usbSerial.setParameters(curBaud, curDataBits, curStopBits, curParity) }
                    }
                    val respCode = when (curParity) {
                        UsbSerialPort.PARITY_ODD -> 2
                        UsbSerialPort.PARITY_EVEN -> 3
                        UsbSerialPort.PARITY_MARK -> 4
                        UsbSerialPort.PARITY_SPACE -> 5
                        else -> 1
                    }
                    sendSubneg(100 + CMD_SET_PARITY, byteArrayOf(respCode.toByte()))
                }
                CMD_SET_STOPSIZE -> {
                    val req = if (sb.size >= 3) sb[2].toInt() and 0xFF else 0
                    val mapped = when (req) {
                        1 -> UsbSerialPort.STOPBITS_1
                        2 -> UsbSerialPort.STOPBITS_2
                        3 -> UsbSerialPort.STOPBITS_1_5
                        else -> null
                    }
                    if (mapped != null) {
                        curStopBits = mapped
                        runCatching { usbSerial.setParameters(curBaud, curDataBits, curStopBits, curParity) }
                    }
                    val respCode = when (curStopBits) {
                        UsbSerialPort.STOPBITS_2 -> 2
                        UsbSerialPort.STOPBITS_1_5 -> 3
                        else -> 1
                    }
                    sendSubneg(100 + CMD_SET_STOPSIZE, byteArrayOf(respCode.toByte()))
                }
                CMD_SET_CONTROL -> {
                    val v = if (sb.size >= 3) sb[2].toInt() and 0xFF else 0
                    val reply = when (v) {
                        0 -> 1 // No flow control
                        7 -> if (curDtr) 8 else 9
                        8 -> {
                            curDtr = true
                            runCatching { usbSerial.setSignals(dtr = true) }
                            8
                        }
                        9 -> {
                            curDtr = false
                            runCatching { usbSerial.setSignals(dtr = false) }
                            9
                        }
                        10 -> if (curRts) 11 else 12
                        11 -> {
                            curRts = true
                            runCatching { usbSerial.setSignals(rts = true) }
                            11
                        }
                        12 -> {
                            curRts = false
                            runCatching { usbSerial.setSignals(rts = false) }
                            12
                        }
                        else -> v
                    }
                    sendSubneg(100 + CMD_SET_CONTROL, byteArrayOf(reply.toByte()))
                }
                CMD_PURGE_DATA -> {
                    val v = if (sb.size >= 3) sb[2].toInt() and 0xFF else 3
                    usbSerial.clearReadBuffer()
                    sendSubneg(100 + CMD_PURGE_DATA, byteArrayOf(v.toByte()))
                }
                CMD_SET_LINESTATE_MASK, CMD_SET_MODEMSTATE_MASK -> {
                    val v = if (sb.size >= 3) sb[2].toInt() and 0xFF else 0
                    sendSubneg(100 + cmd, byteArrayOf(v.toByte()))
                }
            }
        }

        // Parse TCP RX -> USB serial TX + RFC2217 control
        try {
            val input = sock.getInputStream()
            val buf = ByteArray(8192)
            val txBatch = ByteArrayOutputStream(4096)
            val subBuf = ByteArrayOutputStream(64)

            // 0=DATA, 1=IAC, 2=NEG(DO/DONT/WILL/WONT), 3=SB, 4=SB_IAC
            var state = 0
            var negCmd = 0

            fun flushTx() {
                if (txBatch.size() > 0) {
                    val bytes = txBatch.toByteArray()
                    txBatch.reset()
                    runCatching { usbSerial.writeBytes(bytes, timeoutMs = 4000) }
                }
            }

            while (running.get() && !sock.isClosed) {
                val n = input.read(buf)
                if (n <= 0) break
                for (i in 0 until n) {
                    val b = buf[i].toInt() and 0xFF
                    when (state) {
                        0 -> {
                            if (b == IAC) {
                                state = 1
                            } else {
                                txBatch.write(b)
                            }
                        }
                        1 -> {
                            when (b) {
                                IAC -> {
                                    txBatch.write(IAC)
                                    state = 0
                                }
                                DO, DONT, WILL, WONT -> {
                                    flushTx()
                                    negCmd = b
                                    state = 2
                                }
                                SB -> {
                                    flushTx()
                                    subBuf.reset()
                                    state = 3
                                }
                                else -> state = 0
                            }
                        }
                        2 -> {
                            val supported = (b == OPT_BINARY || b == OPT_SGA || b == OPT_COM_PORT)
                            when (negCmd) {
                                DO -> sendRaw(byteArrayOf(IAC.toByte(), (if (supported) WILL else WONT).toByte(), b.toByte()))
                                WILL -> sendRaw(byteArrayOf(IAC.toByte(), (if (supported) DO else DONT).toByte(), b.toByte()))
                            }
                            state = 0
                        }
                        3 -> {
                            if (b == IAC) {
                                state = 4
                            } else {
                                subBuf.write(b)
                            }
                        }
                        4 -> {
                            when (b) {
                                SE -> {
                                    handleComPortSubneg(subBuf.toByteArray())
                                    state = 0
                                }
                                IAC -> {
                                    subBuf.write(IAC)
                                    state = 3
                                }
                                else -> state = 0
                            }
                        }
                    }
                }
                flushTx()
            }
        } catch (_: Exception) {
        } finally {
            usbSerial.rawReadListener = null
            runCatching { sock.close() }
        }
    }
}

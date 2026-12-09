package jp.espresso3389.methings.service

import jp.espresso3389.methings.MethingsApp
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Minimal loopback-only (127.0.0.1:33390) HTTP debug bridge for direct ADB interaction
 * (`adb forward tcp:33390 tcp:33390`). Zero external dependencies.
 */
class DebugBridgeServer(
    private val app: MethingsApp,
    private val port: Int = 33390,
) {
    private val running = AtomicBoolean(false)
    private val executor = Executors.newCachedThreadPool()
    private var serverSocket: ServerSocket? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        executor.execute {
            try {
                val ss = ServerSocket(port, 16, InetAddress.getByName("127.0.0.1"))
                serverSocket = ss
                while (running.get()) {
                    val client = ss.accept()
                    executor.execute { handleClient(client) }
                }
            } catch (_: Exception) {
                // Socket closed on stop
            }
        }
    }

    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    private fun handleClient(socket: Socket) {
        socket.use { sock ->
            sock.soTimeout = 10_000
            val input = BufferedInputStream(sock.getInputStream())
            val headerBytes = readUntilHeadersEnd(input) ?: return
            val headerText = String(headerBytes, StandardCharsets.UTF_8)
            val lines = headerText.split("\r\n")
            val requestLine = lines.firstOrNull()?.split(" ") ?: return
            if (requestLine.size < 2) return

            val method = requestLine[0].uppercase()
            val fullPath = requestLine[1]
            val path = fullPath.substringBefore('?')
            val query = fullPath.substringAfter('?', "")

            var contentLength = 0
            for (line in lines.drop(1)) {
                val idx = line.indexOf(':')
                if (idx > 0 && line.substring(0, idx).trim().equals("content-length", ignoreCase = true)) {
                    contentLength = line.substring(idx + 1).trim().toIntOrNull() ?: 0
                }
            }

            val bodyStr = if (contentLength > 0 && contentLength <= 2 * 1024 * 1024) {
                val buf = ByteArray(contentLength)
                var read = 0
                while (read < contentLength) {
                    val n = input.read(buf, read, contentLength - read)
                    if (n <= 0) break
                    read += n
                }
                String(buf, 0, read, StandardCharsets.UTF_8)
            } else ""

            val (status, respJson) = route(method, path, query, bodyStr)
            val respBytes = respJson.toByteArray(StandardCharsets.UTF_8)
            val httpResp = buildString {
                append("HTTP/1.1 $status OK\r\n")
                append("Content-Type: application/json; charset=utf-8\r\n")
                append("Content-Length: ${respBytes.size}\r\n")
                append("Connection: close\r\n\r\n")
            }.toByteArray(StandardCharsets.UTF_8)

            val out = sock.getOutputStream()
            out.write(httpResp)
            out.write(respBytes)
            out.flush()
        }
    }

    private fun route(method: String, path: String, query: String, body: String): Pair<Int, String> {
        return try {
            when {
                method == "GET" && path == "/status" -> {
                    val settings = app.settingsStore.settings.value
                    val obj = JSONObject().apply {
                        put("running", app.agentRunner.isRunning.value)
                        put("status_text", app.agentRunner.statusText.value)
                        put("active_session_id", app.agentRunner.activeSessionId.value)
                        put("active_session_title", app.agentRunner.activeSessionTitle.value)
                        put("entries_count", app.agentRunner.chatEntries.value.size)
                        put("model", settings.model)
                        put("autonomous_mode", settings.autonomousMode)
                        put("usb_open", app.usbSerial.isOpen)
                        put("usb_devices", app.usbSerial.listDevices().size)
                        put("memories_count", app.memoryStore.items.value.size)
                    }
                    200 to obj.toString(2)
                }

                method == "GET" && path == "/entries" -> {
                    val lastN = Regex("last=(\\d+)").find(query)?.groupValues?.get(1)?.toIntOrNull() ?: 20
                    val entries = app.agentRunner.chatEntries.value.takeLast(lastN.coerceIn(1, 200))
                    val arr = JSONArray()
                    for (e in entries) {
                        arr.put(JSONObject().apply {
                            put("id", e.id)
                            put("role", e.role.name)
                            if (e.title != null) put("title", e.title)
                            put("text", e.text)
                            put("has_image", e.imageBase64Jpeg != null)
                        })
                    }
                    200 to JSONObject().put("count", arr.length()).put("entries", arr).toString(2)
                }

                method == "POST" && path == "/chat" -> {
                    val json = JSONObject(body)
                    val prompt = json.getString("prompt").trim()
                    if (prompt.isEmpty()) return 400 to JSONObject().put("error", "empty prompt").toString()
                    app.agentRunner.sendUserMessage(prompt)
                    200 to JSONObject().put("ok", true).put("sent", prompt).toString()
                }

                method == "POST" && path == "/cancel" -> {
                    app.agentRunner.cancel()
                    200 to JSONObject().put("ok", true).toString()
                }

                method == "POST" && path == "/compact" -> {
                    app.agentRunner.compactNow()
                    200 to JSONObject().put("ok", true).toString()
                }

                method == "POST" && path == "/new_session" -> {
                    app.agentRunner.newSession()
                    200 to JSONObject().put("ok", true).put("session_id", app.agentRunner.activeSessionId.value).toString()
                }

                else -> 404 to JSONObject().put("error", "not_found").toString()
            }
        } catch (e: Exception) {
            500 to JSONObject().put("error", e.message ?: e.javaClass.simpleName).toString()
        }
    }

    private fun readUntilHeadersEnd(input: BufferedInputStream): ByteArray? {
        val baos = ByteArrayOutputStream()
        var state = 0
        while (baos.size() < 16384) {
            val b = input.read()
            if (b < 0) return if (baos.size() > 0) baos.toByteArray() else null
            baos.write(b)
            state = when {
                state == 0 && b == '\r'.code -> 1
                state == 1 && b == '\n'.code -> 2
                state == 2 && b == '\r'.code -> 3
                state == 3 && b == '\n'.code -> return baos.toByteArray()
                b == '\r'.code -> 1
                else -> 0
            }
        }
        return baos.toByteArray()
    }
}

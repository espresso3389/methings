package jp.espresso3389.methings.service

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException

class ClientIoGuardTest {
    private val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
    private val errors = mutableListOf<IOException>()

    @After fun tearDown() = server.close()

    private fun connect(): Pair<Socket, Socket> {
        val client = Socket(server.inetAddress, server.localPort)
        return client to server.accept()
    }

    @Test fun clientThatHangsUpBeforeTheResponseIsContained() {
        val (client, accepted) = connect()
        client.setSoLinger(true, 0)
        client.close()

        guardClientIo(errors::add) {
            accepted.use { sock ->
                val chunk = ByteArray(64 * 1024)
                repeat(100) { sock.getOutputStream().write(chunk) }
            }
        }

        assertEquals(1, errors.size)
        assertTrue(accepted.isClosed)
    }

    @Test fun clientThatNeverSendsARequestIsContained() {
        val (client, accepted) = connect()
        client.use {
            guardClientIo(errors::add) {
                accepted.use { sock ->
                    sock.soTimeout = 50
                    sock.getInputStream().read()
                }
            }
        }

        assertTrue(errors.single() is SocketTimeoutException)
        assertTrue(accepted.isClosed)
    }

    @Test fun programmingErrorsAreNotHidden() {
        assertThrows(IllegalStateException::class.java) {
            guardClientIo(errors::add) { error("bug") }
        }
        assertTrue(errors.isEmpty())
    }
}

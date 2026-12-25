package jp.espresso3389.methings.device

import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class AdbRecoveryTest {
    @Test fun distinguishesDiscoveryFailuresFromAuthenticationAndCancellation() {
        assertTrue(isAdbDiscoveryFailure(InterruptedException("Timed out while trying to find a valid host address and port")))
        assertTrue(isAdbDiscoveryFailure(java.io.IOException("Could not find any valid host address or port")))
        assertFalse(isAdbDiscoveryFailure(InterruptedException()))
        assertFalse(isAdbDiscoveryFailure(java.io.IOException("Pairing required")))
        assertFalse(isAdbDiscoveryFailure(null))
    }

    @Test fun pairingFailuresExplainHowToRetry() {
        assertEquals("6-digit pairing code required", pairingRetryHint(IllegalArgumentException("6-digit pairing code required")))
        assertTrue(pairingRetryHint(java.net.ConnectException("ECONNREFUSED")).contains("Open it again"))
        assertTrue(pairingRetryHint(java.io.IOException("Could not exchange peer info.")).contains("enter it again"))
        assertTrue(pairingRetryHint(null).contains("enter it again"))
        assertTrue(pairingRetryHint(java.net.NoRouteToHostException("Host unreachable")).contains("Open it again"))
    }

    @Test fun pairingHintPointsToANewerDialog() {
        assertTrue(pairingRetryHint(java.net.ConnectException("ECONNREFUSED"), newDialog = true).contains("new pairing dialog is open"))
        assertTrue(pairingRetryHint(java.io.IOException("Could not exchange peer info."), newDialog = true).contains("new pairing dialog is open"))
        assertEquals("6-digit pairing code required", pairingRetryHint(IllegalArgumentException("6-digit pairing code required"), newDialog = true))
    }

    @Test fun onlyUnreachableAddressesAreTriedElsewhere() {
        assertTrue(isAdbHostUnreachable(java.net.ConnectException("ECONNREFUSED")))
        assertTrue(isAdbHostUnreachable(java.net.NoRouteToHostException("Address not available")))
        assertTrue(isAdbHostUnreachable(java.net.SocketTimeoutException()))
        assertFalse(isAdbHostUnreachable(java.io.IOException("Could not exchange peer info.")))
        assertFalse(isAdbHostUnreachable(null))
    }

    @Test fun retriesUntilConnected() = runTest {
        var count = 0
        assertTrue(awaitAdbRecovery({ true }) { ++count == 3 })
        assertEquals(3, count)
    }

    @Test fun stopsOnLostPrerequisitesOrTimeout() = runTest {
        assertFalse(awaitAdbRecovery({ false }) { error("unexpected connection") })
        var count = 0
        assertFalse(awaitAdbRecovery({ true }) { count++; false })
        assertTrue(count in 1..72)
    }

    @Test fun manualReturnCancelsRecovery() = runTest {
        var returned = false
        val job = launch {
            returned = awaitAdbRecovery({ true }) { delay(5000); true }
        }
        delay(3000)
        job.cancel()
        job.join()
        assertFalse(returned)
    }

    @Test fun onlyCompletedCurrentInstallCanReportFailure() {
        val log = "ATTEMPT=123\nFailure [INSTALL_FAILED_USER_RESTRICTED: denied]\n"
        assertNull(parseInstallFailure(log, 123))
        assertNull(parseInstallFailure(log + "EXIT=1", 12))
        assertNull(parseInstallFailure(log + "EXIT=0", 123))
        assertEquals("INSTALL_FAILED_USER_RESTRICTED", parseInstallFailure(log + "EXIT=1\nam start", 123))
        assertEquals("INSTALL_FAILED_VERSION_DOWNGRADE", parseInstallFailure(
            "ATTEMPT=1\nFailure [INSTALL_FAILED_VERSION_DOWNGRADE]\nEXIT=1", 1))
    }
}

package jp.espresso3389.methings.device

import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException

internal class WirelessDebuggingUnavailable(message: String) : IllegalStateException(message)

// libadb-android 3.1.1 reports mDNS timeouts as InterruptedException.
internal fun isAdbDiscoveryFailure(error: Throwable?): Boolean = when (error) {
    is WirelessDebuggingUnavailable, is ConnectException, is SocketTimeoutException -> true
    is InterruptedException -> error.message == "Timed out while trying to find a valid host address and port"
    is IOException -> error.message == "Could not find any valid host address or port"
    else -> false
}

/** What to tell the user next to the code field when pairing failed. Android keeps its dialog open after a wrong code. */
internal fun pairingRetryHint(error: Throwable?): String = when (error) {
    is IllegalArgumentException -> error.message ?: "Enter the 6-digit code shown on screen."
    is ConnectException, is SocketTimeoutException ->
        "The pairing dialog is closed. Open it again and enter the new code."
    else -> "Pairing failed. Check the code shown on screen and enter it again."
}

internal suspend fun awaitAdbRecovery(
    canRetry: () -> Boolean,
    connect: suspend () -> Boolean,
): Boolean = withTimeoutOrNull(180_000L) {
    do {
        delay(2_500L)
        if (!canRetry()) return@withTimeoutOrNull false
    } while (!connect())
    true
} ?: false

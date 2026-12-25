package jp.espresso3389.methings.service

import java.io.IOException

/**
 * Runs [handle] for one accepted connection. A client may hang up or stall at any time, so an I/O
 * failure ends only that connection. Left uncaught on a pool thread, it would crash the whole app.
 */
internal inline fun guardClientIo(onError: (IOException) -> Unit, handle: () -> Unit) {
    try {
        handle()
    } catch (e: IOException) {
        onError(e)
    }
}

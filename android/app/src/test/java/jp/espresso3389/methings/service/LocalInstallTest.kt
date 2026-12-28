package jp.espresso3389.methings.service

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalInstallTest {
    @Test
    fun onlyTheLinuxOfThisPhoneMayInstall() {
        assertTrue(mayInstallFrom(isLocal = true, fromVm = false, proxiedRemote = false, peerId = ""))
        assertTrue(mayInstallFrom(isLocal = false, fromVm = true, proxiedRemote = false, peerId = ""))
        assertFalse(mayInstallFrom(isLocal = false, fromVm = false, proxiedRemote = false, peerId = ""))
        assertFalse(mayInstallFrom(isLocal = false, fromVm = true, proxiedRemote = true, peerId = ""))
        assertFalse(mayInstallFrom(isLocal = true, fromVm = false, proxiedRemote = false, peerId = "d_1"))
    }

    /** Without the permission, Android ends the app when the user is asked to agree to a move. */
    @Test
    fun hidingOverlaysIsDeclared() {
        val uses = File("src/main/java").walkTopDown().any { it.extension == "kt" && "setHideOverlayWindows(true)" in it.readText() }
        val declared = "android.permission.HIDE_OVERLAY_WINDOWS" in File("src/main/AndroidManifest.xml").readText()
        assertTrue(!uses || declared)
    }
}

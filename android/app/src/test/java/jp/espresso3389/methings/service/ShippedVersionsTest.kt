package jp.espresso3389.methings.service

import java.io.File
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Existing installs replace the `me` command and the agent guide only when their version changes.
 * If a test here fails, raise the version in TermuxBootstrapManager and put the new pair below.
 */
class ShippedVersionsTest {
    private fun hash(text: String) = MessageDigest.getInstance("SHA-256")
        .digest(text.replace("\r\n", "\n").toByteArray()).joinToString("") { "%02x".format(it) }.take(12)

    @Test
    fun aChangedCommandHasANewVersion() {
        val cli = File("src/main/assets/me_cli.py").readText()
        assertEquals("5 e5a62904b74a", "${TermuxBootstrapManager.CURRENT_ME_CLI_VERSION} ${hash(cli)}")
    }

    @Test
    fun aChangedGuideHasANewVersion() {
        val guide = TermuxBootstrapManager.WORKSPACE_GUIDE_CONTENT
        assertTrue(guide.startsWith("<!-- methings-guide:${TermuxBootstrapManager.WORKSPACE_GUIDE_VERSION} -->"))
        assertEquals("v2-robot-31 27056ad514e1", "${TermuxBootstrapManager.WORKSPACE_GUIDE_VERSION} ${hash(guide)}")
    }
}

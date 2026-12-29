package jp.espresso3389.methings.move

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InheritTest {
    @Test
    fun runsOncePerMove() {
        assertFalse(Inherit.due(1, 0)) // Never moved.
        assertTrue(Inherit.due(2, 0))
        assertFalse(Inherit.due(2, 2))
        assertTrue(Inherit.due(4, 2))
    }

    /** Runs the script in a real shell, with commands that only write down how they were called. */
    private fun run(script: String, services: String, listeners: String, overlay: String): String {
        val fake = """
            pm() { echo "pm ${'$'}*"; }
            appops() { echo "appops ${'$'}*"; }
            cmd() { case "${'$'}1 ${'$'}2" in "appops get") echo "${'$'}4: $overlay; time=+1h ago" ;; *) echo "cmd ${'$'}*" ;; esac; }
            settings() { case "${'$'}1 ${'$'}3" in "get enabled_accessibility_services") echo "$services" ;; get*) echo "$listeners" ;; *) echo "settings ${'$'}*" ;; esac; }
        """.trimIndent()
        val p = ProcessBuilder("sh", "-c", fake + "\n" + script).redirectErrorStream(true).start()
        return p.inputStream.bufferedReader().readText().also { assertEquals(it, 0, p.waitFor()) }
    }

    private val a11y = "jp.espresso3389.methings.accessibility.AgentAccessibilityService"

    @Test
    fun takesOverWhatTheOtherAppHas() {
        val out = run(Inherit.script("new", "old", listOf("android.permission.CAMERA")), "x/y:old/$a11y", "old/l", "allow")
        assertTrue(out, "pm grant new android.permission.CAMERA" in out)
        assertTrue(out, "cmd appops set new SYSTEM_ALERT_WINDOW allow" in out)
        assertTrue(out, "settings put secure enabled_accessibility_services x/y:old/$a11y:new/$a11y" in out)
        assertTrue(out, "cmd notification allow_listener new/" in out)
        assertTrue(out, "cmd deviceidle whitelist +new\nINHERITED" in out)
    }

    @Test
    fun grantsNothingTheOtherAppDoesNotHave() {
        val out = run(Inherit.script("new", "old", emptyList()), "x/y", "z/l", "default")
        for (no in listOf("pm grant", "appops set new SYSTEM", "settings put", "allow_listener")) assertFalse(out, no in out)
        assertTrue(out, "INHERITED" in out)
    }
}

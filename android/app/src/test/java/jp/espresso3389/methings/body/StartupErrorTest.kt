package jp.espresso3389.methings.body

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StartupErrorTest {
    private fun frame(cls: String, line: Int) = StackTraceElement(cls, "run", "File.kt", line)
    private fun Throwable.at(vararg frames: StackTraceElement) = apply { stackTrace = arrayOf(*frames) }

    @Test
    fun theCauseAndOurOwnCodeAreNamed() {
        val cause = NullPointerException("no meta-data").at(
            frame("android.os.Bundle", 1), frame("android.os.Parcel", 2), frame("android.os.Binder", 3),
            frame("jp.espresso3389.methings.MethingsApp", 77),
        )
        val text = StartupError.describe(RuntimeException("Unable to create application", cause).at(frame("android.app.ActivityThread", 9)))
        assertTrue(text.startsWith("java.lang.RuntimeException: Unable to create application"))
        assertTrue("Caused by: java.lang.NullPointerException: no meta-data" in text)
        assertTrue("jp.espresso3389.methings.MethingsApp.run(File.kt:77)" in text)
        assertFalse("android.os.Binder" in text)
    }

    @Test
    fun quotedDataIsCutShort() {
        val text = StartupError.describe(IllegalStateException("x".repeat(5000) + "\nsecond line").at())
        assertTrue(text.length < 300)
        assertFalse("second line" in text)
    }

    @Test
    fun causesThatPointAtEachOtherEnd() {
        val a = RuntimeException("a").at()
        val b = RuntimeException("b", a).at()
        a.initCause(b)
        assertEquals(4, StartupError.describe(a).lines().size)
    }
}

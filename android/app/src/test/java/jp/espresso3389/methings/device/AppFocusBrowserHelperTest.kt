package jp.espresso3389.methings.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppFocusBrowserHelperTest {

    @Test
    fun customTabRoutingHandlesHttpAndDeepLinks() {
        assertTrue(AppFocusBrowserHelper.isHttpUrl("https://github.com/login/device"))
        assertTrue(AppFocusBrowserHelper.isHttpUrl("HTTP://example.com/path"))
        assertFalse(AppFocusBrowserHelper.isHttpUrl("intent://foo"))
        assertFalse(AppFocusBrowserHelper.isHttpUrl("mailto:test@example.com"))
        assertFalse(AppFocusBrowserHelper.isHttpUrl("tel:123456"))

        assertTrue(AppFocusBrowserHelper.shouldUseCustomTab("https://github.com/login/device", true))
        assertFalse(AppFocusBrowserHelper.shouldUseCustomTab("https://github.com/login/device", false))
        assertFalse(AppFocusBrowserHelper.shouldUseCustomTab("mailto:test@example.com", true))
    }

    @Test
    fun resultJsonSerializationIncludesExpectedFields() {
        val openJson = OpenUrlResult(
            opened = "https://github.com/login/device",
            mode = "custom_tab",
            inTask = true,
            provider = "com.android.chrome",
        ).toJson()
        assertEquals("https://github.com/login/device", openJson.getString("opened"))
        assertEquals("custom_tab", openJson.getString("mode"))
        assertTrue(openJson.getBoolean("in_task"))
        assertEquals("com.android.chrome", openJson.getString("provider"))

        val focusJson = BringToFrontResult(
            ok = true,
            method = "activity_intent",
            balExempt = true,
        ).toJson()
        assertTrue(focusJson.getBoolean("ok"))
        assertEquals("activity_intent", focusJson.getString("method"))
        assertTrue(focusJson.getBoolean("bal_exempt"))
    }
}

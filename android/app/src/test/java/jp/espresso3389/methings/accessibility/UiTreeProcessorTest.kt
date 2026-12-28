package jp.espresso3389.methings.accessibility

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UiTreeProcessorTest {

    private fun sampleNodes(): List<RawUiNode> = listOf(
        RawUiNode(
            className = "android.widget.LinearLayout",
            text = null,
            contentDesc = null,
            hintText = null,
            viewId = null,
            bounds = UiBounds(0, 0, 1080, 200),
            clickable = true,
            editable = false,
            scrollable = false,
            checked = null,
            childCount = 1,
        ),
        RawUiNode(
            className = "android.widget.TextView",
            text = "Confirm",
            contentDesc = null,
            hintText = null,
            viewId = "com.example:id/btn_confirm",
            bounds = UiBounds(20, 20, 400, 180),
            clickable = false,
            editable = false,
            scrollable = false,
            checked = null,
            clickableParentBounds = UiBounds(0, 0, 1080, 200),
            childCount = 0,
        ),
        RawUiNode(
            className = "android.widget.EditText",
            text = "super-secret-123",
            contentDesc = "Password",
            hintText = "Enter password",
            viewId = "com.example:id/input_pw",
            bounds = UiBounds(20, 220, 1000, 340),
            clickable = true,
            editable = true,
            scrollable = false,
            checked = null,
            isPassword = true,
            childCount = 0,
        ),
        RawUiNode(
            className = "android.widget.EditText",
            text = null,
            contentDesc = null,
            hintText = "Search items",
            viewId = "com.example:id/search_box",
            bounds = UiBounds(20, 360, 1000, 480),
            clickable = true,
            editable = true,
            scrollable = false,
            checked = null,
            childCount = 0,
        ),
    )

    @Test
    fun redactsPasswordAndCollapsesWrapperContainer() {
        val tree = UiTreeProcessor.process(
            packageName = "com.example.app",
            rawNodes = sampleNodes(),
            options = UiTreeQueryOptions(collapseContainers = true, redactPasswords = true),
        )
        // Wrapper LinearLayout should be collapsed because TextView "Confirm" sits inside its bounds
        assertEquals(3, tree.elements.size)
        val pw = tree.elements.first { it.isPassword }
        assertEquals(UiTreeProcessor.REDACTED_PASSWORD, pw.text)
        val formatted = tree.format(UiTreeQueryOptions(compact = true))
        assertFalse(formatted.contains("super-secret-123"))
        assertTrue(formatted.contains("[REDACTED]"))
    }

    @Test
    fun queryAndActionableOnlyFilterCorrectly() {
        val byQuery = UiTreeProcessor.process(
            packageName = "com.example.app",
            rawNodes = sampleNodes(),
            options = UiTreeQueryOptions(query = "search"),
        )
        assertEquals(1, byQuery.elements.size)
        assertEquals("Search items", byQuery.elements.first().hintText)

        val actionable = UiTreeProcessor.process(
            packageName = "com.example.app",
            rawNodes = sampleNodes(),
            options = UiTreeQueryOptions(actionableOnly = true, collapseContainers = true),
        )
        assertEquals(2, actionable.elements.size)
        assertTrue(actionable.elements.all { it.editable || it.clickable || it.scrollable })
    }

    @Test
    fun findTargetUsesClickableParentWhenAllowed() {
        val tree = UiTreeProcessor.process(
            packageName = "com.example.app",
            rawNodes = sampleNodes(),
            options = UiTreeQueryOptions(collapseContainers = true),
        )
        val match = UiTreeProcessor.findTarget(tree.elements, "Confirm")
        assertNotNull(match)
        assertEquals(UiBounds(0, 0, 1080, 200), match!!.tapBounds(allowClickableParent = true))
        assertEquals(UiBounds(20, 20, 400, 180), match.tapBounds(allowClickableParent = false))
    }

    @Test
    fun textOnlyFormatIsMinimal() {
        val opts = UiTreeQueryOptions(textOnly = true, compact = true)
        val tree = UiTreeProcessor.process("com.example.app", sampleNodes(), opts)
        val out = tree.format(opts)
        assertTrue(out.contains("texts (3):"))
        assertTrue(out.contains("\"Confirm\""))
        assertFalse(out.contains("bounds="))
    }
}

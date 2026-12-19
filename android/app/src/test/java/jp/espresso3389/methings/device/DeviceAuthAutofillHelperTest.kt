package jp.espresso3389.methings.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceAuthAutofillHelperTest {

    @Test
    fun parseCliOutputExtractsCloudflareMultilineCode() {
        val esc = "\u001B"
        val raw = """
            ${esc}[36mcf · v1.2.0${esc}[0m
            Attempting to login via OAuth Device Authorization Grant...
            To authorize cf, please visit:

              https://dash.cloudflare.com/oauth2/device/verify

            and enter the code:

              sqKwnXic

            You have 5 minutes to approve this request.
        """.trimIndent()

        val parsed = DeviceAuthAutofillHelper.parseCliOutput(raw)
        assertEquals("https://dash.cloudflare.com/oauth2/device/verify", parsed.url)
        assertEquals("sqKwnXic", parsed.code)
    }

    @Test
    fun parseCliOutputIgnoresProseAfterCodePhrase() {
        val raw = """
            Enter the verification code shown below at https://auth.example.com/device:

              ZX92-KL48
        """.trimIndent()

        val parsed = DeviceAuthAutofillHelper.parseCliOutput(raw)
        assertEquals("https://auth.example.com/device", parsed.url)
        assertEquals("ZX92-KL48", parsed.code)
    }

    @Test
    fun parseCliOutputExtractsGitHubHyphenatedCode() {
        val raw = """
            ! First copy your one-time code: A1B2-C3D4
            Open this URL to continue in your web browser: https://github.com/login/device
        """.trimIndent()

        val parsed = DeviceAuthAutofillHelper.parseCliOutput(raw)
        assertEquals("https://github.com/login/device", parsed.url)
        assertEquals("A1B2-C3D4", parsed.code)
    }

    @Test
    fun parseCliOutputExtractsUserCodeFromQueryString() {
        val raw = "Visit https://example.com/oauth/device?user_code=WXYZ-1234 to authorize."
        val parsed = DeviceAuthAutofillHelper.parseCliOutput(raw)
        assertEquals("https://example.com/oauth/device?user_code=WXYZ-1234", parsed.url)
        assertEquals("WXYZ-1234", parsed.code)
    }

    @Test
    fun parseCliOutputPrefersVerificationUrlOverDocsUrlAndIgnoresDates() {
        val raw = """
            Docs: https://docs.example.com/cli (2026-12-19)
            Please visit https://auth.example.com/device/activate and paste code: K9M2-P4Q7
        """.trimIndent()

        val parsed = DeviceAuthAutofillHelper.parseCliOutput(raw)
        assertEquals("https://auth.example.com/device/activate", parsed.url)
        assertEquals("K9M2-P4Q7", parsed.code)
    }

    @Test
    fun parseCliOutputReturnsNullsForUnrelatedOutput() {
        val parsed = DeviceAuthAutofillHelper.parseCliOutput("Build succeeded on 2026-12-19 in 3s.")
        assertNull(parsed.url)
        assertNull(parsed.code)
    }

    @Test
    fun isBrowserPackageDistinguishesBrowsersFromSystemAndSelf() {
        assertTrue(DeviceAuthAutofillHelper.isBrowserPackage("com.android.chrome"))
        assertTrue(DeviceAuthAutofillHelper.isBrowserPackage("com.sec.android.app.sbrowser"))
        assertTrue(DeviceAuthAutofillHelper.isBrowserPackage("org.mozilla.firefox"))
        assertTrue(DeviceAuthAutofillHelper.isBrowserPackage("com.brave.browser"))
        assertFalse(DeviceAuthAutofillHelper.isBrowserPackage("jp.espresso3389.methings.v2"))
        assertFalse(DeviceAuthAutofillHelper.isBrowserPackage("com.android.systemui"))
        assertFalse(DeviceAuthAutofillHelper.isBrowserPackage("com.onepassword.android"))
        assertFalse(DeviceAuthAutofillHelper.isBrowserPackage(null))
    }

    @Test
    fun selectTargetMatchesSingleBoxAndIgnoresChromeUrlBar() {
        val nodes = listOf(
            AuthUiNode(
                index = 0,
                className = "android.widget.EditText",
                text = "dash.cloudflare.com/oauth2/device/verify",
                viewId = "com.android.chrome:id/url_bar",
                left = 40, top = 80, right = 900, bottom = 180,
                editable = true,
            ),
            AuthUiNode(
                index = 1,
                className = "android.widget.TextView",
                text = "Enter the verification code shown in your terminal",
                left = 60, top = 400, right = 980, bottom = 480,
            ),
            AuthUiNode(
                index = 2,
                className = "android.widget.EditText",
                hintText = "Verification code",
                left = 60, top = 520, right = 980, bottom = 640,
                editable = true,
            ),
        )

        val sel = DeviceAuthAutofillHelper.selectCodeInputTarget("com.android.chrome", nodes, "sqKwnXic")
        assertEquals(AuthSelectionOutcome.TARGET_FOUND, sel.outcome)
        assertEquals(2, sel.targetIndex)
    }

    @Test
    fun selectTargetMatchesGitHubEightBoxSegmentedInput() {
        val nodes = buildList {
            add(
                AuthUiNode(
                    index = 0,
                    className = "android.widget.EditText",
                    text = "github.com/login/device",
                    viewId = "com.android.chrome:id/url_bar",
                    left = 40, top = 80, right = 900, bottom = 180,
                    editable = true,
                )
            )
            for (i in 0 until 8) {
                add(
                    AuthUiNode(
                        index = i + 1,
                        className = "android.widget.EditText",
                        viewId = "user-code-$i",
                        left = 60 + i * 110,
                        top = 600,
                        right = 150 + i * 110,
                        bottom = 720,
                        editable = true,
                    )
                )
            }
        }

        val sel = DeviceAuthAutofillHelper.selectCodeInputTarget("com.android.chrome", nodes, "A1B2-C3D4")
        assertEquals(AuthSelectionOutcome.TARGET_FOUND, sel.outcome)
        assertEquals(1, sel.targetIndex)
        assertEquals(8, sel.segmentedBoxIndices.size)
    }

    @Test
    fun selectTargetDetectsAlreadyFilledSingleAndSegmentedInputs() {
        val singleNodes = listOf(
            AuthUiNode(
                index = 0,
                className = "android.widget.EditText",
                text = "sqKwnXic",
                hintText = "Device code",
                left = 60, top = 520, right = 980, bottom = 640,
                editable = true,
            ),
        )
        val singleSel = DeviceAuthAutofillHelper.selectCodeInputTarget("com.android.chrome", singleNodes, "sqKwnXic")
        assertEquals(AuthSelectionOutcome.ALREADY_FILLED, singleSel.outcome)

        val chars = "A1B2C3D4"
        val segNodes = chars.mapIndexed { i, ch ->
            AuthUiNode(
                index = i,
                className = "android.widget.EditText",
                text = ch.toString(),
                left = 60 + i * 110, top = 600, right = 150 + i * 110, bottom = 720,
                editable = true,
            )
        }
        val segSel = DeviceAuthAutofillHelper.selectCodeInputTarget("com.android.chrome", segNodes, "A1B2-C3D4")
        assertEquals(AuthSelectionOutcome.ALREADY_FILLED, segSel.outcome)
    }

    @Test
    fun selectTargetDefersWhileOnLoginCredentialScreen() {
        val loginNodes = listOf(
            AuthUiNode(
                index = 0,
                className = "android.widget.EditText",
                hintText = "Email",
                left = 60, top = 400, right = 980, bottom = 500,
                editable = true,
            ),
            AuthUiNode(
                index = 1,
                className = "android.widget.EditText",
                hintText = "Password",
                left = 60, top = 540, right = 980, bottom = 640,
                editable = true,
                password = true,
            ),
        )

        val sel = DeviceAuthAutofillHelper.selectCodeInputTarget("com.android.chrome", loginNodes, "sqKwnXic")
        assertEquals(AuthSelectionOutcome.WAITING_FOR_LOGIN, sel.outcome)
        assertNull(sel.targetIndex)
    }

    @Test
    fun selectTargetRejectsNonBrowserAndSearchOnlyPages() {
        val codeNode = listOf(
            AuthUiNode(
                index = 0,
                className = "android.widget.EditText",
                hintText = "Verification code",
                left = 60, top = 520, right = 980, bottom = 640,
                editable = true,
            ),
        )
        val nonBrowser = DeviceAuthAutofillHelper.selectCodeInputTarget("jp.espresso3389.methings.v2", codeNode, "sqKwnXic")
        assertEquals(AuthSelectionOutcome.NOT_BROWSER, nonBrowser.outcome)

        val searchOnly = listOf(
            AuthUiNode(
                index = 0,
                className = "android.widget.EditText",
                hintText = "Search documentation",
                left = 60, top = 300, right = 980, bottom = 400,
                editable = true,
            ),
        )
        val searchSel = DeviceAuthAutofillHelper.selectCodeInputTarget("com.android.chrome", searchOnly, "sqKwnXic")
        assertEquals(AuthSelectionOutcome.NO_TARGET, searchSel.outcome)
    }

    @Test
    fun selectTargetHandlesSingleGenericInputOnCleanVerifyPage() {
        val nodes = listOf(
            AuthUiNode(
                index = 0,
                className = "android.widget.TextView",
                text = "Confirm your device",
                left = 60, top = 320, right = 980, bottom = 400,
            ),
            AuthUiNode(
                index = 1,
                className = "android.widget.EditText",
                left = 60, top = 460, right = 980, bottom = 580,
                editable = true,
            ),
        )

        val sel = DeviceAuthAutofillHelper.selectCodeInputTarget("com.android.chrome", nodes, "sqKwnXic")
        assertEquals(AuthSelectionOutcome.TARGET_FOUND, sel.outcome)
        assertEquals(1, sel.targetIndex)
    }

    @Test
    fun startResultJsonIncludesExpectedFields() {
        val json = DeviceAuthStartResult(
            ok = true,
            sessionId = "abc123def456",
            opened = "https://dash.cloudflare.com/oauth2/device/verify",
            mode = "custom_tab",
            inTask = true,
            provider = "com.android.chrome",
            codeCopied = true,
            autofillStarted = true,
            autofillAvailable = true,
            state = "waiting_browser",
            message = "started",
        ).toJson()

        assertTrue(json.getBoolean("ok"))
        assertEquals("abc123def456", json.getString("session_id"))
        assertEquals("custom_tab", json.getString("mode"))
        assertTrue(json.getBoolean("code_copied"))
        assertTrue(json.getBoolean("autofill_started"))
        assertEquals("waiting_browser", json.getString("state"))
    }
}

package jp.espresso3389.methings.script

import jp.espresso3389.methings.agent.ToolResult
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScriptEngineTest {

    @Test
    fun scriptCanLoopCallToolsAndCallbackAiWithLastImage() = runTest {
        val engine = ScriptEngine()
        var step = 0
        var sawImageInCallback = false

        val code = """
            let found = false;
            for (let i = 0; i < 5; i++) {
              const photo = tool("camera_capture", { lens: "back" });
              const hit = (photo.ocr_texts || []).find(t => t.text.includes("2169"));
              if (hit) {
                log("FOUND at " + hit.zone);
                const verdict = ask_ai("Verify box 2169", true);
                log("AI: " + verdict);
                found = true;
                break;
              }
              tool("serial_write", { data: "TR 0.4" });
            }
            return { found: found };
        """.trimIndent()

        val res = engine.execute(
            code = code,
            onToolCall = { tc ->
                if (tc.name == "camera_capture") {
                    step++
                    if (step == 3) {
                        ToolResult(
                            tc.id,
                            tc.name,
                            """{"ocr_texts":[{"text":"2169","cx":0.51,"zone":"center","w":0.22}]}""",
                            imageBase64Jpeg = "FAKE_JPEG_B64",
                        )
                    } else {
                        ToolResult(tc.id, tc.name, """{"ocr_texts":[]}""", imageBase64Jpeg = "EMPTY_B64")
                    }
                } else {
                    ToolResult(tc.id, tc.name, """{"bytes_written":6}""")
                }
            },
            onAskAi = { prompt, img ->
                assertEquals("Verify box 2169", prompt)
                sawImageInCallback = (img == "FAKE_JPEG_B64")
                "CONFIRMED_2169"
            },
        )

        assertTrue("Script failed: ${res.error}", res.ok)
        assertTrue(
            "sawImage=$sawImageInCallback tools=${res.toolCallsCount} ai=${res.aiCallbacksCount} ret=${res.returnValue} logs=${res.logs}",
            sawImageInCallback
        )
        assertEquals(5, res.toolCallsCount) // 3 captures + 2 serial_writes
        assertEquals(1, res.aiCallbacksCount)
        assertEquals("FAKE_JPEG_B64", res.lastImageBase64Jpeg)
        assertTrue(res.returnValue.contains("\"found\":true"))
        assertTrue(res.logs.any { it.contains("FOUND at center") })
        assertTrue(res.logs.any { it.contains("AI: CONFIRMED_2169") })
    }

    @Test
    fun asyncAwaitSyntaxIsNormalizedAutomatically() = runTest {
        val engine = ScriptEngine()
        val res = engine.execute(
            code = """
                async function main() {
                  const info = await tool("device_info", {});
                  return info.ok;
                }
                return await main();
            """.trimIndent(),
            onToolCall = { tc -> ToolResult(tc.id, tc.name, """{"ok":true}""") },
            onAskAi = { _, _ -> "" },
        )
        assertTrue("Script failed: ${res.error}", res.ok)
        assertEquals("true", res.returnValue)
    }

    @Test
    fun infiniteLoopTimesOutCleanly() = runTest {
        val engine = ScriptEngine()
        val res = engine.execute(
            code = "while (true) {}",
            timeoutMs = 1_000L,
            onToolCall = { ToolResult(it.id, it.name, "{}") },
            onAskAi = { _, _ -> "" },
        )

        assertFalse(res.ok)
        assertTrue(res.error?.contains("timed out") == true)
    }
}

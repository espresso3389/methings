package jp.espresso3389.methings.script

import jp.espresso3389.methings.agent.AgentSettings
import jp.espresso3389.methings.agent.LlmProvider
import jp.espresso3389.methings.agent.ToolResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class ScriptEngineTest {

    private fun isQuickJsNativeAvailable(): Boolean = try {
        Class.forName("com.dokar.quickjs.QuickJs")
        System.loadLibrary("quickjs")
        true
    } catch (_: Throwable) {
        false
    }

    @Test
    fun resolvedFastModelPicksGeminiFlashAutomatically() {
        val geminiPro = AgentSettings(
            provider = LlmProvider.OPENAI_COMPAT,
            baseUrl = "https://generativelanguage.googleapis.com/v1beta/openai",
            model = "gemini-3.1-pro-preview",
            fastModel = "",
        )
        assertEquals("gemini-flash-latest", geminiPro.resolvedFastModel())

        val explicitOverride = geminiPro.copy(fastModel = "gemini-3.5-flash-lite")
        assertEquals("gemini-3.5-flash-lite", explicitOverride.resolvedFastModel())

        val anthropic = AgentSettings(
            provider = LlmProvider.ANTHROPIC,
            baseUrl = "https://api.anthropic.com",
            model = "claude-sonnet-4-20250514",
            fastModel = "",
        )
        assertEquals("claude-sonnet-4-20250514", anthropic.resolvedFastModel())
    }

    @Test
    fun scriptCanLoopCallToolsAndAwaitAiWithLastImage() = runBlocking {
        assumeTrue("QuickJS Android native lib not loaded on host JVM", isQuickJsNativeAvailable())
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
                const verdict = await ask_ai("Verify box 2169", true);
                log("AI: " + verdict);
                found = true;
                break;
              }
              tool("serial_write", { data: "TR 0.4" });
            }
            return { found };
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
            onAskAi = { prompt, img, _ ->
                assertEquals("Verify box 2169", prompt)
                sawImageInCallback = (img == "FAKE_JPEG_B64")
                "CONFIRMED_2169"
            },
        )

        assertTrue("Script failed: ${res.error}", res.ok)
        assertTrue(sawImageInCallback)
        assertEquals(5, res.toolCallsCount)
        assertEquals(1, res.aiCallbacksCount)
        assertEquals("FAKE_JPEG_B64", res.lastImageBase64Jpeg)
        assertTrue(res.returnValue.contains("\"found\":true"))
    }

    @Test
    fun pipelinedAskAiSnapshotsImageAndRunsConcurrentlyWithRobotTurns() = runBlocking {
        assumeTrue("QuickJS Android native lib not loaded on host JVM", isQuickJsNativeAvailable())
        val engine = ScriptEngine()
        val seenImages = CopyOnWriteArrayList<String?>()
        var captureIdx = 0

        val code = """
            tool("camera_capture", { lens: "back" });
            const p1 = ask_ai("Check frame 1", true);

            tool("serial_write", { data: "TR 0.35" });
            await sleep(50);
            tool("camera_capture", { lens: "back" });
            const p2 = ask_ai("Check frame 2", true);

            const [a1, a2] = await Promise.all([p1, p2]);
            return { a1, a2 };
        """.trimIndent()

        val res = engine.execute(
            code = code,
            onToolCall = { tc ->
                if (tc.name == "camera_capture") {
                    captureIdx++
                    ToolResult(tc.id, tc.name, """{"idx":$captureIdx}""", imageBase64Jpeg = "FRAME_$captureIdx")
                } else {
                    ToolResult(tc.id, tc.name, """{"ok":true}""")
                }
            },
            onAskAi = { prompt, img, _ ->
                seenImages.add(img)
                delay(120)
                "$prompt=>$img"
            },
        )

        assertTrue("Script failed: ${res.error}", res.ok)
        assertEquals(2, res.aiCallbacksCount)
        assertTrue(res.returnValue.contains("Check frame 1=>FRAME_1"))
        assertTrue(res.returnValue.contains("Check frame 2=>FRAME_2"))
    }
}

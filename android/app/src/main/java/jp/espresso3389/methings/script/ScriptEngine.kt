package jp.espresso3389.methings.script

import jp.espresso3389.methings.agent.ToolCall
import jp.espresso3389.methings.agent.ToolResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.mozilla.javascript.BaseFunction
import org.mozilla.javascript.Context
import org.mozilla.javascript.ContextFactory
import org.mozilla.javascript.Function
import org.mozilla.javascript.NativeJSON
import org.mozilla.javascript.Scriptable
import org.mozilla.javascript.ScriptableObject
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

data class ScriptExecutionResult(
    val ok: Boolean,
    val returnValue: String,
    val logs: List<String>,
    val toolCallsCount: Int,
    val aiCallbacksCount: Int,
    val lastImageBase64Jpeg: String? = null,
    val error: String? = null,
)

/**
 * Embedded pure-JVM JavaScript runtime (Mozilla Rhino) for agent-authored autonomous control programs.
 *
 * Host globals exposed to JS:
 * - tool(name, argsObject)          -> executes any native Android/M5Stack tool and returns parsed JS object
 * - ask_ai(prompt, useLastImage)    -> calls back into the LLM (optionally with the latest captured image)
 * - sleep(ms)                       -> interruptible delay
 * - log(msg, ...)                   -> appends to script output log
 */
class ScriptEngine {

    private class CancellableContextFactory : ContextFactory() {
        override fun hasFeature(cx: Context, featureIndex: Int): Boolean {
            return when (featureIndex) {
                Context.FEATURE_STRICT_MODE -> false
                else -> super.hasFeature(cx, featureIndex)
            }
        }

        override fun observeInstructionCount(cx: Context, instructionCount: Int) {
            val state = cx.getThreadLocal("cancel_state") as? Pair<*, *> ?: return
            val cancelled = state.first as AtomicBoolean
            val deadline = state.second as Long
            if (cancelled.get() || Thread.currentThread().isInterrupted) {
                throw ScriptCancelledException("Script cancelled")
            }
            if (System.currentTimeMillis() > deadline) {
                throw ScriptTimeoutException("Script timed out")
            }
        }
    }

    private class ScriptCancelledException(msg: String) : RuntimeException(msg)
    private class ScriptTimeoutException(msg: String) : RuntimeException(msg)

    private val contextFactory = CancellableContextFactory()

    suspend fun execute(
        code: String,
        timeoutMs: Long = 120_000L,
        onToolCall: suspend (ToolCall) -> ToolResult,
        onAskAi: suspend (prompt: String, imageBase64Jpeg: String?) -> String,
    ): ScriptExecutionResult = withContext(Dispatchers.IO) {
        val parentContext = currentCoroutineContext()
        val cancelled = AtomicBoolean(false)
        val deadline = System.currentTimeMillis() + timeoutMs.coerceIn(1_000L, 300_000L)
        val logs = mutableListOf<String>()
        val lastImage = AtomicReference<String?>(null)
        var toolCount = 0
        var aiCount = 0

        val cx = contextFactory.enterContext()
        try {
            cx.isInterpretedMode = true // Interpreted mode required on Android ART
            cx.languageVersion = Context.VERSION_ES6
            cx.instructionObserverThreshold = 10_000
            cx.putThreadLocal("cancel_state", cancelled to deadline)

            val scope: Scriptable = cx.initStandardObjects()

            // log(...args)
            ScriptableObject.putProperty(scope, "log", object : BaseFunction() {
                override fun call(c: Context, s: Scriptable, thisObj: Scriptable, args: Array<out Any?>): Any {
                    val line = args.joinToString(" ") { arg ->
                        if (arg == null || arg == Context.getUndefinedValue()) "undefined"
                        else Context.toString(arg)
                    }
                    synchronized(logs) {
                        if (logs.size < 200) logs.add(line)
                    }
                    return Context.getUndefinedValue()
                }
            })

            // sleep(ms)
            ScriptableObject.putProperty(scope, "sleep", object : BaseFunction() {
                override fun call(c: Context, s: Scriptable, thisObj: Scriptable, args: Array<out Any?>): Any {
                    val ms = if (args.isNotEmpty()) Context.toNumber(args[0]).toLong().coerceIn(0L, 30_000L) else 0L
                    val end = System.currentTimeMillis() + ms
                    while (System.currentTimeMillis() < end) {
                        if (!parentContext.isActive || cancelled.get()) {
                            cancelled.set(true)
                            throw ScriptCancelledException("Script cancelled during sleep")
                        }
                        if (System.currentTimeMillis() > deadline) {
                            throw ScriptTimeoutException("Script timed out during sleep")
                        }
                        val step = (end - System.currentTimeMillis()).coerceIn(1L, 50L)
                        try {
                            Thread.sleep(step)
                        } catch (_: InterruptedException) {
                            cancelled.set(true)
                            throw ScriptCancelledException("Script interrupted")
                        }
                    }
                    return Context.getUndefinedValue()
                }
            })

            // tool(name, argsObject?)
            ScriptableObject.putProperty(scope, "tool", object : BaseFunction() {
                override fun call(c: Context, s: Scriptable, thisObj: Scriptable, args: Array<out Any?>): Any {
                    if (!parentContext.isActive || cancelled.get()) {
                        cancelled.set(true)
                        throw ScriptCancelledException("Script cancelled")
                    }
                    if (args.isEmpty()) throw IllegalArgumentException("tool(name, args) requires a tool name")
                    val name = Context.toString(args[0]).trim()
                    if (name == "run_script") {
                        throw IllegalArgumentException("Recursive run_script is not allowed")
                    }

                    val argsJson = if (args.size >= 2 && args[1] != null && args[1] != Context.getUndefinedValue()) {
                        val str = Context.toString(NativeJSON.stringify(c, scope, args[1], null, null))
                        runCatching { JSONObject(str) }.getOrDefault(JSONObject())
                    } else {
                        JSONObject()
                    }

                    toolCount++
                    val result = runBlocking {
                        onToolCall(ToolCall(id = "js_${UUID.randomUUID().toString().take(8)}", name = name, arguments = argsJson))
                    }
                    if (result.imageBase64Jpeg != null) {
                        lastImage.set(result.imageBase64Jpeg)
                    }

                    return runCatching {
                        val jsonObj = ScriptableObject.getProperty(scope, "JSON") as Scriptable
                        val parseFn = ScriptableObject.getProperty(jsonObj, "parse") as Function
                        parseFn.call(c, scope, jsonObj, arrayOf(result.text))
                    }.getOrElse {
                        result.text
                    }
                }
            })

            // ask_ai(prompt, includeLastImage?)
            ScriptableObject.putProperty(scope, "ask_ai", object : BaseFunction() {
                override fun call(c: Context, s: Scriptable, thisObj: Scriptable, args: Array<out Any?>): Any {
                    if (!parentContext.isActive || cancelled.get()) {
                        cancelled.set(true)
                        throw ScriptCancelledException("Script cancelled")
                    }
                    if (args.isEmpty()) throw IllegalArgumentException("ask_ai(prompt, includeLastImage) requires a prompt")
                    val prompt = Context.toString(args[0])
                    val includeImage = if (args.size >= 2) Context.toBoolean(args[1]) else false
                    val img = if (includeImage) lastImage.get() else null

                    aiCount++
                    return runBlocking { onAskAi(prompt, img) }
                }
            })

            val normalizedCode = normalizeEs6ForRhino(code)
            val wrapped = "(function() {\n$normalizedCode\n})();"
            val result = cx.evaluateString(scope, wrapped, "agent_script.js", 1, null)
            val resultStr = when {
                result == null || result == Context.getUndefinedValue() -> ""
                result is Scriptable -> runCatching {
                    Context.toString(NativeJSON.stringify(cx, scope, result, null, null))
                }.getOrElse { Context.toString(result) }
                else -> Context.toString(result)
            }

            ScriptExecutionResult(
                ok = true,
                returnValue = resultStr,
                logs = logs.toList(),
                toolCallsCount = toolCount,
                aiCallbacksCount = aiCount,
                lastImageBase64Jpeg = lastImage.get(),
            )
        } catch (e: ScriptCancelledException) {
            ScriptExecutionResult(
                ok = false,
                returnValue = "",
                logs = logs.toList(),
                toolCallsCount = toolCount,
                aiCallbacksCount = aiCount,
                lastImageBase64Jpeg = lastImage.get(),
                error = "Script cancelled",
            )
        } catch (e: ScriptTimeoutException) {
            ScriptExecutionResult(
                ok = false,
                returnValue = "",
                logs = logs.toList(),
                toolCallsCount = toolCount,
                aiCallbacksCount = aiCount,
                lastImageBase64Jpeg = lastImage.get(),
                error = "Script timed out after ${timeoutMs}ms",
            )
        } catch (e: Exception) {
            ScriptExecutionResult(
                ok = false,
                returnValue = "",
                logs = logs.toList(),
                toolCallsCount = toolCount,
                aiCallbacksCount = aiCount,
                lastImageBase64Jpeg = lastImage.get(),
                error = e.message ?: e.javaClass.simpleName,
            )
        } finally {
            Context.exit()
        }
    }

    /**
     * Normalizes common LLM-generated ES6/ES2017 idioms for Rhino's interpreter:
     * 1. `const` -> `let` (Rhino's interpreter treats `const` in loops as function-scoped)
     * 2. Strips `async` / `await` (all host bridges tool/ask_ai/sleep are synchronous)
     * String literals are preserved untouched.
     */
    private fun normalizeEs6ForRhino(src: String): String {
        val sb = StringBuilder(src.length)
        var i = 0
        var quote: Char? = null
        while (i < src.length) {
            val c = src[i]
            if (quote != null) {
                sb.append(c)
                if (c == '\\' && i + 1 < src.length) {
                    sb.append(src[i + 1])
                    i += 2
                    continue
                }
                if (c == quote) quote = null
                i++
                continue
            }
            if (c == '\'' || c == '"' || c == '`') {
                quote = c
                sb.append(c)
                i++
                continue
            }
            val prevOk = i == 0 || (!src[i - 1].isLetterOrDigit() && src[i - 1] != '_' && src[i - 1] != '$')
            if (prevOk) {
                if (src.startsWith("const", i) && i + 5 < src.length && src[i + 5].isWhitespace()) {
                    sb.append("let")
                    i += 5
                    continue
                }
                if (src.startsWith("async", i) && i + 5 < src.length && src[i + 5].isWhitespace()) {
                    i += 6
                    continue
                }
                if (src.startsWith("await", i) && i + 5 < src.length && src[i + 5].isWhitespace()) {
                    i += 6
                    continue
                }
            }
            sb.append(c)
            i++
        }
        return sb.toString()
    }
}

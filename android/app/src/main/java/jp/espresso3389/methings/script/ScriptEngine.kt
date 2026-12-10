package jp.espresso3389.methings.script

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.QuickJsException
import com.dokar.quickjs.binding.asyncFunction
import com.dokar.quickjs.binding.define
import com.dokar.quickjs.binding.function
import jp.espresso3389.methings.agent.ToolCall
import jp.espresso3389.methings.agent.ToolResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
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
 * Embedded QuickJS (ES2023+) runtime with native `async`/`await` & Promise concurrency
 * for agent-authored autonomous control scripts (`run_script`).
 *
 * Scripts execute inside an async IIFE so top-level `await` and `return value;` work naturally.
 *
 * Host globals exposed to JS:
 * - `tool(name, argsObject?)`          -> executes any native Android/M5Stack tool and returns parsed JS object (works with or without `await`)
 * - `ask_ai(prompt, includeLastImage?)`-> async (returns Promise<string>); snapshots lastImage immediately and runs on Dispatchers.IO so robot turns/moves can run in parallel!
 * - `ask_ai_async(prompt, include?)`   -> alias of `ask_ai`
 * - `wait_ai(promise)`                 -> alias of `await promise`
 * - `sleep(ms)` / `delay(ms)`          -> async coroutine delay (use `await sleep(ms)`)
 * - `log(...)` / `console.log(...)`    -> appends to script output log
 */
class ScriptEngine {
    private val _liveLogs = MutableStateFlow<List<String>>(emptyList())
    val liveLogs: StateFlow<List<String>> = _liveLogs.asStateFlow()
    private val activeJobRef = AtomicReference<Job?>(null)

    fun cancelActiveScript() {
        activeJobRef.getAndSet(null)?.cancel(CancellationException("Stopped by user"))
    }

    suspend fun execute(
        code: String,
        timeoutMs: Long = 120_000L,
        cacheDir: File? = null,
        libDir: File? = null,
        onToolCall: suspend (ToolCall) -> ToolResult,
        onAskAi: suspend (prompt: String, imageBase64Jpeg: String?, includeReferenceImage: Boolean) -> String,
    ): ScriptExecutionResult {
        val clampedTimeout = timeoutMs.coerceIn(1_000L, 300_000L)
        val logs = mutableListOf<String>()
        _liveLogs.value = emptyList()
        val lastImage = AtomicReference<String?>(null)
        val scriptReturnRef = AtomicReference<String?>(null)
        val scriptErrorRef = AtomicReference<String?>(null)
        val toolCount = AtomicInteger(0)
        val aiCount = AtomicInteger(0)

        val executor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "QuickJsScript").apply { isDaemon = true }
        }
        val jsDispatcher = executor.asCoroutineDispatcher()
        var quickJs: QuickJs? = null

        return try {
            withContext(jsDispatcher) {
                activeJobRef.set(coroutineContext[Job])
                val js = QuickJs.create(jsDispatcher)
                quickJs = js
                js.memoryLimit = 32 * 1024 * 1024L
                js.maxStackSize = 512 * 1024L

                fun appendLog(prefix: String, args: Array<out Any?>) {
                    val line = prefix + args.joinToString(" ") { stringifyValue(it) }
                    synchronized(logs) {
                        if (logs.size < 200) logs.add(line)
                    }
                    _liveLogs.value = (_liveLogs.value + line.take(120)).takeLast(4)
                }

                // console.log / warn / error / info
                js.define("console") {
                    function("log") { args -> appendLog("", args) }
                    function("info") { args -> appendLog("", args) }
                    function("warn") { args -> appendLog("[WARN] ", args) }
                    function("error") { args -> appendLog("[ERROR] ", args) }
                }

                // Native host bridge
                js.define("__host") {
                    function("log") { args -> appendLog("", args) }
                    function("setResult") { args ->
                        val v = args.getOrNull(0)?.toString()
                        scriptReturnRef.set(v)
                    }
                    function("setError") { args ->
                        val v = args.getOrNull(0)?.toString()
                        scriptErrorRef.set(v)
                    }

                    // Synchronous tool bridge: works both with `tool(...)` and `await tool(...)`
                    function("toolJson") { args ->
                        if (!isActive) throw CancellationException("Script cancelled")
                        val name = args.getOrNull(0)?.toString()?.trim().orEmpty()
                        if (name.isEmpty()) throw IllegalArgumentException("tool(name, args) requires a tool name")
                        if (name == "run_script") throw IllegalArgumentException("Recursive run_script is not allowed")

                        val rawArgs = args.getOrNull(1)?.toString().orEmpty()
                        val argsJson = if (rawArgs.isNotBlank()) {
                            runCatching { JSONObject(rawArgs) }.getOrDefault(JSONObject())
                        } else {
                            JSONObject()
                        }

                        toolCount.incrementAndGet()
                        val result = runBlocking(Dispatchers.IO) {
                            onToolCall(
                                ToolCall(
                                    id = "js_${UUID.randomUUID().toString().take(8)}",
                                    name = name,
                                    arguments = argsJson,
                                )
                            )
                        }
                        if (result.imageBase64Jpeg != null) {
                            lastImage.set(result.imageBase64Jpeg)
                        }
                        result.text
                    }

                    // Async AI callback: snapshots lastImage immediately before switching to Dispatchers.IO
                    // so subsequent camera_capture / motor turns run in parallel with vision recognition!
                    // Optional 3rd arg `includeReferenceImage` composes a side-by-side [TARGET REFERENCE] vs [LIVE CAMERA] image.
                    asyncFunction("askAi") { args ->
                        val prompt = args.getOrNull(0)?.toString().orEmpty()
                        if (prompt.isEmpty()) throw IllegalArgumentException("ask_ai(prompt, includeLastImage, includeRefImage) requires a prompt")
                        fun toBool(v: Any?): Boolean = when (v) {
                            is Boolean -> v
                            is Number -> v.toInt() != 0
                            is String -> v.equals("true", ignoreCase = true)
                            else -> false
                        }
                        val includeImage = toBool(args.getOrNull(1))
                        val includeRef = toBool(args.getOrNull(2))
                        val imgSnapshot = if (includeImage) lastImage.get() else null
                        aiCount.incrementAndGet()
                        withContext(Dispatchers.IO) {
                            onAskAi(prompt, imgSnapshot, includeRef)
                        }
                    }

                    // Async non-blocking delay so background ask_ai Promises progress concurrently
                    asyncFunction("sleep") { args ->
                        val ms = when (val v = args.getOrNull(0)) {
                            is Number -> v.toLong()
                            is String -> v.toLongOrNull() ?: 0L
                            else -> 0L
                        }.coerceIn(0L, 30_000L)
                        withContext(Dispatchers.IO) {
                            delay(ms)
                        }
                    }

                    // Fast native Android Bitmap image processing (img.*)
                    function("imgOp") { args ->
                        if (!isActive) throw CancellationException("Script cancelled")
                        val dir = cacheDir ?: throw IllegalStateException("img.* requires Android cacheDir")
                        val op = args.getOrNull(0)?.toString()?.trim().orEmpty()
                        val rawArgs = args.getOrNull(1)?.toString().orEmpty()
                        val ops = QuickJsImageOps(dir) { b64 -> lastImage.set(b64) }
                        ops.dispatch(op, rawArgs)
                    }

                    // Load reusable CommonJS module from filesDir/js_lib/<name>.js
                    function("readLib") { args ->
                        val dir = libDir ?: throw IllegalStateException("js_lib directory unavailable")
                        val rawName = args.getOrNull(0)?.toString()?.trim().orEmpty()
                            .removeSuffix(".js")
                        if (!rawName.matches(Regex("^[A-Za-z0-9_.-]{1,48}$")) || rawName.contains("..")) {
                            throw IllegalArgumentException("Invalid module name: $rawName")
                        }
                        val f = File(dir, "$rawName.js")
                        if (!f.exists()) throw IllegalArgumentException("Module not found: $rawName")
                        f.readText(Charsets.UTF_8)
                    }
                }

                // Bootstrap global helper functions
                js.evaluate<Any?>(
                    """
                    globalThis.log = function(...args) { __host.log(...args); };
                    globalThis.tool = function(name, args) {
                        const raw = __host.toolJson(String(name), args === undefined || args === null ? "{}" : JSON.stringify(args));
                        try { return JSON.parse(raw); } catch (_) { return raw; }
                    };
                    globalThis.__modCache = {};
                    globalThis.require = function(name) {
                        const key = String(name).replace(/\.js$/, "");
                        if (globalThis.__modCache[key]) return globalThis.__modCache[key].exports;
                        const src = __host.readLib(key);
                        const module = { exports: {} };
                        globalThis.__modCache[key] = module;
                        const fn = new Function("module", "exports", "require", src);
                        fn(module, module.exports, globalThis.require);
                        return module.exports;
                    };
                    globalThis.ask_ai = function(prompt, includeLastImage, includeReferenceImage) {
                        return __host.askAi(String(prompt), Boolean(includeLastImage), Boolean(includeReferenceImage));
                    };
                    globalThis.ask_ai_async = globalThis.ask_ai;
                    globalThis.wait_ai = async function(promiseOrValue) {
                        return await promiseOrValue;
                    };
                    globalThis.sleep = function(ms) {
                        return __host.sleep(Number(ms) || 0);
                    };
                    globalThis.delay = globalThis.sleep;
                    globalThis.img = {
                        _call: function(op, args) {
                            const raw = __host.imgOp(String(op), JSON.stringify(args || {}));
                            try { return JSON.parse(raw); } catch (_) { return raw; }
                        },
                        info: function(path) { return this._call("info", { path }); },
                        crop: function(path, opts) { return this._call("crop", Object.assign({ path }, opts || {})); },
                        resize: function(path, opts) { return this._call("resize", Object.assign({ path }, opts || {})); },
                        find_color: function(path, opts) { return this._call("find_color", Object.assign({ path }, opts || {})); },
                        diff: function(path_a, path_b, opts) { return this._call("diff", Object.assign({ path_a, path_b }, opts || {})); },
                        histogram_sim: function(path_a, path_b) { return this._call("histogram_sim", { path_a, path_b }); },
                        draw: function(path, shapes, opts) { return this._call("draw", Object.assign({ path: path || "", shapes: shapes || [] }, opts || {})); },
                    };
                    """.trimIndent()
                )

                val wrapped = """
                    (async function() {
                        try {
                            const __res = await (async function() {
                    $code
                            })();
                            if (__res !== undefined) {
                                __host.setResult(typeof __res === "string" ? __res : JSON.stringify(__res));
                            }
                        } catch (__err) {
                            const msg = (__err && __err.stack) ? String(__err.stack) : String(__err);
                            __host.setError(msg);
                        }
                    })()
                """.trimIndent()

                withTimeout(clampedTimeout) {
                    js.evaluate<Any?>(wrapped)
                }

                val errMsg = scriptErrorRef.get()
                if (errMsg != null) {
                    ScriptExecutionResult(
                        ok = false,
                        returnValue = "",
                        logs = synchronized(logs) { logs.toList() },
                        toolCallsCount = toolCount.get(),
                        aiCallbacksCount = aiCount.get(),
                        lastImageBase64Jpeg = lastImage.get(),
                        error = errMsg,
                    )
                } else {
                    ScriptExecutionResult(
                        ok = true,
                        returnValue = scriptReturnRef.get().orEmpty(),
                        logs = synchronized(logs) { logs.toList() },
                        toolCallsCount = toolCount.get(),
                        aiCallbacksCount = aiCount.get(),
                        lastImageBase64Jpeg = lastImage.get(),
                    )
                }
            }
        } catch (_: TimeoutCancellationException) {
            ScriptExecutionResult(
                ok = false,
                returnValue = "",
                logs = synchronized(logs) { logs.toList() },
                toolCallsCount = toolCount.get(),
                aiCallbacksCount = aiCount.get(),
                lastImageBase64Jpeg = lastImage.get(),
                error = "Script timed out after ${clampedTimeout}ms",
            )
        } catch (_: CancellationException) {
            ScriptExecutionResult(
                ok = false,
                returnValue = "",
                logs = synchronized(logs) { logs.toList() },
                toolCallsCount = toolCount.get(),
                aiCallbacksCount = aiCount.get(),
                lastImageBase64Jpeg = lastImage.get(),
                error = "Script cancelled",
            )
        } catch (e: QuickJsException) {
            ScriptExecutionResult(
                ok = false,
                returnValue = "",
                logs = synchronized(logs) { logs.toList() },
                toolCallsCount = toolCount.get(),
                aiCallbacksCount = aiCount.get(),
                lastImageBase64Jpeg = lastImage.get(),
                error = e.message ?: "QuickJS error",
            )
        } catch (e: Exception) {
            ScriptExecutionResult(
                ok = false,
                returnValue = "",
                logs = synchronized(logs) { logs.toList() },
                toolCallsCount = toolCount.get(),
                aiCallbacksCount = aiCount.get(),
                lastImageBase64Jpeg = lastImage.get(),
                error = e.message ?: e.javaClass.simpleName,
            )
        } finally {
            activeJobRef.set(null)
            runCatching { quickJs?.close() }
            runCatching { jsDispatcher.close() }
            runCatching { executor.shutdownNow() }
        }
    }

    private fun stringifyValue(value: Any?): String = when (value) {
        null -> "null"
        is String -> value
        is Map<*, *> -> toJsonValue(value).toString()
        is List<*> -> toJsonValue(value).toString()
        else -> value.toString()
    }

    private fun stringifyResult(value: Any?): String = when (value) {
        null -> ""
        is String -> value
        is Map<*, *> -> toJsonValue(value).toString()
        is List<*> -> toJsonValue(value).toString()
        else -> value.toString()
    }

    private fun toJsonValue(value: Any?): Any = when (value) {
        null -> JSONObject.NULL
        is Map<*, *> -> JSONObject().apply {
            for ((k, v) in value) {
                if (k != null) put(k.toString(), toJsonValue(v))
            }
        }
        is List<*> -> JSONArray().apply {
            for (item in value) put(toJsonValue(item))
        }
        is Boolean, is Int, is Long, is Double, is Float, is String -> value
        else -> value.toString()
    }
}

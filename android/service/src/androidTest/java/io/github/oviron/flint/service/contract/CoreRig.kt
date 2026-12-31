package io.github.oviron.flint.service.contract

import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import io.github.oviron.flint.service.CoreAdapter
import io.github.oviron.flint.service.CoreRegistry
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/** One answer of the core, as the app reads it. */
data class Reply(val raw: String) {
    val json: JsonObject = JsonParser.parseString(raw).asJsonObject
    val code: Int get() = json.get("code").asInt
    val data: JsonElement get() = json.get("data") ?: JsonNull.INSTANCE

    /** Text the way the app takes it: a string, not a number or an object. */
    val text: String
        get() {
            assertTrue("data is no string: $raw", data.isJsonPrimitive && data.asJsonPrimitive.isString)
            return data.asString
        }
    val flag: Boolean
        get() {
            assertTrue("data is no bool: $raw", data.isJsonPrimitive && data.asJsonPrimitive.isBoolean)
            return data.asBoolean
        }
    val parsed: JsonElement get() = JsonParser.parseString(text)
}

/**
 * The real core named by the instrumentation argument `core` (`mihomo` or
 * `concord`), behind the seam the app uses. A process holds one core, so each
 * class of tests runs in a process of its own (scripts/core_contract.sh).
 */
object CoreRig {
    val label: String = InstrumentationRegistry.getArguments().getString("core") ?: "mihomo"
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    val home: File = File(context.filesDir, "contract").apply {
        deleteRecursively()
        mkdirs()
    }
    val core: CoreAdapter by lazy {
        CoreRegistry.forLabel(label).also {
            CoreRegistry.use(it)
            it.load(context.applicationInfo.nativeLibraryDir)
            assertTrue("$label: ${it.loadFailureReason()}", it.isLoaded())
            it.setEventListener { event -> if (event != null) events.add(JsonParser.parseString(event).asJsonObject) }
        }
    }
    val events = CopyOnWriteArrayList<JsonObject>()
    private val repeated = CopyOnWriteArrayList<String>()
    private val ids = AtomicInteger()
    private var generation = 0L

    /** Sends [action] as it is and waits for its one answer. */
    fun raw(action: String, timeoutS: Long = ANSWER_S): String {
        val done = CountDownLatch(1)
        val answers = CopyOnWriteArrayList<String?>()
        assertEquals("$label answered twice", emptyList<String>(), repeated)
        core.invokeAction(action) {
            answers.add(it)
            if (answers.size > 1) repeated.add(action)
            done.countDown()
        }
        assertTrue("$label: no answer in ${timeoutS}s to $action", done.await(timeoutS, TimeUnit.SECONDS))
        return answers.first() ?: error("$label: null answer to $action")
    }

    fun action(method: String, data: JsonElement, id: String = "$method#${ids.incrementAndGet()}"): String =
        JsonObject().apply {
            addProperty("method", method)
            add("data", data)
            addProperty("id", id)
        }.toString()

    fun call(method: String, data: JsonElement, timeoutS: Long = ANSWER_S): Reply {
        val id = "$method#${ids.incrementAndGet()}"
        val reply = Reply(raw(action(method, data, id), timeoutS))
        assertEquals("the answer names its action: ${reply.raw}", id, reply.json.get("id").asString)
        assertEquals("the answer names its method: ${reply.raw}", method, reply.json.get("method").asString)
        return reply
    }

    fun call(method: String, data: String, timeoutS: Long = ANSWER_S): Reply =
        call(method, JsonPrimitive(data), timeoutS)

    fun call(method: String, timeoutS: Long = ANSWER_S): Reply = call(method, JsonNull.INSTANCE, timeoutS)

    fun params(vararg pairs: Pair<String, Any?>): String = json(*pairs).toString()

    fun json(vararg pairs: Pair<String, Any?>): JsonObject = JsonObject().apply {
        for ((key, value) in pairs) add(key, element(value))
    }

    private fun element(value: Any?): JsonElement = when (value) {
        null -> JsonNull.INSTANCE
        is JsonElement -> value
        is String -> JsonPrimitive(value)
        is Number -> JsonPrimitive(value)
        is Boolean -> JsonPrimitive(value)
        is List<*> -> com.google.gson.JsonArray().apply { value.forEach { add(element(it)) } }
        is Map<*, *> -> JsonObject().apply { value.forEach { (k, v) -> add("$k", element(v)) } }
        else -> error("no JSON for $value")
    }

    fun init() {
        core
        assertTrue(call("initClash", params("home-dir" to home.path, "version" to android.os.Build.VERSION.SDK_INT)).flag)
    }

    fun nextGeneration(): Long = ++generation

    /** Applies [config] the way the app does; the answer is '' or why not. */
    fun apply(
        config: String,
        selected: Map<String, String> = emptyMap(),
        testUrl: String = "",
        generation: Long? = nextGeneration(),
    ): String {
        File(home, "config.yaml").writeText(config)
        val params = mutableListOf<Pair<String, Any?>>("selected-map" to selected, "test-url" to testUrl)
        if (generation != null) params += "generation" to generation
        return call("setupConfig", params(*params.toTypedArray()), CONFIG_S).text
    }

    fun mustApply(config: String, selected: Map<String, String> = emptyMap(), testUrl: String = "") =
        assertEquals("$label refused the config", "", apply(config, selected, testUrl))

    fun proxies(): JsonObject = call("getProxies").parsed.asJsonObject.getAsJsonObject("proxies")

    fun group(name: String): JsonObject = proxies().getAsJsonObject(name) ?: error("$label has no $name")

    fun until(what: String, timeoutMs: Long = 8_000, check: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            if (check()) return
            Thread.sleep(50)
        }
        assertTrue("$label: not in ${timeoutMs}ms: $what", check())
    }

    const val ANSWER_S = 20L
    private const val CONFIG_S = 60L
}

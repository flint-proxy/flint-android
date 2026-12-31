package io.github.oviron.flint.service

import com.google.gson.JsonParser
import io.github.oviron.libconcord.PlatformHost
import io.github.oviron.libconcord.SessionCallback
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class ConcordAdapterTest {
    private class FakeTransport : ConcordTransport {
        override val expectedBridgeAbi: Int = 1
        private val callbackExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "fake-concord-jni").apply { isDaemon = true }
        }
        var loaded: Boolean = true
        var nextSessionId: Long = 1L
        var nextHandle: Long = 10L
        var setPlatformHostRc: Int = 0
        var failSend: Boolean = false

        @Volatile
        var platformHost: PlatformHost? = null
        val callbacks = ConcurrentHashMap<Long, SessionCallback>()
        val sent = CopyOnWriteArrayList<String>()
        val closedSessions = CopyOnWriteArrayList<Long>()
        val hostClearOrder = CopyOnWriteArrayList<String>()
        val sendCount = AtomicInteger(0)
        val onSend: AtomicReference<((Long, String) -> Unit)?> = AtomicReference(null)

        override fun load(dir: String) {
            loaded = true
        }

        override fun isLoaded(): Boolean = loaded
        override fun loadFailureReason(): String = "fake-load-error"

        override fun setPlatformHost(host: PlatformHost?): Int {
            if (host != null && setPlatformHostRc != 0) return setPlatformHostRc
            platformHost = host
            if (host == null) hostClearOrder.add("setPlatformHost(null)")
            return 0
        }

        override fun openCallback(callback: SessionCallback): Long {
            val id = nextSessionId++
            callbacks[id] = callback
            return id
        }

        override fun send(session: Long, payload: ByteArray): Int {
            val text = String(payload, StandardCharsets.UTF_8)
            if (failSend) return 0
            sendCount.incrementAndGet()
            sent.add(text)
            if (text.contains(""""method":"tun.stop"""")) hostClearOrder.add("tun.stop")
            onSend.get()?.invoke(session, text)
            return 1
        }

        override fun close(session: Long) {
            closedSessions.add(session)
        }

        override fun adoptFd(fd: Int): Long = nextHandle++

        fun emit(session: Long, json: String) {
            val cb = callbacks[session] ?: return
            callbackExecutor.execute {
                cb.onMessage(json.toByteArray(StandardCharsets.UTF_8))
            }
        }

        fun shutdown() {
            callbackExecutor.shutdownNow()
        }
    }

    private fun awaitReply(block: ((String?) -> Unit) -> Unit): String {
        val latch = CountDownLatch(1)
        val ref = AtomicReference<String?>(null)
        block {
            ref.set(it)
            latch.countDown()
        }
        assertTrue("callback timed out", latch.await(5, TimeUnit.SECONDS))
        return ref.get().orEmpty()
    }

    private fun waitUntil(timeoutMs: Long = 2000L, predicate: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            if (predicate()) return
            Thread.sleep(10)
        }
        assertTrue("condition not met within ${timeoutMs}ms", predicate())
    }

    @Test
    fun `sends core_hello first and load fails when handshake is rejected`() {
        val transport = FakeTransport()
        val adapter = ConcordCoreAdapter(transport, syncTimeoutSeconds = 2L)
        transport.onSend.set { session, msg ->
            val obj = JsonParser.parseString(msg).asJsonObject
            val id = obj.get("id")?.asString ?: return@set
            if (obj.get("method").asString == "core.hello") {
                transport.emit(
                    session,
                    """{"jsonrpc":"2.0","id":"$id","error":{"code":-32000,"message":"unsupported protocol"}}""",
                )
            }
        }

        adapter.load("/fake")
        assertFalse(adapter.isLoaded())
        assertTrue(adapter.loadFailureReason().contains("core.hello failed"))
        assertTrue(transport.sent.first().contains(""""method":"core.hello""""))
        waitUntil { transport.closedSessions == listOf(1L) }
        transport.shutdown()
    }

    @Test
    fun `quickSetup rejects stale generation and fenceConfig waits for in-flight apply`() {
        val transport = FakeTransport()
        val adapter = ConcordCoreAdapter(transport, syncTimeoutSeconds = 3L)
        val applyStarted = CountDownLatch(1)
        val releaseApply = CountDownLatch(1)
        transport.onSend.set { session, msg ->
            val obj = JsonParser.parseString(msg).asJsonObject
            val id = obj.get("id")?.asString ?: return@set
            when (obj.get("method").asString) {
                "core.hello", "core.init" -> transport.emit(session, """{"jsonrpc":"2.0","id":"$id","result":{}}""")
                "traffic.watch" -> transport.emit(session, """{"jsonrpc":"2.0","id":"$id","result":{"sub":1}}""")
                "config.apply" -> {
                    applyStarted.countDown()
                    Thread {
                        releaseApply.await(2, TimeUnit.SECONDS)
                        transport.emit(session, """{"jsonrpc":"2.0","id":"$id","result":{}}""")
                    }.start()
                }
                "engine.start" -> transport.emit(session, """{"jsonrpc":"2.0","id":"$id","result":{}}""")
                "config.fence" -> {
                    val fenced = obj.getAsJsonObject("params").get("generation").asLong
                    transport.emit(session, """{"jsonrpc":"2.0","id":"$id","result":{"applied":10,"fenced":$fenced}}""")
                }
            }
        }

        val quickDone = CountDownLatch(1)
        val quickReply = AtomicReference<String?>(null)
        adapter.quickSetup(
            """{"home-dir":"/tmp","version":37}""",
            """{"generation":10,"payload":{}}""",
        ) {
            quickReply.set(it)
            quickDone.countDown()
        }
        assertTrue(applyStarted.await(2, TimeUnit.SECONDS))

        // Start fenceConfig while config.apply(10) is in flight; it must wait until apply finishes.
        val fenceDone = CountDownLatch(1)
        val fenceReply = AtomicReference<String?>(null)
        adapter.invokeAction("""{"id":"f1","method":"fenceConfig","data":{"generation":12}}""") {
            fenceReply.set(it)
            fenceDone.countDown()
        }
        assertFalse(fenceDone.await(150, TimeUnit.MILLISECONDS))

        releaseApply.countDown()
        assertTrue(quickDone.await(3, TimeUnit.SECONDS))
        assertEquals("", quickReply.get())
        assertTrue(fenceDone.await(3, TimeUnit.SECONDS))
        val fenceData = JsonParser.parseString(fenceReply.get()).asJsonObject.getAsJsonObject("data")
        assertEquals(10L, fenceData.get("applied").asLong)

        // Generation below fence (11 < 12) must return stale generation refusal, never empty success.
        val staleReply = awaitReply { cb ->
            adapter.quickSetup("""{"home-dir":"/tmp"}""", """{"generation":11,"payload":{}}""", cb)
        }
        assertTrue("expected stale generation refusal, got: $staleReply", staleReply.startsWith("stale generation"))
        // Below both, the bound told is the fence: the app asks again above it.
        val older = awaitReply { cb -> adapter.quickSetup("""{"home-dir":"/tmp"}""", """{"generation":3}""", cb) }
        assertEquals("stale generation 3 < 12 (fenced)", older)
        assertTrue("nobody else opens the port", transport.sent.any { "engine.start" in it })
        transport.shutdown()
    }

    @Test
    fun `a config that takes long is waited for, not told as refused`() {
        val transport = FakeTransport()
        val adapter = ConcordCoreAdapter(transport, syncTimeoutSeconds = 1L)
        transport.onSend.set { session, msg ->
            val obj = JsonParser.parseString(msg).asJsonObject
            val id = obj.get("id")?.asString ?: return@set
            val answer = """{"jsonrpc":"2.0","id":"$id","result":{}}"""
            when (obj.get("method").asString) {
                "config.apply", "config.patch" -> Thread {
                    Thread.sleep(1_500)
                    transport.emit(session, answer)
                }.start()
                else -> transport.emit(session, answer)
            }
        }
        for (method in listOf("setupConfig", "updateConfig")) {
            val reply = awaitReply { cb -> adapter.invokeAction("""{"id":"s","method":"$method","data":"{}"}""", cb) }
            assertEquals("""{"id":"s","method":"$method","code":0,"data":""}""", reply)
        }
        transport.shutdown()
    }

    @Test
    fun `startTun checks host rc, propagates protect boolean and stopTun waits for tun_stop`() {
        val transport = FakeTransport()
        val adapter = ConcordCoreAdapter(transport, syncTimeoutSeconds = 2L)
        transport.onSend.set { session, msg ->
            val obj = JsonParser.parseString(msg).asJsonObject
            val id = obj.get("id")?.asString ?: return@set
            when (obj.get("method").asString) {
                "core.hello", "config.apply", "tun.start", "tun.stop" ->
                    transport.emit(session, """{"jsonrpc":"2.0","id":"$id","result":{}}""")
            }
        }
        val bridge = object : CoreTunBridge {
            override fun protect(fd: Int): Boolean = fd == 77
            override fun resolverProcess(
                protocol: Int,
                source: String,
                target: String,
                uid: Int,
            ): String = "10123\nio.example.app"
        }

        assertTrue(adapter.startTun(-1, bridge, "tun0", "mixed", "10.0.0.2/30", "1.1.1.1", 1500)!!.startsWith("no config applied"))
        assertTrue(transport.sent.none { "tun.start" in it })
        awaitReply { cb -> adapter.invokeAction("""{"id":"s","method":"setupConfig","data":"{}"}""", cb) }

        transport.setPlatformHostRc = -1
        assertEquals("concord_set_platform_host failed: -1", adapter.startTun(9, bridge, "tun0", "mixed", "10.0.0.2/30", "1.1.1.1", 1500))
        transport.setPlatformHostRc = 0

        assertNull(adapter.startTun(9, bridge, "tun0", "mixed", "10.0.0.2/30", "1.1.1.1", 1500))
        val host = transport.platformHost
        assertNotNull(host)
        assertTrue(host!!.protect(77))
        assertFalse(host.protect(12))
        assertEquals(10123, host.resolveUid(6, "10.0.0.2:1", "1.1.1.1:443"))
        assertEquals("io.example.app", host.resolvePackage(10123))

        transport.hostClearOrder.clear()
        adapter.stopTun()
        assertNull(transport.platformHost)
        assertEquals(listOf("tun.stop", "setPlatformHost(null)"), transport.hostClearOrder)
        transport.shutdown()
    }

    @Test
    fun `traffic_watch reads params_data, replenishes credit and updates cache past 4 batches`() {
        val transport = FakeTransport()
        val adapter = ConcordCoreAdapter(transport, syncTimeoutSeconds = 2L)
        transport.onSend.set { session, msg ->
            val obj = JsonParser.parseString(msg).asJsonObject
            val id = obj.get("id")?.asString ?: return@set
            when (obj.get("method").asString) {
                "core.hello" -> transport.emit(session, """{"jsonrpc":"2.0","id":"$id","result":{}}""")
                "core.init" -> transport.emit(session, """{"jsonrpc":"2.0","id":"$id","result":{}}""")
                "traffic.watch" -> transport.emit(
                    session,
                    """{"jsonrpc":"2.0","id":"$id","result":{"sub":7,"snapshot":{"up":1,"down":2}}}""",
                )
            }
        }
        awaitReply { cb ->
            adapter.invokeAction("""{"id":"i1","method":"initClash","data":"{\"home-dir\":\"/h\",\"version\":37}"}""", cb)
        }
        // Wait for traffic.watch subscribe RPC to be sent, then stream 6 batches.
        waitUntil { transport.sent.any { it.contains(""""method":"traffic.watch"""") } }
        Thread.sleep(20)
        for (i in 1..6) {
            transport.emit(
                1L,
                """{"jsonrpc":"2.0","method":"$/event","params":{"sub":7,"seq":$i,"data":[{"up":${i * 10},"down":${i * 20}}]}}""",
            )
        }
        waitUntil {
            transport.sent.count { it.contains(""""method":"$/credit"""") } >= 6 &&
                adapter.getTraffic().contains(""""up":60""") &&
                adapter.getTraffic().contains(""""down":120""")
        }
        transport.shutdown()
    }

    @Test
    fun `testGroups tells each delay as it comes, answers with the last ones and drops done marker`() {
        val transport = FakeTransport()
        val events = CopyOnWriteArrayList<String>()
        val adapter = ConcordCoreAdapter(transport, syncTimeoutSeconds = 2L, delayRunTimeoutSeconds = 2L)
        adapter.setEventListener { if (it != null) events.add(it) }
        transport.onSend.set { session, msg ->
            val obj = JsonParser.parseString(msg).asJsonObject
            val id = obj.get("id")?.asString ?: return@set
            when (obj.get("method").asString) {
                "core.hello" -> transport.emit(session, """{"jsonrpc":"2.0","id":"$id","result":{}}""")
                "delay.runGroups" -> {
                    transport.emit(session, """{"jsonrpc":"2.0","id":"$id","result":{"sub":42,"snapshot":[]}}""")
                    transport.emit(
                        session,
                        """{"jsonrpc":"2.0","method":"$/event","params":{"sub":42,"seq":1,"data":[{"name":"DE","value":85},{"name":"NL","url":"https://cp.cloudflare.com","value":-2}]}}""",
                    )
                    transport.emit(
                        session,
                        """{"jsonrpc":"2.0","method":"$/event","params":{"sub":42,"seq":2,"data":[{"name":"NL","url":"https://cp.cloudflare.com","value":62},{"type":"done"}]}}""",
                    )
                }
            }
        }

        val done = CountDownLatch(1)
        val replyRef = AtomicReference<String?>(null)
        val startNs = System.nanoTime()
        adapter.invokeAction(
            """{"id":"tg1","method":"testGroups","data":"{\"group-names\":[\"DE\",\"NL\"],\"test-url\":\"https://cp.cloudflare.com\"}"}""",
        ) {
            replyRef.set(it)
            done.countDown()
        }
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
        assertTrue("invokeAction(testGroups) must not block caller, took ${elapsedMs}ms", elapsedMs < 500L)
        assertTrue("delay stream callback timed out", done.await(3, TimeUnit.SECONDS))
        val env = JsonParser.parseString(replyRef.get()).asJsonObject
        assertEquals(0, env.get("code").asInt)
        val arr = JsonParser.parseString(env.get("data").asString).asJsonArray
        assertEquals(2, arr.size())
        assertEquals("DE", arr[0].asJsonObject.get("name").asString)
        assertEquals("", arr[0].asJsonObject.get("url").asString)
        assertEquals(62, arr[1].asJsonObject.get("value").asInt)
        val told = events.map { JsonParser.parseString(it).asJsonObject.getAsJsonObject("data") }
            .filter { it.get("type").asString == "groupDelay" }.map { it.getAsJsonArray("data") }
        assertEquals(2, told.size)
        assertEquals("a failure is -1 to the app", -1, told[0][1].asJsonObject.get("value").asInt)
        assertEquals(1, told[1].size())
        transport.shutdown()
    }

    @Test
    fun `testGroups on a core without delay_runGroups tests each server the groups lead to`() {
        val transport = FakeTransport()
        val adapter = ConcordCoreAdapter(transport, syncTimeoutSeconds = 2L, delayRunTimeoutSeconds = 2L)
        val groups = """[
            {"name":"TOP","type":"Selector","now":"MID","all":["MID","BAL","DIRECT"],"testUrl":""},
            {"name":"MID","type":"Fallback","now":"LOW","all":["LOW","TOP"],"testUrl":"own"},
            {"name":"LOW","type":"URLTest","now":"a","all":["a","b"],"testUrl":"own"},
            {"name":"BAL","type":"LoadBalance","all":["c"],"testUrl":"other"},
            {"name":"APART","type":"Selector","now":"d","all":["d"],"testUrl":""}
        ]"""
        val asked = ConcurrentHashMap<String, Set<String>>()
        val subs = AtomicInteger()
        transport.onSend.set { session, msg ->
            val obj = JsonParser.parseString(msg).asJsonObject
            val id = obj.get("id")?.asString ?: return@set
            when (obj.get("method").asString) {
                "core.hello" -> transport.emit(session, """{"jsonrpc":"2.0","id":"$id","result":{}}""")
                "delay.runGroups" ->
                    transport.emit(session, """{"jsonrpc":"2.0","id":"$id","error":{"code":-32601,"message":"no such method"}}""")
                "proxy.groups" ->
                    transport.emit(session, """{"jsonrpc":"2.0","id":"$id","result":{"order":[],"nodes":[],"groups":$groups}}""")
                "delay.run" -> {
                    val params = obj.getAsJsonObject("params")
                    assertEquals(700, params.get("timeout").asInt)
                    val url = params.get("url").asString
                    val names = params.getAsJsonArray("proxies").map { it.asString }
                    asked[url] = names.toSet()
                    val sub = subs.incrementAndGet()
                    val results = names.joinToString("") { """{"name":"$it","url":"$url","value":9},""" }
                    transport.emit(session, """{"jsonrpc":"2.0","id":"$id","result":{"sub":$sub}}""")
                    transport.emit(
                        session,
                        """{"jsonrpc":"2.0","method":"$/event","params":{"sub":$sub,"seq":1,"data":[$results{"type":"done"}]}}""",
                    )
                }
            }
        }
        val reply = awaitReply { cb ->
            adapter.invokeAction(
                """{"id":"tg","method":"testGroups","data":"{\"group-names\":[\"TOP\",\"NONE\"],\"test-url\":\"u\",\"timeout\":700}"}""",
                cb,
            )
        }
        assertEquals(mapOf("u" to setOf("BAL", "DIRECT"), "own" to setOf("a", "b"), "other" to setOf("c")), asked.toMap())
        val told = JsonParser.parseString(JsonParser.parseString(reply).asJsonObject.get("data").asString).asJsonArray
            .map { it.asJsonObject }.map { it.get("url").asString to it.get("name").asString }.toSet()
        assertEquals(setOf("u" to "BAL", "u" to "DIRECT", "own" to "a", "own" to "b", "other" to "c"), told)
        transport.shutdown()
    }

    @Test
    fun `getConnections asks the core though nobody watches, and lets go of the watch`() {
        val transport = FakeTransport()
        val adapter = ConcordCoreAdapter(transport, syncTimeoutSeconds = 2L)
        val events = CopyOnWriteArrayList<String>()
        adapter.setEventListener { if (it != null) events.add(it) }
        val asked = AtomicReference<String?>(null)
        transport.onSend.set { session, msg ->
            val obj = JsonParser.parseString(msg).asJsonObject
            val id = obj.get("id")?.asString ?: return@set
            when (obj.get("method").asString) {
                "core.hello" -> transport.emit(session, """{"jsonrpc":"2.0","id":"$id","result":{}}""")
                "connection.watch" -> {
                    asked.set(id)
                    transport.emit(
                        session,
                        """{"jsonrpc":"2.0","id":"$id","result":{"sub":3,"snapshot":{"connections":[{"id":42,"host":"a.test"}]}}}""",
                    )
                }
            }
        }
        val reply = awaitReply { cb -> adapter.invokeAction("""{"id":"g","method":"getConnections","data":""}""", cb) }
        val data = JsonParser.parseString(JsonParser.parseString(reply).asJsonObject.get("data").asString).asJsonObject
        assertEquals("42", data.getAsJsonArray("connections")[0].asJsonObject.get("id").asString)
        waitUntil { transport.sent.any { "$/cancel" in it && asked.get()!! in it } }
        assertTrue("$events", events.none { "connections" in it })
        transport.shutdown()
    }

    @Test
    fun `a payload that is no object or names no proxy never reaches the core`() {
        val transport = FakeTransport()
        val adapter = ConcordCoreAdapter(transport, syncTimeoutSeconds = 2L)
        val payloads = listOf(
            "updateConfig" to "\"{\"",
            "setupConfig" to "\"\"",
            "testDelay" to "null",
            "testGroups" to "[]",
            "changeProxy" to """"{\"group-name\":\"G\"}"""",
            "changeProxy" to """{"group-name":"G","proxy-name":null}""",
            "testGroups" to """{"group-names":"G"}""",
            "testGroups" to """{"group-names":["G"],"timeout":"soon"}""",
            "testDelay" to """{"proxy-name":"a","timeout":[]}""",
            "setupConfig" to """{"generation":"7"}""",
            "setupConfig" to """{"generation":7.5}""",
        )
        for ((method, data) in payloads) {
            val reply = awaitReply { cb -> adapter.invokeAction("""{"id":"x","method":"$method","data":$data}""", cb) }
            val env = JsonParser.parseString(reply).asJsonObject
            assertEquals(reply, -1, env.get("code").asInt)
            assertTrue(reply, env.get("data").asString.startsWith(method))
        }
        assertTrue("${transport.sent}", transport.sent.none { "config." in it || "delay." in it || "proxy." in it })
        transport.shutdown()
    }

    private val noBridge = object : CoreTunBridge {
        override fun protect(fd: Int): Boolean = true
        override fun resolverProcess(protocol: Int, source: String, target: String, uid: Int): String = ""
    }

    private fun ConcordCoreAdapter.tun(fd: Int) = startTun(fd, noBridge, "tun0", "gvisor", "10.0.0.2/30", "1.1.1.1", 1500)

    /** Answers every request with an empty result but those [hold] takes. */
    private fun FakeTransport.answering(hold: (method: String, id: String) -> Boolean = { _, _ -> false }) =
        onSend.set { session, msg ->
            val obj = JsonParser.parseString(msg).asJsonObject
            val id = obj.get("id")?.asString ?: return@set
            if (!hold(obj.get("method").asString, id)) emit(session, """{"jsonrpc":"2.0","id":"$id","result":{}}""")
        }

    @Test
    fun `a stop while quickSetup loads the config leaves the port closed`() {
        val transport = FakeTransport()
        val adapter = ConcordCoreAdapter(transport, syncTimeoutSeconds = 2L)
        val applying = AtomicReference<String?>(null)
        transport.answering { method, id -> (method == "config.apply").also { if (it) applying.set(id) } }
        val replies = CopyOnWriteArrayList<String?>()
        adapter.quickSetup("""{"home-dir":"/tmp"}""", """{"generation":1}""") { replies.add(it) }
        waitUntil { applying.get() != null }
        awaitReply { cb -> adapter.invokeAction("""{"id":"x","method":"stopListener","data":""}""", cb) }
        transport.emit(1L, """{"jsonrpc":"2.0","id":"${applying.get()}","result":{}}""")
        waitUntil { replies.isNotEmpty() }
        assertEquals(listOf(""), replies.toList())
        assertTrue(transport.sent.none { "engine.start" in it })
        transport.shutdown()
    }

    @Test
    fun `a config whose answer was lost is taken when the core runs it`() {
        val transport = FakeTransport()
        val adapter = ConcordCoreAdapter(transport, syncTimeoutSeconds = 2L)
        transport.onSend.set { session, msg ->
            val obj = JsonParser.parseString(msg).asJsonObject
            val id = obj.get("id")?.asString ?: return@set
            val answer = when (obj.get("method").asString) {
                "config.apply" -> """"error":{"code":-1,"message":"concord session closed"}"""
                "config.fence" -> """"result":{"applied":4,"fenced":5}"""
                else -> """"result":{}"""
            }
            transport.emit(session, """{"jsonrpc":"2.0","id":"$id",$answer}""")
        }
        // The app puts the old config back at a refusal, so what runs decides.
        val taken = awaitReply { cb -> adapter.invokeAction("""{"id":"s","method":"setupConfig","data":{"generation":4}}""", cb) }
        assertEquals("""{"id":"s","method":"setupConfig","code":0,"data":""}""", taken)
        val refused = awaitReply { cb -> adapter.invokeAction("""{"id":"t","method":"setupConfig","data":{"generation":7}}""", cb) }
        assertEquals("concord session closed", JsonParser.parseString(refused).asJsonObject.get("data").asString)
        assertNull(adapter.tun(9))
        transport.shutdown()
    }

    @Test
    fun `a descriptor the core was given but never asked to run is let go`() {
        val transport = FakeTransport()
        val adapter = ConcordCoreAdapter(transport, syncTimeoutSeconds = 2L)
        transport.answering()
        awaitReply { cb -> adapter.invokeAction("""{"id":"s","method":"setupConfig","data":{}}""", cb) }
        transport.onSend.set { session, msg ->
            val obj = JsonParser.parseString(msg).asJsonObject
            val id = obj.get("id")?.asString ?: return@set
            val answer = if (obj.get("method").asString == "tun.start") {
                """"error":{"code":-1,"message":"concord_send failed"}"""
            } else {
                """"result":{}"""
            }
            transport.emit(session, """{"jsonrpc":"2.0","id":"$id",$answer}""")
        }
        assertEquals("concord_send failed", adapter.tun(9))
        assertTrue(transport.sent.any { "tun.stop" in it })
        transport.shutdown()
    }

    @Test
    fun `two calls under one id, or none, are each answered`() {
        val transport = FakeTransport()
        val adapter = ConcordCoreAdapter(transport, syncTimeoutSeconds = 2L)
        val held = CopyOnWriteArrayList<String>()
        transport.answering { method, id -> (method == "provider.list").also { if (it) held.add(id) } }
        val replies = CopyOnWriteArrayList<String?>()
        for (id in listOf("same", "same", "")) {
            adapter.invokeAction("""{"id":"$id","method":"queryExternalProviders","data":""}""") { replies.add(it) }
        }
        waitUntil { held.size == 3 }
        assertTrue("nothing is answered for the core", replies.isEmpty())
        held.forEach { transport.emit(1L, """{"jsonrpc":"2.0","id":"$it","result":{}}""") }
        waitUntil { replies.size == 3 }
        assertEquals(listOf("", "same", "same"), replies.map { JsonParser.parseString(it).asJsonObject.get("id").asString }.sorted())
        transport.shutdown()
    }

    @Test
    fun `deleteFile takes a folder whole but not what a link leads to`() {
        val transport = FakeTransport()
        val adapter = ConcordCoreAdapter(transport, syncTimeoutSeconds = 2L)
        val outside = java.nio.file.Files.createTempDirectory("flint-kept")
        val kept = outside.resolve("kept.txt").toFile().apply { writeText("x") }
        val folder = java.nio.file.Files.createTempDirectory("flint-del")
        folder.resolve("a/b").toFile().mkdirs()
        folder.resolve("a/b/c").toFile().writeText("x")
        java.nio.file.Files.createSymbolicLink(folder.resolve("link"), outside)
        val reply = awaitReply { cb -> adapter.invokeAction("""{"id":"d","method":"deleteFile","data":"$folder"}""", cb) }
        assertEquals("", JsonParser.parseString(reply).asJsonObject.get("data").asString)
        assertFalse(folder.toFile().exists())
        assertTrue(kept.exists())
        outside.toFile().deleteRecursively()
        transport.shutdown()
    }

    @Test
    fun `session loss invokes callback once, drops stale session events and reopens cleanly`() {
        val transport = FakeTransport()
        val adapter = ConcordCoreAdapter(transport, syncTimeoutSeconds = 2L)
        val lastSession = AtomicLong(0L)
        transport.onSend.set { session, msg ->
            lastSession.set(session)
            val obj = JsonParser.parseString(msg).asJsonObject
            val id = obj.get("id")?.asString ?: return@set
            when (obj.get("method").asString) {
                "core.hello", "core.init" -> transport.emit(session, """{"jsonrpc":"2.0","id":"$id","result":{}}""")
                "proxy.groups" -> transport.emit(session, """{"jsonrpc":"2.0","id":"$id","result":{"order":[],"groups":[],"nodes":[]}}""")
                "traffic.watch" -> transport.emit(session, """{"jsonrpc":"2.0","id":"$id","result":{"sub":1}}""")
            }
        }
        awaitReply { cb ->
            adapter.invokeAction("""{"id":"i1","method":"initClash","data":"{\"home-dir\":\"/h\",\"version\":37}"}""", cb)
        }
        // Both streams of a fresh session: one still on its way would meet the
        // broken send below and lose a session of its own.
        waitUntil {
            listOf("traffic.watch", "dns.watch").all { method ->
                transport.sent.any { it.contains(""""method":"$method"""") }
            }
        }
        assertEquals(1L, lastSession.get())

        // Simulate broken send: callback must fire exactly ONCE.
        transport.failSend = true
        val callbackCount = AtomicInteger(0)
        val failReply = AtomicReference<String?>(null)
        adapter.invokeAction("""{"id":"p1","method":"getProxies","data":""}""") {
            callbackCount.incrementAndGet()
            failReply.set(it)
        }
        assertEquals(1, callbackCount.get())
        assertEquals(-1, JsonParser.parseString(failReply.get()).asJsonObject.get("code").asInt)
        waitUntil { transport.closedSessions.contains(1L) }

        // Restore transport: next call must reopen session 2 with core.hello and re-send core.init.
        transport.failSend = false
        transport.sent.clear()
        awaitReply { cb ->
            adapter.invokeAction("""{"id":"p2","method":"getProxies","data":""}""", cb)
        }
        assertEquals(2L, lastSession.get())
        assertTrue(transport.sent.first().contains(""""method":"core.hello""""))
        assertTrue(transport.sent.any { it.contains(""""method":"core.init"""") })

        // Late frame from closed session 1 must NOT overwrite session 2 traffic cache.
        transport.emit(
            1L,
            """{"jsonrpc":"2.0","method":"$/event","params":{"sub":1,"seq":99,"data":[{"up":99999,"down":99999}]}}""",
        )
        waitUntil { transport.closedSessions.contains(1L) }
        assertFalse(adapter.getTraffic().contains("99999"))
        transport.shutdown()
    }

    // The app's own list of actions, from its source.
    private fun appActions(): List<String> {
        val root = generateSequence(File(System.getProperty("user.dir")!!).absoluteFile) { it.parentFile }
            .first { File(it, "lib/enum/enum.dart").isFile }
        val body = File(root, "lib/enum/enum.dart").readText()
            .substringAfter("enum ActionMethod {").substringBefore("}")
        // `message` comes from the core.
        return body.split(",").map { it.trim() }.filter { it.isNotEmpty() && it != "message" }
    }

    @Test
    fun `every action of the app has an answer on Concord`() {
        val transport = FakeTransport()
        val adapter = ConcordCoreAdapter(transport, syncTimeoutSeconds = 2L, delayRunTimeoutSeconds = 1L)
        transport.onSend.set { session, msg ->
            val id = JsonParser.parseString(msg).asJsonObject.get("id")?.asString ?: return@set
            transport.emit(session, """{"jsonrpc":"2.0","id":"$id","result":{}}""")
        }
        val actions = appActions()
        assertTrue("$actions", actions.size > 40 && "updateGeoDatabases" in actions)
        val unsupported = ConcurrentHashMap.newKeySet<String>()
        for (action in actions) {
            adapter.invokeAction("""{"id":"$action","method":"$action","data":null}""") { reply ->
                if (reply.orEmpty().contains("unsupported by concord")) unsupported.add(action)
            }
        }
        // A country by address is no business of the core: connections show no
        // flags on Concord. Anything else here is a button that only fails.
        assertEquals(setOf("getCountryCode"), unsupported.toSet())
        transport.shutdown()
    }

    @Test
    fun `a geo update outlasts the usual timeout`() {
        val transport = FakeTransport()
        val adapter = ConcordCoreAdapter(transport, syncTimeoutSeconds = 1L)
        val asked = AtomicReference<String?>(null)
        transport.onSend.set { session, msg ->
            val obj = JsonParser.parseString(msg).asJsonObject
            val id = obj.get("id")?.asString ?: return@set
            when (obj.get("method").asString) {
                "core.hello" -> transport.emit(session, """{"jsonrpc":"2.0","id":"$id","result":{}}""")
                "geo.updateUsed" -> asked.set(id)
            }
        }
        val replies = CopyOnWriteArrayList<String?>()
        adapter.invokeAction("""{"id":"g1","method":"updateGeoDatabases","data":null}""") { replies.add(it) }
        waitUntil { asked.get() != null }
        // Past the six seconds another call gets with this timeout.
        Thread.sleep(6_300)
        assertTrue(replies.isEmpty())
        transport.emit(1L, """{"jsonrpc":"2.0","id":"${asked.get()}","result":{"files":[]}}""")
        waitUntil { replies.isNotEmpty() }
        assertEquals(1, replies.size)
        assertEquals(0, JsonParser.parseString(replies.first()).asJsonObject.get("code").asInt)
        transport.shutdown()
    }

    @Test
    fun `connection_watch deltas and log_watch convert to Dart formats and cancel by request id`() {
        val transport = FakeTransport()
        val adapter = ConcordCoreAdapter(transport, syncTimeoutSeconds = 2L)
        val events = CopyOnWriteArrayList<String>()
        adapter.setEventListener { if (it != null) events.add(it) }
        transport.onSend.set { session, msg ->
            val obj = JsonParser.parseString(msg).asJsonObject
            val id = obj.get("id")?.asString ?: return@set
            when (obj.get("method").asString) {
                "core.hello" -> transport.emit(session, """{"jsonrpc":"2.0","id":"$id","result":{}}""")
                "connection.watch" -> transport.emit(session, """{"jsonrpc":"2.0","id":"$id","result":{"sub":5,"snapshot":{"connections":[]}}}""")
                "log.watch" -> transport.emit(session, """{"jsonrpc":"2.0","id":"$id","result":{"sub":6}}""")
            }
        }

        awaitReply { cb -> adapter.invokeAction("""{"id":"c1","method":"subscribeConnections","data":""}""", cb) }
        awaitReply { cb -> adapter.invokeAction("""{"id":"l1","method":"startLog","data":""}""", cb) }
        waitUntil {
            transport.sent.any { it.contains(""""method":"connection.watch"""") } &&
                transport.sent.any { it.contains(""""method":"log.watch"""") }
        }
        val connReq = JsonParser.parseString(
            transport.sent.first { it.contains(""""method":"connection.watch"""") },
        ).asJsonObject.getAsJsonObject("params")
        assertTrue("connection.watch must request counters", connReq.get("counters").asBoolean)
        val logReq = JsonParser.parseString(
            transport.sent.first { it.contains(""""method":"log.watch"""") },
        ).asJsonObject.getAsJsonObject("params")
        assertFalse("the log-level of the config holds, as on mihomo", logReq.has("ignoreLogLevel"))
        assertEquals("debug", logReq.get("level").asString)
        Thread.sleep(20)

        transport.emit(
            1L,
            """{"jsonrpc":"2.0","method":"$/event","params":{"sub":5,"seq":1,"data":[{"opened":[{"id":123,"start":1700000000000,"network":"tcp","sourceIp":"10.0.0.2","destinationPort":443,"host":"example.com"}],"counters":[{"id":123,"upload":11,"download":22}]}]}}""",
        )
        transport.emit(
            1L,
            """{"jsonrpc":"2.0","method":"$/event","params":{"sub":6,"seq":1,"data":[{"level":"info","time":1700000000000,"text":"hello log"},{"level":"warn","time":1700000000001,"text":"warn log"},{"level":"trace","time":1700000000002,"text":"trace log"}]}}""",
        )
        waitUntil {
            events.any { raw ->
                val env = JsonParser.parseString(raw).asJsonObject
                val ev = env.getAsJsonObject("data")
                env.get("method").asString == "message" &&
                    env.get("code").asInt == 0 &&
                    ev.get("type").asString == "connections" &&
                    ev.getAsJsonObject("data").toString().let {
                        it.contains(""""id":"123"""") && it.contains(""""download":22""")
                    }
            } &&
                events.any { it.contains(""""method":"message"""") && it.contains(""""type":"log"""") && it.contains(""""LogLevel":"info"""") && it.contains(""""Payload":"hello log"""") } &&
                events.any { it.contains(""""method":"message"""") && it.contains(""""type":"log"""") && it.contains(""""LogLevel":"warning"""") && it.contains(""""Payload":"warn log"""") } &&
                events.any { it.contains(""""method":"message"""") && it.contains(""""type":"log"""") && it.contains(""""LogLevel":"debug"""") && it.contains(""""Payload":"trace log"""") }
        }

        awaitReply { cb -> adapter.invokeAction("""{"id":"c2","method":"unsubscribeConnections","data":""}""", cb) }
        val cancelMsg = transport.sent.lastOrNull { it.contains(""""method":"$/cancel"""") }
        assertNotNull(cancelMsg)
        val cancelParams = JsonParser.parseString(cancelMsg).asJsonObject.getAsJsonObject("params")
        assertTrue("$/cancel must carry request id, not sub", cancelParams.has("id") && !cancelParams.has("sub"))
        transport.shutdown()
    }

    @Test
    fun `unsupported action returns error envelope instead of false success`() {
        val transport = FakeTransport()
        val adapter = ConcordCoreAdapter(transport, syncTimeoutSeconds = 2L)
        val reply = awaitReply { cb ->
            adapter.invokeAction("""{"id":"u1","method":"totallyUnsupportedOp","data":""}""", cb)
        }
        val env = JsonParser.parseString(reply).asJsonObject
        assertEquals(-1, env.get("code").asInt)
        assertTrue(env.get("data").asString.contains("unsupported"))
        transport.shutdown()
    }

    @Test
    fun `updateConfig is serialized through generation queue and rejects stale generation`() {
        val transport = FakeTransport()
        val adapter = ConcordCoreAdapter(transport, syncTimeoutSeconds = 2L)
        transport.onSend.set { session, msg ->
            val obj = JsonParser.parseString(msg).asJsonObject
            val id = obj.get("id")?.asString ?: return@set
            when (obj.get("method").asString) {
                "core.hello", "config.patch" -> transport.emit(session, """{"jsonrpc":"2.0","id":"$id","result":{}}""")
            }
        }
        val okReply = awaitReply { cb ->
            adapter.invokeAction("""{"id":"up1","method":"updateConfig","data":{"generation":5,"payload":{}}}""", cb)
        }
        assertEquals(0, JsonParser.parseString(okReply).asJsonObject.get("code").asInt)

        val staleReply = awaitReply { cb ->
            adapter.invokeAction("""{"id":"up2","method":"updateConfig","data":{"generation":4,"payload":{}}}""", cb)
        }
        assertTrue(JsonParser.parseString(staleReply).asJsonObject.get("data").asString.startsWith("stale generation"))
        transport.shutdown()
    }

    @Test
    fun `quickSetup restores log and connection subscriptions rejected before core_init`() {
        val transport = FakeTransport()
        val adapter = ConcordCoreAdapter(transport, syncTimeoutSeconds = 2L)
        val events = CopyOnWriteArrayList<String>()
        adapter.setEventListener { if (it != null) events.add(it) }
        val initialized = AtomicBoolean(false)
        transport.onSend.set { session, msg ->
            val obj = JsonParser.parseString(msg).asJsonObject
            val id = obj.get("id")?.asString ?: return@set
            when (obj.get("method").asString) {
                "core.hello" -> transport.emit(session, """{"jsonrpc":"2.0","id":"$id","result":{}}""")
                "core.init" -> {
                    initialized.set(true)
                    transport.emit(session, """{"jsonrpc":"2.0","id":"$id","result":{}}""")
                }
                "config.apply", "engine.start" -> transport.emit(session, """{"jsonrpc":"2.0","id":"$id","result":{}}""")
                "traffic.watch" -> transport.emit(session, """{"jsonrpc":"2.0","id":"$id","result":{"sub":1}}""")
                "connection.watch" -> {
                    if (!initialized.get()) {
                        transport.emit(session, """{"jsonrpc":"2.0","id":"$id","error":{"code":-32000,"message":"not initialized"}}""")
                    } else {
                        transport.emit(session, """{"jsonrpc":"2.0","id":"$id","result":{"sub":2,"snapshot":{"connections":[]}}}""")
                    }
                }
                "log.watch" -> {
                    if (!initialized.get()) {
                        transport.emit(session, """{"jsonrpc":"2.0","id":"$id","error":{"code":-32000,"message":"not initialized"}}""")
                    } else {
                        transport.emit(session, """{"jsonrpc":"2.0","id":"$id","result":{"sub":3}}""")
                    }
                }
            }
        }

        awaitReply { cb -> adapter.invokeAction("""{"id":"l0","method":"startLog","data":""}""", cb) }
        awaitReply { cb -> adapter.invokeAction("""{"id":"c0","method":"subscribeConnections","data":""}""", cb) }
        waitUntil {
            transport.sent.any { it.contains(""""method":"log.watch"""") } &&
                transport.sent.any { it.contains(""""method":"connection.watch"""") }
        }
        Thread.sleep(30)
        transport.sent.clear()

        val quickReply = awaitReply { cb ->
            adapter.quickSetup("""{"home-dir":"/tmp","version":37}""", """{"generation":1,"payload":{}}""", cb)
        }
        assertEquals("", quickReply)
        waitUntil {
            transport.sent.any { it.contains(""""method":"traffic.watch"""") } &&
                transport.sent.any { it.contains(""""method":"connection.watch"""") } &&
                transport.sent.any { it.contains(""""method":"log.watch"""") }
        }
        Thread.sleep(20)
        transport.emit(
            1L,
            """{"jsonrpc":"2.0","method":"$/event","params":{"sub":2,"seq":1,"data":[{"opened":[{"id":"c42","start":1700000000000,"network":"tcp","sourceIp":"172.19.0.1","destinationPort":443,"host":"ipinfo.io"}]}]}}""",
        )
        transport.emit(
            1L,
            """{"jsonrpc":"2.0","method":"$/event","params":{"sub":3,"seq":1,"data":[{"level":"info","text":"post-init log"}]}}""",
        )
        waitUntil {
            events.any { raw ->
                val env = JsonParser.parseString(raw).asJsonObject
                val ev = env.getAsJsonObject("data")
                env.get("method").asString == "message" &&
                    env.get("code").asInt == 0 &&
                    ev.get("type").asString == "log" &&
                    ev.getAsJsonObject("data").get("Payload").asString == "post-init log"
            } &&
                events.any { raw ->
                    val env = JsonParser.parseString(raw).asJsonObject
                    val ev = env.getAsJsonObject("data")
                    env.get("method").asString == "message" &&
                        env.get("code").asInt == 0 &&
                        ev.get("type").asString == "connections" &&
                        ev.getAsJsonObject("data").toString().contains(""""id":"c42"""")
                }
        }
        transport.shutdown()
    }

    @Test
    fun `probeCurrentProxyIp handles direct, global, rule MATCH, missing MATCH and outbound error`() {
        val transport = FakeTransport()
        val adapter = ConcordCoreAdapter(transport, syncTimeoutSeconds = 2L)
        val rulesJson = AtomicReference(
            """{"rules":[{"type":"DOMAIN","payload":"example.com","target":"DIRECT"},{"type":"MATCH","payload":"","target":"Proxy"}]}""",
        )
        val probeJson = AtomicReference(
            """{"url":"https://ipinfo.io/json","body":"{\"ip\":\"1.2.3.4\"}","delay":55,"chains":["Proxy"]}""",
        )
        val lastProbeProxy = AtomicReference<String?>(null)
        transport.onSend.set { session, msg ->
            val obj = JsonParser.parseString(msg).asJsonObject
            val id = obj.get("id")?.asString ?: return@set
            when (obj.get("method").asString) {
                "core.hello" -> transport.emit(session, """{"jsonrpc":"2.0","id":"$id","result":{}}""")
                "rule.list" -> transport.emit(session, """{"jsonrpc":"2.0","id":"$id","result":${rulesJson.get()}}""")
                "probe.outboundIp" -> {
                    lastProbeProxy.set(obj.getAsJsonObject("params").get("proxy").asString)
                    transport.emit(session, """{"jsonrpc":"2.0","id":"$id","result":${probeJson.get()}}""")
                }
            }
        }

        val direct = JsonParser.parseString(
            awaitReply { cb -> adapter.invokeAction("""{"id":"p1","method":"probeCurrentProxyIp","data":"direct"}""", cb) },
        ).asJsonObject
        assertEquals(0, direct.get("code").asInt)
        assertEquals("""{"ip":"1.2.3.4"}""", direct.get("data").asString)
        assertEquals("DIRECT", lastProbeProxy.get())

        val global = JsonParser.parseString(
            awaitReply { cb -> adapter.invokeAction("""{"id":"p2","method":"probeCurrentProxyIp","data":"global"}""", cb) },
        ).asJsonObject
        assertEquals(0, global.get("code").asInt)
        assertEquals("GLOBAL", lastProbeProxy.get())

        val rule = JsonParser.parseString(
            awaitReply { cb -> adapter.invokeAction("""{"id":"p3","method":"probeCurrentProxyIp","data":"rule"}""", cb) },
        ).asJsonObject
        assertEquals(0, rule.get("code").asInt)
        assertEquals("Proxy", lastProbeProxy.get())

        rulesJson.set("""{"rules":[{"type":"DOMAIN","payload":"example.com","target":"DIRECT"}]}""")
        val reject = JsonParser.parseString(
            awaitReply { cb -> adapter.invokeAction("""{"id":"p4","method":"probeCurrentProxyIp","data":"rule"}""", cb) },
        ).asJsonObject
        assertEquals(0, reject.get("code").asInt)
        assertEquals("""{"status":"REJECT"}""", reject.get("data").asString)

        probeJson.set("""{"url":"https://ipinfo.io/json","body":"","delay":-1,"chains":[],"error":"timeout"}""")
        val failed = JsonParser.parseString(
            awaitReply { cb -> adapter.invokeAction("""{"id":"p5","method":"probeCurrentProxyIp","data":"global"}""", cb) },
        ).asJsonObject
        assertEquals(0, failed.get("code").asInt)
        assertEquals("", failed.get("data").asString)

        // When rule.list itself errors, return empty string (fallback), never REJECT.
        transport.onSend.set { session, msg ->
            val obj = JsonParser.parseString(msg).asJsonObject
            val id = obj.get("id")?.asString ?: return@set
            if (obj.get("method").asString == "rule.list") {
                transport.emit(session, """{"jsonrpc":"2.0","id":"$id","error":{"code":-32000,"message":"boom"}}""")
            }
        }
        val ruleListError = JsonParser.parseString(
            awaitReply { cb -> adapter.invokeAction("""{"id":"p6","method":"probeCurrentProxyIp","data":"rule"}""", cb) },
        ).asJsonObject
        assertEquals(0, ruleListError.get("code").asInt)
        assertEquals("", ruleListError.get("data").asString)

        // Empty modeHint queries config.general for the active mode.
        val modeRef = AtomicReference("direct")
        transport.onSend.set { session, msg ->
            val obj = JsonParser.parseString(msg).asJsonObject
            val id = obj.get("id")?.asString ?: return@set
            when (obj.get("method").asString) {
                "config.general" -> {
                    val m = modeRef.get()
                    if (m == "error") {
                        transport.emit(session, """{"jsonrpc":"2.0","id":"$id","error":{"code":-32000,"message":"fail"}}""")
                    } else {
                        transport.emit(session, """{"jsonrpc":"2.0","id":"$id","result":{"mode":"$m"}}""")
                    }
                }
                "rule.list" -> transport.emit(session, """{"jsonrpc":"2.0","id":"$id","result":{"rules":[{"type":"MATCH","payload":"","target":"Auto"}]}}""")
                "probe.outboundIp" -> {
                    lastProbeProxy.set(obj.getAsJsonObject("params").get("proxy").asString)
                    transport.emit(session, """{"jsonrpc":"2.0","id":"$id","result":{"url":"https://ipinfo.io/json","body":"{\"ip\":\"5.6.7.8\"}","delay":12,"chains":["Auto"]}}""")
                }
            }
        }
        val emptyDirect = JsonParser.parseString(
            awaitReply { cb -> adapter.invokeAction("""{"id":"p7","method":"probeCurrentProxyIp","data":""}""", cb) },
        ).asJsonObject
        assertEquals(0, emptyDirect.get("code").asInt)
        assertEquals("DIRECT", lastProbeProxy.get())

        modeRef.set("rule")
        val emptyRule = JsonParser.parseString(
            awaitReply { cb -> adapter.invokeAction("""{"id":"p8","method":"probeCurrentProxyIp","data":""}""", cb) },
        ).asJsonObject
        assertEquals(0, emptyRule.get("code").asInt)
        assertEquals("Auto", lastProbeProxy.get())

        modeRef.set("error")
        val emptyErr = JsonParser.parseString(
            awaitReply { cb -> adapter.invokeAction("""{"id":"p9","method":"probeCurrentProxyIp","data":""}""", cb) },
        ).asJsonObject
        assertEquals(0, emptyErr.get("code").asInt)
        assertEquals("", emptyErr.get("data").asString)

        // Malformed rule.list result (rules is an object, not an array) must still invoke callback with "".
        transport.onSend.set { session, msg ->
            val obj = JsonParser.parseString(msg).asJsonObject
            val id = obj.get("id")?.asString ?: return@set
            if (obj.get("method").asString == "rule.list") {
                transport.emit(session, """{"jsonrpc":"2.0","id":"$id","result":{"rules":{}}}""")
            }
        }
        val badRules = JsonParser.parseString(
            awaitReply { cb -> adapter.invokeAction("""{"id":"p10","method":"probeCurrentProxyIp","data":"rule"}""", cb) },
        ).asJsonObject
        assertEquals(0, badRules.get("code").asInt)
        assertEquals("", badRules.get("data").asString)
        transport.shutdown()
    }

    @Test
    fun `dns_watch buffers up to 500 entries, formats ISO time and supports clearDnsQueries`() {
        val transport = FakeTransport()
        val adapter = ConcordCoreAdapter(transport, syncTimeoutSeconds = 2L)
        transport.onSend.set { session, msg ->
            val obj = JsonParser.parseString(msg).asJsonObject
            val id = obj.get("id")?.asString ?: return@set
            when (obj.get("method").asString) {
                "core.hello", "core.init", "config.apply", "engine.start" ->
                    transport.emit(session, """{"jsonrpc":"2.0","id":"$id","result":{}}""")
                "traffic.watch" -> transport.emit(session, """{"jsonrpc":"2.0","id":"$id","result":{"sub":1}}""")
                "dns.watch" -> transport.emit(session, """{"jsonrpc":"2.0","id":"$id","result":{"sub":9}}""")
            }
        }

        val quickReply = awaitReply { cb ->
            adapter.quickSetup("""{"home-dir":"/tmp","version":37}""", """{"generation":1,"payload":{}}""", cb)
        }
        assertEquals("", quickReply)
        waitUntil { transport.sent.any { it.contains(""""method":"dns.watch"""") } }
        Thread.sleep(20)

        for (i in 1..505) {
            transport.emit(
                1L,
                """{"jsonrpc":"2.0","method":"$/event","params":{"sub":9,"seq":$i,"data":[{"domain":"h$i.example","type":"A","answers":["1.1.1.1"],"rcode":"NOERROR","delay":$i,"time":1700000000000}]}}""",
            )
        }
        waitUntil {
            val raw = awaitReply { cb -> adapter.invokeAction("""{"id":"dq","method":"getDnsQueries","data":""}""", cb) }
            val arr = JsonParser.parseString(JsonParser.parseString(raw).asJsonObject.get("data").asString).asJsonArray
            arr.size() == 500 &&
                arr[0].asJsonObject.get("domain").asString == "h505.example" &&
                transport.sent.count { it.contains(""""method":"$/credit"""") } >= 505
        }
        val listRaw = awaitReply { cb -> adapter.invokeAction("""{"id":"dq2","method":"getDnsQueries","data":""}""", cb) }
        val arr = JsonParser.parseString(JsonParser.parseString(listRaw).asJsonObject.get("data").asString).asJsonArray
        assertEquals(500, arr.size())
        assertEquals("h505.example", arr[0].asJsonObject.get("domain").asString)
        assertEquals("h6.example", arr[499].asJsonObject.get("domain").asString)
        assertEquals("2023-11-14T22:13:20Z", arr[0].asJsonObject.get("time").asString)

        val clearRaw = awaitReply { cb -> adapter.invokeAction("""{"id":"dc","method":"clearDnsQueries","data":""}""", cb) }
        assertTrue(JsonParser.parseString(clearRaw).asJsonObject.get("data").asBoolean)
        val afterClear = awaitReply { cb -> adapter.invokeAction("""{"id":"dq3","method":"getDnsQueries","data":""}""", cb) }
        assertEquals("[]", JsonParser.parseString(afterClear).asJsonObject.get("data").asString)
        transport.shutdown()
    }

    @Test
    fun `forwardHostLog returns true for valid and malformed payloads`() {
        val transport = FakeTransport()
        val adapter = ConcordCoreAdapter(transport, syncTimeoutSeconds = 2L)
        val ok = JsonParser.parseString(
            awaitReply { cb ->
                adapter.invokeAction("""{"id":"fl1","method":"forwardHostLog","data":"{\"level\":1,\"tag\":\"Vpn\",\"payload\":\"hello\"}"}""", cb)
            },
        ).asJsonObject
        assertEquals(0, ok.get("code").asInt)
        assertTrue(ok.get("data").asBoolean)

        val malformed = JsonParser.parseString(
            awaitReply { cb -> adapter.invokeAction("""{"id":"fl2","method":"forwardHostLog","data":"not-json"}""", cb) },
        ).asJsonObject
        assertEquals(0, malformed.get("code").asInt)
        assertTrue(malformed.get("data").asBoolean)
        transport.shutdown()
    }

    @Test
    fun `deleteFile removes existing file and succeeds cleanly when missing`() {
        val transport = FakeTransport()
        val adapter = ConcordCoreAdapter(transport, syncTimeoutSeconds = 2L)
        val tmp = java.io.File.createTempFile("flint-del-test", ".tmp")
        assertTrue(tmp.exists())

        val del = JsonParser.parseString(
            awaitReply { cb -> adapter.invokeAction("""{"id":"d1","method":"deleteFile","data":"${tmp.absolutePath}"}""", cb) },
        ).asJsonObject
        assertEquals(0, del.get("code").asInt)
        assertEquals("", del.get("data").asString)
        assertFalse(tmp.exists())

        val missing = JsonParser.parseString(
            awaitReply { cb -> adapter.invokeAction("""{"id":"d2","method":"deleteFile","data":"${tmp.absolutePath}"}""", cb) },
        ).asJsonObject
        assertEquals(0, missing.get("code").asInt)
        assertEquals("", missing.get("data").asString)
        transport.shutdown()
    }

    @Test
    fun fenceConfigCallsCoreRpcAndSyncsAppliedGeneration() {
        val transport = FakeTransport()
        val adapter = ConcordCoreAdapter(transport, syncTimeoutSeconds = 2L)
        val seenMethods = mutableListOf<String>()
        transport.onSend.set { sessionId, json ->
            val obj = JsonParser.parseString(json).asJsonObject
            val id = obj.get("id").asString
            val method = obj.get("method").asString
            seenMethods.add(method)
            if (method == "config.fence") {
                val gen = obj.getAsJsonObject("params").get("generation").asLong
                transport.emit(
                    sessionId,
                    """{"jsonrpc":"2.0","id":"$id","result":{"applied":3,"fenced":$gen}}""",
                )
            } else {
                transport.emit(sessionId, """{"jsonrpc":"2.0","id":"$id","result":{}}""")
            }
        }
        adapter.load("/tmp/fake")

        val reply = JsonParser.parseString(
            awaitReply { cb -> adapter.invokeAction("""{"id":"f1","method":"fenceConfig","data":{"generation":5}}""", cb) },
        ).asJsonObject
        assertEquals(0, reply.get("code").asInt)
        assertEquals(3L, reply.getAsJsonObject("data").get("applied").asLong)
        assertTrue("config.fence must be sent to concord", seenMethods.contains("config.fence"))
        transport.shutdown()
    }

    @Test
    fun earlyTrafficEventBeforeSubIdReturnsCreditSoStreamDoesNotStall() {
        val transport = FakeTransport()
        val adapter = ConcordCoreAdapter(transport, syncTimeoutSeconds = 2L)
        val credits = mutableListOf<Long>()
        transport.onSend.set { sessionId, json ->
            val obj = JsonParser.parseString(json).asJsonObject
            val method = obj.get("method").asString
            if (method == "\$/credit") {
                credits.add(obj.getAsJsonObject("params").get("sub").asLong)
                return@set
            }
            val id = obj.get("id")?.asString ?: return@set
            if (method == "core.hello") {
                transport.emit(sessionId, """{"jsonrpc":"2.0","id":"$id","result":{}}""")
            }
        }
        adapter.load("/tmp/fake")

        // Simulate an event arriving before onRawResponse stores its sub id.
        transport.emit(
            1L,
            """{"jsonrpc":"2.0","method":"$/event","params":{"sub":99,"seq":1,"data":[{"up":1,"down":2}]}}""",
        )
        waitUntil { credits.contains(99L) }
        assertTrue("unmatched non-delay event must replenish credit", credits.contains(99L))
        transport.shutdown()
    }
}

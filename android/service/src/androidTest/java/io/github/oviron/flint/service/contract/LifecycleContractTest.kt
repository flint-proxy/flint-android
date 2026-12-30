package io.github.oviron.flint.service.contract

import com.google.gson.JsonNull
import com.google.gson.JsonPrimitive
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runners.MethodSorters

/** What happens before, around and after `initClash`. In order: a process starts once. */
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class LifecycleContractTest {
    private val rig = CoreRig

    @Test
    fun a_before_init_nothing_runs_and_nothing_crashes() {
        rig.core
        assertFalse(rig.call("getIsInit").flag)
        assertNotEquals("", rig.apply(net.config()))
        assertNotEquals("", rig.call("updateConfig", rig.params("mode" to "direct")).text)
        assertEquals("[]", rig.call("queryExternalProviders").text)
        assertTrue(rig.call("getTraffic").parsed.isJsonObject)
        assertTrue(rig.call("getConnections").parsed.isJsonObject)
        assertTrue(rig.core.skippedNodes().isEmpty())
        rig.core.stopTun()
        rig.core.updateDns("1.1.1.1")
        rig.core.networkChanged()
        rig.core.forceGc()
    }

    @Test
    fun b_init_is_answered_and_may_come_twice() {
        rig.init()
        assertTrue(rig.call("getIsInit").flag)
        rig.init()
        assertTrue(rig.call("getIsInit").flag)
    }

    @Test
    fun c_before_a_config_there_are_no_groups_and_a_patch_is_refused() {
        assertNotEquals("", rig.call("updateConfig", rig.params("mode" to "direct")).text)
        assertEquals("[]", rig.call("queryExternalProviders").text)
        val why = rig.core.startTun(-1, NoBridge, "FlClash", "gvisor", "172.19.0.1/30", "172.19.0.2", 1400)
        assertFalse("a tunnel without a config must say why", why.isNullOrEmpty())
    }

    @Test
    fun c_quick_setup_alone_opens_the_port() {
        // A start without the app checks the port right after it.
        java.io.File(rig.home, "config.yaml").writeText(net.config())
        val init = rig.params("home-dir" to rig.home.path, "version" to 34)
        assertEquals("", quick(init, rig.params("selected-map" to emptyMap<String, String>(), "test-url" to "", "generation" to rig.nextGeneration())))
        assertTrue("closed", open(net.port))
        assertTrue(rig.call("stopListener").flag)
        rig.until("the port closed") { !open(net.port) }
    }

    @Test
    fun d_a_stopped_core_takes_a_config_and_opens_nothing() {
        rig.mustApply(net.config())
        Thread.sleep(300)
        assertFalse(open(net.port))
        assertTrue(rig.call("startListener").flag)
        rig.until("the port") { open(net.port) }
        assertTrue(rig.call("stopListener").flag)
        rig.until("the port closed") { !open(net.port) }
    }

    @Test
    fun d_envelopes_survive_what_the_app_never_sends() {
        for (broken in listOf("", "{", "[]", "null", "42", """{"method":5}""")) {
            val answers = CopyOnWriteArrayList<String?>()
            rig.core.invokeAction(broken) { answers.add(it) }
            rig.until("an answer to '$broken'") { answers.isNotEmpty() }
            Thread.sleep(100)
            assertEquals("$broken: $answers", 1, answers.size)
            assertEquals(-1, Reply(answers.single()!!).code)
        }
        for (method in listOf("setupConfig", "changeProxy", "testDelay", "validateConfig", "getExternalProvider")) {
            for (data in listOf(JsonNull.INSTANCE, JsonPrimitive(7), JsonPrimitive("{"), JsonPrimitive(""))) {
                val reply = rig.call(method, data)
                val quiet = method == "getExternalProvider" && reply.text.isEmpty()
                assertTrue("$method of $data: ${reply.raw}", quiet || reply.code != 0 || reply.text.isNotEmpty())
            }
        }
        assertEquals(-1, rig.call("noSuchAction").code)
        assertTrue(rig.call("getIsInit").flag)
    }

    @Test
    fun e_an_id_comes_back_as_it_was() {
        for (id in listOf("getIsInit#1", "с кириллицей 🇳🇱", "quote\"and\\slash", "a".repeat(5000))) {
            val reply = Reply(rig.raw(rig.action("getIsInit", JsonNull.INSTANCE, id)))
            assertEquals(id, reply.json.get("id").asString)
        }
    }

    @Test
    fun f_calls_at_once_are_each_answered_once() {
        rig.mustApply(net.config())
        val methods = listOf("getProxies", "getTraffic", "getIsInit", "getMemory", "getConnections", "queryExternalProviders")
        val all = CountDownLatch(300)
        val answers = java.util.concurrent.atomic.AtomicIntegerArray(300)
        repeat(300) { i ->
            val method = methods[i % methods.size]
            // Half of them under one id: each is answered all the same.
            val id = if (i % 2 == 0) "same" else "many#$i"
            rig.core.invokeAction(rig.action(method, JsonNull.INSTANCE, id)) {
                val reply = Reply(it!!)
                if (reply.json.get("id").asString == id && reply.json.get("method").asString == method) {
                    answers.incrementAndGet(i)
                }
                all.countDown()
            }
        }
        assertTrue("${300 - all.count} of 300", all.await(30, TimeUnit.SECONDS))
        Thread.sleep(300)
        assertEquals(List(300) { 1 }, List(300) { answers.get(it) })
    }

    @Test
    fun g_after_shutdown_the_core_starts_again() {
        assertTrue(rig.call("startListener").flag)
        rig.until("the port") { open(net.port) }
        assertTrue(rig.call("stopListener").flag)
        rig.until("the port closed") { !open(net.port) }
        // The app stops a core this way before it loads the config anew.
        assertTrue(rig.call("closeAllConnections").flag)
        rig.init()
        rig.mustApply(net.config())
        assertTrue(rig.call("startListener").flag)
        rig.until("the port again") { open(net.port) }
        assertTrue(rig.call("stopListener").flag)
    }

    @Test
    fun h_a_quick_setup_that_cannot_be_read_says_so() {
        val init = rig.params("home-dir" to rig.home.path, "version" to 34)
        val setup = rig.params("selected-map" to emptyMap<String, String>(), "test-url" to "")
        for ((first, second) in listOf("{" to setup, init to "{", init to rig.params("generation" to "7"))) {
            assertNotEquals("$first $second", "", quick(first, second))
        }
        assertEquals("slow or fast goes on", 2, rig.group("PROXY").getAsJsonArray("all").count { it.asString in setOf("fast", "slow") })
    }

    @Test
    fun h_a_stop_right_after_a_quick_setup_holds() {
        java.io.File(rig.home, "config.yaml").writeText(net.config())
        val init = rig.params("home-dir" to rig.home.path, "version" to 34)
        val setup = rig.params("selected-map" to emptyMap<String, String>(), "test-url" to "", "generation" to rig.nextGeneration())
        val done = CountDownLatch(1)
        rig.core.quickSetup(init, setup) { done.countDown() }
        assertTrue(done.await(30, TimeUnit.SECONDS))
        assertTrue(rig.call("stopListener").flag)
        Thread.sleep(500)
        assertFalse(open(net.port))
    }

    @Test
    fun h_quick_setup_answers_nothing_or_why_not() {
        val generation = rig.nextGeneration()
        java.io.File(rig.home, "config.yaml").writeText(net.config())
        val init = rig.params("home-dir" to rig.home.path, "version" to 34)
        assertEquals("", quick(init, rig.params("selected-map" to mapOf("PROXY" to "slow"), "test-url" to "", "generation" to generation)))
        assertEquals("slow", rig.group("PROXY").get("now").asString)
        val stale = quick(init, rig.params("selected-map" to emptyMap<String, String>(), "test-url" to "", "generation" to generation))
        assertNotEquals("", stale)
        java.io.File(rig.home, "config.yaml").writeText("proxies: [")
        val broken = quick(init, rig.params("selected-map" to emptyMap<String, String>(), "test-url" to "", "generation" to rig.nextGeneration()))
        assertNotEquals("", broken)
        assertEquals("what ran goes on", "slow", rig.group("PROXY").get("now").asString)
    }

    private fun quick(init: String, setup: String): String {
        val done = CountDownLatch(1)
        val answers = CopyOnWriteArrayList<String?>()
        rig.core.quickSetup(init, setup) {
            answers.add(it)
            done.countDown()
        }
        assertTrue(done.await(60, TimeUnit.SECONDS))
        Thread.sleep(100)
        assertEquals(1, answers.size)
        return answers.first().orEmpty()
    }

    companion object {
        private val net by lazy { Net() }
    }
}

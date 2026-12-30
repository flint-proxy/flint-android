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
            Thread.sleep(150)
            assertTrue("$broken: ${answers.size} answers", answers.size <= 1)
        }
        for (method in listOf("setupConfig", "changeProxy", "testDelay", "validateConfig", "getExternalProvider")) {
            for (data in listOf(JsonNull.INSTANCE, JsonPrimitive(7), JsonPrimitive("{"), JsonPrimitive(""))) {
                rig.call(method, data)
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
        val answers = java.util.concurrent.ConcurrentHashMap<String, Int>()
        repeat(300) { i ->
            val method = methods[i % methods.size]
            rig.core.invokeAction(rig.action(method, JsonNull.INSTANCE, "many#$i")) {
                answers.merge(Reply(it!!).json.get("id").asString, 1, Int::plus)
                all.countDown()
            }
        }
        assertTrue("${answers.size} of 300", all.await(30, TimeUnit.SECONDS))
        Thread.sleep(300)
        assertEquals(300, answers.size)
        assertTrue(answers.values.all { it == 1 })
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

package io.github.oviron.flint.service.contract

import java.io.File
import io.github.oviron.flint.common.staleBound
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test

class ConfigContractTest {
    private val rig = CoreRig

    @Before
    fun setUp() = rig.mustApply(net.config())

    private fun file(name: String, text: String) = File(rig.home, name).apply { writeText(text) }.path

    private fun validate(text: String) = rig.call("validateConfig", file("candidate.yaml", text)).text

    @Test
    fun a_good_profile_is_taken() {
        assertEquals("", validate(net.config()))
        assertEquals("", validate("proxies: []\n"))
        assertEquals("", validate("# only a comment\nmode: rule\n"))
    }

    @Test
    fun a_broken_profile_is_refused_with_words() {
        for (text in listOf("proxies: [", "a: b: c", "just words", "- a\n- list\n", "proxies: 5\n")) {
            assertNotEquals("taken: $text", "", validate(text))
        }
        assertNotEquals("", rig.call("validateConfig", File(rig.home, "nowhere.yaml").path).text)
    }

    @Test
    fun a_filter_is_checked_as_a_start_would() {
        for (good in listOf("", "NL|DE", "(?i)нидерланды", "^(?!.*(ru|cn)).*$", "🇳🇱", "NL`DE")) {
            assertEquals(good, "", rig.call("validateFilter", good).text)
        }
        for (bad in listOf("(", "[a", "*", "NL`(")) {
            assertNotEquals("taken: $bad", "", rig.call("validateFilter", bad).text)
        }
    }

    @Test
    fun a_profile_is_read_with_the_keys_the_editor_knows() {
        val reply = rig.call("getConfig", file("read.yaml", net.config(general = "global-client-fingerprint: chrome")))
        assertEquals(0, reply.code)
        val config = reply.data.asJsonObject
        assertEquals(net.port, config.get("mixed-port").asInt)
        assertEquals("rule", config.get("mode").asString)
        assertEquals(listOf("fast", "slow", "dead", EMOJI), config.getAsJsonArray("proxies").map { it.asJsonObject.get("name").asString })
        assertEquals(listOf("PROXY", "AUTO", "FALL", "BAL"), config.getAsJsonArray("proxy-groups").map { it.asJsonObject.get("name").asString })
        // The app reads `rule`.
        assertEquals(
            listOf("DOMAIN,direct.test,DIRECT", "DOMAIN,blocked.test,REJECT", "MATCH,PROXY"),
            config.getAsJsonArray("rule").map { it.asString },
        )
        val socks = config.getAsJsonArray("proxies")[0].asJsonObject
        assertEquals("socks5", socks.get("type").asString)
        assertEquals(net.fast.port, socks.get("port").asInt)
        assertTrue(config.getAsJsonObject("dns").get("enable").asBoolean)
    }

    @Test
    fun a_missing_or_broken_profile_is_an_error_of_reading() {
        for (path in listOf(File(rig.home, "nowhere.yaml").path, file("bad.yaml", "proxies: ["))) {
            val reply = rig.call("getConfig", path)
            assertEquals(-1, reply.code)
            assertNotEquals("", reply.text)
        }
    }

    @Test
    fun a_config_that_cannot_run_leaves_the_old_one() {
        val refused = listOf(
            "proxies: [",
            net.config(rules = listOf("MATCH,NOWHERE")),
            net.config(groups = "- {name: PROXY, type: select, proxies: [nobody]}"),
            net.config(groups = "- {name: A, type: select, proxies: [B]}\n- {name: B, type: select, proxies: [A]}", rules = listOf("MATCH,A")),
            net.config(proxies = "- {name: fast, type: socks5, server: 127.0.0.1, port: 1}"),
            net.config(rules = listOf("NO-SUCH-RULE,x,DIRECT", "MATCH,PROXY")),
        )
        for (config in refused) {
            assertNotEquals("taken:\n$config", "", rig.apply(config))
            assertEquals("fast", rig.group("PROXY").get("now").asString)
        }
    }

    @Test
    fun the_config_file_gone_is_an_error() {
        File(rig.home, "config.yaml").delete()
        val params = rig.params("selected-map" to emptyMap<String, String>(), "test-url" to "", "generation" to rig.nextGeneration())
        assertNotEquals("", rig.call("setupConfig", params).text)
        assertEquals("fast", rig.group("PROXY").get("now").asString)
    }

    @Test
    fun selections_come_with_the_config() {
        rig.mustApply(net.config(), mapOf("PROXY" to EMOJI))
        assertEquals(EMOJI, rig.group("PROXY").get("now").asString)
        // A name the profile no longer has, and a group it no longer has.
        rig.mustApply(net.config(), mapOf("PROXY" to "gone", "NOGROUP" to "fast"))
        assertEquals("fast", rig.group("PROXY").get("now").asString)
        rig.mustApply(net.config(), mapOf("AUTO" to "slow"))
        assertEquals("slow", rig.group("AUTO").get("now").asString)
        assertEquals("slow", rig.group("AUTO").get("fixed").asString)
    }

    @Test
    fun an_older_config_never_replaces_a_newer_one() {
        val newer = rig.nextGeneration() + 10
        assertEquals("", rig.apply(net.config(), mapOf("PROXY" to "slow"), generation = newer))
        for (stale in listOf(newer, newer - 5)) {
            assertNotEquals("", rig.apply(net.config(), mapOf("PROXY" to "dead"), generation = stale))
            assertEquals("slow", rig.group("PROXY").get("now").asString)
        }
        repeat(11) { rig.nextGeneration() }
    }

    @Test
    fun a_fence_tells_what_runs_and_keeps_the_late_one_out() {
        val runs = rig.nextGeneration()
        assertEquals("", rig.apply(net.config(), mapOf("PROXY" to "slow"), generation = runs))
        val lost = rig.nextGeneration()
        val next = rig.nextGeneration()
        val fence = rig.call("fenceConfig", rig.params("generation" to next))
        assertEquals(0, fence.code)
        assertEquals(runs, fence.data.asJsonObject.get("applied").asLong)
        val late = rig.apply(net.config(), mapOf("PROXY" to "dead"), generation = lost)
        // The app reads the bound out of the words, to ask again above it.
        assertEquals(next, staleBound(late))
        assertEquals("slow", rig.group("PROXY").get("now").asString)
        assertEquals("", rig.apply(net.config(), mapOf("PROXY" to "fast"), generation = next))
        assertEquals(next, staleBound(rig.apply(net.config(), generation = next)))
        assertEquals("a fence never goes back", next, rig.call("fenceConfig", rig.params("generation" to lost)).data.asJsonObject.get("applied").asLong)
        assertEquals(-1, rig.call("fenceConfig", "{}").code)
        assertEquals("a bound below the fence is the fence", next + 5, run {
            rig.call("fenceConfig", rig.params("generation" to next + 5))
            staleBound(rig.apply(net.config(), generation = runs))
        })
        repeat(5) { rig.nextGeneration() }
    }

    @Test
    fun a_refused_config_does_not_use_up_its_number() {
        val before = rig.nextGeneration()
        assertEquals("", rig.apply(net.config(), generation = before))
        assertNotEquals("", rig.apply("proxies: [", generation = rig.nextGeneration()))
        val fence = rig.call("fenceConfig", rig.params("generation" to rig.nextGeneration()))
        assertEquals(before, fence.data.asJsonObject.get("applied").asLong)
        assertEquals("", rig.apply(net.config()))
    }

    @Test
    fun a_config_without_a_number_is_taken() {
        assertEquals("", rig.apply(net.config(), mapOf("PROXY" to "slow"), generation = null))
        assertEquals("slow", rig.group("PROXY").get("now").asString)
    }

    @Test
    fun a_patch_changes_the_mode_and_the_port_while_it_runs() {
        assertTrue(rig.call("startListener").flag)
        try {
            rig.until("the port") { open(net.port) }
            val other = freePort()
            val patch = { mode: String, port: Int ->
                rig.call(
                    "updateConfig",
                    rig.params(
                        "tun" to mapOf("enable" to false, "device" to "FlClash", "stack" to "gvisor", "auto-route" to false),
                        "mixed-port" to port, "allow-lan" to false, "find-process-mode" to "off", "mode" to mode,
                        "log-level" to "debug", "ipv6" to false, "tcp-concurrent" to true, "generation" to rig.nextGeneration(),
                    ),
                ).text
            }
            assertEquals("", patch("direct", other))
            rig.until("the new port") { open(other) && !open(net.port) }
            assertTrue(viaProxy(other, "/generate_204", "127.0.0.1:${site.port}").contains("204"))
            assertTrue("direct went by a server", net.fast.targets.none { it.endsWith(":${site.port}") })
            assertEquals("", patch("global", other))
            assertEquals("", patch("rule", net.port))
            rig.until("the old port") { open(net.port) && !open(other) }
            assertTrue(viaProxy(net.port, "/generate_204", "site.test:${site.port}").contains("204"))
            assertTrue(net.fast.targets.any { it == "site.test:${site.port}" })
        } finally {
            rig.call("stopListener")
        }
    }

    @Test
    fun a_patch_that_makes_no_sense_changes_nothing() {
        assertNotEquals("", rig.call("updateConfig", "{").text)
        assertEquals("fast", rig.group("PROXY").get("now").asString)
    }

    companion object {
        private lateinit var net: Net

        // Apart from the site the groups test by.
        private val site = HttpServer()

        @BeforeClass
        @JvmStatic
        fun start() {
            net = Net()
            CoreRig.init()
        }

        @AfterClass
        @JvmStatic
        fun stop() {
            net.close()
            site.close()
        }
    }
}

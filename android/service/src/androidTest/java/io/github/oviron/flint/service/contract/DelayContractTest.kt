package io.github.oviron.flint.service.contract

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test

class DelayContractTest {
    private val rig = CoreRig

    @Before
    fun setUp() {
        rig.mustApply(net.config())
        rig.events.clear()
    }

    private fun delay(name: String, url: String = net.probe, timeout: Int = 5000): Int {
        val data = rig.call("testDelay", rig.params("proxy-name" to name, "test-url" to url, "timeout" to timeout)).data
        assertTrue("$data is no number", data.isJsonPrimitive && data.asJsonPrimitive.isNumber)
        return data.asInt
    }

    private fun groups(vararg names: String, url: String = net.probe): Map<String, Int> {
        val reply = rig.call("testGroups", rig.params("group-names" to names.toList(), "test-url" to url, "timeout" to 5000), 40)
        return measured(reply.parsed.asJsonArray.map { it.asJsonObject })
    }

    private fun measured(items: List<JsonObject>) = items.associate { it.get("name").asString to it.get("value").asInt }

    @Test
    fun a_live_server_has_a_delay_and_the_rest_have_minus_one() {
        assertTrue(delay("fast") in 1..3000)
        assertTrue(delay("slow") >= 400)
        assertTrue(delay(EMOJI) > 0)
        assertTrue(delay("DIRECT") > 0)
        assertEquals(-1, delay("dead"))
        assertEquals(-1, delay("REJECT"))
        assertEquals(-1, delay("nobody"))
        assertEquals(-1, delay("fast", url = "http://127.0.0.1:1/x"))
        assertEquals(-1, delay("slow", timeout = 100))
    }

    @Test
    fun a_group_is_measured_by_what_it_picked() {
        assertTrue(delay("PROXY") in 1..3000)
        rig.call("changeProxy", rig.params("group-name" to "PROXY", "proxy-name" to "dead"))
        assertEquals(-1, delay("PROXY"))
    }

    @Test
    fun any_answer_of_the_site_counts_as_alive() {
        assertTrue(delay("fast", url = "${net.http.url}/missing") > 0)
    }

    @Test
    fun a_group_test_measures_each_member_and_tells_of_each() {
        val result = groups("PROXY")
        for (name in listOf("fast", "slow", EMOJI, "DIRECT")) assertTrue("$name: $result", (result[name] ?: -1) > 0)
        assertEquals("$result", -1, result["dead"])
        rig.until("the events") { delays().keys.containsAll(listOf("fast", "slow", "dead", EMOJI)) }
        val told = delays()
        assertEquals(-1, told["dead"])
        assertTrue(told.getValue("fast") > 0)
    }

    private fun delays(): Map<String, Int> = measured(
        rig.events.map { it.getAsJsonObject("data") }
            .filter { it.get("type").asString == "groupDelay" }
            .flatMap { event -> event.getAsJsonArray("data").map { it.asJsonObject } },
    )

    @Test
    fun an_event_has_the_envelope_the_app_reads() {
        groups("PROXY")
        rig.until("an event") { delays().isNotEmpty() }
        val event = rig.events.first { it.getAsJsonObject("data").get("type").asString == "groupDelay" }
        assertEquals("message", event.get("method").asString)
        val item = event.getAsJsonObject("data").getAsJsonArray("data")[0].asJsonObject
        assertEquals(net.probe, item.get("url").asString)
    }

    @Test
    fun an_automatic_group_moves_to_the_fastest() {
        rig.call("changeProxy", rig.params("group-name" to "AUTO", "proxy-name" to ""))
        val result = groups("AUTO")
        assertTrue("$result", result.getValue("fast") > 0)
        assertEquals("fast", rig.group("AUTO").get("now").asString)
        rig.until("fallback leaves the dead one") {
            groups("FALL")
            rig.group("FALL").get("now").asString == "fast"
        }
    }

    @Test
    fun a_pinned_group_stays_where_it_is() {
        rig.call("changeProxy", rig.params("group-name" to "AUTO", "proxy-name" to "slow"))
        groups("AUTO")
        assertEquals("slow", rig.group("AUTO").get("now").asString)
        rig.call("changeProxy", rig.params("group-name" to "AUTO", "proxy-name" to ""))
    }

    @Test
    fun groups_that_are_not_there_are_no_error() {
        assertEquals(emptyMap<String, Int>(), groups("NOGROUP"))
        assertEquals(emptyMap<String, Int>(), groups())
        assertTrue(groups("NOGROUP", "AUTO").getValue("fast") > 0)
    }

    @Test
    fun a_group_with_a_url_of_its_own_is_measured_by_it() {
        net.http.page("/own", "ok")
        rig.mustApply(net.config(groups = "- {name: PROXY, type: url-test, proxies: [fast, slow], url: '${net.http.url}/own', interval: 3600}"))
        net.http.asked.clear()
        val reply = rig.call("testGroups", rig.params("group-names" to listOf("PROXY"), "test-url" to net.probe, "timeout" to 5000), 40)
        val urls = JsonParser.parseString(reply.text).asJsonArray.map { it.asJsonObject.get("url").asString }.toSet()
        assertEquals(setOf("${net.http.url}/own"), urls)
        assertTrue("/own" in net.http.asked)
    }

    /** The delay the app shows for [name]: of the server it leads to, at the URL of the last group on the way, or [outer]. */
    private fun shown(name: String, outer: String, measured: Map<Pair<String, String>, Int>): Int? {
        val proxies = rig.proxies()
        var (at, url) = name to outer
        while (true) {
            val group = proxies.getAsJsonObject(at)
            val now = group?.get("now")?.asString.orEmpty()
            // Only what a group leads to has the URL of that group.
            if (now.isEmpty()) return measured[at to url]
            url = group.get("testUrl")?.asString.orEmpty().ifEmpty { net.probe }
            at = now
        }
    }

    @Test
    fun groups_inside_groups_have_the_delay_of_the_server_they_lead_to() {
        net.http.page("/nested", "", status = 204)
        val own = "url: '${net.http.url}/nested', interval: 300, lazy: true"
        rig.mustApply(
            net.config(
                groups = """
                    - {name: PROXY, type: select, proxies: [MAIN, BAL, NORTH, SOUTH, PLAIN], $own}
                    - {name: MAIN, type: fallback, proxies: [NORTH, SOUTH], $own, timeout: 3000}
                    - {name: NORTH, type: url-test, proxies: [slow, fast], $own}
                    - {name: SOUTH, type: url-test, proxies: ["$EMOJI", dead], $own}
                    - {name: BAL, type: load-balance, proxies: [fast, slow], $own}
                    - {name: PLAIN, type: select, proxies: [fast]}
                """,
            ),
        )
        for (asked in listOf(listOf("PROXY"), listOf("PROXY", "MAIN", "NORTH", "SOUTH", "BAL", "PLAIN"))) {
            rig.events.clear()
            val params = rig.params("group-names" to asked, "test-url" to net.probe, "timeout" to 5000)
            val items = rig.call("testGroups", params, 40).parsed.asJsonArray.map { it.asJsonObject }
            val result = items.associate { (it.get("name").asString to it.get("url").asString) to it.get("value").asInt }
            for (name in listOf("PROXY", "MAIN", "NORTH", "SOUTH", "BAL", "PLAIN")) {
                assertTrue("$asked, $name: $result", (shown(name, "${net.http.url}/nested", result) ?: -1) > 0)
            }
            assertEquals("$asked: $result", -1, result["dead" to "${net.http.url}/nested"])
            rig.until("the events") { delays().keys.containsAll(listOf("fast", "slow", "dead", EMOJI)) }
        }
    }

    companion object {
        private lateinit var net: Net

        @BeforeClass
        @JvmStatic
        fun start() {
            net = Net()
            CoreRig.init()
        }

        @AfterClass
        @JvmStatic
        fun stop() = net.close()
    }
}

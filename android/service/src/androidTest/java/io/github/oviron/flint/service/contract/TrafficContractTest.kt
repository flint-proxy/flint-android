package io.github.oviron.flint.service.contract

import com.google.gson.JsonObject
import java.net.Socket
import java.net.SocketException
import java.time.OffsetDateTime
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test

/** Connections, their counters, the port and who may use it. */
class TrafficContractTest {
    private val rig = CoreRig
    private val opened = mutableListOf<Socket>()

    @Before
    fun setUp() {
        rig.mustApply(net.config())
        assertTrue(rig.call("startListener").flag)
        rig.until("the port") { open(net.port) }
        rig.call("closeAllConnections")
        rig.until("no connections") { connections().isEmpty() }
        rig.events.clear()
        net.fast.targets.clear()
    }

    @After
    fun tearDown() {
        opened.forEach { runCatching { it.close() } }
        rig.call("unsubscribeConnections")
        rig.call("stopListener")
    }

    private fun connections(): List<JsonObject> =
        rig.call("getConnections").parsed.asJsonObject.items("connections")

    private fun hold(host: String): JsonObject {
        val socket = tunnel(net.port, host, net.hold.port).also(opened::add)
        socket.getOutputStream().write(7)
        assertEquals(7, socket.getInputStream().read())
        lateinit var found: JsonObject
        rig.until("the connection to $host") {
            connections().firstOrNull { it.getAsJsonObject("metadata").get("host").asString == host }?.also { found = it } != null
        }
        return found
    }

    @Test
    fun a_connection_has_what_the_screen_shows() {
        val one = hold("site.test")
        val meta = one.getAsJsonObject("metadata")
        assertEquals("tcp", meta.get("network").asString)
        assertEquals("site.test", meta.get("host").asString)
        assertEquals("127.0.0.1", meta.get("sourceIP").asString)
        assertTrue(meta.get("sourcePort").asString.toInt() > 0)
        assertEquals("${net.hold.port}", meta.get("destinationPort").asString)
        assertTrue(meta.get("type").asString, meta.get("type").asString in setOf("HTTP", "HTTPS", "Mixed"))
        // From the server to the group.
        assertEquals(listOf("fast", "PROXY"), one.getAsJsonArray("chains").map { it.asString })
        assertEquals("Match", one.get("rule").asString)
        assertEquals("", one.get("rulePayload").asString)
        assertTrue(one.get("id").asString.isNotEmpty())
        assertTrue(meta.get("dnsMode").asString, meta.get("dnsMode").asString in setOf("normal", "fake-ip", "redir-host", "hosts"))
        val age = System.currentTimeMillis() - OffsetDateTime.parse(one.get("start").asString).toInstant().toEpochMilli()
        assertTrue("$age ms", age in -1_000..20_000)
    }

    @Test
    fun a_connection_counts_its_bytes() {
        hold("site.test")
        opened.last().getOutputStream().write(ByteArray(20_000))
        val input = opened.last().getInputStream()
        var left = 20_000
        while (left > 0) left -= input.read(ByteArray(left)).also { assertTrue("it ended early", it > 0) }
        rig.until("the bytes") {
            connections().any { it.get("upload").asLong >= 20_000 && it.get("download").asLong >= 20_000 }
        }
        val total = rig.call("getTotalTraffic").parsed.asJsonObject
        rig.until("the totals") {
            rig.call("getTotalTraffic").parsed.asJsonObject.let { it.get("up").asLong >= 20_000 && it.get("down").asLong >= 20_000 }
        }
        assertTrue("$total", total.has("up") && total.has("down"))
    }

    @Test
    fun traffic_is_numbers_and_starts_from_nothing_after_a_reset() {
        assertTrue(viaProxy(net.port, "/generate_204", "site.test:${net.http.port}").contains("204"))
        rig.until("some traffic") { rig.call("getTotalTraffic").parsed.asJsonObject.get("down").asLong > 0 }
        rig.call("closeAllConnections")
        rig.until("no connections") { connections().isEmpty() }
        assertTrue(rig.call("resetTraffic").flag)
        assertEquals(0L, rig.call("getTotalTraffic").parsed.asJsonObject.get("down").asLong)
        Thread.sleep(1500)
        assertEquals("the old sample came back", 0L, rig.call("getTotalTraffic").parsed.asJsonObject.get("down").asLong)
        val now = com.google.gson.JsonParser.parseString(rig.core.getTraffic()).asJsonObject
        assertTrue(now.get("up").asLong >= 0 && now.get("down").asLong >= 0)
    }

    @Test
    fun rules_send_a_connection_where_they_say() {
        val direct = hold("direct.test")
        assertEquals(listOf("DIRECT"), direct.getAsJsonArray("chains").map { it.asString })
        assertEquals("Domain", direct.get("rule").asString)
        assertEquals("direct.test", direct.get("rulePayload").asString)
        assertTrue(net.fast.targets.none { it.startsWith("direct.test") })
        val refused = runCatching { viaProxy(net.port, "/generate_204", "blocked.test:${net.http.port}") }.getOrDefault("")
        assertFalse(refused, refused.contains("204"))
    }

    @Test
    fun a_connection_is_closed_by_its_id() {
        val one = hold("site.test")
        hold("other.test")
        assertTrue(rig.call("closeConnection", one.get("id").asString).flag)
        rig.until("one left") { connections().map { it.getAsJsonObject("metadata").get("host").asString } == listOf("other.test") }
        opened.first().soTimeout = 3000
        // An end or a reset; a socket left hanging throws a timeout, which fails.
        val end = try {
            opened.first().getInputStream().read()
        } catch (_: SocketException) {
            -1
        }
        assertEquals(-1, end)
        // Gone, and never there: the rest stays.
        rig.call("closeConnection", one.get("id").asString)
        rig.call("closeConnection", "no such id")
        rig.call("closeConnection", "")
        assertEquals(1, connections().size)
    }

    @Test
    fun all_connections_close_at_once() {
        hold("site.test")
        hold("direct.test")
        assertTrue(rig.call("closeAllConnections").flag)
        rig.until("none left") { connections().isEmpty() }
    }

    @Test
    fun a_reset_of_the_network_is_answered() {
        assertTrue(rig.call("resetConnections").flag)
        rig.core.networkChanged()
        rig.core.updateDns("127.0.0.1")
        rig.core.updateDns("")
        rig.core.forceGc()
        assertTrue(viaProxy(net.port, "/generate_204", "site.test:${net.http.port}").contains("204"))
    }

    @Test
    fun the_screen_is_fed_while_it_watches() {
        assertTrue(rig.call("subscribeConnections").flag)
        assertTrue(rig.call("subscribeConnections").flag)
        hold("site.test")
        fun fed() = rig.events.map { it.getAsJsonObject("data") }.filter { it.get("type").asString == "connections" }
        rig.until("an event with it") {
            fed().any { event ->
                event.getAsJsonObject("data").items("connections")
                    .any { it.getAsJsonObject("metadata").get("host").asString == "site.test" }
            }
        }
        opened.last().close()
        rig.until("an event without it") {
            fed().last().getAsJsonObject("data").items("connections")
                .none { it.getAsJsonObject("metadata").get("host").asString == "site.test" }
        }
        assertTrue(rig.call("unsubscribeConnections").flag)
        Thread.sleep(1200)
        rig.events.clear()
        Thread.sleep(2500)
        assertEquals(0, fed().size)
    }

    @Test
    fun a_pick_moves_new_connections_and_keeps_the_old() {
        hold("site.test")
        rig.call("changeProxy", rig.params("group-name" to "PROXY", "proxy-name" to "slow"))
        val after = hold("later.test")
        assertEquals(listOf("slow", "PROXY"), after.getAsJsonArray("chains").map { it.asString })
        assertEquals(2, connections().size)
    }

    @Test
    fun a_new_config_takes_over_while_the_port_serves() {
        assertTrue(viaProxy(net.port, "/generate_204", "site.test:${net.http.port}").contains("204"))
        rig.mustApply(net.config(rules = listOf("MATCH,DIRECT")))
        net.fast.targets.clear()
        assertTrue(viaProxy(net.port, "/generate_204", "127.0.0.1:${site.port}").contains("204"))
        assertTrue(net.fast.targets.none { it.endsWith(":${site.port}") })
        // One that cannot run changes nothing for whoever is online.
        assertTrue(rig.apply("proxies: [").isNotEmpty())
        assertTrue(viaProxy(net.port, "/generate_204", "127.0.0.1:${site.port}").contains("204"))
    }

    @Test
    fun a_password_guards_the_port() {
        rig.mustApply(net.config(general = "authentication: ['flint:secret']"))
        rig.until("the guard") { viaProxy(net.port, "/generate_204", "127.0.0.1:${site.port}").contains("407") }
        assertTrue(viaProxy(net.port, "/generate_204", "127.0.0.1:${site.port}", "flint:wrong").let { "407" in it || "403" in it })
        assertTrue(viaProxy(net.port, "/generate_204", "127.0.0.1:${site.port}", "flint:secret").contains("204"))
    }

    @Test
    fun a_stopped_core_starts_on_its_port_again() {
        assertTrue(rig.call("startListener").flag)
        assertTrue(rig.call("stopListener").flag)
        assertTrue(rig.call("stopListener").flag)
        assertTrue(rig.call("startListener").flag)
        rig.until("the port") { open(net.port) }
        assertTrue(viaProxy(net.port, "/generate_204", "site.test:${net.http.port}").contains("204"))
    }

    @Test
    fun a_stopped_core_leaves_no_open_port() {
        assertTrue(rig.call("stopListener").flag)
        rig.until("the port closed", 3_000) { !open(net.port) }
    }

    companion object {
        private lateinit var net: Net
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

package io.github.oviron.flint.service.contract

import com.google.gson.JsonObject
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test

class ProxiesContractTest {
    private val rig = CoreRig

    @Before
    fun setUp() = rig.mustApply(net.config())

    private fun change(group: String, proxy: String) =
        rig.call("changeProxy", rig.params("group-name" to group, "proxy-name" to proxy))

    // As changeProxyOutcome in lib/core/lib.dart reads it.
    private fun refused(reply: Reply) = reply.code != 0 || reply.text.isNotEmpty()

    @Test
    fun every_server_and_group_has_the_type_the_app_knows() {
        val all = rig.proxies()
        val types = mapOf(
            "fast" to "Socks5", EMOJI to "Socks5", "DIRECT" to "Direct", "REJECT" to "Reject",
            "PROXY" to "Selector", "AUTO" to "URLTest", "FALL" to "Fallback", "BAL" to "LoadBalance", "GLOBAL" to "Selector",
        )
        for ((name, type) in types) {
            assertEquals(name, type, all.getAsJsonObject(name)?.get("type")?.asString)
            assertEquals(name, all.getAsJsonObject(name).get("name").asString)
        }
    }

    @Test
    fun the_types_of_every_protocol_are_the_same_words() {
        val uuid = "b831381d-6324-4d53-ad4f-8cda48b30811"
        // A published example, the key of nobody.
        val key = "eCtXsJZ27+4PbhDkHnB923tkUn2Gj59wZw5wFA75MnU="
        rig.mustApply(
            net.config(
                proxies = """
                    - {name: p-ss, type: ss, server: 127.0.0.1, port: 1, cipher: aes-256-gcm, password: x}
                    - {name: p-vmess, type: vmess, server: 127.0.0.1, port: 1, uuid: $uuid, alterId: 0, cipher: auto}
                    - {name: p-vless, type: vless, server: 127.0.0.1, port: 1, uuid: $uuid}
                    - {name: p-trojan, type: trojan, server: 127.0.0.1, port: 1, password: x}
                    - {name: p-http, type: http, server: 127.0.0.1, port: 1}
                    - {name: p-hy2, type: hysteria2, server: 127.0.0.1, port: 1, password: x}
                    - {name: p-tuic, type: tuic, server: 127.0.0.1, port: 1, uuid: $uuid, password: x}
                    - {name: p-wg, type: wireguard, server: 127.0.0.1, port: 1, ip: 10.0.0.2, private-key: $key, public-key: $key}
                    - {name: p-any, type: anytls, server: 127.0.0.1, port: 1, password: x}
                    - {name: p-direct, type: direct}
                """,
            ),
        )
        val all = rig.proxies()
        val types = mapOf(
            "p-ss" to "Shadowsocks", "p-vmess" to "Vmess", "p-vless" to "Vless", "p-trojan" to "Trojan", "p-http" to "Http",
            "p-hy2" to "Hysteria2", "p-tuic" to "Tuic", "p-wg" to "WireGuard", "p-any" to "AnyTLS", "p-direct" to "Direct",
        )
        assertEquals(types, types.mapValues { (name, _) -> all.getAsJsonObject(name)?.get("type")?.asString })
        assertEquals(emptyList<String>(), rig.core.skippedNodes())
    }

    @Test
    fun a_group_tells_what_the_screen_shows() {
        val group = rig.group("PROXY")
        assertEquals("fast", group.get("now").asString)
        assertEquals(listOf("fast", "slow", "dead", EMOJI, "AUTO", "FALL", "DIRECT"), group.getAsJsonArray("all").map { it.asString })
        assertFalse(group.get("hidden")?.asBoolean ?: false)
        val hidden = rig.group("BAL")
        assertTrue(hidden.get("hidden").asBoolean)
        assertEquals("https://icons.test/b.png", hidden.get("icon").asString)
        assertEquals(net.probe, rig.group("AUTO").get("testUrl").asString)
    }

    @Test
    fun groups_come_in_the_order_of_the_profile() {
        rig.proxies()
        val order = rig.call("queryProxyGroupOrder").parsed.asJsonArray.map { it.asString }
        assertEquals(listOf("PROXY", "AUTO", "FALL", "BAL"), order)
        assertFalse("the app shows GLOBAL in the global mode", rig.group("GLOBAL").get("hidden").asBoolean)
    }

    @Test
    fun a_pick_is_kept_and_shown() {
        for (name in listOf("slow", EMOJI, "AUTO", "DIRECT", "fast")) {
            val reply = change("PROXY", name)
            assertFalse("$name: ${reply.raw}", refused(reply))
            assertEquals(name, rig.group("PROXY").get("now").asString)
        }
    }

    @Test
    fun a_pick_that_cannot_be_is_refused_with_words() {
        for ((group, name) in listOf("PROXY" to "nobody", "NOGROUP" to "fast", "fast" to "slow", "BAL" to "fast")) {
            val reply = change(group, name)
            assertTrue("$group/$name: ${reply.raw}", refused(reply))
        }
        assertEquals("fast", rig.group("PROXY").get("now").asString)
        assertTrue(refused(rig.call("changeProxy", rig.params("group-name" to "PROXY"))))
    }

    @Test
    fun an_automatic_group_is_pinned_and_let_go() {
        for (group in listOf("AUTO", "FALL")) {
            assertFalse(refused(change(group, "slow")))
            assertEquals("slow", rig.group(group).get("now").asString)
            assertEquals("slow", rig.group(group).get("fixed").asString)
            assertFalse(refused(change(group, "")))
            rig.until("$group is free") { rig.group(group).get("fixed").let { it == null || it.isJsonNull || it.asString.isEmpty() } }
        }
    }

    @Test
    fun an_emptied_pick_of_a_select_group_goes_back_to_its_first() {
        change("PROXY", "slow")
        assertFalse(refused(change("PROXY", "")))
        assertEquals("fast", rig.group("PROXY").get("now").asString)
    }

    @Test
    fun global_holds_every_server() {
        val global = rig.group("GLOBAL")
        val all = global.getAsJsonArray("all").map { it.asString }
        for (name in listOf("DIRECT", "REJECT", "fast", "slow", EMOJI, "PROXY", "AUTO")) assertTrue("$name in $all", name in all)
        assertFalse(refused(change("GLOBAL", "slow")))
        assertEquals("slow", rig.group("GLOBAL").get("now").asString)
    }

    @Test
    fun a_group_over_a_filter_lists_what_matches() {
        rig.mustApply(
            net.config(
                groups = """
                    - {name: PROXY, type: select, include-all-proxies: true, filter: '(?i)fast|амстердам', exclude-filter: 'slow'}
                """,
            ),
        )
        assertEquals(listOf("fast", EMOJI), rig.group("PROXY").getAsJsonArray("all").map { it.asString })
    }

    @Test
    fun a_group_nothing_matches_still_stands() {
        rig.mustApply(net.config(groups = "- {name: PROXY, type: select, include-all-proxies: true, filter: 'nothing-like-it'}"))
        val group: JsonObject = rig.group("PROXY")
        assertEquals(1, group.getAsJsonArray("all").size())
        assertNotEquals("", group.get("now").asString)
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

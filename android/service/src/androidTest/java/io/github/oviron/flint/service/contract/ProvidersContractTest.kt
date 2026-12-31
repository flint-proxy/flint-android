package io.github.oviron.flint.service.contract

import com.google.gson.JsonObject
import java.time.Instant
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test

class ProvidersContractTest {
    private val rig = CoreRig

    private fun nodes(vararg names: String) = "proxies:\n" + names.joinToString("") {
        "  - {name: \"$it\", type: socks5, server: 127.0.0.1, port: ${net.fast.port}}\n"
    }

    private fun config() = net.config(
        groups = "- {name: PROXY, type: select, use: [sub], proxies: [fast]}",
        providers = """
            proxy-providers:
              sub: {type: http, url: '${net.http.url}/sub', path: ./providers/sub.yaml, interval: 86400, health-check: {enable: false, url: '${net.probe}', interval: 300}}
            rule-providers:
              sites: {type: http, behavior: domain, format: yaml, url: '${net.http.url}/sites', path: ./providers/sites.yaml, interval: 86400}
        """,
        rules = listOf("RULE-SET,sites,DIRECT", "MATCH,PROXY"),
    )

    @Before
    fun setUp() {
        java.io.File(rig.home, "providers").deleteRecursively()
        net.http.page("/sub", nodes("one", "two"), headers = mapOf("subscription-userinfo" to "upload=1; download=2; total=30; expire=1900000000"))
        net.http.page("/sites", "payload:\n  - '+.sites.test'\n  - other.test\n")
        rig.mustApply(config())
        rig.until("both providers") { count("sub") == 2 && count("sites") == 2 }
    }

    private fun all(): Map<String, JsonObject> =
        rig.call("queryExternalProviders").parsed.asJsonArray.map { it.asJsonObject }.associateBy { it.get("name").asString }

    private fun count(name: String) = all()[name]?.get("count")?.asInt

    private fun update(name: String, type: String) =
        rig.call("updateExternalProvider", rig.params("name" to name, "type" to type), 40).text

    private fun members() = rig.group("PROXY").getAsJsonArray("all").map { it.asString }.toSet()

    @Test
    fun a_provider_has_the_fields_the_screen_reads() {
        val sub = all().getValue("sub")
        assertEquals("Proxy", sub.get("type").asString)
        assertEquals("HTTP", sub.get("vehicle-type").asString)
        assertTrue(sub.get("path").asString.endsWith("sub.yaml"))
        val age = System.currentTimeMillis() - Instant.parse(utc(sub.get("update-at").asString)).toEpochMilli()
        assertTrue("$age ms", age in -2_000..60_000)
        val sites = all().getValue("sites")
        assertEquals("Rule", sites.get("type").asString)
        assertEquals("HTTP", sites.get("vehicle-type").asString)
        assertEquals(setOf("sub", "sites"), all().keys)
    }

    // Go writes the zone as an offset.
    private fun utc(text: String) = java.time.OffsetDateTime.parse(text).toInstant().toString()

    @Test
    fun one_provider_is_asked_by_name_and_type() {
        val one = rig.call("getExternalProvider", rig.params("name" to "sub", "type" to "Proxy")).parsed.asJsonObject
        assertEquals("sub", one.get("name").asString)
        assertEquals(2, one.get("count").asInt)
        assertEquals("", rig.call("getExternalProvider", rig.params("name" to "nobody", "type" to "Proxy")).text)
        assertEquals("", rig.call("getExternalProvider", rig.params("name" to "sub", "type" to "Rule")).text)
    }

    @Test
    fun a_server_and_a_rule_provider_may_share_a_name() {
        rig.mustApply(config().replace("sites:", "sub:").replace("RULE-SET,sites", "RULE-SET,sub"))
        fun one(type: String) = rig.call("getExternalProvider", rig.params("name" to "sub", "type" to type)).parsed.asJsonObject
        rig.until("both") { one("Proxy").get("count").asInt == 2 && one("Rule").get("count").asInt == 2 }
        assertEquals(listOf("Proxy", "Rule"), listOf("Proxy", "Rule").map { one(it).get("type").asString })
        net.http.page("/sub", nodes("one", "two", "three"))
        net.http.page("/sites", "payload: ['+.a.test']\n")
        assertEquals("", update("sub", "Proxy"))
        assertEquals(3, one("Proxy").get("count").asInt)
        assertEquals("the other one stays", 2, one("Rule").get("count").asInt)
        val side = rig.call("sideLoadExternalProvider", rig.params("providerName" to "sub", "data" to nodes("only")))
        assertEquals(side.raw, "", side.text)
        assertEquals(1, one("Proxy").get("count").asInt)
        assertEquals(2, one("Rule").get("count").asInt)
    }

    @Test
    fun an_update_brings_the_new_servers() {
        net.http.page("/sub", nodes("one", "three", "🇩🇪 четыре"))
        assertEquals("", update("sub", "Proxy"))
        assertEquals(3, count("sub"))
        assertEquals(setOf("fast", "one", "three", "🇩🇪 четыре"), members())
        val provider = rig.proxies().getAsJsonObject("three").get("provider-name")
        assertNotNull(provider)
        assertEquals("sub", provider.asString)
    }

    @Test
    fun an_update_that_fails_says_why_and_keeps_the_servers() {
        for ((body, status) in listOf("nothing" to 500, "proxies: [" to 200, "proxies: []" to 200, "" to 200)) {
            net.http.page("/sub", body, status)
            assertNotEquals("$status '$body'", "", update("sub", "Proxy"))
            assertEquals(setOf("fast", "one", "two"), members())
        }
        assertNotEquals("", update("nobody", "Proxy"))
    }

    @Test
    fun rules_are_updated_too() {
        net.http.page("/sites", "payload:\n  - only.test\n")
        assertEquals("", update("sites", "Rule"))
        assertEquals(1, count("sites"))
    }

    @Test
    fun an_update_that_takes_long_is_waited_for() {
        net.http.page("/sub", nodes("late"), delayMs = 18_000)
        assertEquals("", update("sub", "Proxy"))
        assertEquals(setOf("fast", "late"), members())
    }

    @Test
    fun a_file_put_by_hand_is_taken_or_refused() {
        fun side(name: String, data: String) =
            rig.call("sideLoadExternalProvider", rig.params("providerName" to name, "data" to data)).text
        assertEquals("", side("sub", nodes("hand")))
        assertEquals(setOf("fast", "hand"), members())
        assertNotEquals("", side("sub", "proxies: ["))
        assertEquals(setOf("fast", "hand"), members())
        assertNotEquals("", side("nobody", nodes("hand")))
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

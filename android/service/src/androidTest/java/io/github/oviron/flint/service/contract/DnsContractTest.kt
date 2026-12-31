package io.github.oviron.flint.service.contract

import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.JsonObject
import io.github.oviron.flint.service.CoreTunBridge
import java.net.InetAddress
import java.net.UnknownHostException
import java.time.OffsetDateTime
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test

class DnsContractTest {
    private val rig = CoreRig

    @Before
    fun setUp() {
        rig.mustApply(net.config())
        assertNull(
            rig.core.startTun(vpn.tun("198.51.100.0", 24).detachFd(), Protecting, "FlClash", "gvisor", "172.19.0.1/30", "172.19.0.2", 1400),
        )
        rig.call("clearDnsQueries")
    }

    @After
    fun tearDown() = rig.core.stopTun()

    private object Protecting : CoreTunBridge {
        override fun protect(fd: Int): Boolean = vpn.protect(fd)
        override fun resolverProcess(protocol: Int, source: String, target: String, uid: Int): String = ""
    }

    /** Asks Android, whose resolver is the tunnel's; the addresses. */
    private fun ask(name: String): List<String> = try {
        InetAddress.getAllByName(name).map { it.hostAddress!! }
    } catch (_: UnknownHostException) {
        emptyList()
    }

    private fun queries(name: String): List<JsonObject> =
        rig.call("getDnsQueries").parsed.asJsonArray.map { it.asJsonObject }.filter { it.get("domain").asString.trimEnd('.') == name }

    @Test
    fun a_name_the_core_asked_for_is_in_the_history() {
        assertEquals(listOf("127.0.0.1"), ask("a-name.test"))
        rig.until("the query") { queries("a-name.test").isNotEmpty() }
        val query = queries("a-name.test").first { it.get("type").asString == "A" }
        assertEquals("a-name.test", query.get("domain").asString)
        assertEquals(listOf("127.0.0.1"), query.getAsJsonArray("answers").map { it.asString })
        assertEquals("", query.get("error")?.asString.orEmpty())
        assertTrue(query.get("delay").asLong in 0..5_000)
        val age = System.currentTimeMillis() - OffsetDateTime.parse(query.get("time").asString).toInstant().toEpochMilli()
        assertTrue("$age ms", age in -1_000..20_000)
    }

    @Test
    fun a_name_that_is_not_there_says_so() {
        assertEquals(emptyList<String>(), ask("nx.test"))
        rig.until("the query") { queries("nx.test").isNotEmpty() }
        val query = queries("nx.test").first()
        assertEquals(0, query.getAsJsonArray("answers")?.size() ?: 0)
        assertNotEquals("", query.get("rcode")?.asString.orEmpty() + query.get("error")?.asString.orEmpty())
    }

    @Test
    fun the_newest_query_comes_first() {
        ask("first.test")
        ask("second.test")
        rig.until("both") { queries("first.test").isNotEmpty() && queries("second.test").isNotEmpty() }
        val names = rig.call("getDnsQueries").parsed.asJsonArray.map { it.asJsonObject.get("domain").asString.trimEnd('.') }
        assertTrue("$names", names.indexOf("second.test") < names.indexOf("first.test"))
    }

    @Test
    fun the_history_is_cleared() {
        ask("b-name.test")
        rig.until("the query") { queries("b-name.test").isNotEmpty() }
        assertTrue(rig.call("clearDnsQueries").flag)
        // The phone's own programs may ask for theirs in between.
        assertEquals(emptyList<JsonObject>(), queries("b-name.test"))
    }

    @Test
    fun the_history_goes_on_after_a_new_config() {
        rig.mustApply(net.config())
        ask("c-name.test")
        rig.until("the query") { queries("c-name.test").isNotEmpty() }
    }

    companion object {
        private lateinit var net: Net
        private lateinit var vpn: TestVpnService

        @BeforeClass
        @JvmStatic
        fun start() {
            net = Net()
            vpn = TestVpnService.get(InstrumentationRegistry.getInstrumentation().targetContext)
            CoreRig.init()
        }

        @AfterClass
        @JvmStatic
        fun stop() = net.close()
    }
}

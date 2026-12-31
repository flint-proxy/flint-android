package io.github.oviron.flint.service.contract

import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.JsonObject
import io.github.oviron.flint.service.CoreTunBridge
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test

/** The tunnel on a real TUN that takes one test network alone. */
class TunContractTest {
    private val rig = CoreRig
    private val bridge = Bridge()

    private class Bridge : CoreTunBridge {
        val protected = AtomicInteger()
        val asked = AtomicInteger()
        override fun protect(fd: Int): Boolean {
            protected.incrementAndGet()
            return vpn.protect(fd)
        }

        override fun resolverProcess(protocol: Int, source: String, target: String, uid: Int): String {
            asked.incrementAndGet()
            return "$uid\norg.contract.app".takeIf { uid >= 0 } ?: "${android.os.Process.myUid()}\norg.contract.app"
        }
    }

    @Before
    fun setUp() = rig.mustApply(
        net.config(general = "find-process-mode: always", rules = listOf("IP-CIDR,198.51.100.0/24,PROXY,no-resolve", "MATCH,DIRECT")),
    )

    @After
    fun tearDown() = rig.core.stopTun()

    private fun startTun(): String? = rig.core.startTun(
        vpn.tun("198.51.100.0", 24).detachFd(), bridge, "FlClash", "gvisor", "172.19.0.1/30", "172.19.0.2", 1400,
    )

    private fun echo(address: String = "198.51.100.7"): Int = Socket().use {
        it.connect(InetSocketAddress(address, net.hold.port), 5000)
        it.soTimeout = 5000
        it.getOutputStream().write(9)
        it.getInputStream().read()
    }

    private fun tuns() = File("/proc/self/fd").listFiles().orEmpty()
        .count { runCatching { android.system.Os.readlink(it.path) }.getOrNull() == "/dev/tun" }

    @Test
    fun a_tunnel_carries_traffic_to_the_server() {
        assertNull(startTun())
        net.fast.targets.clear()
        assertEquals(9, echo())
        assertTrue("${net.fast.targets}", net.fast.targets.any { it == "198.51.100.7:${net.hold.port}" })
        assertTrue("nothing was protected", bridge.protected.get() > 0)
    }

    @Test
    fun a_connection_of_the_tunnel_names_its_app() {
        assertNull(startTun())
        Socket().use { socket ->
            socket.connect(InetSocketAddress("198.51.100.8", net.hold.port), 5000)
            socket.getOutputStream().write(1)
            socket.getInputStream().read()
            lateinit var meta: JsonObject
            rig.until("the connection") {
                rig.call("getConnections").parsed.asJsonObject.items("connections").map { it.getAsJsonObject("metadata") }
                    .firstOrNull { it.get("destinationIP").asString == "198.51.100.8" }?.also { meta = it } != null
            }
            assertEquals("org.contract.app of ${android.os.Process.myUid()}", "${meta.get("process")} of ${meta.get("uid")}".replace("\"", ""))
        }
        assertTrue(bridge.asked.get() > 0)
    }

    @Test
    fun a_stopped_tunnel_lets_go_of_its_file_and_starts_again() {
        val before = tuns()
        repeat(3) {
            assertNull(startTun())
            assertTrue("no TUN among our files", tuns() > before)
            assertEquals(9, echo())
            rig.core.stopTun()
            rig.until("the TUN closed") { tuns() == before }
        }
        rig.core.stopTun()
    }

    @Test
    fun a_tunnel_replaced_leaves_one() {
        assertNull(startTun())
        val one = tuns()
        assertNull(startTun())
        rig.until("the first one closed") { tuns() == one }
        assertEquals(9, echo())
    }

    @Test
    fun a_tunnel_that_cannot_start_says_why_and_keeps_no_file() {
        val before = tuns()
        val fd = vpn.tun("198.51.100.0", 24).detachFd()
        val why = rig.core.startTun(fd, bridge, "FlClash", "gvisor", "not an address", "172.19.0.2", 1400)
        assertFalse(why.isNullOrEmpty())
        rig.until("the file closed") { tuns() == before }
        assertFalse(rig.core.startTun(-1, bridge, "FlClash", "gvisor", "172.19.0.1/30", "172.19.0.2", 1400).isNullOrEmpty())
        assertNull(startTun())
        assertEquals(9, echo())
    }

    @Test
    fun the_tunnel_outlives_a_new_config_and_a_refused_one() {
        assertNull(startTun())
        setUp()
        assertEquals(9, echo())
        assertTrue(rig.apply("proxies: [").isNotEmpty())
        assertEquals(9, echo())
    }

    @Test
    fun the_tunnel_outlives_a_change_of_network() {
        assertNull(startTun())
        assertEquals(9, echo())
        rig.core.updateDns("127.0.0.1")
        rig.core.networkChanged()
        rig.call("resetConnections")
        rig.until("traffic goes on") { runCatching { echo() }.getOrDefault(0) == 9 }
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

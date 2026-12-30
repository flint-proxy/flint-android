package io.github.oviron.flint.service.contract

import com.google.gson.JsonPrimitive
import java.io.File
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test

/** Files, memory, the exit probe and the geo databases. */
class MiscContractTest {
    private val rig = CoreRig

    @Before
    fun setUp() = rig.mustApply(net.config())

    @Test
    fun a_file_or_a_folder_is_deleted_and_a_missing_one_is_no_error() {
        val file = File(rig.home, "gone.txt").apply { writeText("x") }
        assertEquals("", rig.call("deleteFile", file.path).text)
        assertFalse(file.exists())
        assertEquals("", rig.call("deleteFile", file.path).text)
        val folder = File(rig.home, "folder/inner").apply { mkdirs() }
        File(folder, "a").writeText("x")
        assertEquals("", rig.call("deleteFile", folder.parentFile!!.path).text)
        assertFalse(folder.parentFile!!.exists())
    }

    @Test
    fun memory_is_bytes_in_a_string() {
        rig.until("a number") { rig.call("getMemory").text.toLong() > 1_000_000 }
        assertTrue(rig.call("getMemory").text.toLong() < 2_000_000_000)
    }

    @Test
    fun the_probe_knows_a_profile_that_lets_nothing_out() {
        rig.mustApply(net.config(rules = listOf("DOMAIN,a.test,DIRECT", "MATCH,REJECT")))
        assertEquals("REJECT", rig.call("probeCurrentProxyIp", "rule").parsed.asJsonObject.get("status").asString)
        rig.mustApply(net.config(rules = listOf("DOMAIN,a.test,DIRECT")))
        assertEquals("REJECT", rig.call("probeCurrentProxyIp", "").parsed.asJsonObject.get("status").asString)
    }

    @Test
    fun the_probe_without_an_answer_is_empty() {
        rig.mustApply(net.config(groups = "- {name: PROXY, type: select, proxies: [dead]}"))
        assertEquals("", rig.call("probeCurrentProxyIp", "rule", 30).text)
    }

    private fun geo(code: String, domain: String): ByteArray {
        fun field(tag: Int, body: ByteArray) = byteArrayOf(tag.toByte(), body.size.toByte()) + body
        val entry = byteArrayOf(8, 2) + field(0x12, domain.toByteArray())
        return field(0x0a, field(0x0a, code.toByteArray()) + field(0x12, entry))
    }

    private fun geoConfig(rules: List<String>) = net.config(
        general = "geodata-mode: false\ngeo-auto-update: false\ngeox-url: {geosite: '${net.http.url}/geosite.dat', mmdb: '${net.http.url}/none', asn: '${net.http.url}/none'}",
        rules = rules,
    )

    @Test
    fun only_the_geo_databases_in_use_are_updated() {
        val file = File(rig.home, "GeoSite.dat")
        file.writeBytes(geo("CN", "old.test"))
        net.http.pages["/geosite.dat"] = HttpServer.Page(geo("CN", "new.test"))
        rig.mustApply(geoConfig(listOf("GEOSITE,cn,DIRECT", "MATCH,PROXY")))
        val first = rig.call("updateGeoDatabases", 60).data.asJsonArray.map { it.asJsonObject }
        assertEquals(listOf("GEOSITE"), first.map { it.get("type").asString })
        assertTrue(first[0].get("updated").asBoolean)
        assertEquals("GeoSite.dat", first[0].get("file").asString)
        assertEquals("", first[0].get("error")?.asString.orEmpty())
        assertTrue(file.readBytes().contentEquals(geo("CN", "new.test")))
        val again = rig.call("updateGeoDatabases", 60).data.asJsonArray[0].asJsonObject
        assertFalse(again.get("updated").asBoolean)
        net.http.page("/geosite.dat", "no database")
        val broken = rig.call("updateGeoDatabases", 60).data.asJsonArray[0].asJsonObject
        assertFalse(broken.get("updated").asBoolean)
        assertTrue(broken.get("error").asString.isNotEmpty())
        assertTrue(file.readBytes().contentEquals(geo("CN", "new.test")))
    }

    @Test
    fun a_flag_of_another_type_is_not_taken() {
        // What the app sends is a bool; anything else must not switch it on.
        rig.call("setFileEnabled", JsonPrimitive("yes"))
        assertTrue(rig.call("getIsInit").flag)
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

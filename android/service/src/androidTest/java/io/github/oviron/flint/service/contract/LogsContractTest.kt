package io.github.oviron.flint.service.contract

import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import java.io.File
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test

class LogsContractTest {
    private val rig = CoreRig
    private val file = File(rig.home, "logs/debug.log")

    @Before
    fun setUp() {
        rig.mustApply(net.config())
        assertTrue(rig.call("startListener").flag)
        rig.until("the port") { open(net.port) }
        rig.call("stopLog")
        Thread.sleep(300)
        rig.events.clear()
    }

    private fun logs(): List<JsonObject> =
        rig.events.map { it.getAsJsonObject("data") }.filter { it.get("type").asString == "log" }.map { it.getAsJsonObject("data") }

    private fun visit(name: String) = assertTrue(viaProxy(net.port, "/generate_204", "$name:${net.http.port}").contains("204"))

    @Test
    fun lines_come_while_the_screen_watches_and_only_then() {
        assertTrue(rig.call("startLog").flag)
        Thread.sleep(300)
        visit("logged.test")
        rig.until("the line") { logs().any { "logged.test" in it.get("Payload").asString } }
        val line = logs().first { "logged.test" in it.get("Payload").asString }
        assertTrue(line.get("LogLevel").asString, line.get("LogLevel").asString in setOf("debug", "info", "warning", "error", "silent"))
        assertTrue(rig.call("stopLog").flag)
        Thread.sleep(500)
        rig.events.clear()
        visit("unseen.test")
        Thread.sleep(800)
        assertTrue(logs().none { "unseen.test" in it.get("Payload").asString })
    }

    @Test
    fun a_connection_is_told_with_its_rule_and_server() {
        rig.call("startLog")
        Thread.sleep(300)
        visit("told.test")
        rig.until("the line") { logs().any { "told.test" in it.get("Payload").asString && "using" in it.get("Payload").asString } }
        val text = logs().map { it.get("Payload").asString }.first { "told.test" in it && "using" in it }
        assertTrue(text, Regex("""\[TCP] \S+ --> told\.test:\d+ match Match using PROXY\[fast]""").containsMatchIn(text))
    }

    @Test
    fun the_level_of_the_config_holds() {
        rig.mustApply(net.config().replace("log-level: debug", "log-level: error"))
        rig.call("startLog")
        Thread.sleep(300)
        rig.events.clear()
        visit("quiet.test")
        Thread.sleep(800)
        assertEquals(emptyList<String>(), logs().map { it.get("Payload").asString }.filter { "quiet.test" in it })
    }

    @Test
    fun a_file_takes_the_lines_of_the_core_and_of_the_app() {
        file.parentFile?.deleteRecursively()
        assertTrue(rig.call("setLogFilePath", file.path).flag)
        assertTrue(rig.call("setFileLevel", JsonPrimitive(0)).flag)
        assertTrue(rig.call("setFileEnabled", JsonPrimitive(true)).flag)
        assertTrue(rig.call("setLogcatLevel", JsonPrimitive(3)).flag)
        Thread.sleep(300)
        assertTrue(rig.call("forwardHostLog", rig.params("level" to 2, "tag" to "dart", "payload" to "from the app")).flag)
        visit("filed.test")
        rig.until("both lines") { file.exists() && file.readText().let { "from the app" in it && "filed.test" in it } }
        assertTrue(rig.call("setFileEnabled", JsonPrimitive(false)).flag)
        Thread.sleep(700)
        visit("unfiled.test")
        Thread.sleep(1200)
        assertFalse("unfiled.test" in file.readText())
    }

    @Test
    fun the_file_keeps_its_level() {
        file.parentFile?.deleteRecursively()
        rig.call("setLogFilePath", "")
        rig.call("setLogFilePath", file.path)
        rig.call("setFileLevel", JsonPrimitive(3))
        rig.call("setFileEnabled", JsonPrimitive(true))
        Thread.sleep(300)
        rig.call("forwardHostLog", rig.params("level" to 1, "tag" to "dart", "payload" to "an info"))
        rig.call("forwardHostLog", rig.params("level" to 3, "tag" to "dart", "payload" to "an error"))
        rig.until("the error") { file.exists() && "an error" in file.readText() }
        assertFalse("an info" in file.readText())
        rig.call("setFileEnabled", JsonPrimitive(false))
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

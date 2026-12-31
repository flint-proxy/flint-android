package io.github.oviron.flint.adb

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AdbTest {
    @Test
    fun `only the shell and root are answered`() {
        assertTrue(isShell(2000))
        assertTrue(isShell(0))
        // The shell of a work profile's user, and apps.
        assertTrue(isShell(1002000))
        assertFalse(isShell(10234))
        assertFalse(isShell(1010234))
        assertFalse(isShell(1000))
    }

    @Test
    fun `an input is a plain file name`() {
        assertEquals("profile-1", inputName("profile-1"))
        for (name in listOf("", "..", "../databases", "a/b", "a.b", "x".repeat(65))) assertNull(name, inputName(name))
    }

    @Test
    fun `an answer is one line of JSON`() {
        val error = AdbReply.error("refused", "line 1\nline 2")
        assertFalse('\n' in error)
        val parsed = JsonParser.parseString(error).asJsonObject
        assertFalse(parsed["ok"].asBoolean)
        assertEquals("line 1\nline 2", parsed["error"].asJsonObject["message"].asString)
        val thrown = assertThrows(AdbError::class.java) { AdbReply.check(error) }
        assertEquals("refused", thrown.code)
        AdbReply.check(AdbReply.ok(null))
        assertTrue(JsonParser.parseString(AdbReply.ok(null)).asJsonObject["ok"].asBoolean)
    }

    @Test
    fun `a slip in a name is an error`() {
        assertNull(unknownPart("delay", mapOf("group" to "PROXY")))
        assertNull(unknownPart("profiles/add", mapOf("input" to "a", "name" to "b")))
        assertEquals("bad_request", unknownPart("delay", mapOf("grup" to "PROXY"))?.code)
        assertEquals("bad_request", unknownPart("status", mapOf("input" to "a"))?.code)
        assertEquals("unknown_command", unknownPart("statu", emptyMap())?.code)
    }

    @Test
    fun `help names every command and the package it is asked of`() {
        val help = adbHelp("io.github.oviron.flint.canary")
        assertTrue("content://io.github.oviron.flint.canary.adb/" in help["read"].toString())
        assertEquals(adbCommands.keys.toList(), (help["commands"] as List<*>).map { (it as Map<*, *>)["name"] })
    }
}

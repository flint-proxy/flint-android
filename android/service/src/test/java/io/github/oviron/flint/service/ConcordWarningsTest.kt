package io.github.oviron.flint.service

import org.junit.Assert.assertEquals
import org.junit.Test

class ConcordWarningsTest {
    @Test
    fun namesOnlyTheServersTheCoreCannotRun() {
        val answer = """{"id":"1","result":{"warnings":[
          {"level":"warning","path":"proxies[0]","message":"nl-1: x","code":"proxy_quarantined",
           "subject":{"kind":"node","name":"nl-1"}},
          {"level":"warning","path":"proxies[1]","message":"de: x","code":"proxy_option",
           "subject":{"kind":"node","name":"de"}},
          {"level":"info","path":"dns","message":"x","code":null,"subject":null},
          {"level":"warning","path":"proxies[2]","message":"nl-1: y","code":"proxy_quarantined",
           "subject":{"kind":"node","name":"nl-1"}},
          {"level":"warning","path":"proxies.fi","message":"fi: z","code":"proxy_unavailable",
           "subject":{"kind":"node","name":"fi"}}
        ]}}"""

        assertEquals(listOf("nl-1", "fi"), ConcordWarnings.skippedNodes(answer))
    }

    @Test
    fun anErrorOrGarbageNamesNone() {
        assertEquals(emptyList<String>(), ConcordWarnings.skippedNodes("""{"id":"1","error":{"code":1}}"""))
        assertEquals(emptyList<String>(), ConcordWarnings.skippedNodes("not json"))
    }
}

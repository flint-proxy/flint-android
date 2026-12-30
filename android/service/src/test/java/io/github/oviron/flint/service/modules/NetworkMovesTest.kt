package io.github.oviron.flint.service.modules

import org.junit.Assert.assertEquals
import org.junit.Test

class NetworkMovesTest {
    private var moves = 0
    private val networks = NetworkMoves<String> { moves++ }

    @Test
    fun `only a move from one network to another is told, once`() {
        networks.report("wifi")
        assertEquals(0, moves)
        networks.report("wifi")
        assertEquals(0, moves)
        networks.report("cellular")
        networks.report("cellular")
        assertEquals(1, moves)
        networks.report("wifi again")
        assertEquals(2, moves)
    }
}

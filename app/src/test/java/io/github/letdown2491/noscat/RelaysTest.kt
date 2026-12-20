package io.github.letdown2491.noscat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.noscat.RelayStatus

class RelaysTest {
    private val old = RelayStatus(
        builtIn = false, waitingFor = listOf("a", "b", "c"), reached = false, outside = listOf("wss://r"), lastResort = false,
    )

    @Test
    fun namesWhoTheMeshWaitsFor() {
        val (value, what) = relayText(old, 4) { it.uppercase() }
        assertEquals("1 relay", value)
        assertTrue(what, what.endsWith("Waiting for A, B and C."))
    }

    @Test
    fun saysWhatIsStillMissing() {
        val ready = old.copy(waitingFor = emptyList())
        assertTrue(relayText(ready, 4) { it }.second.contains("the internet can reach"))
        assertTrue(relayText(ready, 1) { it }.second.contains("more than one"))
        assertEquals("Built in", relayText(ready.copy(builtIn = true), 4) { it }.first)
    }
}

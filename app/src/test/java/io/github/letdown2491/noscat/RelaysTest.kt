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
    }

    @Test
    fun afterTheSwitchOnlyWhatIsLeftOverShows() {
        assertEquals(null, fallbackText(old))
        assertTrue(stunText(old, set = false) != null)
        val switched = old.copy(builtIn = true, waitingFor = emptyList())
        assertEquals("Fallback relay", fallbackText(switched.copy(outside = listOf("wss://r")))!!.first)
        assertTrue(fallbackText(switched.copy(outside = listOf("wss://r")))!!.second.startsWith("Your devices don't need it"))
        assertEquals("Fallback relays", fallbackText(switched.copy(outside = listOf("wss://r", "wss://q")))!!.first)
        assertTrue(fallbackText(switched.copy(lastResort = true))!!.second.startsWith("None of your devices"))
        assertTrue(stunText(switched, set = true) != null)
        val clean = switched.copy(outside = emptyList())
        assertEquals(null, fallbackText(clean))
        assertEquals(null, stunText(clean, set = false))
    }
}

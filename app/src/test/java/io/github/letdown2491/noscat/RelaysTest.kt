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
        assertEquals(null, oldRelaysText(old))
        assertTrue(stunText(old, set = false) != null)
        val switched = old.copy(builtIn = true, waitingFor = emptyList())
        assertTrue(oldRelaysText(switched)!!.startsWith("No longer needed"))
        assertTrue(oldRelaysText(switched.copy(lastResort = true))!!.startsWith("No other device"))
        assertTrue(stunText(switched, set = true) != null)
        val clean = switched.copy(outside = emptyList())
        assertEquals(null, oldRelaysText(clean))
        assertEquals(null, stunText(clean, set = false))
    }
}

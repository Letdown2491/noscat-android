package io.github.letdown2491.noscat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.noscat.MemberState
import uniffi.noscat.MeshMember
import uniffi.noscat.ScreenOffer

class RosterTest {
    private fun member(
        npub: String,
        name: String? = null,
        lastSeen: ULong? = null,
        admin: Boolean = false,
        reachable: Boolean = false,
        control: Boolean = false,
        screen: ScreenOffer = ScreenOffer.NONE,
        connected: Boolean = false,
    ) = MeshMember(
        npub = npub, name = name, lastSeenSecs = lastSeen, online = lastSeen != null, admin = admin,
        thisDevice = false, reachable = reachable, reached = false, control = control, screen = screen, connected = connected,
        state = MemberState.ACTIVE, services = emptyList(),
    )

    @Test
    fun aMissedLookupKeepsTheNameAndAgesThePresence() {
        val prev = listOf(member("npub1a", name = "laptop", lastSeen = 10uL, reachable = true, control = true, screen = ScreenOffer.VIEW))
        val fetched = listOf(member("npub1a", admin = true, connected = true))
        val m = mergeRoster(fetched, prev, elapsedSecs = 30uL, myNpub = null).single()
        assertEquals("laptop", m.name)
        assertEquals(40uL, m.lastSeenSecs)
        // Membership facts come from the fetch; the advert's flags stay.
        assertTrue(m.admin && m.connected && m.reachable && m.control)
        assertEquals(ScreenOffer.VIEW, m.screen)
    }

    @Test
    fun anAnsweredLookupReplacesTheOldValues() {
        val prev = listOf(member("npub1a", name = "old", lastSeen = 10uL, reachable = true))
        val fresh = member("npub1a", name = "new", lastSeen = 2uL)
        assertEquals(listOf(fresh), mergeRoster(listOf(fresh), prev, 30uL, null))
        // Presence alone counts as an answer: the name is not carried over.
        val seen = member("npub1a", lastSeen = 1uL)
        assertNull(mergeRoster(listOf(seen), prev, 30uL, null).single().name)
    }

    @Test
    fun membershipIsTheFetchesAndThisPhoneIsLeftOut() {
        val prev = listOf(member("npub1gone", name = "gone", lastSeen = 1uL), member("npub1me", name = "me"))
        val fetched = listOf(member("npub1me"), member("npub1new"))
        val merged = mergeRoster(fetched, prev, 5uL, myNpub = "npub1me")
        assertEquals(listOf("npub1new"), merged.map { it.npub })
        // Nothing before (the first sync): the fetch as it is.
        assertFalse(mergeRoster(fetched, null, 5uL, null).any { it.name != null })
    }

    @Test
    fun namedMembersComeFirstByNameThenTheRestByKey() {
        val fetched = listOf(
            member("npub1z"), member("npub1c", name = "beta"), member("npub1a"),
            member("npub1b", name = "Alpha"),
        )
        assertEquals(
            listOf("npub1b", "npub1c", "npub1a", "npub1z"),
            mergeRoster(fetched, null, 0uL, null).map { it.npub },
        )
    }
}

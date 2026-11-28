package io.github.letdown2491.noscat

import io.github.letdown2491.noscat.ClientHolder.TransferEntry
import io.github.letdown2491.noscat.ClientHolder.TransferStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class TransferEntryTest {
    private fun entry(status: TransferStatus, path: String? = "/inbox/a.txt") = TransferEntry(
        id = 7, live = true, peer = "npub1x", name = "a.txt", path = path,
        incoming = true, sent = 5, total = 10, status = status, at = 1234,
    )

    @Test
    fun aSavedEntryComesBackTheSameButNotLive() {
        val e = entry(TransferStatus.DONE)
        val back = TransferEntry.fromJson(org.json.JSONObject(e.toJson().toString()))
        assertEquals(e.copy(live = false), back)
        assertFalse(back.live)
    }

    @Test
    fun aTransferRunningAtExitLoadsAsFailed() {
        val back = TransferEntry.fromJson(entry(TransferStatus.ACTIVE).toJson())
        assertEquals(TransferStatus.FAILED, back.status)
    }

    @Test
    fun aMissingPathStaysMissing() {
        assertNull(TransferEntry.fromJson(entry(TransferStatus.PARTIAL, path = null).toJson()).path)
    }
}

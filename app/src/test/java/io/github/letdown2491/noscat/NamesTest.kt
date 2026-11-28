package io.github.letdown2491.noscat

import kotlin.test.Test
import kotlin.test.assertEquals

class NamesTest {
    @Test
    fun partialsShowTheFileTheyStandFor() {
        assertEquals("photo.jpg", partialShownName("/inbox/photo.jpg.0123456789ab.noscat-part"))
        assertEquals("photo.jpg", partialShownName("/inbox/photo.jpg.noscat-part"))
        assertEquals("notes.txt", partialShownName("notes.txt"))
        // Not a 12-hex content tag: only the suffix goes.
        assertEquals("a.b.xyz", partialShownName("a.b.xyz.noscat-part"))
    }
}

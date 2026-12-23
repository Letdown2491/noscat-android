package io.github.letdown2491.noscat

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ShareTest {
    @Test
    fun picturesFitTheViewerAndKeepTheirShape() {
        assertEquals(1080 to 2424, fit(1080, 2424, 0, 0))
        assertEquals(364 to 818, fit(1080, 2424, 365, 820))
        assertEquals(1080 to 2424, fit(1080, 2424, 4000, 4000))
        // A turned phone in the same window.
        assertEquals(364 to 162, fit(2424, 1080, 365, 820))
        assertEquals(1440 to 2560, fit(1800, 3200, 0, 0))
    }

    @Test
    fun theRateFallsQuicklyAndComesBackSlowly() {
        val r = Rate(1080, 2424, 0L)
        val full = r.kbps
        assertNull(r.note(true, 1_000))
        assertNull(r.note(true, 1_200))
        assertEquals(full * 7 / 10, r.note(true, 1_250))
        assertNull("not again at once", r.note(true, 1_300))
        assertNull(r.note(false, 1_600))
        assertNull(r.note(false, 5_000))
        assertEquals(full * 7 / 10 * 5 / 4, r.note(false, 5_600))
        repeat(50) { r.note(true, 10_000L + it * 300) }
        assertEquals(400, r.kbps)
    }

    @Test
    fun keysMeanWhatAPhoneCanDo() {
        val k = HeldKeys()
        assertEquals(HeldKeys.Act.Back, k.change(Keys.ESC, true))
        assertNull(k.change(Keys.ESC, false))
        // Super alone goes Home, and with something else it does not.
        assertNull(k.change(Keys.SUPER, true))
        assertEquals(HeldKeys.Act.Home, k.change(Keys.SUPER, false))
        k.change(Keys.SUPER, true)
        k.used()
        assertNull(k.change(Keys.SUPER, false))
        k.change(Keys.ALT, true)
        assertEquals(HeldKeys.Act.Recents, k.change(Keys.TAB, true))
        k.change(Keys.TAB, false)
        k.change(Keys.ALT, false)
        k.change(Keys.SHIFT, true)
        val left = k.change(Keys.LEFT, true) as HeldKeys.Act.Press
        assertEquals(KeyEvent.KEYCODE_DPAD_LEFT, left.code)
        assertEquals(KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON, left.meta)
        k.change(Keys.LEFT, false)
        k.change(Keys.SHIFT, false)
        assertEquals(0, k.meta)
        assertNull("a function key", k.change(0x3a, true))
    }
}

package io.github.letdown2491.noscat

import org.junit.Assert.assertEquals
import org.junit.Test

class ViewportTest {
    /** A 1920x1200 desktop on a phone held upright. */
    private fun port() = Viewport().apply {
        view(1080, 2400)
        picture(1920, 1200)
    }

    private fun check(p: Viewport, scale: Float, x: Float, y: Float) {
        assertEquals(scale, p.scale, 0.001f)
        assertEquals(x, p.x, 0.5f)
        assertEquals(y, p.y, 0.5f)
    }

    @Test
    fun itFitsAndStaysCentered() {
        val p = port()
        check(p, 0.5625f, 0f, 862.5f)
        p.pan(300f, -300f)
        check(p, 0.5625f, 0f, 862.5f)
        p.zoomBy(0.2f, 0f, 0f)
        check(p, 0.5625f, 0f, 862.5f)
    }

    @Test
    fun zoomKeepsThePointUnderTheFingers() {
        val p = port()
        val (atX, atY) = 540f to 1200f
        val before = (atX - p.x) / p.scale
        p.zoomBy(3f, atX, atY)
        assertEquals(before, (atX - p.x) / p.scale, 0.5f)
        // Not past its edges, and no further than readable.
        p.pan(9999f, 0f)
        assertEquals(0f, p.x, 0.5f)
        p.pan(-9999f, 0f)
        assertEquals(1080f - 1920 * p.scale, p.x, 0.5f)
        p.zoomBy(100f, atX, atY)
        assertEquals(3f, p.scale, 0.001f)
    }

    @Test
    fun aDoubleTapGoesInAndOut() {
        val p = port()
        p.toggle(0f, 900f)
        assertEquals(2.5f, p.zoom, 0.001f)
        assertEquals(0f, p.x, 0.5f)
        p.toggle(500f, 900f)
        check(p, 0.5625f, 0f, 862.5f)
    }

    @Test
    fun theKeyboardLeavesThePictureAlone() {
        val p = port()
        p.toggle(540f, 1200f)
        val (scale, x) = p.scale to p.x
        p.view(1080, 1300, keep = 1f)
        assertEquals(scale, p.scale, 0.001f)
        assertEquals(x, p.x, 0.5f)
        assertEquals("the place typed at shows", 1300f, p.y + p.height(), 0.5f)
        p.view(2400, 1080)
        assertEquals("turned", 1f, p.zoom, 0f)
    }

    @Test
    fun anotherSizeOfTheSameScreenKeepsThePlace() {
        val p = port()
        p.toggle(540f, 1200f)
        val (scale, x) = p.scale * 1920 to p.x
        p.picture(1280, 800)
        assertEquals(scale, p.scale * 1280, 0.5f)
        assertEquals(x, p.x, 0.5f)
        p.picture(1200, 1920)
        assertEquals("another shape starts over", 1f, p.zoom, 0f)
    }
}

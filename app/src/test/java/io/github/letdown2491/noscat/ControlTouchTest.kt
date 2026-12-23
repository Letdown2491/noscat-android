package io.github.letdown2491.noscat

import org.junit.Assert.assertEquals
import org.junit.Test

class ControlTouchTest {
    private val did = mutableListOf<String>()
    private var waiting: Pair<Long, () -> Unit>? = null
    private var onPicture = true
    private val touch = ControlTouch(
        10f,
        object : Hand {
            override fun move(x: Float, y: Float): Boolean {
                if (onPicture) did += "to ${x.toInt()},${y.toInt()}"
                return onPicture
            }
            override fun button(right: Boolean, down: Boolean) {
                did += (if (right) "right " else "left ") + if (down) "down" else "up"
            }
            override fun scroll(dx: Float, dy: Float) { did += "scroll ${dx.toInt()},${dy.toInt()}" }
            override fun pan(dx: Float, dy: Float) { did += "pan ${dx.toInt()},${dy.toInt()}" }
            override fun zoom(factor: Float, x: Float, y: Float) { did += "zoom $factor" }
            override fun buzz() { did += "buzz" }
        },
    ) { ms, task ->
        waiting = ms to task
        ({ waiting = null })
    }

    private fun pass(ms: Long) {
        val (at, task) = waiting ?: return
        if (at <= ms) {
            waiting = null
            task()
        }
    }

    private fun expect(vararg what: String) {
        assertEquals(what.toList(), did)
        did.clear()
    }

    @Test
    fun aTapClicksWhereItIs() {
        touch.down(50f, 60f)
        touch.move(53f, 60f)
        touch.up()
        expect("to 50,60", "left down")
        pass(ControlTouch.TAP)
        expect("left up")
        onPicture = false
        touch.down(5f, 5f)
        touch.up()
        pass(ControlTouch.TAP)
        expect()
    }

    @Test
    fun twoTapsAreADoubleClickInOnePlace() {
        touch.down(50f, 60f)
        touch.up()
        touch.down(55f, 66f)
        touch.up()
        pass(ControlTouch.TAP)
        expect("to 50,60", "left down", "left up", "left down", "left up")
        // A tap elsewhere is another click.
        touch.down(50f, 60f)
        touch.up()
        touch.down(300f, 60f)
        touch.up()
        pass(ControlTouch.TAP)
        expect("to 50,60", "left down", "left up", "to 300,60", "left down", "left up")
    }

    @Test
    fun aTapAndAHeldFingerDrag() {
        touch.down(50f, 60f)
        touch.up()
        touch.down(50f, 60f)
        pass(5000)
        touch.move(80f, 60f)
        // Another finger changes nothing.
        touch.second(100f, 100f, 50f)
        touch.move(90f, 70f)
        touch.fewer()
        touch.up()
        expect("to 50,60", "left down", "to 80,60", "to 90,70", "left up")
    }

    @Test
    fun aLongPressIsTheRightButton() {
        touch.down(50f, 60f)
        pass(ControlTouch.LONG)
        touch.move(90f, 60f)
        touch.up()
        expect("to 50,60", "right down", "right up", "buzz")
    }

    @Test
    fun oneFingerMovesTheView() {
        touch.down(50f, 60f)
        touch.move(70f, 60f)
        touch.move(75f, 62f)
        touch.up()
        pass(5000)
        expect("pan 20,0", "pan 5,2")
    }

    @Test
    fun twoFingersScrollOrZoom() {
        touch.down(40f, 60f)
        touch.second(50f, 60f, 100f)
        touch.moveTwo(50f, 65f, 102f)
        touch.moveTwo(50f, 80f, 104f)
        touch.moveTwo(50f, 90f, 150f)
        touch.fewer()
        touch.move(90f, 90f)
        touch.up()
        expect("to 50,60", "scroll 0,20", "scroll 0,10")

        touch.down(40f, 60f)
        touch.second(50f, 60f, 100f)
        touch.moveTwo(50f, 61f, 150f)
        touch.fewer()
        touch.up()
        expect("pan 0,1", "zoom 1.5")
    }

    @Test
    fun cancelLetsGo() {
        touch.down(50f, 60f)
        touch.up()
        touch.down(50f, 60f)
        touch.move(80f, 60f)
        touch.cancel()
        touch.cancel()
        expect("to 50,60", "left down", "to 80,60", "left up")
    }
}

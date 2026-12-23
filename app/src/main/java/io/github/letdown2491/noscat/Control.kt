package io.github.letdown2491.noscat

import android.view.KeyEvent
import kotlin.math.abs
import kotlin.math.hypot

/** What fingers on a member's screen do to it. Places and distances are in
 * the view's pixels. */
interface Hand {
    /** The pointer goes to this place; false when it is not on the picture. */
    fun move(x: Float, y: Float): Boolean
    fun button(right: Boolean, down: Boolean)
    /** The content follows the fingers this far. */
    fun scroll(dx: Float, dy: Float)
    fun pan(dx: Float, dy: Float)
    fun zoom(factor: Float, x: Float, y: Float)
    /** A long press took: felt, since a finger covers it. */
    fun buzz()
}

/**
 * Touches while controlling a screen, much as on a laptop's touchpad but
 * where the finger is: a tap clicks, two make a double click, a tap and then
 * a held finger drags, a long press is the right button. One finger moves
 * the zoomed view; two scroll, or zoom when they part.
 *
 * The click's release waits [TAP] ms for a second finger, which is how a
 * drag starts without a click before it.
 */
class ControlTouch(
    private val slop: Float,
    private val hand: Hand,
    /** Runs a task later; what it returns takes that back. */
    private val later: (Long, () -> Unit) -> (() -> Unit),
) {
    private enum class Mode { None, One, Pan, Again, Drag, Two, Scroll, Zoom, Done }

    private var mode = Mode.None
    private var startX = 0f
    private var startY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var span = 0f
    private var startSpan = 0f
    /** The left button is down. */
    private var held = false
    private var cancelTimer: () -> Unit = {}

    private fun timer(ms: Long, task: () -> Unit) {
        cancelTimer()
        cancelTimer = later(ms, task)
    }

    private fun press(down: Boolean) {
        if (held != down) hand.button(right = false, down = down)
        held = down
    }

    private fun begin(x: Float, y: Float) {
        startX = x
        startY = y
        lastX = x
        lastY = y
    }

    fun down(x: Float, y: Float) {
        cancelTimer()
        // A second tap close to the first goes on with its click.
        if (held && hypot(x - startX, y - startY) < slop * 6) {
            mode = Mode.Again
            lastX = x
            lastY = y
            return
        }
        press(false)
        begin(x, y)
        mode = Mode.One
        timer(LONG) {
            if (mode == Mode.One) {
                mode = Mode.Done
                if (hand.move(startX, startY)) {
                    hand.button(right = true, down = true)
                    hand.button(right = true, down = false)
                    hand.buzz()
                }
            }
        }
    }

    /** Another finger came: their middle, and how far apart they are. */
    fun second(x: Float, y: Float, apart: Float) {
        if (mode == Mode.Drag || mode == Mode.Done) return
        cancelTimer()
        press(false)
        begin(x, y)
        startSpan = apart
        span = apart
        mode = Mode.Two
    }

    fun move(x: Float, y: Float) {
        val far = hypot(x - lastX, y - lastY) > slop
        if (mode == Mode.One && far) {
            cancelTimer()
            mode = Mode.Pan
        } else if (mode == Mode.Again && far) {
            mode = Mode.Drag
        }
        when (mode) {
            Mode.Pan -> hand.pan(x - lastX, y - lastY)
            Mode.Drag -> hand.move(x, y)
            else -> return
        }
        lastX = x
        lastY = y
    }

    fun moveTwo(x: Float, y: Float, apart: Float) {
        if (mode == Mode.Two) {
            val (parted, moved) = abs(apart - startSpan) to hypot(x - startX, y - startY)
            if (maxOf(parted, moved) < slop) return
            mode = if (parted > moved) Mode.Zoom else Mode.Scroll
            // What is under the fingers scrolls, not what the pointer was
            // left on.
            if (mode == Mode.Scroll) hand.move(startX, startY)
        }
        when (mode) {
            Mode.Scroll -> hand.scroll(x - lastX, y - lastY)
            Mode.Zoom -> {
                hand.pan(x - lastX, y - lastY)
                if (span > 0) hand.zoom(apart / span, x, y)
            }
            else -> return
        }
        lastX = x
        lastY = y
        span = apart
    }

    /** One of several fingers left: what they did is over. */
    fun fewer() {
        if (mode != Mode.Drag) mode = Mode.Done
    }

    fun up() {
        val was = mode
        mode = Mode.None
        when (was) {
            Mode.One -> {
                cancelTimer()
                if (hand.move(startX, startY)) click()
            }
            Mode.Again -> {
                press(false)
                click()
            }
            Mode.Drag -> press(false)
            else -> {}
        }
    }

    private fun click() {
        press(true)
        timer(TAP) { if (mode == Mode.None) press(false) }
    }

    /** Let go of everything. */
    fun cancel() {
        cancelTimer()
        press(false)
        mode = Mode.None
    }

    companion object {
        const val TAP = 180L
        const val LONG = 450L
    }
}

/** Keys as USB numbers them (the keyboard page), for what has no
 * character. */
object Keys {
    const val ENTER = 0x28
    const val ESC = 0x29
    const val BACKSPACE = 0x2a
    const val TAB = 0x2b
    const val HOME = 0x4a
    const val PAGE_UP = 0x4b
    const val DELETE = 0x4c
    const val END = 0x4d
    const val PAGE_DOWN = 0x4e
    const val RIGHT = 0x4f
    const val LEFT = 0x50
    const val DOWN = 0x51
    const val UP = 0x52
    const val CTRL = 0xe0
    const val SHIFT = 0xe1
    const val ALT = 0xe2
    const val SUPER = 0xe3

    /** The Android key for one of these; null for modifiers, function keys
     * and the rest, which a phone has no use for. */
    fun toAndroid(usage: Int): Int? = when (usage) {
        ENTER -> KeyEvent.KEYCODE_ENTER
        BACKSPACE -> KeyEvent.KEYCODE_DEL
        TAB -> KeyEvent.KEYCODE_TAB
        0x2c -> KeyEvent.KEYCODE_SPACE
        HOME -> KeyEvent.KEYCODE_MOVE_HOME
        PAGE_UP -> KeyEvent.KEYCODE_PAGE_UP
        DELETE -> KeyEvent.KEYCODE_FORWARD_DEL
        END -> KeyEvent.KEYCODE_MOVE_END
        PAGE_DOWN -> KeyEvent.KEYCODE_PAGE_DOWN
        RIGHT -> KeyEvent.KEYCODE_DPAD_RIGHT
        LEFT -> KeyEvent.KEYCODE_DPAD_LEFT
        DOWN -> KeyEvent.KEYCODE_DPAD_DOWN
        UP -> KeyEvent.KEYCODE_DPAD_UP
        else -> null
    }

    /** An Android key that types nothing; null for the others. */
    fun of(keyCode: Int): Int? = when (keyCode) {
        KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> ENTER
        KeyEvent.KEYCODE_ESCAPE -> ESC
        KeyEvent.KEYCODE_DEL -> BACKSPACE
        KeyEvent.KEYCODE_TAB -> TAB
        KeyEvent.KEYCODE_INSERT -> 0x49
        KeyEvent.KEYCODE_MOVE_HOME -> HOME
        KeyEvent.KEYCODE_PAGE_UP -> PAGE_UP
        KeyEvent.KEYCODE_FORWARD_DEL -> DELETE
        KeyEvent.KEYCODE_MOVE_END -> END
        KeyEvent.KEYCODE_PAGE_DOWN -> PAGE_DOWN
        KeyEvent.KEYCODE_DPAD_RIGHT -> RIGHT
        KeyEvent.KEYCODE_DPAD_LEFT -> LEFT
        KeyEvent.KEYCODE_DPAD_DOWN -> DOWN
        KeyEvent.KEYCODE_DPAD_UP -> UP
        in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12 -> 0x3a + keyCode - KeyEvent.KEYCODE_F1
        else -> null
    }
}

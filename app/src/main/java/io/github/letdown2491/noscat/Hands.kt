package io.github.letdown2491.noscat

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.accessibilityservice.GestureDescription.StrokeDescription
import android.content.ComponentName
import android.content.Context
import android.graphics.Path
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import uniffi.noscat.ScreenButton
import uniffi.noscat.ScreenHostEvent

/**
 * Acts on this phone for the member that controls it: an accessibility
 * service, which the user turns on once in Android's settings. It has no
 * use for events or for what is on the screen, and asks for neither. The
 * client decides who gets this far; here [Share] passes on what comes.
 *
 * Taps and swipes are live gestures: a finger stays down in short segments,
 * each continuing the last, as in remote-phone (MIT, see NOTICE). A mouse
 * has more buttons than a finger: right is Back, middle is Home. Text goes
 * through the service's own connection to the focused field, which Android
 * has since 13.
 */
class Hands : AccessibilityService() {
    private val main = Handler(Looper.getMainLooper())
    private val keys = HeldKeys()
    private lateinit var finger: Finger
    private var x = 0f
    private var y = 0f
    private var pressed = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        finger = Finger(main, ::play)
        instance = this
        Share.handsChanged()
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        main.removeCallbacksAndMessages(null)
        Share.handsChanged()
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    /** Any thread, in order. [width] and [height]: the screen's, now. */
    fun act(event: ScreenHostEvent, width: Int, height: Int) {
        main.post { if (instance === this) on(event, width, height) }
    }

    private fun on(event: ScreenHostEvent, width: Int, height: Int) {
        finger.limit(width - 1f, height - 1f)
        when (event) {
            is ScreenHostEvent.MoveTo -> move(
                event.x.toInt() * (width - 1f) / 65535f, event.y.toInt() * (height - 1f) / 65535f,
            )
            is ScreenHostEvent.MoveBy -> move(
                (x + event.dx).coerceIn(0f, width - 1f), (y + event.dy).coerceIn(0f, height - 1f),
            )
            is ScreenHostEvent.Button -> when (event.button) {
                ScreenButton.LEFT -> {
                    pressed = event.down
                    main.removeCallbacks(scrolled)
                    if (event.down) finger.down(x, y) else finger.up(x, y)
                }
                ScreenButton.RIGHT, ScreenButton.BACK -> if (event.down) performGlobalAction(GLOBAL_ACTION_BACK)
                ScreenButton.MIDDLE -> if (event.down) performGlobalAction(GLOBAL_ACTION_HOME)
                ScreenButton.FORWARD -> if (event.down) performGlobalAction(GLOBAL_ACTION_RECENTS)
            }
            is ScreenHostEvent.Scroll -> if (!pressed) {
                // A finger that drags the content, and lifts once still, so
                // that nothing is flung.
                val step = height / 1200f
                finger.drag(x, y, -event.dx * step, -event.dy * step)
                main.removeCallbacks(scrolled)
                main.postDelayed(scrolled, SCROLL_MS)
            }
            is ScreenHostEvent.Key -> key(event.usage.toInt(), event.down)
            is ScreenHostEvent.Text -> type(event.text)
            is ScreenHostEvent.KeyframeWanted, is ScreenHostEvent.Limits -> {}
        }
    }

    private val scrolled = Runnable { if (!pressed) finger.lift() }

    private fun move(toX: Float, toY: Float) {
        x = toX
        y = toY
        if (pressed) finger.move(x, y)
    }

    private fun play(stroke: StrokeDescription, done: (Boolean) -> Unit): Boolean = dispatchGesture(
        GestureDescription.Builder().addStroke(stroke).build(),
        object : GestureResultCallback() {
            override fun onCompleted(gesture: GestureDescription) = done(true)
            override fun onCancelled(gesture: GestureDescription) = done(false)
        },
        main,
    )

    // ---- keys ------------------------------------------------------------

    private fun key(usage: Int, down: Boolean) {
        main.removeCallbacksAndMessages(REPEAT)
        when (val a = keys.change(usage, down)) {
            HeldKeys.Act.Home -> performGlobalAction(GLOBAL_ACTION_HOME)
            HeldKeys.Act.Back -> performGlobalAction(GLOBAL_ACTION_BACK)
            HeldKeys.Act.Recents -> performGlobalAction(GLOBAL_ACTION_RECENTS)
            is HeldKeys.Act.Press -> {
                press(a.code, a.meta)
                repeat(a, REPEAT_FIRST_MS)
            }
            null -> {}
        }
    }

    /** The viewer sends a held key once. */
    private fun repeat(a: HeldKeys.Act.Press, after: Long) {
        main.postAtTime({
            press(a.code, a.meta)
            repeat(a, REPEAT_MS)
        }, REPEAT, SystemClock.uptimeMillis() + after)
    }

    private fun press(code: Int, meta: Int) {
        val field = if (Build.VERSION.SDK_INT >= 33) inputMethod?.currentInputConnection else null
        if (Build.VERSION.SDK_INT >= 33 && field != null) {
            val now = SystemClock.uptimeMillis()
            for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                field.sendKeyEvent(KeyEvent(now, now, action, code, 0, meta, KeyCharacterMap.VIRTUAL_KEYBOARD, 0))
            }
        } else if (Build.VERSION.SDK_INT >= 33) {
            // No text field: the arrows still move the focus.
            when (code) {
                KeyEvent.KEYCODE_DPAD_UP -> GLOBAL_ACTION_DPAD_UP
                KeyEvent.KEYCODE_DPAD_DOWN -> GLOBAL_ACTION_DPAD_DOWN
                KeyEvent.KEYCODE_DPAD_LEFT -> GLOBAL_ACTION_DPAD_LEFT
                KeyEvent.KEYCODE_DPAD_RIGHT -> GLOBAL_ACTION_DPAD_RIGHT
                KeyEvent.KEYCODE_ENTER -> GLOBAL_ACTION_DPAD_CENTER
                else -> null
            }?.let { performGlobalAction(it) }
        }
    }

    private fun type(text: String) {
        keys.used()
        if (Build.VERSION.SDK_INT < 33) return
        val field = inputMethod?.currentInputConnection ?: return
        if (keys.meta and KeyEvent.META_CTRL_ON != 0) {
            when (text.lowercase()) {
                "a" -> field.performContextMenuAction(android.R.id.selectAll)
                "c" -> field.performContextMenuAction(android.R.id.copy)
                "x" -> field.performContextMenuAction(android.R.id.cut)
                "v" -> field.performContextMenuAction(android.R.id.paste)
                "z" -> field.performContextMenuAction(android.R.id.undo)
                "y" -> field.performContextMenuAction(android.R.id.redo)
            }
            return
        }
        // Super or Alt with a letter is a shortcut, not the letter.
        if (keys.meta and (KeyEvent.META_ALT_ON or KeyEvent.META_META_ON) != 0) return
        text.split("\n").forEachIndexed { i, line ->
            if (i > 0) press(KeyEvent.KEYCODE_ENTER, 0)
            if (line.isNotEmpty()) field.commitText(line, 1, null)
        }
    }

    companion object {
        private const val SCROLL_MS = 120L
        private const val REPEAT_FIRST_MS = 400L
        private const val REPEAT_MS = 45L
        private val REPEAT = Any()

        /** The running service, while the user has it turned on. */
        @Volatile var instance: Hands? = null
            private set

        /** Whether it is turned on in Android's settings. */
        fun isOn(ctx: Context): Boolean {
            val me = ComponentName(ctx, Hands::class.java)
            return Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
                .orEmpty().split(':').any { ComponentName.unflattenFromString(it) == me }
        }
    }
}

/**
 * One finger, in segments that Android plays one after another: the next
 * can only continue one that has finished, so what happens meanwhile
 * becomes one segment to the newest place. Main thread.
 */
class Finger(
    private val main: Handler,
    private val play: (StrokeDescription, (Boolean) -> Unit) -> Boolean,
) {
    /** Down and still: what the next segment continues. */
    private var resting: StrokeDescription? = null
    /** The segment being played. */
    private var playing: StrokeDescription? = null
    private var isDown = false
    private var atX = 0f
    private var atY = 0f
    private var toX = 0f
    private var toY = 0f
    private var lifting = false
    /** A press that came while the last one was still lifting. */
    private var next: Triple<Float, Float, Boolean>? = null
    private var maxX = 0f
    private var maxY = 0f

    fun limit(x: Float, y: Float) {
        maxX = x
        maxY = y
    }

    fun down(x: Float, y: Float) {
        if (playing != null || isDown) {
            lifting = true
            next = Triple(x, y, false)
            advance()
            return
        }
        isDown = true
        lifting = false
        atX = x.coerceIn(0f, maxX)
        atY = y.coerceIn(0f, maxY)
        toX = atX
        toY = atY
        segment(null)
    }

    fun move(x: Float, y: Float) {
        val n = next
        if (n != null) {
            next = Triple(x, y, n.third)
            return
        }
        if (!isDown) return
        toX = x.coerceIn(0f, maxX)
        toY = y.coerceIn(0f, maxY)
        advance()
    }

    fun up(x: Float, y: Float) {
        if (next != null) {
            next = Triple(x, y, true)
            return
        }
        move(x, y)
        lift()
    }

    fun lift() {
        if (!isDown) return
        lifting = true
        advance()
    }

    /** Drag from [x], [y] or from where the finger is; at the edge it is
     * put down again. */
    fun drag(x: Float, y: Float, dx: Float, dy: Float) {
        if (!isDown) down(x, y)
        val (nx, ny) = toX + dx to toY + dy
        if (nx < 0 || ny < 0 || nx > maxX || ny > maxY) lift() else move(nx, ny)
    }

    private fun advance() {
        val from = resting ?: return // a segment is playing, and comes back here
        if (!lifting && toX == atX && toY == atY) return
        segment(from)
    }

    private fun segment(from: StrokeDescription?) {
        val (endX, endY, last) = Triple(toX, toY, lifting)
        val path = Path().apply {
            moveTo(atX, atY)
            if (endX != atX || endY != atY) lineTo(endX, endY)
        }
        resting = null
        val stroke = from?.continueStroke(path, 0, SEGMENT_MS, !last) ?: StrokeDescription(path, 0, SEGMENT_MS, !last)
        playing = stroke
        val taken = play(stroke) { ok ->
            if (playing === stroke) {
                playing = null
                atX = endX
                atY = endY
                if (ok && !last) {
                    resting = stroke
                    advance()
                } else {
                    over()
                }
            }
        }
        if (!taken) {
            playing = null
            over()
        }
    }

    /** It is up. */
    private fun over() {
        isDown = false
        lifting = false
        resting = null
        val (x, y, up) = next ?: return
        next = null
        main.post {
            down(x, y)
            if (up) lift()
        }
    }

    private companion object {
        const val SEGMENT_MS = 16L
    }
}

/** The keys the viewer holds, and what a change means on a phone. */
class HeldKeys {
    sealed interface Act {
        data object Home : Act
        data object Back : Act
        data object Recents : Act
        data class Press(val code: Int, val meta: Int) : Act
    }

    private val held = mutableSetOf<Int>()
    /** Super is down and nothing came with it yet. */
    private var alone = false

    val meta: Int
        get() = (if (Keys.CTRL in held) KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON else 0) or
            (if (Keys.SHIFT in held) KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON else 0) or
            (if (Keys.ALT in held) KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON else 0) or
            (if (Keys.SUPER in held) KeyEvent.META_META_ON or KeyEvent.META_META_LEFT_ON else 0)

    fun used() {
        alone = false
    }

    fun change(usage: Int, down: Boolean): Act? {
        if (!down) {
            held.remove(usage)
            val home = usage == Keys.SUPER && alone
            if (usage == Keys.SUPER) alone = false
            return if (home) Act.Home else null
        }
        held.add(usage)
        alone = usage == Keys.SUPER
        return when {
            usage == Keys.ESC -> Act.Back
            usage == Keys.TAB && Keys.ALT in held -> Act.Recents
            else -> Keys.toAndroid(usage)?.let { Act.Press(it, meta) }
        }
    }
}

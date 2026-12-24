package io.github.letdown2491.noscat

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.pm.ActivityInfo
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.TextureView
import android.view.ViewConfiguration
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Keyboard
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.ScreenRotation
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.concurrent.thread
import kotlin.math.hypot
import kotlinx.coroutines.delay
import uniffi.noscat.ScreenButton
import uniffi.noscat.ScreenEnd
import uniffi.noscat.ScreenFrame
import uniffi.noscat.ScreenInput
import uniffi.noscat.ScreenLimits
import uniffi.noscat.ScreenView

/** Any size: the phone zooms in, so every pixel of the desktop counts. */
private fun limits(fps: Int) = ScreenLimits(0u, 0u, fps.toUByte())

private const val FPS = 30

/** Off screen for this long, the session ends: the member's screen should
 * not stay shared with a phone in a pocket, nor taken for other viewers. */
private const val AWAY_MS = 2 * 60_000L

/**
 * A member's screen shown on this phone (one at a time). State is Compose
 * snapshot state, changed on the main thread; a reader thread takes the
 * frames and feeds the decoder. Off screen (another app, a rotation) the
 * member is asked to pause, and a new decoder starts from a keyframe.
 */
class RemoteScreen(val peer: String, val name: String, val canControl: Boolean) {
    enum class State { Opening, Waiting, Open, Ended }
    enum class Control { Off, Asking, On }

    var state by mutableStateOf(State.Opening)
    /** Why it ended, in the user's words; null while it runs. */
    var endText: String? by mutableStateOf(null)
    var control by mutableStateOf(Control.Off)
        private set
    /** Why there is no control, for a moment. */
    var note: String? by mutableStateOf(null)
    /** The device that relays the session now; null when it is direct. */
    var through: String? by mutableStateOf(null)
        private set
    /** Sticky modifiers from the key row: they go with the next key
     * or click. */
    var ctrl by mutableStateOf(false)
    var alt by mutableStateOf(false)
    /** The Windows key, or Cmd. */
    var sup by mutableStateOf(false)
    /** Held sideways, whatever the phone's own rotation setting. */
    var landscape by mutableStateOf(false)
    /** The pictures' size, for the view; told on the main thread. */
    var onSize: ((Int, Int) -> Unit)? = null
        set(value) {
            field = value
            if (width > 0) value?.invoke(width, height)
        }

    private var width = 0
    private var height = 0
    private var view: ScreenView? = null
    private val main = Handler(Looper.getMainLooper())
    /** FFI calls in order, never on the main thread (rule 6). */
    private val io = Executors.newSingleThreadExecutor()

    // The decoder and its surface, under this lock.
    private val lock = Any()
    private var surface: Surface? = null
    @Volatile private var decoder: Decoder? = null
    private var decodeWidth = 0
    private var decodeHeight = 0
    /** Nothing decodes until a keyframe comes. */
    private var needsKeyframe = true

    private var input: ScreenInput? = null
    /** Input in order, apart from [io], which may wait. */
    private val hands = Executors.newSingleThreadExecutor()

    private fun act(call: (ScreenInput) -> Unit) {
        val i = input ?: return
        runCatching { hands.execute { runCatching { call(i) } } }
    }

    /** Main thread: ask the member for control. */
    fun takeControl() {
        val v = view ?: return
        if (control != Control.Off) return
        control = Control.Asking
        note = null
        // Waits while the member asks its user.
        thread(name = "noscat-control") {
            val got = runCatching { v.openInput() }
            main.post {
                val i = got.getOrNull()
                when {
                    control != Control.Asking -> if (i != null) thread { runCatching { i.end(); i.close() } }
                    i != null -> {
                        input = i
                        control = Control.On
                    }
                    else -> {
                        control = Control.Off
                        val msg = got.exceptionOrNull()?.message.orEmpty()
                        note = when {
                            "not permitted" in msg -> "$name did not let this phone control it."
                            "does not offer" in msg -> "$name can't be controlled right now."
                            else -> "Could not take control."
                        }
                    }
                }
            }
        }
    }

    /** Main thread: give control back, or stop asking; viewing goes on. */
    fun dropControl() {
        val i = input
        input = null
        control = Control.Off
        sticky()
        if (i != null) runCatching { hands.execute { runCatching { i.end(); i.close() } } }
    }

    /** Main thread: the member ended control. */
    fun controlEnded() {
        if (control != Control.On) return
        dropControl()
        if (state == State.Open) note = "$name took control back."
    }

    /** To a place on the picture, 0 to 1 across and down. */
    fun moveTo(x: Float, y: Float) {
        fun part(v: Float) = (v * 65535).toInt().coerceIn(0, 65535).toUShort()
        act { it.moveTo(part(x), part(y)) }
    }

    /** Keys held for a click, until its button is up: Super and a drag
     * moves a window on many desktops. */
    private var withButton = emptyList<Int>()

    fun button(right: Boolean, down: Boolean) {
        val b = if (right) ScreenButton.RIGHT else ScreenButton.LEFT
        if (down) {
            val mods = sticky()
            withButton = mods
            act { i ->
                mods.forEach { i.key(it.toUShort(), true) }
                i.button(b, true)
            }
        } else {
            val mods = withButton
            withButton = emptyList()
            act { i ->
                i.button(b, false)
                mods.reversed().forEach { i.key(it.toUShort(), false) }
            }
        }
    }

    /** The sticky modifiers that are on, which this turns off. */
    private fun sticky(): List<Int> {
        val on = listOfNotNull(Keys.CTRL.takeIf { ctrl }, Keys.ALT.takeIf { alt }, Keys.SUPER.takeIf { sup })
        ctrl = false
        alt = false
        sup = false
        return on
    }

    /** In 1/120 of a wheel step, positive to the right and down. */
    fun scroll(dx: Int, dy: Int) {
        fun fit(v: Int) = v.coerceIn(-32767, 32767).toShort()
        act { it.scroll(fit(dx), fit(dy)) }
    }

    /** [call] with the sticky modifiers and [more] held. */
    private fun held(more: List<Int>, call: (ScreenInput) -> Unit) {
        val mods = (more + sticky()).distinct()
        act { i ->
            mods.forEach { i.key(it.toUShort(), true) }
            call(i)
            mods.reversed().forEach { i.key(it.toUShort(), false) }
        }
    }

    /** A key by its USB number ([Keys]). */
    fun key(usage: Int, mods: List<Int> = emptyList()) = held(mods) {
        it.key(usage.toUShort(), true)
        it.key(usage.toUShort(), false)
    }

    fun type(text: String, mods: List<Int> = emptyList()) = held(mods) { it.text(text) }

    private val away = Runnable { ended("Stopped: the app was in the background.") }

    private fun tell(call: (ScreenView) -> Unit) {
        val v = view ?: return
        // Shut down once it ended.
        runCatching { io.execute { runCatching { call(v) } } }
    }

    /** Look up who relays the session: it can change at any time. */
    fun checkRoute() = tell { v ->
        val name = v.through()?.let(ClientHolder::nameOf)
        main.post { through = name }
    }

    /** Main thread: there is something to draw on. */
    fun attach(s: Surface) {
        main.removeCallbacks(away)
        synchronized(lock) { surface = s }
        tell {
            it.setLimits(limits(FPS))
            it.wantKeyframe()
        }
    }

    /** Main thread: and now there is not. The decoder is gone when this
     * returns, so the surface can go too. */
    fun detach() {
        decoder?.running = false
        synchronized(lock) {
            dropDecoder()
            surface = null
        }
        tell { it.setLimits(limits(0)) }
        if (state != State.Ended) main.postDelayed(away, AWAY_MS)
    }

    private fun dropDecoder() {
        decoder?.stop()
        decoder = null
        needsKeyframe = true
    }

    /** Main thread: the member said yes and pictures are on their way. */
    fun started(v: ScreenView) {
        if (state == State.Ended) {
            // Closed while the member was still deciding.
            thread { runCatching { v.end(); v.close() } }
            return
        }
        view = v
        state = State.Open
        if (synchronized(lock) { surface } == null) tell { it.setLimits(limits(0)) }
        thread(name = "noscat-screen") { read(v) }
    }

    private fun read(v: ScreenView) {
        var why = "The connection was lost."
        try {
            while (true) {
                when (val f = v.next() ?: break) {
                    is ScreenFrame.Format -> {
                        val (w, h) = f.width.toInt() to f.height.toInt()
                        synchronized(lock) {
                            dropDecoder()
                            decodeWidth = w
                            decodeHeight = h
                        }
                        main.post {
                            width = w
                            height = h
                            onSize?.invoke(w, h)
                        }
                    }
                    is ScreenFrame.Picture -> decode(v, f)
                    is ScreenFrame.End -> {
                        why = when (f.reason) {
                            ScreenEnd.STOPPED -> "$name stopped sharing its screen."
                            ScreenEnd.CAPTURE_ENDED -> "$name can't share its screen any more."
                            ScreenEnd.NOT_PERMITTED -> "$name no longer allows this phone to see its screen."
                        }
                        break
                    }
                }
            }
        } catch (e: Exception) {
            // Closed on this side: the view is gone.
        }
        main.post { ended(why) }
    }

    private fun decode(v: ScreenView, p: ScreenFrame.Picture) {
        val fed = synchronized(lock) {
            val s = surface
            if (s == null || (needsKeyframe && !p.keyframe)) return@synchronized false
            try {
                val d = decoder ?: Decoder(s, decodeWidth, decodeHeight) { v.shown(it) }.also { decoder = it }
                needsKeyframe = false
                d.feed(p)
            } catch (e: Exception) {
                // The system took the decoder, or it broke: start over.
                dropDecoder()
                v.wantKeyframe()
                false
            }
        }
        // Not drawn, but dealt with: the member must not wait for it.
        if (!fed) v.shown(p.number)
    }

    /** Main thread: ended by the member, the network or this side. */
    fun ended(text: String) {
        if (state == State.Ended) return
        state = State.Ended
        endText = text
        main.removeCallbacks(away)
        dropControl()
        hands.shutdown()
        val v = view
        view = null
        decoder?.running = false
        io.execute {
            synchronized(lock) { dropDecoder() }
            runCatching { v?.end(); v?.close() }
        }
        io.shutdown()
    }

    /** This side closes it. */
    fun close() = ended("Closed")
}

/** One VP8 decoder drawing on [surface]. Fed by the reader; a thread of its
 * own draws what comes out, at once. */
private class Decoder(surface: Surface, width: Int, height: Int, private val shown: (UInt) -> Unit) {
    @Volatile var running = true
    private val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_VP8)
    /** Picture numbers by the time given to the codec. */
    private val numbers = ConcurrentHashMap<Long, UInt>()
    private var lastTime = -1L
    private val drain: Thread

    init {
        try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_VP8, width, height).apply {
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxOf(width * height, 1 shl 20))
                setInteger(MediaFormat.KEY_PRIORITY, 0)
                // KEY_LOW_LATENCY, from Android 11; ignored before.
                setInteger("low-latency", 1)
            }
            codec.configure(format, surface, null, 0)
            codec.start()
        } catch (e: Exception) {
            codec.release()
            throw e
        }
        drain = thread(name = "noscat-decoder") {
            val info = MediaCodec.BufferInfo()
            // An error ends it; the next picture fed meets the same one.
            runCatching {
                while (running) {
                    val i = codec.dequeueOutputBuffer(info, 10_000)
                    if (i < 0) continue
                    codec.releaseOutputBuffer(i, true)
                    numbers.remove(info.presentationTimeUs)?.let(shown)
                }
            }
        }
    }

    /** False when it was stopped meanwhile. */
    fun feed(p: ScreenFrame.Picture): Boolean {
        while (running) {
            val i = codec.dequeueInputBuffer(10_000)
            if (i < 0) {
                check(drain.isAlive) { "the decoder stopped" }
                continue
            }
            val time = maxOf(p.timeUs.toLong(), lastTime + 1)
            lastTime = time
            numbers[time] = p.number
            codec.getInputBuffer(i)!!.put(p.data)
            codec.queueInputBuffer(i, 0, p.data.size, time, 0)
            return true
        }
        return false
    }

    fun stop() {
        running = false
        drain.join(500)
        runCatching { codec.stop() }
        codec.release()
    }
}

/** Where a picture sits in the view: fitted at zoom 1, never pulled away
 * from an edge it reaches. */
class Viewport {
    private var viewWidth = 0f
    private var viewHeight = 0f
    private var width = 0f
    private var height = 0f
    var zoom = 1f
        private set
    /** The picture's top left corner in the view. */
    var x = 0f
        private set
    var y = 0f
        private set

    val ready get() = viewWidth > 0 && width > 0
    private val fit get() = minOf(viewWidth / width, viewHeight / height)
    /** View pixels per picture pixel. */
    val scale get() = fit * zoom
    fun width() = width * scale
    fun height() = height * scale
    /** Far enough to read small text on a dense phone. */
    private val most get() = maxOf(4f, 3f / fit)

    /** The view's size. Only its height changing is the keyboard coming or
     * going: then the picture keeps its size, and [keep], a place down it
     * from 0 to 1, stays in sight. */
    fun view(w: Int, h: Int, keep: Float? = null) {
        val before = if (ready && viewWidth == w.toFloat()) scale else null
        viewWidth = w.toFloat()
        viewHeight = h.toFloat()
        if (before == null || !ready || h == 0) return reset()
        zoom = (before / fit).coerceIn(1f, most)
        if (keep != null) {
            val at = keep * height()
            y = y.coerceIn(viewHeight * 0.2f - at, viewHeight * 0.8f - at)
        }
        settle()
    }

    fun picture(w: Int, h: Int) {
        // The same screen at another size keeps the place looked at.
        val same = ready && kotlin.math.abs(w / h.toFloat() - width / height) < 0.01f
        width = w.toFloat()
        height = h.toFloat()
        if (same) settle() else reset()
    }

    fun reset() {
        zoom = 1f
        x = 0f
        y = 0f
        settle()
    }

    /** Zoom by [factor], the point under the fingers staying there. */
    fun zoomBy(factor: Float, atX: Float, atY: Float) {
        if (!ready) return
        val before = scale
        zoom = (zoom * factor).coerceIn(1f, most)
        val by = scale / before
        x = atX - (atX - x) * by
        y = atY - (atY - y) * by
        settle()
    }

    fun pan(dx: Float, dy: Float) {
        x += dx
        y += dy
        settle()
    }

    /** Between the whole screen and a readable part of it. */
    fun toggle(atX: Float, atY: Float) = if (zoom > 1.05f) reset() else zoomBy(maxOf(2.5f, 1f / fit), atX, atY)

    private fun settle() {
        if (!ready) return
        x = place(x, width * scale, viewWidth)
        y = place(y, height * scale, viewHeight)
    }

    private fun place(at: Float, size: Float, room: Float) =
        if (size <= room) (room - size) / 2 else at.coerceIn(room - size, 0f)
}

/** Draws [RemoteScreen]'s pictures. Pinch zooms, a drag moves, a double tap
 * zooms in and out, and a tap calls [onTap]. In control of the screen,
 * touches and the keyboard act on it instead ([ControlTouch]). */
@SuppressLint("ViewConstructor")
class RemoteScreenView(context: Context, private val s: RemoteScreen, private val onTap: () -> Unit) :
    TextureView(context), TextureView.SurfaceTextureListener {
    private val port = Viewport()
    private var target: Surface? = null

    private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        private var lastX = 0f
        private var lastY = 0f
        override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
            lastX = d.focusX
            lastY = d.focusY
            return true
        }
        override fun onScale(d: ScaleGestureDetector): Boolean {
            // Two fingers move it while they zoom.
            port.pan(d.focusX - lastX, d.focusY - lastY)
            port.zoomBy(d.scaleFactor, d.focusX, d.focusY)
            lastX = d.focusX
            lastY = d.focusY
            place()
            return true
        }
    })

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            onTap()
            return true
        }
        override fun onDoubleTap(e: MotionEvent): Boolean {
            port.toggle(e.x, e.y)
            place()
            return true
        }
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (!pinch.isInProgress && e2.pointerCount == 1) {
                port.pan(-dx, -dy)
                place()
            }
            return true
        }
    })

    /** The last place acted on, 0 to 1 down the picture. */
    private var lastY: Float? = null
    private var scrollX = 0f
    private var scrollY = 0f

    private val touch = ControlTouch(
        ViewConfiguration.get(context).scaledTouchSlop.toFloat(),
        object : Hand {
            override fun move(x: Float, y: Float): Boolean {
                if (!port.ready) return false
                val (px, py) = (x - port.x) / port.width() to (y - port.y) / port.height()
                // A drag may leave the picture; its edge is where it goes.
                if (!dragging && (px !in 0f..1f || py !in 0f..1f)) return false
                lastY = py.coerceIn(0f, 1f)
                s.moveTo(px, py)
                return true
            }
            override fun button(right: Boolean, down: Boolean) {
                if (!right) dragging = down
                s.button(right, down)
            }
            override fun scroll(dx: Float, dy: Float) {
                if (!port.ready) return
                // A wheel step, 120, moves things about 15 pixels.
                scrollX -= dx / port.scale * 8
                scrollY -= dy / port.scale * 8
                val (ix, iy) = scrollX.toInt() to scrollY.toInt()
                if (ix == 0 && iy == 0) return
                scrollX -= ix
                scrollY -= iy
                s.scroll(ix, iy)
            }
            override fun pan(dx: Float, dy: Float) {
                port.pan(dx, dy)
                place()
            }
            override fun zoom(factor: Float, x: Float, y: Float) {
                port.zoomBy(factor, x, y)
                place()
            }
            override fun buzz() {
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            }
        },
    ) { ms, task ->
        val r = Runnable(task)
        postDelayed(r, ms)
        ({ removeCallbacks(r) })
    }
    private var dragging = false

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        // Double taps are this view's own, not the pinch's.
        pinch.isQuickScaleEnabled = false
        surfaceTextureListener = this
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        s.onSize = { w, h ->
            port.picture(w, h)
            place()
        }
    }

    // The session outlives a destroyed Activity (it lives in ClientHolder);
    // it must not keep the Activity through this view.
    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        touch.cancel()
        s.onSize = null
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        port.view(w, h, lastY.takeIf { s.control == RemoteScreen.Control.On })
        place()
    }

    /** A TextureView stretches the picture over itself; this undoes that. */
    private fun place() {
        if (!port.ready || width == 0) return
        val m = Matrix()
        m.setScale(port.width() / width, port.height() / height)
        m.postTranslate(port.x, port.y)
        setTransform(m)
        invalidate()
    }

    override fun onSurfaceTextureAvailable(t: SurfaceTexture, w: Int, h: Int) {
        target = Surface(t).also { s.attach(it) }
    }

    override fun onSurfaceTextureSizeChanged(t: SurfaceTexture, w: Int, h: Int) {}
    override fun onSurfaceTextureUpdated(t: SurfaceTexture) {}

    override fun onSurfaceTextureDestroyed(t: SurfaceTexture): Boolean {
        s.detach()
        target?.release()
        target = null
        return true
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (s.control != RemoteScreen.Control.On) {
            pinch.onTouchEvent(event)
            gestures.onTouchEvent(event)
            return true
        }
        val two = event.pointerCount >= 2
        val x = if (two) (event.getX(0) + event.getX(1)) / 2 else event.x
        val y = if (two) (event.getY(0) + event.getY(1)) / 2 else event.y
        fun apart() = hypot(event.getX(0) - event.getX(1), event.getY(0) - event.getY(1))
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> touch.down(x, y)
            MotionEvent.ACTION_POINTER_DOWN -> if (event.pointerCount == 2) touch.second(x, y, apart()) else touch.fewer()
            // A drag follows its own finger.
            MotionEvent.ACTION_MOVE -> {
                if (two) touch.moveTwo(x, y, apart())
                touch.move(event.x, event.y)
            }
            MotionEvent.ACTION_POINTER_UP -> touch.fewer()
            MotionEvent.ACTION_UP -> touch.up()
            MotionEvent.ACTION_CANCEL -> touch.cancel()
        }
        return true
    }

    fun showKeyboard() {
        requestFocus()
        // After focus settles, as in the terminal.
        post { context.getSystemService(InputMethodManager::class.java)?.showSoftInput(this, 0) }
    }

    fun hideKeyboard() {
        context.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(windowToken, 0)
    }

    override fun onCheckIsTextEditor() = s.control == RemoteScreen.Control.On

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        if (s.control != RemoteScreen.Control.On) return null
        // No suggestions: what is typed there cannot be corrected from here.
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        return object : BaseInputConnection(this, false) {
            override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean {
                if (text.toString() == "\n") s.key(Keys.ENTER) else if (text.isNotEmpty()) s.type(text.toString())
                return true
            }
            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                repeat(beforeLength) { s.key(Keys.BACKSPACE) }
                repeat(afterLength) { s.key(Keys.DELETE) }
                return true
            }
            override fun sendKeyEvent(event: KeyEvent): Boolean {
                if (event.action == KeyEvent.ACTION_DOWN) onKeyDown(event.keyCode, event)
                return true
            }
        }
    }

    /** Special keys of the on-screen keyboard, and all of a real one. */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (s.control != RemoteScreen.Control.On || keyCode == KeyEvent.KEYCODE_BACK) return super.onKeyDown(keyCode, event)
        val mods = listOfNotNull(
            Keys.CTRL.takeIf { event.isCtrlPressed },
            Keys.ALT.takeIf { event.isAltPressed },
            Keys.SUPER.takeIf { event.isMetaPressed },
        )
        Keys.of(keyCode)?.let {
            s.key(it, if (event.isShiftPressed) mods + Keys.SHIFT else mods)
            return true
        }
        val ch = event.getUnicodeChar(event.metaState and (KeyEvent.META_CTRL_MASK or KeyEvent.META_META_MASK).inv())
        // Accents waiting for their letter have the high bit.
        if (ch <= 0) return super.onKeyDown(keyCode, event)
        s.type(String(Character.toChars(ch)), mods)
        return true
    }
}

/** The member's screen over the whole phone, with a bar on top that a tap
 * shows and hides. Back closes it, which ends the session. */
@Composable
fun ScreenScreen(s: RemoteScreen, onClose: () -> Unit) {
    BackHandler { onClose() }
    val root = LocalView.current
    val activity = root.context as? Activity
    val open = s.state == RemoteScreen.State.Open
    val inControl = s.control == RemoteScreen.Control.On
    var bar by remember { mutableStateOf(true) }
    var view by remember { mutableStateOf<RemoteScreenView?>(null) }
    val typing = WindowInsets.ime.getBottom(LocalDensity.current) > 0

    // The whole screen, awake, while this shows.
    DisposableEffect(s) {
        val window = activity?.window
        val bars = window?.let { WindowCompat.getInsetsController(it, root) }
        bars?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        bars?.hide(WindowInsetsCompat.Type.systemBars())
        onDispose {
            bars?.show(WindowInsetsCompat.Type.systemBars())
            // Not on the way through a rotation, which comes back here.
            if (ClientHolder.screen !== s) activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }
    DisposableEffect(open) {
        root.keepScreenOn = open
        onDispose { root.keepScreenOn = false }
    }
    LaunchedEffect(s.landscape) {
        activity?.requestedOrientation = if (s.landscape) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        else ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    }
    LaunchedEffect(s.note) {
        if (s.note != null) {
            delay(4000)
            s.note = null
        }
    }
    LaunchedEffect(inControl) { if (!inControl) view?.hideKeyboard() }
    LaunchedEffect(open) {
        while (open) {
            s.checkRoute()
            delay(5000)
        }
    }
    LaunchedEffect(open, bar, s.control) {
        if (open && bar && s.control != RemoteScreen.Control.Asking) {
            delay(4000)
            bar = false
        }
    }

    Column(Modifier.fillMaxSize().background(Color.Black).imePadding()) {
        Box(Modifier.weight(1f).fillMaxWidth()) {
            AndroidView(
                factory = { ctx -> RemoteScreenView(ctx, s) { bar = !bar }.also { view = it } },
                modifier = Modifier.fillMaxSize(),
            )
            if (bar || !open) {
                Row(
                    Modifier.align(Alignment.TopCenter).fillMaxWidth().background(Color.Black.copy(alpha = 0.6f))
                        .displayCutoutPadding().padding(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = onClose) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Stop viewing", tint = Color.White)
                    }
                    Column(Modifier.weight(1f).padding(start = 4.dp)) {
                        Text(s.name, color = Color.White, maxLines = 1)
                        s.through?.takeIf { open }?.let {
                            Text(
                                "Through $it", color = Color.White.copy(alpha = 0.7f), maxLines = 1,
                                overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                    if (open && s.canControl) {
                        if (inControl) {
                            IconButton(onClick = { if (typing) view?.hideKeyboard() else view?.showKeyboard() }) {
                                Icon(Icons.Outlined.Keyboard, contentDescription = "Keyboard", tint = Color.White)
                            }
                        }
                        TextButton(onClick = { if (s.control == RemoteScreen.Control.Off) s.takeControl() else s.dropControl() }) {
                            Text(
                                when (s.control) {
                                    RemoteScreen.Control.Off -> "Control"
                                    RemoteScreen.Control.Asking -> "Cancel"
                                    RemoteScreen.Control.On -> "Just watch"
                                },
                                color = Color.White,
                            )
                        }
                    }
                    IconButton(onClick = { s.landscape = !s.landscape }) {
                        Icon(Icons.Outlined.ScreenRotation, contentDescription = "Turn the picture", tint = Color.White)
                    }
                }
            }
            // Taps are the member's now: this brings the bar back.
            if (inControl && !bar) {
                IconButton(
                    onClick = { bar = true },
                    modifier = Modifier.align(Alignment.TopEnd).displayCutoutPadding().padding(4.dp)
                        .background(Color.Black.copy(alpha = 0.4f), CircleShape),
                ) {
                    Icon(Icons.Outlined.MoreVert, contentDescription = "Show the bar", tint = Color.White)
                }
            }
            val said = if (s.control == RemoteScreen.Control.Asking) "Waiting for ${s.name} to approve" else s.note
            if (open && said != null) {
                Text(
                    said,
                    Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(24.dp)
                        .background(Color.Black.copy(alpha = 0.7f), CircleShape).padding(horizontal = 16.dp, vertical = 8.dp),
                    color = Color.White,
                    textAlign = TextAlign.Center,
                )
            }
            when (s.state) {
                RemoteScreen.State.Opening, RemoteScreen.State.Waiting -> Column(
                    Modifier.align(Alignment.Center).padding(32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    CircularProgressIndicator(Modifier.size(32.dp), color = Color.White)
                    Text(
                        if (s.state == RemoteScreen.State.Waiting) "Waiting for ${s.name} to approve"
                        else "Opening ${s.name}'s screen",
                        color = Color.White,
                        textAlign = TextAlign.Center,
                    )
                }
                RemoteScreen.State.Ended -> Column(
                    Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh).navigationBarsPadding().padding(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        s.endText ?: "The session ended",
                        color = MaterialTheme.colorScheme.onSurface,
                        textAlign = TextAlign.Center,
                    )
                    Button(onClick = onClose) { Text("Close") }
                }
                RemoteScreen.State.Open -> {}
            }
        }
        if (inControl && typing) KeyRow(s)
    }
}

/** The keys a phone's keyboard lacks. */
@Composable
private fun KeyRow(s: RemoteScreen) {
    Row(
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface)
            .horizontalScroll(rememberScrollState()).padding(horizontal = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val key: @Composable (String, Int) -> Unit = { label, usage ->
            TextButton(onClick = { s.key(usage) }) { Text(label) }
        }
        key("Esc", Keys.ESC)
        FilterChip(selected = s.ctrl, onClick = { s.ctrl = !s.ctrl }, label = { Text("Ctrl") })
        FilterChip(selected = s.alt, onClick = { s.alt = !s.alt }, label = { Text("Alt") })
        FilterChip(selected = s.sup, onClick = { s.sup = !s.sup }, label = { Text("Super") })
        key("Tab", Keys.TAB)
        key("←", Keys.LEFT)
        key("↑", Keys.UP)
        key("↓", Keys.DOWN)
        key("→", Keys.RIGHT)
        key("Home", Keys.HOME)
        key("End", Keys.END)
        key("PgUp", Keys.PAGE_UP)
        key("PgDn", Keys.PAGE_DOWN)
        key("Del", Keys.DELETE)
    }
}

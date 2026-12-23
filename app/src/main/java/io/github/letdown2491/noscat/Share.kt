package io.github.letdown2491.noscat

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Display
import android.view.Surface
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlin.concurrent.thread
import kotlin.math.min
import kotlin.math.roundToInt
import uniffi.noscat.AccessAnswer
import uniffi.noscat.AccessGroup
import uniffi.noscat.Event
import uniffi.noscat.NoscatClient
import uniffi.noscat.ScreenHost
import uniffi.noscat.ScreenHostEvent
import uniffi.noscat.ScreenLimits
import uniffi.noscat.ScreenRequest
import uniffi.noscat.ScreenStream

/**
 * Sharing this phone's screen with a member (0.12.0). The user turns it on
 * once; Android then asks again at every session, whatever the rules say,
 * and that cannot be skipped. A member that wants in shows up as a
 * notification, or as a question when the app is open; saying yes leads to
 * Android's own prompt, and [ShareService] sends the pictures.
 *
 * State is Compose snapshot state, on the main thread.
 */
object Share {
    /** Someone who sees the screen now. */
    data class Session(val id: ULong, val peer: String, val name: String, val controls: Boolean)

    /** A member that waits to see the screen: for our answer ([ask]), then
     * for Android's ([request] came: the rules let it in). */
    class Waiting(val peer: String, val name: String) {
        var ask: ULong? = null
        var request: ScreenRequest? = null
        /** The user said yes to us; Android asks next. */
        var approved = false
        val since = SystemClock.elapsedRealtime()
    }

    var session: Session? by mutableStateOf(null)
        private set
    /** The viewer asks for control: the request's id, and its name. */
    var controlAsk: Pair<ULong, String>? by mutableStateOf(null)
        private set
    var waiting: Waiting? by mutableStateOf(null)
        private set

    private val main = Handler(Looper.getMainLooper())
    private var ctx: Context? = null
    /** Android's yes, for the service. */
    private var consent: Pair<Int, Intent>? = null
    private var service: ShareService? = null

    private val host = object : ScreenHost {
        override fun takesInput() = Hands.instance != null

        override fun view(request: ScreenRequest) {
            main.post { wants(request) }
        }
    }

    // ---- on and off ------------------------------------------------------

    /** Any thread but the main one (it blocks): share through this client,
     * if the user wants it. */
    fun offer(context: Context, client: NoscatClient) {
        ctx = context.applicationContext
        val on = AppPrefs.shareScreen(context)
        runCatching {
            client.setAccessPrompts(on)
            client.shareScreen(if (on) host else null)
        }.onFailure { ClientHolder.logLine("could not share the screen: $it") }
    }

    /** The service that acts on input came or went: tell the members. */
    fun handsChanged() {
        val c = ClientHolder.client ?: return
        val context = ctx ?: return
        if (AppPrefs.shareScreen(context)) thread { offer(context, c) }
    }

    // ---- a member wants in -----------------------------------------------

    /** Main thread, from the client's events. */
    fun onEvent(event: Event) {
        when (event) {
            is Event.AccessRequest -> {
                val name = ClientHolder.nameOf(event.peer)
                when (event.group) {
                    AccessGroup.SCREEN -> {
                        // Android's yes for one member is not for the next.
                        drop()
                        waiting = Waiting(event.peer, name).apply { ask = event.id }
                        prompt()
                    }
                    AccessGroup.SCREEN_CONTROL -> {
                        controlAsk = event.id to name
                        promptControl(name)
                    }
                    else -> {}
                }
            }
            is Event.AccessResolved -> {
                if (controlAsk?.first == event.id) {
                    controlAsk = null
                    cancel(CONTROL)
                }
                val w = waiting
                // Answered by us: the request follows. Else it is over.
                if (w?.ask == event.id && !w.approved) drop()
            }
            is Event.ScreenOpened -> {
                session = Session(event.id, event.peer, ClientHolder.nameOf(event.peer), false)
                service?.show()
            }
            is Event.ScreenInput -> {
                session = session?.takeIf { it.id == event.id }?.copy(controls = event.on) ?: session
                service?.show()
            }
            is Event.ScreenClosed -> if (session?.id == event.id) {
                session = null
                service?.finish()
            }
            else -> {}
        }
    }

    private fun wants(request: ScreenRequest) {
        val peer = request.peer()
        val w = waiting?.takeIf { it.peer == peer && it.request == null }
        if (w != null) {
            w.request = request
            startIfReady()
        } else {
            drop()
            waiting = Waiting(peer, ClientHolder.nameOf(peer)).apply { this.request = request }
            prompt()
        }
        // The member gives up after a minute.
        main.postDelayed({ if (waiting?.request === request) drop() }, WAIT_MS)
    }

    private fun prompt() {
        val c = ctx ?: return
        val w = waiting ?: return
        if (ClientHolder.inForeground) {
            c.startActivity(ShareActivity.intent(c, named = false).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        }
        notify(
            ASK, "${w.name} wants to see this phone's screen", "Tap to continue. Android asks once more.",
            ShareActivity.intent(c, named = true), null,
        )
    }

    private fun promptControl(name: String) {
        val c = ctx ?: return
        if (ClientHolder.inForeground) {
            c.startActivity(ShareActivity.intent(c, named = false).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        }
        notify(
            CONTROL, "$name wants to control this phone", "It can do anything you can here.",
            ShareActivity.intent(c, named = false), "Allow",
        )
    }

    /** The user's yes to seeing: Android's prompt comes next. */
    fun approve() {
        val w = waiting ?: return
        w.approved = true
        cancel(ASK)
        w.ask?.let { answer(it, AccessAnswer.ONCE) }
        // The member may have gone meanwhile.
        main.postDelayed({ if (waiting === w) drop() }, WAIT_MS)
    }

    fun decline() {
        waiting?.ask?.takeIf { waiting?.approved == false }?.let { answer(it, AccessAnswer.DENY) }
        drop()
    }

    fun answerControl(yes: Boolean) {
        val (id, _) = controlAsk ?: return
        controlAsk = null
        cancel(CONTROL)
        answer(id, if (yes) AccessAnswer.ONCE else AccessAnswer.DENY)
    }

    private fun answer(id: ULong, answer: AccessAnswer) {
        val c = ClientHolder.client ?: return
        thread { runCatching { c.answerAccess(id, answer) }.onFailure { ClientHolder.logLine("answer not taken: $it") } }
    }

    /** What Android's prompt said; null for no. */
    fun consented(result: Pair<Int, Intent>?) {
        if (result == null) {
            drop()
            return
        }
        consent = result
        startIfReady()
    }

    private fun startIfReady() {
        val c = ctx ?: return
        if (consent == null || waiting?.request == null) return
        runCatching { c.startForegroundService(Intent(c, ShareService::class.java)) }.onFailure {
            ClientHolder.logLine("could not share the screen: $it")
            drop()
        }
    }

    /** Nobody waits any more. */
    private fun drop() {
        waiting?.request?.let { r -> thread { runCatching { r.refuse(); r.close() } } }
        waiting = null
        consent = null
        cancel(ASK)
    }

    /** For the service: what it starts with, once. */
    fun take(from: ShareService): Pair<Pair<Int, Intent>, ScreenRequest>? {
        val (c, r) = (consent ?: return null) to (waiting?.request ?: return null)
        waiting = null
        consent = null
        service = from
        return c to r
    }

    fun gone(from: ShareService) {
        if (service !== from) return
        service = null
        session = null
    }

    /** The user stops the session, or only its control. */
    fun stop() = act { c, s -> c.endScreen(s.id) }
    fun stopControl() = act { c, s -> c.endScreenInput(s.id) }

    private fun act(f: (NoscatClient, Session) -> Unit) {
        val c = ClientHolder.client ?: return
        val s = session ?: return
        thread { runCatching { f(c, s) } }
    }

    // ---- notifications ---------------------------------------------------

    private const val CHANNEL = "noscat-screen"
    private const val ASK = "screen"
    private const val CONTROL = "control"
    private const val WAIT_MS = 60_000L

    private fun cancel(tag: String) {
        ctx?.getSystemService(NotificationManager::class.java)?.cancel(tag, 0)
    }

    private fun notify(tag: String, title: String, text: String, open: Intent, allow: String?) {
        val c = ctx ?: return
        val m = c.getSystemService(NotificationManager::class.java)
        m.createNotificationChannel(NotificationChannel(CHANNEL, "Screen requests", NotificationManager.IMPORTANCE_HIGH))
        val b = Notification.Builder(c, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle(title)
            .setContentText(text)
            .setCategory(Notification.CATEGORY_CALL)
            .setAutoCancel(true)
            .setTimeoutAfter(WAIT_MS)
            .setContentIntent(PendingIntent.getActivity(c, tag.hashCode(), open, FLAGS))
        val no = if (tag == ASK) ShareService.DECLINE else ShareService.DECLINE_CONTROL
        b.addAction(action(c, "Don't allow", no, false))
        if (allow != null) b.addAction(action(c, allow, ShareService.ALLOW_CONTROL, true))
        // Without the notification permission nothing shows: the member
        // hears that nobody answered.
        runCatching { m.notify(tag, 0, b.build()) }
    }

    /** [secured]: a locked phone is unlocked first. */
    fun action(c: Context, label: String, what: String, secured: Boolean): Notification.Action {
        val i = Intent(c, ShareReceiver::class.java).setAction(what)
        val b = Notification.Action.Builder(null, label, PendingIntent.getBroadcast(c, 0, i, FLAGS))
        if (secured && Build.VERSION.SDK_INT >= 31) b.setAuthenticationRequired(true)
        return b.build()
    }

    private const val FLAGS = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
}

/** The notifications' buttons. Not exported: only the app's own intents. */
class ShareReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ShareService.DECLINE -> Share.decline()
            ShareService.DECLINE_CONTROL -> Share.answerControl(false)
            ShareService.ALLOW_CONTROL -> Share.answerControl(true)
            ShareService.STOP -> Share.stop()
            ShareService.STOP_CONTROL -> Share.stopControl()
        }
    }
}

/** The questions, over whatever is on the screen, and the way to Android's
 * prompt. */
class ShareActivity : ComponentActivity() {
    private val capture = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val data = r.data
        Share.consented(if (r.resultCode == Activity.RESULT_OK && data != null) r.resultCode to data else null)
        finish()
    }
    private var asking = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ThemeState.load(this)
        asking = savedInstanceState?.getBoolean("asking") ?: false
        if (asking) return // Android's prompt is up, over a new copy of this
        if (intent.getBooleanExtra(NAMED, false) && Share.waiting != null) {
            ask()
            return
        }
        setContent {
            ShareTheme {
                val control = Share.controlAsk
                val waiting = Share.waiting
                when {
                    control != null -> Question(
                        "Let ${control.second} control this phone?",
                        "It can do anything you can here, until you stop it from the notification.",
                    ) { yes ->
                        Share.answerControl(yes)
                        finish()
                    }
                    waiting != null -> Question(
                        "Show ${waiting.name} this phone's screen?",
                        "It sees everything on it, notifications too, until you stop it. Android asks once more.",
                    ) { yes ->
                        if (yes) {
                            ask()
                        } else {
                            Share.decline()
                            finish()
                        }
                    }
                    // Answered elsewhere, or the member gave up.
                    else -> androidx.compose.runtime.LaunchedEffect(Unit) { if (!asking) finish() }
                }
            }
        }
    }

    @androidx.compose.runtime.Composable
    private fun Question(title: String, text: String, answer: (Boolean) -> Unit) {
        if (asking) return
        AlertDialog(
            onDismissRequest = { answer(false) },
            title = { Text(title) },
            text = { Text(text) },
            confirmButton = { Button(onClick = { answer(true) }) { Text("Allow") } },
            dismissButton = { TextButton(onClick = { answer(false) }) { Text("Don't allow") } },
        )
    }

    private fun ask() {
        asking = true
        Share.approve()
        val m = getSystemService(MediaProjectionManager::class.java)
        capture.launch(
            // The whole screen: one app would leave the member blind, and
            // its taps landing elsewhere.
            if (Build.VERSION.SDK_INT >= 34) m.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
            else m.createScreenCaptureIntent(),
        )
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("asking", asking)
    }

    companion object {
        private const val NAMED = "named"

        /** [named]: a notification said who and what, so no question here. */
        fun intent(c: Context, named: Boolean): Intent =
            Intent(c, ShareActivity::class.java).putExtra(NAMED, named)
    }
}

/** Runs while the screen is seen: Android wants a foreground service of
 * this type, and its notification is where the user stops it. */
class ShareService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private var projection: MediaProjection? = null
    private var awake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val up = runCatching {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            } else {
                startForeground(ID, notification())
            }
        }.onFailure { ClientHolder.logLine("could not share the screen: $it") }.isSuccess
        if (projection != null) return START_NOT_STICKY
        val (consent, request) = Share.take(this) ?: run { finish(); return START_NOT_STICKY }
        val p = if (up) runCatching {
            getSystemService(MediaProjectionManager::class.java).getMediaProjection(consent.first, consent.second)
        }.onFailure { ClientHolder.logLine("Android did not hand out the screen: $it") }.getOrNull() else null
        if (p == null) {
            thread { runCatching { request.refuse(); request.close() } }
            finish()
            return START_NOT_STICKY
        }
        projection = p
        // A dark phone locks, and a locked one shares nothing.
        @Suppress("DEPRECATION")
        awake = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "noscat:screen").apply { acquire(MOST_MS) }
        val capture = Capture(this, p, request)
        p.registerCallback(object : MediaProjection.Callback() {
            // The user's own Stop in the status bar, a locked phone.
            override fun onStop() {
                capture.over = true
            }
        }, main)
        thread(name = "noscat-share") {
            runCatching { capture.run() }.onFailure { ClientHolder.logLine("sharing the screen failed: $it") }
            main.post { finish() }
        }
        return START_NOT_STICKY
    }

    /** Main thread; more than once is fine. */
    fun finish() {
        Share.gone(this)
        projection?.let { runCatching { it.stop() } }
        awake?.takeIf { it.isHeld }?.release()
        awake = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        finish()
        super.onDestroy()
    }

    /** The notification again, after a change. */
    fun show() {
        runCatching { getSystemService(NotificationManager::class.java).notify(ID, notification()) }
    }

    private fun notification(): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Screen being shared", NotificationManager.IMPORTANCE_LOW),
        )
        val s = Share.session
        val b = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle(
                when {
                    s == null -> "Starting to share this phone's screen"
                    s.controls -> "${s.name} controls this phone"
                    else -> "${s.name} sees this phone's screen"
                },
            )
            .setOngoing(true)
        if (s != null) {
            b.addAction(Share.action(this, "Stop", STOP, false))
            if (s.controls) b.addAction(Share.action(this, "Stop control", STOP_CONTROL, false))
        }
        return b.build()
    }

    companion object {
        const val DECLINE = "noscat.screen.DECLINE"
        const val DECLINE_CONTROL = "noscat.screen.DECLINE_CONTROL"
        const val ALLOW_CONTROL = "noscat.screen.ALLOW_CONTROL"
        const val STOP = "noscat.screen.STOP"
        const val STOP_CONTROL = "noscat.screen.STOP_CONTROL"
        private const val CHANNEL = "noscat-sharing"
        private const val ID = 2
        /** The screen stays on for this long at most. */
        private const val MOST_MS = 4 * 60 * 60 * 1000L
    }
}

/** One session's pictures: the screen, scaled by Android to what the viewer
 * wants, through the phone's VP8 encoder. [run] is its thread. */
private class Capture(context: Context, private val projection: MediaProjection, private val request: ScreenRequest) {
    @Volatile var over = false
    @Volatile private var limits: ScreenLimits = request.limits()
    @Volatile private var keyframe = false

    private val display = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
    private val main = Handler(Looper.getMainLooper())
    private var virtual: VirtualDisplay? = null
    private var codec: MediaCodec? = null
    private var surface: Surface? = null
    /** Android draws nothing for us without a surface. */
    private var attached = false

    private fun metrics() = DisplayMetrics().also {
        @Suppress("DEPRECATION")
        display.getRealMetrics(it)
    }

    fun run() {
        val stream = request.start() ?: return
        try {
            thread(name = "noscat-share-input") { listen(stream) }
            send(stream)
        } finally {
            over = true
            runCatching { virtual?.release() }
            dropCodec()
            runCatching { stream.end() }
            runCatching { request.close() }
        }
    }

    private fun listen(stream: ScreenStream) {
        while (true) {
            when (val e = runCatching { stream.nextEvent() }.getOrNull() ?: break) {
                is ScreenHostEvent.KeyframeWanted -> keyframe = true
                is ScreenHostEvent.Limits -> limits = e.limits
                else -> metrics().let { Hands.instance?.act(e, it.widthPixels, it.heightPixels) }
            }
        }
        over = true
    }

    private fun send(stream: ScreenStream) {
        var size = 0 to 0
        var rate = Rate(0, 0, 0L)
        var looked = 0L
        val info = MediaCodec.BufferInfo()
        while (!over) {
            val now = SystemClock.elapsedRealtime()
            val wanted = limits
            if (now - looked >= LOOK_MS || size.first == 0) {
                looked = now
                val m = metrics()
                val fitted = fit(m.widthPixels, m.heightPixels, wanted.maxWidth.toInt(), wanted.maxHeight.toInt())
                if (fitted != size && wanted.maxFps.toInt() > 0) {
                    size = fitted
                    rate = Rate(size.first, size.second, now)
                    // A new encoder starts with a keyframe.
                    keyframe = false
                    restart(size.first, size.second, m.densityDpi, rate.kbps)
                    stream.format(size.first.toUShort(), size.second.toUShort())
                }
            }
            val paused = wanted.maxFps.toInt() == 0
            val behind = !stream.ready()
            attach(!paused && !behind)
            if (!paused) rate.note(behind, now)?.let { set(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, it * 1000) }
            if (keyframe && !paused) {
                keyframe = false
                set(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                redraw()
            }
            val c = codec
            if (c == null) {
                Thread.sleep(WAIT_US / 1000)
                continue
            }
            val i = c.dequeueOutputBuffer(info, WAIT_US)
            if (i < 0) continue
            val data = ByteArray(info.size)
            c.getOutputBuffer(i)?.apply { position(info.offset) }?.get(data)
            c.releaseOutputBuffer(i, false)
            if (info.size == 0 || info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) continue
            if (!stream.send(info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0, data)) break
        }
    }

    /** While the viewer is behind or paused Android draws no pictures for
     * it; with the surface back it draws the whole screen at once. */
    private fun attach(on: Boolean) {
        if (on == attached || virtual == null) return
        attached = on
        virtual?.surface = if (on) surface else null
    }

    /** A still screen makes no new picture by itself. */
    private fun redraw() {
        if (!attached) return
        attach(false)
        attach(true)
    }

    private fun restart(width: Int, height: Int, density: Int, kbps: Int) {
        virtual?.surface = null
        attached = false
        dropCodec()
        val c = encoder(width, height, kbps)
        val s = c.createInputSurface()
        c.start()
        codec = c
        surface = s
        val v = virtual
        if (v != null && Build.VERSION.SDK_INT >= 34) {
            // One virtual display for each yes of the user.
            v.resize(width, height, density)
            v.surface = s
        } else {
            v?.release()
            virtual = projection.createVirtualDisplay(
                "Noscat", width, height, density, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, s, null, main,
            )
        }
        attached = true
    }

    private fun encoder(width: Int, height: Int, kbps: Int): MediaCodec {
        val plain = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_VP8, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, kbps * 1000)
            setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
            // Keyframes only when asked for.
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, -1)
        }
        val tuned = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_VP8, width, height).apply {
            for (k in listOf(
                MediaFormat.KEY_COLOR_FORMAT, MediaFormat.KEY_BIT_RATE, MediaFormat.KEY_FRAME_RATE,
                MediaFormat.KEY_I_FRAME_INTERVAL,
            )) setInteger(k, plain.getInteger(k))
            setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            // The same picture again after a change: it gets sharper.
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 150_000)
            if (Build.VERSION.SDK_INT >= 29) setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, FPS.toFloat())
        }
        val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_VP8)
        try {
            try {
                c.configure(tuned, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            } catch (_: IllegalArgumentException) {
                c.reset()
                c.configure(plain, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            }
        } catch (e: Exception) {
            c.release()
            throw e
        }
        return c
    }

    private fun set(key: String, value: Int) {
        runCatching { codec?.setParameters(Bundle().apply { putInt(key, value) }) }
    }

    private fun dropCodec() {
        codec?.let { runCatching { it.stop() }; runCatching { it.release() } }
        codec = null
        surface?.release()
        surface = null
    }

    private companion object {
        const val FPS = 30
        /** How often to look for a turned screen or new limits. */
        const val LOOK_MS = 200L
        const val WAIT_US = 10_000L
    }
}

/** The size to send a [width] by [height] screen at, inside the viewer's
 * limits (0: any), with the same shape and even sides, never larger. */
internal fun fit(width: Int, height: Int, maxWidth: Int, maxHeight: Int): Pair<Int, Int> {
    fun limit(m: Int) = if (m == 0) LONGEST else min(m, LONGEST)
    val scale = min(1.0, min(limit(maxWidth).toDouble() / width, limit(maxHeight).toDouble() / height))
    fun side(s: Int) = ((s * scale).roundToInt() and 1.inv()).coerceAtLeast(SMALLEST)
    return side(width) to side(height)
}

private const val LONGEST = 2560
private const val SMALLEST = 32

/** The bitrate, as on the desktop: down quickly while the viewer cannot
 * keep up, back up slowly once it can. */
internal class Rate(width: Int, height: Int, now: Long) {
    private val most = (width.toLong() * height * 30 * 12 / 100_000).coerceIn(1_000, 16_000).toInt()
    var kbps = most
        private set
    private var behindSince: Long? = null
    private var changed = now

    /** The new rate, when it changes. */
    fun note(behind: Boolean, now: Long): Int? {
        val next = if (behind) {
            val since = behindSince ?: now.also { behindSince = it }
            if (now - maxOf(since, changed) < BEHIND_MS) return null
            maxOf(kbps * 7 / 10, LEAST)
        } else {
            behindSince?.let { if (now - it >= BEHIND_MS) changed = now }
            behindSince = null
            if (now - changed < STEADY_MS) return null
            min(kbps * 5 / 4, most)
        }
        changed = now
        if (next == kbps) return null
        kbps = next
        return next
    }

    private companion object {
        const val BEHIND_MS = 250L
        const val STEADY_MS = 4_000L
        const val LEAST = 400
    }
}

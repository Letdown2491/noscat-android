package io.github.letdown2491.noscat

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONArray
import org.json.JSONObject
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import uniffi.noscat.MeshMember
import uniffi.noscat.MemberState
import uniffi.noscat.meshLeave
import uniffi.noscat.meshMembers
import uniffi.noscat.meshSync
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import uniffi.noscat.AccessGroup
import uniffi.noscat.AccessRule
import uniffi.noscat.AccessRules
import uniffi.noscat.Event
import uniffi.noscat.EventListener
import uniffi.noscat.ForwardInfo
import uniffi.noscat.MeshService
import uniffi.noscat.NoscatClient
import uniffi.noscat.RelayStatus
import uniffi.noscat.generateIdentity
import uniffi.noscat.ScreenLimits
import uniffi.noscat.ScreenOffer
import java.io.File

/**
 * Holds the running client across activity recreations. Events arrive on a
 * Rust thread; everything is hopped to the main thread here and exposed as
 * Compose snapshot state, so screens can just read it.
 */
object ClientHolder {
    /** One line per client event, newest first (Compose observable). */
    val log = mutableStateListOf<String>()

    /** The running client, or null while (re)starting or disconnected
     * (Compose observable). */
    var client: NoscatClient? by mutableStateOf(null)
        private set

    /** Disconnected on purpose: a member, but not running until the user
     * reconnects (Compose observable). */
    var offline by mutableStateOf(false)
        private set

    /** This device's npub, read off the main thread once at start: even a
     * trivial FFI getter must not run during composition, where it can
     * stall behind the node's relay work and ANR the app. */
    var myNpub: String? by mutableStateOf(null)
        private set

    /** The mesh's name, read off the main thread at start and on each
     * roster sync, and kept in prefs so it shows offline (Compose
     * observable). */
    var meshName: String? by mutableStateOf(null)
        private set

    /** When the node last came up: online members without a connection
     * read "connecting" rather than amber for [CONNECT_GRACE_MS], since
     * the first dial round is still running. */
    var upSince: Long by mutableStateOf(0L)
        private set

    /** One full dial round: the client re-dials online members every 30 s. */
    const val CONNECT_GRACE_MS = 45_000L

    /** Blocking (an FFI call): off the main thread; the name is applied
     * on it. */
    private fun readMeshName(c: NoscatClient) {
        val name = runCatching { c.meshName() }.getOrNull()?.takeIf { it.isNotBlank() } ?: return
        onMain {
            if (name != meshName) {
                meshName = name
                appContext?.let { AppPrefs.setMeshName(it, name) }
            }
        }
    }

    /** Run [f] on the main thread: now when already there, else posted
     * (in order). Compose state is written there only (AGENTS.md). */
    private fun onMain(f: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) f() else main.post(f)
    }

    /** Transfers, oldest first: this run's live ones plus the saved
     * history (the Sent list, and who sent each received file). Main
     * thread only. */
    val transfers = mutableStateListOf<TransferEntry>()

    /** Increments whenever a received file lands, so the inbox re-lists. */
    var inboxVersion by mutableStateOf(0)
        private set

    /** The mesh dir the running client is scoped to, or null (standalone). */
    var meshDir: String? = null
        private set

    /**
     * Last known mesh roster, cached across navigation AND restarts: the
     * device list renders from disk at startup. The FFI's member fetch
     * does a relay advert round-trip per device, so the list must never
     * wait on it; the background sync updates the cache in place.
     */
    var roster: List<MeshMember>? by mutableStateOf(null)
        private set

    private val rosterFile: File
        get() = File(appContext!!.filesDir, "members.json")

    /** Epoch ms when [roster]'s lastSeenSecs were measured (persisted
     * alongside the roster), so cached presence can be aged forward. */
    var rosterAgeBase = 0L
        private set

    /** One thread writes the app's files, in order (a burst of saves
     * cannot land out of order), each atomically: AtomicFile keeps the
     * previous file until the new one is whole, so a kill mid-write loses
     * the change, never the history. */
    private val writer = java.util.concurrent.Executors.newSingleThreadExecutor()

    private fun writeLater(f: File, text: String) = writer.execute {
        val af = android.util.AtomicFile(f)
        runCatching {
            val out = af.startWrite()
            try {
                out.write(text.toByteArray())
                af.finishWrite(out)
            } catch (e: Throwable) {
                af.failWrite(out)
                throw e
            }
        }.onFailure { Log.w("noscat", "could not save ${f.name}: $it") }
    }

    /** Delete a file [writeLater] writes, after the writes already queued. */
    private fun deleteLater(f: File) = writer.execute { android.util.AtomicFile(f).delete() }

    /** Read a file [writeLater] wrote (restoring its backup when a write
     * was cut short). */
    private fun readFile(f: File): String = String(android.util.AtomicFile(f).readFully())

    /** Refresh the cached roster (after a successful member fetch). Main
     * thread. */
    fun cacheRoster(list: List<MeshMember>) {
        roster = list
        rosterAgeBase = System.currentTimeMillis()
        // Let in by another device: nothing left to approve here.
        joinRequests.filter { r -> !r.approving && list.any { it.npub == r.npub } }.forEach { declineJoin(it.npub) }
        runCatching {
            val arr = JSONArray()
            list.forEach { m ->
                arr.put(JSONObject().apply {
                    put("npub", m.npub)
                    put("admin", m.admin)
                    put("thisDevice", m.thisDevice)
                    put("reachable", m.reachable)
                    put("control", m.control)
                    put("screen", m.screen.name)
                    put("state", m.state.name)
                    m.name?.let { put("name", it) } ?: put("name", JSONObject.NULL)
                    m.lastSeenSecs?.let { put("lastSeenSecs", it.toLong()) }
                        ?: put("lastSeenSecs", JSONObject.NULL)
                })
            }
            writeLater(
                rosterFile,
                JSONObject().apply {
                    put("fetchedAt", rosterAgeBase)
                    put("members", arr)
                }.toString(),
            )
        }
    }

    /** The cached roster and when it was fetched (any thread). */
    private fun readRoster(): Pair<List<MeshMember>, Long>? = runCatching {
        val o = JSONObject(readFile(rosterFile))
        val fetchedAt = o.optLong("fetchedAt", 0L)
        val arr = o.getJSONArray("members")
        val list = List(arr.length()) { i ->
            val m = arr.getJSONObject(i)
            MeshMember(
                npub = m.getString("npub"),
                name = if (m.isNull("name")) null else m.getString("name"),
                lastSeenSecs = if (m.isNull("lastSeenSecs")) null
                    else m.getLong("lastSeenSecs").toULong(),
                // Recomputed from the aged lastSeenSecs where shown.
                online = false,
                admin = m.optBoolean("admin", true),
                thisDevice = m.optBoolean("thisDevice", false),
                reachable = m.optBoolean("reachable", false),
                // Live state, never saved.
                reached = false,
                control = m.optBoolean("control", false),
                screen = runCatching { ScreenOffer.valueOf(m.optString("screen")) }.getOrDefault(ScreenOffer.NONE),
                // Live state, never saved: the running client says.
                connected = false,
                services = emptyList(),
                state = runCatching { MemberState.valueOf(m.optString("state")) }
                    .getOrDefault(MemberState.ACTIVE),
            )
        }
        list to fetchedAt
    }.getOrNull()

    /** True while a roster sync runs, for the pull-to-refresh spinner. */
    var syncing by mutableStateOf(false)
        private set

    /** Serializes roster syncs and invalidates the refresh loop of a
     * stopped client. */
    private val syncGen = AtomicInteger(0)
    private val syncBusy = AtomicBoolean(false)

    /**
     * Sync the roster from the relays: meshSync for membership, then the
     * per-device advert fetch (names, lastSeenSecs presence) that
     * meshSync skips. Runs on its own thread; UI just observes [roster].
     * Cheap no-op when nothing is running or a sync is already out.
     */
    fun syncRoster(waitSecs: ULong = 5uL) {
        val dir = meshDir ?: return
        // meshSync would run the device just for the call: never while
        // disconnected (or mid-forget).
        if (client == null) return
        if (!syncBusy.compareAndSet(false, true)) return
        val gen = syncGen.get()
        onMain { syncing = true }
        Thread {
          try {
            val res = runCatching { meshSync(dir, waitSecs, null) }
                // meshSync returns membership only (no advert data);
                // enrich with names and presence from the per-device
                // advert fetch, keeping the membership from meshSync on
                // the rare failure.
                .mapCatching { synced ->
                    runCatching { meshMembers(dir, null) }
                        .onSuccess { l ->
                            logLine(
                                "enriched ${l.count { it.name != null }}/" +
                                    "${l.size} member adverts",
                            )
                        }
                        .getOrDefault(synced)
                }
            // A disconnect or forget meanwhile: this is the old mesh's view.
            if (gen != syncGen.get()) return@Thread
            res.fold(
                { fetched ->
                    val elapsedSecs =
                        ((System.currentTimeMillis() - rosterAgeBase)
                            .coerceAtLeast(0) / 1000).toULong()
                    val list = mergeRoster(fetched, roster, elapsedSecs, myNpub)
                    onMain { if (gen == syncGen.get()) cacheRoster(list) }
                    client?.let(::readMeshName)
                },
                { logLine("sync failed: ${it.message}") },
            )
          } finally {
            // Last: forget waits on this before deleting the directory,
            // and must not race the results being applied.
            onMain { syncing = false }
            syncBusy.set(false)
          }
        }.start()
    }

    /**
     * Refresh the roster on a timer for as long as this client runs.
     * Never tied to navigation: screens observe [roster], so freshness
     * arrives whether or not a list is on screen. One sync fires as
     * soon as the node listens (a sync before that sees nothing).
     */
    private fun startRosterSyncLoop() {
        val gen = syncGen.incrementAndGet()
        Thread {
            try {
                while (syncGen.get() == gen) {
                    if (nodeUp) syncRoster()
                    Thread.sleep(120_000)
                }
            } catch (_: InterruptedException) {
            }
        }.apply { isDaemon = true; start() }
    }

    /** Chat history per peer npub (in memory, oldest first). */
    val chats = HashMap<String, SnapshotStateList<ChatMsg>>()

    /** Messages kept per conversation in chats.json. */
    private const val CHAT_KEEP = 500

    private fun chatsFile(): File? =
        appContext?.let { File(it.noBackupFilesDir, "chats.json") }

    /** The saved conversations (any thread; [init] applies them on main). */
    private fun readChats(): Map<String, List<ChatMsg>> {
        val f = chatsFile() ?: return emptyMap()
        return runCatching {
            val o = JSONObject(readFile(f))
            o.keys().asSequence().associateWith { peer ->
                val a = o.getJSONArray(peer)
                (0 until a.length()).map {
                    val m = a.getJSONObject(it)
                    ChatMsg(
                        text = m.getString("text"),
                        outgoing = m.getBoolean("out"),
                        failed = m.optBoolean("failed"),
                        delivered = m.optBoolean("delivered"),
                        at = m.getLong("at"),
                    )
                }
            }
        }.getOrDefault(emptyMap())
    }

    private val saveChats = Runnable {
        val json = JSONObject()
        for ((peer, msgs) in chats) {
            if (msgs.isEmpty()) continue
            val a = JSONArray()
            msgs.takeLast(CHAT_KEEP).forEach {
                a.put(
                    JSONObject().put("text", it.text).put("out", it.outgoing)
                        .put("failed", it.failed).put("delivered", it.delivered).put("at", it.at),
                )
            }
            json.put(peer, a)
        }
        val text = json.toString()
        val f = chatsFile() ?: return@Runnable
        writeLater(f, text)
    }

    /** Save the chats soon (coalesces a burst of messages into one write). */
    private fun chatsChanged() {
        main.removeCallbacks(saveChats)
        main.postDelayed(saveChats, 500)
    }

    /** The conversation on screen, if any, and whether the app is in the
     * foreground: a message there needs no notification. */
    var visibleChat: String? by mutableStateOf(null)
    @Volatile var inForeground = false

    /** A device asking to join (it scanned this phone's QR). */
    data class JoinReq(
        val npub: String,
        val name: String?,
        val code: String,
        val approving: Boolean = false,
        val asked: Long = SystemClock.elapsedRealtime(),
    )

    /** Forget requests nobody answered in 15 minutes: the device that asked
     * gave up by then. Main thread. */
    private fun dropOldJoinRequests() {
        val now = SystemClock.elapsedRealtime()
        joinRequests.filter { !it.approving && now - it.asked >= JOIN_REQUEST_MS }.forEach { declineJoin(it.npub) }
        if (joinRequests.isNotEmpty()) main.postDelayed(::dropOldJoinRequests, 60_000)
    }

    /** Join requests waiting for Approve or Decline. Main thread. */
    val joinRequests = mutableStateListOf<JoinReq>()

    /** Invite a device that asked to join. */
    fun approveJoin(npub: String) {
        val c = client ?: return
        val i = joinRequests.indexOfFirst { it.npub == npub }
        if (i < 0 || joinRequests[i].approving) return
        joinRequests[i] = joinRequests[i].copy(approving = true)
        Thread {
            val res = runCatching { c.invite(npub) }
            val err = res.exceptionOrNull()
            main.post {
                if (err == null) {
                    if (res.getOrNull() == false) {
                        // Added, but no relay took the invitation yet; the
                        // client resends it while it runs.
                        appContext?.let {
                            toast(it, "Added; its invitation hasn't gone out yet and is retried while Noscat runs")
                        }
                    }
                    joinRequests.removeAll { it.npub == npub }
                    Notifier.cancelJoin(appContext, npub)
                    syncRoster()
                } else {
                    val j = joinRequests.indexOfFirst { it.npub == npub }
                    if (j >= 0) joinRequests[j] = joinRequests[j].copy(approving = false)
                    logLine("invite failed: $err")
                    appContext?.let { toast(it, "Invite failed: ${scrub(err.message ?: err.toString())}") }
                }
            }
        }.start()
    }

    /** Ignore a join request; the device can ask again. */
    fun declineJoin(npub: String) {
        joinRequests.removeAll { it.npub == npub }
        Notifier.cancelJoin(appContext, npub)
    }

    /** A member's name for user-facing text, never its npub. */
    fun nameOf(npub: String): String =
        roster?.firstOrNull { it.npub == npub }?.name?.takeIf { it.isNotBlank() } ?: "a device"

    /** Replace npubs in a message with member names. */
    fun scrub(text: String): String =
        Regex("npub1[0-9a-z]{20,}").replace(text) { nameOf(it.value) }


    /** What the user hears about an event: a pop-up in the foreground, a
     * notification otherwise (and always for chat and join requests). */
    private fun announce(event: Event) {
        val ctx = appContext ?: return
        when (event) {
            is Event.ChatMessage -> {
                if (!(inForeground && visibleChat == event.peer)) {
                    Notifier.chat(ctx, event.peer, nameOf(event.peer), event.text)
                }
            }
            is Event.TransferDone -> {
                val t = transfers.lastOrNull { it.live && it.id == event.id.toLong() }
                val name = File(event.path).name
                if (t?.incoming == true) {
                    if (inForeground) toast(ctx, "Received $name from ${nameOf(event.peer)}", long = true)
                    else Notifier.file(ctx, "Received $name", "from ${nameOf(event.peer)}")
                }
                // A finished send shows on the device's row and in its
                // conversation; no toast.
            }
            is Event.TransferFailed -> {
                val text = "File transfer failed: ${scrub(event.error)}"
                if (inForeground) toast(ctx, text, long = true) else Notifier.file(ctx, "File transfer failed", scrub(event.error))
            }
            is Event.TransferPartial ->
                if (inForeground) toast(ctx, "${partialShownName(event.path)} is incomplete; sending it again resumes it", long = true)
            is Event.JoinRequest ->
                if (joinRequests.any { it.npub == event.peer }) Notifier.join(ctx, event.peer, event.name)
            else -> {}
        }
    }

    /** Unread chat count per peer npub (Compose observable). */
    val unread = mutableStateMapOf<String, Int>()

    /** Port forwards this device is running (the Services list): rows
     * created from device dialogs, reconciled by ForwardStopped. */
    val forwards = mutableStateListOf<ForwardInfo>()

    /** The service each forward to a named service reaches, by forward
     * id, for its row ("reaches ssh on server"). */
    val forwardServices = mutableStateMapOf<ULong, String>()

    /** Every other member's services (0.8.0), members in roster order,
     * each with the URL a browser here opens it at. Refreshed when the
     * node comes up and on ServicesChanged. The phone offers none. */
    val meshServices = mutableStateListOf<MeshService>()

    /** A name served by backup hosts (0.10.0), with where it opens and
     * the host serving it now. */
    data class SharedRow(
        val service: uniffi.noscat.SharedService,
        val url: String?,
        val serving: uniffi.noscat.SharedHost?,
    )

    /** Names served by backup hosts, kept on this phone (0.10.0). */
    val shared = mutableStateListOf<SharedRow>()

    private const val JOIN_REQUESTS_MAX = 16

    /** How long a device that asks to join is shown; it asks again while it waits. */
    private const val JOIN_REQUEST_MS = 15 * 60_000L

    /** Peers a clipboard share is in flight to (main thread only);
     * ChatDelivered for one of these completes a share (and toasts)
     * rather than a chat bubble. */
    private val pendingClipboard = mutableSetOf<String>()

    /** Main thread: settle the newest outgoing bubble to [peer] still
     * pending (never one already delivered or failed). */
    private fun settleNewestPending(peer: String, settle: (ChatMsg) -> ChatMsg) {
        val msgs = chats[peer] ?: return
        val idx = msgs.indexOfLast { it.outgoing && !it.delivered && !it.failed }
        if (idx >= 0) {
            msgs[idx] = settle(msgs[idx])
            chatsChanged()
        }
    }

    /** True once the node is listening on the relays. Until this flips,
     * relay-backed work (advert lookups, roster sync) returns nothing:
     * connecting to the relays can take tens of seconds, so screens must
     * not assume a sync at app start saw anything. */
    var nodeUp by mutableStateOf(false)
        private set

    /** Total unread chat messages, for the bottom-nav badge. */
    val unreadTotal: Int get() = unread.values.sum()

    private val main = Handler(Looper.getMainLooper())
    private var appContext: Context? = null

    /** How a transfer stands. */
    enum class TransferStatus { ACTIVE, DONE, PARTIAL, FAILED, CANCELLED }

    /** A file transfer, either direction, live or from the history. */
    data class TransferEntry(
        /** The client's transfer id. Ids restart with every client, so
         * events only ever match a [live] entry. */
        val id: Long,
        val live: Boolean,
        val peer: String,
        val name: String,
        /** Source of a send; the final file of a finished receive. */
        val path: String?,
        val incoming: Boolean,
        val sent: Long,
        val total: Long,
        val status: TransferStatus,
        val at: Long = System.currentTimeMillis(),
    ) {
        val percent: Int
            get() = if (total <= 0) 0 else ((sent * 100 / total).coerceAtMost(100)).toInt()

        fun toJson(): JSONObject = JSONObject()
            .put("id", id).put("peer", peer).put("name", name).put("path", path ?: JSONObject.NULL)
            .put("incoming", incoming).put("sent", sent).put("total", total)
            .put("status", status.name).put("at", at)

        companion object {
            fun fromJson(o: JSONObject) = TransferEntry(
                id = o.getLong("id"),
                live = false,
                peer = o.getString("peer"),
                name = o.getString("name"),
                path = if (o.isNull("path")) null else o.getString("path"),
                incoming = o.getBoolean("incoming"),
                sent = o.getLong("sent"),
                total = o.getLong("total"),
                // Whatever was running when the app last stopped did not finish.
                status = TransferStatus.valueOf(o.getString("status"))
                    .let { if (it == TransferStatus.ACTIVE) TransferStatus.FAILED else it },
                at = o.getLong("at"),
            )
        }
    }

    /** Sent entries kept in the history. */
    const val SENT_KEEP = 100
    /** Received entries kept (only to name the sender of inbox files). */
    private const val RECEIVED_KEEP = 500

    private fun transfersFile(): File? =
        appContext?.let { File(it.noBackupFilesDir, "transfers.json") }

    /** The saved transfer history (any thread; [init] applies it on main). */
    private fun readTransfers(): List<TransferEntry> {
        val f = transfersFile() ?: return emptyList()
        return runCatching {
            val a = JSONArray(readFile(f))
            (0 until a.length()).map { TransferEntry.fromJson(a.getJSONObject(it)) }
        }.getOrDefault(emptyList())
    }

    /** Trim to the caps and save. Main thread. */
    private fun persistTransfers() {
        for ((incoming, keep) in listOf(false to SENT_KEEP, true to RECEIVED_KEEP)) {
            var drop = transfers.count { it.incoming == incoming } - keep
            if (drop <= 0) continue
            val it = transfers.listIterator()
            while (drop > 0 && it.hasNext()) {
                val t = it.next()
                if (t.incoming == incoming && t.status != TransferStatus.ACTIVE) {
                    it.remove()
                    drop--
                }
            }
        }
        val json = JSONArray().apply { transfers.forEach { put(it.toJson()) } }.toString()
        val f = transfersFile() ?: return
        writeLater(f, json)
    }

    /** Update the live entry for a client transfer id (main thread). */
    private fun updateLive(id: Long, change: (TransferEntry) -> TransferEntry): Boolean {
        val i = transfers.indexOfLast { it.live && it.id == id }
        if (i < 0) return false
        transfers[i] = change(transfers[i])
        return true
    }

    /** Rename this device: saved for the next start, and the running
     * client tells the members now (no restart, connections stay up).
     * Blocking: it publishes an advert. */
    fun rename(context: Context, name: String) {
        AppPrefs.setDeviceName(context, name)
        val c = client ?: return
        runCatching { c.setDeviceName(name) }
            .onFailure { logLine("rename not sent: $it") }
        syncRoster()
    }

    /** Clear the Sent history (active sends stay). */
    fun clearSent() {
        transfers.removeAll { !it.incoming && it.status != TransferStatus.ACTIVE }
        persistTransfers()
    }

    /** Who sent an inbox file, when this app received it. */
    fun senderOf(file: File): String? = transfers.lastOrNull {
        it.incoming && it.status == TransferStatus.DONE && it.path == file.absolutePath
    }?.peer

    /** One chat bubble. Outgoing messages are optimistic; failure marks them. */
    data class ChatMsg(
        val text: String,
        val outgoing: Boolean,
        val failed: Boolean = false,
        /** Outgoing only: the member acknowledged it (ChatDelivered). */
        val delivered: Boolean = false,
        val at: Long = System.currentTimeMillis(),
    )

    /** Opened once [init]'s background work (storage key, saved state)
     * is done: nothing may start a client before the storage key is set,
     * or the sealed device files would not open. */
    private val ready = java.util.concurrent.CountDownLatch(1)

    /** Call before anything else, on the main thread, from the activity
     * and the service (a sticky restart brings the service up without the
     * activity). Only the first call loads state: a second must not drop
     * live transfers. The slow part (the Keystore, reading the saved
     * state) runs on a thread of its own: the first frame does not wait
     * for it, and client starts do. */
    fun init(context: Context) {
        if (appContext != null) return
        appContext = context.applicationContext
        meshName = AppPrefs.meshName(context)
        watchNetwork(context.applicationContext)
        val app = context.applicationContext
        kotlin.concurrent.thread(name = "noscat-init") {
            try {
                loadInBackground(app)
            } finally {
                ready.countDown()
            }
        }
    }

    private fun loadInBackground(context: Context) {
        // Debug builds log noscat's start and connections to a file
        // (adb pull from the app's files dir): phones have no stderr.
        if (context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            runCatching {
                uniffi.noscat.startDebugLog(
                    java.io.File(context.filesDir, "noscat-debug.log").path,
                    "noscat_core=debug,noscat_client=debug,nostr_sdk=info,fips_core=warn,openmls=off",
                )
            }
        }
        // Seal the device files (identity, mesh state) before anything
        // touches the device dir; plain ones from before migrate.
        val keyBegan = android.os.SystemClock.elapsedRealtime()
        when (val k = runCatching { IdentityStore.storageKey(context) }
            .getOrElse { IdentityStore.StorageKeyResult.Unreadable(it) }) {
            is IdentityStore.StorageKeyResult.Ok -> uniffi.noscat.setStorageKey(k.key)
            is IdentityStore.StorageKeyResult.Unreadable ->
                logLine("storage key unreadable, the device files stay sealed: ${k.error}")
        }
        logLine("storage key read in ${android.os.SystemClock.elapsedRealtime() - keyBegan} ms")
        val cached = readRoster()
        val saved = readChats()
        val history = readTransfers()
        // Applied on main before the client can start (it waits for
        // `ready` below), so no event lands ahead of the saved state.
        main.post {
            cached?.let { (list, fetchedAt) ->
                rosterAgeBase = fetchedAt
                if (roster == null) roster = list.displayOrder()
            }
            for ((peer, msgs) in saved) chatWith(peer).addAll(0, msgs)
            transfers.addAll(0, history)
        }
    }

    /** The default network the client last saw, to tell a real switch
     * (Wi-Fi to cellular and back) from repeat callbacks. */
    private var lastNetwork: android.net.Network? = null
    private var lastAddrs: Set<String?>? = null

    /**
     * Tell the client when the default network changes. Its paths and
     * connections were made from the old address; without this they take
     * minutes to time out (a chat sent right after turning Wi-Fi off
     * failed, and the next one worked about two minutes later).
     */
    private fun watchNetwork(context: Context) {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        runCatching {
            cm.registerDefaultNetworkCallback(object : android.net.ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: android.net.Network) {
                    if (lastNetwork != null && lastNetwork != network) notifyNetworkChanged("switched network")
                    if (lastNetwork != network) lastAddrs = null
                    lastNetwork = network
                }

                override fun onLinkPropertiesChanged(
                    network: android.net.Network,
                    linkProperties: android.net.LinkProperties,
                ) {
                    // Same network, new addresses (a DHCP renewal, a new
                    // IPv6 address). The first report after a switch or
                    // at start only records them.
                    if (network != lastNetwork) return
                    val addrs = linkProperties.linkAddresses.map { it.address.hostAddress }.toSet()
                    if (lastAddrs != null && lastAddrs != addrs) notifyNetworkChanged("addresses changed")
                    lastAddrs = addrs
                }
            })
        }.onFailure { logLine("cannot watch the network: $it") }
    }

    private fun notifyNetworkChanged(why: String) {
        val c = client ?: return
        logLine("network: $why")
        Thread { runCatching { c.networkChanged() } }.start()
    }

    /**
     * Computes the identity and mesh state from prefs and starts (or
     * returns) the client. Blocking FFI work: run it off the main thread.
     * After joining a mesh, the phone's mesh identity is its mesh
     * device identity; before that it is the standalone app identity.
     */
    fun startFromPrefs(context: Context): NoscatClient? {
        // Fall back to standalone when the stored mesh dir is gone
        // (uninstalled data, cleared prefs, a disconnect that raced a crash).
        val stored = AppPrefs.meshDir(context)
        val dir = when {
            stored != null && File(stored).exists() -> stored
            else -> {
                if (stored != null) AppPrefs.setMeshDir(context, null)
                null
            }
        }
        offline = dir != null && AppPrefs.disconnected(context)
        if (offline) return null
        val secret = when {
            // The device dir's own identity: the client reads it (the file
            // is sealed under the storage key, so the app never does).
            dir != null -> null
            else -> IdentityStore.load(context) ?: generateIdentity().secretHex.also {
                IdentityStore.save(context, it)
            }
        }
        return getOrStart(secret, dir).also {
            // Trash from the previous session never survived an undo.
            purgeInboxTrash(context)
        }
    }

    fun logLine(line: String) {
        // Logged once, on the main thread (a line from another thread
        // comes back here through the post).
        if (Looper.myLooper() == Looper.getMainLooper()) {
            Log.d("noscat", line)
            log.add(0, line)
            if (log.size > 200) log.removeAt(log.size - 1)
        } else {
            main.post { logLine(line) }
        }
    }

    /**
     * Starts (or returns) the running client. Blocking FFI call, so run it off
     * the main thread. Returns null and logs when the native side fails.
     * `meshDir` is the joined device directory (its mesh decides who can
     * reach this phone), or null before joining. With a mesh, the client
     * also runs node mode: inbound files land in the app inbox on their
     * own, and chat messages arrive as events: no arming.
     */
    @Synchronized
    fun getOrStart(secretHex: String?, meshDir: String? = null): NoscatClient? {
        client?.let { return it }
        // Never on the main thread (it blocks): the storage key first.
        ready.await()
        val began = android.os.SystemClock.elapsedRealtime()
        return try {
            val c = NoscatClient(
                uniffi.noscat.ClientConfig(
                    identitySecret = secretHex,
                    relays = null,
                    meshDir = meshDir,
                    // Peer-facing friendly name: the device model reads far
                    // better than an npub (or Android's "localhost" hostname).
                    deviceName = AppPrefs.deviceName(appContext!!)
                        ?.takeIf { it.isNotBlank() }
                        ?: android.os.Build.MODEL.takeIf { it.isNotBlank() },
                    listenPort = null,
                ),
                object : EventListener {
                    override fun onEvent(event: Event) {
                        if (event !is Event.TerminalOutput) logLine(render(event))
                        // State is the main thread's (rule 5): this is the
                        // Rust callback thread.
                        main.post {
                            onEventState(event)
                            // Transfers, chats and join requests complete out
                            // of band: a pop-up or a notification, with names.
                            // Posted so it runs after onEventState's updates.
                            main.post { announce(event) }
                        }
                    }
                },
            )
            client = c
            val npub = runCatching { c.npub() }.getOrNull()
            onMain { myNpub = npub }
            if (meshDir != null) readMeshName(c)
            this.meshDir = meshDir
            val took = android.os.SystemClock.elapsedRealtime() - began
            logLine(
                (if (meshDir != null) "client started (mesh joined)" else "client started") + " in $took ms",
            )
            if (meshDir != null) {
                // Node mode: publish the advert and dispatch inbound streams
                // (files -> inbox, chat -> events) until the client drops.
                Thread {
                    try {
                        val out = outDir()
                        Share.offer(appContext!!, c)
                        c.up(out, null)
                        // Restarted or disconnected meanwhile: this client
                        // is not the one running.
                        if (client !== c) return@Thread
                        onMain {
                            if (client !== c) return@onMain
                            upSince = System.currentTimeMillis()
                            nodeUp = true
                            // After nodeUp: the loop's first round syncs.
                            startRosterSyncLoop()
                        }
                        refreshServices()
                        logLine("node up: files arrive in the inbox automatically")
                    } catch (t: Throwable) {
                        logLine("node failed to start: $t")
                    }
                }.start()
            }
            c
        } catch (t: Throwable) {
            logLine("client failed to start: $t")
            null
        }
    }

    /** The directory inbound files land in (the inbox). */
    fun outDir(): String {
        val ctx = appContext ?: error("ClientHolder.init not called")
        return inboxDir(ctx).absolutePath
    }

    /** Keeps the transfer progress and chat state in step with the events. */
    private fun onEventState(event: Event) {
        when (event) {
            is Event.TransferStarted -> main.post {
                val id = event.id.toLong()
                if (!updateLive(id) { it.copy(name = event.name, total = event.size.toLong()) }) {
                    transfers.add(
                        TransferEntry(
                            id = id,
                            live = true,
                            peer = event.peer,
                            name = event.name,
                            path = event.path,
                            incoming = event.incoming,
                            sent = 0,
                            total = event.size.toLong(),
                            status = TransferStatus.ACTIVE,
                        ),
                    )
                    persistTransfers()
                }
            }
            is Event.TransferProgress -> main.post {
                updateLive(event.id.toLong()) {
                    it.copy(sent = event.sent.toLong(), total = event.total.toLong())
                }
            }
            is Event.TransferDone -> main.post {
                // A finished send, or a received file under its final name.
                updateLive(event.id.toLong()) {
                    it.copy(path = event.path, sent = it.total, status = TransferStatus.DONE)
                }
                persistTransfers()
                inboxVersion++
            }
            is Event.TransferFailed -> main.post {
                updateLive(event.id.toLong()) { it.copy(status = TransferStatus.FAILED) }
                persistTransfers()
            }
            is Event.TransferPartial -> main.post {
                // A receive that ended without a verified whole file: the
                // kept .noscat-part is a resume seed only, not a usable
                // file, so no inbox bump.
                updateLive(event.id.toLong()) { it.copy(status = TransferStatus.PARTIAL) }
                persistTransfers()
            }
            is Event.TransferCancelled -> main.post {
                updateLive(event.id.toLong()) { it.copy(status = TransferStatus.CANCELLED) }
                persistTransfers()
            }
            is Event.ChatMessage -> {
                chatWith(event.peer).add(ChatMsg(event.text, outgoing = false))
                unread[event.peer] = (unread[event.peer] ?: 0) + 1
                chatsChanged()
            }
            is Event.ChatDelivered -> {
                // The member acknowledged it. A clipboard share rides the
                // same wire shape: its acknowledgement completes the share,
                // and must not mark a chat bubble the member may never
                // have got.
                if (pendingClipboard.remove(event.peer)) {
                    appContext?.let { toast(it, "Clipboard delivered") }
                } else {
                    settleNewestPending(event.peer) { it.copy(delivered = true) }
                }
            }
            is Event.ForwardStopped -> forwards.removeAll { it.id == event.id }
            is Event.TunnelUp, is Event.TunnelClosed -> {}
            is Event.Clipboard -> {
                // A peer shared their clipboard: it becomes ours. This is
                // the receiving end of the row "paste" action.
                setClipboardText(event.text)
                logLine("clipboard updated by ${event.peer.take(16)}... (${event.text.length} chars)")
            }
            is Event.ChatFailed -> {
                // A failed clipboard share is not a chat bubble either.
                if (!pendingClipboard.remove(event.peer)) settleNewestPending(event.peer) { it.copy(failed = true) }
            }
            is Event.Listening -> {
                // Serve side is up; render() logs it, nothing to track.
            }
            // render() logs it; nothing to track.
            is Event.Stopped -> {}
            // Membership and presence changes: the running client is the
            // source of truth, so a sync reads it straight back.
            is Event.MeshJoined, is Event.Roster, is Event.MemberSeen,
            is Event.MeshLeft -> syncRoster()
            is Event.ServicesChanged -> refreshServices()
            is Event.MeshChangeUndone -> {}
            // A phone hosts no terminal: it asks about its screen alone.
            is Event.AccessRequest, is Event.AccessResolved,
            is Event.ScreenOpened, is Event.ScreenClosed, is Event.ScreenInput -> Share.onEvent(event)
            is Event.AccessRefused, is Event.TerminalOpened, is Event.TerminalClosed -> {}
            is Event.ScreenInputEnded -> main.post { screen?.takeIf { it.peer == event.peer }?.controlEnded() }
            is Event.ScreenWaiting -> main.post {
                screen?.takeIf { it.peer == event.peer && it.state == RemoteScreen.State.Opening }
                    ?.state = RemoteScreen.State.Waiting
            }
            is Event.TerminalWaiting -> main.post {
                terminal?.takeIf { it.peer == event.peer && it.state == RemoteTerminal.State.Opening }
                    ?.state = RemoteTerminal.State.Waiting
            }
            // Output and exits go to their session's terminal (toTerminal).
            is Event.TerminalOutput -> main.post {
                toTerminal(event.session, { it.onOutput(event.data) }, { it.output.add(event.data) })
            }
            is Event.TerminalExited -> main.post {
                val text = when {
                    event.code == null -> "Connection lost: ${event.error ?: "unknown error"}"
                    event.code == 0 -> "The session ended"
                    event.code == -1 -> "${terminal?.name ?: "The device"} ended the session"
                    else -> "The session ended (exit ${event.code})"
                }
                toTerminal(event.session, { it.ended(text) }, { it.exit = text })
            }
            // A device that scanned this phone's QR asks to join: the app
            // shows Approve / Decline, and a notification (announce).
            is Event.JoinRequest -> main.post {
                // Already a member, or asked before: keep the newest name.
                if (roster?.any { it.npub == event.peer } != true) {
                    val i = joinRequests.indexOfFirst { it.npub == event.peer }
                    if (i >= 0) {
                        joinRequests[i] = joinRequests[i].copy(
                            name = event.name, code = event.code, asked = SystemClock.elapsedRealtime(),
                        )
                    } else {
                        // Anyone who knows this phone's ID can ask: keep
                        // the newest few.
                        if (joinRequests.size >= JOIN_REQUESTS_MAX) joinRequests.removeAt(0)
                        joinRequests.add(JoinReq(event.peer, event.name, event.code))
                        if (joinRequests.size == 1) main.postDelayed(::dropOldJoinRequests, 60_000)
                    }
                }
            }
        }
    }

    /** The (live) message list for a conversation, oldest first. */
    fun chatWith(peer: String): SnapshotStateList<ChatMsg> =
        chats.getOrPut(peer) { mutableStateListOf() }

    /** Clear the unread marker (the conversation is on screen). */
    fun markRead(peer: String) {
        unread.remove(peer)
    }

    /** Where received files land: the app's external files dir, or (no
     * external storage) a folder of its own in internal storage, never the
     * files dir itself (the app's own files would show as received, and
     * FileProvider shares only these two). Before Android 10 the external
     * files dir is readable by any app holding the storage permission, so
     * received files stay internal there. */
    fun inboxDir(context: Context): File =
        (if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) context.getExternalFilesDir(null) else null)
            ?: File(context.filesDir, "inbox").apply { mkdirs() }

    /** Deleted files wait here: restorable while the app lives, purged at
     * the next start. */
    private fun trashDir(context: Context): File =
        File(inboxDir(context), ".trash").apply { mkdirs() }

    /** Move a received file to the trash: the row disappears, and the
     * snackbar's Undo can put it back. */
    fun trashInboxFile(context: Context, file: File): Boolean {
        val ok = runCatching {
            file.renameTo(File(trashDir(context), file.name))
        }.getOrDefault(false)
        if (ok) inboxVersion++
        return ok
    }

    /** Undo: put a trashed file back in the inbox under its old name. */
    fun restoreInboxFile(context: Context, name: String): Boolean {
        val ok = runCatching {
            File(trashDir(context), name).renameTo(File(inboxDir(context), name))
        }.getOrDefault(false)
        Log.d("noscat", "restore $name ok=$ok")
        if (ok) {
            inboxVersion++
            // The emulated-storage view can serve a stale directory right
            // after a rename; relist once more to heal that.
            main.postDelayed({ inboxVersion++ }, 500)
        }
        return ok
    }

    /** Empty the trash. Called at startup: trashed files stay restorable
     * for the whole session, but never outlive the app. */
    fun purgeInboxTrash(context: Context) {
        trashDir(context).listFiles()?.forEach { it.delete() }
    }

    /** Sends a file, tracking progress. Errors land in the log, not the void. */
    fun sendFile(path: String, targetNpub: String) {
        val c = client ?: run { logLine("send aborted: client is not running"); return }
        val name = File(path).name
        logLine("sending $name to ${targetNpub.take(16)}...")
        // The row appears with the TransferStarted event.
        Thread {
            try {
                c.sendFile(path, targetNpub)
            } catch (t: Throwable) {
                logLine("send failed to start: $t")
            }
        }.start()
    }

    /** Share this device's clipboard text with a peer: it becomes the
     * clipboard on the receiving device. Delivery confirmation (the
     * member's acknowledgement) arrives as ChatDelivered, which completes the
     * pending share with a toast. */
    fun sendClipboard(peer: String, text: String) {
        val c = client ?: run { logLine("clipboard send aborted: client is not running"); return }
        pendingClipboard.add(peer)
        Thread {
            try {
                c.sendClipboard(peer, text)
            } catch (t: Throwable) {
                main.post { pendingClipboard.remove(peer) }
                logLine("clipboard send failed: $t")
            }
        }.start()
    }

    /** Forward a local port to one of a member's services (a TCP one:
     * SSH, a database), opened by name so its services on its network work
     * too (0.10.0). Its row appears in [forwards] like any forward. */
    fun forwardService(target: String, localPort: UShort, service: uniffi.noscat.Service) {
        val c = client ?: run { logLine("forward aborted: client is not running"); return }
        val name = service.name
        Thread {
            runCatching { c.forwardService(target, localPort, service) }.fold(
                { id ->
                    logLine("forward $id dialled: localhost:$localPort -> $name on ${target.take(16)}...")
                    main.post { forwardServices[id] = name }
                    refreshForwards()
                },
                { logLine("forward failed: ${it.message}") },
            )
        }.start()
    }

    /** Read the members' services again: an in-memory read, off the
     * main thread (rule 6). The shared names come along. */
    fun refreshServices() {
        val c = client ?: return
        Thread {
            val list = runCatching { c.meshServices() }.getOrDefault(emptyList()).filter { !it.thisDevice }
            val rows = sharedRows(c)
            main.post {
                meshServices.clear()
                meshServices.addAll(list)
                setShared(rows)
            }
        }.start()
    }

    private fun setShared(rows: List<SharedRow>) {
        shared.clear()
        shared.addAll(rows)
    }

    private fun sharedRows(c: NoscatClient): List<SharedRow> =
        runCatching {
            c.sharedServices().map { SharedRow(it, c.sharedUrl(it.name), c.sharedHost(it.name)) }
        }.getOrDefault(emptyList())

    /** Save a shared name (new, or replacing one by that name), off the
     * main thread; [done] gets the error for the dialog, null on success,
     * on the main thread. A rename saves the new name, then forgets [old]. */
    fun saveShared(service: uniffi.noscat.SharedService, old: String?, done: (String?) -> Unit) {
        val c = client ?: return done("Connect first")
        Thread {
            var err = runCatching { c.setSharedService(service) }.exceptionOrNull()?.let { scrub(it.message ?: "Could not save it") }
            if (err == null && old != null && old != service.name) {
                runCatching { c.removeSharedService(old) }.exceptionOrNull()?.let {
                    err = "Saved as ${service.name}, but $old could not be forgotten: ${scrub(it.message ?: "")}"
                }
            }
            val rows = sharedRows(c)
            main.post {
                setShared(rows)
                done(err)
            }
        }.start()
    }

    /** Forget a shared name. */
    fun removeShared(name: String) {
        val c = client ?: return
        Thread {
            val failed = runCatching { c.removeSharedService(name) }.isFailure
            val rows = sharedRows(c)
            main.post {
                setShared(rows)
                if (failed) appContext?.let { toast(it, "Couldn't forget $name") }
            }
        }.start()
    }

    /** Stop a forward by id. The row leaves [forwards] when the
     * confirming ForwardStopped event lands, not here. */
    fun cancelForward(id: ULong) {
        val c = client ?: return
        Thread {
            val ok = runCatching { c.cancelForward(id) }.getOrDefault(false)
            logLine(
                if (ok) "cancelling forward $id" else "forward $id already gone",
            )
        }.start()
    }

    /** Snapshot the client's live forward registry into [forwards]. An
     * in-memory read, but still off the main thread (rule 6). */
    fun refreshForwards() {
        val c = client ?: return
        Thread {
            val list = runCatching { c.listForwards() }.getOrDefault(emptyList())
            main.post {
                forwards.clear()
                forwards.addAll(list)
            }
        }.start()
    }

    /** Cancel an in-flight outgoing send. The progress card clears when
     * the TransferCancelled event lands; the receiver keeps its partial. */
    fun cancelTransfer(path: String, peer: String) {
        val c = client ?: return
        Thread {
            val ok = runCatching { c.cancelTransfer(path, peer) }.getOrDefault(false)
            logLine(
                if (ok) "cancelling transfer of ${File(path).name}"
                else "transfer already finished",
            )
        }.start()
    }

    /** Put text on the Android system clipboard (main-thread API). */
    private fun setClipboardText(text: String) {
        appContext?.let { copyToClipboard(it, text) }
    }

    /** Sends a chat message; the optimistic bubble is marked delivered by
     * the ChatDelivered event (0.4.0 sends are fire and forget), and
     * failed by ChatFailed. */
    fun sendChat(peer: String, text: String) {
        val c = client ?: run { logLine("chat aborted: client is not running"); return }
        chatWith(peer).add(ChatMsg(text, outgoing = true))
        chatsChanged()
        Thread {
            try {
                c.sendChat(peer, text)
            } catch (t: Throwable) {
                logLine("chat failed to start: $t")
                main.post { settleNewestPending(peer) { it.copy(failed = true) } }
            }
        }.start()
    }

    /** Send a message that was not delivered again: the failed bubble
     * goes, and the text is sent as a new message at the bottom. Never
     * automatic: "not delivered" can mean the member got it but its
     * acknowledgement was lost. */
    fun retryChat(peer: String, msg: ChatMsg) {
        if (client == null) {
            toastShort("Not connected")
            return
        }
        chatWith(peer).remove(msg)
        sendChat(peer, msg.text)
    }

    /** Remove one message from this phone's history (only here). */
    fun deleteChat(peer: String, msg: ChatMsg) {
        chatWith(peer).remove(msg)
        chatsChanged()
    }

    private fun toastShort(text: String) {
        appContext?.let { toast(it, text) }
    }

    /**
     * Stop the client now, not whenever the garbage collector gets to it:
     * close() frees the native client, which stops the device and frees
     * its directory for the next client.
     */
    private fun closeClient() {
        val c = client ?: return
        client = null
        logLine("client stopped")
        runCatching { c.close() }
    }

    /** Not in a mesh, the client can do nothing in the background (no
     * members to reach) yet holds relay connections: the activity closes
     * it when it leaves the screen and starts it again on return. A join
     * under way runs its own device and is left alone. Blocking. */
    @Synchronized
    fun pauseStandalone() {
        if (meshDir != null || joinInFlight || client == null) return
        syncGen.incrementAndGet()
        closeClient()
        onMain { nodeUp = false }
    }

    /** Start the device from the saved settings unless a client runs
     * (disconnected, it only notes that: see [startFromPrefs]). Blocking;
     * synchronized with [restart], so a join's restart and this never
     * both start a client. */
    @Synchronized
    private fun startIfStopped(context: Context) {
        if (client != null) return
        startFromPrefs(context)
    }

    /**
     * The one way the app runs the device, whenever it is visible (it
     * starts, or comes back): a device in a mesh, not disconnected, runs
     * in the foreground service, which starts the client and keeps it
     * running once the app is gone. Otherwise (not joined, or
     * disconnected) nothing needs to outlive the app: the client runs for
     * it alone, closed by [pauseStandalone] when it leaves the screen.
     * Returns at once; a start runs on its own thread.
     */
    fun ensureRunning(context: Context) {
        val app = context.applicationContext
        if (NoscatService.startIfWanted(app)) return
        kotlin.concurrent.thread(name = "noscat-start") { startIfStopped(app) }
    }

    /**
     * Disconnect: stop the client but stay a member. The device dir and
     * the cached roster stay, so [reconnect] resumes as the same device.
     */
    @Synchronized
    fun disconnect(context: Context) {
        AppPrefs.setDisconnected(context, true)
        // Nothing to keep alive while disconnected: no ongoing
        // notification, and none of Android 15's daily allowance spent.
        NoscatService.stop(context)
        offline = true
        syncGen.incrementAndGet() // stop the roster sync loop
        closeClient()
        meshDir = null
        onMain {
            nodeUp = false
            syncing = false
            forwards.clear()
            forwardServices.clear()
            meshServices.clear()
            shared.clear()
            pendingClipboard.clear()
        }
    }

    /** Undo [disconnect]: run the device again. Blocking. */
    fun reconnect(context: Context): NoscatClient? {
        AppPrefs.setDisconnected(context, false)
        offline = false
        return startFromPrefs(context).also { ensureRunning(context) }
    }

    /** A join is waiting for its invitation (meshJoin holds the device
     * directory until it returns, even when its screen was left). */
    var joinInFlight by mutableStateOf(false)

    /**
     * Forget the mesh: leave it (the other members remove this phone; with
     * built-in relays it fails when none can be reached), then delete the device dir and
     * the cached roster, so joining again starts as a new device. Received
     * files stay. Blocking. Returns null on success, or why leaving failed
     * (then nothing is deleted). With `anyway` it deletes without leaving,
     * for a mesh whose other devices are gone: those left still list this
     * phone until one removes it.
     */
    fun forget(context: Context, anyway: Boolean = false): String? {
        val dir = AppPrefs.meshDir(context)
        if (!anyway && dir != null && File(dir).exists()) {
            // Runs on the app's client, or on a device started just for
            // the call when disconnected.
            val err = runCatching { meshLeave(dir, 30uL, null) }.exceptionOrNull()
            // "is encrypted": sealed files whose key is gone. The device
            // can never open, so never leave; delete it anyway (members
            // still list it until one removes it).
            if (err != null && "not in a mesh" !in err.toString() && "is encrypted" !in err.toString()) {
                logLine("leaving failed: $err")
                return err.message ?: err.toString()
            }
        }
        disconnect(context)
        // A roster sync still in flight holds the device; let it finish
        // before deleting the directory under it.
        repeat(100) { if (syncBusy.get()) Thread.sleep(100) }
        onMain { roster = null }
        deleteLater(rosterFile)
        dir?.let { File(it).deleteRecursively() }
        AppPrefs.setMeshDir(context, null)
        AppPrefs.setDisconnected(context, false)
        offline = false
        main.post {
            chats.clear()
            unread.clear()
            joinRequests.clear()
            // The history names devices of the mesh just left.
            transfers.clear()
            // Gone, not saved empty: deleted after any write already
            // queued, and a save still pending is dropped.
            main.removeCallbacks(saveChats)
            chatsFile()?.let(::deleteLater)
            transfersFile()?.let(::deleteLater)
        }
        onMain { meshName = null }
        appContext?.let { AppPrefs.setMeshName(it, null) }
        logLine("left the mesh; device data deleted")
        return null
    }

    /**
     * Stops the running client and starts a new one with the given config.
     */
    @Synchronized
    fun restart(secretHex: String?, meshDir: String?): NoscatClient? {
        syncGen.incrementAndGet() // stop any roster sync loop
        closeClient()
        onMain {
            myNpub = null
            nodeUp = false
            syncing = false
            roster = null
            forwards.clear()
            forwardServices.clear()
            meshServices.clear()
            shared.clear()
            pendingClipboard.clear()
        }
        // A stale persisted roster would show mesh peers while standalone.
        deleteLater(rosterFile)
        return getOrStart(secretHex, meshDir)
    }

    fun render(event: Event): String = when (event) {
        is Event.Listening -> "listening as ${event.npub} (udp ${event.port})"
        is Event.TunnelUp -> "tunnel up: ${event.peer}"
        is Event.TunnelClosed -> "tunnel closed: ${event.peer}" +
            (event.error?.let { " ($it)" } ?: "")
        is Event.TransferStarted ->
            (if (event.incoming) "receiving " else "sending ") + "${event.name} (${event.size} bytes)"
        is Event.TransferProgress ->
            "transfer ${event.sent * 100uL / maxOf(event.total, 1uL)}%: ${File(event.path).name}"
        is Event.TransferDone -> "transfer done: ${File(event.path).name} <- ${event.peer}"
        is Event.TransferFailed -> "transfer failed: ${event.peer}: ${event.error}"
        is Event.TransferPartial ->
            "transfer incomplete: ${File(event.path).name} (kept as a partial)"
        is Event.TransferCancelled ->
            "transfer cancelled: ${File(event.path).name} (receiver keeps the partial)"
        // Never the text: this log goes to logcat and into bug reports.
        is Event.ChatMessage -> "message from ${event.peer.take(12)}... (${event.text.length} chars)"
        is Event.ChatDelivered -> "delivered: ${event.peer}"
        is Event.ChatFailed -> "message not delivered: ${event.peer}: ${event.error}"
        is Event.ForwardStopped ->
            if (event.error != null) "forward ${event.id} failed: ${event.error}"
            else "forward ${event.id} stopped"
        is Event.Clipboard -> "clipboard shared by ${event.peer} (${event.text.length} chars)"
        is Event.Stopped -> "stopped: ${event.what}" +
            (event.error?.let { " ($it)" } ?: "")
        is Event.MeshJoined -> "in mesh ${event.name}"
        is Event.Roster -> "mesh now has ${event.members.size} members"
        is Event.MemberSeen -> "seen: ${event.name ?: event.peer}"
        is Event.ServicesChanged -> "the mesh's services changed"
        is Event.MeshChangeUndone ->
            "another device changed the mesh at the same moment and won; try again"
        is Event.MeshLeft -> "this device is no longer in the mesh"
        is Event.JoinRequest -> "${event.name ?: event.peer} asks to join the mesh"
        is Event.AccessRequest -> "${event.peer} asks for ${event.group}"
        is Event.AccessResolved -> "${event.peer} ${event.group}: ${event.outcome}"
        // A name, never the npub: this line reaches logcat and Diagnostics.
        is Event.AccessRefused -> "${nameOf(event.peer)} refused for ${event.service ?: event.group}"
        is Event.TerminalWaiting -> "waiting for ${event.peer} to approve the terminal"
        is Event.TerminalOpened -> "terminal opened by ${event.peer}"
        is Event.TerminalClosed -> "terminal of ${event.peer} closed"
        is Event.TerminalOutput -> ""
        is Event.ScreenWaiting -> "waiting for ${nameOf(event.peer)} to approve"
        is Event.ScreenOpened -> "${nameOf(event.peer)} sees this phone's screen"
        is Event.ScreenClosed -> "${nameOf(event.peer)} no longer sees this phone's screen"
        is Event.ScreenInput -> "${nameOf(event.peer)} ${if (event.on) "controls this phone" else "no longer controls this phone"}"
        is Event.ScreenInputEnded -> ""
        is Event.TerminalExited -> "terminal ended: " + (event.code?.let { "exit $it" } ?: event.error.orEmpty())
    }

    // ---- terminal ---------------------------------------------------------

    /** The terminal open on a member (full screen while set). */
    var terminal: RemoteTerminal? by mutableStateOf(null)

    /** Members that refused this phone a terminal: npub to the reason, so
     * the Terminal icon greys out with it. Cleared when one opens. */
    val terminalRefused = mutableStateMapOf<String, String>()

    /** Show the terminal screen; the session starts once its view knows
     * its size ([RemoteTerminal.onSize]). */
    fun openTerminal(peer: String, name: String) {
        terminal?.close()
        earlyTerminals.clear()
        terminal = RemoteTerminal(peer, name)
    }

    /** What arrived for a session before its handle did (main thread). */
    private class EarlyTerminal {
        val output = ArrayList<ByteArray>()
        var exit: String? = null
    }

    private val earlyTerminals = LinkedHashMap<ULong, EarlyTerminal>()

    private fun earlyTerminal(session: ULong): EarlyTerminal {
        // A few sessions at most: one opening, and late ones of closed
        // terminals. The oldest goes first (the one opening is the newest).
        if (earlyTerminals.size >= 4 && session !in earlyTerminals) {
            earlyTerminals.keys.firstOrNull()?.let { earlyTerminals.remove(it) }
        }
        return earlyTerminals.getOrPut(session) { EarlyTerminal() }
    }

    /** Where output or an exit for [session] goes (main thread): to the
     * open terminal if the session is its own; held by session id while
     * the terminal does not know its session yet (the reader starts
     * before the handle comes back), so a late event of a closed terminal
     * is never taken by the next one; dropped otherwise. */
    private fun toTerminal(session: ULong, own: (RemoteTerminal) -> Unit, early: (EarlyTerminal) -> Unit) {
        val t = terminal ?: return
        when (t.session) {
            session -> own(t)
            null -> early(earlyTerminal(session))
            else -> {}
        }
    }

    fun closeTerminal() {
        terminal?.close()
        terminal = null
    }

    /** Called by [RemoteTerminal] on the main thread; blocks a worker
     * thread until the member's shell started (or it says no). */
    fun startTerminal(t: RemoteTerminal, cols: Int, rows: Int) {
        val c = client ?: run { t.ended("Not connected"); return }
        Thread {
            try {
                val h = c.openTerminal(t.peer, cols.toUShort(), rows.toUShort())
                val id = h.id()
                main.post {
                    terminalRefused.remove(t.peer)
                    // Closed meanwhile: started() ends the session; what
                    // waits for other sessions (perhaps the terminal
                    // opened since) stays theirs.
                    t.started(h, id)
                    // What arrived for this session before its handle.
                    earlyTerminals.remove(id)?.let { early ->
                        if (terminal === t) {
                            early.output.forEach { t.onOutput(it) }
                            early.exit?.let { t.ended(it) }
                        }
                    }
                }
            } catch (e: Throwable) {
                val msg = e.message.orEmpty()
                val text = when {
                    "not permitted" in msg -> "${t.name} does not allow this phone to open a terminal"
                    "does not offer" in msg -> "${t.name} does not offer a terminal"
                    else -> "Could not open a terminal: $msg"
                }
                main.post {
                    if ("not permitted" in msg || "does not offer" in msg) terminalRefused[t.peer] = text
                    t.ended(text)
                }
            }
        }.start()
    }

    // ---- a member's screen ------------------------------------------------

    /** The member's screen being viewed (full screen while set). */
    var screen: RemoteScreen? by mutableStateOf(null)

    /** View a member's screen: shown at once, and the session starts when
     * the member says yes. */
    fun openScreen(peer: String, name: String, canControl: Boolean) {
        screen?.close()
        val s = RemoteScreen(peer, name, canControl)
        screen = s
        val c = client ?: run { s.ended("This phone isn't connected."); return }
        Thread {
            try {
                val v = c.openScreen(peer, ScreenLimits(0u, 0u, 30u))
                main.post { s.started(v) }
            } catch (e: Throwable) {
                val msg = e.message.orEmpty()
                val text = when {
                    "not permitted" in msg -> "$name did not let this phone see its screen."
                    "does not offer" in msg -> "$name can't share its screen right now."
                    "another device" in msg -> "Another device is viewing $name's screen."
                    else -> "Could not open the screen: ${scrub(msg)}"
                }
                main.post { s.ended(text) }
            }
        }.start()
    }

    fun closeScreen() {
        val s = screen
        screen = null
        s?.close()
    }

    // ---- access (who may do what to this phone) ---------------------------
    // Blocking FFI calls: run them on Dispatchers.IO.

    fun accessDefaults(): AccessRules? = runCatching { client?.accessDefaults() }.getOrNull()

    fun accessOf(npub: String): AccessRules? = runCatching { client?.accessOf(npub) }.getOrNull()

    fun accessCustom(): Set<String> = runCatching { client?.accessCustom()?.toSet() }.getOrNull() ?: emptySet()

    /** Bumped after every access change, so the screens showing rules
     * (Access, Settings' summary, the device menu) read them again. */
    var accessVersion by mutableIntStateOf(0)

    /** Counts returns to the app (onStart): screens that show what may
     * have changed meanwhile (which host serves a shared name, after the
     * browser opened it) read it again then, rather than polling. */
    var resumes by mutableIntStateOf(0)

    private fun accessChanged(ok: Boolean): Boolean {
        onMain { accessVersion++ }
        return ok
    }

    /** Null npub: the default for every member; null rule: back to it. */
    fun setAccess(npub: String?, group: AccessGroup, rule: AccessRule?): Boolean =
        accessChanged(runCatching { client?.setAccess(npub, group, rule) != null }.getOrDefault(false))

    fun resetAccess(npub: String): Boolean =
        accessChanged(runCatching { client?.resetAccess(npub) != null }.getOrDefault(false))

    /** Blocked devices (0.10.0): refused everything, still in the mesh,
     * their rules kept for when they are unblocked. */
    fun blocked(): Set<String> = runCatching { client?.blocked()?.toSet() }.getOrNull() ?: emptySet()

    fun setBlocked(npub: String, blocked: Boolean): Boolean =
        accessChanged(runCatching { client?.setBlocked(npub, blocked) != null }.getOrDefault(false))

    // ---- the mesh's relays (0.11.0; blocking: Dispatchers.IO) -----------------

    /** Null when no client runs. */
    fun relayStatus(): RelayStatus? = runCatching { client?.relayStatus() }.getOrNull()

    /** Forget the relays the mesh had before its devices took over; null
     * on success, else what went wrong. */
    fun dropLastResort(): String? {
        val c = client ?: return "This phone isn't connected."
        return runCatching { c.setMeshRelays(emptyList()) }.exceptionOrNull()?.let { it.message ?: it.toString() }
    }

    // ---- the mesh's STUN servers (blocking: Dispatchers.IO) ------------------

    /** Null when no client runs. */
    fun meshStun(): List<String>? = runCatching { client?.meshStun() }.getOrNull()

    /** Replace the list; null on success, else what went wrong. */
    fun setMeshStun(servers: List<String>): String? {
        val c = client ?: return "This phone isn't connected."
        return runCatching { c.setMeshStun(servers) }.exceptionOrNull()?.let { it.message ?: it.toString() }
    }
}

/**
 * The order every noscat UI shows devices in (as noscat's members()): by
 * name, case-insensitive, then devices with no name yet, ties by npub.
 * Presence never reorders the list. Sorted here too because the roster
 * keeps a cached name when a fetch comes back without one.
 */
/**
 * A roster fetch merged with the roster shown before it, as the Devices
 * list shows it: other members only, in display order. A relay fetch can
 * come back empty for a member (no name, no presence): it keeps its
 * previous values, its presence aged by [elapsedSecs], so one missed
 * lookup does not flash a live member red under a generic label. A dead
 * member still goes red on its own: the aged lastSeenSecs crosses the
 * advert TTL. Membership, admin and connection always come from the fetch.
 */
fun mergeRoster(fetched: List<MeshMember>, prev: List<MeshMember>?, elapsedSecs: ULong, myNpub: String?): List<MeshMember> =
    fetched.map { m ->
        val p = prev?.firstOrNull { it.npub == m.npub }
        if (p != null && m.name == null && m.lastSeenSecs == null) {
            p.copy(
                npub = m.npub,
                admin = m.admin,
                reachable = p.reachable || m.reachable,
                control = p.control || m.control,
                screen = if (m.screen == ScreenOffer.NONE) p.screen else m.screen,
                connected = m.connected,
                lastSeenSecs = p.lastSeenSecs?.let { it + elapsedSecs },
            )
        } else {
            m
        }
    }.filter { it.npub != myNpub }.displayOrder()

fun List<MeshMember>.displayOrder(): List<MeshMember> = sortedWith(
    compareBy<MeshMember>(
        { it.name.isNullOrBlank() },
        { it.name?.trim()?.lowercase() ?: "" },
        { it.npub },
    ),
)

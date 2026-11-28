package io.github.letdown2491.noscat

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONArray
import org.json.JSONObject
import androidx.compose.runtime.getValue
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
import uniffi.noscat.generateIdentity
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

    private fun readMeshName(c: NoscatClient) {
        val name = runCatching { c.meshName() }.getOrNull()?.takeIf { it.isNotBlank() } ?: return
        if (name != meshName) {
            meshName = name
            appContext?.let { AppPrefs.setMeshName(it, name) }
        }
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

    /** Refresh the cached roster (called after a successful member fetch). */
    fun cacheRoster(list: List<MeshMember>) {
        roster = list
        rosterAgeBase = System.currentTimeMillis()
        runCatching {
            val arr = JSONArray()
            list.forEach { m ->
                arr.put(JSONObject().apply {
                    put("npub", m.npub)
                    put("admin", m.admin)
                    put("thisDevice", m.thisDevice)
                    put("reachable", m.reachable)
                    put("control", m.control)
                    put("state", m.state.name)
                    m.name?.let { put("name", it) } ?: put("name", JSONObject.NULL)
                    m.lastSeenSecs?.let { put("lastSeenSecs", it.toLong()) }
                        ?: put("lastSeenSecs", JSONObject.NULL)
                })
            }
            rosterFile.writeText(
                JSONObject().apply {
                    put("fetchedAt", rosterAgeBase)
                    put("members", arr)
                }.toString(),
            )
        }
    }

    private fun loadRoster(): List<MeshMember>? = runCatching {
        val o = JSONObject(rosterFile.readText())
        rosterAgeBase = o.optLong("fetchedAt", 0L)
        val arr = o.getJSONArray("members")
        List(arr.length()) { i ->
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
                control = m.optBoolean("control", false),
                // Live state, never saved: the running client says.
                connected = false,
                services = emptyList(),
                state = runCatching { MemberState.valueOf(m.optString("state")) }
                    .getOrDefault(MemberState.ACTIVE),
            )
        }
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
        syncing = true
        Thread {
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
            syncBusy.set(false)
            syncing = false
            res.fold(
                { fetched ->
                    // A relay fetch can come back empty for a peer (no
                    // name, no presence). Keep the previous values for
                    // that peer, aging the presence forward, so one
                    // missed lookup does not flash a live peer red under
                    // a generic label. A dead peer still goes red on its
                    // own: the aged lastSeenSecs crosses the advert TTL.
                    val prev = roster
                    val elapsedSecs =
                        ((System.currentTimeMillis() - rosterAgeBase)
                            .coerceAtLeast(0) / 1000).toULong()
                    val merged = fetched.map { m ->
                        val p = prev?.firstOrNull { it.npub == m.npub }
                        if (p != null && m.name == null && m.lastSeenSecs == null) {
                            p.copy(
                                npub = m.npub,
                                admin = m.admin,
                                reachable = p.reachable || m.reachable,
                                control = p.control || m.control,
                                connected = m.connected,
                                lastSeenSecs = p.lastSeenSecs?.let { it + elapsedSecs },
                            )
                        } else {
                            m
                        }
                    }
                    roster = merged.filter { it.npub != myNpub }.displayOrder()
                    cacheRoster(roster!!)
                    client?.let(::readMeshName)
                },
                { if (gen == syncGen.get()) logLine("sync failed: ${it.message}") },
            )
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

    private fun loadChats() {
        val f = chatsFile() ?: return
        runCatching {
            val o = JSONObject(f.readText())
            for (peer in o.keys()) {
                val a = o.getJSONArray(peer)
                chatWith(peer).addAll(
                    (0 until a.length()).map {
                        val m = a.getJSONObject(it)
                        ChatMsg(
                            text = m.getString("text"),
                            outgoing = m.getBoolean("out"),
                            failed = m.optBoolean("failed"),
                            delivered = m.optBoolean("delivered"),
                            at = m.getLong("at"),
                        )
                    },
                )
            }
        }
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
        Thread { runCatching { f.writeText(text) } }.start()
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
    data class JoinReq(val npub: String, val name: String?, val approving: Boolean = false)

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

    private fun toast(context: Context, text: String) {
        main.post { Toast.makeText(context, text, Toast.LENGTH_LONG).show() }
    }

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
                    if (inForeground) toast(ctx, "Received $name from ${nameOf(event.peer)}")
                    else Notifier.file(ctx, "Received $name", "from ${nameOf(event.peer)}")
                }
                // A finished send shows on the device's row and in its
                // conversation; no toast.
            }
            is Event.TransferFailed -> {
                val text = "File transfer failed: ${scrub(event.error)}"
                if (inForeground) toast(ctx, text) else Notifier.file(ctx, "File transfer failed", scrub(event.error))
            }
            is Event.TransferPartial ->
                if (inForeground) toast(ctx, "${File(event.path).name.removeSuffix(".noscat-part")} is incomplete; sending it again resumes it")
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

    /** Peers a clipboard share is in flight to; ChatDelivered for one of
     * these completes a share (and toasts) rather than a chat bubble. */
    private val pendingClipboard = mutableSetOf<String>()

    /** Peers with a live tunnel right now (Compose observable). The
     * presence dot on the device and chat rows reads this. One-shot
     * tunnels (chat, file sends) blink up and down in a moment, so a
     * close only clears the dot a minute later: "reached recently"
     * reads better than a flicker. */
    val liveTunnels = mutableStateMapOf<String, Boolean>()
    private val pendingClose = HashMap<String, Runnable>()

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

    private fun loadTransfers() {
        val f = transfersFile() ?: return
        val list = runCatching {
            val a = JSONArray(f.readText())
            (0 until a.length()).map { TransferEntry.fromJson(a.getJSONObject(it)) }
        }.getOrDefault(emptyList())
        transfers.clear()
        transfers.addAll(list)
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
        Thread { runCatching { f.writeText(json) } }.start()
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

    /** Call before anything else, from the activity and the service (a
     * sticky restart brings the service up without the activity). Only
     * the first call loads state: a second must not drop live transfers. */
    fun init(context: Context) {
        if (appContext != null) return
        appContext = context.applicationContext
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
        roster = loadRoster()?.displayOrder()
        meshName = AppPrefs.meshName(context)
        loadTransfers()
        loadChats()
        watchNetwork(context.applicationContext)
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
        Log.d("noscat", line)
        if (Looper.myLooper() == Looper.getMainLooper()) {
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
                        onEventState(event)
                        // Transfers, chats and join requests complete out of
                        // band: a pop-up or a notification, with names.
                        // Posted so it runs after onEventState's updates.
                        main.post { announce(event) }
                    }
                },
            )
            client = c
            myNpub = runCatching { c.npub() }.getOrNull()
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
                        c.up(out, null)
                        upSince = System.currentTimeMillis()
                        nodeUp = true
                        startRosterSyncLoop()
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
        return (ctx.getExternalFilesDir(null) ?: ctx.filesDir).absolutePath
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
                // The member acknowledged it: mark the newest
                // optimistic bubble. Also completes a clipboard share,
                // which rides the same wire shape.
                val msgs = chats[event.peer]
                if (msgs != null) {
                    val idx = msgs.indexOfLast { it.outgoing && !it.delivered && !it.failed }
                    if (idx >= 0) msgs[idx] = msgs[idx].copy(delivered = true)
                    chatsChanged()
                }
                if (pendingClipboard.remove(event.peer) != null) {
                    Toast.makeText(
                        appContext,
                        "clipboard delivered",
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
            is Event.ForwardStopped -> {
                forwards.removeAll { it.id == event.id }
                logLine(
                    if (event.error != null) "forward ${event.id} failed: ${event.error}"
                    else "forward ${event.id} stopped",
                )
            }
            is Event.TunnelUp -> {
                pendingClose.remove(event.peer)?.let { main.removeCallbacks(it) }
                liveTunnels[event.peer] = true
            }
            is Event.TunnelClosed -> {
                pendingClose.remove(event.peer)?.let { main.removeCallbacks(it) }
                val clear = Runnable {
                    pendingClose.remove(event.peer)
                    liveTunnels[event.peer] = false
                }
                pendingClose[event.peer] = clear
                main.postDelayed(clear, 60_000)
            }
            is Event.Clipboard -> {
                // A peer shared their clipboard: it becomes ours. This is
                // the receiving end of the row "paste" action.
                setClipboardText(event.text)
                logLine("clipboard updated by ${event.peer.take(16)}... (${event.text.length} chars)")
            }
            is Event.ChatFailed -> {
                // Mark the newest pending optimistic bubble (never one
                // already delivered).
                val msgs = chats[event.peer] ?: return
                val idx = msgs.indexOfLast { it.outgoing && !it.delivered && !it.failed }
                if (idx >= 0) msgs[idx] = msgs[idx].copy(failed = true)
                chatsChanged()
            }
            is Event.Listening -> {
                // Serve side is up; render() logs it, nothing to track.
            }
            is Event.Stopped -> {
                // A background op (listener, expose, forward) stopped.
                logLine(
                    if (event.error != null) "${event.what} stopped: ${event.error}"
                    else "${event.what} stopped",
                )
            }
            // Membership and presence changes: the running client is the
            // source of truth, so a sync reads it straight back.
            is Event.MeshJoined, is Event.Roster, is Event.MemberSeen,
            is Event.MeshLeft -> syncRoster()
            is Event.ServicesChanged -> refreshServices()
            is Event.MeshChangeUndone -> {}
            // A phone hosts no terminal and asks nobody: the prompts are
            // never enabled, so these do not arrive.
            is Event.AccessRequest, is Event.AccessResolved,
            is Event.TerminalOpened, is Event.TerminalClosed -> {}
            is Event.TerminalWaiting -> main.post {
                terminal?.takeIf { it.peer == event.peer && it.state == RemoteTerminal.State.Opening }
                    ?.state = RemoteTerminal.State.Waiting
            }
            // One terminal at a time: output before its handle arrives
            // (the reader starts first) belongs to the one opening.
            is Event.TerminalOutput -> main.post {
                terminal?.takeIf { it.session == null || it.session == event.session }?.let {
                    it.session = event.session
                    it.onOutput(event.data)
                }
            }
            is Event.TerminalExited -> main.post {
                terminal?.takeIf { it.session == null || it.session == event.session }?.ended(
                    when {
                        event.code == null -> "Connection lost: ${event.error ?: "unknown error"}"
                        event.code == 0 -> "The session ended"
                        event.code == -1 -> "${terminal?.name ?: "The device"} ended the session"
                        else -> "The session ended (exit ${event.code})"
                    },
                )
            }
            // A device that scanned this phone's QR asks to join: the app
            // shows Approve / Decline, and a notification (announce).
            is Event.JoinRequest -> main.post {
                // Already a member, or asked before: keep the newest name.
                if (roster?.any { it.npub == event.peer } != true) {
                    val i = joinRequests.indexOfFirst { it.npub == event.peer }
                    if (i >= 0) {
                        joinRequests[i] = joinRequests[i].copy(name = event.name)
                    } else {
                        joinRequests.add(JoinReq(event.peer, event.name))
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

    /** Delete a received inbox file; bumps the inbox so the list refreshes. */
    /** The received-files inbox (external storage when available). */
    fun inboxDir(context: Context): File =
        context.getExternalFilesDir(null) ?: context.filesDir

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
                pendingClipboard.remove(peer)
                logLine("clipboard send failed: $t")
            }
        }.start()
    }

    /** Forward a local port to one of a member's services (a TCP one:
     * SSH, a database). Its row appears in [forwards] like any forward. */
    fun forwardService(target: String, localPort: UShort, service: String, remotePort: UShort) {
        val c = client ?: run { logLine("forward aborted: client is not running"); return }
        Thread {
            runCatching { c.forwardPort(target, localPort, remotePort) }.fold(
                { id ->
                    logLine("forward $id dialled: localhost:$localPort -> $service on ${target.take(16)}...")
                    main.post { forwardServices[id] = service }
                    refreshForwards()
                },
                { logLine("forward failed: ${it.message}") },
            )
        }.start()
    }

    /** Read the members' services again: an in-memory read, off the
     * main thread (rule 6). */
    fun refreshServices() {
        val c = client ?: return
        Thread {
            val list = runCatching { c.meshServices() }.getOrDefault(emptyList()).filter { !it.thisDevice }
            main.post {
                meshServices.clear()
                meshServices.addAll(list)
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
        val ctx = appContext ?: return
        main.post {
            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("Noscat", text))
        }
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
                main.post {
                    val msgs = chatWith(peer)
                    val idx = msgs.indexOfLast { it.outgoing && !it.delivered && !it.failed }
                    if (idx >= 0) msgs[idx] = msgs[idx].copy(failed = true)
                    chatsChanged()
                }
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
        appContext?.let { Toast.makeText(it, text, Toast.LENGTH_SHORT).show() }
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

    /**
     * Disconnect: stop the client but stay a member. The device dir and
     * the cached roster stay, so [reconnect] resumes as the same device.
     */
    @Synchronized
    fun disconnect(context: Context) {
        AppPrefs.setDisconnected(context, true)
        offline = true
        syncGen.incrementAndGet() // stop the roster sync loop
        closeClient()
        meshDir = null
        nodeUp = false
        syncing = false
        forwards.clear()
        forwardServices.clear()
        meshServices.clear()
        pendingClipboard.clear()
        main.post { liveTunnels.clear() }
    }

    /** Undo [disconnect]: run the device again. Blocking. */
    fun reconnect(context: Context): NoscatClient? {
        AppPrefs.setDisconnected(context, false)
        offline = false
        return startFromPrefs(context)
    }

    /**
     * Forget the mesh: leave it (the other members remove this phone; with
     * none online in 30 seconds it forgets locally and the next member to
     * come online completes the removal), then delete the device dir and
     * the cached roster, so joining again starts as a new device. Received
     * files stay. Blocking. Returns null on success, or why leaving failed
     * (then nothing is deleted).
     */
    fun forget(context: Context): String? {
        val dir = AppPrefs.meshDir(context)
        if (dir != null && File(dir).exists()) {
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
        roster = null
        runCatching { rosterFile.delete() }
        dir?.let { File(it).deleteRecursively() }
        AppPrefs.setMeshDir(context, null)
        AppPrefs.setDisconnected(context, false)
        offline = false
        main.post {
            chats.clear()
            unread.clear()
            chatsChanged()
            joinRequests.clear()
            // The history names devices of the mesh just left.
            transfers.clear()
            persistTransfers()
        }
        meshName = null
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
        myNpub = null
        nodeUp = false
        syncing = false
        roster = null
        forwards.clear()
        forwardServices.clear()
        meshServices.clear()
        pendingClipboard.clear()
        // A stale persisted roster would show mesh peers while standalone.
        runCatching { rosterFile.delete() }
        return getOrStart(secretHex, meshDir)
    }

    /**
     * Restart on the config prefs currently hold (identity, mesh, device
     * name), for changes that only apply at client start, like a rename.
     */
    @Synchronized
    fun restartFromPrefs(context: Context): NoscatClient? {
        syncGen.incrementAndGet()
        closeClient()
        roster = null
        return startFromPrefs(context)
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
        is Event.ChatMessage -> "message from ${event.peer}: ${event.text}"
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
        is Event.TerminalWaiting -> "waiting for ${event.peer} to approve the terminal"
        is Event.TerminalOpened -> "terminal opened by ${event.peer}"
        is Event.TerminalClosed -> "terminal of ${event.peer} closed"
        is Event.TerminalOutput -> ""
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
        terminal = RemoteTerminal(peer, name)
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
                main.post {
                    terminalRefused.remove(t.peer)
                    t.started(h)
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

    // ---- access (who may do what to this phone) ---------------------------
    // Blocking FFI calls: run them on Dispatchers.IO.

    fun accessDefaults(): AccessRules? = runCatching { client?.accessDefaults() }.getOrNull()

    fun accessOf(npub: String): AccessRules? = runCatching { client?.accessOf(npub) }.getOrNull()

    fun accessCustom(): Set<String> = runCatching { client?.accessCustom()?.toSet() }.getOrNull() ?: emptySet()

    /** Null npub: the default for every member; null rule: back to it. */
    fun setAccess(npub: String?, group: AccessGroup, rule: AccessRule?): Boolean =
        runCatching { client?.setAccess(npub, group, rule) != null }.getOrDefault(false)

    fun resetAccess(npub: String): Boolean = runCatching { client?.resetAccess(npub) != null }.getOrDefault(false)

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
fun List<MeshMember>.displayOrder(): List<MeshMember> = sortedWith(
    compareBy<MeshMember>(
        { it.name.isNullOrBlank() },
        { it.name?.trim()?.lowercase() ?: "" },
        { it.npub },
    ),
)

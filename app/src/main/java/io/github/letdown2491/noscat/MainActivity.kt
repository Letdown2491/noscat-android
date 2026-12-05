package io.github.letdown2491.noscat

import android.content.ActivityNotFoundException
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.automirrored.outlined.Chat
import androidx.compose.material.icons.automirrored.outlined.InsertDriveFile
import androidx.compose.material.icons.automirrored.outlined.TextSnippet
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.outlined.*
import androidx.compose.runtime.produceState
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material3.TextButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Switch
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.noscat.AccessGroup
import uniffi.noscat.AccessRule
import uniffi.noscat.MeshMember
import uniffi.noscat.MeshService
import uniffi.noscat.ServiceKind
import uniffi.noscat.generateIdentity
import uniffi.noscat.meshJoin
import uniffi.noscat.meshPrepare

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ClientHolder.init(this)
        ThemeState.load(this)
        NavRequest.from(this, intent)
        // Android 13+: notifications (messages, files, join requests) need
        // the user's yes; asked once, the app works either way.
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        setContent { NoscatApp() }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        NavRequest.from(this, intent)
    }

    override fun onStart() {
        super.onStart()
        ClientHolder.inForeground = true
        ClientHolder.resumes++
        // Every start of the app (onCreate comes first) and every return
        // to it: the device runs as it should (ensureRunning).
        ClientHolder.ensureRunning(this)
    }

    override fun onStop() {
        ClientHolder.inForeground = false
        // Not in a mesh: nothing for a client to do off screen.
        kotlin.concurrent.thread(name = "noscat-pause") { ClientHolder.pauseStandalone() }
        super.onStop()
    }
}

/** Where a tapped notification asks the app to go. */
object NavRequest {
    var chat by mutableStateOf<String?>(null)
    var tab by mutableStateOf<String?>(null)

    fun from(context: Context, intent: Intent?) {
        intent ?: return
        // Only this app's own notifications (see AppPrefs.navToken).
        if (intent.getStringExtra(Notifier.EXTRA_TOKEN) != AppPrefs.navToken(context)) return
        intent.getStringExtra(Notifier.EXTRA_CHAT)?.let { chat = it }
        intent.getStringExtra(Notifier.EXTRA_TAB)?.let { tab = it }
    }
}

/** The short form of an npub that join screens and approve prompts show
 * to compare: "npub1abcdefg...uvwxyz". */
fun shortId(npub: String): String =
    if (npub.length > 20) "${npub.take(12)}...${npub.takeLast(6)}" else npub

/** The active theme, observable by Compose and persisted in prefs. Dark
 * is the default; Settings offers light and follow-the-system too. */
object ThemeState {
    var mode by mutableStateOf(AppPrefs.THEME_DARK)

    fun load(context: Context) {
        mode = AppPrefs.theme(context)
    }

    fun set(context: Context, value: String) {
        mode = value
        AppPrefs.setTheme(context, value)
    }
}

@Composable
private fun NoscatApp() {
    val view = LocalView.current
    val dark = when (ThemeState.mode) {
        AppPrefs.THEME_LIGHT -> false
        AppPrefs.THEME_SYSTEM -> isSystemInDarkTheme()
        else -> true
    }
    // Status and navigation bar icons follow the theme.
    SideEffect {
        val window = (view.context as? android.app.Activity)?.window ?: return@SideEffect
        WindowCompat.getInsetsController(window, view).apply {
            isAppearanceLightStatusBars = !dark
            isAppearanceLightNavigationBars = !dark
        }
    }
    MaterialTheme(colorScheme = noscatColors(dark)) {
        Surface(color = MaterialTheme.colorScheme.background, modifier = Modifier.fillMaxSize()) {
            Root()
        }
    }
}

/** The four tabs, in the desktop sidebar's order. Settings is not a tab:
 * it opens from the mesh sheet, like the desktop's pinned Settings. */
private enum class Tab(val key: String, val label: String) {
    Devices("devices", "Devices"),
    Chat("chat", "Chat"),
    Files("files", "Files"),
    Services("services", "Services"),
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Root() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var meshDir by remember { mutableStateOf<String?>(null) }
    var screenReady by remember { mutableStateOf(false) }

    // One-time startup: the foreground service owns the client's lifetime,
    // but start it here too so the UI is usable immediately (idempotent).
    LaunchedEffect(Unit) {
        runCatching {
            withContext(Dispatchers.IO) { ClientHolder.startFromPrefs(context) }
            meshDir = AppPrefs.meshDir(context)
        }.onFailure { ClientHolder.logLine("startup failed: $it") }
        screenReady = true
    }

    if (!screenReady) return

    if (meshDir == null) {
        JoinScreen(onJoined = { dir -> meshDir = dir })
        return
    }

    var tab by rememberSaveable { mutableStateOf(Tab.Devices) }
    // The open conversation (Chat tab), or null for the list.
    var chatPeer by rememberSaveable { mutableStateOf<String?>(null) }
    var settingsOpen by rememberSaveable { mutableStateOf(false) }
    // Access (0.10.0), a page over the rest: the device open in it (null:
    // its tabs), and whether it was opened straight to that device (Back
    // then closes it rather than showing the list).
    var accessOpen by rememberSaveable { mutableStateOf(false) }
    var accessDevice by rememberSaveable { mutableStateOf<String?>(null) }
    var accessDirect by rememberSaveable { mutableStateOf(false) }
    val closeAccess: () -> Unit = {
        if (accessDevice != null && !accessDirect) {
            accessDevice = null
        } else {
            accessOpen = false
            accessDevice = null
            accessDirect = false
        }
    }
    val openAccess: (String?) -> Unit = { npub ->
        accessOpen = true
        accessDevice = npub
        accessDirect = npub != null
    }
    var sheetOpen by remember { mutableStateOf(false) }
    var inviteOpen by remember { mutableStateOf(false) }
    // Files: Received or Sent (the top bar's menu acts on Sent).
    var filesSide by rememberSaveable { mutableStateOf("received") }
    var filesMenu by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }

    // Files-tab badge: inbox arrivals since the tab was last open.
    var seenInbox by remember { mutableStateOf(ClientHolder.inboxVersion) }
    LaunchedEffect(ClientHolder.inboxVersion, tab) {
        if (tab == Tab.Files) seenInbox = ClientHolder.inboxVersion
    }
    val newFiles = ClientHolder.inboxVersion - seenInbox

    // A tapped notification: open its conversation or tab.
    LaunchedEffect(NavRequest.chat, NavRequest.tab) {
        NavRequest.chat?.let {
            chatPeer = it
            tab = Tab.Chat
            settingsOpen = false
            accessOpen = false
            NavRequest.chat = null
        }
        NavRequest.tab?.let { key ->
            if (key == "settings") {
                settingsOpen = true
            } else {
                Tab.entries.firstOrNull { it.key == key }?.let { tab = it }
                settingsOpen = false
                // Access sits above the tabs: close it, or the tab the
                // notification asked for stays hidden under it.
                accessOpen = false
                accessDevice = null
                accessDirect = false
            }
            NavRequest.tab = null
        }
    }

    val inConversation = tab == Tab.Chat && chatPeer != null && !settingsOpen && !accessOpen
    BackHandler(enabled = settingsOpen) { settingsOpen = false }
    BackHandler(enabled = accessOpen) { closeAccess() }
    BackHandler(enabled = inConversation) { chatPeer = null }

    // Disconnect is undone by Reconnect, so it acts at once (as on
    // desktop); Forget is the one that asks.
    val disconnect: () -> Unit = {
        scope.launch { withContext(Dispatchers.IO) { ClientHolder.disconnect(context) } }
    }
    val reconnect: () -> Unit = {
        scope.launch { withContext(Dispatchers.IO) { ClientHolder.reconnect(context) } }
    }
    // After Forget (the mesh is left and the device deleted): run
    // standalone and drop back to the join flow.
    val forgotten: () -> Unit = {
        scope.launch {
            val secret = withContext(Dispatchers.IO) {
                IdentityStore.load(context) ?: generateIdentity().secretHex.also {
                    IdentityStore.save(context, it)
                }
            }
            withContext(Dispatchers.IO) { ClientHolder.restart(secret, null) }
            settingsOpen = false
            meshDir = null
        }
    }
    val openChat: (String) -> Unit = { npub ->
        chatPeer = npub
        tab = Tab.Chat
    }

    // A terminal takes the whole screen while it is open; Back closes it.
    ClientHolder.terminal?.let { t ->
        TerminalScreen(t, onClose = { ClientHolder.closeTerminal() })
        return
    }

    Scaffold(
        topBar = {
            when {
                accessOpen -> TopAppBar(
                    title = {
                        val name = accessDevice?.let { n -> ClientHolder.roster?.firstOrNull { it.npub == n } }?.let { memberLabel(it) }
                        Text(name ?: "Access")
                    },
                    navigationIcon = {
                        IconButton(onClick = closeAccess) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                        }
                    },
                )
                settingsOpen -> TopAppBar(
                    title = { Text("Settings") },
                    navigationIcon = {
                        IconButton(onClick = { settingsOpen = false }) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                        }
                    },
                )
                inConversation -> ConversationTopBar(chatPeer!!, onBack = { chatPeer = null })
                else -> TopAppBar(
                    title = { Text(tab.label) },
                    actions = {
                        // Sent history: clearing it is rare, so it lives
                        // in the overflow menu, not beside the switch.
                        if (tab == Tab.Files && filesSide == "sent") {
                            Box {
                                IconButton(onClick = { filesMenu = true }) {
                                    Icon(Icons.Outlined.MoreVert, contentDescription = "More options")
                                }
                                DropdownMenu(expanded = filesMenu, onDismissRequest = { filesMenu = false }) {
                                    DropdownMenuItem(
                                        text = { Text("Clear sent history") },
                                        leadingIcon = { Icon(Icons.Outlined.DeleteSweep, null) },
                                        enabled = ClientHolder.transfers.any {
                                            !it.incoming && it.status != ClientHolder.TransferStatus.ACTIVE
                                        },
                                        onClick = { filesMenu = false; confirmClear = true },
                                    )
                                }
                            }
                        }
                        MeshButton(onClick = { sheetOpen = true })
                    },
                )
            }
        },
        bottomBar = {
            if (!settingsOpen && !accessOpen && !inConversation) {
                NavigationBar {
                    Tab.entries.forEach { t ->
                        val count = when (t) {
                            Tab.Chat -> ClientHolder.unreadTotal
                            Tab.Devices -> ClientHolder.joinRequests.size
                            Tab.Files -> newFiles
                            Tab.Services -> 0
                        }
                        val selected = tab == t
                        NavigationBarItem(
                            selected = selected,
                            onClick = { tab = t },
                            icon = {
                                BadgedBox(badge = { if (count > 0) Badge { Text("$count") } }) {
                                    Icon(tabIcon(t, selected), contentDescription = null)
                                }
                            },
                            label = { Text(t.label) },
                        )
                    }
                }
            }
        },
    ) { padding ->
        Box(
            Modifier
                .padding(padding)
                .consumeWindowInsets(padding)
                .fillMaxSize(),
        ) {
            when {
                accessOpen -> AccessScreen(
                    device = accessDevice,
                    onDevice = { accessDevice = it; accessDirect = false },
                )
                settingsOpen -> SettingsScreen(
                    onAccess = { openAccess(null) },
                    onInvite = { inviteOpen = true },
                    onDisconnect = disconnect,
                    onReconnect = reconnect,
                    onForgotten = forgotten,
                )
                tab == Tab.Devices -> DevicesScreen(
                    onOpenChat = openChat,
                    onInvite = { inviteOpen = true },
                    onAccess = { openAccess(it) },
                )
                tab == Tab.Chat -> {
                    val peer = chatPeer
                    if (peer == null) {
                        ChatListScreen(onOpen = { chatPeer = it }, onInvite = { inviteOpen = true })
                    } else {
                        ConversationScreen(peer)
                    }
                }
                tab == Tab.Files -> FilesScreen(side = filesSide, onSide = { filesSide = it })
                tab == Tab.Services -> ServicesScreen()
            }
        }
    }

    if (sheetOpen) {
        MeshSheet(
            onDismiss = { sheetOpen = false },
            onInvite = { sheetOpen = false; inviteOpen = true },
            onSettings = { sheetOpen = false; settingsOpen = true },
            onDisconnect = { sheetOpen = false; disconnect() },
            onReconnect = { sheetOpen = false; reconnect() },
        )
    }
    if (inviteOpen) InviteDialog(onDismiss = { inviteOpen = false })
    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("Clear sent history?") },
            text = { Text("The list of sent files is cleared. The files themselves are not affected.") },
            confirmButton = {
                Button(onClick = { confirmClear = false; ClientHolder.clearSent() }) { Text("Clear") }
            },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Cancel") } },
        )
    }
}

/** Selected tabs fill their icon, the rest are outlined (Material's
 * convention). */
private fun tabIcon(t: Tab, selected: Boolean): ImageVector = when (t) {
    Tab.Devices -> if (selected) Icons.Filled.Devices else Icons.Outlined.Devices
    Tab.Chat -> if (selected) Icons.AutoMirrored.Filled.Chat else Icons.AutoMirrored.Outlined.Chat
    Tab.Files -> if (selected) Icons.Filled.Folder else Icons.Outlined.Folder
    Tab.Services -> if (selected) Icons.Filled.SwapHoriz else Icons.Outlined.SwapHoriz
}

// ---------------------------------------------------------------- join

/** Joining: paste or scan a mesh device's pairing code, then wait for
 * that device to approve this phone. */
@Composable
private fun JoinScreen(onJoined: (String) -> Unit) {
    val context = LocalContext.current
    // ClientHolder.startFromPrefs owns the pre-rename directory migration;
    // a device that is not joined has no legacy dir, so just use the name.
    val dir = remember { File(context.filesDir, "device") }

    var ownerNpub by remember { mutableStateOf<String?>(null) }
    // The whole scanned or pasted code: a private mesh's QR also names its
    // relays, and the join goes through them.
    var ownerTarget by remember { mutableStateOf<String?>(null) }
    var ownerField by remember { mutableStateOf("") }
    var failed by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    var attempt by remember { mutableStateOf(0) }
    var deviceNpub by remember { mutableStateOf<String?>(null) }

    val qrScanner = rememberLauncherForActivityResult(ScanContract()) { result ->
        result.contents?.let { raw -> Pairing.parse(raw)?.let { raw.trim() to it } }?.let { (raw, np) ->
            ownerNpub = np
            ownerTarget = raw
            failed = false
        } ?: if (result.contents != null) toast(context, "That code is not a Noscat pairing code") else Unit
    }

    val column = Modifier
        .fillMaxSize()
        .systemBarsPadding()
        .imePadding()
        .verticalScroll(rememberScrollState())
        .padding(horizontal = 24.dp, vertical = 32.dp)

    if (ownerNpub == null) {
        val pasted = Pairing.parse(ownerField)
        Column(column, verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Logo(56.dp)
            Text("Join a mesh", style = MaterialTheme.typography.headlineMedium)
            Text(
                "Ask a device in your mesh to let this phone in. On that device, open " +
                    "Invite a device (or run noscat mesh qr on a computer), then scan or paste its code.",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))
            Button(
                onClick = {
                    qrScanner.launch(
                        ScanOptions()
                            .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                            .setPrompt("Scan the pairing code of a device in the mesh")
                            .setBeepEnabled(false)
                            .setOrientationLocked(true),
                    )
                },
                modifier = Modifier.fillMaxWidth().height(52.dp),
            ) {
                Icon(Icons.Outlined.QrCodeScanner, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text("Scan pairing code")
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                HorizontalDivider(Modifier.weight(1f))
                Text(
                    "  or  ",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                HorizontalDivider(Modifier.weight(1f))
            }
            OutlinedTextField(
                value = ownerField,
                onValueChange = { ownerField = it.trim() },
                label = { Text("Pairing code") },
                placeholder = { Text("noscat:npub1...") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
            )
            OutlinedButton(
                onClick = {
                    ownerNpub = pasted
                    ownerTarget = ownerField
                    failed = false
                },
                enabled = pasted != null,
                modifier = Modifier.fillMaxWidth().height(52.dp),
            ) { Text("Continue") }
        }
        return
    }

    // Step 2: automatic. meshJoin runs the device, sends the scanned
    // device a join request and waits for its invitation; the phone joins
    // by itself once that device approves, then the client restarts on the
    // mesh identity.
    LaunchedEffect(ownerNpub, attempt) {
        // The scanned device is the trust anchor: invitations from anyone
        // else are refused.
        val owner = ownerNpub ?: return@LaunchedEffect
        failed = false
        // A cancelled attempt still runs until its meshJoin returns (it
        // cannot be interrupted, and it holds the device directory): wait
        // for it rather than fail with "busy".
        snapshotFlow { ClientHolder.joinInFlight }.first { !it }
        // Held (set and cleared here, on the main thread) until a join
        // that succeeded is applied too: another attempt must not touch
        // the device directory while the client restarts on it.
        ClientHolder.joinInFlight = true
        val republish = launch {
            while (isActive) {
                runCatching {
                    withContext(Dispatchers.IO) {
                        meshPrepare(dir.absolutePath, ownerNpub, null)
                    }
                }.onSuccess { if (deviceNpub == null) deviceNpub = it }
                if (isActive) delay(30_000)
            }
        }
        // Not cancellable: Cancel or "Use another code" leaves the screen,
        // but a join the member approves meanwhile still joined the phone,
        // and must be kept (otherwise the device is in the mesh and the app
        // does not know it).
        try {
            val res = withContext(NonCancellable + Dispatchers.IO) {
                runCatching { meshJoin(dir.absolutePath, 180uL, ownerTarget ?: owner, null) }
            }
            republish.cancel()
            res.fold(
                { members ->
                    withContext(NonCancellable) {
                        AppPrefs.setMeshDir(context, dir.absolutePath)
                        // No secret: the client reads the device directory's
                        // own identity (the file is sealed under the storage
                        // key, so the app must never read it as text).
                        withContext(Dispatchers.IO) {
                            ClientHolder.restart(null, dir.absolutePath)
                        }
                        ClientHolder.ensureRunning(context)
                        ClientHolder.logLine("joined: ${members.size} device(s)")
                        onJoined(dir.absolutePath)
                    }
                },
                {
                    ClientHolder.logLine("join failed: $it")
                    failure = it.message
                    failed = true
                },
            )
        } finally {
            republish.cancel()
            ClientHolder.joinInFlight = false
        }
    }

    val restart = {
        ownerNpub = null
        ownerTarget = null
        deviceNpub = null
    }
    Column(
        column,
        verticalArrangement = Arrangement.spacedBy(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(Modifier.height(32.dp))
        if (failed) {
            Icon(
                Icons.Outlined.ErrorOutline,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error,
                modifier = Modifier.size(48.dp),
            )
            Text("Could not join", style = MaterialTheme.typography.headlineSmall)
            Text(
                failure?.let(ClientHolder::scrub) ?: "The approval never arrived.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
            )
            Text(
                "Make sure that device is running, then approve this phone on its Devices page " +
                    "(on a computer: noscat mesh requests).",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))
            Button(onClick = { attempt++ }, modifier = Modifier.fillMaxWidth().height(52.dp)) {
                Text("Try again")
            }
            OutlinedButton(onClick = restart, modifier = Modifier.fillMaxWidth().height(52.dp)) {
                Text("Use another code")
            }
        } else {
            CircularProgressIndicator(Modifier.size(48.dp))
            Text("Waiting for approval", style = MaterialTheme.typography.headlineSmall)
            Text(
                "The device you scanned now shows a join request on its Devices page. " +
                    "Approve it there; this phone joins on its own.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            deviceNpub?.let { npub ->
                Spacer(Modifier.height(8.dp))
                Text(
                    "Check that the request shows this ID",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text(
                        shortId(npub),
                        style = MaterialTheme.typography.titleMedium,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                    )
                }
            }
            Spacer(Modifier.height(16.dp))
            TextButton(onClick = restart) { Text("Cancel") }
        }
    }
}

// ------------------------------------------------------------- devices

/** The mesh home: this phone, then the other devices and what each can
 * do. Tapping a device opens its chat; its icons send a file and share
 * the clipboard; long-press lists them all. (Forwards start from a
 * service on the Services tab.) */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DevicesScreen(onOpenChat: (String) -> Unit, onInvite: () -> Unit, onAccess: (String) -> Unit) {
    val context = LocalContext.current
    val now = rememberNow()
    // Whether each device is blocked, for its menu.
    val access = rememberAccess()
    val members = ClientHolder.roster
    var clipTarget by remember { mutableStateOf<Pair<String, String>?>(null) }
    var renaming by remember { mutableStateOf(false) }
    val pickFile = rememberFileSender()

    PullToRefreshBox(
        isRefreshing = ClientHolder.syncing,
        onRefresh = { ClientHolder.syncRoster() },
        modifier = Modifier.fillMaxSize(),
    ) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 16.dp)) {
            // Join requests on top: a device that scanned this phone's code
            // asks to join. Its name is its own claim, so the short ID is
            // shown to compare with the joining device's screen.
            items(ClientHolder.joinRequests.toList(), key = { "req-${it.npub}" }) { r ->
                JoinRequestCard(r)
            }

            item(key = "self-label") { SectionLabel("This phone") }
            item(key = "self") {
                val selfNpub = ClientHolder.myNpub
                val name = AppPrefs.deviceName(context)?.takeIf { it.isNotBlank() } ?: android.os.Build.MODEL
                ListItem(
                    leadingContent = {
                        Avatar(
                            selfNpub ?: name,
                            name,
                            presence = if (meshState() == MeshState.Connected) Presence.Connected else Presence.Offline,
                        )
                    },
                    headlineContent = { Text(name, fontWeight = FontWeight.Medium) },
                    supportingContent = {
                        Text(if (meshState() == MeshState.Connected) "this phone" else "this phone, not connected")
                    },
                    trailingContent = {
                        IconButton(onClick = { renaming = true }) {
                            Icon(Icons.Outlined.Edit, contentDescription = "Rename this phone")
                        }
                    },
                )
            }

            item(key = "others-label") { SectionLabel("Other devices") }
            val list = members
            when {
                list == null -> item(key = "loading") {
                    Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                }
                list.isEmpty() -> item(key = "empty") {
                    EmptyState(
                        Icons.Outlined.PersonAdd,
                        "No other devices yet",
                        "Show a device this phone's pairing code to add it.",
                    ) {
                        Button(onClick = onInvite) {
                            Icon(Icons.Outlined.QrCode2, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("Invite a device")
                        }
                    }
                }
                else -> items(list, key = { it.npub }) { m ->
                    DeviceRow(
                        member = m,
                        now = now,
                        onChat = { onOpenChat(m.npub) },
                        onSend = { pickFile(m.npub) },
                        onClipboard = {
                            val text = clipboardText(context)
                            if (text.isNullOrEmpty()) toast(context, "The clipboard is empty")
                            else clipTarget = m.npub to text
                        },
                        onTerminal = if (m.control) {
                            { ClientHolder.openTerminal(m.npub, memberLabel(m)) }
                        } else null,
                        blocked = access?.blocked?.contains(m.npub) == true,
                        onAccess = { onAccess(m.npub) },
                    )
                }
            }
        }
    }

    clipTarget?.let { (peer, text) ->
        ClipboardDialog(peer, text, onDismiss = { clipTarget = null })
    }
    if (renaming) RenameDialog(onDismiss = { renaming = false })
}

@Composable
private fun JoinRequestCard(r: ClientHolder.JoinReq) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.PersonAdd, contentDescription = null)
                Spacer(Modifier.width(12.dp))
                Text(
                    "${r.name?.takeIf { it.isNotBlank() } ?: "A device"} wants to join",
                    style = MaterialTheme.typography.titleMedium,
                )
            }
            Text(
                "Approve only a device you are setting up, and check that its screen shows this ID:",
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(shortId(r.npub), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyLarge)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = { ClientHolder.declineJoin(r.npub) }) { Text("Decline") }
                Spacer(Modifier.width(8.dp))
                Button(
                    onClick = { ClientHolder.approveJoin(r.npub) },
                    enabled = !r.approving && ClientHolder.client != null,
                ) { Text(if (r.approving) "Inviting..." else "Approve") }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DeviceRow(
    member: MeshMember,
    now: Long,
    onChat: () -> Unit,
    onSend: () -> Unit,
    onClipboard: () -> Unit,
    onTerminal: (() -> Unit)?,
    blocked: Boolean,
    onAccess: () -> Unit,
) {
    val name = memberLabel(member)
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var confirmBlock by remember { mutableStateOf(false) }
    val refused = ClientHolder.terminalRefused[member.npub]
    val presence = member.presence(now)
    var menu by remember { mutableStateOf(false) }
    Box {
        ListItem(
            modifier = Modifier.combinedClickable(onClick = onChat, onLongClick = { menu = true }),
            leadingContent = { Avatar(member.npub, name, presence = presence) },
            headlineContent = {
                Text(name, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            },
            supportingContent = {
                Column {
                    Text(
                        member.presenceText(now),
                        color = if (presence == Presence.Unreachable) Palette.Amber else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                    // Its services (0.8.0), opened from the Services tab.
                    val names = ClientHolder.meshServices.filter { it.npub == member.npub }.map { it.service.name }
                    if (names.isNotEmpty()) {
                        Text(
                            names.joinToString(", "),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    SendStatus(member.npub, Modifier.padding(top = 4.dp))
                }
            },
            trailingContent = {
                // The two actions that matter most stay visible (Send a
                // file; Terminal on devices that offer one); the overflow
                // opens every action, the same menu as a long press.
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onSend) {
                        Icon(Icons.Outlined.AttachFile, contentDescription = "Send a file to $name")
                    }
                    // After a refusal it greys out; trying again is still
                    // allowed, since the device may have changed its mind.
                    if (onTerminal != null) {
                        IconButton(onClick = onTerminal) {
                            Icon(
                                Icons.Outlined.Terminal,
                                contentDescription = refused ?: "Open a terminal on $name",
                                tint = if (refused != null) MaterialTheme.colorScheme.outline else LocalContentColor.current,
                            )
                        }
                    }
                    Box {
                        IconButton(onClick = { menu = true }) {
                            Icon(Icons.Outlined.MoreVert, contentDescription = "More actions for $name")
                        }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            DropdownMenuItem(
                                text = { Text("Chat") },
                                leadingIcon = { Icon(Icons.AutoMirrored.Outlined.Chat, null) },
                                onClick = { menu = false; onChat() },
                            )
                            DropdownMenuItem(
                                text = { Text("Send a file") },
                                leadingIcon = { Icon(Icons.Outlined.AttachFile, null) },
                                onClick = { menu = false; onSend() },
                            )
                            DropdownMenuItem(
                                text = { Text("Share clipboard") },
                                leadingIcon = { Icon(Icons.Outlined.ContentPaste, null) },
                                onClick = { menu = false; onClipboard() },
                            )
                            if (onTerminal != null) {
                                DropdownMenuItem(
                                    text = { Text("Open a terminal") },
                                    leadingIcon = { Icon(Icons.Outlined.Terminal, null) },
                                    onClick = { menu = false; onTerminal() },
                                )
                            }
                            HorizontalDivider()
                            // Both need the running client: offline the
                            // rules cannot be read or changed.
                            val connected = ClientHolder.client != null
                            DropdownMenuItem(
                                text = { Text("Access for this device") },
                                leadingIcon = { Icon(Icons.Outlined.Shield, null) },
                                enabled = connected,
                                onClick = { menu = false; onAccess() },
                            )
                            DropdownMenuItem(
                                text = { Text(if (blocked) "Unblock" else "Block") },
                                leadingIcon = { Icon(Icons.Outlined.Block, null) },
                                enabled = connected,
                                onClick = {
                                    menu = false
                                    if (blocked) {
                                        scope.launch {
                                            if (!withContext(Dispatchers.IO) { ClientHolder.setBlocked(member.npub, false) }) toast(context, "Couldn't unblock it")
                                        }
                                    } else {
                                        confirmBlock = true
                                    }
                                },
                            )
                        }
                    }
                }
            },
        )
    }
    if (confirmBlock) {
        BlockDialog(name, onDismiss = { confirmBlock = false }) {
            confirmBlock = false
            scope.launch {
                if (!withContext(Dispatchers.IO) { ClientHolder.setBlocked(member.npub, true) }) toast(context, "Couldn't block it")
            }
        }
    }
}

/** Send progress where the user acted: under a device's row and above
 * its conversation's input. "Sending photo.jpg · 42%" with a thin bar,
 * then "Sent photo.jpg" for a moment. Failures are toasts. */
@Composable
private fun SendStatus(peer: String, modifier: Modifier = Modifier) {
    val sends = ClientHolder.transfers.filter { !it.incoming && it.live && it.peer == peer }
    val active = sends.filter { it.status == ClientHolder.TransferStatus.ACTIVE }
    val doneIds = sends.filter { it.status == ClientHolder.TransferStatus.DONE }.map { it.id }.toSet()
    var seen by remember(peer) { mutableStateOf<Set<Long>?>(null) }
    var justSent by remember(peer) { mutableStateOf<String?>(null) }
    LaunchedEffect(doneIds) {
        val before = seen
        seen = doneIds
        if (before != null) {
            sends.lastOrNull { it.status == ClientHolder.TransferStatus.DONE && it.id !in before }?.let {
                justSent = it.name
                delay(4_000)
                justSent = null
            }
        }
    }
    if (active.isNotEmpty()) {
        val sent = active.sumOf { it.sent }
        val total = active.sumOf { it.total }
        val what = if (active.size == 1) active[0].name else "${active.size} files"
        Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                if (sent == 0L) "Sending $what · connecting" else "Sending $what · ${(sent * 100 / total.coerceAtLeast(1))}%",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (sent > 0 && total > 0) {
                LinearProgressIndicator(progress = { sent.toFloat() / total }, modifier = Modifier.fillMaxWidth())
            } else {
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        }
    } else {
        justSent?.let {
            Row(modifier, verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.Check, contentDescription = null, tint = Palette.Success, modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(4.dp))
                Text(
                    "Sent $it",
                    style = MaterialTheme.typography.labelMedium,
                    color = Palette.Success,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** A file picker that sends the picked file to the given device. */
@Composable
private fun rememberFileSender(): (String) -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var target by remember { mutableStateOf<String?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        val peer = target ?: return@rememberLauncherForActivityResult
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val f = withContext(Dispatchers.IO) { copyToCache(context, uri) }
            if (f == null) {
                toast(context, "Could not read that file")
            } else {
                withContext(Dispatchers.IO) { ClientHolder.sendFile(f.absolutePath, peer) }
            }
        }
    }
    return { peer ->
        target = peer
        picker.launch(arrayOf("*/*"))
    }
}

private fun clipboardText(context: Context): String? {
    val cm = context.getSystemService(ClipboardManager::class.java) ?: return null
    return cm.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()
}

/** Share the clipboard, after showing what is on it: the clipboard can
 * hold anything, so nothing leaves the phone unseen. */
@Composable
private fun ClipboardDialog(peer: String, text: String, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    val name = ClientHolder.nameOf(peer)
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Outlined.ContentPaste, contentDescription = null) },
        title = { Text("Share clipboard with $name?") },
        text = {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerHighest,
                shape = RoundedCornerShape(12.dp),
            ) {
                Text(
                    text,
                    maxLines = 8,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                )
            }
        },
        confirmButton = {
            Button(onClick = {
                onDismiss()
                // Delivered toast fires on the ChatDelivered event.
                scope.launch { withContext(Dispatchers.IO) { ClientHolder.sendClipboard(peer, text) } }
            }) { Text("Send") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun RenameDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val current = AppPrefs.deviceName(context) ?: android.os.Build.MODEL.orEmpty()
    var field by remember { mutableStateOf(current) }
    val name = field.trim()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Rename this phone") },
        text = {
            OutlinedTextField(
                value = field,
                onValueChange = { field = it },
                singleLine = true,
                label = { Text("Name") },
                supportingText = { Text("How other devices see this phone.") },
            )
        },
        confirmButton = {
            Button(
                enabled = name.isNotEmpty() && name != current,
                onClick = {
                    onDismiss()
                    scope.launch { withContext(Dispatchers.IO) { ClientHolder.rename(context, name) } }
                },
            ) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** The port on this phone a forward to [remote] starts with: the same
 * number, moved above 1024 when it is a privileged one an app cannot
 * listen on (22 becomes 8022, 80 becomes 8080). */
private fun localPortFor(remote: UShort): String =
    (if (remote < 1024u) remote.toInt() + 8000 else remote.toInt()).toString()

/** Forward a port on this phone to a member's service: the port starts
 * as the service's own ([localPortFor]). */
@Composable
private fun ForwardDialog(m: MeshService, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    var port by remember { mutableStateOf(localPortFor(m.service.port)) }
    val p = port.toUShortOrNull()?.takeIf { it > 0u }
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Outlined.SwapHoriz, contentDescription = null) },
        title = { Text("Forward to ${m.service.name}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    "A port on this phone reaches ${m.service.name} on ${ClientHolder.nameOf(m.npub)}.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                OutlinedTextField(
                    value = port,
                    onValueChange = { port = it.filter(Char::isDigit).take(5) },
                    label = { Text("Port on this phone") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                )
            }
        },
        confirmButton = {
            Button(
                enabled = p != null,
                onClick = {
                    val pp = p ?: return@Button
                    scope.launch {
                        withContext(Dispatchers.IO) {
                            ClientHolder.forwardService(m.npub, pp, m.service)
                        }
                        onDismiss()
                    }
                },
            ) { Text("Start") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

// ------------------------------------------------------------ services

/** Services (0.8.0): "In the mesh", every other member's services
 * grouped by member (Open and Copy address for web ones, Forward for TCP
 * ones), then the port forwards this phone runs; each makes a port here
 * reach a member's service. The phone offers no services itself. */
@Composable
private fun ServicesScreen() {
    val context = LocalContext.current
    // The holder's registries reconcile themselves via ForwardStopped and
    // ServicesChanged; this picks up anything since the tab was last open.
    // Again on each return to the app: a shared name may have moved hosts.
    LaunchedEffect(ClientHolder.resumes) {
        ClientHolder.refreshForwards()
        ClientHolder.refreshServices()
    }
    val forwards = ClientHolder.forwards
    val services = ClientHolder.meshServices
    var forwardTo by remember { mutableStateOf<MeshService?>(null) }
    // The shared name dialog, and the name it changes (null: a new one).
    var sharedOpen by remember { mutableStateOf(false) }
    var sharedExisting by remember { mutableStateOf<uniffi.noscat.SharedService?>(null) }
    val shared = ClientHolder.shared
    val webServices = services.filter { it.service.kind == ServiceKind.WEB }
    // Stop offers Undo: the same forward again (open connections through
    // it are gone either way), as on the desktop.
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    Box(Modifier.fillMaxSize()) {
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
        item { SectionLabel("In the mesh") }
        if (services.isEmpty()) {
            item {
                Text(
                    "Services other devices offer show here, ready to open or forward.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
        }
        services.toList().groupBy { it.npub }.forEach { (npub, list) ->
            val online = list.first().online
            item(key = "member-$npub") {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 4.dp),
                ) {
                    Avatar(npub, ClientHolder.nameOf(npub), size = 24.dp)
                    Spacer(Modifier.width(10.dp))
                    Text(ClientHolder.nameOf(npub), fontWeight = FontWeight.Medium)
                    if (!online) {
                        Spacer(Modifier.width(8.dp))
                        Text("offline", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.outline)
                    }
                }
            }
            items(list, key = { "svc-$npub-${it.service.name}" }) { m ->
                ServiceRow(m, onForward = { forwardTo = m })
            }
        }

        // Names served by backup hosts (0.10.0): one name for a web app
        // several members run, opening whichever answers first.
        if (shared.isNotEmpty() || webServices.isNotEmpty()) {
            item { SectionLabel("Shared names") }
            if (shared.isEmpty()) {
                item {
                    Text(
                        "When several devices run the same web app, one name can open whichever of them answers first.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                }
            }
            items(shared.toList(), key = { "shared-${it.service.name}" }) { r ->
                SharedRowItem(r, onEdit = { sharedExisting = r.service; sharedOpen = true })
            }
            if (webServices.isNotEmpty()) {
                item {
                    TextButton(
                        onClick = { sharedExisting = null; sharedOpen = true },
                        modifier = Modifier.padding(horizontal = 8.dp),
                    ) {
                        Icon(Icons.Outlined.Add, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text("New shared name")
                    }
                }
            }
        }

        // Forwards start from a service's Forward; the section lists what
        // runs, and only while something does.
        if (forwards.isNotEmpty()) {
            item { SectionLabel("Port forwards") }
            items(forwards.toList(), key = { it.id.toString() }) { f ->
                val localPort = f.local.substringAfterLast(':')
                val address = "localhost:$localPort"
                val peer = ClientHolder.nameOf(f.target)
                val reaches = ClientHolder.forwardServices[f.id]?.let { "reaches $it on $peer" }
                    ?: "reaches $peer"
                ListItem(
                    leadingContent = { IconTile(Icons.Outlined.SwapHoriz, Palette.Success, "Forwarding") },
                    headlineContent = { Text(address, fontWeight = FontWeight.Medium) },
                    supportingContent = { Text(reaches) },
                    trailingContent = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            IconButton(onClick = { copy(context, address, "Address copied") }) {
                                Icon(Icons.Outlined.ContentCopy, contentDescription = "Copy $address")
                            }
                            IconButton(onClick = {
                                val name = ClientHolder.forwardServices[f.id]
                                val service = services.firstOrNull { it.npub == f.target && it.service.name == name }
                                ClientHolder.cancelForward(f.id)
                                if (service != null) {
                                    scope.launch {
                                        val r = snackbar.showSnackbar(
                                            message = "Stopped forwarding $address",
                                            actionLabel = "Undo",
                                            duration = SnackbarDuration.Short,
                                        )
                                        if (r == SnackbarResult.ActionPerformed) {
                                            localPort.toUShortOrNull()?.let {
                                                ClientHolder.forwardService(f.target, it, service.service)
                                            }
                                        }
                                    }
                                }
                            }) {
                                Icon(Icons.Outlined.Stop, contentDescription = "Stop the forward to $address")
                            }
                        }
                    },
                )
            }
        }
    }
    SnackbarHost(hostState = snackbar, modifier = Modifier.align(Alignment.BottomCenter))
    }
    forwardTo?.let { ForwardDialog(it, onDismiss = { forwardTo = null }) }
    if (sharedOpen) SharedDialog(sharedExisting, webServices, onDismiss = { sharedOpen = false })
}

/** A host as people read it: "immich on Home Server". */
private fun hostWords(h: uniffi.noscat.SharedHost): String = "${h.service} on ${ClientHolder.nameOf(h.npub)}"

/** A shared name: where it opens and which device serves it now, with
 * Open, Copy address, Change and Forget. */
@Composable
private fun SharedRowItem(r: ClientHolder.SharedRow, onEdit: () -> Unit) {
    val context = LocalContext.current
    var confirmForget by remember { mutableStateOf(false) }
    if (confirmForget) {
        AlertDialog(
            onDismissRequest = { confirmForget = false },
            title = { Text("Forget ${r.service.name}?") },
            text = { Text("Its address stops opening on this phone. The devices keep their services.") },
            confirmButton = {
                TextButton(onClick = { confirmForget = false; ClientHolder.removeShared(r.service.name) }) { Text("Forget") }
            },
            dismissButton = { TextButton(onClick = { confirmForget = false }) { Text("Cancel") } },
        )
    }
    val url = r.url
    ListItem(
        leadingContent = {
            IconTile(
                Icons.Outlined.Language,
                if (r.serving != null) Palette.Success else Palette.Offline,
                r.serving?.let { "Served by ${hostWords(it)}" } ?: "Not opened yet",
            )
        },
        headlineContent = { Text(r.service.name, fontWeight = FontWeight.Medium) },
        supportingContent = {
            Text(
                r.serving?.let { "served by ${hostWords(it)}" } ?: r.service.hosts.joinToString(", then ") { hostWords(it) },
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        },
        trailingContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (url != null) {
                    IconButton(onClick = {
                        try {
                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                        } catch (_: ActivityNotFoundException) {
                            toast(context, "No browser to open it in")
                        }
                    }) { Icon(Icons.Outlined.OpenInNew, contentDescription = "Open ${r.service.name} in the browser") }
                }
                IconButton(onClick = onEdit) {
                    Icon(Icons.Outlined.Edit, contentDescription = "Change the devices that serve ${r.service.name}")
                }
                IconButton(onClick = { confirmForget = true }) {
                    Icon(Icons.Outlined.Delete, contentDescription = "Forget ${r.service.name}")
                }
            }
        },
    )
}

/** New or changed shared name: its name, and the members' web services
 * that serve it, first choice first, in the order tapped. */
@Composable
private fun SharedDialog(existing: uniffi.noscat.SharedService?, candidates: List<MeshService>, onDismiss: () -> Unit) {
    var name by remember { mutableStateOf(existing?.name ?: "") }
    val hosts = remember { mutableStateListOf<uniffi.noscat.SharedHost>().apply { existing?.hosts?.let { addAll(it) } } }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Outlined.Language, contentDescription = null) },
        title = { Text(if (existing == null) "New shared name" else "Change ${existing.name}") },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.verticalScroll(rememberScrollState()),
            ) {
                OutlinedTextField(
                    value = name,
                    // The core's rule: ASCII letters, digits and '-'.
                    onValueChange = { name = it.lowercase().filter { c -> c in 'a'..'z' || c in '0'..'9' || c == '-' }.take(63); error = null },
                    label = { Text("Name") },
                    supportingText = { Text("Opens at ${name.ifEmpty { "name" }}.shared.localhost") },
                    singleLine = true,
                )
                Text("Devices that serve it, first choice first", style = MaterialTheme.typography.labelMedium)
                // Hosts saved earlier that no member offers now stay
                // listed, so they can be taken out and the numbers add up.
                val offered = candidates.map { uniffi.noscat.SharedHost(it.npub, it.service.name) }
                (offered + hosts.filter { it !in offered }).forEach { h ->
                    val at = hosts.indexOf(h)
                    val gone = h !in offered
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                when {
                                    at >= 0 -> { hosts.removeAt(at); error = null }
                                    hosts.size >= 8 -> error = "At most 8 devices may serve one name"
                                    else -> { hosts.add(h); error = null }
                                }
                            }
                            .padding(vertical = 4.dp),
                    ) {
                        Checkbox(checked = at >= 0, onCheckedChange = null)
                        Spacer(Modifier.width(8.dp))
                        val words = if (gone) "${hostWords(h)} (not offered now)" else hostWords(h)
                        Text(if (at >= 0) "${at + 1}. $words" else words)
                    }
                }
                Text(
                    "It stays with one device until that device cannot be reached, then moves to the next. " +
                        "The devices share no data, so moving may need a new sign-in, and each can receive the " +
                        "site's login cookies: choose only devices you trust with that login.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = {
            Button(
                enabled = !busy && name.isNotEmpty() && hosts.isNotEmpty(),
                onClick = {
                    // The core refuses these too, in words for the CLI.
                    val taken = name != existing?.name && ClientHolder.shared.any { it.service.name == name }
                    error = when {
                        name.startsWith("-") || name.endsWith("-") -> "A name cannot start or end with '-'"
                        name.all { it.isDigit() } -> "A name needs a letter"
                        taken -> "There is already a shared name $name: change that one instead"
                        else -> null
                    }
                    if (error != null) return@Button
                    busy = true
                    ClientHolder.saveShared(uniffi.noscat.SharedService(name, hosts.toList()), existing?.name) { err ->
                        busy = false
                        if (err == null) onDismiss() else error = err
                    }
                },
            ) { Text(if (busy) "Saving..." else "Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** A URL fit to show: never one naming a device by its key, only by its
 * name (an unnamed member's URL still opens; it just is not shown). */
private fun shownUrl(url: String): String? =
    url.removePrefix("http://").takeIf { !it.contains("npub1") }

/** One member's service: Open and Copy address for a web one (the
 * client's proxy serves it at a `*.localhost` address the browser sends
 * to this phone), Forward for a TCP one. */
@Composable
private fun ServiceRow(m: MeshService, onForward: () -> Unit) {
    val context = LocalContext.current
    val web = m.service.kind == ServiceKind.WEB
    val url = m.url
    val who = ClientHolder.nameOf(m.npub)
    ListItem(
        // An offline member's services stay listed, dimmed.
        modifier = if (m.online) Modifier else Modifier.alpha(0.55f),
        leadingContent = {
            IconTile(
                if (web) Icons.Outlined.Language else Icons.Outlined.Cable,
                if (m.online) Palette.Success else Palette.Offline,
                if (m.online) "$who is online" else "$who is offline",
            )
        },
        headlineContent = { Text(m.service.name, fontWeight = FontWeight.Medium) },
        supportingContent = {
            Text(
                when {
                    !web && m.service.port == 0.toUShort() -> "TCP, on its network"
                    !web -> "TCP, port ${m.service.port}"
                    url == null -> "opens in the browser while Noscat is connected"
                    else -> shownUrl(url) ?: "web"
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        trailingContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (web && url != null) {
                    IconButton(onClick = { copy(context, url, "Address copied") }) {
                        Icon(Icons.Outlined.ContentCopy, contentDescription = "Copy the address of ${m.service.name}")
                    }
                    IconButton(
                        enabled = m.online,
                        onClick = {
                            try {
                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                            } catch (_: ActivityNotFoundException) {
                                toast(context, "No browser to open it in")
                            }
                        },
                    ) { Icon(Icons.Outlined.OpenInNew, contentDescription = "Open ${m.service.name} in the browser") }
                } else if (!web) {
                    IconButton(enabled = ClientHolder.nodeUp, onClick = onForward) {
                        Icon(Icons.Outlined.SwapHoriz, contentDescription = "Forward a port here to ${m.service.name}")
                    }
                }
            }
        },
    )
}

/** A list row's leading icon on a tonal tile. With [ring], the tile is
 * round with a status halo around it (green online or running, grey
 * offline), like the desktop's Services rows and the logo's ring;
 * [ringLabel] says the same in words for TalkBack. */
@Composable
private fun IconTile(icon: ImageVector, ring: Color? = null, ringLabel: String? = null) {
    val shape = if (ring == null) RoundedCornerShape(12.dp) else CircleShape
    val tile = @Composable {
        Box(
            Modifier
                .size(40.dp)
                .background(MaterialTheme.colorScheme.surfaceContainerHigh, shape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, contentDescription = ringLabel, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    if (ring == null) {
        tile()
    } else {
        Box(
            Modifier
                .border(2.dp, ring, CircleShape)
                .padding(3.dp),
        ) { tile() }
    }
}

// --------------------------------------------------------------- files

/** Files: Received (the inbox, with who sent each file) and Sent (the
 * send history), each with its live transfers on top. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FilesScreen(side: String, onSide: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    // The inbox re-lists whenever a transfer lands (or a file is deleted).
    val inboxVersion = ClientHolder.inboxVersion
    // Listed off the main thread (a directory read and a stat per file).
    val inbox = remember { mutableStateOf(emptyList<InboxFile>()) }
    LaunchedEffect(inboxVersion) { inbox.value = withContext(Dispatchers.IO) { inboxFiles(context) } }

    // Delete: confirm first, then trash with an undo snackbar. The file
    // hides in .trash until the next app start, so Undo works even after
    // the snackbar is gone.
    val snackbar = remember { SnackbarHostState() }
    var confirmDelete by remember { mutableStateOf<File?>(null) }
    val incoming = side == "received"
    val transfers = ClientHolder.transfers

    Box(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 16.dp)) {
            item {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                ) {
                    SingleChoiceSegmentedButtonRow(Modifier.weight(1f)) {
                        listOf("received" to "Received", "sent" to "Sent").forEachIndexed { i, (key, label) ->
                            SegmentedButton(
                                selected = side == key,
                                onClick = { onSide(key) },
                                shape = SegmentedButtonDefaults.itemShape(i, 2),
                            ) { Text(label) }
                        }
                    }
                }
            }

            // Sends of any state; receives only while under way (a
            // finished one is an inbox file below).
            val rows = transfers.asReversed().filter {
                it.incoming == incoming &&
                    (!incoming || (it.live && it.status != ClientHolder.TransferStatus.DONE))
            }
            items(rows, key = { "t-${it.incoming}-${it.id}-${it.at}" }) { t ->
                TransferRow(t, ClientHolder.nameOf(t.peer), scope)
            }

            if (incoming) {
                val files = inbox.value
                if (files.isEmpty() && rows.isEmpty()) {
                    item {
                        EmptyState(
                            Icons.Outlined.FolderOpen,
                            "Nothing received yet",
                            "Files your devices send land here, even while the app is closed.",
                        )
                    }
                } else if (files.isNotEmpty()) {
                    item {
                        SectionLabel(
                            "${files.size} file${if (files.size == 1) "" else "s"} · ${formatSize(files.sumOf { it.size })}",
                        )
                    }
                }
                items(files, key = { "f-${it.file.name}" }) { entry ->
                    val f = entry.file
                    val from = ClientHolder.senderOf(f)?.let(ClientHolder::nameOf)
                    ListItem(
                        modifier = Modifier.clickable { openInboxFile(context, f) },
                        leadingContent = { IconTile(fileIcon(f.name)) },
                        headlineContent = {
                            Text(f.name, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        },
                        supportingContent = {
                            Text(
                                listOfNotNull(from?.let { "from $it" }, formatSize(entry.size), whenText(entry.modified))
                                    .joinToString(" · "),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        trailingContent = {
                            IconButton(onClick = { confirmDelete = f }) {
                                Icon(Icons.Outlined.Delete, contentDescription = "Delete ${f.name}")
                            }
                        },
                    )
                }
            } else if (rows.isEmpty()) {
                item {
                    EmptyState(
                        Icons.Outlined.Upload,
                        "Nothing sent yet",
                        "Send a file from a device on Devices, or from a conversation.",
                    )
                }
            }
        }
        SnackbarHost(hostState = snackbar, modifier = Modifier.align(Alignment.BottomCenter))
    }

    confirmDelete?.let { f ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text("Delete file?") },
            text = { Text("${f.name} is removed from this phone. You can undo for a few seconds.") },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                    onClick = {
                        confirmDelete = null
                        if (ClientHolder.trashInboxFile(context, f)) {
                            scope.launch {
                                val r = snackbar.showSnackbar(
                                    message = "Deleted ${f.name}",
                                    actionLabel = "Undo",
                                    duration = SnackbarDuration.Long,
                                )
                                if (r == SnackbarResult.ActionPerformed) {
                                    ClientHolder.restoreInboxFile(context, f.name)
                                }
                            }
                        } else {
                            toast(context, "Could not delete ${f.name}")
                        }
                    },
                ) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("Cancel") } },
        )
    }
}

/** A transfer: its state at the right as an icon carrying the colour and
 * a quiet word, progress while active, Stop or Send again. */
@Composable
private fun TransferRow(
    t: ClientHolder.TransferEntry,
    peer: String,
    scope: kotlinx.coroutines.CoroutineScope,
) {
    val active = t.status == ClientHolder.TransferStatus.ACTIVE
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val (icon, tint, word) = when (t.status) {
        ClientHolder.TransferStatus.ACTIVE -> Triple(null, muted, if (t.sent == 0L) "Connecting" else "${t.percent}%")
        ClientHolder.TransferStatus.DONE ->
            Triple(Icons.Outlined.CheckCircle, Palette.Success, if (t.incoming) "Received" else "Delivered")
        // Incomplete is not a failure: sending the same file again resumes.
        ClientHolder.TransferStatus.PARTIAL -> Triple(Icons.Outlined.PauseCircle, Palette.Warning, "Incomplete")
        ClientHolder.TransferStatus.CANCELLED -> Triple(Icons.Outlined.Cancel, muted, "Stopped")
        ClientHolder.TransferStatus.FAILED -> Triple(Icons.Outlined.ErrorOutline, MaterialTheme.colorScheme.error, "Failed")
    }
    val size = if (active && t.total > 0) "${formatSize(t.sent)} of ${formatSize(t.total)}" else formatSize(t.total)
    val path = t.path
    // Whether the sent file is still there: checked off the main thread.
    var present by remember(path) { mutableStateOf(false) }
    LaunchedEffect(path) { present = path != null && withContext(Dispatchers.IO) { File(path).exists() } }
    val resendable = !t.incoming && !active && t.status != ClientHolder.TransferStatus.DONE && present
    Column {
        ListItem(
            leadingContent = { IconTile(fileIcon(t.name)) },
            headlineContent = {
                Text(t.name, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            },
            supportingContent = {
                Text(
                    "${if (t.incoming) "from" else "to"} $peer · $size · ${whenText(t.at)}",
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            trailingContent = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (icon != null) {
                        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                    }
                    Text(
                        word,
                        style = MaterialTheme.typography.labelLarge,
                        color = if (t.status == ClientHolder.TransferStatus.FAILED) tint else muted,
                    )
                    if (active && !t.incoming) {
                        // The receiver keeps its resumable partial.
                        IconButton(onClick = {
                            scope.launch {
                                withContext(Dispatchers.IO) {
                                    ClientHolder.cancelTransfer(path ?: return@withContext, t.peer)
                                }
                            }
                        }) { Icon(Icons.Outlined.StopCircle, contentDescription = "Stop sending") }
                    } else if (resendable) {
                        IconButton(onClick = { ClientHolder.sendFile(path!!, t.peer) }) {
                            Icon(
                                Icons.Outlined.Refresh,
                                contentDescription = if (t.status == ClientHolder.TransferStatus.PARTIAL) {
                                    "Send again (resumes where it stopped)"
                                } else {
                                    "Send again"
                                },
                            )
                        }
                    }
                }
            },
        )
        if (active) {
            // Determinate once bytes move; a sweeping bar while it connects.
            val bar = Modifier.fillMaxWidth().padding(start = 72.dp, end = 16.dp, bottom = 8.dp)
            if (t.sent > 0 && t.total > 0) {
                LinearProgressIndicator(progress = { t.percent / 100f }, modifier = bar)
            } else {
                LinearProgressIndicator(bar)
            }
        }
    }
}

// ------------------------------------------------------------ settings

/** Settings, grouped as on the desktop: This phone (name, pairing code),
 * Appearance, Diagnostics, and the Danger zone (Disconnect, reversible
 * and immediate; Forget mesh, behind a confirm). */
@Composable
private fun SettingsScreen(
    onAccess: () -> Unit,
    onInvite: () -> Unit,
    onDisconnect: () -> Unit,
    onReconnect: () -> Unit,
    onForgotten: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var confirmForget by remember { mutableStateOf(false) }
    var forgetting by remember { mutableStateOf(false) }
    var forgetError by remember { mutableStateOf<String?>(null) }

    // Device name: what other devices see. Empty falls back to the model.
    var currentName by remember {
        mutableStateOf(AppPrefs.deviceName(context) ?: android.os.Build.MODEL.orEmpty())
    }
    var nameField by remember { mutableStateOf(currentName) }
    var savedAt by remember { mutableStateOf(0L) }
    LaunchedEffect(savedAt) {
        if (savedAt > 0) {
            delay(2_000)
            savedAt = 0
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SettingsCard("This phone") {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Name", style = MaterialTheme.typography.titleSmall)
                val name = nameField.trim()
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = nameField,
                        onValueChange = { nameField = it },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(8.dp))
                    Button(
                        enabled = name.isNotEmpty() && name != currentName,
                        onClick = {
                            scope.launch {
                                withContext(Dispatchers.IO) { ClientHolder.rename(context, name) }
                                currentName = name
                                savedAt = System.currentTimeMillis()
                            }
                        },
                    ) { Text("Save") }
                }
                if (savedAt > 0) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Filled.Check, null, tint = Palette.Success, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Saved", style = MaterialTheme.typography.bodySmall, color = Palette.Success)
                    }
                } else {
                    Text(
                        "How other devices see this phone.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            CardDivider()
            SettingRow("Pairing code", "Scan or paste it on a new device to join.") {
                OutlinedButton(onClick = onInvite, enabled = ClientHolder.myNpub != null) { Text("Show") }
            }
        }

        NetworkCard()

        AccessSummaryCard(onOpen = onAccess)

        SettingsCard("Appearance") {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Theme", style = MaterialTheme.typography.titleSmall)
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    val options = listOf(
                        AppPrefs.THEME_SYSTEM to "System",
                        AppPrefs.THEME_LIGHT to "Light",
                        AppPrefs.THEME_DARK to "Dark",
                    )
                    options.forEachIndexed { i, (mode, label) ->
                        SegmentedButton(
                            selected = ThemeState.mode == mode,
                            onClick = { ThemeState.set(context, mode) },
                            shape = SegmentedButtonDefaults.itemShape(i, options.size),
                        ) { Text(label) }
                    }
                }
            }
        }

        // Diagnostics: the event log, collapsed until asked for (it is
        // long and only useful for bug reports), with copy either way.
        SettingsCard("Diagnostics") {
            var showLog by rememberSaveable { mutableStateOf(false) }
            SettingRow("Event log", "${ClientHolder.log.size} events, for bug reports.") {
                Row {
                    TextButton(onClick = { showLog = !showLog }) { Text(if (showLog) "Hide" else "Show") }
                    TextButton(onClick = {
                        copy(context, ClientHolder.log.joinToString("\n"), "Log copied")
                    }) { Text("Copy") }
                }
            }
            if (showLog) {
                Column(
                    Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    val lines = ClientHolder.log.take(40)
                    if (lines.isEmpty()) {
                        Text("No events yet", style = MaterialTheme.typography.bodySmall)
                    }
                    lines.forEach { line ->
                        Text(
                            line,
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }

        SettingsCard("Danger zone", danger = true) {
            if (ClientHolder.offline) {
                SettingRow("Reconnect", "Bring this phone back online as the same device.") {
                    Button(onClick = onReconnect, enabled = !forgetting) { Text("Reconnect") }
                }
            } else {
                SettingRow("Disconnect", "Go offline. This phone stays in the mesh; Reconnect brings it back.") {
                    OutlinedButton(onClick = onDisconnect, enabled = !forgetting) { Text("Disconnect") }
                }
            }
            CardDivider()
            // Forget: leave for good. Works while disconnected too.
            SettingRow("Forget mesh", "Leave the mesh and delete this phone's identity and mesh data.") {
                Button(
                    onClick = { forgetError = null; confirmForget = true },
                    enabled = !forgetting,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.error,
                    ),
                ) {
                    if (forgetting) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                        Text("Leaving")
                    } else {
                        Text("Forget")
                    }
                }
            }
            forgetError?.let {
                Text(
                    "Could not leave the mesh ($it). Nothing was deleted; try again when online.",
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                )
            }
        }
        Spacer(Modifier.height(16.dp))
    }

    if (confirmForget) {
        AlertDialog(
            onDismissRequest = { confirmForget = false },
            title = { Text("Forget this mesh?") },
            text = {
                Text(
                    "The other devices remove this phone from the mesh, and its " +
                        "identity, chats and mesh data are deleted here. Received files stay. " +
                        "To come back, join again as a new device.",
                )
            },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                    onClick = {
                        confirmForget = false
                        forgetting = true
                        scope.launch {
                            val err = withContext(Dispatchers.IO) { ClientHolder.forget(context) }
                            forgetting = false
                            if (err == null) onForgotten() else forgetError = err
                        }
                    },
                ) { Text("Forget mesh") }
            },
            dismissButton = { TextButton(onClick = { confirmForget = false }) { Text("Cancel") } },
        )
    }
}

/** The mesh's STUN servers, as on the desktop's Settings > Network: shared
 * by every member, used from each device's next start. */
@Composable
private fun NetworkCard() {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var version by remember { mutableStateOf(0) }
    val loaded by produceState<List<String>?>(null, version, ClientHolder.client) {
        value = withContext(Dispatchers.IO) { ClientHolder.meshStun() }
    }
    var field by remember { mutableStateOf("") }
    var seen by remember { mutableStateOf<List<String>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    // Fill the field when the list arrives or changes.
    if (loaded != null && loaded != seen) {
        field = loaded!!.joinToString(", ")
        seen = loaded
    }
    val typed = field.split(',', ' ').map { it.trim() }.filter { it.isNotEmpty() }
    SettingsCard("Network") {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("STUN servers", style = MaterialTheme.typography.titleSmall)
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = field,
                    onValueChange = { field = it; error = null },
                    singleLine = true,
                    enabled = loaded != null,
                    placeholder = { Text("None set (ip:port, ...)") },
                    isError = error != null,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                Button(
                    enabled = loaded != null && typed != seen,
                    onClick = {
                        scope.launch {
                            val failed = withContext(Dispatchers.IO) { ClientHolder.setMeshStun(typed) }
                            if (failed == null) {
                                toast(context, "STUN servers saved. Devices use them from their next start.")
                                version++
                            } else {
                                error = failed
                            }
                        }
                    },
                ) { Text("Save") }
            }
            Text(
                error ?: "How the mesh's devices learn their public address, as ip:port, separated by commas. " +
                    "Shared with every member. Empty: public servers, or none on a private mesh.",
                style = MaterialTheme.typography.bodySmall,
                color = if (error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
internal fun SettingsCard(title: String, danger: Boolean = false, content: @Composable ColumnScope.() -> Unit) {
    Column {
        Text(
            title.uppercase(),
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 4.dp, top = 16.dp, bottom = 8.dp),
        )
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            shape = RoundedCornerShape(16.dp),
            border = if (danger) BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.45f)) else null,
            modifier = Modifier.fillMaxWidth(),
        ) { Column(content = content) }
    }
}

/** A setting: title and description on the left, its control on the right. */
@Composable
internal fun SettingRow(title: String, description: String?, control: @Composable () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            description?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Spacer(Modifier.width(12.dp))
        control()
    }
}

@Composable
internal fun CardDivider() {
    HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.outlineVariant)
}

// ----------------------------------------------------------------- chat

/** Every device, latest conversation first, then device order. */
@Composable
private fun ChatListScreen(onOpen: (String) -> Unit, onInvite: () -> Unit) {
    val now = rememberNow()
    val list = ClientHolder.roster
    LazyColumn(Modifier.fillMaxSize()) {
        when {
            list == null -> item {
                Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            }
            list.isEmpty() -> item {
                EmptyState(
                    Icons.AutoMirrored.Outlined.Chat,
                    "No one to chat with yet",
                    "Once another device joins the mesh, chat with it here.",
                ) {
                    Button(onClick = onInvite) { Text("Invite a device") }
                }
            }
            else -> {
                // A stable sort keeps device order among the never-chatted.
                val sorted = list.sortedByDescending { ClientHolder.chatWith(it.npub).lastOrNull()?.at ?: 0L }
                items(sorted, key = { it.npub }) { m ->
                    val last = ClientHolder.chatWith(m.npub).lastOrNull()
                    val unread = ClientHolder.unread[m.npub] ?: 0
                    ListItem(
                        modifier = Modifier.clickable { onOpen(m.npub) },
                        leadingContent = { Avatar(m.npub, memberLabel(m), presence = m.presence(now)) },
                        headlineContent = {
                            Text(
                                memberLabel(m),
                                fontWeight = if (unread > 0) FontWeight.Bold else FontWeight.Medium,
                                maxLines = 1,
                            )
                        },
                        supportingContent = {
                            Text(
                                last?.let { (if (it.outgoing) "You: " else "") + it.text } ?: "No messages yet",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                color = if (unread > 0) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        },
                        trailingContent = {
                            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                last?.let {
                                    Text(listTime(it.at), style = MaterialTheme.typography.labelSmall)
                                }
                                if (unread > 0) Badge { Text("$unread") }
                            }
                        },
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ConversationTopBar(peer: String, onBack: () -> Unit) {
    val now = rememberNow()
    val member = ClientHolder.roster?.firstOrNull { it.npub == peer }
    val name = member?.let(::memberLabel) ?: ClientHolder.nameOf(peer)
    TopAppBar(
        navigationIcon = {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
            }
        },
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Avatar(peer, name, size = 36.dp, presence = member?.presence(now))
                Spacer(Modifier.width(12.dp))
                Column {
                    Text(name, style = MaterialTheme.typography.titleMedium, maxLines = 1)
                    member?.let {
                        Text(
                            it.presenceText(now),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        },
    )
}

/** Messages from one sender this close together form a group. */
private const val GROUP_WINDOW_MS = 5 * 60 * 1000L

/** The thread with one device. Tap a message that was not delivered to
 * send it again; long-press any message to copy or delete it. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ConversationScreen(peer: String) {
    var draft by rememberSaveable(peer) { mutableStateOf("") }
    val msgs = ClientHolder.chatWith(peer)
    val name = ClientHolder.nameOf(peer)
    val pickFile = rememberFileSender()

    // This conversation is on screen: nothing from this peer counts as
    // unread (re-armed when the message count changes).
    LaunchedEffect(peer, msgs.size) { ClientHolder.markRead(peer) }
    // On screen: no notifications for this conversation, and any shown go.
    val context = LocalContext.current
    DisposableEffect(peer) {
        ClientHolder.visibleChat = peer
        Notifier.cancelChat(context, peer)
        onDispose { if (ClientHolder.visibleChat == peer) ClientHolder.visibleChat = null }
    }
    // "delivered" shows on the newest delivered message only.
    val lastDelivered = msgs.indexOfLast { it.outgoing && it.delivered }

    Column(Modifier.fillMaxSize().imePadding()) {
        if (msgs.isEmpty()) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                EmptyState(
                    Icons.AutoMirrored.Outlined.Chat,
                    "Say hi to $name",
                    "Messages go straight to the device, encrypted.",
                )
            }
        } else {
            // reverseLayout pins the newest message at the bottom; items
            // are emitted newest first, each day's divider after (above)
            // its first message.
            LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                reverseLayout = true,
            ) {
                for (k in msgs.indices.reversed()) {
                    val m = msgs[k]
                    val prev = msgs.getOrNull(k - 1)
                    val newDay = prev == null || localDate(prev.at) != localDate(m.at)
                    val grouped = !newDay && prev != null && prev.outgoing == m.outgoing &&
                        m.at - prev.at < GROUP_WINDOW_MS
                    item(key = "m-${m.at}-$k") {
                        Bubble(
                            m,
                            showDelivered = k == lastDelivered,
                            modifier = Modifier.padding(top = if (grouped) 2.dp else 10.dp),
                            onRetry = { ClientHolder.retryChat(peer, m) },
                            onDelete = { ClientHolder.deleteChat(peer, m) },
                        )
                    }
                    if (newDay) {
                        item(key = "d-${localDate(m.at)}-$k") { DayDivider(m.at) }
                    }
                }
            }
        }

        SendStatus(peer, Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp))
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(start = 4.dp, end = 8.dp, top = 4.dp, bottom = 8.dp),
        ) {
            IconButton(onClick = { pickFile(peer) }) {
                Icon(Icons.Outlined.AttachFile, contentDescription = "Send a file to $name")
            }
            TextField(
                value = draft,
                onValueChange = { draft = it },
                placeholder = { Text("Message") },
                shape = RoundedCornerShape(24.dp),
                colors = TextFieldDefaults.colors(
                    focusedIndicatorColor = Color.Transparent,
                    unfocusedIndicatorColor = Color.Transparent,
                    disabledIndicatorColor = Color.Transparent,
                    focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                ),
                maxLines = 5,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            FilledIconButton(
                enabled = draft.isNotBlank(),
                onClick = {
                    val text = draft.trim()
                    if (text.isNotEmpty()) {
                        draft = ""
                        ClientHolder.sendChat(peer, text)
                    }
                },
                modifier = Modifier.size(48.dp),
            ) { Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Send") }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Bubble(
    m: ClientHolder.ChatMsg,
    showDelivered: Boolean,
    modifier: Modifier,
    onRetry: () -> Unit,
    onDelete: () -> Unit,
) {
    val context = LocalContext.current
    var menu by remember { mutableStateOf(false) }
    val (bg, fg) = if (m.outgoing) {
        Palette.Blue to Palette.OnColor
    } else {
        MaterialTheme.colorScheme.surfaceContainerHigh to MaterialTheme.colorScheme.onSurface
    }
    val time = clockTime(m.at)
    val meta = when {
        !m.outgoing -> time
        m.failed -> "$time · Not delivered, tap to try again"
        !m.delivered -> "$time · sending"
        showDelivered -> "$time · delivered"
        else -> time
    }
    Row(
        modifier.fillMaxWidth(),
        horizontalArrangement = if (m.outgoing) Arrangement.End else Arrangement.Start,
    ) {
        Box {
            Surface(
                color = bg,
                contentColor = fg,
                shape = RoundedCornerShape(18.dp),
                border = if (m.failed) BorderStroke(1.5.dp, MaterialTheme.colorScheme.error) else null,
                modifier = Modifier
                    .widthIn(max = 300.dp)
                    .combinedClickable(
                        onClick = { if (m.failed) onRetry() },
                        onLongClick = { menu = true },
                    ),
            ) {
                Column(Modifier.padding(horizontal = 14.dp, vertical = 8.dp)) {
                    Text(m.text, style = MaterialTheme.typography.bodyLarge, color = fg)
                    Text(
                        meta,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (m.failed) Color(0xFFFCA5A5) else fg.copy(alpha = 0.7f),
                    )
                }
            }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                if (m.failed) {
                    DropdownMenuItem(
                        text = { Text("Try again") },
                        leadingIcon = { Icon(Icons.Outlined.Refresh, null) },
                        onClick = { menu = false; onRetry() },
                    )
                }
                DropdownMenuItem(
                    text = { Text("Copy") },
                    leadingIcon = { Icon(Icons.Outlined.ContentCopy, null) },
                    onClick = { menu = false; copy(context, m.text, "Copied") },
                )
                DropdownMenuItem(
                    text = { Text("Delete") },
                    leadingIcon = { Icon(Icons.Outlined.Delete, null) },
                    onClick = { menu = false; onDelete() },
                )
            }
        }
    }
}

@Composable
private fun DayDivider(at: Long) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().padding(top = 16.dp, bottom = 4.dp),
    ) {
        HorizontalDivider(Modifier.weight(1f), color = MaterialTheme.colorScheme.outlineVariant)
        Text(
            dayLabel(at),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 12.dp),
        )
        HorizontalDivider(Modifier.weight(1f), color = MaterialTheme.colorScheme.outlineVariant)
    }
}

// ------------------------------------------------------------- helpers

private fun localDate(at: Long): LocalDate = Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault()).toLocalDate()

/** "Today", "Yesterday", then "Mon, Nov 23" (with the year once it is
 * not this year's). */
private fun dayLabel(at: Long): String {
    val day = localDate(at)
    val today = LocalDate.now()
    return when {
        day == today -> "Today"
        day == today.minusDays(1) -> "Yesterday"
        day.year == today.year -> day.format(DateTimeFormatter.ofPattern("EEE, MMM d"))
        else -> day.format(DateTimeFormatter.ofPattern("EEE, MMM d, yyyy"))
    }
}

private fun clockTime(at: Long): String =
    java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(at))

/** The chat list's time: the clock today, the weekday this week, else
 * the date. */
private fun listTime(at: Long): String {
    val day = localDate(at)
    val today = LocalDate.now()
    return when {
        day == today -> clockTime(at)
        day.isAfter(today.minusDays(7)) -> day.format(DateTimeFormatter.ofPattern("EEE"))
        else -> day.format(DateTimeFormatter.ofPattern("MMM d"))
    }
}

/** The best label for a device: its friendly name, else a generic one. */
internal fun memberLabel(member: MeshMember): String =
    member.name?.takeIf { it.isNotBlank() } ?: "Device"

private fun formatSize(bytes: Long): String = when {
    bytes >= 1 shl 20 -> "${bytes / (1 shl 20)} MB"
    bytes >= 1 shl 10 -> "${bytes / (1 shl 10)} KB"
    else -> "$bytes B"
}

/** A received file with what the list shows, read once off the main thread. */
private data class InboxFile(val file: File, val size: Long, val modified: Long)

/** Files received into the app inbox, newest first. The trash directory
 * is not inbox content. Blocking: call off the main thread. */
private fun inboxFiles(context: Context): List<InboxFile> {
    val dir = ClientHolder.inboxDir(context)
    // Partials and their resume sidecars are not files yet.
    return dir.listFiles()
        ?.filter {
            it.isFile && !it.name.startsWith(".") &&
                !it.name.endsWith(".noscat-part") && !it.name.endsWith(".noscat-sha")
        }
        ?.map { InboxFile(it, it.length(), it.lastModified()) }
        ?.sortedByDescending { it.modified }
        ?: emptyList()
}

/** "14:05" today, "Nov 24, 2026" before. */
private fun whenText(at: Long): String = android.text.format.DateUtils.formatSameDayTime(
    at,
    System.currentTimeMillis(),
    java.text.DateFormat.MEDIUM,
    java.text.DateFormat.SHORT,
).toString()

/** The icon for a file, by extension (case-insensitive): the shape alone
 * should say what kind of thing it is. */
private fun fileIcon(name: String): ImageVector {
    val ext = name.substringAfterLast('.', "").lowercase()
    return when (ext) {
        "jpg", "jpeg", "png", "gif", "webp", "heic", "bmp", "svg" -> Icons.Outlined.Image
        "mp4", "mov", "mkv", "webm", "avi" -> Icons.Outlined.Movie
        "mp3", "wav", "flac", "ogg", "m4a", "aac" -> Icons.Outlined.MusicNote
        "pdf" -> Icons.Outlined.PictureAsPdf
        "doc", "docx", "odt", "pages" -> Icons.Outlined.Description
        "xls", "xlsx", "csv", "ods", "numbers" -> Icons.Outlined.TableChart
        "ppt", "pptx", "odp", "key" -> Icons.Outlined.Slideshow
        "zip", "tar", "gz", "7z", "rar", "bz2", "xz" -> Icons.Outlined.FolderZip
        "kt", "rs", "py", "js", "ts", "c", "cpp", "java", "sh", "toml", "json" -> Icons.Outlined.Code
        "txt", "md", "log" -> Icons.AutoMirrored.Outlined.TextSnippet
        "apk" -> Icons.Outlined.Android
        else -> Icons.AutoMirrored.Outlined.InsertDriveFile
    }
}

private fun mimeFor(name: String): String {
    val ext = name.substringAfterLast('.', "").lowercase()
    return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: ""
}

/**
 * Open a received inbox file in whatever app handles its type.
 *
 * The inbox (Android/data) is invisible to file managers on modern Android,
 * so "open the file manager at that path" is not portable. The portable
 * path is a FileProvider content URI plus ACTION_VIEW: every device
 * resolves it to an installed viewer for the type (image, PDF, audio, a
 * text editor...), falling back to a chooser and then to a plain message
 * when nothing installed can open it.
 */
private fun openInboxFile(context: Context, file: File) {
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
    val intent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, mimeFor(file.name).ifEmpty { "*/*" })
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    try {
        context.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        // No default handler for the type: let the user pick one.
        try {
            context.startActivity(Intent.createChooser(intent, file.name))
        } catch (_: ActivityNotFoundException) {
            toast(context, "No app on this phone opens this file type")
        }
    }
}

/** Copies the picked content into the cache dir; sendFile needs a real
 * path. Each copy gets a folder of its own (two picks with one name must
 * not overwrite a copy a send still reads), and only the last segment of
 * the name the provider gives counts: a hostile provider's
 * "../shared_prefs/..." must not land outside the cache. Copies stay a
 * day (Try again sends the same copy), then go. */
private fun copyToCache(context: Context, uri: Uri): File? = runCatching {
    val shown = context.contentResolver.query(uri, null, null, null, null)?.use { c ->
        if (!c.moveToFirst()) return@use null
        val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
        if (i < 0) null else c.getString(i)
    }
    val name = File(shown.orEmpty()).name.takeIf { it.isNotBlank() && it != "." && it != ".." } ?: "picked.bin"
    val picked = File(context.cacheDir, "picked")
    val dayAgo = System.currentTimeMillis() - 24 * 60 * 60 * 1000L
    picked.listFiles()?.filter { it.lastModified() < dayAgo }?.forEach { it.deleteRecursively() }
    val dir = File(picked, java.util.UUID.randomUUID().toString()).apply { mkdirs() }
    val out = File(dir, name)
    context.contentResolver.openInputStream(uri)?.use { input ->
        out.outputStream().use(input::copyTo)
    } ?: return null
    out
}.getOrNull()

private fun copy(context: Context, text: String, confirmation: String) {
    copyToClipboard(context, text)
    toast(context, confirmation)
}

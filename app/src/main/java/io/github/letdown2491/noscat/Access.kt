package io.github.letdown2491.noscat

import androidx.compose.foundation.clickable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.PersonAdd
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.noscat.AccessGroup
import uniffi.noscat.AccessRule

// Access (0.10.0): who may do what to this phone. A phone serves no
// services and hosts no terminal, so there is sending things (files, chat,
// clipboard) and, while it shares its screen (0.12.0, `Share.kt`), seeing
// and controlling it; above them, Block refuses everything
// from a device without removing it from the mesh. Two tabs: Devices
// (a list, then one device) and Defaults (for devices without rules of
// their own). Opened from Settings, or straight to a device from its
// menu on Devices. Activity joins in 0.11.0, with screen requests.

/** What the Access page shows, read off the main thread. */
data class AccessSnapshot(
    /** Whether devices without their own rules may send things. */
    val defaultSend: Boolean,
    /** Each device's effective send rule. */
    val send: Map<String, Boolean>,
    val custom: Set<String>,
    val blocked: Set<String>,
    /** Seeing the screen and controlling it: the defaults (null) and each
     * device's effective rules. */
    val screen: Map<String?, Pair<AccessRule, AccessRule>>,
) {
    fun summary(): String {
        val parts = mutableListOf(
            when (custom.size) {
                0 -> "Every device follows the defaults"
                1 -> "1 device with its own rules"
                else -> "${custom.size} devices with their own rules"
            },
        )
        if (blocked.isNotEmpty()) parts += "${blocked.size} blocked"
        return parts.joinToString(", ")
    }
}

/** The rules, reloaded whenever they change (`accessVersion`), the roster
 * does, or the client restarts. Null while loading or with no client. */
@Composable
fun rememberAccess(): AccessSnapshot? {
    val keys = others().map { it.npub }
    val snapshot by produceState<AccessSnapshot?>(null, ClientHolder.accessVersion, keys, ClientHolder.client) {
        value = withContext(Dispatchers.IO) {
            val defaults = ClientHolder.accessDefaults() ?: return@withContext null
            AccessSnapshot(
                defaultSend = defaults.send == AccessRule.ALLOW,
                send = keys.associateWith { (ClientHolder.accessOf(it) ?: defaults).send == AccessRule.ALLOW },
                custom = ClientHolder.accessCustom(),
                blocked = ClientHolder.blocked(),
                screen = (keys + null).associateWith { k ->
                    val r = k?.let { ClientHolder.accessOf(it) } ?: defaults
                    r.screen to r.screenControl
                },
            )
        }
    }
    return snapshot
}

/** The Access page's body. [device] is the device open on the Devices tab
 * (null: the list); [onDevice] opens or closes one. */
@Composable
fun AccessScreen(device: String?, onDevice: (String?) -> Unit) {
    var tab by remember { mutableIntStateOf(0) }
    val access = rememberAccess()
    Column(Modifier.fillMaxSize()) {
        if (device == null) {
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                listOf("Devices", "Defaults").forEachIndexed { i, label ->
                    SegmentedButton(
                        selected = tab == i,
                        onClick = { tab = i },
                        shape = SegmentedButtonDefaults.itemShape(i, 2),
                    ) { Text(label) }
                }
            }
        }
        // A device page for a device that left the mesh closes.
        val gone = device != null && ClientHolder.roster?.none { it.npub == device } == true
        if (gone) LaunchedEffect(device) { onDevice(null) }
        when {
            // Without a running client there is nothing to load: say so
            // rather than spin.
            ClientHolder.client == null -> Text(
                "Connect to see and change what each device may do.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(24.dp),
            )
            access == null || gone -> Row(Modifier.fillMaxWidth().padding(32.dp), horizontalArrangement = Arrangement.Center) {
                CircularProgressIndicator()
            }
            device != null -> AccessDevice(device, access)
            tab == 0 -> AccessDevices(access, onDevice)
            else -> AccessDefaults(access)
        }
    }
}

/** Run an access change off the main thread; when it does not take, say
 * so rather than look ignored. */
internal suspend fun changeOrSay(context: android.content.Context, failure: String, change: suspend () -> Boolean) {
    if (!withContext(Dispatchers.IO) { change() }) toast(context, failure)
}

/** Block or unblock a device: from its row's menu and from its Access
 * page, the same way. */
internal suspend fun setBlockedOrSay(context: android.content.Context, npub: String, blocked: Boolean) =
    changeOrSay(context, if (blocked) "Couldn't block it" else "Couldn't unblock it") { ClientHolder.setBlocked(npub, blocked) }

private fun others(): List<uniffi.noscat.MeshMember> =
    ClientHolder.roster.orEmpty().filter { !it.thisDevice }.displayOrder()

@Composable
private fun AccessDevices(access: AccessSnapshot, onDevice: (String?) -> Unit) {
    val members = others()
    if (members.isEmpty()) {
        EmptyState(
            Icons.Outlined.PersonAdd,
            "No other devices yet",
            "Invite a device to decide what it may do here.",
        )
        return
    }
    val now = rememberNow()
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 16.dp)) {
        items(members, key = { it.npub }) { m ->
            val name = memberLabel(m)
            val (line, danger) = when {
                m.npub in access.blocked -> "Blocked" to true
                m.npub in access.custom ->
                    (if (access.send[m.npub] == true) "May send things" else "May not send things") to false
                else -> "Follows the defaults" to false
            }
            ListItem(
                modifier = Modifier.clickable { onDevice(m.npub) },
                leadingContent = { Avatar(m.npub, name, presence = m.presence(now)) },
                headlineContent = { Text(name, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                supportingContent = {
                    Text(
                        line,
                        color = if (danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                },
            )
        }
    }
}

@Composable
private fun AccessDevice(npub: String, access: AccessSnapshot) {
    val scope = rememberCoroutineScope()
    val member = ClientHolder.roster.orEmpty().firstOrNull { it.npub == npub }
    val name = member?.let { memberLabel(it) } ?: "Removed device"
    val now = rememberNow()
    val blocked = npub in access.blocked
    val custom = npub in access.custom
    val send = access.send[npub] ?: access.defaultSend
    var confirmBlock by remember { mutableStateOf(false) }
    val context = LocalContext.current
    // Every change says when it did not take, rather than looking ignored.
    val run: (suspend () -> Boolean) -> Unit = { f -> scope.launch { changeOrSay(context, "Couldn't change it", f) } }

    Column(
        Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Avatar(npub, name, presence = member?.presence(now))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    if (custom) "Own rules" else "Follows the defaults",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (custom) {
                TextButton(onClick = { run { ClientHolder.resetAccess(npub) } }) { Text("Use the defaults") }
            }
        }

        SettingsCard("Block") {
            SettingRow(
                "Block $name",
                "Refuse everything from this device without removing it from the mesh. Its rules are kept for when you unblock it.",
            ) {
                Switch(
                    checked = blocked,
                    onCheckedChange = { on -> if (on) confirmBlock = true else scope.launch { setBlockedOrSay(context, npub, false) } },
                )
            }
        }

        Column(Modifier.alpha(if (blocked) 0.5f else 1f)) {
            SettingsCard("What $name may do") {
                SettingRow("Send things", "Files, chat and clipboard") {
                    AllowBlock(send, enabled = !blocked) { allow ->
                        run { ClientHolder.setAccess(npub, AccessGroup.SEND, if (allow) AccessRule.ALLOW else AccessRule.DENY) }
                    }
                }
                ScreenRules(access.screen[npub] ?: access.screen[null], enabled = !blocked, mayAllow = true) { group, rule ->
                    run { ClientHolder.setAccess(npub, group, rule) }
                }
            }
        }
        Text(
            "This phone offers no services and no terminal. The rules stay on this phone.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

    if (confirmBlock) {
        BlockDialog(name, onDismiss = { confirmBlock = false }) {
            confirmBlock = false
            scope.launch { setBlockedOrSay(context, npub, true) }
        }
    }
}

@Composable
private fun AccessDefaults(access: AccessSnapshot) {
    val scope = rememberCoroutineScope()
    val members = others()
    val follow = members.filter { it.npub !in access.custom && it.npub !in access.blocked }.map { memberLabel(it) }
    val own = members.filter { it.npub in access.custom && it.npub !in access.blocked }.map { memberLabel(it) }
    val blockedNames = members.filter { it.npub in access.blocked }.map { memberLabel(it) }
    val context = LocalContext.current
    var pending by remember { mutableStateOf<Boolean?>(null) }
    val apply: (Boolean) -> Unit = { allow ->
        scope.launch {
            changeOrSay(context, "Couldn't change it") {
                ClientHolder.setAccess(null, AccessGroup.SEND, if (allow) AccessRule.ALLOW else AccessRule.DENY)
            }
        }
    }
    var intro = if (follow.isEmpty()) "No device follows the defaults right now." else "Applies now to ${follow.joinToString(", ")}."
    if (own.isNotEmpty()) {
        intro += " ${own.joinToString(", ")} ${if (own.size == 1) "has" else "have"} rules of its own and ${if (own.size == 1) "is" else "are"} not affected."
    }
    if (blockedNames.isNotEmpty()) {
        intro += " ${blockedNames.joinToString(", ")} ${if (blockedNames.size == 1) "is" else "are"} blocked."
    }
    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("For devices without rules of their own", style = MaterialTheme.typography.titleSmall)
        Text(intro, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        SettingsCard("Defaults") {
            SettingRow("Send things", "Files, chat and clipboard") {
                AllowBlock(access.defaultSend, enabled = true) { allow ->
                    // A change that affects a device names it first.
                    if (follow.isEmpty()) apply(allow) else pending = allow
                }
            }
            ScreenRules(access.screen[null], enabled = true, mayAllow = false) { group, rule ->
                scope.launch { changeOrSay(context, "Couldn't change it") { ClientHolder.setAccess(null, group, rule) } }
            }
        }
    }

    pending?.let { allow ->
        AlertDialog(
            onDismissRequest = { pending = null },
            title = { Text(if (allow) "Allow sending by default?" else "Block sending by default?") },
            text = {
                Text(
                    (if (allow) "This lets in: " else "This changes: ") + follow.joinToString(", ") +
                        ". Devices with rules of their own keep them.",
                )
            },
            confirmButton = {
                Button(
                    onClick = { pending = null; apply(allow) },
                    colors = if (allow) ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error) else ButtonDefaults.buttonColors(),
                ) { Text(if (allow) "Allow" else "Change") }
            },
            dismissButton = { TextButton(onClick = { pending = null }) { Text("Cancel") } },
        )
    }
}

/** Seeing this phone's screen and controlling it, while it is shared. Being
 * let in without a question is for chosen devices ([mayAllow]), as on the
 * desktop. */
@Composable
private fun ScreenRules(
    rules: Pair<AccessRule, AccessRule>?,
    enabled: Boolean,
    mayAllow: Boolean,
    onChange: (AccessGroup, AccessRule) -> Unit,
) {
    if (rules == null || !AppPrefs.shareScreen(LocalContext.current)) return
    for ((group, rule, title, text) in listOf(
        Quad(AccessGroup.SCREEN, rules.first, "See this screen", "Android asks every time, with Allow too"),
        Quad(AccessGroup.SCREEN_CONTROL, rules.second, "Control this phone", "While it sees the screen"),
    )) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Column {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            val choices = listOfNotNull(
                (AccessRule.ALLOW to "Allow").takeIf { mayAllow || rule == AccessRule.ALLOW },
                AccessRule.ASK to "Ask",
                AccessRule.DENY to "Block",
            )
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                choices.forEachIndexed { i, (value, label) ->
                    SegmentedButton(
                        selected = rule == value,
                        enabled = enabled,
                        onClick = { if (rule != value) onChange(group, value) },
                        shape = SegmentedButtonDefaults.itemShape(i, choices.size),
                    ) { Text(label) }
                }
            }
        }
    }
}

private data class Quad(val group: AccessGroup, val rule: AccessRule, val title: String, val text: String)

/** Settings' Screen card: sharing this phone's screen, and what control of
 * it needs. */
@Composable
fun ScreenCard() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var on by remember { mutableStateOf(AppPrefs.shareScreen(context)) }
    // Read again on each return: it is changed in Android's settings.
    val hands = remember(ClientHolder.resumes) { Hands.isOn(context) }
    SettingsCard("Screen") {
        SettingRow(
            "Share this phone's screen",
            "Your devices can ask to see it. You are asked every time, and nothing is shared until you say yes.",
        ) {
            Switch(checked = on, onCheckedChange = { v ->
                on = v
                AppPrefs.setShareScreen(context, v)
                scope.launch(Dispatchers.IO) { ClientHolder.client?.let { Share.offer(context, it) } }
            })
        }
        if (on) {
            SettingRow(
                "Control from your devices",
                when {
                    android.os.Build.VERSION.SDK_INT < 33 && hands -> "On, without typing: that needs Android 13."
                    hands -> "On. Each device still needs your yes, or a rule in Access."
                    else -> "To tap and type here, turn on Noscat under Accessibility in Android's settings. " +
                        "If Android calls it restricted, open Noscat's App info first, then Allow restricted settings in its menu."
                },
            ) {
                OutlinedButton(onClick = {
                    runCatching {
                        context.startActivity(android.content.Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    }.onFailure { toast(context, "Couldn't open Android's settings") }
                }) { Text(if (hands) "Change" else "Open") }
            }
        }
    }
}

/** Allow or Block as two segments. */
@Composable
private fun AllowBlock(allow: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    SingleChoiceSegmentedButtonRow {
        listOf(true to "Allow", false to "Block").forEachIndexed { i, (value, label) ->
            SegmentedButton(
                selected = allow == value,
                enabled = enabled,
                onClick = { if (allow != value) onChange(value) },
                shape = SegmentedButtonDefaults.itemShape(i, 2),
            ) { Text(label) }
        }
    }
}

/** What blocking does, before it happens (Access and the device menu). */
@Composable
fun BlockDialog(name: String, onDismiss: () -> Unit, onBlock: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Block $name?") },
        text = {
            Text(
                "It can no longer send this phone anything, and what it is sending now stops. " +
                    "It stays in the mesh, and its rules are kept for when you unblock it.",
            )
        },
        confirmButton = {
            Button(
                onClick = onBlock,
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
            ) { Text("Block") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** Settings' Access card: the summary and the way in. */
@Composable
fun AccessSummaryCard(onOpen: () -> Unit) {
    val access = rememberAccess()
    SettingsCard("Access") {
        SettingRow(
            "Who may send things here",
            access?.summary() ?: if (ClientHolder.client == null) "Connect to see and change it." else "Loading...",
        ) {
            OutlinedButton(onClick = onOpen, enabled = ClientHolder.client != null) { Text("Open") }
        }
    }
}

package io.github.letdown2491.noscat

// The Services tab (0.8.0) and shared names (0.10.0), moved out of
// MainActivity.kt as Access.kt was: the members' services, forwards to
// them, and names served by backup hosts.

import android.content.ActivityNotFoundException
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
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
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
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
import androidx.core.net.toUri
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

/** The port on this phone a forward to [remote] starts with: the same
 * number, moved above 1024 when it is a privileged one an app cannot
 * listen on (22 becomes 8022, 80 becomes 8080). */
internal fun localPortFor(remote: UShort): String =
    (if (remote < 1024u) remote.toInt() + 8000 else remote.toInt()).toString()

/** Forward a port on this phone to a member's service: the port starts
 * as the service's own ([localPortFor]). */
@Composable
internal fun ForwardDialog(m: MeshService, onDismiss: () -> Unit) {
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
internal fun ServicesScreen() {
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
internal fun hostWords(h: uniffi.noscat.SharedHost): String = "${h.service} on ${ClientHolder.nameOf(h.npub)}"

/** A shared name: where it opens and which device serves it now, with
 * Open, Copy address, Change and Forget. */
@Composable
internal fun SharedRowItem(r: ClientHolder.SharedRow, onEdit: () -> Unit) {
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
                            context.startActivity(Intent(Intent.ACTION_VIEW, url.toUri()))
                        } catch (_: ActivityNotFoundException) {
                            toast(context, "No browser to open it in")
                        }
                    }) { Icon(Icons.AutoMirrored.Outlined.OpenInNew, contentDescription = "Open ${r.service.name} in the browser") }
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
internal fun SharedDialog(existing: uniffi.noscat.SharedService?, candidates: List<MeshService>, onDismiss: () -> Unit) {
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
internal fun shownUrl(url: String): String? =
    url.removePrefix("http://").takeIf { !it.contains("npub1") }

/** One member's service: Open and Copy address for a web one (the
 * client's proxy serves it at a `*.localhost` address the browser sends
 * to this phone), Forward for a TCP one. */
@Composable
internal fun ServiceRow(m: MeshService, onForward: () -> Unit) {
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
                                context.startActivity(Intent(Intent.ACTION_VIEW, url.toUri()))
                            } catch (_: ActivityNotFoundException) {
                                toast(context, "No browser to open it in")
                            }
                        },
                    ) { Icon(Icons.AutoMirrored.Outlined.OpenInNew, contentDescription = "Open ${m.service.name} in the browser") }
                } else if (!web) {
                    IconButton(enabled = ClientHolder.nodeUp, onClick = onForward) {
                        Icon(Icons.Outlined.SwapHoriz, contentDescription = "Forward a port here to ${m.service.name}")
                    }
                }
            }
        },
    )
}

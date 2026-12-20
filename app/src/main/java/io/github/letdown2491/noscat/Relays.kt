package io.github.letdown2491.noscat

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.noscat.RelayStatus

/** "a", "a and b", "a, b and c". */
private fun listed(names: List<String>): String =
    if (names.size < 2) names.joinToString() else names.dropLast(1).joinToString() + " and " + names.last()

/**
 * Settings' Relays row while the mesh has not switched to built-in relays:
 * its value and what it waits for, in the desktop's words (`relay_text`
 * there). [members] counts this phone too; [name] turns an npub into a name.
 */
fun relayText(s: RelayStatus, members: Int, name: (String) -> String): Pair<String, String> {
    val value = when (s.outside.size) {
        0 -> "None"
        1 -> "1 relay"
        else -> "${s.outside.size} relays"
    }
    return value to when {
        s.waitingFor.isNotEmpty() ->
            "Devices take over as relays once all of them run Noscat 0.11 or newer. " +
                "Waiting for ${listed(s.waitingFor.map(name))}."
        members < 2 -> "Devices take over as relays once this mesh has more than one."
        !s.reached -> "Devices take over as relays once one that the internet can reach is confirmed."
        else -> "The devices are taking over as relays."
    }
}

/** The Fallback relay row, title and text: only after the switch, and only
 * while the mesh still lists relays from before. A mesh without has nothing
 * to say about relays. */
fun fallbackText(s: RelayStatus): Pair<String, String>? {
    if (!s.builtIn || s.outside.isEmpty()) return null
    val one = s.outside.size == 1
    val text = when {
        s.lastResort && one -> "None of your devices answers right now, so this phone is asking it."
        s.lastResort -> "None of your devices answers right now, so this phone is asking them."
        one -> "Your devices don't need it anymore. It's asked only if none of them answers."
        else -> "Your devices don't need these anymore. They're asked only if none of your devices answers."
    }
    return Pair(if (one) "Fallback relay" else "Fallback relays", text)
}

/** The STUN servers row. After the switch the devices ask each other, so it
 * shows only while servers are set, to take them out. */
fun stunText(s: RelayStatus, set: Boolean): String? = when {
    !s.builtIn ->
        "How the mesh's devices learn their public address, as ip:port, separated by commas. " +
            "Shared with every member. Empty: public servers, or none in a private mesh."
    set ->
        "No longer needed: your devices tell each other their public address. " +
            "Clear the field and save to stop using these."
    else -> null
}

/** The relay rows of Settings > Network; [divided] when something follows.
 * [scope] outlives these rows, which go once the fallback relays do.
 * [onChanged]: read the status again. */
@Composable
fun RelayRows(s: RelayStatus, divided: Boolean, scope: CoroutineScope, onChanged: () -> Unit) {
    val context = LocalContext.current
    var asking by remember { mutableStateOf(false) }
    if (!s.builtIn) {
        val (value, what) = relayText(s, (ClientHolder.roster?.size ?: 0) + 1, ClientHolder::nameOf)
        SettingRow("Relays", what) {
            Text(value, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (divided) CardDivider()
    }
    fallbackText(s)?.let { (title, what) ->
        SettingRow(title, what) {
            OutlinedButton(onClick = { asking = true }) { Text("Remove") }
        }
        if (divided) CardDivider()
    }
    if (asking) {
        AlertDialog(
            onDismissRequest = { asking = false },
            title = { Text("Remove the fallback relay?") },
            text = {
                Text(
                    "Your devices don't need it. It only helps a device that lost touch with all the " +
                        "others find them again. This applies to every device in the mesh.",
                )
            },
            confirmButton = {
                Button(onClick = {
                    asking = false
                    scope.launch {
                        val failed = withContext(Dispatchers.IO) { ClientHolder.dropLastResort() }
                        toast(
                            context,
                            if (failed == null) "The fallback relay is removed." else "Couldn't remove it: ${ClientHolder.scrub(failed)}",
                        )
                        onChanged()
                    }
                }) { Text("Remove") }
            },
            dismissButton = { TextButton(onClick = { asking = false }) { Text("Cancel") } },
        )
    }
}

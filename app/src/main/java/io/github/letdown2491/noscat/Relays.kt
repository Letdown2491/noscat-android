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
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.noscat.RelayStatus

/** "a", "a and b", "a, b and c". */
private fun listed(names: List<String>): String =
    if (names.size < 2) names.joinToString() else names.dropLast(1).joinToString() + " and " + names.last()

/**
 * Settings' Relays row (0.11.0): its value and what it means, in the
 * desktop's words (`relay_text` there). [members] counts this phone too;
 * [name] turns an npub into a name.
 */
fun relayText(s: RelayStatus, members: Int, name: (String) -> String): Pair<String, String> {
    if (s.builtIn) {
        return "Built in" to if (s.lastResort) {
            "No other device answers. Asking the relays this mesh had before."
        } else {
            "Every device in this mesh is a relay, so it needs no other."
        }
    }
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

/** The relay rows of Settings > Network. Nothing while no client runs. */
@Composable
fun RelayRows() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var version by remember { mutableStateOf(0) }
    var asking by remember { mutableStateOf(false) }
    // Read again now and then: the mesh switches by itself.
    val status by produceState<RelayStatus?>(null, version, ClientHolder.client) {
        while (isActive) {
            value = withContext(Dispatchers.IO) { ClientHolder.relayStatus() }
            delay(15_000)
        }
    }
    val s = status ?: return
    val (value, what) = relayText(s, (ClientHolder.roster?.size ?: 0) + 1, ClientHolder::nameOf)
    SettingRow("Relays", what) {
        Text(value, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    CardDivider()
    if (s.builtIn && s.outside.isNotEmpty()) {
        SettingRow("Old relays", "Asked only when no other device answers.") {
            OutlinedButton(onClick = { asking = true }) { Text("Stop") }
        }
        CardDivider()
    }
    if (asking) {
        AlertDialog(
            onDismissRequest = { asking = false },
            title = { Text("Stop using the old relays?") },
            text = {
                Text(
                    "Your devices no longer need them. They only help a device that lost touch with all " +
                        "the others find them again. This applies to every device in the mesh.",
                )
            },
            confirmButton = {
                Button(onClick = {
                    asking = false
                    scope.launch {
                        val failed = withContext(Dispatchers.IO) { ClientHolder.dropLastResort() }
                        toast(
                            context,
                            if (failed == null) "The old relays are no longer used." else "Couldn't change it: ${ClientHolder.scrub(failed)}",
                        )
                        version++
                    }
                }) { Text("Stop using them") }
            },
            dismissButton = { TextButton(onClick = { asking = false }) { Text("Cancel") } },
        )
    }
}

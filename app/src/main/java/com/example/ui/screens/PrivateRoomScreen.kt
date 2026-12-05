package com.example.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.network.PrivateRoomPacket
import com.example.ui.PrivateRoomViewModel

@Composable
fun PrivateRoomScreen(viewModel: PrivateRoomViewModel, onOpenWorkspace: (() -> Unit)?) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    var target by rememberSaveable { mutableStateOf("@agents") }
    var draft by rememberSaveable { mutableStateOf("") }
    var showTargets by rememberSaveable { mutableStateOf(false) }
    var showSettings by rememberSaveable { mutableStateOf(state.address.isBlank()) }
    val history = rememberLazyListState()

    DisposableEffect(viewModel) {
        viewModel.start()
        onDispose { viewModel.stop() }
    }
    LaunchedEffect(state.messages.lastOrNull()?.id) {
        if (state.messages.isNotEmpty()) history.scrollToItem(state.messages.lastIndex)
    }

    val targetAvailable = when (target) {
        "@all" -> true
        "@agents" -> state.agents.any { it.online }
        else -> state.agents.any { it.name == target && it.online }
    }

    Scaffold(contentWindowInsets = WindowInsets.safeDrawing) { insets ->
        Column(Modifier.fillMaxSize().padding(insets).imePadding().padding(horizontal = 16.dp)) {
            Row(
                Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Hermes Mesh", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                    Text(
                        state.status,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (state.connected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("private_room_status")
                    )
                }
                TextButton(onClick = { showSettings = true }) { Text("Settings") }
            }
            HorizontalDivider()

            if (state.messages.isEmpty()) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Text(
                        if (state.connected) "Choose who should reply and send a message." else "Messages appear when the room connects.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.weight(1f).fillMaxWidth().testTag("private_room_history"),
                    state = history,
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(state.messages, key = { it.id.orEmpty() }) { message ->
                        PrivateRoomBubble(message, state.operator)
                    }
                }
            }

            HorizontalDivider()
            Column(Modifier.padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Box {
                    TextButton(onClick = { showTargets = true }) { Text("To  " + targetLabel(target)) }
                    DropdownMenu(expanded = showTargets, onDismissRequest = { showTargets = false }) {
                        DropdownMenuItem(
                            text = { Text("All online Hermes") },
                            onClick = { target = "@agents"; showTargets = false }
                        )
                        state.agents.forEach { agent ->
                            DropdownMenuItem(
                                text = { Text(agent.name + if (agent.online) " · Online" else " · Offline") },
                                onClick = { target = agent.name; showTargets = false }
                            )
                        }
                        DropdownMenuItem(
                            text = { Text("Room chat") },
                            onClick = { target = "@all"; showTargets = false }
                        )
                    }
                }
                if (state.connected && !targetAvailable) {
                    Text(
                        if (target == "@agents") "No Hermes agents are online." else "$target is offline.",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                state.notice?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = draft,
                        onValueChange = { if (it.length <= 8_000) draft = it },
                        label = { Text("Message") },
                        minLines = 1,
                        maxLines = 4,
                        modifier = Modifier.weight(1f).testTag("private_room_draft")
                    )
                    Button(
                        enabled = state.connected && targetAvailable && draft.isNotBlank(),
                        onClick = { if (viewModel.send(draft, target)) draft = "" },
                        modifier = Modifier.testTag("private_room_send")
                    ) { Text("Send") }
                }
            }
        }
    }

    if (showSettings) {
        var address by rememberSaveable { mutableStateOf(state.address) }
        var name by rememberSaveable { mutableStateOf(state.operator) }
        var invalidAddress by rememberSaveable { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { showSettings = false },
            title = { Text("Private room settings") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        address, { address = it; invalidAddress = false },
                        label = { Text("Room address") },
                        placeholder = { Text("http://hub.example.ts.net:8123") },
                        singleLine = true,
                        isError = invalidAddress,
                        supportingText = if (invalidAddress) {
                            { Text("Enter the full http:// or https:// room address.") }
                        } else null
                    )
                    OutlinedTextField(
                        name, { if (it.length <= 24) name = it },
                        label = { Text("Your name") }, singleLine = true
                    )
                    onOpenWorkspace?.let { openWorkspace ->
                        TextButton(onClick = { showSettings = false; openWorkspace() }) {
                            Text("Open cloud workspace")
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (viewModel.configure(address, name)) showSettings = false else invalidAddress = true
                }) { Text("Connect") }
            },
            dismissButton = { TextButton(onClick = { showSettings = false }) { Text("Cancel") } }
        )
    }
}

@Composable
private fun PrivateRoomBubble(message: PrivateRoomPacket, operator: String) {
    val isOwn = message.replyTo == null && message.sender == operator
    Column(Modifier.fillMaxWidth(), horizontalAlignment = if (isOwn) Alignment.End else Alignment.Start) {
        Surface(
            shape = MaterialTheme.shapes.medium,
            color = if (isOwn) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceVariant
        ) {
            Column(Modifier.padding(horizontal = 12.dp, vertical = 9.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                val label = if (message.replyTo != null) message.sender + " · Reply"
                    else message.sender + " → " + targetLabel(message.target.orEmpty())
                Text(label, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                Text(message.body.orEmpty(), style = MaterialTheme.typography.bodyLarge)
                if (message.delivery.isNotEmpty()) {
                    Text(
                        message.delivery.entries.joinToString("\n") { (agent, status) -> "$agent · " + deliveryLabel(status) },
                        style = MaterialTheme.typography.labelSmall
                    )
                }
            }
        }
    }
}

private fun targetLabel(target: String): String = when (target) {
    "@agents" -> "All online Hermes"
    "@all", "@room", "" -> "Room chat"
    else -> target
}

private fun deliveryLabel(status: String): String = when (status) {
    "waiting" -> "Waiting for reply"
    "replied" -> "Replied"
    "offline" -> "Offline"
    "interrupted" -> "Disconnected before reply"
    "failed" -> "Could not reply"
    else -> status
}

package com.example.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SmartToy
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.VpnLock
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.local.AgentSlotEntity
import com.example.model.AgentRuntimeState
import com.example.ui.MeshUiState
import com.example.ui.components.AnimatedStatusDot
import com.example.ui.theme.JetBrainsMonoFamily
import com.example.ui.theme.LocalTokyoTokens

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AgentManagerScreen(
    state: MeshUiState,
    onAddHermes: (nickname: String, computerName: String) -> Boolean,
    onSaveSlot: (slotIndex: Int, nickname: String, computerName: String, modelName: String) -> Unit,
    onClearSlot: (slotIndex: Int) -> Unit,
    onMessageAgent: (nickname: String) -> Unit,
    onAutoFind: () -> Unit,
    onImportTailscalePeers: (rawText: String, apiKey: String?) -> Unit = { _, _ -> },
    onOpenTailscaleApp: () -> Unit = {},
    buildBridgeCommand: (nickname: String, modelName: String) -> String,
    buildOneLineInstaller: (windows: Boolean) -> String = { "" },
    onShowToast: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val tokens = LocalTokyoTokens.current
    val context = LocalContext.current

    val activeAgents = remember(state.agentSlots) {
        state.agentSlots.filter { it.isConfigured }
    }
    var showAddDialog by remember { mutableStateOf(false) }
    var showImportDialog by remember { mutableStateOf(false) }
    var editingSlot by remember { mutableStateOf<AgentSlotEntity?>(null) }

    Column(modifier = modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.agents_title),
                        style = MaterialTheme.typography.headlineSmall
                    )
                    Text(
                        text = buildString {
                            append("${activeAgents.size} of 7 nodes · ")
                            append(
                                if (state.tailscaleLink.isVpnActive) {
                                    "VPN ${state.tailscaleLink.tailscaleIpv4 ?: "online"}"
                                } else {
                                    "Tailscale VPN off"
                                }
                            )
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Button(
                    onClick = { showAddDialog = true },
                    enabled = activeAgents.size < 7,
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("add_hermes_button")
                ) {
                    Icon(
                        imageVector = Icons.Filled.Add,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Add")
                }
            }

            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Button(
                    onClick = onAutoFind,
                    enabled = !state.isScanning,
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("auto_find_button")
                ) {
                    if (state.isScanning) {
                        CircularProgressIndicator(
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(16.dp)
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Filled.Search,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(if (state.isScanning) "Auto-Scanning…" else "Auto-Connect Nodes")
                }

                if (!state.tailscaleLink.isVpnActive) {
                    OutlinedButton(
                        onClick = onOpenTailscaleApp,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("open_tailscale_nodes_button")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.VpnLock,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Turn On Tailscale")
                    }
                }

                OutlinedButton(
                    onClick = { showImportDialog = true },
                    enabled = !state.isScanning,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("import_tailscale_button")
                ) {
                    Icon(
                        imageVector = Icons.Filled.Key,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Tailscale API Key")
                }
            }
        }

        // 1-Line Tailscale Computer Bootstrapper
        val linuxCmd = buildOneLineInstaller(false)
        val winCmd = buildOneLineInstaller(true)
        if (linuxCmd.isNotBlank() || winCmd.isNotBlank()) {
            Surface(
                color = tokens.consoleSurface,
                shape = RoundedCornerShape(tokens.cornerRadiusDp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp)
                    .border(1.dp, tokens.borderBright, RoundedCornerShape(tokens.cornerRadiusDp))
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Terminal,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.secondary,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = "Installer Download for ThinkStation P920 & Laptops",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    Text(
                        text = "Downloads the installer only. Inspect it first, then run it manually (Linux: less hermes-mesh-install.sh; Windows: Get-Content .\\hermes-mesh-install.ps1).",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = {
                                val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                cb.setPrimaryClip(ClipData.newPlainText("Linux/macOS Hermes Installer", linuxCmd))
                                onShowToast("Copied Linux/macOS installer download command")
                            },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("copy_linux_installer_button")
                        ) {
                            Icon(Icons.Filled.ContentCopy, contentDescription = null, modifier = Modifier.size(14.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Linux / Mac", maxLines = 1)
                        }
                        OutlinedButton(
                            onClick = {
                                val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                cb.setPrimaryClip(ClipData.newPlainText("Windows Hermes Installer", winCmd))
                                onShowToast("Copied Windows installer download command")
                            },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("copy_windows_installer_button")
                        ) {
                            Icon(Icons.Filled.ContentCopy, contentDescription = null, modifier = Modifier.size(14.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Windows PS", maxLines = 1)
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(6.dp))

        if (activeAgents.isEmpty()) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(24.dp),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.widthIn(max = 360.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.SmartToy,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.7f),
                        modifier = Modifier.size(48.dp)
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = stringResource(R.string.agents_empty_title),
                        style = MaterialTheme.typography.titleMedium
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = stringResource(R.string.agents_empty_subtitle),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .testTag("agent_list"),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(tokens.itemSpacingDp)
            ) {
                items(activeAgents, key = { it.slotIndex }) { slot ->
                    val runtime = state.runtimeStates[slot.slotIndex] ?: AgentRuntimeState(slot.slotIndex)
                    val accent = tokens.agentPalette[slot.colorIndex % tokens.agentPalette.size]

                    AgentRowCard(
                        slot = slot,
                        runtime = runtime,
                        accentColor = accent,
                        onClick = {
                            if (slot.nickname.isNotBlank()) {
                                onMessageAgent(slot.nickname)
                            }
                        },
                        onEdit = { editingSlot = slot },
                        onCopyJoinCommand = {
                            val cmd = buildBridgeCommand(slot.nickname, slot.modelName)
                            val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cb.setPrimaryClip(ClipData.newPlainText("Hermes join command", cmd))
                            onShowToast("Copied join command")
                        },
                        onRemove = {
                            onClearSlot(slot.slotIndex)
                            onShowToast("Removed ${slot.nickname.ifBlank { "agent" }}")
                        }
                    )
                }
            }
        }
    }

    if (showAddDialog) {
        AgentEditDialog(
            title = "Add Hermes Node",
            initialName = "",
            initialComputer = "",
            onDismiss = { showAddDialog = false },
            onConfirm = { name, computer ->
                val resolvedNick = name.ifBlank { computer }
                val resolvedHost = computer.ifBlank { name }
                val added = onAddHermes(resolvedNick, resolvedHost)
                showAddDialog = false
                if (added) {
                    onShowToast("Added $resolvedNick")
                } else {
                    onShowToast("Maximum of 7 nodes reached")
                }
            }
        )
    }

    editingSlot?.let { slot ->
        AgentEditDialog(
            title = "Edit Hermes Node",
            initialName = slot.nickname,
            initialComputer = slot.tailscaleIp,
            onDismiss = { editingSlot = null },
            onConfirm = { name, computer ->
                onSaveSlot(slot.slotIndex, name, computer, slot.modelName)
                editingSlot = null
                onShowToast("Updated $name")
            }
        )
    }

    if (showImportDialog) {
        ImportTailscaleDialog(
            initialApiKey = state.settings.tailscaleApiKey,
            onDismiss = { showImportDialog = false },
            onConfirm = { rawText, apiKey ->
                onImportTailscalePeers(rawText, apiKey)
                showImportDialog = false
                onShowToast("Syncing Tailscale computers…")
            }
        )
    }
}

@Composable
private fun AgentRowCard(
    slot: AgentSlotEntity,
    runtime: AgentRuntimeState,
    accentColor: Color,
    onClick: () -> Unit,
    onEdit: () -> Unit,
    onCopyJoinCommand: () -> Unit,
    onRemove: () -> Unit
) {
    val tokens = LocalTokyoTokens.current
    var menuExpanded by remember { mutableStateOf(false) }

    val hwHint = remember(slot.nickname, slot.tailscaleIp) {
        val text = "${slot.nickname} ${slot.tailscaleIp}".lowercase()
        when {
            "p920" in text || "thinkstation" in text -> "ThinkStation P920"
            "laptop-1" in text || "laptop1" in text -> "Laptop 1"
            "laptop-2" in text || "laptop2" in text -> "Laptop 2"
            "laptop" in text -> "Laptop"
            else -> null
        }
    }

    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(tokens.cornerRadiusDp),
        modifier = Modifier
            .fillMaxWidth()
            .border(
                1.dp,
                if (runtime.isWorking) tokens.working.copy(alpha = 0.65f) else tokens.border,
                RoundedCornerShape(tokens.cornerRadiusDp)
            )
            .clip(RoundedCornerShape(tokens.cornerRadiusDp))
            .clickable(onClick = onClick)
            .testTag("agent_card_${slot.slotIndex}")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = tokens.cardPaddingDp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(accentColor.copy(alpha = 0.18f))
                    .border(1.dp, accentColor.copy(alpha = 0.5f), CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = (slot.nickname.ifBlank { "H" }).take(1).uppercase(),
                    style = MaterialTheme.typography.titleMedium,
                    color = accentColor,
                    fontWeight = FontWeight.Bold
                )
            }

            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = slot.nickname.ifBlank { slot.tailscaleIp },
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (hwHint != null) {
                        Text(
                            text = hwHint,
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = JetBrainsMonoFamily,
                            color = MaterialTheme.colorScheme.secondary
                        )
                    }
                }
                val pingSuffix = runtime.pingMs?.let { " · ${it}ms" }.orEmpty()
                val subtitle = when {
                    runtime.isWorking && !runtime.activePromptPreview.isNullOrBlank() ->
                        "Working on: ${runtime.activePromptPreview}"
                    !runtime.lastSeenHost.isNullOrBlank() -> "${runtime.lastSeenHost}$pingSuffix"
                    slot.tailscaleIp.isNotBlank() &&
                        !slot.tailscaleIp.equals(slot.nickname, ignoreCase = true) -> "${slot.tailscaleIp}$pingSuffix"
                    runtime.isOnline -> "Connected on Tailnet$pingSuffix"
                    else -> "Waiting to connect"
                }
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (runtime.isWorking) tokens.working
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            val (statusLabel, statusColor) = when {
                runtime.isWorking -> stringResource(R.string.status_busy) to tokens.working
                runtime.isOnline -> stringResource(R.string.status_online) to tokens.online
                else -> stringResource(R.string.status_offline) to MaterialTheme.colorScheme.onSurfaceVariant
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier
                    .testTag("agent_status_${slot.slotIndex}")
                    .clip(RoundedCornerShape(999.dp))
                    .background(statusColor.copy(alpha = 0.14f))
                    .padding(horizontal = 10.dp, vertical = 6.dp)
            ) {
                if (runtime.isWorking) {
                    CircularProgressIndicator(
                        strokeWidth = 2.dp,
                        color = tokens.working,
                        modifier = Modifier.size(12.dp)
                    )
                } else {
                    AnimatedStatusDot(color = statusColor, pulsing = false)
                }
                Text(
                    text = statusLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = statusColor,
                    fontWeight = FontWeight.SemiBold
                )
            }

            Box {
                IconButton(onClick = { menuExpanded = true }) {
                    Icon(
                        imageVector = Icons.Filled.MoreVert,
                        contentDescription = "Node options",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                DropdownMenu(
                    expanded = menuExpanded,
                    onDismissRequest = { menuExpanded = false }
                ) {
                    DropdownMenuItem(
                        text = { Text("Rename / Edit") },
                        onClick = {
                            menuExpanded = false
                            onEdit()
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("Copy join command") },
                        onClick = {
                            menuExpanded = false
                            onCopyJoinCommand()
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("Remove", color = tokens.offline) },
                        onClick = {
                            menuExpanded = false
                            onRemove()
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun AgentEditDialog(
    title: String,
    initialName: String,
    initialComputer: String,
    onDismiss: () -> Unit,
    onConfirm: (name: String, computer: String) -> Unit
) {
    var name by remember { mutableStateOf(initialName) }
    var computer by remember { mutableStateOf(initialComputer) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Node Nickname") },
                    placeholder = { Text("e.g. hermes-p920") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("dialog_agent_name")
                )
                OutlinedTextField(
                    value = computer,
                    onValueChange = { computer = it },
                    label = { Text("Tailscale IP or MagicDNS Host") },
                    placeholder = { Text("e.g. p920 or 100.x.y.z") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("dialog_agent_ip")
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(name.trim(), computer.trim()) },
                enabled = name.isNotBlank() || computer.isNotBlank(),
                modifier = Modifier.testTag("dialog_save_agent")
            ) {
                Text("Save")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}

@Composable
private fun ImportTailscaleDialog(
    initialApiKey: String,
    onDismiss: () -> Unit,
    onConfirm: (rawText: String, apiKey: String?) -> Unit
) {
    var apiKey by remember { mutableStateOf(initialApiKey) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Tailscale Cloud Auto-Sync") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "If any remote Tailscale computer is on a different subnet and uses a custom hostname, add a read-only Tailscale API key once and Jarvis will automatically discover and connect every device on your tailnet.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = apiKey,
                    onValueChange = { apiKey = it },
                    label = { Text("Tailscale API Key") },
                    placeholder = { Text("tskey-api-...") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("dialog_tailscale_api_input")
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onConfirm("", apiKey.trim())
                },
                enabled = apiKey.isNotBlank(),
                modifier = Modifier.testTag("dialog_import_tailscale_submit")
            ) {
                Text("Auto-Sync Tailnet")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}

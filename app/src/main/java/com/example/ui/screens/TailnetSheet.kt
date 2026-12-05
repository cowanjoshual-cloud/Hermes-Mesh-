package com.example.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Launch
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.ai.JarvisVoiceEngine
import com.example.model.ConnectionMode
import com.example.model.TailnetSettings
import com.example.ui.MeshUiState
import com.example.ui.theme.LocalTokyoTokens

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TailnetSheet(
    state: MeshUiState,
    userEmail: String?,
    onDismiss: () -> Unit,
    onOpenTailscaleApp: () -> Unit,
    onAutoFindRoom: () -> Unit,
    onSaveSettings: ((TailnetSettings) -> TailnetSettings) -> Unit,
    onRequestNotificationPermission: () -> Unit,
    onToggleVoice: () -> Unit,
    onSelectVoice: (String) -> Unit = {},
    onTestVoice: () -> Unit = {},
    onSaveTailscaleApiKey: (String) -> Unit = {},
    onSignOut: () -> Unit,
    buildOneLineInstaller: (windows: Boolean) -> String,
    onShowToast: (String) -> Unit,
    onOpenPrivateRoom: (() -> Unit)? = null
) {
    val tokens = LocalTokyoTokens.current
    val context = LocalContext.current

    var selectedMode by remember(state.settings.connectionMode) {
        mutableStateOf(state.settings.connectionMode)
    }
    var operatorName by remember(state.settings.operatorName) {
        mutableStateOf(state.settings.operatorName)
    }
    var hubToken by remember(state.settings.hubToken) { mutableStateOf(state.settings.hubToken) }
    var roomClientToken by remember(state.settings.roomClientToken) { mutableStateOf(state.settings.roomClientToken) }
    var hubHost by remember(state.settings.hubHost) {
        mutableStateOf(state.settings.hubHost)
    }
    var tailscaleApiKey by remember(state.settings.tailscaleApiKey) {
        mutableStateOf(state.settings.tailscaleApiKey)
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = "Mesh & Jarvis Settings",
                style = MaterialTheme.typography.headlineSmall
            )

            // Tailscale Link Summary
            Surface(
                color = tokens.consoleSurface,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, tokens.border, RoundedCornerShape(12.dp))
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (state.tailscaleLink.isVpnActive) "Tailscale Connected" else "Tailscale Not Connected",
                            style = MaterialTheme.typography.titleSmall,
                            color = if (state.tailscaleLink.isVpnActive) tokens.online else tokens.working
                        )
                        Text(
                            text = state.tailscaleLink.magicDnsDomain?.let {
                                "IP: ${state.tailscaleLink.tailscaleIpv4 ?: "active"} · $it"
                            } ?: if (state.tailscaleLink.isVpnActive) {
                                "Phone Tailnet IP: ${state.tailscaleLink.tailscaleIpv4 ?: "active"}"
                            } else {
                                "Open Tailscale app to join your network"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    OutlinedButton(
                        onClick = onOpenTailscaleApp,
                        modifier = Modifier.testTag("open_tailscale_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.Launch,
                            contentDescription = null,
                            modifier = Modifier.size(15.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Open")
                    }
                }
            }

            // Jarvis Auto-Discover button
            OutlinedButton(
                onClick = onAutoFindRoom,
                enabled = !state.isScanning,
                modifier = Modifier
                    .fillMaxWidth()
                    .minimumInteractiveComponentSize()
            ) {
                if (state.isScanning) {
                    CircularProgressIndicator(
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Jarvis scanning Tailnet & LAN…")
                } else {
                    Icon(
                        imageVector = Icons.Filled.Search,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Run Jarvis Tailnet Auto-Discovery")
                }
            }

            onOpenPrivateRoom?.let { openRoom ->
                OutlinedButton(onClick = openRoom, modifier = Modifier.fillMaxWidth()) {
                    Text("Open private room")
                }
            }

            // Host on Phone vs Join Computer
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                SimpleModeCard(
                    title = "Host on Phone",
                    subtitle = "12GB Phone Hub",
                    icon = Icons.Filled.Hub,
                    selected = selectedMode == ConnectionMode.PHONE_HUB,
                    onClick = { selectedMode = ConnectionMode.PHONE_HUB },
                    modifier = Modifier.weight(1f)
                )
                SimpleModeCard(
                    title = "Join Computer",
                    subtitle = "External Hub",
                    icon = Icons.Filled.Dns,
                    selected = selectedMode == ConnectionMode.CLIENT,
                    onClick = { selectedMode = ConnectionMode.CLIENT },
                    modifier = Modifier.weight(1f)
                )
            }

            val joiningRoom = selectedMode == ConnectionMode.CLIENT
            OutlinedTextField(
                value = if (joiningRoom) roomClientToken else hubToken,
                onValueChange = { if (joiningRoom) roomClientToken = it else hubToken = it },
                label = { Text(if (joiningRoom) "Room access token (optional)" else "Phone Hub access token") },
                supportingText = {
                    Text(if (joiningRoom) "Enter a token only if the room host requires one."
                        else "Use at least 32 characters.")
                },
                singleLine = true,
                visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth()
            )

            if (selectedMode == ConnectionMode.CLIENT) {
                OutlinedTextField(
                    value = hubHost,
                    onValueChange = { hubHost = it },
                    label = { Text("Room hosts on Tailscale") },
                    placeholder = { Text("Primary, then fallback hosts separated by commas") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("hub_host_input")
                )
            } else {
                Text(
                    text = "Installer commands download scripts only. Inspect each file before running it.",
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
                            cb.setPrimaryClip(ClipData.newPlainText("Linux installer", buildOneLineInstaller(false)))
                            onShowToast("Copied Linux/macOS installer download command")
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Filled.ContentCopy, contentDescription = null, modifier = Modifier.size(14.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Copy Linux/Mac")
                    }
                    OutlinedButton(
                        onClick = {
                            val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cb.setPrimaryClip(ClipData.newPlainText("Windows installer", buildOneLineInstaller(true)))
                            onShowToast("Copied Windows installer download command")
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Filled.ContentCopy, contentDescription = null, modifier = Modifier.size(14.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Copy Windows")
                    }
                }
            }

            OutlinedTextField(
                value = operatorName,
                onValueChange = { operatorName = it },
                label = { Text("What Jarvis Calls You") },
                placeholder = { Text("Josh") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            // Tailscale API Key for automatic tailnet device discovery
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = tailscaleApiKey,
                    onValueChange = { tailscaleApiKey = it },
                    label = { Text("Tailscale API Key (optional auto-sync)") },
                    placeholder = { Text("tskey-api-...") },
                    singleLine = true,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("tailscale_api_key_input")
                )
                OutlinedButton(
                    onClick = {
                        onSaveTailscaleApiKey(tailscaleApiKey)
                        onShowToast("Syncing Tailscale API devices…")
                    },
                    enabled = tailscaleApiKey.isNotBlank() && !state.isScanning,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("sync_tailscale_api_button")
                ) {
                    Text("Sync")
                }
            }

            // Jarvis Neural Voice Profile Picker + Test
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "Jarvis Neural Voice",
                        style = MaterialTheme.typography.titleSmall
                    )
                    OutlinedButton(
                        onClick = onTestVoice,
                        modifier = Modifier.testTag("test_jarvis_voice_button")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.RecordVoiceOver,
                            contentDescription = null,
                            modifier = Modifier.size(15.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Test Voice")
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    JarvisVoiceEngine.AVAILABLE_VOICES.forEach { (voiceId, label) ->
                        FilterChip(
                            selected = state.settings.jarvisVoiceName.equals(voiceId, ignoreCase = true),
                            onClick = { onSelectVoice(voiceId) },
                            label = { Text(label) },
                            modifier = Modifier.testTag("sheet_voice_${voiceId.lowercase()}")
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("Jarvis spoken voice reports", style = MaterialTheme.typography.bodyLarge)
                Switch(
                    checked = state.settings.voiceEnabled,
                    onCheckedChange = { onToggleVoice() }
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("Auto-boot Tailscale scan on launch", style = MaterialTheme.typography.bodyLarge)
                Switch(
                    checked = state.settings.jarvisAutoBoot,
                    onCheckedChange = { enabled ->
                        onSaveSettings { it.copy(jarvisAutoBoot = enabled) }
                    }
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("Notify when Hermes replies", style = MaterialTheme.typography.bodyLarge)
                Switch(
                    checked = state.settings.notificationsEnabled,
                    onCheckedChange = { enabled ->
                        if (enabled) onRequestNotificationPermission()
                        onSaveSettings { it.copy(notificationsEnabled = enabled) }
                    }
                )
            }

            Button(
                onClick = {
                    onSaveSettings { current ->
                        current.copy(
                            connectionMode = selectedMode,
                            operatorName = operatorName.ifBlank { "Josh" },
                            hubHost = hubHost.trim(),
                            hubToken = hubToken.trim(),
                            roomClientToken = roomClientToken.trim(),
                            tailscaleApiKey = tailscaleApiKey.trim()
                        )
                    }
                    onShowToast("Saved")
                    onDismiss()
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .minimumInteractiveComponentSize()
                    .testTag("apply_tailnet_button")
            ) {
                Text("Save Settings")
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = userEmail ?: "Google Account connected",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f)
                )
                TextButton(
                    onClick = onSignOut,
                    modifier = Modifier.testTag("sign_out_button")
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.Logout,
                        contentDescription = null,
                        tint = tokens.offline,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Sign Out", color = tokens.offline)
                }
            }

            Spacer(modifier = Modifier.height(14.dp))
        }
    }
}

@Composable
private fun SimpleModeCard(
    title: String,
    subtitle: String,
    icon: ImageVector,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val tokens = LocalTokyoTokens.current
    val bg = if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.14f) else tokens.consoleSurface
    val border = if (selected) MaterialTheme.colorScheme.primary else tokens.border

    Column(
        modifier = modifier
            .minimumInteractiveComponentSize()
            .clip(RoundedCornerShape(12.dp))
            .background(bg)
            .border(1.dp, border, RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp)
            )
            if (selected) {
                Icon(
                    imageVector = Icons.Filled.CheckCircle,
                    contentDescription = "Selected",
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(16.dp)
                )
            }
        }
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold
        )
        Text(
            text = subtitle,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

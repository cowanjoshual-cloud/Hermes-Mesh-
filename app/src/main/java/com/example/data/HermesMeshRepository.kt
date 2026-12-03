package com.example.data

import android.util.Log
import com.example.data.local.AgentSlotEntity
import com.example.data.local.ChatMessageEntity
import com.example.data.local.HermesDatabase
import com.example.data.local.ProcessedPacketEntity
import com.example.data.prefs.TailnetPreferences
import com.example.model.AgentRuntimeState
import com.example.model.BootStepEvent
import com.example.model.BootStepStatus
import com.example.model.ConnectionMode
import com.example.model.DiscoveredAgent
import com.example.model.MessageType
import com.example.model.PingSource
import com.example.model.TailnetSettings
import com.example.model.TailscaleLinkState
import com.example.model.TransportStatus
import com.example.model.WirePacket
import com.example.network.MeshTransportClient
import com.example.network.PhoneHubServer
import com.example.network.TailnetPeerProbe
import com.example.network.TailscaleMonitor
import com.example.network.TailscaleStatusEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

private const val TAG = "HermesMeshRepository"

data class AgentReplyNotificationEvent(
    val sender: String,
    val body: String,
    val target: String,
    val threadId: String? = null
)

data class IncomingMeshPacketEvent(
    val packet: WirePacket,
    val fromLocalSend: Boolean
)

class HermesMeshRepository(
    private val database: HermesDatabase,
    private val preferences: TailnetPreferences,
    val tailscaleMonitor: TailscaleMonitor
) {
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, throwable ->
            Log.e(TAG, "Uncaught repository coroutine exception", throwable)
        }
    )
    private val slotDao = database.agentSlotDao()
    private val messageDao = database.chatMessageDao()
    private val processedPacketDao = database.processedPacketDao()

    val settings: StateFlow<TailnetSettings> = preferences.settings.stateIn(
        scope = scope,
        started = SharingStarted.Eagerly,
        initialValue = TailnetSettings()
    )

    val agentSlots: StateFlow<List<AgentSlotEntity>> = slotDao.observeAllSlots().stateIn(
        scope = scope,
        started = SharingStarted.Eagerly,
        initialValue = defaultEmptySlots()
    )

    val messages: StateFlow<List<ChatMessageEntity>> = messageDao.observeMessages().stateIn(
        scope = scope,
        started = SharingStarted.Eagerly,
        initialValue = emptyList()
    )

    val tailscaleLink: StateFlow<TailscaleLinkState> = tailscaleMonitor.linkState

    private val _transportStatus = MutableStateFlow(TransportStatus.DISCONNECTED)
    val transportStatus: StateFlow<TransportStatus> = _transportStatus.asStateFlow()

    private val _transportDetail = MutableStateFlow("Ready to link")
    val transportDetail: StateFlow<String> = _transportDetail.asStateFlow()

    private val _hubClientCount = MutableStateFlow(0)
    val hubClientCount: StateFlow<Int> = _hubClientCount.asStateFlow()

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

    private val _runtimeStates = MutableStateFlow(
        (1..HermesDatabase.MAX_AGENT_SLOTS).associateWith { AgentRuntimeState(slotIndex = it) }
    )
    val runtimeStates: StateFlow<Map<Int, AgentRuntimeState>> = _runtimeStates.asStateFlow()

    private val _discoveredAgents = MutableStateFlow<List<DiscoveredAgent>>(emptyList())
    val discoveredAgents: StateFlow<List<DiscoveredAgent>> = _discoveredAgents.asStateFlow()

    private val _replyNotifications = MutableSharedFlow<AgentReplyNotificationEvent>(extraBufferCapacity = 16)
    val replyNotifications: SharedFlow<AgentReplyNotificationEvent> = _replyNotifications.asSharedFlow()

    private val _incomingPackets = MutableSharedFlow<IncomingMeshPacketEvent>(extraBufferCapacity = 32)
    val incomingPackets: SharedFlow<IncomingMeshPacketEvent> = _incomingPackets.asSharedFlow()

    private data class DiscoveredHermesApi(
        val apiBaseUrl: String?,
        val modelId: String?,
        val openPorts: List<Int>,
        val roomHttpPort: Int = 8123,
        val roomWsPort: Int = 8124
    )

    private val discoveredApis = ConcurrentHashMap<String, DiscoveredHermesApi>()
    private val workingTimeoutJobs = mutableMapOf<Int, Job>()
    // Fast in-process duplicate suppression complements the durable Room event-ID journal.
    // This still does not authenticate the claimed sender or provide cryptographic replay protection.
    private val seenIncomingPacketIds = ConcurrentHashMap<String, Long>()
    private var periodicPingJob: Job? = null
    private var lastStartedMode: ConnectionMode? = null
    private var lastStartedHost: String? = null
    private var lastStartedHttpPort: Int? = null
    private var lastStartedWsPort: Int? = null

    private val transportClient = MeshTransportClient(
        scope = scope,
        onStatusChanged = { status, detail ->
            _transportStatus.value = status
            _transportDetail.value = detail
        },
        onHistoryLoaded = { packets ->
            scope.launch {
                val opName = settings.value.operatorName
                val entities = packets.mapIndexedNotNull { idx, packet ->
                    packetToEntity(packet, opName, fallbackId = "hist_${idx}_${packet.ts ?: 0}")
                }
                if (entities.isNotEmpty()) {
                    messageDao.insertMessages(entities)
                    messageDao.pruneOlderThan(250)
                }
            }
        },
        onPacketReceived = { packet ->
            handleIncomingPacket(packet, fromLocalSend = false)
        }
    )

    private val phoneHubServer = PhoneHubServer(
        scope = scope,
        historyProvider = {
            messageDao.getRecentMessagesDesc(200).reversed().map { entity ->
                WirePacket(
                    type = if (entity.messageType == MessageType.REPLY.name) "reply" else null,
                    sender = entity.sender,
                    target = entity.target,
                    body = entity.body,
                    id = entity.id,
                    ts = entity.timestampMs / 1000L
                )
            }
        },
        onStatusChanged = { status, detail ->
            _transportStatus.value = status
            _transportDetail.value = detail
        },
        onClientCountChanged = { count ->
            _hubClientCount.value = count
        },
        onPacketReceived = { packet ->
            handleIncomingPacket(packet, fromLocalSend = false)
        }
    )

    init {
        scope.launch {
            ensureSevenSlotsExist()
            val initial = preferences.settings.first()
            startTransport(initial)
            startPeriodicPingLoop()
        }
    }

    suspend fun runAutonomousBootDiscovery(
        operatorName: String,
        onStep: suspend (BootStepEvent) -> Unit,
        onSpeakProgress: suspend (String) -> Unit
    ) {
        if (_isScanning.value) return
        _isScanning.value = true
        try {
            onStep(
                BootStepEvent(
                    id = "tailscale",
                    title = "Checking Tailscale VPN",
                    detail = "Inspecting active VPN interfaces and MagicDNS…",
                    status = BootStepStatus.RUNNING
                )
            )
            onSpeakProgress("Good day, $operatorName. Checking Tailscale and scanning for your computers now.")
            tailscaleMonitor.refresh()
            val link = tailscaleMonitor.linkState.value
            val cfg = settings.value
            if (link.isVpnActive) {
                onStep(
                    BootStepEvent(
                        id = "tailscale",
                        title = "Tailscale Link Online",
                        detail = "Phone IP ${link.tailscaleIpv4 ?: "active"}${link.magicDnsDomain?.let { " · $it" }.orEmpty()}",
                        status = BootStepStatus.SUCCESS
                    )
                )
            } else {
                onStep(
                    BootStepEvent(
                        id = "tailscale",
                        title = if (link.isTailscaleInstalled) "Tailscale Installed (VPN Off)" else "Tailscale App Not Detected",
                        detail = "Scanning local LAN & saved nodes; enable Tailscale VPN to reach remote computers.",
                        status = BootStepStatus.WARNING
                    )
                )
                onSpeakProgress("Tailscale VPN appears off. Scanning your local network instead.")
            }

            onStep(
                BootStepEvent(
                    id = "peers",
                    title = "Scanning Tailnet, API, mDNS & LAN",
                    detail = buildString {
                        append("Probing Tailnet hosts, local subnet, and OpenAI/Hermes ports")
                        if (cfg.tailscaleApiKey.isNotBlank()) append(" + Tailscale API")
                    },
                    status = BootStepStatus.RUNNING
                )
            )

            val currentSlots = slotDao.getAllSlotsOnce()
            val knownHosts = currentSlots.mapNotNull { it.tailscaleIp.takeIf { ip -> ip.isNotBlank() } }
            val peers = tailscaleMonitor.discoverTailnetPeers(
                httpPort = cfg.httpPort,
                wsPort = cfg.wsPort,
                tailscaleApiKey = cfg.tailscaleApiKey,
                knownHosts = knownHosts,
                operatorName = operatorName
            )
            // Refresh Tailscale step detail if MagicDNS PTR recovered the *.ts.net domain
            val refreshedLink = tailscaleMonitor.linkState.value
            if (refreshedLink.isVpnActive && !refreshedLink.magicDnsDomain.isNullOrBlank()) {
                onStep(
                    BootStepEvent(
                        id = "tailscale",
                        title = "Tailscale Link Online",
                        detail = "Phone IP ${refreshedLink.tailscaleIpv4 ?: "active"} · ${refreshedLink.magicDnsDomain}",
                        status = BootStepStatus.SUCCESS
                    )
                )
            }
            val externalRoom = peers.firstOrNull { it.hasRoomServer }

            if (externalRoom != null) {
                preferences.updateSettings {
                    it.copy(
                        connectionMode = ConnectionMode.CLIENT,
                        hubHost = externalRoom.resolvedIp.ifBlank { externalRoom.host },
                        httpPort = externalRoom.roomHttpPort,
                        wsPort = externalRoom.roomWsPort
                    )
                }
                startTransport(preferences.settings.first(), forceRestart = true)
                onStep(
                    BootStepEvent(
                        id = "hub",
                        title = "Linked to Hermes Room on ${externalRoom.deviceLabel}",
                        detail = "${externalRoom.resolvedIp.ifBlank { externalRoom.host }}:${externalRoom.roomWsPort}",
                        status = BootStepStatus.SUCCESS
                    )
                )
                onSpeakProgress("Linked to the active Hermes room on ${externalRoom.deviceLabel}.")
            } else {
                preferences.updateSettings {
                    it.copy(connectionMode = ConnectionMode.PHONE_HUB)
                }
                startTransport(preferences.settings.first(), forceRestart = true)
                onStep(
                    BootStepEvent(
                        id = "hub",
                        title = "Hosting Mesh Hub on Phone",
                        detail = "WebSocket :${cfg.wsPort} & auto-installer HTTP :${cfg.httpPort} active",
                        status = BootStepStatus.SUCCESS
                    )
                )
            }

            if (peers.isNotEmpty()) {
                val addedCount = registerDiscoveredPeers(peers, autoAssignSlots = true)
                val summary = peers.joinToString(" · ") { peer ->
                    val apiTag = if (peer.hermesApiBaseUrl != null) " [API]" else ""
                    "${peer.deviceLabel}$apiTag (${peer.latencyMs ?: "?"}ms)"
                }
                onStep(
                    BootStepEvent(
                        id = "peers",
                        title = "Discovered ${peers.size} Active Node(s)",
                        detail = summary,
                        status = BootStepStatus.SUCCESS
                    )
                )
                if (addedCount > 0) {
                    onSpeakProgress(
                        "Found and added $addedCount computer${if (addedCount == 1) "" else "s"} to your mesh, $operatorName."
                    )
                } else {
                    onSpeakProgress(
                        "Verified ${peers.size} reachable computer${if (peers.size == 1) "" else "s"} on your network."
                    )
                }
            } else {
                onStep(
                    BootStepEvent(
                        id = "peers",
                        title = "No Remote Nodes Answered Auto-Scan Yet",
                        detail = if (cfg.tailscaleApiKey.isBlank()) {
                            "Phone Hub is live. Ensure Tailscale VPN is on, connect a Tailscale API key in Settings for cloud sync, or run the 1-line bridge on a PC."
                        } else {
                            "Phone Hub is live. Check that Hermes bridges or API ports are reachable on your PCs."
                        },
                        status = BootStepStatus.WARNING
                    )
                )
                onSpeakProgress(
                    "Phone Hub is live, $operatorName. No Hermes services answered the network sweep yet."
                )
            }
        } finally {
            _isScanning.value = false
        }
    }

    suspend fun importTailscalePeers(
        rawText: String,
        onSpeakProgress: suspend (String) -> Unit
    ): Int {
        val entries = tailscaleMonitor.parseTailscaleStatusOrIps(rawText)
        if (entries.isEmpty()) return 0
        _isScanning.value = true
        return try {
            tailscaleMonitor.refresh()
            val cfg = settings.value
            val probed = tailscaleMonitor.probeExplicitPeers(
                entries = entries,
                httpPort = cfg.httpPort,
                wsPort = cfg.wsPort
            )
            registerDiscoveredPeers(probed, autoAssignSlots = true)
            val onlineCount = probed.count { it.isReachable }
            val names = probed.take(3).joinToString(", ") { it.suggestedNickname }
            onSpeakProgress(
                if (onlineCount > 0) {
                    "Added ${probed.size} Tailscale nodes ($names); $onlineCount responding online."
                } else {
                    "Registered ${probed.size} Tailscale nodes ($names). Probing ports in the background."
                }
            )
            probed.size
        } finally {
            _isScanning.value = false
        }
    }

    private suspend fun registerDiscoveredPeers(
        peers: List<TailnetPeerProbe>,
        autoAssignSlots: Boolean
    ): Int {
        val now = System.currentTimeMillis()
        val workingSlots = slotDao.getAllSlotsOnce().toMutableList()
        var addedCount = 0

        for (peer in peers) {
            val apiRecord = DiscoveredHermesApi(
                apiBaseUrl = peer.hermesApiBaseUrl,
                modelId = peer.detectedModelId,
                openPorts = peer.openPorts,
                roomHttpPort = peer.roomHttpPort,
                roomWsPort = peer.roomWsPort
            )
            discoveredApis[peer.suggestedNickname.lowercase()] = apiRecord
            if (peer.resolvedIp.isNotBlank()) {
                discoveredApis[peer.resolvedIp.lowercase()] = apiRecord
            }
            if (peer.host.isNotBlank()) {
                discoveredApis[peer.host.lowercase()] = apiRecord
            }

            val existingIdx = workingSlots.indexOfFirst { slot ->
                slot.isConfigured && (
                    slot.tailscaleIp.equals(peer.resolvedIp, ignoreCase = true) ||
                        slot.tailscaleIp.equals(peer.host, ignoreCase = true) ||
                        slot.nickname.equals(peer.suggestedNickname, ignoreCase = true)
                    )
            }

            val targetSlot: AgentSlotEntity? = if (existingIdx >= 0) {
                val existing = workingSlots[existingIdx]
                val updatedModel = peer.detectedModelId?.takeIf { it.isNotBlank() } ?: existing.modelName
                val updatedIp = peer.resolvedIp.ifBlank { existing.tailscaleIp }
                val updated = existing.copy(
                    tailscaleIp = updatedIp,
                    modelName = updatedModel,
                    lastSeenAt = if (peer.isReachable) now else existing.lastSeenAt
                )
                workingSlots[existingIdx] = updated
                slotDao.upsertSlot(updated)
                discoveredApis[updated.nickname.lowercase()] = apiRecord
                updated
            } else if (autoAssignSlots) {
                val emptyIdx = workingSlots.indexOfFirst { !it.isConfigured }
                if (emptyIdx >= 0) {
                    val empty = workingSlots[emptyIdx]
                    val created = AgentSlotEntity(
                        slotIndex = empty.slotIndex,
                        nickname = peer.suggestedNickname.take(32),
                        tailscaleIp = peer.resolvedIp.ifBlank { peer.host },
                        modelName = peer.detectedModelId?.takeIf { it.isNotBlank() } ?: empty.modelName,
                        colorIndex = empty.colorIndex,
                        lastSeenAt = if (peer.isReachable) now else 0L
                    )
                    workingSlots[emptyIdx] = created
                    slotDao.upsertSlot(created)
                    discoveredApis[created.nickname.lowercase()] = apiRecord
                    addedCount++
                    created
                } else {
                    null
                }
            } else {
                null
            }

            if (targetSlot != null) {
                val hostBadge = buildPeerHostBadge(peer)
                val source = when {
                    !peer.isReachable -> PingSource.NONE
                    peer.openPorts.isNotEmpty() || peer.hermesApiBaseUrl != null -> PingSource.TCP_PROBE
                    else -> PingSource.ICMP_REACHABLE
                }
                _runtimeStates.update { map ->
                    val prev = map[targetSlot.slotIndex] ?: AgentRuntimeState(targetSlot.slotIndex)
                    map + (
                        targetSlot.slotIndex to prev.copy(
                            isOnline = peer.isReachable || prev.pingSource == PingSource.WS_PRESENCE,
                            pingMs = peer.latencyMs ?: prev.pingMs,
                            lastPingAt = if (peer.isReachable) now else prev.lastPingAt,
                            pingSource = if (peer.isReachable) source else prev.pingSource,
                            lastSeenHost = hostBadge
                        )
                    )
                }
            } else {
                _discoveredAgents.update { list ->
                    val filtered = list.filterNot { it.name.equals(peer.suggestedNickname, ignoreCase = true) }
                    (listOf(
                        DiscoveredAgent(
                            name = peer.suggestedNickname,
                            host = peer.resolvedIp.ifBlank { peer.host },
                            lastSeenAt = now,
                            deviceLabel = peer.deviceLabel,
                            hasHermesBridge = peer.hasRoomServer || peer.hermesApiBaseUrl != null
                        )
                    ) + filtered).take(12)
                }
            }
        }
        return addedCount
    }

    private fun buildPeerHostBadge(peer: TailnetPeerProbe): String {
        val ports = peer.openPorts.take(3).joinToString(",")
        return when {
            peer.hasRoomServer -> "${peer.deviceLabel} · Hermes Room :${peer.roomHttpPort}"
            peer.hermesApiBaseUrl != null -> "${peer.deviceLabel} · API (${peer.detectedModelId ?: "OpenAI"})"
            ports.isNotBlank() -> "${peer.deviceLabel} · Ports $ports"
            else -> peer.deviceLabel
        }
    }

    suspend fun autoDiscoverRoom(switchIfFound: Boolean = true): String? {
        if (_isScanning.value) return null
        _isScanning.value = true
        return try {
            tailscaleMonitor.refresh()
            val cfg = settings.value
            val knownHosts = slotDao.getAllSlotsOnce().mapNotNull { it.tailscaleIp.takeIf { ip -> ip.isNotBlank() } }
            val peers = tailscaleMonitor.discoverTailnetPeers(
                httpPort = cfg.httpPort,
                wsPort = cfg.wsPort,
                tailscaleApiKey = cfg.tailscaleApiKey,
                knownHosts = knownHosts,
                operatorName = cfg.operatorName
            )
            registerDiscoveredPeers(peers, autoAssignSlots = true)
            val externalRoom = peers.firstOrNull { it.hasRoomServer }
            val found = externalRoom?.resolvedIp?.ifBlank { externalRoom.host }
            if (found != null && switchIfFound) {
                preferences.updateSettings {
                    it.copy(
                        connectionMode = ConnectionMode.CLIENT,
                        hubHost = found,
                        httpPort = externalRoom.roomHttpPort,
                        wsPort = externalRoom.roomWsPort
                    )
                }
                startTransport(preferences.settings.first(), forceRestart = true)
            }
            found
        } finally {
            _isScanning.value = false
        }
    }

    private suspend fun ensureSevenSlotsExist() {
        val existing = slotDao.getAllSlotsOnce()
        val existingIndices = existing.map { it.slotIndex }.toSet()
        val missing = (1..HermesDatabase.MAX_AGENT_SLOTS)
            .filter { it !in existingIndices }
            .map { slot ->
                AgentSlotEntity(
                    slotIndex = slot,
                    nickname = "",
                    tailscaleIp = "",
                    modelName = "upstage/solar-mini4:free",
                    colorIndex = (slot - 1) % 7
                )
            }
        if (missing.isNotEmpty()) {
            slotDao.insertInitialSlots(missing)
        }
    }

    fun reconnectCurrentMode() {
        scope.launch {
            tailscaleMonitor.refresh()
            startTransport(settings.value, forceRestart = true)
        }
    }

    private fun startTransport(cfg: TailnetSettings, forceRestart: Boolean = false) {
        if (!forceRestart &&
            lastStartedMode == cfg.connectionMode &&
            lastStartedHost == cfg.hubHost &&
            lastStartedHttpPort == cfg.httpPort &&
            lastStartedWsPort == cfg.wsPort
        ) {
            return
        }
        lastStartedMode = cfg.connectionMode
        lastStartedHost = cfg.hubHost
        lastStartedHttpPort = cfg.httpPort
        lastStartedWsPort = cfg.wsPort

        transportClient.stop()
        phoneHubServer.stop()

        when (cfg.connectionMode) {
            ConnectionMode.CLIENT -> {
                transportClient.start(
                    hubHost = cfg.hubHost,
                    httpPort = cfg.httpPort,
                    wsPort = cfg.wsPort,
                    operatorName = cfg.operatorName
                )
            }

            ConnectionMode.PHONE_HUB -> {
                // Refresh before binding: the hub must bind to the actual Tailscale
                // address and must never fall back to a wildcard interface.
                tailscaleMonitor.refresh()
                phoneHubServer.start(
                    httpPort = cfg.httpPort,
                    wsPort = cfg.wsPort,
                    tailscaleIp = tailscaleMonitor.linkState.value.tailscaleIpv4
                )
            }
        }
    }

    fun updateSettings(transform: (TailnetSettings) -> TailnetSettings) {
        scope.launch {
            preferences.updateSettings(transform)
            val updated = preferences.settings.first()
            startTransport(updated)
        }
    }

    fun saveAgentSlot(
        slotIndex: Int,
        nickname: String,
        tailscaleIp: String,
        modelName: String
    ) {
        scope.launch {
            val cleanNick = nickname.trim().removePrefix("@").take(32)
            val cleanIp = tailscaleIp.trim()
            val cleanModel = modelName.trim().ifBlank { "upstage/solar-mini4:free" }
            val current = agentSlots.value.find { it.slotIndex == slotIndex }
            val entity = AgentSlotEntity(
                slotIndex = slotIndex,
                nickname = cleanNick,
                tailscaleIp = cleanIp,
                modelName = cleanModel,
                colorIndex = current?.colorIndex ?: ((slotIndex - 1) % 7),
                lastSeenAt = current?.lastSeenAt ?: 0L
            )
            slotDao.upsertSlot(entity)
            if (cleanNick.isNotEmpty()) {
                _discoveredAgents.update { list ->
                    list.filterNot { it.name.equals(cleanNick, ignoreCase = true) }
                }
            }
            if (cleanIp.isNotEmpty()) {
                pingSingleSlot(slotIndex, cleanIp)
                val cfg = settings.value
                val probed = tailscaleMonitor.probeExplicitPeers(
                    entries = listOf(TailscaleStatusEntry(ip = cleanIp, hostname = cleanNick)),
                    httpPort = cfg.httpPort,
                    wsPort = cfg.wsPort
                )
                if (probed.isNotEmpty()) {
                    registerDiscoveredPeers(probed, autoAssignSlots = false)
                }
            } else {
                _runtimeStates.update { map ->
                    map + (slotIndex to AgentRuntimeState(slotIndex = slotIndex))
                }
            }
        }
    }

    fun clearAgentSlot(slotIndex: Int) {
        scope.launch {
            val entity = AgentSlotEntity(
                slotIndex = slotIndex,
                nickname = "",
                tailscaleIp = "",
                modelName = "upstage/solar-mini4:free",
                colorIndex = (slotIndex - 1) % 7,
                lastSeenAt = 0L
            )
            slotDao.upsertSlot(entity)
            workingTimeoutJobs.remove(slotIndex)?.cancel()
            _runtimeStates.update { map ->
                map + (slotIndex to AgentRuntimeState(slotIndex = slotIndex))
            }
        }
    }

    fun pingAllAgents() {
        scope.launch {
            tailscaleMonitor.refresh()
            val slots = agentSlots.value.filter { it.tailscaleIp.isNotBlank() }
            slots.map { slot ->
                async { pingSingleSlot(slot.slotIndex, slot.tailscaleIp) }
            }.awaitAll()
        }
    }

    fun pingSingleSlot(slotIndex: Int, hostOverride: String? = null) {
        scope.launch {
            val slot = agentSlots.value.find { it.slotIndex == slotIndex }
            val host = hostOverride ?: slot?.tailscaleIp.orEmpty()
            if (host.isBlank()) return@launch

            val result = tailscaleMonitor.pingHost(host, settings.value.wsPort)
            val now = System.currentTimeMillis()
            _runtimeStates.update { map ->
                val prev = map[slotIndex] ?: AgentRuntimeState(slotIndex)
                val recentlySeenViaWs = prev.pingSource == PingSource.WS_PRESENCE &&
                    prev.lastPingAt != null &&
                    (now - prev.lastPingAt) < 45_000L
                map + (
                    slotIndex to prev.copy(
                        isOnline = result.isOnline || recentlySeenViaWs,
                        pingMs = result.latencyMs ?: prev.pingMs,
                        lastPingAt = if (result.isOnline) now else prev.lastPingAt,
                        pingSource = if (result.isOnline) result.source else prev.pingSource
                    )
                )
            }
            if (result.isOnline && slot != null && slot.nickname.isNotBlank()) {
                slotDao.updateLastSeenByNickname(slot.nickname, now)
            }
        }
    }

    private fun startPeriodicPingLoop() {
        periodicPingJob?.cancel()
        periodicPingJob = scope.launch {
            while (isActive) {
                val intervalSec = settings.value.pingIntervalSec.coerceIn(5, 120)
                delay(intervalSec * 1000L)
                tailscaleMonitor.refresh()
                val slots = agentSlots.value.filter { it.tailscaleIp.isNotBlank() }
                slots.forEach { slot ->
                    launch { pingSingleSlot(slot.slotIndex, slot.tailscaleIp) }
                }
            }
        }
    }

    fun sendChatMessage(
        rawBody: String,
        selectedTarget: String,
        threadId: String? = null,
        contextMode: String? = null,
        participants: List<String>? = null,
        senderOverride: String? = null,
        resetContext: Boolean = false
    ): Boolean {
        val trimmed = rawBody.trim()
        if (trimmed.isEmpty()) return false

        val cfg = settings.value
        val (resolvedTarget, cleanBody) = parseInlineMention(trimmed, selectedTarget)
        val nowSec = System.currentTimeMillis() / 1000L
        val msgId = "m_${UUID.randomUUID().toString().take(8)}"

        val packet = WirePacket(
            sender = senderOverride ?: cfg.operatorName,
            target = resolvedTarget,
            body = cleanBody,
            id = msgId,
            ts = nowSec,
            threadId = threadId,
            participants = participants,
            contextMode = contextMode,
            resetContext = if (resetContext) true else null
        )

        val sent = when (cfg.connectionMode) {
            ConnectionMode.CLIENT -> transportClient.sendPacket(packet)
            ConnectionMode.PHONE_HUB -> {
                phoneHubServer.broadcastPacket(packet)
                true
            }
        }

        if (sent) {
            handleIncomingPacket(packet, fromLocalSend = senderOverride == null)
            dispatchHttpHermesFallback(
                packet = packet,
                resolvedTarget = resolvedTarget,
                cleanBody = cleanBody,
                cfg = cfg
            )
        }
        return sent
    }

    private fun dispatchHttpHermesFallback(
        packet: WirePacket,
        resolvedTarget: String,
        cleanBody: String,
        cfg: TailnetSettings
    ) {
        val sender = packet.sender ?: cfg.operatorName
        val allConfigured = agentSlots.value.filter { it.isConfigured }
        val isBroadcast = resolvedTarget == "@all" || resolvedTarget == "@room"
        val targetedSlots = if (isBroadcast) {
            allConfigured
        } else {
            val wanted = resolvedTarget.split(",").map { it.trim().removePrefix("@") }.filter { it.isNotEmpty() }
            allConfigured.filter { slot -> wanted.any { it.equals(slot.nickname, ignoreCase = true) } }
        }

        for (slot in targetedSlots) {
            if (slot.nickname.equals(sender, ignoreCase = true)) continue
            if (cfg.connectionMode == ConnectionMode.PHONE_HUB && phoneHubServer.hasConnectedClient(slot.nickname)) {
                continue
            }

            val knownApiUrl = discoveredApis[slot.nickname.lowercase()]?.apiBaseUrl
                ?: discoveredApis[slot.tailscaleIp.lowercase()]?.apiBaseUrl
                ?: slot.tailscaleIp.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
                ?: continue

            scope.launch {
                markSlotWorking(slot.slotIndex, cleanBody)
                val systemPrompt = buildString {
                    append("You are ${slot.nickname} running inside Hermes Mesh")
                    if (!packet.threadId.isNullOrBlank()) append(" (thread=${packet.threadId})")
                    if (!packet.contextMode.isNullOrBlank()) append(" [mode=${packet.contextMode}]")
                    append(". Message is from $sender. Answer concisely and helpfully.")
                }
                val result = tailscaleMonitor.sendOpenAiCompatibleChat(
                    endpointUrl = knownApiUrl,
                    modelName = slot.modelName,
                    systemPrompt = systemPrompt,
                    userPrompt = cleanBody
                )
                clearSlotWorking(slot.slotIndex)

                result.onSuccess { replyText ->
                    val replyTarget = if (packet.contextMode == "AGENT_DM") sender else "@all"
                    handleIncomingPacket(
                        WirePacket(
                            type = "reply",
                            sender = slot.nickname,
                            target = replyTarget,
                            body = replyText,
                            id = "http_${UUID.randomUUID().toString().take(8)}",
                            ts = System.currentTimeMillis() / 1000L,
                            threadId = packet.threadId,
                            participants = packet.participants,
                            contextMode = packet.contextMode
                        ),
                        fromLocalSend = false
                    )
                }.onFailure { err ->
                    if (!isBroadcast) {
                        handleIncomingPacket(
                            WirePacket(
                                type = "system",
                                sender = slot.nickname,
                                target = sender,
                                body = "Could not reach HTTP API on ${slot.nickname} ($knownApiUrl): ${err.localizedMessage ?: "connection failed"}",
                                id = "httperr_${UUID.randomUUID().toString().take(6)}",
                                ts = System.currentTimeMillis() / 1000L,
                                threadId = packet.threadId
                            ),
                            fromLocalSend = false
                        )
                    }
                }
            }
        }
    }

    fun clearRoomMessages() {
        scope.launch {
            messageDao.clearAll()
        }
    }

    private fun parseInlineMention(body: String, fallbackTarget: String): Pair<String, String> {
        if (body.startsWith("@")) {
            val spaceIdx = body.indexOf(' ')
            if (spaceIdx > 1) {
                val mention = body.substring(1, spaceIdx).trim()
                val rest = body.substring(spaceIdx + 1).trim()
                if (mention.equals("room", ignoreCase = true) || mention.equals("all", ignoreCase = true)) {
                    return "@all" to rest
                }
                val matchingAgent = agentSlots.value.find {
                    it.nickname.equals(mention, ignoreCase = true)
                }
                if (matchingAgent != null && rest.isNotEmpty()) {
                    return matchingAgent.nickname to rest
                }
            }
        }
        val normalizedFallback = if (fallbackTarget == "@room") "@all" else fallbackTarget
        return normalizedFallback to body
    }

    private fun handleIncomingPacket(packet: WirePacket, fromLocalSend: Boolean) {
        val packetId = packet.id?.trim()?.takeIf { it.isNotEmpty() }
        if (packetId != null && packetId.length > 128) {
            Log.w(TAG, "Dropping packet with an oversized event ID")
            return
        }
        if (packetId == null) {
            handleIncomingPacketAccepted(packet, fromLocalSend)
            return
        }

        val now = System.currentTimeMillis()
        if (seenIncomingPacketIds.putIfAbsent(packetId, now) != null) return
        if (seenIncomingPacketIds.size > 4096) {
            val cutoff = now - 30 * 60 * 1000L
            seenIncomingPacketIds.entries.removeIf { it.value < cutoff }
            while (seenIncomingPacketIds.size > 4096) {
                val oldestCandidate = seenIncomingPacketIds.entries.minByOrNull { it.value } ?: break
                seenIncomingPacketIds.remove(oldestCandidate.key, oldestCandidate.value)
            }
        }

        scope.launch {
            val inserted = try {
                processedPacketDao.insertIfAbsent(
                    ProcessedPacketEntity(eventId = packetId, processedAtMs = now)
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (t: Throwable) {
                Log.e(TAG, "Could not persist packet ID; dropping packet to fail closed", t)
                return@launch
            }

            if (inserted == -1L) return@launch

            try {
                processedPacketDao.pruneBefore(now - 30L * 24 * 60 * 60 * 1000)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (t: Throwable) {
                Log.w(TAG, "Could not prune old packet IDs", t)
            }

            handleIncomingPacketAccepted(packet, fromLocalSend)
        }
    }

    private fun handleIncomingPacketAccepted(packet: WirePacket, fromLocalSend: Boolean) {
        val type = packet.type?.lowercase()

        when (type) {
            "presence" -> {
                val name = packet.name?.trim().orEmpty()
                val host = packet.host?.trim().orEmpty()
                if (name.isNotEmpty() && !name.equals(settings.value.operatorName, ignoreCase = true)) {
                    markSlotOnlineFromPresence(name, host, packet.deviceLabel)
                }
                return
            }

            "status" -> {
                val name = packet.name?.trim().orEmpty()
                val state = packet.state?.lowercase()
                if (name.isNotEmpty()) {
                    val slot = findSlotByNickname(name)
                    if (slot != null) {
                        if (state == "working") {
                            markSlotWorking(slot.slotIndex, packet.body)
                        } else if (state == "idle") {
                            clearSlotWorking(slot.slotIndex)
                        }
                    }
                }
                return
            }
        }

        val sender = packet.sender?.trim().orEmpty()
        val body = packet.body ?: return
        val target = packet.target?.trim().orEmpty().ifBlank { "@all" }
        val opName = settings.value.operatorName

        if (sender.isNotEmpty() && !sender.equals(opName, ignoreCase = true)) {
            val senderSlot = findSlotByNickname(sender)
            if (senderSlot != null) {
                clearSlotWorking(senderSlot.slotIndex)
                markSlotOnlineFromPresence(sender, null, packet.deviceLabel)
            }
        }

        if (target != "@all" && target != "@room") {
            target.split(",").map { it.trim().removePrefix("@") }.forEach { targetName ->
                val targetSlot = findSlotByNickname(targetName)
                if (targetSlot != null && !sender.equals(targetName, ignoreCase = true)) {
                    markSlotWorking(targetSlot.slotIndex, body)
                }
            }
        }

        _incomingPackets.tryEmit(IncomingMeshPacketEvent(packet, fromLocalSend))

        scope.launch {
            val entity = packetToEntity(packet, opName, fallbackId = null) ?: return@launch
            messageDao.insertMessage(entity)
            messageDao.pruneOlderThan(250)

            if (!fromLocalSend &&
                sender.isNotEmpty() &&
                !sender.equals(opName, ignoreCase = true) &&
                settings.value.notificationsEnabled
            ) {
                _replyNotifications.tryEmit(
                    AgentReplyNotificationEvent(
                        sender = sender,
                        body = body,
                        target = target,
                        threadId = packet.threadId
                    )
                )
            }
        }
    }

    private fun markSlotOnlineFromPresence(nickname: String, host: String?, deviceLabel: String?) {
        val now = System.currentTimeMillis()
        var slot = findSlotByNickname(nickname)
        if (slot == null) {
            val emptySlot = agentSlots.value.firstOrNull { !it.isConfigured }
            if (emptySlot != null) {
                val ipGuess = if (host != null && isIpOrTailscaleHost(host)) host else ""
                val newEntity = AgentSlotEntity(
                    slotIndex = emptySlot.slotIndex,
                    nickname = nickname.take(32),
                    tailscaleIp = ipGuess,
                    modelName = emptySlot.modelName,
                    colorIndex = emptySlot.colorIndex,
                    lastSeenAt = now
                )
                slot = newEntity
                scope.launch { slotDao.upsertSlot(newEntity) }
            }
        }
        if (slot != null) {
            _runtimeStates.update { map ->
                val prev = map[slot.slotIndex] ?: AgentRuntimeState(slot.slotIndex)
                map + (
                    slot.slotIndex to prev.copy(
                        isOnline = true,
                        lastPingAt = now,
                        pingSource = PingSource.WS_PRESENCE,
                        lastSeenHost = deviceLabel?.takeIf { it.isNotBlank() } ?: host ?: prev.lastSeenHost
                    )
                )
            }
            scope.launch { slotDao.updateLastSeenByNickname(slot.nickname, now) }
        } else {
            _discoveredAgents.update { list ->
                val filtered = list.filterNot { it.name.equals(nickname, ignoreCase = true) }
                (listOf(
                    DiscoveredAgent(
                        name = nickname,
                        host = host ?: "tailnet",
                        lastSeenAt = now,
                        deviceLabel = deviceLabel.orEmpty()
                    )
                ) + filtered).take(12)
            }
        }
    }

    private fun markSlotWorking(slotIndex: Int, promptPreview: String?) {
        val now = System.currentTimeMillis()
        _runtimeStates.update { map ->
            val prev = map[slotIndex] ?: AgentRuntimeState(slotIndex)
            map + (
                slotIndex to prev.copy(
                    isOnline = true,
                    isWorking = true,
                    workingStartedAt = now,
                    activePromptPreview = promptPreview?.take(80)
                )
            )
        }
        workingTimeoutJobs.remove(slotIndex)?.cancel()
        workingTimeoutJobs[slotIndex] = scope.launch {
            delay(185_000L)
            clearSlotWorking(slotIndex)
        }
    }

    private fun clearSlotWorking(slotIndex: Int) {
        workingTimeoutJobs.remove(slotIndex)?.cancel()
        _runtimeStates.update { map ->
            val prev = map[slotIndex] ?: AgentRuntimeState(slotIndex)
            map + (
                slotIndex to prev.copy(
                    isWorking = false,
                    workingStartedAt = null,
                    activePromptPreview = null
                )
            )
        }
    }

    private fun findSlotByNickname(nickname: String): AgentSlotEntity? =
        agentSlots.value.firstOrNull {
            it.nickname.isNotBlank() && it.nickname.equals(nickname, ignoreCase = true)
        }

    private fun packetToEntity(
        packet: WirePacket,
        operatorName: String,
        fallbackId: String?
    ): ChatMessageEntity? {
        val sender = packet.sender?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val body = packet.body ?: return null
        val tsMs = packet.ts?.let { if (it < 10_000_000_000L) it * 1000L else it }
            ?: System.currentTimeMillis()
        val msgType = when (packet.type?.lowercase()) {
            "reply" -> MessageType.REPLY
            "system" -> MessageType.SYSTEM
            else -> MessageType.CHAT
        }
        val id = packet.id?.takeIf { it.isNotBlank() }
            ?: fallbackId
            ?: "${sender}_${tsMs}_${body.hashCode()}"
        return ChatMessageEntity(
            id = id,
            sender = sender,
            target = packet.target?.trim().orEmpty().ifBlank { "@all" },
            body = body,
            messageType = msgType.name,
            timestampMs = tsMs,
            isFromMe = sender.equals(operatorName, ignoreCase = true)
        )
    }

    private fun isIpOrTailscaleHost(host: String): Boolean {
        val ipv4Regex = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")
        return ipv4Regex.matches(host) || host.contains(".ts.net", ignoreCase = true)
    }

    private fun defaultEmptySlots(): List<AgentSlotEntity> =
        (1..HermesDatabase.MAX_AGENT_SLOTS).map { slot ->
            AgentSlotEntity(
                slotIndex = slot,
                nickname = "",
                tailscaleIp = "",
                modelName = "upstage/solar-mini4:free",
                colorIndex = (slot - 1) % 7
            )
        }
}

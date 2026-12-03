package com.example.ui

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.ai.BlueprintPatchSpec
import com.example.ai.JarvisActionPlan
import com.example.ai.JarvisOrchestrator
import com.example.ai.JarvisVoiceEngine
import com.example.ai.RulePatchSpec
import com.example.data.HermesMeshRepository
import com.example.data.cloud.AutomationRulePolicy
import com.example.data.cloud.CloudMeshRepository
import com.example.data.cloud.DynamicRuleCloud
import com.example.data.cloud.DynamicWidgetCloud
import com.example.data.cloud.MeshMessageCloud
import com.example.data.cloud.MeshThreadCloud
import com.example.data.local.AgentSlotEntity
import com.example.model.AgentRuntimeState
import com.example.model.BlueprintSnapshotEntry
import com.example.model.BootStepEvent
import com.example.model.ConnectionMode
import com.example.model.DiscoveredAgent
import com.example.model.LayoutDensity
import com.example.model.LiveBlueprintState
import com.example.model.MessageType
import com.example.model.TailnetSettings
import com.example.model.TailscaleLinkState
import com.example.model.ThreadMode
import com.example.model.TransportStatus
import com.google.firebase.firestore.FirebaseFirestoreException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID

private const val TAG = "MeshViewModel"

data class MeshUiState(
    val settings: TailnetSettings = TailnetSettings(),
    val tailscaleLink: TailscaleLinkState = TailscaleLinkState(),
    val transportStatus: TransportStatus = TransportStatus.DISCONNECTED,
    val transportDetail: String = "",
    val hubClientCount: Int = 0,
    val isScanning: Boolean = false,
    val agentSlots: List<AgentSlotEntity> = emptyList(),
    val runtimeStates: Map<Int, AgentRuntimeState> = emptyMap(),
    val discoveredAgents: List<DiscoveredAgent> = emptyList(),
    val threads: List<MeshThreadCloud> = emptyList(),
    val activeThreadId: String = DEFAULT_ALL_HANDS_THREAD_ID,
    val activeThreadMessages: List<MeshMessageCloud> = emptyList(),
    val selectedTargets: Set<String> = emptySet(),
    val blueprint: LiveBlueprintState = LiveBlueprintState(),
    val blueprintHistory: List<BlueprintSnapshotEntry> = emptyList(),
    val rules: List<DynamicRuleCloud> = emptyList(),
    val widgets: List<DynamicWidgetCloud> = emptyList(),
    val bootSteps: List<BootStepEvent> = emptyList(),
    val jarvisThinking: Boolean = false,
    val jarvisSpeaking: Boolean = false,
    val jarvisListening: Boolean = false,
    val partialVoiceTranscript: String = "",
    val jarvisLastLine: String = "Standing by, ready to orchestrate your mesh.",
    val cloudError: String? = null
) {
    val activeThread: MeshThreadCloud?
        get() = threads.firstOrNull { it.id == activeThreadId }
}

const val DEFAULT_ALL_HANDS_THREAD_ID = "all_hands"
const val DEFAULT_JARVIS_THREAD_ID = "jarvis_command"

@OptIn(ExperimentalCoroutinesApi::class)
class MeshViewModel(
    private val currentUserId: String,
    private val meshRepository: HermesMeshRepository,
    private val cloudRepository: CloudMeshRepository,
    private val jarvisOrchestrator: JarvisOrchestrator,
    val voiceEngine: JarvisVoiceEngine,
    private val onStartService: () -> Unit,
    private val onStopService: () -> Unit
) : ViewModel() {

    private val activeThreadIdFlow = MutableStateFlow(DEFAULT_ALL_HANDS_THREAD_ID)
    private val selectedTargetsFlow = MutableStateFlow<Set<String>>(emptySet())
    private val bootStepsFlow = MutableStateFlow<List<BootStepEvent>>(emptyList())
    private val jarvisThinkingFlow = MutableStateFlow(false)
    private val jarvisLastLineFlow = MutableStateFlow("Standing by, ready to orchestrate your mesh.")
    private val blueprintHistoryFlow = MutableStateFlow<List<BlueprintSnapshotEntry>>(emptyList())
    private val cloudErrorFlow = MutableStateFlow<String?>(null)

    private val threadsFlow: StateFlow<List<MeshThreadCloud>> = cloudRepository.observeThreads(currentUserId)
        .catch { error ->
            handleFirestoreStreamError("threads", error)
            emit(emptyList())
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val activeMessagesFlow: StateFlow<List<MeshMessageCloud>> = activeThreadIdFlow
        .flatMapLatest { threadId ->
            cloudRepository.observeThreadMessages(currentUserId, threadId)
                .catch { error ->
                    handleFirestoreStreamError("messages", error)
                    emit(emptyList())
                }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val blueprintFlow: StateFlow<LiveBlueprintState> = cloudRepository.observeActiveBlueprint(currentUserId)
        .map { cloud -> cloud?.toDomain() ?: LiveBlueprintState() }
        .catch { error ->
            handleFirestoreStreamError("blueprint", error)
            emit(LiveBlueprintState())
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), LiveBlueprintState())

    private val rulesFlow: StateFlow<List<DynamicRuleCloud>> = cloudRepository.observeRules(currentUserId)
        .catch { error ->
            handleFirestoreStreamError("rules", error)
            emit(emptyList())
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val widgetsFlow: StateFlow<List<DynamicWidgetCloud>> = cloudRepository.observeWidgets(currentUserId)
        .catch { error ->
            handleFirestoreStreamError("widgets", error)
            emit(emptyList())
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val localTransportFlow = combine(
        meshRepository.settings,
        meshRepository.tailscaleLink,
        meshRepository.transportStatus,
        meshRepository.transportDetail,
        meshRepository.hubClientCount,
        meshRepository.isScanning
    ) { values ->
        LocalTransportSnapshot(
            settings = values[0] as TailnetSettings,
            tailscaleLink = values[1] as TailscaleLinkState,
            transportStatus = values[2] as TransportStatus,
            transportDetail = values[3] as String,
            hubClientCount = values[4] as Int,
            isScanning = values[5] as Boolean
        )
    }

    private val nodesAndVoiceFlow = combine(
        meshRepository.agentSlots,
        meshRepository.runtimeStates,
        meshRepository.discoveredAgents,
        voiceEngine.isSpeaking,
        voiceEngine.isListening,
        voiceEngine.partialTranscript
    ) { values ->
        @Suppress("UNCHECKED_CAST")
        NodesVoiceSnapshot(
            slots = values[0] as List<AgentSlotEntity>,
            runtimes = values[1] as Map<Int, AgentRuntimeState>,
            discovered = values[2] as List<DiscoveredAgent>,
            speaking = values[3] as Boolean,
            listening = values[4] as Boolean,
            partial = values[5] as String
        )
    }

    private val cloudStateFlow = combine(
        threadsFlow,
        activeThreadIdFlow,
        activeMessagesFlow,
        selectedTargetsFlow,
        blueprintFlow,
        blueprintHistoryFlow,
        rulesFlow,
        widgetsFlow
    ) { values ->
        @Suppress("UNCHECKED_CAST")
        CloudSnapshot(
            threads = values[0] as List<MeshThreadCloud>,
            activeThreadId = values[1] as String,
            messages = values[2] as List<MeshMessageCloud>,
            selectedTargets = values[3] as Set<String>,
            blueprint = values[4] as LiveBlueprintState,
            history = values[5] as List<BlueprintSnapshotEntry>,
            rules = values[6] as List<DynamicRuleCloud>,
            widgets = values[7] as List<DynamicWidgetCloud>
        )
    }

    private val jarvisUiFlow = combine(
        bootStepsFlow,
        jarvisThinkingFlow,
        jarvisLastLineFlow,
        cloudErrorFlow
    ) { steps, thinking, lastLine, err ->
        JarvisUiSnapshot(steps, thinking, lastLine, err)
    }

    val uiState: StateFlow<MeshUiState> = combine(
        localTransportFlow,
        nodesAndVoiceFlow,
        cloudStateFlow,
        jarvisUiFlow
    ) { local, nodes, cloud, jarvis ->
        MeshUiState(
            settings = local.settings,
            tailscaleLink = local.tailscaleLink,
            transportStatus = local.transportStatus,
            transportDetail = local.transportDetail,
            hubClientCount = local.hubClientCount,
            isScanning = local.isScanning,
            agentSlots = nodes.slots,
            runtimeStates = nodes.runtimes,
            discoveredAgents = nodes.discovered,
            threads = cloud.threads,
            activeThreadId = cloud.activeThreadId,
            activeThreadMessages = cloud.messages,
            selectedTargets = cloud.selectedTargets,
            blueprint = cloud.blueprint,
            blueprintHistory = cloud.history,
            rules = cloud.rules,
            widgets = cloud.widgets,
            bootSteps = jarvis.bootSteps,
            jarvisThinking = jarvis.thinking,
            jarvisListening = nodes.listening,
            jarvisSpeaking = nodes.speaking,
            partialVoiceTranscript = nodes.partial,
            jarvisLastLine = jarvis.lastLine,
            cloudError = jarvis.cloudError
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), MeshUiState())

    init {
        bootstrapSession()
        observeVoiceSettings()
        observeIncomingWirePackets()
    }

    private fun bootstrapSession() {
        viewModelScope.launch {
            val cfg = meshRepository.settings.value
            cloudRepository.saveUserProfile(
                operatorName = cfg.operatorName,
                voiceEnabled = cfg.voiceEnabled,
                jarvisAutoBoot = cfg.jarvisAutoBoot
            )
            // Ensure default threads exist
            cloudRepository.upsertThread(
                threadId = DEFAULT_ALL_HANDS_THREAD_ID,
                title = "All Hands on Deck",
                mode = ThreadMode.ALL_HANDS.name,
                participants = emptyList(),
                autoRelayTurns = 0,
                paused = false
            )
            cloudRepository.upsertThread(
                threadId = DEFAULT_JARVIS_THREAD_ID,
                title = "Jarvis Command",
                mode = ThreadMode.JARVIS.name,
                participants = emptyList(),
                autoRelayTurns = 0,
                paused = false
            )
            // Seed default blueprint if none
            cloudRepository.observeActiveBlueprint(currentUserId).collect { existing ->
                if (existing == null) {
                    cloudRepository.saveBlueprint(LiveBlueprintState())
                }
                return@collect
            }
        }
        viewModelScope.launch {
            if (meshRepository.settings.value.jarvisAutoBoot) {
                runJarvisAutoDiscovery()
            }
        }
    }

    private fun observeVoiceSettings() {
        viewModelScope.launch {
            combine(meshRepository.settings, blueprintFlow) { s, bp -> s to bp }
                .collect { (s, bp) ->
                    voiceEngine.updateVoiceSettings(
                        enabled = s.voiceEnabled,
                        rate = bp.jarvisVoiceRate,
                        pitch = bp.jarvisVoicePitch,
                        voiceName = s.jarvisVoiceName
                    )
                }
        }
    }

    private fun observeIncomingWirePackets() {
        viewModelScope.launch {
            meshRepository.incomingPackets.collect { event ->
                if (event.fromLocalSend) return@collect
                val packet = event.packet
                val sender = packet.sender?.trim().orEmpty()
                val body = packet.body ?: return@collect
                val threadId = packet.threadId?.takeIf { it.isNotBlank() } ?: activeThreadIdFlow.value
                val msgId = packet.id?.takeIf { it.isNotBlank() }
                    ?: "pkt_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}"

                val thread = threadsFlow.value.firstOrNull { it.id == threadId }
                val msgType = if (thread?.resolvedMode() == ThreadMode.AGENT_DM) {
                    MessageType.AGENT_DM.name
                } else {
                    MessageType.REPLY.name
                }

                cloudRepository.addMessageToThread(
                    threadId = threadId,
                    messageId = msgId,
                    sender = sender.ifBlank { "hermes" },
                    target = packet.target ?: "@all",
                    body = body,
                    messageType = msgType,
                    fromMe = false,
                    timestampMs = System.currentTimeMillis()
                )

                // Check if remote Hermes embedded a live reshape patch
                // Remote nodes may suggest patches, but incoming chat is untrusted data.
                // Never apply remote blueprint or automation changes automatically.
                jarvisOrchestrator.extractHermesPatch(body)?.let { (bpPatch, rulePatch) ->
                    val proposed = buildList {
                        if (bpPatch != null) add("blueprint")
                        if (rulePatch != null) add("automation rule")
                    }.joinToString(" and ")
                    if (proposed.isNotBlank()) {
                        speakAndLogJarvis(
                            "$sender proposed a $proposed change. It was not applied; operator approval is required."
                        )
                    }
                }

                // Evaluate dynamic automation rules
                evaluateRulesOnMessage(sender, body, threadId)

                // Handle Agent-to-Agent autonomous DM relay
                if (thread != null &&
                    thread.resolvedMode() == ThreadMode.AGENT_DM &&
                    !thread.paused &&
                    thread.autoRelayTurns > 0 &&
                    thread.participants.size >= 2
                ) {
                    val nextPeer = thread.participants.firstOrNull { !it.equals(sender, ignoreCase = true) }
                    if (nextPeer != null) {
                        val remaining = (thread.autoRelayTurns - 1).coerceAtLeast(0)
                        cloudRepository.updateThreadRelay(thread.id, remaining, thread.paused)
                        meshRepository.sendChatMessage(
                            rawBody = body,
                            selectedTarget = nextPeer,
                            threadId = thread.id,
                            contextMode = ThreadMode.AGENT_DM.name,
                            participants = thread.participants,
                            senderOverride = sender
                        )
                    }
                }
            }
        }
    }

    private suspend fun evaluateRulesOnMessage(sender: String, body: String, threadId: String) {
        val activeRules = rulesFlow.value.filter { it.enabled }
        for (rule in activeRules) {
            val matched = when (rule.triggerType) {
                "ON_MESSAGE_RECEIVED" -> rule.triggerFilter.isBlank() ||
                    sender.contains(rule.triggerFilter, ignoreCase = true)
                "ON_KEYWORD" -> rule.triggerFilter.isNotBlank() &&
                    body.contains(rule.triggerFilter, ignoreCase = true)
                else -> false
            }
            if (!matched) continue

            when (rule.actionType) {
                "FORWARD_TO_AGENT" -> {
                    val target = rule.actionTarget.ifBlank { "@all" }
                    if (!sender.equals(target, ignoreCase = true)) {
                        val prompt = if (rule.actionPayload.isNotBlank()) {
                            "${rule.actionPayload}\n\n[From $sender]: $body"
                        } else {
                            "[Relayed from $sender]: $body"
                        }
                        meshRepository.sendChatMessage(
                            rawBody = prompt,
                            selectedTarget = target,
                            threadId = threadId,
                            contextMode = ThreadMode.MULTI_SELECT.name
                        )
                    }
                }

                "SPEAK_TTS" -> {
                    val line = rule.actionPayload.ifBlank { "$sender says: ${body.take(120)}" }
                    speakAndLogJarvis(line)
                }

                "APPLY_THEME_PRESET" -> {
                    applyPresetTheme(rule.actionTarget.ifBlank { rule.actionPayload })
                }
            }
        }
    }

    fun runJarvisAutoDiscovery() {
        viewModelScope.launch {
            bootStepsFlow.value = emptyList()
            meshRepository.runAutonomousBootDiscovery(
                operatorName = meshRepository.settings.value.operatorName,
                onStep = { step ->
                    bootStepsFlow.update { current ->
                        val idx = current.indexOfFirst { it.id == step.id }
                        if (idx >= 0) current.toMutableList().apply { set(idx, step) }
                        else current + step
                    }
                },
                onSpeakProgress = { line ->
                    jarvisLastLineFlow.value = line
                    voiceEngine.speak(line, flush = false)
                }
            )
            // Sync discovered slots to Firestore
            meshRepository.agentSlots.value.filter { it.isConfigured }.forEach { slot ->
                cloudRepository.saveAgentSlotCloud(
                    slotIndex = slot.slotIndex,
                    nickname = slot.nickname,
                    tailscaleIp = slot.tailscaleIp,
                    deviceLabel = meshRepository.tailscaleMonitor.inferHardwareLabel(
                        slot.tailscaleIp.ifBlank { slot.nickname }
                    ),
                    modelName = slot.modelName,
                    colorIndex = slot.colorIndex
                )
            }
        }
    }

    fun selectThread(threadId: String) {
        activeThreadIdFlow.value = threadId
        val thread = threadsFlow.value.firstOrNull { it.id == threadId }
        if (thread != null) {
            selectedTargetsFlow.value = thread.participants.toSet()
        }
    }

    fun toggleTargetSelection(nickname: String) {
        selectedTargetsFlow.update { current ->
            if (nickname == "@all") emptySet()
            else if (nickname in current) current - nickname
            else current + nickname
        }
    }

    fun setSelectedTargets(targets: Set<String>) {
        selectedTargetsFlow.value = targets
    }

    fun createNewConversation(
        title: String,
        mode: ThreadMode,
        participants: List<String>,
        autoRelayTurns: Int,
        initialPrompt: String = ""
    ) {
        viewModelScope.launch {
            val threadId = "th_${UUID.randomUUID().toString().take(10)}"
            val res = cloudRepository.upsertThread(
                threadId = threadId,
                title = title,
                mode = mode.name,
                participants = participants,
                autoRelayTurns = autoRelayTurns,
                paused = false
            )
            if (res.isFailure) {
                cloudErrorFlow.value = res.exceptionOrNull()?.localizedMessage ?: "Failed to create thread"
                return@launch
            }
            activeThreadIdFlow.value = threadId
            selectedTargetsFlow.value = participants.toSet()

            if (initialPrompt.isNotBlank()) {
                val targetStr = when {
                    mode == ThreadMode.AGENT_DM && participants.isNotEmpty() -> participants.first()
                    participants.isNotEmpty() -> participants.joinToString(",")
                    else -> "@all"
                }
                sendOperatorMessage(initialPrompt, overrideTarget = targetStr, resetContext = true)
            }
        }
    }

    fun toggleThreadPaused(threadId: String) {
        val thread = threadsFlow.value.firstOrNull { it.id == threadId } ?: return
        viewModelScope.launch {
            cloudRepository.updateThreadRelay(threadId, thread.autoRelayTurns, !thread.paused)
        }
    }

    fun deleteThread(threadId: String) {
        if (threadId == DEFAULT_ALL_HANDS_THREAD_ID || threadId == DEFAULT_JARVIS_THREAD_ID) return
        viewModelScope.launch {
            cloudRepository.deleteThread(threadId)
            if (activeThreadIdFlow.value == threadId) {
                activeThreadIdFlow.value = DEFAULT_ALL_HANDS_THREAD_ID
            }
        }
    }

    fun sendMessage(rawBody: String): Boolean {
        val body = rawBody.trim()
        if (body.isEmpty()) return false
        val activeThread = uiState.value.activeThread
        if (activeThread?.resolvedMode() == ThreadMode.JARVIS ||
            body.startsWith("@jarvis", ignoreCase = true) ||
            body.startsWith("jarvis,", ignoreCase = true) ||
            body.startsWith("jarvis ", ignoreCase = true)
        ) {
            val cleanedPrompt = body
                .removePrefix("@jarvis")
                .removePrefix("@Jarvis")
                .trim()
            askJarvis(cleanedPrompt.ifBlank { body }, speakResult = true)
            return true
        }
        return sendOperatorMessage(body, overrideTarget = null, resetContext = false)
    }

    private fun sendOperatorMessage(
        body: String,
        overrideTarget: String?,
        resetContext: Boolean
    ): Boolean {
        val thread = uiState.value.activeThread
        val threadId = activeThreadIdFlow.value
        val targets = selectedTargetsFlow.value
        val resolvedTarget = overrideTarget ?: when {
            thread?.resolvedMode() == ThreadMode.AGENT_DM && thread.participants.isNotEmpty() ->
                thread.participants.first()
            targets.isNotEmpty() -> targets.joinToString(",")
            thread?.participants?.isNotEmpty() == true -> thread.participants.joinToString(",")
            else -> "@all"
        }

        val sent = meshRepository.sendChatMessage(
            rawBody = body,
            selectedTarget = resolvedTarget,
            threadId = threadId,
            contextMode = thread?.mode ?: ThreadMode.ALL_HANDS.name,
            participants = targets.toList().ifEmpty { thread?.participants },
            resetContext = resetContext
        )

        viewModelScope.launch {
            cloudRepository.addMessageToThread(
                threadId = threadId,
                messageId = "u_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}",
                sender = meshRepository.settings.value.operatorName,
                target = resolvedTarget,
                body = body,
                messageType = MessageType.CHAT.name,
                fromMe = true,
                timestampMs = System.currentTimeMillis()
            )
        }
        return sent
    }

    fun askJarvis(prompt: String, speakResult: Boolean = true) {
        val clean = prompt.trim()
        if (clean.isEmpty()) return
        viewModelScope.launch {
            jarvisThinkingFlow.value = true
            val threadId = activeThreadIdFlow.value
            val opName = meshRepository.settings.value.operatorName

            cloudRepository.addMessageToThread(
                threadId = threadId,
                messageId = "jv_u_${System.currentTimeMillis()}",
                sender = opName,
                target = "Jarvis",
                body = clean,
                messageType = MessageType.CHAT.name,
                fromMe = true,
                timestampMs = System.currentTimeMillis()
            )

            val recentSummary = activeMessagesFlow.value.takeLast(10)
                .joinToString("\n") { "${it.sender} -> ${it.target}: ${it.body.take(140)}" }

            val result = jarvisOrchestrator.interpretCommand(
                userPrompt = clean,
                operatorName = opName,
                tailscaleLink = meshRepository.tailscaleLink.value,
                slots = meshRepository.agentSlots.value,
                runtimes = meshRepository.runtimeStates.value,
                activeThread = uiState.value.activeThread,
                recentMessagesSummary = recentSummary,
                blueprint = blueprintFlow.value,
                rules = rulesFlow.value,
                widgets = widgetsFlow.value
            )

            jarvisThinkingFlow.value = false

            result.onSuccess { plan ->
                executeJarvisPlan(plan, threadId, speakResult)
            }.onFailure { err ->
                val msg = err.localizedMessage ?: "Jarvis AI call failed. Check App Check / network."
                cloudErrorFlow.value = msg
                speakAndLogJarvis("I ran into an issue reaching Gemini: $msg", threadId, speakResult)
            }
        }
    }

    private suspend fun executeJarvisPlan(
        plan: JarvisActionPlan,
        threadId: String,
        speakResult: Boolean
    ) {
        // Model output is a proposal, not an authorization token. Keep discovery,
        // status pings and opening OS settings available; gate all side effects.
        val approvalRequiredActions = setOf(
            "CREATE_THREAD",
            "SEND_MESSAGE",
            "PAUSE_DM",
            "RESUME_DM",
            "ROLLBACK_BLUEPRINT",
            "RESHAPE_APP",
            "ADD_RULE",
            "ADD_WIDGET"
        )
        if (plan.actionType in approvalRequiredActions) {
            speakAndLogJarvis(
                "Jarvis proposed ${plan.actionType}, but did not execute it. " +
                    "Operator approval is required. Proposed response: ${plan.spokenReply}",
                threadId,
                speakResult
            )
            return
        }

        speakAndLogJarvis(plan.spokenReply, threadId, speakResult)

        when (plan.actionType) {
            "CREATE_THREAD" -> {
                val mode = ThreadMode.entries.firstOrNull { it.name == plan.threadMode }
                    ?: if (plan.participants.size == 2) ThreadMode.AGENT_DM else ThreadMode.MULTI_SELECT
                createNewConversation(
                    title = plan.threadTitle ?: if (mode == ThreadMode.AGENT_DM) {
                        "DM: ${plan.participants.joinToString(" ↔ ")}"
                    } else {
                        "Squad: ${plan.participants.joinToString(", ")}"
                    },
                    mode = mode,
                    participants = plan.participants,
                    autoRelayTurns = plan.autoRelayTurns ?: if (mode == ThreadMode.AGENT_DM) 4 else 0,
                    initialPrompt = plan.messageBody.orEmpty()
                )
            }

            "SEND_MESSAGE" -> {
                val body = plan.messageBody ?: return
                val target = plan.messageTarget
                    ?: plan.participants.takeIf { it.isNotEmpty() }?.joinToString(",")
                    ?: "@all"
                sendOperatorMessage(body, overrideTarget = target, resetContext = false)
            }

            "RUN_DISCOVERY" -> runJarvisAutoDiscovery()
            "PING_NODES" -> meshRepository.pingAllAgents()
            "OPEN_TAILSCALE" -> meshRepository.tailscaleMonitor.openTailscaleOrVpnSettings()
            "PAUSE_DM" -> cloudRepository.updateThreadRelay(threadId, 0, true)
            "RESUME_DM" -> cloudRepository.updateThreadRelay(threadId, 4, false)
            "ROLLBACK_BLUEPRINT" -> rollbackBlueprint()
            "RESHAPE_APP" -> {
                plan.blueprintPatch?.let { applyPatchAndSave(it, "Jarvis: ${it.themeName ?: "Live Reshape"}") }
                plan.newRule?.let { saveRuleSpec(it) }
                plan.newWidget?.let { spec ->
                    cloudRepository.saveWidget(
                        widgetId = "w_${UUID.randomUUID().toString().take(8)}",
                        title = spec.title,
                        widgetType = spec.widgetType,
                        targetAgent = spec.targetAgent,
                        commandText = spec.commandText,
                        accentHex = spec.accentHex,
                        orderIndex = widgetsFlow.value.size
                    )
                }
            }
            "ADD_RULE" -> plan.newRule?.let { saveRuleSpec(it) }
            "ADD_WIDGET" -> plan.newWidget?.let { spec ->
                cloudRepository.saveWidget(
                    widgetId = "w_${UUID.randomUUID().toString().take(8)}",
                    title = spec.title,
                    widgetType = spec.widgetType,
                    targetAgent = spec.targetAgent,
                    commandText = spec.commandText,
                    accentHex = spec.accentHex,
                    orderIndex = widgetsFlow.value.size
                )
            }
        }
    }

    private suspend fun speakAndLogJarvis(
        text: String,
        threadId: String = activeThreadIdFlow.value,
        speakResult: Boolean = true
    ) {
        jarvisLastLineFlow.value = text
        if (speakResult) {
            voiceEngine.speak(text, flush = true)
        }
        cloudRepository.addMessageToThread(
            threadId = threadId,
            messageId = "jv_m_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(4)}",
            sender = "Jarvis",
            target = meshRepository.settings.value.operatorName,
            body = text,
            messageType = MessageType.JARVIS.name,
            fromMe = false,
            timestampMs = System.currentTimeMillis()
        )
    }

    fun startVoiceCommand() {
        voiceEngine.startListening(
            onFinalResult = { spoken ->
                askJarvis(spoken, speakResult = true)
            },
            onError = { err ->
                cloudErrorFlow.value = err
            }
        )
    }

    fun stopVoiceCommand() {
        voiceEngine.stopListening()
    }

    fun toggleVoiceEnabled() {
        val current = meshRepository.settings.value.voiceEnabled
        meshRepository.updateSettings { it.copy(voiceEnabled = !current) }
        viewModelScope.launch {
            cloudRepository.saveUserProfile(
                operatorName = meshRepository.settings.value.operatorName,
                voiceEnabled = !current,
                jarvisAutoBoot = meshRepository.settings.value.jarvisAutoBoot
            )
        }
    }

    fun setJarvisVoice(voiceName: String) {
        val cleanVoice = voiceName.trim().ifBlank { "Charon" }
        meshRepository.updateSettings { it.copy(jarvisVoiceName = cleanVoice, voiceEnabled = true) }
        val bp = blueprintFlow.value
        voiceEngine.updateVoiceSettings(
            enabled = true,
            rate = bp.jarvisVoiceRate,
            pitch = bp.jarvisVoicePitch,
            voiceName = cleanVoice
        )
        val opName = meshRepository.settings.value.operatorName
        val line = "Jarvis audio switched to $cleanVoice. Standing by, $opName."
        jarvisLastLineFlow.value = line
        voiceEngine.speak(line, flush = true)
    }

    fun testJarvisVoice() {
        val s = meshRepository.settings.value
        val bp = blueprintFlow.value
        if (!s.voiceEnabled) {
            meshRepository.updateSettings { it.copy(voiceEnabled = true) }
        }
        voiceEngine.updateVoiceSettings(
            enabled = true,
            rate = bp.jarvisVoiceRate,
            pitch = bp.jarvisVoicePitch,
            voiceName = s.jarvisVoiceName
        )
        val line = "Good day, ${s.operatorName}. Jarvis voice and Tailscale mesh diagnostics are online."
        jarvisLastLineFlow.value = line
        voiceEngine.speak(line, flush = true)
    }

    fun applyPatchAndSave(patch: BlueprintPatchSpec, label: String = "Live Patch") {
        val current = blueprintFlow.value
        val updated = jarvisOrchestrator.applyBlueprintPatch(current, patch)
        blueprintHistoryFlow.update { history ->
            (listOf(
                BlueprintSnapshotEntry(
                    id = UUID.randomUUID().toString().take(8),
                    label = current.themeName,
                    blueprint = current
                )
            ) + history).take(12)
        }
        viewModelScope.launch {
            cloudRepository.saveBlueprint(updated)
        }
    }

    fun applyPresetTheme(presetName: String) {
        val patch = when {
            presetName.contains("crimson", ignoreCase = true) ||
                presetName.contains("red", ignoreCase = true) -> BlueprintPatchSpec(
                themeName = "Crimson Reactor",
                primaryHex = "#FF4D6D",
                backgroundHex = "#0E090C",
                surfaceHex = "#1B1218",
                accentHex = "#FFB703"
            )
            presetName.contains("matrix", ignoreCase = true) ||
                presetName.contains("green", ignoreCase = true) -> BlueprintPatchSpec(
                themeName = "Phosphor Matrix",
                primaryHex = "#4ADE80",
                backgroundHex = "#070D09",
                surfaceHex = "#101B14",
                accentHex = "#22D3EE"
            )
            presetName.contains("gold", ignoreCase = true) ||
                presetName.contains("jarvis", ignoreCase = true) -> BlueprintPatchSpec(
                themeName = "Jarvis Gold HUD",
                primaryHex = "#F59E0B",
                backgroundHex = "#0B0E14",
                surfaceHex = "#151A24",
                accentHex = "#38BDF8"
            )
            else -> BlueprintPatchSpec(
                themeName = "Obsidian Jarvis",
                primaryHex = "#7AA2F7",
                backgroundHex = "#0F0F14",
                surfaceHex = "#1A1A24",
                accentHex = "#73DACA"
            )
        }
        applyPatchAndSave(patch, patch.themeName ?: "Preset")
    }

    fun rollbackBlueprint() {
        val history = blueprintHistoryFlow.value
        val previous = history.firstOrNull() ?: return
        blueprintHistoryFlow.value = history.drop(1)
        viewModelScope.launch {
            cloudRepository.saveBlueprint(previous.blueprint)
        }
    }

    fun updateLayoutDensity(density: LayoutDensity) {
        applyPatchAndSave(BlueprintPatchSpec(layoutDensity = density.name), "Density ${density.name}")
    }

    fun saveRuleSpec(spec: RulePatchSpec, existingId: String? = null) {
        val validationError = AutomationRulePolicy.validationError(
            triggerType = spec.triggerType,
            triggerFilter = spec.triggerFilter,
            actionType = spec.actionType,
            enabled = true
        )
        if (validationError != null) {
            cloudErrorFlow.value = validationError
            return
        }
        viewModelScope.launch {
            cloudRepository.saveRule(
                ruleId = existingId ?: "rule_${UUID.randomUUID().toString().take(8)}",
                name = spec.name,
                triggerType = spec.triggerType,
                triggerFilter = spec.triggerFilter,
                actionType = spec.actionType,
                actionTarget = spec.actionTarget,
                actionPayload = spec.actionPayload,
                enabled = true
            )
        }
    }

    fun toggleRuleEnabled(rule: DynamicRuleCloud) {
        val nextEnabled = !rule.enabled
        val validationError = AutomationRulePolicy.validationError(
            triggerType = rule.triggerType,
            triggerFilter = rule.triggerFilter,
            actionType = rule.actionType,
            enabled = nextEnabled
        )
        if (validationError != null) {
            cloudErrorFlow.value = "Cannot enable this legacy rule: $validationError"
            return
        }
        viewModelScope.launch {
            cloudRepository.saveRule(
                ruleId = rule.id,
                name = rule.name,
                triggerType = rule.triggerType,
                triggerFilter = rule.triggerFilter,
                actionType = rule.actionType,
                actionTarget = rule.actionTarget,
                actionPayload = rule.actionPayload,
                enabled = nextEnabled
            )
        }
    }

    fun deleteRule(ruleId: String) {
        viewModelScope.launch { cloudRepository.deleteRule(ruleId) }
    }

    fun saveWidget(
        title: String,
        widgetType: String,
        targetAgent: String,
        commandText: String,
        accentHex: String
    ) {
        viewModelScope.launch {
            cloudRepository.saveWidget(
                widgetId = "w_${UUID.randomUUID().toString().take(8)}",
                title = title,
                widgetType = widgetType,
                targetAgent = targetAgent,
                commandText = commandText,
                accentHex = accentHex,
                orderIndex = widgetsFlow.value.size
            )
        }
    }

    fun deleteWidget(widgetId: String) {
        viewModelScope.launch { cloudRepository.deleteWidget(widgetId) }
    }

    fun runDynamicWidget(widget: DynamicWidgetCloud) {
        val target = widget.targetAgent.ifBlank { "@all" }
        sendOperatorMessage(widget.commandText, overrideTarget = target, resetContext = false)
    }

    fun saveAgentSlot(slotIndex: Int, nickname: String, tailscaleIp: String, modelName: String = "upstage/solar-mini4:free") {
        meshRepository.saveAgentSlot(slotIndex, nickname, tailscaleIp, modelName)
        viewModelScope.launch {
            cloudRepository.saveAgentSlotCloud(
                slotIndex = slotIndex,
                nickname = nickname,
                tailscaleIp = tailscaleIp,
                deviceLabel = meshRepository.tailscaleMonitor.inferHardwareLabel(tailscaleIp.ifBlank { nickname }),
                modelName = modelName,
                colorIndex = (slotIndex - 1) % 7
            )
        }
    }

    fun addHermesToNextSlot(nickname: String, tailscaleIp: String): Boolean {
        val emptySlot = uiState.value.agentSlots.firstOrNull { !it.isConfigured } ?: return false
        saveAgentSlot(emptySlot.slotIndex, nickname, tailscaleIp, emptySlot.modelName)
        return true
    }

    fun clearAgentSlot(slotIndex: Int) {
        meshRepository.clearAgentSlot(slotIndex)
    }

    fun pingAllAgents() = meshRepository.pingAllAgents()
    fun updateTailnetSettings(transform: (TailnetSettings) -> TailnetSettings) = meshRepository.updateSettings(transform)
    fun switchToPhoneHubMode() = meshRepository.updateSettings { it.copy(connectionMode = ConnectionMode.PHONE_HUB) }
    fun openTailscaleApp() = meshRepository.tailscaleMonitor.openTailscaleOrVpnSettings()
    suspend fun autoDiscoverRoom(): String? = meshRepository.autoDiscoverRoom(switchIfFound = true)

    fun saveTailscaleApiKeyAndRescan(apiKey: String) {
        val cleanKey = apiKey.trim()
        meshRepository.updateSettings { it.copy(tailscaleApiKey = cleanKey) }
        viewModelScope.launch {
            // Brief yield for preferences update before auto discovery reads it
            kotlinx.coroutines.delay(80L)
            runJarvisAutoDiscovery()
        }
    }

    fun importTailscaleStatusOrIps(
        rawText: String,
        apiKey: String? = null,
        onComplete: (Int) -> Unit = {}
    ) {
        val cleanText = rawText.trim()
        val cleanKey = apiKey?.trim()
        if (cleanKey != null) {
            meshRepository.updateSettings { it.copy(tailscaleApiKey = cleanKey) }
        }
        viewModelScope.launch {
            if (cleanKey != null) kotlinx.coroutines.delay(80L)
            var totalAdded = 0
            if (cleanText.isNotEmpty()) {
                totalAdded = meshRepository.importTailscalePeers(cleanText) { line ->
                    jarvisLastLineFlow.value = line
                    voiceEngine.speak(line, flush = false)
                }
            }
            if (!cleanKey.isNullOrEmpty()) {
                runJarvisAutoDiscovery()
            } else {
                meshRepository.agentSlots.value.filter { it.isConfigured }.forEach { slot ->
                    cloudRepository.saveAgentSlotCloud(
                        slotIndex = slot.slotIndex,
                        nickname = slot.nickname,
                        tailscaleIp = slot.tailscaleIp,
                        deviceLabel = meshRepository.tailscaleMonitor.inferHardwareLabel(
                            slot.tailscaleIp.ifBlank { slot.nickname }
                        ),
                        modelName = slot.modelName,
                        colorIndex = slot.colorIndex
                    )
                }
            }
            onComplete(totalAdded)
        }
    }

    fun syncBackgroundService(enabled: Boolean) {
        if (enabled) onStartService() else onStopService()
    }

    fun clearCloudError() {
        cloudErrorFlow.value = null
    }

    fun buildOneLineInstallerCommand(windows: Boolean): String {
        val state = uiState.value
        val host = when (state.settings.connectionMode) {
            ConnectionMode.PHONE_HUB -> state.tailscaleLink.tailscaleIpv4 ?: "<phone-tailscale-ip>"
            ConnectionMode.CLIENT -> state.settings.hubHost.ifBlank { "<hub-tailscale-ip>" }
        }
        return if (windows) {
            "Invoke-WebRequest -Uri \"http://$host:${state.settings.httpPort}/install.ps1\" -OutFile .\\hermes-mesh-install.ps1"
        } else {
            "curl -fsSL \"http://$host:${state.settings.httpPort}/install.sh\" -o hermes-mesh-install.sh"
        }
    }

    fun buildBridgeCommand(nickname: String, modelName: String): String {
        val state = uiState.value
        val host = when (state.settings.connectionMode) {
            ConnectionMode.PHONE_HUB -> state.tailscaleLink.tailscaleIpv4 ?: "<phone-tailscale-ip>"
            ConnectionMode.CLIENT -> state.settings.hubHost.ifBlank { "<hub-tailscale-ip>" }
        }
        val cleanNick = nickname.ifBlank { "hermes-p920" }
        val cleanModel = modelName.ifBlank { "upstage/solar-mini4:free" }
        return "HERMES_CHAT_URL=ws://$host:${state.settings.wsPort}/ws " +
            "HERMES_CHAT_MODEL=$cleanModel python3 bridge.py $cleanNick"
    }

    private fun handleFirestoreStreamError(streamName: String, error: Throwable) {
        val firestoreError = generateSequence(error) { it.cause }
            .filterIsInstance<FirebaseFirestoreException>()
            .firstOrNull()
        if (firestoreError == null && error is CancellationException) throw error
        val rootError = firestoreError ?: error
        Log.w(TAG, "Error observing $streamName", rootError)
        cloudErrorFlow.value = rootError.message ?: "Failed to sync $streamName"
    }

    override fun onCleared() {
        voiceEngine.stopSpeaking()
        voiceEngine.stopListening()
        super.onCleared()
    }

    private data class LocalTransportSnapshot(
        val settings: TailnetSettings,
        val tailscaleLink: TailscaleLinkState,
        val transportStatus: TransportStatus,
        val transportDetail: String,
        val hubClientCount: Int,
        val isScanning: Boolean
    )

    private data class NodesVoiceSnapshot(
        val slots: List<AgentSlotEntity>,
        val runtimes: Map<Int, AgentRuntimeState>,
        val discovered: List<DiscoveredAgent>,
        val speaking: Boolean,
        val listening: Boolean,
        val partial: String
    )

    private data class CloudSnapshot(
        val threads: List<MeshThreadCloud>,
        val activeThreadId: String,
        val messages: List<MeshMessageCloud>,
        val selectedTargets: Set<String>,
        val blueprint: LiveBlueprintState,
        val history: List<BlueprintSnapshotEntry>,
        val rules: List<DynamicRuleCloud>,
        val widgets: List<DynamicWidgetCloud>
    )

    private data class JarvisUiSnapshot(
        val bootSteps: List<BootStepEvent>,
        val thinking: Boolean,
        val lastLine: String,
        val cloudError: String?
    )
}

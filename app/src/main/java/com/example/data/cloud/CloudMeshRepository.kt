package com.example.data.cloud

import android.content.Context
import com.example.R
import com.example.model.LiveBlueprintState
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.auth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.snapshots
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.tasks.await

class CloudMeshRepository(
    private val db: FirebaseFirestore,
    private val auth: FirebaseAuth = Firebase.auth
) {
    constructor(context: Context) : this(
        FirebaseFirestore.getInstance(
            context.applicationContext.getString(R.string.firestore_database_id)
        )
    )

    private fun requireUserId(): String =
        auth.currentUser?.uid
            ?: throw IllegalStateException("User must be signed in with Google before accessing Firestore.")

    fun observeUserProfile(userId: String): Flow<UserProfileCloud?> = flow {
        if (userId.isBlank()) return@flow
        val path = "users/$userId"
        emitAll(
            db.collection("users").document(userId)
                .snapshots()
                .map { snap -> snap.toObject(UserProfileCloud::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE) }
                .catch { error -> handleStreamError(error, OperationType.GET, path, userId) }
        )
    }

    suspend fun saveUserProfile(
        operatorName: String,
        voiceEnabled: Boolean,
        jarvisAutoBoot: Boolean
    ): Result<Unit> {
        var docPath = "users/unauthenticated"
        return try {
            val uid = requireUserId()
            val cleanName = operatorName.trim().ifBlank { "Josh" }.take(32)
            val docRef = db.collection("users").document(uid)
            docPath = docRef.path
            val existing = docRef.get().await()
            if (existing.exists()) {
                docRef.update(
                    mapOf(
                        "operatorName" to cleanName,
                        "voiceEnabled" to voiceEnabled,
                        "jarvisAutoBoot" to jarvisAutoBoot,
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            } else {
                docRef.set(
                    mapOf(
                        "userId" to uid,
                        "operatorName" to cleanName,
                        "voiceEnabled" to voiceEnabled,
                        "jarvisAutoBoot" to jarvisAutoBoot,
                        "createdAt" to FieldValue.serverTimestamp(),
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, docPath)
            Result.failure(e)
        }
    }

    fun observeThreads(userId: String): Flow<List<MeshThreadCloud>> = flow {
        if (userId.isBlank()) return@flow
        val path = "users/$userId/threads"
        emitAll(
            db.collection("users").document(userId).collection("threads")
                .orderBy("updatedAt", Query.Direction.DESCENDING)
                .snapshots()
                .map { snap ->
                    snap.toObjects(MeshThreadCloud::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                }
                .catch { error -> handleStreamError(error, OperationType.LIST, path, userId) }
        )
    }

    suspend fun upsertThread(
        threadId: String,
        title: String,
        mode: String,
        participants: List<String>,
        autoRelayTurns: Int,
        paused: Boolean
    ): Result<Unit> {
        var docPath = "users/unauthenticated/threads/$threadId"
        return try {
            val uid = requireUserId()
            val cleanId = sanitizeId(threadId)
            val cleanTitle = title.trim().ifBlank { "Conversation" }.take(80)
            val cleanMode = if (mode in ALLOWED_THREAD_MODES) mode else "ALL_HANDS"
            val cleanParticipants = participants.map { it.trim().take(32) }.filter { it.isNotEmpty() }.take(8)
            val cleanTurns = autoRelayTurns.coerceIn(0, 10)

            val docRef = db.collection("users").document(uid).collection("threads").document(cleanId)
            docPath = docRef.path
            val existing = docRef.get().await()
            if (existing.exists()) {
                docRef.update(
                    mapOf(
                        "title" to cleanTitle,
                        "mode" to cleanMode,
                        "participants" to cleanParticipants,
                        "autoRelayTurns" to cleanTurns,
                        "paused" to paused,
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            } else {
                docRef.set(
                    mapOf(
                        "userId" to uid,
                        "title" to cleanTitle,
                        "mode" to cleanMode,
                        "participants" to cleanParticipants,
                        "autoRelayTurns" to cleanTurns,
                        "paused" to paused,
                        "createdAt" to FieldValue.serverTimestamp(),
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, docPath)
            Result.failure(e)
        }
    }

    suspend fun updateThreadRelay(threadId: String, autoRelayTurns: Int, paused: Boolean): Result<Unit> {
        var docPath = "users/unauthenticated/threads/$threadId"
        return try {
            val uid = requireUserId()
            val cleanId = sanitizeId(threadId)
            val docRef = db.collection("users").document(uid).collection("threads").document(cleanId)
            docPath = docRef.path
            docRef.update(
                mapOf(
                    "autoRelayTurns" to autoRelayTurns.coerceIn(0, 10),
                    "paused" to paused,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            ).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, docPath)
            Result.failure(e)
        }
    }

    suspend fun deleteThread(threadId: String): Result<Unit> {
        var docPath = "users/unauthenticated/threads/$threadId"
        return try {
            val uid = requireUserId()
            val cleanId = sanitizeId(threadId)
            val threadRef = db.collection("users").document(uid).collection("threads").document(cleanId)
            docPath = threadRef.path
            // Firestore does not cascade-delete subcollections when a parent document is removed.
            // Drain the complete message collection in bounded batches before deleting the thread.
            val messagesRef = threadRef.collection("messages")
            while (true) {
                val page = messagesRef.limit(200).get().await()
                if (page.isEmpty) break

                val batch = db.batch()
                page.documents.forEach { document -> batch.delete(document.reference) }
                batch.commit().await()
            }
            threadRef.delete().await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, docPath)
            Result.failure(e)
        }
    }

    fun observeThreadMessages(userId: String, threadId: String): Flow<List<MeshMessageCloud>> = flow {
        if (userId.isBlank() || threadId.isBlank()) return@flow
        val cleanId = sanitizeId(threadId)
        val path = "users/$userId/threads/$cleanId/messages"
        emitAll(
            db.collection("users").document(userId)
                .collection("threads").document(cleanId)
                .collection("messages")
                .orderBy("timestampMs", Query.Direction.ASCENDING)
                .limitToLast(200)
                .snapshots()
                .map { snap ->
                    snap.toObjects(MeshMessageCloud::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                }
                .catch { error -> handleStreamError(error, OperationType.LIST, path, userId) }
        )
    }

    suspend fun addMessageToThread(
        threadId: String,
        messageId: String,
        sender: String,
        target: String,
        body: String,
        messageType: String,
        fromMe: Boolean,
        timestampMs: Long
    ): Result<Unit> {
        var docPath = "users/unauthenticated/threads/$threadId/messages/$messageId"
        return try {
            val uid = requireUserId()
            val cleanThreadId = sanitizeId(threadId)
            val cleanMsgId = sanitizeId(messageId)
            val cleanSender = sender.trim().ifBlank { "system" }.take(64)
            val cleanTarget = target.trim().ifBlank { "@all" }.take(128)
            val cleanBody = body.trim().ifBlank { " " }.take(16000)
            val cleanType = if (messageType in ALLOWED_MESSAGE_TYPES) messageType else "CHAT"

            val threadRef = db.collection("users").document(uid).collection("threads").document(cleanThreadId)
            val msgRef = threadRef.collection("messages").document(cleanMsgId)
            docPath = msgRef.path

            msgRef.set(
                mapOf(
                    "userId" to uid,
                    "threadId" to cleanThreadId,
                    "sender" to cleanSender,
                    "target" to cleanTarget,
                    "body" to cleanBody,
                    "messageType" to cleanType,
                    "fromMe" to fromMe,
                    "timestampMs" to timestampMs.coerceAtLeast(0L),
                    "createdAt" to FieldValue.serverTimestamp()
                )
            ).await()
            runCatching {
                threadRef.update("updatedAt", FieldValue.serverTimestamp()).await()
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, docPath)
            Result.failure(e)
        }
    }

    fun observeActiveBlueprint(userId: String): Flow<AppBlueprintCloud?> = flow {
        if (userId.isBlank()) return@flow
        val path = "users/$userId/blueprints/active"
        emitAll(
            db.collection("users").document(userId)
                .collection("blueprints").document("active")
                .snapshots()
                .map { snap -> snap.toObject(AppBlueprintCloud::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE) }
                .catch { error -> handleStreamError(error, OperationType.GET, path, userId) }
        )
    }

    suspend fun saveBlueprint(blueprint: LiveBlueprintState): Result<Unit> {
        var docPath = "users/unauthenticated/blueprints/active"
        return try {
            val uid = requireUserId()
            val docRef = db.collection("users").document(uid).collection("blueprints").document("active")
            docPath = docRef.path
            val cleanTabs = blueprint.tabOrder.filter { it.isNotBlank() }.take(4).ifEmpty { listOf("MESH", "NODES", "FORGE") }
            val existing = docRef.get().await()
            if (existing.exists()) {
                docRef.update(
                    mapOf(
                        "themeName" to blueprint.themeName.trim().ifBlank { "Custom" }.take(64),
                        "primaryHex" to sanitizeHex(blueprint.primaryHex, "#7AA2F7"),
                        "backgroundHex" to sanitizeHex(blueprint.backgroundHex, "#0F0F14"),
                        "surfaceHex" to sanitizeHex(blueprint.surfaceHex, "#1A1A24"),
                        "accentHex" to sanitizeHex(blueprint.accentHex, "#73DACA"),
                        "layoutDensity" to blueprint.layoutDensity.name,
                        "cornerRadiusDp" to blueprint.cornerRadiusDp.coerceIn(0, 32),
                        "fontScale" to blueprint.fontScale.toDouble().coerceIn(0.8, 1.5),
                        "tabOrder" to cleanTabs,
                        "showTelemetryBar" to blueprint.showTelemetryBar,
                        "showJarvisOrb" to blueprint.showJarvisOrb,
                        "jarvisPersona" to blueprint.jarvisPersona.trim().ifBlank { LiveBlueprintState().jarvisPersona }.take(1200),
                        "jarvisVoiceRate" to blueprint.jarvisVoiceRate.toDouble().coerceIn(0.5, 2.0),
                        "jarvisVoicePitch" to blueprint.jarvisVoicePitch.toDouble().coerceIn(0.5, 2.0),
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            } else {
                docRef.set(
                    mapOf(
                        "userId" to uid,
                        "themeName" to blueprint.themeName.trim().ifBlank { "Obsidian Jarvis" }.take(64),
                        "primaryHex" to sanitizeHex(blueprint.primaryHex, "#7AA2F7"),
                        "backgroundHex" to sanitizeHex(blueprint.backgroundHex, "#0F0F14"),
                        "surfaceHex" to sanitizeHex(blueprint.surfaceHex, "#1A1A24"),
                        "accentHex" to sanitizeHex(blueprint.accentHex, "#73DACA"),
                        "layoutDensity" to blueprint.layoutDensity.name,
                        "cornerRadiusDp" to blueprint.cornerRadiusDp.coerceIn(0, 32),
                        "fontScale" to blueprint.fontScale.toDouble().coerceIn(0.8, 1.5),
                        "tabOrder" to cleanTabs,
                        "showTelemetryBar" to blueprint.showTelemetryBar,
                        "showJarvisOrb" to blueprint.showJarvisOrb,
                        "jarvisPersona" to blueprint.jarvisPersona.trim().ifBlank { LiveBlueprintState().jarvisPersona }.take(1200),
                        "jarvisVoiceRate" to blueprint.jarvisVoiceRate.toDouble().coerceIn(0.5, 2.0),
                        "jarvisVoicePitch" to blueprint.jarvisVoicePitch.toDouble().coerceIn(0.5, 2.0),
                        "createdAt" to FieldValue.serverTimestamp(),
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, docPath)
            Result.failure(e)
        }
    }

    fun observeRules(userId: String): Flow<List<DynamicRuleCloud>> = flow {
        if (userId.isBlank()) return@flow
        val path = "users/$userId/rules"
        emitAll(
            db.collection("users").document(userId).collection("rules")
                .snapshots()
                .map { snap -> snap.toObjects(DynamicRuleCloud::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE) }
                .catch { error -> handleStreamError(error, OperationType.LIST, path, userId) }
        )
    }

    suspend fun saveRule(
        ruleId: String,
        name: String,
        triggerType: String,
        triggerFilter: String,
        actionType: String,
        actionTarget: String,
        actionPayload: String,
        enabled: Boolean
    ): Result<Unit> {
        var docPath = "users/unauthenticated/rules/$ruleId"
        return try {
            val uid = requireUserId()
            val cleanId = sanitizeId(ruleId)
            val docRef = db.collection("users").document(uid).collection("rules").document(cleanId)
            docPath = docRef.path
            val validationError = AutomationRulePolicy.validationError(
                triggerType = triggerType,
                triggerFilter = triggerFilter,
                actionType = actionType,
                enabled = enabled
            )
            if (validationError != null) {
                return Result.failure(IllegalArgumentException(validationError))
            }
            val cleanTrigger = triggerType
            val cleanAction = actionType
            val existing = docRef.get().await()
            if (existing.exists()) {
                docRef.update(
                    mapOf(
                        "name" to name.trim().ifBlank { "Rule" }.take(64),
                        "triggerType" to cleanTrigger,
                        "triggerFilter" to triggerFilter.trim().take(128),
                        "actionType" to cleanAction,
                        "actionTarget" to actionTarget.trim().take(64),
                        "actionPayload" to actionPayload.trim().take(1000),
                        "enabled" to enabled,
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            } else {
                docRef.set(
                    mapOf(
                        "userId" to uid,
                        "name" to name.trim().ifBlank { "Rule" }.take(64),
                        "triggerType" to cleanTrigger,
                        "triggerFilter" to triggerFilter.trim().take(128),
                        "actionType" to cleanAction,
                        "actionTarget" to actionTarget.trim().take(64),
                        "actionPayload" to actionPayload.trim().take(1000),
                        "enabled" to enabled,
                        "createdAt" to FieldValue.serverTimestamp(),
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, docPath)
            Result.failure(e)
        }
    }

    suspend fun deleteRule(ruleId: String): Result<Unit> {
        var docPath = "users/unauthenticated/rules/$ruleId"
        return try {
            val uid = requireUserId()
            val docRef = db.collection("users").document(uid).collection("rules").document(sanitizeId(ruleId))
            docPath = docRef.path
            docRef.delete().await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, docPath)
            Result.failure(e)
        }
    }

    fun observeWidgets(userId: String): Flow<List<DynamicWidgetCloud>> = flow {
        if (userId.isBlank()) return@flow
        val path = "users/$userId/widgets"
        emitAll(
            db.collection("users").document(userId).collection("widgets")
                .orderBy("orderIndex", Query.Direction.ASCENDING)
                .snapshots()
                .map { snap -> snap.toObjects(DynamicWidgetCloud::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE) }
                .catch { error -> handleStreamError(error, OperationType.LIST, path, userId) }
        )
    }

    suspend fun saveWidget(
        widgetId: String,
        title: String,
        widgetType: String,
        targetAgent: String,
        commandText: String,
        accentHex: String,
        orderIndex: Int
    ): Result<Unit> {
        var docPath = "users/unauthenticated/widgets/$widgetId"
        return try {
            val uid = requireUserId()
            val cleanId = sanitizeId(widgetId)
            val docRef = db.collection("users").document(uid).collection("widgets").document(cleanId)
            docPath = docRef.path
            val cleanType = if (widgetType in ALLOWED_WIDGET_TYPES) widgetType else "QUICK_PROMPT"
            val existing = docRef.get().await()
            if (existing.exists()) {
                docRef.update(
                    mapOf(
                        "title" to title.trim().ifBlank { "Widget" }.take(48),
                        "widgetType" to cleanType,
                        "targetAgent" to targetAgent.trim().ifBlank { "@all" }.take(64),
                        "commandText" to commandText.trim().take(500),
                        "accentHex" to sanitizeHex(accentHex, "#7AA2F7"),
                        "orderIndex" to orderIndex.coerceIn(0, 50),
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            } else {
                docRef.set(
                    mapOf(
                        "userId" to uid,
                        "title" to title.trim().ifBlank { "Widget" }.take(48),
                        "widgetType" to cleanType,
                        "targetAgent" to targetAgent.trim().ifBlank { "@all" }.take(64),
                        "commandText" to commandText.trim().take(500),
                        "accentHex" to sanitizeHex(accentHex, "#7AA2F7"),
                        "orderIndex" to orderIndex.coerceIn(0, 50),
                        "createdAt" to FieldValue.serverTimestamp(),
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, docPath)
            Result.failure(e)
        }
    }

    suspend fun deleteWidget(widgetId: String): Result<Unit> {
        var docPath = "users/unauthenticated/widgets/$widgetId"
        return try {
            val uid = requireUserId()
            val docRef = db.collection("users").document(uid).collection("widgets").document(sanitizeId(widgetId))
            docPath = docRef.path
            docRef.delete().await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, docPath)
            Result.failure(e)
        }
    }

    suspend fun saveAgentSlotCloud(
        slotIndex: Int,
        nickname: String,
        tailscaleIp: String,
        deviceLabel: String,
        modelName: String,
        colorIndex: Int
    ): Result<Unit> {
        val cleanSlot = slotIndex.coerceIn(1, 7)
        val docId = "slot_$cleanSlot"
        var docPath = "users/unauthenticated/agents/$docId"
        return try {
            val uid = requireUserId()
            val docRef = db.collection("users").document(uid).collection("agents").document(docId)
            docPath = docRef.path
            val existing = docRef.get().await()
            if (existing.exists()) {
                docRef.update(
                    mapOf(
                        "nickname" to nickname.trim().take(32),
                        "tailscaleIp" to tailscaleIp.trim().take(128),
                        "deviceLabel" to deviceLabel.trim().take(64),
                        "modelName" to modelName.trim().ifBlank { "upstage/solar-mini4:free" }.take(128),
                        "colorIndex" to colorIndex.coerceIn(0, 6),
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            } else {
                docRef.set(
                    mapOf(
                        "userId" to uid,
                        "slotIndex" to cleanSlot,
                        "nickname" to nickname.trim().take(32),
                        "tailscaleIp" to tailscaleIp.trim().take(128),
                        "deviceLabel" to deviceLabel.trim().take(64),
                        "modelName" to modelName.trim().ifBlank { "upstage/solar-mini4:free" }.take(128),
                        "colorIndex" to colorIndex.coerceIn(0, 6),
                        "createdAt" to FieldValue.serverTimestamp(),
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, docPath)
            Result.failure(e)
        }
    }

    fun observeAgentSlotsCloud(userId: String): Flow<List<AgentSlotCloud>> = flow {
        if (userId.isBlank()) return@flow
        val path = "users/$userId/agents"
        emitAll(
            db.collection("users").document(userId).collection("agents")
                .snapshots()
                .map { snap -> snap.toObjects(AgentSlotCloud::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE) }
                .catch { error -> handleStreamError(error, OperationType.LIST, path, userId) }
        )
    }

    private fun handleStreamError(
        error: Throwable,
        operationType: OperationType,
        path: String,
        uid: String
    ) {
        val firestoreError = generateSequence(error) { it.cause }
            .filterIsInstance<FirebaseFirestoreException>()
            .firstOrNull()
        if (firestoreError == null && error is CancellationException) throw error
        val exceptionToLog = firestoreError ?: (error as? Exception)
        if (exceptionToLog != null && auth.currentUser?.uid == uid) {
            handleFirestoreError(exceptionToLog, operationType, path)
        }
        throw error
    }

    private fun sanitizeId(raw: String): String {
        val cleaned = raw.replace(Regex("[^a-zA-Z0-9_\\-]"), "_").take(120)
        return cleaned.ifBlank { "item_${System.currentTimeMillis()}" }
    }

    private fun sanitizeHex(raw: String, fallback: String): String {
        val trimmed = raw.trim()
        return if (Regex("^#[0-9a-fA-F]{6,8}$").matches(trimmed)) trimmed else fallback
    }

    companion object {
        private val ALLOWED_THREAD_MODES = setOf("ALL_HANDS", "MULTI_SELECT", "AGENT_DM", "JARVIS")
        private val ALLOWED_MESSAGE_TYPES = setOf("CHAT", "REPLY", "JARVIS", "SYSTEM", "AGENT_DM")
        private val ALLOWED_WIDGET_TYPES = setOf("QUICK_PROMPT", "STATUS_BANNER", "TELEMETRY_CARD", "MACRO_BUTTON")
    }
}

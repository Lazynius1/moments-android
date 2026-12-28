package com.moments.android.views.messaging.services

import com.moments.android.services.messaging.messagingThread
import com.moments.android.services.messaging.messagingMessages
import com.moments.android.services.messaging.applyingHistoryCutoff
import android.net.Uri
import com.google.firebase.Timestamp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FieldPath
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Query
import com.moments.android.MomentsApplication
import com.moments.android.views.messaging.core.ChatMediaPurpose
import com.moments.android.views.messaging.core.Conversation
import com.moments.android.views.messaging.core.ConversationLastMessageReaction
import com.moments.android.views.messaging.core.MessageHistoryCutoff
import com.moments.android.views.messaging.core.EnhancedMessage
import com.moments.android.models.MediaMessagePayload
import com.moments.android.views.messaging.core.MessageStatus
import com.moments.android.views.messaging.core.MessageSyncCursor
import com.moments.android.views.messaging.core.MessageType
import com.moments.android.models.StickerData
import com.moments.android.models.StoryTextOverlayMetadata
import com.moments.android.models.WrappedConversationKey
import com.moments.android.models.cache.CachedAction
import com.moments.android.models.encode
import com.moments.android.views.messaging.core.sanitizedConversationPreview
import com.moments.android.views.messaging.core.sharedStoryConversationPreview
import com.moments.android.models.toMap
import com.moments.android.services.cache.UserCacheService
import com.moments.android.services.firestore.FirestoreService
import com.moments.android.services.firestore.fetchUserProfile
import com.moments.android.services.firestore.shouldQueueFirestoreOutbox
import com.moments.android.services.incognito.IncognitoModeService
import com.moments.android.services.messaging.ChatCacheStore
import com.moments.android.services.messaging.EncryptionService
import com.moments.android.services.messaging.DirectMessageRoute
import com.moments.android.services.messaging.MessageRequestService
import com.moments.android.services.messaging.LocalFirstMessagingSettings
import com.moments.android.services.messaging.VanishMessageTimer
import com.moments.android.services.persistence.LocalPersistenceService
import com.moments.android.views.messaging.models.ChatLocationPayload
import com.moments.android.views.messaging.models.LiveLocationDuration
import com.moments.android.views.shared.ChatPreviewPrivacy
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.Date
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

data class SharedGalleryMediaPage(
    val messages: List<EnhancedMessage>,
    val nextCursor: MessageSyncCursor?,
    val hasMore: Boolean,
)

/**
 * Port core de `ChatService.swift` (por trozos).
 * Trozo 1: Properties + Listeners Management.
 */
object ChatService {

    class NotPortedYet(message: String) : Exception(message)

    /** ≡ `sendAckTimeoutNanos` (15s). */
    const val SEND_ACK_TIMEOUT_MS = 15_000L

    /** ≡ `typingTimeout` (3s) — se usa al portar start/stop typing. */
    const val TYPING_TIMEOUT_MS = 3_000L
    private const val TYPING_REFRESH_MS = 5_000L

    private val db get() = FirebaseFirestore.getInstance()
    internal val firestore get() = db
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val encryptedMediaResolver = ChatEncryptedMediaResolver

    /**
     * ≡ `Notification.Name("MessageStatusUpdated")` — [ChatViewModel] escucha y actualiza la UI.
     */
    data class MessageStatusUpdate(
        val conversationId: String,
        val messageId: String,
        val status: MessageStatus,
    )

    private val _messageStatusUpdates =
        MutableSharedFlow<MessageStatusUpdate>(extraBufferCapacity = 64)
    val messageStatusUpdates: SharedFlow<MessageStatusUpdate> =
        _messageStatusUpdates.asSharedFlow()

    /**
     * ≡ `activeListeners` iOS — claves:
     * - `{conversationId}` mensajes
     * - `typing_{id}` · `conversation_prefs_{id}` · `reactions_{id}` · `buzz_{id}` · `conversations_{uid}`
     * Reacciones/buzz siguen en sus archivos `+*` pero `removeListener` los limpia igual.
     */
    private val activeListeners =
        mutableMapOf<String, com.google.firebase.firestore.ListenerRegistration>()
    private val listenerGenerations = mutableMapOf<String, Int>()

    /** Consumidor serializado (canal CONFLATED) del listener de mensajes por conversación. */
    private val messageListenerJobs = ConcurrentHashMap<String, Job>()

    /**
     * Ventana del último snapshot `limitToLast` del chat abierto. Sirve para distinguir un mensaje
     * borrado de uno que solo salió por arriba de la ventana.
     */
    data class MessagesSnapshotWindow(
        val documentCount: Int,
        val limit: Int,
        val oldestTimestamp: Date?,
    ) {
        /** Ventana no llena → todo lo que desaparece se ha borrado de verdad. */
        val isFull: Boolean get() = documentCount >= limit
    }

    /** Ids ya marcados como entregados en este proceso (evita reescribir en cada snapshot). */
    private val deliveredRequestedIds = ConcurrentHashMap.newKeySet<String>()
    private const val FIRESTORE_BATCH_LIMIT = 500

    private val _typingUsers = MutableStateFlow<Map<String, Set<String>>>(emptyMap())
    val typingUsers: StateFlow<Map<String, Set<String>>> = _typingUsers.asStateFlow()

    /** ≡ `conversationCutoffs` — poblado en `fetchConversations`. */
    private val conversationCutoffs = ConcurrentHashMap<String, Date>()
    private val conversationJoinCutoffs = ConcurrentHashMap<String, Date>()

    /** ≡ `archivedConversationIds` — poblado en `fetchConversations`. */
    @Volatile
    private var archivedConversationIds: Set<String> = emptySet()

    /** Registro legacy + clave en `activeListeners` (`conversations_{uid}`). */
    private var groupConversationsListener: com.google.firebase.firestore.ListenerRegistration? = null
    private var conversationsListener: com.google.firebase.firestore.ListenerRegistration? = null
    private var inboxUserId: String? = null
    private var inboxOnUpdate: ((Result<List<Conversation>>) -> Unit)? = null
    private var lastPublishedInbox: List<Conversation>? = null
    /** Último inbox publicado, para pantallas que no son dueñas del listener (p. ej. «Enviar a…»). */
    private val _publishedInbox = MutableStateFlow<List<Conversation>?>(null)
    val publishedInbox: StateFlow<List<Conversation>?> = _publishedInbox.asStateFlow()
    private var hasDirectInbox = false
    private var hasGroupInbox = false
    private var directInbox = emptyList<Conversation>()
    private var groupInbox = emptyList<Conversation>()
    private var inboxGeneration = 0
    private var groupInboxRevision = 0

    /** ≡ `ChatService.MessageHistoryPage`. */
    data class MessageHistoryPage(
        val messages: List<EnhancedMessage>,
        /** Cursor del último doc examinado (aunque se filtre en UI). */
        val nextCursor: MessageSyncCursor?,
        /** Con docs Firestore, no con mensajes visibles tras filtrar. */
        val hasMore: Boolean,
    )

    data class LiveLocationStatus(
        val exists: Boolean,
        val senderId: String?,
        val isStopped: Boolean,
        val expiresAt: Date?,
    )

    // MARK: - Listener generations (≡ iOS)

    fun beginListenerGeneration(key: String): Int {
        bumpListenerGeneration(key)
        return listenerGeneration(key)
    }

    fun isCurrentListenerGeneration(generation: Int, key: String): Boolean =
        listenerGeneration(key) == generation

    private fun bumpListenerGeneration(key: String) {
        listenerGenerations[key] = (listenerGenerations[key] ?: 0) + 1
    }

    private fun listenerGeneration(key: String): Int = listenerGenerations[key] ?: 0

    private fun typingListenerKey(conversationId: String) = "typing_$conversationId"
    private fun prefsListenerKey(conversationId: String) = "conversation_prefs_$conversationId"

    suspend fun preloadEncryption(conversationId: String) {
        EncryptionService.preloadConversationKeys(listOf(conversationId))
    }

    suspend fun fetchRecentMessages(
        conversationId: String,
        limit: Int = 300,
        cutoffDate: Date? = null,
    ): Result<List<EnhancedMessage>> = runCatching {
        preloadEncryption(conversationId)
        val snapshot = db.messagingThread(conversationId)
            .messagingMessages
            .applyingHistoryCutoff(resolvedHistoryCutoff(conversationId, cutoffDate))
            .orderBy("timestamp", Query.Direction.ASCENDING)
            .limitToLast(limit.toLong())
            .get()
            .await()
        handleMessagesSnapshot(
            documents = snapshot.documents,
            error = null,
            conversationId = conversationId,
            cutoffDate = cutoffDate,
        ).getOrThrow()
    }

    /** Media compartido del hilo (fotos/vídeos) para Conversation Settings. */
    suspend fun fetchSharedGalleryMedia(
        conversationId: String,
        limit: Int = 30,
        before: MessageSyncCursor? = null,
    ): Result<SharedGalleryMediaPage> = runCatching {
        preloadEncryption(conversationId)
        var query = db.messagingThread(conversationId)
            .messagingMessages
            .whereIn("type", listOf(MessageType.IMAGE.raw, MessageType.VIDEO.raw))
            .orderBy("timestamp", Query.Direction.DESCENDING)
            .orderBy(FieldPath.documentId(), Query.Direction.DESCENDING)
            .limit(limit.toLong())
        if (before != null) {
            query = query.startAfter(Timestamp(before.timestamp), before.messageId)
        }
        val snapshot = query.get().await()
        val messages = handleMessagesSnapshot(
            documents = snapshot.documents,
            error = null,
            conversationId = conversationId,
            cutoffDate = null,
            hydrateReactions = false,
        ).getOrThrow()
        val nextCursor = snapshot.documents.lastOrNull()?.let { document ->
            val timestamp = document.getTimestamp("timestamp")?.toDate() ?: return@let null
            MessageSyncCursor(timestamp, document.id)
        }
        SharedGalleryMediaPage(
            messages = messages,
            nextCursor = nextCursor,
            hasMore = snapshot.documents.size == limit && nextCursor != null,
        )
    }

    suspend fun fetchMessagesAfter(
        conversationId: String,
        after: MessageSyncCursor,
        limit: Int = 50,
        cutoffDate: Date? = null,
    ): Result<List<EnhancedMessage>> = runCatching {
        preloadEncryption(conversationId)
        val collection = db.messagingThread(conversationId).messagingMessages
            .applyingHistoryCutoff(resolvedHistoryCutoff(conversationId, cutoffDate))
        val snapshot = if (after.messageId.isEmpty()) {
            collection
                .whereGreaterThan("timestamp", Timestamp(after.timestamp))
                .orderBy("timestamp", Query.Direction.ASCENDING)
                .orderBy(FieldPath.documentId(), Query.Direction.ASCENDING)
                .limit(limit.toLong())
                .get()
                .await()
        } else {
            collection
                .orderBy("timestamp", Query.Direction.ASCENDING)
                .orderBy(FieldPath.documentId(), Query.Direction.ASCENDING)
                .startAfter(Timestamp(after.timestamp), after.messageId)
                .limit(limit.toLong())
                .get()
                .await()
        }
        handleMessagesSnapshot(
            documents = snapshot.documents,
            error = null,
            conversationId = conversationId,
            cutoffDate = cutoffDate,
        ).getOrThrow()
            .filter { MessageSyncCursor(it.timestamp, it.id).isAfter(after) }
    }

    /** Página DESC con cursor del último doc. */
    suspend fun fetchOlderMessages(
        conversationId: String,
        before: MessageSyncCursor,
        cutoffDate: Date? = null,
        limit: Int = 25,
    ): Result<MessageHistoryPage> = runCatching {
        preloadEncryption(conversationId)
        val collection = db.messagingThread(conversationId).messagingMessages
            .applyingHistoryCutoff(resolvedHistoryCutoff(conversationId, cutoffDate))
        val beforeTs = Timestamp(before.timestamp)
        val snapshot = if (before.messageId.isEmpty()) {
            collection
                .whereLessThan("timestamp", beforeTs)
                .orderBy("timestamp", Query.Direction.DESCENDING)
                .limit(limit.toLong())
                .get(com.google.firebase.firestore.Source.SERVER)
                .await()
        } else {
            collection
                .orderBy("timestamp", Query.Direction.DESCENDING)
                .orderBy(FieldPath.documentId(), Query.Direction.DESCENDING)
                .startAfter(beforeTs, before.messageId)
                .limit(limit.toLong())
                .get(com.google.firebase.firestore.Source.SERVER)
                .await()
        }
        val nextCursor = snapshot.documents.lastOrNull()?.let { doc ->
            val ts = doc.getTimestamp("timestamp")?.toDate() ?: return@let null
            MessageSyncCursor(ts, doc.id)
        }
        val hasMore = snapshot.documents.size >= limit
        val messages = handleMessagesSnapshot(
            documents = snapshot.documents,
            error = null,
            conversationId = conversationId,
            cutoffDate = cutoffDate,
            hydrateReactions = false,
        ).getOrThrow()
        MessageHistoryPage(messages = messages, nextCursor = nextCursor, hasMore = hasMore)
    }

    /** Compat: mensajes anteriores (asc) — usa `fetchOlderMessages` y ordena. */
    suspend fun fetchMessagesBefore(
        conversationId: String,
        before: MessageSyncCursor,
        limit: Int,
        cutoffDate: Date? = null,
    ): Result<List<EnhancedMessage>> = fetchOlderMessages(conversationId, before, cutoffDate, limit)
        .map { page -> page.messages.sortedBy { it.timestamp } }

    suspend fun fetchMessage(
        conversationId: String,
        messageId: String,
    ): Result<EnhancedMessage?> = runCatching {
        preloadEncryption(conversationId)
        val document = db.messagingThread(conversationId)
            .messagingMessages.document(messageId).get().await()
        if (!document.exists()) return@runCatching null
        val data = document.data ?: return@runCatching null
        val currentUserId = FirebaseAuth.getInstance().currentUser?.uid
        @Suppress("UNCHECKED_CAST")
        val deletedFor = data["deletedFor"] as? List<*>
        if (currentUserId != null && deletedFor?.filterIsInstance<String>()?.contains(currentUserId) == true) {
            return@runCatching null
        }
        @Suppress("UNCHECKED_CAST")
        val vanishedFor = data["vanishedFor"] as? List<*>
        if (currentUserId != null && vanishedFor?.filterIsInstance<String>()?.contains(currentUserId) == true) {
            return@runCatching null
        }
        var message = buildEnhancedMessage(data, document.id, conversationId)
        val reactions = fetchReactionMap(conversationId, listOf(message.id))
        message = message.copy(
            reactions = mergeLegacyAndLiveReactions(message.reactions, reactions[message.id]),
        )
        message
    }

    /**
     * ≡ `handleMessagesSnapshot` — cutoff, local-first, reacciones, delivered.
     */
    private suspend fun handleMessagesSnapshot(
        documents: List<com.google.firebase.firestore.DocumentSnapshot>?,
        error: Throwable?,
        conversationId: String,
        cutoffDate: Date? = null,
        hydrateReactions: Boolean = true,
    ): Result<List<EnhancedMessage>> {
        if (error != null) return Result.failure(error)
        val docs = documents.orEmpty()
        if (docs.isEmpty()) return Result.success(emptyList())

        preloadEncryption(conversationId)

        val cutoffDateToUse = resolvedHistoryCutoff(conversationId, cutoffDate)?.exclusiveDate

        var messages: List<EnhancedMessage> = if (LocalFirstMessagingSettings.isEnabled) {
            val queryDocs = docs.filterIsInstance<com.google.firebase.firestore.QueryDocumentSnapshot>()
            if (queryDocs.size == docs.size) {
                buildMessagesFromSnapshotUsingLocalCache(queryDocs, conversationId, cutoffDateToUse)
            } else {
                buildMessagesWithoutLocalFirst(docs, conversationId, cutoffDateToUse)
            }
        } else {
            buildMessagesWithoutLocalFirst(docs, conversationId, cutoffDateToUse)
        }

        if (hydrateReactions && messages.isNotEmpty()) {
            val fetchedReactions = fetchReactionMap(conversationId, messages.map { it.id })
            messages = messages.map { message ->
                message.copy(
                    reactions = mergeLegacyAndLiveReactions(
                        message.reactions,
                        fetchedReactions[message.id],
                    ),
                )
            }
        }

        val currentUserId = FirebaseAuth.getInstance().currentUser?.uid
        if (currentUserId != null) {
            markMessagesAsDelivered(messages, conversationId, currentUserId)
        }
        return Result.success(messages)
    }

    private suspend fun buildMessagesWithoutLocalFirst(
        documents: List<com.google.firebase.firestore.DocumentSnapshot>,
        conversationId: String,
        cutoffDate: Date?,
    ): List<EnhancedMessage> {
        val currentUserId = FirebaseAuth.getInstance().currentUser?.uid
        val messages = mutableListOf<EnhancedMessage>()
        for (doc in documents) {
            val data = doc.data ?: continue
            @Suppress("UNCHECKED_CAST")
            val deletedFor = data["deletedFor"] as? List<*>
            if (currentUserId != null && deletedFor?.filterIsInstance<String>()?.contains(currentUserId) == true) {
                continue
            }
            @Suppress("UNCHECKED_CAST")
            val vanishedFor = data["vanishedFor"] as? List<*>
            if (currentUserId != null && vanishedFor?.filterIsInstance<String>()?.contains(currentUserId) == true) {
                continue
            }
            val msgTimestamp = (data["timestamp"] as? Timestamp)?.toDate()
            if (cutoffDate != null && msgTimestamp != null && !msgTimestamp.after(cutoffDate)) {
                continue
            }
            messages += buildEnhancedMessage(data, doc.id, conversationId)
        }
        return messages
    }

    /** Punto de corte en memoria (≡ `deletedAtCutoff(for:)`). */
    fun deletedAtCutoff(conversationId: String): Date? = conversationCutoffs[conversationId]

    fun joinedAtCutoff(conversationId: String): Date? = conversationJoinCutoffs[conversationId]

    fun rememberHistoryCutoffs(conversationId: String, deletedAt: Date?, joinedAt: Date?) {
        if (deletedAt != null) conversationCutoffs[conversationId] = deletedAt
        else conversationCutoffs.remove(conversationId)
        if (joinedAt != null) conversationJoinCutoffs[conversationId] = joinedAt
        else conversationJoinCutoffs.remove(conversationId)
    }

    fun resolvedHistoryCutoff(conversationId: String, cutoffDate: Date? = null): MessageHistoryCutoff? =
        MessageHistoryCutoff.combining(
            cutoffDate ?: conversationCutoffs[conversationId],
            conversationJoinCutoffs[conversationId],
        )

    /** ≡ `isConversationArchived` — set en memoria desde `fetchConversations`. */
    fun isConversationArchived(conversationId: String, userId: String = ""): Boolean =
        archivedConversationIds.contains(conversationId)

    /** Materializa un borrador exclusivamente mediante el coordinador autoritativo V2. */
    suspend fun materializeConversation(otherUserId: String, currentUserId: String): Result<String> = runCatching {
        require(otherUserId.isNotBlank() && currentUserId.isNotBlank())
        val coordinator = MessageRequestService()
        when (val route = coordinator.resolveRoute(otherUserId)) {
            is DirectMessageRoute.Conversation -> route.id
            is DirectMessageRoute.ConversationDraft ->
                coordinator.activateConversationDraft(otherUserId, route.threadId)
            is DirectMessageRoute.IncomingRequest ->
                coordinator.acceptIncomingThread(route.threadId).conversationId
            is DirectMessageRoute.OutgoingRequest -> throw MessageRequestRequiredException()
        }
    }

    /** Compat (reenvío): si no descifra devuelve la entrada tal cual. */
    suspend fun decryptMessageContent(content: String, conversationId: String): String =
        EncryptionService.decryptChatMessage(content, conversationId) ?: content

    /** `null` si no se puede descifrar: para previews/búsqueda, nunca mostrar ciphertext. */
    suspend fun decryptMessageContentOrNull(content: String, conversationId: String): String? =
        EncryptionService.decryptChatMessage(content, conversationId)

    // sendBuzz → ChatServiceBuzz.kt (≡ ChatService+Buzz.swift)

    /**
     * ≡ `listenToMessages(conversationId:cutoffDate:limit:replaceExisting:)`.
     */
    fun listenToMessages(
        conversationId: String,
        cutoffDate: Date? = null,
        limit: Int = 50,
        replaceExisting: Boolean = true,
        onSnapshotWindow: ((MessagesSnapshotWindow) -> Unit)? = null,
        onUpdate: (Result<List<EnhancedMessage>>) -> Unit,
    ) {
        if (conversationId.isBlank()) return
        if (!replaceExisting && activeListeners[conversationId] != null) return

        val generation = beginListenerGeneration(conversationId)
        activeListeners.remove(conversationId)?.remove()
        messageListenerJobs.remove(conversationId)?.cancel()

        fun attachListener() {
            if (!isCurrentListenerGeneration(generation, conversationId)) return
            // Snapshots en orden y sin solaparse: un único consumidor; CONFLATED descarta los
            // snapshots viejos si llega uno nuevo mientras se procesa el anterior.
            val snapshots = Channel<Pair<com.google.firebase.firestore.QuerySnapshot?, Throwable?>>(Channel.CONFLATED)
            messageListenerJobs.remove(conversationId)?.cancel()
            messageListenerJobs[conversationId] = scope.launch {
                for ((snapshot, error) in snapshots) {
                    if (!isCurrentListenerGeneration(generation, conversationId)) break
                    val documents = snapshot?.documents
                    val result = handleMessagesSnapshot(
                        documents = documents,
                        error = error,
                        conversationId = conversationId,
                        cutoffDate = cutoffDate,
                        // Con listener de reacciones activo no se consultan reacciones por snapshot.
                        hydrateReactions = !hasMessageReactionsListener(conversationId),
                    )
                    val window = if (error == null) {
                        MessagesSnapshotWindow(
                            documentCount = documents?.size ?: 0,
                            limit = limit,
                            oldestTimestamp = documents.orEmpty().mapNotNull {
                                it.getTimestamp(
                                    "timestamp",
                                    com.google.firebase.firestore.DocumentSnapshot.ServerTimestampBehavior.ESTIMATE,
                                )?.toDate()
                            }.minOrNull(),
                        )
                    } else null
                    withContext(Dispatchers.Main) {
                        if (!isCurrentListenerGeneration(generation, conversationId)) return@withContext
                        window?.let { onSnapshotWindow?.invoke(it) }
                        onUpdate(result)
                    }
                }
            }
            val listener = db.messagingThread(conversationId)
                .messagingMessages
                .applyingHistoryCutoff(resolvedHistoryCutoff(conversationId, cutoffDate))
                .orderBy("timestamp", Query.Direction.ASCENDING)
                .limitToLast(limit.toLong())
                .addSnapshotListener { snapshot, error ->
                    if (!isCurrentListenerGeneration(generation, conversationId)) return@addSnapshotListener
                    snapshots.trySend(snapshot to error)
                }
            activeListeners[conversationId] = listener
        }

        scope.launch {
            preloadEncryption(conversationId)
            if (!isCurrentListenerGeneration(generation, conversationId)) return@launch
            attachListener()
        }
    }

    fun removeMessagesListener(conversationId: String) {
        bumpListenerGeneration(conversationId)
        activeListeners.remove(conversationId)?.remove()
        messageListenerJobs.remove(conversationId)?.cancel()
    }

    fun listenToTypingIndicators(conversationId: String) {
        if (conversationId.isBlank()) return
        val key = typingListenerKey(conversationId)
        if (activeListeners[key] != null) return
        activeListeners[key] = db.messagingThread(conversationId)
            .collection("typing")
            .addSnapshotListener { snapshot, error ->
                if (error != null) return@addSnapshotListener
                val users = snapshot?.documents.orEmpty().map { it.id }.toSet()
                _typingUsers.value = _typingUsers.value + (conversationId to users)
            }
    }

    fun removeTypingListener(conversationId: String) {
        val key = typingListenerKey(conversationId)
        activeListeners.remove(key)?.remove()
        _typingUsers.value = _typingUsers.value - conversationId
    }

    fun listenToConversationPreferences(
        conversationId: String,
        onUpdate: (
            forwarding: Map<String, Boolean>,
            buzz: Map<String, Boolean>,
            vanishActive: Boolean,
            vanishTimer: VanishMessageTimer,
            enabledNoticeId: String?,
            disabledNoticeId: String?,
        ) -> Unit,
    ) {
        if (conversationId.isBlank()) return
        val key = prefsListenerKey(conversationId)
        if (activeListeners[key] != null) return
        val generation = beginListenerGeneration(key)
        activeListeners.remove(key)?.remove()
        activeListeners[key] = db.messagingThread(conversationId)
            .addSnapshotListener { snapshot, error ->
                if (!isCurrentListenerGeneration(generation, key)) return@addSnapshotListener
                if (error != null) return@addSnapshotListener
                val data = snapshot?.data.orEmpty()
                @Suppress("UNCHECKED_CAST")
                val forwarding = (data["forwardingPreferences"] as? Map<String, Boolean>).orEmpty()
                @Suppress("UNCHECKED_CAST")
                val buzz = (data["buzzPreferences"] as? Map<String, Boolean>).orEmpty()
                val active = data["vanishModeActive"] as? Boolean ?: false
                val timer = VanishMessageTimer.fromStored(data["vanishMessageTimer"] as? String)
                val enabledNoticeId = data["vanishSettingsNoticeMessageId"] as? String
                val disabledNoticeId = data["vanishDisabledNoticeMessageId"] as? String
                scope.launch(Dispatchers.Main) {
                    onUpdate(forwarding, buzz, active, timer, enabledNoticeId, disabledNoticeId)
                }
            }
    }

    fun removeConversationPreferencesListener(conversationId: String) {
        val key = prefsListenerKey(conversationId)
        bumpListenerGeneration(key)
        activeListeners.remove(key)?.remove()
    }

    suspend fun sendTextMessage(
        conversationId: String,
        senderId: String,
        content: String,
        replyTo: String? = null,
        messageId: String? = null,
        isVanishModeMessage: Boolean = false,
        vanishExpiresAt: Date? = null,
        mentionedUserIds: List<String>? = null,
        isRetry: Boolean = false,
    ): Result<EnhancedMessage> = runCatching {
        val encrypted = EncryptionService.encryptChatMessage(content, conversationId)
        val message = EnhancedMessage(
            id = messageId ?: UUID.randomUUID().toString(),
            conversationId = conversationId,
            senderId = senderId,
            type = MessageType.TEXT,
            content = encrypted,
            timestamp = Date(),
            status = MessageStatus.SENDING,
            replyTo = replyTo,
            isVanishModeMessage = isVanishModeMessage,
            vanishExpiresAt = vanishExpiresAt,
            mentionedUserIds = mentionedUserIds,
        )
        sendMessage(message, useServerTimestamp = true, isRetry = isRetry).getOrThrow()
    }

    /**
     * ≡ `sendMessage(_:useServerTimestamp:completion:)` —
     * offline → pending; ack timeout → pending + cola; fallo de red → pending + cola;
     * otro error de escritura → failed (solo local); éxito → sent + preview (sin bloquear).
     *
     * [isRetry]: reenvío de un id ya intentado (cola offline o "reintentar"). Primero se comprueba
     * en servidor si el mensaje ya existe (el SDK persiste el `set` de 1:1 aunque hubiera timeout);
     * si existe se retira de la cola y se marca enviado. Si no, se crea solo-si-no-existe
     * (transacción): nunca se reescribe con `set()` completo un mensaje existente.
     */
    suspend fun sendMessage(
        message: EnhancedMessage,
        useServerTimestamp: Boolean = true,
        isRetry: Boolean = false,
    ): Result<EnhancedMessage> {
        if (shouldQueueFirestoreOutbox()) {
            val pending = message.copy(status = MessageStatus.PENDING)
            queueOfflineMessage(pending, useServerTimestamp)
            return Result.success(pending)
        }
        val conversationId = message.conversationId
        val messageId = message.id
        val isGroup = com.moments.android.services.messaging.GroupChatScope.isGroup(conversationId)
        val messageRef = db.messagingThread(conversationId)
            .messagingMessages.document(messageId)

        if (isRetry) {
            val exists = serverMessageExists(conversationId, messageId)
            if (exists.getOrNull() == true) {
                confirmMessageAlreadyOnServer(conversationId, messageId)
                return Result.success(message.copy(status = MessageStatus.SENT))
            }
            exists.exceptionOrNull()?.takeIf(::isNetworkError)?.let {
                return Result.success(queuePendingAfterNetworkFailure(message, useServerTimestamp))
            }
        }
        val messageData = messageToFirestoreData(message, useServerTimestamp)

        // Escritura no cancelada al timeout (≡ setData callback iOS sigue vivo tras el sleep).
        val writeJob = scope.async {
            runCatching {
                if (isGroup) {
                    com.moments.android.services.messaging.GroupChatAPI.request("sendGroupMessage", mapOf("groupId" to conversationId, "messageId" to messageId, "message" to messageData))
                } else if (isRetry) {
                    createMessageIfAbsent(messageRef, messageData)
                } else messageRef.set(messageData).await()
            }
        }
        val writeResult = withTimeoutOrNull(SEND_ACK_TIMEOUT_MS) { writeJob.await() }

        if (writeResult == null) {
            val pending = message.copy(status = MessageStatus.PENDING)
            queueOfflineMessage(pending, useServerTimestamp)
            LocalPersistenceService.saveMessagesInBackground(
                listOf(pending),
                conversationId,
                sync = false,
            )
            updateLocalMessageStatus(conversationId, messageId, MessageStatus.PENDING)
            // Late ack: si el set acabó bien, retirar cola (mismo doc id, reenvío idempotente).
            scope.launch {
                writeJob.await().onSuccess {
                    LocalPersistenceService.deleteActionAsync(messageId)
                    updateLocalMessageStatus(conversationId, messageId, MessageStatus.SENT)
                }
            }
            return Result.success(pending)
        }

        writeResult.onFailure { error ->
            if (isNetworkError(error)) {
                // Fallo de red en un envío online: a la cola persistente (WorkManager reintenta).
                return Result.success(queuePendingAfterNetworkFailure(message, useServerTimestamp))
            }
            // Solo estado local: no se escribe "failed" en Firestore (el doc puede no existir
            // o haber llegado ya y estar delivered/read).
            updateLocalMessageStatus(conversationId, messageId, MessageStatus.FAILED)
            return Result.failure(error)
        }

        LocalPersistenceService.deleteActionAsync(messageId)
        // Preview de la bandeja sin bloquear la confirmación del envío. El doc ya se escribió con
        // status "sent": no se vuelve a escribir (pisaría delivered/read del receptor).
        scope.launch {
            updateConversation(
                conversationId = conversationId,
                lastMessage = neutralConversationPreview(message.type),
                senderId = message.senderId,
                messageType = message.type,
            ).onFailure { Log.w(TAG, "updateConversation failed for $conversationId", it) }
        }
        LocalPersistenceService.upsertConversationPreviewAsync(message)
        return Result.success(message.copy(status = MessageStatus.SENT))
    }

    private const val TAG = "ChatService"

    /** Encola tras fallo de red y deja el mensaje en PENDING (local + Room). */
    private suspend fun queuePendingAfterNetworkFailure(
        message: EnhancedMessage,
        useServerTimestamp: Boolean,
    ): EnhancedMessage {
        val pending = message.copy(status = MessageStatus.PENDING)
        queueOfflineMessage(pending, useServerTimestamp)
        LocalPersistenceService.saveMessagesInBackground(listOf(pending), message.conversationId, sync = false)
        updateLocalMessageStatus(message.conversationId, message.id, MessageStatus.PENDING)
        return pending
    }

    /** Lectura de servidor: ¿existe ya el mensaje? Failure si no se pudo comprobar. */
    suspend fun serverMessageExists(conversationId: String, messageId: String): Result<Boolean> = runCatching {
        db.messagingThread(conversationId).messagingMessages.document(messageId)
            .get(com.google.firebase.firestore.Source.SERVER).await().exists()
    }

    /** El servidor ya tiene el mensaje: fuera de la cola y enviado (local + Room). */
    suspend fun confirmMessageAlreadyOnServer(conversationId: String, messageId: String) {
        LocalPersistenceService.deleteActionAsync(messageId)
        LocalPersistenceService.updateCachedMessageStatusAsync(conversationId, messageId, MessageStatus.SENT)
        updateLocalMessageStatus(conversationId, messageId, MessageStatus.SENT)
    }

    /** Crea el mensaje solo si no existe (transacción, lectura de servidor). */
    private suspend fun createMessageIfAbsent(
        ref: com.google.firebase.firestore.DocumentReference,
        data: Map<String, Any?>,
    ) {
        db.runTransaction { tx ->
            if (!tx.get(ref).exists()) tx.set(ref, data)
            null
        }.await()
    }

    /** Errores transitorios de red (Firestore/Storage/HTTP) o sin conectividad. */
    fun isNetworkError(error: Throwable): Boolean {
        var current: Throwable? = error
        var depth = 0
        while (current != null && depth < 8) {
            when (current) {
                is com.google.firebase.firestore.FirebaseFirestoreException ->
                    if (current.code == com.google.firebase.firestore.FirebaseFirestoreException.Code.UNAVAILABLE ||
                        current.code == com.google.firebase.firestore.FirebaseFirestoreException.Code.DEADLINE_EXCEEDED
                    ) return true
                is com.google.firebase.storage.StorageException ->
                    if (current.errorCode == com.google.firebase.storage.StorageException.ERROR_RETRY_LIMIT_EXCEEDED) return true
                is java.io.IOException -> return true
            }
            current = current.cause
            depth++
        }
        return !com.moments.android.services.network.NetworkMonitor.isConnected
    }

    /**
     * Ejecuta [block] en el scope de aplicación de ChatService: sobrevive a la cancelación del
     * scope del ViewModel (p. ej. subidas de media al salir del chat o expulsar la sesión).
     */
    fun <T> runDetached(block: suspend () -> T): Deferred<T> = scope.async { block() }

    /**
     * Map EnhancedMessage → Firestore (cuerpo de `sendMessage` en ChatService.swift).
     * No es archivo aparte: en iOS vive inline en sendMessage.
     */
    private fun messageToFirestoreData(
        message: EnhancedMessage,
        useServerTimestamp: Boolean,
    ): Map<String, Any?> {
        val data = mutableMapOf<String, Any?>(
            "id" to message.id,
            "conversationId" to message.conversationId,
            "senderId" to message.senderId,
            "type" to message.type.raw,
            "status" to MessageStatus.SENT.raw,
            "isRead" to message.isRead,
            "isDeleted" to message.isDeleted,
            "isViewed" to message.isViewed,
        )
        message.content?.let { data["content"] = it }
        message.mediaObjectPath?.let { data["mediaObjectPath"] = it }
            ?: message.mediaUrl?.let { data["mediaUrl"] = it }
        message.thumbnailObjectPath?.let { data["thumbnailObjectPath"] = it }
            ?: message.thumbnailUrl?.let { data["thumbnailUrl"] = it }
        message.mediaEncryption?.toJson()?.let { json ->
            data["mediaEncryption"] = json.keys().asSequence().associateWith { json.get(it) }
        }
        message.thumbnailEncryption?.toJson()?.let { json ->
            data["thumbnailEncryption"] = json.keys().asSequence().associateWith { json.get(it) }
        }
        message.duration?.let { data["duration"] = it }
        message.audioWaveform?.takeIf { it.isNotEmpty() }?.let {
            data["audioWaveform"] = it.take(64).map(Float::toDouble)
        }
        message.fileName?.let { data["fileName"] = it }
        message.fileSize?.let { data["fileSize"] = it }
        message.mediaWidth?.let { data["mediaWidth"] = it }
        message.mediaHeight?.let { data["mediaHeight"] = it }
        // Ubicación: coords/name/address solo en `content` cifrado (≡ send path iOS).
        // No escribir latitude/longitude/locationName/locationAddress en claro.
        message.isLiveLocation?.let { data["isLiveLocation"] = it }
        message.liveLocationExpiresAt?.let { data["liveLocationExpiresAt"] = Timestamp(it) }
        message.liveLocationDuration?.let { data["liveLocationDuration"] = it }
        message.liveLocationStoppedAt?.let { data["liveLocationStoppedAt"] = Timestamp(it) }
        message.liveLocationSessionId?.let { data["liveLocationSessionId"] = it }
        message.locationUpdatedAt?.let { data["locationUpdatedAt"] = Timestamp(it) }
        message.replyTo?.let { data["replyTo"] = it }
        message.storyReplyData?.let { data["storyReplyData"] = it }
        message.sharedMomentData?.let { data["sharedMomentData"] = it }
        message.sharedStoryData?.let { data["sharedStoryData"] = it }
        message.sharedProfileData?.let { data["sharedProfileData"] = it }
        message.expirationDate?.let { data["expirationDate"] = Timestamp(it) }
        message.mediaBatchId?.let { data["mediaBatchId"] = it }
        message.textOverlayLive?.let { data["textOverlayLive"] = it }
        message.textOverlays?.let { data["textOverlays"] = it.map(StoryTextOverlayMetadata::toMap) }
        message.stickers?.let { data["stickers"] = it.map(StickerData::toMap) }
        message.drawingData?.let { data["drawingData"] = it }
        message.viewedBy?.let { data["viewedBy"] = it }
        message.allowReplay?.let { data["allowReplay"] = it }
        message.replayedBy?.let { data["replayedBy"] = it }
        if (message.isViewOnce) data["isViewOnce"] = true
        message.readBy?.let { data["readBy"] = it }
        message.readAtBy?.let { values -> data["readAtBy"] = values.mapValues { Timestamp(it.value) } }
        message.starredBy?.takeIf { it.isNotEmpty() }?.let { data["starredBy"] = it }
        message.mentionedUserIds?.takeIf { it.isNotEmpty() }?.let { data["mentionedUserIds"] = it }
        if (message.isForwarded == true) data["isForwarded"] = true
        if (message.isVanishModeMessage) data["isVanishModeMessage"] = true
        message.vanishExpiresAt?.let { data["vanishExpiresAt"] = Timestamp(it) }
        data["timestamp"] =
            if (useServerTimestamp) FieldValue.serverTimestamp() else Timestamp(message.timestamp)
        return data
    }

    /** ≡ cola offline de `sendMessage` / media en ChatService.swift. */
    private suspend fun queueOfflineMessage(message: EnhancedMessage, useServerTimestamp: Boolean) {
        val pending = message.copy(status = MessageStatus.PENDING)
        val payloadJson = JSONObject().apply {
            put("message", pending.toJson())
            put("useServerTimestamp", useServerTimestamp)
        }
        LocalPersistenceService.saveActionAsync(
            CachedAction(
                id = message.id,
                type = CachedAction.ActionType.MESSAGE.raw,
                payloadData = payloadJson.toString().toByteArray(),
            ),
        )
    }

    /**
     * ≡ `removeListener(for:)` — mensajes + typing + prefs + reacciones + buzz (con bump de gen).
     */
    fun removeListener(conversationId: String) {
        if (conversationId.isBlank()) return
        bumpListenerGeneration(conversationId)
        activeListeners.remove(conversationId)?.remove()
        messageListenerJobs.remove(conversationId)?.cancel()

        val reactionsKey = "reactions_$conversationId"
        bumpListenerGeneration(reactionsKey)
        removeMessageReactionsListener(conversationId)

        val prefsKey = prefsListenerKey(conversationId)
        bumpListenerGeneration(prefsKey)
        activeListeners.remove(prefsKey)?.remove()

        val buzzKey = "buzz_$conversationId"
        bumpListenerGeneration(buzzKey)
        removeBuzzListener(conversationId)

        val typingKey = typingListenerKey(conversationId)
        activeListeners.remove(typingKey)?.remove()
        _typingUsers.value = _typingUsers.value - conversationId
    }

    /** ≡ `removeAllListeners()` — logout / cambio de usuario. */
    fun removeAllListeners() {
        com.moments.android.views.messaging.groups.GroupDirectory.groups.value = emptyMap()
        activeListeners.values.forEach { it.remove() }
        activeListeners.clear()
        messageListenerJobs.values.forEach { it.cancel() }
        messageListenerJobs.clear()
        deliveredRequestedIds.clear()
        listenerGenerations.clear()
        _typingUsers.value = emptyMap()
        conversationCutoffs.clear()
        conversationJoinCutoffs.clear()
        archivedConversationIds = emptySet()
        removeAllMessageReactionsListeners()
        removeAllBuzzListeners()
        stopConversationsListener()
    }

    /** ≡ `removeConversationsListener(for:)`. */
    fun removeConversationsListener(userId: String) {
        val listenerKey = "conversations_$userId"
        activeListeners.remove(listenerKey)?.remove()
        // stopConversationsListener cubre el registro legacy hasta trozo fetchConversations.
        stopConversationsListener()
    }

    /**
     * Port de `updateUserDataInAllConversations`: al cambiar nombre o avatar hay que refrescar la
     * copia desnormalizada que cada conversación guarda del participante.
     */
    suspend fun updateUserDataInAllConversations(userId: String, username: String, profileImagePath: String?): Result<Unit> = runCatching {
        val snapshot = db.collection("conversations").whereArrayContains("participants", userId).get().await()
        if (snapshot.documents.isEmpty()) return@runCatching
        val batch = db.batch()
        snapshot.documents.forEach { doc ->
            batch.update(
                doc.reference,
                mapOf(
                    "participantData.$userId.username" to username,
                    "participantData.$userId.profileImagePath" to profileImagePath.orEmpty(),
                    "participantData.$userId.lastUpdated" to FieldValue.serverTimestamp(),
                ),
            )
        }
        batch.commit().await()
    }

    /**
     * Port de `createBidirectionalConversation`: E2E wrappedKeys + participantData.
     * Sin clave del peer → [EncryptionService.EncryptionError.PeerKeyUnavailable].
     */
    suspend fun createBidirectionalConversation(
        user1Id: String,
        user2Id: String,
        initialMessage: String? = null,
    ): Result<String> = runCatching {
        val participants = listOf(user1Id, user2Id).sorted()
        val conversationRef = db.collection("conversations").document()
        val conversationId = conversationRef.id

        val user1 = fetchUserCached(user1Id)
            ?: error("Failed to load user data: $user1Id")
        val user2 = fetchUserCached(user2Id)
            ?: error("Failed to load user data: $user2Id")

        EncryptionService.ensureChatIdentity()
        val sharedEncryptionKey = EncryptionService.randomConversationKey()
        val wrappedKeys = EncryptionService.buildWrappedConversationKeys(
            participants,
            sharedEncryptionKey,
            wrappedBy = user1Id,
        )
        if (wrappedKeys.size != participants.size) {
            throw EncryptionService.EncryptionError.PeerKeyUnavailable
        }

        val participantData = mapOf(
            user1Id to mapOf(
                "userId" to user1.id,
                "username" to user1.username,
                "profileImagePath" to (user1.profileImagePath ?: ""),
                "lastUpdated" to FieldValue.serverTimestamp(),
            ),
            user2Id to mapOf(
                "userId" to user2.id,
                "username" to user2.username,
                "profileImagePath" to (user2.profileImagePath ?: ""),
                "lastUpdated" to FieldValue.serverTimestamp(),
            ),
        )
        conversationRef.set(
            mapOf(
                "participants" to participants,
                "lastMessage" to "",
                "timestamp" to FieldValue.serverTimestamp(),
                "createdAt" to FieldValue.serverTimestamp(),
                "readStatus" to mapOf(user1Id to true, user2Id to false),
                "participantData" to participantData,
                "wrappedKeys" to wrappedKeys,
                "conversationKeyVersion" to 1,
                "encryptionVersion" to "3.0",
            ),
        ).await()

        EncryptionService.cacheConversationKeyLocally(conversationId, sharedEncryptionKey)

        val trimmed = initialMessage?.trim().orEmpty()
        if (trimmed.isNotEmpty()) {
            sendTextMessage(conversationId, user1Id, trimmed).getOrThrow()
        }
        conversationId
    }

    private suspend fun fetchUserCached(userId: String): com.moments.android.models.AppUser? =
        suspendCancellableCoroutine { cont ->
            UserCacheService.getUser(userId) { user ->
                if (cont.isActive) cont.resume(user)
            }
        }

    /** ≡ `sendEphemeralMessage` — cifra texto si hay content. */
    suspend fun sendEphemeralMessage(
        conversationId: String,
        senderId: String,
        content: String? = null,
        mediaUrl: String? = null,
        mediaObjectPath: String? = null,
        thumbnailUrl: String? = null,
        thumbnailObjectPath: String? = null,
        mediaEncryption: com.moments.android.views.messaging.core.EncryptedChatMediaMetadata? = null,
        thumbnailEncryption: com.moments.android.views.messaging.core.EncryptedChatMediaMetadata? = null,
        expirationHours: Int = 24,
        storyReplyData: Map<String, String>? = null,
        messageId: String? = null,
    ): Result<EnhancedMessage> = runCatching {
        val encryptedContent = content?.let { EncryptionService.encryptChatMessage(it, conversationId) }
        val expirationDate = Date(System.currentTimeMillis() + expirationHours.coerceAtLeast(1) * 60L * 60L * 1000L)
        val message = EnhancedMessage(
            id = messageId ?: UUID.randomUUID().toString(),
            conversationId = conversationId,
            senderId = senderId,
            type = MessageType.EPHEMERAL,
            content = encryptedContent,
            mediaUrl = mediaUrl,
            thumbnailUrl = thumbnailUrl,
            mediaObjectPath = mediaObjectPath,
            thumbnailObjectPath = thumbnailObjectPath,
            mediaEncryption = mediaEncryption,
            thumbnailEncryption = thumbnailEncryption,
            timestamp = Date(),
            status = MessageStatus.SENDING,
            expirationDate = expirationDate,
            storyReplyData = storyReplyData,
        )
        sendMessage(message, useServerTimestamp = true).getOrThrow()
    }

    /** ≡ `canSendMessage` — solo bloqueos mutuos (no PrivacyService / following). */
    suspend fun canSendMessage(senderId: String, userId: String): Result<Boolean> = runCatching {
        val firestore = FirestoreService()
        val recipient = firestore.fetchUserProfile(userId)
        if (senderId in recipient.blockedUsers) return@runCatching false
        val sender = firestore.fetchUserProfile(senderId)
        if (userId in sender.blockedUsers) return@runCatching false
        true
    }

    /**
     * Port de `sendStoryReplyMessage`: responder a una historia desde el chat. El contenido va
     * cifrado como cualquier mensaje y `storyReplyData` viaja en claro (metadatos de la historia).
     */
    suspend fun sendStoryReplyMessage(
        conversationId: String,
        senderId: String,
        content: String,
        storyReplyData: Map<String, String>,
        isVanishModeMessage: Boolean = false,
    ): Result<EnhancedMessage> = runCatching {
        val encrypted = EncryptionService.encryptChatMessage(content, conversationId)
        val message = EnhancedMessage(
            id = UUID.randomUUID().toString(),
            conversationId = conversationId,
            senderId = senderId,
            type = MessageType.TEXT,
            content = encrypted,
            timestamp = Date(),
            status = MessageStatus.SENDING,
            isVanishModeMessage = isVanishModeMessage,
            storyReplyData = storyReplyData,
        )
        sendMessage(message, useServerTimestamp = true).getOrThrow()
    }

    /**
     * Port de `updateLiveLocationMessage`: refresca las coordenadas de una ubicación en directo.
     * El payload se recifra en cada actualización, como en iOS.
     */
    suspend fun updateLiveLocationMessage(
        conversationId: String,
        messageId: String,
        latitude: Double,
        longitude: Double,
    ): Result<Unit> = runCatching {
        val payload = ChatLocationPayload(lat = latitude, lng = longitude).encodedJSON().orEmpty()
        val encrypted = EncryptionService.encryptChatMessage(payload, conversationId)
        db.messagingThread(conversationId)
            .messagingMessages.document(messageId)
            .update(
                mapOf(
                    "content" to encrypted,
                    "locationUpdatedAt" to FieldValue.serverTimestamp(),
                ),
            ).await()
    }

    /** Port de `restoreConversation`: deshace el borrado local de la conversación. */
    suspend fun restoreConversation(conversationId: String, userId: String): Result<Unit> = runCatching {
        db.messagingThread(conversationId)
            .update("deletedFor", FieldValue.arrayRemove(userId)).await()
        refreshPagedDirectConversation(conversationId)
    }

    /** Port de `setLastMessageReaction`: reacción mostrada en la vista previa de la bandeja. */
    suspend fun setLastMessageReaction(
        conversationId: String,
        messageId: String,
        emoji: String,
        byUserId: String,
    ): Result<Unit> = runCatching {
        db.messagingThread(conversationId).update(
            mapOf(
                "lastMessageReaction" to mapOf(
                    "messageId" to messageId,
                    "emoji" to emoji,
                    "byUserId" to byUserId,
                ),
            ),
        ).await()
    }

    /** Port de `clearLastMessageReaction`. */
    suspend fun clearLastMessageReaction(conversationId: String): Result<Unit> = runCatching {
        db.messagingThread(conversationId)
            .update("lastMessageReaction", FieldValue.delete()).await()
    }

    /**
     * ≡ `markAllPendingMessagesAsDelivered()` — solo las conversaciones con algo sin leer:
     * en las demás no puede quedar un mensaje sin entregar.
     */
    suspend fun markAllPendingMessagesAsDelivered(): Result<Unit> = runCatching {
        val currentUserId = FirebaseAuth.getInstance().currentUser?.uid ?: return@runCatching
        val conversations = db.collection("conversations")
            .whereArrayContains("participants", currentUserId)
            .get()
            .await()
            .documents
            .filter { (it.get("readStatus") as? Map<*, *>)?.get(currentUserId) == false }
        for (conversationDoc in conversations) {
            val conversationId = conversationDoc.id
            val messages = db.messagingThread(conversationId)
                .messagingMessages
                .whereNotEqualTo("senderId", currentUserId)
                .whereEqualTo("status", MessageStatus.SENT.raw)
                .get()
                .await()
                .documents
            // En batch (troceado a 500) en vez de una escritura por mensaje.
            commitStatusInBatches(
                messages.map { it.reference },
                MessageStatus.DELIVERED,
            )
        }
    }

    /** `status` en lotes de ≤500 escrituras (límite de Firestore por batch). */
    private suspend fun commitStatusInBatches(
        refs: List<com.google.firebase.firestore.DocumentReference>,
        status: MessageStatus,
    ) {
        for (chunk in refs.chunked(FIRESTORE_BATCH_LIMIT)) {
            val batch = db.batch()
            chunk.forEach { batch.update(it, "status", status.raw) }
            batch.commit().await()
        }
    }

    /** Variante por conversación (call sites que ya pasan cid). */
    suspend fun markAllPendingMessagesAsDelivered(
        conversationId: String,
        currentUserId: String,
    ): Result<Unit> = runCatching {
        val snapshot = db.messagingThread(conversationId)
            .messagingMessages
            .whereEqualTo("status", MessageStatus.SENT.raw)
            .get()
            .await()
        val refs = snapshot.documents
            .filter { (it.data?.get("senderId") as? String) != currentUserId }
            .map { it.reference }
        commitStatusInBatches(refs, MessageStatus.DELIVERED)
    }

    suspend fun stopLiveLocationMessage(conversationId: String, messageId: String) {
        db.messagingThread(conversationId)
            .messagingMessages.document(messageId)
            .update(mapOf("liveLocationStoppedAt" to FieldValue.serverTimestamp()))
            .await()
    }

    suspend fun fetchLiveLocationStatus(conversationId: String, messageId: String): LiveLocationStatus? = runCatching {
        val snap = db.messagingThread(conversationId)
            .messagingMessages.document(messageId).get().await()
        if (!snap.exists()) {
            return@runCatching LiveLocationStatus(exists = false, senderId = null, isStopped = true, expiresAt = null)
        }
        val data = snap.data ?: return@runCatching null
        val senderId = data["senderId"] as? String
        val stoppedAt = data["liveLocationStoppedAt"]
        val expiresAt = (data["liveLocationExpiresAt"] as? Timestamp)?.toDate()
        val isLive = data["isLiveLocation"] as? Boolean ?: false
        val isStopped = stoppedAt != null || !isLive || (expiresAt != null && expiresAt <= Date())
        LiveLocationStatus(exists = true, senderId = senderId, isStopped = isStopped, expiresAt = expiresAt)
    }.getOrNull()

    /**
     * Marca entregados los entrantes en estado SENT: un único batch por snapshot (no una escritura
     * por mensaje) y sin repetir ids ya pedidos en este proceso.
     */
    fun markMessagesAsDelivered(
        messages: List<EnhancedMessage>,
        conversationId: String,
        currentUserId: String,
    ) {
        val pending = messages.filter {
            it.senderId != currentUserId &&
                it.status == MessageStatus.SENT &&
                !it.isRead &&
                deliveredRequestedIds.add("$conversationId/${it.id}")
        }
        if (pending.isEmpty()) return
        scope.launch {
            val refs = pending.map { db.messagingThread(conversationId).messagingMessages.document(it.id) }
            runCatching { commitStatusInBatches(refs, MessageStatus.DELIVERED) }
                .onFailure { error ->
                    // Permitir reintento en el próximo snapshot.
                    pending.forEach { deliveredRequestedIds.remove("$conversationId/${it.id}") }
                    Log.w(TAG, "markMessagesAsDelivered failed for $conversationId", error)
                }
        }
    }

    fun markMessageAsDeliveredFromNotification(conversationId: String, messageId: String) {
        scope.launch { markMessageAsDeliveredFromNotificationNow(conversationId, messageId) }
    }

    /** Variante suspendida para el servicio FCM (trabajo dentro de `onMessageReceived`). */
    suspend fun markMessageAsDeliveredFromNotificationNow(conversationId: String, messageId: String) {
        val currentUserId = FirebaseAuth.getInstance().currentUser?.uid ?: return
        runCatching {
            val snap = db.messagingThread(conversationId)
                .messagingMessages.document(messageId).get().await()
            val data = snap.data ?: return@runCatching
            val senderId = data["senderId"] as? String ?: return@runCatching
            val status = data["status"] as? String ?: return@runCatching
            if (senderId == currentUserId || status != MessageStatus.SENT.raw) return@runCatching
            updateMessageStatus(conversationId, messageId, MessageStatus.DELIVERED)
        }.onFailure { Log.w(TAG, "markMessageAsDeliveredFromNotification failed", it) }
    }

    /**
     * Mirrors iOS' `markMessagesAsRead`: all reads are recorded in `readBy`,
     * while externally visible read status remains subject to user and chat
     * privacy settings. Incognito must leave no server-side read trace.
     * Lotes de ≤500 escrituras (límite Firestore); el último lleva el update de la conversación.
     * Un lote fallido no aborta el resto y el error se devuelve/loguea (antes se tragaba).
     */
    suspend fun markMessagesAsRead(
        conversationId: String,
        messageIds: List<String>,
        readerId: String,
        marksLastMessageSeen: Boolean = false,
    ): Result<Unit> {
        if (IncognitoModeService.isActiveSnapshot || messageIds.isEmpty()) return Result.success(Unit)

        return runCatching {
            val userSettings = db.collection("users").document(readerId).get().await().data
            val globalEnabled = userSettings?.get("showReadReceipts") as? Boolean ?: true
            val conversationRef = db.messagingThread(conversationId)
            val conversation = conversationRef.get().await().data
            @Suppress("UNCHECKED_CAST")
            val preferences = conversation?.get("readReceiptPreferences") as? Map<String, Boolean> ?: emptyMap()
            val finalEnabled = ChatReadReceiptPolicy.isEnabled(globalEnabled, preferences[readerId])

            val conversationUpdate = mutableMapOf<String, Any>(
                "readStatus.$readerId" to true,
                "lastReadAt.$readerId" to FieldValue.serverTimestamp(),
            )
            if (marksLastMessageSeen && finalEnabled) {
                conversationUpdate["lastMessageSeenAt.$readerId"] = FieldValue.serverTimestamp()
            }
            // Reservar 1 escritura del último lote para la conversación.
            val chunks = messageIds.distinct().chunked(FIRESTORE_BATCH_LIMIT - 1)
            var firstError: Throwable? = null
            chunks.forEachIndexed { index, chunk ->
                val batch = db.batch()
                chunk.forEach { messageId ->
                    val update = mutableMapOf<String, Any>("readBy" to FieldValue.arrayUnion(readerId))
                    if (finalEnabled) {
                        update["isRead"] = true
                        update["status"] = MessageStatus.READ.raw
                        update["readAtBy.$readerId"] = FieldValue.serverTimestamp()
                    }
                    batch.update(conversationRef.messagingMessages.document(messageId), update)
                }
                if (index == chunks.lastIndex) batch.update(conversationRef, conversationUpdate)
                runCatching { batch.commit().await() }.onFailure { error ->
                    Log.w(TAG, "markMessagesAsRead batch ${index + 1}/${chunks.size} failed for $conversationId", error)
                    if (firstError == null) firstError = error
                }
            }
            firstError?.let { throw it }
            Unit
        }.onFailure { Log.w(TAG, "markMessagesAsRead failed for $conversationId", it) }
    }

    /** ≡ `markConversationAsRead` — iOS no corta por incógnito aquí (sí en `markMessagesAsRead`). */
    suspend fun markConversationAsRead(conversationId: String, userId: String) {
        runCatching {
            db.messagingThread(conversationId).update(
                mapOf(
                    "readStatus.$userId" to true,
                    "lastReadAt.$userId" to FieldValue.serverTimestamp(),
                ),
            ).await()
        }
    }

    suspend fun markConversationAsUnread(conversationId: String, userId: String): Result<Unit> = runCatching {
        db.messagingThread(conversationId).update("readStatus.$userId", false).await()
        refreshPagedDirectConversation(conversationId)
    }

    suspend fun archiveConversation(conversationId: String, userId: String): Result<Unit> = runCatching {
        db.messagingThread(conversationId).update(
            mapOf(
                "archivedByUserIds" to FieldValue.arrayUnion(userId),
                "archivedByTimestamps.$userId" to FieldValue.serverTimestamp(),
            ),
        ).await()
        refreshPagedDirectConversation(conversationId)
    }

    suspend fun unarchiveConversation(conversationId: String, userId: String): Result<Unit> = runCatching {
        db.messagingThread(conversationId).update(
            mapOf(
                "archivedByUserIds" to FieldValue.arrayRemove(userId),
                "archivedByTimestamps.$userId" to FieldValue.delete(),
            ),
        ).await()
        refreshPagedDirectConversation(conversationId)
    }

    // Fijar y silenciar conversaciones: mismo contrato Firestore que iOS (array de ids + mapa de
    // marcas de tiempo por usuario). El modelo, el orden de la bandeja y el menú ya existían;
    // faltaban estas escrituras, así que la acción no se podía completar.

    suspend fun pinConversation(conversationId: String, userId: String): Result<Unit> = runCatching {
        db.messagingThread(conversationId).update(
            mapOf(
                "pinnedByUserIds" to FieldValue.arrayUnion(userId),
                "pinnedByTimestamps.$userId" to FieldValue.serverTimestamp(),
            ),
        ).await()
        refreshPagedDirectConversation(conversationId)
    }

    suspend fun unpinConversation(conversationId: String, userId: String): Result<Unit> = runCatching {
        db.messagingThread(conversationId).update(
            mapOf(
                "pinnedByUserIds" to FieldValue.arrayRemove(userId),
                "pinnedByTimestamps.$userId" to FieldValue.delete(),
            ),
        ).await()
        refreshPagedDirectConversation(conversationId)
    }

    suspend fun muteConversation(conversationId: String, userId: String, until: Date? = null): Result<Unit> = runCatching {
        val data = mutableMapOf<String, Any>(
            "mutedByUserIds" to FieldValue.arrayUnion(userId),
            "mutedByTimestamps.$userId" to FieldValue.serverTimestamp(),
        )
        data["mutedUntil.$userId"] = until?.let { Timestamp(it) } ?: FieldValue.delete()
        db.messagingThread(conversationId).update(data).await()
        refreshPagedDirectConversation(conversationId)
    }

    suspend fun unmuteConversation(conversationId: String, userId: String): Result<Unit> = runCatching {
        db.messagingThread(conversationId).update(
            mapOf(
                "mutedByUserIds" to FieldValue.arrayRemove(userId),
                "mutedByTimestamps.$userId" to FieldValue.delete(),
                "mutedUntil.$userId" to FieldValue.delete(),
            ),
        ).await()
        refreshPagedDirectConversation(conversationId)
    }

    /** ≡ `updateLocalMessageStatus` → NotificationCenter `MessageStatusUpdated`. */
    fun updateLocalMessageStatus(conversationId: String, messageId: String, status: MessageStatus) {
        _messageStatusUpdates.tryEmit(MessageStatusUpdate(conversationId, messageId, status))
    }

    suspend fun updateMessageStatus(
        conversationId: String,
        messageId: String,
        status: MessageStatus,
    ) {
        db.messagingThread(conversationId)
            .messagingMessages.document(messageId)
            .update(mapOf("status" to status.raw))
            .await()
    }

    suspend fun sendAudioMessage(
        conversationId: String,
        senderId: String,
        audioData: ByteArray,
        duration: Double,
        waveform: List<Float>?,
        messageId: String,
        isVanishModeMessage: Boolean,
        isRetry: Boolean = false,
    ): Result<EnhancedMessage> = runCatching {
        if (shouldQueueFirestoreOutbox()) {
            return@runCatching queueOfflineMediaMessage(
                conversationId = conversationId,
                senderId = senderId,
                type = MessageType.AUDIO,
                mediaData = audioData,
                messageId = messageId,
                fileName = "audio_$messageId.m4a",
                duration = duration,
                audioWaveform = waveform,
                mediaBatchId = null,
                isVanishModeMessage = isVanishModeMessage,
                vanishExpiresAt = null,
                replyTo = null,
            )
        }
        if (isRetry && serverMessageExists(conversationId, messageId).getOrNull() == true) {
            confirmMessageAlreadyOnServer(conversationId, messageId)
            return@runCatching alreadySentMessage(conversationId, senderId, MessageType.AUDIO, messageId)
        }
        val uploadResult = ChatServiceMediaPipeline.uploadMedia(
            data = audioData,
            type = MessageType.AUDIO,
            conversationId = conversationId,
            messageId = messageId,
        ).getOrElse { error ->
            // Fallo de red subiendo: a la cola persistente en vez de FAILED.
            if (!isNetworkError(error)) throw error
            return@runCatching queueOfflineMediaMessage(
                conversationId = conversationId,
                senderId = senderId,
                type = MessageType.AUDIO,
                mediaData = audioData,
                messageId = messageId,
                fileName = "audio_$messageId.m4a",
                duration = duration,
                audioWaveform = waveform,
                mediaBatchId = null,
                isVanishModeMessage = isVanishModeMessage,
                vanishExpiresAt = null,
                replyTo = null,
            )
        }
        val message = EnhancedMessage(
            id = messageId,
            conversationId = conversationId,
            senderId = senderId,
            type = MessageType.AUDIO,
            content = null,
            mediaUrl = uploadResult.mediaUrl,
            thumbnailUrl = uploadResult.thumbnailUrl,
            mediaObjectPath = uploadResult.mediaObjectPath,
            thumbnailObjectPath = uploadResult.thumbnailObjectPath,
            mediaEncryption = uploadResult.mediaEncryption,
            thumbnailEncryption = uploadResult.thumbnailEncryption,
            duration = duration,
            audioWaveform = waveform,
            fileName = "audio_$messageId.m4a",
            fileSize = audioData.size.toLong(),
            timestamp = Date(),
            status = MessageStatus.SENDING,
            isVanishModeMessage = isVanishModeMessage,
        )
        sendMessage(message, useServerTimestamp = true, isRetry = isRetry).getOrThrow()
    }

    /** Respuesta mínima cuando el reintento descubre que el servidor ya tenía el mensaje. */
    private fun alreadySentMessage(
        conversationId: String,
        senderId: String,
        type: MessageType,
        messageId: String,
    ) = EnhancedMessage(
        id = messageId,
        conversationId = conversationId,
        senderId = senderId,
        type = type,
        timestamp = Date(),
        status = MessageStatus.SENT,
    )

    suspend fun sendMediaMessage(
        conversationId: String,
        senderId: String,
        type: MessageType,
        mediaData: ByteArray,
        fileName: String?,
        messageId: String,
        mediaBatchId: String?,
        isVanishModeMessage: Boolean,
        vanishExpiresAt: Date?,
        replyTo: String?,
        stickers: List<com.moments.android.models.StickerData>? = null,
        textOverlays: List<com.moments.android.models.StoryTextOverlayMetadata>? = null,
        isRetry: Boolean = false,
    ): Result<EnhancedMessage> = runCatching {
        if (shouldQueueFirestoreOutbox()) {
            return@runCatching queueOfflineMediaMessage(
                conversationId = conversationId,
                senderId = senderId,
                type = type,
                mediaData = mediaData,
                messageId = messageId,
                fileName = fileName,
                duration = null,
                audioWaveform = null,
                mediaBatchId = mediaBatchId,
                isVanishModeMessage = isVanishModeMessage,
                vanishExpiresAt = vanishExpiresAt,
                replyTo = replyTo,
                stickers = stickers,
                textOverlays = textOverlays,
            )
        }
        if (isRetry && serverMessageExists(conversationId, messageId).getOrNull() == true) {
            confirmMessageAlreadyOnServer(conversationId, messageId)
            return@runCatching alreadySentMessage(conversationId, senderId, type, messageId)
        }
        val uploadResult = ChatServiceMediaPipeline.uploadMedia(
            data = mediaData,
            type = type,
            conversationId = conversationId,
            messageId = messageId,
        ).getOrElse { error ->
            // Fallo de red subiendo: a la cola persistente en vez de FAILED.
            if (!isNetworkError(error)) throw error
            return@runCatching queueOfflineMediaMessage(
                conversationId = conversationId,
                senderId = senderId,
                type = type,
                mediaData = mediaData,
                messageId = messageId,
                fileName = fileName,
                duration = null,
                audioWaveform = null,
                mediaBatchId = mediaBatchId,
                isVanishModeMessage = isVanishModeMessage,
                vanishExpiresAt = vanishExpiresAt,
                replyTo = replyTo,
                stickers = stickers,
                textOverlays = textOverlays,
            )
        }
        val dimensions = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            ChatMediaFileDimensions.read(uploadResult.mediaUrl)
        }
        val message = EnhancedMessage(
            id = messageId,
            conversationId = conversationId,
            senderId = senderId,
            type = type,
            content = null,
            mediaUrl = uploadResult.mediaUrl,
            thumbnailUrl = uploadResult.thumbnailUrl,
            mediaObjectPath = uploadResult.mediaObjectPath,
            thumbnailObjectPath = uploadResult.thumbnailObjectPath,
            mediaEncryption = uploadResult.mediaEncryption,
            thumbnailEncryption = uploadResult.thumbnailEncryption,
            fileName = fileName,
            fileSize = mediaData.size.toLong(),
            mediaWidth = dimensions?.first,
            mediaHeight = dimensions?.second,
            timestamp = Date(),
            status = MessageStatus.SENDING,
            mediaBatchId = mediaBatchId,
            isVanishModeMessage = isVanishModeMessage,
            vanishExpiresAt = vanishExpiresAt,
            replyTo = replyTo,
                stickers = stickers,
                textOverlays = textOverlays,
        )
        sendMessage(message, useServerTimestamp = true, isRetry = isRetry).getOrThrow()
    }

    // sendViewOnceMessage → ChatServiceSharingAndViewOnce.kt (≡ ChatService+SharingAndViewOnce.swift)

    suspend fun sendGiphyReferenceMessage(
        conversationId: String,
        senderId: String,
        type: MessageType,
        giphyId: String,
        mediaUrl: String,
        width: Int,
        height: Int,
        messageId: String,
        isVanishModeMessage: Boolean,
        replyTo: String?,
        isRetry: Boolean = false,
    ): Result<EnhancedMessage> = sendMessage(
        EnhancedMessage(
            id = messageId,
            conversationId = conversationId,
            senderId = senderId,
            type = type,
            mediaUrl = mediaUrl,
            fileName = "giphy_$giphyId",
            mediaWidth = width.takeIf { it > 0 },
            mediaHeight = height.takeIf { it > 0 },
            timestamp = Date(),
            status = MessageStatus.SENDING,
            replyTo = replyTo,
            isVanishModeMessage = isVanishModeMessage,
        ),
        useServerTimestamp = true,
        isRetry = isRetry,
    )

    suspend fun sendStaticLocationMessage(
        conversationId: String,
        senderId: String,
        latitude: Double,
        longitude: Double,
        name: String?,
        address: String?,
        messageId: String,
        isVanishModeMessage: Boolean,
        isRetry: Boolean = false,
    ): Result<EnhancedMessage> = sendLocationMessage(
        conversationId, senderId, latitude, longitude, name, address, false, null, null, null, messageId, isVanishModeMessage, isRetry,
    )

    suspend fun sendLiveLocationMessage(
        conversationId: String,
        senderId: String,
        latitude: Double,
        longitude: Double,
        name: String?,
        address: String?,
        duration: LiveLocationDuration,
        sessionId: String,
        expiresAt: Date,
        messageId: String,
        isVanishModeMessage: Boolean,
    ): Result<EnhancedMessage> = sendLocationMessage(
        conversationId, senderId, latitude, longitude, name, address, true, duration.firestoreValue, sessionId, expiresAt, messageId, isVanishModeMessage,
    )

    /**
     * ≡ iOS `sendStaticLocationMessage` / `sendLiveLocationMessage`:
     * coords + lugar solo en `content` cifrado. No rellenar latitude/longitude/name/address
     * en el EnhancedMessage de envío (si no, `messageToFirestoreData` los subiría en claro).
     */
    private suspend fun sendLocationMessage(
        conversationId: String,
        senderId: String,
        latitude: Double,
        longitude: Double,
        name: String?,
        address: String?,
        isLive: Boolean,
        duration: String?,
        sessionId: String?,
        expiresAt: Date?,
        messageId: String,
        isVanishModeMessage: Boolean,
        isRetry: Boolean = false,
    ): Result<EnhancedMessage> = runCatching {
        val payload = ChatLocationPayload(
            lat = latitude,
            lng = longitude,
            name = name,
            address = address,
        ).encodedJSON().orEmpty()
        val encrypted = EncryptionService.encryptChatMessage(payload, conversationId)
        sendMessage(
            EnhancedMessage(
                id = messageId,
                conversationId = conversationId,
                senderId = senderId,
                type = MessageType.LOCATION,
                content = encrypted,
                isLiveLocation = isLive,
                liveLocationDuration = duration,
                liveLocationSessionId = sessionId,
                liveLocationExpiresAt = expiresAt,
                locationUpdatedAt = if (isLive) Date() else null,
                timestamp = Date(),
                status = MessageStatus.SENDING,
                isVanishModeMessage = isVanishModeMessage,
            ),
            useServerTimestamp = true,
            isRetry = isRetry,
        ).getOrThrow()
    }

    private suspend fun queueOfflineMediaMessage(
        conversationId: String,
        senderId: String,
        type: MessageType,
        mediaData: ByteArray,
        messageId: String,
        fileName: String?,
        duration: Double?,
        audioWaveform: List<Float>?,
        mediaBatchId: String?,
        isVanishModeMessage: Boolean,
        vanishExpiresAt: Date?,
        replyTo: String?,
        stickers: List<com.moments.android.models.StickerData>? = null,
        textOverlays: List<com.moments.android.models.StoryTextOverlayMetadata>? = null,
    ): EnhancedMessage {
        val fileExtension = ChatServiceMediaPipeline.fileExtensionFor(type)
        val localFile = ChatCacheStore.writeDecryptedMedia(
            mediaData,
            conversationId,
            messageId,
            ChatMediaPurpose.PRIMARY,
            fileExtension,
        )
        val payload = MediaMessagePayload(
            conversationId = conversationId,
            senderId = senderId,
            messageId = messageId,
            typeRaw = type.raw,
            fileExtension = fileExtension,
            fileName = fileName,
            duration = duration,
            audioWaveform = audioWaveform,
            mediaBatchId = mediaBatchId,
            isVanishModeMessage = isVanishModeMessage,
            vanishExpiresAt = vanishExpiresAt,
            replyTo = replyTo,
                stickers = stickers,
                textOverlays = textOverlays,
        )
        LocalPersistenceService.saveActionAsync(
            CachedAction(
                id = messageId,
                type = CachedAction.ActionType.MEDIA_MESSAGE.raw,
                payloadData = payload.encode(),
            ),
        )
        return EnhancedMessage(
            id = messageId,
            conversationId = conversationId,
            senderId = senderId,
            type = type,
            mediaUrl = Uri.fromFile(localFile).toString(),
            duration = duration,
            audioWaveform = audioWaveform,
            fileName = fileName,
            fileSize = mediaData.size.toLong(),
            timestamp = Date(),
            status = MessageStatus.PENDING,
            mediaBatchId = mediaBatchId,
            isVanishModeMessage = isVanishModeMessage,
            vanishExpiresAt = vanishExpiresAt,
            replyTo = replyTo,
                stickers = stickers,
                textOverlays = textOverlays,
        )
    }

    private var typingAutoStopJob: kotlinx.coroutines.Job? = null

    /** Conversación donde ya consta que se está escribiendo; se renueva de vez en cuando, no por tecla. */
    @Volatile
    private var activeTypingKey: String? = null

    @Volatile
    private var typingWrittenAt = 0L

    /** Conversaciones cuyo aviso ya se ha borrado y no se ha vuelto a escribir. */
    private val clearedTypingKeys = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** ≡ `startTyping` — payload userId+timestamp; auto-stop a los 3s. */
    fun startTyping(conversationId: String, userId: String) {
        if (conversationId.isBlank() || userId.isBlank()) return
        val key = "$conversationId/$userId"
        val now = android.os.SystemClock.elapsedRealtime()
        val isFresh = activeTypingKey == key && now - typingWrittenAt < TYPING_REFRESH_MS
        if (!isFresh) {
            activeTypingKey = key
            typingWrittenAt = now
            clearedTypingKeys.remove(key)
            // Sin await: Firestore ya encola las escrituras en orden y un borrado posterior no se adelanta.
            db.messagingThread(conversationId)
                .collection("typing").document(userId)
                .set(
                    mapOf(
                        "userId" to userId,
                        "timestamp" to FieldValue.serverTimestamp(),
                    ),
                )
        }
        typingAutoStopJob?.cancel()
        typingAutoStopJob = scope.launch {
            delay(TYPING_TIMEOUT_MS)
            stopTyping(conversationId, userId)
        }
    }

    fun stopTyping(conversationId: String, userId: String) {
        if (conversationId.isBlank() || userId.isBlank()) return
        typingAutoStopJob?.cancel()
        typingAutoStopJob = null
        val key = "$conversationId/$userId"
        if (activeTypingKey == key) activeTypingKey = null
        if (!clearedTypingKeys.add(key)) return
        db.messagingThread(conversationId).collection("typing").document(userId).delete()
    }

    suspend fun editMessage(
        conversationId: String,
        messageId: String,
        newContent: String,
    ): Result<Unit> = runCatching {
        val encrypted = EncryptionService.encryptChatMessage(newContent, conversationId)
        db.messagingThread(conversationId).messagingMessages.document(messageId)
            .update(mapOf("content" to encrypted, "editedAt" to FieldValue.serverTimestamp()))
            .await()
    }

    /** ≡ `addReaction` — subcolección `messageReactions/{userId}` con toggle. */
    suspend fun addReaction(
        conversationId: String,
        messageId: String,
        emoji: String,
        userId: String,
    ): Result<Unit> = runCatching {
        LocalPersistenceService.toggleMessageReactionLocallyAsync(messageId, emoji, userId)
        val reactionRef = db.messagingThread(conversationId)
            .messagingMessages.document(messageId)
            .collection(com.moments.android.services.messaging.GroupChatScope.reactions(conversationId)).document(userId)
        val snapshot = reactionRef.get().await()
        val existingEmoji = snapshot.data?.get("emoji") as? String
        if (existingEmoji == emoji) {
            reactionRef.delete().await()
            return@runCatching
        }
        if (snapshot.exists()) {
            reactionRef.update(
                mapOf(
                    "emoji" to emoji,
                    "timestamp" to FieldValue.serverTimestamp(),
                ),
            ).await()
        } else {
            reactionRef.set(
                mapOf(
                    "conversationId" to conversationId,
                    "messageId" to messageId,
                    "userId" to userId,
                    "emoji" to emoji,
                    "timestamp" to FieldValue.serverTimestamp(),
                ),
            ).await()
        }
    }

    /**
     * ≡ `deleteMessage(conversationId:messageId:)` — soft-delete (content + mediaUrl).
     * Alias [deleteMessageForEveryone] para call sites Android existentes.
     */
    suspend fun deleteMessage(conversationId: String, messageId: String): Result<Unit> = runCatching {
        db.messagingThread(conversationId).messagingMessages.document(messageId)
            .update(
                mapOf(
                    "isDeleted" to true,
                    "deletedAt" to FieldValue.serverTimestamp(),
                    "content" to FieldValue.delete(),
                    "mediaUrl" to FieldValue.delete(),
                ),
            )
            .await()
        LocalPersistenceService.markMessageDeletedForEveryoneAsync(conversationId, messageId)
    }

    suspend fun deleteMessageForEveryone(conversationId: String, messageId: String): Result<Unit> =
        deleteMessage(conversationId, messageId)

    /** ≡ `deleteMessageWithCleanup` — borra campos media/overlays y archivos Storage. */
    suspend fun deleteMessageWithCleanup(conversationId: String, messageId: String): Result<Unit> = runCatching {
        val document = db.messagingThread(conversationId)
            .messagingMessages.document(messageId).get().await()
        if (!document.exists()) error("Mensaje no encontrado")
        val data = document.data.orEmpty()
        val mediaResources = listOfNotNull(
            data["mediaObjectPath"] as? String,
            data["thumbnailObjectPath"] as? String,
            data["mediaUrl"] as? String,
            data["thumbnailUrl"] as? String,
        ).filter { it.isNotEmpty() }

        document.reference.update(
            mapOf(
                "isDeleted" to true,
                "deletedAt" to FieldValue.serverTimestamp(),
                "content" to FieldValue.delete(),
                "mediaUrl" to FieldValue.delete(),
                "thumbnailUrl" to FieldValue.delete(),
                "mediaObjectPath" to FieldValue.delete(),
                "thumbnailObjectPath" to FieldValue.delete(),
                "mediaEncryption" to FieldValue.delete(),
                "thumbnailEncryption" to FieldValue.delete(),
                "textOverlayLive" to FieldValue.delete(),
                "textOverlays" to FieldValue.delete(),
                "stickers" to FieldValue.delete(),
                "drawingData" to FieldValue.delete(),
            ),
        ).await()
        LocalPersistenceService.markMessageDeletedForEveryoneAsync(conversationId, messageId)
        if (mediaResources.isNotEmpty()) {
            deleteMediaFiles(mediaResources)
        }
    }

    suspend fun deleteMessageForMe(conversationId: String, messageId: String, userId: String): Result<Unit> = runCatching {
        db.messagingThread(conversationId).messagingMessages.document(messageId)
            .update("deletedFor", FieldValue.arrayUnion(userId))
            .await()
    }

    suspend fun deleteConversationsBetweenUsers(user1Id: String, user2Id: String): Result<Unit> = runCatching {
        val conversations = db.collection("conversations")
            .whereArrayContains("participants", user1Id)
            .get()
            .await()
            .documents
            .filter { document -> (document.get("participants") as? List<*>)?.filterIsInstance<String>()?.contains(user2Id) == true }
        if (conversations.isEmpty()) return@runCatching
        val batch = db.batch()
        conversations.forEach { document ->
            batch.update(
                document.reference,
                mapOf(
                    "deletedFor" to FieldValue.arrayUnion(user1Id),
                    "lastDeletedAt.$user1Id" to FieldValue.serverTimestamp(),
                ),
            )
        }
        batch.commit().await()
        conversations.forEach { refreshPagedDirectConversation(it.id) }
    }

    // VanishMode → ChatServiceVanishMode.kt (≡ ChatService+VanishMode.swift)

    /**
     * ≡ `fetchConversations(for:)` — incluye archivadas; auto-restaura `deletedFor`
     * si hay actividad tras `lastDeletedAt`; pobla cutoffs y archived set.
     */
    fun fetchConversations(
        userId: String,
        onUpdate: (Result<List<Conversation>>) -> Unit,
    ) {
        inboxOnUpdate = onUpdate
        if (inboxUserId == userId && conversationsListener != null && groupConversationsListener != null) {
            lastPublishedInbox?.let { onUpdate(Result.success(it)) }
            return
        }

        val staleKeys = activeListeners.keys.filter {
            it.startsWith("conversations_") && it != "conversations_$userId"
        }
        for (key in staleKeys) {
            activeListeners.remove(key)?.remove()
        }

        val listenerKey = "conversations_$userId"
        activeListeners.remove(listenerKey)?.remove()
        conversationsListener?.remove()
        conversationsListener = null

        groupConversationsListener?.remove()
        val generation = ++inboxGeneration
        var directRevision = 0
        inboxUserId = userId
        hasDirectInbox = false
        hasGroupInbox = false
        directInbox = emptyList()
        groupInbox = emptyList()
        lastPublishedInbox = null
        _publishedInbox.value = null
        groupInboxRevision = 0
        resetDirectInboxPaging()
        // Sin MetadataChanges.INCLUDE: solo cambios de documentos. La única dependencia real era
        // el paso caché-vacía → servidor-vacío (sin eventos de doc); se cubre con una lectura de
        // servidor puntual en [confirmEmptyInboxFromServer].
        val groupQuery = db.collection("groupConversations").whereArrayContains("participants", userId)
        groupConversationsListener = groupQuery
            .addSnapshotListener { snapshot, error ->
                if (generation != inboxGeneration || FirebaseAuth.getInstance().currentUser?.uid != userId) return@addSnapshotListener
                if (error != null) {
                    inboxOnUpdate?.invoke(Result.failure(error))
                    return@addSnapshotListener
                }
                if (snapshot == null) return@addSnapshotListener
                forgetRemovedInboxPreviews(snapshot)
                if (snapshot.metadata.isFromCache && snapshot.isEmpty) {
                    confirmEmptyInboxFromServer(groupQuery, generation, userId) {
                        groupInbox = emptyList()
                        hasGroupInbox = true
                        publishInbox()
                    }
                    return@addSnapshotListener
                }
                val revision = ++groupInboxRevision
                com.moments.android.views.messaging.groups.GroupDirectory.groups.value = snapshot?.documents.orEmpty()
                    .map(com.moments.android.views.messaging.groups.GroupConversation::from).associateBy { it.id }
                scope.launch {
                    val parsed = snapshot?.documents.orEmpty().mapNotNull { doc ->
                        val data = doc.data.orEmpty()
                        @Suppress("UNCHECKED_CAST")
                        val cutoff = (data["lastDeletedAt"] as? Map<String, *>)?.get(userId) as? Timestamp
                        val latest = data["timestamp"] as? Timestamp
                        if (userId in (data["deletedFor"] as? List<*>).orEmpty() && (cutoff == null || latest == null || latest <= cutoff)) null
                        else parseConversation(doc.id, data, userId)?.also { conversation ->
                            rememberHistoryCutoffs(
                                doc.id,
                                conversation.deletedAtCutoff(userId),
                                conversation.memberJoinedAt?.get(userId),
                            )
                        }
                    }
                    val hydrated = hydrateConversationPreviews(parsed)
                    withContext(Dispatchers.Main) {
                        if (generation == inboxGeneration && revision == groupInboxRevision && FirebaseAuth.getInstance().currentUser?.uid == userId) {
                            groupInbox = hydrated
                            hasGroupInbox = true
                            publishInbox()
                        }
                    }
                }
            }
        // Ventana viva de INBOX_DIRECT_LIMIT; las más antiguas llegan con
        // [loadMoreDirectConversations] al final de la lista (misma consulta y orden).
        val directQuery = directInboxQuery(userId)
            .limit(INBOX_DIRECT_LIMIT)
        val listener = directQuery
            .addSnapshotListener { snapshot, error ->
                if (generation != inboxGeneration || FirebaseAuth.getInstance().currentUser?.uid != userId) return@addSnapshotListener
                if (error == null && snapshot == null) return@addSnapshotListener
                if (snapshot != null) forgetRemovedInboxPreviews(snapshot)
                if (error == null && snapshot != null && snapshot.metadata.isFromCache && snapshot.isEmpty) {
                    confirmEmptyInboxFromServer(directQuery, generation, userId) {
                        directInbox = emptyList()
                        directLiveIds = emptySet()
                        directLiveLastDocument = null
                        directLiveWindowFull = false
                        hasDirectInbox = true
                        publishInbox()
                    }
                    return@addSnapshotListener
                }
                val revision = ++directRevision
                val docs = snapshot?.documents.orEmpty()
                val liveIds = docs.map { it.id }.toSet()
                val isWindowFull = docs.size >= INBOX_DIRECT_LIMIT
                // Con páginas antiguas cargadas, lo que sale por abajo de la ventana pasa a ellas.
                val pushedOut = if (snapshot != null && directPagingStarted && isWindowFull) {
                    documentsPushedOutOfInboxWindow(snapshot, liveIds)
                } else {
                    emptyList()
                }
                scope.launch {
                    if (error != null) {
                        withContext(Dispatchers.Main) {
                            if (generation == inboxGeneration && FirebaseAuth.getInstance().currentUser?.uid == userId) {
                                inboxOnUpdate?.invoke(Result.failure(error))
                            }
                        }
                        return@launch
                    }
                    if (pushedOut.isNotEmpty()) {
                        val rescued = hydrateConversationPreviews(ingestDirectInboxDocuments(pushedOut, userId).first)
                        withContext(Dispatchers.Main) {
                            if (generation == inboxGeneration) insertOlderDirect(rescued, excluding = liveIds)
                        }
                    }
                    val (conversations, _) = ingestDirectInboxDocuments(docs, userId)
                    val hydrated = hydrateConversationPreviews(conversations)
                    withContext(Dispatchers.Main) {
                        if (generation != inboxGeneration || revision != directRevision || FirebaseAuth.getInstance().currentUser?.uid != userId) return@withContext
                        directInbox = hydrated
                        directLiveIds = liveIds
                        directLiveLastDocument = docs.lastOrNull()
                        directLiveWindowFull = isWindowFull
                        liveIds.forEach { directOlder.remove(it) }
                        hasDirectInbox = true
                        publishInbox()
                    }
                }
            }

        activeListeners[listenerKey] = listener
        conversationsListener = listener
    }

    /** Consulta del inbox directo: la comparten la ventana viva y las páginas antiguas. */
    private fun directInboxQuery(userId: String): Query =
        db.collection("conversations")
            .whereArrayContains("participants", userId)
            .orderBy("timestamp", Query.Direction.DESCENDING)

    /**
     * Convierte documentos de `conversations` en filas del inbox con los mismos filtros para la
     * ventana viva y las páginas antiguas: borradas para mí (salvo auto-restauración por mensaje
     * nuevo tras `lastDeletedAt`) y datos incompletos. Devuelve también las archivadas.
     */
    private suspend fun ingestDirectInboxDocuments(
        docs: List<com.google.firebase.firestore.DocumentSnapshot>,
        userId: String,
    ): Pair<List<Conversation>, Set<String>> {
        val conversations = mutableListOf<Conversation>()
        val archivedIds = mutableSetOf<String>()
        val toRestore = mutableListOf<com.google.firebase.firestore.DocumentReference>()

        for (doc in docs) {
            val data = doc.data ?: continue
            @Suppress("UNCHECKED_CAST")
            val deletedFor = (data["deletedFor"] as? List<*>)?.filterIsInstance<String>().orEmpty()
            val isDeletedForMe = userId in deletedFor

            @Suppress("UNCHECKED_CAST")
            val lastDeletedAtMap = data["lastDeletedAt"] as? Map<String, *>
            val myDeletedAt = (lastDeletedAtMap?.get(userId) as? Timestamp)?.toDate()

            if (isDeletedForMe) {
                val lastMsgTimestamp = (data["timestamp"] as? Timestamp)?.toDate()
                if (lastMsgTimestamp != null && myDeletedAt != null && lastMsgTimestamp.after(myDeletedAt)) {
                    toRestore += doc.reference
                } else {
                    continue
                }
            }

            val conversation = parseConversation(doc.id, data, userId) ?: continue
            @Suppress("UNCHECKED_CAST")
            val archivedByUserIds = (data["archivedByUserIds"] as? List<*>)
                ?.filterIsInstance<String>().orEmpty()
            if (userId in archivedByUserIds) {
                archivedIds += doc.id
            }
            conversations += conversation
        }

        for (conversation in conversations) {
            val convId = conversation.id ?: continue
            rememberHistoryCutoffs(convId, conversation.deletedAtCutoff(userId), null)
        }

        for (ref in toRestore) {
            runCatching {
                ref.update("deletedFor", FieldValue.arrayRemove(userId)).await()
            }
        }

        conversations.sortByDescending { it.timestamp }
        return conversations to archivedIds
    }

    /** Ventana viva del inbox directo (ver [fetchConversations]). */
    private const val INBOX_DIRECT_LIMIT = 200L

    /** Conversaciones por página antigua del inbox directo. */
    private const val INBOX_OLDER_PAGE_SIZE = 30L

    // MARK: - Páginas antiguas del inbox directo
    // Solo se tocan en el hilo principal (callbacks del listener y withContext(Main)).

    /** Ids crudos de la ventana viva, incluidas las filtradas: su copia antigua nunca reaparece. */
    private var directLiveIds: Set<String> = emptySet()
    private var directLiveLastDocument: com.google.firebase.firestore.DocumentSnapshot? = null
    private var directLiveWindowFull = false
    /** Conversaciones de páginas antiguas (lecturas puntuales), por id. */
    private val directOlder = LinkedHashMap<String, Conversation>()
    private var directOlderCursor: com.google.firebase.firestore.DocumentSnapshot? = null
    /** Desde la primera página, lo que sale por abajo de la ventana pasa a [directOlder]. */
    private var directPagingStarted = false
    private var directReachedEnd = false
    private var directLoadingOlder = false

    private fun resetDirectInboxPaging() {
        directLiveIds = emptySet()
        directLiveLastDocument = null
        directLiveWindowFull = false
        directOlder.clear()
        directOlderCursor = null
        directPagingStarted = false
        directReachedEnd = false
        directLoadingOlder = false
    }

    fun directInboxHasMore(userId: String): Boolean =
        inboxUserId == userId && hasDirectInbox && directLiveWindowFull && !directReachedEnd

    /** Ventana viva + páginas antiguas sin duplicados; la versión viva siempre gana. */
    private fun mergedDirectInbox(): List<Conversation> {
        val olderOnly = directOlder.filterKeys { it !in directLiveIds }.values
        if (olderOnly.isEmpty()) return directInbox
        return (directInbox + olderOnly).sortedByDescending { it.timestamp }
    }

    private fun insertOlderDirect(conversations: List<Conversation>, excluding: Set<String>) {
        for (conversation in conversations) {
            val id = conversation.id?.takeIf { it.isNotEmpty() } ?: continue
            if (id in excluding) continue
            directOlder[id] = conversation
        }
    }

    /**
     * Documentos que salieron por abajo de una ventana viva llena porque otra conversación subió.
     * Un borrado real deja huecos por arriba del suelo y no se rescata.
     */
    private fun documentsPushedOutOfInboxWindow(
        snapshot: com.google.firebase.firestore.QuerySnapshot,
        liveIds: Set<String>,
    ): List<com.google.firebase.firestore.DocumentSnapshot> {
        val windowFloor = (snapshot.documents.lastOrNull()?.get("timestamp") as? Timestamp) ?: return emptyList()
        return snapshot.documentChanges
            .filter { it.type == com.google.firebase.firestore.DocumentChange.Type.REMOVED }
            .map { it.document }
            .filter { doc ->
                val timestamp = doc.get("timestamp") as? Timestamp
                doc.id !in liveIds && timestamp != null && timestamp <= windowFloor
            }
    }

    /**
     * Trae la siguiente página antigua del inbox directo (`startAfter` del último documento
     * cargado) y la republica fusionada con la ventana viva. `true` si se añadió una página.
     */
    suspend fun loadMoreDirectConversations(userId: String): Boolean = withContext(Dispatchers.Main) {
        if (directLoadingOlder || !directInboxHasMore(userId)) return@withContext false
        val cursor = directOlderCursor ?: directLiveLastDocument ?: return@withContext false
        val generation = inboxGeneration
        directLoadingOlder = true
        directPagingStarted = true
        try {
            val documents = runCatching {
                directInboxQuery(userId)
                    .startAfter(cursor)
                    .limit(INBOX_OLDER_PAGE_SIZE)
                    .get()
                    .await()
                    .documents
            }.getOrNull() ?: return@withContext false
            if (generation != inboxGeneration || FirebaseAuth.getInstance().currentUser?.uid != userId) return@withContext false
            val hydrated = withContext(Dispatchers.IO) {
                hydrateConversationPreviews(ingestDirectInboxDocuments(documents, userId).first)
            }
            if (generation != inboxGeneration || FirebaseAuth.getInstance().currentUser?.uid != userId) return@withContext false
            documents.lastOrNull()?.let { directOlderCursor = it }
            if (documents.size < INBOX_OLDER_PAGE_SIZE) directReachedEnd = true
            insertOlderDirect(hydrated, excluding = directLiveIds)
            publishInbox()
            true
        } finally {
            if (generation == inboxGeneration) directLoadingOlder = false
        }
    }

    /**
     * Las páginas antiguas son lecturas puntuales: tras fijar, silenciar, archivar, marcar o
     * borrar una de ellas se relee su documento para que el siguiente snapshot vivo no la revierta.
     */
    private fun refreshPagedDirectConversation(conversationId: String) {
        scope.launch(Dispatchers.Main) {
            if (conversationId !in directOlder) return@launch
            val userId = inboxUserId ?: return@launch
            val generation = inboxGeneration
            val snapshot = runCatching {
                db.collection("conversations").document(conversationId).get().await()
            }.getOrNull() ?: return@launch
            val refreshed = withContext(Dispatchers.IO) {
                if (!snapshot.exists()) return@withContext null
                ingestDirectInboxDocuments(listOf(snapshot), userId).first.firstOrNull()
                    ?.takeIf { userId in it.participants }
                    ?.let { hydrateConversationPreviews(listOf(it)).firstOrNull() }
            }
            if (generation != inboxGeneration || conversationId !in directOlder) return@launch
            if (refreshed == null) directOlder.remove(conversationId) else directOlder[conversationId] = refreshed
            publishInbox()
        }
    }

    /**
     * Snapshot de caché vacío: confirmar contra servidor. Sin INCLUDE no llega evento si el
     * servidor también está vacío, y la bandeja se quedaría esperando.
     */
    private fun confirmEmptyInboxFromServer(
        query: Query,
        generation: Int,
        userId: String,
        onEmpty: () -> Unit,
    ) {
        scope.launch {
            val serverEmpty = runCatching {
                query.get(com.google.firebase.firestore.Source.SERVER).await().isEmpty
            }.getOrNull() ?: return@launch
            if (!serverEmpty) return@launch // llegará como cambio de documentos
            withContext(Dispatchers.Main) {
                if (generation == inboxGeneration && FirebaseAuth.getInstance().currentUser?.uid == userId) onEmpty()
            }
        }
    }

    /** documentChanges REMOVED → olvidar su preview cacheada. */
    private fun forgetRemovedInboxPreviews(snapshot: com.google.firebase.firestore.QuerySnapshot) {
        snapshot.documentChanges
            .filter { it.type == com.google.firebase.firestore.DocumentChange.Type.REMOVED }
            .forEach { inboxPreviewCache.remove(it.document.id) }
    }

    fun stopConversationsListener() {
        inboxPreviewCache.clear()
        inboxGeneration += 1
        groupConversationsListener?.remove()
        groupConversationsListener = null
        conversationsListener?.remove()
        conversationsListener = null
        val keys = activeListeners.keys.filter { it.startsWith("conversations_") || it.startsWith("group_conversations_") }
        for (key in keys) {
            activeListeners.remove(key)?.remove()
        }
        inboxUserId = null
        inboxOnUpdate = null
        lastPublishedInbox = null
        _publishedInbox.value = null
        hasDirectInbox = false
        hasGroupInbox = false
        directInbox = emptyList()
        groupInbox = emptyList()
        resetDirectInboxPaging()
    }

    private fun publishInbox() {
        val userId = inboxUserId ?: return
        if (FirebaseAuth.getInstance().currentUser?.uid != userId) return
        if (!hasDirectInbox || !hasGroupInbox) return
        val merged = (mergedDirectInbox() + groupInbox).sortedByDescending { it.timestamp }
        archivedConversationIds = merged.filter { it.isArchived(userId) }.mapNotNull { it.id }.toSet()
        lastPublishedInbox = merged
        _publishedInbox.value = merged
        scope.launch { LocalPersistenceService.saveConversationsAsync(merged, sync = true) }
        inboxOnUpdate?.invoke(Result.success(merged))
    }

    // MARK: - Inbox preview hydration (≡ hydrateConversationPreviews / resolveLatest…)

    private data class ConversationLatestSnapshot(
        val preview: String,
        val timestamp: Date?,
        val senderId: String?,
        val messageType: MessageType?,
        val viewOncePending: Boolean,
    )

    /**
     * Preview resuelta por conversación + firma de los campos del documento de los que depende.
     * Solo se vuelve a resolver (lectura de mensajes + descifrado) cuando la firma cambia, es decir,
     * cuando cambió el último mensaje: el resto de snapshots de la bandeja no tocan red.
     */
    private val inboxPreviewCache = ConcurrentHashMap<String, Pair<String, ConversationLatestSnapshot>>()

    private fun inboxPreviewSignature(conversation: Conversation): String {
        val uid = FirebaseAuth.getInstance().currentUser?.uid.orEmpty()
        val previewEnabled = MomentsApplication.instance?.let { ctx ->
            conversation.id?.let { ChatPreviewPrivacy.isUserPreviewEnabled(ctx, it) }
        } ?: true
        return listOf(
            conversation.timestamp.time,
            conversation.lastMessage,
            conversation.lastMessageSenderId,
            conversation.lastMessageType?.raw,
            conversation.readStatus[uid],
            conversation.deletedAtCutoff(uid)?.time,
            previewEnabled,
        ).joinToString("|")
    }

    private suspend fun cachedLatestConversationSnapshot(conversation: Conversation): ConversationLatestSnapshot {
        val id = conversation.id ?: return resolveLatestConversationSnapshot(conversation)
        val signature = inboxPreviewSignature(conversation)
        inboxPreviewCache[id]?.let { (cachedSignature, cached) ->
            if (cachedSignature == signature) return cached
        }
        val resolved = resolveLatestConversationSnapshot(conversation)
        inboxPreviewCache[id] = signature to resolved
        return resolved
    }

    private suspend fun hydrateConversationPreviews(
        conversations: List<Conversation>,
    ): List<Conversation> {
        if (conversations.isEmpty()) return emptyList()
        return conversations.map { conversation ->
            val snapshot = cachedLatestConversationSnapshot(conversation)
            val resolvedTimestamp = resolvedConversationTimestamp(conversation, snapshot.timestamp)
            val resolvedSenderId = resolvedLastMessageSenderId(
                conversation,
                snapshot.timestamp,
                snapshot.senderId,
            )
            conversation.copy(
                lastMessage = snapshot.preview,
                timestamp = resolvedTimestamp,
                lastMessageSenderId = resolvedSenderId,
                lastMessageType = snapshot.messageType ?: conversation.lastMessageType,
                lastMessageViewOncePending = snapshot.viewOncePending,
            )
        }
    }

    private suspend fun resolvedConversationTimestamp(
        conversation: Conversation,
        latestMessageTimestamp: Date?,
    ): Date {
        var best = conversation.timestamp
        if (latestMessageTimestamp != null && latestMessageTimestamp.after(best)) {
            best = latestMessageTimestamp
        }
        val conversationId = conversation.id
        if (conversationId != null) {
            val localTimestamp = LocalPersistenceService.lastMessageTimestampAsync(conversationId)
            if (localTimestamp != null && localTimestamp.after(best)) {
                best = localTimestamp
            }
        }
        return best
    }

    private fun resolvedLastMessageSenderId(
        conversation: Conversation,
        latestMessageTimestamp: Date?,
        latestMessageSenderId: String?,
    ): String? {
        if (latestMessageTimestamp != null && latestMessageTimestamp.after(conversation.timestamp)) {
            return latestMessageSenderId ?: conversation.lastMessageSenderId
        }
        return conversation.lastMessageSenderId ?: latestMessageSenderId
    }

    private fun viewOncePendingInSnapshot(
        messageType: MessageType,
        messageSenderId: String?,
        messageData: Map<String, Any?>,
    ): Boolean {
        val currentUserId = FirebaseAuth.getInstance().currentUser?.uid ?: return false
        if (!messageType.isViewOnce) return false
        val senderId = messageSenderId ?: return false
        if (senderId == currentUserId) return false
        @Suppress("UNCHECKED_CAST")
        val viewedBy = (messageData["viewedBy"] as? List<*>)?.filterIsInstance<String>().orEmpty()
        return currentUserId !in viewedBy
    }

    private fun fallbackViewOncePending(conversation: Conversation): Boolean {
        val type = conversation.lastMessageType ?: return false
        if (!type.isViewOnce) return false
        val currentUserId = FirebaseAuth.getInstance().currentUser?.uid ?: return false
        if (conversation.lastMessageSenderId == currentUserId) return false
        return !(conversation.readStatus[currentUserId] ?: true)
    }

    private fun makeConversationSnapshot(
        preview: String,
        timestamp: Date?,
        senderId: String?,
        messageType: MessageType?,
        messageData: Map<String, Any?>? = null,
        fallbackConversation: Conversation? = null,
    ): ConversationLatestSnapshot {
        val pending = when {
            messageType != null && messageData != null ->
                viewOncePendingInSnapshot(messageType, senderId, messageData)
            fallbackConversation != null -> fallbackViewOncePending(fallbackConversation)
            else -> false
        }
        return ConversationLatestSnapshot(preview, timestamp, senderId, messageType, pending)
    }

    private suspend fun resolveLatestConversationSnapshot(
        conversation: Conversation,
    ): ConversationLatestSnapshot {
        val conversationId = conversation.id
            ?: return makeConversationSnapshot(
                preview = conversation.lastMessage.orEmpty(),
                timestamp = null,
                senderId = null,
                messageType = conversation.lastMessageType,
                fallbackConversation = conversation,
            )

        val ctx = MomentsApplication.instance
        val previewEnabled = if (ctx != null) {
            ChatPreviewPrivacy.isUserPreviewEnabled(ctx, conversationId)
        } else {
            true
        }
        if (!previewEnabled) {
            return makeConversationSnapshot(
                preview = conversation.lastMessage.orEmpty(),
                timestamp = null,
                senderId = null,
                messageType = conversation.lastMessageType,
                fallbackConversation = conversation,
            )
        }

        // El documento ya trae lastMessageType/lastMessageSenderId: para tipos cuyo preview es
        // neutro no hace falta leer mensajes. La query de 5 queda como fallback (texto, avisos,
        // historias compartidas o documento sin esos campos).
        val docType = conversation.lastMessageType
        if (docType != null && conversation.lastMessageSenderId != null &&
            docType != MessageType.TEXT &&
            docType != MessageType.CHAT_NOTICE &&
            docType != MessageType.SHARED_STORY
        ) {
            return makeConversationSnapshot(
                preview = neutralConversationPreview(docType),
                timestamp = null,
                senderId = conversation.lastMessageSenderId,
                messageType = docType,
                fallbackConversation = conversation,
            )
        }

        return try {
            val snapshot = db.messagingThread(conversationId)
                .messagingMessages
                .applyingHistoryCutoff(resolvedHistoryCutoff(conversationId))
                .orderBy("timestamp", Query.Direction.DESCENDING)
                .limit(5)
                .get()
                .await()

            for (document in snapshot.documents) {
                val data = document.data ?: continue
                if (data["isDeleted"] == true) continue
                val rawType = data["type"] as? String ?: continue
                val messageType = MessageType.from(rawType)
                val messageTimestamp = (data["timestamp"] as? Timestamp)?.toDate()
                val messageSenderId = data["senderId"] as? String
                val isVanishMessage = ChatPreviewPrivacy.isVanishModeMessage(data)
                if (!ChatPreviewPrivacy.shouldRevealPreview(conversationId, isVanishMessage)) {
                    return makeConversationSnapshot(
                        preview = neutralConversationPreview(messageType),
                        timestamp = messageTimestamp,
                        senderId = messageSenderId,
                        messageType = messageType,
                        messageData = data,
                    )
                }
                when (messageType) {
                    MessageType.TEXT -> {
                        val encryptedContent = data["content"] as? String
                        if (encryptedContent.isNullOrEmpty()) continue
                        val decrypted = decryptMessageContentOrNull(encryptedContent, conversationId)?.trim()
                            ?: undecryptableMessagePlaceholder()
                        if (decrypted.isEmpty()) continue
                        return makeConversationSnapshot(
                            preview = decrypted,
                            timestamp = messageTimestamp,
                            senderId = messageSenderId,
                            messageType = messageType,
                            messageData = data,
                        )
                    }
                    MessageType.CHAT_NOTICE -> {
                        val noticeText = chatNoticePreviewText(data["content"] as? String ?: "")
                        if (noticeText.isEmpty()) continue
                        return makeConversationSnapshot(
                            preview = noticeText,
                            timestamp = messageTimestamp,
                            senderId = messageSenderId,
                            messageType = messageType,
                            messageData = data,
                        )
                    }
                    MessageType.SHARED_STORY -> {
                        @Suppress("UNCHECKED_CAST")
                        val sharedData = data["sharedStoryData"] as? Map<String, String>
                        val currentUserId = FirebaseAuth.getInstance().currentUser?.uid
                        val isOutgoing = messageSenderId == currentUserId
                        val preview = ctx?.let {
                            sharedStoryConversationPreview(it, sharedData, isOutgoing)
                        } ?: neutralConversationPreview(messageType)
                        return makeConversationSnapshot(
                            preview = preview,
                            timestamp = messageTimestamp,
                            senderId = messageSenderId,
                            messageType = messageType,
                            messageData = data,
                        )
                    }
                    else -> return makeConversationSnapshot(
                        preview = neutralConversationPreview(messageType),
                        timestamp = messageTimestamp,
                        senderId = messageSenderId,
                        messageType = messageType,
                        messageData = data,
                    )
                }
            }
            makeConversationSnapshot(
                preview = conversation.lastMessage.orEmpty(),
                timestamp = null,
                senderId = null,
                messageType = conversation.lastMessageType,
                fallbackConversation = conversation,
            )
        } catch (_: Exception) {
            makeConversationSnapshot(
                preview = conversation.lastMessage.orEmpty(),
                timestamp = null,
                senderId = null,
                messageType = conversation.lastMessageType,
                fallbackConversation = conversation,
            )
        }
    }

    /** ≡ `EnhancedMessage.chatNoticePreviewText(for:)`. */
    private fun chatNoticePreviewText(token: String): String {
        if (VanishMessageTimer.parseEnabledNotice(token) != null || token == "chat.vanish.enabled") {
            return "Disappearing messages on"
        }
        if (token == VanishMessageTimer.DISABLED_NOTICE_TOKEN || token == "chat.vanish.disabled") {
            return "Disappearing messages off"
        }
        if (token == VanishMessageTimer.SCREENSHOT_NOTICE_TOKEN) return "Screenshot"
        if (token == VanishMessageTimer.SCREEN_RECORDING_NOTICE_TOKEN) return "Screen recording"
        return ""
    }

    fun parseConversation(
        id: String,
        data: Map<String, Any?>,
        viewerId: String,
    ): Conversation? {
        @Suppress("UNCHECKED_CAST")
        val participants = (data["participants"] as? List<*>)?.filterIsInstance<String>().orEmpty()
        if (participants.isEmpty()) return null
        val timestamp = when (val ts = data["timestamp"]) {
            is Timestamp -> ts.toDate()
            is Date -> ts
            else -> return null
        }
        @Suppress("UNCHECKED_CAST")
        val readStatus = (data["readStatus"] as? Map<String, Boolean>).orEmpty()
        val otherId = participants.firstOrNull { it != viewerId }.orEmpty()
        val encryptionVersion = data["encryptionVersion"] as? String
        val appContext = MomentsApplication.instance
        val lastMessage = if (appContext != null) {
            sanitizedConversationPreview(appContext, data["lastMessage"] as? String, encryptionVersion)
        } else {
            sanitizedConversationPreview(
                data["lastMessage"] as? String,
                encryptionVersion,
                neutralTextPreview = "New message",
            )
        }

        @Suppress("UNCHECKED_CAST")
        val participantData = data["participantData"] as? Map<String, Map<String, Any?>>
        val otherData = participantData?.get(otherId)
        val cached = UserCacheService.getCachedUser(otherId)
        val username = (otherData?.get("username") as? String)
            ?: cached?.username
            ?: (data["otherParticipantUsername"] as? String)
            ?: "User"
        val avatar = (otherData?.get("profileImagePath") as? String)
            ?: cached?.profileImagePath
            ?: (data["otherParticipantProfileImagePath"] as? String)

        @Suppress("UNCHECKED_CAST")
        val pinnedByUserIds = (data["pinnedByUserIds"] as? List<*>)?.filterIsInstance<String>().orEmpty()
        val legacyPinnedBy = data["pinnedBy"] as? String
        val legacyIsPinned = data["isPinned"] as? Boolean ?: false
        val isPinned = viewerId in pinnedByUserIds || (legacyIsPinned && legacyPinnedBy == viewerId)

        @Suppress("UNCHECKED_CAST")
        val mutedByUserIds = (data["mutedByUserIds"] as? List<*>)?.filterIsInstance<String>().orEmpty()
        val legacyMutedBy = data["mutedBy"] as? String
        val legacyIsMuted = data["isMuted"] as? Boolean ?: false
        val isMuted = viewerId in mutedByUserIds || (legacyIsMuted && legacyMutedBy == viewerId)

        @Suppress("UNCHECKED_CAST")
        val archivedByUserIds = (data["archivedByUserIds"] as? List<*>)?.filterIsInstance<String>().orEmpty()

        fun timestampMap(key: String): Map<String, Date>? {
            @Suppress("UNCHECKED_CAST")
            val raw = data[key] as? Map<String, *> ?: return null
            val mapped = raw.mapNotNull { (k, v) ->
                val date = when (v) {
                    is Timestamp -> v.toDate()
                    is Date -> v
                    else -> null
                }
                date?.let { k to it }
            }.toMap()
            return mapped.takeIf { it.isNotEmpty() }
        }

        @Suppress("UNCHECKED_CAST")
        val lastReactionRaw = data["lastMessageReaction"] as? Map<*, *>
        val lastReaction = lastReactionRaw?.let { raw ->
            val messageId = raw["messageId"] as? String ?: return@let null
            val emoji = raw["emoji"] as? String ?: return@let null
            val byUserId = raw["byUserId"] as? String ?: return@let null
            ConversationLastMessageReaction(messageId, emoji, byUserId)
        }

        return Conversation(
            id = id,
            participants = participants,
            groupMemberNames = if (com.moments.android.services.messaging.GroupChatScope.isGroup(id)) participantData.orEmpty().mapValues { (_, value) -> value["username"] as? String ?: "" } else emptyMap(),
            lastMessage = lastMessage,
            timestamp = timestamp,
            readStatus = readStatus,
            otherParticipantId = if (com.moments.android.services.messaging.GroupChatScope.isGroup(id)) "" else otherId,
            otherParticipantUsername = if (com.moments.android.services.messaging.GroupChatScope.isGroup(id)) data["groupName"] as? String else username,
            otherParticipantProfileImagePath = if (com.moments.android.services.messaging.GroupChatScope.isGroup(id)) data["groupImagePath"] as? String else avatar,
            isPinned = isPinned,
            pinnedByUserIds = pinnedByUserIds,
            pinnedBy = legacyPinnedBy,
            isMuted = isMuted,
            mutedByUserIds = mutedByUserIds,
            mutedUntil = timestampMap("mutedUntil"),
            mutedBy = legacyMutedBy,
            archivedByUserIds = archivedByUserIds,
            encryptionVersion = encryptionVersion,
            conversationKeyVersion = (data["conversationKeyVersion"] as? Number)?.toInt(),
            wrappedKeys = parseWrappedKeys(data["wrappedKeys"]),
            readReceiptPreferences = (data["readReceiptPreferences"] as? Map<String, Boolean>),
            forwardingPreferences = (data["forwardingPreferences"] as? Map<String, Boolean>),
            buzzPreferences = (data["buzzPreferences"] as? Map<String, Boolean>),
            lastDeletedAt = timestampMap("lastDeletedAt"),
            memberJoinedAt = timestampMap("memberJoinedAt"),
            lastReadAt = timestampMap("lastReadAt"),
            vanishModeActive = data["vanishModeActive"] as? Boolean ?: false,
            vanishModeEnabledBy = data["vanishModeEnabledBy"] as? String,
            vanishModeEnabledAt = (data["vanishModeEnabledAt"] as? Timestamp)?.toDate(),
            vanishMessageTimer = data["vanishMessageTimer"] as? String
                ?: VanishMessageTimer.DEFAULT.raw,
            vanishSettingsNoticeMessageId = data["vanishSettingsNoticeMessageId"] as? String,
            vanishDisabledNoticeMessageId = data["vanishDisabledNoticeMessageId"] as? String,
            lastMessageSenderId = data["lastMessageSenderId"] as? String,
            lastMessageSeenAt = timestampMap("lastMessageSeenAt"),
            lastMessageReaction = lastReaction,
            lastMessageType = (data["lastMessageType"] as? String)?.let(MessageType::from),
        )
    }

    @Suppress("UNCHECKED_CAST")
    private fun parseWrappedKeys(raw: Any?): Map<String, WrappedConversationKey>? {
        val map = raw as? Map<String, Any?> ?: return null
        val parsed = map.mapNotNull { (uid, value) ->
            val keyMap = value as? Map<String, Any?> ?: return@mapNotNull null
            WrappedConversationKey.from(keyMap)?.let { uid to it }
        }.toMap()
        return parsed.takeIf { it.isNotEmpty() }
    }
}

/**
 * Kept beside ChatService because it is the small, testable expression of that
 * same iOS service's privacy precedence.
 */
internal object ChatReadReceiptPolicy {
    fun isEnabled(globalEnabled: Boolean, conversationOverride: Boolean?): Boolean =
        conversationOverride ?: globalEnabled
}

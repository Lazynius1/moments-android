package com.moments.android.views.messaging.core

import com.moments.android.BuildConfig
import com.moments.android.debugscreenshots.ScreenshotMode
import com.moments.android.debugscreenshots.ScreenshotFixtures
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.google.firebase.auth.FirebaseAuth
import com.moments.android.MomentsApplication
import com.moments.android.R
import com.moments.android.models.AppUser
import com.moments.android.views.messaging.core.Conversation
import com.moments.android.views.messaging.core.EnhancedMessage
import com.moments.android.notifications.services.InAppActionToast
import com.moments.android.notifications.services.InAppNotificationService
import com.moments.android.services.cache.UserCacheService
import com.moments.android.services.firestore.FirestoreService
import com.moments.android.services.firestore.fetchUserProfileWithAvailability
import com.moments.android.services.firestore.fetchNewConversationSuggestions
import com.moments.android.services.firestore.searchUsersUncapped
import com.moments.android.services.messaging.LocalFirstMessagingSettings
import com.moments.android.services.messaging.MessageCatchUpService
import com.moments.android.services.messaging.DirectMessageRoute
import com.moments.android.services.messaging.MessageRequestService
import com.moments.android.services.persistence.LocalPersistenceService
import com.moments.android.services.privacy.PrivateAccountStore
import com.moments.android.views.messaging.services.ChatDraftStore
import com.moments.android.views.messaging.services.ChatScrollStateStore
import com.moments.android.views.messaging.services.ChatService
import com.moments.android.views.messaging.services.ChatSessionEngine
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import java.util.Date

/** ≡ iOS `!(readStatus[uid] ?? true)` — missing cuenta como leído. */
private fun Conversation.isUnreadFor(userId: String): Boolean =
    readStatus[userId] == false

/** Resultado de búsqueda global de mensajes (port de `GlobalMessageSearchResult`). */
data class GlobalMessageSearchResult(
    val message: EnhancedMessage,
    val conversation: Conversation,
) {
    val id: String get() = message.id
}

data class InboxParticipantState(
    val username: String,
    val imagePath: String,
    val isUnavailable: Boolean,
    val isBlockedByCurrentUser: Boolean,
)

/**
 * Port de `Views/Messaging/Core/MessagingViewModel.swift`.
 *
 * Los `@Published` de iOS son estado de Compose; los `completion:` son lambdas. El debounce de
 * búsqueda (250 ms con `DispatchWorkItem` en iOS) se hace cancelando el `Job` anterior.
 */
class MessagingViewModel(
    private val firestoreService: FirestoreService = FirestoreService(),
) : ViewModel() {

    var conversations by mutableStateOf<List<Conversation>>(emptyList()); private set
    var archivedConversations by mutableStateOf<List<Conversation>>(emptyList()); private set
    var suggestedUsers by mutableStateOf<List<AppUser>>(emptyList()); private set
    var hasUnreadMessages by mutableStateOf(false); private set
    var selectedConversation by mutableStateOf<Conversation?>(null); private set
    var errorMessage by mutableStateOf<String?>(null); private set
    var requiresMessageRequest by mutableStateOf(false); private set
    var presentationRoute by mutableStateOf<MessagingPresentationRoute?>(null)

    var filteredConversations by mutableStateOf<List<Conversation>>(emptyList()); private set
    var searchedUsers by mutableStateOf<List<AppUser>>(emptyList()); private set
    var searchedMessages by mutableStateOf<List<GlobalMessageSearchResult>>(emptyList()); private set
    var isSearchingContent by mutableStateOf(false); private set
    var participantStates by mutableStateOf<Map<String, InboxParticipantState>>(emptyMap()); private set
    var draftTexts by mutableStateOf<Map<String, String>>(emptyMap()); private set
    /** Paginación del inbox directo (ventana viva + páginas antiguas en ChatService). */
    var canLoadMoreConversations by mutableStateOf(false); private set
    var isLoadingMoreConversations by mutableStateOf(false); private set
    var loadedConversationPages by mutableStateOf(0); private set

    private var hasLoadedConversations = false
    var isLoading by mutableStateOf(true); private set

    private var isFirstFetch = true
    private var searchJob: Job? = null
    private var userSearchJob: Job? = null
    private var activeSearchQuery: String = ""
    private var activeUserSearchQuery: String = ""
    private val locallyReadConversationIds = mutableSetOf<String>()
    private val messageRequestService = MessageRequestService()
    private var targetWaitJob: Job? = null
    private val participantStateFetches = mutableSetOf<String>()
    private val participantStateFetchTimes = mutableMapOf<String, Long>()
    private val participantStateTtlMillis = 300_000L

    private val currentUserId: String? get() = FirebaseAuth.getInstance().currentUser?.uid

    private fun localized(resId: Int): String = MomentsApplication.instance?.getString(resId).orEmpty()
    private fun localized(resId: Int, vararg args: Any): String =
        MomentsApplication.instance?.getString(resId, *args).orEmpty()

    // MARK: - Carga de conversaciones

    fun start(targetConversationId: String? = null) {
        val userId = currentUserId
        if (userId == null) {
            errorMessage = localized(R.string.messaging_error_not_authenticated)
            isLoading = false
            return
        }
        fetchConversations(userId)
        maybeSelectTarget(targetConversationId)
    }

    fun fetchConversations(userId: String) {
        // Modo capturas: bandeja de demostración, sin listener ni caché local.
        if (BuildConfig.DEBUG && ScreenshotMode.isActive) {
            conversations = ScreenshotFixtures.conversations
            hasLoadedConversations = true
            hasUnreadMessages = true
            errorMessage = null
            isLoading = false
            return
        }
        if (conversations.isEmpty() && archivedConversations.isEmpty()) {
            isLoading = true
            errorMessage = null
            viewModelScope.launch {
                val cached = sortConversationsForInbox(LocalPersistenceService.loadConversationsAsync().filter { userId in it.participants })
                if (currentUserId == userId && !hasLoadedConversations && cached.isNotEmpty() && conversations.isEmpty() && archivedConversations.isEmpty()) {
                    val active = reconcilingOptimisticReadState(cached.filterNot { it.isArchived(userId) }, userId)
                    val archived = reconcilingOptimisticReadState(cached.filter { it.isArchived(userId) }, userId)
                    conversations = active
                    archivedConversations = archived
                    hasUnreadMessages = (active + archived).any { it.isUnreadFor(userId) }
                    isLoading = false
                }
            }
        }

        ChatService.fetchConversations(userId) inboxUpdate@{ result ->
            if (currentUserId != userId) return@inboxUpdate
            result.onSuccess { incoming ->
                hasLoadedConversations = true
                val filtered = incoming.filter { !it.id.isNullOrEmpty() }
                val active = reconcilingOptimisticReadState(
                    sortConversationsForInbox(filtered.filterNot { it.isArchived(userId) }),
                    userId,
                )
                val archived = reconcilingOptimisticReadState(
                    sortConversationsForInbox(filtered.filter { it.isArchived(userId) }),
                    userId,
                )
                conversations = applyingInboxSnapshot(active)
                archivedConversations = applyingInboxSnapshot(archived)
                hasUnreadMessages = (active + archived).any { it.isUnreadFor(userId) }
                canLoadMoreConversations = ChatService.directInboxHasMore(userId)
                errorMessage = null
                isLoading = false

                val shouldReplaceCache = isFirstFetch
                isFirstFetch = false
                viewModelScope.launch {
                    LocalPersistenceService.saveConversationsAsync(active + archived, sync = shouldReplaceCache)
                }

                // Como iOS: calentar las sesiones de las conversaciones más recientes para que
                // abrirlas sea inmediato (caché de ChatSessionEngine).
                ChatSessionEngine.preloadRecentSessions(active, limit = 5)

                if (LocalFirstMessagingSettings.isEnabled) {
                    MessageCatchUpService.syncRecent(active + archived)
                }
            }.onFailure { error ->
                isLoading = false
                if (conversations.isEmpty() && archivedConversations.isEmpty()) {
                    errorMessage = localized(R.string.messaging_error_load_conversations, error.message.orEmpty())
                    isLoading = false
                }
            }
        }
    }

    /** Siguiente página antigua del inbox directo; llega fusionada por [fetchConversations]. */
    fun loadMoreConversationsIfNeeded() {
        val userId = currentUserId ?: return
        if (!hasLoadedConversations || isLoadingMoreConversations || !ChatService.directInboxHasMore(userId)) return
        isLoadingMoreConversations = true
        viewModelScope.launch {
            val loaded = try {
                ChatService.loadMoreDirectConversations(userId)
            } finally {
                isLoadingMoreConversations = false
            }
            canLoadMoreConversations = ChatService.directInboxHasMore(userId)
            if (loaded) loadedConversationPages += 1
        }
    }

    // MARK: - Estado de lectura optimista

    fun markConversationReadOptimistically(conversationId: String) {
        val userId = currentUserId ?: return
        locallyReadConversationIds.add(conversationId)
        fun markRead(list: List<Conversation>) = list.map {
            if (it.id == conversationId) it.copy(readStatus = it.readStatus + (userId to true)) else it
        }
        conversations = markRead(conversations)
        archivedConversations = markRead(archivedConversations)
        hasUnreadMessages = (conversations + archivedConversations).any { it.isUnreadFor(userId) }
    }

    private fun reconcilingOptimisticReadState(list: List<Conversation>, userId: String): List<Conversation> {
        if (locallyReadConversationIds.isEmpty()) return list
        return list.map { conversation ->
            val id = conversation.id
            if (id == null || id !in locallyReadConversationIds) return@map conversation
            if (conversation.readStatus[userId] == true) {
                locallyReadConversationIds.remove(id)
                conversation
            } else {
                conversation.copy(readStatus = conversation.readStatus + (userId to true))
            }
        }
    }

    // MARK: - Orden de la bandeja

    private fun sortConversationsForInbox(list: List<Conversation>): List<Conversation> {
        val userId = currentUserId
        return list.sortedWith(
            compareByDescending<Conversation> { it.isPinned(userId) }
                .thenByDescending { hasDraft(it, userId) }
                .thenByDescending { it.timestamp },
        )
    }

    private fun hasDraft(conversation: Conversation, userId: String?): Boolean {
        val conversationId = conversation.id ?: return false
        val context = MomentsApplication.instance ?: return false
        return (draftTexts[conversationId] ?: ChatDraftStore.draft(context, conversationId, userId)).isNotBlank()
    }

    fun draftText(conversationId: String): String =
        draftTexts[conversationId] ?: ChatDraftStore.draft(conversationId)

    fun refreshDraftOrdering(conversationId: String? = null) {
        if (!conversationId.isNullOrBlank()) {
            draftTexts = draftTexts + (conversationId to ChatDraftStore.draft(conversationId))
        }
        conversations = sortConversationsForInbox(conversations)
        archivedConversations = sortConversationsForInbox(archivedConversations)
        filteredConversations = sortConversationsForInbox(filteredConversations)
    }

    /** Las keys estables conservan identidad visual; el modelo siempre refleja el último snapshot. */
    private fun applyingInboxSnapshot(incoming: List<Conversation>): List<Conversation> = incoming

    fun archivedUnreadCount(userId: String): Int =
        archivedConversations.count { it.isUnreadFor(userId) }

    // MARK: - Refresh de perfiles visibles (≡ refreshUserData / refreshVisibleUsers)

    fun loadParticipantState(conversation: Conversation, force: Boolean = false) {
        if (conversation.isGroup) return
        val userId = conversation.otherParticipantId.trim()
        if (userId.isEmpty()) return
        val now = System.currentTimeMillis()
        if (!force && participantStates[userId] != null &&
            now - (participantStateFetchTimes[userId] ?: 0L) < participantStateTtlMillis
        ) return
        // Modo capturas: perfiles de demo disponibles.
        if (BuildConfig.DEBUG && ScreenshotMode.isActive) {
            val user = ScreenshotFixtures.user(userId) ?: return
            participantStateFetchTimes[userId] = now
            participantStates = participantStates + (userId to InboxParticipantState(
                username = user.username,
                imagePath = user.profileImagePath.orEmpty(),
                isUnavailable = false,
                isBlockedByCurrentUser = false,
            ))
            return
        }
        if (!participantStateFetches.add(userId)) return

        viewModelScope.launch {
            val fetched = runCatching { firestoreService.fetchUserProfileWithAvailability(userId) }.getOrNull()
            val user = fetched?.first
            val availability = fetched?.second
                ?: com.moments.android.services.firestore.PublicProfileAvailability.AVAILABLE
            if (user != null) UserCacheService.cacheUser(user)
            val ownId = currentUserId.orEmpty()
            val currentUser: AppUser? = if (ownId.isBlank()) null else suspendCancellableCoroutine<AppUser?> { continuation ->
                UserCacheService.getUser(ownId) { continuation.resume(it) }
            }
            // La caché puede no tener los datos privados: se combina con el store de la sesión.
            val ownIsMe = PrivateAccountStore.isSignedInUser(ownId)
            if (ownIsMe) PrivateAccountStore.awaitLoaded()
            val blockedByCurrentUser = currentUser?.blockedUsers?.contains(userId) == true ||
                (ownIsMe && userId in PrivateAccountStore.blockedUsers.value)
            val blockedCurrentUser = user?.blockedUsers?.contains(ownId) == true ||
                (ownIsMe && PrivateAccountStore.hasBlockedMe(userId))
            val username = user?.username ?: conversation.otherParticipantUsername ?: localized(R.string.messaging_user_default)
            val imagePath = user?.profileImagePath ?: conversation.otherParticipantProfileImagePath.orEmpty()
            participantStateFetches.remove(userId)
            participantStateFetchTimes[userId] = System.currentTimeMillis()
            participantStates = participantStates + (userId to InboxParticipantState(
                username = username,
                imagePath = imagePath,
                isUnavailable = availability == com.moments.android.services.firestore.PublicProfileAvailability.UNAVAILABLE || blockedByCurrentUser || blockedCurrentUser,
                isBlockedByCurrentUser = blockedByCurrentUser,
            ))
            conversations = applyRefreshedParticipant(userId, username, imagePath, conversations)
            archivedConversations = applyRefreshedParticipant(userId, username, imagePath, archivedConversations)
            filteredConversations = applyRefreshedParticipant(userId, username, imagePath, filteredConversations)
        }
    }

    /** Muta solo username/avatar del participante (paridad iOS: no reconstruir el resto). */
    private fun applyRefreshedParticipant(
        userId: String,
        username: String,
        imagePath: String,
        list: List<Conversation>,
    ): List<Conversation> {
        var changed = false
        list.forEach { conversation ->
            if (!conversation.isGroup && conversation.otherParticipantId == userId) {
                if (conversation.otherParticipantUsername != username ||
                    conversation.otherParticipantProfileImagePath != imagePath
                ) {
                    conversation.otherParticipantUsername = username
                    conversation.otherParticipantProfileImagePath = imagePath
                    changed = true
                }
            }
        }
        return if (changed) list.toList() else list
    }

    fun refreshVisibleUsers() {
        val visible = conversations.filterNot { it.isGroup }.take(10)
        val ownId = currentUserId ?: return
        UserCacheService.refreshUser(ownId) {
            visible.forEach { loadParticipantState(it, force = true) }
        }
    }

    fun invalidateParticipantState(userId: String) {
        participantStates = participantStates - userId
        participantStateFetchTimes.remove(userId)
        currentUserId?.let(UserCacheService::invalidateUser)
        (conversations + archivedConversations).firstOrNull { it.otherParticipantId == userId }
            ?.let { loadParticipantState(it, force = true) }
    }

    /**
     * ≡ `applyLocalConversationState` — actualiza pin/mute/archive en memoria y reordena.
     * Usado por la UI de bandeja; los toggles con escritura Firestore siguen en [togglePinned]/[toggleMuted]/archive.
     */
    fun applyLocalConversationState(
        conversationId: String,
        isPinned: Boolean? = null,
        isMuted: Boolean? = null,
        isArchived: Boolean? = null,
    ) {
        fun updateList(list: List<Conversation>): List<Conversation> =
            sortConversationsForInbox(
                list.map { conversation ->
                    if (conversation.id == conversationId) {
                        updatingConversation(conversation, isPinned, isMuted, isArchived)
                    } else {
                        conversation
                    }
                },
            )

        if (isArchived != null) {
            if (isArchived) {
                val conversation = conversations.firstOrNull { it.id == conversationId }
                if (conversation != null) {
                    conversations = conversations.filterNot { it.id == conversationId }
                    val updated = updatingConversation(conversation, isPinned, isMuted, true)
                    archivedConversations = sortConversationsForInbox(
                        listOf(updated) + archivedConversations.filterNot { it.id == conversationId },
                    )
                }
            } else {
                val conversation = archivedConversations.firstOrNull { it.id == conversationId }
                if (conversation != null) {
                    archivedConversations = archivedConversations.filterNot { it.id == conversationId }
                    val updated = updatingConversation(conversation, isPinned, isMuted, false)
                    conversations = sortConversationsForInbox(
                        listOf(updated) + conversations.filterNot { it.id == conversationId },
                    )
                }
            }
        } else {
            conversations = updateList(conversations)
            archivedConversations = updateList(archivedConversations)
        }
        filteredConversations = updateList(filteredConversations)
        viewModelScope.launch {
            LocalPersistenceService.saveConversationsAsync(conversations + archivedConversations, sync = true)
        }
    }

    private fun updatingConversation(
        conversation: Conversation,
        isPinned: Boolean? = null,
        isMuted: Boolean? = null,
        isArchived: Boolean? = null,
    ): Conversation {
        val userId = currentUserId
        var pinnedIds = conversation.pinnedByUserIds.orEmpty().toMutableList()
        var mutedIds = conversation.mutedByUserIds.orEmpty().toMutableList()
        var archivedIds = conversation.archivedByUserIds.orEmpty().toMutableList()
        if (userId != null && userId.isNotEmpty()) {
            if (isPinned != null) {
                if (isPinned) {
                    if (userId !in pinnedIds) pinnedIds.add(userId)
                } else {
                    pinnedIds.remove(userId)
                }
            }
            if (isMuted != null) {
                if (isMuted) {
                    if (userId !in mutedIds) mutedIds.add(userId)
                } else {
                    mutedIds.remove(userId)
                }
            }
            if (isArchived != null) {
                if (isArchived) {
                    if (userId !in archivedIds) archivedIds.add(userId)
                } else {
                    archivedIds.remove(userId)
                }
            }
        }
        return conversation.copy(
            pinnedByUserIds = pinnedIds.takeIf { it.isNotEmpty() },
            mutedByUserIds = mutedIds.takeIf { it.isNotEmpty() },
            archivedByUserIds = archivedIds.takeIf { it.isNotEmpty() },
        )
    }

    fun searchConversationsAndUsers(query: String) {
        val trimmed = query.trim()
        activeSearchQuery = trimmed
        searchJob?.cancel()

        if (trimmed.isEmpty()) {
            clearSearch()
            return
        }

        isSearchingContent = true
        val lowered = trimmed.lowercase()
        val context = MomentsApplication.instance

        filteredConversations = (conversations + archivedConversations).filter { conversation ->
            val username = conversation.otherParticipantUsername?.lowercase().orEmpty()
            val lastMessage = conversation.lastMessage?.lowercase().orEmpty()
            val draft = conversation.id
                ?.let { id -> context?.let { ChatDraftStore.draft(it, id).lowercase() } }
                .orEmpty()
            username.contains(lowered) || lastMessage.contains(lowered) || draft.contains(lowered)
        }

        val existingUserIds = (conversations + archivedConversations).map { it.otherParticipantId }.toSet()
        searchJob = viewModelScope.launch {
            delay(250) // debounce, como el DispatchWorkItem de iOS
            val localMessages = globalMessageResults(trimmed)
            val users = runCatching { firestoreService.searchUsersUncapped(trimmed) }.getOrDefault(emptyList())
            if (activeSearchQuery != trimmed) return@launch
            isSearchingContent = false
            searchedMessages = localMessages
            searchedUsers = users.filter { it.id != currentUserId && it.id !in existingUserIds }
        }
    }

    fun clearSearch() {
        searchJob?.cancel()
        activeSearchQuery = ""
        filteredConversations = emptyList()
        searchedUsers = emptyList()
        searchedMessages = emptyList()
        isSearchingContent = false
    }

    /**
     * Búsqueda global sobre el caché local (100% local, como iOS: con E2E, escanear en remoto
     * obligaría a descargar y descifrar todo el historial).
     */
    private suspend fun globalMessageResults(query: String): List<GlobalMessageSearchResult> {
        val matches = LocalPersistenceService.searchMessagesGloballyAsync(query)
        if (matches.isEmpty()) return emptyList()
        val byId = (conversations + archivedConversations).mapNotNull { conv ->
            conv.id?.let { it to conv }
        }.toMap()
        return matches.mapNotNull { message ->
            byId[message.conversationId]?.let { GlobalMessageSearchResult(message, it) }
        }
    }

    // MARK: - Usuarios para conversación nueva

    fun searchUsers(query: String) {
        val trimmed = query.trim()
        activeUserSearchQuery = trimmed
        userSearchJob?.cancel()

        if (trimmed.isEmpty()) {
            loadNewConversationSuggestions()
            return
        }

        userSearchJob = viewModelScope.launch {
            delay(250)
            runCatching { firestoreService.searchUsersUncapped(trimmed) }
                .onSuccess { users ->
                    if (activeUserSearchQuery != trimmed) return@onSuccess
                    suggestedUsers = users
                }
                .onFailure { error ->
                    errorMessage = localized(R.string.messaging_error_search_users, error.message.orEmpty())
                }
        }
    }

    private fun loadNewConversationSuggestions() {
        val recentPartnerIds = conversations.map { it.otherParticipantId }
        viewModelScope.launch {
            runCatching { firestoreService.fetchNewConversationSuggestions(recentPartnerIds) }
                .onSuccess { users ->
                    if (activeUserSearchQuery.isNotEmpty()) return@onSuccess
                    suggestedUsers = users
                    errorMessage = null
                }
                .onFailure { error ->
                    errorMessage = localized(R.string.messaging_error_search_users, error.message.orEmpty())
                }
        }
    }

    // MARK: - Iniciar conversación

    /**
     * Port de `startConversation(with:from:initialMessage:completion:)`.
     *
     * El coordinador autoritativo devuelve conversación, borrador, solicitud saliente o solicitud
     * entrante. La UI consume [presentationRoute]; [requiresMessageRequest] queda solo como puente
     * temporal para componentes legacy.
     */
    fun startConversation(
        user: AppUser,
        fromUserId: String,
        initialMessage: String? = null,
        completion: (Conversation?) -> Unit = {},
    ) {
        requiresMessageRequest = false
        val trimmed = initialMessage?.trim().orEmpty()
        viewModelScope.launch {
            runCatching {
                when (val route = messageRequestService.resolveRoute(user.id, reserve = trimmed.isNotEmpty())) {
                    is DirectMessageRoute.Conversation -> {
                        if (trimmed.isNotEmpty()) ChatService.sendTextMessage(route.id, fromUserId, trimmed).getOrThrow()
                        val conversation = directConversation(route.id, user, fromUserId, trimmed)
                        selectedConversation = conversation
                        presentationRoute = MessagingPresentationRoute.Conversation(conversation)
                        completion(conversation)
                    }
                    is DirectMessageRoute.ConversationDraft -> {
                        val conversationId = if (trimmed.isEmpty()) null else {
                            messageRequestService.activateConversationDraft(user.id, route.threadId).also { id ->
                                ChatService.sendTextMessage(id, fromUserId, trimmed).getOrThrow()
                            }
                        }
                        val conversation = directConversation(conversationId, user, fromUserId, trimmed)
                        selectedConversation = conversation
                        presentationRoute = MessagingPresentationRoute.Conversation(conversation)
                        completion(conversation)
                    }
                    is DirectMessageRoute.OutgoingRequest -> {
                        val sent = if (trimmed.isEmpty()) null else {
                            messageRequestService.appendRequestMessage(user.id, trimmed)
                        }
                        val count = sent?.messageCount ?: route.messageCount
                        val threadId = sent?.threadId ?: route.threadId
                        val request = if (count > 0) {
                            runCatching { messageRequestService.loadOutgoingRequest(threadId, user.id) }.getOrNull()
                                ?: MessageRequest(
                                    id = threadId,
                                    senderId = fromUserId,
                                    receiverId = user.id,
                                    message = trimmed,
                                    messageType = MessageType.TEXT,
                                    messages = sent?.let { result ->
                                        listOf(
                                            MessageRequestMessage(
                                                id = result.messageId,
                                                senderId = fromUserId,
                                                content = trimmed,
                                                timestamp = Date(),
                                                type = MessageType.TEXT,
                                                sequence = result.messageCount,
                                            ),
                                        )
                                    }.orEmpty(),
                                    messageCount = count,
                                    schemaVersion = 2,
                                )
                        } else null
                        presentationRoute = MessagingPresentationRoute.PendingChat(
                            PendingChatContext.outgoing(
                                user = user,
                                status = if (count > 0) PendingChatContext.Status.OUTGOING_REQUEST_SENT else PendingChatContext.Status.OUTGOING_REQUEST_DRAFT,
                                initialText = trimmed.ifEmpty { request?.message.orEmpty() },
                                request = request,
                            ),
                        )
                        completion(null)
                    }
                    is DirectMessageRoute.IncomingRequest -> {
                        if (trimmed.isEmpty()) {
                            val request = messageRequestService.loadIncomingRequest(route.threadId)
                            presentationRoute = MessagingPresentationRoute.PendingChat(
                                PendingChatContextFactory.incoming(request, fromUserId),
                            )
                            completion(null)
                        } else {
                            val accepted = messageRequestService.acceptIncomingThread(route.threadId)
                            ChatService.sendTextMessage(accepted.conversationId, fromUserId, trimmed).getOrThrow()
                            val conversation = directConversation(accepted.conversationId, user, fromUserId, trimmed)
                            selectedConversation = conversation
                            presentationRoute = MessagingPresentationRoute.Conversation(conversation)
                            completion(conversation)
                        }
                    }
                }
            }.onSuccess {
                errorMessage = null
                requiresMessageRequest = false
            }.onFailure { error ->
                errorMessage = error.localizedMessage
                requiresMessageRequest = false
                completion(null)
            }
        }
    }

    private fun directConversation(id: String?, user: AppUser, currentUserId: String, lastMessage: String) = Conversation(
        id = id,
        participants = listOf(currentUserId, user.id).sorted(),
        lastMessage = lastMessage,
        timestamp = Date(),
        readStatus = mapOf(currentUserId to true, user.id to false),
        otherParticipantId = user.id,
        otherParticipantUsername = user.username,
        otherParticipantProfileImagePath = user.profileImagePath,
    )

    // MARK: - Acciones sobre conversaciones

    fun openConversation(conversation: Conversation) {
        selectedConversation = conversation
    }

    fun closeChat() {
        selectedConversation = null
    }

    fun deleteConversation(conversation: Conversation) {
        val conversationId = conversation.id?.takeIf { it.isNotEmpty() } ?: return
        val userId = currentUserId?.takeIf { it.isNotEmpty() } ?: return

        conversations = conversations.filterNot { it.id == conversationId }
        archivedConversations = archivedConversations.filterNot { it.id == conversationId }
        filteredConversations = filteredConversations.filterNot { it.id == conversationId }
        hasUnreadMessages = (conversations + archivedConversations).any { it.isUnreadFor(userId) }
        ChatSessionEngine.invalidateSession(conversationId)
        MomentsApplication.instance?.let { ChatScrollStateStore.clear(it, conversationId) }
        viewModelScope.launch {
            LocalPersistenceService.saveConversationsAsync(conversations + archivedConversations, sync = true)
            LocalPersistenceService.deleteConversationCacheAsync(conversationId)
            InAppNotificationService.showActionToast(InAppActionToast.chatDeleted())
            (if (conversation.isGroup) runCatching {
                com.google.firebase.firestore.FirebaseFirestore.getInstance().collection("groupConversations").document(conversationId)
                    .update(mapOf("deletedFor" to com.google.firebase.firestore.FieldValue.arrayUnion(userId), "lastDeletedAt.$userId" to com.google.firebase.firestore.FieldValue.serverTimestamp())).await()
                Unit
            } else ChatService.deleteConversationsBetweenUsers(userId, conversation.otherParticipantId))
                .onFailure { errorMessage = localized(R.string.messaging_error_delete_conversation, it.message.orEmpty()) }
        }
    }

    fun markConversationAsUnread(conversation: Conversation) {
        val userId = currentUserId ?: return
        val id = conversation.id ?: return
        val updated = conversation.copy(readStatus = conversation.readStatus + (userId to false))
        conversations = conversations.map { if (it.id == id) updated else it }
        archivedConversations = archivedConversations.map { if (it.id == id) updated else it }
        hasUnreadMessages = true
        viewModelScope.launch {
            ChatService.markConversationAsUnread(id, userId)
                .onFailure { errorMessage = localized(R.string.messaging_error_mark_unread, it.message.orEmpty()) }
        }
    }

    fun updateVanishMode(conversationId: String, active: Boolean) {
        fun patch(list: List<Conversation>) = list.map {
            if (it.id == conversationId) it.also { c -> c.vanishModeActive = active } else it
        }
        conversations = patch(conversations)
        archivedConversations = patch(archivedConversations)
        filteredConversations = patch(filteredConversations)
        viewModelScope.launch {
            LocalPersistenceService.saveConversationsAsync(conversations + archivedConversations, sync = false)
        }
    }

    /** ≡ iOS `clearViewOncePending`: tras ver el ver una vez desde la lista, quita el botón al instante. */
    fun clearViewOncePending(conversationId: String) {
        fun patch(list: List<Conversation>) = list.map {
            if (it.id == conversationId && it.lastMessageViewOncePending) it.copy(lastMessageViewOncePending = false) else it
        }
        conversations = patch(conversations)
        archivedConversations = patch(archivedConversations)
        filteredConversations = patch(filteredConversations)
    }

    /** Port de `applyLocalConversationState` para fijar: actualiza local y reordena la bandeja. */
    fun togglePinned(conversation: Conversation) {
        val userId = currentUserId ?: return
        val conversationId = conversation.id ?: return
        val pinned = conversation.isPinned(userId)
        val ids = conversation.pinnedByUserIds.orEmpty().toMutableList()
        if (pinned) ids.remove(userId) else if (userId !in ids) ids.add(userId)
        val updated = conversation.copy(pinnedByUserIds = ids.takeIf { it.isNotEmpty() })

        fun patch(list: List<Conversation>) =
            sortConversationsForInbox(list.map { if (it.id == conversationId) updated else it })
        conversations = patch(conversations)
        archivedConversations = patch(archivedConversations)
        filteredConversations = patch(filteredConversations)
        viewModelScope.launch {
            LocalPersistenceService.saveConversationsAsync(conversations + archivedConversations, sync = true)
        }

        if (pinned) {
            InAppNotificationService.showActionToast(InAppActionToast.chatUnpinned())
            viewModelScope.launch {
                ChatService.unpinConversation(conversationId, userId)
                    .onFailure { errorMessage = it.message }
            }
        } else {
            InAppNotificationService.showActionToast(
                InAppActionToast.chatPinned(
                    undo = {
                        // Solo UI: el pin aún no se escribió en Firestore.
                        val revertedIds = conversation.pinnedByUserIds
                        val reverted = conversation.copy(pinnedByUserIds = revertedIds)
                        fun patch(list: List<Conversation>) =
                            sortConversationsForInbox(list.map { if (it.id == conversationId) reverted else it })
                        conversations = patch(conversations)
                        archivedConversations = patch(archivedConversations)
                        filteredConversations = patch(filteredConversations)
                        viewModelScope.launch {
                            LocalPersistenceService.saveConversationsAsync(
                                conversations + archivedConversations,
                                sync = true,
                            )
                        }
                    },
                    onExpire = {
                        viewModelScope.launch {
                            ChatService.pinConversation(conversationId, userId)
                                .onFailure { errorMessage = it.message }
                        }
                    },
                ),
            )
        }
    }

    /** Silenciar/reactivar notificaciones de la conversación. */
    fun toggleMuted(conversation: Conversation) {
        val userId = currentUserId ?: return
        val conversationId = conversation.id ?: return
        val muted = conversation.isMuted(userId)
        val ids = conversation.mutedByUserIds.orEmpty().toMutableList()
        if (muted) ids.remove(userId) else if (userId !in ids) ids.add(userId)
        val updated = conversation.copy(mutedByUserIds = ids.takeIf { it.isNotEmpty() })

        fun patch(list: List<Conversation>) = list.map { if (it.id == conversationId) updated else it }
        conversations = patch(conversations)
        archivedConversations = patch(archivedConversations)
        filteredConversations = patch(filteredConversations)
        viewModelScope.launch {
            LocalPersistenceService.saveConversationsAsync(conversations + archivedConversations, sync = true)
        }

        if (muted) {
            InAppNotificationService.showActionToast(InAppActionToast.chatUnmuted())
            viewModelScope.launch {
                ChatService.unmuteConversation(conversationId, userId)
                    .onFailure { errorMessage = it.message }
            }
        } else {
            InAppNotificationService.showActionToast(
                InAppActionToast.chatMuted(
                    undo = {
                        val reverted = conversation.copy(mutedByUserIds = conversation.mutedByUserIds)
                        fun patch(list: List<Conversation>) =
                            list.map { if (it.id == conversationId) reverted else it }
                        conversations = patch(conversations)
                        archivedConversations = patch(archivedConversations)
                        filteredConversations = patch(filteredConversations)
                        viewModelScope.launch {
                            LocalPersistenceService.saveConversationsAsync(
                                conversations + archivedConversations,
                                sync = true,
                            )
                        }
                    },
                    onExpire = {
                        viewModelScope.launch {
                            ChatService.muteConversation(conversationId, userId)
                                .onFailure { errorMessage = it.message }
                        }
                    },
                ),
            )
        }
    }

    fun archiveConversation(conversation: Conversation) = updateArchiveState(conversation, true)

    fun unarchiveConversation(conversation: Conversation) = updateArchiveState(conversation, false)

    private fun updateArchiveState(conversation: Conversation, archived: Boolean) {
        val userId = currentUserId ?: return
        val conversationId = conversation.id ?: return
        val archivedIds = conversation.archivedByUserIds.orEmpty().toMutableList()
        if (archived) { if (userId !in archivedIds) archivedIds.add(userId) } else archivedIds.remove(userId)
        val updated = conversation.copy(archivedByUserIds = archivedIds.takeIf { it.isNotEmpty() })

        if (archived) {
            conversations = conversations.filterNot { it.id == conversationId }
            archivedConversations = sortConversationsForInbox(
                listOf(updated) + archivedConversations.filterNot { it.id == conversationId },
            )
        } else {
            archivedConversations = archivedConversations.filterNot { it.id == conversationId }
            conversations = sortConversationsForInbox(
                listOf(updated) + conversations.filterNot { it.id == conversationId },
            )
        }
        viewModelScope.launch {
            LocalPersistenceService.saveConversationsAsync(conversations + archivedConversations, sync = true)
        }

        if (archived) {
            InAppNotificationService.showActionToast(
                InAppActionToast.chatArchived(
                    undo = {
                        archivedConversations = archivedConversations.filterNot { it.id == conversationId }
                        conversations = sortConversationsForInbox(
                            listOf(conversation) + conversations.filterNot { it.id == conversationId },
                        )
                        viewModelScope.launch {
                            LocalPersistenceService.saveConversationsAsync(
                                conversations + archivedConversations,
                                sync = true,
                            )
                        }
                    },
                    onExpire = {
                        viewModelScope.launch {
                            ChatService.archiveConversation(conversationId, userId)
                                .onFailure { errorMessage = it.message }
                        }
                    },
                ),
            )
        } else {
            InAppNotificationService.showActionToast(InAppActionToast.chatUnarchived())
            viewModelScope.launch {
                ChatService.unarchiveConversation(conversationId, userId)
                    .onFailure { errorMessage = it.message }
            }
        }
    }

    fun stopListening() {
        hasLoadedConversations = false
        canLoadMoreConversations = false
        ChatService.stopConversationsListener()
    }

    fun onTargetConversationId(targetId: String?) = maybeSelectTarget(targetId)

    private fun maybeSelectTarget(targetId: String?) {
        val id = targetId?.takeIf { it.isNotBlank() } ?: return
        (conversations + archivedConversations).firstOrNull { it.id == id }?.let {
            openConversation(it)
            return
        }
        targetWaitJob?.cancel()
        targetWaitJob = viewModelScope.launch {
            repeat(20) {
                delay(250)
                (conversations + archivedConversations).firstOrNull { it.id == id }?.let { found ->
                    openConversation(found)
                    return@launch
                }
            }
        }
    }

    override fun onCleared() {
        searchJob?.cancel()
        userSearchJob?.cancel()
        targetWaitJob?.cancel()
        super.onCleared()
    }
}

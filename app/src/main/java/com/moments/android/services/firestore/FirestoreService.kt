package com.moments.android.services.firestore

import com.moments.android.services.privacy.ContentAudienceScopeService
import com.moments.android.services.privacy.VisibleContentQueries
import com.google.firebase.FirebaseApp
import com.google.firebase.Timestamp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldPath
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.SetOptions
import com.moments.android.models.AccountHistoryEventType
import com.moments.android.models.AccountHistoryItem
import com.moments.android.models.toMap
import com.moments.android.models.AppUser
import com.moments.android.models.FollowRequest
import com.moments.android.models.FollowRequestStatus
import com.moments.android.models.FollowActionPayload
import com.moments.android.models.MediaItem
import com.moments.android.models.Moment
import com.moments.android.models.ReactionPayload
import com.moments.android.models.cache.CachedAction
import com.moments.android.models.encode
import com.moments.android.models.NotificationType
import com.moments.android.notifications.services.InAppActionToast
import com.moments.android.notifications.services.InAppNotificationService
import com.moments.android.notifications.services.NotificationService
import com.moments.android.services.persistence.LocalPersistenceService
import com.moments.android.services.privacy.ContentAudience
import com.moments.android.services.privacy.FollowButtonState
import com.moments.android.services.privacy.FollowStateStore
import com.moments.android.services.privacy.PrivateAccountStore
import com.moments.android.views.feed.reactions.ReactionType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import java.util.Calendar
import java.util.Date
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Nucleo de FirestoreService — port incremental de FirestoreService.swift.
 * Repositorios especializados en archivos Firestore*Repository.kt.
 */
class FirestoreService(
    internal val db: FirebaseFirestore = FirebaseFirestore.getInstance(),
) {
    companion object {
        val shared by lazy { FirestoreService() }

        // Scope compartido en IO para no crear un CoroutineScope huérfano por cada instancia
        internal val globalFirestoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        // Estados y cachés compartidos entre todas las pantallas y tarjetas
        internal val sharedSavedMomentIds = MutableStateFlow<List<String>>(emptyList())
        internal val sharedSavedMomentsLoadedForUserId = MutableStateFlow<String?>(null)
        private val sharedFollowingCache = ConcurrentHashMap<String, Boolean>()
        internal val sharedStorySummaryRebuildInFlight: MutableSet<String> = ConcurrentHashMap.newKeySet<String>()
        internal val sharedStorySummaryLastRebuildAttempt = ConcurrentHashMap<String, Date>()
        private val sharedStorySummaryRebuildMutex = Mutex()
    }

    internal val firestoreScope: CoroutineScope get() = globalFirestoreScope

    internal val _savedMomentIds: MutableStateFlow<List<String>> get() = sharedSavedMomentIds
    val savedMomentIds: StateFlow<List<String>> = _savedMomentIds.asStateFlow()

    internal val _savedMomentsLoadedForUserId: MutableStateFlow<String?> get() = sharedSavedMomentsLoadedForUserId
    val savedMomentsLoadedForUserId: StateFlow<String?> = _savedMomentsLoadedForUserId.asStateFlow()

    private val followingCache: ConcurrentHashMap<String, Boolean> get() = sharedFollowingCache
    private var lastCacheUpdate = Date()

    internal val storySummaryRebuildInFlight: MutableSet<String> get() = sharedStorySummaryRebuildInFlight
    internal val storySummaryLastRebuildAttempt: ConcurrentHashMap<String, Date> get() = sharedStorySummaryLastRebuildAttempt
    internal val storySummaryRebuildCooldownMs = 60_000L
    private val storySummaryRebuildMutex: Mutex get() = sharedStorySummaryRebuildMutex

    // --- Perfil / usuario → FirestoreProfilesRepository.kt ---

    suspend fun updateBio(userId: String, oldBio: String? = null, newBio: String) {
        db.collection("users").document(userId).update("bio", newBio).await()
        if (oldBio != newBio) logAccountHistoryEvent(userId, AccountHistoryEventType.BIO, oldBio, newBio)
    }

    suspend fun updateProfileNote(userId: String, note: String) {
        db.collection("users").document(userId).update("profileNote", note).await()
    }

    suspend fun updateProfileDetails(
        userId: String,
        oldBio: String? = null,
        newBio: String? = null,
        oldWebsite: String? = null,
        newWebsite: String? = null,
    ) {
        val data = buildMap<String, Any> {
            newBio?.let { put("bio", it) }
            newWebsite?.let { put("websiteUrl", it) }
        }
        if (data.isEmpty()) return
        db.collection("users").document(userId).update(data).await()
        newBio?.takeIf { it != oldBio }?.let {
            logAccountHistoryEvent(userId, AccountHistoryEventType.BIO, oldBio, it)
        }
        newWebsite?.takeIf { it != oldWebsite }?.let {
            logAccountHistoryEvent(userId, AccountHistoryEventType.WEBSITE, oldWebsite, it)
        }
    }

    suspend fun logAccountHistoryEvent(
        userId: String,
        type: AccountHistoryEventType,
        oldValue: String?,
        newValue: String?,
    ) {
        if (oldValue == newValue) return
        val event = AccountHistoryItem(type = type, oldValue = oldValue, newValue = newValue)
        db.collection("users").document(userId).collection("accountHistory")
            .add(event.toMap()).await()
    }

    suspend fun fetchAccountHistory(userId: String): List<AccountHistoryItem> {
        val snap = db.collection("users").document(userId).collection("accountHistory")
            .orderBy("timestamp", Query.Direction.DESCENDING)
            .get()
            .await()
        return snap.documents.mapNotNull { doc ->
            @Suppress("UNCHECKED_CAST")
            AccountHistoryItem.from(doc.id, doc.data as Map<String, Any?>)
        }
    }

    // --- Seguimiento / bloqueo ---

    suspend fun isFollowing(currentUserId: String, targetUserId: String): Boolean {
        refreshFollowingCacheIfStale()
        val cacheKey = "${currentUserId}_$targetUserId"
        followingCache[cacheKey]?.let { return it }
        // iOS: getDocument { snapshot, error in if error != nil { completion(false) } }
        // Offline sin soft-fail → RuntimeExecutionException al scrollear el feed.
        return runCatching {
            val snap = db.collection("users").document(currentUserId)
                .collection("following").document(targetUserId).get().await()
            val result = snap.exists()
            followingCache[cacheKey] = result
            result
        }.getOrDefault(false)
    }

    /** True si `otherUserId` está en `users/{userId}/mutuals` (mantenida al follow mutuo). */
    suspend fun isMutualConnection(userId: String, otherUserId: String): Boolean {
        if (userId.isEmpty() || otherUserId.isEmpty() || userId == otherUserId) return false
        return runCatching {
            db.collection("users").document(userId)
                .collection("mutuals").document(otherUserId)
                .get()
                .await()
                .exists()
        }.getOrDefault(false)
    }

    suspend fun isFollowingCached(currentUserId: String, targetUserId: String): Boolean {
        refreshFollowingCacheIfStale()
        val cacheKey = "${currentUserId}_$targetUserId"
        followingCache[cacheKey]?.let { return it }
        return isFollowing(currentUserId, targetUserId)
    }

    fun invalidateFollowingCache(currentUserId: String, targetUserId: String) {
        followingCache.remove("${currentUserId}_$targetUserId")
    }

    fun clearFollowingCache() {
        followingCache.clear()
    }

    private fun refreshFollowingCacheIfStale() {
        if (Date().time - lastCacheUpdate.time > 15_000) {
            followingCache.clear()
            lastCacheUpdate = Date()
        }
    }

    data class BlockCheckResult(
        val isBlockedByCurrentUser: Boolean,
        val isCurrentUserBlocked: Boolean,
    )

    suspend fun checkIfBlocked(currentUserId: String, targetUserId: String): BlockCheckResult =
        coroutineScope {
            // Si consulta el usuario de la sesión, se combina con sus datos privados.
            val isMe = PrivateAccountStore.isSignedInUser(currentUserId)
            val storeLoaded = async { if (isMe) PrivateAccountStore.awaitLoaded() }
            val currentDeferred = async {
                val publicBlocked = runCatching {
                    val snap = db.collection("users").document(currentUserId).get().await()
                    @Suppress("UNCHECKED_CAST")
                    val blocked = (snap.data as? Map<String, Any?>)?.get("blockedUsers") as? List<*>
                    blocked?.filterIsInstance<String>()?.contains(targetUserId) == true
                }.getOrDefault(false)
                storeLoaded.await()
                publicBlocked || (isMe && targetUserId in PrivateAccountStore.blockedUsers.value)
            }
            val targetDeferred = async {
                val publicBlocked = runCatching {
                    val snap = db.collection("users").document(targetUserId).get().await()
                    @Suppress("UNCHECKED_CAST")
                    val blocked = (snap.data as? Map<String, Any?>)?.get("blockedUsers") as? List<*>
                    blocked?.filterIsInstance<String>()?.contains(currentUserId) == true
                }.getOrDefault(false)
                storeLoaded.await()
                publicBlocked || (isMe && PrivateAccountStore.hasBlockedMe(targetUserId))
            }
            BlockCheckResult(currentDeferred.await(), targetDeferred.await())
        }

    /** Escribe la misma operación en el doc público y en `private/account` en un único batch. */
    private suspend fun updateOwnListField(userId: String, field: String, value: FieldValue) {
        val userRef = db.collection("users").document(userId)
        val privateRef = userRef.collection("private").document("account")
        db.runBatch { batch ->
            batch.update(userRef, field, value)
            batch.set(
                privateRef,
                mapOf(field to value, "updatedAt" to FieldValue.serverTimestamp()),
                SetOptions.merge(),
            )
        }.await()
    }

    suspend fun blockUser(currentUserId: String, targetUserId: String, announce: Boolean = true) {
        updateOwnListField(currentUserId, "blockedUsers", FieldValue.arrayUnion(targetUserId))
        invalidateFollowingCache(currentUserId, targetUserId)
        invalidateFollowingCache(targetUserId, currentUserId)
        runCatching { unfollowUser(currentUserId, targetUserId, announce = false) }
        runCatching { unfollowUser(targetUserId, currentUserId, announce = false) }
        runCatching { deleteNotificationsBetweenUsers(currentUserId, targetUserId) }
        runCatching { deleteNotificationsBetweenUsers(targetUserId, currentUserId) }
        runCatching { deleteVisitsBetweenUsers(currentUserId, targetUserId) }
        runCatching { deleteVisitsBetweenUsers(targetUserId, currentUserId) }
        if (announce) {
            val username = runCatching { fetchUserProfile(targetUserId).username }.getOrDefault("")
            InAppNotificationService.showActionToast(InAppActionToast.blocked(username))
        }
    }

    private suspend fun deleteNotificationsBetweenUsers(recipientId: String, senderId: String) {
        val snap = db.collection("users").document(recipientId).collection("notifications")
            .whereEqualTo("senderId", senderId)
            .get()
            .await()
        if (snap.isEmpty) return
        val batch = db.batch()
        snap.documents.forEach { batch.delete(it.reference) }
        batch.commit().await()
    }

    private suspend fun deleteVisitsBetweenUsers(userId: String, visitorId: String) {
        db.collection("users").document(userId).collection("visits")
            .document(visitorId)
            .delete()
            .await()
    }

    suspend fun unblockUser(currentUserId: String, targetUserId: String) {
        invalidateFollowingCache(currentUserId, targetUserId)
        invalidateFollowingCache(targetUserId, currentUserId)
        updateOwnListField(currentUserId, "blockedUsers", FieldValue.arrayRemove(targetUserId))
    }

    /** Solo los IDs de a quién sigue, sin descargar cada perfil (para el feed). */
    suspend fun fetchFollowingIds(userId: String): Set<String> {
        val snap = db.collection("users").document(userId).collection("following")
            .limit(1000)
            .get()
            .await()
        return snap.documents.mapNotNull { doc -> (doc.data?.get("userId") as? String) ?: doc.id }.toSet()
    }

    suspend fun fetchFollowing(userId: String): List<AppUser> {
        val snap = db.collection("users").document(userId).collection("following")
            .limit(1000)
            .get()
            .await()
        val userIds = snap.documents.mapNotNull { doc ->
            (doc.data?.get("userId") as? String) ?: doc.id
        }
        val users = fetchUsersByIdsClean(userIds)
        LocalPersistenceService.saveFollowingAsync(userId, users)
        return users
    }

    suspend fun fetchFollowers(userId: String): List<AppUser> {
        val snap = db.collection("users").document(userId).collection("followers")
            .orderBy("timestamp", Query.Direction.DESCENDING)
            .limit(1000)
            .get()
            .await()
        val userIds = snap.documents.mapNotNull { doc ->
            (doc.data?.get("userId") as? String) ?: doc.id
        }
        val users = fetchUsersByIdsClean(userIds)
        LocalPersistenceService.saveFollowersAsync(userId, users)
        return users
    }

    suspend fun fetchFollowersWithTimestamps(userId: String): List<Pair<AppUser, Date>> {
        val snap = db.collection("users").document(userId).collection("followers")
            .orderBy("timestamp", Query.Direction.DESCENDING)
            .limit(100)
            .get()
            .await()
        val records = snap.documents.mapNotNull { doc ->
            val data = doc.data ?: return@mapNotNull null
            val id = data["userId"] as? String ?: doc.id
            val ts = (data["timestamp"] as? Timestamp)?.toDate() ?: Date()
            id to ts
        }
        val users = fetchUsersAsync(records.map { it.first })
        val userDict = users.associateBy { it.id }
        return records.mapNotNull { (id, ts) -> userDict[id]?.let { it to ts } }
    }

    suspend fun fetchFollowingWithTimestamps(userId: String): List<Pair<AppUser, Date>> {
        val snap = db.collection("users").document(userId).collection("following")
            .orderBy("timestamp", Query.Direction.DESCENDING)
            .limit(100)
            .get()
            .await()
        val records = snap.documents.mapNotNull { doc ->
            val data = doc.data ?: return@mapNotNull null
            val id = data["userId"] as? String ?: doc.id
            val ts = (data["timestamp"] as? Timestamp)?.toDate() ?: Date()
            id to ts
        }
        val users = fetchUsersAsync(records.map { it.first })
        val userDict = users.associateBy { it.id }
        return records.mapNotNull { (id, ts) -> userDict[id]?.let { it to ts } }
    }

    suspend fun fetchUsersByIdsClean(userIds: List<String>): List<AppUser> {
        if (userIds.isEmpty()) return emptyList()
        return userIds.distinct().chunked(10).flatMap { batch ->
            db.collection("users")
                .whereIn(FieldPath.documentId(), batch)
                .get()
                .await()
                .documents.mapNotNull { doc ->
                    @Suppress("UNCHECKED_CAST")
                    runCatching {
                        val user = AppUser.from(doc.id, doc.data as Map<String, Any?>)
                        if (user.isActive) user else null
                    }.getOrNull()
                }
        }
    }

    suspend fun fetchUsersAsync(userIds: List<String>): List<AppUser> = fetchUsersByIdsClean(userIds)

    suspend fun fetchUsers(userIds: List<String>): List<AppUser> = fetchUsersByIdsClean(userIds)

    suspend fun fetchMutedUserIds(userId: String): Set<String> {
        if (userId.isEmpty()) return emptySet()
        val snap = db.collection("users").document(userId).get().await()
        @Suppress("UNCHECKED_CAST")
        val muteSettings = snap.data?.get("muteSettings") as? Map<String, Any?>
        return (muteSettings?.get("mutedUsers") as? List<*>)
            ?.filterIsInstance<String>()
            ?.filter { it.isNotEmpty() }
            ?.toSet()
            ?: emptySet()
    }

    suspend fun sendFollowRequest(currentUserId: String, targetUserId: String) {
        require(currentUserId != targetUserId) { "Cannot follow yourself" }
        val block = checkIfBlocked(currentUserId, targetUserId)
        if (block.isBlockedByCurrentUser || block.isCurrentUserBlocked) {
            error("Blocked")
        }
        if (isFollowing(currentUserId, targetUserId)) error("Already following")
        val existing = checkExistingFollowRequest(currentUserId, targetUserId)
        existing?.let { req ->
            when (req.status) {
                FollowRequestStatus.PENDING -> error("Request pending")
                FollowRequestStatus.REJECTED -> {
                    val hoursSince = (Date().time - req.timestamp.time) / 3600_000
                    if (hoursSince < 24) error("Must wait before resending")
                }
                FollowRequestStatus.ACCEPTED -> error("Already following")
                FollowRequestStatus.CANCELLED -> Unit
            }
        }
        val targetUser = fetchUserProfile(targetUserId)
        if (!targetUser.isPrivate) {
            performFollow(currentUserId, targetUserId)
            return
        }
        val currentUser = fetchUserProfile(currentUserId)
        createFollowRequest(currentUser.id, currentUser.username, targetUserId)
    }

    suspend fun followUser(currentUserId: String, targetUserId: String, announce: Boolean = true) {
        LocalPersistenceService.toggleFollowLocallyAsync(currentUserId, targetUserId, isFollow = true)
        require(currentUserId != targetUserId) { "Cannot follow yourself" }
        if (shouldQueueFirestoreOutbox()) {
            val payload = FollowActionPayload(
                followerId = currentUserId,
                followedId = targetUserId,
                followedUsername = "",
                isFollow = true,
            )
            LocalPersistenceService.saveActionAsync(
                CachedAction(
                    id = "follow_${currentUserId}_$targetUserId",
                    type = CachedAction.ActionType.FOLLOW.raw,
                    payloadData = payload.encode(),
                ),
            )
            return
        }
        invalidateFollowingCache(currentUserId, targetUserId)
        val block = checkIfBlocked(currentUserId, targetUserId)
        if (block.isBlockedByCurrentUser || block.isCurrentUserBlocked) error("Blocked")
        val targetUser = fetchUserProfile(targetUserId)
        if (targetUser.isPrivate) {
            sendFollowRequest(currentUserId, targetUserId)
            if (announce) {
                InAppNotificationService.showActionToast(InAppActionToast.followRequested(targetUser.username))
            }
        } else {
            performFollow(currentUserId, targetUserId)
            invalidateFollowingCache(currentUserId, targetUserId)
            if (announce) {
                InAppNotificationService.showActionToast(InAppActionToast.followed(targetUser.username))
            }
        }
    }

    private suspend fun createFollowRequest(senderId: String, senderUsername: String, recipientId: String) {
        val request = FollowRequest.create(senderId, senderUsername, recipientId)
        val requestData = mapOf(
            "id" to request.id,
            "senderId" to request.senderId,
            "senderUsername" to request.senderUsername,
            "recipientId" to request.recipientId,
            "status" to request.status.raw,
            "timestamp" to Timestamp(request.timestamp),
            "expirationDate" to request.expirationDate?.let { Timestamp(it) },
        )
        db.runBatch { batch ->
            batch.set(
                db.collection("users").document(senderId)
                    .collection("sentFollowRequests").document(request.id),
                requestData,
            )
            batch.set(
                db.collection("users").document(recipientId)
                    .collection("receivedFollowRequests").document(request.id),
                requestData,
            )
        }.await()
    }

    private suspend fun checkExistingFollowRequest(senderId: String, recipientId: String): FollowRequest? {
        val snap = db.collection("users").document(senderId).collection("sentFollowRequests")
            .whereEqualTo("recipientId", recipientId)
            .orderBy("timestamp", Query.Direction.DESCENDING)
            .limit(1)
            .get()
            .await()
        val doc = snap.documents.firstOrNull() ?: return null
        @Suppress("UNCHECKED_CAST")
        return runCatching { FollowRequest.from(doc.data as Map<String, Any?>) }.getOrNull()
    }

    suspend fun acceptFollowRequest(notificationId: String, recipientId: String, senderId: String) {
        val request = getFollowRequestByUsers(senderId, recipientId) ?: error("Request not found")
        require(request.status == FollowRequestStatus.PENDING) { "Already processed" }
        request.expirationDate?.let { expiration ->
            if (Date().after(expiration)) {
                // iOS: limpia la solicitud expirada vía reject y luego falla.
                runCatching { rejectFollowRequest(notificationId, recipientId, senderId) }
                error("Expired")
            }
        }
        performFollow(senderId, recipientId, sendNotification = false, acceptedFollowRequestId = request.id)
        db.runBatch { batch ->
            batch.delete(db.collection("users").document(senderId)
                .collection("sentFollowRequests").document(request.id))
            batch.delete(db.collection("users").document(recipientId)
                .collection("receivedFollowRequests").document(request.id))
            val notificationsRef = db.collection("users").document(recipientId).collection("notifications")
            batch.delete(notificationsRef.document(notificationId))
            batch.delete(notificationsRef.document("followRequest_$senderId"))
        }.await()
    }

    suspend fun rejectFollowRequest(notificationId: String, recipientId: String, senderId: String) {
        val request = getFollowRequestByUsers(senderId, recipientId) ?: error("Request not found")
        db.runBatch { batch ->
            batch.delete(db.collection("users").document(senderId)
                .collection("sentFollowRequests").document(request.id))
            batch.delete(db.collection("users").document(recipientId)
                .collection("receivedFollowRequests").document(request.id))
            val notificationsRef = db.collection("users").document(recipientId).collection("notifications")
            batch.delete(notificationsRef.document(notificationId))
            batch.delete(notificationsRef.document("followRequest_$senderId"))
        }.await()
    }

    suspend fun cancelFollowRequest(currentUserId: String, targetUserId: String) {
        val request = checkExistingFollowRequest(currentUserId, targetUserId) ?: error("Request not found")
        require(request.status == FollowRequestStatus.PENDING) { "Not pending" }
        db.runBatch { batch ->
            batch.delete(db.collection("users").document(currentUserId)
                .collection("sentFollowRequests").document(request.id))
            batch.delete(db.collection("users").document(targetUserId)
                .collection("receivedFollowRequests").document(request.id))
        }.await()
    }

    private suspend fun getFollowRequestByUsers(senderId: String, recipientId: String): FollowRequest? {
        val snap = db.collection("users").document(recipientId).collection("receivedFollowRequests")
            .whereEqualTo("senderId", senderId)
            .whereEqualTo("status", FollowRequestStatus.PENDING.raw)
            .limit(1)
            .get()
            .await()
        val doc = snap.documents.firstOrNull() ?: return null
        @Suppress("UNCHECKED_CAST")
        return runCatching { FollowRequest.from(doc.data as Map<String, Any?>) }.getOrNull()
    }

    internal suspend fun performFollow(
        currentUserId: String,
        targetUserId: String,
        sendNotification: Boolean = true,
        acceptedFollowRequestId: String? = null,
    ) {
        val followingData = buildMap<String, Any> {
            put("userId", targetUserId)
            put("timestamp", Timestamp(Date()))
            acceptedFollowRequestId?.let {
                put("acceptedFollowRequestId", it)
                put("source", "followRequestAccepted")
                put("acceptedAt", Timestamp(Date()))
            }
        }
        val followerData = buildMap<String, Any> {
            put("userId", currentUserId)
            put("timestamp", Timestamp(Date()))
            acceptedFollowRequestId?.let {
                put("acceptedFollowRequestId", it)
                put("source", "followRequestAccepted")
                put("acceptedAt", Timestamp(Date()))
            }
        }
        db.runBatch { batch ->
            batch.set(
                db.collection("users").document(currentUserId)
                    .collection("following").document(targetUserId),
                followingData,
            )
            batch.set(
                db.collection("users").document(targetUserId)
                    .collection("followers").document(currentUserId),
                followerData,
            )
        }.await()
        invalidateFollowingCache(currentUserId, targetUserId)
    }

    suspend fun unfollowUser(currentUserId: String, targetUserId: String, announce: Boolean = true) {
        val previousFollowState = FollowStateStore.state(currentUserId, targetUserId)
            ?: FollowButtonState.FOLLOWING
        LocalPersistenceService.toggleFollowLocallyAsync(currentUserId, targetUserId, isFollow = false)
        require(currentUserId != targetUserId) { "Cannot unfollow yourself" }

        if (announce) {
            val deferred = beginDeferredUnfollowIfPossible(
                currentUserId,
                targetUserId,
                previousFollowState,
            )
            if (deferred) return
            commitUnfollowUser(currentUserId, targetUserId, announceAfter = true)
            return
        }

        commitUnfollowUser(currentUserId, targetUserId, announceAfter = false)
    }

    /** Toast con deshacer (pública o privada); Firestore solo al expirar. */
    private suspend fun beginDeferredUnfollowIfPossible(
        currentUserId: String,
        targetUserId: String,
        previousFollowState: FollowButtonState,
    ): Boolean {
        val cached = com.moments.android.services.cache.UserCacheService.getCachedUser(targetUserId)
        val cachedName = cached?.username?.trim().orEmpty()
        if (cachedName.isNotEmpty()) {
            presentDeferredUnfollowToast(currentUserId, targetUserId, cachedName, previousFollowState)
            return true
        }
        val target = runCatching { fetchUserProfile(targetUserId) }.getOrNull()
        val username = target?.username?.trim().orEmpty()
        if (username.isEmpty()) return false
        presentDeferredUnfollowToast(currentUserId, targetUserId, username, previousFollowState)
        return true
    }

    private fun presentDeferredUnfollowToast(
        currentUserId: String,
        targetUserId: String,
        username: String,
        previousFollowState: FollowButtonState,
    ) {
        val undo: () -> Unit = {
            globalFirestoreScope.launch {
                LocalPersistenceService.toggleFollowLocallyAsync(currentUserId, targetUserId, isFollow = true)
            }
            followingCache["${currentUserId}_$targetUserId"] = true
            FollowStateStore.setState(previousFollowState, currentUserId, targetUserId)
        }
        val onExpire: () -> Unit = {
            globalFirestoreScope.launch {
                runCatching {
                    commitUnfollowUser(currentUserId, targetUserId, announceAfter = false)
                }
            }
        }
        InAppNotificationService.showActionToast(
            InAppActionToast.unfollowed(username, undo = undo, onExpire = onExpire),
        )
    }

    private suspend fun commitUnfollowUser(
        currentUserId: String,
        targetUserId: String,
        announceAfter: Boolean,
    ) {
        if (shouldQueueFirestoreOutbox()) {
            val payload = FollowActionPayload(
                followerId = currentUserId,
                followedId = targetUserId,
                followedUsername = "",
                isFollow = false,
            )
            LocalPersistenceService.saveActionAsync(
                CachedAction(
                    id = "unfollow_${currentUserId}_$targetUserId",
                    type = CachedAction.ActionType.FOLLOW.raw,
                    payloadData = payload.encode(),
                ),
            )
            if (announceAfter) {
                announceUnfollowIfNeeded(currentUserId, targetUserId, announce = true)
            }
            return
        }
        followingCache.remove("${currentUserId}_$targetUserId")
        val followingRef = db.collection("users").document(currentUserId)
            .collection("following").document(targetUserId)
        if (!followingRef.get().await().exists()) return
        db.runBatch { batch ->
            batch.delete(followingRef)
            batch.delete(
                db.collection("users").document(targetUserId)
                    .collection("followers").document(currentUserId),
            )
            batch.delete(
                db.collection("users").document(currentUserId)
                    .collection("mutuals").document(targetUserId),
            )
            batch.delete(
                db.collection("users").document(targetUserId)
                    .collection("mutuals").document(currentUserId),
            )
        }.await()
        followingCache.remove("${currentUserId}_$targetUserId")
        NotificationService.removeNotification(
            NotificationType.NEW_FOLLOWER, currentUserId, targetUserId,
        )
        NotificationService.removeNotification(
            NotificationType.MUTUAL_CONNECTION, currentUserId, targetUserId,
        )
        NotificationService.removeNotification(
            NotificationType.MUTUAL_CONNECTION, targetUserId, currentUserId,
        )
        if (announceAfter) {
            announceUnfollowIfNeeded(currentUserId, targetUserId, announce = true)
        }
        delay(500)
        if (followingRef.get().await().exists()) {
            forceUnfollow(currentUserId, targetUserId)
        }
    }

    /** Toast post-commit sin undo (p. ej. sin username para defer). */
    private fun announceUnfollowIfNeeded(
        currentUserId: String,
        targetUserId: String,
        announce: Boolean,
    ) {
        if (!announce) return
        val cached = com.moments.android.services.cache.UserCacheService.getCachedUser(targetUserId)
        val cachedName = cached?.username?.trim().orEmpty()
        if (cachedName.isNotEmpty()) {
            InAppNotificationService.showActionToast(InAppActionToast.unfollowed(cachedName, undo = null))
            return
        }
        globalFirestoreScope.launch(Dispatchers.Main.immediate) {
            val target = runCatching { fetchUserProfile(targetUserId) }.getOrNull()
            val username = target?.username?.trim().orEmpty()
            if (username.isEmpty()) return@launch
            InAppNotificationService.showActionToast(InAppActionToast.unfollowed(username, undo = null))
        }
    }

    suspend fun forceUnfollow(currentUserId: String, targetUserId: String) {
        runCatching {
            db.collection("users").document(currentUserId)
                .collection("following").document(targetUserId).delete().await()
        }
        runCatching {
            db.collection("users").document(targetUserId)
                .collection("followers").document(currentUserId).delete().await()
        }
        clearFollowingCache()
    }

    // --- Momentos (core) ---

    suspend fun fetchMoment(momentId: String, userId: String): Moment {
        val snap = db.collection("users").document(userId)
            .collection("moments").document(momentId).get().await()
        if (!snap.exists()) error("Moment not found")
        @Suppress("UNCHECKED_CAST")
        val data = snap.data as Map<String, Any?>
        val moment = Moment.from(snap.id, data)
        if (moment.isArchived == true) error("Moment not found")
        return moment
    }

    suspend fun fetchMomentAuthorId(momentId: String, preferredUserId: String? = null): String? {
        val candidates = buildList {
            preferredUserId?.takeIf { it.isNotEmpty() }?.let { add(it) }
            FirebaseAuth.getInstance().currentUser?.uid?.takeIf { it.isNotEmpty() }?.let { add(it) }
        }.distinct()
        for (userId in candidates) {
            val snap = db.collection("users").document(userId)
                .collection("moments").document(momentId).get().await()
            if (!snap.exists()) continue
            @Suppress("UNCHECKED_CAST")
            val data = snap.data as? Map<String, Any?> ?: continue
            val moment = runCatching { Moment.from(snap.id, data) }.getOrNull() ?: continue
            return moment.authorId
        }
        // iOS no hace collectionGroup aquí: si los candidatos fallan → null.
        return null
    }

    suspend fun isUserPlus(userId: String): Boolean {
        val snap = db.collection("users").document(userId).get().await()
        return snap.data?.get("isPlusSubscriber") as? Boolean ?: false
    }

    suspend fun updateMomentDetails(
        userId: String,
        momentId: String,
        content: String,
        audience: String,
        customListId: String?,
        customViewers: List<String>?,
        taggedUsers: List<String>,
        mentionedUsers: List<String>,
        location: String?,
        locationCoordinate: Moment.LocationCoordinate?,
        mediaItems: List<MediaItem>? = null,
        textMoment: com.moments.android.models.TextMomentContent? = null,
    ) {
        val momentRef = db.collection("users").document(userId).collection("moments").document(momentId)
        val updateData = buildMap<String, Any> {
            put("content", content)
            put("audience", audience)
            put("updatedAt", FieldValue.serverTimestamp())
            if (!customListId.isNullOrBlank()) put("customListId", customListId)
            else put("customListId", FieldValue.delete())
            if (taggedUsers.isEmpty()) put("taggedUsers", FieldValue.delete())
            else put("taggedUsers", taggedUsers)
            if (mentionedUsers.isEmpty()) put("mentionedUsers", FieldValue.delete())
            else put("mentionedUsers", mentionedUsers)
            if (!location.isNullOrBlank()) put("location", location)
            else put("location", FieldValue.delete())
            if (locationCoordinate != null) {
                put("locationCoordinate", mapOf(
                    "latitude" to locationCoordinate.latitude,
                    "longitude" to locationCoordinate.longitude,
                ))
            } else put("locationCoordinate", FieldValue.delete())
            mediaItems?.let { put("mediaItems", serializedMediaItems(it)) }
            textMoment?.let { put("textMoment", it.toMap()) }
        }
        momentRef.update(updateData).await()
        if (audience == ContentAudience.CUSTOM.raw && !customViewers.isNullOrEmpty()) {
            saveCustomAudienceForContent("moment", momentId, userId, customViewers)
        }
        withContext(Dispatchers.Main.immediate) {
            InAppNotificationService.showActionToast(InAppActionToast.momentUpdated())
        }
    }

    suspend fun addReaction(momentId: String, reaction: String, userId: String, authorId: String, desiredActive: Boolean? = null) {
        if (desiredActive == null) LocalPersistenceService.toggleMomentReactionLocallyAsync(momentId, reaction, userId)
        if (desiredActive == null && shouldQueueFirestoreOutbox()) {
            val payload = ReactionPayload(momentId, reaction, authorId, userId)
            LocalPersistenceService.saveActionAsync(
                CachedAction(
                    id = UUID.randomUUID().toString(),
                    type = CachedAction.ActionType.REACTION.raw,
                    payloadData = payload.encode(),
                ),
            )
            return
        }
        val reactionRef = db.collection("users").document(authorId)
            .collection("moments").document(momentId)
            .collection("reactions").document(userId)
        val snap = reactionRef.get().await()
        if (desiredActive != null) {
            if (desiredActive) {
                if (snap.getString("reactionType") == reaction) return
                reactionRef.set(mapOf("userId" to userId, "reactionType" to reaction, "timestamp" to FieldValue.serverTimestamp())).await()
            } else {
                reactionRef.delete().await()
                if (userId != authorId) {
                    NotificationService.removeNotification(NotificationType.REACTION, userId, authorId, momentId = momentId, reaction = reaction)
                }
            }
            return
        }
        if (snap.exists()) {
            val existingReaction = snap.data?.get("reactionType") as? String
            if (existingReaction == reaction) {
                reactionRef.delete().await()
                if (userId != authorId) {
                    NotificationService.removeNotification(
                        NotificationType.REACTION, userId, authorId,
                        momentId = momentId, reaction = reaction,
                    )
                }
            } else {
                reactionRef.set(mapOf(
                    "userId" to userId,
                    "reactionType" to reaction,
                    "timestamp" to FieldValue.serverTimestamp(),
                )).await()
            }
        } else {
            reactionRef.set(mapOf(
                "userId" to userId,
                "reactionType" to reaction,
                "timestamp" to FieldValue.serverTimestamp(),
            )).await()
        }
    }

    /** Port de `removeReaction` (reacciones.swift) — borra `reactions/{userId}`. */
    suspend fun removeReaction(momentId: String, reaction: String, userId: String, authorId: String) {
        val reactionRef = db.collection("users").document(authorId)
            .collection("moments").document(momentId)
            .collection("reactions").document(userId)
        reactionRef.delete().await()
        if (userId != authorId) {
            NotificationService.removeNotification(
                NotificationType.REACTION, userId, authorId,
                momentId = momentId, reaction = reaction,
            )
        }
    }

    /** Port de `fetchReactions` — mapa reactionType → userIds. */
    suspend fun fetchReactions(momentId: String, authorId: String): Map<String, List<String>> {
        val snapshot = db.collection("users").document(authorId)
            .collection("moments").document(momentId)
            .collection("reactions")
            .get()
            .await()
        return aggregateReactions(snapshot.documents)
    }

    /** Escucha solo la reacción del usuario (un documento), no todas las del momento. */
    fun listenToOwnReaction(
        momentId: String,
        authorId: String,
        userId: String,
        onUpdate: (String?) -> Unit,
    ): ListenerRegistration =
        db.collection("users").document(authorId)
            .collection("moments").document(momentId)
            .collection("reactions").document(userId)
            .addSnapshotListener { snapshot, error ->
                if (error != null) return@addSnapshotListener
                onUpdate(snapshot?.getString("reactionType"))
            }

    /** Número de reacciones con un recuento del servidor (1 lectura), sin descargarlas. */
    suspend fun fetchReactionCount(momentId: String, authorId: String): Int? = runCatching {
        db.collection("users").document(authorId)
            .collection("moments").document(momentId)
            .collection("reactions")
            .count()
            .get(com.google.firebase.firestore.AggregateSource.SERVER)
            .await()
            .count
            .toInt()
    }.getOrNull()

    /** Port de `listenToReactions` — listener tiempo real. */
    fun listenToReactions(
        momentId: String,
        authorId: String,
        onUpdate: (Map<String, List<String>>) -> Unit,
    ): ListenerRegistration {
        return db.collection("users").document(authorId)
            .collection("moments").document(momentId)
            .collection("reactions")
            .addSnapshotListener { snapshot, error ->
                if (error != null) return@addSnapshotListener
                onUpdate(aggregateReactions(snapshot?.documents.orEmpty()))
            }
    }

    /** Port de `checkUserReaction`. */
    suspend fun checkUserReaction(momentId: String, authorId: String, userId: String): ReactionType? {
        val snap = db.collection("users").document(authorId)
            .collection("moments").document(momentId)
            .collection("reactions").document(userId)
            .get()
            .await()
        val raw = snap.data?.get("reactionType") as? String ?: return null
        return ReactionType.fromRaw(raw)
    }

    private fun aggregateReactions(
        documents: List<DocumentSnapshot>,
    ): Map<String, List<String>> {
        val reactions = mutableMapOf<String, MutableList<String>>()
        for (document in documents) {
            val data = document.data ?: continue
            val reactionType = data["reactionType"] as? String ?: continue
            val uid = data["userId"] as? String ?: continue
            reactions.getOrPut(reactionType) { mutableListOf() }.add(uid)
        }
        return reactions
    }

    suspend fun fetchRecentMomentCounts(authorIds: List<String>, since: Date): Map<String, Int> =
        coroutineScope {
            authorIds.distinct().take(60).map { authorId ->
                async {
                    // Solo cuenta lo que el usuario puede ver (sin archivados ni programados).
                    runCatching {
                        val now = Date()
                        val count = VisibleContentQueries.getDocuments(
                            kind = VisibleContentQueries.Kind.MOMENTS,
                            ownerId = authorId,
                            limit = 10,
                        ) {
                            it.whereGreaterThan("timestamp", Timestamp(since))
                                .orderBy("timestamp", Query.Direction.DESCENDING)
                                .limit(10)
                        }
                            .count { doc ->
                                doc.getBoolean("isArchived") != true &&
                                    doc.getTimestamp("scheduledDate")?.toDate()?.after(now) != true
                            }
                        authorId to count
                    }.getOrDefault(authorId to 0)
                }
            }.awaitAll().filter { it.second > 0 }.toMap()
        }

    suspend fun fetchMomentsFromUsers(
        userIds: List<String>,
        perUserLimit: Int = 20,
        totalLimit: Int = 50,
    ): List<Moment> {
        val normalized = userIds.distinct().filter { it.isNotEmpty() }
        if (normalized.isEmpty()) return emptyList()
        // Como en iOS: cada tanda que falla se salta; solo se propaga el error si no queda nada.
        var capturedError: Throwable? = null
        val allMoments = normalized.chunked(10).flatMap { batch ->
            runCatching { fetchMomentsFromUsersBatch(batch, perUserLimit.coerceAtLeast(1)) }
                .recoverCatching { fetchMomentsFromUsersLegacy(batch, perUserLimit.coerceAtLeast(1)) }
                .getOrElse { error ->
                    capturedError = capturedError ?: error
                    emptyList()
                }
        }
        if (allMoments.isEmpty()) capturedError?.let { throw it }
        return allMoments.sortedByDescending { it.timestamp }.take(totalLimit.coerceAtLeast(1))
    }

    private suspend fun fetchMomentsFromUsersBatch(userIds: List<String>, perUserLimit: Int): List<Moment> {
        // Autores ajenos: cada consulta fija las audiencias que el usuario puede ver de esos
        // autores (las reglas lo comprueban); se agrupan por audiencias para seguir usando
        // collectionGroup. Las listas personalizadas van aparte, por autor.
        val currentUserId = FirebaseAuth.getInstance().currentUser?.uid.orEmpty()
        val scopes = ContentAudienceScopeService.scopes(userIds)
        val queries = mutableListOf<Query>()
        if (currentUserId.isNotEmpty() && currentUserId in userIds) {
            queries += db.collectionGroup("moments")
                .whereEqualTo("authorId", currentUserId)
                .orderBy("timestamp", Query.Direction.DESCENDING)
                .limit(perUserLimit.coerceAtLeast(1).toLong())
        }
        val others = userIds.filter { it != currentUserId }
        others.groupBy { scopes[it]?.audiences ?: listOf("everyone") }.forEach { (audiences, authors) ->
            // Firestore admite como mucho 30 combinaciones autor × audiencia por consulta.
            val chunkSize = (30 / audiences.size.coerceAtLeast(1)).coerceAtLeast(1)
            authors.chunked(chunkSize).forEach { chunk ->
                queries += db.collectionGroup("moments")
                    .whereIn("authorId", chunk)
                    .whereIn("audience", audiences)
                    .orderBy("timestamp", Query.Direction.DESCENDING)
                    .limit((perUserLimit * chunk.size).coerceAtLeast(20).toLong())
            }
        }
        others.mapNotNull { scopes[it] }.filter { it.customListIds.isNotEmpty() }.forEach { scope ->
            queries += VisibleContentQueries.queries(VisibleContentQueries.Kind.MOMENTS, scope) {
                it.orderBy("timestamp", Query.Direction.DESCENDING).limit(perUserLimit.coerceAtLeast(1).toLong())
            }.drop(1)
        }
        // Si alguna falla (sin índice o con una relación cambiada) se pasa a la consulta por autor.
        val documents = coroutineScope {
            queries.map { query -> async { query.get().await().documents } }.awaitAll().flatten()
        }
        val seenPaths = HashSet<String>()
        val decoded = documents.filter { seenPaths.add(it.reference.path) }.mapNotNull { doc ->
            @Suppress("UNCHECKED_CAST")
            runCatching { Moment.from(doc.id, doc.data as Map<String, Any?>) }.getOrNull()
        }.sortedByDescending { it.timestamp }
        val filtered = filterScheduledMomentsForCurrentViewer(decoded)
        val perAuthorCount = mutableMapOf<String, Int>()
        return filtered.filter { moment ->
            val count = perAuthorCount.getOrDefault(moment.authorId, 0)
            if (count >= perUserLimit) false else {
                perAuthorCount[moment.authorId] = count + 1
                true
            }
        }
    }

    // Como en iOS: un usuario sin permiso de lectura no invalida el resto; solo se propaga
    // el error si no se pudo recuperar ningún momento.
    private suspend fun fetchMomentsFromUsersLegacy(userIds: List<String>, perUserLimit: Int): List<Moment> =
        coroutineScope {
            val results = userIds.map { userId ->
                async {
                    runCatching {
                        val docs = VisibleContentQueries.getDocuments(
                            kind = VisibleContentQueries.Kind.MOMENTS,
                            ownerId = userId,
                            sort = VisibleContentQueries.newestFirst,
                            limit = perUserLimit,
                        ) { it.orderBy("timestamp", Query.Direction.DESCENDING).limit(perUserLimit.toLong()) }
                        docs.mapNotNull { doc ->
                            @Suppress("UNCHECKED_CAST")
                            runCatching { Moment.from(doc.id, doc.data as Map<String, Any?>) }.getOrNull()
                        }
                    }
                }
            }.awaitAll()

            val moments = results.mapNotNull { it.getOrNull() }.flatten()
            if (moments.isEmpty()) {
                results.firstNotNullOfOrNull { it.exceptionOrNull() }?.let { throw it }
            }
            moments.sortedByDescending { it.timestamp }
        }

    internal fun filterScheduledMomentsForCurrentViewer(moments: List<Moment>): List<Moment> {
        val currentUserId = FirebaseAuth.getInstance().currentUser?.uid
        val now = Date()
        return moments.filter { moment ->
            if (moment.isArchived == true) return@filter false
            if (moment.authorId == currentUserId) return@filter true
            moment.scheduledDate?.let { !it.after(now) } ?: true
        }
    }

    suspend fun updateActiveHours(userId: String, startHour: String, endHour: String) {
        db.collection("users").document(userId).update(
            mapOf(
                "activeHoursStart" to startHour,
                "activeHoursEnd" to endHour,
                "notificationTimeZone" to java.util.TimeZone.getDefault().id,
            ),
        ).await()
    }

    suspend fun clearActiveHours(userId: String) {
        db.collection("users").document(userId).update(
            mapOf("activeHoursStart" to FieldValue.delete(), "activeHoursEnd" to FieldValue.delete()),
        ).await()
    }

    suspend fun updateNotificationPreferences(userId: String, preferences: Map<String, Boolean>) {
        db.collection("users").document(userId)
            .update("notificationPreferences", preferences).await()
    }

    suspend fun canViewContent(currentUserId: String, targetUserId: String): Boolean {
        if (currentUserId == targetUserId) return true
        val target = fetchUserProfile(targetUserId)
        if (target.blockedUsers.contains(currentUserId)) return false
        if (PrivateAccountStore.isSignedInUser(currentUserId)) {
            PrivateAccountStore.awaitLoaded()
            if (PrivateAccountStore.hasBlockedMe(targetUserId)) return false
        }
        val current = fetchUserProfile(currentUserId)
        if (current.blockedUsers.contains(targetUserId)) return false
        if (!target.isPrivate) return true
        return fetchMutuals(currentUserId).any { it.id == targetUserId }
    }

    suspend fun checkActiveHours(user: AppUser): Boolean {
        val start = user.activeHoursStart?.takeIf { it.isNotEmpty() } ?: return true
        val end = user.activeHoursEnd?.takeIf { it.isNotEmpty() } ?: return true
        val format = java.text.SimpleDateFormat("HH:mm", java.util.Locale.US).apply {
            timeZone = java.util.TimeZone.getDefault()
        }
        val startDate = runCatching { format.parse(start) }.getOrNull() ?: return true
        val endDate = runCatching { format.parse(end) }.getOrNull() ?: return true
        val calendar = Calendar.getInstance()
        val now = calendar.time
        fun minutesOf(date: Date): Int {
            calendar.time = date
            return calendar.get(Calendar.HOUR_OF_DAY) * 60 + calendar.get(Calendar.MINUTE)
        }
        val currentMinutes = minutesOf(now)
        val startMinutes = minutesOf(startDate)
        val endMinutes = minutesOf(endDate)
        return if (startMinutes <= endMinutes) {
            currentMinutes in startMinutes..endMinutes
        } else {
            currentMinutes >= startMinutes || currentMinutes <= endMinutes
        }
    }

    internal suspend fun scheduleStorySummaryRebuildIfNeeded(userId: String) {
        if (userId.isEmpty()) return
        storySummaryRebuildMutex.withLock {
            val now = Date()
            storySummaryLastRebuildAttempt[userId]?.let { last ->
                if (now.time - last.time < storySummaryRebuildCooldownMs) return
            }
            if (userId in storySummaryRebuildInFlight) return
            storySummaryRebuildInFlight.add(userId)
            storySummaryLastRebuildAttempt[userId] = now
        }
        runCatching { rebuildStorySummary(userId) }
        storySummaryRebuildInFlight.remove(userId)
    }

    // loadSavedMoments / deleteMoment: viven en FirestoreMomentsRepository.kt
    // (soft-delete → recentlyDeleted + estado savedMomentIds). NO duplicar aquí:
    // un método miembro eclipsaría las extensiones y rompería la paridad iOS.
}

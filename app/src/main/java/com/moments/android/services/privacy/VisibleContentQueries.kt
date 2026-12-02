package com.moments.android.services.privacy

import com.google.firebase.Timestamp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.QuerySnapshot
import com.moments.android.services.firestore.FirestoreService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import java.util.Date

// Consultas de lista sobre momentos e historias de OTRO usuario.
//
// Las reglas no pueden comprobar la audiencia de cada documento en una consulta sin
// filtros (la evalúan con su valor por defecto), así que las listas de contenido ajeno
// piden solo lo que el usuario puede ver: `audience in [...]` con las audiencias
// permitidas y, aparte, `audience == customList` + `customListId in [...]` con las listas
// del autor en las que está. Las historias, además, solo activas (`expirationDate > ahora`).
// Así las reglas de la fase 2 pueden verificar cada consulta. Lo publicado para personas
// sueltas ('custom') no se lista: llega por el backend o por lectura suelta. Las consultas
// sobre el contenido propio no cambian (salvo la caducidad en historias activas).

/** Audiencias que el usuario con sesión puede ver de un autor. */
data class ContentAudienceScope(
    val ownerId: String,
    val viewerId: String,
    /** Audiencias generales permitidas; siempre incluye "everyone". */
    val audiences: List<String>,
    /** Listas personalizadas del autor de las que el usuario es miembro (máx. 30). */
    val customListIds: List<String>,
) {
    val isOwner: Boolean get() = viewerId.isNotEmpty() && ownerId == viewerId

    /** Solo lo público: se usa al reintentar si una audiencia ya no es válida. */
    fun publicOnly(): ContentAudienceScope = copy(audiences = listOf("everyone"))

    companion object {
        fun owner(uid: String) = ContentAudienceScope(uid, uid, emptyList(), emptyList())
    }
}

object ContentAudienceScopeService {
    private const val TTL_MS = 120_000L
    private val db: FirebaseFirestore get() = FirebaseFirestore.getInstance()
    private val mutex = Mutex()
    private val cache = HashMap<String, Pair<ContentAudienceScope, Long>>()
    private val inFlight = HashMap<String, CompletableDeferred<ContentAudienceScope>>()

    /** Olvida lo calculado para un autor (o para todos). */
    suspend fun invalidate(ownerId: String? = null) {
        mutex.withLock {
            if (ownerId == null) cache.clear() else cache.keys.removeAll { it.endsWith("|$ownerId") }
        }
    }

    suspend fun scope(ownerId: String): ContentAudienceScope {
        val viewerId = FirebaseAuth.getInstance().currentUser?.uid.orEmpty()
        if (viewerId.isEmpty() || ownerId.isEmpty()) {
            return ContentAudienceScope(ownerId, viewerId, listOf("everyone"), emptyList())
        }
        if (viewerId == ownerId) return ContentAudienceScope.owner(viewerId)

        val key = "$viewerId|$ownerId"
        val now = System.currentTimeMillis()
        var owned = false
        val deferred = mutex.withLock {
            cache[key]?.let { (scope, expiresAt) -> if (expiresAt > now) return scope }
            inFlight[key] ?: CompletableDeferred<ContentAudienceScope>().also {
                inFlight[key] = it
                owned = true
            }
        }
        if (!owned) return deferred.await()

        val resolved = runCatching { resolve(viewerId, ownerId) }
            .getOrElse { ContentAudienceScope(ownerId, viewerId, listOf("everyone"), emptyList()) }
        mutex.withLock {
            cache[key] = resolved to System.currentTimeMillis() + TTL_MS
            inFlight.remove(key)
        }
        deferred.complete(resolved)
        return resolved
    }

    /** Ámbitos de varios autores a la vez (cada uno usa la caché). */
    suspend fun scopes(ownerIds: List<String>): Map<String, ContentAudienceScope> = coroutineScope {
        ownerIds.filter { it.isNotEmpty() }.distinct()
            .map { id -> async { id to scope(id) } }
            .awaitAll()
            .toMap()
    }

    private suspend fun resolve(viewerId: String, ownerId: String): ContentAudienceScope = coroutineScope {
        val mutual = async { FirestoreService.shared.isMutualConnection(viewerId, ownerId) }
        val bestFriend = async { PrivacyService.checkIfBestFriend(ownerId, viewerId) }
        // Las reglas dejan a un miembro listar las listas en las que está.
        val lists = async {
            runCatching {
                db.collection("users").document(ownerId).collection("customAudienceLists")
                    .whereArrayContains("members", viewerId)
                    .limit(30)
                    .get()
                    .await()
                    .documents
                    .map { it.id }
            }.getOrDefault(emptyList())
        }
        val audiences = buildList {
            add("everyone")
            if (mutual.await()) add("mutuals")
            if (bestFriend.await()) add("bestFriends")
        }
        ContentAudienceScope(ownerId, viewerId, audiences, lists.await().sorted().take(30))
    }
}

object VisibleContentQueries {
    enum class Kind(val collection: String) { MOMENTS("moments"), STORIES("stories") }

    /**
     * Consultas a lanzar para listar `users/{owner}/{kind}` como el usuario con sesión.
     * `build` aplica a cada una los filtros, orden, cursor y límite de la llamada.
     * Para el dueño devuelve la consulta de siempre, sin filtro de audiencia.
     * Historias: siempre solo las activas (`expirationDate > now`), también para el dueño;
     * `build` no debe añadir otro filtro de caducidad.
     */
    fun queries(
        kind: Kind,
        scope: ContentAudienceScope,
        now: Date = Date(),
        build: (Query) -> Query = { it },
    ): List<Query> {
        val base = FirebaseFirestore.getInstance().collection("users").document(scope.ownerId)
            .collection(kind.collection)
        fun active(query: Query): Query =
            if (kind == Kind.STORIES) query.whereGreaterThan("expirationDate", Timestamp(now)) else query

        if (scope.isOwner) return listOf(build(active(base)))

        val result = mutableListOf<Query>()
        val audiences = scope.audiences.ifEmpty { listOf("everyone") }
        result += build(active(base.whereIn("audience", audiences)))
        if (scope.customListIds.isNotEmpty()) {
            result += build(
                active(
                    base.whereEqualTo("audience", "customList")
                        .whereIn("customListId", scope.customListIds)
                )
            )
        }
        return result
    }

    /**
     * Lista `users/{owner}/{kind}` con las consultas filtradas y fusiona el resultado (sin
     * duplicados). Si la consulta general falla por permisos (p. ej. ya no es mejor amigo o
     * mutuo), se repite solo con "everyone". `sort` + `limit` recortan la fusión.
     * `fetch` permite usar la lectura con caché sin conexión del llamador.
     * Lanza la excepción solo si no llega nada y alguna consulta falló.
     */
    suspend fun getDocuments(
        kind: Kind,
        ownerId: String,
        sort: Comparator<DocumentSnapshot>? = null,
        limit: Int? = null,
        fetch: suspend (Query) -> QuerySnapshot = { it.get().await() },
        build: (Query) -> Query = { it },
    ): List<DocumentSnapshot> {
        val scope = ContentAudienceScopeService.scope(ownerId)
        return run(kind, scope, sort, limit, fetch, build, allowRetry = true)
    }

    /** Orden habitual: más reciente primero por `timestamp`. */
    val newestFirst: Comparator<DocumentSnapshot> = compareByDescending { timestampOf(it) }

    /** Orden de reproducción de historias: más antigua primero. */
    val oldestFirst: Comparator<DocumentSnapshot> = compareBy { timestampOf(it) }

    fun timestampOf(doc: DocumentSnapshot): Date = doc.getTimestamp("timestamp")?.toDate() ?: Date(0)

    fun isPermissionDenied(error: Throwable): Boolean {
        val firestore = error as? FirebaseFirestoreException ?: error.cause as? FirebaseFirestoreException
        return firestore?.code == FirebaseFirestoreException.Code.PERMISSION_DENIED
    }

    private suspend fun run(
        kind: Kind,
        scope: ContentAudienceScope,
        sort: Comparator<DocumentSnapshot>?,
        limit: Int?,
        fetch: suspend (Query) -> QuerySnapshot,
        build: (Query) -> Query,
        allowRetry: Boolean,
    ): List<DocumentSnapshot> {
        val outcomes = coroutineScope {
            queries(kind, scope, build = build)
                .map { query -> async { runCatching { fetch(query).documents } } }
                .awaitAll()
        }

        // La general puede fallar si la relación cambió desde que se calculó el ámbito.
        val generalError = outcomes.firstOrNull()?.exceptionOrNull()
        if (allowRetry && !scope.isOwner && scope.audiences.size > 1 &&
            generalError != null && isPermissionDenied(generalError)
        ) {
            ContentAudienceScopeService.invalidate(scope.ownerId)
            return run(kind, scope.publicOnly(), sort, limit, fetch, build, allowRetry = false)
        }

        val seen = HashSet<String>()
        var merged = outcomes.flatMap { it.getOrNull().orEmpty() }.filter { seen.add(it.reference.path) }
        if (sort != null) merged = merged.sortedWith(sort)
        if (limit != null && merged.size > limit) merged = merged.take(limit)

        val firstError = outcomes.firstNotNullOfOrNull { it.exceptionOrNull() }
        if (merged.isEmpty() && firstError != null) throw firstError
        return merged
    }
}

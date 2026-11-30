package com.moments.android.views.yearrecap

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.google.firebase.Timestamp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FirebaseFirestore
import com.moments.android.views.creator.components.music.StoryMusicCatalog
import org.json.JSONObject
import java.time.LocalDate
import java.util.TimeZone

/**
 * Estado global del resumen anual: interruptor `appConfig/yearRecap` (lectura pública)
 * y caché en memoria de la respuesta de `getYearRecap`.
 *
 * Los accesos (burbuja del feed y banner del perfil) se muestran si el uid está en
 * `previewUserIds`, o si `enabled` y ahora ∈ [availableFrom, availableUntil).
 */
object YearRecapService {

    sealed interface LoadResult {
        data class Ready(val recap: YearRecap) : LoadResult
        data object Unavailable : LoadResult
        data class Failed(val error: Throwable) : LoadResult
    }

    private data class Config(
        val enabled: Boolean,
        val year: Int?,
        val availableFrom: Long?,
        val availableUntil: Long?,
        val previewUserIds: Set<String>,
    )

    /** Se leen desde Compose: la burbuja y el banner reaccionan solos. */
    var isAvailable by mutableStateOf(false)
        private set
    var year by mutableIntStateOf(LocalDate.now().year)
        private set

    private var config: Config? = null
    private var configLoadedAt = 0L
    private var isLoadingConfig = false

    private var cachedRecap: YearRecap? = null
    private var cachedUid: String? = null
    private var cachedAt = 0L

    private const val CONFIG_TTL_MS = 10 * 60_000L
    private const val RECAP_TTL_MS = 30 * 60_000L

    /** Se llama al cargar el feed (y al abrir el propio perfil). Barato: TTL de 10 min. */
    fun refreshAvailability(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && config != null && now - configLoadedAt < CONFIG_TTL_MS) {
            evaluate()
            return
        }
        if (isLoadingConfig) return
        isLoadingConfig = true
        FirebaseFirestore.getInstance()
            .collection("appConfig")
            .document("yearRecap")
            .get()
            .addOnSuccessListener { snapshot ->
                config = parseConfig(snapshot)
                configLoadedAt = System.currentTimeMillis()
                isLoadingConfig = false
                evaluate()
            }
            .addOnFailureListener {
                isLoadingConfig = false
                evaluate()
            }
    }

    private fun evaluate() {
        val uid = FirebaseAuth.getInstance().currentUser?.uid
        val c = config
        c?.year?.let { year = it }
        if (uid != cachedUid) {
            cachedRecap = null
        }
        isAvailable = when {
            c == null || uid == null -> false
            uid in c.previewUserIds -> true
            !c.enabled -> false
            else -> {
                val now = System.currentTimeMillis()
                (c.availableFrom == null || now >= c.availableFrom) &&
                    (c.availableUntil == null || now < c.availableUntil)
            }
        }
    }

    private fun parseConfig(snapshot: DocumentSnapshot): Config? {
        if (!snapshot.exists()) return null
        fun millis(key: String): Long? = when (val value = snapshot.get(key)) {
            is Timestamp -> value.toDate().time
            is java.util.Date -> value.time
            is Number -> value.toLong()
            else -> null
        }
        return Config(
            enabled = snapshot.getBoolean("enabled") == true,
            year = (snapshot.get("year") as? Number)?.toInt(),
            availableFrom = millis("availableFrom"),
            availableUntil = millis("availableUntil"),
            previewUserIds = (snapshot.get("previewUserIds") as? List<*>)
                ?.mapNotNull { it as? String }
                ?.toSet()
                .orEmpty(),
        )
    }

    /** `POST getYearRecap` con la zona horaria del dispositivo. Caché de 30 min por usuario. */
    suspend fun load(forceRefresh: Boolean = false): LoadResult {
        val uid = FirebaseAuth.getInstance().currentUser?.uid
            ?: return LoadResult.Failed(IllegalStateException("not signed in"))
        val cached = cachedRecap
        if (!forceRefresh && cached != null && cachedUid == uid &&
            System.currentTimeMillis() - cachedAt < RECAP_TTL_MS
        ) {
            return LoadResult.Ready(cached)
        }
        return try {
            val response = StoryMusicCatalog.request(
                "getYearRecap",
                JSONObject().put("timeZone", TimeZone.getDefault().id),
            )
            val recapJson = response.opt("recap") as? JSONObject
            if (!response.optBoolean("available", false) || recapJson == null) {
                LoadResult.Unavailable
            } else {
                val recap = YearRecap.parse(recapJson)
                cachedRecap = recap
                cachedUid = uid
                cachedAt = System.currentTimeMillis()
                LoadResult.Ready(recap)
            }
        } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            LoadResult.Failed(error)
        }
    }
}

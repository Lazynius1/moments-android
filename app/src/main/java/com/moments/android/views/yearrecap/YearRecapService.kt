package com.moments.android.views.yearrecap

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.google.firebase.Timestamp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.messaging.FirebaseMessaging
import com.moments.android.MomentsApplication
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

    /**
     * Apertura pedida desde el push de lanzamiento. FeedView la consume en cuanto
     * [isAvailable] es true; si la config confirma que no hay resumen, se descarta.
     */
    var pendingOpen by mutableStateOf(false)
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
                syncLaunchTopic()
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
        // Sin resumen disponible el push solo deja al usuario en el feed.
        if (pendingOpen && !isAvailable && !isLoadingConfig) pendingOpen = false
    }

    /** Tap en el push `year_recap`: relee la config y deja la apertura pendiente para FeedView. */
    fun requestOpen() {
        pendingOpen = true
        refreshAvailability(force = true)
    }

    fun consumePendingOpen() {
        pendingOpen = false
    }

    // MARK: - Topic FCM del push de lanzamiento

    private const val TOPIC_PREFS = "year_recap_topic"
    /** `uid|topic` ya evaluado en esta instalación (suscrito o descartado por preferencias). */
    private const val KEY_CHECKED = "checked"
    /** Topic al que está suscrito este dispositivo, para poder darse de baja. */
    private const val KEY_SUBSCRIBED = "subscribed"

    private fun topicPrefs() =
        MomentsApplication.instance?.getSharedPreferences(TOPIC_PREFS, Context.MODE_PRIVATE)

    private fun topicFor(recapYear: Int) = "year_recap_$recapYear"

    /**
     * Una vez por instalación y cuenta: suscribe a `year_recap_<año>` salvo que el usuario
     * tenga los recordatorios desactivados (`notificationPreferences.gentleReminders == false`).
     */
    private fun syncLaunchTopic() {
        val uid = FirebaseAuth.getInstance().currentUser?.uid ?: return
        val configYear = config?.year ?: return
        val prefs = topicPrefs() ?: return
        val topic = topicFor(configYear)
        val marker = "$uid|$topic"
        if (prefs.getString(KEY_CHECKED, null) == marker) return
        FirebaseFirestore.getInstance().collection("users").document(uid).get()
            .addOnSuccessListener { snapshot ->
                if (FirebaseAuth.getInstance().currentUser?.uid != uid) return@addOnSuccessListener
                val preferences = snapshot.get("notificationPreferences") as? Map<*, *>
                val remindersOn = preferences?.get("gentleReminders") as? Boolean != false
                if (remindersOn) {
                    subscribe(topic) { prefs.edit().putString(KEY_CHECKED, marker).apply() }
                } else {
                    unsubscribeLaunchTopic()
                    prefs.edit().putString(KEY_CHECKED, marker).apply()
                }
            }
    }

    private fun subscribe(topic: String, onSuccess: () -> Unit = {}) {
        FirebaseMessaging.getInstance().subscribeToTopic(topic)
            .addOnSuccessListener {
                topicPrefs()?.edit()?.putString(KEY_SUBSCRIBED, topic)?.apply()
                onSuccess()
            }
    }

    /** Interruptor de recordatorios en ajustes (o Nova): alta/baja inmediata del topic. */
    fun setLaunchTopicEnabled(enabled: Boolean) {
        if (!enabled) {
            unsubscribeLaunchTopic()
            return
        }
        val configYear = config?.year ?: return
        if (FirebaseAuth.getInstance().currentUser == null) return
        subscribe(topicFor(configYear))
    }

    /** Baja del topic (recordatorios apagados o cierre de sesión). */
    fun unsubscribeLaunchTopic() {
        val prefs = topicPrefs() ?: return
        val topic = prefs.getString(KEY_SUBSCRIBED, null) ?: return
        FirebaseMessaging.getInstance().unsubscribeFromTopic(topic)
        prefs.edit().remove(KEY_SUBSCRIBED).apply()
    }

    /** Cierre de sesión: baja del topic y olvida la evaluación para la próxima cuenta. */
    fun resetOnSignOut() {
        unsubscribeLaunchTopic()
        topicPrefs()?.edit()?.remove(KEY_CHECKED)?.apply()
        pendingOpen = false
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

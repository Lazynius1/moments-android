package com.moments.android.notifications.services

import android.os.Build
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.SetOptions
import com.google.firebase.messaging.FirebaseMessaging
import com.moments.android.BuildConfig
import com.moments.android.MomentsApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/**
 * Port de FCMTokenService.swift — guarda fcmToken en users/{id}; limpia en logout.
 *
 * Android no requiere APNs token; usa [FirebaseMessaging.getInstance().token] directamente.
 */
object FCMTokenService {
    private val db = FirebaseFirestore.getInstance()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val retryCount = ConcurrentHashMap<String, Int>()
    private const val RELEASE_TIMEOUT_MS = 3_000L

    /** Al borrar el token Firebase puede dar otro: no debe guardarse en la cuenta que sale. */
    @Volatile
    private var releasingDevice = false

    fun updateFCMToken() {
        if (releasingDevice) return
        val userId = FirebaseAuth.getInstance().currentUser?.uid ?: return
        val currentRetries = retryCount.getOrDefault(userId, 0)
        if (currentRetries >= 3) return
        retryCount[userId] = currentRetries + 1

        scope.launch {
            runCatching {
                val token = FirebaseMessaging.getInstance().token.await()
                saveFCMToken(token, userId)
                retryCount[userId] = 0
            }.onFailure {
                android.util.Log.w(TAG, "FCM token fetch failed (attempt ${retryCount[userId]}): $it")
                delay(5_000)
                updateFCMToken()
            }
        }
    }

    fun saveFCMTokenDirectly(token: String, userId: String) {
        scope.launch { saveFCMToken(token, userId) }
    }

    private suspend fun saveFCMToken(token: String, userId: String) {
        if (releasingDevice || FirebaseAuth.getInstance().currentUser?.uid != userId) return
        val app = MomentsApplication.instance
        val appVersion = app?.let {
            runCatching {
                it.packageManager.getPackageInfo(it.packageName, 0).versionName
            }.getOrNull()
        } ?: BuildConfig.VERSION_NAME

        val userData = mapOf(
            "fcmToken" to token,
            "fcmTokenUpdatedAt" to FieldValue.serverTimestamp(),
            "deviceInfo" to mapOf(
                "model" to Build.MODEL,
                "systemVersion" to "Android ${Build.VERSION.RELEASE}",
                "appVersion" to appVersion,
            ),
        )

        runCatching {
            writeToken(userId, userData, token)
        }.onFailure {
            android.util.Log.w(TAG, "Failed to save FCM token, retry in 30s: $it")
            delay(30_000)
            updateFCMToken()
        }
    }

    /**
     * Suelta este dispositivo antes de cerrar sesión, para que los avisos de la cuenta dejen de
     * llegar aquí. Hay que esperarla con la sesión todavía abierta; sin red no bloquea la salida
     * más de unos segundos.
     */
    suspend fun releaseDevice() {
        val userId = FirebaseAuth.getInstance().currentUser?.uid ?: return
        releasingDevice = true
        withTimeoutOrNull(RELEASE_TIMEOUT_MS) {
            val deviceToken = runCatching { FirebaseMessaging.getInstance().token.await() }.getOrNull()
            supervisorScope {
                launch { runCatching { clearStoredToken(deviceToken, userId) } }
                launch { runCatching { FirebaseMessaging.getInstance().deleteToken().await() } }
            }
        }
    }

    /** Tras cerrar sesión: la próxima cuenta vuelve a registrar su token. */
    fun finishDeviceRelease() {
        releasingDevice = false
    }

    /** La cuenta guarda un solo token: si ya es el de otro dispositivo, no se toca. */
    private suspend fun clearStoredToken(deviceToken: String?, userId: String) {
        if (deviceToken == null) return
        val stored = db.collection("users").document(userId).get().await().getString("fcmToken")
        if (stored != deviceToken) return
        writeToken(
            userId,
            mapOf(
                "fcmToken" to FieldValue.delete(),
                "fcmTokenUpdatedAt" to FieldValue.serverTimestamp(),
            ),
            FieldValue.delete(),
        )
    }

    /** Doc público (como siempre) + `private/account` en un único batch. */
    private suspend fun writeToken(userId: String, publicData: Map<String, Any>, privateToken: Any) {
        val userRef = db.collection("users").document(userId)
        val privateRef = userRef.collection("private").document("account")
        db.runBatch { batch ->
            batch.update(userRef, publicData)
            batch.set(
                privateRef,
                mapOf("fcmToken" to privateToken, "updatedAt" to FieldValue.serverTimestamp()),
                SetOptions.merge(),
            )
        }.await()
    }

    private const val TAG = "FCMTokenService"
}

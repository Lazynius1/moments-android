package com.moments.android.services.sharing

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/**
 * «Compartir en Moments»: la pantalla de compartir deja aquí lo elegido y la app lo abre
 * en el creador o en el envío por mensaje (≡ iOS `SharedInboxCoordinator`).
 */
object SharedInboxStore {
    enum class Target(val raw: String) {
        MOMENT("moment"),
        STORY("story"),
        MESSAGE("message");

        companion object {
            fun from(raw: String?): Target? = entries.firstOrNull { it.raw == raw }
        }
    }

    data class Item(
        /** Copia local (file://) en la caché de la app: el permiso del emisor caduca al cerrar. */
        val uri: Uri,
        val isVideo: Boolean,
        val durationSeconds: Double?,
        val thumbnail: Bitmap?,
    )

    data class Request(
        val id: String,
        val target: Target,
        val items: List<Item>,
    )

    const val MAX_ITEMS = 10
    const val MAX_MOMENT_VIDEO_SECONDS = 5.0 * 60.0
    /** Más de 60 s se trocea en partes (hasta 5) o se recorta en la app. */
    const val MAX_STORY_VIDEO_SECONDS = 5.0 * 60.0

    private const val PREFS = "shared_inbox"
    private const val KEY_LAST_TARGET = "last_target"

    private val _request = MutableStateFlow<Request?>(null)
    val request: StateFlow<Request?> = _request.asStateFlow()

    fun submit(context: Context, request: Request) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_LAST_TARGET, request.target.raw).apply()
        _request.value = request
    }

    fun lastTarget(context: Context): Target? =
        Target.from(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_LAST_TARGET, null))

    /** Cierra el destino; los archivos se borran en la siguiente limpieza (puede haber subidas en curso). */
    fun finish() {
        _request.value = null
    }

    fun folder(context: Context, id: String): File =
        File(File(context.cacheDir, "SharedInbox"), id)

    /** Borra paquetes de más de una hora, salvo [keeping]. */
    fun purge(context: Context, keeping: String? = null) {
        val root = File(context.cacheDir, "SharedInbox")
        val limit = System.currentTimeMillis() - 60 * 60 * 1000L
        root.listFiles()?.forEach { folder ->
            if (folder.name != keeping && folder.lastModified() < limit) folder.deleteRecursively()
        }
    }
}
